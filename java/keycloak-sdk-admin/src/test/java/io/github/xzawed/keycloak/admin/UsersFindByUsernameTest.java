package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;

import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakConflictException;
import io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * {@link UsersResource#findByUsername} — 정확일치 한 명(Rust {@code find_user_by_username} 이식): {@code GET …/users?exact=true&first=0&max=2
 * &username=<u>}, 0 → 없음 · 1 → 그 사용자 · 2 → 충돌(409 갈래 — 첫째를 고르지 않는다). {@code max=2} 인 까닭: 1 이면 「정확히 1」과 「잘린
 * 목록」을 가를 수 없다. 오류 경계는 {@code search} 와 같다(404 → {@link KeycloakNotFoundException}).
 */
class UsersFindByUsernameTest {
  private static final String USERS = "/admin/realms/r/users";

  private com.sun.net.httpserver.HttpServer server;
  private final List<String> queries = new CopyOnWriteArrayList<>();
  private volatile int status = 200;
  private volatile String body = "[]";

  private AdminClient start() throws Exception {
    server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", ex -> {
      String path = ex.getRequestURI().getPath();
      ex.getRequestBody().readAllBytes();
      byte[] b;
      int st;
      if (path.endsWith("/protocol/openid-connect/token")) {
        st = 200;
        b = "{\"access_token\":\"good\",\"token_type\":\"Bearer\",\"expires_in\":300}".getBytes(StandardCharsets.UTF_8);
      } else {
        queries.add(ex.getRequestMethod() + " " + path + "?" + ex.getRequestURI().getRawQuery());
        st = status;
        b = body.getBytes(StandardCharsets.UTF_8);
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
    return new AdminClient(cfg);
  }

  @AfterEach void stop() {
    if (server != null) server.stop(0);
  }

  @Test void find_by_username_sendsAnExactQueryForTwo() throws Exception {
    try (AdminClient admin = start()) {
      admin.users().findByUsername("al ice%2F");
    }
    assertEquals(1, queries.size(), "요청은 하나다: " + queries);
    String q = queries.get(0);
    assertTrue(q.startsWith("GET " + USERS + "?"), q);
    Map<String, String> params = new TreeMap<>();
    for (String kv : q.substring(q.indexOf('?') + 1).split("&")) {
      int eq = kv.indexOf('=');
      params.put(kv.substring(0, eq), URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8));
    }
    assertEquals(Map.of("exact", "true", "first", "0", "max", "2", "username", "al ice%2F"), params,
        "질의는 정확히 이 넷이다(search 의 부분일치 `search=` 가 아니다): " + q);
  }

  @Test void find_by_username_absent_isEmpty() throws Exception {
    body = "[]";
    try (AdminClient admin = start()) {
      assertEquals(Optional.empty(), admin.users().findByUsername("alice"));
    }
  }

  @Test void find_by_username_one_isThatUser() throws Exception {
    body = "[{\"id\":\"u1\",\"username\":\"alice\"}]";
    try (AdminClient admin = start()) {
      UserRepresentation u = admin.users().findByUsername("alice").orElseThrow();
      assertEquals("u1", u.getId());
      assertEquals("alice", u.getUsername());
    }
  }

  @Test void find_by_username_two_isAConflict_notTheFirst() throws Exception {
    body = "[{\"id\":\"u1\",\"username\":\"alice\"},{\"id\":\"u2\",\"username\":\"alice\"}]";
    try (AdminClient admin = start()) {
      KeycloakConflictException e =
          assertThrows(KeycloakConflictException.class, () -> admin.users().findByUsername("alice"));
      assertEquals(409, e.getStatus());
      assertFalse(String.valueOf(e.getMessage()).contains("alice"), "사용자 이름을 메시지에 싣지 않는다");
      assertFalse(String.valueOf(e.getKeycloakError()).contains("alice"), "사용자 이름을 keycloakError 에 싣지 않는다");
    }
  }

  @Test void find_by_username_errorStatus_isTranslatedLikeSearch() throws Exception {
    status = 404;
    body = "{\"error\":\"Realm not found.\"}";
    try (AdminClient admin = start()) {
      assertThrows(KeycloakNotFoundException.class, () -> admin.users().findByUsername("alice"));
    }
  }
}
