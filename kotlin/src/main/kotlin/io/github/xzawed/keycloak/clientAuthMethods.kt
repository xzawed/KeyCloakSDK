package io.github.xzawed.keycloak

import com.nimbusds.oauth2.sdk.auth.PKITLSClientAuthentication
import com.nimbusds.oauth2.sdk.http.HTTPRequest
import com.nimbusds.oauth2.sdk.id.ClientID
import com.nimbusds.oauth2.sdk.util.URLUtils
import javax.net.ssl.SSLSocketFactory
import com.nimbusds.oauth2.sdk.auth.ClientAuthentication as NimbusClientAuthentication

// clientAuthMethods.kt — 설정의 클라이언트 인증 방식([KeycloakConfig.clientAuthentication])을 auth 레인의 요청에 옮기는 판정 전부(Java
// `ClientAuthMethods` 동형). ⚠️ AuthClient(auth.kt)는 네트워크 경계 파일이라 실서버 통합 실행만 그 줄을 재는데
// (scripts/integration-coverage.mjs), 그 실행은 시크릿 모드라 방식 전용 줄을 거기 두면 통합이 한 번도 실행하지 않는 줄이 된다. 그래서
// AuthClient 는 이 도우미들을 무조건 부르기만 하고, 이 파일은 단위 게이트(Kover)가 잰다.

/**
 * 설정한 방식의 Nimbus 클라이언트 인증, 방식이 없으면(기본 — 시크릿이면 Basic · 없으면 공개 클라이언트) null. 시크릿과 방식은 함께 둘 수
 * 없다(KeycloakConfig 가 구성 시점에 거부한다).
 *
 * tls_client_auth(RFC 8705 §2) — 시크릿 없이 PKITLSClientAuthentication: 폼에 client_id 만 싣고 Authorization 은 싣지 않는다(Keycloak 26.6
 * client-x509 실측: Basic `id:` 는 400/401, 폼 client_id 는 200). 인증서는 AuthClient.applyTimeouts 가 거는 설정 TLS(없으면 JVM 기본 ·
 * 메시)가 낸다 — 같은 팩토리 [tls] 를 넘긴다(null 이면 Nimbus 는 요청의 팩토리를 건드리지 않는다).
 *
 * private_key_jwt(RFC 7523 §2.2) — 부를 때마다 새 단언(aud = [issuer], 곧 realm issuer — frontendUrl 이 있으면 그 공개 주소)을 지은
 * PrivateKeyJWT: 폼에 client_assertion_type · client_assertion 만 싣고 Authorization · client_id · client_secret 은 싣지 않는다. 서명
 * 실패는 [ClientAuthentication.PrivateKeyJwt.clientAssertion] 의 [KeycloakAuthException] 그대로다.
 */
internal fun methodClientAuthentication(
    config: KeycloakConfig,
    issuer: String,
    tls: SSLSocketFactory?,
): NimbusClientAuthentication? =
    when (val method = config.clientAuthentication) {
        null -> null
        ClientAuthentication.TlsClientAuth -> PKITLSClientAuthentication(ClientID(config.clientId), tls)
        is ClientAuthentication.PrivateKeyJwt -> method.clientAssertion(config.clientId, issuer)
    }

/**
 * 코드 교환 · refresh · logout 이 클라이언트 인증(시크릿의 Basic · 서명한 단언)을 싣는가 — 아니면 폼 client_id 만이다(공개 클라이언트 ·
 * tls_client_auth — tls 는 인증서가 인증한다).
 */
internal fun authenticatesClient(config: KeycloakConfig): Boolean =
    config.clientSecret != null || config.clientAuthentication is ClientAuthentication.PrivateKeyJwt

/**
 * 이 요청이 폼에 실어 보낸 client_assertion(private_key_jwt), 아니면 null — 그것도 보낸 비밀이다(admin 레인의 ADMIN_SECRET_PARAMS 와 같은
 * 집합). 오류 응답의 `error` 가 이것과 겹치면 [OAuthErrorCode.carried] 가 그 코드를 싣지 않는다.
 */
internal fun sentClientAssertion(
    config: KeycloakConfig,
    req: HTTPRequest,
): String? =
    if (config.clientAuthentication !is ClientAuthentication.PrivateKeyJwt) {
        null
    } else {
        req.body?.let { URLUtils.parseParameters(it)["client_assertion"]?.firstOrNull() }
    }
