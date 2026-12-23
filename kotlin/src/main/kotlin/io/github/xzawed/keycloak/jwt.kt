package io.github.xzawed.keycloak

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.jwk.source.RateLimitReachedException
import com.nimbusds.jose.proc.BadJOSEException
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier
import com.nimbusds.jose.proc.JOSEObjectTypeVerifier
import com.nimbusds.jose.proc.JWSKeySelector
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jose.proc.SimpleSecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.JWTParser
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.jwt.proc.BadJWTException
import com.nimbusds.jwt.proc.ConfigurableJWTProcessor
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import com.nimbusds.jwt.proc.JWTClaimsSetVerifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.net.MalformedURLException
import java.net.URI
import java.net.URISyntaxException
import java.security.Key
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// 받는 토큰의 길이 상한 — 넘으면 분해·base64/JSON 디코드·JWKS 적재보다 먼저 거부한다(아홉 언어가 함께 움직인다).
// Nimbus 는 서명을 보기 전에 헤더(JWTParser)와 클레임(DefaultJWTProcessor)을 JSON 으로 풀어, 위조 토큰이 거부되기 전에
// 입력 바이트당 최대 약 38 B 를 할당했다(2026-10-27 측정, 등록부 inbound-token-cap-divergent). 256000 은
// Microsoft.IdentityModel 의 DefaultMaximumTokenSizeInBytes 와 같고 Keycloak 26.6 이 기본 설정으로 받는 가장 긴
// Bearer(65,459 B)의 약 3.9 배라, 서버가 받는 토큰은 거부하지 않는다. Java 자매(`JwtValidator.JWT_MAX_BYTES`)와 같은 값이다.
// 단위는 String.length(UTF-16 단위)다 — 정상 JWT 는 ASCII 라 바이트 수와 같다.
internal const val JWT_MAX_BYTES: Int = 256_000

// JWKS 키 집합의 수명(초) — 아홉 언어가 함께 움직인다(등록부 jwks-cache-lifetime-divergent, 판정 2026-10-29). 이 나이에
// 닿은 집합은 콜드 캐시처럼 다시 가져오고, 그 조회가 실패하면 검증이 실패한다 — 낡은 집합으로 물러서지 않는다(outage
// tolerance 를 명시적으로 끈다). Nimbus 캐시 TTL 로 넣는다(remoteJwkSource). ⚠️ Nimbus 는 그 나이를 조회가 끝난 때가
// 아니라 그 조회를 부른 검증이 **시작한** 때부터(그만큼 짧다), monotonic 이 아니라 벽시계(System.currentTimeMillis)로
// 센다 — 시계를 뒤로 돌리면 그만큼 길어진다(JwksMaxAgeTest 머리 주석). Java 자매(`JwtValidator.JWKS_MAX_AGE_SECONDS`)와 같다.
internal const val JWKS_MAX_AGE_SECONDS: Int = 300

// 액세스 토큰의 typ 클레임 값 — org.keycloak.util.TokenUtil(keycloak-client-common-synced 26.0.12)의 TOKEN_TYPE_* 중 액세스
// 토큰의 둘이고, Keycloak 의 자원 쪽 검사가 받는 둘이다(DPoPUtil.withDPoPVerifier). 액세스 검증기의 validate() 는 이 허용 목록만
// 받는다(대소문자 무시 — Java 자매 `JwtValidator.ACCESS_TOKEN_TYPES`).
private val ACCESS_TOKEN_TYPES: List<String> = listOf("Bearer", "DPoP")

// 액세스 토큰이 아닌 Keycloak 토큰의 typ 클레임 값 — 같은 TOKEN_TYPE_* 중 나머지 다섯. 허용 목록 밖이라 거부되는 것 중 이 다섯과
// 정확히 같은 값만 그 값을 메시지에 싣는다(실리는 것은 이 다섯 상수뿐이다). Java 자매(`JwtValidator.NON_ACCESS_TOKEN_TYPES`)와
// 같은 집합이다.
private val NON_ACCESS_TOKEN_TYPES: Set<String> = setOf("ID", "Refresh", "Offline", "Logout", "Serialized-ID")

// id_token 의 typ — Keycloak 은 id_token 을 한 곳(TokenManager.AccessTokenResponseBuilder.generateIDToken)에서만 만들고 늘 이 값을
// 싣는다(실서버 통합 실측도 "ID"). id_token 검증기는 이것과 정확히 같은 문자열만 받는다(허용 목록 — Java 자매 `ID_TOKEN_TYPE`).
private const val ID_TOKEN_TYPE: String = "ID"

// 이 검증기가 공개 JWK 로 실제 검증하는 JWS alg — 설정([KeycloakConfig.signatureAlgorithms])과 폐기된 forRealm(allowedAlgs)이 이
// 목록 밖의 이름을 `unsupported signature algorithm: <name>` 으로 거부한다(등록부 signature-algorithms-unchecked-at-config — 그 전에는
// 소문자 · 오타 · none · HS 가 지나가 모든 토큰이 「algorithm not allowed」 로 거부됐다). Nimbus 의 Family.RSA ∪ Family.EC 에서
// ES256K(JDK 의 SunEC 에 secp256k1 이 없다)를 뺀다. Family.ED(EdDSA · Ed25519 · Ed448)는 Nimbus 의 키 선택이 OKP 키를 java 키로
// 바꾸지 못해 검증되지 않고, HS 는 JWKS 가 공개 키만 담는다. 실측은 SupportedSignatureAlgorithmsTest(Java 의 core 상수와 같은 목록).
// @JvmField — 접근자 메서드가 생기지 않는다(HostilePathMatrixTest 는 파일 수준 접근자의 가시성을 kotlin-reflect 로 읽지 못한다).
@JvmField
internal val SUPPORTED_SIGNATURE_ALGORITHMS: List<String> =
    (JWSAlgorithm.Family.RSA + JWSAlgorithm.Family.EC).filter { it != JWSAlgorithm.ES256K }.map { it.name }

// 이름 목록을 위 목록에 대어 본다 — 빈 목록이 먼저(그 문구 그대로), 그다음 목록 순서대로 처음 걸린 이름을 싣는다.
internal fun requireSupportedSignatureAlgorithms(names: Collection<String?>) {
    if (names.isEmpty()) throw KeycloakConfigException("signatureAlgorithms must be non-empty")
    for (name in names) {
        if (name !in SUPPORTED_SIGNATURE_ALGORITHMS) throw KeycloakConfigException("unsupported signature algorithm: $name")
    }
}

// jwt.kt — JwtValidator: Java SDK의 JwtValidator(io.github.xzawed.keycloak.auth.JwtValidator)와 100%
// 동형인 하드닝 불변식(§jwt)을 지킨다: RS256 alg 핀 · alg=none/미서명 명시 거부 · iss 정확일치
// (exactMatchClaims엔 issuer만 — aud를 넣으면 다중값 정상 토큰이 오탐 거부된다) · aud 포함검사 ·
// exp 필수 · 클록스큐 · DoS-safe JWKS(cache TTL = JWKS_MAX_AGE_SECONDS · refreshAhead · rateLimited —
// outageTolerant 는 명시적으로 끈다 · retrying 은 기본 비활성. 위조 서명은 재조회 유발 안 함·미해결 kid만 rate-limited 재조회).
// ⚠️ 생성자 인자 목록을 바꾸지 말 것 — 게시본의 합성 public 생성자(끝에 DefaultConstructorMarker)가 이 모양이다.
public class JwtValidator private constructor(
    private val jwkSource: JWKSource<SecurityContext>,
    private val issuer: String,
    private val audience: String,
    private val allowedAlgs: Set<JWSAlgorithm>,
    private val skew: Duration,
) {
    // id_token 검증기인가(`AuthClient.validateIdToken` · 코드 교환) — [withAudience] 가 만든 것만 참이다. 참이면 액세스 토큰의 typ
    // 허용 목록 대신 id_token 의 typ 허용 목록([requireIdTokenType] — 정확히 "ID")을, 그다음 azp([requireAuthorizedParty])를 본다.
    // 거짓(forRealm · withStaticJwks · withJwkSource)이면 액세스 토큰의 typ 허용 목록([requireAccessTokenType] — Bearer · DPoP)만
    // 본다(Java 자매의 생성자 인자 `idToken`).
    // ⚠️ 생성자 인자가 아니라 속성인 것은 위 ⚠️(게시본의 합성 public 생성자 모양) 때문이다. [withAudience] 가 새 검증기를
    // 내보내기 **전에** 한 번 정하고, 그 뒤로 바꾸는 자리는 없다.
    private var idToken: Boolean = false

    private val processor: ConfigurableJWTProcessor<SecurityContext> =
        DefaultJWTProcessor<SecurityContext>().also { p ->
            // 세 판정(헤더 typ · 키 선택 · 클레임)을 감싸 거부의 **종류**를 그 호출의 문맥에 적는다 — 판정 자체는 Nimbus
            // 그대로다. 종류는 고정 문구로만 나간다: 토큰이 고른 값(kid · alg · typ · iss · aud)은 메시지에도 원인 사슬에도
            // 싣지 않는다(TokenValueEchoTest — Java `JwtValidator` 동형).
            p.setJWSTypeVerifier(TypeVerifier())
            // 허용 alg만 통과 → none/HS256/기타 미허용 alg는 여기서 거부된다.
            p.setJWSKeySelector(KeySelector(allowedAlgs, jwkSource))
            // exactMatchClaims에는 issuer만 둔다: audience까지 넣으면 Nimbus가 aud를 [audience]와
            // "완전 일치"로 요구하게 되어, 실제 Keycloak처럼 aud가 다중값(예: ["it-client","realm-management"])인
            // 정상 토큰이 오탐 거부된다. audience는 requiredAudience(첫 인자)로만 넘겨 "포함 검사"로 검증한다.
            val exact = JWTClaimsSet.Builder().issuer(issuer).build()
            val verifier = DefaultJWTClaimsVerifier<SecurityContext>(audience, exact, setOf("exp"))
            // 정수 초(내림)다 — KeycloakConfig 가 Int.MAX_VALUE 초를 넘는 값을 거부하므로 공개 입구로는 감기지 않는다.
            verifier.setMaxClockSkew(skew.seconds.toInt())
            p.setJWTClaimsSetVerifier(ClaimsVerifier(verifier, issuer, audience))
        }

    /**
     * Validates accessToken and returns the SDK-owned [ValidatedToken] — no failure path exposes a Nimbus type in the
     * public API. A JWKS fetch can be blocking I/O, so it is wrapped in [runInterruptible].
     * If the calling coroutine is cancelled, a JWKS fetch already under way still runs to completion (bounded by the configured
     * timeouts — it fills the cache) and the call then ends with [CancellationException], whatever that fetch returned.
     * After the signature and claim checks pass, the token's kind is checked the way Keycloak's own resource-side check
     * does: the payload `typ` must be a string equal to `Bearer` or `DPoP`, ignoring case; anything else — no `typ`, a
     * non-string one, any other value — is rejected with [TokenValidationException].
     * The id_token validation (`AuthClient.validateIdToken`, which the code exchange calls too → [withAudience]'s validate)
     * is this function as well, so the cap check is here and only here; that validator instead requires a `typ` of
     * exactly `ID` and then checks `azp`.
     */
    public suspend fun validate(accessToken: String): ValidatedToken {
        // 상한이 먼저다 — 분해·디코드·JWKS 적재 전에, IO 디스패처로 넘기기도 전에([JWT_MAX_BYTES]).
        if (accessToken.length > JWT_MAX_BYTES) {
            throw TokenValidationException("token exceeds $JWT_MAX_BYTES bytes")
        }
        return try {
            // alg=none / 미서명 JWT를 Nimbus의 암묵적 기본 동작에 의존하지 않고 명시적으로 거부한다.
            val jwt = JWTParser.parse(accessToken)
            if (jwt !is SignedJWT) {
                throw TokenValidationException("Unsecured or non-signed JWT rejected")
            }
            // ⚠️ HS(대칭) 서명은 설정이 허용해도 검증하지 않는다(등록부 hs-refusal-rests-on-libraries) — 이 SDK 의 키는 JWKS(공개
            // 문서)뿐이라 HMAC 비밀이 될 수 있는 것은 공개된 값뿐이다. 허용 목록 검사는 Nimbus(JWSVerificationKeySelector)가 키를
            // 찾는 자리에서 하므로, 같은 판정(allowedAlgs 포함)을 여기서 먼저 해 허용된 HS 만 키 조회·JWKS 요청 전에 거부한다 —
            // 허용 밖 alg 는 지금처럼 Nimbus 가 거부한다. oct 를 버리는 키 저장소와 겹치는 방어다(Java 동형). 분해와 이 거부는 IO
            // 디스패처로 넘기기 전이다 — 디스패처를 건너면 코루틴 스택 복구가 이 예외를 원인으로 단 사본으로 바꾼다.
            val alg = jwt.header.algorithm
            if (alg in allowedAlgs && alg.name.startsWith("HS")) {
                throw TokenValidationException("algorithm not allowed: ${alg.name} (a JWKS holds public keys only)")
            }
            // 거부의 종류를 적는 문맥 — 처리기는 공유되므로 호출마다 새로 만든다. 감싼 판정이 처음 적은 종류만 남는다.
            val refusal = SimpleSecurityContext()
            val claims =
                try {
                    onIo { processor.process(jwt, refusal) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val kind = refusal[REFUSAL_KIND]
                    throw TokenValidationException(if (kind == null) "JWT validation failed" else "JWT validation failed: $kind", e)
                }
            // 검증을 통과한 클레임만 본다 — 검증 전 클레임으로 판정하지 않는다. id_token 길은 종류(typ 허용 목록)가 azp 보다
            // 먼저다 — id_token 이라는 것이 azp 규칙의 전제다(아홉 언어 같은 순서). 전부 TokenValidationException 이라 아래 catch
            // 가 감싸지 않는다(IO 디스패처 밖이라 코루틴 스택 복구의 사본도 아니다).
            if (idToken) {
                requireIdTokenType(claims)
                requireAuthorizedParty(claims)
            } else {
                requireAccessTokenType(claims)
            }
            validatedTokenFrom(claims)
        } catch (e: TokenValidationException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TokenValidationException("JWT validation failed", e)
        }
    }

    // 액세스 토큰 자리의 종류 — 허용 목록이다(등록부 access-token-typ-deny-list · Java `JwtValidator.requireAccessTokenType` 동형).
    // id_token · back-channel logout 토큰 · JARM 인가 응답(AuthorizationResponseToken — typ 이 없고 iss = realm · aud = client id ·
    // exp)도 같은 realm 키로 서명되고, 기본 설정(expectedAudience = clientId)의 aud 검사까지 지난다 — typ 클레임만이 그것을
    // 가른다. Keycloak 의 자원 쪽 검사와 같게 본다: TokenVerifier.TokenTypeCheck 는 equalsIgnoreCase 로 대조하고 typ 이 없으면
    // 거부하며, DPoPUtil.withDPoPVerifier 는 Bearer · DPoP 를 받는다. 그래서 typ 이 문자열이고 대소문자를 무시해
    // [ACCESS_TOKEN_TYPES] 의 하나와 같을 때만 받는다 — Keycloak 은 클라이언트 옵션 「use lower-case bearer type in token
    // responses」 아래 "bearer" 로 쓴다(TokenManager.formatTokenType). `equals(ignoreCase = true)` 는 JVM 의 equalsIgnoreCase 이고,
    // 이 두 낱말에서는 ASCII 대소문자 무시와 같다(그 글자로 대소문자가 바뀌는 비 ASCII 글자가 없다).
    // 메시지: typ 이 알려진 다섯([NON_ACCESS_TOKEN_TYPES])과 정확히 같으면 지금까지의 메시지(실리는 값은 그 다섯 상수 중
    // 하나다), 그 밖(부재 · 문자열 아님 · 다른 문자열)은 상수 메시지 — 토큰이 고른 typ 은 싣지 않는다.
    private fun requireAccessTokenType(claims: JWTClaimsSet) {
        val typ = claims.getClaim("typ")
        if (typ is String) {
            if (ACCESS_TOKEN_TYPES.any { typ.equals(it, ignoreCase = true) }) return
            if (typ in NON_ACCESS_TOKEN_TYPES) throw TokenValidationException("not an access token (typ \"$typ\")")
        }
        throw TokenValidationException("not an access token (typ is not Bearer or DPoP)")
    }

    // id_token 의 azp — OIDC Core §3.1.3.7 4·5(Java `JwtValidator.requireAuthorizedParty` 동형). aud 가 둘 이상이면 azp 가
    // 있어야 하고, azp 가 있으면(JSON null 도 있는 것이다) 이 검증기의 요구 aud(= client id)와 같은 문자열이어야 한다. 액세스
    // 토큰에는 걸지 않는다 — 액세스 토큰의 azp 는 그 토큰을 요청한 클라이언트라 기대 audience 와 다른 것이 정상이다. 메시지에
    // azp 값을 싣지 않는다(토큰이 고른 문자열이다).
    private fun requireAuthorizedParty(claims: JWTClaimsSet) {
        if (!claims.claims.containsKey("azp")) {
            if (claims.audience.size > 1) {
                throw TokenValidationException("id_token has more than one audience but no azp")
            }
            return
        }
        val azp = claims.getClaim("azp")
        if (azp !is String || azp != audience) {
            throw TokenValidationException("id_token azp is not this client")
        }
    }

    // id_token 자리에 온 다른 토큰을 거부한다(Java `JwtValidator.requireIdTokenType` 동형) — 허용 목록이다: 페이로드 typ 이
    // 정확히(대소문자 구분) 문자열 "ID" 여야 한다. 부재 · 문자열이 아닌 값(숫자 · 배열 · JSON null …) · 그 밖의 문자열은
    // 거부다. 액세스 토큰(typ "Bearer" — 클라이언트 설정에 따라 소문자 "bearer")도 aud 에 client id 를, azp 에 그 client 를
    // 담을 수 있어 위 검사와 azp 를 전부 지난다 — 거부 목록이면 "bearer" 같은 변형을 놓친다. [requireAuthorizedParty] 보다 먼저
    // 본다 — id_token 이라는 것이 azp 규칙의 전제라, 두 규칙에 다 걸리는 토큰은 이 메시지다. 메시지는 상수다 — typ 은 토큰이
    // 고른 문자열이라 싣지 않는다(azp 를 싣지 않는 것과 같은 이유).
    private fun requireIdTokenType(claims: JWTClaimsSet) {
        if (claims.getClaim("typ") != ID_TOKEN_TYPE) {
            throw TokenValidationException("not an id_token (typ is not \"ID\")")
        }
    }

    // id_token 검증기(`AuthClient.validateIdToken` · 코드 교환) — 기대 audience 를 client id 로 바꾸고(OIDC Core §2 · §3.1.3.7
    // 대로 id_token 의 aud 는 client id 이고, `expectedAudience` 재정의는 액세스 토큰 전용이다) 종류를 id_token 으로 바꾼다:
    // 액세스 토큰의 typ 허용 목록 대신 typ "ID" 와 그다음 azp 를 본다. iss · alg 핀 · skew 는 그대로다.
    // ⚠️ 같은 [jwkSource] 객체를 넘긴다 — 새 저장소를 만들면 JWKS 캐시·재조회 rate-limit 창·콜드 캐시 창이 둘로
    // 갈려 IdP 요청 상한이 두 배가 된다(`IdTokenAudienceJwksTest`). 조회도 suspension point 도 없다.
    internal fun withAudience(audience: String): JwtValidator =
        JwtValidator(jwkSource, issuer, audience, allowedAlgs, skew).also { it.idToken = true }

    // 이 검증기의 키 원천 — 시험이 forRealm 이 만든 체인을 꺼내 가짜 시계로 돌린다(JwksMaxAgeTest).
    internal fun jwkSource(): JWKSource<SecurityContext> = jwkSource

    public companion object {
        /**
         * Production factory that queries the real JWKS endpoint lazily (non-suspend — the query happens at the first
         * [validate] call). The accepted signature algorithms are [KeycloakConfig.signatureAlgorithms].
         */
        public fun forRealm(
            endpoints: OidcEndpoints,
            config: KeycloakConfig,
            audience: String,
        ): JwtValidator = forRealmWith(endpoints, config, audience, algorithmsOf(config))

        // ⚠️ Keep the default below — 1.1.0 callers link against the generated `forRealm$default`. A 3-argument call binds
        // to the function above (Kotlin prefers the candidate that leaves no default parameter unspecified).

        /**
         * Same as `forRealm(endpoints, config, audience)` with the algorithms given as a Nimbus type.
         *
         * @deprecated Puts a Nimbus type on the public surface (§4). Set [KeycloakConfig.signatureAlgorithms] and call
         * `forRealm(endpoints, config, audience)`. Removed in 2.0.
         */
        @Deprecated(
            "Puts a Nimbus type on the public surface. Set KeycloakConfig.signatureAlgorithms and call " +
                "forRealm(endpoints, config, audience). Removed in 2.0.",
            ReplaceWith("forRealm(endpoints, config, audience)"),
        )
        public fun forRealm(
            endpoints: OidcEndpoints,
            config: KeycloakConfig,
            audience: String,
            allowedAlgs: Set<JWSAlgorithm> = algorithmsOf(config),
        ): JwtValidator {
            // 설정을 거치지 않는 공개 입구라 설정과 같은 목록 · 같은 문구로 거부한다. 빈 집합은 그대로 두면 Nimbus 의
            // IllegalArgumentException(JWSVerificationKeySelector 생성자)이 공개 API 로 샜다(§4 — Java 자매 실측).
            requireSupportedSignatureAlgorithms(allowedAlgs.map { it.name })
            return forRealmWith(endpoints, config, audience, allowedAlgs)
        }

        // §4: config는 String으로 서명 알고리즘을 보유하고(Nimbus 타입 미노출) 경계에서만 변환한다.
        private fun algorithmsOf(config: KeycloakConfig): Set<JWSAlgorithm> =
            config.signatureAlgorithms.map { JWSAlgorithm.parse(it) }.toSet()

        // internal — 시험이 이 원격 체인을 핀 검사 없이(HS 를 허용한 채) 만들어 validate 의 HS 거부 · oct 를 버리는 키 저장소를
        // 잰다(JwksOctKeyTest). 공개 입구 둘은 이미 걸러진 집합만 넘긴다(Java 자매의 패키지 전용 forRealmWith).
        internal fun forRealmWith(
            endpoints: OidcEndpoints,
            config: KeycloakConfig,
            audience: String,
            allowedAlgs: Set<JWSAlgorithm>,
        ): JwtValidator {
            // JWKS fetch도 KeycloakConfig의 connect/read 타임아웃을 따른다: 기본 DefaultResourceRetriever는
            // 자체 기본 타임아웃을 쓰므로 그대로 두면 설정이 무시된다.
            // ⚠️ 기본 DefaultResourceRetriever는 HttpURLConnection의 기본 동작(리다이렉트 추종)을
            // 그대로 쓴다 — JWKS가 예상 밖 3xx를 주면 공격자가 고른 URL의 응답을 **서명 검증용 키
            // 집합으로 사용**하게 된다. auth 경로보다 결과가 나쁘다. Java 자매 SDK와 동형으로 막는다.
            val retriever =
                NoRedirectResourceRetriever(
                    config.connectTimeout.toMillis().toInt(),
                    config.readTimeout.toMillis().toInt(),
                    BoundedTransport.socketFactory(config.sslContext), // 설정한 TLS(사설 CA · mTLS) — 미설정이면 null
                )
            // ⚠️ OidcEndpoints 는 공개 data class 라 jwks 가 무엇이든 올 수 있다 — URI 로 안 읽히면 URISyntaxException,
            // 절대가 아니면 toURL() 이 IllegalArgumentException 이다. 셋 다 SDK 예외로 바꾼다(§4 · 실측: URISyntaxException 이 샜다).
            val jwksUrl =
                try {
                    URI(endpoints.jwks).toURL()
                } catch (e: MalformedURLException) {
                    throw TokenValidationException("Invalid JWKS URI", e)
                } catch (e: URISyntaxException) {
                    throw TokenValidationException("Invalid JWKS URI", e)
                } catch (e: IllegalArgumentException) {
                    throw TokenValidationException("Invalid JWKS URI", e)
                }
            // rateLimited 간격은 config로 설정 가능하게 한다(기본 30초 = Nimbus DEFAULT_RATE_LIMIT_MIN_INTERVAL 동형) —
            // 위조 kid를 연속 주입해도 JWKS 재조회가 무제한으로 증폭되지 않는다.
            // ⚠️ Nimbus는 rate-limit 간격이 캐시 TTL(JWKS_MAX_AGE_SECONDS) 이상이면 build()에서
            // IllegalStateException을 던진다(캐시가 만료돼도 rate-limit이 재조회를 막아 JWKS를 영영
            // 갱신할 수 없는 구성이므로 정당한 거부다). 그대로 두면 이 foreign 예외가 공개 API로
            // 새어나가므로(§4 위반) 경계에서 sealed KeycloakException 계급으로 바꾼다 — Java 동형.
            val source: JWKSource<SecurityContext> =
                try {
                    remoteJwkSource(
                        jwksUrl,
                        retriever,
                        config.jwksMinRefetch,
                        config.connectTimeout.toMillis() + config.readTimeout.toMillis(),
                    )
                } catch (e: IllegalStateException) {
                    throw KeycloakConfigException(
                        "jwksMinRefetch (${config.jwksMinRefetch.toSeconds()}s) must be shorter than " +
                            "the JWKS cache time-to-live (${JWKS_MAX_AGE_SECONDS}s)",
                        e,
                    )
                }
            return JwtValidator(source, endpoints.issuer, audience, allowedAlgs, config.clockSkew)
        }

        // forRealm 의 JWKS 체인(Java `JwtValidator.remoteJwkSource` 동형). 캐시 TTL 은 JWKS_MAX_AGE_SECONDS · outage
        // tolerance 는 끈다(켜면 장애 중 낡은 집합을 돌려준다). refresh-ahead(기본 켜짐 — TTL 의 마지막 30초에 온 검증이
        // 백그라운드로 미리 가져온다)는 그대로다: 나이를 줄일 뿐 늘리지 않는다. retrying 은 기본 비활성.
        // ⚠️ refresh-ahead 의 실행기는 프로세스 공유 [JwksRefresh.executor] 다 — Nimbus 기본(`cache(...)` 만 부르면)은 검증기마다
        // 데몬이 아닌 단일 스레드 실행기를 만들고 닫지 않아 검증기 20 개에 스레드 20 개가 남아 JVM 종료를 늦췄다(`JwksRefreshThreadTest`).
        // 공유 실행기라 닫을 때 끄지 않는다(shutdownExecutorOnClose = false). 앞당김 시간은 Nimbus 기본(30초) 그대로 · 예약 갱신 없음.
        // refreshWaitMillis — 다른 호출의 조회 뒤에서 기다리는 호출자의 상한 = 조회 하나의 최대 시간(connect + read). Nimbus
        // 기본 15초면 설정이 허용하는 느린 조회가 끝나기 전에 포기한다. ⚠️ 270초(TTL − refresh-ahead)에서 자른다 — 둘의 합이
        // TTL 을 넘으면 Nimbus 가 build() 에서 IllegalArgumentException 을 던진다(JwksRefreshWaitTest). 두 타임아웃은 각각
        // Int 범위로 검증되므로 Long 합은 넘치지 않는다.
        private fun remoteJwkSource(
            jwksUrl: java.net.URL,
            retriever: com.nimbusds.jose.util.ResourceRetriever,
            minRefetch: Duration,
            refreshWaitMillis: Long,
        ): JWKSource<SecurityContext> {
            val ttl = JWKS_MAX_AGE_SECONDS * 1000L
            val refreshWait = minOf(refreshWaitMillis, ttl - JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME)
            return JWKSourceBuilder
                .create<SecurityContext>(jwksUrl, retriever)
                .cache(ttl, refreshWait)
                .refreshAheadCache(JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME, null, JwksRefresh.executor, false, null, false)
                .outageTolerant(false)
                .rateLimited(minRefetch.toMillis())
                .build()
        }

        /** 테스트 전용: 주어진 키 원천으로 검증기를 만든다(Java `JwtValidator.withJwkSource` 동형). */
        internal fun withJwkSource(
            jwkSource: JWKSource<SecurityContext>,
            issuer: String,
            audience: String,
            allowedAlgs: Set<JWSAlgorithm>,
            skew: Duration,
        ): JwtValidator = JwtValidator(jwkSource, issuer, audience, allowedAlgs, skew)

        /** 테스트 전용: 네트워크 없이 정적 JWKS를 주입한다(Java `JwtValidator.withStaticJwks` 동형). */
        internal fun withStaticJwks(
            jwks: JWKSet,
            issuer: String,
            audience: String,
            allowedAlgs: Set<JWSAlgorithm> = setOf(JWSAlgorithm.RS256),
            skew: Duration = Duration.ofSeconds(30),
        ): JwtValidator = JwtValidator(ImmutableJWKSet<SecurityContext>(jwks), issuer, audience, allowedAlgs, skew)
    }
}

// JWKS refresh-ahead 의 프로세스 공유 실행기(X-03, Java `JwtValidator` 의 같은 실행기와 같은 규칙) — 처음 쓸 때 만든다. 스레드는 데몬이고
// 이름은 `keycloak-sdk-jwks-refresh-<n>`, 많아야 [JWKS_REFRESH_THREADS] 개이며 60초 놀면 끝난다(코어 스레드도 — 놀던 프로세스에 남지 않는다).
// 큐는 끝이 없다 — Nimbus 는 원천 하나에 갱신 하나만 올리므로(lazyLock) 쌓이는 수는 검증기 수를 넘지 않는다.
internal const val JWKS_REFRESH_THREADS: Int = 4

internal object JwksRefresh {
    private val threads = AtomicInteger()

    val executor: ExecutorService by lazy {
        ThreadPoolExecutor(
            JWKS_REFRESH_THREADS,
            JWKS_REFRESH_THREADS,
            60L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { task ->
            Thread(task, "keycloak-sdk-jwks-refresh-${threads.incrementAndGet()}").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }
}

// 한 번의 validate() 동안 감싼 판정이 거부의 종류를 적는 문맥(Nimbus SimpleSecurityContext)의 열쇠 — Java 자매 동형.
private const val REFUSAL_KIND: String = "io.github.xzawed.keycloak.refusal-kind"

private fun refused(
    ctx: SecurityContext?,
    kind: String,
) {
    if (ctx is SimpleSecurityContext) ctx.putIfAbsent(REFUSAL_KIND, kind)
}

// 헤더 typ — Nimbus 기본값(DefaultJOSEObjectTypeVerifier.JWS: 없음 · "JWT")과 같은 판정. Nimbus 의 거부는 헤더 typ 값을
// 그대로(CR LF 까지) 싣는다 — 원인으로 달지 않고 값 없는 것으로 바꾼다.
private class TypeVerifier : JOSEObjectTypeVerifier<SecurityContext> {
    private val nimbus = DefaultJOSEObjectTypeVerifier<SecurityContext>(JOSEObjectType.JWT, null)

    override fun verify(
        type: JOSEObjectType?,
        context: SecurityContext?,
    ) {
        try {
            nimbus.verify(type, context)
        } catch (e: BadJOSEException) {
            refused(context, "header typ not allowed")
            throw BadJOSEException("JOSE header typ not allowed")
        }
    }
}

// 키 선택 — 허용 밖 alg 는 안쪽 선택기도 빈 목록을 내지만 「kid 를 못 찾음」과 같은 Nimbus 문구라, 여기서 먼저 갈라 적는다.
private class KeySelector(
    private val allowedAlgs: Set<JWSAlgorithm>,
    jwkSource: JWKSource<SecurityContext>,
) : JWSKeySelector<SecurityContext> {
    private val nimbus = JWSVerificationKeySelector(allowedAlgs, jwkSource)

    override fun selectJWSKeys(
        header: JWSHeader,
        context: SecurityContext?,
    ): List<Key> {
        if (header.algorithm !in allowedAlgs) {
            refused(context, "algorithm not allowed")
            return emptyList()
        }
        // kid 없는 머리는 키 조회 · JWKS 요청 전에 모르는 kid 로 거부한다(등록부 kid-missing-divergent) — Keycloak 은 모든
        // 토큰에 kid 를 쓰고, 재조회는 머리에 kid 를 더하지 못한다. Nimbus 는 kid 없이 alg 에 맞는 키를 다 시도해 받았다(실측).
        // 문자열이 아닌 kid 는 Nimbus 가 머리를 읽을 때 이미 거부한다.
        if (header.keyID.isNullOrEmpty()) {
            refused(context, "unknown kid")
            return emptyList()
        }
        // crit 는 검증기가 알아야 하는 머리 매개변수를 부른다(RFC 7515 §4.1.11) — 이 SDK 가 아는 것은 없으므로 있으면 거부한다.
        // Nimbus 는 제가 아는 이름(b64)이면 받았다. 토큰이 고른 이름은 싣지 않는다.
        if (header.criticalParams != null) {
            refused(context, "critical header parameters are not supported")
            return emptyList()
        }
        val found =
            try {
                nimbus.selectJWSKeys(header, context)
            } catch (e: RateLimitReachedException) {
                refused(context, "unknown kid (refetch rate-limited)")
                throw e // 메시지 없는 예외다 — 원인으로 남는다
            }
        if (found.isEmpty()) refused(context, "unknown kid")
        return found
    }
}

// 클레임 — Nimbus 가 거부한 집합의 종류를 그 검사 순서(aud → 필수 클레임 → iss 정확일치)를 따라 처음 걸린 것으로 고른다.
// 판정은 Nimbus 가 이미 했다(여기서 받아들이는 일은 없다). exp 부재 · 만료 등은 종류 없이 「JWT validation failed」로 나간다.
// Nimbus 의 클레임 거부 문구는 값을 싣지 않는다 — 원인으로 남긴다(TokenValueEchoTest 가 사슬 전체를 본다).
private class ClaimsVerifier(
    private val nimbus: DefaultJWTClaimsVerifier<SecurityContext>,
    private val issuer: String,
    private val audience: String,
) : JWTClaimsSetVerifier<SecurityContext> {
    override fun verify(
        claims: JWTClaimsSet,
        context: SecurityContext?,
    ) {
        try {
            nimbus.verify(claims, context)
        } catch (e: BadJWTException) {
            kindOf(claims)?.let { refused(context, it) }
            throw e
        }
    }

    private fun kindOf(claims: JWTClaimsSet): String? =
        when {
            audience !in claims.audience -> "audience mismatch"
            claims.expirationTime == null -> null
            claims.issuer != issuer -> "issuer mismatch"
            else -> null
        }
}

// Nimbus JWTClaimsSet → SDK 소유 ValidatedToken 매핑(I.1 동형). ValidatedToken data class(tokens.kt)는
// 그대로 두고, 이 모듈에서만 필요한 internal 변환 헬퍼를 jwt.kt에 둔다.
internal fun validatedTokenFrom(claimsSet: JWTClaimsSet): ValidatedToken {
    val audience = claimsSet.audience?.toList() ?: emptyList()
    val expiresAt = claimsSet.expirationTime?.toInstant()
    val issuedAt = claimsSet.issueTime?.toInstant()
    val claims = claimsSet.claims?.toMap() ?: emptyMap()
    return ValidatedToken(claimsSet.subject, claimsSet.issuer, audience, expiresAt, issuedAt, claims)
}

// 코루틴 취소를 Thread.interrupt로 전파하는 블로킹 호출 래퍼(§코루틴 래핑 핵심 계약). 플랫폼 스레드의 소켓
// 읽기는 interrupt를 무시하므로, 주입된 connect/read 타임아웃이 실질 상한이다 — 취소된 호출도 블록이 끝나기를 기다린다
// (JWKS 조회는 의도다: Nimbus 가 호출자의 스택에서 캐시를 채우고 재조회 창은 이미 썼다 — NoRedirectResourceRetriever.fetchToCompletion).
// ⚠️ 취소된 코루틴에서 블록이 던진 것은 무엇이든 취소로 돌린다 — runInterruptible 은 InterruptedException 만 취소로 알아보고,
// 취소 뒤의 정상 반환만 취소가 된다. 그 밖의 예외는 취소된 뒤에도 그대로 나왔다: 풀의 기다림이 끝난 InterruptedIOException
// (`ConnectionReuseTest` 의 취소 사례), Nimbus 가 감싼 JWKS 읽기 타임아웃(→ TokenValidationException — 취소 695 ms 뒤, 읽기
// 타임아웃 20 s 이면 19,704 ms 뒤), 늦게 온 응답의 파싱 실패(→ KeycloakAuthException) — `JwksFetchCancellationTest`.
// 취소되지 않았으면 그대로다(읽기 타임아웃 SocketTimeoutException 등). Error 는 돌리지 않는다.
internal suspend fun <T> onIo(block: () -> T): T =
    try {
        runInterruptible(Dispatchers.IO, block)
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        throw e
    }
