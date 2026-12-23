package io.github.xzawed.keycloak.auth;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.*;
import com.nimbusds.jose.proc.*;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.*;
import io.github.xzawed.keycloak.core.exception.TokenValidationException;
import java.time.Duration; import java.util.*;

public final class JwtValidator {
  // 받는 토큰의 길이 상한 — 넘으면 분해·base64/JSON 디코드·JWKS 적재보다 먼저 거부한다(아홉 언어가 함께 움직인다).
  // Nimbus 는 서명을 보기 전에 헤더(JWTParser)와 클레임(DefaultJWTProcessor)을 JSON 으로 풀어, 위조 토큰이 거부되기 전에
  // 입력 바이트당 최대 약 38 B 를 할당했다(2026-10-27 측정, 등록부 inbound-token-cap-divergent). 256000 은
  // Microsoft.IdentityModel 의 DefaultMaximumTokenSizeInBytes 와 같고 Keycloak 26.6 이 기본 설정으로 받는 가장 긴
  // Bearer(65,459 B)의 약 3.9 배라, 서버가 받는 토큰은 거부하지 않는다. Kotlin 자매(jwt.kt `JWT_MAX_BYTES`)와 같은 값이다.
  // 단위는 String.length()(UTF-16 단위)다 — 정상 JWT 는 ASCII 라 바이트 수와 같다.
  static final int JWT_MAX_BYTES = 256_000;
  // JWKS 키 집합의 수명(초) — 아홉 언어가 함께 움직인다(등록부 jwks-cache-lifetime-divergent, 판정 2026-10-29). 이 나이에
  // 닿은 집합은 콜드 캐시처럼 다시 가져오고, 그 조회가 실패하면 검증이 실패한다 — 낡은 집합으로 물러서지 않는다(outage
  // tolerance 를 명시적으로 끈다). Nimbus 캐시 TTL 로 넣는다(remoteJwkSource). ⚠️ Nimbus 는 그 나이를 조회가 끝난 때가
  // 아니라 그 조회를 부른 검증이 **시작한** 때부터(그만큼 짧다), monotonic 이 아니라 벽시계(System.currentTimeMillis)로
  // 센다 — 시계를 뒤로 돌리면 그만큼 길어진다(JwksMaxAgeTest 머리 주석).
  static final int JWKS_MAX_AGE_SECONDS = 300;
  // 액세스 토큰의 typ 클레임 값 — org.keycloak.util.TokenUtil(keycloak-client-common-synced 26.0.12)의 TOKEN_TYPE_* 중 액세스
  // 토큰의 둘이고, Keycloak 의 자원 쪽 검사가 받는 둘이다(DPoPUtil.withDPoPVerifier). 액세스 검증기의 validate() 는 이 허용 목록만
  // 받는다(requireAccessTokenType — ASCII 대소문자 무시).
  static final List<String> ACCESS_TOKEN_TYPES = List.of("Bearer", "DPoP");
  // 액세스 토큰이 아닌 Keycloak 토큰의 typ 클레임 값 — 같은 TOKEN_TYPE_* 중 나머지 다섯. 허용 목록 밖이라 거부되는 것 중 이 다섯과
  // 정확히 같은 값만 그 값을 메시지에 싣는다(requireAccessTokenType — 실리는 것은 이 다섯 상수뿐이다).
  static final Set<String> NON_ACCESS_TOKEN_TYPES = Set.of("ID", "Refresh", "Offline", "Logout", "Serialized-ID");
  // id_token 의 typ — Keycloak 은 id_token 을 한 곳(TokenManager.AccessTokenResponseBuilder.generateIDToken)에서만 만들고 늘 이 값을
  // 싣는다(실서버 통합 실측도 "ID"). id_token 검증기는 이것과 정확히 같은 문자열만 받는다(허용 목록 — requireIdTokenType).
  static final String ID_TOKEN_TYPE = "ID";
  private final ConfigurableJWTProcessor<SecurityContext> processor;   // issuer당 1회 구성(JWKSource 캐시)
  // withAudience 가 넘겨줄 것 — 특히 jwkSource 는 **같은 객체**여야 한다(JWKS 캐시·재조회 제한·콜드 캐시 창이 그 안에 있다).
  private final JWKSource<SecurityContext> jwkSource;
  private final String issuer;
  private final String audience;
  private final Set<JWSAlgorithm> allowedAlgs;
  private final Duration skew;
  // id_token 검증기인가(AuthClient.validateIdToken · 코드 교환) — withAudience 가 만든 것만 참이다. 참이면 액세스 토큰의 typ 허용
  // 목록 대신 id_token 의 typ 허용 목록(requireIdTokenType — 정확히 "ID")을, 그다음 azp(requireAuthorizedParty)를 본다. 거짓(forRealm ·
  // withStaticJwks · withJwkSource)이면 액세스 토큰의 typ 허용 목록(requireAccessTokenType — Bearer · DPoP)만 본다.
  private final boolean idToken;
  private JwtValidator(JWKSource<SecurityContext> jwkSource, String issuer, String audience,
                       Set<JWSAlgorithm> allowedAlgs, Duration skew, boolean idToken) {
    this.jwkSource = jwkSource; this.issuer = issuer; this.audience = audience; this.allowedAlgs = allowedAlgs;
    this.skew = skew; this.idToken = idToken;
    DefaultJWTProcessor<SecurityContext> p = new DefaultJWTProcessor<>();
    // 세 판정(헤더 typ · 키 선택 · 클레임)을 감싸 거부의 **종류**를 그 호출의 문맥에 적는다 — 판정 자체는 Nimbus 그대로다.
    // 종류는 고정 문구로만 나간다: 토큰이 고른 값(kid · alg · typ · iss · aud)은 메시지에도 원인 사슬에도 싣지 않는다(TokenValueEchoTest).
    p.setJWSTypeVerifier(new TypeVerifier());
    p.setJWSKeySelector(new KeySelector(allowedAlgs, jwkSource)); // 허용 alg만 → none/기타 거부
    // exactMatchClaims에는 issuer만 둔다: audience까지 넣으면 Nimbus가 aud를 [audience]와
    // "완전 일치"로 요구하게 되어, 실제 Keycloak처럼 aud가 다중값(예: ["it-client","realm-management"])인
    // 정상 토큰이 오탐 거부된다. audience는 아래 requiredAudience(첫 인자)로만 넘겨 "포함 검사"로 검증한다.
    JWTClaimsSet exact = new JWTClaimsSet.Builder().issuer(issuer).build();
    DefaultJWTClaimsVerifier<SecurityContext> v =
        new DefaultJWTClaimsVerifier<>(audience, exact, Set.of("exp"));
    // 정수 초(내림)다 — KeycloakConfig 가 Integer.MAX_VALUE 초를 넘는 값을 거부하므로 공개 입구로는 감기지 않는다.
    v.setMaxClockSkew((int) skew.getSeconds());
    p.setJWTClaimsSetVerifier(new ClaimsVerifier(v, issuer, audience));
    this.processor = p;
  }

  // 한 번의 validate() 동안 감싼 판정이 거부의 종류를 적는 문맥의 열쇠 — 처리기는 스레드 사이에 공유되므로 문맥(Nimbus 의
  // SimpleSecurityContext)은 호출마다 새로 만든다. 처음 적힌 종류만 남는다.
  private static final String REFUSAL_KIND = "io.github.xzawed.keycloak.refusal-kind";

  private static void refused(SecurityContext ctx, String kind) {
    if (ctx instanceof SimpleSecurityContext c && kind != null) {
      c.putIfAbsent(REFUSAL_KIND, kind);
    }
  }

  // 헤더 typ — Nimbus 기본값(DefaultJOSEObjectTypeVerifier.JWS: 없음 · "JWT")과 같은 판정. Nimbus 의 거부는 헤더 typ 값을
  // 그대로(CR LF 까지) 싣는다 — 원인으로 달지 않고 값 없는 것으로 바꾼다.
  private static final class TypeVerifier implements JOSEObjectTypeVerifier<SecurityContext> {
    private final JOSEObjectTypeVerifier<SecurityContext> nimbus =
        new DefaultJOSEObjectTypeVerifier<>(com.nimbusds.jose.JOSEObjectType.JWT, null);

    @Override
    public void verify(com.nimbusds.jose.JOSEObjectType type, SecurityContext ctx) throws BadJOSEException {
      try {
        nimbus.verify(type, ctx);
      } catch (BadJOSEException e) {
        refused(ctx, "header typ not allowed");
        throw new BadJOSEException("JOSE header typ not allowed");
      }
    }
  }

  // 키 선택 — 허용 밖 alg 는 안쪽 선택기도 빈 목록을 내지만 「kid 를 못 찾음」과 같은 Nimbus 문구라, 여기서 먼저 갈라 적는다.
  private static final class KeySelector implements JWSKeySelector<SecurityContext> {
    private final Set<JWSAlgorithm> allowedAlgs;
    private final JWSVerificationKeySelector<SecurityContext> nimbus;

    KeySelector(Set<JWSAlgorithm> allowedAlgs, JWKSource<SecurityContext> jwkSource) {
      this.allowedAlgs = allowedAlgs;
      this.nimbus = new JWSVerificationKeySelector<>(allowedAlgs, jwkSource);
    }

    @Override
    public List<? extends java.security.Key> selectJWSKeys(com.nimbusds.jose.JWSHeader header, SecurityContext ctx)
        throws com.nimbusds.jose.KeySourceException {
      if (!allowedAlgs.contains(header.getAlgorithm())) {
        refused(ctx, "algorithm not allowed");
        return List.of();
      }
      // kid 없는 머리는 키 조회 · JWKS 요청 전에 모르는 kid 로 거부한다(등록부 kid-missing-divergent) — Keycloak 은 모든
      // 토큰에 kid 를 쓰고, 재조회는 머리에 kid 를 더하지 못한다. Nimbus 는 kid 없이 alg 에 맞는 키를 다 시도해 받았다(실측).
      // 문자열이 아닌 kid 는 Nimbus 가 머리를 읽을 때 이미 거부한다.
      if (header.getKeyID() == null || header.getKeyID().isEmpty()) {
        refused(ctx, "unknown kid");
        return List.of();
      }
      // crit 는 검증기가 알아야 하는 머리 매개변수를 부른다(RFC 7515 §4.1.11) — 이 SDK 가 아는 것은 없으므로 있으면 거부한다.
      // Nimbus 는 제가 아는 이름(b64)이면 받았다. 토큰이 고른 이름은 싣지 않는다.
      if (header.getCriticalParams() != null) {
        refused(ctx, "critical header parameters are not supported");
        return List.of();
      }
      List<? extends java.security.Key> found;
      try {
        found = nimbus.selectJWSKeys(header, ctx);
      } catch (RateLimitReachedException e) {
        refused(ctx, "unknown kid (refetch rate-limited)");
        throw e; // 메시지 없는 예외다 — 원인으로 남는다(JwksCancellationTest 가 그 타입을 본다)
      }
      if (found.isEmpty()) {
        refused(ctx, "unknown kid");
      }
      return found;
    }
  }

  // 클레임 — Nimbus 가 거부한 집합의 종류를 그 검사 순서(aud → 필수 클레임 → iss 정확일치)를 따라 처음 걸린 것으로 고른다.
  // 판정은 Nimbus 가 이미 했다(여기서 받아들이는 일은 없다). exp 부재 · 만료 등은 종류 없이 「JWT validation failed」로 나간다.
  // Nimbus 의 클레임 거부 문구는 값을 싣지 않는다 — 원인으로 남긴다(TokenValueEchoTest 가 사슬 전체를 본다).
  private static final class ClaimsVerifier implements JWTClaimsSetVerifier<SecurityContext> {
    private final DefaultJWTClaimsVerifier<SecurityContext> nimbus;
    private final String issuer;
    private final String audience;

    ClaimsVerifier(DefaultJWTClaimsVerifier<SecurityContext> nimbus, String issuer, String audience) {
      this.nimbus = nimbus;
      this.issuer = issuer;
      this.audience = audience;
    }

    @Override
    public void verify(JWTClaimsSet claims, SecurityContext ctx) throws BadJWTException {
      try {
        nimbus.verify(claims, ctx);
      } catch (BadJWTException e) {
        refused(ctx, kindOf(claims));
        throw e;
      }
    }

    private String kindOf(JWTClaimsSet claims) {
      if (audience != null && (claims.getAudience() == null || !claims.getAudience().contains(audience))) {
        return "audience mismatch";
      }
      if (claims.getExpirationTime() == null) {
        return null;
      }
      return Objects.equals(issuer, claims.getIssuer()) ? null : "issuer mismatch";
    }
  }
  /**
   * Production validator for the realm {@code md} describes, querying its JWKS lazily. The accepted signature
   * algorithms are {@link io.github.xzawed.keycloak.core.KeycloakConfig#getSignatureAlgorithms()}.
   */
  public static JwtValidator forRealm(OidcMetadata md, io.github.xzawed.keycloak.core.KeycloakConfig cfg,
                                      String audience) {
    return forRealmWith(md, cfg, algorithmsOf(cfg), audience);
  }

  /**
   * Same as {@link #forRealm(OidcMetadata, io.github.xzawed.keycloak.core.KeycloakConfig, String)} with the algorithms
   * given as a Nimbus type.
   *
   * @deprecated puts a Nimbus type on the public surface (§4) — set
   *     {@link io.github.xzawed.keycloak.core.KeycloakConfig.Builder#signatureAlgorithms} and call
   *     {@link #forRealm(OidcMetadata, io.github.xzawed.keycloak.core.KeycloakConfig, String)}. Removed in 2.0.
   * @throws io.github.xzawed.keycloak.core.exception.KeycloakConfigException an algorithm outside
   *     {@link io.github.xzawed.keycloak.core.KeycloakConfig#SUPPORTED_SIGNATURE_ALGORITHMS} — the same refusal the config
   *     builder makes.
   */
  @Deprecated
  public static JwtValidator forRealm(OidcMetadata md, io.github.xzawed.keycloak.core.KeycloakConfig cfg,
                                      Set<JWSAlgorithm> allowedAlgs, String audience) {
    // 설정을 거치지 않는 공개 입구라 설정과 같은 목록 · 같은 문구로 거부한다 — 그대로 두면 none · HS · 오타가 이 길로 들어와
    // 모든 토큰이 「algorithm not allowed」 로 거부된다(HS 는 validate 가 키 조회 전에 거부한다). null · 빈 집합은 설정의 빈 목록과
    // 같은 문구다 — 그대로 두면 Nimbus 의 NPE · IAE(JWSVerificationKeySelector 생성자)가 공개 API 로 샜다(§4, 실측).
    if (allowedAlgs == null || allowedAlgs.isEmpty()) {
      throw new io.github.xzawed.keycloak.core.exception.KeycloakConfigException(
          "signatureAlgorithms must be non-empty", null);
    }
    for (JWSAlgorithm alg : allowedAlgs) {
      // ⚠️ List.of 의 contains(null) 은 NPE 다 — null 원소는 먼저 거른다.
      String name = alg == null ? null : alg.getName();
      if (name == null || !io.github.xzawed.keycloak.core.KeycloakConfig.SUPPORTED_SIGNATURE_ALGORITHMS.contains(name)) {
        throw new io.github.xzawed.keycloak.core.exception.KeycloakConfigException(
            "unsupported signature algorithm: " + name, null);
      }
    }
    return forRealmWith(md, cfg, allowedAlgs, audience);
  }

  // config의 서명 알고리즘 이름(List<String>)을 Nimbus JWSAlgorithm 집합으로 변환한다 — §4에 따라 Nimbus 타입은 공개 API(config)에
  // 노출하지 않으므로 config는 문자열로 보유하고 경계에서만 변환한다. 패키지 가시성: 변환을 단위 테스트로 직접 검증한다.
  static Set<JWSAlgorithm> algorithmsOf(io.github.xzawed.keycloak.core.KeycloakConfig cfg) {
    Set<JWSAlgorithm> algs = new LinkedHashSet<>();
    for (String name : cfg.getSignatureAlgorithms()) {
      algs.add(JWSAlgorithm.parse(name));
    }
    return algs;
  }

  // 패키지 전용 — 시험이 이 원격 체인을 핀 검사 없이(HS 를 허용한 채) 만들어 validate 의 HS 거부 · oct 를 버리는 키 저장소를 잰다
  // (JwksOctKeyTest). 공개 입구 둘은 이미 걸러진 집합만 넘긴다.
  static JwtValidator forRealmWith(OidcMetadata md, io.github.xzawed.keycloak.core.KeycloakConfig cfg,
                                           Set<JWSAlgorithm> allowedAlgs, String audience) {
    try {
      // JWKS fetch도 KeycloakConfig의 connect/read 타임아웃을 따른다 (M.7): 기본
      // DefaultResourceRetriever는 자체 기본 타임아웃을 쓰므로 그대로 두면 설정이 무시된다.
      // ⚠️ 기본 DefaultResourceRetriever는 HttpURLConnection의 기본 동작(리다이렉트 추종)을
      // 그대로 쓴다 — JWKS가 예상 밖 3xx를 주면 공격자가 고른 URL의 응답을 **서명 검증용 키
      // 집합으로 사용**하게 된다. NoRedirectResourceRetriever가 그 확장점을 막는다.
      com.nimbusds.jose.util.DefaultResourceRetriever retriever =
          new NoRedirectResourceRetriever(
              (int) cfg.getConnectTimeout().toMillis(), (int) cfg.getReadTimeout().toMillis(),
              BoundedTransport.socketFactory(cfg.getSslContext()));   // 설정한 TLS(사설 CA · mTLS) — 미설정이면 null
      // 미해결 kid 재조회 rate-limit 간격을 config로 설정 가능하게 한다(기본 30초 = Nimbus
      // DEFAULT_RATE_LIMIT_MIN_INTERVAL 동형). 위조 kid 폭주에 대한 DoS 증폭 상한.
      // ⚠️ Nimbus는 rate-limit 간격이 캐시 TTL(JWKS_MAX_AGE_SECONDS) 이상이면 build()에서 IllegalStateException을
      // 던진다(캐시가 만료돼도 rate-limit이 재조회를 막아 영영 갱신할 수 없는 구성이므로 정당한 거부다).
      // 그대로 두면 이 foreign 예외가 공개 API로 새어나가므로(§4 위반) 경계에서 SDK 타입으로 바꾼다.
      JWKSource<SecurityContext> src;
      try {
        src = remoteJwkSource(md.getJwksUri().toURL(), retriever, cfg.getJwksMinRefetch(),
            cfg.getConnectTimeout().toMillis() + cfg.getReadTimeout().toMillis());
      } catch (IllegalStateException e) {
        throw new io.github.xzawed.keycloak.core.exception.KeycloakConfigException(
            "jwksMinRefetch (" + cfg.getJwksMinRefetch().toSeconds()
                + "s) must be shorter than the JWKS cache time-to-live ("
                + JWKS_MAX_AGE_SECONDS + "s)", e);
      }
      return new JwtValidator(src, md.getIssuer(), audience, allowedAlgs, cfg.getClockSkew(), false);
    } catch (java.net.MalformedURLException e) {
      throw new TokenValidationException("Invalid JWKS URI", e);
    }
  }
  // forRealm 의 JWKS 체인. 캐시 TTL 은 JWKS_MAX_AGE_SECONDS · outage tolerance 는 끈다(켜면 장애 중 낡은 집합을 돌려준다).
  // refresh-ahead(기본 켜짐 — TTL 의 마지막 30초에 온 검증이 백그라운드로 미리 가져온다)는 그대로다: 나이를 줄일 뿐
  // 늘리지 않는다. 시험은 이 체인을 jwkSource() 로 꺼내 가짜 시계로 돌린다(JwksMaxAgeTest).
  // 그 백그라운드 조회는 Nimbus 기본(검증기마다 비데몬 단일 스레드 executor, 닫히지 않음)이 아니라 SDK 공유 데몬 풀에서 돈다 —
  // 창 길이는 Nimbus 기본값 그대로(DEFAULT_REFRESH_AHEAD_TIME), 예약 refresh 는 끈 채(scheduled executor null), 공유 풀이라
  // 닫을 때 멈추지 않는다(false). 상세: JwksRefreshExecutor · 시험 JwksRefreshAheadThreadTest.
  // refreshWaitMillis — 다른 호출의 조회 뒤에서 기다리는 호출자의 상한. 조회 하나의 최대 시간(connect + read)이다: Nimbus
  // 기본 15초면 설정이 허용하는 느린 조회가 끝나기 전에 기다리던 호출자가 포기한다. ⚠️ 270초(TTL − refresh-ahead)에서 자른다 —
  // 둘의 합이 TTL 을 넘으면 Nimbus 가 build() 에서 IllegalArgumentException 을 던진다(JwksRefreshWaitTest). 두 타임아웃은
  // 각각 int 범위로 검증되므로 long 합은 넘치지 않는다.
  private static JWKSource<SecurityContext> remoteJwkSource(java.net.URL jwksUrl,
      com.nimbusds.jose.util.ResourceRetriever retriever, Duration minRefetch, long refreshWaitMillis) {
    long ttl = JWKS_MAX_AGE_SECONDS * 1000L;
    return JWKSourceBuilder.create(jwksUrl, retriever)
        .cache(ttl, Math.min(refreshWaitMillis, ttl - JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME))
        .refreshAheadCache(JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME, null, JwksRefreshExecutor.shared(), false,
            null, false)
        .outageTolerant(false)
        .rateLimited(minRefetch.toMillis())
        .build();
  }
  static JwtValidator withStaticJwks(JWKSet jwks, String issuer, String audience,
                                     Set<JWSAlgorithm> allowedAlgs, Duration skew) {
    return withJwkSource(new ImmutableJWKSet<>(jwks), issuer, audience, allowedAlgs, skew);
  }
  static JwtValidator withJwkSource(JWKSource<SecurityContext> jwkSource, String issuer, String audience,
                                    Set<JWSAlgorithm> allowedAlgs, Duration skew) {
    return new JwtValidator(jwkSource, issuer, audience, allowedAlgs, skew, false);
  }
  // 이 검증기가 받는 서명 알고리즘 — 패키지 전용(시험이 forRealm 의 설정 → 알고리즘 배선을 본다).
  Set<JWSAlgorithm> allowedAlgorithms() {
    return allowedAlgs;
  }
  // 이 검증기의 키 원천 — 패키지 전용(시험이 forRealm 이 만든 체인을 꺼낸다).
  JWKSource<SecurityContext> jwkSource() {
    return jwkSource;
  }
  // id_token 검증기(AuthClient.validateIdToken · 교환) — 요구 aud 를 client id 로 바꾸고(OIDC Core §2·§3.1.3.7: id_token 의 aud
  // 는 client id 를 담는다) 종류를 id_token 으로 바꾼다: 액세스 토큰의 typ 허용 목록 대신 typ "ID" 와 그다음 azp 를 본다. 키
  // 원천·iss·alg 핀·skew·필수 exp 는 이 검증기 것 그대로다. ⚠️ 여기서 forRealm 을 다시 부르면 키 저장소가 둘이 되어 교환 뒤
  // 첫 validate() 가 JWKS 를 다시 받고 장애 때 창당 상한이 두 배다(IdTokenAudienceJwksSharingTest).
  // 네트워크 I/O 없이 처리기만 새로 만든다. 패키지 전용 — 공개 입구는 AuthClient.validateIdToken 이다.
  JwtValidator withAudience(String audience) {
    return new JwtValidator(jwkSource, issuer, audience, allowedAlgs, skew, true);
  }
  // 반환 타입은 SDK 소유의 ValidatedToken (I.1): 이 SDK의 공개 API는 어떤 시그니처에서도
  // Nimbus 타입을 노출하지 않는다.
  // id_token 검증(AuthClient.validateIdToken — 교환의 requireValidNonce 도 그것을 부른다 → withAudience(..).validate)도 이
  // 메서드라 상한 검사는 여기 하나다. 서명·iss·aud·exp 를 통과한 뒤 종류별 검사가 있다 — 액세스 검증기는 typ 허용 목록
  // (requireAccessTokenType — Bearer · DPoP), id_token 검증기는 typ 허용 목록(requireIdTokenType — "ID") 다음 azp
  // (requireAuthorizedParty). 종류가 먼저다 — id_token 이라는 것이 azp 규칙의 전제다(아홉 언어 같은 순서). 전부 try 밖이라
  // 메시지가 그대로 나간다.
  public ValidatedToken validate(String accessToken) {
    // 상한이 먼저다 — 분해·디코드·JWKS 적재 전에. try 밖이라 이 메시지가 그대로 나간다. null 은 지금까지처럼 아래로 간다.
    if (accessToken != null && accessToken.length() > JWT_MAX_BYTES) {
      throw new TokenValidationException("token exceeds " + JWT_MAX_BYTES + " bytes", null);
    }
    com.nimbusds.jwt.SignedJWT jwt = parseSigned(accessToken);
    // ⚠️ HS(대칭) 서명은 설정이 허용해도 검증하지 않는다(등록부 hs-refusal-rests-on-libraries) — 이 SDK 의 키는 JWKS(공개
    // 문서)뿐이라 HMAC 비밀이 될 수 있는 것은 공개된 값뿐이다. 허용 목록 검사는 Nimbus(JWSVerificationKeySelector)가 키를
    // 찾는 자리에서 하므로, 같은 판정(allowedAlgs.contains)을 여기서 먼저 해 허용된 HS 만 키 조회·JWKS 요청 전에 거부한다 —
    // 허용 밖 alg 는 지금처럼 Nimbus 가 거부한다. oct 를 버리는 키 저장소(NoRedirectResourceRetriever)와 겹치는 방어다.
    // try 밖이라 이 메시지가 그대로 나간다.
    JWSAlgorithm alg = jwt.getHeader().getAlgorithm();
    if (allowedAlgs.contains(alg) && alg.getName().startsWith("HS")) {
      throw new TokenValidationException(
          "algorithm not allowed: " + alg.getName() + " (a JWKS holds public keys only)", null);
    }
    JWTClaimsSet claims;
    SimpleSecurityContext refusal = new SimpleSecurityContext();
    try {
      claims = processor.process(jwt, refusal);
    }
    catch (Exception e) {
      Object kind = refusal.get(REFUSAL_KIND);
      throw new TokenValidationException(
          kind == null ? "JWT validation failed" : "JWT validation failed: " + kind, e);
    }
    // 검증을 통과한 클레임만 본다 — 검증 전 클레임으로 판정하지 않는다.
    if (idToken) {
      requireIdTokenType(claims);
      requireAuthorizedParty(claims);
    } else {
      requireAccessTokenType(claims);
    }
    return ValidatedToken.from(claims);
  }

  // id_token 자리에 온 다른 토큰을 거부한다 — 허용 목록이다: 페이로드 typ 이 정확히(대소문자 구분) 문자열 "ID" 여야 한다. 부재 ·
  // 문자열이 아닌 값(숫자 · 배열 · JSON null …) · 그 밖의 문자열은 거부다. 액세스 토큰(typ "Bearer" — 클라이언트 설정에 따라 소문자
  // "bearer")도 aud 에 client id 를, azp 에 그 client 를 담을 수 있어 위 검사와 azp 를 전부 지난다 — 거부 목록이면 "bearer" 같은
  // 변형을 놓친다. azp(requireAuthorizedParty)보다 먼저 본다 — id_token 이라는 것이 azp 규칙의 전제라, 두 규칙에 다 걸리는 토큰은
  // 이 메시지다. 메시지는 상수다 — typ 은 토큰이 고른 문자열이라 싣지 않는다(azp 를 싣지 않는 것과 같은 이유).
  private static void requireIdTokenType(JWTClaimsSet claims) {
    if (!ID_TOKEN_TYPE.equals(claims.getClaim("typ"))) {
      throw new TokenValidationException("not an id_token (typ is not \"ID\")", null);
    }
  }

  // 액세스 토큰 자리의 종류 — 허용 목록이다(등록부 access-token-typ-deny-list). id_token · back-channel logout 토큰 · JARM 인가
  // 응답(AuthorizationResponseToken — typ 이 없고 iss = realm · aud = client id · exp)도 같은 realm 키로 서명되고, 기본 설정
  // (expectedAudience = clientId)의 aud 검사까지 지난다 — typ 클레임만이 그것을 가른다. Keycloak 의 자원 쪽 검사와 같게 본다:
  // TokenVerifier.TokenTypeCheck 는 equalsIgnoreCase 로 대조하고 typ 이 없으면 거부하며, DPoPUtil.withDPoPVerifier 는 Bearer · DPoP
  // 를 받는다. 그래서 typ 이 문자열이고 대소문자를 무시해 ACCESS_TOKEN_TYPES 의 하나와 같을 때만 받는다 — Keycloak 은 클라이언트
  // 옵션 「use lower-case bearer type in token responses」 아래 "bearer" 로 쓴다(TokenManager.formatTokenType). equalsIgnoreCase 는
  // Keycloak 의 그 비교이고, 이 두 낱말에서는 ASCII 대소문자 무시와 같다(그 글자로 대소문자가 바뀌는 비 ASCII 글자가 없다).
  // 메시지: typ 이 알려진 다섯(NON_ACCESS_TOKEN_TYPES)과 정확히 같으면 지금까지의 메시지(실리는 값은 그 다섯 상수 중 하나다), 그 밖
  // (부재 · 문자열 아님 · 다른 문자열)은 상수 메시지 — 토큰이 고른 typ 은 싣지 않는다.
  private static void requireAccessTokenType(JWTClaimsSet claims) {
    if (claims.getClaim("typ") instanceof String typ) {
      if (ACCESS_TOKEN_TYPES.stream().anyMatch(typ::equalsIgnoreCase)) {
        return;
      }
      if (NON_ACCESS_TOKEN_TYPES.contains(typ)) {
        throw new TokenValidationException("not an access token (typ \"" + typ + "\")", null);
      }
    }
    throw new TokenValidationException("not an access token (typ is not Bearer or DPoP)", null);
  }

  // id_token 의 azp — OIDC Core §3.1.3.7 4·5. aud 가 둘 이상이면 azp 가 있어야 하고, azp 가 있으면(JSON null 도 있는 것이다)
  // 이 검증기의 요구 aud(= client id)와 같은 문자열이어야 한다. 액세스 토큰에는 걸지 않는다 — 액세스 토큰의 azp 는 그 토큰을
  // 요청한 클라이언트라 기대 audience 와 다른 것이 정상이다. 메시지에 azp 값을 싣지 않는다(토큰이 고른 문자열이다).
  private void requireAuthorizedParty(JWTClaimsSet claims) {
    if (!claims.getClaims().containsKey("azp")) {
      if (claims.getAudience().size() > 1) {
        throw new TokenValidationException("id_token has more than one audience but no azp", null);
      }
      return;
    }
    if (!(claims.getClaim("azp") instanceof String azp && azp.equals(audience))) {
      throw new TokenValidationException("id_token azp is not this client", null);
    }
  }

  // 분해한다 — 실패는 지금처럼 「JWT validation failed」 로 감싼다.
  private static com.nimbusds.jwt.SignedJWT parseSigned(String accessToken) {
    try {
      // alg=none / 미서명 JWT를 Nimbus의 암묵적 기본 동작에 의존하지 않고 명시적으로 거부한다.
      com.nimbusds.jwt.JWT jwt = com.nimbusds.jwt.JWTParser.parse(accessToken);
      if (!(jwt instanceof com.nimbusds.jwt.SignedJWT)) {
        throw new TokenValidationException("Unsecured or non-signed JWT rejected", null);
      }
      return (com.nimbusds.jwt.SignedJWT) jwt;
    }
    catch (Exception e) { throw new TokenValidationException("JWT validation failed", e); }
  }
}
