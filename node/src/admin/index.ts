import KcAdminClient from '@keycloak/keycloak-admin-client'
import type { CallOptions } from '../call-signal.js'
import { requireRealm, revalidateForAdmin, type KeycloakConfig } from '../config.js'
import { ConnectPool } from '../connect-pool.js'
import { sendableBearer, type TokenProvider } from '../token-provider.js'
import { call } from './call.js'
import { ClientsResource } from './clients.js'
import { GroupsResource } from './groups.js'
import type { AdminHttp } from './http.js'
import { RealmsResource } from './realms.js'
import { RolesResource } from './roles.js'
import { UsersResource } from './users.js'

export { UsersResource } from './users.js'
export { ClientsResource } from './clients.js'
export { RealmsResource } from './realms.js'
export { RolesResource } from './roles.js'
export { GroupsResource } from './groups.js'

/** The five resource accessors of the admin facade — what {@link AdminClient.withOptions} returns. */
export interface AdminResources {
  readonly users: UsersResource
  readonly clients: ClientsResource
  readonly realms: RealmsResource
  readonly roles: RolesResource
  readonly groups: GroupsResource
}

/** Options of the admin calls made through {@link AdminClient.withOptions}. */
export interface AdminOptions extends CallOptions {
  /**
   * The realm whose users, clients, roles and groups the calls administer; `undefined` is the configured realm. Only the
   * realm in the request path changes: the token still comes from the client's own token provider (the configured
   * realm), so that service account needs admin rights in this realm too — a client in the `master` realm can be given
   * them for any realm. `realms` is not bound to a realm and is the same either way.
   *
   * ⚠️ Pass a realm name your application chose, never one taken from a request: the service account's rights decide what
   * the server allows, and with a `master` account that is every realm.
   */
  realm?: string
}

function resources(http: AdminHttp, realm: string): AdminResources {
  return {
    users: new UsersResource(http, realm),
    clients: new ClientsResource(http, realm),
    realms: new RealmsResource(http),
    roles: new RolesResource(http, realm),
    groups: new GroupsResource(http, realm),
  }
}

/**
 * Entry point of the Admin API facade. Exposes the resource accessors
 * ({@link users}/{@link clients}/{@link realms}/{@link roles}/{@link groups}) and the escape hatch {@link raw}
 * (the official `@keycloak/keycloak-admin-client`).
 *
 * ⚠️ The facade's five resources do not call admin-client methods — they themselves send the same requests
 * admin-client sends (`http.ts`). admin-client 26.8 reads the body of a non-2xx response whole (`fetchWithError`)
 * and reads a write's 2xx body to its end too (`parseResponse`), whereas the facade drains an error body only up to
 * 1 MiB and does not read a write's 2xx body. That they are the same requests is checked on the wire by
 * `test/unit/admin-response-body.test.ts` against the delegating code from before the fix — run it on every
 * admin-client bump.
 *
 * Coupling rule: admin does not depend on the auth module — it receives tokens through core's
 * {@link TokenProvider} interface (the only glue). The facade injects a caching client-credentials provider, and
 * that provider re-authenticates with client_credentials on expiry (it does not delegate to admin-client's
 * built-in TokenManager — on expiry that path only tries refresh_token, so it fails permanently under
 * client-credentials).
 *
 * `admin.test.ts` verifies the constructor arguments and the token wiring with admin-client mocked; the
 * integration tests verify the real calls.
 */
export class AdminClient {
  readonly users: UsersResource
  readonly clients: ClientsResource
  readonly realms: RealmsResource
  readonly roles: RolesResource
  readonly groups: GroupsResource
  readonly #kc: KcAdminClient
  readonly #realm: string
  readonly #http: AdminHttp

  private constructor(kc: KcAdminClient, http: AdminHttp, realm: string) {
    this.#kc = kc
    this.#http = http
    this.#realm = realm
    const { users, clients, realms, roles, groups } = resources(http, realm)
    this.users = users
    this.clients = clients
    this.realms = realms
    this.roles = roles
    this.groups = groups
  }

  /**
   * Creates the admin-client, registers `tokenProvider` and then obtains the initial token. It injects the read
   * timeout of `config` so admin calls never wait forever (not injected = thread-exhaustion DoS). It fails with
   * `KeycloakConfigError` before any network access when `config` fails the `defineConfig` checks (serverUrl, a
   * realm of exactly "." or "..", timeouts) — clientId and clientSecret excepted, which this path never reads:
   * `tokenProvider` authenticates. A config that did not come from `defineConfig` is checked the same way; the client
   * uses the normalised copy.
   *
   * It registers the SDK's caching {@link TokenProvider} instead of admin-client's built-in TokenManager. When the
   * access token expires, the built-in TokenManager only tries the refresh_token grant (`#refreshAccessToken`), and
   * the client_credentials grant issues no refresh_token, so **after the first token expires, every admin call
   * fails permanently with "Cannot refresh token"** (fatal for a long-lived server). The SDK provider detects
   * expiry and re-authenticates with client_credentials. And because it never calls `kc.auth()`, it also avoids at
   * the root the path where admin-client 26.7.x crashes parsing the absent refresh_token of a client_credentials
   * response with `decodeToken(undefined)`.
   */
  static async create(config: KeycloakConfig, tokenProvider: TokenProvider): Promise<AdminClient> {
    // `defineConfig` 를 거치지 않은 객체(평범한 JS 객체 · 인터페이스를 채운 TS 리터럴)도 같은 규칙을 탄다 — 전에는
    // realm ".." · serverUrl "ftp://…" 이 생성을 통과했다(실측: 첫 호출에서야 KeycloakTransportError). 정규화한 사본을 쓴다.
    const cfg = revalidateForAdmin(config)
    // 이 AdminClient 의 연결 풀 — 파사드와 `raw()` 가 함께 쓰고 `close` 가 닫는다. 연결 단계는 connectTimeoutMs 로 묶인다.
    // tls(신뢰 앵커 · 클라이언트 인증서)도 이 풀에 실린다 — 파사드와 `raw()` 가 같은 풀을 쓴다.
    const pool = new ConnectPool(cfg.connectTimeoutMs, cfg.tls)
    const kc = new KcAdminClient({
      baseUrl: cfg.serverUrl,
      realmName: cfg.realm,
      // ms 단위 — admin-client가 요청마다 AbortSignal.timeout(ms)로 적용한다.
      timeout: cfg.readTimeoutMs,
      // SSRF 하드닝: admin REST도 3xx를 따라가지 않는다. 이 경로가 가장 위험하다 — 실측에서
      // admin 요청이 302를 따라가며 **Authorization 헤더를 리다이렉트 대상까지 들고 갔고**
      // 호출은 성공으로 resolve됐다. requestOptions는 admin-client가 모든 리소스 fetch에
      // 전달한다(`fetchWithError` 가 거르지 않고 fetch 에 넘긴다 — 그래서 dispatcher 도 닿는다).
      // Java·Kotlin·Go·.NET·PHP·Rust·Ruby와 동형.
      requestOptions: pool.init({ redirect: 'manual' }),
    })
    // `raw()` 의 요청마다 admin-client는 이 provider에서 액세스 토큰을 얻는다(만료 시 provider가 재인증).
    // ⚠️ admin-client 가 그 토큰으로 헤더를 짓기 **직전**의 SDK 쪽 마지막 자리라 여기서 보낼 값으로 바꾼다
    // (`sendableBearer` — 앞뒤를 떼고, `b64token` 이 아니면 거부). 거르지 않으면 Latin-1 · 안쪽 공백은 그대로
    // 나가고, CR·LF·NUL 은 raw `TypeError` 가 토큰을 통째로 인용했고(2026-10-05), DEL·VT 는 raw
    // `TypeError: fetch failed` 였다(2026-10-29). 파사드의 요청은 `http.ts` 가 같은 함수를 지난다.
    kc.registerTokenProvider({
      getAccessToken: async () => sendableBearer(await tokenProvider.getAccessToken()),
    })
    // 초기 자격증명 검증(fail-fast) + provider 캐시 워밍. call()로 감싸 401·전송 실패가 raw fetch
    // 오류로 누출되지 않고 SDK 예외(KeycloakAdminError/KeycloakTransportError)로 변환되도록(§4 경계).
    // 보낼 수 없는 Bearer 도 여기서 거부한다 — 첫 요청까지 미루지 않는다.
    try {
      await call(async () => sendableBearer(await tokenProvider.getAccessToken()))
    } catch (e) {
      // 돌려줄 AdminClient 가 없으니 풀을 닫을 주인도 없다 — 여기서 닫는다.
      await pool.close()
      throw e
    }
    // 파사드의 목적지 — admin-client 에 준 것과 같은 값. `raw().setConfig()` 는 이것을 바꾸지 않는다.
    const http: AdminHttp = {
      serverUrl: cfg.serverUrl,
      timeoutMs: cfg.readTimeoutMs,
      tokenProvider,
      pool,
    }
    return new AdminClient(kc, http, cfg.realm)
  }

  /**
   * The same five resources with `options` applied to every call made through them:
   *
   * ```ts
   * const user = await admin.withOptions({ signal }).users.get(id)
   * const tenantUser = await admin.withOptions({ realm: 'tenant-a' }).users.get(id)
   * ```
   *
   * `options.realm` administers another realm with this client's token and connections ({@link AdminOptions.realm}). A
   * name the configuration would refuse as `realm` throws the same `KeycloakConfigError` here, before any request.
   *
   * If `options.signal` is already aborted a call sends nothing; if it aborts while the call waits for its token or its
   * request is in flight, the wait ends and the request is closed. Either way the call rejects with the signal's own
   * `reason`, not with a `KeycloakTransportError` — the read timeout still ends in that error.
   *
   * ⚠️ Aborting a write does not undo it: the server may already have applied it. A token grant is shared with the other
   * calls, so it is not cancelled. One signal covers every call made through the returned object — once it has aborted they
   * all reject, so take a new one per operation. It costs no request and holds nothing to close; {@link raw} and
   * this client's own resources are not affected.
   */
  withOptions(options: AdminOptions): AdminResources {
    const { realm = this.#realm, signal } = options
    requireRealm(realm)
    return resources({ ...this.#http, signal }, realm)
  }

  /**
   * The escape hatch for endpoints the facade does not wrap — the official admin-client itself.
   *
   * ⚠️ This path is admin-client as is, so it reads the body of a non-2xx response to its end, with no cap, into
   * `NetworkError.responseData`, and reads a write's 2xx body to its end too (unlike the facade — registry
   * `admin-response-body-unbounded`). That spot is pinned in `test/unit/admin-response-body.test.ts` by the
   * `raw()` test marked ⚠️ there. An address or request options changed with `setConfig()` apply only
   * to this path.
   */
  raw(): KcAdminClient {
    return this.#kc
  }

  /**
   * Releases admin resources: closes the connection pool this client owns — the one the facade's requests and the
   * admin-client of {@link raw} go through, bounded at connect by `connectTimeoutMs`. A request made through this
   * client afterwards fails (on the facade, with a `KeycloakTransportError`). Calling it again does nothing more.
   * Request options replaced with `raw().setConfig()` drop that pool, and requests sent with them are not affected.
   */
  async close(): Promise<void> {
    await this.#http.pool.close()
  }
}
