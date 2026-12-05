package io.github.xzawed.keycloak;

import io.github.xzawed.keycloak.auth.IntrospectionResult;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAdminException;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;
import java.time.Duration;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * [측정 전용 · 병합 금지] iact — introspection and admin self-grant Content-Type cells against
 * scripts/test/iact-idp.mjs (IACT_URL). One line per (call, cell): IACT|java|&lt;call&gt;|&lt;cell&gt;|&lt;outcome&gt;.
 */
class IactMeasureTest {
  private static final String[] INTRO = {"i0", "i1", "i2", "i3", "i4", "i5", "i6", "i7", "i8",
      "s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "u1", "u2", "v1", "v2", "v3", "x2",
      "z1", "z2", "z3", "z4", "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "k1", "k2", "k3", "k4", "m1", "m2", "m3", "m4", "m5", "m6", "m7", "m8", "m9", "k5", "k6", "m0"};
  private static final String[] RCELLS = {"r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "t1", "t2",
      "w1", "w2", "w3", "x1", "y1", "y2", "y3", "y4", "e1", "e2", "e3", "e4", "e5", "e6", "e7", "e8", "e9", "g1", "g2", "g3", "h1", "h2", "h3", "h4", "h5", "h6", "d1", "d2", "d3", "d4", "d5", "d6", "n1", "n2", "n3", "n4", "d7", "d8", "d9", "h7", "h8", "d0"};
  private static final String[] ADMIN = {"a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7", "a8", "a9", "b0", "b1", "b2", "b3",
      "r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "t1", "t2", "w1", "w2", "w3", "x1",
      "y1", "y2", "y3", "y4", "e1", "e2", "e3", "e4", "e5", "e6", "e7", "e8", "e9", "g1", "g2", "g3", "h1", "h2", "h3", "h4", "h5", "h6", "d1", "d2", "d3", "d4", "d5", "d6", "n1", "n2", "n3", "n4", "d7", "d8", "d9", "h7", "h8", "d0"};

  private static KeycloakConfig cfg(String url, String cell) {
    return KeycloakConfig.builder().serverUrl(url).realm("ia" + cell).clientId("app")
        .clientSecret("s3cr3t-value".toCharArray()).connectTimeout(Duration.ofSeconds(5))
        .readTimeout(Duration.ofSeconds(5)).build();
  }

  private static String err(Throwable e) {
    if (e instanceof KeycloakAuthException a) {
      return a.getClass().getName() + "|code=" + (a.getError() == null ? "" : a.getError()) + "|msg=" + a.getMessage();
    }
    if (e instanceof KeycloakAdminException a) {
      return a.getClass().getName() + "|code=|status=" + a.getStatus() + "|keycloakError=" + a.getKeycloakError()
          + "|msg=" + a.getMessage();
    }
    return e.getClass().getName() + "|code=|msg=" + e.getMessage();
  }

  @Test void measure() {
    String url = System.getenv("IACT_URL");
    Assumptions.assumeTrue(url != null, "IACT_URL unset");
    for (String cell : INTRO) {
      String out;
      try (KeycloakClient kc = KeycloakClient.create(cfg(url, cell))) {
        IntrospectionResult r = kc.auth().introspect("tok-ia");
        out = "ok|active=" + r.isActive() + "/sub=n/a(no field)/username=" + r.getUsername().orElse(null);
      } catch (Throwable e) {
        out = err(e);
      }
      System.out.println("IACT|java|auth().introspect|" + cell + "|" + out);
    }
    for (String cell : ADMIN) {
      String out;
      try (KeycloakClient kc = KeycloakClient.create(cfg(url, cell))) {
        out = "ok|users=" + kc.admin().users().search(null, 0, 1).size();
      } catch (Throwable e) {
        out = err(e);
      }
      System.out.println("IACT|java|admin().users().search|" + cell + "|" + out);
    }
    for (String cell : RCELLS) {
      String out;
      try (KeycloakClient kc = KeycloakClient.create(cfg(url, cell))) {
        out = "ok|access_token=" + kc.auth().clientCredentialsToken().getAccessToken();
      } catch (Throwable e) {
        out = err(e);
      }
      System.out.println("IACT|java|auth.clientCredentials|" + cell + "|" + out);
    }
  }
}
