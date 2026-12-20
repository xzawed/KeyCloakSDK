package io.github.xzawed.keycloak.auth;

import com.nimbusds.oauth2.sdk.ErrorObject;
import com.nimbusds.oauth2.sdk.ParseException;
import com.nimbusds.oauth2.sdk.TokenErrorResponse;
import com.nimbusds.oauth2.sdk.TokenIntrospectionErrorResponse;
import com.nimbusds.oauth2.sdk.TokenIntrospectionResponse;
import com.nimbusds.oauth2.sdk.TokenResponse;
import com.nimbusds.oauth2.sdk.http.HTTPResponse;
import com.nimbusds.oauth2.sdk.util.JSONObjectUtils;
import com.nimbusds.oauth2.sdk.util.JSONUtils;
import com.nimbusds.openid.connect.sdk.OIDCTokenResponseParser;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

  /** 200 토큰 응답의 id_token 이 받는 토큰의 길이 상한을 넘을 때 메시지의 끝({@link #refuseOverCapIdToken}) — 값은 싣지 않는다. */
  static final String ID_TOKEN_TOO_LARGE = "token response id_token exceeds " + JwtValidator.JWT_MAX_BYTES + " bytes";

  /** client_credentials 의 응답 — {@link #tokenError} 가 오류 응답을 가른 뒤 {@link TokenResponse#parse}. */
  static TokenResponse token(HTTPResponse response, String operation) throws ParseException {
    ErrorObject error = tokenError(response);
    if (error != null) return new TokenErrorResponse(error);
    requireJsonMediaType(response, operation, NOT_JSON);
    refuseNotJsonText(response);
    refuseOverCapIdToken(response, operation);
    return TokenResponse.parse(response);
  }

  /** 코드 교환 · refresh 의 응답(id_token 을 보존하는 OIDC 파서) — {@link #token} 과 같은 판정. */
  static TokenResponse oidcToken(HTTPResponse response, String operation) throws ParseException {
    ErrorObject error = tokenError(response);
    if (error != null) return new TokenErrorResponse(error);
    requireJsonMediaType(response, operation, NOT_JSON);
    refuseNotJsonText(response);
    refuseOverCapIdToken(response, operation);
    return OIDCTokenResponseParser.parse(response);
  }

  /**
   * JSON 텍스트가 아닌 본문({@link CappedResponseSender#NOT_JSON_TEXT} — 맨 앞 BOM · 0x00 바이트)을 실은 200 {@code application/json} —
   * JSON 이 아닌 본문과 같은 거부다: 파서의 예외라 호출부가 그 레인의 코드 없는 「… request error」 로 바꾼다. 미디어 타입의 거부 뒤, 토큰을
   * 해석하는 무엇보다 앞이다. ⚠️ 수정 전에는 json-smart 가 값 뒤의 0x00 을 받아들여 그 본문의 토큰 · active=true 를 썼다(3058c486 실측 —
   * {@code RepeatedMemberNameTest} 의 nul 칸). 예외 메시지는 본문을 인용하지 않는다.
   */
  private static void refuseNotJsonText(HTTPResponse response) throws ParseException {
    if (notJsonText(response)) throw new ParseException("The response body is not JSON text");
  }

  private static boolean notJsonText(HTTPResponse response) {
    return response instanceof CappedResponseSender.Judged judged && judged.notJson();
  }

  /**
   * 묶음 s 계약 E1(등록부 exchange-id-token-preparsed) — 200 토큰 응답의 {@code id_token} 이 JSON 문자열이고 그 UTF-8 바이트가 받는
   * 토큰의 길이 상한({@link JwtValidator#JWT_MAX_BYTES} — 검증기와 같은 {@code >})을 넘으면 코드 없는 「&lt;operation&gt; failed:
   * {@value #ID_TOKEN_TOO_LARGE}」 다. 모든 그랜트 · 토큰 공급자에서, 기대 nonce 가 있든 없든 — 쓸 수 없는 본문 · error · Content-Type
   * 뒤, 토큰을 해석하는 무엇보다 앞이다. 본문은 Nimbus 가 읽을 그 문자열을 json-smart 로 읽을 뿐 id_token 을 base64 로 풀지 않는다.
   * 없거나 null 이거나 문자열이 아닌 id_token 은 이 규칙이 아니다(JSON 객체가 아닌 본문도 — 다음 파서가 거부한다). ⚠️ 수정 전에는
   * {@code OIDCTokenResponseParser} 가 코드 교환의 id_token 을 검증기의 상한보다 먼저 풀었고(X2 는 「request error」 였다),
   * client_credentials · refresh 는 상한을 넘는 id_token 을 실은 응답의 토큰을 돌려줬다(실측 — {@code IdTokenCapTest}).
   */
  private static void refuseOverCapIdToken(HTTPResponse response, String operation) {
    String text = response.getBody();
    if (text == null) return;
    try {
      if (JSONObjectUtils.parse(text).get("id_token") instanceof String idToken
          && idToken.getBytes(StandardCharsets.UTF_8).length > JwtValidator.JWT_MAX_BYTES) {
        throw new KeycloakAuthException(operation + " failed: " + ID_TOKEN_TOO_LARGE, null, null);
      }
    } catch (ParseException notAJsonObject) {
      // 다음 파서가 같은 본문을 거부한다 — 이 메시지는 본문을 인용할 수 있다(버린다)
    }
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
    // 쓸 수 없는 본문(CappedResponseSender.unusable — 묶음 r 계약)의 error 는 세지 않는다: 200 이면 오류 응답이 아니고(다음은 미디어 타입의
    // 거부다 — application/json 이면 송신이 이미 거부했다, JSON 텍스트가 아닌 본문만은 refuseNotJsonText), 그 밖의 상태면 코드가 없다(판정 ·
    // 계급은 상태가 정한다, 설명은 지금처럼 — JSON 텍스트가 아닌 본문은 설명도 없다)
    boolean usable = !(response instanceof CappedResponseSender.Judged judged) || judged.usable();
    if (status == HTTPResponse.SC_OK && !usable) return null;
    ErrorObject withoutBody = status == HTTPResponse.SC_OK ? null : new ErrorObject(null, null, status);
    String text = response.getBody(); // 빈 본문은 null 이다(CappedResponseSender.asNimbusReadsIt)
    // JSON 텍스트가 아닌 본문(맨 앞 BOM · 0x00)은 JSON 이 아닌 본문과 같다 — json-smart 가 값 뒤의 0x00 을 받아들여도 읽지 않는다
    if (text == null || notJsonText(response)) return withoutBody;
    try {
      var body = JSONObjectUtils.parse(text);
      if (status == HTTPResponse.SC_OK && !namesError(body)) return null;
      ErrorObject parsed = ErrorObject.parse(body);
      return new ErrorObject(usable ? parsed.getCode() : null, parsed.getDescription(), status, parsed.getURI(),
          parsed.getCustomParams());
    } catch (ParseException notAJsonObject) {
      return withoutBody;
    }
  }

  /** 200 토큰 · introspection 응답의 본문이 이름을 두 번 쓸 때 메시지의 끝(앞에 「token response 」 · 「introspection response 」). */
  static final String REPEATED_NAME = "names a member more than once";

  /**
   * JSON 텍스트의 어느 객체가 — 어느 깊이에서든, 배열 안도 — 같은 멤버 이름을 두 번 쓰는가. 이름은 JSON 이스케이프를 푼 뒤 비교한다(RFC
   * 7493 §2.3 — <code>"&#92;u0061ctive"</code> 는 {@code "active"} 다). 서로 다른 객체의 같은 이름은 반복이 아니다.
   *
   * <p>Nimbus 의 파서({@code JSONUtils.parseJSON} — json-smart, 같은 이름은 마지막 값을 쓴다)가 해석하는 텍스트만 판정한다 — 해석되지
   * 않으면 거짓이다(그 본문은 이 판정의 몫이 아니다 — 지금처럼 해석이 거부한다). 판정은 해석된 텍스트를 훑는 토크나이저다: 열린 객체의
   * 쌓임을 알고, 뒤에 (공백을 건너) {@code :} 가 오는 문자열이 이름이다 — 가장 안쪽의 열린 객체의 이름 집합에 넣는다(배열은 이름을 갖지
   * 않고, 배열 안의 객체는 제 집합을 연다). ⚠️ 맵으로 해석한 뒤 보지 않는다 — 맵은 이미 하나로 접혔다. 정규식도 아니다 — 문자열 안의
   * {@code "x":1,"x":2} 는 멤버가 아니다.
   *
   * <p>⚠️ 이스케이프를 품은 이름은 <b>json-smart 가</b> 푼다(그 이름을 홀로 해석한다) — RFC 8259 의 규칙으로 풀면 틀린다: json-smart 는
   * 모르는 이스케이프({@code \U} · {@code \z} 등)를 그 글자째 버리고 {@code \x} 뒤의 16진 둘을 받는다. 그래서 {@code "\Uab"} 와
   * {@code "ab"} 는 json-smart 에게 같은 이름이고 마지막 값이 이겼다(실측 json-smart 2.6.0 · Nimbus 11.39 — 표준 디코더로는 반복을
   * 못 본다). 어느 쪽이든 해석기가 읽는 이름으로 비교한다.
   */
  static boolean namesAMemberTwice(String text) {
    if (text == null) return false;
    try {
      JSONUtils.parseJSON(text);
      Deque<Set<String>> objects = new ArrayDeque<>();
      for (int i = 0; i < text.length(); i++) {
        char c = text.charAt(i);
        if (c == '{') {
          objects.push(new HashSet<>());
        } else if (c == '}') {
          objects.pop();
        } else if (c == '"') {
          int end = closingQuote(text, i + 1);
          if (colonAfter(text, end + 1) && !objects.element().add(name(text.substring(i + 1, end)))) return true;
          i = end;
        }
      }
      return false;
    } catch (ParseException notJson) {
      return false; // 그 메시지는 본문을 인용할 수 있다 — 버린다
    }
  }

  /** 여는 따옴표 뒤 {@code from} 에서 시작한 문자열의 닫는 따옴표 자리 — 역슬래시는 다음 한 글자와 함께 건너뛴다(해석된 텍스트다). */
  private static int closingQuote(String text, int from) {
    int i = from;
    while (text.charAt(i) != '"') i += text.charAt(i) == '\\' ? 2 : 1;
    return i;
  }

  /** {@code from} 부터 공백(json-smart 가 건너뛰는 0x20 이하)을 건너 {@code :} 가 오는가 — 해석된 텍스트에서 그런 문자열은 이름뿐이다. */
  private static boolean colonAfter(String text, int from) {
    int i = from;
    while (i < text.length() && text.charAt(i) <= ' ') i++;
    return i < text.length() && text.charAt(i) == ':';
  }

  /** 따옴표 안의 이름 그대로를 해석기가 읽는 이름으로 — 이스케이프가 없으면 그대로, 있으면 json-smart 가 그 문자열을 홀로 해석한 값. */
  private static String name(String raw) throws ParseException {
    return raw.indexOf('\\') < 0 ? raw : (String) JSONUtils.parseJSON('"' + raw + '"');
  }

  /** 오류 응답이 아닌 200 은 미디어 타입이 {@code application/json} 일 때만 읽는다({@link #isJsonMediaType}) — 아니면 코드 없는 인증 오류. */
  private static void requireJsonMediaType(HTTPResponse response, String operation, String notJson) {
    if (!isJsonMediaType(contentType(response))) {
      throw new KeycloakAuthException(operation + " failed: " + notJson, null, null);
    }
  }

  /**
   * 응답의 Content-Type 필드 값 — RFC 9110 §5.3 이 합친 그대로: 받은 순서의 모든 줄을 {@code ", "} 로 이은 것(이름의 대소문자는 가리지
   * 않는다 — {@code BoundedTransport.grouped}), 없으면 null. ⚠️ Nimbus 의 {@code getHeaderValue} 는 첫 줄만 돌려준다 — 그것으로 판정하던
   * 때는 {@code application/json} 뒤에 다른 줄을 단 200 을 썼다(묶음 t 계약 C1, main f8b514c6 실측 — {@code RepeatedMemberNameTest}).
   */
  static String contentType(HTTPResponse response) {
    List<String> lines = response.getHeaderValues("Content-Type");
    return lines == null || lines.isEmpty() ? null : String.join(", ", lines);
  }

  /**
   * Content-Type 값의 미디어 타입(첫 {@code ;} 앞, 앞뒤 SP · HTAB 를 뺀 것)이 ASCII 대소문자를 무시해 정확히 {@code application/json}
   * 인가 — 헤더가 없으면(null) 아니다. ⚠️ {@code equalsIgnoreCase} · {@code strip} 을 쓰지 않는다 — 유니코드 접기는 {@code ı}(U+0131) ·
   * {@code ſ}(U+017F)를 {@code i} · {@code s} 로 맞추고, {@code strip} 은 VT 같은 다른 공백도 뺀다(세 레인이 같은 판정이어야 한다).
   * 값에 쉼표가 하나라도 있으면(따옴표 안이어도 — 따옴표를 읽지 않는다) 아니다: 그 값은 둘 이상의 줄을 이은 것이거나 한 줄에 둘을 적은
   * 것이다(묶음 t 계약 C1 — 그 전에는 첫 {@code ;} 앞만 보아 {@code application/json; charset=utf-8, text/plain} 을 받았다).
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
    refuseNotJsonText(response);
    return TokenIntrospectionResponse.parse(response);
  }
}
