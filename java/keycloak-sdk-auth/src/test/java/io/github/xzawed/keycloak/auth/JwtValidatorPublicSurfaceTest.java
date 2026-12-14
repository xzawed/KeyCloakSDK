package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

// §4: Nimbus types stay behind the facade. The one public JwtValidator signature that carried one — forRealm(…,
// Set<JWSAlgorithm>, …) — is deprecated (removed in 2.0); every other public signature must be Nimbus-free.
class JwtValidatorPublicSurfaceTest {

  @Test
  void publicNonDeprecatedSignaturesCarryNoNimbusType() {
    List<String> leaks = new ArrayList<>();
    for (Method m : JwtValidator.class.getDeclaredMethods()) {
      if (!Modifier.isPublic(m.getModifiers()) || m.isAnnotationPresent(Deprecated.class)) {
        continue;
      }
      List<Type> types = new ArrayList<>(List.of(m.getGenericParameterTypes()));
      types.add(m.getGenericReturnType());
      for (Type t : types) {
        if (t.getTypeName().contains("com.nimbusds")) {
          leaks.add(m + " → " + t.getTypeName());
        }
      }
    }
    assertEquals(List.of(), leaks);
  }

  @Test
  void aNimbusFreeForRealmExists() throws NoSuchMethodException {
    Method m = JwtValidator.class.getMethod("forRealm", OidcMetadata.class,
        io.github.xzawed.keycloak.core.KeycloakConfig.class, String.class);
    assertTrue(Modifier.isStatic(m.getModifiers()));
    assertTrue(!m.isAnnotationPresent(Deprecated.class));
  }
}
