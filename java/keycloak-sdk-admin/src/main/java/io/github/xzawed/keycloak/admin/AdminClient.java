package io.github.xzawed.keycloak.admin;

import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.ResponseLimits;
import io.github.xzawed.keycloak.core.UserAgent;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.ReaderInterceptor;
import java.net.URI;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import org.apache.http.HttpHost;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.config.ConnectionConfig;
import org.apache.http.config.MessageConstraints;
import org.apache.http.conn.HttpClientConnectionManager;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.jboss.resteasy.client.jaxrs.ClientHttpEngine;
import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.jboss.resteasy.client.jaxrs.engines.ApacheHttpClient43Engine;
import org.jboss.resteasy.client.jaxrs.engines.ClientHttpEngineBuilder43;
import org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider;
import org.jboss.resteasy.spi.PriorityServiceLoader;
import org.keycloak.OAuth2Constants;
import org.keycloak.admin.client.JacksonProvider;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.KeycloakBuilder;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.admin.client.spi.StreamMessageBodyReader;

/**
 * Entry point of the administration (admin) API facade. Wraps the official {@link Keycloak} admin-client and
 * owns its lifecycle ({@link AutoCloseable}). Exposes each resource facade through the resource accessors
 * {@code users()/clients()/realms()/roles()/groups()} (WBS 4.3~4.7).
 *
 * <p>Coupling rule: the default constructor ({@link #AdminClient(KeycloakConfig)}) does not depend on the auth
 * module. The advanced constructor based on {@code TokenProvider} that used to exist was removed from the MVP
 * scope: trying to register a custom RESTEasy {@code ClientRequestFilter} client together with admin-client's
 * internal library caused a library conflict (user decision, Phase 4a).
 */
public final class AdminClient implements AutoCloseable {

  /** 응답 머리 줄·헤더 수(트레일러 포함)의 한도 — auth 레인과 같은 값({@link ResponseLimits}). */
  private static final ConnectionConfig BOUNDED_HEAD = ConnectionConfig.custom()
      .setMessageConstraints(MessageConstraints.custom()
          .setMaxLineLength(ResponseLimits.MAX_LINE_LENGTH)
          .setMaxHeaderCount(ResponseLimits.MAX_HEADER_COUNT)
          .build())
      .build();

  private final KeycloakConfig config;
  private final Keycloak keycloak;
  /** 설정된 realm 의 자원 넷 — {@link #forRealm} 이 돌려주는 것과 같은 조립이다. */
  private final RealmAdmin own;

  /**
   * 패키지 전용 — 테스트가 {@link Keycloak} 을 주입하는 시임이자, 공개 생성자가 조립한 것도 지나는 운영 경로다(시임이 운영과
   * 갈리지 않는다).
   */
  AdminClient(KeycloakConfig config, Keycloak keycloak) {
    this.config = config;
    this.keycloak = keycloak;
    this.own = new RealmAdmin(keycloak, config.getServerUrl(), config.getRealm());
  }

  /**
   * Default constructor — uses the Keycloak admin-client's built-in client-credentials grant. The internal
   * TokenManager of the returned {@link Keycloak} obtains and refreshes tokens automatically.
   */
  public AdminClient(KeycloakConfig config) {
    this(config, new TokenLead());
  }

  /** 토큰 응답마다 TokenManager 의 앞당김을 다시 정한다({@link TokenLead}) — 클라이언트에 걸고, 지은 Keycloak 의 TokenManager 에 단다. */
  private AdminClient(KeycloakConfig config, TokenLead lead) {
    this(config, lead.bind(KeycloakBuilder.builder()
        .serverUrl(config.getServerUrl())
        .realm(config.getRealm())
        .clientId(config.getClientId())
        .clientSecret(clientSecretOrNull(config))
        .grantType(OAuth2Constants.CLIENT_CREDENTIALS)
        .resteasyClient(buildTimeoutClient(config, lead))
        .build()));
  }

  // tls_client_auth(RFC 8705 §2.1) · private_key_jwt 는 시크릿 없는 기밀 클라이언트다 — null 시크릿을 넘긴다(private_key_jwt 의
  // assertion 은 ClientAssertionFilter 가 그 폼에 단다). admin-client 26.0.13 TokenManager 는
  // 시크릿이 null 이면 BasicAuthFilter 를 달지 않고 폼에 client_id 를 싣는다(javap · AdminTlsClientAuthTest 가 그 요청을 잰다).
  // 설정이 시크릿과 함께 두는 것을 거부하므로(KeycloakConfig.build) 방식이 있으면 시크릿은 없다. 기본 모드의 거부는 오늘 그대로다.
  private static String clientSecretOrNull(KeycloakConfig config) {
    return config.getClientAuthentication() != null ? null : new String(requireClientSecret(config));
  }

  private static char[] requireClientSecret(KeycloakConfig config) {
    if (config.getClientSecret() == null) {
      throw new KeycloakConfigException("clientSecret is required for admin client-credentials", null);
    }
    return config.getClientSecret();
  }

  /**
   * {@code config}의 connect/read 타임아웃을 admin-client의 JAX-RS 클라이언트에 주입한다.
   * 주입하지 않으면 admin 호출에 타임아웃이 적용되지 않아, 응답 없는 백엔드가 호출
   * 스레드를 무한 점유(스레드풀 고갈 DoS)한다. {@link Keycloak#close()}가 이 클라이언트를
   * 함께 정리한다.
   *
   * <p><strong>{@link JacksonProvider}를 반드시 직접 등록해야 한다.</strong> admin-client는 이
   * 프로바이더를 <em>자기가 만든</em> JAX-RS 클라이언트에만 등록한다
   * ({@code ResteasyClientClassicProvider.newRestEasyClient} → {@code register(JacksonProvider.class, 100)}).
   * 타임아웃 주입을 위해 우리가 만든 클라이언트를 {@code resteasyClient(...)}로 넘기면
   * {@code Keycloak} 생성자가 그 경로를 통째로 건너뛰어 등록이 유실되고, 프로바이더가 설정하는
   * 두 가지를 함께 잃는다 —
   * {@code setSerializationInclusion(NON_NULL)}(null 필드를 전송하지 않음)와
   * {@code configure(FAIL_ON_UNKNOWN_PROPERTIES, false)}(서버가 보낸 미지 필드를 무시).
   *
   * <p>유실 시 증상은 클라이언트/서버 버전 스큐에서 양방향으로 터진다. 직렬화 쪽: admin-client가
   * 서버보다 앞선 필드를 갖게 되면(예: 26.0.11의 {@code UserRepresentation.verifiableCredentials})
   * 우리가 {@code "verifiableCredentials": null}을 실어 보내고 구버전 서버가 <em>Unrecognized
   * field</em>로 400을 낸다. 역직렬화 쪽: 서버가 우리 모델에 없는 필드를 반환하면 응답 파싱이 깨진다.
   *
   * <p>{@link StreamMessageBodyReader}도 함께 등록한다. 26.0.10까지는 {@code JacksonProvider}가
   * Stream 역직렬화 모듈을 내부에 품고 있었으나 26.0.11에서 분리되어 상류
   * {@code createClientBuilder()}가 이 리더를 별도 등록한다(26.0.10 프로바이더의 stream 참조 9건 →
   * 26.0.11 0건). 등록하지 않으면 Stream을 반환하는 admin 엔드포인트가 {@code raw()} 경로에서 깨진다.
   *
   * <p>기반 빌더는 {@link ClientBuilder#newBuilder()}를 유지한다 —
   * {@code ResteasyClientClassicProvider.createClientBuilder()}로 바꾸면 커넥션 풀이
   * 기본 50에서 10으로 조용히 줄어든다({@code connectionPoolSize(10)}).
   *
   * <p>{@link TokenResponseGuard}도 등록한다 — 내장 TokenManager 의 토큰 요청도 이 클라이언트로 나가고, 그 응답의
   * 숫자·불리언·빈 문자열 {@code access_token} 을 Jackson 이 문자열로 받아 admin API 를 그 값의 Bearer 로 불렀다. 응답 필터
   * (범위)와 <b>가장 안쪽</b> ReaderInterceptor(판정 — 결합이 읽는 바이트, gzip 해제 뒤) 두 계약으로 건다. {@link AdminJsonBody} 도 같은
   * 두 계약이다 — 파사드의 2xx 자원 본문이 UTF-8 JSON 텍스트인지 해제기 안쪽 · 토큰 가드 바로 바깥에서 판정한다({@code raw()} 는 그대로).
   *
   * <p>엔진은 RESTEasy 가 짓던 그대로 짓고({@code ClientHttpEngineBuilder43} — 빌더의 타임아웃·풀 크기 50 을 읽는다) 연결 구성에
   * 응답 틀의 한도만 더한다({@link ResponseLimits#MAX_LINE_LENGTH}·{@link ResponseLimits#MAX_HEADER_COUNT} — auth 레인과 같은 값).
   * HttpCore 의 기본은 한도가 없어(-1) 짧은 청크 본문 뒤 4 KiB 트레일러 줄 32 MiB 를 담았다 — 토큰 수락 · 호출 하나 74 MB
   * (실측 {@code AdminResponseFramingTest}). 그 클래스는 RESTEasy 6.2 에서 제거 예정으로 표시돼 있지만 RESTEasy 자신이 기본 엔진을
   * 그것으로 짓는다 — 제거되면 여기가 컴파일되지 않아 다시 볼 자리를 알린다. 지은 엔진은 {@link AdminEngine} 이 감싼다 — 교환마다
   * 읽지 않고 끊을 손잡이를 달아, 가드가 거부한 응답과 결과를 얻은 자원 응답의 나머지를 HttpCore 가 비우지 않게 하고 오류 본문은
   * 상한까지만 쥐며, 응답을 요청을 보낸 때부터 읽기 타임아웃 안에 다 읽는다(읽기 타임아웃이 그 마감의 길이다). 풀은 같은 설정으로 다시
   * 짓는다({@link #deadlinedPool}) — 그 소켓 읽기마다 마감을 봐야 응답 머리·틀·TLS 레코드까지 닿는다.
   *
   * <p>{@link TokenLead} 도 등록한다 — 토큰 응답마다 그 수명으로 TokenManager 의 앞당김을 정한다(수명 30 초 이하의 토큰이 호출마다
   * 다시 부여되지 않게). 이 시임으로 지은 클라이언트의 것은 어느 TokenManager 에도 달리지 않는다(아무것도 바꾸지 않는다).
   */
  static Client buildTimeoutClient(KeycloakConfig config) { // 패키지 전용 — 프로바이더 등록 회귀테스트 시임
    return buildTimeoutClient(config, new TokenLead());
  }

  @SuppressWarnings("removal")
  private static Client buildTimeoutClient(KeycloakConfig config, TokenLead lead) {
    ResteasyClientBuilder builder = (ResteasyClientBuilder) ClientBuilder.newBuilder()
        .connectTimeout(config.getConnectTimeout().toMillis(), TimeUnit.MILLISECONDS)
        .readTimeout(config.getReadTimeout().toMillis(), TimeUnit.MILLISECONDS);
    // 설정한 TLS(사설 CA 신뢰 · 클라이언트 인증서) — RESTEasy 는 이것을 createEngine 의 tls 로 넘기고 deadlinedPool 이 그것으로 풀을
    // 짓는다. 빌더의 sslContext 는 customTls(신뢰 · 키 저장소 · 신뢰 끄기 · SNI)가 아니다. 컨테이너의 ClientConfigProvider 가 있어도
    // RESTEasy 6.2 는 이 컨텍스트를 쓴다(공급자는 컨텍스트가 없을 때만 묻는다 — AdminMtlsTest). 내장 TokenManager 의 그랜트도 이 클라이언트다.
    if (config.getSslContext() != null) builder.sslContext(config.getSslContext());
    builder.httpEngine(new ClientHttpEngineBuilder43() {
      @Override
      protected ClientHttpEngine createEngine(HttpClientConnectionManager connections, RequestConfig.Builder requests,
                                              HttpHost proxy, int responseBufferSize, HostnameVerifier verifier,
                                              SSLContext tls) {
        // 풀 크기가 0 보다 크면 RESTEasy 는 풀을 짓는다(기본 50) — 다른 것이 오면 여기서 터져 조용히 한도를 잃지 않는다
        boolean customTls = builder.getTrustStore() != null || builder.getKeyStore() != null
            || builder.isTrustManagerDisabled() || !builder.getSniHostNames().isEmpty();
        PoolingHttpClientConnectionManager pool = deadlinedPool((PoolingHttpClientConnectionManager) connections, tls,
            verifier, builder.getConnectionTTL(TimeUnit.MILLISECONDS), customTls);
        pool.setDefaultConnectionConfig(BOUNDED_HEAD);
        // RESTEasy 는 ApacheHttpClient43Engine 을 짓는다 — 다른 것이 오면 여기서 터져 조용히 끊기를 잃지 않는다
        return new AdminEngine((ApacheHttpClient43Engine) super.createEngine(pool, requests, proxy,
            responseBufferSize, verifier, tls), (int) config.getReadTimeout().toMillis());
      }
    }.resteasyClientBuilder(builder).build());
    // 동시 파사드 호출이 토큰 그랜트 하나의 결과를 함께 받는다 — admin-client 의 BearerAuthFilter 를 앞뒤로 감싼다(GrantGate)
    GrantGate gate = new GrantGate();
    // private_key_jwt — 내장 TokenManager 의 그랜트 · 갱신 · logout 폼에 새 client assertion 을 설정한다(ClientAssertionFilter). 늘 등록하고
    // 방식은 필터가 가른다 — 이 경계 파일에 방식 전용 줄을 두지 않는다(통합 실행은 시크릿 모드다 · scripts/integration-coverage.mjs).
    return builder
        .register(new SdkUserAgent())
        .register(new ClientAssertionFilter(config), ClientAssertionFilter.PRIORITY)
        .register(gate, GrantGate.PRIORITY)
        .register(gate.after, GrantGate.AFTER_PRIORITY)
        .register(JacksonProvider.class, 100)
        .register(StreamMessageBodyReader.class)
        .register(new TokenResponseGuard(), Map.<Class<?>, Integer>of(
            ClientResponseFilter.class, Priorities.USER,
            ReaderInterceptor.class, TokenResponseGuard.READ_PRIORITY))
        .register(new TokenResponseGuard.CodingGuard(), TokenResponseGuard.CODING_PRIORITY)
        .register(new AdminJsonBody(), Map.<Class<?>, Integer>of(
            ClientResponseFilter.class, Priorities.USER,
            ReaderInterceptor.class, AdminJsonBody.READ_PRIORITY))
        .register(lead, Priorities.USER)
        .build();
  }

  /**
   * RESTEasy 가 지은 풀을 이 레인의 소켓({@link AdminSockets} — 읽기마다 교환의 마감을 본다)을 쓰는 같은 설정의 풀로 바꾼다. 응답 머리 · 틀 ·
   * TLS 레코드가 그 소켓 읽기로 오므로 마감이 거기까지 닿는다. TLS 근원은 RESTEasy 의 기본 분기와 같다 — 빌더에 준 것({@code tls}), 없으면
   * {@link SSLContext#getDefault()}. 소비자가 {@code KeycloakConfig.sslContext} 를 주면 빌더의 sslContext 로 걸려 여기 {@code tls} 로 온다.
   *
   * <p>⚠️ 컨테이너가 {@link ClientConfigProvider} 를 두면(WildFly Elytron 등) RESTEasy 는 빌더에 컨텍스트가 없을 때 그 공급자의 SSL 소켓을
   * 쓴다 — 그 정책을 바꾸지 않도록 RESTEasy 의 풀을 그대로 둔다(그때 마감은 엔진의 스트림만 본다 · 머리 · 틀은 읽기 타임아웃이 묶는다).
   * 컨텍스트가 있으면 RESTEasy 의 풀도 그 컨텍스트로 지어진다(공급자를 묻지 않는다 — {@code AdminMtlsTest}). 빌더에 TLS 를 따로 건
   * 경우({@code customTls} — 신뢰·키 저장소 · 신뢰 끄기 · SNI)도 RESTEasy 의 풀을 둔다: 이 풀이 아는 것은 RESTEasy 의 기본 분기뿐이라
   * 다시 지으면 그 설정을 조용히 잃는다(이 SDK 는 그중 아무것도 걸지 않는다).
   */
  static PoolingHttpClientConnectionManager deadlinedPool(PoolingHttpClientConnectionManager built, SSLContext tls,
                                                          HostnameVerifier verifier, long ttlMillis, boolean customTls) {
    if (customTls || PriorityServiceLoader.load(ClientConfigProvider.class, providerLoader()).first().isPresent()) {
      return built;
    }
    SSLContext context;
    try {
      context = tls != null ? tls : SSLContext.getDefault();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("no default TLS context", e);
    }
    PoolingHttpClientConnectionManager pool = AdminSockets.pool(built, context, verifier, ttlMillis);
    built.shutdown(); // 쓰이지 않은 채 버려지는 RESTEasy 의 풀 — 연결이 없으니 닫기만 한다
    return pool;
  }

  /** SDK 의 User-Agent — raw() 의 프록시가 제 것을 달았으면 그것이 이긴다. */
  static final class SdkUserAgent implements ClientRequestFilter {
    @Override public void filter(ClientRequestContext request) {
      if (!request.getHeaders().containsKey("User-Agent")) {
        request.getHeaders().putSingle("User-Agent", UserAgent.value());
      }
    }
  }

  /** RESTEasy 가 공급자를 찾는 그 클래스 로더 — 스레드의 문맥 로더, 없으면 그 타입의 로더. */
  private static ClassLoader providerLoader() {
    ClassLoader loader = Thread.currentThread().getContextClassLoader();
    return loader != null ? loader : ClientConfigProvider.class.getClassLoader();
  }

  /** Escape hatch for reaching endpoints the facade does not wrap (WBS 4.8). */
  public Keycloak raw() {
    return keycloak;
  }

  /**
   * The user, client, role and group facades of another realm: {@code admin.forRealm("customers").users()}. Only the realm in
   * the request path changes. The token is still obtained in the configured realm with the configured client, so that
   * client's service account needs admin rights in the other realm (for example, a client in {@code master}). Nothing is sent
   * by this call, there is nothing extra to close, and this client keeps using its configured realm.
   *
   * <p>⚠️ Pass a realm name your application chose, never one taken from a request: the rights of the service account decide
   * what the server allows, and with a {@code master} account that is every realm.
   *
   * @param realm the realm's name, not percent-encoded — it is sent as one path segment, as the configured realm is
   * @throws KeycloakConfigException when the name is one {@code KeycloakConfig} refuses (null, blank, {@code "."} or
   *     {@code ".."})
   */
  public RealmAdmin forRealm(String realm) {
    // 이름의 판정은 설정의 것을 그대로 빌린다(규칙 · 예외 · 문구가 한 벌이다) — 이 설정은 검사만 하고 버린다
    KeycloakConfig checked = KeycloakConfig.builder().serverUrl(config.getServerUrl()).realm(realm)
        .clientId(config.getClientId()).build();
    return new RealmAdmin(keycloak, config.getServerUrl(), checked.getRealm());
  }

  /** User CRUD facade (WBS 4.3). */
  public UsersResource users() {
    return own.users();
  }

  /** Client CRUD facade (WBS 4.4). */
  public ClientsResource clients() {
    return own.clients();
  }

  /** Realm lookup/create/delete facade (WBS 4.5). A realm is {@code {serverUrl}/admin/realms/{name}}. */
  public RealmsResource realms() {
    URI realms = UriBuilder.fromUri(config.getServerUrl()).path("/admin/realms").build();
    return new RealmsResource(raw().realms(), AdminPath.items(keycloak, realms, RealmResource.class));
  }

  /** Role CRUD facade (WBS 4.6). */
  public RolesResource roles() {
    return own.roles();
  }

  /** Group CRUD facade (WBS 4.7). */
  public GroupsResource groups() {
    return own.groups();
  }

  @Override
  public void close() {
    keycloak.close();
  }
}
