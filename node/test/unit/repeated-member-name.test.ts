/**
 * Repeated member name (batch r). A token or introspection body in which some JSON object — at any depth, inside arrays
 * too — names a member more than once cannot be used; names are compared after JSON unescaping (`"\u0061ctive"` is
 * `"active"`, RFC 7493 §2.3). The same name in two different objects is fine.
 *
 * - At 200 the lane refuses it: `KeycloakAuthError`, no code, nothing in the body used (no token, no `active`, no admin
 *   request), the message ending `<token|introspection> response names a member more than once` and naming nothing from
 *   the body.
 * - At any other status the body carries no OAuth code — the status still decides the class and the message. A body that
 *   is not UTF-8 or holds an unpaired surrogate escape cannot be used either, so it carries no code at those statuses too.
 *
 * Measured on main aa0a5339 (`JSON.parse` keeps the last value): every 200 cell below was used — a repeated `access_token`
 * handed out the second token, a repeated `active` the second answer — and every error-status cell carried the code its
 * (last) `error` named.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { format, inspect } from 'node:util'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import {
  ClientCredentialsTokenProvider,
  KeycloakAuthError,
  KeycloakClient,
  KeycloakTransportError,
} from '../../src/index.js'
import { discoveryDocument } from './fake-idp.js'

/** What the token and introspection endpoints answer next — raw bytes, never a serializer (it would drop the repeat). */
interface Answer {
  readonly status: number
  readonly token: Buffer
  readonly introspect: Buffer
  /** The Content-Type of both — `application/json` when absent. */
  readonly type?: string
}

const TOKEN_FIELDS = '"access_token":"JA","token_type":"Bearer","expires_in":60'
const INTROSPECTION_FIELDS = '"active":true,"sub":"u1"'
const tokenBody = (extra: string): Buffer => Buffer.from(`{${TOKEN_FIELDS}${extra}}`, 'latin1')
const introspectionBody = (extra: string): Buffer =>
  Buffer.from(`{${INTROSPECTION_FIELDS}${extra}}`, 'latin1')
/** The same member text after the token fields and after the introspection fields. */
const both = (status: number, extra: string): Answer => ({
  status,
  token: tokenBody(extra),
  introspect: introspectionBody(extra),
})
const same = (status: number, body: Buffer): Answer => ({ status, token: body, introspect: body })
const GOOD = both(200, '')
const U = '\\u'
/** UTF-8's byte order mark, from its bytes — a body that starts with it cannot be used (batch s N1). */
const BOM = Buffer.from([0xef, 0xbb, 0xbf])
const bom = (body: Buffer): Buffer => Buffer.concat([BOM, body])
/** Both bodies of `a` behind a leading BOM, labelled `type` when given. */
const behindBom = (a: Answer, type?: string): Answer => ({
  status: a.status,
  token: bom(a.token),
  introspect: bom(a.introspect),
  ...(type === undefined ? {} : { type }),
})

let server: Server
let origin = ''
let answer: Answer = GOOD
let adminHits = 0
let tokenHits = 0

beforeAll(async () => {
  server = createServer((req, res) => {
    req.resume()
    req.on('end', () => {
      const path = new URL(req.url ?? '/', origin).pathname
      if (path === '/realms/r/.well-known/openid-configuration') {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(JSON.stringify(discoveryDocument(`${origin}/realms/r`)))
        return
      }
      if (path.startsWith('/admin/')) {
        adminHits += 1
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end('{"id":"u1","username":"alice"}')
        return
      }
      const introspect = path.endsWith('/protocol/openid-connect/token/introspect')
      if (!introspect && !path.endsWith('/protocol/openid-connect/token')) {
        res.writeHead(404)
        res.end()
        return
      }
      if (!introspect) tokenHits += 1
      const body = introspect ? answer.introspect : answer.token
      res.writeHead(answer.status, {
        'content-type': answer.type ?? 'application/json',
        'content-length': String(body.length),
      })
      res.end(body)
    })
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
})

afterAll(async () => {
  await new Promise<void>((resolve) => server.close(() => resolve()))
})

interface Lane {
  readonly kind: 'token' | 'introspection'
  /** The head of its failure message. */
  readonly prefix: string
  /** What a success hands back, as a string — the token, `active`, or the admin user's name. */
  readonly run: (kc: KeycloakClient) => Promise<string>
}

/** Every lane that reads a token or introspection response: the grants, the provider, admin's own grant, introspection. */
const LANES: Readonly<Record<string, Lane>> = {
  clientCredentialsToken: {
    kind: 'token',
    prefix: 'Client credentials grant failed',
    run: async (kc) => (await kc.auth.clientCredentialsToken()).accessToken,
  },
  refresh: {
    kind: 'token',
    prefix: 'Token refresh failed',
    run: async (kc) => (await kc.auth.refresh('rt')).accessToken,
  },
  exchangeCode: {
    kind: 'token',
    prefix: 'Authorization code exchange failed',
    run: async (kc) =>
      (await kc.auth.exchangeCode('code', 'https://app.example/cb', 'verifier')).accessToken,
  },
  provider: {
    kind: 'token',
    prefix: 'Client credentials grant failed',
    run: (kc) => new ClientCredentialsTokenProvider(kc.auth).getAccessToken(),
  },
  admin: {
    kind: 'token',
    prefix: 'Client credentials grant failed',
    run: async (kc) => String((await (await kc.admin()).users.get('u1'))?.username),
  },
  introspect: {
    kind: 'introspection',
    prefix: 'Token introspection failed',
    run: async (kc) => String((await kc.auth.introspect('tok')).active),
  },
}
const NAMES = Object.keys(LANES)

function lane(name: string): Lane {
  const l = LANES[name]
  if (l === undefined) throw new Error(`no lane ${name}`)
  return l
}

function newClient(): KeycloakClient {
  return KeycloakClient.create({
    serverUrl: origin,
    realm: 'r',
    clientId: 'app',
    clientSecret: 'zebrasecretjk',
  })
}

/** The lane's outcome on a new client: what it handed back, or what it threw. */
async function outcome(
  name: string,
  a: Answer,
): Promise<{ ok: true; value: string } | { ok: false; error: unknown }> {
  answer = a
  adminHits = 0
  tokenHits = 0
  const kc = newClient()
  try {
    return { ok: true, value: await lane(name).run(kc) }
  } catch (e) {
    return { ok: false, error: e }
  } finally {
    await kc.close()
  }
}

/** The lane's auth error — a success or any other error fails the cell. */
async function authError(name: string, a: Answer): Promise<KeycloakAuthError> {
  const got = await outcome(name, a)
  if (got.ok) throw new Error(`${name}: wanted an auth error, got ${got.value}`)
  expect(got.error, `${name}: ${String(got.error)}`).toBeInstanceOf(KeycloakAuthError)
  expect(got.error).not.toBeInstanceOf(KeycloakTransportError)
  return got.error as KeycloakAuthError
}

/** Every shape the error can take in a consumer's hands — down the cause chain, every own field included. */
function renderings(e: Error): string[] {
  const out = [
    String(e),
    JSON.stringify(e),
    inspect(e, { depth: Infinity, showHidden: true }),
    format('%o', e),
  ]
  for (let link: unknown = e; link instanceof Error; link = link.cause) {
    out.push(link.message, link.stack ?? '', String(link), JSON.stringify(link))
    for (const key of Object.getOwnPropertyNames(link)) {
      out.push(String((link as unknown as Record<string, unknown>)[key]))
    }
  }
  return out
}

/** Planted in the bodies — no rendering of a refusal may show one. */
const PLANTED = ['zq9', 'JB']

/** The 200 cells a lane must refuse — the member text after the lane's own fields. */
const REFUSED_AT_200: ReadonlyArray<readonly [string, Answer]> = [
  ['a top-level name twice', both(200, ',"zq9name":"zq9value1","zq9name":"zq9value2"')],
  ['a name twice in a nested object', both(200, ',"o":{"zq9name":1,"zq9name":2}')],
  [
    'a name twice in an object inside an array',
    both(200, ',"q":[{"a":1},{"zq9name":1,"zq9name":2}]'),
  ],
  ['a name twice deep in arrays', both(200, ',"q":[[{"r":{"zq9name":[1],"zq9name":[2]}}]]')],
  ['a name and its escaped twin', both(200, `,"zq9name":1,"${U}007aq9name":2`)],
  [
    "the lane's own member, the second escaped",
    {
      status: 200,
      token: tokenBody(`,"${U}0061ccess_token":"JB"`),
      introspect: Buffer.from(`{"active":false,"sub":"u1","${U}0061ctive":true}`, 'latin1'),
    },
  ],
  [
    "the lane's own member twice",
    {
      status: 200,
      token: tokenBody(',"access_token":"JB"'),
      introspect: Buffer.from('{"active":false,"sub":"u1","active":true}', 'latin1'),
    },
  ],
  ['`error` twice, a code then ""', both(200, ',"error":"invalid_grant","error":""')],
  ['`error` twice, "" then a code', both(200, ',"error":"","error":"invalid_grant"')],
  ['`error` and its escaped twin', both(200, `,"error":"","${U}0065rror":"invalid_grant"`)],
]

describe('repeated member name — a 200 that names a member more than once is refused', () => {
  it.each(NAMES.flatMap((n) => REFUSED_AT_200.map(([cell, a]) => [n, cell, a] as const)))(
    '%s — %s',
    async (name, _cell, a) => {
      const e = await authError(name, a)
      expect(e.oauthError).toBeUndefined()
      expect(e.message).toBe(
        `${lane(name).prefix}: ${lane(name).kind} response names a member more than once`,
      )
      for (const text of renderings(e)) {
        for (const planted of PLANTED) expect(text.includes(planted), text).toBe(false)
      }
      expect(adminHits).toBe(0)
    },
  )

  it('provider — nothing is cached: the next call asks the IdP again and uses what a usable 200 gives', async () => {
    const kc = newClient()
    try {
      const provider = new ClientCredentialsTokenProvider(kc.auth)
      answer = both(200, ',"access_token":"JB"')
      tokenHits = 0
      await expect(provider.getAccessToken()).rejects.toBeInstanceOf(KeycloakAuthError)
      answer = GOOD
      expect(await provider.getAccessToken()).toBe('JA')
      expect(tokenHits).toBe(2)
    } finally {
      await kc.close()
    }
  })

  it('admin — a refused self-grant sends no admin request, and the next call sends one with a usable token', async () => {
    const kc = newClient()
    try {
      answer = both(200, ',"zq9name":1,"zq9name":2')
      adminHits = 0
      // `kc.admin()` grants its own token as it builds the facade — the refusal surfaces there.
      await expect(kc.admin()).rejects.toBeInstanceOf(KeycloakAuthError)
      expect(adminHits).toBe(0)
      answer = GOOD
      expect((await (await kc.admin()).users.get('u1'))?.username).toBe('alice')
      expect(adminHits).toBe(1)
    } finally {
      await kc.close()
    }
  })
})

/** Controls — they pass on main and after: no object names a member twice. */
const USABLE_AT_200: ReadonlyArray<readonly [string, Answer]> = [
  ['the same name in different objects', both(200, ',"p":{"a":1},"q":[{"a":2},{"a":3}]')],
  ['a name inside a member of the same name', both(200, ',"a":{"a":1}')],
  ['names that differ only in case', both(200, ',"zq9name":1,"Zq9name":2')],
  ['a repeated string value is not a name', both(200, ',"x":"zq9name","y":"zq9name"')],
  ['a repeat inside a string value is not a name', both(200, ',"x":"{\\"a\\":1,\\"a\\":2}"')],
  ['an escaped quote inside a name', both(200, ',"a\\"b":1,"a\\"c":2')],
  ['an empty object and an empty array', both(200, ',"e":{},"f":[],"g":[{}]')],
  [
    'a BOM inside a string value is not a leading BOM',
    both(200, `,"x":"${BOM.toString('latin1')}"`),
  ],
]

describe('repeated member name — controls: a usable 200 is used', () => {
  it.each(NAMES.flatMap((n) => USABLE_AT_200.map(([cell, a]) => [n, cell, a] as const)))(
    '%s — %s',
    async (name, cell, a) => {
      const got = await outcome(name, a)
      expect(got, `${name} · ${cell}`).toEqual({
        ok: true,
        value: name === 'introspect' ? 'true' : name === 'admin' ? 'alice' : 'JA',
      })
    },
  )
})

const BAD_UTF8 = Buffer.concat([
  Buffer.from('{"error":"invalid_grant","error_description":"', 'latin1'),
  Buffer.from([0xc3, 0x28]),
  Buffer.from('"}', 'latin1'),
])
const BAD_UTF8_ELSEWHERE = Buffer.concat([
  Buffer.from('{"error":"invalid_grant","zq9other":"', 'latin1'),
  Buffer.from([0xff]),
  Buffer.from('"}', 'latin1'),
])

/** Bodies that cannot be used, at an error status — each names `invalid_grant` once or last. */
const UNUSABLE_ERROR_BODIES: ReadonlyArray<readonly [string, Buffer]> = [
  ['`error` twice', Buffer.from('{"error":"invalid_grant","error":"temporarily_unavailable"}')],
  [
    'a unique `error` beside a repeated member',
    Buffer.from('{"error":"invalid_grant","zq9name":1,"zq9name":2}'),
  ],
  [
    'a unique `error` beside a nested repeat',
    Buffer.from('{"error":"invalid_grant","o":[{"a":1,"a":2}]}'),
  ],
  [
    '`error` beside its escaped twin',
    Buffer.from(`{"error":"temporarily_unavailable","${U}0065rror":"invalid_grant"}`),
  ],
  ['not UTF-8 in `error_description`', BAD_UTF8],
  ['not UTF-8 in another member', BAD_UTF8_ELSEWHERE],
  [
    'an unpaired surrogate escape',
    Buffer.from(`{"error":"invalid_grant","error_description":"${U}d800"}`),
  ],
  [
    'an unpaired surrogate escape in another member',
    Buffer.from(`{"error":"invalid_grant","zq9other":"${U}dc00"}`),
  ],
  ['a leading BOM before a usable `error`', bom(Buffer.from('{"error":"invalid_grant"}'))],
]

/** The same body, usable — what the status alone decides, code included. */
const USABLE_ERROR_BODY = Buffer.from('{"error":"invalid_grant","p":{"a":1},"q":[{"a":2}]}')

/** The outcome as one line without its code — the class and the message. */
function verdict(e: unknown): string {
  return e instanceof Error ? `${e.constructor.name}(${e.message})` : `non-Error(${String(e)})`
}

describe('repeated member name — an error status whose body cannot be used carries no code', () => {
  const STATUSES = [400, 401, 201, 503]
  it.each(
    NAMES.flatMap((n) =>
      STATUSES.flatMap((s) =>
        UNUSABLE_ERROR_BODIES.map(([cell, body]) => [n, s, cell, body] as const),
      ),
    ),
  )('%s — %i %s', async (name, status, _cell, body) => {
    // The control first: the same status with a usable body — its class and message are the verdict the status decides.
    const control = await authError(name, same(status, USABLE_ERROR_BODY))
    expect(control.oauthError).toBe('invalid_grant')
    const e = await authError(name, same(status, body))
    expect(e.oauthError).toBeUndefined()
    expect(verdict(e)).toBe(verdict(control))
    for (const text of renderings(e)) expect(text.includes('zq9'), text).toBe(false)
    expect(adminHits).toBe(0)
  })
})

/**
 * Leading BOM (batch s N1–N4). A body whose first three bytes are EF BB BF cannot be used — after not UTF-8, before an
 * unpaired surrogate escape and a repeated name. `response.json()` and the default `TextDecoder` drop it, so on main
 * every 200 cell below was used (the token, `active`, the admin user) and a 400 carried the code behind it.
 */
/** openid-client's tail for a 200 `application/json` body that is not JSON — the one a leading BOM gets (N2). */
const NOT_JSON = 'parsing error occured'
const NOT_JSON_BODY = same(200, Buffer.from('{"access_token":'))

/** 200 `application/json` behind a BOM — whatever follows, the lane's not-JSON refusal (N2). */
const LEADING_BOM_AT_200: ReadonlyArray<readonly [string, Answer]> = [
  ['a leading BOM before a usable body', behindBom(GOOD)],
  [
    'a leading BOM before a body naming a member twice',
    behindBom(both(200, ',"zq9name":"zq9value1","zq9name":"zq9value2"')),
  ],
  [
    'a leading BOM before a body carrying `error`',
    behindBom(both(200, ',"error":"invalid_grant"')),
  ],
]

describe('leading BOM — a 200 application/json body behind a BOM is refused as one that is not JSON', () => {
  it.each(NAMES.flatMap((n) => LEADING_BOM_AT_200.map(([cell, a]) => [n, cell, a] as const)))(
    '%s — %s',
    async (name, _cell, a) => {
      // The control: the lane's refusal of a 200 application/json body that is not JSON.
      const control = await authError(name, NOT_JSON_BODY)
      expect(control.message).toBe(`${lane(name).prefix}: ${NOT_JSON}`)
      const e = await authError(name, a)
      expect(e.oauthError).toBeUndefined()
      expect(verdict(e)).toBe(verdict(control))
      for (const text of renderings(e)) {
        for (const planted of PLANTED) expect(text.includes(planted), text).toBe(false)
      }
      expect(adminHits).toBe(0)
    },
  )
})

/** Other 200s behind a BOM: the Content-Type ending (N4), and not UTF-8 before the BOM (the family's order). */
const LEADING_BOM_OTHER_200: ReadonlyArray<
  readonly [string, Answer, (kind: Lane['kind']) => string]
> = [
  [
    'a leading BOM before `error`, labelled text/plain',
    behindBom(same(200, Buffer.from('{"error":"invalid_grant"}')), 'text/plain'),
    (kind) => `${kind} response Content-Type is not application/json`,
  ],
  [
    'a leading BOM before a byte that is not UTF-8',
    behindBom({
      status: 200,
      token: Buffer.concat([
        Buffer.from('{"access_token":"JA","token_type":"Bearer","expires_in":60,"x":"'),
        Buffer.from([0xff]),
        Buffer.from('"}'),
      ]),
      introspect: Buffer.concat([
        Buffer.from('{"active":true,"x":"'),
        Buffer.from([0xff]),
        Buffer.from('"}'),
      ]),
    }),
    (kind) => `${kind} response is not valid UTF-8`,
  ],
]

describe('leading BOM — other 200s keep their ending', () => {
  it.each(
    NAMES.flatMap((n) =>
      LEADING_BOM_OTHER_200.map(([cell, a, tail]) => [n, cell, a, tail] as const),
    ),
  )('%s — %s', async (name, _cell, a, tail) => {
    const e = await authError(name, a)
    expect(e.oauthError).toBeUndefined()
    expect(e.message).toBe(`${lane(name).prefix}: ${tail(lane(name).kind)}`)
    expect(adminHits).toBe(0)
  })
})
