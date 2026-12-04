package io.github.xzawed.keycloak

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.io.PrintWriter
import java.io.StringWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * introspection 응답도 토큰 엔드포인트의 Content-Type 규칙을 따른다(.claude/rules/security.md 「OAuth error code」 · 묶음 q 계약 C-I) —
 * [TokenContentTypeTest] 의 introspection 판. Java `IntrospectionContentTypeTest` 동형.
 *
 * - I1 200 이 아닌 상태: 본문이 JSON 객체면 그 `error` 를 기존 규칙([OAuthErrorCode] — 보낸 비밀은 클라이언트 시크릿과 introspect 한
 *   토큰)으로 코드 칸에 싣는다 — Content-Type 이 무엇이든, 헤더가 없어도.
 * - I2 200 의 본문이 JSON 객체이고 `error` 가 null 도 "" 도 아니면 그것을 실은 400 처럼 실패한다 — Content-Type 이 무엇이든.
 * - I3 그 밖의 200 은 미디어 타입이 정확히 `application/json` 일 때만 introspection 결과다 — 아니면 코드 없는 인증 오류이고 메시지는
 *   [SUFFIX] 로 끝난다(받은 값은 싣지 않는다).
 *
 * 수정 전(main 7d942fe2) 실측: a2 · a3 · a4 · b2 · c1 · d1 이 코드 null 이었고(Nimbus 의 `ErrorObject.parse` 가 JSON 이 아닌
 * Content-Type 의 본문을 읽지 않는다), 200 의 거부는 「Malformed introspection response」 였다.
 */
class IntrospectionContentTypeTest {
    /** 칸 하나 — [type] 이 null 이면 Content-Type 헤더를 달지 않는다. [ok] 면 active=true, 아니면 [code](null 이면 거부). */
    private data class Cell(
        val id: String,
        val status: Int,
        val type: String?,
        val body: String,
        val ok: Boolean,
        val code: String?,
    )

    private lateinit var server: HttpServer
    private val handlers = Executors.newCachedThreadPool()

    @Volatile private var reply: Cell = CELLS.first()

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = handlers
        server.createContext("/") { handle(it) }
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        handlers.shutdownNow()
    }

    private fun handle(ex: HttpExchange) {
        ex.requestBody.readAllBytes()
        val r = reply
        val bytes = r.body.toByteArray()
        r.type?.let { ex.responseHeaders.add("Content-Type", it) }
        ex.sendResponseHeaders(r.status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun auth(): AuthClient =
        AuthClient(
            KeycloakConfig(
                serverUrl = "http://127.0.0.1:${server.address.port}",
                realm = "r",
                clientId = "app",
                clientSecret = SECRET.toCharArray(),
            ),
        )

    /** 오류의 모든 표현 — 메시지 · toString · 코드 · 원인 사슬까지 찍은 스택 트레이스. */
    private fun rendered(e: Throwable): String {
        val trace = StringWriter()
        e.printStackTrace(PrintWriter(trace))
        return "${e.message}\n$e\n${(e as? KeycloakAuthException)?.oauthError}\n$trace"
    }

    /** 칸 하나의 판정 — 맞으면 null, 아니면 무엇이 틀렸는지. */
    private fun verdict(
        cell: Cell,
        result: IntrospectionResult?,
        thrown: Throwable?,
    ): String? {
        if (cell.ok) return if (result?.active == true && thrown == null) null else "성공(active=true)이어야 한다 — $result · $thrown"
        if (thrown !is KeycloakAuthException) return "KeycloakAuthException 이어야 한다 — $thrown · result=$result"
        if (thrown.oauthError != cell.code) return "코드 ${thrown.oauthError} ≠ ${cell.code} (${thrown.message})"
        if (SECRET in cell.body) return if (SECRET in rendered(thrown)) "시크릿이 오류의 표현에 찍혔다 — ${thrown.message}" else null
        if (cell.code == null && thrown.message?.endsWith(SUFFIX) != true) return "메시지가 「$SUFFIX」 로 끝나야 한다 — ${thrown.message}"
        return null
    }

    @Test
    fun theIntrospectionContentType_neverDecidesTheCode(): Unit =
        runBlocking {
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            for (cell in CELLS) {
                reply = cell
                var result: IntrospectionResult? = null
                var thrown: Throwable? = null
                try {
                    result = auth().use { it.introspect("tok") }
                } catch (e: KeycloakException) {
                    thrown = e
                }
                val bad = verdict(cell, result, thrown)
                table += cell.id + (bad?.let { " WRONG — $it" } ?: " ok")
                if (bad != null) wrong += "${cell.id}: $bad"
            }
            println("[IntrospectionContentTypeTest]\n  " + table.joinToString("\n  "))
            assertTrue(wrong.isEmpty(), "${wrong.size} cells wrong:\n" + wrong.joinToString("\n"))
        }

    private companion object {
        const val SUFFIX = "introspection response Content-Type is not application/json"
        const val SECRET = "zebrasecretjk"
        const val ERR = "{\"error\":\"invalid_client\",\"error_description\":\"x\"}"
        const val ACTIVE = "{\"active\":true,\"sub\":\"u1\"}"
        const val ECHO = "{\"error\":\"$SECRET\"}"

        val CELLS =
            listOf(
                Cell("a1", 400, "application/json", ERR, ok = false, code = "invalid_client"),
                Cell("a2", 400, "text/plain", ERR, ok = false, code = "invalid_client"),
                Cell("a3", 400, null, ERR, ok = false, code = "invalid_client"),
                Cell("a4", 401, "text/plain", ERR, ok = false, code = "invalid_client"),
                Cell("b2", 201, "text/plain", ERR, ok = false, code = "invalid_client"),
                Cell("c1", 503, "text/plain", ERR, ok = false, code = "invalid_client"),
                Cell("d1", 200, "text/plain", ERR, ok = false, code = "invalid_client"),
                Cell("d0", 200, "application/json", ACTIVE, ok = true, code = null),
                Cell("d3", 200, "application/json; charset=utf-8", ACTIVE, ok = true, code = null),
                Cell("d8", 200, "APPLICATION/JSON", ACTIVE, ok = true, code = null),
                Cell("d2", 200, "text/plain", ACTIVE, ok = false, code = null),
                Cell("d7", 200, "text/html", ACTIVE, ok = false, code = null),
                Cell("d4", 200, null, ACTIVE, ok = false, code = null),
                Cell("d9", 200, "application/jsonx", ACTIVE, ok = false, code = null),
                Cell("d10", 200, "text/plain;charset=application/json", ACTIVE, ok = false, code = null),
                Cell("d5", 200, "text/plain", "error=invalid_client", ok = false, code = null),
                Cell("d6", 200, "application/x-www-form-urlencoded", "active=true&sub=u1", ok = false, code = null),
                Cell("e4", 400, "text/plain", ECHO, ok = false, code = null),
                Cell("e2", 200, "text/plain", ECHO, ok = false, code = null),
            )
    }
}
