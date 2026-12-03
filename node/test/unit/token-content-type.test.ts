/**
 * Token-endpoint Content-Type. The IdP's OAuth `error` is the auth error's code at any status, whatever the
 * Content-Type (including none). A 200 is a token only when the media type is application/json — the text before
 * the first ';', trimmed, ASCII case ignored. Cells are the pinned contract. Introspection and the admin
 * self-grant are not on this path.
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

interface Cell {
  readonly name: string
  readonly status: number
  /** Absent means the token response sends no Content-Type header. */
  readonly type?: string
  readonly body: string
  readonly ok: boolean
  /** `oauthError` when the call fails. `undefined` means none. */
  readonly code?: string
  readonly suffix: boolean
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

async function accessToken(run: (kc: KeycloakClient) => Promise<string>): Promise<string> {
  const kc = KeycloakClient.create({
    serverUrl: origin,
    realm: 'r',
    clientId: 'app',
    clientSecret: 's',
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
]

describe('token endpoint Content-Type', () => {
  it.each(CELLS.flatMap((c) => GRANTS.map(([name, run]) => [c, name, run] as const)))(
    '%s / %s',
    async (c, _name, run) => {
      cell = c
      if (c.ok) {
        await expect(accessToken(run)).resolves.toBe('t')
        return
      }
      const err = await accessToken(run).then(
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
      }
    },
  )
})
