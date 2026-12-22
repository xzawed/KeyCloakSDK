import { types } from 'node:util'
import { CallerAbort, deadlineSignal, isAbortOf, untilAborted } from '../call-signal.js'
import type { ConnectPool } from '../connect-pool.js'
import { KeycloakAdminError, KeycloakTransportError } from '../errors.js'
import { sendableBearer, type TokenProvider } from '../token-provider.js'
import { jsonMedia, readCapped, TOKEN_RESPONSE_MAX_BYTES } from '../token-response-cap.js'

/**
 * A write whose representation `JSON.stringify` refuses (a cycle, a BigInt) or would rewrite (NaN and ±Infinity become
 * `null`) — .NET's message for the same failure.
 */
export const UNENCODABLE_BODY =
  'admin request failed: the request body could not be encoded as JSON'
/** A path argument with no valid UTF-8 encoding (an unpaired surrogate — `encodeURIComponent` refuses it). */
export const UNENCODABLE_SEGMENT =
  'admin request failed: a path segment has no valid UTF-8 encoding'
/**
 * A path argument that is exactly `.` or `..` — a URL resolves it as a dot segment, so it would address the
 * collection or the realm itself (`DELETE /admin/realms/<realm>/` deletes the realm on Keycloak 26.6).
 */
export const DOT_SEGMENT = 'admin request failed: a path segment cannot be "." or ".."'
/** A role mapping whose role list is `null` or `undefined` — {@link roleList}. */
export const NULL_ROLE_LIST = 'role list is null'
/**
 * What an admin error carries in place of the server's text when that text holds the bearer the request sent or a CR/LF
 * ({@link reject}) — the constant every SDK that carries the server's admin error text uses for this (registry
 * error-message-surface-unspecified).
 */
export const BODY_WITHHELD = 'response body withheld'

/**
 * Where the facade's requests go — `AdminClient.create` builds it once and the five resources share it. It holds
 * the same values that were given to the admin-client of `raw()` (server address · read deadline · token
 * provider · connection pool). `raw().setConfig()` does not change it.
 */
export interface AdminHttp {
  readonly serverUrl: string
  readonly timeoutMs: number
  readonly tokenProvider: TokenProvider
  /** The `AdminClient`'s connection pool — connect bounded by `connectTimeoutMs`, closed by `AdminClient.close`. */
  readonly pool: ConnectPool
  /** The caller's signal, on the resources of `AdminClient.withOptions` — the client's own resources have none. */
  readonly signal?: AbortSignal
}

/**
 * Runs one step of a call — the send, or the read of a body — under the caller's signal: a failure that is the caller's
 * abort leaves as {@link CallerAbort}, any other as it is. An already aborted signal ends the call before the step.
 */
async function cancellable<T>(http: AdminHttp, step: () => Promise<T>): Promise<T> {
  const { signal } = http
  if (signal?.aborted === true) throw new CallerAbort(signal.reason)
  try {
    return await step()
  } catch (e) {
    throw isAbortOf(signal, e) ? new CallerAbort(signal?.reason) : e
  }
}

/**
 * One path segment — the same as url-template 3.1.1's simple expansion (`{id}`): everything outside the
 * unreserved characters (A–Z a–z 0–9 `-` `.` `_` `~`) is percent-encoded (including the `!'()*` that
 * `encodeURIComponent` leaves). An empty string and a JS caller's `null`/`undefined` are an empty segment.
 * ⚠️ An unpaired surrogate is a {@link KeycloakTransportError} ({@link UNENCODABLE_SEGMENT}, no cause — the
 * value is not quoted) before any request — admin-client throws the `URIError` raw, which left the SDK's error hierarchy (§4).
 * ⚠️ Exactly `.` or `..` is a {@link KeycloakTransportError} ({@link DOT_SEGMENT}, no cause) before any request —
 * both are unreserved, so encoding leaves them as they are and the URL would resolve them as dot segments.
 */
export function segment(value: string): string {
  const v: unknown = value
  if (v === undefined || v === null) return ''
  const text = String(v)
  if (text === '.' || text === '..') throw new KeycloakTransportError(DOT_SEGMENT)
  let encoded: string
  try {
    encoded = encodeURIComponent(text)
  } catch {
    throw new KeycloakTransportError(UNENCODABLE_SEGMENT)
  }
  return encoded.replace(/[!'()*]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`)
}

/**
 * An `/admin/realms/…` path — {@link segment} for each segment. When the last segment is `''` the path ends in `/`
 * (admin-client's collection paths do — `POST /users/`).
 */
export function adminPath(...segments: readonly string[]): string {
  return `/admin/realms/${segments.map(segment).join('/')}`
}

/**
 * admin-client's `omit` — a new object keeping only the own enumerable string keys (minus `keys`). Create payloads
 * are carried over this way: when the old facade passed `{ ...rep, realm }`, admin-client took out the URL
 * argument `realm`.
 */
export function omit(value: object, keys: readonly string[]): Record<string, unknown> {
  return Object.fromEntries(Object.entries(value).filter(([key]) => !keys.includes(key)))
}

/**
 * admin-client's default argument (`payload = {}`) — when a JS caller passes `undefined`, `{}` is sent. `null`
 * stays as is (`'null'`).
 */
export function orEmpty(value: unknown): unknown {
  return value === undefined ? {} : value
}

// `JSON.stringify` 의 replacer — NaN · ±Infinity 를 던진다. stringify 는 그 수를 던지지 않고 `null` 로 써(ECMA-262
// SerializeJSONProperty) 호출자가 보내지 않은 값이 나갔다(등록부 admin-unencodable-body-residuals). replacer 는 `toJSON` 이 돌려준
// 값을 받는다. 감싼 `Number` 객체는 stringify 가 그 자리에서 수로 푸므로(ToNumber) 여기서 같은 ToNumber 로 풀어 보고 그 수를
// 돌려준다 — 본 값과 쓰는 값이 하나다(`valueOf` 를 두 번 부르지 않는다). 짝 없는 서로게이트는 stringify 가 `\ud800` 로 그대로
// 싣는다(ES2019 well-formed) — 여기서 보지 않는다.
function finiteNumbers(_key: string, value: unknown): unknown {
  const number = types.isNumberObject(value) ? Number(value) : value
  if (typeof number === 'number' && !Number.isFinite(number)) {
    throw new TypeError('a non-finite number (NaN or Infinity) has no JSON form')
  }
  return number
}

/**
 * The role list of a role-mapping write. `null` and `undefined` (a JS caller) are a {@link KeycloakTransportError}
 * ({@link NULL_ROLE_LIST}, no cause) before the token and any request: Keycloak 26.6 answers a mapping DELETE whose body
 * is `null` or missing with 204 and removes **every** mapping of the user. An empty array goes out as `[]`, which
 * removes nothing.
 */
export function roleList<T>(roles: readonly T[]): readonly T[] {
  const v: unknown = roles
  if (v === undefined || v === null) throw new KeycloakTransportError(NULL_ROLE_LIST)
  return roles
}

/**
 * One query item: name, value, and whether an empty string is still sent (`keepEmpty`). By default it is dropped, as
 * admin-client does. `findByUsername` sends an empty name as `username=` — dropping it would remove the name condition
 * and return the unfiltered list.
 */
export type QueryParam = readonly [key: string, value: unknown, keepEmpty?: boolean]

/** admin-client 의 `stringifyQueryParams` — `undefined`·`null`·빈 문자열(`keepEmpty` 가 아니면)은 뺀다. 순서는 넘긴 순서다. */
function search(query: ReadonlyArray<QueryParam>): string {
  const params = new URLSearchParams()
  for (const [key, value, keepEmpty] of query) {
    if (value === undefined || value === null || (value === '' && keepEmpty !== true)) continue
    params.append(key, String(value))
  }
  return params.toString()
}

/**
 * 요청이 가는 URL — admin-client 의 `joinPath(url.pathname, path)` 처럼 서버 주소의 경로에 이 경로를 잇는다(`path` 는 늘
 * `/` 로 시작하므로 앞 조각의 끝 `/` 만 뗀다). {@link send} 가 보내고, {@link create} 가 `Location` 을 이것에 대해 푼다.
 */
function target(http: AdminHttp, path: string, query: ReadonlyArray<QueryParam> = []): URL {
  const url = new URL(http.serverUrl)
  url.pathname = `${url.pathname.endsWith('/') ? url.pathname.slice(0, -1) : url.pathname}${path}`
  url.search = search(query)
  return url
}

/**
 * admin-client 가 보내는 것과 같은 요청을 보낸다(`lib/resources/agent.js` 의 `#requestWithParams`) — 머리는 같은
 * 순서로(`authorization` · `accept`, 본문이 있으면 `content-type` — 다른 것은 `accept-encoding: identity` 하나다), 주소는 같은 조립으로(서버 주소의 경로에 이 경로를
 * `joinPath` 처럼 이어 `pathname` 에 넣는다 — URL 이 점 조각을 풀므로 {@link segment} 가 `.` · `..` 를 먼저 거부한다),
 * 리다이렉트는 따르지 않고 기한은
 * 요청마다다. 같은지는 `test/unit/admin-response-body.test.ts` 가 와이어로 대조한다.
 *
 * 본문을 먼저 JSON 으로 쓴다 — 쓸 수 없는 표현(순환 · BigInt)과 그대로 싣지 못하는 수(NaN · ±Infinity — stringify 는
 * `null` 로 바꿔 쓴다)는 {@link UNENCODABLE_BODY} 의 {@link KeycloakTransportError} 이고 토큰도 받지 않는다(python · ruby 도
 * 토큰 전에 인코딩한다). admin-client 는 `JSON.stringify` 의 `TypeError` 를 그대로 던져 SDK 오류 계층 밖으로 나갔다(§4).
 * 그다음 토큰을 얻는다 — admin-client 도 주소를 짓기 전에 얻는다. Bearer 는 {@link sendableBearer} 가 돌려준 값이다(앞뒤
 * SP·HTAB·CR·LF 를 뗀 값 · `b64token` 이 아니면 요청 전에 거부). 응답과 함께 그 값(`Bearer ` 뒤에 실은 그대로)을 돌려준다 —
 * {@link reject} 가 오류 본문이 그것을 되읊는지 본다. 공급자를 나중에 다시 읽으면 그 사이 갱신된 다른 토큰과 비교하게 된다.
 *
 * 호출자의 신호({@link AdminHttp.signal})가 있으면 토큰을 기다리는 것도 요청도 그 신호로 끝난다({@link cancellable}). 토큰 발급은
 * 나눠 쓰는 것이라 취소하지 않는다 — 떠나는 것은 이 호출의 기다림뿐이다({@link untilAborted}).
 */
async function send(
  http: AdminHttp,
  method: string,
  path: string,
  query: ReadonlyArray<QueryParam> = [],
  body?: unknown,
): Promise<Sent> {
  return cancellable(http, () => sendNow(http, method, path, query, body))
}

async function sendNow(
  http: AdminHttp,
  method: string,
  path: string,
  query: ReadonlyArray<QueryParam>,
  body: unknown,
): Promise<Sent> {
  let json: string | undefined
  try {
    json =
      body === undefined ? undefined : (JSON.stringify(body, finiteNumbers) as string | undefined)
  } catch (e) {
    throw new KeycloakTransportError(UNENCODABLE_BODY, { cause: e })
  }
  const bearer = sendableBearer(
    await untilAborted(http.signal, http.tokenProvider.getAccessToken()),
  )
  const headers = new Headers([
    ['authorization', `Bearer ${bearer}`],
    ['accept', 'application/json, text/plain, */*'],
    // undici 의 fetch 는 이 머리가 없을 때만 자기 `gzip, deflate` 를 단다 — 2xx 본문은 풀지 않으므로({@link successBody})
    // 압축을 청하지 않는다.
    ['accept-encoding', 'identity'],
  ])
  if (json !== undefined) headers.set('content-type', 'application/json')
  const res = await fetch(
    target(http, path, query),
    // 연결 단계는 풀의 connectTimeoutMs 가, 교환 전체는 아래 읽기 기한이 묶는다.
    http.pool.init({
      redirect: 'manual',
      ...(json === undefined ? {} : { body: json }),
      headers,
      method,
      // 읽기 기한은 늘 있다 — `AdminClient.create` 가 설정을 다시 검사해 readTimeoutMs 는 1..2^31-1 이다.
      signal: deadlineSignal(http.timeoutMs, http.signal),
    }),
  )
  if (res.status === 401) invalidate(http.tokenProvider, bearer)
  return { res, bearer }
}

/**
 * A facade request answered 401 — hands the Bearer it sent to the provider's optional `invalidate` hook so a caching
 * provider re-grants on the next call (test `admin-401-invalidate.test.ts`). Nothing is resent and the
 * caller still rejects with the same 401 error: an exception the hook throws is swallowed so it cannot replace that
 * error. `raw()` never comes here — its registered provider exposes `getAccessToken` only.
 */
function invalidate(provider: TokenProvider, bearer: string): void {
  try {
    provider.invalidate?.(bearer)
  } catch {
    // 훅의 실패는 401 오류를 바꾸지 않는다.
  }
}

/** {@link send} 의 결과 — 응답과 그 요청이 `Authorization: Bearer` 뒤에 실은 값. */
interface Sent {
  readonly res: Response
  readonly bearer: string
}

/**
 * admin-client 의 `parseResponse` 해석 — JSON 이면 그 값, 아니면 문자열 그대로. 오류 본문({@link errorBody})만 쓴다 — 2xx
 * 본문은 {@link successBody} 다.
 */
function parse(text: string): unknown {
  try {
    return JSON.parse(text) as unknown
  } catch {
    return text
  }
}

/**
 * 오류 본문 — {@link TOKEN_RESPONSE_MAX_BYTES} 까지만 읽어 admin-client 처럼 해석한다. 그보다 길다고 알린 본문은 읽지
 * 않고(취소), 상한을 넘는 본문과 읽다 실패한(멈춰 기한에 걸린 · 끊긴) 본문은 `''` 이다 — 분류는 상태가 하고 잃는 것은
 * 메시지뿐이다. 상한 안에서 끝까지 읽은 본문의 연결은 풀로 돌아간다. 세는 것은 undici 가 `content-encoding` 을 푼 뒤의
 * 바이트다(알린 길이는 받은 바이트의 것이라 그대로 비교한다). 호출자가 중단한 읽기만은 `''` 이 아니라 그 중단으로 던진다.
 */
async function errorBody(http: AdminHttp, res: Response): Promise<unknown> {
  const body = res.body
  // 본문이 없는 상태(304)도 `Content-Length` 를 달 수 있다 — 그 길이로 취소하러 가지 않는다.
  if (body === null) return ''
  const declared = res.headers.get('content-length')
  if (declared !== null && Number(declared) > TOKEN_RESPONSE_MAX_BYTES) {
    await body.cancel().catch(() => undefined)
    return ''
  }
  try {
    return parse(new TextDecoder().decode(await readCapped(body, TOKEN_RESPONSE_MAX_BYTES)))
  } catch (e) {
    if (isAbortOf(http.signal, e)) throw e
    return ''
  }
}

/** admin-client 의 `getErrorMessage` — `error` 다음 `errorMessage` 중 첫 문자열, 객체가 아니면 그 문구. */
function lowerMessage(data: unknown): string {
  if (typeof data !== 'object' || data === null) return 'Unable to determine error message.'
  for (const key of ['error', 'errorMessage']) {
    const value = (data as Record<string, unknown>)[key]
    if (typeof value === 'string') return value
  }
  return 'Network response was not OK.'
}

/**
 * 2xx 가 아닌 응답 — admin-client 의 `NetworkError` 와 같은 모양(`response.status` · `responseData` · 메시지)으로 던져
 * {@link call} 이 그대로 분류한다. 소비자가 보는 원인(`scrubCause` 의 사본 — 이름 `Error` · 그 메시지)도 같다.
 *
 * ⚠️ 실릴 서버 문구({@link carried}) 중 하나라도 그 요청이 보낸 `bearer` 를 대소문자를 가려 부분 문자열로 담거나 CR · LF 를
 * 담으면(등록부 error-message-surface-unspecified — 되읊는 서버가 토큰을, 개행이 로그 줄 위조를 싣는다) 본문을 버리고
 * {@link BODY_WITHHELD} 만 싣는다 — `responseData` 가 없어 {@link call} 의 메시지도, 원인의 메시지 · 스택도 그 문구다.
 * 상태 · 클래스 · 메시지 모양은 그대로다.
 */
async function reject(http: AdminHttp, { res, bearer }: Sent): Promise<never> {
  const data = await cancellable(http, () => errorBody(http, res))
  if (carried(data).some((text) => withholds(text, bearer))) {
    throw Object.assign(new Error(BODY_WITHHELD), { response: { status: res.status } })
  }
  throw Object.assign(new Error(lowerMessage(data)), {
    response: { status: res.status },
    responseData: data,
  })
}

/**
 * 오류가 싣는 서버 문구 — 객체 본문의 문자열인 `error` · `errorMessage` 전부. 메시지는 `errorMessage ?? error`({@link call}),
 * 원인은 `error` 다음 `errorMessage`({@link lowerMessage})라 문자열 멤버 하나하나가 둘 중 어딘가에 실린다. 객체가 아닌
 * 본문(평문 · JSON 문자열 · 배열 …)은 오늘도 싣지 않는다(고정 문구).
 */
function carried(data: unknown): string[] {
  if (typeof data !== 'object' || data === null) return []
  const record = data as Record<string, unknown>
  return [record['error'], record['errorMessage']].filter(
    (value): value is string => typeof value === 'string',
  )
}

/** 그 문구를 싣지 않는가 — 보낸 값(비어 있지 않을 때)을 담거나 CR · LF 를 담는다. */
function withholds(text: string, bearer: string): boolean {
  return (bearer !== '' && text.includes(bearer)) || text.includes('\r') || text.includes('\n')
}

/**
 * 쓰지 않는 2xx 본문 — 읽지 않고 취소한다. 다 오지 않은 본문이면 undici 가 그 연결을 끊고, 이미 끝난(빈) 본문이면 아무
 * 일도 없어 연결은 풀로 돌아간다(Keycloak 의 201 · 204).
 */
async function discard(res: Response): Promise<void> {
  await res.body?.cancel().catch(() => undefined)
}

/** 2xx 본문의 디코더 — 잘못된 UTF-8 은 U+FFFD 로 바꾸지 않고 던지고(`fatal`), 앞머리 BOM 을 떼지 않는다(`ignoreBOM`). */
const UTF8 = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })

/** 파사드 읽기가 쓰는 2xx 본문의 최상위 JSON 값 — 목록 읽기({@link read})는 배열, get({@link readOne})은 객체. */
type Shape = 'array' | 'object'

/** `value` 가 JSON 객체인가 — `null` 은 객체가 아니고 배열도 아니다. */
function isObject(value: unknown): boolean {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

/** `value` 가 그 모양인가 — 목록은 원소가 모두 JSON 객체인 배열이다(빈 배열 포함), get 은 JSON 객체다. */
function hasShape(value: unknown, shape: Shape): boolean {
  return shape === 'array' ? Array.isArray(value) && value.every(isObject) : isObject(value)
}

/**
 * 그 응답이 `identity` 가 아닌 내용 코딩을 알리는가 — `Content-Encoding` 이 있고, 모든 줄을 이은 값의 앞뒤 SP · HTAB 를 뗀
 * 값이 ASCII 대소문자를 무시해 `identity` 가 아니다(코딩 목록 `gzip, br` 도 그렇다). undici 의 fetch 는 gzip · deflate · br
 * 본문을 읽을 때 풀고 그것을 끌 수 없다 — 64 KB 가 64 MiB 로 풀린다(main 44847300 실측: 65,267 → 67,108,876 바이트).
 * 그런 2xx 본문은 {@link successBody} 가 읽지 않는다. 파사드는 `accept-encoding: identity` 를 보내므로({@link send}) 그렇게
 * 답하는 서버는 청하지 않은 것을 보낸 것이다.
 */
function encoded(res: Response): boolean {
  const coding = res.headers.get('content-encoding')
  if (coding === null) return false
  // 정규식(`[ \t]+$`)으로 떼지 않는다 — {@link createdId} 와 같은 까닭(긴 안쪽 공백 줄에서 제곱으로 돈다).
  let start = 0
  let end = coding.length
  while (start < end && (coding[start] === ' ' || coding[start] === '\t')) start++
  while (end > start && (coding[end - 1] === ' ' || coding[end - 1] === '\t')) end--
  return coding.slice(start, end).toLowerCase() !== 'identity'
}

/**
 * 2xx 본문 — 미디어 타입이 `application/json` 이고 끝까지 읽어 **UTF-8 JSON 텍스트일 때만** 그 값을 쓴다(등록부
 * node-admin-non-json-2xx-string · 규칙은 ruby-admin-rest-charset 와 같다). 미디어 타입은 토큰 응답과 같은 판정이다
 * ({@link jsonMedia} — 모든 줄을 ", " 로 이은 값, 쉼표가 어디든 있으면 아니다 · 헤더 없음도 아니다): 아니면 본문을 읽지 않고
 * 취소한 뒤 같은 오류다(묶음 v — 완전한 JSON 이어도 `text/plain` · `application/problem+json` 은 쓰지 않는다). Content-Type 의
 * charset 은 보지 않고(RFC 8259 §8.1 · §11) 바이트에서 인코딩을 짐작하지도 않는다. 앞머리 EF BB BF · 잘 짜이지 않은 UTF-8 ·
 * JSON 이 아닌 텍스트(0x00 · 빈 본문 · 공백만인 본문 포함)는 원인 없는 {@link KeycloakTransportError} 다 — `JSON.parse` 의
 * SyntaxError 메시지는 본문을 인용한다. 상한은 걸지 않는다 — 목록은 정당하게 크다. 대신 압축을 풀지 않는다 — `identity` 가
 * 아닌 `Content-Encoding` 을 단 본문({@link encoded})도 읽지 않고 취소한 뒤 같은 오류다(64 KB 가 64 MiB 로 풀리는 증폭).
 *
 * 예전에는 admin-client 처럼 `parse(await res.text())` 였다 — `text()` 가 앞머리 BOM 을 떼고 잘못된 바이트를 U+FFFD 로
 * 바꿨고, JSON 이 아니면 문자열 그대로(빈 본문은 `''`) 표현 타입으로 돌려줬다. `raw()` 는 admin-client 그대로다.
 *
 * 그 JSON 텍스트의 최상위 값이 그 읽기의 모양({@link Shape})이 아니어도 같은 오류다(묶음 w · 등록부
 * admin-json-null-2xx-divergent) — Keycloak 26.6 은 열 읽기 모두 그 모양으로 답한다. 예전에는 어떤 값이든 그대로 돌려줬고
 * (목록 자리의 `null` · 객체 · 문자열 · 수), get 의 200 `null` 은 {@link readOne} 의 404 와 같은 `null` 이 되어
 * `KeycloakNotFoundError` 였다. 목록은 원소도 본다(묶음 y3 · 등록부 admin-list-element-shape-divergent) — 원소 하나라도
 * JSON 객체(`null` · 배열이 아닌)가 아니면 같은 오류다. 객체의 안(멤버)은 보지 않는다.
 */
async function successBody(http: AdminHttp, res: Response, shape: Shape): Promise<unknown> {
  if (!jsonMedia(res.headers.get('content-type')) || encoded(res)) {
    await discard(res)
    throw new KeycloakTransportError('admin response is not UTF-8 JSON')
  }
  const bytes = new Uint8Array(await cancellable(http, () => res.arrayBuffer()))
  // BOM 은 디코드 전에 바이트로 거부한다 — `ignoreBOM` 이 남긴 U+FEFF 를 `JSON.parse` 도 거부하지만 판정을 그 파서의
  // 공백 규칙에 맡기지 않는다.
  if (bytes[0] !== 0xef || bytes[1] !== 0xbb || bytes[2] !== 0xbf) {
    let value: unknown
    try {
      value = JSON.parse(UTF8.decode(bytes)) as unknown
    } catch {
      // 원인을 달지 않는다 — 아래에서 던진다(`value` 는 `undefined` 로 남아 어느 모양도 아니다).
    }
    if (hasShape(value, shape)) return value
  }
  throw new KeycloakTransportError('admin response is not UTF-8 JSON')
}

/**
 * A list GET — on a 2xx, returns the body's JSON array. A Content-Type that is not `application/json` (none included), a
 * `Content-Encoding` other than `identity` (the body is never decompressed — the request asks for `identity`), a body that is not UTF-8 JSON text (whatever its `charset`), an empty or whitespace-only one included, or JSON text whose
 * top-level value is not an array (`null` included), or is an array holding an element that is not a JSON object (`null`,
 * a number, a string, a boolean or an array), is a {@link KeycloakTransportError} with no cause.
 */
export async function read<T>(
  http: AdminHttp,
  path: string,
  query: ReadonlyArray<QueryParam> = [],
): Promise<T> {
  const sent = await send(http, 'GET', path, query)
  const { res } = sent
  if (!res.ok) return reject(http, sent)
  return (await successBody(http, res, 'array')) as T
}

/**
 * A single GET — a 404 gives `null` (admin-client's `catchNotFound`). That 404's body is also drained only up to
 * the cap. The caller turns the absence into `KeycloakNotFoundError` with {@link requireFound}. A 2xx body is read as
 * {@link read} reads it, except that its top-level value must be a JSON object — a 200 `null` is that error, not absence.
 */
export async function readOne<T>(http: AdminHttp, path: string): Promise<T | null> {
  const sent = await send(http, 'GET', path)
  const { res } = sent
  if (res.status === 404) {
    await cancellable(http, () => errorBody(http, res))
    return null
  }
  if (!res.ok) return reject(http, sent)
  return (await successBody(http, res, 'object')) as T
}

/**
 * A client secret — its GET, or the POST that regenerates it, with no body (admin-client sends `{}`; Keycloak reads
 * none). The 2xx body is read as {@link readOne} reads it; a 404 rejects like any other error status (admin-client's two methods do not catch it).
 */
export async function readSecret<T>(
  http: AdminHttp,
  method: 'GET' | 'POST',
  path: string,
): Promise<T> {
  const sent = await send(http, method, path)
  const { res } = sent
  if (!res.ok) return reject(http, sent)
  return (await successBody(http, res, 'object')) as T
}

/**
 * Update/delete, and a POST that creates nothing (a role mapping, a logout) — the 2xx body is not read. Like
 * admin-client, DELETE also carries a JSON body (`{}`, or the role array a mapping removal names).
 * ⚠️ `undefined` sends no body at all, which on a role-mapping DELETE removes every mapping at that path (realm, or that client) on Keycloak 26.6
 * (`null` does too) — a caller's role list goes through {@link roleList} first.
 */
export async function write(
  http: AdminHttp,
  method: 'PUT' | 'DELETE' | 'POST',
  path: string,
  body: unknown,
): Promise<void> {
  const sent = await send(http, method, path, [], body)
  const { res } = sent
  if (!res.ok) return reject(http, sent)
  await discard(res)
}

/**
 * Create of users · clients · groups, whose id the server assigns — the 2xx body is not read; the id is the one
 * `Location` names ({@link createdId}). A missing `Location`, or one that names no id in the posted collection, is a
 * {@link KeycloakAdminError} carrying that response's status, with admin-client's message — whose own bare `Error` left
 * the SDK's error hierarchy (§4). Once those checks pass, the id returned is the `Location` segment percent-decoded
 * ({@link decodedSegment}) — except that with `keepsSentId` (clients only) a posted `id` that is a non-empty string is
 * returned instead: Keycloak 26.6 stores a sent client id verbatim, and its `Location` keeps valid `%XX` triples while
 * encoding the rest, so only the sent value is exact. Users and groups ignore a posted `id` — Keycloak rejects a sent
 * user id (400) and reads a sent group id as a move, so it never stores one.
 */
export async function create(
  http: AdminHttp,
  path: string,
  body: unknown,
  keepsSentId = false,
): Promise<string> {
  const { res, location } = await posted(http, path, body)
  const seg = createdId(location, target(http, path))
  if (seg === undefined) throw noId(res)
  if (keepsSentId && typeof body === 'object' && body !== null) {
    const sentId = (body as Record<string, unknown>).id
    if (typeof sentId === 'string' && sentId !== '') return sentId
  }
  return decodedSegment(seg)
}

/**
 * A `Location` segment percent-decoded as UTF-8 — each `%` followed by two hex digits (either case) is one byte and
 * nothing else changes (`+` stays `+`). A `%` not followed by two hex digits, or bytes that are not valid UTF-8
 * (overlong and surrogate sequences included), leave the segment unchanged — that is the value returned before, so
 * decoding adds no failure. `decodeURIComponent` is that strict decoder: it throws a `URIError` on each of those and
 * decodes nothing but `%XX`.
 */
function decodedSegment(seg: string): string {
  try {
    return decodeURIComponent(seg)
  } catch {
    return seg
  }
}

/**
 * Create of a role or a realm — addressed by its name, so there is no server-assigned id to read: like admin-client, it
 * requires a `Location` whose last `/` piece is not empty and returns nothing. Not {@link createdId}: the `Location` ends
 * in the name, and a name that holds a `/` would fail the collection check after the server created it (registry
 * admin-create-relative-location — these creates keep their behaviour).
 */
export async function createNamed(http: AdminHttp, path: string, body: unknown): Promise<void> {
  const { res, location } = await posted(http, path, body)
  if (!location.split('/').pop()) throw noId(res)
}

/** A create's POST — a 2xx whose body is not read and that carries a `Location`; else a {@link KeycloakAdminError}. */
async function posted(
  http: AdminHttp,
  path: string,
  body: unknown,
): Promise<{ res: Response; location: string }> {
  const sent = await send(http, 'POST', path, [], body)
  const { res } = sent
  if (!res.ok) return reject(http, sent)
  await discard(res)
  const location = res.headers.get('location')
  if (typeof location !== 'string') {
    throw new KeycloakAdminError(`location header is not found in request: ${res.url}`, {
      status: res.status,
    })
  }
  return { res, location }
}

/** A `Location` that names no id — admin-client's message, with that response's status. */
function noId(res: Response): KeycloakAdminError {
  return new KeycloakAdminError(
    `resourceId is not found in Location header from request: ${res.url}`,
    { status: res.status },
  )
}

/**
 * The id a create's `Location` names (registry admin-create-relative-location — the same rule in the eight SDKs whose
 * creates return an id; PHP's return nothing): the value resolved against the URL the create was sent to (RFC 9110
 * §10.2.2 — a relative one too), then the last segment of the resolved path, still percent-encoded here ({@link create}
 * returns the sent id or decodes it — registry admin-created-id-encoding-divergent; one trailing `/` ignored), whose
 * segment before it must be the collection the create posted to. Never the query or the fragment. `undefined` — no id — when the value is empty after trimming SP
 * and HTAB or does not parse, or the resolved path names no id in that collection (another collection's id included).
 * ⚠️ The create URL of users · clients · groups ends in `/` (admin-client's `POST /users/`), so a bare `abc` resolves
 * into the collection.
 */
function createdId(location: string, sentTo: URL): string | undefined {
  // 앞의 SP · HTAB 는 fetch 가 이미 뗐다(Headers 정규화 · llhttp) — 뒤의 것은 undici 가 남긴다(실측: `abc \t ` 그대로).
  // 정규식(`[ \t]+$`)으로 떼지 않는다 — 긴 안쪽 공백 줄에서 시작점마다 되짚어 제곱으로 돈다.
  let end = location.length
  while (end > 0 && (location[end - 1] === ' ' || location[end - 1] === '\t')) end--
  if (end === 0) return undefined
  let resolved: URL
  try {
    resolved = new URL(location.slice(0, end), sentTo)
  } catch {
    return undefined
  }
  const [collection, id] = lastSegments(resolved.pathname)
  return id !== '' && collection === lastSegments(sentTo.pathname)[1] ? id : undefined
}

/** The last two segments of a URL path, one trailing `/` ignored — the first `undefined` when it has one only. */
function lastSegments(path: string): readonly [string | undefined, string] {
  const segments = (path.endsWith('/') ? path.slice(0, -1) : path).split('/')
  const last = segments.pop() as string // `split` never returns an empty array
  return [segments.pop(), last]
}
