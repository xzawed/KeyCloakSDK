/**
 * 주입 경로 `AdminClient.create(config, tokenProvider)` 도 `defineConfig` 의 규칙을 탄다 — `config` 가 `defineConfig` 를
 * 거치지 않은 평범한 객체여도. 고치기 전 실측: realm ".." 인 객체로 생성이 통과했고(users.get 은 경로 조각 가드가
 * 보내기 전에 KeycloakTransportError 로 막았다), serverUrl "ftp://kc.example" 도 생성이 통과한 뒤 첫 호출이
 * `admin transport failure`(원인 `TypeError: fetch failed`)였다. clientId 는 이 경로에서 요구하지 않는다 — 읽는 곳이
 * 없고 주입된 토큰 제공자가 인증한다(go · .NET 주입 경로와 같다).
 */
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { AdminClient } from '../../src/admin/index.js'
import { defineConfig, type KeycloakConfig } from '../../src/config.js'
import { KeycloakConfigError } from '../../src/errors.js'
import {
  CONFIG_SERVER_URL_CANONICAL_VECTORS,
  CONFIG_SERVER_URL_REFUSAL_REASONS,
  CONFIG_SERVER_URL_VECTORS,
  SERVER_URL_REFUSAL_PREFIX,
} from './server-url-vectors.js'

/** `defineConfig` 를 거치지 않은 설정 — 인터페이스를 채운 리터럴. */
function fabricated(over: Partial<Record<keyof KeycloakConfig, unknown>> = {}): KeycloakConfig {
  return {
    serverUrl: 'http://kc.example.com',
    realm: 'r',
    clientId: 'c',
    clientSecret: 's',
    scopes: [],
    connectTimeoutMs: 10_000,
    readTimeoutMs: 30_000,
    clockSkewSeconds: 30,
    signatureAlgorithms: ['RS256'],
    jwksMinRefetchSeconds: 30,
    ...over,
  } as KeycloakConfig
}

function countingProvider(): { calls: number; getAccessToken: () => Promise<string> } {
  const p = {
    calls: 0,
    getAccessToken: () => {
      p.calls++
      return Promise.resolve('tok')
    },
  }
  return p
}

async function refusal(config: KeycloakConfig): Promise<{ error: unknown; calls: number }> {
  const provider = countingProvider()
  const error = await AdminClient.create(config, provider).then(
    () => undefined,
    (e: unknown) => e,
  )
  return { error, calls: provider.calls }
}

describe('AdminClient.create — config checks on the injected path', () => {
  it.each(['.', '..'])(
    'config realm dot segment %j 는 AdminClient.create 가 거부한다',
    async (realm) => {
      const { error, calls } = await refusal(fabricated({ realm }))
      expect(error).toEqual(new KeycloakConfigError('realm cannot be "." or ".."'))
      expect(calls).toBe(0)
    },
  )

  it.each(CONFIG_SERVER_URL_VECTORS)(
    'config server url vectors through AdminClient.create: %s %j',
    async (verdict, serverUrl) => {
      if (verdict === 'accept') {
        const provider = countingProvider()
        await expect(
          AdminClient.create(fabricated({ serverUrl }), provider),
        ).resolves.toBeInstanceOf(AdminClient)
        expect(provider.calls).toBe(1)
        return
      }
      const { error, calls } = await refusal(fabricated({ serverUrl }))
      expect(error).toBeInstanceOf(KeycloakConfigError)
      const message = (error as Error).message
      expect(message.startsWith(SERVER_URL_REFUSAL_PREFIX)).toBe(true)
      expect(message).not.toContain(serverUrl)
      expect((error as Error).cause).toBeUndefined()
      expect(calls).toBe(0)
    },
  )

  it.each(CONFIG_SERVER_URL_REFUSAL_REASONS)(
    'config server url refusal reason through AdminClient.create %j → %s',
    async (serverUrl, reason) => {
      const { error, calls } = await refusal(fabricated({ serverUrl }))
      expect(error).toEqual(new KeycloakConfigError(`${SERVER_URL_REFUSAL_PREFIX}${reason}`))
      expect(calls).toBe(0)
    },
  )

  // 주입 경로도 정규형을 쓴다 — admin-client 의 baseUrl 이 정규 serverUrl 이다(host 대소문자는 그대로).
  it.each(CONFIG_SERVER_URL_CANONICAL_VECTORS)(
    'config server url canonical through AdminClient.create %j → %s',
    async (serverUrl, issuer) => {
      const admin = await AdminClient.create(fabricated({ serverUrl }), countingProvider())
      expect(admin.raw().baseUrl).toBe(issuer.slice(0, -'/realms/r'.length))
    },
  )

  // 주입된 제공자가 인증하므로 clientSecret 은 이 경로에서 읽히지 않는다 — go `NewAdminClient` 와 같다.
  // 파사드 `KeycloakClient.admin()` 은 여전히 clientSecret 을 요구한다(`client.test.ts`).
  it('admin injected provider no secret — clientSecret 없이 생성된다', async () => {
    const provider = countingProvider()
    await expect(
      AdminClient.create(fabricated({ clientSecret: undefined }), provider),
    ).resolves.toBeInstanceOf(AdminClient)
    expect(provider.calls).toBe(1)
  })

  it('admin injected provider no secret — 설정 검사는 그대로다(realm "..")', async () => {
    const { error, calls } = await refusal(fabricated({ clientSecret: undefined, realm: '..' }))
    expect(error).toEqual(new KeycloakConfigError('realm cannot be "." or ".."'))
    expect(calls).toBe(0)
  })

  // 평범한 JS 객체 — 배열 · 숫자 필드가 빠져도 defineConfig 처럼 기본값을 채워 짓는다.
  it('config server url 만 쓴 최소 객체도 기본값을 채워 받는다', async () => {
    const minimal = { serverUrl: 'http://kc.example.com', realm: 'r', clientSecret: 's' }
    await expect(
      AdminClient.create(minimal as unknown as KeycloakConfig, countingProvider()),
    ).resolves.toBeInstanceOf(AdminClient)
  })

  it.each(['', '  ', undefined])('clientId %j 는 이 경로에서 요구하지 않는다', async (clientId) => {
    await expect(
      AdminClient.create(fabricated({ clientId }), countingProvider()),
    ).resolves.toBeInstanceOf(AdminClient)
  })
})

describe('AdminClient.create — the client uses the normalised copy', () => {
  const seen: string[] = []
  let server: Server
  let url: string

  beforeAll(async () => {
    server = createServer((req, res) => {
      seen.push(`${req.method} ${req.url}`)
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end('{"id":"u1"}')
    })
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
    url = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
  })

  afterAll(async () => {
    await new Promise<void>((resolve) => server.close(() => resolve()))
  })

  // 후행 슬래시를 떼고, 빠진 readTimeoutMs 는 기본값으로 채운다 — defineConfig 가 낸 설정과 같은 요청이 나간다.
  it('config server url 후행 슬래시 · 빠진 기본값 — defineConfig 와 같은 요청', async () => {
    const plain = fabricated({ serverUrl: `${url}///`, readTimeoutMs: undefined })
    const viaPlain = await AdminClient.create(plain, countingProvider())
    const viaDefine = await AdminClient.create(
      defineConfig({ serverUrl: url, realm: 'r', clientId: 'c', clientSecret: 's' }),
      countingProvider(),
    )
    await viaPlain.users.get('u1')
    await viaDefine.users.get('u1')
    expect(seen).toEqual(['GET /admin/realms/r/users/u1', 'GET /admin/realms/r/users/u1'])
  })
})
