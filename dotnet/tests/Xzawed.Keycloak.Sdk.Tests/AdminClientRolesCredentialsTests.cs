using System.Collections;
using System.Reflection;
using System.Text.Json;
using Keycloak.AuthServices.Sdk.Admin.Models;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// The fifteen methods for client roles, the client secret, a user's client role mappings, password, credentials and sessions:
/// what each sends as its body, what a read returns, the exception a status becomes, and that neither the password nor the
/// secret reaches an exception. The verb and the raw request target of every value position are
/// <see cref="AdminPathSegmentTests"/>'.
/// </summary>
[Trait("Category", "Unit")]
public sealed class AdminClientRolesCredentialsTests : IDisposable
{
    private const string Fake = "fake-value-not-a-secret";

    private readonly WireMockServer _mock = WireMockServer.Start();

    public void Dispose() => _mock.Dispose();

    /// <summary>Counts the tokens asked for: a refused argument asks for none.</summary>
    private sealed class CountingToken : ITokenProvider
    {
        public int Calls;

        public Task<string> GetAccessTokenAsync(CancellationToken ct = default)
        {
            Interlocked.Increment(ref Calls);
            return Task.FromResult("test-token");
        }
    }

    private Task<AdminClient> BuildAsync(ITokenProvider? tokens = null)
    {
        var cfg = new KeycloakConfig { ServerUrl = _mock.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" }.Normalized();
        return AdminClient.CreateAsync(cfg, tokens ?? new CountingToken());
    }

    private void Answer(int status, string? json = null, string contentType = "application/json")
    {
        var response = Response.Create().WithStatusCode(status);
        if (json is not null)
            response = response.WithHeader("Content-Type", contentType).WithBody(json);
        _mock.ResetMappings();
        _mock.Given(Request.Create().UsingAnyMethod()).RespondWith(response);
    }

    /// <summary>The one request the server got, as <c>METHOD path</c> and its body.</summary>
    private (string Line, string Body) Sent()
    {
        var request = Assert.Single(_mock.LogEntries).RequestMessage!;
        return ($"{request.Method.ToUpperInvariant()} {request.Path}", request.Body ?? "");
    }

    private static RoleRepresentation Role(string id, string name) => new() { Id = id, Name = name };

    private static readonly Dictionary<string, Func<AdminClient, IEnumerable<RoleRepresentation>, Task>> MappingWrites = new()
    {
        ["POST /admin/realms/r/users/u/role-mappings/realm"] = (a, r) => a.Users.AddRealmRolesAsync("u", r),
        ["DELETE /admin/realms/r/users/u/role-mappings/realm"] = (a, r) => a.Users.RemoveRealmRolesAsync("u", r),
        ["POST /admin/realms/r/users/u/role-mappings/clients/c"] = (a, r) => a.Users.AddClientRolesAsync("u", "c", r),
        ["DELETE /admin/realms/r/users/u/role-mappings/clients/c"] = (a, r) => a.Users.RemoveClientRolesAsync("u", "c", r),
    };

    public static IEnumerable<object[]> MappingWriteLines => MappingWrites.Keys.Select(k => new object[] { k });

    /// <summary>⚠️ Keycloak 26.6 answers a role-mapping DELETE whose body is <c>null</c>, empty or missing with 204 and removes
    /// <b>every</b> mapping of the user (measured); <c>[]</c> removes nothing.</summary>
    [Theory]
    [MemberData(nameof(MappingWriteLines))]
    public async Task An_empty_role_list_is_sent_as_an_empty_json_array(string line)
    {
        await using var admin = await BuildAsync();
        Answer(204);

        await MappingWrites[line](admin, Array.Empty<RoleRepresentation>());

        Assert.Equal((line, "[]"), Sent());
    }

    [Theory]
    [MemberData(nameof(MappingWriteLines))]
    public async Task A_null_role_list_is_refused_before_any_token_or_request(string line)
    {
        var tokens = new CountingToken();
        await using var admin = await BuildAsync(tokens);
        var before = tokens.Calls;

        var ex = await Assert.ThrowsAsync<ArgumentNullException>(() => MappingWrites[line](admin, null!));

        Assert.Equal("roles", ex.ParamName);
        Assert.Equal(before, tokens.Calls);
        Assert.Empty(_mock.LogEntries);
    }

    [Theory]
    [MemberData(nameof(MappingWriteLines))]
    public async Task Role_mapping_writes_send_the_representations_as_a_json_array(string line)
    {
        await using var admin = await BuildAsync();
        Answer(204);

        await MappingWrites[line](admin, new[] { Role("r-1", "reader"), Role("r-2", "writer") });

        Assert.Equal((line, """[{"id":"r-1","name":"reader"},{"id":"r-2","name":"writer"}]"""), Sent());
    }

    [Fact]
    public async Task CreateRoleAsync_posts_the_representation()
    {
        await using var admin = await BuildAsync();
        Answer(201);

        await admin.Clients.CreateRoleAsync("c", new RoleRepresentation { Name = "reader" });

        Assert.Equal(("POST /admin/realms/r/clients/c/roles", """{"name":"reader"}"""), Sent());
    }

    /// <summary>The path carries the current name and the body the new one — merged, a rename would be a silent no-op.</summary>
    [Fact]
    public async Task UpdateRoleAsync_addresses_the_current_name_and_sends_the_new_one()
    {
        await using var admin = await BuildAsync();
        Answer(204);

        await admin.Clients.UpdateRoleAsync("c", "old-role", new RoleRepresentation { Name = "new-role" });

        Assert.Equal(("PUT /admin/realms/r/clients/c/roles/old-role", """{"name":"new-role"}"""), Sent());
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task ResetPasswordAsync_sends_exactly_type_value_and_temporary(bool temporary)
    {
        await using var admin = await BuildAsync();
        Answer(204);

        await admin.Users.ResetPasswordAsync("u", Fake, temporary);

        var (line, body) = Sent();
        Assert.Equal("PUT /admin/realms/r/users/u/reset-password", line);
        using var json = JsonDocument.Parse(body);
        var members = json.RootElement.EnumerateObject().ToDictionary(p => p.Name, p => p.Value.GetRawText());
        Assert.Equal(3, members.Count);
        Assert.Equal("\"password\"", members["type"]);
        Assert.Equal($"\"{Fake}\"", members["value"]);
        Assert.Equal(temporary ? "true" : "false", members["temporary"]);
    }

    [Fact]
    public async Task A_null_password_is_refused_before_any_token_or_request()
    {
        var tokens = new CountingToken();
        await using var admin = await BuildAsync(tokens);
        var before = tokens.Calls;

        var ex = await Assert.ThrowsAsync<ArgumentNullException>(() => admin.Users.ResetPasswordAsync("u", null!, false));

        Assert.Equal("password", ex.ParamName);
        Assert.Equal(before, tokens.Calls);
        Assert.Empty(_mock.LogEntries);
    }

    /// <summary>Neither POST has a body; both say so with <c>Content-Length: 0</c>, as HttpClient does for the typed client's
    /// own body-less writes.</summary>
    [Theory]
    [InlineData("POST /admin/realms/r/clients/c/client-secret")]
    [InlineData("POST /admin/realms/r/users/u/logout")]
    public async Task The_posts_without_a_body_say_content_length_zero(string line)
    {
        await using var admin = await BuildAsync();
        Answer(200, """{"type":"secret","value":"fake"}""");

        if (line.EndsWith("/logout", StringComparison.Ordinal))
            await admin.Users.LogoutAsync("u");
        else
            Assert.Equal("fake", (await admin.Clients.RegenerateSecretAsync("c")).Value);

        Assert.Equal((line, ""), Sent());
        Assert.Equal("0", Assert.Single(_mock.LogEntries.Single().RequestMessage!.Headers!["Content-Length"]));
    }

    [Fact]
    public async Task GetSecretAsync_returns_the_value_and_none_for_a_public_client()
    {
        await using var admin = await BuildAsync();
        Answer(200, """{"type":"secret","value":"fake"}""");
        var confidential = await admin.Clients.GetSecretAsync("c");
        Assert.Equal(("secret", "fake"), (confidential.Type, confidential.Value));

        Answer(200, """{"type":"secret"}""");
        var open = await admin.Clients.GetSecretAsync("c");
        Assert.Equal(("secret", null), (open.Type, open.Value));
    }

    /// <summary>The bodies are Keycloak 26.6's own, shortened.</summary>
    [Fact]
    public async Task The_reads_return_the_representations()
    {
        await using var admin = await BuildAsync();

        Answer(200, """{"id":"r-1","name":"reader","composite":false,"clientRole":true,"containerId":"c","attributes":{}}""");
        var role = await admin.Clients.GetRoleAsync("c", "reader");
        Assert.Equal(("r-1", "reader", true), (role.Id, role.Name, role.ClientRole));

        Answer(200, """[{"id":"r-1","name":"reader"}]""");
        Assert.Equal("reader", Assert.Single(await admin.Clients.RolesAsync("c")).Name);
        Assert.Equal("reader", Assert.Single(await admin.Users.ClientRolesAsync("u", "c")).Name);

        Answer(200, """[{"id":"k","type":"password","createdDate":1797946305664,"credentialData":"{\"hashIterations\":5}"}]""");
        var credential = Assert.Single(await admin.Users.CredentialsAsync("u"));
        Assert.Equal(("k", "password", 1797946305664L), (credential.Id, credential.Type, credential.CreatedDate));

        Answer(200, """
            [{"id":"s","username":"ada","userId":"u","ipAddress":"127.0.0.1","start":1797946305000,"lastAccess":1797946306000,
              "rememberMe":false,"clients":{"c":"app"},"transientUser":false}]
            """);
        var session = Assert.Single(await admin.Users.SessionsAsync("u"));
        Assert.Equal(("s", "ada", "u", 1797946306000L), (session.Id, session.Username, session.UserId, session.LastAccess));
        Assert.Equal("app", session.Clients!["c"]);
        // The library's model has no member for transientUser (Keycloak 26); it is kept as extension data.
        Assert.Equal("False", session.AdditionalProperties["transientUser"].ToString());
    }

    [Fact]
    public async Task RolesAsync_asks_for_no_page()
    {
        await using var admin = await BuildAsync();
        Answer(200, "[]");

        Assert.Empty(await admin.Clients.RolesAsync("c"));

        Assert.True(Assert.Single(_mock.LogEntries).RequestMessage!.Query is null or { Count: 0 });
    }

    private static readonly Dictionary<string, Func<AdminClient, Task>> Fifteen = new()
    {
        ["Clients.RolesAsync"] = a => a.Clients.RolesAsync("c"),
        ["Clients.GetRoleAsync"] = a => a.Clients.GetRoleAsync("c", "n"),
        ["Clients.CreateRoleAsync"] = a => a.Clients.CreateRoleAsync("c", Role("r", "n")),
        ["Clients.UpdateRoleAsync"] = a => a.Clients.UpdateRoleAsync("c", "n", Role("r", "n")),
        ["Clients.DeleteRoleAsync"] = a => a.Clients.DeleteRoleAsync("c", "n"),
        ["Clients.GetSecretAsync"] = a => a.Clients.GetSecretAsync("c"),
        ["Clients.RegenerateSecretAsync"] = a => a.Clients.RegenerateSecretAsync("c"),
        ["Users.ClientRolesAsync"] = a => a.Users.ClientRolesAsync("u", "c"),
        ["Users.AddClientRolesAsync"] = a => a.Users.AddClientRolesAsync("u", "c", new[] { Role("r", "n") }),
        ["Users.RemoveClientRolesAsync"] = a => a.Users.RemoveClientRolesAsync("u", "c", new[] { Role("r", "n") }),
        ["Users.ResetPasswordAsync"] = a => a.Users.ResetPasswordAsync("u", "p", false),
        ["Users.CredentialsAsync"] = a => a.Users.CredentialsAsync("u"),
        ["Users.DeleteCredentialAsync"] = a => a.Users.DeleteCredentialAsync("u", "k"),
        ["Users.SessionsAsync"] = a => a.Users.SessionsAsync("u"),
        ["Users.LogoutAsync"] = a => a.Users.LogoutAsync("u"),
    };

    public static IEnumerable<object[]> StatusCells =>
        Fifteen.Keys.SelectMany(m => new[] { 404, 403, 409, 500 }.Select(s => new object[] { m, s }));

    [Theory]
    [MemberData(nameof(StatusCells))]
    public async Task A_status_becomes_its_exception(string method, int status)
    {
        await using var admin = await BuildAsync();
        Answer(status, """{"errorMessage":"x"}""");

        var ex = await Record.ExceptionAsync(() => Fifteen[method](admin));

        Assert.Equal(status switch
        {
            404 => typeof(KeycloakNotFoundException),
            403 => typeof(KeycloakForbiddenException),
            409 => typeof(KeycloakConflictException),
            _ => typeof(KeycloakAdminException),
        }, ex?.GetType());
        Assert.Equal(status, ((KeycloakAdminException)ex!).StatusCode);
    }

    /// <summary>Everything readable off an exception, down its chain: message, <c>ToString()</c>, <c>Data</c>, public
    /// properties.</summary>
    private static string Reachable(Exception error)
    {
        var texts = new List<string>();
        for (Exception? e = error; e is not null; e = e.InnerException)
        {
            texts.Add(e.Message);
            texts.Add(e.ToString());
            foreach (DictionaryEntry entry in e.Data)
                texts.Add($"{entry.Key}={entry.Value}");
            texts.AddRange(e.GetType().GetProperties(BindingFlags.Public | BindingFlags.Instance)
                .Where(p => p.GetIndexParameters().Length == 0 && p.Name != nameof(Exception.TargetSite))
                .Select(p => $"{p.Name}={p.GetValue(e)}"));
        }
        return string.Join("\n", texts);
    }

    [Fact]
    public async Task A_password_the_policy_refuses_is_not_in_the_exception()
    {
        await using var admin = await BuildAsync();
        Answer(400, """{"error":"invalidPasswordMinLengthMessage","error_description":"Invalid password: minimum length 8."}""");

        var ex = await Assert.ThrowsAsync<KeycloakAdminException>(() => admin.Users.ResetPasswordAsync("u", Fake, false));

        Assert.Equal(400, ex.StatusCode);
        Assert.Contains(Fake, Sent().Body, StringComparison.Ordinal);   // premise: the password went out
        Assert.DoesNotContain(Fake, Reachable(ex), StringComparison.Ordinal);
    }

    /// <summary>A 200 the SDK cannot read — truncated JSON, or a label that is not JSON — holding the secret, on both calls
    /// that return one.</summary>
    [Theory]
    [InlineData(false, "application/json")]
    [InlineData(true, "application/json")]
    [InlineData(false, "text/plain")]
    [InlineData(true, "text/plain")]
    public async Task An_unreadable_secret_answer_does_not_reach_the_exception(bool regenerate, string contentType)
    {
        await using var admin = await BuildAsync();
        Answer(200, $$"""{"type":"secret","value":"{{Fake}}" """, contentType);

        var ex = await Assert.ThrowsAsync<KeycloakAdminException>(() =>
            regenerate ? admin.Clients.RegenerateSecretAsync("c") : admin.Clients.GetSecretAsync("c"));

        Assert.Equal("admin response body could not be decoded", ex.Message);
        Assert.DoesNotContain(Fake, Reachable(ex), StringComparison.Ordinal);
    }
}
