package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.oauth2.sdk.http.HTTPResponse;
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
 * 토큰 엔드포인트 응답의 Content-Type 이 판정을 바꾸지 않는다 — 코드 칸은 본문이 정한다(.claude/rules/security.md 「OAuth error
 * code」 — 어느 상태에서든 코드 칸에 싣는다).
 *
 * <ul>
 *   <li>C-T1 200 이 아닌 상태: 본문이 JSON 객체면 그 {@code error} 를 기존 규칙({@link OAuthErrorCode})으로 코드 칸에 싣는다 —
 *       Content-Type 이 무엇이든, 헤더가 없어도.
 *   <li>C-T2 200 의 본문이 JSON 객체이고 {@code error} 가 null 도 "" 도 아니면 그것을 실은 400 처럼 실패한다 — Content-Type 이
 *       무엇이든.
 *   <li>C-T3 그 밖의 200 은 미디어 타입(첫 {@code ;} 앞 · 앞뒤 공백 뺌 · ASCII 대소문자 무시)이 정확히 {@code application/json} 일
 *       때만 성공한다 — 아니면 코드 없는 인증 오류이고 메시지는 {@value #SUFFIX} 로 끝난다(받은 값은 싣지 않는다).
 * </ul>
 *
 * <p>수정 전(main 9b1b097d) 실측: a2 · a3 · b2 · c1 · d1 이 네 경로 모두 코드 null 이었다 — Nimbus 의 {@code ErrorObject.parse} 가
 * JSON 이 아닌 Content-Type 의 본문을 읽지 않는다. 경로: P1 {@code clientCredentialsToken} · P2 {@link ClientCredentialsTokenProvider} ·
 * P3 {@code refresh} · P4 {@code exchangeCode}.
 */
class TokenContentTypeTest {
  private static final String SUFFIX = "token response Content-Type is not application/json";
  private static final String ERR = "{\"error\":\"invalid_grant\",\"error_description\":\"x\"}";
  private static final String TOK = "{\"access_token\":\"t\",\"token_type\":\"Bearer\",\"expires_in\":60}";
  private static final String VERIFIER = "ocelotverifier".repeat(3) + "xx";

  /** 칸 하나 — {@code type} 이 null 이면 Content-Type 헤더를 달지 않는다. {@code code} 가 null 이고 {@code ok} 가 거짓이면 d2 · d4 꼴. */
  private record Cell(String id, int status, String type, String body, boolean ok, String code) {}

  private static final List<Cell> CELLS = List.of(
      new Cell("a1", 400, "application/json", ERR, false, "invalid_grant"),
      new Cell("a2", 400, "text/plain", ERR, false, "invalid_grant"),
      new Cell("a3", 400, null, ERR, false, "invalid_grant"),
      new Cell("b2", 201, "text/plain", ERR, false, "invalid_grant"),
      new Cell("c1", 503, "text/plain", ERR, false, "invalid_grant"),
      new Cell("d1", 200, "text/plain", ERR, false, "invalid_grant"),
      new Cell("d2", 200, "text/plain", TOK, false, null),
      new Cell("d3", 200, "application/json; charset=utf-8", TOK, true, null),
      new Cell("d4", 200, null, TOK, false, null),
      new Cell("d0", 200, "application/json", TOK, true, null));

  private interface Call {
    String run(AuthClient auth);
  }

  private static final Map<String, Call> PATHS = new LinkedHashMap<>();

  static {
    PATHS.put("P1 clientCredentialsToken", auth -> auth.clientCredentialsToken().getAccessToken());
    PATHS.put("P2 ClientCredentialsTokenProvider",
        auth -> new ClientCredentialsTokenProvider(auth, Clock.systemUTC(), Duration.ofSeconds(30)).getAccessToken());
    PATHS.put("P3 refresh", auth -> auth.refresh("rt-value").getAccessToken());
    PATHS.put("P4 exchangeCode",
        auth -> auth.exchangeCode("code-value", URI.create("https://app.example/cb"), VERIFIER).getAccessToken());
  }

  private HttpServer server;
  private ExecutorService handlers;
  private volatile Cell reply;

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
    byte[] bytes = r.body().getBytes(StandardCharsets.UTF_8);
    if (r.type() != null) ex.getResponseHeaders().add("Content-Type", r.type());
    ex.sendResponseHeaders(r.status(), bytes.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(bytes);
    }
  }

  private AuthClient auth() {
    KeycloakConfig c = KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .realm("r").clientId("app").clientSecret("zebrasecretjk".toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).build();
    return new AuthClient(c, OidcMetadata.forRealm(c));
  }

  /** 칸 하나의 판정 — 맞으면 null, 아니면 무엇이 틀렸는지. */
  private static String verdict(Cell cell, String token, RuntimeException thrown) {
    if (cell.ok()) {
      return "t".equals(token) && thrown == null ? null : "성공(토큰 t)이어야 한다 — token=" + token + " · " + thrown;
    }
    if (!(thrown instanceof KeycloakAuthException e)) return "KeycloakAuthException 이어야 한다 — " + thrown + " · token=" + token;
    if (!Objects.equals(cell.code(), e.getError())) return "코드 " + e.getError() + " ≠ " + cell.code() + " (" + e.getMessage() + ")";
    if (cell.code() == null && (e.getMessage() == null || !e.getMessage().endsWith(SUFFIX))) {
      return "메시지가 「" + SUFFIX + "」 로 끝나야 한다 — " + e.getMessage();
    }
    return null;
  }

  @Test void theTokenEndpointsContentType_neverDecidesTheCode() {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Map.Entry<String, Call> path : PATHS.entrySet()) {
      for (Cell cell : CELLS) {
        reply = cell;
        String token = null;
        RuntimeException thrown = null;
        try {
          token = path.getValue().run(auth());
        } catch (RuntimeException e) {
          thrown = e;
        }
        String bad = verdict(cell, token, thrown);
        String label = path.getKey() + " " + cell.id();
        table.add(label + (bad == null ? " ok" : " WRONG — " + bad));
        if (bad != null) wrong.add(label + ": " + bad);
      }
    }
    System.out.println("[TokenContentTypeTest]\n  " + String.join("\n  ", table));
    assertTrue(wrong.isEmpty(), () -> wrong.size() + " cells wrong:\n" + String.join("\n", wrong));
  }

  /** 미디어 타입 판정의 경계 — 첫 {@code ;} 앞만 · 앞뒤 SP/HTAB 만 뺀다 · ASCII 대소문자만 무시한다(유니코드 접기로 맞는 글자는 다르다). */
  @Test void theMediaTypeRule_isExactAndAsciiOnly() {
    List<String> wrong = new ArrayList<>();
    for (String yes : new String[] {"application/json", "Application/JSON", "application/json;charset=utf-8",
        " application/json\t; charset=x", "application/json;"}) {
      if (!TokenResponses.isJsonMediaType(yes)) wrong.add("받아야 한다: [" + yes + "]");
    }
    for (String no : new String[] {"text/plain", "application/jsonx", "application/problem+json", "text/json",
        "application/json, text/plain", "applıcation/json", "application/jſon", "\u000Bapplication/json", "", ";"}) {
      if (TokenResponses.isJsonMediaType(no)) wrong.add("거부해야 한다: [" + no + "]");
    }
    if (TokenResponses.isJsonMediaType(null)) wrong.add("거부해야 한다: 헤더 없음");
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  /** 본문이 없는 응답(송신기는 빈 본문을 null 로 둔다) — 200 이 아닌 상태는 코드 없는 그 상태의 오류, 200 은 오류 응답이 아니다. */
  @Test void anEmptyBody_isAnErrorOnlyByItsStatus() {
    com.nimbusds.oauth2.sdk.ErrorObject noContent = TokenResponses.tokenError(new HTTPResponse(204));
    assertTrue(noContent != null && noContent.getCode() == null && noContent.getHTTPStatusCode() == 204, String.valueOf(noContent));
    assertNull(TokenResponses.tokenError(new HTTPResponse(200)));
  }
}
