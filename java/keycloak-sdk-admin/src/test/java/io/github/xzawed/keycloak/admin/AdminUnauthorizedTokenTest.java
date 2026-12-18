package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;

import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAdminException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * admin 401 뒤의 토큰(등록부 X-01) — Java 는 admin 토큰을 admin-client 의 내장 TokenManager 가 소유한다(SDK 가 주입할 자리가 없다). 이
 * 시험은 그 동작을 잰다: 토큰 A 가 캐시된 채 파사드 요청이 401 을 받으면, 다음 파사드 호출은 새 그랜트를 해 B 를 보내는가, A 를 다시
 * 보내는가. 401 호출의 오류는 그대로이고 그 요청을 다시 보내지 않는다.
 */
class AdminUnauthorizedTokenTest {

  @Test void admin_401_invalidates_theCachedToken_nextCallReGrants() throws Exception {
    AtomicInteger grants = new AtomicInteger();
    AtomicInteger resourceHits = new AtomicInteger();
    List<String> bearers = new CopyOnWriteArrayList<>();
    com.sun.net.httpserver.HttpServer server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", ex -> {
      ex.getRequestBody().readAllBytes();
      int st;
      byte[] b;
      if (ex.getRequestURI().getPath().endsWith("/protocol/openid-connect/token")) {
        int n = grants.incrementAndGet();
        st = 200;
        b = ("{\"access_token\":\"tok" + (char) ('A' + n - 1) + "\",\"token_type\":\"Bearer\",\"expires_in\":300}")
            .getBytes(StandardCharsets.UTF_8);
      } else {
        int n = resourceHits.incrementAndGet();
        bearers.add(ex.getRequestHeaders().getFirst("Authorization"));
        st = n == 2 ? 401 : 200;
        b = (st == 401 ? "{\"error\":\"HTTP 401 Unauthorized\"}" : "{\"id\":\"u1\",\"username\":\"alice\"}")
            .getBytes(StandardCharsets.UTF_8);
      }
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(st, b.length);
      try (java.io.OutputStream os = ex.getResponseBody()) {
        os.write(b);
      }
    });
    server.start();
    KeycloakConfig cfg = KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .realm("r").clientId("svc").clientSecret("s".toCharArray()).build();
    try (AdminClient admin = new AdminClient(cfg)) {
      assertTrue(admin.users().get("u1").isPresent());
      KeycloakAdminException e = assertThrows(KeycloakAdminException.class, () -> admin.users().get("u1"));
      assertEquals(401, e.getStatus());
      assertTrue(admin.users().get("u1").isPresent());
      System.out.println("[admin 401] grants=" + grants.get() + " bearers=" + bearers);
      assertEquals(List.of("Bearer tokA", "Bearer tokA", "Bearer tokB"), bearers,
          "401 뒤 다음 호출은 새 그랜트의 토큰을 보내야 한다 — 같은 요청을 다시 보내지 않는다");
      assertEquals(2, grants.get());
    } finally {
      server.stop(0);
    }
  }
}
