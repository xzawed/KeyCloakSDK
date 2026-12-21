package io.github.xzawed.keycloak

// clientAuthentication.kt — 시크릿이 아닌 클라이언트 인증 방식(KeycloakConfig.clientAuthentication). null = 오늘 그대로(시크릿이 있으면
// ClientSecretBasic, 없으면 공개 클라이언트). sealed 라 뒤에 `private_key_jwt`(키 · 알고리즘 · kid 를 쥐는 클래스)를 더해도 설정 자리는
// 그대로다. ⚠️ 이 타입들은 인스턴스 상태를 두지 않는다 — 상태를 더하면 FacadeDumpTest 의 선언 대조가 그 타입을 뿌리에서 찾는다.

/**
 * How the client authenticates to Keycloak other than with a client secret, set as [KeycloakConfig.clientAuthentication].
 * Unset (null) keeps the default: ClientSecretBasic when a `clientSecret` is configured, a public client otherwise.
 */
public sealed class ClientAuthentication {
    /** The OAuth client authentication method name (`token_endpoint_auth_method`), for example `"tls_client_auth"`. */
    public abstract val method: String

    /**
     * Mutual-TLS client authentication (RFC 8705 §2, Keycloak's "X509 Certificate" client authenticator): the client is
     * confidential but proves itself with its TLS client certificate, not a secret. Every request that identifies the
     * client — the three token grants, introspection, logout and the admin client's own client-credentials grant — sends
     * `client_id` as a form field and no `Authorization` header and no `client_secret`; client credentials and
     * introspection are allowed without a secret. Setting a `clientSecret` as well is refused at construction. The
     * certificate itself comes from [KeycloakConfig.sslContext], or from a mesh or proxy in front of Keycloak — the SDK does
     * not require one to be configured.
     */
    public data object TlsClientAuth : ClientAuthentication() {
        override val method: String get() = "tls_client_auth"
    }
}
