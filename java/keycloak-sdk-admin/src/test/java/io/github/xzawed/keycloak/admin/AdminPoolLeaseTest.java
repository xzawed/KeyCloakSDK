package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;

import io.github.xzawed.keycloak.core.KeycloakConfig;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * admin 레인의 풀(RESTEasy 기본 경로당 50)을 넘는 동시 호출은 실패하지 않는다 — auth 레인({@code BoundedTransport})과 달리 연결 빌리기에
 * 연결 타임아웃을 걸지 않는다: RESTEasy 의 {@code connectionCheckoutTimeout} 기본이 -1 이라 엔진이 요청 구성에 빌리기 시한을 싣지 않고
 * (HttpClient 는 그때 끝없이 기다린다 · 먼저 빌린 호출은 저마다 응답 마감이 묶는다), 응답 마감은 보낸 때부터다({@link AdminEngine.Exchange}).
 * 연결 1 초 · 읽기 3 초 · 응답 2 초에 60 호출 — 기다린 10 호출도 기다림 2 초 + 응답 2 초로 성공한다(등록부 {@code jvm-transport-50-per-route}).
 * ⚠️ 이 테스트가 단언하는 것은 그 조건의 행동(60 성공)뿐이다 — 빌리기 시한이 -1(끝없음)이라는 것은 javap 로 잰 근거이고 여기서 고정하지
 * 않는다(admin 이 읽기 타임아웃으로 빌려도 이 테스트는 초록이다).
 */
class AdminPoolLeaseTest {

  @Test @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void sixtyConcurrentCalls_overThePerRouteCap_waitForAPoolLease_andSucceed() throws Exception {
    AtomicInteger open = new AtomicInteger();
    AtomicInteger peak = new AtomicInteger();
    com.sun.net.httpserver.HttpServer server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 200);
    server.setExecutor(Executors.newCachedThreadPool(r -> {
      Thread t = new Thread(r);
      t.setDaemon(true);
      return t;
    }));
    server.createContext("/", ex -> {
      ex.getRequestBody().readAllBytes();
      byte[] b;
      if (ex.getRequestURI().getPath().endsWith("/protocol/openid-connect/token")) {
        b = "{\"access_token\":\"tok\",\"token_type\":\"Bearer\",\"expires_in\":300}".getBytes(StandardCharsets.UTF_8);
      } else {
        peak.accumulateAndGet(open.incrementAndGet(), Math::max);
        try {
          Thread.sleep(2_000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        open.decrementAndGet();
        b = "{\"id\":\"u1\",\"username\":\"alice\"}".getBytes(StandardCharsets.UTF_8);
      }
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, b.length);
      try (java.io.OutputStream os = ex.getResponseBody()) {
        os.write(b);
      }
    });
    server.start();
    KeycloakConfig cfg = KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .realm("r").clientId("svc").clientSecret("s".toCharArray())
        .connectTimeout(Duration.ofSeconds(1)).readTimeout(Duration.ofSeconds(3)).build();
    ExecutorService pool = Executors.newFixedThreadPool(60);
    try (AdminClient admin = new AdminClient(cfg)) {
      assertTrue(admin.users().get("u1").isPresent()); // 토큰 · RESTEasy 적재를 데운다
      long start = System.nanoTime();
      List<Future<?>> calls = new ArrayList<>();
      for (int i = 0; i < 60; i++) calls.add(pool.submit(() -> admin.users().get("u1").isPresent()));
      Map<String, Integer> outcomes = new TreeMap<>();
      for (Future<?> call : calls) {
        String outcome;
        try {
          outcome = String.valueOf(call.get(30, TimeUnit.SECONDS));
        } catch (java.util.concurrent.ExecutionException e) {
          Throwable c = e.getCause();
          outcome = c.getClass().getSimpleName() + "(" + c.getMessage() + ")"
              + (c.getCause() == null ? "" : " <- " + c.getCause().getClass().getSimpleName() + "(" + c.getCause().getMessage() + ")");
        }
        outcomes.merge(outcome, 1, Integer::sum);
      }
      long millis = (System.nanoTime() - start) / 1_000_000;
      System.out.println("[AdminPoolLeaseTest] 동시 60 (연결 1 s · 읽기 3 s · 지연 2 s) → " + millis + " ms · 동시 최고 " + peak
          + " · 결말 " + outcomes);
      assertEquals(Map.of("true", 60), outcomes);
    } finally {
      pool.shutdownNow();
      server.stop(0);
    }
  }
}
