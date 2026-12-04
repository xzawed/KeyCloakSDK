package io.github.xzawed.keycloak.admin;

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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * admin 의 자기 그랜트도 토큰 엔드포인트의 Content-Type 규칙을 따른다(.claude/rules/security.md 「OAuth error code」 · 묶음 q 계약 C-G) —
 * auth 레인 {@code TokenContentTypeTest} 의 admin 판.
 *
 * <ul>
 *   <li>200 이 아닌 상태 · {@code error} 를 실은 200: 그 본문의 {@code error} 를 기존 규칙({@link OAuthErrorCode})으로 코드 칸에 싣는다 —
 *       Content-Type 이 무엇이든.
 *   <li>그 밖의 200 은 미디어 타입이 정확히 {@code application/json} 일 때만 토큰이다 — 아니면 코드 없는 인증 오류이고 메시지는
 *       {@value #SUFFIX} 로 끝난다(받은 값은 싣지 않는다).
 *   <li>거부한 그랜트는 admin 요청을 하나도 보내지 않는다.
 * </ul>
 *
 * <p>수정 전(main 7d942fe2) 실측: g1 · g2 · g4 · g8 이 「admin token request failed: HTTP 200 (unusable token response)」 였다.
 */
class AdminGrantContentTypeTest {
  private static final String SUFFIX = "token response Content-Type is not application/json";
  private static final String SECRET = "zebrasecretjk";
  private static final String TOKEN_PATH = "/realms/r/protocol/openid-connect/token";
  private static final String TOK = "{\"access_token\":\"eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln\","
      + "\"token_type\":\"Bearer\",\"expires_in\":300}";
  private static final String ERR = "{\"error\":\"invalid_client\"}";
  private static final String ECHO = "{\"error\":\"" + SECRET + "\"}";

  /** 칸 하나 — {@code type} 이 null 이면 Content-Type 헤더를 달지 않는다. {@code ok} 면 admin 요청이 나가 성공, 아니면 {@code code}. */
  private record Cell(String id, int status, String type, String body, boolean ok, String code) {}

  private static final List<Cell> CELLS = List.of(
      new Cell("g0", 200, "application/json", TOK, true, null),
      new Cell("g3", 200, "application/json; charset=utf-8", TOK, true, null),
      new Cell("g1", 200, "text/plain", TOK, false, null),
      new Cell("g2", 200, null, TOK, false, null),
      new Cell("g4", 200, "text/html", TOK, false, null),
      new Cell("g5", 200, "text/plain", ERR, false, "invalid_client"),
      new Cell("g6", 400, "text/plain", ERR, false, "invalid_client"),
      new Cell("g7", 200, "text/plain", ECHO, false, null),
      new Cell("g8", 200, "text/plain;charset=application/json", TOK, false, null));

  private HttpServer server;
  private ExecutorService handlers;
  private volatile Cell reply;
  private final AtomicInteger adminHits = new AtomicInteger();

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
    String path = ex.getRequestURI().getPath();
    if (path.equals(TOKEN_PATH)) {
      Cell r = reply;
      send(ex, r.status(), r.type(), r.body());
    } else if (path.startsWith("/admin/realms/r/users")) {
      adminHits.incrementAndGet();
      send(ex, 200, "application/json", "[]");
    } else {
      send(ex, 404, "application/json", "{\"error\":\"not found\"}");
    }
  }

  private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    if (type != null) ex.getResponseHeaders().add("Content-Type", type);
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(bytes);
    }
  }

  private AdminClient admin() {
    return new AdminClient(KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .realm("r").clientId("app").clientSecret(SECRET.toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).build());
  }

  /** 오류의 모든 표현 — 메시지 · toString · 코드 · 원인 사슬까지 찍은 스택 트레이스. */
  private static String rendered(Throwable e) {
    StringWriter trace = new StringWriter();
    e.printStackTrace(new PrintWriter(trace));
    String code = e instanceof KeycloakAuthException a ? a.getError() : null;
    return e.getMessage() + "\n" + e + "\n" + code + "\n" + trace;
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
    if (cell.body().contains(SECRET)) {
      return rendered(e).contains(SECRET) ? "시크릿이 오류의 표현에 찍혔다 — " + e.getMessage() : null;
    }
    if (cell.code() == null && (e.getMessage() == null || !e.getMessage().endsWith(SUFFIX))) {
      return "메시지가 「" + SUFFIX + "」 로 끝나야 한다 — " + e.getMessage();
    }
    return null;
  }

  @Test void theAdminGrantContentType_neverDecidesTheCode_andARefusedGrantSendsNoAdminRequest() {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Cell cell : CELLS) {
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
    System.out.println("[AdminGrantContentTypeTest]\n  " + String.join("\n  ", table));
    assertTrue(wrong.isEmpty(), () -> wrong.size() + " cells wrong:\n" + String.join("\n", wrong));
  }

  /**
   * admin 모듈의 미디어 타입 판정 — auth 모듈 {@code TokenResponses.isJsonMediaType} 의 쌍둥이라(두 모듈은 서로를 모른다 — §4) 같은 경계
   * 칸을 여기서도 잰다: 첫 {@code ;} 앞만 · 앞뒤 SP/HTAB 만 뺀다 · ASCII 대소문자만 무시한다.
   */
  @Test void theAdminGrantContentTypeRule_isTheTokenRule() {
    List<String> wrong = new ArrayList<>();
    for (String yes : new String[] {"application/json", "Application/JSON", "application/json;charset=utf-8",
        " application/json\t; charset=x", "application/json;"}) {
      if (!TokenResponseGuard.isJsonMediaType(yes)) wrong.add("받아야 한다: [" + yes + "]");
    }
    for (String no : new String[] {"text/plain", "application/jsonx", "application/problem+json", "text/json",
        "application/json, text/plain", "applıcation/json", "application/jſon", "\u000Bapplication/json", "", ";",
        "text/plain;charset=application/json"}) {
      if (TokenResponseGuard.isJsonMediaType(no)) wrong.add("거부해야 한다: [" + no + "]");
    }
    if (TokenResponseGuard.isJsonMediaType(null)) wrong.add("거부해야 한다: 헤더 없음");
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }
}
