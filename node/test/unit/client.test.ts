import { describe, it, expect, vi, beforeEach } from 'vitest'

// auth/admin은 네트워크 경계 — 목킹해 KeycloakClient의 조립/지연/정리 로직만 격리 검증한다.
const h = vi.hoisted(() => {
  const authClose = vi.fn().mockResolvedValue(undefined)
  const authInstance = { close: authClose }
  // ⚠️ vitest 4 는 `vi.fn()` 구현이 `function`/`class` 가 아니면 **생성자로 취급하지 않는다**
  // (화살표 함수는 `[[Construct]]` 가 없다). v3 에서는 통했다.
  const AuthClientMock = vi.fn(function () {
    return authInstance
  })
  const adminClose = vi.fn().mockResolvedValue(undefined)
  const adminInstance = { close: adminClose }
  const adminCreate = vi.fn().mockResolvedValue(adminInstance)
  return { authInstance, authClose, AuthClientMock, adminInstance, adminClose, adminCreate }
})

vi.mock('../../src/auth.js', () => ({ AuthClient: h.AuthClientMock }))
vi.mock('../../src/admin/index.js', () => ({ AdminClient: { create: h.adminCreate } }))

import { KeycloakClient } from '../../src/client.js'
import { KeycloakConfigError } from '../../src/errors.js'

const input = {
  serverUrl: 'https://kc.example.com',
  realm: 'demo',
  clientId: 'app',
  clientSecret: 'sekret',
}

beforeEach(() => {
  vi.clearAllMocks()
  h.adminCreate.mockResolvedValue(h.adminInstance)
})

describe('KeycloakClient.create', () => {
  it('config를 검증(defineConfig)하고 auth를 즉시 조립한다', () => {
    const client = KeycloakClient.create(input)
    expect(client.auth).toBe(h.authInstance)
    expect(h.AuthClientMock).toHaveBeenCalledTimes(1)
  })

  it('필수값 누락 시 defineConfig 검증으로 실패한다', () => {
    expect(() => KeycloakClient.create({ serverUrl: '', realm: 'r', clientId: 'c' })).toThrowError(
      /serverUrl/,
    )
  })

  // 형식이 틀린 serverUrl 은 조립 전에 KeycloakConfigError — 전에는 `new URL()` 의 TypeError 가 샜다(실측).
  it('형식이 틀린 serverUrl 은 조립 전에 KeycloakConfigError 로 실패한다', () => {
    for (const serverUrl of ['kc.example.com', 'http://kc example.com']) {
      expect(() => KeycloakClient.create({ serverUrl, realm: 'r', clientId: 'c' })).toThrowError(
        KeycloakConfigError,
      )
    }
    expect(h.AuthClientMock).not.toHaveBeenCalled()
  })

  it('admin은 create 시점에 생성되지 않는다(지연)', () => {
    KeycloakClient.create(input)
    expect(h.adminCreate).not.toHaveBeenCalled()
  })
})

describe('admin() — 지연 생성 + 캐시', () => {
  it('최초 호출 시 AdminClient.create로 생성한다', async () => {
    const client = KeycloakClient.create(input)
    const admin = await client.admin()
    expect(admin).toBe(h.adminInstance)
    expect(h.adminCreate).toHaveBeenCalledTimes(1)
  })

  it('두 번째 호출은 캐시된 인스턴스를 재사용한다(재생성 없음)', async () => {
    const client = KeycloakClient.create(input)
    const a = await client.admin()
    const b = await client.admin()
    expect(a).toBe(b)
    expect(h.adminCreate).toHaveBeenCalledTimes(1)
  })

  it('동시 최초 호출은 single-flight로 한 번만 생성한다', async () => {
    const client = KeycloakClient.create(input)
    const [a, b] = await Promise.all([client.admin(), client.admin()])
    expect(a).toBe(b)
    expect(h.adminCreate).toHaveBeenCalledTimes(1)
  })

  it('clientSecret이 없으면 KeycloakConfigError(네트워크 접근 없음)', async () => {
    const client = KeycloakClient.create({ serverUrl: 'https://kc', realm: 'r', clientId: 'c' })
    await expect(client.admin()).rejects.toBeInstanceOf(KeycloakConfigError)
    expect(h.adminCreate).not.toHaveBeenCalled()
  })

  it('생성 실패는 캐시하지 않는다(재시도 가능)', async () => {
    const client = KeycloakClient.create(input)
    h.adminCreate.mockRejectedValueOnce(new Error('network down'))
    await expect(client.admin()).rejects.toThrow('network down')
    h.adminCreate.mockResolvedValue(h.adminInstance)
    await expect(client.admin()).resolves.toBe(h.adminInstance)
    expect(h.adminCreate).toHaveBeenCalledTimes(2)
  })
})

describe('close / asyncDispose', () => {
  it('admin 미생성 시 auth만 정리한다(admin 정리 스킵)', async () => {
    const client = KeycloakClient.create(input)
    await client.close()
    expect(h.authClose).toHaveBeenCalledTimes(1)
    expect(h.adminClose).not.toHaveBeenCalled()
  })

  it('admin 생성 후 close는 admin+auth를 모두 정리한다', async () => {
    const client = KeycloakClient.create(input)
    await client.admin()
    await client.close()
    expect(h.adminClose).toHaveBeenCalledTimes(1)
    expect(h.authClose).toHaveBeenCalledTimes(1)
  })

  it('생성 중인 admin 도 close 가 기다려 닫는다', async () => {
    let created: (a: unknown) => void = () => {}
    h.adminCreate.mockReturnValueOnce(new Promise((resolve) => (created = resolve)))
    const client = KeycloakClient.create(input)
    const admin = client.admin()
    const closed = client.close()
    created(h.adminInstance)
    await Promise.all([admin, closed])
    expect(h.adminClose).toHaveBeenCalledTimes(1)
    expect(h.authClose).toHaveBeenCalledTimes(1)
  })

  it('admin 생성이나 정리가 실패해도 auth 는 닫는다', async () => {
    h.adminCreate.mockRejectedValueOnce(new Error('grant refused'))
    const failing = KeycloakClient.create(input)
    const admin = failing.admin()
    admin.catch(() => {})
    await failing.close()
    expect(h.authClose).toHaveBeenCalledTimes(1)
    await expect(admin).rejects.toThrow('grant refused')

    h.adminClose.mockRejectedValueOnce(new Error('close failed'))
    const client = KeycloakClient.create(input)
    await client.admin()
    await expect(client.close()).rejects.toThrow('close failed')
    expect(h.authClose).toHaveBeenCalledTimes(2)
  })

  it('Symbol.asyncDispose는 close에 위임한다(await using 지원)', async () => {
    const client = KeycloakClient.create(input)
    await client.admin()
    await client[Symbol.asyncDispose]()
    expect(h.adminClose).toHaveBeenCalledTimes(1)
    expect(h.authClose).toHaveBeenCalledTimes(1)
  })

  // ⚠️ **설정된 clockSkewSeconds 가 admin 토큰 provider 까지 도달해야 한다.** 넘기지 않으면
  // provider 의 생성자 기본값(30)이 쓰여, 소비자가 60 을 줘도 admin 캐시만 30 으로 돈다.
  // 자매 다섯(rust·php·go·dotnet·ruby)은 전부 config 값을 넘기는데 node 만 빠져 있었다
  // (실측 2026-09-09). 여기서는 **동작**으로 잰다 — 필드를 들여다보면 private 을 깨는 것이고
  // 그 값이 실제로 쓰이는지는 여전히 안 보인다.
  it('설정된 clockSkewSeconds가 admin token provider까지 전달된다', async () => {
    const skew = 120
    const token = vi.fn().mockResolvedValue({ accessToken: 'at', expiresIn: 300 })
    ;(h.authInstance as { clientCredentialsToken?: unknown }).clientCredentialsToken = token

    // 가짜 단조 시계 — 유효기간 300 > skew 이므로 캐시 수명은 300 - 120 = 180 초다. 배선이 빠져 기본값 30 이 쓰이면 수명이
    // 270 초라 180 초에도 캐시되어 1회로 끝난다. (예전에는 유효기간 == skew 로 「수명 0」을 쟀다 — 짧은 토큰도 이제
    // floor(expiresIn / 2) 앞당김으로 캐시된다, 등록부 token-cache-margin-is-clock-skew.)
    vi.useFakeTimers({ toFake: ['performance'] })
    try {
      const client = KeycloakClient.create({ ...input, clockSkewSeconds: skew })
      await client.admin()

      const provider = h.adminCreate.mock.calls[0]?.[1] as { getAccessToken(): Promise<string> }
      await provider.getAccessToken()
      vi.advanceTimersByTime((300 - skew) * 1000 - 1)
      await provider.getAccessToken()
      expect(token).toHaveBeenCalledTimes(1)
      vi.advanceTimersByTime(1)
      await provider.getAccessToken()
      expect(token).toHaveBeenCalledTimes(2)
    } finally {
      vi.useRealTimers()
      delete (h.authInstance as { clientCredentialsToken?: unknown }).clientCredentialsToken
    }
  })
})
