package io.github.xzawed.keycloak.auth;

import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.oauth2.sdk.auth.ClientAuthentication;
import com.nimbusds.oauth2.sdk.auth.PKITLSClientAuthentication;
import com.nimbusds.oauth2.sdk.auth.PrivateKeyJWT;
import com.nimbusds.oauth2.sdk.id.ClientID;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;

/**
 * 설정의 클라이언트 인증 방식({@link KeycloakConfig#getClientAuthentication()})을 Nimbus 의 클라이언트 인증으로 바꾼다 — 방식별 판정은
 * 전부 여기 있다. ⚠️ {@code AuthClient} 는 네트워크 경계 파일이라 실서버 통합 실행만 그 줄을 재는데(scripts/integration-coverage.mjs),
 * 그 실행은 시크릿 모드라 방식 전용 줄을 거기 두면 통합이 한 번도 실행하지 않는 줄 · 함수가 된다. 이 파일은 단위 게이트가 잰다.
 */
final class ClientAuthMethods {
  static final String PRIVATE_KEY_JWT = "private_key_jwt";
  /** 서명은 core 가 했다 — Nimbus 가 우리 assertion 을 받지 못하는 일은 없어야 하지만, 그 예외가 §4 경계를 넘지 않게 한다. */
  static final String NOT_SIGNED = "private_key_jwt client assertion could not be signed";

  private ClientAuthMethods() {}

  /**
   * 설정한 방식의 Nimbus 인증, 방식이 없으면(기본 — 시크릿이면 Basic · 없으면 공개 클라이언트) null. 시크릿과 방식은 함께 둘 수 없다
   * (KeycloakConfig.build).
   *
   * <p>tls_client_auth(RFC 8705 §2.1) — 폼 client_id 만(Authorization · client_secret 없음 — Keycloak 26.6 실측: x509 클라이언트는
   * Basic {@code id:} 를 400 · introspection 401 로 거부한다). 소켓 팩토리는 넘기지 않는다(null) — 인증서는 우리 운송이 설정의
   * sslContext 로 내밀거나 앞단 프록시가 내민다.
   *
   * <p>private_key_jwt(RFC 7523 §2.2) — 부를 때마다 core 가 새 assertion 을 서명한다(캐시 · 재사용 없음 — 요청을 지을 때마다 불린다).
   * aud 는 검증기가 토큰 iss 로 기대하는 issuer 문자열 하나다(frontendUrl 이면 공개 issuer). Nimbus 는 폼에 client_assertion ·
   * client_assertion_type 만 싣는다(client_id · Authorization 없음). 원인은 달지 않는다(그 메시지가 assertion 을 인용할 수 있다).
   */
  static ClientAuthentication of(KeycloakConfig config, String issuer) {
    io.github.xzawed.keycloak.core.ClientAuthentication method = config.getClientAuthentication();
    if (method == null) return null;
    if (!PRIVATE_KEY_JWT.equals(method.method())) {
      return new PKITLSClientAuthentication(new ClientID(config.getClientId()), (javax.net.ssl.SSLSocketFactory) null);
    }
    String assertion = method.newClientAssertion(config.getClientId(), issuer);
    try {
      return new PrivateKeyJWT(SignedJWT.parse(assertion));
    } catch (java.text.ParseException | RuntimeException e) {
      throw new KeycloakAuthException(NOT_SIGNED, null, null);
    }
  }

  /**
   * 코드 교환 · refresh · logout 이 클라이언트 인증을 싣는가 — 시크릿이 있거나 private_key_jwt 일 때. 그 밖(공개 클라이언트 ·
   * tls_client_auth)은 폼 client_id 만 싣는다(tls 는 인증서가 인증한다).
   */
  static boolean authenticatesPublicFlows(KeycloakConfig config) {
    io.github.xzawed.keycloak.core.ClientAuthentication method = config.getClientAuthentication();
    return config.getClientSecret() != null || (method != null && PRIVATE_KEY_JWT.equals(method.method()));
  }
}
