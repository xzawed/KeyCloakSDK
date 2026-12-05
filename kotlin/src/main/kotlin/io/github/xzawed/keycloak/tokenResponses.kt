package io.github.xzawed.keycloak

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonToken
import com.nimbusds.oauth2.sdk.ErrorObject
import com.nimbusds.oauth2.sdk.ParseException
import com.nimbusds.oauth2.sdk.TokenErrorResponse
import com.nimbusds.oauth2.sdk.TokenIntrospectionErrorResponse
import com.nimbusds.oauth2.sdk.TokenIntrospectionResponse
import com.nimbusds.oauth2.sdk.TokenResponse
import com.nimbusds.oauth2.sdk.http.HTTPResponse
import com.nimbusds.oauth2.sdk.util.JSONObjectUtils
import com.nimbusds.oauth2.sdk.util.JSONUtils
import com.nimbusds.openid.connect.sdk.OIDCTokenResponseParser
import jakarta.ws.rs.client.ClientResponseContext
import jakarta.ws.rs.core.Response
import org.jboss.resteasy.client.jaxrs.internal.ClientResponse
import java.io.IOException
import java.io.InputStream
import java.util.Base64

// tokenResponses.kt — 성공 상태의 OAuth error(등록부 auth-2xx-error-code-divergent · token-response-residual-divergence A · Java
// `TokenResponses` · `TokenResponseGuard` 동형). 성공 상태의 본문이 JSON 객체이고 그 `error` 가 있고 null 도 "" 도 아니면 — 문자열이
// 아니어도(숫자 · 객체 · 배열 · 불리언) — 그 응답은 **오류 응답**이다: 400 이 같은 본문을 실었을 때와 같은 길로 보낸다(같은 타입 · 같은
// 메시지 꼴 · 같은 코드 판정 [OAuthErrorCode] — 문자열이 아닌 error 는 코드가 아니다). 수정 전에는 그 본문의 나머지를 썼다 —
// access_token 이 있으면 토큰을 돌려주고(공급자는 캐시했다) admin 요청을 보냈고, active 가 참이면 활성으로 읽었다(실측 —
// `TokenResponseClassTest` · 문자열이 아닌 error 는 그 뒤에도 그랬다). null 이거나 비었으면 error 가 없는 것과 같다. admin 가드의 200 이
// 아닌 2xx([refuseUnlessOk])도 여기 있다. ⚠️ auth.kt · admin/ 에 두지 않는 까닭: 그 파일들은 통합 실행으로 재는 경계 파일이고
// (scripts/integration-coverage.json) 이 갈래는 실 Keycloak 이 닿지 않는다 — 여기 두면 단위 게이트(Kover)가 잰다.

// 200 토큰 응답의 미디어 타입이 application/json 이 아닐 때 메시지의 끝 — 받은 값은 싣지 않는다.
internal const val NOT_JSON_TOKEN_RESPONSE = "token response Content-Type is not application/json"

private const val JSON_MEDIA_TYPE = "application/json"

// 200 토큰 응답의 id_token 이 받는 토큰의 길이 상한을 넘을 때 메시지의 끝([overCapIdToken] · [bindingCarriesOverCapIdToken]) — 값은
// 싣지 않는다.
internal const val ID_TOKEN_TOO_LARGE = "token response id_token exceeds $JWT_MAX_BYTES bytes"

// client_credentials · refresh · 코드 교환(oidc — id_token 을 보존하는 파서)의 응답. [tokenError] 가 오류 응답을 가르고, 그 밖의 200 은
// 미디어 타입이 application/json 일 때만 읽는다([isJsonMediaType] — 아니면 "<failureMessage>: [NOT_JSON_TOKEN_RESPONSE]", 코드 없음).
// 그다음 id_token 의 상한([overCapIdToken] — 넘으면 "<failureMessage>: [ID_TOKEN_TOO_LARGE]", 코드 없음)이고 그 뒤에 파서가 읽는다.
internal fun tokenResponse(
    response: HTTPResponse,
    oidc: Boolean,
    failureMessage: String,
): TokenResponse {
    tokenError(response)?.let { return TokenErrorResponse(it) }
    if (!isJsonMediaType(contentTypeOf(response))) {
        throw KeycloakAuthException("$failureMessage: $NOT_JSON_TOKEN_RESPONSE")
    }
    refuseNotJsonText(response)
    if (overCapIdToken(response.body)) throw KeycloakAuthException("$failureMessage: $ID_TOKEN_TOO_LARGE")
    return if (oidc) OIDCTokenResponseParser.parse(response) else TokenResponse.parse(response)
}

/**
 * 묶음 s 계약 E1(등록부 exchange-id-token-preparsed) — 200 토큰 응답(auth 레인 — Nimbus 가 읽을 그 문자열 [text])의 id_token 이 JSON
 * 문자열이고 그 UTF-8 바이트가 받는 토큰의 길이 상한([JWT_MAX_BYTES] — 검증기와 같은 `>`)을 넘는가. 모든 그랜트 · 토큰 공급자에서, 기대
 * nonce 가 있든 없든 — 쓸 수 없는 본문 · error · Content-Type 뒤, 토큰을 해석하는 무엇보다 앞이다. 본문은 json-smart 로 읽을 뿐 id_token 을
 * base64 로 풀지 않는다. 없거나 null 이거나 문자열이 아니면 false(이 규칙이 아니다) — JSON 객체가 아닌 본문(빈 본문은 null)도 false 이고
 * 다음 파서가 거부한다. ⚠️ 수정 전에는 `OIDCTokenResponseParser` 가 코드 교환의 id_token 을 검증기의 상한보다 먼저 풀었고(X2 는
 * 「Malformed auth response」 였다), client_credentials · refresh 는 상한을 넘는 id_token 을 실은 응답의 토큰을 돌려줬다(실측 —
 * `IdTokenCapTest`). Java `TokenResponses.refuseOverCapIdToken` 동형.
 */
internal fun overCapIdToken(text: String?): Boolean {
    if (text == null) return false
    val idToken =
        try {
            JSONObjectUtils.parse(text)["id_token"]
        } catch (notAJsonObject: ParseException) {
            return false // 그 메시지는 본문을 인용할 수 있다 — 버린다
        }
    return idToken is String && idToken.toByteArray(Charsets.UTF_8).size > JWT_MAX_BYTES
}

/**
 * admin 그랜트 본문([judgedTokenBody] — 결합 Jackson 이 읽을 바이트)의 E1 — 최상위가 JSON 객체이고 그 id_token 이 JSON 문자열이며 그
 * 값의 UTF-8 바이트가 [JWT_MAX_BYTES] 를 넘는다. 결합(AccessTokenResponse)은 그 문자열을 쥐고 TokenManager 는 보지 않는다 — 수정 전에는
 * 그 응답의 토큰으로 admin 요청이 나갔다(실측 — `AdminGrantRepeatedMemberNameTest`). 값을 base64 로 풀지 않는다. 없거나 null 이거나
 * 문자열이 아니면 false, 형식이 틀리면 false — 결합이 거부한다. 이름 반복은 가드가 먼저 거부하므로 첫 id_token 이 유일하다. 스트리밍
 * 파서다(결합 · 자체 ObjectMapper 가 없다). Java `TokenResponseGuard.carriesOverCapIdToken` 동형.
 */
internal fun bindingCarriesOverCapIdToken(body: ByteArray): Boolean {
    try {
        OAUTH_ERROR_JSON.createParser(body).use { p ->
            if (p.nextToken() != JsonToken.START_OBJECT) return false
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                val idToken = p.currentName() == "id_token"
                val value = p.nextToken()
                if (idToken && value == JsonToken.VALUE_STRING) return p.text.toByteArray(Charsets.UTF_8).size > JWT_MAX_BYTES
                p.skipChildren()
            }
            return false
        }
    } catch (malformed: IOException) {
        return false // 파서 메시지는 본문을 인용할 수 있다 — 버린다(결합이 같은 본문을 거부한다)
    }
}

// 토큰 엔드포인트의 응답이 오류 응답이면 그 ErrorObject, 아니면 null — 본문은 **Content-Type 과 무관하게** JSON 객체로 읽는다(헤더가
// 없어도). 200 이 아닌 상태는 언제나 오류 응답이고, 본문이 JSON 객체면 그 error · 설명이 실린다(코드 판정은 호출부의
// [OAuthErrorCode.carried]). 200 은 그 error 가 있고 null 도 "" 도 아닐 때만 오류 응답이다. ⚠️ Nimbus 의
// `ErrorObject.parse(HTTPResponse)` 는 application/json 이 아닌 본문을 읽지 않고 코드 없는 오류를 만든다 — text/plain · 헤더 없는
// 400 · 201 · 503 과 200 의 invalid_grant 가 코드 칸에 실리지 않았다(실측 main 9b1b097d — `TokenContentTypeTest`). 그래서 본문을 직접
// 읽고 Nimbus 가 하는 일(`ErrorObject.parse(JSONObject)` 에 상태를 단다)을 한다. JSON 객체가 아닌 본문 · 빈 본문(송신기가 null 로
// 둔다)은 Nimbus 와 같이 코드도 설명도 없는 그 상태의 오류다. 파서 예외는 버린다 — 그 메시지는 응답을 인용할 수 있다. Java
// `TokenResponses.tokenError` 동형.
internal fun tokenError(response: HTTPResponse): ErrorObject? {
    val status = response.statusCode
    // 쓸 수 없는 본문([unusableBody] — 묶음 r 계약)의 error 는 세지 않는다: 200 이면 오류 응답이 아니고(다음은 미디어 타입의 거부다 —
    // application/json 이면 송신이 이미 거부했다, JSON 텍스트가 아닌 본문만은 [refuseNotJsonText]), 그 밖의 상태면 코드가 없다(판정 · 계급은
    // 상태가 정한다, 설명은 지금처럼 — JSON 텍스트가 아닌 본문은 설명도 없다)
    val usable = (response as? JudgedResponse)?.usable ?: true
    if (status == HTTPResponse.SC_OK && !usable) return null
    val withoutBody = if (status == HTTPResponse.SC_OK) null else ErrorObject(null, null, status)
    val text = response.body ?: return withoutBody
    // JSON 텍스트가 아닌 본문(맨 앞 BOM · 0x00)은 JSON 이 아닌 본문과 같다 — json-smart 가 값 뒤의 0x00 을 받아들여도 읽지 않는다
    if (notJsonText(response)) return withoutBody
    val body =
        try {
            JSONObjectUtils.parse(text)
        } catch (notAJsonObject: ParseException) {
            return withoutBody
        }
    if (status == HTTPResponse.SC_OK && !namesError(body)) return null
    val parsed = ErrorObject.parse(body)
    return ErrorObject(if (usable) parsed.code else null, parsed.description, status, parsed.uri, parsed.customParams)
}

// 200 토큰 · introspection 응답의 본문이 이름을 두 번 쓸 때 메시지의 끝(앞에 「token response 」 · 「introspection response 」).
internal const val REPEATED_NAME = "names a member more than once"

/**
 * auth 레인의 본문이 JSON 텍스트가 아닌 까닭([unusableBody] — 맨 앞 BOM · 0x00 바이트 [holdsNul]). 메시지에 쓰지 않는다: 200
 * application/json 이면 JSON 이 아닌 본문과 같은 거부(그 레인의 「Malformed … response」)이고, 그 밖의 상태는 JSON 이 아닌 본문처럼 코드도
 * 설명도 없다([tokenError]). ⚠️ json-smart 는 값 뒤의 0x00 을 받아들였다 — 그 200 의 토큰 · active=true 를 썼고 그 400 은 코드를 실었다
 * (3058c486 실측 — `RepeatedMemberNameTest` 의 nul 칸). Java `CappedResponseSender.NOT_JSON_TEXT` 동형.
 */
internal const val NOT_JSON_TEXT = "is not JSON text"

/**
 * auth 레인의 본문을 쓸 수 없는 까닭(메시지의 끝 — 본문을 인용하지 않는다), 쓸 수 있으면 null(묶음 r 계약). 순서가 정해져 있다 — 둘에
 * 걸리면 앞의 것이다: UTF-8 이 아니다 → JSON 텍스트가 아니다([NOT_JSON_TEXT] — 맨 앞 BOM [startsWithBom] · 0x00 바이트 [holdsNul]) → 짝
 * 없는 서로게이트의 이스케이프([holdsUnpairedSurrogate]) → 같은 멤버 이름을 두 번 쓴 객체([namesAMemberTwice] — [text] 는 Nimbus 가
 * 해석할 바로 그 문자열이다). Java `CappedResponseSender.unusable` 동형.
 */
internal fun unusableBody(
    body: ByteArray,
    text: String,
): String? =
    when {
        !isUtf8(body) -> "is not valid UTF-8"
        startsWithBom(body) || holdsNul(body) -> NOT_JSON_TEXT
        holdsUnpairedSurrogate(body) -> "holds an unpaired surrogate escape"
        namesAMemberTwice(text) -> REPEATED_NAME
        else -> null
    }

/**
 * JSON 텍스트의 어느 객체가 — 어느 깊이에서든, 배열 안도 — 같은 멤버 이름을 두 번 쓰는가(auth 레인 — Nimbus 의 json-smart 가 읽는
 * 이름으로). 이름은 JSON 이스케이프를 푼 뒤 비교한다(RFC 7493 §2.3). 서로 다른 객체의 같은 이름은 반복이 아니다.
 *
 * Nimbus 의 파서(`JSONUtils.parseJSON` — json-smart, 같은 이름은 마지막 값을 쓴다)가 해석하는 텍스트만 판정한다 — 해석되지 않으면
 * 거짓이다(그 본문은 이 판정의 몫이 아니다 — 지금처럼 해석이 거부한다). 판정은 해석된 텍스트를 훑는 토크나이저다: 열린 객체의 쌓임을
 * 알고, 뒤에 (공백을 건너) `:` 가 오는 문자열이 이름이다 — 가장 안쪽의 열린 객체의 이름 집합에 넣는다(배열은 이름을 갖지 않고, 배열
 * 안의 객체는 제 집합을 연다). ⚠️ 맵으로 해석한 뒤 보지 않는다 — 맵은 이미 하나로 접혔다. 정규식도 아니다 — 문자열 안의
 * `"x":1,"x":2` 는 멤버가 아니다. ⚠️ 이스케이프를 품은 이름은 **json-smart 가** 푼다(그 이름을 홀로 해석한다) — RFC 8259 의 규칙으로
 * 풀면 틀린다: json-smart 는 모르는 이스케이프(대문자 U · z 등)를 그 글자째 버리고 x 뒤의 16진 둘을 받는다(실측 json-smart 2.6.0 ·
 * Nimbus 11.39). Java `TokenResponses.namesAMemberTwice` 동형.
 */
internal fun namesAMemberTwice(text: String): Boolean {
    try {
        JSONUtils.parseJSON(text)
        val objects = mutableListOf<MutableSet<String>>()
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '{' -> objects += HashSet<String>()
                '}' -> objects.removeAt(objects.lastIndex)
                '"' -> {
                    val end = closingQuote(text, i + 1)
                    if (colonAfter(text, end + 1) && !objects.last().add(smartName(text.substring(i + 1, end)))) return true
                    i = end
                }
            }
            i++
        }
        return false
    } catch (notJson: ParseException) {
        return false // 그 메시지는 본문을 인용할 수 있다 — 버린다
    }
}

// 여는 따옴표 뒤 [from] 에서 시작한 문자열의 닫는 따옴표 자리 — 역슬래시는 다음 한 글자와 함께 건너뛴다(해석된 텍스트다).
private fun closingQuote(
    text: String,
    from: Int,
): Int {
    var i = from
    while (text[i] != '"') i += if (text[i] == '\\') 2 else 1
    return i
}

// [from] 부터 공백(json-smart 가 건너뛰는 0x20 이하)을 건너 `:` 가 오는가 — 해석된 텍스트에서 그런 문자열은 이름뿐이다.
private fun colonAfter(
    text: String,
    from: Int,
): Boolean {
    var i = from
    while (i < text.length && text[i] <= ' ') i++
    return i < text.length && text[i] == ':'
}

// 따옴표 안의 이름 그대로를 해석기가 읽는 이름으로 — 이스케이프가 없으면 그대로, 있으면 json-smart 가 그 문자열을 홀로 해석한 값.
private fun smartName(raw: String): String = if ('\\' !in raw) raw else JSONUtils.parseJSON("\"$raw\"") as String

/**
 * admin 그랜트 본문의 어느 객체가 — 어느 깊이에서든, 배열 안도 — 같은 멤버 이름을 두 번 쓰는가(admin 레인 — 결합 Jackson 이 읽는
 * 이름으로, Jackson 이 이스케이프를 푼다). 결합(같은 이름은 마지막 값을 쓴다)이 읽는 첫 값만 본다: 그 값이 끝나면 멈추고(결합은 뒤를
 * 읽지 않는다), 그 안이 형식이 틀리면 거짓이다(그 본문은 가드의 다음 판정 · 결합이 거부한다). 이름은 늘 가장 안쪽의 열린 객체의 것이라
 * 객체의 이름 집합만 쌓고, 배열은 깊이로만 센다. 스트리밍 파서다(결합 · 자체 ObjectMapper 가 없다). Java
 * `TokenResponseGuard.namesAMemberTwice` 동형.
 */
internal fun bindingNamesAMemberTwice(body: ByteArray): Boolean {
    try {
        OAUTH_ERROR_JSON.createParser(body).use { p ->
            val objects = mutableListOf<MutableSet<String>>()
            var arrays = 0
            var repeated = false
            var t = p.nextToken()
            while (t != null) {
                when (t) {
                    JsonToken.START_OBJECT -> objects += HashSet<String>()
                    JsonToken.END_OBJECT -> objects.removeAt(objects.lastIndex)
                    JsonToken.START_ARRAY -> arrays++
                    JsonToken.END_ARRAY -> arrays--
                    JsonToken.FIELD_NAME -> repeated = !objects.last().add(p.currentName()) || repeated
                    else -> Unit // 스칼라 값
                }
                if (objects.isEmpty() && arrays == 0) return repeated // 첫 값이 끝났다
                t = p.nextToken()
            }
            return false // 첫 값이 끝나지 않았다(빈 본문)
        }
    } catch (malformed: IOException) {
        return false // 파서 메시지는 본문을 인용할 수 있다 — 버린다
    }
}

/**
 * admin 그랜트 본문을 쓸 수 없는가(묶음 r · s 계약의 「쓸 수 없는 본문」) — UTF-8 이 아니다 · 맨 앞 BOM([startsWithBom]) · 짝 없는
 * 서로게이트 · 같은 멤버 이름을 두 번 쓴 객체([bindingNamesAMemberTwice]). 그 error 는 세지 않는다 — 오류 상태면 코드가
 * 없고([errorStatusCode]) 200 이면 오류 응답이 아니다.
 */
internal fun cannotBeUsed(body: ByteArray): Boolean =
    !isUtf8(body) || startsWithBom(body) || holdsUnpairedSurrogate(body) || bindingNamesAMemberTwice(body)

/**
 * 맨 앞 세 바이트가 UTF-8 BOM(EF BB BF)인가 — 그 admin 그랜트 본문은 쓸 수 없다(묶음 s 계약 N1 — 맨 앞의 것만 센다). ⚠️ 판정은 결합이
 * 읽을 바이트로 한다: Jackson 의 바이트 자동 판별(`ByteSourceJsonBootstrapper`)이 맨 앞 BOM 을 조용히 떼어, 이 검사 없이는 BOM 뒤의
 * 토큰으로 admin 요청이 나갔고(L1) 400 의 BOM 본문이 invalid_grant 를 코드로 실었다(L3 — main 1b6ac8b8 실측,
 * `AdminGrantRepeatedMemberNameTest`). auth 레인([unusableBody])도 이것으로 판정한다 — json-smart 도 BOM 을 JSON 으로 읽지 않지만, 그래야
 * 순서(맨 앞 BOM → 짝 없는 서로게이트)가 선다. Java `TokenResponseGuard.startsWithBom` 동형.
 */
internal fun startsWithBom(body: ByteArray): Boolean =
    body.size >= 3 && body[0] == 0xEF.toByte() && body[1] == 0xBB.toByte() && body[2] == 0xBF.toByte()

// Content-Type 값의 미디어 타입(첫 `;` 앞, 앞뒤 SP · HTAB 를 뺀 것)이 ASCII 대소문자를 무시해 정확히 application/json 인가 — 헤더가
// 없으면(null) 아니다. ⚠️ `equals(ignoreCase = true)` · `trim()` 을 쓰지 않는다 — 유니코드 접기는 `ı`(U+0131) · `ſ`(U+017F) 를 i · s 로
// 맞추고, `trim()` 은 VT 같은 다른 공백도 뺀다(세 레인이 같은 판정이어야 한다). 값에 쉼표가 하나라도 있으면(따옴표 안이어도 — 따옴표를
// 읽지 않는다) 아니다: 그 값은 둘 이상의 줄을 이은 것([contentTypeOf] · admin 의 JAX-RS `getHeaderString`)이거나 한 줄에 둘을 적은
// 것이다(묶음 t 계약 C1 — 그 전에는 첫 `;` 앞만 보아 `application/json; charset=utf-8, text/plain` 을 받았다). Java
// `TokenResponses.isJsonMediaType` 동형.
internal fun isJsonMediaType(contentType: String?): Boolean {
    if (contentType == null || ',' in contentType) return false
    val media = contentType.substringBefore(';').trim { it == ' ' || it == '\t' }
    return media.length == JSON_MEDIA_TYPE.length &&
        media.indices.all { i -> media[i].let { if (it in 'A'..'Z') it + ('a' - 'A') else it } == JSON_MEDIA_TYPE[i] }
}

// 응답의 Content-Type 필드 값 — RFC 9110 §5.3 이 합친 그대로: 받은 순서의 모든 줄을 ", " 로 이은 것(이름의 대소문자는 가리지 않는다 —
// `BoundedTransport.grouped`), 없으면 null. ⚠️ Nimbus 의 `getHeaderValue` 는 첫 줄만 돌려준다 — 그것으로 판정하던 때는 application/json
// 뒤에 다른 줄을 단 200 을 썼다(묶음 t 계약 C1, main f8b514c6 실측 — `RepeatedMemberNameTest`). Java `TokenResponses.contentType` 동형.
internal fun contentTypeOf(response: HTTPResponse): String? =
    response.getHeaderValues("Content-Type")?.takeIf { it.isNotEmpty() }?.joinToString(", ")

// admin 가드 — 결합이 읽을 미디어 타입이 있는가: 헤더가 없거나(null) RESTEasy 가 그 값을 미디어 타입으로 해석하지 못하면 거짓이다(그 응답은
// 응답 필터가 원시 바이트로 판정한다). ⚠️ 해석하지 못하는 값(`application/json, text/plain` · `/` 등 — 쉼표 · 빈 타입 · 금지 글자)은
// RESTEasy 의 `MediaTypeHeaderDelegate` 가 IllegalArgumentException 을 던지고, 수정 전에는 그것이 그 교환을 「Admin request failed」(전송
// 실패)로 끝냈다 — application/json 이 아닌 다른 200 처럼 [NotJsonTokenResponse] 여야 한다(묶음 t — main f8b514c6 실측,
// `AdminGrantRepeatedMemberNameTest` 의 D6 · unparsed 칸). 그 예외의 메시지는 받은 값을 인용한다 — 버린다. 가드의 파일이 아니라 여기 있는
// 까닭은 [judgedTokenBody] 와 같다 — 실 Keycloak 의 토큰 응답은 해석되는 application/json 이라 이 갈래에 닿지 않는다. Java
// `TokenResponseGuard.readableMediaType` 동형.
internal fun readableMediaType(response: ClientResponseContext): Boolean =
    try {
        response.mediaType != null
    } catch (unparsed: IllegalArgumentException) {
        false
    }

// 본문의 error 가 있고 null 도 "" 도 아닌가(JSON null 은 파서가 null 로 둔다) — 문자열이 아니어도 오류를 이름한다.
private fun namesError(body: Map<String, Any?>): Boolean {
    val error = body["error"]
    return error != null && error != ""
}

// 200 introspection 응답의 미디어 타입이 application/json 이 아닐 때 메시지의 끝 — 받은 값은 싣지 않는다.
internal const val NOT_JSON_INTROSPECTION_RESPONSE = "introspection response Content-Type is not application/json"

// introspection 의 응답 — 토큰 응답과 같은 규칙이다(묶음 q 계약 C-I · Java `TokenResponses.introspection` 동형): [tokenError] 가 오류
// 응답을 가르고(200 이 아닌 상태 · error 를 실은 200 — 본문은 Content-Type 과 무관하게 읽는다), 그 밖의 200 은 미디어 타입이
// application/json 일 때만 성공 파서가 읽는다 — 아니면 코드 없는 "Introspection failed: [NOT_JSON_INTROSPECTION_RESPONSE]". ⚠️ 수정 전에는
// Nimbus 의 `ErrorObject.parse(HTTPResponse)` 가 JSON 이 아닌 Content-Type 의 오류 본문을 읽지 않아 text/plain · 헤더 없는 400 · 401 ·
// 201 · 503 과 200 의 invalid_client 가 코드 칸에 실리지 않았고, 200 의 거부는 「Malformed introspection response」 였다(실측 main
// 7d942fe2 — `IntrospectionContentTypeTest`).
internal fun introspectionResponse(response: HTTPResponse): TokenIntrospectionResponse {
    tokenError(response)?.let { return TokenIntrospectionErrorResponse(it) }
    if (!isJsonMediaType(contentTypeOf(response))) {
        throw KeycloakAuthException("Introspection failed: $NOT_JSON_INTROSPECTION_RESPONSE")
    }
    refuseNotJsonText(response)
    return TokenIntrospectionResponse.parse(response)
}

/**
 * JSON 텍스트가 아닌 본문([NOT_JSON_TEXT] — 맨 앞 BOM · 0x00 바이트)을 실은 200 application/json — JSON 이 아닌 본문과 같은 거부다: 파서의
 * 예외라 호출부가 그 레인의 코드 없는 「Malformed auth response」 · 「Malformed introspection response」 로 바꾼다. 미디어 타입의 거부 뒤,
 * 토큰을 해석하는 무엇보다 앞이다. ⚠️ 수정 전에는 json-smart 가 값 뒤의 0x00 을 받아들여 그 본문의 토큰 · active=true 를 썼다(3058c486
 * 실측 — `RepeatedMemberNameTest` 의 nul 칸). 예외 메시지는 본문을 인용하지 않는다. Java `TokenResponses.refuseNotJsonText` 동형.
 */
private fun refuseNotJsonText(response: HTTPResponse) {
    if (notJsonText(response)) throw ParseException("The response body is not JSON text")
}

private fun notJsonText(response: HTTPResponse): Boolean = (response as? JudgedResponse)?.notJson == true

private val OAUTH_ERROR_JSON = JsonFactory()

// admin 가드([judgedTokenBody])의 판정 — 최상위가 JSON 객체이고 그 error 하나라도 있고 null 도 "" 도 아니다. 문자열이 아니어도(숫자 ·
// 객체 · 배열 · 불리언) 오류를 이름한다(등록부 token-response-residual-divergence A — 예전에는 숫자 · 불리언을 결합이 문자열로 바꿔 받아
// 그 토큰으로 admin 요청을 보냈다). 결합(AccessTokenResponse)은 error 칸을 읽어 두지만 TokenManager 는 그것을 보지 않고 access_token 을
// 썼다. 중복 키는 하나라도 그러면 오류다(access_token 처럼 전부 본다 — 닫는 쪽으로). 실을 코드는 [oauthErrorValue] 가 고른다. 형식이
// 틀리면 false — 그 본문은 가드의 다음 판정이 거부한다. 스트리밍 파서다(결합 · 자체 ObjectMapper 가 없다).
internal fun namesOAuthError(body: ByteArray): Boolean {
    try {
        OAUTH_ERROR_JSON.createParser(body).use { p ->
            if (p.nextToken() != JsonToken.START_OBJECT) return false
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                val error = p.currentName() == "error"
                val value = p.nextToken()
                if (error && value != JsonToken.VALUE_NULL && !(value == JsonToken.VALUE_STRING && p.text.isEmpty())) return true
                p.skipChildren()
            }
            return false
        }
    } catch (malformed: IOException) {
        return false // 파서 메시지는 본문을 인용할 수 있다 — 버린다(가드의 다음 판정이 같은 본문을 거부한다)
    }
}

// 최상위가 JSON 객체이고 그 error 하나라도 비어 있지 않은 JSON 문자열이면 그 값(중복 키는 그 첫 것), 아니면 null — 그 응답이 싣는 OAuth
// 코드의 후보다(성공 상태는 [namesOAuthError] 가 판정한 뒤, 오류 상태는 [usableText] 를 지난 뒤 — [errorStatusCode]). 형식이 틀리면 null —
// 그 본문은 가드의 다음 판정이 거부한다. 코드로 싣는 것은 [OAuthErrorCode] 가 허락한 것뿐이다. 스트리밍 파서다(결합 · 자체 ObjectMapper 가
// 없다). 글([text] — UTF-8 로 푼 본문)을 읽는다 — 바이트를 주면 Jackson 이 인코딩을 짐작한다.
internal fun oauthErrorValue(text: String): String? {
    try {
        OAUTH_ERROR_JSON.createParser(text).use { p ->
            if (p.nextToken() != JsonToken.START_OBJECT) return null
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                val error = p.currentName() == "error"
                val value = p.nextToken()
                if (error && value == JsonToken.VALUE_STRING && p.text.isNotEmpty()) return p.text
                p.skipChildren()
            }
            return null
        }
    } catch (malformed: IOException) {
        return null // 파서 메시지는 본문을 인용할 수 있다 — 버린다(가드의 다음 판정이 같은 본문을 거부한다)
    }
}

// 폼에 실려 나가는 비밀 매개변수 — auth 레인과 같은 집합이다.
private val ADMIN_SECRET_PARAMS =
    setOf("code", "code_verifier", "refresh_token", "token", "client_secret", "client_assertion", "password")

// admin 그랜트가 보낸 비밀 — Authorization 의 자격(TokenManager 의 BasicAuthFilter 가 client secret 을 싣는 자리 — 그 Basic 을 푼 시크릿도)과
// 폼(그랜트의 엔티티 — MultivaluedMap)의 비밀 매개변수(갱신의 refresh_token · password 그랜트의 password). [OAuthErrorCode] 가 이것과
// 겹치는 error 를 싣지 않는다(Java `TokenResponseGuard.sentValues` 동형). 비밀을 상태로 쥐지 않는다 — 가드가 요청에서 그때 읽는다.
internal fun adminSentValues(
    authorization: String?,
    entity: Any?,
): List<String> {
    val values = mutableListOf<String>()
    if (authorization != null) {
        val credential = authorization.substring(authorization.indexOf(' ') + 1)
        values += credential
        if (authorization.regionMatches(0, "Basic ", 0, 6, ignoreCase = true)) {
            try {
                val pair = String(Base64.getDecoder().decode(credential), Charsets.UTF_8)
                values += pair.substring(pair.indexOf(':') + 1)
            } catch (notBase64: IllegalArgumentException) {
                // 푼 꼴이 없다 — 자격 그대로만 비교한다(그 예외는 값을 인용하지 않지만 쓰지 않는다)
            }
        }
    }
    (entity as? Map<*, *>)?.forEach { (name, sent) ->
        if (name.toString() in ADMIN_SECRET_PARAMS) (sent as? Iterable<*>)?.forEach { if (it is String) values += it }
    }
    return values.filter { it.isNotEmpty() }
}

// admin 그랜트의 오류 상태 본문이 실은 OAuth 코드 — [oauthErrorValue] 의 error 가운데 그 그랜트가 보낸 비밀(sent — [adminSentValues])과
// 겹치지 않는 코드 모양의 값([OAuthErrorCode]), 아니면 null(등록부 oauth-error-code-surface-divergent — 예전에는 그 상태에서 싣지 않았다).
// 가드가 오류 상태를 넘기기 전에 판정해 그 교환의 속성([GRANT_CODE])에 달고, [judgedGrantCode] 가 실패의 응답에서 읽는다(Java
// `TokenResponseGuard.codeOf` 동형). 본문은 UTF-8 글로 읽는다([usableText]) — 쓸 수 없는 본문은 코드가 없다(묶음 r 계약 R2 — 판정 ·
// 계급은 상태가 정한다). 수정 전에는 이름을 두 번 쓴 본문 · UTF-8 이 아닌 본문 · 짝 없는 서로게이트의 본문이 첫 error 를 코드로
// 실었고(main aa0a5339), BOM 없는 UTF-16 본문도 그랬다(main 1b6ac8b8 — `AdminGrantRepeatedMemberNameTest` 의 utf16 칸).
internal fun errorStatusCode(
    body: ByteArray,
    sent: List<String>,
): String? = usableText(body)?.let { OAuthErrorCode.carried(oauthErrorValue(it), sent) }

/**
 * admin 그랜트 오류 본문의 UTF-8 글 — 쓸 수 있는 본문이면 그 글, 아니면 null. 토큰 응답은 UTF-8 글로 읽고 인코딩을 짐작하지 않는다:
 * U+0000 을 품은 본문([holdsNul] — UTF-8 에서 U+0000 은 0x00 바이트뿐이고 0x00 은 U+0000 뿐이다)은 JSON 이 아니고, [cannotBeUsed] 도 쓸
 * 수 없다. ⚠️ 0x00 판정이 먼저다 — 그 본문을 Jackson 의 바이트 파서에 주면 자동 판별(`ByteSourceJsonBootstrapper`)이 0x00 의 무늬로
 * BOM 없는 UTF-16 을 짐작해 읽었다(main 1b6ac8b8 — 400 · 201 의 UTF-16 본문이 invalid_grant 를 코드로 실었다). 0x00 · BOM · UTF-8 아님을
 * 거른 바이트는 UTF-8 로만 읽힌다. 200 은 같은 판정([judgedTokenBody] — 0x00 이 먼저)이 오류 응답을 가른다. Java
 * `TokenResponseGuard.usableText` 동형.
 */
internal fun usableText(body: ByteArray): String? = if (holdsNul(body) || cannotBeUsed(body)) null else String(body, Charsets.UTF_8)

// 가드가 오류 상태의 토큰 응답에 달아 둔 코드([errorStatusCode]) — 그 응답이 가드가 판정한 것이 아니면(손으로 지은 Response) null.
// RESTEasy 는 응답의 속성을 그 교환의 요청 속성과 같은 맵으로 잇는다(ClientInvocation.filterResponse — 가드의 JUDGE_ENTITY 가
// ReaderInterceptor 에 닿는 길과 같다).
internal fun judgedGrantCode(response: Response?): String? = (response as? ClientResponse)?.properties?.get(GRANT_CODE) as? String

// [errorStatusCode] 의 판정을 다는 요청 속성.
internal const val GRANT_CODE = "io.github.xzawed.keycloak.admin.TokenResponseGuard.grantCode"

/**
 * admin 가드([io.github.xzawed.keycloak.admin.TokenResponseGuard])의 200 이 아닌 2xx 토큰 응답 판정 — 토큰 응답의 성공은 200 뿐이다(RFC 6749
 * §5.1, 아홉 언어의 규칙). [status] 가 200 이면 아무것도 하지 않는다(엔티티도 묻지 않는다). 아니면 본문이 쓸 수 있는 토큰이어도 그 상태의
 * 오류 응답처럼 실패한다: 오류 상태와 같이 [read] 로 상한까지만 읽고(넘치면 null — 같은 전송 실패) [release] 로 교환을 놓은 뒤, 그 OAuth
 * 코드를 보낸 비밀([sent])에 대어 판정해 싣는다 — 「Admin token request failed: HTTP <상태>」([OAuthErrorTokenResponse]). 본문은 판정하지
 * 않는다(auth 레인의 Nimbus 도 200 밖은 오류 응답으로 읽는다). [entity] 가 없으면(204) 빈 본문이다. 수정 전에는 201 · 202 · 203 · 206 ·
 * 299 의 토큰을 캐시해 admin 요청을 보냈고 204 는 「(unusable token response)」 였다(실측 — `TokenResponseClassTest`, Java 동형). ⚠️ 가드의
 * 파일이 아니라 여기 있는 까닭은 [judgedTokenBody] 와 같다 — 실 Keycloak 의 토큰 응답은 200 이라 이 갈래에 닿지 않는다.
 */
internal fun refuseUnlessOk(
    status: Int,
    entity: () -> InputStream?,
    read: (InputStream) -> ByteArray?,
    sent: () -> List<String>,
    release: (InputStream?) -> Unit,
) {
    if (status == HTTPResponse.SC_OK) return
    val input = entity()
    val body = if (input == null) ByteArray(0) else read(input)
    release(input)
    if (body == null) throw ResponseTooLargeException("token response")
    throw OAuthErrorTokenResponse(status, errorStatusCode(body, sent()))
}

/**
 * 오류 상태처럼 실패하는 admin 그랜트의 2xx 토큰 응답 — 200 의 본문이 OAuth 오류 응답이거나([namesOAuthError] — 등록부
 * auth-2xx-error-code-divergent) 상태가 200 이 아닌 2xx 다([refuseUnlessOk]). 그 상태와, 그 error 가운데 [OAuthErrorCode] 가 허락한 코드(아니면
 * null)를 싣는다(Java `TokenResponseGuard.OAuthErrorResponse` 동형). [io.github.xzawed.keycloak.admin.grantFailure] 가 같은 본문의 4xx 와
 * 같은 꼴(「Admin token request failed: HTTP <상태>」)로 바꾸고 코드는 [KeycloakAuthException.oauthError] 에 싣는다 — 아홉 언어의 규칙. 그
 * 레인의 4xx 도 같은 코드를 싣는다([errorStatusCode]). 메시지는 상태로만 고른 상수다(응답을 인용하지 않는다).
 */
internal class OAuthErrorTokenResponse(
    val status: Int,
    val code: String?,
) : IOException(
        if (status == HTTPResponse.SC_OK) {
            "token endpoint answered a success status with an OAuth error"
        } else {
            "token endpoint answered a status other than 200"
        },
    )

/**
 * 오류가 아닌 200 admin 그랜트 토큰 응답의 미디어 타입이 application/json 이 아니다(헤더가 없어도) — 토큰이 아니다(묶음 q 계약 C-G · auth
 * 레인 [tokenResponse] 의 규칙 · Java `TokenResponseGuard.NotJson` 동형). 가드가 [judgedTokenBody] 의 null(error 판정 뒤 · 토큰 판정 전)에 던지고,
 * [io.github.xzawed.keycloak.admin.grantFailure] 가 코드 없는 [grantMessage] 로 바꾼다. 메시지는 상수다(받은 값을 싣지 않는다). 수정
 * 전에는 「(unusable token response)」 였다(실측 main 7d942fe2 — `AdminGrantContentTypeTest` g1 · g2 · g4 · g8).
 */
internal class NotJsonTokenResponse : RefusedTokenResponse(NOT_JSON_TOKEN_RESPONSE)

/**
 * 미디어 타입이 application/json 인 200 admin 그랜트 토큰 응답의 어느 객체가 같은 멤버 이름을 두 번 쓴다([bindingNamesAMemberTwice] —
 * 묶음 r 계약 R1). 가드가 [judgedTokenBody] 에서 던지고 [io.github.xzawed.keycloak.admin.grantFailure] 가 코드 없는 「Admin token request
 * failed: token response names a member more than once」 로 바꾼다 — admin 요청은 나가지 않는다. 메시지는 상수다(본문의 이름도 값도
 * 싣지 않는다). 수정 전에는 결합(Jackson)이 마지막 값을 써 그 토큰으로 admin 요청이 나갔고, error 를 두 번 쓴 본문은 첫 값을 코드로
 * 실었다(main aa0a5339 — `AdminGrantRepeatedMemberNameTest`). Java `TokenResponseGuard.RepeatedName` 동형.
 */
internal class RepeatedNameTokenResponse : RefusedTokenResponse("token response $REPEATED_NAME")

/**
 * 미디어 타입이 application/json 인 쓸 수 있는 200 admin 그랜트 토큰 응답의 id_token 이 받는 토큰의 길이 상한을 넘는다
 * ([bindingCarriesOverCapIdToken] — 묶음 s 계약 E1). 가드가 [judgedTokenBody] 에서 던지고 [io.github.xzawed.keycloak.admin.grantFailure] 가
 * 코드 없는 「Admin token request failed: [ID_TOKEN_TOO_LARGE]」 로 바꾼다 — admin 요청은 나가지 않는다. 메시지는 상수다(값을 싣지
 * 않는다). Java `TokenResponseGuard.IdTokenTooLarge` 동형.
 */
internal class IdTokenTooLargeTokenResponse : RefusedTokenResponse(ID_TOKEN_TOO_LARGE)

/**
 * 끝까지 온 200 admin 그랜트 토큰 응답을 상태가 아닌 까닭으로 거부한다 — [grantFailure][io.github.xzawed.keycloak.admin.grantFailure] 가
 * 코드 없는 [grantMessage](admin 그랜트 실패의 머리 「Admin token request failed:」 에 auth 레인과 같은 끝)로 바꾼다. 메시지는 상수다.
 * ⚠️ [grantMessage] 는 메시지에서 계산한다(필드가 아니다) — 상태는 Throwable 의 것뿐이다(`FacadeDumpTest` 의 면제 이유).
 */
internal sealed class RefusedTokenResponse(
    reason: String,
) : IOException(reason) {
    val grantMessage: String get() = "Admin token request failed: $message"
}
