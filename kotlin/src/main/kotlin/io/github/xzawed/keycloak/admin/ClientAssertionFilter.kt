package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.ClientAuthentication
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.OidcEndpoints
import jakarta.ws.rs.HttpMethod
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientRequestFilter
import jakarta.ws.rs.core.MultivaluedMap
import java.net.URI

/**
 * admin 레인의 private_key_jwt(RFC 7523 §2.2) — keycloak-admin-client 내장 TokenManager 는 시크릿(Basic)밖에 모른다. 그래서 admin 은 시크릿
 * null 로 짓고(TokenManager 가 폼에 grant_type · client_id 를 싣는다), 이 요청 필터가 그 realm 의 토큰 엔드포인트(부여 · 갱신)와 logout
 * (admin 이 닫힐 때 TokenManager 가 refresh_token 을 보내는 곳 — 시크릿 모드에서도 Basic 이 실리는 클라이언트 인증 요청이다)으로 가는 POST
 * 의 폼에 `client_assertion_type` · `client_assertion` 을 **설정한다**(putSingle — 덧붙이지 않는다). 단언은 필터가 돌 때마다 새로 짓는다.
 *
 * 엔티티는 TokenManager 가 요청마다 새로 짓는 `Form.asMap()`(MultivaluedMap — admin-client 26.0.13 javap)이다. 폼 client_id 는 그대로 둔다 —
 * Keycloak 26.6 은 client_id 가 단언의 sub 와 같으면 받는다(브리프 실측 — 「absent or equal」). 대상은 설정한 serverUrl 의 그 realm 경로만이다
 * (raw() 로 다른 realm · 다른 호스트를 불러도 단언이 나가지 않는다) — 경로는 디코드한 꼴로 대조한다(realm 조각의 인코딩 차이를 타지 않는다).
 * 서명 실패는 단언을 짓는 함수의 [io.github.xzawed.keycloak.KeycloakAuthException] 그대로 던진다 — RESTEasy 가 ProcessingException 으로
 * 감싸고 [grantFailure] 가 그 메시지를 꺼낸다.
 */
internal class ClientAssertionFilter(
    private val config: KeycloakConfig,
    private val privateKeyJwt: ClientAuthentication.PrivateKeyJwt,
) : ClientRequestFilter {
    private val issuer = OidcEndpoints.forRealm(config).issuer
    private val server = URI(config.serverUrl)
    private val realmPath = (server.path ?: "") + "/realms/" + config.realm + "/protocol/openid-connect"
    private val paths = setOf("$realmPath/token", "$realmPath/logout")

    override fun filter(request: ClientRequestContext) {
        if (!targetsOwnRealm(request.method, request.uri)) return
        @Suppress("UNCHECKED_CAST")
        val form = request.entity as? MultivaluedMap<String, String> ?: return
        val params = privateKeyJwt.clientAssertion(config.clientId, issuer).toParameters()
        for ((name, values) in params) form.putSingle(name, values.single())
    }

    internal fun targetsOwnRealm(
        method: String,
        uri: URI,
    ): Boolean =
        method == HttpMethod.POST &&
            uri.scheme.equals(server.scheme, ignoreCase = true) &&
            uri.rawAuthority == server.rawAuthority &&
            uri.path in paths

    internal companion object {
        // 다른 요청 필터와의 상대 순서는 뜻이 없다(엔티티는 모든 요청 필터 뒤에 직렬화된다) — 인증 필터 자리다.
        internal const val PRIORITY = jakarta.ws.rs.Priorities.AUTHENTICATION
    }
}
