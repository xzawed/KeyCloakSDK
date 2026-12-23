package io.github.xzawed.keycloak

import dasniko.testcontainers.keycloak.KeycloakContainer
import io.github.xzawed.keycloak.admin.ClientsResource
import io.github.xzawed.keycloak.admin.GroupsResource
import io.github.xzawed.keycloak.admin.UsersResource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.keycloak.representations.idm.ClientRepresentation
import org.keycloak.representations.idm.CredentialRepresentation
import org.keycloak.representations.idm.GroupRepresentation
import org.keycloak.representations.idm.RealmRepresentation
import org.keycloak.representations.idm.RoleRepresentation
import org.keycloak.representations.idm.UserRepresentation
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Keycloak 의 부트스트랩 admin 서비스 계정(아래 머리 주석) — realm CRUD 를 SDK 파사드로 하는 master 렐름 자격.
private const val MASTER_ADMIN_CLIENT = "it-master-admin"
private const val MASTER_ADMIN_SECRET = "it-master-secret"

// FullFlowIT — 실 Keycloak 26.6(Testcontainers·dasniko) E2E. 8언어 자매 SDK(Go/.NET/Rust/Ruby)의 단일
// 종합 시나리오와 동형: client-credentials → validate(실 JWKS) → introspect → user/client/role/group
// CRUD(+delete 후 NotFound) → realm CRUD(master-admin) → raw() → delete → NotFound. it-realm/it-client/
// it-secret 픽스처는 Java/.NET/Rust/Ruby와 동일 realm JSON을 재사용한다(src/integrationTest/resources).
//
// ⚠️ Kotlin `AdminClient`는 (Java와 동일하게) TokenProvider 주입 생성자를 제공하지 않는다(client.kt의
// 코멘트 참고) — 공개 `AdminClient(config)` 생성자는 항상 config.clientSecret으로 client-credentials
// 그랜트만 수행한다. `POST /admin/realms`(신규 렐름 생성)는 master 렐름 전용 권한이라 it-client 서비스
// 계정으로는 403이 난다(.NET/Rust/Ruby 자매 SDK가 각자 독립적으로 확인한 실서버 동작 — CLAUDE.md 게차
// 참고). 그래서 컨테이너가 Keycloak 의 부트스트랩 admin 서비스 계정(`KC_BOOTSTRAP_ADMIN_CLIENT_ID`/`_SECRET` —
// 첫 기동 때 master 렐름에 생기는 클라이언트, 그 서비스 계정은 렐름을 만들고 지울 수 있다)도 만들게 하고, realm
// CRUD 는 그 자격의 client-credentials 로 master 렐름에 만든 SDK 파사드가 직접 한다(`masterAdminConfig()`).
// dasniko 의 `KeycloakContainer.getKeycloakAdminClient()`(master 렐름 bootstrap admin/admin, password 그랜트)는
// SDK 밖의 독립 오라클로만 쓴다 — 파사드가 만든 렐름이 보이는가, 지운 렐름이 사라졌는가.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class FullFlowIT {
    private lateinit var container: KeycloakContainer

    @BeforeAll
    fun startKeycloak() {
        container =
            KeycloakContainer("quay.io/keycloak/keycloak:26.6")
                .withRealmImportFile("/it-realm-realm.json")
                .withLabel("project", "keycloaksdk")
                .withEnv("KC_BOOTSTRAP_ADMIN_CLIENT_ID", MASTER_ADMIN_CLIENT)
                .withEnv("KC_BOOTSTRAP_ADMIN_CLIENT_SECRET", MASTER_ADMIN_SECRET)
        container.start()
    }

    @AfterAll
    fun stopKeycloak() {
        if (this::container.isInitialized) {
            container.stop()
        }
    }

    private fun config(): KeycloakConfig =
        KeycloakConfig(
            serverUrl = container.authServerUrl,
            realm = "it-realm",
            clientId = "it-client",
            clientSecret = "it-secret".toCharArray(),
            scopes = listOf("openid"),
        )

    // realm 생성·삭제는 master 렐름 관리자 권한이다 — 부트스트랩 admin 서비스 계정의 client-credentials.
    private fun masterAdminConfig(): KeycloakConfig =
        KeycloakConfig(
            serverUrl = container.authServerUrl,
            realm = "master",
            clientId = MASTER_ADMIN_CLIENT,
            clientSecret = MASTER_ADMIN_SECRET.toCharArray(),
            scopes = listOf("openid"),
        )

    // ⚠️ 반환 타입을 `: Unit`로 명시해야 한다 — `runBlocking { … }`은 블록의 결과 타입 T를 반환하므로
    // 표현식-본문(`= runBlocking { … }`)에서 블록 마지막 식이 non-Unit이면 메서드가 non-void가 되고,
    // JUnit Jupiter는 non-void 메서드를 @Test로 인식하지 않아 "no tests discovered"로 실패한다(단위테스트가
    // `= runTest { … }`로 통과하는 건 JVM에서 runTest가 Unit을 반환해 이미 void이기 때문). `: Unit`은 블록을
    // `-> Unit`으로 만들어 마지막 식의 값을 버리고 메서드를 void 바이트코드로 컴파일한다.
    @Test
    fun `full flow — client-credentials to validate to introspect to admin CRUD to realm CRUD to raw`(): Unit =
        runBlocking {
            val suffix = UUID.randomUUID().toString()

            KeycloakClient.create(config()).use { kc ->
                // 1) client-credentials 토큰 발급 + 마스킹 불변식.
                val token = kc.auth.clientCredentialsToken()
                assertTrue(token.accessToken.isNotBlank(), "access token must be non-blank")
                val rendered = token.toString()
                assertTrue(rendered.contains("***"), "TokenSet.toString must mask the access token")
                assertFalse(rendered.contains(token.accessToken), "TokenSet.toString must not leak the raw access token")

                // 2) validate — 실 JWKS로 서명·iss·aud·exp까지 강화 검증한다(다중값 aud, it-client 매퍼 수용).
                val validated = kc.auth.validate(token.accessToken)
                assertTrue(validated.issuer?.endsWith("/realms/it-realm") == true, "unexpected issuer: ${validated.issuer}")
                assertTrue(validated.audience.contains("it-client"), "aud must include it-client: ${validated.audience}")
                assertFalse(validated.subject.isNullOrBlank(), "subject must not be blank")

                // 3) RFC 7662 introspection.
                val introspection = kc.auth.introspect(token.accessToken)
                assertTrue(introspection.active, "introspection must report active=true")

                // 4) user CRUD(+ delete 후 조회 → NotFound).
                val username = "kotlin-it-user-$suffix"
                val userId =
                    kc.admin.users().create(
                        UserRepresentation().apply {
                            this.username = username
                            email = "$username@example.com"
                            isEnabled = true
                        },
                    )
                assertTrue(userId.isNotBlank())
                assertEquals(
                    username,
                    kc.admin
                        .users()
                        .get(userId)
                        .username,
                )
                val found = kc.admin.users().search(username, 0, 10)
                assertTrue(found.any { it.id == userId }, "search must find the created user")
                // The exact lookup on a real server: the username finds this user, a strict prefix of it finds none.
                val exact = kc.admin.users().findByUsername(username)
                assertEquals(userId, exact?.id)
                assertNull(kc.admin.users().findByUsername(username.dropLast(1)))
                // 부분 업데이트 — firstName만 설정한 sparse representation을 보낸다.
                kc.admin.users().update(userId, UserRepresentation().apply { firstName = "Kotlin" })
                val afterUpdate = kc.admin.users().get(userId)
                assertEquals("Kotlin", afterUpdate.firstName)
                // 설정하지 않은 필드는 보존되어야 한다 — sparse 업데이트가 신원 필드를 지우면 안 된다.
                //
                // ⚠️ 이 두 줄은 JacksonProvider 등록의 회귀 잠금이 **아니다**. 음성 실험으로 확인했다:
                // `buildTimeoutClient`에서 `.register(JacksonProvider…)`를 빼고 이 E2E를 돌리면 훨씬
                // 앞선 **사용자 생성** 단계가 400으로 죽어(CreatedResponseUtil:68) 여기까지 오지도 못한다.
                // 프로바이더 배선의 실제 잠금은 단위테스트 `AdminJacksonProviderTest`다.
                // 이 단언이 지키는 것은 그와 별개의 계약 — "부분 업데이트는 미설정 필드를 건드리지 않는다".
                assertEquals(username, afterUpdate.username, "sparse update must not clobber username")
                assertEquals("$username@example.com", afterUpdate.email, "sparse update must not clobber email")
                kc.admin.users().delete(userId)
                assertFailsWith<KeycloakAdminException.NotFound> { kc.admin.users().get(userId) }

                // 5) client CRUD(+ delete 후 조회 → NotFound). 단언이 중간에 깨져도 클라이언트를 남기지 않게 finally 로 치운다.
                val clients = kc.admin.clients()
                val clientId = "kotlin-it-client-$suffix"
                val clientUuid = clients.create(ClientRepresentation().apply { this.clientId = clientId })
                var clientDeleted = false
                try {
                    assertEquals(clientId, clients.get(clientUuid).clientId)
                    assertTrue(clients.findByClientId(clientId).any { it.id == clientUuid }, "findByClientId must list the created client")
                    // 부분 업데이트 — description 만 보낸다(NON_NULL). 보내지 않은 clientId 는 보존돼야 한다.
                    clients.update(clientUuid, ClientRepresentation().apply { description = "updated by e2e" })
                    val clientAfterUpdate = clients.get(clientUuid)
                    assertEquals("updated by e2e", clientAfterUpdate.description)
                    assertEquals(clientId, clientAfterUpdate.clientId, "sparse update must not clobber clientId")
                    clients.delete(clientUuid)
                    clientDeleted = true
                    assertFailsWith<KeycloakAdminException.NotFound> { clients.get(clientUuid) }
                } finally {
                    if (!clientDeleted) runCatching { clients.delete(clientUuid) }
                }

                // 6) role CRUD(name 키).
                val roleName = "kotlin-it-role-$suffix"
                kc.admin.roles().create(RoleRepresentation().apply { name = roleName })
                assertEquals(
                    roleName,
                    kc.admin
                        .roles()
                        .get(roleName)
                        .name,
                )
                assertTrue(
                    kc.admin
                        .roles()
                        .list()
                        .any { it.name == roleName },
                )
                // ⚠️ update는 경로(현재 이름)와 body(새 값)를 분리해 넘긴다 — 합치면 rename이 조용한 no-op이 된다.
                kc.admin.roles().update(
                    roleName,
                    RoleRepresentation().apply {
                        name = roleName
                        description = "updated by e2e"
                    },
                )
                assertEquals(
                    "updated by e2e",
                    kc.admin
                        .roles()
                        .get(roleName)
                        .description,
                )
                kc.admin.roles().delete(roleName)
                assertFailsWith<KeycloakAdminException.NotFound> { kc.admin.roles().get(roleName) }

                // 7) group CRUD.
                val groupName = "kotlin-it-group-$suffix"
                val groupId = kc.admin.groups().create(GroupRepresentation().apply { name = groupName })
                assertEquals(
                    groupName,
                    kc.admin
                        .groups()
                        .get(groupId)
                        .name,
                )
                assertTrue(
                    kc.admin
                        .groups()
                        .list(0, 20)
                        .any { it.id == groupId },
                )
                // rename — 경로는 id, body에 새 이름. 둘을 합치면 이 단언이 깨진다.
                kc.admin.groups().update(groupId, GroupRepresentation().apply { name = "$groupName-renamed" })
                assertEquals(
                    "$groupName-renamed",
                    kc.admin
                        .groups()
                        .get(groupId)
                        .name,
                )
                kc.admin.groups().delete(groupId)
                assertFailsWith<KeycloakAdminException.NotFound> { kc.admin.groups().get(groupId) }

                // 8) realms().get/list/update — it-client 서비스계정의 realm-management 스코프
                // (view-realm·manage-realm)로 자기 렐름은 조회·갱신 가능하다.
                assertEquals(
                    "it-realm",
                    kc.admin
                        .realms()
                        .get("it-realm")
                        .realm,
                )
                // 서비스 계정은 보통 자기 렐름만 본다 — 포함 여부만 본다.
                assertTrue(
                    kc.admin
                        .realms()
                        .list()
                        .any { it.realm == "it-realm" },
                )
                kc.admin.realms().update(
                    "it-realm",
                    RealmRepresentation().apply {
                        realm = "it-realm"
                        displayName = "updated by e2e"
                    },
                )
                assertEquals(
                    "updated by e2e",
                    kc.admin
                        .realms()
                        .get("it-realm")
                        .displayName,
                )

                // 8b) it-client 서비스계정으로 신규 렐름 생성 시도 → 403(master 전용, 실서버 확정 동작).
                assertFailsWith<KeycloakAdminException.Forbidden> {
                    kc.admin.realms().create(
                        RealmRepresentation().apply {
                            realm = "kotlin-it-denied-$suffix"
                            isEnabled = true
                        },
                    )
                }

                // 9) raw() 탈출구.
                assertNotNull(
                    kc.admin
                        .raw()
                        .serverInfo()
                        .info,
                )
            }

            // 10) realm CRUD via master-admin — 부트스트랩 admin 서비스 계정의 client-credentials 로 master 렐름에 만든 SDK
            // 파사드가 create → get → list → update → delete 를 한다. 렐름은 이 테스트가 만든 고유 이름이다(공유 it-realm 은
            // 지우지도 이름을 바꾸지도 않는다). dasniko 의 raw 클라이언트(bootstrap admin/admin)는 SDK 밖의 독립 오라클이다.
            val newRealm = "kotlin-it-realm-$suffix"
            container.keycloakAdminClient.use { oracle ->
                KeycloakClient.create(masterAdminConfig()).use { master ->
                    val realms = master.admin.realms()
                    var realmDeleted = false
                    try {
                        realms.create(
                            RealmRepresentation().apply {
                                realm = newRealm
                                isEnabled = true
                                displayName = "created by e2e"
                            },
                        )
                        assertEquals(newRealm, oracle.realm(newRealm).toRepresentation().realm)
                        assertEquals("created by e2e", realms.get(newRealm).displayName)
                        assertTrue(realms.list().any { it.realm == newRealm }, "the master admin must list the created realm")
                        realms.update(
                            newRealm,
                            RealmRepresentation().apply {
                                realm = newRealm
                                displayName = "updated by e2e"
                            },
                        )
                        assertEquals("updated by e2e", realms.get(newRealm).displayName)

                        realms.delete(newRealm)
                        realmDeleted = true

                        // 11) delete 후 조회 → NotFound(realm CRUD 완주 증명) — SDK 의 타입으로, 그리고 SDK 밖 클라이언트로도.
                        assertFailsWith<KeycloakAdminException.NotFound> { realms.get(newRealm) }
                        assertFailsWith<jakarta.ws.rs.WebApplicationException> { oracle.realm(newRealm).toRepresentation() }
                    } finally {
                        if (!realmDeleted) runCatching { realms.delete(newRealm) }
                    }
                }
            }
        }

    /**
     * 1.0.9 의 파사드 생성자(delegate 하나)로 만든 users · clients · groups 의 create 가 실 Keycloak 의 201(절대 `Location`)에서 Keycloak
     * 이 매긴 id 를 돌려준다(등록부 admin-create-relative-location — 보낸 URL 을 모르는 파사드는 그 컬렉션 이름으로 판정한다). 그
     * 생성자는 Kotlin `internal` 이라 이 스위트(별도 모듈)에서는 컴파일되지 않는다(「Cannot access … it is internal」) — 바이트코드에서는
     * public 이라 1.0.9 에 맞춰 컴파일된 소비자 · Java 소비자가 부르는 그대로 JVM 서명으로 부른다. 서명이 바뀌면 여기서
     * NoSuchMethodException 이다.
     */
    @Test
    fun `facades built with the 1_0_9 constructor return the id Keycloak assigned`(): Unit =
        runBlocking {
            val suffix = UUID.randomUUID().toString()
            KeycloakClient.create(config()).use { kc ->
                // 판정은 AdminClient 가 만든 파사드(2-인자)의 조회로 한다 — Keycloak 이 이름으로 찾아 준 id 와 같아야 한다.
                val sdk = kc.admin
                val realm = sdk.raw().realm("it-realm")

                val users = compat<UsersResource>(org.keycloak.admin.client.resource.UsersResource::class.java, realm.users())
                val username = "kotlin-it-compat-user-$suffix"
                val userId = users.create(UserRepresentation().apply { this.username = username })
                try {
                    val listed = sdk.users().search(username, 0, 10).filter { it.username == username }
                    assertEquals(listOf(userId), listed.map { it.id })
                } finally {
                    runCatching { users.delete(userId) }
                }

                val clients = compat<ClientsResource>(org.keycloak.admin.client.resource.ClientsResource::class.java, realm.clients())
                val clientId = "kotlin-it-compat-client-$suffix"
                val clientUuid = clients.create(ClientRepresentation().apply { this.clientId = clientId })
                try {
                    val listed = sdk.clients().findByClientId(clientId)
                    assertEquals(listOf(clientUuid), listed.map { it.id })
                } finally {
                    runCatching { clients.delete(clientUuid) }
                }

                val groups = compat<GroupsResource>(org.keycloak.admin.client.resource.GroupsResource::class.java, realm.groups())
                val groupName = "kotlin-it-compat-group-$suffix"
                val groupId = groups.create(GroupRepresentation().apply { name = groupName })
                try {
                    val listed = sdk.groups().list(0, 100).filter { it.name == groupName }
                    assertEquals(listOf(groupId), listed.map { it.id })
                } finally {
                    runCatching { groups.delete(groupId) }
                }
            }
        }

    /** [T] 의 1.0.9 생성자 `(delegate)` — 1.0.9 에 맞춰 컴파일된 소비자가 부르는 JVM 서명 그대로. */
    private inline fun <reified T : Any> compat(
        delegateType: Class<*>,
        delegate: Any,
    ): T = T::class.java.getConstructor(delegateType).newInstance(delegate)

    // 관계 일곱을 실서버로 — realm 역할을 사용자에게 매핑하면(roles().get 이 돌려준 표현 — id · name 둘 다 있다) realmRoles 에 들고
    // removeRealmRoles 뒤 빠진다. 그룹에 가입하면 사용자의 groups 와 그룹의 members 둘 다에 들고 leaveGroup 뒤 둘 다에서 빠진다.
    // 사용자 · 역할 · 그룹은 고유 이름이고 finally 에서 지운다(그 실패는 삼킨다 — 흐름을 멈춘 단언이 보고할 것이다).
    @Test
    fun `relations — realm role mapping and group membership`(): Unit =
        runBlocking {
            val suffix = UUID.randomUUID().toString()
            KeycloakClient.create(config()).use { kc ->
                val admin = kc.admin
                val roleName = "kotlin-it-rel-role-$suffix"
                admin.roles().create(RoleRepresentation().apply { name = roleName })
                val userId =
                    admin.users().create(
                        UserRepresentation().apply {
                            username = "kotlin-it-rel-user-$suffix"
                            isEnabled = true
                        },
                    )
                val groupId = admin.groups().create(GroupRepresentation().apply { name = "kotlin-it-rel-group-$suffix" })
                try {
                    val role = admin.roles().get(roleName)
                    admin.users().addRealmRoles(userId, listOf(role))
                    assertTrue(admin.users().realmRoles(userId).any { it.name == roleName })
                    admin.users().removeRealmRoles(userId, listOf(role))
                    assertTrue(admin.users().realmRoles(userId).none { it.name == roleName })

                    admin.users().joinGroup(userId, groupId)
                    assertTrue(admin.users().groups(userId, 0, 100).any { it.id == groupId })
                    assertTrue(admin.groups().members(groupId, 0, 100).any { it.id == userId })
                    admin.users().leaveGroup(userId, groupId)
                    assertTrue(admin.users().groups(userId, 0, 100).none { it.id == groupId })
                    assertTrue(admin.groups().members(groupId, 0, 100).none { it.id == userId })
                } finally {
                    runCatching { admin.users().delete(userId) }
                    runCatching { admin.groups().delete(groupId) }
                    runCatching { admin.roles().delete(roleName) }
                }
            }
        }

    // 클라이언트 역할 · 시크릿 · 사용자 자격 열다섯을 실서버로(제 기밀 클라이언트와 제 사용자 — Java AdminOpsIT 동형). 슬래시와 공백이 든
    // 역할 이름이 생성 → 조회 → 이름 바꾸기 → 매핑 → 삭제를 지나고, 빈 removeClientRoles 는 매핑을 남긴다. 재발급한 시크릿과 새
    // 비밀번호로는 로그인되고 옛 시크릿은 거부된다. 그 로그인이 온라인 세션 하나이고 logout 뒤 사라진다.
    @Test
    fun `client roles, client secret, user credentials and sessions`(): Unit =
        runBlocking {
            val suffix = UUID.randomUUID().toString()
            KeycloakClient.create(config()).use { kc ->
                val clients = kc.admin.clients()
                val users = kc.admin.users()
                val clientId = "kotlin-it-crc-client-$suffix"
                val uuid =
                    clients.create(
                        ClientRepresentation().apply {
                            this.clientId = clientId
                            isPublicClient = false
                            isDirectAccessGrantsEnabled = true
                        },
                    )
                val username = "kotlin-it-crc-user-$suffix"
                val userId =
                    users.create(
                        UserRepresentation().apply {
                            this.username = username
                            isEnabled = true
                            email = "$username@example.com" // 기본 사용자 프로필은 로그인 전에 이 셋을 요구한다
                            firstName = "It"
                            lastName = "User"
                        },
                    )
                try {
                    val roleName = "a/b role $suffix"
                    clients.createRole(uuid, RoleRepresentation().apply { name = roleName })
                    val role = clients.getRole(uuid, roleName)
                    assertEquals(roleName, role.name)
                    assertTrue(clients.roles(uuid).any { it.name == roleName })

                    val renamed = "renamed $suffix"
                    clients.updateRole(uuid, roleName, role.apply { name = renamed })
                    assertFailsWith<KeycloakAdminException.NotFound> { clients.getRole(uuid, roleName) }
                    val current = clients.getRole(uuid, renamed)

                    users.addClientRoles(userId, uuid, listOf(current))
                    users.removeClientRoles(userId, uuid, emptyList()) // 빈 목록은 아무것도 지우지 않는다
                    assertEquals(listOf(renamed), users.clientRoles(userId, uuid).map { it.name })
                    users.removeClientRoles(userId, uuid, listOf(current))
                    assertEquals(listOf(), users.clientRoles(userId, uuid).map { it.name })
                    clients.deleteRole(uuid, renamed)
                    assertFailsWith<KeycloakAdminException.NotFound> { clients.getRole(uuid, renamed) }

                    val oldSecret = clients.getSecret(uuid).value
                    val newSecret = clients.regenerateSecret(uuid).value
                    assertNotEquals(oldSecret, newSecret)
                    assertEquals(newSecret, clients.getSecret(uuid).value)

                    val password = "fake-password-$suffix"
                    users.resetPassword(userId, password, false)
                    val credentials = users.credentials(userId)
                    assertEquals(listOf(CredentialRepresentation.PASSWORD), credentials.map { it.type })

                    assertEquals(401, passwordLogin(clientId, oldSecret, username, password))
                    assertEquals(0, users.sessions(userId).size)
                    assertEquals(200, passwordLogin(clientId, newSecret, username, password))
                    assertEquals(listOf(userId), users.sessions(userId).map { it.userId })
                    users.logout(userId)
                    assertEquals(0, users.sessions(userId).size)

                    users.deleteCredential(userId, credentials.single().id)
                    assertEquals(0, users.credentials(userId).size)
                } finally {
                    runCatching { users.delete(userId) }
                    runCatching { clients.delete(uuid) }
                }
            }
        }

    // password 그랜트의 상태 — SDK 에는 이 그랜트가 없어 SDK 밖에서 부른다.
    private fun passwordLogin(
        clientId: String,
        secret: String,
        username: String,
        password: String,
    ): Int {
        val form =
            mapOf(
                "grant_type" to "password",
                "client_id" to clientId,
                "client_secret" to secret,
                "username" to username,
                "password" to password,
            ).entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }
        val request =
            HttpRequest
                .newBuilder(URI("${container.authServerUrl}/realms/it-realm/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
    }

    // admin 의 자기 토큰 그랜트가 틀린 client secret 으로 실패하면(실 Keycloak 은 401) 전송 오류도 admin 계열도 아니라 인증
    // 오류다(등록부 token-response-class-divergent D4). 전에는 KeycloakTransportException 이었다.

    /**
     * `AdminClient.forRealm` 을 실서버로 — master 렐름의 서비스 계정이 보기로 it-realm 의 사용자를 만들고 읽고 지운다. 그 사용자가 정말
     * it-realm 에 있다: 그 렐름 자신의 클라이언트가 돌려받은 id 로 읽고, master 자신의 `users()` 에는 없다.
     */
    @Test
    fun `forRealm — the master service account manages a user of another realm`(): Unit =
        runBlocking {
            KeycloakClient.create(masterAdminConfig()).use { master ->
                KeycloakClient.create(config()).use { itRealm ->
                    val users = master.admin.forRealm("it-realm").users()
                    val name = "kotlin-it-other-realm-${UUID.randomUUID()}"
                    val id =
                        users.create(
                            UserRepresentation().apply {
                                username = name
                                isEnabled = true
                            },
                        )
                    var deleted = false
                    try {
                        assertEquals(name, users.get(id).username)
                        assertEquals(
                            name,
                            itRealm.admin
                                .users()
                                .get(id)
                                .username,
                        )
                        assertFailsWith<KeycloakAdminException.NotFound> { master.admin.users().get(id) }

                        users.delete(id)
                        deleted = true
                        assertFailsWith<KeycloakAdminException.NotFound> { users.get(id) }
                    } finally {
                        if (!deleted) runCatching { users.delete(id) }
                    }
                }
            }
        }

    @Test
    fun `a wrong client secret fails the admin call as an auth failure`(): Unit =
        runBlocking {
            val wrong =
                KeycloakConfig(
                    serverUrl = container.authServerUrl,
                    realm = "it-realm",
                    clientId = "it-client",
                    clientSecret = "not-the-secret".toCharArray(),
                    scopes = listOf("openid"),
                )
            KeycloakClient.create(wrong).use { kc ->
                val e = assertFailsWith<KeycloakAuthException> { kc.admin.users().search("x", 0, 1) }
                assertEquals("Admin token request failed: HTTP 401", e.message)
            }
        }

    /**
     * 공개(시크릿 없는) 클라이언트도 refresh 와 logout 을 할 수 있어야 한다 — 서버가 허용한다.
     *
     * 실측(2026-09-24, KC 26.6): 공개 클라이언트의 refresh_token 그랜트 200 · logout 204 후 같은
     * refresh 토큰은 "Session not active". 토큰은 SDK 밖에서(비밀번호 그랜트, raw HTTP) 얻는다 —
     * SDK 에 ROPC 가 없다.
     */
    @Test
    fun `public client can refresh and logout against real server`(): Unit =
        runBlocking {
            val pub =
                KeycloakConfig(
                    serverUrl = container.authServerUrl,
                    realm = "it-realm",
                    clientId = "it-public",
                    scopes = listOf("openid"),
                )
            AuthClient(pub).use { publicAuth ->
                val refreshToken = passwordGrantRefreshToken("it-public")

                val refreshed = publicAuth.refresh(refreshToken)
                assertTrue(refreshed.accessToken.isNotBlank())

                val rotated = assertNotNull(refreshed.refreshToken)
                publicAuth.logout(rotated)
                // 로그아웃이 실제로 세션을 끝냈는가 — 같은 refresh 토큰은 이제 거부돼야 한다.
                assertFailsWith<KeycloakAuthException> { publicAuth.refresh(rotated) }
            }
        }

    private fun passwordGrantRefreshToken(clientId: String): String {
        val body = "grant_type=password&client_id=$clientId&username=alice&password=alice-password&scope=openid"
        val response =
            HttpClient.newHttpClient().send(
                HttpRequest
                    .newBuilder(URI.create("${container.authServerUrl}/realms/it-realm/protocol/openid-connect/token"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        assertEquals(200, response.statusCode(), response.body())
        val match = assertNotNull(Regex("\"refresh_token\":\"([^\"]+)\"").find(response.body()), response.body())
        return match.groupValues[1]
    }
}
