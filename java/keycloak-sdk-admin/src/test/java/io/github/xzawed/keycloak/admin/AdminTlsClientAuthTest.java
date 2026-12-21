package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.ClientAuthentication;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * admin 자기 그랜트의 시크릿 없는 모양(secretless · tls_client_auth) — tls_client_auth 모드는 admin 생성이 거부하지 않고, 자기
 * client_credentials 그랜트가 폼 {@code client_id} 만 보낸다({@code Authorization} 헤더 · {@code client_secret} 키 없음). admin-client
 * 26.0.13 TokenManager 가 시크릿이 null 이면 그 모양을 낸다. 기본 모드 · 시크릿 없음은 오늘처럼 생성에서 거부하고(KeycloakClientTest
 * 의 admin_withoutClientSecret_throwsKeycloakConfigExceptionLazily 도 고정), 시크릿이 있으면 자리는 오늘 그대로 Basic 이다.
 */
class AdminTlsClientAuthTest {
  private static final String TOKEN_PATH = "/realms/r/protocol/openid-connect/token";
  private static final String SECRET = "zq7adminsecret";
  private static final String TOK = "{\"access_token\":\"eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln\","
      + "\"token_type\":\"Bearer\",\"expires_in\":300}";

  /** 토큰 엔드포인트가 받은 요청 하나 — Authorization 헤더(없으면 null) · 폼. */
  private record Grant(String authorization, Map<String, List<String>> form) {}

  private HttpServer server;
  private final List<Grant> grants = new ArrayList<>();

  @BeforeEach void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", this::handle);
    server.start();
  }

  @AfterEach void stop() {
    server.stop(0);
  }

  private void handle(HttpExchange ex) throws IOException {
    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    String path = ex.getRequestURI().getPath();
    String reply = "[]";
    if (path.equals(TOKEN_PATH)) {
      synchronized (grants) {
        grants.add(new Grant(ex.getRequestHeaders().getFirst("Authorization"), form(body)));
      }
      reply = TOK;
    }
    byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, bytes.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(bytes);
    }
  }

  private static Map<String, List<String>> form(String body) {
    Map<String, List<String>> m = new LinkedHashMap<>();
    for (String pair : body.split("&", -1)) {
      if (pair.isEmpty()) continue;
      int eq = pair.indexOf('=');
      String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
      String v = eq < 0 ? null : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
      m.computeIfAbsent(k, x -> new ArrayList<>()).add(v);
    }
    return m;
  }

  private KeycloakConfig.Builder base() {
    return KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort()).realm("r")
        .clientId("app").connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5));
  }

  private Grant grantOf(KeycloakConfig c) {
    try (AdminClient admin = new AdminClient(c)) {
      assertEquals(0, admin.users().search(null, 0, 1).size());
    }
    synchronized (grants) {
      assertEquals(1, grants.size(), grants::toString);
      return grants.get(0);
    }
  }

  @Test void tlsClientAuth_adminSelfGrant_sendsFormClientIdOnly() {
    Grant g = grantOf(base().clientAuthentication(ClientAuthentication.tlsClientAuth()).build());
    assertNull(g.authorization(), () -> "Authorization 헤더가 있다 — " + g);
    assertEquals(List.of("app"), g.form().get("client_id"), g::toString);
    assertEquals(List.of("client_credentials"), g.form().get("grant_type"), g::toString);
    assertFalse(g.form().containsKey("client_secret"), g::toString);
  }

  @Test void secretless_defaultMode_adminConstructionStillRefuses() {
    KeycloakConfigException e = assertThrows(KeycloakConfigException.class, () -> new AdminClient(base().build()));
    assertEquals("clientSecret is required for admin client-credentials", e.getMessage());
    assertEquals(List.of(), grants);
  }

  @Test void withSecret_adminSelfGrant_keepsBasicPlacement_notSecretless() {
    Grant g = grantOf(base().clientSecret(SECRET.toCharArray()).build());
    assertEquals("Basic " + Base64.getEncoder().encodeToString(("app:" + SECRET).getBytes(StandardCharsets.UTF_8)),
        g.authorization());
    assertFalse(g.form().containsKey("client_secret"), g::toString);
  }
}
