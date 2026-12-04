using System.Globalization;
using System.Text;
using Xzawed.Keycloak;
using WireMock;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using WireMock.Types;
using WireMock.Util;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// A JSON object that names a member more than once, at any depth, cannot be used. Names compare after JSON
/// unescaping. The same name in a different object is fine. At 200 the Content-Type gate comes before the body.
/// </summary>
[Trait("Category", "Unit")]
public sealed class RepeatedMemberNameTests
{
    private const string Plant = "zq9name";
    private const string Value = "zq9value";
    private const string Other = "zq9other";
    private const string Access = "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln";
    private const string TokenSuffix = "token response names a member more than once";
    private const string IntroSuffix = "introspection response names a member more than once";
    private const string TokenTypeSuffix = "token response Content-Type is not application/json";
    private const string IntroTypeSuffix = "introspection response Content-Type is not application/json";
    private const string NotJsonSuffix = "response body could not be parsed as JSON (HTTP 200)";

    private sealed record Cell(
        string Name, int Status, string ContentType, byte[] Token, byte[] Intro, bool Ok,
        string TokenSuffix, string IntroSuffix, string[] Hide, bool NotUtf8Word,
        string? WantOAuthError = null);

    private static byte[] Utf8(string s) => Encoding.UTF8.GetBytes(s);

    /// <summary>One leading UTF-8 BOM (EF BB BF) in front of <paramref name="body"/> — the bytes
    /// <c>ReadAsStringAsync</c> drops before the lane parses.</summary>
    private static byte[] Bom(byte[] body) => new byte[] { 0xEF, 0xBB, 0xBF }.Concat(body).ToArray();

    /// <summary>Bytes 0xC3 0x28 inside a string value: not UTF-8, and not a character the message may quote.</summary>
    private static byte[] Splice(string head, string tail) =>
        Encoding.UTF8.GetBytes(head).Concat(new byte[] { 0xC3, 0x28 }).Concat(Encoding.UTF8.GetBytes(tail)).ToArray();

    private static byte[] Tok(string extra) => Utf8("{\"access_token\":\"" + Access + "\",\"token_type\":\"Bearer\",\"expires_in\":300" + extra + "}");

    private static byte[] Intro(string extra) => Utf8("{\"active\":true" + extra + "}");

    private static readonly byte[] BadUtf8 = Encoding.ASCII.GetBytes("{\"error\":\"invalid_grant\",\"error_description\":\"")
        .Concat(new byte[] { 0xC3, 0x28 }).Concat(Encoding.ASCII.GetBytes("\"}")).ToArray();

    private static Cell Both(string name, int status, byte[] body, string tokenSuffix, string introSuffix, params string[] hide) =>
        new(name, status, "application/json", body, body, false, tokenSuffix, introSuffix, hide, false);

    private static IEnumerable<Cell> RefusalCells()
    {
        var plant = new[] { Plant, Value, Other };
        var top = ",\"zq9name\":\"zq9value\",\"zq9name\":\"zq9other\"";
        var repeatedErr = Utf8("{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\",\"zq9name\":\"zq9value\",\"zq9name\":\"zq9other\"}");
        var repeatedOther = Utf8("{\"error\":\"invalid_grant\",\"zq9name\":\"zq9value\",\"zq9name\":\"zq9other\"}");
        var surrogate = Utf8("{\"error\":\"invalid_grant\",\"error_description\":\"\\ud800\"}");
        yield return new Cell("top", 200, "application/json", Tok(top), Intro(top), false, TokenSuffix, IntroSuffix, plant, false);
        yield return new Cell("nested", 200, "application/json",
            Tok(",\"p\":{\"zq9name\":\"zq9value\",\"zq9name\":\"zq9other\"}"),
            Intro(",\"p\":{\"zq9name\":\"zq9value\",\"zq9name\":\"zq9other\"}"),
            false, TokenSuffix, IntroSuffix, plant, false);
        yield return new Cell("array", 200, "application/json",
            Tok(",\"q\":[{\"zq9name\":\"zq9value\",\"zq9name\":\"zq9other\"}]"),
            Intro(",\"q\":[{\"zq9name\":\"zq9value\",\"zq9name\":\"zq9other\"}]"),
            false, TokenSuffix, IntroSuffix, plant, false);
        yield return new Cell("escaped", 200, "application/json",
            Tok(",\"zq9name\":\"zq9value\",\"\\u007aq9name\":\"zq9other\""),
            Intro(",\"zq9name\":\"zq9value\",\"\\u007aq9name\":\"zq9other\""),
            false, TokenSuffix, IntroSuffix, plant, false);
        yield return new Cell("escaped-error", 200, "application/json",
            Tok(",\"error\":\"invalid_grant\",\"\\u0065rror\":\"server_error\""),
            Intro(",\"error\":\"invalid_grant\",\"\\u0065rror\":\"server_error\""),
            false, TokenSuffix, IntroSuffix, new[] { "invalid_grant", "server_error" }, false);
        yield return new Cell("empty-last-error", 200, "application/json",
            Tok(",\"error\":\"invalid_grant\",\"error\":\"\""),
            Intro(",\"error\":\"invalid_grant\",\"error\":\"\""),
            false, TokenSuffix, IntroSuffix, new[] { "invalid_grant" }, false);
        yield return Both("400-repeated-error", 400, repeatedErr, "", "", Plant, Value, Other, "invalid_grant", "temporarily_unavailable");
        yield return Both("400-repeated-other", 400, repeatedOther, "", "", Plant, Value, Other, "invalid_grant");
        yield return Both("400-not-utf8", 400, BadUtf8, "", "", "invalid_grant");
        yield return Both("400-surrogate", 400, surrogate, "", "", "invalid_grant");
        yield return Both("201-repeated-error", 201, repeatedErr, "", "", Plant, Value, Other, "invalid_grant", "temporarily_unavailable");
        yield return new Cell("200-text-plain-not-utf8", 200, "text/plain", BadUtf8, BadUtf8, false,
            TokenTypeSuffix, IntroTypeSuffix, new[] { "invalid_grant" }, true);
        yield return new Cell("200-text-plain-not-json", 200, "text/plain", Utf8("not json"), Utf8("not json"), false,
            TokenTypeSuffix, IntroTypeSuffix, Array.Empty<string>(), false);
        // At 200 application/json the family order is not UTF-8, then a leading BOM, then an unpaired surrogate, then a repeated name.
        const string notUtf8Tail = "\",\"zq9name\":1,\"zq9name\":2}";
        yield return new Cell("order-not-utf8", 200, "application/json",
            Splice("{\"access_token\":\"" + Access + "\",\"token_type\":\"Bearer\",\"expires_in\":300,\"x\":\"", notUtf8Tail),
            Splice("{\"active\":true,\"x\":\"", notUtf8Tail),
            false, "response is not valid UTF-8", "response is not valid UTF-8", plant, false);
        yield return new Cell("order-surrogate", 200, "application/json",
            Tok(",\"x\":\"\\ud800\",\"zq9name\":1,\"zq9name\":2"),
            Intro(",\"x\":\"\\ud800\",\"zq9name\":1,\"zq9name\":2"),
            false, "response body is not a decodable JSON object", "response body is not a decodable JSON object", plant, false);
        yield return new Cell("deep-array", 200, "application/json",
            Tok(",\"q\":[[{\"r\":{\"zq9name\":[1],\"zq9name\":[2]}}]]"),
            Intro(",\"q\":[[{\"r\":{\"zq9name\":[1],\"zq9name\":[2]}}]]"),
            false, TokenSuffix, IntroSuffix, plant, false);
        // A leading BOM is unusable before a repeated name. At 200 application/json the sentence is the not-JSON one.
        // A non-200 carries no OAuth code. At 401 the empty code is the status's reason phrase.
        var bomTop = Bom(Tok(top));
        var bomIntro = Bom(Intro(top));
        yield return new Cell("bom-200", 200, "application/json", bomTop, bomIntro, false, NotJsonSuffix, NotJsonSuffix, plant, false);
        var bomErr = Bom(Utf8("{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"));
        yield return Both("bom-400", 400, bomErr, "", "", "invalid_grant", "temporarily_unavailable");
        yield return Both("bom-201", 201, bomErr, "", "", "invalid_grant", "temporarily_unavailable");
        yield return new Cell("bom-401", 401, "application/json", bomErr, bomErr, false,
            "Unauthorized", "Unauthorized", new[] { "invalid_grant", "temporarily_unavailable" }, false, "Unauthorized");
        // D2. A 200 that is not application/json, and whose body names error and also holds an unpaired surrogate
        // (a value, or a name), is not a usable error. The Content-Type gate decides; the surrogate sentence does not.
        var surValue = Utf8("{\"error\":\"invalid_grant\",\"x\":\"\\ud800\"}");
        var surName = Utf8("{\"\\ud800\":1,\"error\":\"invalid_grant\"}");
        yield return new Cell("sur-value-plain", 200, "text/plain", surValue, surValue, false,
            TokenTypeSuffix, IntroTypeSuffix, new[] { "invalid_grant" }, false);
        yield return new Cell("sur-name-plain", 200, "text/plain", surName, surName, false,
            TokenTypeSuffix, IntroTypeSuffix, new[] { "invalid_grant" }, false);
    }

    private static IEnumerable<Cell> ControlCells()
    {
        yield return new Cell("different-objects", 200, "application/json",
            Tok(",\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]"),
            Intro(",\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]"),
            true, "", "", Array.Empty<string>(), false);
        yield return new Cell("nested-same-name", 200, "application/json",
            Tok(",\"a\":{\"a\":1}"), Intro(",\"a\":{\"a\":1}"),
            true, "", "", Array.Empty<string>(), false);
    }

    private delegate Task<string> Lane(KeycloakClient kc);

    private static readonly (string Name, bool Intro, bool Admin, Lane Run)[] Lanes =
    {
        ("ClientCredentials", false, false, async kc => (await kc.Auth.ClientCredentialsTokenAsync()).AccessToken),
        ("Refresh", false, false, async kc => (await kc.Auth.RefreshAsync("rt")).AccessToken),
        ("ExchangeCode", false, false, async kc => (await kc.Auth.ExchangeCodeAsync("code", "https://app/cb", "verifier")).AccessToken),
        ("provider", false, false, async kc => await new ClientCredentialsTokenProvider(kc.Auth).GetAccessTokenAsync()),
        ("admin", false, true, async kc =>
        {
            await (await kc.AdminAsync()).Users.SearchAsync("", 0, 1);
            return "";
        }),
        ("Introspect", true, false, async kc => (await kc.Auth.IntrospectAsync("tok")).Active ? "active" : "inactive"),
    };

    /// <summary>A leading BOM (bytes EF BB BF at byte 0) makes the body unusable. At 200 application/json the
    /// sentence is the one a JSON-labelled body that is not JSON already uses. A repeated name or an error behind
    /// the BOM does not replace it. Any other status carries no OAuth code. A 200 that is not application/json
    /// ends with the Content-Type sentence. Invalid UTF-8 still wins over the BOM.</summary>
    private static IEnumerable<Cell> LeadingBomCells()
    {
        var bom = new byte[] { 0xEF, 0xBB, 0xBF };
        byte[] WithBom(byte[] body) => bom.Concat(body).ToArray();
        var repeated = ",\"zq9name\":\"zq9value\",\"zq9name\":\"zq9other\"";
        var plant = new[] { Plant, Value, Other };
        yield return new Cell("leading_bom_l1_usable", 200, "application/json",
            WithBom(Tok("")), WithBom(Intro("")), false, NotJsonSuffix, NotJsonSuffix, new[] { Access }, false);
        yield return new Cell("leading_bom_l2_repeated", 200, "application/json",
            WithBom(Tok(repeated)), WithBom(Intro(repeated)), false, NotJsonSuffix, NotJsonSuffix, plant, false);
        yield return Both("leading_bom_l3_400_error", 400, WithBom(Utf8("{\"error\":\"invalid_grant\"}")), "", "", "invalid_grant");
        var plainErr = WithBom(Utf8("{\"error\":\"invalid_grant\"}"));
        yield return new Cell("leading_bom_l4_text_plain", 200, "text/plain", plainErr, plainErr, false,
            TokenTypeSuffix, IntroTypeSuffix, new[] { "invalid_grant" }, true);
        yield return new Cell("leading_bom_l5_invalid_utf8", 200, "application/json",
            WithBom(Splice("{\"access_token\":\"" + Access + "\",\"token_type\":\"Bearer\",\"expires_in\":300,\"x\":\"", "\"}")),
            WithBom(Splice("{\"active\":true,\"x\":\"", "\"}")),
            false, "response is not valid UTF-8", "response is not valid UTF-8", plant, false);
        // A leading BOM wins over whatever is behind it: an unpaired surrogate, a value Duende cannot convert, a string root.
        yield return Both("leading_bom_surrogate", 200, WithBom(Utf8("{\"x\":\"\\ud800\"}")), NotJsonSuffix, NotJsonSuffix);
        yield return Both("leading_bom_exp_word", 200, WithBom(Utf8("{\"active\":true,\"exp\":\"word\"}")), NotJsonSuffix, NotJsonSuffix);
        yield return Both("leading_bom_string_root", 200, WithBom(Utf8("\"x\"")), NotJsonSuffix, NotJsonSuffix);
    }

    /// <summary>The media type is the raw Content-Type up to the first semicolon, SP and HTAB trimmed, ASCII case
    /// ignored. Parameters do not decide.</summary>
    private static IEnumerable<Cell> ContentTypeRawCells()
    {
        Cell Ok(string name, string contentType) =>
            new(name, 200, contentType, Tok(""), Intro(""), true, "", "", Array.Empty<string>(), false);
        yield return Ok("content_type_empty_parameter", "application/json;");
        yield return Ok("content_type_malformed_parameter", "application/json; x");
        yield return Ok("content_type_case_charset", "Application/JSON ;charset=utf-8");
        yield return Ok("content_type_sp_htab", " \tapplication/json \t");
        yield return new Cell("content_type_jsonx", 200, "application/jsonx", Tok(""), Intro(""), false,
            TokenTypeSuffix, IntroTypeSuffix, Array.Empty<string>(), false);
        yield return new Cell("content_type_plain_parameter", 200, "text/plain;charset=application/json", Tok(""), Intro(""), false,
            TokenTypeSuffix, IntroTypeSuffix, Array.Empty<string>(), false);
        // Spaces around '/' are part of the type. SP and HTAB are trimmed only at the ends. A body that is not
        // UTF-8 still ends with the Content-Type sentence.
        yield return new Cell("content_type_space_slash", 200, "application / json", Tok(""), Intro(""), false,
            TokenTypeSuffix, IntroTypeSuffix, Array.Empty<string>(), false);
        yield return new Cell("content_type_space_before_json", 200, "application/ json", Tok(""), Intro(""), false,
            TokenTypeSuffix, IntroTypeSuffix, Array.Empty<string>(), false);
        yield return new Cell("content_type_space_slash_not_utf8", 200, "application / json", BadUtf8, BadUtf8, false,
            TokenTypeSuffix, IntroTypeSuffix, new[] { "invalid_grant" }, true);
        yield return new Cell("content_type_space_before_json_not_utf8", 200, "application/ json", BadUtf8, BadUtf8, false,
            TokenTypeSuffix, IntroTypeSuffix, new[] { "invalid_grant" }, true);
    }

    [Fact]
    public async Task RepeatedMemberNameRefused() => await RunAsync(RefusalCells());

    [Fact]
    public async Task RepeatedMemberNameControlsStillSucceed() => await RunAsync(ControlCells());

    [Fact]
    public async Task LeadingBomRefused() => await RunAsync(LeadingBomCells());

    [Fact]
    public async Task ContentTypeRawHeader() => await RunAsync(ContentTypeRawCells());

    private static async Task RunAsync(IEnumerable<Cell> cells)
    {
        var wrong = new List<string>();
        Cell? current = null;
        var admin = 0;
        using var idp = WireMockServer.Start();
        idp.Given(Request.Create().UsingAnyMethod()).RespondWith(Response.Create().WithCallback(req =>
        {
            if (req.Path.Contains("/admin/", StringComparison.Ordinal))
            {
                Interlocked.Increment(ref admin);
                return Raw(200, "application/json", Utf8("[]"));
            }
            var cell = current;
            if (cell is null)
                return Raw(404, "application/json", Utf8("{}"));
            var intro = req.Path.EndsWith("/token/introspect", StringComparison.Ordinal);
            return Raw(cell.Status, cell.ContentType, intro ? cell.Intro : cell.Token);
        }));

        foreach (var cell in cells)
        {
            foreach (var lane in Lanes)
            {
                current = cell;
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
                var w = Check(cell, lane.Name, lane.Intro, lane.Admin, used, error, Volatile.Read(ref admin));
                if (w is not null)
                    wrong.Add($"{cell.Name}/{lane.Name}: {w}");
            }
        }
        Assert.True(wrong.Count == 0, $"{wrong.Count.ToString(CultureInfo.InvariantCulture)} failed:\n{string.Join("\n", wrong)}");
    }

    private static ResponseMessage Raw(int status, string contentType, byte[] body) => new()
    {
        StatusCode = status,
        Headers = new Dictionary<string, WireMockList<string>> { ["Content-Type"] = new(contentType) },
        BodyData = new BodyData { DetectedBodyType = BodyType.Bytes, BodyAsBytes = body },
    };

    private static string? Check(Cell cell, string lane, bool intro, bool admin, string used, Exception? error, int adminHits)
    {
        if (cell.Ok)
        {
            if (error is not null)
                return $"want success, got {error.GetType().Name}: {error.Message}";
            if (admin && adminHits != 1)
                return $"admin requests = {adminHits.ToString(CultureInfo.InvariantCulture)}, want 1";
            if (intro && used != "active")
                return $"want active, got {used}";
            if (!admin && !intro && used != Access)
                return "access token differs";
            return null;
        }
        if (admin && adminHits != 0)
            return $"admin requests = {adminHits.ToString(CultureInfo.InvariantCulture)}, want 0";
        if (error is KeycloakTransportException)
            return $"want KeycloakAuthException, got transport: {error.Message}";
        if (error is not KeycloakAuthException auth)
            return error is null ? "want KeycloakAuthException, got success" : $"want KeycloakAuthException, got {error.GetType().Name}: {error.Message}";
        if (auth.OAuthError != cell.WantOAuthError)
            return $"OAuthError = {auth.OAuthError ?? "empty"}, want {cell.WantOAuthError ?? "empty"}";
        var suffix = intro ? cell.IntroSuffix : cell.TokenSuffix;
        if (suffix.Length > 0 && !auth.Message.EndsWith(suffix, StringComparison.Ordinal))
            return $"message \"{auth.Message}\" does not end with \"{suffix}\"";
        var text = Rendering(auth);
        if (cell.NotUtf8Word && text.Contains("not valid UTF-8", StringComparison.Ordinal))
            return "message uses the not-UTF-8 sentence: " + auth.Message;
        foreach (var hidden in cell.Hide)
        {
            if (hidden.Length > 0 && text.Contains(hidden, StringComparison.Ordinal))
                return "rendering contains " + hidden;
        }
        return null;
    }

    private static string Rendering(Exception error)
    {
        var b = new StringBuilder();
        for (var e = error; e is not null; e = e.InnerException)
        {
            b.Append(e.Message).Append('\n').Append(e.ToString()).Append('\n');
            foreach (var p in e.GetType().GetProperties())
            {
                if (p.DeclaringType?.Namespace?.StartsWith("System", StringComparison.Ordinal) == true)
                    continue;
                b.Append(p.Name).Append('=').Append(p.GetValue(e)).Append('\n');
            }
        }
        return b.ToString();
    }

    /// <summary>The scanner compares names after unescaping. A second value, and a body that is not JSON, are not this refusal.</summary>
    [Fact]
    public void RepeatedMemberNameScanner()
    {
        Assert.True(TokenResponseVerdict.RepeatedMemberName("{\"zq9name\":1,\"zq9name\":2}"u8));
        Assert.True(TokenResponseVerdict.RepeatedMemberName("{\"p\":{\"zq9name\":1,\"zq9name\":2}}"u8));
        Assert.True(TokenResponseVerdict.RepeatedMemberName("{\"q\":[{\"zq9name\":1,\"zq9name\":2}]}"u8));
        Assert.True(TokenResponseVerdict.RepeatedMemberName("{\"\\u007aq9name\":1,\"zq9name\":2}"u8));
        Assert.False(TokenResponseVerdict.RepeatedMemberName("{\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]}"u8));
        Assert.False(TokenResponseVerdict.RepeatedMemberName("{\"a\":{\"a\":1}}"u8));
        Assert.False(TokenResponseVerdict.RepeatedMemberName("not json"u8));
        Assert.False(TokenResponseVerdict.RepeatedMemberName("{}{}"u8));
        Assert.True(TokenResponseVerdict.RepeatedMemberName("{\"n\":1e9999,\"zq9name\":1,\"zq9name\":2}"u8));
        // A leading BOM is valid UTF-8 and is not this refusal: the scanner does not skip it, so the value does not parse.
        // A BOM that is not at byte 0 is left in place.
        var bom = new byte[] { 0xEF, 0xBB, 0xBF };
        var dup = "{\"a\":1,\"a\":2}"u8.ToArray();
        var leading = bom.Concat(dup).ToArray();
        Assert.True(System.Text.Unicode.Utf8.IsValid(leading));
        Assert.False(TokenResponseVerdict.RepeatedMemberName(leading));
        Assert.False(TokenResponseVerdict.RepeatedMemberName(bom.Concat("{\"a\":1}"u8.ToArray()).ToArray()));
        Assert.False(TokenResponseVerdict.RepeatedMemberName(bom.Concat(bom).Concat(dup).ToArray()));
        Assert.False(TokenResponseVerdict.RepeatedMemberName(new byte[] { (byte)'{' }.Concat(bom).Concat(dup.AsSpan(1).ToArray()).ToArray()));
    }
}
