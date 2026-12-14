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
        Assert.Equal(serverUrl, c.ServerUrl);
    }

    // 아홉 언어 공유 벡터(config-validation-gaps) — 한 표로 둔다. 거부는 KeycloakConfigException · 메시지 접두 · 입력 미포함,
    // 수락은 생성 성공 + 저장된 ServerUrl 이 후행 슬래시를 뗀 입력이다.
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
        { true, "http://keycloak_server:8080" },
        { true, "https://kc.example.com/auth" },
        { true, "http://127.0.0.1:8080" },
        { true, "HTTP://kc.example.com" },
        { true, "https://kc.example.com////" },
        { true, "http://127.0.0.1:65535" },
        { true, "http://[::1]:8080" },
        { true, "http://user@kc.example.com" },
    };

    [Theory]
    [MemberData(nameof(ServerUrlVectors))]
    public void ConfigServerUrlVectors(bool accept, string serverUrl)
    {
        if (accept)
        {
            Assert.Equal(serverUrl.TrimEnd('/'), (Base() with { ServerUrl = serverUrl }).Normalized().ServerUrl);
            return;
        }
        var ex = Assert.Throws<KeycloakConfigException>(() => (Base() with { ServerUrl = serverUrl }).Normalized());
        Assert.StartsWith("ServerUrl must be an absolute http(s) URL: ", ex.Message, StringComparison.Ordinal);
        Assert.DoesNotContain(serverUrl, ex.Message, StringComparison.Ordinal);
        Assert.Null(ex.InnerException);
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
