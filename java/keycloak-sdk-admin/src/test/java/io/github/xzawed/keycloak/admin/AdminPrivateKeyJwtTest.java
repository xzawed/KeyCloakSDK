package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.ClientAuthentication;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * admin 자기 그랜트의 private_key_jwt — 시크릿 없이 admin 이 지어지고(T7), 토큰 엔드포인트로의 POST(그랜트 · 갱신)와 logout POST 가
 * {@code client_assertion_type} · {@code client_assertion} 을 정확히 하나씩 싣는다(Authorization · client_secret 없음 · client_id 는 설정값).
 * 그랜트마다 새 assertion(다른 jti)이고, aud 는 SDK 의 issuer 문자열 하나다(frontendUrl · 공백 realm 포함).
 * admin-client 26.0.13 TokenManager 는 폼을 {@code Form.asMap()} — {@code MultivaluedMap} 엔티티로 보낸다(javap).
 */
class AdminPrivateKeyJwtTest {
  private static final String JWT_BEARER = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

  /** 받은 요청 하나 — 경로 · Authorization 헤더 · 폼. */
  private record Seen(String path, String authorization, Map<String, List<String>> form) {}

  private HttpServer server;
  private final List<Seen> seen = new ArrayList<>();
  private volatile String tokenReply = token(300, null);

  private static String token(int expiresIn, String refresh) {
    return "{\"access_token\":\"eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln\","
        + "\"token_type\":\"Bearer\",\"expires_in\":" + expiresIn
        + (refresh == null ? "" : ",\"refresh_token\":\"" + refresh + "\",\"refresh_expires_in\":600") + "}";
  }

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
    if (path.contains("/protocol/openid-connect/")) {
      synchronized (seen) {
        seen.add(new Seen(path, ex.getRequestHeaders().getFirst("Authorization"), form(body)));
      }
      if (path.endsWith("/logout")) {
        ex.sendResponseHeaders(204, -1);
        ex.close();
        return;
      }
      reply = tokenReply;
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

  static String pem(String name) {
    try (InputStream in = AdminPrivateKeyJwtTest.class.getResourceAsStream("/pkjwt/" + name + ".pem")) {
      return new String(in.readAllBytes(), StandardCharsets.US_ASCII).replace("TESTING KEY", "PRIVATE KEY");
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static PublicKey rsaPublic() throws Exception {
    String body = pem("rsa2048-pub").replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
    return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(body)));
  }

  private String serverUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private KeycloakConfig.Builder base() {
    return KeycloakConfig.builder().serverUrl(serverUrl()).realm("r").clientId("app")
        .clientAuthentication(ClientAuthentication.privateKeyJwt(pem("rsa2048"), "RS256", "kid-a"))
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5));
  }

  private List<Seen> drain() {
    synchronized (seen) {
      List<Seen> out = new ArrayList<>(seen);
      seen.clear();
      return out;
    }
  }

  /** 모양 — 두 필드가 정확히 하나씩 · Authorization · client_secret 없음 · client_id 는 없거나 설정값. 클레임 JSON 을 돌려준다. */
  private static String assertShapeAndVerify(Seen s, String issuer) throws Exception {
    assertNull(s.authorization(), () -> "Authorization 헤더가 있다 — " + s);
    assertFalse(s.form().containsKey("client_secret"), s::toString);
    assertEquals(List.of(JWT_BEARER), s.form().get("client_assertion_type"), s::toString);
    List<String> assertion = s.form().get("client_assertion");
    assertTrue(assertion != null && assertion.size() == 1, s::toString);
    assertTrue(!s.form().containsKey("client_id") || s.form().get("client_id").equals(List.of("app")), s::toString);
    String[] parts = assertion.get(0).split("\\.", -1);
    Base64.Decoder d = Base64.getUrlDecoder();
    Signature sig = Signature.getInstance("SHA256withRSA");
    sig.initVerify(rsaPublic());
    sig.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
    assertTrue(sig.verify(d.decode(parts[2])), "서명이 검증되지 않는다");
    assertEquals("{\"alg\":\"RS256\",\"kid\":\"kid-a\"}", new String(d.decode(parts[0]), StandardCharsets.UTF_8));
    String claims = new String(d.decode(parts[1]), StandardCharsets.UTF_8);
    assertEquals("app", str(claims, "iss"));
    assertEquals("app", str(claims, "sub"));
    assertTrue(claims.contains("\"aud\":\"" + issuer + "\""), claims);  // 문자열 하나 — 배열 아님
    long iat = num(claims, "iat");
    assertEquals(60, num(claims, "exp") - iat);
    assertTrue(Math.abs(iat - Instant.now().getEpochSecond()) <= 5);
    assertFalse(str(claims, "jti").isEmpty());
    return claims;
  }

  private static String str(String json, String name) {
    Matcher m = Pattern.compile("\"" + name + "\":\"([^\"]*)\"").matcher(json);
    assertTrue(m.find(), name);
    return m.group(1);
  }

  private static long num(String json, String name) {
    Matcher m = Pattern.compile("\"" + name + "\":(\\d+)").matcher(json);
    assertTrue(m.find(), name);
    return Long.parseLong(m.group(1));
  }

  // T1 · T3 · T7 — 시크릿 없이 admin 이 지어지고, 그랜트 둘(수명 0 이라 호출마다 다시 그랜트)이 각각 assertion 하나씩, jti 가 다르다.
  @Test void privateKeyJwt_adminSelfGrant_carriesAFreshAssertionOncePerGrant() throws Exception {
    tokenReply = token(0, null);
    try (AdminClient admin = new AdminClient(base().build())) {
      assertEquals(0, admin.users().search(null, 0, 1).size());
      assertEquals(0, admin.users().search(null, 0, 1).size());
    }
    List<Seen> grants = drain();
    assertEquals(2, grants.size(), grants::toString);
    String issuer = serverUrl() + "/realms/r";
    String first = assertShapeAndVerify(grants.get(0), issuer);
    String second = assertShapeAndVerify(grants.get(1), issuer);
    assertEquals(List.of("client_credentials"), grants.get(0).form().get("grant_type"));
    assertNotEquals(str(first, "jti"), str(second, "jti"));
  }

  // T1 — 갱신 그랜트(refresh_token)와 close 의 logout 도 assertion 을 싣는다.
  @Test void privateKeyJwt_adminRefreshAndLogout_carryTheAssertion() throws Exception {
    tokenReply = token(0, "refresh-zq7");
    try (AdminClient admin = new AdminClient(base().build())) {
      admin.users().search(null, 0, 1);
      admin.users().search(null, 0, 1);
    }
    List<Seen> sent = drain();
    String issuer = serverUrl() + "/realms/r";
    assertTrue(sent.stream().anyMatch(s -> List.of("refresh_token").equals(s.form().get("grant_type"))), sent::toString);
    assertTrue(sent.stream().anyMatch(s -> s.path().endsWith("/logout")), sent::toString);
    for (Seen s : sent) assertShapeAndVerify(s, issuer);
  }

  // T2 — aud 는 issuer 다: frontendUrl 이면 공개 주소, realm 조각은 Keycloak 의 iss 인코딩(`my realm` → `my%20realm`).
  @Test void privateKeyJwt_adminAudienceIsTheSdkIssuer_frontendUrlAndEncodedRealm() throws Exception {
    try (AdminClient admin = new AdminClient(base().realm("my realm").frontendUrl("https://login.example.com/").build())) {
      admin.users().search(null, 0, 1);
    }
    List<Seen> grants = drain();
    assertEquals(1, grants.size(), grants::toString);
    assertShapeAndVerify(grants.get(0), "https://login.example.com/realms/my%20realm");
  }
}
