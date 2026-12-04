/**
 * Token-endpoint Content-Type. The IdP's OAuth `error` is the auth error's code at any status, whatever the
 * Content-Type (including none). A 200 is a token only when the media type is application/json — the text before
 * the first ';', trimmed, ASCII case ignored. Cells are the pinned contract. Introspection is not on this path.
 * `kc.admin()` is: `client.ts` builds it over `ClientCredentialsTokenProvider(this.auth)`, so the token request
 * is `clientCredentialsToken`.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import {
  ClientCredentialsTokenProvider,
  KeycloakAuthError,
  KeycloakClient,
  KeycloakTransportError,
} from '../../src/index.js'
import { discoveryDocument } from './fake-idp.js'

const ERR = '{"error":"invalid_grant","error_description":"x"}'
const TOK = '{"access_token":"t","token_type":"Bearer","expires_in":60}'
const SUFFIX = 'token response Content-Type is not application/json'
/** Code-shaped, so only the overlap with the secret the request sent keeps it out of `oauthError`. */
const SECRET = 'zebrasecretjk'
/** U+00A0 — built from its code point, so the source holds no invisible character. */
const NBSP = String.fromCharCode(0xa0)
/** A usable token beside a member whose value is not UTF-8 (0xC3 0x28). */
const TOK_NOT_UTF8 = Buffer.concat([
  Buffer.from('{"access_token":"t","token_type":"Bearer","expires_in":60,"x":"'),
  Buffer.from([0xc3, 0x28]),
  Buffer.from('"}'),
])

interface Cell {
  readonly name: string
  readonly status: number
  /** Absent means the token response sends no Content-Type header. */
  readonly type?: string
  readonly body: string | Buffer
  readonly ok: boolean
  /** `oauthError` when the call fails. `undefined` means none. */
  readonly code?: string
  readonly suffix: boolean
  /** When set, the client sends it and no rendering of the error may show it. */
  readonly secret?: string
}

const CELLS: readonly Cell[] = [
  {
    name: 'a1',
    status: 400,
    type: 'application/json',
    body: ERR,
    ok: false,
    code: 'invalid_grant',
    suffix: false,
  },
  {
    name: 'a2',
    status: 400,
    type: 'text/plain',
    body: ERR,
    ok: false,
    code: 'invalid_grant',
    suffix: false,
  },
  { name: 'a3', status: 400, body: ERR, ok: false, code: 'invalid_grant', suffix: false },
  {
    name: 'b2',
    status: 201,
    type: 'text/plain',
    body: ERR,
    ok: false,
    code: 'invalid_grant',
    suffix: false,
  },
  {
    name: 'c1',
    status: 503,
    type: 'text/plain',
    body: ERR,
    ok: false,
    code: 'invalid_grant',
    suffix: false,
  },
  {
    name: 'd1',
    status: 200,
    type: 'text/plain',
    body: ERR,
    ok: false,
    code: 'invalid_grant',
    suffix: false,
  },
  { name: 'd2', status: 200, type: 'text/plain', body: TOK, ok: false, suffix: true },
  {
    name: 'd3',
    status: 200,
    type: 'application/json; charset=utf-8',
    body: TOK,
    ok: true,
    suffix: false,
  },
  { name: 'd4', status: 200, body: TOK, ok: false, suffix: true },
  { name: 'd0', status: 200, type: 'application/json', body: TOK, ok: true, suffix: false },
  // A form is not a JSON object. At 200 that is not a token, and no code is carried.
  {
    name: 'd5',
    status: 200,
    type: 'text/plain',
    body: 'error=invalid_grant',
    ok: false,
    suffix: true,
  },
  {
    name: 'd6',
    status: 200,
    type: 'application/x-www-form-urlencoded',
    body: 'error=invalid_grant',
    ok: false,
    suffix: true,
  },
  // The IdP's `error` is the client secret the request sent.
  {
    name: 'e400',
    status: 400,
    type: 'text/plain',
    body: `{"error":"${SECRET}"}`,
    ok: false,
    suffix: false,
    secret: SECRET,
  },
  {
    name: 'e200',
    status: 200,
    type: 'text/plain',
    body: `{"error":"${SECRET}"}`,
    ok: false,
    suffix: false,
    secret: SECRET,
  },
  // The media type is trimmed of SP and HTAB only (batch r R5) — NBSP (0xA0) is no whitespace there. Main trimmed it
  // (`String.prototype.trim`) and took the token.
  { name: 'r9', status: 200, type: `application/json${NBSP}`, body: TOK, ok: false, suffix: true },
  {
    name: 'r9a',
    status: 200,
    type: `${NBSP}application/json`,
    body: TOK,
    ok: false,
    suffix: true,
  },
  {
    name: 'r9b',
    status: 200,
    type: `application/json${NBSP}; charset=utf-8`,
    body: TOK,
    ok: false,
    suffix: true,
  },
  // Control: SP and HTAB before the ';' are trimmed.
  {
    name: 'r9c',
    status: 200,
    type: 'application/json \t; charset=utf-8',
    body: TOK,
    ok: true,
    suffix: false,
  },
  // The Content-Type is judged before the body (batch r R3): a 200 that is not application/json is refused for that,
  // whatever its body — not UTF-8 (main: "token response is not valid UTF-8"), an unpaired surrogate escape (main: "holds
  // an unpaired surrogate escape"), a repeated name.
  { name: 'y1', status: 200, type: 'text/plain', body: TOK_NOT_UTF8, ok: false, suffix: true },
  {
    name: 'y1s',
    status: 200,
    type: 'text/plain',
    body: '{"access_token":"t","token_type":"Bearer","expires_in":60,"x":"\\ud800"}',
    ok: false,
    suffix: true,
  },
  {
    name: 'y2',
    status: 200,
    type: 'text/plain',
    body: '{"access_token":"t","token_type":"Bearer","expires_in":60,"o":{"a":1,"a":2}}',
    ok: false,
    suffix: true,
  },
  { name: 'y1n', status: 200, body: TOK_NOT_UTF8, ok: false, suffix: true },
]

let server: Server
let origin = ''
let cell: Cell = CELLS[0]!

beforeAll(async () => {
  server = createServer((req, res) => {
    const chunks: Buffer[] = []
    req.on('data', (c: Buffer) => chunks.push(c))
    req.on('end', () => {
      const path = new URL(req.url ?? '/', origin).pathname
      if (path === '/realms/r/.well-known/openid-configuration') {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(JSON.stringify(discoveryDocument(`${origin}/realms/r`)))
        return
      }
      if (!path.endsWith('/protocol/openid-connect/token')) {
        res.writeHead(404)
        res.end()
        return
      }
      if (cell.type === undefined) res.writeHead(cell.status)
      else res.writeHead(cell.status, { 'content-type': cell.type })
      res.end(cell.body)
    })
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
})

afterAll(async () => {
  await new Promise<void>((resolve) => server.close(() => resolve()))
})

async function accessToken(
  run: (kc: KeycloakClient) => Promise<string>,
  secret = 's',
): Promise<string> {
  const kc = KeycloakClient.create({
    serverUrl: origin,
    realm: 'r',
    clientId: 'app',
    clientSecret: secret,
  })
  try {
    return await run(kc)
  } finally {
    await kc.close()
  }
}

const GRANTS: ReadonlyArray<readonly [string, (kc: KeycloakClient) => Promise<string>]> = [
  ['clientCredentialsToken', (kc) => kc.auth.clientCredentialsToken().then((ts) => ts.accessToken)],
  ['provider', (kc) => new ClientCredentialsTokenProvider(kc.auth).getAccessToken()],
  ['refresh', (kc) => kc.auth.refresh('rt').then((ts) => ts.accessToken)],
  [
    'exchangeCode',
    (kc) =>
      kc.auth
        .exchangeCode('code', 'https://app.example/cb', 'verifier')
        .then((ts) => ts.accessToken),
  ],
  [
    'admin',
    async (kc) => {
      await kc.admin()
      return 't'
    },
  ],
]

describe('token endpoint Content-Type', () => {
  it.each(CELLS.flatMap((c) => GRANTS.map(([name, run]) => [c, name, run] as const)))(
    '%s / %s',
    async (c, _name, run) => {
      cell = c
      if (c.ok) {
        await expect(accessToken(run, c.secret)).resolves.toBe('t')
        return
      }
      const err = await accessToken(run, c.secret).then(
        (token) => {
          throw new Error(`wanted an auth error, got token ${token}`)
        },
        (e: unknown) => e,
      )
      expect(err).toBeInstanceOf(KeycloakAuthError)
      expect(err).not.toBeInstanceOf(KeycloakTransportError)
      const auth = err as KeycloakAuthError
      expect(auth.oauthError).toBe(c.code)
      if (c.suffix) {
        expect(auth.message.endsWith(SUFFIX)).toBe(true)
        expect(auth.message).not.toContain('text/plain')
        if (c.type !== undefined) expect(auth.message).not.toContain(c.type)
      }
      if (c.secret !== undefined) {
        for (const text of guardRenderings(auth)) {
          expect(text.includes(c.secret), text).toBe(false)
        }
      }
    },
  )
})

/** `String`, `.message`, `JSON.stringify`, and the same three down the cause chain. */
function guardRenderings(e: Error): string[] {
  const out: string[] = []
  for (let link: unknown = e; link instanceof Error; link = link.cause) {
    out.push(String(link), link.message, JSON.stringify(link))
  }
  return out
}
