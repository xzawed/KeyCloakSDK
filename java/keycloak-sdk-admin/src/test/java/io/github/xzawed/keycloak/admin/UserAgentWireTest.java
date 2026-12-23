package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.UserAgent;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** admin 레인의 요청(내장 TokenManager 의 그랜트 · 자원 호출)이 auth 레인과 같은 User-Agent 를 싣는다 — 전에는 {@code Apache-HttpClient/…} 였다. */
class UserAgentWireTest {
  private static final Map<String, String> BODIES = Map.of(
      "token", "{\"access_token\":\"AT\",\"token_type\":\"Bearer\",\"expires_in\":300}",
      "introspect", "{\"active\":false}",
      "certs", "{\"keys\":[]}",
      "logout", "");

  /** 소비자가 raw() 로 짓는 프록시 — 제 User-Agent 를 단다. */
  @Path("/own")
  public interface Own {
    @GET String get(@HeaderParam("User-Agent") String agent);
  }

  @Test void everyRequestCarriesTheSdkUserAgent() throws Exception {
    List<String> sent = new CopyOnWriteArrayList<>();
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", ex -> {
      String path = ex.getRequestURI().getPath();
      String lane = path.substring(path.lastIndexOf('/') + 1);
      sent.add(lane + " " + ex.getRequestHeaders().get("User-Agent"));
      ex.getRequestBody().readAllBytes();
      byte[] body = BODIES.getOrDefault(lane, "{\"id\":\"u1\"}").getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(body.length == 0 ? 204 : 200, body.length == 0 ? -1 : body.length);
      if (body.length > 0) ex.getResponseBody().write(body);
      ex.close();
    });
    server.start();
    try {
      KeycloakConfig config = KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
          .realm("r").clientId("c").clientSecret("s".toCharArray()).build();
      try (AdminClient admin = new AdminClient(config)) {
        admin.users().get("u1");
        admin.raw().proxy(Own.class, java.net.URI.create(config.getServerUrl())).get("mine/1");
      }
    } finally {
      server.stop(0);
    }
    assertEquals(List.of("token", "u1").stream().map(lane -> lane + " [" + UserAgent.value() + "]").toList(), sent.subList(0, 2));
    assertEquals("own [mine/1]", sent.get(2));
  }
}
