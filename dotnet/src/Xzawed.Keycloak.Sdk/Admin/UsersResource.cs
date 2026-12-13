using System.Text.Json;
using Keycloak.AuthServices.Sdk.Admin.Models;
using Keycloak.AuthServices.Sdk.Admin.Requests.Users;

namespace Xzawed.Keycloak.Admin;

public sealed class UsersResource
{
    private readonly AdminClient _a;
    internal UsersResource(AdminClient a) => _a = a;

    /// <summary>Creates a user and returns its id — the one the answer's <c>Location</c> names, resolved against the
    /// request URL (the last path segment, in the users collection), percent-decoded as UTF-8; the representation's
    /// <c>Id</c> is never returned. Throws <see cref="KeycloakAdminException"/> (500) when it names none.</summary>
    public Task<string> CreateAsync(UserRepresentation user, CancellationToken ct = default)
        => _a.CreateReturningIdAsync(c => c.CreateUserWithResponseAsync(_a.RealmSegment, user, ct), ct);

    /// <summary>The id is one path segment; <c>"."</c> and <c>".."</c> are refused (<see cref="AdminPathSegment"/>) — as in
    /// every method below that takes one.</summary>
    public Task<UserRepresentation> GetAsync(string id, CancellationToken ct = default)
        => _a.CallTypedAsync(JsonTokenType.StartObject, c => c.GetUserAsync(_a.RealmSegment, AdminPathSegment.Encode(id), cancellationToken: ct));   // 404 => NotFound

    public Task<IReadOnlyList<UserRepresentation>> SearchAsync(string? username, int first = 0, int max = 100, CancellationToken ct = default)
        => _a.CallTypedAsync(JsonTokenType.StartArray, async c =>
            (IReadOnlyList<UserRepresentation>)(await c.GetUsersAsync(_a.RealmSegment,
                new GetUsersRequestParameters { Username = username, First = first, Max = max }, ct)).ToList());

    public Task UpdateAsync(string id, UserRepresentation user, CancellationToken ct = default)
        => _a.WriteTypedAsync(c => c.UpdateUserAsync(_a.RealmSegment, AdminPathSegment.Encode(id), user, ct));

    public Task DeleteAsync(string id, CancellationToken ct = default)
        => _a.WriteTypedAsync(c => c.DeleteUserAsync(_a.RealmSegment, AdminPathSegment.Encode(id), ct));
}
