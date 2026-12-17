package io.github.xzawed.keycloak

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

// 토큰·introspection 응답의 오류 계급(등록부 token-response-class-divergent · Java `TokenResponseClassTest` 동형) — **끝까지 온**
// 응답을 쓸 수 없으면 SDK 의 KeycloakAuthException, 끝까지 오지 **않은** 응답(네트워크 실패 · 타임아웃 · 1,048,576 바이트 상한 초과 ·
// 깨진 틀)은 KeycloakTransportException 이다. 공개 API 만 부른다.
//
// 칸: S1 = auth.clientCredentialsToken() · S2 = ClientCredentialsTokenProvider(S1 을 지난다) · IN = auth.introspect() · S5 = admin
// 파사드의 자기 토큰 그랜트(keycloak-admin-client 의 TokenManager — RESTEasy 의 BearerAuthFilter 안). 수정 전 실측(main 219a4667): S1·S2·IN
// 은 JSON 문자열 안의 잘못된 UTF-8(0xFF 0xFE)을 U+FFFD 로 바꿔 **받아들였고**, 설명 없는 오류 응답(JSON 이 아닌 503·400)은
// 「… failed: null」 이었고, S5 는 끝까지 온 실패 응답 전부를 전송 오류로 냈다(토큰 엔드포인트의 404 도).
//
// 대조(바뀌지 않는다): 좋은 그랜트 · application/json 의 모르는 charset(RFC 8259 §11 — 효과 없음) · 유효한 비 ASCII · 오류 본문의
// 잘못된 UTF-8(판정은 상태가 한다) · logout · 상한 초과 · 연결 거부 · 타임아웃 · 좋은 그랜트 뒤 admin REST 404 · 갱신 400 뒤 다시
// 부여(TokenManager 의 복구 경로).
//
// ⚠️ S5 의 오류 본문은 그 요청의 클라이언트 시크릿을 되울린다 — 메시지는 상태만 싣고, 원인 사슬은 가린 사본이다(어느 표현에도 시크릿이
// 찍히면 안 된다).
private const val TRX_REALM = "r"
private const val TRX_OIDC = "/realms/$TRX_REALM/protocol/openid-connect"
private const val TRX_ADMIN_USER = "/admin/realms/$TRX_REALM/users/x"
private const val TRX_SECRET = "ZclsSECRET-0123456789abcdef"
private const val TRX_RT_CANARY = "ZclsRT-0123456789abcdef"
private const val TRX_VERIFIER = "ZclsVERIFIER-0123456789abcdefghijklmnopqrstuvwxyz"

// 상한 — SDK 상수를 빌리지 않는다(빌리면 그 값이 바뀌어도 시험이 따라 움직인다).
private const val TRX_CAP = 1_048_576
private const val TRX_UNKNOWN_CHARSET = "application/json; charset=x-unknown-kc"

// JSON 문자열 안의 잘못된 UTF-8 — 0xFF 0xFE 는 UTF-8 의 어느 자리에도 올 수 없다.
private val TRX_INVALID = byteArrayOf(0xFF.toByte(), 0xFE.toByte())

// 응답 하나 — type 이 null 이면 Content-Type 을 달지 않고 body 가 null 이면 본문이 없다.
private class TrxReply(
    val status: Int,
    val type: String?,
    val body: ByteArray?,
    val delayMs: Long = 0,
) {
    override fun toString(): String = "$status $type (${body?.size ?: "no"} bytes)"
}

private fun trxConcat(vararg parts: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    parts.forEach { out.write(it) }
    return out.toByteArray()
}

private fun trxJson(
    status: Int,
    body: String,
): TrxReply = TrxReply(status, "application/json", body.toByteArray())

private fun trxToken(accessToken: String): String =
    """{"access_token":"$accessToken","token_type":"Bearer","expires_in":300,"refresh_token":"$TRX_RT_CANARY"}"""

// JSON 의 여섯 글자 이스케이프 — 문자열 리터럴의 이스케이프 처리를 피해 이어 붙인다.
private fun trxEsc(unit: Int): String = "\\" + "u" + "%04x".format(unit)

// 쓸 수 있는 멤버 뒤에 붙이는 자리 — 짝 없는 서로게이트 이스케이프가 그 안 어딘가에 있다(Java TokenResponseClassTest.UNPAIRED 동형).
private val TRX_UNPAIRED: Map<String, String> =
    mapOf(
        "확장 멤버 값" to "\"x_ext\":\"${trxEsc(0xD800)}\"",
        "멤버 이름" to "\"${trxEsc(0xD800)}\":1",
        "여럿 중 하나인 배열 원소" to "\"x_ext\":[\"ok\",\"${trxEsc(0xD800)}\"]",
        "중첩 객체의 이름" to "\"x_ext\":{\"a\":1,\"${trxEsc(0xDC00)}\":2}",
        "읽는 멤버의 낮은 서로게이트" to "\"scope\":\"ab${trxEsc(0xDC00)}cd\"",
        "대문자 16진" to "\"x_ext\":\"" + "\\" + "uD800\"",
        "높은 서로게이트 뒤 다른 이스케이프" to "\"x_ext\":\"${trxEsc(0xD800)}${trxEsc(0x41)}\"",
    )

// access_token 안에 잘못된 UTF-8 이 든 200 토큰 응답.
private fun trxTokenWithInvalidUtf8(): TrxReply = trxTokenWith("ok", TRX_INVALID)

// access_token 이 head 다음 bad 바이트를 품은 200 토큰 응답.
private fun trxTokenWith(
    head: String,
    bad: ByteArray,
): TrxReply =
    TrxReply(
        200,
        "application/json",
        trxConcat(
            """{"access_token":"$head""".toByteArray(),
            bad,
            """vc","token_type":"Bearer","expires_in":300,"refresh_token":"$TRX_RT_CANARY"}""".toByteArray(),
        ),
    )

// 잘못된 UTF-8 의 두 꼴 더 — 겹침 꼴(C1 81 = 'A' 를 두 바이트로 — Jackson 의 바이트 파서는 받아들여 admin 이 `Bearer goodA` 를
// 보냈다, 독립 레그 실측)과 디코더의 4 KiB 버퍼를 넘긴 뒤의 잘못된 바이트(첫 4096 글자만 재는 검사가 놓친다). Java 동형.
private val TRX_MORE_INVALID_UTF8: List<Pair<String, TrxReply>> =
    listOf(
        "겹침 꼴" to trxTokenWith("good", byteArrayOf(0xC1.toByte(), 0x81.toByte())),
        "4096 글자 뒤" to trxTokenWith("a".repeat(5_000), TRX_INVALID),
    )

// 정확히 size 바이트 — json 뒤를 JSON 공백으로 채운다.
private fun trxPadTo(
    json: String,
    size: Int,
): ByteArray {
    val out = ByteArray(size) { ' '.code.toByte() }
    json.toByteArray().copyInto(out)
    return out
}

// 오류 본문 — error_description 이 그 요청의 클라이언트 시크릿을 되울린다.
private fun trxEchoing(
    status: Int,
    error: String,
): TrxReply = trxJson(status, """{"error":"$error","error_description":"rejected $TRX_SECRET"}""")

private class TrxOutcome(
    val value: Any?,
    val thrown: Throwable?,
) {
    override fun toString(): String = if (thrown == null) "성공($value)" else "${thrown.javaClass.simpleName}(${thrown.message})"
}

private suspend fun trxOutcome(block: suspend () -> Any?): TrxOutcome =
    try {
        TrxOutcome(block(), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        TrxOutcome(null, e)
    }

// o 가 정확히 그 타입·메시지의 실패이고, 어느 표현도 시크릿·응답의 refresh_token 을 찍지 않는다.
private fun trxExpect(
    label: String,
    o: TrxOutcome,
    type: Class<out Throwable>,
    message: String,
    wrong: MutableList<String>,
) {
    val thrown = o.thrown
    if (thrown == null || !type.isInstance(thrown) || thrown.message != message) {
        wrong += "$label: ${type.simpleName}($message) 가 아니다 — $o"
        return
    }
    for (printed in listOf(thrown.toString(), thrown.stackTraceToString())) {
        if (TRX_SECRET.take(10) in printed) wrong += "$label: 클라이언트 시크릿이 찍혔다"
        if (TRX_RT_CANARY.take(10) in printed) wrong += "$label: 응답의 refresh_token 이 찍혔다"
    }
}

private fun trxAdminAuth(status: Int): String =
    "Admin token request failed: HTTP $status" + if (status / 100 == 2) " (unusable token response)" else ""

// 오류가 아닌 200 의 미디어 타입이 application/json 이 아니다(헤더 없음 포함) — 코드 없이(묶음 q 계약 C-G · AdminGrantContentTypeTest).
private const val TRX_ADMIN_NOT_JSON = "Admin token request failed: token response Content-Type is not application/json"

// 성공 상태의 본문(등록부 auth-2xx-error-code-divergent) — B1 은 error 와 설명뿐, B2 는 error 와 쓸 수 있어 보이는 JWT 모양의 토큰이다.
// IN_ 은 introspection 의 둘 — error 뿐 · error 와 active:true.
private const val TRX_SUCCESS_STATUS_AT = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJlLXZhbHVl"
private const val TRX_B1 = """{"error":"invalid_grant","error_description":"d"}"""
private const val TRX_B2 =
    """{"error":"invalid_grant","access_token":"$TRX_SUCCESS_STATUS_AT","token_type":"Bearer","expires_in":300}"""
private const val TRX_IN_B1 = """{"error":"invalid_token"}"""
private const val TRX_IN_B2 = """{"error":"invalid_token","active":true}"""

// 실패가 OAuth 코드 code(null 이면 싣지 않는다)를 싣고, 어느 표현도 B2 의 access_token 을 찍지 않는다.
private fun trxExpectCode(
    label: String,
    o: TrxOutcome,
    code: String?,
    wrong: MutableList<String>,
) {
    val thrown = o.thrown as? KeycloakAuthException ?: return // trxExpect 가 이미 적었다
    if (thrown.oauthError != code) wrong += "$label: OAuth 코드 ${thrown.oauthError} ≠ $code"
    if (TRX_SUCCESS_STATUS_AT in thrown.stackTraceToString()) wrong += "$label: 응답의 access_token 이 찍혔다"
}

private fun trxClosedPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

// 200 이 아닌 2xx — 토큰 응답(RFC 6749 §5.1)과 introspection 응답(SDK 의 규칙 — RFC 7662 §2.2 는 상태를 정하지 않고 그 예와
// Keycloak 이 200 이다)의 성공은 200 뿐이다.
private val TRX_NON_200_SUCCESS = listOf(201, 202, 203, 204, 206, 299)

internal class TokenResponseClassTest {
    private lateinit var server: HttpServer
    private lateinit var handlers: ExecutorService
    private val tokenReplies = ArrayDeque<TrxReply>()

    @Volatile
    private var introspectReply = trxJson(200, """{"active":true,"username":"svc","client_id":"app"}""")

    @Volatile
    private var logoutReply = TrxReply(204, null, null)

    @Volatile
    private var adminReply = trxJson(200, """{"id":"x","username":"alice"}""")
    private val grants = mutableListOf<String>()
    private var adminHits = 0

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        handlers = Executors.newCachedThreadPool()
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
        val path = ex.requestURI.path
        val form = ex.requestBody.readAllBytes().decodeToString()
        val reply =
            synchronized(this) {
                when (path) {
                    "$TRX_OIDC/token" -> {
                        grants +=
                            when {
                                "grant_type=refresh_token" in form -> "refresh_token"
                                "grant_type=client_credentials" in form -> "client_credentials"
                                else -> "other"
                            }
                        if (tokenReplies.size > 1) tokenReplies.poll() else tokenReplies.peek()
                    }
                    "$TRX_OIDC/token/introspect" -> introspectReply
                    "$TRX_OIDC/logout" -> logoutReply
                    TRX_ADMIN_USER -> {
                        adminHits++
                        adminReply
                    }
                    else -> trxJson(404, """{"error":"not found"}""")
                }
            }
        try {
            if (reply.delayMs > 0) Thread.sleep(reply.delayMs)
            reply.type?.let { ex.responseHeaders.add("Content-Type", it) }
            val body = reply.body
            if (body == null || body.isEmpty()) {
                ex.sendResponseHeaders(reply.status, -1)
            } else {
                ex.sendResponseHeaders(reply.status, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (clientLeft: IOException) {
            // 클라이언트가 끊었다 — 상한에서, 또는 타임아웃 뒤
        } finally {
            ex.close()
        }
    }

    private fun tokens(vararg replies: TrxReply) =
        synchronized(this) {
            tokenReplies.clear()
            tokenReplies.addAll(replies)
            grants.clear()
            adminHits = 0
        }

    private fun adminHits(): Int = synchronized(this) { adminHits }

    private fun grants(): List<String> = synchronized(this) { grants.toList() }

    private fun config(
        port: Int = server.address.port,
        readTimeout: Duration = Duration.ofSeconds(5),
    ): KeycloakConfig =
        KeycloakConfig(
            "http://127.0.0.1:$port",
            TRX_REALM,
            "app",
            TRX_SECRET.toCharArray(),
            connectTimeout = Duration.ofSeconds(5),
            readTimeout = readTimeout,
        )

    private suspend fun call(
        config: KeycloakConfig = config(),
        block: suspend (KeycloakClient) -> Any?,
    ): TrxOutcome = KeycloakClient.create(config).use { kc -> trxOutcome { block(kc) } }

    private val cc: suspend (KeycloakClient) -> Any? = { it.auth.clientCredentialsToken().accessToken }
    private val prov: suspend (KeycloakClient) -> Any? = { kc ->
        ClientCredentialsTokenProvider(fetch = { kc.auth.clientCredentialsToken() }).accessToken()
    }
    private val rf: suspend (KeycloakClient) -> Any? = { it.auth.refresh("rt-1").accessToken }
    private val codeExchange: suspend (KeycloakClient) -> Any? = {
        it.auth.exchangeCode("code-1", TRX_VERIFIER, "https://app.example/cb").accessToken
    }

    // 보낸 토큰의 뼈대가 기대 코드와 겹치지 않게 — "tok-1" 의 뼈대 "tok" 는 invalid_token 안에 있어 그 코드를 거둔다.
    private val introspect: suspend (KeycloakClient) -> Any? = { it.auth.introspect("opaque-1").username }
    private val admin: suspend (KeycloakClient) -> Any? = { kc ->
        kc.admin
            .users()
            .get("x")
            .username
    }

    private fun assertNone(wrong: List<String>) = assertTrue(wrong.isEmpty(), "${wrong.size} 건:\n" + wrong.joinToString("\n"))

    // ───────────── auth 레인 — S1 · S2 · introspection ─────────────

    // 2xx 본문의 잘못된 UTF-8 은 끝까지 온 응답을 쓸 수 없다는 것이다 — 그 레인의 인증 오류(r9). 수정 전에는 U+FFFD 로 바꿔
    // 받아들여 IdP 가 내지 않은 토큰(ok · U+FFFD 둘 · vc)·바뀐 클레임이 성공으로 나갔다. 세 그랜트가 같은 송신을 지난다.
    @Test
    fun `an invalid UTF-8 success body is an auth failure`() =
        runTest(timeout = 120.seconds) {
            val wrong = mutableListOf<String>()
            val notUtf8 = "Malformed auth response: token response is not valid UTF-8"
            for ((label, op) in listOf("S1" to cc, "S2" to prov, "refresh" to rf, "code exchange" to codeExchange)) {
                tokens(trxTokenWithInvalidUtf8())
                trxExpect("$label 200 잘못된 UTF-8", call(block = op), KeycloakAuthException::class.java, notUtf8, wrong)
                for ((kind, reply) in TRX_MORE_INVALID_UTF8) {
                    tokens(reply)
                    trxExpect("$label 200 $kind", call(block = op), KeycloakAuthException::class.java, notUtf8, wrong)
                }
            }
            introspectReply =
                TrxReply(
                    200,
                    "application/json",
                    trxConcat("""{"active":true,"username":"s""".toByteArray(), TRX_INVALID, """vc","client_id":"app"}""".toByteArray()),
                )
            trxExpect(
                "IN 200 잘못된 UTF-8",
                call(block = introspect),
                KeycloakAuthException::class.java,
                "Malformed introspection response: introspection response is not valid UTF-8",
                wrong,
            )
            assertNone(wrong)
        }

    // 짝 없는 UTF-16 서로게이트 이스케이프(RFC 8259 §8.2 의 문법은 싣지만 I-JSON §2.1 은 금한다)가 2xx 토큰 · introspection 본문 어디에
    // 있든 끝까지 온 응답을 쓸 수 없다 — 그 레인의 인증 오류(등록부 token-response-class-residue 판정 Q2, 2026-11-11). 수정 전에는 그 값을
    // 그대로 돌려줬고, 돌려받은 refresh token 을 다시 보내면 %3F(?)로 바뀌어 나갔다(실측).
    @Test
    fun `an unpaired surrogate escape anywhere is an auth failure`() =
        runTest(timeout = 120.seconds) {
            val wrong = mutableListOf<String>()
            val holds = "Malformed auth response: token response holds an unpaired surrogate escape"
            val places = TRX_UNPAIRED + ("access_token 값" to "\"access_token\":\"${trxEsc(0xD800)}\"")
            for ((place, member) in places) {
                for ((label, op) in listOf("S1" to cc, "S2" to prov, "refresh" to rf, "code exchange" to codeExchange)) {
                    tokens(trxJson(200, "{\"access_token\":\"good\",\"token_type\":\"Bearer\",\"expires_in\":300,$member}"))
                    trxExpect("$label 200 $place", call(block = op), KeycloakAuthException::class.java, holds, wrong)
                }
                introspectReply = trxJson(200, "{\"active\":true,\"username\":\"svc\",$member}")
                trxExpect(
                    "IN 200 $place",
                    call(block = introspect),
                    KeycloakAuthException::class.java,
                    "Malformed introspection response: introspection response holds an unpaired surrogate escape",
                    wrong,
                )
            }
            // 대조 — 짝을 이룬 이스케이프와 이스케이프된 역슬래시 뒤의 「u」(이스케이프가 아니다)는 그대로다
            val pair = "a" + trxEsc(0xD83D) + trxEsc(0xDE00) + "b"
            tokens(
                trxJson(
                    200,
                    "{\"access_token\":\"good\",\"token_type\":\"Bearer\",\"expires_in\":300,\"scope\":\"$pair\",\"x_ext\":\"\\\\" +
                        "ud800\"}",
                ),
            )
            val control = call(block = cc)
            if (control.value != "good") wrong += "S1 짝 · 이스케이프된 역슬래시: 받아들여야 한다 — $control"
            introspectReply = trxJson(200, "{\"active\":true,\"username\":\"$pair\"}")
            val introspected = call(block = introspect)
            if ((introspected.value as? String)?.substring(1, 3) != String(Character.toChars(0x1F600))) {
                wrong += "IN 짝: 받아들여야 한다 — $introspected"
            }
            assertNone(wrong)
        }

    // 설명 없는 오류 응답(JSON 이 아닌 본문 · error 만 있는 본문)의 메시지는 HTTP 상태를 말한다 — Nimbus ErrorObject 는 그 본문에
    // 설명을 두지 않아 「… failed: null」 이었다. 오류를 만드는 auth 메서드 넷 모두.
    @Test
    fun `an error without a description names the status`() =
        runTest(timeout = 120.seconds) {
            val wrong = mutableListOf<String>()
            for (status in listOf(503, 400)) {
                val html = TrxReply(status, "text/html", "<html><body>$status</body></html>".toByteArray())
                for ((label, op, message) in listOf(
                    Triple("S1", cc, "Client credentials failed: HTTP $status"),
                    Triple("S2", prov, "Client credentials failed: HTTP $status"),
                    Triple("refresh", rf, "Token refresh failed: HTTP $status"),
                    Triple("code exchange", codeExchange, "Authorization code exchange failed: HTTP $status"),
                )) {
                    tokens(html)
                    trxExpect("$label $status HTML", call(block = op), KeycloakAuthException::class.java, message, wrong)
                }
                introspectReply = html
                trxExpect(
                    "IN $status HTML",
                    call(block = introspect),
                    KeycloakAuthException::class.java,
                    "Introspection failed: HTTP $status",
                    wrong,
                )
            }
            // error 만 · 빈 설명 · 공백뿐인 설명 — 셋 다 「… failed: 」 가 아니라 상태다(빈 설명은 「Token refresh failed: 」 였다)
            for (body in listOf(
                """{"error":"invalid_grant"}""",
                """{"error":"invalid_grant","error_description":""}""",
                """{"error":"invalid_grant","error_description":"  "}""",
            )) {
                tokens(trxJson(400, body))
                val codeOnly = call(block = rf)
                trxExpect("refresh 400 $body", codeOnly, KeycloakAuthException::class.java, "Token refresh failed: HTTP 400", wrong)
                val oauthError = (codeOnly.thrown as? KeycloakAuthException)?.oauthError
                if (codeOnly.thrown is KeycloakAuthException && oauthError != "invalid_grant") {
                    wrong += "refresh 400 $body: OAuth 오류 코드를 잃었다 — $oauthError"
                }
            }
            assertNone(wrong)
        }

    // 대조 — 규칙이 바꾸지 않는 auth 레인의 칸.
    @Test
    fun `the auth lane controls do not change`() =
        runTest(timeout = 120.seconds) {
            val wrong = mutableListOf<String>()
            // 모르는 charset 은 효과가 없다(RFC 8259 §11) — 본문은 UTF-8 로 읽는다
            tokens(TrxReply(200, TRX_UNKNOWN_CHARSET, trxToken("AT-charset").toByteArray()))
            val charset = call(block = cc)
            if (charset.value != "AT-charset") wrong += "S1 모르는 charset: 받아들여야 한다 — $charset"
            introspectReply = TrxReply(200, TRX_UNKNOWN_CHARSET, """{"active":true,"username":"sévc","client_id":"app"}""".toByteArray())
            val valid = call(block = introspect)
            if (valid.value != "sévc") wrong += "IN 모르는 charset · 유효한 비 ASCII: 그대로여야 한다 — $valid"
            // 오류 본문의 잘못된 UTF-8 — 판정은 상태가 한다(인증 오류). 그 본문은 쓸 수 없으니 OAuth 코드는 없다(묶음 r 계약 R2 — 전에는
            // invalid_grant 를 실었다 · RepeatedMemberNameTest r3)
            tokens(
                TrxReply(
                    400,
                    "application/json",
                    trxConcat("""{"error":"invalid_grant","error_description":"bad """.toByteArray(), TRX_INVALID, "\"}".toByteArray()),
                ),
            )
            val errorBody = call(block = cc)
            val errorBodyThrown = errorBody.thrown
            if (errorBodyThrown !is KeycloakAuthException || errorBodyThrown.oauthError != null) {
                wrong += "S1 400 오류 본문의 잘못된 UTF-8: 코드 없는 인증 오류여야 한다 — $errorBody"
            }
            // logout 의 성공은 204 뿐이다 — 그 밖의 상태(다른 2xx · 3xx · 4xx · 5xx)는 본문이 무엇이든 상태를 실은 auth 실패다(등록부
            // logout-2xx-html-false-success, 2026-11-12 판정 — 전에는 2xx 를 모두 받아 가로챈 200 로그인 페이지도 성공이었다). 본문은
            // 판정에 쓰지 않는다. 205 · 206 · 404 · 5xx 칸과 정확한 문구는 실행 레그가 살린 편집을 잡는다. Java 동형.
            tokens(trxJson(200, trxToken("AT")))
            val notLogouts =
                listOf(
                    TrxReply(200, "application/json", trxConcat("""{"x":"""".toByteArray(), TRX_INVALID, "\"}".toByteArray())),
                    TrxReply(200, "text/html", "<html><body><form action=\"/login\"></form></body></html>".toByteArray()),
                    TrxReply(200, null, null),
                ) + listOf(201, 202, 205, 206, 302, 400, 401, 404, 500, 502, 503, 504).map { TrxReply(it, null, null) }
            for (reply in notLogouts) {
                logoutReply = reply
                val failed =
                    call { kc ->
                        kc.auth.logout("rt-1")
                        "logged out"
                    }
                val want = "Logout failed (HTTP ${reply.status})"
                if ((failed.thrown as? KeycloakAuthException)?.message != want) {
                    wrong += "logout $reply: auth 실패($want)여야 한다 — $failed"
                }
            }
            logoutReply = TrxReply(204, null, null)
            val logout =
                call { kc ->
                    kc.auth.logout("rt-1")
                    "logged out"
                }
            if (logout.value != "logged out") wrong += "logout 204: 성공해야 한다 — $logout"
            // 다 오지 않은 응답 — 전송 오류
            tokens(TrxReply(200, "application/json", trxPadTo(trxToken("AT-big"), TRX_CAP + 1)))
            trxExpect(
                "S1 상한+1",
                call(block = cc),
                KeycloakTransportException::class.java,
                "Auth request failed: token response exceeds 1048576 bytes",
                wrong,
            )
            trxExpect(
                "S1 연결 거부",
                call(config(port = trxClosedPort()), cc),
                KeycloakTransportException::class.java,
                "Auth request failed",
                wrong,
            )
            assertNone(wrong)
        }

    // ───────────── S5 — admin 의 자기 토큰 그랜트 ─────────────

    // 그랜트가 끝까지 온 응답으로 실패하면 상태와 무관하게 인증 오류다 — 메시지는 상태만 싣고(본문은 시크릿을 되울릴 수 있다) admin
    // 요청은 하나도 나가지 않는다. 수정 전에는 전부 KeycloakTransportException("Admin request failed") 였다.
    @Test
    fun `an admin grant that got a response is an auth failure`() =
        runTest(timeout = 120.seconds) {
            val wrong = mutableListOf<String>()
            val cells =
                listOf(
                    Triple("503 HTML", TrxReply(503, "text/html", "<html>503 $TRX_SECRET</html>".toByteArray()), 503),
                    // 미디어 타입이 application/json 이 아닌 200 — 토큰 판정 전에 Content-Type 으로 거부한다(전: trxAdminAuth(200))
                    Triple("200 HTML", TrxReply(200, "text/html", "<html>ok $TRX_RT_CANARY</html>".toByteArray()), TRX_ADMIN_NOT_JSON),
                    Triple(
                        "200 JSON access_token 없음",
                        trxJson(200, """{"token_type":"Bearer","expires_in":300,"refresh_token":"$TRX_RT_CANARY"}"""),
                        200,
                    ),
                    Triple("400 HTML", TrxReply(400, "text/html", "<html>400 $TRX_SECRET</html>".toByteArray()), 400),
                    Triple("200 잘못된 UTF-8", trxTokenWithInvalidUtf8(), 200),
                    Triple("200 겹침 꼴", TRX_MORE_INVALID_UTF8[0].second, 200),
                    Triple("200 4096 글자 뒤 잘못된 UTF-8", TRX_MORE_INVALID_UTF8[1].second, 200),
                    Triple(
                        "200 JSON expires_in 숫자 아님",
                        trxJson(
                            200,
                            """{"access_token":"good","token_type":"Bearer","expires_in":"soon","refresh_token":"$TRX_RT_CANARY"}""",
                        ),
                        200,
                    ),
                    // 따라가지 않는 리다이렉트도 끝까지 온 응답이다(RESTEasy 의 RedirectionException — HTTP 오류의 하나)
                    Triple("302 HTML", TrxReply(302, "text/html", "<html>moved $TRX_SECRET</html>".toByteArray()), 302),
                    Triple("401 JSON", trxEchoing(401, "unauthorized_client"), 401),
                    Triple("403 JSON", trxEchoing(403, "access_denied"), 403),
                    Triple("404 JSON", trxEchoing(404, "not_found"), 404),
                    Triple("409 JSON", trxEchoing(409, "conflict"), 409),
                    // 결합이 아예 읽지 않는 2xx — RESTEasy 의 ResponseProcessingException(200)이 전송 실패로 나갔다(2026-11-11 실측).
                    // Content-Type 이 없으니 토큰이 아니다(전: trxAdminAuth(200))
                    Triple("200 Content-Type 없음", TrxReply(200, null, trxToken("good").toByteArray()), TRX_ADMIN_NOT_JSON),
                    // 모든 바이트가 UTF-8 인 UTF-16 — Jackson 의 바이트 파서가 인코딩을 짐작해 받아들였다(auth 레인은 거부한다)
                    Triple("200 BOM 없는 UTF-16", TrxReply(200, "application/json", trxToken("good").toByteArray(Charsets.UTF_16LE)), 200),
                ) +
                    TRX_UNPAIRED.map { (place, member) ->
                        Triple(
                            "200 짝 없는 서로게이트 — $place",
                            trxJson(200, "{\"access_token\":\"good\",\"token_type\":\"Bearer\",\"expires_in\":300,$member}"),
                            200,
                        )
                    }
            val table = mutableListOf<String>()
            for ((cell, reply, status) in cells) {
                val label = "S5 $cell"
                tokens(reply)
                val o = call(block = admin)
                table += "$label → $o · grants ${grants()} · admin ${adminHits()}"
                trxExpect(label, o, KeycloakAuthException::class.java, status as? String ?: trxAdminAuth(status as Int), wrong)
                if (adminHits() != 0) wrong += "$label: admin 요청이 나갔다 — ${adminHits()}"
                if (grants().isEmpty()) wrong += "$label: 토큰 엔드포인트에 닿지 않았다"
            }
            println("[TokenResponseClassTest S5]\n  " + table.joinToString("\n  "))
            assertNone(wrong)
        }

    // 대조 — 다 오지 않은 응답은 전송 오류 · 좋은 그랜트는 그대로 · 그랜트 뒤의 admin REST 오류는 제 계급 · 갱신 400 의 복구 경로.
    @Test
    fun `the admin controls do not change`() =
        runTest(timeout = 120.seconds) {
            val wrong = mutableListOf<String>()
            tokens(trxJson(200, trxToken("good")))
            val good = call(block = admin)
            if (good.value != "alice" || adminHits() != 1) wrong += "S5 좋은 그랜트: $good · admin ${adminHits()}"
            tokens(TrxReply(200, TRX_UNKNOWN_CHARSET, trxToken("good").toByteArray()))
            val charset = call(block = admin)
            if (charset.value != "alice") wrong += "S5 모르는 charset: 받아들여야 한다 — $charset"

            tokens(TrxReply(200, "application/json", trxPadTo(trxToken("good"), TRX_CAP + 1)))
            trxExpect("S5 2xx 상한+1", call(block = admin), KeycloakTransportException::class.java, "Admin request failed", wrong)
            tokens(TrxReply(400, "application/json", trxPadTo("""{"error":"invalid_grant"}""", TRX_CAP + 1)))
            trxExpect("S5 400 상한+1", call(block = admin), KeycloakTransportException::class.java, "Admin request failed", wrong)
            trxExpect(
                "S5 연결 거부",
                call(config(port = trxClosedPort()), admin),
                KeycloakTransportException::class.java,
                "Admin request failed",
                wrong,
            )
            tokens(TrxReply(200, "application/json", trxToken("good").toByteArray(), delayMs = 3_000))
            trxExpect(
                "S5 타임아웃",
                call(config(readTimeout = Duration.ofMillis(500)), admin),
                KeycloakTransportException::class.java,
                "Admin request failed",
                wrong,
            )

            tokens(trxJson(200, trxToken("good")))
            adminReply = trxJson(404, """{"error":"User not found"}""")
            val rest404 = call(block = admin)
            if (rest404.thrown !is KeycloakAdminException.NotFound) wrong += "S5 좋은 그랜트 뒤 REST 404: $rest404"
            adminReply = trxJson(200, """{"id":"x","username":"alice"}""")

            // 갱신 400 → TokenManager 가 BadRequestException 을 받아 client_credentials 로 다시 부여한다
            val first = """{"access_token":"AT-1","token_type":"Bearer","expires_in":1,"refresh_token":"RT-1","refresh_expires_in":300}"""
            tokens(trxJson(200, first), trxJson(400, """{"error":"invalid_grant"}"""), trxJson(200, trxToken("AT-3")))
            val twice =
                KeycloakClient.create(config()).use { kc ->
                    listOf(trxOutcome { admin(kc) }, trxOutcome { admin(kc) })
                }
            if (twice.any { it.thrown != null } ||
                adminHits() != 2 ||
                grants() != listOf("client_credentials", "refresh_token", "client_credentials")
            ) {
                wrong += "S5 갱신 400 의 복구 경로: $twice · grants ${grants()} · admin ${adminHits()}"
            }
            assertNone(wrong)
        }

    // ───────────── 성공 상태의 OAuth error(등록부 auth-2xx-error-code-divergent · Java 동형) ─────────────

    // 성공 상태(200)의 본문이 비어 있지 않은 문자열 error 를 실으면 그것은 그 레인의 OAuth 오류 응답이다 — 같은 본문을 실은 400 과 같은
    // 타입 · 같은 메시지 꼴(상태 — 설명 「d」 는 싣지 않는다) · OAuth 코드(아홉 언어의 규칙). 400 행이 그 기준이다(바뀌지 않는다) — admin 의 자기
    // 그랜트도 400 에서 같은 코드를 싣는다(등록부 oauth-error-code-surface-divergent — 그 전에는 null). 수정 전에는 B1 이 코드 없는 「Malformed …」 ·
    // 「(unusable token response)」 였고 B2 는 성공이었다 — 토큰을 돌려주고, admin 요청을 보내고, introspection 을 활성으로 읽었다.
    @Test
    fun `success status OAuth error fails as the lanes error response`() =
        runTest(timeout = 120.seconds) {
            val wrong = mutableListOf<String>()
            for (status in listOf(200, 400)) {
                for ((label, op, prefix) in listOf(
                    Triple("S1", cc, "Client credentials failed: "),
                    Triple("S2", prov, "Client credentials failed: "),
                    Triple("refresh", rf, "Token refresh failed: "),
                    Triple("code exchange", codeExchange, "Authorization code exchange failed: "),
                )) {
                    tokens(trxJson(status, TRX_B1))
                    val b1 = call(block = op)
                    trxExpect("$label $status B1", b1, KeycloakAuthException::class.java, "${prefix}HTTP $status", wrong)
                    trxExpectCode("$label $status B1", b1, "invalid_grant", wrong)
                    tokens(trxJson(status, TRX_B2))
                    val b2 = call(block = op)
                    trxExpect("$label $status B2", b2, KeycloakAuthException::class.java, "${prefix}HTTP $status", wrong)
                    trxExpectCode("$label $status B2", b2, "invalid_grant", wrong)
                }
                for (body in listOf(TRX_IN_B1, TRX_IN_B2)) {
                    introspectReply = trxJson(status, body)
                    val o = call(block = introspect)
                    trxExpect("IN $status $body", o, KeycloakAuthException::class.java, "Introspection failed: HTTP $status", wrong)
                    trxExpectCode("IN $status $body", o, "invalid_token", wrong)
                }
                for ((name, body) in listOf("B1" to TRX_B1, "B2" to TRX_B2)) {
                    tokens(trxJson(status, body))
                    val o = call(block = admin)
                    trxExpect("S5 $status $name", o, KeycloakAuthException::class.java, "Admin token request failed: HTTP $status", wrong)
                    trxExpectCode("S5 $status $name", o, "invalid_grant", wrong)
                    if (adminHits() != 0) wrong += "S5 $status $name: admin 요청이 나갔다 — ${adminHits()}"
                }
            }
            assertNone(wrong)
        }

    // 그 본문에서는 아무것도 쓰지 않는다 — 거부한 토큰은 캐시되지 않는다: 같은 공급자 · 같은 admin 파사드의 다음 호출이 토큰 엔드포인트에
    // 다시 가서 좋은 토큰을 받는다(캐시됐다면 B2 의 토큰이 300 초 동안 쓰였다).
    @Test
    fun `success status OAuth error is neither cached nor sent`() =
        runTest(timeout = 120.seconds) {
            val wrong = mutableListOf<String>()
            tokens(trxJson(200, TRX_B2), trxJson(200, trxToken("AT-good")))
            KeycloakClient.create(config()).use { kc ->
                val provider = ClientCredentialsTokenProvider(fetch = { kc.auth.clientCredentialsToken() })
                val first = trxOutcome { provider.accessToken() }
                val second = trxOutcome { provider.accessToken() }
                if (first.thrown !is KeycloakAuthException || second.value != "AT-good" || grants().size != 2) {
                    wrong += "S2 B2 뒤: $first · $second · grants ${grants()}"
                }
            }
            tokens(trxJson(200, TRX_B2), trxJson(200, trxToken("AT-good")))
            KeycloakClient.create(config()).use { kc ->
                val first = trxOutcome { admin(kc) }
                val hitsAfterFirst = adminHits()
                val second = trxOutcome { admin(kc) }
                if (first.thrown !is KeycloakAuthException ||
                    hitsAfterFirst != 0 ||
                    second.value != "alice" ||
                    adminHits() != 1 ||
                    grants().size != 2
                ) {
                    wrong += "S5 B2 뒤: $first · $second · grants ${grants()} · admin ${adminHits()}"
                }
            }
            assertNone(wrong)
        }

    // 보낸 시크릿(문자뿐 — 코드 모양이 된다)을 소문자로 되울린 error — 실패하되 코드도 그 값도 싣지 않는다(겹침은 ASCII 대소문자를
    // 무시한다, OAuthErrorCodeEchoTest 의 규칙이 성공 상태에도 그대로다).
    @Test
    fun `success status OAuth error carries no echo of the secret`() =
        runTest(timeout = 120.seconds) {
            tokens(trxJson(200, """{"error":"echoedsecret","error_description":"d"}"""))
            val echoing =
                KeycloakConfig(
                    "http://127.0.0.1:${server.address.port}",
                    TRX_REALM,
                    "app",
                    "EchoedSecret".toCharArray(),
                    connectTimeout = Duration.ofSeconds(5),
                    readTimeout = Duration.ofSeconds(5),
                )
            val o = call(echoing, cc)
            val wrong = mutableListOf<String>()
            trxExpect("S1 200 되울린 시크릿", o, KeycloakAuthException::class.java, "Client credentials failed: HTTP 200", wrong)
            trxExpectCode("S1 200 되울린 시크릿", o, null, wrong)
            val printed = o.thrown?.let { it.stackTraceToString().lowercase() } ?: ""
            if ("echoedsecret" in printed) wrong += "S1 200 되울린 시크릿: 오류가 그 값을 찍었다"
            // admin 의 자기 그랜트 — 시크릿은 Basic 자격으로 나간다(TokenManager 의 BasicAuthFilter). 대조 행(invalid_grant)은 실린다.
            for (error in listOf("echoedsecret", "invalid_grant")) {
                tokens(trxJson(200, """{"error":"$error","error_description":"d"}"""))
                val s5 = call(echoing, admin)
                trxExpect("S5 200 error $error", s5, KeycloakAuthException::class.java, "Admin token request failed: HTTP 200", wrong)
                trxExpectCode("S5 200 error $error", s5, if (error == "echoedsecret") null else error, wrong)
                if ("echoedsecret" in (s5.thrown?.stackTraceToString()?.lowercase() ?: "")) {
                    wrong += "S5 200 error $error: 오류가 되울린 시크릿을 찍었다"
                }
                if (adminHits() != 0) wrong += "S5 200 error $error: admin 요청이 나갔다 — ${adminHits()}"
            }
            assertNone(wrong)
        }

    // error 가 있고 null 도 "" 도 아니면 — 숫자 · 객체 · 배열 · 불리언도 — 그 응답은 오류 응답이다: 같은 본문의 400 처럼 실패하고, 코드는
    // 싣지 않으며(문자열이 아니다) 본문에서 아무것도 쓰지 않는다(등록부 token-response-residual-divergence A · Java 동형). 예전에는
    // 대조군이었다 — auth 레인은 토큰을 쓰고 활성으로 읽었고, admin 의 결합은 스칼라를 받아 그 토큰으로 요청을 보냈다(객체 · 배열은 결합이
    // 실패했다). 대조 — null 과 "" 는 지금처럼 본문의 나머지가 판정한다. JSON 객체가 아닌 본문도 판정하지 않는다.
    @Test
    fun `success status OAuth error counts any error but null or empty`() =
        runTest(timeout = 120.seconds) {
            val wrong = mutableListOf<String>()
            for (value in listOf("12345", """{"e":"invalid_grant"}""", """["invalid_grant"]""", "true")) {
                tokens(trxJson(200, """{"error":$value,"access_token":"AT-ok","token_type":"Bearer","expires_in":300}"""))
                val s1 = call(block = cc)
                trxExpect("S1 error $value", s1, KeycloakAuthException::class.java, "Client credentials failed: HTTP 200", wrong)
                trxExpectCode("S1 error $value", s1, null, wrong)
                introspectReply = trxJson(200, """{"error":$value,"active":true,"username":"svc"}""")
                val inspected = call(block = introspect)
                trxExpect("IN error $value", inspected, KeycloakAuthException::class.java, "Introspection failed: HTTP 200", wrong)
                trxExpectCode("IN error $value", inspected, null, wrong)
                tokens(trxJson(200, """{"error":$value,"access_token":"good","token_type":"Bearer","expires_in":300}"""))
                val s5 = call(block = admin)
                trxExpect("S5 error $value", s5, KeycloakAuthException::class.java, "Admin token request failed: HTTP 200", wrong)
                trxExpectCode("S5 error $value", s5, null, wrong)
                if (adminHits() != 0) wrong += "S5 error $value: admin 요청이 나갔다 — ${adminHits()}"
            }
            for (value in listOf("null", "\"\"")) {
                tokens(trxJson(200, """{"error":$value,"access_token":"AT-ok","token_type":"Bearer","expires_in":300}"""))
                val s1 = call(block = cc)
                if (s1.value != "AT-ok") wrong += "S1 error $value: 토큰을 써야 한다 — $s1"
                introspectReply = trxJson(200, """{"error":$value,"active":true,"username":"svc"}""")
                val inspected = call(block = introspect)
                if (inspected.value != "svc") wrong += "IN error $value: 활성으로 읽어야 한다 — $inspected"
                tokens(trxJson(200, """{"error":$value,"access_token":"good","token_type":"Bearer","expires_in":300}"""))
                val s5 = call(block = admin)
                if (s5.value != "alice" || adminHits() != 1) {
                    wrong += "S5 error $value: 토큰을 써야 한다 — $s5 · admin ${adminHits()}"
                }
            }
            tokens(trxJson(200, "[$TRX_B1]"))
            trxExpect("S1 200 배열 본문", call(block = cc), KeycloakAuthException::class.java, "Malformed auth response", wrong)
            // Content-Type 은 판정을 바꾸지 않는다 — text/plain 의 B1 도 400 처럼 실패하고 코드를 싣는다(칸 전부는 TokenContentTypeTest)
            tokens(TrxReply(200, "text/plain", TRX_B1.toByteArray()))
            val plain = call(block = cc)
            trxExpect("S1 200 text/plain", plain, KeycloakAuthException::class.java, "Client credentials failed: HTTP 200", wrong)
            trxExpectCode("S1 200 text/plain", plain, "invalid_grant", wrong)
            assertNone(wrong)
        }

    // ───────────── 200 이 아닌 성공 상태(등록부 token-success-status-range-divergent · Java 동형) ─────────────

    // 200 이 아닌 성공 상태(201–299)의 토큰 · introspection 응답은 200 이면 쓰일 본문이어도 그 레인의 오류 응답이다 — 같은 본문을 실은 400 과
    // 같은 타입 · 같은 메시지 꼴(상태) · 코드 없음이고, 토큰을 돌려주지도 캐시하지도 않으며 admin 요청을 보내지 않는다(아홉 언어의 규칙).
    // 400 행이 그 기준이다(바뀌지 않는다). 204 는 본문 없이 온다(JDK 서버가 본문을 떼어 낸다) — 판정은 상태가 한다. 대조: 같은 본문의 200 은
    // 모든 레인에서 쓰이고, 201 이 OAuth error 를 실으면 400 이 그것을 실었을 때처럼 코드를 싣는다.
    @Test
    fun `non-200 success status fails as the lanes error response`() =
        runTest(timeout = 120.seconds) {
            val wrong = mutableListOf<String>()
            val table = mutableListOf<String>()
            val good = trxToken("AT-good")
            val active = """{"active":true,"username":"svc","client_id":"app"}"""
            for (status in listOf(400) + TRX_NON_200_SUCCESS) {
                for ((label, op, prefix) in listOf(
                    Triple("S1", cc, "Client credentials failed: HTTP "),
                    Triple("S2", prov, "Client credentials failed: HTTP "),
                    Triple("refresh", rf, "Token refresh failed: HTTP "),
                    Triple("code exchange", codeExchange, "Authorization code exchange failed: HTTP "),
                )) {
                    tokens(trxJson(status, good))
                    val o = call(block = op)
                    table += "$label $status → $o"
                    trxExpect("$label $status", o, KeycloakAuthException::class.java, "$prefix$status", wrong)
                    trxExpectCode("$label $status", o, null, wrong)
                }
                introspectReply = trxJson(status, active)
                val inspected = call(block = introspect)
                table += "IN $status → $inspected"
                trxExpect("IN $status", inspected, KeycloakAuthException::class.java, "Introspection failed: HTTP $status", wrong)
                trxExpectCode("IN $status", inspected, null, wrong)
                tokens(trxJson(status, good))
                val s5 = call(block = admin)
                table += "S5 $status → $s5 · admin ${adminHits()}"
                trxExpect("S5 $status", s5, KeycloakAuthException::class.java, "Admin token request failed: HTTP $status", wrong)
                trxExpectCode("S5 $status", s5, null, wrong)
                if (adminHits() != 0) wrong += "S5 $status: admin 요청이 나갔다 — ${adminHits()}"
            }
            // 거부한 토큰은 캐시되지 않는다 — 같은 공급자 · 같은 admin 파사드의 다음 호출이 토큰 엔드포인트에 다시 가서 200 의 토큰을 쓴다
            for (status in TRX_NON_200_SUCCESS) {
                tokens(trxJson(status, good), trxJson(200, trxToken("AT-next")))
                KeycloakClient.create(config()).use { kc ->
                    val provider = ClientCredentialsTokenProvider(fetch = { kc.auth.clientCredentialsToken() })
                    val first = trxOutcome { provider.accessToken() }
                    val second = trxOutcome { provider.accessToken() }
                    if (first.thrown !is KeycloakAuthException || second.value != "AT-next" || grants().size != 2) {
                        wrong += "S2 $status 뒤: $first · $second · grants ${grants()}"
                    }
                }
                tokens(trxJson(status, good), trxJson(200, trxToken("AT-next")))
                KeycloakClient.create(config()).use { kc ->
                    val first = trxOutcome { admin(kc) }
                    val hitsAfterFirst = adminHits()
                    val second = trxOutcome { admin(kc) }
                    if (first.thrown !is KeycloakAuthException ||
                        hitsAfterFirst != 0 ||
                        second.value != "alice" ||
                        adminHits() != 1 ||
                        grants().size != 2
                    ) {
                        wrong += "S5 $status 뒤: $first · $second · grants ${grants()} · admin ${adminHits()}"
                    }
                }
            }
            // 201 이 OAuth error 를 실으면 400 이 실었을 때와 같다 — 상태 · 코드 invalid_grant(introspection 은 상태 · invalid_token)
            for ((label, op, message) in listOf(
                Triple("S1", cc, "Client credentials failed: HTTP 201"),
                Triple("S2", prov, "Client credentials failed: HTTP 201"),
                Triple("refresh", rf, "Token refresh failed: HTTP 201"),
                Triple("code exchange", codeExchange, "Authorization code exchange failed: HTTP 201"),
            )) {
                tokens(trxJson(201, TRX_B1))
                val b1 = call(block = op)
                trxExpect("$label 201 B1", b1, KeycloakAuthException::class.java, message, wrong)
                trxExpectCode("$label 201 B1", b1, "invalid_grant", wrong)
            }
            introspectReply = trxJson(201, TRX_IN_B1)
            val inB1 = call(block = introspect)
            trxExpect("IN 201 B1", inB1, KeycloakAuthException::class.java, "Introspection failed: HTTP 201", wrong)
            trxExpectCode("IN 201 B1", inB1, "invalid_token", wrong)
            tokens(trxJson(201, TRX_B1))
            val adminB1 = call(block = admin)
            trxExpect("S5 201 B1", adminB1, KeycloakAuthException::class.java, "Admin token request failed: HTTP 201", wrong)
            trxExpectCode("S5 201 B1", adminB1, "invalid_grant", wrong)
            if (adminHits() != 0) wrong += "S5 201 B1: admin 요청이 나갔다 — ${adminHits()}"
            // 대조 — 같은 본문의 200 은 모든 레인에서 쓰인다(admin 요청 하나)
            for ((label, op) in listOf("S1" to cc, "S2" to prov, "refresh" to rf, "code exchange" to codeExchange)) {
                tokens(trxJson(200, good))
                val ok = call(block = op)
                if (ok.value != "AT-good") wrong += "$label 200: 토큰을 써야 한다 — $ok"
            }
            introspectReply = trxJson(200, active)
            val inOk = call(block = introspect)
            if (inOk.value != "svc") wrong += "IN 200: 활성으로 읽어야 한다 — $inOk"
            tokens(trxJson(200, good))
            val sent = call(block = admin)
            if (sent.value != "alice" || adminHits() != 1) wrong += "S5 200: admin 요청 하나여야 한다 — $sent · admin ${adminHits()}"
            println("[TokenResponseClassTest non-200 success status]\n  " + table.joinToString("\n  "))
            assertNone(wrong)
        }
}
