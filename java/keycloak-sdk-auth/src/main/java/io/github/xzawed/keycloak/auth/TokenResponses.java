package io.github.xzawed.keycloak.auth;

import com.nimbusds.oauth2.sdk.ErrorObject;
import com.nimbusds.oauth2.sdk.ParseException;
import com.nimbusds.oauth2.sdk.TokenErrorResponse;
import com.nimbusds.oauth2.sdk.TokenIntrospectionErrorResponse;
import com.nimbusds.oauth2.sdk.TokenIntrospectionResponse;
import com.nimbusds.oauth2.sdk.TokenResponse;
import com.nimbusds.oauth2.sdk.http.HTTPResponse;
import com.nimbusds.oauth2.sdk.util.JSONObjectUtils;
import com.nimbusds.openid.connect.sdk.OIDCTokenResponseParser;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;
import java.util.Map;

/**
 * 토큰(세 그랜트) · introspection 응답의 해석 — Nimbus 의 파서 그대로이되, 성공 상태(200 — Nimbus 가 성공으로 읽는 유일한 상태)의
 * 본문이 JSON 객체이고 그 {@code error} 가 있고 null 도 "" 도 아니면 그 응답은 <b>오류 응답</b>이다(등록부
 * auth-2xx-error-code-divergent · token-response-residual-divergence A). 400 이 같은 본문을 실었을 때와 같은 길로 보낸다 — 같은
 * 타입 · 같은 메시지 꼴(설명, 없으면 상태) · 같은 코드 판정({@link OAuthErrorCode#carried} — 문자열이 아닌 {@code error} 는 코드가
 * 아니고, 보낸 비밀의 되울림은 여전히 싣지 않는다).
 *
 * <p>⚠️ 수정 전에는 그 본문의 나머지를 썼다 — {@code access_token} 이 있으면 토큰을 돌려주고(공급자는 캐시했다), {@code active} 가
 * 참이면 활성으로 읽었다. 없으면 코드 없는 「… request error」 였다(실측 — {@code TokenResponseClassTest}). 이제 그 본문에서 아무것도
 * 쓰지 않는다 — 문자열이 아닌 {@code error}(숫자 · 객체 · 배열 · 불리언)도 그렇다(예전에는 나머지가 판정해 토큰을 썼다). null 이거나
 * 비었으면 {@code error} 가 없는 것과 같다. 토큰 · introspection 응답의 본문은 Content-Type 과 무관하게 읽는다({@link #tokenError}) —
 * 200 의 성공은 미디어 타입이 {@code application/json} 일 때뿐이다({@link #NOT_JSON} · {@link #NOT_JSON_INTROSPECTION}).
 *
 * <p>⚠️ {@link AuthClient} 에 두지 않는 까닭: 그 파일은 통합 실행으로 재는 경계 파일이고(scripts/integration-coverage.json) 이 갈래는
 * 실 Keycloak 이 닿지 않는다 — 여기 두면 단위 게이트가 잰다.
 */
final class TokenResponses {
  private TokenResponses() {}

  /** 200 토큰 응답의 미디어 타입이 {@code application/json} 이 아닐 때 메시지의 끝 — 받은 값은 싣지 않는다. */
  static final String NOT_JSON = "token response Content-Type is not application/json";

  /** 200 introspection 응답의 미디어 타입이 {@code application/json} 이 아닐 때 메시지의 끝 — 받은 값은 싣지 않는다. */
  static final String NOT_JSON_INTROSPECTION = "introspection response Content-Type is not application/json";

  private static final String JSON_MEDIA_TYPE = "application/json";

  /** client_credentials · refresh 의 응답 — {@link #tokenError} 가 오류 응답을 가른 뒤 {@link TokenResponse#parse}. */
  static TokenResponse token(HTTPResponse response, String operation) throws ParseException {
    ErrorObject error = tokenError(response);
    if (error != null) return new TokenErrorResponse(error);
    requireJsonMediaType(response, operation, NOT_JSON);
    return TokenResponse.parse(response);
  }

  /** 코드 교환의 응답(id_token 을 보존하는 OIDC 파서) — {@link #token} 과 같은 판정. */
  static TokenResponse oidcToken(HTTPResponse response, String operation) throws ParseException {
    ErrorObject error = tokenError(response);
    if (error != null) return new TokenErrorResponse(error);
    requireJsonMediaType(response, operation, NOT_JSON);
    return OIDCTokenResponseParser.parse(response);
  }

  /**
   * 토큰 엔드포인트의 응답이 오류 응답이면 그 {@link ErrorObject}, 아니면 null — 본문은 <b>Content-Type 과 무관하게</b> JSON 객체로
   * 읽는다(헤더가 없어도). 200 이 아닌 상태는 언제나 오류 응답이고, 본문이 JSON 객체면 그 {@code error} · 설명이 실린다(코드 판정은
   * 호출부의 {@link OAuthErrorCode#carried}). 200 은 그 {@code error} 가 있고 null 도 "" 도 아닐 때만 오류 응답이다.
   *
   * <p>⚠️ Nimbus 의 {@code ErrorObject.parse(HTTPResponse)} 는 {@code application/json} 이 아닌 본문을 읽지 않고 코드 없는 오류를
   * 만든다 — {@code text/plain} · 헤더 없는 400 · 201 · 503 과 200 의 {@code invalid_grant} 가 코드 칸에 실리지 않았다(실측 main
   * 9b1b097d — {@code TokenContentTypeTest}). 그래서 본문을 직접 읽고 Nimbus 가 하는 일({@code ErrorObject.parse(JSONObject)} 에
   * 상태를 단다)을 한다. JSON 객체가 아닌 본문은 Nimbus 와 같이 코드도 설명도 없는 그 상태의 오류다. 파서 예외는 버린다 — 그 메시지는
   * 응답을 인용할 수 있다.
   */
  static ErrorObject tokenError(HTTPResponse response) {
    int status = response.getStatusCode();
    ErrorObject withoutBody = status == HTTPResponse.SC_OK ? null : new ErrorObject(null, null, status);
    String text = response.getBody(); // 빈 본문은 null 이다(CappedResponseSender.asNimbusReadsIt)
    if (text == null) return withoutBody;
    try {
      var body = JSONObjectUtils.parse(text);
      if (status == HTTPResponse.SC_OK && !namesError(body)) return null;
      ErrorObject parsed = ErrorObject.parse(body);
      return new ErrorObject(parsed.getCode(), parsed.getDescription(), status, parsed.getURI(), parsed.getCustomParams());
    } catch (ParseException notAJsonObject) {
      return withoutBody;
    }
  }

  /** 오류 응답이 아닌 200 은 미디어 타입이 {@code application/json} 일 때만 읽는다({@link #isJsonMediaType}) — 아니면 코드 없는 인증 오류. */
  private static void requireJsonMediaType(HTTPResponse response, String operation, String notJson) {
    if (!isJsonMediaType(response.getHeaderValue("Content-Type"))) {
      throw new KeycloakAuthException(operation + " failed: " + notJson, null, null);
    }
  }

  /**
   * Content-Type 값의 미디어 타입(첫 {@code ;} 앞, 앞뒤 SP · HTAB 를 뺀 것)이 ASCII 대소문자를 무시해 정확히 {@code application/json}
   * 인가 — 헤더가 없으면(null) 아니다. ⚠️ {@code equalsIgnoreCase} · {@code strip} 을 쓰지 않는다 — 유니코드 접기는 {@code ı}(U+0131) ·
   * {@code ſ}(U+017F)를 {@code i} · {@code s} 로 맞추고, {@code strip} 은 VT 같은 다른 공백도 뺀다(세 레인이 같은 판정이어야 한다).
   */
  static boolean isJsonMediaType(String contentType) {
    if (contentType == null) return false;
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

  /** 본문의 {@code error} 가 있고 null 도 "" 도 아닌가(JSON null 은 파서가 null 로 둔다) — 문자열이 아니어도 오류를 이름한다. */
  private static boolean namesError(Map<String, Object> body) {
    Object error = body.get("error");
    return error != null && !"".equals(error);
  }

  /**
   * introspection 의 응답 — 토큰 응답과 같은 규칙이다(묶음 q 계약 C-I): {@link #tokenError} 가 오류 응답을 가르고(200 이 아닌 상태 ·
   * {@code error} 를 실은 200 — 본문은 Content-Type 과 무관하게 읽는다), 그 밖의 200 은 미디어 타입이 {@code application/json} 일 때만
   * 성공 파서가 읽는다 — 아니면 코드 없는 「Introspection failed: {@value #NOT_JSON_INTROSPECTION}」. ⚠️ 수정 전에는 Nimbus 의
   * {@code ErrorObject.parse(HTTPResponse)} 가 JSON 이 아닌 Content-Type 의 오류 본문을 읽지 않아 {@code text/plain} · 헤더 없는 400 ·
   * 401 · 201 · 503 과 200 의 {@code invalid_client} 가 코드 칸에 실리지 않았고, 200 의 거부는 「Introspection request error」 였다(실측
   * main 7d942fe2 — {@code IntrospectionContentTypeTest}).
   */
  static TokenIntrospectionResponse introspection(HTTPResponse response) throws ParseException {
    ErrorObject error = tokenError(response);
    if (error != null) return new TokenIntrospectionErrorResponse(error);
    requireJsonMediaType(response, "Introspection", NOT_JSON_INTROSPECTION);
    return TokenIntrospectionResponse.parse(response);
  }
}
