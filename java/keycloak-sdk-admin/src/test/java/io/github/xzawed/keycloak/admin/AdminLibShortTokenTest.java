package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.Time;

/**
 * admin 토큰 캐시의 앞당김 — 수명({@code expires_in})이 시계 스큐(30 초)보다 길면 30 초, 아니면 그 절반(내림)이다(등록부
 * admin-lib-token-min-validity-30 — 다른 공급자의 {@code token-cache-margin-is-clock-skew} 와 같은 규칙, Go {@code cacheLifetime}).
 * keycloak-admin-client 의 {@code TokenManager} 는 고정 30 초({@code DEFAULT_MIN_VALIDITY})를 앞당겨, 수명이 30 초 이하인 토큰을 받자마자
 * 만료로 보았다 — 파사드 호출마다 client-credentials 그랜트가 하나씩 나갔다(실측: expires_in 20 에 호출 둘 · 그랜트 둘).
 *
 * <p>시각은 admin-client 의 시계({@link Time} — 초 단위, 정적 오프셋)를 옮겨 잰다. 오프셋은 경계에서 1 초 넘게 떨어뜨린다 — 그 시계가 초
 * 단위라 그랜트와 다음 호출 사이에 초가 넘어갈 수 있다.
 */
class AdminLibShortTokenTest {

  private static final String TOKEN_PATH = "/protocol/openid-connect/token";

  @AfterEach void resetClock() {
    Time.setOffset(0);
  }

  /** 수명 20 초 — 앞당김 10 초: 10 초 동안 다시 쓰고, 그 뒤에 다시 그랜트한다. */
  @Test void adminLibShortTokenCachedUntilHalfItsLifetime() throws Exception {
    try (Idp idp = new Idp(n -> tokenBody("tok" + n, "20")); AdminClient admin = new AdminClient(idp.config())) {
      admin.users().search("a", 0, 10);
      admin.users().search("a", 0, 10);
      assertEquals(1, idp.grants.get(), "수명 20 초 토큰을 곧바로 다시 그랜트했다");
      Time.setOffset(8);
      admin.users().search("a", 0, 10);
      assertEquals(1, idp.grants.get(), "8 초 뒤(앞당김 10 초 전)에 다시 그랜트했다");
      Time.setOffset(11);
      admin.users().search("a", 0, 10);
      assertEquals(2, idp.grants.get(), "11 초 뒤(수명의 절반 지남)에도 캐시 토큰을 보냈다");
      assertEquals(List.of("Bearer tok1", "Bearer tok1", "Bearer tok1", "Bearer tok2"), idp.bearers);
    }
  }

  /** 수명 30 초(스큐와 같다) — 앞당김 15 초. 스큐 이하는 절반이다. */
  @Test void adminLibShortTokenAtTheSkewUsesHalf() throws Exception {
    try (Idp idp = new Idp(n -> tokenBody("tok" + n, "30")); AdminClient admin = new AdminClient(idp.config())) {
      admin.users().search("a", 0, 10);
      Time.setOffset(13);
      admin.users().search("a", 0, 10);
      assertEquals(1, idp.grants.get(), "13 초 뒤(앞당김 15 초 전)에 다시 그랜트했다");
      Time.setOffset(16);
      admin.users().search("a", 0, 10);
      assertEquals(2, idp.grants.get());
    }
  }

  /** 수명 60 초 — 앞당김은 오늘처럼 30 초다(긴 토큰의 동작은 바뀌지 않는다). */
  @Test void adminLibShortTokenLongTokenKeepsTheThirtySecondLead() throws Exception {
    try (Idp idp = new Idp(n -> tokenBody("tok" + n, "60")); AdminClient admin = new AdminClient(idp.config())) {
      admin.users().search("a", 0, 10);
      Time.setOffset(28);
      admin.users().search("a", 0, 10);
      assertEquals(1, idp.grants.get());
      Time.setOffset(31);
      admin.users().search("a", 0, 10);
      assertEquals(2, idp.grants.get(), "31 초 뒤(앞당김 30 초 지남)에도 캐시 토큰을 보냈다");
    }
  }

  /** 짧은 토큰 뒤에 온 긴 토큰 — 앞당김은 그 응답의 수명에서 다시 정한다(앞 토큰의 앞당김이 남지 않는다). */
  @Test void adminLibShortTokenLeadFollowsEachTokenResponse() throws Exception {
    try (Idp idp = new Idp(n -> tokenBody("tok" + n, n == 1 ? "20" : "60"));
         AdminClient admin = new AdminClient(idp.config())) {
      admin.users().search("a", 0, 10);
      Time.setOffset(11);
      admin.users().search("a", 0, 10); // 그랜트 둘 — 수명 60 초
      assertEquals(2, idp.grants.get());
      Time.setOffset(11 + 28);
      admin.users().search("a", 0, 10);
      assertEquals(2, idp.grants.get());
      Time.setOffset(11 + 31);
      admin.users().search("a", 0, 10);
      assertEquals(3, idp.grants.get(), "60 초 토큰에 앞 토큰의 앞당김(10 초)이 남았다");
    }
  }

  /** 수명 0 · 음수 · 없음은 캐시하지 않는다 — 오늘처럼 호출마다 그랜트한다. */
  @Test void adminLibShortTokenUnknownLifetimeIsNotCached() throws Exception {
    for (String expiresIn : new String[] {"0", "-5", null}) {
      try (Idp idp = new Idp(n -> tokenBody("tok" + n, expiresIn)); AdminClient admin = new AdminClient(idp.config())) {
        admin.users().search("a", 0, 10);
        admin.users().search("a", 0, 10);
        assertEquals(2, idp.grants.get(), "expires_in " + expiresIn + " 을 캐시했다");
      }
    }
  }

  /** 규칙 자체 — 스큐보다 길면 30, 아니면 절반(내림), 0 이하는 30(오늘처럼 캐시하지 않는다). */
  @Test void adminLibShortTokenLeadRule() {
    assertEquals(30, TokenLead.lead(300));
    assertEquals(30, TokenLead.lead(31));
    assertEquals(15, TokenLead.lead(30));
    assertEquals(10, TokenLead.lead(20));
    assertEquals(2, TokenLead.lead(5));
    assertEquals(0, TokenLead.lead(1));
    assertEquals(30, TokenLead.lead(0));
    assertEquals(30, TokenLead.lead(-5));
  }

  // ── 도구 ──

  private static String tokenBody(String token, String expiresIn) {
    return "{\"access_token\":\"" + token + "\",\"token_type\":\"Bearer\""
        + (expiresIn == null ? "" : ",\"expires_in\":" + expiresIn) + "}";
  }

  /** 그랜트는 {@code grant}(n = 몇 번째 그랜트)의 200 본문, 자원 요청은 빈 목록 200 — 그 Bearer 를 적는다. */
  private static final class Idp implements AutoCloseable {
    final AtomicInteger grants = new AtomicInteger();
    final List<String> bearers = new CopyOnWriteArrayList<>();
    private final HttpServer server;

    Idp(IntFunction<String> grant) throws Exception {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", ex -> {
        ex.getRequestBody().readAllBytes();
        String body;
        if (ex.getRequestURI().getPath().endsWith(TOKEN_PATH)) {
          body = grant.apply(grants.incrementAndGet());
        } else {
          bearers.add(ex.getRequestHeaders().getFirst("Authorization"));
          body = "[]";
        }
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, b.length);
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
    }
  }
}
