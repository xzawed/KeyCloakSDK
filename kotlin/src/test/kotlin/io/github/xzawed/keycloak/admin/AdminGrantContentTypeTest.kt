package io.github.xzawed.keycloak.admin

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.xzawed.keycloak.KeycloakAuthException
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.KeycloakException
import kotlinx.coroutines.runBlocking
import java.io.PrintWriter
import java.io.StringWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * admin 의 자기 그랜트도 토큰 엔드포인트의 Content-Type 규칙을 따른다(.claude/rules/security.md 「OAuth error code」 · 묶음 q 계약 C-G) —
 * auth 레인 `TokenContentTypeTest` 의 admin 판. Java `AdminGrantContentTypeTest` 동형.
 *
 * - 200 이 아닌 상태 · `error` 를 실은 200: 그 본문의 `error` 를 기존 규칙(`OAuthErrorCode`)으로 코드 칸에 싣는다 — Content-Type 이
 *   무엇이든.
 * - 그 밖의 200 은 미디어 타입이 정확히 `application/json` 일 때만 토큰이다 — 아니면 코드 없는 인증 오류이고 메시지는 [SUFFIX] 로
 *   끝난다(받은 값은 싣지 않는다).
 * - 거부한 그랜트는 admin 요청을 하나도 보내지 않는다.
 *
 * 수정 전(main 7d942fe2) 실측: g1 · g2 · g4 · g8 이 「Admin token request failed: HTTP 200 (unusable token response)」 였다.
 */
class AdminGrantContentTypeTest {
    /** 칸 하나 — [type] 이 null 이면 Content-Type 헤더를 달지 않는다. [ok] 면 admin 요청이 나가 성공, 아니면 [code]. */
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
    private val adminHits = AtomicInteger()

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
        val path = ex.requestURI.path
        when {
            path == TOKEN_PATH -> reply.let { send(ex, it.status, it.type, it.body) }
            path.startsWith("/admin/realms/r/users") -> {
                adminHits.incrementAndGet()
                send(ex, 200, "application/json", "[]")
            }
            else -> send(ex, 404, "application/json", """{"error":"not found"}""")
        }
    }

    private fun send(
        ex: HttpExchange,
        status: Int,
        type: String?,
        body: String,
    ) {
        val bytes = body.toByteArray()
        type?.let { ex.responseHeaders.add("Content-Type", it) }
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun admin(): AdminClient =
        AdminClient(
            KeycloakConfig(
                serverUrl = "http://127.0.0.1:${server.address.port}",
                realm = "r",
                clientId = "app",
                clientSecret = SECRET.toCharArray(),
                connectTimeout = Duration.ofSeconds(5),
                readTimeout = Duration.ofSeconds(5),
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
        users: Int?,
        thrown: Throwable?,
        hits: Int,
    ): String? {
        if (cell.ok) {
            return if (users != null &&
                thrown == null &&
                hits == 1
            ) {
                null
            } else {
                "admin 요청 하나로 성공해야 한다 — users=$users · admin $hits · $thrown"
            }
        }
        if (hits != 0) return "거부한 그랜트가 admin 요청을 보냈다 — admin $hits"
        if (thrown !is KeycloakAuthException) return "KeycloakAuthException 이어야 한다 — $thrown · users=$users"
        if (thrown.oauthError != cell.code) return "코드 ${thrown.oauthError} ≠ ${cell.code} (${thrown.message})"
        if (SECRET in cell.body) return if (SECRET in rendered(thrown)) "시크릿이 오류의 표현에 찍혔다 — ${thrown.message}" else null
        if (cell.code == null && thrown.message?.endsWith(SUFFIX) != true) return "메시지가 「$SUFFIX」 로 끝나야 한다 — ${thrown.message}"
        return null
    }

    @Test
    fun theAdminGrantContentType_neverDecidesTheCode_andARefusedGrantSendsNoAdminRequest(): Unit =
        runBlocking {
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            for (cell in CELLS) {
                reply = cell
                adminHits.set(0)
                var users: Int? = null
                var thrown: Throwable? = null
                try {
                    users = admin().use { it.users().search("", 0, 1).size }
                } catch (e: KeycloakException) {
                    thrown = e
                }
                val bad = verdict(cell, users, thrown, adminHits.get())
                table += cell.id + (bad?.let { " WRONG — $it" } ?: " ok")
                if (bad != null) wrong += "${cell.id}: $bad"
            }
            println("[AdminGrantContentTypeTest]\n  " + table.joinToString("\n  "))
            assertTrue(wrong.isEmpty(), "${wrong.size} cells wrong:\n" + wrong.joinToString("\n"))
        }

    private companion object {
        const val SUFFIX = "token response Content-Type is not application/json"
        const val SECRET = "zebrasecretjk"
        const val TOKEN_PATH = "/realms/r/protocol/openid-connect/token"
        const val TOK =
            "{\"access_token\":\"eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln\"," +
                "\"token_type\":\"Bearer\",\"expires_in\":300}"
        const val ERR = "{\"error\":\"invalid_client\"}"
        const val ECHO = "{\"error\":\"$SECRET\"}"

        val CELLS =
            listOf(
                Cell("g0", 200, "application/json", TOK, ok = true, code = null),
                Cell("g3", 200, "application/json; charset=utf-8", TOK, ok = true, code = null),
                Cell("g1", 200, "text/plain", TOK, ok = false, code = null),
                Cell("g2", 200, null, TOK, ok = false, code = null),
                Cell("g4", 200, "text/html", TOK, ok = false, code = null),
                Cell("g5", 200, "text/plain", ERR, ok = false, code = "invalid_client"),
                Cell("g6", 400, "text/plain", ERR, ok = false, code = "invalid_client"),
                Cell("g7", 200, "text/plain", ECHO, ok = false, code = null),
                Cell("g8", 200, "text/plain;charset=application/json", TOK, ok = false, code = null),
            )
    }
}
