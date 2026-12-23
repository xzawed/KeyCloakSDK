using System.Net.Http.Json;
using System.Text.Json;
using Keycloak.AuthServices.Sdk.Admin.Models;

namespace Xzawed.Keycloak.Admin;

/// <summary>Clients resource — raw REST (no typed client in Keycloak.AuthServices). id = internal UUID.</summary>
public sealed class ClientsResource
{
    private readonly AdminClient _a;
    private readonly string _realm;   // the realm's path segment, already encoded (RealmAdmin)

    internal ClientsResource(AdminClient a, string realmSegment)
    {
        _a = a;
        _realm = realmSegment;
    }

    /// <summary>Creates a client and returns its internal id — the <c>Id</c> the representation carries when non-empty
    /// (Keycloak stores it verbatim), else the one the answer's <c>Location</c> names, resolved against the request URL
    /// (the last path segment, in the clients collection), percent-decoded as UTF-8. Throws
    /// <see cref="KeycloakAdminException"/> (500) when the <c>Location</c> names none, a sent id or not.</summary>
    public Task<string> CreateAsync(ClientRepresentation client, CancellationToken ct = default)
        => _a.CreateRawReturningIdAsync($"admin/realms/{_realm}/clients", client, client.Id, ct);

    /// <summary>The id is one path segment; <c>"."</c> and <c>".."</c> are refused (<see cref="AdminPathSegment"/>) — as in
    /// every method below that takes one.</summary>
    public async Task<ClientRepresentation> GetAsync(string id, CancellationToken ct = default)
        => await _a.GetJsonAsync<ClientRepresentation>(JsonTokenType.StartObject,
            $"admin/realms/{_realm}/clients/{AdminPathSegment.Encode(id)}", ct).ConfigureAwait(false);

    public async Task<IReadOnlyList<ClientRepresentation>> FindByClientIdAsync(string clientId, CancellationToken ct = default)
        => await _a.GetJsonAsync<List<ClientRepresentation>>(JsonTokenType.StartArray,
            $"admin/realms/{_realm}/clients?clientId={Uri.EscapeDataString(clientId)}", ct).ConfigureAwait(false);

    public async Task UpdateAsync(string id, ClientRepresentation client, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Put, $"admin/realms/{_realm}/clients/{AdminPathSegment.Encode(id)}")
        { Content = JsonContent.Create(client) };
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }

    public async Task DeleteAsync(string id, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Delete, $"admin/realms/{_realm}/clients/{AdminPathSegment.Encode(id)}");
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }

    // ── Client roles · client secret ── raw REST like the rest of this resource. Every id and role name is one path segment,
    // and a null one is refused with ArgumentNullException before any request.

    private string ClientRoles(string clientUuid)
        => $"admin/realms/{_realm}/clients/{AdminPathSegment.EncodeNonNull(clientUuid)}/roles";

    private string ClientRole(string clientUuid, string name)
        => $"{ClientRoles(clientUuid)}/{AdminPathSegment.EncodeNonNull(name)}";

    private string ClientSecret(string clientUuid)
        => $"admin/realms/{_realm}/clients/{AdminPathSegment.EncodeNonNull(clientUuid)}/client-secret";

    /// <summary>All roles the client defines (<c>GET …/clients/{uuid}/roles</c>). No page is asked for, and Keycloak then
    /// returns every role.</summary>
    public async Task<IReadOnlyList<RoleRepresentation>> RolesAsync(string clientUuid, CancellationToken ct = default)
        => await _a.GetJsonAsync<List<RoleRepresentation>>(JsonTokenType.StartArray, ClientRoles(clientUuid), ct).ConfigureAwait(false);

    /// <summary>One client role by name (<c>GET …/clients/{uuid}/roles/{name}</c>); <see cref="KeycloakNotFoundException"/>
    /// when the client or the role is absent.</summary>
    public async Task<RoleRepresentation> GetRoleAsync(string clientUuid, string name, CancellationToken ct = default)
        => await _a.GetJsonAsync<RoleRepresentation>(JsonTokenType.StartObject, ClientRole(clientUuid, name), ct).ConfigureAwait(false);

    /// <summary>Creates a client role (<c>POST …/clients/{uuid}/roles</c>); <see cref="KeycloakConflictException"/> when the
    /// client already has a role of that name.</summary>
    public async Task CreateRoleAsync(string clientUuid, RoleRepresentation role, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Post, ClientRoles(clientUuid)) { Content = JsonContent.Create(role) };
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }

    /// <summary>Updates the client role now called <paramref name="currentName"/> (<c>PUT …/clients/{uuid}/roles/{name}</c>).
    /// The path carries the current name and the body the new one, so a new <c>Name</c> in <paramref name="role"/> is a
    /// rename.</summary>
    public async Task UpdateRoleAsync(string clientUuid, string currentName, RoleRepresentation role, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Put, ClientRole(clientUuid, currentName)) { Content = JsonContent.Create(role) };
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }

    /// <summary>Deletes a client role by name (<c>DELETE …/clients/{uuid}/roles/{name}</c>).</summary>
    public async Task DeleteRoleAsync(string clientUuid, string name, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Delete, ClientRole(clientUuid, name));
        await _a.WriteRawAsync(req, ct).ConfigureAwait(false);
    }

    /// <summary>The client's current secret (<c>GET …/clients/{uuid}/client-secret</c>), in the credential's <c>Value</c>. A
    /// public client's answer has no value: <c>Value</c> is null. ⚠️ The returned object holds the secret in the clear — do
    /// not log it.</summary>
    public async Task<CredentialRepresentation> GetSecretAsync(string clientUuid, CancellationToken ct = default)
        => await _a.GetJsonAsync<CredentialRepresentation>(JsonTokenType.StartObject, ClientSecret(clientUuid), ct).ConfigureAwait(false);

    /// <summary>Generates a new client secret and returns it (<c>POST …/clients/{uuid}/client-secret</c>, no body).
    /// ⚠️ The current secret stops working at once — every deployment that still uses it fails to authenticate. On a public
    /// client Keycloak still creates and returns a secret. The returned object holds it in the clear — do not log it.</summary>
    public async Task<CredentialRepresentation> RegenerateSecretAsync(string clientUuid, CancellationToken ct = default)
        => await _a.ReadJsonAsync<CredentialRepresentation>(HttpMethod.Post, JsonTokenType.StartObject, ClientSecret(clientUuid), ct).ConfigureAwait(false);
}
