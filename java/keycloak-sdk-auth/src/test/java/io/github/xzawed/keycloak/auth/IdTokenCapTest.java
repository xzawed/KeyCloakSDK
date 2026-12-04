package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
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
 * 묶음 s 계약 E1(등록부 exchange-id-token-preparsed) — 200 의 쓸 수 있는 토큰 응답이 실은 {@code id_token} 이 JSON 문자열이고 그
 * 값의 UTF-8 바이트가 받는 토큰의 길이 상한({@link JwtValidator#JWT_MAX_BYTES}, 검증기와 같은 {@code >})을 넘으면, 무엇이 그 id_token 을
 * base64 로 풀거나 해석하기 전에 거부한다: 코드 없는 {@link KeycloakAuthException}(검증 오류가 아니다), 메시지는 {@value #E1} 로
 * 끝나고 아무것도 쓰지 않는다 — 모든 그랜트 · 토큰 공급자에서, 기대 nonce 가 있든 없든(X3 — 그때도 JWKS 요청은 0).
 *
 * <p>순서: 기존 판정(쓸 수 없는 본문 · 쓸 수 있는 {@code error} 는 400 처럼 · Content-Type) → E1 → 토큰을 해석하는 것({@code
 * access_token} 이 없는 본문도 E1 이다). 없거나 null 이거나 문자열이 아닌 id_token 은 이 규칙이 아니다(대조군).
 */
class IdTokenCapTest {
  /** E1 의 메시지 끝 — 계약이 고정한 문장이다. */
  private static final String E1 = "token response id_token exceeds 256000 bytes";
  private static final int CAP = 256_000;
  private static final String TOKF = "\"access_token\":\"AT-ok\",\"token_type\":\"Bearer\",\"expires_in\":300";
  private static final String VERIFIER = "ocelotverifier".repeat(3) + "xx";
  private static final String JSON = "application/json";

  /**
   * OK 는 토큰 AT-ok, NOT_E1 은 무엇이든 E1 의 거부만 아니면(라이브러리가 제 까닭으로 거부해도), CODE 는 그 코드의 인증 오류,
   * CONTENT_TYPE · REPEATED 는 코드 없는 인증 오류와 그 메시지의 끝.
   */
  private enum Want { E1, OK, NOT_E1, CODE, CONTENT_TYPE, REPEATED }

  private record Cell(String id, String type, byte[] body, Want want, String code) {}

  /** JWT 모양(헤더 · 페이로드는 해석되는 base64url JSON, 서명은 base64url)의 정확히 {@code length} 글자. */
  static String jwtOfLength(int length) {
    Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
    String header = b64.encodeToString("{\"alg\":\"RS256\",\"kid\":\"k1\"}".getBytes(StandardCharsets.UTF_8));
    String claims = "{\"sub\":\"u\",\"pad\":\"" + "x".repeat(length * 3 / 4 - 200) + "\"}";
    String payload = b64.encodeToString(claims.getBytes(StandardCharsets.UTF_8));
    String jwt = header + "." + payload + "." + "A".repeat(length - header.length() - payload.length() - 2);
    assertEquals(length, jwt.length(), "fixture");
    return jwt;
  }

  private static Cell idToken(String id, Want want, String idTokenJson) {
    return new Cell(id, JSON, ("{" + TOKF + ",\"id_token\":" + idTokenJson + "}").getBytes(StandardCharsets.UTF_8), want, null);
  }

  private static String quoted(String s) {
    return "\"" + s + "\"";
  }

  private static final String OVER = jwtOfLength(CAP + 1);
  private static final String E_ACUTE = String.valueOf((char) 0xE9); // UTF-8 두 바이트

  private static final List<Cell> CELLS = List.of(
      idToken("X1 id_token_cap JWT-shaped 256,001 bytes", Want.E1, quoted(OVER)),
      idToken("X1u id_token_cap 128,001 x U+00E9 = 256,002 UTF-8 bytes", Want.E1, quoted(E_ACUTE.repeat(128_001))),
      idToken("X2 id_token_cap first segment not base64url", Want.E1, quoted("!" + "a".repeat(CAP - 4) + ".b.c")),
      new Cell("X1 id_token_cap without an access_token", JSON,
          ("{\"id_token\":" + quoted(OVER) + "}").getBytes(StandardCharsets.UTF_8), Want.E1, null),
      idToken("X4 id_token_cap exactly 256,000 bytes", Want.OK, quoted(jwtOfLength(CAP))),
      idToken("X4u id_token_cap 128,000 x U+00E9 = 256,000 UTF-8 bytes", Want.NOT_E1, quoted(E_ACUTE.repeat(128_000))),
      new Cell("X5 id_token_cap usable error beside an over-cap id_token", JSON,
          ("{\"error\":\"invalid_grant\",\"id_token\":" + quoted(OVER) + "}").getBytes(StandardCharsets.UTF_8), Want.CODE,
          "invalid_grant"),
      new Cell("id_token_cap after the Content-Type (text/plain)", "text/plain",
          ("{" + TOKF + ",\"id_token\":" + quoted(OVER) + "}").getBytes(StandardCharsets.UTF_8), Want.CONTENT_TYPE, null),
      new Cell("id_token_cap after a repeated name", JSON,
          ("{" + TOKF + ",\"id_token\":" + quoted(OVER) + ",\"x\":1,\"x\":2}").getBytes(StandardCharsets.UTF_8),
          Want.REPEATED, null),
      new Cell("id_token_cap absent (control)", JSON, ("{" + TOKF + "}").getBytes(StandardCharsets.UTF_8), Want.OK, null),
      idToken("id_token_cap null (control)", Want.NOT_E1, "null"),
      idToken("id_token_cap an array holding an over-cap string (control)", Want.NOT_E1, "[" + quoted(OVER) + "]"));

  private interface Call {
    Object run(AuthClient auth);
  }

  private static final String WITH_NONCE = "P4n exchangeCode with a nonce (X3)";
  private static final Map<String, Call> PATHS = new LinkedHashMap<>();

  static {
    PATHS.put("P1 clientCredentialsToken", auth -> auth.clientCredentialsToken().getAccessToken());
    PATHS.put("P2 ClientCredentialsTokenProvider",
        auth -> new ClientCredentialsTokenProvider(auth, Clock.systemUTC(), Duration.ofSeconds(30)).getAccessToken());
    PATHS.put("P3 refresh", auth -> auth.refresh("rt-value").getAccessToken());
    PATHS.put("P4 exchangeCode",
        auth -> auth.exchangeCode("code-value", URI.create("https://app.example/cb"), VERIFIER).getAccessToken());
    PATHS.put(WITH_NONCE,
        auth -> auth.exchangeCode("code-value", URI.create("https://app.example/cb"), VERIFIER, "n-123").getAccessToken());
  }

  private HttpServer server;
  private ExecutorService handlers;
  private volatile Cell reply;
  /** 토큰 엔드포인트 밖의 요청(JWKS 등) — E1 은 그 전에 거부한다. */
  private final AtomicInteger otherHits = new AtomicInteger();

  @BeforeEach void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    handlers = Executors.newCachedThreadPool();
    server.setExecutor(handlers);
    server.createContext("/", this::handle);
    server.start();
  }

  @AfterEach void stop() {
    server.stop(0);
    handlers.shutdownNow();
  }

  private void handle(HttpExchange ex) throws IOException {
    ex.getRequestBody().readAllBytes();
    Cell r = reply;
    byte[] body = r.body();
    if (!ex.getRequestURI().getPath().endsWith("/protocol/openid-connect/token")) {
      otherHits.incrementAndGet();
      body = "{}".getBytes(StandardCharsets.UTF_8);
    }
    if (r.type() != null) ex.getResponseHeaders().add("Content-Type", r.type());
    ex.sendResponseHeaders(200, body.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(body);
    }
  }

  private AuthClient auth() {
    KeycloakConfig c = KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .realm("r").clientId("app").clientSecret("zebrasecretjk".toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).build();
    return new AuthClient(c, OidcMetadata.forRealm(c));
  }

  /** 경로 × 칸 하나의 판정 — 맞으면 null, 아니면 무엇이 틀렸는지. */
  private static String verdict(String path, Cell cell, Object result, RuntimeException thrown, int others) {
    // nonce 가 있는 교환은 가짜 id_token 의 검증에서 실패한다 — 성공 칸은 그 경로에서 「E1 이 아니다」만 본다
    Want want = cell.want() == Want.OK && path.equals(WITH_NONCE) ? Want.NOT_E1 : cell.want();
    String message = thrown == null ? null : thrown.getMessage();
    switch (want) {
      case OK:
        return "AT-ok".equals(result) && thrown == null ? null : "성공(AT-ok)이어야 한다 — " + result + " · " + thrown;
      case NOT_E1:
        return message != null && message.endsWith(E1) ? "E1 의 거부가 아니어야 한다 — " + message : null;
      default:
        break;
    }
    if (thrown == null || thrown.getClass() != KeycloakAuthException.class) {
      return "KeycloakAuthException 이어야 한다 — " + thrown + " · 결과 " + result;
    }
    KeycloakAuthException e = (KeycloakAuthException) thrown;
    if (!Objects.equals(cell.code(), e.getError())) return "코드 " + e.getError() + " ≠ " + cell.code() + " (" + message + ")";
    String suffix = switch (want) {
      case E1 -> E1;
      case CONTENT_TYPE -> "token response Content-Type is not application/json";
      case REPEATED -> "token response names a member more than once";
      default -> null;
    };
    if (suffix != null && (message == null || !message.endsWith(suffix))) return "메시지가 「" + suffix + "」 로 끝나야 한다 — " + message;
    if (want == Want.E1) {
      if (e.getCause() != null) return "E1 은 원인을 달지 않는다 — " + e.getCause();
      if (message.length() > 200) return "메시지가 본문을 인용했다(" + message.length() + " 글자)";
      if (others != 0) return "E1 전에 토큰 엔드포인트 밖의 요청이 나갔다(JWKS 등) — " + others;
    }
    return null;
  }

  @Test void anOverCapIdTokenIsRefusedBeforeAnythingDecodesIt_idTokenCap() {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Map.Entry<String, Call> path : PATHS.entrySet()) {
      for (Cell cell : CELLS) {
        reply = cell;
        otherHits.set(0);
        Object result = null;
        RuntimeException thrown = null;
        try {
          result = path.getValue().run(auth());
        } catch (RuntimeException e) {
          thrown = e;
        }
        String bad = verdict(path.getKey(), cell, result, thrown, otherHits.get());
        table.add(path.getKey() + " " + cell.id() + (bad == null ? " ok" : " WRONG — " + bad));
        if (bad != null) wrong.add(path.getKey() + " " + cell.id() + ": " + bad);
      }
    }
    System.out.println("[IdTokenCapTest]\n  " + String.join("\n  ", table));
    assertTrue(wrong.isEmpty(), () -> wrong.size() + " cells wrong:\n" + String.join("\n", wrong));
  }

  /** 상한은 검증기의 그 값이다 — 같은 상수를 쓴다(계약이 고정한 문장의 수와 같다). */
  @Test void theIdTokenCapIsTheValidatorsCap() {
    assertEquals(CAP, JwtValidator.JWT_MAX_BYTES);
  }
}
