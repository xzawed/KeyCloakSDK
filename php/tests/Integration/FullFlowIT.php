<?php

declare(strict_types=1);

namespace Xzawed\Keycloak\Tests\Integration;

use Fschmtt\Keycloak\Collection\RoleCollection;
use Fschmtt\Keycloak\Http\Criteria;
use Fschmtt\Keycloak\Representation\Client as ClientRepresentation;
use Fschmtt\Keycloak\Representation\Group;
use Fschmtt\Keycloak\Representation\Realm;
use Fschmtt\Keycloak\Representation\Role;
use Fschmtt\Keycloak\Representation\User;
use GuzzleHttp\Client as GuzzleClient;
use PHPUnit\Framework\TestCase;
use Xzawed\Keycloak\Exception\KeycloakConflictError;
use Xzawed\Keycloak\Exception\KeycloakNotFoundError;
use Xzawed\Keycloak\KeycloakClient;
use Xzawed\Keycloak\KeycloakConfig;

/**
 * E2E — 실제 Keycloak 26.6 컨테이너(realm import)로 전 흐름 검증:
 * client-credentials 토큰 → validate(다중 aud) → introspect → user CRUD → delete 후 NotFound →
 * admin 다섯 자원(users·clients·realms·roles·groups)의 create/get/list/update/delete 성공 경로 → raw() 탈출구 스모크.
 *
 * users 는 testFullFlow 가 돈다(list = `search` — `findIdByUsername`). 나머지 넷은 자원마다 기록 하나의 생명주기다 —
 * 무작위 접미 이름으로 만들고 · 조회해 설정한 필드를 단언하고 · 목록에 드는지 보고 · 고친 뒤 다시 조회해 새 값을
 * 단언하고 · 지운 뒤 조회가 `KeycloakNotFoundError` 인지 본다. 단언이 실패해도 기록이 남지 않게 정리는 `finally` 가 한다.
 * realm 생성은 master 전용이라 realm 생명주기만 master 서비스계정으로 돈다({@see KeycloakContainerTrait} 의 상수).
 *
 * 컨테이너 라이프사이클은 {@see KeycloakContainerTrait}(docker CLI 폴백) 참고.
 */
final class FullFlowIT extends TestCase
{
    use KeycloakContainerTrait;

    private static KeycloakClient $client;

    public static function setUpBeforeClass(): void
    {
        self::startKeycloak();
        self::$client = KeycloakClient::create(new KeycloakConfig(
            serverUrl: self::$baseUrl,
            realm: 'it-realm',
            clientId: 'it-client',
            clientSecret: 'it-secret',
        ));
    }

    public static function tearDownAfterClass(): void
    {
        self::stopKeycloak();
    }

    public function testFullFlow(): void
    {
        // 1) client-credentials 토큰
        $token = self::$client->auth()->clientCredentialsToken();
        self::assertNotSame('', $token->accessToken);
        self::assertGreaterThan(0, $token->expiresIn);

        // 2) validate(자체강화 RS256 검증 — 실제 KC JWKS 조회, 다중 aud 수용, it-client 포함)
        $validated = self::$client->auth()->validate($token->accessToken);
        self::assertContains('it-client', $validated->audience);
        self::assertStringEndsWith('/realms/it-realm', $validated->issuer);

        // 3) introspect(RFC 7662)
        $introspected = self::$client->auth()->introspect($token->accessToken);
        self::assertTrue($introspected->active);

        // 4) user CRUD
        $users = self::$client->admin()->users();
        $username = 'php-it-' . bin2hex(random_bytes(4));
        $users->create(new User(username: $username, email: "{$username}@example.com", enabled: true));

        $userId = $users->findIdByUsername($username);
        self::assertNotNull($userId);
        self::assertSame($username, $users->get($userId)->getUsername());

        $updatedEmail = "upd-{$username}@example.com";
        $users->update($userId, $users->get($userId)->withEmail($updatedEmail));
        self::assertSame($updatedEmail, $users->get($userId)->getEmail());

        $users->delete($userId);

        // 5) delete 후 조회 → NotFound
        $this->expectException(KeycloakNotFoundError::class);
        $users->get($userId);
    }

    public function testAdminClientCrud(): void
    {
        $clients = self::$client->admin()->clients();
        $clientUuid = self::uuidV4();
        $clientId = 'php-it-client-' . bin2hex(random_bytes(4));

        try {
            // fschmtt의 import()는 POST 후 $client->getId()로 재-GET한다(Location 헤더 미사용) —
            // 따라서 id를 미리 생성해 넘겨야 한다(ClientsResource 문서화된 제약, Task 9와 동형).
            $imported = $clients->import(new ClientRepresentation(
                id: $clientUuid,
                clientId: $clientId,
                enabled: true,
                publicClient: true,
                protocol: 'openid-connect',
            ));
            self::assertSame($clientUuid, $imported->getId());
            self::assertSame($clientId, $imported->getClientId());

            $fetched = $clients->get($clientUuid);
            self::assertSame($clientId, $fetched->getClientId());

            // list — 방금 만든 client 의 uuid 가 목록에 든다.
            $listed = array_map(static fn (ClientRepresentation $c): ?string => $c->getId(), $clients->all()->all());
            self::assertContains($clientUuid, $listed);

            $clients->update($clientUuid, $fetched->withDescription('updated-by-it'));
            self::assertSame('updated-by-it', $clients->get($clientUuid)->getDescription());

            $clients->delete($clientUuid);

            $this->expectException(KeycloakNotFoundError::class);
            $clients->get($clientUuid);
        } finally {
            self::deleteIfPresent(static fn () => $clients->delete($clientUuid));
        }
    }

    public function testRoleLifecycle(): void
    {
        $roles = self::$client->admin()->roles();
        $roleName = 'php-it-role-' . bin2hex(random_bytes(4));
        $renamed = "{$roleName}-renamed";

        try {
            // create 는 void(fschmtt) — role 은 이름이 키라 만든 이름으로 바로 조회한다.
            $roles->create(new Role(description: 'created-by-it', name: $roleName));
            $created = $roles->get($roleName);
            self::assertSame($roleName, $created->getName());
            self::assertSame('created-by-it', $created->getDescription());

            $listed = array_map(static fn (Role $r): ?string => $r->getName(), $roles->all()->all());
            self::assertContains($roleName, $listed);

            // update = 이름과 설명을 함께 바꾼다. 경로는 현재 이름 · body 는 새 이름이다(RenamableRoles — fschmtt
            // Roles::update 는 둘을 한 값에서 만들어 rename 을 못 낸다). 그래서 실서버에서 옛 이름이 사라졌는지도 본다.
            $roles->update($roleName, new Role(description: 'updated-by-it', name: $renamed));
            $updated = $roles->get($renamed);
            self::assertSame($renamed, $updated->getName());
            self::assertSame('updated-by-it', $updated->getDescription());
            self::assertNotFound(static fn () => $roles->get($roleName), 'the role under its old name after the rename');

            $roles->delete($renamed);
            self::assertNotFound(static fn () => $roles->get($renamed), 'a deleted role');
        } finally {
            self::deleteIfPresent(static fn () => $roles->delete($roleName));
            self::deleteIfPresent(static fn () => $roles->delete($renamed));
        }
    }

    public function testGroupLifecycle(): void
    {
        $groups = self::$client->admin()->groups();
        $groupName = 'php-it-group-' . bin2hex(random_bytes(4));
        $renamed = "{$groupName}-renamed";
        $groupId = null;

        try {
            // create 는 void 이고 group 의 키는 서버가 매기는 id 다 — 그래서 list 가 get 보다 앞선다(만든 이름으로 id 를 찾는다).
            $groups->create(new Group(name: $groupName));
            $listed = array_values(array_filter(
                $groups->all()->all(),
                static fn (Group $g): bool => $g->getName() === $groupName,
            ));
            self::assertCount(1, $listed);
            $groupId = $listed[0]->getId();
            self::assertNotNull($groupId);

            self::assertSame($groupName, $groups->get($groupId)->getName());

            // rename — 경로는 id, body 에 새 이름.
            $groups->update($groupId, new Group(name: $renamed));
            self::assertSame($renamed, $groups->get($groupId)->getName());

            $groups->delete($groupId);
            self::assertNotFound(static fn () => $groups->get($groupId), 'a deleted group');
        } finally {
            if ($groupId !== null) {
                self::deleteIfPresent(static fn () => $groups->delete($groupId));
            }
        }
    }

    /**
     * 관계 일곱 — realm 역할을 사용자에게 매핑했다 푼다(realmRoles · addRealmRoles · removeRealmRoles), 사용자가 그룹에 들었다
     * 나간다(groups · joinGroup · leaveGroup · groups()->members). 쓰기마다 양쪽에서 되읽는다. 역할은 `roles()->get()` 이 돌려준
     * 그대로(id · name 둘 다) 넘긴다 — 파사드가 문서화한 모양이다.
     */
    public function testAdminRelations(): void
    {
        $admin = self::$client->admin();
        $users = $admin->users();
        $roles = $admin->roles();
        $groups = $admin->groups();
        $suffix = bin2hex(random_bytes(4));
        $username = "php-it-rel-user-{$suffix}";
        $roleName = "php-it-rel-role-{$suffix}";
        $groupName = "php-it-rel-group-{$suffix}";
        $userId = null;
        $groupId = null;

        try {
            $users->create(new User(username: $username, enabled: true));
            $userId = $users->findIdByUsername($username);
            self::assertNotNull($userId);
            $roles->create(new Role(name: $roleName));
            $role = $roles->get($roleName);
            self::assertIsString($role->jsonSerialize()['id'] ?? null, 'roles()->get() returns the id the mapping needs');

            $hasRole = static fn (): bool => \in_array($roleName, array_map(static fn (Role $r): ?string => $r->getName(), $users->realmRoles($userId)->all()), true);
            self::assertFalse($hasRole(), 'the role is mapped before addRealmRoles');
            $users->addRealmRoles($userId, new RoleCollection([$role]));
            self::assertTrue($hasRole(), 'realmRoles does not list the role after addRealmRoles');
            $users->removeRealmRoles($userId, new RoleCollection([$role]));
            self::assertFalse($hasRole(), 'realmRoles still lists the role after removeRealmRoles');

            $groups->create(new Group(name: $groupName));
            $listed = array_values(array_filter($groups->all()->all(), static fn (Group $g): bool => $g->getName() === $groupName));
            self::assertCount(1, $listed);
            $groupId = $listed[0]->getId();
            self::assertNotNull($groupId);

            $page = new Criteria(['first' => 0, 'max' => 100]);
            $membership = static fn (): array => [
                \in_array($groupId, array_map(static fn (Group $g): ?string => $g->getId(), $users->groups($userId, $page)->all()), true),
                \in_array($userId, array_map(static fn (User $u): ?string => $u->getId(), $groups->members($groupId, $page)->all()), true),
            ];
            self::assertSame([false, false], $membership(), "before joinGroup: [user's groups, group's members]");
            $users->joinGroup($userId, $groupId);
            self::assertSame([true, true], $membership(), "after joinGroup: [user's groups, group's members]");
            $users->leaveGroup($userId, $groupId);
            self::assertSame([false, false], $membership(), "after leaveGroup: [user's groups, group's members]");
        } finally {
            if ($groupId !== null) {
                self::deleteIfPresent(static fn () => $groups->delete($groupId));
            }
            self::deleteIfPresent(static fn () => $roles->delete($roleName));
            if ($userId !== null) {
                self::deleteIfPresent(static fn () => $users->delete($userId));
            }
        }
    }

    /**
     * 클라이언트 · 사용자 하위 자원 열다섯 — 제 클라이언트와 사용자로 돈다: 클라이언트 역할(만들기 → 조회 → 이름 바꾸기 → 목록 → 매핑 →
     * 회수 → 삭제), 비밀(조회 → 재발급), 비밀번호(설정 → 자격증명 → 로그인 → 세션 → 로그아웃 → 자격증명 삭제). 매핑한 둘째 역할이
     * 빈 목록은 아무것도 지우지 않음을 보인다 — Keycloak 은 본문 없는 회수를 「전부」로 읽는다.
     */
    public function testAdminSubresources(): void
    {
        $users = self::$client->admin()->users();
        $clients = self::$client->admin()->clients();
        $suffix = bin2hex(random_bytes(4));
        $username = "php-it-sub-user-{$suffix}";
        $clientId = "php-it-sub-client-{$suffix}";
        $uuid = self::uuidV4();
        $userId = null;

        try {
            $clients->import(new ClientRepresentation(id: $uuid, clientId: $clientId, enabled: true, publicClient: false, directAccessGrantsEnabled: true));
            // 이메일과 이름이 없으면 realm 의 사용자 프로필이 비밀번호 로그인을 거부한다("not fully set up").
            $users->create(new User(username: $username, email: "{$username}@example.com", emailVerified: true, enabled: true, firstName: 'P', lastName: 'Sub'));
            $userId = $users->findIdByUsername($username);
            self::assertNotNull($userId);

            // 클라이언트 역할 — 이름은 인코딩이 필요한 값이다: 실제 서버에서도 한 조각이다.
            $clients->createRole($uuid, new Role(name: 'a/b role'));
            $clients->createRole($uuid, new Role(name: 'kept'));
            $conflict = null;
            try {
                $clients->createRole($uuid, new Role(name: 'a/b role'));
            } catch (KeycloakConflictError $e) {
                $conflict = $e;
            }
            self::assertInstanceOf(KeycloakConflictError::class, $conflict, 'a second role of that name must be a conflict');
            $clients->updateRole($uuid, 'a/b role', $clients->getRole($uuid, 'a/b role')->withName('c/d role'));
            self::assertNotFound(static fn () => $clients->getRole($uuid, 'a/b role'), 'the old name after the rename');
            $role = $clients->getRole($uuid, 'c/d role');
            $kept = $clients->getRole($uuid, 'kept');
            $names = static function (RoleCollection $roles): array {
                $names = array_map(static fn (Role $r): ?string => $r->getName(), $roles->all());
                sort($names);

                return $names;
            };
            self::assertSame(['c/d role', 'kept'], $names($clients->roles($uuid)));

            // 매핑 — 둘을 더하고, 빈 목록은 아무것도 안 지우고, 하나를 빼면 다른 하나는 남는다.
            $mapped = static fn (): array => $names($users->clientRoles($userId, $uuid));
            self::assertSame([], $mapped());
            $users->addClientRoles($userId, $uuid, new RoleCollection());
            $users->addClientRoles($userId, $uuid, new RoleCollection([$role, $kept]));
            $users->removeClientRoles($userId, $uuid, new RoleCollection());
            self::assertSame(['c/d role', 'kept'], $mapped(), 'an empty list removes nothing');
            $users->removeClientRoles($userId, $uuid, new RoleCollection([$role]));
            self::assertSame(['kept'], $mapped());
            // realm 매핑도 같다 — 새 사용자는 realm 의 기본 역할을 갖는다.
            $before = $names($users->realmRoles($userId));
            self::assertNotSame([], $before, 'the new user holds a realm role, or the check below proves nothing');
            $users->removeRealmRoles($userId, new RoleCollection());
            self::assertSame($before, $names($users->realmRoles($userId)), 'an empty list removes no realm role');
            $clients->deleteRole($uuid, 'c/d role');
            self::assertNotFound(static fn () => $clients->getRole($uuid, 'c/d role'), 'a deleted client role');

            // 비밀 — 값은 어느 메시지에도 싣지 않는다(assertTrue).
            $old = $clients->getSecret($uuid)->getValue();
            $new = $clients->regenerateSecret($uuid)->getValue();
            self::assertTrue($old !== null && $new !== null && $new !== $old, 'regenerateSecret returns a new secret');
            self::assertTrue($clients->getSecret($uuid)->getValue() === $new, 'getSecret returns the new secret');

            // 비밀번호 → 로그인 → 세션 → 로그아웃 → 자격증명 삭제.
            $password = 'php-it-' . bin2hex(random_bytes(12));
            $users->resetPassword($userId, $password, false);
            $credentials = $users->credentials($userId)->all();
            self::assertCount(1, $credentials);
            $credential = $credentials[0];
            self::assertSame('password', $credential->getType());
            self::assertTrue($credential->getValue() === null, 'Keycloak sends no value');
            $credentialId = $credential->getId();
            self::assertNotNull($credentialId);
            $login = static fn (?string $secret): int => (new GuzzleClient(['http_errors' => false]))->post(self::$baseUrl . '/realms/it-realm/protocol/openid-connect/token', ['form_params' => [
                'grant_type' => 'password', 'client_id' => $clientId, 'client_secret' => $secret, 'username' => $username, 'password' => $password,
            ]])->getStatusCode();
            self::assertSame(401, $login($old), 'the replaced secret is refused');
            self::assertSame(200, $login($new), 'the password login');
            $online = static fn (): array => array_column($users->sessions($userId), 'username');
            self::assertSame([$username], $online(), 'the one login');
            $users->logout($userId);
            self::assertSame([], $online(), 'logout ends every session');
            $users->deleteCredential($userId, $credentialId);
            self::assertCount(0, $users->credentials($userId));
            self::assertNotFound(static fn () => $users->deleteCredential($userId, $credentialId), 'a deleted credential');
        } finally {
            if ($userId !== null) {
                self::deleteIfPresent(static fn () => $users->delete($userId));
            }
            self::deleteIfPresent(static fn () => $clients->delete($uuid));
        }
    }

    public function testRealmLifecycle(): void
    {
        // `POST /admin/realms` 는 master 전용 — it-realm 의 it-client 로는 403 이다. 그래서 이 생명주기만 컨테이너가
        // 부트스트랩한 master 서비스계정으로 같은 파사드(`KeycloakClient::create()->admin()`)를 만든다. it-realm 은 건드리지 않는다.
        $realms = KeycloakClient::create(new KeycloakConfig(
            serverUrl: self::$baseUrl,
            realm: 'master',
            clientId: self::MASTER_ADMIN_CLIENT_ID,
            clientSecret: self::MASTER_ADMIN_CLIENT_SECRET,
        ))->admin()->realms();
        $realmName = 'php-it-realm-' . bin2hex(random_bytes(4));

        try {
            // import 가 create 다 — POST 뒤 realm 이름으로 재-GET 한 표현을 돌려준다.
            $imported = $realms->import(new Realm(displayName: 'PHP IT realm', enabled: true, realm: $realmName));
            self::assertSame($realmName, $imported->getRealm());

            $fetched = $realms->get($realmName);
            self::assertSame($realmName, $fetched->getRealm());
            self::assertSame('PHP IT realm', $fetched->getDisplayName());
            self::assertTrue($fetched->getEnabled());

            $listed = array_map(static fn (Realm $r): ?string => $r->getRealm(), $realms->all()->all());
            self::assertContains($realmName, $listed);

            $realms->update($realmName, new Realm(displayName: 'PHP IT realm (updated)', realm: $realmName));
            self::assertSame('PHP IT realm (updated)', $realms->get($realmName)->getDisplayName());

            $realms->delete($realmName);
            self::assertNotFound(static fn () => $realms->get($realmName), 'a deleted realm');
        } finally {
            self::deleteIfPresent(static fn () => $realms->delete($realmName));
        }
    }

    /**
     * `forRealm()` 을 실서버로 — master 렐름의 서비스계정이 보기로 it-realm 의 사용자를 만들고 읽고 지운다. 그 사용자가 정말 it-realm 에
     * 있다: 그 렐름 자신의 클라이언트가 같은 id 로 읽고, master 자신의 `users()` 에는 없다.
     */
    public function testForRealmManagesAUserOfAnotherRealm(): void
    {
        $master = KeycloakClient::create(new KeycloakConfig(
            serverUrl: self::$baseUrl,
            realm: 'master',
            clientId: self::MASTER_ADMIN_CLIENT_ID,
            clientSecret: self::MASTER_ADMIN_CLIENT_SECRET,
        ))->admin();
        $users = $master->forRealm('it-realm')->users();
        $username = 'php-it-other-realm-' . bin2hex(random_bytes(4));

        $users->create(new User(enabled: true, username: $username));
        $id = $users->findIdByUsername($username);
        self::assertNotNull($id);
        try {
            self::assertSame($username, $users->get($id)->getUsername());
            self::assertSame($username, self::$client->admin()->users()->get($id)->getUsername());
            self::assertNotFound(static fn () => $master->users()->get($id), 'a user of another realm');

            $users->delete($id);
            self::assertNotFound(static fn () => $users->get($id), 'a deleted user');
        } finally {
            self::deleteIfPresent(static fn () => $users->delete($id));
        }
    }

    public function testCloseDropsTheAdminFacadeAndTheNextOneStillWorks(): void
    {
        // close() 는 지연 생성한 admin 을 놓는다(PHP 는 닫을 풀이 없다) — 그 뒤의 admin() 은 새 파사드를 만들고, 그 파사드가
        // 실서버에서 자기 토큰을 다시 얻어 일한다. 공유 $client 를 닫지 않으려고 따로 만든다.
        $client = KeycloakClient::create(new KeycloakConfig(
            serverUrl: self::$baseUrl,
            realm: 'it-realm',
            clientId: 'it-client',
            clientSecret: 'it-secret',
        ));
        $before = $client->admin();
        self::assertSame('it-realm', $before->realms()->get('it-realm')->getRealm());

        $client->close();
        $after = $client->admin();
        self::assertNotSame($before, $after);
        self::assertSame('it-realm', $after->realms()->get('it-realm')->getRealm());
    }

    public function testLeastPrivilegeServiceAccountUsesTheAdminFacade(): void
    {
        // manage-users · view-users · query-users 만 가진 서비스 계정. Keycloak 26.4+ 의 serverinfo 는 이 계정에 systemInfo 를
        // 숨긴다 — 파사드가 버전을 감지하던 때는 아래 호출이 VersionDetectionException 으로 실패했다(설정 adminServerVersion).
        $admin = KeycloakClient::create(new KeycloakConfig(
            serverUrl: self::$baseUrl,
            realm: 'it-realm',
            clientId: 'it-least-privilege',
            clientSecret: 'it-least-privilege-secret',
        ))->admin();

        $found = $admin->users()->search(new Criteria(['username' => 'alice', 'exact' => 'true']));

        self::assertCount(1, $found);
        $alice = $found->first();
        self::assertInstanceOf(User::class, $alice);
        self::assertSame('alice', $alice->getUsername());
        // The exact lookup on a real server, under the same least-privilege account: the name finds alice, a prefix none.
        self::assertSame($alice->getId(), $admin->users()->findByUsername('alice')?->getId());
        self::assertNull($admin->users()->findByUsername('alic'));
    }

    public function testRawEscapeHatch(): void
    {
        // raw() 탈출구 스모크 — 하위 fschmtt 클라이언트가 실제로 살아있는지 확인
        self::assertNotSame('', self::$client->admin()->raw()->getBaseUrl());
    }

    private static function uuidV4(): string
    {
        $data = random_bytes(16);
        $data[6] = chr((ord($data[6]) & 0x0f) | 0x40);
        $data[8] = chr((ord($data[8]) & 0x3f) | 0x80);
        $hex = bin2hex($data);

        return sprintf(
            '%s-%s-%s-%s-%s',
            substr($hex, 0, 8),
            substr($hex, 8, 4),
            substr($hex, 12, 4),
            substr($hex, 16, 4),
            substr($hex, 20, 12),
        );
    }

    /**
     * 조회가 SDK 의 NotFound 형으로 떨어지는가. 다른 예외(403 · 전송 실패)는 잡지 않고 그대로 올려 원인을 가리지 않는다.
     *
     * @param callable(): mixed $read
     */
    private static function assertNotFound(callable $read, string $what): void
    {
        $caught = null;
        try {
            $read();
        } catch (KeycloakNotFoundError $e) {
            $caught = $e;
        }
        self::assertInstanceOf(KeycloakNotFoundError::class, $caught, "{$what} must read as KeycloakNotFoundError");
    }

    /**
     * `finally` 정리 — 성공 경로는 이미 지웠으므로 NotFound 가 정상 종착이다. 그 밖의 실패는 삼키지 않는다.
     *
     * @param callable(): mixed $delete
     */
    private static function deleteIfPresent(callable $delete): void
    {
        try {
            $delete();
        } catch (KeycloakNotFoundError) {
            // 이미 없다 — 생명주기가 지웠다.
        }
    }
}
