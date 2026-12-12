package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * realm 이름 → Keycloak 의 issuer 조각. Keycloak 26.6 실측: 토큰 iss == 디스커버리 issuer == {@code {server}/realms/} +
 * realm 의 UTF-8 바이트 중 {@code A-Z a-z 0-9 - . _ ~ '} 만 그대로, 나머지 바이트는 대문자 {@code %XX}. 모든 OIDC URL 은 그
 * issuer 에서 파생한다 — 인가 URL 도(전에는 Nimbus {@code toURI()} 가 경로를 디코드해 다시 지어 {@code a/b} 가 날것으로 나갔다).
 */
class RealmIssuerSegmentTest {
  private static final String SERVER = "https://kc.example.com";
  private HttpServer server;

  @AfterEach void stop() {
    if (server != null) server.stop(0);
  }

  /** realm → {@code {server}/realms/} 뒤의 기대 조각. é · 😀 · TAB 은 코드 포인트로 만든다. */
  private static Map<String, String> table() {
    Map<String, String> t = new LinkedHashMap<>();
    t.put("x.y", "x.y");
    t.put("my realm", "my%20realm");
    t.put("r~" + new String(Character.toChars(0xE9)), "r~%C3%A9");
    t.put("s'", "s'");
    t.put("%2e%2e", "%252e%252e");
    t.put("a/b", "a%2Fb");
    t.put("e" + new String(Character.toChars(0x1F600)), "e%F0%9F%98%80");
    t.put("t" + (char) 0x09 + "x", "t%09x");
    return t;
  }

  private static KeycloakConfig config(String serverUrl, String realm, String... scopes) {
    return KeycloakConfig.builder().serverUrl(serverUrl).realm(realm).clientId("app")
        .clientSecret("secret".toCharArray()).scopes(scopes).build();
  }

  @Test void realmIssuerSegment_issuerAndEveryEndpointUseTheKeycloakSegment() {
    List<String> wrong = new ArrayList<>();
    table().forEach((realm, seg) -> {
      OidcMetadata m = OidcMetadata.forRealm(config(SERVER, realm));
      String iss = SERVER + "/realms/" + seg;
      String oc = iss + "/protocol/openid-connect";
      check(wrong, realm, "issuer", iss, m.getIssuer());
      check(wrong, realm, "token", oc + "/token", m.getTokenEndpoint().toString());
      check(wrong, realm, "jwks", oc + "/certs", m.getJwksUri().toString());
      check(wrong, realm, "authorization", oc + "/auth", m.getAuthorizationEndpoint().toString());
      check(wrong, realm, "introspection", oc + "/token/introspect", m.getIntrospectionEndpoint().toString());
      check(wrong, realm, "logout", oc + "/logout", m.getEndSessionEndpoint().toString());
    });
    assertEquals(List.of(), wrong);
  }

  // 인가 URL 은 OIDC 경로(scope 에 openid)와 플레인 OAuth2 경로(openid 없음) 둘 다 같은 조각이어야 한다.
  @Test void realmIssuerSegment_authorizationUrlKeepsTheSegment_bothScopeBranches() {
    List<String> wrong = new ArrayList<>();
    table().forEach((realm, seg) -> {
      String prefix = SERVER + "/realms/" + seg + "/protocol/openid-connect/auth?";
      for (String[] scopes : List.of(new String[] {"openid", "profile"}, new String[] {"profile"})) {
        KeycloakConfig c = config(SERVER, realm, scopes);
        String url = new AuthClient(c, OidcMetadata.forRealm(c))
            .createAuthorizationRequest(URI.create("https://app.example/cb")).getAuthorizationUrl().toString();
        if (!url.startsWith(prefix)) wrong.add(realm + " " + String.join(",", scopes) + ": " + url);
        if (!url.contains("code_challenge_method=S256") || !url.contains("client_id=app")) {
          wrong.add(realm + " " + String.join(",", scopes) + " query: " + url);
        }
      }
    });
    assertEquals(List.of(), wrong);
  }

  @Test void realmIssuerSegment_clientCredentialsTokenRequestTarget() throws Exception {
    List<String> targets = startStub(null);
    for (String realm : List.of("my realm", "%2e%2e")) {
      KeycloakConfig c = config(base(), realm);
      assertEquals("AT", new AuthClient(c, OidcMetadata.forRealm(c)).clientCredentialsToken().getAccessToken(), realm);
    }
    assertEquals(List.of("POST /realms/my%20realm/protocol/openid-connect/token",
        "POST /realms/%252e%252e/protocol/openid-connect/token"), targets);
  }

  // JWKS 조회 대상과 iss 대조를 같은 검증기로 본다 — 인코딩된 iss 는 받고 날것 iss 는 거부한다.
  @Test void realmIssuerSegment_jwksTargetAndValidatorIssuer() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    List<String> targets = startStub(new JWKSet(key.toPublicJWK()).toString());
    KeycloakConfig c = config(base(), "my realm");
    AuthClient client = new AuthClient(c, OidcMetadata.forRealm(c));
    String encoded = base() + "/realms/my%20realm";
    assertEquals(encoded, client.validate(sign(key, encoded)).getIssuer());
    assertThrows(TokenValidationException.class, () -> client.validate(sign(key, base() + "/realms/my realm")));
    assertTrue(!targets.isEmpty(), "JWKS 를 조회해야 한다");
    for (String t : targets) assertEquals("GET /realms/my%20realm/protocol/openid-connect/certs", t);
  }

  private static void check(List<String> wrong, String realm, String what, String want, String got) {
    if (!want.equals(got)) wrong.add(realm + " " + what + ": want " + want + " got " + got);
  }

  private String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  /** 날것 요청 대상(메서드 + raw path)을 기록하는 스텁 — 경로 끝으로 token · certs 를 가려 답한다. */
  private List<String> startStub(String jwks) throws Exception {
    List<String> targets = Collections.synchronizedList(new ArrayList<>());
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", ex -> {
      ex.getRequestBody().readAllBytes();
      String raw = ex.getRequestURI().getRawPath();
      targets.add(ex.getRequestMethod() + " " + raw);
      String body;
      int status = 200;
      if (raw.endsWith("/protocol/openid-connect/token")) {
        body = "{\"access_token\":\"AT\",\"token_type\":\"Bearer\",\"expires_in\":300}";
      } else if (raw.endsWith("/protocol/openid-connect/certs") && jwks != null) {
        body = jwks;
      } else {
        status = 404;
        body = "{\"error\":\"not found\"}";
      }
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(status, bytes.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(bytes);
      }
    });
    server.start();
    return targets;
  }

  private static String sign(RSAKey key, String issuer) throws Exception {
    SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }
}
