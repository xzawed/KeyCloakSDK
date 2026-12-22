using Keycloak.AuthServices.Sdk.Admin.Models;
using Xunit;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// The admin lane names the CONFIGURED realm the way the auth lane does (<see cref="OidcEndpoints.IssuerSegment"/>): its
/// own token request goes to the auth lane's token URL, and every admin request on the configured realm carries that same
/// segment, once — <c>%2e%2e</c> → <c>/admin/realms/%252e%252e/…</c>, <c>my realm</c> → <c>/admin/realms/my%20realm/…</c>,
/// <c>s'</c> → <c>/admin/realms/s'/…</c>. Sent raw, <c>%2e%2e</c> was decoded and folded as a dot segment by the client
/// (measured on Keycloak 26.6: <c>GET /admin/users?first=0&amp;max=5</c> → 405). The comparison is the RAW request target
/// (<see cref="KeepAliveIdp.Req.Target"/>); the stub answers each path differently and 404s anything else.
/// </summary>
[Trait("Category", "Unit")]
public sealed class AdminSelfGrantRealmTests
{
    public static TheoryData<string, string> Realms => new()
    {
        { "%2e%2e", "%252e%252e" },
        { "my realm", "my%20realm" },
        { "s'", "s'" },
    };

    /// <summary>Token endpoint under the segment, the configured realm's admin collections and their items; else 404.</summary>
    internal static KeepAliveIdp.Resp Answer(string segment, KeepAliveIdp.Req req)
    {
        var admin = $"/admin/realms/{segment}/";
        if (req.Method == "POST" && req.Target == $"/realms/{segment}/protocol/openid-connect/token")
            return KeepAliveIdp.Resp.Json("""{"access_token":"AT","token_type":"Bearer","expires_in":300}""");
        if (!req.Path.StartsWith(admin, StringComparison.Ordinal))
            return KeepAliveIdp.Resp.Empty(404);
        var rest = req.Path[admin.Length..];
        return req.Method switch
        {
            "GET" when !rest.Contains('/') || rest.EndsWith("/role-mappings/realm", StringComparison.Ordinal)
                || rest.EndsWith("/groups", StringComparison.Ordinal) || rest.EndsWith("/members", StringComparison.Ordinal)
                || rest.EndsWith("/roles", StringComparison.Ordinal) || rest.Contains("/role-mappings/clients/", StringComparison.Ordinal)
                || rest.EndsWith("/credentials", StringComparison.Ordinal) || rest.EndsWith("/sessions", StringComparison.Ordinal) => KeepAliveIdp.Resp.Json("[]"),
            "GET" => KeepAliveIdp.Resp.Json("{}"),
            "POST" when rest.EndsWith("/client-secret", StringComparison.Ordinal) => KeepAliveIdp.Resp.Json("{}"),
            "POST" => KeepAliveIdp.Resp.Empty(201, $"Location: http://keycloak.test{req.Path}/id1\r\n"),
            _ => KeepAliveIdp.Resp.Empty(204),
        };
    }

    /// <summary>The facade's own path: its client-credentials grant, then a users search.</summary>
    [Theory]
    [MemberData(nameof(Realms))]
    public async Task AdminSelfGrantRealm_grant_and_users_search_request_targets(string realm, string segment)
    {
        using var idp = new KeepAliveIdp(req => Answer(segment, req));
        await using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = idp.Url, Realm = realm, ClientId = "c", ClientSecret = "s" });

        var admin = await kc.AdminAsync();
        await admin.Users.SearchAsync(null, 0, 5);

        Assert.Equal(
            new[] { $"POST /realms/{segment}/protocol/openid-connect/token", $"GET /admin/realms/{segment}/users?first=0&max=5" },
            idp.Seen.Select(r => $"{r.Method} {r.Target}").ToArray());
        Assert.Equal(realm, admin.Realm);   // the public property stays the configured realm name
    }

    /// <summary>The four realm-bound resources — of an <see cref="AdminClient"/>, or of a <see cref="RealmAdmin"/>
    /// (<see cref="AdminForRealmTests"/>).</summary>
    internal sealed record RealmBound(UsersResource Users, ClientsResource Clients, RolesResource Roles, GroupsResource Groups);

    /// <summary>Every facade method that names the configured realm, with the path after <c>/admin/realms/{segment}</c>.</summary>
    internal static readonly (string Name, string Want, Func<RealmBound, Task> Run)[] Methods =
    {
        ("Users.CreateAsync", "POST /users", a => a.Users.CreateAsync(new UserRepresentation { Username = "u" })),
        ("Users.GetAsync", "GET /users/u1", a => a.Users.GetAsync("u1")),
        ("Users.SearchAsync", "GET /users?first=0&max=5", a => a.Users.SearchAsync(null, 0, 5)),
        ("Users.FindByUsernameAsync", "GET /users?exact=True&first=0&max=2&username=u", a => a.Users.FindByUsernameAsync("u")),
        ("Users.UpdateAsync", "PUT /users/u1", a => a.Users.UpdateAsync("u1", new UserRepresentation())),
        ("Users.DeleteAsync", "DELETE /users/u1", a => a.Users.DeleteAsync("u1")),
        ("Groups.CreateAsync", "POST /groups", a => a.Groups.CreateAsync(new GroupRepresentation { Name = "g" })),
        ("Groups.GetAsync", "GET /groups/g1", a => a.Groups.GetAsync("g1")),
        ("Groups.ListAsync", "GET /groups?first=0&max=5", a => a.Groups.ListAsync(0, 5)),
        ("Groups.UpdateAsync", "PUT /groups/g1", a => a.Groups.UpdateAsync("g1", new GroupRepresentation())),
        ("Groups.DeleteAsync", "DELETE /groups/g1", a => a.Groups.DeleteAsync("g1")),
        ("Clients.CreateAsync", "POST /clients", a => a.Clients.CreateAsync(new ClientRepresentation { ClientId = "c" })),
        ("Clients.GetAsync", "GET /clients/c1", a => a.Clients.GetAsync("c1")),
        ("Clients.FindByClientIdAsync", "GET /clients?clientId=c", a => a.Clients.FindByClientIdAsync("c")),
        ("Clients.UpdateAsync", "PUT /clients/c1", a => a.Clients.UpdateAsync("c1", new ClientRepresentation())),
        ("Clients.DeleteAsync", "DELETE /clients/c1", a => a.Clients.DeleteAsync("c1")),
        ("Roles.CreateAsync", "POST /roles", a => a.Roles.CreateAsync(new RoleRepresentation { Name = "r" })),
        ("Roles.GetAsync", "GET /roles/r1", a => a.Roles.GetAsync("r1")),
        ("Roles.ListAsync", "GET /roles", a => a.Roles.ListAsync()),
        ("Roles.UpdateAsync", "PUT /roles/r1", a => a.Roles.UpdateAsync("r1", new RoleRepresentation())),
        ("Roles.DeleteAsync", "DELETE /roles/r1", a => a.Roles.DeleteAsync("r1")),
        ("Users.RealmRolesAsync", "GET /users/u1/role-mappings/realm", a => a.Users.RealmRolesAsync("u1")),
        ("Users.AddRealmRolesAsync", "POST /users/u1/role-mappings/realm", a => a.Users.AddRealmRolesAsync("u1", new[] { new RoleRepresentation { Name = "r" } })),
        ("Users.RemoveRealmRolesAsync", "DELETE /users/u1/role-mappings/realm", a => a.Users.RemoveRealmRolesAsync("u1", new[] { new RoleRepresentation { Name = "r" } })),
        ("Users.GroupsAsync", "GET /users/u1/groups?first=0&max=5", a => a.Users.GroupsAsync("u1", 0, 5)),
        ("Users.JoinGroupAsync", "PUT /users/u1/groups/g1", a => a.Users.JoinGroupAsync("u1", "g1")),
        ("Users.LeaveGroupAsync", "DELETE /users/u1/groups/g1", a => a.Users.LeaveGroupAsync("u1", "g1")),
        ("Groups.MembersAsync", "GET /groups/g1/members?first=0&max=5", a => a.Groups.MembersAsync("g1", 0, 5)),
        ("Clients.RolesAsync", "GET /clients/c1/roles", a => a.Clients.RolesAsync("c1")),
        ("Clients.GetRoleAsync", "GET /clients/c1/roles/n", a => a.Clients.GetRoleAsync("c1", "n")),
        ("Clients.CreateRoleAsync", "POST /clients/c1/roles", a => a.Clients.CreateRoleAsync("c1", new RoleRepresentation { Name = "n" })),
        ("Clients.UpdateRoleAsync", "PUT /clients/c1/roles/n", a => a.Clients.UpdateRoleAsync("c1", "n", new RoleRepresentation { Name = "n" })),
        ("Clients.DeleteRoleAsync", "DELETE /clients/c1/roles/n", a => a.Clients.DeleteRoleAsync("c1", "n")),
        ("Clients.GetSecretAsync", "GET /clients/c1/client-secret", a => a.Clients.GetSecretAsync("c1")),
        ("Clients.RegenerateSecretAsync", "POST /clients/c1/client-secret", a => a.Clients.RegenerateSecretAsync("c1")),
        ("Users.ClientRolesAsync", "GET /users/u1/role-mappings/clients/c1", a => a.Users.ClientRolesAsync("u1", "c1")),
        ("Users.AddClientRolesAsync", "POST /users/u1/role-mappings/clients/c1", a => a.Users.AddClientRolesAsync("u1", "c1", new[] { new RoleRepresentation { Name = "r" } })),
        ("Users.RemoveClientRolesAsync", "DELETE /users/u1/role-mappings/clients/c1", a => a.Users.RemoveClientRolesAsync("u1", "c1", new[] { new RoleRepresentation { Name = "r" } })),
        ("Users.ResetPasswordAsync", "PUT /users/u1/reset-password", a => a.Users.ResetPasswordAsync("u1", "p", true)),
        ("Users.CredentialsAsync", "GET /users/u1/credentials", a => a.Users.CredentialsAsync("u1")),
        ("Users.DeleteCredentialAsync", "DELETE /users/u1/credentials/k1", a => a.Users.DeleteCredentialAsync("u1", "k1")),
        ("Users.SessionsAsync", "GET /users/u1/sessions", a => a.Users.SessionsAsync("u1")),
        ("Users.LogoutAsync", "POST /users/u1/logout", a => a.Users.LogoutAsync("u1")),
    };

    public static IEnumerable<object[]> MethodCells =>
        Methods.SelectMany(m => new[] { ("%2e%2e", "%252e%252e"), ("my realm", "my%20realm"), ("s'", "s'") }
            .Select(r => new object[] { m.Name, r.Item1, r.Item2 }));

    /// <summary>An admin client over an injected token provider: no grant, so every request is the method's own.</summary>
    [Theory]
    [MemberData(nameof(MethodCells))]
    public async Task AdminSelfGrantRealm_every_configured_realm_method_sends_the_segment_once(string method, string realm, string segment)
    {
        using var idp = new KeepAliveIdp(req => Answer(segment, req));
        await using var admin = await AdminClient.CreateAsync(
            new KeycloakConfig { ServerUrl = idp.Url, Realm = realm, ClientId = "c", ClientSecret = "s" }.Normalized(),
            new AdminResponseBodyTests.Fixed());
        var m = Methods.Single(x => x.Name == method);

        var ex = await Record.ExceptionAsync(() => m.Run(new(admin.Users, admin.Clients, admin.Roles, admin.Groups)));

        var verb = m.Want.Split(' ')[0];
        var want = $"{verb} /admin/realms/{segment}{m.Want[(verb.Length + 1)..]}";
        var sent = idp.Seen.Select(r => $"{r.Method} {r.Target}").ToArray();
        Assert.True(ex is null && sent.Length == 1 && sent[0] == want,
            $"[{method} realm \"{realm}\"] want exactly \"{want}\" and no exception — got sent [{string.Join(", ", sent)}], "
            + $"{ex?.GetType().FullName ?? "no exception"} \"{ex?.Message}\"");
    }
}
