package io.github.xzawed.keycloak.auth;
import com.nimbusds.common.contenttype.ContentType;
import com.nimbusds.oauth2.sdk.*;
import com.nimbusds.oauth2.sdk.auth.*;
import com.nimbusds.oauth2.sdk.http.HTTPRequest;
import com.nimbusds.oauth2.sdk.http.HTTPResponse;
import com.nimbusds.oauth2.sdk.id.*;
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod;
import com.nimbusds.oauth2.sdk.token.RefreshToken;
import com.nimbusds.oauth2.sdk.token.Tokens;
import com.nimbusds.oauth2.sdk.token.TypelessAccessToken;
import com.nimbusds.oauth2.sdk.util.URLUtils;
import com.nimbusds.openid.connect.sdk.*;
import io.github.xzawed.keycloak.core.*;
import io.github.xzawed.keycloak.core.exception.KeycloakAuthException;
import io.github.xzawed.keycloak.core.exception.KeycloakConfigException;
import io.github.xzawed.keycloak.core.exception.KeycloakSdkException;
import io.github.xzawed.keycloak.core.exception.KeycloakTransportException;
import java.net.URI;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class AuthClient {
  private final KeycloakConfig config; private final OidcMetadata metadata;
  private volatile JwtValidator jwtValidator;   // 지연 생성 + 캐시 (WBS 3.6)
  // 설정한 TLS 컨텍스트의 소켓 팩토리(미설정이면 null = 오늘의 기본값) — 쥐고 있어야 풀의 연결이 다시 쓰인다(BoundedTransport.socketFactory).
  private final javax.net.ssl.SSLSocketFactory tls;
  public AuthClient(KeycloakConfig config, OidcMetadata metadata) {
    this(config, metadata, null);
  }
  // 패키지 전용 테스트 시임: 미리 만든 JwtValidator(예: withStaticJwks)를 주입해, 라이브 JWKS
  // 엔드포인트 없이 exchangeCode의 nonce 검증을 실 서명 id_token으로 검증할 수 있게 한다
  // (Kotlin AuthClient injectedValidator 동형). null이면 validate() 첫 호출 시 지연 생성된다.
  AuthClient(KeycloakConfig config, OidcMetadata metadata, JwtValidator injectedValidator) {
    this.config = config; this.metadata = metadata; this.jwtValidator = injectedValidator;
    this.tls = BoundedTransport.socketFactory(config.getSslContext());
  }

  // JWKS 기반 서명·issuer·audience·만료 검증 + 액세스 토큰의 종류: 페이로드 typ 이 Bearer · DPoP(ASCII 대소문자 무시)인 토큰만
  // 받는다 — 부재 · 문자열 아님 · 그 밖의 값(ID · Refresh · Offline · Logout · Serialized-ID 포함)은 거부. 실패 시 TokenValidationException.
  // 반환 타입은 SDK 소유의 ValidatedToken (I.1) — Nimbus 타입을 공개 API에 노출하지 않는다.
  public ValidatedToken validate(String accessToken) {
    return validator().validate(accessToken);
  }

  // id_token 검증 — 코드 교환이 nonce 를 대조하기 전에 돌리는 바로 그 검사다(requireValidNonce 가 이것을 부른다 — 사본이 없다):
  // 서명(validate() 와 같은 키 원천) · alg 핀과 HS 거부 · 길이 상한 · iss 정확일치 · aud 에 **clientId**(expectedAudience 가 아니다 —
  // 그것은 액세스 토큰이 향하는 리소스 서버의 값이다, OIDC Core §2·§3.1.3.7) · exp 필수 · skew · 페이로드 typ 이 정확히 "ID" ·
  // 그다음 azp(§3.1.3.7 4·5). nonce 는 보지 않는다(교환의 몫 — 돌려준 클레임의 nonce 는 호출자가 대조한다). 실패는 validate() 와
  // 같은 TokenValidationException 이다. 반환 타입은 SDK 소유의 ValidatedToken (I.1).
  public ValidatedToken validateIdToken(String idToken) {
    return validator().withAudience(config.getClientId()).validate(idToken);
  }

  // 액세스 토큰 검증기(aud = expectedAudience). 키 원천(JWKS 캐시·재조회 제한)은 이것 하나다 — id_token 검증기(validateIdToken ·
  // 교환)도 여기서 withAudience 로 파생해 같은 원천을 쓴다.
  private JwtValidator validator() {
    JwtValidator v = jwtValidator;
    if (v == null) {
      synchronized (this) {
        v = jwtValidator;
        if (v == null) {
          v = JwtValidator.forRealm(metadata, config, config.getExpectedAudience());
          jwtValidator = v;
        }
      }
    }
    return v;
  }

  // Nimbus HTTPRequest에 KeycloakConfig 타임아웃 적용 후 전송 (3.4~3.7 공용 헬퍼)
  // ⚠️ 전송은 req.send() 가 아니라 CappedResponseSender 다 — Nimbus send() 는 응답 본문을 크기 제한 없이 담는다
  // (32 MiB 본문에 호출 하나가 약 235 MB 할당 — TokenResponseCapTest). 다섯 호출부 모두 그것을 지난다 — 토큰·introspection 은
  // sendStrict(2xx 본문은 UTF-8 — TokenResponseClassTest), 본문을 쓰지 않는 logout 은 send.
  HTTPRequest applyTimeouts(HTTPRequest req) {
    req.setConnectTimeout((int) config.getConnectTimeout().toMillis());
    req.setReadTimeout((int) config.getReadTimeout().toMillis());
    // SSRF 하드닝: back-channel 요청은 3xx를 따라가지 않는다. Nimbus 기본값은 **추종**이라
    // 명시하지 않으면 token/refresh/introspect/logout이 전부 예상 밖 리다이렉트를 따라간다.
    // 이 헬퍼가 5개 send() 호출부의 단일 병목이라 여기 한 줄이 그 전부를 덮는다.
    // ⚠️ 단순한 SSRF보다 나쁜 실패 모드가 있다: logout이 302를 따라가 무관한 200을 받으면
    // **정상 반환**한다 — 호출자는 세션이 폐기됐다고 믿지만 살아 있다.
    // Rust(redirect::Policy::none())·Ruby·Go(ErrUseLastResponse)·.NET(AllowAutoRedirect=false)과 동형.
    // ⚠️ OIDC authorization-code의 redirect_uri는 브라우저 front-channel 개념이라 무관하다.
    req.setFollowRedirects(false);
    // 설정한 TLS(사설 CA 신뢰 · 클라이언트 인증서)도 이 병목 한 곳에서 다섯 송신 모두에 건다 — CappedResponseSender 가 요청의 팩토리를
    // 읽는다. 미설정이면 건드리지 않는다(오늘의 기본값 그대로). 이름 검증기는 바꾸지 않는다.
    if (tls != null) req.setSSLSocketFactory(tls);
    return req;
  }
  public AuthorizationUrlRequest createAuthorizationRequest(URI redirectUri) {
    if (redirectUri == null) {
      throw new IllegalArgumentException("redirectUri must not be null");
    }
    RedirectUri.requireAbsolute(redirectUri);   // 상대 참조는 Nimbus build() 가 통과시킨다 — 검사만 한다(RedirectUri.java)
    Pkce pkce = Pkce.generate();
    State state = new State(); Nonce nonce = new Nonce();
    // scope 는 늘 정확한 "openid" 를 담는다(authorizationScope) — 그래서 언제나 OIDC 인가 요청이다. Kotlin 자매와 동형.
    URI built;
    try {
      built = new com.nimbusds.openid.connect.sdk.AuthenticationRequest.Builder(
                new ResponseType(ResponseType.Value.CODE), authorizationScope(),
                new ClientID(config.getClientId()), redirectUri)
              .endpointURI(metadata.getAuthorizationEndpoint())
              .state(state).nonce(nonce)
              .codeChallenge(pkce.nimbusVerifier(), CodeChallengeMethod.S256)
              .build().toURI();
    } catch (IllegalStateException e) {
      // ⚠️ Nimbus 는 build() 에서 redirect_uri 를 검사한다 — fragment(RFC 6749 §3.1.2)·금지 scheme
      // (javascript·data 등)·금지 쿼리 파라미터(code·state 등)를 IllegalStateException 으로 거부하고,
      // 그대로 두면 §4 경계를 넘어 공개 API 로 샌다. 잘못된 콜백 URL 은 IdP 가 거절한 것이 아니라 앱 구성
      // 오류다 — Rust `redirect_url()`·Kotlin 과 같은 분류. Nimbus 사유를 메시지에 그대로 싣는다(입력 URI
      // 전체를 되울리지 않고, 다른 원인이 섞여도 진단이 남는다).
      throw new KeycloakConfigException("invalid redirect_uri: " + e.getMessage(), e);
    }
    // ⚠️ Nimbus toURI() 는 URIUtils.stripQueryString 이 디코드된 getPath() 로 경로를 다시 지어 realm 조각을 풀었다 —
    // `a%2Fb` → `a/b` · `%C3%A9` → 날것 é(실측, RealmIssuerSegmentTest). 쿼리만 Nimbus 것을 쓰고 경로는 우리 엔드포인트 그대로다.
    URI authorizationUrl = URI.create(metadata.getAuthorizationEndpoint() + "?" + built.getRawQuery());
    return new AuthorizationUrlRequest(authorizationUrl, pkce.getVerifier(), state.getValue(), nonce.getValue());
  }
  // Authorization Code 그랜트로 토큰 교환 (I.2). PKCE code_verifier를 포함해 토큰 엔드포인트에
  // POST한다. 기밀 클라이언트(clientSecret 설정됨)는 ClientSecretBasic, 퍼블릭 클라이언트는
  // client_id만 본문에 포함한다(clientAuth() 미사용 — Secret 없이 인증 불가하므로).
  public TokenSet exchangeCode(String code, URI redirectUri, String codeVerifier) {
    return exchangeCode(code, redirectUri, codeVerifier, null);
  }

  // OIDC nonce 재생 방지: expectedNonce가 주어지면(createAuthorizationRequest의 getNonce()) 응답
  // id_token을 강화 JwtValidator로 서명·iss·aud(= clientId)·exp·azp까지 검증한 뒤 nonce 클레임을 대조한다 —
  // 불일치·부재·검증실패는 모두 거부(fail-closed). null이면 id_token 검증을 건너뛴다(무-nonce 흐름).
  public TokenSet exchangeCode(String code, URI redirectUri, String codeVerifier, String expectedNonce) {
    TokenSet tokenSet;
    try {
      long issuedAt = Instant.now().getEpochSecond();
      // OIDC 인지 파서로 파싱해야 id_token이 보존된다(플레인 TokenResponse.parse는 Tokens만
      // 만들고 OIDCTokens/id_token을 인지하지 못한다).
      HTTPRequest req = applyTimeouts(buildExchangeCodeRequest(code, redirectUri, codeVerifier));
      TokenResponse resp = TokenResponses.oidcToken(CappedResponseSender.sendStrict(req, "token"), "Authorization code exchange");
      if (!resp.indicatesSuccess()) {
        var err = resp.toErrorResponse().getErrorObject();
        throw new KeycloakAuthException("Authorization code exchange failed: "
            + reason(err), OAuthErrorCode.carried(err.getCode(), sentValues(req, config.getClientSecret())), null);
      }
      tokenSet = toTokenSet(resp.toSuccessResponse().getTokens(), issuedAt);
    } catch (java.io.IOException e) {
      throw ioFailure("Authorization code exchange", e);
    } catch (com.nimbusds.oauth2.sdk.ParseException e) {
      throw new KeycloakAuthException("Authorization code exchange request error", null, e);
    }
    if (expectedNonce != null) {
      requireValidNonce(tokenSet.getIdToken(), expectedNonce);
    }
    return tokenSet;
  }

  // id_token의 nonce 클레임을 대조하기 전에 공개 validateIdToken 과 같은 검사(그 메서드다)로 서명·iss·aud(= clientId)·exp·
  // typ "ID"·azp 까지 검증한다. 키 원천은 validate() 의 것 하나다(withAudience — 두 번째 키 저장소를 만들지 않는다).
  // forRealm 의 TokenValidationException 도 「invalid id_token」으로 가도록 호출은 try 안에 둔다.
  // 패키지 가시성: 토큰 엔드포인트 send() 없이 nonce 로직을 단위 테스트로 검증하기 위함
  // (buildExchangeCodeRequest/buildLogoutRequest와 동일 패턴).
  void requireValidNonce(String idToken, String expectedNonce) {
    if (idToken == null) {
      throw new KeycloakAuthException(
          "Authorization code exchange failed: missing id_token for nonce validation", null, null);
    }
    ValidatedToken claims;
    try {
      claims = validateIdToken(idToken);
    } catch (io.github.xzawed.keycloak.core.exception.TokenValidationException e) {
      throw new KeycloakAuthException("Authorization code exchange failed: invalid id_token", null, e);
    }
    if (!expectedNonce.equals(claims.getClaims().get("nonce"))) {
      throw new KeycloakAuthException("Authorization code exchange failed: unexpected nonce", null, null);
    }
  }

  // exchangeCode()의 send() 이전 요청 구성만 분리: send() 없이 grant_type/code/code_verifier/
  // 엔드포인트를 빠른 단위 테스트로 검증하기 위한 패키지 가시성 헬퍼 (buildLogoutRequest와 동일 패턴).
  HTTPRequest buildExchangeCodeRequest(String code, URI redirectUri, String codeVerifier) {
    if (code == null) {
      throw new IllegalArgumentException("code must not be null");
    }
    if (codeVerifier == null) {
      throw new IllegalArgumentException("codeVerifier must not be null");
    }
    AuthorizationCodeGrant grant = new AuthorizationCodeGrant(
        requestValue("Authorization code exchange", "code", () -> new AuthorizationCode(code)), redirectUri,
        requestValue("Authorization code exchange", "code_verifier",
            () -> new com.nimbusds.oauth2.sdk.pkce.CodeVerifier(codeVerifier)));
    TokenRequest tr = authenticatesPublicFlows()
        ? new TokenRequest.Builder(metadata.getTokenEndpoint(),
            clientAuth("authorization code exchange"), grant).build()
        : new TokenRequest.Builder(metadata.getTokenEndpoint(), new ClientID(config.getClientId()), grant).build();
    return tr.toHTTPRequest();
  }

  public TokenSet clientCredentialsToken() {
    try {
      TokenRequest tr = new TokenRequest.Builder(metadata.getTokenEndpoint(),
          clientAuth("the client_credentials grant"), new ClientCredentialsGrant())
          .scope(configuredScope())
          .build();
      long issuedAt = Instant.now().getEpochSecond();
      HTTPRequest req = applyTimeouts(tr.toHTTPRequest());
      TokenResponse resp = TokenResponses.token(CappedResponseSender.sendStrict(req, "token"), "Client credentials");
      if (!resp.indicatesSuccess()) {
        var err = resp.toErrorResponse().getErrorObject();
        throw new KeycloakAuthException("Client credentials failed: "
            + reason(err), OAuthErrorCode.carried(err.getCode(), sentValues(req, config.getClientSecret())), null);
      }
      return toTokenSet(resp.toSuccessResponse().getTokens(), issuedAt);
    } catch (java.io.IOException e) {
      throw ioFailure("Client credentials", e);
    } catch (com.nimbusds.oauth2.sdk.ParseException e) {
      throw new KeycloakAuthException("Client credentials request error", null, e);
    }
  }

  public TokenSet refresh(String refreshToken) {
    if (refreshToken == null) {
      throw new IllegalArgumentException("refreshToken must not be null");
    }
    try {
      long issuedAt = Instant.now().getEpochSecond();
      HTTPRequest req = applyTimeouts(buildRefreshRequest(refreshToken));
      // OIDC 파서다 — Keycloak 은 openid 세션의 refresh 에 새 id_token 을 준다(플레인 파서는 그것을 버렸다 · AuthClientTokenTypeTest)
      TokenResponse resp = TokenResponses.oidcToken(CappedResponseSender.sendStrict(req, "token"), "Token refresh");
      if (!resp.indicatesSuccess()) {
        var err = resp.toErrorResponse().getErrorObject();
        throw new KeycloakAuthException("Token refresh failed: "
            + reason(err), OAuthErrorCode.carried(err.getCode(), sentValues(req, config.getClientSecret())), null);
      }
      return toTokenSet(resp.toSuccessResponse().getTokens(), issuedAt);
    } catch (java.io.IOException e) {
      throw ioFailure("Token refresh", e);
    } catch (com.nimbusds.oauth2.sdk.ParseException e) {
      throw new KeycloakAuthException("Token refresh request error", null, e);
    }
  }

  // refresh()의 send() 이전 요청 구성. ⚠️ 공개 클라이언트도 refresh 할 수 있다 — Keycloak 이
  // 허용한다(실측 2026-09-24, KC 26.6: 200). exchangeCode 와 같이 시크릿이 없으면 client_id 를
  // 본문에 싣는다(예전엔 clientAuth() 가 로컬에서 거부해 공개 클라이언트가 갱신을 못 했다).
  HTTPRequest buildRefreshRequest(String refreshToken) {
    RefreshTokenGrant grant = new RefreshTokenGrant(
        requestValue("Token refresh", "refresh_token", () -> new RefreshToken(refreshToken)));
    TokenRequest tr = authenticatesPublicFlows()
        ? new TokenRequest.Builder(metadata.getTokenEndpoint(), clientAuth("token refresh"), grant).build()
        : new TokenRequest.Builder(metadata.getTokenEndpoint(), new ClientID(config.getClientId()), grant).build();
    return tr.toHTTPRequest();
  }

  public void logout(String refreshToken) {
    try {
      HTTPResponse resp = CappedResponseSender.send(applyTimeouts(buildLogoutRequest(refreshToken)), "logout");
      // Keycloak 의 성공은 204 뿐이다 — 2xx 전부를 받으면 가로챈 200 로그인 페이지도 성공이었다(등록부 logout-2xx-html-false-success)
      if (resp.getStatusCode() != java.net.HttpURLConnection.HTTP_NO_CONTENT) {
        throw new KeycloakAuthException("Logout failed (HTTP " + resp.getStatusCode() + ")", null, null);
      }
    } catch (java.io.IOException e) {
      throw transportFailure("Logout", e);
    }
  }

  // logout()의 send() 이전 요청 구성만 분리: send() 없이 HTTP method/endpoint/content-type/
  // Authorization 헤더/body를 빠른 단위 테스트로 검증하기 위한 패키지 가시성 헬퍼 (3a Important fix).
  HTTPRequest buildLogoutRequest(String refreshToken) {
    if (refreshToken == null) {
      throw new IllegalArgumentException("refreshToken must not be null");
    }
    try {
      HTTPRequest req = new HTTPRequest(HTTPRequest.Method.POST, metadata.getEndSessionEndpoint().toURL());
      req.setEntityContentType(ContentType.APPLICATION_URLENCODED);
      Map<String, List<String>> params = new LinkedHashMap<>();
      // 공개 클라이언트도 로그아웃할 수 있다(실측: 204, 이후 같은 토큰 "Session not active") —
      // 시크릿이 없으면 Basic 대신 client_id 를 본문에 싣는다. ⚠️ 인증은 본문을 지은 **뒤에** 건다 — private_key_jwt 의 applyTo 는
      // 지금 본문에 assertion 두 필드를 더해 다시 쓴다(먼저 걸면 아래 setBody 가 그것을 지운다). Basic 은 헤더라 순서와 무관하다.
      boolean authenticated = authenticatesPublicFlows();
      if (!authenticated) {
        params.put("client_id", Collections.singletonList(config.getClientId()));
      }
      params.put("refresh_token", Collections.singletonList(refreshToken));
      req.setBody(URLUtils.serializeParameters(params));
      if (authenticated) {
        clientAuth("logout").applyTo(req);
      }
      return req;
    } catch (java.net.MalformedURLException e) {
      throw new KeycloakAuthException("Logout request error", null, e);
    }
  }

  // RFC 7662 토큰 introspection: metadata.getIntrospectionEndpoint()에 client 인증 포함 POST (WBS 3.7).
  public IntrospectionResult introspect(String token) {
    try {
      HTTPRequest req = applyTimeouts(buildIntrospectionRequest(token));
      TokenIntrospectionResponse tir =
          TokenResponses.introspection(CappedResponseSender.sendStrict(req, "introspection"));
      if (!tir.indicatesSuccess()) {
        var err = tir.toErrorResponse().getErrorObject();
        throw new KeycloakAuthException("Introspection failed: "
            + reason(err), OAuthErrorCode.carried(err.getCode(), sentValues(req, config.getClientSecret())), null);
      }
      return toIntrospectionResult(tir.toSuccessResponse());
    } catch (java.io.IOException e) {
      throw ioFailure("Introspection", e);
    } catch (com.nimbusds.oauth2.sdk.ParseException e) {
      throw new KeycloakAuthException("Introspection request error", null, e);
    }
  }

  // 전송 실패 — 상한을 넘는 응답(CappedResponseSender.TooLarge)도 IOException 이라 같은 타입으로 던지되, 메시지는 무엇이
  // 상한을 넘었는지 말한다(응답을 인용하지 않는다). 그 밖의 IOException 은 지금까지의 「… transport failure」 그대로다.
  private static KeycloakTransportException transportFailure(String operation, java.io.IOException e) {
    return new KeycloakTransportException(e instanceof CappedResponseSender.TooLarge
        ? operation + " failed: " + e.getMessage() : operation + " transport failure", e);
  }

  // 송신의 IOException 을 계급으로 가른다(등록부 token-response-class-divergent) — 끝까지 왔으나 쓸 수 없는 응답(2xx 본문이 UTF-8 이
  // 아니다 — CappedResponseSender.NotUtf8)은 그 레인의 인증 오류이고, 끝까지 오지 않은 응답(네트워크·타임아웃·상한 초과·깨진 틀)은
  // 전송 실패다. 메시지는 무엇이 UTF-8 이 아닌지만 말한다(응답을 인용하지 않는다 — 원인은 그 상수 메시지의 예외다, TooLarge 처럼).
  private static KeycloakSdkException ioFailure(String operation, java.io.IOException e) {
    return e instanceof CappedResponseSender.NotUtf8
        ? new KeycloakAuthException(operation + " failed: " + e.getMessage(), null, e)
        : transportFailure(operation, e);
  }

  // introspect()의 send() 이전 요청 구성만 분리: send() 없이 HTTP method/endpoint/content-type/
  // Authorization 헤더/body를 빠른 단위 테스트로 검증하기 위한 패키지 가시성 헬퍼 (buildLogoutRequest와 동일 패턴).
  HTTPRequest buildIntrospectionRequest(String token) {
    if (token == null) {
      throw new IllegalArgumentException("token must not be null");
    }
    TokenIntrospectionRequest req = new TokenIntrospectionRequest(
        metadata.getIntrospectionEndpoint(), clientAuth("token introspection"),
        requestValue("Introspection", "token", () -> new TypelessAccessToken(token)));
    return req.toHTTPRequest();
  }

  // ⚠️ `Scope.isEmpty()`는 **원소 수**를 센다 — 원소가 하나라도 있으면 그 값이 공백이든 빈
  // 문자열이든 폴백이 발동하지 않고, Nimbus 가 `IllegalArgumentException("The value must not be
  // null or empty string")` 을 던져 §4 경계를 넘어 공개 API 로 샌다. `KeycloakConfig.Builder`
  // 는 scope 값을 검증하지 않으므로(그 클래스에 scope 검증 0건) 도달 가능하다.
  // 그래서 **생성 전에** 공백 원소를 거른다 — client_credentials 가 이것을 지나고, 인가 요청은 같은 거름을 하는
  // authorizationScope 를 지난다(한때 인가 요청만 걸러 client_credentials 가 같은 설정으로 샜다). Kotlin 자매도 같은 모양이다.
  private Scope configuredScope() {
    return new Scope(
        config.getScopes().stream()
            .filter(s -> s != null && !s.isBlank())
            .toArray(String[]::new));
  }

  // 인가 요청의 scope — 정확한 "openid" 를 맨 앞에 한 번, 이어서 설정값을 공백으로 나눈 토큰을 순서대로(빈 토큰과 "openid" 는
  // 뺀다). 아홉 언어가 같은 문자열을 낸다(Rust 는 openidconnect 가 openid 를 맨 앞에 붙인다). openid 가 없으면 Keycloak 이
  // id_token 을 주지 않아 nonce 를 넘긴 exchangeCode 가 늘 실패했다(AuthClientScopeFallbackTest#authUrlOpenidScope…).
  // ⚠️ Nimbus Scope 는 LinkedHashSet 이라 같은 토큰 둘은 하나로 준다 — 자매 일곱은 그대로 보낸다. 탭 같은 공백류만인 토큰도
  // 뺀다(Nimbus 가 IAE 로 거부 · RFC 6749 scope-token 밖) — 자매는 싣는다. 둘 다 Keycloak 이 집합으로 읽어(distinct) 결과는 같다. client_credentials 는
  // configuredScope 그대로다.
  private Scope authorizationScope() {
    Scope scope = new Scope("openid");
    for (String s : config.getScopes()) { // 원소는 null 이 아니다 — KeycloakConfig 가 requireNoNulls · List.copyOf
      for (String token : s.split(" ")) {
        if (!token.isBlank() && !token.equals("openid")) scope.add(token);
      }
    }
    return scope;
  }

  // ⚠️ Nimbus 값 타입(AuthorizationCode·CodeVerifier·RefreshToken·TypelessAccessToken)은 생성자에서
  // 값을 검사한다 — 빈·공백 문자열과 RFC 7636 §4.1 밖의 verifier(43–128 자, [A-Za-z0-9-._~])를
  // `IllegalArgumentException` 으로 거부하고, 그대로 두면 §4 경계를 넘어 공개 API 로 샌다(공백 scope 와
  // 같은 모양). 자매 일곱은 같은 값을 서버로 보내 400 → SDK 인증 오류를 받으므로(실측 2026-09-25),
  // 요청을 보내지 않은 채 같은 분류인 KeycloakAuthException 으로 바꾼다. null 은 여기 오기 전에 각
  // 호출부가 SDK 소유의 IllegalArgumentException 으로 거부한다(호출 계약 위반이지 값 오류가 아니다).
  private static <T> T requestValue(String operation, String param, java.util.function.Supplier<T> ctor) {
    try {
      return ctor.get();
    } catch (IllegalArgumentException e) {
      throw new KeycloakAuthException(operation + " request error: invalid " + param, null, e);
    }
  }

  // error_description 은 IdP 가 쓴 산문이라 요청이 보낸 토큰을 되울리거나 IdP 가 심은 토큰을 실을 수 있다 — 그래서 싣지 않는다.
  // OAuth 코드는 oauthError 필드로 가고({@link OAuthErrorCode#carried}) 메시지는 HTTP 상태만 싣는다 — 자매 일곱 SDK 와 같다.
  private static final java.util.Set<String> SECRET_PARAMS = java.util.Set.of(
      "code", "code_verifier", "refresh_token", "token", "client_secret", "client_assertion", "password");

  /** 오류 응답의 사유 — 그 응답의 HTTP 상태(응답을 인용하지 않는다). */
  static String reason(ErrorObject err) {
    return "HTTP " + err.getHTTPStatusCode();
  }

  /** 이 요청이 실어 보낸 비밀 값 — Basic 자격, 시크릿, 비밀 파라미터(디코딩된 값). */
  private static List<String> sentValues(HTTPRequest sent, char[] clientSecret) {
    List<String> values = new java.util.ArrayList<>();
    String authorization = sent.getAuthorization();
    if (authorization != null) values.add(authorization.substring(authorization.indexOf(' ') + 1));
    if (clientSecret != null) values.add(new String(clientSecret));
    if (sent.getBody() != null) {
      URLUtils.parseParameters(sent.getBody()).forEach((name, vs) -> {
        if (SECRET_PARAMS.contains(name)) values.addAll(vs);
      });
    }
    values.removeIf(v -> v == null || v.isEmpty());
    return values;
  }

  static IntrospectionResult toIntrospectionResult(TokenIntrospectionSuccessResponse s) {
    return new IntrospectionResult(s.isActive(),
        java.util.Optional.ofNullable(s.getUsername()),
        java.util.Optional.ofNullable(s.getClientID()).map(ClientID::getValue));
  }

  // 기밀 클라이언트(clientSecret 설정됨)를 요구하는 흐름(client-credentials/introspect — 서버도 공개
  // 클라이언트에게 401/403 으로 거부한다)의. refresh/logout/code 교환은 시크릿이 없으면 여기 오지 않는다.
  // 공용 클라이언트 인증. 퍼블릭/PKCE 클라이언트는 getClientSecret()이 null이라 예전에는
  // new String((char[]) null)이 맨 NPE로 터졌다 — 어떤 작업이 기밀 클라이언트를 요구하는지 알려주는
  // SDK 예외로 대체한다(실패 조건은 동일, 진단만 개선).
  // 타입은 KeycloakConfigException이다 — IdP가 거절한 것이 아니라 요청이 전송조차 되지 않는 로컬 구성
  // 미비이며, 같은 조건("clientSecret이 없다")을 admin AdminClient.requireClientSecret()이 이미
  // KeycloakConfigException으로 분류한다(Python KeycloakConfigError·Go *ConfigError 동형).
  // tls_client_auth(RFC 8705 §2.1) 는 시크릿 없는 기밀 클라이언트다 — 거부하지 않고 폼 client_id 만 싣는다(Authorization · client_secret
  // 없음 — Keycloak 26.6 실측: x509 클라이언트는 Basic `id:` 를 400 · introspection 401 로 거부한다 · TlsClientAuthRequestShapeTest).
  // 소켓 팩토리는 넘기지 않는다(null) — 인증서는 우리 운송(BoundedTransport)이 설정의 sslContext 로 내밀거나 앞단 프록시가 내민다.
  // ⚠️ 이 이름의 core 타입(io.github.xzawed.keycloak.core.ClientAuthentication)과 Nimbus 타입이 둘 다 와일드카드로 들어와 단순 이름이 모호하다.
  private com.nimbusds.oauth2.sdk.auth.ClientAuthentication clientAuth(String operation) {
    // 설정이 시크릿과 함께 두는 것을 거부하므로(KeycloakConfig.build) 방식이 있으면 시크릿은 없다.
    io.github.xzawed.keycloak.core.ClientAuthentication method = config.getClientAuthentication();
    if (method != null && PRIVATE_KEY_JWT.equals(method.method())) {
      return privateKeyJwt(method);
    }
    if (method != null) {
      return new PKITLSClientAuthentication(new ClientID(config.getClientId()), (javax.net.ssl.SSLSocketFactory) null);
    }
    char[] secret = config.getClientSecret();
    if (secret == null) {
      throw new KeycloakConfigException("Confidential client required: " + operation
          + " needs a configured clientSecret. Public/PKCE clients cannot use this operation — set"
          + " clientSecret on KeycloakConfig, or use createAuthorizationRequest()/exchangeCode()"
          + " for the public client flow.", null);
    }
    return new ClientSecretBasic(new ClientID(config.getClientId()), new Secret(new String(secret)));
  }

  private static final String PRIVATE_KEY_JWT = "private_key_jwt";

  // 코드 교환 · refresh · logout 이 클라이언트 인증을 싣는가 — 시크릿이 있거나 private_key_jwt 일 때. 그 밖(공개 클라이언트 ·
  // tls_client_auth)은 폼 client_id 만 싣는다(tls 는 인증서가 인증한다 — clientAuth 를 거쳐도 같은 모양이지만 slice 1 의 길을 둔다).
  private boolean authenticatesPublicFlows() {
    io.github.xzawed.keycloak.core.ClientAuthentication method = config.getClientAuthentication();
    return config.getClientSecret() != null || (method != null && PRIVATE_KEY_JWT.equals(method.method()));
  }

  // private_key_jwt(RFC 7523 §2.2) — 요청마다 core 가 새 assertion 을 서명한다(캐시 · 재사용 없음 — 이 메서드는 요청을 지을 때마다 불린다).
  // aud 는 검증기가 토큰 iss 로 기대하는 그 issuer 문자열 하나다(frontendUrl 이면 공개 issuer — Keycloak 26.6 실측: 공개 issuer · 토큰 ·
  // introspection 엔드포인트는 200, 배열 aud 는 400). Nimbus 는 폼에 client_assertion · client_assertion_type 만 싣는다(client_id 없음 ·
  // Authorization 없음). 우리가 지은 assertion 을 Nimbus 가 다시 파싱하지 못하는 일은 없어야 하지만, 그래도 Nimbus 의 예외가 §4 경계를
  // 넘지 않게 SDK 예외로 바꾸고 원인은 달지 않는다(그 메시지가 assertion 을 인용할 수 있다).
  private com.nimbusds.oauth2.sdk.auth.ClientAuthentication privateKeyJwt(
      io.github.xzawed.keycloak.core.ClientAuthentication method) {
    String assertion = method.newClientAssertion(config.getClientId(), metadata.getIssuer());
    try {
      return new PrivateKeyJWT(com.nimbusds.jwt.SignedJWT.parse(assertion));
    } catch (java.text.ParseException | RuntimeException e) {
      throw new KeycloakAuthException("private_key_jwt client assertion could not be signed", null, null);
    }
  }

  static TokenSet toTokenSet(Tokens tokens, long issuedAtEpoch) {
    var at = tokens.getAccessToken();
    Instant exp = Instant.ofEpochSecond(issuedAtEpoch + at.getLifetime());
    String refresh = tokens.getRefreshToken() == null ? null : tokens.getRefreshToken().getValue();
    // authorization_code · refresh 그랜트는 OIDCTokens(=id_token 포함 가능)를 돌려준다 — id_token을 실어
    // nonce 재생 방지 · 로그아웃 힌트에 쓴다. client-credentials 는 플레인 Tokens라 null.
    String idToken = tokens instanceof com.nimbusds.openid.connect.sdk.token.OIDCTokens oidc
        ? oidc.getIDTokenString() : null;
    return new TokenSet(
        at.getValue(), refresh, idToken, "Bearer",
        at.getScope() == null ? null : at.getScope().toString(), exp);
  }
}
