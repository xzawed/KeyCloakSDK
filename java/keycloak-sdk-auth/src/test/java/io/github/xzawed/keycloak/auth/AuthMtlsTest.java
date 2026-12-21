package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.*;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import io.github.xzawed.keycloak.core.exception.KeycloakTransportException;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code KeycloakConfig.sslContext} — 사설 CA 신뢰 + 클라이언트 인증서(mTLS)가 auth 의 모든 송신(토큰 · 교환 · 갱신 · introspection ·
 * logout)과 JWKS 조회에 걸린다. 서버는 시험 CA 가 서명한 클라이언트 인증서를 요구한다. 경우: (1) CA + 신원 → 성공, (2) 미설정 →
 * 실패(서버 인증서를 믿지 않는다 — 오늘의 동작이라 대조군), (3) CA 만 → 핸드셰이크에서 실패. 운송의 풀은 프로세스 하나라
 * ({@code BoundedTransport}), 다른 컨텍스트의 호출이 성공한 mTLS 연결을 빌려 쓰지 않는지도 본다.
 */
class AuthMtlsTest {
  private static final String CLIENT_SUBJECT = "CN=keycloaksdk-test-client";

  private HttpsServer server;
  private final List<String> seen = new CopyOnWriteArrayList<>();   // "<path> <peer>" — 서버까지 온 요청
  private final List<Integer> ports = new CopyOnWriteArrayList<>(); // 토큰 요청의 클라이언트 쪽 포트(연결 재사용)
  private RSAKey signing;
  private String issuer;

  @BeforeEach
  void start() throws Exception {
    signing = new RSAKeyGenerator(2048).keyID("k1").generate();
    byte[] jwks = new JWKSet(signing.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
    server = MtlsFixtures.server();
    server.createContext("/", ex -> {
      HttpsExchange https = (HttpsExchange) ex;
      String path = ex.getRequestURI().getPath();
      seen.add(path + " " + MtlsFixtures.peer(https));
      ex.getRequestBody().readAllBytes();
      String oc = "/realms/r/protocol/openid-connect";
      byte[] body;
      if (path.equals(oc + "/token")) {
        ports.add(ex.getRemoteAddress().getPort());
        body = "{\"access_token\":\"at\",\"token_type\":\"Bearer\",\"expires_in\":300,\"refresh_token\":\"rt\"}"
            .getBytes(StandardCharsets.UTF_8);
      } else if (path.equals(oc + "/token/introspect")) {
        body = "{\"active\":true}".getBytes(StandardCharsets.UTF_8);
      } else if (path.equals(oc + "/certs")) {
        body = jwks;
      } else if (path.equals(oc + "/logout")) {
        ex.sendResponseHeaders(204, -1);
        ex.close();
        return;
      } else {
        ex.sendResponseHeaders(404, -1);
        ex.close();
        return;
      }
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, body.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(body);
      }
    });
    server.start();
    issuer = base() + "/realms/r";
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private String base() {
    return "https://127.0.0.1:" + server.getAddress().getPort();
  }

  private AuthClient client(SSLContext tls) {
    KeycloakConfig cfg = KeycloakConfig.builder().serverUrl(base()).realm("r").clientId("app")
        .clientSecret("s3cret".toCharArray()).expectedAudience("app")
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).sslContext(tls).build();
    return new AuthClient(cfg, OidcMetadata.forRealm(cfg));
  }

  private String accessToken() throws Exception {
    SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().issuer(issuer).audience("app").claim("typ", "Bearer")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(signing));
    return jwt.serialize();
  }

  // ── token lane ────────────────────────────────────────────────────────────────────────────────────────────────

  @Test void mtlsToken_caAndIdentity_succeedsPresentingTheClientCertificate() throws Exception {
    assertEquals("at", client(MtlsFixtures.context(true, "client")).clientCredentialsToken().getAccessToken());
    assertEquals(List.of("/realms/r/protocol/openid-connect/token " + CLIENT_SUBJECT), seen);
  }

  @Test void mtlsToken_unset_failsOnTheUntrustedServerCertificate() {
    assertThrows(KeycloakTransportException.class, () -> client(null).clientCredentialsToken());
    assertEquals(List.of(), seen);
  }

  @Test void mtlsToken_caWithoutIdentity_failsAtTheHandshake() throws Exception {
    AuthClient caOnly = client(MtlsFixtures.context(true, null));
    assertThrows(KeycloakTransportException.class, caOnly::clientCredentialsToken);
    assertEquals(List.of(), seen);
  }

  // 다섯 송신 모두 — 교환 · 그랜트 · 갱신 · introspection · logout — 같은 컨텍스트로 나간다(AuthClient.applyTimeouts 하나).
  @Test void mtlsEveryAuthSend_caAndIdentity_presentsTheClientCertificate() throws Exception {
    AuthClient auth = client(MtlsFixtures.context(true, "client"));
    auth.exchangeCode("code", URI.create("https://app.example/cb"), "v".repeat(43));
    auth.clientCredentialsToken();
    auth.refresh("rt");
    assertTrue(auth.introspect("at").isActive());
    auth.logout("rt");
    assertEquals(5, seen.size(), seen::toString);
    for (String line : seen) assertTrue(line.endsWith(" " + CLIENT_SUBJECT), line);
  }

  // 컨텍스트 하나의 호출들은 연결 하나를 다시 쓴다 — 소켓 팩토리를 요청마다 새로 얻으면 풀의 표식(TlsKey)이 매번 달라 재사용이 사라진다.
  @Test void mtlsToken_sequentialCalls_reuseOneConnection() throws Exception {
    AuthClient auth = client(MtlsFixtures.context(true, "client"));
    auth.clientCredentialsToken();
    auth.clientCredentialsToken();
    auth.clientCredentialsToken();
    assertEquals(3, ports.size());
    assertEquals(1, ports.stream().distinct().count(), () -> "연결을 다시 쓰지 않았다 — 포트 " + ports);
  }

  // 풀은 프로세스 하나다 — 성공한 mTLS 연결이 쉬는 동안 다른 컨텍스트(CA 만 · 미설정)의 호출이 그것을 빌리면 신원 없이 성공한다.
  @Test void mtlsPool_otherContexts_doNotBorrowTheMtlsConnection() throws Exception {
    assertEquals("at", client(MtlsFixtures.context(true, "client")).clientCredentialsToken().getAccessToken());
    assertThrows(KeycloakTransportException.class,
        () -> client(MtlsFixtures.context(true, null)).clientCredentialsToken());
    assertThrows(KeycloakTransportException.class, () -> client(null).clientCredentialsToken());
    assertEquals(1, seen.size(), seen::toString);
  }

  // ── JWKS lane ─────────────────────────────────────────────────────────────────────────────────────────────────

  @Test void mtlsJwks_caAndIdentity_validatesFetchingTheKeysOverMtls() throws Exception {
    assertEquals(List.of("app"), client(MtlsFixtures.context(true, "client")).validate(accessToken()).getAudience());
    assertEquals(List.of("/realms/r/protocol/openid-connect/certs " + CLIENT_SUBJECT), seen);
  }

  @Test void mtlsJwks_unset_failsOnTheUntrustedServerCertificate() throws Exception {
    String token = accessToken();
    assertThrows(TokenValidationException.class, () -> client(null).validate(token));
    assertEquals(List.of(), seen);
  }

  @Test void mtlsJwks_caWithoutIdentity_failsAtTheHandshake() throws Exception {
    String token = accessToken();
    AuthClient caOnly = client(MtlsFixtures.context(true, null));
    assertThrows(TokenValidationException.class, () -> caOnly.validate(token));
    assertEquals(List.of(), seen);
  }

  // ── config ────────────────────────────────────────────────────────────────────────────────────────────────────

  @Test void mtlsConfig_unsetMeansNull_andTheGivenContextIsKept() throws Exception {
    KeycloakConfig.Builder b = KeycloakConfig.builder().serverUrl(base()).realm("r").clientId("app");
    assertNull(b.build().getSslContext());
    SSLContext tls = MtlsFixtures.context(true, "client");
    assertSame(tls, b.sslContext(tls).build().getSslContext());
  }

  @Test void mtlsConfig_uninitialisedContext_isAConfigError() throws Exception {
    SSLContext raw = SSLContext.getInstance("TLS");
    KeycloakConfigException e = assertThrows(KeycloakConfigException.class,
        () -> KeycloakConfig.builder().serverUrl(base()).realm("r").clientId("app").sslContext(raw).build());
    assertEquals("sslContext must be an initialised TLS context", e.getMessage());
    assertNull(e.getCause());
  }
}
