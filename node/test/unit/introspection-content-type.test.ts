/**
 * Introspection and the admin self-grant follow the token-endpoint Content-Type rule (batch q contract C-I · C-G).
 *
 * Introspection: at a status other than 200 the code is the JSON-object body's `error` at any Content-Type, none
 * included (I1); a 200 whose body names an `error` fails like a 400 carrying it (I2); any other 200 is a result only
 * when the media type — the text before the first ';', SP/HTAB trimmed, ASCII case ignored — is application/json, and
 * a missing header is refused (I3): `KeycloakAuthError`, no code, the message ending
 * `introspection response Content-Type is not application/json`.
 *
 * Measured on main 7d942fe2: a 200 at `text/plain`, `text/html` or with no Content-Type was an introspection result,
 * and a 401 `text/plain` `{"error":"invalid_client"}` failed with no code — oauth4webapi checks the media type before it
 * reads `error`.
 *
 * Admin self-grant: the token rule (`token-content-type.test.ts`); a refused grant sends no admin request.
 */
import { createServer, type Server, type ServerResponse } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { KeycloakAuthError, KeycloakClient, KeycloakTransportError } from '../../src/index.js'
import { discoveryDocument } from './fake-idp.js'

const ERR = '{"error":"invalid_client","error_description":"x"}'
const ACTIVE = '{"active":true,"sub":"u1"}'
/** Code-shaped, so only the overlap with the secret the request sent keeps it out of `oauthError`. */
const SECRET = 'zebrasecretjk'
const ECHO = `{"error":"${SECRET}"}`
const INTROSPECTED = 'tok'
const INTROSPECTION_SUFFIX = 'introspection response Content-Type is not application/json'
const TOKEN_SUFFIX = 'token response Content-Type is not application/json'
const JWT = 'eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln'
const TOKEN = JSON.stringify({ access_token: JWT, token_type: 'Bearer', expires_in: 300 })

interface Cell {
  readonly name: string
  readonly status: number
  /** Absent means the response sends no Content-Type header. */
  readonly type?: string
  readonly body: string
  /** `ok` a success, `code` the `oauthError` the auth error carries, `suffix` a refusal with no code and the suffix,
   * `withheld` a failure with no code whose renderings never show {@link SECRET}. */
  readonly want: 'ok' | 'code' | 'suffix' | 'withheld'
}

const INTROSPECTION_CELLS: readonly Cell[] = [
  { name: 'a1', status: 400, type: 'application/json', body: ERR, want: 'code' },
  { name: 'a2', status: 400, type: 'text/plain', body: ERR, want: 'code' },
  { name: 'a3', status: 400, body: ERR, want: 'code' },
  { name: 'a4', status: 401, type: 'text/plain', body: ERR, want: 'code' },
  { name: 'b2', status: 201, type: 'text/plain', body: ERR, want: 'code' },
  { name: 'c1', status: 503, type: 'text/plain', body: ERR, want: 'code' },
  { name: 'd1', status: 200, type: 'text/plain', body: ERR, want: 'code' },
  { name: 'd0', status: 200, type: 'application/json', body: ACTIVE, want: 'ok' },
  { name: 'd3', status: 200, type: 'application/json; charset=utf-8', body: ACTIVE, want: 'ok' },
  { name: 'd8', status: 200, type: 'APPLICATION/JSON', body: ACTIVE, want: 'ok' },
  { name: 'd2', status: 200, type: 'text/plain', body: ACTIVE, want: 'suffix' },
  { name: 'd7', status: 200, type: 'text/html', body: ACTIVE, want: 'suffix' },
  { name: 'd4', status: 200, body: ACTIVE, want: 'suffix' },
  { name: 'd9', status: 200, type: 'application/jsonx', body: ACTIVE, want: 'suffix' },
  {
    name: 'd10',
    status: 200,
    type: 'text/plain;charset=application/json',
    body: ACTIVE,
    want: 'suffix',
  },
  { name: 'd5', status: 200, type: 'text/plain', body: 'error=invalid_client', want: 'suffix' },
  {
    name: 'd6',
    status: 200,
    type: 'application/x-www-form-urlencoded',
    body: 'active=true&sub=u1',
    want: 'suffix',
  },
  { name: 'e4', status: 400, type: 'text/plain', body: ECHO, want: 'withheld' },
  { name: 'e2', status: 200, type: 'text/plain', body: ECHO, want: 'withheld' },
]

const ADMIN_CELLS: readonly Cell[] = [
  { name: 'g0', status: 200, type: 'application/json', body: TOKEN, want: 'ok' },
  { name: 'g3', status: 200, type: 'application/json; charset=utf-8', body: TOKEN, want: 'ok' },
  { name: 'g1', status: 200, type: 'text/plain', body: TOKEN, want: 'suffix' },
  { name: 'g2', status: 200, body: TOKEN, want: 'suffix' },
  { name: 'g4', status: 200, type: 'text/html', body: TOKEN, want: 'suffix' },
  {
    name: 'g5',
    status: 200,
    type: 'text/plain',
    body: '{"error":"invalid_client"}',
    want: 'code',
  },
  {
    name: 'g6',
    status: 400,
    type: 'text/plain',
    body: '{"error":"invalid_client"}',
    want: 'code',
  },
  { name: 'g7', status: 200, type: 'text/plain', body: ECHO, want: 'withheld' },
  {
    name: 'g8',
    status: 200,
    type: 'text/plain;charset=application/json',
    body: TOKEN,
    want: 'suffix',
  },
]

let server: Server
let origin = ''
/** What the token endpoint answers (the admin cells) — a usable token by default. */
let tokenCell: Cell = ADMIN_CELLS[0]!
/** What the introspection endpoint answers. */
let introspectionCell: Cell = INTROSPECTION_CELLS[0]!
let adminRequests = 0

function answer(res: ServerResponse, c: Cell): void {
  if (c.type === undefined) res.writeHead(c.status)
  else res.writeHead(c.status, { 'content-type': c.type })
  res.end(c.body)
}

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
      if (path.endsWith('/protocol/openid-connect/token/introspect')) {
        answer(res, introspectionCell)
        return
      }
      if (path.endsWith('/protocol/openid-connect/token')) {
        answer(res, tokenCell)
        return
      }
      if (path.startsWith('/admin/')) {
        adminRequests += 1
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end('[]')
        return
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

async function withClient<T>(run: (kc: KeycloakClient) => Promise<T>): Promise<T> {
  const kc = KeycloakClient.create({
    serverUrl: origin,
    realm: 'r',
    clientId: 'app',
    clientSecret: SECRET,
  })
  try {
    return await run(kc)
  } finally {
    await kc.close()
  }
}

/** The call's auth error — a success or any other error fails the cell. */
async function authError(call: Promise<unknown>): Promise<KeycloakAuthError> {
  const err = await call.then(
    (value) => {
      throw new Error(`wanted an auth error, got ${JSON.stringify(value)}`)
    },
    (e: unknown) => e,
  )
  expect(err).toBeInstanceOf(KeycloakAuthError)
  expect(err).not.toBeInstanceOf(KeycloakTransportError)
  return err as KeycloakAuthError
}

function expectFailure(c: Cell, err: KeycloakAuthError, suffix: string): void {
  switch (c.want) {
    case 'code':
      expect(err.oauthError).toBe('invalid_client')
      return
    case 'suffix':
      expect(err.oauthError).toBeUndefined()
      expect(err.message.endsWith(suffix), err.message).toBe(true)
      expect(err.message).not.toContain('text/plain')
      if (c.type !== undefined) expect(err.message).not.toContain(c.type)
      return
    case 'withheld':
      expect(err.oauthError).toBeUndefined()
      for (const text of renderings(err)) expect(text.includes(SECRET), text).toBe(false)
      return
    case 'ok':
      throw new Error(`${c.name} wanted a success`)
  }
}

describe('introspection Content-Type', () => {
  it.each(INTROSPECTION_CELLS.map((c) => [c.name, c] as const))('%s', async (_name, c) => {
    introspectionCell = c
    if (c.want === 'ok') {
      const result = await withClient((kc) => kc.auth.introspect(INTROSPECTED))
      expect(result.active).toBe(true)
      expect(result.claims['sub']).toBe('u1')
      return
    }
    const err = await authError(withClient((kc) => kc.auth.introspect(INTROSPECTED)))
    expectFailure(c, err, INTROSPECTION_SUFFIX)
  })
})

describe('admin grant Content-Type', () => {
  it.each(ADMIN_CELLS.map((c) => [c.name, c] as const))('%s', async (_name, c) => {
    tokenCell = c
    adminRequests = 0
    const call = withClient(async (kc) => (await kc.admin()).users.search())
    if (c.want === 'ok') {
      await expect(call).resolves.toEqual([])
      expect(adminRequests).toBe(1)
      return
    }
    const err = await authError(call)
    expectFailure(c, err, TOKEN_SUFFIX)
    expect(adminRequests).toBe(0)
  })
})

/** `String`, `.message`, `JSON.stringify`, and the same three down the cause chain. */
function renderings(e: Error): string[] {
  const out: string[] = []
  for (let link: unknown = e; link instanceof Error; link = link.cause) {
    out.push(String(link), link.message, JSON.stringify(link))
  }
  return out
}
