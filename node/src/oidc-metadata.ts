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
 */
export function oidcEndpoints(config: Pick<KeycloakConfig, 'serverUrl' | 'realm'>): OidcEndpoints {
  const issuer = `${config.serverUrl}/realms/${realmSegment(config.realm)}`
  const base = `${issuer}/protocol/openid-connect`
  return {
    issuer,
    token: `${base}/token`,
    authorization: `${base}/auth`,
    introspection: `${base}/token/introspect`,
    endSession: `${base}/logout`,
    jwks: `${base}/certs`,
  }
}
