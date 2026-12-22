/**
 * The caller's `AbortSignal` on the auth lane (`AuthClient`'s five network methods).
 *
 * openid-client 6.9.1 takes no per-call signal for a grant or introspection — it hands `[customFetch]` its own timeout
 * signal only, and the SDK sets that timeout to 0 (`tokenEndpointFetch`). The `Configuration` is one per client, so a
 * per-call signal cannot live on it either. The method therefore runs the library call inside {@link withCallerSignal},
 * and `tokenEndpointFetch` joins {@link callerSignal} with its own deadline — scoped to that one call through
 * `AsyncLocalStorage`, so a concurrent call on the same client is not cancelled with it
 * (`test/unit/auth-caller-signal.test.ts`).
 *
 * ⚠️ Only the request to the IdP is cancelled. The JWKS fetch behind an id_token check is not given the signal: a
 * stamped forced refetch must run to completion whatever the caller cancels (`.claude/rules/security.md`).
 */
import { AsyncLocalStorage } from 'node:async_hooks'

/** Options of one auth call. */
export interface CallOptions {
  /**
   * Cancels the call. If it is already aborted nothing is sent; if it aborts while the request is in flight the request
   * is closed. Either way the call rejects with the signal's own `reason` (an `AbortError` `DOMException` unless the
   * caller gave one), not with a `KeycloakTransportError` — the SDK's own `readTimeoutMs` still ends in that error.
   */
  signal?: AbortSignal
}

const scope = new AsyncLocalStorage<AbortSignal>()

/**
 * Runs `fn` with `signal` as the caller signal of the fetches it starts. An already aborted signal throws its reason
 * before `fn` runs. Without a signal `fn` runs as it is.
 */
export async function withCallerSignal<T>(
  signal: AbortSignal | undefined,
  fn: () => Promise<T>,
): Promise<T> {
  if (signal === undefined) return fn()
  signal.throwIfAborted()
  return scope.run(signal, fn)
}

/** The caller signal of the call this fetch belongs to — `undefined` outside {@link withCallerSignal}. */
export function callerSignal(): AbortSignal | undefined {
  return scope.getStore()
}

/** The signal of a request the SDK sends itself (logout): its own `ms` deadline, joined with the caller's signal if any. */
export function deadlineSignal(ms: number, caller: AbortSignal | undefined): AbortSignal {
  const own = AbortSignal.timeout(ms)
  return caller === undefined ? own : AbortSignal.any([own, caller])
}

/**
 * What a failed call throws: the signal's reason when the failure `e` **is** the caller's abort — the reason itself or a
 * link of its cause chain (at most 8, as `transportInChain`; openid-client wraps a fetch rejection in
 * `ClientError({ cause })`) — else `wrapped()`, the lane's SDK error.
 *
 * ⚠️ Not `signal.aborted` alone: a caller that aborts after the SDK's own deadline rejected the fetch, or after a 400
 * `invalid_grant` was buffered, would turn that failure into its own reason (`test/unit/call-signal.test.ts`).
 */
export function abortedOr(
  signal: AbortSignal | undefined,
  e: unknown,
  wrapped: () => unknown,
): unknown {
  if (signal?.aborted !== true) return wrapped()
  const reason: unknown = signal.reason
  let link: unknown = e
  for (let depth = 0; depth < 8; depth += 1) {
    if (link === reason) return reason
    if (!(link instanceof Error)) break
    link = link.cause
  }
  return wrapped()
}
