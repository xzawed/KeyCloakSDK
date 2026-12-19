package io.github.xzawed.keycloak.auth;
import io.github.xzawed.keycloak.core.*;
import java.time.*;
import java.util.concurrent.CompletableFuture;
public final class ClientCredentialsTokenProvider implements TokenProvider {
  private final AuthClient auth; private final Clock clock; private final Duration skew;
  // 아래 둘은 lock 아래에서만 읽고 쓴다 — 락은 이 결정(캐시를 쓸까 · 진행 중인 그랜트에 합류할까 · 그랜트를 할까)만 묶고, 그랜트 I/O 는 락
  // 밖이다. ⚠️ 락을 그랜트 너머로 쥐면 실패할 때 기다리던 호출자가 차례로 제 그랜트를 해 k 번째가 k × 타임아웃을 기다린다(shared grant
  // 시험 — 수정 전 5 호출자 · 1 초 실패 그랜트 → 5,712 ms · 그랜트 5 회).
  private TokenSet cached;
  // cached 를 만료 얼마 전에 갈아 끼우는가(앞당김) — 그랜트 때 정한다(leadFor).
  private Duration cachedLead;
  // 진행 중인 그랜트 하나(single-flight) — 결과는 받은 TokenSet 이거나 그랜트가 던진 것(Throwable) 그 객체다. 그동안 도착한 호출자는 합류해
  // 같은 토큰을 받거나 같은 예외 객체를 던진다. 그랜트를 한 호출자가 캐시와 함께 지운 뒤에 결과를 알린다 — 그 뒤에 도착한 호출자는 캐시를
  // 보고, 비었거나 만료면 새 그랜트를 한다(실패를 캐시하지 않는다). ⚠️ 새 타입(레코드 등)을 두지 않는다 — FacadeDumpTest 가 뿌리에서 닿지
  // 않는 상태 있는 타입을 막는다(CompletableFuture 안은 걷지 않는다).
  private CompletableFuture<Object> inflight;
  private final Object lock = new Object();
  public ClientCredentialsTokenProvider(AuthClient auth, Clock clock, Duration skew) {
    this.auth = auth; this.clock = clock; this.skew = skew;
  }
  @Override public String getAccessToken() {
    CompletableFuture<Object> flight;
    boolean mine = false;
    synchronized (lock) {
      TokenSet t = cached;
      if (t != null && !t.isExpired(clock, cachedLead)) return t.getAccessToken();
      flight = inflight;
      if (flight == null) {
        flight = new CompletableFuture<>();
        inflight = flight;
        mine = true;
      }
    }
    if (mine) grant(flight);
    Object outcome = flight.join();
    if (outcome instanceof TokenSet granted) return granted.getAccessToken();
    throw ClientCredentialsTokenProvider.<RuntimeException>rethrow((Throwable) outcome);
  }

  private void grant(CompletableFuture<Object> flight) {
    Object outcome;
    try {
      long obtainedAt = Instant.now(clock).getEpochSecond();
      TokenSet granted = auth.clientCredentialsToken();
      Duration lead = leadFor(granted, obtainedAt);
      synchronized (lock) {
        cached = granted;
        cachedLead = lead;
        inflight = null;
      }
      outcome = granted;
    } catch (RuntimeException | Error e) {
      synchronized (lock) {
        inflight = null;
      }
      outcome = e;
    }
    flight.complete(outcome);
  }

  // 앞당김 — expires_in 이 skew 보다 길면 skew, 아니면 그 반(정수 초). skew 하나만 쓰면 skew 보다 짧게 사는 토큰은 캐시되지 않아 호출마다
  // 새로 부여받았다. expires_in 은 TokenSet 에 없어 만료 시각 − 그랜트 직전의 초로 잰다(AuthClient 의 만료 시각은 요청 직전의 초 +
  // expires_in 이다 — 그 사이 초가 바뀌면 1 크게 읽히지만 작게는 읽히지 않으므로 skew 보다 긴 토큰은 늘 skew 를 받는다). 만료 시각이 없거나
  // expires_in 이 0 이하면 skew 그대로다(예전처럼 캐시되지 않는다).
  private Duration leadFor(TokenSet granted, long obtainedAt) {
    if (granted.getExpiresAt() == null) return skew;
    long expiresIn = granted.getExpiresAt().getEpochSecond() - obtainedAt;
    return expiresIn <= 0 || Duration.ofSeconds(expiresIn).compareTo(skew) > 0 ? skew : Duration.ofSeconds(expiresIn / 2);
  }

  // 그랜트가 던진 그 객체(RuntimeException 이거나 Error — 검사 예외는 clientCredentialsToken 이 선언하지 않는다)를 그대로 던진다.
  @SuppressWarnings("unchecked")
  private static <E extends Throwable> RuntimeException rethrow(Throwable t) throws E {
    throw (E) t;
  }
}
