package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.GRANT_CODE
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.NOT_JSON_TOKEN_RESPONSE
import io.github.xzawed.keycloak.NotJsonTokenResponse
import io.github.xzawed.keycloak.OAuthErrorTokenResponse
import io.github.xzawed.keycloak.TokenCodingGuard
import io.github.xzawed.keycloak.holdsUnpairedSurrogate
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientResponseContext
import jakarta.ws.rs.client.ClientResponseFilter
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ReaderInterceptor
import jakarta.ws.rs.ext.ReaderInterceptorContext
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

// TokenResponseGuard 단위(Java `TokenResponseGuardTest` 동형) — 무엇을 쓸 수 있는 access_token 으로 보는가(JSON 모양)와 어느
// 응답을 보는가(범위). 끝에서 끝까지의 계약(admin 요청 0 건 · 예외 타입 · 갱신)은 `AdminTokenResponseTest` 가 진다.
// 모양 표의 적대 항목 일부는 독립 레그(Grok)가 낸 것이다 — 중복 키(결합은 마지막 값), 중첩, 대소문자, UTF-16.
//
// ⚠️ 요청·응답 컨텍스트는 **인터페이스**라 MockK 로 만든다(JAX-RS 추상 클래스 Response 를 목으로 만들면 JDK 21 에서 멈춘다 —
// `.claude/rules/kotlin.md`). 상태는 실제 enum `Response.Status` 를 쓴다.
private const val TRG_TOKEN = "http://kc/auth/realms/r/protocol/openid-connect/token"
private const val TRG_LOGOUT = "http://kc/auth/realms/r/protocol/openid-connect/logout"
private const val TRG_NUMBER = """{"access_token":12345}"""

// 토큰 응답 크기 상한 — 경계 시험은 이 숫자로 상한·상한+1 을 잰다(아홉 언어가 함께 움직이는 값이라 숫자로 적는다 — SDK 상수가
// 바뀌면 이 시험이 먼저 안다). 값의 아래쪽은 서버가 받아들이는 가장 큰 토큰이 정하고 AdminTokenResponseTest 의 65,459 바이트
// Bearer 시험이 지킨다 — 위쪽은 16 MiB 거부 시험이 지킨다(Java 동형).
private const val TRG_CAP = 1_048_576
private const val TRG_USABLE = """{"access_token":"AT","expires_in":300}"""

// 쓸 수 있는 토큰 뒤를 JSON 공백으로 채워 정확히 size 바이트로 — 결합에게는 여전히 쓸 수 있는 본문이다.
private fun trgPadded(size: Int): ByteArray {
    val head = TRG_USABLE.toByteArray()
    return ByteArray(size) { i -> if (i < head.size) head[i] else ' '.code.toByte() }
}

// 끝없는 본문 — 쓸 수 있는 토큰 뒤에 JSON 공백이 끝없이 온다. 가드가 limit 바이트 너머를 **요청하기만 해도** 시험을 깬다(실제
// 소켓이라면 그만큼 읽혔을 것이다). OOM 에 기대지 않고 「본문 크기에 비례해 읽는가」를 잰다.
private class TrgEndlessBody(
    private val limit: Long,
) : InputStream() {
    private val head = TRG_USABLE.toByteArray()
    var served = 0L
        private set
    var overread = false
        private set

    override fun read(): Int {
        val one = ByteArray(1)
        read(one, 0, 1)
        return one[0].toInt() and 0xff
    }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        if (len == 0) return 0
        if (len > limit - served) {
            overread = true
            throw AssertionError("가드가 $served 바이트 뒤에서 $len 바이트를 더 요청했다 — 상한+1 = $limit")
        }
        for (i in 0 until len) {
            b[off + i] = if (served < head.size) head[served.toInt()] else ' '.code.toByte()
            served++
        }
        return len
    }
}

// 정해진 크기의 본문(쓸 수 있는 토큰 + 공백) — 배경 배열 없이 만들어 시험 자신의 할당을 재지 않는다.
private class TrgSizedBody(
    private val size: Long,
) : InputStream() {
    private val head = TRG_USABLE.toByteArray()
    private var pos = 0L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        if (len == 0) return 0
        if (pos >= size) return -1
        val n = minOf(len.toLong(), size - pos).toInt()
        for (i in 0 until n) {
            b[off + i] = if (pos < head.size) head[pos.toInt()] else ' '.code.toByte()
            pos++
        }
        return n
    }
}

// 쓸 수 있는 약 2 KiB 토큰 응답 — Keycloak client_credentials 응답의 모양(토큰 자리는 가짜 문자다).
private val TRG_SMALL_TOKEN_RESPONSE =
    (
        "{\"access_token\":\"" + "A".repeat(1_900) + "\",\"expires_in\":300,\"refresh_expires_in\":0," +
            "\"token_type\":\"Bearer\",\"not-before-policy\":0,\"scope\":\"profile email\"}"
    ).toByteArray()

// HotSpot 의 스레드 할당 계수기 — 없는 JVM 에서는 할당 시험을 건너뛴다.
private fun trgAllocationCounter(): com.sun.management.ThreadMXBean {
    val bean = ManagementFactory.getThreadMXBean()
    assumeTrue(bean is com.sun.management.ThreadMXBean, "스레드 할당 계수기가 없는 JVM")
    val threads = bean as com.sun.management.ThreadMXBean
    assumeTrue(threads.isThreadAllocatedMemorySupported && threads.isThreadAllocatedMemoryEnabled)
    return threads
}

// 끝없는 본문(TrgEndlessBody) — 닫으면 연결 해제의 실패처럼 응답 바이트를 인용하는 IOException 을 던지고, 횟수를 센다.
private class TrgFaultyCloseBody : InputStream() {
    private val body = TrgEndlessBody(TRG_CAP + 1L)
    var closes = 0
        private set

    override fun read(): Int = body.read()

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int = body.read(b, off, len)

    override fun close() {
        closes++
        throw IOException("Bad chunk header: \"refresh_token\":\"ZadminRT-0123456789abcdef\"")
    }
}

internal class TokenResponseGuardTest {
    private fun usable(json: String): Boolean = TokenResponseGuard.carriesUsableAccessToken(json.toByteArray())

    @Test
    fun `usable shapes`() {
        val shapes =
            listOf(
                """{"access_token":"AT","token_type":"Bearer","expires_in":300}""",
                """{"access_token":"12345"}""", // 따옴표 친 숫자는 진짜 문자열이다
                """{"x":{"access_token":1},"y":[1,{"a":[2]}],"access_token":"AT"}""", // 중첩은 결합되지 않는다
                """{"access_token":"A","access_token":"B"}""", // 중복이어도 전부 문자열이면 된다
                "{\"access\\u005ftoken\":\"AT\"}", // 이스케이프된 키도 같은 이름이다(JSON 파서가 푼다)
                """{"access_token":"AT"} trailing""", // 뒤따르는 내용은 결합(Jackson)이 판정한다
            )
        val wrong = shapes.filterNot(::usable)
        assertTrue(wrong.isEmpty(), "거부했다: $wrong")
    }

    @Test
    fun `unusable shapes`() {
        val shapes =
            listOf(
                """{"access_token":12345}""",
                """{"access_token":1.5}""",
                """{"access_token":-0}""",
                """{"access_token":true}""",
                """{"access_token":false}""",
                """{"access_token":null}""",
                """{"access_token":""}""",
                """{"access_token":{"v":"x"}}""",
                """{"access_token":[]}""",
                """{"access_token":["x"]}""",
                """{"access_token":" "}""", // b64token 이 아니다(아홉 언어 공통 규칙 — BearerTokenGrammarTest)
                """{"token_type":"Bearer","expires_in":300}""", // 누락
                "{}",
                """{"x":{"access_token":"AT"}}""", // 중첩만 있다 — 누락이다
                """{"access_token":"AT","access_token":12345}""", // 결합은 마지막 값(숫자)을 쓴다
                """{"access_token":12345,"access_token":"AT"}""", // 어느 것이 결합될지는 파서 설정 몫
                "{\"access\\u005ftoken\":true}",
                """{"ACCESS_TOKEN":"AT"}""", // 결합은 대소문자를 가린다
                """{"Access_Token":"AT","access_token":1}""",
                """[{"access_token":"AT"}]""", // 최상위가 객체가 아니다
                "\"AT\"",
                "12345",
                "null",
                "",
                "   ",
                """{"access_token":"AT"""", // 잘린 JSON
                """{"access_token":"AT",""",
                """{"access_token":""",
                "Zcanary-0123456789abcdef", // JSON 이 아니다
                "{'access_token':'AT'}",
            )
        val wrong = shapes.filter(::usable)
        assertTrue(wrong.isEmpty(), "받아들였다: $wrong")
    }

    // 이 함수는 Jackson 결합과 같이 인코딩을 감지한다(다시 디코딩하지 않는다). ⚠️ 가드는 그 앞에서 UTF-16 본문을 거부한다 — BOM 이
    // 있으면 UTF-8 이 아니고, 없으면 0x00 을 품는다(등록부 token-response-class-residue, 2026-11-11: auth 레인과 같은 판정).
    @Test
    fun `detects the encoding like the binding`() {
        assertTrue(TokenResponseGuard.carriesUsableAccessToken("""{"access_token":"AT"}""".toByteArray(Charsets.UTF_16LE)))
        assertFalse(TokenResponseGuard.carriesUsableAccessToken(TRG_NUMBER.toByteArray(Charsets.UTF_16BE)))
    }

    // ───────────── 범위 — 어느 응답을 보는가 ─────────────

    private fun request(
        method: String,
        uri: String,
    ): ClientRequestContext {
        val req = mockk<ClientRequestContext>()
        every { req.method } returns method
        every { req.uri } returns URI.create(uri)
        every { req.setProperty(any(), any()) } just runs
        every { req.getProperty(any()) } returns null // 엔진의 끊기 손잡이가 없다 — 실제 연결의 끊기는 AdminRejectedResponseCutTest 가 잰다
        // 보낸 비밀(Authorization · 폼 엔티티)은 없다 — 그 대조(adminSentValues)는 TokenResponseClassTest 가 잰다.
        every { req.getHeaderString(any()) } returns null
        every { req.entity } returns null
        return req
    }

    // ⚠️ 미디어 타입은 명시한다 — relaxed 목은 mediaType 에 null 이 아닌 목을 돌려줘 원시 바이트 판정 자리를 건너뛴다.
    private fun response(
        status: Response.Status,
        body: InputStream?,
        mediaType: MediaType? = null,
    ): ClientResponseContext {
        val res = mockk<ClientResponseContext>(relaxed = true)
        every { res.statusInfo } returns status
        every { res.status } returns status.statusCode // 가드는 200 만 판정한다 — relaxed 목의 기본값 0 은 200 이 아니다
        every { res.entityStream } returns body
        every { res.mediaType } returns mediaType
        return res
    }

    private fun bytes(s: String): InputStream = ByteArrayInputStream(s.toByteArray())

    @Test
    fun `leaves every other response untouched`() {
        val guard = TokenResponseGuard()
        val others =
            listOf(
                Triple("GET", TRG_TOKEN, Response.Status.OK), // 토큰 요청은 POST 다
                Triple("POST", "http://kc/admin/realms/r/users", Response.Status.CREATED), // admin 자원
                Triple("GET", "http://kc/admin/realms/r/users/x", Response.Status.OK),
                // ⚠️ 원시 경로로 본다 — 렐름 이름의 %2F 가 경로 조각을 지어내지 못한다
                Triple("POST", "http://kc/admin/realms/a%2Fprotocol%2Fopenid-connect%2Ftoken", Response.Status.OK),
                Triple("POST", "http://kc/admin/realms/a%2Fprotocol%2Fopenid-connect%2Ftoken", Response.Status.BAD_REQUEST),
                Triple("POST", "$TRG_TOKEN/introspect", Response.Status.OK),
                Triple("POST", "$TRG_TOKEN/introspect", Response.Status.BAD_REQUEST),
                // logout 의 2xx 는 RESTEasy 의 void 추출기가 읽지 않고 닫는다(나머지는 고정 버퍼로 비운다)
                Triple("POST", TRG_LOGOUT, Response.Status.NO_CONTENT),
                Triple("POST", TRG_LOGOUT, Response.Status.OK),
                Triple("GET", TRG_LOGOUT, Response.Status.BAD_REQUEST),
                Triple("GET", TRG_TOKEN, Response.Status.BAD_REQUEST),
            )
        for ((method, uri, status) in others) {
            val req = request(method, uri)
            val res = response(status, bytes(TRG_NUMBER), MediaType.APPLICATION_JSON_TYPE)
            guard.filter(req, res)
            verify(exactly = 0) { res.entityStream }
            verify(exactly = 0) { res.entityStream = any() }
            verify(exactly = 0) { req.setProperty(any(), any()) } // 표시가 없으면 ReaderInterceptor 도 그 엔티티를 보지 않는다
        }
    }

    // 범위 안이고 미디어 타입이 있으면 응답 필터는 엔티티를 읽지 않고 표시만 단다 — 결합은 ReaderInterceptor 사슬(gzip 해제
    // 등)을 거친 바이트를 읽으므로 판정은 가장 안쪽 ReaderInterceptor(aroundReadFrom) 몫이다.
    @Test
    fun `token response with a media type is marked for the reader, not read by the filter`() {
        val req = request("POST", TRG_TOKEN)
        val res = response(Response.Status.OK, bytes(TRG_NUMBER), MediaType.APPLICATION_JSON_TYPE)
        every { res.status } returns 200
        TokenResponseGuard().filter(req, res)
        verify(exactly = 1) { req.setProperty(TokenResponseGuard.JUDGE_ENTITY, true) }
        verify(exactly = 1) { req.setProperty(TokenResponseGuard.STATUS, 200) } // ReaderInterceptor 는 상태를 모른다 — 거부가 그것을 싣는다
        verify(exactly = 0) { res.entityStream }
        verify(exactly = 0) { res.entityStream = any() }
    }

    // ⚠️ 아래 두 테스트의 응답은 미디어 타입이 없다 — 결합이 아예 읽지 않는 2xx 라 응답 필터가 원시 바이트로 판정하는 자리다
    // (RESTEasy extractResult 는 미디어 타입이 없으면 엔티티를 읽지 않는다 — 200 이면 ResponseProcessingException, 그 밖의 2xx 면
    // null). 오류를 싣지 않은 200 은 Content-Type 이 없으니 토큰이 아니다(NotJsonTokenResponse — 묶음 q 계약 C-G, auth 레인의 규칙. 전:
    // UnusableTokenResponse(UNBOUND) · 쓸 수 없는 본문은 (REJECTED) — 등록부 token-response-class-residue). 바이트 그대로 넘기는 것은
    // 결합이 읽는 자리(아래 reader 시험)가 잰다.
    @Test
    fun `usable token response without a media type is not json`() {
        val body = """{"access_token":"AT","expires_in":300,"refresh_token":"RT","x":[1]}"""
        val res = response(Response.Status.OK, bytes(body))
        every { res.status } returns 200
        val e = assertFailsWith<NotJsonTokenResponse> { TokenResponseGuard().filter(request("POST", TRG_TOKEN), res) }
        assertEquals(NOT_JSON_TOKEN_RESPONSE, e.message)
        assertNull(e.cause)
        verify(exactly = 0) { res.entityStream = any() }
    }

    // 200 이 아닌 2xx 는 판정하지 않고 그 상태의 오류 응답으로 거부한다 — 토큰 응답의 성공은 200 뿐이다(RFC 6749 §5.1, 아홉 언어의 규칙).
    // 쓸 수 있는 토큰 · 빈 본문 · 엔티티 없음 모두 같고(본문이 없는 204 · 205 는 결합이 읽지 않는 자리이기도 하다 — 전에는 표시만 달면
    // TokenManager 가 null 로 NPE 를 냈다), 미디어 타입과 무관하다. 오류 상태처럼 그 본문의 OAuth 코드는 보낸 비밀에 대어 싣는다. 결합에
    // 표시를 달지 않고(판정할 엔티티가 없다) 거부 전에 스트림을 닫는다. Java 동형.
    @Test
    fun `non-200 success token response fails as its status`() {
        val statuses =
            listOf(
                Response.Status.CREATED,
                Response.Status.ACCEPTED,
                Response.Status.NO_CONTENT,
                Response.Status.RESET_CONTENT,
                Response.Status.PARTIAL_CONTENT,
            )
        for (status in statuses) {
            for (type in listOf(MediaType.APPLICATION_JSON_TYPE, null)) {
                for (body in listOf(null, "", TRG_USABLE, """{"error":"invalid_grant","access_token":"AT"}""")) {
                    val req = request("POST", TRG_TOKEN)
                    var closes = 0
                    val input =
                        body?.let {
                            object : ByteArrayInputStream(it.toByteArray()) {
                                override fun close() {
                                    closes++
                                }
                            }
                        }
                    val res = response(status, input, type)
                    val e = assertFailsWith<OAuthErrorTokenResponse> { TokenResponseGuard().filter(req, res) }
                    val label = "$status $type $body"
                    assertEquals(status.statusCode, e.status, label)
                    assertEquals(if (body?.contains("invalid_grant") == true) "invalid_grant" else null, e.code, label)
                    assertEquals("token endpoint answered a status other than 200", e.message, label)
                    assertNull(e.cause, label)
                    verify(exactly = 0) { req.setProperty(any(), any()) }
                    verify(exactly = 0) { res.entityStream = any() }
                    if (input != null) assertEquals(1, closes, "$label: 거부 전에 스트림을 한 번 닫아야 한다")
                }
            }
        }
    }

    @Test
    fun `unusable token response is rejected without quoting it`() {
        for (body in listOf(bytes(TRG_NUMBER), bytes("""{"access_token":""}"""), null)) {
            val res = response(Response.Status.OK, body)
            // 끝까지 온 응답을 쓸 수 없다 — 그 타입이 계급을 정한다(adminCall 이 인증 오류로 바꾼다). 미디어 타입이 없으니 토큰 판정 전에
            // NotJsonTokenResponse 다(auth 레인의 순서 — error · Content-Type · 토큰. 전: UnusableTokenResponse(REJECTED) — 쓸 수 있는
            // access_token 이 없다는 거부는 결합이 읽는 자리가 잰다: reader rejects an unusable marked entity without quoting it)
            val e = assertFailsWith<NotJsonTokenResponse> { TokenResponseGuard().filter(request("POST", TRG_TOKEN), res) }
            assertEquals(NOT_JSON_TOKEN_RESPONSE, e.message)
            assertNull(e.cause)
            verify(exactly = 0) { res.entityStream = any() }
        }
    }

    // 미디어 타입이 있는 200 은 그 Content-Type 의 판정(isJsonMediaType — 원시 헤더로)을 표시와 함께 단다 — ReaderInterceptor 는 원시
    // 헤더를 모른다. 매개변수 안의 application/json 은 미디어 타입이 아니다.
    @Test
    fun `admin grant content type - the filter marks the verdict for the reader`() {
        for ((type, json) in listOf(
            "application/json" to true,
            "application/json; charset=utf-8" to true,
            "APPLICATION/JSON" to true,
            "text/plain" to false,
            "text/plain;charset=application/json" to false,
            "application/jsonx" to false,
        )) {
            val req = request("POST", TRG_TOKEN)
            val res = response(Response.Status.OK, bytes(TRG_USABLE), MediaType.valueOf(type))
            every { res.getHeaderString(HttpHeaders.CONTENT_TYPE) } returns type
            TokenResponseGuard().filter(req, res)
            verify(exactly = 1) { req.setProperty(TokenResponseGuard.JSON_TYPED, json) }
            verify(exactly = 0) { res.entityStream }
        }
    }

    // 결합이 읽는 자리 — Content-Type 의 판정이 참이 아니면(없으면 아니다) 쓸 수 있는 토큰이어도 NotJsonTokenResponse 이고 결합은 읽지
    // 않는다. 그 판정은 error 판정 뒤다 — error 를 실은 본문은 Content-Type 과 무관하게 그 코드로 실패한다(묶음 q 계약 C-G — 미디어
    // 타입 거부를 error 판정 앞으로 옮기지 않는다).
    @Test
    fun `admin grant content type - the reader refuses a non-JSON entity after the error check`() {
        for (typed in listOf(null, false, "true")) {
            val ctx = readContext(true, bytes(TRG_USABLE))
            every { ctx.getProperty(TokenResponseGuard.JSON_TYPED) } returns typed
            val e = assertFailsWith<NotJsonTokenResponse> { TokenResponseGuard().aroundReadFrom(ctx) }
            assertEquals(NOT_JSON_TOKEN_RESPONSE, e.message)
            verify(exactly = 0) { ctx.proceed() }
            verify(exactly = 0) { ctx.inputStream = any() }

            val error = readContext(true, bytes("""{"error":"invalid_client","access_token":"AT"}"""))
            every { error.getProperty(TokenResponseGuard.JSON_TYPED) } returns typed
            every { error.getProperty(TokenResponseGuard.STATUS) } returns 200
            val failed = assertFailsWith<OAuthErrorTokenResponse> { TokenResponseGuard().aroundReadFrom(error) }
            assertEquals("invalid_client", failed.code)
            verify(exactly = 0) { error.proceed() }
        }
    }

    // ───────────── 오류 상태 — 판정하지 않고 상한까지만 읽는다 ─────────────

    // 토큰·logout 경로의 오류 상태(3xx·4xx·5xx)는 판정하지 않는다(TokenManager 의 몫 — 갱신 400 의 복구) — 다만 RESTEasy 가 그
    // 본문을 예외에 담으려고 통째로 버퍼에 읽으므로(extractResult · void 추출기의 bufferEntity) 여기서 상한까지만 읽어 바이트
    // 그대로 넘긴다. 미디어 타입과 무관하다(버퍼링은 원시 엔티티를 읽는다) — 판정 표시는 달지 않는다. 토큰 응답이면 그 OAuth 코드만
    // 단다(GRANT_CODE — 등록부 oauth-error-code-surface-divergent), logout 의 본문에는 아무것도 달지 않는다.
    @Test
    fun `error status bodies are read within the cap and handed on byte for byte`() {
        val body = """{"error":"invalid_grant","error_description":"Stale token"}"""
        for (uri in listOf(TRG_TOKEN, TRG_LOGOUT)) {
            for (status in listOf(Response.Status.FOUND, Response.Status.BAD_REQUEST, Response.Status.UNAUTHORIZED)) {
                for (mediaType in listOf(MediaType.APPLICATION_JSON_TYPE, null)) {
                    val req = request("POST", uri)
                    val res = response(status, bytes(body), mediaType)
                    val handed = slot<InputStream>()
                    every { res.entityStream = capture(handed) } just runs
                    TokenResponseGuard().filter(req, res)
                    assertEquals(body, handed.captured.readAllBytes().decodeToString(), "$uri $status $mediaType")
                    verify(exactly = 0) { req.setProperty(TokenResponseGuard.JUDGE_ENTITY, any()) }
                    verify(exactly = if (uri == TRG_TOKEN) 1 else 0) { req.setProperty(GRANT_CODE, "invalid_grant") }
                    verify(exactly = if (uri == TRG_TOKEN) 1 else 0) { req.setProperty(any(), any()) }
                }
            }
            // 엔티티가 없는 오류는 그대로 둔다 — 빈 스트림을 지어내면 hasEntity 가 바뀐다
            val empty = response(Response.Status.BAD_REQUEST, null)
            TokenResponseGuard().filter(request("POST", uri), empty)
            verify(exactly = 0) { empty.entityStream = any() }
        }
        val atCap = response(Response.Status.BAD_REQUEST, ByteArrayInputStream(trgPadded(TRG_CAP)))
        val handed = slot<InputStream>()
        every { atCap.entityStream = capture(handed) } just runs
        TokenResponseGuard().filter(request("POST", TRG_TOKEN), atCap)
        assertContentEquals(trgPadded(TRG_CAP), handed.captured.readAllBytes())
    }

    // 상한을 넘는 오류 본문은 상한+1 바이트까지만 읽고, 스트림을 닫은 뒤(닫기의 실패는 버린다) 상수 메시지로 거부한다 — RESTEasy 가
    // ResponseProcessingException 으로 감싸 admin 은 걸러진 원인 사슬의 KeycloakTransportException 이다(AdminTokenResponseTest).
    @Test
    fun `error status body above the cap is rejected without reading past cap plus one`() {
        for ((uri, message) in listOf(
            TRG_TOKEN to "token response exceeds 1048576 bytes",
            TRG_LOGOUT to "logout response exceeds 1048576 bytes",
        )) {
            val raw = TrgFaultyCloseBody()
            val res = response(Response.Status.BAD_REQUEST, raw, MediaType.APPLICATION_JSON_TYPE)
            val e = assertFailsWith<IOException> { TokenResponseGuard().filter(request("POST", uri), res) }
            assertEquals(message, e.message)
            assertNull(e.cause)
            assertEquals(0, e.suppressed.size)
            assertEquals(1, raw.closes, "거부 전에 스트림을 한 번 닫아야 한다")
            verify(exactly = 0) { res.entityStream = any() }

            val counted = TrgEndlessBody(TRG_CAP + 1L)
            val over = response(Response.Status.SERVICE_UNAVAILABLE, counted)
            assertFailsWith<IOException> { TokenResponseGuard().filter(request("POST", uri), over) }
            assertFalse(counted.overread)
            assertEquals(TRG_CAP + 1L, counted.served, "넘침을 알아챌 한 바이트까지 읽어야 한다")
        }
    }

    // ───────────── ReaderInterceptor — 결합이 읽을 바이트를 판정한다 ─────────────

    private fun readContext(
        mark: Any?,
        body: InputStream?,
    ): ReaderInterceptorContext {
        val ctx = mockk<ReaderInterceptorContext>()
        every { ctx.getProperty(any()) } returns null // 엔진의 끊기 손잡이가 없다 — 아래의 판정 표시만 답한다(나중 선언이 이긴다)
        every { ctx.getProperty(TokenResponseGuard.JUDGE_ENTITY) } returns mark
        // 필터는 표시와 함께 Content-Type 의 판정을 단다 — 여기 응답은 application/json 이다
        every { ctx.getProperty(TokenResponseGuard.JSON_TYPED) } returns true
        every { ctx.inputStream } returns body
        every { ctx.inputStream = any() } just runs
        every { ctx.proceed() } returns "bound"
        return ctx
    }

    @Test
    fun `reader leaves unmarked entities untouched`() {
        for (mark in listOf(null, false, "true")) {
            val ctx = readContext(mark, bytes(TRG_NUMBER))
            assertEquals("bound", TokenResponseGuard().aroundReadFrom(ctx))
            verify(exactly = 0) { ctx.inputStream }
            verify(exactly = 0) { ctx.inputStream = any() }
        }
    }

    @Test
    fun `reader hands a usable marked entity on byte for byte`() {
        val body = """{"access_token":"AT","expires_in":300,"refresh_token":"RT","x":[1]}"""
        val ctx = readContext(true, bytes(body))
        val handed = slot<InputStream>()
        every { ctx.inputStream = capture(handed) } just runs
        assertEquals("bound", TokenResponseGuard().aroundReadFrom(ctx))
        assertEquals(body, handed.captured.readAllBytes().decodeToString())
    }

    @Test
    fun `reader rejects an unusable marked entity without quoting it`() {
        for (body in listOf(bytes(TRG_NUMBER), bytes("""{"access_token":""}"""), null)) {
            val ctx = readContext(true, body)
            every { ctx.getProperty(TokenResponseGuard.STATUS) } returns 200
            val e = assertFailsWith<UnusableTokenResponse> { TokenResponseGuard().aroundReadFrom(ctx) }
            assertEquals("token endpoint response carries no usable access_token", e.message)
            assertEquals(200, e.status)
            assertNull(e.cause)
            verify(exactly = 0) { ctx.proceed() }
            verify(exactly = 0) { ctx.inputStream = any() }
        }
    }

    // 통과한 바이트를 결합이 쓰지 못하면(Jackson 의 형식 오류 · 결합기 없음) UnusableTokenResponse 다 — 본문은 이미 다 읽어 메모리에
    // 있으므로 그 실패는 운송이 아니라 끝까지 온 응답의 것이다(등록부 token-response-class-divergent · Java 동형). 결합의 예외는 원인으로만
    // 단다(메시지는 상수 — 결합의 메시지는 응답을 인용한다). 대조: 결합이 성공하면 그 값이 그대로 나간다(위 시험).
    @Test
    fun `reader turns a binding failure into an unusable token response`() {
        val body = """{"access_token":"AT","expires_in":"soon"}"""
        val failures =
            listOf(
                IOException("Cannot deserialize value of type `long` from String \"soon\""),
                jakarta.ws.rs.ProcessingException("RESTEASY003145: Unable to find a MessageBodyReader"),
            )
        for (failure in failures) {
            val ctx = readContext(true, bytes(body))
            every { ctx.getProperty(TokenResponseGuard.STATUS) } returns 200
            every { ctx.proceed() } throws failure
            val e = assertFailsWith<UnusableTokenResponse> { TokenResponseGuard().aroundReadFrom(ctx) }
            assertEquals("token endpoint response does not bind as a token response", e.message)
            assertEquals(200, e.status)
            assertSame(failure, e.cause)
        }
    }

    // ───────────── 크기 상한 — 판정이 읽고 쥐는 바이트 ─────────────

    // 상한을 넘는 본문은 쓸 수 있는 토큰이 들어 있어도 상한의 거부(ResponseTooLargeException — 오류 상태의 상한과 같은 메시지)로
    // 거부하고, 그 판정을 위해 상한+1 바이트까지만 읽는다 — 두 진입점 모두(미디어 타입 없는 응답 필터 · 결합 직전 ReaderInterceptor).
    // 다 읽지 않은 응답이라 UnusableTokenResponse 가 아니다 — 전송 실패 그대로다(등록부 token-response-class-divergent — 쓸 수 없는
    // 토큰은 인증 오류로 갈라졌다).
    @Test
    fun `body above the cap is rejected without reading past cap plus one`() {
        val raw = TrgEndlessBody(TRG_CAP + 1L)
        val res = response(Response.Status.OK, raw)
        val filtered = assertFailsWith<IOException> { TokenResponseGuard().filter(request("POST", TRG_TOKEN), res) }
        assertEquals("token response exceeds 1048576 bytes", filtered.message)
        assertFalse(filtered is UnusableTokenResponse, "다 읽지 않은 응답이다")
        assertNull(filtered.cause)
        assertFalse(raw.overread)
        assertEquals(TRG_CAP + 1L, raw.served, "넘침을 알아챌 한 바이트까지 읽어야 한다")
        verify(exactly = 0) { res.entityStream = any() }

        val decoded = TrgEndlessBody(TRG_CAP + 1L)
        val ctx = readContext(true, decoded)
        val read = assertFailsWith<IOException> { TokenResponseGuard().aroundReadFrom(ctx) }
        assertEquals("token response exceeds 1048576 bytes", read.message)
        assertFalse(read is UnusableTokenResponse, "다 읽지 않은 응답이다")
        assertNull(read.cause)
        assertFalse(decoded.overread)
        assertEquals(TRG_CAP + 1L, decoded.served, "넘침을 알아챌 한 바이트까지 읽어야 한다")
        verify(exactly = 0) { ctx.proceed() }
        verify(exactly = 0) { ctx.inputStream = any() }
    }

    // 거부 전에 스트림을 닫는다(Java 동형) — 닫기의 실패는 버리고 거부는 그대로다(두 진입점). 실제 연결에서 닫기는 읽지 않은
    // 나머지를 비우고(HttpCore), 응답 필터가 거부한 뒤 RESTEasy 가 try/catch 없이 닫으면 그 비우기의 실패가 이 거부를 대신해
    // 걸러지지 않은 사슬로 나갔다 — 먼저 닫아 두면 뒤의 닫기는 아무것도 하지 않는다(실제 연결로는 AdminTokenResponseTest 가 잰다).
    @Test
    fun `body above the cap is closed before the rejection, a close fault does not replace it`() {
        val raw = TrgFaultyCloseBody()
        val res = response(Response.Status.OK, raw)
        val filtered = assertFailsWith<IOException> { TokenResponseGuard().filter(request("POST", TRG_TOKEN), res) }
        assertEquals("token response exceeds 1048576 bytes", filtered.message)
        assertNull(filtered.cause)
        assertEquals(0, filtered.suppressed.size)
        assertEquals(1, raw.closes, "거부 전에 스트림을 한 번 닫아야 한다")
        verify(exactly = 0) { res.entityStream = any() }

        val decoded = TrgFaultyCloseBody()
        val ctx = readContext(true, decoded)
        val read = assertFailsWith<IOException> { TokenResponseGuard().aroundReadFrom(ctx) }
        assertEquals("token response exceeds 1048576 bytes", read.message)
        assertNull(read.cause)
        assertEquals(0, read.suppressed.size)
        assertEquals(1, decoded.closes, "거부 전에 스트림을 한 번 닫아야 한다")
        verify(exactly = 0) { ctx.proceed() }
    }

    // 경계 — 정확히 상한인 본문은 바이트 그대로 넘기고, 한 바이트 더 크면 거부한다(두 진입점).
    @Test
    fun `body of exactly the cap is handed on, one byte more is rejected`() {
        val atCap = trgPadded(TRG_CAP)
        val res = response(Response.Status.OK, ByteArrayInputStream(atCap))
        every { res.status } returns 200
        // 미디어 타입 없는 자리는 상한을 통과한 뒤 Content-Type 으로 거부한다 — 상한의 거부가 아니다(전: UNBOUND)
        val unbound = assertFailsWith<IOException> { TokenResponseGuard().filter(request("POST", TRG_TOKEN), res) }
        assertEquals(NOT_JSON_TOKEN_RESPONSE, unbound.message)

        val ctx = readContext(true, ByteArrayInputStream(atCap))
        val read = slot<InputStream>()
        every { ctx.inputStream = capture(read) } just runs
        assertEquals("bound", TokenResponseGuard().aroundReadFrom(ctx))
        assertContentEquals(atCap, read.captured.readAllBytes())

        val over = response(Response.Status.OK, ByteArrayInputStream(trgPadded(TRG_CAP + 1)))
        val e = assertFailsWith<IOException> { TokenResponseGuard().filter(request("POST", TRG_TOKEN), over) }
        assertEquals("token response exceeds 1048576 bytes", e.message)
        verify(exactly = 0) { over.entityStream = any() }
        val overRead = readContext(true, ByteArrayInputStream(trgPadded(TRG_CAP + 1)))
        val e2 = assertFailsWith<IOException> { TokenResponseGuard().aroundReadFrom(overRead) }
        assertEquals("token response exceeds 1048576 bytes", e2.message)
        verify(exactly = 0) { overRead.proceed() }
    }

    // 쥐는 메모리도 본문 크기와 무관하다 — 16 MiB 본문을 거부하는 동안 이 스레드가 할당한 바이트가 상한의 세 배 안이다. 상한+1
    // 바이트를 읽는 readNBytes(int) 는 읽은 조각(합 상한+1)과 그것을 이은 배열(상한+1)을 할당한다 — 두 배이고, 남은 한 배가
    // 목·예외의 몫이다. 본문을 통째로 읽으면(readAllBytes) 본문 전체와 그 사본이다(32 MiB 넘게). HotSpot 의 스레드 할당 계수기로
    // 잰다 — OOM 에 기대지 않는다.
    @Test
    fun `rejecting a huge body allocates independently of its size`() {
        val threads = trgAllocationCounter()
        val huge = 16L shl 20
        val guard = TokenResponseGuard()
        val req = request("POST", TRG_TOKEN)
        judge(guard, req, response(Response.Status.OK, TrgSizedBody(huge))) // 데우기 — 클래스 로딩의 할당을 재지 않는다
        val res = response(Response.Status.OK, TrgSizedBody(huge))
        val before = threads.currentThreadAllocatedBytes
        val rejected = judge(guard, req, res)
        val allocated = threads.currentThreadAllocatedBytes - before
        val limit = 3L * (TRG_CAP + 1)
        println("[TokenResponseGuardTest 할당] $huge 바이트 본문 거부 → $allocated 바이트 (한도 $limit)")
        assertTrue(allocated < limit, "$huge 바이트 본문 하나를 판정하며 $allocated 바이트를 할당했다")
        assertNotNull(rejected, "상한을 넘는 본문을 넘겼다")
    }

    // 작은 본문은 작게 할당한다 — 상한만 한 버퍼를 본문마다 미리 잡지 않는다(그러면 토큰 요청 하나하나가 상한 1 MiB 를 할당한다).
    // 쓸 수 있는 약 2 KiB 토큰 응답 하나를 판정하며 이 스레드가 할당한 바이트가 64 KiB 안이다 — readNBytes(int) 는 JDK 의 기본
    // 조각(17: 8 KiB · 21: 16 KiB)으로 읽은 만큼만 잡는다. 먼저 한 번 판정해 데운다(Jackson 의 재활용 버퍼·기호표와 목의 첫 할당을
    // 재지 않는다).
    @Test
    fun `judging a small body allocates in proportion to it`() {
        val threads = trgAllocationCounter()
        val small = TRG_SMALL_TOKEN_RESPONSE
        val guard = TokenResponseGuard()
        read(guard, readContext(true, ByteArrayInputStream(small))) // 데우기
        val ctx = readContext(true, ByteArrayInputStream(small))
        val before = threads.currentThreadAllocatedBytes
        val rejected = read(guard, ctx)
        val allocated = threads.currentThreadAllocatedBytes - before
        val limit = 64L * 1024
        println("[TokenResponseGuardTest 할당] ${small.size} 바이트 본문 통과 → $allocated 바이트 (한도 $limit)")
        assertNull(rejected, "쓸 수 있는 작은 본문을 거부했다")
        assertTrue(allocated < limit, "${small.size} 바이트 본문 하나를 판정하며 $allocated 바이트를 할당했다")
    }

    // 결합이 읽는 자리의 판정 하나 — 거부면 그 예외를, 통과면 null 을 돌려준다(할당을 재는 구간에 단언을 두지 않는다). 쓸 수 있는 본문이
    // 판정되는 것은 이 자리다 — 미디어 타입이 없는 응답 필터 자리는 판정을 통과해도 결합이 읽지 않아 거부한다.
    private fun read(
        guard: TokenResponseGuard,
        ctx: ReaderInterceptorContext,
    ): IOException? =
        try {
            guard.aroundReadFrom(ctx)
            null
        } catch (e: IOException) {
            e
        }

    // ───────────── 끝까지 온 2xx 를 쓸 수 없는 세 자리(등록부 token-response-class-residue, 2026-11-11 · Java 동형) ─────────────

    // 0x00 을 품은 본문(BOM 없는 UTF-16 — 모든 바이트가 UTF-8 이다)을 Jackson 의 바이트 파서와 결합이 인코딩을 짐작해 받아들였다 — UTF-8
    // JSON 텍스트에는 0x00 이 없다. 짝 없는 서로게이트 이스케이프는 어디에 있든 거부한다. resteasy.allowGzip 의 해제기가 끝까지 온 본문을
    // 풀지 못하면(ZipException) 쓸 수 없는 응답이다. 셋 다 응답을 인용하지 않는다.
    @Test
    fun `reader rejects a NUL, a surrogate and a corrupt coding`() {
        val usable = """{"access_token":"AT","expires_in":300}"""
        val lone = "\\" + "ud800"
        val corrupt =
            object : InputStream() {
                override fun read(): Int = throw java.util.zip.ZipException("invalid code lengths set")
            }
        val rows =
            listOf(
                ByteArrayInputStream(usable.toByteArray(Charsets.UTF_16LE)) to TokenResponseGuard.REJECTED,
                bytes("{\"access_token\":\"AT\",\"x\":\"$lone\"}") to TokenResponseGuard.UNPAIRED_SURROGATE,
                bytes("{\"access_token\":\"AT\",\"$lone\":1}") to TokenResponseGuard.UNPAIRED_SURROGATE,
                corrupt to TokenResponseGuard.UNDECODABLE,
            )
        for ((body, message) in rows) {
            val ctx = readContext(true, body)
            every { ctx.getProperty(TokenResponseGuard.STATUS) } returns 200
            val e = assertFailsWith<UnusableTokenResponse> { TokenResponseGuard().aroundReadFrom(ctx) }
            assertEquals(message, e.message)
            assertEquals(200, e.status)
            assertNull(e.cause)
            verify(exactly = 0) { ctx.proceed() }
        }
    }

    // 짝 없는 서로게이트 이스케이프의 판정 — 자리 · 짝 · 이스케이프된 역슬래시 · 대소문자 · 형식이 틀린 이스케이프(Java 동형).
    @Test
    fun `holdsUnpairedSurrogate judges escapes, not text`() {
        val u = "\\" + "u"
        for (json in listOf(
            "{\"a\":\"${u}d800\"}",
            "{\"a\":\"${u}dc00\"}",
            "{\"${u}d800\":1}",
            "{\"a\":\"x${u}D800\"}",
            "{\"a\":\"${u}d800${u}0041\"}",
            "{\"a\":\"${u}dbff\"}",
            "{\"a\":[\"ok\",\"${u}dfff\"]}",
            // 형식이 틀린 이스케이프 뒤도 훑는다(Grok 레그, 2026-11-11)
            "{\"a\":\"${u}ZZZZ\",\"b\":\"${u}DC00\"}",
            // 이스케이프된 따옴표가 문자열을 닫지 않는다 — `\\` 만 건너뛰면 여기서 어긋난다(JVM 실행 레그, 2026-11-11)
            "{\"x\":\"a\\\"b\",\"y\":\"${u}dc00\"}",
            // Go · node 실행 레그가 살린 편집들(2026-11-11) — 범위 위의 비-low · 짝 뒤 다음 문자열 · 짝 앞의 `\` 와 `u` · 대문자
            "{\"a\":\"${u}d800${u}e000\"}",
            "{\"a\":\"${u}d83d${u}de00\",\"b\":\"${u}d800\"}",
            "{\"a\":\"${u}d800xudc00\"}",
            "{\"a\":\"${u}d800\\\"dc00\"}",
            "{\"a\":\"${u}d800\\\\dc00\"}",
            "{\"a\":\"${u}DBFF\"}",
            "{\"a\":\"${u}DFFF\"}",
        )) {
            assertTrue(holdsUnpairedSurrogate(json.toByteArray()), json)
        }
        for (json in listOf(
            "{\"a\":\"${u}d83d${u}de00\"}",
            "{\"a\":\"\\\\" + "ud800\"}",
            "{\"a\":\"${u}0041\"}",
            "{\"a\":\"plain\"}",
            "{\"a\":\"${u}zz00\"}",
            "{\"a\":1} ${u}d800",
            "{\"a\":\"\\\"${u}d83d${u}de00\"}",
            "{\"a\":\"${u}d800${u}dc00\"}",
        )) {
            assertFalse(holdsUnpairedSurrogate(json.toByteArray()), json)
        }
    }

    // 길이가 있는 읽기에 0 을 돌려주는 스트림(InputStream 계약 위반) — 수정 전 readNBytes 는 그 앞에서 조각을 새로 할당하며 끝없이
    // 돌았다(등록부 jvm-admin-token-guard-residuals (2)). 진입점마다(토큰 · logout 의 오류 상태 · 200 이 아닌 2xx · 미디어 타입 없는 200 ·
    // 결합 앞) 상수 메시지로 거부하고, 그 전에 교환을 끊고 스트림을 닫는다. Java 동형.
    @Test
    fun `a stream that reads zero bytes is rejected, not spun on`() {
        val cells =
            listOf(
                TRG_TOKEN to Response.Status.BAD_REQUEST,
                TRG_LOGOUT to Response.Status.BAD_REQUEST,
                TRG_TOKEN to Response.Status.ACCEPTED,
                TRG_TOKEN to Response.Status.OK,
            )
        for ((uri, status) in cells) {
            val body = ZeroReadBody()
            val post =
                org.apache.http.client.methods
                    .HttpPost(uri)
            val req = request("POST", uri)
            every { req.getProperty(AdminEngine.EXCHANGE) } returns AdminEngine.Exchange(post, 1000)
            val e = assertFailsWith<IOException> { TokenResponseGuard().filter(req, response(status, body)) }
            assertEquals(TokenResponseGuard.NO_PROGRESS, e.message, "$uri $status")
            assertNull(e.cause)
            assertTrue(body.reads <= 1, "$uri $status: 읽기 ${body.reads} 번")
            assertTrue(body.closes >= 1, "$uri $status: 거부 전에 스트림을 닫아야 한다")
            assertTrue(post.isAborted, "$uri $status: 거부 전에 교환을 끊어야 한다")
        }
        val body = ZeroReadBody()
        val post =
            org.apache.http.client.methods
                .HttpPost(TRG_TOKEN)
        val ctx = readContext(true, body)
        every { ctx.getProperty(AdminEngine.EXCHANGE) } returns AdminEngine.Exchange(post, 1000)
        val e = assertFailsWith<IOException> { TokenResponseGuard().aroundReadFrom(ctx) }
        assertEquals(TokenResponseGuard.NO_PROGRESS, e.message)
        assertTrue(body.reads <= 1, "읽기 ${body.reads} 번")
        assertTrue(body.closes >= 1, "거부 전에 스트림을 닫아야 한다")
        assertTrue(post.isAborted, "거부 전에 교환을 끊어야 한다")
        verify(exactly = 0) { ctx.proceed() }
    }

    // 길이가 있는 읽기마다 0 — 수정 전의 회전을 시험 실패로 바꾸려고 일정 횟수를 넘으면 던진다.
    private class ZeroReadBody : InputStream() {
        var reads = 0
        var closes = 0

        override fun read(): Int = throw AssertionError("한 바이트 읽기는 쓰지 않는다")

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (len > 0 && ++reads > 10_000) throw AssertionError("0 을 돌려주는 스트림 앞에서 $reads 번 읽었다")
            return 0
        }

        override fun close() {
            closes++
        }
    }

    // 머리가 깨진 gzip — resteasy.allowGzip 의 GZIPDecodingInterceptor 는 스트림을 감쌀 때 머리를 읽어, 그 ZipException 은 가장 안쪽
    // 판정에 닿지 않는다. 그 바깥의 TokenCodingGuard 가 같은 거부로 바꾸고 스트림을 닫는다. 잘린 머리의 EOFException 은 그대로다(끊긴
    // 연결과 가를 수 없다 — 등록부 판정 Q1). 표시가 없는 엔티티(admin 자원)는 건드리지 않는다. Java 동형.
    @Test
    fun `coding guard turns a header ZipException into the same rejection`() {
        var closes = 0
        val raw =
            object : InputStream() {
                override fun read(): Int = -1

                override fun close() {
                    closes++
                    throw IOException("Bad chunk header")
                }
            }
        val ctx = readContext(true, raw)
        val post =
            org.apache.http.client.methods
                .HttpPost(TRG_TOKEN)
        every { ctx.getProperty(AdminEngine.EXCHANGE) } returns AdminEngine.Exchange(post, 1000)
        every { ctx.getProperty(TokenResponseGuard.STATUS) } returns 200
        every { ctx.proceed() } throws java.util.zip.ZipException("Not in GZIP format")
        val e = assertFailsWith<UnusableTokenResponse> { TokenCodingGuard().aroundReadFrom(ctx) }
        assertEquals(TokenResponseGuard.UNDECODABLE, e.message)
        assertEquals(200, e.status)
        assertNull(e.cause)
        assertEquals(1, closes, "거부 전에 스트림을 닫아야 한다")
        assertTrue(post.isAborted, "거부 전에 교환을 끊어야 한다 — 닫기만 하면 HttpCore 가 나머지를 EOF 까지 비운다")

        val cut = java.io.EOFException("Unexpected end of ZLIB input stream")
        val truncated = readContext(true, bytes("x"))
        every { truncated.proceed() } throws cut
        assertSame(cut, assertFailsWith<java.io.EOFException> { TokenCodingGuard().aroundReadFrom(truncated) })

        for (mark in listOf(null, false, "true")) {
            val other = readContext(mark, bytes("x"))
            val admin = java.util.zip.ZipException("Not in GZIP format")
            every { other.proceed() } throws admin
            assertSame(admin, assertFailsWith<java.util.zip.ZipException> { TokenCodingGuard().aroundReadFrom(other) })
        }
        assertEquals("bound", TokenCodingGuard().aroundReadFrom(readContext(true, bytes("x"))))
        assertTrue(TokenCodingGuard.PRIORITY < Priorities.ENTITY_CODER, "해제기보다 바깥이어야 한다")
    }

    // 응답 필터 판정 하나 — 거부면 그 예외를, 통과면 null 을 돌려준다(할당을 재는 구간에 단언을 두지 않는다).
    private fun judge(
        guard: TokenResponseGuard,
        req: ClientRequestContext,
        res: ClientResponseContext,
    ): IOException? =
        try {
            guard.filter(req, res)
            null
        } catch (e: IOException) {
            e
        }

    // 배선 — admin 의 JAX-RS 클라이언트에 두 계약으로 등록돼 있어야 한다(TokenManager 의 토큰 요청이 그 클라이언트로 나간다).
    // ReaderInterceptor 는 오름차순으로 돌므로 가장 큰 우선순위 값이 결합 바로 앞이다 — gzip 해제(Priorities.ENTITY_CODER)보다
    // 작아지면 원시 바이트를 판정하게 된다.
    @Test
    fun `timeout client registers the guard`() {
        val config = KeycloakConfig("https://kc.example.com", "r", "app", "s3cr3t".toCharArray())
        AdminClient.buildTimeoutClient(config).use { client ->
            assertTrue(client.configuration.isRegistered(TokenResponseGuard::class.java))
            val contracts = client.configuration.getContracts(TokenResponseGuard::class.java)
            assertEquals(Priorities.USER, contracts[ClientResponseFilter::class.java])
            assertEquals(Int.MAX_VALUE, contracts[ReaderInterceptor::class.java])
        }
    }
}
