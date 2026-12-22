package io.github.xzawed.keycloak.admin

import com.sun.net.httpserver.HttpServer
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.KeycloakTransportException
import io.github.xzawed.keycloak.adminPathSegment
import kotlinx.coroutines.runBlocking
import org.keycloak.representations.idm.ClientRepresentation
import org.keycloak.representations.idm.GroupRepresentation
import org.keycloak.representations.idm.RealmRepresentation
import org.keycloak.representations.idm.RoleRepresentation
import org.keycloak.representations.idm.UserRepresentation
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

private const val APS_REALM = "r"
private const val APS_DOT_SEGMENT = "admin request failed: a path segment cannot be \".\" or \"..\""
private const val APS_UNENCODABLE = "admin request failed: a path segment has no valid UTF-8 encoding"
private val APS_TOKEN = """{"access_token":"good","token_type":"Bearer","expires_in":300}""".toByteArray()
private val APS_EMPTY_OBJECT = "{}".toByteArray()
private val APS_EMPTY_ARRAY = "[]".toByteArray()
private const val APS_USERS = "/admin/realms/$APS_REALM/users/"
private const val APS_CLIENTS = "/admin/realms/$APS_REALM/clients/"

// 목록을 돌려주는 읽기의 경로 — 서버는 그 GET 에 `[]` 를 답한다(목록 읽기는 최상위 배열만 쓴다).
private fun apsListRead(rawPath: String): Boolean =
    rawPath.endsWith("/role-mappings/realm") ||
        rawPath.endsWith("/groups") ||
        rawPath.endsWith("/members") ||
        rawPath.contains("/role-mappings/clients/") ||
        rawPath.endsWith("/roles") ||
        rawPath.endsWith("/credentials") ||
        rawPath.endsWith("/sessions")

// 값 → 나가야 할 조각(봉인된 규칙의 ENCODED 칸). é 는 소스 인코딩에 기대지 않게 코드 포인트로 쓴다.
private val APS_ENCODED: List<Pair<String, String>> =
    listOf(
        "a/b?c#d e%f" to "a%2Fb%3Fc%23d%20e%25f",
        0xE9.toChar().toString() to "%C3%A9",
        "x\\..\\.." to "x%5C..%5C..",
        ".%2E" to ".%252E",
        "%2E%2E" to "%252E%252E",
        ";" to "%3B",
        "..." to "...",
        "%2F" to "%252F",
        "?x" to "%3Fx",
        "a/b" to "a%2Fb",
    )

/**
 * 호출자 값을 URL 경로에 넣는 파사드 메서드 열다섯(get · update · delete × users · clients · groups · roles(이름) · realms(realm 이름))은
 * 값 `.` · `..` 를 admin 요청 전에 거부하고(전송 예외 · 아홉 언어 공통 문구 · 값을 인용하는 원인 없음), 그 밖의 값은 정확히 **한** 경로
 * 조각으로 보낸다 — UTF-8 바이트 중 RFC 3986 unreserved(`A-Z a-z 0-9 - . _ ~`) 밖은 전부 대문자 `%XX`(묶음 w, Java
 * `AdminPathSegmentTest` 동형). 다른 레인에서는 `users.delete("..")` 가 HTTP 클라이언트의 점 조각 해석으로 `DELETE /admin/realms/<realm>/`
 * 이 되어 실 Keycloak 26.6 이 realm 을 지웠다.
 *
 * 판정은 서버가 받은 **날것** 요청 대상(요청 줄의 것 — `URI.toString()`)이다. 디코드 · 정규화한 경로로 비교하면 바로 이 결함이 가려진다.
 * 서버는 JDK HttpServer 로 토큰 요청과 admin 요청(메서드 · 날것 대상)을 적는다. GET 에는 `application/json` 의 `{}` 를, 그 밖에는 204 를
 * 답한다.
 */
internal class AdminPathSegmentTest {
    // 파사드 메서드(의 경로 인자) 하나 — 이름 · HTTP 동사 · 컬렉션(realms 는 null — 경로가 `/admin/realms/<조각>`) · 부르기. [target] 이
    // 있으면 그것이 조각 → 날것 대상이다(관계 메서드 — 조각이 마지막이 아니거나 쿼리가 붙는다).
    private class Method(
        val name: String,
        val verb: String,
        val collection: String?,
        val target: ((String) -> String)? = null,
        val call: suspend (AdminClient, String) -> Unit,
    )

    // 열다섯 CRUD · 관계 일곱의 경로 인자 아홉(joinGroup · leaveGroup 은 사용자 · 그룹 두 자리) · 클라이언트 역할과 사용자 하위 자원
    // 열다섯의 경로 인자 스물둘(값이 둘인 일곱은 자리마다 한 행) — update 는 파사드가 받는 가장 작은 표현을 싣는다. 목록 읽기의 대상은 쿼리까지 날것 그대로다.
    private val methods: List<Method> =
        listOf(
            Method("users.realmRoles", "GET", null, { s -> "$APS_USERS$s/role-mappings/realm" }) { a, v -> a.users().realmRoles(v) },
            Method("users.addRealmRoles", "POST", null, { s -> "$APS_USERS$s/role-mappings/realm" }) { a, v ->
                a.users().addRealmRoles(v, listOf(RoleRepresentation()))
            },
            Method("users.removeRealmRoles", "DELETE", null, { s -> "$APS_USERS$s/role-mappings/realm" }) { a, v ->
                a.users().removeRealmRoles(v, listOf(RoleRepresentation()))
            },
            Method("users.groups", "GET", null, { s -> "$APS_USERS$s/groups?first=0&max=10" }) { a, v -> a.users().groups(v, 0, 10) },
            Method("users.joinGroup(user)", "PUT", null, { s -> "$APS_USERS$s/groups/g1" }) { a, v -> a.users().joinGroup(v, "g1") },
            Method("users.joinGroup(group)", "PUT", null, { s -> "${APS_USERS}u1/groups/$s" }) { a, v -> a.users().joinGroup("u1", v) },
            Method("users.leaveGroup(user)", "DELETE", null, { s -> "$APS_USERS$s/groups/g1" }) { a, v -> a.users().leaveGroup(v, "g1") },
            Method("users.leaveGroup(group)", "DELETE", null, { s -> "${APS_USERS}u1/groups/$s" }) { a, v ->
                a.users().leaveGroup("u1", v)
            },
            Method("groups.members", "GET", null, { s -> "/admin/realms/$APS_REALM/groups/$s/members?first=0&max=10" }) { a, v ->
                a.groups().members(v, 0, 10)
            },
            Method("clients.roles", "GET", null, { s -> "$APS_CLIENTS$s/roles" }) { a, v -> a.clients().roles(v) },
            Method("clients.getRole(client)", "GET", null, { s -> "$APS_CLIENTS$s/roles/r1" }) { a, v -> a.clients().getRole(v, "r1") },
            Method("clients.getRole(name)", "GET", null, { s -> "${APS_CLIENTS}c1/roles/$s" }) { a, v -> a.clients().getRole("c1", v) },
            Method("clients.createRole", "POST", null, { s -> "$APS_CLIENTS$s/roles" }) { a, v ->
                a.clients().createRole(v, RoleRepresentation())
            },
            Method("clients.updateRole(client)", "PUT", null, { s -> "$APS_CLIENTS$s/roles/r1" }) { a, v ->
                a.clients().updateRole(v, "r1", RoleRepresentation())
            },
            Method("clients.updateRole(name)", "PUT", null, { s -> "${APS_CLIENTS}c1/roles/$s" }) { a, v ->
                a.clients().updateRole("c1", v, RoleRepresentation())
            },
            Method("clients.deleteRole(client)", "DELETE", null, { s -> "$APS_CLIENTS$s/roles/r1" }) { a, v ->
                a.clients().deleteRole(v, "r1")
            },
            Method("clients.deleteRole(name)", "DELETE", null, { s -> "${APS_CLIENTS}c1/roles/$s" }) { a, v ->
                a.clients().deleteRole("c1", v)
            },
            Method("clients.getSecret", "GET", null, { s -> "$APS_CLIENTS$s/client-secret" }) { a, v -> a.clients().getSecret(v) },
            Method("clients.regenerateSecret", "POST", null, { s -> "$APS_CLIENTS$s/client-secret" }) { a, v ->
                a.clients().regenerateSecret(v)
            },
            Method("users.clientRoles(user)", "GET", null, { s -> "$APS_USERS$s/role-mappings/clients/c1" }) { a, v ->
                a.users().clientRoles(v, "c1")
            },
            Method("users.clientRoles(client)", "GET", null, { s -> "${APS_USERS}u1/role-mappings/clients/$s" }) { a, v ->
                a.users().clientRoles("u1", v)
            },
            Method("users.addClientRoles(user)", "POST", null, { s -> "$APS_USERS$s/role-mappings/clients/c1" }) { a, v ->
                a.users().addClientRoles(v, "c1", listOf(RoleRepresentation()))
            },
            Method("users.addClientRoles(client)", "POST", null, { s -> "${APS_USERS}u1/role-mappings/clients/$s" }) { a, v ->
                a.users().addClientRoles("u1", v, listOf(RoleRepresentation()))
            },
            Method("users.removeClientRoles(user)", "DELETE", null, { s -> "$APS_USERS$s/role-mappings/clients/c1" }) { a, v ->
                a.users().removeClientRoles(v, "c1", listOf(RoleRepresentation()))
            },
            Method("users.removeClientRoles(client)", "DELETE", null, { s -> "${APS_USERS}u1/role-mappings/clients/$s" }) { a, v ->
                a.users().removeClientRoles("u1", v, listOf(RoleRepresentation()))
            },
            Method("users.resetPassword", "PUT", null, { s -> "$APS_USERS$s/reset-password" }) { a, v ->
                a.users().resetPassword(v, "fake-pw", false)
            },
            Method("users.credentials", "GET", null, { s -> "$APS_USERS$s/credentials" }) { a, v -> a.users().credentials(v) },
            Method("users.deleteCredential(user)", "DELETE", null, { s -> "$APS_USERS$s/credentials/k1" }) { a, v ->
                a.users().deleteCredential(v, "k1")
            },
            Method("users.deleteCredential(credential)", "DELETE", null, { s -> "${APS_USERS}u1/credentials/$s" }) { a, v ->
                a.users().deleteCredential("u1", v)
            },
            Method("users.sessions", "GET", null, { s -> "$APS_USERS$s/sessions" }) { a, v -> a.users().sessions(v) },
            Method("users.logout", "POST", null, { s -> "$APS_USERS$s/logout" }) { a, v -> a.users().logout(v) },
            Method("users.get", "GET", "users") { a, v -> a.users().get(v) },
            Method("users.update", "PUT", "users") { a, v -> a.users().update(v, UserRepresentation()) },
            Method("users.delete", "DELETE", "users") { a, v -> a.users().delete(v) },
            Method("clients.get", "GET", "clients") { a, v -> a.clients().get(v) },
            Method("clients.update", "PUT", "clients") { a, v -> a.clients().update(v, ClientRepresentation()) },
            Method("clients.delete", "DELETE", "clients") { a, v -> a.clients().delete(v) },
            Method("groups.get", "GET", "groups") { a, v -> a.groups().get(v) },
            Method("groups.update", "PUT", "groups") { a, v -> a.groups().update(v, GroupRepresentation()) },
            Method("groups.delete", "DELETE", "groups") { a, v -> a.groups().delete(v) },
            Method("roles.get", "GET", "roles") { a, v -> a.roles().get(v) },
            Method("roles.update", "PUT", "roles") { a, v -> a.roles().update(v, RoleRepresentation()) },
            Method("roles.delete", "DELETE", "roles") { a, v -> a.roles().delete(v) },
            Method("realms.get", "GET", null) { a, v -> a.realms().get(v) },
            Method("realms.update", "PUT", null) { a, v -> a.realms().update(v, RealmRepresentation()) },
            Method("realms.delete", "DELETE", null) { a, v -> a.realms().delete(v) },
        )

    private lateinit var server: HttpServer
    private val tokenRequests = CopyOnWriteArrayList<String>()

    // 받은 admin 요청 — 「메서드 날것-대상」.
    private val adminRequests = CopyOnWriteArrayList<String>()

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            val target = ex.requestURI.toString()
            if (ex.requestURI.rawPath.endsWith("/protocol/openid-connect/token")) {
                tokenRequests += target
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, APS_TOKEN.size.toLong())
                ex.responseBody.write(APS_TOKEN)
            } else {
                adminRequests += "${ex.requestMethod} $target"
                // 시크릿 재발급은 POST 인데 표현을 돌려준다.
                if (ex.requestMethod == "GET" || ex.requestURI.rawPath.endsWith("/client-secret")) {
                    val body = if (apsListRead(ex.requestURI.rawPath)) APS_EMPTY_ARRAY else APS_EMPTY_OBJECT
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.write(body)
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
                realm = APS_REALM,
                clientId = "app",
                clientSecret = "s3cr3t".toCharArray(),
                connectTimeout = Duration.ofSeconds(5),
                readTimeout = Duration.ofSeconds(5),
            ),
        )

    // 그 메서드가 그 조각에 보낼 날것 대상 — `/admin/realms/<realm>/<컬렉션>/<조각>`, realms 는 `/admin/realms/<조각>`.
    private fun target(
        m: Method,
        segment: String,
    ): String =
        m.target?.invoke(segment)
            ?: if (m.collection == null) "/admin/realms/$segment" else "/admin/realms/$APS_REALM/${m.collection}/$segment"

    private suspend fun attempt(
        m: Method,
        admin: AdminClient,
        value: String,
    ): Throwable? =
        try {
            m.call(admin, value)
            null
        } catch (t: Throwable) {
            t
        }

    private fun describe(t: Throwable?): String =
        if (t == null) "returned" else "${t::class.simpleName}: ${t.message}" + (t.cause?.let { " (cause $it)" } ?: "")

    // REFUSED 칸 — `.` · `..` 는 전송 예외(정확한 문구 · 원인 없음)이고 admin 요청이 0 이다(토큰 요청은 어느 쪽이든 된다).
    @Test
    fun `a dot segment is refused before any admin request`(): Unit =
        runBlocking {
            val wrong = mutableListOf<String>()
            admin().use { admin ->
                for (m in methods) {
                    for (value in listOf(".", "..")) {
                        adminRequests.clear()
                        val thrown = attempt(m, admin, value)
                        if (thrown !is KeycloakTransportException ||
                            thrown.message != APS_DOT_SEGMENT ||
                            thrown.cause != null ||
                            adminRequests.isNotEmpty()
                        ) {
                            wrong += "${m.name}(\"$value\") → ${describe(thrown)} · admin requests $adminRequests"
                        }
                    }
                }
            }
            assertEquals(listOf(), wrong, wrong.joinToString("\n"))
        }

    // 조각 하나를 만드는 자리(adminPathSegment) 그 자체 — ASCII 128 개 하나하나(앞에 `a` 를 붙여 `.` 하나가 거부 칸이 되지 않게)와 UTF-8
    // 두 · 세 · 네 바이트. 기대값은 unreserved 를 범위로 따로 적는다(구현의 목록을 다시 쓰지 않는다).
    @Test
    fun `the segment writes every byte outside unreserved as uppercase hex`() {
        val wrong = mutableListOf<String>()
        for (c in 0 until 0x80) {
            val ch = c.toChar()
            val unreserved = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~'
            val expected = "a" + if (unreserved) ch.toString() else "%%%02X".format(c)
            val got = adminPathSegment("a$ch")
            if (got != expected) wrong += "U+${"%04X".format(c)} → $got (expected $expected)"
        }
        val multiByte =
            mapOf(
                String(Character.toChars(0xE9)) to "%C3%A9",
                String(Character.toChars(0x20AC)) to "%E2%82%AC",
                String(Character.toChars(0x1F600)) to "%F0%9F%98%80",
            )
        for ((value, expected) in multiByte) {
            val got = adminPathSegment(value)
            if (got != expected) wrong += "${value.codePointAt(0)} → $got (expected $expected)"
        }
        assertEquals(listOf(), wrong, wrong.joinToString("\n"))
    }

    // 인코딩할 수 없는 값(짝 없는 서로게이트) — 전송 예외(정확한 문구 · 원인 없음), admin 요청 0. 값은 코드 포인트로 만든다.
    private fun unencodableValues(): List<String> =
        listOf(
            0xD800.toChar().toString(),
            0xDFFF.toChar().toString(),
            "a" + 0xDC00.toChar() + "b",
            "a" + 0xDBFF.toChar(),
            0xDC00.toChar().toString() + 0xD800.toChar(),
        )

    private fun codes(value: String): List<String> = value.map { "U+%04X".format(it.code) }

    @Test
    fun `an unencodable segment is refused before any admin request`(): Unit =
        runBlocking {
            val wrong = mutableListOf<String>()
            admin().use { admin ->
                for (m in methods) {
                    for (value in unencodableValues()) {
                        adminRequests.clear()
                        val thrown = attempt(m, admin, value)
                        if (thrown !is KeycloakTransportException ||
                            thrown.message != APS_UNENCODABLE ||
                            thrown.cause != null ||
                            adminRequests.isNotEmpty()
                        ) {
                            wrong += "${m.name}(${codes(value)}) → ${describe(thrown)} · admin requests $adminRequests"
                        }
                    }
                }
            }
            assertEquals(listOf(), wrong, wrong.joinToString("\n"))
        }

    // 통제 — 유효한 값은 예전과 바이트가 같다(짝 있는 서로게이트 · U+FFFD · U+FFFE · NUL · 빈 문자열).
    @Test
    fun `an unencodable segment control keeps valid values byte identical`() {
        val cases =
            mapOf(
                String(Character.toChars(0x1F600)) to "%F0%9F%98%80",
                "a" + String(Character.toChars(0x1F600)) + "b" to "a%F0%9F%98%80b",
                0xFFFD.toChar().toString() to "%EF%BF%BD",
                0xFFFE.toChar().toString() to "%EF%BF%BE",
                0.toChar().toString() to "%00",
                "" to "",
            )
        val wrong = mutableListOf<String>()
        for ((value, expected) in cases) {
            val got = adminPathSegment(value)
            if (got != expected) wrong += "${codes(value)} → $got (expected $expected)"
        }
        assertEquals(listOf(), wrong, wrong.joinToString("\n"))
    }

    // ENCODED 칸 — 그 밖의 값은 그 메서드의 동사로 admin 요청 정확히 하나, 대상의 마지막 조각이 규칙의 인코딩 그대로다.
    @Test
    fun `every other value goes out as exactly one encoded segment`(): Unit =
        runBlocking {
            val wrong = mutableListOf<String>()
            admin().use { admin ->
                for (m in methods) {
                    for ((value, segment) in APS_ENCODED) {
                        adminRequests.clear()
                        val thrown = attempt(m, admin, value)
                        val expected = listOf("${m.verb} ${target(m, segment)}")
                        if (thrown != null || adminRequests != expected) {
                            wrong += "${m.name}(\"$value\") → " + (if (thrown == null) "" else "${describe(thrown)} · ") +
                                "sent $adminRequests · expected $expected"
                        }
                    }
                }
            }
            assertEquals(listOf(), wrong, wrong.joinToString("\n"))
        }
}
