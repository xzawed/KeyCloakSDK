package io.github.xzawed.keycloak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * private_key_jwt 설정 — 검증 규칙 다섯(순서 고정) · 시크릿 충돌 · 문자열 표현 마스킹 · 서명한 assertion 의 머리와 클레임(공개 키로 검증).
 * 요청 모양은 auth 모듈 PrivateKeyJwtRequestShapeTest · admin 모듈 AdminPrivateKeyJwtTest.
 */
class PrivateKeyJwtConfigTest {
  static final String ISSUER = "https://kc.example/realms/r";

  /** 테스트 키 — 파일의 표식 「TESTING KEY」 를 메모리에서 「PRIVATE KEY」 로 되돌린다. */
  static String pem(String name) {
    try (InputStream in = PrivateKeyJwtConfigTest.class.getResourceAsStream("/pkjwt/" + name + ".pem")) {
      return new String(in.readAllBytes(), StandardCharsets.US_ASCII).replace("TESTING KEY", "PRIVATE KEY");
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  static PublicKey publicKey(String name, String type) throws Exception {
    String body = pem(name).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
    return KeyFactory.getInstance(type).generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(body)));
  }

  /** PEM 본문의 한가운데 조각 — 문자열 표현 어디에도 없어야 한다. */
  static String pemFragment(String name) {
    String body = pem(name).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
    return body.substring(body.length() / 2, body.length() / 2 + 24);
  }

  private static KeycloakConfig.Builder base() {
    return KeycloakConfig.builder().serverUrl("https://kc.example").realm("r").clientId("app");
  }

  private static String configError(Runnable r) {
    return assertThrows(KeycloakConfigException.class, r::run).getMessage();
  }

  private static final String ALGS = "private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512,"
      + " ES256, ES384";
  private static final String PEM = "private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with:"
      + " openssl pkcs8 -topk8 -nocrypt)";

  // T4 — 규칙 1: 허용 목록 밖(대소문자 구분 · HS · none · 빈 값).
  @Test void privateKeyJwt_rejectsAnAlgorithmOutsideTheAllowlist() {
    for (String alg : new String[] {"rs256", "HS256", "none", "", "EdDSA", "RS256 ", "ES512"}) {
      assertEquals(ALGS, configError(() -> ClientAuthentication.privateKeyJwt(pem("rsa2048"), alg, null)), alg);
    }
  }

  // T4 — 규칙 2: PKCS#8 이 아닌 PEM 은 모두 같은 메시지이고 입력을 되울리지 않는다.
  @Test void privateKeyJwt_rejectsEveryNonPkcs8Pem_withoutEchoingIt() {
    String cert = "-----BEGIN CERTIFICATE-----\nMIIBszCCAVmgAwIBAgIUQ\n-----END CERTIFICATE-----";
    Map<String, String> bad = new java.util.LinkedHashMap<>();
    bad.put("pkcs1", pem("rsa2048-pkcs1"));
    bad.put("sec1", "-----BEGIN EC PRIVATE KEY-----\nMHcCAQEEIA\n-----END EC PRIVATE KEY-----");
    bad.put("encrypted", pem("rsa2048-encrypted"));
    bad.put("public", pem("rsa2048-pub"));
    bad.put("certificate", cert);
    bad.put("garbage", "zq7garbage-not-a-pem");
    bad.put("empty", "");
    bad.put("null", null);
    bad.put("bad base64", "-----BEGIN PRIVATE KEY-----\n!!!zq7notbase64!!!\n-----END PRIVATE KEY-----");
    bad.put("not der", "-----BEGIN PRIVATE KEY-----\nzq7AAAA\n-----END PRIVATE KEY-----");
    bad.put("only markers", "-----BEGIN PRIVATE KEY----------END PRIVATE KEY-----");
    bad.put("two blocks", pem("rsa2048") + "\n" + pem("ec-p256"));
    bad.forEach((name, value) -> {
      String m = configError(() -> ClientAuthentication.privateKeyJwt(value));
      assertEquals(PEM, m, name);
    });
    assertFalse(PEM.contains("zq7"));
  }

  // T4 — 규칙 3: 키 종류 · 곡선이 알고리즘과 어긋남.
  @Test void privateKeyJwt_rejectsAKeyThatDoesNotMatchTheAlgorithm() throws Exception {
    String[][] cases = {
        {"ec-p256", "RS256"}, {"ec-p256", "PS256"}, {"rsa2048", "ES256"}, {"ec-p384", "ES256"}, {"ec-p256", "ES384"},
        {"ec-p521", "ES384"}, {"ec-p521", "ES256"}};
    for (String[] c : cases) {
      assertEquals("private_key_jwt key does not match algorithm " + c[1],
          configError(() -> ClientAuthentication.privateKeyJwt(pem(c[0]), c[1], null)), c[0] + "/" + c[1]);
    }
    // 구조는 PKCS#8 이지만 RSA · EC 가 아닌 키(Ed25519)도 종류가 어긋난 것이다.
    byte[] ed = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPrivate().getEncoded();
    String edPem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(ed) + "\n-----END PRIVATE KEY-----";
    assertEquals("private_key_jwt key does not match algorithm RS256",
        configError(() -> ClientAuthentication.privateKeyJwt(edPem)));
    // secp256k1 는 P-256 과 체 크기가 같다 — 곡선 자체를 본다(공급자가 그 곡선을 지을 수 있을 때만).
    try {
      KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
      g.initialize(new ECGenParameterSpec("secp256k1"));
      byte[] k1 = g.generateKeyPair().getPrivate().getEncoded();
      String k1Pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(k1)
          + "\n-----END PRIVATE KEY-----";
      String m = configError(() -> ClientAuthentication.privateKeyJwt(k1Pem, "ES256", null));
      assertTrue(m.equals("private_key_jwt key does not match algorithm ES256") || m.equals(PEM), m);
    } catch (java.security.GeneralSecurityException unsupported) {
      // JDK 16+ 의 SunEC 는 secp256k1 을 짓지 않는다 — 그때는 잴 것이 없다
    }
  }

  // T4 — 규칙 4 · 5.
  @Test void privateKeyJwt_rejectsAShortRsaKeyAndAnEmptyKeyId() {
    assertEquals("private_key_jwt RSA key must be at least 2048 bits",
        configError(() -> ClientAuthentication.privateKeyJwt(pem("rsa1024"))));
    assertEquals("private_key_jwt keyId must not be empty",
        configError(() -> ClientAuthentication.privateKeyJwt(pem("rsa2048"), "RS256", "")));
  }

  // T4 — 순서: 여러 규칙을 어기면 첫 규칙의 메시지다.
  @Test void privateKeyJwt_validationOrder_firstBrokenRuleWins() {
    assertEquals(ALGS, configError(() -> ClientAuthentication.privateKeyJwt("zq7garbage", "HS256", "")));
    assertEquals(PEM, configError(() -> ClientAuthentication.privateKeyJwt("zq7garbage", "ES256", "")));
    assertEquals("private_key_jwt key does not match algorithm ES256",
        configError(() -> ClientAuthentication.privateKeyJwt(pem("rsa1024"), "ES256", "")));
    assertEquals("private_key_jwt RSA key must be at least 2048 bits",
        configError(() -> ClientAuthentication.privateKeyJwt(pem("rsa1024"), "RS256", "")));
  }

  // T4 — 시크릿 충돌(빈 시크릿도 설정된 시크릿이다). 메시지는 slice 1 과 같은 모양이다.
  @Test void privateKeyJwt_withClientSecret_isConfigError() {
    ClientAuthentication pk = ClientAuthentication.privateKeyJwt(pem("rsa2048"));
    for (char[] secret : new char[][] {"zq7pksecret".toCharArray(), new char[0]}) {
      assertEquals("clientSecret must not be set when client authentication is private_key_jwt",
          configError(() -> base().clientSecret(secret).clientAuthentication(pk).build()));
    }
    KeycloakConfig c = base().clientAuthentication(pk).build();
    assertEquals("private_key_jwt", c.getClientAuthentication().method());
  }

  // T5 — 문자열 표현 · 예외 · 스택 어디에도 PEM 조각이 없다. 방식 · alg · kid 는 보인다.
  @Test void privateKeyJwt_masking_neverRendersTheKey() {
    String fragment = pemFragment("rsa2048");
    ClientAuthentication pk = ClientAuthentication.privateKeyJwt(pem("rsa2048"), "PS256", "kid-1");
    assertEquals("ClientAuthentication[private_key_jwt, alg=PS256, kid=kid-1]", pk.toString());
    assertEquals("ClientAuthentication[private_key_jwt, alg=RS256]",
        ClientAuthentication.privateKeyJwt(pem("rsa2048")).toString());
    KeycloakConfig c = base().clientAuthentication(pk).build();
    for (String rendered : new String[] {pk.toString(), String.valueOf(pk), "" + c, c.toString()}) {
      assertFalse(rendered.contains(fragment), rendered);
    }
    for (String bad : new String[] {pem("rsa1024"), pem("rsa2048-pkcs1"), pem("ec-p384")}) {
      KeycloakConfigException e = assertThrows(KeycloakConfigException.class,
          () -> ClientAuthentication.privateKeyJwt(bad, "ES256", null));
      StringWriter trace = new StringWriter();
      e.printStackTrace(new PrintWriter(trace));
      String body = bad.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
      assertFalse(trace.toString().contains(body.substring(body.length() / 2, body.length() / 2 + 24)));
    }
  }

  @Test void privateKeyJwt_equality_isIdentity_andDiffersFromTls() {
    ClientAuthentication a = ClientAuthentication.privateKeyJwt(pem("rsa2048"));
    ClientAuthentication b = ClientAuthentication.privateKeyJwt(pem("rsa2048"));
    assertEquals(a, a);
    assertNotEquals(a, b);
    assertNotEquals(a, ClientAuthentication.tlsClientAuth());
    assertNotEquals(ClientAuthentication.tlsClientAuth(), a);
    assertEquals("private_key_jwt".hashCode(), a.hashCode());
  }

  @Test void newClientAssertion_refusesTlsAndNullArguments() {
    assertEquals("tls_client_auth has no client assertion", assertThrows(IllegalStateException.class,
        () -> ClientAuthentication.tlsClientAuth().newClientAssertion("app", ISSUER)).getMessage());
    ClientAuthentication pk = ClientAuthentication.privateKeyJwt(pem("rsa2048"));
    assertThrows(IllegalArgumentException.class, () -> pk.newClientAssertion(null, ISSUER));
    assertThrows(IllegalArgumentException.class, () -> pk.newClientAssertion("app", null));
  }

  /** 디코딩한 assertion — 머리 · 클레임 JSON 과 서명 검증 결과. */
  record Decoded(String header, String claims, boolean verified) {
    String str(String name) {
      Matcher m = Pattern.compile("\"" + name + "\":\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(claims + header);
      return m.find() ? m.group(1) : null;
    }

    long num(String name) {
      Matcher m = Pattern.compile("\"" + name + "\":(\\d+)").matcher(claims);
      assertTrue(m.find(), name);
      return Long.parseLong(m.group(1));
    }
  }

  static Decoded decode(String jwt, PublicKey key, String alg) throws Exception {
    String[] parts = jwt.split("\\.", -1);
    assertEquals(3, parts.length);
    Base64.Decoder d = Base64.getUrlDecoder();
    Signature s = ClientAssertionSigner.signature(alg);
    s.initVerify(key);
    s.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
    return new Decoded(new String(d.decode(parts[0]), StandardCharsets.UTF_8),
        new String(d.decode(parts[1]), StandardCharsets.UTF_8), s.verify(d.decode(parts[2])));
  }

  // T2 · T3 · T6 — RS256(kid 없음) · PS256(kid) · ES256 이 공개 키로 검증되고, 클레임이 정확히 그것이다.
  @Test void privateKeyJwt_assertion_verifiesAndCarriesExactlyTheClaims() throws Exception {
    Object[][] cases = {
        {"rsa2048", "RSA", "RS256", null}, {"rsa2048", "RSA", "PS256", "k-ps"}, {"ec-p256", "EC", "ES256", "k-es"},
        {"rsa2048", "RSA", "RS512", null}, {"rsa2048", "RSA", "PS384", null}};
    for (Object[] c : cases) {
      String alg = (String) c[2];
      String kid = (String) c[3];
      ClientAuthentication pk = ClientAuthentication.privateKeyJwt(pem((String) c[0]), alg, kid);
      Set<String> jtis = new HashSet<>();
      for (int i = 0; i < 2; i++) {
        Decoded d = decode(pk.newClientAssertion("app", ISSUER), publicKey(c[0] + "-pub", (String) c[1]), alg);
        assertTrue(d.verified(), alg);
        String wantHeader = "{\"alg\":\"" + alg + "\"" + (kid == null ? "" : ",\"kid\":\"" + kid + "\"") + "}";
        assertEquals(wantHeader, d.header());
        assertEquals("app", d.str("iss"));
        assertEquals("app", d.str("sub"));
        assertEquals(ISSUER, d.str("aud"));  // 문자열 하나 — 배열이 아니다
        assertTrue(d.claims().contains("\"aud\":\"" + ISSUER + "\""), d.claims());
        assertEquals(60, d.num("exp") - d.num("iat"));
        assertTrue(Math.abs(d.num("iat") - Instant.now().getEpochSecond()) <= 5);
        assertTrue(d.str("jti").length() >= 32, d.claims());
        jtis.add(d.str("jti"));
        // 정확히 이 클레임뿐이다
        assertEquals(6, d.claims().split(",\"").length, d.claims());
      }
      assertEquals(2, jtis.size(), "jti 가 요청마다 새것이어야 한다");
    }
  }

  @Test void privateKeyJwt_es384_signs() {
    String jwt = ClientAuthentication.privateKeyJwt(pem("ec-p384"), "ES384", null).newClientAssertion("app", ISSUER);
    assertEquals(96, Base64.getUrlDecoder().decode(jwt.substring(jwt.lastIndexOf('.') + 1)).length);  // P1363 r||s
  }

  // PEM 엄격성 — 앞뒤 공백을 걷어낸 입력은 PRIVATE KEY 블록 하나이고 그 밖에 아무것도 없어야 한다.
  @Test void privateKeyJwt_pem_acceptsSurroundingWhitespace_refusesAnyOtherText() {
    String key = pem("rsa2048").strip();
    assertEquals("private_key_jwt",
        ClientAuthentication.privateKeyJwt("\r\n \t" + key + "\n\n  \t\r\n").method());
    assertEquals("private_key_jwt", ClientAuthentication.privateKeyJwt(key.replace("\n", "\r\n")).method());
    Map<String, String> bad = new java.util.LinkedHashMap<>();
    bad.put("text before", "zq7 comment\n" + key);
    bad.put("text after", key + "\nzq7 trailer");
    bad.put("bag attributes before", "Bag Attributes\n    localKeyID: 01\n" + key);
    bad.put("two blocks", key + "\n" + key);
    bad.put("certificate after", key + "\n-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----");
    bad.forEach((name, value) -> assertEquals(PEM, configError(() -> ClientAuthentication.privateKeyJwt(value)), name));
  }

  // 서명 실패(검증 뒤에는 일어나지 않아야 한다)는 고정 메시지의 SDK 오류이고 원인을 달지 않는다.
  @Test void privateKeyJwt_signingFailure_isTheSdkErrorWithoutCause() throws Exception {
    java.security.PrivateKey rsa = KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate();
    io.github.xzawed.keycloak.core.exception.KeycloakSdkException e = assertThrows(
        io.github.xzawed.keycloak.core.exception.KeycloakSdkException.class,
        () -> new ClientAssertionSigner("ES256", null, rsa).sign("app", ISSUER));
    assertEquals("private_key_jwt client assertion could not be signed", e.getMessage());
    assertEquals(null, e.getCause());
  }

  @Test void json_escapesQuotesBackslashesAndControls() {
    assertEquals("\"a\\\"b\\\\c\\u000adé\"", ClientAssertionSigner.json("a\"b\\c\ndé"));
  }
}
