<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Admin;

use Fschmtt\Keycloak\Http\Command;
use Fschmtt\Keycloak\Http\Method;
use Fschmtt\Keycloak\Http\Query;
use Fschmtt\Keycloak\Resource\Resource as FschmttResource;

/**
 * The requests under one user that fschmtt has no method for: reset-password, the removal of a credential, the sessions and
 * the logout. Every id arrives here as an encoded path segment — `UsersResource` encodes and refuses.
 *
 * Built through `Keycloak::resource()`, with the caveat of {@see ClientSubresources}.
 *
 * @internal §4 — this type does not leave the facade.
 */
final class UserSubresources extends FschmttResource
{
    /**
     * The body is these three members only — a `Credential` representation would be sent with every other member as `null`.
     *
     * ⚠️ The password is hidden from a failure's trace arguments, as in the facade.
     */
    public function resetPassword(string $realm, string $userId, #[\SensitiveParameter] string $password, bool $temporary): void
    {
        $this->commandExecutor->executeCommand(new Command(
            '/admin/realms/{realm}/users/{userId}/reset-password',
            Method::PUT,
            ['realm' => $realm, 'userId' => $userId],
            ['type' => 'password', 'value' => $password, 'temporary' => $temporary],
        ));
    }

    public function deleteCredential(string $realm, string $userId, #[\SensitiveParameter] string $credentialId): void
    {
        $this->commandExecutor->executeCommand(new Command(
            '/admin/realms/{realm}/users/{userId}/credentials/{credentialId}',
            Method::DELETE,
            ['realm' => $realm, 'userId' => $userId, 'credentialId' => $credentialId],
        ));
    }

    /** @return list<array<string, mixed>> fschmtt has no session representation — its own `Clients::getUserSessions` returns arrays too. */
    public function sessions(string $realm, string $userId): array
    {
        /** @var list<array<string, mixed>> $sessions */
        $sessions = $this->queryExecutor->executeQuery(new Query('/admin/realms/{realm}/users/{userId}/sessions', 'array', ['realm' => $realm, 'userId' => $userId]));

        return $sessions;
    }

    public function logout(string $realm, string $userId): void
    {
        $this->commandExecutor->executeCommand(new Command('/admin/realms/{realm}/users/{userId}/logout', Method::POST, ['realm' => $realm, 'userId' => $userId]));
    }
}
