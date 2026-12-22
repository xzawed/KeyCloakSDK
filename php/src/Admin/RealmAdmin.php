<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Admin;

use Fschmtt\Keycloak\Keycloak;

/**
 * The realm-bound resources of one realm — what `AdminClient::forRealm()` returns. Only the realm in the request path differs
 * from the `AdminClient` it came from: the token is still the one obtained in the configured realm with the configured client,
 * and the HTTP client, timeouts, limits and errors are the same. The realm collection (`AdminClient::realms()`) and
 * `AdminClient::raw()` are not bound to a realm, so they stay on the `AdminClient`.
 *
 * ⚠️ Pass a realm name your application chose, never one taken from a request — see {@see AdminClient::forRealm()}.
 */
final class RealmAdmin
{
    /**
     * Take an instance from {@see AdminClient::forRealm()}, which checks the name — this constructor does not.
     *
     * @internal
     */
    public function __construct(private readonly Keycloak $kc, private readonly string $realm)
    {
    }

    /**
     * ⚠️ The fschmtt client holds the credentials and the token, so it is not shown.
     *
     * @return array<string, mixed>
     */
    public function __debugInfo(): array
    {
        return ['realm' => $this->realm];
    }

    public function users(): UsersResource
    {
        return new UsersResource($this->kc, $this->realm);
    }

    public function clients(): ClientsResource
    {
        return new ClientsResource($this->kc, $this->realm);
    }

    public function roles(): RolesResource
    {
        return new RolesResource($this->kc, $this->realm);
    }

    public function groups(): GroupsResource
    {
        return new GroupsResource($this->kc, $this->realm);
    }
}
