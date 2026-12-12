package io.github.xzawed.keycloak

// oidc.kt — Keycloak realm의 OIDC 엔드포인트 URL 집합. 네트워크 조회 없이
// `{serverUrl}/realms/{realm}/protocol/openid-connect/...` 규약으로 조립한다(Java OidcMetadata 동형).
public data class OidcEndpoints(
    public val issuer: String,
    public val token: String,
    public val authorization: String,
    public val introspection: String,
    public val logout: String,
    public val userinfo: String,
    public val jwks: String,
) {
    public companion object {
        public fun forRealm(config: KeycloakConfig): OidcEndpoints = forRealm(config.serverUrl, config.realm)

        public fun forRealm(
            serverUrl: String,
            realm: String,
        ): OidcEndpoints {
            val root = serverUrl.trimEnd('/')
            // ⚠️ issuer 는 Keycloak 이 토큰 iss · 디스커버리 issuer 에 쓰는 형태 그대로다 — `/realms/` + realm 의
            // issuer 조각(Keycloak 26.6 실측: `my realm` → `my%20realm`). 날것 realm 으로 지으면 그런 realm 의 토큰이
            // 전부 iss 불일치로 거부됐다(RealmIssuerSegmentTest). 모든 엔드포인트는 그 issuer 에서 파생한다.
            val issuer = "$root/realms/${issuerSegment(realm)}"
            val base = "$issuer/protocol/openid-connect"
            return OidcEndpoints(
                issuer = issuer,
                token = "$base/token",
                authorization = "$base/auth",
                introspection = "$base/token/introspect",
                logout = "$base/logout",
                userinfo = "$base/userinfo",
                jwks = "$base/certs",
            )
        }

        // Keycloak 의 issuer 조각: UTF-8 바이트 중 A-Z a-z 0-9 - . _ ~ ' 만 그대로, 나머지는 %XX(대문자). `'` 를 남기는
        // 것이 RFC 3986 unreserved 와 다른 점이다(Keycloak 실측 `s'` → `s'`). unreserved 문자를 인코딩하면 Keycloak 이
        // 400 missingNormalization 으로 거부하므로 그 집합은 절대 %XX 로 바꾸지 않는다. admin 경로 인코더와는 별개다.
        private const val ISSUER_KEEP = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~'"
        private const val HEX = "0123456789ABCDEF"

        private fun issuerSegment(realm: String): String {
            val bytes = realm.toByteArray(Charsets.UTF_8)
            val encoded = StringBuilder(bytes.size)
            for (byte in bytes) {
                val b = byte.toInt() and 0xFF
                if (ISSUER_KEEP.indexOf(b.toChar()) >= 0) {
                    encoded.append(b.toChar())
                } else {
                    encoded.append('%')
                    encoded.append(HEX[b ushr 4])
                    encoded.append(HEX[b and 0x0F])
                }
            }
            return encoded.toString()
        }
    }
}
