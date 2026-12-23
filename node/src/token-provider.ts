import { KeycloakAuthError, KeycloakTransportError } from './errors.js'
import type { TokenSet } from './tokens.js'

/** RFC 6750 §2.1 `b64token` — ASCII 영숫자와 `-._~+/`, `=` 는 끝의 덧대기로만. */
const B64TOKEN = /^[A-Za-z0-9\-._~+/]+=*$/

/** 앞뒤에서 떼는 넷 — SP·HTAB·CR·LF. `trim()` 은 유니코드 공백·VT·FF 까지 떼므로 쓰지 않는다. */
function isEdge(code: number): boolean {
  return code === 0x20 || code === 0x09 || code === 0x0d || code === 0x0a
}

/**
 * The value admin sends as the Bearer — the same rule in all nine languages (registry
 * `bearer-token-grammar-divergent`). It strips only SP, HTAB, CR and LF from both ends (the trailing newline of a
 * token read from a file); if what remains is a non-empty `b64token` it returns the **stripped value**, otherwise
 * it throws a {@link KeycloakAuthError} that carries no token, with no cause — that request is not sent. The places
 * that send (the facade's `admin/http.ts` · the provider registered on `raw()` · the token acquisition at
 * creation) and the place that caches ({@link ClientCredentialsTokenProvider}) all use this one function. The
 * stripping is a linear scan (for the same reason as `stripTrailingSlashes` in `config.ts`). Length is not checked
 * — the request-header limit is the server's to set (Keycloak 26.6 accepts a 65,459-byte Bearer).
 */
export function sendableBearer(token: string): string {
  const text = String(token)
  let start = 0
  let end = text.length
  while (start < end && isEdge(text.charCodeAt(start))) start += 1
  while (end > start && isEdge(text.charCodeAt(end - 1))) end -= 1
  const trimmed = text.slice(start, end)
  if (!B64TOKEN.test(trimmed)) {
    throw new KeycloakAuthError(
      'admin access token cannot be sent: it is not an RFC 6750 bearer token (b64token)',
    )
  }
  return trimmed
}

/** Supplier interface for the access tokens admin consumes (the only glue between auth and admin). */
export interface TokenProvider {
  getAccessToken(): Promise<string>
  /**
   * Optional. Called when an admin facade request (not `raw()`, not the token grant) is answered HTTP 401, with the
   * exact Bearer value that request sent (the stripped value {@link sendableBearer} returned). A caching provider drops
   * that token so the next call obtains a new one. The 401 call itself still fails with its usual error and is not
   * resent; an exception thrown here is ignored. A provider without this method is unaffected.
   */
  invalidate?(token: string): void
}

/** A source that can issue client-credentials tokens (implemented by AuthClient). */
export interface TokenSource {
  clientCredentialsToken(): Promise<TokenSet>
}

/**
 * The default TokenProvider: obtains, caches and renews tokens automatically with client-credentials.
 * Before expiry it reuses the cache, and concurrent requests are collapsed into a single issuance (single-flight).
 * What it caches is the value {@link sendableBearer} returned — a token that fails that check is not cached and
 * the call fails with `KeycloakAuthError`, so the next call asks the source again.
 *
 * How long a token stays cached is measured on the monotonic clock, so a wall clock step does not change it. A source
 * that has not answered 60 seconds after it was asked fails the callers waiting on it with `KeycloakTransportError`;
 * its late answer is dropped and the next call asks the source again.
 */
export class ClientCredentialsTokenProvider implements TokenProvider {
  // `expiresAt` 은 단조 시계(performance.now, ms)의 시각이다 — 벽시계로 재면 뒤로 간 시계가 만료된 토큰을 계속 주게 했다
  // (등록부 token-cache-wall-clock).
  #cached?: { token: string; expiresAt: number }
  #inflight?: Promise<string>

  constructor(
    private readonly source: TokenSource,
    private readonly skewSeconds = 30,
  ) {}

  async getAccessToken(): Promise<string> {
    const cached = this.#cached
    if (cached && performance.now() < cached.expiresAt) return cached.token
    if (this.#inflight) return this.#inflight
    this.#inflight = this.#fetch()
    try {
      return await this.#inflight
    } finally {
      this.#inflight = undefined
    }
  }

  /**
   * Compare-and-invalidate: drops the cached token only when it equals `token` (the Bearer an admin request sent and
   * got 401 for), so the next {@link getAccessToken} grants again. A token cached since then — refreshed by a grant
   * that ran after that request — is kept, and a grant in flight is not touched.
   */
  invalidate(token: string): void {
    if (this.#cached?.token === token) this.#cached = undefined
  }

  async #fetch(): Promise<string> {
    const ts = await withinDeadline(this.source.clientCredentialsToken())
    // 캐시하기 **전에** 거른다 — 던지면 `#cached` 는 그대로라 거부한 토큰이 캐시에 남지 않는다.
    const token = sendableBearer(ts.accessToken)
    this.#cached = {
      token,
      expiresAt: performance.now() + cacheLifetimeSeconds(ts.expiresIn, this.skewSeconds) * 1000,
    }
    return token
  }
}

/**
 * 부여 하나의 상한(ms) — Go 의 `tokenRefreshTimeout` 과 같다. 이것이 없으면 제 타임아웃이 없는 소비자 {@link TokenSource} 가 한 번
 * 멈췄을 때 그 뒤 모든 호출이 그 부여에 합류해 영구히 막혔다(실측 2026-12-23).
 */
const SOURCE_DEADLINE_MS = 60_000

/** `answer` 를 상한까지만 기다린다. 진 쪽의 결과 · 거부는 버려진다(race 가 둘 다 받아 두므로 미처리 거부가 아니다). */
async function withinDeadline(answer: Promise<TokenSet>): Promise<TokenSet> {
  let timer: ReturnType<typeof setTimeout> | undefined
  const late = new Promise<never>((_, reject) => {
    timer = setTimeout(() => {
      reject(
        new KeycloakTransportError(
          `token source did not answer within ${SOURCE_DEADLINE_MS / 1000} seconds`,
        ),
      )
    }, SOURCE_DEADLINE_MS)
  })
  try {
    return await Promise.race([answer, late])
  } finally {
    clearTimeout(timer)
  }
}

/**
 * How long a token with `expiresIn` stays cached: `expiresIn` less a lead — the clock skew when `expiresIn` is longer
 * than it, else `floor(expiresIn / 2)`. With the skew as every token's lead, one that lived no longer than the skew was
 * never cached and every admin call made a grant (registry `token-cache-margin-is-clock-skew`). An `expiresIn` that is
 * not above 0 (absent, 0, negative, NaN) is not cached, as before.
 */
function cacheLifetimeSeconds(expiresIn: number, skewSeconds: number): number {
  if (!(expiresIn > 0)) return 0
  const lead = expiresIn > skewSeconds ? skewSeconds : Math.floor(expiresIn / 2)
  return Math.max(0, expiresIn - lead)
}
