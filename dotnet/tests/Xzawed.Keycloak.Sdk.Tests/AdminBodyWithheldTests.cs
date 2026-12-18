using System.Collections;
using System.Reflection;
using Keycloak.AuthServices.Sdk.Admin.Models;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// An admin error response's text is withheld from the SDK error when it echoes the bearer the request sent, or holds a CR
/// or LF — registry <c>error-message-surface-unspecified</c>, server-body branch. Withheld, the constant
/// <c>response body withheld</c> takes the text's place in the same message shape, and nothing reachable from the error
/// (message, <c>ToString()</c>, every cause, its public properties and <c>Data</c>) carries the bearer or the text.
/// Otherwise the error is what it was.
/// </summary>
/// <remarks>The bearer comes from the stub token endpoint, through the facade — what the request carried. It is never
/// printed: a failing assertion names it <c>***</c>.</remarks>
[Trait("Category", "Unit")]
public sealed class AdminBodyWithheldTests : IDisposable
{
    private const string Sent = "kc-sent-AbC123.payload_x-y~z";
    private const string Withheld = "response body withheld";
    private const string Exists = """{"errorMessage":"User exists with same username"}""";

    private readonly WireMockServer _kc = WireMockServer.Start();

    public AdminBodyWithheldTests()
    {
        _kc.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
           .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
               .WithBody($$"""{"access_token":"{{Sent}}","token_type":"Bearer","expires_in":300}"""));
    }

    public void Dispose() => _kc.Dispose();

    private async Task<(KeycloakClient Kc, AdminClient Admin)> AdminAsync()
    {
        var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = _kc.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" });
        return (kc, await kc.AdminAsync());
    }

    private void Answer(string path, Func<IRequestBuilder, IRequestBuilder> method, int status, string contentType, string body) =>
        _kc.Given(method(Request.Create().WithPath(path)))
           .RespondWith(Response.Create().WithStatusCode(status).WithHeader("Content-Type", contentType).WithBody(body));

    private const string UserPath = "/admin/realms/r/users/u1";
    private const string UsersPath = "/admin/realms/r/users";
    private const string RolePath = "/admin/realms/r/roles/app-admin";
    private const string ClientsPath = "/admin/realms/r/clients";

    /// <summary>The calls, by the path each error leaves through: the typed client's exception (get · write), the typed
    /// create's response, and the raw REST read and create.</summary>
    private static readonly (string Name, string Path, Func<IRequestBuilder, IRequestBuilder> Method, Func<AdminClient, Task> Run)[] Calls =
    {
        ("typed get", UserPath, r => r.UsingGet(), a => a.Users.GetAsync("u1")),
        ("typed write", UserPath, r => r.UsingPut(), a => a.Users.UpdateAsync("u1", new UserRepresentation { Username = "x" })),
        ("typed create", UsersPath, r => r.UsingPost(), a => a.Users.CreateAsync(new UserRepresentation { Username = "x" })),
        ("raw get", RolePath, r => r.UsingGet(), a => a.Roles.GetAsync("app-admin")),
        ("raw create", ClientsPath, r => r.UsingPost(), a => a.Clients.CreateAsync(new ClientRepresentation { ClientId = "svc" })),
    };

    public static TheoryData<int> CallIndexes()
    {
        var data = new TheoryData<int>();
        for (var i = 0; i < Calls.Length; i++)
            data.Add(i);
        return data;
    }

    private static string Expected(int status, string text) => status switch
    {
        404 or 409 or 403 => text,
        _ => $"HTTP {status}: {text}",
    };

    private static string Mask(string? s) => (s ?? "<null>").Replace(Sent, "***", StringComparison.Ordinal);

    private async Task<KeycloakAdminException> FailAsync(int call, int status, string contentType, string body)
    {
        var (name, path, method, run) = Calls[call];
        Answer(path, method, status, contentType, body);
        var (kc, admin) = await AdminAsync();
        using (kc)
        {
            var error = await Record.ExceptionAsync(() => run(admin));
            Assert.True(error is KeycloakAdminException, $"{name}: got {error?.GetType().FullName}: {Mask(error?.Message)}");
            var failure = (KeycloakAdminException)error!;
            Assert.True(failure.StatusCode == status, $"{name}: status {failure.StatusCode}");
            return failure;
        }
    }

    /// <summary>Everything a consumer — or a logger — can read off the error: each exception's message, <c>ToString()</c>,
    /// <c>Data</c>, and its public properties' text, down the whole chain.</summary>
    private static List<string> Reachable(Exception error)
    {
        var texts = new List<string> { error.ToString() };
        for (Exception? e = error; e is not null; e = e.InnerException)
        {
            texts.Add(e.Message);
            texts.Add(e.ToString());
            foreach (DictionaryEntry entry in e.Data)
                texts.Add($"{entry.Key}={entry.Value}");
            foreach (var p in e.GetType().GetProperties(BindingFlags.Public | BindingFlags.Instance))
            {
                if (p.GetIndexParameters().Length != 0 || p.Name is nameof(Exception.TargetSite) or nameof(Exception.InnerException))
                    continue;
                texts.Add($"{p.Name}={p.GetValue(e)}");
            }
        }
        return texts;
    }

    private static void AssertWithheld(KeycloakAdminException error, int status, string name, params string[] alsoAbsent)
    {
        var expected = Expected(status, Withheld);
        Assert.True(error.Message == expected, $"{name}: message was {Mask(error.Message)}");
        var reachable = Reachable(error);
        Assert.False(reachable.Exists(t => t.Contains(Sent, StringComparison.Ordinal)), $"{name}: reachable text carries the bearer (***)");
        foreach (var absent in alsoAbsent)
            Assert.False(reachable.Exists(t => t.Contains(absent, StringComparison.Ordinal)), $"{name}: reachable text carries the withheld text");
    }

    // a) A Keycloak-shaped body whose message echoes the bearer.
    [Theory]
    [MemberData(nameof(CallIndexes))]
    public async Task A_body_echoing_the_bearer_is_withheld(int call)
    {
        foreach (var status in new[] { 400, 403, 404, 409, 500 })
        {
            _kc.ResetMappings();
            _kc.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
               .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                   .WithBody($$"""{"access_token":"{{Sent}}","token_type":"Bearer","expires_in":300}"""));
            var error = await FailAsync(call, status, "application/json", $$"""{"errorMessage":"bad token {{Sent}}"}""");
            AssertWithheld(error, status, $"{Calls[call].Name} {status}", "bad token");
        }
    }

    /// <summary>The typed client's own error shape: the bearer in <c>error_description</c> (the message it carries), or only
    /// in <c>error</c> — which its exception quotes and keeps.</summary>
    [Theory]
    [InlineData("""{"error":"invalid_token","error_description":"bad token {0}"}""")]
    [InlineData("""{"error":"{0}","error_description":"bad request"}""")]
    public async Task A_typed_error_body_echoing_the_bearer_is_withheld(string shape)
    {
        foreach (var call in new[] { 0, 1 })
        {
            _kc.ResetMappings();
            _kc.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
               .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                   .WithBody($$"""{"access_token":"{{Sent}}","token_type":"Bearer","expires_in":300}"""));
            var error = await FailAsync(call, 400, "application/json", shape.Replace("{0}", Sent, StringComparison.Ordinal));
            AssertWithheld(error, 400, Calls[call].Name);
        }
    }

    /// <summary>The bearer JSON-escaped in <c>error</c>: the raw body does not hold it, the typed client's message — which
    /// decodes <c>error</c> — does.</summary>
    [Theory]
    [InlineData(0)]
    [InlineData(1)]
    public async Task A_typed_error_member_decoding_to_the_bearer_is_withheld(int call)
    {
        var escaped = Sent.Replace("-", "\\u002d", StringComparison.Ordinal);
        var error = await FailAsync(call, 400, "application/json", $$"""{"error":"{{escaped}}","error_description":"bad request"}""");
        AssertWithheld(error, 400, Calls[call].Name);
    }

    // b) A 5xx whose body is not JSON but carries the bearer.
    [Theory]
    [MemberData(nameof(CallIndexes))]
    public async Task A_non_json_5xx_echoing_the_bearer_is_withheld(int call)
    {
        var error = await FailAsync(call, 502, "text/plain", $"upstream rejected {Sent}");
        var name = Calls[call].Name;
        // The typed client's exception path cannot decode a non-JSON error body: that error was the undecodable one before
        // this rule and still is — it never quoted the body.
        var expected = call < 2 ? "HTTP 502: admin error response body could not be decoded" : Expected(502, Withheld);
        Assert.True(error.Message == expected, $"{name}: message was {Mask(error.Message)}");
        var reachable = Reachable(error);
        Assert.False(reachable.Exists(t => t.Contains(Sent, StringComparison.Ordinal)), $"{name}: reachable text carries the bearer (***)");
        Assert.False(reachable.Exists(t => t.Contains("upstream rejected", StringComparison.Ordinal)), $"{name}: reachable text carries the body");
    }

    // c) CR or LF in the carried text, no bearer.
    [Theory]
    [MemberData(nameof(CallIndexes))]
    public async Task A_body_with_CR_or_LF_is_withheld(int call)
    {
        foreach (var (contentType, body) in new[]
        {
            ("text/plain", "line one\r\nForged: line two"),
            ("text/plain", "line one\nline two"),
            ("application/json", "{\"errorMessage\":\"line one\"}\r\n"),
        })
        {
            _kc.ResetMappings();
            _kc.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
               .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                   .WithBody($$"""{"access_token":"{{Sent}}","token_type":"Bearer","expires_in":300}"""));
            var error = await FailAsync(call, 400, contentType, body);
            var name = $"{Calls[call].Name} {contentType}";
            if (call < 2 && contentType == "text/plain")
            {
                Assert.True(error.Message == "HTTP 400: admin error response body could not be decoded", $"{name}: message was {Mask(error.Message)}");
                continue;
            }
            AssertWithheld(error, 400, name, "line one");
        }
    }

    /// <summary>The typed client decodes <c>error_description</c>: an escaped newline in it is a newline in the text.</summary>
    [Theory]
    [InlineData(0)]
    [InlineData(1)]
    public async Task A_decoded_error_description_with_a_newline_is_withheld(int call)
    {
        var error = await FailAsync(call, 400, "application/json", """{"error":"invalid_request","error_description":"line one\nline two"}""");
        AssertWithheld(error, 400, Calls[call].Name, "line one");
    }

    // e) The control: a text with no bearer and no CR/LF is carried as before — the message, and the typed client's
    // exception as the cause.
    [Theory]
    [MemberData(nameof(CallIndexes))]
    public async Task A_plain_body_is_carried_as_before(int call)
    {
        var error = await FailAsync(call, 409, "application/json", Exists);
        Assert.IsType<KeycloakConflictException>(error);
        Assert.Equal(Exists, error.Message);
        if (call < 2)
        {
            var cause = Assert.IsType<global::Keycloak.AuthServices.Sdk.KeycloakHttpClientException>(error.InnerException);
            Assert.Equal(Exists, cause.HttpResponse);
        }
        else
        {
            Assert.Null(error.InnerException);
        }
    }

    [Theory]
    [MemberData(nameof(CallIndexes))]
    public async Task A_plain_error_description_is_carried_as_before(int call)
    {
        var error = await FailAsync(call, 400, "application/json", """{"error":"invalid_request","error_description":"name is required"}""");
        var expected = call < 2 ? "HTTP 400: name is required" : """HTTP 400: {"error":"invalid_request","error_description":"name is required"}""";
        Assert.Equal(expected, error.Message);
    }
}
