using System;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Threading.Tasks;
using Microsoft.IdentityModel.Tokens;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// The shape of a token the realm key really signed (registry <c>jwt-signed-token-divergences</c>): a header with
/// <c>crit</c> (RFC 7515 §4.1.11) and an <c>exp</c> that is not a finite JSON number. IdentityModel ignored the first and
/// read a string <c>exp</c> as a number.
/// </summary>
public class JwtShapeTests
{
    private const string JwksPath = "/realms/it-realm/protocol/openid-connect/certs";
    private const string PlainHeader = """{"alg":"RS256","kid":"k1","typ":"JWT"}""";
    private static readonly RSA Realm = RSA.Create(2048);

    private static string B64(string s) => Base64UrlEncoder.Encode(Encoding.UTF8.GetBytes(s));

    private static string Token(string issuer, string headerJson, string exp, string typ)
        => Signed(headerJson, $$"""{"iss":"{{issuer}}","sub":"u","aud":"it-client","azp":"it-client","typ":"{{typ}}","exp":{{exp}}}""");

    private static string Signed(string headerJson, string payload)
    {
        var input = B64(headerJson) + "." + B64(payload);
        var sig = Realm.SignData(Encoding.ASCII.GetBytes(input), HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        return input + "." + Base64UrlEncoder.Encode(sig);
    }

    private static WireMockServer Jwks()
    {
        var server = WireMockServer.Start();
        var p = Realm.ExportParameters(false);
        server.Given(Request.Create().WithPath(JwksPath).UsingGet())
            .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json").WithBody(
                $$"""{"keys":[{"kty":"RSA","kid":"k1","use":"sig","alg":"RS256","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}]}"""));
        return server;
    }

    private static string Future(int seconds = 300) => $"{DateTimeOffset.UtcNow.ToUnixTimeSeconds() + seconds}";

    [Theory]
    [InlineData("""["exp"]""")]
    [InlineData("""["x\r\nforged"]""")]
    [InlineData("""["b64"]""")]
    [InlineData("""["b64"],"b64":true""")]
    [InlineData("[]")]
    [InlineData("\"exp\"")]
    [InlineData("null")]
    public async Task Crit_header_is_refused_before_any_JWKS_request(string crit)
    {
        using var server = Jwks();
        using var http = new HttpClient();
        var issuer = $"{server.Urls[0]}/realms/it-realm";
        var v = new JwtValidator(issuer, new JwtValidatorOptions { Issuer = issuer, Audiences = new[] { "it-client" } }, http);
        var header = $$"""{"alg":"RS256","kid":"k1","crit":{{crit}}}""";

        var access = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(issuer, header, Future(), "Bearer")));
        var id = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => v.ValidateForAudienceAsync(Token(issuer, header, Future(), "ID"), "it-client"));

        Assert.Equal("critical header parameters are not supported", access.Message);
        Assert.Equal(access.Message, id.Message);
        Assert.DoesNotContain(server.LogEntries, e => e.RequestMessage?.Path == JwksPath);
    }

    [Theory]
    [InlineData("\"9999999999\"")]
    [InlineData("\"soon\"")]
    [InlineData("1e400")]
    [InlineData("-1e400")]
    [InlineData("true")]
    [InlineData("[9999999999]")]
    [InlineData("\"9999999999\",\"exp\":9999999999")] // a repeated member — one of them is not a number
    public async Task Exp_must_be_a_finite_number(string exp)
    {
        using var server = Jwks();
        using var http = new HttpClient();
        var issuer = $"{server.Urls[0]}/realms/it-realm";
        var v = new JwtValidator(issuer, new JwtValidatorOptions { Issuer = issuer, Audiences = new[] { "it-client" } }, http);

        await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(issuer, PlainHeader, exp, "Bearer")));
        await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => v.ValidateForAudienceAsync(Token(issuer, PlainHeader, exp, "ID"), "it-client"));
    }

    [Fact]
    public async Task Iss_array_and_a_payload_that_is_not_an_object_are_refused()
    {
        using var server = Jwks();
        using var http = new HttpClient();
        var issuer = $"{server.Urls[0]}/realms/it-realm";
        var v = new JwtValidator(issuer, new JwtValidatorOptions { Issuer = issuer, Audiences = new[] { "it-client" } }, http);

        foreach (var payload in new[] { $$"""{"iss":["{{issuer}}"],"aud":"it-client","typ":"Bearer","exp":{{Future()}}}""",
            // Bytes after the object — IdentityModel stops at its end.
            $$"""{"iss":"{{issuer}}","aud":"it-client","typ":"Bearer","exp":{{Future()}}} x""", "7", "\"text\"", "null", "[]" })
            await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Signed(PlainHeader, payload)));
    }

    [Fact]
    public async Task Control_a_numeric_exp_is_accepted()
    {
        using var server = Jwks();
        using var http = new HttpClient();
        var issuer = $"{server.Urls[0]}/realms/it-realm";
        var v = new JwtValidator(issuer, new JwtValidatorOptions { Issuer = issuer, Audiences = new[] { "it-client" } }, http);

        foreach (var exp in new[] { Future(), Future() + ".5" })
        {
            Assert.Equal("u", (await v.ValidateAsync(Token(issuer, PlainHeader, exp, "Bearer"))).Subject);
            Assert.Equal("u", (await v.ValidateForAudienceAsync(Token(issuer, PlainHeader, exp, "ID"), "it-client")).Subject);
        }
    }
}
