package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * frontendUrl(공개 URL)과 serverUrl(내부 URL)의 분리. Keycloak 26.6 실측(프록시 뒤 · `--hostname` 또는 realm 의 Frontend URL):
 * 토큰 iss 와 인가 엔드포인트는 공개 URL 이고, token · introspection · back-channel logout · JWKS 는 내부 URL 에서 성공한다.
 * 설정하면 issuer · 인가 URL 만 공개 URL 에서 짓고 SDK 가 보내는 요청은 전부 serverUrl 로 간다. 받는 issuer 는 하나뿐이다.
 */
class FrontendUrlTest {
  private static final String INTERNAL = "http://kc-internal.example:8080";
  private static final String PUBLIC = "https://kc-public.example";
  private static final String REALM = "my realm";
  private static final String SEGMENT = "/realms/my%20realm";
  private static final String OC = "/protocol/openid-connect";

  private final List<HttpServer> servers = new ArrayList<>();

  @AfterEach void stop() {
    for (HttpServer s : servers) s.stop(0);
  }

  private static KeycloakConfig config(String serverUrl, String frontendUrl) {
    return KeycloakConfig.builder().serverUrl(serverUrl).frontendUrl(frontendUrl).realm(REALM).clientId("app")
        .clientSecret("secret".toCharArray()).build();
  }

  private static List<String> endpoints(OidcMetadata m) {
    return List.of(m.getIssuer(), m.getAuthorizationEndpoint().toString(), m.getTokenEndpoint().toString(),
        m.getIntrospectionEndpoint().toString(), m.getEndSessionEndpoint().toString(), m.getJwksUri().toString());
  }

  // (a) 미설정 · 정확히 "" — 오늘과 같다(frontendUrl 을 전혀 부르지 않은 설정과 같고, 기대 문자열과도 같다).
  @Test void frontendUrl_unsetOrEmpty_everyEndpointUnchanged() {
    KeycloakConfig plain = KeycloakConfig.builder().serverUrl(INTERNAL + "/").realm(REALM).clientId("app").build();
    String iss = INTERNAL + SEGMENT;
    List<String> today = List.of(iss, iss + OC + "/auth", iss + OC + "/token", iss + OC + "/token/introspect",
        iss + OC + "/logout", iss + OC + "/certs");
    assertEquals(today, endpoints(OidcMetadata.forRealm(plain)));
    assertEquals(today, endpoints(OidcMetadata.forRealm(config(INTERNAL + "/", null))));
    assertEquals(today, endpoints(OidcMetadata.forRealm(config(INTERNAL + "/", ""))));
  }

  // (b) 설정 — issuer · authorization 은 공개 URL, token · introspection · end-session · jwks 는 serverUrl. 정규형도 함께 본다.
  @Test void frontendUrl_set_issuerAndAuthorizationFromFrontend_backChannelFromServerUrl() {
    OidcMetadata m = OidcMetadata.forRealm(config(INTERNAL, "HTTPS://kc-public.example:443/"));
    String front = PUBLIC + SEGMENT;
    String back = INTERNAL + SEGMENT;
    assertEquals(List.of(front, front + OC + "/auth", back + OC + "/token", back + OC + "/token/introspect",
        back + OC + "/logout", back + OC + "/certs"), endpoints(m));
  }

  // (f) 정규형 — `HTTPS://Public.Example:443/` 은 `https://Public.Example` 이다(host 대소문자는 그대로 · 끝 슬래시는 뗀다).
  @Test void frontendUrl_canonicalFormReachesTheIssuer() {
    OidcMetadata m = OidcMetadata.forRealm(config(INTERNAL, "HTTPS://Public.Example:443/"));
    assertEquals("https://Public.Example" + SEGMENT, m.getIssuer());
    assertEquals("https://Public.Example" + SEGMENT + OC + "/auth", m.getAuthorizationEndpoint().toString());
    OidcMetadata padded = OidcMetadata.forRealm(config(INTERNAL, "http://kc-public.example:08481//"));
    assertEquals("http://kc-public.example:8481" + SEGMENT, padded.getIssuer());
  }

  // (c) 브라우저로 보내는 인가 요청 URL 은 공개 인가 엔드포인트로 시작한다.
  @Test void frontendUrl_authorizationRequestUrlStartsWithFrontendEndpoint() {
    KeycloakConfig c = config(INTERNAL, PUBLIC);
    String url = new AuthClient(c, OidcMetadata.forRealm(c))
        .createAuthorizationRequest(URI.create("https://app.example/cb")).getAuthorizationUrl().toString();
    assertTrue(url.startsWith(PUBLIC + SEGMENT + OC + "/auth?"), url);
    assertTrue(url.contains("client_id=app") && url.contains("code_challenge_method=S256"), url);
  }

  // (d) 검증기 — 공개 issuer 의 토큰(액세스 · id_token)은 받고, serverUrl issuer 의 토큰은 거부한다(대체 목록이 없다).
  @Test void frontendUrl_validatorAcceptsFrontendIssuerOnly() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    HttpServer back = startStub(new JWKSet(key.toPublicJWK()).toString(), Collections.synchronizedList(new ArrayList<>()));
    String backUrl = base(back);
    String frontUrl = "http://kc-public.example:18481";
    KeycloakConfig c = config(backUrl, frontUrl);
    AuthClient client = new AuthClient(c, OidcMetadata.forRealm(c));
    String frontIss = frontUrl + SEGMENT;
    String backIss = backUrl + SEGMENT;
    assertEquals(frontIss, client.validate(sign(key, frontIss, "Bearer")).getIssuer());
    assertEquals(frontIss, client.validateIdToken(sign(key, frontIss, "ID")).getIssuer());
    assertThrows(TokenValidationException.class, () -> client.validate(sign(key, backIss, "Bearer")));
    assertThrows(TokenValidationException.class, () -> client.validateIdToken(sign(key, backIss, "ID")));
  }

  // (e) SDK 가 보내는 요청(JWKS · client_credentials · introspection · back-channel logout)은 serverUrl 호스트로만 간다.
  @Test void frontendUrl_backChannelRequestsGoToServerUrlHost() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String jwks = new JWKSet(key.toPublicJWK()).toString();
    List<String> backHits = Collections.synchronizedList(new ArrayList<>());
    List<String> frontHits = Collections.synchronizedList(new ArrayList<>());
    HttpServer back = startStub(jwks, backHits);
    HttpServer front = startStub(jwks, frontHits);
    KeycloakConfig c = config(base(back), base(front));
    AuthClient client = new AuthClient(c, OidcMetadata.forRealm(c));
    assertEquals(base(front) + SEGMENT, client.validate(sign(key, base(front) + SEGMENT, "Bearer")).getIssuer());
    assertEquals("AT", client.clientCredentialsToken().getAccessToken());
    assertTrue(client.introspect("t").isActive());
    client.logout("rt");
    assertEquals(List.of(), frontHits);
    assertTrue(backHits.contains("GET " + SEGMENT + OC + "/certs"), backHits.toString());
    for (String want : List.of("POST " + SEGMENT + OC + "/token", "POST " + SEGMENT + OC + "/token/introspect",
        "POST " + SEGMENT + OC + "/logout")) {
      assertTrue(backHits.contains(want), want + " in " + backHits);
    }
    assertFalse(backHits.isEmpty());
  }

  private static String base(HttpServer s) {
    return "http://127.0.0.1:" + s.getAddress().getPort();
  }

  /** 날것 요청 대상(메서드 + raw path)을 기록하는 스텁 — 경로 끝으로 certs · token · introspect · logout 을 가려 답한다. */
  private HttpServer startStub(String jwks, List<String> hits) throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", ex -> {
      ex.getRequestBody().readAllBytes();
      String raw = ex.getRequestURI().getRawPath();
      hits.add(ex.getRequestMethod() + " " + raw);
      if (raw.endsWith(OC + "/logout")) {
        ex.sendResponseHeaders(204, -1);
        ex.close();
        return;
      }
      String body;
      int status = 200;
      if (raw.endsWith(OC + "/certs")) {
        body = jwks;
      } else if (raw.endsWith(OC + "/token")) {
        body = "{\"access_token\":\"AT\",\"token_type\":\"Bearer\",\"expires_in\":300}";
      } else if (raw.endsWith(OC + "/token/introspect")) {
        body = "{\"active\":true}";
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
    servers.add(server);
    return server;
  }

  private static String sign(RSAKey key, String issuer, String typ) throws Exception {
    SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", typ).claim("azp", "app").issuer(issuer).audience("app")
            .subject("user-1").expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }
}
