package io.github.xzawed.keycloak.auth;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.github.xzawed.keycloak.core.TokenSet;
import java.time.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class ClientCredentialsTokenProviderTest {
  @Test void cachesTokenUntilExpiry() {
    AuthClient auth = mock(AuthClient.class);
    Instant future = Instant.parse("2026-07-02T01:00:00Z");
    when(auth.clientCredentialsToken())
        .thenReturn(new TokenSet("tok1", null, null, "Bearer", null, future));
    Clock clock = Clock.fixed(Instant.parse("2026-07-02T00:00:00Z"), ZoneOffset.UTC);
    ClientCredentialsTokenProvider p = new ClientCredentialsTokenProvider(auth, clock, Duration.ofSeconds(30));
    assertEquals("tok1", p.getAccessToken());
    assertEquals("tok1", p.getAccessToken());
    verify(auth, times(1)).clientCredentialsToken();   // 캐시 → 1회만
  }
  @Test void refetchesAfterExpiry() {
    AuthClient auth = mock(AuthClient.class);
    when(auth.clientCredentialsToken())
        .thenReturn(new TokenSet("tok1", null, null, "Bearer", null, Instant.parse("2026-07-02T00:00:10Z")))
        .thenReturn(new TokenSet("tok2", null, null, "Bearer", null, Instant.parse("2026-07-02T02:00:00Z")));
    MovingClock clock = new MovingClock(Instant.parse("2026-07-02T00:00:00Z"));
    ClientCredentialsTokenProvider p = new ClientCredentialsTokenProvider(auth, clock, Duration.ofSeconds(30));
    assertEquals("tok1", p.getAccessToken());  // 만료 임박(10s < skew 30s)이지만 최초 로드 — 앞당김은 그 반(5s)
    clock.now = clock.now.plusSeconds(5);      // 받은 뒤 5s — 앞당김 안이다
    assertEquals("tok2", p.getAccessToken());  // 만료 판정 → 재요청
    verify(auth, times(2)).clientCredentialsToken();
  }

  /** 테스트가 옮기는 시계 — 받은 때(obtained_at)와 그 뒤를 따로 둔다. */
  static final class MovingClock extends Clock {
    Instant now;
    MovingClock(Instant now) { this.now = now; }
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() { return now; }
  }

  // ── short-lived token — 앞당김은 expires_in > skew 일 때만 skew 이고, 아니면 floor(expires_in / 2) 다. 예전에는 expires_in <= skew(30)
  // 인 토큰을 캐시하지 않아 호출마다 새로 부여받았다. ──

  /** 부를 때마다 받은 때(그 시계) + expiresIn 에 만료되는 tok-1, tok-2, … — AuthClient 가 그 시각에 부여받은 것처럼. */
  private static AuthClient grantsLiving(long expiresIn, MovingClock clock, java.util.concurrent.atomic.AtomicInteger calls) {
    AuthClient auth = mock(AuthClient.class);
    when(auth.clientCredentialsToken()).thenAnswer(inv -> new TokenSet("tok-" + calls.incrementAndGet(), null, null, "Bearer", null,
        clock.now.plusSeconds(expiresIn)));
    return auth;
  }

  @Test void shortLivedTokenCachedAcrossTwoCalls() {
    MovingClock clock = new MovingClock(Instant.parse("2026-12-19T00:00:00Z"));
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    ClientCredentialsTokenProvider p =
        new ClientCredentialsTokenProvider(grantsLiving(20, clock, calls), clock, Duration.ofSeconds(30));
    assertEquals("tok-1", p.getAccessToken());
    assertEquals("tok-1", p.getAccessToken());
    assertEquals(1, calls.get(), "expires_in 20 · skew 30 → 앞당김 10s — 캐시된다");
  }

  @Test void shortLivedTokenCachedUntilItsLeadThenRegranted() {
    MovingClock clock = new MovingClock(Instant.parse("2026-12-19T00:00:00Z"));
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    ClientCredentialsTokenProvider p =
        new ClientCredentialsTokenProvider(grantsLiving(20, clock, calls), clock, Duration.ofSeconds(30));
    assertEquals("tok-1", p.getAccessToken());
    clock.now = clock.now.plusSeconds(9);       // 받은 때 + 20 - 10 의 1s 전
    assertEquals("tok-1", p.getAccessToken());
    clock.now = clock.now.plusSeconds(1);       // 받은 때 + 10 — 앞당김을 지났다
    assertEquals("tok-2", p.getAccessToken());
    assertEquals(2, calls.get());
  }

  /** 대조군 — skew 보다 긴 토큰은 앞당김이 skew 그대로다: 60(그대로 30) · 300(반이면 150). */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(longs = {60, 300})
  void shortLivedTokenCachedControlLongerTokenKeepsTheSkewLead(long expiresIn) {
    MovingClock clock = new MovingClock(Instant.parse("2026-12-19T00:00:00Z"));
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    ClientCredentialsTokenProvider p =
        new ClientCredentialsTokenProvider(grantsLiving(expiresIn, clock, calls), clock, Duration.ofSeconds(30));
    assertEquals("tok-1", p.getAccessToken());
    clock.now = clock.now.plusSeconds(expiresIn - 31);   // 받은 때 + expires_in - 30 의 1s 전
    assertEquals("tok-1", p.getAccessToken());
    clock.now = clock.now.plusSeconds(1);
    assertEquals("tok-2", p.getAccessToken());
    assertEquals(2, calls.get());
  }

  // ⚠️ **single-flight 의 "진 쪽"이 검증된 적이 없었다.** 락 안의 `cached == null ||
  // cached.isExpired(...)` 는 네 갈래인데, 위 두 테스트가 (a) 콜드 (b) 만료 후 재요청 (c) 캐시
  // 히트(락 밖 조기반환) 셋만 밟는다. 남은 하나 — **락을 기다리는 동안 다른 스레드가 이미
  // 채워 넣은 경우** — 는 단일 스레드로 도달할 수 없어 미검증이었다(실측: JaCoCo 해당 줄 mb=1).
  // 그 갈래가 뒤집히면 대기하던 스레드가 **방금 받아온 토큰을 버리고 다시 받아온다** — §4 의
  // 캐시/single-flight 불변식이 깨지고, 부하가 걸릴수록 IdP 요청이 증폭된다.
  // 결정적 재현: 첫 호출을 래치로 붙잡아 두 스레드를 락 앞에 줄 세운다.
  @Test void concurrentCallersShareOneFetch() throws Exception {
    AuthClient auth = mock(AuthClient.class);
    Instant future = Instant.parse("2026-07-02T01:00:00Z");
    java.util.concurrent.CountDownLatch bothQueued = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    when(auth.clientCredentialsToken()).thenAnswer(inv -> {
      calls.incrementAndGet();
      // 두 번째 스레드가 락 앞에 붙을 때까지 붙잡아 둔다 — 붙지 않으면 이 갈래에 못 간다.
      assertTrue(bothQueued.await(5, java.util.concurrent.TimeUnit.SECONDS), "second caller never queued");
      return new TokenSet("tok1", null, null, "Bearer", null, future);
    });
    Clock clock = Clock.fixed(Instant.parse("2026-07-02T00:00:00Z"), ZoneOffset.UTC);
    ClientCredentialsTokenProvider p = new ClientCredentialsTokenProvider(auth, clock, Duration.ofSeconds(30));

    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.Future<String> first = pool.submit(p::getAccessToken);
      // 첫 스레드가 fetch 에 들어간 뒤에 둘째를 띄운다.
      while (calls.get() == 0) { Thread.sleep(1); }
      java.util.concurrent.Future<String> second = pool.submit(p::getAccessToken);
      Thread.sleep(50);          // 둘째가 락 앞에 붙을 시간
      bothQueued.countDown();

      assertEquals("tok1", first.get(5, java.util.concurrent.TimeUnit.SECONDS));
      assertEquals("tok1", second.get(5, java.util.concurrent.TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
    }
    verify(auth, times(1)).clientCredentialsToken();   // 둘이 한 번의 fetch 를 나눠 쓴다
  }

  // ── shared grant — 진행 중인 그랜트에 도착한 호출자는 그 결과를 함께 받는다(성공이면 같은 토큰, 실패면 같은 클래스 · 메시지의 오류) ──
  // 락을 그랜트 I/O 너머로 쥐면 실패할 때 기다리던 호출자가 차례로 제 그랜트를 해 k 번째가 k × D 를 기다렸다(5 호출자 · 1 초 실패 그랜트 → 5 초대).

  private static final long GRANT_DELAY_MS = 1_000;
  private static final int CALLERS = 5;

  @Test void sharedGrant_aFailingGrantInFlight_failsAllCallersOnce_withinTwoDelays() throws Exception {
    try (DelayedIdp idp = new DelayedIdp(400, "{\"error\":\"invalid_client\",\"error_description\":\"nope\"}")) {
      ClientCredentialsTokenProvider p = idp.provider();
      List<Object> outcomes = race(p);
      long elapsed = outcomes.size() > CALLERS ? (Long) outcomes.remove(CALLERS) : -1;
      System.out.println("[shared grant] failing: " + elapsed + " ms, grants=" + idp.grants.get());
      assertEquals(1, idp.grants.get(), "IdP 는 그랜트 요청을 정확히 한 번 받아야 한다");
      assertTrue(elapsed < 2 * GRANT_DELAY_MS, "벽시계 " + elapsed + " ms >= 2 × " + GRANT_DELAY_MS + " ms");
      Throwable first = (Throwable) outcomes.get(0);
      for (Object o : outcomes) {
        Throwable t = assertInstanceOf(io.github.xzawed.keycloak.core.exception.KeycloakAuthException.class, o);
        assertEquals(first.getClass(), t.getClass());
        assertEquals(first.getMessage(), t.getMessage());
      }
    }
  }

  @Test void sharedGrant_aSucceedingGrantInFlight_givesAllCallersTheSameToken() throws Exception {
    try (DelayedIdp idp = new DelayedIdp(200,
        "{\"access_token\":\"tok-shared\",\"token_type\":\"Bearer\",\"expires_in\":300}")) {
      ClientCredentialsTokenProvider p = idp.provider();
      List<Object> outcomes = race(p);
      long elapsed = (Long) outcomes.remove(CALLERS);
      System.out.println("[shared grant] success: " + elapsed + " ms, grants=" + idp.grants.get());
      assertEquals(1, idp.grants.get());
      for (Object o : outcomes) assertEquals("tok-shared", o);
      assertTrue(elapsed < 2 * GRANT_DELAY_MS, "벽시계 " + elapsed + " ms");
    }
  }

  /** 실패한 그랜트가 끝난 뒤 도착한 호출자는 새 그랜트를 한다 — 실패를 캐시하지 않는다. */
  @Test void sharedGrant_aCallerAfterAFailedGrant_startsANewGrant() throws Exception {
    try (DelayedIdp idp = new DelayedIdp(400, "{\"error\":\"invalid_client\"}")) {
      ClientCredentialsTokenProvider p = idp.provider();
      assertThrows(io.github.xzawed.keycloak.core.exception.KeycloakAuthException.class, p::getAccessToken);
      assertThrows(io.github.xzawed.keycloak.core.exception.KeycloakAuthException.class, p::getAccessToken);
      assertEquals(2, idp.grants.get());
    }
  }

  /** CALLERS 개 스레드가 한꺼번에 getAccessToken — 결과(토큰 문자열 또는 던진 것)들 뒤에 벽시계(ms)를 붙여 돌려준다. */
  private static List<Object> race(ClientCredentialsTokenProvider p) throws Exception {
    // 데우기 — JVM 의 첫 그랜트는 클래스 적재로 0.4–0.7 초를 더 쓴다(실측 첫 호출 1,386 ms · 다음 1,007–1,015 ms, 지연 1 초). 재는 것은
    // 그랜트가 몇 번 줄 서는가이지 적재가 아니다. 다른 IdP · 지연 0 이라 아래 그랜트 수에 섞이지 않는다.
    try (DelayedIdp warm = new DelayedIdp(400, "{\"error\":\"invalid_client\"}", 0)) {
      assertThrows(RuntimeException.class, warm.provider()::getAccessToken);
    }
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(CALLERS);
    java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(CALLERS);
    try {
      List<java.util.concurrent.Future<Object>> fs = new java.util.ArrayList<>();
      long t0 = System.nanoTime();
      for (int i = 0; i < CALLERS; i++) {
        fs.add(pool.submit(() -> {
          start.await();
          try {
            return (Object) p.getAccessToken();
          } catch (RuntimeException e) {
            return e;
          }
        }));
      }
      List<Object> out = new java.util.ArrayList<>();
      for (java.util.concurrent.Future<Object> f : fs) out.add(f.get(30, java.util.concurrent.TimeUnit.SECONDS));
      out.add((System.nanoTime() - t0) / 1_000_000);
      return out;
    } finally {
      pool.shutdownNow();
    }
  }

  /** 토큰 엔드포인트 하나 — 요청마다 GRANT_DELAY_MS 뒤 정해진 상태 · 본문을 낸다. 서버 쪽은 요청을 줄 세우지 않는다(cached pool). */
  private static final class DelayedIdp implements AutoCloseable {
    final java.util.concurrent.atomic.AtomicInteger grants = new java.util.concurrent.atomic.AtomicInteger();
    private final com.sun.net.httpserver.HttpServer server;
    private final java.util.concurrent.ExecutorService handlers = java.util.concurrent.Executors.newCachedThreadPool();

    DelayedIdp(int status, String body) throws Exception {
      this(status, body, GRANT_DELAY_MS);
    }

    DelayedIdp(int status, String body, long delayMs) throws Exception {
      byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 50);
      server.setExecutor(handlers);
      server.createContext("/realms/r/protocol/openid-connect/token", ex -> {
        grants.incrementAndGet();
        ex.getRequestBody().readAllBytes();
        try {
          Thread.sleep(delayMs);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (java.io.OutputStream os = ex.getResponseBody()) {
          os.write(b);
        }
      });
      server.start();
    }

    ClientCredentialsTokenProvider provider() {
      io.github.xzawed.keycloak.core.KeycloakConfig cfg = io.github.xzawed.keycloak.core.KeycloakConfig.builder()
          .serverUrl("http://127.0.0.1:" + server.getAddress().getPort()).realm("r").clientId("svc")
          .clientSecret("s3cret".toCharArray()).build();
      return new ClientCredentialsTokenProvider(new AuthClient(cfg, OidcMetadata.forRealm(cfg)), Clock.systemUTC(),
          Duration.ofSeconds(30));
    }

    @Override public void close() {
      server.stop(0);
      handlers.shutdownNow();
    }
  }
}
