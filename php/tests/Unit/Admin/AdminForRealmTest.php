<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit\Admin;

use Fschmtt\Keycloak\Collection\RoleCollection;
use Fschmtt\Keycloak\Representation\Client;
use Fschmtt\Keycloak\Representation\Group;
use Fschmtt\Keycloak\Representation\Role;
use Fschmtt\Keycloak\Representation\User;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Xzawed\Keycloak\Admin\AdminClient;
use Xzawed\Keycloak\Admin\ClientsResource;
use Xzawed\Keycloak\Admin\GroupsResource;
use Xzawed\Keycloak\Admin\RealmAdmin;
use Xzawed\Keycloak\Admin\RolesResource;
use Xzawed\Keycloak\Admin\UsersResource;
use Xzawed\Keycloak\Exception\KeycloakAdminError;
use Xzawed\Keycloak\Exception\KeycloakConfigError;
use Xzawed\Keycloak\KeycloakClient;
use Xzawed\Keycloak\KeycloakConfig;

/**
 * `AdminClient::forRealm()` — **every** public method of the four resources goes to the other realm's path, with the one token
 * granted in the configured realm. Driven over the real stack against the fake Keycloak (`FakeBearerIdp`), which logs each
 * request's raw path and bearer.
 */
final class AdminForRealmTest extends TestCase
{
    use FakeBearerIdp;

    /** A name that needs encoding — a space, a `/` and a non-ASCII letter (U+00E9, as its UTF-8 bytes). */
    private const OTHER = "my realm/\xC3\xA9";
    private const OTHER_PATH = '/admin/realms/my%20realm%2F%C3%A9/';
    private const GRANT_PATH = '/realms/r/protocol/openid-connect/token';
    private const RESOURCES = [
        'users' => UsersResource::class, 'clients' => ClientsResource::class,
        'roles' => RolesResource::class, 'groups' => GroupsResource::class,
    ];

    protected function setUp(): void
    {
        self::forgetRequests();
    }

    /**
     * call → [the call, the answer to its reads, the requests it sends as `METHOD path-after-the-realm[?query]`].
     *
     * @return array<string, array{\Closure(RealmAdmin): mixed, string, list<string>}>
     */
    private static function calls(): array
    {
        $role = new Role(id: 'rid', name: 'reader');
        $roles = new RoleCollection([$role]);
        $mapped = 'users/u1/role-mappings/';

        return [
            'users.create' => [static fn (RealmAdmin $a) => $a->users()->create(new User(username: 'alice')), '{}', ['POST users']],
            'users.get' => [static fn (RealmAdmin $a) => $a->users()->get('u1'), '{"id":"u1"}', ['GET users/u1']],
            'users.update' => [static fn (RealmAdmin $a) => $a->users()->update('u1', new User(username: 'alice')), '{}', ['PUT users/u1']],
            'users.search' => [static fn (RealmAdmin $a) => $a->users()->search(), '[]', ['GET users']],
            'users.delete' => [static fn (RealmAdmin $a) => $a->users()->delete('u1'), '{}', ['DELETE users/u1']],
            'users.findByUsername' => [static fn (RealmAdmin $a) => $a->users()->findByUsername('alice'), '[]', ['GET users?exact=true&first=0&max=2&username=alice']],
            'users.findIdByUsername' => [static fn (RealmAdmin $a) => $a->users()->findIdByUsername('alice'), '[]', ['GET users?username=alice&exact=true']],
            'users.realmRoles' => [static fn (RealmAdmin $a) => $a->users()->realmRoles('u1'), '[]', ["GET {$mapped}realm"]],
            'users.addRealmRoles' => [static fn (RealmAdmin $a) => $a->users()->addRealmRoles('u1', $roles), '{}', ["POST {$mapped}realm"]],
            'users.removeRealmRoles' => [static fn (RealmAdmin $a) => $a->users()->removeRealmRoles('u1', $roles), '{}', ["DELETE {$mapped}realm"]],
            'users.groups' => [static fn (RealmAdmin $a) => $a->users()->groups('u1'), '[]', ['GET users/u1/groups']],
            'users.joinGroup' => [static fn (RealmAdmin $a) => $a->users()->joinGroup('u1', 'g1'), '{}', ['PUT users/u1/groups/g1']],
            'users.leaveGroup' => [static fn (RealmAdmin $a) => $a->users()->leaveGroup('u1', 'g1'), '{}', ['DELETE users/u1/groups/g1']],
            'users.clientRoles' => [static fn (RealmAdmin $a) => $a->users()->clientRoles('u1', 'c1'), '[]', ["GET {$mapped}clients/c1"]],
            'users.addClientRoles' => [static fn (RealmAdmin $a) => $a->users()->addClientRoles('u1', 'c1', $roles), '{}', ["POST {$mapped}clients/c1"]],
            'users.removeClientRoles' => [static fn (RealmAdmin $a) => $a->users()->removeClientRoles('u1', 'c1', $roles), '{}', ["DELETE {$mapped}clients/c1"]],
            'users.resetPassword' => [static fn (RealmAdmin $a) => $a->users()->resetPassword('u1', 'example-fake-password-1', false), '{}', ['PUT users/u1/reset-password']],
            'users.credentials' => [static fn (RealmAdmin $a) => $a->users()->credentials('u1'), '[]', ['GET users/u1/credentials']],
            'users.deleteCredential' => [static fn (RealmAdmin $a) => $a->users()->deleteCredential('u1', 'k1'), '{}', ['DELETE users/u1/credentials/k1']],
            'users.sessions' => [static fn (RealmAdmin $a) => $a->users()->sessions('u1'), '[]', ['GET users/u1/sessions']],
            'users.logout' => [static fn (RealmAdmin $a) => $a->users()->logout('u1'), '{}', ['POST users/u1/logout']],
            // import re-reads what it created — from the view's own collection too
            'clients.import' => [static fn (RealmAdmin $a) => $a->clients()->import(new Client(clientId: 'app', id: 'c1')), '{"id":"c1"}', ['POST clients', 'GET clients/c1']],
            'clients.get' => [static fn (RealmAdmin $a) => $a->clients()->get('c1'), '{"id":"c1"}', ['GET clients/c1']],
            'clients.all' => [static fn (RealmAdmin $a) => $a->clients()->all(), '[]', ['GET clients']],
            'clients.delete' => [static fn (RealmAdmin $a) => $a->clients()->delete('c1'), '{}', ['DELETE clients/c1']],
            'clients.update' => [static fn (RealmAdmin $a) => $a->clients()->update('c1', new Client(clientId: 'app')), '{}', ['PUT clients/c1']],
            'clients.roles' => [static fn (RealmAdmin $a) => $a->clients()->roles('c1'), '[]', ['GET clients/c1/roles']],
            'clients.getRole' => [static fn (RealmAdmin $a) => $a->clients()->getRole('c1', 'reader'), '{"id":"rid"}', ['GET clients/c1/roles/reader']],
            'clients.createRole' => [static fn (RealmAdmin $a) => $a->clients()->createRole('c1', $role), '{}', ['POST clients/c1/roles']],
            'clients.updateRole' => [static fn (RealmAdmin $a) => $a->clients()->updateRole('c1', 'reader', $role), '{}', ['PUT clients/c1/roles/reader']],
            'clients.deleteRole' => [static fn (RealmAdmin $a) => $a->clients()->deleteRole('c1', 'reader'), '{}', ['DELETE clients/c1/roles/reader']],
            'clients.getSecret' => [static fn (RealmAdmin $a) => $a->clients()->getSecret('c1'), '{"type":"secret"}', ['GET clients/c1/client-secret']],
            'clients.regenerateSecret' => [static fn (RealmAdmin $a) => $a->clients()->regenerateSecret('c1'), '{"type":"secret"}', ['POST clients/c1/client-secret']],
            'roles.create' => [static fn (RealmAdmin $a) => $a->roles()->create($role), '{}', ['POST roles']],
            'roles.get' => [static fn (RealmAdmin $a) => $a->roles()->get('reader'), '{"id":"rid"}', ['GET roles/reader']],
            'roles.all' => [static fn (RealmAdmin $a) => $a->roles()->all(), '[]', ['GET roles']],
            'roles.delete' => [static fn (RealmAdmin $a) => $a->roles()->delete('reader'), '{}', ['DELETE roles/reader']],
            'roles.update' => [static fn (RealmAdmin $a) => $a->roles()->update('reader', $role), '{}', ['PUT roles/reader']],
            'groups.create' => [static fn (RealmAdmin $a) => $a->groups()->create(new Group(name: 'g')), '{}', ['POST groups']],
            'groups.get' => [static fn (RealmAdmin $a) => $a->groups()->get('g1'), '{"id":"g1"}', ['GET groups/g1']],
            'groups.all' => [static fn (RealmAdmin $a) => $a->groups()->all(), '[]', ['GET groups']],
            'groups.members' => [static fn (RealmAdmin $a) => $a->groups()->members('g1'), '[]', ['GET groups/g1/members']],
            'groups.delete' => [static fn (RealmAdmin $a) => $a->groups()->delete('g1'), '{}', ['DELETE groups/g1']],
            'groups.update' => [static fn (RealmAdmin $a) => $a->groups()->update('g1', new Group(name: 'g')), '{}', ['PUT groups/g1']],
        ];
    }

    /** @return list<string> the admin requests sent, as `METHOD raw-path[?query]` */
    private static function sent(): array
    {
        return array_map(static fn (array $r): string => $r[0] . ' ' . $r[1] . ($r[3] === '' ? '' : '?' . $r[3]), self::adminRequests());
    }

    /** @return list<string> the raw paths of the token grants */
    private static function grantPaths(): array
    {
        $paths = array_map(static fn (array $r): string => $r[1], self::requests());

        return array_values(array_filter($paths, static fn (string $p): bool => str_ends_with($p, '/protocol/openid-connect/token')));
    }

    /** @return list<?string> */
    private static function bearers(): array
    {
        return array_map(static fn (array $r): ?string => $r[2], self::adminRequests());
    }

    private static function adminOf(string $realm): AdminClient
    {
        return KeycloakClient::create(new KeycloakConfig('http://127.0.0.1:' . self::$port, $realm, 'c', 's', readTimeout: 10.0))->admin();
    }

    /** The table is every public method of the four resources — a new one stops here until it has a row. */
    public function testTheTableIsEveryPublicMethodOfTheFourResources(): void
    {
        $declared = [];
        foreach (self::RESOURCES as $name => $class) {
            foreach ((new \ReflectionClass($class))->getMethods(\ReflectionMethod::IS_PUBLIC) as $method) {
                if (!str_starts_with($method->getName(), '__')) {
                    $declared[] = $name . '.' . $method->getName();
                }
            }
        }
        self::assertEqualsCanonicalizing($declared, array_keys(self::calls()));
    }

    public function testEveryMethodGoesToTheOtherRealmWithTheConfiguredRealmsToken(): void
    {
        $token = self::jwt('a');
        $admin = self::admin();
        $other = $admin->forRealm(self::OTHER);
        self::assertSame([], self::requests(), 'forRealm sent a request');

        $expected = [];
        foreach (self::calls() as [$call, $answer, $requests]) {
            self::serve($token, 200, $answer);
            $call($other);
            foreach ($requests as $request) {
                [$method, $target] = explode(' ', $request, 2);
                $expected[] = $method . ' ' . self::OTHER_PATH . $target;
            }
        }
        // The client's own calls still go to the configured realm after the view was used.
        self::serve($token, 200, '[]');
        $admin->users()->search();
        $admin->clients()->all();
        $admin->roles()->all();
        $admin->groups()->all();
        array_push($expected, 'GET /admin/realms/r/users', 'GET /admin/realms/r/clients', 'GET /admin/realms/r/roles', 'GET /admin/realms/r/groups');

        self::assertSame($expected, self::sent());
        self::assertSame([self::GRANT_PATH], self::grantPaths(), 'one grant for both realms, in the configured one');
        self::assertSame(['Bearer ' . $token], array_values(array_unique(self::bearers())));
    }

    /** The name is encoded by the rule a configured realm is — the request equals that of a client configured with it. */
    public function testTheRealmNameIsEncodedAsAConfiguredRealmIs(): void
    {
        self::serve(self::jwt('a'), 200, '[]');
        $admin = self::admin();
        foreach ([self::OTHER, 'a;b=c', '%2e%2e', "s'", '...', 'a?b#c'] as $name) {
            self::forgetRequests();
            self::adminOf($name)->users()->search();
            $admin->forRealm($name)->users()->search();
            $sent = self::sent();
            self::assertCount(2, $sent, $name);
            self::assertSame($sent[0], $sent[1], $name);
        }
    }

    /** @return array<string, array{string}> */
    public static function refusedNames(): array
    {
        return ['empty' => [''], 'blank' => [' '], 'dot' => ['.'], 'dot-dot' => ['..'], 'not UTF-8' => ["\xff"]];
    }

    #[DataProvider('refusedNames')]
    public function testANameTheConfigRefusesIsRefusedAlikeBeforeAnyRequest(string $name): void
    {
        $admin = self::admin();
        $refusal = static function (\Closure $call): ?string {
            try {
                $call();
            } catch (KeycloakConfigError $e) {
                return $e->getMessage();
            }

            return null;
        };

        $wanted = $refusal(static fn () => new KeycloakConfig('http://127.0.0.1', $name, 'c', 's'));
        self::assertNotNull($wanted);
        self::assertSame($wanted, $refusal(static fn () => $admin->forRealm($name)));
        self::assertSame([], self::requests());
    }

    /** Views and the client's own resources held at the same time and used in turn — each keeps its realm. */
    public function testRealmsUsedInTurnDoNotMix(): void
    {
        self::serve(self::jwt('a'), 200, '[]');
        $admin = self::admin();
        $held = ['r' => $admin->users(), 'a' => $admin->forRealm('a')->users(), 'b' => $admin->forRealm('b')->users()];
        $expected = [];
        foreach (['r', 'a', 'b', 'a', 'r', 'b'] as $realm) {
            $held[$realm]->search();
            $expected[] = "GET /admin/realms/$realm/users";
        }

        self::assertSame($expected, self::sent());
        self::assertSame(1, self::grants());
    }

    /** A 401 through the view drops the shared token — the next call, even the client's own, sends a new one. */
    public function testA401ThroughTheViewInvalidatesTheSharedToken(): void
    {
        [$a, $b] = [self::jwt('a'), self::jwt('b')];
        $admin = self::admin();
        $other = $admin->forRealm(self::OTHER);
        self::serve($a, 401, '{"error":"HTTP 401 Unauthorized"}');
        $status = null;
        try {
            $other->roles()->all();
        } catch (KeycloakAdminError $e) {
            $status = $e->getStatusCode();
        }
        self::assertSame(401, $status);

        self::serve($b, 200, '[]');
        $admin->roles()->all();
        $other->roles()->all();

        self::assertSame(['Bearer ' . $a, 'Bearer ' . $b, 'Bearer ' . $b], self::bearers());
        self::assertSame([self::GRANT_PATH, self::GRANT_PATH], self::grantPaths());
    }

    /** The view has the four resources only (no realm collection, no `raw()`), and its dump prints the realm at most. */
    public function testTheViewHasTheFourResourcesOnlyAndItsDumpPrintsTheRealm(): void
    {
        self::serve(self::jwt('a'), 200, '[]');
        $other = self::admin()->forRealm('other');
        $other->users()->search();   // a token is cached now

        $methods = array_filter(get_class_methods($other), static fn (string $m): bool => !str_starts_with($m, '__'));
        self::assertEqualsCanonicalizing(['users', 'clients', 'roles', 'groups'], array_values($methods));
        self::assertSame(['realm' => 'other'], $other->__debugInfo());
        self::assertStringNotContainsString(self::jwt('a'), print_r($other, true));
    }
}
