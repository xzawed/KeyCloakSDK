using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// X-04 — <see cref="UsersResource.FindByUsernameAsync"/> is the exact lookup (Rust <c>find_user_by_username</c>):
/// <c>GET …/users</c> with exact=true, first=0, max=2, username=&lt;u&gt; through the typed client; no user → null, one → that user, two → the
/// conflict error, never the first of them.
/// </summary>
[Trait("Category", "Unit")]
public sealed class UsersFindByUsernameTests : IDisposable
{
    private const string UsersPath = "/admin/realms/r/users";
    private readonly WireMockServer _kc = WireMockServer.Start();

    public UsersFindByUsernameTests()
    {
        _kc.Given(Request.Create().WithPath("/realms/r/protocol/openid-connect/token").UsingPost())
           .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
               .WithBody("""{"access_token":"tok","token_type":"Bearer","expires_in":300}"""));
    }

    public void Dispose() => _kc.Dispose();

    private void AnswerUsers(int status, string body) =>
        _kc.Given(Request.Create().WithPath(UsersPath).UsingGet())
           .RespondWith(Response.Create().WithStatusCode(status).WithHeader("Content-Type", "application/json").WithBody(body));

    private async Task<T> WithAdminAsync<T>(Func<AdminClient, Task<T>> run)
    {
        using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = _kc.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" });
        return await run(await kc.AdminAsync());
    }

    private IReadOnlyDictionary<string, string> SentQuery()
    {
        var entry = Assert.Single(_kc.LogEntries, e => e.RequestMessage?.Path == UsersPath);
        return entry.RequestMessage!.Query!.ToDictionary(kv => kv.Key, kv => string.Join(",", kv.Value));
    }

    [Fact]
    public async Task Find_by_username_sends_the_exact_query()
    {
        AnswerUsers(200, "[]");
        await WithAdminAsync(a => a.Users.FindByUsernameAsync("al ice+%"));

        var query = SentQuery();
        Assert.Equal(new Dictionary<string, string>
        {
            ["exact"] = "True",
            ["first"] = "0",
            ["max"] = "2",
            ["username"] = "al ice+%",
        }, query);
        // The query exactly as the typed client (Keycloak.AuthServices) writes it — exact=True, capitalised. Keycloak binds
        // `exact` as a JAX-RS Boolean query parameter, which RESTEasy converts with Boolean.valueOf (case-insensitive), so
        // True reads as true. The live check is integration/E2ETests.cs: the name finds the user, a prefix of it finds no one.
        var raw = Assert.Single(_kc.LogEntries, e => e.RequestMessage?.Path == UsersPath).RequestMessage!.RawQuery;
        Assert.Equal("?exact=True&first=0&max=2&username=al%20ice%2B%25", raw);
    }

    [Fact]
    public async Task Find_by_username_null_is_refused_before_any_request()
    {
        AnswerUsers(200, "[]");
        await Assert.ThrowsAsync<ArgumentNullException>(() => WithAdminAsync(a => a.Users.FindByUsernameAsync(null!)));
        Assert.DoesNotContain(_kc.LogEntries, e => e.RequestMessage?.Path == UsersPath);
    }

    [Fact]
    public async Task Find_by_username_absent_is_null()
    {
        AnswerUsers(200, "[]");
        Assert.Null(await WithAdminAsync(a => a.Users.FindByUsernameAsync("alice")));
    }

    [Fact]
    public async Task Find_by_username_one_is_that_user()
    {
        AnswerUsers(200, """[{"id":"u1","username":"alice"}]""");
        var user = await WithAdminAsync(a => a.Users.FindByUsernameAsync("alice"));
        Assert.NotNull(user);
        Assert.Equal("u1", user!.Id);
        Assert.Equal("alice", user.Username);
    }

    [Fact]
    public async Task Find_by_username_two_is_a_conflict_never_the_first()
    {
        AnswerUsers(200, """[{"id":"u1","username":"alice"},{"id":"u2","username":"alice"}]""");
        var error = await Assert.ThrowsAsync<KeycloakConflictException>(
            () => WithAdminAsync(a => a.Users.FindByUsernameAsync("alice")));
        Assert.Equal(409, error.StatusCode);
        Assert.Equal("more than one user matches the username exactly", error.Message);
        Assert.DoesNotContain("alice", error.Message, StringComparison.Ordinal);
    }

    // The same error boundary as SearchAsync — both go through the typed client: the same SDK class, status and message.
    [Theory]
    [InlineData(403, """{"error":"forbidden"}""")]
    [InlineData(400, """{"error":"invalid_request","error_description":"bad query"}""")]
    [InlineData(404, """{"errorMessage":"Realm not found."}""")]
    [InlineData(500, "upstream down")]
    public async Task Find_by_username_error_status_maps_like_search(int status, string body)
    {
        AnswerUsers(status, body);
        var find = await Record.ExceptionAsync(() => WithAdminAsync(a => a.Users.FindByUsernameAsync("alice")));
        var search = await Record.ExceptionAsync(() => WithAdminAsync(a => a.Users.SearchAsync("alice")));
        Assert.IsAssignableFrom<KeycloakAdminException>(find);
        Assert.Equal(search!.GetType(), find!.GetType());
        Assert.Equal(((KeycloakAdminException)search).StatusCode, ((KeycloakAdminException)find).StatusCode);
        Assert.Equal(search.Message, find.Message);
    }

    // A 2xx body that is not a JSON array of objects is the facade read's not-json error, as for SearchAsync.
    [Fact]
    public async Task Find_by_username_non_array_body_fails_like_search()
    {
        AnswerUsers(200, """{"id":"u1"}""");
        var find = await Record.ExceptionAsync(() => WithAdminAsync(a => a.Users.FindByUsernameAsync("alice")));
        var search = await Record.ExceptionAsync(() => WithAdminAsync(a => a.Users.SearchAsync("alice")));
        Assert.IsAssignableFrom<KeycloakAdminException>(find);
        Assert.Equal(search!.GetType(), find!.GetType());
        Assert.Equal(search.Message, find.Message);
    }
}
