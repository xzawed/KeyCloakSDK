using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak;

/// <summary>Unified entry point. Auth is built eagerly; the admin facade is built lazily on first
/// AdminAsync, cached, and single-flighted. Dispose (await using / using) releases owned resources.</summary>
public sealed class KeycloakClient : IAsyncDisposable, IDisposable
{
    private readonly KeycloakConfig _config;
    private readonly HttpClient _httpClient;      // owned; used by Auth + JwtValidator
    private readonly SemaphoreSlim _adminGate = new(1, 1);
    private volatile AdminClient? _admin;
    private ITokenProvider? _adminTokenProvider;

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
        };
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        var validator = new JwtValidator(ep.Issuer, ValidatorOptionsFor(cfg, ep.Issuer), http);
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
    };

    /// <summary>Lazily builds the admin facade (client-credentials). Throws before any network if clientSecret is absent.</summary>
    public async Task<AdminClient> AdminAsync(CancellationToken ct = default)
    {
        if (_config.ClientSecret is null)
            throw new KeycloakConfigException("clientSecret is required to use the admin client.");
        if (_admin is { } cached) return cached;

        await _adminGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (_admin is { } fresh) return fresh;      // double-check under gate
            _adminTokenProvider ??= new ClientCredentialsTokenProvider(Auth, _config.ClockSkewSeconds);
            var admin = await AdminFactory(_adminTokenProvider, ct).ConfigureAwait(false); // failure not cached
            _admin = admin;
            return admin;
        }
        finally { _adminGate.Release(); }
    }

    public async ValueTask DisposeAsync()
    {
        if (_admin is { } admin) await admin.DisposeAsync().ConfigureAwait(false);
        _httpClient.Dispose();
        _adminGate.Dispose();
        GC.SuppressFinalize(this);
    }

    // Sync dispose so a DI container (ServiceProvider.Dispose) — which cannot sync-dispose an
    // async-only-disposable tracked singleton — can release this client without throwing.
    public void Dispose()
    {
        _admin?.Dispose();
        _httpClient.Dispose();
        _adminGate.Dispose();
        GC.SuppressFinalize(this);
    }
}
