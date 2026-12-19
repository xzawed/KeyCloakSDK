package io.github.xzawed.keycloak

import java.net.MalformedURLException
import java.net.URI
import java.net.URISyntaxException
import java.time.Duration
import java.util.Locale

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
) {
    /**
     * The server URL in canonical form — trailing slashes removed, the scheme lowercased, the port without leading zeros
     * and dropped when it is the scheme default (http 80, https 443); host and path exactly as given. Keycloak writes its
     * `iss` that way, and every URL the SDK derives (issuer, OIDC endpoints, JWKS, admin) starts from this value.
     */
    public val serverUrl: String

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

    override fun toString(): String = "KeycloakConfig(serverUrl=$serverUrl, realm=$realm, clientId=$clientId, clientSecret=${mask(secret)})"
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
    }

    // 비어 있지 않은 serverUrl(requireServerUrlPresent 를 지난 값)을 검사하고 정규형을 돌려준다.
    fun canonicalServerUrl(serverUrl: String): String {
        // ⚠️ 상대 serverUrl 은 첫 호출에서 Nimbus SerializeException, 공백이 섞인 값은 URISyntaxException
        // 으로 공개 API 에 샌다(실측). 절대 http(s) 와 authority 만 받고 입력 전체는 메시지에 넣지 않는다.
        // 언더스코어 호스트는 registry-based authority 라 getHost() 가 null — 호스트는 URL 쪽에서 본다.
        // 공백 · 제어 문자는 끝 슬래시를 떼기 전 입력 그대로 본다 — 여기서 `serverUrl` 은 호출자가 준 날 값이다.
        if (serverUrl.any { it.code <= 0x20 || it.code == 0x7f }) {
            throw badServerUrl("contains whitespace or a control character")
        }
        val trimmed = serverUrl.trimEnd('/')
        validateServerUrl(trimmed)
        return canonicalForm(trimmed)
    }

    // serverUrl 검증. 사유만 싣고 원인도 붙이지 않는다 — URISyntaxException.message 는 입력 전체를 되울리고, 원인
    // 사슬은 printStackTrace 의 「Caused by:」 로 찍힌다. 아홉 언어 공유 규칙 (a)–(f), Java 자매와 동형.
    private fun validateServerUrl(serverUrl: String) {
        val uri =
            try {
                URI(serverUrl)
            } catch (e: URISyntaxException) {
                throw badServerUrl(e.reason)
            }
        if (!uri.isAbsolute) throw badServerUrl("not absolute")
        if (!isHttpOrHttps(uri.scheme)) throw badServerUrl("scheme must be http or https")
        // "http:foo" 는 스킴이 http 인 불투명 URI 라 toURL() 도 성공한다 — authority 부재를 따로 본다.
        if (uri.rawAuthority == null) throw badServerUrl("missing authority")
        if (uri.rawQuery != null || uri.rawFragment != null) throw badServerUrl("query or fragment not allowed")
        val url =
            try {
                uri.toURL()
            } catch (e: MalformedURLException) {
                // 예: "http://::1" — URI 는 파싱되지만 toURL() 이 MalformedURLException 으로 실패한다(실측). ⚠️ 사유는
                // 고정이다 — 이 예외의 메시지는 입력 조각을 인용한다(`Error at index 0 in: ":1:80"` — 실측, Java 자매).
                throw badServerUrl("unparseable")
            }
        // "http://:8080" 은 URI 가 registry-based authority 로 받고 toURL() 도 통과한다 — 빈 호스트를 따로 본다.
        if (url.host.isEmpty()) throw badServerUrl("missing host")
        // ⚠️ URL 은 포트를 Integer.parseInt 로 읽어 부호를 받는다 — `:+80` · `:-1` 이 통과했다(실측, Java 자매). 밑줄
        // 호스트는 URI 가 registry-based 라 포트 문법을 보지 않는다. 적힌 포트는 ASCII 숫자만이다.
        val hostPort = url.authority.substringAfterLast('@')
        val colon = hostPort.indexOf(':', hostPort.lastIndexOf(']') + 1)
        val port = if (colon < 0) "" else hostPort.substring(colon + 1)
        if (port.any { it !in "0123456789" }) throw badServerUrl("port must be digits")
        // ⚠️ 포트 범위는 URI·URL 어느 쪽도 보지 않는다 — :65536 은 여기까지 통과하고 연결 시점에 IAE("port out
        // of range")로 샜다(독립 레그 실측, Java 자매). URL 의 포트를 본다 — 밑줄 호스트는 URI 가 포트를 못 읽는다.
        // -1 은 생략이다. 빈 포트(`host:`)도 1–65535 밖이다 — URL 은 그것을 생략(-1)으로 읽는다(실측).
        if (url.port == 0 || url.port > 65535 || (colon >= 0 && port.isEmpty())) throw badServerUrl("port out of range")
        // ⚠️ userinfo 는 받지 않는다 — Keycloak 의 iss 에는 없어 모든 토큰이 거부됐다. 사유는 고정이다(입력 조각을 싣지 않는다).
        if ('@' in authorityOf(serverUrl)) throw badServerUrl("userinfo not allowed")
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

    private fun badServerUrl(reason: String?): KeycloakConfigException =
        KeycloakConfigException("serverUrl must be an absolute http(s) URL: $reason")

    // 절대 URI 만 여기 온다 — 스킴은 null 이 아니다.
    private fun isHttpOrHttps(scheme: String): Boolean =
        scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)
}
