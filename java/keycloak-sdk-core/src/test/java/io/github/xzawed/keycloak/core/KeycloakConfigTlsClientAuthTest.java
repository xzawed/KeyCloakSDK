package io.github.xzawed.keycloak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.jupiter.api.Test;

/**
 * clientAuthentication — 시크릿 없는 기밀 클라이언트 인증(RFC 8705 §2.1 tls_client_auth). 미설정은 오늘의 기본값이고, 시크릿과 함께 두면
 * 설정 오류다(시크릿 값을 싣지 않는다). 요청 모양은 auth 모듈 TlsClientAuthRequestShapeTest · admin 모듈 AdminTlsClientAuthTest.
 */
class KeycloakConfigTlsClientAuthTest {
  private static final String SECRET = "zq7tlssecretcanary";

  private static KeycloakConfig.Builder base() {
    return KeycloakConfig.builder().serverUrl("https://kc.example").realm("r").clientId("app");
  }

  @Test void clientAuthentication_unset_isNull() {
    assertNull(base().build().getClientAuthentication());
    assertNull(base().clientAuthentication(null).build().getClientAuthentication());
    assertNull(base().clientSecret(SECRET.toCharArray()).clientAuthentication(null).build().getClientAuthentication());
  }

  @Test void tlsClientAuth_methodEqualityAndRendering() {
    ClientAuthentication tls = ClientAuthentication.tlsClientAuth();
    assertEquals("tls_client_auth", tls.method());
    assertSame(tls, ClientAuthentication.tlsClientAuth());
    assertEquals(tls, ClientAuthentication.tlsClientAuth());
    assertEquals("tls_client_auth".hashCode(), tls.hashCode());
    assertNotEquals(tls, null);
    assertNotEquals(tls, (Object) "tls_client_auth");
    assertEquals("ClientAuthentication[tls_client_auth]", tls.toString());
  }

  // B4 — 인증서를 SDK 에 두지 않아도(프록시 · 메시가 내민다) 받는다. 시크릿은 없다.
  @Test void tlsClientAuth_withoutSslContext_builds() {
    KeycloakConfig c = base().clientAuthentication(ClientAuthentication.tlsClientAuth()).build();
    assertEquals(ClientAuthentication.tlsClientAuth(), c.getClientAuthentication());
    assertNull(c.getSslContext());
    assertNull(c.getClientSecret());
  }

  // B3 — 시크릿 + tls_client_auth 는 설정 오류다. 메시지는 정확히 이것이고 시크릿 값은 메시지 · 원인 사슬 어디에도 없다.
  // 빈 시크릿(char[0])도 설정된 시크릿이다 — 오늘 null 만 「없음」이다.
  @Test void tlsClientAuth_withClientSecret_isConfigError_withoutEchoingTheSecret() {
    for (char[] secret : new char[][] {SECRET.toCharArray(), new char[0]}) {
      KeycloakConfigException e = assertThrows(KeycloakConfigException.class, () -> base().clientSecret(secret)
          .clientAuthentication(ClientAuthentication.tlsClientAuth()).build());
      assertEquals("clientSecret must not be set when client authentication is tls_client_auth", e.getMessage());
      StringWriter trace = new StringWriter();
      e.printStackTrace(new PrintWriter(trace));
      assertFalse(trace.toString().contains(SECRET), trace::toString);
    }
  }
}
