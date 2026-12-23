/**
 * Every request the SDK sends carries one `User-Agent`. Before, it was whichever library sent it: `oauth4webapi/…` ·
 * `openid-client/…` for the grants, `jose/…` for the JWKS, undici's `node` for logout and admin.
 */
import { readFileSync } from 'node:fs'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterAll, beforeAll, beforeEach, expect, it } from 'vitest'
import { JwtValidator } from '../../src/jwt.js'
import { KeycloakClient } from '../../src/index.js'
import { USER_AGENT } from '../../src/user-agent.js'

const BODIES: Record<string, string> = {
  token: '{"access_token":"AT","token_type":"Bearer","expires_in":300}',
  introspect: '{"active":false}',
  certs: '{"keys":[]}',
}
const b64 = (s: string): string => Buffer.from(s).toString('base64url')
const FORGED = `${b64('{"alg":"RS256","kid":"k1"}')}.${b64('{"sub":"u"}')}.c2ln`

let server: Server
let origin = ''
const sent: Array<[string, string | undefined]> = []

beforeAll(async () => {
  server = createServer((req, res) => {
    const lane = new URL(req.url ?? '/', 'http://x').pathname.split('/').at(-1) ?? ''
    sent.push([lane, req.headers['user-agent']])
    req.resume()
    req.on('end', () => {
      if (lane === 'logout') return res.writeHead(204).end()
      res.setHeader('content-type', 'application/json')
      return res.end(BODIES[lane] ?? '{"id":"u1"}')
    })
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
})
afterAll(() => new Promise((resolve) => server.close(resolve)))
beforeEach(() => {
  sent.length = 0
})

it('sends the SDK user agent on every lane, raw() included', async () => {
  const kc = KeycloakClient.create({
    serverUrl: origin,
    realm: 'r',
    clientId: 'c',
    clientSecret: 's',
  })
  try {
    const { auth } = kc
    await auth.clientCredentialsToken()
    await auth.introspect('t')
    await auth.logout('rt')
    await expect(auth.validate(FORGED)).rejects.toThrow()
    const admin = await kc.admin()
    await admin.users.get('u1')
    await admin.raw().users.findOne({ id: 'u2' })
  } finally {
    await kc.close()
  }
  const lanes = ['token', 'introspect', 'logout', 'certs', 'token', 'u1', 'u2']
  expect(sent).toEqual(lanes.map((lane) => [lane, USER_AGENT]))
})

it('sends it from a validator built without a client', async () => {
  const validator = JwtValidator.forJwksUri(`${origin}/certs`, {
    issuer: 'i',
    audience: 'c',
    allowedAlgs: ['RS256'],
    clockSkewSeconds: 30,
    jwksMinRefetchSeconds: 30,
  })
  await expect(validator.validate(FORGED)).rejects.toThrow()
  expect(sent).toEqual([['certs', USER_AGENT]])
})

it('names the version package.json declares', () => {
  const pkg = JSON.parse(readFileSync(new URL('../../package.json', import.meta.url), 'utf8')) as {
    version: string
  }
  expect(USER_AGENT).toBe(`keycloak-sdk-node/${pkg.version}`)
})
