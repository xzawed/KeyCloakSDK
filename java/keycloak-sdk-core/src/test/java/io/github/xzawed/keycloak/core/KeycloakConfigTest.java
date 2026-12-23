package io.github.xzawed.keycloak.core;
import static org.junit.jupiter.api.Assertions.*;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class KeycloakConfigTest {
  @Test void buildsWithDefaults() {
    KeycloakConfig c = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("app").build();
    assertEquals("https://kc.example.com", c.getServerUrl());
    assertEquals(Duration.ofSeconds(30), c.getClockSkew());
    assertEquals(Duration.ofSeconds(30), c.getJwksMinRefetch());
  }
  @Test void jwksMinRefetchCustomValueReflected() {
    KeycloakConfig c = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("app").jwksMinRefetch(Duration.ofSeconds(120)).build();
    assertEquals(Duration.ofSeconds(120), c.getJwksMinRefetch());
  }
  @Test void missingRealm_throwsConfigException() {
    KeycloakConfig.Builder b = KeycloakConfig.builder().serverUrl("https://kc.example.com").clientId("app");
    assertThrows(KeycloakConfigException.class, b::build);
  }
  @Test void missingServerUrl_throwsConfigException() {
    KeycloakConfig.Builder b = KeycloakConfig.builder().realm("r").clientId("app");
    assertThrows(KeycloakConfigException.class, b::build);
  }
  @Test void missingClientId_throwsConfigException() {
    KeycloakConfig.Builder b = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r");
    assertThrows(KeycloakConfigException.class, b::build);
  }
  @Test void blankServerUrl_throwsConfigException() {
    // null 분기뿐 아니라 isBlank() 분기(공백만 있는 값)도 커버한다.
    KeycloakConfig.Builder b = KeycloakConfig.builder().serverUrl("   ").realm("r").clientId("app");
    assertThrows(KeycloakConfigException.class, b::build);
  }
  @Test void blankClientId_throwsConfigException() {
    KeycloakConfig.Builder b = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("   ");
    assertThrows(KeycloakConfigException.class, b::build);
  }
  @Test void clientSecret_isDefensivelyCopied() {
    char[] secret = "s3cr3t".toCharArray();
    KeycloakConfig c = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app")
        .clientSecret(secret).build();
    secret[0] = 'X';
    assertArrayEquals("s3cr3t".toCharArray(), c.getClientSecret());
  }
  @Test void getClientSecret_returnedArrayMutation_doesNotAffectInternalCopy() {
    // getClientSecret()이 매번 방어적 복사본을 반환하는지 검증: 반환값을 변조해도 내부 상태는 불변.
    KeycloakConfig c = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app")
        .clientSecret("s3cr3t".toCharArray()).build();
    char[] returned = c.getClientSecret();
    // ⚠️ 억제가 아니라 어서션이다(SonarCloud javabugs:S2259). `getClientSecret()`은 **정말로**
    // null을 반환할 수 있다 — 퍼블릭/PKCE 클라이언트에는 시크릿이 없다(이 저장소의 알려진 게차:
    // 그 null을 무조건 문자열화하던 코드가 맨 NPE를 냈다). 여기서는 시크릿을 준 설정이므로
    // non-null이 계약이고, 그 계약을 명시하면 정적분석의 지적이 사라지면서 테스트 의도도 분명해진다.
    assertNotNull(returned, "시크릿을 준 설정은 방어복사본을 반환해야 한다");
    returned[0] = 'X';
    assertArrayEquals("s3cr3t".toCharArray(), c.getClientSecret());
  }
  @Test void clientSecret_defaultsToNull() {
    KeycloakConfig c = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app").build();
    assertNull(c.getClientSecret());
  }
  @Test void expectedAudience_defaultsToClientId() {
    // 미설정이면 기존 동작 그대로 — 기대 audience는 clientId다(하위 호환).
    KeycloakConfig c = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app").build();
    assertEquals("app", c.getExpectedAudience());
  }
  @Test void expectedAudience_customValueOverridesClientId() {
    // 기본 realm은 client-credentials 토큰의 aud에 client id를 넣지 않는다 — 리소스 서버 이름 등
    // 실제 발급되는 audience로 재정의할 수 있어야 한다.
    KeycloakConfig c = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app")
        .expectedAudience("my-api").build();
    assertEquals("my-api", c.getExpectedAudience());
  }
  @Test void signatureAlgorithms_defaultsToRs256() {
    KeycloakConfig c = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app").build();
    assertEquals(java.util.List.of("RS256"), c.getSignatureAlgorithms());
  }
  @Test void signatureAlgorithms_customValuesReflected() {
    KeycloakConfig c = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app")
        .signatureAlgorithms("ES256", "RS256").build();
    assertEquals(java.util.List.of("ES256", "RS256"), c.getSignatureAlgorithms());
  }
  @Test void emptySignatureAlgorithms_throwsConfigException() {
    // 빈 집합은 알고리즘 핀을 무력화한다(핀 없이는 alg 혼동에 노출) — 거부한다.
    KeycloakConfig.Builder b = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app")
        .signatureAlgorithms();
    assertThrows(KeycloakConfigException.class, b::build);
  }
  @Test void customValues_areReflectedInGetters() {
    KeycloakConfig c = KeycloakConfig.builder()
        .serverUrl("https://kc.example.com").realm("r").clientId("app")
        .scopes("openid", "profile")
        .connectTimeout(Duration.ofSeconds(5))
        .readTimeout(Duration.ofSeconds(15))
        .clockSkew(Duration.ofSeconds(60))
        .build();
    assertEquals("r", c.getRealm());
    assertEquals("app", c.getClientId());
    assertEquals(java.util.List.of("openid", "profile"), c.getScopes());
    assertEquals(Duration.ofSeconds(5), c.getConnectTimeout());
    assertEquals(Duration.ofSeconds(15), c.getReadTimeout());
    assertEquals(Duration.ofSeconds(60), c.getClockSkew());
  }

  // ── toString 검열 ──────────────────────────────────────────────────────────
  // ⚠️ 이 타입들은 **생략으로 안전**하다 — toString 을 선언하지 않아 `Object.toString()` 이
  // `클래스@해시` 만 찍는다. 그 안전 근거는 **선언의 부재**라서, 누가 toString 을 손으로 쓰거나
  // record 로 바꾸면 조용히 사라진다.
  //
  // ⚠️ **모양(record 인가)이 아니라 행위(비밀이 찍히는가)를 단언한다.** 모양 단언은 대리지표라
  // 틀린 양쪽을 만든다 — 실측(JDK 21, 2026-09-13):
  //   · `record R(char[] s)` 는 `Arrays.toString` 이 아니라 **배열 identity**(`[C@7c41…`)를 찍는다
  //     → char[] 비밀을 가진 타입은 record 가 돼도 **안 샌다**(모양 단언은 거짓 양성)
  //   · `record R(String s)` 는 **원문을 찍는다** → 이쪽만 진짜 위험
  //   · 마스킹 toString 을 가진 타입을 담은 record 도 **안 샌다**(TokenSet 보유 타입들)
  // 행위 단언은 그 셋을 자동으로 옳게 가른다. 게다가 「record + 마스킹 toString」이라는
  // **정당한 해법**을 모양 단언은 막지만 행위 단언은 통과시킨다.
  @Test void toString_doesNotLeakClientSecret() {
    KeycloakConfig c = KeycloakConfig.builder()
        .serverUrl("https://kc").realm("r").clientId("app")
        .clientSecret("SECRET-CENSUS".toCharArray()).build();
    assertFalse(String.valueOf(c).contains("SECRET-CENSUS"),
        "KeycloakConfig 의 기본 문자열 표현이 clientSecret 을 원문으로 찍는다");
  }

  @Test void builderToString_doesNotLeakClientSecret() {
    KeycloakConfig.Builder b = KeycloakConfig.builder()
        .serverUrl("https://kc").realm("r").clientId("app")
        .clientSecret("SECRET-CENSUS".toCharArray());
    assertFalse(String.valueOf(b).contains("SECRET-CENSUS"),
        "Builder 의 기본 문자열 표현이 clientSecret 을 원문으로 찍는다(가변이라 record 는 안 되지만 손으로 쓴 toString 은 가능하다)");
  }

  // ⚠️ 형식이 틀린 serverUrl 은 build() 에서 거부한다 — 전에는 첫 호출에서 하위 예외가 공개 API 로 샜다
  // (상대 URL 은 Nimbus SerializeException 자체, 공백은 URI.create 의 IAE, `http://::1` 은 SerializeException —
  // 실측 2026-09-25). 메시지는 입력을 되울리지 않는다. Kotlin 자매(`ConfigTest`)와 같은 계약이다.
  @Test void malformedServerUrl_throwsConfigExceptionWithoutEchoingInput() {
    // 범위 밖 포트는 URI·URL 어느 쪽도 보지 않아 연결 시점에 IAE("port out of range")로 샜다 — 독립 레그 실측.
    // 밑줄 호스트는 URI 가 포트를 읽지 못하므로(registry-based) 그쪽도 함께 본다.
    for (String url : List.of("kc.example.com", "http://kc example.com", "ftp://kc.example.com", "http:foo", "http://::1",
        "http://127.0.0.1:65536", "http://kc_server:70000")) {
      KeycloakConfigException e = assertThrows(KeycloakConfigException.class,
          () -> base().serverUrl(url).build(), url);
      assertTrue(e.getMessage().startsWith("serverUrl must be an absolute http(s) URL: "), e.getMessage());
      assertFalse(e.getMessage().contains(url), e.getMessage());
    }
  }

  // 대조군 — 밑줄 호스트는 java.net.URI 가 registry-based authority 로 읽어 getHost() 가 null 이지만, docker
  // compose 서비스 이름이 흔히 그 모양이라 받아야 한다(host 를 요구하면 회귀다).
  @Test void absoluteHttpServerUrl_isAccepted_includingUnderscoreHost() {
    for (String url : List.of("http://keycloak_server:8080", "https://kc.example.com/auth", "http://127.0.0.1:8080",
        "https://kc.example.com////", "http://127.0.0.1:65535")) {
      assertEquals(url, base().serverUrl(url).build().getServerUrl());
    }
    // 스킴은 정규형(소문자)으로 저장한다 — Keycloak 의 iss 가 그 모양이다.
    assertEquals("http://kc.example.com", base().serverUrl("HTTP://kc.example.com").build().getServerUrl());
  }

  // 아홉 언어 공유 벡터(한 표) — 거부: 설정 오류 · 메시지 접두 · 메시지와 원인 사슬 어디에도 입력이 없다. 수락: 생성되고
  // 저장값은 입력 그대로다(Java 설정은 끝 슬래시를 떼지 않는다 — 떼는 자리는 OidcMetadata). 실패를 모아 한 번에 보인다.
  @Test void configServerUrlVectors() {
    String tab = "http://kc.exa" + (char) 9 + "mple.com";
    List<String> refuse = List.of("kc.example.com", "kc.example:8080", "http://kc example.com", "ftp://kc.example.com",
        "http:foo", "/relative", "http://", "http://[::1", "http://127.0.0.1:65536", "http://:8080",
        " http://kc.example.com", "http://kc.example.com ", tab, "http://kc.example.com/?x=1",
        "http://kc.example.com#f", "http://kc.example.com:0", "http://kc.example.com:+80", "http://::1:80",
        "http://kc.example.com:65536x", "http://user@kc.example.com", "http://user:pw@kc.example.com:8080",
        "http://@kc.example.com", "http://kc.example.com:", "http://[::1]:");
    // 사유는 고정 문자열뿐이다 — 입력 조각(따옴표로 인용된 파서 텍스트)이 실리면 안 된다. URI 사유(getReason)는 입력을 싣지 않는다.
    java.util.Set<String> reasons = java.util.Set.of("contains whitespace or a control character", "not absolute",
        "scheme must be http or https", "missing authority", "query or fragment not allowed", "unparseable",
        "missing host", "port must be digits", "port out of range", "Expected authority",
        "Expected closing bracket for IPv6 address", "userinfo not allowed");
    String prefix = "serverUrl must be an absolute http(s) URL: ";
    // 수락 → 저장값(정규형: 스킴 소문자 · 기본 포트 생략 — 끝 슬래시는 그대로).
    Map<String, String> accept = new java.util.LinkedHashMap<>();
    for (String same : List.of("http://keycloak_server:8080", "https://kc.example.com/auth", "http://127.0.0.1:8080",
        "https://kc.example.com////", "http://127.0.0.1:65535", "http://[::1]:8080")) {
      accept.put(same, same);
    }
    accept.put("HTTP://kc.example.com", "http://kc.example.com");
    List<String> failures = new java.util.ArrayList<>();
    for (String url : refuse) {
      KeycloakConfig built;
      try {
        built = base().serverUrl(url).build();
      } catch (KeycloakConfigException e) {
        if (!e.getMessage().startsWith(prefix) || e.getMessage().contains("\"")
            || !reasons.contains(e.getMessage().substring(Math.min(prefix.length(), e.getMessage().length()))))
          failures.add("[" + url + "] message: " + e.getMessage());
        for (Throwable t = e; t != null; t = t.getCause()) {
          if (String.valueOf(t.getMessage()).contains(url)) failures.add("[" + url + "] echoed by " + t.getClass().getName());
        }
        continue;
      }
      failures.add("[" + url + "] accepted as " + built.getServerUrl());
    }
    accept.forEach((url, want) -> {
      try {
        String stored = base().serverUrl(url).build().getServerUrl();
        if (!want.equals(stored)) failures.add("[" + url + "] stored as " + stored);
      } catch (KeycloakConfigException e) {
        failures.add("[" + url + "] refused: " + e.getMessage());
      }
    });
    assertEquals(List.of(), failures);
  }

  // 아홉 언어 공유 정규형 벡터 — serverUrl → realm `r` 의 issuer. Keycloak 26.6.4 의 iss 는 스킴 소문자 · 기본 포트 없음 ·
  // 0 으로 채운 포트 없음 · userinfo 없음이고 host 대소문자는 그대로다. 설정이 노출하는 serverUrl 이 그 정규형이다(Java 는 끝
  // 슬래시를 떼지 않는다 — 떼는 자리는 OidcMetadata). issuer 대조는 auth 모듈 ConfigServerUrlCanonicalTest.
  static final String[][] CANONICAL = {
      {"HTTP://kc.example.com", "http://kc.example.com/realms/r"},
      {"Https://KC.example.com:443/auth/", "https://KC.example.com/auth/realms/r"},
      {"http://kc.example.com:80", "http://kc.example.com/realms/r"},
      {"https://kc.example.com:443", "https://kc.example.com/realms/r"},
      {"http://kc.example.com:443", "http://kc.example.com:443/realms/r"},
      {"https://kc.example.com:80", "https://kc.example.com:80/realms/r"},
      {"http://kc.example.com:080", "http://kc.example.com/realms/r"},
      {"http://kc.example.com:08080", "http://kc.example.com:8080/realms/r"},
      {"http://KC.Example.COM:8080", "http://KC.Example.COM:8080/realms/r"},
      {"http://[::1]:80", "http://[::1]/realms/r"},
      {"http://[::1]:8080/", "http://[::1]:8080/realms/r"},
      {"HTTP://kc.example.com:80/auth", "http://kc.example.com/auth/realms/r"},
      {"http://kc.example.com:8080/Auth", "http://kc.example.com:8080/Auth/realms/r"},
  };

  @Test void configServerUrlCanonical_storedValueIsTheCanonicalForm() {
    List<String> failures = new java.util.ArrayList<>();
    for (String[] v : CANONICAL) {
      String want = v[1].substring(0, v[1].length() - "/realms/r".length()) + (v[0].endsWith("/") ? "/" : "");
      String got = base().serverUrl(v[0]).build().getServerUrl();
      if (!want.equals(got)) failures.add("[" + v[0] + "] want " + want + " got " + got);
    }
    assertEquals(List.of(), failures);
  }

  // userinfo 는 거부한다 — 메시지는 고정이고 입력의 어느 조각(user · pw)도 싣지 않는다. 빈 포트(`host:`)는 포트 0 과 같은 거부다.
  @Test void configServerUrlCanonical_userinfoAndEmptyPortRefused() {
    for (String url : List.of("http://user@kc.example.com", "http://user:pw@kc.example.com:8080", "http://@kc.example.com")) {
      KeycloakConfigException e = assertThrows(KeycloakConfigException.class, () -> base().serverUrl(url).build(), url);
      assertEquals("serverUrl must be an absolute http(s) URL: userinfo not allowed", e.getMessage(), url);
      // 고정 사유 「userinfo not allowed」 자체가 `user` 를 품으므로 그것을 뺀 나머지에서 입력 조각을 찾는다.
      String rest = e.getMessage().replace("userinfo not allowed", "");
      assertFalse(rest.contains("user") || rest.contains("pw"), url);
      assertNull(e.getCause(), url);
    }
    String portZero = assertThrows(KeycloakConfigException.class,
        () -> base().serverUrl("http://kc.example.com:0").build()).getMessage();
    for (String url : List.of("http://kc.example.com:", "http://[::1]:")) {
      assertEquals(portZero, assertThrows(KeycloakConfigException.class, () -> base().serverUrl(url).build(), url)
          .getMessage(), url);
    }
  }

  // expectedAudience 가 정확히 "" 이면 미설정과 같다(clientId). 공백만 있는 값은 그대로 기대값이다.
  @Test void expectedAudienceEmpty_meansUnset_whitespaceStaysLiteral() {
    assertEquals("app", base().expectedAudience("").build().getExpectedAudience());
    assertEquals(" ", base().expectedAudience(" ").build().getExpectedAudience());
  }

  // ⚠️ 0 이하·1ms 미만·int 밀리초 초과·Long 오버플로·null 은 build() 에서 거부한다 — 전에는 Nimbus HTTPRequest 가
  // 사용 시점에 IAE·ArithmeticException·NPE 로 거부해 샜다(실측). 1ms 미만은 0 이 되어 무한 대기다.
  @Test void timeoutsOutOfRange_throwConfigException() {
    List<Duration> bad = Arrays.asList(Duration.ZERO, Duration.ofMillis(-1), Duration.ofNanos(1),
        Duration.ofMillis(Integer.MAX_VALUE + 1L), Duration.ofSeconds(Long.MAX_VALUE), null);
    for (Duration d : bad) {
      KeycloakConfigException connect = assertThrows(KeycloakConfigException.class,
          () -> base().connectTimeout(d).build(), "connectTimeout " + d);
      assertTrue(connect.getMessage().contains("connectTimeout"), connect.getMessage());
      KeycloakConfigException read = assertThrows(KeycloakConfigException.class,
          () -> base().readTimeout(d).build(), "readTimeout " + d);
      assertTrue(read.getMessage().contains("readTimeout"), read.getMessage());
    }
    for (Duration d : List.of(Duration.ofMillis(1), Duration.ofMillis(Integer.MAX_VALUE))) {
      assertEquals(d, base().connectTimeout(d).build().getConnectTimeout());
      assertEquals(d, base().readTimeout(d).build().getReadTimeout());
    }
  }

  // null 배열·null 원소는 build() 에서 거부한다 — 전에는 Arrays.asList·List.copyOf 가 JDK NPE 로 공개 API 에
  // 샜다(독립 레그 실측). 설정값이므로 다른 builder 검증과 같은 KeycloakConfigException 이다.
  @Test void nullScopesOrSignatureAlgorithms_throwConfigException() {
    java.util.List<java.util.function.Supplier<KeycloakConfig.Builder>> bad = List.of(
        () -> base().scopes((String[]) null), () -> base().scopes((String) null), () -> base().scopes("openid", null),
        () -> base().signatureAlgorithms((String[]) null), () -> base().signatureAlgorithms((String) null),
        () -> base().signatureAlgorithms("RS256", null));
    for (int i = 0; i < bad.size(); i++) {
      java.util.function.Supplier<KeycloakConfig.Builder> b = bad.get(i);
      KeycloakConfigException e = assertThrows(KeycloakConfigException.class, () -> b.get().build(), "case " + i);
      assertTrue(e.getMessage().endsWith("must not be null or contain null"), e.getMessage());
    }
  }

  // null 은 첫 validate() 에서 JDK NPE 로 샜다(실측 2026-09-25: clockSkew · jwksMinRefetch 둘 다). 음수는 새지
  // 않지만 의미가 없어 자매(go·dotnet·node·python·php)처럼 생성 시 거부한다. 0 은 허용한다.
  @Test void clockSkewAndJwksMinRefetch_nullOrNegative_throwConfigException() {
    for (Duration d : Arrays.asList(null, Duration.ofSeconds(-1))) {
      KeycloakConfigException skew = assertThrows(KeycloakConfigException.class,
          () -> base().clockSkew(d).build(), "clockSkew " + d);
      assertEquals("clockSkew must be >= 0", skew.getMessage());
      KeycloakConfigException refetch = assertThrows(KeycloakConfigException.class,
          () -> base().jwksMinRefetch(d).build(), "jwksMinRefetch " + d);
      assertEquals("jwksMinRefetch must be >= 0", refetch.getMessage());
    }
    assertEquals(Duration.ZERO, base().clockSkew(Duration.ZERO).build().getClockSkew());
    assertEquals(Duration.ZERO, base().jwksMinRefetch(Duration.ZERO).build().getJwksMinRefetch());
  }

  // 검증기는 clockSkew 를 Nimbus 의 int 초(setMaxClockSkew)로 넘긴다 — 정수 초가 Integer.MAX_VALUE 를 넘으면 (int) 가
  // 감겨 2^31 초는 음수가, 2^32+30 초는 30 초가 됐다(조용히 다른 허용폭). 설정이 음수 거부와 같은 모양으로 거부한다.
  @Test void clockSkewOverflow_beyondIntegerMaxSeconds_throwsConfigException() {
    long max = Integer.MAX_VALUE;
    for (Duration d : List.of(Duration.ofSeconds(max + 1), Duration.ofSeconds((1L << 32) + 30),
        Duration.ofSeconds(Long.MAX_VALUE), Duration.ofSeconds(max + 1, 1))) {
      KeycloakConfigException e = assertThrows(KeycloakConfigException.class,
          () -> base().clockSkew(d).build(), "clockSkew " + d);
      assertEquals("clockSkew must be <= " + Integer.MAX_VALUE + " seconds", e.getMessage());
      assertNull(e.getCause());
    }
  }

  // 경계와 소수 초 — 정수 초가 Integer.MAX_VALUE 이하면 받는다. 소수 초는 예전처럼 내림이다(더 엄격하다 — 허용폭을 넓히지
  // 않는다). 1500 ms 는 오늘 빌드되는 설정이라 계속 빌드돼야 한다.
  @Test void clockSkewOverflow_integerMaxSecondsAndSubSecondValuesStillAccepted() {
    for (Duration d : List.of(Duration.ofSeconds(Integer.MAX_VALUE), Duration.ofSeconds(Integer.MAX_VALUE, 999_999_999),
        Duration.ofMillis(1500), Duration.ofMillis(1))) {
      assertEquals(d, assertDoesNotThrow(() -> base().clockSkew(d).build(), "clockSkew " + d).getClockSkew());
    }
  }

  // 밀리초로 못 나타내는 jwksMinRefetch 는 첫 validate() 의 toMillis() 에서 ArithmeticException 으로 샜다(독립
  // 레그의 927 사례 표에서 남은 둘, 실측). 5 분 이상은 JwtValidator 가 이미 KeycloakConfigException 으로 거부한다.
  @Test void jwksMinRefetchBeyondMillis_throwsConfigException() {
    for (Duration d : List.of(Duration.ofSeconds(Long.MAX_VALUE), Duration.ofSeconds(Long.MAX_VALUE / 1000 + 1))) {
      KeycloakConfigException e = assertThrows(KeycloakConfigException.class,
          () -> base().jwksMinRefetch(d).build(), "jwksMinRefetch " + d);
      assertEquals("jwksMinRefetch is too large", e.getMessage());
    }
  }

  private static KeycloakConfig.Builder base() {
    return KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app");
  }
  // 설정된 realm 이 "." · ".." 이면 요청 경로(/admin/realms/{realm}, /realms/{realm}/…)가 접힌다 — 설정 단계에서 거부한다.
  @Test void configRealmDotSegment_isRejectedAtBuildTime() {
    for (String bad : new String[] {".", ".."}) {
      KeycloakConfig.Builder b = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm(bad).clientId("app");
      KeycloakConfigException e = assertThrows(KeycloakConfigException.class, b::build);
      assertTrue(e.getMessage().contains("cannot be \".\" or \"..\""), e.getMessage());
      assertTrue(e.getMessage().contains("realm"), e.getMessage());
    }
  }
  // 짝 없는 서로게이트는 UTF-8 이 없다 — getBytes 가 '?' 로 바꿔 다른 realm 의 이름(%3F)을 내보냈다.
  @Test void configRealmWithoutUtf8Encoding_isRejectedAtBuildTime() {
    for (String bad : new String[] {String.valueOf((char) 0xD800), "a" + (char) 0xDC00}) {
      KeycloakConfig.Builder b = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm(bad).clientId("app");
      assertEquals("realm has no valid UTF-8 encoding", assertThrows(KeycloakConfigException.class, b::build).getMessage());
    }
    String ok = new String(Character.toChars(0x1F600)) + (char) 0xFFFD + (char) 0xE9;
    assertEquals(ok, KeycloakConfig.builder().serverUrl("https://kc.example.com").realm(ok).clientId("app").build().getRealm());
  }
  @Test void configRealmDotSegment_otherValuesStayAccepted() {
    for (String ok : new String[] {"%2e%2e", "a/b", "...", "myrealm", "a b"}) {
      assertEquals(ok, KeycloakConfig.builder().serverUrl("https://kc.example.com").realm(ok).clientId("app").build().getRealm());
    }
  }
}
