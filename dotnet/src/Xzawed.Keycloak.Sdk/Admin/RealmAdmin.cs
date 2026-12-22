namespace Xzawed.Keycloak.Admin;

/// <summary>The realm-bound part of the admin facade for a realm other than the configured one — see
/// <see cref="AdminClient.ForRealm"/>, the only way to get one. The realm collection
/// (<see cref="AdminClient.Realms"/>), <see cref="AdminClient.Raw"/> and disposal are not realm-bound and stay on
/// <see cref="AdminClient"/>.</summary>
public sealed class RealmAdmin
{
    public UsersResource Users { get; }
    public ClientsResource Clients { get; }
    public RolesResource Roles { get; }
    public GroupsResource Groups { get; }

    /// <summary>The four resources of <paramref name="realm"/> on <paramref name="client"/> — the configured realm's too.
    /// Every path carries the realm as the auth lane's issuer segment (<see cref="OidcEndpoints.IssuerSegment"/>), so both
    /// lanes name one realm. Sent raw, a name like <c>%2e%2e</c> was decoded and folded as a dot segment by the client
    /// (Keycloak 26.6: <c>GET /admin/users</c> → 405). Neither the typed client nor <see cref="Uri"/> escapes it again:
    /// <c>my realm</c> goes out as <c>my%20realm</c> (<c>AdminSelfGrantRealmTests</c>).</summary>
    internal RealmAdmin(AdminClient client, string realm)
    {
        var segment = OidcEndpoints.IssuerSegment(realm);
        Users = new UsersResource(client, segment);
        Clients = new ClientsResource(client, segment);
        Roles = new RolesResource(client, segment);
        Groups = new GroupsResource(client, segment);
    }
}
