package io.github.xzawed.keycloak.core;

import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import io.github.xzawed.keycloak.core.exception.KeycloakSdkException;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.PSSParameterSpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * private_key_jwt(RFC 7523 §2.2 · OIDC Core §9) 의 키와 서명 — 설정 시점에 한 번 파싱·검증하고, 요청마다 새 client assertion 을 짓는다.
 * JDK 만 쓴다: core 는 의존이 없고 auth(Nimbus)와 admin(RESTEasy)이 같은 assertion 을 쓰려면 둘이 함께 보는 여기 있어야 한다(§4).
 *
 * <p>⚠️ 검사 순서는 아홉 언어가 같다(브리프 「Validation」) — 알고리즘 → PEM 형식 → 키 종류 → RSA 길이 → keyId. 메시지는 입력을 한 글자도
 * 싣지 않는다(키 재료 · PEM 조각 · kid 값 모두). 원인도 달지 않는다 — JCA 예외 메시지가 입력을 인용할 여지를 남기지 않는다.
 */
final class ClientAssertionSigner {
  static final String METHOD = "private_key_jwt";
  static final List<String> ALGORITHMS =
      // ⚠️ ES512 는 아홉 언어 모두 뺐다(Rust 가 새 크레이트 없이 P-521 로 서명하지 못한다 — 나중에 넓히는 것은 깨지 않는다).
      List.of("RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384");
  static final String BAD_ALGORITHM = "private_key_jwt algorithm must be one of " + String.join(", ", ALGORITHMS);
  static final String BAD_PEM = "private_key_jwt key must be an unencrypted PKCS#8 PEM private key"
      + " (convert with: openssl pkcs8 -topk8 -nocrypt)";
  static final String SHORT_RSA = "private_key_jwt RSA key must be at least 2048 bits";
  static final String EMPTY_KEY_ID = "private_key_jwt keyId must not be empty";
  static final String SIGNING_FAILED = "private_key_jwt client assertion could not be signed";
  /** assertion 의 수명(초) — exp = iat + 이것. */
  static final long LIFETIME_SECONDS = 60;

  private static final String BEGIN = "-----BEGIN PRIVATE KEY-----";
  private static final String END = "-----END PRIVATE KEY-----";
  private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

  final String algorithm;
  final String keyId; // null = 머리에 kid 없음
  private final PrivateKey signingKey;

  // 패키지 전용 — 운영 경로는 parse 뿐이다(테스트가 서명 실패를 지으려고 어긋난 짝을 직접 짓는다).
  ClientAssertionSigner(String algorithm, String keyId, PrivateKey signingKey) {
    this.algorithm = algorithm;
    this.keyId = keyId;
    this.signingKey = signingKey;
  }

  /** 설정 시점의 파싱 · 검증 — 실패는 {@link KeycloakConfigException}(입력을 싣지 않는다). null 알고리즘은 RS256 이다. */
  static ClientAssertionSigner parse(String pem, String algorithm, String keyId) {
    String alg = algorithm == null ? "RS256" : algorithm;
    if (!ALGORITHMS.contains(alg)) throw config(BAD_ALGORITHM);
    PrivateKey key = readPkcs8(pem);
    requireMatch(key, alg);
    if (key instanceof RSAPrivateKey rsa && rsa.getModulus().bitLength() < 2048) throw config(SHORT_RSA);
    if (keyId != null && keyId.isEmpty()) throw config(EMPTY_KEY_ID);
    return new ClientAssertionSigner(alg, keyId, key);
  }

  private static KeycloakConfigException config(String message) {
    return new KeycloakConfigException(message, null);
  }

  // 암호화되지 않은 PKCS#8 PEM 한 블록만 받는다 — 앞뒤 공백은 무시하고, 본문은 엄격한 base64(줄바꿈 · 공백만 건너뛴다).
  // PKCS#1(RSA PRIVATE KEY) · SEC1(EC PRIVATE KEY) · ENCRYPTED PRIVATE KEY · 공개 키 · 인증서는 머리부터 다르다.
  private static PrivateKey readPkcs8(String pem) {
    if (pem == null) throw config(BAD_PEM);
    String s = pem.strip();
    if (!s.startsWith(BEGIN) || !s.endsWith(END) || s.length() < BEGIN.length() + END.length()) throw config(BAD_PEM);
    String body = s.substring(BEGIN.length(), s.length() - END.length()).replaceAll("[\\r\\n\\t ]", "");
    byte[] der;
    try {
      der = Base64.getDecoder().decode(body);
    } catch (IllegalArgumentException e) {
      throw config(BAD_PEM);
    }
    // 구조가 PKCS#8 이지만 RSA · EC 가 아닌 키(Ed25519 등)는 형식이 아니라 종류가 어긋난 것이다 — 규칙 3 의 메시지를 받는다.
    for (String type : new String[] {"RSA", "EC", "RSASSA-PSS", "EdDSA", "XDH", "DSA"}) {
      try {
        return KeyFactory.getInstance(type).generatePrivate(new PKCS8EncodedKeySpec(der));
      } catch (GeneralSecurityException | RuntimeException e) {
        // 다음 종류를 본다
      }
    }
    throw config(BAD_PEM);
  }

  private static void requireMatch(PrivateKey key, String alg) {
    boolean ok;
    if (alg.startsWith("ES")) {
      ok = key instanceof ECPrivateKey ec && sameCurve(ec.getParams(), curveOf(alg));
    } else {
      ok = key instanceof RSAPrivateKey && "RSA".equals(key.getAlgorithm());
    }
    if (!ok) throw config("private_key_jwt key does not match algorithm " + alg);
  }

  private static String curveOf(String alg) {
    return "ES256".equals(alg) ? "secp256r1" : "secp384r1"; // 허용 목록의 ES 는 둘뿐이다
  }

  // 이름 붙은 곡선과 정확히 같은가 — 체 크기만 보면 secp256k1 도 256 비트다. 곡선(체 · a · b) · 생성점 · 위수 · 여인수를 본다.
  private static boolean sameCurve(ECParameterSpec have, String name) {
    ECParameterSpec want;
    try {
      AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
      p.init(new ECGenParameterSpec(name));
      want = p.getParameterSpec(ECParameterSpec.class);
    } catch (GeneralSecurityException e) {
      return false;
    }
    return have != null && have.getCurve().equals(want.getCurve()) && have.getGenerator().equals(want.getGenerator())
        && have.getOrder().equals(want.getOrder()) && have.getCofactor() == want.getCofactor();
  }

  /**
   * 새 client assertion — 요청마다 부른다(캐시 · 재사용 금지). 머리 {@code alg}(+ 설정 시 {@code kid}), 클레임은 정확히 iss = sub =
   * clientId · aud = audience(문자열 하나) · jti(UUIDv4 — 122 비트) · iat(벽시계 초) · exp = iat + 60.
   */
  String sign(String clientId, String audience) {
    long iat = Instant.now().getEpochSecond();
    StringBuilder header = new StringBuilder("{\"alg\":").append(json(algorithm));
    if (keyId != null) header.append(",\"kid\":").append(json(keyId));
    header.append('}');
    String claims = "{\"iss\":" + json(clientId) + ",\"sub\":" + json(clientId) + ",\"aud\":" + json(audience)
        + ",\"jti\":" + json(UUID.randomUUID().toString()) + ",\"iat\":" + iat + ",\"exp\":" + (iat + LIFETIME_SECONDS)
        + "}";
    String input = b64(header.toString()) + "." + b64(claims);
    try {
      Signature s = signature(algorithm);
      s.initSign(signingKey);
      s.update(input.getBytes(StandardCharsets.US_ASCII));
      return input + "." + B64URL.encodeToString(s.sign());
    } catch (GeneralSecurityException | RuntimeException e) {
      throw new KeycloakSdkException(SIGNING_FAILED, null);
    }
  }

  static Signature signature(String alg) throws GeneralSecurityException {
    String bits = alg.substring(2);
    switch (alg.charAt(0)) {
      case 'R':
        return Signature.getInstance("SHA" + bits + "withRSA");
      case 'E':
        return Signature.getInstance("SHA" + bits + "withECDSAinP1363Format");
      default: {
        Signature pss = Signature.getInstance("RSASSA-PSS");
        String digest = "SHA-" + bits;
        pss.setParameter(new PSSParameterSpec(digest, "MGF1", new MGF1ParameterSpec(digest),
            Integer.parseInt(bits) / 8, 1));
        return pss;
      }
    }
  }

  private static String b64(String json) {
    return B64URL.encodeToString(json.getBytes(StandardCharsets.UTF_8));
  }

  // JSON 문자열 — 따옴표 · 역슬래시 · 제어 문자만 이스케이프한다(나머지는 UTF-8 그대로).
  static String json(String v) {
    StringBuilder out = new StringBuilder(v.length() + 2).append('"');
    for (int i = 0; i < v.length(); i++) {
      char c = v.charAt(i);
      if (c == '"' || c == '\\') {
        out.append('\\').append(c);
      } else if (c < 0x20) {
        out.append(String.format("\\u%04x", (int) c));
      } else {
        out.append(c);
      }
    }
    return out.append('"').toString();
  }
}
