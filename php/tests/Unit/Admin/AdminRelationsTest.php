<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit\Admin;

use Fschmtt\Keycloak\Collection\RoleCollection;
use Fschmtt\Keycloak\Http\Criteria;
use Fschmtt\Keycloak\Representation\Role;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Xzawed\Keycloak\Admin\AdminClient;
use Xzawed\Keycloak\Exception\KeycloakAdminError;
use Xzawed\Keycloak\Exception\KeycloakConflictError;
use Xzawed\Keycloak\Exception\KeycloakForbiddenError;
use Xzawed\Keycloak\Exception\KeycloakNotFoundError;
use Xzawed\Keycloak\Exception\KeycloakTransportError;
use Xzawed\Keycloak\Internal\EncodableBody;

/**
 * The user ↔ realm role mapping and user ↔ group membership calls — `users()->realmRoles · addRealmRoles · removeRealmRoles ·
 * groups · joinGroup · leaveGroup` and `groups()->members`. Each sends one admin request: the method, the raw path (ids as
 * one encoded segment each — `AdminPathSegmentTest` covers the hostile values), the query and the body asserted exactly.
 * Driven over the real stack against the fake Keycloak (`FakeBearerIdp`).
 */
final class AdminRelationsTest extends TestCase
{
    use FakeBearerIdp;

    private const USER = '/admin/realms/r/users/u%201';

    protected function setUp(): void
    {
        self::forgetRequests();
    }

    private static function roles(): RoleCollection
    {
        return new RoleCollection([new Role(id: 'rid-1', name: 'reader'), new Role(id: 'rid-2', name: 'writer')]);
    }

    /**
     * The one admin request the call sent — [method, raw path, raw query, body].
     *
     * @return array{string, string, string, string}
     */
    private static function onlyAdminRequest(): array
    {
        $out = [];
        $log = @file(self::$dir . '/requests.log', FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES);
        foreach ($log === false ? [] : $log as $line) {
            $r = json_decode($line, true);
            if (\is_array($r) && \is_string($r[0] ?? null) && \is_string($r[1] ?? null) && str_starts_with($r[1], '/admin/')) {
                $out[] = [$r[0], $r[1], \is_string($r[3] ?? null) ? $r[3] : '', \is_string($r[4] ?? null) ? (string) hex2bin($r[4]) : ''];
            }
        }
        self::assertCount(1, $out, 'exactly one admin request: ' . json_encode($out));

        return $out[0];
    }

    /** The body is the roles as a JSON array of representations, as given (id and name both carried). */
    private static function assertRolesBody(string $body): void
    {
        $got = json_decode($body, true);
        self::assertIsArray($got, "body is not JSON: $body");
        self::assertSame(
            [['id' => 'rid-1', 'name' => 'reader'], ['id' => 'rid-2', 'name' => 'writer']],
            array_map(static fn (mixed $r): array => \is_array($r) ? array_intersect_key($r, ['id' => 1, 'name' => 1]) : [], $got),
            "body = $body",
        );
    }

    public function testRealmRolesGetsTheDirectRealmMappings(): void
    {
        self::serve(self::jwt('a'), 200, '[{"id":"rid-1","name":"reader"}]');

        $roles = self::admin()->users()->realmRoles('u 1');

        self::assertSame(['GET', self::USER . '/role-mappings/realm', '', ''], self::onlyAdminRequest());
        self::assertSame(1, $roles->count());
        $role = $roles->first();
        self::assertInstanceOf(Role::class, $role);
        self::assertSame(['id' => 'rid-1', 'name' => 'reader'], array_intersect_key($role->jsonSerialize(), ['id' => 1, 'name' => 1]));
    }

    public function testAddRealmRolesPostsTheRepresentations(): void
    {
        self::serve(self::jwt('a'), 200, '[]');

        self::admin()->users()->addRealmRoles('u 1', self::roles());

        [$method, $path, $query, $body] = self::onlyAdminRequest();
        self::assertSame(['POST', self::USER . '/role-mappings/realm', ''], [$method, $path, $query]);
        self::assertRolesBody($body);
    }

    public function testRemoveRealmRolesDeletesWithTheRepresentationsAsBody(): void
    {
        self::serve(self::jwt('a'), 200, '[]');

        self::admin()->users()->removeRealmRoles('u 1', self::roles());

        [$method, $path, $query, $body] = self::onlyAdminRequest();
        self::assertSame(['DELETE', self::USER . '/role-mappings/realm', ''], [$method, $path, $query]);
        self::assertRolesBody($body);
    }

    /**
     * An empty role list still sends its body, the empty JSON array: Keycloak 26.6 answers a `DELETE …/role-mappings/realm` that
     * has no body by removing EVERY direct mapping. (A null list cannot be passed — the parameter type refuses it.)
     */
    public function testRealmRoleWritesSendAnEmptyListAsAnEmptyArray(): void
    {
        $writes = [
            'POST' => static fn (AdminClient $a) => $a->users()->addRealmRoles('u 1', new RoleCollection()),
            'DELETE' => static fn (AdminClient $a) => $a->users()->removeRealmRoles('u 1', new RoleCollection()),
        ];
        foreach ($writes as $method => $call) {
            self::forgetRequests();
            self::serve(self::jwt('a'), 200, '[]');
            $call(self::admin());
            self::assertSame([$method, self::USER . '/role-mappings/realm', '', '[]'], self::onlyAdminRequest());
        }
    }

    public function testGroupsSendsTheCriteria(): void
    {
        self::serve(self::jwt('a'), 200, '[{"id":"g1","name":"staff"}]');

        $groups = self::admin()->users()->groups('u 1', new Criteria(['first' => 5, 'max' => 7]));

        self::assertSame(['GET', self::USER . '/groups', 'first=5&max=7', ''], self::onlyAdminRequest());
        self::assertSame('g1', $groups->first()?->getId());
    }

    public function testGroupsWithoutCriteriaSendsNoQuery(): void
    {
        self::serve(self::jwt('a'), 200, '[]');

        self::assertSame(0, self::admin()->users()->groups('u 1')->count());
        self::assertSame(['GET', self::USER . '/groups', '', ''], self::onlyAdminRequest());
    }

    public function testJoinGroupPutsTheMembership(): void
    {
        self::serve(self::jwt('a'), 200, '[]');

        self::admin()->users()->joinGroup('u 1', 'g?1');

        self::assertSame(['PUT', self::USER . '/groups/g%3F1', '', ''], self::onlyAdminRequest());
    }

    public function testLeaveGroupDeletesTheMembership(): void
    {
        self::serve(self::jwt('a'), 200, '[]');

        self::admin()->users()->leaveGroup('u 1', 'g?1');

        self::assertSame(['DELETE', self::USER . '/groups/g%3F1', '', ''], self::onlyAdminRequest());
    }

    public function testMembersSendsTheCriteria(): void
    {
        self::serve(self::jwt('a'), 200, '[{"id":"u1","username":"alice"}]');

        $users = self::admin()->groups()->members('g/1', new Criteria(['first' => 2, 'max' => 3]));

        self::assertSame(['GET', '/admin/realms/r/groups/g%2F1/members', 'first=2&max=3', ''], self::onlyAdminRequest());
        self::assertSame('alice', $users->first()?->getUsername());
    }

    /** @return array<string, array{\Closure(AdminClient): mixed, bool}> [call, is a read] */
    private static function calls(): array
    {
        return [
            'users.realmRoles' => [static fn (AdminClient $a) => $a->users()->realmRoles('u1'), true],
            'users.addRealmRoles' => [static fn (AdminClient $a) => $a->users()->addRealmRoles('u1', self::roles()), false],
            'users.removeRealmRoles' => [static fn (AdminClient $a) => $a->users()->removeRealmRoles('u1', self::roles()), false],
            'users.groups' => [static fn (AdminClient $a) => $a->users()->groups('u1'), true],
            'users.joinGroup' => [static fn (AdminClient $a) => $a->users()->joinGroup('u1', 'g1'), false],
            'users.leaveGroup' => [static fn (AdminClient $a) => $a->users()->leaveGroup('u1', 'g1'), false],
            'groups.members' => [static fn (AdminClient $a) => $a->groups()->members('g1'), true],
        ];
    }

    /** @return array<string, array{string, int, class-string<KeycloakAdminError>}> */
    public static function errorRows(): array
    {
        $rows = [];
        foreach (array_keys(self::calls()) as $name) {
            foreach ([404 => KeycloakNotFoundError::class, 409 => KeycloakConflictError::class, 403 => KeycloakForbiddenError::class] as $status => $class) {
                $rows["$name · $status"] = [$name, $status, $class];
            }
        }

        return $rows;
    }

    /**
     * A 404 from Keycloak (an unknown user, group or role) is `KeycloakNotFoundError`, as for every facade call; 409 and 403 too.
     *
     * @param class-string<KeycloakAdminError> $class
     */
    #[DataProvider('errorRows')]
    public function testErrorStatusesAreTranslated(string $name, int $status, string $class): void
    {
        [$call, $read] = self::calls()[$name];
        self::serve(self::jwt('a'), $read ? $status : 200, $read ? '{"error":"x"}' : '[]', writeStatus: $read ? 204 : $status);

        try {
            $call(self::admin());
            self::fail("$name: HTTP $status was not an error");
        } catch (KeycloakAdminError $e) {
            self::assertInstanceOf($class, $e);
            self::assertSame($status, $e->getStatusCode());
            self::assertSame("admin request failed: HTTP $status", $e->getMessage());
        }
        self::onlyAdminRequest();
    }

    /** The control for the cells above — the same calls succeed when the server answers 2xx. */
    public function testTheCallsSucceedOn2xx(): void
    {
        foreach (self::calls() as $name => [$call]) {
            self::forgetRequests();
            self::serve(self::jwt('a'), 200, '[]');
            $call(self::admin());
            self::onlyAdminRequest();
            self::addToAssertionCount(1);
        }
    }

    /** A role list JSON cannot carry is refused before any admin request, as every write's body (`EncodableBody`). */
    public function testRoleWritesRefuseAnUnencodableBody(): void
    {
        $bad = new RoleCollection([new Role(name: "a\xFF")]);
        $writes = [
            'addRealmRoles' => static fn (AdminClient $a) => $a->users()->addRealmRoles('u1', $bad),
            'removeRealmRoles' => static fn (AdminClient $a) => $a->users()->removeRealmRoles('u1', $bad),
        ];
        foreach ($writes as $method => $call) {
            self::forgetRequests();
            self::serve(self::jwt('a'), 200, '[]');
            try {
                $call(self::admin());
                self::fail("$method: an unencodable role was sent");
            } catch (KeycloakTransportError $e) {
                self::assertSame(EncodableBody::MESSAGE, $e->getMessage());
            }
            self::assertSame([], self::adminRequests(), "$method sent an admin request");
        }
    }
}
