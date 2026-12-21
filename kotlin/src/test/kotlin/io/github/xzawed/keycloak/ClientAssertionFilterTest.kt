package io.github.xzawed.keycloak

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.core.MultivaluedHashMap
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// admin 레인의 단언 필터([ClientAssertionFilter]) — AdminClient 는 방식과 무관하게 늘 등록하고, 필터가 방식을 가른다. 이 파일은 단위
// 게이트가 재는 자리라(경계 파일 admin/* 밖) 그 판정 전부를 여기서 직접 잰다. 실제 TokenManager 를 거친 왕복은 AdminPrivateKeyJwtTest 다.
internal class ClientAssertionFilterTest {
    private val own = "https://kc.example:8443/base/realms/my%20realm/protocol/openid-connect"

    private fun config(
        clientSecret: CharArray? = null,
        auth: ClientAuthentication? = null,
    ) = KeycloakConfig(
        serverUrl = "https://kc.example:8443/base",
        realm = "my realm",
        clientId = "c",
        clientSecret = clientSecret,
        clientAuthentication = auth,
    )

    private fun pkjwt() = config(auth = ClientAuthentication.PrivateKeyJwt(PkjwtFixtures.pem("rsa2048")))

    private fun request(
        method: String,
        uri: String,
        entity: Any?,
    ): ClientRequestContext =
        mockk {
            every { this@mockk.method } returns method
            every { this@mockk.uri } returns URI(uri)
            every { this@mockk.entity } returns entity
        }

    // 단언은 설정한 serverUrl 의 그 realm 의 token · logout POST 에만 간다 — 다른 realm · 다른 호스트 · 다른 메서드 · admin 자원은 아니다.
    @Test
    fun `admin private_key_jwt - the filter targets only the own realm token and logout endpoints`() {
        val filter = ClientAssertionFilter(pkjwt())
        assertTrue(filter.targetsOwnRealm("POST", URI("$own/token")))
        assertTrue(filter.targetsOwnRealm("POST", URI("$own/logout")))
        assertFalse(filter.targetsOwnRealm("GET", URI("$own/token")))
        assertFalse(filter.targetsOwnRealm("POST", URI("$own/token/introspect")))
        assertFalse(filter.targetsOwnRealm("POST", URI("https://kc.example:8443/base/realms/other/protocol/openid-connect/token")))
        assertFalse(filter.targetsOwnRealm("POST", URI("https://evil.example:8443/base/realms/my%20realm/protocol/openid-connect/token")))
        assertFalse(filter.targetsOwnRealm("POST", URI("http://kc.example:8443/base/realms/my%20realm/protocol/openid-connect/token")))
        assertFalse(filter.targetsOwnRealm("POST", URI("https://kc.example:8443/base/admin/realms/my%20realm/users")))
    }

    // 폼의 두 필드를 설정한다(putSingle — 묵은 값은 하나로 바뀐다), 부를 때마다 새 단언이다. 다른 폼 필드는 그대로다.
    @Test
    fun `admin private_key_jwt - the filter sets one fresh assertion on the own token form`() {
        val form = MultivaluedHashMap<String, String>()
        form.add("grant_type", "client_credentials")
        form.add("client_id", "c")
        form.add("client_assertion", "stale")
        form.add("client_assertion", "stale2")
        val filter = ClientAssertionFilter(pkjwt())
        filter.filter(request("POST", "$own/token", form))
        val first = form["client_assertion"]!!.single()
        assertEquals(listOf(PkjwtFixtures.ASSERTION_TYPE), form["client_assertion_type"])
        assertEquals(listOf("client_credentials"), form["grant_type"])
        assertEquals(listOf("c"), form["client_id"])
        filter.filter(request("POST", "$own/logout", form))
        assertNotEquals(first, form["client_assertion"]!!.single())
        assertEquals(listOf(PkjwtFixtures.ASSERTION_TYPE), form["client_assertion_type"])
    }

    // 폼이 아닌 엔티티 · 다른 요청은 건드리지 않는다(엔티티도 읽지 않는다).
    @Test
    fun `admin private_key_jwt - the filter leaves other requests and a non-form entity alone`() {
        val filter = ClientAssertionFilter(pkjwt())
        val users = request("POST", "https://kc.example:8443/base/admin/realms/my%20realm/users", "{}")
        filter.filter(users)
        verify(exactly = 0) { users.entity }
        val notAForm = request("POST", "$own/token", "grant_type=client_credentials")
        filter.filter(notAForm)
        verify(exactly = 1) { notAForm.entity }
    }

    // AdminClient 는 늘 등록한다 — 방식이 private_key_jwt 가 아니면(공개 · 시크릿 · tls_client_auth) 토큰 POST 의 폼도 건드리지 않는다.
    @Test
    fun `admin private_key_jwt - the filter is a no-op for every other mode`() {
        for (c in listOf(config(), config(clientSecret = "s".toCharArray()), config(auth = ClientAuthentication.TlsClientAuth))) {
            val form = MultivaluedHashMap<String, String>()
            form.add("grant_type", "client_credentials")
            val token = request("POST", "$own/token", form)
            ClientAssertionFilter(c).filter(token)
            assertEquals(listOf("grant_type"), form.keys.toList())
            verify(exactly = 0) { token.entity }
        }
    }

    // grantFailure 가 원인 사슬의 고리마다 묻는다 — 이 필터의 서명 실패(KeycloakAuthException)면 그 메시지 그대로, 아니면 null.
    @Test
    fun `admin private_key_jwt - signingFailure names only an SDK auth error`() {
        assertEquals(PRIVATE_KEY_JWT_SIGN_FAILED, ClientAssertionFilter.signingFailure(KeycloakAuthException(PRIVATE_KEY_JWT_SIGN_FAILED)))
        assertNull(ClientAssertionFilter.signingFailure(IllegalStateException(PRIVATE_KEY_JWT_SIGN_FAILED)))
    }
}
