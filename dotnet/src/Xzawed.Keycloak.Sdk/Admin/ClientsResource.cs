using System.Net.Http.Json;
using System.Text.Json;
using Keycloak.AuthServices.Sdk.Admin.Models;

namespace Xzawed.Keycloak.Admin;

/// <summary>Clients resource — raw REST (no typed client in Keycloak.AuthServices). id = internal UUID.</summary>
public sealed class ClientsResource
{
    private readonly AdminClient _a;
    internal ClientsResource(AdminClient a) => _a = a;

    /// <summary>Creates a client and returns its internal id — the <c>Id</c> the representation carries when non-empty
    /// (Keycloak stores it verbatim), else the one the answer's <c>Location</c> names, resolved against the request URL
    /// (the last path segment, in the clients collection), percent-decoded as UTF-8. Throws
    /// <see cref="KeycloakAdminException"/> (500) when the <c>Location</c> names none, a sent id or not.</summary>
    public Task<string> CreateAsync(ClientRepresentation client, CancellationToken ct = default)
        => _a.CreateRawReturningIdAsync($"admin/realms/{_a.RealmSegment}/clients", client, client.Id, ct);

    /// <summary>The id is one path segment; <c>"."</c> and <c>".."</c> are refused (<see cref="AdminPathSegment"/>) — as in
    /// every method below that takes one.</summary>
    public async Task<ClientRepresentation> GetAsync(string id, CancellationToken ct = default)
        => await _a.GetJsonAsync<ClientRepresentation>(JsonTokenType.StartObject,
            $"admin/realms/{_a.RealmSegment}/clients/{AdminPathSegment.Encode(id)}", ct).ConfigureAwait(false);

    public async Task<IReadOnlyList<ClientRepresentation>> FindByClientIdAsync(string clientId, CancellationToken ct = default)
        => await _a.GetJsonAsync<List<ClientRepresentation>>(JsonTokenType.StartArray,
            $"admin/realms/{_a.RealmSegment}/clients?clientId={Uri.EscapeDataString(clientId)}", ct).ConfigureAwait(false);

    public async Task UpdateAsync(string id, ClientRepresentation client, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Put, $"admin/realms/{_a.RealmSegment}/clients/{AdminPathSegment.Encode(id)}")
        { Content = JsonContent.Create(client) };
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }

    public async Task DeleteAsync(string id, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Delete, $"admin/realms/{_a.RealmSegment}/clients/{AdminPathSegment.Encode(id)}");
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }
}
