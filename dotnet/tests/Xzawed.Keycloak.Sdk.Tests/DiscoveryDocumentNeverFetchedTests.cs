using System;
using System.Linq;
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
/// No SDK lane reads the OIDC discovery document: the JWKS the validator loads is the one at the endpoint assembled from
/// the configured issuer (<see cref="OidcEndpoints.Jwks"/>), as every other endpoint already was. A discovery document
/// naming other endpoints — here <c>/ALT/certs</c>, serving a key of its own — changes nothing, and a discovery outage
/// (500) fails no validation. Driven through <c>KeycloakClient.Create</c>, so access validation, the public id_token check
/// and the code exchange with a nonce all run on the production key store.
/// </summary>
public sealed class DiscoveryDocumentNeverFetchedTests : IDisposable
{
    private const string WellKnownPath = "/realms/r/.well-known/openid-configuration";
    private const string CertsPath = "/realms/r/protocol/openid-connect/certs";
    private const string AltCertsPath = "/realms/r/ALT/certs";
    private const string Nonce = "the-nonce";

    private readonly WireMockServer _idp = WireMockServer.Start();

    public void Dispose() => _idp.Stop();

    private int Hits(string path) => _idp.LogEntries.Count(e => e.RequestMessage?.Path == path);

    private static string JwksOf(RsaSecurityKey key)
    {
        var p = key.Rsa!.ExportParameters(false);
        return $$"""{"keys":[{"kty":"RSA","kid":"{{key.KeyId}}","use":"sig","alg":"RS256","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}]}""";
    }

    private void Json(string path, int status, string body)
        => _idp.Given(Request.Create().WithPath(path).UsingGet())
            .RespondWith(Response.Create().WithStatusCode(status).WithHeader("Content-Type", "application/json").WithBody(body));

    private static string Sign(string issuer, string typ, RsaSecurityKey key)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var payload = $$"""{"iss":"{{issuer}}","sub":"user-1","aud":"c","azp":"c","typ":"{{typ}}","nonce":"{{Nonce}}","exp":{{now + 300}},"iat":{{now}}}""";
        return new JsonWebTokenHandler { SetDefaultTimesOnTokenCreation = false }
            .CreateToken(payload, new SigningCredentials(key, SecurityAlgorithms.RsaSha256));
    }

    /// <param name="wellKnownStatus">200: a discovery document that keeps the conventional issuer but names /ALT/ endpoints
    /// serving another key. 500: discovery is down.</param>
    [Theory]
    [InlineData(200)]
    [InlineData(500)]
    public async Task Discovery_document_never_fetched_validation_uses_the_assembled_certs(int wellKnownStatus)
    {
        var cfg = new KeycloakConfig { ServerUrl = _idp.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" };
        var ep = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        var assembled = new RsaSecurityKey(RSA.Create(2048)) { KeyId = "assembled-kid" };
        var alt = new RsaSecurityKey(RSA.Create(2048)) { KeyId = "alt-kid" };
        Json(CertsPath, 200, JwksOf(assembled));
        Json(AltCertsPath, 200, JwksOf(alt));
        var b = $"{ep.Issuer}/ALT";
        Json(WellKnownPath, wellKnownStatus, wellKnownStatus == 200
            ? $$"""{"issuer":"{{ep.Issuer}}","authorization_endpoint":"{{b}}/auth","token_endpoint":"{{b}}/token","introspection_endpoint":"{{b}}/introspect","end_session_endpoint":"{{b}}/logout","jwks_uri":"{{b}}/certs"}"""
            : """{"error":"server_error"}""");
        _idp.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
            .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                .WithBodyAsJson(new { access_token = "AT", token_type = "Bearer", expires_in = 300, id_token = Sign(ep.Issuer, "ID", assembled) }));

        using var kc = KeycloakClient.Create(cfg);

        var vt = await kc.Auth.ValidateAsync(Sign(ep.Issuer, "Bearer", assembled));
        Assert.Equal("user-1", vt.Subject);
        Assert.Equal("user-1", (await kc.Auth.ValidateIdTokenAsync(Sign(ep.Issuer, "ID", assembled))).Subject);
        Assert.Equal("AT", (await kc.Auth.ExchangeCodeAsync("code", "https://app/cb", "verifier", nonce: Nonce)).AccessToken);

        // The key the discovery document's jwks_uri serves is not a key of this realm.
        await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => kc.Auth.ValidateAsync(Sign(ep.Issuer, "Bearer", alt)));
        await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => kc.Auth.ValidateIdTokenAsync(Sign(ep.Issuer, "ID", alt)));

        Assert.Equal(0, Hits(WellKnownPath));
        Assert.Equal(0, Hits(AltCertsPath));
        Assert.True(Hits(CertsPath) > 0, "control: the assembled certs must have been read — else nothing above was fetched");
    }
}
