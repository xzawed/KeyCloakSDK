using System.Security.Cryptography;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Tokens;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// <see cref="KeycloakConfig.FrontendUrl"/> (registry <c>public-internal-url-split-absent</c>): Keycloak behind a proxy writes
/// its public URL in <c>iss</c> while the backend calls it on an internal one (measured on Keycloak 26.6). Set, the issuer
/// and the authorization endpoint come from it; token, introspection, end-session, JWKS and admin stay on ServerUrl. Unset or
/// exactly "" changes nothing. The wire cases use a frontend host under <c>.invalid</c> (RFC 2606 — never resolves), so a
/// request sent there fails the call; every request the IdP sees is compared by its raw target.
/// </summary>
[Trait("Category", "Unit")]
public sealed class FrontendUrlTests
{
    private const string Server = "https://kc-internal.example:8443";
    private const string Frontend = "https://Public.Example.invalid:9443";
    private const string Realm = "my realm";
    private const string Segment = "my%20realm";
    private const string Nonce = "the-nonce";

    private static KeycloakConfig Base() => new() { ServerUrl = "https://kc.example.com", Realm = "r", ClientId = "c" };

    // (a) 미지정 · "" — 오늘과 같은 엔드포인트.
    [Theory]
    [InlineData(null)]
    [InlineData("")]
    public void FrontendUrl_unset_or_empty_endpoints_are_unchanged(string? frontendUrl)
    {
        var today = OidcEndpoints.For(Server, Realm);
        Assert.Equal(today, OidcEndpoints.For(Server, Realm, frontendUrl));

        var cfg = new KeycloakConfig { ServerUrl = Server, Realm = Realm, ClientId = "c", FrontendUrl = frontendUrl }.Normalized();
        Assert.Null(cfg.FrontendUrl);
        Assert.Equal(today, OidcEndpoints.For(cfg.ServerUrl, cfg.Realm, cfg.FrontendUrl));
    }

    // (b) 지정 — issuer · authorization 은 frontend, 나머지는 serverUrl. 호스트가 다르고 realm 은 인코딩이 필요하다.
    [Fact]
    public void FrontendUrl_set_issuer_and_authorization_from_frontend_rest_from_server()
    {
        var e = OidcEndpoints.For(Server, Realm, Frontend);
        var front = $"{Frontend}/realms/{Segment}";
        var back = $"{Server}/realms/{Segment}/protocol/openid-connect";
        Assert.Equal(front, e.Issuer);
        Assert.Equal($"{front}/protocol/openid-connect/auth", e.Authorization);
        Assert.Equal($"{back}/token", e.Token);
        Assert.Equal($"{back}/token/introspect", e.Introspection);
        Assert.Equal($"{back}/logout", e.EndSession);
        Assert.Equal($"{back}/certs", e.Jwks);
    }

    // (f) 정규형 — ServerUrl 과 같은 규칙.
    [Theory]
    [InlineData("HTTPS://Public.Example:443/", "https://Public.Example")]
    [InlineData("http://Public.Example:80", "http://Public.Example")]
    [InlineData("https://Public.Example:00443//", "https://Public.Example")]
    [InlineData("http://Public.Example:08080/auth/", "http://Public.Example:8080/auth")]
    public void FrontendUrl_is_canonicalised_like_server_url(string frontendUrl, string canonical)
    {
        Assert.Equal(canonical, (Base() with { FrontendUrl = frontendUrl }).Normalized().FrontendUrl);
    }

    // (f) 거부 — ServerUrl 과 같은 사유, 필드 이름만 바뀐다. 입력을 싣지 않는다.
    [Theory]
    [InlineData("ftp://x", "scheme must be http or https")]
    [InlineData("https://user@x", "userinfo not allowed")]
    [InlineData("https://x?q", "query and fragment are not allowed")]
    [InlineData("https://x#f", "query and fragment are not allowed")]
    [InlineData("https://x:", "port out of range")]
    [InlineData("https://x:0", "port out of range")]
    [InlineData("   ", "not an absolute URI")]
    public void FrontendUrl_invalid_is_refused_without_echo(string frontendUrl, string reason)
    {
        var ex = Assert.Throws<KeycloakConfigException>(() => (Base() with { FrontendUrl = frontendUrl }).Normalized());
        Assert.Equal($"FrontendUrl must be an absolute http(s) URL: {reason}", ex.Message);
        Assert.Null(ex.InnerException);
        if (frontendUrl.Trim().Length > 0)
            Assert.DoesNotContain(frontendUrl, ex.Message, StringComparison.Ordinal);
        Assert.DoesNotContain("@", ex.Message, StringComparison.Ordinal);
    }

    // 같은 규칙 함수 — 아홉 언어 공유 ServerUrl 벡터 전부에서 FrontendUrl 의 판정 · 사유 · 정규형이 ServerUrl 과 같다.
    [Theory]
    [MemberData(nameof(ConfigTests.ServerUrlVectors), MemberType = typeof(ConfigTests))]
    public void FrontendUrl_matches_server_url_on_every_shared_vector(bool accept, string url)
    {
        if (accept)
        {
            var server = (Base() with { ServerUrl = url }).Normalized().ServerUrl;
            Assert.Equal(server, (Base() with { FrontendUrl = url }).Normalized().FrontendUrl);
            return;
        }
        var serverEx = Assert.Throws<KeycloakConfigException>(() => (Base() with { ServerUrl = url }).Normalized());
        var frontEx = Assert.Throws<KeycloakConfigException>(() => (Base() with { FrontendUrl = url }).Normalized());
        const string prefix = "ServerUrl must be an absolute http(s) URL: ";
        Assert.StartsWith(prefix, serverEx.Message, StringComparison.Ordinal);
        Assert.Equal("FrontendUrl must be an absolute http(s) URL: " + serverEx.Message[prefix.Length..], frontEx.Message);
        Assert.DoesNotContain(url, frontEx.Message, StringComparison.Ordinal);
    }

    // 같은 지점 — ServerUrl 이 먼저 검사된다(둘 다 틀리면 ServerUrl 사유).
    [Fact]
    public void FrontendUrl_is_checked_after_server_url()
    {
        var ex = Assert.Throws<KeycloakConfigException>(
            () => (Base() with { ServerUrl = "ftp://a", FrontendUrl = "ftp://b" }).Normalized());
        Assert.Equal("ServerUrl must be an absolute http(s) URL: scheme must be http or https", ex.Message);
        var create = Assert.Throws<KeycloakConfigException>(() => KeycloakClient.Create(Base() with { FrontendUrl = "ftp://x" }));
        Assert.Equal("FrontendUrl must be an absolute http(s) URL: scheme must be http or https", create.Message);
    }

    // (c) 브라우저가 받는 인가 요청 URL 은 frontend 의 authorization 엔드포인트에서 시작한다.
    [Fact]
    public void FrontendUrl_authorization_request_url_starts_at_frontend()
    {
        using var kc = KeycloakClient.Create(new KeycloakConfig
        {
            ServerUrl = Server,
            Realm = Realm,
            ClientId = "c",
            FrontendUrl = "HTTPS://Public.Example.invalid:9443/",
        });
        var url = kc.Auth.CreateAuthorizationRequest("https://app.example/cb").Url;
        Assert.StartsWith($"{Frontend}/realms/{Segment}/protocol/openid-connect/auth?", url, StringComparison.Ordinal);
    }

    // (d) + (e) 검증기는 frontend issuer 토큰만 받는다(serverUrl issuer 는 거부 — 대안 목록 없음). JWKS · 그랜트 · introspection ·
    // logout 은 모두 serverUrl 호스트로 간다 — frontend 는 https 이고 serverUrl 은 http 라 JWKS 의 https 강제도 serverUrl 을 따라야 한다.
    [Fact]
    public async Task FrontendUrl_validation_accepts_frontend_issuer_and_traffic_stays_on_server_url()
    {
        var frontIssuer = $"{Frontend}/realms/{Segment}";
        using var idp = new KeepAliveIdp(req => Idp.Answer(req, Idp.Sign(frontIssuer, "ID")));
        var backIssuer = $"{idp.Url}/realms/{Segment}";
        await using var kc = KeycloakClient.Create(new KeycloakConfig
        {
            ServerUrl = idp.Url,
            Realm = Realm,
            ClientId = "c",
            ClientSecret = "s",
            FrontendUrl = Frontend + "/",
        });

        var vt = await kc.Auth.ValidateAsync(Idp.Sign(frontIssuer, "Bearer"));
        Assert.Equal(frontIssuer, vt.Issuer);
        Assert.Equal("u1", (await kc.Auth.ValidateIdTokenAsync(Idp.Sign(frontIssuer, "ID"))).Subject);

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => kc.Auth.ValidateAsync(Idp.Sign(backIssuer, "Bearer")));
        Assert.IsType<SecurityTokenInvalidIssuerException>(refused.InnerException);
        var refusedId = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => kc.Auth.ValidateIdTokenAsync(Idp.Sign(backIssuer, "ID")));
        Assert.IsType<SecurityTokenInvalidIssuerException>(refusedId.InnerException);

        Assert.Equal("AT", (await kc.Auth.ClientCredentialsTokenAsync()).AccessToken);
        Assert.Equal("AT", (await kc.Auth.ExchangeCodeAsync("code", "https://app.example/cb", "verifier", nonce: Nonce)).AccessToken);
        Assert.True((await kc.Auth.IntrospectAsync("AT")).Active);
        await kc.Auth.LogoutAsync("RT");

        var b = $"/realms/{Segment}/protocol/openid-connect";
        var targets = idp.Seen.Select(r => r.Target).ToArray();
        Assert.All(targets, t => Assert.StartsWith(b + "/", t, StringComparison.Ordinal));
        Assert.Contains($"{b}/certs", targets);
        Assert.Contains($"{b}/token", targets);
        Assert.Contains($"{b}/token/introspect", targets);
        Assert.Contains($"{b}/logout", targets);
    }

    /// <summary>Answers by the raw target under the encoded realm: certs, token (with an id_token), introspection, logout.</summary>
    private static class Idp
    {
        private static readonly RSA Rsa = RSA.Create(2048);
        private static readonly RsaSecurityKey Key = new(Rsa) { KeyId = "k1" };

        public static KeepAliveIdp.Resp Answer(KeepAliveIdp.Req req, string idToken)
        {
            var p = Rsa.ExportParameters(false);
            const string b = $"/realms/{Segment}/protocol/openid-connect";
            return req.Target switch
            {
                $"{b}/certs" =>
                    KeepAliveIdp.Resp.Json($$"""{"keys":[{"kty":"RSA","use":"sig","alg":"RS256","kid":"k1","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}]}"""),
                $"{b}/token" =>
                    KeepAliveIdp.Resp.Json($$"""{"access_token":"AT","token_type":"Bearer","expires_in":300,"id_token":"{{idToken}}"}"""),
                $"{b}/token/introspect" => KeepAliveIdp.Resp.Json("""{"active":true}"""),
                $"{b}/logout" => KeepAliveIdp.Resp.Empty(204),
                _ => KeepAliveIdp.Resp.Empty(404),
            };
        }

        public static string Sign(string issuer, string typ) => new JsonWebTokenHandler().CreateToken(new SecurityTokenDescriptor
        {
            Issuer = issuer,
            Audience = "c",
            Expires = DateTime.UtcNow.AddMinutes(5),
            Claims = new Dictionary<string, object> { ["sub"] = "u1", ["typ"] = typ, ["azp"] = "c", ["nonce"] = Nonce },
            SigningCredentials = new SigningCredentials(Key, SecurityAlgorithms.RsaSha256),
        });
    }
}
