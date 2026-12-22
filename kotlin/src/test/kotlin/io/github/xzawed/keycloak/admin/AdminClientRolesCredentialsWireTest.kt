package io.github.xzawed.keycloak.admin

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.github.xzawed.keycloak.KeycloakAdminException
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.KeycloakTransportException
import kotlinx.coroutines.runBlocking
import org.keycloak.representations.idm.CredentialRepresentation
import org.keycloak.representations.idm.RoleRepresentation
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CRC_CLIENTS = "/admin/realms/r/clients/"
private const val CRC_USERS = "/admin/realms/r/users/"
private const val CRC_ROLE = """{"id":"rid","name":"reader","composite":false}"""
private const val CRC_PASSWORD = "fake-password-for-tests"
private const val CRC_SECRET = "fake-secret-for-tests"
private const val CRC_SECRET_ANSWER = """{"type":"secret","value":"$CRC_SECRET"}"""
private val CRC_TOKEN = """{"access_token":"good","token_type":"Bearer","expires_in":300}""".toByteArray()

/**
 * 클라이언트 역할 · 시크릿과 사용자의 클라이언트 역할 매핑 · 자격 · 세션 열다섯이 실제로 보내는 요청 — 동사 · 날것 대상(쿼리 포함) · 본문 — 과
 * 읽은 값, 상태 → SDK 예외, 빈 역할 목록, 그리고 비밀번호 · 시크릿이 예외 문자열로 새지 않는지(Java
 * `AdminClientRolesCredentialsWireTest` 동형). 서버는 JDK HttpServer 로 admin 요청을 적고 [status] · [answer] 로 답한다([answer] 가
 * null 이면 본문 없는 204).
 */
internal class AdminClientRolesCredentialsWireTest {
    // 메서드 하나 — 보내야 할 「동사 날것-대상」 · 본문(JSON, 없으면 빈 문자열) · 서버의 답(null 이면 204) · 읽은 값 · 부르기.
    private class Wire(
        val name: String,
        val request: String,
        val body: String = "",
        val answer: String? = null,
        val value: Any = Unit,
        val call: suspend (AdminClient) -> Any,
    )

    private fun role(
        id: String?,
        name: String,
    ): RoleRepresentation =
        RoleRepresentation().apply {
            this.id = id
            this.name = name
        }

    private val reader = listOf(role("rid", "reader"))

    private val methods =
        listOf(
            Wire("clients.roles", "GET ${CRC_CLIENTS}c1/roles", answer = "[$CRC_ROLE]", value = listOf("rid=reader")) { a ->
                a.clients().roles("c1").map { "${it.id}=${it.name}" }
            },
            Wire("clients.getRole", "GET ${CRC_CLIENTS}c1/roles/a%2Fb%20role", answer = CRC_ROLE, value = "reader") { a ->
                a.clients().getRole("c1", "a/b role").name
            },
            Wire("clients.createRole", "POST ${CRC_CLIENTS}c1/roles", """{"name":"reader","composite":false}""") { a ->
                a.clients().createRole("c1", role(null, "reader"))
            },
            // 이름 바꾸기 — 경로는 지금 이름, 본문은 새 이름이다.
            Wire(
                "clients.updateRole",
                "PUT ${CRC_CLIENTS}c1/roles/old",
                """{"id":"rid","name":"new","composite":false}""",
            ) { a -> a.clients().updateRole("c1", "old", role("rid", "new")) },
            Wire("clients.deleteRole", "DELETE ${CRC_CLIENTS}c1/roles/reader") { a -> a.clients().deleteRole("c1", "reader") },
            Wire("clients.getSecret", "GET ${CRC_CLIENTS}c1/client-secret", answer = CRC_SECRET_ANSWER, value = CRC_SECRET) { a ->
                a.clients().getSecret("c1").value
            },
            Wire(
                "clients.regenerateSecret",
                "POST ${CRC_CLIENTS}c1/client-secret",
                answer = CRC_SECRET_ANSWER,
                value = CRC_SECRET,
            ) { a -> a.clients().regenerateSecret("c1").value },
            Wire(
                "users.clientRoles",
                "GET ${CRC_USERS}u1/role-mappings/clients/c1",
                answer = "[$CRC_ROLE]",
                value = listOf("rid=reader"),
            ) { a -> a.users().clientRoles("u1", "c1").map { "${it.id}=${it.name}" } },
            Wire("users.addClientRoles", "POST ${CRC_USERS}u1/role-mappings/clients/c1", "[$CRC_ROLE]") { a ->
                a.users().addClientRoles("u1", "c1", reader)
            },
            Wire("users.removeClientRoles", "DELETE ${CRC_USERS}u1/role-mappings/clients/c1", "[$CRC_ROLE]") { a ->
                a.users().removeClientRoles("u1", "c1", reader)
            },
            Wire(
                "users.resetPassword",
                "PUT ${CRC_USERS}u1/reset-password",
                """{"type":"password","value":"$CRC_PASSWORD","temporary":true}""",
            ) { a -> a.users().resetPassword("u1", CRC_PASSWORD, true) },
            Wire(
                "users.credentials",
                "GET ${CRC_USERS}u1/credentials",
                answer = """[{"id":"k1","type":"password","createdDate":1}]""",
                value = listOf("k1=password"),
            ) { a -> a.users().credentials("u1").map { "${it.id}=${it.type}" } },
            Wire("users.deleteCredential", "DELETE ${CRC_USERS}u1/credentials/k1") { a -> a.users().deleteCredential("u1", "k1") },
            Wire(
                "users.sessions",
                "GET ${CRC_USERS}u1/sessions",
                answer = """[{"id":"s1","userId":"u1","clients":{"c1":"app"},"transientUser":false}]""",
                value = listOf("s1=u1"),
            ) { a -> a.users().sessions("u1").map { "${it.id}=${it.userId}" } },
            Wire("users.logout", "POST ${CRC_USERS}u1/logout") { a -> a.users().logout("u1") },
        )

    private lateinit var server: HttpServer
    private val requests = CopyOnWriteArrayList<String>()
    private val bodies = CopyOnWriteArrayList<String>()
    private val lengths = CopyOnWriteArrayList<String>()

    @Volatile private var status = 200

    @Volatile private var answer: String? = null

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { ex ->
            val body = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
            var out: ByteArray? = CRC_TOKEN
            var code = 200
            if (!ex.requestURI.rawPath.endsWith("/protocol/openid-connect/token")) {
                requests += "${ex.requestMethod} ${ex.requestURI}"
                bodies += body
                lengths += ex.requestHeaders.getFirst("Content-Length") ?: "none"
                out = answer?.toByteArray()
                code = if (out == null) 204 else status
            }
            if (out == null) {
                ex.sendResponseHeaders(code, -1)
            } else {
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, out.size.toLong())
                ex.responseBody.write(out)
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
                realm = "r",
                clientId = "app",
                clientSecret = "s3cr3t".toCharArray(),
                connectTimeout = Duration.ofSeconds(5),
                readTimeout = Duration.ofSeconds(5),
            ),
        )

    private fun clear() {
        requests.clear()
        bodies.clear()
        lengths.clear()
    }

    @Test
    fun `each method sends its request and reads the answer`(): Unit =
        runBlocking {
            assertEquals(15, methods.size)
            val json = ObjectMapper()
            admin().use { admin ->
                for (m in methods) {
                    clear()
                    answer = m.answer
                    val got = m.call(admin)
                    assertEquals(listOf(m.request), requests, m.name)
                    if (m.body.isEmpty()) {
                        assertEquals("", bodies.single(), m.name)
                    } else {
                        assertEquals(json.readTree(m.body), json.readTree(bodies.single()), m.name) // 다른 멤버가 하나라도 있으면 다르다
                    }
                    assertEquals(m.value, got, m.name)
                }
            }
        }

    // 본문 없는 POST 둘은 admin-client 가 그 엔드포인트에 보내는 것과 같다 — `Content-Length: 0`.
    @Test
    fun `body-less posts send the content length the library sends`(): Unit =
        runBlocking {
            answer = """{"type":"secret"}"""
            admin().use { admin ->
                admin.clients().regenerateSecret("c1")
                admin.users().logout("u1")
                val realm = admin.raw().realm("r")
                realm.clients().get("c1").generateNewSecret()
                realm.users().get("u1").logout()
            }
            assertEquals(requests.subList(2, 4).toList(), requests.subList(0, 2).toList())
            assertEquals(listOf("0", "0", "0", "0"), lengths)
        }

    // 공개 클라이언트의 시크릿 — 서버는 `value` 없이 답한다.
    @Test
    fun `the secret of a public client has no value`(): Unit =
        runBlocking {
            answer = """{"type":"secret"}"""
            val secret = admin().use { it.clients().getSecret("c1") }
            assertEquals("secret", secret.type)
            assertNull(secret.value)
        }

    // 오류 상태는 열다섯 모두 그 상태의 SDK 예외이고(Location 없는 302 도 성공이 아니다) 요청은 하나다.
    @Test
    fun `each error status is its SDK exception on every method`(): Unit =
        runBlocking {
            val leaves =
                mapOf<Int, KClass<out KeycloakAdminException>>(
                    404 to KeycloakAdminException.NotFound::class,
                    409 to KeycloakAdminException.Conflict::class,
                    403 to KeycloakAdminException.Forbidden::class,
                    302 to KeycloakAdminException.Other::class,
                )
            answer = """{"error":"refused"}"""
            val wrong = mutableListOf<String>()
            admin().use { admin ->
                for ((code, leaf) in leaves) {
                    status = code
                    for (m in methods) {
                        clear()
                        val thrown = runCatching { m.call(admin) }.exceptionOrNull()
                        if (thrown == null ||
                            thrown::class != leaf ||
                            (thrown as KeycloakAdminException).status != code ||
                            requests != listOf(m.request)
                        ) {
                            wrong += "${m.name} $code → $thrown · $requests"
                        }
                    }
                }
            }
            assertEquals(listOf(), wrong, wrong.joinToString("\n"))
        }

    // 빈 목록은 `[]` 그대로 나간다 — Keycloak 26.6 은 회수(`DELETE …/role-mappings/…`)의 본문이 `null` 이거나 없으면 그 사용자의 매핑을
    // **전부** 지우고 `[]` 에는 아무것도 지우지 않는다(실측). null 목록은 타입이 막는다.
    @Test
    fun `an empty role list reaches the wire as an empty array`(): Unit =
        runBlocking {
            admin().use { admin ->
                val users = admin.users()
                users.addRealmRoles("u1", emptyList())
                users.removeRealmRoles("u1", emptyList())
                users.addClientRoles("u1", "c1", emptyList())
                users.removeClientRoles("u1", "c1", emptyList())
            }
            assertEquals(4, requests.size, requests.toString())
            assertEquals(listOf("[]", "[]", "[]", "[]"), bodies)
        }

    // 예외가 찍히는 꼴 전부 — 스택 추적(원인 · suppressed 까지)과 사슬의 메시지.
    private fun printed(thrown: Throwable): String =
        thrown.stackTraceToString() + generateSequence(thrown) { it.cause }.take(16).joinToString("\n") { "$it ${it.message}" }

    private suspend fun refusedReset(
        code: Int,
        body: String,
    ): KeycloakAdminException {
        status = code
        answer = body
        return admin().use { admin ->
            assertFailsWith<KeycloakAdminException> { admin.users().resetPassword("u1", CRC_PASSWORD, false) }
        }
    }

    @Test
    fun `a policy refusal does not quote the password`(): Unit =
        runBlocking {
            val policy = """{"error":"invalidPasswordMinLengthMessage","error_description":"Invalid password: minimum length 8."}"""
            val e = refusedReset(400, policy)
            assertEquals(400, e.status)
            assertEquals(policy, e.keycloakError)
            assertFalse(CRC_PASSWORD in printed(e))
        }

    // 서버가 비밀번호를 되울린 500 — 예외가 찍히는 꼴에는 없다. ⚠️ `keycloakError` 는 모든 admin 오류처럼 서버의 본문을 그대로 싣는다 —
    // 보류하는 것은 보낸 bearer 뿐이다(`AdminBodyWithheldTest`).
    @Test
    fun `a server error echoing the password is not printed by the exception`(): Unit =
        runBlocking {
            for (member in listOf("echo", "errorMessage")) {
                val e = refusedReset(500, """{"error":"unknown_error","$member":"$CRC_PASSWORD"}""")
                assertEquals("Keycloak admin error (HTTP 500)", e.message)
                assertFalse(CRC_PASSWORD in printed(e), printed(e))
            }
        }

    // 잘린 200 본문 — 결합의 파서는 본문을 메시지에 인용한다. 원인 사슬은 타입 이름과 프레임만 남긴다(RedactedCause).
    @Test
    fun `a truncated secret answer does not quote the secret`(): Unit =
        runBlocking {
            val reads =
                listOf<suspend (AdminClient) -> CredentialRepresentation>(
                    { it.clients().getSecret("c1") },
                    { it.clients().regenerateSecret("c1") },
                )
            for (truncated in listOf(CRC_SECRET_ANSWER.dropLast(2), CRC_SECRET_ANSWER.dropLast(1), "\"$CRC_SECRET\"")) {
                answer = truncated
                admin().use { admin ->
                    for (read in reads) {
                        val e = assertFailsWith<KeycloakTransportException> { read(admin) }
                        assertEquals("Admin request failed", e.message)
                        assertFalse(CRC_SECRET in printed(e), printed(e))
                        assertTrue("message withheld" in printed(e), printed(e))
                    }
                }
            }
        }
}
