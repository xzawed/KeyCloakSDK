package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * introspection 응답도 토큰 엔드포인트의 Content-Type 규칙을 따른다(.claude/rules/security.md 「OAuth error code」 · 묶음 q 계약 C-I) —
 * {@link TokenContentTypeTest} 의 introspection 판.
 *
 * <ul>
 *   <li>I1 200 이 아닌 상태: 본문이 JSON 객체면 그 {@code error} 를 기존 규칙({@link OAuthErrorCode} — 보낸 비밀은 클라이언트 시크릿과
 *       introspect 한 토큰)으로 코드 칸에 싣는다 — Content-Type 이 무엇이든, 헤더가 없어도.
 *   <li>I2 200 의 본문이 JSON 객체이고 {@code error} 가 null 도 "" 도 아니면 그것을 실은 400 처럼 실패한다 — Content-Type 이 무엇이든.
 *   <li>I3 그 밖의 200 은 미디어 타입이 정확히 {@code application/json} 일 때만 introspection 결과다 — 아니면 코드 없는 인증 오류이고
 *       메시지는 {@value #SUFFIX} 로 끝난다(받은 값은 싣지 않는다).
 * </ul>
 *
 * <p>수정 전(main 7d942fe2) 실측: a2 · a3 · a4 · b2 · c1 · d1 이 코드 null 이었고(Nimbus 의 {@code ErrorObject.parse} 가 JSON 이 아닌
 * Content-Type 의 본문을 읽지 않는다), 200 의 거부는 「Introspection request error」 였다.
 */
class IntrospectionContentTypeTest {
  private static final String SUFFIX = "introspection response Content-Type is not application/json";
  private static final String SECRET = "zebrasecretjk";
  private static final String ERR = "{\"error\":\"invalid_client\",\"error_description\":\"x\"}";
  private static final String ACTIVE = "{\"active\":true,\"sub\":\"u1\"}";
  private static final String ECHO = "{\"error\":\"" + SECRET + "\"}";

  /** 칸 하나 — {@code type} 이 null 이면 Content-Type 헤더를 달지 않는다. {@code ok} 면 active=true, 아니면 {@code code}(null 이면 거부). */
  private record Cell(String id, int status, String type, String body, boolean ok, String code) {}

  private static final List<Cell> CELLS = List.of(
      new Cell("a1", 400, "application/json", ERR, false, "invalid_client"),
      new Cell("a2", 400, "text/plain", ERR, false, "invalid_client"),
      new Cell("a3", 400, null, ERR, false, "invalid_client"),
      new Cell("a4", 401, "text/plain", ERR, false, "invalid_client"),
      new Cell("b2", 201, "text/plain", ERR, false, "invalid_client"),
      new Cell("c1", 503, "text/plain", ERR, false, "invalid_client"),
      new Cell("d1", 200, "text/plain", ERR, false, "invalid_client"),
      new Cell("d0", 200, "application/json", ACTIVE, true, null),
      new Cell("d3", 200, "application/json; charset=utf-8", ACTIVE, true, null),
      new Cell("d8", 200, "APPLICATION/JSON", ACTIVE, true, null),
      new Cell("d2", 200, "text/plain", ACTIVE, false, null),
      new Cell("d7", 200, "text/html", ACTIVE, false, null),
      new Cell("d4", 200, null, ACTIVE, false, null),
      new Cell("d9", 200, "application/jsonx", ACTIVE, false, null),
      new Cell("d10", 200, "text/plain;charset=application/json", ACTIVE, false, null),
      new Cell("d5", 200, "text/plain", "error=invalid_client", false, null),
      new Cell("d6", 200, "application/x-www-form-urlencoded", "active=true&sub=u1", false, null),
      new Cell("e4", 400, "text/plain", ECHO, false, null),
      new Cell("e2", 200, "text/plain", ECHO, false, null));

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
        .realm("r").clientId("app").clientSecret(SECRET.toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).build();
    return new AuthClient(c, OidcMetadata.forRealm(c));
  }

  /** 오류의 모든 표현 — 메시지 · toString · 코드 · 원인 사슬까지 찍은 스택 트레이스. */
  private static String rendered(Throwable e) {
    StringWriter trace = new StringWriter();
    e.printStackTrace(new PrintWriter(trace));
    String code = e instanceof KeycloakAuthException a ? a.getError() : null;
    return e.getMessage() + "\n" + e + "\n" + code + "\n" + trace;
  }

  /** 칸 하나의 판정 — 맞으면 null, 아니면 무엇이 틀렸는지. */
  private static String verdict(Cell cell, IntrospectionResult result, RuntimeException thrown) {
    if (cell.ok()) {
      return result != null && result.isActive() && thrown == null ? null
          : "성공(active=true)이어야 한다 — result=" + (result == null ? null : result.isActive()) + " · " + thrown;
    }
    if (!(thrown instanceof KeycloakAuthException e)) {
      return "KeycloakAuthException 이어야 한다 — " + thrown + " · active=" + (result == null ? null : result.isActive());
    }
    if (!Objects.equals(cell.code(), e.getError())) return "코드 " + e.getError() + " ≠ " + cell.code() + " (" + e.getMessage() + ")";
    if (cell.body().contains(SECRET)) {
      return rendered(e).contains(SECRET) ? "시크릿이 오류의 표현에 찍혔다 — " + e.getMessage() : null;
    }
    if (cell.code() == null && (e.getMessage() == null || !e.getMessage().endsWith(SUFFIX))) {
      return "메시지가 「" + SUFFIX + "」 로 끝나야 한다 — " + e.getMessage();
    }
    return null;
  }

  @Test void theIntrospectionContentType_neverDecidesTheCode() {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Cell cell : CELLS) {
      reply = cell;
      IntrospectionResult result = null;
      RuntimeException thrown = null;
      try {
        result = auth().introspect("tok");
      } catch (RuntimeException e) {
        thrown = e;
      }
      String bad = verdict(cell, result, thrown);
      table.add(cell.id() + (bad == null ? " ok" : " WRONG — " + bad));
      if (bad != null) wrong.add(cell.id() + ": " + bad);
    }
    System.out.println("[IntrospectionContentTypeTest]\n  " + String.join("\n  ", table));
    assertTrue(wrong.isEmpty(), () -> wrong.size() + " cells wrong:\n" + String.join("\n", wrong));
  }
}
