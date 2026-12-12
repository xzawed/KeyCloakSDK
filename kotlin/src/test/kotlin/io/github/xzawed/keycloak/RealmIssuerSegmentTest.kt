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
import kotlin.test.assertTrue

/**
 * realm 이름 → Keycloak 의 issuer 조각. Keycloak 26.6 실측: 토큰 iss == 디스커버리 issuer == `{server}/realms/` + realm 의
 * UTF-8 바이트 중 `A-Z a-z 0-9 - . _ ~ '` 만 그대로, 나머지 바이트는 대문자 `%XX`. 모든 OIDC URL 은 그 issuer 에서 파생한다 —
 * 인가 URL 도(전에는 Nimbus `toURI()` 가 경로를 디코드해 다시 지어 `a/b` 가 날것으로 나갔다). Java `RealmIssuerSegmentTest` 동형.
 */
class RealmIssuerSegmentTest {
    private var server: HttpServer? = null

    @AfterTest
    fun stop() {
        server?.stop(0)
    }

    private fun config(
        serverUrl: String,
        realm: String,
        scopes: List<String> = emptyList(),
    ): KeycloakConfig =
        KeycloakConfig(
            serverUrl = serverUrl,
            realm = realm,
            clientId = "app",
            clientSecret = "secret".toCharArray(),
            scopes = scopes,
        )

    @Test
    fun realmIssuerSegment_issuerAndEveryEndpointUseTheKeycloakSegment() {
        val wrong = mutableListOf<String>()
        for ((realm, seg) in TABLE) {
            val e = OidcEndpoints.forRealm(config(SERVER, realm))
            val iss = "$SERVER/realms/$seg"
            val oc = "$iss/protocol/openid-connect"
            val want =
                linkedMapOf(
                    "issuer" to (iss to e.issuer),
                    "token" to ("$oc/token" to e.token),
                    "jwks" to ("$oc/certs" to e.jwks),
                    "authorization" to ("$oc/auth" to e.authorization),
                    "introspection" to ("$oc/token/introspect" to e.introspection),
                    "logout" to ("$oc/logout" to e.logout),
                    "userinfo" to ("$oc/userinfo" to e.userinfo),
                )
            for ((what, pair) in want) {
                if (pair.first != pair.second) wrong += "$realm $what: want ${pair.first} got ${pair.second}"
            }
        }
        assertEquals(emptyList(), wrong)
    }

    // 인가 URL 은 OIDC 경로(scope 에 openid)와 플레인 OAuth2 경로(openid 없음) 둘 다 같은 조각이어야 한다.
    @Test
    fun realmIssuerSegment_authorizationUrlKeepsTheSegment_bothScopeBranches() {
        val wrong = mutableListOf<String>()
        for ((realm, seg) in TABLE) {
            val prefix = "$SERVER/realms/$seg/protocol/openid-connect/auth?"
            for (scopes in listOf(listOf("openid", "profile"), listOf("profile"))) {
                val client = AuthClient(config(SERVER, realm, scopes))
                val url = client.use { it.createAuthorizationRequest("https://app.example/cb").authorizationUrl }
                if (!url.startsWith(prefix)) wrong += "$realm $scopes: $url"
                if (!url.contains("code_challenge_method=S256") || !url.contains("client_id=app")) wrong += "$realm $scopes query: $url"
            }
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun realmIssuerSegment_clientCredentialsTokenRequestTarget(): Unit =
        runBlocking {
            val targets = startStub(null)
            for (realm in listOf("my realm", "%2e%2e")) {
                AuthClient(config(base(), realm)).use { assertEquals("AT", it.clientCredentialsToken().accessToken, realm) }
            }
            assertEquals(
                listOf(
                    "POST /realms/my%20realm/protocol/openid-connect/token",
                    "POST /realms/%252e%252e/protocol/openid-connect/token",
                ),
                targets,
            )
        }

    // JWKS 조회 대상과 iss 대조를 같은 검증기로 본다 — 인코딩된 iss 는 받고 날것 iss 는 거부한다.
    @Test
    fun realmIssuerSegment_jwksTargetAndValidatorIssuer(): Unit =
        runBlocking {
            val key = RSAKeyGenerator(2048).keyID("k1").generate()
            val targets = startStub(JWKSet(key.toPublicJWK()).toString())
            AuthClient(config(base(), "my realm")).use { client ->
                val encoded = "${base()}/realms/my%20realm"
                assertEquals(encoded, client.validate(sign(key, encoded)).issuer)
                assertFailsWith<TokenValidationException> { client.validate(sign(key, "${base()}/realms/my realm")) }
            }
            assertTrue(targets.isNotEmpty(), "JWKS 를 조회해야 한다")
            for (t in targets) assertEquals("GET /realms/my%20realm/protocol/openid-connect/certs", t)
        }

    private fun base(): String = "http://127.0.0.1:${server!!.address.port}"

    /** 날것 요청 대상(메서드 + raw path)을 기록하는 스텁 — 경로 끝으로 token · certs 를 가려 답한다. */
    private fun startStub(jwks: String?): MutableList<String> {
        val targets = Collections.synchronizedList(mutableListOf<String>())
        val s = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        s.createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            val raw = ex.requestURI.rawPath
            targets += "${ex.requestMethod} $raw"
            val (status, body) =
                when {
                    raw.endsWith("/protocol/openid-connect/token") ->
                        200 to """{"access_token":"AT","token_type":"Bearer","expires_in":300}"""
                    raw.endsWith("/protocol/openid-connect/certs") && jwks != null -> 200 to jwks
                    else -> 404 to """{"error":"not found"}"""
                }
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
        const val SERVER = "https://kc.example.com"

        // realm → `{server}/realms/` 뒤의 기대 조각. é · 😀 · TAB 은 코드 포인트로 만든다.
        val TABLE: Map<String, String> =
            linkedMapOf(
                "x.y" to "x.y",
                "my realm" to "my%20realm",
                "r~" + String(Character.toChars(0xE9)) to "r~%C3%A9",
                "s'" to "s'",
                "%2e%2e" to "%252e%252e",
                "a/b" to "a%2Fb",
                "e" + String(Character.toChars(0x1F600)) to "e%F0%9F%98%80",
                "t" + 0x09.toChar() + "x" to "t%09x",
            )
    }
}
