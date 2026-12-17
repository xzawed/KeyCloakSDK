package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@link OAuthErrorCode#carried} — auth 레인의 같은 이름 함수의 쌍둥이(admin 은 auth 를 모른다 — §4). 행은 auth 의
 * {@code OAuthErrorCodeTest} 와 같다 — 둘이 갈리면 여기서 운다. 실제 레인은 {@code AdminTokenResponseTest}.
 */
class OAuthErrorCodeTest {

  @Test
  void keepsOnlyACodeShapedValue() {
    for (String code : List.of("invalid_grant", "slow_down", "a", "a".repeat(64), "_")) {
      assertEquals(code, OAuthErrorCode.carried(code, List.of()), code);
    }
    for (String notCode : Arrays.asList(null, "", "a".repeat(65), "Invalid_grant", "invalid grant", "invalid_grant\n",
        "invalid_grant\r", "invalid_grant\r\n", "\ninvalid_grant", "\rinvalid_grant",
        "invalid_grant2", "Kx7mQ2vT9pLr4WzN8bYc3FhJ6sDa1gE5", "eyJhbGciOiJIUzI1NiJ9.e30.sig", "invalid_granté")) {
      assertEquals(null, OAuthErrorCode.carried(notCode, List.of()), String.valueOf(notCode));
    }
  }

  @Test
  void withholdsAValueThatOverlapsASecretTheRequestSent() {
    assertEquals("invalid_grant", OAuthErrorCode.carried("invalid_grant", List.of("s3cret-Value")));
    assertEquals(null, OAuthErrorCode.carried("mysecret", List.of("mysecret")));
    assertEquals(null, OAuthErrorCode.carried("mysecret_x", List.of("mysecret")), "extended echo");
    assertEquals(null, OAuthErrorCode.carried("mysec", List.of("mysecret")), "truncated echo");
    assertEquals(null, OAuthErrorCode.carried("secret", List.of("mysecret")), "a suffix piece, not only a prefix");
    assertEquals(null, OAuthErrorCode.carried("yse", List.of("mysecret")), "a middle piece");
    assertEquals(null, OAuthErrorCode.carried("x_mysecret", List.of("mysecret")), "the secret behind a prefix");
    assertEquals(null, OAuthErrorCode.carried("fresh", List.of("zzz", "myrefresh")), "a piece of a later value");
    assertEquals(null, OAuthErrorCode.carried("mysecret", Arrays.asList(null, "", "other", "mysecret")));
    assertEquals("invalid_grant", OAuthErrorCode.carried("invalid_grant", Arrays.asList(null, "")),
        "an absent or empty secret is not compared");
    assertEquals(null, OAuthErrorCode.carried("invalid_client", List.of("client")),
        "the price: a secret that is a piece of the code withholds it");
  }

  /**
   * The rows all nine languages share: the overlap ignores ASCII case (an IdP or proxy that echoes the secret lowercased),
   * sees an echo that also drops every char outside {@code [a-z_]}, and the shape is exactly {@code [a-z_]{1,64}}.
   */
  static Stream<Arguments> sharedRows() {
    // V5: U+212A KELVIN SIGN, then "ey" — built from the code point. The fold is ASCII so the nine agree: the sign is
    // dropped (skeleton "ey"), where a Unicode lowercase would keep it as "k" (skeleton "key", which holds "ke").
    String kelvinEy = new String(Character.toChars(0x212A)) + "ey";
    return Stream.of(
        Arguments.of("V1 a lowercased echo", List.of("MySecret"), "mysecret", null),
        Arguments.of("V2 a truncated lowercased echo", List.of("MySecret"), "mysec", null),
        Arguments.of("V3 an extended lowercased echo", List.of("MySecret"), "invalid_mysecret_x", null),
        Arguments.of("V4 control", List.of("MySecret"), "invalid_grant", "invalid_grant"),
        Arguments.of("V5 the fold is ASCII only", List.of(kelvinEy), "ke", "ke"),
        Arguments.of("V6 the shape", List.of(), "invalid__grant", "invalid__grant"),
        Arguments.of("V6 the shape", List.of(), "_", "_"),
        Arguments.of("V7 a projected echo", List.of("Ab3.Cd-9e_F"), "abcde_f", null),
        Arguments.of("V8 a truncated projected echo", List.of("Ab3.Cd-9e_F"), "bcde", null),
        Arguments.of("V9 an extended projected echo", List.of("Ab3.Cd-9e_F"), "invalid_abcde_f", null),
        Arguments.of("V10 the price: a skeleton inside the code", List.of("Un4authorized"), "unauthorized_client", null),
        Arguments.of("V11 control: a JWT's skeleton", List.of("eyJhbGciOiJIUzI1NiJ9.e30.sig"), "invalid_grant",
            "invalid_grant"),
        Arguments.of("V12 a secret with no code char is not compared", List.of("1234-5678"), "invalid_grant",
            "invalid_grant"));
  }

  @ParameterizedTest(name = "{0}: {2}")
  @MethodSource("sharedRows")
  void theOverlapIgnoresAsciiCase(String row, List<String> sent, String value, String expected) {
    assertEquals(expected, OAuthErrorCode.carried(value, sent), row);
  }
}
