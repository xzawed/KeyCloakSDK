<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Admin;

use Fschmtt\Keycloak\Collection\RoleCollection;
use Fschmtt\Keycloak\Http\Command;
use Fschmtt\Keycloak\Http\Method;
use Fschmtt\Keycloak\Http\Query;
use Fschmtt\Keycloak\Representation\Credential;
use Fschmtt\Keycloak\Representation\Role;
use Fschmtt\Keycloak\Resource\Resource as FschmttResource;
use Xzawed\Keycloak\Internal\PostQuery;

/**
 * The requests under one client that fschmtt has no method for: the client's roles and the regeneration of its secret.
 * Every id and name arrives here as an encoded path segment — `ClientsResource` encodes and refuses.
 *
 * Built through `Keycloak::resource()` like {@see RenamableRoles}, reusing fschmtt's token, HTTP client and serializer —
 * with the same caveat: the executors are fschmtt `@internal`, and the exact pin in `composer.json` is what makes it safe.
 *
 * @internal §4 — this type does not leave the facade.
 */
final class ClientSubresources extends FschmttResource
{
    private const ROLES = '/admin/realms/{realm}/clients/{clientUuid}/roles';
    private const ROLE = self::ROLES . '/{roleName}';

    public function roles(string $realm, string $clientUuid): RoleCollection
    {
        /** @var RoleCollection $roles */
        $roles = $this->queryExecutor->executeQuery(new Query(self::ROLES, RoleCollection::class, ['realm' => $realm, 'clientUuid' => $clientUuid]));

        return $roles;
    }

    public function role(string $realm, string $clientUuid, string $roleName): Role
    {
        /** @var Role $role */
        $role = $this->queryExecutor->executeQuery(new Query(self::ROLE, Role::class, ['realm' => $realm, 'clientUuid' => $clientUuid, 'roleName' => $roleName]));

        return $role;
    }

    /** ⚠️ The representation is hidden from a failure's trace arguments, as in the facade (updateRole too). */
    public function createRole(string $realm, string $clientUuid, #[\SensitiveParameter] Role $role): void
    {
        $this->commandExecutor->executeCommand(new Command(self::ROLES, Method::POST, ['realm' => $realm, 'clientUuid' => $clientUuid], $role));
    }

    /** ⚠️ `$currentName` is the path and `$role` the body — merging the two makes a rename impossible ({@see RenamableRoles}). */
    public function updateRole(string $realm, string $clientUuid, string $currentName, #[\SensitiveParameter] Role $role): void
    {
        $this->commandExecutor->executeCommand(new Command(self::ROLE, Method::PUT, ['realm' => $realm, 'clientUuid' => $clientUuid, 'roleName' => $currentName], $role));
    }

    public function deleteRole(string $realm, string $clientUuid, string $roleName): void
    {
        $this->commandExecutor->executeCommand(new Command(self::ROLE, Method::DELETE, ['realm' => $realm, 'clientUuid' => $clientUuid, 'roleName' => $roleName]));
    }

    /** A POST whose answer is read — call it inside `ErrorTranslation::read` ({@see PostQuery}). */
    public function regenerateSecret(string $realm, string $clientUuid): Credential
    {
        /** @var Credential $credential */
        $credential = $this->queryExecutor->executeQuery(new PostQuery('/admin/realms/{realm}/clients/{clientUuid}/client-secret', Credential::class, ['realm' => $realm, 'clientUuid' => $clientUuid]));

        return $credential;
    }
}
