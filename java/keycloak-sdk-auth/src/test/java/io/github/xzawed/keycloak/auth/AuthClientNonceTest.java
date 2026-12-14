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
import com.nimbusds.oauth2.sdk.token.BearerAccessToken;
import com.nimbusds.oauth2.sdk.token.RefreshToken;
import com.nimbusds.oauth2.sdk.token.Tokens;
import com.nimbusds.openid.connect.sdk.token.OIDCTokens;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.TokenSet;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

// OIDC nonce 재생 방지 회귀 테스트: exchangeCode가 id_token을 보존하고(현재는 null 폐기),
// expectedNonce가 주어지면 응답 id_token을 강화 JwtValidator로 서명검증한 뒤 nonce를 대조하는지
// 검증한다. 검증기는 정적 JWKS를 주입(테스트 시임)해 실 RSA 서명 id_token으로 검증한다.
// ⚠️ 「토큰 엔드포인트 send()는 브라우저 로그인이 필요해 단위로 못 간다」는 틀렸다 — code 를
// 검사하는 것은 서버이므로, 토큰 엔드포인트만 JDK 내장 HttpServer 로 세우면 exchangeCode 전체가
// 돈다(아래 exchangeCode_* 셋). 헬퍼만 시험하던 동안 exchangeCode 안의 requireValidNonce 호출을
// 지워도 이 파일 전부가 통과했다(변이 실측 2026-09-25).
class AuthClientNonceTest {
  private static final String ISSUER = "https://kc.example.com/realms/r";
  // Nimbus CodeVerifier 는 43~128 자를 요구한다(RFC 7636 §4.1). 서버(목)는 이 값을 검사하지 않는다.
  private static final String VERIFIER = "v".repeat(43);
  private HttpServer server;

  @AfterEach void stopServer() {
    if (server != null) server.stop(0);
  }

  // id_token 캡처: OIDCTokens가 담은 id_token이 TokenSet.getIdToken()으로 노출돼야 한다.
  @Test void toTokenSet_capturesIdToken_fromOidcTokens() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String idToken = signIdToken(key, ISSUER, "app", "n1");
    OIDCTokens tokens =
        new OIDCTokens(idToken, new BearerAccessToken("AT", 300, null), new RefreshToken("RT"));
    TokenSet ts = AuthClient.toTokenSet(tokens, System.currentTimeMillis() / 1000);
    assertEquals(idToken, ts.getIdToken());
    assertEquals("AT", ts.getAccessToken());
  }

  // 비-OIDC 그랜트(client-credentials/refresh)의 플레인 Tokens는 id_token이 없어야 한다(회귀).
  @Test void toTokenSet_plainTokens_hasNullIdToken() {
    Tokens tokens = new Tokens(new BearerAccessToken("AT", 300, null), new RefreshToken("RT"));
    assertNull(AuthClient.toTokenSet(tokens, System.currentTimeMillis() / 1000).getIdToken());
  }

  @Test void requireValidNonce_acceptsMatchingNonce() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientWithValidator(key);
    String idToken = signIdToken(key, ISSUER, "app", "server-nonce");
    assertDoesNotThrow(() -> client.requireValidNonce(idToken, "server-nonce"));
  }

  @Test void requireValidNonce_rejectsMismatch() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientWithValidator(key);
    String idToken = signIdToken(key, ISSUER, "app", "server-nonce");
    assertThrows(KeycloakAuthException.class,
        () -> client.requireValidNonce(idToken, "attacker-nonce"));
  }

  @Test void requireValidNonce_rejectsNullIdToken() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientWithValidator(key);
    assertThrows(KeycloakAuthException.class,
        () -> client.requireValidNonce(null, "server-nonce"));
  }

  // 위조 서명(신뢰하지 않는 키로 서명된) id_token은 nonce가 맞아도 거부돼야 한다.
  @Test void requireValidNonce_rejectsUntrustedIdToken() throws Exception {
    RSAKey trusted = new RSAKeyGenerator(2048).keyID("k1").generate();
    RSAKey attacker = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientWithValidator(trusted);
    String forged = signIdToken(attacker, ISSUER, "app", "server-nonce");
    assertThrows(KeycloakAuthException.class,
        () -> client.requireValidNonce(forged, "server-nonce"));
  }

  // config의 서명 알고리즘(문자열)이 Nimbus JWSAlgorithm 집합으로 변환돼 검증기에 전달되는지 검증한다
  // (기존 RS256 하드코딩 → 설정 가능). ES256/PS256 realm 지원의 핵심 배선.
  @Test void allowedAlgorithms_mapsConfiguredStringsToNimbusAlgorithms() {
    KeycloakConfig cfg = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("app")
        .signatureAlgorithms("ES256", "RS256").build();
    // AuthClient 가 쓰는 그 팩토리(forRealm 3인자)를 거쳐 본다 — 변환만 보면 팩토리가 설정을 버려도 초록이다.
    assertEquals(Set.of(JWSAlgorithm.ES256, JWSAlgorithm.RS256),
        JwtValidator.forRealm(OidcMetadata.forRealm(cfg), cfg, "app").allowedAlgorithms());
  }

  @Test void allowedAlgorithms_defaultsToRs256() {
    KeycloakConfig cfg = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("app").build();
    assertEquals(Set.of(JWSAlgorithm.RS256),
        JwtValidator.forRealm(OidcMetadata.forRealm(cfg), cfg, "app").allowedAlgorithms());
  }

  // ── exchangeCode 전체 경로 ── 거부 둘은 **메시지까지** 본다: 다른 인증 실패가 초록을 대신 채우지
  // 못하게. 양성 대조(일치 → 성공)가 같은 파이프라인이 통과함을 보여, 거부의 원인이 nonce 뿐임을 고정한다.
  @Test void exchangeCode_rejectsMismatchedNonce_endToEnd() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientServingToken(key, signIdToken(key, ISSUER, "app", "attacker-nonce"));
    KeycloakAuthException e = assertThrows(KeycloakAuthException.class,
        () -> client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, "expected-nonce"));
    assertTrue(e.getMessage().contains("unexpected nonce"), e.getMessage());
  }

  @Test void exchangeCode_rejectsMissingIdToken_whenNonceExpected() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientServingToken(key, null);
    KeycloakAuthException e = assertThrows(KeycloakAuthException.class,
        () -> client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, "expected-nonce"));
    assertTrue(e.getMessage().contains("missing id_token"), e.getMessage());
  }

  // 서명은 유효하지만 nonce 클레임이 **없는** id_token — 「있고 다를 때만 거부」로 약해지면 통과한다
  // (독립 레그 지목). OIDC Core §3.1.3.7 은 요청에 nonce 를 보냈으면 클레임이 있어야 한다고 요구한다.
  @Test void exchangeCode_rejectsIdTokenWithoutNonceClaim() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientServingToken(key, signIdToken(key, ISSUER, "app", null));
    KeycloakAuthException e = assertThrows(KeycloakAuthException.class,
        () -> client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, "expected-nonce"));
    assertTrue(e.getMessage().contains("unexpected nonce"), e.getMessage());
  }

  // 서명만 틀린 RS256 id_token(같은 kid, nonce 일치) — 실서버는 만들 수 없는 토큰이라 통합(CodeExchangeIT)으로는 못 잰다.
  // requireValidNonce_rejectsUntrustedIdToken 은 헬퍼만 본다 — exchangeCode 가 헬퍼 대신 검증 없는 디코드로 nonce 를
  // 대조하도록 바뀌면 그 테스트와 위 exchangeCode_* 셋은 전부 초록이다. 이것이 그 경로를 끝까지 막는다.
  @Test void exchangeCode_rejectsForgedIdTokenWhoseNonceMatches() throws Exception {
    RSAKey trusted = new RSAKeyGenerator(2048).keyID("k1").generate();
    RSAKey attacker = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientServingToken(trusted, signIdToken(attacker, ISSUER, "app", "expected-nonce"));
    KeycloakAuthException e = assertThrows(KeycloakAuthException.class,
        () -> client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, "expected-nonce"));
    assertEquals("Authorization code exchange failed: invalid id_token", e.getMessage());
    assertInstanceOf(TokenValidationException.class, e.getCause());
  }

  @Test void exchangeCode_acceptsMatchingNonce_endToEnd() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String idToken = signIdToken(key, ISSUER, "app", "expected-nonce");
    AuthClient client = clientServingToken(key, idToken);
    TokenSet ts = client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, "expected-nonce");
    assertEquals(idToken, ts.getIdToken());
  }

  // ── expectedAudience 재정의 아래의 교환 ── (등록부 `id-token-audience-follows-access-audience`, 판정 (a))
  // expectedAudience 는 **액세스 토큰**이 향하는 리소스 서버의 이름이다(RFC 9700 §2.3). id_token 의 aud 는 언제나
  // client id 를 담는다(OIDC Core §2·§3.1.3.7, MUST). 예전에는 교환이 id_token 을 validate() 의 검증기로 봐서, 재정의하면
  // 정상 id_token 이 「invalid id_token」으로 거부됐다(실서버 실측 2026-09-27). 주입 시임의 aud 는 **액세스 쪽** 값이고
  // (실코드의 forRealm(…, getExpectedAudience()) 자리), id 쪽은 거기서 clientId 로 파생된다. forRealm 경로와 JWKS 공유는
  // IdTokenAudienceJwksSharingTest 가 본다.
  private static final String OVERRIDE = "api";
  private static final String NONCE = "expected-nonce";

  @Test void exchangeCode_underAudienceOverride_acceptsAnIdTokenForTheClientId() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String idToken = sign(key, JWSAlgorithm.RS256, idClaims("app").build());
    AuthClient client = clientServingToken(key, idToken, OVERRIDE);
    TokenSet ts = client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, NONCE);
    assertEquals(idToken, ts.getIdToken());
  }

  // 「Add to ID token」 audience 매퍼를 켠 Keycloak 은 [client_id, extra] 를 낸다(실측) — 포함 검사이지 완전 일치가 아니다.
  // Keycloak 은 id_token 에 azp = client id 를 싣는다 — aud 가 둘 이상인 id_token 은 그것이 있어야 통과한다(아래 azp 묶음).
  @Test void exchangeCode_underAudienceOverride_acceptsAMultiValuedAudienceThatNamesTheClient() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String idToken = sign(key, JWSAlgorithm.RS256, idClaims("app", OVERRIDE).claim("azp", "app").build());
    AuthClient client = clientServingToken(key, idToken, OVERRIDE);
    assertEquals(idToken,
        client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, NONCE).getIdToken());
  }

  // 재정의 아래에서도 azp 는 client id 와 대조한다 — 재정의 값(액세스 토큰이 향하는 리소스 서버)이 아니다.
  @Test void exchangeCode_underAudienceOverride_refusesAnAzpThatNamesTheOverride() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    assertRefusedForAzp(assertRefusedAsInvalidIdToken(key,
        sign(key, JWSAlgorithm.RS256, idClaims("app", OVERRIDE).claim("azp", OVERRIDE).build())));
  }

  @Test void exchangeCode_underAudienceOverride_refusesAMultiValuedAudienceWithoutAzp() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    assertRefusedForAzp(assertRefusedAsInvalidIdToken(key, sign(key, JWSAlgorithm.RS256, idClaims("app", OVERRIDE).build())));
  }

  // 재정의 값만 담은 id_token — 액세스 검증기라면 통과시킬 aud 다. client id 가 없으니 거부한다.
  @Test void exchangeCode_underAudienceOverride_refusesAnIdTokenThatNamesOnlyTheOverride() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    assertRefusedAsInvalidIdToken(key, sign(key, JWSAlgorithm.RS256, idClaims(OVERRIDE).build()));
  }

  @Test void exchangeCode_underAudienceOverride_refusesAnIdTokenForAnotherClient() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    assertRefusedAsInvalidIdToken(key, sign(key, JWSAlgorithm.RS256, idClaims("other-client").build()));
  }

  // validate() 는 재정의를 계속 쓴다 — 액세스 토큰은 재정의 값으로 통과하고 client id 만으로는 거부된다.
  @Test void validate_underAudienceOverride_stillLooksForTheOverride() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientWithValidator(key, OVERRIDE);
    String forApi = sign(key, JWSAlgorithm.RS256, accessClaims(OVERRIDE).build());
    String forClient = sign(key, JWSAlgorithm.RS256, accessClaims("app").build());
    assertTrue(client.validate(forApi).getAudience().contains(OVERRIDE));
    assertThrows(TokenValidationException.class, () -> client.validate(forClient));
  }

  // iss · alg 핀 · exp(필수)·skew · 서명은 재정의 아래에서도 그대로다 — aud 만 바뀐다. 양성 대조는 위 accepts 둘.
  // skew 는 양쪽에서 고정한다: -45s 는 30s 로는 거부이고 Nimbus 기본 60s 로는 통과(아래), -10s 는 30s 로 통과이고 0 으로는 거부.
  @ParameterizedTest
  @ValueSource(strings = {"wrong-issuer", "algorithm-outside-the-pin", "expired-beyond-the-skew", "no-exp",
      "forged-signature"})
  void exchangeCode_underAudienceOverride_keepsTheOtherIdTokenChecks(String variant) throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String idToken = switch (variant) {
      case "wrong-issuer" ->
          sign(key, JWSAlgorithm.RS256, idClaims("app").issuer("https://evil.example.com/realms/r").build());
      case "algorithm-outside-the-pin" -> sign(key, JWSAlgorithm.RS512, idClaims("app").build());
      case "expired-beyond-the-skew" ->
          sign(key, JWSAlgorithm.RS256, idClaims("app").expirationTime(secondsFromNow(-45)).build());
      case "no-exp" -> sign(key, JWSAlgorithm.RS256, idClaims("app").expirationTime(null).build());
      case "forged-signature" ->
          sign(new RSAKeyGenerator(2048).keyID("k1").generate(), JWSAlgorithm.RS256, idClaims("app").build());
      default -> throw new IllegalArgumentException(variant);
    };
    assertRefusedAsInvalidIdToken(key, idToken);
  }

  @Test void exchangeCode_underAudienceOverride_toleratesExpiryWithinTheSkew() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String idToken = sign(key, JWSAlgorithm.RS256, idClaims("app").expirationTime(secondsFromNow(-10)).build());
    AuthClient client = clientServingToken(key, idToken, OVERRIDE);
    assertEquals(idToken,
        client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, NONCE).getIdToken());
  }

  // 메시지까지 본다 — 옛 동작(재정의 aud 로 검증)이면 여기서 nonce 가 아니라 「invalid id_token」이 난다.
  @Test void exchangeCode_underAudienceOverride_stillComparesTheNonce() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientServingToken(key,
        sign(key, JWSAlgorithm.RS256, idClaims("app").claim("nonce", "attacker-nonce").build()), OVERRIDE);
    KeycloakAuthException e = assertThrows(KeycloakAuthException.class,
        () -> client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, NONCE));
    assertEquals("Authorization code exchange failed: unexpected nonce", e.getMessage());
  }

  private KeycloakAuthException assertRefusedAsInvalidIdToken(RSAKey key, String idToken) throws Exception {
    return assertRefusedAsInvalidIdToken(clientServingToken(key, idToken, OVERRIDE));
  }

  private static KeycloakAuthException assertRefusedAsInvalidIdToken(AuthClient client) {
    KeycloakAuthException e = assertThrows(KeycloakAuthException.class,
        () -> client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, NONCE));
    assertEquals("Authorization code exchange failed: invalid id_token", e.getMessage());
    assertInstanceOf(TokenValidationException.class, e.getCause());
    return e;
  }

  /** 거부의 원인이 azp 규칙이다 — 다른 id_token 검사(서명 · iss · aud · exp)의 거부가 이 초록을 대신 채우지 못하게. */
  private static void assertRefusedForAzp(KeycloakAuthException refused) {
    String cause = refused.getCause().getMessage();
    assertTrue(cause.contains("azp"), cause);
  }

  // ── id_token 의 typ · azp ──
  // (A) validate() 의 typ 거부(액세스 토큰이 아닌 Keycloak 토큰)는 액세스 토큰 자리에만 걸린다 — Keycloak 의 id_token 은
  // typ "ID" 이므로 교환에 걸리면 정상 교환이 전부 실패한다. (B) OIDC Core §3.1.3.7 4·5: aud 가 둘 이상이면 azp 가 있어야 하고,
  // azp 가 있으면 client id 와 같은 문자열이어야 한다. 거부는 다른 id_token 거부와 같은 꼴(「invalid id_token」 + 원인
  // TokenValidationException)이고 원인 메시지가 azp 를 말한다. 아래 토큰은 전부 Keycloak 처럼 typ "ID" 를 싣는다.

  // Keycloak 이 내는 모양(typ "ID" · azp = client id) — 교환은 받고, 같은 토큰을 validate() 는 액세스 토큰이 아니라고 거부한다.
  @Test void exchangeCode_acceptsAnIdTokenTypedId_thatValidateRefuses() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String idToken = sign(key, JWSAlgorithm.RS256, idClaims("app").claim("typ", "ID").claim("azp", "app").build());
    AuthClient client = clientServingToken(key, idToken);

    assertEquals(idToken, client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, NONCE).getIdToken());
    TokenValidationException e = assertThrows(TokenValidationException.class, () -> client.validate(idToken));
    assertEquals("not an access token (typ \"ID\")", e.getMessage());
  }

  /** azp 규칙을 통과하는 id_token — {@code azp} 가 null 이면 그 클레임이 없다. */
  static Stream<Arguments> idTokensThatPassTheAzpRule() {
    return Stream.of(
        Arguments.of("one audience, no azp", List.of("app"), null),
        Arguments.of("one audience, azp is the client", List.of("app"), "app"),
        Arguments.of("two audiences, azp is the client", List.of("app", "other"), "app"),
        Arguments.of("two audiences the other way round, azp is the client", List.of("other", "app"), "app"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("idTokensThatPassTheAzpRule")
  void exchangeCode_acceptsAnIdTokenThatPassesTheAzpRule(String name, List<String> audience, Object azp)
      throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String idToken = sign(key, JWSAlgorithm.RS256, typedId(audience, azp).build());
    AuthClient client = clientServingToken(key, idToken);
    assertEquals(idToken,
        client.exchangeCode("c", URI.create("http://localhost/cb"), VERIFIER, NONCE).getIdToken(), name);
  }

  /** azp 규칙에 걸리는 id_token — 마지막 둘은 azp 가 문자열이 아니다(client id 를 담은 배열도 문자열이 아니다). */
  static Stream<Arguments> idTokensRefusedByTheAzpRule() {
    return Stream.of(
        Arguments.of("one audience, azp names another client", List.of("app"), "evil"),
        Arguments.of("two audiences, no azp", List.of("app", "evil"), null),
        Arguments.of("two audiences, azp names the other audience", List.of("app", "evil"), "evil"),
        Arguments.of("azp is a number", List.of("app"), 42L),
        Arguments.of("azp is an array holding the client id", List.of("app"), List.of("app")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("idTokensRefusedByTheAzpRule")
  void exchangeCode_refusesAnIdTokenThatFailsTheAzpRule(String name, List<String> audience, Object azp)
      throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    AuthClient client = clientServingToken(key, sign(key, JWSAlgorithm.RS256, typedId(audience, azp).build()));
    assertRefusedForAzp(assertRefusedAsInvalidIdToken(client));
  }

  // 교환의 id_token 검사는 공개 validateIdToken 과 같은 함수다 — 종류 규칙(typ 이 정확히 "ID")도 교환에 걸린다. 아래 토큰은
  // 종류 말고는 전부 맞다(서명 · iss · aud = azp = client id · exp · nonce 일치). 거부는 다른 id_token 거부와 같은 꼴(「invalid
  // id_token」 + 원인 TokenValidationException)이고, 원인 메시지가 종류를 말한다(상수 — 토큰의 typ 값을 싣지 않는다).
  @ParameterizedTest
  @ValueSource(strings = {"absent", "Bearer"})
  void exchangeCode_refusesAnIdTokenThatIsNotTypedId(String typ) throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    JWTClaimsSet.Builder claims = accessClaims("app").claim("nonce", NONCE).claim("azp", "app");
    // 「absent」 는 typ 을 뺀다(null 은 직렬화가 뺀다) — accessClaims 의 Bearer 를 지운다.
    String idToken = sign(key, JWSAlgorithm.RS256, claims.claim("typ", typ.equals("absent") ? null : typ).build());
    assertEquals(typ.equals("absent") ? null : typ, SignedJWT.parse(idToken).getJWTClaimsSet().getClaim("typ"), "전제");

    KeycloakAuthException refused = assertRefusedAsInvalidIdToken(clientServingToken(key, idToken));
    assertEquals("not an id_token (typ is not \"ID\")", refused.getCause().getMessage());
  }

  // JSON null 인 azp 도 「있는」 azp 다 — 문자열이 아니므로 거부한다(없는 것으로 읽으면 aud 하나에서 통과한다).
  @Test void exchangeCode_refusesAnIdTokenWhoseAzpIsJsonNull() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    String idToken = sign(key, JWSAlgorithm.RS256,
        idClaims("app").claim("typ", "ID").serializeNullClaims(true).claim("azp", null).build());
    // 전제: 토큰이 정말 "azp":null 을 싣는다(아니면 이 테스트는 부재를 잰다).
    assertTrue(SignedJWT.parse(idToken).getPayload().toString().contains("\"azp\":null"));
    assertRefusedForAzp(assertRefusedAsInvalidIdToken(clientServingToken(key, idToken)));
  }

  private static JWTClaimsSet.Builder typedId(List<String> audience, Object azpOrNull) {
    JWTClaimsSet.Builder claims = idClaims(audience.toArray(String[]::new));
    return azpOrNull == null ? claims : claims.claim("azp", azpOrNull);
  }

  // Keycloak 의 id_token 모양 — typ "ID" 를 싣는다(id_token 검증기는 그 밖의 typ 을 거부한다). 다른 검사를 재는 시험이 종류
  // 거부로 공허하게 통과하지 않게, 거부 시험의 토큰도 이것으로 만든다.
  private static JWTClaimsSet.Builder idClaims(String... audience) {
    return accessClaims(audience).claim("nonce", NONCE).claim("typ", "ID");
  }

  // Keycloak 의 액세스 토큰 모양 — typ "Bearer"(액세스 검증기는 Bearer · DPoP 만 받는다). idClaims 는 그 위에 typ 을 "ID" 로 바꾼다.
  private static JWTClaimsSet.Builder accessClaims(String... audience) {
    return new JWTClaimsSet.Builder().issuer(ISSUER).audience(List.of(audience)).expirationTime(secondsFromNow(60))
        .claim("typ", "Bearer");
  }

  private static Date secondsFromNow(int seconds) {
    return new Date(System.currentTimeMillis() + seconds * 1000L);
  }

  private static String sign(RSAKey key, JWSAlgorithm alg, JWTClaimsSet claims) throws Exception {
    SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(alg).keyID("k1").build(), claims);
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  // 토큰 엔드포인트 하나만 서는 로컬 서버. idTokenOrNull 이 null 이면 응답에 id_token 이 없다.
  private AuthClient clientServingToken(RSAKey key, String idTokenOrNull) throws Exception {
    return clientServingToken(key, idTokenOrNull, null);
  }

  // expectedAudienceOrNull 이 주어지면 config 와 주입 검증기(액세스 쪽) 둘 다 그 값을 기대한다.
  private AuthClient clientServingToken(RSAKey key, String idTokenOrNull, String expectedAudienceOrNull)
      throws Exception {
    String body = "{\"access_token\":\"AT\",\"token_type\":\"Bearer\",\"expires_in\":300"
        + (idTokenOrNull == null ? "" : ",\"id_token\":\"" + idTokenOrNull + "\"") + "}";
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/realms/r/protocol/openid-connect/token", ex -> {
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, bytes.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(bytes);
      }
    });
    server.start();
    KeycloakConfig cfg = KeycloakConfig.builder()
        .serverUrl("http://127.0.0.1:" + server.getAddress().getPort()).realm("r").clientId("app")
        .expectedAudience(expectedAudienceOrNull)
        .build();
    JwtValidator v = JwtValidator.withStaticJwks(new JWKSet(key.toPublicJWK()), ISSUER, cfg.getExpectedAudience(),
        Set.of(JWSAlgorithm.RS256), Duration.ofSeconds(30));
    return new AuthClient(cfg, OidcMetadata.forRealm(cfg), v);
  }

  private AuthClient clientWithValidator(RSAKey key) throws Exception {
    return clientWithValidator(key, null);
  }

  private AuthClient clientWithValidator(RSAKey key, String expectedAudienceOrNull) throws Exception {
    KeycloakConfig cfg = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("app")
        .expectedAudience(expectedAudienceOrNull).build();
    JwtValidator v = JwtValidator.withStaticJwks(new JWKSet(key.toPublicJWK()), ISSUER, cfg.getExpectedAudience(),
        Set.of(JWSAlgorithm.RS256), Duration.ofSeconds(30));
    return new AuthClient(cfg, OidcMetadata.forRealm(cfg), v);
  }

  // typ "ID" — Keycloak 의 id_token 이 싣는 값(id_token 검증기는 그 밖의 typ 을 거부한다 — nonce 거부 시험이 종류 거부로 공허하게
  // 통과하지 않게 여기서 싣는다).
  private static String signIdToken(RSAKey key, String issuer, String audience, String nonce)
      throws Exception {
    SignedJWT jwt = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
        new JWTClaimsSet.Builder().issuer(issuer).audience(audience).claim("nonce", nonce).claim("typ", "ID")
            .expirationTime(new Date(System.currentTimeMillis() + 60_000)).build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }
}
