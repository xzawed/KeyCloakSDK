package io.github.xzawed.keycloak.admin

import com.sun.net.httpserver.HttpServer
import io.github.xzawed.keycloak.KeycloakAdminException
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.adminPathSegment
import io.github.xzawed.keycloak.createdId
import io.github.xzawed.keycloak.createdIdDecoded
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.keycloak.representations.idm.ClientRepresentation
import org.keycloak.representations.idm.GroupRepresentation
import org.keycloak.representations.idm.UserRepresentation
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private val CID_E_ACUTE = 0xE9.toChar().toString()
private val CID_HANGUL = String(intArrayOf(0xD55C, 0xAE00), 0, 2)
private const val CID_UUID = "8f14e45f-ceea-467a-9575-0e6d7f3b1c2a"
private const val CID_BASE = "https://kc.example.com/admin/realms/r"

// 없는 id 일 때 Location 조각 → 돌려줄 id. 뒤의 넷은 디코딩되지 않아 조각 그대로다.
private val CID_DECODE: List<Pair<String, String>> =
    listOf(
        "%C3%A9-id" to "$CID_E_ACUTE-id",
        "sp%20ace" to "sp ace",
        "%ED%95%9C%EA%B8%80" to CID_HANGUL,
        "100%25" to "100%",
        "a%25zz" to "a%zz",
        "q%3Fx" to "q?x",
        "h%23x" to "h#x",
        "plus+x" to "plus+x",
        "semi;x" to "semi;x",
        "a.b" to "a.b",
        "a%2eb" to "a.b",
        "a%252eb" to "a%2eb",
        "%c3%a9" to CID_E_ACUTE,
        CID_UUID to CID_UUID,
        "%E9" to "%E9", // 유효한 UTF-8 이 아니다
        "%C0%AF" to "%C0%AF", // overlong
        "%ED%A0%80" to "%ED%A0%80", // 서로게이트(U+D800)의 UTF-8 꼴
        "%F4%90%80%80" to "%F4%90%80%80", // U+10FFFF 너머
    )

/**
 * create 가 돌려주는 id 는 Keycloak 이 저장한 id 다(등록부 admin-created-id-encoding-divergent, Java `CreatedIdDecodeTest` 동형). 실
 * Keycloak 26.6 은 보낸 클라이언트 id 를 그대로 저장하고 201 의 `Location` 은 그것을 퍼센트 인코딩한다 — 날것 조각(`%C3%A9-id`)을 돌려주면
 * 같은 SDK 의 get 이 `%25C3%25A9-id` 를 물어 404 다. 그래서 판정(상태 · Location · 컬렉션)은 그대로 두고 값만: clients 는 보낸 표현의
 * 비지 않은 id, 아니면(users · groups 는 늘) 마지막 조각의 엄격한 UTF-8 퍼센트 디코딩, 디코딩되지 않으면 조각 그대로. Response 는
 * 실객체다(MockK 금지 — AdminBoundaryTest 머리 주석).
 */
internal class CreatedIdDecodeTest {
    private fun at(
        collection: String,
        segment: String,
    ): Response = Response.status(201).header("Location", "$CID_BASE/$collection/$segment").build()

    private suspend fun createClient(
        answer: Response,
        rep: ClientRepresentation = ClientRepresentation(),
    ): String {
        val delegate = mockk<org.keycloak.admin.client.resource.ClientsResource>()
        every { delegate.create(any()) } returns answer
        return ClientsResource(delegate, URI("$CID_BASE/clients")).create(rep)
    }

    private suspend fun createUser(
        answer: Response,
        rep: UserRepresentation = UserRepresentation(),
    ): String {
        val delegate = mockk<org.keycloak.admin.client.resource.UsersResource>()
        every { delegate.create(any()) } returns answer
        return UsersResource(delegate, URI("$CID_BASE/users")).create(rep)
    }

    private suspend fun createGroup(
        answer: Response,
        rep: GroupRepresentation = GroupRepresentation(),
    ): String {
        val delegate = mockk<org.keycloak.admin.client.resource.GroupsResource>()
        every { delegate.add(any()) } returns answer
        return GroupsResource(delegate, URI("$CID_BASE/groups")).create(rep)
    }

    private fun client(id: String?): ClientRepresentation = ClientRepresentation().apply { clientId = "app" }.also { it.id = id }

    /** 보낸 id 가 없으면 세 컬렉션 모두 조각을 디코딩한다 — 디코딩되지 않는 조각은 그대로. */
    @Test
    fun `createdIdDecodes the Location segment when no id is sent`(): Unit =
        runTest {
            val wrong = mutableListOf<String>()
            for ((segment, expected) in CID_DECODE) {
                val got =
                    listOf(
                        "clients" to createClient(at("clients", segment)),
                        "users" to createUser(at("users", segment)),
                        "groups" to createGroup(at("groups", segment)),
                    )
                for ((coll, id) in got) if (id != expected) wrong += "$coll $segment → $id (want $expected)"
            }
            assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
        }

    /**
     * 디코더 그 자체 — `a%zz` · `a%2` 는 [URI] 가 `Location` 에서 이미 거부해 id 없음이 되므로 여기서 본다. `+` 는 공백이 되지 않고,
     * ASCII 밖의 숫자는 16진 숫자가 아니며, 짝 없는 서로게이트가 섞인 조각도 그대로다.
     */
    @Test
    fun `createdIdDecodes strictly or returns the segment unchanged`() {
        val cases =
            CID_DECODE +
                listOf(
                    "a%zz" to "a%zz",
                    "a%2" to "a%2",
                    "a%" to "a%",
                    "%" to "%",
                    "a%2${0x0661.toChar()}" to "a%2${0x0661.toChar()}", // ARABIC-INDIC DIGIT ONE
                    "%41${0xD800.toChar()}" to "%41${0xD800.toChar()}",
                    "$CID_E_ACUTE%20" to "$CID_E_ACUTE ",
                    "%2B+" to "++",
                    "" to "",
                )
        val wrong = cases.filter { (segment, expected) -> createdIdDecoded(segment) != expected }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n") { (s, e) -> "$s → ${createdIdDecoded(s)} (want $e)" })
    }

    /** clients 는 보낸 비지 않은 id 를 돌려준다 — Keycloak 이 그대로 저장한 값이다. 빈 id 는 id 가 아니다. */
    @Test
    fun `createdIdDecodes nothing when a client id is sent`(): Unit =
        runTest {
            val cells =
                listOf(
                    Triple("a%2eb", "a%2eb", "a%2eb"),
                    Triple("a%252eb", "a%252eb", "a%252eb"),
                    Triple("a%2e?", "a%2e%3F", "a%2e?"),
                    Triple("$CID_E_ACUTE-id", "%C3%A9-id", "$CID_E_ACUTE-id"),
                    Triple("", "%C3%A9-id", "$CID_E_ACUTE-id"),
                )
            val wrong = mutableListOf<String>()
            for ((sent, segment, expected) in cells) {
                val got = createClient(at("clients", segment), client(sent))
                if (got != expected) wrong += "sent $sent · Location $segment → $got (want $expected)"
            }
            assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
        }

    /** 보낸 id 가 있어도 판정은 그대로다 — 다른 컬렉션 · Location 없음 · 기준 밖 상대 값은 id 없음 오류, 201 이 아닌 답은 실패. */
    @Test
    fun `createdIdDecode keeps every failure when a client id is sent`(): Unit =
        runTest {
            val noId =
                listOf(
                    at("groups", "a-id"),
                    Response.status(201).build(),
                    Response.status(201).header("Location", "a-id").build(),
                )
            for (answer in noId) {
                val e = assertFailsWith<KeycloakAdminException.Other> { createClient(answer, client("a-id")) }
                assertEquals(500, e.status)
            }
            assertFailsWith<KeycloakAdminException> { createClient(Response.status(409).build(), client("a-id")) }
            assertFailsWith<KeycloakAdminException> { createClient(Response.status(204).build(), client("a-id")) }
        }

    /** users · groups 는 표현의 id 를 보지 않는다 — Keycloak 은 그것을 저장하지 않는다(사용자는 400, 그룹은 이동). */
    @Test
    fun `createdIdDecode ignores a user or group representation id`(): Unit =
        runTest {
            assertEquals(CID_UUID, createUser(at("users", CID_UUID), UserRepresentation().apply { id = "stale-id" }))
            assertEquals(CID_E_ACUTE, createGroup(at("groups", "%C3%A9"), GroupRepresentation().apply { id = "stale-id" }))
        }

    /** 1.0.9 부터의 세 인자 꼴(users · groups)도 디코딩한다 — 보낸 id 를 받는 꼴은 null 이면 같은 값이다. */
    @Test
    fun `createdIdDecodes through both helper forms`() {
        val sentTo = URI("$CID_BASE/clients")
        assertEquals("$CID_E_ACUTE-id", createdId(at("clients", "%C3%A9-id"), sentTo, "clients"))
        assertEquals("$CID_E_ACUTE-id", createdId(at("clients", "%C3%A9-id"), sentTo, "clients", null))
        assertEquals("x", createdId(at("clients", "%C3%A9-id"), sentTo, "clients", "x"))
    }

    /** 공개 표면 — 실제 AdminClient 가 루프백 서버의 201 을 받는다: clients 는 보낸 id, users 는 디코딩한 조각. */
    @Test
    fun `createdIdDecodes through the public facades`(): Unit =
        runBlocking {
            val token = """{"access_token":"good","token_type":"Bearer","expires_in":300}""".toByteArray()
            val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            server.createContext("/") { ex ->
                ex.requestBody.readAllBytes()
                val path = ex.requestURI.rawPath
                if (path.endsWith("/protocol/openid-connect/token")) {
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, token.size.toLong())
                    ex.responseBody.write(token)
                } else {
                    ex.responseHeaders.add("Location", "$path/%C3%A9-id")
                    ex.sendResponseHeaders(201, -1)
                }
                ex.close()
            }
            server.start()
            try {
                AdminClient(
                    KeycloakConfig(
                        serverUrl = "http://127.0.0.1:${server.address.port}",
                        realm = "r",
                        clientId = "app",
                        clientSecret = "s3cr3t".toCharArray(),
                        connectTimeout = Duration.ofSeconds(5),
                        readTimeout = Duration.ofSeconds(5),
                    ),
                ).use { admin ->
                    assertEquals("a%2e?", admin.clients().create(client("a%2e?")))
                    assertEquals("$CID_E_ACUTE-id", admin.clients().create(client(null)))
                    assertEquals("$CID_E_ACUTE-id", admin.users().create(UserRepresentation().apply { username = "alice" }))
                }
            } finally {
                server.stop(0)
            }
        }

    /** 대조 — 디코딩하지 않으면 같은 SDK 의 get 이 날것 조각을 다시 인코딩해 저장된 id 가 아닌 것을 묻는다. */
    @Test
    fun `createdIdDecode control - the raw segment is not the stored id`() {
        assertEquals("%25C3%25A9-id", adminPathSegment("%C3%A9-id"))
        assertEquals("%C3%A9-id", adminPathSegment("$CID_E_ACUTE-id"))
    }
}
