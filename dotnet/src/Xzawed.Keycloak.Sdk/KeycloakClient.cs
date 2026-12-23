using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak;

/// <summary>Unified entry point. Auth is built eagerly; the admin facade is built lazily on first
/// AdminAsync, cached, and single-flighted. Dispose (await using / using) releases owned resources.</summary>
public sealed class KeycloakClient : IAsyncDisposable, IDisposable
{
    private readonly KeycloakConfig _config;
    private readonly HttpClient _httpClient;      // owned; used by Auth + JwtValidator
    // ⚠️ Never disposed, on purpose. A builder inside AdminAsync releases it in `finally` after Dispose may already have run,
    // and a caller may be queued on it; disposing it there made Release/WaitAsync throw the semaphore's own
    // ObjectDisposedException at them. It holds no unmanaged resource unless AvailableWaitHandle is read (never here), so
    // leaving it to the GC releases nothing early. Each caller that gets in checks _disposed under it instead.
    private readonly SemaphoreSlim _adminGate = new(1, 1);
    private AdminClient? _admin;                  // read with Volatile; stored and taken with Interlocked (see AdminAsync)
    private ITokenProvider? _adminTokenProvider;
    private int _disposed;                        // 0 → 1 once, by the first Dispose/DisposeAsync

    public AuthClient Auth { get; }

    /// <summary>Builds the admin facade for <see cref="AdminAsync"/> — <see cref="AdminClient.CreateAsync"/>. Test seam: a
    /// test replaces it to hold the build open while the client is disposed.</summary>
    internal Func<ITokenProvider, CancellationToken, Task<AdminClient>> AdminFactory { get; set; }

    private KeycloakClient(KeycloakConfig config, HttpClient httpClient, AuthClient auth)
    {
        _config = config; _httpClient = httpClient; Auth = auth;
        AdminFactory = (provider, ct) => AdminClient.CreateAsync(config, provider, ct);
    }

    public static KeycloakClient Create(KeycloakConfig config)
    {
        var cfg = config.Normalized();                 // validates + strips trailing slash
        // Single long-lived HttpClient (idiomatic for a one-server SDK client); handler settings
        // (pool lifetime, connect timeout, SSRF redirect hardening) live in HttpTransport so they
        // cannot drift from AdminClient's BearerHandler inner handler.
        var http = new HttpClient(HttpTransport.CreateHandler(cfg))
        {
            Timeout = TimeSpan.FromMilliseconds(cfg.ReadTimeoutMs),
            // Token, introspection and logout responses are buffered whole (Duende's extension methods and PostAsync read
            // with ResponseContentRead) — this bounds that buffer. Measured before: a usable token followed by 32 MiB of
            // whitespace was accepted on every lane (peak 35 → 195 MB). Not on the admin client: it is built separately.
            MaxResponseContentBufferSize = AuthClient.MaxTokenResponseBytes,
            DefaultRequestHeaders = { UserAgent = { HttpTransport.UserAgent } },
        };
        // FrontendUrl(있으면)는 issuer · 인가 엔드포인트만 옮긴다 — 토큰 · introspection · logout · JWKS 는 ServerUrl 에 남는다.
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm, cfg.FrontendUrl);
        var validator = new JwtValidator(ep.Issuer, ep.Jwks, ValidatorOptionsFor(cfg, ep.Issuer), http);
        var auth = new AuthClient(cfg, ep, validator, http);
        return new KeycloakClient(cfg, http, auth);
    }

    /// <summary>Validator options for a config: the expected audience is ExpectedAudience when set,
    /// otherwise ClientId (the pre-existing default). The id_token path overrides it with ClientId
    /// (<c>AuthClient.ValidateIdTokenAsync</c> → <c>JwtValidator.ValidateForAudienceAsync</c>) on the same key store.</summary>
    internal static JwtValidatorOptions ValidatorOptionsFor(KeycloakConfig cfg, string issuer) => new()
    {
        Issuer = issuer,
        Audiences = new[] { cfg.ExpectedAudience ?? cfg.ClientId },
        AllowedAlgorithms = cfg.SignatureAlgorithms,
        ClockSkewSeconds = cfg.ClockSkewSeconds,
        RefreshIntervalSeconds = cfg.JwksMinRefetchSeconds,
    };

    /// <summary>Lazily builds the admin facade (client-credentials). Throws before any network if clientSecret is absent —
    /// unless <see cref="KeycloakConfig.ClientAuthentication"/> is set (<see cref="ClientAuthentication.TlsClientAuth"/>: the
    /// grant authenticates with the TLS client certificate; <see cref="ClientAuthentication.PrivateKeyJwt"/>: with a signed
    /// client assertion).</summary>
    /// <exception cref="ObjectDisposedException">This client was disposed — before the call, or while it was building the
    /// facade (the facade it built is then disposed, not returned).</exception>
    public async Task<AdminClient> AdminAsync(CancellationToken ct = default)
    {
        ThrowIfDisposed();
        if (_config.ClientSecret is null && _config.ClientAuthentication is null)
            throw new KeycloakConfigException("clientSecret is required to use the admin client.");
        if (Volatile.Read(ref _admin) is { } cached) return cached;

        await _adminGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            ThrowIfDisposed();                          // queued behind a build that Dispose overtook
            if (Volatile.Read(ref _admin) is { } fresh) return fresh;      // double-check under gate
            _adminTokenProvider ??= new ClientCredentialsTokenProvider(Auth, _config.ClockSkewSeconds);
            AdminClient admin;
            try
            {
                admin = await AdminFactory(_adminTokenProvider, ct).ConfigureAwait(false); // failure not cached
            }
            catch (Exception) when (IsDisposed)
            {
                // Dispose tore the transport down under the build — report that, not the failure it caused.
                throw new ObjectDisposedException(nameof(KeycloakClient));
            }
            // Store, then look for Dispose; Dispose marks, then takes. Both are full fences (Interlocked), so at least one
            // side sees the other — and whichever takes the facade out of _admin first is the one that disposes it.
            Interlocked.Exchange(ref _admin, admin);
            if (IsDisposed)
            {
                DisposeStoredAdmin();
                throw new ObjectDisposedException(nameof(KeycloakClient));
            }
            return admin;
        }
        finally { _adminGate.Release(); }
    }

    // Null when no facade was stored, or when the other side of the AdminAsync / Dispose race took it first. One method for
    // both callers: inlined in AdminAsync, that null side ran only inside a race window, so the coverage ledger flipped.
    private void DisposeStoredAdmin() => Interlocked.Exchange(ref _admin, null)?.Dispose();

    private bool IsDisposed => Volatile.Read(ref _disposed) != 0;

    private void ThrowIfDisposed()
    {
        if (IsDisposed) throw new ObjectDisposedException(nameof(KeycloakClient));
    }

    /// <summary>Idempotent and safe to race with itself, <see cref="Dispose"/> and <see cref="AdminAsync"/>.</summary>
    public async ValueTask DisposeAsync()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
        if (Interlocked.Exchange(ref _admin, null) is { } admin) await admin.DisposeAsync().ConfigureAwait(false);
        _httpClient.Dispose();
        GC.SuppressFinalize(this);
    }

    // Sync dispose so a DI container (ServiceProvider.Dispose) — which cannot sync-dispose an
    // async-only-disposable tracked singleton — can release this client without throwing.
    /// <summary>Idempotent and safe to race with itself, <see cref="DisposeAsync"/> and <see cref="AdminAsync"/>.</summary>
    public void Dispose()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
        DisposeStoredAdmin();
        _httpClient.Dispose();
        GC.SuppressFinalize(this);
    }
}
