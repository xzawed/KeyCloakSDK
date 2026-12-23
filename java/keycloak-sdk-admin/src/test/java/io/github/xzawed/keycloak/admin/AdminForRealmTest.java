package io.github.xzawed.keycloak.admin;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAdminException;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * {@link AdminClient#forRealm} — 네 자원의 <b>공개 메서드 전부</b>가 다른 realm 의 경로로 나가고 토큰은 설정된 realm 의 하나를 함께 쓴다.
 * 서버는 JDK HttpServer 로 요청을 날것 그대로 적는다: 토큰 요청은 n 번째에 {@code tok<n>} 을 주고, 만들기는 자기 컬렉션 아래 id 를
 * {@code Location} 으로, 읽기는 {@link #answer} 를 답한다.
 */
class AdminForRealmTest {
  /** 인코딩이 필요한 이름 — 공백 · {@code /} · 비 ASCII({@code U+00E9}). */
  private static final String OTHER = "my realm/" + (char) 0xE9;
  private static final String OTHER_PATH = "/admin/realms/my%20realm%2F%C3%A9/";
  private static final String ROLE = "{\"id\":\"rid\",\"name\":\"reader\"}";

  /** 메서드 하나 — realm 뒤의 「동사 날것-대상」 · 서버의 답(null 이면 본문 없는 204, {@code Location:<id>} 면 201) · 부르기. */
  private record Call(String verb, String target, String answer, Function<RealmAdmin, Object> run) {}

  private static Function<RealmAdmin, Object> writes(Consumer<RealmAdmin> call) {
    return admin -> {
      call.accept(admin);
      return null;
    };
  }

  private static List<RoleRepresentation> roles() {
    RoleRepresentation r = new RoleRepresentation();
    r.setId("rid");
    r.setName("reader");
    return List.of(r);
  }

  private static UserRepresentation user() {
    UserRepresentation u = new UserRepresentation();
    u.setUsername("alice");
    return u;
  }

  private static final Map<String, Call> CALLS = new LinkedHashMap<>();

  static {
    String mapped = "users/u1/role-mappings/";
    CALLS.put("users.create", new Call("POST", "users", "Location:new-1", a -> a.users().create(user())));
    CALLS.put("users.get", new Call("GET", "users/u1", "{\"id\":\"u1\"}", a -> a.users().get("u1").orElseThrow().getId()));
    CALLS.put("users.search", new Call("GET", "users?search=al&first=0&max=5", "[]", a -> a.users().search("al", 0, 5)));
    CALLS.put("users.findByUsername", new Call("GET", "users?username=alice&first=0&max=2&exact=true", "[]",
        a -> a.users().findByUsername("alice")));
    CALLS.put("users.update", new Call("PUT", "users/u1", null, writes(a -> a.users().update("u1", user()))));
    CALLS.put("users.delete", new Call("DELETE", "users/u1", null, writes(a -> a.users().delete("u1"))));
    CALLS.put("users.realmRoles", new Call("GET", mapped + "realm", "[" + ROLE + "]", a -> a.users().realmRoles("u1")));
    CALLS.put("users.addRealmRoles", new Call("POST", mapped + "realm", null,
        writes(a -> a.users().addRealmRoles("u1", roles()))));
    CALLS.put("users.removeRealmRoles", new Call("DELETE", mapped + "realm", null,
        writes(a -> a.users().removeRealmRoles("u1", roles()))));
    CALLS.put("users.groups", new Call("GET", "users/u1/groups?first=0&max=5", "[]", a -> a.users().groups("u1", 0, 5)));
    CALLS.put("users.joinGroup", new Call("PUT", "users/u1/groups/g1", null, writes(a -> a.users().joinGroup("u1", "g1"))));
    CALLS.put("users.leaveGroup", new Call("DELETE", "users/u1/groups/g1", null,
        writes(a -> a.users().leaveGroup("u1", "g1"))));
    CALLS.put("users.clientRoles", new Call("GET", mapped + "clients/c1", "[" + ROLE + "]",
        a -> a.users().clientRoles("u1", "c1")));
    CALLS.put("users.addClientRoles", new Call("POST", mapped + "clients/c1", null,
        writes(a -> a.users().addClientRoles("u1", "c1", roles()))));
    CALLS.put("users.removeClientRoles", new Call("DELETE", mapped + "clients/c1", null,
        writes(a -> a.users().removeClientRoles("u1", "c1", roles()))));
    CALLS.put("users.resetPassword", new Call("PUT", "users/u1/reset-password", null,
        writes(a -> a.users().resetPassword("u1", "fake-password-for-tests", false))));
    CALLS.put("users.credentials", new Call("GET", "users/u1/credentials", "[]", a -> a.users().credentials("u1")));
    CALLS.put("users.deleteCredential", new Call("DELETE", "users/u1/credentials/k1", null,
        writes(a -> a.users().deleteCredential("u1", "k1"))));
    CALLS.put("users.sessions", new Call("GET", "users/u1/sessions", "[]", a -> a.users().sessions("u1")));
    CALLS.put("users.logout", new Call("POST", "users/u1/logout", null, writes(a -> a.users().logout("u1"))));

    CALLS.put("clients.create", new Call("POST", "clients", "Location:new-1",
        a -> a.clients().create(new ClientRepresentation())));
    CALLS.put("clients.get", new Call("GET", "clients/c1", "{\"id\":\"c1\"}",
        a -> a.clients().get("c1").orElseThrow().getId()));
    CALLS.put("clients.findByClientId", new Call("GET", "clients?clientId=app", "[]", a -> a.clients().findByClientId("app")));
    CALLS.put("clients.update", new Call("PUT", "clients/c1", null,
        writes(a -> a.clients().update("c1", new ClientRepresentation()))));
    CALLS.put("clients.delete", new Call("DELETE", "clients/c1", null, writes(a -> a.clients().delete("c1"))));
    CALLS.put("clients.roles", new Call("GET", "clients/c1/roles", "[]", a -> a.clients().roles("c1")));
    CALLS.put("clients.getRole", new Call("GET", "clients/c1/roles/reader", ROLE, a -> a.clients().getRole("c1", "reader")));
    CALLS.put("clients.createRole", new Call("POST", "clients/c1/roles", null,
        writes(a -> a.clients().createRole("c1", roles().get(0)))));
    CALLS.put("clients.updateRole", new Call("PUT", "clients/c1/roles/reader", null,
        writes(a -> a.clients().updateRole("c1", "reader", roles().get(0)))));
    CALLS.put("clients.deleteRole", new Call("DELETE", "clients/c1/roles/reader", null,
        writes(a -> a.clients().deleteRole("c1", "reader"))));
    CALLS.put("clients.getSecret", new Call("GET", "clients/c1/client-secret", "{\"type\":\"secret\"}",
        a -> a.clients().getSecret("c1")));
    CALLS.put("clients.regenerateSecret", new Call("POST", "clients/c1/client-secret", "{\"type\":\"secret\"}",
        a -> a.clients().regenerateSecret("c1")));

    CALLS.put("roles.create", new Call("POST", "roles", null, writes(a -> a.roles().create(roles().get(0)))));
    CALLS.put("roles.get", new Call("GET", "roles/reader", ROLE, a -> a.roles().get("reader").orElseThrow().getName()));
    CALLS.put("roles.list", new Call("GET", "roles", "[]", a -> a.roles().list()));
    CALLS.put("roles.update", new Call("PUT", "roles/reader", null,
        writes(a -> a.roles().update("reader", roles().get(0)))));
    CALLS.put("roles.delete", new Call("DELETE", "roles/reader", null, writes(a -> a.roles().delete("reader"))));

    CALLS.put("groups.create", new Call("POST", "groups", "Location:new-1",
        a -> a.groups().create(new GroupRepresentation())));
    CALLS.put("groups.get", new Call("GET", "groups/g1", "{\"id\":\"g1\"}", a -> a.groups().get("g1").orElseThrow().getId()));
    CALLS.put("groups.list", new Call("GET", "groups?first=0&max=5", "[]", a -> a.groups().list(0, 5)));
    CALLS.put("groups.update", new Call("PUT", "groups/g1", null,
        writes(a -> a.groups().update("g1", new GroupRepresentation()))));
    CALLS.put("groups.delete", new Call("DELETE", "groups/g1", null, writes(a -> a.groups().delete("g1"))));
    CALLS.put("groups.members", new Call("GET", "groups/g1/members?first=0&max=5", "[]",
        a -> a.groups().members("g1", 0, 5)));
  }

  private HttpServer server;
  private ExecutorService workers;
  private final List<String> grants = new CopyOnWriteArrayList<>();
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private final List<String> bearers = new CopyOnWriteArrayList<>();
  private volatile Function<HttpExchange, String> answer = ex -> "[]";
  private volatile int refuseNextWith;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    workers = Executors.newCachedThreadPool();
    server.setExecutor(workers);
    server.createContext("/", this::serve);
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
    workers.shutdownNow();
  }

  private void serve(HttpExchange ex) throws IOException {
    ex.getRequestBody().readAllBytes();
    String out;
    int status = 200;
    synchronized (this) {
      if (ex.getRequestURI().getRawPath().endsWith("/protocol/openid-connect/token")) {
        grants.add(ex.getRequestURI().toString());
        out = "{\"access_token\":\"tok" + grants.size() + "\",\"token_type\":\"Bearer\",\"expires_in\":300}";
      } else {
        requests.add(ex.getRequestMethod() + " " + ex.getRequestURI());
        bearers.add(ex.getRequestHeaders().getFirst("Authorization"));
        out = answer.apply(ex);
        if (refuseNextWith != 0) {
          status = refuseNextWith;
          refuseNextWith = 0;
          out = "{\"error\":\"refused\"}";
        }
      }
    }
    if (out != null && out.startsWith("Location:")) {
      ex.getResponseHeaders().add("Location", base() + ex.getRequestURI() + "/" + out.substring("Location:".length()));
      ex.sendResponseHeaders(201, -1);
    } else if (out == null) {
      ex.sendResponseHeaders(204, -1);
    } else {
      byte[] body = out.getBytes(UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(status, body.length);
      ex.getResponseBody().write(body);
    }
    ex.close();
  }

  private String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private KeycloakConfig config(String realm) {
    return KeycloakConfig.builder().serverUrl(base()).realm(realm).clientId("app").clientSecret("s3cr3t".toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(10)).build();
  }

  /** 표가 네 자원의 공개 메서드 전부다 — 새 메서드가 표 없이 들어오면 여기서 멈춘다. */
  @Test
  void theTable_isEveryPublicMethodOfTheFourResources() {
    Set<String> declared = new TreeSet<>();
    Map.of("users", UsersResource.class, "clients", ClientsResource.class, "roles", RolesResource.class,
        "groups", GroupsResource.class).forEach((name, type) -> {
          for (Method m : type.getDeclaredMethods()) {
            if (Modifier.isPublic(m.getModifiers()) && !m.isSynthetic()) declared.add(name + "." + m.getName());
          }
        });
    assertEquals(declared, new TreeSet<>(CALLS.keySet()));
  }

  @Test
  void everyMethod_goesToTheOtherRealm_withTheConfiguredRealmsToken() {
    try (AdminClient admin = new AdminClient(config("r"))) {
      RealmAdmin other = admin.forRealm(OTHER);
      assertEquals(List.of(), grants, "forRealm 은 요청을 보내지 않는다");
      CALLS.forEach((name, call) -> {
        requests.clear();
        answer = ex -> call.answer();
        Object got = call.run().apply(other);
        assertEquals(List.of(call.verb() + " " + OTHER_PATH + call.target()), requests, name);
        if (name.endsWith(".create") && !name.startsWith("roles")) {
          assertEquals("new-1", got, name); // 만든 id 는 보기 자신의 컬렉션에 대한 Location 에서 읽는다
        }
      });

      // 보기를 쓴 뒤에도 클라이언트 자신의 호출은 설정된 realm 이다
      requests.clear();
      answer = ex -> "[]";
      admin.users().search("al", 0, 5);
      admin.clients().findByClientId("app");
      admin.roles().list();
      admin.groups().list(0, 5);
      assertEquals(List.of("GET /admin/realms/r/users?search=al&first=0&max=5", "GET /admin/realms/r/clients?clientId=app",
          "GET /admin/realms/r/roles", "GET /admin/realms/r/groups?first=0&max=5"), requests);
    }
    assertEquals(List.of("/realms/r/protocol/openid-connect/token"), grants, "두 realm 에 그랜트 하나");
    // 닫을 때의 logout 까지 적힌 요청이다 — admin 요청이 보낸 것은 그 토큰 하나뿐이다
    assertEquals(Set.of("Bearer tok1"), Set.copyOf(bearers.subList(0, CALLS.size() + 4)));
  }

  /** 이름은 설정의 realm 과 같은 규칙으로 인코딩한다 — 그 realm 을 설정한 클라이언트가 보내는 요청과 같다. */
  @Test
  void theRealmName_isEncodedAsAConfiguredRealmIs() {
    for (String name : List.of(OTHER, "a;b=c", "%2e%2e", "s'", "...", "a?b#c")) {
      List<String> sent = new ArrayList<>();
      try (AdminClient configured = new AdminClient(config(name)); AdminClient admin = new AdminClient(config("r"))) {
        for (Runnable call : List.<Runnable>of(
            () -> configured.users().search("al", 0, 5), () -> admin.forRealm(name).users().search("al", 0, 5),
            () -> configured.groups().delete("g1"), () -> admin.forRealm(name).groups().delete("g1"))) {
          requests.clear();
          call.run();
          sent.addAll(requests);
        }
      }
      assertEquals(4, sent.size(), name);
      assertEquals(sent.get(0), sent.get(1), name);
      assertEquals(sent.get(2), sent.get(3), name);
    }
  }

  @Test
  void aNameTheConfigRefuses_isRefusedAlike_beforeAnyRequest() {
    try (AdminClient admin = new AdminClient(config("r"))) {
      for (String name : Arrays.asList(null, "", " ", ".", "..", "a" + (char) 0xD800)) {
        KeycloakConfigException wanted = assertThrows(KeycloakConfigException.class, () -> config(name));
        KeycloakConfigException e = assertThrows(KeycloakConfigException.class, () -> admin.forRealm(name), "" + name);
        assertEquals(wanted.getMessage(), e.getMessage());
        assertNull(e.getCause());
      }
      assertDoesNotThrow(() -> admin.forRealm("..."));
    }
    assertEquals(List.of(), grants);
    assertEquals(List.of(), requests);
  }

  /** 두 realm 을 한 클라이언트로 동시에 — 답은 요청 경로의 realm 을 되울린다. 섞이면 남의 realm 이 온다. */
  @Test
  void twoRealmsAtOnce_doNotMix() throws Exception {
    answer = ex -> "{\"id\":\"" + ex.getRequestURI().getRawPath().split("/")[3] + "\"}";
    ExecutorService callers = Executors.newFixedThreadPool(6);
    try (AdminClient admin = new AdminClient(config("r"))) {
      Map<String, Function<String, String>> gets = Map.of(
          "r", id -> admin.users().get(id).orElseThrow().getId(),
          "a", id -> admin.forRealm("a").users().get(id).orElseThrow().getId(),
          "b", id -> admin.forRealm("b").users().get(id).orElseThrow().getId());
      CountDownLatch go = new CountDownLatch(1);
      List<Future<Set<String>>> seen = new ArrayList<>();
      List<String> wanted = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        gets.forEach((realm, get) -> {
          wanted.add(realm);
          seen.add(callers.submit(() -> {
            go.await();
            Set<String> realms = new TreeSet<>();
            for (int n = 0; n < 25; n++) realms.add(get.apply("u1"));
            return realms;
          }));
        });
      }
      go.countDown();
      for (int i = 0; i < seen.size(); i++) {
        assertEquals(Set.of(wanted.get(i)), seen.get(i).get(30, TimeUnit.SECONDS));
      }
      assertEquals(1, grants.size());
    } finally {
      callers.shutdownNow();
    }
  }

  /** 보기의 401 은 함께 쓰는 토큰을 버린다 — 다음 호출은 클라이언트 자신의 것이라도 새 토큰을 보낸다. */
  @Test
  void a401ThroughTheView_invalidatesTheSharedToken() {
    try (AdminClient admin = new AdminClient(config("r"))) {
      RealmAdmin other = admin.forRealm(OTHER);
      other.roles().list();
      refuseNextWith = 401;
      assertEquals(401, assertThrows(KeycloakAdminException.class, () -> other.roles().list()).getStatus());
      admin.roles().list();
      other.roles().list();
      assertEquals(List.of("Bearer tok1", "Bearer tok1", "Bearer tok2", "Bearer tok2"), bearers);
      assertEquals(List.of("/realms/r/protocol/openid-connect/token", "/realms/r/protocol/openid-connect/token"), grants);
    }
  }

  /** 클라이언트를 닫으면 보기도 끝난다 — 닫은 클라이언트 자신의 호출과 같은 실패이고 요청이 없다. */
  @Test
  void closingTheClient_endsTheView() {
    AdminClient admin = new AdminClient(config("r"));
    RealmAdmin other = admin.forRealm(OTHER);
    admin.close();
    RuntimeException own = assertThrows(RuntimeException.class, () -> admin.roles().list());
    RuntimeException view = assertThrows(RuntimeException.class, () -> other.roles().list());
    assertEquals(own.toString(), view.toString());
    assertEquals(List.of(), requests);
  }

  /** 공개 표면 — 자원 넷뿐이다: realm 목록 · raw · close 는 없고 공개 생성자도 없다. */
  @Test
  void theView_hasTheFourResourcesOnly() {
    Set<String> names = new TreeSet<>();
    for (Method m : RealmAdmin.class.getDeclaredMethods()) {
      if (Modifier.isPublic(m.getModifiers())) names.add(m.getName());
    }
    assertEquals(Set.of("users", "clients", "roles", "groups"), names);
    assertEquals(0, RealmAdmin.class.getConstructors().length);
    try (AdminClient admin = new AdminClient(config("r"))) {
      assertFalse(admin.forRealm(OTHER).toString().contains("s3cr3t"));
    }
  }
}
