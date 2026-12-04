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
import com.nimbusds.openid.connect.sdk.OIDCTokenResponseParser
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

// client_credentials · refresh · 코드 교환(oidc — id_token 을 보존하는 파서)의 응답. [tokenError] 가 오류 응답을 가르고, 그 밖의 200 은
// 미디어 타입이 application/json 일 때만 읽는다([isJsonMediaType] — 아니면 "<failureMessage>: [NOT_JSON_TOKEN_RESPONSE]", 코드 없음).
internal fun tokenResponse(
    response: HTTPResponse,
    oidc: Boolean,
    failureMessage: String,
): TokenResponse {
    tokenError(response)?.let { return TokenErrorResponse(it) }
    if (!isJsonMediaType(response.getHeaderValue("Content-Type"))) {
        throw KeycloakAuthException("$failureMessage: $NOT_JSON_TOKEN_RESPONSE")
    }
    return if (oidc) OIDCTokenResponseParser.parse(response) else TokenResponse.parse(response)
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
    val withoutBody = if (status == HTTPResponse.SC_OK) null else ErrorObject(null, null, status)
    val text = response.body ?: return withoutBody
    val body =
        try {
            JSONObjectUtils.parse(text)
        } catch (notAJsonObject: ParseException) {
            return withoutBody
        }
    if (status == HTTPResponse.SC_OK && !namesError(body)) return null
    val parsed = ErrorObject.parse(body)
    return ErrorObject(parsed.code, parsed.description, status, parsed.uri, parsed.customParams)
}

// Content-Type 값의 미디어 타입(첫 `;` 앞, 앞뒤 SP · HTAB 를 뺀 것)이 ASCII 대소문자를 무시해 정확히 application/json 인가 — 헤더가
// 없으면(null) 아니다. ⚠️ `equals(ignoreCase = true)` · `trim()` 을 쓰지 않는다 — 유니코드 접기는 `ı`(U+0131) · `ſ`(U+017F) 를 i · s 로
// 맞추고, `trim()` 은 VT 같은 다른 공백도 뺀다(세 레인이 같은 판정이어야 한다). Java `TokenResponses.isJsonMediaType` 동형.
internal fun isJsonMediaType(contentType: String?): Boolean {
    if (contentType == null) return false
    val media = contentType.substringBefore(';').trim { it == ' ' || it == '\t' }
    return media.length == JSON_MEDIA_TYPE.length &&
        media.indices.all { i -> media[i].let { if (it in 'A'..'Z') it + ('a' - 'A') else it } == JSON_MEDIA_TYPE[i] }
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
    if (!isJsonMediaType(response.getHeaderValue("Content-Type"))) {
        throw KeycloakAuthException("Introspection failed: $NOT_JSON_INTROSPECTION_RESPONSE")
    }
    return TokenIntrospectionResponse.parse(response)
}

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
// 코드의 후보다(성공 상태는 [namesOAuthError] 가 판정한 뒤, 오류 상태는 그대로 — [errorStatusCode]). 형식이 틀리면 null — 그 본문은
// 가드의 다음 판정이 거부한다. 코드로 싣는 것은 [OAuthErrorCode] 가 허락한 것뿐이다. 스트리밍 파서다(결합 · 자체 ObjectMapper 가 없다).
internal fun oauthErrorValue(body: ByteArray): String? {
    try {
        OAUTH_ERROR_JSON.createParser(body).use { p ->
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
// `TokenResponseGuard.codeOf` 동형).
internal fun errorStatusCode(
    body: ByteArray,
    sent: List<String>,
): String? = OAuthErrorCode.carried(oauthErrorValue(body), sent)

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
 * [io.github.xzawed.keycloak.admin.grantFailure] 가 코드 없는 [NOT_JSON_GRANT] 로 바꾼다. 메시지는 상수다(받은 값을 싣지 않는다). 수정
 * 전에는 「(unusable token response)」 였다(실측 main 7d942fe2 — `AdminGrantContentTypeTest` g1 · g2 · g4 · g8).
 */
internal class NotJsonTokenResponse : IOException(NOT_JSON_TOKEN_RESPONSE)

// [NotJsonTokenResponse] 의 그랜트 실패 메시지 — admin 그랜트 실패의 머리(「Admin token request failed:」)에 auth 레인과 같은 끝.
internal const val NOT_JSON_GRANT = "Admin token request failed: $NOT_JSON_TOKEN_RESPONSE"
