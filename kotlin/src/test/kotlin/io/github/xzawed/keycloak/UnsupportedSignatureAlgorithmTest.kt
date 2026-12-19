package io.github.xzawed.keycloak

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * 설정이 서명 알고리즘 이름을 받을 때 검증기가 공개 JWK 로 실제 검증하는 집합 밖의 이름을 거부한다(등록부
 * signature-algorithms-unchecked-at-config · Java `UnsupportedSignatureAlgorithmTest` 동형). 고치기 전에는 소문자 `rs256` ·
 * `none` · `HS256` · 오타 `RS265` · `EdDSA` 가 설정과 `forRealm` 을 지나고, 그 뒤 모든 토큰이 「algorithm not allowed」 로
 * 거부됐다(실측). 집합이 Nimbus 에서 어떻게 나오는지는 `SupportedSignatureAlgorithmsTest` 가 잰다.
 */
internal class UnsupportedSignatureAlgorithmTest {
    private fun config(algs: List<String>) =
        KeycloakConfig(serverUrl = "https://kc.example.com", realm = "r", clientId = "app", signatureAlgorithms = algs)

    @ParameterizedTest
    @ValueSource(
        strings = [
            "rs256", "none", "None", "HS256", "HS384", "HS512", "RS265", "EdDSA", "Ed25519", "Ed448", "ES256K", "", " RS256",
            "RS256 ",
        ],
    )
    fun `unsupported signature algorithm is refused at construction`(name: String) {
        val e = assertFailsWith<KeycloakConfigException> { config(listOf(name)) }
        assertEquals("unsupported signature algorithm: $name", e.message)
    }

    @Test
    fun `unsupported signature algorithm - the first offender in list order is named`() {
        val e = assertFailsWith<KeycloakConfigException> { config(listOf("RS256", "none", "HS256")) }
        assertEquals("unsupported signature algorithm: none", e.message)
    }

    @Test
    fun `unsupported signature algorithm - an empty list keeps its own message`() {
        val e = assertFailsWith<KeycloakConfigException> { config(emptyList()) }
        assertEquals("signatureAlgorithms must be non-empty", e.message)
    }

    @Test
    fun `unsupported signature algorithm - every verifiable value is accepted`() {
        val all = listOf("RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "ES512")
        for (name in all) assertEquals(listOf(name), config(listOf(name)).signatureAlgorithms, name)
        assertEquals(all, config(all).signatureAlgorithms)
    }
}
