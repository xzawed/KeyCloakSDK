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
  // 진행 중인 그랜트 하나(single-flight). 그동안 도착한 호출자는 합류해 그 결과(같은 토큰 · 같은 예외 객체)를 받는다. 그랜트를 한 호출자가
  // 캐시와 함께 지운 뒤에 결과를 알린다 — 그 뒤에 도착한 호출자는 캐시를 보고, 비었거나 만료면 새 그랜트를 한다(실패를 캐시하지 않는다).
  private CompletableFuture<Outcome> inflight;
  private final Object lock = new Object();
  public ClientCredentialsTokenProvider(AuthClient auth, Clock clock, Duration skew) {
    this.auth = auth; this.clock = clock; this.skew = skew;
  }
  @Override public String getAccessToken() {
    CompletableFuture<Outcome> flight;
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
    return flight.join().token();
  }

  private void grant(CompletableFuture<Outcome> flight) {
    Outcome out;
    try {
      TokenSet granted = auth.clientCredentialsToken();
      synchronized (lock) {
        cached = granted;
        inflight = null;
      }
      out = new Outcome(granted, null);
    } catch (RuntimeException e) {
      synchronized (lock) {
        inflight = null;
      }
      out = new Outcome(null, e);
    } catch (Error e) {   // 합류한 호출자가 영영 기다리지 않게 — 그들은 CompletionException 으로 받는다
      synchronized (lock) {
        inflight = null;
      }
      flight.completeExceptionally(e);
      throw e;
    }
    flight.complete(out);
  }

  /** 그랜트 하나의 결과 — 토큰이거나, 그랜트가 던진 예외(합류한 호출자 모두에게 그 객체를 그대로 던진다). */
  private record Outcome(TokenSet granted, RuntimeException failure) {
    String token() {
      if (failure != null) throw failure;
      return granted.getAccessToken();
    }
  }
}
