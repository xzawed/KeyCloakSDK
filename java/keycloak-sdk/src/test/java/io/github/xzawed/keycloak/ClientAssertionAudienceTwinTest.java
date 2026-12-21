package io.github.xzawed.keycloak;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.xzawed.keycloak.auth.OidcMetadata;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * private_key_jwt 의 aud 는 두 레인에서 하나다 — auth 는 검증기의 issuer({@code OidcMetadata.getIssuer()})를 그대로 쓰고, admin 은 auth 를
 * 모르므로(§4) 그 계산을 쌍둥이({@code ClientAssertionFilter.issuer})로 둔다. 둘을 함께 보는 이 모듈이 같음을 잰다({@code IdTokenCapTwinTest}
 * 와 같은 모양).
 */
class ClientAssertionAudienceTwinTest {
  @Test void privateKeyJwt_adminAudienceIsTheValidatorsIssuer() throws ReflectiveOperationException {
    Method twin = Class.forName("io.github.xzawed.keycloak.admin.ClientAssertionFilter")
        .getDeclaredMethod("issuer", KeycloakConfig.class);
    twin.setAccessible(true);
    String[][] cases = {
        {"https://kc.example", null, "r"},
        {"https://KC.example:8443/auth/", null, "my realm"},
        {"http://kc.internal:8080//", "https://login.example.com/pub/", "été'~-._/?#%"},
        {"https://kc.example", "https://login.example.com", "a+b"}};
    for (String[] c : cases) {
      KeycloakConfig config = KeycloakConfig.builder().serverUrl(c[0]).frontendUrl(c[1]).realm(c[2]).clientId("app")
          .build();
      assertEquals(OidcMetadata.forRealm(config).getIssuer(), twin.invoke(null, config), String.join(" | ",
          String.valueOf(c[0]), String.valueOf(c[1]), c[2]));
    }
  }
}
