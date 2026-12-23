package io.github.xzawed.keycloak.core;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.time.Duration;
import java.util.*;

public final class KeycloakConfig {
  /**
   * The JWS {@code alg} names {@link Builder#signatureAlgorithms} accepts, exact case — the algorithms the SDK's JWT
   * validator verifies with a public JWK: RSA (RS256/384/512, PS256/384/512) and EC (ES256/384/512). Any other name
   * ({@code none}, every HS* — a JWKS holds public keys only —, ES256K, EdDSA, a typo, other case) fails
   * {@link Builder#build()} with {@code unsupported signature algorithm: <name>}.
   */
  // Nimbus 의 JWSAlgorithm.Family.RSA ∪ Family.EC 에서 이 SDK 가 검증하지 못하는 ES256K(JDK 의 SunEC 에 secp256k1 이 없다)를
  // 뺀 것이다 — core 는 Nimbus 를 모르므로 이름으로 적고, auth 의 SupportedSignatureAlgorithmsTest 가 그 유도와 각 이름의 실제
  // 서명 · 검증을 잰다. Family.ED(EdDSA · Ed25519 · Ed448)는 Nimbus 의 키 선택이 OKP 키를 java 키로 바꾸지 못해 검증되지 않는다.
  // 검증기의 deprecated forRealm(Set<JWSAlgorithm>) 도 이 목록으로 거부한다(목록은 여기 하나다).
  public static final List<String> SUPPORTED_SIGNATURE_ALGORITHMS =
      List.of("RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "ES512");

  private final String serverUrl, realm, clientId;
  private final String frontendUrl;                // nullable — 미설정 · 정확히 "" 이면 null(= serverUrl)
  private final char[] clientSecret;               // nullable (public client)
  private final List<String> scopes;
  private final String expectedAudience;           // nullable — 미설정 · 정확히 "" 이면 clientId로 대체
  private final List<String> signatureAlgorithms;  // JWT 서명 검증 허용 알고리즘 핀
  private final Duration connectTimeout, readTimeout, clockSkew;
  private final Duration jwksMinRefetch;           // 미해결 kid 재조회 최소 간격(DoS 증폭 상한)
  private final javax.net.ssl.SSLContext sslContext; // nullable — 미설정이면 JVM 기본 TLS
  private final ClientAuthentication clientAuthentication; // nullable — 미설정이면 기본(시크릿이면 Basic · 없으면 공개 클라이언트)

  private KeycloakConfig(Builder b) {
    this.serverUrl = Builder.canonicalServerUrl(b.serverUrl); this.realm = b.realm; this.clientId = b.clientId;
    this.frontendUrl = Builder.isUnset(b.frontendUrl) ? null : Builder.canonicalServerUrl(b.frontendUrl);
    this.clientSecret = b.clientSecret == null ? null : b.clientSecret.clone();
    this.scopes = List.copyOf(b.scopes);
    this.expectedAudience = b.expectedAudience;
    this.signatureAlgorithms = List.copyOf(b.signatureAlgorithms);
    this.connectTimeout = b.connectTimeout; this.readTimeout = b.readTimeout;
    this.clockSkew = b.clockSkew; this.jwksMinRefetch = b.jwksMinRefetch;
    this.sslContext = b.sslContext;
    this.clientAuthentication = b.clientAuthentication;
  }
  /**
   * The server URL in canonical form — the scheme lowercased, the port without leading zeros and dropped when it is the
   * scheme default (http 80, https 443); host and path exactly as given (a trailing slash is kept). Keycloak writes its
   * {@code iss} that way, and every URL the SDK derives (issuer, OIDC endpoints, JWKS, admin) starts from this value —
   * except the issuer and the authorization endpoint when {@link #getFrontendUrl()} is set.
   */
  public String getServerUrl() { return serverUrl; }
  /**
   * The public URL browsers use and that Keycloak writes in the token {@code iss} (its hostname, or the realm's Frontend
   * URL) when it differs from {@link #getServerUrl()}, which the SDK itself calls — {@code null} when unset or set to
   * exactly {@code ""}, which means "the same as serverUrl". When set, the expected issuer (access tokens and id_tokens)
   * and the authorization URL come from it, and only that issuer is accepted; token, introspection, logout, JWKS and
   * admin requests still go to serverUrl. It is validated and canonicalised exactly like serverUrl.
   */
  public String getFrontendUrl() { return frontendUrl; }
  public String getRealm() { return realm; }
  public String getClientId() { return clientId; }
  public char[] getClientSecret() { return clientSecret == null ? null : clientSecret.clone(); }
  public List<String> getScopes() { return scopes; }
  /**
   * The value the JWT `aud` containment check expects — clientId if unset or set to exactly "" (a whitespace-only
   * value is kept as given). The default
   * realm does not put the client id in the aud of client-credentials tokens (that needs an audience protocol
   * mapper), so this can be overridden with the audience actually issued, such as a resource server name. It is
   * the expected value for access tokens (`validate`) — the aud of the id_token that `exchangeCode` verifies along
   * with the nonce is checked against clientId regardless of this value (OIDC Core §3.1.3.7).
   */
  public String getExpectedAudience() {
    return expectedAudience == null || expectedAudience.isEmpty() ? clientId : expectedAudience;
  }
  /**
   * Pinned algorithms allowed when verifying JWT signatures (default ["RS256"]). Configurable for ES256/PS256
   * realms.
   */
  public List<String> getSignatureAlgorithms() { return signatureAlgorithms; }
  public Duration getConnectTimeout() { return connectTimeout; }
  public Duration getReadTimeout() { return readTimeout; }
  public Duration getClockSkew() { return clockSkew; }
  /**
   * Minimum interval (default 30 seconds) between JWKS refetches caused by an unresolved kid (key rotation) — the
   * DoS amplification cap.
   */
  public Duration getJwksMinRefetch() { return jwksMinRefetch; }
  /**
   * The TLS context every HTTP request the SDK sends uses, or {@code null} (the default) for the JVM default — see
   * {@link Builder#sslContext}.
   */
  public javax.net.ssl.SSLContext getSslContext() { return sslContext; }
  /**
   * How the client authenticates without a secret, or {@code null} (the default) — see
   * {@link Builder#clientAuthentication}.
   */
  public ClientAuthentication getClientAuthentication() { return clientAuthentication; }

  public static Builder builder() { return new Builder(); }

  public static final class Builder {
    private String serverUrl, realm, clientId;
    private String frontendUrl;
    private char[] clientSecret;
    private List<String> scopes = new ArrayList<>();
    private String expectedAudience;
    private List<String> signatureAlgorithms = new ArrayList<>(List.of("RS256"));
    private Duration connectTimeout = Duration.ofSeconds(10);
    private Duration readTimeout = Duration.ofSeconds(30);
    private Duration clockSkew = Duration.ofSeconds(30);
    private Duration jwksMinRefetch = Duration.ofSeconds(30);   // Nimbus DEFAULT_RATE_LIMIT_MIN_INTERVAL(30s) 동형
    private javax.net.ssl.SSLContext sslContext;
    private ClientAuthentication clientAuthentication;

    public Builder serverUrl(String v) { this.serverUrl = v; return this; }
    /**
     * The public URL browsers use and that Keycloak writes in the token {@code iss} (its hostname, or the realm's
     * Frontend URL) when it differs from {@link #serverUrl}, which the SDK itself calls. When set, the expected issuer
     * and the authorization URL come from it; token, introspection, logout, JWKS and admin requests still go to
     * serverUrl. Unset, {@code null} or exactly {@code ""} means serverUrl. {@link #build()} validates and canonicalises
     * it like serverUrl and refuses a bad value with
     * {@code frontendUrl must be an absolute http(s) URL: <reason>} ({@link KeycloakConfigException}).
     */
    public Builder frontendUrl(String v) { this.frontendUrl = v; return this; }
    public Builder realm(String v) { this.realm = v; return this; }
    public Builder clientId(String v) { this.clientId = v; return this; }
    public Builder clientSecret(char[] v) { this.clientSecret = v == null ? null : v.clone(); return this; }
    public Builder scopes(String... v) { this.scopes = v == null ? null : Arrays.asList(v); return this; }
    public Builder expectedAudience(String v) { this.expectedAudience = v; return this; }
    public Builder signatureAlgorithms(String... v) {
      this.signatureAlgorithms = v == null ? null : Arrays.asList(v); return this;
    }
    public Builder connectTimeout(Duration v) { this.connectTimeout = v; return this; }
    public Builder readTimeout(Duration v) { this.readTimeout = v; return this; }
    /**
     * Tolerance for the JWT {@code exp}/{@code nbf} checks (default 30 seconds). It is applied in <b>whole seconds,
     * rounded down</b> — 1500 ms tolerates 1 second, never more. {@link #build()} refuses a negative value and one whose
     * whole seconds exceed {@link Integer#MAX_VALUE} with {@link KeycloakConfigException}.
     */
    public Builder clockSkew(Duration v) { this.clockSkew = v; return this; }
    public Builder jwksMinRefetch(Duration v) { this.jwksMinRefetch = v; return this; }
    /**
     * The TLS context for every HTTP request the SDK sends — token, refresh, code exchange, introspection and logout
     * requests, the JWKS fetch, and the admin client (its own client-credentials grant included). Use it to trust a
     * private CA (its trust managers replace the JVM default trust anchors) and to present a client certificate (mTLS,
     * through its key managers). Certificate and hostname verification stay on; the SDK keeps building its own transport
     * (redirects off, timeouts and response caps unchanged). Unset or {@code null} means the JVM default, exactly as
     * before. The context must be initialised.
     *
     * <p>When a RESTEasy {@code ClientConfigProvider} is on the classpath (for example WildFly Elytron), RESTEasy 6.2
     * still uses this context for the admin client's TLS sockets — the provider's {@code SSLContext} is consulted only
     * when no context is set; with this unset, the container's policy governs admin TLS as before.
     */
    public Builder sslContext(javax.net.ssl.SSLContext v) { this.sslContext = v; return this; }
    /**
     * How the client authenticates when it does not use a client secret. Unset or {@code null} keeps the default — HTTP
     * Basic with clientSecret, or a public client without one (client_credentials, introspection and the admin client
     * then refuse with {@link KeycloakConfigException}). {@link ClientAuthentication#tlsClientAuth()} makes the client
     * confidential through its TLS client certificate (RFC 8705 §2.1): every request that identifies the client sends
     * {@code client_id} as a form field with no {@code Authorization} header and no {@code client_secret}, and those
     * operations no longer refuse. The certificate may come from {@link #sslContext} or from a proxy in front of
     * Keycloak. {@link ClientAuthentication#privateKeyJwt(String, String, String)} makes the client confidential
     * through a signed JWT: those requests send a fresh {@code client_assertion} instead. {@link #build()} refuses
     * either together with a clientSecret:
     * {@code clientSecret must not be set when client authentication is <method>}.
     */
    public Builder clientAuthentication(ClientAuthentication v) { this.clientAuthentication = v; return this; }

    public KeycloakConfig build() {
      require(serverUrl, "serverUrl"); require(realm, "realm"); require(clientId, "clientId");
      // ⚠️ realm 이 정확히 "." · ".." 이면 /admin/realms/{realm} · /realms/{realm}/… 경로가 접힌다(admin 인자 쪽 규칙과 동형).
      if (realm.equals(".") || realm.equals(".."))
        throw new KeycloakConfigException("realm cannot be \".\" or \"..\"", null);
      // 짝 없는 서로게이트 — Keycloak 에 있을 수 없는 이름이고, getBytes 는 '?' 로 바꿔 다른 realm 을 부른다.
      if (!java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(realm))
        throw new KeycloakConfigException("realm has no valid UTF-8 encoding", null);
      requireNoNulls(scopes, "scopes"); requireNoNulls(signatureAlgorithms, "signatureAlgorithms");
      if (signatureAlgorithms.isEmpty())
        throw new KeycloakConfigException("signatureAlgorithms must be non-empty", null);
      requireSupportedSignatureAlgorithms(signatureAlgorithms);
      requireHttpUrl(serverUrl, "serverUrl");
      // frontendUrl 은 같은 규칙 함수 · 같은 사유로 거부한다(필드 이름만 다르다). 미설정 · 정확히 "" 는 serverUrl 이다.
      if (!isUnset(frontendUrl)) requireHttpUrl(frontendUrl, "frontendUrl");
      requireTimeout(connectTimeout, "connectTimeout");
      requireTimeout(readTimeout, "readTimeout");
      requireNonNegative(clockSkew, "clockSkew");
      // ⚠️ 검증기는 정수 초를 Nimbus 의 int(setMaxClockSkew)로 넘긴다 — 넘치면 (int) 가 감겨 2^31 초는 음수, 2^32+30 초는
      // 30 초가 됐다(조용히 다른 허용폭). 소수 초는 내림 그대로다(더 엄격할 뿐 넓히지 않는다 — 1500 ms 는 계속 받는다).
      if (clockSkew.getSeconds() > Integer.MAX_VALUE)
        throw new KeycloakConfigException("clockSkew must be <= " + Integer.MAX_VALUE + " seconds", null);
      requireNonNegative(jwksMinRefetch, "jwksMinRefetch");
      requireMillis(jwksMinRefetch, "jwksMinRefetch");
      requireTlsContext(sslContext);
      // 인증서로 인증하는 기밀 클라이언트에 시크릿을 함께 두면 어느 쪽을 보낼지가 모호하다 — 설정 오류다. 시크릿 값은 싣지 않는다.
      if (clientAuthentication != null && clientSecret != null)
        throw new KeycloakConfigException("clientSecret must not be set when client authentication is "
            + clientAuthentication.method(), null);
      return new KeycloakConfig(this);
    }
    // 핀 밖의 이름은 설정에서 거부한다 — 지나가면 검증기가 만들어진 뒤 모든 토큰이 「algorithm not allowed」 로 거부됐다
    // (소문자 · 오타 · none · HS — 등록부 signature-algorithms-unchecked-at-config). 목록 순서대로 처음 걸린 이름을 싣는다.
    private static void requireSupportedSignatureAlgorithms(List<String> names) {
      for (String name : names) {
        if (!SUPPORTED_SIGNATURE_ALGORITHMS.contains(name))
          throw new KeycloakConfigException("unsupported signature algorithm: " + name, null);
      }
    }
    // ⚠️ 초기화되지 않은 SSLContext(IllegalStateException) · DTLS 컨텍스트(UnsupportedOperationException)는 여기서 거부한다 —
    // 안 그러면 첫 요청에서 JDK 예외가 공개 API 로 샌다(§4). 메시지는 필드만 싣는다(키 재료는 메시지에 오지 않는다).
    private static void requireTlsContext(javax.net.ssl.SSLContext v) {
      if (v == null) return;
      try {
        v.getSocketFactory();
      } catch (RuntimeException e) {
        throw new KeycloakConfigException("sslContext must be an initialised TLS context", null);
      }
    }
    private static void require(String v, String name) {
      if (v == null || v.isBlank())
        throw new KeycloakConfigException("Missing required config: " + name, null);
    }
    // ⚠️ null 배열·null 원소는 여기서 거부한다 — 안 그러면 Arrays.asList·List.copyOf 가 JDK NPE 로 공개 API 에
    // 샜다(독립 레그 실측). 설정값이므로 다른 builder 검증과 같은 KeycloakConfigException 이다.
    private static void requireNoNulls(List<String> v, String name) {
      if (v == null || v.contains(null))
        throw new KeycloakConfigException(name + " must not be null or contain null", null);
    }
    // ⚠️ 형식이 틀린 serverUrl 은 여기서 거부한다 — 안 그러면 첫 호출에서 하위 예외가 공개 API 로 샜다(상대 URL
    // 은 Nimbus SerializeException 자체, 공백은 URI.create 의 IAE, `http://::1` 은 SerializeException — 실측
    // 2026-09-25). Rust 는 같은 값을 `KeycloakError::Config` 로 거부한다. ⚠️ host 는 요구하지 않는다 — 밑줄
    // 호스트(docker compose 서비스 이름)는 registry-based authority 라 getHost() 가 null 이다 — 호스트는 URL 쪽에서
    // 본다. 메시지에는 사유만 싣고 원인도 붙이지 않는다(URISyntaxException 의 message 는 입력 전체를 되울리고,
    // 원인 사슬은 printStackTrace 의 「Caused by:」 로 찍힌다). 아홉 언어 공유 규칙 (a)–(f), Kotlin 자매와 동형.
    private static void requireHttpUrl(String v, String field) {
      for (int i = 0; i < v.length(); i++) {
        char ch = v.charAt(i);
        if (ch <= 0x20 || ch == 0x7f) throw badUrl(field, "contains whitespace or a control character");
      }
      java.net.URI u;
      try {
        u = new java.net.URI(v);
      } catch (java.net.URISyntaxException e) {
        throw badUrl(field, e.getReason());
      }
      if (!u.isAbsolute()) throw badUrl(field, "not absolute");
      if (!"http".equalsIgnoreCase(u.getScheme()) && !"https".equalsIgnoreCase(u.getScheme()))
        throw badUrl(field, "scheme must be http or https");
      // "http:foo" 는 스킴이 http 인 불투명 URI 라 toURL() 도 성공한다 — authority 부재를 따로 본다.
      if (u.getRawAuthority() == null) throw badUrl(field, "missing authority");
      if (u.getRawQuery() != null || u.getRawFragment() != null) throw badUrl(field, "query or fragment not allowed");
      java.net.URL url;
      try {
        url = u.toURL();
      } catch (java.net.MalformedURLException e) {
        // 예: "http://::1" — URI 는 파싱되지만 URL 이 안 된다(실측). ⚠️ 사유는 고정이다 — 이 예외의 메시지는 입력 조각을
        // 인용한다(`Error at index 0 in: ":1:80"` · `in: "65536x"` — 실측).
        throw badUrl(field, "unparseable");
      }
      // "http://:8080" 은 URI 가 registry-based authority 로 받고 toURL() 도 통과한다 — 빈 호스트를 따로 본다.
      if (url.getHost().isEmpty()) throw badUrl(field, "missing host");
      // ⚠️ URL 은 포트를 Integer.parseInt 로 읽어 부호를 받는다 — `:+80` · `:-1` 이 통과했다(실측). 밑줄 호스트는 URI 가
      // registry-based 라 포트 문법을 보지 않는다. 적힌 포트는 ASCII 숫자만이다.
      String hostPort = url.getAuthority().substring(url.getAuthority().lastIndexOf('@') + 1);
      int colon = hostPort.indexOf(':', hostPort.lastIndexOf(']') + 1);
      String port = colon < 0 ? "" : hostPort.substring(colon + 1);
      for (int i = 0; i < port.length(); i++) {
        if ("0123456789".indexOf(port.charAt(i)) < 0) throw badUrl(field, "port must be digits");
      }
      // ⚠️ 포트 범위는 URI·URL 어느 쪽도 보지 않는다 — :65536 은 여기까지 통과하고 연결 시점에 IAE("port out of
      // range")로 샜다(독립 레그 실측). URL 의 포트를 본다 — 밑줄 호스트는 URI 가 포트를 읽지 못한다. -1 은 생략이다.
      // 빈 포트(`host:`)도 1–65535 밖이다 — URL 은 그것을 생략(-1)으로 읽는다(실측).
      if (url.getPort() == 0 || url.getPort() > 65535 || (colon >= 0 && port.isEmpty()))
        throw badUrl(field, "port out of range");
      // ⚠️ userinfo 는 받지 않는다 — Keycloak 의 iss 에는 없어 모든 토큰이 거부됐다. 사유는 고정이다(입력 조각을 싣지 않는다).
      if (authorityOf(v).indexOf('@') >= 0) throw badUrl(field, "userinfo not allowed");
    }
    /** {@code ://} 뒤부터 첫 {@code /} 앞(없으면 끝)까지 — 검증을 지난 값에만 쓴다(?·# 는 이미 거부됐다). */
    private static String authorityOf(String v) {
      int start = v.indexOf("://") + 3;
      int slash = v.indexOf('/', start);
      return slash < 0 ? v.substring(start) : v.substring(start, slash);
    }
    /**
     * 검증을 지난 serverUrl 의 정규형 — 스킴 소문자 · host 그대로 · 포트는 앞자리 0 을 떼고 스킴 기본값(http 80 · https
     * 443)이면 생략 · 경로 그대로(끝 슬래시 처리는 바꾸지 않는다). Keycloak 26.6.4 의 iss 가 이 모양이다(host 대소문자는
     * 유지한다). URL 라이브러리의 재직렬화가 아니라 문자열 연산이다 — 라이브러리는 host 를 소문자로 바꾸거나 경로를 다시 인코딩한다.
     */
    static String canonicalServerUrl(String v) {
      int sep = v.indexOf("://");
      String scheme = v.substring(0, sep).toLowerCase(Locale.ROOT);
      String authority = authorityOf(v);
      String path = v.substring(sep + 3 + authority.length());
      int colon = authority.lastIndexOf(':');
      if (colon < authority.lastIndexOf(']') + 1) return scheme + "://" + authority + path;  // 포트 없음
      // 검증이 같은 글자열을 1–65535 의 ASCII 숫자로 확인했다 — 십진 값으로 다시 쓰면 앞자리 0 이 떨어진다.
      String port = Integer.toString(Integer.parseInt(authority.substring(colon + 1)));
      boolean isDefault = ("http".equals(scheme) && "80".equals(port)) || ("https".equals(scheme) && "443".equals(port));
      return scheme + "://" + authority.substring(0, colon) + (isDefault ? "" : ":" + port) + path;
    }
    // field 는 "serverUrl" · "frontendUrl" — 두 값이 같은 규칙 · 같은 사유를 쓰고 접두의 이름만 다르다.
    private static KeycloakConfigException badUrl(String field, String reason) {
      return new KeycloakConfigException(field + " must be an absolute http(s) URL: " + reason, null);
    }
    // frontendUrl 의 미설정 — null 또는 정확히 "" (공백만인 값은 설정된 값이라 검증에서 거부된다).
    private static boolean isUnset(String v) {
      return v == null || v.isEmpty();
    }
    // ⚠️ 1ms 미만·int 밀리초 초과·null 은 여기서 거부한다 — Nimbus HTTPRequest 가 사용 시점에 IAE·
    // ArithmeticException(Long 오버플로)·NPE 로 거부해 공개 API 로 샜다(실측). 1ms 미만은 0 이 되어 무한 대기다.
    private static void requireTimeout(Duration v, String name) {
      long ms;
      try {
        ms = v == null ? -1 : v.toMillis();
      } catch (ArithmeticException e) {
        ms = Long.MAX_VALUE;
      }
      if (ms < 1 || ms > Integer.MAX_VALUE)
        throw new KeycloakConfigException(name + " must be between 1 ms and " + Integer.MAX_VALUE + " ms", null);
    }
    // ⚠️ null 은 여기서 거부한다 — 첫 validate() 에서 JDK NPE 로 공개 API 에 샜다(실측: clockSkew · jwksMinRefetch
    // 둘 다). 음수는 새지 않지만 의미가 없어 자매(go·dotnet·node·python·php)처럼 생성 시 거부한다. 0 은 허용한다.
    private static void requireNonNegative(Duration v, String name) {
      if (v == null || v.isNegative())
        throw new KeycloakConfigException(name + " must be >= 0", null);
    }
    // ⚠️ 밀리초로 못 나타내는 값은 첫 validate() 의 toMillis() 에서 ArithmeticException 으로 샜다(독립 레그 실측).
    // 5 분 이상은 JwtValidator 가 이미 KeycloakConfigException 으로 거부한다 — 여기서는 표현 가능성만 본다.
    // 이 상한 이하면 toMillis() 가 넘치지 않는다(예외로 흐름을 잡지 않는다).
    private static final Duration MAX_MILLIS = Duration.ofMillis(Long.MAX_VALUE);
    private static void requireMillis(Duration v, String name) {
      if (v.compareTo(MAX_MILLIS) > 0)
        throw new KeycloakConfigException(name + " is too large", null);
    }
  }
}
