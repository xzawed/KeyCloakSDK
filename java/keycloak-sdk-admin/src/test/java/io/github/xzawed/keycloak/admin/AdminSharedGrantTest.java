package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;
import io.github.xzawed.keycloak.core.exception.KeycloakTransportException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

/**
 * 동시 파사드 호출은 진행 중인 admin 토큰 그랜트 하나의 결과를 함께 받는다(등록부 java-admin-lane-serializes-grants — Kotlin
 * {@code AdminSharedGrantTest} 와 같은 규칙). keycloak-admin-client 의 {@code TokenManager.getAccessToken()} 은 synchronized 로 그랜트
 * I/O 를 쥔 채 다른 호출자를 세워 두고, 그랜트가 실패하면 기다리던 호출자가 모니터를 얻어 저마다 다시 그랜트했다 — 실패하는 그랜트(D)
 * 앞에서 다섯 호출이 약 5 × D · 그랜트 다섯. 이제 도착한 호출은 진행 중인 그랜트에 합류한다 — 성공이면 같은 토큰, 실패면 같은 종류 ·
 * 메시지의 오류. 끝난 뒤에 온 호출은 새 그랜트를 한다(실패를 기억하지 않는다).
 */
class AdminSharedGrantTest {

  private static final long GRANT_DELAY_MS = 1_000;
  private static final int CALLERS = 5;
  private static final String TOKEN_PATH = "/protocol/openid-connect/token";

  @Test void sharedGrant_fiveCallers_shareOneFailingGrant() throws Exception {
    warmUp();
    try (Idp idp = new Idp(n -> {
      sleep(GRANT_DELAY_MS);
      return new Reply(401, "{\"error\":\"invalid_client\"}");
    }); AdminClient admin = new AdminClient(idp.config())) {
      long started = System.nanoTime();
      List<Object> outcomes = race(admin);
      long elapsed = (System.nanoTime() - started) / 1_000_000;
      System.out.println("[shared grant] failing: " + elapsed + " ms, grants=" + idp.grants.get() + " " + describe(outcomes));
      for (Object o : outcomes) {
        KeycloakAuthException e = assertInstanceOf(KeycloakAuthException.class, o);
        assertEquals("admin token request failed: HTTP 401", e.getMessage());
      }
      assertEquals(1, idp.grants.get(), "IdP 는 그랜트 하나만 봐야 한다");
      assertTrue(elapsed < 2 * GRANT_DELAY_MS, "다섯 호출이 " + elapsed + " ms — 그랜트 하나(" + GRANT_DELAY_MS + " ms)의 두 배를 넘었다");
      assertTrue(idp.bearers.isEmpty(), "토큰 없이 자원 요청이 나갔다 — " + idp.bearers);

      // 끝난 뒤에 온 호출은 새 그랜트를 한다(실패를 기억하지 않는다)
      assertThrows(KeycloakAuthException.class, () -> admin.users().search("a", 0, 10));
      assertEquals(2, idp.grants.get());
    }
  }

  @Test void sharedGrant_fiveCallers_shareOneSuccessfulGrant() throws Exception {
    warmUp();
    try (Idp idp = new Idp(n -> {
      sleep(GRANT_DELAY_MS);
      return new Reply(200, tokenBody("tok" + n, 300));
    }); AdminClient admin = new AdminClient(idp.config())) {
      long started = System.nanoTime();
      List<Object> outcomes = race(admin);
      long elapsed = (System.nanoTime() - started) / 1_000_000;
      System.out.println("[shared grant] success: " + elapsed + " ms, grants=" + idp.grants.get() + " " + idp.bearers);
      for (Object o : outcomes) assertInstanceOf(List.class, o, "호출이 실패했다 — " + o);
      assertEquals(1, idp.grants.get());
      assertEquals(List.of("Bearer tok1", "Bearer tok1", "Bearer tok1", "Bearer tok1", "Bearer tok1"), idp.bearers);
      assertTrue(elapsed < 2 * GRANT_DELAY_MS, "다섯 호출이 " + elapsed + " ms");
    }
  }

  /**
   * 캐시하지 않는 토큰(expires_in 0 — {@link TokenLead})은 {@code getAccessToken()} 을 부를 때마다 다시 부여된다 — 게이트가 그것을 따로 한 번
   * 더 부르면 파사드 호출 하나에 토큰 요청이 둘이다(Kotlin 의 실측 함정). 호출 하나에 토큰 요청 하나여야 한다.
   */
  @Test void sharedGrant_shortLivedToken_oneTokenRequestPerFacadeCall() throws Exception {
    try (Idp idp = new Idp(n -> new Reply(200, tokenBody("tok" + n, 0)));
         AdminClient admin = new AdminClient(idp.config())) {
      admin.users().search("a", 0, 10);
      assertEquals(1, idp.grants.get());
      admin.users().search("a", 0, 10);
      assertEquals(2, idp.grants.get());
      assertEquals(List.of("Bearer tok1", "Bearer tok2"), idp.bearers);
    }
  }

  /** 그랜트 요청 자신은 합류하지 않는다 — {@code raw().tokenManager()} 를 직접 부른 그랜트는 그랜트 하나다. */
  @Test void sharedGrant_directTokenManagerGrant_isOneGrantRequest() throws Exception {
    try (Idp idp = new Idp(n -> new Reply(200, tokenBody("tok" + n, 300)));
         AdminClient admin = new AdminClient(idp.config())) {
      assertEquals("tok1", admin.raw().tokenManager().getAccessToken().getToken());
      assertEquals(1, idp.grants.get());
      admin.users().search("a", 0, 10);
      assertEquals(1, idp.grants.get());
      assertEquals(List.of("Bearer tok1"), idp.bearers);
    }
  }

  /** 합류해 기다리던 호출이 인터럽트되면 그 호출만 곧바로 끝난다 — 선도의 그랜트는 그대로 돌고 그 결과는 선도의 것이다. */
  @Test void sharedGrant_interruptedWaiter_endsAtOnce_andLeavesTheGrantToTheLeader() throws Exception {
    warmUp();
    try (Idp idp = new Idp(n -> {
      sleep(2 * GRANT_DELAY_MS);
      return new Reply(401, "{\"error\":\"invalid_client\"}");
    }); AdminClient admin = new AdminClient(idp.config())) {
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        Future<Object> leader = pool.submit(() -> attempt(admin));
        while (idp.grants.get() == 0) Thread.sleep(10); // 선도가 그랜트 안에 있다
        Thread[] waiterThread = new Thread[1];
        Future<Object> waiter = pool.submit(() -> {
          waiterThread[0] = Thread.currentThread();
          return attempt(admin);
        });
        Thread.sleep(200);
        long started = System.nanoTime();
        waiterThread[0].interrupt();
        Object waited = waiter.get(GRANT_DELAY_MS, TimeUnit.MILLISECONDS);
        long interruptMillis = (System.nanoTime() - started) / 1_000_000;
        assertInstanceOf(KeycloakTransportException.class, waited);
        assertTrue(interruptMillis < GRANT_DELAY_MS / 2, "기다리던 호출의 인터럽트가 " + interruptMillis + " ms — 그랜트를 기다렸다");
        assertInstanceOf(KeycloakAuthException.class, leader.get(10, TimeUnit.SECONDS));
        assertEquals(1, idp.grants.get());
      } finally {
        pool.shutdownNow();
      }
    }
  }

  // ── 도구 ──

  /** 첫 파사드 호출은 RESTEasy 클래스 적재로 0.5 초 남짓을 더 쓴다 — 다른 IdP · 지연 0 으로 미리 치러 아래 시간에 섞이지 않게 한다. */
  private static void warmUp() throws Exception {
    try (Idp warm = new Idp(n -> new Reply(200, tokenBody("w", 300)));
         AdminClient admin = new AdminClient(warm.config())) {
      admin.users().search("a", 0, 10);
    }
  }

  /** CALLERS 개 스레드가 한꺼번에 파사드 호출 하나씩 — 결과(목록 또는 던진 것)를 돌려준다. */
  private static List<Object> race(AdminClient admin) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(CALLERS);
    CyclicBarrier start = new CyclicBarrier(CALLERS);
    try {
      List<Future<Object>> fs = new ArrayList<>();
      for (int i = 0; i < CALLERS; i++) {
        fs.add(pool.submit(() -> {
          start.await();
          return attempt(admin);
        }));
      }
      List<Object> out = new ArrayList<>();
      for (Future<Object> f : fs) out.add(f.get(30, TimeUnit.SECONDS));
      return out;
    } finally {
      pool.shutdownNow();
    }
  }

  private static Object attempt(AdminClient admin) {
    try {
      return admin.users().search("a", 0, 10);
    } catch (RuntimeException e) {
      return e;
    }
  }

  private static String describe(List<Object> outcomes) {
    List<String> out = new ArrayList<>();
    for (Object o : outcomes) out.add(o instanceof Throwable t ? t.getClass().getSimpleName() + "(" + t.getMessage() + ")" : "ok");
    return out.toString();
  }

  private static String tokenBody(String token, int expiresIn) {
    return "{\"access_token\":\"" + token + "\",\"token_type\":\"Bearer\",\"expires_in\":" + expiresIn + "}";
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private record Reply(int status, String body) {}

  /** 그랜트는 {@code grant}(n = 몇 번째 그랜트)가 답하고, 자원 요청은 빈 목록 200 이다 — 그 Bearer 를 적는다. 요청마다 제 스레드다. */
  private static final class Idp implements AutoCloseable {
    final AtomicInteger grants = new AtomicInteger();
    final List<String> bearers = new CopyOnWriteArrayList<>();
    private final HttpServer server;
    private final ExecutorService handlers = Executors.newCachedThreadPool();

    Idp(IntFunction<Reply> grant) throws Exception {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.setExecutor(handlers);
      server.createContext("/", ex -> {
        ex.getRequestBody().readAllBytes();
        Reply reply;
        if (ex.getRequestURI().getPath().endsWith(TOKEN_PATH)) {
          reply = grant.apply(grants.incrementAndGet());
        } else {
          bearers.add(ex.getRequestHeaders().getFirst("Authorization"));
          reply = new Reply(200, "[]");
        }
        byte[] b = reply.body().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(reply.status(), b.length);
        try (OutputStream os = ex.getResponseBody()) {
          os.write(b);
        }
      });
      server.start();
    }

    KeycloakConfig config() {
      return KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
          .realm("r").clientId("svc").clientSecret("s".toCharArray()).build();
    }

    @Override public void close() {
      server.stop(0);
      handlers.shutdownNow();
    }
  }
}
