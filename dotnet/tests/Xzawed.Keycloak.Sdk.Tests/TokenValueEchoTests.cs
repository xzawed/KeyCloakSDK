#pragma warning disable CS0618 // JwtValidatorOptions.Issuer: obsolete (never read) yet required — every initializer sets it
using System;
using System.Collections.Generic;
using System.Linq;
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
/// A JWT rejection quotes no value the token chose — header <c>kid</c> and <c>alg</c>, claims <c>iss</c>, <c>aud</c>,
/// <c>azp</c>, <c>typ</c> — neither in the message nor anywhere in the <see cref="Exception.InnerException"/> chain nor in
/// <c>ToString()</c>. Each value carries a CR LF canary; each kind keeps its own fixed message (no two collapse), and the
/// inner exception keeps IdentityModel's type, so a consumer matching on it still can.
/// </summary>
public class TokenValueEchoTests
{
    private const string JwksPath = "/realms/it-realm/protocol/openid-connect/certs";
    private static readonly RSA Rsa = RSA.Create(2048);
    private static readonly RSA Other = RSA.Create(2048);

    private static string Payload(string issuer, string extra = ",\"typ\":\"Bearer\"", string aud = "\"it-client\"", string? iss = null,
        string exp = "+300")
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var expires = exp == "" ? "" : $",\"exp\":{now + long.Parse(exp, System.Globalization.CultureInfo.InvariantCulture)}";
        return $$"""{"iss":{{iss ?? System.Text.Json.JsonSerializer.Serialize(issuer)}},"sub":"u","aud":{{aud}}{{expires}},"iat":{{now}}{{extra}}}""";
    }

    private static string Nbf(long offset) => $",\"typ\":\"Bearer\",\"nbf\":{DateTimeOffset.UtcNow.ToUnixTimeSeconds() + offset}";

    private static string Sign(string payload, RSA rsa, string kid = "test-kid")
    {
        var handler = new JsonWebTokenHandler { SetDefaultTimesOnTokenCreation = false };
        return handler.CreateToken(payload, new SigningCredentials(new RsaSecurityKey(rsa) { KeyId = kid }, SecurityAlgorithms.RsaSha256));
    }

    /// <summary>The message, every inner message, and <c>ToString()</c> of the top error.</summary>
    private static string Everything(Exception top)
    {
        var all = new StringBuilder(top.ToString());
        for (Exception? x = top; x is not null; x = x.InnerException)
            all.Append('\n').Append(x.GetType().FullName).Append(": ").Append(x.Message);
        return all.ToString();
    }

    [Fact]
    public async Task A_rejection_quotes_no_value_the_token_chose()
    {
        using var server = WireMockServer.Start();
        var issuer = $"{server.Urls[0]}/realms/it-realm";
        var p = Rsa.ExportParameters(false);
        server.Given(Request.Create().WithPath(JwksPath).UsingGet())
            .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json").WithBody(
                $$"""{"keys":[{"kty":"RSA","kid":"test-kid","use":"sig","alg":"RS256","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}]}"""));
        using var http = new HttpClient();
        var v = new JwtValidator(issuer, new JwtValidatorOptions { Issuer = issuer, Audiences = new[] { "it-client" } }, http);
        await v.ValidateAsync(Sign(Payload(issuer), Rsa)); // warm — the two kid cases then take the refetch and the closed window
        var cfg = new KeycloakConfig { ServerUrl = server.Urls[0], Realm = "it-realm", ClientId = "it-client", ClientSecret = "s" }.Normalized();
        var auth = new AuthClient(cfg, OidcEndpoints.For(cfg.ServerUrl, cfg.Realm), v, http);

        var alg = Base64UrlEncoder.Encode("{\"alg\":\"XXALGCANARY\\r\\nINJ\",\"kid\":\"test-kid\",\"typ\":\"JWT\"}") + "."
            + Base64UrlEncoder.Encode(Payload(issuer)) + ".AAAA";
        var cases = new List<(string Name, Func<Task> Call, string Message, Type? Inner)>
        {
            ("unknown kid after refetch", () => v.ValidateAsync(Sign(Payload(issuer), Other, "KIDCANARY\r\nX")),
                "IDX10503: unknown kid", typeof(SecurityTokenSignatureKeyNotFoundException)),
            ("unknown kid rate-limited", () => v.ValidateAsync(Sign(Payload(issuer), Other, "KIDCANARY2\r\nX")),
                "IDX10503: unknown kid (refetch rate-limited)", typeof(SecurityTokenSignatureKeyNotFoundException)),
            ("alg refused", () => v.ValidateAsync(alg),
                "IDX10511: algorithm not allowed", typeof(SecurityTokenInvalidSignatureException)),
            ("iss mismatch", () => v.ValidateAsync(Sign(Payload(issuer, iss: "\"ISSCANARY\\r\\nX\""), Rsa)),
                "IDX10205: issuer mismatch", typeof(SecurityTokenInvalidIssuerException)),
            ("aud mismatch", () => v.ValidateAsync(Sign(Payload(issuer, aud: "\"AUDCANARY\\r\\nX\""), Rsa)),
                "IDX10214: audience mismatch", typeof(SecurityTokenInvalidAudienceException)),
            // Beyond the brief's list: the other kinds IdentityModel words with a value of the token's (a known kid, the
            // exp and nbf dates) — each keeps its own fixed message too.
            ("signature by another key", () => v.ValidateAsync(Sign(Payload(issuer), Other)),
                "IDX10511: signature invalid", typeof(SecurityTokenInvalidSignatureException)),
            ("exp passed", () => v.ValidateAsync(Sign(Payload(issuer, exp: "-120"), Rsa)),
                "IDX10223: token expired", typeof(SecurityTokenExpiredException)),
            ("exp missing", () => v.ValidateAsync(Sign(Payload(issuer, exp: ""), Rsa)),
                "IDX10225: exp missing", typeof(SecurityTokenNoExpirationException)),
            ("nbf ahead", () => v.ValidateAsync(Sign(Payload(issuer, Nbf(120)), Rsa)),
                "IDX10222: token not yet valid", typeof(SecurityTokenNotYetValidException)),
            ("nbf after exp", () => v.ValidateAsync(Sign(Payload(issuer, Nbf(600)), Rsa)),
                "IDX10224: invalid lifetime", typeof(SecurityTokenInvalidLifetimeException)),
            ("payload typ", () => v.ValidateAsync(Sign(Payload(issuer, ",\"typ\":\"TYPCANARY\\r\\nX\""), Rsa)),
                "not an access token (typ is not Bearer or DPoP)", null),
            ("id_token azp", () => auth.ValidateIdTokenAsync(Sign(Payload(issuer, ",\"typ\":\"ID\",\"azp\":\"AZPCANARY\\r\\nX\""), Rsa)),
                "azp does not match the client id", null),
        };

        // Every case runs before anything is judged, so one run shows every case that leaks.
        var wrong = new List<string>();
        var tops = new List<string>();
        foreach (var (name, call, message, inner) in cases)
        {
            var e = await Assert.ThrowsAsync<KeycloakTokenValidationException>(call);
            tops.Add(e.Message);
            if (Everything(e).Contains("CANARY", StringComparison.Ordinal))
                wrong.Add($"{name} quotes the token: {Everything(e)}");
            if (e.Message.Contains('\r') || e.Message.Contains('\n'))
                wrong.Add($"{name} has CR/LF in its message");
            if (e.Message != message)
                wrong.Add($"{name}: \"{e.Message}\" is not \"{message}\"");
            if (e.InnerException?.GetType() != inner)
                wrong.Add($"{name}: inner {e.InnerException?.GetType().Name ?? "none"} is not {inner?.Name ?? "none"}");
        }
        if (tops.Distinct().Count() != cases.Count)
            wrong.Add($"kinds collapse: {string.Join(" | ", tops)}");
        Assert.True(wrong.Count == 0, string.Join("\n\n", wrong));
    }
}
