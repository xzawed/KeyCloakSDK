using System.Net;
using System.Text;
using System.Text.Json;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// An OAuth <c>error</c> value reaches <c>Message</c> or <c>OAuthError</c> only when it is shaped like a code —
/// <c>[a-z_]{1,64}</c>, the shape of every registered code — and then unchanged. Any other string is no code at all:
/// nothing is trimmed or stripped into one (<c>"invalid_client\r\n"</c> gives no code, not <c>"invalid_client"</c>). Whether
/// a 2xx carries an error at all is wider than the RFC 6749 §5.2 grammar (<c>1*NQSCHAR</c>): any non-empty JSON string is one
/// (a tab too — <c>AuthClientTests</c>' <c>SuccessStatusOAuthError</c> rows).
/// </summary>
/// <remarks>
/// <para>Measured before #710 (2026-10-03): a 400 <c>{"error":"invalid_client\n"}</c> gave the Message
/// <c>Client credentials grant failed: invalid_client\n</c> and the same <c>OAuthError</c> — one logged SDK error split into
/// two log lines. CR, CRLF, an embedded LF, NUL, DEL and non-ASCII (U+2028 included) went through the same way on every
/// grant and on introspection; the 401 branch kept the canonical reason in the Message but carried the raw value in
/// <c>OAuthError</c>. #710 took the RFC grammar for the code, which admits every token character — an endpoint that echoed
/// a Keycloak-style secret or a JWT in <c>error</c> put it in <c>Message</c> and <c>OAuthError</c> (measured on main a7d0fdf3;
/// registry token-error-code-secret-echo) — so the code is the narrower shape now, and a value that overlaps a secret the
/// request sent is withheld too (<c>OAuthErrorCodeEchoTests</c>).</para>
/// <para>The two branches that carry a code are both here: 400 (the body's <c>error</c> — a 2xx takes the same branch when
/// its <c>error</c> is a non-empty JSON string or one Duende flags) and every other HTTP error (the canonical reason, with the
/// code in <c>OAuthError</c>).</para>
/// <para>An unpaired UTF-16 surrogate escape (U+D800 alone) is no code either — System.Text.Json will not decode it at all.
/// It used to leave the SDK as a raw <c>InvalidOperationException</c> (Duende's <c>IsError</c> on 400 and 2xx, the
/// SDK's own <c>GetString</c> on 401); that case and its messages live in <c>UndecodableResponseTests</c>.</para>
/// <para>A 400 with no <c>error</c> member at all — <c>{}</c>, only an <c>error_description</c>, an empty body — fails as one
/// too: Duende flags it (<c>ErrorType</c> <c>Protocol</c>, <c>IsError</c> true, <c>Error</c> null — measured 2026-11-19 on
/// both targets, every call here). Its tail said <c>error is not a JSON string</c>, false of a member that is not there
/// (registry dotnet-auth-400-no-error-member-message); it says <c>error is missing</c> now.</para>
/// </remarks>
[Trait("Category", "Unit")]
public sealed class OAuthErrorCodeGrammarTests : IDisposable
{
    private const string Oidc = "/realms/r/protocol/openid-connect";
    private const string NotACode = "error value withheld";
    private const string NotAString = "error is not a JSON string";
    private const string Missing = "error is missing";
    /// <summary>No lowercase letter — no row here overlaps it (the overlap rule is OAuthErrorCodeEchoTests').</summary>
    private const string Secret = "S3CR3T-9";

    private readonly WireMockServer _idp = WireMockServer.Start();

    public void Dispose() => _idp.Dispose();

    /// <param name="Body">The response body — an <c>error</c> member (<see cref="ErrorIs"/>), or a body without one.</param>
    /// <param name="Code">What <c>OAuthError</c> carries — the value itself when it is a code, else <c>null</c>.</param>
    /// <param name="NoCode">The 400 message's tail when it is not one.</param>
    /// <param name="InGrammar">Whether it is in the RFC grammar — those rows run on a 2xx too, where any non-empty JSON string
    /// fails, not the code shape alone.</param>
    private sealed record Row(string Body, string? Code, string NoCode, bool InGrammar);

    /// <summary>A body whose only member is <c>error</c>, holding the JSON text <paramref name="errorJson"/>.</summary>
    private static string ErrorIs(string errorJson) => $$"""{"error":{{errorJson}}}""";

    private static Row Admitted(string value) => new(ErrorIs(JsonSerializer.Serialize(value)), value, "", true);

    private static Row Refused(string value) => new(ErrorIs(JsonSerializer.Serialize(value)), null, NotACode, false);

    /// <summary>In the RFC grammar but not shaped like a code — no code, yet a 2xx carrying it still fails.</summary>
    private static Row InGrammarNoCode(string value) => new(ErrorIs(JsonSerializer.Serialize(value)), null, NotACode, true);

    private static string C(int codePoint) => ((char)codePoint).ToString();

    private static readonly Dictionary<string, Row> Rows = new(StringComparer.Ordinal)
    {
        ["clean control"] = Admitted("invalid_client"),
        ["trailing LF"] = Refused("invalid_client\n"),
        ["trailing CR"] = Refused("invalid_client\r"),
        ["trailing CRLF"] = Refused("invalid_client\r\n"),
        ["embedded LF"] = Refused("invalid\nclient"),
        ["NUL"] = Refused("invalid_client" + C(0x00)),
        ["DEL 0x7F"] = Refused("invalid_client" + C(0x7F)),
        ["0x1F, the control just below space"] = Refused("invalid_client" + C(0x1F)),
        ["non-ASCII U+00E9"] = Refused("invalid_cli" + C(0xE9) + "nt"),
        ["non-ASCII line separator U+2028"] = Refused("invalid" + C(0x2028) + "client"),
        ["quote 0x22, outside NQSCHAR"] = Refused("invalid" + C(0x22) + "client"),
        ["backslash 0x5C, outside NQSCHAR"] = Refused("invalid" + C(0x5C) + "client"),
        ["empty, 1*NQSCHAR needs one"] = Refused(""),
        // In the grammar, not a code: no code is carried, and a 2xx carrying one still fails (Duende does not flag a
        // whitespace-only error text on a 2xx — the SDK's non-empty string check does).
        ["space only, 0x20 is NQSCHAR"] = InGrammarNoCode(" "),
        ["spaces only"] = InGrammarNoCode("   "),
        ["the grammar's inner edges"] = InGrammarNoCode("!#[]~"),
        ["a Keycloak-style secret"] = InGrammarNoCode("Kx7mQ2vT9pLr4WzN8bYc3FhJ6sDa1gE5"),
        ["a JWT"] = InGrammarNoCode("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJlLXZhbHVl"),
        ["a capital letter"] = InGrammarNoCode("Invalid_client"),
        ["the longest code (64)"] = Admitted(new string('a', 64)),
        ["one past the longest (65)"] = InGrammarNoCode(new string('a', 65)),
        // Not a string at all — keeps its own wording (Duende renders it as raw JSON text). JSON null is a value, not a
        // missing member.
        ["number, not a JSON string"] = new(ErrorIs("42"), null, NotAString, false),
        ["null, not a JSON string"] = new(ErrorIs("null"), null, NotAString, false),
        // No error member at all — Duende still flags the 400, and nothing is there to be a string or not.
        ["no members"] = new("{}", null, Missing, false),
        ["an error_description alone"] = new("""{"error_description":"x"}""", null, Missing, false),
        ["an empty body"] = new("", null, Missing, false),
    };

    public static IEnumerable<object[]> Cases =>
        Rows.Keys.SelectMany(row => new[] { new object[] { row, 400 }, new object[] { row, 401 } });

    /// <summary>Every row in the grammar on a 2xx — the low edge, a common one and the high edge of the success range.</summary>
    public static IEnumerable<object[]> SuccessStatusCases =>
        Rows.Where(kv => kv.Value.InGrammar)
            .SelectMany(kv => new[] { 200, 201, 299 }.Select(status => new object[] { kv.Key, status }));

    private delegate Task<object> Call(KeycloakClient kc);

    /// <summary>Every public call that reads the OAuth <c>error</c> member itself, with its failure prefix — the three grants
    /// and introspection — and <c>AdminAsync</c>, which reads it through its token provider's client-credentials grant and so
    /// carries that grant's prefix.</summary>
    private static readonly (string Name, string Prefix, Call Run)[] Calls =
    {
        ("ClientCredentialsTokenAsync", "Client credentials grant failed", async kc => await kc.Auth.ClientCredentialsTokenAsync()),
        ("RefreshAsync", "Token refresh failed", async kc => await kc.Auth.RefreshAsync("rt-sent")),
        ("ExchangeCodeAsync", "Authorization code exchange failed",
            async kc => await kc.Auth.ExchangeCodeAsync("code", "https://app/cb", new string('v', 43), "n1")),
        ("AdminAsync", "Client credentials grant failed", async kc => await kc.AdminAsync()),
        ("IntrospectAsync", "Token introspection failed", async kc => await kc.Auth.IntrospectAsync("tok-sent")),
    };

    /// <summary>The rows all nine languages share, against <c>OAuthErrorCode.Carried</c> itself: the overlap ignores ASCII
    /// case (an IdP or proxy that echoes the secret lowercased), sees an echo that also drops every char outside
    /// <c>[a-z_]</c>, and the shape is exactly <c>[a-z_]{1,64}</c>. V5's secret is U+212A KELVIN SIGN then <c>ey</c>, built
    /// from the code point — the fold is ASCII so the nine agree: the sign is dropped (skeleton <c>ey</c>), where a Unicode
    /// lowercase would keep it as <c>k</c> (skeleton <c>key</c>, which holds <c>ke</c>).</summary>
    public static IEnumerable<object?[]> SharedRows => new[]
    {
        new object?[] { "V1 a lowercased echo", new[] { "MySecret" }, "mysecret", null },
        new object?[] { "V2 a truncated lowercased echo", new[] { "MySecret" }, "mysec", null },
        new object?[] { "V3 an extended lowercased echo", new[] { "MySecret" }, "invalid_mysecret_x", null },
        new object?[] { "V4 control", new[] { "MySecret" }, "invalid_grant", "invalid_grant" },
        new object?[] { "V5 the fold is ASCII only", new[] { C(0x212A) + "ey" }, "ke", "ke" },
        new object?[] { "V6 the shape", Array.Empty<string>(), "invalid__grant", "invalid__grant" },
        new object?[] { "V6 the shape", Array.Empty<string>(), "_", "_" },
        new object?[] { "V7 a projected echo", new[] { "Ab3.Cd-9e_F" }, "abcde_f", null },
        new object?[] { "V8 a truncated projected echo", new[] { "Ab3.Cd-9e_F" }, "bcde", null },
        new object?[] { "V9 an extended projected echo", new[] { "Ab3.Cd-9e_F" }, "invalid_abcde_f", null },
        new object?[] { "V10 the price: a skeleton inside the code", new[] { "Un4authorized" }, "unauthorized_client", null },
        new object?[] { "V11 control: a JWT's skeleton", new[] { "eyJhbGciOiJIUzI1NiJ9.e30.sig" }, "invalid_grant", "invalid_grant" },
        new object?[] { "V12 a secret with no code char is not compared", new[] { "1234-5678" }, "invalid_grant", "invalid_grant" },
    };

    [Theory]
    [MemberData(nameof(SharedRows))]
    public void The_overlap_ignores_ASCII_case(string row, string[] sent, string value, string? expected)
    {
        var carried = OAuthErrorCode.Carried(value, sent);
        Assert.True(carried == expected, $"{row}: {Visible(carried)}, want {Visible(expected)}");
    }

    [Theory]
    [MemberData(nameof(Cases))]
    public Task Only_a_code_shaped_value_reaches_Message_or_OAuthError(string row, int status) => Check(row, status);

    /// <summary>A 2xx that carries an error in the grammar fails, exactly as a 400 does — with the code when it is one.</summary>
    /// <remarks>Measured before this check (2026-10-03): Duende's <c>IsError</c> did not flag a 2xx whose <c>error</c> text
    /// is whitespace, so a space-only value — %x20 is NQSCHAR — left every token call failing as "token response missing
    /// access_token" with no <c>OAuthError</c>, and let introspection return a result. A 2xx with any other value was
    /// flagged already.</remarks>
    [Theory]
    [MemberData(nameof(SuccessStatusCases))]
    public Task A_2xx_carrying_an_error_code_fails_with_that_code_as_a_400_does(string row, int status) => Check(row, status);

    /// <summary>Any other HTTP error whose body is JSON but no object — an array, a string, a number, a literal — has no
    /// <c>error</c> member, so nothing in it is a code, a code-shaped string at its root included: Message and OAuthError are
    /// the canonical reason, as for an empty body, on every call.</summary>
    /// <remarks>A 400 and a 2xx refuse such a body before reading it ("response body is not a JSON object"); on every other
    /// status the body is only asked for an <c>error</c> member — and on a root that is no object, <c>TryGetProperty</c> throws.</remarks>
    [Theory]
    [InlineData("[\"invalid_client\"]")]
    [InlineData("\"invalid_client\"")]
    [InlineData("42")]
    [InlineData("true")]
    [InlineData("null")]
    public Task Any_other_HTTP_error_reads_no_code_from_a_JSON_body_that_is_no_object(string body) =>
        CheckEvery(401, body, "Unauthorized", "Unauthorized");

    /// <summary>A status with no standard reason phrase — 520, what a CDN in front of the IdP answers for an origin it could not
    /// read — is named by its number: <c>HTTP 520</c> in the Message, and in OAuthError unless the body carries a code.</summary>
    /// <remarks>The server's own phrase is never the fallback — <c>MalformedTokenResponseTests</c> (g6) sends one and looks for it.</remarks>
    [Theory]
    [InlineData("", null)]
    [InlineData("{\"error\":\"invalid_client\"}", "invalid_client")]
    public Task An_HTTP_error_with_no_standard_reason_phrase_is_named_by_its_number(string body, string? code)
    {
        // The premise: .NET has no phrase for 520 — else this would test that phrase, not the number.
        using (var probe = new HttpResponseMessage((HttpStatusCode)520))
            Assert.Null(probe.ReasonPhrase);
        return CheckEvery(520, body, "HTTP 520", code ?? "HTTP 520");
    }

    /// <summary>Every call in <see cref="Calls"/> against both endpoints answering <paramref name="status"/> with
    /// <paramref name="body"/>: a <see cref="KeycloakAuthException"/> whose Message is the call's prefix and
    /// <paramref name="tail"/>, with <paramref name="oauthError"/>.</summary>
    private async Task CheckEvery(int status, string body, string tail, string? oauthError)
    {
        foreach (var path in new[] { $"{Oidc}/token", $"{Oidc}/token/introspect" })
        {
            _idp.Given(Request.Create().WithPath(path).UsingPost())
                .RespondWith(Response.Create().WithStatusCode(status).WithHeader("Content-Type", "application/json").WithBody(body));
        }
        using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = _idp.Urls[0], Realm = "r", ClientId = "c", ClientSecret = Secret });

        var wrong = new List<string>();
        foreach (var (name, prefix, run) in Calls)
        {
            var ex = await Record.ExceptionAsync(() => run(kc));
            var message = $"{prefix}: {tail}";
            if (ex is not KeycloakAuthException k || k.Message != message || k.OAuthError != oauthError)
                wrong.Add($"{name}: {Describe(ex)} — want {Visible(message)} / {Visible(oauthError)}");
        }
        Assert.True(wrong.Count == 0, $"[HTTP {status} · body {body}]\n" + string.Join("\n", wrong));
    }

    private async Task Check(string row, int status)
    {
        var r = Rows[row];
        var body = r.Body;
        foreach (var path in new[] { $"{Oidc}/token", $"{Oidc}/token/introspect" })
        {
            _idp.Given(Request.Create().WithPath(path).UsingPost())
                .RespondWith(Response.Create().WithStatusCode(status).WithHeader("Content-Type", "application/json").WithBody(body));
        }
        using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = _idp.Urls[0], Realm = "r", ClientId = "c", ClientSecret = Secret });

        var wrong = new List<string>();
        foreach (var (name, prefix, run) in Calls)
        {
            var ex = await Record.ExceptionAsync(() => run(kc));
            // A 400 and a 2xx carry the body's error; any other status gives the canonical reason (401 here).
            var (message, oauthError) = status is 400 or (>= 200 and <= 299)
                ? ($"{prefix}: {r.Code ?? r.NoCode}", r.Code)
                : ($"{prefix}: Unauthorized", r.Code ?? "Unauthorized");
            if (ex is not KeycloakAuthException k || k.Message != message || k.OAuthError != oauthError)
                wrong.Add($"{name}: {Describe(ex)} — want {Visible(message)} / {Visible(oauthError)}");
        }
        Assert.True(wrong.Count == 0, $"[{row} · HTTP {status} · body {body}]\n" + string.Join("\n", wrong));
    }

    private static string Describe(Exception? ex) => ex switch
    {
        null => "no exception",
        KeycloakAuthException k => $"Message={Visible(k.Message)} OAuthError={Visible(k.OAuthError)}",
        _ => ex.GetType().Name,
    };

    /// <summary>The text with every byte outside printable ASCII spelled out — the failure output must not split lines.</summary>
    private static string Visible(string? s)
    {
        if (s is null)
            return "null";
        var sb = new StringBuilder("\"");
        foreach (var c in s)
        {
            sb.Append(c switch
            {
                '\\' => @"\\",
                '"' => "\\\"",
                < ' ' or (char)0x7F => $"\\x{(int)c:X2}",
                > '~' => $"\\u{(int)c:X4}",
                _ => c.ToString(),
            });
        }
        return sb.Append('"').ToString();
    }
}
