package io.github.xzawed.keycloak

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import kotlinx.coroutines.test.runTest
import java.security.Signature
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * realm 키로 **제대로 서명된** 토큰의 모양(등록부 jwt-signed-token-divergences) — `crit` 머리는 무엇을 부르든 거부하고
 * (RFC 7515 §4.1.11), `exp` 는 유한한 JSON 수, `iss` 는 문자열, 페이로드는 객체다.
 */
internal class JwtShapeTest {
    private val issuer = "https://kc.example.com/realms/r"
    private val plain = """{"alg":"RS256","kid":"k1"}"""
    private val key: RSAKey = RSAKeyGenerator(2048).keyID("k1").generate()

    private fun future() = (Instant.now().epochSecond + 300).toString()

    private fun body(
        iss: String = "\"$issuer\"",
        exp: String = future(),
    ) = """{"iss":$iss,"aud":"app","sub":"u","typ":"Bearer","exp":$exp}"""

    private suspend fun validate(
        header: String,
        payload: String,
    ): ValidatedToken {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val input = b64.encodeToString(header.toByteArray()) + "." + b64.encodeToString(payload.toByteArray())
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initSign(key.toPrivateKey())
        signature.update(input.toByteArray())
        return JwtValidator
            .withStaticJwks(JWKSet(key.toPublicJWK()), issuer, "app", setOf(JWSAlgorithm.RS256), Duration.ofSeconds(30))
            .validate(input + "." + b64.encodeToString(signature.sign()))
    }

    @Test
    fun `control — a token with a numeric exp is accepted`() =
        runTest {
            for (exp in listOf(future(), future() + ".5")) assertEquals("u", validate(plain, body(exp = exp)).subject)
        }

    @Test
    fun `a signed token of another shape is refused`() =
        runTest {
            val tokens =
                listOf("""["exp"]""", """["b64"]""", """["b64"],"b64":true""", """["b64"],"b64":false""", "[]", """["x\r\nforged"]""")
                    .map { """{"alg":"RS256","kid":"k1","crit":$it}""" to body() } +
                    listOf("1e400", "-1e400", "\"9999999999\"", "true", "[9999999999]").map { plain to body(exp = it) } +
                    listOf(plain to body(iss = "[\"$issuer\"]")) +
                    listOf("7", "\"text\"", "null", "[]").map { plain to it }
            for ((header, payload) in tokens) {
                val error = runCatching { validate(header, payload) }.exceptionOrNull()
                assertIs<TokenValidationException>(error, "$header $payload")
            }
        }
}
