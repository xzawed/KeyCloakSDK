import {
  errors as joseErrors,
  decodeProtectedHeader,
  jwtVerify,
  createRemoteJWKSet,
  customFetch,
  type FetchImplementation,
  type JWTPayload,
  type JWTVerifyGetKey,
  type RemoteJWKSet,
} from 'jose'
import type { ConnectPool } from './connect-pool.js'
import {
  KeycloakConfigError,
  KeycloakTokenValidationError,
  KeycloakTransportError,
} from './errors.js'
import type { ValidatedToken } from './tokens.js'
import { identified } from './user-agent.js'

/**
 * 이 검증기가 공개 JWK 로 실제 검증하는 JWS `alg` — 설정(`defineConfig`)과 공개 생성 경로(`JwtValidator.forJwksUri`)가 이
 * 목록 하나로 이름을 거른다. jose 는 자기 alg 표(`lib/jws_algorithms.js` 의 `JWS`)를 공개하지 않아 여기 한 번 적는다: 그
 * 표에서 대칭 HS256/384/512 를 빼고(JWKS 는 공개 문서라 HMAC 비밀이 될 수 없다 — 검증기도 거부한다), 엔진 하한(Node 22)에서
 * 검증하지 못하는 ML-DSA-44/65/87 을 뺀 것이다(실측 Node 22.18: WebCrypto `NotSupportedError`). `none` 은 표에 없다.
 * 대소문자는 정확히 — jose 의 표가 그렇다. 시험: `test/unit/unsupported-signature-algorithm.test.ts`(각 alg 로 서명한 실제
 * 토큰이 검증기를 지난다).
 *
 * @internal
 */
export const SIGNATURE_ALGORITHMS: readonly string[] = [
  'RS256',
  'RS384',
  'RS512',
  'PS256',
  'PS384',
  'PS512',
  'ES256',
  'ES384',
  'ES512',
  'EdDSA',
  'Ed25519',
]

/**
 * 설정한 알고리즘 이름 중 처음으로 {@link SIGNATURE_ALGORITHMS} 밖인 것을 `KeycloakConfigError` 로 거부한다 — 그대로 두면
 * 설정은 지나고 그 뒤 모든 토큰이 alg 핀에서 거부됐다(rust `jwt.rs` 와 같은 문구).
 *
 * @internal
 */
export function requireSupportedSignatureAlgorithms(names: readonly string[]): void {
  for (const name of names) {
    if (!SIGNATURE_ALGORITHMS.includes(name)) {
      throw new KeycloakConfigError(`unsupported signature algorithm: ${name}`)
    }
  }
}

/**
 * Byte cap on the JWKS response body. 51200 is Nimbus's `JWKSourceBuilder.DEFAULT_HTTP_SIZE_LIMIT`, and
 * go (`jwksMaxBytes`), rust, php and ruby use the same number.
 *
 * ⚠️ **jose has no cap.** Measured (2026-09-11 · jose 6.2.12 ·
 * `node_modules/jose/dist/webapi/jwks/remote.js:10-26`): all `fetchJwks` does is `GET` → check status 200 →
 * `response.json()`. There is no `Content-Length` check, no maximum-bytes option, no streaming that cuts the read
 * off — the only cutoff is time (`AbortSignal.timeout`, default 5 seconds). So a single compromised IdP could have
 * killed the validation path through memory.
 */
export const JWKS_MAX_BYTES = 51_200

/**
 * 받는 토큰의 길이 상한(아홉 언어 공통). Microsoft.IdentityModel 의 `DefaultMaximumTokenSizeInBytes` 와 같은 수이고,
 * Keycloak 26.6 기본값이 받는 가장 긴 Bearer(65,459 B)의 약 3.9 배라 서버가 낸 토큰은 거부하지 않는다.
 *
 * ⚠️ **jose 에는 이 상한이 없다**(6.2.12) — `jwtVerify` 는 서명을 보기 전에 토큰을 나누고 base64url·JSON 디코드하며,
 * 키(원격 JWKS)는 그 뒤에 찾는다. ⚠️ **`@internal` 로만 export 한다** — 토큰 응답의 `id_token` 상한(`token-response-cap.ts`,
 * batch s E1)이 같은 수를 쓰고, `stripInternal` 이 방출 `.d.ts` 에서 지워 공개 표면(방출 `.d.ts`)은 늘지 않는다.
 *
 * @internal
 */
export const JWT_MAX_BYTES = 256_000

/**
 * 성공한 조회가 받은 JWKS 키셋의 수명(초, 아홉 언어 공통). jose 의 `cacheMaxAge`(ms)로 건다 — jose 는 조회가 끝날 때
 * 나이를 찍고, 이 나이에 이르면 다음 `getKey` 첫머리에서 콜드 캐시처럼 다시 받는다. 그 조회는 아래 실패 백오프에
 * 걸리고, 실패하면 검증이 실패한다(jose 는 갱신이 실패하면 옛 키셋을 부르지 않는다 — 낡은 키로 물러서지 않는다).
 * 강제 재조회의 성공도 나이를 다시 센다. ⚠️ 나이는 벽시계다 — jose 의 `isFreshFor` 가 `Date.now()` 를 읽는다.
 */
const JWKS_MAX_AGE_SECONDS = 300

/**
 * 액세스 토큰의 `typ` — `org.keycloak.util.TokenUtil`(keycloak-client-common-synced 26.0.12)의 `TOKEN_TYPE_BEARER` ·
 * `TOKEN_TYPE_DPOP` 를 ASCII 소문자로 접은 값이다. 액세스 검증기의 `validate` 는 이 둘만 받는다(허용 목록 —
 * `requireAccessTokenType`). ⚠️ **export 하지 않는다** — 공개 표면을 늘리지 않는다.
 */
const ACCESS_TOKEN_TYPES: ReadonlySet<string> = new Set(['bearer', 'dpop'])

/**
 * 액세스 토큰이 아닌 Keycloak 토큰의 `typ` 클레임 값 — 같은 `TOKEN_TYPE_*` 중 액세스 토큰의 둘(Bearer · DPoP)을 뺀 다섯이다.
 * 허용 목록 밖이라 거부되고, 정확히(대소문자 구분) 이 다섯 중 하나일 때만 거부 문구가 그 값을 말한다(아홉 언어 공통 — Java
 * `JwtValidator.NON_ACCESS_TOKEN_TYPES`). ⚠️ **export 하지 않는다** — 공개 표면을 늘리지 않는다.
 */
const NON_ACCESS_TOKEN_TYPES: ReadonlySet<string> = new Set([
  'ID',
  'Refresh',
  'Offline',
  'Logout',
  'Serialized-ID',
])

/** ASCII 대문자(A–Z)만 소문자로 접는다 — 허용 목록은 ASCII 대소문자만 무시한다(`toLowerCase` 는 유니코드 매핑이다). */
function asciiLowerCase(s: string): string {
  return s.replace(/[A-Z]/g, (c) => String.fromCharCode(c.charCodeAt(0) + 32))
}

/**
 * 액세스 토큰의 종류 — Keycloak 자신의 리소스 쪽 검사처럼 **허용 목록**이다(`TokenVerifier.TokenTypeCheck` 는
 * `equalsIgnoreCase` 로 견주고 부재를 거부한다 · `DPoPUtil.withDPoPVerifier` 가 Bearer · DPoP 를 받는다). payload `typ` 이
 * ASCII 대소문자를 무시하고 Bearer 나 DPoP 와 같은 문자열일 때만 지난다 — `TokenManager.formatTokenType` 은 클라이언트 옵션
 * 「use lower-case bearer type」 이 켜지면 "bearer" 를 쓴다. 부재 · 문자열이 아닌 값 · 그 밖의 문자열은 거부다: typ 이 없는
 * realm 서명 JWT — JARM 인가 응답(`AuthorizationResponseToken`, iss = realm · aud = client id · exp) — 가 기본 설정(audience
 * = clientId)의 aud 검사까지 지나 액세스 토큰으로 받아들여졌다. 문구는 둘이다 — 알려진 다섯 종류(`NON_ACCESS_TOKEN_TYPES`,
 * 정확히 같을 때)는 지금처럼 그 값을 말하고(다섯 상수 중 하나다), 나머지는 상수다(토큰이 고른 typ 을 싣지 않는다).
 */
function requireAccessTokenType(payload: JWTPayload): void {
  const typ = payload['typ']
  if (typeof typ === 'string') {
    if (ACCESS_TOKEN_TYPES.has(asciiLowerCase(typ))) return
    if (NON_ACCESS_TOKEN_TYPES.has(typ)) {
      throw new KeycloakTokenValidationError(`not an access token (typ "${typ}")`)
    }
  }
  throw new KeycloakTokenValidationError('not an access token (typ is not Bearer or DPoP)')
}

/**
 * id_token 의 종류 — payload `typ` 이 정확히(대소문자 구분) 문자열 "ID" 가 아니면 거부한다. 액세스 경로(Bearer · DPoP,
 * ASCII 대소문자 무시)처럼 **허용 목록**이다: Keycloak 26.6.9 는 id_token 을 한 곳(`TokenManager.AccessTokenResponseBuilder.generateIDToken`)에서만
 * 만들고 거기서 늘 "ID" 를 싣는다(실서버 통합 테스트도 "ID" 를 쟀다). 그래서 부재 · 문자열이 아닌 값 · 그 밖의 문자열이 전부
 * 거부다 — aud 에 client id 가 있고 azp 가 client id 인 액세스 토큰(typ "Bearer", 소문자 "bearer" 도)이 id_token 검사를 지나던
 * 틈을 닫는다. 메시지는 상수다 — 토큰이 고른 typ 를 싣지 않는다(azp 를 싣지 않는 것과 같은 이유).
 */
function requireIdTokenType(payload: JWTPayload): void {
  if (payload['typ'] !== 'ID') {
    throw new KeycloakTokenValidationError('not an id_token (typ is not "ID")')
  }
}

/**
 * id_token 의 azp — OIDC Core §3.1.3.7 4·5. aud 가 둘 이상이면 azp 가 있어야 하고, azp 가 있으면(JSON null 도 있는 것이다)
 * `clientId`(이 검증기의 기대 audience)와 같은 문자열이어야 한다. 액세스 토큰에는 걸지 않는다 — 액세스 토큰의 azp 는 그 토큰을
 * 요청한 클라이언트라 기대 audience 와 다른 것이 정상이다. 메시지에 azp 값을 싣지 않는다(토큰이 고른 문자열이다).
 *
 * ⚠️ openid-client(oauth4webapi `validateIdTokenAuthorizedParty`)는 aud 가 배열이고 길이가 1 이 아닐 때만 azp 를 본다 — aud
 * 가 하나인 id_token 의 azp 불일치는 여기만 거부한다(`auth-id-token-signature.test.ts`).
 */
function requireAuthorizedParty(payload: JWTPayload, clientId: string): void {
  if (payload['azp'] === undefined) {
    if (Array.isArray(payload.aud) && payload.aud.length > 1) {
      throw new KeycloakTokenValidationError('id_token has more than one audience but no azp')
    }
    return
  }
  if (payload['azp'] !== clientId) {
    throw new KeycloakTokenValidationError('id_token azp is not this client')
  }
}

/**
 * jose 가 검증할 토큰 머리(JSON 값 그대로). 읽을 수 없으면 undefined 다 — 그 판정은 지금처럼 jose 몫이다.
 * jose 의 `jwtVerify` 처럼 Uint8Array 는 UTF-8 로 푼다(JS 호출자가 넘기면 jose 는 받는다).
 */
function protectedHeader(token: string | Uint8Array): Record<string, unknown> | undefined {
  try {
    return decodeProtectedHeader(
      token instanceof Uint8Array ? new TextDecoder().decode(token) : token,
    ) as Record<string, unknown>
  } catch {
    return undefined
  }
}

/** jose 의 `isJwkSet`(`lib/validate.js`)이 원소로 받는 모양 — JSON 에서 온 값이므로 null · 배열이 아닌 객체면 된다. */
function isJwkObject(key: unknown): boolean {
  return typeof key === 'object' && key !== null && !Array.isArray(key)
}

/**
 * 상한을 건 JWKS fetch. `createRemoteJWKSet` 의 `[customFetch]` 이음매로 주입한다 —
 * **JWKS 전용**이라 토큰·introspect·logout 경로에는 영향이 없다.
 *
 * ⚠️ `Content-Length` 로만 판정하면 그 헤더가 없거나(chunked) 거짓인 응답을 놓친다. 청크를
 * 받으며 누적치가 상한을 넘는 순간 **스트림을 취소**한다 — 다 읽고 나서 길이를 재면 이미
 * 메모리를 내준 뒤다.
 */
const fetchJwksBounded: FetchImplementation = async (url, options) => {
  const response = await fetch(url, options)
  // ⚠️ jose 의 비-200 거부(`remote.js` 의 `fetchJwks`)는 상태 번호를 싣지 않아 503 · 302 · 404 · 204 가 같은 문구였다(등록부
  // jwks-fetch-failure-surface-divergent). 같은 클래스(`JOSEError`, code `ERR_JOSE_GENERIC`)와 jose 의 문구를 접두로 두고
  // 번호만 덧붙여 여기서 던진다 — 원인 사슬의 모양은 그대로다. jose 는 이 이음매가 던진 것을 `TimeoutError` 가 아니면
  // 그대로 올린다(같은 파일 `fetchJwks` 의 `.catch`). 상태를 본문보다 먼저 본다 — 본문이 없는 204 · 205 · 304(`body` 가
  // null)도 번호를 싣는다.
  // 비-200 의 본문은 읽지 않고 취소한다(상한까지 읽지 않는다). 이미 오류 난 스트림의 `cancel()` 은 거부한다(실측 Node 22.18:
  // 본문 도중 끊긴 503 → `TypeError: terminated`) — 삼켜야 이 JOSEError 가 올라간다.
  if (response.status !== 200) {
    await response.body?.cancel().catch(() => undefined)
    throw new joseErrors.JOSEError(
      `Expected 200 OK from the JSON Web Key Set HTTP response (HTTP ${response.status})`,
    )
  }
  const stream = response.body
  if (stream === null) return response
  const reader = stream.getReader()
  const chunks: Uint8Array[] = []
  let total = 0
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    total += value.byteLength
    if (total > JWKS_MAX_BYTES) {
      await reader.cancel()
      throw new KeycloakTransportError(`JWKS response exceeds ${JWKS_MAX_BYTES} bytes`)
    }
    chunks.push(value)
  }
  let body = new Uint8Array(total)
  let offset = 0
  for (const chunk of chunks) {
    body.set(chunk, offset)
    offset += chunk.byteLength
  }
  // ⚠️ 200 `{"keys":[]}` 를 넘기면 jose 가 좋은 캐시를 빈 셋으로 덮는다. `reload` 는
  // `fetchJwks` 가 성공한 뒤 `.then` 안에서만 캐시를 대입하므로, 여기서 던지면 옛 키가
  // 남는다. JSON 파싱 실패는 던지지 않는다 — 그 판정은 jose 몫이다.
  //
  // ⚠️ JWK 가 아닌 원소(객체가 아닌 것)는 걸러 낸다(RFC 7517 §5 — 이해 못 하는 원소는 무시한다). jose 의
  // `isJwkSet` 은 그런 원소 하나로 키셋 전체를 「malformed」로 거부해, 같은 키셋의 정상 키로 서명한 토큰까지
  // 거부됐다. 지원 밖 kty · 곡선 · 기형 멤버는 jose 가 키를 고를 때만 보므로 그대로 둔다. 걸러서 남는 것이 없으면
  // 빈 키셋과 같다.
  let parsed: unknown
  try {
    parsed = JSON.parse(new TextDecoder().decode(body))
  } catch {
    parsed = undefined
  }
  const keys = (parsed as { keys?: unknown } | null)?.keys
  if (Array.isArray(keys)) {
    if (keys.length === 0) {
      throw new KeycloakTransportError('JWKS response contains no keys')
    }
    const usable = keys.filter(isJwkObject)
    if (usable.length === 0) {
      throw new KeycloakTransportError(
        `JWKS response contains no usable keys (${keys.length} unreadable)`,
      )
    }
    if (usable.length !== keys.length) {
      body = new TextEncoder().encode(JSON.stringify({ ...(parsed as object), keys: usable }))
    }
  }
  // 상태·헤더를 보존해 되돌려 준다 — 여기 오는 것은 200 뿐이다.
  return new Response(body, {
    status: response.status,
    statusText: response.statusText,
    headers: response.headers,
  })
}

/**
 * 실패한 JWKS fetch 의 백오프 — `jwksMinRefetchSeconds`(30초)와 **다른 축**이다.
 *
 * jose 의 `cooldownDuration` 은 *캐시가 찬 뒤* 미해결 kid 재조회만 상한한다. 캐시가 비어 있으면
 * `getKey` 가 매번 `reload()` 를 부르고, `reload()` 는 실패 시 타임스탬프를 남기지 않으므로
 * 쿨다운에 **닿지도 못한다** — 측정상 20회 검증이 IdP 요청 20건을 그대로 냈다
 * (2026-09-04 · 7개 언어 동일. jose v6.2.9 `RemoteJWKSetImpl.getKey`/`reload` 실측).
 * 캐시가 `cacheMaxAge` 를 넘겨 낡았을 때도 같다(2026-10-05 node: 검증 10 → IdP 요청 10).
 *
 * ⚠️ 여기에 30초를 재사용하면 안 된다 — 일시적 503 한 번이 「30초간 어떤 토큰도 검증 불가」가
 * 된다. 짧게 시작해 지수적으로 늘리고 상한을 둔다. **sleep 하지 않는다**(negative cache).
 */
const FAILURE_BACKOFF_BASE_MS = 200
const FAILURE_BACKOFF_CAP_MS = 5_000

/**
 * 시계·jitter 이음매 — 테스트가 창을 결정적으로 넘길 수 있어야 한다(sleep 금지).
 *
 * ⚠️ **export 하지 않는다.** 이것이 공개 시그니처에 오르면 방출 `.d.ts` 가 바뀌고
 * `api-extractor` 게이트가 「직전 릴리스의 공개 API 줄이 바뀌었다」로 막는다(실측). 이음매는
 * `@internal` 팩토리로만 닿는다 — `forKeySource` 와 같은 자리.
 */
interface BackoffSeams {
  readonly now?: () => number
  readonly jitter?: () => number
}

/**
 * 원격 JWKS 를 만들고 웜 캐시의 **강제 재조회**(미해결 kid) 창 — `jwksMinRefetchSeconds`(30초) — 을 건다.
 * 창은 fetch 이음매에서 **조회를 결정할 때** 찍는다.
 *
 * ⚠️ jose 의 `cooldownDuration` 은 **성공한** 조회에만 찍힌다(jose 문서 「after a successful fetch」 ·
 * `remote.js` 의 `.then` 안 `jwksTimestamp = updatedAt`). 그래서 캐시가 찬 채 IdP 가 503 이면 창이 계속 열려
 * 위조 kid 토큰마다 IdP 로 나갔다 — 실측(2026-10-05): 위조 kid 5 → /certs 5, 60 초 동안 초당 하나 → 60.
 * 자기 손으로 창을 거는 다섯(python·go·rust·php·ruby)처럼 **시도할 때** 찍으면 장애 중에도 창마다 한 번이다.
 * 실패를 아래 백오프에 세는 안은 실측으로 기각했다 — 진입부 게이트가 캐시된 kid 까지 막아 홍수 60 초 동안
 * 정상 토큰 6/6 이 거부됐다(규칙 (4) 가 막으려는 바로 그것).
 *
 * ⚠️ 그래서 jose 의 쿨다운은 **0** 이고 창은 여기 하나가 소유한다. 둘을 겹치면 정상 경로에서 이쪽이 jose 의
 * 것을 가려(시도 시각 ≤ 성공 시각) 한쪽을 지워도 동작이 안 변하고 변이검증이 조용해진다 — 아래 백오프 주석과
 * 같은 이유다.
 *
 * 「강제 재조회」 판정: 캐시가 찼고 신선하면(`jwks() !== undefined && fresh`) jose 가 fetch 를 부르는 길은 미해결
 * kid 뿐이다. 콜드 적재와 만료(`cacheMaxAge`) 갱신은 이 창에 걸지 않는다 — 걸면 그 갱신 하나가 실패하거나 직전에
 * 시도가 있었을 때 정상 토큰까지 30 초 막힌다(규칙 (1)). 그 둘의 실패는 아래 fetch 실패 백오프(0.2 → 5 초)가
 * 상한한다. 다만 그 둘도 **찍기는** 한다 — 창은 마지막 시도로부터
 * 세므로, 정상일 때는 콜드 적재 직후의 위조 kid 가 지금처럼 IdP 로 안 나간다(창마다 정확히 한 번).
 *
 * 창 안에서는 IdP 에 가지 않고 jose 가 쿨다운 안에서 던지는 것과 같은 `JWKSNoMatchingKey` 를 던진다 — 미해결
 * kid 거부이지 fetch 실패가 아니므로 아래 fetch 실패 백오프는 세지 않는다(규칙 (4)).
 */
function remoteJwksWithRefetchWindow(
  jwksUri: string,
  minRefetchSeconds: number,
  seams: BackoffSeams,
  readTimeoutMs: number | undefined,
  pool: ConnectPool | undefined,
): RemoteJWKSet {
  const now = seams.now ?? (() => Date.now())
  const windowMs = minRefetchSeconds * 1000
  let lastAttempt = Number.NEGATIVE_INFINITY
  // ⚠️ `forJwksUri` 는 공개 생성 경로라 URI 가 무엇이든 온다 — `new URL` 의 TypeError(ERR_INVALID_URL)를 SDK 오류로 바꾼다
  // (§4 · JVM 둘의 「Invalid JWKS URI」와 같다).
  let url: URL
  try {
    url = new URL(jwksUri)
  } catch (e) {
    throw new KeycloakTokenValidationError('invalid JWKS URI', { cause: e })
  }
  const remote = createRemoteJWKSet(url, {
    cooldownDuration: 0,
    cacheMaxAge: JWKS_MAX_AGE_SECONDS * 1000,
    // 보낸 때부터 응답 전체의 기한 — jose 가 이 signal 로 fetch 를 끊고, `fetchJwksBounded` 는 본문도 같은
    // signal 아래에서 읽는다. 없으면 설정과 무관하게 jose 자신의 5 초다(`response-read-deadline.test.ts`).
    // ⚠️ 올림한다 — 설정은 소수를 받지만 jose 는 정수가 아니면 생성 때 raw TypeError 를 던진다.
    ...(readTimeoutMs === undefined ? {} : { timeoutDuration: Math.ceil(readTimeoutMs) }),
    [customFetch]: async (url, options) => {
      const forced = remote.jwks() !== undefined && remote.fresh
      if (forced && now() - lastAttempt < windowMs) {
        throw new joseErrors.JWKSNoMatchingKey()
      }
      lastAttempt = now()
      // 소유한 클라이언트의 연결 풀 — 연결 단계를 `connectTimeoutMs` 로 묶는다. 없으면(`forJwksUri` 단독) 전역 디스패처다.
      return fetchJwksBounded(url, pool === undefined ? identified(options) : pool.init(options))
    },
  })
  return remote
}

/**
 * 키 소스를 감싸 **신선한 캐시 없이 fetch 가 실패했을 때만** 실패 백오프를 건다. 신선한 캐시가 없으면(콜드, 또는
 * `cacheMaxAge` 가 지난 낡은 캐시) jose 가 `getKey` 첫머리에서 적재한다(`remote.js:66`). 낡은 캐시도 콜드와
 * 같다 — 갱신이 실패하면 jose 는 캐시된 kid 까지 거부하고 시각을 남기지 않아, 세지 않으면 검증마다 IdP 로 나갔다
 * (실측 2026-10-05: 601 초 · 503 · 검증 10 → /certs 10).
 *
 * ⚠️ 웜 캐시의 미해결 kid 경로는 강제 재조회 창(`remoteJwksWithRefetchWindow`)이 상한한다(실측 `== 1`, 장애 중에도),
 * 그리고 그 경로의 거부는 **fetch 실패가 아니다** — 그것을 실패로 세면 위조 kid 홍수가 백오프를 올려 정상 토큰까지
 * 막는다(규칙 (4)).
 */
// ⚠️ **export 하지 않는다** — 시그니처에 jose 의 `RemoteJWKSet`/`JWTVerifyGetKey` 가 들어 있어
// export 하면 방출 `.d.ts` 가 그 타입을 다시 import 하고 §4(b) 은닉이 깨진다(가드 실측:
// `check-node-public-surface.mjs` 누출 1건). 배선은 `forJwksUri` 를 통해서만 닿는다.
function withFetchFailureBackoff(remote: RemoteJWKSet, seams: BackoffSeams = {}): JWTVerifyGetKey {
  const now = seams.now ?? (() => Date.now())
  // jitter 는 thundering herd 를 흩는다 — 비밀이 아니다. ⚠️ 그래도 **PRNG API 를 쓰지 않고**
  // 나노초 시계에서 뽑는다: 보안 민감 코드에서 약한 PRNG 호출은 정적분석이 정당하게 막는다
  // (실측: sonar S2245 · gosec G404). 일곱 언어가 같은 관용을 쓴다.
  const jitter =
    seams.jitter ?? (() => 0.5 + Number(process.hrtime.bigint() % 1_000_000n) / 2_000_000)
  let failures = 0
  // 창이 끝나는 시각(`now()` 의 눈금). jitter 는 실패를 **기록할 때** 한 번 뽑는다 — 검사마다 뽑으면 같은 실패의 창 끝이
  // 검사마다 움직여, 한 순간에 한 검사는 거부하고 다음 검사는 IdP 로 나갔다(`jwt-jwks-max-age.test.ts` 의 jitter 시험).
  let retryAt: number | null = null
  // 마지막으로 센 실패. jose 는 동시 적재를 한 fetch 로 합치고 그 거부 사유(**같은 객체**)를 대기자 모두에게 던진다.
  let lastCounted: unknown

  const remainingMs = () => (retryAt === null ? 0 : Math.max(0, retryAt - now()))

  return async (protectedHeader, token) => {
    const remaining = remainingMs()
    if (remaining > 0) {
      throw new KeycloakTransportError(
        `JWKS fetch backing off after ${failures} consecutive failures ` +
          `(retry in ${(remaining / 1000).toFixed(2)}s)`,
      )
    }
    try {
      const key = await remote(protectedHeader, token)
      failures = 0
      retryAt = null
      return key
    } catch (e) {
      // ⚠️ 진입부 게이트를 `!remote.fresh` 로 **좁히지 말 것**. 결과는 같아 보이지만(좁혀도 22/22) 신선한 캐시의 호출이
      // 게이트를 안 타서, 아래를 부숴 위조 kid 를 세도 규칙 (4) 대조군이 안 운다 — 실측: 그 변이에 jwt-jwks 실패 8 → 2.
      // 두 자리가 서로를 가리는 것이고(콜드 캐시 때도 겪었다), 여기가 유일한 검사여야 대조군이 무언가를 겨눈다.
      if (remote.fresh) {
        // 신선한 캐시로 끝났다 = 마지막 적재는 성공했다. 여기서 던진 것은 미해결 kid 이거나 신선한 캐시의 강제 재조회
        // 실패라 세지 않고(규칙 (4)), 성공이 카운터를 되돌린다(규칙 (3) — 참조 구현 ruby 도 kid 와 무관하게 fetch
        // 성공에서 되돌린다). 안 되돌리면 회복 갱신을 위조 kid 가 일으켰을 때 다음 장애의 첫 창이 길어진다(실측
        // 0.2 → 0.4 초).
        failures = 0
        retryAt = null
      } else if (!(e instanceof joseErrors.JWKSNoMatchingKey) && e !== lastCounted) {
        // ⚠️ **신선한 캐시 없이(콜드 · `cacheMaxAge` 뒤) fetch 가 실패했다 — 그것만 센다.**
        // - `JWKSNoMatchingKey` 는 kid 거부이거나 30 초 창이 IdP 없이 거부한 것이지 fetch 실패가 아니다(규칙 (4)).
        //   「신선한 캐시가 없다」만 보면 창의 거부가, 그 결정과 이 catch 사이에 캐시가 수명을 넘긴 것만으로
        //   세어진다 — 실측: 정상 IdP 에서 k1 이 'backing off' 로 거부, /certs 그대로.
        // - 신선할 때 정한 강제 재조회라도 응답을 기다리는 사이 캐시가 낡고 실패했으면 센다 — 안 세면 다음 검증이
        //   또 나간다(창 전에 두 건).
        // - 같은 실패는 한 번 — 대기자마다 세면 503 한 번이 곧바로 상한 창이 된다(실측: 동시 10 → 'retry in 4.00s',
        //   정상 IdP 의 k1 거부). 참조 구현 ruby 는 mutex 로 fetch 마다 한 번 센다.
        lastCounted = e
        failures += 1
        retryAt =
          now() +
          Math.min(FAILURE_BACKOFF_BASE_MS * 2 ** (failures - 1), FAILURE_BACKOFF_CAP_MS) * jitter()
      }
      throw e
    }
  }
}

export interface JwtValidatorOptions {
  readonly issuer: string
  readonly audience: string
  readonly allowedAlgs: string[]
  readonly clockSkewSeconds: number
  /**
   * Minimum interval (seconds, default 30) between JWKS refetches caused by an unresolved kid. It is stamped **when
   * a fetch is attempted**, so it is once per window even during an IdP outage (jose's `cooldownDuration` is
   * stamped only on success, so it is not used — it is set to 0).
   */
  readonly jwksMinRefetchSeconds: number
  /**
   * Deadline (ms) for each JWKS response in full, counted from send. `AuthClient` passes the configuration's
   * `readTimeoutMs`; when absent, jose's own default (5,000 ms) applies.
   * @internal
   */
  readonly readTimeoutMs?: number
  /**
   * Connection pool for the JWKS fetch — `AuthClient` passes its own, so the connect phase is bounded by the
   * configuration's `connectTimeoutMs` and the pool closes with the client. When absent (a validator built with
   * `forJwksUri` alone, which takes no configuration and has no `close`), the fetch uses Node's global dispatcher and
   * its own connect timeout.
   * @internal
   */
  readonly connectPool?: ConnectPool
}

/**
 * Self-hardened JWT validator. It does not trust library defaults:
 * algorithm pinning (the header alg is not trusted, `none` is rejected) · exact issuer match · audience membership
 * check (multiple aud accepted) · exp/nbf ± clock skew · DoS-safe JWKS refetch (key set lifetime 300 seconds —
 * within it, a refetch only on an unresolved kid + cooldown rate-limit). After those checks pass, `validate` accepts
 * only an access token — the payload `typ` claim must be `Bearer` or `DPoP`, ASCII case ignored, as Keycloak's own
 * verifier requires; an id, refresh, offline or logout token, or a token without `typ`, is refused.
 *
 * The key source is injected (a local JWKS in tests, the remote JWKS of `forJwksUri` in real use).
 */
export class JwtValidator {
  /**
   * Construct with {@link JwtValidator.forJwksUri}. It is `private` not as a matter of taste but because of §4 —
   * if this constructor were public, jose's `JWTVerifyGetKey` would land in the emitted `.d.ts` and an underlying
   * library type would leak into the public API. When it is `private`, tsc drops the parameters from the
   * declaration and that import disappears with them (`forJwksUri` in the same file can still call it —
   * isomorphic with Java `JwtValidator` and Go `newValidator`).
   */
  private constructor(
    private readonly keys: JWTVerifyGetKey,
    private readonly opts: JwtValidatorOptions,
    // id_token 검증기인가(코드 교환 · 공개 `AuthClient.validateIdToken`) — `withAudience` 가 만든 것만 참이다. 참이면 액세스
    // 토큰의 종류(Bearer · DPoP) 대신 id_token 의 종류(typ 이 정확히 "ID" — `requireIdTokenType`)와 azp 를 본다. 거짓
    // (`forKeySource` · `forJwksUri`)이면 액세스 토큰의 종류만 본다(`requireAccessTokenType`). ⚠️ `//` 주석이다 — JSDoc 이면
    // private 이어도 방출 `.d.ts` 에 실린다.
    private readonly idToken = false,
  ) {}

  /**
   * 주입된 키 소스로 만든다 — **테스트 전용 이음매**(로컬 JWKS로 서명 검증을 태우려면 원격
   * URI가 아닌 키 소스가 필요하다).
   *
   * ⚠️ `@internal`이라 `stripInternal`이 방출 `.d.ts`에서 이 멤버를 지운다. 생성자를 `private`로
   * 되돌린 것과 같은 이유이고(§4 — jose `JWTVerifyGetKey`가 공개 표면에 오르면 안 된다),
   * admin 리소스 5종에 이미 쓴 처리와 동형이다. 소비자에게는 `forJwksUri`만 보인다.
   *
   * @internal
   */
  static forKeySource(keys: JWTVerifyGetKey, opts: JwtValidatorOptions): JwtValidator {
    return new JwtValidator(keys, opts)
  }

  /**
   * Builds a validator from a remote JWKS URI. It uses a fetched key set for 300 seconds (after that it fetches
   * again as on a cold cache, and rejects if that fails); within that time it refetches only on an unresolved kid
   * and rate-limits that refetch with the `jwksMinRefetchSeconds` window → this blocks unauthenticated DoS
   * amplification through forged signatures.
   *
   * ⚠️ That window applies **only once the cache is filled** — a cold or stale (past `cacheMaxAge`) cache plus an
   * IdP outage is held back by the failure backoff (measured 20 → 1 · 10 → 1).
   *
   * A validator built here takes no configuration, so its JWKS fetch goes through Node's global dispatcher and that
   * dispatcher's connect timeout; the validator of an `AuthClient` fetches through the client's own connection pool,
   * bounded by `connectTimeoutMs` and closed by `AuthClient.close`.
   */
  static forJwksUri(jwksUri: string, opts: JwtValidatorOptions): JwtValidator {
    // 공개 생성 경로라 이름을 설정과 같이 거른다. 이음매(`forJwksUriWithSeams` · `forKeySource`)는 거르지 않는다 — HS 를
    // 허용한 핀에서 검증기 자신의 거부를 재는 심층방어 시험이 그 길을 쓴다.
    requireSupportedSignatureAlgorithms(opts.allowedAlgs)
    return JwtValidator.forJwksUriWithSeams(jwksUri, opts, {})
  }

  /**
   * `forJwksUri` 에 시계·jitter 이음매를 주입한다 — **테스트 전용**.
   *
   * ⚠️ `@internal` 이라 `stripInternal` 이 방출 `.d.ts` 에서 이 멤버를 지운다. 이음매를
   * `forJwksUri` 의 세 번째 파라미터로 두면 **공개 시그니처가 바뀌어** `api-extractor` 게이트가
   * 막는다(실측: 「공개 API 줄 1개가 바뀌었다」). `forKeySource` 와 같은 처리다.
   *
   * @internal
   */
  static forJwksUriWithSeams(
    jwksUri: string,
    opts: JwtValidatorOptions,
    seams: BackoffSeams,
  ): JwtValidator {
    const remote = remoteJwksWithRefetchWindow(
      jwksUri,
      opts.jwksMinRefetchSeconds,
      seams,
      opts.readTimeoutMs,
      opts.connectPool,
    )
    return new JwtValidator(withFetchFailureBackoff(remote, seams), opts)
  }

  /**
   * id_token 검증기 — 기대 audience 를 바꾸고 종류를 id_token 으로 바꾼다. 키 소스(`keys`)는 **같은 객체**를 넘긴다. 코드
   * 교환과 공개 `AuthClient.validateIdToken` 이 id_token 을 client id 로 검증하는 데 쓴다(OIDC Core §2·§3.1.3.7 — id_token
   * `aud` 는 client_id 를 담는다). `expectedAudience` 재정의는 액세스 토큰의 몫이라 id_token 에 걸면 안 된다. 같은 이유로
   * `validate` 의 액세스 토큰 종류(Bearer · DPoP — Keycloak 의 id_token 은 typ "ID")를 건너뛰고, 대신 id_token 의 종류(typ 이
   * 정확히 "ID" — `requireIdTokenType`)와 azp 를 본다(`requireAuthorizedParty` — azp 는 이 audience 와 대조).
   *
   * ⚠️ 새 키 소스를 만들지 말 것 — JWKS 캐시·재조회 쿨다운·fetch 실패 백오프가 전부 `keys` 클로저 안에
   * 있어서, 둘로 나뉘면 IdP 요청과 DoS 상한이 두 배가 된다. I/O 는 하지 않는다.
   *
   * ⚠️ `@internal` — `forKeySource` 와 같은 처리다(방출 `.d.ts` 에 오르지 않는다).
   *
   * @internal
   */
  withAudience(audience: string): JwtValidator {
    return new JwtValidator(this.keys, { ...this.opts, audience }, true)
  }

  // ⚠️ JSDoc 을 달지 말 것 — 방출 리포트에서 `// (undocumented)` 줄이 사라져 api-extractor 게이트가 「직전 릴리스의 공개 API
  // 줄이 바뀌었다」로 막는다(실측: 그 한 줄이 `<`). 계약은 클래스 문서에 적는다.
  async validate(token: string): Promise<ValidatedToken> {
    try {
      // ⚠️ 길이 상한이 맨 앞이다 — jose 가 나누고 디코드하기 전, JWKS 를 찾기 전(`JWT_MAX_BYTES`). 단위는 UTF-16 코드
      // 단위(`length`)다 — 진짜 JWT 는 ASCII 라 바이트 수와 같다. `try` 안이라 문자열이 아닌 값도 지금처럼 SDK 오류다.
      if (token.length > JWT_MAX_BYTES) {
        throw new Error(`token exceeds ${JWT_MAX_BYTES} bytes`)
      }
      // ⚠️ HS(대칭) 서명은 설정이 허용해도 검증하지 않는다(등록부 hs-refusal-rests-on-libraries) — 이 SDK 의 키는 JWKS(공개
      // 문서)뿐이라 HMAC 비밀이 될 수 있는 것은 공개된 값뿐이다. jose 는 허용 목록(`algorithms`)을 `jwtVerify` 안에서 키를
      // 찾기 직전에 보므로, 같은 판정을 여기서 먼저 해 허용된 HS 만 키 조회·JWKS 요청 전에 거부한다 — 허용 밖 alg 는 지금처럼
      // jose 가 거부한다. 이 거부는 아래 catch 가 감싸지 않는다. 지금까지는 jose 의 JWKS 가 HS 를 받지 않는 데(「Unsupported
      // "alg" value for a JSON Web Key Set」 — 콜드 캐시면 /certs 를 받은 뒤) 기댔다.
      const header = protectedHeader(token)
      const alg = header?.alg
      if (typeof alg === 'string' && alg.startsWith('HS') && this.opts.allowedAlgs.includes(alg)) {
        throw new KeycloakTokenValidationError(
          `algorithm not allowed: ${alg} (a JWKS holds public keys only)`,
        )
      }
      // 문자열 `kid` 가 없는 머리는 키 조회·JWKS 요청 전에 모르는 kid 로 거부한다(등록부 kid-missing-divergent) — Keycloak 은
      // 모든 토큰에 kid 를 쓰고, 재조회는 머리에 kid 를 더하지 못한다. jose 는 alg 에 맞는 후보가 하나면 그 키로 받았다
      // (Keycloak 기본 JWKS 의 sig + enc 모양에서 실측). 핀 밖 alg 는 지금처럼 jose 의 alg 거부다(핀이 먼저). 아래 catch 가
      // 모르는 kid 와 같은 문구 · 원인으로 감싼다.
      if (
        typeof alg === 'string' &&
        this.opts.allowedAlgs.includes(alg) &&
        (typeof header?.kid !== 'string' || header.kid === '')
      ) {
        throw new joseErrors.JWKSNoMatchingKey()
      }
      // ⚠️ jose 는 모르는 `crit` 이름을 메시지에 그대로 인용한다(CR·LF 까지) — 서명 전이라 키 없는 토큰도 로그 한 줄을 지어냈다.
      // 같은 거부를 먼저, 고정 문구로 한다. 이 SDK 가 아는 이름은 없으므로 값과 무관하게 거부한다(RFC 7515 §4.1.11) — jose 는
      // 제가 아는 `b64` 가 true 면 받았다.
      if (header !== undefined && 'crit' in header) {
        throw new joseErrors.JOSENotSupported(
          'a "crit" (Critical) Header Parameter is not recognized',
        )
      }
      const { payload } = await jwtVerify(token, this.keys, {
        algorithms: this.opts.allowedAlgs, // alg 핀 — jose는 `alg:none`을 항상 거부
        issuer: this.opts.issuer, // iss 정확일치
        audience: this.opts.audience, // aud 포함검사(배열이면 포함 여부)
        clockTolerance: this.opts.clockSkewSeconds, // exp/nbf ± skew
        requiredClaims: ['exp'], // exp 존재 강제 — jose는 exp가 있을 때만 만료검사하므로 부재 시 무만료 토큰이 통과한다(Go/Rust/Python 동형 심층방어)
      })
      // `JSON.parse('1e400')` 은 Infinity 다 — jose 는 수이기만 하면 견주어, 만료되지 않는 토큰이 됐다.
      if (!Number.isFinite(payload.exp)) {
        throw new KeycloakTokenValidationError(
          'JWT validation failed: "exp" claim must be a finite number',
        )
      }
      // 검증을 통과한 클레임만 본다 — 검증 전 클레임으로 판정하지 않는다. 전부 KeycloakTokenValidationError 라 아래 catch 가
      // 감싸지 않는다. id_token 은 종류(typ "ID")를 azp 보다 먼저 본다 — 그 토큰이 id_token 인지가 azp 를 읽을 전제다.
      if (this.idToken) {
        requireIdTokenType(payload)
        requireAuthorizedParty(payload, this.opts.audience)
      } else {
        requireAccessTokenType(payload)
      }
      const aud = payload.aud
      return {
        subject: typeof payload.sub === 'string' ? payload.sub : '',
        audience: Array.isArray(aud) ? aud.map(String) : typeof aud === 'string' ? [aud] : [],
        issuer: typeof payload.iss === 'string' ? payload.iss : '',
        expiresAt: typeof payload.exp === 'number' ? payload.exp : undefined,
        issuedAt: typeof payload.iat === 'number' ? payload.iat : undefined,
        claims: payload as Record<string, unknown>,
      }
    } catch (e) {
      if (e instanceof KeycloakTokenValidationError) throw e // 위의 HS · typ · azp 거부 — 하위 오류가 아니다
      throw new KeycloakTokenValidationError(`JWT validation failed: ${(e as Error).message}`, {
        cause: e,
      })
    }
  }
}
