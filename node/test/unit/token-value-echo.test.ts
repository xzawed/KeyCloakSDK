/**
 * Token value echo: a JWT rejection from the SDK's own validator quotes no value the token chose — header kid, alg
 * and crit, claims iss, aud, azp, payload typ — neither in the message nor anywhere in its `cause` chain, nor in `String()`,
 * `stack` or `util.inspect` of the top error. Each kind keeps its own fixed text, and no message carries a CR or LF.
 *
 * jose's messages are fixed except the one naming an unknown `crit` entry, which src/jwt.ts refuses first; `scrubCause`
 * rebuilds the cause from name · message · code · stack. ⚠️ An unresolved kid inside the refetch window throws the very
 * `JWKSNoMatchingKey` jose throws after a refetch (src/jwt.ts), so the two kid cases share one text — one kind here.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { inspect } from 'node:util'
import { afterAll, beforeAll, expect, it } from 'vitest'
import { generateKeyPair, exportJWK, SignJWT, type CryptoKey } from 'jose'
import { JwtValidator, type JwtValidatorOptions } from '../../src/jwt.js'

const ISS = 'https://kc.example.com/realms/test'
const OPTS: JwtValidatorOptions = {
  issuer: ISS,
  audience: 'my-client',
  allowedAlgs: ['RS256'],
  clockSkewSeconds: 30,
  jwksMinRefetchSeconds: 30,
}

let server: Server
let jwksUri: string
let priv: CryptoKey

beforeAll(async () => {
  const kp = await generateKeyPair('RS256')
  priv = kp.privateKey
  const body = JSON.stringify({
    keys: [{ ...(await exportJWK(kp.publicKey)), kid: 'k1', use: 'sig', alg: 'RS256' }],
  })
  server = createServer((_req, res) => {
    res.writeHead(200, { 'content-type': 'application/json' })
    res.end(body)
  })
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  jwksUri = `http://127.0.0.1:${(server.address() as AddressInfo).port}/certs`
})
afterAll(async () => {
  await new Promise<void>((r) => server.close(() => r()))
})

const sign = (payload: Record<string, unknown>, kid = 'k1') =>
  new SignJWT({ typ: 'Bearer', aud: 'my-client', sub: 'u', iss: ISS, ...payload })
    .setProtectedHeader({ alg: 'RS256', kid })
    .setIssuedAt()
    .setExpirationTime('5m')
    .sign(priv)

const b64 = (o: unknown) => Buffer.from(JSON.stringify(o)).toString('base64url')
const raw = (header: Record<string, unknown>, payload: Record<string, unknown>) =>
  `${b64(header)}.${b64(payload)}.AAAA`

/** Every text a consumer can print from the error: String() · stack · inspect of the top, then each cause's message. */
function texts(error: unknown): string[] {
  const out = [String(error), inspect(error, { depth: 10 })]
  let link: unknown = error
  while (link instanceof Error) {
    out.push(link.message, String(link.stack))
    link = (link as { cause?: unknown }).cause
  }
  return out
}

it('quotes no value the token chose, with one distinct fixed text per kind', async () => {
  const kidValidator = JwtValidator.forJwksUri(jwksUri, OPTS)
  await kidValidator.validate(await sign({})) // warm load
  const v = JwtValidator.forJwksUri(jwksUri, OPTS)
  const now = Math.floor(Date.now() / 1000)
  // [case, kind, run] — the two kid cases are one kind (header comment).
  const cases: [string, string, () => Promise<unknown>][] = [
    [
      'unknown kid after refetch',
      'kid',
      async () => kidValidator.validate(await sign({}, 'KIDCANARY\r\nINJECTED-LINE')),
    ],
    [
      'unknown kid rate-limited',
      'kid',
      async () => kidValidator.validate(await sign({}, 'KIDCANARY2\r\nINJECTED-LINE')),
    ],
    [
      'alg refused',
      'alg',
      () =>
        v.validate(
          raw({ alg: 'XXALGCANARY\r\nINJ', kid: 'k1' }, { sub: 'u', iss: ISS, exp: now + 300 }),
        ),
    ],
    // jose 는 모르는 crit 이름을 그대로 인용한다 — 서명을 보기 전이라 키 없이 닿는다(2026-12-23 실측).
    [
      'unknown crit header parameter',
      'crit',
      () =>
        v.validate(
          raw(
            { alg: 'RS256', kid: 'k1', crit: ['CRITCANARY\r\nINJ'], 'CRITCANARY\r\nINJ': 1 },
            { sub: 'u', iss: ISS, exp: now + 300 },
          ),
        ),
    ],
    ['iss mismatch', 'iss', async () => v.validate(await sign({ iss: 'ISSCANARY\r\nX' }))],
    ['aud mismatch', 'aud', async () => v.validate(await sign({ aud: 'AUDCANARY\r\nX' }))],
    ['payload typ wrong', 'typ', async () => v.validate(await sign({ typ: 'TYPCANARY\r\nX' }))],
    [
      'azp mismatch on the id_token path',
      'azp',
      async () =>
        v.withAudience('my-client').validate(await sign({ typ: 'ID', azp: 'AZPCANARY\r\nX' })),
    ],
  ]

  const failures: string[] = []
  const byKind = new Map<string, Set<string>>()
  for (const [name, kind, run] of cases) {
    const outcome = await run().then(
      () => undefined,
      (e: unknown) => e,
    )
    if (!(outcome instanceof Error)) {
      failures.push(`${name}: accepted, want a rejection`)
      continue
    }
    if (/[\r\n]/.test(outcome.message)) failures.push(`${name}: top message carries CR/LF`)
    texts(outcome).forEach((t, i) => {
      if (t.includes('CANARY'))
        failures.push(
          `${name}: text[${i}] quotes the token's value: ${JSON.stringify(t.slice(0, 200))}`,
        )
    })
    byKind.set(kind, (byKind.get(kind) ?? new Set()).add(outcome.message))
  }
  expect(failures).toEqual([])
  // One text per kind, and no two kinds share one.
  const perKind = [...byKind.values()]
  expect(perKind.every((s) => s.size === 1)).toBe(true)
  expect(new Set(perKind.flatMap((s) => [...s])).size).toBe(byKind.size)
  expect(byKind.size).toBe(7)
})
