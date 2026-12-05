using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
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
        string? WantOAuthError = null, string[]? ContentTypes = null);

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

    /// <summary>Two Content-Type field lines, and one line that already holds a comma, are not
    /// <c>application/json</c>. A usable <c>error</c> still carries its code, at 200 and at 400.
    /// The nonce lane is only on this refusal table.</summary>
    [Fact]
    public async Task DuplicateContentTypeRefused()
    {
        var lanes = new (string Name, bool Intro, bool Admin, Lane Run)[Lanes.Length + 1];
        Array.Copy(Lanes, lanes, Lanes.Length);
        lanes[^1] = ("ExchangeCodeNonce", false, false,
            async kc => (await kc.Auth.ExchangeCodeAsync("code", "https://app/cb", "verifier", "n")).AccessToken);
        await RunRawAsync(DuplicateContentTypeCells(), lanes);
    }

    [Fact]
    public async Task DuplicateContentTypeControlsStillSucceed() => await RunAsync(DuplicateContentTypeControls());

    /// <summary>The raw Content-Type HttpClient keeps for two field lines is the RFC 9110 §5.3 join,
    /// in received order, separated by <c>, </c>.</summary>
    [Fact]
    public async Task DuplicateContentTypeRawValueIsJoined()
    {
        await AssertJoined(new[] { "application/json", "application/json" }, "application/json, application/json");
        await AssertJoined(new[] { "text/plain", "application/json" }, "text/plain, application/json");
    }

    /// <summary>A body that holds a 0x00 byte is unusable. At 200 <c>application/json</c> the sentence is the
    /// not-JSON one. At 400 the same encoding of an <c>error</c> object carries no code.</summary>
    [Fact]
    public async Task NulByteRefused() => await RunAsync(NulByteCells());

    private static Cell DupRefused(string name, string contentType, string[]? lines) =>
        new(name, 200, contentType, Tok(""), Intro(""), false, TokenTypeSuffix, IntroTypeSuffix, new[] { Access }, false, null, lines);

    private static IEnumerable<Cell> DuplicateContentTypeCells()
    {
        var err = Utf8("{\"error\":\"invalid_grant\"}");
        var plainAndJson = new[] { "text/plain", "application/json" };
        yield return DupRefused("duplicate_content_type_d1", "", new[] { "application/json", "application/json" });
        yield return DupRefused("duplicate_content_type_d2", "", new[] { "application/json", "text/plain" });
        yield return DupRefused("duplicate_content_type_d3", "", new[] { "text/plain", "application/json" });
        yield return DupRefused("duplicate_content_type_d4", "", new[] { "application/json", "application/json; charset=utf-8" });
        yield return DupRefused("duplicate_content_type_d6", "application/json, text/plain", null);
        yield return DupRefused("duplicate_content_type_d7", "", new[] { "application/json; charset=utf-8", "text/plain" });
        yield return DupRefused("duplicate_content_type_d8", "application/json; charset=utf-8, text/plain", null);
        yield return DupRefused("duplicate_content_type_d9", "application/json; x=\"a,b\"", null);
        yield return new Cell("duplicate_content_type_400_invalid_grant", 400, "", err, err, false,
            "", "", Array.Empty<string>(), false, "invalid_grant", plainAndJson);
        yield return new Cell("duplicate_content_type_200_invalid_grant", 200, "", err, err, false,
            "", "", Array.Empty<string>(), false, "invalid_grant", plainAndJson);
    }

    private static IEnumerable<Cell> DuplicateContentTypeControls()
    {
        Cell Ok(string name, string contentType) =>
            new(name, 200, contentType, Tok(""), Intro(""), true, "", "", Array.Empty<string>(), false);
        yield return Ok("duplicate_content_type_ok_json", "application/json");
        yield return Ok("duplicate_content_type_ok_charset", "application/json; charset=utf-8");
        yield return Ok("duplicate_content_type_ok_case", "Application/JSON");
        yield return Ok("duplicate_content_type_ok_spaces", " application/json ");
    }

    private static IEnumerable<Cell> NulByteCells()
    {
        var err = Utf8("{\"error\":\"invalid_grant\"}");
        var introStr = Intro(",\"scope\":\"openid\"");
        (string Name, byte[] TokenBody, byte[] IntroBody, byte[] ErrBody)[] kinds =
        {
            ("after", AfterNul(Tok("")), AfterNul(Intro("")), AfterNul(err)),
            ("inside", InsideNul(Tok("")), InsideNul(introStr), InsideNul(err)),
            ("utf16le", AsUtf16(Tok(""), true), AsUtf16(Intro(""), true), AsUtf16(err, true)),
            ("utf16be", AsUtf16(Tok(""), false), AsUtf16(Intro(""), false), AsUtf16(err, false)),
        };
        foreach (var k in kinds)
        {
            yield return new Cell("nul_byte_" + k.Name + "_200", 200, "application/json", k.TokenBody, k.IntroBody, false,
                NotJsonSuffix, NotJsonSuffix, new[] { Access }, false);
            yield return new Cell("nul_byte_" + k.Name + "_400", 400, "application/json", k.ErrBody, k.ErrBody, false,
                "", "", new[] { "invalid_grant" }, false);
        }
    }

    private static byte[] AfterNul(byte[] body) => body.Concat(new byte[] { 0 }).ToArray();

    private static byte[] InsideNul(byte[] body)
    {
        var at = body.AsSpan().IndexOf(":\""u8);
        if (at < 0)
            throw new InvalidOperationException("no string value");
        at += 2;
        return body[..at].Concat(new byte[] { 0 }).Concat(body[at..]).ToArray();
    }

    private static byte[] AsUtf16(byte[] body, bool littleEndian)
    {
        var encoded = new byte[body.Length * 2];
        for (var i = 0; i < body.Length; i++)
        {
            if (littleEndian)
            {
                encoded[i * 2] = body[i];
                encoded[(i * 2) + 1] = 0;
            }
            else
            {
                encoded[i * 2] = 0;
                encoded[(i * 2) + 1] = body[i];
            }
        }
        return encoded;
    }

    private static async Task AssertJoined(string[] lines, string want)
    {
        using var idp = new RawLinesIdp(
            () => new Cell("probe", 200, "", Utf8("[]"), Utf8("[]"), true, "", "", Array.Empty<string>(), false, null, lines),
            () => { });
        using var http = new HttpClient();
        using var response = await http.GetAsync(new Uri(idp.Url));
        Assert.Equal(want, ResponseArrival.MediaTypeOf(response));
    }

    private static async Task RunRawAsync(IEnumerable<Cell> cells, (string Name, bool Intro, bool Admin, Lane Run)[] lanes)
    {
        var wrong = new List<string>();
        Cell? current = null;
        var admin = 0;
        using var idp = new RawLinesIdp(() => current, () => Interlocked.Increment(ref admin));
        foreach (var cell in cells)
        {
            foreach (var lane in lanes)
            {
                current = cell;
                Interlocked.Exchange(ref admin, 0);
                string used = "";
                Exception? error = null;
                try
                {
                    using var kc = KeycloakClient.Create(new KeycloakConfig
                    {
                        ServerUrl = idp.Url,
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

    /// <summary>An HTTP/1.1 IdP that writes each Content-Type value as its own field line. WireMock.Net 2.35.0 writes only
    /// the first of two Content-Type values (measured: <c>application/json</c> + <c>text/plain</c> went out as one line,
    /// <c>Content-Type: application/json</c>), so two lines are written here on a raw socket.</summary>
    private sealed class RawLinesIdp : IDisposable
    {
        private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
        private readonly CancellationTokenSource _cts = new();
        private readonly Func<Cell?> _cell;
        private readonly Action _admin;
        private readonly ConcurrentQueue<Task> _served = new();
        private readonly Task _loop;

        public RawLinesIdp(Func<Cell?> cell, Action admin)
        {
            _cell = cell;
            _admin = admin;
            _listener.Start();
            Url = $"http://127.0.0.1:{((IPEndPoint)_listener.LocalEndpoint).Port}";
            _loop = Task.Run(AcceptLoopAsync);
        }

        public string Url { get; }

        private async Task AcceptLoopAsync()
        {
            while (!_cts.IsCancellationRequested)
            {
                TcpClient client;
                try { client = await _listener.AcceptTcpClientAsync(_cts.Token); }
                catch (Exception e) when (e is OperationCanceledException or SocketException or ObjectDisposedException) { return; }
                _served.Enqueue(Task.Run(() => ServeAsync(client)));
            }
        }

        private async Task ServeAsync(TcpClient client)
        {
            using (client)
            {
                try
                {
                    var stream = client.GetStream();
                    var head = await ReadHeadAsync(stream);
                    var requestLine = head.Split("\r\n", 2)[0];
                    var path = requestLine.Split(' ') is { Length: > 1 } parts ? parts[1] : "";
                    int status;
                    string contentType;
                    string[]? lines;
                    byte[] body;
                    if (path.Contains("/admin/", StringComparison.Ordinal))
                    {
                        _admin();
                        status = 200;
                        contentType = "application/json";
                        lines = null;
                        body = Utf8("[]");
                    }
                    else if (_cell() is not { } cell)
                    {
                        status = 404;
                        contentType = "application/json";
                        lines = null;
                        body = Utf8("{}");
                    }
                    else
                    {
                        status = cell.Status;
                        contentType = cell.ContentType;
                        lines = cell.ContentTypes;
                        body = path.EndsWith("/token/introspect", StringComparison.Ordinal) ? cell.Intro : cell.Token;
                    }
                    var prefix = ResponseHead(status, contentType, lines, body.Length);
                    await stream.WriteAsync(prefix, _cts.Token);
                    await stream.WriteAsync(body, _cts.Token);
                    await stream.FlushAsync(_cts.Token);
                }
                catch (Exception e) when (e is IOException or SocketException or ObjectDisposedException or OperationCanceledException)
                {
                    // The client went away.
                }
            }
        }

        private static byte[] ResponseHead(int status, string contentType, string[]? lines, int length)
        {
            var b = new StringBuilder();
            b.Append("HTTP/1.1 ").Append(status.ToString(CultureInfo.InvariantCulture)).Append(" X\r\n");
            if (lines is not null)
            {
                foreach (var line in lines)
                    b.Append("Content-Type: ").Append(line).Append("\r\n");
            }
            else if (contentType.Length > 0)
            {
                b.Append("Content-Type: ").Append(contentType).Append("\r\n");
            }
            b.Append("Content-Length: ").Append(length.ToString(CultureInfo.InvariantCulture)).Append("\r\n");
            b.Append("Connection: close\r\n\r\n");
            return Encoding.ASCII.GetBytes(b.ToString());
        }

        private async Task<string> ReadHeadAsync(NetworkStream stream)
        {
            var buf = new MemoryStream();
            var chunk = new byte[16384];
            int headEnd;
            while ((headEnd = IndexOfHeaderEnd(buf)) < 0)
            {
                var n = await stream.ReadAsync(chunk, _cts.Token);
                if (n == 0)
                    throw new IOException("request ended before its headers");
                buf.Write(chunk, 0, n);
            }
            var length = Encoding.ASCII.GetString(buf.GetBuffer(), 0, headEnd).Split("\r\n").Skip(1).Select(l => l.Split(':', 2))
                .Where(kv => kv.Length == 2 && kv[0].Trim().Equals("Content-Length", StringComparison.OrdinalIgnoreCase))
                .Select(kv => int.Parse(kv[1].Trim(), CultureInfo.InvariantCulture)).FirstOrDefault();
            while (buf.Length - (headEnd + 4) < length)
            {
                var n = await stream.ReadAsync(chunk, _cts.Token);
                if (n == 0)
                    throw new IOException("request ended before its body");
                buf.Write(chunk, 0, n);
            }
            return Encoding.ASCII.GetString(buf.GetBuffer(), 0, headEnd);
        }

        private static int IndexOfHeaderEnd(MemoryStream buf)
        {
            var b = buf.GetBuffer();
            for (var i = 0; i + 3 < buf.Length; i++)
            {
                if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n')
                    return i;
            }
            return -1;
        }

        public void Dispose()
        {
            _cts.Cancel();
            _listener.Stop();
            try { _loop.Wait(TimeSpan.FromSeconds(5)); }
            catch (AggregateException) { /* the accept loop ended on the cancellation */ }
            try { Task.WaitAll(_served.ToArray(), TimeSpan.FromSeconds(5)); }
            catch (AggregateException) { /* a connection ended on the cancellation */ }
            _cts.Dispose();
        }
    }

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
