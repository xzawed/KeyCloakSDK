package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;

import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakTransportException;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * admin 레인도 JVM 의 프록시 설정({@code ProxySelector.getDefault()} — {@code http.proxyHost/Port})을 따른다. auth 레인({@code BoundedTransport}
 * 의 {@code SystemDefaultRoutePlanner(null)})은 따랐고, admin 레인(RESTEasy 가 지은 Apache HttpClient 4.3 엔진 — {@code DefaultRoutePlanner})은
 * 프록시를 보지 않고 대상에 곧바로 붙었다. 프록시는 요청마다 묻는다 — 그래서 이 시험은 AdminClient 를 만든 <b>뒤에</b> 프록시를 건다.
 *
 * <p>대상 {@code kc.invalid} 는 풀리지 않는 이름이다 — 프록시를 지나지 않으면 이름 풀기에서 실패한다. 기본 {@code http.nonProxyHosts} 가
 * localhost · 127.* 를 빼므로 대상은 루프백일 수 없다. 프록시는 절대 URI 요청 줄을 받아 토큰과 사용자를 낸다.
 */
class AdminProxyTest {
  private static final String[] KEYS =
      {"http.proxyHost", "http.proxyPort", "http.nonProxyHosts", "https.proxyHost", "https.proxyPort"};

  /** https 대상은 프록시에 CONNECT 터널을 연다 — 이 흉내는 터널 뒤 TLS 를 하지 않으므로 호출은 전송 실패로 끝난다(요청 줄만 본다). */
  @Test
  @Timeout(30)
  void anHttpsAdminCall_opensAConnectTunnelThroughTheJvmProxy() throws Exception {
    String[] saved = new String[KEYS.length];
    for (int i = 0; i < KEYS.length; i++) saved[i] = System.getProperty(KEYS[i]);
    try (Proxy proxy = new Proxy()) {
      KeycloakConfig cfg = KeycloakConfig.builder().serverUrl("https://kc.invalid").realm("r").clientId("admin-cli")
          .clientSecret("s3cret".toCharArray()).build();
      try (AdminClient admin = new AdminClient(cfg)) {
        System.setProperty("https.proxyHost", "127.0.0.1");
        System.setProperty("https.proxyPort", String.valueOf(proxy.port()));
        System.clearProperty("http.nonProxyHosts");

        assertThrows(KeycloakTransportException.class, () -> admin.users().get("u1"));
        assertFalse(proxy.lines.isEmpty(), "https 호출이 프록시에 닿지 않았다");
        assertEquals("CONNECT kc.invalid:443 HTTP/1.1", proxy.lines.get(0));
      }
    } finally {
      for (int i = 0; i < KEYS.length; i++) {
        if (saved[i] == null) System.clearProperty(KEYS[i]);
        else System.setProperty(KEYS[i], saved[i]);
      }
    }
  }

  @Test
  @Timeout(30)
  void anAdminFacadeCall_goesThroughTheJvmProxy_tokenGrantIncluded() throws Exception {
    String[] saved = new String[KEYS.length];
    for (int i = 0; i < KEYS.length; i++) saved[i] = System.getProperty(KEYS[i]);
    try (Proxy proxy = new Proxy()) {
      KeycloakConfig cfg = KeycloakConfig.builder().serverUrl("http://kc.invalid").realm("r").clientId("admin-cli")
          .clientSecret("s3cret".toCharArray()).build();
      try (AdminClient admin = new AdminClient(cfg)) {
        System.setProperty("http.proxyHost", "127.0.0.1");
        System.setProperty("http.proxyPort", String.valueOf(proxy.port()));
        System.clearProperty("http.nonProxyHosts");

        UserRepresentation user = admin.users().get("u1").orElseThrow();

        assertEquals("alice", user.getUsername());
        assertEquals(List.of(
            "POST http://kc.invalid/realms/r/protocol/openid-connect/token HTTP/1.1",
            "GET http://kc.invalid/admin/realms/r/users/u1 HTTP/1.1"), proxy.lines,
            "토큰 그랜트와 파사드 호출 모두 프록시를 지나야 한다(절대 URI 요청 줄)");
      }
    } finally {
      for (int i = 0; i < KEYS.length; i++) {
        if (saved[i] == null) System.clearProperty(KEYS[i]);
        else System.setProperty(KEYS[i], saved[i]);
      }
    }
  }

  /** 평문 HTTP 프록시 흉내 — 요청 줄을 적고 경로에 따라 토큰 · 사용자를 낸다(연결마다 한 교환, Connection: close). */
  private static final class Proxy implements AutoCloseable {
    final List<String> lines = new CopyOnWriteArrayList<>();
    private final ServerSocket server;
    private final Thread thread;

    Proxy() throws IOException {
      server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
      thread = new Thread(this::serve, "admin-proxy-test");
      thread.setDaemon(true);
      thread.start();
    }

    int port() {
      return server.getLocalPort();
    }

    private void serve() {
      while (!server.isClosed()) {
        try (Socket s = server.accept()) {
          InputStream in = new BufferedInputStream(s.getInputStream());
          String head = readHead(in);
          String line = head.substring(0, head.indexOf("\r\n"));
          lines.add(line);
          int length = 0;
          for (String h : head.split("\r\n")) {
            if (h.toLowerCase(Locale.ROOT).startsWith("content-length:")) length = Integer.parseInt(h.substring(15).trim());
          }
          in.readNBytes(length);
          String body = line.contains("/protocol/openid-connect/token")
              ? "{\"access_token\":\"good\",\"token_type\":\"Bearer\",\"expires_in\":300}"
              : "{\"id\":\"u1\",\"username\":\"alice\"}";
          byte[] b = body.getBytes(StandardCharsets.UTF_8);
          OutputStream out = s.getOutputStream();
          out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + b.length
              + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
          out.write(b);
          out.flush();
        } catch (IOException e) {
          // 닫힘 — 루프가 끝난다
        }
      }
    }

    private static String readHead(InputStream in) throws IOException {
      ByteArrayOutputStream buf = new ByteArrayOutputStream();
      int c;
      while ((c = in.read()) != -1) {
        buf.write(c);
        byte[] b = buf.toByteArray();
        int n = b.length;
        if (n >= 4 && b[n - 4] == '\r' && b[n - 3] == '\n' && b[n - 2] == '\r' && b[n - 1] == '\n') break;
      }
      return buf.toString(StandardCharsets.US_ASCII);
    }

    @Override
    public void close() throws IOException {
      server.close();
    }
  }
}
