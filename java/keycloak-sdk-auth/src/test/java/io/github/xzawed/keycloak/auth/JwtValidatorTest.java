package io.github.xzawed.keycloak.auth;
import static org.junit.jupiter.api.Assertions.*;
import com.nimbusds.jose.*; import com.nimbusds.jose.crypto.*;
import com.nimbusds.jose.jwk.*; import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class JwtValidatorTest {
  // Keycloak 서버 베이스 URL(realm 경로 제외) — KeycloakConfig 조립에만 쓴다.
  private static final String SERVER_URL = "https://kc.example.com";
  // clientId("app")가 아닌 리소스 서버 audience — expectedAudience 재정의 경로를 exercise한다.
  private static final String API_AUDIENCE = "my-api";

  @Test void validSignedToken_passes() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis()+60000)).build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));
    assertEquals(issuer, v.validate(jwt.serialize()).getIssuer());
  }
  // sub 없는 토큰도 통과하고 getSubject() 는 null 이다 — 부재 표현은 언어마다 갈린다(java · kotlin · python · ruby 는
  // null/None/nil, 나머지 다섯은 ""). 통일은 공개 표면 변경이라 cross-language-surface-divergence 가 소유한다.
  @Test void subAbsent_validates_withNullSubject() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis()+60000)).build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));
    ValidatedToken vt = v.validate(jwt.serialize());
    assertFalse(vt.getClaims().containsKey("sub"));
    assertNull(vt.getSubject());
  }

  @Test void forRealmBuildsRemoteValidatorWithConfiguredJwksRefetch() {
    // JWKSourceBuilder는 지연(lazy) — 구성만으로 네트워크 I/O가 없다. forRealm 전체 경로
    // (retriever + rateLimited(jwksMinRefetch) 배선 + JwtValidator 생성)를 네트워크 없이 커버한다.
    io.github.xzawed.keycloak.core.KeycloakConfig cfg =
        io.github.xzawed.keycloak.core.KeycloakConfig.builder()
            .serverUrl(SERVER_URL).realm("r").clientId("app")
            .jwksMinRefetch(java.time.Duration.ofSeconds(45)).build();
    OidcMetadata md = OidcMetadata.forRealm(cfg);
    JwtValidator v = JwtValidator.forRealm(md, cfg, Set.of(JWSAlgorithm.RS256), "app");
    assertNotNull(v);
  }
  @Test void noneAlg_rejected() {
    JwtValidator v = JwtValidator.withStaticJwks(new JWKSet(), "iss", "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));
    // alg=none 토큰: 헤더 {"alg":"none"} — base64url + "." + payload + "."
    String noneJwt = "eyJhbGciOiJub25lIn0.eyJpc3MiOiJpc3MifQ.";
    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(noneJwt));
  }

  // 실증 검증(non-vacuous): 서명이 없다는 이유만으로 거부되는지 확인하기 위해,
  // claim 검증(issuer/audience/exp)은 모두 통과할 유효한 PlainJWT(alg=none)를 만들어 시도한다.
  // 이 토큰이 만약 수락된다면 그것이 바로 취약점이다 — 반드시 거부되어야 한다.
  @Test void plainJwt_withValidClaims_isRejected_forBeingUnsigned() throws Exception {
    String issuer = "https://kc.example.com/realms/r";
    JwtValidator v = JwtValidator.withStaticJwks(new JWKSet(), issuer, "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    PlainJWT plain = new PlainJWT(new JWTClaimsSet.Builder()
        .issuer(issuer)
        .audience("app")
        .expirationTime(new Date(System.currentTimeMillis() + 60_000))
        .build());
    String serialized = plain.serialize();

    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(serialized));
  }

  // RS256/HS256 alg-confusion 회귀 테스트: 검증기는 RS256만 허용하도록 고정되어 있는데,
  // 공격자가 검증기가 신뢰하는 RSA 공개키 바이트를 그대로 HMAC 비밀키로 재사용해 HS256으로
  // 서명한 토큰을 제시하는 "고전적" 알고리즘 혼동 공격을 시뮬레이션한다(naive verifier가
  // RSA 공개키를 HMAC 키로 재사용하는 경우를 노린 공격). claim은 모두 유효하지만 alg가
  // 허용 집합(RS256)에 없으므로 반드시 거부되어야 한다.
  @Test void hs256TokenSignedWithRsaPublicKeyBytes_rejected_whenValidatorPinnedToRs256() throws Exception {
    RSAKey rsaKey = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(rsaKey.toPublicJWK()), issuer, "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    // 공격자가 검증기에 배포된 RSA 공개키(X.509 인코딩)를 그대로 HMAC 비밀키로 사용한다.
    // 2048비트 RSA 공개키 인코딩은 256비트(32바이트)를 훨씬 상회하므로 HS256에 유효한 키다.
    byte[] secret = rsaKey.toRSAPublicKey().getEncoded();

    SignedJWT hs256Jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.HS256).build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    hs256Jwt.sign(new MACSigner(secret));

    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(hs256Jwt.serialize()));
  }

  // 회귀 테스트: 실제 Keycloak client-credentials 액세스 토큰은 aud가 다중값이다
  // (예: ["it-client", "realm-management"]). 검증기가 exactMatchClaims에 audience를
  // 넣어 완전일치를 요구하면, 기대 audience를 "포함"하지만 다른 값도 함께 있는 정상
  // 토큰이 오탐 거부된다(BadJWTException: JWT aud claim value rejected). 수정 전에는
  // 이 테스트가 실패한다.
  @Test void validate_acceptsMultiValuedAudienceContainingExpected() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer)
            .audience(List.of("app", "realm-management"))
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    ValidatedToken claims = v.validate(jwt.serialize());
    assertEquals(issuer, claims.getIssuer());
    assertTrue(claims.getAudience().containsAll(List.of("app", "realm-management")));
  }

  // 보안 회귀 테스트: aud 포함 검사는 여전히 강제되어야 한다 — 기대 audience를
  // 전혀 포함하지 않는 토큰은 거부된다.
  @Test void validate_rejectsAudienceNotContainingExpected() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer)
            .audience(List.of("someone-else"))
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(jwt.serialize()));
  }

  // config.expectedAudience 미설정(기본): 기대 audience는 clientId — 기존 동작과 완전히 동일하다.
  @Test void expectedAudienceUnset_tokenAudienceWithClientId_passes() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    io.github.xzawed.keycloak.core.KeycloakConfig cfg =
        io.github.xzawed.keycloak.core.KeycloakConfig.builder()
            .serverUrl(SERVER_URL).realm("r").clientId("app").build();
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, cfg.getExpectedAudience(),
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    assertEquals(issuer, v.validate(jwt.serialize()).getIssuer());
  }

  // 미설정 경로의 부정 테스트: clientId를 포함하지 않는 aud는 여전히 거부된다.
  @Test void expectedAudienceUnset_tokenAudienceWithoutClientId_rejected() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    io.github.xzawed.keycloak.core.KeycloakConfig cfg =
        io.github.xzawed.keycloak.core.KeycloakConfig.builder()
            .serverUrl(SERVER_URL).realm("r").clientId("app").build();
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience(API_AUDIENCE)
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, cfg.getExpectedAudience(),
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(jwt.serialize()));
  }

  // config.expectedAudience 설정: 기본 realm(audience 매퍼 없음)이나 리소스 서버 사례 — 토큰의 aud가
  // clientId가 아니라 설정한 값이어야 통과한다.
  @Test void expectedAudienceSet_tokenAudienceWithThatValue_passes() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    io.github.xzawed.keycloak.core.KeycloakConfig cfg =
        io.github.xzawed.keycloak.core.KeycloakConfig.builder()
            .serverUrl(SERVER_URL).realm("r").clientId("app")
            .expectedAudience(API_AUDIENCE).build();
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience(API_AUDIENCE)
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, cfg.getExpectedAudience(),
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    assertTrue(v.validate(jwt.serialize()).getAudience().contains(API_AUDIENCE));
  }

  // 설정 경로의 부정 테스트: expectedAudience를 재정의했으면 clientId만 담은 aud는 더 이상 통과하지
  // 않는다 — 재정의가 실제로 기대값을 바꾼다는 증거(이 테스트가 없으면 fallback 회귀를 못 잡는다).
  @Test void expectedAudienceSet_tokenAudienceWithOnlyClientId_rejected() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    io.github.xzawed.keycloak.core.KeycloakConfig cfg =
        io.github.xzawed.keycloak.core.KeycloakConfig.builder()
            .serverUrl(SERVER_URL).realm("r").clientId("app")
            .expectedAudience(API_AUDIENCE).build();
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, cfg.getExpectedAudience(),
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(jwt.serialize()));
  }

  // expectedAudience 를 정확히 "" 로 두면 미설정과 같다 — 액세스 토큰 validate 는 clientId 를 기대한다(전에는 "" 를 그대로
  // 기대해 모든 정상 토큰이 거부됐다). 대조군: aud 에 clientId 가 없는 토큰은 여전히 거부된다. 운영 경로는
  // AuthClient 의 forRealm(…, config.getExpectedAudience()) 이고 이 시험은 같은 값을 주입 검증기에 넘긴다.
  @Test void expectedAudienceEmpty_validateExpectsClientId() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    io.github.xzawed.keycloak.core.KeycloakConfig cfg =
        io.github.xzawed.keycloak.core.KeycloakConfig.builder()
            .serverUrl(SERVER_URL).realm("r").clientId("app").expectedAudience("").build();
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, cfg.getExpectedAudience(),
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));
    SignedJWT withClientId = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience(List.of("app", "realm-management"))
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    withClientId.sign(new RSASSASigner(key));
    SignedJWT withoutClientId = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience(API_AUDIENCE)
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    withoutClientId.sign(new RSASSASigner(key));

    assertTrue(v.validate(withClientId.serialize()).getAudience().contains("app"));
    assertThrows(TokenValidationException.class, () -> v.validate(withoutClientId.serialize()));
  }

  // 부정 테스트(PR6): 만료된 토큰은 서명이 유효해도 거부돼야 한다 — 이 테스트가 없으면 exp
  // 검증(DefaultJWTClaimsVerifier)이 사라져도 나머지 테스트가 전부 통과한다(감사 test-quality).
  @Test void expiredToken_rejected() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis() - 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(jwt.serialize()));
  }

  // 부정 테스트(PR6): 기대 issuer와 다른 issuer의 토큰은 거부돼야 한다(exact match).
  @Test void wrongIssuer_rejected() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String realIssuer = "https://kc.example.com/realms/r";
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer("https://evil.example.com/realms/r").audience("app")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), realIssuer, "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(jwt.serialize()));
  }

  // 부정 테스트(PR6): JWKS의 키와 다른 키로 서명된 토큰(서명 변조)은 kid가 맞아도 거부돼야 한다.
  @Test void tamperedSignature_rejected() throws Exception {
    RSAKey signingKey = new RSAKeyGenerator(2048).keyID("k1").generate();
    RSAKey jwksKey = new RSAKeyGenerator(2048).keyID("k1").generate(); // 검증기에 배포된 다른 키(같은 kid)
    String issuer = "https://kc.example.com/realms/r";
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(signingKey)); // signingKey로 서명
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(jwksKey.toPublicJWK()), issuer, "app", // 검증기는 jwksKey를 신뢰
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(jwt.serialize()));
  }

  // ── 릴리스 전 감사 후속: 구현만 있고 테스트가 없던 3개 불변식 ──
  // exp 필수 · 클록 스큐 경계 · JWKS 재조회 rate-limit(행동). 앞의 둘은 JwtValidator 생성자의
  // `Set.of("exp")`/`setMaxClockSkew`가, 셋째는 forRealm의 `.rateLimited(...)`가 대상이다.

  /** 서명된 토큰이라도 exp가 없으면 거부된다 — 무만료 토큰 방지(Node/Go/Rust/Python 동형). */
  @Test void missingExp_rejected() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        // expirationTime을 넣지 않는다 — 나머지 클레임은 전부 정상이라, 거부된다면 그 이유는 exp 부재뿐이다.
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app").build());
    jwt.sign(new RSASSASigner(key));
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(jwt.serialize()));
  }

  /**
   * 클록 스큐 경계 — 스큐 안에서 만료된 토큰은 통과하고, 밖에서 만료된 토큰은 거부된다.
   * 두 단언이 한 쌍이어야 의미가 있다: 통과 케이스만 있으면 "스큐가 무한대"여도 통과하고,
   * 거부 케이스만 있으면 "스큐가 0"이어도 통과한다. 쌍으로 두어야 설정값이 실제로 배선됐음이 증명된다.
   */
  @Test void clockSkewBoundary_withinPasses_beyondRejected() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    java.time.Duration skew = java.time.Duration.ofSeconds(30);
    JwtValidator v = JwtValidator.withStaticJwks(
        new JWKSet(key.toPublicJWK()), issuer, "app", Set.of(JWSAlgorithm.RS256), skew);

    assertEquals(issuer, v.validate(signExpiredSecondsAgo(key, issuer, 10)).getIssuer(),
        "스큐(30s) 안에서 10초 전 만료된 토큰은 통과해야 한다");
    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
        () -> v.validate(signExpiredSecondsAgo(key, issuer, 90)),
        "스큐(30s) 밖에서 90초 전 만료된 토큰은 거부되어야 한다");
  }

  private static String signExpiredSecondsAgo(RSAKey key, String issuer, long secondsAgo)
      throws Exception {
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis() - secondsAgo * 1000)).build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  /**
   * DoS-safe JWKS 재조회(행동 검증). 기존 {@code forRealmBuildsRemoteValidatorWithConfiguredJwksRefetch}는
   * 구성만 확인해 rate-limit이 실제로 걸리는지는 증명하지 못했다 — `.rateLimited(...)` 한 줄을 지워도
   * 통과한다. 여기서는 JDK 내장 HTTP 서버로 실제 JWKS를 서빙하고 **요청 수를 센다**(새 의존성 없음).
   *
   * ⚠️ 대조군이 핵심이다(Node의 같은 교훈 — `.claude/rules/node.md`). rate-limit이 사라져도
   * "히트가 토큰 수보다 적다"는 단언은 캐시 때문에 여전히 통과할 수 있다. 그래서 rate-limit을
   * 사실상 끈 검증기(간격 0)를 나란히 돌려 **히트가 유의미하게 늘어나는지**까지 확인한다.
   */
  @Test void jwksRefetch_isRateLimited_provenByHitCount() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("served-kid").generate();
    java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
    com.sun.net.httpserver.HttpServer server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    server.createContext("/realms/r/protocol/openid-connect/certs", ex -> {
      hits.incrementAndGet();
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, body.length);
      try (java.io.OutputStream os = ex.getResponseBody()) { os.write(body); }
    });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      int attempts = 8;

      // ⚠️ 간격은 캐시 TTL(JwtValidator.JWKS_MAX_AGE_SECONDS)보다 작아야 한다 — 그 이상이면 JWKSourceBuilder가
      // IllegalStateException을 던진다(아래 jwksMinRefetch_atOrAboveCacheTtl_isRejectedAsConfigError 참고).
      int limited = countJwksHitsForUnknownKids(base, java.time.Duration.ofMinutes(2), attempts, hits, key);
      int unlimited = countJwksHitsForUnknownKids(base, java.time.Duration.ZERO, attempts, hits, key);

      assertTrue(limited < attempts,
          "rate-limit이 걸리면 미해결 kid " + attempts + "건이 JWKS를 " + attempts
              + "번 때리지 않아야 한다 — 실제 " + limited);
      assertTrue(unlimited > limited,
          "대조군(간격 0)이 rate-limit 적용본보다 많이 조회해야 이 테스트가 rate-limit을 실제로 "
              + "증명한다 — limited=" + limited + " unlimited=" + unlimited);
    } finally {
      server.stop(0);
    }
  }

  /**
   * jwksMinRefetch가 캐시 TTL(JwtValidator.JWKS_MAX_AGE_SECONDS, 300초) 이상이면 SDK 설정 오류로 거부된다.
   * 이 경계는 위 rate-limit 테스트를 쓰다 발견했다 — 고치기 전에는 Nimbus의 `IllegalStateException`이
   * `forRealm`에서 그대로 새어나와, 공개 API에 하위 라이브러리 예외가 노출됐다(§4 위반).
   * 구성 자체를 거부하는 것은 정당하다: 캐시가 만료돼도 rate-limit이 재조회를 막으면 JWKS를
   * 영영 갱신할 수 없다. 다만 진단은 SDK 타입으로, 한계값을 담아 돌려준다.
   */
  @Test void jwksMinRefetch_atOrAboveCacheTtl_isRejectedAsConfigError() {
    io.github.xzawed.keycloak.core.KeycloakConfig cfg =
        io.github.xzawed.keycloak.core.KeycloakConfig.builder()
            .serverUrl(SERVER_URL).realm("r").clientId("app")
            .jwksMinRefetch(java.time.Duration.ofMinutes(10)).build();
    OidcMetadata md = OidcMetadata.forRealm(cfg);

    io.github.xzawed.keycloak.core.exception.KeycloakConfigException ex =
        assertThrows(io.github.xzawed.keycloak.core.exception.KeycloakConfigException.class,
            () -> JwtValidator.forRealm(md, cfg, Set.of(JWSAlgorithm.RS256), "app"));
    assertTrue(ex.getMessage().contains("jwksMinRefetch"),
        "진단 메시지는 어떤 설정이 문제인지 말해야 한다: " + ex.getMessage());
  }

  /**
   * 기형 JWKS(base64url이 아닌 modulus)는 raw 예외가 아니라 SDK 타입 오류로 나와야 한다.
   * PHP 자매 구현에서 이 클래스가 일반 리뷰를 뚫고 Critical(경계 미변환 예외 누출)로 배포된 전례가 있다.
   * 동형 최소집합 5번 — Java에는 이 프로브가 없었다(감사 실측).
   */
  @Test void malformedJwks_yieldsSdkError_notRawException() throws Exception {
    byte[] body = ("{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"k1\",\"use\":\"sig\",\"alg\":\"RS256\","
        + "\"n\":\"!!!not-base64!!!\",\"e\":\"AQAB\"}]}")
        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    com.sun.net.httpserver.HttpServer server = jwksServer(body, null);
    try {
      io.github.xzawed.keycloak.core.KeycloakConfig cfg = localConfig(server);
      OidcMetadata md = OidcMetadata.forRealm(cfg);
      JwtValidator v = JwtValidator.forRealm(md, cfg, Set.of(JWSAlgorithm.RS256), "app");
      RSAKey signing = new RSAKeyGenerator(2048).keyID("k1").generate();
      SignedJWT jwt = signWith(signing, md.getIssuer(), "k1");

      assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
          () -> v.validate(jwt.serialize()));
    } finally {
      server.stop(0);
    }
  }

  /**
   * 위조 서명 + **알려진** kid는 JWKS 재조회를 전혀 유발하면 안 된다(동형 최소집합 4번).
   * 미해결 kid는 rate-limited 재조회를 유발하지만(키 회전 대응), 서명만 바꾼 토큰까지 재조회를
   * 유발하면 공격자가 서명 바이트만 바꿔가며 IdP를 때릴 수 있다 — 재조회 증폭 경로가 열린다.
   * Python·Go·Rust·Ruby는 이미 고정돼 있었고 Java에는 없었다(감사 실측).
   */
  @Test void forgedSignatureWithKnownKid_doesNotRefetchJwks() throws Exception {
    RSAKey served = new RSAKeyGenerator(2048).keyID("k1").generate();
    RSAKey attacker = new RSAKeyGenerator(2048).keyID("k1").generate(); // 같은 kid, 다른 키
    java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
    com.sun.net.httpserver.HttpServer server = jwksServer(
        new JWKSet(served.toPublicJWK()).toString()
            .getBytes(java.nio.charset.StandardCharsets.UTF_8), hits);
    try {
      io.github.xzawed.keycloak.core.KeycloakConfig cfg = localConfig(server);
      OidcMetadata md = OidcMetadata.forRealm(cfg);
      JwtValidator v = JwtValidator.forRealm(md, cfg, Set.of(JWSAlgorithm.RS256), "app");

      // 워밍업: 정상 토큰 1건으로 JWKS를 실제로 받아둔다(그래야 이후 증가분이 '재조회'를 뜻한다).
      assertEquals(md.getIssuer(), v.validate(signWith(served, md.getIssuer(), "k1").serialize()).getIssuer());
      int afterWarmup = hits.get();
      assertTrue(afterWarmup > 0, "워밍업이 JWKS를 실제로 조회했어야 이 테스트가 의미를 갖는다");

      for (int i = 0; i < 8; i++) {
        final String forged = signWith(attacker, md.getIssuer(), "k1").serialize();
        assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
            () -> v.validate(forged));
      }
      assertEquals(afterWarmup, hits.get(),
          "위조 서명(알려진 kid)은 JWKS 재조회를 유발하면 안 된다 — 서명위조 DoS 증폭 경로");
    } finally {
      server.stop(0);
    }
  }

  /** 지정한 바디를 /certs로 서빙하는 로컬 HTTP 서버. hits가 non-null이면 요청 수를 센다. */
  private static com.sun.net.httpserver.HttpServer jwksServer(
      byte[] body, java.util.concurrent.atomic.AtomicInteger hits) throws Exception {
    com.sun.net.httpserver.HttpServer server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/realms/r/protocol/openid-connect/certs", ex -> {
      if (hits != null) hits.incrementAndGet();
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, body.length);
      try (java.io.OutputStream os = ex.getResponseBody()) { os.write(body); }
    });
    server.start();
    return server;
  }

  private static io.github.xzawed.keycloak.core.KeycloakConfig localConfig(
      com.sun.net.httpserver.HttpServer server) {
    return io.github.xzawed.keycloak.core.KeycloakConfig.builder()
        .serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .realm("r").clientId("app").build();
  }

  private static SignedJWT signWith(RSAKey key, String issuer, String kid) throws Exception {
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid).build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    return jwt;
  }

  /** 위조(미해결) kid 토큰을 연속 주입하고 그동안 JWKS 엔드포인트가 몇 번 조회됐는지 센다. */
  private static int countJwksHitsForUnknownKids(String baseUrl, java.time.Duration minRefetch,
      int attempts, java.util.concurrent.atomic.AtomicInteger hits, RSAKey signingKey)
      throws Exception {
    io.github.xzawed.keycloak.core.KeycloakConfig cfg =
        io.github.xzawed.keycloak.core.KeycloakConfig.builder()
            .serverUrl(baseUrl).realm("r").clientId("app").jwksMinRefetch(minRefetch).build();
    OidcMetadata md = OidcMetadata.forRealm(cfg);
    JwtValidator v = JwtValidator.forRealm(md, cfg, Set.of(JWSAlgorithm.RS256), "app");
    hits.set(0);
    for (int i = 0; i < attempts; i++) {
      SignedJWT jwt = new SignedJWT(
          new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("forged-" + i).build(), // 매번 다른 미해결 kid
          new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(md.getIssuer()).audience("app")
              .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
      jwt.sign(new RSASSASigner(signingKey));
      final String serialized = jwt.serialize();
      assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
          () -> v.validate(serialized), "미해결 kid 토큰은 항상 거부되어야 한다");
    }
    return hits.get();
  }

  // withAudience 는 요구 aud 만 바꾼 **새** 검증기를 준다 — 원본(validate() 의 액세스 검증기)의 기대값은 그대로다.
  // 교환이 id_token 을 clientId 로 검증한 뒤에도 액세스 검증이 재정의를 계속 쓰는 근거다. id_token 검증기에 주는 토큰은
  // Keycloak 의 id_token 처럼 typ "ID" 를 싣는다(그 검증기는 그 밖의 typ 을 거부한다) — 두 거부는 aud 검사의 것이다(종류 검사보다
  // 앞 — 메시지까지 본다).
  @Test void withAudience_changesOnlyTheRequiredAudience_andLeavesTheOriginal() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    JwtValidator access = JwtValidator.withStaticJwks(new JWKSet(key.toPublicJWK()), issuer, API_AUDIENCE,
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));
    JwtValidator id = access.withAudience("app");
    String idForApp = signedFor(key, issuer, List.of("app"), c -> c.claim("typ", "ID"));
    String idForApi = signedFor(key, issuer, List.of(API_AUDIENCE), c -> c.claim("typ", "ID"));
    String forApp = signedFor(key, issuer, "app");
    String forApi = signedFor(key, issuer, API_AUDIENCE);

    assertEquals(List.of("app"), id.validate(idForApp).getAudience());
    assertEquals("JWT validation failed: audience mismatch", assertThrows(TokenValidationException.class,
        () -> id.validate(idForApi)).getMessage());
    assertEquals(List.of(API_AUDIENCE), access.validate(forApi).getAudience());
    assertEquals("JWT validation failed: audience mismatch", assertThrows(TokenValidationException.class,
        () -> access.validate(forApp)).getMessage());
  }

  private static String signedFor(RSAKey key, String issuer, String audience) throws Exception {
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience(audience)
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  // ── 받는 토큰의 길이 상한(JWT_MAX_BYTES) — 분해·디코드·JWKS 적재보다 먼저 거부한다 ──
  // Nimbus 는 서명을 보기 전에 헤더(JWTParser)와 클레임(DefaultJWTProcessor)을 JSON 으로 푼다. 상한은 그 앞이다.

  /**
   * T1 — 상한 + 1 의 쓰레기는 상한으로 거부된다. 메시지의 「exceeds」 가 순서의 증거다: 디코드가 먼저였다면 형식 오류로
   * 먼저 실패해 그 말이 없다. 진입점 셋(검증기 · AuthClient 파사드 · 코드 교환이 부르는 id_token 검증 requireValidNonce)을
   * 모두 **콜드** 검증기로 부르고 JWKS 요청이 0 건임을 센다.
   */
  @Test void overCapToken_isRejectedBeforeDecoding_onEveryEntryPoint_withoutAJwksRequest() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
    com.sun.net.httpserver.HttpServer server = jwksServer(
        new JWKSet(key.toPublicJWK()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), hits);
    try {
      io.github.xzawed.keycloak.core.KeycloakConfig cfg = localConfig(server);
      OidcMetadata md = OidcMetadata.forRealm(cfg);
      String overCap = "a".repeat(JwtValidator.JWT_MAX_BYTES - 1) + "..";
      assertEquals(JwtValidator.JWT_MAX_BYTES + 1, overCap.length());
      JwtValidator validator = JwtValidator.forRealm(md, cfg, Set.of(JWSAlgorithm.RS256), "app");
      AuthClient auth = new AuthClient(cfg, md);

      assertCapRejection(assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
          () -> validator.validate(overCap)));
      assertCapRejection(assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
          () -> auth.validate(overCap)));
      io.github.xzawed.keycloak.core.exception.KeycloakAuthException exchange =
          assertThrows(io.github.xzawed.keycloak.core.exception.KeycloakAuthException.class,
              () -> auth.requireValidNonce(overCap, "n"));
      assertCapRejection(assertInstanceOf(io.github.xzawed.keycloak.core.exception.TokenValidationException.class,
          exchange.getCause()));
      assertEquals(0, hits.get(), "상한을 넘은 토큰이 JWKS 를 불렀다 — 상한이 적재보다 뒤에 있다");
    } finally {
      server.stop(0);
    }
  }

  /** T2 — 상한과 같은 길이의 쓰레기는 상한이 아니라 디코더가 거부한다: 비교는 `>` 다(`>=` 가 아니다). */
  @Test void tokenOfExactlyTheCap_isRejectedByTheDecoder_notByTheCap() {
    String atCap = "a".repeat(JwtValidator.JWT_MAX_BYTES - 2) + "..";
    assertEquals(JwtValidator.JWT_MAX_BYTES, atCap.length());
    JwtValidator v = JwtValidator.withStaticJwks(new JWKSet(), "iss", "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    io.github.xzawed.keycloak.core.exception.TokenValidationException e = assertThrows(
        io.github.xzawed.keycloak.core.exception.TokenValidationException.class, () -> v.validate(atCap));
    assertFalse(e.getMessage().contains("exceeds"), "상한과 같은 길이를 상한이 거부했다: " + e.getMessage());
    assertNotNull(e.getCause(), "디코더의 거부가 원인으로 달려 있어야 한다");
  }

  /**
   * T3 — 정상 토큰은 상한까지 통과한다: 상한 바로 아래 [cap−8, cap] 와, Keycloak 26.6 이 기본 설정으로 받는 가장 긴
   * Bearer 의 길이(65,459 B) 둘 다. 서명된 토큰에 패딩 클레임을 넣어 길이를 맞춘다.
   */
  @Test void genuineTokensUpToTheCap_validate() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String issuer = "https://kc.example.com/realms/r";
    JwtValidator v = JwtValidator.withStaticJwks(new JWKSet(key.toPublicJWK()), issuer, "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));

    for (int max : new int[] {JwtValidator.JWT_MAX_BYTES, 65_459}) {
      String token = paddedToken(key, issuer, max - 8, max);
      assertTrue(token.length() >= max - 8 && token.length() <= max, "길이 " + token.length());
      assertEquals(issuer, v.validate(token).getIssuer(), "길이 " + token.length() + " 의 정상 토큰");
    }
  }

  // 상한 검사는 null 을 건드리지 않는다 — null 은 지금까지처럼 SDK 오류다(맨 NPE 가 §4 경계를 넘지 않는다).
  @Test void nullToken_isStillAnSdkError_notABareNullPointerException() {
    JwtValidator v = JwtValidator.withStaticJwks(new JWKSet(), "iss", "app",
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));
    assertThrows(io.github.xzawed.keycloak.core.exception.TokenValidationException.class, () -> v.validate(null));
  }

  private static void assertCapRejection(io.github.xzawed.keycloak.core.exception.TokenValidationException e) {
    assertTrue(e.getMessage().contains("exceeds 256000 bytes"), "상한의 거부가 아니다: " + e.getMessage());
  }

  /** 서명된 정상 토큰을 패딩 클레임으로 [min, max] 길이에 맞춘다 — 패딩 한 글자는 토큰을 1–2 자 늘린다(base64url 3→4). */
  private static String paddedToken(RSAKey key, String issuer, int min, int max) throws Exception {
    int pad = Math.max(0, (max - 4 - signedPadded(key, issuer, 0).length()) * 3 / 4);
    String token = signedPadded(key, issuer, pad);
    while (token.length() > max) token = signedPadded(key, issuer, --pad);
    while (token.length() < min) token = signedPadded(key, issuer, ++pad);
    return token;
  }

  private static String signedPadded(RSAKey key, String issuer, int pad) throws Exception {
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000))
            .claim("pad", "x".repeat(pad)).build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  // ── (A) 액세스 토큰 자리의 종류 — 페이로드의 typ 클레임 ──
  // Keycloak 은 typ 클레임에 토큰의 종류를 적는다(org.keycloak.util.TokenUtil, keycloak-client-common-synced 26.0.12):
  // 액세스 토큰은 Bearer · DPoP, 그 밖은 ID · Refresh · Offline · Logout · Serialized-ID. id_token 과 back-channel logout
  // 토큰도 같은 realm 키로 서명되고 iss · exp 가 맞으며, id_token 의 aud 는 client id 라 기본 설정(expectedAudience =
  // clientId)의 aud 검사까지 지난다. 그래서 validate() 는 허용 목록으로 본다 — Keycloak 의 자원 쪽 검사와 같다
  // (TokenVerifier.TokenTypeCheck 는 equalsIgnoreCase · 없으면 거부, DPoPUtil.withDPoPVerifier 는 Bearer · DPoP): typ 이 문자열이고
  // ASCII 대소문자를 무시해 Bearer 또는 DPoP 와 같을 때만 받는다(Keycloak 은 클라이언트 옵션 「use lower-case bearer type in token
  // responses」 아래 "bearer" 로 쓴다 — TokenManager.formatTokenType). 다섯은 지금의 메시지로, 그 밖은 상수 메시지로 거부한다.
  private static final String ISSUER = "https://kc.example.com/realms/r";
  /** 다섯이 아닌 거부의 메시지 — 상수다. 토큰이 고른 typ 값은 싣지 않는다. */
  private static final String NOT_BEARER_OR_DPOP = "not an access token (typ is not Bearer or DPoP)";

  @ParameterizedTest
  @ValueSource(strings = {"ID", "Refresh", "Offline", "Logout", "Serialized-ID"})
  void validate_refusesAKeycloakTokenThatIsNotAnAccessToken(String typ) throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String token = signedFor(key, ISSUER, List.of("app"), c -> c.claim("typ", typ));

    TokenValidationException e =
        assertThrows(TokenValidationException.class, () -> staticValidator(key, "app").validate(token));
    // 메시지까지 본다 — 감싼 「JWT validation failed」가 아니라 이 거부이고, 어느 typ 인지 말한다.
    assertEquals("not an access token (typ \"" + typ + "\")", e.getMessage());
  }

  /** 액세스 토큰의 typ — Bearer · DPoP 를 ASCII 대소문자를 무시해 받는다(Keycloak 은 옵션에 따라 "bearer" 로 쓴다). */
  @ParameterizedTest
  @ValueSource(strings = {"Bearer", "bearer", "BEARER", "DPoP", "dpop", "DPOP"})
  void validate_acceptsATokenTypedBearerOrDPoP_ignoringAsciiCase(String typ) throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String token = signedFor(key, ISSUER, List.of("app"), c -> c.claim("typ", typ));

    assertEquals(typ, staticValidator(key, "app").validate(token).getClaims().get("typ"));
  }

  /**
   * Bearer · DPoP 가 아닌 typ — 부재 · 다른 문자열(RFC 9068 at+jwt · 다섯의 다른 대소문자 · 공백 붙은 값 · 빈 문자열 · 임의의 문자열) ·
   * 문자열이 아닌 값. 전부 같은 상수 메시지다 — 토큰이 고른 값을 싣지 않는다.
   */
  static Stream<Arguments> typClaimsThatAreNotBearerOrDPoP() {
    return Stream.of(
        Arguments.of("absent", null),
        Arguments.of("at+jwt", "at+jwt"),
        Arguments.of("an arbitrary string", "hp-chosen-kind-7Qx"),
        Arguments.of("id in lower case", "id"),
        Arguments.of("logout in lower case", "logout"),
        Arguments.of("Bearer with a trailing space", "Bearer "),
        Arguments.of("empty string", ""),
        Arguments.of("a number", 1L),
        Arguments.of("a boolean", true),
        Arguments.of("an array holding Bearer", List.of("Bearer")),
        Arguments.of("an object holding Bearer", Map.of("typ", "Bearer")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("typClaimsThatAreNotBearerOrDPoP")
  void validate_refusesATokenWhoseTypIsNotBearerOrDPoP(String name, Object typ) throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String token = signedFor(key, ISSUER, List.of("app"), c -> c.claim("typ", typ));
    // 전제: 토큰이 정말 그 값을 실었다(되읽은 값 — null 은 직렬화가 빼서 부재다) — 아니면 이 경우는 아무것도 재지 않는다.
    assertEquals(typ, SignedJWT.parse(token).getJWTClaimsSet().getClaim("typ"), name);

    TokenValidationException e =
        assertThrows(TokenValidationException.class, () -> staticValidator(key, "app").validate(token), name);
    assertEquals(NOT_BEARER_OR_DPOP, e.getMessage(), name);
  }

  // JSON null 인 typ — 「있지만 문자열이 아닌」 값. 부재와 따로 친다(전제로 정말 "typ":null 을 실었는지 본다).
  @Test void validate_refusesATokenWhoseTypIsJsonNull() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String token = signedFor(key, ISSUER, List.of("app"), c -> c.serializeNullClaims(true).claim("typ", null));
    assertTrue(SignedJWT.parse(token).getPayload().toString().contains("\"typ\":null"));

    assertEquals(NOT_BEARER_OR_DPOP,
        assertThrows(TokenValidationException.class, () -> staticValidator(key, "app").validate(token)).getMessage());
  }

  // 토큰이 고른 typ 은 메시지 어디에도 실리지 않는다 — 다섯(SDK 가 아는 상수)만 실린다.
  @Test void validate_neverEchoesATokenChosenTyp() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String canary = "hp-typ-canary-0123456789";
    String token = signedFor(key, ISSUER, List.of("app"), c -> c.claim("typ", canary));

    TokenValidationException e =
        assertThrows(TokenValidationException.class, () -> staticValidator(key, "app").validate(token));
    assertFalse(e.toString().contains(canary), e.toString());
  }

  // JARM 인가 응답(Keycloak AuthorizationResponseToken — OIDCRedirectUriBuilder 가 만든다): typ 이 없고 iss = realm · aud = client
  // id · exp 를 싣고 realm 키로 서명된다. response_mode=query.jwt 면 브라우저 URL 로 다닌다. 기본 기대 audience(= client id)의 aud
  // 검사까지 다 지나 — 종류만이 그것을 가른다.
  @Test void validate_refusesAJarmAuthorizationResponse() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    SignedJWT jarm = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().audience("app").issuer(ISSUER)
            .expirationTime(new Date(System.currentTimeMillis() + 60_000))
            .claim("code", "auth-code-1").claim("state", "state-1").build());
    jarm.sign(new RSASSASigner(key));
    String token = jarm.serialize();
    assertNull(SignedJWT.parse(token).getJWTClaimsSet().getClaim("typ"), "전제: JARM 응답에는 typ 이 없다");

    assertEquals(NOT_BEARER_OR_DPOP,
        assertThrows(TokenValidationException.class, () -> staticValidator(key, "app").validate(token)).getMessage());
  }

  // typ 은 서명 · iss · aud · exp 가 통과한 **뒤에** 본다 — 검증 전 클레임으로 판정하지 않는다. typ="ID" 를 실은 위조 서명 ·
  // 다른 aud · 다른 iss 토큰은 typ 이 아니라 그 검사의 「JWT validation failed[: 종류]」로 거부된다.
  @Test void validate_readsTheTypClaimOnlyAfterTheOtherChecksPass() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    RSAKey forger = new RSAKeyGenerator(2048).keyID("k1").generate();
    JwtValidator v = staticValidator(key, "app");
    Map<String, String> refusals = Map.of(
        signedFor(forger, ISSUER, List.of("app"), c -> c.claim("typ", "ID")), "JWT validation failed",
        signedFor(key, ISSUER, List.of("someone-else"), c -> c.claim("typ", "ID")),
        "JWT validation failed: audience mismatch",
        signedFor(key, "https://evil.example.com/realms/r", List.of("app"), c -> c.claim("typ", "ID")),
        "JWT validation failed: issuer mismatch");
    for (Map.Entry<String, String> r : refusals.entrySet()) {
      TokenValidationException e = assertThrows(TokenValidationException.class, () -> v.validate(r.getKey()));
      assertEquals(r.getValue(), e.getMessage());
    }
  }

  // (B) 는 id_token 의 규칙이다 — 액세스 토큰의 azp 는 그 토큰을 요청한 클라이언트라 기대 audience 와 다른 것이 정상이다
  // (리소스 서버가 받는 토큰). validate() 는 azp 를 보지 않는다: 다중 aud 에 azp 가 없어도 · azp 가 다른 클라이언트여도 ·
  // 문자열이 아니어도 지금처럼 받는다.
  @Test void validate_doesNotApplyTheIdTokenAzpRule() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    JwtValidator v = staticValidator(key, "app");

    assertEquals(List.of("app", "other"), v.validate(signedFor(key, ISSUER, List.of("app", "other"), c -> c)).getAudience());
    assertEquals("frontend",
        v.validate(signedFor(key, ISSUER, List.of("app"), c -> c.claim("azp", "frontend"))).getClaims().get("azp"));
    assertEquals("frontend",
        v.validate(signedFor(key, ISSUER, List.of("app", "other"), c -> c.claim("azp", "frontend"))).getClaims().get("azp"));
    assertEquals(42L,
        v.validate(signedFor(key, ISSUER, List.of("app", "other"), c -> c.claim("azp", 42L))).getClaims().get("azp"));
  }

  // withAudience 가 주는 것은 id_token 검증기다(AuthClient.validateIdToken · 코드 교환). Keycloak 의 id_token 은 typ "ID" 라 (A)
  // 허용 목록(Bearer · DPoP)을 걸지 않고, 대신 typ 허용 목록(정확히 "ID" — AuthClientValidateIdTokenTest)과 그다음 (B) azp 규칙을 건다. 같은
  // 토큰을 원본(액세스 검증기, aud 가 같은 기본 설정)은 반대로 판정한다 — 둘을 가르는 것이 검증기의 종류이고, 파생이 원본을 바꾸지
  // 않는다(파생 뒤에도 원본은 typ "ID" 를 거부한다). (B) 는 aud 가 둘인데 azp 가 없는 토큰으로 본다: 원본은 액세스 토큰 모양(typ
  // "Bearer")을 받고, 파생은 id_token 모양(typ "ID")을 azp 로 거부한다 — 종류가 azp 보다 먼저라, 파생에 주는 것은 typ "ID" 여야
  // azp 에 닿는다(Bearer 는 종류로 거부된다 — AuthClientValidateIdTokenTest 의 순서 시험).
  @Test void withAudience_isTheIdTokenValidator_typIdPasses_andTheAzpRuleApplies() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    JwtValidator access = staticValidator(key, "app");
    JwtValidator id = access.withAudience("app");
    String typedId = signedFor(key, ISSUER, List.of("app"), c -> c.claim("typ", "ID").claim("azp", "app"));
    String twoAudiencesNoAzp = signedFor(key, ISSUER, List.of("app", "other"), c -> c.claim("typ", "Bearer"));
    String idTwoAudiencesNoAzp = signedFor(key, ISSUER, List.of("app", "other"), c -> c.claim("typ", "ID"));

    assertEquals("ID", id.validate(typedId).getClaims().get("typ"));
    assertEquals("not an access token (typ \"ID\")",
        assertThrows(TokenValidationException.class, () -> access.validate(typedId)).getMessage());

    assertEquals(List.of("app", "other"), access.validate(twoAudiencesNoAzp).getAudience());
    TokenValidationException noAzp = assertThrows(TokenValidationException.class, () -> id.validate(idTwoAudiencesNoAzp));
    assertTrue(noAzp.getMessage().contains("azp"), noAzp.getMessage());
  }

  private static JwtValidator staticValidator(RSAKey key, String audience) {
    return JwtValidator.withStaticJwks(new JWKSet(key.toPublicJWK()), ISSUER, audience,
        Set.of(JWSAlgorithm.RS256), java.time.Duration.ofSeconds(30));
  }

  /**
   * iss · aud · exp(1분 뒤)가 맞는 RS256(kid k1) 액세스 토큰 — typ 은 Keycloak 의 액세스 토큰처럼 "Bearer" 다(이 파일의 다른 액세스
   * 토큰도 같다 — 액세스 검증기는 Bearer · DPoP 만 받아, 다른 검사를 재는 시험이 종류로 공허하게 거부되지 않게). more 가 클레임을
   * 더하거나 바꾼다(typ 을 바꾸면 그것이 이긴다 · null 이면 빠진다).
   */
  private static String signedFor(RSAKey key, String issuer, List<String> audience,
      java.util.function.UnaryOperator<JWTClaimsSet.Builder> more) throws Exception {
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        more.apply(new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience(audience)
            .expirationTime(new Date(System.currentTimeMillis() + 60_000))).build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }
}
