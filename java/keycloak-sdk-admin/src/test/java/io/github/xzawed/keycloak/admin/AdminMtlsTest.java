package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakSdkException;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;
import org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code KeycloakConfig.sslContext} 가 admin 레인 — admin-client 의 내장 client-credentials 그랜트와 자원 요청 둘 다 — 에 걸린다. 서버는
 * 시험 CA 가 서명한 클라이언트 인증서를 요구한다. 경우: (1) CA + 신원 → 성공(그랜트와 자원 요청이 인증서를 내민다), (2) 미설정 →
 * 실패(대조군 — 오늘의 동작), (3) CA 만 → 핸드셰이크에서 실패. 그리고 컨테이너의 {@link ClientConfigProvider} 가 있을 때 RESTEasy 가
 * 무엇을 쓰는지 잰다.
 */
class AdminMtlsTest {
  private static final String CLIENT_SUBJECT = "CN=keycloaksdk-test-client";
  private static final String GRANT = "/realms/r/protocol/openid-connect/token";
  private static final String USERS = "/admin/realms/r/users";

  private HttpsServer server;
  private final List<String> seen = new CopyOnWriteArrayList<>();

  @BeforeEach
  void start() throws Exception {
    server = MtlsFixtures.server();
    server.createContext("/", ex -> {
      String path = ex.getRequestURI().getPath();
      seen.add(path + " " + MtlsFixtures.peer((HttpsExchange) ex));
      ex.getRequestBody().readAllBytes();
      byte[] body = (path.equals(GRANT)
          ? "{\"access_token\":\"admintoken\",\"token_type\":\"Bearer\",\"expires_in\":300}"
          : "[]").getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, body.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(body);
      }
    });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private KeycloakConfig config(SSLContext tls) {
    return KeycloakConfig.builder().serverUrl("https://127.0.0.1:" + server.getAddress().getPort()).realm("r")
        .clientId("admin-cli").clientSecret("s3cret".toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).sslContext(tls).build();
  }

  @Test void mtlsAdmin_caAndIdentity_grantAndRequestPresentTheClientCertificate() throws Exception {
    try (AdminClient admin = new AdminClient(config(MtlsFixtures.context(true, "client")))) {
      assertEquals(List.of(), admin.users().search("a", 0, 10));
    }
    assertEquals(List.of(GRANT + " " + CLIENT_SUBJECT, USERS + " " + CLIENT_SUBJECT), seen);
  }

  @Test void mtlsAdmin_unset_failsOnTheUntrustedServerCertificate() {
    try (AdminClient admin = new AdminClient(config(null))) {
      assertThrows(KeycloakSdkException.class, () -> admin.users().search("a", 0, 10));
    }
    assertEquals(List.of(), seen);
  }

  @Test void mtlsAdmin_caWithoutIdentity_failsAtTheHandshake() throws Exception {
    try (AdminClient admin = new AdminClient(config(MtlsFixtures.context(true, null)))) {
      assertThrows(KeycloakSdkException.class, () -> admin.users().search("a", 0, 10));
    }
    assertEquals(List.of(), seen);
  }

  // 컨테이너의 ClientConfigProvider 가 있으면 SDK 는 RESTEasy 의 풀을 그대로 둔다(deadlinedPool). 그때도 RESTEasy 6.2 는 빌더에 준
  // sslContext 를 쓰고 공급자의 SSLContext 는 묻지 않는다 — 공급자는 컨텍스트 · 키 저장소가 없을 때만 묻는다(ClientHttpEngineBuilder43).
  @Test void mtlsAdmin_containerProvider_builderContextWinsAndTheProviderIsNotAsked(@TempDir Path dir) throws Exception {
    MtlsContainerProvider.SSL_CONTEXT_CALLS.set(0);
    SSLContext tls = MtlsFixtures.context(true, "client");
    try (AdminClient admin = withContainerProvider(dir, () -> new AdminClient(config(tls)))) {
      assertEquals(List.of(), admin.users().search("a", 0, 10));
    }
    assertEquals(0, MtlsContainerProvider.SSL_CONTEXT_CALLS.get());
    assertEquals(List.of(GRANT + " " + CLIENT_SUBJECT, USERS + " " + CLIENT_SUBJECT), seen);
  }

  // 대조군: 미설정이면 공급자의 정책(여기서는 시험 CA 를 믿지 않는 JVM 기본)이 admin 의 TLS 를 정한다 — 공급자가 실제로 보였다는 증거.
  @Test void mtlsAdmin_containerProvider_unsetLeavesTheContainerPolicy(@TempDir Path dir) throws Exception {
    MtlsContainerProvider.SSL_CONTEXT_CALLS.set(0);
    try (AdminClient admin = withContainerProvider(dir, () -> new AdminClient(config(null)))) {
      assertThrows(KeycloakSdkException.class, () -> admin.users().search("a", 0, 10));
    }
    assertTrue(MtlsContainerProvider.SSL_CONTEXT_CALLS.get() > 0, "공급자가 보이지 않았다 — 이 대조군은 공허하다");
    assertEquals(List.of(), seen);
  }

  /** 스레드 문맥 로더에 공급자 서비스 파일을 걸고 {@code build} 를 부른다 — RESTEasy 와 SDK 는 클라이언트를 지을 때 공급자를 찾는다. */
  private static AdminClient withContainerProvider(Path dir, Supplier<AdminClient> build) throws Exception {
    Path services = dir.resolve("META-INF/services");
    Files.createDirectories(services);
    Files.writeString(services.resolve(ClientConfigProvider.class.getName()), MtlsContainerProvider.class.getName());
    Thread thread = Thread.currentThread();
    ClassLoader saved = thread.getContextClassLoader();
    try (URLClassLoader loader = new URLClassLoader(new URL[] {dir.toUri().toURL()}, AdminMtlsTest.class.getClassLoader())) {
      thread.setContextClassLoader(loader);
      return build.get();
    } finally {
      thread.setContextClassLoader(saved);
    }
  }
}
