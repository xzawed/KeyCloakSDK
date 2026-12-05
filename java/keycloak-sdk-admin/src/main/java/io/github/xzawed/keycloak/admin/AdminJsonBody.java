package io.github.xzawed.keycloak.admin;

import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import java.io.IOException;
import java.io.InputStream;

/**
 * admin 파사드가 읽는 2xx JSON 본문은 <b>UTF-8 JSON 텍스트</b>일 때만 쓴다 — Content-Type 의 charset 이 무엇이든 UTF-8 로 읽고(RFC 8259
 * §8.1 · §11 — {@code application/json} 의 charset 은 효과가 없다) 바이트에서 인코딩을 짐작하지 않는다(등록부 ruby-admin-rest-charset 의
 * JVM 짝 — python {@code _utf8_json} · ruby {@code SettleBody}). UTF-8 JSON 텍스트가 아닌 본문은 JSON 이 아닌 2xx 본문과 <b>같은</b>
 * 실패다 — 결합(Jackson)이 읽다 난 {@link IOException} 이라 {@link AdminExceptions#call} 이 「admin transport failure」 의
 * {@code KeycloakTransportException} 으로 바꾸고 원인 사슬은 SDK 예외의 생성자가 거른다.
 *
 * <p>왜: RESTEasy 의 Jackson 프로바이더는 바이트를 읽어 인코딩을 스스로 고른다({@code ByteSourceJsonBootstrapper}) — 앞 네 바이트의 0x00
 * 무늬로 BOM 없는 UTF-16 · UTF-32 를 짐작해 읽고 맨 앞 UTF-8 BOM 은 떼어 버렸다. 수정 전(main 91e6f67a)에는 {@code charset=utf-16le} 의
 * UTF-16LE · charset 없는 UTF-16LE · UTF-16BE · 맨 앞 BOM 본문을 세 표면(users.search · users.get · groups.get) 모두에서 썼다(실측
 * {@code AdminRestCharsetTest}). charset 은 그때도 효과가 없었다 — 그 프로바이더는 헤더를 보지 않는다.
 *
 * <p>판정({@link Utf8Only})은 바이트가 결합으로 흐르는 동안 한다 — 본문을 버퍼에 담지 않고 상한도 걸지 않는다(성공 본문은 정당하게 크다 —
 * {@link AdminEngine#ERROR_BODY_CAP} 의 설명). 첫 위반 바이트에서 던진다: 맨 앞 EF BB BF · 어디든 0x00(UTF-8 JSON 텍스트의 U+0000 은
 * 이스케이프뿐이다 — RFC 8259 §7) · RFC 3629 가 아닌 바이트(겹침 · 서로게이트 · U+10FFFF 너머 · 잘린 열 · 홀로 선 이음 바이트). 결합은
 * 값 뒤의 공백까지 EOF 로 읽으므로({@code FAIL_ON_TRAILING_TOKENS} — {@code AdminResourceResponseCutTest} 의 설명) 판정이 본문 전부를
 * 본다. ⚠️ jackson-core 2.23.0 은 이미 건너뛰는 문자열의 UTF-8 까지 검증한다(실측) — 이 판정은 그 동작에 기대지 않는다.
 *
 * <p>범위는 <b>파사드</b>의 2xx 뿐이다 — {@code raw()} 의 응답은 그대로다(python · ruby 도 그렇다). 하나의 RESTEasy 클라이언트가 둘을 함께
 * 나르므로 응답 필터가 지금 스레드의 파사드 호출({@link AdminExceptions#inFacadeCall})을 보고 그 교환에 {@link #FACADE_BODY} 를 단다 —
 * RESTEasy 의 동기 교환은 응답 필터를 부른 스레드에서 돈다. 토큰 엔드포인트(파사드 호출 안에서 내장 TokenManager 가 부른다)는
 * {@link TokenResponseGuard} 의 몫이라 뺀다. 오류 상태의 본문은 다른 규칙이다.
 *
 * <p>⚠️ <b>판정은 결합이 읽을 바이트로 한다</b> — ReaderInterceptor 로서 해제기({@code resteasy.allowGzip} 의 GZIPDecodingInterceptor ·
 * {@link jakarta.ws.rs.Priorities#ENTITY_CODER})보다 안쪽이다({@link #READ_PRIORITY}). 선 위의 바이트로 판정하면 gzip 머리의 0x00 이 쓸 수
 * 있는 본문을 거부한다. 토큰 가드({@link TokenResponseGuard#READ_PRIORITY})는 그대로 가장 안쪽이다 — 둘은 서로 다른 교환에만 표시를 단다.
 *
 * <p><b>미디어 타입 · 빈 본문</b>(묶음 v) — 본문은 미디어 타입이 {@code application/json} 일 때만 쓴다. 판정은 토큰 응답의 것
 * ({@link TokenResponseGuard#isJsonMediaType} — 모든 줄을 이은 값, 쉼표가 어디든 있으면 아니다, 헤더가 없으면 아니다)을 응답 필터가 원시
 * 헤더로 하고({@link #JSON_TYPED}), 그 뒤 Content-Type 을 {@code application/json} 으로 바꿔 RESTEasy 가 늘 JSON 리더와 이 인터셉터로
 * 오게 한다 — 판정이 거짓이면 인터셉터가 본문 바이트보다 먼저 같은 거부를 던진다. 왜: 리더 고르기가 라벨을 제각각 다뤘다 — main
 * f43ec4f5 에서 {@code application/problem+json} 은 Jackson 이 읽어 썼고({@code +json}), {@code application/json, text/plain} 은 RESTEasy
 * 가 해석하지 못해 날것 {@link IllegalArgumentException} 이 경계를 넘었고, {@code application/json ;charset=utf-8} 은 리더가 없어
 * 거부됐다(실측 {@code AdminRestCharsetTest}). 바꾼 Content-Type 은 파사드 안에 머문다 — 쓰기(create · update · delete)는 본문을 읽지
 * 않고 Response 를 내보내지 않는다. 빈 본문(0 바이트 · 공백뿐 — RFC 8259 §2 {@code ws value ws})도 같은 거부다: Jackson 프로바이더는 빈
 * 입력에 null 을 돌려주어 {@code search} 는 null, {@code get} 은 {@link NullPointerException} 이었다 — {@link Utf8Only} 가 끝에서 공백
 * 아닌 바이트를 못 보았으면 던진다. 엔티티 없는 204 는 RESTEasy 가 리더를 부르지 않아 여기 오지 않는다 — {@link AdminExceptions#read} 가
 * 그 null 을 거부한다.
 */
final class AdminJsonBody implements ClientResponseFilter, ReaderInterceptor {
  /** ReaderInterceptor 로서의 우선순위 — 해제기보다 안쪽, 토큰 가드 바로 바깥(오름차순으로 돈다). */
  static final int READ_PRIORITY = TokenResponseGuard.READ_PRIORITY - 1;
  /** 응답 필터가 파사드의 2xx 교환에 다는 요청 속성 — ReaderInterceptor 가 이것이 있는 엔티티만 판정한다. */
  static final String FACADE_BODY = AdminJsonBody.class.getName() + ".facadeBody";
  /**
   * {@link #FACADE_BODY} 와 함께 다는 그 응답의 미디어 타입 판정({@link TokenResponseGuard#isJsonMediaType} — 원시 헤더로) — 필터가
   * Content-Type 을 바꾼 뒤라 ReaderInterceptor 는 원시 헤더를 모른다. {@link Boolean#TRUE} 가 아니면 쓰지 않는다(닫는 쪽으로).
   */
  static final String JSON_TYPED = AdminJsonBody.class.getName() + ".jsonTyped";
  /** 판정의 거부 — 본문을 인용하지 않는다. */
  static final String NOT_UTF8_JSON = "admin response body is not UTF-8 JSON text";

  @Override
  public void filter(ClientRequestContext request, ClientResponseContext response) {
    if (AdminExceptions.inFacadeCall()
        && response.getStatusInfo().getFamily() == Response.Status.Family.SUCCESSFUL
        && !TokenResponseGuard.inScope(request.getMethod(), request.getUri())) {
      request.setProperty(FACADE_BODY, Boolean.TRUE);
      // 판정은 원시 헤더로(모든 줄을 이은 값) — 그 뒤 결합이 고르는 리더는 늘 JSON 리더다(클래스 설명의 「미디어 타입」).
      request.setProperty(JSON_TYPED, TokenResponseGuard.isJsonMediaType(response.getHeaderString(HttpHeaders.CONTENT_TYPE)));
      response.getHeaders().putSingle(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON);
    }
  }

  @Override
  public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
    if (Boolean.TRUE.equals(context.getProperty(FACADE_BODY))) {
      if (!Boolean.TRUE.equals(context.getProperty(JSON_TYPED))) throw new NotUtf8Json(); // 라벨 — 본문 바이트보다 먼저
      context.setInputStream(new Utf8Only(context.getInputStream()));
    }
    return context.proceed();
  }

  /** 본문이 UTF-8 JSON 텍스트가 아니다 — 메시지는 상수다(본문을 인용하지 않는다). */
  static final class NotUtf8Json extends IOException {
    private static final long serialVersionUID = 1L;

    NotUtf8Json() {
      super(NOT_UTF8_JSON);
    }
  }

  /**
   * 지나는 바이트를 그대로 내주며 판정하는 스트림 — 첫 위반 바이트에서 {@link NotUtf8Json} 을 던진다. 쥐는 것은 상태 몇 칸뿐이다(버퍼 ·
   * 상한 없음). 이음 바이트의 범위는 RFC 3629 §4 의 표다 — E0 · ED · F0 · F4 뒤의 첫 이음 바이트만 좁다(겹침 · 서로게이트 · U+10FFFF
   * 너머를 막는다). 끝(-1)에서 열이 덜 끝났으면 잘린 열이다.
   */
  static final class Utf8Only extends InputStream {
    private static final int[] BOM = {0xEF, 0xBB, 0xBF};
    private final InputStream in;
    /** 판정한 바이트 수 — 맨 앞 BOM 을 볼 동안만 센다. */
    private int judged;
    /** 지금까지의 바이트가 BOM 의 앞부분과 같다. */
    private boolean bomSoFar = true;
    /** 열린 열이 아직 받아야 할 이음 바이트 수. */
    private int owed;
    /** 다음 이음 바이트가 들어야 할 범위. */
    private int low = 0x80;
    private int high = 0xBF;
    /** JSON 공백(SP · HTAB · CR · LF — RFC 8259 §2)이 아닌 바이트를 보았다 — 끝까지 못 보면 값이 없는 본문이다. */
    private boolean valued;

    Utf8Only(InputStream in) {
      this.in = in;
    }

    @Override
    public int read() throws IOException {
      int c = in.read();
      if (c < 0) {
        ended();
      } else {
        judge(c);
      }
      return c;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int n = in.read(b, off, len);
      if (n < 0) {
        ended();
        return n;
      }
      for (int i = off; i < off + n; i++) {
        judge(b[i] & 0xFF);
      }
      return n;
    }

    @Override
    public int available() throws IOException {
      return in.available();
    }

    @Override
    public void close() throws IOException {
      in.close();
    }

    private void ended() throws NotUtf8Json {
      if (owed > 0) throw new NotUtf8Json(); // 잘린 열
      if (!valued) throw new NotUtf8Json(); // 0 바이트 · 공백뿐 — JSON 텍스트는 값 하나다(ws value ws)
    }

    private void judge(int c) throws NotUtf8Json {
      if (c != ' ' && c != '\t' && c != '\r' && c != '\n') valued = true;
      if (judged < BOM.length) {
        if (c != BOM[judged]) bomSoFar = false;
        judged++;
        if (judged == BOM.length && bomSoFar) throw new NotUtf8Json(); // 맨 앞 BOM
      }
      if (owed > 0) {
        if (c < low || c > high) throw new NotUtf8Json(); // 이음 바이트가 아니다(0x00 도)
        owed--;
        low = 0x80;
        high = 0xBF;
      } else if (c == 0 || (c >= 0x80 && c < 0xC2) || c > 0xF4) {
        throw new NotUtf8Json(); // 0x00 · 홀로 선 이음 바이트 · 겹침 C0 · C1 · F5–FF
      } else if (c >= 0xC2) {
        owed = c < 0xE0 ? 1 : c < 0xF0 ? 2 : 3;
        low = c == 0xE0 ? 0xA0 : c == 0xF0 ? 0x90 : 0x80;
        high = c == 0xED ? 0x9F : c == 0xF4 ? 0x8F : 0xBF;
      }
    }
  }
}
