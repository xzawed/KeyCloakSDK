package io.github.xzawed.keycloak

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.oauth2.sdk.auth.JWTAuthenticationClaimsSet
import com.nimbusds.oauth2.sdk.auth.PrivateKeyJWT
import com.nimbusds.oauth2.sdk.id.Audience
import com.nimbusds.oauth2.sdk.id.ClientID
import com.nimbusds.oauth2.sdk.id.JWTID
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Provider
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.RSAPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.Date

// clientAuthentication.kt — 시크릿이 아닌 클라이언트 인증 방식(KeycloakConfig.clientAuthentication). null = 오늘 그대로(시크릿이 있으면
// ClientSecretBasic, 없으면 공개 클라이언트). TlsClientAuth 는 상태가 없고, PrivateKeyJwt 는 파싱한 키를 쥔다(PEM 은 쥐지 않는다 —
// FacadeDumpTest 뿌리 「private_key_jwt AuthClient」 가 그 표현에 PEM 조각이 없음을 잰다).

/**
 * How the client authenticates to Keycloak other than with a client secret, set as [KeycloakConfig.clientAuthentication].
 * Unset (null) keeps the default: ClientSecretBasic when a `clientSecret` is configured, a public client otherwise.
 */
public sealed class ClientAuthentication {
    /** The OAuth client authentication method name (`token_endpoint_auth_method`), for example `"tls_client_auth"`. */
    public abstract val method: String

    /**
     * Mutual-TLS client authentication (RFC 8705 §2, Keycloak's "X509 Certificate" client authenticator): the client is
     * confidential but proves itself with its TLS client certificate, not a secret. Every request that identifies the
     * client — the three token grants, introspection, logout and the admin client's own client-credentials grant — sends
     * `client_id` as a form field and no `Authorization` header and no `client_secret`; client credentials and
     * introspection are allowed without a secret. Setting a `clientSecret` as well is refused at construction. The
     * certificate itself comes from [KeycloakConfig.sslContext], or from a mesh or proxy in front of Keycloak — the SDK does
     * not require one to be configured.
     */
    public data object TlsClientAuth : ClientAuthentication() {
        override val method: String get() = "tls_client_auth"
    }

    /**
     * Signed-JWT client authentication (`private_key_jwt`, RFC 7523 §2.2 — Keycloak's "Signed JWT" client authenticator):
     * the client is confidential and proves itself with a JWT signed by its private key. Every request that identifies
     * the client — the three token grants, introspection, logout and the admin client's own grants — sends the form fields
     * `client_assertion_type=urn:ietf:params:oauth:client-assertion-type:jwt-bearer` and `client_assertion`, and no
     * `Authorization` header, no `client_secret` and no `client_id`. Each request gets a fresh assertion: `iss` = `sub` =
     * the client id, `aud` = the realm issuer (from [KeycloakConfig.frontendUrl] when set), a random `jti`, `iat` = now and
     * `exp` = `iat` + 60 seconds; the header carries [algorithm] and, when set, [keyId] as `kid`. Setting a `clientSecret`
     * as well is refused at construction.
     *
     * The key is checked and parsed here, once — a bad value throws [KeycloakConfigException] (checked in this order, the
     * first failing check wins): [algorithm] is one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384;
     * [privateKeyPem] is an unencrypted PKCS#8 PEM private key — after trimming surrounding whitespace, exactly one
     * `-----BEGIN PRIVATE KEY-----` … `-----END PRIVATE KEY-----` block and nothing else (convert other forms with
     * `openssl pkcs8 -topk8 -nocrypt`); the key type matches the algorithm (RSA for RS and PS, P-256 for ES256, P-384 for
     * ES384); an RSA key has at least 2048 bits; [keyId], when given, is not empty. Only the parsed key is
     * kept, never the PEM text, and no string form of this value or of the config shows the key. Two instances are equal
     * only when they are the same instance.
     */
    public class PrivateKeyJwt(
        privateKeyPem: String,
        /** The JWS algorithm the assertion is signed with — `"RS256"` unless set. */
        public val algorithm: String = "RS256",
        /** The `kid` header of the assertion, or `null` to send none (the default). */
        public val keyId: String? = null,
    ) : ClientAuthentication() {
        override val method: String get() = "private_key_jwt"

        // 시험 시임 — 서명에 쓸 JCA 공급자(null = 기본). 서명 실패 경로를 재려고만 쓴다. internal 이라 접근자는 망글된다(japicmp 가
        // 소비자 API 로 보지 않는다) — 생성자 인자로 두면 Java 에서 보이는 공개 생성자가 하나 더 생긴다.
        @Volatile
        internal var signingProvider: Provider? = null

        // 파싱한 키 하나만 쥔다 — PEM 글은 생성자 인자로만 지나간다.
        private val key: PrivateKey

        init {
            // 규칙 순서는 아홉 언어 공통(첫 규칙의 메시지가 이긴다). 메시지는 입력의 어느 조각도 싣지 않는다.
            if (algorithm !in PRIVATE_KEY_JWT_ALGORITHMS) {
                throw KeycloakConfigException(
                    "private_key_jwt algorithm must be one of ${PRIVATE_KEY_JWT_ALGORITHMS.joinToString(", ")}",
                )
            }
            val parsed =
                parsePkcs8(privateKeyPem)
                    ?: throw KeycloakConfigException(
                        "private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)",
                    )
            if (!keyMatches(parsed, algorithm)) throw KeycloakConfigException("private_key_jwt key does not match algorithm $algorithm")
            if (parsed is RSAPrivateKey && parsed.modulus.bitLength() < MIN_RSA_BITS) {
                throw KeycloakConfigException("private_key_jwt RSA key must be at least $MIN_RSA_BITS bits")
            }
            if (keyId != null && keyId.isEmpty()) throw KeycloakConfigException("private_key_jwt keyId must not be empty")
            key = parsed
        }

        /**
         * 새 클라이언트 단언 하나 — 요청마다 부른다(캐시하지 않는다). [audience] 는 realm issuer 문자열 하나다(배열이 아니다 — Keycloak 26.6
         * 은 aud 둘을 「Multiple audiences not allowed」 로 거부한다). nbf 는 싣지 않는다(Nimbus 는 null 이면 넣지 않는다). 서명 실패는
         * [KeycloakAuthException] 이고 원인을 달지 않는다(키 자료가 사슬에 실리지 않게).
         */
        internal fun clientAssertion(
            clientId: String,
            audience: String,
        ): PrivateKeyJWT {
            val now = Instant.now().epochSecond
            val claims =
                JWTAuthenticationClaimsSet(
                    ClientID(clientId),
                    listOf(Audience(audience)),
                    Date((now + ASSERTION_LIFETIME_SECONDS) * 1000),
                    null,
                    Date(now * 1000),
                    JWTID(),
                )
            return try {
                PrivateKeyJWT(claims, JWSAlgorithm.parse(algorithm), key, keyId, signingProvider)
            } catch (e: JOSEException) {
                throw KeycloakAuthException(PRIVATE_KEY_JWT_SIGN_FAILED)
            } catch (e: RuntimeException) {
                throw KeycloakAuthException(PRIVATE_KEY_JWT_SIGN_FAILED)
            }
        }

        override fun toString(): String = "PrivateKeyJwt(method=$method, algorithm=$algorithm" + (keyId?.let { ", keyId=$it" } ?: "") + ")"
    }
}

// 서명 실패(검증을 지난 키라 나지 않아야 한다)의 메시지 — auth · admin 두 레인이 같은 글을 낸다.
internal const val PRIVATE_KEY_JWT_SIGN_FAILED = "private_key_jwt client assertion could not be signed"

// ES512(P-521)은 아홉 언어 모두 뺀다 — Rust 가 새 크레이트 없이 P-521 로 서명하지 못한다(브리프 수정 2). 나중에 넓히는 것은 깨지지 않는다.
private val PRIVATE_KEY_JWT_ALGORITHMS = listOf("RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384")
private const val MIN_RSA_BITS = 2048
private const val ASSERTION_LIFETIME_SECONDS = 60L
private const val PKCS8_BEGIN = "-----BEGIN PRIVATE KEY-----"
private const val PKCS8_END = "-----END PRIVATE KEY-----"

// PKCS#8 를 읽을 수 있는 키 팩토리 — RSA · EC 만 서명에 쓰고, 나머지는 「PKCS#8 이지만 알고리즘과 맞지 않는 키」(규칙 3)를 「PKCS#8
// 이 아니다」(규칙 2)와 가르려고 읽는다.
private val PKCS8_KEY_FACTORIES = listOf("RSA", "EC", "RSASSA-PSS", "EdDSA", "XDH", "DSA", "DH")

// PEM 이 다루는 공백 — ASCII 만(SP · HT · LF · VT · FF · CR). 아홉 언어가 같은 집합으로 앞뒤를 다듬는다.
private fun isPemSpace(c: Char): Boolean = c == ' ' || c in '\t'..'\r'

// 암호화하지 않은 PKCS#8 PEM(`BEGIN PRIVATE KEY`)의 키, 아니면 null — PKCS#1 `RSA PRIVATE KEY` · SEC1 `EC PRIVATE KEY` · `ENCRYPTED
// PRIVATE KEY` · 공개 키 · 인증서는 그 머리가 없다. 앞뒤 공백을 다듬은 입력은 정확히 그 블록 하나여야 한다 — 앞 · 뒤의 글과 둘째 블록은
// 거부한다(아홉 언어 공통 판정 — 브리프 수정 2). 예외 메시지는 버린다(입력을 인용할 수 있다).
private fun parsePkcs8(pem: String): PrivateKey? {
    val text = pem.trim(::isPemSpace)
    if (!text.startsWith(PKCS8_BEGIN) || !text.endsWith(PKCS8_END) || text.length < PKCS8_BEGIN.length + PKCS8_END.length) return null
    val inner = text.substring(PKCS8_BEGIN.length, text.length - PKCS8_END.length)
    // 둘째 블록(또는 다른 캡슐 경계)이 가운데 있다 — base64 에는 `-` 가 없다
    if ('-' in inner) return null
    val der =
        try {
            Base64.getDecoder().decode(inner.filterNot(::isPemSpace))
        } catch (notBase64: IllegalArgumentException) {
            return null
        }
    if (der.isEmpty()) return null
    for (name in PKCS8_KEY_FACTORIES) {
        try {
            return KeyFactory.getInstance(name).generatePrivate(PKCS8EncodedKeySpec(der))
        } catch (other: GeneralSecurityException) {
            // 이 팩토리의 키가 아니다 — 다음
        } catch (malformed: RuntimeException) {
            // 깨진 DER 를 런타임 예외로 거부하는 공급자도 있다 — 다음
        }
    }
    return null
}

// RS*/PS* → RSA(알고리즘 이름이 정확히 "RSA" — RSASSA-PSS OID 키는 Nimbus 서명기가 받지 않는다), ES256/384 → P-256/384.
private fun keyMatches(
    key: PrivateKey,
    algorithm: String,
): Boolean =
    when (algorithm) {
        "ES256" -> curveOf(key) == Curve.P_256
        "ES384" -> curveOf(key) == Curve.P_384
        else -> key is RSAPrivateKey && key.algorithm == "RSA"
    }

private fun curveOf(key: PrivateKey): Curve? = (key as? ECPrivateKey)?.let { Curve.forECParameterSpec(it.params) }
