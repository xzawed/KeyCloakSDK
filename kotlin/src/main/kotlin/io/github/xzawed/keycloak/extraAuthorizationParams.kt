package io.github.xzawed.keycloak

import com.nimbusds.oauth2.sdk.util.URLUtils
import java.util.Locale

// extraAuthorizationParams.kt — 인가 URL 에 호출자가 더하는 매개변수(login_hint · prompt · kc_idp_hint …)의 검사와 직렬화. 아홉 언어가
// 같은 규칙 · 순서 · 문구다. AuthClient.createAuthorizationRequest 가 state · PKCE · nonce 를 만들기 전에 부른다 — auth.kt 는 통째로 Kover
// 게이트 밖이라 검사는 여기 산다. 항목마다 이름 → 예약 → 중복 → 값 순서로 본다. 이름을 ASCII 로 좁히는 까닭: Keycloak 은 이름을
// 대소문자 무시로 비교하고 Java 는 U+017F(긴 s)를 `S` 로 접어 `state` 와 겹친다. 이름 거부는 이름을, 값 거부는 값을 인용하지 않고
// 원인도 달지 않는다. Nimbus 의 customParameter 를 쓰지 않고 쿼리 뒤에 직접 붙인다 — 등록된 이름(prompt · max_age · claims …)의
// 해석을 지나지 않아 값이 그대로 실린다. 인코더는 SDK 자신의 매개변수가 지나는 URLUtils.serializeParameters 다. Java 자매와 같다.

private val EXTRA_NAME = Regex("[A-Za-z0-9._~-]+")
private val RESERVED_PARAMS =
    setOf(
        "response_type",
        "client_id",
        "redirect_uri",
        "scope",
        "state",
        "nonce",
        "code_challenge",
        "code_challenge_method",
        "request",
        "request_uri",
        "response_mode",
        "client_secret",
        "client_assertion",
        "client_assertion_type",
        "code_verifier",
    )

/**
 * 검사를 지난 매개변수를 쿼리 뒤에 붙일 꼴(`&name=value…`)로 — 없으면 빈 문자열. `Map<*, *>` 로 받는 까닭: Java 호출자의 맵은 null 이나
 * 문자열 아닌 값을 담을 수 있다 — 그것도 [KeycloakConfigException] 이다.
 */
internal fun extraAuthorizationQuery(extraParams: Map<*, *>): String {
    val accepted = linkedMapOf<String, List<String>>()
    val seen = hashSetOf<String>()
    for ((key, given) in extraParams) {
        // Regex.matches 는 전체 일치다 — `$` 처럼 끝의 줄바꿈을 봐주지 않는다.
        val name =
            (key as? String)?.takeIf(EXTRA_NAME::matches)
                ?: throw KeycloakConfigException("invalid extra authorization parameter name")
        val folded = name.lowercase(Locale.ROOT) // 이름은 이미 ASCII 다 — 기본 로캘(터키어 I → ı)만 피하면 된다
        if (folded in RESERVED_PARAMS) throw KeycloakConfigException("extra authorization parameter not allowed: $name")
        if (!seen.add(folded)) throw KeycloakConfigException("duplicate extra authorization parameter: $name")
        // 짝 없는 서로게이트는 UTF-8 로 못 쓴다 — URLEncoder 는 그것을 던지지 않고 `?` 로 바꿔 싣는다.
        val value =
            (given as? String)?.takeIf(Charsets.UTF_8.newEncoder()::canEncode)
                ?: throw KeycloakConfigException("invalid value for extra authorization parameter: $name")
        accepted[name] = listOf(value)
    }
    return if (accepted.isEmpty()) "" else "&${URLUtils.serializeParameters(accepted)}"
}
