package io.github.xzawed.keycloak

import io.github.xzawed.keycloak.admin.TokenResponseGuard
import io.github.xzawed.keycloak.admin.inFacadeCall
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientResponseContext
import jakarta.ws.rs.client.ClientResponseFilter
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ReaderInterceptor
import jakarta.ws.rs.ext.ReaderInterceptorContext
import java.io.IOException
import java.io.InputStream

/**
 * admin 파사드가 읽는 2xx JSON 본문은 **UTF-8 JSON 텍스트**일 때만 쓴다(Java `AdminJsonBody` 동형) — Content-Type 의 charset 이 무엇이든
 * UTF-8 로 읽고(RFC 8259 §8.1 · §11 — `application/json` 의 charset 은 효과가 없다) 바이트에서 인코딩을 짐작하지 않는다(등록부
 * ruby-admin-rest-charset 의 JVM 짝 — python `_utf8_json` · ruby `SettleBody`). UTF-8 JSON 텍스트가 아닌 본문은 JSON 이 아닌 2xx 본문과
 * **같은** 실패다 — 결합(Jackson)이 읽다 난 [IOException] 이라 `adminCall` 이 「Admin request failed」 의 [KeycloakTransportException] 으로
 * 바꾸고 원인 사슬은 `RedactedCause` 로 간다.
 *
 * 왜: RESTEasy 의 Jackson 프로바이더는 바이트를 읽어 인코딩을 스스로 고른다(`ByteSourceJsonBootstrapper`) — 앞 네 바이트의 0x00 무늬로 BOM
 * 없는 UTF-16 · UTF-32 를 짐작해 읽고 맨 앞 UTF-8 BOM 은 떼어 버렸다. 수정 전(main 91e6f67a)에는 `charset=utf-16le` 의 UTF-16LE · charset
 * 없는 UTF-16LE · UTF-16BE · 맨 앞 BOM 본문을 세 표면(users.search · users.get · groups.get) 모두에서 썼다(실측 `admin.AdminRestCharsetTest`).
 * charset 은 그때도 효과가 없었다 — 그 프로바이더는 헤더를 보지 않는다.
 *
 * 판정([Utf8JsonInput])은 바이트가 결합으로 흐르는 동안 한다 — 본문을 버퍼에 담지 않고 상한도 걸지 않는다(성공 본문은 정당하게 크다). 첫
 * 위반 바이트에서 던진다: 맨 앞 EF BB BF · 어디든 0x00(UTF-8 JSON 텍스트의 U+0000 은 이스케이프뿐이다 — RFC 8259 §7) · RFC 3629 가 아닌
 * 바이트(겹침 · 서로게이트 · U+10FFFF 너머 · 잘린 열 · 홀로 선 이음 바이트). 결합은 값 뒤의 공백까지 EOF 로 읽으므로 판정이 본문 전부를
 * 본다. ⚠️ jackson-core 2.23.0 은 이미 건너뛰는 문자열의 UTF-8 까지 검증한다(실측) — 이 판정은 그 동작에 기대지 않는다.
 *
 * 범위는 **파사드**의 2xx 뿐이다 — `raw()` 의 응답은 그대로다(python · ruby 도 그렇다). 하나의 RESTEasy 클라이언트가 둘을 함께 나르므로
 * 응답 필터가 지금 스레드의 파사드 호출([inFacadeCall] — `adminCall` 의 블록은 IO 스레드에서 RESTEasy 의 동기 교환과 같은 스레드로 돈다)을
 * 보고 그 교환에 [FACADE_BODY] 를 단다. 토큰 · logout 엔드포인트(파사드 호출 안에서 내장 TokenManager 가 부른다)는 [TokenResponseGuard] 의
 * 몫이라 뺀다. 오류 상태의 본문은 다른 규칙이다.
 *
 * ⚠️ **판정은 결합이 읽을 바이트로 한다** — ReaderInterceptor 로서 해제기(`resteasy.allowGzip` 의 GZIPDecodingInterceptor ·
 * `Priorities.ENTITY_CODER`)보다 안쪽이다([READ_PRIORITY]). 선 위의 바이트로 판정하면 gzip 머리의 0x00 이 쓸 수 있는 본문을 거부한다. 토큰
 * 가드(`TokenResponseGuard.READ_PRIORITY`)는 그대로 가장 안쪽이다 — 둘은 서로 다른 교환에만 표시를 단다.
 *
 * **미디어 타입 · 빈 본문**(묶음 v, Java `AdminJsonBody` 동형) — 본문은 미디어 타입이 `application/json` 일 때만 쓴다. 판정은 토큰 응답의
 * 것([isJsonMediaType] — 모든 줄을 이은 값, 쉼표가 어디든 있으면 아니다, 헤더가 없으면 아니다)을 응답 필터가 원시 헤더로 하고
 * ([JSON_TYPED]), 그 뒤 Content-Type 을 `application/json` 으로 바꿔 RESTEasy 가 늘 JSON 리더와 이 인터셉터로 오게 한다 — 판정이
 * 거짓이면 인터셉터가 본문 바이트보다 먼저 같은 거부를 던진다. 왜: 리더 고르기가 라벨을 제각각 다뤘다 — main f43ec4f5 에서
 * `application/problem+json` 은 Jackson 이 읽어 썼고(`+json`), `application/json, text/plain` 은 RESTEasy 가 해석하지 못해 날것
 * `IllegalArgumentException` 이 경계를 넘었고, `application/json ;charset=utf-8` 은 리더가 없어 거부됐다(실측
 * `admin.AdminRestCharsetTest`). 바꾼 Content-Type 은 파사드 안에 머문다 — 쓰기(create · update · delete)는 본문을 읽지 않고 Response 를
 * 내보내지 않는다. 빈 본문(0 바이트 · 공백뿐 — RFC 8259 §2 `ws value ws`)도 같은 거부다: Jackson 프로바이더는 빈 입력에 null 을 돌려주어
 * `adminCall` 의 결과가 날것 `NullPointerException`(「adminCall(...) must not be null」)이었다 — [Utf8JsonInput] 이 끝에서 공백 아닌
 * 바이트를 못 보았으면 던진다. 엔티티 없는 204 는 RESTEasy 가 리더를 부르지 않아 여기 오지 않는다 — `admin.adminRead` 가 그 null 을
 * 거부한다.
 */
internal class AdminJsonBody :
    ClientResponseFilter,
    ReaderInterceptor {
    override fun filter(
        request: ClientRequestContext,
        response: ClientResponseContext,
    ) {
        if (inFacadeCall() &&
            response.statusInfo.family == Response.Status.Family.SUCCESSFUL &&
            !TokenResponseGuard.guardsErrorBody(request.method, request.uri)
        ) {
            request.setProperty(FACADE_BODY, true)
            // 판정은 원시 헤더로(모든 줄을 이은 값) — 그 뒤 결합이 고르는 리더는 늘 JSON 리더다(클래스 설명의 「미디어 타입」).
            request.setProperty(JSON_TYPED, isJsonMediaType(response.getHeaderString(HttpHeaders.CONTENT_TYPE)))
            response.headers.putSingle(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON)
        }
    }

    override fun aroundReadFrom(context: ReaderInterceptorContext): Any? {
        if (context.getProperty(FACADE_BODY) == true) {
            if (context.getProperty(JSON_TYPED) != true) throw NotUtf8JsonBody() // 라벨 — 본문 바이트보다 먼저
            context.inputStream = Utf8JsonInput(context.inputStream)
        }
        return context.proceed()
    }

    internal companion object {
        // ReaderInterceptor 로서의 우선순위 — 해제기보다 안쪽, 토큰 가드 바로 바깥(오름차순으로 돈다).
        internal const val READ_PRIORITY = TokenResponseGuard.READ_PRIORITY - 1

        // 응답 필터가 파사드의 2xx 교환에 다는 요청 속성 — ReaderInterceptor 가 이것이 있는 엔티티만 판정한다.
        internal val FACADE_BODY: String = AdminJsonBody::class.java.name + ".facadeBody"

        // [FACADE_BODY] 와 함께 다는 그 응답의 미디어 타입 판정([isJsonMediaType] — 원시 헤더로) — 필터가 Content-Type 을 바꾼 뒤라
        // ReaderInterceptor 는 원시 헤더를 모른다. true 가 아니면 쓰지 않는다(닫는 쪽으로).
        internal val JSON_TYPED: String = AdminJsonBody::class.java.name + ".jsonTyped"

        // 판정의 거부 — 본문을 인용하지 않는다.
        internal const val NOT_UTF8_JSON = "admin response body is not UTF-8 JSON text"
    }
}

/** 본문이 UTF-8 JSON 텍스트가 아니다 — 메시지는 상수다(본문을 인용하지 않는다). */
internal class NotUtf8JsonBody : IOException(AdminJsonBody.NOT_UTF8_JSON)

/**
 * 지나는 바이트를 그대로 내주며 판정하는 스트림(Java `AdminJsonBody.Utf8Only` 동형) — 첫 위반 바이트에서 [NotUtf8JsonBody] 를 던진다. 쥐는
 * 것은 상태 몇 칸뿐이다(버퍼 · 상한 없음). 이음 바이트의 범위는 RFC 3629 §4 의 표다 — E0 · ED · F0 · F4 뒤의 첫 이음 바이트만 좁다(겹침 ·
 * 서로게이트 · U+10FFFF 너머를 막는다). 끝(-1)에서 열이 덜 끝났으면 잘린 열이다.
 */
internal class Utf8JsonInput(
    private val input: InputStream,
) : InputStream() {
    // 판정한 바이트 수 — 맨 앞 BOM 을 볼 동안만 센다.
    private var judged = 0

    // 지금까지의 바이트가 BOM 의 앞부분과 같다.
    private var bomSoFar = true

    // 열린 열이 아직 받아야 할 이음 바이트 수와, 다음 이음 바이트가 들어야 할 범위.
    private var owed = 0
    private var low = 0x80
    private var high = 0xBF

    // JSON 공백(SP · HTAB · CR · LF — RFC 8259 §2)이 아닌 바이트를 보았다 — 끝까지 못 보면 값이 없는 본문이다.
    private var valued = false

    override fun read(): Int {
        val c = input.read()
        if (c < 0) ended() else judge(c)
        return c
    }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        val n = input.read(b, off, len)
        if (n < 0) {
            ended()
            return n
        }
        for (i in off until off + n) judge(b[i].toInt() and 0xFF)
        return n
    }

    override fun available(): Int = input.available()

    override fun close() {
        input.close()
    }

    private fun ended() {
        if (owed > 0) throw NotUtf8JsonBody() // 잘린 열
        if (!valued) throw NotUtf8JsonBody() // 0 바이트 · 공백뿐 — JSON 텍스트는 값 하나다(ws value ws)
    }

    private fun judge(c: Int) {
        if (c != SP && c != HTAB && c != CR && c != LF) valued = true
        if (judged < BOM.size) {
            if (c != BOM[judged]) bomSoFar = false
            judged++
            if (judged == BOM.size && bomSoFar) throw NotUtf8JsonBody() // 맨 앞 BOM
        }
        when {
            owed > 0 -> {
                if (c < low || c > high) throw NotUtf8JsonBody() // 이음 바이트가 아니다(0x00 도)
                owed--
                low = 0x80
                high = 0xBF
            }
            c == 0 || c in 0x80 until 0xC2 || c > 0xF4 -> throw NotUtf8JsonBody() // 0x00 · 홀로 선 이음 바이트 · 겹침 C0 · C1 · F5–FF
            c >= 0xC2 -> {
                owed =
                    when {
                        c < 0xE0 -> 1
                        c < 0xF0 -> 2
                        else -> 3
                    }
                low =
                    when (c) {
                        0xE0 -> 0xA0
                        0xF0 -> 0x90
                        else -> 0x80
                    }
                high =
                    when (c) {
                        0xED -> 0x9F
                        0xF4 -> 0x8F
                        else -> 0xBF
                    }
            }
        }
    }

    private companion object {
        val BOM = intArrayOf(0xEF, 0xBB, 0xBF)

        // JSON 공백 — RFC 8259 §2 의 ws 넷.
        const val SP = 0x20
        const val HTAB = 0x09
        const val CR = 0x0D
        const val LF = 0x0A
    }
}
