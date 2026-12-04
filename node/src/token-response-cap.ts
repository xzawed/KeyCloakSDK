/**
 * Byte cap on the response bodies of the token endpoint (three grants — the auth lane, and the admin lane's grant of
 * its own token), introspection, discovery and logout's answer other than 204. What is counted is bytes **after
 * decompression** — it reads `response.body` after undici has undone the `content-encoding`.
 *
 * ⚠️ **Upstream has no cap.** oauth4webapi reads a 200 token or introspection response whole with `response.json()`
 * (`getResponseJsonBody`), and a 4xx with `response.clone().json()` (`parseOAuthResponseErrorBody`).
 * Measured (2026-10-05 · openid-client 6.8.8 · oauth4webapi 3.8.8): all five lanes accepted a response with 32 MiB
 * of JSON whitespace appended after a usable token, and the process peak grew by +100–123 MB per call (the same
 * with a 33 KB gzip).
 *
 * **Where it is hooked.** The `[customFetch]` of the `oidc.discovery` options (openid-client's symbol — **not** the
 * same as jose's). openid-client copies it into the Configuration, so discovery, the three grants and introspection
 * all pass through this fetch (`#runDiscovery` in `auth.ts`). Admin's token also goes through `AuthClient`, so the
 * same place covers it. Logout does not go through openid-client — its own `fetch` drains an answer other than 204
 * with {@link drainCapped}.
 *
 * ⚠️ **It is not applied to admin REST responses** — user lists are legitimately large. The JWKS applies its own
 * cap (51,200, `JWKS_MAX_BYTES` in `jwt.ts`) separately.
 *
 * The same place turns a 2xx token or introspection body that carries an OAuth `error` into the error a 4xx carrying
 * it produces ({@link fetchTokenEndpointBounded}).
 *
 * At 3xx and 5xx it keeps that `error` for the boundary instead ({@link errorStatusOAuthError}).
 */
import { ResponseBodyError } from 'openid-client'

/**
 * The cap — 16 times the longest Bearer that Keycloak 26.6 accepts with its default settings (65,459 bytes,
 * measured 2026-10-03), so no token the server accepts is refused. However many lanes there are, it is this one
 * constant.
 *
 * ⚠️ All nine languages move this value together and a cross-language guard extracts this literal — do not turn it
 * into an expression (`1 << 20`).
 */
export const TOKEN_RESPONSE_MAX_BYTES = 1_048_576

/** BYOB 한 번 읽기와 본문 버퍼의 시작 크기 — ~2 KiB 응답에 상한 크기 버퍼를 잡지 않는다. 버퍼는 두 배씩 자란다. */
const READ_CHUNK_BYTES = 16_384

/**
 * The signal of a response over the cap. openid-client wraps whatever fetch throws in
 * `ClientError('something went wrong')`, so the boundary (`auth.ts`) recognizes this in the cause chain
 * ({@link responseTooLarge}) and builds an accurate SDK message.
 */
export class ResponseTooLargeError extends Error {
  constructor(readonly limit: number) {
    super(`response body exceeds ${limit} bytes`)
    this.name = 'ResponseTooLargeError'
  }
}

/** Finds the cap signal in the cause chain — `undefined` if there is none. */
export function responseTooLarge(error: unknown): ResponseTooLargeError | undefined {
  let link: unknown = error
  for (let depth = 0; depth < 8 && link instanceof Error; depth += 1) {
    if (link instanceof ResponseTooLargeError) return link
    link = link.cause
  }
  return undefined
}

/**
 * The signal of a token or introspection response that arrived but cannot be used as it came, so the boundary
 * (`auth.ts`) reports it as `KeycloakAuthError`, not as a transport failure: a 200 body that is not UTF-8
 * ({@link ResponseNotUtf8Error}), a 200 body holding an unpaired surrogate escape ({@link holdsUnpairedSurrogate}), or —
 * at any status — a content coding that does not decode ({@link fetchTokenEndpointBounded}; registry
 * `token-response-class-residue`, decisions Q2 · Q1, 2026-11-11).
 */
export class ResponseUnusableError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'ResponseUnusableError'
  }
}

/**
 * The signal of a 200 token or introspection body that is not UTF-8 (RFC 8259 §8.1) — the response arrived but cannot
 * be used (registry `token-response-class-divergent`, decision D1). oauth4webapi reads the body with `response.json()`,
 * whose decoder turns a byte that is not UTF-8 into U+FFFD without an error — the grants and introspection returned a
 * token or a claim the IdP never sent as a success (measured 2026-11-10).
 */
export class ResponseNotUtf8Error extends ResponseUnusableError {
  constructor(kind: string) {
    super(`${kind} is not valid UTF-8`)
    this.name = 'ResponseNotUtf8Error'
  }
}

/** Finds the signal of an unusable response in the cause chain — `undefined` if there is none. */
export function responseUnusable(error: unknown): ResponseUnusableError | undefined {
  let link: unknown = error
  for (let depth = 0; depth < 8 && link instanceof Error; depth += 1) {
    if (link instanceof ResponseUnusableError) return link
    link = link.cause
  }
  return undefined
}

/**
 * Whether a JSON text holds a `\u` escape of a UTF-16 surrogate without its pair — a low one with no high one before
 * it, or a high one not followed at once by a low one — in a string value or a member name (RFC 8259 §8.2 allows the
 * grammar, I-JSON §2.1 forbids it). `JSON.parse` turns it into a lone surrogate without an error, so the grants and
 * introspection returned a token or a claim that cannot be sent back as UTF-8 (measured 2026-11-11, decision Q2: anywhere
 * in the body, the whole response). It scans the bytes: escapes are ASCII and no byte of a multi-byte UTF-8 sequence
 * equals `"` or `\`. An escaped `\` is not an escape, and a malformed escape is skipped and the scan goes on (the
 * parser's to refuse — stopping there would miss what follows). The same scanner as the other eight languages.
 */
export function holdsUnpairedSurrogate(json: Uint8Array): boolean {
  let inString = false
  for (let i = 0; i < json.length; i += 1) {
    const c = json[i]
    if (!inString) {
      inString = c === QUOTE
    } else if (c === QUOTE) {
      inString = false
    } else if (c === BACKSLASH && i + 1 < json.length) {
      if (json[i + 1] !== LOWER_U) {
        i += 1 // a two-character escape — skip the escaped character
        continue
      }
      const unit = hex4(json, i + 2)
      if (unit < 0) {
        i += 1 // a malformed escape — go on past its two characters
        continue
      }
      i += 5
      if (unit >= 0xdc00 && unit <= 0xdfff) return true // a low surrogate with no high one before it
      if (unit >= 0xd800 && unit <= 0xdbff) {
        const paired = i + 2 < json.length && json[i + 1] === BACKSLASH && json[i + 2] === LOWER_U
        const low = paired ? hex4(json, i + 3) : -1
        if (low < 0xdc00 || low > 0xdfff) return true
        i += 6
      }
    }
  }
  return false
}

const QUOTE = 0x22
const BACKSLASH = 0x5c
const LOWER_U = 0x75

/** The value of the four hex digits (either case) at `json[at]`, or -1. */
function hex4(json: Uint8Array, at: number): number {
  if (at + 4 > json.length) return -1
  let value = 0
  for (let k = at; k < at + 4; k += 1) {
    const d = json[k] ?? -1
    const digit =
      d >= 0x30 && d <= 0x39
        ? d - 0x30
        : d >= 0x61 && d <= 0x66
          ? d - 0x57
          : d >= 0x41 && d <= 0x46
            ? d - 0x37
            : -1
    if (digit < 0) return -1
    value = (value << 4) | digit
  }
  return value
}

/**
 * Whose body is judged — the token and introspection responses: a 200 body must be UTF-8, hold no unpaired surrogate
 * escape, carry no OAuth `error` (another 2xx no string one) and be labelled application/json, and no body's content
 * coding may fail to decode. Discovery and logout keep what they had: an error status is judged by its status, and
 * logout only drains its body ({@link drainCapped}).
 */
function utf8Kind(url: string): string | undefined {
  const path = new URL(url).pathname.replace(/\/+$/, '')
  if (path.endsWith('/token/introspect')) return 'introspection response'
  if (path.endsWith('/token')) return 'token response'
  return undefined
}

function isUtf8(body: Uint8Array): boolean {
  try {
    new TextDecoder('utf-8', { fatal: true }).decode(body)
    return true
  } catch {
    return false
  }
}

/** The body {@link ResponseBodyError} carries — oauth4webapi's `OAuth2Error`, which openid-client does not export. */
type OAuthErrorBody = ConstructorParameters<typeof ResponseBodyError>[1]['cause']

/**
 * The message of the {@link ResponseBodyError} oauth4webapi throws for a 4xx carrying `error` (`checkOAuthBodyError`) —
 * the success-status one is thrown with the same, so the SDK error reads the same (`oauth-error-code-echo.test.ts`
 * pins both against one string).
 */
const BODY_ERROR = 'server responded with an error in the response body'

/**
 * The body when it is a JSON object whose `error` names an error, otherwise `undefined` — a body that is not a JSON object
 * is left to what follows as before. `named` is the rule at 200: an `error` that is present and neither null nor "" — a
 * number, an object, an array or a boolean too (registry `token-response-residual-divergence` A; the code it carries is
 * `oauthErrorOf`'s, which takes a string only). Otherwise it is the test oauth4webapi applies to a 4xx
 * (`parseOAuthResponseErrorBody`) — a non-empty string — so a 2xx other than 200 gets the verdict a 400 with the same body
 * does, and a 3xx · 5xx keeps the `error` a 4xx would carry ({@link errorStatusOAuthError}). It decodes as
 * `response.json()` does (U+FFFD for a byte that is not UTF-8); a 200 body passed the UTF-8 check.
 */
function oauthErrorBody(body: Uint8Array, named: boolean): OAuthErrorBody | undefined {
  let json: unknown
  try {
    json = JSON.parse(new TextDecoder().decode(body))
  } catch {
    return undefined
  }
  if (typeof json !== 'object' || json === null || Array.isArray(json)) return undefined
  const error = (json as Record<string, unknown>)['error']
  const names = named
    ? error !== undefined && error !== null && error !== ''
    : typeof error === 'string' && error.length > 0
  return names ? (json as OAuthErrorBody) : undefined
}

/**
 * The OAuth `error` of a token or introspection response at 3xx or 5xx, keyed by the response
 * {@link fetchTokenEndpointBounded} hands back. oauth4webapi reads an error body at 4xx only: a 3xx or 5xx it rejects
 * by its status, unread — openid-client's "unexpected HTTP response status code", that response as the cause — so its
 * `error` was lost (registry `node-5xx-oauth-error-code-empty`). Weak: an entry lives as long as its response.
 */
const errorStatusErrors = new WeakMap<Response, string>()

/** 3xx and 5xx — the error statuses whose body oauth4webapi does not read (it reads 4xx, `parseOAuthResponseErrorBody`). */
function unreadErrorStatus(status: number): boolean {
  return (status >= 300 && status < 400) || status >= 500
}

/**
 * The OAuth `error` {@link fetchTokenEndpointBounded} found in `response` — a token or introspection response at 3xx or
 * 5xx whose body passes the test a 4xx body gets ({@link oauthErrorBody}) — otherwise `undefined`. The boundary carries
 * it through the rule a 4xx code takes (`oauthErrorOf`); the message stays the status one.
 */
export function errorStatusOAuthError(response: unknown): string | undefined {
  return response instanceof Response ? errorStatusErrors.get(response) : undefined
}

/**
 * Reads the body up to `cap` bytes only — past that it cancels the stream and throws {@link ResponseTooLargeError}.
 *
 * ⚠️ **It reads with a BYOB reader** — we decide the length requested, so the read stops at exactly cap+1 bytes
 * and nothing beyond that is requested (bytes received + the length requested this time ≤ cap+1). The default
 * reader (the JWKS loop) reads one chunk past the cap (measured: with a 1 MiB cap it stopped at 1,113,791
 * bytes). The buffer doubles as it is filled, so a small response does not get a cap-sized buffer.
 *
 * A body that is not a byte stream (the default-stream body of a consumer who swapped in a different global
 * `fetch`) is read with the default reader — then one chunk sized by the transport (that chunk is not stored) can
 * lie beyond the cap.
 */
export async function readCapped(
  body: ReadableStream<Uint8Array>,
  cap: number,
): Promise<Uint8Array> {
  let reader: ReadableStreamBYOBReader
  try {
    reader = body.getReader({ mode: 'byob' })
  } catch {
    return readCappedChunks(body.getReader(), cap)
  }
  const limit = cap + 1
  let scratch = new ArrayBuffer(Math.min(READ_CHUNK_BYTES, limit))
  let buffer = new Uint8Array(Math.min(READ_CHUNK_BYTES, limit))
  let length = 0
  while (length < limit) {
    const { done, value } = await reader.read(
      new Uint8Array(scratch, 0, Math.min(scratch.byteLength, limit - length)),
    )
    if (done) break
    // 읽기는 넘긴 버퍼를 옮긴다(transfer) — 돌려받은 것을 다음 읽기에 쓴다.
    scratch = value.buffer as ArrayBuffer
    if (length + value.byteLength > buffer.byteLength) {
      const grown = new Uint8Array(
        Math.min(Math.max(buffer.byteLength * 2, length + value.byteLength), limit),
      )
      grown.set(buffer.subarray(0, length))
      buffer = grown
    }
    buffer.set(value, length)
    length += value.byteLength
  }
  if (length > cap) {
    await reader.cancel().catch(() => undefined)
    throw new ResponseTooLargeError(cap)
  }
  reader.releaseLock()
  return buffer.subarray(0, length)
}

async function readCappedChunks(
  reader: ReadableStreamDefaultReader<Uint8Array>,
  cap: number,
): Promise<Uint8Array> {
  const chunks: Uint8Array[] = []
  let length = 0
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    if (length + value.byteLength > cap) {
      await reader.cancel().catch(() => undefined)
      throw new ResponseTooLargeError(cap)
    }
    chunks.push(value)
    length += value.byteLength
  }
  const out = new Uint8Array(length)
  let offset = 0
  for (const chunk of chunks) {
    out.set(chunk, offset)
    offset += chunk.byteLength
  }
  return out
}

/**
 * {@link readCapped} — and for a token or introspection response (`kind`), a content coding that does not decode becomes
 * {@link ResponseUnusableError} (decision Q1, 2026-11-11; it was a transport failure). The verdict is on the bytes that
 * came, at the first bad one, not on whether the rest of the body then arrives: no cut produces these codes, and bytes
 * that do not decode stay so on a retry — the reading of PHP's curl 61 (#1021), the JVM's ZipException, Python's
 * zlib.error and Go's gzip errors. undici errors the body with `TypeError('terminated')` whose cause carries the code
 * ({@link undecodableCoding}). Truncation is not mapped: undici reports none — a gzip or br stream cut short hands on
 * what decoded (the JSON parse then fails), and a gzip missing only its CRC/length trailer is accepted (measured
 * Node 22.18 · undici 6.21; registry `gzip-trailer-lenience-divergent`).
 */
async function readDecoded(
  body: ReadableStream<Uint8Array>,
  kind: string | undefined,
): Promise<Uint8Array> {
  try {
    return await readCapped(body, TOKEN_RESPONSE_MAX_BYTES)
  } catch (e) {
    if (kind !== undefined && undecodableCoding(e))
      throw new ResponseUnusableError(`${kind} could not be decoded`)
    throw e
  }
}

/** Whether a decoder's verdict on the bytes ({@link UNDECODABLE}) is in the cause chain (at most 8 links). */
function undecodableCoding(error: unknown): boolean {
  let link: unknown = error
  for (let depth = 0; depth < 8 && link instanceof Error; depth += 1) {
    const code = (link as { code?: unknown }).code
    if (typeof code === 'string' && UNDECODABLE.test(code)) return true
    link = link.cause
  }
  return false
}

/**
 * The decoder codes that judge the bytes themselves: zlib's corrupt data (gzip · deflate) and a zlib stream that needs
 * a preset dictionary nobody gave, and brotli's format and dictionary errors (`ERR__ERROR_FORMAT_*`) — measured Node
 * 22.18 · undici 6.21 (independent review leg: corrupt br and `Z_NEED_DICT` stayed transport without them). Allocation
 * and other resource errors are not about the bytes and stay what they were.
 */
const UNDECODABLE =
  /^(?:Z_DATA_ERROR|Z_NEED_DICT|ERR__ERROR_FORMAT_[A-Z0-9_]+|ERR__ERROR_DICTIONARY_NOT_SET)$/

/**
 * Reads the body of a response its caller judges by the status alone — logout's answer other than 204 — up to
 * {@link TOKEN_RESPONSE_MAX_BYTES} and drops it, so the caller can tell an answer that arrived in full (this resolves)
 * from one that did not (this throws what the read threw: a connection cut before the body's end, the request's own
 * deadline, or {@link ResponseTooLargeError} past the cap — registry `logout-body-unread-class-divergent`). A content
 * coding that does not decode resolves as well: those bytes arrived and stay so on a retry ({@link readDecoded},
 * decision Q1), and the status still judges the answer. A response without a body resolves at once.
 */
export async function drainCapped(body: ReadableStream<Uint8Array> | null): Promise<void> {
  if (body === null) return
  try {
    await readCapped(body, TOKEN_RESPONSE_MAX_BYTES)
  } catch (e) {
    if (!undecodableCoding(e)) throw e
  }
}

/**
 * A fetch that reads the response body only up to {@link TOKEN_RESPONSE_MAX_BYTES} and hands it back as a new
 * `Response` with the same status and headers — plugged into openid-client's `[customFetch]` slot. A response that
 * passes through this fetch is entirely in memory, within the cap.
 *
 * ⚠️ A response without a body (204 and the like — undici gives `body` as `null`) and **a status outside 200–599**
 * are returned as is. The latter cannot be rebuilt because the `Response` constructor rejects it (measured: undici
 * passes 600 and 999 through as is), and oauth4webapi reads only the bodies of 200 and 400–499, so that body is
 * never read — the same as now.
 *
 * ⚠️ **A 2xx token or introspection body carrying an OAuth `error` throws** the {@link ResponseBodyError} a 4xx
 * carrying it gets (openid-client passes that error through as is), before oauth4webapi reads the body — so the SDK
 * error, its message and its `oauthError` are the 4xx ones, and nothing else in the body is used: no token returned or
 * cached, no admin request, no `active` (registry `auth-2xx-error-code-divergent`). At 200 an `error` that is no string
 * counts too, with no code (registry `token-response-residual-divergence` A). oauth4webapi took such a body at 200
 * as an answer: one beside a token was a success and one without was "invalid response encountered", with no code
 * (measured 2026-11-20). 200 is the only status the grants and introspection take as success (`checkOAuthBodyError`), so
 * another 2xx without `error` stays rejected by its status as a 400 without one is; with `error` it was rejected the same
 * way, its code dropped — oauth4webapi reads an error body at 4xx only (registry `token-success-status-range-divergent`).
 *
 * ⚠️ At 3xx and 5xx it throws nothing: oauth4webapi rejects those by their status, unread, and the SDK error keeps that
 * message. What the body's `error` is, the same test finds here and leaves for the boundary ({@link errorStatusOAuthError}).
 */
export async function fetchTokenEndpointBounded(
  url: string,
  init?: RequestInit,
): Promise<Response> {
  const response = await fetch(url, init)
  if (response.body === null || response.status < 200 || response.status > 599) return response
  const kind = utf8Kind(url)
  const body = await readDecoded(response.body, kind)
  // Only 200 is a success here: a 2xx other than 200 is an error status, so its body is read as a 400's is — no UTF-8 or
  // surrogate verdict (registry `token-response-residual-divergence` C: a 201 that is not UTF-8 was refused as such while
  // a 400 with the same body carried its code).
  if (kind !== undefined && response.status === 200) {
    if (!isUtf8(body)) throw new ResponseNotUtf8Error(kind)
    if (holdsUnpairedSurrogate(body))
      throw new ResponseUnusableError(`${kind} holds an unpaired surrogate escape`)
  }
  const bounded = new Response(body, {
    status: response.status,
    statusText: response.statusText,
    headers: response.headers,
  })
  if (kind !== undefined && unreadErrorStatus(response.status)) {
    const carried = oauthErrorBody(body, false)
    if (carried !== undefined) errorStatusErrors.set(bounded, carried.error)
  }
  const error =
    kind !== undefined && response.status < 300
      ? oauthErrorBody(body, response.status === 200)
      : undefined
  if (error !== undefined)
    throw new ResponseBodyError(BODY_ERROR, { cause: error, response: bounded })
  // Token and introspection responses — discovery keeps the media type it had. Checked after the OAuth `error` above:
  // a 200 whose body names one fails as that error, whatever the Content-Type. Any other 200 is a token or an
  // introspection result only when the media type is application/json, a missing header refused. The message does not
  // echo the received value.
  const ctype = response.headers.get('content-type')
  if (kind !== undefined && response.status === 200 && !jsonMedia(ctype)) {
    throw new ResponseUnusableError(`${kind} Content-Type is not application/json`)
  }
  // A 4xx is where oauth4webapi reads an error body, and it refuses to read one whose media type is not
  // application/json — the code was dropped for text/plain and for no header. When the body is a JSON object with a
  // string `error`, hand it back as application/json so that parser (and WWW-Authenticate, which it still checks
  // first) applies. A body that is not such an object is left as it arrived.
  if (
    kind !== undefined &&
    response.status >= 400 &&
    response.status <= 499 &&
    !jsonMedia(ctype) &&
    oauthErrorBody(body, false) !== undefined
  ) {
    bounded.headers.set('content-type', 'application/json')
  }
  return bounded
}

/**
 * Whether `header`'s media type is `application/json`: the text before the first `;`, trimmed, ASCII case ignored
 * (A–Z only — a Unicode lowercase maps U+212A to `k`). An absent header is not.
 */
function jsonMedia(header: string | null): boolean {
  if (header === null) return false
  const semi = header.indexOf(';')
  const media = (semi < 0 ? header : header.slice(0, semi)).trim()
  let folded = ''
  for (let i = 0; i < media.length; i += 1) {
    const c = media.charCodeAt(i)
    folded += String.fromCharCode(c >= 0x41 && c <= 0x5a ? c + 0x20 : c)
  }
  return folded === 'application/json'
}
