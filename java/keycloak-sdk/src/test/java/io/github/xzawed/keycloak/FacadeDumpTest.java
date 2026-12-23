package io.github.xzawed.keycloak;

import static org.junit.jupiter.api.Assertions.*;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.admin.AdminClient;
import io.github.xzawed.keycloak.auth.AuthorizationUrlRequest;
import io.github.xzawed.keycloak.auth.ClientCredentialsTokenProvider;
import io.github.xzawed.keycloak.auth.IntrospectionResult;
import io.github.xzawed.keycloak.auth.Pkce;
import io.github.xzawed.keycloak.auth.ValidatedToken;
import io.github.xzawed.keycloak.core.ClientAuthentication;
import io.github.xzawed.keycloak.core.InMemoryTokenStore;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.TokenSet;
import io.github.xzawed.keycloak.core.exception.KeycloakAdminException;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import io.github.xzawed.keycloak.core.exception.KeycloakConflictException;
import io.github.xzawed.keycloak.core.exception.KeycloakForbiddenException;
import io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException;
import io.github.xzawed.keycloak.core.exception.KeycloakSdkException;
import io.github.xzawed.keycloak.core.exception.KeycloakTransportException;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * 바닥 계약(기본 문자열 표현이 비밀을 찍지 않는다)을 **손으로 고른 값 타입이 아니라 도달 가능한 객체 전부**에
 * 건다. Go {@code facade_dump_test.go} · PHP {@code FacadeDumpTest.php} 와 같은 모양이다. Java 의 바닥은
 * {@code String.valueOf(obj)} · {@code obj.toString()} · {@code "" + obj} 이고, 예외는 로거가 찍는
 * {@code printStackTrace} 까지 잰다(원인 사슬의 메시지가 거기 실린다).
 *
 * <p>⚠️ **새 자리를 스스로 찾는 것이 요점이다**(등록부 {@code guard-detection-surface-hand-narrowed}). 검사
 * 대상은 (1) 공개 API 로 만든 뿌리에서 리플렉션으로 **닿는 SDK 객체 전부**이고 — 제3자 객체(Nimbus·RESTEasy)
 * 안에 든 SDK 객체까지 따라간다(예: JWKS 소스 사슬 속 {@code NoRedirectResourceRetriever}) — (2) 클래스패스에서
 * SDK 루트 패키지를 담은 **컴파일 산출물을 훑어 얻은 타입 전수**가 그 걷기에 걸렸는지 대조한다. 인스턴스 상태가
 * 없는 타입(인터페이스·정적 도우미)은 규칙으로 빠지고, 그 밖의 면제는 이유와 함께 {@link #EXEMPT} 에 적는다.
 * 레코드로 바꾸는 순간 자동 {@code toString} 이 모든 필드를 찍는다 — 그 회귀를 여기서 잡는다.
 *
 * <p>⚠️ 소유 판정은 패키지 접두가 아니라 **코드 소스 위치**다 — 이 테스트는 파사드와 같은 패키지에 있어서
 * 접두로 가르면 하네스 객체가 SDK 로 섞인다. 걷기가 이 테스트의 클래스(람다 포함)에 닿으면 그 자체를 실패로
 * 본다(PHP 에서 배운 오염 — 하네스 객체가 렌더링에 섞이면 SDK 와 무관한 누출이 잡힌다).
 *
 * <p>⚠️ 한계: 카나리아는 뿌리를 만드는 호출이 흘려 넣은 비밀뿐이다. 제3자 객체는 렌더링하지 않는다(§4(b) —
 * {@code raw()} 가 돌려주는 admin-client 는 탈출구다). Jackson/Gson 직렬화는 바닥이 아니다({@code SECURITY.md}).
 * Java admin 에는 소비자가 토큰 소스를 주입하는 경로가 없다({@code .claude/rules/java.md}) — 그 뿌리는 없다.
 * JDK 객체는 공개 API(컬렉션·Map·Optional·Atomic*·Reference·Map.Entry·원인 사슬)로만 건넌다 — {@code ThreadLocal}·
 * {@code CompletableFuture}·JDK 가 만든 람다 속에만 든 SDK 객체와 정적 필드는 걷지 않는다(독립 레그 지목). 그런
 * 자리에만 사는 **새 타입**은 대조에서 「닿지 않음」으로 걸리고, 이미 닿는 타입의 다른 인스턴스만 거기 살 때가 빈틈이다.
 *
 * <p>⚠️ SDK 타입이 선언한 비밀 이름 필드({@link #words} · {@link #SECRET_WORDS})가 닿은 인스턴스마다 빈 값이면 실패한다 — 그
 * 렌더링은 아무것도 증명하지 않는다(등록부 facade-dump-reached-empty-secret-field, 면제 {@link #EMPTY_SECRET_EXEMPT}). 남은 빈틈
 * (구현하지 않는다): 비밀 이름 필드가 빈 값 아닌 자리표시자만 쥐는 것 · 평범한 이름의 필드에 든 비밀 · 인코딩된(base64 등) 비밀.
 */
class FacadeDumpTest {
  private static final String SECRET = "CANARY-DUMP-CLIENT-SECRET";
  private static final String ACCESS = "CANARY-DUMP-ACCESS-TOKEN";
  private static final String REFRESH = "CANARY-DUMP-REFRESH-TOKEN";
  private static final String GARBAGE = "CANARY-DUMP-GARBAGE-TOKEN";
  private static final String PASSWORD = "CANARY-DUMP-ADMIN-PASSWORD";
  /** 200 인데 JSON 이 아닌 토큰 본문 — 식별자 글자만(Jackson 은 {@code -} 앞에서 인용을 끊는다). */
  private static final String GARBLED = "CANARYDUMPGARBLEDTOKENBODY";
  private static final String CLIENT_ID = "c";
  private static final String OC = "/realms/r/protocol/openid-connect";
  /** SDK 루트 패키지 = 파사드의 패키지(손으로 적지 않는다). */
  private static final String SDK_PACKAGE = KeycloakClient.class.getPackageName() + ".";

  /** 걷기에 안 닿아도 되는 상태 있는 타입과 그 이유. ⚠️ 이유 없는 면제는 넣지 않는다. */
  private static final Map<String, String> EXEMPT = Map.of(
      "io.github.xzawed.keycloak.auth.BoundedTransport$TlsKey",
      "auth·JWKS 운송의 프로세스 풀이 연결에 다는 상태 표식 — 정적 풀에만 산다(뿌리에서 닿지 않는다). TLS 근원(소켓 팩토리·"
          + "검증기)의 약한 참조와 정체 해시뿐이라 비밀을 쥐지 않고, 문자열 표현은 상수다"
          + "(BoundedTransportTest.tlsKey_isTheIdentityOfTheFactoryAndTheVerifier)",
      "io.github.xzawed.keycloak.admin.TokenResponseGuard$Unusable",
      "admin 자기 그랜트의 거부(끝까지 온 쓸 수 없는 2xx) — RESTEasy 가 ResponseProcessingException 으로 감싸고, 파사드가 내는"
          + " SDK 예외의 원인 사슬은 WithheldCauses 가 타입 이름 사본으로 바꿔 원본이 SDK 뿌리에서 닿지 않는다(raw() 가 내는 하위"
          + " 예외의 사슬에만 산다 — §4(b) 탈출구). 상태는 HTTP 상태 · 상수 메시지 · 결합 예외 원인뿐이고 문자열 표현은 클래스 이름과"
          + " 상수다(TokenResponseGuardTest.unusableTokenResponse_isRejectedWithoutQuotingIt)",
      "io.github.xzawed.keycloak.admin.TokenResponseGuard$OAuthErrorResponse",
      "admin 자기 그랜트의 오류 상태처럼 실패하는 2xx(200 의 OAuth 오류 응답 · 200 이 아닌 2xx) — Unusable 과 같은 길로 RESTEasy 가 감싸고"
          + " 파사드의 SDK 예외 원인 사슬은 WithheldCauses 사본이라 SDK 뿌리에서 닿지 않는다(raw() 하위 예외의 사슬에만 산다). 상태는 HTTP"
          + " 상태 · 상수 메시지 · OAuthErrorCode.carried 가 허락한 코드(보낸 비밀과 겹치지 않는 [a-z_]{1,64} 이거나 null)뿐이다"
          + "(AdminTokenResponseTest.successStatusOAuthError_withholdsALowercasedEchoOfTheClientSecret)",
      "io.github.xzawed.keycloak.admin.TokenResponseGuard$NotJson",
      "admin 자기 그랜트의 Content-Type 거부(오류가 아닌 200 의 미디어 타입이 application/json 이 아님 — 묶음 q 계약 C-G) — Unusable 과"
          + " 같은 길로 RESTEasy 가 감싸고 파사드의 SDK 예외 원인 사슬은 WithheldCauses 사본이라 SDK 뿌리에서 닿지 않는다(raw() 하위"
          + " 예외의 사슬에만 산다). 상태는 Throwable 의 것뿐이고 메시지는 상수다(받은 Content-Type 도 본문도 싣지 않는다 —"
          + " TokenResponseGuardTest.usableTokenResponseWithoutAMediaType_isNotJson)",
      "io.github.xzawed.keycloak.admin.TokenResponseGuard$RepeatedName",
      "admin 자기 그랜트의 이름 반복 거부(application/json 200 의 어느 객체가 같은 멤버 이름을 두 번 씀 — 묶음 r 계약 R1) — NotJson 과"
          + " 같은 길로 RESTEasy 가 감싸고 파사드의 SDK 예외 원인 사슬은 WithheldCauses 사본이라 SDK 뿌리에서 닿지 않는다(raw() 하위"
          + " 예외의 사슬에만 산다). 상태는 Throwable 의 것뿐이고 메시지는 상수다(본문의 이름도 값도 싣지 않는다 —"
          + " AdminGrantRepeatedMemberNameTest 의 zq9name · zq9value 검사)",
      "io.github.xzawed.keycloak.admin.TokenResponseGuard$IdTokenTooLarge",
      "admin 자기 그랜트의 id_token 상한 거부(application/json 200 의 id_token 이 받는 토큰의 길이 상한을 넘음 — 묶음 s 계약 E1) —"
          + " RepeatedName 과 같은 길로 RESTEasy 가 감싸고 파사드의 SDK 예외 원인 사슬은 WithheldCauses 사본이라 SDK 뿌리에서 닿지"
          + " 않는다(raw() 하위 예외의 사슬에만 산다). 상태는 Throwable 의 것뿐이고 메시지는 상수다(id_token 을 싣지 않는다 —"
          + " AdminGrantRepeatedMemberNameTest.anOverCapIdTokenIsRefusedAndSendsNoAdminRequest_idTokenCap)",
      "io.github.xzawed.keycloak.admin.AdminJsonBody$NotUtf8Json",
      "admin 파사드의 2xx 본문이 UTF-8 JSON 텍스트가 아님(묶음 u U2) — 결합이 읽다 난 IOException 이라 RESTEasy 가"
          + " ResponseProcessingException 으로 감싸고 파사드의 SDK 예외 원인 사슬은 WithheldCauses 사본이라 SDK 뿌리에서 닿지 않는다"
          + "(raw() 의 본문은 판정하지 않아 거기에도 없다). 상태는 Throwable 의 것뿐이고 메시지는 상수다(본문을 싣지 않는다 —"
          + " AdminRestCharsetTest 의 refused 검사가 원인 사슬에 이 타입이 없음과 본문 조각이 없음을 함께 잰다)",
      "io.github.xzawed.keycloak.admin.AdminJsonBody$Utf8Only",
      "admin 파사드의 2xx 본문이 결합으로 흐르는 동안만 사는 판정 스트림 감싸개(묶음 u U2) — ReaderInterceptor 가 엔티티를 읽을 때"
          + " 짓고 읽기가 끝나면 버려진다(SDK 뿌리의 인스턴스 필드에서 닿지 않는다). 상태는 감싼 스트림과 판정 칸(정수 넷 · 불리언"
          + " 하나)뿐이고 본문을 쥐지 않는다(AdminRestCharsetStreamTest)",
      "io.github.xzawed.keycloak.auth.CappedResponseSender$Judged",
      "토큰 · introspection 송신(CappedResponseSender.sendStrict)이 돌려주는 판정을 실은 Nimbus HTTPResponse — 호출부"
          + "(TokenResponses · AuthClient)가 읽는 동안 스택에만 산다: 이 걷기는 토큰을 받은 클라이언트 · 거부 예외 · 공급자 뿌리에서"
          + " 그 인스턴스에 닿지 않는다. 상태는 HTTPResponse 의 것(상태 · 헤더 · 본문)과 판정 둘(쓸 수 있는가 · JSON 텍스트가 아닌가)이고,"
          + " HTTPResponse · HTTPMessage 는"
          + " toString 을 선언하지 않아 문자열 표현은 Object 의 것(클래스 이름 · 정체 해시)이다(javap — oauth2-oidc-sdk 11.39)");

  /**
   * 알려진 누출 — {@code "뿌리|카나리아"} 와 사유. ⚠️ 고쳐져 더 안 새면 **여기서 지워야 통과한다**(낡은 항목 검사).
   */
  private static final Map<String, String> KNOWN_LEAKS = Map.of();

  /**
   * 비밀 이름 필드가 빈 값으로만 닿아도 되는 「선언 타입 이름.필드」와 그 이유(등록부 facade-dump-reached-empty-secret-field).
   * ⚠️ 이유 없는 면제는 넣지 않는다. 더는 「닿았고 빈 값뿐」이 아니면(채워졌거나 · 안 닿거나 · 선언이 없어지면) 낡은 면제로
   * 실패한다.
   */
  private static final Map<String, String> EMPTY_SECRET_EXEMPT = Map.of();

  /** 비밀 낱말 — 낱말 단위로만 맞춘다({@code keycloak} 은 {@code key} 가 아니다). 아홉 언어가 같은 집합이다. */
  static final Set<String> SECRET_WORDS = Set.of("secret", "password", "passwd", "passphrase", "token", "credential",
      "verifier", "private", "key", "bearer");
  private static final Pattern BACKING_FIELD = Pattern.compile("<(.+)>k__BackingField");

  @Test
  void reachableObjectsDoNotRenderSecrets() throws Exception {
    RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
    List<AutoCloseable> closers = new ArrayList<>();
    try (FakeIdp idp = new FakeIdp(key)) {
      Map<String, String> canaries = new LinkedHashMap<>();
      Map<String, Object> roots = roots(idp, key, canaries, closers);

      Path harness = location(FacadeDumpTest.class);
      Set<Path> sdk = sdkLocations(harness);
      for (Class<?> anchor : List.of(KeycloakConfig.class, Pkce.class, AdminClient.class, KeycloakClient.class)) {
        assertTrue(sdk.contains(location(anchor)),
            () -> anchor.getName() + " 의 위치가 SDK 루트 파생에서 빠졌다 — 파생이 공허하다: " + sdk);
      }
      Walker w = new Walker(canaries, sdk, harness);
      roots.forEach(w::walk);

      assertTrue(w.leaks.isEmpty(), () -> "기본 표현이 비밀을 찍는다:\n" + String.join("\n", w.leaks));
      Set<String> stale = new TreeSet<>(KNOWN_LEAKS.keySet());
      stale.removeAll(w.knownSeen);
      assertTrue(stale.isEmpty(), () -> "알려진 누출이 더 안 난다 — 고쳐졌으면 KNOWN_LEAKS 를 지워라: " + stale);

      SortedSet<String> declared = declaredTypes(sdk);
      assertTrue(declared.size() >= 20, () -> "SDK 타입을 거의 못 찾았다 — 파생이 공허하다: " + declared);
      List<String> problems = new ArrayList<>(w.problems);
      int stateless = 0;
      for (String name : declared) {
        boolean noState = stateless(Class.forName(name, false, FacadeDumpTest.class.getClassLoader()));
        boolean reached = w.reached.contains(name);
        boolean exempt = EXEMPT.containsKey(name);
        stateless += noState ? 1 : 0;
        if (reached && exempt) {
          problems.add(name + ": 걷기에 닿는데 면제 표에도 있다 — 면제를 지워라(" + EXEMPT.get(name) + ")");
        } else if (exempt && noState) {
          problems.add(name + ": 상태가 없어 규칙으로 빠지는데 면제 표에도 있다 — 면제를 지워라");
        } else if (!reached && !exempt && !noState) {
          problems.add(name + ": 공개 API 뿌리에서 닿지 않는 상태 있는 타입이다 — 만드는 경로를 뿌리에 더하거나,"
              + " 이유와 함께 면제하라");
        }
      }
      for (String name : EXEMPT.keySet()) {
        if (!declared.contains(name)) problems.add(name + ": 면제 표에 있지만 선언이 없다 — 낡은 면제다");
      }
      // 비밀 이름 필드가 닿은 인스턴스마다 빈 값이면 그 렌더링은 아무것도 증명하지 않는다(등록부
      // facade-dump-reached-empty-secret-field) — 같은 실패 메시지에 싣는다.
      problems.addAll(emptySecretFields(w.ownFields));
      System.out.printf("[FacadeDumpTest] roots=%d walked=%d rendered=%d reached=%d/%d declared (stateless %d,"
              + " exempt %d, known leaks %d) secret-named fields=%d (empty-only exempt %d)%n", roots.size(),
          w.seen.size(), w.rendered, declared.stream().filter(w.reached::contains).count(), declared.size(), stateless,
          EXEMPT.size(), KNOWN_LEAKS.size(),
          w.ownFields.keySet().stream().filter(k -> secretNamed(k.substring(k.lastIndexOf('.') + 1))).count(),
          EMPTY_SECRET_EXEMPT.size());
      assertTrue(problems.isEmpty(), () -> String.join("\n", problems));
    } finally {
      for (AutoCloseable c : closers) c.close();
    }
  }

  /** 비밀 이름 판정의 경계 — 낱말 단위다({@code keycloak} 은 {@code key} 가 아니다). */
  @Test
  void secretNameRule_matchesWholeWordsOnly() {
    assertEquals(List.of("id", "token"), words("IDToken"));
    assertEquals(List.of("client", "secret"), words("<ClientSecret>k__BackingField"));
    assertEquals(List.of("refresh", "token"), words("refreshToken$delegate"));
    for (String yes : List.of("clientSecret", "accessToken", "IDToken", "password", "passwd", "passphrase", "credentials",
        "codeVerifier", "privateKey", "keys", "bearer", "api_secret", "x-token", "a.token", "@token", "#token", "SECRETS")) {
      assertTrue(secretNamed(yes), yes);
    }
    for (String no : List.of("keycloak", "keycloakUrl", "monkey", "tokenizer", "secretary", "keystore", "scope",
        "expiresAt", "this$0")) {
      assertFalse(secretNamed(no), no);
    }
  }

  /**
   * 필드 이름 → 낱말: camel·Pascal 경계(대문자 연속은 다음 대문자 낱말 앞에서 끝난다 — {@code IDToken} → id · token) ·
   * {@code _ - $ .} · 앞의 {@code @}·{@code #}. .NET {@code <X>k__BackingField} → X · Kotlin {@code x$delegate} → x. 낱말마다
   * 소문자로 바꾸고 끝의 s 하나를 뗀다.
   */
  static List<String> words(String field) {
    String n = field;
    Matcher backing = BACKING_FIELD.matcher(n);
    if (backing.matches()) n = backing.group(1);
    if (n.endsWith("$delegate")) n = n.substring(0, n.length() - "$delegate".length());
    if (n.startsWith("@") || n.startsWith("#")) n = n.substring(1);
    List<String> out = new ArrayList<>();
    for (String part : n.split("[_\\-$.]+")) {
      for (String w : part.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")) {
        if (w.isEmpty()) continue;
        String lower = w.toLowerCase(Locale.ROOT);
        out.add(lower.endsWith("s") ? lower.substring(0, lower.length() - 1) : lower);
      }
    }
    return out;
  }

  static boolean secretNamed(String field) {
    return words(field).stream().anyMatch(SECRET_WORDS::contains);
  }

  /**
   * 비밀 이름 필드(「선언 타입 이름.필드」 → 하나라도 빈 값이 아니었는가)마다 — 닿은 인스턴스 전부가 빈 값이면 실패, 면제는
   * {@link #EMPTY_SECRET_EXEMPT} 에 이유와 함께. 면제가 더는 「닿았고 빈 값뿐」이 아니면 낡은 것으로 실패한다.
   */
  static List<String> emptySecretFields(Map<String, Boolean> fields) {
    List<String> out = new ArrayList<>();
    fields.forEach((key, anyNonEmpty) -> {
      if (anyNonEmpty || EMPTY_SECRET_EXEMPT.containsKey(key) || !secretNamed(key.substring(key.lastIndexOf('.') + 1))) {
        return;
      }
      out.add(key + ": secret-named but every reached instance holds an empty value — fill it from a root with a canary,"
          + " or exempt it with a reason");
    });
    EMPTY_SECRET_EXEMPT.forEach((key, reason) -> {
      if (!Boolean.FALSE.equals(fields.get(key))) {
        out.add(key + ": 면제 표에 있지만 더는 「닿았고 빈 값뿐」이 아니다(채워졌거나 · 안 닿거나 · 선언이 없다) — 낡은 면제다("
            + reason + ")");
      }
    });
    return out;
  }

  /**
   * 공개 API 로 뿌리를 만들고, 그 과정이 흘려 넣은 비밀 전부를 {@code canaries} 에 남긴다. {@link HostilePathMatrixTest}
   * 가 선언 집합을 파생하려고 같은 뿌리·걷기를 쓴다(두 번째 걷기를 만들지 않는다).
   */
  @SuppressWarnings("removal") // InMemoryTokenStore 는 2.0 에서 지울 때까지 공개 타입이라 덤프 대상이다.
  static Map<String, Object> roots(FakeIdp idp, RSAKey key, Map<String, String> canaries,
      List<AutoCloseable> closers) throws Exception {
    KeycloakConfig.Builder builder = KeycloakConfig.builder()
        .serverUrl(idp.url()).realm("r").clientId(CLIENT_ID).clientSecret(SECRET.toCharArray());
    KeycloakConfig cfg = builder.build();
    KeycloakClient kc = KeycloakClient.create(cfg);
    closers.add(kc);

    // admin 은 생성 시 네트워크를 타지 않는다 — 토큰은 첫 호출에서 받아 캐시한다.
    int before = idp.hits.get();
    AdminClient admin = kc.admin();
    assertEquals(before, idp.hits.get(), "admin() 생성이 네트워크를 탔다 — 무네트워크 생성 전제가 깨졌다");
    KeycloakNotFoundException notFound =
        assertThrows(KeycloakNotFoundException.class, () -> admin.users().get("missing"));
    String adminToken = admin.raw().tokenManager().getAccessTokenString();

    TokenSet cc = kc.auth().clientCredentialsToken();
    AuthorizationUrlRequest ar = kc.auth().createAuthorizationRequest(URI.create("https://app/cb"));
    TokenSet code = kc.auth().exchangeCode("code-1", URI.create("https://app/cb"), ar.getCodeVerifier());
    TokenSet refreshed = kc.auth().refresh(REFRESH);
    IntrospectionResult ir = kc.auth().introspect(ACCESS);
    String issuer = idp.url() + "/realms/r";
    String jwt = accessJwt(key, issuer, "u1", 60);
    ValidatedToken vt = kc.auth().validate(jwt);
    kc.auth().logout(REFRESH);
    ClientCredentialsTokenProvider provider =
        new ClientCredentialsTokenProvider(kc.auth(), Clock.systemUTC(), Duration.ofSeconds(30));
    String provided = provider.getAccessToken();
    Pkce pkce = Pkce.generate();
    InMemoryTokenStore store = new InMemoryTokenStore();
    store.save(code);

    // ⚠️ 카나리아가 실제로 흘러 들어갔는가 — 안 흘렀으면 아래 누출 검사는 없는 것을 찾으며 통과한다.
    String basic = Base64.getEncoder().encodeToString((CLIENT_ID + ":" + SECRET).getBytes(StandardCharsets.UTF_8));
    assertArrayEquals(SECRET.toCharArray(), cfg.getClientSecret(), "시크릿이 설정에 안 흘렀다");
    assertTrue(idp.tokenAuth.contains("Basic " + basic), () -> "토큰 요청이 카나리아 시크릿을 안 실었다: " + idp.tokenAuth);
    assertEquals(List.of(ACCESS, REFRESH), List.of(cc.getAccessToken(), cc.getRefreshToken()), "client_credentials");
    assertEquals(List.of(ACCESS, REFRESH, idp.idToken),
        List.of(code.getAccessToken(), code.getRefreshToken(), code.getIdToken()), "exchangeCode");
    assertEquals(ACCESS, refreshed.getAccessToken(), "refresh");
    assertEquals(ACCESS, provided, "ClientCredentialsTokenProvider 캐시");
    assertEquals(ACCESS, adminToken, "admin 이 캐시한 토큰");
    assertEquals(Optional.of(code), store.load(), "InMemoryTokenStore");
    assertEquals("u1", vt.getSubject(), "validate");
    assertTrue(ir.isActive(), "introspect");
    assertFalse(ar.getCodeVerifier().isEmpty(), "authorization request verifier");
    assertFalse(pkce.getVerifier().isEmpty(), "Pkce verifier");

    // 오류 타입 — 실제 실패 호출에서 얻는다(원인 사슬이 요청·응답을 쥔다).
    KeycloakClient bad = KeycloakClient.create(KeycloakConfig.builder()
        .serverUrl(idp.url()).realm("bad").clientId(CLIENT_ID).clientSecret(SECRET.toCharArray()).build());
    closers.add(bad);
    int closedPort;
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      closedPort = s.getLocalPort();
    }
    KeycloakClient down = KeycloakClient.create(KeycloakConfig.builder()
        .serverUrl("http://127.0.0.1:" + closedPort).realm("r").clientId(CLIENT_ID)
        .clientSecret(SECRET.toCharArray()).connectTimeout(Duration.ofMillis(500)).build());
    closers.add(down);
    String expired = accessJwt(key, issuer, "u1", -600);
    UserRepresentation dup = new UserRepresentation();
    dup.setUsername("dup");
    CredentialRepresentation pw = new CredentialRepresentation();
    pw.setType(CredentialRepresentation.PASSWORD);
    pw.setValue(PASSWORD);
    dup.setCredentials(List.of(pw));

    KeycloakAdminException serverError = assertThrows(KeycloakAdminException.class, () -> admin.users().get("boom"));
    assertEquals(KeycloakAdminException.class, serverError.getClass(), "500 은 기본 분기다");
    // 형식이 틀린 토큰 응답 — 파서 예외가 응답을 인용하는 사슬(상세 측정: MalformedIdpResponseTest).
    KeycloakClient garbled = KeycloakClient.create(KeycloakConfig.builder()
        .serverUrl(idp.url()).realm("garbled").clientId(CLIENT_ID).clientSecret(SECRET.toCharArray()).build());
    closers.add(garbled);
    KeycloakClient echo = KeycloakClient.create(KeycloakConfig.builder()
        .serverUrl(idp.url()).realm("echo").clientId(CLIENT_ID).clientSecret(SECRET.toCharArray()).build());
    closers.add(echo);
    KeycloakClient huge = KeycloakClient.create(KeycloakConfig.builder()
        .serverUrl(idp.url()).realm("huge").clientId(CLIENT_ID).clientSecret(SECRET.toCharArray()).build());
    closers.add(huge);
    KeycloakClient notUtf8 = KeycloakClient.create(KeycloakConfig.builder()
        .serverUrl(idp.url()).realm("notutf8").clientId(CLIENT_ID).clientSecret(SECRET.toCharArray()).build());
    closers.add(notUtf8);

    canaries.put("SECRET", SECRET);
    canaries.put("BASIC", basic);   // Basic 헤더 값 — 시크릿의 인코딩된 형태도 비밀이다.
    canaries.put("ACCESS", ACCESS);
    canaries.put("REFRESH", REFRESH);
    canaries.put("ID", idp.idToken);
    canaries.put("GARBAGE", GARBAGE);
    canaries.put("PASSWORD", PASSWORD);
    canaries.put("GARBLED", GARBLED);
    canaries.put("VERIFIER", ar.getCodeVerifier());
    canaries.put("PKCE", pkce.getVerifier());
    canaries.put("JWT", jwt);
    canaries.put("EXPIRED", expired);

    Map<String, Object> roots = new LinkedHashMap<>();
    roots.put("KeycloakClient.create", kc);
    roots.put("KeycloakConfig.builder()", builder);
    // 시크릿 없는 기밀 클라이언트(tls_client_auth) 설정 — ClientAuthentication 이 여기서 닿는다(방식 이름만 쥔다 · 비밀 없음).
    roots.put("KeycloakConfig tls_client_auth", KeycloakConfig.builder().serverUrl(idp.url()).realm("r")
        .clientId(CLIENT_ID).clientAuthentication(ClientAuthentication.tlsClientAuth()).build());
    // private_key_jwt 설정 — 파싱된 키와 kid 를 쥔 서명기가 여기서 닿는다. PEM 본문 한가운데 조각이 카나리아다(키 재료).
    String pkcs8 = Base64.getEncoder().encodeToString(
        java.security.KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate().getEncoded());
    canaries.put("PKJWT_PEM", pkcs8.substring(pkcs8.length() / 2, pkcs8.length() / 2 + 40));
    KeycloakConfig pkjwt = KeycloakConfig.builder().serverUrl(idp.url()).realm("r")
        .clientId(CLIENT_ID).clientAuthentication(ClientAuthentication.privateKeyJwt(
            "-----BEGIN PRIVATE KEY-----\n" + pkcs8 + "\n-----END PRIVATE KEY-----", "PS256", "kid-dump")).build();
    roots.put("KeycloakConfig private_key_jwt", pkjwt);
    // 그 설정의 admin — 자기 그랜트의 폼에 assertion 을 다는 필터(ClientAssertionFilter)가 RESTEasy 클라이언트 안에서 닿는다.
    AdminClient pkjwtAdmin = new AdminClient(pkjwt);
    closers.add(pkjwtAdmin);
    roots.put("admin() private_key_jwt", pkjwtAdmin);
    roots.put("admin()", admin);
    roots.put("users()", admin.users());
    roots.put("clients()", admin.clients());
    roots.put("realms()", admin.realms());
    roots.put("roles()", admin.roles());
    roots.put("groups()", admin.groups());
    roots.put("forRealm()", admin.forRealm("other"));
    roots.put("forRealm().users()", admin.forRealm("other").users());
    roots.put("clientCredentialsToken", cc);
    roots.put("createAuthorizationRequest", ar);
    roots.put("exchangeCode", code);
    roots.put("refresh", refreshed);
    roots.put("introspect", ir);
    roots.put("validate", vt);
    roots.put("ClientCredentialsTokenProvider", provider);
    roots.put("Pkce.generate", pkce);
    roots.put("InMemoryTokenStore", store);
    roots.put("auth error (401)", assertThrows(KeycloakAuthException.class, () -> bad.auth().clientCredentialsToken()));
    roots.put("admin error (bad realm)", assertThrows(KeycloakSdkException.class, () -> bad.admin().users().get("x")));
    roots.put("validation error (garbage)", assertThrows(TokenValidationException.class, () -> kc.auth().validate(GARBAGE)));
    roots.put("validation error (expired)", assertThrows(TokenValidationException.class, () -> kc.auth().validate(expired)));
    roots.put("admin 404", notFound);
    roots.put("admin 403", assertThrows(KeycloakForbiddenException.class, () -> admin.users().get("forbidden")));
    roots.put("admin 409", assertThrows(KeycloakConflictException.class, () -> admin.users().create(dup)));
    roots.put("admin 500", serverError);
    roots.put("clientCredentials transport error",
        assertThrows(KeycloakTransportException.class, () -> down.auth().clientCredentialsToken()));
    roots.put("introspect transport error", assertThrows(KeycloakTransportException.class, () -> down.auth().introspect(ACCESS)));
    roots.put("logout transport error", assertThrows(KeycloakTransportException.class, () -> down.auth().logout(REFRESH)));
    roots.put("admin transport error", assertThrows(KeycloakTransportException.class, () -> down.admin().users().get("x")));
    roots.put("auth error (200 non-JSON token body)",
        assertThrows(KeycloakAuthException.class, () -> garbled.auth().clientCredentialsToken()));
    // 끝까지 온 쓸 수 없는 토큰 응답 — 인증 오류다(등록부 token-response-class-divergent, 전에는 전송 오류)
    roots.put("admin error (200 non-JSON token body)",
        assertThrows(KeycloakAuthException.class, () -> garbled.admin().users().get("x")));
    roots.put("auth error (error_description echoes the refresh token)",
        assertThrows(KeycloakAuthException.class, () -> echo.auth().refresh(REFRESH)));
    roots.put("auth error (token response above the 1 MiB cap)",
        assertThrows(KeycloakTransportException.class, () -> huge.auth().clientCredentialsToken()));
    roots.put("auth error (2xx token body that is not UTF-8)",
        assertThrows(KeycloakAuthException.class, () -> notUtf8.auth().clientCredentialsToken()));
    roots.put("config error", assertThrows(KeycloakConfigException.class,
        () -> KeycloakConfig.builder().clientSecret(SECRET.toCharArray()).build()));
    return roots;
  }

  private static String jwt(RSAKey key, String issuer, String subject, long expiresInSeconds) throws JOSEException {
    return jwt(key, issuer, subject, expiresInSeconds, null);
  }

  // validate() 에 주는 액세스 토큰 — Keycloak 처럼 typ "Bearer"(액세스 검증기는 Bearer · DPoP 만 받는다).
  private static String accessJwt(RSAKey key, String issuer, String subject, long expiresInSeconds)
      throws JOSEException {
    return jwt(key, issuer, subject, expiresInSeconds, "Bearer");
  }

  private static String jwt(RSAKey key, String issuer, String subject, long expiresInSeconds, String typOrNull)
      throws JOSEException {
    long exp = System.currentTimeMillis() + expiresInSeconds * 1000;
    SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
        new JWTClaimsSet.Builder().issuer(issuer).subject(subject).audience(CLIENT_ID).claim("typ", typOrNull)
            .issueTime(new Date(exp - 300_000)).expirationTime(new Date(exp)).build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  /** 가짜 IdP — 경로로 응답을 고른다(호출 순서가 바뀌어도 안 깨진다). 토큰·introspect·JWKS·logout·실패 realm·admin 4xx/5xx. */
  static final class FakeIdp implements AutoCloseable {
    final AtomicInteger hits = new AtomicInteger();
    final Set<String> tokenAuth = ConcurrentHashMap.newKeySet();
    final String idToken;
    private final HttpServer server;

    FakeIdp(RSAKey key) throws IOException, JOSEException {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      // id_token 은 OIDC 파서가 JWT 로 파싱하므로 실제 서명 JWT 여야 한다 — 그 직렬화 전체가 카나리아다.
      idToken = jwt(key, url() + "/realms/r", "id-canary", 60);
      String tokens = "{\"access_token\":\"" + ACCESS + "\",\"token_type\":\"Bearer\",\"expires_in\":300,"
          + "\"refresh_token\":\"" + REFRESH + "\",\"id_token\":\"" + idToken + "\"}";
      String jwks = new JWKSet(key.toPublicJWK()).toString();
      server.createContext("/", ex -> {
        hits.incrementAndGet();
        ex.getRequestBody().readAllBytes();
        String path = ex.getRequestURI().getPath();
        if (path.equals(OC + "/token")) {
          Optional.ofNullable(ex.getRequestHeaders().getFirst("Authorization")).ifPresent(tokenAuth::add);
          reply(ex, 200, tokens);
        } else if (path.equals(OC + "/token/introspect")) {
          reply(ex, 200, "{\"active\":true,\"username\":\"svc\",\"client_id\":\"c\",\"sub\":\"u1\"}");
        } else if (path.equals(OC + "/certs")) {
          reply(ex, 200, jwks);
        } else if (path.equals(OC + "/logout")) {
          reply(ex, 204, null);
        } else if (path.equals("/realms/bad/protocol/openid-connect/token")) {
          reply(ex, 401, "{\"error\":\"invalid_client\"}");
        } else if (path.equals("/realms/garbled/protocol/openid-connect/token")) {
          reply(ex, 200, GARBLED);
        } else if (path.equals("/realms/echo/protocol/openid-connect/token")) {
          reply(ex, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"Invalid refresh token " + REFRESH + "\"}");
        } else if (path.equals("/realms/huge/protocol/openid-connect/token")) {
          // 상한(1,048,576 바이트)을 한 바이트 넘는 쓸 수 있는 토큰 응답 — 넘침 오류(원인 CappedResponseSender.TooLarge)를 얻는다
          String head = tokens.substring(0, tokens.length() - 1);
          reply(ex, 200, head + " ".repeat(1_048_577 - head.length() - 1) + "}");
        } else if (path.equals("/realms/notutf8/protocol/openid-connect/token")) {
          // access_token 안의 잘못된 UTF-8(0xFF 0xFE) — 끝까지 온 쓸 수 없는 응답(원인 CappedResponseSender.NotUtf8)을 얻는다
          ByteArrayOutputStream body = new ByteArrayOutputStream();
          body.writeBytes(("{\"access_token\":\"" + ACCESS).getBytes(StandardCharsets.UTF_8));
          body.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xFE});
          body.writeBytes(("\",\"token_type\":\"Bearer\",\"expires_in\":300,\"refresh_token\":\"" + REFRESH + "\"}")
              .getBytes(StandardCharsets.UTF_8));
          replyBytes(ex, 200, body.toByteArray());
        } else if (path.equals("/admin/realms/r/users/missing")) {
          reply(ex, 404, "{\"error\":\"User not found\"}");
        } else if (path.equals("/admin/realms/r/users/forbidden")) {
          reply(ex, 403, "{\"error\":\"HTTP 403 Forbidden\"}");
        } else if (path.equals("/admin/realms/r/users/boom")) {
          reply(ex, 500, "{\"error\":\"unknown_error\"}");
        } else if (path.equals("/admin/realms/r/users") && "POST".equals(ex.getRequestMethod())) {
          reply(ex, 409, "{\"errorMessage\":\"User exists with same username\"}");
        } else {
          reply(ex, 404, null);
        }
      });
      server.start();
    }

    String url() {
      return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
      if (body == null) {
        ex.sendResponseHeaders(status, -1);
        ex.close();
        return;
      }
      replyBytes(ex, status, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void replyBytes(HttpExchange ex, int status, byte[] bytes) throws IOException {
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(status, bytes.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(bytes);
      }
    }

    @Override public void close() {
      server.stop(0);
    }
  }

  // ── 걷기 ──

  static Path location(Class<?> c) {
    ProtectionDomain pd = c.getProtectionDomain();
    CodeSource cs = pd == null ? null : pd.getCodeSource();
    if (cs == null || cs.getLocation() == null) return null;
    try {
      return Paths.get(cs.getLocation().toURI()).toAbsolutePath().normalize();
    } catch (Exception e) {
      return null;
    }
  }

  /** SDK 루트 패키지(파사드의 패키지)를 담은 클래스패스 루트 전부 — 이 테스트의 산출물만 뺀다. */
  static Set<Path> sdkLocations(Path harness) throws Exception {
    String dir = SDK_PACKAGE.substring(0, SDK_PACKAGE.length() - 1).replace('.', '/');
    Set<Path> out = new TreeSet<>();
    Enumeration<URL> urls = FacadeDumpTest.class.getClassLoader().getResources(dir);
    while (urls.hasMoreElements()) {
      URL u = urls.nextElement();
      Path root;
      if ("jar".equals(u.getProtocol())) {
        String s = u.getPath();
        root = Paths.get(new URI(s.substring(0, s.indexOf("!/"))));
      } else {
        root = Paths.get(u.toURI());
        for (int i = 0; i < dir.split("/").length; i++) root = root.getParent();
      }
      root = root.toAbsolutePath().normalize();
      if (!root.equals(harness)) out.add(root);
    }
    return out;
  }

  /** SDK 산출물의 이름 있는 타입 전수(익명·합성 제외) — 손 목록이 아니라 트리에서 파생한다. */
  static SortedSet<String> declaredTypes(Set<Path> locations) throws Exception {
    SortedSet<String> names = new TreeSet<>();
    for (Path loc : locations) {
      if (Files.isDirectory(loc)) {
        try (Stream<Path> s = Files.walk(loc)) {
          s.map(p -> loc.relativize(p).toString().replace('\\', '/')).filter(n -> n.endsWith(".class"))
              .forEach(names::add);
        }
      } else {
        try (JarFile jar = new JarFile(loc.toFile())) {
          jar.stream().map(JarEntry::getName).filter(n -> n.endsWith(".class") && !n.startsWith("META-INF/"))
              .forEach(names::add);
        }
      }
    }
    SortedSet<String> out = new TreeSet<>();
    for (String n : names) {
      String name = n.substring(0, n.length() - ".class".length()).replace('/', '.');
      if (name.endsWith("module-info") || name.endsWith("package-info")) continue;
      Class<?> c = Class.forName(name, false, FacadeDumpTest.class.getClassLoader());
      if (!c.isAnonymousClass() && !c.isSynthetic()) out.add(name);
    }
    return out;
  }

  /** 인스턴스 상태가 없다 — 인터페이스이거나, 계층 어디에도 비정적 필드가 없다(예외는 Throwable 의 상태를 가진다). */
  private static boolean stateless(Class<?> c) {
    if (c.isInterface()) return true;
    for (Class<?> k = c; k != null; k = k.getSuperclass()) {
      for (Field f : k.getDeclaredFields()) {
        if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) return false;
      }
    }
    return true;
  }

  /** 이 타입의 인스턴스를 렌더링할 때 실제로 도는 구현 — 바닥 경로가 부르는 메서드들의 선언 클래스. */
  private static List<Class<?>> renderedBy(Class<?> c) {
    List<Class<?>> out = new ArrayList<>();
    try {
      out.add(c.getMethod("toString").getDeclaringClass());
      if (Throwable.class.isAssignableFrom(c)) {
        out.add(c.getMethod("getMessage").getDeclaringClass());
        out.add(c.getMethod("getLocalizedMessage").getDeclaringClass());
        out.add(c.getMethod("printStackTrace", PrintWriter.class).getDeclaringClass());
      }
    } catch (NoSuchMethodException e) {
      throw new AssertionError(e);
    }
    return out;
  }

  static final class Walker {
    private record Item(Object value, String root, String path) {}

    final Set<String> reached = new TreeSet<>();
    /** 닿은 SDK 구체 클래스마다 처음 만난 인스턴스 — {@link HostilePathMatrixTest} 가 수신자를 여기서 꺼낸다. */
    final Map<Class<?>, Object> found = new LinkedHashMap<>();
    final List<String> leaks = new ArrayList<>();
    final List<String> problems = new ArrayList<>();
    final Set<String> knownSeen = new TreeSet<>();
    /**
     * SDK 타입이 선언한 (원시값 아닌) 필드마다 — 「선언 타입 이름.필드」 → 닿은 인스턴스 가운데 하나라도 빈 값이 아니었는가.
     * 비밀 이름 필드가 빈 값으로만 닿았는지를 {@link FacadeDumpTest#emptySecretFields} 가 가른다(등록부
     * facade-dump-reached-empty-secret-field).
     * 기록만 한다 — 걷기 자체와 적대 경로 행렬의 결과는 바뀌지 않는다.
     */
    final Map<String, Boolean> ownFields = new TreeMap<>();
    int rendered;
    private final Map<String, String> canaries;
    private final Set<Path> sdk;
    private final Path harness;
    private final Map<Class<?>, Optional<Path>> locations = new HashMap<>();
    final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final ArrayDeque<Item> queue = new ArrayDeque<>();

    Walker(Map<String, String> canaries, Set<Path> sdk, Path harness) {
      this.canaries = canaries;
      this.sdk = sdk;
      this.harness = harness;
    }

    void walk(String root, Object value) {
      push(value, root, root);
      while (!queue.isEmpty()) {
        Item it = queue.poll();
        step(it.value(), it.root(), it.path());
      }
    }

    private void push(Object v, String root, String path) {
      if (v != null && seen.add(v)) queue.add(new Item(v, root, path));
    }

    private Path loc(Class<?> c) {
      return locations.computeIfAbsent(c, k -> Optional.ofNullable(location(k))).orElse(null);
    }

    private boolean own(Class<?> c) {
      Path p = loc(c);
      return p != null && sdk.contains(p);
    }

    private void step(Object v, String root, String path) {
      Class<?> c = v.getClass();
      if (c.isArray()) {
        if (!c.getComponentType().isPrimitive()) {
          Object[] a = (Object[]) v;
          for (int i = 0; i < a.length; i++) push(a[i], root, path + "[" + i + "]");
        }
        return;
      }
      if (harness.equals(loc(c))) {
        problems.add(path + ": 하네스 객체(" + c.getName() + ")가 SDK 뿌리에서 닿았다 — 오염을 걷어라, 면제하지 말고");
        return;
      }
      // 소유 판정의 독립 대조 — SDK 패키지 이름인데 SDK 위치가 아니면(복사·셰이딩·코드 소스 없음) 렌더링이 빠진다.
      if (c.getName().startsWith(SDK_PACKAGE) && !own(c)) {
        problems.add(path + ": SDK 패키지의 " + c.getName() + " 이 SDK 산출물 밖(" + loc(c) + ")에서 왔다 — 소유 판정이 샌다");
      }
      if (own(c)) {
        found.putIfAbsent(c, v);
        // 상위 SDK 타입은 **같은 렌더링 구현을 쓸 때만** 닿은 것으로 센다 — 그때 그 타입의 상태 전부와 그 구현이
        // 이 인스턴스로 렌더링된다. 하위가 toString 을 덮으면 상위 자신의 렌더링은 한 번도 안 돈 것이다.
        List<Class<?>> impl = renderedBy(c);
        for (Class<?> k = c; k != null && own(k); k = k.getSuperclass()) {
          if (renderedBy(k).equals(impl)) reached.add(k.getName());
        }
        render(v, root, path, c);
      }
      if (v instanceof Throwable) {
        Throwable t = (Throwable) v;
        push(t.getCause(), root, path + ".cause");
        for (Throwable s : t.getSuppressed()) push(s, root, path + ".suppressed");
      }
      if (Proxy.isProxyClass(c)) push(Proxy.getInvocationHandler(v), root, path + ".<handler>");
      try {
        if (v instanceof Collection) {
          int i = 0;
          for (Object x : new ArrayList<>((Collection<?>) v)) push(x, root, path + "[" + i++ + "]");
        } else if (v instanceof Map) {
          for (Map.Entry<?, ?> e : new ArrayList<>(((Map<?, ?>) v).entrySet())) {
            push(e.getKey(), root, path + "{key}");
            push(e.getValue(), root, path + "{value}");
          }
        } else if (v instanceof Optional) {
          push(((Optional<?>) v).orElse(null), root, path + ".get()");
        } else if (v instanceof AtomicReference) {
          push(((AtomicReference<?>) v).get(), root, path + ".get()");
        } else if (v instanceof AtomicReferenceArray) {
          AtomicReferenceArray<?> a = (AtomicReferenceArray<?>) v;
          for (int i = 0; i < a.length(); i++) push(a.get(i), root, path + "[" + i + "]");
        } else if (v instanceof Map.Entry) {
          push(((Map.Entry<?, ?>) v).getKey(), root, path + ".key");
          push(((Map.Entry<?, ?>) v).getValue(), root, path + ".value");
        } else if (v instanceof Reference) {
          push(((Reference<?>) v).get(), root, path + ".get()");
        }
      } catch (RuntimeException e) {
        if (own(c)) problems.add(path + ": SDK 컨테이너를 못 훑었다 — " + e);
      }
      // JDK 타입은 모듈이 열리지 않아 필드를 못 읽는다 — 위의 공개 API 로만 건넌다. ⚠️ SDK 타입은 모듈과 무관하게
      // 필드를 걷는다 — 못 읽으면 아래에서 문제로 남아야지 조용히 건너뛰면 안 된다.
      if (c.getModule().isNamed() && !own(c)) return;
      for (Class<?> k = c; k != null; k = k.getSuperclass()) {
        boolean ownK = own(k);
        for (Field f : k.getDeclaredFields()) {
          if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
          if (!f.trySetAccessible()) {
            // 이름 없는 모듈(SDK·클래스패스 jar)의 필드는 늘 읽혀야 한다 — 못 읽으면 조용히 건너뛰지 않는다.
            if (ownK || !k.getModule().isNamed()) {
              problems.add(path + "." + f.getName() + ": 필드를 못 읽는다(" + k.getName() + ") — 걷기가 이 자리를 못 잰다");
            }
            continue;
          }
          try {
            Object x = f.get(v);
            if (ownK) ownFields.merge(k.getName() + "." + f.getName(), !empty(x), Boolean::logicalOr);
            push(x, root, path + "." + f.getName());
          } catch (IllegalAccessException e) {
            if (ownK) problems.add(path + "." + f.getName() + ": " + e);
          }
        }
      }
    }

    /**
     * 빈 값 — null · 길이 0 문자열 · 길이 0 배열({@code char[]}·{@code byte[]} 포함) · 빈 컬렉션 · 빈 Map. 그 밖의 null 아닌 값
     * (참·거짓 · 수 · 열거값 · 객체)은 비지 않았다.
     */
    static boolean empty(Object x) {
      if (x == null) return true;
      if (x instanceof CharSequence s) return s.length() == 0;
      if (x.getClass().isArray()) return java.lang.reflect.Array.getLength(x) == 0;
      if (x instanceof Collection<?> c) return c.isEmpty();
      if (x instanceof Map<?, ?> m) return m.isEmpty();
      return false;
    }

    private void render(Object v, String root, String path, Class<?> c) {
      rendered++;
      Map<String, String> outs = new LinkedHashMap<>();
      outs.put("String.valueOf", String.valueOf(v));
      outs.put("toString()", v.toString());
      outs.put("\"\" + obj", "" + v);
      if (v instanceof Throwable) {
        StringWriter sw = new StringWriter();
        ((Throwable) v).printStackTrace(new PrintWriter(sw, true));
        outs.put("printStackTrace", sw.toString());
      }
      outs.forEach((how, out) -> canaries.forEach((name, secret) -> {
        if (!out.contains(secret)) return;
        String known = root + "|" + name;
        if (KNOWN_LEAKS.containsKey(known)) {
          knownSeen.add(known);
        } else {
          leaks.add(path + " [" + c.getName() + "] " + how + ": 비밀 " + name + " 이 원문으로 찍혔다");
        }
      }));
    }
  }
}
