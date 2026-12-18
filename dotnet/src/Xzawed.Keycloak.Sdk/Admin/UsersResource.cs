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

    /// <summary>A page of users whose username <b>contains</b> <paramref name="username"/> — Keycloak's substring match, so
    /// <c>"al"</c> also returns <c>alice</c> and <c>sally</c>. For the one user with exactly that username, use
    /// <see cref="FindByUsernameAsync"/>.</summary>
    public Task<IReadOnlyList<UserRepresentation>> SearchAsync(string? username, int first = 0, int max = 100, CancellationToken ct = default)
        => _a.CallTypedAsync(JsonTokenType.StartArray, async c =>
            (IReadOnlyList<UserRepresentation>)(await c.GetUsersAsync(_a.RealmSegment,
                new GetUsersRequestParameters { Username = username, First = first, Max = max }, ct)).ToList());

    /// <summary>The user whose username is exactly <paramref name="username"/>, or null when there is none:
    /// <c>GET …/users?exact=true&amp;first=0&amp;max=2&amp;username=…</c>. Keycloak keeps usernames unique in a realm, so
    /// the answer holds 0 or 1 users; it asks for 2 so that a broken invariant shows. Two users fail the call with
    /// <see cref="KeycloakConflictException"/> (409) — never the first of them. An error status raises the exception class
    /// <see cref="SearchAsync"/> raises for it.</summary>
    /// <remarks>Sent as raw REST, not through the typed client: its query builder writes <c>exact=True</c> and its own
    /// parameter order. On an error status the message is the raw path's (as <c>Roles</c> and <c>Clients</c> reads): the
    /// body as text, where the typed <see cref="SearchAsync"/> quotes <c>error_description</c>.</remarks>
    public async Task<UserRepresentation?> FindByUsernameAsync(string username, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(username);
        var found = await _a.GetJsonAsync<List<UserRepresentation>>(JsonTokenType.StartArray,
            $"admin/realms/{_a.RealmSegment}/users?exact=true&first=0&max=2&username={Uri.EscapeDataString(username)}", ct)
            .ConfigureAwait(false);
        return found.Count switch
        {
            0 => null,
            1 => found[0],
            // The username is not quoted: it is the caller's input, and the message reaches logs.
            _ => throw new KeycloakConflictException("more than one user matches the username exactly"),
        };
    }

    public Task UpdateAsync(string id, UserRepresentation user, CancellationToken ct = default)
        => _a.WriteTypedAsync(c => c.UpdateUserAsync(_a.RealmSegment, AdminPathSegment.Encode(id), user, ct));

    public Task DeleteAsync(string id, CancellationToken ct = default)
        => _a.WriteTypedAsync(c => c.DeleteUserAsync(_a.RealmSegment, AdminPathSegment.Encode(id), ct));
}
