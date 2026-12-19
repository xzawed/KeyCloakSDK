package io.github.xzawed.keycloak.core;
import static org.junit.jupiter.api.Assertions.*;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 설정이 서명 알고리즘 이름을 받을 때 검증기가 공개 JWK 로 실제 검증하는 집합 밖의 이름을 거부한다(등록부
 * signature-algorithms-unchecked-at-config). 고치기 전에는 소문자 {@code rs256} · {@code none} · {@code HS256} · 오타
 * {@code RS265} · {@code EdDSA} 가 설정과 검증기 생성을 지나고, 그 뒤 모든 토큰이 「algorithm not allowed」 로 거부됐다(실측).
 * 집합이 Nimbus 에서 어떻게 나오는지는 auth 의 {@code SupportedSignatureAlgorithmsTest} 가 잰다.
 */
class UnsupportedSignatureAlgorithmTest {
  private static KeycloakConfig.Builder base() {
    return KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app");
  }

  @ParameterizedTest
  @ValueSource(strings = {"rs256", "none", "None", "HS256", "HS384", "HS512", "RS265", "EdDSA", "Ed25519", "Ed448",
      "ES256K", "", " RS256", "RS256 "})
  void unsupportedSignatureAlgorithm_isRefusedAtBuild(String name) {
    KeycloakConfigException e =
        assertThrows(KeycloakConfigException.class, () -> base().signatureAlgorithms(name).build());
    assertEquals("unsupported signature algorithm: " + name, e.getMessage());
  }

  @Test
  void unsupportedSignatureAlgorithm_firstOffenderInListOrderIsNamed() {
    KeycloakConfigException e = assertThrows(KeycloakConfigException.class,
        () -> base().signatureAlgorithms("RS256", "none", "HS256").build());
    assertEquals("unsupported signature algorithm: none", e.getMessage());
  }

  @Test
  void unsupportedSignatureAlgorithm_emptyListKeepsItsOwnMessage() {
    KeycloakConfigException e =
        assertThrows(KeycloakConfigException.class, () -> base().signatureAlgorithms().build());
    assertEquals("signatureAlgorithms must be non-empty", e.getMessage());
  }

  @Test
  void unsupportedSignatureAlgorithm_everyVerifiableValueIsAccepted() {
    List<String> all = List.of("RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "ES512");
    for (String name : all) {
      assertEquals(List.of(name), base().signatureAlgorithms(name).build().getSignatureAlgorithms(), name);
    }
    assertEquals(all, base().signatureAlgorithms(all.toArray(String[]::new)).build().getSignatureAlgorithms());
  }
}
