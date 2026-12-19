#pragma warning disable CS0618 // JwtValidatorOptions.Issuer: obsolete (never read) yet required — every initializer sets it
using System;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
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
/// A header with no non-empty string <c>kid</c> is refused before any JWKS fetch or refetch, as an unknown kid (registry
/// <c>kid-missing-divergent</c>) — Keycloak writes one on every token, and a refetch cannot add one. Left to IdentityModel,
/// a kid-less token signed by a key outside the set asked for a forced refetch; one signed by a key of the set reached
/// <c>RequireKidSelectedKey</c> only after the JWKS load.
/// </summary>
public class KidMissingTests
{
    private const string JwksPath = "/realms/it-realm/protocol/openid-connect/certs";
    private static readonly RSA Realm = RSA.Create(2048);
    private static readonly RSA Stranger = RSA.Create(2048);

    private static string B64(string s) => Base64UrlEncoder.Encode(Encoding.UTF8.GetBytes(s));

    /// <summary>RS256 over <paramref name="headerJson"/> by hand — the handler writes no non-string kid.</summary>
    private static string Token(string issuer, RSA rsa, string headerJson, string typ = "Bearer")
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var input = B64(headerJson) + "." + B64($$"""{"iss":"{{issuer}}","sub":"u","aud":"it-client","azp":"it-client","exp":{{now + 300}},"iat":{{now}},"typ":"{{typ}}"}""");
        var sig = rsa.SignData(Encoding.ASCII.GetBytes(input), HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        return input + "." + Base64UrlEncoder.Encode(sig);
    }

    [Theory]
    [InlineData("""{"alg":"RS256","typ":"JWT"}""", false)]        // no kid, signed by the realm key
    [InlineData("""{"alg":"RS256","typ":"JWT"}""", true)]         // no kid, signed by a key outside the set
    [InlineData("""{"alg":"RS256","kid":"","typ":"JWT"}""", false)] // an empty kid
    [InlineData("""{"alg":"RS256","kid":"","typ":"JWT"}""", true)]  // an empty kid, signed by a key outside the set
    public async Task Kid_missing_is_refused_before_any_JWKS_request(string headerJson, bool stranger)
    {
        using var server = WireMockServer.Start();
        var issuer = $"{server.Urls[0]}/realms/it-realm";
        var p = Realm.ExportParameters(false);
        server.Given(Request.Create().WithPath(JwksPath).UsingGet())
            .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json").WithBody(
                $$"""{"keys":[{"kty":"RSA","kid":"k1","use":"sig","alg":"RS256","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}]}"""));
        using var http = new HttpClient();
        var v = new JwtValidator(issuer, new JwtValidatorOptions { Issuer = issuer, Audiences = new[] { "it-client" } }, http);
        var key = stranger ? Stranger : Realm;

        var access = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(issuer, key, headerJson)));
        Assert.Equal("IDX10503: unknown kid", access.Message);
        Assert.IsType<SecurityTokenSignatureKeyNotFoundException>(access.InnerException);
        var id = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => v.ValidateForAudienceAsync(Token(issuer, key, headerJson, "ID"), "it-client"));
        Assert.Equal("IDX10503: unknown kid", id.Message);
        Assert.DoesNotContain(server.LogEntries, e => e.RequestMessage?.Path == JwksPath);
    }

    /// <summary>A kid that is not a JSON string — IdentityModel cannot read that header at all (IDX14102), so it is refused
    /// there, before any JWKS request too.</summary>
    [Fact]
    public async Task Kid_missing_a_kid_that_is_not_a_string_is_refused_before_any_JWKS_request()
    {
        using var server = WireMockServer.Start();
        var issuer = $"{server.Urls[0]}/realms/it-realm";
        using var http = new HttpClient();
        var v = new JwtValidator(issuer, new JwtValidatorOptions { Issuer = issuer, Audiences = new[] { "it-client" } }, http);
        await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => v.ValidateAsync(Token(issuer, Realm, """{"alg":"RS256","kid":7,"typ":"JWT"}""")));
        Assert.DoesNotContain(server.LogEntries, e => e.RequestMessage?.Path == JwksPath);
    }

    /// <summary>Control: the same hand-signed token with the realm key's kid is accepted.</summary>
    [Fact]
    public async Task Kid_missing_control_a_hand_signed_token_with_the_kid_is_accepted()
    {
        using var server = WireMockServer.Start();
        var issuer = $"{server.Urls[0]}/realms/it-realm";
        var p = Realm.ExportParameters(false);
        server.Given(Request.Create().WithPath(JwksPath).UsingGet())
            .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json").WithBody(
                $$"""{"keys":[{"kty":"RSA","kid":"k1","use":"sig","alg":"RS256","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}]}"""));
        using var http = new HttpClient();
        var v = new JwtValidator(issuer, new JwtValidatorOptions { Issuer = issuer, Audiences = new[] { "it-client" } }, http);
        Assert.Equal("u", (await v.ValidateAsync(Token(issuer, Realm, """{"alg":"RS256","kid":"k1","typ":"JWT"}"""))).Subject);
    }
}
