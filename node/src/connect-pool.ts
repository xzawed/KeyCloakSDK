import { Agent } from 'undici'
import type { KeycloakTlsConfig } from './config.js'
import { identified } from './user-agent.js'

/**
 * The connection pool one SDK client owns, built with `connectTimeoutMs` as its connect timeout (registry
 * `node-connect-timeout-unused`). `AuthClient` holds one for its grants, introspection, logout and JWKS fetches, and
 * `AdminClient` one for its facade requests and the admin-client of `raw()`; each closes its own in `close()`.
 *
 * In undici "connect" is the TCP connect and, for `https:`, the TLS handshake — the connect timer is cleared on
 * `secureConnect`. A connect that does not complete in time fails with `UND_ERR_CONNECT_TIMEOUT` in the cause chain,
 * which `isTransportError` already classifies as transport. `readTimeoutMs` still bounds the whole exchange from send:
 * every fetch keeps its own `AbortSignal.timeout`.
 *
 * ⚠️ Requests still go through the global (built-in) `fetch`; only `Agent` comes from the `undici` package — the
 * error shapes and the bounded body readers were measured against the built-in fetch (Node 22.18 fetch accepts an
 * undici 7 `Agent` as its `dispatcher`, `test/unit/connect-timeout.test.ts`).
 *
 * ⚠️ undici's types stay out of the emitted `.d.ts`: the agent is an ECMAScript private field, which a declaration
 * emits as `#private`, and {@link ConnectPool.init} returns the caller's own type. `dispatcher` is not in the DOM
 * `RequestInit` typing, so the spread adds it without naming it in a type.
 */
export class ConnectPool {
  readonly #agent: Agent
  #closed?: Promise<void>

  /**
   * `tls` (registry `http-tls-client-injection-absent`) goes to the connect options of every socket this pool opens —
   * only the fields that were given, so an unset `ca` keeps Node's default trust and an unset identity sends no
   * client certificate. A given `ca` replaces the default trust anchors (Node `tls.connect` semantics); certificate
   * and hostname verification stay on.
   */
  constructor(connectTimeoutMs: number, tls?: KeycloakTlsConfig) {
    const connect: {
      timeout: number
      ca?: string | Buffer | Array<string | Buffer>
      cert?: string | Buffer
      key?: string | Buffer
    } = { timeout: connectTimeoutMs }
    if (tls?.ca !== undefined)
      connect.ca = typeof tls.ca === 'string' || Buffer.isBuffer(tls.ca) ? tls.ca : [...tls.ca]
    if (tls?.cert !== undefined) connect.cert = tls.cert
    if (tls?.key !== undefined) connect.key = tls.key
    this.#agent = new Agent({ connect })
  }

  /** `init` with this pool as the fetch `dispatcher` and the SDK's `User-Agent` — a new object; `init` is not changed. */
  init<T extends RequestInit>(init: T): T {
    return { ...identified(init), dispatcher: this.#agent }
  }

  /**
   * Closes the pool: idle connections are dropped and a request made through it afterwards fails at once (undici
   * `UND_ERR_DESTROYED`, a transport failure). Idempotent — undici's second `close()` rejects, so the first one's
   * promise is kept and returned again.
   */
  close(): Promise<void> {
    this.#closed ??= this.#agent.close()
    return this.#closed
  }
}
