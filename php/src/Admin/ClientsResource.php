<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Admin;

use Fschmtt\Keycloak\Keycloak;
use Fschmtt\Keycloak\Http\Criteria;
use Fschmtt\Keycloak\Representation\Client;
use Fschmtt\Keycloak\Representation\Credential;
use Fschmtt\Keycloak\Representation\Role;
use Fschmtt\Keycloak\Collection\ClientCollection;
use Fschmtt\Keycloak\Collection\RoleCollection;
use Xzawed\Keycloak\Internal\AdminResponseBody;
use Xzawed\Keycloak\Internal\EncodableBody;
use Xzawed\Keycloak\Internal\PathSegment;
use Xzawed\Keycloak\Internal\RealmSegment;

final class ClientsResource
{
    /** The realm as it goes into the admin path — see {@see UsersResource::__construct()}. */
    private readonly string $segment;

    /**
     * @param Keycloak $kc Used as-is, including the redirect setting of the HTTP client it was built with — see
     *   {@see UsersResource::__construct()}. Build it with
     *   `withHttpClient(new \GuzzleHttp\Client(['allow_redirects' => false]))`, as the admin facade of
     *   `KeycloakClient::create()` does.
     * @param string $realm The realm NAME, sent as its issuer segment — see {@see UsersResource::__construct()}.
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
     * fschmtt uses import (not create) — the id has to be set for the re-GET to work.
     *
     * ⚠️ The re-GET goes by the **body** id, as one encoded segment like {@see get()}; `.` and `..` are refused before the
     * POST ({@see PathSegment}). With no id in the body the fschmtt import runs unchanged (POST, then a `TypeError`).
     *
     * ⚠️ The representation being sent can hold a client secret — it is hidden so it is not printed as a trace argument of
     * a failure error (update too).
     */
    public function import(#[\SensitiveParameter] Client $client): Client
    {
        EncodableBody::check($client);
        $id = $client->getId();
        if ($id === null) {
            return ErrorTranslation::call(fn (): Client => $this->kc->clients()->import($this->segment, $client));
        }
        PathSegment::of($id);
        ErrorTranslation::call(fn () => $this->kc->resource(RefetchlessUpdates::class)->importClient($this->segment, $client));

        return $this->get($id);
    }

    /** ⚠️ The uuid goes into the path as one encoded segment; `.` and `..` are refused before any request ({@see PathSegment}). Same for update and delete. */
    public function get(string $clientUuid): Client
    {
        $id = PathSegment::of($clientUuid);

        return ErrorTranslation::read(AdminResponseBody::OBJECT, $this->kc->getVersion(...), fn (): Client => $this->kc->clients()->get($this->segment, $id));
    }

    /** ⚠️ The search criteria go into the query — just as the cause copy strips the URL's query, they are hidden from a failure error's trace arguments too. */
    public function all(#[\SensitiveParameter] ?Criteria $criteria = null): ClientCollection
    {
        return ErrorTranslation::read(AdminResponseBody::LIST, $this->kc->getVersion(...), fn (): ClientCollection => $this->kc->clients()->all($this->segment, $criteria));
    }

    public function delete(string $clientUuid): void
    {
        $id = PathSegment::of($clientUuid);
        ErrorTranslation::call(fn () => $this->kc->clients()->delete($this->segment, $id));
    }

    /**
     * void — the one PUT, without fschmtt Clients::update's re-GET (by the id in the body — see
     * {@see RefetchlessUpdates}). The sister languages' update is void/None/nil/Task/error in every case
     * (§4 isomorphism). import is POST + re-fetch (create), so it keeps its name; this one is a
     * PUT, so it is update, as in fschmtt.
     */
    public function update(string $clientUuid, #[\SensitiveParameter] Client $client): void
    {
        $id = PathSegment::of($clientUuid);
        EncodableBody::check($client);
        ErrorTranslation::call(fn () => $this->kc->resource(RefetchlessUpdates::class)->client($this->segment, $id, $client));
    }

    /** The client's roles (`GET …/clients/{uuid}/roles`). `$clientUuid` is the client's internal id (`Client::getId()`), one encoded path segment as in `get()`. */
    public function roles(string $clientUuid): RoleCollection
    {
        $id = PathSegment::of($clientUuid);

        return ErrorTranslation::read(AdminResponseBody::LIST, $this->kc->getVersion(...), fn (): RoleCollection => $this->kc->resource(ClientSubresources::class)->roles($this->segment, $id));
    }

    /**
     * One client role by name (`GET …/clients/{uuid}/roles/{name}`) — `KeycloakNotFoundError` when it is absent. The uuid and
     * the name are one encoded path segment each; the uuid is checked first. Same for updateRole and deleteRole.
     */
    public function getRole(string $clientUuid, string $roleName): Role
    {
        $id = PathSegment::of($clientUuid);
        $name = PathSegment::of($roleName);

        return ErrorTranslation::read(AdminResponseBody::OBJECT, $this->kc->getVersion(...), fn (): Role => $this->kc->resource(ClientSubresources::class)->role($this->segment, $id, $name));
    }

    /** Creates a client role (`POST …/clients/{uuid}/roles`) — `KeycloakConflictError` when the client has one of that name. */
    public function createRole(string $clientUuid, #[\SensitiveParameter] Role $role): void
    {
        $id = PathSegment::of($clientUuid);
        EncodableBody::check($role);
        ErrorTranslation::call(fn () => $this->kc->resource(ClientSubresources::class)->createRole($this->segment, $id, $role));
    }

    /**
     * Updates the client role addressed by its **current** name (`PUT …/clients/{uuid}/roles/{currentName}`). Giving `$role` a
     * new name makes it a rename.
     */
    public function updateRole(string $clientUuid, string $currentName, #[\SensitiveParameter] Role $role): void
    {
        $id = PathSegment::of($clientUuid);
        $current = PathSegment::of($currentName);
        EncodableBody::check($role);
        ErrorTranslation::call(fn () => $this->kc->resource(ClientSubresources::class)->updateRole($this->segment, $id, $current, $role));
    }

    /** Removes a client role by name (`DELETE …/clients/{uuid}/roles/{name}`). */
    public function deleteRole(string $clientUuid, string $roleName): void
    {
        $id = PathSegment::of($clientUuid);
        $name = PathSegment::of($roleName);
        ErrorTranslation::call(fn () => $this->kc->resource(ClientSubresources::class)->deleteRole($this->segment, $id, $name));
    }

    /**
     * The client's secret (`GET …/clients/{uuid}/client-secret`) as a credential whose `getValue()` is the secret. The
     * credential of a public client has no value (`null`).
     *
     * ⚠️ The returned representation holds the secret in the clear — do not log or dump it.
     */
    public function getSecret(string $clientUuid): Credential
    {
        $id = PathSegment::of($clientUuid);

        return ErrorTranslation::read(AdminResponseBody::OBJECT, $this->kc->getVersion(...), fn (): Credential => $this->kc->clients()->getClientSecret($this->segment, $id));
    }

    /**
     * Makes Keycloak generate a new client secret (`POST …/clients/{uuid}/client-secret`, no body) and returns it as
     * `getSecret()` does.
     *
     * ⚠️ The current secret stops working at once. On a public client a secret is still created.
     */
    public function regenerateSecret(string $clientUuid): Credential
    {
        $id = PathSegment::of($clientUuid);

        return ErrorTranslation::read(AdminResponseBody::OBJECT, $this->kc->getVersion(...), fn (): Credential => $this->kc->resource(ClientSubresources::class)->regenerateSecret($this->segment, $id));
    }
}
