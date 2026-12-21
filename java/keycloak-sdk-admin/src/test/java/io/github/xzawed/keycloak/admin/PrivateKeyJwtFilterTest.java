package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.xzawed.keycloak.core.ClientAuthentication;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;

/** private_key_jwt 필터 단위 — 설정(SET, 덧붙이지 않음) · 범위 · 폼이 아닌 엔티티는 실패 · 방식별 등록 · issuer 쌍둥이의 모양. */
class PrivateKeyJwtFilterTest {
  private static final String TOKEN = "https://kc.example/realms/r/protocol/openid-connect/token";

  private static KeycloakConfig.Builder base() {
    return KeycloakConfig.builder().serverUrl("https://kc.example").realm("r").clientId("app");
  }

  private static KeycloakConfig pkjwt() {
    return base().clientAuthentication(ClientAuthentication.privateKeyJwt(AdminPrivateKeyJwtTest.pem("rsa2048"))).build();
  }

  private static ClientRequestContext request(String method, String uri, Object entity) {
    ClientRequestContext c = mock(ClientRequestContext.class);
    when(c.getMethod()).thenReturn(method);
    when(c.getUri()).thenReturn(URI.create(uri));
    when(c.getEntity()).thenReturn(entity);
    return c;
  }

  @Test void privateKeyJwt_filter_setsEachFieldOnce_replacingAnyEarlierValue() throws IOException {
    MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
    form.add("grant_type", "client_credentials");
    form.add("client_assertion", "stale");
    form.add("client_assertion", "stale2");
    ClientAssertionFilter f = new ClientAssertionFilter(pkjwt());
    f.filter(request("POST", TOKEN, form));
    String first = form.getFirst("client_assertion");
    f.filter(request("POST", TOKEN, form));
    assertEquals(1, form.get("client_assertion").size());
    assertEquals(List.of(ClientAssertionFilter.ASSERTION_TYPE), form.get("client_assertion_type"));
    assertNotEquals("stale", first);
    assertNotEquals(first, form.getFirst("client_assertion"));  // 돌 때마다 새 assertion
  }

  @Test void privateKeyJwt_filter_leavesOtherRequestsAlone_andRefusesANonFormEntity() throws IOException {
    ClientAssertionFilter f = new ClientAssertionFilter(pkjwt());
    ClientRequestContext get = request("GET", TOKEN, null);
    ClientRequestContext users = request("POST", "https://kc.example/admin/realms/r/users", "{}");
    f.filter(get);
    f.filter(users);
    verify(get, never()).getEntity();
    verify(users, never()).getEntity();
    IOException e = assertThrows(IOException.class,
        () -> f.filter(request("POST", "https://kc.example/realms/r/protocol/openid-connect/logout", "{}")));
    assertEquals(ClientAssertionFilter.NOT_A_FORM, e.getMessage());
  }

  // AdminClient 는 늘 등록한다 — 방식이 private_key_jwt 가 아니면 토큰 POST 의 폼도 건드리지 않는다.
  @Test void privateKeyJwt_filter_isANoOpForOtherModes() throws IOException {
    for (KeycloakConfig c : new KeycloakConfig[] {base().build(), base().clientSecret("s".toCharArray()).build(),
        base().clientAuthentication(ClientAuthentication.tlsClientAuth()).build()}) {
      MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
      form.add("grant_type", "client_credentials");
      ClientRequestContext token = request("POST", TOKEN, form);
      new ClientAssertionFilter(c).filter(token);
      assertEquals(List.of("grant_type"), List.copyOf(form.keySet()));
      verify(token, never()).getEntity();
    }
  }

  @Test void privateKeyJwt_issuer_followsTheValidatorsRule() {
    assertEquals("https://kc.example/realms/r", ClientAssertionFilter.issuer(base().build()));
    assertEquals("https://pub.example/base/realms/a%20b%C3%A9'~",
        ClientAssertionFilter.issuer(base().serverUrl("https://kc.example/x//").frontendUrl("https://pub.example/base//")
            .realm("a bé'~").build()));
  }
}
