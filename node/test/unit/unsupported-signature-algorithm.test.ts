/**
 * 설정한 서명 알고리즘은 검증기가 공개 JWK 로 실제 검증하는 JWS `alg` 여야 한다 — 아니면 설정 단계에서
 * `KeycloakConfigError('unsupported signature algorithm: <name>')` 다(rust `jwt.rs` 와 같은 문구).
 *
 * 수정 전에는 `rs256` · `none` · `HS256` · 오타 `RS265` 가 `defineConfig` 와 `JwtValidator.forJwksUri` 를 지나고, 그 뒤
 * 모든 토큰이 `"alg" (Algorithm) Header Parameter value not allowed` 로 거부됐다(실측 2026-12-19). 대소문자는 정확히 본다 —
 * jose 의 alg 표가 그렇다. `none` · HS* 는 집합에 없다(JWKS 는 공개 문서라 HMAC 비밀이 될 수 없다).
 *
 * 집합은 jose 6 의 JWS 표에서 대칭(HS*)을 빼고, 이 런타임에서 검증하지 못한 것을 뺀 것이다 — 실측(Node 22.18 · jose 6.3.1):
 * ES256K · Ed448 은 jose 가 `JOSENotSupported`, ML-DSA-44/65/87 은 WebCrypto 가 `NotSupportedError`. 아래 마지막 시험이 집합의
 * 각 alg 로 서명한 실제 토큰을 SDK 검증기에 통과시킨다.
 */
import { describe, it, expect } from 'vitest'
import { generateKeyPair, exportJWK, SignJWT, createLocalJWKSet } from 'jose'
import { defineConfig } from '../../src/config.js'
import { JwtValidator } from '../../src/jwt.js'
import { KeycloakConfigError } from '../../src/errors.js'

const SUPPORTED = [
  'RS256',
  'RS384',
  'RS512',
  'PS256',
  'PS384',
  'PS512',
  'ES256',
  'ES384',
  'ES512',
  'EdDSA',
  'Ed25519',
]
const REFUSED = [
  'rs256',
  'none',
  'HS256',
  'HS384',
  'HS512',
  'RS265',
  'ES256K',
  'Ed448',
  'ML-DSA-44',
  '',
]

const ISS = 'https://kc.example.com/realms/test'
const OPTS = { issuer: ISS, audience: 'my-client', clockSkewSeconds: 30, jwksMinRefetchSeconds: 30 }

function configWith(signatureAlgorithms: string[]) {
  return defineConfig({ serverUrl: 'https://kc', realm: 'r', clientId: 'c', signatureAlgorithms })
}

function thrown(call: () => unknown): unknown {
  try {
    call()
  } catch (e) {
    return e
  }
  return undefined
}

describe('unsupported signature algorithm — 설정 단계 거부', () => {
  it.each(REFUSED)('unsupported signature algorithm: defineConfig refuses %j', (name) => {
    const e = thrown(() => configWith(['RS256', name]))
    expect(e).toBeInstanceOf(KeycloakConfigError)
    expect((e as Error).message).toBe(`unsupported signature algorithm: ${name}`)
  })

  it('unsupported signature algorithm: the first unsupported name in order is the one named', () => {
    expect(() => configWith(['RS256', 'RS265', 'none'])).toThrow(
      new KeycloakConfigError('unsupported signature algorithm: RS265'),
    )
  })

  it('unsupported signature algorithm: an empty list keeps its own message', () => {
    expect(() => configWith([])).toThrow(
      new KeycloakConfigError('signatureAlgorithms must be non-empty'),
    )
  })

  it.each(SUPPORTED)(
    'unsupported signature algorithm: every supported value is accepted — %s',
    (name) => {
      expect(configWith([name]).signatureAlgorithms).toEqual([name])
    },
  )

  it('unsupported signature algorithm: the whole supported set is accepted together', () => {
    expect(configWith(SUPPORTED).signatureAlgorithms).toEqual(SUPPORTED)
  })

  it.each(REFUSED)(
    'unsupported signature algorithm: JwtValidator.forJwksUri refuses %j',
    (name) => {
      const e = thrown(() =>
        JwtValidator.forJwksUri('https://kc/certs', { ...OPTS, allowedAlgs: ['RS256', name] }),
      )
      expect(e).toBeInstanceOf(KeycloakConfigError)
      expect((e as Error).message).toBe(`unsupported signature algorithm: ${name}`)
    },
  )

  it.each(SUPPORTED)(
    'unsupported signature algorithm: a token signed with %s verifies through the SDK validator',
    async (alg) => {
      const pair = await generateKeyPair(alg, { extractable: true })
      const jwk = { ...(await exportJWK(pair.publicKey)), kid: 'k1', alg, use: 'sig' }
      const v = JwtValidator.forKeySource(createLocalJWKSet({ keys: [jwk] }), {
        ...OPTS,
        allowedAlgs: configWith([alg]).signatureAlgorithms.slice(),
      })
      const token = await new SignJWT({ sub: 'u', aud: 'my-client', typ: 'Bearer' })
        .setProtectedHeader({ alg, kid: 'k1' })
        .setIssuer(ISS)
        .setIssuedAt()
        .setExpirationTime('5m')
        .sign(pair.privateKey)
      expect((await v.validate(token)).subject).toBe('u')
    },
  )
})
