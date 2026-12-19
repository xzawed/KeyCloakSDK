package io.github.xzawed.keycloak.admin;

import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * admin 파사드 호출의 토큰 그랜트 하나를 동시 호출자가 함께 받는다(등록부 java-admin-lane-serializes-grants — Kotlin {@code GrantGate}
 * 와 같은 규칙).
 *
 * <p>왜: keycloak-admin-client 의 {@code TokenManager.getAccessToken()} 은 synchronized 로 그랜트 I/O 를 쥔 채 다른 호출자를 세워 두고,
 * 그랜트가 실패하면 다음 호출자가 모니터를 얻어 저마다 다시 그랜트했다 — 실패하는 그랜트(D) 앞에서 다섯 호출이 5 × D · 그랜트 다섯(실측
 * {@code AdminSharedGrantTest}).
 *
 * <p>규칙: admin-client 의 {@code BearerAuthFilter}(우선순위 없이 등록 — USER)가 {@code getAccessToken()} 을 부르는 자리를 앞뒤로
 * 감싼다 — 앞 필터(이것, {@link #PRIORITY})와 뒤 필터({@link #after}, {@link #AFTER_PRIORITY}). 처음 온 파사드 요청(선도)은 그대로 지나가
 * 제 {@code BearerAuthFilter} 가 토큰을 얻고(필요하면 그랜트한다), 그동안 온 요청은 모니터 앞에 서지 않고 선도의 결과를 기다린다. 선도가
 * 토큰을 얻으면 뒤 필터가 알리고(기다린 요청은 이어서 제 {@code BearerAuthFilter} 로 같은 캐시 토큰을 단다), 실패하면 그 요청은 뒤 필터에
 * 닿지 못하므로 파사드 호출의 끝({@link AdminExceptions#call})이 그 실패를 알린다 — 기다린 요청은 그 예외를 그대로 던진다(같은 종류 ·
 * 메시지 — 경계는 {@link AdminExceptions#call} 이 오늘처럼 가른다). 결과가 난 뒤에 온 요청은 새 선도다 — 캐시가 비었으면 새로 그랜트한다
 * (실패를 기억하지 않는다 · 잠들지 않는다).
 *
 * <p>⚠️ 선도가 {@code getAccessToken()} 을 따로 한 번 더 부르지 않는다 — 캐시하지 않는 토큰(수명 0 이하 · {@link TokenLead})은 부를 때마다 갱신돼, 그렇게 하면
 * 요청 하나에 갱신이 둘이다(Kotlin 의 실측 · {@code AdminSharedGrantTest} 의 짧은 수명 행). 파사드 호출 밖({@code raw()})과 토큰 · logout
 * 엔드포인트로의 요청(그랜트 자신)은 건너뛴다 — 끝을 알릴 자리가 없거나 그랜트 안이다.
 */
final class GrantGate implements ClientRequestFilter {

  /** admin-client 의 BearerAuthFilter(USER)보다 앞 — 그 필터가 모니터에 닿기 전에 합류한다. */
  static final int PRIORITY = Priorities.AUTHENTICATION;
  /** BearerAuthFilter(USER) 바로 뒤 — 선도가 토큰을 얻었다. */
  static final int AFTER_PRIORITY = Priorities.USER + 1;

  private static final String LOGOUT_PATH_SUFFIX = "/protocol/openid-connect/logout";

  /**
   * 지금 스레드가 선도인 게이트(파사드 호출은 부른 스레드 하나에서 동기로 돈다) — 그 게이트의 진행 중 그랜트({@link #inflight})가 이
   * 스레드의 것이다: 그것을 비우는 것은 선도뿐이다.
   */
  private static final ThreadLocal<GrantGate> LEADING = new ThreadLocal<>();

  private final AtomicReference<CompletableFuture<Void>> inflight = new AtomicReference<>();

  /** 선도의 {@code BearerAuthFilter} 가 토큰을 얻은 뒤 — 그 결과(성공)를 알린다({@link After}). */
  final ClientRequestFilter after = new After();

  @Override
  public void filter(ClientRequestContext request) throws IOException {
    if (!AdminExceptions.inFacadeCall() || LEADING.get() != null) return;
    if (grantRequest(request.getMethod(), request.getUri())) return;
    // 빈 칸이면 내 것을 넣고(선도), 아니면 거기 있던 것에 합류한다 — 한 번의 교환이라 경주에 진 갈래가 따로 없다
    CompletableFuture<Void> mine = new CompletableFuture<>();
    CompletableFuture<Void> running = inflight.compareAndExchange(null, mine);
    if (running != null) {
      join(running);
      return;
    }
    LEADING.set(this);
  }

  /**
   * 지금 스레드가 선도로 남아 있으면 그 결과를 알린다 — {@code failure} 가 null 이면 성공이다. 뒤 필터와 파사드 호출의 끝
   * ({@link AdminExceptions#call})이 부른다: 선도의 요청이 뒤 필터에 닿지 못하고 끝났으면(그랜트 실패) 그 예외가 결과다. 그 밖(그랜트는
   * 늘 {@code ProcessingException} 으로 온다 — {@link Error} 따위)으로 끝난 선도는 null(성공)로 알린다 — 기다린 요청은 제 {@code BearerAuthFilter} 로 스스로 토큰을 얻는다(오늘의 길).
   */
  static void settle(RuntimeException failure) {
    GrantGate gate = LEADING.get();
    if (gate == null) return;
    LEADING.remove();
    CompletableFuture<Void> mine = gate.inflight.get();
    // 결과를 알리기 전에 비운다 — 그 뒤에 온 요청은 새 선도다
    gate.inflight.compareAndSet(mine, null);
    if (failure == null) mine.complete(null); else mine.completeExceptionally(failure);
  }

  /** 그랜트 자신 — 토큰 · logout 엔드포인트로의 POST. 합류하지도 결과를 알리지도 않는다. */
  static boolean grantRequest(String method, URI uri) {
    return HttpMethod.POST.equals(method)
        && (uri.getRawPath().endsWith(TokenResponseGuard.TOKEN_PATH_SUFFIX) || uri.getRawPath().endsWith(LOGOUT_PATH_SUFFIX));
  }

  private static void join(CompletableFuture<Void> running) throws IOException {
    try {
      running.get();
    } catch (ExecutionException shared) {
      // 선도가 알린 그 예외 그대로({@link #settle} 은 RuntimeException 만 받는다) — RESTEasy 는 요청 필터의 ProcessingException 을
      // 감싸지 않고 넘겨, 기다린 호출의 AdminExceptions.call 이 선도와 같은 종류 · 메시지로 가른다
      throw (RuntimeException) shared.getCause();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("interrupted while waiting for the admin token grant");
    }
  }

  /**
   * 뒤 필터 — 상태가 없다. ⚠️ 그랜트 자신(토큰 엔드포인트로의 요청)도 같은 스레드에서 이 필터를 지난다 — 그것은 아직 결과가 아니다
   * (Kotlin 의 실측: 거기서 알리면 기다린 호출이 풀려 모니터 앞에 줄을 섰다 — 그랜트 다섯). 람다가 아니라 이름 있는 클래스다(Kotlin 의
   * 실측: 람다의 숨은 클래스는 이름으로 적재되지 않는다).
   */
  private static final class After implements ClientRequestFilter {
    @Override
    public void filter(ClientRequestContext request) {
      if (!grantRequest(request.getMethod(), request.getUri())) settle(null);
    }
  }
}
