/**
 * Secretless client authentication + `tls_client_auth` (RFC 8705 §2) — registry `client-auth-secret-post-only`, slice 1.
 *
 * B1: whenever no client secret is configured, every request that identifies the client — the three grants,
 * introspection, logout, the token provider and admin's own client_credentials grant — sends `client_id` as a form field,
 * no `client_secret` field (not empty, not a bare key) and no `Authorization` header. Measured against a real Keycloak
 * 26.6: a `client-x509` client refuses HTTP Basic `id:` (400 on the token endpoint, 401 on introspection), so that shape
 * is the only one that works there. With a secret configured the placement stays what it was (form `client_secret`,
 * openid-client's `ClientSecretPost` · the hand-built logout body).
 *
 * B2: `clientAuthentication: { method: 'tls_client_auth' }` marks the client as confidential without a secret — the
 * one refusal node has for a missing secret (`KeycloakClient.admin()`) does not fire. The default-mode refusal stays
 * (also pinned in `client.test.ts` — 「clientSecret이 없으면 KeycloakConfigError」).
 *
 * B3: a secret together with tls_client_auth is a `KeycloakConfigError` that never echoes the secret.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { inspect } from 'node:util'
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { AdminClient } from '../../src/admin/index.js'
import { AuthClient } from '../../src/auth.js'
import { defineConfig, type KeycloakConfig, type KeycloakConfigInput } from '../../src/config.js'
import { KeycloakConfigError } from '../../src/errors.js'
import { KeycloakClient } from '../../src/index.js'
import { ClientCredentialsTokenProvider } from '../../src/token-provider.js'

const REALM = 'r'
const CLIENT_ID = 'c'
const SECRET = 'sekret-value-9f3a'
const OC = `/realms/${REALM}/protocol/openid-connect`
const TLS = { method: 'tls_client_auth' } as const
const B3_MESSAGE = 'clientSecret must not be set when client authentication is tls_client_auth'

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

/** Each credential-bearing site, run through the public API, with the path its client-identifying request goes to. */
const SITES: Array<[string, string, (i: KeycloakConfigInput) => Promise<unknown>]> = [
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
]

/** admin's own client_credentials grant — only reachable without a secret in tls_client_auth mode. */
const ADMIN_SITE: [string, string, (i: KeycloakConfigInput) => Promise<unknown>] = [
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
]

function requestTo(path: string): Seen {
  const hits = seen.filter((s) => s.path === path)
  expect(hits).toHaveLength(1)
  return hits[0]!
}

function expectSecretless(s: Seen): void {
  expect(s.form.getAll('client_id')).toEqual([CLIENT_ID])
  expect(s.form.has('client_secret')).toBe(false)
  expect(s.authorization).toBeUndefined()
}

describe('secretless — default mode without a secret sends client_id in the form only', () => {
  it.each(SITES)('secretless default %s', async (_site, path, run) => {
    await run(input())
    expectSecretless(requestTo(path))
  })

  it('secretless default — admin() still refuses before any request (no tls_client_auth)', async () => {
    const client = KeycloakClient.create(input())
    try {
      await expect(client.admin()).rejects.toThrow(
        new KeycloakConfigError('admin API requires clientSecret (client-credentials grant)'),
      )
    } finally {
      await client.close()
    }
    expect(seen).toHaveLength(0)
  })

  it('secretless default — a null clientSecret (JS caller) is no secret, not the string "null"', async () => {
    const i = input({ clientSecret: null as unknown as undefined })
    await withAuth(i, (a) => a.logout('RT-0'))
    expectSecretless(requestTo(`${OC}/logout`))
    expect(defineConfig(i).clientSecret).toBeUndefined()
  })
})

describe('tls_client_auth — confidential client authenticated by its TLS certificate', () => {
  it.each([...SITES, ADMIN_SITE])(
    'tls_client_auth %s sends the secretless shape',
    async (_site, path, run) => {
      await run(input({ clientAuthentication: TLS }))
      expectSecretless(requestTo(path))
    },
  )

  it('tls_client_auth admin() does not raise the secret-required error and its facade call goes out', async () => {
    const client = KeycloakClient.create(input({ clientAuthentication: TLS }))
    try {
      await expect((await client.admin()).realms.list()).resolves.toEqual([{ realm: REALM }])
    } finally {
      await client.close()
    }
    const admin = seen.filter((s) => s.path.startsWith('/admin/'))
    expect(admin.map((s) => s.authorization)).toEqual(['Bearer AT'])
  })

  it('tls_client_auth without a TLS client certificate configured is allowed (a mesh may present it)', () => {
    const cfg = defineConfig(input({ clientAuthentication: TLS }))
    expect(cfg.tls).toBeUndefined()
    expect(cfg.clientAuthentication).toEqual(TLS)
  })
})

describe('secret configured — placement unchanged (form client_secret, no Authorization)', () => {
  it.each(SITES)(
    'secretless control %s with a secret keeps client_secret in the form',
    async (_site, path, run) => {
      await run(input({ clientSecret: SECRET }))
      const s = requestTo(path)
      expect(s.form.getAll('client_id')).toEqual([CLIENT_ID])
      expect(s.form.getAll('client_secret')).toEqual([SECRET])
      expect(s.authorization).toBeUndefined()
    },
  )
})

describe('tls_client_auth config', () => {
  function configError(op: () => unknown): Error {
    try {
      op()
    } catch (e) {
      expect(e).toBeInstanceOf(KeycloakConfigError)
      return e as Error
    }
    throw new Error('expected a KeycloakConfigError')
  }

  it('tls_client_auth with a clientSecret is a config error that does not echo the secret', () => {
    const e = configError(() =>
      defineConfig(input({ clientSecret: SECRET, clientAuthentication: TLS })),
    )
    expect(e.message).toBe(B3_MESSAGE)
    expect(e.message).not.toContain(SECRET)
    expect(inspect(e, { depth: 5 })).not.toContain(SECRET)
  })

  it('tls_client_auth with an empty clientSecret is still a set secret', () => {
    const e = configError(() =>
      defineConfig(input({ clientSecret: '', clientAuthentication: TLS })),
    )
    expect(e.message).toBe(B3_MESSAGE)
  })

  it('tls_client_auth with a clientSecret on the direct AuthClient and AdminClient.create paths', async () => {
    const cfg = {
      ...defineConfig(input({ clientAuthentication: TLS })),
      clientSecret: SECRET,
    } as KeycloakConfig
    expect(() => new AuthClient(cfg)).toThrow(new KeycloakConfigError(B3_MESSAGE))
    await expect(
      AdminClient.create(cfg, { getAccessToken: () => Promise.resolve('AT') }),
    ).rejects.toThrow(new KeycloakConfigError(B3_MESSAGE))
  })

  it.each([
    [
      'an unknown method',
      { method: 'private_key_jwt-secret-ish' },
      'clientAuthentication.method is not supported',
    ],
    ['a missing method', {}, 'clientAuthentication.method is not supported'],
    ['a string', 'tls_client_auth', 'clientAuthentication must be an object'],
    ['an array', ['tls_client_auth'], 'clientAuthentication must be an object'],
  ])('tls_client_auth config %s is refused without echoing it', (_name, value, message) => {
    const e = configError(() =>
      defineConfig(
        input({
          clientAuthentication: value as unknown as KeycloakConfigInput['clientAuthentication'],
        }),
      ),
    )
    expect(e.message).toBe(message)
    expect(e.message).not.toContain('secret-ish')
  })

  it('tls_client_auth config unset (undefined · null) is the default mode', () => {
    expect(defineConfig(input()).clientAuthentication).toBeUndefined()
    expect(
      defineConfig(input({ clientAuthentication: null as unknown as undefined }))
        .clientAuthentication,
    ).toBeUndefined()
  })

  it('tls_client_auth config is a frozen copy holding only the method', () => {
    const given = { method: 'tls_client_auth' as const, extra: 'x' }
    const cfg = defineConfig(input({ clientAuthentication: given }))
    expect(cfg.clientAuthentication).toEqual(TLS)
    expect(cfg.clientAuthentication).not.toBe(given)
    expect(Object.isFrozen(cfg.clientAuthentication)).toBe(true)
  })

  it('tls_client_auth config dumps (JSON.stringify · util.inspect) show the mode', () => {
    const cfg = defineConfig(input({ clientAuthentication: TLS }))
    expect(JSON.parse(JSON.stringify(cfg)).clientAuthentication).toEqual(TLS)
    expect(inspect(cfg, { depth: 5 })).toContain("method: 'tls_client_auth'")
  })
})
