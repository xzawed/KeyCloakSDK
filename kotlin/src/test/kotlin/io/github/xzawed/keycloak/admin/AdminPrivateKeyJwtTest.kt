package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.ClientAuthentication
import io.github.xzawed.keycloak.KeycloakAuthException
import io.github.xzawed.keycloak.KeycloakClient
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.PkjwtFixtures
import io.github.xzawed.keycloak.PkjwtFixtures.assertAssertionClaims
import io.github.xzawed.keycloak.PkjwtFixtures.assertAssertionShape
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.security.Provider
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

// admin 의 자기 그랜트(keycloak-admin-client 내장 TokenManager) — private_key_jwt 모드면 시크릿 거부 없이 지어지고(T7), 부여 · 갱신 ·
// 닫을 때의 logout 이 폼에 새 단언 두 필드를 **한 번씩** 싣는다(ClientAssertionFilter 가 putSingle 로 설정 — TokenManager 의 폼 client_id
// 는 그대로다). Authorization · client_secret 은 없다. 스텁 IdP 가 받은 원시 본문을 읽는다.
internal class AdminPrivateKeyJwtTest {
    private fun pkConfig(
        idp: AdminStubIdp,
        auth: ClientAuthentication.PrivateKeyJwt = ClientAuthentication.PrivateKeyJwt(PkjwtFixtures.pem("rsa2048")),
    ): KeycloakConfig =
        KeycloakConfig(
            serverUrl = idp.baseUrl(),
            realm = "r",
            clientId = "c",
            readTimeout = Duration.ofSeconds(10),
            clientAuthentication = auth,
        )

    private fun issuer(idp: AdminStubIdp) = "${idp.baseUrl()}/realms/r"

    private fun field(
        body: String,
        name: String,
    ): String? = PkjwtFixtures.form(body).firstOrNull { it.first == name }?.second

    @Test
    fun `admin private_key_jwt - self grant carries one fresh assertion and no secret`(): Unit =
        runBlocking {
            AdminStubIdp().use { idp ->
                AdminClient(pkConfig(idp)).use { admin -> admin.users().search("a", 0, 10) }
                val grant = idp.grantRequests.single()
                val jwt = assertAssertionShape(grant.authorization, grant.body, "c", "admin grant")
                assertAssertionClaims(jwt, "c", issuer(idp))
                assertEquals("client_credentials", field(grant.body, "grant_type"))
                assertEquals("Bearer tok1", idp.seen.single().authorization)
            }
        }

    @Test
    fun `admin private_key_jwt - two grants carry different jti and a refresh and the closing logout carry assertions`(): Unit =
        runBlocking {
            val withRefresh = { n: Int ->
                200 to
                    """{"access_token":"tok$n","expires_in":300,"refresh_token":"rt$n","refresh_expires_in":1800,"token_type":"Bearer"}"""
            }
            AdminStubIdp(grant = withRefresh).use { idp ->
                val admin = AdminClient(pkConfig(idp, ClientAuthentication.PrivateKeyJwt(PkjwtFixtures.pem("ec-p256"), "ES256", "k1")))
                val tokens = admin.raw().tokenManager()
                tokens.grantToken()
                tokens.grantToken()
                tokens.refreshToken()
                admin.close()
                val jwts =
                    idp.grantRequests.mapIndexed { i, g ->
                        assertAssertionShape(g.authorization, g.body, "c", "token request $i").also {
                            assertAssertionClaims(it, "c", issuer(idp), "ES256", "k1", "ec-p256-pub")
                        }
                    }
                assertEquals(
                    listOf("client_credentials", "client_credentials", "refresh_token"),
                    idp.grantRequests.map { field(it.body, "grant_type") },
                )
                assertEquals("rt2", field(idp.grantRequests[2].body, "refresh_token"))
                assertEquals(3, jwts.map { it.jwtClaimsSet.jwtid }.toSet().size, "단언마다 jti 가 다르다")
                assertNotEquals(jwts[0].serialize(), jwts[1].serialize())
                val logout = idp.logoutRequests.single()
                assertAssertionClaims(
                    assertAssertionShape(logout.authorization, logout.body, "c", "logout"),
                    "c",
                    issuer(idp),
                    "ES256",
                    "k1",
                    "ec-p256-pub",
                )
                assertEquals("rt3", field(logout.body, "refresh_token"))
            }
        }

    @Test
    fun `admin private_key_jwt - the facade builds admin without the secret refusal`(): Unit =
        runBlocking {
            AdminStubIdp().use { idp ->
                KeycloakClient.create(pkConfig(idp)).use { client -> client.admin.users().search("a", 0, 10) }
                val grant = idp.grantRequests.single()
                assertAssertionShape(grant.authorization, grant.body, "c", "facade admin grant")
            }
        }

    @Test
    fun `admin private_key_jwt - a signing failure is an auth error with the constant message and no grant`(): Unit =
        runBlocking {
            AdminStubIdp().use { idp ->
                val broken = ClientAuthentication.PrivateKeyJwt(PkjwtFixtures.pem("rsa2048")).apply { signingProvider = EmptyProvider() }
                AdminClient(pkConfig(idp, broken)).use { admin ->
                    val e = assertFailsWith<KeycloakAuthException> { admin.users().search("a", 0, 10) }
                    assertEquals("private_key_jwt client assertion could not be signed", e.message)
                    assertFalse("PRIVATE KEY" in e.stackTraceToString())
                }
                assertTrue(idp.grantRequests.isEmpty())
                assertTrue(idp.seen.isEmpty())
            }
        }

    // 단언은 설정한 serverUrl 의 그 realm 의 token · logout POST 에만 간다 — 다른 realm · 다른 호스트 · 다른 메서드 · admin 자원은 아니다.
    @Test
    fun `admin private_key_jwt - the filter targets only the own realm token and logout endpoints`() {
        val config =
            KeycloakConfig(
                serverUrl = "https://kc.example:8443/base",
                realm = "my realm",
                clientId = "c",
                clientAuthentication = ClientAuthentication.PrivateKeyJwt(PkjwtFixtures.pem("rsa2048")),
            )
        val filter = ClientAssertionFilter(config, config.clientAuthentication as ClientAuthentication.PrivateKeyJwt)
        val own = "https://kc.example:8443/base/realms/my%20realm/protocol/openid-connect"
        assertTrue(filter.targetsOwnRealm("POST", URI("$own/token")))
        assertTrue(filter.targetsOwnRealm("POST", URI("$own/logout")))
        assertFalse(filter.targetsOwnRealm("GET", URI("$own/token")))
        assertFalse(filter.targetsOwnRealm("POST", URI("$own/token/introspect")))
        assertFalse(filter.targetsOwnRealm("POST", URI("https://kc.example:8443/base/realms/other/protocol/openid-connect/token")))
        assertFalse(filter.targetsOwnRealm("POST", URI("https://evil.example:8443/base/realms/my%20realm/protocol/openid-connect/token")))
        assertFalse(filter.targetsOwnRealm("POST", URI("http://kc.example:8443/base/realms/my%20realm/protocol/openid-connect/token")))
        assertFalse(filter.targetsOwnRealm("POST", URI("https://kc.example:8443/base/admin/realms/my%20realm/users")))
    }

    private class EmptyProvider : Provider("KcsdkEmpty", "1", "no services")
}
