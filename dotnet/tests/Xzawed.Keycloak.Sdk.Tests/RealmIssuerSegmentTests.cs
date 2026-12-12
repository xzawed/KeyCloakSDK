using System.Security.Cryptography;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Tokens;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// The configured realm is a realm name; it enters the issuer as Keycloak 26.6 writes it in <c>iss</c> and in the discovery
/// <c>issuer</c> (measured): its UTF-8 bytes with <c>A-Z a-z 0-9 - . _ ~ '</c> kept and every other byte as uppercase
/// <c>%XX</c>. Every endpoint and the discovery address derive from that issuer, and the validator compares <c>iss</c>
/// against it. The wire cases compare the RAW request target (<see cref="KeepAliveIdp.Req.Target"/>).
/// </summary>
[Trait("Category", "Unit")]
public sealed class RealmIssuerSegmentTests
{
    private const string Server = "https://kc.example.com";

    /// <summary>Realm name → what follows <c>{server}/realms/</c>. é, 😀 and TAB are built from code points.</summary>
    public static TheoryData<string, string> Cells => new()
    {
        { "x.y", "x.y" },
        { "my realm", "my%20realm" },
        { "r~" + char.ConvertFromUtf32(0xE9), "r~%C3%A9" },
        { "s'", "s'" },
        { "%2e%2e", "%252e%252e" },
        { "a/b", "a%2Fb" },
        { "e" + char.ConvertFromUtf32(0x1F600), "e%F0%9F%98%80" },
        { "t" + char.ConvertFromUtf32(0x09) + "x", "t%09x" },
    };

    [Theory]
    [MemberData(nameof(Cells))]
    public void RealmIssuerSegment_every_endpoint_derives_from_the_encoded_issuer(string realm, string segment)
    {
        var e = OidcEndpoints.For(Server, realm);
        var issuer = $"{Server}/realms/{segment}";
        var b = $"{issuer}/protocol/openid-connect";
        Assert.Equal(issuer, e.Issuer);
        Assert.Equal($"{b}/token", e.Token);
        Assert.Equal($"{b}/auth", e.Authorization);
        Assert.Equal($"{b}/token/introspect", e.Introspection);
        Assert.Equal($"{b}/logout", e.EndSession);
        Assert.Equal($"{b}/certs", e.Jwks);
    }

    [Theory]
    [InlineData("my realm", "my%20realm")]
    [InlineData("%2e%2e", "%252e%252e")]
    public async Task RealmIssuerSegment_client_credentials_request_target(string realm, string segment)
    {
        using var idp = new KeepAliveIdp(req => Idp.Answer(segment, req));
        await using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = idp.Url, Realm = realm, ClientId = "c", ClientSecret = "s" });
        await kc.Auth.ClientCredentialsTokenAsync();
        var want = $"/realms/{segment}/protocol/openid-connect/token";
        Assert.Equal(new[] { want }, idp.Seen.Select(r => r.Target).ToArray());
    }

    /// <summary>Validation reads discovery at <c>{issuer}/.well-known/openid-configuration</c> and the JWKS it names, and
    /// accepts a token whose <c>iss</c> is the encoded issuer; one whose <c>iss</c> carries the raw realm name is refused on
    /// the issuer.</summary>
    [Fact]
    public async Task RealmIssuerSegment_validate_reads_encoded_discovery_and_compares_encoded_issuer()
    {
        const string segment = "my%20realm";
        using var idp = new KeepAliveIdp(req => Idp.Answer(segment, req));
        await using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = idp.Url, Realm = "my realm", ClientId = "c", ClientSecret = "s" });

        var vt = await kc.Auth.ValidateAsync(Idp.Sign($"{idp.Url}/realms/{segment}"));
        Assert.Equal($"{idp.Url}/realms/{segment}", vt.Issuer);
        Assert.Equal(
            new[] { $"/realms/{segment}/.well-known/openid-configuration", $"/realms/{segment}/protocol/openid-connect/certs" },
            idp.Seen.Select(r => r.Target).ToArray());

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => kc.Auth.ValidateAsync(Idp.Sign($"{idp.Url}/realms/my realm")));
        Assert.IsType<SecurityTokenInvalidIssuerException>(refused.InnerException);
    }

    /// <summary>Answers by the raw target: discovery and certs under the encoded issuer, the token endpoint, anything else 404.</summary>
    private static class Idp
    {
        private static readonly RSA Rsa = RSA.Create(2048);
        private static readonly RsaSecurityKey Key = new(Rsa) { KeyId = "k1" };

        public static KeepAliveIdp.Resp Answer(string segment, KeepAliveIdp.Req req)
        {
            var host = req.Headers.TryGetValue("Host", out var h) ? h : "";
            var issuer = $"http://{host}/realms/{segment}";
            var p = Rsa.ExportParameters(false);
            var b = $"/realms/{segment}/protocol/openid-connect";
            return req.Target switch
            {
                var t when t == $"/realms/{segment}/.well-known/openid-configuration" =>
                    KeepAliveIdp.Resp.Json($$"""{"issuer":"{{issuer}}","jwks_uri":"{{issuer}}/protocol/openid-connect/certs"}"""),
                var t when t == $"{b}/certs" =>
                    KeepAliveIdp.Resp.Json($$"""{"keys":[{"kty":"RSA","use":"sig","alg":"RS256","kid":"k1","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}]}"""),
                var t when t == $"{b}/token" =>
                    KeepAliveIdp.Resp.Json("""{"access_token":"AT","token_type":"Bearer","expires_in":300}"""),
                _ => KeepAliveIdp.Resp.Empty(404),
            };
        }

        public static string Sign(string issuer) => new JsonWebTokenHandler().CreateToken(new SecurityTokenDescriptor
        {
            Issuer = issuer,
            Audience = "c",
            Expires = DateTime.UtcNow.AddMinutes(5),
            Claims = new Dictionary<string, object> { ["sub"] = "u1", ["typ"] = "Bearer" },
            SigningCredentials = new SigningCredentials(Key, SecurityAlgorithms.RsaSha256),
        });
    }
}
