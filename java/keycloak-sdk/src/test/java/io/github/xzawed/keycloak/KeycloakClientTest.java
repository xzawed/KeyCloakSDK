package io.github.xzawed.keycloak;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.github.xzawed.keycloak.admin.AdminClient;
import io.github.xzawed.keycloak.auth.AuthClient;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import org.junit.jupiter.api.Test;

class KeycloakClientTest {
  @Test void create_wiresAuthAndAdmin() {
    KeycloakConfig c = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("app")
        .clientSecret("s".toCharArray()).build();
    try (KeycloakClient kc = KeycloakClient.create(c)) {
      assertNotNull(kc.auth());
      assertNotNull(kc.admin());
    }
  }

  @Test void create_withoutClientSecret_authWorksWithoutThrowing() {
    KeycloakConfig c = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("public-app").build(); // no clientSecret
    try (KeycloakClient kc = assertDoesNotThrow(() -> KeycloakClient.create(c))) {
      assertNotNull(assertDoesNotThrow(kc::auth));
    }
  }

  @Test void admin_withoutClientSecret_throwsKeycloakConfigExceptionLazily() {
    KeycloakConfig c = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("public-app").build(); // no clientSecret
    KeycloakClient kc = assertDoesNotThrow(() -> KeycloakClient.create(c)); // must not throw eagerly
    assertThrows(KeycloakConfigException.class, kc::admin);
  }

  @Test void of_exposesInjectedAuthAndAdminByIdentity() {
    AuthClient a = mock(AuthClient.class);
    AdminClient d = mock(AdminClient.class);
    try (KeycloakClient kc = KeycloakClient.of(a, d)) {
      assertSame(a, kc.auth());
      assertSame(d, kc.admin());
    }
  }

  @Test void close_delegatesToAdminClose() {
    AuthClient a = mock(AuthClient.class);
    AdminClient d = mock(AdminClient.class);
    KeycloakClient kc = KeycloakClient.of(a, d);
    kc.close();
    verify(d).close();
  }

  // admin after close — 닫힌 파사드의 admin() 은 새 AdminClient 를 짓지도(닫는 사람이 없어 누수) 닫힌 것을 돌려주지도 않는다.
  // 시크릿 없는 설정이라 짓기를 시도하면 KeycloakConfigException 이다 — IllegalStateException 은 짓기 전에 거부했다는 뜻이다.
  @Test void adminAfterClose_neverAccessed_throwsIllegalStateWithoutBuilding() {
    KeycloakConfig c = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("public-app").build(); // no clientSecret
    KeycloakClient kc = KeycloakClient.create(c);
    kc.close();
    IllegalStateException e = assertThrows(IllegalStateException.class, kc::admin);
    assertEquals("KeycloakClient is closed", e.getMessage());
  }

  @Test void adminAfterClose_afterAdminWasBuilt_throwsIllegalStateInsteadOfReturningClosedAdmin() {
    KeycloakConfig c = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("app")
        .clientSecret("s".toCharArray()).build();
    KeycloakClient kc = KeycloakClient.create(c);
    assertNotNull(kc.admin());
    kc.close();
    IllegalStateException e = assertThrows(IllegalStateException.class, kc::admin);
    assertEquals("KeycloakClient is closed", e.getMessage());
  }

  @Test void adminAfterClose_injectedAdmin_throwsIllegalState() {
    AdminClient d = mock(AdminClient.class);
    KeycloakClient kc = KeycloakClient.of(mock(AuthClient.class), d);
    kc.close();
    IllegalStateException e = assertThrows(IllegalStateException.class, kc::admin);
    assertEquals("KeycloakClient is closed", e.getMessage());
  }

  @Test void adminAfterClose_closeIsIdempotent_closesAdminExactlyOnce() {
    AdminClient d = mock(AdminClient.class);
    KeycloakClient kc = KeycloakClient.of(mock(AuthClient.class), d);
    kc.close();
    kc.close();
    verify(d, times(1)).close();
  }

  @Test void adminAfterClose_authStillAvailable() {
    AuthClient a = mock(AuthClient.class);
    KeycloakClient kc = KeycloakClient.of(a, mock(AdminClient.class));
    kc.close();
    assertSame(a, kc.auth());
  }

  @Test void close_withoutAdminEverCreated_doesNotThrowAndDoesNotConstructAdmin() {
    KeycloakConfig c = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("public-app").build(); // no clientSecret
    KeycloakClient kc = assertDoesNotThrow(() -> KeycloakClient.create(c));
    assertDoesNotThrow(kc::close); // admin() never called -> close() must not attempt to build/close an AdminClient
  }
}
