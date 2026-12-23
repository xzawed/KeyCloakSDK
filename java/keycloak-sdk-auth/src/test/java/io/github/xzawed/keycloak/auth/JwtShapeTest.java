package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * realm 키로 <b>제대로 서명된</b> 토큰의 모양(등록부 jwt-signed-token-divergences) — {@code crit} 머리는 무엇을 부르든 거부하고
 * (RFC 7515 §4.1.11), {@code exp} 는 유한한 JSON 수, {@code iss} 는 문자열, 페이로드는 객체다.
 */
class JwtShapeTest {
  private static final String ISSUER = "https://kc.example.com/realms/r";
  private static final String PLAIN = "{\"alg\":\"RS256\",\"kid\":\"k1\"}";
  private static RSAKey key;

  @BeforeAll static void newKey() throws Exception {
    key = new RSAKeyGenerator(2048).keyID("k1").generate();
  }

  @Test void control_numericExp_isAccepted() {
    for (String exp : new String[] {future(), future() + ".5"}) {
      assertDoesNotThrow(() -> validate(PLAIN, body("\"" + ISSUER + "\"", exp)));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"[\"exp\"]", "[\"b64\"]", "[\"b64\"],\"b64\":true", "[\"b64\"],\"b64\":false", "[]", "[\"x\\r\\nforged\"]"})
  void critHeader_isRefused(String crit) {
    refused("{\"alg\":\"RS256\",\"kid\":\"k1\",\"crit\":" + crit + "}", body("\"" + ISSUER + "\"", future()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"1e400", "-1e400", "\"9999999999\"", "true", "[9999999999]"})
  void expThatIsNotAFiniteNumber_isRefused(String exp) {
    refused(PLAIN, body("\"" + ISSUER + "\"", exp));
  }

  @Test void issArray_isRefused() {
    refused(PLAIN, body("[\"" + ISSUER + "\"]", future()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"7", "\"text\"", "null", "[]"})
  void payloadThatIsNotAnObject_isRefused(String payload) {
    refused(PLAIN, payload);
  }

  private static void refused(String header, String payload) {
    assertThrows(TokenValidationException.class, () -> validate(header, payload));
  }

  private static void validate(String header, String payload) throws Exception {
    Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
    String input = b64.encodeToString(header.getBytes(StandardCharsets.UTF_8)) + "."
        + b64.encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    Signature signature = Signature.getInstance("SHA256withRSA");
    signature.initSign(key.toPrivateKey());
    signature.update(input.getBytes(StandardCharsets.US_ASCII));
    JwtValidator.withStaticJwks(new JWKSet(key.toPublicJWK()), ISSUER, "app", Set.of(JWSAlgorithm.RS256),
        Duration.ofSeconds(30)).validate(input + "." + b64.encodeToString(signature.sign()));
  }

  private static String body(String iss, String exp) {
    return "{\"iss\":" + iss + ",\"aud\":\"app\",\"sub\":\"u\",\"typ\":\"Bearer\",\"exp\":" + exp + "}";
  }

  private static String future() {
    return Long.toString(Instant.now().getEpochSecond() + 300);
  }
}
