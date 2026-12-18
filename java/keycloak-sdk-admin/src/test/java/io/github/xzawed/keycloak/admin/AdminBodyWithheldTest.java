package io.github.xzawed.keycloak.admin;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAdminException;
import io.github.xzawed.keycloak.core.exception.KeycloakConflictException;
import io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * admin 자원 응답의 오류 본문을 {@code keycloakError} 로 싣는 레인 — 그 본문이 그 요청이 보낸 bearer 를 되울리면(그대로 품으면) 본문 대신
 * 상수 {@value #WITHHELD} 를 싣고, SDK 오류에서 닿는 어느 것(메시지 · 문자열 꼴 · 원인 사슬의 메시지와 필드 · 쥔 {@code Response} 의 본문)
 * 에도 그 토큰이 남지 않는다(등록부 error-message-surface-unspecified 의 서버 본문 갈래). 그 밖의 본문은 오늘 그대로 싣는다(대조).
 *
 * <p>{@code sent} 는 그 응답을 받은 요청이 {@code Authorization: Bearer <sent>} 에 실은 값이다 — 서버가 받은 머리에서 확인한다. 실패
 * 메시지는 토큰을 찍지 않는다({@code ***}). 네트워크는 루프백만.
 */
class AdminBodyWithheldTest {
  private static final String WITHHELD = "response body withheld";
  private static final String CONTROL = "{\"errorMessage\":\"User exists with same username\"}";
  /** 그 대조 본문에 오늘(main 94d5d6a4) 실리는 keycloakError — 실측. */
  private static final String CONTROL_CREATE_409 = "Create method returned status Conflict (Code: 409); expected status: "
      + "Created (201). ErrorMessage: User exists with same username";

  /** 토큰 엔드포인트가 내준 access token — b64token 문법 안의 무작위 값. */
  private final String issued = "tok." + HexFormat.of().formatHex(new SecureRandom().generateSeed(16));

  private HttpServer server;
  private volatile int status;
  private volatile String contentType;
  private volatile String body;
  /** admin 요청이 실은 Authorization 머리. */
  private final List<String> sentHeaders = new CopyOnWriteArrayList<>();

  /** 칸 모두가 쓰는 클라이언트 하나 — 토큰은 한 번 받고 연결은 풀에서 다시 쓴다(새 연결을 덜 연다). */
  private AdminClient admin;

  @BeforeEach void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", this::answer);
    server.start();
    admin = new AdminClient(KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .realm("r").clientId("app").clientSecret("s3cr3t".toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).build());
  }

  @AfterEach void stop() {
    admin.close();
    server.stop(0);
  }

  private void answer(HttpExchange ex) throws IOException {
    ex.getRequestBody().readAllBytes();
    if (ex.getRequestURI().getRawPath().endsWith("/protocol/openid-connect/token")) {
      send(ex, 200, "application/json",
          "{\"access_token\":\"" + issued + "\",\"token_type\":\"Bearer\",\"expires_in\":300}");
      return;
    }
    sentHeaders.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
    send(ex, status, contentType, body);
  }

  private static void send(HttpExchange ex, int status, String contentType, String body) throws IOException {
    byte[] bytes = body.getBytes(UTF_8);
    ex.getResponseHeaders().add("Content-Type", contentType);
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  private Throwable attempt(int status, String contentType, String body, Consumer<AdminClient> call) {
    this.status = status;
    this.contentType = contentType;
    this.body = body;
    sentHeaders.clear();
    try {
      call.accept(admin);
      return null;
    } catch (Throwable t) {
      return t;
    }
  }

  private static UserRepresentation user() {
    UserRepresentation u = new UserRepresentation();
    u.setUsername("alice");
    return u;
  }

  /** 토큰을 지운 꼴 — 실패 메시지에 토큰을 찍지 않는다. */
  private String masked(Object o) {
    return String.valueOf(o).replace(issued, "***");
  }

  /**
   * SDK 오류에서 닿는 문자열 전부 — 메시지 · toString · printStackTrace · 원인 사슬(원인 · suppressed) 각각의 메시지와 필드(문자열 ·
   * toString) · 쥔 {@code Response} 의 본문 · {@code getKeycloakError()}.
   */
  private static String reachable(Throwable thrown) {
    StringBuilder text = new StringBuilder();
    StringWriter trace = new StringWriter();
    thrown.printStackTrace(new PrintWriter(trace, true));
    text.append(thrown).append('\n').append(trace).append('\n');
    if (thrown instanceof KeycloakAdminException e) text.append(e.getKeycloakError()).append('\n');
    for (Throwable t : AdminTokenEchoTest.graph(thrown)) {
      text.append(t.getMessage()).append('\n').append(t.getLocalizedMessage()).append('\n');
      for (Class<?> k = t.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
        for (Field f : k.getDeclaredFields()) {
          if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
          try {
            f.setAccessible(true);
            Object value = f.get(t);
            if (value instanceof String || value instanceof CharSequence) text.append(value).append('\n');
          } catch (RuntimeException | IllegalAccessException inaccessible) {
            // 모듈이 막은 필드 — 아래 Response 본문 읽기가 그 길을 따로 본다
          }
        }
      }
      if (t instanceof WebApplicationException w && w.getResponse() != null) {
        try {
          text.append(w.getResponse().readEntity(String.class)).append('\n');
        } catch (RuntimeException unreadable) {
          text.append("(unreadable)\n");
        }
      }
    }
    return text.toString();
  }

  /** 본문이 보낸 bearer 를 품으면 — 그 클래스와 상태의 admin 오류, keycloakError 는 상수, 닿는 어디에도 토큰이 없다. */
  private void expectWithheld(List<String> wrong, String label, Throwable thrown, Class<?> type, int expectStatus) {
    if (!sentHeaders.contains("Bearer " + issued)) {
      wrong.add(label + ": admin 요청이 발급된 bearer 를 싣지 않았다 — " + masked(sentHeaders));
      return;
    }
    if (!type.isInstance(thrown) || ((KeycloakAdminException) thrown).getStatus() != expectStatus) {
      wrong.add(label + ": " + type.getSimpleName() + "(" + expectStatus + ") 가 아니다 — " + masked(thrown));
      return;
    }
    KeycloakAdminException e = (KeycloakAdminException) thrown;
    if (!WITHHELD.equals(e.getKeycloakError())) {
      wrong.add(label + ": keycloakError 가 상수가 아니다 — " + masked(e.getKeycloakError()));
    }
    String text = reachable(thrown);
    if (text.contains(issued)) wrong.add(label + ": SDK 오류에서 닿는 문자열이 보낸 bearer(***)를 품는다");
    for (Throwable t : AdminTokenEchoTest.graph(thrown)) {
      String handle = AdminTokenEchoTest.responseHandle(t);
      if (handle != null) wrong.add(label + ": 원인 사슬에서 Response 에 닿는다 — " + handle);
    }
  }

  @Test void bearerEchoingErrorBody_isWithheld_andControlIsCarried() {
    List<String> wrong = new ArrayList<>();

    // (a) 타입 있는 파사드 읽기 — Keycloak 모양 본문이 bearer 를 되울린다
    String echo = "{\"errorMessage\":\"bad token " + issued + "\"}";
    expectWithheld(wrong, "a · users.get 404", attempt(404, "application/json", echo, a -> a.users().get("x")),
        KeycloakNotFoundException.class, 404);
    // (a) 타입 있는 파사드 쓰기 — 409 가 bearer 를 되울린다
    expectWithheld(wrong, "a · users.create 409", attempt(409, "application/json", echo, a -> a.users().create(user())),
        KeycloakConflictException.class, 409);
    // (a) 되울림이 본문 한가운데 — 앞뒤가 붙어 있어도 포함이면 보류
    expectWithheld(wrong, "a · users.update 400",
        attempt(400, "application/json", "{\"error\":\"x" + issued + "y\"}", a -> a.users().update("x", user())),
        KeycloakAdminException.class, 400);
    // (b) JSON 이 아닌 5xx 본문이 bearer 를 품는다
    expectWithheld(wrong, "b · users.get 500 text",
        attempt(500, "text/plain", "upstream failure: Authorization: Bearer " + issued, a -> a.users().get("x")),
        KeycloakAdminException.class, 500);

    // (e) 대조 — 토큰을 품지 않은 409 는 오늘 그대로(본문 원문 · 원인은 그 WebApplicationException)
    Throwable control = attempt(409, "application/json", CONTROL, a -> a.users().create(user()));
    if (!(control instanceof KeycloakConflictException c)) {
      wrong.add("e · users.create 409 control: KeycloakConflictException 이 아니다 — " + masked(control));
    } else {
      // create 의 409 는 admin-client 의 CreatedResponseUtil 이 본문을 읽고 그 errorMessage 를 메시지에 싣는다 — 오늘 그 메시지가 실린다
      if (!CONTROL_CREATE_409.equals(c.getKeycloakError())) {
        wrong.add("e · control: 오늘 그대로가 아니다 — " + masked(c.getKeycloakError()));
      }
      if (!(c.getCause() instanceof WebApplicationException)) {
        wrong.add("e · control: 원인이 WebApplicationException 그대로가 아니다 — " + masked(c.getCause()));
      }
      if (!"Keycloak admin error (HTTP 409)".equals(c.getMessage())) wrong.add("e · control: 메시지 — " + c.getMessage());
    }
    // (e) 대조 — 같은 본문을 읽기의 409 로: 본문 원문이 그대로
    Throwable read409 = attempt(409, "application/json", CONTROL, a -> a.users().get("x"));
    if (!(read409 instanceof KeycloakConflictException r) || !CONTROL.equals(r.getKeycloakError())) {
      wrong.add("e · users.get 409 control: 본문 원문이 그대로 실리지 않았다 — " + masked(read409));
    }
    // (e) 대조 — 토큰의 일부만(앞 절반) 품은 본문은 포함이 아니다 → 그대로
    String half = issued.substring(0, issued.length() / 2);
    String partial = "{\"errorMessage\":\"bad token " + half + "\"}";
    Throwable near = attempt(404, "application/json", partial, a -> a.users().get("x"));
    if (!(near instanceof KeycloakNotFoundException n) || !partial.equals(n.getKeycloakError())) {
      wrong.add("e · partial token: 그대로 실리지 않았다 — " + masked(near));
    }

    assertTrue(wrong.isEmpty(), () -> wrong.size() + " 건:\n" + String.join("\n", wrong));
  }

  /** 대조 — 파사드 밖의 변환(보낸 bearer 를 모른다)은 오늘 그대로다. */
  @Test void translateWithoutFacadeCall_carriesBodyAsToday() {
    KeycloakAdminException e = AdminExceptions.translate(new WebApplicationException("plain message", 500));
    assertEquals("plain message", e.getKeycloakError());
  }
}
