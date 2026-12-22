package io.github.xzawed.keycloak.admin;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakTransportException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * 호출자 값을 URL 경로에 넣는 파사드 메서드 열다섯(get · update · delete × users · clients · groups · roles(이름) · realms(realm 이름))은
 * 값 {@code .} · {@code ..} 를 admin 요청 전에 거부하고(전송 예외 · 아홉 언어 공통 문구 · 값을 인용하는 원인 없음), 그 밖의 값은 정확히
 * <b>한</b> 경로 조각으로 보낸다 — UTF-8 바이트 중 RFC 3986 unreserved({@code A-Z a-z 0-9 - . _ ~}) 밖은 전부 대문자 {@code %XX}(묶음 w).
 * 다른 레인에서는 {@code users.delete("..")} 가 HTTP 클라이언트의 점 조각 해석으로 {@code DELETE /admin/realms/<realm>/} 이 되어 실
 * Keycloak 26.6 이 realm 을 지웠다. 관계 일곱(realm 역할 매핑 셋 · 사용자의 그룹 · 가입 · 탈퇴 · 그룹 멤버)의 사용자 · 그룹 id 도 같은
 * 규칙이다 — 가입 · 탈퇴의 그룹 id 는 admin-client 의 {@code @PathParam} 이 아니라 SDK 가 지은 경로로 나간다({@link GroupMembership}).
 * 클라이언트 역할 · 시크릿과 사용자의 클라이언트 역할 · 자격 · 세션 열다섯도 같다(둘째 값: 역할 이름 · 클라이언트 id · 자격 id).
 *
 * <p>판정은 서버가 받은 <b>날것</b> 요청 대상(요청 줄의 것 — {@link java.net.URI#toString()})이다. 디코드 · 정규화한 경로로 비교하면 바로
 * 이 결함이 가려진다. 서버는 JDK HttpServer 로 토큰 요청과 admin 요청(메서드 · 날것 대상)을 적는다. GET 에는 {@code application/json}
 * 의 {@code {}} 를, 그 밖에는 204 를 답한다.
 */
class AdminPathSegmentTest {
  private static final String DOT_SEGMENT = "admin request failed: a path segment cannot be \".\" or \"..\"";
  private static final String UNENCODABLE = "admin request failed: a path segment has no valid UTF-8 encoding";
  private static final String NULL_SEGMENT = "admin request failed: a path segment cannot be null";
  private static final String REALM = "r";
  private static final byte[] TOKEN =
      "{\"access_token\":\"good\",\"token_type\":\"Bearer\",\"expires_in\":300}".getBytes(UTF_8);
  private static final byte[] EMPTY_OBJECT = "{}".getBytes(UTF_8);
  private static final byte[] EMPTY_ARRAY = "[]".getBytes(UTF_8);

  /** 값 → 나가야 할 조각(봉인된 규칙의 ENCODED 칸). {@code é} 는 소스 인코딩에 기대지 않게 코드 포인트로 쓴다. */
  private static final Map<String, String> ENCODED = new LinkedHashMap<>();

  static {
    ENCODED.put("a/b?c#d e%f", "a%2Fb%3Fc%23d%20e%25f");
    ENCODED.put(String.valueOf((char) 0xE9), "%C3%A9");
    ENCODED.put("x\\..\\..", "x%5C..%5C..");
    ENCODED.put(".%2E", ".%252E");
    ENCODED.put("%2E%2E", "%252E%252E");
    ENCODED.put(";", "%3B");
    ENCODED.put("...", "...");
    ENCODED.put("%2F", "%252F");
    ENCODED.put("?x", "%3Fx");
    ENCODED.put("a/b", "a%2Fb");
  }

  /** 파사드 메서드(의 경로 인자) 하나 — 이름 · HTTP 동사 · 조각 → 날것 대상 · 부르기. */
  private record Method(String name, String verb, Function<String, String> target, BiConsumer<AdminClient, String> call) {}

  /** {@code /admin/realms/<realm>/<컬렉션>/<조각>}, 컬렉션이 null(realms)이면 {@code /admin/realms/<조각>}. */
  private static Method item(String name, String verb, String collection, BiConsumer<AdminClient, String> call) {
    return new Method(name, verb,
        s -> collection == null ? "/admin/realms/" + s : "/admin/realms/" + REALM + "/" + collection + "/" + s, call);
  }

  private static final String USERS = "/admin/realms/" + REALM + "/users/";
  private static final String CLIENTS = "/admin/realms/" + REALM + "/clients/";

  /** 관계 메서드의 역할 본문 — 파사드가 받는 가장 작은 표현 하나. */
  private static List<RoleRepresentation> oneRole() {
    return List.of(new RoleRepresentation());
  }

  /**
   * 열다섯 CRUD · 관계 일곱의 경로 인자 아홉(joinGroup · leaveGroup 은 사용자 · 그룹 두 자리) · 클라이언트 역할과 사용자 하위 자원
   * 열다섯의 경로 인자 스물둘(값이 둘인 일곱은 자리마다 한 행) — update 는 파사드가 받는 가장 작은 표현을 싣는다. 목록 읽기의 대상은 쿼리까지 날것 그대로다.
   */
  private static final List<Method> METHODS = List.of(
      item("users.get", "GET", "users", (a, v) -> a.users().get(v)),
      item("users.update", "PUT", "users", (a, v) -> a.users().update(v, new UserRepresentation())),
      item("users.delete", "DELETE", "users", (a, v) -> a.users().delete(v)),
      item("clients.get", "GET", "clients", (a, v) -> a.clients().get(v)),
      item("clients.update", "PUT", "clients", (a, v) -> a.clients().update(v, new ClientRepresentation())),
      item("clients.delete", "DELETE", "clients", (a, v) -> a.clients().delete(v)),
      item("groups.get", "GET", "groups", (a, v) -> a.groups().get(v)),
      item("groups.update", "PUT", "groups", (a, v) -> a.groups().update(v, new GroupRepresentation())),
      item("groups.delete", "DELETE", "groups", (a, v) -> a.groups().delete(v)),
      item("roles.get", "GET", "roles", (a, v) -> a.roles().get(v)),
      item("roles.update", "PUT", "roles", (a, v) -> a.roles().update(v, new RoleRepresentation())),
      item("roles.delete", "DELETE", "roles", (a, v) -> a.roles().delete(v)),
      item("realms.get", "GET", null, (a, v) -> a.realms().get(v)),
      item("realms.update", "PUT", null, (a, v) -> a.realms().update(v, new RealmRepresentation())),
      item("realms.delete", "DELETE", null, (a, v) -> a.realms().delete(v)),
      new Method("users.realmRoles", "GET", s -> USERS + s + "/role-mappings/realm",
          (a, v) -> a.users().realmRoles(v)),
      new Method("users.addRealmRoles", "POST", s -> USERS + s + "/role-mappings/realm",
          (a, v) -> a.users().addRealmRoles(v, oneRole())),
      new Method("users.removeRealmRoles", "DELETE", s -> USERS + s + "/role-mappings/realm",
          (a, v) -> a.users().removeRealmRoles(v, oneRole())),
      new Method("users.groups", "GET", s -> USERS + s + "/groups?first=0&max=10",
          (a, v) -> a.users().groups(v, 0, 10)),
      new Method("users.joinGroup(user)", "PUT", s -> USERS + s + "/groups/g1", (a, v) -> a.users().joinGroup(v, "g1")),
      new Method("users.joinGroup(group)", "PUT", s -> USERS + "u1/groups/" + s, (a, v) -> a.users().joinGroup("u1", v)),
      new Method("users.leaveGroup(user)", "DELETE", s -> USERS + s + "/groups/g1",
          (a, v) -> a.users().leaveGroup(v, "g1")),
      new Method("users.leaveGroup(group)", "DELETE", s -> USERS + "u1/groups/" + s,
          (a, v) -> a.users().leaveGroup("u1", v)),
      new Method("groups.members", "GET", s -> "/admin/realms/" + REALM + "/groups/" + s + "/members?first=0&max=10",
          (a, v) -> a.groups().members(v, 0, 10)),
      new Method("clients.roles", "GET", s -> CLIENTS + s + "/roles", (a, v) -> a.clients().roles(v)),
      new Method("clients.getRole(client)", "GET", s -> CLIENTS + s + "/roles/r1", (a, v) -> a.clients().getRole(v, "r1")),
      new Method("clients.getRole(name)", "GET", s -> CLIENTS + "c1/roles/" + s, (a, v) -> a.clients().getRole("c1", v)),
      new Method("clients.createRole", "POST", s -> CLIENTS + s + "/roles",
          (a, v) -> a.clients().createRole(v, new RoleRepresentation())),
      new Method("clients.updateRole(client)", "PUT", s -> CLIENTS + s + "/roles/r1",
          (a, v) -> a.clients().updateRole(v, "r1", new RoleRepresentation())),
      new Method("clients.updateRole(name)", "PUT", s -> CLIENTS + "c1/roles/" + s,
          (a, v) -> a.clients().updateRole("c1", v, new RoleRepresentation())),
      new Method("clients.deleteRole(client)", "DELETE", s -> CLIENTS + s + "/roles/r1",
          (a, v) -> a.clients().deleteRole(v, "r1")),
      new Method("clients.deleteRole(name)", "DELETE", s -> CLIENTS + "c1/roles/" + s,
          (a, v) -> a.clients().deleteRole("c1", v)),
      new Method("clients.getSecret", "GET", s -> CLIENTS + s + "/client-secret", (a, v) -> a.clients().getSecret(v)),
      new Method("clients.regenerateSecret", "POST", s -> CLIENTS + s + "/client-secret",
          (a, v) -> a.clients().regenerateSecret(v)),
      new Method("users.clientRoles(user)", "GET", s -> USERS + s + "/role-mappings/clients/c1",
          (a, v) -> a.users().clientRoles(v, "c1")),
      new Method("users.clientRoles(client)", "GET", s -> USERS + "u1/role-mappings/clients/" + s,
          (a, v) -> a.users().clientRoles("u1", v)),
      new Method("users.addClientRoles(user)", "POST", s -> USERS + s + "/role-mappings/clients/c1",
          (a, v) -> a.users().addClientRoles(v, "c1", oneRole())),
      new Method("users.addClientRoles(client)", "POST", s -> USERS + "u1/role-mappings/clients/" + s,
          (a, v) -> a.users().addClientRoles("u1", v, oneRole())),
      new Method("users.removeClientRoles(user)", "DELETE", s -> USERS + s + "/role-mappings/clients/c1",
          (a, v) -> a.users().removeClientRoles(v, "c1", oneRole())),
      new Method("users.removeClientRoles(client)", "DELETE", s -> USERS + "u1/role-mappings/clients/" + s,
          (a, v) -> a.users().removeClientRoles("u1", v, oneRole())),
      new Method("users.resetPassword", "PUT", s -> USERS + s + "/reset-password",
          (a, v) -> a.users().resetPassword(v, "fake-pw", false)),
      new Method("users.credentials", "GET", s -> USERS + s + "/credentials", (a, v) -> a.users().credentials(v)),
      new Method("users.deleteCredential(user)", "DELETE", s -> USERS + s + "/credentials/k1",
          (a, v) -> a.users().deleteCredential(v, "k1")),
      new Method("users.deleteCredential(credential)", "DELETE", s -> USERS + "u1/credentials/" + s,
          (a, v) -> a.users().deleteCredential("u1", v)),
      new Method("users.sessions", "GET", s -> USERS + s + "/sessions", (a, v) -> a.users().sessions(v)),
      new Method("users.logout", "POST", s -> USERS + s + "/logout", (a, v) -> a.users().logout(v)));

  /** 목록을 돌려주는 읽기의 경로 — 서버는 그 GET 에 {@code []} 를 답한다(목록 읽기는 최상위 배열만 쓴다). */
  private static boolean listRead(String rawPath) {
    return rawPath.endsWith("/role-mappings/realm") || rawPath.endsWith("/groups") || rawPath.endsWith("/members")
        || rawPath.contains("/role-mappings/clients/") || rawPath.endsWith("/roles") || rawPath.endsWith("/credentials")
        || rawPath.endsWith("/sessions");
  }

  private HttpServer server;
  private final List<String> tokenRequests = new CopyOnWriteArrayList<>();
  /** 받은 admin 요청 — 「메서드 날것-대상」. */
  private final List<String> adminRequests = new CopyOnWriteArrayList<>();

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      exchange.getRequestBody().readAllBytes();
      String target = exchange.getRequestURI().toString();
      if (exchange.getRequestURI().getRawPath().endsWith("/protocol/openid-connect/token")) {
        tokenRequests.add(target);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, TOKEN.length);
        exchange.getResponseBody().write(TOKEN);
      } else {
        adminRequests.add(exchange.getRequestMethod() + " " + target);
        if ("GET".equals(exchange.getRequestMethod())
            || exchange.getRequestURI().getRawPath().endsWith("/client-secret")) { // 재발급은 POST 인데 표현을 돌려준다
          byte[] body = listRead(exchange.getRequestURI().getRawPath()) ? EMPTY_ARRAY : EMPTY_OBJECT;
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
        } else {
          exchange.sendResponseHeaders(204, -1);
        }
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
        .realm(REALM).clientId("app").clientSecret("s3cr3t".toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).build());
  }

  /** 그 메서드가 그 조각에 보낼 날것 대상({@link Method#target}). */
  private static String target(Method m, String segment) {
    return m.target().apply(segment);
  }

  private static Throwable attempt(Method m, AdminClient admin, String value) {
    try {
      m.call().accept(admin, value);
      return null;
    } catch (Throwable t) {
      return t;
    }
  }

  private static String describe(Throwable t) {
    if (t == null) return "returned";
    return t.getClass().getSimpleName() + ": " + t.getMessage() + (t.getCause() == null ? "" : " (cause " + t.getCause() + ")");
  }

  /** REFUSED 칸 — {@code .} · {@code ..} 는 전송 예외(정확한 문구 · 원인 없음)이고 admin 요청이 0 이다(토큰 요청은 어느 쪽이든 된다). */
  @Test
  void aDotSegment_isRefusedBeforeAnyAdminRequest() {
    List<String> wrong = new ArrayList<>();
    try (AdminClient admin = admin()) {
      for (Method m : METHODS) {
        for (String value : List.of(".", "..")) {
          adminRequests.clear();
          Throwable thrown = attempt(m, admin, value);
          if (!(thrown instanceof KeycloakTransportException) || !DOT_SEGMENT.equals(thrown.getMessage())
              || thrown.getCause() != null || !adminRequests.isEmpty()) {
            wrong.add(m.name() + "(\"" + value + "\") → " + describe(thrown) + " · admin requests " + adminRequests);
          }
        }
      }
    }
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
  }

  /**
   * null id/이름 — 열다섯 메서드 모두 전송 예외(정확한 문구 · 원인 없음)이고 admin 요청이 0 이다. 예전에는 {@code CharBuffer.wrap(null)}
   * 의 JDK {@link NullPointerException} 이 공개 API 로 샜다(§4).
   */
  @Test
  void aNullAdminPathSegment_isRefusedBeforeAnyAdminRequest() {
    List<String> wrong = new ArrayList<>();
    try (AdminClient admin = admin()) {
      for (Method m : METHODS) {
        adminRequests.clear();
        Throwable thrown = attempt(m, admin, null);
        if (!(thrown instanceof KeycloakTransportException) || !NULL_SEGMENT.equals(thrown.getMessage())
            || thrown.getCause() != null || !adminRequests.isEmpty()) {
          wrong.add(m.name() + "(null) → " + describe(thrown) + " · admin requests " + adminRequests);
        }
      }
    }
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
  }

  /** null 조각 — 조각을 만드는 자리 그 자체도 같은 전송 예외다(파사드를 거치지 않는 호출자가 생겨도 JDK NPE 가 새지 않는다). */
  @Test
  void aNullAdminPathSegment_segmentItselfRefusesWithTransportException() {
    Throwable thrown;
    try {
      AdminPath.segment(null);
      thrown = null;
    } catch (Throwable t) {
      thrown = t;
    }
    assertEquals("KeycloakTransportException: " + NULL_SEGMENT, describe(thrown));
  }

  /** 짝 없는 서로게이트 — 값은 코드 포인트(char)로 만든다. */
  private static List<String> unencodableValues() {
    String hi = String.valueOf((char) 0xD800);
    String lo = String.valueOf((char) 0xDFFF);
    return List.of(hi, lo, "a" + (char) 0xDC00 + "b", "a" + (char) 0xDBFF, (char) 0xDC00 + hi);
  }

  /** 인코딩할 수 없는 값 — 전송 예외(정확한 문구 · 원인 없음)이고 admin 요청이 0 이다. */
  @Test
  void anUnencodableSegment_isRefusedBeforeAnyAdminRequest() {
    List<String> wrong = new ArrayList<>();
    try (AdminClient admin = admin()) {
      for (Method m : METHODS) {
        for (String value : unencodableValues()) {
          adminRequests.clear();
          Throwable thrown = attempt(m, admin, value);
          if (!(thrown instanceof KeycloakTransportException) || !UNENCODABLE.equals(thrown.getMessage())
              || thrown.getCause() != null || !adminRequests.isEmpty()) {
            wrong.add(m.name() + "(" + value.chars().mapToObj(c -> String.format("U+%04X", c)).toList() + ") → "
                + describe(thrown) + " · admin requests " + adminRequests);
          }
        }
      }
    }
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
  }

  /** 통제 — 유효한 값은 예전과 바이트가 같다(짝 있는 서로게이트 · U+FFFD · U+FFFE · NUL · 빈 문자열). */
  @Test
  void anUnencodableSegmentControl_keepsValidValuesByteIdentical() {
    String pair = new String(Character.toChars(0x1F600));
    Map<String, String> cases = new LinkedHashMap<>();
    cases.put(pair, "%F0%9F%98%80");
    cases.put("a" + pair + "b", "a%F0%9F%98%80b");
    cases.put(String.valueOf((char) 0xFFFD), "%EF%BF%BD");
    cases.put(String.valueOf((char) 0xFFFE), "%EF%BF%BE");
    cases.put(String.valueOf((char) 0), "%00");
    cases.put("", "");
    List<String> wrong = new ArrayList<>();
    cases.forEach((value, expected) -> {
      String got = AdminPath.segment(value);
      if (!expected.equals(got)) wrong.add(value.length() + " chars → " + got + " (expected " + expected + ")");
    });
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
  }

  /**
   * 조각 하나를 만드는 자리({@link AdminPath#segment}) 그 자체 — ASCII 128 개 하나하나(앞에 {@code a} 를 붙여 {@code .} 하나가 거부 칸이
   * 되지 않게)와 UTF-8 두 · 세 · 네 바이트. 기대값은 unreserved 를 범위로 따로 적는다(구현의 목록을 다시 쓰지 않는다).
   */
  @Test
  void segment_writesEveryByteOutsideUnreservedAsUppercaseHex() {
    List<String> wrong = new ArrayList<>();
    for (int c = 0; c < 0x80; c++) {
      boolean unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
          || c == '-' || c == '.' || c == '_' || c == '~';
      String expected = "a" + (unreserved ? String.valueOf((char) c) : String.format("%%%02X", c));
      String got = AdminPath.segment("a" + (char) c);
      if (!expected.equals(got)) wrong.add(String.format("U+%04X → %s (expected %s)", c, got, expected));
    }
    Map<String, String> multiByte = Map.of(
        new String(Character.toChars(0xE9)), "%C3%A9",
        new String(Character.toChars(0x20AC)), "%E2%82%AC",
        new String(Character.toChars(0x1F600)), "%F0%9F%98%80");
    multiByte.forEach((value, expected) -> {
      String got = AdminPath.segment(value);
      if (!expected.equals(got)) wrong.add(value.codePointAt(0) + " → " + got + " (expected " + expected + ")");
    });
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
  }

  /** ENCODED 칸 — 그 밖의 값은 그 메서드의 동사로 admin 요청 정확히 하나, 대상의 마지막 조각이 규칙의 인코딩 그대로다. */
  @Test
  void everyOtherValue_goesOutAsExactlyOneEncodedSegment() {
    List<String> wrong = new ArrayList<>();
    try (AdminClient admin = admin()) {
      for (Method m : METHODS) {
        for (Map.Entry<String, String> cell : ENCODED.entrySet()) {
          adminRequests.clear();
          Throwable thrown = attempt(m, admin, cell.getKey());
          List<String> expected = List.of(m.verb() + " " + target(m, cell.getValue()));
          if (thrown != null || !expected.equals(adminRequests)) {
            wrong.add(m.name() + "(\"" + cell.getKey() + "\") → " + (thrown == null ? "" : describe(thrown) + " · ")
                + "sent " + adminRequests + " · expected " + expected);
          }
        }
      }
    }
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
  }
}
