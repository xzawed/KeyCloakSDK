package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.oauth2.sdk.util.URLUtils;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.ClientAuthentication;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 시크릿 없는 요청의 모양(secretless) — 클라이언트를 밝히는 모든 요청(client_credentials · 코드 교환 · refresh · introspection · logout ·
 * 토큰 공급자)이 시크릿이 없으면 {@code client_id} 를 폼 필드로만 보낸다: {@code Authorization} 헤더 없음 · {@code client_secret} 키
 * 자체가 없음(빈 값 · 맨 키도 아니다). Keycloak 26.6 실측: x509 클라이언트는 Basic {@code id:} 를 400 · introspection 401 로 거부하고
 * 폼 client_id 만 받는다. tls_client_auth 모드는 그 모양으로 client_credentials · introspection · 공급자를 거부하지 않고, 기본 모드는
 * 그 셋을 오늘처럼 로컬에서 거부한다(AuthClientPublicClientTest). 시크릿이 있으면 자리는 오늘 그대로 Basic 이다.
 */
class TlsClientAuthRequestShapeTest {
  private static final String OC = "/realms/r/protocol/openid-connect";
  private static final String TOK = "{\"access_token\":\"t\",\"token_type\":\"Bearer\",\"expires_in\":60}";
  private static final String VERIFIER = "verifier-value-that-is-at-least-43-characters-long";
  private static final String SECRET = "zq7shapesecret";

  /** 받은 요청 하나 — 경로 · Authorization 헤더(없으면 null) · 폼 본문. */
  private record Seen(String path, String authorization, String body) {}

  private HttpServer server;
  private final List<Seen> seen = new ArrayList<>();

  @BeforeEach void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", this::handle);
    server.start();
  }

  @AfterEach void stop() {
    server.stop(0);
  }

  private void handle(HttpExchange ex) throws IOException {
    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    String path = ex.getRequestURI().getPath();
    synchronized (seen) {
      seen.add(new Seen(path, ex.getRequestHeaders().getFirst("Authorization"), body));
    }
    if (path.equals(OC + "/logout")) {
      ex.sendResponseHeaders(204, -1);
      ex.close();
      return;
    }
    String reply = path.equals(OC + "/token/introspect") ? "{\"active\":true}" : TOK;
    byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, bytes.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(bytes);
    }
  }

  private KeycloakConfig.Builder base() {
    return KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort()).realm("r")
        .clientId("app").connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5));
  }

  private static AuthClient auth(KeycloakConfig c) {
    return new AuthClient(c, OidcMetadata.forRealm(c));
  }

  /** 클라이언트를 밝히는 요청 여섯 — 이름 → 그 요청을 한 번 보내는 호출. */
  private static Map<String, Consumer<AuthClient>> sites() {
    Map<String, Consumer<AuthClient>> m = new LinkedHashMap<>();
    m.put("client_credentials", a -> a.clientCredentialsToken());
    m.put("authorization_code", a -> a.exchangeCode("code-1", URI.create("https://app.example/cb"), VERIFIER));
    m.put("refresh_token", a -> a.refresh("refresh-1"));
    m.put("introspection", a -> a.introspect("access-1"));
    m.put("logout", a -> a.logout("refresh-1"));
    m.put("token provider",
        a -> new ClientCredentialsTokenProvider(a, Clock.systemUTC(), Duration.ofSeconds(30)).getAccessToken());
    return m;
  }

  private Seen only(String site) {
    synchronized (seen) {
      assertEquals(1, seen.size(), () -> site + ": 요청 하나여야 한다 — " + seen);
      Seen s = seen.get(0);
      seen.clear();
      return s;
    }
  }

  /** B1 모양 — 폼 client_id=app 하나 · client_secret 키 없음 · Authorization 헤더 없음. */
  private static void assertSecretlessShape(String site, Seen s) {
    Map<String, List<String>> form = URLUtils.parseParameters(s.body());
    assertEquals(List.of("app"), form.get("client_id"), () -> site + ": 폼 client_id — " + s);
    assertTrue(!form.containsKey("client_secret"), () -> site + ": client_secret 키가 있다 — " + s);
    assertEquals(null, s.authorization(), () -> site + ": Authorization 헤더가 있다 — " + s);
  }

  // (b) tls_client_auth — 여섯 모두 요청이 나가고 모양이 B1 이다(거부하지 않는다).
  @Test void tlsClientAuth_everySite_sendsFormClientIdOnly() {
    AuthClient a = auth(base().clientAuthentication(ClientAuthentication.tlsClientAuth()).build());
    sites().forEach((site, call) -> {
      call.accept(a);
      assertSecretlessShape(site, only(site));
    });
  }

  // (a) 기본 모드 · 시크릿 없음(공개 클라이언트) — 보내는 셋은 B1 모양이고, 기밀 전용 셋은 오늘처럼 보내기 전에 거부한다.
  @Test void secretless_defaultMode_publicSitesSendFormClientIdOnly_confidentialSitesStillRefuse() {
    AuthClient a = auth(base().build());
    List<String> refused = List.of("client_credentials", "introspection", "token provider");
    sites().forEach((site, call) -> {
      if (refused.contains(site)) {
        KeycloakConfigException e = assertThrows(KeycloakConfigException.class, () -> call.accept(a), site);
        assertTrue(e.getMessage().startsWith("Confidential client required: "), e.getMessage());
        synchronized (seen) {
          assertEquals(List.of(), seen, site + ": 거부한 호출이 요청을 보냈다");
        }
      } else {
        call.accept(a);
        assertSecretlessShape(site, only(site));
      }
    });
  }

  // (c) 시크릿 설정 — 자리는 오늘 그대로: Basic app:secret · 폼에 client_secret 없음.
  @Test void withSecret_everySite_keepsBasicPlacement_notSecretless() {
    AuthClient a = auth(base().clientSecret(SECRET.toCharArray()).build());
    String basic = "Basic " + Base64.getEncoder().encodeToString(("app:" + SECRET).getBytes(StandardCharsets.UTF_8));
    sites().forEach((site, call) -> {
      call.accept(a);
      Seen s = only(site);
      assertEquals(basic, s.authorization(), () -> site + ": " + s);
      assertTrue(!URLUtils.parseParameters(s.body()).containsKey("client_secret"), () -> site + ": " + s);
    });
  }
}
