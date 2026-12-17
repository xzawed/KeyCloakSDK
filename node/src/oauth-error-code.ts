/**
 * What a `KeycloakAuthError` carries of the IdP's OAuth `error` in `oauthError` — the rule all nine languages share
 * (java `OAuthErrorCode.carried`): a string of `[a-z_]{1,64}`, the shape of every registered OAuth and Keycloak code,
 * that overlaps the skeleton of no secret the request sent (neither contains the other; `codeSkeleton` — the secret
 * ASCII-lowercased with every character outside `[a-z_]` dropped — and an empty skeleton is not compared).
 *
 * ⚠️ `error` is response body too: an IdP (or a proxy in front of it) that echoes what it got puts the client secret,
 * the refresh token, the authorization code, the PKCE verifier or the introspected token there. The overlap withholds
 * a truncated or extended echo as well; its price is a secret that is a piece of a registered code (`client`)
 * withholding that code. An empty or absent secret is not compared — the empty string is a piece of every code.
 * Pinned by `test/unit/oauth-error-code.test.ts` and `test/unit/oauth-error-code-echo.test.ts`.
 */
import { errorBodyUnusable, errorStatusOAuthError } from './token-response-cap.js'

/**
 * The `code` of oauth4webapi's `ResponseBodyError` — what openid-client throws when the token or introspection
 * endpoint answers 4xx with a JSON body whose `error` is a non-empty string (401 included), and what the SDK's fetch
 * throws for such a body at a 2xx (`fetchTokenEndpointBounded`). Of its errors it is the only one that holds the body's
 * `error`: a 401 with a `WWW-Authenticate` challenge ends before the body is read.
 */
const RESPONSE_BODY_ERROR = 'OAUTH_RESPONSE_BODY_ERROR'

/**
 * The `code` of openid-client's "unexpected HTTP response status code" — oauth4webapi rejected a response by its status,
 * unread, with that response as the cause. At 3xx and 5xx the SDK's fetch kept the body's `error`
 * (`errorStatusOAuthError`), so the code comes from there. A `WWW-Authenticate` challenge ends before this at any status,
 * with no code, as at 4xx.
 */
const RESPONSE_IS_NOT_CONFORM = 'OAUTH_RESPONSE_IS_NOT_CONFORM'

/** The longest code carried. */
const MAX_CODE_LENGTH = 64

/**
 * `value` when it may be carried as an OAuth error code, otherwise `undefined`. Each secret in `sent` is compared as
 * the string the request sent — a JavaScript caller's non-string goes out stringified (`URLSearchParams`); `null` and
 * `undefined` were not sent.
 *
 * @internal
 */
export function carriedOAuthError(
  value: unknown,
  sent: ReadonlyArray<unknown>,
): string | undefined {
  if (typeof value !== 'string' || value.length === 0 || value.length > MAX_CODE_LENGTH) {
    return undefined
  }
  for (let i = 0; i < value.length; i += 1) {
    const c = value.charCodeAt(i)
    if ((c < 0x61 || c > 0x7a) && c !== 0x5f) return undefined // [a-z_]
  }
  for (const secret of sent) {
    if (secret === undefined || secret === null) continue
    const skeleton = codeSkeleton(String(secret))
    if (skeleton.length > 0 && (value.includes(skeleton) || skeleton.includes(value)))
      return undefined
  }
  return value
}

/**
 * What an echo that lowercases and keeps only code characters leaves of `s`: A–Z → a–z (ASCII only, so the nine
 * languages agree — a Unicode lowercase maps U+212A KELVIN SIGN to `k`), then every character outside `[a-z_]`
 * dropped. An echo that also drops code characters is a subsequence and stays unseen.
 */
function codeSkeleton(s: string): string {
  let out = ''
  for (let i = 0; i < s.length; i += 1) {
    let c = s.charCodeAt(i)
    if (c >= 0x41 && c <= 0x5a) c += 0x20 // A-Z
    if ((c >= 0x61 && c <= 0x7a) || c === 0x5f) out += String.fromCharCode(c) // [a-z_]
  }
  return out
}

/**
 * The OAuth error code an auth failure carries: the body's `error` of the `ResponseBodyError` openid-client threw, or of
 * the 3xx or 5xx response it rejected by its status — through {@link carriedOAuthError} against `sent`, every secret
 * that request carried. Any other failure carries none, and neither does a body that cannot be used — not UTF-8, an
 * unpaired surrogate escape, a member named twice (`errorBodyUnusable`; the 3xx · 5xx ones are never kept). It reads the
 * original error, before the SDK error scrubs its cause.
 *
 * @internal
 */
export function oauthErrorOf(error: unknown, sent: ReadonlyArray<unknown>): string | undefined {
  if (!(error instanceof Error)) return undefined
  const code = (error as { code?: unknown }).code
  if (code === RESPONSE_BODY_ERROR) {
    if (errorBodyUnusable((error as { response?: unknown }).response)) return undefined
    return carriedOAuthError((error as { error?: unknown }).error, sent)
  }
  if (code === RESPONSE_IS_NOT_CONFORM) {
    return carriedOAuthError(errorStatusOAuthError(error.cause), sent)
  }
  return undefined
}
