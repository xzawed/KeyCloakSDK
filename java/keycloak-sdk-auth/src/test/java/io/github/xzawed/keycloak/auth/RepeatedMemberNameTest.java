package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 토큰 · introspection 응답의 JSON 객체가 — 어느 깊이에서든(배열 안도) — 멤버 이름을 두 번 쓰면 그 본문은 <b>쓸 수 없다</b>(RFC 7493
 * §2.3 — 이름은 JSON 이스케이프를 푼 뒤 비교한다, <code>"&#92;u0061ctive"</code> 는 {@code "active"} 다). 묶음 r 계약:
 *
 * <ul>
 *   <li>R1 200 · {@code application/json}: 코드 없는 인증 오류, 메시지는 「&lt;token|introspection&gt; response names a member more
 *       than once」 로 끝나고 본문의 이름 · 값은 어디에도 싣지 않는다 — 토큰도 {@code active} 도 쓰지 않는다. 판정 순서는 UTF-8 →
 *       짝 없는 서로게이트 → 이름 반복.
 *   <li>R2 그 밖의 상태: 쓸 수 없는 본문(이름 반복 · UTF-8 아님 · 짝 없는 서로게이트)은 코드를 싣지 않는다 — 판정과 계급은 상태가 정한다.
 *   <li>R3 200 의 순서: 쓸 수 있는 본문의 {@code error} → 미디어 타입({@code application/json} 이 아니면 본문이 무엇이든 그 거부) →
 *       위의 판정 → 해석.
 * </ul>
 *
 * <p>같은 이름이 서로 다른 객체에 있는 것은 반복이 아니다(대조군). 경로: P1 {@code clientCredentialsToken} · P2
 * {@link ClientCredentialsTokenProvider} · P3 {@code refresh} · P4 {@code exchangeCode} · P5 {@code introspect}. 수정 전(main aa0a5339)
 * 실측: 200 의 이름 반복은 Nimbus(json-smart)가 마지막 값을 써 받아들였고, 그 400 은 마지막 {@code error} 를 코드로 실었다.
 */
class RepeatedMemberNameTest {
  private static final String PLANTED = "zq9name";
  private static final String PLANTED_VALUE = "zq9value";
  private static final String TOKF = "\"access_token\":\"AT-ok\",\"token_type\":\"Bearer\",\"expires_in\":300";
  private static final String ACT = "\"active\":true,\"sub\":\"u1\"";
  private static final String VERIFIER = "ocelotverifier".repeat(3) + "xx";

  /**
   * 기대 — OK 는 성공(토큰 AT-ok · active=true), CODE 는 그 코드의 인증 오류, NOT_JSON_BODY 는 그 경로가 JSON 이 아닌 200
   * {@code application/json} 본문에 내는 것과 같은 메시지의 코드 없는 인증 오류({@link #NOT_JSON_REFERENCE}), 나머지는 코드 없는 인증
   * 오류와 그 메시지의 끝.
   */
  private enum Want { OK, REPEATED, CONTENT_TYPE, NOT_UTF8, SURROGATE, NO_CODE, CODE, NOT_JSON_BODY }

  /** 칸 하나 — 토큰 레인과 introspection 레인의 본문(바이트 그대로 — 직렬화기를 지나지 않는다). */
  private record Cell(String id, int status, String type, byte[] token, byte[] intro, Want want, String code) {}

  private static byte[] bytes(Object... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (Object p : parts) out.writeBytes(p instanceof byte[] b ? b : String.valueOf(p).getBytes(StandardCharsets.UTF_8));
    return out.toByteArray();
  }

  private static final byte[] NOT_UTF8 = {(byte) 0xC3, 0x28};

  /** 토큰 필드 · introspection 필드 뒤에 같은 꼬리를 붙인 200 칸. */
  private static Cell tail(String id, String type, Want want, Object... tail) {
    return new Cell(id, 200, type, bytes("{", TOKF, bytes(tail), "}"), bytes("{", ACT, bytes(tail), "}"), want, null);
  }

  private static Cell same(String id, int status, String type, Want want, String code, Object... body) {
    byte[] b = bytes(body);
    return new Cell(id, status, type, b, b, want, code);
  }

  private static final String JSON = "application/json";

  /** R1 — 200 · application/json 의 이름 반복. */
  private static final List<Cell> REPEATED_AT_200 = List.of(
      tail("top", JSON, Want.REPEATED, ",\"" + PLANTED + "\":\"" + PLANTED_VALUE + "\",\"" + PLANTED + "\":\"" + PLANTED_VALUE + "\""),
      new Cell("r2", 200, JSON, bytes("{\"access_token\":\"JA\",\"token_type\":\"Bearer\",\"expires_in\":300,\"access_token\":\"AT-ok\"}"),
          bytes("{\"active\":false,\"sub\":\"u1\",\"active\":true}"), Want.REPEATED, null),
      tail("r1", JSON, Want.REPEATED, ",\"error\":\"invalid_grant\",\"error\":\"\""),
      tail("w3", JSON, Want.REPEATED, ",\"error\":\"\",\"error\":\"invalid_grant\""),
      tail("nested", JSON, Want.REPEATED, ",\"o\":{\"" + PLANTED + "\":1,\"" + PLANTED + "\":2}"),
      tail("array", JSON, Want.REPEATED, ",\"q\":[{\"a\":1},{\"" + PLANTED + "\":1,\"" + PLANTED + "\":2}]"),
      tail("deep", JSON, Want.REPEATED, ",\"q\":[[{\"o\":{\"" + PLANTED + "\":[],\"" + PLANTED + "\":{}}}]]"),
      new Cell("w2", 200, JSON,
          bytes("{\"access_token\":\"JA\",\"token_type\":\"Bearer\",\"expires_in\":300,\"\\u0061ccess_token\":\"AT-ok\"}"),
          bytes("{\"active\":false,\"sub\":\"u1\",\"\\u0061ctive\":true}"), Want.REPEATED, null),
      tail("escaped-error", JSON, Want.REPEATED, ",\"\\u0065rror\":\"invalid_grant\",\"error\":\"\""),
      tail("both-escaped", JSON, Want.REPEATED, ",\"\\u007aq9name\":1,\"zq9n\\u0061me\":2"),
      tail("escaped-quote", JSON, Want.REPEATED, ",\"a\\\"b\":1,\"a\\u0022b\":2"),
      // json-smart 의 이스케이프 — 모르는 이스케이프(\U)는 그 글자째 버리고 \x 뒤의 16진 둘을 받는다: 해석기에게 같은 이름이다
      tail("smart-dropped-escape", JSON, Want.REPEATED, ",\"\\U" + PLANTED + "\":1,\"" + PLANTED + "\":2"),
      tail("smart-hex-escape", JSON, Want.REPEATED, ",\"\\x7aq9name\":1,\"" + PLANTED + "\":2"));

  /** 대조군 — 서로 다른 객체의 같은 이름 · 이스케이프를 풀어도 다른 이름 · 문자열 안의 중복은 반복이 아니다(지금도 성공). */
  private static final List<Cell> CONTROLS = List.of(
      tail("y4", JSON, Want.OK, ",\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]"),
      tail("a-in-a", JSON, Want.OK, ",\"a\":{\"a\":1}"),
      tail("distinct-escapes", JSON, Want.OK, ",\"\\u0061\":1,\"A\":2,\"a\\\\\":3,\"a\\/\":4"),
      tail("in-a-string", JSON, Want.OK, ",\"s\":\"{\\\"x\\\":1,\\\"x\\\":2}\",\"t\":\"x\""),
      tail("name-as-value", JSON, Want.OK, ",\"k\":\"" + PLANTED + "\",\"" + PLANTED + "\":\"k\""));

  /** R2 — 오류 상태의 쓸 수 없는 본문은 코드를 싣지 않는다. 마지막 칸은 대조군(쓸 수 있는 본문은 지금처럼 싣는다). */
  private static final List<Cell> ERROR_STATUS = List.of(
      same("r5", 400, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
      same("y3", 400, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"" + PLANTED + "\":1,\"" + PLANTED + "\":2}"),
      same("r3", 400, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"error_description\":\"", NOT_UTF8, "\"}"),
      same("x1", 400, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"error_description\":\"\\ud800\"}"),
      same("escaped-error-400", 400, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"\\u0065rror\":\"invalid_client\"}"),
      same("nested-400", 400, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"o\":[{\"" + PLANTED + "\":1,\"" + PLANTED + "\":2}]}"),
      same("r5-201", 201, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
      same("r5-503-text", 503, "text/plain", Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
      same("y4-400", 400, JSON, Want.CODE, "invalid_grant", "{\"error\":\"invalid_grant\",\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]}"));

  /** R1 의 순서 — 두 판정에 걸리는 본문은 앞의 것의 거부다(지금도 그렇다 — 대조군). */
  private static final List<Cell> FAMILY_ORDER = List.of(
      tail("utf8-and-repeated", JSON, Want.NOT_UTF8, ",\"" + PLANTED + "\":\"", NOT_UTF8, "\",\"" + PLANTED + "\":1"),
      tail("surrogate-and-repeated", JSON, Want.SURROGATE, ",\"" + PLANTED + "\":\"\\udc00\",\"" + PLANTED + "\":1"));

  /** R3 — 200 의 미디어 타입이 application/json 이 아니면 본문이 무엇이든 그 거부다. 쓸 수 있는 본문의 error 는 그보다 앞선다. */
  private static final List<Cell> CONTENT_TYPE_FIRST = List.of(
      tail("y1", "text/plain", Want.CONTENT_TYPE, ",\"x\":\"", NOT_UTF8, "\""),
      tail("y2", "text/plain", Want.CONTENT_TYPE, ",\"o\":{\"a\":1,\"a\":2}"),
      tail("surrogate-text", "text/plain", Want.CONTENT_TYPE, ",\"x\":\"\\ud800\""),
      same("repeated-error-text", 200, "text/plain", Want.CONTENT_TYPE, null,
          "{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
      same("repeated-error-no-type", 200, null, Want.CONTENT_TYPE, null,
          "{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
      same("r7", 200, "text/plain", Want.CONTENT_TYPE, null, "not json"),
      same("d1", 200, "text/plain", Want.CODE, "invalid_grant", "{\"error\":\"invalid_grant\"}"));

  /** UTF-8 BOM(EF BB BF) — 숫자로 짓는다. */
  private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

  /** 그 경로가 JSON 이 아닌 200 application/json 본문에 내는 오류 — NOT_JSON_BODY 칸의 기준(경로마다 한 번 돈다). */
  private static final Cell NOT_JSON_REFERENCE = same("not-json-reference", 200, JSON, Want.NO_CODE, null, "not json");

  /**
   * 묶음 s N1–N4 — 맨 앞 세 바이트가 UTF-8 BOM 인 본문은 쓸 수 없다(순서: UTF-8 아님 → 맨 앞 BOM → 짝 없는 서로게이트 → 이름 반복).
   * 200 · application/json 은 JSON 이 아닌 본문과 같은 거부(N2 — 그 뒤가 이름을 두 번 쓰거나 error 를 실어도), 그 밖의 상태는 코드가
   * 없고(N3), 다른 미디어 타입의 200 은 Content-Type 의 거부다(N4). 맨 앞이 아닌 BOM 은 세지 않는다(대조군).
   */
  private static final List<Cell> LEADING_BOM = List.of(
      new Cell("L1 leading_bom usable body", 200, JSON, bytes(BOM, "{", TOKF, "}"), bytes(BOM, "{", ACT, "}"),
          Want.NOT_JSON_BODY, null),
      tailAfterBom("L2 leading_bom repeated name", JSON, Want.NOT_JSON_BODY,
          ",\"" + PLANTED + "\":\"" + PLANTED_VALUE + "\",\"" + PLANTED + "\":1"),
      same("L2e leading_bom error", 200, JSON, Want.NOT_JSON_BODY, null, BOM, "{\"error\":\"invalid_grant\"}"),
      same("L3 leading_bom 400", 400, JSON, Want.NO_CODE, null, BOM, "{\"error\":\"invalid_grant\"}"),
      same("L3b leading_bom 201", 201, JSON, Want.NO_CODE, null, BOM, "{\"error\":\"invalid_grant\"}"),
      same("L4 leading_bom text/plain", 200, "text/plain", Want.CONTENT_TYPE, null, BOM, "{\"error\":\"invalid_grant\"}"),
      same("L4b leading_bom no Content-Type", 200, null, Want.CONTENT_TYPE, null, BOM, "{\"error\":\"invalid_grant\"}"),
      tailAfterBom("L5 leading_bom then not UTF-8", JSON, Want.NOT_UTF8, ",\"x\":\"", NOT_UTF8, "\""),
      tail("leading_bom inside a string (control)", JSON, Want.OK, ",\"x\":\"", BOM, "\""));

  private static final String ERROR_BODY = "{\"error\":\"invalid_grant\"}";

  /** BOM 없는 UTF-16 으로 쓴 200 칸 — 토큰 레인은 {@code {TOKF}}, introspection 레인은 {@code {ACT}}. */
  private static Cell utf16(String id, java.nio.charset.Charset cs) {
    return new Cell(id, 200, JSON, ("{" + TOKF + "}").getBytes(cs), ("{" + ACT + "}").getBytes(cs), Want.NOT_JSON_BODY, null);
  }

  /**
   * BOM 없는 UTF-16(LE · BE) · U+0000 — 토큰 · introspection 응답은 UTF-8 글로 읽고 인코딩을 짐작하지 않는다: U+0000 을 품은 본문은
   * JSON 이 아니다. 오류 상태는 코드가 없고, 200 application/json 은 JSON 이 아닌 본문의 거부, 다른 미디어 타입의 200 은 Content-Type 의
   * 거부다. 첫 칸은 대조군(같은 오류의 UTF-8). auth 레인은 수정 전(main 1b6ac8b8)에도 이렇다 — 고정이다(admin 자기 부여는
   * {@code AdminGrantRepeatedMemberNameTest} 의 같은 칸).
   */
  private static final List<Cell> UTF16 = List.of(
      same("utf16 control: the same error in UTF-8 at 400", 400, JSON, Want.CODE, "invalid_grant", ERROR_BODY),
      same("utf16le 400", 400, JSON, Want.NO_CODE, null, ERROR_BODY.getBytes(StandardCharsets.UTF_16LE)),
      same("utf16be 400", 400, JSON, Want.NO_CODE, null, ERROR_BODY.getBytes(StandardCharsets.UTF_16BE)),
      same("utf16le 201", 201, JSON, Want.NO_CODE, null, ERROR_BODY.getBytes(StandardCharsets.UTF_16LE)),
      same("utf16be 201", 201, JSON, Want.NO_CODE, null, ERROR_BODY.getBytes(StandardCharsets.UTF_16BE)),
      same("utf16 U+0000 inside a later string at 400", 400, JSON, Want.NO_CODE, null,
          "{\"error\":\"invalid_grant\",\"error_description\":\"a", new byte[] {0}, "b\"}"),
      same("utf16le 200 error", 200, JSON, Want.NOT_JSON_BODY, null, ERROR_BODY.getBytes(StandardCharsets.UTF_16LE)),
      same("utf16be 200 error", 200, JSON, Want.NOT_JSON_BODY, null, ERROR_BODY.getBytes(StandardCharsets.UTF_16BE)),
      utf16("utf16le 200 usable body", StandardCharsets.UTF_16LE),
      utf16("utf16be 200 usable body", StandardCharsets.UTF_16BE),
      same("utf16le 200 text/plain error", 200, "text/plain", Want.CONTENT_TYPE, null,
          ERROR_BODY.getBytes(StandardCharsets.UTF_16LE)));

  /** {@link #tail} 의 본문 앞에 BOM 을 단 200 칸. */
  private static Cell tailAfterBom(String id, String type, Want want, Object... tail) {
    return new Cell(id, 200, type, bytes(BOM, "{", TOKF, bytes(tail), "}"), bytes(BOM, "{", ACT, bytes(tail), "}"), want, null);
  }

  /** 0x00 바이트 하나 — 숫자로 짓는다. */
  private static final byte[] NUL = {0};

  /** JSON 의 역슬래시-u 이스케이프 — 역슬래시는 글자 번호(92)로 짓는다. */
  private static String jsonEscape(String hex4) {
    return (char) 92 + "u" + hex4;
  }

  /** 쓸 수 있는 본문({@code {TOKF}} · {@code {ACT}}) 뒤에 {@code after} 를 붙인 칸. */
  private static Cell after(String id, String type, Want want, Object... after) {
    return new Cell(id, 200, type, bytes("{", TOKF, "}", bytes(after)), bytes("{", ACT, "}", bytes(after)), want, null);
  }

  /**
   * 0x00 바이트 — 토큰 · introspection 본문의 어디에든(값 뒤 · 멤버 사이 · 문자열 안에 날것으로) 0x00 이 있으면 JSON 이 아니다(RFC 8259 —
   * 문자열 안의 U+0000 은 이스케이프로만 쓴다). 200 application/json 은 JSON 이 아닌 본문과 같은 거부(아무것도 쓰지 않는다), 그 밖의
   * 상태는 코드가 없고(판정은 상태가 한다), 다른 미디어 타입의 200 은 Content-Type 의 거부다. 순서: UTF-8 아님 → 맨 앞 BOM → 0x00 → 짝
   * 없는 서로게이트 → 이름 반복. 이스케이프로 쓴 U+0000 은 JSON 이다(대조군). 수정 전(3058c486)에는 값 뒤의 0x00 을 json-smart 가
   * 받아들여 토큰 · active=true 를 썼고 그 400 은 코드를 실었다.
   */
  private static final List<Cell> NUL_CELLS = List.of(
      after("nul at the end 200", JSON, Want.NOT_JSON_BODY, NUL),
      tail("nul between members 200", JSON, Want.NOT_JSON_BODY, ",", NUL, "\"x\":1"),
      tail("nul inside a string value 200", JSON, Want.NOT_JSON_BODY, ",\"x\":\"a", NUL, "b\""),
      same("nul at the end 200 error", 200, JSON, Want.NOT_JSON_BODY, null, ERROR_BODY, NUL),
      same("nul at the end 400", 400, JSON, Want.NO_CODE, null, ERROR_BODY, NUL),
      same("nul at the end 400 description not read", 400, JSON, Want.NO_CODE, null,
          "{\"error\":\"invalid_grant\",\"error_description\":\"" + PLANTED_VALUE + "\"}", NUL),
      same("nul between members 400", 400, JSON, Want.NO_CODE, null,
          "{\"error\":\"invalid_grant\",", NUL, "\"error_description\":\"d\"}"),
      same("nul inside a string value 400", 400, JSON, Want.NO_CODE, null,
          "{\"error\":\"invalid_grant\",\"error_description\":\"a", NUL, "b\"}"),
      same("nul at the end 201", 201, JSON, Want.NO_CODE, null, ERROR_BODY, NUL),
      same("nul at the end 200 text/plain error", 200, "text/plain", Want.CONTENT_TYPE, null, ERROR_BODY, NUL),
      after("nul at the end 200 no Content-Type", null, Want.CONTENT_TYPE, NUL),
      tail("nul before an unpaired surrogate", JSON, Want.NOT_JSON_BODY, ",\"x\":\"" + jsonEscape("dc00") + "\",", NUL, "\"y\":1"),
      tail("nul before a repeated name", JSON, Want.NOT_JSON_BODY,
          ",\"" + PLANTED + "\":\"" + PLANTED_VALUE + "\",", NUL, "\"" + PLANTED + "\":1"),
      tail("nul after not UTF-8", JSON, Want.NOT_UTF8, ",\"x\":\"", NOT_UTF8, "\",", NUL, "\"y\":1"),
      tailAfterBom("nul family order: leading BOM before an unpaired surrogate", JSON, Want.NOT_JSON_BODY,
          ",\"x\":\"" + jsonEscape("dc00") + "\""),
      tail("nul escaped inside a string value 200 (control)", JSON, Want.OK, ",\"x\":\"a" + jsonEscape("0000") + "b\""),
      same("nul escaped inside a string value 400 (control)", 400, JSON, Want.CODE, "invalid_grant",
          "{\"error\":\"invalid_grant\",\"error_description\":\"a" + jsonEscape("0000") + "b\"}"),
      // 묶음 t N — BOM 없는 UTF-16 도 0x00 을 품은 본문이다: nonce 가 있는 코드 교환까지 모든 표면에서(utf16 표는 nonce 경로를 돌지 않는다)
      utf16("nul_byte utf16le 200 usable body", StandardCharsets.UTF_16LE),
      utf16("nul_byte utf16be 200 usable body", StandardCharsets.UTF_16BE),
      same("nul_byte utf16le 400", 400, JSON, Want.NO_CODE, null, ERROR_BODY.getBytes(StandardCharsets.UTF_16LE)),
      same("nul_byte utf16be 400", 400, JSON, Want.NO_CODE, null, ERROR_BODY.getBytes(StandardCharsets.UTF_16BE)));

  private static final String TEXT = "text/plain";

  /** Content-Type 머리 줄 여럿 — {@link RawIdp} 가 한 줄씩 쓴다. */
  private static String lines(String... values) {
    return String.join("\n", values);
  }

  /**
   * 묶음 t 계약 C1(등록부 content-type-duplicate-divergent) — 판정이 보는 값은 RFC 9110 §5.3 이 합친 Content-Type 이다: 받은 순서의 모든
   * 줄을 {@code ", "} 로 이은 것(머리 이름의 대소문자는 가리지 않는다). 그 값에 쉼표가 하나라도 있으면(따옴표 안이어도) 200 은
   * application/json 이 아니다 — 「… Content-Type is not application/json」, 코드 없음, 토큰 · active 를 쓰지 않는다. 쓸 수 있는 본문의
   * error 는 여전히 어느 Content-Type 에서든 센다(R3 의 순서 그대로). 대조군(한 줄 · charset · 대소문자 · 앞뒤 공백)은 지금처럼 성공한다.
   * 수정 전(main f8b514c6) 실측: D1 · D2 · D4 · D7 · D8 · D9 는 첫 줄만 읽어 성공했다.
   */
  private static final List<Cell> DUPLICATE_CONTENT_TYPE = List.of(
      tail("D1 duplicate_content_type json + json", lines(JSON, JSON), Want.CONTENT_TYPE),
      tail("D2 duplicate_content_type json + text/plain", lines(JSON, TEXT), Want.CONTENT_TYPE),
      tail("D3 duplicate_content_type text/plain + json", lines(TEXT, JSON), Want.CONTENT_TYPE),
      tail("D4 duplicate_content_type json + json;charset", lines(JSON, JSON + "; charset=utf-8"), Want.CONTENT_TYPE),
      tail("D6 duplicate_content_type one line json, text/plain", JSON + ", " + TEXT, Want.CONTENT_TYPE),
      tail("D7 duplicate_content_type json;charset + text/plain", lines(JSON + "; charset=utf-8", TEXT), Want.CONTENT_TYPE),
      tail("D8 duplicate_content_type one line json;charset, text/plain", JSON + "; charset=utf-8, " + TEXT, Want.CONTENT_TYPE),
      tail("D9 duplicate_content_type one line json; x=\"a,b\"", JSON + "; x=\"a,b\"", Want.CONTENT_TYPE),
      tail("D2c duplicate_content_type names differ in case: json + text/plain",
          lines("Content-Type: " + JSON, "content-type: " + TEXT), Want.CONTENT_TYPE),
      tail("D3c duplicate_content_type names differ in case: text/plain + json",
          lines("content-type: " + TEXT, "Content-Type: " + JSON), Want.CONTENT_TYPE),
      tail("D1u duplicate_content_type json + json, body not UTF-8", lines(JSON, JSON), Want.CONTENT_TYPE,
          ",\"x\":\"", NOT_UTF8, "\""),
      same("D2e duplicate_content_type json + text/plain 200 error", 200, lines(JSON, TEXT), Want.CODE, "invalid_grant",
          ERROR_BODY),
      same("D3e duplicate_content_type text/plain + json 400 error", 400, lines(TEXT, JSON), Want.CODE, "invalid_grant",
          ERROR_BODY),
      tail("duplicate_content_type control: application/json", JSON, Want.OK),
      tail("duplicate_content_type control: application/json; charset=utf-8", JSON + "; charset=utf-8", Want.OK),
      tail("duplicate_content_type control: Application/JSON", "Application/JSON", Want.OK),
      tail("duplicate_content_type control: SP application/json SP", " " + JSON + " ", Want.OK));

  private interface Call {
    Object run(AuthClient auth);
  }

  private static final Map<String, Call> PATHS = new LinkedHashMap<>();

  /** nonce 가 있는 코드 교환 — 쓸 수 있는 본문은 해석된 뒤 nonce 검증에서 거부된다({@link #MISSING_ID_TOKEN}). */
  private static final String WITH_NONCE = "P4n exchangeCode with a nonce";

  private static final String MISSING_ID_TOKEN = "Authorization code exchange failed: missing id_token for nonce validation";

  /** {@link #PATHS} 와 {@link #WITH_NONCE} — 0x00 칸은 모든 표면에서 돈다. */
  private static final Map<String, Call> NUL_PATHS = new LinkedHashMap<>();

  static {
    PATHS.put("P1 clientCredentialsToken", auth -> auth.clientCredentialsToken().getAccessToken());
    PATHS.put("P2 ClientCredentialsTokenProvider",
        auth -> new ClientCredentialsTokenProvider(auth, Clock.systemUTC(), Duration.ofSeconds(30)).getAccessToken());
    PATHS.put("P3 refresh", auth -> auth.refresh("rt-value").getAccessToken());
    PATHS.put("P4 exchangeCode",
        auth -> auth.exchangeCode("code-value", URI.create("https://app.example/cb"), VERIFIER).getAccessToken());
    PATHS.put("P5 introspect", auth -> auth.introspect("tok").isActive());
    NUL_PATHS.putAll(PATHS);
    NUL_PATHS.put(WITH_NONCE,
        auth -> auth.exchangeCode("code-value", URI.create("https://app.example/cb"), VERIFIER, "n-123").getAccessToken());
  }

  private HttpServer server;
  private ExecutorService handlers;
  private volatile Cell reply;
  /** 있으면 칸을 이것이 낸다({@link #DUPLICATE_CONTENT_TYPE}) — {@link #server} 대신. */
  private RawIdp raw;

  @BeforeEach void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    handlers = Executors.newCachedThreadPool();
    server.setExecutor(handlers);
    server.createContext("/", this::handle);
    server.start();
  }

  @AfterEach void stop() throws IOException {
    server.stop(0);
    handlers.shutdownNow();
    if (raw != null) raw.close();
  }

  /**
   * 머리 줄을 받은 그대로 쓰는 IdP — {@link HttpServer} 는 머리 이름을 고쳐 쓴다(「Content-type」 — 대소문자만 다른 두 이름을 지을 수
   * 없다). {@code type} 의 줄마다 한 머리 줄이다: {@code :} 가 있으면 그 줄 그대로, 없으면 {@code Content-Type: } 뒤의 값이다. 요청마다
   * 연결 하나({@code Connection: close}).
   */
  private static final class RawIdp implements AutoCloseable {
    private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    private volatile Cell reply;

    RawIdp() throws IOException {
      Thread loop = new Thread(this::serve, "raw-idp");
      loop.setDaemon(true);
      loop.start();
    }

    int port() {
      return socket.getLocalPort();
    }

    private void serve() {
      while (!socket.isClosed()) {
        try (Socket s = socket.accept()) {
          String path = readRequest(s.getInputStream());
          Cell r = reply;
          byte[] body = path.endsWith("/introspect") ? r.intro() : r.token();
          StringBuilder head = new StringBuilder("HTTP/1.1 ").append(r.status()).append(" R\r\n");
          if (r.type() != null) {
            for (String line : r.type().split("\n")) head.append(line.indexOf(':') >= 0 ? line : "Content-Type: " + line).append("\r\n");
          }
          head.append("Content-Length: ").append(body.length).append("\r\nConnection: close\r\n\r\n");
          OutputStream out = s.getOutputStream();
          out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
          out.write(body);
          out.flush();
        } catch (IOException closed) {
          // 닫혔다 — 고리가 끝난다
        }
      }
    }

    /** 요청 머리를 끝까지 읽고 Content-Length 만큼 본문을 버린다 — 요청 줄의 경로를 돌려준다. */
    private static String readRequest(InputStream in) throws IOException {
      ByteArrayOutputStream head = new ByteArrayOutputStream();
      int matched = 0;
      while (matched < 4) {
        int b = in.read();
        if (b < 0) throw new IOException("request head cut");
        head.write(b);
        matched = b == (matched % 2 == 0 ? '\r' : '\n') ? matched + 1 : b == '\r' ? 1 : 0;
      }
      String[] lines = head.toString(StandardCharsets.ISO_8859_1).split("\r\n");
      for (String line : lines) {
        if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) in.readNBytes(Integer.parseInt(line.substring(15).trim()));
      }
      return lines[0].split(" ")[1];
    }

    @Override public void close() throws IOException {
      socket.close();
    }
  }

  private void handle(HttpExchange ex) throws IOException {
    ex.getRequestBody().readAllBytes();
    Cell r = reply;
    byte[] body = ex.getRequestURI().getPath().endsWith("/introspect") ? r.intro() : r.token();
    if (r.type() != null) ex.getResponseHeaders().add("Content-Type", r.type());
    ex.sendResponseHeaders(r.status(), body.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(body);
    }
  }

  private AuthClient auth() {
    int port = raw != null ? raw.port() : server.getAddress().getPort();
    KeycloakConfig c = KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + port)
        .realm("r").clientId("app").clientSecret("zebrasecretjk".toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).build();
    return new AuthClient(c, OidcMetadata.forRealm(c));
  }

  /** 오류가 닿는 모든 표현 — 스택 트레이스(원인 사슬), 사슬의 toString, 사슬의 인스턴스 필드 값. */
  private static List<String> renderings(Throwable e) {
    List<String> out = new ArrayList<>();
    StringWriter trace = new StringWriter();
    e.printStackTrace(new PrintWriter(trace));
    out.add(trace.toString());
    for (Throwable x = e; x != null; x = x.getCause()) {
      out.add(String.valueOf(x));
      for (Class<?> c = x.getClass(); c != null && !c.getName().startsWith("java."); c = c.getSuperclass()) {
        for (Field f : c.getDeclaredFields()) {
          if (Modifier.isStatic(f.getModifiers())) continue;
          try {
            f.setAccessible(true);
            out.add(String.valueOf(f.get(x)));
          } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 닿지 않는 필드는 로거도 닿지 않는다
          }
        }
      }
    }
    return out;
  }

  private static String suffix(String path, Want want) {
    String kind = path.startsWith("P5") ? "introspection" : "token";
    return switch (want) {
      case REPEATED -> kind + " response names a member more than once";
      case CONTENT_TYPE -> kind + " response Content-Type is not application/json";
      case NOT_UTF8 -> kind + " response is not valid UTF-8";
      case SURROGATE -> kind + " response holds an unpaired surrogate escape";
      default -> null;
    };
  }

  /** 경로 × 칸 하나의 판정 — 맞으면 null, 아니면 무엇이 틀렸는지. {@code notJson} 은 그 경로의 {@link #NOT_JSON_REFERENCE} 메시지다. */
  private static String verdict(String path, Cell cell, Object result, RuntimeException thrown, String notJson) {
    if (cell.want() == Want.OK && path.equals(WITH_NONCE)) {
      return thrown instanceof KeycloakAuthException e && MISSING_ID_TOKEN.equals(e.getMessage()) ? null
          : "해석된 뒤 「" + MISSING_ID_TOKEN + "」 여야 한다 — " + result + " · " + thrown;
    }
    if (cell.want() == Want.OK) {
      Object ok = path.startsWith("P5") ? Boolean.TRUE : "AT-ok";
      return ok.equals(result) && thrown == null ? null : "성공(" + ok + ")이어야 한다 — " + result + " · " + thrown;
    }
    if (!(thrown instanceof KeycloakAuthException e)) return "KeycloakAuthException 이어야 한다 — " + thrown + " · 결과 " + result;
    if (!Objects.equals(cell.code(), e.getError())) return "코드 " + e.getError() + " ≠ " + cell.code() + " (" + e.getMessage() + ")";
    if (cell.want() == Want.NOT_JSON_BODY && (notJson == null || !notJson.equals(e.getMessage()))) {
      return "JSON 이 아닌 본문과 같은 메시지 「" + notJson + "」 여야 한다 — " + e.getMessage();
    }
    String suffix = suffix(path, cell.want());
    if (suffix != null && (e.getMessage() == null || !e.getMessage().endsWith(suffix))) {
      return "메시지가 「" + suffix + "」 로 끝나야 한다 — " + e.getMessage();
    }
    for (String text : renderings(e)) {
      if (text.contains(PLANTED) || text.contains(PLANTED_VALUE)) return "본문의 이름 · 값이 오류의 표현에 찍혔다 — " + text;
    }
    return null;
  }

  /** 칸 하나를 한 경로로 — 결과 값, 아니면 던진 예외. */
  private Object run(Call call, Cell cell) {
    reply = cell;
    if (raw != null) raw.reply = cell;
    try {
      return call.run(auth());
    } catch (RuntimeException e) {
      return e;
    }
  }

  private void assertCells(String label, List<Cell> cells) {
    assertCells(label, cells, PATHS);
  }

  private void assertCells(String label, List<Cell> cells, Map<String, Call> paths) {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Map.Entry<String, Call> path : paths.entrySet()) {
      String notJson = run(path.getValue(), NOT_JSON_REFERENCE) instanceof KeycloakAuthException e ? e.getMessage() : null;
      for (Cell cell : cells) {
        Object result = null;
        RuntimeException thrown = null;
        Object outcome = run(path.getValue(), cell);
        if (outcome instanceof RuntimeException e) {
          thrown = e;
        } else {
          result = outcome;
        }
        String bad = verdict(path.getKey(), cell, result, thrown, notJson);
        table.add(path.getKey() + " " + cell.id() + (bad == null ? " ok" : " WRONG — " + bad));
        if (bad != null) wrong.add(path.getKey() + " " + cell.id() + ": " + bad);
      }
    }
    System.out.println("[RepeatedMemberNameTest " + label + "]\n  " + String.join("\n  ", table));
    assertTrue(wrong.isEmpty(), () -> wrong.size() + " cells wrong:\n" + String.join("\n", wrong));
  }

  @Test void aRepeatedMemberNameAt200IsRefusedWithoutACodeAndNeverQuoted() {
    assertCells("R1", REPEATED_AT_200);
  }

  /** 대조군 — 수정 전에도 성공한다(이름 반복 판정이 그것을 거부하지 않는다는 고정). */
  @Test void theSameNameInDifferentObjectsIsNotARepeatedMemberName() {
    assertCells("controls", CONTROLS);
  }

  @Test void anErrorStatusWhoseBodyCannotBeUsedCarriesNoCode() {
    assertCells("R2", ERROR_STATUS);
  }

  /** 대조군 — 수정 전에도 앞의 판정이 이긴다(순서의 고정: UTF-8 → 짝 없는 서로게이트 → 이름 반복). */
  @Test void aBodyFailingTwoChecksGetsTheFirstOnesRefusal() {
    assertCells("order", FAMILY_ORDER);
  }

  @Test void theContentTypeIsJudgedBeforeTheBodyThatCannotBeUsed() {
    assertCells("R3", CONTENT_TYPE_FIRST);
  }

  /** BOM 없는 UTF-16 · U+0000 을 품은 본문은 JSON 이 아니다 — 코드가 없다. */
  @Test void aUtf16BodyIsNotJsonAndCarriesNoCode() {
    assertCells("utf16", UTF16);
  }

  /** 0x00 바이트를 품은 본문은 JSON 이 아니다 — 모든 그랜트 · 토큰 공급자 · nonce 가 있든 없든 코드 교환 · introspection. */
  @Test void aNulByteMakesTheBodyNotJsonAndCarriesNoCode() {
    assertCells("nul", NUL_CELLS, NUL_PATHS);
  }

  /** 묶음 t C1 — 여러 줄 · 쉼표를 품은 Content-Type 은 application/json 이 아니다(모든 그랜트 · 공급자 · nonce 교환 · introspection). */
  @Test void aDuplicateContentTypeIsNotApplicationJson() throws IOException {
    raw = new RawIdp();
    assertCells("duplicate_content_type", DUPLICATE_CONTENT_TYPE, NUL_PATHS);
  }

  /** 묶음 s — 맨 앞 BOM(L1–L5). auth 레인은 수정 전(main 1b6ac8b8)에도 이렇다 — 고정이다. */
  @Test void aLeadingBomMakesTheBodyUnusable() {
    assertCells("leading BOM", LEADING_BOM);
  }

  /**
   * 판정 함수 {@link TokenResponses#namesAMemberTwice} 를 바로 — 이스케이프 · 이름과 {@code :} 사이의 공백 · 배열 속 배열 · 맨 위 값이
   * 문자열이나 배열인 텍스트 · 해석되지 않는 텍스트. 거짓인 칸이 대조군이다(main 에는 이 함수가 없다).
   */
  @Test void theRepeatedMemberNameScannerComparesNamesAsTheParserReadsThem() {
    String bs = "\\";
    Map<String, Boolean> cells = new LinkedHashMap<>();
    cells.put("{\"a\":1,\"a\":2}", true);
    cells.put("{\"a\" :1 ,\n\t\"a\"\r\n: 2}", true);
    cells.put("[[{\"a\":1}],[{\"b\":[],\"b\":{}}]]", true);
    cells.put("{\"a\":\"x" + bs + bs + "\",\"a\":2}", true);
    cells.put("{\"" + bs + "u0061\":1,\"a\":2}", true);
    cells.put("{\"" + bs + "b" + bs + "f" + bs + "n" + bs + "r" + bs + "t" + bs + "/" + bs + "\"" + bs + bs + "\":1,\""
        + bs + "u0008" + bs + "u000c" + bs + "u000a" + bs + "u000d" + bs + "u0009/" + bs + "u0022" + bs + "u005c\":2}", true);
    cells.put("{\"" + bs + "Ua\":1,\"a\":2}", true);
    cells.put("{\"a\":{},\"b\":[],\"c\":\"a\",\"d\":[\"a\",\"a\"]}", false);
    cells.put("{\"a\":{\"a\":{\"a\":1}}}", false);
    cells.put("{\"" + bs + "u0061\":1,\"" + bs + "u0062\":2}", false);
    cells.put("{\"a\":\"{" + bs + "\"a" + bs + "\":1," + bs + "\"a" + bs + "\":2}\"}", false);
    cells.put("\"" + bs + "u0061\"", false);
    cells.put("\"a\" \n", false);
    cells.put("[\"a\",\"a\"]", false);
    cells.put("[{\"a\":[\"a\",{\"a\":1}],\"b\":\"a\"},{\"a\":2}]", false);
    cells.put("1", false);
    cells.put("{\"a\":1,\"a\":2", false);
    cells.put("not json", false);
    List<String> wrong = new ArrayList<>();
    cells.forEach((text, want) -> {
      if (TokenResponses.namesAMemberTwice(text) != want) wrong.add(want + " 이어야 한다 — " + text);
    });
    if (TokenResponses.namesAMemberTwice(null)) wrong.add("null 은 거짓이어야 한다");
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }
}
