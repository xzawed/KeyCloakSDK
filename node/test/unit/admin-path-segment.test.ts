/**
 * admin 파사드의 경로 조각 — 묶음 w (봉인 규칙 `rule-path-segment`).
 *
 * 호출자 값(id · 역할 이름 · realm 이름)을 경로에 넣는 열다섯 메서드(get · update · delete × users · clients · groups ·
 * roles · realms):
 *   (a) `.` · `..` 는 요청을 보내기 전에 거부한다 — `KeycloakTransportError`, 문구 `admin request failed: a path segment
 *       cannot be "." or ".."`, 원인 없음. 고치기 전에는 URL 이 점 조각을 풀어 `users.delete("..")` 가
 *       `DELETE /admin/realms/<realm>/` 로 나갔고, Keycloak 26.6 은 그것에 204 로 답하며 realm 을 지웠다.
 *   (b) 그 밖의 값은 한 조각이다 — UTF-8 바이트 중 unreserved(`A-Z a-z 0-9 - . _ ~`) 밖은 전부 대문자 `%XX`.
 * 서버가 받은 **날** 요청 대상(`req.url` — 디코딩 · 정규화 전)을 비교한다. 풀어 본 경로로 비교하면 바로 이 결함이 숨는다.
 */
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { AdminClient } from '../../src/admin/index.js'
import { defineConfig } from '../../src/config.js'
import { KeycloakTransportError } from '../../src/errors.js'

const REFUSAL = 'admin request failed: a path segment cannot be "." or ".."'

/** 값 → 보내야 할 조각. */
const ENCODED: ReadonlyArray<readonly [string, string]> = [
  ['a/b?c#d e%f', 'a%2Fb%3Fc%23d%20e%25f'],
  ['é', '%C3%A9'],
  ['x\\..\\..', 'x%5C..%5C..'],
  ['.%2E', '.%252E'],
  ['%2E%2E', '%252E%252E'],
  [';', '%3B'],
  ['...', '...'],
]

type Verb = 'GET' | 'PUT' | 'DELETE'

/** 열다섯 메서드 — 이름 · 동사 · 조각 앞의 경로 · 부르는 법(update 는 그 파사드가 받는 가장 작은 표현). */
const METHODS: ReadonlyArray<
  readonly [string, Verb, string, (a: AdminClient, value: string) => Promise<unknown>]
> = [
  ['users.get', 'GET', '/admin/realms/r/users/', (a, v) => a.users.get(v)],
  ['users.update', 'PUT', '/admin/realms/r/users/', (a, v) => a.users.update(v, {})],
  ['users.delete', 'DELETE', '/admin/realms/r/users/', (a, v) => a.users.delete(v)],
  ['clients.get', 'GET', '/admin/realms/r/clients/', (a, v) => a.clients.get(v)],
  ['clients.update', 'PUT', '/admin/realms/r/clients/', (a, v) => a.clients.update(v, {})],
  ['clients.delete', 'DELETE', '/admin/realms/r/clients/', (a, v) => a.clients.delete(v)],
  ['groups.get', 'GET', '/admin/realms/r/groups/', (a, v) => a.groups.get(v)],
  ['groups.update', 'PUT', '/admin/realms/r/groups/', (a, v) => a.groups.update(v, {})],
  ['groups.delete', 'DELETE', '/admin/realms/r/groups/', (a, v) => a.groups.delete(v)],
  ['roles.get', 'GET', '/admin/realms/r/roles/', (a, v) => a.roles.get(v)],
  ['roles.update', 'PUT', '/admin/realms/r/roles/', (a, v) => a.roles.update(v, {})],
  ['roles.delete', 'DELETE', '/admin/realms/r/roles/', (a, v) => a.roles.delete(v)],
  ['realms.get', 'GET', '/admin/realms/', (a, v) => a.realms.get(v)],
  ['realms.update', 'PUT', '/admin/realms/', (a, v) => a.realms.update(v, {})],
  ['realms.delete', 'DELETE', '/admin/realms/', (a, v) => a.realms.delete(v)],
]

/** 받은 요청마다 `<메서드> <날 대상>` — GET 은 JSON 객체 200, 그 밖은 204. */
const seen: string[] = []
let server: Server
let admin: AdminClient
let tokens = 0

beforeAll(async () => {
  server = createServer((req, res) => {
    seen.push(`${req.method} ${req.url}`)
    req.resume()
    req.on('end', () => {
      if (req.method === 'GET') {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end('{"id":"x"}')
      } else {
        res.writeHead(204)
        res.end()
      }
    })
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const url = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
  admin = await AdminClient.create(
    defineConfig({ serverUrl: url, realm: 'r', clientId: 'c', clientSecret: 's' }),
    {
      getAccessToken: () => {
        tokens += 1
        return Promise.resolve('AT')
      },
    },
  )
})

afterAll(async () => {
  await new Promise<void>((resolve) => server.close(() => resolve()))
})

/** 한 호출의 결과 — 오류면 클래스 · 메시지 · 원인, 그리고 그 호출 동안 서버가 받은 admin 요청. */
async function outcome(
  call: () => Promise<unknown>,
): Promise<{ result: string; cause: unknown; admin: string[]; tokens: number }> {
  seen.length = 0
  const before = tokens
  let result = 'ok'
  let cause: unknown
  try {
    await call()
  } catch (e) {
    result = e instanceof Error ? `${e.constructor.name}: ${e.message}` : `non-Error ${String(e)}`
    cause = e instanceof Error ? e.cause : undefined
  }
  return {
    result,
    cause,
    admin: seen.filter((line) => line.split(' ')[1]?.startsWith('/admin')),
    tokens: tokens - before,
  }
}

describe('admin 파사드 경로 조각', () => {
  for (const [label, verb, prefix, call] of METHODS) {
    for (const value of ['.', '..']) {
      it(`${label}(${JSON.stringify(value)}) 는 보내기 전에 거부된다`, async () => {
        const got = await outcome(() => call(admin, value))
        expect({ result: got.result, cause: got.cause, admin: got.admin }).toEqual({
          result: `KeycloakTransportError: ${REFUSAL}`,
          cause: undefined,
          admin: [],
        })
        expect(got.tokens).toBe(0)
      })
    }
    for (const [value, segment] of ENCODED) {
      it(`${label}(${JSON.stringify(value)}) 는 ${segment} 한 조각으로 간다`, async () => {
        const got = await outcome(() => call(admin, value))
        expect({ result: got.result, admin: got.admin }).toEqual({
          result: 'ok',
          admin: [`${verb} ${prefix}${segment}`],
        })
      })
    }
  }

  // 짝 없는 서로게이트(UTF-8 로 인코딩할 수 없는 값) — 코드 포인트에서 만든다(소스에 이스케이프를 적지 않는다).
  const HIGH = String.fromCharCode(0xd800)
  const LOW = String.fromCharCode(0xdc00)
  const UNENCODABLE: ReadonlyArray<readonly [string, string]> = [
    ['lone high', HIGH],
    ['lone low', LOW],
    ['high in text', `u${HIGH}x`],
    ['reversed pair', LOW + HIGH],
    ['high then ascii', `${HIGH}a`],
  ]
  const UNENCODABLE_MESSAGE = 'admin request failed: a path segment has no valid UTF-8 encoding'
  /** 보내야 하는 값 — 짝이 맞는 서로게이트 · U+FFFD · U+FFFE · NUL. */
  const SENDABLE: ReadonlyArray<readonly [string, string]> = [
    ['valid pair', `${String.fromCodePoint(0x1f600)}`],
    ['U+FFFD', String.fromCodePoint(0xfffd)],
    ['U+FFFE', String.fromCodePoint(0xfffe)],
    ['NUL', String.fromCodePoint(0)],
  ]
  const SENDABLE_ENCODED = ['%F0%9F%98%80', '%EF%BF%BD', '%EF%BF%BE', '%00']

  describe('adminPathSegment unencodable', () => {
    for (const [label, verb, prefix, call] of METHODS) {
      for (const [name, value] of UNENCODABLE) {
        it(`${label} (${name}) 는 보내기 전에 거부된다 — 원인 없는 KeycloakTransportError`, async () => {
          const got = await outcome(() => call(admin, value))
          expect({ result: got.result, cause: got.cause, admin: got.admin }).toEqual({
            result: `KeycloakTransportError: ${UNENCODABLE_MESSAGE}`,
            cause: undefined,
            admin: [],
          })
          expect(got.tokens).toBe(0)
        })
      }
      SENDABLE.forEach(([name, value], i) => {
        it(`${label} (${name}) 는 그대로 한 조각으로 간다`, async () => {
          const got = await outcome(() => call(admin, value))
          expect({ result: got.result, admin: got.admin }).toEqual({
            result: 'ok',
            admin: [`${verb} ${prefix}${SENDABLE_ENCODED[i]}`],
          })
        })
      })
    }

    it('표는 열다섯 메서드 × 거부 다섯 · 보냄 넷이다', () => {
      expect(UNENCODABLE).toHaveLength(5)
      expect(SENDABLE).toHaveLength(4)
    })
  })

  it('표는 열다섯 메서드 × 거부 둘 · 인코딩 일곱이다', () => {
    expect(new Set(METHODS.map(([label]) => label)).size).toBe(15)
    expect(ENCODED).toHaveLength(7)
  })

  it('거부 오류는 KeycloakTransportError 의 인스턴스다', async () => {
    await expect(admin.users.delete('..')).rejects.toBeInstanceOf(KeycloakTransportError)
  })
})
