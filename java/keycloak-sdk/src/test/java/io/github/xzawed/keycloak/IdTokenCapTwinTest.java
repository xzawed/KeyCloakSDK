package io.github.xzawed.keycloak;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;

/**
 * 묶음 s 계약 E1 의 상한은 두 레인에서 하나다 — auth 는 검증기의 상수({@code JwtValidator.JWT_MAX_BYTES})를 그대로 쓰고, admin 은 auth 를
 * 모르므로(§4) 그 값을 쌍둥이({@code TokenResponseGuard.ID_TOKEN_MAX_BYTES})로 둔다. 둘을 함께 보는 이 모듈이 같음을 잰다 — 교차언어
 * 가드(test-security-defaults.sh)는 검증기의 선언만 읽으므로, 그것이 움직이면 쌍둥이가 홀로 남는 것을 여기서 잡는다.
 */
class IdTokenCapTwinTest {
  @Test void theAdminIdTokenCapIsTheValidatorsCap() throws ReflectiveOperationException {
    assertEquals(constant("io.github.xzawed.keycloak.auth.JwtValidator", "JWT_MAX_BYTES"),
        constant("io.github.xzawed.keycloak.admin.TokenResponseGuard", "ID_TOKEN_MAX_BYTES"));
  }

  private static Object constant(String type, String name) throws ReflectiveOperationException {
    Field f = Class.forName(type).getDeclaredField(name);
    f.setAccessible(true);
    return f.get(null);
  }
}
