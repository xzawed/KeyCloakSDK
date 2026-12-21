package io.github.xzawed.keycloak

import com.nimbusds.jose.JWSVerifier
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.SignedJWT
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// private_key_jwt 시험 재료 — `scripts/test/gen-test-pkjwt.sh` 가 만든 src/test/resources/pkjwt 의 PEM. 개인 키의 표식 「TESTING KEY」 는
// 읽을 때 「PRIVATE KEY」 로 되돌린다(비밀 스캐너가 커밋된 시험 키를 신고하지 않게 — 생성 스크립트의 머리, MtlsFixtures 와 같다).
internal object PkjwtFixtures {
    const val ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"

    fun pem(name: String): String =
        String(
            PkjwtFixtures::class.java.getResourceAsStream("/pkjwt/$name.pem")!!.readAllBytes(),
            Charsets.US_ASCII,
        ).replace("TESTING KEY", "PRIVATE KEY")

    // PEM 본문의 가운데 한 조각 — 어떤 문자열 표현에도 나오면 안 되는 카나리아다.
    fun bodyFragment(name: String): String = pem(name).lines().filter { it.isNotBlank() && !it.startsWith("-----") }[2].substring(8, 40)

    fun verifier(publicName: String): JWSVerifier {
        val der =
            Base64.getMimeDecoder().decode(
                pem(publicName).replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", ""),
            )
        return if (publicName.startsWith("ec")) {
            ECDSAVerifier(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der)) as ECPublicKey)
        } else {
            RSASSAVerifier(KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der)) as RSAPublicKey)
        }
    }

    fun form(body: String): List<Pair<String, String>> =
        body.split('&').filter { it.isNotEmpty() }.map {
            URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)
        }

    /**
     * 클라이언트 단언 모양 — Authorization 없음 · client_secret 없음 · client_id 는 없거나 [clientId] 그대로 · 단언 두 필드가 **한 번씩**.
     * 돌려주는 것은 그 단언(서명 JWT).
     */
    fun assertAssertionShape(
        authorization: String?,
        body: String,
        clientId: String,
        where: String,
    ): SignedJWT {
        assertNull(authorization, "$where: Authorization 머리를 싣지 않는다")
        val fields = form(body)
        val names = fields.map { it.first }
        assertFalse("client_secret" in names, "$where: client_secret 이 없다 — $names")
        assertEquals(1, names.count { it == "client_assertion_type" }, "$where: client_assertion_type 한 번 — $names")
        assertEquals(1, names.count { it == "client_assertion" }, "$where: client_assertion 한 번 — $names")
        assertTrue(names.count { it == "client_id" } <= 1, "$where: client_id 는 많아야 한 번 — $names")
        fields.firstOrNull { it.first == "client_id" }?.let { assertEquals(clientId, it.second, "$where: client_id 는 설정값 그대로") }
        assertEquals(ASSERTION_TYPE, fields.single { it.first == "client_assertion_type" }.second)
        return SignedJWT.parse(fields.single { it.first == "client_assertion" }.second)
    }

    /** 단언의 머리 · 클레임 — alg · kid · 정확히 여섯 클레임 · aud 는 문자열 하나 · exp − iat = 60 · iat 는 지금 · 서명 검증. */
    fun assertAssertionClaims(
        jwt: SignedJWT,
        clientId: String,
        audience: String,
        algorithm: String = "RS256",
        keyId: String? = null,
        publicKey: String? = "rsa2048-pub",
    ) {
        assertEquals(algorithm, jwt.header.algorithm.name)
        assertEquals(keyId, jwt.header.keyID)
        val payload = jwt.payload.toJSONObject()
        assertEquals(setOf("iss", "sub", "aud", "jti", "iat", "exp"), payload.keys, "SDK 가 싣는 클레임은 정확히 여섯이다")
        assertEquals(clientId, payload["iss"])
        assertEquals(clientId, payload["sub"])
        assertEquals(audience, payload["aud"], "aud 는 배열이 아니라 issuer 문자열 하나다")
        val iat = (payload["iat"] as Number).toLong()
        val exp = (payload["exp"] as Number).toLong()
        assertEquals(60L, exp - iat)
        assertTrue(abs(iat - Instant.now().epochSecond) <= 5, "iat 는 지금이다 — $iat")
        assertTrue((payload["jti"] as String).isNotEmpty())
        if (publicKey != null) assertTrue(jwt.verify(verifier(publicKey)), "짝 공개 키로 서명이 검증된다")
        assertNotNull(jwt.signature)
    }
}
