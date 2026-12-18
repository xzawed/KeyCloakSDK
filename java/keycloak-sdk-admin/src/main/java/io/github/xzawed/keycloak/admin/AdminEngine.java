package io.github.xzawed.keycloak.admin;

import io.github.xzawed.keycloak.core.ResponseLimits;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;
import org.apache.http.HttpConnection;
import org.apache.http.HttpException;
import org.apache.http.HttpHost;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.Configurable;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.protocol.HttpClientContext;
import org.apache.http.client.utils.URIUtils;
import org.apache.http.impl.conn.SystemDefaultRoutePlanner;
import org.apache.http.protocol.HttpContext;
import org.apache.http.protocol.HttpCoreContext;
import org.jboss.resteasy.client.jaxrs.engines.ApacheHttpClient43Engine;
import org.jboss.resteasy.client.jaxrs.engines.HttpContextProvider;
import org.jboss.resteasy.client.jaxrs.internal.ClientInvocation;
import org.jboss.resteasy.client.jaxrs.internal.ClientResponse;
import org.jboss.resteasy.client.jaxrs.internal.ClientResponseContextImpl;

/**
 * admin 레인의 RESTEasy 엔진 — RESTEasy 가 지은 엔진({@code ClientHttpEngineBuilder43} — 타임아웃·풀·응답 틀의 한도)의 HttpClient 를
 * 그대로 쓰고, 교환마다 그 교환을 <b>읽지 않고 끊을</b> 손잡이({@link Exchange})를 요청 속성 {@link #EXCHANGE} 에 단다. 응답 필터와
 * ReaderInterceptor 가 같은 속성을 본다({@link TokenResponseGuard} 가 거부할 때 쓴다). 응답마다 엔티티 스트림을 {@link Settled} 로
 * 감싸 결과를 얻은 뒤의 닫기도 같은 손잡이로 끝낸다({@link #invoke}).
 *
 * <p>왜: 응답의 스트림을 닫으면 HttpCore 의 닫기({@code ContentLengthInputStream}·{@code ChunkedInputStream.close})가 나머지를 EOF 까지
 * 비운다 — 거부한 64 MiB 토큰 본문을 서버가 끝까지 썼고, 1 바이트 청크면 할당이 비운 양을 따라 자랐고(8 MiB 에 207 MB), 멈춘
 * 서버 앞에서 거부가 읽기 타임아웃을 기다렸다(실측 {@code AdminRejectedResponseCutTest}). 자원 응답도 같았다 — RESTEasy 가 결과를 얻은
 * 응답을 닫아 쓰지 않는 나머지(create 의 201 본문 · JSON 뒤 · 미디어 타입 없는 2xx)를 끝까지 읽었고, 결과 뒤 멈춘 서버 앞에서는 쓸 수
 * 있던 응답이 읽기 타임아웃 끝에 전송 실패가 됐다(실측 {@code AdminResourceResponseCutTest}). auth 레인({@code BoundedTransport.cut})과
 * 같은 규칙으로 바꾼다: EOF 까지 읽은 본문만 연결을 풀로 돌려주고, 그 밖의 끝은 읽기 타임아웃을 0 으로 둔 채 요청을 중단한다 —
 * HttpClient 가 연결을 SO_LINGER 0 으로 닫고 풀에서 뺀다({@code ConnectionHolder.abortConnection}). 끊긴 연결은 다시 쓰이지 않는다.
 *
 * <p>⚠️ 엔진을 새로 짓지 않는다 — RESTEasy 가 지은 엔진({@code owner})의 HttpClient 를 넘겨받고 설정 넷(응답 버퍼 · 검증기 · TLS 근원 ·
 * 리다이렉트)을 옮긴다. HttpClient 를 닫는 것은 그 엔진의 몫이다({@link #close}). 손잡이가 쥘 문맥은 RESTEasy 가 교환마다 묻는
 * {@code HttpContextProvider}(이 엔진 자신 — {@link #getContext})로 건넨다 — {@link #loadHttpMethod} 가 만든 것을 같은 스레드의 바로
 * 다음 물음({@code invoke} 안, {@code httpClient.execute} 직전)이 가져간다.
 *
 * <p>응답은 요청을 보낸 때부터 읽기 타임아웃 안에 다 읽는다 — {@link Settled} 가 읽기마다 앞뒤로 그 교환의 마감을 본다({@link Exchange#due}).
 * 읽기 타임아웃은 읽기 하나를 묶을 뿐이라 바이트를 그보다 조금 짧은 간격으로 흘리는 서버 앞에서 응답 하나가 흘린 바이트마다 간격 하나씩
 * 걸렸다(실측 {@code ResponseReadDeadlineTest}). 토큰 부여(가드의 상한 읽기)·자원의 성공 본문(결합)·오류 본문이 모두 그 스트림을 지난다 —
 * {@code raw()} 의 응답도. 엔진의 스트림은 읽기 하나의 앞뒤만 보므로 응답 머리와, 읽기 하나 안의 틀(청크 크기 줄·트레일러)·TLS 레코드는
 * 같은 마감을 그 교환의 소켓 읽기마다 본다({@link AdminSockets}). 그 마감은 읽는 동안에만 스레드에 둔다 — 머리는 {@link Exchange} 가 보낼 때
 * 걸고 {@link #invoke} 가 끝에서 되돌리며, 본문은 {@link Settled} 가 읽기·닫기 하나마다 읽는 스레드에 걸었다가 되돌린다.
 */
@SuppressWarnings("removal") // RESTEasy 6.2 의 기본 엔진 그 자체를 잇는다(AdminClient.buildTimeoutClient 설명)
final class AdminEngine extends ApacheHttpClient43Engine implements HttpContextProvider {
  /** 교환의 끊기 손잡이({@link Exchange})를 담는 요청 속성. */
  static final String EXCHANGE = AdminEngine.class.getName() + ".exchange";
  /**
   * 자원 응답의 오류 본문을 쥐는 상한 — 그 본문은 진단({@code keycloakError})에만 쓰여 토큰 응답의 상한을 빌린다. 성공 본문(사용자 목록
   * 등)에는 걸지 않는다 — 정당하게 크다. 토큰 엔드포인트의 오류 본문은 {@link TokenResponseGuard} 가 같은 상한으로 따로 거부한다.
   */
  static final int ERROR_BODY_CAP = ResponseLimits.MAX_TOKEN_RESPONSE_BYTES;
  /** 닫을 때 끝인지 엿보는 읽기의 소켓 기다림 — 0 은 「끝없이」라 가장 짧은 양수다. */
  static final int PEEK_MILLIS = 1;
  /** 마감에 아직 오는 응답의 실패 — 읽기 타임아웃과 같은 타입({@link SocketTimeoutException})이고 응답을 인용하지 않는다. */
  static final String LATE = "Read timed out: the response was not fully read within ";
  private static final ThreadLocal<HttpClientContext> NEXT_CONTEXT = new ThreadLocal<>();
  private final ApacheHttpClient43Engine owner;
  /** 교환의 마감 길이 — 설정의 읽기 타임아웃(빌더가 엔진에 건 것과 같은 값). */
  private final int readTimeoutMillis;

  AdminEngine(ApacheHttpClient43Engine owner, int readTimeoutMillis) {
    super(owner.getHttpClient(), false);
    this.owner = owner;
    this.readTimeoutMillis = readTimeoutMillis;
    setResponseBufferSize(owner.getResponseBufferSize());
    setHostnameVerifier(owner.getHostnameVerifier());
    setSslContext(owner.getSslContext());
    setFollowRedirects(owner.isFollowRedirects());
    // 람다를 두지 않는다 — 그 숨은 클래스는 이름으로 적재되지 않아 파사드를 걷는 시험(HostilePathMatrixTest)이 실패했다
    this.httpContextProvider = this;
  }

  /**
   * JVM 의 프록시 설정({@code ProxySelector.getDefault()} — {@code http(s).proxyHost} 등)을 요청마다 묻는다. RESTEasy 가 지은 HttpClient 는
   * {@code DefaultRoutePlanner}(프록시를 보지 않는다)라 admin 레인만 프록시를 건너뛰고 대상에 곧바로 붙었다 — auth 레인
   * ({@code BoundedTransport})은 {@code SystemDefaultRoutePlanner(null)} 로 따랐다. 엔진을 새로 짓지 않으려고(클래스 설명) 라우트
   * 계획기를 바꾸지 않고 같은 계획기가 고른 프록시를 요청 구성에 싣는다 — 요청 구성의 프록시가 있으면 HttpClient 의 계획기가 그것으로 라우트를
   * 짓는다(https 는 CONNECT 터널). 빌더가 기본 프록시를 걸었으면(이 SDK 는 걸지 않는다) 그것을 둔다. 시험 {@code AdminProxyTest}.
   */
  private static final class JvmProxy extends SystemDefaultRoutePlanner {
    static final JvmProxy INSTANCE = new JvmProxy();

    private JvmProxy() {
      super(null); // null — 고정된 선택기가 아니라 부를 때마다 ProxySelector.getDefault()
    }

    HttpHost proxyFor(HttpRequestBase request) throws HttpException {
      return determineProxy(URIUtils.extractHost(request.getURI()), request, HttpClientContext.create());
    }
  }

  @Override
  protected void loadHttpMethod(ClientInvocation request, HttpRequestBase httpMethod) throws Exception {
    super.loadHttpMethod(request, httpMethod);
    // RESTEasy 의 loadHttpMethod 는 리다이렉트 설정을 걸며 요청 구성을 늘 단다(클라이언트 기본값 — 타임아웃 — 의 사본). 없으면 그 기본값에서
    // 시작한다 — 빈 구성을 달면 요청 구성이 기본값을 통째로 대신해 타임아웃을 잃는다.
    RequestConfig config = httpMethod.getConfig();
    if (config == null) {
      config = httpClient instanceof Configurable c && c.getConfig() != null ? c.getConfig() : RequestConfig.DEFAULT;
    }
    if (config.getProxy() == null) {
      HttpHost proxy = JvmProxy.INSTANCE.proxyFor(httpMethod);
      if (proxy != null) {
        httpMethod.setConfig(RequestConfig.copy(config).setProxy(proxy).build());
      }
    }
    Exchange exchange = new Exchange(httpMethod, readTimeoutMillis);
    request.getMutableProperties().put(EXCHANGE, exchange);
    NEXT_CONTEXT.set(exchange);
  }

  /** {@link #loadHttpMethod} 가 둔 문맥을 가져가고 지운다 — RESTEasy 가 같은 교환에서 곧바로 묻는다. */
  @Override
  public HttpContext getContext() {
    HttpClientContext context = NEXT_CONTEXT.get();
    NEXT_CONTEXT.remove();
    return context;
  }

  /**
   * 응답의 엔티티 스트림을 필터·결합이 보기 전에 {@link Settled} 로 감싼다. 오류 상태(3xx 이상)의 본문은 {@link #ERROR_BODY_CAP} 에서
   * 끝난 것처럼 보인다 — RESTEasy 는 그 본문을 예외에 담으려고 통째로 버퍼에 읽었다({@code ClientInvocation.extractResult} 의
   * {@code bufferEntity} — 64 MiB 오류 본문에 호출 하나 475 MB, 그 전부가 {@code keycloakError} 로). 토큰 엔드포인트는 빼고 그대로 둔다 —
   * {@link TokenResponseGuard} 가 상한+1 바이트로 넘침을 알아채 거부한다.
   */
  @Override
  public Response invoke(Invocation inv) {
    ClientInvocation request = (ClientInvocation) inv;
    // 이 요청이 실은 bearer — 요청 필터(BearerAuthFilter)가 이미 머리를 달았다. 그 응답의 오류 본문이 그것을 되울리면 보류한다
    // (AdminExceptions.translate)
    AdminExceptions.noteBearer(request.getMethod(), request.getUri(), request.getHeaders().getHeader(HttpHeaders.AUTHORIZATION));
    long[] before = AdminSockets.current();
    try {
      Response response = super.invoke(inv);
      ClientResponseContextImpl entity = new ClientResponseContextImpl((ClientResponse) response);
      InputStream in = entity.getEntityStream();
      if (in != null) {
        long limit = response.getStatus() < 300 || TokenResponseGuard.inScope(request.getMethod(), request.getUri())
            ? Long.MAX_VALUE : ERROR_BODY_CAP;
        entity.setEntityStream(new Settled(in, (Exchange) request.getMutableProperties().get(EXCHANGE), limit));
      }
      // 파사드 호출 안의 3xx 자원 응답은 그 호출의 실패다(AdminExceptions.call) — raw() 는 그대로
      AdminExceptions.noteRedirect(request.getMethod(), request.getUri(), response);
      return response;
    } finally {
      // 이 스레드의 마감은 머리를 읽는 동안뿐이다 — 본문은 그것을 읽는 스레드가 읽기마다 다시 건다({@link Settled}). 남기면 이 스레드의
      // 다음 교환(새 연결의 TLS 핸드셰이크)이 지난 마감에 곧바로 실패한다
      AdminSockets.restore(before);
    }
  }

  @Override
  public void close() {
    try {
      super.close();
    } finally {
      owner.close();
    }
  }

  /**
   * 교환 하나의 끊기 손잡이이자 그 교환의 문맥(실행이 연결을 적는다) — 그 요청과, 요청을 보낸 때부터의 마감. 보낸 때는 HttpCore 가 요청 머리를
   * 쓰기 직전에 이 문맥에 다는 표시({@code http.request_sent} = 거짓 — {@code HttpRequestExecutor.doSendRequest})로 안다 — 연결을 빌리고 맺은
   * 뒤다(다시 보내기도 제 요청을 보낼 때 다시 단다).
   */
  static final class Exchange extends HttpClientContext {
    private final HttpRequestBase request;
    private final long readTimeoutNanos;
    private final int readTimeoutMillis;
    /** 요청을 보낸 때(System.nanoTime) — 보내기 전에는 손잡이를 만든 때다. */
    private volatile long sentAt = System.nanoTime();

    Exchange(HttpRequestBase request, int readTimeoutMillis) {
      this.request = request;
      this.readTimeoutMillis = readTimeoutMillis;
      this.readTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(readTimeoutMillis);
    }

    /**
     * 보낸 때를 적고, 이 스레드의 소켓 읽기에도 같은 마감을 건다({@link AdminSockets#arm} — 머리가 그 읽기로 온다). 되돌리는 것은 엔진의 호출
     * 끝이다({@link AdminEngine#invoke}).
     */
    @Override
    public void setAttribute(String id, Object obj) {
      if (HttpCoreContext.HTTP_REQ_SENT.equals(id) && Boolean.FALSE.equals(obj)) {
        sentAt = System.nanoTime();
        AdminSockets.arm(sentAt, readTimeoutMillis);
      }
      super.setAttribute(id, obj);
    }

    /** 이 교환의 마감을 지금 스레드에 건다 — 앞서 걸려 있던 것을 돌려준다(본문의 읽기·닫기 하나마다 · {@link AdminSockets#restore}). */
    long[] armHere() {
      return AdminSockets.arm(sentAt, readTimeoutMillis);
    }

    /** 마감이 지났으면 읽기 타임아웃과 같은 타입으로 — 메시지는 마감의 길이뿐이다(응답을 인용하지 않는다). */
    void due() throws SocketTimeoutException {
      if (System.nanoTime() - sentAt - readTimeoutNanos >= 0) {
        throw new SocketTimeoutException(LATE + readTimeoutMillis + " ms of sending the request");
      }
    }

    /**
     * 읽지 않고 끊는다 — 연결의 읽기 타임아웃을 0 으로 두고(JSSE 는 TLS 1.3 을 닫을 때 받은 바이트가 없으면 읽기 타임아웃만큼 한 번
     * 더 읽어 기다린다 — 타임아웃이 0 이면 읽지 않는다) 요청을 중단한다. 본문을 EOF 까지 읽어 이미 풀로 돌아간 연결은 건드리지 않는다
     * — 그 대리자는 떨어져 나갔고(읽기 타임아웃 설정이 실패한다) 중단은 아무것도 하지 않는다(풀의 연결은 다른 교환의 것이다).
     */
    void cut() {
      readTimeout(0);
      request.abort();
    }

    /**
     * 남은 본문이 없는지 한 번만 엿본다 — 읽기 타임아웃을 {@link #PEEK_MILLIS} 로 낮추고 한 바이트를 읽는다. 끝(-1)이면 참이다. 바이트가
     * 왔거나 기다림이 다했거나 읽기가 실패하면 거짓이다. 낮춘 타임아웃은 그 연결의 다음 교환에 남지 않는다 — HttpClient 가 교환마다
     * 요청 구성의 읽기 타임아웃을 다시 건다({@code MainClientExec}). ⚠️ 읽기가 실패하면 HttpClient 가 그 연결을 이미 닫았다 — 그
     * 닫기(TLS 1.3 이면 한 번 더 읽는다)도 낮춘 타임아웃만 기다린다.
     */
    boolean endsNow(InputStream in) {
      readTimeout(PEEK_MILLIS);
      try {
        return in.read() < 0;
      } catch (IOException notTheEnd) {
        return false;
      }
    }

    private void readTimeout(int millis) {
      HttpConnection connection = getConnection();
      if (connection != null) {
        try {
          connection.setSocketTimeout(millis);
        } catch (RuntimeException returned) {
          // 이미 풀로 돌아갔다 — 이 교환의 것이 아니다
        }
      }
    }
  }

  /**
   * 응답 하나의 엔티티 스트림 — 닫을 때 남은 본문을 비우지 않는다. EOF 를 읽었으면 그대로 닫고(HttpClient 가 연결을 풀로 돌려준다), 아니면
   * 끝인지 한 번만 엿보고({@link Exchange#endsNow}) 끝이 아니면 그 교환을 끊은 뒤 닫는다 — 끊긴 연결에서의 닫기는 소켓에 닿지 못하고 버퍼에
   * 남은 것만 지나간다. {@code limit} 바이트를 내주면 끝난 것처럼 -1 을 돌려준다(오류 본문의 상한 — 진짜 끝이 아니므로 닫을 때 엿본다 ·
   * {@code raw()} 로 오류 응답의 스트림을 읽어도 같은 길이에서 끝난다). 길이 0 의 읽기는 스트림에 넘기지 않는다 — HttpCore 의 빈 버퍼는
   * 그것도 소켓에서 기다린다({@code TokenResponseGuard.capPlusOne} 와 같은 처방). ⚠️ 엿보기는 한 번이다 — 남은 것이 한 바이트뿐이거나 청크의
   * 끝 표시가 1 ms 뒤에 오면 끊는다. 잃는 것은 그 연결의 재사용뿐이다(Keycloak 의 201·204 는 본문이 없어 끝을 바로 본다). 읽기마다 앞뒤로
   * 그 교환의 마감을 본다({@link Exchange#due}) — 마감 뒤에 읽기를 시작하지 않고, 마감 뒤에 끝난 읽기의 결과를 내주지 않는다(닫기는 지금처럼
   * 엿보고 끊는다).
   */
  static final class Settled extends InputStream {
    private final InputStream in;
    private final Exchange exchange;
    private long left;
    private boolean eof;
    private boolean closed;

    Settled(InputStream in, Exchange exchange, long limit) {
      this.in = in;
      this.exchange = exchange;
      this.left = limit;
    }

    @Override
    public int read() throws IOException {
      if (left == 0) return -1;
      exchange.due();
      long[] previous = exchange.armHere(); // 그 아래의 틀·TLS 레코드 읽기도 같은 마감 — 이 읽기 동안만, 읽는 스레드에
      int b;
      try {
        b = in.read();
      } finally {
        AdminSockets.restore(previous);
      }
      if (b < 0) {
        eof = true;
      } else {
        left--;
      }
      exchange.due();
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) return 0;
      if (left == 0) return -1;
      exchange.due();
      long[] previous = exchange.armHere();
      int n;
      try {
        n = in.read(b, off, (int) Math.min(len, left));
      } finally {
        AdminSockets.restore(previous);
      }
      if (n < 0) {
        eof = true;
      } else {
        left -= n;
      }
      exchange.due();
      return n;
    }

    /** 닫기도 읽기처럼 이 교환의 마감을 닫는 동안만 건다(끝을 엿보는 읽기가 그 아래를 지난다). */
    @Override
    public void close() throws IOException {
      if (closed) return;
      closed = true;
      long[] previous = exchange.armHere();
      try {
        if (eof || exchange.endsNow(in)) {
          in.close();
          return;
        }
        exchange.cut();
        try {
          in.close();
        } catch (IOException cutAlready) {
          // 끊긴 연결의 닫기는 실패할 수 있다 — HttpCore 가 버퍼의 나머지를 읽은 뒤 TLS 소켓은 -1 을 돌려줘 「Premature end of
          // Content-Length delimited message body」(ConnectionClosedException — HttpClient 가 거르는 SocketException 이 아니다)가 났고
          // RESTEasy 가 그것을 ProcessingException 으로 내 결과를 얻은 호출이 전송 실패가 됐다(실측, TLS 1.3 40/40). 버린다
          // (TokenResponseGuard.closeQuietly 와 같은 처방).
        }
      } finally {
        AdminSockets.restore(previous);
      }
    }
  }
}
