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
      if (t != null && !t.isExpired(clock, skew)) return t.getAccessToken();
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
      TokenSet granted = auth.clientCredentialsToken();
      synchronized (lock) {
        cached = granted;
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

  // 그랜트가 던진 그 객체(RuntimeException 이거나 Error — 검사 예외는 clientCredentialsToken 이 선언하지 않는다)를 그대로 던진다.
  @SuppressWarnings("unchecked")
  private static <E extends Throwable> RuntimeException rethrow(Throwable t) throws E {
    throw (E) t;
  }
}
