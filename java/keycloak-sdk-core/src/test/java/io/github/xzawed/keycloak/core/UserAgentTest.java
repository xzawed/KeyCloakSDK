package io.github.xzawed.keycloak.core;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class UserAgentTest {
  /** 빌드가 version.properties 를 채웠다 — 못 채우면({@code ${project.version}}) 이름만 남는다. */
  @Test void value_carriesTheBuiltVersion() {
    assertTrue(UserAgent.value().matches("keycloak-sdk-java/[0-9]+\\.[0-9]+\\.[0-9]+[0-9A-Za-z.-]*"), UserAgent.value());
  }

  @Test void of_putsHttpAgentFirstAndDropsAnUnknownVersion() {
    assertEquals("keycloak-sdk-java/1.4.0", UserAgent.of(null, "1.4.0"));
    assertEquals("probe/1 keycloak-sdk-java/1.4.0", UserAgent.of("probe/1", "1.4.0"));
    assertEquals("keycloak-sdk-java/1.5.0-SNAPSHOT", UserAgent.of(" ", "1.5.0-SNAPSHOT"));
    assertEquals("keycloak-sdk-java", UserAgent.of(null, null));
    assertEquals("keycloak-sdk-java", UserAgent.of(null, "${project.version}"));
  }
}
