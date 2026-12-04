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
  /** The Content-Type of both — `application/json` when absent; a list is one field line per entry, in order. */
  readonly type?: string | readonly string[]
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
      const type = answer.type ?? 'application/json'
      res.writeHead(answer.status, {
        // A list goes out as that many `content-type` lines (Node writes one per entry — measured on the wire).
        'content-type': typeof type === 'string' ? type : [...type],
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

/** Lanes only the id token cap cells drive — the code exchange with an expected nonce (X3). */
const NONCE = 'nonce-x3'
const EXTRA_LANES: Readonly<Record<string, Lane>> = {
  exchangeCodeWithNonce: {
    kind: 'token',
    prefix: 'Authorization code exchange failed',
    run: async (kc) =>
      (await kc.auth.exchangeCode('code', 'https://app.example/cb', 'verifier', NONCE)).accessToken,
  },
}

function lane(name: string): Lane {
  const l = LANES[name] ?? EXTRA_LANES[name]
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

/**
 * Duplicate Content-Type (batch t C1). The media type a 200 is judged by is the Content-Type field's value as RFC 9110
 * §5.3 combines it — every field line, in received order, joined with ", " — and a value holding a comma anywhere (inside
 * a quoted-string too) is not application/json. The fetch's `Headers.get` already joins the lines, so D1–D4 and D6 were
 * refused on main f8b514c6; D7 (two lines whose first carries a parameter), D8 and D9 (one line with a comma behind a
 * `;`) were used — a token, `active`, an admin request.
 */
const CONTENT_TYPE_ENDING = (kind: Lane['kind']): string =>
  `${kind} response Content-Type is not application/json`

/** Every lane C1 drives — the code exchange with an expected nonce too (the refusal comes before its id_token check). */
const DUPLICATE_CONTENT_TYPE_LANES = [...NAMES, 'exchangeCodeWithNonce']

/** 200 cells refused for their Content-Type — a list is one field line per entry. */
const DUPLICATE_CONTENT_TYPE_AT_200: ReadonlyArray<readonly [string, string | readonly string[]]> =
  [
    ['D1 application/json twice', ['application/json', 'application/json']],
    ['D2 application/json then text/plain', ['application/json', 'text/plain']],
    ['D3 text/plain then application/json', ['text/plain', 'application/json']],
    [
      'D4 application/json then application/json; charset=utf-8',
      ['application/json', 'application/json; charset=utf-8'],
    ],
    ['D6 one line application/json, text/plain', 'application/json, text/plain'],
    [
      'D7 application/json; charset=utf-8 then text/plain',
      ['application/json; charset=utf-8', 'text/plain'],
    ],
    [
      'D8 one line application/json; charset=utf-8, text/plain',
      'application/json; charset=utf-8, text/plain',
    ],
    ['D9 one line application/json; x="a,b"', 'application/json; x="a,b"'],
  ]

describe('duplicate-content-type — a 200 whose combined Content-Type holds a comma is refused for it', () => {
  it.each(
    DUPLICATE_CONTENT_TYPE_LANES.flatMap((n) =>
      DUPLICATE_CONTENT_TYPE_AT_200.map(([cell, type]) => [n, cell, type] as const),
    ),
  )('%s — %s', async (name, _cell, type) => {
    const e = await authError(name, { ...GOOD, type })
    expect(e.oauthError).toBeUndefined()
    expect(e.message).toBe(`${lane(name).prefix}: ${CONTENT_TYPE_ENDING(lane(name).kind)}`)
    for (const text of renderings(e)) expect(text.includes('text/plain'), text).toBe(false)
    expect(adminHits).toBe(0)
  })

  it('provider — nothing is cached: the next call asks the IdP again and uses what a usable 200 gives', async () => {
    const kc = newClient()
    try {
      const provider = new ClientCredentialsTokenProvider(kc.auth)
      answer = { ...GOOD, type: ['application/json; charset=utf-8', 'text/plain'] }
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
      answer = { ...GOOD, type: 'application/json; x="a,b"' }
      adminHits = 0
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

/** Controls — one line, no comma: used on main and after. */
const SINGLE_CONTENT_TYPE_AT_200: readonly string[] = [
  'application/json',
  'application/json; charset=utf-8',
  'Application/JSON',
  ' application/json ',
]

describe('duplicate-content-type — controls: one line without a comma is used', () => {
  it.each(NAMES.flatMap((n) => SINGLE_CONTENT_TYPE_AT_200.map((type) => [n, type] as const)))(
    '%s — %j',
    async (name, type) => {
      const got = await outcome(name, { ...GOOD, type })
      expect(got, `${name} · ${type}`).toEqual({
        ok: true,
        value: name === 'introspect' ? 'true' : name === 'admin' ? 'alice' : 'JA',
      })
    },
  )
})

describe('duplicate-content-type — an OAuth `error` still counts at any Content-Type', () => {
  const ERROR_BODY = Buffer.from('{"error":"invalid_grant"}')
  it.each(DUPLICATE_CONTENT_TYPE_LANES)(
    '%s — a 400 with lines text/plain + application/json carries its code',
    async (name) => {
      const control = await authError(name, same(400, ERROR_BODY))
      expect(control.oauthError).toBe('invalid_grant')
      const e = await authError(name, {
        ...same(400, ERROR_BODY),
        type: ['text/plain', 'application/json'],
      })
      expect(e.oauthError).toBe('invalid_grant')
      expect(verdict(e)).toBe(verdict(control))
      expect(adminHits).toBe(0)
    },
  )

  it.each(DUPLICATE_CONTENT_TYPE_LANES)(
    '%s — a 200 with lines application/json + text/plain carrying `error` fails like a 400 carrying it',
    async (name) => {
      const control = await authError(name, same(400, ERROR_BODY))
      const e = await authError(name, {
        ...both(200, ',"error":"invalid_grant"'),
        type: ['application/json', 'text/plain'],
      })
      expect(e.oauthError).toBe('invalid_grant')
      expect(verdict(e)).toBe(verdict(control))
      expect(adminHits).toBe(0)
    },
  )
})

/**
 * Nul byte (batch t N — pins only). A token or introspection body holding a 0x00 byte cannot be used: at 200
 * `application/json` it is refused as a body that is not JSON (`JSON.parse` takes no 0x00 after the value, none unescaped
 * in a string, and none between the tokens of a UTF-16 text), and at any other status it carries no code. Measured
 * before these tests were added: main f8b514c6 already did both.
 */
const NUL = Buffer.from([0x00])
/** `body` as UTF-16LE, no BOM. */
const utf16le = (body: Buffer): Buffer => Buffer.from(body.toString('latin1'), 'utf16le')
/** `body` as UTF-16BE, no BOM. */
const utf16be = (body: Buffer): Buffer => utf16le(body).swap16()
const NUL_BYTE_BODIES: ReadonlyArray<readonly [string, (body: Buffer) => Buffer]> = [
  ['a 0x00 after the JSON value', (body) => Buffer.concat([body, NUL])],
  [
    'an unescaped 0x00 inside a string value',
    (body) =>
      Buffer.concat([
        body.subarray(0, body.length - 1),
        Buffer.from(',"x":"a'),
        NUL,
        Buffer.from('b"}'),
      ]),
  ],
  ['UTF-16LE without a BOM', utf16le],
  ['UTF-16BE without a BOM', utf16be],
]

describe('nul-byte — a 200 application/json body holding a 0x00 byte is refused as one that is not JSON', () => {
  it.each(NAMES.flatMap((n) => NUL_BYTE_BODIES.map(([cell, make]) => [n, cell, make] as const)))(
    '%s — %s',
    async (name, _cell, make) => {
      const control = await authError(name, NOT_JSON_BODY)
      expect(control.message).toBe(`${lane(name).prefix}: ${NOT_JSON}`)
      const e = await authError(name, {
        status: 200,
        token: make(GOOD.token),
        introspect: make(GOOD.introspect),
      })
      expect(e.oauthError).toBeUndefined()
      expect(verdict(e)).toBe(verdict(control))
      expect(adminHits).toBe(0)
    },
  )
})

describe('nul-byte — an error status whose body holds a 0x00 byte carries no code', () => {
  const ERROR_BODY = Buffer.from('{"error":"invalid_grant"}')
  /** The status's verdict for a body that is not JSON — what a body holding a 0x00 byte must equal. */
  const NOT_JSON_ERROR_BODY = Buffer.from('{"error":')
  it.each(
    NAMES.flatMap((n) =>
      [400, 401, 201, 503].flatMap((s) =>
        NUL_BYTE_BODIES.map(([cell, make]) => [n, s, cell, make] as const),
      ),
    ),
  )('%s — %i %s', async (name, status, _cell, make) => {
    const control = await authError(name, same(status, NOT_JSON_ERROR_BODY))
    expect(control.oauthError).toBeUndefined()
    const e = await authError(name, same(status, make(ERROR_BODY)))
    expect(e.oauthError).toBeUndefined()
    expect(verdict(e)).toBe(verdict(control))
    expect(adminHits).toBe(0)
  })
})

/**
 * Id token cap (batch s E1). A usable 200 token response whose `id_token` is a string over 256,000 UTF-8 bytes is refused
 * before anything decodes it — with or without an expected nonce, on every grant, the provider and admin's own grant.
 * oauth4webapi splits and base64url- and JSON-decodes every `id_token` it is handed (`processGenericAccessTokenResponse`),
 * so on main the SDK's cap (the validator's) ran only after that, and only with a nonce.
 */
const ID_TOKEN_CAP = 256_000
const ID_TOKEN_CAP_ENDING = 'token response id_token exceeds 256000 bytes'
const b64url = (value: unknown): string => Buffer.from(JSON.stringify(value)).toString('base64url')

/**
 * An id_token of exactly `bytes` bytes shaped like a JWT whose claims openid-client accepts for this realm (and `nonce`
 * when given). Unsigned: the third segment is filler — openid-client verifies no signature on a token-endpoint id_token.
 */
function jwtShaped(bytes: number, nonce?: string): string {
  const now = Math.floor(Date.now() / 1000)
  const head = b64url({ alg: 'RS256', typ: 'JWT' })
  const claims = {
    iss: `${origin}/realms/r`,
    aud: 'app',
    sub: 'u1',
    iat: now,
    exp: now + 300,
    ...(nonce === undefined ? {} : { nonce }),
  }
  const bare = `${head}.${b64url({ ...claims, pad: '' })}.`
  const pad = 'x'.repeat(Math.floor(((bytes - bare.length - 64) * 3) / 4))
  const front = `${head}.${b64url({ ...claims, pad })}.`
  const token = front + 'A'.repeat(bytes - front.length)
  expect(Buffer.byteLength(token)).toBe(bytes)
  return token
}

/** The token answer carrying `idToken` (and `extra` before it); introspection stays usable. */
const withIdToken = (idToken: string, extra = ''): Answer => ({
  status: 200,
  token: tokenBody(`${extra},"id_token":"${idToken}"`),
  introspect: GOOD.introspect,
})

/** Every lane that reads a token response — introspection carries no id_token. */
const ID_TOKEN_LANES = NAMES.filter((n) => lane(n).kind === 'token')

describe('id token cap — an id_token over 256000 bytes is refused before anything decodes it', () => {
  const cells: ReadonlyArray<readonly [string, string, () => string]> = [
    ...ID_TOKEN_LANES.map(
      (n) =>
        [n, 'X1 a JWT-shaped id_token of 256001 bytes', () => jwtShaped(ID_TOKEN_CAP + 1)] as const,
    ),
    ...ID_TOKEN_LANES.map(
      (n) =>
        [
          n,
          'X2 256001 bytes whose first segment is not base64url',
          () => `${'!'.repeat(ID_TOKEN_CAP - 1)}..`,
        ] as const,
    ),
    [
      'exchangeCodeWithNonce',
      'X3 a JWT-shaped id_token of 256001 bytes, a nonce expected',
      () => jwtShaped(ID_TOKEN_CAP + 1, NONCE),
    ],
  ]
  it.each(cells)('%s — %s', async (name, _cell, make) => {
    const idToken = make()
    expect(Buffer.byteLength(idToken)).toBe(ID_TOKEN_CAP + 1)
    const e = await authError(name, withIdToken(idToken))
    expect(e.oauthError).toBeUndefined()
    expect(e.message).toBe(`${lane(name).prefix}: ${ID_TOKEN_CAP_ENDING}`)
    for (const text of renderings(e)) expect(text.includes(idToken.slice(0, 64)), text).toBe(false)
    expect(adminHits).toBe(0)
  })

  it.each(ID_TOKEN_LANES)(
    '%s — X4 an id_token of exactly 256000 bytes is not refused by the id token cap',
    async (name) => {
      const got = await outcome(name, withIdToken(jwtShaped(ID_TOKEN_CAP)))
      if (!got.ok) expect(String(got.error)).not.toContain(ID_TOKEN_CAP_ENDING)
      expect(got).toEqual({ ok: true, value: name === 'admin' ? 'alice' : 'JA' })
    },
  )

  it.each(ID_TOKEN_LANES)(
    '%s — X5 a usable `error` beside an over-cap id_token fails like a 400 carrying it (id token cap after R3)',
    async (name) => {
      const control = await authError(name, same(400, Buffer.from('{"error":"invalid_grant"}')))
      expect(control.oauthError).toBe('invalid_grant')
      const e = await authError(
        name,
        withIdToken(jwtShaped(ID_TOKEN_CAP + 1), ',"error":"invalid_grant"'),
      )
      expect(e.oauthError).toBe('invalid_grant')
      expect(verdict(e)).toBe(verdict(control))
      expect(adminHits).toBe(0)
    },
  )
})
