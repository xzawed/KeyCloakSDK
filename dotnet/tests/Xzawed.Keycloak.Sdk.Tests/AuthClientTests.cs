#pragma warning disable CS0618 // JwtValidatorOptions.Issuer: obsolete (never read) yet required — every initializer sets it
using System.Security.Cryptography;
using System.Threading.Tasks;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Tokens;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak;

namespace Xzawed.Keycloak.Sdk.Tests;

public class AuthClientTests : IDisposable
{
    private readonly WireMockServer _mock = WireMockServer.Start();
    private readonly HttpClient _http = new();

    private AuthClient Build(out KeycloakConfig cfg)
    {
        cfg = new KeycloakConfig
        {
            ServerUrl = _mock.Urls[0],
            Realm = "r",
            ClientId = "c",
            ClientSecret = "s",
            Scopes = new[] { "openid", "profile" }
        }.Normalized();
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        var validator = new JwtValidator(JwtValidator.BuildParameters(ep.Issuer,
            new JwtValidatorOptions { Issuer = ep.Issuer, Audiences = new[] { "c" } }));
        return new AuthClient(cfg, ep, validator, _http);
    }

    // ⚠️ Stop()이 아니라 Dispose() — 근거는 AdminClientTests.Dispose 주석 참고(호스트/리스너가
    // 남아 프로세스 종료가 느려지고, 그 지연이 커버리지 히트 flush 실패의 가중 요인이 된다).
    public void Dispose() { _mock.Dispose(); _http.Dispose(); }

    // 공백이 섞인 ServerUrl은 첫 토큰 호출의 UriFormatException이 아니라 생성 시점에 거절된다.
    [Fact]
    public void Create_with_space_in_server_url_fails_at_construction()
    {
        const string serverUrl = "http://kc example.com";
        var ex = Assert.Throws<KeycloakConfigException>(() =>
            KeycloakClient.Create(new KeycloakConfig
            {
                ServerUrl = serverUrl,
                Realm = "r",
                ClientId = "c",
                ClientSecret = "s",
            }));
        Assert.StartsWith("ServerUrl must be an absolute http(s) URL", ex.Message);
        Assert.DoesNotContain(serverUrl, ex.Message);
    }

    [Fact]
    public void CreateAuthorizationRequest_builds_s256_url_with_all_params()
    {
        var auth = Build(out _);
        var req = auth.CreateAuthorizationRequest("https://app/callback");
        Assert.Contains("response_type=code", req.Url);
        Assert.Contains("code_challenge_method=S256", req.Url);
        Assert.Contains("code_challenge=", req.Url);
        Assert.Contains("scope=openid%20profile", req.Url);
        Assert.Contains($"state={req.State}", req.Url);
        Assert.Contains($"nonce={req.Nonce}", req.Url);
        Assert.NotEmpty(req.CodeVerifier);
    }

    // 등록부 nonce-exchange-needs-openid-scope — openid 가 없으면 Keycloak 이 id_token 을 주지 않아 nonce 교환이 늘 실패했다.
    // 아홉 언어가 같은 문자열: 정확한 openid 를 맨 앞에 한 번, 이어서 공백으로 나눈 토큰을 순서대로(빈 토큰·openid 제외).
    [Fact]
    public void CreateAuthorizationRequest_auth_url_openid_scope_is_sent_first_exactly_once()
    {
        var cases = new (string[]? Scopes, string Want)[]
        {
            (null, "openid"),
            (Array.Empty<string>(), "openid"),
            (new[] { "profile" }, "openid profile"),
            (new[] { "openid", "profile" }, "openid profile"),
            (new[] { "profile", "openid", "email" }, "openid profile email"),
            (new[] { "openid profile" }, "openid profile"),
            (new[] { "OPENID" }, "openid OPENID"),
            (new[] { " profile  email " }, "openid profile email"),
        };
        var wrong = new List<string>();
        foreach (var (scopes, want) in cases)
        {
            var cfg = new KeycloakConfig { ServerUrl = _mock.Urls[0], Realm = "r", ClientId = "c" };
            if (scopes is not null) cfg = cfg with { Scopes = scopes };
            cfg = cfg.Normalized();
            var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
            var validator = new JwtValidator(JwtValidator.BuildParameters(ep.Issuer,
                new JwtValidatorOptions { Issuer = ep.Issuer, Audiences = new[] { "c" } }));
            var url = new AuthClient(cfg, ep, validator, _http).CreateAuthorizationRequest("https://app/cb").Url;
            var got = new Uri(url).Query.TrimStart('?').Split('&')
                .Where(p => p.StartsWith("scope=", StringComparison.Ordinal))
                .Select(p => Uri.UnescapeDataString(p["scope=".Length..].Replace('+', ' ')))
                .ToList();
            if (got.Count != 1 || got[0] != want)
                wrong.Add($"[{string.Join(",", scopes ?? Array.Empty<string>())}] → [{string.Join(",", got)}], want {want}");
        }
        Assert.Empty(wrong);
    }

    [Fact]
    public void CreateAuthorizationRequest_values_differ_per_call()
    {
        var auth = Build(out _);
        var a = auth.CreateAuthorizationRequest("https://app/cb");
        var b = auth.CreateAuthorizationRequest("https://app/cb");
        Assert.NotEqual(a.CodeVerifier, b.CodeVerifier);
        Assert.NotEqual(a.State, b.State);
        Assert.NotEqual(a.Nonce, b.Nonce);
    }

    [Fact]
    public async Task ClientCredentialsToken_maps_response()
    {
        var auth = Build(out var cfg);
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBodyAsJson(new { access_token = "AT", token_type = "Bearer", expires_in = 300, scope = "openid" }));
        var ts = await auth.ClientCredentialsTokenAsync();
        Assert.Equal("AT", ts.AccessToken);
        Assert.Equal(300, ts.ExpiresIn);
        Assert.NotNull(ts.ExpiresAt);
    }

    /// <summary>
    /// ⚠️ <b>존재 검사는 타입 검사가 아니다.</b> Duende 는 JSON 값을 <b>강제변환</b>한다 —
    /// 실측: <c>access_token: 12345</c> → <c>"12345"</c>, <c>{"a":1}</c> → 그 문자열.
    /// 그래서 SDK 의 <c>string.IsNullOrEmpty</c> 검사를 통과하고, 소비자는 쓸 수 없는 토큰을
    /// Bearer 로 실어 보내 매번 401 을 받는다(조용한 반복 실패).
    /// 아홉 언어 전수 측정에서 다섯이 이 부류였다(java·kotlin·node·go 는 이미 거부).
    /// </summary>
    [Theory]
    [InlineData("12345")]
    [InlineData("null")]
    [InlineData("{\"a\":1}")]
    [InlineData("[1,2]")]
    [InlineData("true")]
    public async Task ClientCredentialsToken_rejects_non_string_access_token(string rawJsonValue)
    {
        var auth = Build(out _);
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBody($"{{\"access_token\":{rawJsonValue},\"token_type\":\"Bearer\",\"expires_in\":300}}"));
        await Assert.ThrowsAsync<KeycloakAuthException>(() => auth.ClientCredentialsTokenAsync());
    }

    [Fact]
    public async Task ClientCredentialsToken_error_wrapped()
    {
        var auth = Build(out _);
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(401).WithHeader("Content-Type", "application/json")
                 .WithBodyAsJson(new { error = "invalid_client", error_description = "bad creds" }));
        var ex = await Assert.ThrowsAsync<KeycloakAuthException>(() => auth.ClientCredentialsTokenAsync());
        Assert.Equal("invalid_client", ex.OAuthError);
    }

    [Fact]
    public async Task ClientCredentialsToken_timeout_wrapped_as_transport_exception()
    {
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithDelay(TimeSpan.FromMilliseconds(1500))
                 .WithBodyAsJson(new { access_token = "AT", token_type = "Bearer", expires_in = 300 }));

        var cfg = new KeycloakConfig
        {
            ServerUrl = _mock.Urls[0],
            Realm = "r",
            ClientId = "c",
            ClientSecret = "s",
            ReadTimeoutMs = 200,
        }.Normalized();
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        var validator = new JwtValidator(JwtValidator.BuildParameters(ep.Issuer,
            new JwtValidatorOptions { Issuer = ep.Issuer, Audiences = new[] { "c" } }));
        // Dedicated short-timeout HttpClient: the shared _http (used by the other tests in this class)
        // has no Timeout set, so a fresh AuthClient/HttpClient pair is needed to exercise the timeout path.
        using var shortHttp = new HttpClient { Timeout = TimeSpan.FromMilliseconds(cfg.ReadTimeoutMs) };
        var auth = new AuthClient(cfg, ep, validator, shortHttp);

        await Assert.ThrowsAsync<KeycloakTransportException>(() => auth.ClientCredentialsTokenAsync());
    }

    [Fact]
    public async Task ClientCredentialsToken_transportFailure_wrapped_as_transport_exception()
    {
        // 연결거부/DNS/TLS는 HttpRequestException으로 나타나고 Duende가 ErrorType=Exception으로 감싼다.
        // 인증 실패(HTTP 401)가 아니라 전송 실패이므로 KeycloakTransportException이어야 한다(§4 경계).
        var cfg = new KeycloakConfig { ServerUrl = "http://kc.example", Realm = "r", ClientId = "c", ClientSecret = "s" }.Normalized();
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        var validator = new JwtValidator(JwtValidator.BuildParameters(ep.Issuer,
            new JwtValidatorOptions { Issuer = ep.Issuer, Audiences = new[] { "c" } }));
        using var http = new HttpClient(new ThrowingHandler(new HttpRequestException("connection refused")));
        var auth = new AuthClient(cfg, ep, validator, http);
        await Assert.ThrowsAsync<KeycloakTransportException>(() => auth.ClientCredentialsTokenAsync());
    }

    private sealed class ThrowingHandler(Exception ex) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
            => throw ex;
    }

    [Fact]
    public async Task Introspect_maps_active_and_fields()
    {
        var auth = Build(out _);
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token/introspect").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBodyAsJson(new { active = true, username = "alice", client_id = "c" }));
        var ir = await auth.IntrospectAsync("some-token");
        Assert.True(ir.Active);
        Assert.Equal("alice", ir.Username);
        Assert.Equal("c", ir.ClientId);
    }

    /// <summary>A claim the response carries more than once — the values of a JSON array (<c>aud</c>), or the scopes Duende
    /// splits out of the space-separated <c>scope</c> — comes back as all of them, in order; a claim carried once stays a single
    /// string.</summary>
    [Fact]
    public async Task Introspect_returns_a_repeated_claim_as_all_its_values_in_order()
    {
        var auth = Build(out _);
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token/introspect").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBody("""{"active":true,"sub":"u","aud":["api","account"],"scope":"openid profile"}"""));
        var ir = await auth.IntrospectAsync("some-token");
        Assert.Equal(new[] { "api", "account" }, Assert.IsType<string[]>(ir.Claims["aud"]));
        Assert.Equal(new[] { "openid", "profile" }, Assert.IsType<string[]>(ir.Claims["scope"]));
        Assert.Equal("u", Assert.IsType<string>(ir.Claims["sub"]));
    }

    // ── The client's timeout and the caller's cancellation, on every lane that sends a request. HttpClient raises both as a
    // TaskCanceledException; only its Timeout puts a TimeoutException under it — and that one alone becomes the SDK's
    // transport error (the catch's filter). A caller who cancelled gets the cancellation back, never "timed out". ──

    /// <summary>Every public call of this class that sends a request, by name.</summary>
    private static readonly Dictionary<string, Func<AuthClient, CancellationToken, Task>> Lanes = new(StringComparer.Ordinal)
    {
        ["ClientCredentialsTokenAsync"] = (auth, ct) => auth.ClientCredentialsTokenAsync(ct),
        ["ExchangeCodeAsync"] = (auth, ct) => auth.ExchangeCodeAsync("code", "https://app/cb", "verifier", ct: ct),
        ["RefreshAsync"] = (auth, ct) => auth.RefreshAsync("rt", ct),
        ["IntrospectAsync"] = (auth, ct) => auth.IntrospectAsync("some-token", ct),
        ["LogoutAsync"] = (auth, ct) => auth.LogoutAsync("rt", ct),
    };

    /// <summary>An AuthClient whose every request goes to <paramref name="http"/> — no IdP behind it.</summary>
    private static AuthClient Offline(HttpClient http)
    {
        var cfg = new KeycloakConfig { ServerUrl = "http://kc.example", Realm = "r", ClientId = "c", ClientSecret = "s" }.Normalized();
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        var validator = new JwtValidator(JwtValidator.BuildParameters(ep.Issuer,
            new JwtValidatorOptions { Issuer = ep.Issuer, Audiences = new[] { "c" } }));
        return new AuthClient(cfg, ep, validator, http);
    }

    /// <summary>The client's Timeout ends a stalled call as a <see cref="KeycloakTransportException"/> in its lane's words, the
    /// timeout as its cause — on every lane (the three grants share the token endpoint's words).</summary>
    [Theory]
    [InlineData("ClientCredentialsTokenAsync", "token request timed out")]
    [InlineData("ExchangeCodeAsync", "token request timed out")]
    [InlineData("RefreshAsync", "token request timed out")]
    [InlineData("IntrospectAsync", "introspection request timed out")]
    [InlineData("LogoutAsync", "logout request timed out")]
    public async Task A_client_timeout_is_a_transport_error_on_every_lane(string lane, string message)
    {
        using var http = new HttpClient(new StallingHandler()) { Timeout = TimeSpan.FromMilliseconds(100) };
        var refused = await Assert.ThrowsAsync<KeycloakTransportException>(() => Lanes[lane](Offline(http), CancellationToken.None));
        Assert.Equal(message, refused.Message);
        var cancelled = Assert.IsType<TaskCanceledException>(refused.InnerException);
        Assert.IsType<TimeoutException>(cancelled.InnerException);
    }

    /// <summary>Control: the caller's own cancellation of the same stalled call is no timeout — it comes back as the caller's
    /// cancellation (the caller's token on it, no timeout under it), on every lane.</summary>
    [Theory]
    [InlineData("ClientCredentialsTokenAsync")]
    [InlineData("ExchangeCodeAsync")]
    [InlineData("RefreshAsync")]
    [InlineData("IntrospectAsync")]
    [InlineData("LogoutAsync")]
    public async Task A_callers_cancellation_stays_the_callers_on_every_lane(string lane)
    {
        using var http = new HttpClient(new StallingHandler()) { Timeout = System.Threading.Timeout.InfiniteTimeSpan };
        using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(100));
        var cancelled = await Assert.ThrowsAsync<TaskCanceledException>(() => Lanes[lane](Offline(http), cts.Token));
        Assert.Equal(cts.Token, cancelled.CancellationToken);
        Assert.IsNotType<TimeoutException>(cancelled.InnerException);
    }

    /// <summary>Holds every request until its token is cancelled — by the client's Timeout or by the caller, whichever comes
    /// first. Which of the two it was is the HttpClient's to say: for its Timeout it puts a TimeoutException under the
    /// TaskCanceledException it raises.</summary>
    private sealed class StallingHandler : HttpMessageHandler
    {
        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            await Task.Delay(System.Threading.Timeout.InfiniteTimeSpan, cancellationToken);
            throw new InvalidOperationException("an infinite delay ended without a cancellation");
        }
    }

    // ── A success status whose body carries an OAuth error (registry auth-2xx-error-code-divergent — one rule in all nine):
    // the call fails exactly as a 400 with that body does — type, Message and OAuthError — and nothing else in the body is
    // used: no token set, no introspection result comes back. ──

    private const string TokenPath = "/realms/r/protocol/openid-connect/token";
    private const string IntrospectionPath = "/realms/r/protocol/openid-connect/token/introspect";
    private const string UsableAccessToken = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJlLXZhbHVl";

    /// <summary>B1 — the error and nothing usable; B2 — the same error beside a usable token (introspection: beside
    /// <c>active: true</c>); and an error that is whitespace only — a tab, outside the RFC 6749 grammar and not flagged by
    /// Duende on a 2xx — beside the same, which is a non-empty JSON string and so an error too (no code is carried of it).</summary>
    public static TheoryData<string, string, string?> SuccessStatusOAuthErrorCases()
    {
        const string tokenB1 = """{"error":"invalid_grant","error_description":"d"}""";
        const string tokenB2 = $$"""{"error":"invalid_grant","access_token":"{{UsableAccessToken}}","token_type":"Bearer","expires_in":300}""";
        const string tokenTab = $$"""{"error":"\t","access_token":"{{UsableAccessToken}}","token_type":"Bearer","expires_in":300}""";
        var data = new TheoryData<string, string, string?>();
        foreach (var lane in new[] { "ClientCredentialsTokenAsync", "RefreshAsync", "ExchangeCodeAsync" })
        {
            data.Add(lane, tokenB1, "invalid_grant");
            data.Add(lane, tokenB2, "invalid_grant");
            data.Add(lane, tokenTab, null);
        }
        data.Add("IntrospectAsync", """{"error":"invalid_token"}""", "invalid_token");
        data.Add("IntrospectAsync", """{"error":"invalid_token","active":true}""", "invalid_token");
        data.Add("IntrospectAsync", """{"error":"\t","active":true}""", null);
        return data;
    }

    /// <summary>A 200 whose body is a JSON object with a non-empty string <c>error</c> fails as a 400 with the same body does —
    /// the same type, Message and OAuthError (the code when <c>OAuthErrorCode</c> lets it through) — and returns nothing: no
    /// token set from B2's <c>access_token</c>, no result from its <c>active: true</c>.</summary>
    [Theory]
    [MemberData(nameof(SuccessStatusOAuthErrorCases))]
    public async Task SuccessStatusOAuthError_fails_as_a_400_with_the_same_body_does(string lane, string body, string? code)
    {
        var auth = Build(out _);

        AnswerBoth(200, body);
        var refused = Assert.IsType<KeycloakAuthException>(await Record.ExceptionAsync(() => Lanes[lane](auth, CancellationToken.None)));
        AnswerBoth(400, body);
        var control = Assert.IsType<KeycloakAuthException>(await Record.ExceptionAsync(() => Lanes[lane](auth, CancellationToken.None)));

        Assert.Equal(code, refused.OAuthError);
        Assert.Equal(control.OAuthError, refused.OAuthError);
        Assert.Equal(control.Message, refused.Message);
    }

    /// <summary>The overlap vector: a 200 whose <c>error</c> is the client secret echoed lowercased fails all the same and
    /// carries no code — the secret is letters only, so its lowercased echo is code-shaped and only the overlap (ASCII case
    /// ignored) withholds it, from OAuthError and from every rendering.</summary>
    [Fact]
    public async Task SuccessStatusOAuthError_withholds_a_lowercased_echo_of_the_client_secret()
    {
        AnswerBoth(200, """{"error":"echoedsecret","error_description":"d"}""");
        using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = _mock.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "EchoedSecret" });

        var refused = await Assert.ThrowsAsync<KeycloakAuthException>(() => kc.Auth.ClientCredentialsTokenAsync());

        Assert.Null(refused.OAuthError);
        Assert.Equal("Client credentials grant failed: error value withheld", refused.Message);
        Assert.DoesNotContain("echoedsecret", refused.ToString(), StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>Control: an <c>error</c> that is no non-empty JSON string — the empty string, JSON null — is no error on a 2xx,
    /// as before: the usable token beside it comes back.</summary>
    [Theory]
    [InlineData("\"\"")]
    [InlineData("null")]
    public async Task SuccessStatusOAuthError_control_an_error_that_is_no_non_empty_string_is_none(string errorJson)
    {
        var auth = Build(out _);
        AnswerBoth(200, $$"""{"error":{{errorJson}},"access_token":"{{UsableAccessToken}}","token_type":"Bearer","expires_in":300}""");

        var tokens = await auth.ClientCredentialsTokenAsync();

        Assert.Equal(UsableAccessToken, tokens.AccessToken);
    }

    /// <summary>The token and the introspection endpoint both answer <paramref name="status"/> with <paramref name="body"/>;
    /// whatever they answered before is gone.</summary>
    private void AnswerBoth(int status, string body)
    {
        _mock.ResetMappings();
        foreach (var path in new[] { TokenPath, IntrospectionPath })
        {
            _mock.Given(Request.Create().WithPath(path).UsingPost())
                 .RespondWith(Response.Create().WithStatusCode(status).WithHeader("Content-Type", "application/json").WithBody(body));
        }
    }

    /// <summary>Keycloak 의 성공은 204 뿐이다 — IsSuccessStatusCode(2xx 전부)는 가로챈 200 로그인 페이지도 성공으로 봤다(등록부
    /// logout-2xx-html-false-success, 2026-11-12 판정: 204 밖은 전부 KeycloakAuthException, 상태를 메시지에).</summary>
    [Theory]
    [InlineData(200, null, "")]
    [InlineData(200, "application/json", "{}")]
    [InlineData(200, "text/html", "<html><body><form action=\"/login\"></form></body></html>")]
    [InlineData(201, null, "")]
    [InlineData(202, null, "")]
    // 205 · 206 · 404 · 5xx 와 정확한 문구 — 실행 레그가 살린 편집(205 수용 · 5xx 를 transport 로 · 문구에서 상태 빼기)을 잡는다.
    [InlineData(205, null, "")]
    [InlineData(206, null, "")]
    [InlineData(302, null, "")]
    [InlineData(400, null, "")]
    [InlineData(401, null, "")]
    [InlineData(404, null, "")]
    [InlineData(500, null, "")]
    [InlineData(502, null, "")]
    [InlineData(503, null, "")]
    [InlineData(504, null, "")]
    public async Task Logout_succeeds_on_204_only(int status, string? contentType, string body)
    {
        var auth = Build(out _);
        var answer = Response.Create().WithStatusCode(status).WithBody(body);
        if (contentType is not null) answer = answer.WithHeader("Content-Type", contentType);
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/logout").UsingPost()).RespondWith(answer);
        var e = await Assert.ThrowsAsync<KeycloakAuthException>(() => auth.LogoutAsync("rt"));
        Assert.Equal($"Logout failed (HTTP {status})", e.Message);

        _mock.Reset();
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/logout").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(204));
        await auth.LogoutAsync("rt");
    }

    [Fact]
    public async Task Logout_posts_and_errors_on_non_2xx()
    {
        var auth = Build(out _);
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/logout").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(400));
        await Assert.ThrowsAsync<KeycloakAuthException>(() => auth.LogoutAsync("rt"));
    }

    private AuthClient BuildWithKey(out KeycloakConfig cfg, SecurityKey signingKey)
    {
        cfg = new KeycloakConfig { ServerUrl = _mock.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" }.Normalized();
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        var tvp = JwtValidator.BuildParameters(ep.Issuer, new JwtValidatorOptions { Issuer = ep.Issuer, Audiences = new[] { "c" } });
        tvp.IssuerSigningKey = signingKey;
        tvp.ConfigurationManager = null;
        return new AuthClient(cfg, ep, new JwtValidator(tvp), _http);
    }

    // typ "ID" — the value Keycloak's id_token carries (the id_token check refuses any other), so a nonce refusal below cannot
    // pass on the kind instead.
    private static string SignIdToken(string issuer, string audience, string nonce, SecurityKey key)
    {
        var handler = new JsonWebTokenHandler { SetDefaultTimesOnTokenCreation = false };
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var payload = $$"""{"iss":"{{issuer}}","sub":"u","aud":"{{audience}}","nonce":"{{nonce}}","typ":"ID","exp":{{now + 300}},"iat":{{now}}}""";
        return handler.CreateToken(payload, new SigningCredentials(key, SecurityAlgorithms.RsaSha256));
    }

    private void StubToken(string idToken) =>
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBodyAsJson(new { access_token = "AT", token_type = "Bearer", expires_in = 300, id_token = idToken }));

    [Fact]
    public async Task ExchangeCode_valid_nonce_matches()
    {
        var key = new RsaSecurityKey(RSA.Create(2048)) { KeyId = "k1" };
        var auth = BuildWithKey(out var cfg, key);
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        StubToken(SignIdToken(ep.Issuer, "c", "the-nonce", key));
        var ts = await auth.ExchangeCodeAsync("code", "https://app/cb", "verifier", nonce: "the-nonce");
        Assert.Equal("AT", ts.AccessToken);
    }

    [Fact]
    public async Task ExchangeCode_nonce_mismatch_throws()
    {
        var key = new RsaSecurityKey(RSA.Create(2048)) { KeyId = "k1" };
        var auth = BuildWithKey(out var cfg, key);
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        StubToken(SignIdToken(ep.Issuer, "c", "server-nonce", key));
        await Assert.ThrowsAsync<KeycloakAuthException>(
            () => auth.ExchangeCodeAsync("code", "https://app/cb", "verifier", nonce: "expected-nonce"));
    }

    [Fact]
    public async Task ExchangeCode_untrusted_idtoken_throws()
    {
        var trusted = new RsaSecurityKey(RSA.Create(2048)) { KeyId = "k1" };
        var attacker = new RsaSecurityKey(RSA.Create(2048)) { KeyId = "k1" };
        var auth = BuildWithKey(out var cfg, trusted);
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        StubToken(SignIdToken(ep.Issuer, "c", "n", attacker)); // signed by wrong key => validation fails
        await Assert.ThrowsAsync<KeycloakAuthException>(
            () => auth.ExchangeCodeAsync("code", "https://app/cb", "verifier", nonce: "n"));
    }

    private void StubTokenWithoutIdToken() =>
        _mock.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBodyAsJson(new { access_token = "AT", token_type = "Bearer", expires_in = 300 }));

    // Fail-closed: a nonce was supplied (CreateAuthorizationRequest always issues one) but the
    // token response carried no id_token — an attacker stripping the id_token must NOT bypass the
    // nonce binding by silently skipping validation.
    [Fact]
    public async Task ExchangeCode_missing_idtoken_with_nonce_throws()
    {
        var key = new RsaSecurityKey(RSA.Create(2048)) { KeyId = "k1" };
        var auth = BuildWithKey(out _, key);
        StubTokenWithoutIdToken();
        await Assert.ThrowsAsync<KeycloakAuthException>(
            () => auth.ExchangeCodeAsync("code", "https://app/cb", "verifier", nonce: "the-nonce"));
    }

    // ── id_token audience under an ExpectedAudience override ──
    // An id_token's aud MUST contain the client_id (OIDC Core §2, §3.1.3.7); ExpectedAudience restricts ACCESS tokens
    // to a resource server. Every validator below takes its options from KeycloakClient.ValidatorOptionsFor — the
    // mapping the facade actually uses — so the override is the real one, not a hand-made audience list.

    private const string Override = "extra-api";
    private const string Nonce = "the-nonce";

    private static RsaSecurityKey NewKey() => new(RSA.Create(2048)) { KeyId = "k1" };

    private KeycloakConfig OverrideConfig(string[]? algorithms = null) => new KeycloakConfig
    {
        ServerUrl = _mock.Urls[0],
        Realm = "r",
        ClientId = "c",
        ClientSecret = "s",
        ExpectedAudience = Override,
        SignatureAlgorithms = algorithms ?? new[] { "RS256" },
    }.Normalized();

    private AuthClient BuildWithOverride(SecurityKey signingKey, out string issuer, string[]? algorithms = null)
    {
        var cfg = OverrideConfig(algorithms);
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        issuer = ep.Issuer;
        var tvp = JwtValidator.BuildParameters(ep.Issuer, KeycloakClient.ValidatorOptionsFor(cfg, ep.Issuer));
        tvp.IssuerSigningKey = signingKey;
        tvp.ConfigurationManager = null;
        return new AuthClient(cfg, ep, new JwtValidator(tvp), _http);
    }

    // `extra` is appended to the claims as written — `,"azp":"c"`.
    private static string Claims(string issuer, string audJson, string nonce = Nonce, long? expOffset = 300, string extra = "")
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var exp = expOffset is { } offset ? $",\"exp\":{now + offset}" : "";
        return $$"""{"iss":"{{issuer}}","sub":"u","aud":{{audJson}},"nonce":"{{nonce}}","iat":{{now}}{{exp}}{{extra}}}""";
    }

    // The id_token shape: Claims plus typ "ID", as Keycloak writes it — the id_token check refuses any other typ, so a test
    // of another id_token check cannot pass on the kind instead. (Claims itself carries no typ: the kind tests pass their own.)
    private static string IdClaims(string issuer, string audJson, string nonce = Nonce, long? expOffset = 300, string extra = "")
        => Claims(issuer, audJson, nonce, expOffset, ",\"typ\":\"ID\"" + extra);

    // The access-token shape: Claims plus typ "Bearer", as Keycloak writes it — ValidateAsync accepts only Bearer or DPoP, so
    // a test of another access check cannot fail (or pass) on the kind instead.
    private static string AccessClaims(string issuer, string audJson, string nonce = Nonce, long? expOffset = 300, string extra = "")
        => Claims(issuer, audJson, nonce, expOffset, ",\"typ\":\"Bearer\"" + extra);

    private static string SignClaims(string payloadJson, SecurityKey? key, string alg = SecurityAlgorithms.RsaSha256)
    {
        var handler = new JsonWebTokenHandler { SetDefaultTimesOnTokenCreation = false };
        return key is null ? handler.CreateToken(payloadJson) : handler.CreateToken(payloadJson, new SigningCredentials(key, alg));
    }

    private static Task<TokenSet> Exchange(AuthClient auth, string nonce = Nonce) =>
        auth.ExchangeCodeAsync("code", "https://app/cb", "verifier", nonce: nonce);

    /// <summary>A1. Keycloak puts the client id in the id_token's aud whatever the access token's audience mapper
    /// adds (measured on 26.6); with "Add to ID token" on, the override joins it — and an id_token with several
    /// audiences names the client in azp too (OIDC Core §3.1.3.7; Keycloak always writes azp).</summary>
    [Theory]
    [InlineData("\"c\"", "")]
    [InlineData("[\"c\",\"extra-api\"]", ",\"azp\":\"c\"")]
    public async Task ExchangeCode_under_expected_audience_override_accepts_an_id_token_for_the_client_id(string audJson, string azp)
    {
        var key = NewKey();
        var auth = BuildWithOverride(key, out var issuer);
        StubToken(SignClaims(IdClaims(issuer, audJson, extra: azp), key));
        var ts = await Exchange(auth);
        Assert.Equal("AT", ts.AccessToken);
    }

    /// <summary>A2. Without the client id the id_token was not issued to this client — the override alone (what the
    /// id_token had to carry before) is refused too.</summary>
    [Theory]
    [InlineData("\"extra-api\"")]
    [InlineData("[\"extra-api\",\"account\"]")]
    [InlineData("\"someone-else\"")]
    public async Task ExchangeCode_under_override_refuses_an_id_token_whose_aud_lacks_the_client_id(string audJson)
    {
        var key = NewKey();
        var auth = BuildWithOverride(key, out var issuer);
        StubToken(SignClaims(IdClaims(issuer, audJson), key));
        var refused = await Assert.ThrowsAsync<KeycloakAuthException>(() => Exchange(auth));
        Assert.Equal("id_token validation failed", refused.Message);
        var validation = Assert.IsType<KeycloakTokenValidationException>(refused.InnerException);
        Assert.IsType<SecurityTokenInvalidAudienceException>(validation.InnerException);
    }

    /// <summary>A3. The exchange runs FIRST on the same client: the id_token check must not retarget the access
    /// check that shares its validator.</summary>
    [Fact]
    public async Task ValidateAsync_after_an_exchange_still_holds_access_tokens_to_the_override()
    {
        var key = NewKey();
        var auth = BuildWithOverride(key, out var issuer);
        StubToken(SignClaims(IdClaims(issuer, "\"c\""), key));
        await Exchange(auth);

        var access = await auth.ValidateAsync(SignClaims(AccessClaims(issuer, "[\"extra-api\",\"account\"]"), key));
        Assert.Contains(Override, access.Audience);
        var clientIdOnly = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => auth.ValidateAsync(SignClaims(AccessClaims(issuer, "\"c\""), key)));
        Assert.IsType<SecurityTokenInvalidAudienceException>(clientIdOnly.InnerException);
    }

    /// <summary>A4. Only the audience changes on the id_token path — every other check stays, each named by the
    /// IdentityModel cause so a row cannot pass on some other failure (aud is the client id in every row).</summary>
    [Theory]
    [InlineData("wrong issuer", typeof(SecurityTokenInvalidIssuerException))]
    [InlineData("RS384 outside the RS256 pin", typeof(SecurityTokenInvalidSignatureException))]
    [InlineData("expired 60s ago, past the 30s skew", typeof(SecurityTokenExpiredException))]
    [InlineData("no exp", typeof(SecurityTokenNoExpirationException))]
    [InlineData("unsigned", typeof(SecurityTokenInvalidSignatureException))]
    [InlineData("signed by another key", typeof(SecurityTokenSignatureKeyNotFoundException))]
    public async Task ExchangeCode_under_override_keeps_every_other_id_token_check(string check, Type cause)
    {
        var key = NewKey();
        var auth = BuildWithOverride(key, out var issuer);
        var idToken = check switch
        {
            "wrong issuer" => SignClaims(IdClaims("https://evil.example.com/realms/r", "\"c\""), key),
            "RS384 outside the RS256 pin" => SignClaims(IdClaims(issuer, "\"c\""), key, SecurityAlgorithms.RsaSha384),
            "expired 60s ago, past the 30s skew" => SignClaims(IdClaims(issuer, "\"c\"", expOffset: -60), key),
            "no exp" => SignClaims(IdClaims(issuer, "\"c\"", expOffset: null), key),
            "unsigned" => SignClaims(IdClaims(issuer, "\"c\""), key: null),
            "signed by another key" => SignClaims(IdClaims(issuer, "\"c\""), new RsaSecurityKey(RSA.Create(2048)) { KeyId = "k2" }),
            _ => throw new ArgumentOutOfRangeException(nameof(check)),
        };
        StubToken(idToken);
        var refused = await Assert.ThrowsAsync<KeycloakAuthException>(() => Exchange(auth));
        Assert.Equal("id_token validation failed", refused.Message);
        var validation = Assert.IsType<KeycloakTokenValidationException>(refused.InnerException);
        Assert.IsType(cause, validation.InnerException);
    }

    /// <summary>A4 (alg pin). Control for the RS384 row: IdentityModel reports a pin violation as a signature failure,
    /// so this shows the same token under the same key passes once the config's pin admits RS384 — the row fails on the
    /// pin, and the pin on the id_token path is the config's.</summary>
    [Fact]
    public async Task ExchangeCode_under_override_takes_the_algorithm_pin_from_the_config()
    {
        var key = NewKey();
        var auth = BuildWithOverride(key, out var issuer, algorithms: new[] { "RS256", "RS384" });
        StubToken(SignClaims(IdClaims(issuer, "\"c\""), key, SecurityAlgorithms.RsaSha384));
        Assert.Equal("AT", (await Exchange(auth)).AccessToken);
    }

    /// <summary>A4 (skew). The row above shows the skew is not IdentityModel's 5 minutes; this one shows it is not zero.</summary>
    [Fact]
    public async Task ExchangeCode_under_override_accepts_an_id_token_expired_within_the_30s_skew()
    {
        var key = NewKey();
        var auth = BuildWithOverride(key, out var issuer);
        StubToken(SignClaims(IdClaims(issuer, "\"c\"", expOffset: -10), key));
        Assert.Equal("AT", (await Exchange(auth)).AccessToken);
    }

    /// <summary>A4 (nonce). The nonce comparison is untouched: an id_token that passes every claim check is still
    /// refused by nonce alone.</summary>
    [Fact]
    public async Task ExchangeCode_under_override_still_compares_the_nonce()
    {
        var key = NewKey();
        var auth = BuildWithOverride(key, out var issuer);
        StubToken(SignClaims(IdClaims(issuer, "\"c\"", nonce: "server-nonce"), key));
        var refused = await Assert.ThrowsAsync<KeycloakAuthException>(() => Exchange(auth, nonce: "expected-nonce"));
        Assert.Equal("id_token nonce mismatch", refused.Message);
        Assert.Null(refused.InnerException);
    }

    // ── Token type and authorized party. ValidateAsync refuses a token typed as another kind than an access token
    // (JwtValidatorTests); the exchange validates an id_token, which Keycloak types "ID", so it does not — it requires typ
    // to be exactly "ID" instead (ExchangeCode_refuses_an_id_token_that_is_not_typed_ID, below) and then holds the
    // id_token's azp to the client id (OIDC Core §3.1.3.7 steps 4–5). ──

    private static string IssuerOf(KeycloakConfig cfg) => OidcEndpoints.For(cfg.ServerUrl, cfg.Realm).Issuer;

    /// <summary>The id_token Keycloak issues: typed "ID", with the client id as aud and azp.</summary>
    [Fact]
    public async Task ExchangeCode_accepts_an_id_token_typed_ID()
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        StubToken(SignClaims(Claims(IssuerOf(cfg), "\"c\"", extra: ",\"typ\":\"ID\",\"azp\":\"c\""), key));
        Assert.Equal("AT", (await Exchange(auth)).AccessToken);
    }

    [Theory]
    [InlineData("\"c\"", "")]
    [InlineData("[\"c\",\"other-client\"]", ",\"azp\":\"c\"")]
    public async Task ExchangeCode_accepts_an_id_token_whose_authorized_party_is_the_client(string audJson, string azp)
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        StubToken(SignClaims(IdClaims(IssuerOf(cfg), audJson, extra: azp), key));
        Assert.Equal("AT", (await Exchange(auth)).AccessToken);
    }

    /// <summary>An id_token that names this client among its audiences but was issued to another party — the second
    /// row is the shape a Python repro had accepted (aud ["web","evil"], azp "evil").</summary>
    [Theory]
    [InlineData("\"c\"", ",\"azp\":\"evil\"", "azp does not match the client id")]
    [InlineData("[\"c\",\"evil\"]", ",\"azp\":\"evil\"", "azp does not match the client id")]
    [InlineData("[\"c\",\"evil\"]", "", "azp is required when aud has more than one value")]
    public async Task ExchangeCode_refuses_an_id_token_issued_to_another_party(string audJson, string azp, string reason)
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        StubToken(SignClaims(IdClaims(IssuerOf(cfg), audJson, extra: azp), key));
        var refused = await Assert.ThrowsAsync<KeycloakAuthException>(() => Exchange(auth));
        Assert.Equal("id_token validation failed", refused.Message);
        var validation = Assert.IsType<KeycloakTokenValidationException>(refused.InnerException);
        Assert.Equal(reason, validation.Message);
    }

    /// <summary>The facade's access validation refuses the id_token the exchange accepts above.</summary>
    [Fact]
    public async Task ValidateAsync_refuses_an_id_token()
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => auth.ValidateAsync(SignClaims(Claims(IssuerOf(cfg), "\"c\"", extra: ",\"typ\":\"ID\",\"azp\":\"c\""), key)));
        Assert.Equal("not an access token (typ \"ID\")", refused.Message);
    }

    // ── A5: one key store. The id_token check must reuse the validator's ConfigurationManager — its JWKS cache,
    // 30s refresh gate, cold-cache backoff and last-known-good — never build a second one. ──

    private const string CertsPath = "/realms/r/protocol/openid-connect/certs";

    private int Hits(string path) => _mock.LogEntries.Count(e => e.RequestMessage?.Path == path);

    private void StubKeyStore(RsaSecurityKey key)
    {
        var p = key.Rsa!.ExportParameters(false);
        _mock.Given(Request.Create().WithPath(CertsPath).UsingGet())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBody($$"""{"keys":[{"kty":"RSA","kid":"{{key.KeyId}}","use":"sig","alg":"RS256","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}]}"""));
    }

    /// <summary>A5 through the facade's own wiring (<c>KeycloakClient.Create</c>): the exchange loads the store once
    /// and access validation reuses it.</summary>
    [Fact]
    public async Task Exchange_then_ValidateAsync_fetch_the_jwks_once_under_the_override()
    {
        var key = NewKey();
        var cfg = OverrideConfig();
        var issuer = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm).Issuer;
        StubKeyStore(key);
        var idToken = SignClaims(IdClaims(issuer, "\"c\""), key);
        var accessToken = SignClaims(AccessClaims(issuer, "\"extra-api\""), key);
        StubToken(idToken);

        using (var kc = KeycloakClient.Create(cfg))
        {
            await Exchange(kc.Auth);
            Assert.Equal(1, Hits(CertsPath));
            await kc.Auth.ValidateAsync(accessToken);
            Assert.Equal(1, Hits(CertsPath));
        }

        // Control: two key stores against the same IdP DO fetch twice — without it the counts above could not see a
        // second store.
        _mock.ResetLogEntries();
        using var http = new HttpClient();
        var opts = KeycloakClient.ValidatorOptionsFor(cfg, issuer);
        await new JwtValidator(issuer, opts, http).ValidateForAudienceAsync(idToken, cfg.ClientId);
        await new JwtValidator(issuer, opts, http).ValidateAsync(accessToken);
        Assert.Equal(2, Hits(CertsPath));
    }

    /// <summary>The id_token on a 200 token response meets <see cref="JwtValidator.MaxJwtBytes"/> before the exchange
    /// decodes it, nonce or not. Garbage one character over it is an auth error ending with the id_token sentence,
    /// not a token-validation error, and a client built by <c>KeycloakClient.Create</c> whose key store is still cold
    /// makes no JWKS request.</summary>
    [Fact]
    public async Task ExchangeCode_refuses_an_over_cap_id_token_before_any_key_store_request()
    {
        var key = NewKey();
        var cfg = OverrideConfig();
        var issuer = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm).Issuer;
        StubKeyStore(key);
        StubToken(new string('a', JwtValidator.MaxJwtBytes - 1) + "..");

        using var kc = KeycloakClient.Create(cfg);
        var refused = await Assert.ThrowsAsync<KeycloakAuthException>(() => Exchange(kc.Auth));
        Assert.EndsWith("token response id_token exceeds 256000 bytes", refused.Message);
        Assert.Null(refused.OAuthError);
        Assert.Null(refused.InnerException);
        Assert.Equal(0, Hits(CertsPath));

        // Control: the store is cold, not unreachable — a genuine access token on the same client loads it now.
        await kc.Auth.ValidateAsync(SignClaims(AccessClaims(issuer, "\"extra-api\""), key));
        Assert.Equal(1, Hits(CertsPath));
    }

    /// <summary>A5 (refetch gate). .NET refetches on a forged signature (<c>.claude/rules/dotnet.md</c>) — the forged
    /// id_token spends the ONE 30s window, so a forged access token right after it cannot open another.</summary>
    [Fact]
    public async Task Forged_id_token_and_forged_access_token_share_one_refetch_window()
    {
        var key = NewKey();
        var attacker = NewKey(); // same kid, different key: a signature failure, not an unknown kid
        var cfg = OverrideConfig();
        var issuer = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm).Issuer;
        StubKeyStore(key);
        using var http = new HttpClient();
        var opts = KeycloakClient.ValidatorOptionsFor(cfg, issuer);
        var auth = new AuthClient(cfg, OidcEndpoints.For(cfg.ServerUrl, cfg.Realm), new JwtValidator(issuer, opts, http), http);

        Assert.Contains(Override, (await auth.ValidateAsync(SignClaims(AccessClaims(issuer, "\"extra-api\""), key))).Audience);
        var warm = Hits(CertsPath);
        StubToken(SignClaims(IdClaims(issuer, "\"c\""), attacker));
        await Assert.ThrowsAsync<KeycloakAuthException>(() => Exchange(auth));
        var afterExchange = await SettledHitsAsync(CertsPath, warm);
        Assert.True(afterExchange > warm, "the forged id_token must reach the store's refetch — else nothing below is shared");

        await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => auth.ValidateAsync(SignClaims(AccessClaims(issuer, "\"extra-api\""), attacker)));
        Assert.Equal(afterExchange, await SettledHitsAsync(CertsPath, afterExchange));

        // Control: a second store has a window of its own and does refetch on the same forgery.
        var second = new JwtValidator(issuer, opts, http);
        await second.ValidateAsync(SignClaims(AccessClaims(issuer, "\"extra-api\""), key));
        var secondWarm = Hits(CertsPath);
        await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => second.ValidateAsync(SignClaims(AccessClaims(issuer, "\"extra-api\""), attacker)));
        Assert.True(await SettledHitsAsync(CertsPath, secondWarm) > secondWarm,
            "control: a separate store must refetch, else this test cannot see one");
    }

    /// <summary>ConfigurationManager may apply a requested refresh off the request thread (JwksEmptyKeysetTests):
    /// wait for the count to move past <paramref name="baseline"/>, then give a late request time to land.</summary>
    private async Task<int> SettledHitsAsync(string path, int baseline)
    {
        var deadline = DateTime.UtcNow.AddSeconds(3);
        while (Hits(path) == baseline && DateTime.UtcNow < deadline)
            await Task.Delay(25);
        await Task.Delay(300);
        return Hits(path);
    }

    /// <summary>A5 (cold-cache backoff). A failing IdP seen by the exchange opens the backoff window that access
    /// validation then honours — no second request reaches the IdP.</summary>
    [Fact]
    public async Task Cold_cache_backoff_opened_by_the_exchange_also_holds_ValidateAsync()
    {
        var cfg = OverrideConfig();
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        _mock.Given(Request.Create().WithPath(CertsPath).UsingGet())
             .RespondWith(Response.Create().WithStatusCode(503));
        var key = NewKey();
        StubToken(SignClaims(IdClaims(ep.Issuer, "\"c\""), key));
        var accessToken = SignClaims(AccessClaims(ep.Issuer, "\"extra-api\""), key);
        var frozen = new DateTimeOffset(2026, 9, 27, 12, 0, 0, TimeSpan.Zero);
        using var http = new HttpClient();
        var opts = KeycloakClient.ValidatorOptionsFor(cfg, ep.Issuer);
        JwtValidator Store() => new(ep.Issuer, opts, http, () => frozen, () => 1.0);
        var auth = new AuthClient(cfg, ep, Store(), http);

        await Assert.ThrowsAsync<KeycloakAuthException>(() => Exchange(auth));
        var afterExchange = Hits(CertsPath);
        Assert.True(afterExchange > 0, "the exchange must have reached the failing IdP");
        await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => auth.ValidateAsync(accessToken));
        Assert.Equal(afterExchange, Hits(CertsPath));

        // Control: a second store has no window yet and goes out.
        await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => Store().ValidateAsync(accessToken));
        Assert.True(Hits(CertsPath) > afterExchange, "control: a separate store must reach the IdP");
    }

    // ── Public id_token validation (registry id-token-validator-not-public). ValidateIdTokenAsync is exactly the check the
    // exchange runs on its id_token before it compares the nonce — ExchangeCodeAsync calls it, one path — plus the kind rule
    // of the id_token path: the payload typ must be exactly the string "ID" (an allow-list; ValidateAsync has its own, Bearer
    // and DPoP). No nonce parameter: the nonce comparison stays in the exchange. ──

    private const string NotAnIdToken = "not an id_token (typ is not \"ID\")";

    /// <summary>The id_token Keycloak issues (typ "ID", aud = azp = the client): the public method returns its claims, the
    /// nonce among them uncompared — and the same client's access validation refuses the same token: two public paths.</summary>
    [Fact]
    public async Task ValidateIdTokenAsync_accepts_the_id_token_Keycloak_issues_and_returns_its_claims()
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        var idToken = SignClaims(Claims(IssuerOf(cfg), "\"c\"", extra: ",\"typ\":\"ID\",\"azp\":\"c\""), key);

        var vt = await auth.ValidateIdTokenAsync(idToken);

        Assert.Equal("u", vt.Subject);
        Assert.Equal(IssuerOf(cfg), vt.Issuer);
        Assert.Equal(new[] { "c" }, vt.Audience);
        Assert.Equal("ID", vt.Claims["typ"]);
        Assert.Equal("c", vt.Claims["azp"]);
        Assert.Equal(Nonce, vt.Claims["nonce"]);
        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => auth.ValidateAsync(idToken));
        Assert.Equal("not an access token (typ \"ID\")", refused.Message);
    }

    /// <summary>The hole the kind rule closes: an access token (typ "Bearer") that names the client in aud and azp. Control:
    /// the same client's access validation accepts it — it passes every other check, so the refusal is the kind alone.</summary>
    [Fact]
    public async Task ValidateIdTokenAsync_refuses_an_access_token_that_names_the_client()
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        var accessToken = SignClaims(Claims(IssuerOf(cfg), "\"c\"", extra: ",\"typ\":\"Bearer\",\"azp\":\"c\""), key);

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => auth.ValidateIdTokenAsync(accessToken));

        Assert.Equal(NotAnIdToken, refused.Message);
        Assert.Null(refused.InnerException);
        Assert.Equal("c", (await auth.ValidateAsync(accessToken)).Claims["azp"]);
    }

    /// <summary>A typ that is not exactly the JSON string "ID" — absent, another case, a trailing space, or not a string
    /// (JSON null included). aud and azp are the client in every row.</summary>
    [Theory]
    [InlineData("")]
    [InlineData(",\"typ\":\"bearer\"")]
    [InlineData(",\"typ\":\"id\"")]
    [InlineData(",\"typ\":\"ID \"")]
    [InlineData(",\"typ\":42")]
    [InlineData(",\"typ\":null")]
    [InlineData(",\"typ\":[\"ID\"]")]
    [InlineData(",\"typ\":{\"typ\":\"ID\"}")]
    public async Task ValidateIdTokenAsync_refuses_a_token_whose_typ_is_not_exactly_ID(string typClaim)
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        var token = SignClaims(Claims(IssuerOf(cfg), "\"c\"", extra: ",\"azp\":\"c\"" + typClaim), key);

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => auth.ValidateIdTokenAsync(token));
        Assert.Equal(NotAnIdToken, refused.Message);
    }

    /// <summary>A back-channel logout token (OIDC Back-Channel Logout §2.4): Keycloak types it "Logout", its single aud is the
    /// client and it carries no azp — so the authorized-party rule passes — and it has an exp. Only the kind tells it apart.</summary>
    [Fact]
    public async Task ValidateIdTokenAsync_refuses_a_back_channel_logout_token()
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        var logoutToken = SignClaims(Claims(IssuerOf(cfg), "\"c\"",
            extra: ",\"typ\":\"Logout\",\"sid\":\"s-1\",\"events\":{\"http://schemas.openid.net/event/backchannel-logout\":{}}"), key);

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => auth.ValidateIdTokenAsync(logoutToken));
        Assert.Equal(NotAnIdToken, refused.Message);
    }

    /// <summary>The kind comes before the authorized party — being an id_token is the azp rule's premise (the nine languages
    /// check in this order). A token that breaks both rules (typ "Bearer", two audiences, no azp) gets the kind's constant
    /// message, not the azp one.</summary>
    [Fact]
    public async Task ValidateIdTokenAsync_checks_the_kind_before_the_authorized_party()
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        var token = SignClaims(Claims(IssuerOf(cfg), "[\"c\",\"other\"]", extra: ",\"typ\":\"Bearer\""), key);

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => auth.ValidateIdTokenAsync(token));
        Assert.Equal(NotAnIdToken, refused.Message);
    }

    /// <summary>ExpectedAudience holds access tokens only — the public id_token check holds aud to the client id. An id_token
    /// that names only the override is refused by the audience check (before the kind); controls: the same client accepts
    /// an id_token for the client id, and its access validation accepts an access token for the override.</summary>
    [Fact]
    public async Task ValidateIdTokenAsync_holds_aud_to_the_client_id_not_the_expected_audience_override()
    {
        var key = NewKey();
        var auth = BuildWithOverride(key, out var issuer);
        const string typed = ",\"typ\":\"ID\",\"azp\":\"c\"";

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => auth.ValidateIdTokenAsync(SignClaims(Claims(issuer, "\"extra-api\"", extra: typed), key)));
        Assert.IsType<SecurityTokenInvalidAudienceException>(refused.InnerException);
        Assert.Equal(new[] { "c" }, (await auth.ValidateIdTokenAsync(SignClaims(Claims(issuer, "\"c\"", extra: typed), key))).Audience);
        Assert.Contains(Override, (await auth.ValidateAsync(SignClaims(AccessClaims(issuer, "\"extra-api\""), key))).Audience);
    }

    /// <summary>Every other id_token check of the exchange holds on the public method too (it is the same function), each
    /// named by its IdentityModel cause; every row is typed "ID" with azp = the client, so no row passes on the kind.</summary>
    [Theory]
    [InlineData("wrong issuer", typeof(SecurityTokenInvalidIssuerException))]
    [InlineData("RS384 outside the RS256 pin", typeof(SecurityTokenInvalidSignatureException))]
    [InlineData("expired 60s ago, past the 30s skew", typeof(SecurityTokenExpiredException))]
    [InlineData("no exp", typeof(SecurityTokenNoExpirationException))]
    [InlineData("unsigned", typeof(SecurityTokenInvalidSignatureException))]
    [InlineData("signed by another key", typeof(SecurityTokenSignatureKeyNotFoundException))]
    public async Task ValidateIdTokenAsync_keeps_every_other_id_token_check(string check, Type cause)
    {
        var key = NewKey();
        var auth = BuildWithOverride(key, out var issuer);
        const string typed = ",\"typ\":\"ID\",\"azp\":\"c\"";
        var idToken = check switch
        {
            "wrong issuer" => SignClaims(Claims("https://evil.example.com/realms/r", "\"c\"", extra: typed), key),
            "RS384 outside the RS256 pin" => SignClaims(Claims(issuer, "\"c\"", extra: typed), key, SecurityAlgorithms.RsaSha384),
            "expired 60s ago, past the 30s skew" => SignClaims(Claims(issuer, "\"c\"", expOffset: -60, extra: typed), key),
            "no exp" => SignClaims(Claims(issuer, "\"c\"", expOffset: null, extra: typed), key),
            "unsigned" => SignClaims(Claims(issuer, "\"c\"", extra: typed), key: null),
            "signed by another key" => SignClaims(Claims(issuer, "\"c\"", extra: typed), new RsaSecurityKey(RSA.Create(2048)) { KeyId = "k2" }),
            _ => throw new ArgumentOutOfRangeException(nameof(check)),
        };

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => auth.ValidateIdTokenAsync(idToken));
        Assert.IsType(cause, refused.InnerException);
    }

    /// <summary>The authorized-party rule (OIDC Core §3.1.3.7 steps 4–5) holds on the public method; both tokens are typed "ID".</summary>
    [Theory]
    [InlineData("[\"c\",\"other\"]", ",\"typ\":\"ID\"", "azp is required when aud has more than one value")]
    [InlineData("\"c\"", ",\"typ\":\"ID\",\"azp\":\"evil\"", "azp does not match the client id")]
    public async Task ValidateIdTokenAsync_applies_the_authorized_party_rule(string audJson, string extra, string reason)
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => auth.ValidateIdTokenAsync(SignClaims(Claims(IssuerOf(cfg), audJson, extra: extra), key)));
        Assert.Equal(reason, refused.Message);
    }

    /// <summary>The inbound length cap holds on the public method, before any key store request — on a client built by
    /// <c>KeycloakClient.Create</c> whose store is cold.</summary>
    [Fact]
    public async Task ValidateIdTokenAsync_refuses_a_token_over_the_cap_before_any_key_store_request()
    {
        var cfg = OverrideConfig();
        StubKeyStore(NewKey());

        using var kc = KeycloakClient.Create(cfg);
        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => kc.Auth.ValidateIdTokenAsync(new string('a', JwtValidator.MaxJwtBytes - 1) + ".."));
        Assert.Contains("exceeds 256000 bytes", refused.Message);
        Assert.Equal(0, Hits(CertsPath));
    }

    /// <summary>A5 for the public method, through the facade's own wiring (<c>KeycloakClient.Create</c>): ValidateIdTokenAsync and
    /// ValidateAsync share the one key store — in either order, one JWKS fetch.</summary>
    [Fact]
    public async Task ValidateIdTokenAsync_and_ValidateAsync_fetch_the_jwks_once_under_the_override()
    {
        var key = NewKey();
        var cfg = OverrideConfig();
        var issuer = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm).Issuer;
        StubKeyStore(key);
        var idToken = SignClaims(Claims(issuer, "\"c\"", extra: ",\"typ\":\"ID\""), key);
        var accessToken = SignClaims(AccessClaims(issuer, "\"extra-api\""), key);

        using (var kc = KeycloakClient.Create(cfg))
        {
            Assert.Equal(new[] { "c" }, (await kc.Auth.ValidateIdTokenAsync(idToken)).Audience);
            Assert.Contains(Override, (await kc.Auth.ValidateAsync(accessToken)).Audience);
            Assert.Equal(1, Hits(CertsPath));
        }

        _mock.ResetLogEntries();
        using (var kc = KeycloakClient.Create(cfg))
        {
            Assert.Contains(Override, (await kc.Auth.ValidateAsync(accessToken)).Audience);
            Assert.Equal(new[] { "c" }, (await kc.Auth.ValidateIdTokenAsync(idToken)).Audience);
            Assert.Equal(1, Hits(CertsPath));
        }

        // Control: two clients are two key stores — the same two calls fetch twice.
        _mock.ResetLogEntries();
        using (var a = KeycloakClient.Create(cfg))
        using (var b = KeycloakClient.Create(cfg))
        {
            await a.Auth.ValidateIdTokenAsync(idToken);
            await b.Auth.ValidateAsync(accessToken);
        }
        Assert.Equal(2, Hits(CertsPath));
    }

    /// <summary>The exchange's id_token check is ValidateIdTokenAsync, so the kind rule holds there too. Everything but the
    /// kind is right (signature, iss, aud = azp = the client, exp, the nonce); the refusal keeps the exchange's mapping and
    /// its cause names the kind in a constant message.</summary>
    [Theory]
    [InlineData("")]
    [InlineData(",\"typ\":\"Bearer\"")]
    public async Task ExchangeCode_refuses_an_id_token_that_is_not_typed_ID(string typClaim)
    {
        var key = NewKey();
        var auth = BuildWithKey(out var cfg, key);
        StubToken(SignClaims(Claims(IssuerOf(cfg), "\"c\"", extra: ",\"azp\":\"c\"" + typClaim), key));

        var refused = await Assert.ThrowsAsync<KeycloakAuthException>(() => Exchange(auth));
        Assert.Equal("id_token validation failed", refused.Message);
        var validation = Assert.IsType<KeycloakTokenValidationException>(refused.InnerException);
        Assert.Equal(NotAnIdToken, validation.Message);
    }
}
