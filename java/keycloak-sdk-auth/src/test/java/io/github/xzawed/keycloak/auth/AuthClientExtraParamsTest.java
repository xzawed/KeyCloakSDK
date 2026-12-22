package io.github.xzawed.keycloak.auth;
import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

// 인가 URL 에 호출자가 더하는 매개변수(extraParams) — 규칙 · 순서 · 문구는 아홉 언어가 같다(ExtraAuthorizationParams).
// 요청을 세는 로컬 서버 위에서 돌려 네트워크가 0 인지도 본다. Kotlin 자매(AuthClientExtraParamsTest.kt)와 같은 계약이다.
class AuthClientExtraParamsTest {
  private static final URI REDIRECT = URI.create("https://app/cb");
  private static final String BAD_NAME = "invalid extra authorization parameter name";
  private static final Set<String> SDK_PARAMS = Set.of("response_type", "client_id", "redirect_uri", "scope", "state", "nonce",
      "code_challenge", "code_challenge_method");
  private static final String LONG_S = String.valueOf((char) 0x017F);
  private static final String LONE_HIGH = String.valueOf((char) 0xD800);
  private static final String LONE_LOW = String.valueOf((char) 0xDC00);

  private HttpServer server;
  private final AtomicInteger hits = new AtomicInteger();

  @BeforeEach void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", exchange -> {
      hits.incrementAndGet();
      exchange.sendResponseHeaders(500, -1);
      exchange.close();
    });
    server.start();
  }

  @AfterEach void stop() {
    server.stop(0);
    assertEquals(0, hits.get(), "building the URL must not touch the network");
  }

  static Stream<Arguments> accepted() {
    return Stream.of(
        Arguments.of("login_hint", "김 철수+a@ex.com"),
        Arguments.of("prompt", "login"),
        Arguments.of("kc_idp_hint", "google"),
        Arguments.of("max_age", "0"),
        Arguments.of("max_age", "abc"),
        Arguments.of("claims", "{\"id_token\":{\"acr\":null}}"),
        Arguments.of("ui_locales", "ko en"),
        Arguments.of("acr_values", ""),
        Arguments.of("login_hint", "&state=x#f%41"),
        Arguments.of("login_hint", new String(Character.toChars(0x1F600))),
        Arguments.of("X.y_z~0-9", "v"));
  }

  @ParameterizedTest @MethodSource("accepted")
  void anExtraArrivesWithTheExactValue_besideTheSdksOwn(String name, String value) {
    AuthorizationUrlRequest request = client("r").createAuthorizationRequest(REDIRECT, Map.of(name, value));
    Map<String, List<String>> query = query(request.getAuthorizationUrl());
    assertEquals(List.of(value), query.get(name));
    assertSdkParamsOnce(query, request);
    assertEquals(SDK_PARAMS.size() + 1, query.size(), query.keySet().toString());
  }

  @Test void severalExtras_allArrive_andTheRealmSegmentIsKept() {
    Map<String, String> extras = new LinkedHashMap<>();
    accepted().map(Arguments::get).forEach(a -> extras.put((String) a[0], (String) a[1]));
    AuthorizationUrlRequest request = client("a/b é").createAuthorizationRequest(REDIRECT, extras);
    assertEquals("/realms/a%2Fb%20%C3%A9/protocol/openid-connect/auth", request.getAuthorizationUrl().getRawPath());
    assertNull(request.getAuthorizationUrl().getRawFragment());
    Map<String, List<String>> query = query(request.getAuthorizationUrl());
    extras.forEach((name, value) -> assertEquals(List.of(value), query.get(name), name));
    assertSdkParamsOnce(query, request);
    assertEquals(SDK_PARAMS.size() + extras.size(), query.size());
  }

  @Test void withoutExtras_theUrlHasExactlyTheSdksParameters() {
    for (AuthorizationUrlRequest request : List.of(client("r").createAuthorizationRequest(REDIRECT),
        client("r").createAuthorizationRequest(REDIRECT, Map.of()))) {
      Map<String, List<String>> query = query(request.getAuthorizationUrl());
      assertEquals(SDK_PARAMS, query.keySet());
      assertSdkParamsOnce(query, request);
    }
  }

  static Stream<String> reserved() {
    return Stream.of("response_type", "client_id", "redirect_uri", "scope", "state", "nonce", "code_challenge",
        "code_challenge_method", "request", "request_uri", "response_mode", "client_secret", "client_assertion",
        "client_assertion_type", "code_verifier", "Client_Id", "STATE", "Redirect_Uri", "CLIENT_ID");
  }

  @ParameterizedTest @MethodSource("reserved")
  void aReservedName_isRefusedInAnyCase(String name) {
    assertRefused("extra authorization parameter not allowed: " + name, Map.of(name, "CANARY"));
  }

  // 터키어 로캘의 toLowerCase() 는 CLIENT_ID 를 clıent_ıd 로 바꾼다 — 접기가 로캘을 타면 예약 이름이 지나간다.
  @ParameterizedTest @MethodSource("reserved")
  void aReservedName_isRefusedUnderATurkishLocale(String name) {
    Locale before = Locale.getDefault();
    Locale.setDefault(Locale.forLanguageTag("tr-TR"));
    try {
      assertNotEquals("client_id", "CLIENT_ID".toLowerCase(), "premise: the default locale folds I to a dotless i");
      String upper = name.toUpperCase(Locale.ROOT);
      assertRefused("extra authorization parameter not allowed: " + upper, Map.of(upper, "v"));
      assertRefused("duplicate extra authorization parameter: KC_IDP_HINT", ordered("kc_idp_hint", "a", "KC_IDP_HINT", "b"));
    } finally {
      Locale.setDefault(before);
    }
  }

  static Stream<String> badNames() {
    return Stream.of("", "a b", "a=b", "a&b", LONG_S + "tate", "state\n", "login_hint\n", "login_hint%00", "é");
  }

  @ParameterizedTest @MethodSource("badNames")
  void aMalformedName_isRefusedWithoutQuotingIt(String name) {
    assertRefused(BAD_NAME, Map.of(name, "v"));
  }

  @Test void aNullName_isRefused() {
    Map<String, String> extras = new HashMap<>();
    extras.put(null, "v");
    assertRefused(BAD_NAME, extras);
  }

  @Test void aNameGivenTwiceIgnoringCase_isRefused() {
    assertRefused("duplicate extra authorization parameter: PROMPT", ordered("prompt", "login", "PROMPT", "none"));
    assertRefused("duplicate extra authorization parameter: prompt", ordered("Prompt", "login", "prompt", "login"));
  }

  @Test void aValueThatHasNoUtf8Encoding_isRefusedWithoutQuotingIt() {
    String message = "invalid value for extra authorization parameter: Login_Hint";
    for (String value : new String[] {null, "CANARY" + LONE_HIGH, LONE_LOW + "CANARY", "CANARY" + LONE_LOW + LONE_HIGH}) {
      Map<String, String> extras = new HashMap<>();
      extras.put("Login_Hint", value);
      assertRefused(message, extras);
    }
  }

  // 원시 타입으로 넘긴 비문자열 — ClassCastException 이 공개 API 로 새지 않는다.
  @SuppressWarnings({"unchecked", "rawtypes"})
  @Test void aNonStringSmuggledThroughARawMap_isRefused() {
    assertRefused("invalid value for extra authorization parameter: max_age", (Map) Map.of("max_age", 0));
    assertRefused(BAD_NAME, (Map) Map.of(1, "v"));
  }

  // 항목은 준 순서대로, 항목 안에서는 이름 → 예약 → 중복 → 값.
  @Test void theFirstOffendingEntryAndRuleWin() {
    assertRefused("extra authorization parameter not allowed: state", ordered("state", LONE_HIGH, "a b", "v"));
    assertRefused(BAD_NAME, ordered("a b", LONE_HIGH, "state", "v"));
    assertRefused("duplicate extra authorization parameter: PROMPT", ordered("prompt", "login", "PROMPT", LONE_HIGH));
    assertRefused("invalid value for extra authorization parameter: prompt", ordered("prompt", LONE_HIGH, "PROMPT", "v"));
  }

  // redirect_uri 가 먼저다 — SDK 의 절대성 검사도, Nimbus 가 build() 에서 하는 검사(fragment · 금지 scheme · 금지 쿼리)도.
  @ParameterizedTest @ValueSource(strings = {"/cb", "https://app/cb#f", "javascript:alert(1)", "https://app/cb?code=1"})
  void theRedirectUriIsJudgedBeforeTheExtras(String redirect) {
    KeycloakConfigException e = assertThrows(KeycloakConfigException.class,
        () -> client("r").createAuthorizationRequest(URI.create(redirect), Map.of("state", "x")));
    assertTrue(e.getMessage().startsWith("invalid redirect_uri: "), e.getMessage());
  }

  @Test void nullArguments_areRefusedAsTheRedirectUriIs() {
    IllegalArgumentException redirect = assertThrows(IllegalArgumentException.class,
        () -> client("r").createAuthorizationRequest(null, Map.of()));
    assertEquals("redirectUri must not be null", redirect.getMessage());
    IllegalArgumentException extras = assertThrows(IllegalArgumentException.class,
        () -> client("r").createAuthorizationRequest(REDIRECT, null));
    assertEquals("extraParams must not be null", extras.getMessage());
  }

  private void assertRefused(String message, Map<String, String> extras) {
    KeycloakConfigException e = assertThrows(KeycloakConfigException.class,
        () -> client("r").createAuthorizationRequest(REDIRECT, extras));
    assertEquals(message, e.getMessage());
    assertNull(e.getCause());
    StringWriter printed = new StringWriter();
    e.printStackTrace(new PrintWriter(printed, true));
    assertFalse(printed.toString().contains("CANARY"), printed.toString());
  }

  private static void assertSdkParamsOnce(Map<String, List<String>> query, AuthorizationUrlRequest request) {
    for (String name : SDK_PARAMS) {
      assertEquals(1, query.getOrDefault(name, List.of()).size(), name);
    }
    assertEquals(List.of("code"), query.get("response_type"));
    assertEquals(List.of("app"), query.get("client_id"));
    assertEquals(List.of(REDIRECT.toString()), query.get("redirect_uri"));
    assertEquals(List.of("openid"), query.get("scope"));
    assertEquals(List.of(request.getState()), query.get("state"));
    assertEquals(List.of(request.getNonce()), query.get("nonce"));
    assertEquals(List.of("S256"), query.get("code_challenge_method"));
    Set<String> folded = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    folded.addAll(query.keySet());
    assertEquals(query.size(), folded.size(), "two names equal ignoring case: " + query.keySet());
  }

  private static Map<String, String> ordered(String name1, String value1, String name2, String value2) {
    Map<String, String> extras = new LinkedHashMap<>();
    extras.put(name1, value1);
    extras.put(name2, value2);
    return extras;
  }

  private AuthClient client(String realm) {
    KeycloakConfig cfg = KeycloakConfig.builder()
        .serverUrl("http://localhost:" + server.getAddress().getPort()).realm(realm).clientId("app").build();
    return new AuthClient(cfg, OidcMetadata.forRealm(cfg));
  }

  private static Map<String, List<String>> query(URI url) {
    Map<String, List<String>> out = new LinkedHashMap<>();
    for (String pair : url.getRawQuery().split("&")) {
      int eq = pair.indexOf('=');
      assertTrue(eq > 0, "every parameter is name=value: " + pair);
      out.computeIfAbsent(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8), k -> new ArrayList<>())
          .add(URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
    }
    return out;
  }
}
