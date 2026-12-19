package io.github.xzawed.keycloak.admin;

import io.github.xzawed.keycloak.core.exception.*;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.RedirectionException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.client.ResponseProcessingException;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.List;
import java.util.function.Supplier;

/**
 * {@code jakarta.ws.rs.*} 예외를 SDK 공개 예외로 변환하는 경계. 리소스 파사드 메서드는
 * {@link #call(Supplier)} / {@link #run(Runnable)}로 admin-client 호출을 감싼다.
 */
final class AdminExceptions {
  private AdminExceptions() {}

  /**
   * 지금 스레드에서 도는 파사드 호출 하나가 받은 3xx 자원 응답 — 엔진이 알리고({@link #noteRedirect}) {@link #call} 이 판정한다. 파사드
   * 호출 밖({@code raw()})에서는 null 이다.
   */
  private static final ThreadLocal<Response[]> REDIRECTED = new ThreadLocal<>();
  /**
   * 지금 스레드에서 도는 파사드 호출 하나의 마지막 자원 요청이 {@code Authorization: Bearer <sent>} 에 실은 값 — 엔진이 그 요청을 보낼 때
   * 적고({@link #noteBearer}) {@link #translate} 가 그 응답의 오류 본문과 견준다. 토큰 공급자를 나중에 다시 읽지 않는다 — 그 사이 갱신이
   * 있으면 다른 토큰과 견주게 된다. 칸은 호출이 끝나면 지운다 — 예외에 싣지 않는다(예외에서 닿으면 그 자체가 토큰의 누출이다).
   */
  private static final ThreadLocal<String[]> SENT = new ThreadLocal<>();
  /** 보낸 bearer 를 되울린 오류 본문 대신 {@code keycloakError} 에 싣는 상수(등록부 error-message-surface-unspecified). */
  static final String WITHHELD = "response body withheld";
  private static final String BEARER = "Bearer ";

  /**
   * ⚠️ 3xx 자원 응답은 성공이 아니다 — 그 상태의 admin 예외다(분류는 4xx 와 같은 {@link #translate}). RESTEasy 의 프록시는 엔티티를
   * 돌려주는 메서드에서만 3xx 를 {@link RedirectionException} 으로 던지고, void 메서드(추출기가 400 이상만 던진다)와 {@link Response} 를
   * 돌려주는 메서드에서는 넘겨 Location 없는 302 에 update · delete 열 호출과 realms · roles 의 create 가 성공으로 돌아왔다(등록부
   * go-admin-3xx-read-as-success 의 부류 재스캔 · {@code AdminRedirectStatusTest}). 그 응답은 엔진이 알리고 여기서 같은
   * {@link RedirectionException} 으로 바꿔 {@link #translate} 를 태운다.
   */
  public static <T> T call(Supplier<T> action) {
    // 파사드 호출은 겹치지 않는다 — 람다는 admin-client 위임만 부른다(다른 파사드 호출을 부르지 않는다). 그래서 칸은 이 호출의
    // 것이고 끝나면 지운다(스레드 풀의 스레드에 값을 남기지 않는다 — Sonar S5164).
    Response[] redirected = new Response[1];
    String[] sent = new String[1];
    REDIRECTED.set(redirected);
    SENT.set(sent);
    RuntimeException failure = null;
    try {
      T result = action.get();
      if (redirected[0] != null) throw new RedirectionException(redirected[0]);
      return result;
    } catch (WebApplicationException e) {
      failure = e;
      throw translate(e, sent[0]);
    } catch (ProcessingException e) {
      // 그랜트의 실패는 여기로 온다 — RESTEasy 가 요청 필터(BearerAuthFilter)의 예외를 ProcessingException 으로 감싼다
      failure = e;
      String grant = grantFailure(e);
      if (grant != null) throw new KeycloakAuthException(grant, grantCode(e), e);
      // 전송 실패(연결거부/DNS/TLS/타임아웃)는 HTTP 상태가 없는 ProcessingException으로 온다.
      // WebApplicationException(상태 있음)과 달리 SDK 전송 예외로 변환한다(§4 경계, Kotlin 동형).
      throw new KeycloakTransportException("admin transport failure", e);
    } finally {
      // 이 호출이 토큰 그랜트의 선도였는데 그 요청이 토큰을 얻기 전에 끝났으면(그랜트 실패) 기다린 호출에 그 실패를 — 변환 전의 날것을 —
      // 알린다. 기다린 호출의 이 경계가 그것을 같은 종류 · 메시지로 다시 가른다(GrantGate)
      GrantGate.settle(failure);
      REDIRECTED.remove(); // 파사드 호출 밖에는 칸이 없다 — 응답을 쥐고 있지 않는다
      SENT.remove();
    }
  }

  /**
   * 엔진({@link AdminEngine#invoke})이 요청마다 부른다 — 지금 스레드의 파사드 호출 안에서 나가는 자원 요청의 {@code Authorization} 이
   * {@code Bearer <sent>} 면 그 {@code sent} 를 적는다(그 밖이면 지운다 — 칸은 늘 마지막 자원 요청의 것이다). 토큰 엔드포인트의 요청은
   * 적지 않는다(Basic 자격이고 그 실패는 인증 레인이 가른다). 파사드 호출 밖({@code raw()})도 적지 않는다.
   */
  static void noteBearer(String method, URI uri, String authorization) {
    String[] sent = SENT.get();
    if (sent == null || TokenResponseGuard.inScope(method, uri)) return;
    sent[0] = authorization != null && authorization.startsWith(BEARER) ? authorization.substring(BEARER.length()) : null;
  }

  /**
   * 파사드 <b>읽기</b> — 값은 디코드한 2xx 본문이고 null 이 아니다(묶음 v). RESTEasy 는 엔티티 없는 204 에 리더를 부르지 않고 null 을
   * 돌려주고({@code BuiltResponse.readEntity} — {@link AdminJsonBody} 의 판정이 닿지 않는다), Jackson 은 JSON {@code null} 을 null 로
   * 읽는다. 어느 쪽도 표현이 아니다 — JSON 이 아닌 2xx 본문과 같은 실패다: 결합이 본문을 못 읽었을 때와 같은
   * {@link ResponseProcessingException} 으로 던져 {@link #call} 이 같은 「admin transport failure」 로 바꾸고 원인 사슬은 SDK 예외의
   * 생성자가 거른다. 수정 전(main f43ec4f5)에는 {@code search} 가 null 을 돌려주고 {@code get} 은 {@code Optional.of} 의 날것
   * {@link NullPointerException} 이었다(실측 {@code AdminRestCharsetTest}). 쓰기(create · update · delete)는 {@link #call} · {@link #run}
   * 그대로다 — 그 204 는 성공이다.
   */
  static <T> T read(Supplier<T> action) {
    return call(() -> {
      T value = action.get();
      if (value == null) throw notJson();
      return value;
    });
  }

  /**
   * 파사드 <b>목록 읽기</b> — {@link #read} 에 더해 원소마다 JSON 객체여야 한다(등록부 admin-list-element-shape-divergent). Jackson 은
   * 원소 {@code null} 을 null 로 읽어 그대로 목록에 담는다 — 수정 전(main 66ff862a)에는 {@code [null]} · {@code [{},null]} 이 null 을
   * 품은 목록으로 돌아왔다(실측 {@code AdminRestCharsetTest}). 그 null 은 {@link #read} 의 null 과 같은 거부다. 객체도 null 도 아닌
   * 원소(수 · 문자열 · 불리언 · 배열 — {@code ""} · {@code [{}]} 도)는 표현에 생성자가 없어 결합이 이미 본문을 못 읽은 실패로 끝내므로
   * (같은 시험이 고정한다) 여기서는 null 만 보면 된다.
   */
  static <T> List<T> readList(Supplier<List<T>> action) {
    return read(() -> {
      List<T> list = action.get();
      if (list != null) {
        for (T element : list) {
          if (element == null) throw notJson();
        }
      }
      return list;
    });
  }

  /** 결합이 본문을 못 읽었을 때와 같은 거부 — {@link #call} 이 「admin transport failure」 로 바꾼다. */
  private static ResponseProcessingException notJson() {
    return new ResponseProcessingException(null, new AdminJsonBody.NotUtf8Json());
  }

  /**
   * 지금 스레드가 파사드 호출({@link #call}) 안에 있는가 — {@code raw()} 의 호출은 밖이다(칸이 없다). RESTEasy 의 동기 교환은 응답 필터까지
   * 부른 스레드에서 돌므로 {@link AdminJsonBody} 의 응답 필터가 이것으로 파사드의 2xx 본문에 표시를 단다({@code AdminRestCharsetTest} 의
   * raw 대조가 같은 클라이언트에서 가름을 잰다).
   */
  static boolean inFacadeCall() {
    return REDIRECTED.get() != null;
  }

  /**
   * 엔진({@link AdminEngine#invoke})이 응답마다 부른다 — 지금 스레드의 파사드 호출 안에서 온 3xx 자원 응답을 적는다. 그 호출은
   * {@link #call} 이 그 상태의 admin 예외로 끝낸다. 본문은 RESTEasy 가 오류 상태에 하듯 버퍼에 담는다(엔진이 건 오류 본문 상한 안 —
   * 4xx 와 같은 {@code keycloakError}). ⚠️ 토큰 엔드포인트의 응답은 적지 않는다 — 엔진은 그 본문에 상한을 걸지 않아(그 레인의 상한은
   * {@link TokenResponseGuard} 가 건다) 여기서 버퍼에 담으면 끝없이 읽고, 그 실패는 인증 레인이 가른다({@link #grantFailure}). 파사드 호출
   * 밖({@code raw()})도 적지 않는다 — 그 동작은 그대로다.
   */
  static void noteRedirect(String method, URI uri, Response response) {
    Response[] redirected = REDIRECTED.get();
    if (redirected == null || response.getStatus() / 100 != 3 || TokenResponseGuard.inScope(method, uri)) return;
    response.bufferEntity();
    redirected[0] = response;
  }

  /** 원인 사슬을 따라가는 깊이 — 사슬은 순환할 수 있다({@code initCause} 는 자기 자신만 막는다). */
  private static final int MAX_DEPTH = 16;

  /**
   * admin 의 자기 토큰 그랜트가 <b>끝까지 온</b> 응답으로 실패했으면 그 메시지, 아니면 null(등록부 token-response-class-divergent).
   * 그랜트는 keycloak-admin-client 의 TokenManager 가 BearerAuthFilter(요청 필터) 안에서 하므로 그 실패는 {@link ProcessingException}
   * 으로 온다 — 그 아래에 (1) {@link WebApplicationException} 이 있으면 토큰 엔드포인트의 오류 상태(RESTEasy 가 요청 필터의 예외를
   * 감싼다 — 자원 요청의 오류는 감싸지 않고 그대로 온다: {@link #translate}), (2) {@link TokenResponseGuard.Unusable} 이 있으면 쓸 수
   * 없는 2xx 다. 둘 다 응답이 다 왔다 — 인증 오류다(전에는 전송 오류였고, 토큰 엔드포인트의 404 가 「연결 실패」처럼 읽혔다). 그 밖
   * (연결 거부 · 타임아웃 · 상한 초과 {@link TokenResponseGuard#TOO_LARGE} · 깨진 틀)은 null — 전송 실패 그대로다. ⚠️ 메시지는 상태만
   * 싣는다 — 토큰 엔드포인트의 오류 본문은 그 요청의 클라이언트 시크릿을 되울릴 수 있다({@code AdminTokenEchoTest}). 분류는 타입으로만
   * 한다(메시지 문자열을 보지 않는다). 갱신 400 의 복구(TokenManager 가 {@code BadRequestException} 을 잡아 다시 부여한다)는 여기 오지
   * 않는다 — 다시 부여도 실패해야 온다. (3) {@link TokenResponseGuard.OAuthErrorResponse} 는 오류 상태처럼 실패하는 2xx 다(200 의 OAuth
   * 오류 응답 · 200 이 아닌 2xx) — 4xx 와 같은 꼴이고, 그 코드는 {@link #grantCode} 가 싣는다. (4) {@link TokenResponseGuard.NotJson} 은
   * 미디어 타입이 {@code application/json} 이 아닌 200 이다 — 코드 없이 「admin token request failed: {@value
   * TokenResponseGuard#NOT_JSON}」(auth 레인과 같은 끝). (5) {@link TokenResponseGuard.RepeatedName} 은 같은 멤버 이름을 두 번 쓴
   * 객체를 실은 200 이다 — 코드 없이 「admin token request failed: {@value TokenResponseGuard#REPEATED_NAME}」(묶음 r 계약 R1). (6)
   * {@link TokenResponseGuard.IdTokenTooLarge} 는 id_token 이 받는 토큰의 길이 상한을 넘는 200 이다 — 코드 없이 「admin token request
   * failed: {@value TokenResponseGuard#ID_TOKEN_TOO_LARGE}」(묶음 s 계약 E1).
   */
  static String grantFailure(ProcessingException e) {
    Throwable t = e.getCause();
    for (int depth = 0; t != null && depth < MAX_DEPTH; depth++, t = t.getCause()) {
      if (t instanceof TokenResponseGuard.OAuthErrorResponse error) return grantFailed(error.status());
      if (t instanceof TokenResponseGuard.NotJson) return GRANT_FAILED + TokenResponseGuard.NOT_JSON;
      if (t instanceof TokenResponseGuard.RepeatedName) return GRANT_FAILED + TokenResponseGuard.REPEATED_NAME;
      if (t instanceof TokenResponseGuard.IdTokenTooLarge) return GRANT_FAILED + TokenResponseGuard.ID_TOKEN_TOO_LARGE;
      if (t instanceof TokenResponseGuard.Unusable unusable) {
        return grantFailed(unusable.status()) + " (unusable token response)";
      }
      if (t instanceof WebApplicationException error) {
        return grantFailed(error.getResponse() == null ? 0 : error.getResponse().getStatus());
      }
    }
    return null;
  }

  /** 그랜트가 끝까지 온 응답으로 실패했다는 메시지의 머리. */
  private static final String GRANT_FAILED = "admin token request failed: ";

  /** 그랜트가 끝까지 온 응답으로 실패했다는 메시지 — 상태만 싣는다(본문은 그 요청의 시크릿을 되울릴 수 있다). */
  private static String grantFailed(int status) {
    return GRANT_FAILED + "HTTP " + status;
  }

  /**
   * {@link #grantFailure} 의 실패가 실은 OAuth 코드 — 보낸 비밀과 겹치지 않는 코드 모양의 값만, 아니면 null. 오류 상태처럼 실패한
   * 2xx 면 그 코드({@link TokenResponseGuard.OAuthErrorResponse#code}), 오류 상태면 가드가 그 응답에 달아 둔 코드다
   * ({@link TokenResponseGuard#codeOf} — 등록부 oauth-error-code-surface-divergent: 그 전에는 null). 응답 하나는 셋 중 하나만 낳는다.
   */
  static String grantCode(ProcessingException e) {
    Throwable t = e.getCause();
    for (int depth = 0; t != null && depth < MAX_DEPTH; depth++, t = t.getCause()) {
      if (t instanceof TokenResponseGuard.OAuthErrorResponse error) return error.code();
      if (t instanceof WebApplicationException error) return TokenResponseGuard.codeOf(error.getResponse());
    }
    return null;
  }

  public static void run(Runnable action) {
    call(() -> { action.run(); return null; });
  }

  public static KeycloakAdminException translate(WebApplicationException e) {
    return translate(e, null);
  }

  /**
   * 상태 → 리프 타입, 오류 본문 → {@code keycloakError}. ⚠️ 그 본문(또는 대신 싣는 예외 메시지 — create 의 409 는 admin-client 가
   * 본문의 errorMessage 를 메시지에 옮긴다)이 그 요청이 보낸 bearer {@code sent}(비어 있지 않을 때)를 대소문자 그대로의 부분 문자열로
   * 품으면 본문 대신 {@value #WITHHELD} 를 싣고, 원인은 타입 이름과 프레임만 남긴 사본으로 바꾼다 — 원래 예외는 메시지와 버퍼된 본문을
   * 쥔 {@link Response} 로 같은 토큰을 낸다({@code AdminBodyWithheldTest}). 그 밖은 오늘 그대로다.
   */
  static KeycloakAdminException translate(WebApplicationException e, String sent) {
    int status = e.getResponse() == null ? 0 : e.getResponse().getStatus();
    String body = safeBody(e);
    Throwable cause = e;
    if (sent != null && !sent.isEmpty() && body != null && body.contains(sent)) {
      body = WITHHELD;
      cause = withheldCause(e);
    }
    return switch (status) {
      case 404 -> new KeycloakNotFoundException(status, body, cause);
      case 409 -> new KeycloakConflictException(status, body, cause);
      case 403 -> new KeycloakForbiddenException(status, body, cause);
      default -> new KeycloakAdminException(status, body, cause);
    };
  }

  /** 보류한 본문을 쥔 원인의 사본 — 타입 이름과 프레임만(core {@code WithheldCauses} 와 같은 꼴). 메시지도 원인도 옮기지 않는다. */
  private static Throwable withheldCause(WebApplicationException e) {
    Exception copy = new Exception(e.getClass().getName() + " (message withheld: it can quote the response)");
    copy.setStackTrace(e.getStackTrace());
    return copy;
  }

  private static String safeBody(WebApplicationException e) {
    try {
      return e.getResponse() != null && e.getResponse().hasEntity()
          ? e.getResponse().readEntity(String.class) : e.getMessage();
    } catch (RuntimeException ex) {
      return e.getMessage();
    }
  }
}
