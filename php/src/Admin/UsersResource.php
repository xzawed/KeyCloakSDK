<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Admin;

use Fschmtt\Keycloak\Keycloak;
use Fschmtt\Keycloak\Http\Criteria;
use Fschmtt\Keycloak\Representation\Credential;
use Fschmtt\Keycloak\Representation\User;
use Fschmtt\Keycloak\Collection\CredentialCollection;
use Fschmtt\Keycloak\Collection\GroupCollection;
use Fschmtt\Keycloak\Collection\RoleCollection;
use Fschmtt\Keycloak\Collection\UserCollection;
use Xzawed\Keycloak\Exception\KeycloakConflictError;
use Xzawed\Keycloak\Internal\AdminResponseBody;
use Xzawed\Keycloak\Internal\EncodableBody;
use Xzawed\Keycloak\Internal\PathSegment;
use Xzawed\Keycloak\Internal\RealmSegment;

final class UsersResource
{
    /** The realm as it goes into the admin path — fschmtt puts it in raw (before, Guzzle folded `%2e%2e` away). */
    private readonly string $segment;

    /**
     * @param Keycloak $kc Used as-is, including the redirect setting of the HTTP client it was built with. ⚠️ A `Builder`
     *   given no client, or `withHttpClient(new \GuzzleHttp\Client())`, follows redirects with Guzzle's default
     *   (`allow_redirects`: up to 5), to another origin as well: a 307 or 308 on its token grant sends the
     *   `client_secret` again, and one on `create()` or `update()` the user representation. Guzzle drops the bearer on a
     *   cross-origin redirect, not the body, and the SDK cannot reach that client to turn it off. Build it with
     *   `withHttpClient(new \GuzzleHttp\Client(['allow_redirects' => false]))`, as the admin facade of
     *   `KeycloakClient::create()` does. ⚠️ That facade also fails on a 3xx answer; a client you build does not, so a
     *   redirect it did not follow reads as success — `get()` returns what its body says, `delete()` returns normally.
     * @param string $realm The realm NAME — it goes into every admin path as the realm's issuer segment
     *   ({@see RealmSegment}: `%2e%2e` → `%252e%252e`, `my realm` → `my%20realm`), so a pre-encoded name is encoded again.
     */
    public function __construct(private readonly Keycloak $kc, private readonly string $realm)
    {
        $this->segment = RealmSegment::of($realm);
    }

    /**
     * ⚠️ The fschmtt client holds the credentials, so a dump printed the client secret verbatim (measured 2026-09-26).
     *
     * @return array<string, mixed>
     */
    public function __debugInfo(): array
    {
        return ['realm' => $this->realm];
    }

    /**
     * To get the id after creating, follow up with a search (fschmtt create is void).
     *
     * ⚠️ The representation being sent can hold secrets (credentials) — it is hidden so it is not printed as a trace
     * argument of a failure error (update too).
     */
    public function create(#[\SensitiveParameter] User $user): void
    {
        EncodableBody::check($user);
        ErrorTranslation::call(fn () => $this->kc->users()->create($this->segment, $user));
    }

    /** ⚠️ The id goes into the path as one encoded segment; `.` and `..` are refused before any request ({@see PathSegment}). Same for update and delete. */
    public function get(string $userId): User
    {
        $id = PathSegment::of($userId);

        return ErrorTranslation::read(AdminResponseBody::OBJECT, $this->kc->getVersion(...), fn (): User => $this->kc->users()->get($this->segment, $id));
    }

    /**
     * void — the sister languages (Java/Kotlin/Python/Node/Go/Ruby/.NET) all return no value.
     * fschmtt Users::update is void too, so there is nothing to discard.
     */
    public function update(string $userId, #[\SensitiveParameter] User $user): void
    {
        $id = PathSegment::of($userId);
        EncodableBody::check($user);
        ErrorTranslation::call(fn () => $this->kc->users()->update($this->segment, $id, $user));
    }

    /**
     * ⚠️ Keycloak matches `username` (and `search`) as a **substring** unless the criteria set `exact` — `username: 'al'`
     * finds `alice` too. For one user by exact username use {@see self::findByUsername()}.
     *
     * ⚠️ Without `max` in the criteria Keycloak returns at most 100 users. To read them all, page with `first` and `max`.
     *
     * ⚠️ The search criteria go into the query — just as the cause copy strips the URL's query, they are hidden from a
     * failure error's trace arguments too (findIdByUsername and findByUsername as well).
     */
    public function search(#[\SensitiveParameter] ?Criteria $criteria = null): UserCollection
    {
        return ErrorTranslation::read(AdminResponseBody::LIST, $this->kc->getVersion(...), fn (): UserCollection => $this->kc->users()->search($this->segment, $criteria));
    }

    public function delete(string $userId): void
    {
        $id = PathSegment::of($userId);
        ErrorTranslation::call(fn () => $this->kc->users()->delete($this->segment, $id));
    }

    /**
     * One user by **exact** username — `null` when there is none. It sends `exact=true&first=0&max=2&username=<u>`:
     * Keycloak keeps usernames unique within a realm, so an exact answer holds 0 or 1. It asks for 2, not 1, so that a
     * broken uniqueness is told apart from a truncated page: two answers throw `KeycloakConflictError` (409) rather than
     * picking the first. Errors are translated as `search()`'s are.
     */
    public function findByUsername(#[\SensitiveParameter] string $username): ?User
    {
        $found = $this->search(new Criteria(['exact' => true, 'first' => 0, 'max' => 2, 'username' => $username]));
        if ($found->count() > 1) {
            throw new KeycloakConflictError('admin request failed: more than one user has that exact username', 409);
        }

        return $found->first();
    }

    /**
     * The realm roles mapped to the user **directly** (`GET …/users/{id}/role-mappings/realm`) — not the effective set: roles
     * reached through a composite role or a group are not listed. The id is one encoded path segment, as in `get()`.
     */
    public function realmRoles(string $userId): RoleCollection
    {
        $id = PathSegment::of($userId);

        return ErrorTranslation::read(AdminResponseBody::LIST, $this->kc->getVersion(...), fn (): RoleCollection => $this->kc->users()->retrieveRealmRoles($this->segment, $id));
    }

    /**
     * Maps realm roles to the user (`POST …/users/{id}/role-mappings/realm`, the roles as the JSON body). Pass the
     * representations `roles()->get()` returns — the SDK sends them as given and resolves no names, and Keycloak needs both
     * the id and the name: with either alone it answers 404 (`KeycloakNotFoundError`). An empty list maps nothing.
     */
    public function addRealmRoles(string $userId, #[\SensitiveParameter] RoleCollection $roles): void
    {
        $id = PathSegment::of($userId);
        self::checkRoles($roles);
        ErrorTranslation::call(fn () => $this->kc->users()->addRealmRoles($this->segment, $id, $roles));
    }

    /**
     * Unmaps realm roles from the user (`DELETE …/users/{id}/role-mappings/realm`, the roles as the JSON body) — the direct
     * mapping only, as `realmRoles()` lists it. The roles are as in `addRealmRoles()`; an empty list removes nothing.
     */
    public function removeRealmRoles(string $userId, #[\SensitiveParameter] RoleCollection $roles): void
    {
        $id = PathSegment::of($userId);
        self::checkRoles($roles);
        ErrorTranslation::call(fn () => $this->kc->users()->removeRealmRoles($this->segment, $id, $roles));
    }

    /** The groups the user is a member of (`GET …/users/{id}/groups`); the criteria (`first`, `max`, …) go into the query, as in `search()`. */
    public function groups(string $userId, #[\SensitiveParameter] ?Criteria $criteria = null): GroupCollection
    {
        $id = PathSegment::of($userId);

        return ErrorTranslation::read(AdminResponseBody::LIST, $this->kc->getVersion(...), fn (): GroupCollection => $this->kc->users()->retrieveGroups($this->segment, $id, $criteria));
    }

    /** Makes the user a member of the group (`PUT …/users/{id}/groups/{groupId}`). Both ids are one encoded path segment each — the user id is checked first. */
    public function joinGroup(string $userId, string $groupId): void
    {
        $id = PathSegment::of($userId);
        $group = PathSegment::of($groupId);
        ErrorTranslation::call(fn () => $this->kc->users()->joinGroup($this->segment, $id, $group));
    }

    /** Removes the user from the group (`DELETE …/users/{id}/groups/{groupId}`); ids as in `joinGroup()`. */
    public function leaveGroup(string $userId, string $groupId): void
    {
        $id = PathSegment::of($userId);
        $group = PathSegment::of($groupId);
        ErrorTranslation::call(fn () => $this->kc->users()->leaveGroup($this->segment, $id, $group));
    }

    /**
     * The roles of one client mapped to the user **directly** (`GET …/users/{id}/role-mappings/clients/{clientUuid}`) — not the
     * effective set: roles reached through a composite role or a group are not listed. `$clientUuid` is the client's internal
     * id. Both ids are one encoded path segment each — the user id is checked first.
     */
    public function clientRoles(string $userId, string $clientUuid): RoleCollection
    {
        $id = PathSegment::of($userId);
        $client = PathSegment::of($clientUuid);

        return ErrorTranslation::read(AdminResponseBody::LIST, $this->kc->getVersion(...), fn (): RoleCollection => $this->kc->users()->retrieveClientRoles($this->segment, $id, $client));
    }

    /**
     * Maps roles of one client to the user (`POST …/users/{id}/role-mappings/clients/{clientUuid}`, the roles as the JSON
     * body). Pass the representations `clients()->getRole()` returns: Keycloak needs both the id and the name — with either
     * alone it answers 404 (`KeycloakNotFoundError`). An empty list maps nothing. Ids as in `clientRoles()`.
     */
    public function addClientRoles(string $userId, string $clientUuid, #[\SensitiveParameter] RoleCollection $roles): void
    {
        $id = PathSegment::of($userId);
        $client = PathSegment::of($clientUuid);
        self::checkRoles($roles);
        ErrorTranslation::call(fn () => $this->kc->users()->addClientRoles($this->segment, $id, $roles, $client));
    }

    /**
     * Unmaps roles of one client from the user (`DELETE …/users/{id}/role-mappings/clients/{clientUuid}`, the roles as the JSON
     * body) — the direct mapping only, as `clientRoles()` lists it. The roles are as in `addClientRoles()`; an empty list
     * removes nothing.
     */
    public function removeClientRoles(string $userId, string $clientUuid, #[\SensitiveParameter] RoleCollection $roles): void
    {
        $id = PathSegment::of($userId);
        $client = PathSegment::of($clientUuid);
        self::checkRoles($roles);
        ErrorTranslation::call(fn () => $this->kc->users()->removeClientRoles($this->segment, $id, $roles, $client));
    }

    /**
     * Sets the user's password (`PUT …/users/{id}/reset-password`). With `$temporary` the user must change it at the next login.
     * A password the realm's policy refuses is a `KeycloakAdminError` with status 400.
     */
    public function resetPassword(string $userId, #[\SensitiveParameter] string $password, bool $temporary): void
    {
        $id = PathSegment::of($userId);
        EncodableBody::check(new Credential(value: $password));
        ErrorTranslation::call(fn () => $this->kc->resource(UserSubresources::class)->resetPassword($this->segment, $id, $password, $temporary));
    }

    /** The user's stored credentials (`GET …/users/{id}/credentials`) — their id, type and metadata; Keycloak sends no secret value. */
    public function credentials(string $userId): CredentialCollection
    {
        $id = PathSegment::of($userId);

        return ErrorTranslation::read(AdminResponseBody::LIST, $this->kc->getVersion(...), fn (): CredentialCollection => $this->kc->users()->credentials($this->segment, $id));
    }

    /**
     * Removes one credential, by the id `credentials()` lists (`DELETE …/users/{id}/credentials/{credentialId}`) —
     * `KeycloakNotFoundError` when it is absent. Both ids are one encoded path segment each — the user id is checked first.
     */
    public function deleteCredential(string $userId, #[\SensitiveParameter] string $credentialId): void
    {
        $id = PathSegment::of($userId);
        $credential = PathSegment::of($credentialId);
        ErrorTranslation::call(fn () => $this->kc->resource(UserSubresources::class)->deleteCredential($this->segment, $id, $credential));
    }

    /**
     * The user's **online** sessions (`GET …/users/{id}/sessions`); offline sessions are not listed. fschmtt has no session
     * representation, so each one is the decoded JSON object (`id`, `username`, `userId`, `ipAddress`, `start`, `lastAccess`,
     * `clients`, …).
     *
     * @return list<array<string, mixed>>
     */
    public function sessions(string $userId): array
    {
        $id = PathSegment::of($userId);

        return ErrorTranslation::read(AdminResponseBody::LIST, $this->kc->getVersion(...), fn (): array => $this->kc->resource(UserSubresources::class)->sessions($this->segment, $id));
    }

    /** Ends **all** the user's sessions (`POST …/users/{id}/logout`, no body); their refresh tokens stop working. */
    public function logout(string $userId): void
    {
        $id = PathSegment::of($userId);
        ErrorTranslation::call(fn () => $this->kc->resource(UserSubresources::class)->logout($this->segment, $id));
    }

    /** The role list is the body — each role is judged as a representation is, before any request. */
    private static function checkRoles(#[\SensitiveParameter] RoleCollection $roles): void
    {
        foreach ($roles as $role) {
            EncodableBody::check($role);
        }
    }

    /** Convenience: looks up a created user's id by username (needed because create is void). */
    public function findIdByUsername(#[\SensitiveParameter] string $username): ?string
    {
        $found = $this->search(new Criteria(['username' => $username, 'exact' => true]));

        return $found->first()?->getId();
    }
}
