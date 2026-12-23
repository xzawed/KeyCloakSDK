package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.UserAgent;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** auth 레인의 모든 요청(그랜트 · introspection · logout · JWKS)이 SDK 의 User-Agent 하나를 싣는다 — 전에는 {@code Java/<JDK 판>} 이었다. */
class UserAgentWireTest {
  private static final Map<String, String> BODIES = Map.of(
      "token", "{\"access_token\":\"AT\",\"token_type\":\"Bearer\",\"expires_in\":300}",
      "introspect", "{\"active\":false}",
      "certs", "{\"keys\":[]}",
      "logout", "");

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
      AuthClient auth = new AuthClient(config, OidcMetadata.forRealm(config));
      auth.clientCredentialsToken();
      auth.introspect("t");
      auth.logout("rt");
      String forged = b64("{\"alg\":\"RS256\",\"kid\":\"k1\"}") + "." + b64("{\"sub\":\"u\"}") + ".c2ln";
      assertThrows(TokenValidationException.class, () -> auth.validate(forged));
    } finally {
      server.stop(0);
    }
    assertEquals(List.of("token", "introspect", "logout", "certs").stream().map(lane -> lane + " [" + UserAgent.value() + "]").toList(), sent);
  }

  private static String b64(String json) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
  }
}
