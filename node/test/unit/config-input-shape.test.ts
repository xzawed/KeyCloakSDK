/**
 * 설정 입력의 모양 — 배열은 복사해 얼리고, 문자열이 아닌 값은 `KeycloakConfigError` 로 거부한다
 * (registry audit-1218-correctness-misc, node (f)·(g)).
 *
 * (f) 전에는 `scopes` · `signatureAlgorithms` 를 참조로 보관했다 — `defineConfig` 뒤에 호출자 배열을 바꾸면
 * `config.scopes` 가 바뀌었고, 클라이언트 생성 전에 알고리즘 배열에 `HS256` 을 넣으면 설정 단계의 알고리즘 검사를
 * 지나쳤다(`AuthClient` 는 나중에 그 배열을 복사한다).
 * (g) 전에는 JS 호출자의 `scopes: "openid profile"` 이 `createAuthorizationRequest` 의 `.flatMap` 에서, 숫자 serverUrl 이
 * `.trim` 에서 SDK 밖의 TypeError 로 공개 API 를 빠져나갔다. 메시지는 키 이름만 싣는다 — 값을 되울리지 않는다.
 */
import { describe, it, expect } from 'vitest'
import { defineConfig, revalidateForAdmin, type KeycloakConfigInput } from '../../src/config.js'
import { KeycloakClient } from '../../src/client.js'
import { KeycloakConfigError } from '../../src/errors.js'

const BASE = { serverUrl: 'https://kc.example.com', realm: 'r', clientId: 'c' }

function build(over: Record<string, unknown>): () => unknown {
  return () => defineConfig({ ...BASE, ...over } as unknown as KeycloakConfigInput)
}

function errorOf(fn: () => unknown): unknown {
  try {
    fn()
  } catch (e) {
    return e
  }
  return undefined
}

describe('config array copied', () => {
  it('config array copied — scopes: mutating the input after defineConfig does not change the config', () => {
    const scopes = ['profile']
    const cfg = defineConfig({ ...BASE, scopes })
    scopes.push('email')
    scopes[0] = 'offline_access'
    expect(cfg.scopes).toEqual(['profile'])
    expect(cfg.scopes).not.toBe(scopes)
    expect(Object.isFrozen(cfg.scopes)).toBe(true)
  })

  it('config array copied — signatureAlgorithms: pushing HS256 after defineConfig does not reach the config', () => {
    const algs = ['RS256']
    const cfg = defineConfig({ ...BASE, signatureAlgorithms: algs })
    algs.push('HS256')
    expect(cfg.signatureAlgorithms).toEqual(['RS256'])
    expect(cfg.signatureAlgorithms).not.toBe(algs)
    expect(Object.isFrozen(cfg.signatureAlgorithms)).toBe(true)
  })

  it('config array copied — the defaults are frozen too', () => {
    const cfg = defineConfig(BASE)
    expect(Object.isFrozen(cfg.scopes)).toBe(true)
    expect(Object.isFrozen(cfg.signatureAlgorithms)).toBe(true)
    expect(() => (cfg.signatureAlgorithms as string[]).push('HS256')).toThrow(TypeError)
    expect(cfg.signatureAlgorithms).toEqual(['RS256'])
  })

  it('config array copied — the admin revalidation path returns frozen copies', () => {
    const scopes = ['profile']
    const algs = ['ES256']
    const cfg = revalidateForAdmin({
      ...defineConfig(BASE),
      scopes,
      signatureAlgorithms: algs,
    })
    scopes.push('email')
    algs.push('HS256')
    expect(cfg.scopes).toEqual(['profile'])
    expect(cfg.signatureAlgorithms).toEqual(['ES256'])
    expect(Object.isFrozen(cfg.scopes)).toBe(true)
    expect(Object.isFrozen(cfg.signatureAlgorithms)).toBe(true)
  })
})

// 값이 메시지에 실리면 안 된다 — 눈에 띄는 표지를 값에 넣고 메시지 전체를 정확히 비교한다.
const NON_STRINGS: unknown[] = [
  4242,
  0,
  true,
  false,
  { leak: 'value-marker' },
  ['value-marker'],
  Symbol('value-marker'),
  123n,
]
const NON_STRING_ARRAYS: unknown[] = [
  'openid profile',
  4242,
  true,
  { 0: 'profile', length: 1 },
  [4242],
  ['profile', 4242],
  ['profile', undefined],
  ['profile', null],
  [{ leak: 'value-marker' }],
  [, 'profile'],
]

describe('config non string', () => {
  it.each(['serverUrl', 'realm', 'clientId'].flatMap((key) => NON_STRINGS.map((v) => [key, v])))(
    'config non string — %s = %s is refused with KeycloakConfigError naming only the key',
    (key, value) => {
      const err = errorOf(build({ [key as string]: value }))
      expect(err).toBeInstanceOf(KeycloakConfigError)
      expect((err as Error).message).toBe(`${String(key)} must be a string`)
    },
  )

  it.each(['serverUrl', 'realm'].flatMap((key) => NON_STRINGS.map((v) => [key, v])))(
    'config non string — admin revalidation: %s = %s is refused the same way',
    (key, value) => {
      const err = errorOf(() =>
        revalidateForAdmin({
          ...defineConfig(BASE),
          [key as string]: value,
        } as unknown as ReturnType<typeof defineConfig>),
      )
      expect(err).toBeInstanceOf(KeycloakConfigError)
      expect((err as Error).message).toBe(`${String(key)} must be a string`)
    },
  )

  it.each(
    ['scopes', 'signatureAlgorithms'].flatMap((key) => NON_STRING_ARRAYS.map((v) => [key, v])),
  )('config non string — %s = %j is refused as not an array of strings', (key, value) => {
    const err = errorOf(build({ [key as string]: value }))
    expect(err).toBeInstanceOf(KeycloakConfigError)
    expect((err as Error).message).toBe(`${String(key)} must be an array of strings`)
  })

  it.each(['scopes', 'signatureAlgorithms'])(
    'config non string — admin revalidation: %s as a string is refused',
    (key) => {
      const err = errorOf(() =>
        revalidateForAdmin({
          ...defineConfig(BASE),
          [key]: 'openid profile',
        } as unknown as ReturnType<typeof defineConfig>),
      )
      expect(err).toBeInstanceOf(KeycloakConfigError)
      expect((err as Error).message).toBe(`${key} must be an array of strings`)
    },
  )

  it('config non string — KeycloakClient.create with scopes as a string fails at config, not later in createAuthorizationRequest', () => {
    const err = errorOf(() =>
      KeycloakClient.create({
        ...BASE,
        scopes: 'openid profile',
      } as unknown as KeycloakConfigInput),
    )
    expect(err).toBeInstanceOf(KeycloakConfigError)
    expect((err as Error).message).toBe('scopes must be an array of strings')
  })

  it('config non string — existing messages for absent and blank strings stay', () => {
    for (const key of ['serverUrl', 'realm', 'clientId']) {
      for (const value of [undefined, null, '', '   ']) {
        const err = errorOf(build({ [key]: value }))
        expect(err).toBeInstanceOf(KeycloakConfigError)
        expect((err as Error).message).toBe(`Missing required config: ${key}`)
      }
    }
  })

  it('config non string — absent and null arrays still take the defaults', () => {
    for (const value of [undefined, null]) {
      const cfg = defineConfig({
        ...BASE,
        scopes: value,
        signatureAlgorithms: value,
      } as unknown as KeycloakConfigInput)
      expect(cfg.scopes).toEqual([])
      expect(cfg.signatureAlgorithms).toEqual(['RS256'])
    }
  })
})
