/**
 * `connectTimeoutMs` bounds the connect phase of every SDK request (registry `node-connect-timeout-unused`). Before
 * the fix the field was validated and defaulted but read by nothing: each fetch carried only
 * `AbortSignal.timeout(readTimeoutMs)`, so a connect that never completed waited for the global dispatcher's own
 * connect timeout (undici's 10 s) or the read deadline, whichever came first — never the configured value.
 *
 * "Connect" in undici is the TCP connect **and**, for `https:`, the TLS handshake: its connect timer is cleared on
 * `secureConnect`. A loopback TCP server that accepts and never writes stalls the handshake deterministically — no
 * unroutable address, no internet. Each lane is called through the public API with `connectTimeoutMs` 300 and
 * `readTimeoutMs` 20,000, and must fail with undici's `UND_ERR_CONNECT_TIMEOUT` in the cause chain well before the
 * global dispatcher's 10 s.
 *
 * The close tests pin that `close()` releases the connection pool the client owns: a request made through the same
 * client afterwards rejects as a transport failure, where it succeeded before.
 */
import { createServer as createHttpServer, type Server } from 'node:http'
import { createServer as createTcpServer, type Server as TcpServer, type Socket } from 'node:net'
import type { AddressInfo } from 'node:net'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { AdminClient } from '../../src/admin/index.js'
import { AuthClient } from '../../src/auth.js'
import { defineConfig, type KeycloakConfig } from '../../src/config.js'
import { KeycloakClient, KeycloakTransportError } from '../../src/index.js'

const CONNECT_MS = 300
const READ_MS = 20_000
/** Far under undici's own 10 s connect timeout and the 20 s read deadline; slack for a slow CI machine. */
const BOUND_MS = 3_000

let tcp: TcpServer
let stalledOrigin = ''
const sockets: Socket[] = []

let http: Server
let liveOrigin = ''

beforeAll(async () => {
  tcp = createTcpServer((socket) => {
    socket.on('error', () => undefined)
    sockets.push(socket) // accepted, never written to — the TLS ClientHello goes unanswered
  })
  await new Promise<void>((resolve) => tcp.listen(0, '127.0.0.1', resolve))
  stalledOrigin = `https://127.0.0.1:${(tcp.address() as AddressInfo).port}`

  http = createHttpServer((req, res) => {
    req.resume()
    req.on('end', () => {
      res.setHeader('content-type', 'application/json')
      if (req.url?.includes('/protocol/openid-connect/token') === true) {
        res.end(JSON.stringify({ access_token: 'a', token_type: 'Bearer', expires_in: 60 }))
      } else {
        res.end('[]')
      }
    })
  })
  await new Promise<void>((resolve) => http.listen(0, '127.0.0.1', resolve))
  liveOrigin = `http://127.0.0.1:${(http.address() as AddressInfo).port}`
})

afterAll(async () => {
  for (const socket of sockets.splice(0)) socket.destroy()
  await new Promise<void>((resolve) => tcp.close(() => resolve()))
  http.closeAllConnections()
  await new Promise<void>((resolve) => http.close(() => resolve()))
})

function config(serverUrl: string): KeycloakConfig {
  return defineConfig({
    serverUrl,
    realm: 'r',
    clientId: 'c',
    clientSecret: 's',
    connectTimeoutMs: CONNECT_MS,
    readTimeoutMs: READ_MS,
  })
}

const provider = { getAccessToken: () => Promise.resolve('AT') }

/** A JWT whose header names an allowed alg and a kid — validation reaches the JWKS fetch before anything else fails. */
function unsignedJwt(): string {
  const part = (v: object): string => Buffer.from(JSON.stringify(v)).toString('base64url')
  return `${part({ alg: 'RS256', kid: 'k', typ: 'JWT' })}.${part({ sub: 'x' })}.c2ln`
}

function codesInChain(e: unknown): string[] {
  const codes: string[] = []
  let cur: unknown = e
  for (let depth = 0; cur instanceof Error && depth < 10; depth++) {
    const code = (cur as { code?: unknown }).code
    if (typeof code === 'string') codes.push(code)
    cur = (cur as { cause?: unknown }).cause
  }
  return codes
}

const PENDING = Symbol('still pending')

/** Runs `op`; the outcome is its rejection, or {@link PENDING} when it has not settled within {@link BOUND_MS}. */
async function outcome(op: () => Promise<unknown>): Promise<{ ms: number; error: unknown }> {
  const started = performance.now()
  let timer: NodeJS.Timeout | undefined
  const guard = new Promise<typeof PENDING>((resolve) => {
    timer = setTimeout(() => resolve(PENDING), BOUND_MS)
  })
  try {
    const settled = await Promise.race([
      op().then(
        () => new Error('expected a failure'),
        (e: unknown) => e,
      ),
      guard,
    ])
    return { ms: performance.now() - started, error: settled }
  } finally {
    clearTimeout(timer)
  }
}

const LANES: Array<[string, (cfg: KeycloakConfig) => Promise<unknown>]> = [
  ['client credentials grant', (cfg) => new AuthClient(cfg).clientCredentialsToken()],
  ['introspection', (cfg) => new AuthClient(cfg).introspect('t')],
  ['logout', (cfg) => new AuthClient(cfg).logout('r')],
  ['JWKS', (cfg) => new AuthClient(cfg).validate(unsignedJwt())],
  ['admin facade', async (cfg) => (await AdminClient.create(cfg, provider)).realms.list()],
  ['admin raw()', async (cfg) => (await AdminClient.create(cfg, provider)).raw().realms.find()],
]

describe('connectTimeoutMs bounds the connect phase', () => {
  it.each(LANES)(
    'connectTimeoutMs dispatcher — %s fails at the connect timeout, not the read deadline',
    async (_lane, run) => {
      const { ms, error } = await outcome(() => run(config(stalledOrigin)))
      expect(error).not.toBe(PENDING)
      expect(codesInChain(error)).toContain('UND_ERR_CONNECT_TIMEOUT')
      expect(ms).toBeLessThan(BOUND_MS)
    },
  )

  it('connectTimeoutMs dispatcher — the facade grant fails as a KeycloakTransportError', async () => {
    const { error } = await outcome(() =>
      KeycloakClient.create({
        serverUrl: stalledOrigin,
        realm: 'r',
        clientId: 'c',
        clientSecret: 's',
        connectTimeoutMs: CONNECT_MS,
        readTimeoutMs: READ_MS,
      }).auth.clientCredentialsToken(),
    )
    expect(error).toBeInstanceOf(KeycloakTransportError)
  })
})

describe('close() releases the connection pool the client owns', () => {
  it('connectTimeoutMs dispatcher — AuthClient.close closes its agent; later requests reject', async () => {
    const auth = new AuthClient(config(liveOrigin))
    expect((await auth.clientCredentialsToken()).accessToken).toBe('a')
    await auth.close()
    await expect(auth.clientCredentialsToken()).rejects.toBeInstanceOf(KeycloakTransportError)
    await expect(auth.logout('r')).rejects.toBeInstanceOf(KeycloakTransportError)
    await expect(auth.introspect('t')).rejects.toBeInstanceOf(KeycloakTransportError)
    // The JWKS fetch of its validator goes through the same, closed pool (a validation error carrying undici's cause).
    const jwks = await auth.validate(unsignedJwt()).then(
      () => undefined,
      (e: unknown) => e,
    )
    expect(codesInChain(jwks)).toContain('UND_ERR_DESTROYED')
  })

  it('connectTimeoutMs dispatcher — AdminClient.close closes its agent; facade and raw() reject', async () => {
    const admin = await AdminClient.create(config(liveOrigin), provider)
    expect(await admin.realms.list()).toEqual([])
    expect(await admin.raw().realms.find()).toEqual([])
    await admin.close()
    await expect(admin.realms.list()).rejects.toBeInstanceOf(KeycloakTransportError)
    await expect(admin.raw().realms.find()).rejects.toThrow()
  })

  it('connectTimeoutMs dispatcher — close() is idempotent', async () => {
    const kc = KeycloakClient.create({
      serverUrl: liveOrigin,
      realm: 'r',
      clientId: 'c',
      clientSecret: 's',
    })
    await kc.admin()
    await kc.close()
    await expect(kc.close()).resolves.toBeUndefined()
    const auth = new AuthClient(config(liveOrigin))
    await auth.close()
    await expect(auth.close()).resolves.toBeUndefined()
  })
})
