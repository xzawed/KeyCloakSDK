package io.github.xzawed.keycloak

import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import org.keycloak.admin.client.CreatedResponseUtil
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

// createdId.kt — admin create 의 답이 이름하는 id(등록부 admin-create-relative-location · admin-created-id-encoding-divergent — create 가
// id 를 돌려주는 여덟 SDK 가 같은 규칙(PHP 의 create 는 아무것도 돌려주지 않는다), Java `CreatedIds` 동형). admin 패키지는 Kover 가
// 통째로 빼는 경계라, 응답 하나만 보는 이 판정은 단위 게이트가 재는 이 자리에 둔다.
// admin-client 의 CreatedResponseUtil.getCreatedId 는 `Location` 의 디코딩된 경로에서 마지막 `/` 뒤를 그대로 돌려줬다 — 상대 값은 풀지
// 않았고, 다른 컬렉션의 id 도 받았고, 끝 `/` 에는 빈 id, `%20` 은 풀린 채였으며, `Location` 이 없으면 null 이 non-null `String` 으로
// 새어 날 NullPointerException 이 SDK 오류 계층 밖으로 나갔다(§4).

/** id 없음의 keycloakError — 답은 201 이지만 쓸 수 있는 id 가 없다(.NET 의 같은 자리 문구). */
internal const val NO_CREATED_ID = "resource created but no id returned in Location header"

/**
 * `Location` 값(앞뒤 SP · HTAB 를 뗀)을 [sentTo] — create 를 보낸 URL — 에 대해 풀고(RFC 9110 §10.2.2 — 상대 값도), 풀린 경로(끝 `/`
 * 하나는 무시)의 마지막 조각을 UTF-8 퍼센트 디코딩해([createdIdDecoded] — 디코딩되지 않는 조각은 그대로) id 로 돌려준다 — 그 앞 조각은
 * 보낸 컬렉션이어야 한다. 쿼리 · 조각은 id 가 아니다. 없거나 비었거나 풀리지 않는 값, 그 컬렉션의 id 를 이름하지 않는 경로(다른
 * 컬렉션의 id 도)는 id 없음 — [KeycloakAdminException.Other](500, [NO_CREATED_ID]). 201 이 아닌 답은 admin-client 처럼 실패한다.
 * users · groups 가 이 꼴이다 — Keycloak 은 보낸 사용자 id 를 400 으로 거부하고 보낸 그룹 id 는 이동으로 읽어, 어느 쪽도 저장하지 않는다.
 *
 * [sentTo] 가 null 이면 — 소비자가 1.0.9 의 생성자(delegate 하나)로 만든 파사드라 보낸 URL 을 모른다 — 기준 없이 서는 값만 읽는다: 절대
 * URI 와 `/` 로 시작하는 참조(path-absolute · network-path)는 그 경로로 읽고, 기준이 있어야 풀리는 상대 경로는 id 없음이다(fail
 * closed). 그때의 컬렉션은 [collectionName] — 그 파사드가 create 를 보내는 컬렉션의 이름 — 이다.
 */
internal fun createdId(
    response: Response,
    sentTo: URI?,
    collectionName: String,
): String = createdIdDecoded(createdSegment(response, sentTo, collectionName))

/**
 * 제 id 를 실을 수 있는 create — clients 만 — 의 id: 판정은 위와 같고 성공일 때의 값만 다르다. [sentId] 가 빈 문자열이 아니면 그것이다 —
 * Keycloak 은 보낸 클라이언트 id 를 그대로 저장하고, 그 `Location` 은 유효한 `%XX` 셋은 그대로 두고 나머지만 인코딩하므로 보낸 값만이
 * 정확하다. 아니면 디코딩한 조각이다.
 */
internal fun createdId(
    response: Response,
    sentTo: URI?,
    collectionName: String,
    sentId: String?,
): String {
    val segment = createdSegment(response, sentTo, collectionName)
    return if (!sentId.isNullOrEmpty()) sentId else createdIdDecoded(segment)
}

/**
 * [segment] 의 퍼센트 디코딩 — `%` 뒤 16진 두 자리(대소문자 무관)가 한 바이트가 되고 그 밖은 바뀌지 않으며(`+` 는 `+`), 바이트는 유효한
 * UTF-8 이어야 한다(overlong · 서로게이트 꼴은 아니다). 아니거나 `%` 뒤가 16진 두 자리가 아니면 [segment] 를 그대로 돌려준다 — 새 실패는
 * 없다. `URLDecoder` 가 아니다: 그것은 `+` 를 공백으로 바꾼다.
 */
internal fun createdIdDecoded(segment: String): String {
    if ('%' !in segment) return segment
    val bytes = ByteArrayOutputStream(segment.length)
    var run = 0 // 아직 옮기지 않은 `%` 아닌 글자의 시작
    var i = 0
    while (i < segment.length) {
        if (segment[i] == '%') {
            val hi = if (i + 2 < segment.length) hexValue(segment[i + 1]) else -1
            val lo = if (hi < 0) -1 else hexValue(segment[i + 2])
            if (lo < 0 || !copyUtf8(segment.substring(run, i), bytes)) return segment
            bytes.write(hi shl 4 or lo)
            i += 2
            run = i + 1
        }
        i++
    }
    if (!copyUtf8(segment.substring(run), bytes)) return segment
    return try {
        Charsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes.toByteArray()))
            .toString()
    } catch (invalid: CharacterCodingException) {
        segment
    }
}

/** ASCII 16진 숫자의 값, 그 밖은 -1(`Char.digitToIntOrNull` 은 ASCII 밖의 숫자도 받는다). */
private fun hexValue(c: Char): Int =
    when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

/** [text] 의 UTF-8 바이트를 [out] 에 붙인다 — 바이트가 없으면(짝 없는 서로게이트) false. */
private fun copyUtf8(
    text: String,
    out: ByteArrayOutputStream,
): Boolean =
    try {
        val encoded =
            Charsets.UTF_8
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(text))
        out.write(encoded.array(), encoded.arrayOffset() + encoded.position(), encoded.remaining())
        true
    } catch (unencodable: CharacterCodingException) {
        false
    }

/** 판정을 지난 조각 — 풀린 경로의 마지막 조각 그대로(인코딩된 채). 판정 · 오류는 [createdId] 의 것이다. */
private fun createdSegment(
    response: Response,
    sentTo: URI?,
    collectionName: String,
): String {
    if (response.statusInfo != Response.Status.CREATED) {
        return CreatedResponseUtil.getCreatedId(response) // 201 이 아니면 던진다 — 예전 그대로
    }
    val value = response.getHeaderString(HttpHeaders.LOCATION).orEmpty().trim(' ', '\t')
    // 불투명 URI(`mailto:x`)의 경로는 null 이다 — 아래에서 빈 id 로 떨어진다.
    val path =
        try {
            when {
                value.isEmpty() -> null
                sentTo != null -> sentTo.resolve(URI(value)).rawPath
                else -> URI(value).rawPath?.takeIf { it.startsWith('/') }
            }
        } catch (unparsable: URISyntaxException) {
            null
        }
    val expected = if (sentTo != null) lastSegments(sentTo.rawPath).second else collectionName
    val (collection, id) = lastSegments(path.orEmpty())
    if (id.isEmpty() || collection != expected) {
        throw KeycloakAdminException.Other(500, NO_CREATED_ID)
    }
    return id
}

/** URI 경로의 마지막 두 조각(끝 `/` 하나는 무시) — 조각이 하나뿐이면 앞의 것은 null. */
private fun lastSegments(path: String): Pair<String?, String> {
    val segments = path.removeSuffix("/").split('/')
    return (if (segments.size < 2) null else segments[segments.size - 2]) to segments.last()
}
