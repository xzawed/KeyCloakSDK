import { Agent, EnvHttpProxyAgent } from 'undici'
import type { KeycloakTlsConfig } from './config.js'
import { KeycloakConfigError } from './errors.js'
import { identified } from './user-agent.js'

/**
 * Whether the application turned on Node's own proxy switch — `NODE_USE_ENV_PROXY=1` or `--use-env-proxy`. Node applies
 * it to its global dispatcher only, and every SDK request carries this pool instead, so the SDK reads the switch itself
 * (which also makes it work on a Node 22 that predates it).
 */
export function envProxyEnabled(
  env: Record<string, string | undefined> = process.env,
  execArgv: readonly string[] = process.execArgv,
): boolean {
  return (
    env['NODE_USE_ENV_PROXY'] === '1' ||
    [...execArgv, ...(env['NODE_OPTIONS'] ?? '').split(/\s+/)].includes('--use-env-proxy')
  )
}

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
  readonly #agent: Agent | EnvHttpProxyAgent
  #closed?: Promise<void>

  /**
   * `tls` (registry `http-tls-client-injection-absent`) goes to the connect options of every socket this pool opens —
   * only the fields that were given, so an unset `ca` keeps Node's default trust and an unset identity sends no
   * client certificate. A given `ca` replaces the default trust anchors (Node `tls.connect` semantics); certificate
   * and hostname verification stay on.
   *
   * With {@link envProxyEnabled} the pool follows `HTTP_PROXY` · `HTTPS_PROXY` · `NO_PROXY`. Without it they are ignored,
   * as 1.x always did — a variable alone must not start sending an existing client's secret through another host. The
   * TLS settings are for Keycloak: they go inside the tunnel (`requestTls`), never to an `https:` proxy (`proxyTls`).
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
    if (!envProxyEnabled()) {
      this.#agent = new Agent({ connect })
      return
    }
    try {
      this.#agent = new EnvHttpProxyAgent({
        connect,
        requestTls: connect,
        proxyTls: { timeout: connectTimeoutMs },
      })
    } catch {
      // 원인을 달지 않는다 — `ERR_INVALID_URL` 은 `input` 에 프록시 URL(자격증명 포함)을 싣는다.
      throw new KeycloakConfigError('HTTP_PROXY or HTTPS_PROXY is not a usable proxy URL')
    }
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
