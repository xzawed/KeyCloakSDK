package io.github.xzawed.keycloak

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 묶음 s 계약 E1(등록부 exchange-id-token-preparsed) — 200 의 쓸 수 있는 토큰 응답이 실은 id_token 이 JSON 문자열이고 그 값의 UTF-8
 * 바이트가 받는 토큰의 길이 상한([JWT_MAX_BYTES], 검증기와 같은 `>`)을 넘으면, 무엇이 그 id_token 을 base64 로 풀거나 해석하기 전에
 * 거부한다: 코드 없는 [KeycloakAuthException](검증 오류가 아니다), 메시지는 [E1] 로 끝나고 아무것도 쓰지 않는다 — 모든 그랜트 · 토큰
 * 공급자에서, 기대 nonce 가 있든 없든(X3 — 그때도 JWKS 요청은 0). Java `IdTokenCapTest` 동형.
 *
 * 순서: 기존 판정(쓸 수 없는 본문 · 쓸 수 있는 error 는 400 처럼 · Content-Type) → E1 → 토큰을 해석하는 것(access_token 이 없는 본문도
 * E1 이다). 없거나 null 이거나 문자열이 아닌 id_token 은 이 규칙이 아니다(대조군).
 */
class IdTokenCapTest {
    /** OK 는 토큰 AT-ok, NOT_E1 은 무엇이든 E1 의 거부만 아니면, CODE 는 그 코드의 인증 오류, 나머지는 코드 없는 인증 오류와 그 끝. */
    private enum class Want { E1, OK, NOT_E1, CODE, CONTENT_TYPE, REPEATED }

    private class Cell(
        val id: String,
        val type: String?,
        val body: ByteArray,
        val want: Want,
        val code: String? = null,
    )

    private lateinit var server: HttpServer
    private val handlers = Executors.newCachedThreadPool()

    @Volatile private var reply: Cell = CELLS.first()

    /** 토큰 엔드포인트 밖의 요청(JWKS 등) — E1 은 그 전에 거부한다. */
    private val otherHits = AtomicInteger()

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
        var body = r.body
        if (!ex.requestURI.path.endsWith("/protocol/openid-connect/token")) {
            otherHits.incrementAndGet()
            body = "{}".toByteArray()
        }
        r.type?.let { ex.responseHeaders.add("Content-Type", it) }
        ex.sendResponseHeaders(200, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    private fun auth(): AuthClient =
        AuthClient(
            KeycloakConfig(
                serverUrl = "http://127.0.0.1:${server.address.port}",
                realm = "r",
                clientId = "app",
                clientSecret = "zebrasecretjk".toCharArray(),
                connectTimeout = Duration.ofSeconds(5),
                readTimeout = Duration.ofSeconds(5),
            ),
        )

    private val paths: Map<String, suspend (AuthClient) -> Any?> =
        linkedMapOf(
            "P1 clientCredentialsToken" to { a -> a.clientCredentialsToken().accessToken },
            "P2 ClientCredentialsTokenProvider" to { a ->
                ClientCredentialsTokenProvider(fetch = { a.clientCredentialsToken() }).accessToken()
            },
            "P3 refresh" to { a -> a.refresh("rt-value").accessToken },
            "P4 exchangeCode" to { a -> a.exchangeCode("code-value", VERIFIER, "https://app.example/cb").accessToken },
            WITH_NONCE to { a -> a.exchangeCode("code-value", VERIFIER, "https://app.example/cb", expectedNonce = "n-123").accessToken },
        )

    /** 경로 × 칸 하나의 판정 — 맞으면 null, 아니면 무엇이 틀렸는지. */
    private fun verdict(
        path: String,
        cell: Cell,
        outcome: Any?,
        others: Int,
    ): String? {
        // nonce 가 있는 교환은 가짜 id_token 의 검증에서 실패한다 — 성공 칸은 그 경로에서 「E1 이 아니다」만 본다
        val want = if (cell.want == Want.OK && path == WITH_NONCE) Want.NOT_E1 else cell.want
        val thrown = outcome as? Throwable
        val message = thrown?.message
        when (want) {
            Want.OK -> return if (outcome == "AT-ok") null else "성공(AT-ok)이어야 한다 — $outcome"
            Want.NOT_E1 -> return if (message?.endsWith(E1) == true) "E1 의 거부가 아니어야 한다 — $message" else null
            else -> Unit
        }
        if (thrown == null || thrown::class != KeycloakAuthException::class) return "KeycloakAuthException 이어야 한다 — $outcome"
        thrown as KeycloakAuthException
        if (thrown.oauthError != cell.code) return "코드 ${thrown.oauthError} ≠ ${cell.code} ($message)"
        val suffix =
            when (want) {
                Want.E1 -> E1
                Want.CONTENT_TYPE -> "token response Content-Type is not application/json"
                else -> "token response names a member more than once"
            }
        if (want != Want.CODE && message?.endsWith(suffix) != true) return "메시지가 「$suffix」 로 끝나야 한다 — $message"
        if (want == Want.E1) {
            if (thrown.cause != null) return "E1 은 원인을 달지 않는다 — ${thrown.cause}"
            if (message!!.length > 200) return "메시지가 본문을 인용했다(${message.length} 글자)"
            if (others != 0) return "E1 전에 토큰 엔드포인트 밖의 요청이 나갔다(JWKS 등) — $others"
        }
        return null
    }

    @Test
    fun anOverCapIdTokenIsRefusedBeforeAnythingDecodesIt_idTokenCap() {
        val table = mutableListOf<String>()
        val wrong = mutableListOf<String>()
        for ((path, call) in paths) {
            for (cell in CELLS) {
                reply = cell
                otherHits.set(0)
                val outcome =
                    try {
                        runBlocking { auth().use { call(it) } }
                    } catch (e: Exception) {
                        e
                    }
                val bad = verdict(path, cell, outcome, otherHits.get())
                table += "$path ${cell.id}" + (bad?.let { " WRONG — $it" } ?: " ok")
                if (bad != null) wrong += "$path ${cell.id}: $bad"
            }
        }
        println("[IdTokenCapTest]\n  " + table.joinToString("\n  "))
        assertTrue(wrong.isEmpty(), "${wrong.size} cells wrong:\n" + wrong.joinToString("\n"))
    }

    /** 상한은 검증기의 그 값이다 — 같은 상수를 쓴다(계약이 고정한 문장의 수와 같다). */
    @Test
    fun theIdTokenCapIsTheValidatorsCap() = assertEquals(CAP, JWT_MAX_BYTES)

    private companion object {
        /** E1 의 메시지 끝 — 계약이 고정한 문장이다. */
        const val E1 = "token response id_token exceeds 256000 bytes"
        const val CAP = 256_000
        const val TOKF = "\"access_token\":\"AT-ok\",\"token_type\":\"Bearer\",\"expires_in\":300"
        const val JSON = "application/json"
        const val WITH_NONCE = "P4n exchangeCode with a nonce (X3)"
        val VERIFIER = "ocelotverifier".repeat(3) + "xx"

        /** JWT 모양(헤더 · 페이로드는 해석되는 base64url JSON, 서명은 base64url)의 정확히 [length] 글자. */
        fun jwtOfLength(length: Int): String {
            val b64 = Base64.getUrlEncoder().withoutPadding()
            val header = b64.encodeToString("{\"alg\":\"RS256\",\"kid\":\"k1\"}".toByteArray())
            val payload = b64.encodeToString(("{\"sub\":\"u\",\"pad\":\"" + "x".repeat(length * 3 / 4 - 200) + "\"}").toByteArray())
            val jwt = header + "." + payload + "." + "A".repeat(length - header.length - payload.length - 2)
            check(jwt.length == length) { "fixture ${jwt.length}" }
            return jwt
        }

        fun body(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

        fun idToken(
            id: String,
            want: Want,
            idTokenJson: String,
        ): Cell = Cell(id, JSON, body("{$TOKF,\"id_token\":$idTokenJson}"), want)

        val OVER = jwtOfLength(CAP + 1)
        val E_ACUTE = 0xE9.toChar().toString() // UTF-8 두 바이트

        val CELLS =
            listOf(
                idToken("X1 id_token_cap JWT-shaped 256,001 bytes", Want.E1, "\"$OVER\""),
                idToken("X1u id_token_cap 128,001 x U+00E9 = 256,002 UTF-8 bytes", Want.E1, "\"${E_ACUTE.repeat(128_001)}\""),
                idToken("X2 id_token_cap first segment not base64url", Want.E1, "\"!${"a".repeat(CAP - 4)}.b.c\""),
                Cell("X1 id_token_cap without an access_token", JSON, body("{\"id_token\":\"$OVER\"}"), Want.E1),
                idToken("X4 id_token_cap exactly 256,000 bytes", Want.OK, "\"${jwtOfLength(CAP)}\""),
                idToken("X4u id_token_cap 128,000 x U+00E9 = 256,000 UTF-8 bytes", Want.NOT_E1, "\"${E_ACUTE.repeat(128_000)}\""),
                Cell(
                    "X5 id_token_cap usable error beside an over-cap id_token",
                    JSON,
                    body("{\"error\":\"invalid_grant\",\"id_token\":\"$OVER\"}"),
                    Want.CODE,
                    "invalid_grant",
                ),
                Cell(
                    "id_token_cap after the Content-Type (text/plain)",
                    "text/plain",
                    body("{$TOKF,\"id_token\":\"$OVER\"}"),
                    Want.CONTENT_TYPE,
                ),
                Cell("id_token_cap after a repeated name", JSON, body("{$TOKF,\"id_token\":\"$OVER\",\"x\":1,\"x\":2}"), Want.REPEATED),
                Cell("id_token_cap absent (control)", JSON, body("{$TOKF}"), Want.OK),
                idToken("id_token_cap null (control)", Want.NOT_E1, "null"),
                idToken("id_token_cap an array holding an over-cap string (control)", Want.NOT_E1, "[\"$OVER\"]"),
            )
    }
}
