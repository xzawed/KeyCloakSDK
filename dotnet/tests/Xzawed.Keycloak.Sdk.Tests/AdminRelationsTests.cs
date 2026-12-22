using System.Text.Json;
using Keycloak.AuthServices.Sdk.Admin.Models;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// The seven relation methods — realm role mappings (<c>…/users/{id}/role-mappings/realm</c>: GET · POST · DELETE, the writes
/// carrying the roles as a JSON array) and group membership (<c>…/users/{id}/groups</c> GET with <c>first</c>/<c>max</c>,
/// <c>…/users/{id}/groups/{groupId}</c> PUT · DELETE without a body, <c>…/groups/{id}/members</c> GET with
/// <c>first</c>/<c>max</c>). Each test asserts the verb with the path; the path-segment rule (encoding · dot refusal) is
/// <see cref="AdminPathSegmentTests"/>' on the raw request target.
/// </summary>
[Trait("Category", "Unit")]
public sealed class AdminRelationsTests : IDisposable
{
    private readonly WireMockServer _mock = WireMockServer.Start();

    public void Dispose() => _mock.Dispose();

    private sealed class FixedToken : ITokenProvider
    {
        public Task<string> GetAccessTokenAsync(CancellationToken ct = default) => Task.FromResult("test-token");
    }

    private Task<AdminClient> BuildAsync()
    {
        var cfg = new KeycloakConfig { ServerUrl = _mock.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" }.Normalized();
        return AdminClient.CreateAsync(cfg, new FixedToken());
    }

    private void Answer(string path, string verb, int status, string? json = null)
    {
        var response = Response.Create().WithStatusCode(status);
        if (json is not null)
            response = response.WithHeader("Content-Type", "application/json").WithBody(json);
        _mock.Given(Request.Create().WithPath(path).UsingMethod(verb)).RespondWith(response);
    }

    private WireMock.Logging.ILogEntry Hit(string path) =>
        Assert.Single(_mock.LogEntries, e => e.RequestMessage?.Path == path);

    private static RoleRepresentation[] TwoRoles() =>
        [new RoleRepresentation { Id = "r-1", Name = "reader" }, new RoleRepresentation { Id = "r-2", Name = "writer" }];

    [Fact]
    public async Task RealmRolesAsync_gets_the_direct_realm_mappings()
    {
        await using var admin = await BuildAsync();
        Answer("/admin/realms/r/users/u-1/role-mappings/realm", "GET", 200, """[{"id":"r-1","name":"reader"}]""");

        var roles = await admin.Users.RealmRolesAsync("u-1");

        Assert.Equal("reader", Assert.Single(roles).Name);
        Assert.Equal("GET", Hit("/admin/realms/r/users/u-1/role-mappings/realm").RequestMessage!.Method, ignoreCase: true);
    }

    [Theory]
    [InlineData("POST")]
    [InlineData("DELETE")]
    public async Task Role_mapping_writes_send_the_representations_as_a_json_array(string verb)
    {
        await using var admin = await BuildAsync();
        Answer("/admin/realms/r/users/u-1/role-mappings/realm", verb, 204);

        if (verb == "POST")
            await admin.Users.AddRealmRolesAsync("u-1", TwoRoles());
        else
            await admin.Users.RemoveRealmRolesAsync("u-1", TwoRoles());

        var sent = Hit("/admin/realms/r/users/u-1/role-mappings/realm").RequestMessage!;
        Assert.Equal(verb, sent.Method, ignoreCase: true);
        using var body = JsonDocument.Parse(sent.Body!);
        Assert.Equal(JsonValueKind.Array, body.RootElement.ValueKind);
        Assert.Equal(new (string?, string?)[] { ("r-1", "reader"), ("r-2", "writer") },
            body.RootElement.EnumerateArray().Select(r => (r.GetProperty("id").GetString(), r.GetProperty("name").GetString())));
    }

    [Fact]
    public async Task GroupsAsync_puts_the_callers_page_on_the_wire()
    {
        await using var admin = await BuildAsync();
        Answer("/admin/realms/r/users/u-1/groups", "GET", 200, """[{"id":"g-1","name":"team"}]""");

        var groups = await admin.Users.GroupsAsync("u-1", first: 10, max: 5);

        Assert.Equal("g-1", Assert.Single(groups).Id);
        var sent = Hit("/admin/realms/r/users/u-1/groups").RequestMessage!;
        Assert.Equal("GET", sent.Method, ignoreCase: true);
        Assert.Equal("10", Assert.Single(sent.Query!["first"]));
        Assert.Equal("5", Assert.Single(sent.Query!["max"]));
    }

    [Fact]
    public async Task GroupsAsync_defaults_to_the_first_hundred()
    {
        await using var admin = await BuildAsync();
        Answer("/admin/realms/r/users/u-1/groups", "GET", 200, "[]");

        Assert.Empty(await admin.Users.GroupsAsync("u-1"));

        var sent = Hit("/admin/realms/r/users/u-1/groups").RequestMessage!;
        Assert.Equal("0", Assert.Single(sent.Query!["first"]));
        Assert.Equal("100", Assert.Single(sent.Query!["max"]));
    }

    [Theory]
    [InlineData("PUT")]
    [InlineData("DELETE")]
    public async Task Membership_writes_address_the_user_and_the_group_without_a_body(string verb)
    {
        await using var admin = await BuildAsync();
        Answer("/admin/realms/r/users/u-1/groups/g-1", verb, 204);

        if (verb == "PUT")
            await admin.Users.JoinGroupAsync("u-1", "g-1");
        else
            await admin.Users.LeaveGroupAsync("u-1", "g-1");

        var sent = Hit("/admin/realms/r/users/u-1/groups/g-1").RequestMessage!;
        Assert.Equal(verb, sent.Method, ignoreCase: true);
        Assert.True(string.IsNullOrEmpty(sent.Body), $"a membership {verb} carries no body — got \"{sent.Body}\"");
    }

    [Fact]
    public async Task MembersAsync_puts_the_callers_page_on_the_wire()
    {
        await using var admin = await BuildAsync();
        Answer("/admin/realms/r/groups/g-1/members", "GET", 200, """[{"id":"u-1","username":"ada"}]""");

        var members = await admin.Groups.MembersAsync("g-1", first: 3, max: 7);

        Assert.Equal("ada", Assert.Single(members).Username);
        var sent = Hit("/admin/realms/r/groups/g-1/members").RequestMessage!;
        Assert.Equal("GET", sent.Method, ignoreCase: true);
        Assert.Equal("3", Assert.Single(sent.Query!["first"]));
        Assert.Equal("7", Assert.Single(sent.Query!["max"]));
    }

    [Fact]
    public async Task MembersAsync_defaults_to_the_first_hundred()
    {
        await using var admin = await BuildAsync();
        Answer("/admin/realms/r/groups/g-1/members", "GET", 200, "[]");

        Assert.Empty(await admin.Groups.MembersAsync("g-1"));

        var sent = Hit("/admin/realms/r/groups/g-1/members").RequestMessage!;
        Assert.Equal("0", Assert.Single(sent.Query!["first"]));
        Assert.Equal("100", Assert.Single(sent.Query!["max"]));
    }

    /// <summary>The seven calls, by name, against ids nothing answers.</summary>
    private static readonly Dictionary<string, Func<AdminClient, Task>> Seven = new()
    {
        ["Users.RealmRolesAsync"] = a => a.Users.RealmRolesAsync("u-1"),
        ["Users.AddRealmRolesAsync"] = a => a.Users.AddRealmRolesAsync("u-1", TwoRoles()),
        ["Users.RemoveRealmRolesAsync"] = a => a.Users.RemoveRealmRolesAsync("u-1", TwoRoles()),
        ["Users.GroupsAsync"] = a => a.Users.GroupsAsync("u-1"),
        ["Users.JoinGroupAsync"] = a => a.Users.JoinGroupAsync("u-1", "g-1"),
        ["Users.LeaveGroupAsync"] = a => a.Users.LeaveGroupAsync("u-1", "g-1"),
        ["Groups.MembersAsync"] = a => a.Groups.MembersAsync("g-1"),
    };

    public static IEnumerable<object[]> SevenNames => Seven.Keys.Select(k => new object[] { k });

    [Theory]
    [MemberData(nameof(SevenNames))]
    public async Task A_404_is_NotFound(string method)
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().UsingAnyMethod()).RespondWith(Response.Create().WithStatusCode(404));

        await Assert.ThrowsAsync<KeycloakNotFoundException>(() => Seven[method](admin));
    }

    [Theory]
    [MemberData(nameof(SevenNames))]
    public async Task A_403_is_Forbidden(string method)
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().UsingAnyMethod()).RespondWith(Response.Create().WithStatusCode(403));

        await Assert.ThrowsAsync<KeycloakForbiddenException>(() => Seven[method](admin));
    }

    [Fact]
    public async Task Null_roles_are_refused_before_any_request()
    {
        await using var admin = await BuildAsync();

        await Assert.ThrowsAsync<ArgumentNullException>(() => admin.Users.AddRealmRolesAsync("u-1", null!));
        await Assert.ThrowsAsync<ArgumentNullException>(() => admin.Users.RemoveRealmRolesAsync("u-1", null!));
        Assert.Empty(_mock.LogEntries);
    }
}
