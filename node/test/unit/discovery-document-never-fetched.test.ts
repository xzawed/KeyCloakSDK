/**
 * Discovery document never fetched. Every endpoint the SDK calls — token, introspection, JWKS — is the one assembled
 * from the configured issuer (`oidcEndpoints`), as in the other eight languages. The stub's
 * `/.well-known/openid-configuration` keeps the conventional `issuer` but names `/ALT/...` endpoints (which answer
 * exactly like the real ones, so a request that went there would succeed) — or answers 500. Either way every grant,
 * introspection and the token provider must hit only the assembled paths, and `.well-known` is never requested.
 *
 * Before the fix (main 401d0a7f) node fetched the document first and posted the client secret to the endpoints it
 * named; a 500 failed every grant with `OIDC discovery failed`.
 *
 * The id_token here is ES256 under an ES256 `signatureAlgorithms` pin — openid-client checks the id_token header alg
 * against the server metadata's `id_token_signing_alg_values_supported` (RS256 when absent), so the assembled
 * metadata must carry the configured pin or a non-RS256 realm cannot exchange a code.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { exportJWK, generateKeyPair, SignJWT, type CryptoKey } from 'jose'
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { KeycloakClient } from '../../src/index.js'
import { ClientCredentialsTokenProvider } from '../../src/token-provider.js'

const REALM = 'r'
const CLIENT_ID = 'c'
const NONCE = 'n-1'
const OC = `/realms/${REALM}/protocol/openid-connect`
const WELL_KNOWN = `/realms/${REALM}/.well-known/openid-configuration`

type Mode = 'other-paths' | 'status-500'

let server: Server
let origin = ''
let mode: Mode = 'other-paths'
let idToken = ''
let signer: CryptoKey
let jwks: unknown
/** `METHOD /path` of every request, in order. */
const requests: string[] = []

function issuer(): string {
  return `${origin}/realms/${REALM}`
}

beforeAll(async () => {
  const pair = await generateKeyPair('ES256')
  signer = pair.privateKey
  jwks = { keys: [{ ...(await exportJWK(pair.publicKey)), kid: 'e1', alg: 'ES256', use: 'sig' }] }
  server = createServer((req, res) => {
    const path = new URL(req.url ?? '/', 'http://x').pathname
    requests.push(`${req.method ?? ''} ${path}`)
    req.resume()
    req.on('end', () => {
      const json = (body: unknown): void => {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(JSON.stringify(body))
      }
      if (path === WELL_KNOWN) {
        if (mode === 'status-500') {
          res.writeHead(500).end()
          return
        }
        return json({
          issuer: issuer(),
          authorization_endpoint: `${origin}/ALT/auth`,
          token_endpoint: `${origin}/ALT/token`,
          introspection_endpoint: `${origin}/ALT/introspect`,
          end_session_endpoint: `${origin}/ALT/logout`,
          jwks_uri: `${origin}/ALT/certs`,
          response_types_supported: ['code'],
          id_token_signing_alg_values_supported: ['ES256'],
          authorization_response_iss_parameter_supported: true,
        })
      }
      // The /ALT twins answer like the real endpoints — a request sent there succeeds, so only the path log tells.
      const tail = path.startsWith('/ALT/') ? path.slice('/ALT'.length) : path.slice(OC.length)
      if (path.startsWith('/ALT/') || path.startsWith(`${OC}/`)) {
        if (tail === '/token') {
          return json({
            access_token: 'access',
            token_type: 'Bearer',
            expires_in: 300,
            refresh_token: 'refresh',
            ...(idToken === '' ? {} : { id_token: idToken }),
          })
        }
        if (tail === '/token/introspect' || tail === '/introspect') {
          return json({ active: true, username: 'u1', client_id: CLIENT_ID })
        }
        if (tail === '/certs') return json(jwks)
      }
      res.writeHead(404).end()
    })
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
})

afterAll(async () => {
  await new Promise<void>((resolve) => {
    server.closeAllConnections()
    server.close(() => resolve())
  })
})

beforeEach(() => {
  requests.length = 0
  idToken = ''
})

function client(): KeycloakClient {
  return KeycloakClient.create({
    serverUrl: origin,
    realm: REALM,
    clientId: CLIENT_ID,
    clientSecret: 's3cret',
    signatureAlgorithms: ['ES256'],
  })
}

function esIdToken(): Promise<string> {
  return new SignJWT({ nonce: NONCE, typ: 'ID', azp: CLIENT_ID })
    .setProtectedHeader({ alg: 'ES256', kid: 'e1', typ: 'JWT' })
    .setIssuer(issuer())
    .setSubject('u1')
    .setAudience(CLIENT_ID)
    .setIssuedAt()
    .setExpirationTime('1m')
    .sign(signer)
}

/** Nothing but the assembled paths was requested — and at least one request was made. */
function expectOnlyAssembled(expected: readonly string[]): void {
  expect(requests).toEqual(expected)
  expect(requests.some((r) => r.includes('.well-known'))).toBe(false)
  expect(requests.some((r) => r.includes('/ALT/'))).toBe(false)
}

describe.each<[Mode]>([['other-paths'], ['status-500']])(
  'discovery document never fetched — the .well-known document %s',
  (m) => {
    beforeEach(() => {
      mode = m
    })

    it('discovery document never fetched: client_credentials posts to the assembled token endpoint', async () => {
      await expect(client().auth.clientCredentialsToken()).resolves.toMatchObject({
        accessToken: 'access',
      })
      expectOnlyAssembled([`POST ${OC}/token`])
    })

    it('discovery document never fetched: exchangeCode of an ES256 id_token under an ES256 pin uses the assembled token and JWKS endpoints', async () => {
      idToken = await esIdToken()
      await expect(
        client().auth.exchangeCode('code', 'https://app.example/cb', 'verifier', NONCE),
      ).resolves.toMatchObject({ idToken })
      expectOnlyAssembled([`POST ${OC}/token`, `GET ${OC}/certs`])
    })

    it('discovery document never fetched: refresh posts to the assembled token endpoint', async () => {
      await expect(client().auth.refresh('rt')).resolves.toMatchObject({ accessToken: 'access' })
      expectOnlyAssembled([`POST ${OC}/token`])
    })

    it('discovery document never fetched: introspect posts to the assembled introspection endpoint', async () => {
      await expect(client().auth.introspect('tok')).resolves.toMatchObject({
        active: true,
        username: 'u1',
      })
      expectOnlyAssembled([`POST ${OC}/token/introspect`])
    })

    it('discovery document never fetched: the token provider gets its token from the assembled token endpoint', async () => {
      const provider = new ClientCredentialsTokenProvider(client().auth)
      await expect(provider.getAccessToken()).resolves.toBe('access')
      expectOnlyAssembled([`POST ${OC}/token`])
    })

    it('discovery document never fetched: the admin client gets its token from the assembled token endpoint', async () => {
      await client().admin()
      expectOnlyAssembled([`POST ${OC}/token`])
    })
  },
)
