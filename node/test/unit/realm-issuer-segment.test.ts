/**
 * Realm issuer segment. Keycloak 26.6 writes the realm in `iss` (= discovery `issuer`) as its UTF-8 bytes with
 * `A-Z a-z 0-9 - . _ ~ '` kept and every other byte as `%XX`, uppercase hex (measured). The issuer and every OIDC
 * URL derive from that segment; the validator compares `iss` with the same string. The realm is a NAME — a
 * pre-encoded value is encoded again.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { exportJWK, generateKeyPair, SignJWT } from 'jose'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { KeycloakClient, KeycloakTokenValidationError } from '../../src/index.js'
import { oidcEndpoints } from '../../src/oidc-metadata.js'
import { discoveryDocument, tokenResponse } from './fake-idp.js'

/** Built from code points so the source holds no non-ASCII or invisible character. */
const E_ACUTE = String.fromCodePoint(0xe9)
const GRIN = String.fromCodePoint(0x1f600)
const TAB = String.fromCodePoint(0x09)

const TABLE: ReadonlyArray<readonly [string, string]> = [
  ['x.y', 'x.y'],
  ['my realm', 'my%20realm'],
  [`r~${E_ACUTE}`, 'r~%C3%A9'],
  ["s'", "s'"],
  ['%2e%2e', '%252e%252e'],
  ['a/b', 'a%2Fb'],
  [`e${GRIN}`, 'e%F0%9F%98%80'],
  [`t${TAB}x`, 't%09x'],
]

describe('realm issuer segment — oidcEndpoints', () => {
  it.each(TABLE)('realm_issuer_segment %j → %s', (realm, seg) => {
    const server = 'https://kc.example.com'
    const ep = oidcEndpoints({ serverUrl: server, realm })
    const issuer = `${server}/realms/${seg}`
    const oc = `${issuer}/protocol/openid-connect`
    expect(ep.issuer).toBe(issuer)
    expect(ep.token).toBe(`${oc}/token`)
    expect(ep.jwks).toBe(`${oc}/certs`)
    expect(ep.authorization).toBe(`${oc}/auth`)
    expect(ep.introspection).toBe(`${oc}/token/introspect`)
    expect(ep.endSession).toBe(`${oc}/logout`)
  })
})

describe('realm issuer segment — wire', () => {
  let server: Server
  let origin = ''
  /** The raw request target of every request, in order. */
  const targets: string[] = []
  let jwks: unknown = { keys: [] }
  /** The SEG the stub answers for; other realms' paths are 404. */
  const SEGS = ['my%20realm', '%252e%252e']

  beforeAll(async () => {
    server = createServer((req, res) => {
      const target = req.url ?? ''
      targets.push(target)
      req.resume()
      req.on('end', () => {
        for (const seg of SEGS) {
          const issuer = `${origin}/realms/${seg}`
          const base = `/realms/${seg}`
          if (target === `${base}/.well-known/openid-configuration`) {
            res.writeHead(200, { 'content-type': 'application/json' })
            res.end(JSON.stringify(discoveryDocument(issuer)))
            return
          }
          if (target === `${base}/protocol/openid-connect/token`) {
            res.writeHead(200, { 'content-type': 'application/json' })
            res.end(tokenResponse(`tok-${seg}`))
            return
          }
          if (target === `${base}/protocol/openid-connect/certs`) {
            res.writeHead(200, { 'content-type': 'application/json' })
            res.end(JSON.stringify(jwks))
            return
          }
        }
        res.writeHead(404)
        res.end()
      })
    })
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
    origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
  })

  afterAll(async () => {
    await new Promise<void>((resolve) => server.close(() => resolve()))
  })

  const client = (realm: string): KeycloakClient =>
    KeycloakClient.create({ serverUrl: origin, realm, clientId: 'app', clientSecret: 's' })

  it.each([
    ['my realm', 'my%20realm'],
    ['%2e%2e', '%252e%252e'],
  ])(
    'realm_issuer_segment client_credentials for %j discovers and posts under /realms/%s',
    async (realm, seg) => {
      targets.length = 0
      const kc = client(realm)
      try {
        const ts = await kc.auth.clientCredentialsToken()
        expect(ts.accessToken).toBe(`tok-${seg}`)
      } finally {
        await kc.close()
      }
      expect(targets).toEqual([
        `/realms/${seg}/.well-known/openid-configuration`,
        `/realms/${seg}/protocol/openid-connect/token`,
      ])
    },
  )

  it('realm_issuer_segment validate fetches /realms/my%20realm certs and pins iss to the encoded issuer', async () => {
    const kp = await generateKeyPair('RS256')
    const jwk = await exportJWK(kp.publicKey)
    jwks = { keys: [{ ...jwk, kid: 'k1', use: 'sig', alg: 'RS256' }] }
    const sign = (iss: string): Promise<string> =>
      new SignJWT({ typ: 'Bearer', sub: 'u', aud: 'app' })
        .setProtectedHeader({ alg: 'RS256', kid: 'k1' })
        .setIssuedAt()
        .setIssuer(iss)
        .setExpirationTime('5m')
        .sign(kp.privateKey)
    targets.length = 0
    const kc = client('my realm')
    try {
      const ok = await kc.auth.validate(await sign(`${origin}/realms/my%20realm`))
      expect(ok.issuer).toBe(`${origin}/realms/my%20realm`)
      await expect(
        kc.auth.validate(await sign(`${origin}/realms/my realm`)),
      ).rejects.toBeInstanceOf(KeycloakTokenValidationError)
    } finally {
      await kc.close()
    }
    expect(targets).toEqual(['/realms/my%20realm/protocol/openid-connect/certs'])
  })
})
