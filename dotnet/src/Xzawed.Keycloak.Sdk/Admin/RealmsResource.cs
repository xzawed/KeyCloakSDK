using System.Text.Json;
using Keycloak.AuthServices.Sdk.Admin.Models;

namespace Xzawed.Keycloak.Admin;

/// <summary>Realm resource — NOT realm-scoped; the realm name is the argument. get is typed; create/delete are raw.</summary>
public sealed class RealmsResource
{
    private readonly AdminClient _a;
    internal RealmsResource(AdminClient a) => _a = a;

    public async Task CreateAsync(RealmRepresentation realm, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Post, "admin/realms")
        { Content = System.Net.Http.Json.JsonContent.Create(realm) };
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }

    /// <summary>The realm name is one path segment; <c>"."</c> and <c>".."</c> are refused (<see cref="AdminPathSegment"/>) —
    /// as in every method below that takes one.</summary>
    public Task<RealmRepresentation> GetAsync(string realmName, CancellationToken ct = default)
        => _a.CallTypedAsync(JsonTokenType.StartObject, c => c.GetRealmAsync(AdminPathSegment.Encode(realmName), ct));

    /// <summary>List every realm visible to the caller. Requires a master-realm-scoped account in practice.</summary>
    public async Task<IReadOnlyList<RealmRepresentation>> ListAsync(CancellationToken ct = default)
        => await _a.GetJsonAsync<List<RealmRepresentation>>(JsonTokenType.StartArray, "admin/realms", ct).ConfigureAwait(false);

    /// <summary>Update a realm, addressed by its CURRENT name.</summary>
    public async Task UpdateAsync(string realmName, RealmRepresentation realm, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Put, $"admin/realms/{AdminPathSegment.EncodeNonNull(realmName)}")
        { Content = System.Net.Http.Json.JsonContent.Create(realm) };
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }

    public async Task DeleteAsync(string realmName, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Delete, $"admin/realms/{AdminPathSegment.EncodeNonNull(realmName)}");
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }
}
