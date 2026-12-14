package io.github.xzawed.keycloak

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import java.util.Date
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 아홉 언어 공유 정규형 벡터 — serverUrl → realm `r` 의 issuer. Keycloak 26.6.4 의 `iss` 에는 대문자 스킴 · 기본 포트(http 80 /
 * https 443) · 0 으로 채운 포트 · userinfo 가 없고, host 대소문자는 그대로다. issuer 는 정확 일치로 대조하므로 전에는 `HTTP://kc` ·
 * `http://kc:80` · `http://kc:080` 같은 serverUrl 이면 모든 토큰이 거부됐다. 설정이 노출하는 serverUrl 과 모든 OIDC URL 이 그
 * 정규형에서 파생한다(Java `ConfigServerUrlCanonicalTest` 동형).
 */
class ConfigServerUrlCanonicalTest {
    private var server: HttpServer? = null

    @AfterTest
    fun stop() {
        server?.stop(0)
    }

    private fun config(serverUrl: String): KeycloakConfig =
        KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = "app", clientSecret = "secret".toCharArray())

    @Test
    fun `config server url canonical issuer vectors`() {
        val wrong = mutableListOf<String>()
        for ((url, issuer) in VECTORS) {
            val c = config(url)
            val got = OidcEndpoints.forRealm(c).issuer
            if (got != issuer) wrong += "[$url] issuer want $issuer got $got"
            val stored = issuer.removeSuffix("/realms/r")
            if (c.serverUrl != stored) wrong += "[$url] serverUrl want $stored got ${c.serverUrl}"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun `config server url canonical every endpoint derives from the canonical form`() {
        val e = OidcEndpoints.forRealm(config("Https://KC.example.com:443/auth/"))
        val oc = "https://KC.example.com/auth/realms/r/protocol/openid-connect"
        assertEquals("https://KC.example.com/auth/realms/r", e.issuer)
        assertEquals("$oc/token", e.token)
        assertEquals("$oc/certs", e.jwks)
        assertEquals("$oc/auth", e.authorization)
        assertEquals("$oc/token/introspect", e.introspection)
        assertEquals("$oc/logout", e.logout)
        assertEquals("$oc/userinfo", e.userinfo)
    }

    // userinfo 는 거부한다 — 메시지는 고정이고 입력의 어느 조각(user · pw)도 싣지 않는다. 빈 포트(`host:`)는 포트 0 과 같은 거부다.
    @Test
    fun `config server url canonical userinfo and empty port refused`() {
        for (url in listOf("http://user@kc.example.com", "http://user:pw@kc.example.com:8080", "http://@kc.example.com")) {
            val e = assertFailsWith<KeycloakConfigException>(url) { config(url) }
            assertEquals("serverUrl must be an absolute http(s) URL: userinfo not allowed", e.message, url)
            // 고정 사유 「userinfo not allowed」 자체가 `user` 를 품으므로 그것을 뺀 나머지에서 입력 조각을 찾는다.
            val rest = e.message!!.replace("userinfo not allowed", "")
            assertFalse("user" in rest || "pw" in rest, url)
            assertNull(e.cause, url)
        }
        val portZero = assertFailsWith<KeycloakConfigException> { config("http://kc.example.com:0") }.message
        for (url in listOf("http://kc.example.com:", "http://[::1]:")) {
            assertEquals(portZero, assertFailsWith<KeycloakConfigException>(url) { config(url) }.message, url)
        }
    }

    // AuthClient 끝까지 — 대문자 스킴 · 0 으로 채운 포트의 serverUrl 로도 Keycloak 모양의 iss 를 받고, JWKS 는 정규형 URL 로 간다.
    @Test
    fun `config server url canonical auth client accepts the keycloak issuer`(): Unit =
        runBlocking {
            val key = RSAKeyGenerator(2048).keyID("k1").generate()
            val targets = startStub(JWKSet(key.toPublicJWK()).toString())
            val port = server!!.address.port
            AuthClient(config("HTTP://127.0.0.1:0$port/")).use { client ->
                val iss = "http://127.0.0.1:$port/realms/r"
                assertEquals(iss, client.validate(sign(key, iss)).issuer)
            }
            assertTrue(targets.isNotEmpty(), "JWKS 를 조회해야 한다")
            for (t in targets) assertEquals("GET /realms/r/protocol/openid-connect/certs", t)
        }

    private fun startStub(jwks: String): MutableList<String> {
        val targets = Collections.synchronizedList(mutableListOf<String>())
        val s = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        s.createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            val raw = ex.requestURI.rawPath
            targets += "${ex.requestMethod} $raw"
            val (status, body) =
                if (raw.endsWith("/protocol/openid-connect/certs")) 200 to jwks else 404 to """{"error":"not found"}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        s.start()
        server = s
        return targets
    }

    private fun sign(
        key: RSAKey,
        issuer: String,
    ): String {
        val jwt =
            SignedJWT(
                JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
                JWTClaimsSet
                    .Builder()
                    .claim("typ", "Bearer")
                    .issuer(issuer)
                    .audience("app")
                    .expirationTime(Date(System.currentTimeMillis() + 60_000))
                    .build(),
            )
        jwt.sign(RSASSASigner(key))
        return jwt.serialize()
    }

    private companion object {
        val VECTORS: Map<String, String> =
            linkedMapOf(
                "HTTP://kc.example.com" to "http://kc.example.com/realms/r",
                "Https://KC.example.com:443/auth/" to "https://KC.example.com/auth/realms/r",
                "http://kc.example.com:80" to "http://kc.example.com/realms/r",
                "https://kc.example.com:443" to "https://kc.example.com/realms/r",
                "http://kc.example.com:443" to "http://kc.example.com:443/realms/r",
                "https://kc.example.com:80" to "https://kc.example.com:80/realms/r",
                "http://kc.example.com:080" to "http://kc.example.com/realms/r",
                "http://kc.example.com:08080" to "http://kc.example.com:8080/realms/r",
                "http://KC.Example.COM:8080" to "http://KC.Example.COM:8080/realms/r",
                "http://[::1]:80" to "http://[::1]/realms/r",
                "http://[::1]:8080/" to "http://[::1]:8080/realms/r",
                "HTTP://kc.example.com:80/auth" to "http://kc.example.com/auth/realms/r",
                "http://kc.example.com:8080/Auth" to "http://kc.example.com:8080/Auth/realms/r",
            )
    }
}
