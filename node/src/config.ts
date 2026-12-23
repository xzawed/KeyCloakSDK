import { privateKeyJwtOf, type ConfiguredPrivateKeyJwt } from './client-assertion.js'
import { KeycloakConfigError } from './errors.js'
import { mask } from './masking.js'
import { requireSupportedSignatureAlgorithms } from './jwt.js'

const INSPECT = Symbol.for('nodejs.util.inspect.custom')

/**
 * TLS trust anchors and client identity (mTLS) for every HTTPS request the SDK sends — grants, introspection, logout,
 * the JWKS fetch, the admin facade, the admin-client of `raw()` and the admin token grant. Values are PEM contents
 * (the Node `tls` idiom), not paths. Certificate and hostname verification stay on; there is no "insecure" option.
 *
 * Not covered: a validator built on its own with `JwtValidator.forJwksUri` (no owning client) fetches through the
 * global dispatcher, and replacing `raw()`'s `requestOptions` with `setConfig` drops the SDK's pool.
 */
export interface KeycloakTlsConfig {
  /**
   * Trusted CA certificates (PEM). When given they **replace** the default trust anchors — only these CAs are
   * trusted. Unset keeps Node's default trust.
   */
  readonly ca?: string | Buffer | ReadonlyArray<string | Buffer>
  /** Client certificate chain (PEM). Must be given together with {@link key}. */
  readonly cert?: string | Buffer
  /** Private key of {@link cert} (PEM). Must be given together with {@link cert}. Masked in `JSON.stringify` and `util.inspect`. */
  readonly key?: string | Buffer
}

/**
 * How the client authenticates to the token, introspection and logout endpoints when it holds no client secret.
 *
 * `{ method: 'tls_client_auth' }` (RFC 8705 §2) — a confidential client authenticated by its TLS client certificate
 * (Keycloak's "X509 Certificate" client authenticator). Requests carry `client_id` as a form field and no
 * `client_secret`, and `KeycloakClient.admin()` no longer requires a secret. `clientSecret` must not be set with it.
 * The certificate comes from {@link KeycloakTlsConfig} `cert` / `key`, or from whatever terminates TLS in front of the
 * SDK (a mesh or proxy) — the SDK does not require `tls` to be set.
 *
 * `{ method: 'private_key_jwt', privateKeyPem, algorithm?, keyId? }` (RFC 7523 §2.2, OIDC Core §9) — a confidential
 * client authenticated by a JWT it signs with its private key (Keycloak's "Signed JWT" client authenticator). Every
 * request that identifies the client carries a fresh `client_assertion` (and `client_assertion_type`) instead of a
 * secret; `KeycloakClient.admin()` no longer requires a secret. `privateKeyPem` is an unencrypted PKCS#8 PEM
 * (`-----BEGIN PRIVATE KEY-----`); `algorithm` is one of RS256 (default), RS384, RS512, PS256, PS384, PS512, ES256,
 * ES384 and must match the key (RSA of at least 2048 bits, or the EC curve of the algorithm); `keyId`, when set,
 * becomes the assertion's `kid` header. `defineConfig` parses the key once and keeps only the parsed key, not the PEM.
 *
 * A union on `method`, so further methods can be added later.
 */
export type ClientAuthentication =
  | { readonly method: 'tls_client_auth' }
  | {
      readonly method: 'private_key_jwt'
      readonly privateKeyPem: string
      readonly algorithm?: string
      readonly keyId?: string
    }

/**
 * {@link ClientAuthentication} as a validated configuration holds it — for `private_key_jwt` the PEM is gone (the
 * parsed key is kept out of reach of any dump) and `algorithm` is filled in.
 */
export type ConfiguredClientAuthentication =
  { readonly method: 'tls_client_auth' } | ConfiguredPrivateKeyJwt

/** Immutable configuration. Created only through `defineConfig`. */
export interface KeycloakConfig {
  readonly serverUrl: string
  readonly realm: string
  readonly clientId: string
  readonly clientSecret?: string
  /**
   * Client authentication without a secret ({@link ClientAuthentication}). Unset is the default: a client secret when
   * one is configured, otherwise a public client (`client_id` only, and no `admin()`).
   */
  readonly clientAuthentication?: ConfiguredClientAuthentication
  readonly scopes: readonly string[]
  /**
   * Bound on the connect phase of every request the SDK sends — the TCP connect and, for `https://`, the TLS
   * handshake (default 10,000). Each `AuthClient` and `AdminClient` owns a connection pool built with it (grants,
   * introspection, logout, the JWKS fetch, the admin facade and the admin-client of `raw()`), closed by its `close()`.
   * A connect that does not complete in time fails as a `KeycloakTransportError`. {@link readTimeoutMs} still bounds
   * the whole exchange, counted from send, so a value above it changes nothing.
   *
   * Both timeouts are in milliseconds; a fractional value is rounded up to a whole millisecond.
   */
  readonly connectTimeoutMs: number
  readonly readTimeoutMs: number
  readonly clockSkewSeconds: number
  /** Algorithm pin accepted when verifying JWT signatures (default ['RS256']). Configurable for ES256/PS256 realms. */
  readonly signatureAlgorithms: readonly string[]
  /**
   * Minimum interval (seconds, default 30) between JWKS refetches caused by an unresolved kid (key rotation) — the
   * DoS amplification bound. Even forged kids injected back to back cannot hit the IdP more often than this
   * interval. The SDK's JWKS fetch sets the window itself and stamps it **when a fetch is attempted**, so it is once
   * per window even during an IdP outage (jose's `cooldownDuration` is stamped only on success, so it is not used —
   * it is set to 0). 0 allows a refetch for every unresolved kid (not recommended).
   */
  readonly jwksMinRefetchSeconds: number
  /**
   * The value `validate()` looks for in the token's `aud`. When unset or exactly `""`, {@link clientId} is expected
   * (the existing behavior); a whitespace-only value is used literally. A stock realm does not put the client_id in a client-credentials token's `aud` (it only gets there
   * once an audience mapper is added), so when the API name is the aud, as for a resource server, set that value
   * here.
   */
  readonly expectedAudience?: string
  /**
   * The public URL browsers use, which Keycloak writes in the token `iss` (its hostname, or the realm's Frontend URL),
   * when it differs from {@link serverUrl} — the URL the SDK itself calls. When set, the expected issuer (access
   * tokens and id_tokens) and the authorization URL come from it; token, introspection, logout, JWKS and admin
   * requests still go to `serverUrl`. Only that one issuer is accepted. Unset or exactly `""` means `serverUrl`.
   * Validated and canonicalised like `serverUrl`.
   */
  readonly frontendUrl?: string
  /** TLS trust anchors and client identity (mTLS); unset keeps the default trust and sends no client certificate. */
  readonly tls?: KeycloakTlsConfig
}

/** Input to `defineConfig` (optional values are filled with defaults). */
export interface KeycloakConfigInput {
  serverUrl: string
  realm: string
  clientId: string
  clientSecret?: string
  scopes?: string[]
  connectTimeoutMs?: number
  readTimeoutMs?: number
  clockSkewSeconds?: number
  signatureAlgorithms?: string[]
  jwksMinRefetchSeconds?: number
  expectedAudience?: string
  /**
   * The public URL browsers use, which Keycloak writes in the token `iss` (its hostname, or the realm's Frontend URL),
   * when it differs from `serverUrl` — the URL the SDK itself calls. When set, the expected issuer (access tokens
   * and id_tokens) and the authorization URL come from it; token, introspection, logout, JWKS and admin requests
   * still go to `serverUrl`. Only that one issuer is accepted. Unset or exactly `""` means `serverUrl`. Validated and
   * canonicalised like `serverUrl` (same `KeycloakConfigError` rules, naming `frontendUrl`).
   */
  frontendUrl?: string
  /**
   * TLS trust anchors and client identity (mTLS), as PEM contents. `ca` replaces the default trust anchors;
   * `cert` and `key` must be given together (`KeycloakConfigError`: `tls.cert and tls.key must be given together`).
   */
  tls?: KeycloakTlsConfig
  /**
   * Client authentication without a secret — `{ method: 'tls_client_auth' }` authenticates the client by its TLS
   * certificate, `{ method: 'private_key_jwt', privateKeyPem, algorithm?, keyId? }` by a signed client assertion
   * ({@link ClientAuthentication}). Unset (or `null`) keeps the default. Setting it together with `clientSecret` is a
   * `KeycloakConfigError` (`clientSecret must not be set when client authentication is <method>`); so is a
   * `private_key_jwt` key that is not an unencrypted PKCS#8 PEM, does not match `algorithm`, or is an RSA key under
   * 2048 bits. No message quotes the key.
   */
  clientAuthentication?: ClientAuthentication
}

/**
 * 입력을 검증하고 기본값을 채워 불변 `KeycloakConfig`를 만든다. 필수값 누락 시 `KeycloakConfigError`.
 *
 * 보안: 반환 객체는 로깅/직렬화(`console.log`·`util.inspect`·`JSON.stringify`)에서 `clientSecret`을
 * 마스킹한다(Python `KeycloakConfig.__repr__`와 동형) — 실수로 시크릿을 로그에 흘리지 않게 한다.
 * 속성 접근(`config.clientSecret`)과 스프레드는 정상 동작하며, 마스킹 훅은 비열거(non-enumerable)다.
 */
// 후행 슬래시 제거. 정규식(`replace(/\/+$/, '')`)이 아니라 선형 스캔인 이유:
//  (1) `/+$`는 매칭 실패 위치마다 다시 시도하며 슬래시를 되짚어 입력 길이에 대해 초선형이 될 수
//      있다(SonarCloud typescript:S8786). `serverUrl`은 설정값이라 실위험은 낮지만 고칠 이유도 낮다.
//  (2) ⚠️ **동형성** — 같은 일을 하는 아홉 언어 중 go(`TrimRight`)·dotnet(`TrimEnd`)·php(`rtrim`)
//      ·rust(`trim_end_matches`)·kotlin(`trimEnd`) 다섯이 이미 선형 문자열 트림을 쓴다. 정규식을
//      쓰던 것은 java·node·ruby 셋뿐이었고, 그 셋을 나머지에 맞춘다.
// 동작은 정규식과 **동일**하다(후행 슬래시를 전부 제거, 내부 슬래시는 보존).
function stripTrailingSlashes(s: string): string {
  let end = s.length
  while (end > 0 && s[end - 1] === '/') end--
  return s.slice(0, end)
}

// ⚠️ 형식이 틀린 serverUrl 은 여기서 거부한다 — 상대 URL·공백이 든 URL 은 클라이언트 조립 중 `new URL()` 의
// TypeError 로 공개 API 에 샜다(실측 2026-09-25). JVM 짝·ruby·dotnet 과 같은 분류(KeycloakConfigError)다.
// 범위 밖 포트는 URL 파서가 거절하고, 밑줄 호스트(docker compose 서비스 이름)는 받는다. 메시지에는 사유만
// 싣는다 — TypeError 의 message 는 입력을 되울린다.
// 아홉 언어 공통 규칙(a)–(f). WHATWG 파서가 관대해서 따로 보는 것이 셋이다: 앞뒤 공백을 떼고 안쪽 TAB 을 지워
// 받으므로 (a) 는 **트림 전 원입력**에서 본다 · `http:foo` 를 `http://foo/` 로 읽지만 저장값은 "http:foo" 로 남아 issuer
// 문자열이 틀리므로 (b) 접두를 문자열로 본다 · 포트 0 을 받는다. (d) 빈 host 는 http(s) 특수 스킴에서 파서가 이미 거절한다.
// frontendUrl(등록부 public-internal-url-split-absent)도 같은 규칙 함수를 지난다 — 메시지의 필드 이름만 다르다.
type UrlField = 'serverUrl' | 'frontendUrl'

function urlErrorPrefix(field: UrlField): string {
  return `${field} must be an absolute http(s) URL: `
}

// 코드 단위 0x00–0x20 · 0x7F 가 하나라도 있으면 참(규칙 (a)).
function hasSpaceOrControl(s: string): boolean {
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i)
    if (c <= 0x20 || c === 0x7f) return true
  }
  return false
}

function requireAbsoluteHttpUrl(raw: string, value: string, field: UrlField): void {
  const prefix = urlErrorPrefix(field)
  if (hasSpaceOrControl(raw)) {
    throw new KeycloakConfigError(`${prefix}contains whitespace or control characters`)
  }
  let url: URL
  try {
    url = new URL(value)
  } catch {
    throw new KeycloakConfigError(`${prefix}unparseable`)
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') {
    throw new KeycloakConfigError(`${prefix}scheme must be http or https`)
  }
  if (!/^https?:\/\//i.test(value)) {
    throw new KeycloakConfigError(`${prefix}must start with http:// or https://`)
  }
  // 빈 포트(`host:`)는 1–65535 밖이다 — WHATWG 는 포트 없음으로 받지만 포트 0 과 같은 거부다.
  if (url.port === '0' || splitServerUrl(value).port === '') {
    throw new KeycloakConfigError(`${prefix}port out of range`)
  }
  if (value.includes('?') || value.includes('#')) {
    throw new KeycloakConfigError(`${prefix}query and fragment are not allowed`)
  }
  // userinfo 는 Keycloak 이 `iss` 에 쓰지 않는다 — 받으면 모든 토큰이 issuer 불일치다. 메시지에 입력을 싣지 않는다.
  if (splitServerUrl(value).authority.includes('@')) {
    throw new KeycloakConfigError(`${prefix}userinfo not allowed`)
  }
}

/**
 * 검사를 지난 serverUrl 을 문자열로 가른다 — 스킴(`://` 앞), authority(`://` 뒤 첫 `/` 전까지), 그 뒤 경로. host 는
 * authority 에서 포트를 뗀 것이고, 포트는 IPv6 리터럴이면 `]` 뒤, 아니면 마지막 `:` 뒤의 글자다(`undefined` = `:` 없음).
 */
function splitServerUrl(value: string): {
  scheme: string
  authority: string
  host: string
  port: string | undefined
  path: string
} {
  const sep = value.indexOf('://')
  const scheme = value.slice(0, sep)
  const afterScheme = value.slice(sep + 3)
  const slash = afterScheme.indexOf('/')
  const authority = slash === -1 ? afterScheme : afterScheme.slice(0, slash)
  const path = slash === -1 ? '' : afterScheme.slice(slash)
  const hostEnd = authority.startsWith('[')
    ? authority.indexOf(']') + 1
    : authority.lastIndexOf(':')
  if (hostEnd <= 0 || hostEnd >= authority.length || authority[hostEnd] !== ':') {
    return { scheme, authority, host: authority, port: undefined, path }
  }
  return {
    scheme,
    authority,
    host: authority.slice(0, hostEnd),
    port: authority.slice(hostEnd + 1),
    path,
  }
}

/**
 * 정규형 serverUrl(registry config-server-url-issuer-normalisation) — Keycloak 이 `iss` 에 쓰는 꼴이다: 스킴 소문자,
 * host 는 그대로(Keycloak 은 host 대소문자를 지킨다), 포트는 앞 0 을 뗀 십진수이고 스킴 기본값(http 80 · https 443)이면
 * 지운다, 경로는 그대로. URL 라이브러리의 재직렬화를 쓰지 않는다 — WHATWG 는 host 를 소문자로 바꾸고 경로를 다시
 * 인코딩한다. 입력은 {@link requireAbsoluteHttpUrl} 를 지난 값이다(포트는 비지 않은 1–65535 의 숫자).
 */
function canonicalServerUrl(value: string): string {
  const { scheme, host, port, path } = splitServerUrl(value)
  const lower = scheme.toLowerCase()
  let portText = ''
  if (port !== undefined) {
    // 숫자만이 아닌 포트 글자(WHATWG 가 `\` 를 경로 구분자로 읽는 `host:80\x` 꼴)는 손대지 않는다.
    const n = /^\d+$/.test(port) ? String(Number(port)) : port
    const isDefault = (lower === 'http' && n === '80') || (lower === 'https' && n === '443')
    portText = isDefault ? '' : `:${n}`
  }
  return `${lower}://${host}${portText}${path}`
}

export function defineConfig(input: KeycloakConfigInput): KeycloakConfig {
  return buildConfig(input, true)
}

/**
 * Re-runs the `defineConfig` checks on a config the caller hands to the injected admin path
 * (`AdminClient.create`) and returns the normalised copy — a plain object typed as `KeycloakConfig` never went through
 * `defineConfig`. clientId is not required there: nothing on that path reads it (the injected token provider
 * authenticates), as on the go and .NET injected paths.
 *
 * @internal
 */
export function revalidateForAdmin(config: KeycloakConfig): KeycloakConfig {
  // 배열은 펼치지 않고 그대로 넘긴다 — buildConfig 가 모양을 보고 복사한다(펼치면 문자열 scopes 가 글자 배열로 통과한다).
  return buildConfig(config as unknown as KeycloakConfigInput, false)
}

/**
 * Re-runs the `defineConfig` checks on a config handed straight to `new AuthClient(cfg)` and returns the normalised
 * copy — the constructor is public, so a JS caller can pass a plain object that never went through `defineConfig`.
 * clientId is required, as in `defineConfig`. Idempotent: a `defineConfig` config comes back equal.
 *
 * @internal
 */
export function revalidate(config: KeycloakConfig): KeycloakConfig {
  // revalidateForAdmin 과 같다 — 배열을 펼치지 않고 넘겨 buildConfig 가 모양을 보고 얼린 복사본을 만든다.
  return buildConfig(config as unknown as KeycloakConfigInput, true)
}

/**
 * `scopes` · `signatureAlgorithms` 의 방어 복사 — 원소를 한 번씩 읽어 문자열만 담고 얼린다. 호출자가 나중에 원래 배열을
 * 바꿔도 설정은 그대로다(전에는 참조를 보관해 `defineConfig` 뒤에 넣은 `HS256` 이 알고리즘 검사를 지나쳤다). 아래 검사는
 * 모두 이 복사본에 한다. 메시지에는 키 이름만 싣는다 — 값을 되울리지 않는다.
 */
function frozenStringArray(value: unknown, key: string): readonly string[] {
  if (!Array.isArray(value)) {
    throw new KeycloakConfigError(`${key} must be an array of strings`)
  }
  const copy: string[] = []
  for (let i = 0; i < value.length; i++) {
    const element: unknown = value[i]
    if (typeof element !== 'string') {
      throw new KeycloakConfigError(`${key} must be an array of strings`)
    }
    copy.push(element)
  }
  return Object.freeze(copy)
}

/**
 * frontendUrl 의 정규형 — 없음(undefined · null)과 정확히 "" 는 미지정(`undefined` — serverUrl 과 같다)이다. 그 밖의 값은
 * serverUrl 과 같은 규칙 함수 · 같은 정규형을 지난다(공백만인 값은 미지정이 아니라 거부다). 문자열이 아닌 값은 serverUrl 의
 * 「must be a string」 과 같은 꼴로 거부한다 — 값을 되울리지 않는다.
 */
function frontendUrlOf(value: unknown): string | undefined {
  if (value === undefined || value === null || value === '') return undefined
  if (typeof value !== 'string') {
    throw new KeycloakConfigError('frontendUrl must be a string')
  }
  const stripped = stripTrailingSlashes(value)
  requireAbsoluteHttpUrl(value, stripped, 'frontendUrl')
  return canonicalServerUrl(stripped)
}

const isPem = (v: unknown): v is string | Buffer => typeof v === 'string' || Buffer.isBuffer(v)

/**
 * tls 의 방어 복사(등록부 http-tls-client-injection-absent) — 없음(undefined · null)은 미지정이다. 주어진 필드만 담아 얼린다
 * (`ConnectPool` 이 undici 에 주어진 키만 넘긴다). cert · key 는 둘 다 있거나 둘 다 없어야 한다. 메시지는 필드 이름만 싣는다
 * — PEM 내용(특히 키)을 되울리지 않는다.
 */
function tlsOf(value: unknown): KeycloakTlsConfig | undefined {
  if (value === undefined || value === null) return undefined
  if (typeof value !== 'object' || Array.isArray(value) || Buffer.isBuffer(value)) {
    throw new KeycloakConfigError('tls must be an object')
  }
  const { ca, cert, key } = value as Record<string, unknown>
  const out: {
    ca?: string | Buffer | ReadonlyArray<string | Buffer>
    cert?: string | Buffer
    key?: string | Buffer
  } = {}
  if (ca !== undefined && ca !== null) {
    if (Array.isArray(ca)) {
      const copy: Array<string | Buffer> = []
      for (const element of ca as unknown[]) {
        if (!isPem(element)) {
          throw new KeycloakConfigError('tls.ca must be a string, a Buffer or an array of them')
        }
        copy.push(element)
      }
      out.ca = Object.freeze(copy)
    } else if (isPem(ca)) {
      out.ca = ca
    } else {
      throw new KeycloakConfigError('tls.ca must be a string, a Buffer or an array of them')
    }
  }
  const hasCert = cert !== undefined && cert !== null
  const hasKey = key !== undefined && key !== null
  if (hasCert !== hasKey) {
    throw new KeycloakConfigError('tls.cert and tls.key must be given together')
  }
  if (hasCert) {
    if (!isPem(cert)) throw new KeycloakConfigError('tls.cert must be a string or a Buffer')
    if (!isPem(key)) throw new KeycloakConfigError('tls.key must be a string or a Buffer')
    out.cert = cert
    out.key = key
  }
  return Object.freeze(out)
}

/**
 * clientAuthentication 의 방어 복사(등록부 client-auth-secret-post-only) — 없음(undefined · null)은 기본 모드다. 아는 method 만
 * 받는다: tls_client_auth 는 그 키 하나만 담아 얼리고, private_key_jwt 는 `privateKeyJwtOf` 가 키를 한 번 파싱해 PEM 없는
 * 얼린 값을 만든다(재검증이면 그 값 그대로). 메시지는 필드 이름만 싣는다 — 값을 되울리지 않는다.
 */
function clientAuthenticationOf(value: unknown): ConfiguredClientAuthentication | undefined {
  if (value === undefined || value === null) return undefined
  if (typeof value !== 'object' || Array.isArray(value)) {
    throw new KeycloakConfigError('clientAuthentication must be an object')
  }
  const method = (value as Record<string, unknown>).method
  if (method === 'private_key_jwt') return privateKeyJwtOf(value as Record<string, unknown>)
  if (method !== 'tls_client_auth') {
    throw new KeycloakConfigError('clientAuthentication.method is not supported')
  }
  return Object.freeze({ method: 'tls_client_auth' })
}

/**
 * 필수 문자열 하나. JS 호출자는 타입을 지키지 않는다 — 문자열이 아닌 값은 `.trim` 의 TypeError 가 공개 API 로 새기 전에
 * 거부한다. 없음(undefined · null)과 빈·공백 문자열은 같은 「Missing」 이다.
 */
function requireNonBlank(key: string, value: unknown): void {
  if (value === undefined || value === null) {
    throw new KeycloakConfigError(`Missing required config: ${key}`)
  }
  if (typeof value !== 'string') {
    throw new KeycloakConfigError(`${key} must be a string`)
  }
  if (value.trim().length === 0) {
    throw new KeycloakConfigError(`Missing required config: ${key}`)
  }
}

// realm 이름의 판정 — 설정의 `realm` 과 `AdminClient.withOptions({ realm })` 이 같은 규칙 · 같은 문구다. realm 은 경로
// 조각이다 — 정확히 "." · ".." 는 URL 이 점 조각으로 접어 토큰 요청이 다른 경로로 갔다(realm ".." →
// `POST /protocol/openid-connect/token`). java · kotlin · go · python · php · .NET 과 같은 메시지로 거부한다.
export function requireRealm(realm: string): void {
  requireNonBlank('realm', realm)
  if (realm === '.' || realm === '..') {
    throw new KeycloakConfigError('realm cannot be "." or ".."')
  }
  // 짝 없는 서로게이트 — Keycloak 에 있을 수 없는 이름이고, TextEncoder 는 U+FFFD 로 바꿔 다른 realm 을 부른다.
  if (/\p{Surrogate}/u.test(realm)) {
    throw new KeycloakConfigError('realm has no valid UTF-8 encoding')
  }
}

function buildConfig(input: KeycloakConfigInput, requireClientId: boolean): KeycloakConfig {
  const required = requireClientId
    ? (['serverUrl', 'realm', 'clientId'] as const)
    : (['serverUrl', 'realm'] as const)
  for (const key of required) requireNonBlank(key, input[key])
  // 없음(undefined · null)은 기본값이다.
  const scopes = input.scopes == null ? undefined : frozenStringArray(input.scopes, 'scopes')
  const signatureAlgorithms =
    input.signatureAlgorithms == null
      ? undefined
      : frozenStringArray(input.signatureAlgorithms, 'signatureAlgorithms')
  requireRealm(input.realm)
  requireAbsoluteHttpUrl(input.serverUrl, stripTrailingSlashes(input.serverUrl), 'serverUrl')
  const frontendUrl = frontendUrlOf(input.frontendUrl)
  const tls = tlsOf(input.tls)
  // 비밀이 없음(undefined · null)은 저장도 undefined 다 — null 을 두면 logout 본문이 `client_secret=null` 을 실었다(B1).
  const clientSecret = input.clientSecret ?? undefined
  const clientAuthentication = clientAuthenticationOf(input.clientAuthentication)
  // tls_client_auth · private_key_jwt 는 비밀 없는 기밀 클라이언트다 — 비밀이 함께 있으면(빈 문자열도) 어느 쪽으로 인증할지
  // 모호하다. 방식 자체의 검사(위 clientAuthenticationOf)가 먼저다.
  if (clientAuthentication !== undefined && clientSecret !== undefined) {
    throw new KeycloakConfigError(
      `clientSecret must not be set when client authentication is ${clientAuthentication.method}`,
    )
  }
  if (signatureAlgorithms && signatureAlgorithms.length === 0) {
    // 빈 집합은 알고리즘 핀을 무력화한다(핀 없이는 alg 혼동 공격에 노출).
    throw new KeycloakConfigError('signatureAlgorithms must be non-empty')
  }
  // 검증기가 공개 JWK 로 검증하는 alg 만 — `rs256` · `none` · `HS256` · 오타는 여기서 거부한다(전에는 지나고 모든 토큰이
  // 거부됐다).
  requireSupportedSignatureAlgorithms(signatureAlgorithms ?? [])
  // ⚠️ 0 이하·NaN·Infinity·2^31 이상의 타임아웃은 여기서 거부한다 — 조용히 받으면 쓸 수 없는 클라이언트가
  // 된다(실측 2026-09-26: -1 은 logout 이 항상 실패(AbortSignal.timeout 범위 오류), 0 은 즉시 abort,
  // 2^31 이상은 Node 타이머가 TimeoutOverflowWarning 과 함께 1ms 로 바꿔 즉시 abort, cc·introspect 는 1 초로
  // 클램프). ruby·dotnet·JVM 과 같이 생성 시 KeycloakConfigError 다. connectTimeoutMs 는 undici Agent 의 연결
  // 타임아웃이 된다(`connect-pool.ts`).
  for (const key of ['connectTimeoutMs', 'readTimeoutMs'] as const) {
    const v = input[key]
    if (v !== undefined && !(Number.isFinite(v) && v > 0 && v <= 2_147_483_647)) {
      throw new KeycloakConfigError(`${key} must be > 0 and <= 2147483647`)
    }
  }
  // 음수·NaN·Infinity 는 의미가 없다 — 자매(go·ruby·dotnet·JVM)처럼 생성 시 거부한다. NaN 은 `< 0` 비교를
  // 통과하므로 유한성을 따로 본다.
  for (const key of ['clockSkewSeconds', 'jwksMinRefetchSeconds'] as const) {
    const v = input[key]
    if (v !== undefined && !(Number.isFinite(v) && v >= 0)) {
      throw new KeycloakConfigError(`${key} must be >= 0`)
    }
  }
  const config: KeycloakConfig = {
    // 정규형 — SDK 가 보내는 모든 요청(OIDC 엔드포인트 · JWKS · admin baseUrl)이 이 값에서 나온다. issuer 와 인가 URL 도
    // 이 값에서 나온다 — frontendUrl 이 설정되면 그 둘만 frontendUrl 에서 나온다(`oidcEndpoints`).
    serverUrl: canonicalServerUrl(stripTrailingSlashes(input.serverUrl)),
    realm: input.realm,
    clientId: input.clientId,
    clientSecret,
    clientAuthentication,
    scopes: scopes ?? Object.freeze([]),
    // 올림한 정수 밀리초 — `AbortSignal.timeout` 은 정수가 아닌 지연에 RangeError 를 던진다(logout · admin 파사드 ·
    // raw() · JWKS 가 이 값을 그대로 쓴다). 위 범위 검사는 원래 입력에 하고, 2147483647 이하의 올림은 범위 안이다.
    connectTimeoutMs: Math.ceil(input.connectTimeoutMs ?? 10_000),
    readTimeoutMs: Math.ceil(input.readTimeoutMs ?? 30_000),
    clockSkewSeconds: input.clockSkewSeconds ?? 30,
    signatureAlgorithms: signatureAlgorithms ?? Object.freeze(['RS256']),
    jwksMinRefetchSeconds: input.jwksMinRefetchSeconds ?? 30,
    // 정확히 "" 는 미지정과 같다(go · python 과 같이 clientId 를 기대한다). 공백만인 값은 리터럴 그대로다.
    expectedAudience: input.expectedAudience === '' ? undefined : input.expectedAudience,
    frontendUrl,
    tls,
  }
  const masked = (): Record<string, unknown> => ({
    ...config,
    clientSecret: config.clientSecret === undefined ? undefined : mask(config.clientSecret),
    // 개인 키는 clientSecret 과 같이 가린다. CA · 인증서는 공개 자료라 그대로 둔다.
    tls: config.tls?.key === undefined ? config.tls : { ...config.tls, key: mask() },
  })
  Object.defineProperties(config, {
    toJSON: { value: masked, enumerable: false },
    [INSPECT]: { value: masked, enumerable: false },
  })
  return config
}
