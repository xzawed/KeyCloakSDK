package io.github.xzawed.keycloak.admin;

import io.github.xzawed.keycloak.core.ClientAuthentication;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.core.MultivaluedMap;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * admin 자기 그랜트의 private_key_jwt(RFC 7523 §2.2) — keycloak-admin-client 의 {@code TokenManager} 는 시크릿이 null 이면 폼에
 * {@code client_id} 만 싣는다(slice 1 · tls_client_auth 와 같은 길). 이 필터가 그 클라이언트의 토큰 엔드포인트 POST(그랜트 · 갱신)와 logout
 * POST({@code Keycloak.close()} 가 refresh token 이 있으면 보낸다)의 폼에 {@code client_assertion_type} · {@code client_assertion} 을
 * <b>설정한다</b> — {@code putSingle} 이라 두 번 돌아도 하나씩이다. assertion 은 필터가 돌 때마다 새로 서명한다(캐시 · 재사용 없음).
 *
 * <p>엔티티: admin-client 26.0.13 의 {@code TokenManager.grantToken/refreshToken/logout} 은 {@code Form.asMap()} — 요청마다 새
 * {@link MultivaluedMap} — 을 {@code TokenService} 프록시에 넘긴다(javap). 그 모양이 아니면(라이브러리가 바뀌었다) 인증 없이 보내지 않고
 * 요청을 실패시킨다.
 *
 * <p>aud 는 auth 레인 검증기가 토큰 iss 로 기대하는 issuer 문자열이다 — admin 은 auth 를 모르므로(§4) 그 계산의 쌍둥이를 여기 두고
 * ({@link #issuer}), 둘의 같음은 두 모듈을 함께 보는 {@code keycloak-sdk} 모듈의 {@code ClientAssertionAudienceTwinTest} 가 잰다.
 */
final class ClientAssertionFilter implements ClientRequestFilter {
  /** admin-client 의 BasicAuthFilter 자리 — 인증 단계. */
  static final int PRIORITY = Priorities.AUTHENTICATION;
  static final String ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
  static final String NOT_A_FORM =
      "admin token request is not a form; the private_key_jwt client assertion cannot be attached";
  private static final String LOGOUT_PATH_SUFFIX = "/protocol/openid-connect/logout";

  private final ClientAuthentication method;
  private final String clientId;
  private final String audience;

  ClientAssertionFilter(KeycloakConfig config) {
    this.method = config.getClientAuthentication();
    this.clientId = config.getClientId();
    this.audience = issuer(config);
  }

  /** private_key_jwt 설정이면 필터, 아니면 null(등록하지 않는다). */
  static ClientAssertionFilter forConfig(KeycloakConfig config) {
    ClientAuthentication m = config.getClientAuthentication();
    return m != null && "private_key_jwt".equals(m.method()) ? new ClientAssertionFilter(config) : null;
  }

  static boolean inScope(String method, java.net.URI uri) {
    return HttpMethod.POST.equals(method) && (uri.getRawPath().endsWith(TokenResponseGuard.TOKEN_PATH_SUFFIX)
        || uri.getRawPath().endsWith(LOGOUT_PATH_SUFFIX));
  }

  @Override
  @SuppressWarnings("unchecked")
  public void filter(ClientRequestContext request) throws IOException {
    if (!inScope(request.getMethod(), request.getUri())) return;
    if (!(request.getEntity() instanceof MultivaluedMap<?, ?> entity)) throw new IOException(NOT_A_FORM);
    MultivaluedMap<String, String> form = (MultivaluedMap<String, String>) entity;
    form.putSingle("client_assertion_type", ASSERTION_TYPE);
    form.putSingle("client_assertion", method.newClientAssertion(clientId, audience));
  }

  /**
   * 레인의 issuer — auth {@code OidcMetadata.forRealm} 의 쌍둥이: {frontendUrl, 없으면 serverUrl}(뒤 슬래시 제거) + {@code /realms/} +
   * realm 의 UTF-8 바이트 중 {@code A-Z a-z 0-9 - . _ ~ '} 만 그대로, 나머지는 대문자 {@code %XX}(Keycloak 의 iss).
   */
  static String issuer(KeycloakConfig config) {
    String base = config.getFrontendUrl() != null ? config.getFrontendUrl() : config.getServerUrl();
    int end = base.length();
    while (end > 0 && base.charAt(end - 1) == '/') end--;
    StringBuilder out = new StringBuilder(base.substring(0, end)).append("/realms/");
    for (byte b : config.getRealm().getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xFF;
      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
          || c == '-' || c == '.' || c == '_' || c == '~' || c == '\'') {
        out.append((char) c);
      } else {
        out.append('%').append("0123456789ABCDEF".charAt(c >> 4)).append("0123456789ABCDEF".charAt(c & 0xF));
      }
    }
    return out.toString();
  }
}
