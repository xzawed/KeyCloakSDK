using System.Text.Json;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Protocols;
using Microsoft.IdentityModel.Protocols.OpenIdConnect;
using Microsoft.IdentityModel.Tokens;

namespace Xzawed.Keycloak;

/// <summary>Options for hardened JWT validation. Defaults pin RS256 and a tight clock skew.</summary>
public sealed class JwtValidatorOptions
{
    /// <remarks>Not read: the validator checks <c>iss</c> against the <c>issuer</c> argument of its constructor. Kept, and
    /// still <c>required</c>, until the next major, where it is removed.</remarks>
    public required string Issuer { get; init; }
    public required IReadOnlyList<string> Audiences { get; init; }
    /// <summary>The algorithms a token's header may name (default <c>RS256</c>). An empty list is refused when the
    /// validator is built (<see cref="KeycloakConfigException"/>) — IdentityModel would read it as no pin at all — and so is a
    /// name the validator cannot verify with a public key (RS/PS/ES 256–512, plus ML-DSA-44/65/87 where the platform has ML-DSA; exact case).</summary>
    public IReadOnlyList<string> AllowedAlgorithms { get; init; } = new[] { "RS256" };
    public int ClockSkewSeconds { get; init; } = 30;
    public int RefreshIntervalSeconds { get; init; } = 30;
}

/// <summary>Hardened Keycloak access-token validator: algorithm pinning, none/unsigned rejection,
/// exact issuer, audience membership, required expiry, bounded clock skew, token type, DoS-safe rate-limited JWKS.</summary>
public sealed class JwtValidator
{
    /// <summary>The longest token either validation path accepts — an access token or the id_token of a code exchange.
    /// It is checked before anything else touches the token: before IdentityModel reads it and before the JWKS is
    /// loaded. 256,000 is IdentityModel's <c>TokenValidationParameters.DefaultMaximumTokenSizeInBytes</c>, which
    /// this lane already enforced without naming it; it is about 3.9 times the longest bearer Keycloak 26.6 accepts with
    /// default settings (65,459 bytes), so no token that server accepts is refused. The SDK checks it itself, with its
    /// own message, and sets the handler's limit to the same value so the two cannot drift apart.</summary>
    /// <remarks>⚠️ A plain decimal literal on purpose — the nine SDKs share this value and a cross-language guard reads
    /// this line.</remarks>
    internal const int MaxJwtBytes = 256000;

    /// <summary>The message of a validation that found no signing keys because the JWKS fetch failed; the fetch
    /// failure is its inner exception (<see cref="Refusal"/>).</summary>
    internal const string JwksFetchFailed = "JWKS fetch failed; no signing keys to validate the token";

    private static readonly JsonWebTokenHandler Handler = new() { MapInboundClaims = false, MaximumTokenSizeInBytes = MaxJwtBytes };
    private readonly TokenValidationParameters _tvp;

    /// <summary>The key store's last fetch failure. Never written on a validator built from parameters — it fetches nothing.</summary>
    internal LastFetchFailure FetchFailure { get; } = new();

    /// <summary>Production: the JWKS at <c>{issuer}/protocol/openid-connect/certs</c> (<see cref="OidcEndpoints.Jwks"/>) — no
    /// discovery document is read, so the keys never come from an endpoint a discovery document names; a key set is used for
    /// 300 seconds from the fetch that brought it and never after — the next validation fetches again and fails if that
    /// fetch fails; rate-limited refetch.</summary>
    /// <param name="issuer">Realm issuer URL; the JWKS address is assembled from it.</param>
    /// <param name="opts">Hardened validation options.</param>
    /// <param name="http">The client the JWKS is fetched with. It is read through a 51,200-byte cap
    /// whatever client is passed; every other limit — timeouts, redirects, <see cref="HttpClient.MaxResponseContentBufferSize"/>,
    /// how much of a refused document its handler drains to reuse the connection — is this client's own. Its
    /// <see cref="HttpClient.Timeout"/> bounds the whole document, body included, from when the request is sent.
    /// <c>KeycloakClient.Create</c> passes the client it builds.
    /// <para>⚠️ <c>HttpClientHandler</c> and <c>SocketsHttpHandler</c> follow redirects by default (<c>AllowAutoRedirect</c>
    /// is on, for up to 50 redirects — <c>MaxAutomaticRedirections</c>). A 302, 303, 307 or 308 on the JWKS then
    /// makes the validator load the keys the new location serves, another origin included, and accept
    /// tokens signed with them. Build the handler with <c>AllowAutoRedirect = false</c>, as <c>KeycloakClient.Create</c>
    /// does.</para></param>
    /// <exception cref="KeycloakConfigException"><see cref="JwtValidatorOptions.AllowedAlgorithms"/> is empty or null, or names
    /// an algorithm outside <see cref="SupportedSignatureAlgorithms"/>.</exception>
    [Obsolete("Follows redirects when the client's handler does, and then trusts the keys served there; use the constructor that takes an HttpMessageHandler, which turns them off. Removed in 2.0.")]
    public JwtValidator(string issuer, JwtValidatorOptions opts, HttpClient http)
        : this(issuer, OidcEndpoints.FromIssuer(issuer).Jwks, Checked(opts), http, null, null) { }

    /// <summary>As the constructor above, over your own handler: a redirected JWKS fetch fails instead of bringing keys from
    /// another address.</summary>
    /// <param name="issuer">Realm issuer URL; the JWKS address is assembled from it.</param>
    /// <param name="opts">Hardened validation options.</param>
    /// <param name="handler">The handler every request goes through. Redirects are turned off on it —
    /// <c>AllowAutoRedirect = false</c> is set on the <see cref="SocketsHttpHandler"/> or <see cref="HttpClientHandler"/> at the
    /// end of a chain of <see cref="DelegatingHandler"/>s, whatever it was built with — so give the SDK a handler of its own, which no
    /// other client is using.
    /// Everything else stays as you set it: TLS, proxy, connect timeout, pooling. A JWKS fetch ends within 30 seconds, body
    /// included (the default of <c>KeycloakConfig.ReadTimeoutMs</c>). The handler stays yours to dispose,
    /// after the last call. ⚠️ A handler of another kind is used as it is: on a <c>WinHttpHandler</c>, or one that follows
    /// redirects by itself, turn that off yourself.</param>
    /// <exception cref="KeycloakConfigException"><see cref="JwtValidatorOptions.AllowedAlgorithms"/> is refused, a
    /// <see cref="DelegatingHandler"/> in the chain has no inner handler, or the handler follows redirects and has already sent
    /// a request (or is disposed).</exception>
    public JwtValidator(string issuer, JwtValidatorOptions opts, HttpMessageHandler handler)
        : this(issuer, OidcEndpoints.FromIssuer(issuer).Jwks, Checked(opts), HttpTransport.ClientOver(handler), null, null) { }

    /// <summary>The public constructor's checks with the JWKS at <paramref name="jwksAddress"/> rather than under
    /// <paramref name="issuer"/> — <c>KeycloakClient.Create</c>: with <c>KeycloakConfig.FrontendUrl</c> set the issuer is the
    /// public one and the keys are still read from ServerUrl (<see cref="OidcEndpoints.Jwks"/>).</summary>
    internal JwtValidator(string issuer, string jwksAddress, JwtValidatorOptions opts, HttpClient http)
        : this(issuer, jwksAddress, Checked(opts), http, null, null) { }

    /// <summary>The JWS <c>alg</c> names this validator verifies with a public JWK, exact case — IdentityModel's pin compares
    /// ordinally. Measured on 8.25.0 by signing a real token with each and validating it against a stubbed JWKS
    /// (<c>UnsupportedSignatureAlgorithmTests</c>). ML-DSA-44/65/87 are members only where the platform has ML-DSA
    /// (<c>MLDsa.IsSupported</c>) — elsewhere every ML-DSA token is refused, so the name is too. Not here: <c>none</c>, every
    /// HS (a JWKS holds public keys only), EdDSA (IdentityModel reads no OKP key). A configured name outside it would refuse
    /// every token, so <see cref="KeycloakConfig.Normalized"/> and the public constructor refuse it.</summary>
    internal static readonly IReadOnlyList<string> SupportedSignatureAlgorithms =
        new[]
        {
            SecurityAlgorithms.RsaSha256, SecurityAlgorithms.RsaSha384, SecurityAlgorithms.RsaSha512,
            SecurityAlgorithms.RsaSsaPssSha256, SecurityAlgorithms.RsaSsaPssSha384, SecurityAlgorithms.RsaSsaPssSha512,
            SecurityAlgorithms.EcdsaSha256, SecurityAlgorithms.EcdsaSha384, SecurityAlgorithms.EcdsaSha512,
        }
        .Concat(System.Security.Cryptography.MLDsa.IsSupported
            ? new[] { SecurityAlgorithms.MlDsa44, SecurityAlgorithms.MlDsa65, SecurityAlgorithms.MlDsa87 }
            : Array.Empty<string>())
        .ToArray();

    /// <summary>Throws <c>unsupported signature algorithm: &lt;name&gt;</c> for the first name outside
    /// <see cref="SupportedSignatureAlgorithms"/>.</summary>
    internal static void RequireSupportedAlgorithms(IEnumerable<string> algorithms)
    {
        foreach (var alg in algorithms)
        {
            if (!SupportedSignatureAlgorithms.Contains(alg, StringComparer.Ordinal))
                throw new KeycloakConfigException($"unsupported signature algorithm: {alg}");
        }
    }

    // The public constructor's checks — the empty pin first, with its own message. The internal constructor keeps only the
    // empty check: tests reach the validator's own HS refusal through it with an HS pin.
    private static JwtValidatorOptions Checked(JwtValidatorOptions opts)
    {
        if (opts.AllowedAlgorithms is not { Count: > 0 })
            throw new KeycloakConfigException("AllowedAlgorithms must be non-empty");
        RequireSupportedAlgorithms(opts.AllowedAlgorithms);
        return opts;
    }

    /// <param name="issuer">Realm issuer URL; the JWKS address is assembled from it.</param>
    /// <param name="opts">Hardened validation options.</param>
    /// <param name="http">The client the JWKS is fetched with, as its caller passed it (the public
    /// constructor, or a test).</param>
    /// <param name="now">Clock seam (tests only): the key set's lifetime, the failure backoff and the refetch window.</param>
    /// <param name="jitter">Jitter seam (tests only).</param>
    internal JwtValidator(
        string issuer,
        JwtValidatorOptions opts,
        HttpClient http,
        Func<DateTimeOffset>? now,
        Func<double>? jitter)
        : this(issuer, OidcEndpoints.FromIssuer(issuer).Jwks, opts, http, now, jitter) { }

    /// <param name="issuer">The issuer a token's <c>iss</c> must equal.</param>
    /// <param name="jwksAddress">The JWKS the keys are read from — under ServerUrl, whatever <paramref name="issuer"/> is.</param>
    /// <param name="opts">Hardened validation options.</param>
    /// <param name="http">The client the JWKS is fetched with.</param>
    /// <param name="now">Clock seam (tests only).</param>
    /// <param name="jitter">Jitter seam (tests only).</param>
    internal JwtValidator(
        string issuer,
        string jwksAddress,
        JwtValidatorOptions opts,
        HttpClient http,
        Func<DateTimeOffset>? now,
        Func<double>? jitter)
    {
        // An empty or null ValidAlgorithms pins nothing in IdentityModel — every algorithm would pass the pin.
        if (opts.AllowedAlgorithms is not { Count: > 0 })
            throw new KeycloakConfigException("AllowedAlgorithms must be non-empty");
        _tvp = BuildParameters(issuer, opts);
        // ⚠️ Not HttpDocumentRetriever: it imposes no byte cap. The shared client's
        // MaxResponseContentBufferSize is the token-response cap (1 MiB, AuthClient.MaxTokenResponseBytes) and
        // does not reach a streamed read; set to 51,200 it would refuse large tokens. BoundedDocumentRetriever
        // caps only the JWKS.
        // https 강제는 키를 읽는 주소를 따른다 — FrontendUrl 이 https 이고 내부 ServerUrl 이 http 여도 JWKS 는 ServerUrl 에서 읽는다.
        // FrontendUrl 이 없으면 jwksAddress 는 issuer 로 시작하므로 판정이 오늘과 같다.
        var docRetriever = new BoundedDocumentRetriever(
            http,
            requireHttps: jwksAddress.StartsWith("https", StringComparison.OrdinalIgnoreCase));
        // A 200 with {"keys":[]} would otherwise replace a good configuration. The handler's
        // last-known-good fallback only hides that until the LKG entry expires (1h) — measured:
        // JwksEmptyKeysetTests.
        var keysRequired = new Microsoft.IdentityModel.Protocols.OpenIdConnect.Configuration.OpenIdConnectConfigurationValidator
        {
            MinimumNumberOfKeys = 1,
        };
        // The JWKS at the endpoint OidcEndpoints assembles from ServerUrl — never from a FrontendUrl issuer. No discovery
        // document is read (AssembledJwksConfigurationRetriever).
        // A key set is used for KeySetLifetime.JwksMaxAgeSeconds from the fetch that brought it, then never again.
        var lifetime = new KeySetLifetime(now);
        // Every fetch passes through here — cold load, reload, forced refetch — so a failed one is backed off here, and a
        // successful one starts its key set's lifetime here. The manager hides a failed refresh once a configuration is cached.
        // A failure is also remembered here (and cleared by a success): IdentityModel's handler swallows it, so a validation
        // left with no keys could not otherwise name it (Refusal).
        var retriever = new BackoffConfigurationRetriever(
            new AssembledJwksConfigurationRetriever(issuer), keysRequired, now, jitter, lifetime, FetchFailure);
        // The reload once a key set has expired is a cold load — on a new IdentityModel manager, the only cold one.
        var coldStart = new ColdStartConfigurationManager(
            () => new ConfigurationManager<OpenIdConnectConfiguration>(jwksAddress, retriever, docRetriever, keysRequired)
            {
                // Not the lifetime (KeySetLifetime): past this the manager serves what it holds while refreshing in the background.
                // A manager is started over once the key set served is JwksMaxAgeSeconds old, so this only comes due while forced
                // refetches keep serving newer sets over its own.
                AutomaticRefreshInterval = TimeSpan.FromHours(12),
                // Gates no refetch here (RequestRefresh never reaches this manager, see below). Kept for IdentityModel's
                // blocking mode — a host's AppContext switch — which paces a failed refresh with it.
                RefreshInterval = TimeSpan.FromSeconds(opts.RefreshIntervalSeconds),
            },
            lifetime);
        // The refetch a validation asks for — an unresolved kid, a bad signature — runs in the SDK, and that validation
        // waits for it: IdentityModel's manager ran it in the background, after the call that asked had already failed.
        // Its window is the same interval. A cold cache against a failing IdP is backed off separately (BackoffConfigurationManager)
        // — measured 20 validations → 40 requests.
        _tvp.ConfigurationManager = new ForcedRefetchConfigurationManager(
            new BackoffConfigurationManager(coldStart, now, jitter, FetchFailure),
            async () => await retriever.GetConfigurationAsync(jwksAddress, docRetriever, CancellationToken.None).ConfigureAwait(false),
            now,
            coldStart)
        {
            RefreshInterval = TimeSpan.FromSeconds(opts.RefreshIntervalSeconds),
            // Off: after a failed fetch the handler falls back to last-known-good, whose lifetime counts from the last token a
            // configuration validated, on the wall clock (an hour by default) — it would serve keys past their lifetime.
            UseLastKnownGoodConfiguration = false,
        };
    }

    internal JwtValidator(TokenValidationParameters tvp) => _tvp = tvp;

    /// <summary>Base parameters (everything except the key source). Callers add ConfigurationManager or IssuerSigningKey.</summary>
    internal static TokenValidationParameters BuildParameters(string issuer, JwtValidatorOptions opts) => new()
    {
        ValidAlgorithms = opts.AllowedAlgorithms.ToArray(),   // algorithm pin (reject header-chosen alg)
        RequireSignedTokens = true,                            // reject 'none'/unsigned
        RequireExpirationTime = true,                          // exp required
        ValidateLifetime = true,
        ClockSkew = TimeSpan.FromSeconds(opts.ClockSkewSeconds),
        ValidateIssuer = true,
        ValidIssuer = issuer,                                  // exact match
        ValidateAudience = true,
        ValidAudiences = opts.Audiences.ToArray(),             // membership (multi-aud safe)
        ValidateIssuerSigningKey = true,
    };

    /// <summary>The payload <c>typ</c> values of an access token (<c>org.keycloak.util.TokenUtil</c>) — the two Keycloak's own
    /// resource-side check accepts (<c>DPoPUtil.withDPoPVerifier</c>). The access path accepts only these, ignoring case
    /// (<see cref="RequireAccessToken"/>).</summary>
    private static readonly string[] AccessTokenTypes = { "Bearer", "DPoP" };

    /// <summary>The payload <c>typ</c> values Keycloak gives the tokens that are not access tokens
    /// (<c>org.keycloak.util.TokenUtil</c>): id_token, refresh, offline, back-channel logout and serialized id_token. Of the
    /// values the access path refuses, only these five (an exact match) are named in its message.</summary>
    private static readonly HashSet<string> NotAccessTokenTypes = new(StringComparer.Ordinal)
    {
        "ID", "Refresh", "Offline", "Logout", "Serialized-ID",
    };

    /// <summary>Validates an access token. After every other check, its kind is held to Keycloak's own resource-side
    /// allow-list: the payload <c>typ</c> must be a string equal to <c>Bearer</c> or <c>DPoP</c>, ignoring case — a token
    /// with no <c>typ</c>, a non-string one or any other value (an id_token's <c>ID</c>, <c>Refresh</c>, <c>Offline</c>,
    /// <c>Logout</c>, <c>Serialized-ID</c>, …) is refused.</summary>
    /// <param name="token">The compact JWT.</param>
    /// <param name="ct">Ends the call with <see cref="OperationCanceledException"/>: at once when it is already cancelled
    /// (nothing is fetched), or while validation waits on the IdP. A JWKS fetch already under way is not
    /// cancelled with it — it completes and fills the cache.</param>
    /// <exception cref="KeycloakTokenValidationException">The token is refused. When no signing keys could be loaded because
    /// the JWKS fetch failed, the message is "JWKS fetch failed; no signing keys to validate the token" and
    /// <see cref="Exception.InnerException"/> is that failure — or, inside the failure backoff, which makes no request, the
    /// backoff's <see cref="KeycloakTransportException"/>.</exception>
    public Task<ValidatedToken> ValidateAsync(string token, CancellationToken ct = default)
        => ValidateCoreAsync(token, _tvp, RequireAccessToken, ct);

    /// <summary>Validates with every check of <see cref="ValidateAsync"/> except the audience, which must contain
    /// <paramref name="audience"/> instead of the configured one, and the token type. The id_token path — its public entry is
    /// <c>AuthClient.ValidateIdTokenAsync</c>, which the code exchange calls too: an id_token's <c>aud</c> MUST contain the
    /// client id (OIDC Core §2, §3.1.3.7), whatever audience access tokens are held to. In place of the access path's
    /// token-type allow-list it checks the kind — the payload <c>typ</c> must be exactly <c>ID</c>
    /// (<see cref="RequireIdToken"/>) — and then the authorized party (<see cref="RequireAuthorizedParty"/>).</summary>
    internal Task<ValidatedToken> ValidateForAudienceAsync(string token, string audience, CancellationToken ct = default)
        => ValidateCoreAsync(token, ParametersForAudience(audience), jwt =>
        {
            RequireIdToken(jwt);
            RequireAuthorizedParty(jwt, audience);
        }, ct);

    /// <summary>The access path's last check — an allow-list (registry access-token-typ-deny-list), as Keycloak's own
    /// resource-side check is: <c>TokenVerifier.TokenTypeCheck</c> compares ignoring case and refuses a missing
    /// <c>typ</c>, and <c>DPoPUtil.withDPoPVerifier</c> allows <c>Bearer</c> and <c>DPoP</c>. The payload <c>typ</c> must be
    /// a JSON string equal to one of <see cref="AccessTokenTypes"/> ignoring case — Keycloak writes <c>bearer</c> under the
    /// client option "use lower-case bearer type in token responses". An id_token, a back-channel logout token and a JARM
    /// authorization response (no <c>typ</c>; iss = the realm, aud = the client id) are all signed by the realm key and can
    /// pass every other check of the default configuration; only the kind tells them apart. A <c>typ</c> that is exactly
    /// one of <see cref="NotAccessTokenTypes"/> keeps its message (the value quoted is one of those five constants); anything
    /// else gets one constant message — the token's own <c>typ</c> is never echoed.</summary>
    private static void RequireAccessToken(JsonWebToken jwt)
    {
        // The payload claim — JsonWebToken.Typ is the JOSE header's. Only a JSON string can match. OrdinalIgnoreCase equals an
        // ASCII-case-insensitive comparison for these two words (no non-ASCII character case-maps onto their letters).
        if (jwt.TryGetPayloadValue<object>("typ", out var typ) && typ is string kind)
        {
            if (AccessTokenTypes.Any(t => string.Equals(kind, t, StringComparison.OrdinalIgnoreCase)))
                return;
            if (NotAccessTokenTypes.Contains(kind))
                throw new KeycloakTokenValidationException($"not an access token (typ \"{kind}\")");
        }
        throw new KeycloakTokenValidationException("not an access token (typ is not Bearer or DPoP)");
    }

    /// <summary>The id_token path's last check — OIDC Core §3.1.3.7 steps 4–5: an id_token with more than one audience
    /// must carry <c>azp</c>, and an <c>azp</c> that is present must be the client id. Not on the access path: an access
    /// token's <c>azp</c> is the client that requested it and legitimately differs from its audience.</summary>
    /// <remarks>IdentityModel reads <c>azp</c> as a string and refuses a token whose <c>azp</c> is another JSON type while
    /// reading it, so a present <c>azp</c> here is a string or JSON null — null is not the client id.</remarks>
    private static void RequireAuthorizedParty(JsonWebToken jwt, string clientId)
    {
        if (jwt.TryGetPayloadValue<object>("azp", out var azp))
        {
            if (azp is not string party || !string.Equals(party, clientId, StringComparison.Ordinal))
                throw new KeycloakTokenValidationException("azp does not match the client id");
        }
        else if (jwt.Audiences.Skip(1).Any())
        {
            throw new KeycloakTokenValidationException("azp is required when aud has more than one value");
        }
    }

    /// <summary>The id_token path's first own check, before <see cref="RequireAuthorizedParty"/> — being an id_token is the
    /// azp rule's premise, so a token that breaks both rules gets this message — and an allow-list: the payload <c>typ</c>
    /// must be exactly the string <c>ID</c> (ordinal). Keycloak types every id_token so; an access token (<c>Bearer</c> —
    /// <c>bearer</c> under a client option) can name the client in both <c>aud</c> and <c>azp</c> and pass every other check
    /// here, which a deny-list of <c>Bearer</c> would miss in lower case. Absent, not a JSON string, or any other string is
    /// refused. The message is constant: the <c>typ</c> is the token's choice and is not echoed (nor is <c>azp</c>).</summary>
    private static void RequireIdToken(JsonWebToken jwt)
    {
        // The payload claim — JsonWebToken.Typ is the JOSE header's. Only a JSON string can match: a number, an array (even
        // ["ID"]), an object or JSON null cannot.
        if (!(jwt.TryGetPayloadValue<object>("typ", out var typ) && typ is string kind && string.Equals(kind, "ID", StringComparison.Ordinal)))
            throw new KeycloakTokenValidationException("not an id_token (typ is not \"ID\")");
    }

    /// <summary>A copy of the parameters that differs only in the audience.</summary>
    /// <remarks>⚠️ <c>Clone()</c> keeps the key source by reference, and that is what keeps ONE key store: the copy
    /// holds the same <c>ConfigurationManager</c> (JWKS cache and its lifetime, 30s refresh gate, cold-cache backoff) and
    /// the same <c>IssuerSigningKey</c>. Never build a second validator from the options for this — it would fetch and
    /// cache the JWKS on its own. (The audience list, by contrast, is copied — measured on 8.23.0 — so setting it here
    /// cannot retarget access-token validation.) <c>ValidAudience</c> is cleared because IdentityModel accepts it in
    /// addition to <c>ValidAudiences</c>, and <c>AudienceValidator</c> because IdentityModel consults it INSTEAD of
    /// <c>ValidAudiences</c> — the base parameters' audience policy must not carry over (measured:
    /// <c>Id_token_audience_ignores_the_base_audience_policy</c>).</remarks>
    internal TokenValidationParameters ParametersForAudience(string audience)
    {
        var tvp = _tvp.Clone();
        tvp.ValidateAudience = true;
        tvp.AudienceValidator = null;
        tvp.ValidAudience = null;
        tvp.ValidAudiences = new[] { audience };
        return tvp;
    }

    /// <param name="token">The compact JWT.</param>
    /// <param name="tvp">The parameters of the path — access or id_token.</param>
    /// <param name="lastCheck">The path's own checks, run once every shared one has passed (<see cref="RequireAccessToken"/>,
    /// or <see cref="RequireIdToken"/> then <see cref="RequireAuthorizedParty"/>).</param>
    /// <param name="ct">See <see cref="ValidateAsync"/>.</param>
    private async Task<ValidatedToken> ValidateCoreAsync(
        string token, TokenValidationParameters tvp, Action<JsonWebToken> lastCheck, CancellationToken ct)
    {
        // IdentityModel's ValidateTokenAsync takes no token (measured: a cancelled one still validated). Check it first so
        // a cancelled call starts nothing, then stop WAITING when it fires — the work itself runs on: a configuration fetch
        // it began is on CancellationToken.None and still fills the cache, so cancelling never wastes the refetch window.
        ct.ThrowIfCancellationRequested();
        // Length before anything touches the token (MaxJwtBytes). Length counts UTF-16 units; a genuine JWT is ASCII, so
        // units, code points and bytes agree on it.
        if (token is { Length: > MaxJwtBytes })
            throw new KeycloakTokenValidationException($"token exceeds {MaxJwtBytes} bytes");
        // ⚠️ An HS (symmetric) signature is never verified, even when the configuration allows it (registry
        // hs-refusal-rests-on-libraries): this SDK's keys come only from the JWKS, a public document, so the only thing an
        // HMAC secret could be is a published value. IdentityModel refused an allowed HS token only after loading the keys
        // (measured: discovery and the JWKS fetched twice, then IDX10511), so the SDK reads the header alg itself and refuses
        // an HS one that the ValidAlgorithms pin lets through here, before any JWKS fetch or refetch. An alg the
        // pin refuses keeps IdentityModel's path and wording. Overlaps the oct drop (BackoffConfigurationRetriever).
        var header = Header(token);
        var alg = header?.Alg;
        if (alg is not null && alg.StartsWith("HS", StringComparison.Ordinal) && PinAllows(tvp, alg))
            throw new KeycloakTokenValidationException($"algorithm not allowed: {alg} (a JWKS holds public keys only)");
        // A header with no string kid is refused here too, before any JWKS fetch or refetch, as an unknown kid (registry
        // kid-missing-divergent): Keycloak writes one on every token, and a refetch cannot add one. Left to IdentityModel, a
        // kid-less token whose signature no cached key verified asked for a forced refetch.
        if (header is not null && alg is not null && PinAllows(tvp, alg) && !HasStringKid(header))
            throw UnknownKid();
        // crit names header parameters the verifier must understand (RFC 7515 §4.1.11). This SDK understands none, so a header
        // that has one is refused whatever its value — IdentityModel ignores it. The names are the token's: not quoted.
        if (header is not null && alg is not null && PinAllows(tvp, alg) && header.TryGetHeaderValue<object>("crit", out _))
            throw new KeycloakTokenValidationException("critical header parameters are not supported");
        var closedWindow = (tvp.ConfigurationManager as ForcedRefetchConfigurationManager)?.WatchClosedWindow();
        var result = await ResultAsync(token, tvp).WaitAsync(ct).ConfigureAwait(false);
        if (!result.IsValid)
            throw Refusal(result.Exception, alg is not null && PinAllows(tvp, alg), closedWindow?.Value == true);

        var jwt = (JsonWebToken)result.SecurityToken;
        RequireKidSelectedKey(jwt);
        if (!ExpIsNumber(Base64UrlEncoder.DecodeBytes(jwt.EncodedPayload)))
            throw new KeycloakTokenValidationException("payload is not a JSON object with a numeric exp");
        lastCheck(jwt);
        var claims = result.Claims.ToDictionary(kv => kv.Key, kv => (object?)kv.Value); // matches IntrospectAsync projection; no CS8620
        return new ValidatedToken(
            Subject: jwt.Subject,
            Audience: jwt.Audiences.ToArray(),
            Issuer: jwt.Issuer,
            ExpiresAt: jwt.TryGetPayloadValue<long>("exp", out var exp) ? exp : null,
            IssuedAt: jwt.TryGetPayloadValue<long>("iat", out var iat) ? iat : null,
            Claims: claims);
    }

    /// <summary>The header <c>kid</c> picks the key, as in the other eight: the key that verified the signature must be the
    /// one whose <c>kid</c> equals the header's (ordinal), and a header with no string <c>kid</c> is refused. A token
    /// refused here gets the unresolved kid's message and inner type, the IDX code included.</summary>
    /// <remarks>⚠️ Not <c>TryAllIssuerSigningKeys = false</c>: IdentityModel then reports an unmatched kid as IDX10500 — no
    /// signing keys — which <see cref="Refusal"/> reads as a failed fetch's (measured). Its default tries every key of the
    /// set when none has the header's kid (or the header has none) and accepted whichever verified (registry
    /// dotnet-unknown-kid-any-key) — only a holder of a realm signing key can make such a token, since the kid is signed.</remarks>
    private static void RequireKidSelectedKey(JsonWebToken jwt)
    {
        if (!(jwt.TryGetHeaderValue<string>("kid", out var kid) && kid is not null
              && string.Equals(jwt.SigningKey?.KeyId, kid, StringComparison.Ordinal)))
            throw UnknownKid();
    }

    /// <summary>Whether the header carries a <c>kid</c> that is a non-empty JSON string.</summary>
    // IdentityModel reads a string exp ("9999999999") as a number and keeps only the number, so the payload itself is read again.
    // Every top-level exp counts — a repeated member included. IdentityModel stops at the object's end: bytes after it throw here.
    private static bool ExpIsNumber(byte[] payload)
    {
        var reader = new Utf8JsonReader(payload);
        try
        {
            while (reader.Read())
            {
                if (reader.TokenType == JsonTokenType.PropertyName && reader.CurrentDepth == 1 && reader.ValueTextEquals("exp"u8)
                    && reader.Read() && reader.TokenType != JsonTokenType.Number)
                    return false;
            }
            return true;
        }
        catch (JsonException)
        {
            return false;
        }
    }

    private static bool HasStringKid(JsonWebToken jwt) => jwt.TryGetHeaderValue<string>("kid", out var kid) && kid is { Length: > 0 };

    /// <summary>The unresolved kid's refusal — its message and inner type, the IDX code included.</summary>
    private static KeycloakTokenValidationException UnknownKid() =>
        new("IDX10503: unknown kid", new SecurityTokenSignatureKeyNotFoundException("IDX10503"));

    /// <summary>The error for IdentityModel's negative verdict. IDX10500 — no signing keys at all — after a failed
    /// JWKS fetch is that fetch's failure: <see cref="JwksFetchFailed"/>, caused by the key store's last fetch
    /// failure (a timeout, an HTTP status, a body that is not JSON, a refused connection — or, inside the failure backoff,
    /// the backoff's refusal). IdentityModel's handler swallows that failure and validates with no keys, so otherwise all of
    /// them read the same IDX10500. Every other verdict of a kind <see cref="Refused"/> names is that kind's fixed message;
    /// any other keeps IdentityModel's message and chain.</summary>
    /// <param name="cause">IdentityModel's exception.</param>
    /// <param name="pinnedAlg">Whether the header <c>alg</c> is one the pin lets through — IdentityModel reports both a pin
    /// violation and a bad signature as IDX10511.</param>
    /// <param name="closedWindow">Whether the refetch this validation asked for was turned down by the closed window.</param>
    /// <remarks>⚠️ The type is <see cref="SecurityTokenSignatureKeyNotFoundException"/> for IDX10503 too (keys present, none
    /// matched); only IDX10500 means none were there. ⚠️ IdentityModel hides PII in its own message but nests a JSON parse
    /// error that quotes the decoded header or payload — the constructor scrubs every chain, a fetch failure's included
    /// (<see cref="ErrorCause"/>); the message is taken the same way.</remarks>
    private KeycloakTokenValidationException Refusal(Exception? cause, bool pinnedAlg, bool closedWindow)
    {
        if (cause is SecurityTokenSignatureKeyNotFoundException
            && cause.Message.StartsWith("IDX10500:", StringComparison.Ordinal)
            && FetchFailure.Value is { } fetch)
            return new KeycloakTokenValidationException(JwksFetchFailed, fetch);
        if (cause is not null && Refused(cause, pinnedAlg, closedWindow) is { } refused)
            return refused;
        return new KeycloakTokenValidationException(cause is { } rex ? ErrorCause.MessageOf(rex) : "invalid token", cause);
    }

    /// <summary>A refusal of a kind whose IdentityModel message can quote what the token chose — the <c>kid</c> (IDX10503,
    /// and IDX10511 with a raw line break), the <c>iss</c> (IDX10205), the <c>exp</c> and <c>nbf</c> (IDX10223, IDX10222) — as
    /// that kind's fixed message, IDX code first. The inner exception keeps IdentityModel's type, carrying only that code,
    /// so a consumer matching on the type still can; the token's values reach neither. Null for any other kind.</summary>
    private static KeycloakTokenValidationException? Refused(Exception cause, bool pinnedAlg, bool closedWindow)
    {
        var code = IdxCode(cause.Message);
        (string Kind, Exception Inner)? kind = cause switch
        {
            SecurityTokenSignatureKeyNotFoundException when code == "IDX10500" =>
                ("no signing keys", new SecurityTokenSignatureKeyNotFoundException(code)),
            SecurityTokenSignatureKeyNotFoundException => (closedWindow ? "unknown kid (refetch rate-limited)" : "unknown kid",
                new SecurityTokenSignatureKeyNotFoundException(code)),
            SecurityTokenInvalidSignatureException => (pinnedAlg ? "signature invalid" : "algorithm not allowed",
                new SecurityTokenInvalidSignatureException(code)),
            SecurityTokenInvalidIssuerException => ("issuer mismatch", new SecurityTokenInvalidIssuerException(code)),
            SecurityTokenInvalidAudienceException => ("audience mismatch", new SecurityTokenInvalidAudienceException(code)),
            SecurityTokenExpiredException => ("token expired", new SecurityTokenExpiredException(code)),
            SecurityTokenNotYetValidException => ("token not yet valid", new SecurityTokenNotYetValidException(code)),
            SecurityTokenNoExpirationException => ("exp missing", new SecurityTokenNoExpirationException(code)),
            SecurityTokenInvalidLifetimeException => ("invalid lifetime", new SecurityTokenInvalidLifetimeException(code)),
            _ => null,
        };
        return kind is { } k ? new KeycloakTokenValidationException($"{code}: {k.Kind}", k.Inner) : null;
    }

    /// <summary>The <c>IDXnnnnn</c> code an IdentityModel message starts with, or <c>IDX?</c> when it starts with none.</summary>
    private static string IdxCode(string message)
    {
        var end = message.IndexOf(':', StringComparison.Ordinal);
        return end > 3 && message.StartsWith("IDX", StringComparison.Ordinal) && message[3..end].All(char.IsAsciiDigit)
            ? message[..end]
            : "IDX?";
    }

    /// <summary>The token as IdentityModel reads it — for its header <c>alg</c> and <c>kid</c> — or null when it cannot read it — that verdict stays
    /// IdentityModel's (<see cref="ResultAsync"/> converts it).</summary>
    private static JsonWebToken? Header(string token)
    {
        try
        {
            return new JsonWebToken(token);
        }
        catch (Exception)
        {
            return null;
        }
    }

    /// <summary>Whether the <c>ValidAlgorithms</c> pin lets <paramref name="alg"/> through, as IdentityModel applies it: null
    /// or empty pins nothing, otherwise an ordinal match (measured on 8.23.0).</summary>
    private static bool PinAllows(TokenValidationParameters tvp, string alg)
        => tvp.ValidAlgorithms is not { } pinned || !pinned.Any() || pinned.Contains(alg, StringComparer.Ordinal);

    /// <summary>IdentityModel's verdict, with anything it throws already an SDK error — so the caller's
    /// <see cref="Task.WaitAsync(CancellationToken)"/> is the only source of <see cref="OperationCanceledException"/>.</summary>
    private static async Task<TokenValidationResult> ResultAsync(string token, TokenValidationParameters tvp)
    {
        try
        {
            return await Handler.ValidateTokenAsync(token, tvp).ConfigureAwait(false);
        }
        catch (Exception ex) // malformed token (SecurityTokenMalformedException) still throws from parse
        {
            throw new KeycloakTokenValidationException(ErrorCause.MessageOf(ex), ex);
        }
    }
}
