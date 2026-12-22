package io.github.xzawed.keycloak.admin

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.github.xzawed.keycloak.KeycloakAdminException
import io.github.xzawed.keycloak.KeycloakConfig
import kotlinx.coroutines.runBlocking
import org.keycloak.representations.idm.RoleRepresentation
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

private const val ARW_REALM = "r"
private const val ARW_USERS = "/admin/realms/$ARW_REALM/users/"
private val ARW_TOKEN = """{"access_token":"good","token_type":"Bearer","expires_in":300}""".toByteArray()

/**
 * 관계 일곱(realm 역할 매핑 셋 · 사용자의 그룹 · 가입 · 탈퇴 · 그룹 멤버 — admin-relations-role-mapping-group-membership)이 실제로 보내는
 * 요청 — 동사 · 날것 대상(쿼리 포함) · 본문 — 과 404 의 변환(Java `AdminRelationsWireTest` 동형). 서버는 JDK HttpServer 로 받은 admin
 * 요청을 「동사 날것-대상」 과 본문으로 적고, [status] 로 답한다(GET 200 은 [listBody], 그 밖의 2xx 는 204).
 */
internal class AdminRelationsWireTest {
    private lateinit var server: HttpServer
    private val requests = CopyOnWriteArrayList<String>()
    private val bodies = CopyOnWriteArrayList<String>()

    @Volatile private var status = 200

    @Volatile private var listBody = "[]"

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { ex ->
            val body = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
            if (ex.requestURI.rawPath.endsWith("/protocol/openid-connect/token")) {
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, ARW_TOKEN.size.toLong())
                ex.responseBody.write(ARW_TOKEN)
            } else {
                requests += "${ex.requestMethod} ${ex.requestURI}"
                bodies += body
                if (status != 200) {
                    val error = """{"error":"not found"}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(status, error.size.toLong())
                    ex.responseBody.write(error)
                } else if (ex.requestMethod == "GET") {
                    val out = listBody.toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, out.size.toLong())
                    ex.responseBody.write(out)
                } else {
                    ex.sendResponseHeaders(204, -1)
                }
            }
            ex.close()
        }
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop(0)
    }

    private fun admin(): AdminClient =
        AdminClient(
            KeycloakConfig(
                serverUrl = "http://127.0.0.1:${server.address.port}",
                realm = ARW_REALM,
                clientId = "app",
                clientSecret = "s3cr3t".toCharArray(),
                connectTimeout = Duration.ofSeconds(5),
                readTimeout = Duration.ofSeconds(5),
            ),
        )

    private fun role(
        id: String,
        name: String,
    ): RoleRepresentation =
        RoleRepresentation().apply {
            this.id = id
            this.name = name
        }

    @Test
    fun `realmRoles gets the direct realm mappings and reads the list`(): Unit =
        runBlocking {
            listBody = """[{"id":"rid","name":"reader"}]"""
            val got = admin().use { it.users().realmRoles("u1") }
            assertEquals(listOf("GET ${ARW_USERS}u1/role-mappings/realm"), requests)
            assertEquals(listOf("rid" to "reader"), got.map { it.id to it.name })
        }

    // 본문은 받은 표현의 JSON 배열이다 — 이름만으로 해석하지 않는다(id · name 그대로).
    @Test
    fun `add and remove realm roles send the representations as a JSON array`(): Unit =
        runBlocking {
            admin().use {
                it.users().addRealmRoles("u1", listOf(role("rid", "reader")))
                it.users().removeRealmRoles("u1", listOf(role("rid", "reader"), role("wid", "writer")))
            }
            assertEquals(
                listOf("POST ${ARW_USERS}u1/role-mappings/realm", "DELETE ${ARW_USERS}u1/role-mappings/realm"),
                requests,
            )
            val json = ObjectMapper()
            val added = json.readTree(bodies[0])
            assertEquals(1, added.size())
            assertEquals("rid", added[0]["id"].asText())
            assertEquals("reader", added[0]["name"].asText())
            val removed = json.readTree(bodies[1])
            assertEquals(2, removed.size())
            assertEquals("writer", removed[1]["name"].asText())
        }

    @Test
    fun `groups sends first and max and reads the list`(): Unit =
        runBlocking {
            listBody = """[{"id":"g1","name":"team"}]"""
            val got = admin().use { it.users().groups("u1", 2, 3) }
            assertEquals(listOf("GET ${ARW_USERS}u1/groups?first=2&max=3"), requests)
            assertEquals("team", got.single().name)
        }

    // 가입 · 탈퇴는 본문 없이 `/users/<사용자>/groups/<그룹>` 으로 — 두 조각 모두 SDK 의 인코딩이다.
    @Test
    fun `join and leave group put and delete the membership path without a body`(): Unit =
        runBlocking {
            admin().use {
                it.users().joinGroup("u1", "g1")
                it.users().leaveGroup("u1", "g1")
                it.users().joinGroup("u 1", "g;1")
            }
            assertEquals(
                listOf("PUT ${ARW_USERS}u1/groups/g1", "DELETE ${ARW_USERS}u1/groups/g1", "PUT ${ARW_USERS}u%201/groups/g%3B1"),
                requests,
            )
            assertEquals(listOf("", "", ""), bodies.toList())
        }

    @Test
    fun `members sends first and max and reads the list`(): Unit =
        runBlocking {
            listBody = """[{"id":"u1","username":"alice"}]"""
            val got = admin().use { it.groups().members("g1", 2, 3) }
            assertEquals(listOf("GET /admin/realms/$ARW_REALM/groups/g1/members?first=2&max=3"), requests)
            assertEquals("alice", got.single().username)
        }

    // 404 는 일곱 모두 KeycloakAdminException.NotFound 다(경계 변환 — 하위 NotFoundException 이 새지 않는다).
    @Test
    fun `a 404 is NotFound on every relation method`(): Unit =
        runBlocking {
            status = 404
            val calls =
                linkedMapOf<String, suspend (AdminClient) -> Unit>(
                    "realmRoles" to { a -> a.users().realmRoles("u1") },
                    "addRealmRoles" to { a -> a.users().addRealmRoles("u1", listOf(role("rid", "reader"))) },
                    "removeRealmRoles" to { a -> a.users().removeRealmRoles("u1", listOf(role("rid", "reader"))) },
                    "groups" to { a -> a.users().groups("u1", 0, 10) },
                    "joinGroup" to { a -> a.users().joinGroup("u1", "g1") },
                    "leaveGroup" to { a -> a.users().leaveGroup("u1", "g1") },
                    "members" to { a -> a.groups().members("g1", 0, 10) },
                )
            val wrong = mutableListOf<String>()
            admin().use { admin ->
                for ((name, call) in calls) {
                    try {
                        call(admin)
                        wrong += "$name returned"
                    } catch (_: KeycloakAdminException.NotFound) {
                        // 기대한 변환
                    } catch (e: RuntimeException) {
                        wrong += "$name → ${e::class.qualifiedName}"
                    }
                }
            }
            assertEquals(listOf(), wrong, wrong.joinToString("\n"))
            assertEquals(7, requests.size, requests.toString())
        }
}
