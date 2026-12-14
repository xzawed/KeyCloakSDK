package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 아홉 언어 공유 정규형 벡터 — serverUrl → realm {@code r} 의 issuer. Keycloak 26.6.4 의 {@code iss} 에는 대문자 스킴 · 기본 포트
 * (http 80 / https 443) · 0 으로 채운 포트 · userinfo 가 없고, host 대소문자는 그대로다. issuer 는 정확 일치로 대조하므로 전에는
 * {@code HTTP://kc} · {@code http://kc:80} · {@code http://kc:080} 같은 serverUrl 이면 모든 토큰이 거부됐다. 모든 OIDC URL 은
 * 정규형 serverUrl 에서 파생한다(Kotlin {@code ConfigServerUrlCanonicalTest} 동형).
 */
class ConfigServerUrlCanonicalTest {
  private static final String[][] VECTORS = {
      {"HTTP://kc.example.com", "http://kc.example.com/realms/r"},
      {"Https://KC.example.com:443/auth/", "https://KC.example.com/auth/realms/r"},
      {"http://kc.example.com:80", "http://kc.example.com/realms/r"},
      {"https://kc.example.com:443", "https://kc.example.com/realms/r"},
      {"http://kc.example.com:443", "http://kc.example.com:443/realms/r"},
      {"https://kc.example.com:80", "https://kc.example.com:80/realms/r"},
      {"http://kc.example.com:080", "http://kc.example.com/realms/r"},
      {"http://kc.example.com:08080", "http://kc.example.com:8080/realms/r"},
      {"http://KC.Example.COM:8080", "http://KC.Example.COM:8080/realms/r"},
      {"http://[::1]:80", "http://[::1]/realms/r"},
      {"http://[::1]:8080/", "http://[::1]:8080/realms/r"},
      {"HTTP://kc.example.com:80/auth", "http://kc.example.com/auth/realms/r"},
      {"http://kc.example.com:8080/Auth", "http://kc.example.com:8080/Auth/realms/r"},
  };

  private HttpServer server;

  @AfterEach void stop() {
    if (server != null) server.stop(0);
  }

  private static KeycloakConfig config(String serverUrl) {
    return KeycloakConfig.builder().serverUrl(serverUrl).realm("r").clientId("app")
        .clientSecret("secret".toCharArray()).build();
  }

  @Test void configServerUrlCanonical_issuerVectors() {
    List<String> wrong = new ArrayList<>();
    for (String[] v : VECTORS) {
      String got = OidcMetadata.forRealm(config(v[0])).getIssuer();
      if (!v[1].equals(got)) wrong.add("[" + v[0] + "] want " + v[1] + " got " + got);
    }
    assertEquals(List.of(), wrong);
  }

  @Test void configServerUrlCanonical_everyEndpointDerivesFromTheCanonicalForm() {
    OidcMetadata m = OidcMetadata.forRealm(config("Https://KC.example.com:443/auth/"));
    String oc = "https://KC.example.com/auth/realms/r/protocol/openid-connect";
    assertEquals("https://KC.example.com/auth/realms/r", m.getIssuer());
    assertEquals(oc + "/token", m.getTokenEndpoint().toString());
    assertEquals(oc + "/certs", m.getJwksUri().toString());
    assertEquals(oc + "/auth", m.getAuthorizationEndpoint().toString());
    assertEquals(oc + "/token/introspect", m.getIntrospectionEndpoint().toString());
    assertEquals(oc + "/logout", m.getEndSessionEndpoint().toString());
  }

  // 주입 경로(AuthClient(config, metadata)) 끝까지 — 대문자 스킴 · 0 으로 채운 포트의 serverUrl 로도 Keycloak 모양의 iss 를 받는다.
  @Test void configServerUrlCanonical_injectedAuthClientAcceptsTheKeycloakIssuer() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    List<String> targets = startStub(new JWKSet(key.toPublicJWK()).toString());
    int port = server.getAddress().getPort();
    KeycloakConfig c = config("HTTP://127.0.0.1:0" + port + "/");
    AuthClient client = new AuthClient(c, OidcMetadata.forRealm(c));
    String iss = "http://127.0.0.1:" + port + "/realms/r";
    assertEquals(iss, client.validate(sign(key, iss)).getIssuer());
    assertTrue(!targets.isEmpty(), "JWKS 를 조회해야 한다");
    for (String t : targets) assertEquals("GET /realms/r/protocol/openid-connect/certs", t);
  }

  private List<String> startStub(String jwks) throws Exception {
    List<String> targets = Collections.synchronizedList(new ArrayList<>());
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", ex -> {
      ex.getRequestBody().readAllBytes();
      String raw = ex.getRequestURI().getRawPath();
      targets.add(ex.getRequestMethod() + " " + raw);
      int status = raw.endsWith("/protocol/openid-connect/certs") ? 200 : 404;
      byte[] bytes = (status == 200 ? jwks : "{\"error\":\"not found\"}").getBytes(StandardCharsets.UTF_8);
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
