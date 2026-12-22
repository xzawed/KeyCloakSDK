import { createHash, randomBytes } from 'node:crypto'
import * as oidc from 'openid-client'
import { abortedOr, deadlineSignal, withCallerSignal, type CallOptions } from './call-signal.js'
import { addClientAssertion, clientAuthArguments } from './client-assertion.js'
import { revalidate, type KeycloakConfig } from './config.js'
import { ConnectPool } from './connect-pool.js'
import { KeycloakAuthError, KeycloakTransportError } from './errors.js'
import { extraParameters, type AuthorizationRequestOptions } from './extra-params.js'
import { JwtValidator } from './jwt.js'
import { mask } from './masking.js'
import { oauthErrorOf } from './oauth-error-code.js'
import { oidcEndpoints, type OidcEndpoints } from './oidc-metadata.js'
import { redirectUrl } from './redirect-uri.js'
import {
  drainCapped,
  responseTooLarge,
  responseUnusable,
  tokenEndpointFetch,
} from './token-response-cap.js'
import { transportInChain } from './transport.js'
import {
  tokenSetFromResponse,
  type IntrospectionResult,
  type TokenSet,
  type ValidatedToken,
} from './tokens.js'

/**
 * The bundle of values needed to start a PKCE authorization-code flow.
 * The caller (session) keeps `codeVerifier` until it is passed to `exchangeCode` — the SDK is stateless.
 * `state`/`nonce` are random values that defend against CSRF/replay attacks; the caller must compare them in the
 * callback.
 */
export interface AuthorizationRequest {
  readonly url: string
  readonly codeVerifier: string
  readonly state: string
  readonly nonce: string
}

const AR_INSPECT = Symbol.for('nodejs.util.inspect.custom')

/**
 * `AuthorizationRequest`의 런타임 구현. **공개 타입은 위 인터페이스 그대로**이고(호출자가 만든
 * 객체 리터럴도 계속 그 타입을 만족한다) 이 클래스는 내보내지 않는다 — 바뀌는 것은 SDK가
 * 돌려주는 값이 마스킹 훅 셋을 갖는다는 점뿐이다.
 *
 * 평범한 객체 리터럴을 돌려주면 `console.log`(util.inspect)와 `JSON.stringify`가 PKCE
 * `codeVerifier`를 원문으로 찍는다. 그것은 코드 교환의 소유 증명 비밀이라, 코드를 훔친 공격자가
 * 로그에서 verifier를 얻으면 흐름을 완성한다. 같은 패키지의 `TokenSet`은 이미 세 경로를 막는다.
 * `url`/`state`/`nonce`는 그대로 둔다 — Rust의 Debug impl과 동형이다(거기서도 code_verifier만 가린다).
 */
class MaskedAuthorizationRequest implements AuthorizationRequest {
  constructor(
    readonly url: string,
    readonly codeVerifier: string,
    readonly state: string,
    readonly nonce: string,
  ) {}
  #masked(): string {
    return (
      `AuthorizationRequest { url: ${this.url}, state: ${this.state}, ` +
      `nonce: ${this.nonce}, codeVerifier: ${mask(this.codeVerifier)} }`
    )
  }
  toString(): string {
    return this.#masked()
  }
  toJSON(): Record<string, unknown> {
    return {
      url: this.url,
      state: this.state,
      nonce: this.nonce,
      codeVerifier: mask(this.codeVerifier),
    }
  }
  [AR_INSPECT](): string {
    return this.#masked()
  }
}

/**
 * openid-client 가 토큰 응답 id_token 의 헤더 alg 를 걸러 볼 목록(`id_token_signing_alg_values_supported`) — 설정한 서명
 * 알고리즘 핀이 **아니다.** alg 의 판정자는 SDK 검증기 하나다: 핀은 `#verifyIdToken`(`JwtValidator`)이 서명 · iss · aud ·
 * exp 와 함께 강제하고, openid-client v6 는 토큰 엔드포인트 id_token 의 서명을 보지 않는다. 이 목록을 핀으로 좁히면 핀 밖
 * alg(예: JWKS 밖 키의 HS256)를 라이브러리가 먼저 `invalid response encountered` 로 거부해 SDK 의 `invalid id_token` 이
 * 사라진다(PR #1431 통합 · `auth-id-token-signature.test.ts`). 값은 oauth4webapi 3 의 JWS 서명 alg(`supported()` — RS · PS
 * · ES 256–512, Ed25519, EdDSA, ML-DSA-44/65/87)에 Keycloak 이 광고하던 HS256/384/512 를 더한 것이고, `#config` 가 핀을 또
 * 더한다(핀의 어느 alg 도 라이브러리에서 막히지 않게). `none` 은 넣지 않는다 — Keycloak 도 광고하지 않았다.
 */
const ID_TOKEN_ALGS_PASSED_THROUGH: readonly string[] = [
  'RS256',
  'RS384',
  'RS512',
  'PS256',
  'PS384',
  'PS512',
  'ES256',
  'ES384',
  'ES512',
  'Ed25519',
  'EdDSA',
  'ML-DSA-44',
  'ML-DSA-65',
  'ML-DSA-87',
  'HS256',
  'HS384',
  'HS512',
]

/** openid-client 그랜트 함수의 토큰 응답 형태(snake_case). */
type GrantResponse = Awaited<ReturnType<typeof oidc.clientCredentialsGrant>>

function base64url(buffer: Buffer): string {
  return buffer.toString('base64url')
}

/**
 * 실패 메시지의 꼬리. 응답 본문이 상한을 넘었거나 끝까지 온 본문을 쓸 수 없으면(UTF-8 아님 · 짝 없는 서로게이트 · 풀 수
 * 없는 content-coding) 그렇게 말한다 — openid-client 는 fetch 가 던진 신호를 `ClientError('something went wrong')` 로
 * 감싸므로 그 겉 메시지는 거짓에 가깝다(`token-response-cap.ts`). 쓸 수 없다는 신호는 전송 계열이 아니라서 `failure` 가
 * auth 로 낸다.
 */
function reasonOf(e: unknown): string {
  return responseTooLarge(e)?.message ?? responseUnusable(e)?.message ?? (e as Error).message
}

/**
 * 그랜트·introspection·logout 실패의 계급 — 응답이 **끝까지 오지 않았으면**(네트워크 · 타임아웃 · 본문
 * 상한 초과) `KeycloakTransportError`, 끝까지 왔지만 쓸 수 없으면 `KeycloakAuthError`(등록부
 * `token-response-class-divergent` — 아홉 언어의 규칙, rust #951 · go #952). 문구는 계급과 무관하게 같다
 * (`test/unit/auth-incomplete-response.test.ts`).
 *
 * auth 계급은 IdP 오류 본문의 OAuth `error` 를 `oauthError` 로 싣는다 — `sent` 는 그 요청이 실은 비밀 전부다(되울린
 * 비밀은 싣지 않는다). 판정은 측정되는 `oauth-error-code.ts` 에 있고, 감싸기(원인 정화) 전의 원본 `e` 를 읽는다.
 */
function failure(
  message: string,
  e: unknown,
  sent: ReadonlyArray<unknown>,
): KeycloakAuthError | KeycloakTransportError {
  const reason = `${message}: ${reasonOf(e)}`
  return responseTooLarge(e) !== undefined || transportInChain(e)
    ? new KeycloakTransportError(reason, { cause: e })
    : new KeycloakAuthError(reason, { cause: e, oauthError: oauthErrorOf(e, sent) })
}

/**
 * Authentication (OIDC/OAuth2) facade. It wraps openid-client v6's functional API without exposing the underlying
 * types in the public API — every failure is converted to an SDK error at the boundary (§4 contract):
 * {@link KeycloakTransportError} when the response never fully arrived (a network failure, a timeout, a body over
 * the 1,048,576-byte cap), {@link KeycloakAuthError} when it arrived but is unusable.
 *
 * Being a network boundary, it is excluded from the coverage gate (vitest exclude); the mapping/PKCE/exception
 * conversion logic is verified by `auth.test.ts` with openid-client mocked, and the real calls by the integration
 * tests (Task 10).
 *
 * No discovery document is fetched: every endpoint — authorization, token, introspection, end-session, JWKS — is
 * the one assembled from the configuration ({@link oidcEndpoints}), as in the other eight languages, so a
 * document naming other endpoints changes nothing and a discovery outage fails no grant. With `frontendUrl` set,
 * the expected issuer and the authorization URL are built on it and every request still goes to `serverUrl`
 * ({@link KeycloakConfig.frontendUrl}). The openid-client
 * `Configuration` is built from those endpoints, without network, on the first token operation and kept. When
 * `serverUrl` is `http://` (local/test) `allowInsecureRequests` is applied; otherwise (`https://`) TLS is enforced
 * — keeping the secure default and relaxing only an explicit http setting.
 */
export class AuthClient {
  #configuration?: oidc.Configuration
  readonly #cfg: KeycloakConfig
  readonly #endpoints: OidcEndpoints
  // 이 클라이언트의 연결 풀 — 연결 단계를 `connectTimeoutMs` 로 묶는다. 그랜트 · introspection · logout · JWKS 가
  // 쓰고 `close` 가 닫는다.
  readonly #pool: ConnectPool
  readonly #validator: JwtValidator
  /** id_token 용 — `#validator` 에서 audience 만 clientId 로 바꿔 파생한다(키 소스 공유). */
  #idTokenValidator?: JwtValidator

  /** `validator` is for test injection (when omitted, a hardened validator is built on the realm JWKS). */
  constructor(cfg: KeycloakConfig, validator?: JwtValidator) {
    // 공개 생성자다 — defineConfig 를 거치지 않은 객체도 같은 검사 · 같은 KeycloakConfigError · 얼린 배열 복사본을 지난다
    // (등록부 node-authclient-direct-config-unchecked). defineConfig 가 만든 설정은 같은 값으로 돌아온다. 매개변수 이름은
    // 공개 .d.ts 의 서명이라 그대로 두고 다시 묶는다(api-extractor 기준선).
    cfg = revalidate(cfg)
    this.#cfg = cfg
    this.#endpoints = oidcEndpoints(cfg)
    this.#pool = new ConnectPool(cfg.connectTimeoutMs, cfg.tls)
    this.#validator =
      validator ??
      JwtValidator.forJwksUri(this.#endpoints.jwks, {
        issuer: this.#endpoints.issuer,
        // 액세스 토큰: expectedAudience가 설정되면 그 값을, 아니면 clientId를 기대한다(기존 동작).
        // id_token은 이 값을 쓰지 않는다 — `#validateIdToken`이 clientId로 파생한다.
        audience: cfg.expectedAudience ?? cfg.clientId,
        allowedAlgs: [...cfg.signatureAlgorithms],
        clockSkewSeconds: cfg.clockSkewSeconds,
        jwksMinRefetchSeconds: cfg.jwksMinRefetchSeconds,
        readTimeoutMs: cfg.readTimeoutMs,
        connectPool: this.#pool,
      })
  }

  /**
   * Builds the start URL of a PKCE (S256) authorization-code flow (synchronous, no network). The PKCE challenge is
   * computed directly with `node:crypto`, without relying on openid-client's async helpers (isomorphic with the
   * Python SDK). `redirectUri` must be a URL without a query or a fragment (a `KeycloakConfigError` otherwise); it is
   * sent normalized, as the same string `exchangeCode` sends for the same value. `scope` is always `openid` once, first,
   * then the configured scopes in order.
   */
  createAuthorizationRequest(redirectUri: string): AuthorizationRequest
  /**
   * As above, with `options.extraParams` added to the URL ({@link AuthorizationRequestOptions}) — `login_hint`, `prompt`,
   * `kc_idp_hint` and so on. The parameters the SDK sets cannot be given there (`KeycloakConfigError`).
   */
  createAuthorizationRequest(
    redirectUri: string,
    options?: AuthorizationRequestOptions,
  ): AuthorizationRequest
  createAuthorizationRequest(
    redirectUri: string,
    options?: AuthorizationRequestOptions,
  ): AuthorizationRequest {
    const redirect = redirectUrl(redirectUri)
    const extra = extraParameters(options)
    const codeVerifier = base64url(randomBytes(32))
    const codeChallenge = base64url(createHash('sha256').update(codeVerifier).digest())
    const state = base64url(randomBytes(16))
    const nonce = base64url(randomBytes(16))
    // openid 가 없으면 Keycloak 이 id_token 을 주지 않아 nonce 교환이 늘 실패한다 — 정확한 openid 를 맨 앞에 한 번, 이어서
    // 공백으로 나눈 토큰을 순서대로(빈 토큰·openid 제외). 아홉 언어가 같은 문자열을 낸다(Rust 는 openidconnect 가 맨 앞에 붙인다).
    const rest = this.#cfg.scopes
      .flatMap((s) => s.split(' '))
      .filter((t) => t !== '' && t !== 'openid')
    const scope = ['openid', ...rest].join(' ')
    const url = new URL(this.#endpoints.authorization)
    url.searchParams.set('response_type', 'code')
    url.searchParams.set('client_id', this.#cfg.clientId)
    url.searchParams.set('redirect_uri', redirect.href)
    url.searchParams.set('scope', scope)
    url.searchParams.set('state', state)
    url.searchParams.set('nonce', nonce)
    url.searchParams.set('code_challenge', codeChallenge)
    url.searchParams.set('code_challenge_method', 'S256')
    for (const [name, value] of extra) url.searchParams.set(name, value)
    return new MaskedAuthorizationRequest(url.href, codeVerifier, state, nonce)
  }

  /** Issues a service-account token with the `client_credentials` grant. The configured scopes are passed explicitly. */
  clientCredentialsToken(): Promise<TokenSet>
  /** As above, cancelled by `options.signal` ({@link CallOptions}). */
  clientCredentialsToken(options: CallOptions): Promise<TokenSet>
  async clientCredentialsToken(options?: CallOptions): Promise<TokenSet> {
    return this.#grant(
      () =>
        oidc.clientCredentialsGrant(
          this.#config(),
          this.#cfg.scopes.length > 0 ? { scope: this.#cfg.scopes.join(' ') } : undefined,
        ),
      'Client credentials grant failed',
      [this.#cfg.clientSecret],
      options?.signal,
    )
  }

  /**
   * Exchanges an authorization code + PKCE verifier for tokens (`authorization_code` grant).
   * openid-client extracts the code from the callback URL, so the code (+iss) is appended to `redirectUri` and
   * passed. `redirectUri` follows the rule of `createAuthorizationRequest` (a URL without a query or a fragment,
   * `KeycloakConfigError` otherwise, before any request) and goes out as the same normalized string.
   *
   * `createAuthorizationRequest` always puts a `nonce` in the authorization URL, so Keycloak returns that nonce
   * inside the id_token it issues. openid-client v6 verifies the id_token's nonce automatically and, when no
   * expected nonce is given, **rejects** it as "unexpected nonce" — so the `nonce` returned by
   * `createAuthorizationRequest` must be passed here (a defense against replay attacks and a requirement of the
   * normal flow). The argument is optional for custom flows started without a nonce.
   *
   * When a nonce is passed, the id_token is also verified with the hardened {@link JwtValidator} (signature ·
   * `signatureAlgorithms` pin · iss · aud · exp) — the same contract as the other eight languages. The id_token's
   * aud is checked against the **clientId**, not `expectedAudience` (OIDC Core §2·§3.1.3.7). A missing id_token is
   * rejected.
   */
  exchangeCode(
    code: string,
    redirectUri: string,
    codeVerifier: string,
    nonce?: string,
  ): Promise<TokenSet>
  /**
   * As above, cancelled by `options.signal` ({@link CallOptions}) — the request to the token endpoint only. The id_token
   * check after it is not cancelled: the JWKS fetch it may make runs to completion whatever the caller cancels.
   */
  exchangeCode(
    code: string,
    redirectUri: string,
    codeVerifier: string,
    nonce: string | undefined,
    options: CallOptions,
  ): Promise<TokenSet>
  async exchangeCode(
    code: string,
    redirectUri: string,
    codeVerifier: string,
    nonce?: string,
    options?: CallOptions,
  ): Promise<TokenSet> {
    const currentUrl = redirectUrl(redirectUri)
    currentUrl.searchParams.set('code', code)
    // ⚠️ RFC 9207 검증이 **아니다** — SDK 가 자기 issuer 를 넣는다. 조립한 메타데이터는
    // `authorization_response_iss_parameter_supported` 를 알리지 않으므로 oauth4webapi(`validateAuthResponse`)가 콜백의
    // `iss` 를 요구하지는 않지만, 넣은 값은 메타데이터의 issuer 와 같은 문자열이라 알리든 말든 통과한다 — 그래서 둔다.
    // exchangeCode 는 code 만 받아 인가 응답의 iss 가 없다(아홉 언어 다 그렇다). 이 대조는 늘 참이다 — 여러 발급자를 쓰는
    // 앱의 mix-up 방어는 호출자가 콜백의 iss 를 직접 대조해야 한다(등록부 authcode-flow-verification-defeated).
    // frontendUrl 이 설정되면 이 issuer 와 `#config` 메타데이터의 issuer 가 함께 frontend 쪽이다 — 둘은 같은 `#endpoints` 값이다.
    currentUrl.searchParams.set('iss', this.#endpoints.issuer)
    const checks: oidc.AuthorizationCodeGrantChecks = { pkceCodeVerifier: codeVerifier }
    if (nonce !== undefined) {
      checks.expectedNonce = nonce
    }
    const tokens = await this.#grant(
      () => oidc.authorizationCodeGrant(this.#config(), currentUrl, checks),
      'Authorization code exchange failed',
      [this.#cfg.clientSecret, code, codeVerifier],
      options?.signal,
    )
    if (nonce !== undefined) {
      await this.#verifyIdToken(tokens.idToken)
    }
    return tokens
  }

  /**
   * ⚠️ openid-client v6는 토큰 엔드포인트가 준 id_token의 **서명을 보지 않는다** — OIDC Core §3.1.3.7이
   * 그 경우 TLS로 갈음하는 것을 허용하고, JWS 검사는 `enableNonRepudiationChecks`를 켤 때만 돈다. alg도
   * 서버 메타데이터(`id_token_signing_alg_values_supported`, Keycloak은 HS256 포함)로만 거른다. 그래서
   * JWKS 밖 키(HS256)나 위조 RS256 id_token도 nonce만 맞으면 통과했다(통합·단위 실측). SDK 검증기에 태워
   * 서명·alg 핀·iss·aud·exp를 강제한다.
   *
   * id_token의 aud는 **clientId**로 검사한다(OIDC Core §2·§3.1.3.7) — `expectedAudience`는 액세스 토큰의
   * 리소스 서버 제한이다. 검사는 공개 `validateIdToken` 과 같은 `#validateIdToken` 하나다(둘로 나누지 않는다) — 거기서
   * 검증기를 `#validator`에서 audience만 바꿔 파생하므로 키 소스(JWKS 캐시·재조회 제한·백오프)는 하나다.
   * 파생은 id_token 검증기다 — `validate` 의 액세스 토큰 종류(Bearer · DPoP) 대신 id_token 의 종류(typ 이 정확히 "ID")와
   * azp 를 본다(aud 가 둘 이상이면 있어야 하고, 있으면 clientId). openid-client 는 aud 가 하나인 id_token 의 azp 도, typ 도
   * 보지 않는다.
   */
  async #verifyIdToken(idToken: string | undefined): Promise<void> {
    if (idToken === undefined) {
      throw new KeycloakAuthError(
        'Authorization code exchange failed: missing id_token for nonce validation',
      )
    }
    try {
      await this.#validateIdToken(idToken)
    } catch (e) {
      throw new KeycloakAuthError('Authorization code exchange failed: invalid id_token', {
        cause: e,
      })
    }
  }

  /** Renews the access token with the `refresh_token` grant. */
  refresh(refreshToken: string): Promise<TokenSet>
  /** As above, cancelled by `options.signal` ({@link CallOptions}). */
  refresh(refreshToken: string, options: CallOptions): Promise<TokenSet>
  async refresh(refreshToken: string, options?: CallOptions): Promise<TokenSet> {
    return this.#grant(
      () => oidc.refreshTokenGrant(this.#config(), refreshToken),
      'Token refresh failed',
      [this.#cfg.clientSecret, refreshToken],
      options?.signal,
    )
  }

  /** RFC 7662 token introspection. For an inactive token, claims other than `active` may be omitted. */
  introspect(token: string): Promise<IntrospectionResult>
  /** As above, cancelled by `options.signal` ({@link CallOptions}). */
  introspect(token: string, options: CallOptions): Promise<IntrospectionResult>
  async introspect(token: string, options?: CallOptions): Promise<IntrospectionResult> {
    const signal = options?.signal
    try {
      const response = await withCallerSignal(signal, () =>
        oidc.tokenIntrospection(this.#config(), token),
      )
      return {
        active: response.active === true,
        username: typeof response.username === 'string' ? response.username : undefined,
        clientId: typeof response.client_id === 'string' ? response.client_id : undefined,
        claims: response as Record<string, unknown>,
      }
    } catch (e) {
      throw abortedOr(signal, e, () =>
        failure('Token introspection failed', e, [this.#cfg.clientSecret, token]),
      )
    }
  }

  /**
   * Invalidates the session (back-channel logout — refresh_token revoke). POSTs the refresh_token, with client
   * authentication, to the Keycloak logout endpoint (as distinct from a front-channel redirect logout).
   *
   * Only HTTP 204, Keycloak's answer, is success. Any other status is a {@link KeycloakAuthError}
   * (`Logout failed (HTTP <status>)`) once its body has arrived — the body is read up to 1,048,576 bytes and dropped. An
   * answer that does not arrive in full (its body cut short, stalled past `readTimeoutMs` or over that cap) is a
   * {@link KeycloakTransportError}, like a network failure.
   */
  logout(refreshToken: string): Promise<void>
  /**
   * As above, cancelled by `options.signal` ({@link CallOptions}) — before the request, while it is in flight, or while
   * the body of an answer other than 204 is read.
   */
  logout(refreshToken: string, options: CallOptions): Promise<void>
  async logout(refreshToken: string, options?: CallOptions): Promise<void> {
    const signal = options?.signal
    const body = new URLSearchParams({
      client_id: this.#cfg.clientId,
      refresh_token: refreshToken,
    })
    if (this.#cfg.clientSecret !== undefined) {
      body.set('client_secret', this.#cfg.clientSecret)
    }
    let response: Response
    try {
      signal?.throwIfAborted()
      // 방식 판정은 단위 게이트가 재는 `client-assertion.ts` 에 있다 — 여기는 모든 방식이 지나는 한 줄이다.
      await addClientAssertion(
        body,
        this.#cfg.clientAuthentication,
        this.#cfg.clientId,
        this.#endpoints.issuer,
      )
      response = await globalThis.fetch(
        this.#endpoints.endSession,
        this.#pool.init({
          method: 'POST',
          headers: { 'content-type': 'application/x-www-form-urlencoded' },
          body,
          signal: deadlineSignal(this.#cfg.readTimeoutMs, signal),
          // SSRF 하드닝: back-channel 요청은 3xx를 따라가지 않는다. fetch 기본값은 'follow'이고
          // undici는 same-host 리다이렉트에서 자격증명을 재전송한다. 여기가 특히 위험한 이유는
          // 실패 모드다 — 302를 따라가 무관한 200을 받으면 `response.ok`가 참이라 **logout이 성공을
          // 반환**하고, 호출자는 세션이 폐기됐다고 믿지만 살아 있다(실측 확인).
          // ⚠️ 'error'가 아니라 'manual'을 쓴다: 'error'는 `TypeError: fetch failed`로 뭉개져
          // 네트워크 장애와 구분되지 않는다. 'manual'은 3xx를 그대로 표면화해 아래 상태 검사가
          // 정상적으로 실패로 처리한다 — Go의 `ErrUseLastResponse`와 같은 의미론이다.
          redirect: 'manual',
        }),
      )
    } catch (e) {
      throw abortedOr(signal, e, () =>
        failure('Logout request error', e, [this.#cfg.clientSecret, refreshToken]),
      )
    }
    // Keycloak 의 성공은 204 뿐이다 — `response.ok`(2xx 전부)는 가로챈 200 로그인 페이지도 성공으로 봤다
    // (등록부 logout-2xx-html-false-success, 2026-11-12 판정).
    if (response.status !== 204) {
      const message = `Logout failed (HTTP ${response.status})`
      // 판정은 상태가 하고 본문은 버리지만, 계급은 그 답이 끝까지 왔는가가 정한다 — 본문을 상한까지 읽는다. 끊김 · 기한
      // 초과 · 상한 초과는 `failure` 가 transport 로 낸다(등록부 logout-body-unread-class-divergent — 일곱 언어와 같다).
      try {
        await drainCapped(response.body)
      } catch (e) {
        throw abortedOr(signal, e, () =>
          failure(message, e, [this.#cfg.clientSecret, refreshToken]),
        )
      }
      throw new KeycloakAuthError(message)
    }
  }

  /** Verifies the signature against the realm JWKS and enforces issuer/audience/exp/nbf (hardened {@link JwtValidator}). */
  async validate(accessToken: string): Promise<ValidatedToken> {
    return this.#validator.validate(accessToken)
  }

  /**
   * Validates an id_token with exactly the check {@link AuthClient.exchangeCode} runs on the id_token before it
   * compares the nonce — both call the same function. The signature is verified against the realm JWKS through the
   * same key store {@link AuthClient.validate} uses (one cache, one refetch limit, one backoff), under the
   * `signatureAlgorithms` pin (an HS algorithm is refused even when allowed — a JWKS holds public keys only) and the
   * 256,000-byte length cap. `iss` must match exactly, `aud` must contain the configured **clientId** (not
   * `expectedAudience`, which restricts access tokens) and `exp` is required, checked with the clock skew. Then the
   * token kind: the payload `typ` claim must be exactly the string `"ID"` — a missing, non-string or other value is
   * refused. Last, the authorized party (OIDC Core §3.1.3.7 steps 4–5): with more than one `aud` an `azp` is
   * required, and an `azp` that is present (JSON null included) must be the clientId.
   *
   * The nonce is not compared — that stays in `exchangeCode`. A failed check is a `KeycloakTokenValidationError`, as
   * for `validate`.
   */
  async validateIdToken(idToken: string): Promise<ValidatedToken> {
    return this.#validateIdToken(idToken)
  }

  /**
   * id_token 검사의 한 길 — 공개 `validateIdToken` 과 교환(`#verifyIdToken`)이 함께 부른다. 검증기는 `#validator` 에서
   * audience 만 clientId 로 바꿔 파생한다(`withAudience` — 키 소스는 같은 객체, I/O 없음). 파생은 지연한다 — 주입된 검증기가
   * id_token 경로에 닿기 전에는 부르지 않는다. ⚠️ 판정 논리는 여기 두지 않는다 — 이 파일은 단위 커버리지 밖이라 여기 숨은
   * 분기는 두 게이트 어디에도 안 잡힌다. 종류 · azp 규칙은 측정되는 `jwt.ts` 에 있다.
   */
  #validateIdToken(idToken: string): Promise<ValidatedToken> {
    this.#idTokenValidator ??= this.#validator.withAudience(this.#cfg.clientId)
    return this.#idTokenValidator.validate(idToken)
  }

  /**
   * Releases auth resources: closes the connection pool this client owns (the one grants, introspection, logout and
   * the JWKS fetch of its own validator go through, bounded at connect by `connectTimeoutMs`). A grant, introspection
   * or logout made through this client afterwards fails with a {@link KeycloakTransportError}; a validation that
   * needs a JWKS fetch fails too. Calling it again does nothing more.
   */
  async close(): Promise<void> {
    await this.#pool.close()
  }

  /**
   * openid-client `Configuration` — 조립한 엔드포인트(`oidcEndpoints`)로 네트워크 없이 처음 한 번 짓고 둔다. discovery 문서는
   * 읽지 않는다(아홉 언어 계약 — `test/unit/discovery-document-never-fetched.test.ts`). 부르는 자리는 그랜트 · introspection
   * 의 `try` 안이다 — 생성자가 던지는 openid-client 오류(빈 clientId 등)도 `failure` 를 지나 SDK 오류가 된다.
   *
   * - `id_token_signing_alg_values_supported` 는 {@link ID_TOKEN_ALGS_PASSED_THROUGH} 에 설정한 핀을 더한 것이다 — 핀이
   *   아니다. alg 의 판정은 SDK 검증기 하나가 한다(그 상수의 주석).
   * - `timeout` 은 0 이다 — openid-client 6.9.1 은 falsy 면 자기 신호를 달지 않는다(`signal()` · build/index.js). read
   *   타임아웃은 아래 fetch 가 설정한 밀리초 그대로 건다({@link tokenEndpointFetch} — 초 단위 `timeout` 은 정수가 아닌
   *   밀리초를 `AbortSignal.timeout` 에 넘겨 던진다). 기본값(30 초)으로 두면 더 긴 설정을 30 초에 끊는다.
   * - `[oidc.customFetch]` 는 응답 본문 상한과 그 마감이다(`token-response-cap.ts`) — 세 그랜트 · introspection 이 전부 이
   *   한 자리를 지난다. ⚠️ jose 의 `customFetch` 심볼과 **다르다**(실측 `jose.customFetch === oidc.customFetch` → false) — 그것을
   *   쓰면 조용히 무시된다.
   */
  #config(): oidc.Configuration {
    if (this.#configuration !== undefined) {
      return this.#configuration
    }
    const ep = this.#endpoints
    const config = new oidc.Configuration(
      {
        issuer: ep.issuer,
        authorization_endpoint: ep.authorization,
        token_endpoint: ep.token,
        introspection_endpoint: ep.introspection,
        end_session_endpoint: ep.endSession,
        jwks_uri: ep.jwks,
        id_token_signing_alg_values_supported: [
          ...new Set([...ID_TOKEN_ALGS_PASSED_THROUGH, ...this.#cfg.signatureAlgorithms]),
        ],
      },
      this.#cfg.clientId,
      this.#cfg.clientSecret,
      // 클라이언트 인증 인자(미지정이면 없음 · tls_client_auth · private_key_jwt) — 판정은 `clientAuthArguments` 에 있다
      // (`tls-client-auth.test.ts` · `private-key-jwt.test.ts`).
      ...clientAuthArguments(
        this.#cfg.clientAuthentication,
        this.#cfg.clientId,
        this.#endpoints.issuer,
        oidc.TlsClientAuth,
      ),
    )
    config.timeout = 0
    config[oidc.customFetch] = tokenEndpointFetch(this.#cfg.readTimeoutMs, this.#pool)
    if (this.#cfg.serverUrl.startsWith('http://')) {
      oidc.allowInsecureRequests(config)
    }
    this.#configuration = config
    return config
  }

  /**
   * 그랜트 함수를 실행하고 응답을 TokenSet으로 매핑하며, 실패를 SDK 예외로 변환한다({@link failure} — `sent` 는 그 그랜트가
   * 실은 비밀 전부).
   */
  async #grant(
    fn: () => Promise<GrantResponse>,
    message: string,
    sent: ReadonlyArray<unknown>,
    signal: AbortSignal | undefined,
  ): Promise<TokenSet> {
    try {
      const response = await withCallerSignal(signal, fn)
      return tokenSetFromResponse(response as unknown as Record<string, unknown>)
    } catch (e) {
      throw abortedOr(signal, e, () => failure(message, e, sent))
    }
  }
}
