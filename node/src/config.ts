import { KeycloakConfigError } from './errors.js'
import { mask } from './masking.js'

const INSPECT = Symbol.for('nodejs.util.inspect.custom')

/** Immutable configuration. Created only through `defineConfig`. */
export interface KeycloakConfig {
  readonly serverUrl: string
  readonly realm: string
  readonly clientId: string
  readonly clientSecret?: string
  readonly scopes: readonly string[]
  /**
   * ⚠️ Node's fetch/undici stack (openid-client, admin-client) can express only a single total timeout per request
   * ({@link readTimeoutMs}), so it cannot enforce a separate "connect timeout" (that would take injecting a custom
   * undici dispatcher, which the underlying libraries do not expose). This field is kept for cross-language config
   * symmetry but is not wired separately into the fetch path (a documented limitation — unlike sync/blocking-HTTP
   * languages such as Java, Go and PHP). The effective timeout is readTimeoutMs.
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
   * The value `validate()` looks for in the token's `aud`. When unset, {@link clientId} is expected (the existing
   * behavior). A stock realm does not put the client_id in a client-credentials token's `aud` (it only gets there
   * once an audience mapper is added), so when the API name is the aud, as for a resource server, set that value
   * here.
   */
  readonly expectedAudience?: string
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
function requireAbsoluteHttpUrl(value: string): void {
  let url: URL
  try {
    url = new URL(value)
  } catch {
    throw new KeycloakConfigError('serverUrl must be an absolute http(s) URL: unparseable')
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') {
    throw new KeycloakConfigError(
      'serverUrl must be an absolute http(s) URL: scheme must be http or https',
    )
  }
}

export function defineConfig(input: KeycloakConfigInput): KeycloakConfig {
  for (const key of ['serverUrl', 'realm', 'clientId'] as const) {
    if (!input[key] || input[key].trim().length === 0) {
      throw new KeycloakConfigError(`Missing required config: ${key}`)
    }
  }
  // realm 은 경로 조각이다 — 정확히 "." · ".." 는 URL 이 점 조각으로 접어 토큰 요청이 다른 경로로 갔다(realm ".." →
  // `POST /protocol/openid-connect/token`). java · kotlin · go · python · php · .NET 과 같은 메시지로 설정 단계에서 거부한다.
  if (input.realm === '.' || input.realm === '..') {
    throw new KeycloakConfigError('realm cannot be "." or ".."')
  }
  requireAbsoluteHttpUrl(stripTrailingSlashes(input.serverUrl))
  if (input.signatureAlgorithms && input.signatureAlgorithms.length === 0) {
    // 빈 집합은 알고리즘 핀을 무력화한다(핀 없이는 alg 혼동 공격에 노출).
    throw new KeycloakConfigError('signatureAlgorithms must be non-empty')
  }
  // ⚠️ 0 이하·NaN·Infinity·2^31 이상의 타임아웃은 여기서 거부한다 — 조용히 받으면 쓸 수 없는 클라이언트가
  // 된다(실측 2026-09-26: -1 은 logout 이 항상 실패(AbortSignal.timeout 범위 오류), 0 은 즉시 abort,
  // 2^31 이상은 Node 타이머가 TimeoutOverflowWarning 과 함께 1ms 로 바꿔 즉시 abort, cc·introspect 는 1 초로
  // 클램프). ruby·dotnet·JVM 과 같이 생성 시 KeycloakConfigError 다. connectTimeoutMs 는 fetch 경로에
  // 배선되지 않지만(위 인터페이스 주석) 설정 대칭을 위해 같이 본다.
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
    serverUrl: stripTrailingSlashes(input.serverUrl),
    realm: input.realm,
    clientId: input.clientId,
    clientSecret: input.clientSecret,
    scopes: input.scopes ?? [],
    connectTimeoutMs: input.connectTimeoutMs ?? 10_000,
    readTimeoutMs: input.readTimeoutMs ?? 30_000,
    clockSkewSeconds: input.clockSkewSeconds ?? 30,
    signatureAlgorithms: input.signatureAlgorithms ?? ['RS256'],
    jwksMinRefetchSeconds: input.jwksMinRefetchSeconds ?? 30,
    expectedAudience: input.expectedAudience,
  }
  const masked = (): Record<string, unknown> => ({
    ...config,
    clientSecret: config.clientSecret === undefined ? undefined : mask(config.clientSecret),
  })
  Object.defineProperties(config, {
    toJSON: { value: masked, enumerable: false },
    [INSPECT]: { value: masked, enumerable: false },
  })
  return config
}
