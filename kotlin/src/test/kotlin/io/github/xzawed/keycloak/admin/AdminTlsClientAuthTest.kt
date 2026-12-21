package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.ClientAuthentication
import io.github.xzawed.keycloak.KeycloakClient
import io.github.xzawed.keycloak.KeycloakConfig
import kotlinx.coroutines.runBlocking
import java.net.URLDecoder
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// admin 의 자기 부여(keycloak-admin-client 내장 TokenManager 의 client_credentials) — tls_client_auth 모드면 설정 거부 없이 지어지고,
// 그 부여는 폼 `client_id` 하나로 클라이언트를 밝힌다(Authorization 없음 · client_secret 키 없음). 시크릿이 null 인 KeycloakBuilder 는
// BasicAuthFilter 를 달지 않고 client_id 를 폼에 넣는다(26.0.13 TokenManager). 기본 모드의 시크릿 없는 거부는 ClientTest 「admin of a
// config without a client secret refuses with a config exception」 이 그대로 잰다. 시크릿이 있으면 오늘처럼 Basic 이다(대조).
internal class AdminTlsClientAuthTest {
    private fun tlsConfig(idp: AdminStubIdp): KeycloakConfig =
        KeycloakConfig(
            serverUrl = idp.baseUrl(),
            realm = "r",
            clientId = "c",
            readTimeout = Duration.ofSeconds(10),
            clientAuthentication = ClientAuthentication.TlsClientAuth,
        )

    private fun form(body: String): Map<String, String> =
        body.split('&').filter { it.isNotEmpty() }.associate {
            URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)
        }

    @Test
    fun `admin tls_client_auth - self grant sends form client_id only`(): Unit =
        runBlocking {
            AdminStubIdp().use { idp ->
                AdminClient(tlsConfig(idp)).use { admin -> admin.users().search("a", 0, 10) }
                val grant = idp.grantRequests.single()
                assertNull(grant.authorization, "Authorization 머리를 싣지 않는다")
                val sent = form(grant.body)
                assertEquals("c", sent["client_id"])
                assertEquals("client_credentials", sent["grant_type"])
                assertFalse("client_secret" in sent, sent.toString())
                // 부여한 토큰으로 admin 요청이 나갔다
                assertEquals("Bearer tok1", idp.seen.single().authorization)
            }
        }

    @Test
    fun `admin tls_client_auth - the facade builds admin without the secret refusal`(): Unit =
        runBlocking {
            AdminStubIdp().use { idp ->
                KeycloakClient.create(tlsConfig(idp)).use { client ->
                    client.admin.users().search("a", 0, 10)
                }
                assertNull(idp.grantRequests.single().authorization)
            }
        }

    @Test
    fun `admin tls_client_auth control - a configured secret keeps Basic on the self grant`(): Unit =
        runBlocking {
            AdminStubIdp().use { idp ->
                AdminClient(idp.config()).use { admin -> admin.users().search("a", 0, 10) }
                val grant = idp.grantRequests.single()
                assertTrue(grant.authorization?.startsWith("Basic ") == true, grant.authorization)
                assertFalse("client_secret" in form(grant.body), grant.body)
            }
        }
}
