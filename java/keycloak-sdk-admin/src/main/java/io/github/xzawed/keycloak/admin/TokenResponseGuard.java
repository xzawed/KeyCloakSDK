package io.github.xzawed.keycloak.admin;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import io.github.xzawed.keycloak.core.ResponseLimits;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipException;
import org.jboss.resteasy.client.jaxrs.internal.ClientResponse;

/**
 * admin 레인의 토큰 응답 검사 — 토큰 엔드포인트의 성공 응답이 <b>그대로 보낼 수 있는 bearer 인 JSON 문자열</b>
 * {@code access_token} 을 싣지 않으면({@link #sendableAsIs}) 그 응답을 거부한다.
 *
 * <p>왜 여기인가: admin 은 토큰을 자체 소유하고(§4) keycloak-admin-client 내장 TokenManager 가 토큰 응답을 Jackson 으로
 * {@code AccessTokenResponse} 에 결합한다. Jackson 의 스칼라 강제변환이 숫자·불리언을 문자열로 바꾸고 빈 문자열은 그대로
 * 둬서, admin API 가 {@code Bearer 12345}·{@code Bearer true}·{@code Bearer } 로 불렸다(실측 — {@code AdminTokenResponseTest}).
 * 결합 뒤에는 원래 JSON 타입이 남지 않으므로 결합 <b>앞</b>의 바이트를 본다. TokenManager 의 부여·갱신 요청도
 * {@link AdminClient#buildTimeoutClient} 의 클라이언트로 나가므로 거기에 등록한다.
 *
 * <p>범위는 POST · 경로 꼬리 {@value #TOKEN_PATH_SUFFIX} · 200 응답뿐이다 — 응답 필터가 정한다. 200 이 아닌 2xx 는 판정하지 않고
 * 그 상태의 오류 응답으로 거부한다({@link OAuthErrorResponse} — 토큰 응답의 성공은 200 뿐이다). admin 자원 응답의
 * 역직렬화는 건드리지 않는다. 오류 상태는 상한 안이면 그대로 넘긴다 — 갱신이 400 이면 TokenManager 가 {@code BadRequestException} 을
 * 받아 client_credentials 로 다시 부여하는 복구 경로가 있다. ⚠️ 그래도 오류 본문은 상한까지만 읽는다 — RESTEasy 는 오류 상태의 본문을
 * 통째로 버퍼에 담아(32 MiB 오류 본문에 약 107 MB 할당, 실측 — {@code TokenResponseCapTest}) 상한을 넘으면 같은 거부를 던진다.
 *
 * <p>⚠️ <b>판정은 결합이 읽을 바이트로 한다</b> — 응답 필터가 보는 원시 엔티티가 아니다. RESTEasy 는 엔티티를
 * ReaderInterceptor 사슬을 거쳐 결합에 넘기고, 그 사슬이 바이트를 바꿀 수 있다: 소비자가 {@code resteasy.allowGzip=true} 를
 * 켜면 GZIPDecodingInterceptor 가 {@code Content-Encoding: gzip} 을 푼다. 원시 바이트를 판정하던 때는 gzip 으로 온 쓸 수 있는
 * 토큰을 거부해 admin 이 통째로 멈췄다(실측 — 가드 없이는 성공). 그래서 범위 안의 응답은 이 객체를 <b>가장 안쪽</b>
 * ReaderInterceptor 로도 등록해({@link #READ_PRIORITY}) 결합 직전의 스트림을 판정한다. 예외는 하나 — 결합이 읽을 미디어 타입이
 * 없는 200(헤더가 없거나 RESTEasy 가 해석하지 못한다 — {@link #readableMediaType})은 결합이 아예 읽지 않으므로(RESTEasy
 * {@code ClientInvocation.extractResult} 가 ResponseProcessingException 을 던진다 — 그
 * 사슬은 ProcessingException 이 그대로다) 응답 필터에서 원시 바이트로 판정한다. 해제기가 스트림을 감쌀 때 읽는 gzip 머리의 손상은 가장
 * 안쪽에 닿지 않으므로 해제기 바깥의 {@link CodingGuard} 가 받는다.
 *
 * <p>거부는 상수 메시지의 {@link IOException} 이다. 응답 필터에서 던지면 RESTEasy 가 {@code ResponseProcessingException} 으로,
 * 엔티티 읽기에서 던지면 {@code ProcessingException} 을 거쳐 {@code ResponseProcessingException} 으로 감싸고(그래서 TokenManager
 * 갱신의 {@code BadRequestException} 복구에도 닿지 않는다 — 실측), 그것이 BearerAuthFilter(요청 필터) 밖으로 나가므로 admin
 * 요청은 보내지지 않는다. 메시지는 상수다(응답을 인용하지 않는다). ⚠️ <b>계급은 타입이 정한다</b>(등록부
 * token-response-class-divergent) — 끝까지 온 응답을 쓸 수 없으면 {@link Unusable}(그 상태를 싣는다 — {@link AdminExceptions} 가
 * {@code KeycloakAuthException} 으로 바꾼다), 상한을 넘어 다 읽지 않은 응답은 {@link #TOO_LARGE} 의 맨 {@link IOException}(전송
 * 실패 그대로)이다. 결합(Jackson)이 다 읽은 바이트를 쓰지 못한 실패도 {@link Unusable} 이다({@link #aroundReadFrom} — 그 바이트는
 * 이미 메모리에 있다: expires_in 이 숫자가 아님). 오류가 아닌 200 의 미디어 타입이 {@code application/json} 이 아니면(헤더 없음 포함)
 * 토큰 판정 전에 {@link NotJson} 이다 — auth 레인 {@code TokenResponses} 의 순서(error · Content-Type · 토큰)와 같다.
 *
 * <p>⚠️ <b>판정은 본문을 상한({@link ResponseLimits#MAX_TOKEN_RESPONSE_BYTES} — auth 레인과 함께 쓰는 값)까지만 읽고
 * 쥔다.</b> 통째로 읽던 때는 힙보다 큰 2xx 본문이
 * {@code OutOfMemoryError} 를 냈다 — RESTEasy 가 감싸 결과는 거부였어도 그 순간 JVM 전체가 메모리를 잃었고, JSON 공백으로
 * 부풀린 <b>쓸 수 있는</b> 토큰도 그랬다(가드 없는 결합은 그것을 스트리밍으로 통과시킨다). {@code readNBytes(상한+1)} 로 읽어
 * 넘침을 알아채면 나머지는 읽지 않고 그 연결을 끊은 뒤({@link #release} — {@link AdminEngine}) 상한의 거부({@link #TOO_LARGE})를
 * 던진다.
 * 그 메서드(JDK 17·21 의 {@code InputStream} 기본 구현 — RESTEasy·HttpCore 의 스트림은 재정의하지 않는다)는 남은 길이 너머를
 * 요청하지 않고 JDK 기본 조각(17: 8 KiB · 21: 16 KiB)으로 <b>읽은 만큼만</b> 할당한다 — 작은 본문은 작은 배열이고, 넘치는 본문도
 * 상한의 약 두 배(읽은 조각 + 그것을 이은 배열)다. 상한만 한 버퍼를 미리 잡지 않는다(그러면 토큰 요청 하나하나가 상한을 할당한다).
 * ⚠️ 끊지 않고 닫기만 하면 HttpCore 가 나머지를 EOF 까지 비운다 — 받는 바이트에 상한이 없었고, 1 바이트 청크면 청크 머리마다 문자열을
 * 만들어 할당이 비운 양을 따라 자랐다(실측 {@code AdminRejectedResponseCutTest}).
 *
 * <p>검사는 Jackson <b>스트리밍</b> 파서다 — 데이터 결합·다형 타입이 없고 자체 ObjectMapper 도 아니다(보안 불변식,
 * {@code .claude/rules/java.md}). 최상위 {@code access_token} 은 <b>전부</b> 본다 — 결합은 중복 키의 마지막 값을 쓰므로 첫
 * 값만 보면 {@code {"access_token":"ok","access_token":1}} 이 통과한다. 통과한 바이트는 그대로 되돌려 결합이 refresh_token·
 * expires_in 을 잃지 않게 한다.
 */
final class TokenResponseGuard implements ClientResponseFilter, ReaderInterceptor {
  static final String TOKEN_PATH_SUFFIX = "/protocol/openid-connect/token";
  /** ReaderInterceptor 로서의 우선순위 — 오름차순으로 도므로 가장 큰 값이 결합(MessageBodyReader) 바로 앞이다. */
  static final int READ_PRIORITY = Integer.MAX_VALUE;
  /** {@link CodingGuard} 의 우선순위 — 해제기(GZIPDecodingInterceptor · {@link Priorities#ENTITY_CODER})보다 바깥이다. */
  static final int CODING_PRIORITY = Priorities.ENTITY_CODER - 1;
  /** 응답 필터가 범위 안의 교환에 다는 요청 속성 — ReaderInterceptor 가 이것이 있는 엔티티만 판정한다. */
  static final String JUDGE_ENTITY = TokenResponseGuard.class.getName() + ".judgeEntity";
  /** {@link #JUDGE_ENTITY} 와 함께 다는 그 응답의 상태 — ReaderInterceptor 는 상태를 모른다({@link Unusable} 이 싣는다). */
  static final String STATUS = TokenResponseGuard.class.getName() + ".status";
  /** {@link #JUDGE_ENTITY} 와 함께 다는 그 요청이 보낸 비밀({@code String[]} — {@link #sentValues}) — ReaderInterceptor 는 요청을 모른다. */
  static final String SENT = TokenResponseGuard.class.getName() + ".sent";
  /** 오류 상태의 토큰 응답이 실은 OAuth 코드 — {@link #filter} 가 그 교환에 달고 {@link #codeOf} 가 실패의 응답에서 읽는다. */
  static final String CODE = TokenResponseGuard.class.getName() + ".code";
  /**
   * {@link #JUDGE_ENTITY} 와 함께 다는 그 응답의 Content-Type 판정({@link #isJsonMediaType} — 원시 헤더로) — ReaderInterceptor 는 원시
   * 헤더를 모른다. {@link Boolean#TRUE} 가 아니면 토큰이 아니다(닫는 쪽으로).
   */
  static final String JSON_TYPED = TokenResponseGuard.class.getName() + ".jsonTyped";
  /** 폼에 실려 나가는 비밀 매개변수 — auth 레인 {@code AuthClient.SECRET_PARAMS} 와 같은 집합이다. */
  private static final Set<String> SECRET_PARAMS =
      Set.of("code", "code_verifier", "refresh_token", "token", "client_secret", "client_assertion", "password");
  static final String REJECTED = "token endpoint response carries no usable access_token";
  /** 2xx 본문이 엄격한 UTF-8 이 아니다({@link #isUtf8}) — 끝까지 온 응답을 쓸 수 없다. 응답을 인용하지 않는다. */
  static final String NOT_UTF8 = "token endpoint response is not valid UTF-8";
  /** 다 읽은 본문을 결합(Jackson → AccessTokenResponse)이 쓰지 못했다 — 응답을 인용하지 않는다(결합의 예외는 원인으로만 단다). */
  static final String UNBOUND = "token endpoint response does not bind as a token response";
  /** 2xx 본문이 UTF-8 로 보낼 수 없는 값을 품었다({@link #holdsUnpairedSurrogate}) — 응답을 인용하지 않는다. */
  static final String UNPAIRED_SURROGATE = "token endpoint response holds an unpaired surrogate escape";
  /** 끝까지 온 2xx 본문의 content-coding 을 풀지 못했다(resteasy.allowGzip) — 응답을 인용하지 않는다. */
  static final String UNDECODABLE = "token endpoint response could not be decoded";
  /** 본문이 상한을 넘을 때의 거부(2xx · 오류 상태 모두) — 다 읽지 않은 응답이라 전송 실패다. 응답을 인용하지 않는다. */
  static final String TOO_LARGE = "token endpoint response exceeds " + ResponseLimits.MAX_TOKEN_RESPONSE_BYTES + " bytes";
  /** 본문 스트림이 길이가 있는 읽기에 0 을 돌려줬다({@link #capPlusOne}) — 다 읽지 않은 응답이라 전송 실패다. 응답을 인용하지 않는다. */
  static final String NO_PROGRESS = "token endpoint response stream returned no bytes for a non-empty read";
  /** 오류가 아닌 200 의 미디어 타입이 {@code application/json} 이 아니다({@link NotJson}) — auth 레인 {@code TokenResponses.NOT_JSON} 과 같은 문장. */
  static final String NOT_JSON = "token response Content-Type is not application/json";
  /** 200 토큰 응답의 객체가 같은 멤버 이름을 두 번 쓸 때 메시지의 끝 — auth 레인과 같은 말이다. */
  static final String REPEATED_NAME = "token response names a member more than once";
  /**
   * 받는 토큰의 길이 상한 — auth 레인 {@code JwtValidator.JWT_MAX_BYTES} 의 쌍둥이다(두 모듈은 서로를 모르고 — §4 — core 에 두면 공개
   * API 가 된다). 같음은 둘을 함께 보는 {@code keycloak-sdk} 모듈의 {@code IdTokenCapTwinTest} 가 잰다.
   */
  static final int ID_TOKEN_MAX_BYTES = 256_000;
  /** 200 토큰 응답의 id_token 이 {@link #ID_TOKEN_MAX_BYTES} 를 넘을 때 메시지의 끝({@link IdTokenTooLarge}) — auth 레인과 같은 말이다. */
  static final String ID_TOKEN_TOO_LARGE = "token response id_token exceeds " + ID_TOKEN_MAX_BYTES + " bytes";
  private static final String ID_TOKEN = "id_token";
  private static final String ACCESS_TOKEN = "access_token";
  private static final String ERROR = "error";
  private static final String JSON_MEDIA_TYPE = "application/json";
  private static final JsonFactory JSON = new JsonFactory();
  /** RFC 6750 {@code b64token} — {@link #sendableAsIs}. {@code matches()} 는 문자열 전체를 본다. */
  private static final Pattern B64TOKEN = Pattern.compile("[A-Za-z0-9\\-._~+/]+=*");

  /** 이 가드의 범위 — 토큰 엔드포인트로의 POST. 엔진({@link AdminEngine#invoke})도 같은 범위를 오류 본문의 상한에서 뺀다. */
  static boolean inScope(String method, URI uri) {
    return HttpMethod.POST.equals(method) && uri.getRawPath().endsWith(TOKEN_PATH_SUFFIX);
  }

  @Override
  public void filter(ClientRequestContext request, ClientResponseContext response) throws IOException {
    if (!inScope(request.getMethod(), request.getUri())) {
      return;
    }
    Object exchange = request.getProperty(AdminEngine.EXCHANGE);
    if (response.getStatusInfo().getFamily() != Response.Status.Family.SUCCESSFUL) {
      // 오류 상태 — 상한 안이면 같은 바이트를 그대로 넘기고(TokenManager 의 복구 경로), 넘치면 거부한다. 그 본문의 OAuth 코드는 이 요청이
      // 보낸 비밀에 대어 지금 판정해 교환에 단다 — 실패가 auth 레인처럼 싣는다(codeOf · 등록부 oauth-error-code-surface-divergent).
      InputStream in = response.getEntityStream();
      if (in != null) {
        byte[] body = withinCapOrReject(in, exchange);
        String code = errorStatusCode(body, sentValues(request));
        if (code != null) request.setProperty(CODE, code);
        response.setEntityStream(new ByteArrayInputStream(body));
      }
      return;
    }
    int status = response.getStatus();
    if (status != 200) {
      // 200 이 아닌 2xx — 토큰 응답의 성공은 200 뿐이다(RFC 6749 §5.1, 아홉 언어의 규칙). 본문이 쓸 수 있는 토큰이어도 그 상태의 오류
      // 응답처럼 실패한다: 오류 상태와 같이 상한까지만 읽고(넘치면 같은 전송 실패) 그 OAuth 코드를 보낸 비밀에 대어 판정해 싣는다 —
      // 「admin token request failed: HTTP <상태>」({@link OAuthErrorResponse}). 판정은 본문을 보지 않는다(auth 레인의 Nimbus 도 200 밖은
      // 오류 응답으로 읽는다). 수정 전에는 201 · 202 · 203 · 206 · 299 의 토큰을 캐시해 admin 요청을 보냈고 204 는 「(unusable token
      // response)」 였다(실측 — TokenResponseClassTest).
      InputStream in = response.getEntityStream();
      byte[] body = in == null ? new byte[0] : withinCapOrReject(in, exchange);
      release(in, exchange);
      throw new OAuthErrorResponse(status, errorStatusCode(body, sentValues(request)));
    }
    if (readableMediaType(response)) {
      request.setProperty(JUDGE_ENTITY, Boolean.TRUE); // 결합이 읽는 바이트(해제 뒤)는 aroundReadFrom 이 판정한다
      request.setProperty(STATUS, status);
      request.setProperty(SENT, sentValues(request).toArray(String[]::new));
      request.setProperty(JSON_TYPED, isJsonMediaType(response.getHeaderString(HttpHeaders.CONTENT_TYPE)));
      return;
    }
    // 결합이 읽을 미디어 타입이 없는 200 은 토큰이 아니다 — 토큰 엔드포인트의 규칙(200 은 application/json 일 때만, 헤더가 없으면 아니다 —
    // auth 레인 TokenResponses)이다. 수정 전에는 「(unusable token response)」 였다(UNBOUND — 결합이 읽지 않는다, 등록부
    // token-response-class-residue). 판정(상한 · 쓸 수 있는 본문의 error)은 먼저 한다 — error 를 실은 쓸 수 있는 본문은 Content-Type 과
    // 무관하게 그 코드로 실패한다(묶음 q 계약 C-G · 묶음 r R3). 쓸 수 없는 본문이어도 이 거부다(Content-Type 이 본문보다 먼저다).
    judged(response.getEntityStream(), exchange, status, sentValues(request));
    throw new NotJson();
  }

  /**
   * 결합이 읽을 미디어 타입이 있는가 — 헤더가 없거나(null) RESTEasy 가 그 값을 미디어 타입으로 해석하지 못하면 거짓이다(그 응답은 응답
   * 필터가 원시 바이트로 판정한다). ⚠️ 해석하지 못하는 값({@code application/json, text/plain} · {@code /} 등 — 쉼표 · 빈 타입 · 금지 글자)
   * 은 RESTEasy 의 {@code MediaTypeHeaderDelegate} 가 {@link IllegalArgumentException} 을 던지고, 수정 전에는 그것이 그 교환을 「admin
   * transport failure」(전송 실패)로 끝냈다 — application/json 이 아닌 다른 200 처럼 {@link NotJson} 이어야 한다(묶음 t — main f8b514c6
   * 실측, {@code AdminGrantRepeatedMemberNameTest} 의 D6 · unparsed 칸). 그 예외의 메시지는 받은 값을 인용한다 — 버린다.
   */
  static boolean readableMediaType(ClientResponseContext response) {
    try {
      return response.getMediaType() != null;
    } catch (IllegalArgumentException unparsed) {
      return false;
    }
  }

  /**
   * 오류 상태(200 이 아닌 2xx 도)의 코드 — 보낸 비밀에 대어 {@link OAuthErrorCode#carried} 가 허락한 {@code error}. 본문은 UTF-8 글로
   * 읽는다({@link #usableText}) — <b>쓸 수 없는 본문</b>은 코드가 없다(묶음 r 계약 R2 — 판정 · 계급은 상태가 정한다). 수정 전에는 이름을
   * 두 번 쓴 본문 · UTF-8 이 아닌 본문 · 짝 없는 서로게이트의 본문이 첫 {@code error} 를 코드로 실었고(main aa0a5339), BOM 없는 UTF-16
   * 본문도 그랬다(main 1b6ac8b8 — {@code AdminGrantRepeatedMemberNameTest} 의 utf16 칸).
   */
  private static String errorStatusCode(byte[] body, List<String> sent) {
    String text = usableText(body);
    return text == null ? null : OAuthErrorCode.carried(oauthError(text), sent);
  }

  /**
   * 오류 본문의 UTF-8 글 — 쓸 수 있는 본문이면 그 글, 아니면 null. 토큰 응답은 UTF-8 글로 읽고 인코딩을 짐작하지 않는다: U+0000 을 품은
   * 본문({@link #holdsNul} — UTF-8 에서 U+0000 은 0x00 바이트뿐이고 0x00 은 U+0000 뿐이다)은 JSON 이 아니고, {@link #cannotBeUsed} 도 쓸 수
   * 없다. ⚠️ 0x00 판정이 먼저다 — 그 본문을 Jackson 의 바이트 파서에 주면 자동 판별({@code ByteSourceJsonBootstrapper})이 0x00 의 무늬로
   * BOM 없는 UTF-16 을 짐작해 읽었다(main 1b6ac8b8 — 400 · 201 의 UTF-16 본문이 {@code invalid_grant} 를 코드로 실었다). 0x00 · BOM ·
   * UTF-8 아님을 거른 바이트는 UTF-8 로만 읽힌다. 200 은 같은 판정({@link #judged} — 0x00 이 먼저)이 오류 응답을 가른다.
   */
  static String usableText(byte[] body) {
    return holdsNul(body) || cannotBeUsed(body) ? null : new String(body, StandardCharsets.UTF_8);
  }

  /**
   * 그 토큰 요청이 보낸 비밀 — Authorization 의 자격(TokenManager 의 BasicAuthFilter 가 client secret 을 싣는 자리 — 그 Basic 을
   * 푼 시크릿도)과 폼의 비밀 매개변수({@link #SECRET_PARAMS} — 갱신의 refresh_token · password 그랜트의 password). auth 레인
   * {@code AuthClient.sentValues} 의 쌍둥이다 — {@link OAuthErrorCode#carried} 가 이것과 겹치는 {@code error} 를 싣지 않는다.
   * 비밀을 상태로 쥐지 않는다(요청에서 그때 읽는다).
   */
  static List<String> sentValues(ClientRequestContext request) {
    List<String> values = new ArrayList<>();
    String authorization = request.getHeaderString(HttpHeaders.AUTHORIZATION);
    if (authorization != null) {
      String credential = authorization.substring(authorization.indexOf(' ') + 1);
      values.add(credential);
      if (authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
        try {
          String pair = new String(Base64.getDecoder().decode(credential), StandardCharsets.UTF_8);
          values.add(pair.substring(pair.indexOf(':') + 1));
        } catch (IllegalArgumentException notBase64) {
          // 푼 꼴이 없다 — 자격 그대로만 비교한다(그 예외는 값을 인용하지 않지만 쓰지 않는다)
        }
      }
    }
    if (request.getEntity() instanceof MultivaluedMap<?, ?> form) {
      form.forEach((name, vs) -> {
        if (SECRET_PARAMS.contains(String.valueOf(name)) && vs != null) {
          for (Object v : vs) {
            if (v instanceof String s) values.add(s);
          }
        }
      });
    }
    values.removeIf(String::isEmpty);
    return values;
  }

  /**
   * 결합 직전의 판정. 통과한 바이트로 결합을 부르고, 결합이 그것을 쓰지 못하면(Jackson 의 형식 오류 · 결합기 없음) {@link Unusable} 로
   * 바꾼다 — 본문은 이미 다 읽어 메모리에 있으므로 그 실패는 운송이 아니라 끝까지 온 응답의 것이다.
   */
  @Override
  public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
    if (!Boolean.TRUE.equals(context.getProperty(JUDGE_ENTITY))) {
      return context.proceed();
    }
    int status = context.getProperty(STATUS) instanceof Integer s ? s : 0;
    List<String> sent = context.getProperty(SENT) instanceof String[] held ? List.of(held) : List.of();
    boolean json = Boolean.TRUE.equals(context.getProperty(JSON_TYPED));
    context.setInputStream(usableOrReject(context.getInputStream(), context.getProperty(AdminEngine.EXCHANGE), status, sent, json));
    try {
      return context.proceed();
    } catch (IOException | RuntimeException unbound) {
      throw new Unusable(status, UNBOUND, unbound);
    }
  }

  /**
   * 해제기 바깥의 판정 — {@code resteasy.allowGzip} 의 GZIPDecodingInterceptor 는 스트림을 감쌀 때 gzip 머리를 읽어, 거기서 난
   * {@link ZipException}(gzip 이 아님 · 지원하지 않는 압축 방법 · 머리 CRC)은 가장 안쪽 판정({@link #aroundReadFrom})에 닿지 않고
   * 전송 실패로 나갔다(JVM 실행 레그 실측 2026-11-11, main 부터 — 본문 · 꼬리의 손상은 안쪽이 이미 거부한다). 끝까지 온 본문을 풀지
   * 못한 것이라 같은 거부다(등록부 판정 Q1). 잘린 머리의 EOFException 은 끊긴 연결과 가를 수 없어 그대로다. 표시가 없는 엔티티는
   * 건드리지 않는다.
   */
  static final class CodingGuard implements ReaderInterceptor {
    @Override
    public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
      if (!Boolean.TRUE.equals(context.getProperty(JUDGE_ENTITY))) {
        return context.proceed();
      }
      try {
        return context.proceed();
      } catch (ZipException corrupt) {
        release(context.getInputStream(), context.getProperty(AdminEngine.EXCHANGE));
        throw new Unusable(context.getProperty(STATUS) instanceof Integer s ? s : 0, UNDECODABLE, null);
      }
    }
  }

  /**
   * {@link #judged} 를 지난 본문을 토큰으로 쓸 수 있는가 — 미디어 타입이 {@code application/json} 이 아니면({@code json} 이 거짓)
   * {@link NotJson}(본문이 무엇이든), 본문을 쓸 수 없으면 그 거부({@link #unusable}), id_token 이 상한을 넘으면 {@link IdTokenTooLarge},
   * 쓸 수 있는 access_token 이 없으면 {@link Unusable}, 통과하면 읽은 바이트를 그대로 넘긴다. 순서는 auth 레인
   * {@code TokenResponses.token} 과 같다 — error · Content-Type · 쓸 수 없는 본문 · id_token 의 상한 · 토큰(묶음 r 계약 R3 · 묶음 s E1).
   */
  private static ByteArrayInputStream usableOrReject(InputStream in, Object exchange, int status, List<String> sent,
      boolean json) throws IOException {
    byte[] body = judged(in, exchange, status, sent);
    if (!json) {
      release(in, exchange);
      throw new NotJson();
    }
    IOException unusable = unusable(status, body);
    if (unusable != null) {
      release(in, exchange);
      throw unusable;
    }
    if (carriesOverCapIdToken(body)) {
      release(in, exchange);
      throw new IdTokenTooLarge();
    }
    if (!carriesUsableAccessToken(body)) {
      release(in, exchange);
      throw new Unusable(status, REJECTED, null);
    }
    return new ByteArrayInputStream(body);
  }

  /**
   * 200 본문을 쓸 수 없으면 그 거부, 쓸 수 있으면 null. 순서가 정해져 있다 — 둘에 걸리면 앞의 것이다: UTF-8 이 아니다
   * ({@link #NOT_UTF8}) → 맨 앞 BOM({@link #startsWithBom} — JSON 이 아닌 본문과 같은 {@link #REJECTED}, 묶음 s 계약 N2) → 0x00
   * 바이트({@link #holdsNul} — {@link #REJECTED}) → 짝 없는 서로게이트({@link #UNPAIRED_SURROGATE}) → 같은 멤버 이름을 두 번 쓴
   * 객체({@link RepeatedName}). 테스트가 순서를 바로 본다(공개 메시지는 UTF-8 아님 · BOM · 0x00 · 서로게이트가 같다). ⚠️ bdddb41d 까지는
   * 서로게이트가 0x00 보다 먼저였다(계약의 순서와 어긋남 — {@code AdminGrantRepeatedMemberNameTest} 의 nul order 칸).
   */
  static IOException unusable(int status, byte[] body) {
    if (!isUtf8(body)) return new Unusable(status, NOT_UTF8, null);
    if (startsWithBom(body)) return new Unusable(status, REJECTED, null);
    if (holdsNul(body)) return new Unusable(status, REJECTED, null);
    if (holdsUnpairedSurrogate(body)) return new Unusable(status, UNPAIRED_SURROGATE, null);
    if (namesAMemberTwice(body)) return new RepeatedName();
    return null;
  }

  /**
   * 묶음 r · s 계약의 「쓸 수 없는 본문」 — UTF-8 이 아니다 · 맨 앞 BOM · 짝 없는 서로게이트 · 같은 멤버 이름을 두 번 쓴 객체. 그
   * {@code error} 는 세지 않는다.
   */
  static boolean cannotBeUsed(byte[] body) {
    return !isUtf8(body) || startsWithBom(body) || holdsUnpairedSurrogate(body) || namesAMemberTwice(body);
  }

  /**
   * 맨 앞 세 바이트가 UTF-8 BOM({@code EF BB BF})인가 — 그 본문은 쓸 수 없다(묶음 s 계약 N1 — 맨 앞의 것만 센다). ⚠️ 판정은 결합이 읽을
   * 바이트로 한다: Jackson 의 바이트 자동 판별({@code ByteSourceJsonBootstrapper})이 맨 앞 BOM 을 조용히 떼어, 이 검사 없이는 BOM 뒤의
   * 토큰으로 admin 요청이 나갔고(L1) 400 의 BOM 본문이 {@code invalid_grant} 를 코드로 실었다(L3 — main 1b6ac8b8 실측,
   * {@code AdminGrantRepeatedMemberNameTest}). auth 레인은 json-smart 가 BOM 을 JSON 으로 읽지 않아 이미 그렇다.
   */
  static boolean startsWithBom(byte[] body) {
    return body.length >= 3 && body[0] == (byte) 0xEF && body[1] == (byte) 0xBB && body[2] == (byte) 0xBF;
  }

  /**
   * JSON 본문의 어느 객체가 — 어느 깊이에서든, 배열 안도 — 같은 멤버 이름을 두 번 쓰는가. 이름은 Jackson 이 푼 그대로 비교한다
   * (<code>"&#92;u0061ccess_token"</code> 은 {@code "access_token"} 이다 — RFC 7493 §2.3). 서로 다른 객체의 같은 이름은 반복이 아니다.
   * 결합(Jackson — 같은 이름은 마지막 값을 쓴다)이 읽는 첫 값만 본다: 그 값이 끝나면 멈추고(결합은 뒤를 읽지 않는다), 그 안이 형식이
   * 틀리면 거짓이다(그 본문은 아래 판정 · 결합이 거부한다). ⚠️ 맵으로 결합한 뒤 보지 않는다 — 맵은 이미 하나로 접혔다. 스트리밍 파서라
   * 데이터 결합 · 다형 타입이 없다(보안 불변식 — {@code .claude/rules/java.md}).
   */
  static boolean namesAMemberTwice(byte[] body) {
    try (JsonParser p = JSON.createParser(body)) {
      Deque<Set<String>> open = new ArrayDeque<>();
      boolean repeated = false;
      for (JsonToken t = p.nextToken(); t != null; t = p.nextToken()) {
        switch (t) {
          case START_OBJECT -> open.push(new HashSet<>());
          case START_ARRAY -> open.push(IN_ARRAY);
          case END_OBJECT, END_ARRAY -> open.pop();
          case FIELD_NAME -> repeated |= !open.peek().add(p.currentName());
          default -> { } // 스칼라 값
        }
        if (open.isEmpty()) return repeated; // 첫 값이 끝났다
      }
      return false; // 첫 값이 끝나지 않았다 — 형식이 틀리다
    } catch (IOException malformed) {
      return false; // 파서 메시지는 본문을 인용할 수 있다 — 버린다
    }
  }

  /** 배열의 자리 — 이름이 오지 않는다(쓰지 않는 빈 집합 — 표식일 뿐이다). */
  private static final Set<String> IN_ARRAY = Set.of();

  /**
   * 상한+1 바이트까지만 읽는다(넘침을 알아챌 한 바이트) — 넘치면 상한의 거부(전송 실패), <b>쓸 수 있는</b> 본문({@link #cannotBeUsed}
   * 가 아니고 0x00 이 없다 — {@link #unusable} 이 null 인 본문)이 OAuth {@code error} 를 실었으면 {@link OAuthErrorResponse}(Content-Type
   * 과 무관하게 — 묶음 r 계약 R3 (1)), 아니면 읽은 바이트를 돌려준다(쓸 수 없는 본문의 판정은 미디어 타입 뒤다 — {@link #usableOrReject}).
   */
  private static byte[] judged(InputStream in, Object exchange, int status, List<String> sent) throws IOException {
    byte[] body;
    try {
      body = in == null ? new byte[0] : capPlusOne(in, exchange);
    } catch (ZipException corrupt) {
      // resteasy.allowGzip — GZIPDecodingInterceptor 가 끝까지 온 본문을 풀지 못했다(깨진 deflate · CRC). 잘린 gzip 의 EOFException 은
      // 끊긴 연결과 가를 수 없어 전송 실패 그대로다(등록부 판정 Q1, 2026-11-11). 원인은 달지 않는다 — 메시지는 상수다.
      release(in, exchange);
      throw new Unusable(status, UNDECODABLE, null);
    }
    if (body.length > ResponseLimits.MAX_TOKEN_RESPONSE_BYTES) {
      release(in, exchange);
      throw new IOException(TOO_LARGE);
    }
    // 0x00 판정이 먼저다 — 그 뒤의 파서는 UTF-8 로만 읽는다(인코딩을 짐작하지 않는다 — usableText). 코드는 UTF-8 글에서 읽는다.
    if (!holdsNul(body) && namesAnError(body) && !cannotBeUsed(body)) {
      release(in, exchange);
      throw new OAuthErrorResponse(status, OAuthErrorCode.carried(oauthError(new String(body, StandardCharsets.UTF_8)), sent));
    }
    return body;
  }

  /**
   * 최상위가 JSON 객체이고 그 {@code error} 하나라도 있고 null 도 "" 도 아니다 — 문자열이 아니어도(숫자 · 객체 · 배열 · 불리언) 성공
   * 상태의 OAuth 오류 응답이다(등록부 auth-2xx-error-code-divergent · token-response-residual-divergence A). 결합(AccessTokenResponse)은
   * {@code error} 칸을 읽어 두지만 TokenManager 는 그것을 보지 않고 {@code access_token} 을 썼다 — 실려 있으면 그 토큰으로 admin 요청이
   * 나갔다(실측 — 숫자 · 불리언은 결합이 문자열로 바꿔 받았다). 판정은 access_token 보다 먼저다(쓸 수 있는 토큰이 함께 실려도 쓰지
   * 않는다). 중복 키는 하나라도 그러면 오류다(access_token 처럼 전부 본다 — 닫는 쪽으로). 실을 코드는 {@link #oauthError} 가 고른다.
   * 형식이 틀리면 false — 그 본문은 아래 판정이 거부한다.
   */
  static boolean namesAnError(byte[] body) {
    try (JsonParser p = JSON.createParser(body)) {
      if (p.nextToken() != JsonToken.START_OBJECT) return false;
      while (p.nextToken() == JsonToken.FIELD_NAME) {
        boolean error = ERROR.equals(p.currentName());
        JsonToken value = p.nextToken();
        if (error && value != JsonToken.VALUE_NULL && !(value == JsonToken.VALUE_STRING && p.getText().isEmpty())) return true;
        p.skipChildren();
      }
      return false;
    } catch (IOException malformed) {
      return false; // 파서 메시지는 본문을 인용할 수 있다 — 버린다(아래 판정이 같은 본문을 거부한다)
    }
  }

  /**
   * 최상위가 JSON 객체이고 그 {@code error} 하나라도 비어 있지 않은 JSON 문자열이면 그 값(중복 키는 그 첫 것), 아니면 null — 그 응답이
   * 싣는 OAuth 코드의 후보다(성공 상태는 {@link #namesAnError} 가 판정한 뒤, 오류 상태는 {@link #usableText} 를 지난 뒤). 코드로 싣는 것은
   * {@link OAuthErrorCode#carried} 가 허락한 것뿐이다. 형식이 틀리면 null — 그 본문은 아래 판정이 거부한다. 글({@code text} — UTF-8 로 푼
   * 본문)을 읽는다 — 바이트를 주면 Jackson 이 인코딩을 짐작한다.
   */
  static String oauthError(String text) {
    try (JsonParser p = JSON.createParser(text)) {
      if (p.nextToken() != JsonToken.START_OBJECT) return null;
      while (p.nextToken() == JsonToken.FIELD_NAME) {
        boolean error = ERROR.equals(p.currentName());
        JsonToken value = p.nextToken();
        if (error && value == JsonToken.VALUE_STRING && !p.getText().isEmpty()) return p.getText();
        p.skipChildren();
      }
      return null;
    } catch (IOException malformed) {
      return null; // 파서 메시지는 본문을 인용할 수 있다 — 버린다(아래 판정이 같은 본문을 거부한다)
    }
  }

  /**
   * 엄격한 UTF-8 인가 — auth 레인 {@code CappedResponseSender.isUtf8} 의 쌍둥이다(두 모듈은 서로를 모르고 — §4 — core 에 두면 공개
   * API 가 된다). ⚠️ Jackson 의 바이트 파서는 겹침 꼴({@code C1 81} → {@code A})을 받아들인다 — 이 검사 없이는 auth 레인이 거부하는
   * 본문으로 admin 이 {@code Bearer goodA} 를 보냈다(독립 레그 실측 · {@code TokenResponseClassTest} S5). 잘못된 바이트를 대체하지
   * 않고 보고하는 디코더로 입력의 끝까지 잰다 — 고정 4 KiB 버퍼를 비우며 넘칠 때마다 잇는다(넘침에서 멈추면 첫 4096 글자 뒤를 보지
   * 않는다 — {@code TokenResponseGuardTest}). 끝을 알리고 디코딩하므로 잘린 마지막 열도 보고된다. BOM 은 유효한 바이트다. ASCII
   * 뿐인 본문(토큰 응답은 대개 그렇다)은 디코더도 버퍼도 잡지 않고 참이다 — 판정마다 8 KiB 를 더 잡으면 작은 토큰 응답 하나의 할당이
   * 63,104 → 71,080 바이트였다(Kotlin {@code TokenResponseGuardTest} 의 한도 64 KiB, 실측).
   */
  static boolean isUtf8(byte[] body) {
    if (isAscii(body)) return true;
    CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT);
    ByteBuffer in = ByteBuffer.wrap(body);
    CharBuffer out = CharBuffer.allocate(4096);
    CoderResult result;
    do {
      out.clear(); // 넘침 — 디코딩한 글자는 쓰지 않는다
      result = decoder.decode(in, out, true);
    } while (result.isOverflow());
    return !result.isError();
  }

  private static boolean isAscii(byte[] body) {
    for (byte b : body) {
      if (b < 0) return false;
    }
    return true;
  }

  /**
   * Content-Type 값의 미디어 타입(첫 {@code ;} 앞, 앞뒤 SP · HTAB 를 뺀 것)이 ASCII 대소문자를 무시해 정확히 {@code application/json}
   * 인가 — 헤더가 없으면(null) 아니다. auth 레인 {@code TokenResponses.isJsonMediaType} 의 쌍둥이다(두 모듈은 서로를 모른다 —
   * {@link #isUtf8} 와 같은 이유). ⚠️ {@code equalsIgnoreCase} · {@code strip} 을 쓰지 않는다 — 유니코드 접기는 {@code ı}(U+0131) ·
   * {@code ſ}(U+017F)를 {@code i} · {@code s} 로 맞추고, {@code strip} 은 VT 같은 다른 공백도 뺀다. 값에 쉼표가 하나라도 있으면(따옴표
   * 안이어도) 아니다 — 받는 값은 JAX-RS {@code getHeaderString} 이 모든 줄을 쉼표로 이은 것이라 둘 이상의 줄이거나 한 줄에 둘을 적은
   * 것이다(묶음 t 계약 C1 — 그 전에는 첫 {@code ;} 앞만 보아 {@code application/json; charset=utf-8} 뒤에 {@code text/plain} 줄을 단
   * 200 의 토큰으로 admin 요청을 보냈다).
   */
  static boolean isJsonMediaType(String contentType) {
    if (contentType == null || contentType.indexOf(',') >= 0) return false;
    int end = contentType.indexOf(';');
    int to = end < 0 ? contentType.length() : end;
    int from = 0;
    while (from < to && isOws(contentType.charAt(from))) from++;
    while (to > from && isOws(contentType.charAt(to - 1))) to--;
    if (to - from != JSON_MEDIA_TYPE.length()) return false;
    for (int i = 0; i < JSON_MEDIA_TYPE.length(); i++) {
      char c = contentType.charAt(from + i);
      if (c >= 'A' && c <= 'Z') c = (char) (c + ('a' - 'A'));
      if (c != JSON_MEDIA_TYPE.charAt(i)) return false;
    }
    return true;
  }

  private static boolean isOws(char c) {
    return c == ' ' || c == '\t';
  }

  /**
   * 0x00 바이트가 있는가 — UTF-8 JSON 텍스트에는 없다(RFC 8259 §7: 문자열 안의 제어 문자는 이스케이프하고 밖에는 둘 수 없다). 모든
   * 바이트가 UTF-8 인 BOM 없는 UTF-16 본문을 Jackson 의 바이트 파서와 결합이 인코딩을 짐작해 받아들였다 — auth 레인은 거부한다
   * (등록부 token-response-class-residue, 2026-11-11 실측). 짐작은 앞 네 바이트의 0x00 으로 하므로 이 검사가 그 길을 닫는다.
   */
  static boolean holdsNul(byte[] body) {
    for (byte b : body) {
      if (b == 0) return true;
    }
    return false;
  }

  /**
   * JSON 텍스트가 짝 없는 UTF-16 서로게이트의 {@code \\u} 이스케이프를 품는가 — auth 레인 {@code CappedResponseSender.holdsUnpairedSurrogate}
   * 의 쌍둥이다(두 모듈은 서로를 모른다 — {@link #isUtf8} 와 같은 이유). 그 값은 Bearer 로 보낼 수 없고 HttpCore 가 {@code ?} 로 바꿨다.
   */
  static boolean holdsUnpairedSurrogate(byte[] json) {
    boolean inString = false;
    for (int i = 0; i < json.length; i++) {
      byte b = json[i];
      if (!inString) {
        inString = b == '"';
      } else if (b == '"') {
        inString = false;
      } else if (b == '\\' && i + 1 < json.length) {
        if (json[i + 1] != 'u') {
          i++; // 두 글자 이스케이프 — 이스케이프된 글자를 건너뛴다
          continue;
        }
        int unit = hex4(json, i + 2);
        if (unit < 0) {
          i++; // 형식이 틀린 이스케이프 — 파서의 몫이다. 거기서 멈추면 뒤의 짝 없는 서로게이트를 못 본다(Grok 레그)
          continue;
        }
        i += 5;
        if (unit >= 0xDC00 && unit <= 0xDFFF) return true; // 앞에 높은 서로게이트가 없는 낮은 서로게이트
        if (unit >= 0xD800 && unit <= 0xDBFF) {
          int low = i + 2 < json.length && json[i + 1] == '\\' && json[i + 2] == 'u' ? hex4(json, i + 3) : -1;
          if (low < 0xDC00 || low > 0xDFFF) return true;
          i += 6;
        }
      }
    }
    return false;
  }

  /** {@code at} 의 16진 넷(대소문자 무관)의 값, 아니면 -1. */
  private static int hex4(byte[] json, int at) {
    if (at + 4 > json.length) return -1;
    int value = 0;
    for (int k = at; k < at + 4; k++) {
      int digit = Character.digit(json[k], 16);
      if (digit < 0) return -1;
      value = value << 4 | digit;
    }
    return value;
  }

  /** 오류 상태의 본문 — 상한+1 바이트까지만 읽어 넘치면 거부, 아니면 읽은 바이트를 그대로 돌려준다(판정은 하지 않는다). */
  private static byte[] withinCapOrReject(InputStream in, Object exchange) throws IOException {
    byte[] body = capPlusOne(in, exchange);
    if (body.length > ResponseLimits.MAX_TOKEN_RESPONSE_BYTES) {
      release(in, exchange);
      throw new IOException(TOO_LARGE);
    }
    return body;
  }

  /**
   * 오류 상태의 토큰 응답에 {@link #filter} 가 달아 둔 코드 — 그 실패가 이 가드가 판정한 응답의 것이 아니거나(손으로 지은 {@link Response})
   * 그 본문이 코드를 싣지 않았으면 null. RESTEasy 는 응답의 속성을 그 교환의 요청 속성과 같은 맵으로 잇는다
   * ({@code ClientInvocation.filterResponse} — {@link #JUDGE_ENTITY} 가 ReaderInterceptor 에 닿는 길과 같다).
   */
  static String codeOf(Response response) {
    if (!(response instanceof ClientResponse judged) || judged.getProperties() == null) return null;
    return judged.getProperties().get(CODE) instanceof String code ? code : null;
  }

  /**
   * {@code readNBytes(상한+1)} — 다만 길이 0 의 읽기는 스트림에 넘기지 않고 0 이다. JDK 의 {@code readNBytes} 는 다 채운 뒤 길이 0 으로
   * 한 번 더 묻고, HttpCore 의 버퍼는 비었을 때 그것도 소켓에서 기다린다 — 상한+1 바이트 뒤 멈춘 서버 앞에서 거부가 읽기 타임아웃을
   * 기다렸다(실측 {@code AdminRejectedResponseCutTest} — auth 레인의 {@code BoundedTransport.wireBounded} 와 같은 처방). 길이가 있는
   * 읽기가 0 을 돌려주면(InputStream 계약 위반) 교환을 놓고 {@link #NO_PROGRESS} 로 거부한다 — {@code readNBytes} 는 그 스트림 앞에서
   * 조각을 새로 할당하며 끝없이 돌았다(200 ms 에 1.5 GB · 등록부 {@code jvm-admin-token-guard-residuals} (2)).
   */
  private static byte[] capPlusOne(InputStream in, Object exchange) throws IOException {
    return new FilterInputStream(in) {
      @Override public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        int n = super.read(b, off, len);
        if (n == 0) {
          release(in, exchange);
          throw new IOException(NO_PROGRESS);
        }
        return n;
      }
    }.readNBytes(ResponseLimits.MAX_TOKEN_RESPONSE_BYTES + 1);
  }

  /**
   * 거부하기 전에 그 교환을 놓는다 — 엔진이 단 손잡이({@link AdminEngine#EXCHANGE})로 연결을 <b>읽지 않고</b> 끊은 뒤 스트림을 닫는다.
   * 끊지 않고 닫으면 HttpCore 의 닫기가 나머지를 EOF 까지 비웠다(거부한 64 MiB 를 서버가 끝까지 썼다 — 실측
   * {@code AdminRejectedResponseCutTest}). 끊은 뒤의 닫기는 소켓에 닿지 못하고(이미 닫혔다) 버퍼에 남은 것만 지나간다. EOF 까지 읽고
   * 거부한 응답의 연결은 이미 풀로 돌아갔고 끊기는 그것을 건드리지 않는다. 손잡이가 없으면(다른 엔진) 닫기만 한다.
   */
  private static void release(InputStream in, Object exchange) {
    if (exchange instanceof AdminEngine.Exchange cuttable) cuttable.cut();
    closeQuietly(in);
  }

  /**
   * 거부하기 전에 스트림을 닫고, 닫기의 실패는 버린다. ⚠️ 응답 필터가 던지면 RESTEasy({@code ClientInvocation.invoke})가 응답을
   * try/catch 없이 닫는다 — 그 닫기가 실패하면(끊긴 연결에서 나머지를 읽으려다 · 끊지 못한 연결에서 청크 크기 줄 오류·잘린 본문·읽기
   * 타임아웃) 그 {@code ProcessingException} 이 이 거부를 대신해 걸러지지 않은 채 나갔고, 청크 크기 줄 오류는 응답 바이트를 메시지에
   * 실었다(실측 — {@code AdminTokenResponseTest}). 여기서 먼저 닫으면 뒤의 닫기는 아무것도 하지 않는다(BufferedInputStream·
   * EofSensorInputStream 모두 두 번째 닫기가 no-op).
   */
  private static void closeQuietly(InputStream in) {
    if (in == null) return;
    try {
      in.close();
    } catch (IOException releaseFault) {
      // 버린다 — 결과는 거부다(메시지는 응답 바이트를 인용할 수 있다)
    }
  }

  /**
   * 최상위가 JSON 객체이고 그 {@code access_token} 이 하나 이상이며 전부 그대로 보낼 수 있는 bearer({@link #sendableAsIs})인
   * 문자열이다. 형식이 틀리면 false.
   */
  static boolean carriesUsableAccessToken(byte[] body) {
    try (JsonParser p = JSON.createParser(body)) {
      if (p.nextToken() != JsonToken.START_OBJECT) return false;
      boolean found = false;
      while (p.nextToken() == JsonToken.FIELD_NAME) {
        boolean accessToken = ACCESS_TOKEN.equals(p.currentName());
        JsonToken value = p.nextToken();
        if (!accessToken) {
          p.skipChildren();
        } else if (value != JsonToken.VALUE_STRING || !sendableAsIs(p.getText())) {
          return false;
        } else {
          found = true;
        }
      }
      return found;
    } catch (IOException malformed) {
      return false; // 파서 메시지는 본문을 인용할 수 있다 — 버리고 거부만 한다
    }
  }

  /**
   * 묶음 s 계약 E1(등록부 exchange-id-token-preparsed) — 최상위가 JSON 객체이고 그 {@code id_token} 이 JSON 문자열이며 그 값의 UTF-8
   * 바이트가 {@link #ID_TOKEN_MAX_BYTES} 를 넘는다(검증기와 같은 {@code >}). 결합(AccessTokenResponse)은 그 문자열을 쥐고 TokenManager 는
   * 보지 않는다 — 수정 전에는 그 응답의 토큰으로 admin 요청이 나갔다(실측 — {@code AdminGrantRepeatedMemberNameTest}). 이 판정은 그
   * 값을 base64 로 풀지 않는다. 없거나 null 이거나 문자열이 아니면 false(이 규칙이 아니다), 형식이 틀리면 false — 결합이 거부한다. 이름
   * 반복은 {@link #unusable} 이 먼저 거부하므로 첫 {@code id_token} 이 유일하다.
   */
  static boolean carriesOverCapIdToken(byte[] body) {
    try (JsonParser p = JSON.createParser(body)) {
      if (p.nextToken() != JsonToken.START_OBJECT) return false;
      while (p.nextToken() == JsonToken.FIELD_NAME) {
        boolean idToken = ID_TOKEN.equals(p.currentName());
        JsonToken value = p.nextToken();
        if (idToken && value == JsonToken.VALUE_STRING) {
          return p.getText().getBytes(StandardCharsets.UTF_8).length > ID_TOKEN_MAX_BYTES;
        }
        p.skipChildren();
      }
      return false;
    } catch (IOException malformed) {
      return false; // 파서 메시지는 본문을 인용할 수 있다 — 버린다(결합이 같은 본문을 거부한다)
    }
  }

  /**
   * 그대로 보낼 수 있는 bearer 인가 — 아홉 언어 공통 규칙(등록부 {@code bearer-token-grammar-divergent}, 2026-10-29)의 <b>받는 자리
   * 갈래</b>: 비어 있지 않은 RFC 6750 {@code b64token}({@code [A-Za-z0-9\-._~+/]+=*}, ASCII — {@code =} 는 끝의 채움으로만)이다.
   * 규칙은 앞뒤의 SP·HTAB·CR·LF 를 떼고 남은 것을 보내지만, 여기서는 그 값을 보낼 수 없다 — admin 요청의 헤더는 keycloak-admin-client 의
   * {@code BearerAuthFilter} 가 TokenManager 에 결합된 값으로 직접 단다. 그래서 다듬어야 하는 토큰도 거부한다(b64token 에 그 넷이 없어
   * 「다듬은 꼴과 같고 b64token 이다」가 곧 이 검사다 — IdP 는 그런 토큰을 내지 않는다). 거부한 access_token 은 캐시되지 않고(다음
   * 호출이 다시 부여한다) admin 요청은 나가지 않는다. 수정 전에는 HTAB 밖의 C0 와 DEL 만 거부해 SP·HTAB·Latin-1 은 그대로, C1·U+00FF
   * 위·짝 없는 서로게이트는 HttpCore 가 {@code ?} 로 바꿔 보냈다(실측 {@code BearerTokenGrammarTest}). TokenManager 의 토큰은 모두 이
   * 응답에서 오므로(부여·갱신 — 다른 길로 넣는 setter 가 없다) 보낼 때 다시 보지 않는다.
   */
  static boolean sendableAsIs(String token) {
    return B64TOKEN.matcher(token).matches();
  }

  /**
   * 끝까지 온 토큰 응답을 쓸 수 없다 — 그 응답의 상태를 싣는다({@link AdminExceptions} 가 {@code KeycloakAuthException} 으로 바꾸고
   * 상태를 메시지에 싣는다). 메시지는 상수다(응답을 인용하지 않는다). 결합의 실패면 그 예외를 원인으로 단다 — 원인 사슬은 SDK
   * 예외의 생성자가 거른다({@code WithheldCauses} — 응답 파서 · {@code ResponseProcessingException}).
   */
  static final class Unusable extends IOException {
    private static final long serialVersionUID = 1L;
    private final int status;

    Unusable(int status, String message, Throwable cause) {
      super(message, cause);
      this.status = status;
    }

    int status() {
      return status;
    }
  }

  /**
   * 오류가 아닌 200 토큰 응답의 미디어 타입이 {@code application/json} 이 아니다(헤더가 없어도) — 토큰이 아니다(묶음 q 계약 C-G · auth 레인
   * {@code TokenResponses} 의 규칙). {@link AdminExceptions} 가 코드 없는 「admin token request failed: {@value #NOT_JSON}」 로 바꾼다.
   * 메시지는 상수다(받은 Content-Type 도 본문도 싣지 않는다). 수정 전에는 「(unusable token response)」 였다(실측 main 7d942fe2 —
   * {@code AdminGrantContentTypeTest} g1 · g2 · g4 · g8).
   */
  static final class NotJson extends IOException {
    private static final long serialVersionUID = 1L;

    NotJson() {
      super(NOT_JSON);
    }
  }

  /**
   * 미디어 타입이 {@code application/json} 인 200 토큰 응답의 어느 객체가 같은 멤버 이름을 두 번 쓴다({@link #namesAMemberTwice} — 묶음 r
   * 계약 R1). {@link AdminExceptions} 가 코드 없는 「admin token request failed: {@value #REPEATED_NAME}」 로 바꾼다 — admin 요청은
   * 나가지 않는다. 메시지는 상수다(본문의 이름도 값도 싣지 않는다). 수정 전에는 결합(Jackson)이 마지막 값을 써 그 토큰으로 admin 요청이
   * 나갔고, {@code error} 를 두 번 쓴 본문은 첫 값을 코드로 실었다(main aa0a5339 — {@code AdminGrantRepeatedMemberNameTest}).
   */
  static final class RepeatedName extends IOException {
    private static final long serialVersionUID = 1L;

    RepeatedName() {
      super(REPEATED_NAME);
    }
  }

  /**
   * 미디어 타입이 {@code application/json} 인 쓸 수 있는 200 토큰 응답의 id_token 이 받는 토큰의 길이 상한을 넘는다
   * ({@link #carriesOverCapIdToken} — 묶음 s 계약 E1). {@link AdminExceptions} 가 코드 없는 「admin token request failed: {@value
   * #ID_TOKEN_TOO_LARGE}」 로 바꾼다 — admin 요청은 나가지 않는다. 메시지는 상수다(값을 싣지 않는다).
   */
  static final class IdTokenTooLarge extends IOException {
    private static final long serialVersionUID = 1L;

    IdTokenTooLarge() {
      super(ID_TOKEN_TOO_LARGE);
    }
  }

  /**
   * 오류 상태처럼 실패하는 2xx 토큰 응답 — 200 의 본문이 OAuth 오류 응답이거나({@link #namesAnError} — 등록부
   * auth-2xx-error-code-divergent) 상태가 200 이 아닌 2xx 다({@link #filter} — 토큰 응답의 성공은 200 뿐이다). 그 상태와, 그
   * {@code error} 가운데 {@link OAuthErrorCode#carried} 가 허락한 코드(아니면 null)를 싣는다. {@link AdminExceptions} 가 같은 본문의
   * 4xx 와 같은 꼴(「admin token request failed: HTTP &lt;상태&gt;」)로 바꾸고 코드는 {@code getError()} 에 싣는다 — 아홉 언어의 규칙.
   * 그 레인의 4xx 도 같은 코드를 싣는다({@link #codeOf}). 메시지는 상태로만 고른 상수다(응답을 인용하지 않는다).
   */
  static final class OAuthErrorResponse extends IOException {
    private static final long serialVersionUID = 1L;
    private final int status;
    private final String code;

    OAuthErrorResponse(int status, String code) {
      super(status == 200 ? "token endpoint answered a success status with an OAuth error"
          : "token endpoint answered a status other than 200");
      this.status = status;
      this.code = code;
    }

    int status() {
      return status;
    }

    /** 보낸 비밀과 겹치지 않는 코드 모양의 {@code error}, 아니면 null. */
    String code() {
      return code;
    }
  }
}
