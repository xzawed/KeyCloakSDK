package io.github.xzawed.keycloak.admin;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAdminException;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * create 가 돌려주는 id 는 Keycloak 이 저장한 id 다(등록부 admin-created-id-encoding-divergent). 실 Keycloak 26.6 은 보낸 클라이언트 id 를
 * 그대로 저장하고 201 의 {@code Location} 은 그것을 퍼센트 인코딩한다 — 날것 조각({@code %C3%A9-id})을 돌려주면 같은 SDK 의 get 이
 * {@code %25C3%25A9-id} 를 물어 404 다. 그래서 판정(상태 · Location · 컬렉션)은 그대로 두고 값만: clients 는 보낸 표현의 비지 않은 id,
 * 아니면(users · groups 는 늘) 마지막 조각의 엄격한 UTF-8 퍼센트 디코딩, 디코딩되지 않으면 조각 그대로.
 */
class CreatedIdDecodeTest {
  private static final String E_ACUTE = String.valueOf((char) 0xE9);
  private static final String HANGUL = new String(new int[] {0xD55C, 0xAE00}, 0, 2);
  private static final String UUID = "8f14e45f-ceea-467a-9575-0e6d7f3b1c2a";

  /** 없는 id 일 때 Location 조각 → 돌려줄 id. 뒤의 넷은 디코딩되지 않아 조각 그대로다. */
  private static Map<String, String> decodeVectors() {
    Map<String, String> v = new LinkedHashMap<>();
    v.put("%C3%A9-id", E_ACUTE + "-id");
    v.put("sp%20ace", "sp ace");
    v.put("%ED%95%9C%EA%B8%80", HANGUL);
    v.put("100%25", "100%");
    v.put("a%25zz", "a%zz");
    v.put("q%3Fx", "q?x");
    v.put("h%23x", "h#x");
    v.put("plus+x", "plus+x");
    v.put("semi;x", "semi;x");
    v.put("a.b", "a.b");
    v.put("a%2eb", "a.b");
    v.put("a%252eb", "a%2eb");
    v.put("%c3%a9", E_ACUTE);
    v.put(UUID, UUID);
    v.put("%E9", "%E9"); // 유효한 UTF-8 이 아니다
    v.put("%C0%AF", "%C0%AF"); // overlong
    v.put("%ED%A0%80", "%ED%A0%80"); // 서로게이트(U+D800)의 UTF-8 꼴
    v.put("%F4%90%80%80", "%F4%90%80%80"); // U+10FFFF 너머
    return v;
  }

  private static ClientsResource clients(Response answer) {
    org.keycloak.admin.client.resource.ClientsResource kc = mock(org.keycloak.admin.client.resource.ClientsResource.class);
    when(kc.create(org.mockito.ArgumentMatchers.any())).thenReturn(answer);
    return new ClientsResource(kc, LocationVectors.sentTo("clients"), kc::get, ClientsResourceTest.NO_ROLE);
  }

  private static UsersResource users(Response answer) {
    org.keycloak.admin.client.resource.UsersResource kc = mock(org.keycloak.admin.client.resource.UsersResource.class);
    when(kc.create(org.mockito.ArgumentMatchers.any())).thenReturn(answer);
    return UsersResourceTest.facade(kc, LocationVectors.sentTo("users"), UsersResourceTest.NO_MEMBERSHIP);
  }

  private static GroupsResource groups(Response answer) {
    org.keycloak.admin.client.resource.GroupsResource kc = mock(org.keycloak.admin.client.resource.GroupsResource.class);
    when(kc.add(org.mockito.ArgumentMatchers.any())).thenReturn(answer);
    return new GroupsResource(kc, LocationVectors.sentTo("groups"), kc::group);
  }

  private static Response at(String collection, String segment) {
    return LocationVectors.created(LocationVectors.BASE + "/admin/realms/r/" + collection + "/" + segment);
  }

  private static ClientRepresentation client(String id) {
    ClientRepresentation c = new ClientRepresentation();
    c.setClientId("app");
    c.setId(id);
    return c;
  }

  /** 보낸 id 가 없으면 세 컬렉션 모두 조각을 디코딩한다 — 디코딩되지 않는 조각은 그대로. */
  @Test
  void createdIdDecodesTheLocationSegmentWhenNoIdIsSent() {
    List<String> wrong = new ArrayList<>();
    decodeVectors().forEach((segment, expected) -> {
      String[] got = {
        clients(at("clients", segment)).create(client(null)),
        users(at("users", segment)).create(new UserRepresentation()),
        groups(at("groups", segment)).create(new GroupRepresentation())
      };
      for (int i = 0; i < got.length; i++) {
        if (!expected.equals(got[i])) {
          wrong.add(List.of("clients", "users", "groups").get(i) + " " + segment + " → " + got[i] + " (want " + expected + ")");
        }
      }
    });
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
  }

  /**
   * 디코더 그 자체 — {@code a%zz} · {@code a%2} 는 {@link URI} 가 {@code Location} 에서 이미 거부해 id 없음이 되므로 여기서 본다. {@code +}
   * 는 공백이 되지 않고, ASCII 밖의 숫자는 16진 숫자가 아니며, 짝 없는 서로게이트가 섞인 조각도 그대로다.
   */
  @Test
  void createdIdDecodesStrictlyOrReturnsTheSegmentUnchanged() {
    Map<String, String> v = new LinkedHashMap<>(decodeVectors());
    v.put("a%zz", "a%zz");
    v.put("a%2", "a%2");
    v.put("a%", "a%");
    v.put("%", "%");
    v.put("a%2" + (char) 0x0661, "a%2" + (char) 0x0661); // ARABIC-INDIC DIGIT ONE
    v.put("%41" + (char) 0xD800, "%41" + (char) 0xD800);
    v.put(E_ACUTE + "%20", E_ACUTE + " ");
    v.put("%2B+", "++");
    v.put("", "");
    List<String> wrong = new ArrayList<>();
    v.forEach((segment, expected) -> {
      String got = CreatedIds.decoded(segment);
      if (!expected.equals(got)) wrong.add(segment + " → " + got + " (want " + expected + ")");
    });
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
  }

  /** clients 는 보낸 비지 않은 id 를 돌려준다 — Keycloak 이 그대로 저장한 값이다. 빈 id 는 id 가 아니다. */
  @Test
  void createdIdDecodesNothingWhenAClientIdIsSent() {
    String[][] cells = {
      {"a%2eb", "a%2eb", "a%2eb"},
      {"a%252eb", "a%252eb", "a%252eb"},
      {"a%2e?", "a%2e%3F", "a%2e?"},
      {E_ACUTE + "-id", "%C3%A9-id", E_ACUTE + "-id"},
      {"", "%C3%A9-id", E_ACUTE + "-id"}
    };
    List<String> wrong = new ArrayList<>();
    for (String[] c : cells) {
      String got = clients(at("clients", c[1])).create(client(c[0]));
      if (!c[2].equals(got)) wrong.add("sent " + c[0] + " · Location " + c[1] + " → " + got + " (want " + c[2] + ")");
    }
    assertEquals(List.of(), wrong, () -> String.join("\n", wrong));
  }

  /** 보낸 id 가 있어도 판정은 그대로다 — 다른 컬렉션 · Location 없음은 id 없음(null), 201 이 아닌 답은 실패. */
  @Test
  void createdIdDecodeKeepsEveryFailureWhenAClientIdIsSent() {
    assertNull(clients(at("groups", "a-id")).create(client("a-id")));
    assertNull(clients(LocationVectors.created(null)).create(client("a-id")));
    assertNull(clients(LocationVectors.created("a-id")).create(client("a-id")));
    assertThrows(KeycloakAdminException.class,
        () -> clients(Response.status(409).build()).create(client("a-id")));
    assertThrows(KeycloakAdminException.class,
        () -> clients(Response.status(204).build()).create(client("a-id")));
  }

  /** users · groups 는 표현의 id 를 보지 않는다 — Keycloak 은 그것을 저장하지 않는다(사용자는 400, 그룹은 이동). */
  @Test
  void createdIdDecodeIgnoresAUserOrGroupRepresentationId() {
    UserRepresentation u = new UserRepresentation();
    u.setId("stale-id");
    assertEquals(UUID, users(at("users", UUID)).create(u));
    GroupRepresentation g = new GroupRepresentation();
    g.setId("stale-id");
    assertEquals(E_ACUTE, groups(at("groups", "%C3%A9")).create(g));
  }

  /** 공개 표면 — 실제 AdminClient 가 루프백 서버의 201 을 받는다: clients 는 보낸 id, users 는 디코딩한 조각. */
  @Test
  void createdIdDecodesThroughThePublicFacades() throws IOException {
    byte[] token = "{\"access_token\":\"good\",\"token_type\":\"Bearer\",\"expires_in\":300}".getBytes(UTF_8);
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      exchange.getRequestBody().readAllBytes();
      String path = exchange.getRequestURI().getRawPath();
      if (path.endsWith("/protocol/openid-connect/token")) {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, token.length);
        exchange.getResponseBody().write(token);
      } else {
        exchange.getResponseHeaders().add("Location", path + "/%C3%A9-id");
        exchange.sendResponseHeaders(201, -1);
      }
      exchange.close();
    });
    server.start();
    try (AdminClient admin = new AdminClient(KeycloakConfig.builder()
        .serverUrl("http://127.0.0.1:" + server.getAddress().getPort()).realm("r").clientId("app")
        .clientSecret("s3cr3t".toCharArray()).connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5))
        .build())) {
      assertEquals("a%2e?", admin.clients().create(client("a%2e?")));
      assertEquals(E_ACUTE + "-id", admin.clients().create(client(null)));
      UserRepresentation u = new UserRepresentation();
      u.setUsername("alice");
      assertEquals(E_ACUTE + "-id", admin.users().create(u));
    } finally {
      server.stop(0);
    }
  }

  /** 대조 — 디코딩하지 않으면 같은 SDK 의 get 이 날것 조각을 다시 인코딩해 저장된 id 가 아닌 것을 묻는다. */
  @Test
  void createdIdDecodeControl_theRawSegmentIsNotTheStoredId() {
    assertEquals("%25C3%25A9-id", AdminPath.segment("%C3%A9-id"));
    assertEquals("%C3%A9-id", AdminPath.segment(E_ACUTE + "-id"));
  }
}
