/**
 * frontendUrl (registry public-internal-url-split-absent) — Keycloak behind a proxy writes its public URL in `iss`
 * (`--hostname` / the realm's Frontend URL) while the backend calls an internal one. With `frontendUrl` set, the
 * expected issuer (access token and id_token, and the openid-client metadata issuer) and the authorization URL come
 * from it; token, introspection, back-channel logout, JWKS and admin still go to serverUrl. Exactly one issuer is
 * accepted — the serverUrl-derived one is refused. Unset, null or exactly "" is today's behaviour.
 *
 * The stub listens on 127.0.0.1 (serverUrl). The frontend host `kc-public.example` is never contacted — a request
 * sent there would fail to resolve, and the request log names every path the stub saw.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { exportJWK, generateKeyPair, SignJWT, type CryptoKey } from 'jose'
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { AuthClient } from '../../src/auth.js'
import { defineConfig, type KeycloakConfig } from '../../src/config.js'
import { KeycloakConfigError, KeycloakTokenValidationError } from '../../src/errors.js'
import { KeycloakClient } from '../../src/index.js'
import { oidcEndpoints } from '../../src/oidc-metadata.js'
import {
  CONFIG_SERVER_URL_CANONICAL_VECTORS,
  CONFIG_SERVER_URL_REFUSAL_REASONS,
  CONFIG_SERVER_URL_VECTORS,
} from './server-url-vectors.js'

const REALM = 'my realm'
const SEGMENT = 'my%20realm'
const CLIENT_ID = 'c'
const NONCE = 'n-1'
const FRONTEND = 'https://kc-public.example:18481'
const FRONTEND_ISSUER = `${FRONTEND}/realms/${SEGMENT}`
const OC = `/realms/${SEGMENT}/protocol/openid-connect`
const PREFIX = 'frontendUrl must be an absolute http(s) URL: '

function errorOf(fn: () => unknown): unknown {
  try {
    fn()
  } catch (e) {
    return e
  }
  return undefined
}

describe('frontendUrl — config', () => {
  const base = { serverUrl: 'http://kc-internal:8080', realm: 'r', clientId: 'c' }

  it.each([[undefined], [null], ['']])('frontendUrl unset (%j) is stored as undefined', (v) => {
    const cfg = defineConfig({ ...base, frontendUrl: v as unknown as string })
    expect(cfg.frontendUrl).toBeUndefined()
  })

  it('frontendUrl canonicalisation: HTTPS://Public.Example:443/ → https://Public.Example', () => {
    expect(defineConfig({ ...base, frontendUrl: 'HTTPS://Public.Example:443/' }).frontendUrl).toBe(
      'https://Public.Example',
    )
  })

  it.each(CONFIG_SERVER_URL_CANONICAL_VECTORS)(
    'frontendUrl canonical vectors %j → %s',
    (frontendUrl, issuer) => {
      expect(defineConfig({ ...base, frontendUrl }).frontendUrl).toBe(
        issuer.slice(0, -'/realms/r'.length),
      )
    },
  )

  it.each([['ftp://x'], ['https://user@x'], ['https://x?q']])(
    'frontendUrl refused (%s) with the pinned message, input not echoed',
    (frontendUrl) => {
      const e = errorOf(() => defineConfig({ ...base, frontendUrl }))
      expect(e).toBeInstanceOf(KeycloakConfigError)
      const message = (e as Error).message
      expect(message.startsWith(PREFIX)).toBe(true)
      expect(message).not.toContain(frontendUrl)
    },
  )

  it.each(CONFIG_SERVER_URL_VECTORS.filter(([v]) => v === 'refuse'))(
    'frontendUrl shares the serverUrl vectors: %s %j',
    (_verdict, frontendUrl) => {
      const e = errorOf(() => defineConfig({ ...base, frontendUrl }))
      expect(e).toBeInstanceOf(KeycloakConfigError)
      const message = (e as Error).message
      expect(message.startsWith(PREFIX)).toBe(true)
      expect(message).not.toContain(frontendUrl)
    },
  )

  it.each(CONFIG_SERVER_URL_REFUSAL_REASONS)(
    'frontendUrl refusal reason %j → %s',
    (frontendUrl, reason) => {
      expect(() => defineConfig({ ...base, frontendUrl })).toThrow(
        new KeycloakConfigError(`${PREFIX}${reason}`),
      )
    },
  )

  it('frontendUrl that is not a string is refused without echoing it', () => {
    expect(() => defineConfig({ ...base, frontendUrl: 42 as unknown as string })).toThrow(
      new KeycloakConfigError('frontendUrl must be a string'),
    )
  })

  it('frontendUrl is checked on the direct AuthClient path too', () => {
    const plain = {
      ...base,
      scopes: [],
      signatureAlgorithms: ['RS256'],
      frontendUrl: 'ftp://x',
    } as unknown as KeycloakConfig
    const e = errorOf(() => new AuthClient(plain))
    expect(e).toBeInstanceOf(KeycloakConfigError)
    expect((e as Error).message.startsWith(PREFIX)).toBe(true)
  })

  it('frontendUrl serialises like expectedAudience (JSON and revalidate keep it)', () => {
    const cfg = defineConfig({ ...base, clientSecret: 's', frontendUrl: FRONTEND })
    expect(JSON.parse(JSON.stringify(cfg))).toMatchObject({ frontendUrl: FRONTEND })
    expect(
      new AuthClient(cfg)
        .createAuthorizationRequest('https://app/cb')
        .url.startsWith(`${FRONTEND}/`),
    ).toBe(true)
  })
})

describe('frontendUrl — endpoints', () => {
  const server = 'http://kc-internal:8080'
  const today = {
    issuer: `${server}/realms/${SEGMENT}`,
    token: `${server}${OC}/token`,
    authorization: `${server}${OC}/auth`,
    introspection: `${server}${OC}/token/introspect`,
    endSession: `${server}${OC}/logout`,
    jwks: `${server}${OC}/certs`,
  }

  it.each([[undefined], ['']])('frontendUrl unset (%j) → endpoints identical to today', (v) => {
    expect(oidcEndpoints({ serverUrl: server, realm: REALM, frontendUrl: v })).toEqual(today)
    expect(
      oidcEndpoints(
        defineConfig({ serverUrl: server, realm: REALM, clientId: 'c', frontendUrl: v }),
      ),
    ).toEqual(today)
    expect(oidcEndpoints({ serverUrl: server, realm: REALM })).toEqual(today)
  })

  it('frontendUrl set → issuer and authorization from frontend, the rest from serverUrl', () => {
    const ep = oidcEndpoints(
      defineConfig({
        serverUrl: server,
        realm: REALM,
        clientId: 'c',
        frontendUrl: 'HTTPS://Public.Example:443/',
      }),
    )
    expect(ep).toEqual({
      ...today,
      issuer: `https://Public.Example/realms/${SEGMENT}`,
      authorization: `https://Public.Example${OC}/auth`,
    })
  })

  it('frontendUrl set on a plain object passed to oidcEndpoints', () => {
    const ep = oidcEndpoints({ serverUrl: server, realm: REALM, frontendUrl: FRONTEND })
    expect(ep.issuer).toBe(FRONTEND_ISSUER)
    expect(ep.authorization).toBe(`${FRONTEND}${OC}/auth`)
    expect(ep.token).toBe(today.token)
    expect(ep.endSession).toBe(today.endSession)
  })

  it('frontendUrl set → the authorization-request URL starts with the frontend authorization endpoint', () => {
    const auth = new AuthClient(
      defineConfig({ serverUrl: server, realm: REALM, clientId: 'c', frontendUrl: FRONTEND }),
    )
    expect(
      auth
        .createAuthorizationRequest('https://app.example/cb')
        .url.startsWith(`${FRONTEND}${OC}/auth?`),
    ).toBe(true)
  })

  it('frontendUrl unset → the authorization-request URL is the serverUrl one (today)', () => {
    const auth = new AuthClient(
      defineConfig({ serverUrl: server, realm: REALM, clientId: 'c', frontendUrl: '' }),
    )
    expect(
      auth
        .createAuthorizationRequest('https://app.example/cb')
        .url.startsWith(`${today.authorization}?`),
    ).toBe(true)
  })
})

describe('frontendUrl — wire (stub on serverUrl)', () => {
  let stub: Server
  let origin = ''
  let signer: CryptoKey
  let jwks: unknown
  let idToken = ''
  const requests: string[] = []

  beforeAll(async () => {
    const pair = await generateKeyPair('RS256')
    signer = pair.privateKey
    jwks = { keys: [{ ...(await exportJWK(pair.publicKey)), kid: 'k1', alg: 'RS256', use: 'sig' }] }
    stub = createServer((req, res) => {
      const path = req.url ?? '/'
      requests.push(`${req.method ?? ''} ${path}`)
      req.resume()
      req.on('end', () => {
        const json = (body: unknown): void => {
          res.writeHead(200, { 'content-type': 'application/json' })
          res.end(JSON.stringify(body))
        }
        if (path === `${OC}/token`) {
          return json({
            access_token: 'access',
            token_type: 'Bearer',
            expires_in: 300,
            refresh_token: 'refresh',
            ...(idToken === '' ? {} : { id_token: idToken }),
          })
        }
        if (path === `${OC}/token/introspect`) return json({ active: true, client_id: CLIENT_ID })
        if (path === `${OC}/certs`) return json(jwks)
        if (path === `${OC}/logout`) return void res.writeHead(204).end()
        res.writeHead(404).end()
      })
    })
    await new Promise<void>((resolve) => stub.listen(0, '127.0.0.1', resolve))
    origin = `http://127.0.0.1:${(stub.address() as AddressInfo).port}`
  })

  afterAll(async () => {
    await new Promise<void>((resolve) => {
      stub.closeAllConnections()
      stub.close(() => resolve())
    })
  })

  beforeEach(() => {
    requests.length = 0
    idToken = ''
  })

  function client(frontendUrl?: string): KeycloakClient {
    return KeycloakClient.create({
      serverUrl: origin,
      realm: REALM,
      clientId: CLIENT_ID,
      clientSecret: 's3cret',
      frontendUrl,
    })
  }

  function sign(iss: string, claims: Record<string, unknown>): Promise<string> {
    return new SignJWT(claims)
      .setProtectedHeader({ alg: 'RS256', kid: 'k1', typ: 'JWT' })
      .setIssuer(iss)
      .setSubject('u1')
      .setAudience(CLIENT_ID)
      .setIssuedAt()
      .setExpirationTime('1m')
      .sign(signer)
  }

  const serverIssuer = (): string => `${origin}/realms/${SEGMENT}`

  it('frontendUrl set → validate accepts iss = frontend issuer and rejects iss = serverUrl issuer', async () => {
    const auth = client(FRONTEND).auth
    const good = await sign(FRONTEND_ISSUER, { typ: 'Bearer' })
    await expect(auth.validate(good)).resolves.toMatchObject({ issuer: FRONTEND_ISSUER })
    const bad = await sign(serverIssuer(), { typ: 'Bearer' })
    await expect(auth.validate(bad)).rejects.toBeInstanceOf(KeycloakTokenValidationError)
    expect(requests).toEqual([`GET ${OC}/certs`])
  })

  it('frontendUrl unset → validate accepts iss = serverUrl issuer (today)', async () => {
    const auth = client().auth
    const good = await sign(serverIssuer(), { typ: 'Bearer' })
    await expect(auth.validate(good)).resolves.toMatchObject({ issuer: serverIssuer() })
    await expect(
      auth.validate(await sign(FRONTEND_ISSUER, { typ: 'Bearer' })),
    ).rejects.toBeInstanceOf(KeycloakTokenValidationError)
  })

  it('frontendUrl set → validateIdToken accepts the frontend issuer only', async () => {
    const auth = client(FRONTEND).auth
    const claims = { typ: 'ID', azp: CLIENT_ID }
    await expect(auth.validateIdToken(await sign(FRONTEND_ISSUER, claims))).resolves.toMatchObject({
      issuer: FRONTEND_ISSUER,
    })
    await expect(auth.validateIdToken(await sign(serverIssuer(), claims))).rejects.toBeInstanceOf(
      KeycloakTokenValidationError,
    )
  })

  it('frontendUrl set → exchangeCode posts to serverUrl and accepts an id_token with the frontend iss', async () => {
    idToken = await sign(FRONTEND_ISSUER, { nonce: NONCE, typ: 'ID', azp: CLIENT_ID })
    await expect(
      client(FRONTEND).auth.exchangeCode('code', 'https://app.example/cb', 'verifier', NONCE),
    ).resolves.toMatchObject({ idToken })
    expect(requests).toEqual([`POST ${OC}/token`, `GET ${OC}/certs`])
  })

  it('frontendUrl set → exchangeCode rejects an id_token whose iss is the serverUrl issuer', async () => {
    idToken = await sign(serverIssuer(), { nonce: NONCE, typ: 'ID', azp: CLIENT_ID })
    await expect(
      client(FRONTEND).auth.exchangeCode('code', 'https://app.example/cb', 'verifier', NONCE),
    ).rejects.toThrow(/Authorization code exchange failed/)
  })

  it('frontendUrl set → grants, introspection, logout and the admin grant go to the serverUrl host', async () => {
    const kc = client(FRONTEND)
    await expect(kc.auth.clientCredentialsToken()).resolves.toMatchObject({ accessToken: 'access' })
    await expect(kc.auth.refresh('rt')).resolves.toMatchObject({ accessToken: 'access' })
    await expect(kc.auth.introspect('tok')).resolves.toMatchObject({ active: true })
    await expect(kc.auth.logout('rt')).resolves.toBeUndefined()
    await kc.admin()
    expect(requests).toEqual([
      `POST ${OC}/token`,
      `POST ${OC}/token`,
      `POST ${OC}/token/introspect`,
      `POST ${OC}/logout`,
      `POST ${OC}/token`,
    ])
  })
})
