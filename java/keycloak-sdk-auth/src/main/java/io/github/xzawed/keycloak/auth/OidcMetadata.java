package io.github.xzawed.keycloak.auth;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import java.net.URI;
public final class OidcMetadata {
  private final String issuer;
  private final URI authorizationEndpoint, tokenEndpoint, introspectionEndpoint, endSessionEndpoint, jwksUri;
  private OidcMetadata(String issuer, URI auth, URI token, URI introspect, URI endSession, URI jwks) {
    this.issuer = issuer; this.authorizationEndpoint = auth; this.tokenEndpoint = token;
    this.introspectionEndpoint = introspect; this.endSessionEndpoint = endSession; this.jwksUri = jwks;
  }
  // 후행 슬래시 제거. 정규식(`replaceAll("/+$", "")`)이 아니라 선형 스캔인 이유:
  //  (1) `/+$`는 매칭 실패 위치마다 다시 시도하며 슬래시를 되짚어 입력 길이에 대해 초선형이 될 수
  //      있다(SonarCloud java:S8786). `serverUrl`은 설정값이라 실위험은 낮지만 고칠 이유도 낮다.
  //  (2) ⚠️ **동형성** — 같은 일을 하는 아홉 언어 중 go(`TrimRight`)·dotnet(`TrimEnd`)·php(`rtrim`)
  //      ·rust(`trim_end_matches`)·kotlin(`trimEnd`) 다섯이 이미 선형 문자열 트림을 쓴다. 정규식을
  //      쓰던 것은 java·node·ruby 셋뿐이었고, 그 셋을 나머지에 맞춘다.
  // 동작은 정규식과 **동일**하다(후행 슬래시를 전부 제거, 내부 슬래시는 보존) — OidcMetadataTest가
  // 교체 전 구현에 대해 먼저 통과한 뒤 그대로 유지됨을 확인했다.
  private static String stripTrailingSlashes(String s) {
    int end = s.length();
    while (end > 0 && s.charAt(end - 1) == '/') {
      end--;
    }
    return s.substring(0, end);
  }

  // ⚠️ issuer 는 Keycloak 이 토큰 iss · 디스커버리 issuer 에 쓰는 형태 그대로다 — `/realms/` + realm 의 issuer 조각
  // (Keycloak 26.6 실측: `my realm` → `my%20realm`). 날것 realm 으로 지으면 그런 realm 의 토큰이 전부 iss 불일치로
  // 거부됐다(RealmIssuerSegmentTest).
  // ⚠️ 기준이 둘이다(FrontendUrlTest) — issuer 와 브라우저가 여는 인가 엔드포인트는 frontendUrl(미설정이면 serverUrl)에서,
  // SDK 가 직접 보내는 token · introspection · logout(back-channel POST) · JWKS 는 언제나 serverUrl 에서 짓는다. back-channel
  // 기준을 issuer 에서 파생하면 프록시 뒤의 공개 URL 로 요청이 나간다. 미설정이면 두 기준이 같아 예전과 바이트 단위로 같다.
  public static OidcMetadata forRealm(KeycloakConfig c) {
    String segment = "/realms/" + issuerSegment(c.getRealm());
    String backChannel = stripTrailingSlashes(c.getServerUrl()) + segment;
    String issuer = c.getFrontendUrl() == null ? backChannel : stripTrailingSlashes(c.getFrontendUrl()) + segment;
    String oc = backChannel + "/protocol/openid-connect";
    return new OidcMetadata(issuer,
        URI.create(issuer + "/protocol/openid-connect/auth"), URI.create(oc + "/token"),
        URI.create(oc + "/token/introspect"), URI.create(oc + "/logout"),
        URI.create(oc + "/certs"));
  }
  // Keycloak 의 issuer 조각: UTF-8 바이트 중 A-Z a-z 0-9 - . _ ~ ' 만 그대로, 나머지는 대문자 %XX. `'` 를 남기는 것이
  // RFC 3986 unreserved 와 다른 점이다(Keycloak 실측 `s'` → `s'`). unreserved 문자를 인코딩하면 Keycloak 이 400
  // missingNormalization 으로 거부하므로 그 집합은 절대 %XX 로 바꾸지 않는다. admin 경로 인코더(AdminPath)와는 별개다.
  private static String issuerSegment(String realm) {
    StringBuilder out = new StringBuilder();
    for (byte b : realm.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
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
  public String getIssuer() { return issuer; }
  public URI getAuthorizationEndpoint() { return authorizationEndpoint; }
  public URI getTokenEndpoint() { return tokenEndpoint; }
  public URI getIntrospectionEndpoint() { return introspectionEndpoint; }
  public URI getEndSessionEndpoint() { return endSessionEndpoint; }
  public URI getJwksUri() { return jwksUri; }
}
