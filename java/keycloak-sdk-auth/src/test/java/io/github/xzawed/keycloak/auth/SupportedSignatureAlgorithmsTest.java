package io.github.xzawed.keycloak.auth;
import static org.junit.jupiter.api.Assertions.*;
import com.nimbusds.jose.*; import com.nimbusds.jose.crypto.*;
import com.nimbusds.jose.jwk.*; import com.nimbusds.jose.jwk.gen.*;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.*;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link KeycloakConfig#SUPPORTED_SIGNATURE_ALGORITHMS} 가 Nimbus 에서 어떻게 나오는가 — core 는 Nimbus 를 모르므로 이름으로
 * 적었고, 이 시험이 그 유도(Family.RSA ∪ Family.EC − ES256K)와 각 이름의 실제 서명 · 검증, 뺀 것이 검증되지 않는다는 실측을
 * 잰다. Nimbus 가 OKP(EdDSA) 키를 고르기 시작하거나 JDK 가 secp256k1 을 다시 내면 「뺀 것」 칸이 빨개진다 — 그때 목록을 넓힌다.
 */
class SupportedSignatureAlgorithmsTest {
  private static final String ISS = "https://kc.example.com/realms/r";

  private static JWTClaimsSet claims() {
    return new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(ISS).audience("app").subject("user-1")
        .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build();
  }

  private static KeycloakConfig config(String... algs) {
    return KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app")
        .signatureAlgorithms(algs).build();
  }

  @Test
  void unsupportedSignatureAlgorithm_listIsNimbusRsaAndEcFamiliesWithoutEs256k() {
    Set<String> derived = new LinkedHashSet<>();
    JWSAlgorithm.Family.RSA.forEach(a -> derived.add(a.getName()));
    JWSAlgorithm.Family.EC.forEach(a -> derived.add(a.getName()));
    derived.remove(JWSAlgorithm.ES256K.getName());
    assertEquals(List.copyOf(derived), KeycloakConfig.SUPPORTED_SIGNATURE_ALGORITHMS);
    for (String name : KeycloakConfig.SUPPORTED_SIGNATURE_ALGORITHMS) {
      assertFalse(name.startsWith("HS") || name.equalsIgnoreCase("none"), name);
    }
  }

  /** 목록의 모든 이름은 설정을 지나고, 그 설정의 검증기가 그 알고리즘으로 서명한 진짜 토큰을 받는다. */
  @Test
  void unsupportedSignatureAlgorithm_everyListedValueVerifiesARealToken() throws Exception {
    for (String name : KeycloakConfig.SUPPORTED_SIGNATURE_ALGORITHMS) {
      JWSAlgorithm alg = JWSAlgorithm.parse(name);
      JWK pub;
      JWSSigner signer;
      if (JWSAlgorithm.Family.RSA.contains(alg)) {
        RSAKey k = new RSAKeyGenerator(2048).keyID("k1").generate();
        pub = k.toPublicJWK();
        signer = new RSASSASigner(k);
      } else {
        ECKey k = new ECKeyGenerator(Curve.forJWSAlgorithm(alg).iterator().next()).keyID("k1").generate();
        pub = k.toPublicJWK();
        signer = new ECDSASigner(k);
      }
      SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(alg).keyID("k1").build(), claims());
      jwt.sign(signer);
      JwtValidator v = JwtValidator.withStaticJwks(new JWKSet(pub), ISS, "app",
          JwtValidator.algorithmsOf(config(name)), Duration.ofSeconds(30));
      assertEquals("user-1", v.validate(jwt.serialize()).getSubject(), name);
    }
  }

  /** 뺀 것 — ES256K 는 이 JDK 가 secp256k1 키를 만들지도 읽지도 못한다(Nimbus 의 검증기도 같은 JCA 를 쓴다). */
  @Test
  void unsupportedSignatureAlgorithm_es256kIsNotVerifiableOnThisJdk() {
    JOSEException e = assertThrows(JOSEException.class, () -> new ECKeyGenerator(Curve.SECP256K1).generate());
    assertTrue(e.getMessage().contains("secp256k1"), e.getMessage());
  }

  /**
   * 뺀 것 — EdDSA · Ed25519 · Ed448: JDK 의 Ed25519 로 서명한 진짜 토큰도 키를 고르지 못해 거부된다(Nimbus 의
   * JWSVerificationKeySelector 가 OKP 키를 java 키로 바꾸지 못한다 — 서명은 Tink 없이 손으로 만든다).
   */
  @ParameterizedTest
  @ValueSource(strings = {"EdDSA", "Ed25519"})
  void unsupportedSignatureAlgorithm_okpIsNotVerifiable(String name) throws Exception {
    JWSAlgorithm alg = JWSAlgorithm.parse(name);
    java.security.KeyPair kp = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    byte[] spki = kp.getPublic().getEncoded();
    OctetKeyPair pub = new OctetKeyPair.Builder(Curve.Ed25519,
        Base64URL.encode(Arrays.copyOfRange(spki, spki.length - 32, spki.length))).keyID("k1").build();
    String input = new JWSHeader.Builder(alg).keyID("k1").build().toBase64URL() + "."
        + Base64URL.encode(claims().toString());
    java.security.Signature s = java.security.Signature.getInstance("Ed25519");
    s.initSign(kp.getPrivate());
    s.update(input.getBytes(StandardCharsets.US_ASCII));
    String token = input + "." + Base64URL.encode(s.sign());
    JwtValidator v = JwtValidator.withStaticJwks(new JWKSet(pub), ISS, "app", Set.of(alg), Duration.ofSeconds(30));
    TokenValidationException e = assertThrows(TokenValidationException.class, () -> v.validate(token));
    assertEquals("JWT validation failed: unknown kid", e.getMessage());
  }

  /** 폐기된 공개 입구 forRealm(Set&lt;JWSAlgorithm&gt;) 도 설정과 같은 목록 · 같은 문구로 거부한다. */
  @ParameterizedTest
  @ValueSource(strings = {"rs256", "none", "HS256", "RS265", "EdDSA", "ES256K"})
  @SuppressWarnings("deprecation")
  void unsupportedSignatureAlgorithm_deprecatedForRealmRefusesTheSameNames(String name) {
    KeycloakConfig cfg = config("RS256");
    OidcMetadata md = OidcMetadata.forRealm(cfg);
    Set<JWSAlgorithm> algs = new LinkedHashSet<>(List.of(JWSAlgorithm.RS256, JWSAlgorithm.parse(name)));
    KeycloakConfigException e =
        assertThrows(KeycloakConfigException.class, () -> JwtValidator.forRealm(md, cfg, algs, "app"));
    assertEquals("unsupported signature algorithm: " + name, e.getMessage());
  }

  @Test
  @SuppressWarnings("deprecation")
  void unsupportedSignatureAlgorithm_deprecatedForRealmAcceptsTheListAndANullElementIsRefused() {
    KeycloakConfig cfg = config("RS256");
    OidcMetadata md = OidcMetadata.forRealm(cfg);
    Set<JWSAlgorithm> all = KeycloakConfig.SUPPORTED_SIGNATURE_ALGORITHMS.stream().map(JWSAlgorithm::parse)
        .collect(Collectors.toCollection(LinkedHashSet::new));
    assertEquals(all, JwtValidator.forRealm(md, cfg, all, "app").allowedAlgorithms());
    Set<JWSAlgorithm> withNull = new HashSet<>(Arrays.asList(JWSAlgorithm.RS256, null));
    KeycloakConfigException e =
        assertThrows(KeycloakConfigException.class, () -> JwtValidator.forRealm(md, cfg, withNull, "app"));
    assertEquals("unsupported signature algorithm: null", e.getMessage());
  }

  /** null · 빈 집합 — 고치기 전에는 Nimbus 의 NPE · IAE 가 공개 API 로 샜다(실측). 설정의 빈 목록과 같은 문구다. */
  @Test
  @SuppressWarnings("deprecation")
  void unsupportedSignatureAlgorithm_deprecatedForRealmRefusesANullOrEmptySetAsConfig() {
    KeycloakConfig cfg = config("RS256");
    OidcMetadata md = OidcMetadata.forRealm(cfg);
    for (Set<JWSAlgorithm> algs : Arrays.asList(null, Set.<JWSAlgorithm>of())) {
      KeycloakConfigException e =
          assertThrows(KeycloakConfigException.class, () -> JwtValidator.forRealm(md, cfg, algs, "app"));
      assertEquals("signatureAlgorithms must be non-empty", e.getMessage());
    }
  }
}
