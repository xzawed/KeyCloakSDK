package io.github.xzawed.keycloak

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpsExchange
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [KeycloakConfig.sslContext] — 사설 CA 신뢰 + 클라이언트 인증서(mTLS)가 auth 의 모든 송신(토큰 · 교환 · 갱신 · introspection · logout)과
 * JWKS 조회에 걸린다(Java `AuthMtlsTest` 동형). 서버는 시험 CA 가 서명한 클라이언트 인증서를 요구한다. 경우: (1) CA + 신원 → 성공,
 * (2) 미설정 → 실패(서버 인증서를 믿지 않는다 — 오늘의 동작이라 대조군), (3) CA 만 → 핸드셰이크에서 실패. 운송의 풀은 프로세스 하나라
 * ([BoundedTransport]) 다른 컨텍스트의 호출이 성공한 mTLS 연결을 빌려 쓰지 않는지도 본다.
 */
class AuthMtlsTest {
    private lateinit var server: HttpsServer
    private val seen = CopyOnWriteArrayList<String>() // "<path> <peer>" — 서버까지 온 요청
    private val ports = CopyOnWriteArrayList<Int>() // 토큰 요청의 클라이언트 쪽 포트(연결 재사용)
    private lateinit var signing: RSAKey
    private lateinit var issuer: String

    @BeforeEach
    fun start() {
        signing = RSAKeyGenerator(2048).keyID("k1").generate()
        val jwks = JWKSet(signing.toPublicJWK()).toString().toByteArray()
        server = MtlsFixtures.server()
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            seen += "$path ${MtlsFixtures.peer(ex as HttpsExchange)}"
            ex.requestBody.readAllBytes()
            val oc = "/realms/r/protocol/openid-connect"
            val body =
                when (path) {
                    "$oc/token" -> {
                        ports += ex.remoteAddress.port
                        """{"access_token":"at","token_type":"Bearer","expires_in":300,"refresh_token":"rt"}""".toByteArray()
                    }
                    "$oc/token/introspect" -> """{"active":true}""".toByteArray()
                    "$oc/certs" -> jwks
                    else -> null
                }
            if (body == null) {
                ex.sendResponseHeaders(if (path == "$oc/logout") 204 else 404, -1)
                ex.close()
            } else {
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.start()
        issuer = "${base()}/realms/r"
    }

    @AfterEach
    fun stop() {
        server.stop(0)
    }

    private fun base() = "https://127.0.0.1:${server.address.port}"

    private fun client(tls: SSLContext?) =
        AuthClient(
            KeycloakConfig(
                serverUrl = base(),
                realm = "r",
                clientId = "app",
                clientSecret = "s3cret".toCharArray(),
                connectTimeout = Duration.ofSeconds(5),
                readTimeout = Duration.ofSeconds(5),
                sslContext = tls,
            ),
        )

    private fun accessToken(): String {
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(issuer)
                .audience("app")
                .claim("typ", "Bearer")
                .expirationTime(Date(System.currentTimeMillis() + 60_000))
                .build()
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(), claims)
            .apply { sign(RSASSASigner(signing)) }
            .serialize()
    }

    // ── token lane ──────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `mtls token with CA and identity succeeds presenting the client certificate`(): Unit =
        runBlocking {
            assertEquals("at", client(MtlsFixtures.context(true, "client")).clientCredentialsToken().accessToken)
            assertEquals(listOf("/realms/r/protocol/openid-connect/token $CLIENT_SUBJECT"), seen)
        }

    @Test
    fun `mtls token unset fails on the untrusted server certificate`(): Unit =
        runBlocking {
            assertFailsWith<KeycloakTransportException> { client(null).clientCredentialsToken() }
            assertEquals(emptyList(), seen)
        }

    @Test
    fun `mtls token with CA but no identity fails at the handshake`(): Unit =
        runBlocking {
            val caOnly = client(MtlsFixtures.context(true, null))
            assertFailsWith<KeycloakTransportException> { caOnly.clientCredentialsToken() }
            assertEquals(emptyList(), seen)
        }

    // 다섯 송신 모두 — 교환 · 그랜트 · 갱신 · introspection · logout — 같은 컨텍스트로 나간다(applyTimeouts 하나).
    @Test
    fun `mtls every auth send presents the client certificate`(): Unit =
        runBlocking {
            val auth = client(MtlsFixtures.context(true, "client"))
            auth.exchangeCode("code", "v".repeat(43), "https://app.example/cb")
            auth.clientCredentialsToken()
            auth.refresh("rt")
            assertTrue(auth.introspect("at").active)
            auth.logout("rt")
            assertEquals(5, seen.size, seen.toString())
            for (line in seen) assertTrue(line.endsWith(" $CLIENT_SUBJECT"), line)
        }

    // 컨텍스트 하나의 호출들은 연결 하나를 다시 쓴다 — 소켓 팩토리를 요청마다 새로 얻으면 풀의 표식(TlsKey)이 매번 달라 재사용이 사라진다.
    @Test
    fun `mtls token sequential calls reuse one connection`(): Unit =
        runBlocking {
            val auth = client(MtlsFixtures.context(true, "client"))
            repeat(3) { auth.clientCredentialsToken() }
            assertEquals(3, ports.size)
            assertEquals(1, ports.distinct().size, "연결을 다시 쓰지 않았다 — 포트 $ports")
        }

    // 풀은 프로세스 하나다 — 성공한 mTLS 연결이 쉬는 동안 다른 컨텍스트(CA 만 · 미설정)의 호출이 그것을 빌리면 신원 없이 성공한다.
    @Test
    fun `mtls pool other contexts do not borrow the mtls connection`(): Unit =
        runBlocking {
            assertEquals("at", client(MtlsFixtures.context(true, "client")).clientCredentialsToken().accessToken)
            assertFailsWith<KeycloakTransportException> { client(MtlsFixtures.context(true, null)).clientCredentialsToken() }
            assertFailsWith<KeycloakTransportException> { client(null).clientCredentialsToken() }
            assertEquals(1, seen.size, seen.toString())
        }

    // ── JWKS lane ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `mtls jwks with CA and identity validates fetching the keys over mtls`(): Unit =
        runBlocking {
            assertEquals(listOf("app"), client(MtlsFixtures.context(true, "client")).validate(accessToken()).audience)
            assertEquals(listOf("/realms/r/protocol/openid-connect/certs $CLIENT_SUBJECT"), seen)
        }

    @Test
    fun `mtls jwks unset fails on the untrusted server certificate`(): Unit =
        runBlocking {
            val token = accessToken()
            assertFailsWith<TokenValidationException> { client(null).validate(token) }
            assertEquals(emptyList(), seen)
        }

    @Test
    fun `mtls jwks with CA but no identity fails at the handshake`(): Unit =
        runBlocking {
            val token = accessToken()
            val caOnly = client(MtlsFixtures.context(true, null))
            assertFailsWith<TokenValidationException> { caOnly.validate(token) }
            assertEquals(emptyList(), seen)
        }

    // ── config ──────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `mtls config unset is null and the given context is kept`() {
        assertNull(KeycloakConfig(serverUrl = base(), realm = "r", clientId = "app").sslContext)
        val tls = MtlsFixtures.context(true, "client")
        assertSame(tls, KeycloakConfig(serverUrl = base(), realm = "r", clientId = "app", sslContext = tls).sslContext)
    }

    @Test
    fun `mtls config uninitialised context is a config error`() {
        val raw = SSLContext.getInstance("TLS")
        val e =
            assertFailsWith<KeycloakConfigException> {
                KeycloakConfig(serverUrl = base(), realm = "r", clientId = "app", sslContext = raw)
            }
        assertEquals("sslContext must be an initialised TLS context", e.message)
        assertNull(e.cause)
    }

    private companion object {
        const val CLIENT_SUBJECT = "CN=keycloaksdk-test-client"
    }
}
