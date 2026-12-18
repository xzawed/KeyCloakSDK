package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.JWEAlgorithm;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * kid 없는 머리는 키 조회 · JWKS 요청 전에 모르는 kid 로 거부한다(등록부 kid-missing-divergent) — Keycloak 은 모든 토큰에 kid 를
 * 쓰고, 재조회는 머리에 kid 를 더하지 못한다. 전에는 Nimbus 가 kid 없이 alg 에 맞는 키를 다 시도해 받았다 — Keycloak 기본 JWKS
 * 모양(RS256 sig 키 + RSA-OAEP enc 키)에서도(실측 2026-12-18).
 */
class KidMissingTest {

  private RSAKey key;
  private com.sun.net.httpserver.HttpServer server;
  private final AtomicInteger hits = new AtomicInteger();
  private AuthClient auth;
  private String iss;

  @BeforeEach void start() throws Exception {
    key = new RSAKeyGenerator(2048).keyID("k1").keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).generate();
    RSAKey enc = new RSAKeyGenerator(2048).keyID("enc1").keyUse(KeyUse.ENCRYPTION).algorithm(JWEAlgorithm.RSA_OAEP_256)
        .generate();
    byte[] body = new JWKSet(List.of(key.toPublicJWK(), enc.toPublicJWK())).toString().getBytes(StandardCharsets.UTF_8);
    server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/realms/r/protocol/openid-connect/certs", ex -> {
      hits.incrementAndGet();
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, body.length);
      try (java.io.OutputStream os = ex.getResponseBody()) {
        os.write(body);
      }
    });
    server.start();
    KeycloakConfig cfg = KeycloakConfig.builder()
        .serverUrl("http://127.0.0.1:" + server.getAddress().getPort()).realm("r").clientId("app").build();
    OidcMetadata md = OidcMetadata.forRealm(cfg);
    iss = md.getIssuer();
    auth = new AuthClient(cfg, md);
  }

  @AfterEach void stop() {
    server.stop(0);
  }

  private JWTClaimsSet claims(String typ) {
    return new JWTClaimsSet.Builder().claim("typ", typ).claim("azp", "app").issuer(iss).audience("app").subject("u")
        .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build();
  }

  private String signed(JWSHeader header, String typ) throws Exception {
    SignedJWT jwt = new SignedJWT(header, claims(typ));
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  @Test void kidMissingIsRefusedOnBothPathsBeforeAnyJwksRequest() throws Exception {
    String access = signed(new JWSHeader.Builder(JWSAlgorithm.RS256).build(), "Bearer");
    String idToken = signed(new JWSHeader.Builder(JWSAlgorithm.RS256).build(), "ID");
    assertEquals("JWT validation failed: unknown kid",
        assertThrows(TokenValidationException.class, () -> auth.validate(access)).getMessage());
    assertEquals("JWT validation failed: unknown kid",
        assertThrows(TokenValidationException.class, () -> auth.validateIdToken(idToken)).getMessage());
    assertEquals(0, hits.get());
  }

  /** 빈 kid 도 kid 가 없는 것이다 — 모르는 kid 로, JWKS 요청 없이. */
  @Test void kidMissingEmptyKidIsRefusedOnBothPathsBeforeAnyJwksRequest() throws Exception {
    String access = signed(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("").build(), "Bearer");
    String idToken = signed(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("").build(), "ID");
    assertTrue(Base64URL.from(access.split("\\.")[0]).decodeToString().contains("\"kid\":\"\""));
    assertEquals("JWT validation failed: unknown kid",
        assertThrows(TokenValidationException.class, () -> auth.validate(access)).getMessage());
    assertEquals("JWT validation failed: unknown kid",
        assertThrows(TokenValidationException.class, () -> auth.validateIdToken(idToken)).getMessage());
    assertEquals(0, hits.get());
  }

  /** Nimbus 는 문자열이 아닌 kid 로 머리를 만들지 않는다 — 손으로 서명한다(RS256 = SHA256withRSA). 머리를 읽을 때 거부된다. */
  @Test void kidMissingNonStringKidIsRefusedBeforeAnyJwksRequest() throws Exception {
    String input = Base64URL.encode("{\"alg\":\"RS256\",\"kid\":7}") + "." + Base64URL.encode(claims("Bearer").toString());
    Signature rsa = Signature.getInstance("SHA256withRSA");
    rsa.initSign(key.toPrivateKey());
    rsa.update(input.getBytes(StandardCharsets.US_ASCII));
    String token = input + "." + Base64URL.encode(rsa.sign());
    assertThrows(TokenValidationException.class, () -> auth.validate(token));
    assertEquals(0, hits.get());
  }

  @Test void kidMissingControlTheNamedKeyIsAccepted() throws Exception {
    assertEquals("u", auth.validate(signed(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(), "Bearer"))
        .getSubject());
    assertEquals("u", auth.validateIdToken(signed(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(), "ID"))
        .getSubject());
  }
}
