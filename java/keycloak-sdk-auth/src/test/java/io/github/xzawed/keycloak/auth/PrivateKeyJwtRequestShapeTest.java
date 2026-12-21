package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.oauth2.sdk.util.URLUtils;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.ClientAuthentication;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * private_key_jwt 요청 모양 — 클라이언트를 밝히는 모든 요청(client_credentials · 코드 교환 · refresh · introspection · logout · 토큰
 * 공급자)이 폼에 {@code client_assertion_type} · {@code client_assertion} 을 하나씩 싣는다: {@code Authorization} 헤더 · {@code client_secret}
 * 없음 · {@code client_id} 는 없거나 설정값. assertion 은 공개 키로 검증되고 aud 는 SDK 의 issuer 문자열 하나(frontendUrl 이면 공개 issuer),
 * exp − iat = 60, 요청마다 새 jti 다.
 */
class PrivateKeyJwtRequestShapeTest {
  private static final String OC = "/realms/r/protocol/openid-connect";
  private static final String TOK = "{\"access_token\":\"t\",\"token_type\":\"Bearer\",\"expires_in\":60}";
  private static final String VERIFIER = "verifier-value-that-is-at-least-43-characters-long";
  private static final String JWT_BEARER = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

  private record Seen(String path, String authorization, String body) {}

  private HttpServer server;
  private final List<Seen> seen = new ArrayList<>();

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
    synchronized (seen) {
      seen.add(new Seen(path, ex.getRequestHeaders().getFirst("Authorization"), body));
    }
    if (path.equals(OC + "/logout")) {
      ex.sendResponseHeaders(204, -1);
      ex.close();
      return;
    }
    String reply = path.equals(OC + "/token/introspect") ? "{\"active\":true}" : TOK;
    byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, bytes.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(bytes);
    }
  }

  static String pem(String name) {
    try (InputStream in = PrivateKeyJwtRequestShapeTest.class.getResourceAsStream("/pkjwt/" + name + ".pem")) {
      return new String(in.readAllBytes(), StandardCharsets.US_ASCII).replace("TESTING KEY", "PRIVATE KEY");
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  static PublicKey publicKey(String name, String type) throws Exception {
    String body = pem(name).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
    return KeyFactory.getInstance(type).generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(body)));
  }

  private String serverUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private KeycloakConfig.Builder base(ClientAuthentication ca) {
    return KeycloakConfig.builder().serverUrl(serverUrl()).realm("r").clientId("app").clientAuthentication(ca)
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5));
  }

  private static AuthClient auth(KeycloakConfig c) {
    return new AuthClient(c, OidcMetadata.forRealm(c));
  }

  private static Map<String, Consumer<AuthClient>> sites() {
    Map<String, Consumer<AuthClient>> m = new LinkedHashMap<>();
    m.put("client_credentials", a -> a.clientCredentialsToken());
    m.put("authorization_code", a -> a.exchangeCode("code-1", URI.create("https://app.example/cb"), VERIFIER));
    m.put("refresh_token", a -> a.refresh("refresh-1"));
    m.put("introspection", a -> a.introspect("access-1"));
    m.put("logout", a -> a.logout("refresh-1"));
    m.put("token provider",
        a -> new ClientCredentialsTokenProvider(a, Clock.systemUTC(), Duration.ofSeconds(30)).getAccessToken());
    return m;
  }

  private Seen only(String site) {
    synchronized (seen) {
      assertEquals(1, seen.size(), () -> site + ": 요청 하나여야 한다 — " + seen);
      Seen s = seen.get(0);
      seen.clear();
      return s;
    }
  }

  /** 모양을 단언하고 assertion 을 돌려준다. */
  private static SignedJWT assertAssertionShape(String site, Seen s) throws Exception {
    Map<String, List<String>> form = URLUtils.parseParameters(s.body());
    assertEquals(List.of(JWT_BEARER), form.get("client_assertion_type"), () -> site + ": " + s);
    List<String> assertion = form.get("client_assertion");
    assertTrue(assertion != null && assertion.size() == 1, () -> site + ": client_assertion 하나 — " + s);
    assertTrue(!form.containsKey("client_id") || form.get("client_id").equals(List.of("app")), () -> site + ": " + s);
    assertFalse(form.containsKey("client_secret"), () -> site + ": client_secret 키가 있다 — " + s);
    assertNull(s.authorization(), () -> site + ": Authorization 헤더가 있다 — " + s);
    return SignedJWT.parse(assertion.get(0));
  }

  /** T2 — 서명 · 머리 · 클레임. aud 는 JSON 에서 문자열 하나다(배열 아님). */
  private static String assertClaims(String site, SignedJWT jwt, JWSVerifier verifier, String alg, String kid,
                                     String issuer) throws Exception {
    assertTrue(jwt.verify(verifier), site);
    assertEquals(alg, jwt.getHeader().getAlgorithm().getName(), site);
    assertEquals(kid, jwt.getHeader().getKeyID(), site);
    Map<String, Object> claims = JSONObjectUtils.parse(jwt.getPayload().toString());
    assertEquals(Set.of("iss", "sub", "aud", "jti", "iat", "exp"), claims.keySet(), site);
    assertEquals("app", claims.get("iss"));
    assertEquals("app", claims.get("sub"));
    assertEquals(issuer, claims.get("aud"), site);  // String — 배열이면 List 다
    long iat = ((Number) claims.get("iat")).longValue();
    assertEquals(60, ((Number) claims.get("exp")).longValue() - iat, site);
    assertTrue(Math.abs(iat - Instant.now().getEpochSecond()) <= 5, site);
    String jti = (String) claims.get("jti");
    assertTrue(jti != null && !jti.isEmpty(), site);
    return jti;
  }

  // T1 · T2 · T3 — 여섯 자리 모두, 같은 자리 두 번이면 jti 가 다르다.
  @Test void privateKeyJwt_everySite_sendsAFreshVerifiableAssertion() throws Exception {
    AuthClient a = auth(base(ClientAuthentication.privateKeyJwt(pem("rsa2048"))).build());
    RSASSAVerifier verifier = new RSASSAVerifier((RSAPublicKey) publicKey("rsa2048-pub", "RSA"));
    Set<String> jtis = new HashSet<>();
    for (Map.Entry<String, Consumer<AuthClient>> site : sites().entrySet()) {
      for (int i = 0; i < 2; i++) {
        site.getValue().accept(a);
        SignedJWT jwt = assertAssertionShape(site.getKey(), only(site.getKey()));
        assertTrue(jtis.add(assertClaims(site.getKey(), jwt, verifier, "RS256", null, serverUrl() + "/realms/r")),
            site.getKey() + ": jti 를 다시 썼다");
      }
    }
    assertEquals(12, jtis.size());
  }

  // T2 — frontendUrl 이 있으면 aud 는 공개 issuer 다(요청은 serverUrl 로 간다).
  @Test void privateKeyJwt_audienceIsTheFrontendIssuer_whenFrontendUrlIsSet() throws Exception {
    AuthClient a = auth(base(ClientAuthentication.privateKeyJwt(pem("rsa2048"), "RS256", "kid-1"))
        .frontendUrl("https://login.example.com/").realm("r").build());
    RSASSAVerifier verifier = new RSASSAVerifier((RSAPublicKey) publicKey("rsa2048-pub", "RSA"));
    a.clientCredentialsToken();
    SignedJWT jwt = assertAssertionShape("client_credentials", only("client_credentials"));
    assertClaims("frontend", jwt, verifier, "RS256", "kid-1", "https://login.example.com/realms/r");
  }

  // T6 — ES256(P-256) · PS256 도 검증되는 assertion 을 낸다.
  @Test void privateKeyJwt_es256AndPs256_produceVerifiableAssertions() throws Exception {
    AuthClient es = auth(base(ClientAuthentication.privateKeyJwt(pem("ec-p256"), "ES256", "es")).build());
    es.introspect("access-1");
    assertClaims("ES256", assertAssertionShape("introspection", only("introspection")),
        new ECDSAVerifier((ECPublicKey) publicKey("ec-p256-pub", "EC")), "ES256", "es", serverUrl() + "/realms/r");
    AuthClient ps = auth(base(ClientAuthentication.privateKeyJwt(pem("rsa2048"), "PS256", null)).build());
    ps.logout("refresh-1");
    Seen s = only("logout");
    assertTrue(URLUtils.parseParameters(s.body()).get("refresh_token").equals(List.of("refresh-1")), s::toString);
    assertClaims("PS256", assertAssertionShape("logout", s),
        new RSASSAVerifier((RSAPublicKey) publicKey("rsa2048-pub", "RSA")), "PS256", null, serverUrl() + "/realms/r");
  }
}
