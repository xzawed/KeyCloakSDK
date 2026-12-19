package io.github.xzawed.keycloak.admin;

import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import java.io.IOException;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.token.TokenManager;
import org.keycloak.representations.AccessTokenResponse;

/**
 * admin 토큰 캐시의 앞당김을 토큰 응답마다 다시 정한다(등록부 admin-lib-token-min-validity-30 — 다른 공급자의
 * {@code token-cache-margin-is-clock-skew} 와 같은 규칙 · Go {@code cacheLifetime}): 수명({@code expires_in})이 시계 스큐
 * ({@link #SKEW_SECONDS})보다 길면 그 스큐, 아니면 수명의 절반(내림)이다. 0 이하(또는 없음 — Jackson 이 0 으로 읽는다)는 스큐 그대로다
 * — 오늘처럼 캐시하지 않는다.
 *
 * <p>왜: keycloak-admin-client 의 {@code TokenManager} 는 고정 30 초({@code DEFAULT_MIN_VALIDITY} — {@code minTokenValidity} 필드)를
 * 앞당겨 만료를 본다({@code tokenExpired}: 지금 + 앞당김 ≥ 부여 때 + expires_in). 수명이 30 초 이하인 토큰은 받자마자 만료라 파사드
 * 호출마다 client-credentials 그랜트가 하나씩 나갔다(실측 {@code AdminLibShortTokenTest}: expires_in 20 에 호출 둘 · 그랜트 둘).
 *
 * <p>규칙: admin-client 의 손잡이는 하나뿐({@code setMinTokenValidity})이라 토큰마다 정해야 한다 — 그랜트·갱신의 응답이 이 클라이언트의
 * ReaderInterceptor 를 지나 {@link AccessTokenResponse} 로 결합된 직후, 그 응답의 수명으로 그 {@code TokenManager} 의 앞당김을 건다.
 * 그 자리는 {@code TokenManager} 가 모니터를 쥔 채 그 응답을 {@code currentToken} 에 담기 직전이다(그랜트 · 갱신 둘 다 모니터 안에서
 * 받는다) — 다음 만료 판정이 보는 앞당김은 늘 지금 토큰의 것이다. 결합이 실패하거나 가드가 거부하면 {@code proceed()} 가 던져 아무것도
 * 바꾸지 않는다(앞 토큰과 그 앞당김이 그대로다). ⚠️ 같은 값이 admin-client 의 refresh token 만료 판정에도 쓰인다 — 짧은 access token
 * 뒤의 refresh token 은 그만큼 늦게 만료로 본다(client-credentials 는 대개 refresh token 이 없다).
 */
final class TokenLead implements ReaderInterceptor {

  /** 시계 스큐 — admin-client 의 기본 앞당김({@code TokenManager.DEFAULT_MIN_VALIDITY})이자 다른 공급자의 앞당김과 같은 값. */
  static final long SKEW_SECONDS = 30;

  /** 앞당김을 걸 {@code TokenManager} — 그것을 만든 {@link Keycloak} 이 지어진 뒤에 단다({@link #bind}). */
  private volatile TokenManager manager;

  /** {@code keycloak} 의 {@code TokenManager} 에 건다 — 같은 클라이언트로 지은 그것 하나다. 그대로 돌려준다. */
  Keycloak bind(Keycloak keycloak) {
    manager = keycloak.tokenManager();
    return keycloak;
  }

  @Override
  public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
    Object read = context.proceed();
    TokenManager m = manager;
    if (read instanceof AccessTokenResponse token && m != null) {
      m.setMinTokenValidity(lead(token.getExpiresIn()));
    }
    return read;
  }

  /** {@code expiresIn} 초를 사는 토큰의 앞당김(초). */
  static long lead(long expiresIn) {
    return expiresIn > SKEW_SECONDS || expiresIn <= 0 ? SKEW_SECONDS : expiresIn / 2;
  }
}
