/**
 * A header with no non-empty string `kid` is refused before the key lookup and any JWKS request, with the unknown kid's error
 * (registry `kid-missing-divergent`) — Keycloak writes a kid on every token, and a refetch cannot add one. Before, jose
 * took the one key matching the alg: with Keycloak's default JWKS shape (an RS256 `sig` key plus an RSA-OAEP `enc` key)
 * a token without a kid was accepted (measured 2026-12-18).
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { errors as joseErrors, exportJWK, generateKeyPair, SignJWT, type CryptoKey } from 'jose'
import { KeycloakTokenValidationError } from '../../src/errors.js'
import { JwtValidator, type JwtValidatorOptions } from '../../src/jwt.js'

const ISS = 'https://kc.example.com/realms/test'
const OPTS: JwtValidatorOptions = {
  issuer: ISS,
  audience: 'my-client',
  allowedAlgs: ['RS256'],
  clockSkewSeconds: 30,
  jwksMinRefetchSeconds: 30,
}
const UNKNOWN_KID = 'JWT validation failed: no applicable key found in the JSON Web Key Set'

let server: Server
let jwksUri: string
let priv: CryptoKey
let hits = 0

beforeAll(async () => {
  const sig = await generateKeyPair('RS256')
  const enc = await generateKeyPair('RSA-OAEP', { extractable: true })
  priv = sig.privateKey
  const body = JSON.stringify({
    keys: [
      { ...(await exportJWK(sig.publicKey)), kid: 'k1', use: 'sig', alg: 'RS256' },
      { ...(await exportJWK(enc.publicKey)), kid: 'enc1', use: 'enc', alg: 'RSA-OAEP' },
    ],
  })
  server = createServer((_req, res) => {
    hits++
    res.writeHead(200, { 'content-type': 'application/json' })
    res.end(body)
  })
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  jwksUri = `http://127.0.0.1:${(server.address() as AddressInfo).port}/certs`
})
afterAll(async () => {
  await new Promise<void>((r) => server.close(() => r()))
})
beforeEach(() => {
  hits = 0
})

const sign = (header: Record<string, unknown>, typ = 'Bearer') =>
  new SignJWT({ typ, aud: 'my-client', azp: 'my-client', sub: 'u', iss: ISS })
    .setProtectedHeader({ alg: 'RS256', ...header })
    .setIssuedAt()
    .setExpirationTime('5m')
    .sign(priv)

describe('kid missing', () => {
  it.each([
    ['no kid', {}],
    ['a kid that is not a string', { kid: 7 }],
    ['an empty kid', { kid: '' }],
  ])(
    'refuses a header with %s on the access path, before any JWKS request',
    async (_name, header) => {
      const v = JwtValidator.forJwksUri(jwksUri, OPTS)
      const error = await v.validate(await sign(header)).catch((e: unknown) => e)
      expect(error).toBeInstanceOf(KeycloakTokenValidationError)
      expect((error as Error).message).toBe(UNKNOWN_KID)
      expect(((error as Error).cause as Error).name).toBe(joseErrors.JWKSNoMatchingKey.name)
      expect(hits).toBe(0)
    },
  )

  it('refuses a header with no kid on the id_token path', async () => {
    const v = JwtValidator.forJwksUri(jwksUri, OPTS).withAudience('my-client')
    await expect(v.validate(await sign({}, 'ID'))).rejects.toThrow(UNKNOWN_KID)
    expect(hits).toBe(0)
  })

  it('control: the kid that names the signing key is accepted on both paths', async () => {
    const v = JwtValidator.forJwksUri(jwksUri, OPTS)
    expect((await v.validate(await sign({ kid: 'k1' }))).subject).toBe('u')
    expect(
      (await v.withAudience('my-client').validate(await sign({ kid: 'k1' }, 'ID'))).subject,
    ).toBe('u')
  })

  it('control: an alg outside the pin keeps the pin refusal, kid or not', async () => {
    const v = JwtValidator.forJwksUri(jwksUri, OPTS)
    const b64 = (o: unknown) => Buffer.from(JSON.stringify(o)).toString('base64url')
    const token = `${b64({ alg: 'none' })}.${b64({ typ: 'Bearer', aud: 'my-client', iss: ISS })}.`
    const error = await v.validate(token).catch((e: unknown) => e)
    expect((error as Error).message).not.toBe(UNKNOWN_KID)
    expect(hits).toBe(0)
  })
})
