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

    /**
     * Builds the start URL of a PKCE (S256) authorization-code flow (non-suspend, no network). Computing the S256
     * code_challenge is delegated to Nimbus `AuthenticationRequest.Builder.codeChallenge(CodeVerifier, S256)`
     * (isomorphic with Java `AuthClient` — no need to compute SHA-256 directly). When `config.scopes` is empty, it is
     * replaced with `openid`, the same as Java. A [redirectUri] that is not an absolute URI (RFC 6749 §3.1.2) is refused
     * with [KeycloakConfigException] before anything is built.
     */
    public fun createAuthorizationRequest(redirectUri: String): AuthorizationRequest {
        val redirect = redirectUri(redirectUri)
        requireAbsoluteRedirectUri(redirect) // 상대 참조는 Nimbus build() 가 통과시킨다 — 검사만 한다(redirectUri.kt)
        val codeVerifier = CodeVerifier()
        val state = State()
        val nonce = Nonce()
        var scope = configuredScope()
        if (scope.isEmpty()) {
            scope = Scope("openid")
        }
        // ⚠️ scope 에 정확한 "openid" 가 없으면 AuthenticationRequest.Builder 가
        // IllegalArgumentException 으로 샌다(실측). 자매 SDK 는 scope 를 그대로 통과시키므로, 그 경우는
        // 플레인 OAuth2 AuthorizationRequest 로 만든다.
        // ⚠️ 파싱을 통과한 URI 도 Nimbus 가 build() 에서 다시 검사한다 — fragment(RFC 6749 §3.1.2)·금지
        // scheme(javascript·data 등)·금지 쿼리 파라미터(code·state 등)를 IllegalStateException 으로 거부한다.
        // 두 경로의 build() 를 같은 try 로 감싸 [redirectUri] 와 같은 분류로 바꾼다. Nimbus 사유(`message`)만
        // 싣고 입력 URI 전체는 되울리지 않는다.
        val built =
            try {
                if (scope.contains("openid")) {
                    AuthenticationRequest
                        .Builder(ResponseType(ResponseType.Value.CODE), scope, ClientID(config.clientId), redirect)
                        .endpointURI(URI(endpoints.authorization))
                        .state(state)
                        .nonce(nonce)
                        .codeChallenge(codeVerifier, CodeChallengeMethod.S256)
                        .build()
                } else {
                    com.nimbusds.oauth2.sdk.AuthorizationRequest
                        .Builder(ResponseType(ResponseType.Value.CODE), ClientID(config.clientId))
                        .redirectionURI(redirect)
                        .scope(scope)
                        .state(state)
                        .codeChallenge(codeVerifier, CodeChallengeMethod.S256)
                        .customParameter("nonce", nonce.value)
                        .endpointURI(URI(endpoints.authorization))
                        .build()
                }
            } catch (e: IllegalStateException) {
                throw KeycloakConfigException("invalid redirect_uri: ${e.message}", e)
            }
        // ⚠️ Nimbus toURI() 는 URIUtils.stripQueryString 이 디코드된 getPath() 로 경로를 다시 지어 realm 조각을 풀었다 —
        // `a%2Fb` → `a/b` · `%C3%A9` → 날것 é(실측, RealmIssuerSegmentTest). 쿼리만 Nimbus 것을 쓰고 경로는 엔드포인트 그대로다.
        val url = "${endpoints.authorization}?${built.toURI().rawQuery}"
        return AuthorizationRequest(url, codeVerifier.value, state.value, nonce.value)
    }

    /**
     * Issues a service-account token with the `client_credentials` grant. `config.scopes` is passed explicitly
     * (appendix §auth exactConfig).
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
        // oidc=true: id_token을 실제로 담아 오는 유일한 그랜트라 OIDC 인지 파서로 파싱해야 id_token이 보존된다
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
        return mapTokenResponse(authSend(req, failed), issuedAt, failed, sentSecrets(req, refreshToken))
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
            throw KeycloakAuthException("Introspection failed: ${reason(err, sent)}", OAuthErrorCode.carried(err.code, sent))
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
     * Releases auth resources. The auth/JWKS transport has one connection pool per process ([BoundedTransport] — like
     * HttpURLConnection's keep-alive cache), so AuthClient owns no connection pool and this is a no-op, but it
     * implements `AutoCloseable` for symmetry with the [KeycloakClient] close protocol (isomorphic with Node
     * `AuthClient.close()`). An idle connection is closed by the next call once its lifetime (5 seconds) has passed.
     */
    override fun close() {
        // 의도적 no-op: 소유하는 커넥션 풀/자원이 없다(위 KDoc 참조). AutoCloseable만 대칭을 위해 구현.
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
            throw KeycloakAuthException("$failureMessage: ${reason(err, sent)}", OAuthErrorCode.carried(err.code, sent))
        }
        return toTokenSet(resp.toSuccessResponse().tokens, issuedAt)
    }

    // 오류 응답의 사유 — IdP 의 error_description([maskSent] 가 가린 것), 없거나 비었으면(공백뿐 포함) 그 응답의 HTTP 상태. Nimbus
    // `ErrorObject` 는 JSON 이 아닌 오류 본문(503·400 HTML)과 `error` 만 있는 본문에 설명을 두지 않아 메시지가 「… failed: null」 이었고,
    // 빈 설명은 「… failed: 」 였다(`TokenResponseClassTest`). 상태는 응답을 인용하지 않는다. Java `AuthClient.reason` 동형.
    private fun reason(
        err: ErrorObject,
        sent: List<String?>,
    ): String = maskSent(err.description, sent)?.takeUnless { it.isBlank() } ?: "HTTP ${err.httpStatusCode}"

    // SDK 가 이 요청에 실어 보낸 비밀 — 클라이언트 시크릿, 그것을 담은 Basic 자격, 호출자의 grant 값. 오류 응답의
    // error_description 이 이것을 되울리면 [maskSent] 가 가린다(사유 문구 자체는 남는다). ⚠️ 값이 전송에서 바뀐 꼴(폼 인코딩 —
    // 본문의 grant 값과 Basic 의 시크릿 · UTF-8 · Nimbus 의 §5.2 필터)은 [maskSent] 가 값마다 더한다 — 여기서 꼴을 따로 더하면
    // 빠지는 값이 생긴다(grant 값에만 폼 인코딩 꼴을 더하던 때 시크릿의 그 꼴이 샜다 — `AuthEchoedValueMaskingTest`,
    // `AuthMalformedResponseTest` e7·e8·f10).
    private fun sentSecrets(
        req: HTTPRequest,
        vararg inputs: String,
    ): List<String?> = listOf(config.clientSecret?.let { String(it) }, req.authorization?.substringAfter(' ', "")) + inputs

    // Nimbus Tokens → SDK 소유 TokenSet 매핑(Java toTokenSet 동형). tokens가 OIDCTokens(=id_token 포함
    // 가능)이면 id_token도 실어 나른다 — Java는 id_token을 아예 캡처하지 않지만, TokenSet.idToken 필드가
    // 이미 존재하므로(tokens.kt) exchangeCode의 nonce 검증을 위해 값을 채운다.
    private fun toTokenSet(
        tokens: Tokens,
        issuedAtEpoch: Long,
    ): TokenSet {
        val at = tokens.accessToken
        val expiresAt = Instant.ofEpochSecond(issuedAtEpoch + at.lifetime)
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
        }

    // 기밀 클라이언트(clientSecret 설정됨)를 요구하는 흐름(client-credentials/introspect — 서버도 공개
    // 클라이언트에게 401/403 으로 거부한다)의 공용 클라이언트 인증. refresh/logout/code 교환은 시크릿이
    // 없으면 여기 오지 않는다. ⚠️ 타입은 KeycloakAuthException이 아니라 **KeycloakConfigException**이다 —
    // 이 실패는 IdP가 거절한 것이 아니라 요청이 IdP에 닿기도 전의 로컬 구성 오류이고, 같은 조건을
    // Java `AuthClient.clientAuth`/`AdminClient.requireClientSecret`·Python `KeycloakConfigError`·
    // Go `*ConfigError`가 모두 그렇게 분류한다(오류 분류 체계는 첫 배포에서 고정되므로 지금 맞춘다).
    // operation을 받는 이유도 동형성 — 어떤 흐름이 기밀 클라이언트를 요구하는지 메시지가 지목해야 한다.
    private fun clientAuth(operation: String): ClientAuthentication {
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
            if (config.clientSecret != null) {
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
            if (config.clientSecret != null) {
                TokenRequest.Builder(URI(endpoints.token), clientAuth("token refresh"), grant).build()
            } else {
                TokenRequest.Builder(URI(endpoints.token), ClientID(config.clientId), grant).build()
            }
        return tr.toHTTPRequest()
    }

    // ⚠️ `Scope.isEmpty()` 는 **원소 수**를 센다 — 원소가 하나라도 있으면 그 값이 공백이든
    // 빈 문자열이든 폴백이 발동하지 않고, Nimbus 가 `IllegalArgumentException("The value must
    // not be null or empty string")` 을 던져 §4 경계를 넘어 공개 API 로 샌다. config 는 scope
    // 값을 검증하지 않으므로 도달 가능하다. 그래서 **생성 전에** 공백 원소를 거른다 — 인가 요청과
    // client_credentials 가 이 한 곳을 지난다(한때 인가 요청만 걸러 client_credentials 가 같은 설정으로
    // 샜다). Java 자매(`AuthClient.configuredScope`)도 같은 모양이다.
    private fun configuredScope(): Scope = Scope(*config.scopes.filter { it.isNotBlank() }.toTypedArray())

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
        // 시크릿이 없으면 Basic 대신 client_id 를 본문에 싣는다.
        if (config.clientSecret != null) {
            clientAuth("logout").applyTo(req)
        } else {
            params["client_id"] = listOf(config.clientId)
        }
        params["refresh_token"] = listOf(refreshToken)
        req.setBody(URLUtils.serializeParameters(params))
        return req
    }
}
