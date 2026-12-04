package io.github.xzawed.keycloak.admin;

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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * admin 의 자기 그랜트도 이름을 두 번 쓴 토큰 응답을 쓰지 않는다 — auth 레인 {@code RepeatedMemberNameTest} 의 admin 판(묶음 r 계약).
 *
 * <ul>
 *   <li>R1 200 · {@code application/json}: 어느 깊이의 객체든(배열 안도) 이름이 두 번이면 — 이스케이프를 푼 뒤 비교한다 — 코드 없는 인증
 *       오류, 메시지는 {@value #REPEATED} 로 끝나고 admin 요청은 하나도 나가지 않는다. 본문의 이름 · 값은 어디에도 싣지 않는다.
 *   <li>R2 그 밖의 상태: 쓸 수 없는 본문(이름 반복 · UTF-8 아님 · 짝 없는 서로게이트)은 코드를 싣지 않는다.
 *   <li>R3 200: 쓸 수 있는 본문의 {@code error} → 미디어 타입 → UTF-8 → 짝 없는 서로게이트 → 이름 반복 → 토큰.
 * </ul>
 *
 * <p>수정 전(main aa0a5339) 실측: r1 은 첫 {@code error} 를 코드로 실은 거부(invalid_grant), r2 · r6 · w2 는 결합(Jackson)이 마지막
 * 값을 써 admin 요청이 나갔고, 400 의 이름 반복 · 잘못된 UTF-8 · 짝 없는 서로게이트는 첫 {@code error} 를 코드로 실었다. y1(200
 * text/plain · UTF-8 아님)은 「HTTP 200 (unusable token response)」 였다.
 */
class AdminGrantRepeatedMemberNameTest {
  private static final String REPEATED = "token response names a member more than once";
  private static final String NOT_JSON = "token response Content-Type is not application/json";
  private static final String SECRET = "zebrasecretjk";
  private static final String TOKEN_PATH = "/realms/r/protocol/openid-connect/token";
  private static final String PLANTED = "zq9name";
  private static final String PLANTED_VALUE = "zq9value";
  private static final String JWT = "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln";
  private static final String TOKF = "\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":300";
  private static final String JSON = "application/json";
  private static final byte[] NOT_UTF8 = {(byte) 0xC3, 0x28};

  /** OK 는 admin 요청 하나로 성공, CODE 는 그 코드의 인증 오류, 나머지는 코드 없는 인증 오류와 그 메시지의 끝(null 이면 보지 않는다). */
  private record Cell(String id, int status, String type, byte[] body, boolean ok, String code, String suffix) {}

  private static byte[] bytes(Object... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (Object p : parts) out.writeBytes(p instanceof byte[] b ? b : String.valueOf(p).getBytes(StandardCharsets.UTF_8));
    return out.toByteArray();
  }

  private static Cell refused(String id, String suffix, Object... tail) {
    return new Cell(id, 200, JSON, bytes("{", TOKF, bytes(tail), "}"), false, null, suffix);
  }

  private static Cell ok(String id, Object... tail) {
    return new Cell(id, 200, JSON, bytes("{", TOKF, bytes(tail), "}"), true, null, null);
  }

  private static Cell status(String id, int status, String type, String code, Object... body) {
    return new Cell(id, status, type, bytes(body), false, code, null);
  }

  private static final List<Cell> REPEATED_AT_200 = List.of(
      refused("top", REPEATED, ",\"" + PLANTED + "\":\"" + PLANTED_VALUE + "\",\"" + PLANTED + "\":\"" + PLANTED_VALUE + "\""),
      new Cell("r2", 200, JSON, bytes("{\"access_token\":\"JA\",\"token_type\":\"Bearer\",\"expires_in\":300,\"access_token\":\"" + JWT + "\"}"),
          false, null, REPEATED),
      refused("r1", REPEATED, ",\"error\":\"invalid_grant\",\"error\":\"\""),
      refused("w3", REPEATED, ",\"error\":\"\",\"error\":\"invalid_grant\""),
      refused("r6", REPEATED, ",\"o\":{\"a\":1,\"a\":2}"),
      refused("array", REPEATED, ",\"q\":[{\"a\":1},{\"" + PLANTED + "\":1,\"" + PLANTED + "\":2}]"),
      refused("deep", REPEATED, ",\"q\":[[{\"o\":{\"" + PLANTED + "\":[],\"" + PLANTED + "\":{}}}]]"),
      new Cell("w2", 200, JSON,
          bytes("{\"access_token\":\"JA\",\"token_type\":\"Bearer\",\"expires_in\":300,\"\\u0061ccess_token\":\"" + JWT + "\"}"),
          false, null, REPEATED),
      refused("escaped-error", REPEATED, ",\"\\u0065rror\":\"invalid_grant\",\"error\":\"\""),
      refused("both-escaped", REPEATED, ",\"\\u007aq9name\":1,\"zq9n\\u0061me\":2"));

  /** 대조군 — 서로 다른 객체의 같은 이름 · 풀어도 다른 이름 · 문자열 안의 중복은 반복이 아니다(지금도 성공). */
  private static final List<Cell> CONTROLS = List.of(
      ok("y4", ",\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]"),
      ok("a-in-a", ",\"a\":{\"a\":1}"),
      ok("distinct-escapes", ",\"\\u0061\":1,\"A\":2,\"a\\\\\":3,\"a\\/\":4"),
      ok("in-a-string", ",\"s\":\"{\\\"x\\\":1,\\\"x\\\":2}\""));

  /** R2 — 오류 상태(200 이 아닌 2xx 도)의 쓸 수 없는 본문은 코드를 싣지 않는다. 마지막 칸은 대조군. */
  private static final List<Cell> ERROR_STATUS = List.of(
      status("r5", 400, JSON, null, "{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
      status("y3", 400, JSON, null, "{\"error\":\"invalid_grant\",\"" + PLANTED + "\":1,\"" + PLANTED + "\":2}"),
      status("r3", 400, JSON, null, "{\"error\":\"invalid_grant\",\"error_description\":\"", NOT_UTF8, "\"}"),
      status("x1", 400, JSON, null, "{\"error\":\"invalid_grant\",\"error_description\":\"\\ud800\"}"),
      status("escaped-error-400", 401, JSON, null, "{\"error\":\"invalid_grant\",\"\\u0065rror\":\"invalid_client\"}"),
      status("r5-201", 201, JSON, null, "{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
      status("r3-201", 201, JSON, null, "{\"error\":\"invalid_grant\",\"error_description\":\"", NOT_UTF8, "\"}"),
      status("y4-400", 400, JSON, "invalid_grant", "{\"error\":\"invalid_grant\",\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]}"));

  /** R1 의 순서와 R3 — 앞의 판정이 이긴다. 미디어 타입이 application/json 이 아니면 본문이 무엇이든 그 거부다. */
  private static final List<Cell> ORDER = List.of(
      new Cell("utf8-and-repeated", 200, JSON, bytes("{", TOKF, ",\"" + PLANTED + "\":\"", NOT_UTF8, "\",\"" + PLANTED + "\":1}"),
          false, null, "HTTP 200 (unusable token response)"),
      new Cell("y1", 200, "text/plain", bytes("{", TOKF, ",\"x\":\"", NOT_UTF8, "\"}"), false, null, NOT_JSON),
      new Cell("y2", 200, "text/plain", bytes("{", TOKF, ",\"o\":{\"a\":1,\"a\":2}}"), false, null, NOT_JSON),
      new Cell("repeated-error-text", 200, "text/plain",
          bytes("{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"), false, null, NOT_JSON),
      new Cell("repeated-error-no-type", 200, null,
          bytes("{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"), false, null, NOT_JSON),
      new Cell("d1", 200, "text/plain", bytes("{\"error\":\"invalid_grant\"}"), false, "invalid_grant", null));

  /** UTF-8 BOM(EF BB BF) — 숫자로 짓는다. */
  private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

  /** 이 레인이 JSON 이 아닌 200 application/json 본문에 내는 메시지 — 첫 칸(대조군)이 지금도 그렇다는 것을 잰다. */
  private static final String NOT_JSON_BODY = "admin token request failed: HTTP 200 (unusable token response)";

  /**
   * 묶음 s N1–N4 — 맨 앞 세 바이트가 UTF-8 BOM 인 본문은 쓸 수 없다(순서: UTF-8 아님 → 맨 앞 BOM → 짝 없는 서로게이트 → 이름 반복).
   * 200 · application/json 은 JSON 이 아닌 본문과 같은 거부이고 admin 요청은 0(N2 — 그 뒤가 이름을 두 번 쓰거나 error 를 실어도), 그
   * 밖의 상태는 코드가 없고(N3), 다른 미디어 타입의 200 은 Content-Type 의 거부다(N4). 맨 앞이 아닌 BOM 은 세지 않는다(대조군). 수정
   * 전(main 1b6ac8b8)에는 Jackson 의 바이트 자동 판별이 BOM 을 떼어 L1 이 admin 요청을 보냈고 L3 이 invalid_grant 를 실었다.
   */
  private static final List<Cell> LEADING_BOM = List.of(
      new Cell("not-json (control)", 200, JSON, bytes("not json"), false, null, NOT_JSON_BODY),
      new Cell("L1 leading_bom usable body", 200, JSON, bytes(BOM, "{", TOKF, "}"), false, null, NOT_JSON_BODY),
      new Cell("L2 leading_bom repeated name", 200, JSON,
          bytes(BOM, "{", TOKF, ",\"" + PLANTED + "\":\"" + PLANTED_VALUE + "\",\"" + PLANTED + "\":1}"), false, null, NOT_JSON_BODY),
      new Cell("L2e leading_bom error", 200, JSON, bytes(BOM, "{\"error\":\"invalid_grant\"}"), false, null, NOT_JSON_BODY),
      status("L3 leading_bom 400", 400, JSON, null, BOM, "{\"error\":\"invalid_grant\"}"),
      status("L3b leading_bom 201", 201, JSON, null, BOM, "{\"error\":\"invalid_grant\"}"),
      new Cell("L4 leading_bom text/plain", 200, "text/plain", bytes(BOM, "{\"error\":\"invalid_grant\"}"), false, null, NOT_JSON),
      new Cell("L4b leading_bom no Content-Type", 200, null, bytes(BOM, "{\"error\":\"invalid_grant\"}"), false, null, NOT_JSON),
      new Cell("L5 leading_bom then not UTF-8", 200, JSON, bytes(BOM, "{", TOKF, ",\"x\":\"", NOT_UTF8, "\"}"), false, null,
          NOT_JSON_BODY),
      ok("leading_bom inside a string (control)", ",\"x\":\"", BOM, "\""));

  /** 묶음 s 계약 E1 의 메시지 끝 — 계약이 고정한 문장이다. */
  private static final String ID_TOKEN_CAP = "token response id_token exceeds 256000 bytes";

  /** JWT 모양(헤더 · 페이로드는 해석되는 base64url JSON, 서명은 base64url)의 정확히 {@code length} 글자. */
  private static String jwtOfLength(int length) {
    java.util.Base64.Encoder b64 = java.util.Base64.getUrlEncoder().withoutPadding();
    String header = b64.encodeToString(bytes("{\"alg\":\"RS256\",\"kid\":\"k1\"}"));
    String payload = b64.encodeToString(bytes("{\"sub\":\"u\",\"pad\":\"" + "x".repeat(length * 3 / 4 - 200) + "\"}"));
    String jwt = header + "." + payload + "." + "A".repeat(length - header.length() - payload.length() - 2);
    if (jwt.length() != length) throw new AssertionError("fixture " + jwt.length());
    return jwt;
  }

  private static final String OVER_CAP = jwtOfLength(256_001);
  private static final String E_ACUTE = String.valueOf((char) 0xE9); // UTF-8 두 바이트

  /**
   * 묶음 s 계약 E1(등록부 exchange-id-token-preparsed) — 쓸 수 있는 200 토큰 응답의 id_token 이 JSON 문자열이고 그 UTF-8 바이트가 받는
   * 토큰의 길이 상한(256,000 — 검증기의 {@code >})을 넘으면 코드 없는 인증 오류 「… {@value #ID_TOKEN_CAP}」 이고 admin 요청은 0 이다.
   * 순서: 쓸 수 없는 본문 · 쓸 수 있는 error(400 처럼) · Content-Type → E1 → 토큰 판정(access_token 이 없어도 E1). 없거나 null 이거나
   * 문자열이 아닌 id_token 은 이 규칙이 아니다(대조군).
   */
  private static final List<Cell> ID_TOKEN_CAP_CELLS = List.of(
      refused("X1 id_token_cap JWT-shaped 256,001 bytes", ID_TOKEN_CAP, ",\"id_token\":\"" + OVER_CAP + "\""),
      refused("X1u id_token_cap 128,001 x U+00E9 = 256,002 UTF-8 bytes", ID_TOKEN_CAP,
          ",\"id_token\":\"" + E_ACUTE.repeat(128_001) + "\""),
      refused("X2 id_token_cap first segment not base64url", ID_TOKEN_CAP,
          ",\"id_token\":\"!" + "a".repeat(256_000 - 4) + ".b.c\""),
      new Cell("X1 id_token_cap without an access_token", 200, JSON, bytes("{\"id_token\":\"" + OVER_CAP + "\"}"), false, null,
          ID_TOKEN_CAP),
      ok("X4 id_token_cap exactly 256,000 bytes", ",\"id_token\":\"" + jwtOfLength(256_000) + "\""),
      ok("X4u id_token_cap 128,000 x U+00E9 = 256,000 UTF-8 bytes", ",\"id_token\":\"" + E_ACUTE.repeat(128_000) + "\""),
      new Cell("X5 id_token_cap usable error beside an over-cap id_token", 200, JSON,
          bytes("{\"error\":\"invalid_grant\",\"id_token\":\"" + OVER_CAP + "\"}"), false, "invalid_grant", "HTTP 200"),
      new Cell("id_token_cap after the Content-Type (text/plain)", 200, "text/plain",
          bytes("{", TOKF, ",\"id_token\":\"" + OVER_CAP + "\"}"), false, null, NOT_JSON),
      refused("id_token_cap after a repeated name", REPEATED, ",\"id_token\":\"" + OVER_CAP + "\",\"x\":1,\"x\":2"),
      new Cell("id_token_cap after a leading BOM", 200, JSON, bytes(BOM, "{", TOKF, ",\"id_token\":\"" + OVER_CAP + "\"}"),
          false, null, NOT_JSON_BODY),
      ok("id_token_cap null (control)", ",\"id_token\":null"),
      new Cell("id_token_cap an array holding an over-cap string (control)", 200, JSON,
          bytes("{", TOKF, ",\"id_token\":[\"" + OVER_CAP + "\"]}"), false, null, NOT_JSON_BODY));

  private static final String ERROR_BODY = "{\"error\":\"invalid_grant\"}";

  /** 오류 상태의 메시지 — 코드가 없어도 바뀌지 않는다. */
  private static String failedWith(int status) {
    return "admin token request failed: HTTP " + status;
  }

  /**
   * BOM 없는 UTF-16(LE · BE) — ASCII 글자마다 곁에 0x00 이 오고, 그 바이트는 모두 UTF-8 로 유효하다(UTF-8 판정을 지난다). 토큰 응답은
   * UTF-8 글로 읽고 인코딩을 짐작하지 않는다: U+0000 을 품은 본문은 JSON 이 아니다 — 오류 상태는 코드가 없고(상태의 메시지는 그대로),
   * 200 application/json 은 JSON 이 아닌 본문의 거부, 다른 미디어 타입의 200 은 Content-Type 의 거부다. 첫 칸은 대조군(같은 오류의 UTF-8).
   * 수정 전(main 1b6ac8b8)에는 Jackson 의 바이트 자동 판별({@code ByteSourceJsonBootstrapper})이 0x00 의 무늬로 UTF-16 을 짐작해 400 ·
   * 201 이 invalid_grant 를 코드로 실었다. 200 은 0x00 판정이 이미 거부했다.
   */
  private static final List<Cell> UTF16 = List.of(
      new Cell("utf16 control: the same error in UTF-8 at 400", 400, JSON, bytes(ERROR_BODY), false, "invalid_grant", failedWith(400)),
      new Cell("utf16le 400", 400, JSON, ERROR_BODY.getBytes(StandardCharsets.UTF_16LE), false, null, failedWith(400)),
      new Cell("utf16be 400", 400, JSON, ERROR_BODY.getBytes(StandardCharsets.UTF_16BE), false, null, failedWith(400)),
      new Cell("utf16le 201", 201, JSON, ERROR_BODY.getBytes(StandardCharsets.UTF_16LE), false, null, failedWith(201)),
      new Cell("utf16be 201", 201, JSON, ERROR_BODY.getBytes(StandardCharsets.UTF_16BE), false, null, failedWith(201)),
      new Cell("utf16 U+0000 after the object at 400", 400, JSON, bytes(ERROR_BODY, new byte[] {0}), false, null, failedWith(400)),
      new Cell("utf16 U+0000 inside a later string at 400", 400, JSON,
          bytes("{\"error\":\"invalid_grant\",\"error_description\":\"a", new byte[] {0}, "b\"}"), false, null, failedWith(400)),
      new Cell("utf16le 200 error", 200, JSON, ERROR_BODY.getBytes(StandardCharsets.UTF_16LE), false, null, NOT_JSON_BODY),
      new Cell("utf16be 200 error", 200, JSON, ERROR_BODY.getBytes(StandardCharsets.UTF_16BE), false, null, NOT_JSON_BODY),
      new Cell("utf16le 200 usable token", 200, JSON, ("{" + TOKF + "}").getBytes(StandardCharsets.UTF_16LE), false, null,
          NOT_JSON_BODY),
      new Cell("utf16be 200 usable token", 200, JSON, ("{" + TOKF + "}").getBytes(StandardCharsets.UTF_16BE), false, null,
          NOT_JSON_BODY),
      new Cell("utf16le 200 text/plain error", 200, "text/plain", ERROR_BODY.getBytes(StandardCharsets.UTF_16LE), false, null,
          NOT_JSON));

  /** 0x00 바이트 하나 — 숫자로 짓는다. */
  private static final byte[] NUL = {0};

  /** JSON 의 역슬래시-u 이스케이프 — 역슬래시는 글자 번호(92)로 짓는다. */
  private static String jsonEscape(String hex4) {
    return (char) 92 + "u" + hex4;
  }

  /**
   * 계약의 순서(UTF-8 아님 → 맨 앞 BOM → 0x00 → 짝 없는 서로게이트 → 이름 반복) — 짝 없는 서로게이트의 이스케이프와 함께 0x00(본문 안의
   * 두 순서) · 맨 앞 BOM 을 실은 200 application/json 은 JSON 이 아닌 본문의 거부다(코드 없음 · admin 요청 0). 공개 메시지는 그 판정들이
   * 같아(「(unusable token response)」) 순서는 가드의 판정({@link TokenResponseGuard#unusable})에서 본다.
   */
  private static final List<Cell> NUL_ORDER = List.of(
      refused("nul before an unpaired surrogate", NOT_JSON_BODY, ",", NUL, "\"x\":\"" + jsonEscape("dc00") + "\""),
      refused("nul after an unpaired surrogate", NOT_JSON_BODY, ",\"x\":\"" + jsonEscape("dc00") + "\",", NUL, "\"y\":1"),
      new Cell("nul family order: leading BOM with an unpaired surrogate", 200, JSON,
          bytes(BOM, "{", TOKF, ",\"x\":\"" + jsonEscape("dc00") + "\"}"), false, null, NOT_JSON_BODY));

  /**
   * 묶음 t N(등록부 body-nul-tests-unpinned) — 0x00 바이트를 품은 본문은 JSON 이 아니다: 값 뒤의 0x00 · 문자열 안의 날것 0x00 · BOM 없는
   * UTF-16LE · UTF-16BE. 200 application/json 은 JSON 이 아닌 본문의 거부(코드 없음 · admin 요청 0), 400 은 코드가 없다(상태의 메시지는
   * 그대로). 수정 전(main f8b514c6)에도 이렇다 — 고정이다(가드의 {@link TokenResponseGuard#holdsNul}).
   */
  private static final List<Cell> NUL_BYTE = List.of(
      refusedAfter("nul_byte after the value 200", NOT_JSON_BODY, NUL),
      new Cell("nul_byte after the value 400", 400, JSON, bytes(ERROR_BODY, NUL), false, null, failedWith(400)),
      refused("nul_byte inside a string value 200", NOT_JSON_BODY, ",\"x\":\"a", NUL, "b\""),
      new Cell("nul_byte inside a string value 400", 400, JSON,
          bytes("{\"error\":\"invalid_grant\",\"error_description\":\"a", NUL, "b\"}"), false, null, failedWith(400)),
      new Cell("nul_byte utf16le 200", 200, JSON, ("{" + TOKF + "}").getBytes(StandardCharsets.UTF_16LE), false, null,
          NOT_JSON_BODY),
      new Cell("nul_byte utf16be 200", 200, JSON, ("{" + TOKF + "}").getBytes(StandardCharsets.UTF_16BE), false, null,
          NOT_JSON_BODY),
      new Cell("nul_byte utf16le 400", 400, JSON, ERROR_BODY.getBytes(StandardCharsets.UTF_16LE), false, null, failedWith(400)),
      new Cell("nul_byte utf16be 400", 400, JSON, ERROR_BODY.getBytes(StandardCharsets.UTF_16BE), false, null, failedWith(400)),
      new Cell("nul_byte escaped inside a string value 400 (control)", 400, JSON,
          bytes("{\"error\":\"invalid_grant\",\"error_description\":\"a" + jsonEscape("0000") + "b\"}"), false, "invalid_grant",
          failedWith(400)));

  /** 쓸 수 있는 본문({@code {TOKF}}) 뒤에 {@code after} 를 붙인 200 application/json 칸 — 거부를 기대한다. */
  private static Cell refusedAfter(String id, String suffix, Object... after) {
    return new Cell(id, 200, JSON, bytes("{", TOKF, "}", bytes(after)), false, null, suffix);
  }

  private static final String TEXT = "text/plain";

  /** Content-Type 머리 줄 여럿 — {@link RawIdp} 가 한 줄씩 쓴다. */
  private static String lines(String... values) {
    return String.join("\n", values);
  }

  /** 쓸 수 있는 토큰 본문을 {@code type} 으로 실은 200 — 거부(코드 없음 · admin 요청 0)를 기대한다. */
  private static Cell typed(String id, String type, String suffix, Object... tail) {
    return new Cell(id, 200, type, bytes("{", TOKF, bytes(tail), "}"), false, null, suffix);
  }

  /** 쓸 수 있는 토큰 본문을 {@code type} 으로 실은 200 — admin 요청 하나로 성공한다. */
  private static Cell typedOk(String id, String type) {
    return new Cell(id, 200, type, bytes("{", TOKF, "}"), true, null, null);
  }

  /**
   * 묶음 t 계약 C1(등록부 content-type-duplicate-divergent) — 판정이 보는 값은 RFC 9110 §5.3 이 합친 Content-Type 이다(받은 순서의 모든 줄을
   * {@code ", "} 로 이은 것). 그 값에 쉼표가 하나라도 있으면(따옴표 안이어도) 200 은 application/json 이 아니다 — 「admin token request
   * failed: {@value #NOT_JSON}」, 코드 없음, admin 요청 0. 쓸 수 있는 본문의 error 는 여전히 어느 Content-Type 에서든 센다. 수정 전(main
   * f8b514c6) 실측: D7 · D8 · D9 는 그 토큰으로 admin 요청을 보냈고, D6 은 「admin transport failure」(KeycloakTransportException — RESTEasy
   * 가 그 값을 미디어 타입으로 해석하지 못했다)였다.
   */
  private static final List<Cell> DUPLICATE_CONTENT_TYPE = List.of(
      typed("D1 duplicate_content_type json + json", lines(JSON, JSON), NOT_JSON),
      typed("D2 duplicate_content_type json + text/plain", lines(JSON, TEXT), NOT_JSON),
      typed("D3 duplicate_content_type text/plain + json", lines(TEXT, JSON), NOT_JSON),
      typed("D4 duplicate_content_type json + json;charset", lines(JSON, JSON + "; charset=utf-8"), NOT_JSON),
      typed("D6 duplicate_content_type one line json, text/plain", JSON + ", " + TEXT, NOT_JSON),
      typed("D7 duplicate_content_type json;charset + text/plain", lines(JSON + "; charset=utf-8", TEXT), NOT_JSON),
      typed("D8 duplicate_content_type one line json;charset, text/plain", JSON + "; charset=utf-8, " + TEXT, NOT_JSON),
      typed("D9 duplicate_content_type one line json; x=\"a,b\"", JSON + "; x=\"a,b\"", NOT_JSON),
      typed("D2c duplicate_content_type names differ in case: json + text/plain",
          lines("Content-Type: " + JSON, "content-type: " + TEXT), NOT_JSON),
      typed("D3c duplicate_content_type names differ in case: text/plain + json",
          lines("content-type: " + TEXT, "Content-Type: " + JSON), NOT_JSON),
      typed("D1u duplicate_content_type json + json, body not UTF-8", lines(JSON, JSON), NOT_JSON, ",\"x\":\"", NOT_UTF8, "\""),
      new Cell("D2e duplicate_content_type json + text/plain 200 error", 200, lines(JSON, TEXT), bytes(ERROR_BODY), false,
          "invalid_grant", failedWith(200)),
      new Cell("D3e duplicate_content_type text/plain + json 400 error", 400, lines(TEXT, JSON), bytes(ERROR_BODY), false,
          "invalid_grant", failedWith(400)),
      typedOk("duplicate_content_type control: application/json", JSON),
      typedOk("duplicate_content_type control: application/json; charset=utf-8", JSON + "; charset=utf-8"),
      typedOk("duplicate_content_type control: Application/JSON", "Application/JSON"),
      typedOk("duplicate_content_type control: SP application/json SP", " " + JSON + " "));

  /**
   * RESTEasy 가 미디어 타입으로 해석하지 못하는 Content-Type(JVM admin — 묶음 t) — 판정이 RESTEasy 보다 먼저다: application/json 이 아닌
   * 값은 D3 과 같은 거부(인증 오류 · 코드 없음 · admin 요청 0)이고, application/json 인 값은 그 토큰을 쓴다(auth 레인과 같은 판정).
   */
  private static final List<Cell> UNPARSED_MEDIA_TYPE = List.of(
      typed("duplicate_content_type unparsed: /", "/", NOT_JSON),
      typed("duplicate_content_type unparsed: text/plain;;", TEXT + ";;", NOT_JSON),
      typedOk("duplicate_content_type unparsed: application/json; x=\"a", JSON + "; x=\"a"),
      typedOk("duplicate_content_type unparsed: application/json;;", JSON + ";;"),
      typedOk("duplicate_content_type unparsed: application/json; =x", JSON + "; =x"));

  private HttpServer server;
  private ExecutorService handlers;
  private volatile Cell reply;
  private final AtomicInteger adminHits = new AtomicInteger();
  /** 있으면 칸을 이것이 낸다({@link #DUPLICATE_CONTENT_TYPE}) — {@link #server} 대신. */
  private RawIdp raw;

  /**
   * 머리 줄을 받은 그대로 쓰는 IdP · admin — {@link HttpServer} 는 머리 이름을 고쳐 쓴다(「Content-type」 — 대소문자만 다른 두 이름을 지을
   * 수 없다). 토큰 응답의 {@code type} 줄마다 한 머리 줄이다: {@code :} 가 있으면 그 줄 그대로, 없으면 {@code Content-Type: } 뒤의 값이다.
   * 요청마다 연결 하나({@code Connection: close}).
   */
  private final class RawIdp implements AutoCloseable {
    private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());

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
          int status = 404;
          String type = JSON;
          byte[] body = "{\"error\":\"not found\"}".getBytes(StandardCharsets.UTF_8);
          if (path.equals(TOKEN_PATH)) {
            Cell r = reply;
            status = r.status();
            type = r.type();
            body = r.body();
          } else if (path.startsWith("/admin/realms/r/users")) {
            adminHits.incrementAndGet();
            status = 200;
            body = "[]".getBytes(StandardCharsets.UTF_8);
          }
          StringBuilder head = new StringBuilder("HTTP/1.1 ").append(status).append(" R\r\n");
          if (type != null) {
            for (String line : type.split("\n")) head.append(line.indexOf(':') >= 0 ? line : "Content-Type: " + line).append("\r\n");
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

    @Override public void close() throws IOException {
      socket.close();
    }
  }

  /** 요청 머리를 끝까지 읽고 Content-Length 만큼 본문을 버린다 — 요청 줄의 경로(질의 앞)를 돌려준다. */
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
    String target = lines[0].split(" ")[1];
    int query = target.indexOf('?');
    return query < 0 ? target : target.substring(0, query);
  }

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

  private void handle(HttpExchange ex) throws IOException {
    ex.getRequestBody().readAllBytes();
    String path = ex.getRequestURI().getPath();
    if (path.equals(TOKEN_PATH)) {
      Cell r = reply;
      send(ex, r.status(), r.type(), r.body());
    } else if (path.startsWith("/admin/realms/r/users")) {
      adminHits.incrementAndGet();
      send(ex, 200, JSON, "[]".getBytes(StandardCharsets.UTF_8));
    } else {
      send(ex, 404, JSON, "{\"error\":\"not found\"}".getBytes(StandardCharsets.UTF_8));
    }
  }

  private static void send(HttpExchange ex, int status, String type, byte[] body) throws IOException {
    if (type != null) ex.getResponseHeaders().add("Content-Type", type);
    ex.sendResponseHeaders(status, body.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(body);
    }
  }

  private AdminClient admin() {
    int port = raw != null ? raw.port() : server.getAddress().getPort();
    return new AdminClient(KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + port)
        .realm("r").clientId("app").clientSecret(SECRET.toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).build());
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

  /** 칸 하나의 판정 — 맞으면 null, 아니면 무엇이 틀렸는지. */
  private static String verdict(Cell cell, Integer users, RuntimeException thrown, int hits) {
    if (cell.ok()) {
      return users != null && thrown == null && hits == 1 ? null
          : "admin 요청 하나로 성공해야 한다 — users=" + users + " · admin " + hits + " · " + thrown;
    }
    if (hits != 0) return "거부한 그랜트가 admin 요청을 보냈다 — admin " + hits;
    if (!(thrown instanceof KeycloakAuthException e)) return "KeycloakAuthException 이어야 한다 — " + thrown + " · users=" + users;
    if (!Objects.equals(cell.code(), e.getError())) return "코드 " + e.getError() + " ≠ " + cell.code() + " (" + e.getMessage() + ")";
    if (cell.suffix() != null && (e.getMessage() == null || !e.getMessage().endsWith(cell.suffix()))) {
      return "메시지가 「" + cell.suffix() + "」 로 끝나야 한다 — " + e.getMessage();
    }
    for (String text : renderings(e)) {
      if (text.contains(PLANTED) || text.contains(PLANTED_VALUE)) return "본문의 이름 · 값이 오류의 표현에 찍혔다 — " + text;
    }
    return null;
  }

  private void assertCells(String label, List<Cell> cells) {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Cell cell : cells) {
      reply = cell;
      adminHits.set(0);
      Integer users = null;
      RuntimeException thrown = null;
      try (AdminClient admin = admin()) {
        users = admin.users().search(null, 0, 1).size();
      } catch (RuntimeException e) {
        thrown = e;
      }
      String bad = verdict(cell, users, thrown, adminHits.get());
      table.add(cell.id() + (bad == null ? " ok" : " WRONG — " + bad));
      if (bad != null) wrong.add(cell.id() + ": " + bad);
    }
    System.out.println("[AdminGrantRepeatedMemberNameTest " + label + "]\n  " + String.join("\n  ", table));
    assertTrue(wrong.isEmpty(), () -> wrong.size() + " cells wrong:\n" + String.join("\n", wrong));
  }

  @Test void aRepeatedMemberNameAt200IsRefusedWithoutACodeAndSendsNoAdminRequest() {
    assertCells("R1", REPEATED_AT_200);
  }

  /** 대조군 — 수정 전에도 성공한다. */
  @Test void theSameNameInDifferentObjectsIsNotARepeatedMemberName() {
    assertCells("controls", CONTROLS);
  }

  @Test void anErrorStatusWhoseBodyCannotBeUsedCarriesNoCode() {
    assertCells("R2", ERROR_STATUS);
  }

  @Test void theContentTypeIsJudgedBeforeTheBodyThatCannotBeUsed() {
    assertCells("R3", ORDER);
  }

  /** 묶음 s — 맨 앞 BOM(L1–L5). */
  @Test void aLeadingBomMakesTheBodyUnusable() {
    assertCells("leading BOM", LEADING_BOM);
  }

  /** 묶음 s — E1(X1 · X2 · X4 · X5, admin 에는 nonce 가 없다). */
  /** BOM 없는 UTF-16 · U+0000 을 품은 본문은 JSON 이 아니다 — 코드가 없다. */
  @Test void aUtf16BodyIsNotJsonAndCarriesNoCode() {
    assertCells("utf16", UTF16);
  }

  /** 0x00 · 맨 앞 BOM 은 짝 없는 서로게이트보다 먼저다 — 공개 거부(코드 없음 · admin 요청 0)와 가드의 판정(JSON 이 아닌 본문의 REJECTED). */
  @Test void aNulOrALeadingBomIsJudgedBeforeAnUnpairedSurrogate() {
    assertCells("nul order", NUL_ORDER);
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Cell cell : NUL_ORDER) {
      IOException got = TokenResponseGuard.unusable(200, cell.body());
      String line = cell.id() + " → " + (got == null ? "null" : got.getClass().getSimpleName() + "(" + got.getMessage() + ")");
      table.add(line);
      if (!(got instanceof TokenResponseGuard.Unusable) || !TokenResponseGuard.REJECTED.equals(got.getMessage())) {
        wrong.add(line + " — Unusable(" + TokenResponseGuard.REJECTED + ") 이어야 한다");
      }
    }
    System.out.println("[AdminGrantRepeatedMemberNameTest nul order — guard]\n  " + String.join("\n  ", table));
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  @Test void anOverCapIdTokenIsRefusedAndSendsNoAdminRequest_idTokenCap() {
    assertCells("id_token cap", ID_TOKEN_CAP_CELLS);
  }

  /** 묶음 t N — 0x00 바이트를 품은 본문(값 뒤 · 문자열 안 · BOM 없는 UTF-16LE · BE)은 JSON 이 아니다(200 · 400). */
  @Test void aNulByteMakesTheBodyNotJsonAndSendsNoAdminRequest() {
    assertCells("nul_byte", NUL_BYTE);
  }

  /** 묶음 t C1 — 여러 줄 · 쉼표를 품은 Content-Type 은 application/json 이 아니다 — D3 과 같은 거부, admin 요청 0. */
  @Test void aDuplicateContentTypeIsNotApplicationJsonAndSendsNoAdminRequest() throws IOException {
    raw = new RawIdp();
    assertCells("duplicate_content_type", DUPLICATE_CONTENT_TYPE);
  }

  /** 묶음 t JVM admin — RESTEasy 가 해석하지 못하는 Content-Type 도 판정이 먼저다(전송 실패가 아니다). */
  @Test void anUnparsedContentTypeIsJudgedBeforeRestEasyReadsIt_duplicateContentType() throws IOException {
    raw = new RawIdp();
    assertCells("duplicate_content_type unparsed", UNPARSED_MEDIA_TYPE);
  }

  /**
   * 맨 앞 BOM 의 판정을 바로 — {@link TokenResponseGuard#cannotBeUsed}(오류 상태의 코드 · 200 의 error 를 세지 않는 자리)는 맨 앞 BOM 을
   * 쓸 수 없다고 하고 맨 앞이 아닌 BOM 은 아니다. {@link TokenResponseGuard#unusable} 의 순서는 UTF-8 아님 → 맨 앞 BOM(JSON 이 아닌 본문의
   * 거부) → 짝 없는 서로게이트 → 이름 반복이다 — 공개 메시지는 UTF-8 아님과 BOM 이 같아(「(unusable token response)」) 순서는 여기서만 보인다.
   */
  @Test void aLeadingBomIsJudgedAfterUtf8AndBeforeTheRestOfTheFamily() {
    String bs = "\\";
    List<String> wrong = new ArrayList<>();
    if (!TokenResponseGuard.cannotBeUsed(bytes(BOM, "{\"a\":1}"))) wrong.add("맨 앞 BOM 은 쓸 수 없다");
    if (!TokenResponseGuard.cannotBeUsed(bytes(BOM))) wrong.add("BOM 하나뿐인 본문도 쓸 수 없다");
    if (TokenResponseGuard.cannotBeUsed(bytes("{\"a\":\"", BOM, "\"}"))) wrong.add("맨 앞이 아닌 BOM 은 세지 않는다");
    if (TokenResponseGuard.cannotBeUsed(bytes(" ", BOM, "{\"a\":1}"))) wrong.add("공백 뒤의 BOM 은 맨 앞이 아니다");
    if (TokenResponseGuard.cannotBeUsed(bytes(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBE}, "{\"a\":1}"))) {
      wrong.add("EF BB BE(U+FEFE)는 BOM 이 아니다");
    }
    if (TokenResponseGuard.cannotBeUsed(bytes(new byte[] {(byte) 0xEF, (byte) 0xBF, (byte) 0xBB}, "{\"a\":1}"))) {
      wrong.add("EF BF BB(U+FFFB)는 BOM 이 아니다");
    }
    record Order(String id, byte[] body, String message) {}
    List<Order> order = List.of(
        new Order("not UTF-8 before BOM", bytes(BOM, "{\"a\":\"", NOT_UTF8, "\"}"), TokenResponseGuard.NOT_UTF8),
        new Order("BOM before the surrogate", bytes(BOM, "{\"a\":\"" + bs + "ud800\"}"), TokenResponseGuard.REJECTED),
        new Order("BOM before the repeated name", bytes(BOM, "{\"a\":1,\"a\":2}"), TokenResponseGuard.REJECTED),
        new Order("BOM before a usable token", bytes(BOM, "{", TOKF, "}"), TokenResponseGuard.REJECTED));
    for (Order o : order) {
      IOException got = TokenResponseGuard.unusable(200, o.body());
      if (!(got instanceof TokenResponseGuard.Unusable) || !o.message().equals(got.getMessage())) {
        wrong.add(o.id() + ": Unusable(" + o.message() + ") 이어야 한다 — " + got);
      }
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  /**
   * 판정 함수 {@link TokenResponseGuard#namesAMemberTwice} · {@link TokenResponseGuard#cannotBeUsed} 를 바로 — 이스케이프 · 배열 속
   * 배열 · 맨 위 값이 스칼라 · 빈 본문 · 첫 값 뒤의 꼬리(결합은 첫 값만 읽는다) · 형식이 틀린 본문. 거짓인 칸이 대조군이다(main 에는 이
   * 함수들이 없다).
   */
  @Test void theRepeatedMemberNameScannerReadsTheFirstValueAsTheBindingDoes() {
    String bs = "\\";
    Map<String, Boolean> cells = new LinkedHashMap<>();
    cells.put("{\"a\":1,\"a\":2}", true);
    cells.put("[[{\"a\":1}],[{\"b\":[],\"b\":{}}]]", true);
    cells.put("{\"" + bs + "u0061\":1,\"a\":2}", true);
    cells.put("{\"a\":1,\"a\":2} trailing", true);
    cells.put("{\"a\":{},\"b\":[],\"c\":\"a\",\"d\":[\"a\",\"a\"],\"e\":null,\"f\":true,\"g\":1.5}", false);
    cells.put("{\"a\":{\"a\":{\"a\":1}}}", false);
    cells.put("{\"a\":1} {\"a\":1,\"a\":2}", false);
    cells.put("[\"a\",\"a\"]", false);
    cells.put("1", false);
    cells.put("", false);
    cells.put("{\"a\":1,\"a\":2", false);
    cells.put("not json", false);
    List<String> wrong = new ArrayList<>();
    cells.forEach((text, want) -> {
      if (TokenResponseGuard.namesAMemberTwice(bytes(text)) != want) wrong.add(want + " 이어야 한다 — " + text);
      if (TokenResponseGuard.cannotBeUsed(bytes(text)) != want) wrong.add("cannotBeUsed " + want + " 이어야 한다 — " + text);
    });
    if (!TokenResponseGuard.cannotBeUsed(bytes("{\"a\":\"", NOT_UTF8, "\"}"))) wrong.add("UTF-8 아님은 쓸 수 없다");
    if (!TokenResponseGuard.cannotBeUsed(bytes("{\"a\":\"" + bs + "ud800\"}"))) wrong.add("짝 없는 서로게이트는 쓸 수 없다");
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }
}
