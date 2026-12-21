package io.github.xzawed.keycloak

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import com.nimbusds.jwt.SignedJWT
import io.github.xzawed.keycloak.PkjwtFixtures.assertAssertionClaims
import io.github.xzawed.keycloak.PkjwtFixtures.assertAssertionShape
import io.github.xzawed.keycloak.PkjwtFixtures.pem
import kotlinx.coroutines.test.runTest
import java.security.Provider
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// private_key_jwt(RFC 7523 §2.2) — 클라이언트를 밝히는 요청(세 그랜트 · introspection · logout · 토큰 공급자)마다 폼에 새 단언을 싣고
// Authorization · client_secret 은 싣지 않는다. 단언: iss = sub = client_id · aud = realm issuer 문자열 하나 · jti · iat = 지금 ·
// exp = iat + 60, 그 밖의 클레임 없음. 키는 생성자에서 한 번 검사 · 파싱한다(규칙 순서 고정). 서버가 실제로 받은 요청을 WireMock 으로 읽는다.
//
// Nimbus 실측(oauth2-oidc-sdk 11.39.1 · nimbus-jose-jwt 10.11.1): JWTAuthenticationClaimsSet 에 aud 하나를 주면 aud 는 **문자열**로,
// nbf 를 null 로 주면 nbf 없이 직렬화된다 — 그래서 단언은 Nimbus PrivateKeyJWT 로 짓는다(직접 서명하지 않는다). 아래
// `private_key_jwt - Nimbus serialises aud as one string and adds no nbf` 가 그 실측을 고정한다.
internal class PrivateKeyJwtTest {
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

    private fun config(
        auth: ClientAuthentication = ClientAuthentication.PrivateKeyJwt(pem("rsa2048")),
        frontendUrl: String? = null,
    ): KeycloakConfig =
        KeycloakConfig(serverUrl = server.baseUrl(), realm = "r", clientId = CLIENT, frontendUrl = frontendUrl, clientAuthentication = auth)

    private fun issuer(): String = "${server.baseUrl()}/realms/r"

    // 그 경로가 받은 요청 하나의 단언 — 모양(T1)을 재고 단언을 돌려준다.
    private fun received(path: String): SignedJWT {
        val req = server.findAll(postRequestedFor(urlEqualTo(path))).single()
        val auth = if (req.containsHeader("Authorization")) req.getHeader("Authorization") else null
        return assertAssertionShape(auth, req.bodyAsString, CLIENT, path)
    }

    private fun sent(path: String): List<Pair<String, String>> =
        PkjwtFixtures.form(server.findAll(postRequestedFor(urlEqualTo(path))).single().bodyAsString)

    // ── T1 · T2 — 요청 모양과 단언

    @Test
    fun `private_key_jwt - client_credentials sends a verifiable assertion and no secret`() =
        runTest {
            val token = AuthClient(config()).use { it.clientCredentialsToken() }
            assertEquals("AT", token.accessToken)
            assertAssertionClaims(received(TOKEN), CLIENT, issuer())
            assertEquals("client_credentials", sent(TOKEN).single { it.first == "grant_type" }.second)
        }

    @Test
    fun `private_key_jwt - code exchange refresh introspection and logout each carry an assertion`() =
        runTest {
            AuthClient(config()).use { auth ->
                auth.exchangeCode("code-1", VERIFIER, "http://localhost/cb")
                assertAssertionClaims(received(TOKEN), CLIENT, issuer())
                assertEquals("code-1", sent(TOKEN).single { it.first == "code" }.second)
                server.resetRequests()
                auth.refresh("rt-1")
                assertAssertionClaims(received(TOKEN), CLIENT, issuer())
                assertEquals("rt-1", sent(TOKEN).single { it.first == "refresh_token" }.second)
                server.resetRequests()
                assertTrue(auth.introspect("tok").active)
                assertAssertionClaims(received(INTROSPECT), CLIENT, issuer())
                assertEquals("tok", sent(INTROSPECT).single { it.first == "token" }.second)
                server.resetRequests()
                auth.logout("rt-1")
                assertAssertionClaims(received(LOGOUT), CLIENT, issuer())
                assertEquals("rt-1", sent(LOGOUT).single { it.first == "refresh_token" }.second)
            }
        }

    @Test
    fun `private_key_jwt - the token provider grants with an assertion`() =
        runTest {
            AuthClient(config()).use { auth ->
                val provider = ClientCredentialsTokenProvider(fetch = { auth.clientCredentialsToken() })
                assertEquals("AT", provider.accessToken())
            }
            assertAssertionClaims(received(TOKEN), CLIENT, issuer())
        }

    @Test
    fun `private_key_jwt - kid is sent only when keyId is set`() =
        runTest {
            AuthClient(config(ClientAuthentication.PrivateKeyJwt(pem("rsa2048"), keyId = "kid-1"))).use { it.clientCredentialsToken() }
            assertAssertionClaims(received(TOKEN), CLIENT, issuer(), keyId = "kid-1")
        }

    @Test
    fun `private_key_jwt - aud is the public issuer when frontendUrl is set while requests go to serverUrl`() =
        runTest {
            AuthClient(config(frontendUrl = "https://sso.example.com/auth")).use { it.clientCredentialsToken() }
            assertAssertionClaims(received(TOKEN), CLIENT, "https://sso.example.com/auth/realms/r")
        }

    // ── T3 — 단언은 요청마다 새것이다

    @Test
    fun `private_key_jwt - two consecutive requests carry different jti`() =
        runTest {
            AuthClient(config()).use { auth ->
                auth.clientCredentialsToken()
                val first = received(TOKEN)
                server.resetRequests()
                auth.clientCredentialsToken()
                val second = received(TOKEN)
                assertNotEquals(first.jwtClaimsSet.jwtid, second.jwtClaimsSet.jwtid)
                assertNotEquals(first.serialize(), second.serialize())
            }
        }

    // ── T6 — ES256(P-256) · PS256 도 검증되는 단언을 낸다. ES384 는 그 곡선의 키로 서명한다(ES512 는 허용목록 밖 — 브리프 수정 2).

    @Test
    fun `private_key_jwt - ES256 and PS256 produce verifiable assertions`() =
        runTest {
            AuthClient(config(ClientAuthentication.PrivateKeyJwt(pem("ec-p256"), "ES256"))).use { it.clientCredentialsToken() }
            assertAssertionClaims(received(TOKEN), CLIENT, issuer(), algorithm = "ES256", publicKey = "ec-p256-pub")
            server.resetRequests()
            AuthClient(config(ClientAuthentication.PrivateKeyJwt(pem("rsa2048"), "PS256"))).use { it.clientCredentialsToken() }
            assertAssertionClaims(received(TOKEN), CLIENT, issuer(), algorithm = "PS256")
        }

    @Test
    fun `private_key_jwt - every allowed algorithm signs with a key of its type`() {
        val cases =
            listOf("RS256", "RS384", "RS512", "PS256", "PS384", "PS512").map { it to "rsa2048" } +
                listOf("ES256" to "ec-p256", "ES384" to "ec-p384")
        for ((alg, key) in cases) {
            val jwt = ClientAuthentication.PrivateKeyJwt(pem(key), alg).clientAssertion(CLIENT, "https://kc/realms/r").clientAssertion
            assertEquals(alg, jwt.header.algorithm.name, alg)
        }
    }

    // Nimbus 의 직렬화 실측 — aud 는 문자열 하나, nbf 없음, 머리에 typ 없음(그래서 직접 서명하지 않는다).
    @Test
    fun `private_key_jwt - Nimbus serialises aud as one string and adds no nbf`() {
        val jwt = ClientAuthentication.PrivateKeyJwt(pem("rsa2048")).clientAssertion(CLIENT, "https://kc/realms/r").clientAssertion
        val payload = SignedJWT.parse(jwt.serialize()).payload.toJSONObject()
        assertEquals("https://kc/realms/r", payload["aud"])
        assertFalse("nbf" in payload, payload.toString())
        assertNull(jwt.header.type)
        assertAssertionClaims(SignedJWT.parse(jwt.serialize()), CLIENT, "https://kc/realms/r")
    }

    // ── T4 — 검사 규칙과 순서. 메시지는 입력의 어느 조각도 싣지 않고 원인도 달지 않는다.

    private fun refused(
        pemText: String,
        algorithm: String = "RS256",
        keyId: String? = null,
    ): String {
        val e = assertFailsWith<KeycloakConfigException> { ClientAuthentication.PrivateKeyJwt(pemText, algorithm, keyId) }
        assertNull(e.cause)
        val body = pemText.lines().firstOrNull { it.length > 40 && !it.startsWith("-----") }
        if (body != null) assertFalse(body.substring(4, 36) in e.stackTraceToString(), "메시지가 PEM 조각을 되울리지 않는다")
        return e.message!!
    }

    @Test
    fun `private_key_jwt validation - algorithm outside the allowlist`() {
        for (alg in listOf("ES512", "HS256", "none", "rs256", "EdDSA", "", "RS256 ")) {
            assertEquals(ALG_MSG, refused(pem("rsa2048"), alg), alg)
        }
    }

    @Test
    fun `private_key_jwt validation - order - unsupported algorithm with a garbage PEM reports the algorithm`() {
        assertEquals(ALG_MSG, refused("not a pem at all", "HS256"))
        assertEquals(ALG_MSG, refused(pem("rsa1024"), "none", keyId = ""))
        // ES512 가 허용목록 밖이라 P-521 키와 짝지어도 규칙 1 이다
        assertEquals(ALG_MSG, refused(pem("ec-p521"), "ES512"))
    }

    @Test
    fun `private_key_jwt validation - only an unencrypted PKCS8 PEM private key is accepted`() {
        val certificate = String(PkjwtFixtures::class.java.getResourceAsStream("/tls/client.pem")!!.readAllBytes())
        val notPkcs8 =
            mapOf(
                "pkcs1" to pem("rsa2048-pkcs1"),
                "encrypted" to pem("rsa2048-encrypted"),
                "public key" to pem("rsa2048-pub"),
                "certificate" to certificate,
                "garbage" to "garbage",
                "empty" to "",
                "header only" to "-----BEGIN PRIVATE KEY-----\n-----END PRIVATE KEY-----\n",
                "no footer" to pem("rsa2048").substringBefore("-----END"),
                "bad base64" to "-----BEGIN PRIVATE KEY-----\n!!!!\n-----END PRIVATE KEY-----\n",
                "not a key" to "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n",
                // 블록 하나 · 그 밖에는 공백뿐(브리프 수정 2) — 앞 글 · 뒤 글 · 둘째 블록은 거부
                "text before" to "Bag Attributes\n" + pem("rsa2048"),
                "text after" to pem("rsa2048") + "trailing\n",
                "second block" to pem("rsa2048") + pem("rsa2048"),
                "second block of another kind" to pem("rsa2048") + pem("rsa2048-pub"),
                "certificate after" to pem("rsa2048") + certificate,
            )
        for ((name, text) in notPkcs8) assertEquals(PEM_MSG, refused(text), name)
    }

    @Test
    fun `private_key_jwt validation - whitespace around the one PEM block is accepted`() {
        val block = pem("rsa2048").trim()
        for (text in listOf(block, "\n\n  $block  \n", "\r\n\t$block\r\n", block.replace("\n", "\r\n"))) {
            assertEquals("RS256", ClientAuthentication.PrivateKeyJwt(text).algorithm)
        }
    }

    @Test
    fun `private_key_jwt validation - key type must match the algorithm`() {
        assertEquals("private_key_jwt key does not match algorithm ES256", refused(pem("rsa2048"), "ES256"))
        assertEquals("private_key_jwt key does not match algorithm RS256", refused(pem("ec-p256"), "RS256"))
        assertEquals("private_key_jwt key does not match algorithm PS256", refused(pem("ec-p256"), "PS256"))
        assertEquals("private_key_jwt key does not match algorithm ES256", refused(pem("ec-p384"), "ES256"))
        assertEquals("private_key_jwt key does not match algorithm ES384", refused(pem("ec-p256"), "ES384"))
        // P-521 키는 남은 두 EC 알고리즘 어느 쪽과도 맞지 않는다(규칙 3)
        assertEquals("private_key_jwt key does not match algorithm ES256", refused(pem("ec-p521"), "ES256"))
        assertEquals("private_key_jwt key does not match algorithm ES384", refused(pem("ec-p521"), "ES384"))
        assertEquals("private_key_jwt key does not match algorithm RS256", refused(pem("ec-p521"), "RS256"))
        // 규칙 3 이 규칙 4 보다 먼저다 — 1024 비트 RSA 를 ES256 으로
        assertEquals("private_key_jwt key does not match algorithm ES256", refused(pem("rsa1024"), "ES256"))
    }

    @Test
    fun `private_key_jwt validation - RSA key must be at least 2048 bits`() {
        assertEquals(RSA_MSG, refused(pem("rsa1024")))
        assertEquals(RSA_MSG, refused(pem("rsa1024"), "PS256"))
        // 규칙 4 가 규칙 5 보다 먼저다
        assertEquals(RSA_MSG, refused(pem("rsa1024"), keyId = ""))
    }

    @Test
    fun `private_key_jwt validation - keyId must not be empty when given`() {
        assertEquals("private_key_jwt keyId must not be empty", refused(pem("rsa2048"), keyId = ""))
        assertEquals(" ", ClientAuthentication.PrivateKeyJwt(pem("rsa2048"), keyId = " ").keyId)
    }

    @Test
    fun `private_key_jwt validation - values read back`() {
        val pk = ClientAuthentication.PrivateKeyJwt(pem("ec-p384"), "ES384", "k")
        assertEquals("private_key_jwt", pk.method)
        assertEquals("ES384", pk.algorithm)
        assertEquals("k", pk.keyId)
        val defaults = ClientAuthentication.PrivateKeyJwt(pem("rsa2048"))
        assertEquals("RS256", defaults.algorithm)
        assertNull(defaults.keyId)
        assertNotEquals<ClientAuthentication>(defaults, ClientAuthentication.PrivateKeyJwt(pem("rsa2048")))
    }

    @Test
    fun `private_key_jwt with a clientSecret is a configuration error that never echoes the secret`() {
        for (secret in listOf(SECRET, "")) {
            val e =
                assertFailsWith<KeycloakConfigException> {
                    KeycloakConfig(
                        serverUrl = server.baseUrl(),
                        realm = "r",
                        clientId = CLIENT,
                        clientSecret = secret.toCharArray(),
                        clientAuthentication = ClientAuthentication.PrivateKeyJwt(pem("rsa2048")),
                    )
                }
            assertEquals("clientSecret must not be set when client authentication is private_key_jwt", e.message)
            assertNull(e.cause)
            if (secret.isNotEmpty()) assertFalse(secret in e.stackTraceToString())
        }
    }

    // ── T5 — 마스킹. 설정 · 방식 값의 문자열 표현에 PEM 본문이 없다.

    @Test
    fun `private_key_jwt - string forms show the method but never the key`() {
        val fragment = PkjwtFixtures.bodyFragment("rsa2048")
        assertTrue(fragment in pem("rsa2048"))
        val pk = ClientAuthentication.PrivateKeyJwt(pem("rsa2048"), "RS256", "kid-9")
        val cfg = config(pk)
        for (text in listOf(pk.toString(), "$pk", cfg.toString(), "$cfg")) {
            assertFalse(fragment in text, text)
            assertFalse("PRIVATE KEY" in text, text)
        }
        assertEquals("PrivateKeyJwt(method=private_key_jwt, algorithm=RS256, keyId=kid-9)", pk.toString())
        assertEquals(
            "PrivateKeyJwt(method=private_key_jwt, algorithm=ES256)",
            ClientAuthentication.PrivateKeyJwt(pem("ec-p256"), "ES256").toString(),
        )
        assertTrue(cfg.toString().contains("clientAuthentication=private_key_jwt"), cfg.toString())
        assertNull(cfg.clientSecret)
        assertEquals(pk, cfg.clientAuthentication)
    }

    // ── 서명 실패(검증을 지난 키로는 나지 않는다 — 서명 서비스가 없는 JCA 공급자로 만든다) — 요청 없이 상수 메시지, 원인 없음.

    @Test
    fun `private_key_jwt - a signing failure is an auth error with a constant message and no request`() =
        runTest {
            val broken = ClientAuthentication.PrivateKeyJwt(pem("rsa2048")).apply { signingProvider = EmptyProvider() }
            AuthClient(config(broken)).use { auth ->
                val e = assertFailsWith<KeycloakAuthException> { auth.clientCredentialsToken() }
                assertEquals("private_key_jwt client assertion could not be signed", e.message)
                assertNull(e.cause)
                assertFailsWith<KeycloakAuthException> { auth.refresh("rt-1") }
            }
            assertEquals(0, server.allServeEvents.size)
        }

    private class EmptyProvider : Provider("KcsdkEmpty", "1", "no services")

    private companion object {
        const val CLIENT = "jwt-app"
        const val SECRET = "PkjwtCanarySecret-0123"
        const val OIDC = "/realms/r/protocol/openid-connect"
        const val TOKEN = "$OIDC/token"
        const val INTROSPECT = "$OIDC/token/introspect"
        const val LOGOUT = "$OIDC/logout"
        val VERIFIER = "v".repeat(43)
        const val ALG_MSG = "private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384"
        const val PEM_MSG =
            "private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)"
        const val RSA_MSG = "private_key_jwt RSA key must be at least 2048 bits"
    }
}
