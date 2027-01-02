using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Duende.IdentityModel;
using Duende.IdentityModel.Client;

namespace Xzawed.Keycloak;

/// <summary>OIDC/OAuth2 facade wrapping Duende.IdentityModel. Also serves as the default
/// client-credentials <c>ITokenSource</c> for the admin facade.</summary>
public sealed class AuthClient : ITokenSource
{
    /// <summary>The most bytes of a token, introspection or logout response the SDK's own client buffers — 1 MiB.</summary>
    /// <remarks>
    /// <para><c>KeycloakClient.Create</c> sets it as <see cref="HttpClient.MaxResponseContentBufferSize"/> on the client it
    /// builds, so it bounds every lane that reads one of those responses — the three grants, introspection, logout and the
    /// admin facade's own token fetch (which goes through this class). Above it the call fails with
    /// <see cref="KeycloakTransportException"/> and the body is not kept. An admin REST success body is not capped — the admin
    /// facade builds a separate client — while an admin error body is cut at this many bytes (<c>AdminResponseBody</c>).
    /// The JWKS is read as a stream with its own 51,200-byte cap.</para>
    /// <para>Sixteen times the longest bearer Keycloak 26.6 accepts with its default settings (65,459 bytes, measured), so
    /// the cap never refuses a token the server would take. The transport does not decode a content-encoding here
    /// (<c>AutomaticDecompression</c> is off), so the bytes counted are the bytes received.</para>
    /// </remarks>
    internal const int MaxTokenResponseBytes = 1048576;

    private readonly KeycloakConfig _cfg;
    private readonly OidcEndpoints _ep;
    private readonly JwtValidator _validator;
    private readonly HttpClient _http;
    private readonly TokenEndpointInvoker _tokenEndpoint;   // every token and introspection request goes out through it

    /// <param name="cfg">Normalized configuration.</param>
    /// <param name="ep">The realm's endpoints.</param>
    /// <param name="validator">The validator for access tokens and id_tokens.</param>
    /// <param name="http">The client every call goes through. ⚠️ It brings its own response limit: the 1,048,576-byte cap
    /// on token, introspection and logout responses is set only on a client the SDK builds itself, and a
    /// client passed here keeps whatever <see cref="HttpClient.MaxResponseContentBufferSize"/> it has (the .NET default is
    /// <see cref="int.MaxValue"/> bytes) — and its handler's own drain: after a refused response the .NET default handler
    /// reads up to 1 MiB more of it to reuse the connection, which the SDK's own handler does not.
    /// <para>⚠️ Its redirect handling is used as-is too, and <c>HttpClientHandler</c> and <c>SocketsHttpHandler</c> follow
    /// redirects by default (<c>AllowAutoRedirect</c> is on, for up to 50 redirects — <c>MaxAutomaticRedirections</c>): a
    /// 302, 303, 307 or 308 is followed, to another origin as well, and the SDK uses the answer it gets there. On a 307 or
    /// 308 the form body is sent again — the authorization code and PKCE <c>code_verifier</c>, the <c>refresh_token</c>,
    /// the token being introspected, or the logout's <c>client_secret</c> and <c>refresh_token</c>. The
    /// <c>Authorization</c> header, which carries the client secret on the grants and introspection, is not sent again.
    /// Build the handler with <c>AllowAutoRedirect = false</c>, as <c>KeycloakClient.Create</c> does. The
    /// JWKS are fetched with the client given to <paramref name="validator"/>, where a followed redirect decides which keys
    /// are trusted — see <see cref="JwtValidator"/>.</para></param>
    [Obsolete("Follows redirects when the client's handler does, which re-sends codes, tokens and the client secret; use the constructor that takes an HttpMessageHandler, which turns them off. Removed in 2.0.")]
    public AuthClient(KeycloakConfig cfg, OidcEndpoints ep, JwtValidator validator, HttpClient http)
        : this(http, cfg, ep, validator) { }

    /// <summary>A client over your own handler, for a proxy or a handler of yours. Without one, use
    /// <c>KeycloakClient.Create</c>.</summary>
    /// <param name="cfg">The configuration, checked as <c>KeycloakClient.Create</c> checks it. Its <c>ReadTimeoutMs</c> bounds
    /// every call; its <c>ConnectTimeoutMs</c>, <c>TrustedRootCertificates</c> and <c>ClientCertificates</c> are checked but
    /// not applied — they are the handler's.</param>
    /// <param name="ep">The realm's endpoints.</param>
    /// <param name="validator">The validator for access tokens and id_tokens. It fetches the JWKS through the handler it was
    /// given itself.</param>
    /// <param name="handler">The handler every request goes through. Redirects are turned off on it —
    /// <c>AllowAutoRedirect = false</c> is set on the <see cref="SocketsHttpHandler"/> or <see cref="HttpClientHandler"/> at the
    /// end of a chain of <see cref="DelegatingHandler"/>s, whatever it was built with — so give the SDK a handler of its own, which no
    /// other client is using.
    /// Everything else stays as you set it: TLS, proxy, connect timeout, pooling. Token, introspection and logout responses are capped at
    /// 1,048,576 bytes. The handler stays yours to dispose,
    /// after the last call. ⚠️ A handler of another kind is used as it is: on a <c>WinHttpHandler</c>, or one that follows
    /// redirects by itself, turn that off yourself.</param>
    /// <exception cref="KeycloakConfigException"><paramref name="cfg"/> is refused, a <see cref="DelegatingHandler"/> in the
    /// chain has no inner handler, or the handler follows redirects and has already sent a request (or is disposed).</exception>
    public AuthClient(KeycloakConfig cfg, OidcEndpoints ep, JwtValidator validator, HttpMessageHandler handler)
        : this(HttpTransport.ClientOver(handler, (cfg = cfg.Normalized()).ReadTimeoutMs), cfg, ep, validator) { }

    internal AuthClient(HttpClient http, KeycloakConfig cfg, OidcEndpoints ep, JwtValidator validator)
    {
        _cfg = cfg; _ep = ep; _validator = validator; _http = http;
        _tokenEndpoint = new TokenEndpointInvoker(http);
    }

    /// <summary>Starts a PKCE (S256) authorization-code flow. Synchronous — no network. <c>scope</c> is always
    /// <c>openid</c> once, first, then the configured scopes in order.</summary>
    /// <exception cref="KeycloakConfigException"><paramref name="redirectUri"/> is not an absolute URI, has a fragment, holds
    /// a character a URI cannot, or has a shape Keycloak's URI parser refuses (RFC 6749 §3.1.2, RFC 3986 §2).</exception>
    public AuthorizationRequest CreateAuthorizationRequest(string redirectUri)
    {
        RedirectUri.Require(redirectUri);   // 검사만 한다 — 고치지 않는다(RedirectUri.cs)
        return BuildAuthorizationRequest(redirectUri, extra: null);
    }

    /// <summary><see cref="CreateAuthorizationRequest(string)"/> with extra query parameters on the authorization URL —
    /// <c>login_hint</c>, <c>prompt</c>, <c>kc_idp_hint</c>, <c>ui_locales</c>, <c>acr_values</c>, <c>max_age</c>,
    /// <c>claims</c>, <c>kc_action</c> and any other name the server knows. Each value is percent-encoded and arrives exactly
    /// as given; an empty one is sent as <c>name=</c>. Synchronous — no network.</summary>
    /// <param name="redirectUri">The callback; checked first, as in the overload without extra parameters.</param>
    /// <param name="extraParams">Names and values, judged entry by entry in the order they are enumerated (once), before
    /// anything is generated. An empty sequence adds none; null is refused.</param>
    /// <exception cref="KeycloakConfigException"><paramref name="redirectUri"/> is refused as in the other overload;
    /// <paramref name="extraParams"/> is null; a name is not one or more of <c>A-Z a-z 0-9 . _ ~ -</c>; a name is one the SDK
    /// sets itself or that must not be on this URL, ignoring case (<c>response_type</c>, <c>client_id</c>,
    /// <c>redirect_uri</c>, <c>scope</c>, <c>state</c>, <c>nonce</c>, <c>code_challenge</c>, <c>code_challenge_method</c>,
    /// <c>request</c>, <c>request_uri</c>, <c>response_mode</c>, <c>client_secret</c>, <c>client_assertion</c>,
    /// <c>client_assertion_type</c>, <c>code_verifier</c>); a name is given twice, ignoring case; or a value is null or holds
    /// an unpaired surrogate. The message never quotes a value.</exception>
    public AuthorizationRequest CreateAuthorizationRequest(string redirectUri, IEnumerable<KeyValuePair<string, string>> extraParams)
    {
        RedirectUri.Require(redirectUri);
        return BuildAuthorizationRequest(redirectUri, ExtraAuthorizationParameters.Require(extraParams));
    }

    // 두 공개 메서드의 몸통 — redirectUri 와 extra 는 이미 검사한 것이다(RedirectUri.cs · ExtraAuthorizationParameters.cs).
    private AuthorizationRequest BuildAuthorizationRequest(string redirectUri, Parameters? extra)
    {
        var codeVerifier = CryptoRandom.CreateUniqueId(32, CryptoRandom.OutputFormat.Base64Url);
        var codeChallenge = Base64Url(SHA256.HashData(Encoding.ASCII.GetBytes(codeVerifier)));
        var state = CryptoRandom.CreateUniqueId(16, CryptoRandom.OutputFormat.Base64Url);
        var nonce = CryptoRandom.CreateUniqueId(16, CryptoRandom.OutputFormat.Base64Url);
        // openid 가 없으면 Keycloak 이 id_token 을 주지 않아 nonce 교환이 늘 실패한다 — 정확한 openid 를 맨 앞에 한 번, 이어서
        // 공백으로 나눈 토큰을 순서대로(빈 토큰·openid 제외). 아홉 언어가 같은 문자열을 낸다(Rust 는 openidconnect 가 맨 앞에 붙인다).
        var scope = string.Join(' ', _cfg.Scopes
            .SelectMany(s => s.Split(' '))
            .Where(t => t.Length > 0 && t != "openid")
            .Prepend("openid"));

        var url = new RequestUrl(_ep.Authorization).CreateAuthorizeUrl(
            clientId: _cfg.ClientId,
            responseType: OidcConstants.ResponseTypes.Code,
            scope: scope,
            redirectUri: redirectUri,
            state: state,
            nonce: nonce,
            codeChallenge: codeChallenge,
            codeChallengeMethod: OidcConstants.CodeChallengeMethods.Sha256,
            extra: extra);

        return new AuthorizationRequest(url, codeVerifier, state, nonce);
    }

    /// <summary>Where the grants and introspection put the client's credentials. With a secret: HTTP Basic, as always. With
    /// none (a public client, or <see cref="ClientAuthentication.TlsClientAuth"/>): <c>client_id</c> alone in the form — Duende's
    /// default style sent Basic <c>id:</c> there, which Keycloak's <c>client-x509</c> authenticator refuses (400 on the grant,
    /// 401 on introspection, measured on 26.6). With <see cref="ClientCredentialStyle.PostBody"/> and a null secret Duende adds
    /// no <c>client_secret</c> field (<c>TlsClientAuthTests</c>).</summary>
    private ClientCredentialStyle CredentialStyle =>
        _cfg.ClientSecret is null ? ClientCredentialStyle.PostBody : ClientCredentialStyle.AuthorizationHeader;

    /// <summary>The <c>client_assertion</c> for one request under <see cref="ClientAuthentication.PrivateKeyJwt"/> — signed
    /// fresh on every call, never cached (a reused jti is refused, measured on Keycloak 26.6); its audience is the realm issuer
    /// the validator expects in <c>iss</c> (the frontend one when <see cref="KeycloakConfig.FrontendUrl"/> is set). An empty
    /// <see cref="ClientAssertion"/> otherwise, which Duende leaves out of the form. With <see cref="CredentialStyle"/>
    /// <see cref="ClientCredentialStyle.PostBody"/> (a secret is refused in this mode) Duende sends the two fields and
    /// <c>client_id</c>, no <c>Authorization</c> header (<c>PrivateKeyJwtTests</c>).</summary>
    /// <exception cref="KeycloakAuthException">Signing failed — <c>private_key_jwt client assertion could not be signed</c>.</exception>
    private ClientAssertion Assertion() => _cfg.ClientAuthentication is PrivateKeyJwtAuthentication pk
        ? new ClientAssertion { Type = PrivateKeyJwtAuthentication.AssertionType, Value = pk.CreateAssertion(_cfg.ClientId, _ep.Issuer) }
        : new ClientAssertion();

    public async Task<TokenSet> ClientCredentialsTokenAsync(CancellationToken ct = default)
    {
        var issuedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var assertion = Assertion();
        TokenResponse resp;
        try
        {
            resp = await _tokenEndpoint.RequestClientCredentialsTokenAsync(new ClientCredentialsTokenRequest
            {
                Address = _ep.Token,
                ClientId = _cfg.ClientId,
                ClientSecret = _cfg.ClientSecret,
                ClientCredentialStyle = CredentialStyle,
                ClientAssertion = assertion,
                Scope = _cfg.Scopes.Count > 0 ? string.Join(' ', _cfg.Scopes) : null,
            }, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException ex) when (ex.InnerException is TimeoutException)
        {
            throw new KeycloakTransportException("token request timed out", ex);
        }
        return ToTokenSet(resp, "Client credentials grant failed", issuedAt, _cfg.ClientSecret, assertion.Value);
    }

    public async Task<TokenSet> ExchangeCodeAsync(string code, string redirectUri, string codeVerifier,
                                                  string? nonce = null, CancellationToken ct = default)
    {
        var issuedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var assertion = Assertion();
        TokenResponse resp;
        try
        {
            resp = await _tokenEndpoint.RequestAuthorizationCodeTokenAsync(new AuthorizationCodeTokenRequest
            {
                Address = _ep.Token,
                ClientId = _cfg.ClientId,
                ClientSecret = _cfg.ClientSecret,
                ClientCredentialStyle = CredentialStyle,
                ClientAssertion = assertion,
                Code = code,
                RedirectUri = redirectUri,
                CodeVerifier = codeVerifier,
            }, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException ex) when (ex.InnerException is TimeoutException)
        {
            throw new KeycloakTransportException("token request timed out", ex);
        }
        var tokens = ToTokenSet(resp, "Authorization code exchange failed", issuedAt, _cfg.ClientSecret, code, codeVerifier,
                                assertion.Value);

        // NONCE: Duende does not auto-validate the id_token (unlike openid-client). Fully validate it with
        // ValidateIdTokenAsync — the one id_token check, public too (signature/alg pin/iss/exp on the hardened
        // validator's one ConfigurationManager — the same JWKS cache, refresh gate and backoff as ValidateAsync —
        // but aud against ClientId, never KeycloakConfig.ExpectedAudience: an id_token's aud MUST contain the
        // client_id (OIDC Core §2, §3.1.3.7), and ExpectedAudience restricts access tokens only; typ exactly "ID"
        // instead of the access-token typ allow-list (Bearer · DPoP), and then azp against ClientId too)
        // and then check the nonce claim. Fails CLOSED when a nonce was supplied
        // (CreateAuthorizationRequest always issues one), matching the Node posture —
        // a missing id_token must throw, NOT silently skip validation (an attacker could otherwise strip
        // the id_token to bypass the nonce binding).
        if (nonce is not null)
        {
            if (tokens.IdToken is not { } idToken)
                throw new KeycloakAuthException("id_token missing for nonce validation");
            ValidatedToken idt;
            try { idt = await ValidateIdTokenAsync(idToken, ct).ConfigureAwait(false); }
            catch (KeycloakTokenValidationException ex) { throw new KeycloakAuthException("id_token validation failed", ex); }
            if (!idt.Claims.TryGetValue("nonce", out var n) || n as string != nonce)
                throw new KeycloakAuthException("id_token nonce mismatch");
        }
        return tokens;
    }

    public async Task<TokenSet> RefreshAsync(string refreshToken, CancellationToken ct = default)
    {
        var issuedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var assertion = Assertion();
        TokenResponse resp;
        try
        {
            resp = await _tokenEndpoint.RequestRefreshTokenAsync(new RefreshTokenRequest
            {
                Address = _ep.Token,
                ClientId = _cfg.ClientId,
                ClientSecret = _cfg.ClientSecret,
                ClientCredentialStyle = CredentialStyle,
                ClientAssertion = assertion,
                RefreshToken = refreshToken,
            }, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException ex) when (ex.InnerException is TimeoutException)
        {
            throw new KeycloakTransportException("token request timed out", ex);
        }
        return ToTokenSet(resp, "Token refresh failed", issuedAt, _cfg.ClientSecret, refreshToken, assertion.Value);
    }

    public async Task<IntrospectionResult> IntrospectAsync(string token, CancellationToken ct = default)
    {
        var request = new TokenIntrospectionRequest
        {
            Address = _ep.Introspection,
            ClientId = _cfg.ClientId,
            ClientSecret = _cfg.ClientSecret,
            ClientCredentialStyle = CredentialStyle,
            ClientAssertion = Assertion(),
            Token = token,
        };
        var arrival = ResponseArrival.On(request);
        TokenIntrospectionResponse resp;
        try
        {
            resp = await _tokenEndpoint.IntrospectTokenAsync(request, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException ex) when (ex.InnerException is TimeoutException)
        {
            throw new KeycloakTransportException("introspection request timed out", ex);
        }
        catch (InvalidOperationException ex) when (ex.TargetSite?.DeclaringType?.Assembly is { } thrower
                                                    && (thrower == typeof(JsonElement).Assembly || thrower == typeof(TokenIntrospectionResponse).Assembly))
        {
            // A 200 whose media type is not application/json is the content-type refusal, whatever this throw was.
            // The body sentence below is for application/json (and for any other status): Duende indexes the body as an
            // object and decodes every string while it builds the response (TokenIntrospectionResponse.InitializeAsync) —
            // a string or array root (System.Text.Json throws), an empty 200 ("Json is null"), or one unpaired surrogate
            // escape (GetString throws, on an `error` member too). Those three share one sentence that is true of each,
            // and none of them quotes the body. The filter is the thrower's assembly — ex.Source is an internal
            // System.Text.Json marker ("System.Text.Json.Rethrowable"), not a contract.
            if (TokenResponseVerdict.NotJsonLabel(arrival, "Token introspection failed", IntroNotJson) is { } refused)
                throw refused;
            // A leading BOM is unusable before Duende's read of what follows it (a surrogate, a string root).
            if (TokenResponseVerdict.LeadingBomAt200(arrival, "Token introspection failed") is { } bom)
                throw bom;
            throw new KeycloakAuthException("Token introspection failed: response body is not a decodable JSON object", ex) { StatusCode = arrival.Status };
        }
        catch (Exception ex) when (TokenResponseVerdict.IsUnconverted(ex, arrival))
        {
            // A value Duende could not convert (exp · iat · nbf · a JWT payload). The same label rule: a 200 that is
            // not application/json is the content-type refusal. A leading BOM is judged before that value is mapped.
            if (TokenResponseVerdict.NotJsonLabel(arrival, "Token introspection failed", IntroNotJson) is { } refused)
                throw refused;
            if (TokenResponseVerdict.LeadingBomAt200(arrival, "Token introspection failed") is { } bom)
                throw bom;
            throw TokenResponseVerdict.Unconverted(ex, arrival, "Token introspection failed")!;
        }
        // A 200 that does not name an OAuth error is a result only when its media type is application/json. When the
        // parser threw, a non-JSON 200 was already refused above. Otherwise the label is judged inside ThrowIfError,
        // before a body that is not UTF-8 or not JSON, and after a usable error (I2 · I3).
        ThrowIfError(resp, "Token introspection failed", "introspection transport failure", new[] { _cfg.ClientSecret, token, request.ClientAssertion.Value },
            IntroNotJson, "introspection response names a member more than once");

        var claims = resp.Claims.GroupBy(c => c.Type)
            .ToDictionary(g => g.Key, g => (object?)(g.Count() == 1 ? g.First().Value : g.Select(c => c.Value).ToArray()));
        // active 는 REQUIRED boolean 이다(RFC 7662 §2.2) — Duende 의 IsActive 는 없거나 boolean 이 아니면 false 라, 깨진 응답이
        // 「비활성」으로 읽혔다(판정 D3).
        return new IntrospectionResult(TokenResponseVerdict.Active(resp), resp.UserName, resp.ClientId, claims);
    }

    public async Task LogoutAsync(string refreshToken, CancellationToken ct = default)
    {
        var form = new Dictionary<string, string>
        {
            ["client_id"] = _cfg.ClientId,
            ["refresh_token"] = refreshToken,
        };
        if (_cfg.ClientSecret is { } secret) form["client_secret"] = secret;
        if (Assertion() is { Type: { } assertionType, Value: { } assertion })
        {
            form["client_assertion_type"] = assertionType;
            form["client_assertion"] = assertion;
        }

        HttpResponseMessage resp;
        try
        {
            using var content = new FormUrlEncodedContent(form);
            resp = await _http.PostAsync(_ep.EndSession, content, ct).ConfigureAwait(false);
        }
        catch (HttpRequestException ex) when (ex.HttpRequestError == HttpRequestError.ConfigurationLimitExceeded)
        {
            // The same cap as the token lanes (MaxTokenResponseBytes) — PostAsync buffers the response body too.
            throw new KeycloakTransportException("Logout failed: response exceeds a size limit", ex);
        }
        catch (HttpRequestException ex)
        {
            // HttpClient.PostAsync는 전송 실패(연결거부/DNS/TLS)에 HttpRequestException을 던진다 — 전송 오류.
            // ⚠️ 형식이 틀린 응답의 오류는 잘못된 헤더 줄을 인용한다 — 그 메시지를 SDK 메시지에 복사하지 않는다(ErrorCause).
            throw new KeycloakTransportException($"Logout request error: {ErrorCause.MessageOf(ex)}", ex);
        }
        catch (OperationCanceledException ex) when (ex.InnerException is TimeoutException)
        {
            throw new KeycloakTransportException("logout request timed out", ex);
        }
        using (resp)
        {
            // Keycloak 의 성공은 204 뿐이다 — IsSuccessStatusCode(2xx 전부)는 가로챈 200 로그인 페이지도 성공으로 봤다
            // (등록부 logout-2xx-html-false-success, 2026-11-12 판정).
            if (resp.StatusCode != System.Net.HttpStatusCode.NoContent)
                throw new KeycloakAuthException($"Logout failed (HTTP {(int)resp.StatusCode})") { StatusCode = (int)resp.StatusCode };
        }
    }

    /// <summary>Validates an access token with the hardened validator.</summary>
    /// <param name="accessToken">The compact JWT.</param>
    /// <param name="ct">Ends the call with <see cref="OperationCanceledException"/> — see
    /// <see cref="JwtValidator.ValidateAsync(string, CancellationToken)"/>.</param>
    public Task<ValidatedToken> ValidateAsync(string accessToken, CancellationToken ct = default)
        => _validator.ValidateAsync(accessToken, ct);

    /// <summary>Validates an id_token with exactly the checks <see cref="ExchangeCodeAsync"/> runs on one before it compares
    /// the nonce: the signature against the key store <see cref="ValidateAsync"/> uses (one JWKS cache, refetch gate and
    /// backoff), the algorithm pin (an HS algorithm is refused), the length cap, the exact issuer, an <c>aud</c> that contains
    /// <see cref="KeycloakConfig.ClientId"/> — not <see cref="KeycloakConfig.ExpectedAudience"/>, which holds access tokens
    /// only — a required <c>exp</c> within the clock skew, a payload <c>typ</c> of exactly <c>ID</c>, and then the authorized
    /// party (OIDC Core §3.1.3.7 steps 4–5: several audiences need an <c>azp</c>, and an <c>azp</c> must be the client id).
    /// The nonce is not compared — that stays in the exchange; the claims returned carry it.</summary>
    /// <param name="idToken">The compact JWT.</param>
    /// <param name="ct">Ends the call with <see cref="OperationCanceledException"/> — see
    /// <see cref="JwtValidator.ValidateAsync(string, CancellationToken)"/>.</param>
    /// <exception cref="KeycloakTokenValidationException">The token failed one of those checks.</exception>
    public Task<ValidatedToken> ValidateIdTokenAsync(string idToken, CancellationToken ct = default)
        => _validator.ValidateForAudienceAsync(idToken, _cfg.ClientId, ct);

    private static TokenSet ToTokenSet(TokenResponse resp, string failureMessage, long issuedAtSeconds, params string?[] sent)
    {
        // A 200 token response is JSON (RFC 6749 §5.1). ThrowIfError refuses a label other than application/json before it
        // judges the bytes, and a usable object that names `error` still fails as that error at any label (TokenContentTypeTests
        // d1 · d2). A body that is no decodable JSON object keeps the verdict ThrowIfError gave it.
        ThrowIfError(resp, failureMessage, $"{failureMessage} (transport)", sent,
            NotJsonContentType, "token response names a member more than once");
        // The length cap the validator uses (JwtValidator.MaxJwtBytes, strict >), counted as UTF-8 bytes of the
        // decoded string, before any grant decodes the id_token. Absent, null and non-strings are not this rule.
        // A usable error and a non-JSON label already returned from ThrowIfError.
        if (resp.Json is { } idBody
            && idBody.TryGetProperty("id_token", out var rawId)
            && rawId.ValueKind == JsonValueKind.String
            && rawId.GetString() is { } idText
            && Encoding.UTF8.GetByteCount(idText) > JwtValidator.MaxJwtBytes)
        {
            throw new KeycloakAuthException($"{failureMessage}: token response id_token exceeds {JwtValidator.MaxJwtBytes} bytes")
            {
                StatusCode = (int)resp.HttpStatusCode,
            };
        }
        // ⚠️ **존재 검사는 타입 검사가 아니다 — Duende 는 JSON 값을 강제변환한다.** 실측:
        // `access_token: 12345` → `"12345"`, `{"a":1}` → 그 문자열. 그래서 아래
        // `TokenSet.Create` 의 `IsNullOrEmpty` 검사를 통과하고, 소비자는 쓸 수 없는 토큰을
        // Bearer 로 실어 보내 매번 401 을 받는다. 원본 JSON 의 **종류**를 여기서 본다.
        if (resp.Json is { } body
            && body.TryGetProperty("access_token", out var rawAccessToken)
            && rawAccessToken.ValueKind != JsonValueKind.String)
        {
            throw new KeycloakAuthException($"{failureMessage}: access_token is not a JSON string") { StatusCode = (int)resp.HttpStatusCode };
        }
        return TokenSet.Create(resp.AccessToken!, resp.TokenType, resp.ExpiresIn,
                               resp.RefreshToken, resp.IdentityToken, resp.Scope, issuedAtSeconds, (int)resp.HttpStatusCode);
    }

    /// <summary>The end of the message a 200 token response not labelled <c>application/json</c> fails with — the nine lanes
    /// end it the same way.</summary>
    private const string NotJsonContentType = "token response Content-Type is not application/json";

    /// <summary>The end of the message a 200 introspection response not labelled <c>application/json</c> fails with.</summary>
    private const string IntroNotJson = "introspection response Content-Type is not application/json";

    /// <summary>Every member the getters in <see cref="ToTokenSet"/> decode — one holding a string that will not decode is
    /// refused by name (<see cref="ThrowIfError"/>); anywhere else, the body is.</summary>
    private static readonly string[] TokenMembers = { "access_token", "token_type", "expires_in", "refresh_token", "id_token", "scope" };

    /// <summary>The text of a JSON string, or <c>false</c> when System.Text.Json refuses to decode it.</summary>
    /// <remarks>It parses an unpaired UTF-16 surrogate escape (<c>\ud800</c>, <c>\udc00</c> — RFC 8259 §8.2 lets the grammar
    /// carry one) but its <c>GetString</c> throws <see cref="InvalidOperationException"/> on it. That is the only way it fails
    /// here: Duende parses the body from a .NET string, so the UTF-8 underneath is always well formed. The value is never
    /// rewritten into a decodable one.</remarks>
    private static bool TryDecode(JsonElement value, out string? text)
    {
        try
        {
            text = value.GetString();
            return true;
        }
        catch (InvalidOperationException)
        {
            text = null;
            return false;
        }
    }

    /// <summary>Converts a Duende error response (token or introspection endpoint) to the SDK error.</summary>
    /// <remarks>⚠️ Beyond the OAuth <c>error</c> code, nothing the server wrote reaches the SDK error, and the code only when
    /// <see cref="OAuthErrorCode"/> lets it through against <paramref name="sent"/>, the secrets the request sent — Duende's own
    /// <c>Error</c> is the server's reason phrase for an HTTP error and the raw JSON text of a non-string <c>error</c>
    /// member, and its <c>IsError</c> throws on a JSON root that is not an object (all three measured, with a token
    /// echoed in them: <c>MalformedTokenResponseTests</c>) and on a body holding an unpaired surrogate escape anywhere — any
    /// member name, or the value it reads (<c>UndecodableResponseTests</c>).</remarks>
    private static void ThrowIfError(ProtocolResponse resp, string failureMessage, string transportMessage, string?[] sent,
        string contentTypeSuffix, string repeatedSuffix)
    {
        var raw = ResponseArrival.BodyOf(resp.HttpResponse);
        // A 200: a usable error first, then the label, then a repeated member. An unusable body has no error that counts.
        TokenResponseVerdict.RefuseUnusable200(resp, raw, failureMessage, contentTypeSuffix, repeatedSuffix);
        // Found before anything reads the body — TryGetProperty and Duende's getters throw on such a string. The status still
        // decides the class; the code is not read from such a body.
        var undecodable = TokenResponseVerdict.Undecodable(resp.Json, TokenMembers);
        switch (resp.ErrorType)
        {
            case ResponseErrorType.Exception when resp.Exception is HttpRequestException { HttpRequestError: HttpRequestError.ConfigurationLimitExceeded } tooLarge:
                // The client refused to buffer the response: a body above MaxTokenResponseBytes — or headers above the
                // handler's 64 KiB, which .NET reports with the same code (measured), so the message names neither alone.
                throw new KeycloakTransportException($"{failureMessage}: response exceeds a size limit", tooLarge);
            case ResponseErrorType.Exception:
                // Duende 가 응답을 예외로 냈다 — 끝까지 온 응답(HttpResponse 있음 · TokenEndpointInvoker 가 보장한다)을 못 썼으면
                // 인증 실패, 오지 않았으면(연결거부 · DNS · TLS · 끊긴 본문 · 깨진 틀) 전송 실패다(판정 2026-11-10 — 예전에는 둘 다
                // 전송 실패였다). 도착한 응답의 사슬은 메시지를 전부 뺀다 — JSON 파서는 본문을 인용한다(TokenResponseVerdict.Unread).
                throw TokenResponseVerdict.Unread(resp, failureMessage, transportMessage);
            case ResponseErrorType.Http:
                // Keycloak 은 잘못된 클라이언트 자격증명에 401 을 준다 — OAuth 코드는 본문에서 읽는다.
                var reason = CanonicalReason(resp.HttpStatusCode);
                throw new KeycloakAuthException($"{failureMessage}: {reason}")
                {
                    StatusCode = (int)resp.HttpStatusCode,
                    OAuthError = TokenResponseVerdict.Carried(raw, undecodable, resp.Json, sent, reason),
                };
        }
        // Past the switch Duende read the body off a response that arrived (an Exception or Http ErrorType threw above), so
        // resp.HttpStatusCode is that response's status — the StatusCode of every failure below.
        if (resp.Json is { ValueKind: not JsonValueKind.Object })
            throw new KeycloakAuthException($"{failureMessage}: response body is not a JSON object") { StatusCode = (int)resp.HttpStatusCode };
        if (undecodable is { } why)
            throw new KeycloakAuthException($"{failureMessage}: {why}") { StatusCode = (int)resp.HttpStatusCode };
        // A 2xx that carries an error fails as a 400 does, and nothing else in its body is used: an `error` member that is a
        // non-empty JSON string is one, the same test in all nine (registry auth-2xx-error-code-divergent). Duende's IsError
        // alone misses a whitespace-only one on a 2xx, and the RFC grammar this used to add missed one that is not spaces — a
        // tab, an LF or an NBSP left the token beside it returned and introspection active (measured 2026-11-20; the tab is
        // AuthClientTests' SuccessStatusOAuthError rows). What is carried of it is OAuthErrorOf's, which is narrower.
        // And a 2xx other than 200 fails as a 400 with the same body does, whatever the body: only 200 is the success of a token
        // response (RFC 6749 §5.1) and, by the SDK's rule, of an introspection response (RFC 7662 §2.2 names no status — its
        // examples and Keycloak answer 200) — registry token-success-status-range-divergent. Duende
        // takes every 2xx as one (IsSuccessStatusCode), so a 201 carrying a token was returned, cached and sent on admin
        // requests, and a 201 carrying "active":true read as active (measured on main c4b5096a: TokenResponseClassTests'
        // Non200_success_status_fails_as_the_lanes_error_response).
        if (resp.IsError || CarriesError(resp.Json) || resp.HttpStatusCode != HttpStatusCode.OK)
        {
            var code = TokenResponseVerdict.Carried(raw, undecodable, resp.Json, sent, null);
            throw new KeycloakAuthException($"{failureMessage}: {code ?? NoCodeReason(resp.Json)}") { StatusCode = (int)resp.HttpStatusCode, OAuthError = code };
        }
    }

    // What the error carries: a JSON string that OAuthErrorCode lets through against what the request sent — never trimmed
    // into a code. Anything else is no code: Duende renders a non-string as its raw JSON text, a string with a control
    // character split the logged SDK error into lines (measured: OAuthErrorCodeGrammarTests), and a string
    // System.Text.Json will not decode (an unpaired surrogate escape) threw out of the SDK raw before (UndecodableResponseTests).
    internal static string? OAuthErrorOf(JsonElement? json, string?[] sent) =>
        ErrorText(json) is { } text ? OAuthErrorCode.Carried(text, sent) : null;

    // Whether a 2xx carries an error at all: its `error` member is a non-empty JSON string — in the RFC 6749 §5.2 grammar
    // (1*NQSCHAR) or not, the same test in all nine.
    private static bool CarriesError(JsonElement? json) => ErrorText(json) is not null;

    // Whether a body names an OAuth error the way a grant's 200 does: member `error` is present and neither null nor "".
    // A non-empty string is CarriesError (ErrorText — an undecodable string stays that helper's recorded branches, not a
    // second copy here). A number, object, array or boolean names one too, and carries no code. Not a media-type check —
    // introspection asks this before the media type so a usable 200 text/plain that names an error still carries the
    // code. A body that holds an unpaired surrogate is not usable, and the label wins (RefuseUnusable200).
    internal static bool NamesOAuthError(JsonElement? json) =>
        CarriesError(json) || ErrorMember(json) is { ValueKind: not (JsonValueKind.Null or JsonValueKind.String) };

    // The decoded `error` string when it is a non-empty one.
    private static string? ErrorText(JsonElement? json) =>
        ErrorMember(json) is { ValueKind: JsonValueKind.String } e && TryDecode(e, out var code) && code is { Length: > 0 }
            ? code
            : null;

    // Why a 400 carried no code — a string that is not carried is still a JSON string, so it gets its own words, and so does a
    // body with no error member at all ({}, an error_description alone, an empty body): Duende flags that 400 too (ErrorType
    // Protocol, IsError true), where "not a JSON string" was false (measured: OAuthErrorCodeGrammarTests). JSON null is a value.
    private static string NoCodeReason(JsonElement? json) => ErrorMember(json) switch
    {
        null => "error is missing",
        { ValueKind: JsonValueKind.String } => "error value withheld",
        _ => "error is not a JSON string",
    };
    private static JsonElement? ErrorMember(JsonElement? json) =>
        json is { ValueKind: JsonValueKind.Object } j && j.TryGetProperty("error", out var e) ? e : null;

    // The standard phrase for the status, never the server's — a reason phrase is wire text the server chooses. Keycloak's
    // are the standard ones (and HTTP/2 has none), so the message is unchanged for it.
    private static string CanonicalReason(HttpStatusCode status)
    {
        using var canonical = new HttpResponseMessage(status);
        return canonical.ReasonPhrase ?? $"HTTP {(int)status}";
    }

    private static string Base64Url(byte[] bytes) =>
        Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');
}
