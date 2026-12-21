/**
 * `private_key_jwt` client authentication (RFC 7523 §2.2 · OIDC Core §9) — registry `client-auth-secret-post-only`,
 * slice 2. The shared nine-language brief pins every choice tested here:
 *
 * T1 every client-identifying request (three grants, introspection, logout, the token provider, admin's own grant)
 *    sends `client_assertion_type` + `client_assertion` once each, `client_id` absent or equal, no `client_secret`
 *    field and no `Authorization` header.
 * T2 the assertion verifies with the matching public key: header `alg` (+ `kid` iff configured, nothing else), claims
 *    exactly iss = sub = client_id, aud = the realm issuer as one string (the frontendUrl one when set), jti,
 *    iat = now, exp = iat + 60.
 * T3 a fresh assertion per request (different jti). T4 validation order and messages, and the secret conflict.
 * T5 no dump shows the PEM. T6 ES256 and PS256 (and the other algorithms) verify. T7 admin works without a secret.
 *
 * The committed keys carry the marker "TESTING KEY" so secret scanners stay quiet; it is swapped back in memory
 * (as in `mtls.test.ts`).
 */
import { createPrivateKey, createPublicKey, generateKeyPairSync, type KeyObject } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { format, inspect } from 'node:util'
import { compactVerify } from 'jose'
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { AdminClient } from '../../src/admin/index.js'
import { AuthClient } from '../../src/auth.js'
import {
  addClientAssertion,
  clientAssertionFields,
  clientAuthArguments,
} from '../../src/client-assertion.js'
import {
  defineConfig,
  type ClientAuthentication,
  type KeycloakConfig,
  type KeycloakConfigInput,
} from '../../src/config.js'
import { KeycloakAuthError, KeycloakConfigError } from '../../src/errors.js'
import { KeycloakClient } from '../../src/index.js'
import { ClientCredentialsTokenProvider } from '../../src/token-provider.js'

const REALM = 'r'
const CLIENT_ID = 'c'
const SECRET = 'sekret-value-9f3a'
const OC = `/realms/${REALM}/protocol/openid-connect`
const ASSERTION_TYPE = 'urn:ietf:params:oauth:client-assertion-type:jwt-bearer'

const FIXTURES = new URL('../fixtures/pkjwt/', import.meta.url)
const TLS_FIXTURES = new URL('../fixtures/tls/', import.meta.url)
const raw = (name: string, dir = FIXTURES): string => readFileSync(new URL(name, dir), 'utf8')
const unmark = (s: string): string => s.replaceAll('TESTING KEY', 'PRIVATE KEY')
const pem = (name: string): string => unmark(raw(name))

const RSA2048 = pem('rsa2048.pem')
const RSA1024 = pem('rsa1024.pem')
const EC256 = pem('ec-p256.pem')
const EC384 = pem('ec-p384.pem')
const EC521 = pem('ec-p521.pem')
const RSA_PUB = createPublicKey(raw('rsa2048-pub.pem'))
const EC256_PUB = createPublicKey(raw('ec-p256-pub.pem'))
/** A distinctive run of the PEM body — must never show up in any string form. */
const PEM_CANARY = RSA2048.split(/\r?\n/)[3]!

const MSG = {
  alg: 'private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384',
  pem: 'private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)',
  mismatch: (alg: string): string => `private_key_jwt key does not match algorithm ${alg}`,
  rsaSize: 'private_key_jwt RSA key must be at least 2048 bits',
  keyId: 'private_key_jwt keyId must not be empty',
  conflict: 'clientSecret must not be set when client authentication is private_key_jwt',
}

const PKJWT: ClientAuthentication = { method: 'private_key_jwt', privateKeyPem: RSA2048 }

interface Seen {
  readonly path: string
  readonly authorization: string | undefined
  readonly form: URLSearchParams
}

let server: Server
let origin = ''
const seen: Seen[] = []

beforeAll(async () => {
  server = createServer((req, res) => {
    const path = new URL(req.url ?? '/', 'http://x').pathname
    const parts: Buffer[] = []
    req.on('data', (d: Buffer) => parts.push(d))
    req.on('end', () => {
      seen.push({
        path,
        authorization: req.headers['authorization'],
        form: new URLSearchParams(Buffer.concat(parts).toString('utf8')),
      })
      const json = (body: unknown): void => {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(JSON.stringify(body))
      }
      if (path === `${OC}/token`) {
        return json({
          access_token: 'AT',
          token_type: 'Bearer',
          expires_in: 300,
          refresh_token: 'RT',
        })
      }
      if (path === `${OC}/token/introspect`) {
        return json({ active: true, client_id: CLIENT_ID, username: 'u1' })
      }
      if (path === `${OC}/logout`) {
        res.writeHead(204).end()
        return
      }
      if (path.startsWith('/admin/')) return json([{ realm: REALM }])
      res.writeHead(404).end()
    })
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
})

afterAll(async () => {
  server.closeAllConnections()
  await new Promise<void>((resolve) => server.close(() => resolve()))
})

beforeEach(() => {
  seen.length = 0
})

function input(extra: Partial<KeycloakConfigInput> = {}): KeycloakConfigInput {
  return { serverUrl: origin, realm: REALM, clientId: CLIENT_ID, ...extra }
}

async function withAuth<T>(i: KeycloakConfigInput, op: (a: AuthClient) => Promise<T>): Promise<T> {
  const auth = new AuthClient(defineConfig(i))
  try {
    return await op(auth)
  } finally {
    await auth.close()
  }
}

type Site = [string, string, (i: KeycloakConfigInput) => Promise<unknown>]

const SITES: Site[] = [
  [
    'client_credentials grant',
    `${OC}/token`,
    (i) => withAuth(i, (a) => a.clientCredentialsToken()),
  ],
  [
    'authorization_code grant',
    `${OC}/token`,
    (i) => withAuth(i, (a) => a.exchangeCode('code-1', 'https://app.example/cb', 'verifier-1')),
  ],
  ['refresh_token grant', `${OC}/token`, (i) => withAuth(i, (a) => a.refresh('RT-0'))],
  ['introspection', `${OC}/token/introspect`, (i) => withAuth(i, (a) => a.introspect('AT-0'))],
  ['logout', `${OC}/logout`, (i) => withAuth(i, (a) => a.logout('RT-0'))],
  [
    'token provider',
    `${OC}/token`,
    (i) => withAuth(i, (a) => new ClientCredentialsTokenProvider(a).getAccessToken()),
  ],
  [
    'admin self-grant',
    `${OC}/token`,
    async (i) => {
      const client = KeycloakClient.create(i)
      try {
        return await (await client.admin()).realms.list()
      } finally {
        await client.close()
      }
    },
  ],
]

function requestTo(path: string): Seen {
  const hits = seen.filter((s) => s.path === path)
  expect(hits).toHaveLength(1)
  return hits[0]!
}

/** T1 — the request shape. Returns the assertion it carried. */
function expectAssertionShape(s: Seen): string {
  expect(s.form.getAll('client_assertion_type')).toEqual([ASSERTION_TYPE])
  expect(s.form.getAll('client_assertion')).toHaveLength(1)
  const ids = s.form.getAll('client_id')
  expect(ids.length).toBeLessThanOrEqual(1)
  if (ids.length === 1) expect(ids[0]).toBe(CLIENT_ID)
  expect(s.form.has('client_secret')).toBe(false)
  expect(s.authorization).toBeUndefined()
  return s.form.get('client_assertion')!
}

interface Decoded {
  readonly header: Record<string, unknown>
  readonly claims: Record<string, unknown>
}

/** T2 — verifies the signature with `publicKey` (jose) and returns the decoded header and claims. */
async function verified(jwt: string, publicKey: KeyObject): Promise<Decoded> {
  const { payload, protectedHeader } = await compactVerify(jwt, publicKey)
  return {
    header: protectedHeader as Record<string, unknown>,
    claims: JSON.parse(Buffer.from(payload).toString('utf8')) as Record<string, unknown>,
  }
}

function expectClaims(d: Decoded, issuer: string): void {
  expect(Object.keys(d.claims).sort()).toEqual(['aud', 'exp', 'iat', 'iss', 'jti', 'sub'])
  expect(d.claims.iss).toBe(CLIENT_ID)
  expect(d.claims.sub).toBe(CLIENT_ID)
  expect(d.claims.aud).toBe(issuer)
  const iat = d.claims.iat as number
  expect(Number.isInteger(iat)).toBe(true)
  expect(Math.abs(iat - Math.floor(Date.now() / 1000))).toBeLessThanOrEqual(5)
  expect((d.claims.exp as number) - iat).toBe(60)
  expect(typeof d.claims.jti).toBe('string')
  expect((d.claims.jti as string).length).toBeGreaterThan(0)
}

describe('private_key_jwt — request shape and assertion on every client-identifying request', () => {
  it.each(SITES)(
    'private_key_jwt %s sends a verifiable client assertion',
    async (_site, path, run) => {
      await run(input({ clientAuthentication: PKJWT }))
      const d = await verified(expectAssertionShape(requestTo(path)), RSA_PUB)
      expect(d.header).toEqual({ alg: 'RS256' })
      expectClaims(d, `${origin}/realms/${REALM}`)
    },
  )

  it('private_key_jwt with keyId puts kid in the header (and nothing else besides alg)', async () => {
    await withAuth(input({ clientAuthentication: { ...PKJWT, keyId: 'kid-1' } }), (a) =>
      a.clientCredentialsToken(),
    )
    const d = await verified(expectAssertionShape(requestTo(`${OC}/token`)), RSA_PUB)
    expect(d.header).toEqual({ alg: 'RS256', kid: 'kid-1' })
  })

  it('private_key_jwt aud is the frontendUrl issuer when frontendUrl is set (requests still go to serverUrl)', async () => {
    const frontendUrl = 'https://public.example/auth'
    await withAuth(input({ clientAuthentication: PKJWT, frontendUrl }), (a) => a.logout('RT-0'))
    await withAuth(input({ clientAuthentication: PKJWT, frontendUrl }), (a) => a.introspect('AT'))
    for (const path of [`${OC}/logout`, `${OC}/token/introspect`]) {
      const d = await verified(expectAssertionShape(requestTo(path)), RSA_PUB)
      expectClaims(d, `${frontendUrl}/realms/${REALM}`)
    }
  })

  it('private_key_jwt two consecutive requests carry different jti (fresh assertion per request)', async () => {
    await withAuth(input({ clientAuthentication: PKJWT }), async (a) => {
      await a.clientCredentialsToken()
      await a.clientCredentialsToken()
      await a.logout('RT-0')
      await a.logout('RT-1')
    })
    const jtis = await Promise.all(
      seen.map(async (s) => (await verified(expectAssertionShape(s), RSA_PUB)).claims.jti),
    )
    expect(jtis).toHaveLength(4)
    expect(new Set(jtis).size).toBe(4)
  })

  it('private_key_jwt admin works with no secret and its facade call goes out with the granted token', async () => {
    const client = KeycloakClient.create(input({ clientAuthentication: PKJWT }))
    try {
      await expect((await client.admin()).realms.list()).resolves.toEqual([{ realm: REALM }])
    } finally {
      await client.close()
    }
    expectAssertionShape(requestTo(`${OC}/token`))
    const admin = seen.filter((s) => s.path.startsWith('/admin/'))
    expect(admin.map((s) => s.authorization)).toEqual(['Bearer AT'])
  })
})

describe('private_key_jwt — algorithms', () => {
  it.each([
    ['RS256', RSA2048, RSA_PUB],
    ['RS384', RSA2048, RSA_PUB],
    ['RS512', RSA2048, RSA_PUB],
    ['PS256', RSA2048, RSA_PUB],
    ['PS384', RSA2048, RSA_PUB],
    ['PS512', RSA2048, RSA_PUB],
    ['ES256', EC256, EC256_PUB],
    ['ES384', EC384, createPublicKey(createPrivateKey(EC384))],
  ] as const)('private_key_jwt %s produces a verifiable assertion', async (alg, key, pub) => {
    await withAuth(
      input({
        clientAuthentication: { method: 'private_key_jwt', privateKeyPem: key, algorithm: alg },
      }),
      (a) => a.clientCredentialsToken(),
    )
    const d = await verified(expectAssertionShape(requestTo(`${OC}/token`)), pub)
    expect(d.header).toEqual({ alg })
    expectClaims(d, `${origin}/realms/${REALM}`)
  })
})

describe('private_key_jwt config validation', () => {
  function configError(op: () => unknown): Error {
    try {
      op()
    } catch (e) {
      expect(e).toBeInstanceOf(KeycloakConfigError)
      return e as Error
    }
    throw new Error('expected a KeycloakConfigError')
  }
  const pk = (fields: Record<string, unknown>): KeycloakConfigInput =>
    input({
      clientAuthentication: {
        method: 'private_key_jwt',
        ...fields,
      } as unknown as ClientAuthentication,
    })

  it.each([
    ['HS256', 'HS256'],
    ['lower case', 'rs256'],
    ['none', 'none'],
    ['EdDSA', 'EdDSA'],
    ['empty', ''],
    ['a number', 256],
  ])('private_key_jwt rule 1 — algorithm %s is refused', (_n, algorithm) => {
    const e = configError(() => defineConfig(pk({ privateKeyPem: RSA2048, algorithm })))
    expect(e.message).toBe(MSG.alg)
  })

  it('private_key_jwt rule order — unsupported algorithm AND garbage PEM gives the algorithm message', () => {
    const e = configError(() => defineConfig(pk({ privateKeyPem: 'garbage', algorithm: 'HS256' })))
    expect(e.message).toBe(MSG.alg)
  })

  it.each([
    ['PKCS#1 RSA PRIVATE KEY', pem('rsa2048-pkcs1.pem')],
    ['ENCRYPTED PRIVATE KEY', pem('rsa2048-encrypted.pem')],
    ['a public key', raw('rsa2048-pub.pem')],
    ['a certificate', raw('client.pem', TLS_FIXTURES)],
    [
      'SEC1 EC PRIVATE KEY',
      createPrivateKey(EC256).export({ format: 'pem', type: 'sec1' }).toString(),
    ],
    ['garbage', 'not a pem at all'],
    ['empty', ''],
    [
      'a PKCS#8 label around a broken body',
      '-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n',
    ],
    ['two PRIVATE KEY blocks', RSA2048 + EC256],
    ['text before the block', `key:\n${RSA2048}`],
    ['text after the block', `${RSA2048}trailing`],
    ['a second END line after the block', `${RSA2048}-----END PRIVATE KEY-----\n`],
    ['text and an END line after the block', `${RSA2048}garbage\n-----END PRIVATE KEY-----`],
    ['a Buffer', Buffer.from(RSA2048)],
    ['missing', undefined],
  ])('private_key_jwt rule 2 — %s is refused without echoing it', (_n, privateKeyPem) => {
    const e = configError(() => defineConfig(pk({ privateKeyPem })))
    expect(e.message).toBe(MSG.pem)
    expect(e.cause).toBeUndefined()
    expect(inspect(e, { depth: 5 })).not.toContain(PEM_CANARY)
  })

  it.each([
    ['RS256', EC256],
    ['PS256', EC256],
    ['ES256', RSA2048],
    ['ES256', EC384],
    ['ES384', EC256],
    ['ES256', EC521],
    ['ES384', EC521],
    ['ES256', RSA1024],
  ])(
    'private_key_jwt rule 3 — %s with a key of another type or curve is refused',
    (algorithm, privateKeyPem) => {
      const e = configError(() => defineConfig(pk({ privateKeyPem, algorithm })))
      expect(e.message).toBe(MSG.mismatch(algorithm))
    },
  )

  it.each([
    ['Ed25519', 'RS256'],
    ['X25519', 'ES256'],
    ['RSASSA-PSS-only', 'PS256'],
  ] as const)(
    'private_key_jwt rule 3 — a valid PKCS#8 key of another family (%s) does not match %s',
    (family, algorithm) => {
      const e = configError(() =>
        defineConfig(pk({ privateKeyPem: otherFamilyPkcs8(family), algorithm })),
      )
      expect(e.message).toBe(MSG.mismatch(algorithm))
    },
  )

  it('private_key_jwt rule 1 — ES512 is not in the allowlist, even with a P-521 key', () => {
    const e = configError(() => defineConfig(pk({ privateKeyPem: EC521, algorithm: 'ES512' })))
    expect(e.message).toBe(MSG.alg)
  })

  it('private_key_jwt rule 2 — whitespace around the one block is trimmed, not refused', () => {
    const cfg = defineConfig(pk({ privateKeyPem: `\n  \t${RSA2048}\r\n\n  ` }))
    expect(cfg.clientAuthentication).toEqual({ method: 'private_key_jwt', algorithm: 'RS256' })
  })

  it.each(['RS256', 'PS512'])(
    'private_key_jwt rule 4 — a 1024-bit RSA key is refused for %s',
    (algorithm) => {
      const e = configError(() => defineConfig(pk({ privateKeyPem: RSA1024, algorithm })))
      expect(e.message).toBe(MSG.rsaSize)
    },
  )

  it('private_key_jwt rule 5 — an empty keyId is refused', () => {
    const e = configError(() => defineConfig(pk({ privateKeyPem: RSA2048, keyId: '' })))
    expect(e.message).toBe(MSG.keyId)
  })

  it('private_key_jwt rule 5 — a keyId that is not a string is refused', () => {
    const e = configError(() => defineConfig(pk({ privateKeyPem: RSA2048, keyId: 7 })))
    expect(e.message).toBe('private_key_jwt keyId must be a string')
  })

  it('private_key_jwt rule order — a 1024-bit key under ES256 is a mismatch, not a size error', () => {
    const e = configError(() => defineConfig(pk({ privateKeyPem: RSA1024, algorithm: 'ES256' })))
    expect(e.message).toBe(MSG.mismatch('ES256'))
  })

  it('private_key_jwt rule order — key errors come before the keyId check', () => {
    const e = configError(() => defineConfig(pk({ privateKeyPem: RSA1024, keyId: '' })))
    expect(e.message).toBe(MSG.rsaSize)
  })

  it('private_key_jwt with a clientSecret (even empty) is a config error that echoes neither', () => {
    for (const clientSecret of [SECRET, '']) {
      const e = configError(() =>
        defineConfig(input({ clientSecret, clientAuthentication: PKJWT })),
      )
      expect(e.message).toBe(MSG.conflict)
      expect(inspect(e, { depth: 5 })).not.toContain(SECRET)
      expect(inspect(e, { depth: 5 })).not.toContain(PEM_CANARY)
    }
  })

  it('private_key_jwt key rules come before the secret conflict', () => {
    const e = configError(() =>
      defineConfig(pk({ privateKeyPem: RSA2048, algorithm: 'HS256', clientSecret: SECRET })),
    )
    expect(e.message).toBe(MSG.alg)
    const e2 = configError(() =>
      defineConfig({ ...pk({ privateKeyPem: 'x' }), clientSecret: SECRET }),
    )
    expect(e2.message).toBe(MSG.pem)
  })

  it('private_key_jwt with a clientSecret on the direct AuthClient and AdminClient.create paths', async () => {
    const cfg = {
      ...defineConfig(input({ clientAuthentication: PKJWT })),
      clientSecret: SECRET,
    } as KeycloakConfig
    expect(() => new AuthClient(cfg)).toThrow(new KeycloakConfigError(MSG.conflict))
    await expect(
      AdminClient.create(cfg, { getAccessToken: () => Promise.resolve('AT') }),
    ).rejects.toThrow(new KeycloakConfigError(MSG.conflict))
  })

  it('private_key_jwt config without a PEM on the direct path (a hand-built config) is refused', () => {
    const cfg = {
      ...defineConfig(input()),
      clientAuthentication: { method: 'private_key_jwt', algorithm: 'RS256' },
    } as unknown as KeycloakConfig
    expect(() => new AuthClient(cfg)).toThrow(new KeycloakConfigError(MSG.pem))
  })

  it('private_key_jwt config defaults to RS256, keeps keyId, holds no PEM and is frozen', () => {
    const cfg = defineConfig(input({ clientAuthentication: PKJWT }))
    expect(cfg.clientAuthentication).toEqual({ method: 'private_key_jwt', algorithm: 'RS256' })
    expect(Object.isFrozen(cfg.clientAuthentication)).toBe(true)
    expect(cfg.clientAuthentication).not.toHaveProperty('privateKeyPem')
    const withKid = defineConfig(
      input({ clientAuthentication: { ...PKJWT, algorithm: 'PS384', keyId: 'k1' } }),
    )
    expect(withKid.clientAuthentication).toEqual({
      method: 'private_key_jwt',
      algorithm: 'PS384',
      keyId: 'k1',
    })
    // null algorithm / keyId are unset, as for the other optional settings.
    const nulls = defineConfig(pk({ privateKeyPem: RSA2048, algorithm: null, keyId: null }))
    expect(nulls.clientAuthentication).toEqual({ method: 'private_key_jwt', algorithm: 'RS256' })
  })

  it('private_key_jwt config passes revalidation unchanged (new AuthClient · AdminClient.create)', async () => {
    const cfg = defineConfig(input({ clientAuthentication: PKJWT }))
    const auth = new AuthClient(cfg)
    await auth.close()
    const admin = await AdminClient.create(cfg, { getAccessToken: () => Promise.resolve('AT') })
    await admin.close()
  })
})

describe('private_key_jwt masking', () => {
  it('private_key_jwt config dumps show the method but never the PEM', () => {
    const cfg = defineConfig(input({ clientAuthentication: { ...PKJWT, keyId: 'kid-1' } }))
    const forms = [
      JSON.stringify(cfg),
      inspect(cfg, { depth: Infinity, showHidden: true }),
      format('%o', cfg),
      String(cfg),
      JSON.stringify(cfg.clientAuthentication),
      inspect(cfg.clientAuthentication, { depth: Infinity, showHidden: true }),
      format('%o', cfg.clientAuthentication),
      String(cfg.clientAuthentication),
    ]
    for (const s of forms) expect(s).not.toContain(PEM_CANARY)
    expect(JSON.parse(JSON.stringify(cfg)).clientAuthentication).toEqual({
      method: 'private_key_jwt',
      algorithm: 'RS256',
      keyId: 'kid-1',
    })
    expect(inspect(cfg, { depth: 5 })).toContain("method: 'private_key_jwt'")
  })

  it('private_key_jwt clients dump without the PEM', async () => {
    const client = KeycloakClient.create(input({ clientAuthentication: PKJWT }))
    try {
      const admin = await client.admin()
      for (const target of [client, client.auth, admin]) {
        expect(inspect(target, { depth: Infinity, showHidden: true })).not.toContain(PEM_CANARY)
        expect(format('%o', target)).not.toContain(PEM_CANARY)
        expect(String(target)).not.toContain(PEM_CANARY)
      }
    } finally {
      await client.close()
    }
  })
})

describe('private_key_jwt mode dispatch (kept out of the auth.ts network boundary)', () => {
  const ISSUER = 'https://kc.example/realms/r'
  const TLS_MARK = 'tls-client-auth-hook'
  const tls = (): string => TLS_MARK

  it('private_key_jwt clientAuthArguments — unset gives no argument, tls_client_auth the library hook', () => {
    expect(clientAuthArguments(undefined, CLIENT_ID, ISSUER, tls)).toEqual([])
    expect(clientAuthArguments({ method: 'tls_client_auth' }, CLIENT_ID, ISSUER, tls)).toEqual([
      TLS_MARK,
    ])
  })

  it('private_key_jwt clientAuthArguments — the hook signs a fresh assertion into the form', async () => {
    const auth = defineConfig(input({ clientAuthentication: PKJWT })).clientAuthentication
    const args = clientAuthArguments(auth, CLIENT_ID, ISSUER, tls)
    expect(args).toHaveLength(1)
    const hook = args[0] as (as: unknown, client: unknown, body: URLSearchParams) => Promise<void>
    const body = new URLSearchParams({ grant_type: 'client_credentials' })
    await hook({}, {}, body)
    expect(body.get('client_id')).toBe(CLIENT_ID)
    expect(body.get('client_assertion_type')).toBe(ASSERTION_TYPE)
    expectClaims(await verified(body.get('client_assertion')!, RSA_PUB), ISSUER)
  })

  it('private_key_jwt addClientAssertion — leaves the form alone unless the mode is private_key_jwt', async () => {
    for (const auth of [undefined, { method: 'tls_client_auth' } as const]) {
      const body = new URLSearchParams({ client_id: CLIENT_ID, refresh_token: 'RT' })
      await addClientAssertion(body, auth, CLIENT_ID, ISSUER)
      expect([...body.keys()]).toEqual(['client_id', 'refresh_token'])
    }
    const body = new URLSearchParams({ client_id: CLIENT_ID, refresh_token: 'RT' })
    const auth = defineConfig(input({ clientAuthentication: PKJWT })).clientAuthentication
    await addClientAssertion(body, auth, CLIENT_ID, ISSUER)
    expect(body.getAll('client_id')).toEqual([CLIENT_ID])
    expect(body.get('client_assertion_type')).toBe(ASSERTION_TYPE)
    expectClaims(await verified(body.get('client_assertion')!, RSA_PUB), ISSUER)
  })
})

describe('private_key_jwt signing failure', () => {
  it('private_key_jwt a client authentication the SDK did not validate fails as KeycloakAuthError, no key material', async () => {
    const body = new URLSearchParams()
    const forged = Object.freeze({ method: 'private_key_jwt', algorithm: 'RS256' } as const)
    const e = await clientAssertionFields(body, forged, CLIENT_ID, 'https://x/realms/r').then(
      () => undefined,
      (err: unknown) => err,
    )
    expect(e).toBeInstanceOf(KeycloakAuthError)
    expect((e as Error).message).toBe('private_key_jwt client assertion could not be signed')
    expect((e as Error).cause).toBeUndefined()
    expect([...body.keys()]).toEqual([])
  })
})

/** A valid unencrypted PKCS#8 PEM of a family outside the allowlist's (rule 3). Generated in memory only. */
function otherFamilyPkcs8(family: 'Ed25519' | 'X25519' | 'RSASSA-PSS-only'): string {
  const { privateKey } =
    family === 'Ed25519'
      ? generateKeyPairSync('ed25519')
      : family === 'X25519'
        ? generateKeyPairSync('x25519')
        : generateKeyPairSync('rsa-pss', { modulusLength: 2048 })
  const pkcs8 = privateKey.export({ format: 'pem', type: 'pkcs8' }).toString()
  // A guard on the fixture itself: it must be exactly what rule 2 accepts, so the test reaches rule 3.
  expect(pkcs8.startsWith('-----BEGIN PRIVATE KEY-----')).toBe(true)
  return pkcs8
}
