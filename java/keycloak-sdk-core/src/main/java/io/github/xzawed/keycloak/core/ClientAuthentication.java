package io.github.xzawed.keycloak.core;

/**
 * How the client authenticates itself to Keycloak when it does not use a client secret — set through
 * {@link KeycloakConfig.Builder#clientAuthentication(ClientAuthentication)}. Unset ({@code null}) keeps the default:
 * HTTP Basic with the configured clientSecret, or a public client when no secret is configured.
 *
 * <p>The methods are {@link #tlsClientAuth()} (RFC 8705 §2.1, Keycloak's "X509 Certificate" client authenticator) and
 * {@link #privateKeyJwt(String, String, String)} (RFC 7523 §2.2 / OIDC Core §9, Keycloak's "Signed JWT" client
 * authenticator). Instances come from the static factories only, so further methods can be added later without
 * changing this type's shape.
 */
public final class ClientAuthentication {
  private static final ClientAuthentication TLS_CLIENT_AUTH = new ClientAuthentication("tls_client_auth", null);

  // 방식 이름(RFC 8705 · OAuth 레지스트리의 token_endpoint_auth_method 값). 생성자가 비공개라 방식을 더해도 깨는 호환은 없다.
  private final String method;
  // private_key_jwt 의 파싱된 키와 서명 설정(tls_client_auth 는 null). ⚠️ PEM 도 키도 toString · 예외에 싣지 않는다.
  private final ClientAssertionSigner signer;

  private ClientAuthentication(String method, ClientAssertionSigner signer) {
    this.method = method;
    this.signer = signer;
  }

  /**
   * Mutual-TLS client authentication (RFC 8705 §2.1 {@code tls_client_auth}): the client is confidential and proves
   * itself with the TLS client certificate — every request that identifies the client sends {@code client_id} as a
   * form field, with no {@code Authorization} header and no {@code client_secret}. The certificate comes from
   * {@link KeycloakConfig.Builder#sslContext} or from a proxy/mesh in front of Keycloak (the SDK does not require an
   * SSLContext). A clientSecret must not be configured with this method.
   */
  public static ClientAuthentication tlsClientAuth() {
    return TLS_CLIENT_AUTH;
  }

  /** {@link #privateKeyJwt(String, String, String)} with {@code RS256} and no {@code kid}. */
  public static ClientAuthentication privateKeyJwt(String privateKeyPem) {
    return privateKeyJwt(privateKeyPem, null, null);
  }

  /**
   * Signed-JWT client authentication ({@code private_key_jwt}, RFC 7523 §2.2): every request that identifies the
   * client sends a fresh {@code client_assertion} (with {@code client_assertion_type}
   * {@code urn:ietf:params:oauth:client-assertion-type:jwt-bearer}) signed with this key, and no
   * {@code Authorization} header and no {@code client_secret}. The assertion's claims are {@code iss} = {@code sub} =
   * clientId, {@code aud} = the realm issuer (the value the SDK expects as a token's {@code iss}), a random
   * {@code jti}, {@code iat} = now and {@code exp} = {@code iat} + 60 seconds. A clientSecret must not be configured
   * with this method.
   *
   * <p>The key is parsed and checked here, once; failures throw
   * {@link io.github.xzawed.keycloak.core.exception.KeycloakConfigException} without quoting the input.
   *
   * @param privateKeyPem exactly one unencrypted PKCS#8 PEM private key block ({@code -----BEGIN PRIVATE KEY-----});
   *     surrounding whitespace is ignored, any other text is refused; convert other forms with
   *     {@code openssl pkcs8 -topk8 -nocrypt}
   * @param algorithm one of RS256, RS384, RS512, PS256, PS384, PS512 (RSA key, at least 2048 bits), ES256 (P-256),
   *     ES384 (P-384); {@code null} means RS256
   * @param keyId the JWS header {@code kid}, or {@code null} to send none (must not be empty)
   */
  public static ClientAuthentication privateKeyJwt(String privateKeyPem, String algorithm, String keyId) {
    return new ClientAuthentication(ClientAssertionSigner.METHOD,
        ClientAssertionSigner.parse(privateKeyPem, algorithm, keyId));
  }

  /**
   * The method name as registered for {@code token_endpoint_auth_method} — {@code "tls_client_auth"} or
   * {@code "private_key_jwt"}.
   */
  public String method() {
    return method;
  }

  /**
   * A new signed client assertion for {@code private_key_jwt} — the SDK's auth and admin clients call this for every
   * request they authenticate (never cached or reused). {@code audience} is sent as a single string.
   *
   * @throws IllegalStateException when this is not {@code private_key_jwt}
   * @throws IllegalArgumentException when {@code clientId} or {@code audience} is null
   */
  public String newClientAssertion(String clientId, String audience) {
    if (signer == null) throw new IllegalStateException(method + " has no client assertion");
    if (clientId == null) throw new IllegalArgumentException("clientId must not be null");
    if (audience == null) throw new IllegalArgumentException("audience must not be null");
    return signer.sign(clientId, audience);
  }

  // tls_client_auth 는 방식 이름으로 같다. 키를 쥔 private_key_jwt 는 자신과만 같다(키를 비교하지 않는다).
  @Override public boolean equals(Object o) {
    return this == o
        || (o instanceof ClientAuthentication other && signer == null && other.signer == null
            && method.equals(other.method));
  }

  @Override public int hashCode() {
    return method.hashCode();
  }

  @Override public String toString() {
    if (signer == null) return "ClientAuthentication[" + method + "]";
    return "ClientAuthentication[" + method + ", alg=" + signer.algorithm
        + (signer.keyId == null ? "" : ", kid=" + signer.keyId) + "]";
  }
}
