package io.github.xzawed.keycloak

import com.nimbusds.oauth2.sdk.http.HTTPResponse
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 토큰 엔드포인트 응답의 Content-Type 이 판정을 바꾸지 않는다 — 코드 칸은 본문이 정한다(.claude/rules/security.md 「OAuth error code」 —
 * 어느 상태에서든 코드 칸에 싣는다). Java `TokenContentTypeTest` 동형.
 *
 * - C-T1 200 이 아닌 상태: 본문이 JSON 객체면 그 `error` 를 기존 규칙([OAuthErrorCode])으로 코드 칸에 싣는다 — Content-Type 이 무엇이든,
 *   헤더가 없어도.
 * - C-T2 200 의 본문이 JSON 객체이고 `error` 가 null 도 "" 도 아니면 그것을 실은 400 처럼 실패한다 — Content-Type 이 무엇이든.
 * - C-T3 그 밖의 200 은 미디어 타입(첫 `;` 앞 · 앞뒤 SP/HTAB 뺌 · ASCII 대소문자 무시)이 정확히 `application/json` 일 때만 성공한다 —
 *   아니면 코드 없는 인증 오류이고 메시지는 [SUFFIX] 로 끝난다(받은 값은 싣지 않는다).
 *
 * 수정 전(main 9b1b097d) 실측: a2 · a3 · b2 · c1 · d1 이 네 경로 모두 코드 null 이었다 — Nimbus 의 `ErrorObject.parse` 가 JSON 이 아닌
 * Content-Type 의 본문을 읽지 않는다. 경로: P1 `clientCredentialsToken` · P2 [ClientCredentialsTokenProvider] · P3 `refresh` ·
 * P4 `exchangeCode`.
 */
class TokenContentTypeTest {
    /** 칸 하나 — [type] 이 null 이면 Content-Type 헤더를 달지 않는다. [code] 가 null 이고 [ok] 가 거짓이면 d2 · d4 꼴. */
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
                clientSecret = "zebrasecretjk".toCharArray(),
            ),
        )

    private fun provider(a: AuthClient): ClientCredentialsTokenProvider =
        ClientCredentialsTokenProvider(fetch = { a.clientCredentialsToken() })

    private val paths: Map<String, suspend (AuthClient) -> String> =
        linkedMapOf(
            "P1 clientCredentialsToken" to { a -> a.clientCredentialsToken().accessToken },
            "P2 ClientCredentialsTokenProvider" to { a -> provider(a).accessToken() },
            "P3 refresh" to { a -> a.refresh("rt-value").accessToken },
            "P4 exchangeCode" to { a -> a.exchangeCode("code-value", VERIFIER, "https://app.example/cb").accessToken },
        )

    /** 칸 하나의 판정 — 맞으면 null, 아니면 무엇이 틀렸는지. */
    private fun verdict(
        cell: Cell,
        token: String?,
        thrown: Throwable?,
    ): String? {
        if (cell.ok) return if (token == "t" && thrown == null) null else "성공(토큰 t)이어야 한다 — token=$token · $thrown"
        if (thrown !is KeycloakAuthException) return "KeycloakAuthException 이어야 한다 — $thrown · token=$token"
        if (thrown.oauthError != cell.code) return "코드 ${thrown.oauthError} ≠ ${cell.code} (${thrown.message})"
        if (cell.code == null && thrown.message?.endsWith(SUFFIX) != true) return "메시지가 「$SUFFIX」 로 끝나야 한다 — ${thrown.message}"
        return null
    }

    @Test
    fun theTokenEndpointsContentType_neverDecidesTheCode(): Unit =
        runBlocking {
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            for ((path, call) in paths) {
                for (cell in CELLS) {
                    reply = cell
                    var token: String? = null
                    var thrown: Throwable? = null
                    try {
                        token = auth().use { call(it) }
                    } catch (e: KeycloakException) {
                        thrown = e
                    }
                    val bad = verdict(cell, token, thrown)
                    table += "$path ${cell.id}" + (bad?.let { " WRONG — $it" } ?: " ok")
                    if (bad != null) wrong += "$path ${cell.id}: $bad"
                }
            }
            println("[TokenContentTypeTest]\n  " + table.joinToString("\n  "))
            assertTrue(wrong.isEmpty(), "${wrong.size} cells wrong:\n" + wrong.joinToString("\n"))
        }

    /** 미디어 타입 판정의 경계 — 첫 `;` 앞만 · 앞뒤 SP/HTAB 만 뺀다 · ASCII 대소문자만 무시한다(유니코드 접기로 맞는 글자는 다르다). */
    @Test
    fun theMediaTypeRule_isExactAndAsciiOnly() {
        val accepted =
            listOf(
                "application/json",
                "Application/JSON",
                "application/json;charset=utf-8",
                " application/json\t; charset=x",
                "application/json;",
            )
        val refused =
            listOf(
                "text/plain",
                "application/jsonx",
                "application/problem+json",
                "text/json",
                "application/json, text/plain",
                "applıcation/json",
                "application/jſon",
                "\u000Bapplication/json",
                "",
                ";",
                null,
            )
        val missed = accepted.filterNot(::isJsonMediaType).map { "받아야 한다: [$it]" }
        val wrong = missed + refused.filter(::isJsonMediaType).map { "거부해야 한다: [$it]" }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    /** 본문이 없는 응답(송신기는 빈 본문을 null 로 둔다) — 200 이 아닌 상태는 코드 없는 그 상태의 오류, 200 은 오류 응답이 아니다. */
    @Test
    fun anEmptyBody_isAnErrorOnlyByItsStatus() {
        val noContent = tokenError(HTTPResponse(204))
        assertTrue(noContent != null && noContent.code == null && noContent.httpStatusCode == 204, noContent.toString())
        assertNull(tokenError(HTTPResponse(200)))
    }

    private companion object {
        const val SUFFIX = "token response Content-Type is not application/json"
        const val ERR = "{\"error\":\"invalid_grant\",\"error_description\":\"x\"}"
        const val TOK = "{\"access_token\":\"t\",\"token_type\":\"Bearer\",\"expires_in\":60}"
        val VERIFIER = "ocelotverifier".repeat(3) + "xx"

        val CELLS =
            listOf(
                Cell("a1", 400, "application/json", ERR, ok = false, code = "invalid_grant"),
                Cell("a2", 400, "text/plain", ERR, ok = false, code = "invalid_grant"),
                Cell("a3", 400, null, ERR, ok = false, code = "invalid_grant"),
                Cell("b2", 201, "text/plain", ERR, ok = false, code = "invalid_grant"),
                Cell("c1", 503, "text/plain", ERR, ok = false, code = "invalid_grant"),
                Cell("d1", 200, "text/plain", ERR, ok = false, code = "invalid_grant"),
                Cell("d2", 200, "text/plain", TOK, ok = false, code = null),
                Cell("d3", 200, "application/json; charset=utf-8", TOK, ok = true, code = null),
                Cell("d4", 200, null, TOK, ok = false, code = null),
                Cell("d0", 200, "application/json", TOK, ok = true, code = null),
            )
    }
}
