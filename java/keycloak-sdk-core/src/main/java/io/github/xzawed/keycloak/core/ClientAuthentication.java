package io.github.xzawed.keycloak.core;

/**
 * How the client authenticates itself to Keycloak when it does not use a client secret — set through
 * {@link KeycloakConfig.Builder#clientAuthentication(ClientAuthentication)}. Unset ({@code null}) keeps the default:
 * HTTP Basic with the configured clientSecret, or a public client when no secret is configured.
 *
 * <p>The only method today is {@link #tlsClientAuth()} (RFC 8705 §2.1, Keycloak's "X509 Certificate" client
 * authenticator). Instances come from the static factories only, so further methods can be added later without
 * changing this type's shape.
 */
public final class ClientAuthentication {
  private static final ClientAuthentication TLS_CLIENT_AUTH = new ClientAuthentication("tls_client_auth");

  // 방식 이름(RFC 8705 · OAuth 레지스트리의 token_endpoint_auth_method 값). 뒤에 올 방식(private_key_jwt 등)은 이 클래스에 정적
  // 팩토리와 비공개 필드를 더한다 — 생성자가 비공개라 그것이 깨는 호환은 없다. ⚠️ 키 재료를 더하면 toString 에 싣지 않는다.
  private final String method;

  private ClientAuthentication(String method) {
    this.method = method;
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

  /** The method name as registered for {@code token_endpoint_auth_method} — {@code "tls_client_auth"}. */
  public String method() {
    return method;
  }

  @Override public boolean equals(Object o) {
    return o instanceof ClientAuthentication other && method.equals(other.method);
  }

  @Override public int hashCode() {
    return method.hashCode();
  }

  @Override public String toString() {
    return "ClientAuthentication[" + method + "]";
  }
}
