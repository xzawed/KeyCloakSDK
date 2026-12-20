package io.github.xzawed.keycloak

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.OctetSequenceKey
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.PlainJWT
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.test.runTest
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// JwtValidator 공격 프로브 스위트 — Java `JwtValidatorTest`(keycloak-sdk-auth)와 동형 + 브리프가 요구하는
// 전 프로브(미지 kid·malformed·exp 없음·만료·iss 불일치·클록스큐 경계)를 추가로 포함한다. 정적 JWKS만
// 사용(withStaticJwks) — 네트워크 없이 alg/서명/클레임 하드닝만 검증한다.
internal class JwtValidatorTest {
    private val issuer = "https://kc.example.com/realms/r"
    private val audience = "app"

    // Keycloak 서버 베이스 URL(realm 경로 제외) — KeycloakConfig 조립에만 쓴다.
    private val serverUrl = "https://kc.example.com"

    // clientId("app")가 아닌 리소스 서버 audience — expectedAudience 재정의 경로를 exercise한다.
    private val apiAudience = "my-api"

    private fun rsaKey(kid: String = "k1"): RSAKey = RSAKeyGenerator(2048).keyID(kid).generate()

    private fun claims(
        iss: String = issuer,
        aud: List<String> = listOf(audience),
        expiresInMillis: Long? = 60_000,
        subject: String = "user-1",
        notBeforeInMillis: Long? = null,
        issuedAtMillis: Long? = null,
    ): JWTClaimsSet {
        val builder =
            JWTClaimsSet
                .Builder()
                // 액세스 토큰 모양 — typ "Bearer"(액세스 검증기는 Bearer · DPoP 만 받는다 · id_token 시험은 [typedId] 가 "ID" 로 바꾼다).
                .claim("typ", "Bearer")
                .issuer(iss)
                .audience(aud)
                .subject(subject)
        if (expiresInMillis != null) {
            builder.expirationTime(Date(System.currentTimeMillis() + expiresInMillis))
        }
        if (issuedAtMillis != null) {
            builder.issueTime(Date(issuedAtMillis))
        }
        if (notBeforeInMillis != null) {
            builder.notBeforeTime(Date(System.currentTimeMillis() + notBeforeInMillis))
        }
        return builder.build()
    }

    // Keycloak 의 id_token 종류(typ "ID")를 더한 클레임 — id_token 검증기(withAudience)에 주는 토큰용.
    private fun typedId(claimsSet: JWTClaimsSet): JWTClaimsSet = JWTClaimsSet.Builder(claimsSet).claim("typ", "ID").build()

    private fun signedRs256(
        key: RSAKey,
        claimsSet: JWTClaimsSet,
        kid: String = key.keyID,
    ): String {
        val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid).build()
        val jwt = SignedJWT(header, claimsSet)
        jwt.sign(RSASSASigner(key))
        return jwt.serialize()
    }

    private fun signed(
        key: RSAKey,
        alg: JWSAlgorithm,
        claimsSet: JWTClaimsSet,
    ): String {
        val jwt = SignedJWT(JWSHeader.Builder(alg).keyID(key.keyID).build(), claimsSet)
        jwt.sign(RSASSASigner(key))
        return jwt.serialize()
    }

    @Test
    fun `valid RS256 token validates and exposes claims`() =
        runTest {
            val key = rsaKey()
            val token = signedRs256(key, claims())
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)

            val result = validator.validate(token)

            assertEquals(issuer, result.issuer)
            assertEquals("user-1", result.subject)
            assertTrue(result.audience.contains(audience))
        }

    // sub 없는 토큰도 통과하고 subject 는 null 이다 — 부재 표현은 언어마다 갈린다(통일은 cross-language-surface-divergence).
    @Test
    fun `sub absent token validates with a null subject`() =
        runTest {
            val key = rsaKey()
            val token = signedRs256(key, JWTClaimsSet.Builder(claims()).subject(null).build())
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)

            val result = validator.validate(token)

            assertTrue("sub" !in result.claims)
            assertEquals(null, result.subject)
        }

    // ⚠️ **`iat`이 있는 토큰이 한 번도 검증된 적이 없었다.** 실제 Keycloak 토큰에는 `iat`이 늘
    // 붙지만, 이 파일의 `claims()` 헬퍼가 `issueTime`을 한 번도 세팅하지 않아 `validatedTokenFrom`
    // 의 `issueTime?.toInstant()` 는 **null 쪽만** 밟히고 있었다(실측: kover `jwt.kt:136` mb=1 cb=1).
    // 즉 "iat을 그대로 노출한다"는 계약이 미검증이었다 — 이 분기가 조용히 뒤집혀도 아무도 못 잡는다.
    @Test
    fun `iat is exposed as issuedAt when the token carries one`() =
        runTest {
            val key = rsaKey()
            // 초 단위로 자르는 이유: JWT `iat`은 NumericDate(초)라 밀리초가 보존되지 않는다.
            val iat = Instant.now().minusSeconds(120).truncatedTo(ChronoUnit.SECONDS)
            val token = signedRs256(key, claims(issuedAtMillis = iat.toEpochMilli()))
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)

            val result = validator.validate(token)

            assertEquals(iat, result.issuedAt)
        }

    @Test
    fun `alg-none token is rejected`() =
        runTest {
            val validator = JwtValidator.withStaticJwks(JWKSet(), issuer, audience)
            // 헤더 {"alg":"none"} — base64url(header) + "." + base64url(payload) + "."
            val noneJwt = "eyJhbGciOiJub25lIn0.eyJpc3MiOiJpc3MifQ."

            assertFailsWith<TokenValidationException> { validator.validate(noneJwt) }
        }

    @Test
    fun `unsigned PlainJWT with otherwise-valid claims is rejected for being unsigned`() =
        runTest {
            // 실증 검증(non-vacuous): claim(issuer/audience/exp)은 모두 유효하게 만들어 서명 부재만이
            // 거부 사유임을 증명한다 — 이 토큰이 수락된다면 그 자체가 취약점이다.
            val validator = JwtValidator.withStaticJwks(JWKSet(), issuer, audience)
            val plain = PlainJWT(claims())

            assertFailsWith<TokenValidationException> { validator.validate(plain.serialize()) }
        }

    @Test
    fun `HS256-signed token is rejected when validator is pinned to RS256`() =
        runTest {
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)
            val header = JWSHeader.Builder(JWSAlgorithm.HS256).build()
            val jwt = SignedJWT(header, claims())
            jwt.sign(MACSigner("0123456789abcdef0123456789abcdef".toByteArray()))

            assertFailsWith<TokenValidationException> { validator.validate(jwt.serialize()) }
        }

    @Test
    fun `HS256-signed token is rejected by the alg pin alone, even with a matching HMAC key registered`() =
        runTest {
            // 위 프로브와 달리 JWKS에 HS256(kty=oct) 키를 kid까지 일치시켜 "정상적으로" 등록해,
            // Nimbus의 키타입 불일치(kty mismatch)가 아니라 allowedAlgs=RS256 고정 자체가 거부 사유임을
            // 격리해서 증명한다 — kty가 우연히 안 맞아서가 아니라 alg 핀이 실제로 일하고 있다는 회귀 방지.
            val secret = "0123456789abcdef0123456789abcdef".toByteArray()
            val hmacJwk =
                OctetSequenceKey
                    .Builder(secret)
                    .keyID("hmac-1")
                    .algorithm(JWSAlgorithm.HS256)
                    .build()
            val validator = JwtValidator.withStaticJwks(JWKSet(hmacJwk), issuer, audience)
            val header = JWSHeader.Builder(JWSAlgorithm.HS256).keyID("hmac-1").build()
            val jwt = SignedJWT(header, claims())
            jwt.sign(MACSigner(secret))

            assertFailsWith<TokenValidationException> { validator.validate(jwt.serialize()) }
        }

    @Test
    fun `RS-HS confusion — HS256 token signed with the RSA public key bytes is rejected`() =
        runTest {
            // 고전적 alg-confusion 공격: 공격자가 검증기가 신뢰하는 RSA 공개키(X.509 인코딩) 바이트를
            // 그대로 HMAC 비밀키로 재사용해 HS256으로 서명한다. claim은 모두 유효하지만 alg가 허용
            // 집합(RS256)에 없으므로 반드시 거부되어야 한다.
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)
            val secret = key.toRSAPublicKey().encoded
            val header = JWSHeader.Builder(JWSAlgorithm.HS256).build()
            val jwt = SignedJWT(header, claims())
            jwt.sign(MACSigner(secret))

            assertFailsWith<TokenValidationException> { validator.validate(jwt.serialize()) }
        }

    @Test
    fun `unknown kid is rejected`() =
        runTest {
            val signingKey = rsaKey("kid-attacker")
            val trustedKey = rsaKey("kid-trusted")
            val validator = JwtValidator.withStaticJwks(JWKSet(trustedKey.toPublicJWK()), issuer, audience)
            val token = signedRs256(signingKey, claims())

            assertFailsWith<TokenValidationException> { validator.validate(token) }
        }

    @Test
    fun `tampered payload under a trusted kid is rejected by signature verification`() =
        runTest {
            // 위 `unknown kid` 프로브는 키 SELECTION 단계에서 이미 실패해 서명검증 코드에 결코 도달하지
            // 못한다 — 그래서 RSASSA 서명검증 자체가 일하고 있다는 증거가 되지 못한다. 여기서는 신뢰된
            // kid로 유효하게 서명(키 선택 성공)한 뒤 payload 세그먼트만 재인코딩해 원본 서명과 불일치시킨다.
            // 서명이 실제로 페이로드를 바인딩하고 있다면 이 변조 토큰은 반드시 거부되어야 한다.
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)
            val token = signedRs256(key, claims(subject = "user-1"))
            val parts = token.split(".")
            check(parts.size == 3) { "expected header.payload.signature, got ${parts.size} segments" }
            val decoder = Base64.getUrlDecoder()
            val encoder = Base64.getUrlEncoder().withoutPadding()
            val tamperedPayload = String(decoder.decode(parts[1]), Charsets.UTF_8).replace("user-1", "user-2")
            val tamperedToken = "${parts[0]}.${encoder.encodeToString(tamperedPayload.toByteArray(Charsets.UTF_8))}.${parts[2]}"

            assertFailsWith<TokenValidationException> { validator.validate(tamperedToken) }
        }

    @Test
    fun `malformed token is rejected`() =
        runTest {
            val validator = JwtValidator.withStaticJwks(JWKSet(), issuer, audience)

            assertFailsWith<TokenValidationException> { validator.validate("not-a-jwt-at-all") }
        }

    @Test
    fun `missing exp claim is rejected`() =
        runTest {
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)
            val token = signedRs256(key, claims(expiresInMillis = null))

            assertFailsWith<TokenValidationException> { validator.validate(token) }
        }

    @Test
    fun `expired token beyond clock skew is rejected`() =
        runTest {
            val key = rsaKey()
            val validator =
                JwtValidator.withStaticJwks(
                    JWKSet(key.toPublicJWK()),
                    issuer,
                    audience,
                    skew = Duration.ofSeconds(30),
                )
            val token = signedRs256(key, claims(expiresInMillis = -120_000))

            assertFailsWith<TokenValidationException> { validator.validate(token) }
        }

    @Test
    fun `wrong issuer is rejected`() =
        runTest {
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)
            val token = signedRs256(key, claims(iss = "https://attacker.example.com/realms/evil"))

            assertFailsWith<TokenValidationException> { validator.validate(token) }
        }

    @Test
    fun `audience not containing expected is rejected`() =
        runTest {
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)
            val token = signedRs256(key, claims(aud = listOf("someone-else")))

            assertFailsWith<TokenValidationException> { validator.validate(token) }
        }

    @Test
    fun `multi-valued audience containing expected is accepted`() =
        runTest {
            // 회귀: 실 Keycloak client-credentials 토큰은 aud가 다중값이다(예: ["app","realm-management"]).
            // exactMatchClaims에 issuer만 두는 설계가 지켜지지 않으면 이 정상 토큰이 오탐 거부된다.
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)
            val token = signedRs256(key, claims(aud = listOf(audience, "realm-management")))

            val result = validator.validate(token)

            assertTrue(result.audience.containsAll(listOf(audience, "realm-management")))
        }

    @Test
    fun `expectedAudience unset falls back to clientId and a token carrying it is accepted`() =
        runTest {
            // 기본 경로: config.expectedAudience 미설정 → 기대 audience는 clientId(기존 동작과 동일).
            val config = KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = audience)
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, config.expectedAudience)
            val token = signedRs256(key, claims(aud = listOf(audience)))

            assertEquals(issuer, validator.validate(token).issuer)
        }

    @Test
    fun `expectedAudience unset still rejects a token whose aud lacks the clientId`() =
        runTest {
            val config = KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = audience)
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, config.expectedAudience)
            val token = signedRs256(key, claims(aud = listOf(apiAudience)))

            assertFailsWith<TokenValidationException> { validator.validate(token) }
        }

    @Test
    fun `expectedAudience set accepts a token carrying that audience instead of the clientId`() =
        runTest {
            // 기본 realm(audience 매퍼 없음)·리소스 서버 사례: aud가 client id가 아니라 API 이름이다.
            val config =
                KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = audience, expectedAudience = apiAudience)
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, config.expectedAudience)
            val token = signedRs256(key, claims(aud = listOf(apiAudience)))

            assertTrue(validator.validate(token).audience.contains(apiAudience))
        }

    @Test
    fun `expectedAudience set rejects a token carrying only the clientId`() =
        runTest {
            // 재정의가 실제로 기대값을 바꾼다는 증거 — 이 프로브가 없으면 clientId fallback 회귀를 못 잡는다.
            val config =
                KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = audience, expectedAudience = apiAudience)
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, config.expectedAudience)
            val token = signedRs256(key, claims(aud = listOf(audience)))

            assertFailsWith<TokenValidationException> { validator.validate(token) }
        }

    @Test
    fun `expectedAudience empty means unset and validate expects the clientId`() =
        runTest {
            // 정확히 "" 는 미설정과 같다 — 전에는 "" 를 그대로 기대해 모든 정상 토큰이 거부됐다. 대조군: aud 에 clientId 가
            // 없는 토큰은 여전히 거부된다. 운영 경로는 AuthClient 의 forRealm(…, config.expectedAudience) 다.
            val config = KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = audience, expectedAudience = "")
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, config.expectedAudience)

            val accepted = validator.validate(signedRs256(key, claims(aud = listOf(audience, "realm-management"))))
            assertTrue(accepted.audience.contains(audience))
            assertFailsWith<TokenValidationException> { validator.validate(signedRs256(key, claims(aud = listOf(apiAudience)))) }
        }

    // ── withAudience — id_token 검증(`AuthClient.validateIdToken` · 코드 교환, OIDC Core §3.1.3.7: aud 는 client id)이 쓰는 파생
    // 검증기 ── 바뀌는 것은 기대 audience 와 종류뿐이다. iss · alg 핀 · skew 는 원본 것을 그대로 쓰고, 원본은 그대로 남는다.
    // (JWKS 저장소를 공유하는지는 요청 수로만 보인다 — `IdTokenAudienceJwksTest`.) 파생에 주는 토큰은 Keycloak 의 id_token 처럼
    // typ "ID" 를 싣는다([typedId] — 그 검증기는 그 밖의 typ 을 거부한다): 그래야 아래 거부가 저마다의 검사 것이다.
    @Test
    fun `withAudience checks the new audience and leaves the original validator as it was`() =
        runTest {
            val key = rsaKey()
            val access = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, apiAudience)
            val idToken = access.withAudience(audience)

            assertEquals(listOf(audience), idToken.validate(signedRs256(key, typedId(claims(aud = listOf(audience))))).audience)
            val notForTheClient =
                assertFailsWith<TokenValidationException> { idToken.validate(signedRs256(key, typedId(claims(aud = listOf(apiAudience))))) }
            assertEquals("JWT validation failed: audience mismatch", notForTheClient.message, "aud 검사의 거부다(종류 검사보다 앞)")
            assertEquals(listOf(apiAudience), access.validate(signedRs256(key, claims(aud = listOf(apiAudience)))).audience)
            assertFailsWith<TokenValidationException> { access.validate(signedRs256(key, claims(aud = listOf(audience)))) }
        }

    // 원본을 기본값이 아닌 skew(120초)와 alg 집합으로 만든다 — 파생이 기본값으로 되돌아가면 여기서 갈린다.
    @Test
    fun `withAudience keeps the issuer, the algorithm pin and the clock skew`() =
        runTest {
            val key = rsaKey()
            val jwks = JWKSet(key.toPublicJWK())
            val pinned =
                JwtValidator.withStaticJwks(jwks, issuer, apiAudience, skew = Duration.ofSeconds(120)).withAudience(audience)
            // 같은 RSA 키의 RS384 — 키는 맞고 alg 만 RS256 핀 밖이다.
            val rs384 = signed(key, JWSAlgorithm.RS384, typedId(claims()))

            assertFailsWith<TokenValidationException>("iss") {
                pinned.validate(signedRs256(key, typedId(claims(iss = "https://attacker.example.com/realms/evil"))))
            }
            assertFailsWith<TokenValidationException>("alg pin") { pinned.validate(rs384) }
            assertEquals(issuer, pinned.validate(signedRs256(key, typedId(claims(expiresInMillis = -90_000)))).issuer, "skew kept")
            assertFailsWith<TokenValidationException>("skew kept") {
                pinned.validate(signedRs256(key, typedId(claims(expiresInMillis = -200_000))))
            }
            assertFailsWith<TokenValidationException>("exp required") {
                pinned.validate(signedRs256(key, typedId(claims(expiresInMillis = null))))
            }
            // 대조군: 원본이 RS384 를 허용하면 파생도 받는다 — 위 거부가 핀 때문이고, 파생이 원본의 집합을 쓴다는 증거다.
            val widened =
                JwtValidator
                    .withStaticJwks(jwks, issuer, apiAudience, allowedAlgs = setOf(JWSAlgorithm.RS256, JWSAlgorithm.RS384))
                    .withAudience(audience)
            assertEquals(issuer, widened.validate(rs384).issuer)
        }

    @Test
    fun `token expired by less than clock skew is accepted`() =
        runTest {
            val key = rsaKey()
            val validator =
                JwtValidator.withStaticJwks(
                    JWKSet(key.toPublicJWK()),
                    issuer,
                    audience,
                    skew = Duration.ofSeconds(30),
                )
            val token = signedRs256(key, claims(expiresInMillis = -10_000))

            val result = validator.validate(token)

            assertEquals(issuer, result.issuer)
        }

    @Test
    fun `token expired by more than clock skew is rejected`() =
        runTest {
            val key = rsaKey()
            val validator =
                JwtValidator.withStaticJwks(
                    JWKSet(key.toPublicJWK()),
                    issuer,
                    audience,
                    skew = Duration.ofSeconds(30),
                )
            val token = signedRs256(key, claims(expiresInMillis = -50_000))

            assertFailsWith<TokenValidationException> { validator.validate(token) }
        }

    @Test
    fun `future nbf beyond clock skew is rejected`() =
        runTest {
            // Nimbus의 DefaultJWTClaimsVerifier는 nbf가 존재하면 기본적으로 강제한다(클록스큐 내는 허용).
            // 이 프로브는 그 동작을 명시적으로 회귀-고정한다: nbf가 스큐(30초)를 훌쩍 넘는 미래(2분 뒤)면
            // 거부되어야 한다.
            val key = rsaKey()
            val validator =
                JwtValidator.withStaticJwks(
                    JWKSet(key.toPublicJWK()),
                    issuer,
                    audience,
                    skew = Duration.ofSeconds(30),
                )
            val token = signedRs256(key, claims(notBeforeInMillis = 120_000))

            assertFailsWith<TokenValidationException> { validator.validate(token) }
        }

    @Test
    fun `forRealm builds a validator without performing network IO`() {
        // JWKSourceBuilder.build()는 지연 조회다 — forRealm() 자체는 네트워크를 타지 않는다(non-suspend
        // 팩토리인 이유). 첫 validate() 호출 시점에야 JWKS 블로킹 조회가 발생한다.
        val config = KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = "app")
        val endpoints = OidcEndpoints.forRealm(config)

        val validator = JwtValidator.forRealm(endpoints, config, audience)

        assertNotNull(validator)
    }

    @Test
    fun `forRealm wraps an invalid JWKS URI as TokenValidationException`() {
        val config = KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = "app")
        val badEndpoints =
            OidcEndpoints(
                issuer = issuer,
                token = "$issuer/protocol/openid-connect/token",
                authorization = "$issuer/protocol/openid-connect/auth",
                introspection = "$issuer/protocol/openid-connect/token/introspect",
                logout = "$issuer/protocol/openid-connect/logout",
                userinfo = "$issuer/protocol/openid-connect/userinfo",
                jwks = "no-such-protocol-handler://bad-host/certs",
            )

        assertFailsWith<TokenValidationException> { JwtValidator.forRealm(badEndpoints, config, audience) }
    }

    // 부정/실경로 테스트(PR6): 모든 다른 JWKS 테스트는 정적 withStaticJwks(ImmutableJWKSet)를 써
    // forRealm의 실제 JWKSourceBuilder 네트워크 조회가 전혀 검증되지 않았다. WireMock으로 /certs를
    // 서빙해 forRealm이 실제로 JWKS를 조회·서명검증하는 경로를 확인한다.
    @Test
    fun `forRealm fetches JWKS over the network and validates a token`() =
        runTest {
            val server = WireMockServer(wireMockConfig().dynamicPort())
            server.start()
            try {
                val key = rsaKey()
                server.stubFor(
                    get(urlPathEqualTo("/realms/r/protocol/openid-connect/certs"))
                        .willReturn(
                            aResponse()
                                .withHeader("Content-Type", "application/json")
                                .withBody(JWKSet(key.toPublicJWK()).toString()),
                        ),
                )
                val config = KeycloakConfig(serverUrl = server.baseUrl(), realm = "r", clientId = audience)
                val endpoints = OidcEndpoints.forRealm(config)
                val validator = JwtValidator.forRealm(endpoints, config, audience)
                val token = signedRs256(key, claims(iss = endpoints.issuer))

                val validated = validator.validate(token)

                assertEquals(endpoints.issuer, validated.issuer)
            } finally {
                server.stop()
            }
        }

    // 부정 테스트(PR6): 조회한 JWKS에 서명 키(kid)가 없으면(다른 키로 서명) 실 조회 경로에서도 거부.
    @Test
    fun `forRealm rejects a token whose signing key is absent from the fetched JWKS`() =
        runTest {
            val server = WireMockServer(wireMockConfig().dynamicPort())
            server.start()
            try {
                val servedKey = rsaKey("k1")
                val attackerKey = rsaKey("k1") // 같은 kid, 다른 키
                server.stubFor(
                    get(urlPathEqualTo("/realms/r/protocol/openid-connect/certs"))
                        .willReturn(
                            aResponse()
                                .withHeader("Content-Type", "application/json")
                                .withBody(JWKSet(servedKey.toPublicJWK()).toString()),
                        ),
                )
                val config = KeycloakConfig(serverUrl = server.baseUrl(), realm = "r", clientId = audience)
                val endpoints = OidcEndpoints.forRealm(config)
                val validator = JwtValidator.forRealm(endpoints, config, audience)
                val forged = signedRs256(attackerKey, claims(iss = endpoints.issuer))

                assertFailsWith<TokenValidationException> { validator.validate(forged) }
            } finally {
                server.stop()
            }
        }

    // ── 릴리스 전 감사 후속: DoS-safe JWKS 재조회를 '설정값'이 아니라 '행동'으로 증명한다 ──
    // 기존 커버리지는 config 기본값(30초) 확인과 정적 JWKS 검증뿐이라, forRealm의 `.rateLimited(...)`를
    // 통째로 지워도 전부 통과했다. 여기서는 JWKS 조회 횟수를 직접 센다(Java 동형).
    @Test
    fun `jwks refetch is rate limited proven by hit count`() =
        runTest {
            val servedKey = rsaKey("served-kid")
            val server = WireMockServer(wireMockConfig().dynamicPort())
            server.start()
            try {
                server.stubFor(
                    get(urlPathEqualTo(JWKS_PATH))
                        .willReturn(
                            aResponse()
                                .withHeader("Content-Type", "application/json")
                                .withBody(JWKSet(servedKey.toPublicJWK()).toString()),
                        ),
                )
                val attempts = 8
                // ⚠️ 대조군이 없으면 이 테스트는 rate-limit이 사라져도 캐시 때문에 통과할 수 있다
                // (Node에서 실제로 겪은 함정 — `.claude/rules/node.md`). 간격 0인 검증기를 나란히 돌려
                // 히트가 유의미하게 늘어나는지까지 확인해야 rate-limit을 증명한 것이 된다.
                val limited = countJwksHits(server, Duration.ofMinutes(2), attempts, servedKey)
                val unlimited = countJwksHits(server, Duration.ZERO, attempts, servedKey)

                assertTrue(
                    limited < attempts,
                    "rate-limit이 걸리면 미해결 kid ${attempts}건이 JWKS를 ${attempts}번 때리지 " +
                        "않아야 한다 — 실제 $limited",
                )
                assertTrue(
                    unlimited > limited,
                    "대조군(간격 0)이 더 많이 조회해야 rate-limit을 실제로 증명한다 — " +
                        "limited=$limited unlimited=$unlimited",
                )
            } finally {
                server.stop()
            }
        }

    // jwksMinRefetch가 캐시 TTL(JWKS_MAX_AGE_SECONDS, 300초) 이상이면 SDK 설정 오류로 거부된다.
    // 고치기 전에는 Nimbus의 IllegalStateException이 forRealm에서 그대로 새어나와 공개 API에
    // 하위 라이브러리 예외가 노출됐다(§4 위반). Java SDK와 같은 경계에서 같은 계급으로 변환한다.
    @Test
    fun `jwksMinRefetch at or above cache ttl is rejected as config error`() {
        val config =
            KeycloakConfig(
                serverUrl = serverUrl,
                realm = "r",
                clientId = audience,
                jwksMinRefetch = Duration.ofMinutes(10),
            )
        val endpoints = OidcEndpoints.forRealm(config)

        val ex =
            assertFailsWith<KeycloakConfigException> {
                JwtValidator.forRealm(endpoints, config, audience)
            }
        assertTrue(
            ex.message!!.contains("jwksMinRefetch"),
            "진단 메시지는 어떤 설정이 문제인지 말해야 한다: ${ex.message}",
        )
    }

    // 위조(미해결) kid 토큰을 연속 주입하고 그동안 JWKS 엔드포인트가 몇 번 조회됐는지 센다.
    private suspend fun countJwksHits(
        server: WireMockServer,
        minRefetch: Duration,
        attempts: Int,
        signingKey: RSAKey,
    ): Int {
        val config =
            KeycloakConfig(
                serverUrl = server.baseUrl(),
                realm = "r",
                clientId = audience,
                jwksMinRefetch = minRefetch,
            )
        val endpoints = OidcEndpoints.forRealm(config)
        val validator = JwtValidator.forRealm(endpoints, config, audience)
        server.resetRequests()
        repeat(attempts) { i ->
            val forged =
                signedRs256(signingKey, claims(iss = endpoints.issuer), kid = "forged-$i")
            assertFailsWith<TokenValidationException> { validator.validate(forged) }
        }
        return server.findAll(getRequestedFor(urlPathEqualTo(JWKS_PATH))).size
    }

    // ⚠️ `withStaticJwks` 의 `skew` 기본값은 `config.clockSkew` 의 **세 번째 사본**이다. 위 경계
    // 테스트들은 전부 `skew = Duration.ofSeconds(30)` 을 **넘겨서** 재므로 기본값을 하나도 안 본다 —
    // 그 기본값이 300 이 돼도 이 파일은 전부 초록이다(실측 2026-09-08). 여기서만 인자를 생략한다.
    //
    // ⚠️ **`30` 을 다시 적지 않는다** — `KeycloakConfig` 를 인자 없이 만들어 파생한다. Nimbus 는
    // skew 를 **정수 초**로 저장하므로 경계는 초 단위로 잡는다.
    @Test
    fun `withStaticJwks default skew equals KeycloakConfig clockSkew`() =
        runTest {
            val skew = KeycloakConfig(serverUrl = "http://kc.example", realm = "r", clientId = "c").clockSkew
            val key = rsaKey()
            // skew 를 **생략**한다 — 그것이 이 테스트의 요점이다.
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)

            // 기본값이 **작아지면** 잡는다 — skew 의 절반만큼 지난 토큰은 통과해야 한다.
            val within = signedRs256(key, claims(expiresInMillis = -(skew.toMillis() / 2)))
            assertEquals(
                issuer,
                validator.validate(within).issuer,
                "기본 skew 가 config.clockSkew($skew) 보다 작다 — 정상 토큰이 거부된다",
            )

            // 기본값이 **커지면** 잡는다 — skew 를 20초 넘긴 토큰은 거부돼야 한다.
            val beyond = signedRs256(key, claims(expiresInMillis = -skew.plusSeconds(20).toMillis()))
            assertFailsWith<TokenValidationException>(
                "기본 skew 가 config.clockSkew($skew) 보다 크다 — 만료된 토큰이 통과한다",
            ) { validator.validate(beyond) }
        }

    // ── 받는 토큰의 길이 상한(JWT_MAX_BYTES) — 분해·디코드·JWKS 적재보다 먼저 거부한다 ──
    // Nimbus 는 서명을 보기 전에 헤더(JWTParser)와 클레임(DefaultJWTProcessor)을 JSON 으로 푼다. 상한은 그 앞이다.

    // T1 — 상한 + 1 의 쓰레기는 상한으로 거부된다. 메시지의 「exceeds」 가 순서의 증거다: 디코드가 먼저였다면 형식 오류로
    // 먼저 실패해 그 말이 없다. 진입점 셋(검증기 · AuthClient 파사드 · 코드 교환의 id_token 검증)을 모두 **콜드** 검증기로
    // 부르고 서버가 받은 요청을 센다 — 교환의 토큰 요청 하나뿐이고 JWKS 는 0 건이다.
    // ⚠️ 교환의 id_token 은 이제 검증기에 닿기 전에 토큰 응답에서 거부된다(묶음 s 계약 E1 — 코드 없는 인증 오류, 원인 없음;
    // 전에는 검증기의 TokenValidationException 이 원인이었다). 헤더만 온전한 상한 + 1 토큰을 그대로 싣는다(`IdTokenCapTest`
    // 가 쓰레기 · 다른 그랜트까지 덮는다).
    @Test
    fun `over-cap token is rejected before decoding on every entry point without a JWKS request`() =
        runTest {
            val server = WireMockServer(wireMockConfig().dynamicPort())
            server.start()
            try {
                val config = KeycloakConfig(serverUrl = server.baseUrl(), realm = "r", clientId = audience)
                val overCap = "a".repeat(JWT_MAX_BYTES - 1) + ".."
                assertEquals(JWT_MAX_BYTES + 1, overCap.length)
                val validator = JwtValidator.forRealm(OidcEndpoints.forRealm(config), config, audience)

                assertCapRejection(assertFailsWith<TokenValidationException> { validator.validate(overCap) })
                assertCapRejection(assertFailsWith<TokenValidationException> { AuthClient(config).validate(overCap) })

                val header = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"RS256","kid":"k1"}""".toByteArray())
                val idToken = "$header.${"a".repeat(JWT_MAX_BYTES - header.length - 5)}.c2ln"
                assertEquals(JWT_MAX_BYTES + 1, idToken.length)
                server.stubFor(
                    post(urlPathEqualTo(TOKEN_PATH)).willReturn(
                        aResponse()
                            .withHeader("Content-Type", "application/json")
                            .withBody("""{"access_token":"AT","token_type":"Bearer","expires_in":300,"id_token":"$idToken"}"""),
                    ),
                )
                val exchange =
                    assertFailsWith<KeycloakAuthException> {
                        AuthClient(config).exchangeCode("code", "v".repeat(43), "https://app.example.com/cb", expectedNonce = "n")
                    }
                assertTrue(
                    exchange.message!!.endsWith("token response id_token exceeds 256000 bytes"),
                    "E1 의 거부가 아니다: ${exchange.message}",
                )
                assertNull(exchange.cause, "E1 은 원인을 달지 않는다")

                assertEquals(0, server.findAll(getRequestedFor(urlPathEqualTo(JWKS_PATH))).size, "상한을 넘은 토큰이 JWKS 를 불렀다")
                assertEquals(1, server.allServeEvents.size, "요청은 교환의 토큰 요청 하나뿐이어야 한다")
            } finally {
                server.stop()
            }
        }

    // T2 — 상한과 같은 길이의 쓰레기는 상한이 아니라 디코더가 거부한다: 비교는 `>` 다(`>=` 가 아니다).
    @Test
    fun `token of exactly the cap is rejected by the decoder, not by the cap`() =
        runTest {
            val atCap = "a".repeat(JWT_MAX_BYTES - 2) + ".."
            assertEquals(JWT_MAX_BYTES, atCap.length)
            val validator = JwtValidator.withStaticJwks(JWKSet(), issuer, audience)

            val e = assertFailsWith<TokenValidationException> { validator.validate(atCap) }
            assertFalse(e.message!!.contains("exceeds"), "상한과 같은 길이를 상한이 거부했다: ${e.message}")
            assertNotNull(e.cause, "디코더의 거부가 원인으로 달려 있어야 한다")
        }

    // T3 — 정상 토큰은 상한까지 통과한다: 상한 바로 아래 [cap−8, cap] 와, Keycloak 26.6 이 기본 설정으로 받는 가장 긴
    // Bearer 의 길이(65,459 B) 둘 다. 서명된 토큰에 패딩 클레임을 넣어 길이를 맞춘다.
    @Test
    fun `genuine tokens up to the cap validate`() =
        runTest {
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)

            for (max in listOf(JWT_MAX_BYTES, 65_459)) {
                val token = paddedToken(key, max - 8, max)
                assertTrue(token.length in (max - 8)..max, "길이 ${token.length}")
                assertEquals(issuer, validator.validate(token).issuer, "길이 ${token.length} 의 정상 토큰")
            }
        }

    private fun assertCapRejection(e: TokenValidationException) {
        assertTrue(e.message!!.contains("exceeds 256000 bytes"), "상한의 거부가 아니다: ${e.message}")
    }

    // 서명된 정상 토큰을 패딩 클레임으로 [min, max] 길이에 맞춘다 — 패딩 한 글자는 토큰을 1–2 자 늘린다(base64url 3→4).
    private fun paddedToken(
        key: RSAKey,
        min: Int,
        max: Int,
    ): String {
        fun build(pad: Int) = signedRs256(key, JWTClaimsSet.Builder(claims()).claim("pad", "x".repeat(pad)).build())
        var pad = maxOf(0, (max - 4 - build(0).length) * 3 / 4)
        var token = build(pad)
        while (token.length > max) {
            token = build(--pad)
        }
        while (token.length < min) {
            token = build(++pad)
        }
        return token
    }

    // 경계 변환(등록부 boundary-exception-conversion-incomplete) — OidcEndpoints 는 공개 data class 라 소비자가 아무 문자열이나
    // jwks 로 줄 수 있다. URI 로 안 읽히거나(URISyntaxException) 절대가 아니면(IllegalArgumentException) 그 예외가 공개 API 로
    // 새면 안 된다(§4) — 잘못된 URL(MalformedURLException)과 같은 SDK 예외여야 한다.
    @Test
    fun `forRealm turns any unusable JWKS URI into the SDK exception`() {
        val config = KeycloakConfig(serverUrl = "http://localhost:8080", realm = "r", clientId = "app")
        for (jwks in listOf("http://kc/a b/certs", "relative/certs", "nope://kc/certs")) {
            val endpoints = OidcEndpoints.forRealm(config).copy(jwks = jwks)
            val e = assertFailsWith<TokenValidationException>(jwks) { JwtValidator.forRealm(endpoints, config, "app") }
            assertEquals("Invalid JWKS URI", e.message, jwks)
        }
    }

    // ── (A) 액세스 토큰 자리의 종류 — 페이로드의 typ 클레임 ──
    // Keycloak 은 typ 클레임에 토큰의 종류를 적는다(org.keycloak.util.TokenUtil, keycloak-client-common-synced 26.0.12):
    // 액세스 토큰은 Bearer · DPoP, 그 밖은 ID · Refresh · Offline · Logout · Serialized-ID. id_token 과 back-channel logout
    // 토큰도 같은 realm 키로 서명되고 iss · exp 가 맞으며, id_token 의 aud 는 client id 라 기본 설정(expectedAudience =
    // clientId)의 aud 검사까지 지난다. 그래서 validate() 는 허용 목록으로 본다 — Keycloak 의 자원 쪽 검사와 같다
    // (TokenVerifier.TokenTypeCheck 는 equalsIgnoreCase · 없으면 거부, DPoPUtil.withDPoPVerifier 는 Bearer · DPoP): typ 이 문자열이고
    // ASCII 대소문자를 무시해 Bearer 또는 DPoP 와 같을 때만 받는다(Keycloak 은 클라이언트 옵션 「use lower-case bearer type in token
    // responses」 아래 "bearer" 로 쓴다). 다섯은 지금의 메시지로, 그 밖은 상수 메시지로 거부한다(Java `JwtValidatorTest` 동형).

    // 다섯이 아닌 거부의 메시지 — 상수다. 토큰이 고른 typ 값은 싣지 않는다.
    private val notBearerOrDPoP = "not an access token (typ is not Bearer or DPoP)"

    // iss · aud · exp(1분 뒤)가 맞는 RS256 토큰 — extra 가 클레임을 더한다.
    private fun signedWith(
        key: RSAKey,
        aud: List<String> = listOf(audience),
        iss: String = issuer,
        extra: JWTClaimsSet.Builder.() -> Unit = {},
    ): String = signedRs256(key, JWTClaimsSet.Builder(claims(iss = iss, aud = aud)).apply(extra).build())

    @Test
    fun `validate refuses a Keycloak token that is not an access token`() =
        runTest {
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)

            for (typ in listOf("ID", "Refresh", "Offline", "Logout", "Serialized-ID")) {
                val refused = assertFailsWith<TokenValidationException>(typ) { validator.validate(signedWith(key) { claim("typ", typ) }) }
                // 메시지까지 본다 — 감싼 「JWT validation failed」가 아니라 이 거부이고, 어느 typ 인지 말한다.
                assertEquals("not an access token (typ \"$typ\")", refused.message, typ)
            }
        }

    // 액세스 토큰의 typ — Bearer · DPoP 를 ASCII 대소문자를 무시해 받는다(Keycloak 은 옵션에 따라 "bearer" 로 쓴다).
    @Test
    fun `validate accepts a token typed Bearer or DPoP, ignoring ASCII case`() =
        runTest {
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)

            for (typ in listOf("Bearer", "bearer", "BEARER", "DPoP", "dpop", "DPOP")) {
                assertEquals(typ, validator.validate(signedWith(key) { claim("typ", typ) }).claims["typ"], typ)
            }
        }

    // Bearer · DPoP 가 아닌 typ — 부재 · 다른 문자열(RFC 9068 at+jwt · 다섯의 다른 대소문자 · 공백 붙은 값 · 빈 문자열 · 임의의
    // 문자열) · 문자열이 아닌 값. 전부 같은 상수 메시지다 — 토큰이 고른 값을 싣지 않는다.
    @Test
    fun `validate refuses a token whose typ is not Bearer or DPoP`() =
        runTest {
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)
            val refused: List<Any?> =
                listOf(
                    null,
                    "at+jwt",
                    "hp-chosen-kind-7Qx",
                    "id",
                    "logout",
                    "Bearer ",
                    "",
                    1L,
                    true,
                    listOf("Bearer"),
                    mapOf("typ" to "Bearer"),
                )

            for (typ in refused) {
                // null 이면 typ 을 싣지 않는다(직렬화가 null 클레임을 뺀다) — 부재다.
                val token = signedWith(key) { claim("typ", typ) }
                // 전제: 토큰이 정말 그 값을 실었다(되읽은 값) — 아니면 이 경우는 아무것도 재지 않는다.
                assertEquals(typ, SignedJWT.parse(token).jwtClaimsSet.getClaim("typ"), "전제: typ=$typ")
                val e = assertFailsWith<TokenValidationException>("typ=$typ") { validator.validate(token) }
                assertEquals(notBearerOrDPoP, e.message, "typ=$typ")
            }
        }

    // JSON null 인 typ — 「있지만 문자열이 아닌」 값. 부재와 따로 친다(전제로 정말 "typ":null 을 실었는지 본다).
    @Test
    fun `validate refuses a token whose typ is JSON null`() =
        runTest {
            val key = rsaKey()
            val token =
                signedWith(key) {
                    serializeNullClaims(true)
                    claim("typ", null)
                }
            assertContains(SignedJWT.parse(token).payload.toString(), "\"typ\":null")

            val e =
                assertFailsWith<TokenValidationException> {
                    JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience).validate(token)
                }
            assertEquals(notBearerOrDPoP, e.message)
        }

    // 토큰이 고른 typ 은 메시지 어디에도 실리지 않는다 — 다섯(SDK 가 아는 상수)만 실린다.
    @Test
    fun `validate never echoes a token-chosen typ`() =
        runTest {
            val key = rsaKey()
            val canary = "hp-typ-canary-0123456789"
            val token = signedWith(key) { claim("typ", canary) }

            val e =
                assertFailsWith<TokenValidationException> {
                    JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience).validate(token)
                }
            assertFalse(canary in e.stackTraceToString(), e.toString())
        }

    // JARM 인가 응답(Keycloak AuthorizationResponseToken — OIDCRedirectUriBuilder 가 만든다): typ 이 없고 iss = realm · aud = client
    // id · exp 를 싣고 realm 키로 서명된다. response_mode=query.jwt 면 브라우저 URL 로 다닌다. 기본 기대 audience(= client id)의 aud
    // 검사까지 다 지나 — 종류만이 그것을 가른다.
    @Test
    fun `validate refuses a JARM authorization response`() =
        runTest {
            val key = rsaKey()
            val jarm =
                JWTClaimsSet
                    .Builder()
                    .issuer(issuer)
                    .audience(audience)
                    .expirationTime(Date(System.currentTimeMillis() + 60_000))
                    .claim("code", "auth-code-1")
                    .claim("state", "state-1")
                    .build()
            val token = signedRs256(key, jarm)
            assertEquals(null, SignedJWT.parse(token).jwtClaimsSet.getClaim("typ"), "전제: JARM 응답에는 typ 이 없다")

            val e =
                assertFailsWith<TokenValidationException> {
                    JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience).validate(token)
                }
            assertEquals(notBearerOrDPoP, e.message)
        }

    // typ 은 서명 · iss · aud · exp 가 통과한 **뒤에** 본다 — 검증 전 클레임으로 판정하지 않는다. typ="ID" 를 실은 위조 서명 ·
    // 다른 aud · 다른 iss 토큰은 typ 이 아니라 그 검사의 「JWT validation failed[: 종류]」로 거부된다.
    @Test
    fun `validate reads the typ claim only after the other checks pass`() =
        runTest {
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)
            val typedId: JWTClaimsSet.Builder.() -> Unit = { claim("typ", "ID") }
            val invalid =
                mapOf(
                    "forged signature" to (signedWith(rsaKey("k1"), extra = typedId) to "JWT validation failed"),
                    "another aud" to
                        (signedWith(key, aud = listOf("someone-else"), extra = typedId) to "JWT validation failed: audience mismatch"),
                    "another iss" to
                        (
                            signedWith(key, iss = "https://evil.example.com/realms/r", extra = typedId) to
                                "JWT validation failed: issuer mismatch"
                        ),
                )

            for ((case, tokenAndMessage) in invalid) {
                val (token, message) = tokenAndMessage
                val refused = assertFailsWith<TokenValidationException>(case) { validator.validate(token) }
                assertEquals(message, refused.message, case)
            }
        }

    // (B) 는 id_token 의 규칙이다 — 액세스 토큰의 azp 는 그 토큰을 요청한 클라이언트라 기대 audience 와 다른 것이 정상이다
    // (리소스 서버가 받는 토큰). validate() 는 azp 를 보지 않는다: 다중 aud 에 azp 가 없어도 · azp 가 다른 클라이언트여도 ·
    // 문자열이 아니어도 지금처럼 받는다.
    @Test
    fun `validate does not apply the id_token azp rule`() =
        runTest {
            val key = rsaKey()
            val validator = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)

            assertEquals(listOf(audience, "other"), validator.validate(signedWith(key, aud = listOf(audience, "other"))).audience)
            assertEquals("frontend", validator.validate(signedWith(key) { claim("azp", "frontend") }).claims["azp"])
            assertEquals(
                "frontend",
                validator.validate(signedWith(key, aud = listOf(audience, "other")) { claim("azp", "frontend") }).claims["azp"],
            )
            assertEquals(42L, validator.validate(signedWith(key, aud = listOf(audience, "other")) { claim("azp", 42L) }).claims["azp"])
        }

    // withAudience 가 주는 것은 id_token 검증기다(`AuthClient.validateIdToken` · 코드 교환). Keycloak 의 id_token 은 typ "ID" 라
    // (A) 허용 목록(Bearer · DPoP)을 걸지 않고, 대신 typ 허용 목록(정확히 "ID" — `AuthClientValidateIdTokenTest`)과 그다음 (B) azp
    // 규칙을 건다.
    // 같은 토큰을 원본(액세스 검증기, aud 가 같은 기본 설정)은 반대로 판정한다 — 둘을 가르는 것이 검증기의 종류이고, 파생이 원본을
    // 바꾸지 않는다(파생 뒤에도 원본은 typ "ID" 를 거부한다). (B) 는 aud 가 둘인데 azp 가 없는 토큰으로 본다: 원본은 액세스 토큰
    // 모양(typ "Bearer")을 받고, 파생은 id_token 모양(typ "ID")을 azp 로 거부한다 — 종류가 azp 보다 먼저라, 파생에 주는 것은 typ
    // "ID" 여야 azp 에 닿는다(Bearer 는 종류로 거부된다 — `AuthClientValidateIdTokenTest` 의 순서 시험).
    @Test
    fun `withAudience is the id_token validator - typ ID passes and the azp rule applies`() =
        runTest {
            val key = rsaKey()
            val access = JwtValidator.withStaticJwks(JWKSet(key.toPublicJWK()), issuer, audience)
            val id = access.withAudience(audience)
            val typedId =
                signedWith(key) {
                    claim("typ", "ID")
                    claim("azp", audience)
                }
            val twoAudiencesNoAzp = signedWith(key, aud = listOf(audience, "other")) { claim("typ", "Bearer") }
            val idTwoAudiencesNoAzp = signedWith(key, aud = listOf(audience, "other")) { claim("typ", "ID") }

            assertEquals("ID", id.validate(typedId).claims["typ"])
            assertEquals(
                "not an access token (typ \"ID\")",
                assertFailsWith<TokenValidationException> { access.validate(typedId) }.message,
            )

            assertEquals(listOf(audience, "other"), access.validate(twoAudiencesNoAzp).audience)
            val noAzp = assertFailsWith<TokenValidationException> { id.validate(idTwoAudiencesNoAzp) }
            assertTrue(noAzp.message!!.contains("azp"), noAzp.message)
        }

    private companion object {
        const val JWKS_PATH = "/realms/r/protocol/openid-connect/certs"
        const val TOKEN_PATH = "/realms/r/protocol/openid-connect/token"
    }
}
