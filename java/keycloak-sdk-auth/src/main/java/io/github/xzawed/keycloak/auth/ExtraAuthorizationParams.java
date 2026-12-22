package io.github.xzawed.keycloak.auth;

import com.nimbusds.oauth2.sdk.util.URLUtils;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 인가 URL 에 호출자가 더하는 매개변수(login_hint · prompt · kc_idp_hint …)의 검사와 직렬화 — 아홉 언어가 같은 규칙 · 순서 · 문구다.
 * {@code AuthClient.createAuthorizationRequest} 가 state · PKCE · nonce 를 만들기 전에 부른다(AuthClient 는 단위 커버리지 밖이라 여기 산다).
 *
 * <p>항목마다 이름 → 예약 → 중복 → 값 순서로 본다. 이름을 ASCII 로 좁히는 까닭: Keycloak 은 이름을 대소문자 무시로 비교하고 Java 는
 * U+017F(긴 s)를 {@code S} 로 접어 {@code state} 와 겹친다. 이름 거부는 이름을, 값 거부는 값을 인용하지 않고 원인도 달지 않는다.
 *
 * <p>Nimbus 의 {@code customParameter} 를 쓰지 않고 쿼리 뒤에 직접 붙인다 — 등록된 이름(prompt · max_age · claims …)의 해석을 지나지
 * 않아 값이 그대로 실린다. 인코더는 SDK 자신의 매개변수가 지나는 {@code URLUtils.serializeParameters} 다. Kotlin 자매와 같다.
 */
final class ExtraAuthorizationParams {
  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._~-]+");
  private static final Set<String> RESERVED = Set.of(
      "response_type", "client_id", "redirect_uri", "scope", "state", "nonce", "code_challenge", "code_challenge_method",
      "request", "request_uri", "response_mode", "client_secret", "client_assertion", "client_assertion_type", "code_verifier");

  private ExtraAuthorizationParams() {}

  /** 검사를 지난 매개변수를 쿼리 뒤에 붙일 꼴({@code &name=value…})로 — 없으면 빈 문자열. 원시 타입으로 넘어온 비문자열도 여기서 거부한다. */
  static String querySuffix(Map<?, ?> extraParams) {
    if (extraParams == null) {
      throw new IllegalArgumentException("extraParams must not be null");   // null redirectUri 와 같은 분류 — 호출 계약 위반이다
    }
    Map<String, List<String>> accepted = new LinkedHashMap<>();
    Set<String> seen = new HashSet<>();
    for (Map.Entry<?, ?> entry : extraParams.entrySet()) {
      // matches() 는 전체 일치다 — `$` 처럼 끝의 줄바꿈을 봐주지 않는다.
      if (!(entry.getKey() instanceof String name) || !NAME.matcher(name).matches()) {
        throw refused("invalid extra authorization parameter name");
      }
      String folded = name.toLowerCase(Locale.ROOT);   // 이름은 이미 ASCII 다 — 기본 로캘(터키어 I → ı)만 피하면 된다
      if (RESERVED.contains(folded)) {
        throw refused("extra authorization parameter not allowed: " + name);
      }
      if (!seen.add(folded)) {
        throw refused("duplicate extra authorization parameter: " + name);
      }
      // 짝 없는 서로게이트는 UTF-8 로 못 쓴다 — URLEncoder 는 그것을 던지지 않고 `?` 로 바꿔 싣는다.
      if (!(entry.getValue() instanceof String value) || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
        throw refused("invalid value for extra authorization parameter: " + name);
      }
      accepted.put(name, List.of(value));
    }
    return accepted.isEmpty() ? "" : "&" + URLUtils.serializeParameters(accepted);
  }

  private static KeycloakConfigException refused(String message) {
    return new KeycloakConfigException(message, null);
  }
}
