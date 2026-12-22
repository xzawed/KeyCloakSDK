package io.github.xzawed.keycloak.admin;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * 관계 일곱(realm 역할 매핑 셋 · 사용자의 그룹 · 가입 · 탈퇴 · 그룹 멤버 — admin-relations-role-mapping-group-membership)이 실제로 보내는
 * 요청 — 동사 · 날것 대상(쿼리 포함) · 본문 — 과 404 의 변환. 서버는 JDK HttpServer 로 받은 admin 요청을 「동사 날것-대상」 과 본문으로
 * 적고, {@link #status} 로 답한다(GET 200 은 {@link #listBody}, 그 밖의 2xx 는 204).
 */
class AdminRelationsWireTest {
  private static final String REALM = "r";
  private static final byte[] TOKEN =
      "{\"access_token\":\"good\",\"token_type\":\"Bearer\",\"expires_in\":300}".getBytes(UTF_8);
  private static final String USERS = "/admin/realms/" + REALM + "/users/";
  private static final ObjectMapper JSON = new ObjectMapper();

  private HttpServer server;
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private final List<String> bodies = new CopyOnWriteArrayList<>();
  private volatile int status = 200;
  private volatile String listBody = "[]";

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
      if (exchange.getRequestURI().getRawPath().endsWith("/protocol/openid-connect/token")) {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, TOKEN.length);
        exchange.getResponseBody().write(TOKEN);
      } else {
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
        bodies.add(body);
        if (status != 200) {
          byte[] error = "{\"error\":\"not found\"}".getBytes(UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, error.length);
          exchange.getResponseBody().write(error);
        } else if ("GET".equals(exchange.getRequestMethod())) {
          byte[] out = listBody.getBytes(UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, out.length);
          exchange.getResponseBody().write(out);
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

  private static RoleRepresentation role(String id, String name) {
    RoleRepresentation r = new RoleRepresentation();
    r.setId(id);
    r.setName(name);
    return r;
  }

  @Test
  void realmRoles_getsTheDirectRealmMappingsAndReadsTheList() {
    listBody = "[{\"id\":\"rid\",\"name\":\"reader\"}]";
    List<RoleRepresentation> got;
    try (AdminClient admin = admin()) {
      got = admin.users().realmRoles("u1");
    }
    assertEquals(List.of("GET " + USERS + "u1/role-mappings/realm"), requests);
    assertEquals(1, got.size());
    assertEquals("rid", got.get(0).getId());
    assertEquals("reader", got.get(0).getName());
  }

  /** 본문은 받은 표현의 JSON 배열이다 — 이름만으로 해석하지 않는다(id · name 그대로). */
  @Test
  void addAndRemoveRealmRoles_sendTheRepresentationsAsAJsonArray() throws IOException {
    try (AdminClient admin = admin()) {
      admin.users().addRealmRoles("u1", List.of(role("rid", "reader")));
      admin.users().removeRealmRoles("u1", List.of(role("rid", "reader"), role("wid", "writer")));
    }
    assertEquals(List.of("POST " + USERS + "u1/role-mappings/realm", "DELETE " + USERS + "u1/role-mappings/realm"),
        requests);
    JsonNode added = JSON.readTree(bodies.get(0));
    assertEquals(1, added.size());
    assertEquals("rid", added.get(0).get("id").asText());
    assertEquals("reader", added.get(0).get("name").asText());
    JsonNode removed = JSON.readTree(bodies.get(1));
    assertEquals(2, removed.size());
    assertEquals("writer", removed.get(1).get("name").asText());
  }

  @Test
  void groups_sendsFirstAndMaxAndReadsTheList() {
    listBody = "[{\"id\":\"g1\",\"name\":\"team\"}]";
    List<GroupRepresentation> got;
    try (AdminClient admin = admin()) {
      got = admin.users().groups("u1", 2, 3);
    }
    assertEquals(List.of("GET " + USERS + "u1/groups?first=2&max=3"), requests);
    assertEquals("team", got.get(0).getName());
  }

  /** 가입 · 탈퇴는 본문 없이 {@code /users/<사용자>/groups/<그룹>} 으로 — 두 조각 모두 SDK 의 인코딩이다. */
  @Test
  void joinAndLeaveGroup_putAndDeleteTheMembershipPathWithoutABody() {
    try (AdminClient admin = admin()) {
      admin.users().joinGroup("u1", "g1");
      admin.users().leaveGroup("u1", "g1");
      admin.users().joinGroup("u 1", "g;1");
    }
    assertEquals(List.of("PUT " + USERS + "u1/groups/g1", "DELETE " + USERS + "u1/groups/g1",
        "PUT " + USERS + "u%201/groups/g%3B1"), requests);
    assertEquals(List.of("", "", ""), bodies);
  }

  @Test
  void members_sendsFirstAndMaxAndReadsTheList() {
    listBody = "[{\"id\":\"u1\",\"username\":\"alice\"}]";
    List<UserRepresentation> got;
    try (AdminClient admin = admin()) {
      got = admin.groups().members("g1", 2, 3);
    }
    assertEquals(List.of("GET /admin/realms/" + REALM + "/groups/g1/members?first=2&max=3"), requests);
    assertEquals("alice", got.get(0).getUsername());
  }

  /** 404 는 일곱 모두 {@link KeycloakNotFoundException} 이다(경계 변환 — 하위 {@code NotFoundException} 이 새지 않는다). */
  @Test
  void a404_isNotFoundOnEveryRelationMethod() {
    status = 404;
    Map<String, Consumer<AdminClient>> calls = new LinkedHashMap<>();
    calls.put("realmRoles", a -> a.users().realmRoles("u1"));
    calls.put("addRealmRoles", a -> a.users().addRealmRoles("u1", List.of(role("rid", "reader"))));
    calls.put("removeRealmRoles", a -> a.users().removeRealmRoles("u1", List.of(role("rid", "reader"))));
    calls.put("groups", a -> a.users().groups("u1", 0, 10));
    calls.put("joinGroup", a -> a.users().joinGroup("u1", "g1"));
    calls.put("leaveGroup", a -> a.users().leaveGroup("u1", "g1"));
    calls.put("members", a -> a.groups().members("g1", 0, 10));
    List<String> wrong = new ArrayList<>();
    try (AdminClient admin = admin()) {
      calls.forEach((name, call) -> {
        try {
          call.accept(admin);
          wrong.add(name + " returned");
        } catch (KeycloakNotFoundException expected) {
          // 기대한 변환
        } catch (RuntimeException e) {
          wrong.add(name + " → " + e.getClass().getName());
        }
      });
    }
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
    assertEquals(7, requests.size(), requests::toString);
  }
}
