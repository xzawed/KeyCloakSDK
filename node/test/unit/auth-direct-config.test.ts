/**
 * `new AuthClient(cfg)` 에 직접 건넨 설정도 `defineConfig` 와 같은 검사를 지난다 — 등록부
 * `node-authclient-direct-config-unchecked`.
 *
 * 생성자는 공개다 — JS 호출자는 `defineConfig` 를 거치지 않은 평범한 객체를 넘길 수 있다. 전에는 그 객체를 그대로
 * 보관해 `scopes: "openid profile"` 이 `createAuthorizationRequest` 의 `.flatMap` 에서 SDK 밖의 TypeError 로 새었고,
 * 생략한 배열은 생성자의 펼치기에서 TypeError 였고, 호출자 배열을 참조로 들고 있어 나중의 변경이 인가 URL 에 닿았다.
 * 이제 생성자가 `defineConfig` 의 검사를 다시 돌린다 — 같은 `KeycloakConfigError` 메시지, 얼린 배열 복사본.
 * `defineConfig` 가 만든 설정은 그대로다(멱등).
 */
import { describe, expect, it } from 'vitest'
import { AuthClient } from '../../src/auth.js'
import { defineConfig, type KeycloakConfig, type KeycloakConfigInput } from '../../src/config.js'
import { KeycloakConfigError } from '../../src/errors.js'

const BASE = { serverUrl: 'https://kc.example.com', realm: 'r', clientId: 'c' }

/**
 * `defineConfig` 를 거치지 않은 평범한 객체 — JS 호출자가 넘기는 꼴. 배열 둘은 채워 둔다 — 그래야 각 시험이 자기
 * 필드만 잰다(빈 배열 필드는 `omitted optional fields` 가 따로 잰다).
 */
function direct(over: Record<string, unknown>): KeycloakConfig {
  return {
    ...BASE,
    scopes: [],
    signatureAlgorithms: ['RS256'],
    ...over,
  } as unknown as KeycloakConfig
}

function errorOf(fn: () => unknown): unknown {
  try {
    fn()
  } catch (e) {
    return e
  }
  return undefined
}

function scopeOf(client: AuthClient): string | null {
  return new URL(
    client.createAuthorizationRequest('https://app.example.com/cb').url,
  ).searchParams.get('scope')
}

describe('AuthClient direct config', () => {
  const invalid: [string, Record<string, unknown>][] = [
    ['scopes as one string', { scopes: 'openid profile' }],
    ['a signatureAlgorithms element that is not a string', { signatureAlgorithms: [256] }],
    ['an unsupported signature algorithm', { signatureAlgorithms: ['HS256'] }],
    ['an empty signatureAlgorithms', { signatureAlgorithms: [] }],
    ['no clientId', { clientId: undefined }],
    ['a blank clientId', { clientId: '  ' }],
    ['a clientId that is not a string', { clientId: 42 }],
    ['a dot realm', { realm: '..' }],
    ['a serverUrl with a query', { serverUrl: 'https://kc.example.com?x=1' }],
    ['a negative clockSkewSeconds', { clockSkewSeconds: -1 }],
    ['a zero readTimeoutMs', { readTimeoutMs: 0 }],
  ]

  it.each(invalid)(
    'AuthClient direct config — %s is refused with the defineConfig error',
    (_label, over) => {
      const expected = errorOf(() => defineConfig(direct(over) as unknown as KeycloakConfigInput))
      expect(expected).toBeInstanceOf(KeycloakConfigError)

      const got = errorOf(() => new AuthClient(direct(over)))
      expect(got).toBeInstanceOf(KeycloakConfigError)
      expect((got as Error).message).toBe((expected as Error).message)
    },
  )

  it('AuthClient direct config — the caller array is copied: a later change does not reach the client', () => {
    const scopes = ['profile']
    const client = new AuthClient(direct({ scopes }))
    scopes.push('email')
    scopes[0] = 'offline_access'
    expect(scopeOf(client)).toBe('openid profile')
  })

  it('AuthClient direct config — omitted optional fields take the defaults', () => {
    const client = new AuthClient({ ...BASE } as unknown as KeycloakConfig)
    expect(scopeOf(client)).toBe('openid')
  })

  it('AuthClient direct config — the serverUrl is canonicalised as defineConfig does', () => {
    const client = new AuthClient(direct({ serverUrl: 'HTTPS://kc.example.com:443//' }))
    const url = new URL(client.createAuthorizationRequest('https://app.example.com/cb').url)
    expect(url.origin + url.pathname).toBe(
      'https://kc.example.com/realms/r/protocol/openid-connect/auth',
    )
  })

  it('AuthClient direct config — a defineConfig config keeps working unchanged', () => {
    const cfg = defineConfig({ ...BASE, scopes: ['profile', 'email'], expectedAudience: 'api' })
    const client = new AuthClient(cfg)
    expect(scopeOf(client)).toBe('openid profile email')
    // 입력 설정은 건드리지 않는다
    expect(cfg.scopes).toEqual(['profile', 'email'])
    expect(cfg.expectedAudience).toBe('api')
  })
})
