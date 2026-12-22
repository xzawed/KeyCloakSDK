package io.github.xzawed.keycloak

import org.keycloak.admin.client.Keycloak
import java.net.URI
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

// adminPath.kt — 호출자 값을 URL 경로 조각 하나로 바꾸는 자리(묶음 w, Java `AdminPath` 동형). 값을 경로에 넣는 파사드 메서드 열다섯
// (get · update · delete × users · clients · groups · roles(이름) · realms(realm 이름))이 모두 이것을 지난다 — admin 패키지는 통째로
// Kover 게이트 밖이라 여기 산다(encodableBody.kt 와 같은 까닭). 세 가지를 함께 한다:
//  · 값 `.` · `..`(정확히 그 문자열)는 admin 요청 전에 KeycloakTransportException(원인 없음 — 값을 인용하지 않는다)이다. 다른 레인에서는
//    HTTP 클라이언트가 점 조각을 풀어 `users.delete("..")` 가 `DELETE /admin/realms/<realm>/` 이 되었고 실 Keycloak 26.6 이 그 realm 을
//    지웠다.
//  · UTF-8 로 인코딩할 수 없는 값(짝 없는 서로게이트)도 admin 요청 전에 같은 예외(원인 없음)이다.
//  · 그 밖의 값은 정확히 **한** 조각이다 — UTF-8 바이트 중 RFC 3986 unreserved(`A-Z a-z 0-9 - . _ ~`) 밖은 전부 대문자 `%XX`.
//
// ⚠️ 인코딩한 조각을 admin-client 의 `@PathParam` 에 넘기면 안 된다 — RESTEasy 6.2 의 클라이언트 프록시는 그 값을 다시 인코딩해 `%` 가
// `%25` 가 되고(이중 인코딩) sub-delims(`! $ & ' ( ) * + , ; =`)와 `: @` 는 날것으로 둔다(`;` 는 서버에서 행렬 매개변수의 시작이다).
// 게다가 하위 자원 로케이터(`get(id)`)는 `/` 를 인코딩하지만 직접 메서드(`delete(id)` · `deleteRole(name)`)는 `/` 를 날것으로 보냈다
// (`ProcessorFactory` 가 `@Encoded` 여부를 encodeSlashInPath 자리에 넘긴다). 그래서 대상 URL 을 여기서 지어([adminItems]) admin-client 의
// 공개 `Keycloak.proxy(Class, URI)` 로 그 자원 프록시를 얻는다 — 같은 클라이언트 · 같은 토큰 필터이고, 날것 URI 는 엔진까지 그대로 간다
// (`AdminPathSegmentTest` 가 서버가 받은 날것 대상으로 잰다).

private const val DOT_SEGMENT = "admin request failed: a path segment cannot be \".\" or \"..\""

// RFC 3986 unreserved — 그대로 나가는 바이트는 이것뿐이다.
private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

private const val HEX = "0123456789ABCDEF"

private const val UNENCODABLE_SEGMENT = "admin request failed: a path segment has no valid UTF-8 encoding"

private const val LEGACY_SEGMENT = "admin request failed: this facade was not built by AdminClient and cannot encode the "

/**
 * [value] 를 경로 조각 하나로 — `.` · `..` 와 UTF-8 로 인코딩할 수 없는 값(짝 없는 서로게이트)은 [KeycloakTransportException]. 요청은
 * 아무것도 나가지 않는다. (`toByteArray` 는 짝 없는 서로게이트를 `?` 로 바꿔 `%3F` 로 나갔다.)
 */
internal fun adminPathSegment(value: String): String {
    if (value == "." || value == "..") throw KeycloakTransportException(DOT_SEGMENT)
    val bytes =
        try {
            Charsets.UTF_8
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(value))
                .let { buf -> ByteArray(buf.remaining()).also { buf.get(it) } }
        } catch (_: CharacterCodingException) {
            throw KeycloakTransportException(UNENCODABLE_SEGMENT)
        }
    return percentEncode(bytes, keepApostrophe = false)
}

/**
 * AdminClient 가 만들지 않은 파사드(1.0.9 생성자 — 두 조각 경로의 함수가 없다)의 둘째 경로 값. 그 길은 [value] 를 admin-client 의
 * `@PathParam` 에 넘기고, 그 인코딩은 SDK 규칙이 아니다(`/` 가 그대로 나가 조각이 둘이 된다 · Grok 레그) — [adminPathSegment] 가 값을
 * 바꾸면 요청 전에 거부한다([what] 은 메시지에 싣는 값의 이름이다 — 값은 인용하지 않는다).
 */
internal fun legacyPathSegment(
    value: String,
    what: String,
): String {
    if (adminPathSegment(value) != value) throw KeycloakTransportException(LEGACY_SEGMENT + what)
    return value
}

/**
 * [bytes] 중 RFC 3986 unreserved(`A-Z a-z 0-9 - . _ ~`) — [keepApostrophe] 면 `'` 도 — 는 그대로, 나머지는 대문자 `%XX`. admin 경로
 * 조각([adminPathSegment])과 issuer 의 realm 조각(`OidcEndpoints`)이 함께 쓰는 하나뿐인 인코더다 — 둘은 `'` 하나만 다르다.
 */
internal fun percentEncode(
    bytes: ByteArray,
    keepApostrophe: Boolean,
): String {
    val out = StringBuilder(bytes.size * 3)
    for (b in bytes) {
        val c = b.toInt() and 0xFF
        if (UNRESERVED.indexOf(c.toChar()) >= 0 || (keepApostrophe && c == '\''.code)) {
            out.append(c.toChar())
        } else {
            out.append('%').append(HEX[c shr 4]).append(HEX[c and 0xF])
        }
    }
    return out.toString()
}

/**
 * [collection] 아래 한 자원 — [adminPathSegment] 가 낸 조각 하나를 받아 `<collection>/<조각>` 에 겨눈 admin-client 프록시를 돌려준다.
 * 프록시를 짓는 것은 요청을 보내지 않는다(요청은 그 프록시의 메서드가 보낸다). 받는 값은 [adminPathSegment] 가 낸 조각들을 상수 조각으로
 * 이은 것일 수도 있다 — 그룹 가입(`GroupMembership`)의 `<사용자 조각>/groups/<그룹 조각>`, 클라이언트 역할의 `<클라이언트 조각>/roles/<역할
 * 조각>` 처럼 값이 둘인 경로가 그렇다.
 */
internal fun <T> adminItems(
    keycloak: Keycloak,
    collection: URI,
    type: Class<T>,
): (String) -> T = AdminItems(keycloak, collection.toString(), type)

// adminItems 의 함수 — 람다가 아니라 이름 있는 클래스다(Java `AdminPath.Items` 동형). 파사드가 이것을 필드로 쥐므로 FacadeDumpTest 의
// 걷기가 닿는데, 람다(Kotlin 2 는 invokedynamic)의 숨은 클래스는 그 이름으로 다시 읽히지 않는다(Java 실측: ClassNotFoundException).
private class AdminItems<T>(
    private val keycloak: Keycloak,
    private val base: String,
    private val type: Class<T>,
) : (String) -> T {
    override fun invoke(segment: String): T = keycloak.proxy(type, URI.create("$base/$segment"))
}
