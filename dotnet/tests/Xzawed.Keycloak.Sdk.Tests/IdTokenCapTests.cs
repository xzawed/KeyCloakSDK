using System.Globalization;
using System.Text;
using Xzawed.Keycloak;
using WireMock;
using WireMock.Server;
using WireMock.Types;
using WireMock.Util;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// A usable 200 token response whose <c>id_token</c> string is longer than <see cref="JwtValidator.MaxJwtBytes"/>
/// is an auth failure before that string is decoded. The check follows the unusable-body family, a usable
/// <c>error</c>, and the Content-Type gate. Introspection is not this rule.
/// </summary>
[Trait("Category", "Unit")]
public sealed class IdTokenCapTests
{
    private const string Access = "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln";
    private const string Ending = "token response id_token exceeds 256000 bytes";

    private sealed record Cell(string Name, int Status, string IdToken, bool Ok, string? WantOAuth, bool Nonce);

    private delegate Task<string> Lane(KeycloakClient kc);

    private static readonly (string Name, bool Admin, bool Exchange, Lane Run)[] Lanes =
    {
        ("ClientCredentials", false, false, async kc => (await kc.Auth.ClientCredentialsTokenAsync()).AccessToken),
        ("Refresh", false, false, async kc => (await kc.Auth.RefreshAsync("rt")).AccessToken),
        ("ExchangeCode", false, true, async kc => (await kc.Auth.ExchangeCodeAsync("code", "https://app/cb", "verifier")).AccessToken),
        ("provider", false, false, async kc => await new ClientCredentialsTokenProvider(kc.Auth).GetAccessTokenAsync()),
        ("admin", true, false, async kc =>
        {
            await (await kc.AdminAsync()).Users.SearchAsync("", 0, 1);
            return "";
        }),
    };

    private static readonly (string Name, Lane Run) ExchangeWithNonce =
        ("ExchangeCode", async kc => (await kc.Auth.ExchangeCodeAsync("code", "https://app/cb", "verifier", nonce: "n")).AccessToken);

    /// <summary>ASCII, so the string length is the UTF-8 byte length the cap counts.</summary>
    private static string Sized(int bytes, bool jwtShaped)
    {
        string text;
        if (jwtShaped)
        {
            const string head = "eyJhbGciOiJub25lIn0";
            const string sig = "c2ln";
            text = head + "." + new string('a', bytes - head.Length - sig.Length - 2) + "." + sig;
        }
        else
        {
            text = "@@@." + new string('a', bytes - 4);
        }
        if (Encoding.UTF8.GetByteCount(text) != bytes)
            throw new InvalidOperationException("fixture length");
        return text;
    }

    private static byte[] Body(Cell cell)
    {
        if (cell.WantOAuth is not null)
            return Encoding.UTF8.GetBytes("{\"error\":\"" + cell.WantOAuth + "\",\"id_token\":\"" + cell.IdToken + "\"}");
        return Encoding.UTF8.GetBytes("{\"access_token\":\"" + Access + "\",\"token_type\":\"Bearer\",\"expires_in\":300,\"id_token\":\"" + cell.IdToken + "\"}");
    }

    private static IEnumerable<Cell> IdTokenCapCells()
    {
        var over = JwtValidator.MaxJwtBytes + 1;
        var at = JwtValidator.MaxJwtBytes;
        yield return new Cell("id_token_cap_x1_jwt", 200, Sized(over, jwtShaped: true), false, null, false);
        yield return new Cell("id_token_cap_x2_not_b64", 200, Sized(over, jwtShaped: false), false, null, false);
        yield return new Cell("id_token_cap_x4_exact", 200, Sized(at, jwtShaped: true), true, null, false);
        yield return new Cell("id_token_cap_x5_error", 400, Sized(over, jwtShaped: true), false, "invalid_grant", false);
    }

    [Fact]
    public async Task IdTokenCap()
    {
        var wrong = new List<string>();
        foreach (var cell in IdTokenCapCells())
        {
            var w = await RunAsync(cell, withNonce: false);
            if (w is not null)
                wrong.Add(w);
        }
        Assert.True(wrong.Count == 0, string.Join("\n", wrong));
    }

    [Fact]
    public async Task IdTokenCapWithNonce()
    {
        var w = await RunAsync(new Cell("id_token_cap_x3_nonce", 200, Sized(JwtValidator.MaxJwtBytes + 1, jwtShaped: true), false, null, true), withNonce: true);
        Assert.True(w is null, w);
    }

    private static async Task<string?> RunAsync(Cell cell, bool withNonce)
    {
        var wrong = new List<string>();
        var admin = 0;
        using var idp = WireMockServer.Start();
        idp.Given(WireMock.RequestBuilders.Request.Create().UsingAnyMethod()).RespondWith(
            WireMock.ResponseBuilders.Response.Create().WithCallback(req =>
            {
                if (req.Path.Contains("/admin/", StringComparison.Ordinal))
                {
                    Interlocked.Increment(ref admin);
                    return Raw(200, Encoding.UTF8.GetBytes("[]"));
                }
                return Raw(cell.Status, Body(cell));
            }));

        var lanes = withNonce
            ? new[] { ExchangeWithNonce }.Select(l => (l.Name, Admin: false, l.Run))
            : Lanes.Select(l => (l.Name, l.Admin, l.Run));
        foreach (var lane in lanes)
        {
            Interlocked.Exchange(ref admin, 0);
            string used = "";
            Exception? error = null;
            try
            {
                using var kc = KeycloakClient.Create(new KeycloakConfig
                {
                    ServerUrl = idp.Urls[0],
                    Realm = "r",
                    ClientId = "c",
                    ClientSecret = "s",
                });
                used = await lane.Run(kc);
            }
            catch (Exception e) { error = e; }
            var w = Check(cell, lane.Name, lane.Admin, used, error, Volatile.Read(ref admin));
            if (w is not null)
                wrong.Add($"{cell.Name}/{lane.Name}: {w}");
        }
        return wrong.Count == 0 ? null : $"{wrong.Count.ToString(CultureInfo.InvariantCulture)} failed:\n{string.Join("\n", wrong)}";
    }

    private static string? Check(Cell cell, string lane, bool admin, string used, Exception? error, int adminHits)
    {
        if (cell.Ok)
        {
            if (error is not null)
            {
                if (error.Message.EndsWith(Ending, StringComparison.Ordinal))
                    return "exact-cap body refused by the id_token cap: " + error.Message;
                return $"want success, got {error.GetType().Name}: {error.Message}";
            }
            if (admin && adminHits != 1)
                return $"admin requests = {adminHits.ToString(CultureInfo.InvariantCulture)}, want 1";
            if (!admin && used != Access)
                return "access token differs";
            return null;
        }
        if (admin && adminHits != 0)
            return $"admin requests = {adminHits.ToString(CultureInfo.InvariantCulture)}, want 0";
        if (error is KeycloakTokenValidationException)
            return "want KeycloakAuthException, got the token-validation class: " + error.Message;
        if (error is not KeycloakAuthException auth)
            return error is null ? "want KeycloakAuthException, got success" : $"want KeycloakAuthException, got {error.GetType().Name}: {error.Message}";
        if (auth.InnerException is KeycloakTokenValidationException)
            return "auth error is caused by the token-validation class: " + auth.InnerException.Message;
        if (cell.WantOAuth is not null)
        {
            if (auth.OAuthError != cell.WantOAuth)
                return $"OAuthError = {auth.OAuthError ?? "empty"}, want {cell.WantOAuth}";
            if (auth.Message.EndsWith(Ending, StringComparison.Ordinal))
                return "usable error lost to the id_token cap: " + auth.Message;
            return null;
        }
        if (!string.IsNullOrEmpty(auth.OAuthError))
            return $"OAuthError = {auth.OAuthError}, want empty";
        if (!auth.Message.EndsWith(Ending, StringComparison.Ordinal))
            return $"message \"{auth.Message}\" does not end with \"{Ending}\"";
        return null;
    }

    private static ResponseMessage Raw(int status, byte[] body) => new()
    {
        StatusCode = status,
        Headers = new Dictionary<string, WireMockList<string>> { ["Content-Type"] = new("application/json") },
        BodyData = new BodyData { DetectedBodyType = BodyType.Bytes, BodyAsBytes = body },
    };
}
