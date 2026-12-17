package io.github.xzawed.keycloak

import com.nimbusds.oauth2.sdk.http.HTTPRequest
import com.nimbusds.oauth2.sdk.http.HTTPRequestSender
import com.nimbusds.oauth2.sdk.http.HTTPResponse
import com.nimbusds.oauth2.sdk.http.ReadOnlyHTTPRequest
import io.github.xzawed.keycloak.admin.AdminEngine
import io.github.xzawed.keycloak.admin.TokenResponseGuard
import io.github.xzawed.keycloak.admin.UnusableTokenResponse
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.ext.ReaderInterceptor
import jakarta.ws.rs.ext.ReaderInterceptorContext
import org.apache.http.HttpResponse
import org.apache.http.client.methods.HttpRequestBase
import org.apache.http.client.methods.RequestBuilder
import org.apache.http.entity.ByteArrayEntity
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CoderResult
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.ZipException

/**
 * 토큰 엔드포인트(세 그랜트 — auth 레인과 admin 레인의 자기 토큰 부여)·introspection·logout 응답 본문의 크기 상한(바이트).
 *
 * ⚠️ 아홉 언어가 함께 움직이는 값이고 교차언어 가드가 이 리터럴을 읽는다 — 식(`1 shl 20`)이 아니라 맨 십진 리터럴로 두고 여기
 * 한 곳에만 선언한다(auth 레인의 [CappedResponseSender] 와 admin 레인의 `TokenResponseGuard` 가 함께 쓰고, admin 엔진이 자원 응답의
 * 오류 본문 상한으로 빌린다 — 성공 본문에는 걸지 않는다). Keycloak 26.6 기본
 * 설정(start-dev 로 실측)이 받아들이는 가장 긴 Bearer(65,459 바이트 — 한 바이트 더 길면 HTTP 431)의 16 배라 서버가 받아들이는
 * 토큰을 거부하지 않는다. JWKS 응답 상한(51,200)을 빌리지 말 것 — 큰 배포의 쓸 수 있는 토큰을 거부했다.
 */
internal const val TOKEN_RESPONSE_MAX_BYTES: Int = 1_048_576

/**
 * 응답의 **틀**에서 한 줄의 최대 바이트 — 상태 줄 · 헤더 줄 · 청크 크기 줄(확장 포함) · 트레일러 줄. auth 레인(토큰·introspection·logout·
 * JWKS — [BoundedTransport])과 admin 레인(RESTEasy 의 HttpCore — `AdminClient.buildTimeoutClient`)이 함께 건다. 넘으면 그 호출은 전송 실패다.
 *
 * 왜: 본문 상한은 본문만 센다. 짧은 청크 본문 뒤의 트레일러를 JDK 는 한도 없이 담았고(4 MiB 줄 → 호출 하나 51.5 MB, 한 줄 512 KiB →
 * 4.3 GB · 1.5 초 — 등록부 `jvm-chunked-trailers-unbounded` 의 kotlin 실측), HttpCore 는 줄·헤더 수의 기본 한도가 없다(-1) — 실측
 * `ResponseFramingBoundsTest`·`AdminResponseFramingTest`. Java `ResponseLimits.MAX_LINE_LENGTH` 와 같은 값이다(Kotlin 은 한 모듈이라
 * 공개 상수가 아니라 여기 한 번 둔다). Keycloak 26.6.4 의 가장 긴 응답 헤더 줄은 85 바이트였다(Java 실측).
 */
internal const val RESPONSE_MAX_LINE_LENGTH: Int = 8192

/** 응답 헤더 하나의 절(머리 또는 트레일러)에 들 수 있는 최대 필드 수 — [RESPONSE_MAX_LINE_LENGTH] 와 함께 건다(Java `ResponseLimits.MAX_HEADER_COUNT`). */
internal const val RESPONSE_MAX_HEADER_COUNT: Int = 100

/**
 * SDK 가 스스로 읽는 응답을 요청을 보낸 때부터 읽기 타임아웃 안에 다 읽지 못했다 — 그 실패([java.net.SocketTimeoutException], 읽기
 * 타임아웃과 같은 타입)의 메시지 머리. 뒤에 마감의 길이만 붙는다(응답을 인용하지 않는다). auth 레인([BoundedTransport])과 admin 레인
 * (`AdminEngine`)이 함께 쓴다 — Java 의 같은 메시지와 같다.
 */
internal const val RESPONSE_LATE: String = "Read timed out: the response was not fully read within "

/** 상한을 넘는 응답 — 메시지는 무엇이 상한을 넘었는지만 말한다(응답을 인용하지 않는다). */
internal class ResponseTooLargeException(
    what: String,
) : IOException("$what exceeds $TOKEN_RESPONSE_MAX_BYTES bytes")

/**
 * 끝까지 왔으나 미디어 타입이 application/json 인 200 의 본문을 쓸 수 없는 응답([CappedResponseSender] 의 strict · [unusableBody] — 이름이
 * 남은 까닭은 UTF-8 이 첫 판정이었기 때문이다) — 전송 실패가 아니다(그 레인의 인증 오류다, 등록부 token-response-class-divergent). 메시지는
 * 무엇이 왜 쓸 수 없는지만 말한다(응답을 인용하지 않는다). Java `CappedResponseSender.NotUtf8` 동형.
 */
internal class ResponseNotUtf8Exception(
    what: String,
    why: String = "is not valid UTF-8",
) : IOException("$what $why")

/**
 * [CappedResponseSender] 의 strict 응답 — 본문을 쓸 수 있는가([unusableBody])를 싣는다. 쓸 수 없는 본문의 error 는 세지 않는다
 * ([tokenError] — 200 이면 오류 응답이 아니고 그 밖의 상태면 코드가 없다). Java `CappedResponseSender.Judged` 동형.
 */
internal class JudgedResponse(
    status: Int,
    unusable: String?,
) : HTTPResponse(status) {
    val usable: Boolean = unusable == null

    /** 본문이 JSON 텍스트가 아니다([NOT_JSON_TEXT]) — 해석하지 않는다. */
    val notJson: Boolean = unusable == NOT_JSON_TEXT
}

/**
 * JSON 텍스트가 짝 없는 UTF-16 서로게이트의 `\\u` 이스케이프를 품는가 — 문자열 값이든 멤버 이름이든(RFC 8259 §8.2 의 문법은 싣지만 I-JSON
 * §2.1 은 금한다). 그 값은 어떤 UTF-8 로도 보낼 수 없다: 받아 둔 refresh token 을 다시 보내면 `?`(`%3F`)로 바뀌어 나갔다(등록부
 * token-response-class-residue 판정 Q2, 2026-11-11 실측). 엄격한 UTF-8 인 바이트를 그대로 훑는다 — 이스케이프는 ASCII 이고 여러 바이트
 * 글자의 바이트는 `"` 나 `\` 와 겹치지 않는다. 이스케이프된 역슬래시 뒤의 `u` 는 이스케이프가 아니다. 형식이 틀린 이스케이프는 여기서
 * 판정하지 않는다(파서가 거부한다). auth 레인과 admin 가드가 함께 쓴다. Java `CappedResponseSender.holdsUnpairedSurrogate` 동형.
 */
internal fun holdsUnpairedSurrogate(json: ByteArray): Boolean {
    var inString = false
    var i = 0
    while (i < json.size) {
        val b = json[i].toInt()
        if (!inString) {
            inString = b == '"'.code
        } else if (b == '"'.code) {
            inString = false
        } else if (b == '\\'.code && i + 1 < json.size) {
            if (json[i + 1].toInt() != 'u'.code) {
                i += 2 // 두 글자 이스케이프 — 이스케이프된 글자를 건너뛴다
                continue
            }
            val unit = hex4(json, i + 2)
            if (unit < 0) {
                i += 2 // 형식이 틀린 이스케이프 — 파서의 몫이다. 거기서 멈추면 뒤의 짝 없는 서로게이트를 못 본다(Grok 레그)
                continue
            }
            i += 5
            if (unit in 0xDC00..0xDFFF) return true // 앞에 높은 서로게이트가 없는 낮은 서로게이트
            if (unit in 0xD800..0xDBFF) {
                val low =
                    if (i + 2 < json.size && json[i + 1].toInt() == '\\'.code && json[i + 2].toInt() == 'u'.code) hex4(json, i + 3) else -1
                if (low !in 0xDC00..0xDFFF) return true
                i += 6
            }
        }
        i++
    }
    return false
}

/**
 * admin 가드([io.github.xzawed.keycloak.admin.TokenResponseGuard])의 200 토큰 본문 판정(200 이 아닌 2xx 는 [refuseUnlessOk] 가 먼저
 * 거부한다) — 통과한 바이트를 돌려주고, 아니면 [release] 로
 * 교환을 끊은 뒤 거부한다. [read] 는 상한+1 바이트까지 읽는다(넘치면 null — 다 읽지 않은 응답이라 전송 실패). 끝까지 온 응답을 쓸 수
 * 없는 자리는 [io.github.xzawed.keycloak.admin.UnusableTokenResponse] 다: 해제기(resteasy.allowGzip)가 풀지 못한 content-coding(잘린
 * gzip 의 EOFException 은 끊긴 연결과 가를 수 없어 그대로 전송 실패 — 등록부 판정 Q1) · 엄격한 UTF-8 아님 · 맨 앞 BOM([startsWithBom]) · 짝 없는 서로게이트 이스케이프
 * · 0x00(UTF-8 JSON 에는 없다 — BOM 없는 UTF-16 을 Jackson 이 짐작해 받아들였다) · 쓸 수 있는 access_token 없음([usable]). 같은 멤버
 * 이름을 두 번 쓴 객체는 [RepeatedNameTokenResponse] 다(묶음 r 계약 R1). 먼저 — 미디어 타입보다도 — **쓸 수 있는** 본문([cannotBeUsed]
 * 가 아니고 0x00 이 없다)이 null 도 "" 도 아닌 error 를 실었으면([namesOAuthError] — 문자열이 아니어도) 성공 상태의 OAuth 오류 응답이다
 * ([OAuthErrorTokenResponse] — 함께 실린 토큰은 쓰지 않는다, 코드는 문자열이고 [sent] 와 겹치지 않을 때만 싣는다 — 등록부
 * auth-2xx-error-code-divergent · token-response-residual-divergence A). 그 뒤 미디어 타입이 application/json 이 아니면([json] 이 거짓 —
 * 헤더가 없어도) 본문이 무엇이든 토큰이 아니다(묶음 q 계약 C-G · 묶음 r 계약 R3 · auth 레인 [tokenResponse] 의 순서: error ·
 * Content-Type · 쓸 수 없는 본문 · 토큰) — [release] 뒤 null 을 돌려주고 호출부가 [NotJsonTokenResponse] 를 던진다. 수정 전에는 UTF-8 ·
 * 서로게이트 · 0x00 판정이 미디어 타입보다 먼저였다(200 text/plain 의 UTF-8 아닌 본문이 「(unusable token response)」). ⚠️ 여기서 던지지 않는 까닭: 가드의
 * 필터에서 미디어 타입 없는 200 은 늘 이 null 이라, 던지는 호출 뒤에는 JaCoCo 프로브가 없어 그 갈래가 단위 미도달로 잡혔다
 * (`integration-coverage.mjs unit kotlin` DRIFT — 실측 2026-12-04).
 * ⚠️ 가드의 파일이 아니라 여기 있는 까닭: 그 파일은 통합 전용 경계 커버리지의 경계 파일이고 이 거부 갈래들은 실 Keycloak 이 닿지 않는다
 * (2026-11-11 — 가드에 두자 bodies 78.7% 로 하한 79.2 아래였다). Java 는 가드 파일이 경계 밖이라 그 자리에 있다.
 */
internal fun judgedTokenBody(
    status: Int,
    read: () -> ByteArray?,
    usable: (ByteArray) -> Boolean,
    sent: List<String>,
    json: Boolean,
    release: () -> Unit,
): ByteArrayInputStream? {
    val body =
        try {
            read()
        } catch (corrupt: ZipException) {
            release()
            throw UnusableTokenResponse(status, TokenResponseGuard.UNDECODABLE, null)
        }
    if (body == null) {
        release()
        throw ResponseTooLargeException("token response")
    }
    // 쓸 수 있는 본문(묶음 r 계약 — 0x00 이 없고 쓸 수 없는 본문 [cannotBeUsed] 이 아니다)의 error 만 센다 — Content-Type 보다 먼저다(R3 (1)).
    // 0x00 판정이 먼저다 — 그 뒤의 파서는 UTF-8 로만 읽는다(인코딩을 짐작하지 않는다 — [usableText]). 코드는 UTF-8 글에서 읽는다.
    if (!holdsNul(body) && namesOAuthError(body) && !cannotBeUsed(body)) {
        release()
        throw OAuthErrorTokenResponse(status, OAuthErrorCode.carried(oauthErrorValue(String(body, Charsets.UTF_8)), sent))
    }
    if (!json) {
        release()
        return null
    }
    // 미디어 타입 뒤의 판정(R3 (3)) — 순서가 정해져 있다: UTF-8 → 맨 앞 BOM(JSON 이 아닌 본문과 같은 거부 — 묶음 s 계약 N2) → 0x00 →
    // 짝 없는 서로게이트 → 이름 반복 → id_token 의 상한(묶음 s 계약 E1) → 쓸 수 있는 access_token. ⚠️ bdddb41d 까지는 서로게이트가 0x00
    // 보다 먼저였다(계약의 순서와 어긋남 — `AdminGrantRepeatedMemberNameTest` 의 nul order 칸)
    val refused: IOException? =
        when {
            !isUtf8(body) -> UnusableTokenResponse(status, TokenResponseGuard.NOT_UTF8, null)
            startsWithBom(body) -> UnusableTokenResponse(status, TokenResponseGuard.REJECTED, null)
            holdsNul(body) -> UnusableTokenResponse(status, TokenResponseGuard.REJECTED, null)
            holdsUnpairedSurrogate(body) -> UnusableTokenResponse(status, TokenResponseGuard.UNPAIRED_SURROGATE, null)
            bindingNamesAMemberTwice(body) -> RepeatedNameTokenResponse()
            bindingCarriesOverCapIdToken(body) -> IdTokenTooLargeTokenResponse()
            !usable(body) -> UnusableTokenResponse(status, TokenResponseGuard.REJECTED, null)
            else -> null
        }
    if (refused != null) {
        release()
        throw refused
    }
    return ByteArrayInputStream(body)
}

// 0x00 바이트를 품는가 — UTF-8 JSON 에는 없다(BOM 없는 UTF-16 을 Jackson 이 짐작해 받아들였다). UTF-8 에서 U+0000 은 0x00 뿐이다.
internal fun holdsNul(body: ByteArray): Boolean = body.any { it.toInt() == 0 }

/**
 * 해제기 바깥의 판정 — resteasy.allowGzip 의 GZIPDecodingInterceptor 는 스트림을 감쌀 때 gzip 머리를 읽어, 거기서 난 [ZipException](gzip 이
 * 아님 · 지원하지 않는 압축 방법 · 머리 CRC)은 가장 안쪽 판정([TokenResponseGuard.aroundReadFrom])에 닿지 않고 전송 실패로 나갔다(JVM 실행
 * 레그 실측 2026-11-11, main 부터 — 본문 · 꼬리의 손상은 안쪽이 이미 거부한다). 끝까지 온 본문을 풀지 못한 것이라 같은 거부다(등록부 판정
 * Q1). 잘린 머리의 EOFException 은 끊긴 연결과 가를 수 없어 그대로다. 표시가 없는 엔티티는 건드리지 않는다. 거부 전에 그 교환을 읽지 않고
 * 끊고 스트림을 닫는다(가드의 release 와 같다 — 닫기만 하면 HttpCore 가 나머지를 EOF 까지 비운다). Java `TokenResponseGuard.CodingGuard`
 * 동형 — 가드의 파일이 아니라 여기 있는 까닭은 [judgedTokenBody] 와 같다.
 */
internal class TokenCodingGuard : ReaderInterceptor {
    override fun aroundReadFrom(context: ReaderInterceptorContext): Any? {
        if (context.getProperty(TokenResponseGuard.JUDGE_ENTITY) != true) return context.proceed()
        try {
            return context.proceed()
        } catch (corrupt: ZipException) {
            (context.getProperty(AdminEngine.EXCHANGE) as? AdminEngine.Exchange)?.cut()
            try {
                context.inputStream?.close()
            } catch (releaseFault: IOException) {
                // 버린다 — 결과는 거부다(메시지는 응답 바이트를 인용할 수 있다)
            }
            throw UnusableTokenResponse(context.getProperty(TokenResponseGuard.STATUS) as? Int ?: 0, TokenResponseGuard.UNDECODABLE, null)
        }
    }

    internal companion object {
        // 해제기(GZIPDecodingInterceptor · Priorities.ENTITY_CODER)보다 바깥이다.
        internal const val PRIORITY = Priorities.ENTITY_CODER - 1
    }
}

// [at] 의 16진 넷(대소문자 무관)의 값, 아니면 -1.
private fun hex4(
    json: ByteArray,
    at: Int,
): Int {
    if (at + 4 > json.size) return -1
    var value = 0
    for (k in at until at + 4) {
        val digit = Character.digit(json[k].toInt(), 16)
        if (digit < 0) return -1
        value = value shl 4 or digit
    }
    return value
}

/**
 * 엄격한 UTF-8 인가 — 잘못된 바이트(끝에서 잘린 열 · 겹침 꼴 · 서로게이트 포함)를 대체하지 않고 보고하는 디코더로 잰다. 입력의 끝을 알리고
 * 디코딩하므로 잘린 마지막 열도 여기서 보고된다(UTF-8 디코더는 비울 상태가 없다). 디코딩한 글자는 버린다(고정 4 KiB 버퍼 — 본문만 한 글자
 * 배열을 따로 잡지 않는다). BOM 은 UTF-8 의 유효한 바이트다(지금처럼 파서가 판정한다). Java `CappedResponseSender.isUtf8` 동형.
 * ASCII 뿐인 본문(토큰 응답은 대개 그렇다)은 디코더도 버퍼도 잡지 않고 참이다 — admin 가드가 판정마다 8 KiB 를 더 잡자 작은 토큰
 * 응답 하나의 할당이 63,104 → 71,080 바이트로 한도(64 KiB · `TokenResponseGuardTest`)를 넘었다(실측).
 */
internal fun isUtf8(body: ByteArray): Boolean {
    if (body.all { it >= 0 }) return true
    val decoder =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
    val input = ByteBuffer.wrap(body)
    val out = CharBuffer.allocate(4096)
    var result: CoderResult
    do {
        out.clear() // 넘침 — 디코딩한 글자는 쓰지 않는다
        result = decoder.decode(input, out, true)
    } while (result.isOverflow)
    return !result.isError
}

/**
 * [input] 을 상한까지만 읽는다 — 넘침을 알아챌 한 바이트까지(상한+1) 읽어 넘치면 null, 아니면 읽은 바이트. `readNBytes(int)` 는
 * 남은 길이 너머를 요청하지 않고 JDK 기본 조각(17: 8 KiB · 21: 16 KiB)으로 **읽은 만큼만** 할당한다 — 작은 본문은 작은 배열이고,
 * 넘치는 본문도 상한의 약 두 배(읽은 조각 + 그것을 이은 배열)다. 상한만 한 버퍼를 미리 잡지 않는다(그러면 요청 하나하나가 상한을
 * 할당한다).
 */
internal fun readWithinCap(input: InputStream): ByteArray? {
    val body = input.readNBytes(TOKEN_RESPONSE_MAX_BYTES + 1)
    return if (body.size > TOKEN_RESPONSE_MAX_BYTES) null else body
}

/**
 * 길이가 있는 읽기가 돌려준 [n] — 0 이면(InputStream 계약 위반) [onStall] 뒤 [message] 로 거부한다. 그 앞에서 `readNBytes` 는 조각을
 * 새로 할당하며 끝없이 돌았다(등록부 `jvm-admin-token-guard-residuals` (2)). 판정을 여기 둔다 — admin 의 [readWithinCap] 감싸개는 통합
 * 전용 경계 파일에 있고 실 Keycloak 은 0 을 돌려주지 않는다(그 줄은 통합 커버리지 하한을 내린다 — `scripts/integration-coverage.mjs` 머리).
 */
internal fun progressed(
    n: Int,
    message: String,
    onStall: () -> Unit,
): Int {
    if (n != 0) return n
    onStall()
    throw IOException(message)
}

/**
 * Nimbus `HTTPRequest.send()` 와 같은 일을 하되 응답 본문을 [TOKEN_RESPONSE_MAX_BYTES] 까지만 읽는 송신기 — auth 레인의 logout 요청은
 * `HTTPRequest.send(HTTPRequestSender)` 로, 토큰(세 그랜트)·introspection 요청은 판정([JudgedResponse])을 잃지 않게 [send] 를 바로 부른다.
 *
 * 왜: Nimbus 의 `send()` 는 본문을 readLine 고리로 끝까지 담는다(크기 설정이 없다) — 쓸 수 있는 토큰 뒤에 JSON 공백 32 MiB 를 붙인
 * 응답을 다섯 레인이 받아들였고 호출 하나가 약 230 MiB 를 할당했다(실측 — `TokenResponseCapTest`). 오류 상태의 본문도 같은 고리였다.
 *
 * 운송은 [BoundedTransport] 다 — JDK 의 HttpURLConnection 은 트레일러에 한도가 없었고 상한을 넘은 청크 본문을 닫으며 쌓인 바이트를
 * 제곱 비용으로 풀었다(그 객체 설명). 요청은 Nimbus 가 이 요청으로 HttpURLConnection 에 실었을 그대로 만든다([toApache]): 메서드·URL·
 * 헤더 표(제한 헤더는 HttpURLConnection 처럼 버린다)·POST/PUT 의 Content-Type 과 본문(플랫폼 기본 문자셋 — Nimbus 의
 * `OutputStreamWriter` 와 같다)·연결/읽기 타임아웃. ⚠️ `send(sender)` 가 넘기는 것은 그 요청 자신이다 — `ReadOnlyHTTPRequest` 인터페이스에는
 * TLS 설정이 없어 요청으로 되돌려 읽는다. TLS 근원은 이 요청의 소켓 팩토리와 검증기이고, 없으면 Nimbus 의 기본값이다
 * (`HTTPRequest.getDefaultSSLSocketFactory()` — Nimbus 가 클래스 초기화 때 잡아 둔 값, 오늘 그대로). ⚠️ 리다이렉트는 요청의 플래그와
 * 무관하게 따르지 않는다 — 모든 호출부가 [AuthClient.applyTimeouts] 로 끄는 값이고(SSRF 하드닝), 이 송신은 그것을 따르는 길을 아예 두지
 * 않는다. 요청의 프록시(`HTTPRequest.setProxy`)는 보지 않는다 — SDK 가 설정하지 않는 값이고, 시스템 프록시(`http(s).proxyHost`)는 따른다.
 *
 * 상한 안의 본문은 Nimbus 와 같은 문자열로 만든다(아래 `asNimbusReadsIt`) — 파서가 받는 입력이 지금과 같다. 그 본문은 EOF 까지 읽으므로
 * 연결은 운송의 풀로 돌아가 다음 호출이 다시 쓴다(HttpURLConnection 의 keep-alive 처럼). 상한을 넘으면 나머지를 읽지 않고 **그 연결을 끊은
 * 뒤**(풀에 돌려주지 않는다 — 평문은 그 자리에서 끝나고, HTTPS 는 JSSE 가 닫으며 이미 도착한 바이트를 버린다) [ResponseTooLargeException] 을
 * 던지고, 호출부가 그 레인의 KeycloakTransportException 으로 바꾼다. SDK 가 요청하고 쥐는 것은 상한+1 바이트까지다([readWithinCap]).
 * 운송은 내용 코딩을 요청하지도 풀지도 않으므로 센 바이트가 받은 바이트다. 그 본문을 읽는 동안 연결에서 받는 틀(청크 머리·트레일러
 * 포함)은 상한의 8 배까지다(`BoundedTransport.wireBounded`).
 *
 * [strict] 이면 본문을 **쓸 수 있는가**를 판정한다([unusableBody] — UTF-8 이 아니다 · JSON 텍스트가 아니다 · 짝 없는 서로게이트의
 * 이스케이프 · 같은 멤버 이름을 두 번 쓴 객체). 미디어 타입이 application/json 인 200 의 쓸 수 없는 본문은 [ResponseNotUtf8Exception](끝까지
 * 온 응답을 쓸 수 없다 — 호출부가 그 레인의 인증 오류로 바꾼다 — JSON 텍스트가 아닌 본문만은 JSON 이 아닌 본문과 같은 거부다)이고, 그
 * 밖의 응답은 판정을 실은 [JudgedResponse] 다 — 다른 미디어 타입의 200 은 [tokenResponse]
 * · [introspectionResponse] 가 Content-Type 으로 거부하고(본문이 무엇이든 — 묶음 r 계약 R3), 오류 상태의 쓸 수 없는 본문은 코드를 싣지
 * 않는다(R2 — 판정은 상태가 한다, 사유 문구는 지금처럼 읽는다). 토큰(세 그랜트)·introspection 이 그렇다 — 그 200 본문은 JSON 이고 RFC
 * 8259 §8.1 은 UTF-8 이다. ⚠️ Nimbus 와 같은 디코딩(`asNimbusReadsIt`)은 잘못된 바이트를 U+FFFD 로 바꿔 **받아들였다** — IdP 가 내지 않은
 * 토큰·바뀐 클레임이 성공으로 나갔다(실측 — `TokenResponseClassTest`). 이름을 두 번 쓴 본문은 json-smart 가 마지막 값을 써 받아들였고, 그
 * 400 은 마지막 error 를 코드로 실었다(main aa0a5339 — `RepeatedMemberNameTest`). 200 이 아닌 2xx 도 오류 상태라 같은 본문의 400 과 같은
 * 판정이다(등록부 token-response-residual-divergence C). 선언된 charset 도 보지 않는다(RFC 8259 §11). logout 은 본문을 쓰지 않으므로
 * strict 가 아니다. 유효한 UTF-8 은 지금과 같은 문자열이다.
 */
internal class CappedResponseSender(
    private val what: String,
    private val strict: Boolean = false,
) : HTTPRequestSender {
    // ⚠️ 돌려주는 타입이 HTTPResponse 다(인터페이스의 ReadOnlyHTTPResponse 보다 좁다) — [strict] 의 판정([JudgedResponse])은 이 응답 자신에
    // 실려 있어, Nimbus 의 `HTTPRequest.send(HTTPRequestSender)`(응답을 새 HTTPResponse 에 옮긴다)를 지나면 잃는다. 판정을 쓰는 호출부는
    // `sender.send(request)` 로 바로 부른다.
    override fun send(httpRequest: ReadOnlyHTTPRequest): HTTPResponse {
        val request = httpRequest as HTTPRequest
        val tls = request.sslSocketFactory ?: HTTPRequest.getDefaultSSLSocketFactory()
        val verifier = request.hostnameVerifier ?: HTTPRequest.getDefaultHostnameVerifier()
        return BoundedTransport.exchange(
            toApache(request),
            tls,
            verifier,
            request.connectTimeout,
            request.readTimeout,
            TOKEN_RESPONSE_MAX_BYTES,
        ) { head, body -> toNimbus(head, body) }
    }

    private fun toNimbus(
        head: HttpResponse,
        body: InputStream,
    ): HTTPResponse {
        val bytes = readWithinCap(body) ?: throw ResponseTooLargeException(what)
        val status = head.statusLine.statusCode
        val text = asNimbusReadsIt(bytes)
        val unusable = if (strict) unusableBody(bytes, text) else null
        val response = if (strict) JudgedResponse(status, unusable) else HTTPResponse(status)
        response.statusMessage = head.statusLine.reasonPhrase
        for ((name, values) in BoundedTransport.grouped(head)) response.setHeader(name, *values.toTypedArray())
        // JSON 텍스트가 아닌 본문([NOT_JSON_TEXT])은 여기서 거부하지 않는다 — [tokenResponse] · [introspectionResponse] 가 JSON 이 아닌 본문과
        // 같은 거부로 보낸다
        if (unusable != null &&
            unusable != NOT_JSON_TEXT &&
            status == HTTPResponse.SC_OK &&
            isJsonMediaType(contentTypeOf(response))
        ) {
            throw ResponseNotUtf8Exception(what, unusable)
        }
        if (text.isNotEmpty()) response.body = text
        return response
    }

    private companion object {
        // Nimbus 가 본문을 쓰는 메서드(`toHttpURLConnection` 의 `setDoOutput(true)`) — 나머지는 본문 없이 보낸다.
        val WITH_BODY: Set<HTTPRequest.Method> = setOf(HTTPRequest.Method.POST, HTTPRequest.Method.PUT)

        // Nimbus `send()` 가 본문을 만드는 방식 그대로 — UTF-8 로 줄 단위로 읽어 줄마다 플랫폼 줄 구분자를 붙인다(마지막 줄 뒤에도).
        // 상한 안의 본문은 파서에 예전과 같은 문자열로 간다(`CappedResponseSenderTest` 가 Nimbus 의 `send()` 와 대조한다).
        fun asNimbusReadsIt(body: ByteArray): String {
            val reader = BufferedReader(InputStreamReader(ByteArrayInputStream(body), StandardCharsets.UTF_8))
            val separator = System.getProperty("line.separator")
            val text = StringBuilder()
            while (true) {
                val line = reader.readLine() ?: break
                text.append(line).append(separator)
            }
            return text.toString()
        }

        // Nimbus `toHttpURLConnection()` 이 HttpURLConnection 에 싣는 그대로의 요청. 본문을 싣는 메서드는 본문이 없어도 본문을 싣는 요청이다 —
        // HttpURLConnection 처럼 `Content-Length: 0`(빈 엔티티). ⚠️ 본문을 싣는 요청에 Content-Type 이 없을 때 HttpURLConnection 이 덧붙이는
        // `application/x-www-form-urlencoded` 는 따라하지 않는다 — SDK 의 요청은 모두 그것을 단다. HttpClient 의 RequestBuilder 가 그 클래스의
        // 요청(본문 있음·없음)을 만든다 — SDK 는 요청 하위 클래스를 따로 두지 않는다.
        fun toApache(request: HTTPRequest): HttpRequestBase {
            val withBody = request.method in WITH_BODY
            val builder = RequestBuilder.create(request.method.name).setUri(URI.create(request.url.toString()))
            if (withBody) builder.entity = ByteArrayEntity(request.body?.toByteArray(Charset.defaultCharset()) ?: ByteArray(0))
            val out = builder.build() as HttpRequestBase
            BoundedTransport.addHeaders(out, request.headerMap)
            if (withBody) {
                // Nimbus 의 setRequestProperty — 표의 값을 대신한다
                request.entityContentType?.let { out.setHeader("Content-Type", it.toString()) }
            }
            BoundedTransport.addJdkDefaults(out, request.url)
            return out
        }
    }
}
