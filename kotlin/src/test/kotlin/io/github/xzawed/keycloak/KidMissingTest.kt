package io.github.xzawed.keycloak

import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.security.Signature
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * kid 없는 머리는 키 조회 · JWKS 요청 전에 모르는 kid 로 거부한다(등록부 kid-missing-divergent) — Keycloak 은 모든 토큰에
 * kid 를 쓰고, 재조회는 머리에 kid 를 더하지 못한다. 전에는 Nimbus 가 kid 없이 alg 에 맞는 키를 다 시도해 받았다 —
 * Keycloak 기본 JWKS 모양(RS256 sig 키 + RSA-OAEP enc 키)에서도(실측 2026-12-18). Java 자매 `KidMissingTest` 동형.
 */
class KidMissingTest {
    private val key: RSAKey =
        RSAKeyGenerator(2048)
            .keyID("k1")
            .keyUse(KeyUse.SIGNATURE)
            .algorithm(JWSAlgorithm.RS256)
            .generate()

    private fun claims(
        iss: String,
        typ: String,
    ): JWTClaimsSet =
        JWTClaimsSet
            .Builder()
            .claim("typ", typ)
            .claim("azp", "app")
            .issuer(iss)
            .audience("app")
            .subject("u")
            .expirationTime(Date(System.currentTimeMillis() + 60_000))
            .build()

    private fun signed(
        header: JWSHeader,
        claims: JWTClaimsSet,
    ): String = SignedJWT(header, claims).apply { sign(RSASSASigner(key)) }.serialize()

    private fun withRealm(block: suspend (AuthClient, String, AtomicInteger) -> Unit): Unit =
        runBlocking {
            val enc =
                RSAKeyGenerator(2048)
                    .keyID("enc1")
                    .keyUse(KeyUse.ENCRYPTION)
                    .algorithm(JWEAlgorithm.RSA_OAEP_256)
                    .generate()
            val body = JWKSet(listOf(key.toPublicJWK(), enc.toPublicJWK())).toString().toByteArray(Charsets.UTF_8)
            val hits = AtomicInteger()
            val server =
                com.sun.net.httpserver.HttpServer
                    .create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/realms/r/protocol/openid-connect/certs") { ex ->
                hits.incrementAndGet()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.start()
            try {
                val cfg = KeycloakConfig(serverUrl = "http://127.0.0.1:${server.address.port}", realm = "r", clientId = "app")
                AuthClient(cfg).use { auth -> block(auth, OidcEndpoints.forRealm(cfg).issuer, hits) }
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun `kid missing is refused on both paths before any JWKS request`(): Unit =
        withRealm { auth, iss, hits ->
            val access = signed(JWSHeader.Builder(JWSAlgorithm.RS256).build(), claims(iss, "Bearer"))
            val idToken = signed(JWSHeader.Builder(JWSAlgorithm.RS256).build(), claims(iss, "ID"))
            assertEquals(
                "JWT validation failed: unknown kid",
                assertFailsWith<TokenValidationException> { auth.validate(access) }.message,
            )
            assertEquals(
                "JWT validation failed: unknown kid",
                assertFailsWith<TokenValidationException> { auth.validateIdToken(idToken) }.message,
            )
            assertEquals(0, hits.get())
        }

    /** 빈 kid 도 kid 가 없는 것이다 — 모르는 kid 로, JWKS 요청 없이. */
    @Test
    fun `kid missing empty kid is refused on both paths before any JWKS request`(): Unit =
        withRealm { auth, iss, hits ->
            val access = signed(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("").build(), claims(iss, "Bearer"))
            val idToken = signed(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("").build(), claims(iss, "ID"))
            assertTrue(Base64URL.from(access.split(".")[0]).decodeToString().contains("\"kid\":\"\""))
            assertEquals(
                "JWT validation failed: unknown kid",
                assertFailsWith<TokenValidationException> { auth.validate(access) }.message,
            )
            assertEquals(
                "JWT validation failed: unknown kid",
                assertFailsWith<TokenValidationException> { auth.validateIdToken(idToken) }.message,
            )
            assertEquals(0, hits.get())
        }

    /** Nimbus 는 문자열이 아닌 kid 로 머리를 만들지 않는다 — 손으로 서명한다(RS256 = SHA256withRSA). 머리를 읽을 때 거부된다. */
    @Test
    fun `kid missing non-string kid is refused before any JWKS request`(): Unit =
        withRealm { auth, iss, hits ->
            val input = "${Base64URL.encode("{\"alg\":\"RS256\",\"kid\":7}")}.${Base64URL.encode(claims(iss, "Bearer").toString())}"
            val rsa = Signature.getInstance("SHA256withRSA").apply { initSign(key.toPrivateKey()) }
            rsa.update(input.toByteArray(Charsets.US_ASCII))
            val token = "$input.${Base64URL.encode(rsa.sign())}"
            assertFailsWith<TokenValidationException> { auth.validate(token) }
            assertEquals(0, hits.get())
        }

    @Test
    fun `kid missing control the named key is accepted`(): Unit =
        withRealm { auth, iss, _ ->
            assertEquals(
                "u",
                auth.validate(signed(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(), claims(iss, "Bearer"))).subject,
            )
            assertEquals(
                "u",
                auth.validateIdToken(signed(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(), claims(iss, "ID"))).subject,
            )
        }
}
