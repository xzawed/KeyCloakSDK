/**
 * `exp` must be a finite number (registry `jwt-signed-token-divergences`). `JSON.parse('1e400')` is `Infinity`, which jose
 * takes as a number later than any clock: a token the realm key signed with it never expired.
 */
import { createSign, generateKeyPairSync } from 'node:crypto'
import { createLocalJWKSet } from 'jose'
import { describe, expect, it } from 'vitest'
import { KeycloakTokenValidationError } from '../../src/errors.js'
import { JwtValidator } from '../../src/jwt.js'

const ISS = 'https://kc.example.com/realms/test'
const pair = generateKeyPairSync('rsa', { modulusLength: 2048 })
const jwk = { ...pair.publicKey.export({ format: 'jwk' }), kid: 'k1', use: 'sig', alg: 'RS256' }
const access = JwtValidator.forKeySource(createLocalJWKSet({ keys: [jwk] }), {
  issuer: ISS,
  audience: 'app',
  allowedAlgs: ['RS256'],
  clockSkewSeconds: 30,
  jwksMinRefetchSeconds: 30,
})
const paths = [
  ['access', 'Bearer', access],
  ['id_token', 'ID', access.withAudience('app')],
] as const

// The payload is written by hand: JSON.stringify(Infinity) is `null`.
const token = (typ: string, exp: string): string =>
  signed(`{"iss":"${ISS}","aud":"app","azp":"app","sub":"u","typ":"${typ}","exp":${exp}}`)

const signed = (payload: string, header = '{"alg":"RS256","kid":"k1"}'): string => {
  const b64 = (s: string) => Buffer.from(s).toString('base64url')
  const input = `${b64(header)}.${b64(payload)}`
  return `${input}.${createSign('RSA-SHA256').update(input).sign(pair.privateKey).toString('base64url')}`
}

describe.each(paths)('exp on the %s path', (_name, typ, validator) => {
  it.each(['1e400', '-1e400', '"9999999999"', 'true', 'null', '[9999999999]'])(
    'refuses %s',
    async (exp) => {
      const error = await validator.validate(token(typ, exp)).catch((e: unknown) => e)
      expect(error).toBeInstanceOf(KeycloakTokenValidationError)
    },
  )

  it('names the claim, not its value, for 1e400', async () => {
    await expect(validator.validate(token(typ, '1e400'))).rejects.toThrow(
      'JWT validation failed: "exp" claim must be a finite number',
    )
  })

  it('refuses a crit header, an iss array and a payload that is not an object', async () => {
    const exp = Math.floor(Date.now() / 1000) + 300
    const claims = { iss: ISS, aud: 'app', azp: 'app', sub: 'u', typ, exp }
    const good = JSON.stringify(claims)
    const tokens = [
      ...[
        '["exp"]',
        '["b64"]',
        '["b64"],"b64":true',
        '["b64"],"b64":false',
        '[]',
        '"exp"',
        'null',
      ].map((crit) => signed(good, `{"alg":"RS256","kid":"k1","crit":${crit}}`)),
      signed(JSON.stringify({ ...claims, iss: [ISS] })),
      ...['7', '"text"', 'null', '[]'].map((payload) => signed(payload)),
    ]
    for (const bad of tokens) {
      const error = await validator.validate(bad).catch((e: unknown) => e)
      expect(error, bad).toBeInstanceOf(KeycloakTokenValidationError)
    }
  })

  it('control: accepts a whole and a fractional number', async () => {
    const future = Math.floor(Date.now() / 1000) + 300
    for (const exp of [`${future}`, `${future}.5`]) {
      expect((await validator.validate(token(typ, exp))).subject).toBe('u')
    }
  })
})
