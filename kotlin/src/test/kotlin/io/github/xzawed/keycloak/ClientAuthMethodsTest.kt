package io.github.xzawed.keycloak

import com.nimbusds.oauth2.sdk.auth.PKITLSClientAuthentication
import com.nimbusds.oauth2.sdk.auth.PrivateKeyJWT
import com.nimbusds.oauth2.sdk.http.HTTPRequest
import java.net.URI
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

// 방식별 클라이언트 인증 판정(clientAuthMethods.kt) — AuthClient(경계 파일 auth.kt)는 이 도우미를 무조건 부르기만 한다. 판정 전부를 단위
// 게이트가 여기서 직접 잰다. 서버가 받은 요청 모양은 TlsClientAuthTest · PrivateKeyJwtTest 가 잰다.
internal class ClientAuthMethodsTest {
    private val issuer = "https://kc.example/realms/r"

    private fun config(
        clientSecret: CharArray? = null,
        auth: ClientAuthentication? = null,
    ) = KeycloakConfig("https://kc.example", "r", "c", clientSecret = clientSecret, clientAuthentication = auth)

    private fun pkjwt() = config(auth = ClientAuthentication.PrivateKeyJwt(PkjwtFixtures.pem("rsa2048")))

    @Test
    fun `client auth by method - none without a method, PKI TLS for tls_client_auth, a fresh signed JWT for private_key_jwt`() {
        assertNull(methodClientAuthentication(config(), issuer, null))
        assertNull(methodClientAuthentication(config(clientSecret = "s".toCharArray()), issuer, null))

        val factory = SSLContext.getDefault().socketFactory
        val tlsConfig = config(auth = ClientAuthentication.TlsClientAuth)
        val tls = assertIs<PKITLSClientAuthentication>(methodClientAuthentication(tlsConfig, issuer, factory))
        assertEquals("c", tls.clientID.value)
        assertSame(factory, tls.sslSocketFactory)

        val pk = pkjwt()
        val first = assertIs<PrivateKeyJWT>(methodClientAuthentication(pk, issuer, null))
        val second = assertIs<PrivateKeyJWT>(methodClientAuthentication(pk, issuer, null))
        assertEquals("c", first.clientID.value)
        assertEquals(listOf(issuer), first.jwtAuthenticationClaimsSet.audience.map { it.value })
        assertFalse(first.clientAssertion.serialize() == second.clientAssertion.serialize(), "부를 때마다 새 단언이다")
    }

    @Test
    fun `client auth by method - code exchange, refresh and logout authenticate only with a secret or private_key_jwt`() {
        assertFalse(authenticatesClient(config()))
        assertTrue(authenticatesClient(config(clientSecret = "s".toCharArray())))
        assertFalse(authenticatesClient(config(auth = ClientAuthentication.TlsClientAuth)))
        assertTrue(authenticatesClient(pkjwt()))
    }

    @Test
    fun `client auth by method - the sent client_assertion counts as a sent secret only under private_key_jwt`() {
        fun post(body: String?) =
            HTTPRequest(HTTPRequest.Method.POST, URI("https://kc.example/t")).apply { if (body != null) setBody(body) }
        val withAssertion = post("grant_type=client_credentials&client_assertion=abc.def.ghi")
        assertEquals("abc.def.ghi", sentClientAssertion(pkjwt(), withAssertion))
        assertNull(sentClientAssertion(pkjwt(), post("grant_type=client_credentials")))
        assertNull(sentClientAssertion(pkjwt(), post(null)))
        assertNull(sentClientAssertion(config(clientSecret = "s".toCharArray()), withAssertion))
        assertNull(sentClientAssertion(config(auth = ClientAuthentication.TlsClientAuth), withAssertion))
    }
}
