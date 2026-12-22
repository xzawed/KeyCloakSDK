using System.Globalization;
using WireMock.Server;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// 인가 URL 의 추가 파라미터(등록부 <c>audit-1218-extensibility</c> 의 첫 조각) — redirect_uri 를 먼저, 그다음 항목마다 이름 ·
/// 예약 · 중복 · 값의 순서로 보고, 전부 아무것도 만들기 전이다. 문구는 고정이고 값은 어디에도 싣지 않는다. 보이지 않는 문자는
/// 코드값으로 만든다 — 소스와 테스트 이름에 두지 않는다.
/// </summary>
[Trait("Category", "Unit")]
public sealed class AuthClientExtraParametersTests : IDisposable
{
    private const string Redirect = "https://app/cb";
    private const string BadName = "invalid extra authorization parameter name";
    private const string Canary = "s3cr3t-CANARY-7d1f";

    private static readonly string[] SdkParams =
    {
        "response_type", "client_id", "redirect_uri", "scope", "state", "nonce", "code_challenge", "code_challenge_method",
    };

    private readonly WireMockServer _idp = WireMockServer.Start();
    private readonly KeycloakClient _kc;

    public AuthClientExtraParametersTests() =>
        _kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = _idp.Url!, Realm = "demo", ClientId = "app" });

    public void Dispose()
    {
        _kc.Dispose();
        _idp.Dispose();
    }

    private static string Reserved(string name) => $"extra authorization parameter not allowed: {name}";
    private static string Duplicate(string name) => $"duplicate extra authorization parameter: {name}";
    private static string BadValue(string name) => $"invalid value for extra authorization parameter: {name}";

    private static KeyValuePair<string, string> P(string name, string value) => new(name, value);

    private static readonly Dictionary<string, string> Accepted = new()
    {
        { "login_hint", "김 철수+a@ex.com" },
        { "prompt", "login" },
        { "kc_idp_hint", "google" },
        { "max_age", "0" },
        { "claims", "{\"id_token\":{\"acr\":null}}" },
        { "ui_locales", "ko en" },
        { "acr_values", "" },
        { "kc_action", "&state=x#f%41" },
        { "Az09._~-", "every name character" },
        { "x_controls", "\r\n\t" },
    };

    public static IEnumerable<object[]> AcceptedValues() => Accepted.Select(e => new object[] { e.Key, e.Value });

    [Theory]
    [MemberData(nameof(AcceptedValues))]
    public void Extra_value_arrives_exactly_as_given(string name, string value) =>
        AssertCarried(_kc.Auth.CreateAuthorizationRequest(Redirect, new[] { P(name, value) }), P(name, value));

    [Fact]
    public void All_extras_together_arrive_exactly_as_given()
    {
        var extras = Accepted.Append(P("x_astral", char.ConvertFromUtf32(0x1F600))).ToArray();
        var request = _kc.Auth.CreateAuthorizationRequest(Redirect, extras);
        AssertCarried(request, extras);
        Assert.Contains("&acr_values=&", request.Url);
        AssertCarried(_kc.Auth.CreateAuthorizationRequest(Redirect, Accepted), Accepted.ToArray());   // Dictionary 도 그대로 받는다
    }

    [Fact]
    public void Without_extras_the_url_has_todays_parameters()
    {
        AssertCarried(_kc.Auth.CreateAuthorizationRequest(Redirect));
        AssertCarried(_kc.Auth.CreateAuthorizationRequest(Redirect, Array.Empty<KeyValuePair<string, string>>()));
    }

    private static readonly string[] Reservations =
    {
        "response_type", "client_id", "redirect_uri", "scope", "state", "nonce", "code_challenge", "code_challenge_method",
        "request", "request_uri", "response_mode", "client_secret", "client_assertion", "client_assertion_type",
        "code_verifier", "Client_Id", "CLIENT_ID", "STATE", "Redirect_Uri",
    };

    public static IEnumerable<object[]> ReservedNames() => Reservations.Select(name => new object[] { name });

    [Theory]
    [MemberData(nameof(ReservedNames))]
    public void Reserved_name_is_refused(string name) => AssertRefused(Reserved(name), P(name, "x"));

    // 터키어 로캘은 I 를 점 없는 ı 로 접는다 — 이름의 비교가 문화권을 타면 CLIENT_ID 가 client_id 가 아니게 된다.
    [Fact]
    public void Reserved_and_duplicate_names_are_refused_under_a_turkish_culture()
    {
        var (culture, ui) = (CultureInfo.CurrentCulture, CultureInfo.CurrentUICulture);
        try
        {
            CultureInfo.CurrentCulture = CultureInfo.CurrentUICulture = CultureInfo.GetCultureInfo("tr-TR");
            Assert.NotEqual("client_id", "CLIENT_ID".ToLower(CultureInfo.CurrentCulture));   // 전제 — 이 로캘이 정말 다르게 접는다
            foreach (var upper in Reservations.Select(name => name.ToUpperInvariant()))
                AssertRefused(Reserved(upper), P(upper, "x"));
            AssertRefused(Duplicate("LOGIN_HINT"), P("login_hint", "a"), P("LOGIN_HINT", "b"));
        }
        finally
        {
            (CultureInfo.CurrentCulture, CultureInfo.CurrentUICulture) = (culture, ui);
        }
    }

    [Fact]
    public void Name_outside_the_unreserved_characters_is_refused_unquoted()
    {
        // U+017F — Java 는 이것을 S 로 접는다. null 은 KeyValuePair 의 기본값이 싣는 이름이다.
        foreach (var name in new[]
                 {
                     "", "a b", "a=b", "a&b", (char)0x17F + "tate", "state\n", "login_hint\n", "login_hint%00",
                     "login_hint" + (char)0, "a+b", "a/b", "prompt" + (char)0xD800, null!,
                 })
            AssertRefused(BadName, P(name, "x"));
    }

    [Theory]
    [InlineData("prompt")]
    [InlineData("PROMPT")]
    public void Name_given_twice_is_refused_ignoring_case(string second) =>
        AssertRefused(Duplicate(second), P("prompt", "login"), P("max_age", "0"), P(second, "none"));

    [Fact]
    public void Value_with_no_utf8_encoding_is_refused()
    {
        foreach (var value in new[]
                 {
                     null!, "a" + (char)0xD800, (char)0xDC00 + "a", "" + (char)0xDC00 + (char)0xD800,
                 })
            AssertRefused(BadValue("login_hint"), P("login_hint", value));
    }

    [Fact]
    public void Null_extras_are_refused_like_a_null_redirect_uri()
    {
        Assert.Throws<KeycloakConfigException>(() => _kc.Auth.CreateAuthorizationRequest(null!));   // 전제
        var ex = Assert.Throws<KeycloakConfigException>(() => _kc.Auth.CreateAuthorizationRequest(Redirect, null!));
        Assert.Equal("extra authorization parameters must not be null", ex.Message);
        Assert.Null(ex.InnerException);
    }

    [Fact]
    public void Checks_run_in_order()
    {
        AssertRefusedAt("cb", RedirectUri.NotAbsolute, P("state", "x"));
        AssertRefusedAt("https://app/cb#f", RedirectUri.HasFragment, P("a b", "x"));
        Assert.Equal(RedirectUri.NotAbsolute,
                     Assert.Throws<KeycloakConfigException>(() => _kc.Auth.CreateAuthorizationRequest("cb", null!)).Message);
        AssertRefused(BadName, P("a b", null!));
        AssertRefused(Reserved("state"), P("state", null!));
        AssertRefused(Duplicate("Prompt"), P("prompt", "x"), P("Prompt", null!));
        AssertRefused(Reserved("nonce"), P("nonce", "x"), P("a b", "x"));   // 준 순서대로
        AssertRefused(BadName, P("a b", "x"), P("nonce", "x"));
    }

    [Fact]
    public void Refusal_never_quotes_the_value()
    {
        foreach (var extras in new[]
                 {
                     new[] { P("client_secret", Canary) },
                     new[] { P("bad name", Canary) },
                     new[] { P("prompt", Canary), P("PROMPT", Canary) },
                     new[] { P("login_hint", Canary + (char)0xD800) },
                 })
        {
            var ex = Assert.Throws<KeycloakConfigException>(() => _kc.Auth.CreateAuthorizationRequest(Redirect, extras));
            Assert.DoesNotContain("CANARY", ex.ToString());
            Assert.Null(ex.InnerException);
        }
    }

    // 순회는 한 번이다 — 한 번만 도는 열거자도 받고, 두 번째 순회가 다른 값을 내는 열거자가 검사를 비껴가지 못한다.
    [Fact]
    public void Sequence_is_enumerated_once()
    {
        var turns = 0;
        IEnumerable<KeyValuePair<string, string>> Changing()
        {
            turns++;
            yield return turns == 1 ? P("prompt", "login") : P("client_id", "evil");
        }
        AssertCarried(_kc.Auth.CreateAuthorizationRequest(Redirect, Changing()), P("prompt", "login"));
        Assert.Equal(1, turns);
    }

    private void AssertRefused(string message, params KeyValuePair<string, string>[] extras) =>
        AssertRefusedAt(Redirect, message, extras);

    private void AssertRefusedAt(string redirectUri, string message, params KeyValuePair<string, string>[] extras)
    {
        var ex = Assert.Throws<KeycloakConfigException>(() => _kc.Auth.CreateAuthorizationRequest(redirectUri, extras));
        Assert.Equal(message, ex.Message);
        Assert.Null(ex.InnerException);
        Assert.Empty(_idp.LogEntries);
    }

    /// <summary>URL 에 SDK 의 여덟 파라미터가 한 번씩 SDK 의 값으로, extras 가 준 값 그대로 있고, 그 밖에 아무것도 없으며,
    /// 대소문자를 무시해 같은 이름이 둘 없다. 쿼리는 문자열에서 직접 읽는다(System.Uri 의 정규화를 거치지 않는다).</summary>
    private void AssertCarried(AuthorizationRequest request, params KeyValuePair<string, string>[] extras)
    {
        var pairs = request.Url[(request.Url.IndexOf('?') + 1)..].Split('&').Select(pair => pair.Split('=', 2))
            .Select(kv => P(Uri.UnescapeDataString(kv[0]), Uri.UnescapeDataString(kv[1]))).ToList();
        Assert.Equal(pairs.Count, pairs.Select(p => p.Key).Distinct(StringComparer.OrdinalIgnoreCase).Count());
        Assert.Equal(SdkParams.Concat(extras.Select(e => e.Key)).Order(StringComparer.Ordinal),
                     pairs.Select(p => p.Key).Order(StringComparer.Ordinal));
        var got = pairs.ToDictionary(p => p.Key, p => p.Value, StringComparer.Ordinal);
        Assert.NotEmpty(got["code_challenge"]);
        foreach (var (name, value) in new[]
                 {
                     P("response_type", "code"), P("client_id", "app"), P("redirect_uri", Redirect), P("scope", "openid"),
                     P("state", request.State), P("nonce", request.Nonce), P("code_challenge_method", "S256"),
                 }.Concat(extras))
            Assert.Equal(value, got[name]);
        Assert.Empty(_idp.LogEntries);
    }
}
