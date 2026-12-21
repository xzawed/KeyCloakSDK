package io.github.xzawed.keycloak

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.test.runTest
import java.time.Duration
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

// frontendUrl — 프록시 뒤 Keycloak 의 공개 URL(브라우저 · 토큰 iss)과 내부 URL(SDK 가 부르는 serverUrl)이 갈릴 때. 기대 issuer 와
// 인가 URL 만 frontendUrl 에서, 토큰 · introspection · logout · JWKS · admin 은 언제나 serverUrl 에서 짓는다(Keycloak 26.6 실측:
// `--hostname` 공개 · 내부 호출 전부 성공 · iss 는 공개 URL). 레지스트리 `public-internal-url-split-absent`.
internal class FrontendUrlTest {
    private lateinit var server: WireMockServer

    @BeforeTest
    fun setUp() {
        server = WireMockServer(wireMockConfig().dynamicPort())
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.stop()
    }

    // 해석되지 않는 공개 호스트(.invalid — RFC 6761) — 요청이 이리로 가면 전송 오류로 실패한다.
    private val publicUrl = "http://kc-public.invalid:18481"
    private val realm = "my realm"
    private val segment = "my%20realm"
    private val clientId = "app"
    private val key: RSAKey by lazy { RSAKeyGenerator(2048).keyID("k1").generate() }

    private fun config(
        serverUrl: String = server.baseUrl(),
        frontendUrl: String? = publicUrl,
    ): KeycloakConfig =
        KeycloakConfig(
            serverUrl = serverUrl,
            realm = realm,
            clientId = clientId,
            clientSecret = "secret".toCharArray(),
            frontendUrl = frontendUrl,
        )

    private fun base(root: String) = "$root/realms/$segment/protocol/openid-connect"

    // (a) ---------------------------------------------------------------------------------------------------------

    @Test
    fun `frontendUrl unset or empty leaves every endpoint as serverUrl derives it`() {
        val today = OidcEndpoints.forRealm("https://kc.example.com", realm)
        for (unset in listOf(null, "")) {
            val cfg = config(serverUrl = "https://kc.example.com/", frontendUrl = unset)
            assertNull(cfg.frontendUrl, "unset frontendUrl reads back as null ($unset)")
            assertEquals(today, OidcEndpoints.forRealm(cfg), "frontendUrl=$unset")
        }
        // 생략도 같다(기본값 null).
        val omitted = KeycloakConfig(serverUrl = "https://kc.example.com", realm = realm, clientId = clientId)
        assertNull(omitted.frontendUrl)
        assertEquals(today, OidcEndpoints.forRealm(omitted))
        assertEquals("https://kc.example.com/realms/my%20realm", today.issuer)
    }

    // (b) ---------------------------------------------------------------------------------------------------------

    @Test
    fun `frontendUrl set moves only the issuer and the authorization endpoint to the frontend`() {
        val cfg = config(serverUrl = "http://kc-internal:8080/", frontendUrl = "HTTPS://Public.Example:443/")
        assertEquals("https://Public.Example", cfg.frontendUrl)
        assertEquals("http://kc-internal:8080", cfg.serverUrl)

        val e = OidcEndpoints.forRealm(cfg)
        assertEquals("https://Public.Example/realms/my%20realm", e.issuer)
        assertEquals("${base("https://Public.Example")}/auth", e.authorization)
        val internal = base("http://kc-internal:8080")
        assertEquals("$internal/token", e.token)
        assertEquals("$internal/token/introspect", e.introspection)
        assertEquals("$internal/logout", e.logout)
        assertEquals("$internal/userinfo", e.userinfo)
        assertEquals("$internal/certs", e.jwks)
    }

    @Test
    fun `frontendUrl is ignored by the string overload of forRealm`() {
        // 문자열 오버로드는 그대로다 — 설정이 없으니 frontendUrl 도 없다.
        val e = OidcEndpoints.forRealm("http://kc-internal:8080", realm)
        assertEquals("http://kc-internal:8080/realms/my%20realm", e.issuer)
        assertEquals("${base("http://kc-internal:8080")}/auth", e.authorization)
    }

    // (c) ---------------------------------------------------------------------------------------------------------

    @Test
    fun `frontendUrl set makes the authorization request url start at the frontend authorization endpoint`() {
        AuthClient(config()).use { auth ->
            val url = auth.createAuthorizationRequest("https://app.example.com/cb").authorizationUrl
            assertTrue(url.startsWith("${base(publicUrl)}/auth?"), url)
        }
        // 대조: 미설정이면 serverUrl 의 인가 엔드포인트다.
        AuthClient(config(frontendUrl = null)).use { auth ->
            val url = auth.createAuthorizationRequest("https://app.example.com/cb").authorizationUrl
            assertTrue(url.startsWith("${base(server.baseUrl())}/auth?"), url)
        }
    }

    // (d) + (e) — 운영 경로(AuthClient(config) → forRealm(config) → JwtValidator.forRealm): JWKS 는 serverUrl 에서 받는다 ----------

    private fun signed(
        iss: String,
        aud: String,
        typ: String,
        nonce: String? = null,
    ): String {
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(iss)
                .audience(aud)
                .subject("user-1")
                .claim("typ", typ)
                .expirationTime(Date(System.currentTimeMillis() + 60_000))
        if (nonce != null) claims.claim("nonce", nonce)
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build(), claims.build())
        jwt.sign(RSASSASigner(key))
        return jwt.serialize()
    }

    private val frontendIssuer get() = "$publicUrl/realms/$segment"
    private val serverIssuer get() = "${server.baseUrl()}/realms/$segment"
    private val certsPath = "/realms/$segment/protocol/openid-connect/certs"
    private val tokenPath = "/realms/$segment/protocol/openid-connect/token"
    private val logoutPath = "/realms/$segment/protocol/openid-connect/logout"

    private fun serveJwks() {
        server.stubFor(
            get(urlPathEqualTo(certsPath))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(JWKSet(key.toPublicJWK()).toString())),
        )
    }

    private fun serveToken(idToken: String? = null) {
        val id = if (idToken == null) "" else ""","id_token":"$idToken""""
        server.stubFor(
            post(urlPathEqualTo(tokenPath)).willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("""{"access_token":"AT","token_type":"Bearer","expires_in":300$id}"""),
            ),
        )
    }

    @Test
    fun `frontendUrl set validator accepts the frontend iss and rejects the serverUrl iss`() =
        runTest {
            serveJwks()
            AuthClient(config()).use { auth ->
                val ok = auth.validate(signed(frontendIssuer, clientId, "Bearer"))
                assertEquals(frontendIssuer, ok.issuer)

                // 하나의 issuer 만 받는다 — serverUrl 쪽 iss 는 대체 목록 없이 거부된다.
                val refused = assertFailsWith<TokenValidationException> { auth.validate(signed(serverIssuer, clientId, "Bearer")) }
                assertFalse(serverIssuer in refused.message.orEmpty())
            }
            // 대조: 미설정이면 거꾸로다(오늘의 동작).
            AuthClient(config(frontendUrl = null)).use { auth ->
                assertEquals(serverIssuer, auth.validate(signed(serverIssuer, clientId, "Bearer")).issuer)
                assertFailsWith<TokenValidationException> { auth.validate(signed(frontendIssuer, clientId, "Bearer")) }
            }
        }

    @Test
    fun `frontendUrl set id_token from the code exchange is checked against the frontend issuer`() =
        runTest {
            serveJwks()
            val verifier = "test-code-verifier-".padEnd(48, 'x')
            val good = signed(frontendIssuer, clientId, "ID", nonce = "n")
            serveToken(good)
            AuthClient(config()).use { auth ->
                val tokens = auth.exchangeCode("code", verifier, "https://app.example.com/cb", expectedNonce = "n")
                assertEquals(good, tokens.idToken)
            }

            serveToken(signed(serverIssuer, clientId, "ID", nonce = "n"))
            AuthClient(config()).use { auth ->
                val refused =
                    assertFailsWith<KeycloakAuthException> {
                        auth.exchangeCode("code", verifier, "https://app.example.com/cb", expectedNonce = "n")
                    }
                assertEquals("Authorization code exchange failed: invalid id_token", refused.message)
                assertIs<TokenValidationException>(refused.cause)
            }
        }

    @Test
    fun `frontendUrl set still sends the JWKS fetch, the token grant and logout to serverUrl`() =
        runTest {
            serveJwks()
            serveToken()
            server.stubFor(post(urlPathEqualTo(logoutPath)).willReturn(aResponse().withStatus(204)))
            // 공개 호스트는 해석되지 않는다 — 어느 요청이든 그리로 갔다면 전송 오류가 났다. 서버가 받은 요청으로 다시 확인한다.
            AuthClient(config()).use { auth ->
                assertEquals("AT", auth.clientCredentialsToken().accessToken)
                auth.validate(signed(frontendIssuer, clientId, "Bearer"))
                auth.logout("RT")
            }
            assertEquals(1, server.findAll(getRequestedFor(urlPathEqualTo(certsPath))).size)
            assertEquals(1, server.findAll(postRequestedFor(urlPathEqualTo(tokenPath))).size)
            assertEquals(1, server.findAll(postRequestedFor(urlPathEqualTo(logoutPath))).size)
        }

    // (f) ---------------------------------------------------------------------------------------------------------

    @Test
    fun `frontendUrl invalid values are refused like serverUrl without echoing the input`() {
        val bad =
            listOf(
                "ftp://x",
                "https://user@x",
                "https://x?q",
                "https://x#f",
                "https://x y",
                "https://x\u0001",
                "https://x:0",
                "https://x:65536",
                "https://x:",
                "https://x:+80",
                "http://:8080",
                "http:foo",
                "kc.example.com",
                "/",
            )
        for (value in bad) {
            // 같은 규칙 함수 — serverUrl 이 낸 사유와 글자 그대로 같고 필드 이름만 다르다.
            val asServer =
                assertFailsWith<KeycloakConfigException>("serverUrl=$value") {
                    KeycloakConfig(serverUrl = value, realm = realm, clientId = clientId)
                }
            val e =
                assertFailsWith<KeycloakConfigException>("frontendUrl=$value") {
                    KeycloakConfig(serverUrl = "https://kc.example.com", realm = realm, clientId = clientId, frontendUrl = value)
                }
            val message = e.message.orEmpty()
            assertTrue(message.startsWith("frontendUrl must be an absolute http(s) URL: "), "$value → $message")
            if (asServer.message.orEmpty().startsWith("serverUrl must be")) {
                assertEquals(asServer.message!!.replaceFirst("serverUrl", "frontendUrl"), message, value)
            }
            assertFalse(value.length > 1 && value in message, "echoed: $message")
            assertNull(e.cause, "no cause chain may carry the input ($value)")
        }
    }

    @Test
    fun `frontendUrl is stored in the canonical form serverUrl uses`() {
        val cases =
            mapOf(
                "HTTPS://Public.Example:443/" to "https://Public.Example",
                "http://Public.Example:080//" to "http://Public.Example",
                "https://public.example:08443/kc/" to "https://public.example:8443/kc",
                "http://[::1]:18481" to "http://[::1]:18481",
            )
        for ((given, canonical) in cases) {
            val cfg = KeycloakConfig(serverUrl = "http://kc-internal:8080", realm = "r", clientId = clientId, frontendUrl = given)
            assertEquals(canonical, cfg.frontendUrl, given)
            assertEquals("$canonical/realms/r", OidcEndpoints.forRealm(cfg).issuer, given)
            // 같은 정규형 — serverUrl 로 줬을 때와 같다.
            assertEquals(KeycloakConfig(serverUrl = given, realm = "r", clientId = clientId).serverUrl, canonical, given)
        }
    }

    @Test
    fun `frontendUrl check runs after the serverUrl check`() {
        val e =
            assertFailsWith<KeycloakConfigException> {
                KeycloakConfig(serverUrl = "ftp://a", realm = realm, clientId = clientId, frontendUrl = "ftp://b")
            }
        assertEquals("serverUrl must be an absolute http(s) URL: scheme must be http or https", e.message)
    }

    @Test
    fun `frontendUrl stays out of toString`() {
        // expectedAudience 처럼 toString 에 싣지 않는다(설정의 toString 은 serverUrl · realm · clientId · 마스킹된 시크릿만).
        val text = config().toString()
        assertFalse("kc-public" in text, text)
    }

    // 1.1.0 바이너리 호환 — frontendUrl 이전의 생성자 두 꼴(전체 인자 · 합성 `$default`)이 그대로 있고 frontendUrl 없이 만든다.
    @Test
    fun `frontendUrl hidden constructor keeps the 1_1_0 JVM signatures`() {
        val params =
            arrayOf(
                String::class.java,
                String::class.java,
                String::class.java,
                CharArray::class.java,
                List::class.java,
                String::class.java,
                List::class.java,
                Duration::class.java,
                Duration::class.java,
                Duration::class.java,
                Duration::class.java,
            )
        val full = KeycloakConfig::class.java.getConstructor(*params)
        val viaFull =
            full.newInstance(
                "https://kc.example.com/",
                "r",
                clientId,
                null,
                emptyList<String>(),
                "api",
                listOf("RS256"),
                Duration.ofSeconds(10),
                Duration.ofSeconds(30),
                Duration.ofSeconds(30),
                Duration.ofSeconds(30),
            )
        assertEquals("https://kc.example.com", viaFull.serverUrl)
        assertEquals("api", viaFull.expectedAudience)
        assertNull(viaFull.frontendUrl)
        assertNull(viaFull.sslContext)

        // 1.1.0 소비자가 기본 인자로 부르면 링크하는 합성 생성자 — (11 인자, Int 마스크, DefaultConstructorMarker).
        val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        val synthetic = KeycloakConfig::class.java.getDeclaredConstructor(*params, Int::class.javaPrimitiveType, marker)
        // 마스크: clientSecret(3)부터 jwksMinRefetch(10)까지 기본값 — 비트 3..10.
        val mask = (3..10).sumOf { 1 shl it }
        val viaDefault =
            synthetic.newInstance("https://kc.example.com", "r", clientId, null, null, null, null, null, null, null, null, mask, null)
        assertEquals(clientId, viaDefault.expectedAudience)
        assertEquals(listOf("RS256"), viaDefault.signatureAlgorithms)
        assertEquals(Duration.ofSeconds(30), viaDefault.clockSkew)
        assertNull(viaDefault.frontendUrl)
        assertNull(viaDefault.sslContext)
    }
}
