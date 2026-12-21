package io.github.xzawed.keycloak

import jakarta.ws.rs.HttpMethod
import jakarta.ws.rs.Priorities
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
 * AdminClient 는 방식과 무관하게 이 필터를 늘 등록하고, 방식은 여기서 가른다 — private_key_jwt 가 아니면 아무것도 하지 않는다(엔티티도 읽지
 * 않는다). ⚠️ 그래서 이 파일은 `admin/` 밖에 있다: admin 패키지는 네트워크 경계라 실서버 통합 실행만 그 줄을 재는데
 * (scripts/integration-coverage.mjs), 그 실행은 시크릿 모드라 방식 전용 줄을 거기 두면 통합이 한 번도 실행하지 않는 줄이 된다. 이 파일은
 * 단위 게이트(Kover)가 잰다.
 *
 * 엔티티는 TokenManager 가 요청마다 새로 짓는 `Form.asMap()`(MultivaluedMap — admin-client 26.0.13 javap)이다. 폼 client_id 는 그대로 둔다 —
 * Keycloak 26.6 은 client_id 가 단언의 sub 와 같으면 받는다(브리프 실측 — 「absent or equal」). 대상은 설정한 serverUrl 의 그 realm 경로만이다
 * (raw() 로 다른 realm · 다른 호스트를 불러도 단언이 나가지 않는다) — 경로는 디코드한 꼴로 대조한다(realm 조각의 인코딩 차이를 타지 않는다).
 * 서명 실패는 단언을 짓는 함수의 [KeycloakAuthException] 그대로 던진다 — RESTEasy 가 ProcessingException 으로 감싸고
 * [io.github.xzawed.keycloak.admin.grantFailure] 가 [signingFailure] 로 그 메시지를 꺼낸다.
 */
internal class ClientAssertionFilter(
    private val config: KeycloakConfig,
) : ClientRequestFilter {
    // private_key_jwt 방식, 그 밖의 설정이면 null — 그때 [filter] 는 아무것도 하지 않는다.
    private val privateKeyJwt = config.clientAuthentication as? ClientAuthentication.PrivateKeyJwt

    // 대상 판정의 재료 — 설정의 URL 은 이미 정규형이라 어느 방식이든 지어도 던지지 않는다(forRealm 은 문자열 조립뿐이다). ⚠️ `by lazy`
    // 로 바꾸지 말 것 — 그 람다는 숨은 클래스라 FacadeDumpTest 의 걷기(HostilePathMatrixTest 가 Class.forName 으로 다시 읽는다)가 깨진다.
    private val issuer = OidcEndpoints.forRealm(config).issuer
    private val server = URI(config.serverUrl)
    private val realmPath = (server.path ?: "") + "/realms/" + config.realm + "/protocol/openid-connect"
    private val paths = setOf("$realmPath/token", "$realmPath/logout")

    override fun filter(request: ClientRequestContext) {
        val method = privateKeyJwt ?: return
        if (!targetsOwnRealm(request.method, request.uri)) return
        @Suppress("UNCHECKED_CAST")
        val form = request.entity as? MultivaluedMap<String, String> ?: return
        val params = method.clientAssertion(config.clientId, issuer).toParameters()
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
        internal const val PRIORITY = Priorities.AUTHENTICATION

        // admin 그랜트 실패의 원인 사슬 고리 하나 — 이 필터가 던진 서명 실패(요청 전의 SDK 인증 오류 — 메시지는 상수다)면 그 메시지, 아니면
        // null. [io.github.xzawed.keycloak.admin.grantFailure] 가 고리마다 무조건 부른다(경계 파일에 방식 전용 줄을 두지 않는다).
        internal fun signingFailure(t: Throwable): String? = (t as? KeycloakAuthException)?.message
    }
}
