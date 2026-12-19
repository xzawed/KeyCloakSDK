package io.github.xzawed.keycloak.admin

import jakarta.ws.rs.ext.ReaderInterceptor
import jakarta.ws.rs.ext.ReaderInterceptorContext
import org.keycloak.admin.client.Keycloak
import org.keycloak.admin.client.token.TokenManager
import org.keycloak.representations.AccessTokenResponse

/**
 * admin 토큰 캐시의 앞당김을 토큰 응답마다 다시 정한다(등록부 admin-lib-token-min-validity-30 — 다른 공급자의
 * `token-cache-margin-is-clock-skew` 와 같은 규칙 · Go `cacheLifetime` · Java `TokenLead` 와 동형): 수명(`expires_in`)이 시계 스큐
 * ([SKEW_SECONDS])보다 길면 그 스큐, 아니면 수명의 절반(내림)이다. 0 이하(또는 없음 — Jackson 이 0 으로 읽는다)는 스큐 그대로다 — 오늘처럼
 * 캐시하지 않는다.
 *
 * 왜: keycloak-admin-client 의 `TokenManager` 는 고정 30 초(`DEFAULT_MIN_VALIDITY` — `minTokenValidity` 필드)를 앞당겨 만료를 본다
 * (`tokenExpired`: 지금 + 앞당김 ≥ 부여 때 + expires_in). 수명이 30 초 이하인 토큰은 받자마자 만료라 파사드 호출마다 client-credentials 부여가
 * 하나씩 나갔다(실측 `AdminLibShortTokenTest`: expires_in 20 에 호출 둘 · 부여 둘).
 *
 * 규칙: admin-client 의 손잡이는 하나뿐(`setMinTokenValidity`)이라 토큰마다 정해야 한다 — 부여·갱신의 응답이 이 클라이언트의
 * ReaderInterceptor 를 지나 [AccessTokenResponse] 로 결합된 직후, 그 응답의 수명으로 그 `TokenManager` 의 앞당김을 건다. 그 자리는
 * `TokenManager` 가 모니터를 쥔 채 그 응답을 `currentToken` 에 담기 직전이다 — 다음 만료 판정이 보는 앞당김은 늘 지금 토큰의 것이다. 결합이
 * 실패하거나 가드가 거부하면 `proceed()` 가 던져 아무것도 바꾸지 않는다. ⚠️ 같은 값이 admin-client 의 refresh token 만료 판정에도 쓰인다 —
 * 짧은 access token 뒤의 refresh token 은 그만큼 늦게 만료로 본다(client-credentials 는 대개 refresh token 이 없다).
 */
internal class TokenLead : ReaderInterceptor {
    // 앞당김을 걸 TokenManager — 그것을 만든 Keycloak 이 지어진 뒤에 단다([bind])
    @Volatile private var manager: TokenManager? = null

    /** [keycloak] 의 TokenManager 에 건다 — 같은 클라이언트로 지은 그것 하나다. 그대로 돌려준다. */
    fun bind(keycloak: Keycloak): Keycloak {
        manager = keycloak.tokenManager()
        return keycloak
    }

    override fun aroundReadFrom(context: ReaderInterceptorContext): Any? {
        val read = context.proceed()
        val m = manager
        if (read is AccessTokenResponse && m != null) m.setMinTokenValidity(lead(read.expiresIn))
        return read
    }

    companion object {
        /** 시계 스큐 — admin-client 의 기본 앞당김(`TokenManager.DEFAULT_MIN_VALIDITY`)이자 다른 공급자의 앞당김과 같은 값. */
        const val SKEW_SECONDS: Long = 30

        /** [expiresIn] 초를 사는 토큰의 앞당김(초). */
        fun lead(expiresIn: Long): Long = if (expiresIn > SKEW_SECONDS || expiresIn <= 0) SKEW_SECONDS else expiresIn / 2
    }
}
