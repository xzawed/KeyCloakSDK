package io.github.xzawed.keycloak

import com.nimbusds.common.contenttype.ContentType
import com.nimbusds.oauth2.sdk.AuthorizationCode
import com.nimbusds.oauth2.sdk.AuthorizationCodeGrant
import com.nimbusds.oauth2.sdk.ClientCredentialsGrant
import com.nimbusds.oauth2.sdk.ErrorObject
import com.nimbusds.oauth2.sdk.ParseException
import com.nimbusds.oauth2.sdk.RefreshTokenGrant
import com.nimbusds.oauth2.sdk.ResponseType
import com.nimbusds.oauth2.sdk.Scope
import com.nimbusds.oauth2.sdk.TokenIntrospectionRequest
import com.nimbusds.oauth2.sdk.TokenRequest
import com.nimbusds.oauth2.sdk.TokenResponse
import com.nimbusds.oauth2.sdk.auth.ClientAuthentication
import com.nimbusds.oauth2.sdk.auth.ClientSecretBasic
import com.nimbusds.oauth2.sdk.auth.Secret
import com.nimbusds.oauth2.sdk.http.HTTPRequest
import com.nimbusds.oauth2.sdk.id.ClientID
import com.nimbusds.oauth2.sdk.id.State
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier
import com.nimbusds.oauth2.sdk.token.RefreshToken
import com.nimbusds.oauth2.sdk.token.Tokens
import com.nimbusds.oauth2.sdk.token.TypelessAccessToken
import com.nimbusds.oauth2.sdk.util.URLUtils
import com.nimbusds.openid.connect.sdk.AuthenticationRequest
import com.nimbusds.openid.connect.sdk.Nonce
import com.nimbusds.openid.connect.sdk.token.OIDCTokens
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.time.Instant

// auth.kt — AuthClient: Java SDK의 io.github.xzawed.keycloak.auth.AuthClient와 동형인 흐름(client-credentials·
// PKCE authorization-code·introspect·logout·refresh·validate)을 Nimbus oauth2-oidc-sdk 위에 코루틴으로
// 재구현한다. 모든 네트워크 메서드는 suspend + onIo(jwt.kt의 runInterruptible 래퍼 재사용)로 감싼다.
// 하위 Nimbus 타입은 공개 API에 노출하지 않는다 — OAuth 에러응답은 KeycloakAuthException, send()의
// IOException은 KeycloakTransportException으로 경계 변환한다(§4 계약). 네트워크 경계라 Kover 게이트에서
// 제외된다(build.gradle.kts) — 이 파일의 매핑/PKCE/경계변환 로직은 AuthClientTest가 WireMock으로 검증한다.
public class AuthClient internal constructor(
    private val config: KeycloakConfig,
    private val endpoints: OidcEndpoints,
    injectedValidator: JwtValidator?,
) : AutoCloseable {
    /** Production entry point — assembles endpoints from the realm's OIDC endpoint conventions (no network). */
    public constructor(config: KeycloakConfig) : this(config, OidcEndpoints.forRealm(config), null)

    // validate()가 쓰는 지연 생성 JwtValidator(aud = config.expectedAudience). exchangeCode()의 nonce 검증은
    // 여기서 audience 만 client id 로 바꾼 파생([JwtValidator.withAudience])을 써 JWKS 저장소를 공유한다.
    // Java AuthClient와 동형인 double-checked locking — forRealm()이 non-suspend(JWKS는 첫 validate 호출까지
    // 지연 조회)이므로 이 synchronized 블록 안에는 suspension point가 없다(§코루틴 래핑 핵심 계약 위반 아님).
    @Volatile
    private var jwtValidator: JwtValidator? = injectedValidator
    private val validatorLock = Any()

    // 응답 본문을 상한까지만 읽는 송신기(상태 없음) — 토큰(세 그랜트)·introspection·logout. 이름은 넘친 본문의 메시지에 실린다.
    // 토큰·introspection 은 strict(2xx 본문은 UTF-8 — `TokenResponseClassTest`), 본문을 쓰지 않는 logout 은 아니다.
    private val tokenSender = CappedResponseSender("token response", strict = true)
    private val introspectionSender = CappedResponseSender("introspection response", strict = true)
    private val logoutSender = CappedResponseSender("logout response")

    // 설정한 TLS 컨텍스트의 소켓 팩토리(미설정이면 null = 오늘의 기본값) — 쥐고 있어야 풀의 연결이 다시 쓰인다(BoundedTransport.socketFactory).
    private val tls: javax.net.ssl.SSLSocketFactory? = BoundedTransport.socketFactory(config.sslContext)

    // ⚠️ 클라이언트 인증 방식(tls_client_auth · private_key_jwt)별 판정은 이 파일에 두지 않는다 — clientAuthMethods.kt 의 도우미를 무조건
    // 부르기만 한다. 이 파일은 네트워크 경계라 실서버 통합 실행(시크릿 모드)만 재므로, 방식 전용 줄은 통합이 한 번도 실행하지 않는 줄이 된다.

    /**
     * Builds the start URL of a PKCE (S256) authorization-code flow (non-suspend, no network). Computing the S256
     * code_challenge is delegated to Nimbus `AuthenticationRequest.Builder.codeChallenge(CodeVerifier, S256)`
     * (isomorphic with Java `AuthClient` — no need to compute SHA-256 directly). The `scope` parameter is always `openid`
     * once, first, then the other configured scopes in order, the same as Java. A [redirectUri] that is not an absolute
     * URI (RFC 6749 §3.1.2) is refused with [KeycloakConfigException] before anything is built.
     */
    public fun createAuthorizationRequest(redirectUri: String): AuthorizationRequest = createAuthorizationRequest(redirectUri, emptyMap())

    /**
     * Builds the same URL with extra parameters on it — `login_hint`, `prompt`, `kc_idp_hint`, `ui_locales`, `acr_values`,
     * `max_age` and so on — next to the ones the SDK sets. A name is one or more of `A-Z a-z 0-9 . _ ~ -`; a value may be
     * empty and arrives exactly as given. After the redirect URI and before anything is generated, [extraParams] is checked
     * entry by entry: a malformed name, a name the SDK sets or that does not belong on this URL (`state`, `client_secret`,
     * `response_mode`, …), a name repeated ignoring case, and a value with no UTF-8 encoding are refused with
     * [KeycloakConfigException], whose message never quotes a value.
     */
    public fun createAuthorizationRequest(
        redirectUri: String,
        extraParams: Map<String, String>,
    ): AuthorizationRequest {
        val redirect = redirectUri(redirectUri)
        requireAbsoluteRedirectUri(redirect) // 상대 참조는 Nimbus build() 가 통과시킨다 — 검사만 한다(redirectUri.kt)
        // scope 는 늘 정확한 "openid" 를 담는다([authorizationScope]) — 그래서 언제나 OIDC 인가 요청이다. Java 자매와 동형.
        // ⚠️ 파싱을 통과한 URI 도 Nimbus 가 build() 에서 다시 검사한다 — fragment(RFC 6749 §3.1.2)·금지
        // scheme(javascript·data 등)·금지 쿼리 파라미터(code·state 등)를 IllegalStateException 으로 거부한다.
        // build() 를 try 로 감싸 [redirectUri] 와 같은 분류로 바꾼다. Nimbus 사유(`message`)만
        // 싣고 입력 URI 전체는 되울리지 않는다.
        val request =
            AuthenticationRequest
                .Builder(ResponseType(ResponseType.Value.CODE), authorizationScope(), ClientID(config.clientId), redirect)
                .endpointURI(URI(endpoints.authorization))
        try {
            request.build() // redirect_uri 만 판정한다 — 추가 매개변수보다, state · PKCE · nonce 를 만드는 것보다 먼저다
        } catch (e: IllegalStateException) {
            throw KeycloakConfigException("invalid redirect_uri: ${e.message}", e)
        }
        val extras = extraAuthorizationQuery(extraParams)
        val codeVerifier = CodeVerifier()
        val state = State()
        val nonce = Nonce()
        val built =
            request
                .state(state)
                .nonce(nonce)
                .codeChallenge(codeVerifier, CodeChallengeMethod.S256)
                .build()
        // ⚠️ Nimbus toURI() 는 URIUtils.stripQueryString 이 디코드된 getPath() 로 경로를 다시 지어 realm 조각을 풀었다 —
        // `a%2Fb` → `a/b` · `%C3%A9` → 날것 é(실측, RealmIssuerSegmentTest). 쿼리만 Nimbus 것을 쓰고 경로는 엔드포인트 그대로다.
        val url = "${endpoints.authorization}?${built.toURI().rawQuery}$extras"
        return AuthorizationRequest(url, codeVerifier.value, state.value, nonce.value)
    }

    /**
     * Issues a service-account token with the `client_credentials` grant. `config.scopes` is passed explicitly
     * (appendix §auth exactConfig). Needs a confidential client — a `clientSecret`,
     * [io.github.xzawed.keycloak.ClientAuthentication.TlsClientAuth] or
     * [io.github.xzawed.keycloak.ClientAuthentication.PrivateKeyJwt] — otherwise [KeycloakConfigException] before any request.
     */
    public suspend fun clientCredentialsToken(): TokenSet {
        val issuedAt = Instant.now().epochSecond
        val req = buildClientCredentialsRequest()
        val failed = "Client credentials failed"
        return mapTokenResponse(authSend(req, failed), issuedAt, failed, sentSecrets(req))
    }

    /**
     * Exchanges an authorization code + PKCE verifier for tokens (`authorization_code` grant). A confidential client
     * (clientSecret set) uses ClientSecretBasic; a public client puts only client_id in the body (isomorphic with Java).
     *
     * When the `nonce` returned by `createAuthorizationRequest` is passed as [expectedNonce], the response id_token
     * gets the hardened validation against the realm JWKS — signature, iss, aud and exp (reusing §jwt) — and then its
     * nonce claim is compared as well. This blocks at the source the HIGH defect the Node SDK went through (without
     * threading the nonce, the id_token passes effectively unvalidated).
     * The id_token's `aud` is checked against `clientId`, per OIDC Core §3.1.3.7 — `expectedAudience` is only for
     * [validate]'s access tokens, so overriding it does not apply to this exchange. Its payload `typ` must be exactly "ID"
     * (Keycloak's id_token carries it), and then its `azp` must be present when `aud` has more than one value and, when
     * present, must equal `clientId` (§3.1.3.7 steps 4–5) — the check is [validateIdToken], public for an id_token obtained
     * some other way. A failed id_token check is reported as "invalid id_token".
     * Omitting `expectedNonce` (a custom flow without a nonce) skips id_token validation.
     */
    public suspend fun exchangeCode(
        code: String,
        codeVerifier: String,
        redirectUri: String,
        expectedNonce: String? = null,
    ): TokenSet {
        val issuedAt = Instant.now().epochSecond
        // oidc=true: id_token을 담아 오는 그랜트(코드 교환 · refresh)라 OIDC 인지 파서로 파싱해야 id_token이 보존된다
        // (플레인 TokenResponse.parse는 Tokens만 만들고 OIDCTokens/id_token을 인지하지 못한다).
        val req = buildExchangeCodeRequest(code, codeVerifier, redirectUri)
        val failed = "Authorization code exchange failed"
        val tokenSet =
            mapTokenResponse(
                authSend(req, failed, oidc = true),
                issuedAt,
                failed,
                sentSecrets(req, code, codeVerifier),
            )
        if (expectedNonce != null) {
            requireValidNonce(tokenSet.idToken, expectedNonce)
        }
        return tokenSet
    }

    /** Renews the access token with the `refresh_token` grant. */
    public suspend fun refresh(refreshToken: String): TokenSet {
        val issuedAt = Instant.now().epochSecond
        val req = buildRefreshRequest(refreshToken)
        val failed = "Token refresh failed"
        // oidc=true — Keycloak 은 openid 세션의 refresh 에 새 id_token 을 준다(플레인 파서는 그것을 버렸다 · AuthClientTest)
        return mapTokenResponse(authSend(req, failed, oidc = true), issuedAt, failed, sentSecrets(req, refreshToken))
    }

    /** RFC 7662 token introspection. For an inactive token, claims other than active may be omitted. */
    public suspend fun introspect(token: String): IntrospectionResult {
        val req = buildIntrospectionRequest(token)
        val resp =
            try {
                onIo { introspectionResponse(introspectionSender.send(applyTimeouts(req))) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ResponseTooLargeException) {
                throw KeycloakTransportException("Introspection request failed: ${e.message}", e)
            } catch (e: ResponseNotUtf8Exception) {
                // 끝까지 왔으나 쓸 수 없는 응답 — 인증 오류다(등록부 token-response-class-divergent). 원인은 상수 메시지의 그 예외다.
                throw KeycloakAuthException("Malformed introspection response: ${e.message}", c = e)
            } catch (e: IOException) {
                throw KeycloakTransportException("Introspection request failed", e)
            } catch (e: ParseException) {
                throw KeycloakAuthException("Malformed introspection response", c = RedactedCause.of(e))
            }
        if (!resp.indicatesSuccess()) {
            // 한 줄로 둔다 — 이 분기는 통합 실행이 지나지 않아, 줄이 늘면 경계 커버리지 하한(bodies)이 준다.
            val (err, sent) = resp.toErrorResponse().errorObject to sentSecrets(req, token)
            throw KeycloakAuthException("Introspection failed: ${reason(err)}", OAuthErrorCode.carried(err.code, sent))
        }
        val success = resp.toSuccessResponse()
        return IntrospectionResult(success.isActive, success.username, success.clientID?.value)
    }

    /** Invalidates the session (back-channel logout — refresh_token revoke). */
    public suspend fun logout(refreshToken: String) {
        val resp =
            try {
                onIo { applyTimeouts(buildLogoutRequest(refreshToken)).send(logoutSender) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ResponseTooLargeException) {
                throw KeycloakTransportException("Logout request failed: ${e.message}", e)
            } catch (e: IOException) {
                throw KeycloakTransportException("Logout request failed", e)
            }
        // Keycloak 의 성공은 204 뿐이다 — 2xx 전부를 받으면 가로챈 200 로그인 페이지도 성공이었다(등록부 logout-2xx-html-false-success)
        if (resp.statusCode != java.net.HttpURLConnection.HTTP_NO_CONTENT) {
            throw KeycloakAuthException("Logout failed (HTTP ${resp.statusCode})")
        }
    }

    /**
     * Verifies the signature against the realm JWKS and enforces issuer/audience (= `expectedAudience`)/exp/nbf
     * (hardened [JwtValidator], reusing §jwt), and accepts only an access token: the payload `typ` must be `Bearer` or
     * `DPoP`, ignoring case — a token without `typ`, or of another kind (`ID`, `Refresh`, `Offline`, `Logout`,
     * `Serialized-ID`, …), is rejected.
     */
    public suspend fun validate(accessToken: String): ValidatedToken = ensureValidator().validate(accessToken)

    /**
     * Validates an id_token with exactly the checks [exchangeCode] runs on one before it compares the nonce: the signature
     * against the same realm key store [validate] uses (one JWKS cache and refetch window), the algorithm pin (an HS
     * algorithm is refused), the length cap, an exact `iss`, an `aud` that contains [KeycloakConfig.clientId] — not
     * [KeycloakConfig.expectedAudience], which applies to access tokens only — a required `exp` within the clock skew, a
     * payload `typ` of exactly `"ID"`, and then the `azp` rule (OIDC Core §3.1.3.7 steps 4–5: several audiences need an
     * `azp`, and an `azp` must be the client id). The nonce is not compared — that stays in [exchangeCode]; the returned
     * claims carry it. A failure throws [TokenValidationException], as [validate] does.
     */
    public suspend fun validateIdToken(idToken: String): ValidatedToken = ensureValidator().withAudience(config.clientId).validate(idToken)

    /**
     * Releases auth resources: closes the key source of the token validator this client created (or was given), when
     * that source is closeable. Validation keeps working after close — the key source's background refresh runs on one
     * process-wide pool of daemon threads that close does not shut down. The auth/JWKS transport has one connection pool
     * per process ([BoundedTransport] — like HttpURLConnection's keep-alive cache), so AuthClient owns no connection pool;
     * an idle connection is closed by the next call once its lifetime (5 seconds) has passed.
     */
    override fun close() {
        // 검증기를 만든 적 없으면 만들지 않는다. 키 원천(Nimbus JWKSetBasedJWKSource 는 Closeable)을 닫는다 — 공유 refresh-ahead
        // 실행기는 끄지 않는다(jwt.kt JwksRefresh · shutdownExecutorOnClose = false).
        (jwtValidator?.jwkSource() as? java.io.Closeable)?.close()
    }

    private fun ensureValidator(): JwtValidator {
        jwtValidator?.let { return it }
        synchronized(validatorLock) {
            jwtValidator?.let { return it }
            val created = JwtValidator.forRealm(endpoints, config, config.expectedAudience)
            jwtValidator = created
            return created
        }
    }

    // id_token의 nonce 클레임을 대조하기 전에 공개 [validateIdToken] 과 같은 검사(그 함수다 — 사본이 없다)로 realm JWKS 서명·iss·
    // aud(언제나 config.clientId — OIDC Core §2 · §3.1.3.7)·exp·typ "ID"·azp 까지 강화 검증한다.
    // ⚠️ 그 함수는 새 검증기를 만들지 않고 ensureValidator()의 것에서 audience 만 바꾼다 — 같은 JWKS 저장소(캐시·재조회
    // 창)를 공유해야 IdP 요청 상한이 그대로다(`IdTokenAudienceJwksTest`).
    private suspend fun requireValidNonce(
        idToken: String?,
        expectedNonce: String,
    ) {
        if (idToken == null) {
            throw KeycloakAuthException("Authorization code exchange failed: missing id_token for nonce validation")
        }
        val claims =
            try {
                validateIdToken(idToken)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TokenValidationException) {
                throw KeycloakAuthException("Authorization code exchange failed: invalid id_token", c = e)
            }
        if (claims.claims["nonce"] as? String != expectedNonce) {
            throw KeycloakAuthException("Authorization code exchange failed: unexpected nonce")
        }
    }

    // 토큰 엔드포인트 send() + 경계변환 공용 헬퍼(부록 §auth exactConfig의 clientCredentialsToken 인라인
    // 로직을 세 그랜트(client-credentials/refresh/exchangeCode)가 공유하도록 factoring). oidc=true일 때만
    // OIDCTokenResponseParser로 파싱해 id_token을 보존한다(exchangeCode 전용 — 나머지 그랜트는 id_token이
    // 없어도 플레인 파서로 충분하다).
    // ⚠️ 파서 오류는 [RedactedCause] 로만 단다 — 원본(과 그 아래 json-smart 오류)은 응답 본문을 인용한다.
    // ⚠️ 응답 본문은 [CappedResponseSender] 로 읽는다 — Nimbus 의 `send()` 는 본문을 끝까지 담는다(상한 없음, 실측 32 MiB 에
    // 230 MiB 할당). introspect·logout 도 같은 송신기다. 상한을 넘으면 그 레인의 전송 실패다(메시지가 상한을 말한다).
    private suspend fun authSend(
        req: HTTPRequest,
        failureMessage: String,
        oidc: Boolean = false,
    ): TokenResponse =
        try {
            onIo {
                val httpResponse = tokenSender.send(applyTimeouts(req))
                // 오류 응답은 Content-Type 과 무관하게 본문이 가르고, 그 밖의 200 은 application/json 만 읽는다(tokenResponses.kt)
                tokenResponse(httpResponse, oidc, failureMessage)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ResponseTooLargeException) {
            throw KeycloakTransportException("Auth request failed: ${e.message}", e)
        } catch (e: ResponseNotUtf8Exception) {
            // 끝까지 왔으나 쓸 수 없는 응답 — 인증 오류다(등록부 token-response-class-divergent). 원인은 상수 메시지의 그 예외다.
            throw KeycloakAuthException("Malformed auth response: ${e.message}", c = e)
        } catch (e: IOException) {
            throw KeycloakTransportException("Auth request failed", e)
        } catch (e: ParseException) {
            throw KeycloakAuthException("Malformed auth response", c = RedactedCause.of(e))
        }

    private fun mapTokenResponse(
        resp: TokenResponse,
        issuedAt: Long,
        failureMessage: String,
        sent: List<String?>,
    ): TokenSet {
        if (!resp.indicatesSuccess()) {
            val err = resp.toErrorResponse().errorObject
            throw KeycloakAuthException("$failureMessage: ${reason(err)}", OAuthErrorCode.carried(err.code, sent))
        }
        return toTokenSet(resp.toSuccessResponse().tokens, issuedAt)
    }

    // 오류 응답의 사유 — 그 응답의 HTTP 상태(응답을 인용하지 않는다). error_description 은 IdP 가 쓴 산문이라 요청이 보낸 토큰을
    // 되울리거나 IdP 가 심은 토큰을 실을 수 있다 — 그래서 싣지 않는다. OAuth 코드는 `oauthError` 필드로 간다([OAuthErrorCode.carried]) —
    // 자매 일곱 SDK 와 같다. Java `AuthClient.reason` 동형.
    private fun reason(err: ErrorObject): String = "HTTP ${err.httpStatusCode}"

    // SDK 가 이 요청에 실어 보낸 비밀 — 클라이언트 시크릿, 그것을 담은 Basic 자격, 호출자의 grant 값. 오류 응답의 `error` 가
    // 이것과 겹치면 [OAuthErrorCode.carried] 가 그 코드를 싣지 않는다.
    private fun sentSecrets(
        req: HTTPRequest,
        vararg inputs: String,
    ): List<String?> =
        listOf(
            config.clientSecret?.let { String(it) },
            req.authorization?.substringAfter(' ', ""),
            sentClientAssertion(config, req),
        ) + inputs

    // Nimbus Tokens → SDK 소유 TokenSet 매핑(Java toTokenSet 동형). tokens가 OIDCTokens(=id_token 포함
    // 가능)이면 id_token도 실어 나른다 — 코드 교환은 nonce 검증에, refresh 는 소비자(로그아웃 힌트)에게.
    private fun toTokenSet(
        tokens: Tokens,
        issuedAtEpoch: Long,
    ): TokenSet {
        val at = tokens.accessToken
        // 서버가 준 수명이다 — 터무니없이 크면 「먼 미래」로 포화한다(예전에는 원시 DateTimeException, 더하기가 넘치면 과거로 감겼다).
        // 끝 값은 소비자가 Instant.toEpochMilli() 로 옮길 수 있는 마지막 초다. 0 이하는 받은 때 = 이미 만료. Java `expiry` 동형.
        val lifetime = at.lifetime.coerceIn(0, Long.MAX_VALUE / 1000 - issuedAtEpoch)
        val expiresAt = Instant.ofEpochSecond(issuedAtEpoch + lifetime)
        val refresh = tokens.refreshToken?.value
        val idToken = (tokens as? OIDCTokens)?.getIDToken()?.serialize()
        return TokenSet(at.value, refresh, idToken, "Bearer", at.scope?.toString(), expiresAt)
    }

    // Nimbus HTTPRequest에 KeycloakConfig 타임아웃을 적용한다(부록 §코루틴 래핑 핵심 계약 exactConfig).
    // ⚠️ `internal`인 이유: 네트워크 없는 하드닝 회귀 테스트가 이 헬퍼의 산출물을 직접 검사한다
    // (Java 자매 SDK의 package-private `applyTimeouts`와 같은 시임).
    internal fun applyTimeouts(req: HTTPRequest): HTTPRequest =
        req.apply {
            connectTimeout = config.connectTimeout.toMillis().toInt()
            readTimeout = config.readTimeout.toMillis().toInt()
            // SSRF 하드닝: back-channel 요청은 3xx를 따라가지 않는다. Nimbus 기본값은 **추종**이라
            // 명시하지 않으면 token/refresh/introspect/logout이 전부 예상 밖 리다이렉트를 따라간다.
            // 이 헬퍼가 모든 send() 호출부의 단일 병목이라 여기 한 줄이 그 전부를 덮는다.
            // ⚠️ 단순 SSRF보다 나쁜 실패 모드: logout이 302를 따라가 무관한 200을 받으면 **정상
            // 반환**한다 — 호출자는 세션이 폐기됐다고 믿지만 살아 있다(실측으로 확인된 동작).
            // Java·Rust·Ruby·Go·.NET과 동형. authorization-code의 redirect_uri와는 무관하다.
            followRedirects = false
            // 설정한 TLS(사설 CA 신뢰 · 클라이언트 인증서)도 이 병목 한 곳에서 모든 송신에 건다 — CappedResponseSender 가 요청의 팩토리를
            // 읽는다. 미설정이면 건드리지 않는다(오늘의 기본값 그대로). 이름 검증기는 바꾸지 않는다.
            tls?.let { sslSocketFactory = it }
        }

    // 기밀 클라이언트(clientSecret 설정됨)를 요구하는 흐름(client-credentials/introspect — 서버도 공개
    // 클라이언트에게 401/403 으로 거부한다)의 공용 클라이언트 인증. refresh/logout/code 교환은 시크릿이
    // 없으면 여기 오지 않는다. ⚠️ 타입은 KeycloakAuthException이 아니라 **KeycloakConfigException**이다 —
    // 이 실패는 IdP가 거절한 것이 아니라 요청이 IdP에 닿기도 전의 로컬 구성 오류이고, 같은 조건을
    // Java `AuthClient.clientAuth`/`AdminClient.requireClientSecret`·Python `KeycloakConfigError`·
    // Go `*ConfigError`가 모두 그렇게 분류한다(오류 분류 체계는 첫 배포에서 고정되므로 지금 맞춘다).
    // operation을 받는 이유도 동형성 — 어떤 흐름이 기밀 클라이언트를 요구하는지 메시지가 지목해야 한다.
    // 시크릿이 아닌 방식(tls_client_auth · private_key_jwt)이 설정됐으면 그 방식의 인증이다 — 판정은 [methodClientAuthentication]
    // (clientAuthMethods.kt)에 있고, 이 줄은 모든 방식이 지난다.
    private fun clientAuth(operation: String): ClientAuthentication {
        methodClientAuthentication(config, endpoints.issuer, tls)?.let { return it }
        val secret =
            config.clientSecret
                ?: throw KeycloakConfigException(
                    "Confidential client required: $operation needs a configured clientSecret." +
                        " Public/PKCE clients cannot use this operation — set clientSecret on KeycloakConfig," +
                        " or use createAuthorizationRequest()/exchangeCode() for the public client flow.",
                )
        return ClientSecretBasic(ClientID(config.clientId), Secret(String(secret)))
    }

    // 다섯 요청의 send() 이전 구성 — `internal` 인 이유: 운송 대조 시험(`TransportParityTest`)이 이 요청들을 Nimbus 의 `send()`
    // (HttpURLConnection)와 [CappedResponseSender] 에 나란히 보내 서버가 받은 바이트를 대조한다(Java 의 package-private 빌더와 같은 시임).
    internal fun buildClientCredentialsRequest(): HTTPRequest =
        TokenRequest
            .Builder(URI(endpoints.token), clientAuth("the client_credentials grant"), ClientCredentialsGrant())
            .scope(configuredScope())
            .build()
            .toHTTPRequest()

    internal fun buildExchangeCodeRequest(
        code: String,
        codeVerifier: String,
        redirectUri: String,
    ): HTTPRequest {
        val grant =
            AuthorizationCodeGrant(
                requestValue("Authorization code exchange", "code") { AuthorizationCode(code) },
                redirectUri(redirectUri),
                requestValue("Authorization code exchange", "code_verifier") { CodeVerifier(codeVerifier) },
            )
        val builder =
            if (authenticatesClient(config)) {
                TokenRequest.Builder(URI(endpoints.token), clientAuth("authorization code exchange"), grant)
            } else {
                TokenRequest.Builder(URI(endpoints.token), ClientID(config.clientId), grant)
            }
        return builder.build().toHTTPRequest()
    }

    internal fun buildIntrospectionRequest(token: String): HTTPRequest =
        TokenIntrospectionRequest(
            URI(endpoints.introspection),
            clientAuth("token introspection"),
            requestValue("Introspection", "token") { TypelessAccessToken(token) },
        ).toHTTPRequest()

    // refresh()의 send() 이전 요청 구성. ⚠️ 공개 클라이언트도 refresh 할 수 있다 — Keycloak 이
    // 허용한다(실측 2026-09-24, KC 26.6: 200). exchangeCode 와 같이 시크릿이 없으면 client_id 를
    // 본문에 싣는다(예전엔 clientAuth() 가 로컬에서 거부해 공개 클라이언트가 갱신을 못 했다).
    internal fun buildRefreshRequest(refreshToken: String): HTTPRequest {
        val grant = RefreshTokenGrant(requestValue("Token refresh", "refresh_token") { RefreshToken(refreshToken) })
        val tr =
            if (authenticatesClient(config)) {
                TokenRequest.Builder(URI(endpoints.token), clientAuth("token refresh"), grant).build()
            } else {
                TokenRequest.Builder(URI(endpoints.token), ClientID(config.clientId), grant).build()
            }
        return tr.toHTTPRequest()
    }

    // ⚠️ `Scope.isEmpty()` 는 **원소 수**를 센다 — 원소가 하나라도 있으면 그 값이 공백이든
    // 빈 문자열이든 폴백이 발동하지 않고, Nimbus 가 `IllegalArgumentException("The value must
    // not be null or empty string")` 을 던져 §4 경계를 넘어 공개 API 로 샌다. config 는 scope
    // 값을 검증하지 않으므로 도달 가능하다. 그래서 **생성 전에** 공백 원소를 거른다 — client_credentials 가 이것을
    // 지나고, 인가 요청은 같은 거름을 하는 [authorizationScope] 를 지난다(한때 인가 요청만 걸러 client_credentials 가 같은
    // 설정으로 샜다). Java 자매(`AuthClient.configuredScope`)도 같은 모양이다.
    private fun configuredScope(): Scope = Scope(*config.scopes.filter { it.isNotBlank() }.toTypedArray())

    // 인가 요청의 scope — 정확한 "openid" 를 맨 앞에 한 번, 이어서 설정값을 공백으로 나눈 토큰을 순서대로(빈 토큰과 "openid"
    // 는 뺀다). 아홉 언어가 같은 문자열을 낸다(Rust 는 openidconnect 가 openid 를 맨 앞에 붙인다). openid 가 없으면 Keycloak 이
    // id_token 을 주지 않아 nonce 를 넘긴 exchangeCode 가 늘 실패했다(AuthClientScopeFallbackTest 의 authUrlOpenidScope…).
    // ⚠️ Nimbus Scope 는 LinkedHashSet 이라 같은 토큰 둘은 하나로 준다 — 자매 일곱은 그대로 보낸다. 탭 같은 공백류만인 토큰도
    // 뺀다(Nimbus 가 IAE 로 거부 · RFC 6749 scope-token 밖) — 자매는 싣는다. 둘 다 Keycloak 이 집합으로 읽어 결과는 같다. Java 자매와 같은 모양.
    private fun authorizationScope(): Scope =
        Scope("openid").apply {
            config.scopes
                .flatMap { it.split(' ') }
                .filter { it.isNotBlank() && it != "openid" }
                .forEach { add(it) }
        }

    // ⚠️ Nimbus 값 타입(AuthorizationCode·CodeVerifier·RefreshToken·TypelessAccessToken)은 생성자에서 값을
    // 검사한다 — 빈·공백 문자열과 RFC 7636 §4.1 밖의 verifier(43–128 자, [A-Za-z0-9-._~])를
    // `IllegalArgumentException` 으로 거부하고, 그대로 두면 §4 경계를 넘어 공개 API 로 샌다(공백 scope 와
    // 같은 모양). 자매 일곱은 같은 값을 서버로 보내 400 → SDK 인증 오류를 받으므로(실측 2026-09-25),
    // 요청을 보내지 않은 채 같은 분류인 KeycloakAuthException 으로 바꾼다. Java 자매와 동형.
    private inline fun <T> requestValue(
        operation: String,
        param: String,
        build: () -> T,
    ): T =
        try {
            build()
        } catch (e: IllegalArgumentException) {
            throw KeycloakAuthException("$operation request error: invalid $param", c = e)
        }

    // 호출자 문자열을 URI 로 파싱한다 — `URISyntaxException` 이 §4 경계를 넘어 새지 않게 SDK 타입으로
    // 바꾼다. 분류는 Rust `redirect_url()` 과 같은 KeycloakConfigException 이다(잘못된 콜백 URL 은 IdP 가
    // 거절한 것이 아니라 앱 구성 오류다). 메시지에는 `reason` 만 싣는다 — `message` 는 입력을 되울린다.
    // Java 는 `URI` 를 받으므로 이 파싱이 호출자 쪽에 있다.
    private fun redirectUri(value: String): URI =
        try {
            URI(value)
        } catch (e: URISyntaxException) {
            throw KeycloakConfigException("invalid redirect_uri: ${e.reason}", e)
        }

    internal fun buildLogoutRequest(refreshToken: String): HTTPRequest {
        val req = HTTPRequest(HTTPRequest.Method.POST, URI(endpoints.logout))
        req.setEntityContentType(ContentType.APPLICATION_URLENCODED)
        val params = linkedMapOf<String, List<String>>()
        // 공개 클라이언트도 로그아웃할 수 있다(실측: 204, 이후 같은 토큰 "Session not active") —
        // 클라이언트 인증이 없으면 Basic · 단언 대신 client_id 를 본문에 싣는다.
        val auth = if (authenticatesClient(config)) clientAuth("logout") else null
        if (auth == null) params["client_id"] = listOf(config.clientId)
        params["refresh_token"] = listOf(refreshToken)
        req.setBody(URLUtils.serializeParameters(params))
        // 본문을 지은 뒤에 건다 — Basic 은 머리만, 단언(JWTAuthentication.applyTo)은 지은 본문에 두 필드를 더한다.
        auth?.applyTo(req)
        return req
    }
}
