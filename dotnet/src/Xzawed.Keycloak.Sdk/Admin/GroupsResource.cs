using System.Globalization;
using System.Text.Json;
using Keycloak.AuthServices.Sdk.Admin.Models;
using Keycloak.AuthServices.Sdk.Admin.Requests.Groups;

namespace Xzawed.Keycloak.Admin;

public sealed class GroupsResource
{
    private readonly AdminClient _a;
    private readonly string _realm;   // the realm's path segment, already encoded (RealmAdmin)

    internal GroupsResource(AdminClient a, string realmSegment)
    {
        _a = a;
        _realm = realmSegment;
    }

    /// <summary>Creates a group and returns its id — the one the answer's <c>Location</c> names, resolved against the
    /// request URL (the last path segment, in the groups collection), percent-decoded as UTF-8; the representation's
    /// <c>Id</c> is never returned. Throws <see cref="KeycloakAdminException"/> (500) when it names none.</summary>
    public Task<string> CreateAsync(GroupRepresentation group, CancellationToken ct = default)
        => _a.CreateReturningIdAsync(c => c.CreateGroupWithResponseAsync(_realm, group, ct), ct);

    /// <summary>The id is one path segment; <c>"."</c> and <c>".."</c> are refused (<see cref="AdminPathSegment"/>) — as in
    /// every method below that takes one.</summary>
    public Task<GroupRepresentation> GetAsync(string id, CancellationToken ct = default)
        => _a.CallTypedAsync(JsonTokenType.StartObject, c => c.GetGroupAsync(_realm, AdminPathSegment.Encode(id), ct));

    public Task<IReadOnlyList<GroupRepresentation>> ListAsync(int first = 0, int max = 100, CancellationToken ct = default)
        => _a.CallTypedAsync(JsonTokenType.StartArray, async c =>
            (IReadOnlyList<GroupRepresentation>)(await c.GetGroupsAsync(_realm,
                new GetGroupsRequestParameters { First = first, Max = max }, ct)).ToList());

    /// <summary>Update a group. Uses the typed client, which does cover this one.</summary>
    public Task UpdateAsync(string id, GroupRepresentation group, CancellationToken ct = default)
        => _a.WriteTypedAsync(c => c.UpdateGroupAsync(_realm, AdminPathSegment.Encode(id), group, ct));

    public Task DeleteAsync(string id, CancellationToken ct = default)
        => _a.WriteTypedAsync(c => c.DeleteGroupAsync(_realm, AdminPathSegment.Encode(id), ct));

    /// <summary>A page of the group's direct members (<c>GET …/groups/{id}/members</c> with <c>first</c> and <c>max</c>). Raw
    /// REST: Keycloak.AuthServices.Sdk 2.7.0 has no members call. A null id is refused with
    /// <see cref="ArgumentNullException"/> before any request.</summary>
    public async Task<IReadOnlyList<UserRepresentation>> MembersAsync(string groupId, int first = 0, int max = 100, CancellationToken ct = default)
        => await _a.GetJsonAsync<List<UserRepresentation>>(JsonTokenType.StartArray, string.Create(CultureInfo.InvariantCulture,
            $"admin/realms/{_realm}/groups/{AdminPathSegment.EncodeNonNull(groupId)}/members?first={first}&max={max}"), ct).ConfigureAwait(false);
}
