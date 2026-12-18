package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * 거부된 JWT 의 오류는 토큰이 고른 값을 싣지 않는다 — 헤더 kid · alg · typ, 클레임 iss · aud · azp · typ 어느 것도 메시지에도 원인
 * 사슬(suppressed 포함)에도 없다. 값마다 CR LF 를 섞은 표지(CANARY)를 심어 공개 입구(AuthClient.validate · validateIdToken)로
 * 넣고, 종류마다 고정 문구가 서로 다르다는 것까지 본다(한 문구로 뭉개지 않는다). 설정에서 온 값(기대 issuer · audience)은 실어도 된다.
 */
class TokenValueEchoTest {

  private static String b64(String json) {
    return Base64URL.encode(json.getBytes(StandardCharsets.UTF_8)).toString();
  }

  private static String signed(RSAKey key, JWSHeader header, JWTClaimsSet claims) throws Exception {
    SignedJWT jwt = new SignedJWT(header, claims);
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  private static JWTClaimsSet.Builder good(String issuer, String typ) {
    return new JWTClaimsSet.Builder().claim("typ", typ).issuer(issuer).audience("app")
        .expirationTime(new Date(System.currentTimeMillis() + 60_000));
  }

  private static JWSHeader.Builder header(String kid) {
    return new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid);
  }

  /** 거부의 메시지 · toString · 원인 사슬(suppressed 포함) 전체 — 순환은 한 번만. */
  private static String everything(Throwable top) {
    StringBuilder all = new StringBuilder(top.toString());
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    Deque<Throwable> todo = new ArrayDeque<>();
    todo.push(top);
    while (!todo.isEmpty()) {
      Throwable t = todo.pop();
      if (!seen.add(t)) continue;
      all.append('\n').append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n').append(t);
      if (t.getCause() != null) todo.push(t.getCause());
      for (Throwable s : t.getSuppressed()) todo.push(s);
    }
    return all.toString();
  }

  @Test void aRejectionQuotesNoValueTheTokenChose() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
    com.sun.net.httpserver.HttpServer server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/realms/r/protocol/openid-connect/certs", ex -> {
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, body.length);
      try (java.io.OutputStream os = ex.getResponseBody()) {
        os.write(body);
      }
    });
    server.start();
    try {
      KeycloakConfig cfg = KeycloakConfig.builder()
          .serverUrl("http://127.0.0.1:" + server.getAddress().getPort()).realm("r").clientId("app").build();
      OidcMetadata md = OidcMetadata.forRealm(cfg);
      String iss = md.getIssuer();
      AuthClient auth = new AuthClient(cfg, md);
      // 캐시를 데운다 — 아래 두 kid 거부가 「강제 재조회 뒤」와 「재조회 제한」 두 갈래를 차례로 밟는다.
      auth.validate(signed(key, header("k1").build(), good(iss, "Bearer").build()));

      String payload = b64(good(iss, "Bearer").build().toString());
      Map<String, Function<AuthClient, Object>> cases = new LinkedHashMap<>();
      String kidAfterRefetch = signed(key, header("KIDCANARY\r\nX").build(), good(iss, "Bearer").build());
      cases.put("unknown kid after refetch", a -> a.validate(kidAfterRefetch));
      String kidRateLimited = signed(key, header("KIDCANARY2\r\nX").build(), good(iss, "Bearer").build());
      cases.put("unknown kid rate-limited", a -> a.validate(kidRateLimited));
      String algRefused = b64("{\"alg\":\"XXALGCANARY\\r\\nINJ\",\"kid\":\"k1\"}") + "." + payload + "." + b64("sig");
      cases.put("alg refused", a -> a.validate(algRefused));
      String headerTyp = signed(key, header("k1").type(new JOSEObjectType("HTYPCANARY\r\nX")).build(),
          good(iss, "Bearer").build());
      cases.put("header typ", a -> a.validate(headerTyp));
      String issMismatch = signed(key, header("k1").build(), good("ISSCANARY\r\nX", "Bearer").build());
      cases.put("iss mismatch", a -> a.validate(issMismatch));
      String audMismatch = signed(key, header("k1").build(), good(iss, "Bearer").audience("AUDCANARY\r\nX").build());
      cases.put("aud mismatch", a -> a.validate(audMismatch));
      String payloadTyp = signed(key, header("k1").build(), good(iss, "TYPCANARY\r\nX").build());
      cases.put("payload typ", a -> a.validate(payloadTyp));
      String azp = signed(key, header("k1").build(), good(iss, "ID").claim("azp", "AZPCANARY\r\nX").build());
      cases.put("id_token azp", a -> a.validateIdToken(azp));

      // 모든 경우를 다 돌고 나서 판정한다 — 어느 경우가 새는지 한 번에 보인다.
      Map<String, String> tops = new LinkedHashMap<>();
      List<String> wrong = new ArrayList<>();
      for (Map.Entry<String, Function<AuthClient, Object>> c : cases.entrySet()) {
        TokenValidationException e = assertThrows(TokenValidationException.class, () -> c.getValue().apply(auth),
            c.getKey());
        String top = e.getMessage();
        if (everything(e).contains("CANARY")) wrong.add(c.getKey() + " quotes the token: " + everything(e));
        if (top.indexOf('\r') >= 0 || top.indexOf('\n') >= 0) wrong.add(c.getKey() + " has CR/LF: " + top);
        tops.put(c.getKey(), top);
      }
      assertAll(
          () -> assertEquals(List.of(), wrong),
          () -> assertEquals(cases.size(), new LinkedHashSet<>(tops.values()).size(), () -> "kinds collapse: " + tops),
          () -> assertEquals(Map.of(
              "unknown kid after refetch", "JWT validation failed: unknown kid",
              "unknown kid rate-limited", "JWT validation failed: unknown kid (refetch rate-limited)",
              "alg refused", "JWT validation failed: algorithm not allowed",
              "header typ", "JWT validation failed: header typ not allowed",
              "iss mismatch", "JWT validation failed: issuer mismatch",
              "aud mismatch", "JWT validation failed: audience mismatch",
              "payload typ", "not an access token (typ is not Bearer or DPoP)",
              "id_token azp", "id_token azp is not this client"), tops));
    } finally {
      server.stop(0);
    }
  }
}
