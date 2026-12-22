package io.github.xzawed.keycloak.admin

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.xzawed.keycloak.KeycloakAdminException
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.KeycloakConfigException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.keycloak.representations.idm.ClientRepresentation
import org.keycloak.representations.idm.GroupRepresentation
import org.keycloak.representations.idm.RoleRepresentation
import org.keycloak.representations.idm.UserRepresentation
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.reflect.KClass
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

// 인코딩이 필요한 이름 — 공백 · `/` · 비 ASCII(U+00E9).
private val AFR_OTHER = "my realm/" + 0xE9.toChar()
private const val AFR_OTHER_PATH = "/admin/realms/my%20realm%2F%C3%A9/"
private const val AFR_ROLE = """{"id":"rid","name":"reader"}"""
private const val AFR_CREATED = "Location:new-1"
private const val AFR_GRANT = "/realms/r/protocol/openid-connect/token"

/**
 * `AdminClient.forRealm` — 네 자원의 **공개 메서드 전부**가 다른 realm 의 경로로 나가고 토큰은 설정된 realm 의 하나를 함께 쓴다(Java
 * `AdminForRealmTest` 동형). 서버는 JDK HttpServer 로 요청을 날것 그대로 적는다: 토큰 요청은 n 번째에 `tok<n>` 을 주고, 만들기는 자기
 * 컬렉션 아래 id 를 `Location` 으로, 읽기는 [answer] 를 답한다.
 */
internal class AdminForRealmTest {
    // 메서드 하나 — realm 뒤의 「동사 날것-대상」 · 서버의 답(null 이면 본문 없는 204, `Location:<id>` 면 201) · 부르기.
    private class Call(
        val name: String,
        val verb: String,
        val target: String,
        val answer: String? = null,
        val run: suspend (RealmAdmin) -> Any?,
    )

    private val role =
        RoleRepresentation().apply {
            id = "rid"
            name = "reader"
        }
    private val user = UserRepresentation().apply { username = "alice" }

    private val calls =
        listOf(
            Call("users.create", "POST", "users", AFR_CREATED) { it.users().create(user) },
            Call("users.get", "GET", "users/u1", """{"id":"u1"}""") { it.users().get("u1") },
            Call("users.search", "GET", "users?search=al&first=0&max=5", "[]") { it.users().search("al", 0, 5) },
            Call("users.findByUsername", "GET", "users?username=alice&first=0&max=2&exact=true", "[]") {
                it.users().findByUsername("alice")
            },
            Call("users.update", "PUT", "users/u1") { it.users().update("u1", user) },
            Call("users.delete", "DELETE", "users/u1") { it.users().delete("u1") },
            Call("users.realmRoles", "GET", "users/u1/role-mappings/realm", "[$AFR_ROLE]") { it.users().realmRoles("u1") },
            Call("users.addRealmRoles", "POST", "users/u1/role-mappings/realm") { it.users().addRealmRoles("u1", listOf(role)) },
            Call("users.removeRealmRoles", "DELETE", "users/u1/role-mappings/realm") {
                it.users().removeRealmRoles("u1", listOf(role))
            },
            Call("users.groups", "GET", "users/u1/groups?first=0&max=5", "[]") { it.users().groups("u1", 0, 5) },
            Call("users.joinGroup", "PUT", "users/u1/groups/g1") { it.users().joinGroup("u1", "g1") },
            Call("users.leaveGroup", "DELETE", "users/u1/groups/g1") { it.users().leaveGroup("u1", "g1") },
            Call("users.clientRoles", "GET", "users/u1/role-mappings/clients/c1", "[$AFR_ROLE]") {
                it.users().clientRoles("u1", "c1")
            },
            Call("users.addClientRoles", "POST", "users/u1/role-mappings/clients/c1") {
                it.users().addClientRoles("u1", "c1", listOf(role))
            },
            Call("users.removeClientRoles", "DELETE", "users/u1/role-mappings/clients/c1") {
                it.users().removeClientRoles("u1", "c1", listOf(role))
            },
            Call("users.resetPassword", "PUT", "users/u1/reset-password") {
                it.users().resetPassword("u1", "fake-password-for-tests", false)
            },
            Call("users.credentials", "GET", "users/u1/credentials", "[]") { it.users().credentials("u1") },
            Call("users.deleteCredential", "DELETE", "users/u1/credentials/k1") { it.users().deleteCredential("u1", "k1") },
            Call("users.sessions", "GET", "users/u1/sessions", "[]") { it.users().sessions("u1") },
            Call("users.logout", "POST", "users/u1/logout") { it.users().logout("u1") },
            Call("clients.create", "POST", "clients", AFR_CREATED) { it.clients().create(ClientRepresentation()) },
            Call("clients.get", "GET", "clients/c1", """{"id":"c1"}""") { it.clients().get("c1") },
            Call("clients.findByClientId", "GET", "clients?clientId=app", "[]") { it.clients().findByClientId("app") },
            Call("clients.update", "PUT", "clients/c1") { it.clients().update("c1", ClientRepresentation()) },
            Call("clients.delete", "DELETE", "clients/c1") { it.clients().delete("c1") },
            Call("clients.roles", "GET", "clients/c1/roles", "[]") { it.clients().roles("c1") },
            Call("clients.getRole", "GET", "clients/c1/roles/reader", AFR_ROLE) { it.clients().getRole("c1", "reader") },
            Call("clients.createRole", "POST", "clients/c1/roles") { it.clients().createRole("c1", role) },
            Call("clients.updateRole", "PUT", "clients/c1/roles/reader") { it.clients().updateRole("c1", "reader", role) },
            Call("clients.deleteRole", "DELETE", "clients/c1/roles/reader") { it.clients().deleteRole("c1", "reader") },
            Call("clients.getSecret", "GET", "clients/c1/client-secret", """{"type":"secret"}""") { it.clients().getSecret("c1") },
            Call("clients.regenerateSecret", "POST", "clients/c1/client-secret", """{"type":"secret"}""") {
                it.clients().regenerateSecret("c1")
            },
            Call("roles.create", "POST", "roles") { it.roles().create(role) },
            Call("roles.get", "GET", "roles/reader", AFR_ROLE) { it.roles().get("reader") },
            Call("roles.list", "GET", "roles", "[]") { it.roles().list() },
            Call("roles.update", "PUT", "roles/reader") { it.roles().update("reader", role) },
            Call("roles.delete", "DELETE", "roles/reader") { it.roles().delete("reader") },
            Call("groups.create", "POST", "groups", AFR_CREATED) { it.groups().create(GroupRepresentation()) },
            Call("groups.get", "GET", "groups/g1", """{"id":"g1"}""") { it.groups().get("g1") },
            Call("groups.list", "GET", "groups?first=0&max=5", "[]") { it.groups().list(0, 5) },
            Call("groups.update", "PUT", "groups/g1") { it.groups().update("g1", GroupRepresentation()) },
            Call("groups.delete", "DELETE", "groups/g1") { it.groups().delete("g1") },
            Call("groups.members", "GET", "groups/g1/members?first=0&max=5", "[]") { it.groups().members("g1", 0, 5) },
        )

    private lateinit var server: HttpServer
    private lateinit var workers: ExecutorService
    private val grants = CopyOnWriteArrayList<String>()
    private val requests = CopyOnWriteArrayList<String>()
    private val bearers = CopyOnWriteArrayList<String?>()

    @Volatile private var answer: (HttpExchange) -> String? = { "[]" }

    @Volatile private var refuseNextWith = 0

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        workers = Executors.newCachedThreadPool()
        server.executor = workers
        server.createContext("/") { serve(it) }
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        workers.shutdownNow()
    }

    private fun serve(ex: HttpExchange) {
        ex.requestBody.readAllBytes()
        var out: String?
        var status = 200
        synchronized(this) {
            if (ex.requestURI.rawPath.endsWith("/protocol/openid-connect/token")) {
                grants += ex.requestURI.toString()
                out = AdminStubIdp.tokenBody("tok${grants.size}")
            } else {
                requests += "${ex.requestMethod} ${ex.requestURI}"
                bearers += ex.requestHeaders.getFirst("Authorization")
                out = answer(ex)
                if (refuseNextWith != 0) {
                    status = refuseNextWith
                    refuseNextWith = 0
                    out = """{"error":"refused"}"""
                }
            }
        }
        val sent = out
        if (sent == null) {
            ex.sendResponseHeaders(204, -1)
        } else if (sent.startsWith("Location:")) {
            ex.responseHeaders.add("Location", "${base()}${ex.requestURI}/${sent.removePrefix("Location:")}")
            ex.sendResponseHeaders(201, -1)
        } else {
            val body = sent.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, body.size.toLong())
            ex.responseBody.write(body)
        }
        ex.close()
    }

    private fun base(): String = "http://127.0.0.1:${server.address.port}"

    private fun config(realm: String): KeycloakConfig =
        KeycloakConfig(
            serverUrl = base(),
            realm = realm,
            clientId = "app",
            clientSecret = "s3cr3t".toCharArray(),
            connectTimeout = Duration.ofSeconds(5),
            readTimeout = Duration.ofSeconds(10),
        )

    private fun publicFunctions(type: KClass<*>): Set<String> =
        type.declaredMemberFunctions
            .filter { it.visibility == KVisibility.PUBLIC }
            .map { it.name }
            .toSet()

    // 표가 네 자원의 공개 메서드 전부다 — 새 메서드가 표 없이 들어오면 여기서 멈춘다.
    @Test
    fun `the table is every public method of the four resources`() {
        val declared =
            mapOf(
                "users" to UsersResource::class,
                "clients" to ClientsResource::class,
                "roles" to RolesResource::class,
                "groups" to GroupsResource::class,
            ).flatMap { (name, type) -> publicFunctions(type).map { "$name.$it" } }
        assertEquals(declared.sorted(), calls.map { it.name }.sorted())
    }

    @Test
    fun `every method goes to the other realm with the configured realm's token`(): Unit =
        runBlocking {
            AdminClient(config("r")).use { admin ->
                val other = admin.forRealm(AFR_OTHER)
                assertEquals(listOf(), grants.toList(), "forRealm 은 요청을 보내지 않는다")
                for (call in calls) {
                    requests.clear()
                    answer = { call.answer }
                    val got = call.run(other)
                    assertEquals(listOf("${call.verb} $AFR_OTHER_PATH${call.target}"), requests.toList(), call.name)
                    // 만든 id 는 보기 자신의 컬렉션에 대한 Location 에서 읽는다
                    if (call.answer == AFR_CREATED) assertEquals("new-1", got, call.name)
                }

                // 보기를 쓴 뒤에도 클라이언트 자신의 호출은 설정된 realm 이다
                requests.clear()
                answer = { "[]" }
                admin.users().search("al", 0, 5)
                admin.clients().findByClientId("app")
                admin.roles().list()
                admin.groups().list(0, 5)
                assertEquals(
                    listOf(
                        "GET /admin/realms/r/users?search=al&first=0&max=5",
                        "GET /admin/realms/r/clients?clientId=app",
                        "GET /admin/realms/r/roles",
                        "GET /admin/realms/r/groups?first=0&max=5",
                    ),
                    requests.toList(),
                )
                assertEquals(calls.size + 4, bearers.size)
                assertEquals(setOf<String?>("Bearer tok1"), bearers.toSet())
            }
            assertEquals(listOf(AFR_GRANT), grants.toList(), "두 realm 에 그랜트 하나")
        }

    // 이름은 설정의 realm 과 같은 규칙으로 인코딩한다 — 그 realm 을 설정한 클라이언트가 보내는 요청과 같다.
    @Test
    fun `the realm name is encoded as a configured realm is`(): Unit =
        runBlocking {
            for (name in listOf(AFR_OTHER, "a;b=c", "%2e%2e", "s'", "...", "a?b#c")) {
                AdminClient(config(name)).use { configured ->
                    AdminClient(config("r")).use { admin ->
                        requests.clear()
                        configured.users().search("al", 0, 5)
                        configured.groups().delete("g1")
                        val wanted = requests.toList()
                        requests.clear()
                        admin.forRealm(name).users().search("al", 0, 5)
                        admin.forRealm(name).groups().delete("g1")
                        assertEquals(2, wanted.size, name)
                        assertEquals(wanted, requests.toList(), name)
                    }
                }
            }
        }

    @Test
    fun `a name the config refuses is refused alike before any request`() {
        AdminClient(config("r")).use { admin ->
            for (name in listOf("", " ", ".", "..")) {
                val wanted = assertFailsWith<KeycloakConfigException> { config(name) }
                val e = assertFailsWith<KeycloakConfigException>("'$name'") { admin.forRealm(name) }
                assertEquals(wanted.message, e.message)
                assertNull(e.cause)
            }
            admin.forRealm("...")
        }
        assertEquals(listOf(), grants.toList())
        assertEquals(listOf(), requests.toList())
    }

    // 두 realm 을 한 클라이언트로 동시에 — 답은 요청 경로의 realm 을 되울린다. 섞이면 남의 realm 이 온다.
    @Test
    fun `two realms at once do not mix`(): Unit =
        runBlocking {
            answer = { ex -> """{"id":"${ex.requestURI.rawPath.split("/")[3]}"}""" }
            AdminClient(config("r")).use { admin ->
                val gets =
                    listOf<Pair<String, suspend () -> String>>(
                        "r" to { admin.users().get("u1").id },
                        "a" to {
                            admin
                                .forRealm("a")
                                .users()
                                .get("u1")
                                .id
                        },
                        "b" to {
                            admin
                                .forRealm("b")
                                .users()
                                .get("u1")
                                .id
                        },
                    )
                val seen =
                    (gets + gets)
                        .map { (realm, get) -> async(Dispatchers.IO) { realm to (1..25).map { get() }.toSet() } }
                        .awaitAll()
                assertEquals(6, seen.size)
                for ((realm, got) in seen) assertEquals(setOf(realm), got)
                assertEquals(1, grants.size)
            }
        }

    // 보기의 401 은 함께 쓰는 토큰을 버린다 — 다음 호출은 클라이언트 자신의 것이라도 새 토큰을 보낸다.
    @Test
    fun `a 401 through the view invalidates the shared token`(): Unit =
        runBlocking {
            AdminClient(config("r")).use { admin ->
                val other = admin.forRealm(AFR_OTHER)
                other.roles().list()
                refuseNextWith = 401
                assertEquals(401, assertFailsWith<KeycloakAdminException> { other.roles().list() }.status)
                admin.roles().list()
                other.roles().list()
                assertEquals(listOf<String?>("Bearer tok1", "Bearer tok1", "Bearer tok2", "Bearer tok2"), bearers.toList())
                assertEquals(listOf(AFR_GRANT, AFR_GRANT), grants.toList())
            }
        }

    // 클라이언트를 닫으면 보기도 끝난다 — 닫은 클라이언트 자신의 호출과 같은 실패이고 요청이 없다.
    @Test
    fun `closing the client ends the view`(): Unit =
        runBlocking {
            val admin = AdminClient(config("r"))
            val other = admin.forRealm(AFR_OTHER)
            admin.close()
            val own = assertFailsWith<RuntimeException> { admin.roles().list() }
            val view = assertFailsWith<RuntimeException> { other.roles().list() }
            assertEquals(own.toString(), view.toString())
            assertEquals(listOf(), requests.toList())
        }

    // 공개 표면 — 자원 넷뿐이다: realm 목록 · raw · close 는 없고 공개 생성자도 없다.
    @Test
    fun `the view has the four resources only`() {
        assertEquals(setOf("users", "clients", "roles", "groups"), publicFunctions(RealmAdmin::class))
        assertEquals(listOf(), RealmAdmin::class.constructors.filter { it.visibility == KVisibility.PUBLIC })
        AdminClient(config("r")).use { assertFalse("s3cr3t" in it.forRealm(AFR_OTHER).toString()) }
    }
}
