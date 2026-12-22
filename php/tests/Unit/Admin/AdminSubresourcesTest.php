<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Unit\Admin;

use Fschmtt\Keycloak\Collection\RoleCollection;
use Fschmtt\Keycloak\Representation\Representation;
use Fschmtt\Keycloak\Representation\Role;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Xzawed\Keycloak\Admin\AdminClient;
use Xzawed\Keycloak\Exception\KeycloakAdminError;
use Xzawed\Keycloak\Exception\KeycloakConflictError;
use Xzawed\Keycloak\Exception\KeycloakException;
use Xzawed\Keycloak\Exception\KeycloakForbiddenError;
use Xzawed\Keycloak\Exception\KeycloakNotFoundError;
use Xzawed\Keycloak\Exception\KeycloakTransportError;
use Xzawed\Keycloak\Internal\EncodableBody;

/**
 * The calls under one client and one user — `clients()->roles · getRole · createRole · updateRole · deleteRole · getSecret ·
 * regenerateSecret` and `users()->clientRoles · addClientRoles · removeClientRoles · resetPassword · credentials ·
 * deleteCredential · sessions · logout`. Each sends one admin request: the method, the raw path (`AdminPathSegmentTest` covers
 * the hostile values), the query, the body and what is returned are asserted exactly. Driven over the real stack against the
 * fake Keycloak (`FakeBearerIdp`).
 */
final class AdminSubresourcesTest extends TestCase
{
    use FakeBearerIdp;

    private const CLIENT = '/admin/realms/r/clients/c%201';
    private const USER = '/admin/realms/r/users/u%201';
    private const MAPPING = self::USER . '/role-mappings/clients/c%2F1';
    private const ROLE = '{"id":"rid-1","name":"reader"}';
    /** Fake values — nothing real is behind them. */
    private const PASSWORD = 'example-fake-password-1';
    private const CLIENT_SECRET = 'example-fake-value-2';

    protected function setUp(): void
    {
        ini_set('zend.exception_ignore_args', '0');   // trace arguments are what a dump would print
        self::forgetRequests();
    }

    private static function roles(): RoleCollection
    {
        return new RoleCollection([new Role(id: 'rid-1', name: 'reader'), new Role(id: 'rid-2', name: 'writer')]);
    }

    /**
     * The one admin request the call sent — [method, raw path, raw query, body, Content-Length (null: no such header)].
     *
     * @return array{string, string, string, string, ?string}
     */
    private static function onlyAdminRequest(): array
    {
        $out = [];
        $log = @file(self::$dir . '/requests.log', FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES);
        foreach ($log === false ? [] : $log as $line) {
            $r = json_decode($line, true);
            if (\is_array($r) && \is_string($r[0] ?? null) && \is_string($r[1] ?? null) && str_starts_with($r[1], '/admin/')) {
                $out[] = [$r[0], $r[1], \is_string($r[3] ?? null) ? $r[3] : '', \is_string($r[4] ?? null) ? (string) hex2bin($r[4]) : '', \is_string($r[5] ?? null) ? $r[5] : null];
            }
        }
        self::assertCount(1, $out, 'exactly one admin request: ' . json_encode($out));

        return $out[0];
    }

    /**
     * What a call returned, as data — a representation's set members, a collection's list of them.
     */
    private static function data(mixed $returned): mixed
    {
        if ($returned instanceof Representation) {
            return array_filter($returned->jsonSerialize(), static fn (mixed $v): bool => $v !== null);
        }
        if ($returned instanceof \Traversable) {
            return array_map(self::data(...), iterator_to_array($returned, false));
        }

        return $returned;
    }

    /**
     * call → [the call, a read's 2xx body (null: a write), method, raw path, the JSON the body must hold (null: no body), what
     * the call returns].
     *
     * @return array<string, array{\Closure(AdminClient): mixed, ?string, string, string, mixed, mixed}>
     */
    private static function calls(): array
    {
        $role = ['id' => 'rid-1', 'name' => 'reader'];
        $roles = [$role, ['id' => 'rid-2', 'name' => 'writer']];
        $secret = '{"type":"secret","value":"' . self::CLIENT_SECRET . '"}';
        $session = ['id' => 's1', 'username' => 'alice', 'userId' => 'u1', 'start' => 1700000000000, 'rememberMe' => false, 'clients' => ['c1' => 'app']];

        return [
            'clients.roles' => [static fn (AdminClient $a) => $a->clients()->roles('c 1'), '[' . self::ROLE . ']', 'GET', self::CLIENT . '/roles', null, [$role]],
            'clients.getRole' => [static fn (AdminClient $a) => $a->clients()->getRole('c 1', 'a/b role'), self::ROLE, 'GET', self::CLIENT . '/roles/a%2Fb%20role', null, $role],
            'clients.createRole' => [static fn (AdminClient $a) => $a->clients()->createRole('c 1', new Role(name: 'reader')), null, 'POST', self::CLIENT . '/roles', ['name' => 'reader'], null],
            // The path holds the current name and the body the new one — that is what makes it a rename.
            'clients.updateRole' => [static fn (AdminClient $a) => $a->clients()->updateRole('c 1', 'old/name', new Role(name: 'new/name')), null, 'PUT', self::CLIENT . '/roles/old%2Fname', ['name' => 'new/name'], null],
            'clients.deleteRole' => [static fn (AdminClient $a) => $a->clients()->deleteRole('c 1', 'a/b role'), null, 'DELETE', self::CLIENT . '/roles/a%2Fb%20role', null, null],
            'clients.getSecret' => [static fn (AdminClient $a) => $a->clients()->getSecret('c 1'), $secret, 'GET', self::CLIENT . '/client-secret', null, ['type' => 'secret', 'value' => self::CLIENT_SECRET]],
            'clients.regenerateSecret' => [static fn (AdminClient $a) => $a->clients()->regenerateSecret('c 1'), $secret, 'POST', self::CLIENT . '/client-secret', null, ['type' => 'secret', 'value' => self::CLIENT_SECRET]],
            'users.clientRoles' => [static fn (AdminClient $a) => $a->users()->clientRoles('u 1', 'c/1'), '[' . self::ROLE . ']', 'GET', self::MAPPING, null, [$role]],
            'users.addClientRoles' => [static fn (AdminClient $a) => $a->users()->addClientRoles('u 1', 'c/1', self::roles()), null, 'POST', self::MAPPING, $roles, null],
            'users.removeClientRoles' => [static fn (AdminClient $a) => $a->users()->removeClientRoles('u 1', 'c/1', self::roles()), null, 'DELETE', self::MAPPING, $roles, null],
            'users.resetPassword' => [static fn (AdminClient $a) => $a->users()->resetPassword('u 1', self::PASSWORD, true), null, 'PUT', self::USER . '/reset-password', ['type' => 'password', 'value' => self::PASSWORD, 'temporary' => true], null],
            'users.credentials' => [static fn (AdminClient $a) => $a->users()->credentials('u 1'), '[{"id":"cr1","type":"password"}]', 'GET', self::USER . '/credentials', null, [['id' => 'cr1', 'type' => 'password']]],
            'users.deleteCredential' => [static fn (AdminClient $a) => $a->users()->deleteCredential('u 1', 'cr/1'), null, 'DELETE', self::USER . '/credentials/cr%2F1', null, null],
            'users.sessions' => [static fn (AdminClient $a) => $a->users()->sessions('u 1'), '[' . json_encode($session) . ']', 'GET', self::USER . '/sessions', null, [$session]],
            'users.logout' => [static fn (AdminClient $a) => $a->users()->logout('u 1'), null, 'POST', self::USER . '/logout', null, null],
        ];
    }

    /** @return array<string, array{string}> */
    public static function callRows(): array
    {
        $rows = [];
        foreach (array_keys(self::calls()) as $name) {
            $rows[$name] = [$name];
        }

        return $rows;
    }

    #[DataProvider('callRows')]
    public function testTheCallSendsItsOneRequestAndReturnsTheAnswer(string $name): void
    {
        [$call, $answer, $method, $path, $body, $returns] = self::calls()[$name];
        self::serve(self::jwt('a'), 200, $answer ?? '[]');

        $returned = $call(self::admin());

        [$gotMethod, $gotPath, $gotQuery, $gotBody, $length] = self::onlyAdminRequest();
        self::assertSame([$method, $path, ''], [$gotMethod, $gotPath, $gotQuery]);
        if ($body === null) {
            self::assertSame('', $gotBody);
            // A POST without a body says so (`Content-Length: 0`), as Guzzle sends for every one.
            self::assertSame($method === 'POST' ? '0' : null, $method === 'POST' ? $length : null);
        } else {
            self::assertSame($body, self::withoutNulls(json_decode($gotBody, true)), "body = $gotBody");
        }
        self::assertSame($returns, self::data($returned));
    }

    /** The members a representation leaves unset are sent as `null` — dropped here, one level down a list too. */
    private static function withoutNulls(mixed $json): mixed
    {
        if (!\is_array($json)) {
            return $json;
        }

        return array_map(static fn (mixed $v): mixed => \is_array($v) ? self::withoutNulls($v) : $v, array_filter($json, static fn (mixed $v): bool => $v !== null));
    }

    /** The body is exactly these three members, whichever way `temporary` goes. */
    public function testResetPasswordSendsExactlyThreeMembers(): void
    {
        foreach (['true' => true, 'false' => false] as $literal => $temporary) {
            self::forgetRequests();
            self::serve(self::jwt('a'), 200, '[]');
            self::admin()->users()->resetPassword('u 1', self::PASSWORD, $temporary);
            self::assertSame('{"type":"password","value":"' . self::PASSWORD . '","temporary":' . $literal . '}', self::onlyAdminRequest()[3]);
        }
    }

    /** `updateRole` keeps the two names apart: the new name is in the body only, the current one in the path only. */
    public function testUpdateRoleIsARename(): void
    {
        self::serve(self::jwt('a'), 200, '[]');

        self::admin()->clients()->updateRole('c 1', 'before', new Role(id: 'rid-1', name: 'after'));

        [, $path, , $body] = self::onlyAdminRequest();
        self::assertSame(self::CLIENT . '/roles/before', $path);
        self::assertStringContainsString('"name":"after"', $body);
        self::assertStringNotContainsString('before', $body);
    }

    /** As `AdminRelationsTest::testRealmRoleWritesSendAnEmptyListAsAnEmptyArray` — a DELETE without a body would remove every mapping. */
    public function testClientRoleWritesSendAnEmptyListAsAnEmptyArray(): void
    {
        $writes = [
            'POST' => static fn (AdminClient $a) => $a->users()->addClientRoles('u 1', 'c/1', new RoleCollection()),
            'DELETE' => static fn (AdminClient $a) => $a->users()->removeClientRoles('u 1', 'c/1', new RoleCollection()),
        ];
        foreach ($writes as $method => $call) {
            self::forgetRequests();
            self::serve(self::jwt('a'), 200, '[]');
            $call(self::admin());
            self::assertSame([$method, self::MAPPING, '', '[]'], \array_slice(self::onlyAdminRequest(), 0, 4));
        }
    }

    /** A public client's credential has no value — Keycloak answers `{"type":"secret"}`. */
    public function testGetSecretOfAPublicClientHasNoValue(): void
    {
        self::serve(self::jwt('a'), 200, '{"type":"secret"}');

        self::assertNull(self::admin()->clients()->getSecret('c 1')->getValue());
    }

    /** @return array<string, array{string, int, class-string<KeycloakAdminError>}> */
    public static function errorRows(): array
    {
        $rows = [];
        foreach (array_keys(self::calls()) as $name) {
            foreach ([404 => KeycloakNotFoundError::class, 409 => KeycloakConflictError::class, 403 => KeycloakForbiddenError::class, 302 => KeycloakAdminError::class] as $status => $class) {
                $rows["$name · $status"] = [$name, $status, $class];
            }
        }

        return $rows;
    }

    /**
     * A 302 is no answer either — of `regenerateSecret`'s POST too.
     *
     * @param class-string<KeycloakAdminError> $class
     */
    #[DataProvider('errorRows')]
    public function testErrorStatusesAreTranslated(string $name, int $status, string $class): void
    {
        [$call, $answer] = self::calls()[$name];
        $read = $answer !== null;
        self::serve(self::jwt('a'), $read ? $status : 200, $read ? '{"error":"x"}' : '[]', writeStatus: $read ? 204 : $status);

        try {
            $call(self::admin());
            self::fail("$name: HTTP $status was not an error");
        } catch (KeycloakAdminError $e) {
            self::assertSame($class, $e::class);
            self::assertSame($status, $e->getStatusCode());
            self::assertSame("admin request failed: HTTP $status", $e->getMessage());
        }
        self::onlyAdminRequest();
    }

    /**
     * The calls that take two path values judge them in path order, before the body: each pair breaks both, in two ways that
     * have their own message.
     */
    public function testTheFirstPathValueIsJudgedFirst(): void
    {
        $bad = new Role(name: "a\xFF");
        $calls = [
            'getRole' => static fn (AdminClient $a, string $x, string $y) => $a->clients()->getRole($x, $y),
            'updateRole' => static fn (AdminClient $a, string $x, string $y) => $a->clients()->updateRole($x, $y, $bad),
            'deleteRole' => static fn (AdminClient $a, string $x, string $y) => $a->clients()->deleteRole($x, $y),
            'clientRoles' => static fn (AdminClient $a, string $x, string $y) => $a->users()->clientRoles($x, $y),
            'addClientRoles' => static fn (AdminClient $a, string $x, string $y) => $a->users()->addClientRoles($x, $y, new RoleCollection([$bad])),
            'removeClientRoles' => static fn (AdminClient $a, string $x, string $y) => $a->users()->removeClientRoles($x, $y, new RoleCollection([$bad])),
            'deleteCredential' => static fn (AdminClient $a, string $x, string $y) => $a->users()->deleteCredential($x, $y),
        ];
        $dot = 'admin request failed: a path segment cannot be "." or ".."';
        $bytes = 'admin request failed: a path segment has no valid UTF-8 encoding';
        foreach ($calls as $method => $call) {
            self::forgetRequests();
            self::serve(self::jwt('a'), 200, '[]');
            self::assertSame($dot, self::failure(static fn (AdminClient $a) => $call($a, '..', "\xFF"))->getMessage(), $method);
            self::assertSame($bytes, self::failure(static fn (AdminClient $a) => $call($a, "\xFF", '..'))->getMessage(), $method);
            self::assertSame([], self::adminRequests(), "$method sent an admin request");
        }
    }

    /** A body JSON cannot carry is refused before any admin request, as every write's body (`EncodableBody`). */
    public function testWritesRefuseAnUnencodableBody(): void
    {
        $bad = "a\xFF";
        $writes = [
            'createRole' => static fn (AdminClient $a) => $a->clients()->createRole('c1', new Role(name: $bad)),
            'updateRole' => static fn (AdminClient $a) => $a->clients()->updateRole('c1', 'n', new Role(name: $bad)),
            'addClientRoles' => static fn (AdminClient $a) => $a->users()->addClientRoles('u1', 'c1', new RoleCollection([new Role(name: $bad)])),
            'removeClientRoles' => static fn (AdminClient $a) => $a->users()->removeClientRoles('u1', 'c1', new RoleCollection([new Role(name: $bad)])),
            'resetPassword' => static fn (AdminClient $a) => $a->users()->resetPassword('u1', self::PASSWORD . $bad, false),
        ];
        foreach ($writes as $method => $call) {
            self::forgetRequests();
            self::serve(self::jwt('a'), 200, '[]');
            $e = self::failure($call);
            self::assertInstanceOf(KeycloakTransportError::class, $e, $method);
            self::assertSame(EncodableBody::MESSAGE, $e->getMessage());
            self::assertNotPrinted(self::PASSWORD, $e);
            self::assertSame([], self::adminRequests(), "$method sent an admin request");
        }
    }

    /**
     * cell → [the call, status, the answer's body, the value that must not be printed].
     *
     * @return array<string, array{\Closure(AdminClient): mixed, int, string, string}>
     */
    private static function secretCells(): array
    {
        $reset = static fn (AdminClient $a) => $a->users()->resetPassword('u1', self::PASSWORD, false);
        $truncated = '{"type":"secret","value":"' . self::CLIENT_SECRET . '"';

        return [
            'resetPassword · 400 the realm policy' => [$reset, 400, '{"error":"invalidPasswordMinLengthMessage","error_description":"Invalid password: minimum length 8."}', self::PASSWORD],
            'resetPassword · 500 echoing the password, JSON' => [$reset, 500, '{"error":"unknown_error","error_description":"failed on ' . self::PASSWORD . '"}', self::PASSWORD],
            'resetPassword · 500 echoing the password, no JSON' => [$reset, 500, 'failed on ' . self::PASSWORD, self::PASSWORD],
            'getSecret · 200 truncated' => [static fn (AdminClient $a) => $a->clients()->getSecret('c1'), 200, $truncated, self::CLIENT_SECRET],
            'regenerateSecret · 200 truncated' => [static fn (AdminClient $a) => $a->clients()->regenerateSecret('c1'), 200, $truncated, self::CLIENT_SECRET],
        ];
    }

    /** @return array<string, array{string}> only names go in — a value would ride in the trace arguments */
    public static function secretRows(): array
    {
        $rows = [];
        foreach (array_keys(self::secretCells()) as $cell) {
            $rows[$cell] = [$cell];
        }

        return $rows;
    }

    /** The password that was sent and the secret that came back are in no message, dump or cause of the error. */
    #[DataProvider('secretRows')]
    public function testTheErrorPrintsNeitherThePasswordNorTheSecret(string $cell): void
    {
        [$call, $status, $body, $hidden] = self::secretCells()[$cell];
        self::serve(self::jwt('a'), $status, $body, writeStatus: $status, writeBody: $body);

        $e = self::failure($call);

        self::assertInstanceOf(KeycloakAdminError::class, $e);
        self::assertSame($status === 200 ? null : $status, $e->getStatusCode());
        self::assertNotPrinted($hidden, $e);
        self::onlyAdminRequest();
    }

    /** ⚠️ The closure is hidden from this frame's trace arguments — it would print what the test holds, not what the SDK does. */
    private static function failure(#[\SensitiveParameter] \Closure $call): KeycloakException
    {
        try {
            $call(self::admin());
        } catch (KeycloakException $e) {
            return $e;
        }
        self::fail('the call did not fail');
    }

    private static function assertNotPrinted(string $hidden, KeycloakException $e): void
    {
        ob_start();
        var_dump($e);
        $printed = ['var_dump' => (string) ob_get_clean(), 'print_r' => print_r($e, true), '(string)' => (string) $e];
        for ($x = $e, $i = 0; $x !== null; $x = $x->getPrevious(), $i++) {
            $printed["message[$i]"] = $x->getMessage();
        }
        foreach ($printed as $how => $text) {
            // Its first eight characters too — a trace string cuts an argument at fifteen.
            self::assertFalse(str_contains($text, substr($hidden, 0, 8)), "$how prints the value");
        }
    }
}
