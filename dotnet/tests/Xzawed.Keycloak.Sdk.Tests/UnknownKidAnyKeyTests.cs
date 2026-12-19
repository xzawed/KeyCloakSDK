#pragma warning disable CS0618 // JwtValidatorOptions.Issuer: obsolete (never read) yet required — every initializer sets it
using System;
using System.Net.Http;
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

/// <summary>
/// The header <c>kid</c> picks the key (registry <c>dotnet-unknown-kid-any-key</c>): a token whose <c>kid</c> names no key
/// of the set — differing only in case included — or that has none is refused, even when another key of the set verifies
/// its signature. IdentityModel's default tried every key and accepted all three (measured on 8.25.0); the other eight
/// SDKs look the key up by the exact <c>kid</c>.
/// </summary>
public class UnknownKidAnyKeyTests
{
    private const string JwksPath = "/realms/it-realm/protocol/openid-connect/certs";
    private static readonly RSA A = RSA.Create(2048);
    private static readonly RSA B = RSA.Create(2048);

    private static string Jwk(RSA rsa, string kid)
    {
        var p = rsa.ExportParameters(false);
        return $$"""{"kty":"RSA","kid":"{{kid}}","use":"sig","alg":"RS256","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}""";
    }

    private static string Token(string issuer, RSA rsa, string? kid, string typ = "Bearer")
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var payload = $$"""{"iss":"{{issuer}}","sub":"u","aud":"it-client","azp":"it-client","exp":{{now + 300}},"iat":{{now}},"typ":"{{typ}}"}""";
        var key = new RsaSecurityKey(rsa);
        if (kid is not null) key.KeyId = kid;
        return new JsonWebTokenHandler { SetDefaultTimesOnTokenCreation = false }
            .CreateToken(payload, new SigningCredentials(key, SecurityAlgorithms.RsaSha256));
    }

    private static (WireMockServer Server, string Issuer, JwtValidator Validator, HttpClient Http) Fixture()
    {
        var server = WireMockServer.Start();
        var issuer = $"{server.Urls[0]}/realms/it-realm";
        server.Given(Request.Create().WithPath(JwksPath).UsingGet())
            .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                .WithBody($$"""{"keys":[{{Jwk(A, "a")}},{{Jwk(B, "b")}}]}"""));
        var http = new HttpClient();
        return (server, issuer, new JwtValidator(issuer, new JwtValidatorOptions { Issuer = issuer, Audiences = new[] { "it-client" } }, http), http);
    }

    [Theory]
    [InlineData("zzz-unknown")] // in no key of the set
    [InlineData("A")]           // key "a" differs only in case
    [InlineData(null)]          // no kid header
    public async Task Unknown_kid_any_key_is_refused_on_the_access_path(string? kid)
    {
        var (server, issuer, v, http) = Fixture();
        using (server) using (http)
        {
            var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(issuer, A, kid)));
            Assert.Equal("IDX10503: unknown kid", refused.Message);
            Assert.IsType<SecurityTokenSignatureKeyNotFoundException>(refused.InnerException);
        }
    }

    [Theory]
    [InlineData("zzz-unknown")]
    [InlineData("A")]
    [InlineData(null)]
    public async Task Unknown_kid_any_key_is_refused_on_the_id_token_path(string? kid)
    {
        var (server, issuer, v, http) = Fixture();
        using (server) using (http)
        {
            var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
                () => v.ValidateForAudienceAsync(Token(issuer, A, kid, typ: "ID"), "it-client"));
            Assert.Equal("IDX10503: unknown kid", refused.Message);
        }
    }

    /// <summary>Control: the key the kid names verifies — accepted on both paths; a kid naming the other key fails its
    /// signature, as before.</summary>
    [Fact]
    public async Task Unknown_kid_any_key_control_the_named_key_is_accepted()
    {
        var (server, issuer, v, http) = Fixture();
        using (server) using (http)
        {
            Assert.Equal("u", (await v.ValidateAsync(Token(issuer, A, "a"))).Subject);
            Assert.Equal("u", (await v.ValidateAsync(Token(issuer, B, "b"))).Subject);
            Assert.Equal("u", (await v.ValidateForAudienceAsync(Token(issuer, A, "a", typ: "ID"), "it-client")).Subject);
            var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(issuer, A, "b")));
            Assert.Equal("IDX10511: signature invalid", refused.Message);
        }
    }
}
