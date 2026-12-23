package io.github.xzawed.keycloak

import java.net.MalformedURLException
import java.net.URI
import java.net.URISyntaxException
import java.time.Duration
import java.util.Locale
import javax.net.ssl.SSLContext

// config = 일반 class(⚠️ data class 금지: CharArray identity + 시크릿 누출)·named-arg·init 검증·trimEnd·방어복사
public class KeycloakConfig(
    serverUrl: String,
    public val realm: String,
    public val clientId: String,
    clientSecret: CharArray? = null,
    public val scopes: List<String> = emptyList(),
    // JWT `aud` 포함검사에 기대할 값 — 미설정(null)이나 정확히 "" 이면 clientId로 대체된다. 기본 realm은
    // client-credentials 토큰의 aud에 client id를 넣지 않으므로(그러려면 audience 프로토콜 매퍼가 필요)
    // 리소스 서버 이름 등 실제로 발급되는 audience로 재정의할 수 있다. 액세스 토큰(validate) 전용이다 —
    // 코드 교환의 id_token aud는 재정의와 무관하게 언제나 clientId로 본다(OIDC Core §3.1.3.7).
    expectedAudience: String? = null,
    // JWT 서명 검증 허용 알고리즘 핀(기본 ["RS256"]). ES256/PS256 realm용 설정 가능 —
    // 하드코딩하면 그런 realm의 정상 토큰이 전부 거부된다. 빈 집합은 alg 핀 무력화라 거부.
    public val signatureAlgorithms: List<String> = listOf("RS256"),
    public val connectTimeout: Duration = Duration.ofSeconds(10),
    public val readTimeout: Duration = Duration.ofSeconds(30),
    /**
     * Tolerance for the JWT `exp`/`nbf` checks (default 30 seconds). It is applied in **whole seconds, rounded down** —
     * 1500 ms tolerates 1 second, never more. A negative value and one whose whole seconds exceed [Int.MAX_VALUE] are
     * refused at construction with [KeycloakConfigException].
     */
    public val clockSkew: Duration = Duration.ofSeconds(30),
    // 미해결 kid(키 회전)로 인한 JWKS 재조회의 최소 간격(기본 30초 = Nimbus DEFAULT_RATE_LIMIT_MIN_INTERVAL
    // 동형) — DoS 증폭 상한. 위조 kid를 연속 주입해도 이 간격보다 자주 IdP를 때리지 못한다.
    public val jwksMinRefetch: Duration = Duration.ofSeconds(30),
    frontendUrl: String? = null,
    /**
     * The TLS context for every HTTP request the SDK sends — token, refresh, code exchange, introspection and logout
     * requests, the JWKS fetch, and the admin client (its own client-credentials grant included). Use it to trust a private
     * CA (its trust managers replace the JVM default trust anchors) and to present a client certificate (mTLS, through its
     * key managers). Certificate and hostname verification stay on; the SDK keeps building its own transport (redirects
     * off, timeouts and response caps unchanged). `null` (the default) means the JVM default, exactly as before. An
     * uninitialised context is refused at construction with [KeycloakConfigException].
     *
     * When a RESTEasy `ClientConfigProvider` is on the classpath (for example WildFly Elytron), RESTEasy 6.2 still uses
     * this context for the admin client's TLS sockets — the provider's `SSLContext` is consulted only when no context is
     * set; with this unset, the container's policy governs admin TLS as before.
     */
    public val sslContext: SSLContext? = null,
    /**
     * How the client authenticates when it is not by [clientSecret] — see [ClientAuthentication]. `null` (the default)
     * keeps today's behaviour: ClientSecretBasic with a secret, a public client without one.
     * [ClientAuthentication.TlsClientAuth] makes a confidential client that authenticates by its TLS certificate, and
     * [ClientAuthentication.PrivateKeyJwt] one that authenticates with a JWT signed by its private key; setting a
     * `clientSecret` with either is refused at construction with [KeycloakConfigException].
     */
    public val clientAuthentication: ClientAuthentication? = null,
) {
    // ⚠️ 1.1.0 소비자 바이너리 호환 — frontendUrl 을 끝에 붙여 주 생성자의 JVM 시그니처(전체 인자 · 합성 `$default`)가 바뀌었다.
    // 옛 꼴을 같은 기본값으로 남기고 Kotlin 소스에서는 숨긴다(HIDDEN — 이름 인자 호출이 두 생성자 사이에서 모호해지지 않는다).
    // japicmp(kotlin-ci api-compat)가 그 둘의 삭제를 잡는다 · FrontendUrlTest 가 리플렉션으로 부른다. 그 뒤에 붙은 sslContext ·
    // clientAuthentication 도 미출시라 같은 하나가 덮는다(기준선은 직전 정식 릴리스 1.1.0 — 미출시 중간 꼴은 숨은 생성자를 두지 않는다).
    @Deprecated("Kept for binary compatibility with 1.1.0; use the constructor with frontendUrl.", level = DeprecationLevel.HIDDEN)
    public constructor(
        serverUrl: String,
        realm: String,
        clientId: String,
        clientSecret: CharArray? = null,
        scopes: List<String> = emptyList(),
        expectedAudience: String? = null,
        signatureAlgorithms: List<String> = listOf("RS256"),
        connectTimeout: Duration = Duration.ofSeconds(10),
        readTimeout: Duration = Duration.ofSeconds(30),
        clockSkew: Duration = Duration.ofSeconds(30),
        jwksMinRefetch: Duration = Duration.ofSeconds(30),
    ) : this(
        serverUrl,
        realm,
        clientId,
        clientSecret,
        scopes,
        expectedAudience,
        signatureAlgorithms,
        connectTimeout,
        readTimeout,
        clockSkew,
        jwksMinRefetch,
        null,
        null,
        null,
    )

    /**
     * The server URL in canonical form — trailing slashes removed, the scheme lowercased, the port without leading zeros
     * and dropped when it is the scheme default (http 80, https 443); host and path exactly as given. Keycloak writes its
     * `iss` that way, and every URL the SDK derives (issuer, OIDC endpoints, JWKS, admin) starts from this value — except
     * the issuer and the authorization URL, which start from [frontendUrl] when it is set.
     */
    public val serverUrl: String

    /**
     * The public URL browsers use and that Keycloak writes in the token `iss` (its hostname, or the realm's Frontend URL),
     * when it differs from [serverUrl], which the SDK itself calls. When set, the expected issuer and the authorization URL
     * come from it, while token, introspection, logout, JWKS and admin requests still go to [serverUrl]. Unset (null) or
     * exactly `""` means [serverUrl], and then reads back as null. A set value is validated and canonicalised like
     * [serverUrl] — a refused one throws [KeycloakConfigException] at construction.
     */
    public val frontendUrl: String?

    // 정확히 "" 도 미설정과 같다(clientId) — 공백만 있는 값은 그대로 기대값이다.
    public val expectedAudience: String = expectedAudience?.takeUnless { it.isEmpty() } ?: clientId
    private val secret: CharArray? = clientSecret?.copyOf()
    public val clientSecret: CharArray? get() = secret?.copyOf()

    init {
        // 검사 순서(serverUrl 비었음 · realm · clientId · 알고리즘 · serverUrl 문법)는 그대로다 — 규칙 자체는 ConfigRules 가
        // 소유하고 공개 `OidcEndpoints.forRealm(serverUrl, realm)` 도 같은 것을 부른다.
        ConfigRules.requireServerUrlPresent(serverUrl)
        ConfigRules.requireRealm(realm)
        if (clientId.isBlank()) throw KeycloakConfigException("Missing required config: clientId")
        // 빈 목록이 먼저(그 문구 그대로), 그다음 검증기가 실제로 검증하는 목록 밖의 이름(jwt.kt SUPPORTED_SIGNATURE_ALGORITHMS).
        requireSupportedSignatureAlgorithms(signatureAlgorithms)
        this.serverUrl = ConfigRules.canonicalServerUrl(serverUrl)
        // serverUrl 과 같은 규칙 · 같은 정규형 · 같은 자리(serverUrl 바로 뒤) — 메시지만 필드 이름이 다르다. 정확히 "" 는 미설정이다
        // (expectedAudience 와 같은 규약). 공백만 있는 값은 미설정이 아니라 거부된다(공백 문자).
        this.frontendUrl = frontendUrl?.takeUnless { it.isEmpty() }?.let { ConfigRules.canonicalUrl("frontendUrl", it) }
        // ⚠️ 음수·Int 초과는 Nimbus HTTPRequest 가 IllegalArgumentException, long 을 넘는 Duration 은
        // toMillis() 가 ArithmeticException 으로 샌다(실측). 1ms 미만은 0(=무한 대기)이 되므로 구성 시점에
        // 필드 이름으로 거부한다.
        requireTimeoutMillis("connectTimeout", connectTimeout)
        requireTimeoutMillis("readTimeout", readTimeout)
        // 음수는 의미가 없어 자매(go·dotnet·node·python·php)와 Java 처럼 생성 시 거부한다(null 은 타입이 막는다).
        if (clockSkew.isNegative) throw KeycloakConfigException("clockSkew must be >= 0")
        // ⚠️ 검증기는 정수 초를 Nimbus 의 Int(setMaxClockSkew)로 넘긴다 — 넘치면 toInt() 가 감겨 2^31 초는 음수, 2^32+30 초는
        // 30 초가 됐다(조용히 다른 허용폭, Java 자매 동형). 소수 초는 내림 그대로다(더 엄격할 뿐 — 1500 ms 는 계속 받는다).
        if (clockSkew.seconds > Int.MAX_VALUE) throw KeycloakConfigException("clockSkew must be <= ${Int.MAX_VALUE} seconds")
        if (jwksMinRefetch.isNegative) throw KeycloakConfigException("jwksMinRefetch must be >= 0")
        // 밀리초로 못 나타내는 값은 첫 validate() 의 toMillis() 에서 ArithmeticException 으로 샜다(독립 레그 실측,
        // Java 자매). 5 분 이상은 JwtValidator 가 이미 거부한다 — 여기서는 표현 가능성만 본다(이 상한 이하면 안 넘친다).
        if (jwksMinRefetch > Duration.ofMillis(Long.MAX_VALUE)) {
            throw KeycloakConfigException("jwksMinRefetch is too large")
        }
        // ⚠️ 초기화되지 않은 SSLContext(IllegalStateException) · DTLS 컨텍스트(UnsupportedOperationException)는 여기서 거부한다 — 안
        // 그러면 첫 요청에서 JDK 예외가 공개 API 로 샌다(§4, Java 자매 동형). 메시지는 필드만 싣는다.
        if (sslContext != null) {
            try {
                sslContext.socketFactory
            } catch (e: RuntimeException) {
                throw KeycloakConfigException("sslContext must be an initialised TLS context")
            }
        }
        // 시크릿이 아닌 방식(인증서 · 서명한 JWT)에 시크릿을 함께 주면 어느 쪽을 보낼지 모호하다 — 구성 시점에 거부한다(빈 배열도
        // 「설정됨」이다). 메시지는 필드 이름과 방식 이름만 싣는다(시크릿 값 · 키는 되울리지 않는다).
        if (clientAuthentication != null && clientSecret != null) {
            throw KeycloakConfigException("clientSecret must not be set when client authentication is ${clientAuthentication.method}")
        }
    }

    private fun requireTimeoutMillis(
        field: String,
        timeout: Duration,
    ) {
        val millis =
            try {
                timeout.toMillis()
            } catch (e: ArithmeticException) {
                throw KeycloakConfigException("$field must be between 1 ms and ${Int.MAX_VALUE} ms", e)
            }
        if (millis < 1L || millis > Int.MAX_VALUE.toLong()) {
            throw KeycloakConfigException("$field must be between 1 ms and ${Int.MAX_VALUE} ms")
        }
    }

    // 인증 방식은 설정했을 때만 싣는다 — 기본 모드의 문자열은 그대로다.
    override fun toString(): String =
        "KeycloakConfig(serverUrl=$serverUrl, realm=$realm, clientId=$clientId, clientSecret=${mask(secret)}" +
            (clientAuthentication?.let { ", clientAuthentication=${it.method}" } ?: "") + ")"
}

// serverUrl · realm 규칙의 유일한 구현 — KeycloakConfig 와 공개 `OidcEndpoints.forRealm(serverUrl, realm)` 이 같이 쓴다. 같은 입력이면
// 같은 KeycloakConfigException(같은 메시지)이거나 같은 정규형이다. ⚠️ 공개 클래스에 companion 을 달면 공개 `Companion` 필드가
// 생기므로 internal object 로 둔다.
internal object ConfigRules {
    fun requireServerUrlPresent(serverUrl: String) {
        if (serverUrl.trimEnd('/').isBlank()) throw KeycloakConfigException("Missing required config: serverUrl")
    }

    fun requireRealm(realm: String) {
        if (realm.isBlank()) throw KeycloakConfigException("Missing required config: realm")
        // ⚠️ 정확히 "." · ".." 는 /admin/realms/{realm} · /realms/{realm}/… 경로를 접는다(admin 인자 쪽 규칙과 동형).
        if (realm == "." || realm == "..") throw KeycloakConfigException("realm cannot be \".\" or \"..\"")
        // 짝 없는 서로게이트 — Keycloak 에 있을 수 없는 이름이고, toByteArray 는 '?' 로 바꿔 다른 realm 을 부른다.
        if (!Charsets.UTF_8.newEncoder().canEncode(realm)) throw KeycloakConfigException("realm has no valid UTF-8 encoding")
    }

    // 비어 있지 않은 serverUrl(requireServerUrlPresent 를 지난 값)을 검사하고 정규형을 돌려준다.
    fun canonicalServerUrl(serverUrl: String): String = canonicalUrl("serverUrl", serverUrl)

    // serverUrl 과 frontendUrl 이 함께 쓰는 유일한 규칙 — [field] 는 거부 메시지의 필드 이름뿐이다(`<field> must be an absolute …`).
    fun canonicalUrl(
        field: String,
        value: String,
    ): String {
        // ⚠️ 상대 serverUrl 은 첫 호출에서 Nimbus SerializeException, 공백이 섞인 값은 URISyntaxException
        // 으로 공개 API 에 샌다(실측). 절대 http(s) 와 authority 만 받고 입력 전체는 메시지에 넣지 않는다.
        // 언더스코어 호스트는 registry-based authority 라 getHost() 가 null — 호스트는 URL 쪽에서 본다.
        // 공백 · 제어 문자는 끝 슬래시를 떼기 전 입력 그대로 본다 — 여기서 `value` 는 호출자가 준 날 값이다.
        if (value.any { it.code <= 0x20 || it.code == 0x7f }) {
            throw badUrl(field, "contains whitespace or a control character")
        }
        val trimmed = value.trimEnd('/')
        validateUrl(field, trimmed)
        return canonicalForm(trimmed)
    }

    // serverUrl(·frontendUrl) 검증. 사유만 싣고 원인도 붙이지 않는다 — URISyntaxException.message 는 입력 전체를 되울리고, 원인
    // 사슬은 printStackTrace 의 「Caused by:」 로 찍힌다. 아홉 언어 공유 규칙 (a)–(f), Java 자매와 동형.
    private fun validateUrl(
        field: String,
        serverUrl: String,
    ) {
        val uri =
            try {
                URI(serverUrl)
            } catch (e: URISyntaxException) {
                throw badUrl(field, e.reason)
            }
        if (!uri.isAbsolute) throw badUrl(field, "not absolute")
        if (!isHttpOrHttps(uri.scheme)) throw badUrl(field, "scheme must be http or https")
        // "http:foo" 는 스킴이 http 인 불투명 URI 라 toURL() 도 성공한다 — authority 부재를 따로 본다.
        if (uri.rawAuthority == null) throw badUrl(field, "missing authority")
        if (uri.rawQuery != null || uri.rawFragment != null) throw badUrl(field, "query or fragment not allowed")
        val url =
            try {
                uri.toURL()
            } catch (e: MalformedURLException) {
                // 예: "http://::1" — URI 는 파싱되지만 toURL() 이 MalformedURLException 으로 실패한다(실측). ⚠️ 사유는
                // 고정이다 — 이 예외의 메시지는 입력 조각을 인용한다(`Error at index 0 in: ":1:80"` — 실측, Java 자매).
                throw badUrl(field, "unparseable")
            }
        // "http://:8080" 은 URI 가 registry-based authority 로 받고 toURL() 도 통과한다 — 빈 호스트를 따로 본다.
        if (url.host.isEmpty()) throw badUrl(field, "missing host")
        // ⚠️ URL 은 포트를 Integer.parseInt 로 읽어 부호를 받는다 — `:+80` · `:-1` 이 통과했다(실측, Java 자매). 밑줄
        // 호스트는 URI 가 registry-based 라 포트 문법을 보지 않는다. 적힌 포트는 ASCII 숫자만이다.
        val hostPort = url.authority.substringAfterLast('@')
        val colon = hostPort.indexOf(':', hostPort.lastIndexOf(']') + 1)
        val port = if (colon < 0) "" else hostPort.substring(colon + 1)
        if (port.any { it !in "0123456789" }) throw badUrl(field, "port must be digits")
        // ⚠️ 포트 범위는 URI·URL 어느 쪽도 보지 않는다 — :65536 은 여기까지 통과하고 연결 시점에 IAE("port out
        // of range")로 샜다(독립 레그 실측, Java 자매). URL 의 포트를 본다 — 밑줄 호스트는 URI 가 포트를 못 읽는다.
        // -1 은 생략이다. 빈 포트(`host:`)도 1–65535 밖이다 — URL 은 그것을 생략(-1)으로 읽는다(실측).
        if (url.port == 0 || url.port > 65535 || (colon >= 0 && port.isEmpty())) throw badUrl(field, "port out of range")
        // ⚠️ userinfo 는 받지 않는다 — Keycloak 의 iss 에는 없어 모든 토큰이 거부됐다. 사유는 고정이다(입력 조각을 싣지 않는다).
        if ('@' in authorityOf(serverUrl)) throw badUrl(field, "userinfo not allowed")
    }

    // `://` 뒤부터 첫 `/` 앞(없으면 끝)까지 — 검증을 지난 값에만 쓴다(?·# 는 이미 거부됐다).
    private fun authorityOf(serverUrl: String): String = serverUrl.substringAfter("://").substringBefore('/')

    // 검증을 지난 serverUrl 의 정규형 — 스킴 소문자 · host 그대로 · 포트는 앞자리 0 을 떼고 스킴 기본값(http 80 · https 443)이면
    // 생략 · 경로 그대로. Keycloak 26.6.4 의 iss 가 이 모양이다(host 대소문자는 유지한다). URL 라이브러리의 재직렬화가 아니라
    // 문자열 연산이다 — 라이브러리는 host 를 소문자로 바꾸거나 경로를 다시 인코딩한다. Java 자매와 동형.
    private fun canonicalForm(serverUrl: String): String {
        val scheme = serverUrl.substringBefore("://").lowercase(Locale.ROOT)
        val authority = authorityOf(serverUrl)
        val path = serverUrl.substring(serverUrl.indexOf("://") + 3 + authority.length)
        val colon = authority.lastIndexOf(':')
        if (colon < authority.lastIndexOf(']') + 1) return "$scheme://$authority$path" // 포트 없음
        // 검증이 같은 글자열을 1–65535 의 ASCII 숫자로 확인했다 — 십진 값으로 다시 쓰면 앞자리 0 이 떨어진다.
        val port = authority.substring(colon + 1).toInt().toString()
        val isDefault = (scheme == "http" && port == "80") || (scheme == "https" && port == "443")
        return "$scheme://${authority.substring(0, colon)}${if (isDefault) "" else ":$port"}$path"
    }

    private fun badUrl(
        field: String,
        reason: String?,
    ): KeycloakConfigException = KeycloakConfigException("$field must be an absolute http(s) URL: $reason")

    // 절대 URI 만 여기 온다 — 스킴은 null 이 아니다.
    private fun isHttpOrHttps(scheme: String): Boolean =
        scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)
}
