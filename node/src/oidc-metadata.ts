import type { KeycloakConfig } from './config.js'

/** The set of OIDC endpoint URLs of a Keycloak realm. */
export interface OidcEndpoints {
  readonly issuer: string
  readonly token: string
  readonly authorization: string
  readonly introspection: string
  readonly endSession: string
  readonly jwks: string
}

/**
 * The realm as Keycloak writes it in the issuer — its UTF-8 bytes with `A-Z a-z 0-9 - . _ ~ '` kept and every other
 * byte as `%XX` (uppercase hex). Measured on Keycloak 26.6: realm `my realm` has `iss` `…/realms/my%20realm`, `s'`
 * stays `s'`, `%2e%2e` becomes `%252e%252e`. The admin path segment is a different rule (it encodes `'`) — do not
 * merge the two. An unpaired surrogate has no UTF-8 encoding; `TextEncoder` writes it as U+FFFD, as the URL parser did.
 */
function realmSegment(realm: string): string {
  let out = ''
  for (const byte of new TextEncoder().encode(realm)) {
    const ch = String.fromCharCode(byte)
    out += /^[A-Za-z0-9\-._~']$/.test(ch)
      ? ch
      : `%${byte.toString(16).toUpperCase().padStart(2, '0')}`
  }
  return out
}

/**
 * Assembles the endpoints by the `{serverUrl}/realms/{realm}` convention (no network call). The realm is a realm
 * NAME and is percent-encoded the way Keycloak writes it in the issuer, so a pre-encoded value is encoded again.
 *
 * When the object also carries a `frontendUrl` (a {@link KeycloakConfig} from `defineConfig` does when it is set),
 * `issuer` and `authorization` are built on it instead; `token`, `introspection`, `endSession` (the back-channel
 * logout the SDK POSTs to) and `jwks` stay on `serverUrl`. An unset or exactly `""` `frontendUrl` means `serverUrl`.
 * The values are used as given — pass a config from `defineConfig` for the checked, canonical form.
 */
export function oidcEndpoints(config: Pick<KeycloakConfig, 'serverUrl' | 'realm'>): OidcEndpoints
/**
 * Assembles the endpoints like the overload above, from an object that names `frontendUrl` — the public URL Keycloak
 * writes in `iss`. `issuer` and `authorization` are built on it; every other endpoint stays on `serverUrl`.
 */
export function oidcEndpoints(
  config: Pick<KeycloakConfig, 'serverUrl' | 'realm' | 'frontendUrl'>,
): OidcEndpoints
export function oidcEndpoints(
  config: Pick<KeycloakConfig, 'serverUrl' | 'realm' | 'frontendUrl'>,
): OidcEndpoints {
  const segment = realmSegment(config.realm)
  // 백채널 바탕(serverUrl)과 브라우저 · iss 바탕(frontendUrl)을 가른다 — 백채널 엔드포인트는 절대 frontend issuer 에서
  // 파생하지 않는다(등록부 public-internal-url-split-absent). 오버로드 하나가 frontendUrl 을 타입에 싣지 않으므로 JS 호출자의
  // null 도 미지정으로 본다.
  const backChannel = `${config.serverUrl}/realms/${segment}`
  const frontend = config.frontendUrl
  const issuer =
    frontend === undefined || frontend === null || frontend === ''
      ? backChannel
      : `${frontend}/realms/${segment}`
  const base = `${backChannel}/protocol/openid-connect`
  return {
    issuer,
    token: `${base}/token`,
    authorization: `${issuer}/protocol/openid-connect/auth`,
    introspection: `${base}/token/introspect`,
    endSession: `${base}/logout`,
    jwks: `${base}/certs`,
  }
}
