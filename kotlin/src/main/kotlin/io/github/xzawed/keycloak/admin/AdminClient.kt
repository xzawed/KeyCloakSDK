package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.AdminJsonBody
import io.github.xzawed.keycloak.ClientAssertionFilter
import io.github.xzawed.keycloak.KeycloakAdminException
import io.github.xzawed.keycloak.KeycloakAuthException
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.KeycloakConfigException
import io.github.xzawed.keycloak.KeycloakTransportException
import io.github.xzawed.keycloak.NotUtf8JsonBody
import io.github.xzawed.keycloak.OAuthErrorTokenResponse
import io.github.xzawed.keycloak.RESPONSE_LATE
import io.github.xzawed.keycloak.RESPONSE_MAX_HEADER_COUNT
import io.github.xzawed.keycloak.RESPONSE_MAX_LINE_LENGTH
import io.github.xzawed.keycloak.RedactedCause
import io.github.xzawed.keycloak.RefusedTokenResponse
import io.github.xzawed.keycloak.TOKEN_RESPONSE_MAX_BYTES
import io.github.xzawed.keycloak.TokenCodingGuard
import io.github.xzawed.keycloak.adminItems
import io.github.xzawed.keycloak.judgedGrantCode
import io.github.xzawed.keycloak.onIo
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.RedirectionException
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.client.Client
import jakarta.ws.rs.client.ClientBuilder
import jakarta.ws.rs.client.ClientResponseFilter
import jakarta.ws.rs.client.Invocation
import jakarta.ws.rs.client.ResponseProcessingException
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.UriBuilder
import jakarta.ws.rs.ext.ReaderInterceptor
import kotlinx.coroutines.CancellationException
import org.apache.http.HttpException
import org.apache.http.HttpHost
import org.apache.http.MalformedChunkCodingException
import org.apache.http.client.config.RequestConfig
import org.apache.http.client.methods.HttpRequestBase
import org.apache.http.client.protocol.HttpClientContext
import org.apache.http.config.ConnectionConfig
import org.apache.http.config.MessageConstraints
import org.apache.http.conn.HttpClientConnectionManager
import org.apache.http.impl.client.HttpClientBuilder
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager
import org.apache.http.impl.conn.SystemDefaultRoutePlanner
import org.apache.http.protocol.HttpContext
import org.apache.http.protocol.HttpCoreContext
import org.jboss.resteasy.client.jaxrs.ClientHttpEngine
import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder
import org.jboss.resteasy.client.jaxrs.engines.HttpContextProvider
import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation
import org.jboss.resteasy.client.jaxrs.internal.ClientResponse
import org.jboss.resteasy.client.jaxrs.internal.ClientResponseContextImpl
import org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider
import org.jboss.resteasy.spi.PriorityServiceLoader
import org.keycloak.OAuth2Constants
import org.keycloak.admin.client.JacksonProvider
import org.keycloak.admin.client.Keycloak
import org.keycloak.admin.client.KeycloakBuilder
import org.keycloak.admin.client.resource.ClientResource
import org.keycloak.admin.client.resource.GroupResource
import org.keycloak.admin.client.resource.RealmResource
import org.keycloak.admin.client.resource.RoleResource
import org.keycloak.admin.client.resource.RoleScopeResource
import org.keycloak.admin.client.resource.UserResource
import org.keycloak.admin.client.spi.StreamMessageBodyReader
import java.io.IOException
import java.io.InputStream
import java.net.ProxySelector
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext

// AdminClient.kt — 관리(admin) API 파사드 진입점. 공식 keycloak-admin-client(Keycloak/KeycloakBuilder)를
// 감싸며 수명주기를 소유한다(AutoCloseable). Java AdminClient(java/keycloak-sdk-admin)와 동형: 기본 생성자는
// KeycloakBuilder 내장 client-credentials 그랜트를 쓴다(내부 TokenManager가 admin 토큰을 자동 획득·갱신) —
// admin은 auth를 직접 알지 못한다(§4). Java도 한때 TokenProvider 기반 생성자를 뒀으나 커스텀 RESTEasy
// ClientRequestFilter가 admin-client 내부 라이브러리와 충돌해 MVP 범위에서 제거한 동일 결정을 상속한다
// (부록 §auth-admin exactConfig — TokenProvider 접착제는 KeycloakClient 파사드 레벨의 시임일 뿐, 이 모듈이
// 실사용하지는 않는다).
public class AdminClient internal constructor(
    private val config: KeycloakConfig,
    private val keycloak: Keycloak,
) : AutoCloseable {
    /**
     * Production entry point. Always injects `config`'s connect/read timeouts into admin-client's JAX-RS client
     * (`resteasyClient`) — without them, an admin call waits indefinitely and holds the calling thread
     * indefinitely (thread-pool exhaustion DoS, a gotcha inherited from the appendix).
     */
    public constructor(config: KeycloakConfig) : this(config, buildKeycloak(config))

    /** Escape hatch for endpoints the facade does not wrap (§4 documented hiding exception — exposes the underlying [Keycloak]). */
    public fun raw(): Keycloak = keycloak

    /** User CRUD facade (isomorphic with Java `UsersResource`). */
    public fun users(): UsersResource {
        val users = collection("users")
        return UsersResource(
            keycloak.realm(config.realm).users(),
            users,
            adminItems(keycloak, users, UserResource::class.java),
            adminItems(keycloak, users, GroupMembership::class.java),
            adminItems(keycloak, users, RoleScopeResource::class.java),
            adminItems(keycloak, users, UserCredential::class.java),
        )
    }

    /** Client CRUD facade (isomorphic with Java `ClientsResource`). */
    public fun clients(): ClientsResource {
        val clients = collection("clients")
        return ClientsResource(
            keycloak.realm(config.realm).clients(),
            clients,
            adminItems(keycloak, clients, ClientResource::class.java),
            adminItems(keycloak, clients, RoleResource::class.java),
        )
    }

    /**
     * Realm lookup/create/delete facade (isomorphic with Java `RealmsResource` — a top-level API with no realm scope). A realm
     * is `{serverUrl}/admin/realms/{name}`.
     */
    public fun realms(): RealmsResource {
        val realms = UriBuilder.fromUri(config.serverUrl).path("/admin/realms").build()
        return RealmsResource(keycloak.realms(), adminItems(keycloak, realms, RealmResource::class.java))
    }

    /** Role CRUD facade (isomorphic with Java `RolesResource`). */
    public fun roles(): RolesResource =
        RolesResource(keycloak.realm(config.realm).roles(), adminItems(keycloak, collection("roles"), RoleResource::class.java))

    /** Group CRUD facade (isomorphic with Java `GroupsResource`). */
    public fun groups(): GroupsResource {
        val groups = collection("groups")
        return GroupsResource(keycloak.realm(config.realm).groups(), groups, adminItems(keycloak, groups, GroupResource::class.java))
    }

    // `{serverUrl}/admin/realms/{realm}/{name}` — 그 컬렉션의 create 가 가는 URL, admin-client 의 프록시가 짓는 그대로(그
    // RealmsResource 경로 · 인코딩된 조각 하나인 realm · 컬렉션). create 는 답의 Location 을 이것에 대해 풀고(createdId.kt — Java 동형),
    // 한 자원은 이것에 인코딩된 조각 하나를 붙인 것이다(adminItems).
    private fun collection(name: String): URI =
        UriBuilder
            .fromUri(config.serverUrl)
            .path("/admin/realms/{realm}")
            .path(name)
            .build(config.realm)

    override fun close() {
        keycloak.close()
    }

    public companion object {
        private fun buildKeycloak(config: KeycloakConfig): Keycloak {
            // tls_client_auth · private_key_jwt 는 시크릿 null 로 짓는다 — 26.0.13 TokenManager 는 시크릿이 없으면 BasicAuthFilter 를 달지 않고
            // client_id 를 폼에 넣는다(KeycloakBuilder.build 는 시크릿을 검사하지 않는다 — javap). 인증서는 timeoutClient 의 sslContext 가,
            // 서명한 단언은 timeoutClient 가 거는 [ClientAssertionFilter] 가 낸다.
            val secret =
                if (config.clientAuthentication != null) {
                    null
                } else {
                    config.clientSecret
                        ?: throw KeycloakConfigException("clientSecret is required for admin client-credentials")
                }
            // 토큰 응답마다 TokenManager 의 앞당김을 다시 정한다([TokenLead]) — 클라이언트에 걸고, 지은 Keycloak 의 TokenManager 에 단다
            val lead = TokenLead()
            return lead.bind(
                KeycloakBuilder
                    .builder()
                    .serverUrl(config.serverUrl)
                    .realm(config.realm)
                    .clientId(config.clientId)
                    .clientSecret(secret?.let { String(it) })
                    .grantType(OAuth2Constants.CLIENT_CREDENTIALS)
                    .resteasyClient(timeoutClient(config, lead))
                    .build(),
            )
        }

        /**
         * `config`의 connect/read 타임아웃을 admin-client의 JAX-RS 클라이언트에 주입한다.
         *
         * **[JacksonProvider]를 반드시 직접 등록해야 한다.** admin-client는 이 프로바이더를
         * *자기가 만든* 클라이언트에만 등록하므로(`ResteasyClientClassicProvider.newRestEasyClient`
         * → `register(JacksonProvider.class, 100)`), 타임아웃 주입을 위해 우리 클라이언트를
         * `resteasyClient(...)`로 넘기면 그 등록이 유실된다. 함께 잃는 두 설정은
         * `setSerializationInclusion(NON_NULL)`(null 필드 미전송)과
         * `configure(FAIL_ON_UNKNOWN_PROPERTIES, false)`(서버의 미지 필드 무시)다.
         *
         * 유실 시 클라이언트/서버 버전 스큐에서 양방향으로 깨진다 — admin-client가 서버보다 앞선
         * 필드를 가지면(예: 26.0.11 `UserRepresentation.verifiableCredentials`) `null`을 실어
         * 보내 구버전 서버가 400을 내고, 반대로 서버가 우리 모델에 없는 필드를 반환하면 응답
         * 파싱이 깨진다. Java `AdminClient.buildTimeoutClient`와 동형.
         *
         * 기반 빌더는 [ClientBuilder.newBuilder]를 유지한다 —
         * `ResteasyClientClassicProvider.createClientBuilder()`로 바꾸면 커넥션 풀이 기본 50에서
         * 10으로 조용히 줄어든다.
         *
         * `internal` 가시성은 프로바이더 등록 회귀테스트를 위한 시임이다(Java의 패키지 전용 seam과 동형).
         *
         * [TokenResponseGuard]도 등록한다 — 내장 TokenManager 의 토큰 요청도 이 클라이언트로 나가고, 그 응답의
         * 숫자·불리언·빈 문자열 `access_token` 을 Jackson 이 문자열로 받아 admin API 를 그 값의 Bearer 로 불렀다. 응답 필터
         * (범위)와 **가장 안쪽** ReaderInterceptor(판정 — 결합이 읽는 바이트, gzip 해제 뒤) 두 계약으로 건다. [AdminJsonBody] 도 같은 두
         * 계약이다 — 파사드의 2xx 자원 본문이 UTF-8 JSON 텍스트인지 해제기 안쪽 · 토큰 가드 바로 바깥에서 판정한다(`raw()` 는 그대로).
         *
         * 엔진은 RESTEasy 가 짓던 그대로 짓고([BoundedEngineBuilder] — 빌더의 타임아웃·풀 크기 50 을 읽는다) 연결 구성에 응답 틀의
         * 한도만 더한다(줄 [RESPONSE_MAX_LINE_LENGTH] · 헤더 [RESPONSE_MAX_HEADER_COUNT] — auth 레인과 같은 값). HttpCore 의 기본은
         * 한도가 없어(-1) 짧은 청크 본문 뒤 4 KiB 트레일러 줄 32 MiB 를 담았다 — 토큰 수락 · 호출 하나 74 MB(실측
         * `AdminResponseFramingTest`). Java `AdminClient.buildTimeoutClient` 와 동형.
         *
         * [TokenLead] 도 등록한다 — 토큰 응답마다 그 수명으로 TokenManager 의 앞당김을 정한다(수명 30 초 이하의 토큰이 호출마다 다시
         * 부여되지 않게). 이 시임으로 지은 클라이언트의 것은 어느 TokenManager 에도 달리지 않는다(아무것도 바꾸지 않는다).
         */
        internal fun buildTimeoutClient(config: KeycloakConfig): Client = timeoutClient(config, TokenLead())

        private fun timeoutClient(
            config: KeycloakConfig,
            lead: TokenLead,
        ): Client {
            // 동시 파사드 호출이 토큰 부여 하나의 결과를 함께 받는다 — admin-client 의 BearerAuthFilter 를 앞뒤로 감싼다([GrantGate])
            val gate = GrantGate()
            val builder =
                ClientBuilder
                    .newBuilder()
                    .connectTimeout(config.connectTimeout.toMillis(), TimeUnit.MILLISECONDS)
                    .readTimeout(config.readTimeout.toMillis(), TimeUnit.MILLISECONDS) as ResteasyClientBuilder
            // 설정한 TLS(사설 CA 신뢰 · 클라이언트 인증서) — RESTEasy 는 이것을 createEngine 의 theContext 로 넘기고 deadlinedPool 이 그것으로
            // 풀을 짓는다. 빌더의 sslContext 는 customTls 가 아니다. 컨테이너의 ClientConfigProvider 가 있어도 RESTEasy 6.2 는 이 컨텍스트를
            // 쓴다(공급자는 컨텍스트가 없을 때만 묻는다 — AdminMtlsTest). 내장 TokenManager 의 그랜트도 이 클라이언트다(Java 동형).
            config.sslContext?.let { builder.sslContext(it) }
            val customTls =
                builder.trustStore != null ||
                    builder.keyStore != null ||
                    builder.isTrustManagerDisabled ||
                    builder.sniHostNames.isNotEmpty()
            builder.httpEngine(
                BoundedEngineBuilder(
                    config.readTimeout.toMillis().toInt(),
                    builder.getConnectionTTL(TimeUnit.MILLISECONDS),
                    customTls,
                    builder,
                ).resteasyClientBuilder(builder)
                    .build(),
            )
            // private_key_jwt — TokenManager 의 부여 · 갱신 · logout 폼에 새 단언을 설정한다([ClientAssertionFilter]). 늘 등록하고 방식은 필터가
            // 가른다 — 이 경계 파일에 방식 전용 줄을 두지 않는다(통합 실행은 시크릿 모드다 · scripts/integration-coverage.mjs).
            builder.register(ClientAssertionFilter(config), ClientAssertionFilter.PRIORITY)
            return builder
                .register(JacksonProvider::class.java, 100)
                .register(StreamMessageBodyReader::class.java)
                .register(
                    TokenResponseGuard(),
                    mapOf<Class<*>, Int>(
                        ClientResponseFilter::class.java to Priorities.USER,
                        ReaderInterceptor::class.java to TokenResponseGuard.READ_PRIORITY,
                    ),
                ).register(TokenCodingGuard(), TokenCodingGuard.PRIORITY)
                .register(gate, GrantGate.PRIORITY)
                .register(gate.after, GrantGate.AFTER_PRIORITY)
                .register(
                    AdminJsonBody(),
                    mapOf<Class<*>, Int>(
                        ClientResponseFilter::class.java to Priorities.USER,
                        ReaderInterceptor::class.java to AdminJsonBody.READ_PRIORITY,
                    ),
                ).register(lead, Priorities.USER)
                .build()
        }
    }
}

/**
 * RESTEasy 의 기본 엔진 빌더 그대로에 응답 틀의 한도를 더하고, 풀을 같은 설정으로 이 레인의 소켓([AdminSockets] — 읽기마다 교환의 마감을
 * 본다)을 쓰게 다시 짓는다([deadlinedPool]) — 그래야 응답 머리·틀·TLS 레코드까지 마감이 닿는다([AdminClient.buildTimeoutClient]). 그 클래스는 RESTEasy 6.2 에서 제거 예정으로
 * 표시돼 있지만 RESTEasy 자신이 기본 엔진을 그것으로 짓는다 — 제거되면 여기가 컴파일되지 않아 다시 볼 자리를 알린다. 지은 엔진은
 * [AdminEngine] 이 감싼다 — 교환마다 읽지 않고 끊을 손잡이를 달아, 가드가 거부한 응답과 결과를 얻은 자원 응답의 나머지를 HttpCore 가
 * 비우지 않게 하고 오류 본문은 상한까지만 쥐며, 응답을 요청을 보낸 때부터 [readTimeoutMillis](설정의 읽기 타임아웃) 안에 다 읽는다.
 *
 * HttpClient 는 RESTEasy 의 `ClientHttpEngineBuilder43.createEngine`(6.2.15, 보안 관리자 없는 분기)과 같은 설정으로 여기서 짓고 경로 계획기
 * 하나만 더한다 — [SystemDefaultRoutePlanner] 가 요청마다 JVM 기본 `ProxySelector`(`http(s).proxyHost` · `setDefault`)를 묻는다(auth 레인
 * [io.github.xzawed.keycloak.BoundedTransport] 와 같다). RESTEasy 의 것은 계획기가 없어 admin 만 프록시를 건너 직접 나갔다(`AdminProxyTest`).
 * 빌더에 준 프록시(`defaultProxy` — 요청 구성)는 계획기보다 앞선다(HttpClient 의 `DefaultRoutePlanner`).
 */
@Suppress("DEPRECATION")
private class BoundedEngineBuilder(
    private val readTimeoutMillis: Int,
    private val ttlMillis: Long,
    private val customTls: Boolean,
    private val client: ResteasyClientBuilder,
) : org.jboss.resteasy.client.jaxrs.engines.ClientHttpEngineBuilder43() {
    override fun createEngine(
        cm: HttpClientConnectionManager?,
        rcBuilder: RequestConfig.Builder?,
        defaultProxy: HttpHost?,
        responseBufferSize: Int,
        verifier: HostnameVerifier?,
        theContext: SSLContext?,
    ): ClientHttpEngine {
        // 풀 크기가 0 보다 크면 RESTEasy 는 풀을 짓는다(기본 50) — 다른 것이 오면 여기서 터져 조용히 한도를 잃지 않는다
        val pool = deadlinedPool(cm as PoolingHttpClientConnectionManager, theContext, verifier, ttlMillis, customTls)
        pool.defaultConnectionConfig = ADMIN_BOUNDED_HEAD
        val requestConfig = rcBuilder!!.setProxy(defaultProxy).build()
        val http =
            HttpClientBuilder
                .create()
                .setConnectionManager(pool)
                .evictExpiredConnections()
                .evictIdleConnections(IDLE_EVICT_SECONDS, TimeUnit.SECONDS)
                .setDefaultRequestConfig(requestConfig)
                .disableContentCompression()
                .setRoutePlanner(SystemDefaultRoutePlanner(null as ProxySelector?))
        if (!client.isCookieManagementEnabled) http.disableCookieManagement()
        if (client.isDisableAutomaticRetries) http.disableAutomaticRetries()
        val built =
            org.jboss.resteasy.client.jaxrs.engines
                .ApacheHttpClient43Engine(http.build(), true)
        built.responseBufferSize = responseBufferSize
        built.hostnameVerifier = verifier
        built.sslContext = theContext
        built.isFollowRedirects = client.isFollowRedirects
        return AdminEngine(built, readTimeoutMillis)
    }

    private companion object {
        // RESTEasy 가 고른 값 그대로(WildFly 의 기본) — 노는 연결을 치우는 주기
        const val IDLE_EVICT_SECONDS = 60L
    }
}

/**
 * RESTEasy 가 지은 풀을 이 레인의 소켓([AdminSockets] — 읽기마다 교환의 마감을 본다)을 쓰는 같은 설정의 풀로 바꾼다(Java
 * `AdminClient.deadlinedPool` 동형). 응답 머리 · 틀 · TLS 레코드가 그 소켓 읽기로 오므로 마감이 거기까지 닿는다. TLS 근원은 RESTEasy 의 기본
 * 분기와 같다 — 빌더에 준 것([tls] — 소비자의 [KeycloakConfig.sslContext]), 없으면 [SSLContext.getDefault].
 *
 * ⚠️ 컨테이너가 `ClientConfigProvider` 를 두면(WildFly Elytron 등) RESTEasy 는 빌더에 컨텍스트가 없을 때 그 공급자의 SSL 소켓을 쓴다 — 그
 * 정책을 바꾸지 않도록 RESTEasy 의 풀을 그대로 둔다(그때 마감은 엔진의 스트림만 본다 · 머리 · 틀은 읽기 타임아웃이 묶는다). 컨텍스트가 있으면
 * RESTEasy 의 풀도 그 컨텍스트로 지어진다(공급자를 묻지 않는다 — `AdminMtlsTest`). 빌더에 TLS 를 따로 건 경우([customTls] — 신뢰·키 저장소 ·
 * 신뢰 끄기 · SNI)도 RESTEasy 의 풀을 둔다: 이 풀이 아는 것은 RESTEasy 의 기본 분기뿐이라 다시 지으면 그 설정을 조용히 잃는다(이 SDK 는 그중
 * 아무것도 걸지 않는다).
 */
private fun deadlinedPool(
    built: PoolingHttpClientConnectionManager,
    tls: SSLContext?,
    verifier: HostnameVerifier?,
    ttlMillis: Long,
    customTls: Boolean,
): PoolingHttpClientConnectionManager {
    if (customTls) return built
    // RESTEasy 가 공급자를 찾는 그 클래스 로더 — 스레드의 문맥 로더, 없으면 그 타입의 로더
    val loader = Thread.currentThread().contextClassLoader ?: ClientConfigProvider::class.java.classLoader
    if (PriorityServiceLoader.load(ClientConfigProvider::class.java, loader).first().isPresent) return built
    val pool = AdminSockets.pool(built, tls ?: SSLContext.getDefault(), verifier, ttlMillis)
    built.shutdown() // 쓰이지 않은 채 버려지는 RESTEasy 의 풀 — 연결이 없으니 닫기만 한다
    return pool
}

/**
 * admin 레인의 RESTEasy 엔진(Java `AdminEngine` 동형) — RESTEasy 가 지은 엔진([owner] — 타임아웃·풀·응답 틀의 한도)의 HttpClient 를 그대로
 * 쓰고, 교환마다 그 교환을 **읽지 않고 끊을** 손잡이([Exchange])를 요청 속성 [EXCHANGE] 에 단다. 응답 필터와 ReaderInterceptor 가 같은
 * 속성을 본다([TokenResponseGuard] 가 거부할 때 쓴다). 응답마다 엔티티 스트림을 [Settled] 로 감싸 결과를 얻은 뒤의 닫기도 같은 손잡이로
 * 끝낸다([invoke]).
 *
 * 왜: 응답의 스트림을 닫으면 HttpCore 의 닫기(`ContentLengthInputStream`·`ChunkedInputStream.close`)가 나머지를 EOF 까지 비운다 —
 * 거부한 64 MiB 토큰 본문을 서버가 끝까지 썼고, 1 바이트 청크면 할당이 비운 양을 따라 자랐고, 멈춘 서버 앞에서 거부가 읽기 타임아웃을
 * 기다렸다(실측 `AdminRejectedResponseCutTest`). 자원 응답도 같았다 — RESTEasy 가 결과를 얻은 응답을 닫아 SDK 가 읽지 않는 본문(create 의
 * 201 · update·delete 의 2xx)을 끝까지 읽었고, 결과 뒤 멈춘 서버 앞에서는 쓸 수 있던 응답이 읽기 타임아웃 끝에 전송 실패가 됐다(실측
 * `AdminResourceResponseCutTest`). auth 레인([io.github.xzawed.keycloak.BoundedTransport] 의 cut)과 같은 규칙으로 바꾼다: EOF 까지 읽은
 * 본문만 연결을 풀로 돌려주고, 그 밖의 끝은 읽기 타임아웃을 0 으로 둔 채 요청을 중단한다 — HttpClient 가 연결을 SO_LINGER 0 으로 닫고
 * 풀에서 뺀다(`ConnectionHolder.abortConnection`). auth 의 운송 객체를 부르지 않는다 — 그 객체를 건드리면 admin 만 쓰는 소비자에게도
 * auth 의 프로세스 풀이 지어진다.
 *
 * ⚠️ 엔진을 새로 짓지 않는다 — [owner] 의 HttpClient 를 넘겨받고 설정 넷(응답 버퍼 · 검증기 · TLS 근원 · 리다이렉트)을 옮긴다. HttpClient
 * 를 닫는 것은 [owner] 의 몫이다([close]). 손잡이가 쥘 문맥은 RESTEasy 가 교환마다 묻는 `HttpContextProvider`(이 엔진 자신 —
 * [getContext])로 건넨다 — [loadHttpMethod] 가 만든 것을 같은 스레드의 바로 다음 물음(`invoke` 안, `httpClient.execute` 직전)이 가져간다.
 *
 * 응답은 요청을 보낸 때부터 읽기 타임아웃([readTimeoutMillis]) 안에 다 읽는다 — [Settled] 가 읽기마다 앞뒤로 그 교환의 마감을 본다
 * ([Exchange.due]). 읽기 타임아웃은 읽기 하나를 묶을 뿐이라 바이트를 그보다 조금 짧은 간격으로 흘리는 서버 앞에서 응답 하나가 흘린 바이트마다
 * 간격 하나씩 걸렸다(실측 `admin.ResponseReadDeadlineTest`). 토큰 부여(가드의 상한 읽기)·자원의 성공 본문(결합)·오류 본문이 모두 그 스트림을
 * 지난다 — `raw()` 의 응답도. 엔진의 스트림은 읽기 하나의 앞뒤만 보므로 응답 머리와, 읽기 하나 안의 틀(청크 크기 줄·트레일러)·TLS 레코드는
 * 같은 마감을 그 교환의 소켓 읽기마다 본다([AdminSockets]). 그 마감은 읽는 동안에만 스레드에 둔다 — 머리는 [Exchange] 가 보낼 때 걸고
 * [invoke] 가 끝에서 되돌리며, 본문은 [Settled] 가 읽기·닫기 하나마다 읽는 스레드에 걸었다가 되돌린다.
 */
@Suppress("DEPRECATION")
internal class AdminEngine(
    private val owner: org.jboss.resteasy.client.jaxrs.engines.ApacheHttpClient43Engine,
    private val readTimeoutMillis: Int,
) : org.jboss.resteasy.client.jaxrs.engines.ApacheHttpClient43Engine(owner.httpClient, false),
    HttpContextProvider {
    init {
        responseBufferSize = owner.responseBufferSize
        hostnameVerifier = owner.hostnameVerifier
        sslContext = owner.sslContext
        isFollowRedirects = owner.isFollowRedirects
        // 람다를 두지 않는다 — 그 숨은 클래스는 이름으로 적재되지 않아 파사드를 걷는 시험(HostilePathMatrixTest)이 실패했다(Java 실측)
        httpContextProvider = this
    }

    override fun loadHttpMethod(
        request: ClientInvocation,
        httpMethod: HttpRequestBase,
    ) {
        super.loadHttpMethod(request, httpMethod)
        val exchange = Exchange(httpMethod, readTimeoutMillis)
        request.mutableProperties[EXCHANGE] = exchange
        NEXT_CONTEXT.set(exchange)
    }

    // [loadHttpMethod] 가 둔 문맥을 가져가고 지운다 — RESTEasy 가 같은 교환에서 곧바로 묻는다.
    override fun getContext(): HttpContext? {
        val context = NEXT_CONTEXT.get()
        NEXT_CONTEXT.remove()
        return context
    }

    /**
     * 응답의 엔티티 스트림을 필터·결합이 보기 전에 [Settled] 로 감싼다. 오류 상태(3xx 이상)의 본문은 [ERROR_BODY_CAP] 에서 끝난 것처럼
     * 보인다 — RESTEasy 는 그 본문을 예외에 담으려고 통째로 버퍼에 읽었다(`ClientInvocation.extractResult` 의 `bufferEntity` — 64 MiB
     * 오류 본문에 호출 하나 약 740 MB, 그 전부가 `keycloakError` 로). 토큰·logout 엔드포인트는 빼고 그대로 둔다 — [TokenResponseGuard] 가
     * 상한+1 바이트로 넘침을 알아채 거부한다.
     */
    override fun invoke(inv: Invocation): Response {
        val request = inv as ClientInvocation
        // 이 요청이 실은 bearer — 요청 필터(BearerAuthFilter)가 이미 머리를 달았다. 그 응답의 오류 본문이 그것을 되울리면 보류한다
        // ([translateAdminException])
        noteBearer(request.method, request.uri, request.headers.getHeader(HttpHeaders.AUTHORIZATION))
        val before = AdminSockets.current()
        try {
            val response = super.invoke(inv)
            val entity = ClientResponseContextImpl(response as ClientResponse)
            val input = entity.entityStream
            if (input != null) {
                val limit =
                    if (response.status < 300 || TokenResponseGuard.guardsErrorBody(request.method, request.uri)) {
                        Long.MAX_VALUE
                    } else {
                        ERROR_BODY_CAP.toLong()
                    }
                entity.entityStream = Settled(input, request.mutableProperties[EXCHANGE] as Exchange, limit)
            }
            // 파사드 호출 안의 3xx 자원 응답은 그 호출의 실패다(adminCall) — raw() 는 그대로
            noteRedirect(request.method, request.uri, response)
            return response
        } finally {
            // 이 스레드의 마감은 머리를 읽는 동안뿐이다 — 본문은 그것을 읽는 스레드가 읽기마다 다시 건다([Settled]). 남기면 이 스레드의 다음
            // 교환(새 연결의 TLS 핸드셰이크)이 지난 마감에 곧바로 실패한다
            AdminSockets.restore(before)
        }
    }

    override fun close() {
        try {
            super.close()
        } finally {
            owner.close()
        }
    }

    /**
     * 교환 하나의 끊기 손잡이이자 그 교환의 문맥(실행이 연결을 적는다) — 그 요청과, 요청을 보낸 때부터의 마감. 보낸 때는 HttpCore 가 요청 머리를
     * 쓰기 직전에 이 문맥에 다는 표시(`http.request_sent` = 거짓 — `HttpRequestExecutor.doSendRequest`)로 안다 — 연결을 빌리고 맺은 뒤다(다시
     * 보내기도 제 요청을 보낼 때 다시 단다).
     */
    internal class Exchange(
        private val request: HttpRequestBase,
        private val readTimeoutMillis: Int,
    ) : HttpClientContext() {
        private val readTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(readTimeoutMillis.toLong())

        /** 요청을 보낸 때(System.nanoTime) — 보내기 전에는 손잡이를 만든 때다. */
        @Volatile
        private var sentAt = System.nanoTime()

        /** 보낸 때를 적고, 이 스레드의 소켓 읽기에도 같은 마감을 건다([AdminSockets.arm] — 머리가 그 읽기로 온다 · 되돌리는 것은 [invoke] 의 끝). */
        override fun setAttribute(
            id: String?,
            obj: Any?,
        ) {
            if (id == HttpCoreContext.HTTP_REQ_SENT && obj == false) {
                sentAt = System.nanoTime()
                AdminSockets.arm(sentAt, readTimeoutMillis)
            }
            super.setAttribute(id, obj)
        }

        /** 이 교환의 마감을 지금 스레드에 건다 — 앞서 걸려 있던 것을 돌려준다(본문의 읽기·닫기 하나마다 · [AdminSockets.restore]). */
        fun armHere(): LongArray? = AdminSockets.arm(sentAt, readTimeoutMillis)

        /** 마감이 지났으면 읽기 타임아웃과 같은 타입으로 — 메시지는 마감의 길이뿐이다(응답을 인용하지 않는다). */
        fun due() {
            if (System.nanoTime() - sentAt - readTimeoutNanos >= 0) {
                throw SocketTimeoutException("$RESPONSE_LATE$readTimeoutMillis ms of sending the request")
            }
        }

        /**
         * 읽지 않고 끊는다 — 연결의 읽기 타임아웃을 0 으로 두고(JSSE 는 TLS 1.3 을 닫을 때 받은 바이트가 없으면 읽기 타임아웃만큼 한 번 더
         * 읽어 기다린다 — 타임아웃이 0 이면 읽지 않는다) 요청을 중단한다. 본문을 EOF 까지 읽어 이미 풀로 돌아간 연결은 건드리지 않는다 —
         * 그 대리자는 떨어져 나갔고(읽기 타임아웃 설정이 실패한다) 중단은 아무것도 하지 않는다(풀의 연결은 다른 교환의 것이다).
         */
        fun cut() {
            readTimeout(0)
            request.abort()
        }

        /**
         * 남은 본문이 없는지 한 번만 엿본다 — 읽기 타임아웃을 [PEEK_MILLIS] 로 낮추고 한 바이트를 읽는다. 끝(-1)이면 참이다. 바이트가 왔거나
         * 기다림이 다했거나 읽기가 실패하면 거짓이다. 낮춘 타임아웃은 그 연결의 다음 교환에 남지 않는다 — HttpClient 가 교환마다 요청 구성의
         * 읽기 타임아웃을 다시 건다(`MainClientExec`). ⚠️ 읽기가 실패하면 HttpClient 가 그 연결을 이미 닫았다 — 그 닫기(TLS 1.3 이면 한 번
         * 더 읽는다)도 낮춘 타임아웃만 기다린다.
         */
        fun endsNow(input: InputStream): Boolean {
            readTimeout(PEEK_MILLIS)
            return try {
                input.read() < 0
            } catch (notTheEnd: IOException) {
                false
            }
        }

        private fun readTimeout(millis: Int) {
            val current = connection
            if (current != null) {
                try {
                    current.socketTimeout = millis
                } catch (returned: RuntimeException) {
                    // 이미 풀로 돌아갔다 — 이 교환의 것이 아니다
                }
            }
        }
    }

    /**
     * 응답 하나의 엔티티 스트림(Java `AdminEngine.Settled` 동형) — 닫을 때 남은 본문을 비우지 않는다. EOF 를 읽었으면 그대로 닫고(HttpClient 가
     * 연결을 풀로 돌려준다), 아니면 끝인지 한 번만 엿보고([Exchange.endsNow]) 끝이 아니면 그 교환을 끊은 뒤 닫는다 — 끊긴 연결에서의 닫기는
     * 소켓에 닿지 못하고 버퍼에 남은 것만 지나간다. [left] 바이트를 내주면 끝난 것처럼 -1 을 돌려준다(오류 본문의 상한 — 진짜 끝이 아니므로
     * 닫을 때 엿본다 · `raw()` 로 오류 응답의 스트림을 읽어도 같은 길이에서 끝난다). 길이 0 의 읽기는 스트림에 넘기지 않는다 — HttpCore 의 빈
     * 버퍼는 그것도 소켓에서 기다린다. ⚠️ 엿보기는 한 번이다 — 남은 것이 한 바이트뿐이거나 청크의 끝 표시가 1 ms 뒤에 오면 끊는다. 잃는 것은
     * 그 연결의 재사용뿐이다(Keycloak 의 201·204 는 본문이 없어 끝을 바로 본다). 읽기마다 앞뒤로 그 교환의 마감을 본다([Exchange.due]) — 마감
     * 뒤에 읽기를 시작하지 않고, 마감 뒤에 끝난 읽기의 결과를 내주지 않는다(닫기는 지금처럼 엿보고 끊는다).
     */
    internal class Settled(
        private val input: InputStream,
        private val exchange: Exchange,
        private var left: Long,
    ) : InputStream() {
        private var eof = false
        private var closed = false

        override fun read(): Int {
            if (left == 0L) return -1
            exchange.due()
            val previous = exchange.armHere() // 그 아래의 틀·TLS 레코드 읽기도 같은 마감 — 이 읽기 동안만, 읽는 스레드에
            val b =
                try {
                    input.read()
                } finally {
                    AdminSockets.restore(previous)
                }
            if (b < 0) eof = true else left--
            exchange.due()
            return b
        }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (len == 0) return 0
            if (left == 0L) return -1
            exchange.due()
            val previous = exchange.armHere()
            val n =
                try {
                    input.read(b, off, minOf(len.toLong(), left).toInt())
                } finally {
                    AdminSockets.restore(previous)
                }
            if (n < 0) eof = true else left -= n
            exchange.due()
            return n
        }

        /** 닫기도 읽기처럼 이 교환의 마감을 닫는 동안만 건다(끝을 엿보는 읽기가 그 아래를 지난다). */
        override fun close() {
            if (closed) return
            closed = true
            val previous = exchange.armHere()
            try {
                if (eof || exchange.endsNow(input)) {
                    input.close()
                    return
                }
                exchange.cut()
                try {
                    input.close()
                } catch (cutAlready: IOException) {
                    // 끊긴 연결의 닫기는 실패할 수 있다 — HttpCore 가 버퍼의 나머지를 읽은 뒤 TLS 소켓은 -1 을 돌려줘 「Premature end of
                    // Content-Length delimited message body」(ConnectionClosedException — HttpClient 가 거르는 SocketException 이 아니다)가
                    // 났고 RESTEasy 가 그것을 ProcessingException 으로 내 결과를 얻은 호출이 전송 실패가 됐다(Java 실측, TLS 1.3 40/40). 버린다.
                }
            } finally {
                AdminSockets.restore(previous)
            }
        }
    }

    internal companion object {
        /** 교환의 끊기 손잡이([Exchange])를 담는 요청 속성. */
        internal val EXCHANGE: String = AdminEngine::class.java.name + ".exchange"

        /**
         * 자원 응답의 오류 본문을 쥐는 상한 — 그 본문은 진단(`keycloakError`)에만 쓰여 토큰 응답의 상한을 빌린다. 성공 본문(사용자 목록 등)에는
         * 걸지 않는다 — 정당하게 크다. 토큰·logout 엔드포인트의 오류 본문은 [TokenResponseGuard] 가 같은 상한으로 따로 거부한다.
         */
        internal const val ERROR_BODY_CAP: Int = TOKEN_RESPONSE_MAX_BYTES

        /** 닫을 때 끝인지 엿보는 읽기의 소켓 기다림 — 0 은 「끝없이」라 가장 짧은 양수다. */
        internal const val PEEK_MILLIS: Int = 1
        private val NEXT_CONTEXT = ThreadLocal<HttpClientContext>()
    }
}

/** 응답 머리 줄·헤더 수(트레일러 포함)의 한도 — auth 레인과 같은 값. */
private val ADMIN_BOUNDED_HEAD: ConnectionConfig =
    ConnectionConfig
        .custom()
        .setMessageConstraints(
            MessageConstraints
                .custom()
                .setMaxLineLength(RESPONSE_MAX_LINE_LENGTH)
                .setMaxHeaderCount(RESPONSE_MAX_HEADER_COUNT)
                .build(),
        ).build()

/**
 * admin-client의 블로킹 호출을 [onIo](jwt.kt의 `runInterruptible` 래퍼 재사용)로 옮기고, 경계
 * 예외를 SDK 타입으로 변환한다(부록 §auth-admin exactConfig). [WebApplicationException]은
 * status(404/409/403/그 외)로 [KeycloakAdminException]의 리프 타입에 매핑하고, [ProcessingException]
 * ("RESTEASY004655" 류 소켓/타임아웃/TLS 실패 — admin-client는 네트워크 실패까지 이 타입으로 감싼다)은
 * [KeycloakTransportException]으로 변환한다. [CancellationException]은 구조적 동시성을 지키기 위해
 * catch 체인 최상단에서 최우선으로 재던진다.
 *
 * ⚠️ 3xx 자원 응답은 성공이 아니다 — 그 상태의 admin 예외다(분류는 4xx 와 같은 [translateAdminException]). RESTEasy 의 프록시는 엔티티를
 * 돌려주는 메서드에서만 3xx 를 [RedirectionException] 으로 던지고, void 메서드(추출기가 400 이상만 던진다)와 Response 를 돌려주는
 * 메서드에서는 넘겨 Location 없는 302 에 update · delete 열 호출과 realms · roles create 가 성공으로 돌아왔다(등록부
 * go-admin-3xx-read-as-success 의 부류 재스캔 · `AdminRedirectStatusTest`, Java `AdminExceptions.call` 동형). 그 응답은 엔진이 알리고
 * ([noteRedirect]) 블록이 끝난 IO 스레드에서 같은 [RedirectionException] 으로 바꾼다([refusingRedirects]).
 */
internal suspend fun <T> adminCall(block: () -> T): T =
    try {
        onIo { refusingRedirects(block) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ProcessingException) {
        val grant = grantFailure(e)
        if (grant != null) throw KeycloakAuthException(grant, oauthError = grantCode(e), c = RedactedCause.of(e))
        throw KeycloakTransportException("Admin request failed", transportCause(e))
    }

/**
 * 파사드 **읽기** — 값은 디코드한 2xx 본문이고 null 이 아니다(묶음 v, Java `AdminExceptions.read` 동형). RESTEasy 는 엔티티 없는 204 에
 * 리더를 부르지 않고 null 을 돌려주고(`BuiltResponse.readEntity` — [io.github.xzawed.keycloak.AdminJsonBody] 의 판정이 닿지 않는다),
 * Jackson 은 JSON `null` 을 null 로 읽는다. 어느 쪽도 표현이 아니다 — JSON 이 아닌 2xx 본문과 같은 실패다: 결합이 본문을 못 읽었을 때와
 * 같은 [ResponseProcessingException] 으로 던져 [adminCall] 이 같은 「Admin request failed」 로 바꾸고 원인은 [RedactedCause] 로 간다
 * ([transportCause]). 수정 전(main f43ec4f5)에는 파사드의 non-null 반환이 날것 `NullPointerException`(「adminCall(...) must not be
 * null」)으로 경계를 넘었다(실측 `AdminRestCharsetTest`). 쓰기(create · update · delete)는 [adminCall] 그대로다 — 그 204 는 성공이다.
 */
internal suspend fun <T : Any> adminRead(block: () -> T?): T =
    adminCall {
        block() ?: throw ResponseProcessingException(null, NotUtf8JsonBody())
    }

/**
 * 파사드 **목록 읽기** — [adminRead] 에 더해 원소마다 JSON 객체여야 한다(등록부 admin-list-element-shape-divergent, Java
 * `AdminExceptions.readList` 동형). Jackson 은 원소 `null` 을 null 로 읽어 그대로 목록에 담는다 — Java 의 `List` 는 원소의 null 을
 * 막지 않아 수정 전(main 66ff862a)에는 `[null]` · `[{},null]` 이 null 을 품은 `List<…Representation>` 으로 돌아왔다(실측
 * `AdminRestCharsetTest`). 그 null 은 [adminRead] 의 null 과 같은 거부다. 객체도 null 도 아닌 원소(수 · 문자열 · 불리언 · 배열 — `""`
 * · `[{}]` 도)는 표현에 생성자가 없어 결합이 이미 본문을 못 읽은 실패로 끝내므로(같은 시험이 고정한다) 여기서는 null 만 보면 된다.
 */
internal suspend fun <T : Any> adminReadList(block: () -> List<T?>?): List<T> =
    adminRead {
        val list = block()
        if (list != null && list.any { it == null }) throw ResponseProcessingException(null, NotUtf8JsonBody())
        @Suppress("UNCHECKED_CAST") // 위에서 null 원소를 거부했다
        list as List<T>?
    }

// 지금 스레드에서 도는 파사드 호출 하나가 받은 3xx 자원 응답 — 엔진이 알리고([noteRedirect]) [refusingRedirects] 가 판정한다. 파사드 호출
// 밖(raw())에서는 null 이다.
private val REDIRECTED = ThreadLocal<Array<Response?>>()

// 지금 스레드에서 도는 파사드 호출 하나의 마지막 자원 요청이 `Authorization: Bearer <sent>` 에 실은 값 — 엔진이 그 요청을 보낼 때
// 적고([noteBearer]) [translateAdminException] 이 그 응답의 오류 본문과 견준다(Java `AdminExceptions.SENT` 동형). 토큰 공급자를 나중에
// 다시 읽지 않는다 — 그 사이 갱신이 있으면 다른 토큰과 견주게 된다. 칸은 호출이 끝나면 지운다 — 예외에 싣지 않는다(예외에서 닿으면 그
// 자체가 토큰의 누출이다).
private val SENT = ThreadLocal<Array<String?>>()

// 보낸 bearer 를 되울린 오류 본문 대신 keycloakError 에 싣는 상수(등록부 error-message-surface-unspecified · Java
// `AdminExceptions.WITHHELD` 동형).
internal const val ADMIN_BODY_WITHHELD = "response body withheld"
private const val BEARER = "Bearer "

// [adminCall] 의 블록을 그 호출의 3xx 기록 · 보낸 bearer 와 함께 돈다(IO 스레드 — RESTEasy 의 동기 교환이 같은 스레드에서 돈다). 3xx 를
// 받았으면 RESTEasy 가 엔티티를 돌려주는 메서드에서 던지는 것과 같은 [RedirectionException] 으로 끝낸다. 자원 오류는 칸이 살아 있는
// 여기서 [translateAdminException] 으로 바꾼다 — [adminCall] 의 catch 는 블록이 끝난 뒤의 다른 스레드라 그 칸을 못 본다.
// 파사드 호출은 겹치지 않는다 — 블록은 admin-client 위임만 부른다. 그래서 칸은 이 호출의 것이고 끝나면 지운다(IO 스레드 풀에 값을
// 남기지 않는다 — Java AdminExceptions.call 동형, Sonar S5164).
private fun <T> refusingRedirects(block: () -> T): T {
    val redirected = arrayOfNulls<Response>(1)
    val sent = arrayOfNulls<String>(1)
    REDIRECTED.set(redirected)
    SENT.set(sent)
    var failure: Throwable? = null
    try {
        val result = block()
        redirected[0]?.let { throw RedirectionException(it) }
        return result
    } catch (e: WebApplicationException) {
        failure = e
        throw translateAdminException(e, sent[0])
    } catch (e: Throwable) {
        failure = e
        throw e
    } finally {
        // 이 호출이 토큰 부여의 선도였는데 그 요청이 토큰을 얻기 전에 끝났으면(부여 실패 · 취소) 기다린 호출에 그 실패를 알린다([GrantGate])
        GrantGate.settle(failure)
        REDIRECTED.remove() // 파사드 호출 밖에는 칸이 없다 — 응답을 쥐고 있지 않는다
        SENT.remove()
    }
}

// 엔진([AdminEngine.invoke])이 요청마다 부른다 — 지금 스레드의 파사드 호출 안에서 나가는 자원 요청의 Authorization 이 `Bearer <sent>` 면
// 그 sent 를 적는다(그 밖이면 지운다 — 칸은 늘 마지막 자원 요청의 것이다). 토큰 · logout 엔드포인트의 요청은 적지 않는다(Basic 자격이고
// 그 실패는 인증 레인이 가른다). 파사드 호출 밖(raw())도 적지 않는다. Java `AdminExceptions.noteBearer` 동형.
private fun noteBearer(
    method: String,
    uri: URI,
    authorization: String?,
) {
    val sent = SENT.get()
    if (sent == null || TokenResponseGuard.guardsErrorBody(method, uri)) return
    sent[0] = authorization?.takeIf { it.startsWith(BEARER) }?.substring(BEARER.length)
}

// 지금 스레드가 파사드 호출([refusingRedirects]) 안에 있는가 — raw() 의 호출은 밖이다(칸이 없다). RESTEasy 의 동기 교환은 응답 필터까지
// 부른 스레드에서 돌므로 [AdminJsonBody] 의 응답 필터가 이것으로 파사드의 2xx 본문에 표시를 단다(Java `AdminExceptions.inFacadeCall` 동형 ·
// `AdminRestCharsetTest` 의 raw 대조가 같은 클라이언트에서 가름을 잰다).
internal fun inFacadeCall(): Boolean = REDIRECTED.get() != null

// 엔진([AdminEngine.invoke])이 응답마다 부른다 — 지금 스레드의 파사드 호출 안에서 온 3xx 자원 응답을 적는다(Java
// `AdminExceptions.noteRedirect` 동형). 본문은 RESTEasy 가 오류 상태에 하듯 버퍼에 담는다(엔진이 건 오류 본문 상한 안 — 4xx 와 같은
// keycloakError). ⚠️ 토큰 · logout 엔드포인트의 응답은 적지 않는다 — 엔진은 그 본문에 상한을 걸지 않아(그 레인의 상한은
// [TokenResponseGuard] 가 건다) 여기서 버퍼에 담으면 끝없이 읽고, 그 실패는 인증 레인이 가른다([grantFailure]). 파사드 호출 밖(raw())도
// 적지 않는다 — 그 동작은 그대로다.
private fun noteRedirect(
    method: String,
    uri: URI,
    response: Response,
) {
    val redirected = REDIRECTED.get()
    if (redirected == null || response.status / 100 != 3 || TokenResponseGuard.guardsErrorBody(method, uri)) return
    response.bufferEntity()
    redirected[0] = response
}

// 원인 사슬을 따라가는 깊이 — 사슬은 순환할 수 있다(`initCause` 는 자기 자신만 막는다).
private const val GRANT_CAUSE_DEPTH = 16

/**
 * admin 의 자기 토큰 그랜트가 **끝까지 온** 응답으로 실패했으면 그 메시지, 아니면 null(등록부 token-response-class-divergent · Java
 * `AdminExceptions.grantFailure` 동형). 그랜트는 keycloak-admin-client 의 TokenManager 가 BearerAuthFilter(요청 필터) 안에서 하므로 그
 * 실패는 [ProcessingException] 으로 온다 — 그 아래에 (1) [WebApplicationException] 이 있으면 토큰 엔드포인트의 오류 상태(RESTEasy 가 요청
 * 필터의 예외를 감싼다 — 자원 요청의 오류는 감싸지 않고 그대로 온다: [translateAdminException]), (2) [UnusableTokenResponse] 가 있으면 쓸
 * 수 없는 2xx 다. 둘 다 응답이 다 왔다 — 인증 오류다(전에는 전송 오류였다). 그 밖(연결 거부 · 타임아웃 · 상한 초과 · 깨진 틀)은 null —
 * 전송 실패 그대로다. ⚠️ 메시지는 상태만 싣는다 — 토큰 엔드포인트의 오류 본문은 그 요청의 클라이언트 시크릿을 되울릴 수 있다
 * (`AdminTokenEchoTest`). 원인 사슬은 늘 [RedactedCause] 로 단다(응답을 쥔 Response · 결합 예외가 그 안에 있다). 분류는 타입으로만 한다.
 * 갱신 400 의 복구(TokenManager 가 `BadRequestException` 을 잡아 다시 부여한다)는 여기 오지 않는다 — 다시 부여도 실패해야 온다. (3)
 * [OAuthErrorTokenResponse] 는 오류 상태처럼 실패하는 2xx 다(200 의 OAuth 오류 응답 · 200 이 아닌 2xx) — 4xx 와 같은 꼴이고, 그 코드는
 * [grantCode] 가 싣는다. (4) [RefusedTokenResponse] 는 상태가 아닌 까닭으로 거부한 200 이다 — 미디어 타입이 application/json 이 아니다
 * · 같은 멤버 이름을 두 번 쓴 객체(묶음 r 계약 R1) · 받는 토큰의 길이 상한을 넘는 id_token(묶음 s 계약 E1). 코드 없이 그
 * [RefusedTokenResponse.grantMessage].
 */
internal fun grantFailure(e: ProcessingException): String? {
    for (t in generateSequence(e.cause) { it.cause }.take(GRANT_CAUSE_DEPTH)) {
        // private_key_jwt 단언을 서명하지 못했다 — 요청 전의 SDK 인증 오류 그대로(그 메시지는 상수다). 판정은 단위 게이트가 재는
        // [ClientAssertionFilter.signingFailure] 에 있다 — 고리마다 무조건 부른다(경계 파일에 방식 전용 줄을 두지 않는다).
        ClientAssertionFilter.signingFailure(t)?.let { return it }
        if (t is OAuthErrorTokenResponse) return "$GRANT_FAILED ${t.status}"
        if (t is RefusedTokenResponse) return t.grantMessage
        if (t is UnusableTokenResponse) return "$GRANT_FAILED ${t.status} (unusable token response)"
        if (t is WebApplicationException) return "$GRANT_FAILED ${t.response?.status ?: 0}"
    }
    return null
}

// 그랜트가 끝까지 온 응답으로 실패했다는 메시지의 머리 — 상태만 싣는다(본문은 그 요청의 시크릿을 되울릴 수 있다).
private const val GRANT_FAILED = "Admin token request failed: HTTP"

// [grantFailure] 의 실패가 실은 OAuth 코드 — 보낸 비밀과 겹치지 않는 코드 모양의 값만, 아니면 null. 오류 상태처럼 실패한 2xx 면 그
// 코드([OAuthErrorTokenResponse.code]), 오류 상태면 가드가 그 응답에 달아 둔 코드다([judgedGrantCode] — 등록부
// oauth-error-code-surface-divergent: 그 전에는 null). 응답 하나는 셋 중 하나만 낳는다. Java `AdminExceptions.grantCode` 동형.
internal fun grantCode(e: ProcessingException): String? {
    for (t in generateSequence(e.cause) { it.cause }.take(GRANT_CAUSE_DEPTH)) {
        if (t is OAuthErrorTokenResponse) return t.code
        if (t is WebApplicationException) return judgedGrantCode(t.response)
    }
    return null
}

// ⚠️ [ResponseProcessingException] 은 응답을 **받았으나** 읽지 못했다는 JAX-RS 의 표시다 — 그 아래 Jackson 예외가
// 본문을 인용한다(「Unrecognized token '<본문>'」·JSON 문자열 값·expires_in 값). admin 자원 응답의 결합 실패가 여기로 온다
// (내장 TokenManager 의 토큰 응답 실패는 [grantFailure] 가 먼저 가려 인증 오류로 간다 — 그 원인 사슬도 [RedactedCause] 다,
// `AuthMalformedResponseTest`). 그 사슬은 [RedactedCause] 로 갈아 끼우고, 응답이 없는 전송 실패(연결 거부·타임아웃·TLS)는 진단에
// 필요한 메시지를 그대로 둔다.
// ⚠️ 이 아래의 [WebApplicationException] 도 같다 — 메시지가 아니라 쥔 Response 가 응답을 낸다. 내장 TokenManager 가 BearerAuthFilter
// 안에서 토큰 엔드포인트의 오류를 받으면 RESTEasy 는 그 본문을 bufferEntity 한 Response 를 NotAuthorizedException 등에 쥐여
// ProcessingException 으로 감싸고, 그 Response 는 close() 뒤에도 readEntity(String) 가 본문을 그대로 돌려준다(버퍼된 엔티티는 닫힘 검사를
// 건너뛴다 — 닫기로는 막지 못한다, 실측). 그 본문은 그 요청의 Basic 시크릿을 되울릴 수 있다(`AdminTokenEchoTest`). 그 사슬은 이제
// [grantFailure] 가 먼저 가려 인증 오류로 가고 원인은 [RedactedCause] 다 — 여기 남긴 이름은 방어선이다. 자원 오류는 여기로 오지 않는다 —
// [translateAdminException] 이 받아 본문을 keycloakError 로 싣는다(그대로).
// ⚠️ RESTEasy 의 HttpCore 틀 오류도 응답의 줄을 싣는다 — 「Invalid header: <줄>」·「Status line contains invalid status code: <줄>」(머리 —
// ProtocolException, 곧 HttpException)·「Bad chunk header: <줄>」(본문 — MalformedChunkCodingException, 미디어 타입 없는 2xx 를 닫을 때
// 났다). 실측 `AdminResponseFramingTest`. ⚠️ #833 뒤로 그 닫기는 한 바이트만 엿보고 실패를 삼킨다([AdminEngine.Settled]) — 이 이름만으로
// 거르는 길은 방어선이다(변이: java 는 빼도 통과 — kotlin 은 `AdminBoundaryTest` 가 이름마다 잡는다). HttpCore 의 ParseException 은 늘 ProtocolException 안에 실려 와 따로 적지 않는다(Java 의 변이: 그 이름을
// 빼도 시험이 통과했다). auth 레인은 운송이 먼저 상수 메시지로 바꾼다(BoundedTransport.shield).
internal fun transportCause(e: ProcessingException): Throwable =
    if (generateSequence<Throwable>(e) { it.cause }.take(16).any { quotesResponse(it) }) RedactedCause.of(e) else e

private fun quotesResponse(t: Throwable): Boolean =
    t is ResponseProcessingException || t is WebApplicationException || t is HttpException || t is MalformedChunkCodingException

// Java AdminExceptions.translate 동형: status→리프 타입 매핑(부록 §auth-admin exactConfig). ⚠️ 오류 본문(또는 대신 싣는 예외 메시지 —
// create 의 409 는 admin-client 가 본문의 errorMessage 를 메시지에 옮긴다)이 그 요청이 보낸 bearer [sent](비어 있지 않을 때)를 대소문자
// 그대로의 부분 문자열로 품으면 본문 대신 [ADMIN_BODY_WITHHELD] 를 싣고, 원인은 [RedactedCause] 로 바꾼다 — 원래 예외는 메시지와 버퍼된
// 본문을 쥔 Response 로 같은 토큰을 낸다(`AdminBodyWithheldTest`). 그 밖은 오늘 그대로다.
internal fun translateAdminException(
    e: WebApplicationException,
    sent: String? = null,
): KeycloakAdminException {
    val status = e.response?.status ?: 0
    val text = safeBody(e)
    val withheld = !sent.isNullOrEmpty() && text != null && sent in text
    val body = if (withheld) ADMIN_BODY_WITHHELD else text
    val cause: Throwable = if (withheld) RedactedCause.of(e) else e
    return when (status) {
        404 -> KeycloakAdminException.NotFound(status, body, cause)
        409 -> KeycloakAdminException.Conflict(status, body, cause)
        403 -> KeycloakAdminException.Forbidden(status, body, cause)
        else -> KeycloakAdminException.Other(status, body, cause)
    }
}

// Java AdminExceptions.safeBody 동형: entity가 있으면 본문을, 없거나 읽기 실패하면 예외 message로 폴백한다.
private fun safeBody(e: WebApplicationException): String? =
    try {
        val response = e.response
        if (response != null && response.hasEntity()) response.readEntity(String::class.java) else e.message
    } catch (ex: RuntimeException) {
        e.message
    }
