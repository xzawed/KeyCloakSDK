package io.github.xzawed.keycloak.admin;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAdminException;
import io.github.xzawed.keycloak.core.exception.KeycloakConflictException;
import io.github.xzawed.keycloak.core.exception.KeycloakForbiddenException;
import io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException;
import io.github.xzawed.keycloak.core.exception.KeycloakTransportException;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;

/**
 * 클라이언트 역할 · 시크릿과 사용자의 클라이언트 역할 매핑 · 자격 · 세션 열다섯이 실제로 보내는 요청 — 동사 · 날것 대상(쿼리 포함) · 본문 — 과
 * 읽은 값, 상태 → SDK 예외, 역할 목록이 비었거나 null 일 때, 그리고 비밀번호 · 시크릿이 예외 문자열로 새지 않는지. 서버는 JDK HttpServer 로
 * 토큰 요청을 세고 admin 요청을 적은 뒤 {@link #status} · {@link #answer} 로 답한다({@link #answer} 가 null 이면 본문 없는 204).
 */
class AdminClientRolesCredentialsWireTest {
  private static final byte[] TOKEN =
      "{\"access_token\":\"good\",\"token_type\":\"Bearer\",\"expires_in\":300}".getBytes(UTF_8);
  private static final String CLIENTS = "/admin/realms/r/clients/";
  private static final String USERS = "/admin/realms/r/users/";
  private static final String ROLE = "{\"id\":\"rid\",\"name\":\"reader\",\"composite\":false}";
  private static final String FAKE_PASSWORD = "fake-password-for-tests";
  private static final String FAKE_SECRET = "fake-secret-for-tests";
  private static final ObjectMapper JSON = new ObjectMapper();

  /** 메서드 하나 — 보내야 할 「동사 날것-대상」 · 본문(JSON, 없으면 빈 문자열) · 서버의 답(null 이면 204) · 부르기와 읽은 값. */
  private record Wire(String request, String body, String answer, Object value, Function<AdminClient, Object> call) {}

  private static Function<AdminClient, Object> writes(Consumer<AdminClient> call) {
    return admin -> {
      call.accept(admin);
      return null;
    };
  }

  private static RoleRepresentation role(String id, String name) {
    RoleRepresentation r = new RoleRepresentation();
    r.setId(id);
    r.setName(name);
    return r;
  }

  private static List<RoleRepresentation> reader() {
    return List.of(role("rid", "reader"));
  }

  private static List<String> names(List<RoleRepresentation> roles) {
    return roles.stream().map(r -> r.getId() + "=" + r.getName()).toList();
  }

  private static final Map<String, Wire> METHODS = new LinkedHashMap<>();

  static {
    METHODS.put("clients.roles", new Wire("GET " + CLIENTS + "c1/roles", "", "[" + ROLE + "]", List.of("rid=reader"),
        a -> names(a.clients().roles("c1"))));
    METHODS.put("clients.getRole", new Wire("GET " + CLIENTS + "c1/roles/a%2Fb%20role", "", ROLE, "reader",
        a -> a.clients().getRole("c1", "a/b role").getName()));
    METHODS.put("clients.createRole", new Wire("POST " + CLIENTS + "c1/roles", "{\"name\":\"reader\",\"composite\":false}", null, null,
        writes(a -> a.clients().createRole("c1", role(null, "reader")))));
    // 이름 바꾸기 — 경로는 지금 이름, 본문은 새 이름이다
    METHODS.put("clients.updateRole", new Wire("PUT " + CLIENTS + "c1/roles/old",
        "{\"id\":\"rid\",\"name\":\"new\",\"composite\":false}", null, null,
        writes(a -> a.clients().updateRole("c1", "old", role("rid", "new")))));
    METHODS.put("clients.deleteRole", new Wire("DELETE " + CLIENTS + "c1/roles/reader", "", null, null,
        writes(a -> a.clients().deleteRole("c1", "reader"))));
    METHODS.put("clients.getSecret", new Wire("GET " + CLIENTS + "c1/client-secret", "",
        "{\"type\":\"secret\",\"value\":\"" + FAKE_SECRET + "\"}", FAKE_SECRET, a -> a.clients().getSecret("c1").getValue()));
    METHODS.put("clients.regenerateSecret", new Wire("POST " + CLIENTS + "c1/client-secret", "",
        "{\"type\":\"secret\",\"value\":\"" + FAKE_SECRET + "\"}", FAKE_SECRET,
        a -> a.clients().regenerateSecret("c1").getValue()));
    METHODS.put("users.clientRoles", new Wire("GET " + USERS + "u1/role-mappings/clients/c1", "", "[" + ROLE + "]",
        List.of("rid=reader"), a -> names(a.users().clientRoles("u1", "c1"))));
    METHODS.put("users.addClientRoles", new Wire("POST " + USERS + "u1/role-mappings/clients/c1", "[" + ROLE + "]", null,
        null, writes(a -> a.users().addClientRoles("u1", "c1", reader()))));
    METHODS.put("users.removeClientRoles", new Wire("DELETE " + USERS + "u1/role-mappings/clients/c1", "[" + ROLE + "]",
        null, null, writes(a -> a.users().removeClientRoles("u1", "c1", reader()))));
    METHODS.put("users.resetPassword", new Wire("PUT " + USERS + "u1/reset-password",
        "{\"type\":\"password\",\"value\":\"" + FAKE_PASSWORD + "\",\"temporary\":true}", null, null,
        writes(a -> a.users().resetPassword("u1", FAKE_PASSWORD, true))));
    METHODS.put("users.credentials", new Wire("GET " + USERS + "u1/credentials", "",
        "[{\"id\":\"k1\",\"type\":\"password\",\"createdDate\":1}]", List.of("k1=password"),
        a -> a.users().credentials("u1").stream().map(c -> c.getId() + "=" + c.getType()).toList()));
    METHODS.put("users.deleteCredential", new Wire("DELETE " + USERS + "u1/credentials/k1", "", null, null,
        writes(a -> a.users().deleteCredential("u1", "k1"))));
    METHODS.put("users.sessions", new Wire("GET " + USERS + "u1/sessions", "",
        "[{\"id\":\"s1\",\"userId\":\"u1\",\"clients\":{\"c1\":\"app\"},\"transientUser\":false}]", List.of("s1=u1"),
        a -> a.users().sessions("u1").stream().map(s -> s.getId() + "=" + s.getUserId()).toList()));
    METHODS.put("users.logout", new Wire("POST " + USERS + "u1/logout", "", null, null, writes(a -> a.users().logout("u1"))));
  }

  /** 역할 배열을 본문으로 보내는 넷. */
  private static final Map<String, BiConsumer<AdminClient, List<RoleRepresentation>>> ROLE_WRITES =
      new LinkedHashMap<>();

  static {
    ROLE_WRITES.put("addRealmRoles", (a, roles) -> a.users().addRealmRoles("u1", roles));
    ROLE_WRITES.put("removeRealmRoles", (a, roles) -> a.users().removeRealmRoles("u1", roles));
    ROLE_WRITES.put("addClientRoles", (a, roles) -> a.users().addClientRoles("u1", "c1", roles));
    ROLE_WRITES.put("removeClientRoles", (a, roles) -> a.users().removeClientRoles("u1", "c1", roles));
  }

  private HttpServer server;
  private final List<String> tokenRequests = new CopyOnWriteArrayList<>();
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private final List<String> bodies = new CopyOnWriteArrayList<>();
  private final List<String> lengths = new CopyOnWriteArrayList<>();
  private volatile int status = 200;
  private volatile String answer;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
      byte[] out;
      int code = 200;
      if (exchange.getRequestURI().getRawPath().endsWith("/protocol/openid-connect/token")) {
        tokenRequests.add(exchange.getRequestURI().toString());
        out = TOKEN;
      } else {
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
        bodies.add(body);
        lengths.add(String.valueOf(exchange.getRequestHeaders().getFirst("Content-Length")));
        out = answer == null ? null : answer.getBytes(UTF_8);
        code = out == null ? 204 : status;
      }
      if (out == null) {
        exchange.sendResponseHeaders(code, -1);
      } else {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, out.length);
        exchange.getResponseBody().write(out);
      }
      exchange.close();
    });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private AdminClient admin() {
    return new AdminClient(KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .realm("r").clientId("app").clientSecret("s3cr3t".toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).build());
  }

  private void clear() {
    tokenRequests.clear();
    requests.clear();
    bodies.clear();
    lengths.clear();
  }

  @Test
  void eachMethod_sendsItsRequestAndReadsTheAnswer() throws IOException {
    assertEquals(15, METHODS.size());
    try (AdminClient admin = admin()) {
      for (Map.Entry<String, Wire> m : METHODS.entrySet()) {
        Wire w = m.getValue();
        clear();
        answer = w.answer();
        Object got = w.call().apply(admin);
        assertEquals(List.of(w.request()), requests, m.getKey());
        if (w.body().isEmpty()) {
          assertEquals("", bodies.get(0), m.getKey());
        } else {
          assertEquals(JSON.readTree(w.body()), JSON.readTree(bodies.get(0)), m.getKey()); // 다른 멤버가 하나라도 있으면 다르다
        }
        assertEquals(w.value(), got, m.getKey());
      }
    }
  }

  /** 본문 없는 POST 둘은 admin-client 가 그 엔드포인트에 보내는 것과 같다 — {@code Content-Length: 0}. */
  @Test
  void bodylessPosts_sendTheContentLengthTheLibrarySends() {
    answer = "{\"type\":\"secret\"}";
    try (AdminClient admin = admin()) {
      admin.clients().regenerateSecret("c1");
      admin.users().logout("u1");
      admin.raw().realm("r").clients().get("c1").generateNewSecret();
      admin.raw().realm("r").users().get("u1").logout();
    }
    assertEquals(requests.subList(2, 4), requests.subList(0, 2));
    assertEquals(List.of("0", "0", "0", "0"), lengths);
  }

  /** 공개 클라이언트의 시크릿 — 서버는 {@code value} 없이 답한다. */
  @Test
  void getSecret_ofAPublicClient_hasNoValue() {
    answer = "{\"type\":\"secret\"}";
    try (AdminClient admin = admin()) {
      CredentialRepresentation secret = admin.clients().getSecret("c1");
      assertEquals("secret", secret.getType());
      assertNull(secret.getValue());
    }
  }

  /** 오류 상태는 열다섯 모두 그 상태의 SDK 예외이고(Location 없는 302 도 성공이 아니다) 요청은 하나다. */
  @Test
  void eachErrorStatus_isItsSdkExceptionOnEveryMethod() {
    Map<Integer, Class<?>> leaves = new LinkedHashMap<>();
    leaves.put(404, KeycloakNotFoundException.class);
    leaves.put(409, KeycloakConflictException.class);
    leaves.put(403, KeycloakForbiddenException.class);
    leaves.put(302, KeycloakAdminException.class);
    answer = "{\"error\":\"refused\"}";
    List<String> wrong = new ArrayList<>();
    try (AdminClient admin = admin()) {
      leaves.forEach((code, leaf) -> METHODS.forEach((name, w) -> {
        status = code;
        clear();
        Object got;
        try {
          got = w.call().apply(admin);
        } catch (RuntimeException e) {
          got = e;
        }
        if (got == null || got.getClass() != leaf || ((KeycloakAdminException) got).getStatus() != code
            || !requests.equals(List.of(w.request()))) {
          wrong.add(name + " " + code + " → " + got + " · " + requests);
        }
      }));
    }
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
  }

  /**
   * 빈 목록은 {@code []} 그대로 나간다 — Keycloak 26.6 은 회수({@code DELETE …/role-mappings/…})의 본문이 {@code null} 이거나 없으면 그
   * 사용자의 매핑을 <b>전부</b> 지우고 {@code []} 에는 아무것도 지우지 않는다(실측).
   */
  @Test
  void anEmptyRoleList_reachesTheWireAsAnEmptyArray() {
    try (AdminClient admin = admin()) {
      ROLE_WRITES.forEach((name, call) -> {
        clear();
        call.accept(admin, List.of());
        assertEquals(List.of("[]"), bodies, name);
      });
    }
  }

  /** null 목록은 토큰 그랜트보다 먼저 거부한다 — 예전 {@code removeRealmRoles(id, null)} 은 본문 없는 DELETE 로 나갔다(위의 전부 회수). */
  @Test
  void aNullRoleList_isRefusedBeforeAnyRequest() {
    try (AdminClient admin = admin()) {
      ROLE_WRITES.forEach((name, call) -> {
        KeycloakTransportException e =
            assertThrows(KeycloakTransportException.class, () -> call.accept(admin, null), name);
        assertEquals("role list is null", e.getMessage(), name);
        assertNull(e.getCause(), name);
      });
    }
    assertEquals(List.of(), requests);
    assertEquals(List.of(), tokenRequests);
  }

  /** 예외가 찍히는 꼴 전부 — toString · printStackTrace · 원인 사슬의 메시지. */
  private static String printed(Throwable thrown) {
    StringWriter text = new StringWriter();
    thrown.printStackTrace(new PrintWriter(text, true));
    for (Throwable t : AdminTokenEchoTest.graph(thrown)) text.append(t.toString()).append('\n').append(t.getMessage()).append('\n');
    return text.toString();
  }

  private KeycloakAdminException refusedReset(int code, String body) {
    status = code;
    answer = body;
    try (AdminClient admin = admin()) {
      return assertThrows(KeycloakAdminException.class, () -> admin.users().resetPassword("u1", FAKE_PASSWORD, false));
    }
  }

  @Test
  void aPolicyRefusal_doesNotQuoteThePassword() {
    String policy = "{\"error\":\"invalidPasswordMinLengthMessage\","
        + "\"error_description\":\"Invalid password: minimum length 8.\"}";
    KeycloakAdminException e = refusedReset(400, policy);
    assertEquals(400, e.getStatus());
    assertEquals(policy, e.getKeycloakError());
    assertFalse(printed(e).contains(FAKE_PASSWORD));
  }

  /**
   * 서버가 비밀번호를 되울린 500 — 예외가 찍히는 꼴에는 없다. ⚠️ {@code getKeycloakError()} 는 모든 admin 오류처럼 서버의 본문을 그대로
   * 싣는다 — 보류하는 것은 보낸 bearer 뿐이다({@code AdminBodyWithheldTest}).
   */
  @Test
  void aServerErrorEchoingThePassword_isNotPrintedByTheException() {
    for (String member : List.of("echo", "errorMessage")) {
      KeycloakAdminException e =
          refusedReset(500, "{\"error\":\"unknown_error\",\"" + member + "\":\"" + FAKE_PASSWORD + "\"}");
      assertEquals("Keycloak admin error (HTTP 500)", e.getMessage());
      assertFalse(printed(e).contains(FAKE_PASSWORD), () -> printed(e));
    }
  }

  /** 잘린 200 본문 — 결합의 파서는 본문을 메시지에 인용한다. 원인 사슬은 타입 이름과 프레임만 남긴다. */
  @Test
  void aTruncatedSecretAnswer_doesNotQuoteTheSecret() {
    List<Function<AdminClient, CredentialRepresentation>> reads =
        List.of(a -> a.clients().getSecret("c1"), a -> a.clients().regenerateSecret("c1"));
    for (String truncated : List.of("{\"type\":\"secret\",\"value\":\"" + FAKE_SECRET,
        "{\"type\":\"secret\",\"value\":\"" + FAKE_SECRET + "\"", "\"" + FAKE_SECRET + "\"")) {
      answer = truncated;
      try (AdminClient admin = admin()) {
        for (Function<AdminClient, CredentialRepresentation> read : reads) {
          Throwable thrown = assertThrows(RuntimeException.class, () -> read.apply(admin));
          assertInstanceOf(KeycloakTransportException.class, thrown);
          assertEquals("admin transport failure", thrown.getMessage());
          assertFalse(printed(thrown).contains(FAKE_SECRET), () -> printed(thrown));
          assertTrue(printed(thrown).contains("message withheld"), () -> printed(thrown));
        }
      }
    }
  }
}
