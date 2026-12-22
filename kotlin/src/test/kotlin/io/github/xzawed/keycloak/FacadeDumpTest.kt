package io.github.xzawed.keycloak

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.containing
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.github.xzawed.keycloak.admin.AdminClient
import kotlinx.coroutines.test.runTest
import org.keycloak.representations.idm.CredentialRepresentation
import org.keycloak.representations.idm.UserRepresentation
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Duration
import java.util.Base64
import java.util.Collections
import java.util.Date
import java.util.IdentityHashMap
import java.util.Locale
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import java.lang.reflect.Array as ReflectArray

// 바닥 계약(기본 문자열 표현이 비밀을 찍지 않는다)을 **손으로 고른 값 타입이 아니라 도달 가능한 객체 전부**에
// 건다. `TokensTest`·`ConfigTest` 는 값 타입의 toString 을 하나씩 재는데, 자매 Go·PHP·.NET 에서는 그 밖의
// **파사드**가 새고 있었다(#592·#593·#594). Go `facade_dump_test.go`·PHP `FacadeDumpTest` 와 같은 모양이다.
//
// ⚠️ **새 자리를 스스로 찾는 것이 요점이다**(등록부 `guard-detection-surface-hand-narrowed`). 검사 대상은
// (1) 공개 API 로 만든 뿌리에서 리플렉션으로 **닿는 이 SDK 의 객체 전부**(private 필드, 하위 라이브러리 객체를
// 거쳐야 닿는 것까지)이고, (2) 컴파일된 main 클래스 디렉터리를 훑어 얻은 **선언 타입 전수**가 그 걷기에
// 걸렸는지 대조한다. 선언은 Kotlin 메타데이터 kind=CLASS 로 가른다 — 람다·코루틴 continuation(kind 3)과
// 파일 파사드(kind 2)는 소스의 타입 선언이 아니다. 인스턴스 상태가 없는 타입(인터페이스·companion)은 규칙으로
// 빠지고, 그 밖의 면제는 이유와 함께 [DUMP_EXEMPT] 에 적는다.
//
// 바닥 경로: `toString()` · 문자열 템플릿 `"$obj"`(data class 는 생성자 프로퍼티를 찍는다) · 예외는
// `stackTraceToString()` 까지(로거가 예외를 찍는 기본 경로 — 원인 사슬의 메시지가 실린다).
//
// ⚠️ 하네스 위생(PHP 의 교훈): 테스트 소스에서 온 객체(공급자에 넘긴 fetch 람다 등)는 걷지 않는다 — 그 안으로
// 들어가면 하네스가 쥔 것이 SDK 가 쥔 것처럼 도달로 잡힌다. 카나리아는 인스턴스가 아니라 파일 수준 상수와
// 지역값에 두고, 뿌리를 만드는 함수도 멤버가 아니라 파일 수준이라 람다가 테스트 인스턴스를 붙잡지 않는다.
//
// ⚠️ 한계: 카나리아는 뿌리를 만드는 호출이 흘려 넣은 비밀뿐이다. admin 에는 소비자 주입 TokenProvider 경로가
// 없다(admin 이 토큰을 자체 소유 — 루트 CLAUDE.md §4) — 기본 경로 하나만 잰다. 정적 필드는 걷지 않는다.
// JDK 모듈의 보관 자리는 공개 API 로 여는 것만 열린다(Map·Collection·배열·Throwable 원인·AtomicReference·Optional·
// 동적 프록시 핸들러) — ThreadLocal·Reference·Future 에만 매달린 SDK 객체는 못 본다. 프록시 핸들러를 열자 방문이
// 4887 → 8320 으로 늘었다(admin-client 리소스가 JDK 프록시다 — 독립 레그 Grok 의 지적을 실측으로 확인).
//
// ⚠️ SDK 클래스가 선언한 비밀 이름 필드([secretWords] · [DUMP_SECRET_WORDS])가 닿은 인스턴스마다 빈 값이면 실패한다 — 그 렌더링은
// 아무것도 증명하지 않는다(등록부 facade-dump-reached-empty-secret-field, 면제 [DUMP_EMPTY_SECRET_EXEMPT]). 남은 빈틈(구현하지
// 않는다): 비밀 이름 필드가 빈 값 아닌 자리표시자만 쥐는 것 · 평범한 이름의 필드에 든 비밀 · 인코딩된(base64 등) 비밀.

private const val DUMP_PKG = "io.github.xzawed.keycloak."
private const val DUMP_OIDC = "/realms/r/protocol/openid-connect"
private const val DUMP_SECRET = "CANARY-DUMP-CLIENT-SECRET"
private const val DUMP_ACCESS = "CANARY-DUMP-ACCESS-TOKEN"
private const val DUMP_REFRESH = "CANARY-DUMP-REFRESH-TOKEN"
private const val DUMP_GARBAGE = "CANARY-DUMP-GARBAGE-TOKEN"
private const val DUMP_PASSWORD = "CANARY-DUMP-ADMIN-PASSWORD"

// 200 인데 JSON 이 아닌 토큰 응답 본문 — 파서가 이 토큰을 예외 메시지로 인용한다(json-smart 는 통째로, Jackson 은
// 식별자 문자까지). 대시 없이 둔 것은 두 파서가 **전부** 인용하게 해 걷기의 전체 일치 검사가 잡게 하려는 것이다.
private const val DUMP_BODY = "CANARYDUMPMALFORMEDTOKENBODY"

// 멈춤 규칙(ClassLoader·Thread 에서 멈추고 JDK 모듈은 공개 API 로만 들어간다)이 새면 그래프 전체를 헤맨다.
private const val DUMP_MAX_VISITS = 1_000_000

// `kotlin.Metadata.kind` — 1 = 소스에 선언된 class/object/interface. 2 = 파일 파사드, 3 = 합성(람다·continuation).
private const val DUMP_KIND_CLASS = 1

/**
 * 걷기에 안 닿아도 되는 선언 타입(패키지 뒤 이름)과 그 이유. ⚠️ 이유 없는 면제는 넣지 않는다.
 *
 * auth·JWKS 운송(`BoundedTransport`)의 타입들은 정적 풀(프로세스에 하나)과 교환 하나의 스택에만 산다 — 걷기는 정적 필드를 걷지 않는다.
 * Java 는 `BoundedTransport$TlsKey` 하나만 면제했다(Java 의 나머지는 익명 클래스라 선언 파생이 뺀다). Kotlin 의 익명 객체는 메타데이터
 * kind=1 이라 이 파생이 선언으로 세므로, 운송은 이름 있는 중첩 클래스로 쓰고 여기 이유와 함께 적는다.
 */
private val DUMP_EXEMPT: Map<String, String> =
    mapOf(
        "BoundedTransport\$TlsKey" to
            "auth·JWKS 운송의 프로세스 풀이 연결에 다는 상태 표식 — 정적 풀에만 산다(뿌리에서 닿지 않는다). TLS 근원(소켓 팩토리·검증기)의 " +
            "약한 참조와 정체 해시뿐이라 비밀을 쥐지 않고, 문자열 표현은 상수다(BoundedTransportTest 의 TlsKey 사례)",
        "BoundedTransport\$BoundedPool" to "그 정적 풀 자체 — 프로세스에 하나라 공개 API 뿌리의 인스턴스 필드에서 닿지 않는다",
        "BoundedTransport\$BoundedConnection" to
            "정적 풀의 연결(HttpCore 기본 연결의 하위 타입) — 문자열 표현은 HttpCore 의 것(양 끝 주소)이다(BoundedTransportTest 의 연결 사례)",
        "BoundedTransport\$StatusLineFirstParser" to "그 연결마다 짓는 응답 해석기 — 그 연결(정적 풀)에만 산다",
        "BoundedTransport\$BoundedExecutor" to "정적 HttpClient 의 실행기 — 상태는 HttpCore 의 int 하나다",
        "BoundedTransport\$ScreenedLease" to "연결을 빌리는 동안만 사는 대여 — 빌린 뒤 버려진다",
        "BoundedTransport\$WireBoundedStream" to "교환 하나의 본문 스트림 — 교환이 끝나면 버려진다. 상태는 연결 지표와 수다",
        "BoundedTransport\$DeadlineSocket" to
            "정적 풀의 연결이 쥔 소켓(JDK 소켓의 하위 타입) — 문자열 표현은 JDK 의 것(양 끝 주소)이다. 더한 상태가 없다(마감은 스레드에 있다)",
        "BoundedTransport\$DeadlinedStream" to "그 소켓의 입력 스트림 감싸개 — 상태는 감싼 스트림뿐이다(마감은 스레드에 있다)",
        "admin.BoundedEngineBuilder" to "AdminClient 를 지을 때만 쓰는 RESTEasy 엔진 빌더 — 엔진을 지은 뒤 버려진다(엔진이 이것을 쥐지 않는다)",
        "admin.NoEmptyReads" to
            "토큰 응답 가드가 본문을 상한+1 바이트까지 읽는 동안만 사는 스트림 감싸개 — 판정이 끝나면 버려진다. 상태는 감싼 스트림뿐이다",
        "admin.UnusableTokenResponse" to
            "admin 자기 그랜트의 거부(끝까지 온 쓸 수 없는 2xx) — RESTEasy 가 ResponseProcessingException 으로 감싸고, 파사드가 내는 SDK " +
            "예외의 원인 사슬은 RedactedCause 사본이라 원본이 SDK 뿌리에서 닿지 않는다(raw() 가 내는 하위 예외의 사슬에만 산다 — §4(b) " +
            "탈출구). 상태는 HTTP 상태 · 상수 메시지 · 결합 예외 원인뿐이다(TokenResponseGuardTest 의 거부 사례)",
        "OAuthErrorTokenResponse" to
            "admin 자기 그랜트의 오류 상태처럼 실패하는 2xx(200 의 OAuth 오류 응답 · 200 이 아닌 2xx) — admin.UnusableTokenResponse 와 같은 길로 " +
            "RESTEasy 가 감싸고 파사드의 SDK 예외 원인 사슬은 RedactedCause 사본이라 SDK 뿌리에서 닿지 않는다. 상태는 HTTP 상태 · 상수 " +
            "메시지 · OAuthErrorCode 가 허락한 코드(보낸 비밀과 겹치지 않는 [a-z_]{1,64} 이거나 null)뿐이다(TokenResponseClassTest 의 " +
            "success status OAuth error 사례)",
        "NotJsonTokenResponse" to
            "admin 자기 그랜트의 Content-Type 거부(오류가 아닌 200 의 미디어 타입이 application/json 이 아님 — 묶음 q 계약 C-G) — " +
            "admin.UnusableTokenResponse 와 같은 길로 RESTEasy 가 감싸고 파사드의 SDK 예외 원인 사슬은 RedactedCause 사본이라 SDK 뿌리에서 " +
            "닿지 않는다. 상태는 Throwable 의 것뿐이고 메시지는 상수다(받은 Content-Type 도 본문도 싣지 않는다 — TokenResponseGuardTest 의 " +
            "usable token response without a media type is not json 사례)",
        "RepeatedNameTokenResponse" to
            "admin 자기 그랜트의 이름 반복 거부(application/json 200 의 어느 객체가 같은 멤버 이름을 두 번 씀 — 묶음 r 계약 R1) — " +
            "NotJsonTokenResponse 와 같은 길로 RESTEasy 가 감싸고 파사드의 SDK 예외 원인 사슬은 RedactedCause 사본이라 SDK 뿌리에서 닿지 " +
            "않는다. 상태는 Throwable 의 것뿐이고 메시지는 상수다(본문의 이름도 값도 싣지 않는다 — AdminGrantRepeatedMemberNameTest 의 " +
            "zq9name · zq9value 검사)",
        "IdTokenTooLargeTokenResponse" to
            "admin 자기 그랜트의 id_token 상한 거부(application/json 200 의 id_token 이 받는 토큰의 길이 상한을 넘음 — 묶음 s 계약 E1) — " +
            "RepeatedNameTokenResponse 와 같은 길로 RESTEasy 가 감싸고 파사드의 SDK 예외 원인 사슬은 RedactedCause 사본이라 SDK 뿌리에서 " +
            "닿지 않는다. 상태는 Throwable 의 것뿐이고 메시지는 상수다(id_token 을 싣지 않는다 — AdminGrantRepeatedMemberNameTest 의 " +
            "id token cap 사례)",
        "NotUtf8JsonBody" to
            "admin 파사드의 2xx 본문이 UTF-8 JSON 텍스트가 아님(묶음 u U2) — 결합이 읽다 난 IOException 이라 RESTEasy 가 " +
            "ResponseProcessingException 으로 감싸고 파사드의 SDK 예외 원인 사슬은 RedactedCause 사본이라 SDK 뿌리에서 닿지 않는다(raw() 의 " +
            "본문은 판정하지 않아 거기에도 없다). 상태는 Throwable 의 것뿐이고 메시지는 상수다(본문을 싣지 않는다 — admin.AdminRestCharsetTest " +
            "의 refused 검사가 원인 사슬에 이 타입이 없음과 본문 조각이 없음을 함께 잰다)",
        "Utf8JsonInput" to
            "admin 파사드의 2xx 본문이 결합으로 흐르는 동안만 사는 판정 스트림 감싸개(묶음 u U2) — ReaderInterceptor 가 엔티티를 읽을 때 짓고 " +
            "읽기가 끝나면 버려진다(SDK 뿌리의 인스턴스 필드에서 닿지 않는다). 상태는 감싼 스트림과 판정 칸(정수 넷 · 불리언 하나)뿐이고 본문을 " +
            "쥐지 않는다(AdminRestCharsetStreamTest)",
        "RefusedTokenResponse" to
            "NotJsonTokenResponse · RepeatedNameTokenResponse · IdTokenTooLargeTokenResponse 의 봉인된 상위 타입 — 인스턴스는 그 셋뿐이라 " +
            "같은 이유로 닿지 않는다. 상태는 Throwable 의 것뿐이다(grantMessage 는 메시지에서 계산하는 게터다)",
        "JudgedResponse" to
            "토큰 · introspection 송신(CappedResponseSender.send, strict)이 돌려주는 판정을 실은 Nimbus HTTPResponse — 호출부(tokenResponse · " +
            "introspectionResponse · tokenError)가 읽는 동안 스택에만 산다: 이 걷기는 토큰을 받은 클라이언트 · 거부 예외 · 공급자 뿌리에서 " +
            "그 인스턴스에 닿지 않는다. 상태는 HTTPResponse 의 것(상태 · 헤더 · 본문)과 판정 둘(쓸 수 있는가 · JSON 텍스트가 아닌가)이고, " +
            "HTTPResponse · HTTPMessage 는 " +
            "toString 을 선언하지 않아 문자열 표현은 Object 의 것(클래스 이름 · 정체 해시)이다(javap — oauth2-oidc-sdk 11.39)",
    )

/**
 * 알려진 누출 — `"뿌리|카나리아"` → 사유. SDK 를 여기서 고치지 않는다: 새 누출은 `UNTRIAGED — reported` 로
 * 적고 보고한다. ⚠️ 고쳐져 더 안 새면 **여기서 지워야 통과한다**(낡은 항목 검사).
 */
private val DUMP_KNOWN_LEAKS: Map<String, String> = emptyMap()

/**
 * 비밀 이름 필드가 빈 값으로만 닿아도 되는 `선언 클래스(패키지 뒤 이름).필드` 와 그 이유(등록부 facade-dump-reached-empty-secret-field).
 * ⚠️ 이유 없는 면제는 넣지 않는다. 더는 「닿았고 빈 값뿐」이 아니면(채워졌거나 · 안 닿거나 · 선언이 없어지면) 낡은 면제로 실패한다.
 */
private val DUMP_EMPTY_SECRET_EXEMPT: Map<String, String> = emptyMap()

// 비밀 낱말 — 낱말 단위로만 맞춘다(`keycloak` 은 `key` 가 아니다). 아홉 언어가 같은 집합이다.
private val DUMP_SECRET_WORDS =
    setOf("secret", "password", "passwd", "passphrase", "token", "credential", "verifier", "private", "key", "bearer")

internal class FacadeDumpTest {
    @Test
    fun `reachable objects do not render secrets on the floor paths`() =
        runTest(timeout = 120.seconds) {
            val server = WireMockServer(wireMockConfig().dynamicPort())
            server.start()
            val closing = mutableListOf<AutoCloseable>()
            try {
                val (roots, canaries) = dumpRoots(server, closing)
                val own = sourceOf(KeycloakConfig::class.java)
                val walker = DumpWalker(canaries, own.toString(), sourceOf(FacadeDumpTest::class.java).toString())
                roots.forEach { (name, obj) -> walker.walk(name, obj) }
                assertTrue(walker.unmeasured.isEmpty(), "걷기가 이 자리를 못 잰다:\n" + walker.unmeasured.joinToString("\n"))

                val unknown = walker.leaks.filterKeys { it !in DUMP_KNOWN_LEAKS }
                assertTrue(unknown.isEmpty(), "기본 표현이 비밀을 찍는다:\n" + unknown.values.flatten().joinToString("\n"))
                val stale = DUMP_KNOWN_LEAKS.keys - walker.leaks.keys
                assertTrue(stale.isEmpty(), "알려진 누출이 더 안 난다 — 고쳐졌으면 DUMP_KNOWN_LEAKS 에서 지워라: $stale")

                val declared = declaredTypes(own, KeycloakConfig::class.java.classLoader)
                assertTrue(declared.size >= 20, "main 클래스에서 선언을 거의 못 찾았다(${declared.size}) — 파생이 공허하다")
                // 비밀 이름 필드가 닿은 인스턴스마다 빈 값이면 그 렌더링은 아무것도 증명하지 않는다(등록부
                // facade-dump-reached-empty-secret-field) — 같은 실패 메시지에 싣는다.
                val problems = reconcile(declared, walker.reached) + emptySecretFields(walker.ownFields)
                assertTrue(problems.isEmpty(), problems.joinToString("\n"))
                val byRule = declared.filter { it.name !in walker.reached && !holdsInstanceState(it) }
                println(
                    "FacadeDumpTest: 뿌리 ${roots.size} · 방문 ${walker.visited} · " +
                        "도달한 선언 타입 ${declared.count { it.name in walker.reached }}/${declared.size} · " +
                        "상태 없음 규칙으로 빠짐 ${byRule.map { it.name.removePrefix(DUMP_PKG) }} · " +
                        "들어가지 않은 하네스 객체 ${walker.harnessSkipped} · " +
                        "비밀 이름 필드 ${walker.ownFields.keys.count { isSecretNamed(it.substringAfterLast('.')) }}" +
                        "(빈 값뿐 면제 ${DUMP_EMPTY_SECRET_EXEMPT.size})",
                )
            } finally {
                closing.forEach { it.close() }
                server.stop()
            }
        }

    /** 비밀 이름 판정의 경계 — 낱말 단위다(`keycloak` 은 `key` 가 아니다). */
    @Test
    fun `secret name rule matches whole words only`() {
        assertEquals(listOf("id", "token"), secretWords("IDToken"))
        assertEquals(listOf("client", "secret"), secretWords("<ClientSecret>k__BackingField"))
        assertEquals(listOf("refresh", "token"), secretWords("refreshToken\$delegate"))
        val yes = "clientSecret accessToken IDToken password passwd passphrase credentials codeVerifier privateKey keys"
        val alsoYes = "bearer api_secret x-token a.token @token #token SECRETS"
        for (n in "$yes $alsoYes".split(' ')) assertTrue(isSecretNamed(n), n)
        val no = listOf("keycloak", "keycloakUrl", "monkey", "tokenizer", "secretary", "keystore", "scope", "expiresAt", "this\$0")
        for (n in no) assertFalse(isSecretNamed(n), n)
    }
}

// `internal` 인 것(DumpRoots·dumpRoots·DumpWalker·declaredTypes)은 적대 경로 행렬(`HostilePathMatrixTest`)이 같은
// 뿌리·걷기·선언 파생을 다시 쓰기 때문이다 — 걷기를 둘로 만들지 않는다.
internal data class DumpRoots(
    val roots: List<Pair<String, Any>>,
    val canaries: Map<String, String>,
)

private fun sourceOf(cls: Class<*>): URL = checkNotNull(cls.protectionDomain?.codeSource?.location) { "$cls 의 코드 출처가 없다" }

private fun json(
    status: Int,
    body: String,
): ResponseDefinitionBuilder = aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)

private fun signed(
    key: RSAKey,
    issuer: String,
    extra: Map<String, Any> = emptyMap(),
): String {
    val claims =
        JWTClaimsSet
            .Builder()
            // 액세스 토큰 모양 — typ "Bearer"(validate 는 Bearer · DPoP 만 받는다). id_token 은 extra 의 typ "ID" 가 이긴다.
            .claim("typ", "Bearer")
            .issuer(issuer)
            .audience("c")
            .subject("u1")
            .issueTime(Date())
            .expirationTime(Date(System.currentTimeMillis() + 60_000))
    extra.forEach { (k, v) -> claims.claim(k, v) }
    val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build(), claims.build())
    jwt.sign(RSASSASigner(key))
    return jwt.serialize()
}

// 공개 API 로 뿌리를 만들고, 그 과정이 흘려 넣은 비밀 전부를 카나리아로 돌려준다. 파일 수준 함수다 — 멤버로
// 두면 안의 람다가 테스트 인스턴스를 붙잡는다.
internal suspend fun dumpRoots(
    server: WireMockServer,
    closing: MutableList<AutoCloseable>,
): DumpRoots {
    val key = RSAKeyGenerator(2048).keyID("k1").generate()
    val issuer = "${server.baseUrl()}/realms/r"
    val config = KeycloakConfig(server.baseUrl(), "r", "c", DUMP_SECRET.toCharArray())
    val kc = KeycloakClient.create(config).also { closing += it }

    // 인가 요청이 먼저다 — id_token 이 그 nonce 를 실어야 exchangeCode 의 강화 검증을 통과한다(typ 은 Keycloak 의 id_token 처럼 "ID").
    val ar = kc.auth.createAuthorizationRequest("https://app/cb")
    val idToken = signed(key, issuer, mapOf("nonce" to ar.nonce, "typ" to "ID"))
    val rawJwt = signed(key, issuer)
    val basic = Base64.getEncoder().encodeToString("c:$DUMP_SECRET".toByteArray())

    // 가짜 IdP — 경로로 응답을 고른다(호출 순서가 바뀌어도 안 깨진다). admin 의 내장 TokenManager 도 같은
    // 토큰 엔드포인트에서 카나리아 액세스 토큰을 받아 캐시한다.
    server.stubFor(
        post(urlEqualTo("$DUMP_OIDC/token")).willReturn(
            json(
                200,
                """{"access_token":"$DUMP_ACCESS","token_type":"Bearer","expires_in":300,""" +
                    """"refresh_token":"$DUMP_REFRESH","id_token":"$idToken"}""",
            ),
        ),
    )
    server.stubFor(
        post(urlEqualTo("$DUMP_OIDC/token/introspect"))
            .willReturn(json(200, """{"active":true,"username":"svc","client_id":"c","sub":"u1"}""")),
    )
    server.stubFor(get(urlEqualTo("$DUMP_OIDC/certs")).willReturn(json(200, JWKSet(key.toPublicJWK()).toString())))
    server.stubFor(
        post(urlEqualTo("/realms/bad/protocol/openid-connect/token"))
            .willReturn(json(401, """{"error":"invalid_client","error_description":"Invalid client credentials"}""")),
    )
    server.stubFor(post(urlEqualTo("/realms/malformed/protocol/openid-connect/token")).willReturn(json(200, DUMP_BODY)))
    // 크기 상한(1,048,576 바이트)을 한 바이트 넘는 토큰 응답 — 카나리아 토큰을 싣고 JSON 공백으로 부풀렸다.
    val oversizedBody = """{"access_token":"$DUMP_ACCESS","token_type":"Bearer","expires_in":300}""".padEnd(1_048_577)
    server.stubFor(post(urlEqualTo("/realms/oversized/protocol/openid-connect/token")).willReturn(json(200, oversizedBody)))
    // access_token 안의 잘못된 UTF-8(0xFF 0xFE) — 끝까지 온 쓸 수 없는 응답(원인 ResponseNotUtf8Exception)을 얻는다.
    val notUtf8Body =
        """{"access_token":"$DUMP_ACCESS""".toByteArray() + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            """","token_type":"Bearer","expires_in":300,"refresh_token":"$DUMP_REFRESH"}""".toByteArray()
    server.stubFor(
        post(urlEqualTo("/realms/notutf8/protocol/openid-connect/token")).willReturn(
            aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(notUtf8Body),
        ),
    )
    server.stubFor(get(urlEqualTo("/admin/realms/r/users/missing")).willReturn(json(404, """{"error":"User not found"}""")))
    server.stubFor(post(urlEqualTo("/admin/realms/r/users")).willReturn(json(409, """{"errorMessage":"User exists"}""")))
    server.stubFor(get(urlEqualTo("/admin/realms/r/roles/forbidden")).willReturn(json(403, """{"error":"forbidden"}""")))
    server.stubFor(get(urlEqualTo("/admin/realms/r/groups/boom")).willReturn(json(500, """{"error":"unknown_error"}""")))

    val cc = kc.auth.clientCredentialsToken()
    val exchanged = kc.auth.exchangeCode("code-1", ar.codeVerifier, "https://app/cb", ar.nonce)
    val introspection = kc.auth.introspect(DUMP_ACCESS)
    val validated = kc.auth.validate(rawJwt)
    val provider = ClientCredentialsTokenProvider(fetch = { kc.auth.clientCredentialsToken() })
    val providerToken = provider.accessToken()

    // admin 기본 경로 — 첫 호출이 내장 TokenManager 에 토큰을 캐시한다. 실패 응답이 곧 admin 오류 뿌리다.
    val admin = kc.admin
    val notFound = assertFailsWith<KeycloakAdminException.NotFound> { admin.users().get("missing") }
    val user =
        UserRepresentation().apply {
            username = "dump-user"
            credentials =
                listOf(
                    CredentialRepresentation().apply {
                        type = CredentialRepresentation.PASSWORD
                        value = DUMP_PASSWORD
                    },
                )
        }
    val conflict = assertFailsWith<KeycloakAdminException.Conflict> { admin.users().create(user) }
    val forbidden = assertFailsWith<KeycloakAdminException.Forbidden> { admin.roles().get("forbidden") }
    val other = assertFailsWith<KeycloakAdminException.Other> { admin.groups().get("boom") }

    // ⚠️ 카나리아가 실제로 흘러 들어갔는가 — 안 흘렀으면 아래 누출 검사는 없는 것을 찾으며 통과한다.
    assertContentEquals(DUMP_SECRET.toCharArray(), kc.config.clientSecret, "config 가 카나리아 시크릿을 쥐지 않는다")
    assertEquals(listOf(DUMP_ACCESS, DUMP_REFRESH), listOf(cc.accessToken, cc.refreshToken), "client-credentials TokenSet")
    assertEquals(
        listOf(DUMP_ACCESS, DUMP_REFRESH, idToken),
        listOf(exchanged.accessToken, exchanged.refreshToken, exchanged.idToken),
        "exchangeCode TokenSet",
    )
    assertEquals(DUMP_ACCESS, providerToken, "공급자가 카나리아 액세스 토큰을 캐시하지 않았다")
    assertTrue(ar.codeVerifier.length >= 43, "PKCE verifier 가 비었다")
    assertEquals("u1", validated.subject, "validate 가 서명한 JWT 를 받지 않았다")
    assertEquals("svc", introspection.username, "introspect 응답이 매핑되지 않았다")
    server.verify(postRequestedFor(urlEqualTo("$DUMP_OIDC/token")).withRequestBody(containing("code_verifier=${ar.codeVerifier}")))
    server.verify(postRequestedFor(urlEqualTo("$DUMP_OIDC/token/introspect")).withHeader("Authorization", equalTo("Basic $basic")))
    server.verify(getRequestedFor(urlEqualTo("/admin/realms/r/users/missing")).withHeader("Authorization", equalTo("Bearer $DUMP_ACCESS")))
    server.verify(postRequestedFor(urlEqualTo("/admin/realms/r/users")).withRequestBody(containing(DUMP_PASSWORD)))

    // 오류 타입 — 실제 실패 호출에서 얻는다.
    val bad = KeycloakConfig(server.baseUrl(), "bad", "c", DUMP_SECRET.toCharArray())
    val authError = assertFailsWith<KeycloakAuthException> { AuthClient(bad).clientCredentialsToken() }
    val validationError = assertFailsWith<TokenValidationException> { kc.auth.validate(DUMP_GARBAGE) }
    val downPort = ServerSocket(0).use { it.localPort }
    val down =
        KeycloakConfig(
            "http://127.0.0.1:$downPort",
            "r",
            "c",
            DUMP_SECRET.toCharArray(),
            connectTimeout = Duration.ofSeconds(2),
        )
    val authTransport = assertFailsWith<KeycloakTransportException> { AuthClient(down).introspect(DUMP_ACCESS) }
    val downAdmin = AdminClient(down).also { closing += it }
    val adminTransport = assertFailsWith<KeycloakTransportException> { downAdmin.users().get("missing") }
    val configError = assertFailsWith<KeycloakConfigException> { KeycloakConfig("", "r", "c", DUMP_SECRET.toCharArray()) }
    // 형식이 틀린 토큰 응답 — auth 의 파서 오류와 admin 내장 TokenManager 의 응답 처리 오류(#603 부류).
    val malformed = KeycloakConfig(server.baseUrl(), "malformed", "c", DUMP_SECRET.toCharArray())
    val malformedAuth = assertFailsWith<KeycloakAuthException> { AuthClient(malformed).clientCredentialsToken() }
    val malformedAdminClient = AdminClient(malformed).also { closing += it }
    // 끝까지 온 쓸 수 없는 토큰 응답 — 인증 오류다(등록부 token-response-class-divergent, 전에는 전송 오류)
    val malformedAdmin = assertFailsWith<KeycloakAuthException> { malformedAdminClient.users().get("missing") }
    server.verify(2, postRequestedFor(urlEqualTo("/realms/malformed/protocol/openid-connect/token")))
    // 상한을 넘는 토큰 응답 — auth 레인이 나머지를 읽지 않고 거부한다(원인은 상한만 말하는 SDK 내부 예외).
    val oversized = KeycloakConfig(server.baseUrl(), "oversized", "c", DUMP_SECRET.toCharArray())
    val oversizedAuth = assertFailsWith<KeycloakTransportException> { AuthClient(oversized).clientCredentialsToken() }
    // 2xx 본문이 UTF-8 이 아닌 토큰 응답 — 인증 오류다(원인은 무엇이 UTF-8 이 아닌지만 말하는 SDK 내부 예외).
    val notUtf8 = KeycloakConfig(server.baseUrl(), "notutf8", "c", DUMP_SECRET.toCharArray())
    val notUtf8Auth = assertFailsWith<KeycloakAuthException> { AuthClient(notUtf8).clientCredentialsToken() }
    // tls_client_auth 설정의 auth(시크릿 없이 인증서로 인증) — 그 설정과 인증 방식 값이 뿌리에서 닿는다. 시크릿을 함께 준 설정 오류는
    // 그 시크릿(카나리아)을 싣지 않아야 한다.
    val tlsClientAuth =
        AuthClient(KeycloakConfig(server.baseUrl(), "r", "c", clientAuthentication = ClientAuthentication.TlsClientAuth))
            .also { closing += it }
    val tlsSecretError =
        assertFailsWith<KeycloakConfigException> {
            KeycloakConfig(server.baseUrl(), "r", "c", DUMP_SECRET.toCharArray(), clientAuthentication = ClientAuthentication.TlsClientAuth)
        }
    // private_key_jwt 설정의 auth(그랜트 하나 뒤)와 admin(자원 호출 하나 뒤 — 단언 필터가 그 클라이언트에 걸린다) — 쥔 키(PEM 본문 조각
    // 카나리아)도 보낸 단언(카나리아)도 표현에 없어야 한다. 시크릿 충돌 · 키와 알고리즘 불일치의 설정 오류도 뿌리다.
    val pkJwt = ClientAuthentication.PrivateKeyJwt(PkjwtFixtures.pem("rsa2048"), "RS256", "dump-kid")
    val pkConfig = KeycloakConfig(server.baseUrl(), "r", "c", clientAuthentication = pkJwt)
    val pkAuth = AuthClient(pkConfig).also { closing += it }
    server.resetRequests()
    pkAuth.clientCredentialsToken()
    val assertion =
        PkjwtFixtures
            .form(server.findAll(postRequestedFor(urlEqualTo("$DUMP_OIDC/token"))).single().bodyAsString)
            .single { it.first == "client_assertion" }
            .second
    val pkAdmin = AdminClient(pkConfig).also { closing += it }
    runCatching { pkAdmin.users().get("missing") }
    val pkSecretError =
        assertFailsWith<KeycloakConfigException> {
            KeycloakConfig(server.baseUrl(), "r", "c", DUMP_SECRET.toCharArray(), clientAuthentication = pkJwt)
        }
    val pkKeyError = assertFailsWith<KeycloakConfigException> { ClientAuthentication.PrivateKeyJwt(PkjwtFixtures.pem("rsa2048"), "ES256") }

    val roots =
        listOf(
            "KeycloakClient.create" to kc,
            "admin" to admin,
            "users()" to admin.users(),
            "clients()" to admin.clients(),
            "realms()" to admin.realms(),
            "roles()" to admin.roles(),
            "groups()" to admin.groups(),
            "forRealm()" to admin.forRealm("other"),
            "forRealm().users()" to admin.forRealm("other").users(),
            "createAuthorizationRequest" to ar,
            "clientCredentialsToken" to cc,
            "exchangeCode" to exchanged,
            "introspect" to introspection,
            "validate" to validated,
            "ClientCredentialsTokenProvider" to provider,
            "auth error" to authError,
            "validation error" to validationError,
            "auth transport error" to authTransport,
            "admin transport error" to adminTransport,
            "config error" to configError,
            "malformed token response error" to malformedAuth,
            "admin malformed token response error" to malformedAdmin,
            "oversized token response error" to oversizedAuth,
            "token response that is not UTF-8 error" to notUtf8Auth,
            "tls_client_auth AuthClient" to tlsClientAuth,
            "tls_client_auth with clientSecret config error" to tlsSecretError,
            "private_key_jwt AuthClient" to pkAuth,
            "private_key_jwt admin" to pkAdmin,
            "private_key_jwt with clientSecret config error" to pkSecretError,
            "private_key_jwt key mismatch config error" to pkKeyError,
            "admin 404" to notFound,
            "admin 409" to conflict,
            "admin 403" to forbidden,
            "admin 500" to other,
        )
    val canaries =
        mapOf(
            "SECRET" to DUMP_SECRET,
            "ACCESS" to DUMP_ACCESS,
            "REFRESH" to DUMP_REFRESH,
            "ID" to idToken,
            "GARBAGE" to DUMP_GARBAGE,
            "PASSWORD" to DUMP_PASSWORD,
            "BODY" to DUMP_BODY,
            "VERIFIER" to ar.codeVerifier,
            "JWT" to rawJwt,
            // introspect 의 Basic 헤더 값 — 시크릿의 인코딩된 형태도 비밀이다(위 verify 가 실제 값임을 보였다).
            "BASIC" to basic,
            // private_key_jwt — 쥔 키의 PEM 본문 조각과 보낸 단언
            "PEM" to PkjwtFixtures.bodyFragment("rsa2048"),
            "ASSERTION" to assertion,
        )
    return DumpRoots(roots, canaries)
}

// 뿌리에서 닿는 객체 전부를 너비 우선으로 걷는다. SDK 타입(main 클래스 디렉터리에서 온 클래스)은 바닥 경로로
// 그려 카나리아를 찾고, 하위 라이브러리 객체는 그리지 않고 **통과만** 한다 — SDK 객체가 라이브러리 안쪽에만
// 매달려 있을 수 있다(예: JwtValidator → Nimbus 프로세서 사슬 → NoRedirectResourceRetriever).
internal class DumpWalker(
    private val canaries: Map<String, String>,
    private val own: String,
    private val harness: String,
) {
    private val seen: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
    private val sources = HashMap<Class<*>, String?>()

    /** 걷기에 걸린 SDK 타입(상위 타입 포함)의 이진 이름. */
    val reached: MutableSet<String> = sortedSetOf()

    /** 걷기에 걸린 SDK 객체 — 클래스 이진 이름마다 처음 닿은 것(적대 경로 행렬이 여기서 수신자를 꺼낸다). */
    val found: MutableMap<String, Any> = linkedMapOf()

    /** `"뿌리|카나리아"` → 그 누출을 본 자리들. */
    val leaks: MutableMap<String, MutableList<String>> = sortedMapOf()

    /** 걷기가 못 잰 자리 — 조용히 건너뛰면 걷기가 줄어든 것을 아무도 모른다(Go 는 같은 자리를 Fatal 로 멈춘다). */
    val unmeasured: MutableList<String> = mutableListOf()

    /** 들어가지 않은 하네스 객체의 클래스 — 위생 규칙이 무엇을 막았는지 사람이 대조할 수 있게 남긴다. */
    val harnessSkipped: MutableSet<String> = sortedSetOf()

    /**
     * SDK 클래스가 선언한 (원시값 아닌) 필드마다 — `선언 클래스 이진 이름.필드` → 닿은 인스턴스 가운데 하나라도 빈 값이 아니었는가.
     * 비밀 이름 필드가 빈 값으로만 닿았는지를 [emptySecretFields] 가 가른다(등록부 facade-dump-reached-empty-secret-field).
     * 기록만 한다 — 걷기와 적대 경로 행렬의 결과는 바뀌지 않는다.
     */
    val ownFields: MutableMap<String, Boolean> = sortedMapOf()

    var visited: Int = 0
        private set

    fun walk(
        root: String,
        start: Any,
    ) {
        val queue = ArrayDeque<Pair<Any, String>>()
        queue.addLast(start to root)
        while (queue.isNotEmpty()) {
            val (obj, path) = queue.removeFirst()
            if (!seen.add(obj)) continue
            check(++visited <= DUMP_MAX_VISITS) { "걷기가 $DUMP_MAX_VISITS 객체를 넘었다 — 멈춤 규칙이 샜다($path)" }
            val source = sourceOf(obj.javaClass)
            // 하네스 객체는 불투명하다 — 들어가면 하네스가 쥔 것이 SDK 도달로 잡힌다.
            if (source == harness) {
                harnessSkipped += obj.javaClass.name.removePrefix(DUMP_PKG)
                continue
            }
            if (source == own) {
                found.putIfAbsent(obj.javaClass.name, obj)
                record(obj.javaClass)
                render(root, obj, path)
            }
            children(obj, path) { v, p -> queue.addLast(v to p) }
        }
    }

    private fun sourceOf(cls: Class<*>): String? =
        if (cls in sources) {
            sources[cls]
        } else {
            cls.protectionDomain
                ?.codeSource
                ?.location
                ?.toString()
                .also { sources[cls] = it }
        }

    private fun record(cls: Class<*>) {
        val todo = ArrayDeque<Class<*>>()
        todo.addLast(cls)
        while (todo.isNotEmpty()) {
            val c = todo.removeFirst()
            if (sourceOf(c) != own || !reached.add(c.name)) continue
            c.superclass?.let { todo.addLast(it) }
            todo.addAll(c.interfaces)
        }
    }

    private fun render(
        root: String,
        obj: Any,
        path: String,
    ) {
        val outs = linkedMapOf("toString()" to obj.toString(), "\"\$obj\"" to "$obj")
        if (obj is Throwable) outs["stackTraceToString()"] = obj.stackTraceToString()
        for ((how, out) in outs) {
            for ((name, value) in canaries) {
                if (value in out) {
                    val type = obj.javaClass.name.removePrefix(DUMP_PKG)
                    leaks.getOrPut("$root|$name") { mutableListOf() } += "$path [$type] $how: 비밀 $name 이 원문으로 찍혔다"
                }
            }
        }
    }

    private fun children(
        obj: Any,
        path: String,
        push: (Any, String) -> Unit,
    ) {
        fun add(
            v: Any?,
            p: String,
        ) {
            if (v != null && !isLeaf(v)) push(v, p)
        }
        // JDK 모듈은 리플렉션으로 열리지 않는다 — 담는 것은 공개 API 로 꺼낸다.
        when (obj) {
            is Array<*> -> obj.forEachIndexed { i, v -> add(v, "$path[$i]") }
            is Map<*, *> ->
                snapshot(path) { obj.entries.toList() }.forEach { (k, v) ->
                    add(k, "$path.key")
                    add(v, "$path.value")
                }
            is Collection<*> -> snapshot(path) { obj.toList() }.forEach { add(it, "$path[]") }
            is Throwable -> {
                add(obj.cause, "$path.cause")
                obj.suppressed.forEach { add(it, "$path.suppressed") }
            }
            is AtomicReference<*> -> add(obj.get(), "$path.get()")
            is Optional<*> -> add(obj.orElse(null), "$path.get()")
        }
        // admin-client 리소스는 JDK 동적 프록시다 — 핸들러는 `Proxy.h`(java.base, 안 열림)에 있어 공개 API 로 꺼낸다.
        if (Proxy.isProxyClass(obj.javaClass)) add(Proxy.getInvocationHandler(obj), "$path.h")
        // 필드 — private 까지, 상위 클래스까지. 이름 없는 모듈(SDK·하위 라이브러리)의 클래스만 열린다.
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            if (!c.module.isNamed) {
                val declaredByOwn = sourceOf(c) == own
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                    if (!f.trySetAccessible()) {
                        unmeasured += "$path.${f.name} (${c.name}): 필드를 열 수 없다"
                        continue
                    }
                    val value = f.get(obj)
                    if (declaredByOwn) ownFields.merge("${c.name}.${f.name}", !isEmptyValue(value)) { a, b -> a || b }
                    add(value, "$path.${f.name}")
                }
            }
            c = c.superclass
        }
    }

    private fun <T> snapshot(
        path: String,
        read: () -> List<T>,
    ): List<T> =
        try {
            read()
        } catch (e: RuntimeException) {
            unmeasured += "$path: 컬렉션을 읽을 수 없다($e)"
            emptyList()
        }

    // 멈춤 규칙 — 값(문자열·수)은 그릴 것이 없고, 클래스로더·스레드는 JVM 전체(하네스 포함)로 이어진다.
    private fun isLeaf(v: Any): Boolean =
        v is CharSequence ||
            v is Number ||
            v is Boolean ||
            v is Char ||
            v is Class<*> ||
            v is ClassLoader ||
            v is Thread ||
            v is ThreadGroup ||
            v is Module
}

// main 클래스 디렉터리의 선언 타입 전수 — 손 목록이 아니라 트리에서 파생한다.
internal fun declaredTypes(
    own: URL,
    loader: ClassLoader,
): List<Class<*>> {
    val dir = Paths.get(own.toURI())
    check(Files.isDirectory(dir)) { "SDK 클래스가 디렉터리에서 오지 않는다($own) — 선언 파생이 이 모양을 모른다" }
    val files = Files.walk(dir).use { s -> s.filter { it.fileName.toString().endsWith(".class") }.toList() }
    return files
        .map { Class.forName(dir.relativize(it).joinToString(".").removeSuffix(".class"), false, loader) }
        .filter { c -> c.getAnnotation(Metadata::class.java)?.let { it.kind == DUMP_KIND_CLASS } ?: !c.isSynthetic }
        .sortedBy { it.name }
}

// 파생 규칙 — 자기와 상위 클래스 어디에도 인스턴스 필드가 없으면 비밀을 쥘 자리가 없다(인터페이스·companion).
private fun holdsInstanceState(cls: Class<*>): Boolean =
    generateSequence(cls) { it.superclass }
        .takeWhile { it != Any::class.java }
        .any { k -> k.declaredFields.any { !Modifier.isStatic(it.modifiers) } }

private fun reconcile(
    declared: List<Class<*>>,
    reached: Set<String>,
): List<String> {
    val problems = mutableListOf<String>()
    for (cls in declared) {
        val name = cls.name.removePrefix(DUMP_PKG)
        val exempt = DUMP_EXEMPT[name]
        val isReached = cls.name in reached
        if (isReached && exempt != null) {
            problems += "$name: 걷기에 닿는데 면제 표에도 있다 — 면제를 지워라($exempt)"
        } else if (!isReached && exempt == null && holdsInstanceState(cls)) {
            problems += "$name: 공개 API 뿌리에서 닿지 않는 상태 있는 타입이다 — 만드는 경로를 뿌리에 더하거나, 이유와 함께 면제하라"
        }
    }
    val names = declared.map { it.name.removePrefix(DUMP_PKG) }.toSet()
    for (name in DUMP_EXEMPT.keys - names) {
        problems += "$name: 면제 표에 있지만 선언이 없다 — 낡은 면제다"
    }
    return problems
}

// 빈 값 — null · 길이 0 문자열 · 길이 0 배열(CharArray·ByteArray 포함) · 빈 컬렉션 · 빈 Map. 그 밖의 null 아닌 값(참·거짓 · 수 ·
// 열거값 · 객체)은 비지 않았다.
private fun isEmptyValue(v: Any?): Boolean =
    when {
        v == null -> true
        v is CharSequence -> v.isEmpty()
        v.javaClass.isArray -> ReflectArray.getLength(v) == 0
        v is Collection<*> -> v.isEmpty()
        v is Map<*, *> -> v.isEmpty()
        else -> false
    }

/**
 * 필드 이름 → 낱말: camel·Pascal 경계(대문자 연속은 다음 대문자 낱말 앞에서 끝난다 — `IDToken` → id · token) · `_ - $ .` ·
 * 앞의 `@`·`#`. .NET `<X>k__BackingField` → X · Kotlin `x$delegate` → x. 낱말마다 소문자로 바꾸고 끝의 s 하나를 뗀다.
 */
private fun secretWords(field: String): List<String> {
    var n = Regex("<(.+)>k__BackingField").matchEntire(field)?.groupValues?.get(1) ?: field
    n = n.removeSuffix("\$delegate")
    if (n.startsWith("@") || n.startsWith("#")) n = n.substring(1)
    return n
        .split(Regex("[_\\-\$.]+"))
        .flatMap { it.split(Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")) }
        .filter { it.isNotEmpty() }
        .map { it.lowercase(Locale.ROOT).let { w -> if (w.endsWith("s")) w.dropLast(1) else w } }
}

private fun isSecretNamed(field: String): Boolean = secretWords(field).any { it in DUMP_SECRET_WORDS }

// 비밀 이름 필드마다 — 닿은 인스턴스 전부가 빈 값이면 실패, 면제는 [DUMP_EMPTY_SECRET_EXEMPT] 에 이유와 함께. 면제가 더는
// 「닿았고 빈 값뿐」이 아니면 낡은 것으로 실패한다.
private fun emptySecretFields(fields: Map<String, Boolean>): List<String> {
    val byName = fields.mapKeys { it.key.removePrefix(DUMP_PKG) }
    val problems = mutableListOf<String>()
    for ((key, anyNonEmpty) in byName) {
        if (anyNonEmpty || key in DUMP_EMPTY_SECRET_EXEMPT || !isSecretNamed(key.substringAfterLast('.'))) continue
        problems +=
            "$key: secret-named but every reached instance holds an empty value — fill it from a root with a canary, " +
            "or exempt it with a reason"
    }
    for ((key, reason) in DUMP_EMPTY_SECRET_EXEMPT) {
        if (byName[key] != false) {
            problems += "$key: 면제 표에 있지만 더는 「닿았고 빈 값뿐」이 아니다(채워졌거나 · 안 닿거나 · 선언이 없다) — 낡은 면제다($reason)"
        }
    }
    return problems
}
