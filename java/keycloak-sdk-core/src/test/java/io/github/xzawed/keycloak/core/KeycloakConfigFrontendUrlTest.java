package io.github.xzawed.keycloak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * frontendUrl — 브라우저가 쓰고 Keycloak 이 iss 에 적는 공개 URL(serverUrl 과 다를 때). 설정은 serverUrl 과 같은 규칙 함수로
 * 거부하고 같은 정규형으로 저장한다. 미설정 · 정확히 "" 는 미설정(null)이다. issuer · 엔드포인트 분리는 auth 모듈 FrontendUrlTest.
 */
class KeycloakConfigFrontendUrlTest {
  private static final String PREFIX = "frontendUrl must be an absolute http(s) URL: ";

  private static KeycloakConfig.Builder base() {
    return KeycloakConfig.builder().serverUrl("http://kc-internal.example:8080").realm("r").clientId("app");
  }

  @Test void frontendUrl_unsetOrEmpty_isNull() {
    assertNull(base().build().getFrontendUrl());
    assertNull(base().frontendUrl(null).build().getFrontendUrl());
    assertNull(base().frontendUrl("").build().getFrontendUrl());
  }

  // serverUrl 공유 벡터의 거부 목록 전부 — 같은 사유 · 접두만 frontendUrl · 메시지와 원인 사슬 어디에도 입력이 없다.
  @Test void frontendUrl_refusedLikeServerUrl_withoutEchoingInput() {
    String tab = "http://kc.exa" + (char) 9 + "mple.com";
    List<String> refuse = List.of("ftp://x", "https://user@x", "https://x?q", "kc.example.com", "kc.example:8080",
        "http://kc example.com", "http:foo", "/relative", "http://", "http://[::1", "http://127.0.0.1:65536",
        "http://:8080", " http://kc.example.com", "http://kc.example.com ", " ", tab, "http://kc.example.com/?x=1",
        "http://kc.example.com#f", "http://kc.example.com:0", "http://kc.example.com:+80", "http://::1:80",
        "http://kc.example.com:65536x", "http://user:pw@kc.example.com:8080", "http://@kc.example.com",
        "http://kc.example.com:", "http://[::1]:");
    List<String> failures = new ArrayList<>();
    for (String url : refuse) {
      String serverMessage;
      try {
        base().serverUrl(url).build();
        serverMessage = null;
      } catch (KeycloakConfigException e) {
        serverMessage = e.getMessage();
      }
      try {
        KeycloakConfig built = base().frontendUrl(url).build();
        failures.add("[" + url + "] accepted as " + built.getFrontendUrl());
      } catch (KeycloakConfigException e) {
        // serverUrl 은 필수라 공백만인 값(" ")은 URL 규칙 전에 「Missing required config」 로 거부된다 — frontendUrl 은 선택이고
        // " " 는 정확히 "" 가 아니므로 설정된 값으로 URL 규칙을 지나 공백 사유로 거부된다.
        String want = url.isBlank() ? PREFIX + "contains whitespace or a control character"
            : serverMessage == null ? null : serverMessage.replace("serverUrl must be", "frontendUrl must be");
        if (!e.getMessage().startsWith(PREFIX) || !e.getMessage().equals(want)) {
          failures.add("[" + url + "] message: " + e.getMessage() + " (serverUrl: " + serverMessage + ")");
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
          String rest = String.valueOf(t.getMessage()).replace("userinfo not allowed", "");
          // 공백만인 입력(" ")은 어느 문장에나 들어 있어 되울림 판정이 무의미하다 — 그것만 건너뛴다.
          if (!url.isBlank() && rest.contains(url)) {
            failures.add("[" + url + "] echoed by " + t.getClass().getName());
          }
        }
      }
    }
    assertEquals(List.of(), failures);
  }

  // 정규형 — serverUrl 공유 벡터(KeycloakConfigTest.CANONICAL)와 같은 저장값이다(스킴 소문자 · 앞자리 0 · 기본 포트 생략 · host 그대로).
  @Test void frontendUrl_storedInTheServerUrlCanonicalForm() {
    List<String> failures = new ArrayList<>();
    for (String[] v : KeycloakConfigTest.CANONICAL) {
      String want = base().serverUrl(v[0]).build().getServerUrl();
      String got = base().frontendUrl(v[0]).build().getFrontendUrl();
      if (!want.equals(got)) failures.add("[" + v[0] + "] want " + want + " got " + got);
    }
    assertEquals(List.of(), failures);
    assertEquals("https://Public.Example/", base().frontendUrl("HTTPS://Public.Example:443/").build().getFrontendUrl());
    // serverUrl 은 그대로다.
    assertEquals("http://kc-internal.example:8080",
        base().frontendUrl("https://kc-public.example").build().getServerUrl());
  }
}
