package io.github.xzawed.keycloak.core;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * The {@code User-Agent} of every request this SDK sends, on the auth and the admin lane:
 * {@code keycloak-sdk-java/<version>}. When the {@code http.agent} system property is set, its value comes first, as with
 * {@link java.net.HttpURLConnection}.
 */
public final class UserAgent {
  private static final String NAME = "keycloak-sdk-java";
  private static final Pattern VERSION = Pattern.compile("[0-9][0-9A-Za-z.+-]*");
  // HttpURLConnection 처럼 처음에 한 번 읽는다 — 뒤에 바꾼 http.agent 는 보지 않는다.
  private static final String VALUE = of(System.getProperty("http.agent"), version());

  private UserAgent() {}

  /** The header value. The version is left out when the SDK's own version resource is missing (a repackaged jar). */
  public static String value() {
    return VALUE;
  }

  static String of(String agent, String version) {
    String product = version != null && VERSION.matcher(version).matches() ? NAME + "/" + version : NAME;
    return agent == null || agent.isBlank() ? product : agent + " " + product;
  }

  private static String version() {
    try (InputStream in = UserAgent.class.getResourceAsStream("version.properties")) {
      if (in == null) return null;
      Properties properties = new Properties();
      properties.load(in);
      return properties.getProperty("version");
    } catch (IOException e) {
      return null; // 판을 모를 뿐이다 — 요청은 나가야 한다
    }
  }
}
