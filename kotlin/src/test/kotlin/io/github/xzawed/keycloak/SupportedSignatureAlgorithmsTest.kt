package io.github.xzawed.keycloak

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSSigner
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.OctetKeyPair
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * [SUPPORTED_SIGNATURE_ALGORITHMS] 가 무엇이고 왜 그런가 — Nimbus 의 Family.RSA ∪ Family.EC − ES256K 이고(Java core 의
 * `KeycloakConfig.SUPPORTED_SIGNATURE_ALGORITHMS` 와 같은 목록), 각 이름은 진짜 토큰을 검증하며, 뺀 EdDSA 는 검증되지 않는다.
 * Nimbus 가 OKP 키를 고르기 시작하면 「뺀 것」 칸이 빨개진다 — 그때 목록을 넓힌다.
 */
internal class SupportedSignatureAlgorithmsTest {
    private val iss = "https://kc.example.com/realms/r"

    private fun claims() =
        JWTClaimsSet
            .Builder()
            .claim("typ", "Bearer")
            .issuer(iss)
            .audience("app")
            .subject("user-1")
            .expirationTime(Date(System.currentTimeMillis() + 60_000))
            .build()

    private fun config(vararg algs: String) =
        KeycloakConfig(serverUrl = "https://kc.example.com", realm = "r", clientId = "app", signatureAlgorithms = algs.toList())

    @Test
    fun `unsupported signature algorithm - the list is RSA and EC without ES256K, the same as Java's`() {
        assertEquals(
            listOf("RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "ES512"),
            SUPPORTED_SIGNATURE_ALGORITHMS,
        )
    }

    @Test
    fun `unsupported signature algorithm - every listed value verifies a real token`(): Unit =
        runBlocking {
            for (name in SUPPORTED_SIGNATURE_ALGORITHMS) {
                val alg = JWSAlgorithm.parse(name)
                val (pub: JWK, signer: JWSSigner) =
                    if (alg in JWSAlgorithm.Family.RSA) {
                        val k = RSAKeyGenerator(2048).keyID("k1").generate()
                        k.toPublicJWK() to RSASSASigner(k)
                    } else {
                        val k = ECKeyGenerator(Curve.forJWSAlgorithm(alg).first()).keyID("k1").generate()
                        k.toPublicJWK() to ECDSASigner(k)
                    }
                val jwt = SignedJWT(JWSHeader.Builder(alg).keyID("k1").build(), claims()).also { it.sign(signer) }
                val allowed = config(name).signatureAlgorithms.map { JWSAlgorithm.parse(it) }.toSet()
                val v = JwtValidator.withStaticJwks(JWKSet(pub), iss, "app", allowed)
                assertEquals("user-1", v.validate(jwt.serialize()).subject, name)
            }
        }

    /** 뺀 것 — JDK 의 Ed25519 로 손수 서명한 진짜 토큰도 키를 고르지 못해 거부된다(Nimbus 는 OKP 키를 java 키로 바꾸지 못한다). */
    @ParameterizedTest
    @ValueSource(strings = ["EdDSA", "Ed25519"])
    fun `unsupported signature algorithm - OKP is not verifiable`(name: String): Unit =
        runBlocking {
            val alg = JWSAlgorithm.parse(name)
            val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            val spki = kp.public.encoded
            val pub = OctetKeyPair.Builder(Curve.Ed25519, Base64URL.encode(spki.copyOfRange(spki.size - 32, spki.size))).keyID("k1").build()
            val input = "${JWSHeader.Builder(alg).keyID("k1").build().toBase64URL()}.${Base64URL.encode(claims().toString())}"
            val sig = Signature.getInstance("Ed25519").apply { initSign(kp.private) }
            sig.update(input.toByteArray(Charsets.US_ASCII))
            val token = "$input.${Base64URL.encode(sig.sign())}"
            val v = JwtValidator.withStaticJwks(JWKSet(pub), iss, "app", setOf(alg))
            val e = assertFailsWith<TokenValidationException> { v.validate(token) }
            assertEquals("JWT validation failed: unknown kid", e.message)
        }

    /** 폐기된 공개 입구 forRealm(allowedAlgs) 도 설정과 같은 목록 · 같은 문구로 거부한다. */
    @ParameterizedTest
    @ValueSource(strings = ["rs256", "none", "HS256", "RS265", "EdDSA", "ES256K"])
    @Suppress("DEPRECATION")
    fun `unsupported signature algorithm - the deprecated forRealm refuses the same names`(name: String) {
        val cfg = config("RS256")
        val e =
            assertFailsWith<KeycloakConfigException> {
                JwtValidator.forRealm(OidcEndpoints.forRealm(cfg), cfg, "app", linkedSetOf(JWSAlgorithm.RS256, JWSAlgorithm.parse(name)))
            }
        assertEquals("unsupported signature algorithm: $name", e.message)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `unsupported signature algorithm - the deprecated forRealm takes the list and refuses an empty set as config does`() {
        val cfg = config("RS256")
        val endpoints = OidcEndpoints.forRealm(cfg)
        JwtValidator.forRealm(endpoints, cfg, "app", SUPPORTED_SIGNATURE_ALGORITHMS.map { JWSAlgorithm.parse(it) }.toSet())
        val e = assertFailsWith<KeycloakConfigException> { JwtValidator.forRealm(endpoints, cfg, "app", emptySet()) }
        assertEquals("signatureAlgorithms must be non-empty", e.message)
    }
}
