using System.Net.Http.Json;
using System.Text.Json;
using Keycloak.AuthServices.Sdk.Admin.Models;

namespace Xzawed.Keycloak.Admin;

/// <summary>Realm roles — raw REST, addressed by NAME (API deviation vs id-addressed users/clients/groups).</summary>
public sealed class RolesResource
{
    private readonly AdminClient _a;
    private readonly string _realm;   // the realm's path segment, already encoded (RealmAdmin)

    internal RolesResource(AdminClient a, string realmSegment)
    {
        _a = a;
        _realm = realmSegment;
    }

    public async Task CreateAsync(RoleRepresentation role, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Post, $"admin/realms/{_realm}/roles")
        { Content = JsonContent.Create(role) };
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }

    /// <summary>The name is one path segment; <c>"."</c> and <c>".."</c> are refused (<see cref="AdminPathSegment"/>) — as in
    /// every method below that takes one.</summary>
    public async Task<RoleRepresentation> GetAsync(string name, CancellationToken ct = default)
        => await _a.GetJsonAsync<RoleRepresentation>(JsonTokenType.StartObject,
            $"admin/realms/{_realm}/roles/{AdminPathSegment.EncodeNonNull(name)}", ct).ConfigureAwait(false);

    public async Task<IReadOnlyList<RoleRepresentation>> ListAsync(CancellationToken ct = default)
        => await _a.GetJsonAsync<List<RoleRepresentation>>(JsonTokenType.StartArray, $"admin/realms/{_realm}/roles", ct).ConfigureAwait(false);

    /// <summary>Update a realm role, addressed by its CURRENT name (rename by giving the new name in <paramref name="role"/>).</summary>
    public async Task UpdateAsync(string name, RoleRepresentation role, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Put, $"admin/realms/{_realm}/roles/{AdminPathSegment.EncodeNonNull(name)}")
        { Content = JsonContent.Create(role) };
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }

    public async Task DeleteAsync(string name, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Delete, $"admin/realms/{_realm}/roles/{AdminPathSegment.EncodeNonNull(name)}");
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }
}
