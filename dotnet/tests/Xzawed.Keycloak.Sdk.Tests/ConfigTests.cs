using System.Linq;
using Xunit;
using Xzawed.Keycloak;

namespace Xzawed.Keycloak.Sdk.Tests;

public class ConfigTests
{
    static KeycloakConfig Base() => new() { ServerUrl = "https://kc.example.com", Realm = "r", ClientId = "c" };

    [Theory]
    [InlineData("")]
    [InlineData("   ")]
    public void Normalized_rejects_blank_required(string blank)
    {
        Assert.Throws<KeycloakConfigException>(() => (Base() with { ServerUrl = blank }).Normalized());
        Assert.Throws<KeycloakConfigException>(() => (Base() with { Realm = blank }).Normalized());
        Assert.Throws<KeycloakConfigException>(() => (Base() with { ClientId = blank }).Normalized());
    }

    [Fact]
    public void Normalized_strips_trailing_slash_and_applies_defaults()
    {
        var c = (Base() with { ServerUrl = "https://kc.example.com/" }).Normalized();
        Assert.Equal("https://kc.example.com", c.ServerUrl);
        Assert.Equal(30, c.ClockSkewSeconds);
        Assert.Equal(10_000, c.ConnectTimeoutMs);
        Assert.Equal(30_000, c.ReadTimeoutMs);
        Assert.Empty(c.Scopes);
        Assert.Null(c.ExpectedAudience);   // unset => the validator expects ClientId
        Assert.Equal(new[] { "RS256" }, c.SignatureAlgorithms);
    }

    [Theory]
    [InlineData("kc.example.com")]
    [InlineData("http://kc example.com")]
    [InlineData("ftp://kc.example.com")]
    [InlineData("http://127.0.0.1:65536")]
    public void Normalized_rejects_server_url_that_is_not_absolute_http(string serverUrl)
    {
        var ex = Assert.Throws<KeycloakConfigException>(() => (Base() with { ServerUrl = serverUrl }).Normalized());
        Assert.StartsWith("ServerUrl must be an absolute http(s) URL", ex.Message);
        Assert.DoesNotContain(serverUrl, ex.Message);
    }

    [Theory]
    [InlineData("http://keycloak_server:8080")] // docker compose 서비스명 — 호스트의 '_'
    [InlineData("https://kc.example.com/auth")]
    [InlineData("http://127.0.0.1:8080")]
    [InlineData("HTTP://kc.example.com")]
    [InlineData("http://127.0.0.1:65535")]
    public void Normalized_accepts_absolute_http_server_url(string serverUrl)
    {
        var c = (Base() with { ServerUrl = serverUrl }).Normalized();
        Assert.Equal(CanonicalServerUrlOf(serverUrl), c.ServerUrl);
    }

    // 아홉 언어 공유 벡터(config-validation-gaps) — 한 표로 둔다. 거부는 KeycloakConfigException · 메시지 접두 · 입력 미포함,
    // 수락은 생성 성공 + 저장된 ServerUrl 이 정규형(정규형 표에 없으면 후행 슬래시를 뗀 입력)이다.
    public static TheoryData<bool, string> ServerUrlVectors => new()
    {
        { false, "kc.example.com" },
        { false, "kc.example:8080" },
        { false, "http://kc example.com" },
        { false, "ftp://kc.example.com" },
        { false, "http:foo" },
        { false, "/relative" },
        { false, "http://" },
        { false, "http://[::1" },
        { false, "http://127.0.0.1:65536" },
        { false, "http://:8080" },
        { false, " http://kc.example.com" },
        { false, "http://kc.example.com " },
        { false, "http://kc.exa\tmple.com" },
        { false, "http://kc.example.com/?x=1" },
        { false, "http://kc.example.com#f" },
        { false, "http://kc.example.com:0" },
        { false, "http://kc.example.com:" },
        { false, "http://[::1]:" },
        { false, "http://user@kc.example.com" },
        { false, "http://user:pw@kc.example.com:8080" },
        { false, "http://@kc.example.com" },
        { true, "http://keycloak_server:8080" },
        { true, "https://kc.example.com/auth" },
        { true, "http://127.0.0.1:8080" },
        { true, "HTTP://kc.example.com" },
        { true, "https://kc.example.com////" },
        { true, "http://127.0.0.1:65535" },
        { true, "http://[::1]:8080" },
    };

    [Theory]
    [MemberData(nameof(ServerUrlVectors))]
    public void ConfigServerUrlVectors(bool accept, string serverUrl)
    {
        if (accept)
        {
            Assert.Equal(CanonicalServerUrlOf(serverUrl), (Base() with { ServerUrl = serverUrl }).Normalized().ServerUrl);
            return;
        }
        var ex = Assert.Throws<KeycloakConfigException>(() => (Base() with { ServerUrl = serverUrl }).Normalized());
        Assert.StartsWith("ServerUrl must be an absolute http(s) URL: ", ex.Message, StringComparison.Ordinal);
        Assert.DoesNotContain(serverUrl, ex.Message, StringComparison.Ordinal);
        Assert.Null(ex.InnerException);
    }

    // 사유가 정해진 거부(아홉 언어 공통 정규형 계약) — userinfo 는 입력을 싣지 않는 고정 문장, 빈 포트(`host:`)는 포트 0 과
    // 같은 거부다. 사유 문장 자체가 `user` 를 품으므로 「user 미포함」 대신 정확한 일치와 `pw` · host · `@` 미포함으로 본다.
    public static TheoryData<string, string> ServerUrlRefusalReasons => new()
    {
        { "http://user@kc.example.com", "userinfo not allowed" },
        { "http://user:pw@kc.example.com:8080", "userinfo not allowed" },
        { "http://@kc.example.com", "userinfo not allowed" },
        { "http://kc.example.com:", "port out of range" },
        { "http://[::1]:", "port out of range" },
    };

    [Theory]
    [MemberData(nameof(ServerUrlRefusalReasons))]
    public void ConfigServerUrlRefusalReason(string serverUrl, string reason)
    {
        var ex = Assert.Throws<KeycloakConfigException>(() => (Base() with { ServerUrl = serverUrl }).Normalized());
        Assert.Equal($"ServerUrl must be an absolute http(s) URL: {reason}", ex.Message);
        Assert.DoesNotContain("pw", ex.Message, StringComparison.Ordinal);
        Assert.DoesNotContain("kc.example", ex.Message, StringComparison.Ordinal);
        Assert.DoesNotContain("@", ex.Message, StringComparison.Ordinal);
    }

    // 정규형(registry config-server-url-issuer-normalisation) — ServerUrl → realm `r` 의 issuer. Keycloak 26.6.4 는 `iss` 에
    // 대문자 스킴 · 기본 포트 · 0 으로 채운 포트를 쓰지 않고 host 대소문자는 지킨다. 정규 ServerUrl 은 issuer 에서 `/realms/r` 을
    // 뗀 값이다.
    public static TheoryData<string, string> ServerUrlCanonicalVectors => new()
    {
        { "HTTP://kc.example.com", "http://kc.example.com/realms/r" },
        { "Https://KC.example.com:443/auth/", "https://KC.example.com/auth/realms/r" },
        { "http://kc.example.com:80", "http://kc.example.com/realms/r" },
        { "https://kc.example.com:443", "https://kc.example.com/realms/r" },
        { "http://kc.example.com:443", "http://kc.example.com:443/realms/r" },
        { "https://kc.example.com:80", "https://kc.example.com:80/realms/r" },
        { "http://kc.example.com:080", "http://kc.example.com/realms/r" },
        { "http://kc.example.com:08080", "http://kc.example.com:8080/realms/r" },
        { "http://KC.Example.COM:8080", "http://KC.Example.COM:8080/realms/r" },
        { "http://[::1]:80", "http://[::1]/realms/r" },
        { "http://[::1]:8080/", "http://[::1]:8080/realms/r" },
        { "HTTP://kc.example.com:80/auth", "http://kc.example.com/auth/realms/r" },
        { "http://kc.example.com:8080/Auth", "http://kc.example.com:8080/Auth/realms/r" },
    };

    /// <summary>The canonical ServerUrl of an input — from the canonical table when it is there, else the input minus its
    /// trailing slashes.</summary>
    internal static string CanonicalServerUrlOf(string serverUrl)
    {
        foreach (var row in ServerUrlCanonicalVectors)
        {
            if ((string)row[0] == serverUrl)
                return ((string)row[1])[..^"/realms/r".Length];
        }
        return serverUrl.TrimEnd('/');
    }

    [Theory]
    [MemberData(nameof(ServerUrlCanonicalVectors))]
    public void ConfigServerUrlCanonical(string serverUrl, string issuer)
    {
        var c = (Base() with { ServerUrl = serverUrl }).Normalized();
        Assert.Equal(issuer[..^"/realms/r".Length], c.ServerUrl);
        var ep = OidcEndpoints.For(c.ServerUrl, c.Realm);
        Assert.Equal(issuer, ep.Issuer);
        Assert.Equal($"{issuer}/protocol/openid-connect/token", ep.Token);
        Assert.Equal($"{issuer}/protocol/openid-connect/certs", ep.Jwks);
    }

    // No port written: nothing to drop — an IPv6 literal without a port and a host without one stay as written.
    [Theory]
    [InlineData("HTTP://[::1]", "http://[::1]")]
    [InlineData("https://KC.example.com/auth", "https://KC.example.com/auth")]
    public void ConfigServerUrlCanonicalWithoutPort(string serverUrl, string canonical)
    {
        Assert.Equal(canonical, (Base() with { ServerUrl = serverUrl }).Normalized().ServerUrl);
    }

    [Fact]
    public void ConfigServerUrlCanonicalTokenEndpointKeepsHostCase()
    {
        var c = (Base() with { ServerUrl = "Https://KC.example.com:443/auth/" }).Normalized();
        var ep = OidcEndpoints.For(c.ServerUrl, c.Realm);
        Assert.Equal("https://KC.example.com/auth/realms/r", ep.Issuer);
        Assert.Equal("https://KC.example.com/auth/realms/r/protocol/openid-connect/token", ep.Token);
    }

    // System.Uri reads a backslash authority as http://kc (measured on net8 and net10) while ServerUrl would keep the
    // string as written, so the issuer would be wrong — rule (b) refuses what does not start with http:// or https://.
    [Theory]
    [InlineData(@"http:\\kc.example.com")]
    [InlineData(@"http:/\kc.example.com")]
    public void ConfigServerUrlBackslashAuthorityIsRefused(string serverUrl)
    {
        var ex = Assert.Throws<KeycloakConfigException>(() => (Base() with { ServerUrl = serverUrl }).Normalized());
        Assert.Equal("ServerUrl must be an absolute http(s) URL: must start with http:// or https://", ex.Message);
    }

    [Fact]
    public void SignatureAlgorithms_custom_values_are_preserved()
    {
        var c = (Base() with { SignatureAlgorithms = new[] { "ES256", "RS256" } }).Normalized();
        Assert.Equal(new[] { "ES256", "RS256" }, c.SignatureAlgorithms);
    }

    [Fact]
    public void Normalized_rejects_empty_signature_algorithms()
    {
        Assert.Throws<KeycloakConfigException>(
            () => (Base() with { SignatureAlgorithms = System.Array.Empty<string>() }).Normalized());
    }

    [Fact]
    public void ToString_masks_client_secret()
    {
        var c = Base() with { ClientSecret = "supersecret" };
        var s = c.ToString();
        Assert.Contains("***", s);
        Assert.DoesNotContain("supersecret", s);
        Assert.Equal("supersecret", c.ClientSecret); // property access returns real value
    }

    [Fact]
    public void ToString_without_secret_has_no_mask()
    {
        Assert.DoesNotContain("***", Base().ToString());
    }

    [Fact]
    public void JsonSerialize_masks_client_secret()
    {
        var json = System.Text.Json.JsonSerializer.Serialize(Base() with { ClientSecret = "supersecret" });
        Assert.Contains("***", json);
        Assert.DoesNotContain("supersecret", json);
    }

    // Covers the converter's null-secret branch (WriteNull) — Base() has no ClientSecret.
    [Fact]
    public void JsonSerialize_null_secret_writes_null()
    {
        var json = System.Text.Json.JsonSerializer.Serialize(Base());
        Assert.Contains("\"clientSecret\":null", json);
    }

    // Covers the converter's foreach body branch (non-empty Scopes) vs the empty-Scopes skip above.
    [Fact]
    public void JsonSerialize_writes_scopes()
    {
        var json = System.Text.Json.JsonSerializer.Serialize(Base() with { Scopes = new[] { "openid", "profile" } });
        Assert.Contains("openid", json);
        Assert.Contains("profile", json);
    }
}
