package io.github.xzawed.keycloak

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import kotlinx.coroutines.test.runTest
import java.net.URLDecoder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// 시크릿 없는 클라이언트 인증의 요청 모양(B1) — 시크릿이 없으면 클라이언트를 밝히는 모든 요청(세 그랜트 · introspection · logout ·
// 토큰 공급자)은 폼의 `client_id` 하나로 밝히고 Authorization 머리도 `client_secret` 키도(빈 값 · 맨 키 포함) 싣지 않는다. Keycloak 26.6
// 실측: client-x509 클라이언트는 Basic `id:` 를 400 「Missing client_id parameter」/ 401 로 거부한다. 시크릿이 있으면 오늘 그대로
// ClientSecretBasic 이다(대조). 서버가 실제로 받은 요청을 WireMock 으로 읽는다.
internal class TlsClientAuthTest {
    private lateinit var server: WireMockServer

    @BeforeTest
    fun setUp() {
        server = WireMockServer(wireMockConfig().dynamicPort())
        server.start()
        server.stubFor(post(urlEqualTo(TOKEN)).willReturn(json("""{"access_token":"AT","token_type":"Bearer","expires_in":300}""")))
        server.stubFor(post(urlEqualTo(INTROSPECT)).willReturn(json("""{"active":true}""")))
        server.stubFor(post(urlEqualTo(LOGOUT)).willReturn(aResponse().withStatus(204)))
    }

    @AfterTest
    fun tearDown() {
        server.stop()
    }

    private fun json(body: String) = aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(body)

    private fun secretless(): KeycloakConfig = KeycloakConfig(serverUrl = server.baseUrl(), realm = "r", clientId = CLIENT)

    private fun withSecret(): KeycloakConfig =
        KeycloakConfig(serverUrl = server.baseUrl(), realm = "r", clientId = CLIENT, clientSecret = SECRET.toCharArray())

    // 그 경로가 받은 요청 하나 — Authorization 머리(없으면 null)와 폼 키 → 값.
    private fun received(path: String): Pair<String?, Map<String, String>> {
        val all = server.findAll(postRequestedFor(urlEqualTo(path)))
        assertEquals(1, all.size, "$path 요청 수")
        val req = all.single()
        val auth = if (req.containsHeader("Authorization")) req.getHeader("Authorization") else null
        return auth to formOf(req.bodyAsString)
    }

    // B1 모양 — client_id 폼 필드 · Authorization 없음 · client_secret 키 없음.
    private fun assertSecretlessShape(path: String) {
        val (auth, form) = received(path)
        assertNull(auth, "$path: Authorization 머리를 싣지 않는다")
        assertEquals(CLIENT, form["client_id"], "$path: client_id 폼 필드")
        assertFalse("client_secret" in form, "$path: client_secret 키가 없다 — $form")
    }

    // 시크릿이 있으면 오늘의 자리 그대로 — Basic, 본문에는 client_secret 키가 없다.
    private fun assertBasicShape(path: String) {
        val (auth, form) = received(path)
        assertTrue(auth != null && auth.startsWith("Basic "), "$path: Basic — $auth")
        assertFalse("client_secret" in form, "$path: client_secret 키가 없다 — $form")
    }

    @Test
    fun `secretless default mode - code exchange sends form client_id only`() =
        runTest {
            AuthClient(secretless()).use { it.exchangeCode("code-1", VERIFIER, "http://localhost/cb") }
            assertSecretlessShape(TOKEN)
        }

    @Test
    fun `secretless default mode - refresh sends form client_id only`() =
        runTest {
            AuthClient(secretless()).use { it.refresh("rt-1") }
            assertSecretlessShape(TOKEN)
        }

    @Test
    fun `secretless default mode - logout sends form client_id only`() =
        runTest {
            AuthClient(secretless()).use { it.logout("rt-1") }
            assertSecretlessShape(LOGOUT)
        }

    // 기본 모드의 거부는 그대로다 — 요청을 보내지 않고 KeycloakConfigException(AuthClientPublicClientTest 가 종류를, 이것이 문구와
    // 무요청을 잰다). 토큰 공급자는 그 부여를 부르므로 같은 거부다.
    @Test
    fun `secretless default mode - client_credentials introspection and provider still refuse before sending`() =
        runTest {
            AuthClient(secretless()).use { auth ->
                val cc = assertFailsWith<KeycloakConfigException> { auth.clientCredentialsToken() }
                assertTrue(cc.message!!.startsWith("Confidential client required: the client_credentials grant"), cc.message)
                val intro = assertFailsWith<KeycloakConfigException> { auth.introspect("tok") }
                assertTrue(intro.message!!.startsWith("Confidential client required: token introspection"), intro.message)
                val provider = ClientCredentialsTokenProvider(fetch = { auth.clientCredentialsToken() })
                assertFailsWith<KeycloakConfigException> { provider.accessToken() }
            }
            assertEquals(0, server.allServeEvents.size)
        }

    @Test
    fun `secretless control - a configured secret keeps ClientSecretBasic on every site`() =
        runTest {
            AuthClient(withSecret()).use { auth ->
                auth.clientCredentialsToken()
                assertBasicShape(TOKEN)
                server.resetRequests()
                auth.exchangeCode("code-1", VERIFIER, "http://localhost/cb")
                assertBasicShape(TOKEN)
                server.resetRequests()
                auth.refresh("rt-1")
                assertBasicShape(TOKEN)
                server.resetRequests()
                auth.introspect("tok")
                assertBasicShape(INTROSPECT)
                server.resetRequests()
                auth.logout("rt-1")
                assertBasicShape(LOGOUT)
            }
        }

    // ── tls_client_auth (RFC 8705 §2) — 기밀 클라이언트지만 TLS 인증서로 인증한다. 요청 모양은 위 B1 그대로이고, 시크릿이 없어서 나던
    // 거부(client_credentials · introspection · 공급자)는 나지 않는다. SDK 에 클라이언트 인증서가 없어도 된다(B4 — 메시·프록시가 낸다).

    private fun tlsClientAuth(): KeycloakConfig =
        KeycloakConfig(
            serverUrl = server.baseUrl(),
            realm = "r",
            clientId = CLIENT,
            clientAuthentication = ClientAuthentication.TlsClientAuth,
        )

    @Test
    fun `tls_client_auth - client_credentials sends form client_id only and does not refuse`() =
        runTest {
            val token = AuthClient(tlsClientAuth()).use { it.clientCredentialsToken() }
            assertEquals("AT", token.accessToken)
            assertSecretlessShape(TOKEN)
            assertEquals("client_credentials", received(TOKEN).second["grant_type"])
        }

    @Test
    fun `tls_client_auth - introspection sends form client_id only and does not refuse`() =
        runTest {
            val result = AuthClient(tlsClientAuth()).use { it.introspect("tok") }
            assertTrue(result.active)
            assertSecretlessShape(INTROSPECT)
            assertEquals("tok", received(INTROSPECT).second["token"])
        }

    @Test
    fun `tls_client_auth - token provider grants with form client_id only`() =
        runTest {
            AuthClient(tlsClientAuth()).use { auth ->
                val provider = ClientCredentialsTokenProvider(fetch = { auth.clientCredentialsToken() })
                assertEquals("AT", provider.accessToken())
            }
            assertSecretlessShape(TOKEN)
        }

    @Test
    fun `tls_client_auth - code exchange refresh and logout send form client_id only`() =
        runTest {
            AuthClient(tlsClientAuth()).use { auth ->
                auth.exchangeCode("code-1", VERIFIER, "http://localhost/cb")
                assertSecretlessShape(TOKEN)
                server.resetRequests()
                auth.refresh("rt-1")
                assertSecretlessShape(TOKEN)
                server.resetRequests()
                auth.logout("rt-1")
                assertSecretlessShape(LOGOUT)
            }
        }

    // B3 — 시크릿과 tls_client_auth 를 함께 주면 설정 오류다. 문구는 고정이고 시크릿 값은 어디에도 실리지 않는다.
    @Test
    fun `tls_client_auth with a clientSecret is a configuration error that never echoes the secret`() {
        for (secret in listOf(SECRET, "")) {
            val e =
                assertFailsWith<KeycloakConfigException> {
                    KeycloakConfig(
                        serverUrl = server.baseUrl(),
                        realm = "r",
                        clientId = CLIENT,
                        clientSecret = secret.toCharArray(),
                        clientAuthentication = ClientAuthentication.TlsClientAuth,
                    )
                }
            assertEquals("clientSecret must not be set when client authentication is tls_client_auth", e.message)
            assertNull(e.cause)
            if (secret.isNotEmpty()) assertFalse(secret in e.stackTraceToString())
        }
    }

    @Test
    fun `tls_client_auth - the setting reads back and names its method`() {
        assertEquals("tls_client_auth", ClientAuthentication.TlsClientAuth.method)
        assertEquals(ClientAuthentication.TlsClientAuth, tlsClientAuth().clientAuthentication)
        assertNull(secretless().clientAuthentication)
        assertNull(tlsClientAuth().clientSecret)
    }

    // B5 — 설정의 toString 은 serverUrl · realm · clientId · 마스킹된 시크릿을 찍는다. 모드도 찍고(설정했을 때만 — 기본 모드의 문자열은
    // 오늘 그대로다), 시크릿 자리는 여전히 빈 마스크다.
    @Test
    fun `tls_client_auth - config toString shows the mode only when set`() {
        val text = tlsClientAuth().toString()
        assertTrue(text.contains("clientAuthentication=tls_client_auth"), text)
        assertFalse(secretless().toString().contains("clientAuthentication"), secretless().toString())
        assertEquals("TlsClientAuth", ClientAuthentication.TlsClientAuth.toString())
    }

    private companion object {
        const val CLIENT = "x509-app"
        const val SECRET = "TlsCanarySecret-0123"
        const val OIDC = "/realms/r/protocol/openid-connect"
        const val TOKEN = "$OIDC/token"
        const val INTROSPECT = "$OIDC/token/introspect"
        const val LOGOUT = "$OIDC/logout"
        val VERIFIER = "v".repeat(43)

        fun formOf(body: String): Map<String, String> =
            body
                .split('&')
                .filter { it.isNotEmpty() }
                .associate { pair ->
                    URLDecoder.decode(pair.substringBefore('='), Charsets.UTF_8) to
                        URLDecoder.decode(pair.substringAfter('=', ""), Charsets.UTF_8)
                }
    }
}
