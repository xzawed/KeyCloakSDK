using System.Net;
using System.Reflection;
using Keycloak.AuthServices.Sdk.Admin.Models;
using Xunit;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// <see cref="AdminClient.ForRealm"/> — the four realm-bound resources for another realm. Every request, typed or raw,
/// carries that realm in its path, encoded once, and the bearer granted in the configured realm. The comparison is the raw
/// request target (<see cref="KeepAliveIdp.Req.Target"/>).
/// </summary>
[Trait("Category", "Unit")]
public sealed class AdminForRealmTests
{
    private const string Other = "my realm/é";
    private const string Segment = "my%20realm%2F%C3%A9";
    private const string TokenPath = "/realms/r/protocol/openid-connect/token";

    /// <summary>Grants <c>tok1</c>, <c>tok2</c>, … in realm <c>r</c>; <paramref name="admin"/> answers the rest.</summary>
    private static KeepAliveIdp Idp(Func<KeepAliveIdp.Req, KeepAliveIdp.Resp> admin)
    {
        var grants = 0;
        return new KeepAliveIdp(req => req.Target == TokenPath
            ? KeepAliveIdp.Resp.Json($$"""{"access_token":"tok{{Interlocked.Increment(ref grants)}}","token_type":"Bearer","expires_in":300}""")
            : admin(req));
    }

    /// <summary>A user whose id is the realm segment it was asked of.</summary>
    private static KeepAliveIdp.Resp User(KeepAliveIdp.Req req) =>
        KeepAliveIdp.Resp.Json($$"""{"id":"{{req.Path.Split('/')[3]}}"}""");

    private static KeycloakConfig Config(KeepAliveIdp idp) =>
        new() { ServerUrl = idp.Url, Realm = "r", ClientId = "c", ClientSecret = "s" };

    private static string Line(KeepAliveIdp.Req r) =>
        $"{r.Method} {r.Target} {r.Headers.FirstOrDefault(h => h.Key.Equals("Authorization", StringComparison.OrdinalIgnoreCase)).Value}";

    private static string[] AdminRequests(KeepAliveIdp idp) => idp.Seen.Where(r => r.Target != TokenPath).Select(Line).ToArray();

    private static int Grants(KeepAliveIdp idp) => idp.Seen.Count(r => r.Target == TokenPath);

    /// <summary>The table names every public method of the four resources — a new one must get a row.</summary>
    [Fact]
    public void The_table_covers_every_method_of_the_four_resources()
    {
        var declared = typeof(RealmAdmin).GetProperties()
            .SelectMany(p => p.PropertyType
                .GetMethods(BindingFlags.Public | BindingFlags.Instance | BindingFlags.DeclaredOnly)
                .Select(m => $"{p.Name}.{m.Name}"))
            .Order(StringComparer.Ordinal);
        Assert.Equal(declared, AdminSelfGrantRealmTests.Methods.Select(m => m.Name).Order(StringComparer.Ordinal));
    }

    /// <summary>Every method through one view of one client: exactly one request each, to the other realm's path, with the
    /// token of the one grant made in the configured realm. The client's own next call still goes to its realm.</summary>
    [Fact]
    public async Task Every_method_sends_the_other_realm_with_the_configured_realms_token()
    {
        using var idp = Idp(req => req.Path.StartsWith("/admin/realms/r/", StringComparison.Ordinal)
            ? User(req)
            : AdminSelfGrantRealmTests.Answer(Segment, req));
        await using var kc = KeycloakClient.Create(Config(idp));
        var admin = await kc.AdminAsync();
        var view = admin.ForRealm(Other);
        var four = new AdminSelfGrantRealmTests.RealmBound(view.Users, view.Clients, view.Roles, view.Groups);

        var wrong = new List<string>();
        foreach (var (name, want, run) in AdminSelfGrantRealmTests.Methods)
        {
            var before = AdminRequests(idp).Length;
            var ex = await Record.ExceptionAsync(() => run(four));
            var sent = AdminRequests(idp)[before..];
            var verb = want.Split(' ')[0];
            var line = $"{verb} /admin/realms/{Segment}{want[(verb.Length + 1)..]} Bearer tok1";
            if (ex is not null || sent.Length != 1 || sent[0] != line)
                wrong.Add($"{name}: want \"{line}\", sent [{string.Join(", ", sent)}], {ex?.GetType().Name} {ex?.Message}");
        }
        Assert.True(wrong.Count == 0, string.Join("\n", wrong));

        await admin.Users.GetAsync("u1");
        Assert.Equal("GET /admin/realms/r/users/u1 Bearer tok1", AdminRequests(idp)[^1]);
        Assert.Equal(1, Grants(idp));
    }

    /// <summary>A created id comes from the <c>Location</c> in the other realm's own collection — typed and raw.</summary>
    [Fact]
    public async Task A_create_returns_the_id_from_the_other_realms_collection()
    {
        using var idp = Idp(req => AdminSelfGrantRealmTests.Answer(Segment, req));
        await using var kc = KeycloakClient.Create(Config(idp));
        var view = (await kc.AdminAsync()).ForRealm(Other);

        Assert.Equal("id1", await view.Users.CreateAsync(new UserRepresentation { Username = "u" }));
        Assert.Equal("id1", await view.Clients.CreateAsync(new ClientRepresentation { ClientId = "c" }));
        Assert.Equal("id1", await view.Groups.CreateAsync(new GroupRepresentation { Name = "g" }));
    }

    /// <summary>A name the config refuses is refused the same way — class and message — and nothing is sent.</summary>
    [Fact]
    public async Task Names_the_config_refuses_are_refused_the_same_way()
    {
        using var idp = Idp(User);
        await using var kc = KeycloakClient.Create(Config(idp));
        var admin = await kc.AdminAsync();

        foreach (var name in new[] { null!, "", " ", "\t\n", ".", "..", "a" + (char)0xD800 })
        {
            var config = Assert.Throws<KeycloakConfigException>(() => (Config(idp) with { Realm = name }).Normalized());
            Assert.Equal(config.Message, Assert.Throws<KeycloakConfigException>(() => admin.ForRealm(name)).Message);
        }
        foreach (var name in new[] { "...", "%2e%2e", "r" })
            Assert.NotNull(admin.ForRealm(name));
        Assert.Empty(AdminRequests(idp));
        Assert.Equal(1, Grants(idp));
    }

    /// <summary>Two views and the client at once: every answer comes from the realm it was asked of, on one grant.</summary>
    [Fact]
    public async Task Concurrent_realms_do_not_mix()
    {
        using var idp = Idp(User);
        await using var kc = KeycloakClient.Create(Config(idp));
        var admin = await kc.AdminAsync();
        var users = new[] { ("r", admin.Users), ("one", admin.ForRealm("one").Users), ("two", admin.ForRealm("two").Users) };

        await Task.WhenAll(Enumerable.Range(0, 60).Select(i => Task.Run(async () =>
        {
            var (realm, resource) = users[i % users.Length];
            Assert.Equal(realm, (await resource.GetAsync("u1")).Id);
        })));

        Assert.Equal((60, 1), (AdminRequests(idp).Length, Grants(idp)));
    }

    /// <summary>A 401 through a view — typed or raw — drops the shared token: the client's own next call grants anew.</summary>
    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task A_401_through_a_view_invalidates_the_shared_token(bool typed)
    {
        using var idp = Idp(req => Line(req).EndsWith(" Bearer tok1", StringComparison.Ordinal)
            ? KeepAliveIdp.Resp.Empty((int)HttpStatusCode.Unauthorized)
            : User(req));
        await using var kc = KeycloakClient.Create(Config(idp));
        var admin = await kc.AdminAsync();
        var view = admin.ForRealm("other");

        var ex = await Assert.ThrowsAsync<KeycloakAdminException>(
            () => typed ? view.Users.GetAsync("u1") : (Task)view.Clients.GetAsync("u1"));
        Assert.Equal(401, ex.StatusCode);

        await admin.Users.GetAsync("u1");
        Assert.Equal("GET /admin/realms/r/users/u1 Bearer tok2", AdminRequests(idp)[^1]);
        Assert.Equal(2, Grants(idp));
    }

    /// <summary>Disposing the client ends its views; the view has nothing of its own to dispose.</summary>
    [Fact]
    public async Task Disposing_the_client_ends_its_views()
    {
        using var idp = Idp(User);
        await using var kc = KeycloakClient.Create(Config(idp));
        var admin = await kc.AdminAsync();
        var view = admin.ForRealm("other");
        admin.Dispose();

        await Assert.ThrowsAsync<ObjectDisposedException>(() => view.Users.GetAsync("u1"));
    }
}
