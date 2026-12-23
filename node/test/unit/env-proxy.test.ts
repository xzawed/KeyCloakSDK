/**
 * Node's own proxy switch (`NODE_USE_ENV_PROXY=1` / `--use-env-proxy`) covers the SDK's requests too. Every request
 * carries the SDK's own dispatcher, which wins over the global one Node configures — before the fix an application that
 * had turned the switch on sent everything through its proxy except the SDK's calls.
 *
 * The stub Keycloak speaks TLS with a certificate from the test CA and requires a client certificate, so a pass also
 * proves that `tls` reaches the handshake with Keycloak inside the CONNECT tunnel. Without the switch the proxy
 * variables stay ignored: 1.x never read them.
 */
import { readFileSync } from 'node:fs'
import { createServer as createHttpServer, type Server as HttpServer } from 'node:http'
import { createServer, type Server } from 'node:https'
import { connect, type AddressInfo, type Socket } from 'node:net'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { AdminClient } from '../../src/admin/index.js'
import { AuthClient } from '../../src/auth.js'
import { defineConfig, type KeycloakConfig } from '../../src/config.js'
import { envProxyEnabled } from '../../src/connect-pool.js'
import { KeycloakConfigError, KeycloakTransportError } from '../../src/errors.js'

const FIXTURES = new URL('../fixtures/tls/', import.meta.url)
const pem = (name: string): string =>
  readFileSync(new URL(name, FIXTURES), 'utf8').replaceAll('TESTING KEY', 'PRIVATE KEY')

let keycloak: Server
let target = ''
let proxy: HttpServer
let proxyPort = 0
let connects: Array<{ target: string; authorization?: string }> = []
let refuse = false
const sockets = new Set<Socket>()

const listen = (s: Server | HttpServer): Promise<number> =>
  new Promise((resolve) =>
    s.listen(0, '127.0.0.1', () => resolve((s.address() as AddressInfo).port)),
  )

beforeAll(async () => {
  keycloak = createServer(
    {
      key: pem('server-key.pem'),
      cert: pem('server.pem'),
      ca: pem('ca.pem'),
      requestCert: true,
      rejectUnauthorized: true,
    },
    (req, res) => {
      req.resume()
      req.on('end', () => {
        res.setHeader('content-type', 'application/json')
        res.end(
          req.url?.endsWith('/token') === true
            ? JSON.stringify({ access_token: 'AT', token_type: 'Bearer', expires_in: 300 })
            : '[]',
        )
      })
    },
  )
  target = `127.0.0.1:${await listen(keycloak)}`

  proxy = createHttpServer()
  proxy.on('connect', (req, client: Socket) => {
    connects.push({ target: req.url ?? '', authorization: req.headers['proxy-authorization'] })
    client.on('error', () => undefined)
    if (refuse) {
      client.end('HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\n\r\n')
      return
    }
    const upstream = connect(Number(target.split(':')[1]), '127.0.0.1', () => {
      client.write('HTTP/1.1 200 Connection established\r\n\r\n')
      upstream.pipe(client).pipe(upstream)
    })
    upstream.on('error', () => client.destroy())
    for (const s of [client, upstream]) sockets.add(s)
  })
  proxyPort = await listen(proxy)
})

afterAll(async () => {
  for (const s of sockets) s.destroy()
  for (const s of [keycloak, proxy]) {
    s.closeAllConnections()
    await new Promise<void>((resolve) => s.close(() => resolve()))
  }
})

beforeEach(() => {
  connects = []
  refuse = false
  // 실행 환경의 프록시 변수를 지운다 — 소문자가 대문자를 이긴다.
  for (const name of [
    'HTTP_PROXY',
    'HTTPS_PROXY',
    'NO_PROXY',
    'NODE_USE_ENV_PROXY',
    'NODE_OPTIONS',
  ]) {
    vi.stubEnv(name, undefined)
    vi.stubEnv(name.toLowerCase(), undefined)
  }
  vi.stubEnv('HTTPS_PROXY', `http://127.0.0.1:${proxyPort}`)
})
afterEach(() => vi.unstubAllEnvs())

const config = (): KeycloakConfig =>
  defineConfig({
    serverUrl: `https://${target}`,
    realm: 'r',
    clientId: 'c',
    clientSecret: 's',
    tls: { ca: pem('ca.pem'), cert: pem('client.pem'), key: pem('client-key.pem') },
  })

async function grant(): Promise<string> {
  const auth = new AuthClient(config())
  try {
    return (await auth.clientCredentialsToken()).accessToken
  } finally {
    await auth.close()
  }
}

describe('NODE_USE_ENV_PROXY', () => {
  it('sends the grant and the admin requests through HTTPS_PROXY, with the configured TLS inside the tunnel', async () => {
    vi.stubEnv('NODE_USE_ENV_PROXY', '1')
    expect(await grant()).toBe('AT')
    expect(connects).toEqual([{ target, authorization: undefined }])

    const admin = await AdminClient.create(config(), {
      getAccessToken: () => Promise.resolve('AT'),
    })
    try {
      expect(await admin.realms.list()).toEqual([])
      expect(await admin.raw().realms.find()).toEqual([])
    } finally {
      await admin.close()
    }
    expect(connects.length).toBeGreaterThan(1)
    expect(new Set(connects.map((c) => c.target))).toEqual(new Set([target]))
  })

  it('leaves the proxy variables alone when the switch is off', async () => {
    expect(await grant()).toBe('AT')
    vi.stubEnv('NODE_USE_ENV_PROXY', '0')
    expect(await grant()).toBe('AT')
    expect(connects).toEqual([])
  })

  it('goes direct to a host that NO_PROXY names', async () => {
    vi.stubEnv('NODE_USE_ENV_PROXY', '1')
    vi.stubEnv('NO_PROXY', '127.0.0.1')
    expect(await grant()).toBe('AT')
    expect(connects).toEqual([])
  })

  it('sends the proxy URL credentials to the proxy only, and a refusal does not quote them', async () => {
    vi.stubEnv('NODE_USE_ENV_PROXY', '1')
    vi.stubEnv('HTTPS_PROXY', `http://puser:pr0xy-pw@127.0.0.1:${proxyPort}`)
    refuse = true
    const e = await grant().catch((x: unknown) => x)
    expect(e).toBeInstanceOf(KeycloakTransportError)
    expect(connects[0]?.authorization).toBe(
      `Basic ${Buffer.from('puser:pr0xy-pw').toString('base64')}`,
    )
    let text = ''
    for (let c: unknown = e; c instanceof Error; c = c.cause)
      text += `${c.stack} ${JSON.stringify(c)}`
    expect(text).not.toContain('pr0xy-pw')
    expect(text).not.toContain(Buffer.from('puser:pr0xy-pw').toString('base64'))
  })

  it.each(['puser:pr0xy-pw@proxy', 'ftp://puser:pr0xy-pw@proxy', 'http://puser:%zz@proxy'])(
    'refuses an unusable proxy URL as a config error that does not quote it: %s',
    (url) => {
      vi.stubEnv('NODE_USE_ENV_PROXY', '1')
      vi.stubEnv('HTTPS_PROXY', url)
      let e: unknown
      try {
        new AuthClient(config())
      } catch (x) {
        e = x
      }
      expect(e).toBeInstanceOf(KeycloakConfigError)
      expect((e as Error).message).toBe('HTTP_PROXY or HTTPS_PROXY is not a usable proxy URL')
      expect((e as Error).cause).toBeUndefined()
    },
  )

  it('fails a request made after close', async () => {
    vi.stubEnv('NODE_USE_ENV_PROXY', '1')
    const auth = new AuthClient(config())
    await auth.clientCredentialsToken()
    await auth.close()
    await auth.close()
    await expect(auth.clientCredentialsToken()).rejects.toBeInstanceOf(KeycloakTransportError)
  })
})

describe('envProxyEnabled', () => {
  it.each([
    [{}, [], false],
    [{ NODE_USE_ENV_PROXY: '1' }, [], true],
    [{ NODE_USE_ENV_PROXY: '0' }, [], false],
    [{}, ['--use-env-proxy'], true],
    [{ NODE_OPTIONS: '--no-warnings --use-env-proxy' }, [], true],
    [{ NODE_OPTIONS: '--use-env-proxy-x' }, [], false],
  ])('%j %j → %s', (env, execArgv, expected) => {
    expect(envProxyEnabled(env, execArgv)).toBe(expected)
  })
})
