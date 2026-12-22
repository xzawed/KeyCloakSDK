/**
 * admin 파사드의 관계 메서드 일곱 — 역할 매핑(realm 직접 매핑만) · 그룹 가입 · 그룹 멤버.
 *
 *   users.realmRoles · addRealmRoles · removeRealmRoles  → GET · POST · DELETE `/users/{id}/role-mappings/realm`
 *   users.groups(first, max) · joinGroup · leaveGroup    → GET `/users/{id}/groups` · PUT · DELETE `/users/{id}/groups/{gid}`
 *   groups.members(first, max)                           → GET `/groups/{id}/members`
 *
 * 서버가 받은 **날** 요청 대상(`req.url`)과 본문 바이트를 비교한다 — 경로의 id 는 다른 파사드 메서드처럼 한 조각
 * (`segment`)이고 `.` · `..` 는 토큰도 받기 전에 거부된다. 쓰기의 본문: 역할 매핑은 보낸 역할 배열 그대로, 가입 · 탈퇴는
 * admin-client 의 `addToGroup` · `delFromGroup` 과 같은 `{}`(와이어 대조는 `admin-response-body.test.ts`).
 */
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { AdminClient } from '../../src/admin/index.js'
import { defineConfig } from '../../src/config.js'
import {
  KeycloakAdminError,
  KeycloakConflictError,
  KeycloakForbiddenError,
  KeycloakNotFoundError,
  KeycloakTransportError,
} from '../../src/errors.js'

interface Seen {
  readonly method: string
  readonly url: string
  readonly contentType: string | undefined
  readonly body: string
}

/** 다음 응답 하나 — 없으면 GET 은 `[{"id":"x"}]`, 그 밖은 204. */
let next: { status: number; body: string } | undefined
const seen: Seen[] = []
let server: Server
let admin: AdminClient
let tokens = 0

beforeAll(async () => {
  server = createServer((req, res) => {
    const chunks: Buffer[] = []
    req.on('data', (c: Buffer) => chunks.push(c))
    req.on('end', () => {
      seen.push({
        method: req.method ?? '',
        url: req.url ?? '',
        contentType: req.headers['content-type'],
        body: Buffer.concat(chunks).toString('utf8'),
      })
      const reply =
        next ?? (req.method === 'GET' ? { status: 200, body: '[{"id":"x"}]' } : undefined)
      next = undefined
      if (reply === undefined) {
        res.writeHead(204)
        res.end()
        return
      }
      res.writeHead(reply.status, { 'content-type': 'application/json' })
      res.end(reply.body)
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
  await admin.close()
  await new Promise<void>((resolve) => server.close(() => resolve()))
})

beforeEach(() => {
  seen.length = 0
  next = undefined
})

const ROLE = { id: 'ro-1', name: 'admin role' }
const BASE = '/admin/realms/r'

describe('users — realm 역할 매핑(직접 매핑만)', () => {
  it('realmRoles 는 /role-mappings/realm 을 GET 해 배열을 돌려준다', async () => {
    next = { status: 200, body: JSON.stringify([ROLE]) }
    expect(await admin.users.realmRoles('u-1')).toEqual([ROLE])
    expect(seen).toEqual([
      {
        method: 'GET',
        url: `${BASE}/users/u-1/role-mappings/realm`,
        contentType: undefined,
        body: '',
      },
    ])
  })

  it('addRealmRoles 는 역할 배열을 JSON 본문으로 POST 하고 아무것도 돌려주지 않는다', async () => {
    expect(await admin.users.addRealmRoles('u-1', [ROLE])).toBeUndefined()
    expect(seen).toEqual([
      {
        method: 'POST',
        url: `${BASE}/users/u-1/role-mappings/realm`,
        contentType: 'application/json',
        body: JSON.stringify([ROLE]),
      },
    ])
  })

  it('removeRealmRoles 는 같은 본문을 DELETE 로 실제로 보낸다', async () => {
    expect(await admin.users.removeRealmRoles('u-1', [ROLE, { name: 'b' }])).toBeUndefined()
    expect(seen).toEqual([
      {
        method: 'DELETE',
        url: `${BASE}/users/u-1/role-mappings/realm`,
        contentType: 'application/json',
        body: JSON.stringify([ROLE, { name: 'b' }]),
      },
    ])
  })
})

describe('users — 그룹 가입', () => {
  it('groups 는 first · max 를 쿼리로 보낸다 — 기본 0 · 100', async () => {
    expect(await admin.users.groups('u-1')).toEqual([{ id: 'x' }])
    await admin.users.groups('u-1', 5, 10)
    expect(seen.map((s) => `${s.method} ${s.url}`)).toEqual([
      `GET ${BASE}/users/u-1/groups?first=0&max=100`,
      `GET ${BASE}/users/u-1/groups?first=5&max=10`,
    ])
  })

  it('joinGroup 은 PUT, leaveGroup 은 DELETE — /users/{id}/groups/{groupId}', async () => {
    expect(await admin.users.joinGroup('u-1', 'g-1')).toBeUndefined()
    expect(await admin.users.leaveGroup('u-1', 'g-1')).toBeUndefined()
    expect(seen.map((s) => `${s.method} ${s.url} ${s.body}`)).toEqual([
      `PUT ${BASE}/users/u-1/groups/g-1 {}`,
      `DELETE ${BASE}/users/u-1/groups/g-1 {}`,
    ])
  })
})

describe('groups — 멤버', () => {
  it('members 는 first · max 를 쿼리로 보낸다 — 기본 0 · 100', async () => {
    next = { status: 200, body: '[{"id":"u-1","username":"alice"}]' }
    expect(await admin.groups.members('g-1')).toEqual([{ id: 'u-1', username: 'alice' }])
    await admin.groups.members('g-1', 2, 3)
    expect(seen.map((s) => `${s.method} ${s.url}`)).toEqual([
      `GET ${BASE}/groups/g-1/members?first=0&max=100`,
      `GET ${BASE}/groups/g-1/members?first=2&max=3`,
    ])
  })
})

type Call = (a: AdminClient, value: string) => Promise<unknown>

/** 일곱 메서드 × id 자리 — 값을 넣을 자리마다 한 행(가입 · 탈퇴는 userId · groupId 둘). 셋째는 보낼 대상(`{}` 자리에 조각). */
const POSITIONS: ReadonlyArray<readonly [string, string, string, Call]> = [
  [
    'users.realmRoles',
    'GET',
    `${BASE}/users/{}/role-mappings/realm`,
    (a, v) => a.users.realmRoles(v),
  ],
  [
    'users.addRealmRoles',
    'POST',
    `${BASE}/users/{}/role-mappings/realm`,
    (a, v) => a.users.addRealmRoles(v, [ROLE]),
  ],
  [
    'users.removeRealmRoles',
    'DELETE',
    `${BASE}/users/{}/role-mappings/realm`,
    (a, v) => a.users.removeRealmRoles(v, [ROLE]),
  ],
  ['users.groups', 'GET', `${BASE}/users/{}/groups?first=0&max=100`, (a, v) => a.users.groups(v)],
  [
    'users.joinGroup(userId)',
    'PUT',
    `${BASE}/users/{}/groups/g`,
    (a, v) => a.users.joinGroup(v, 'g'),
  ],
  [
    'users.joinGroup(groupId)',
    'PUT',
    `${BASE}/users/u/groups/{}`,
    (a, v) => a.users.joinGroup('u', v),
  ],
  [
    'users.leaveGroup(userId)',
    'DELETE',
    `${BASE}/users/{}/groups/g`,
    (a, v) => a.users.leaveGroup(v, 'g'),
  ],
  [
    'users.leaveGroup(groupId)',
    'DELETE',
    `${BASE}/users/u/groups/{}`,
    (a, v) => a.users.leaveGroup('u', v),
  ],
  [
    'groups.members',
    'GET',
    `${BASE}/groups/{}/members?first=0&max=100`,
    (a, v) => a.groups.members(v),
  ],
]

async function outcome(run: () => Promise<unknown>): Promise<string> {
  try {
    await run()
    return 'ok'
  } catch (e) {
    return e instanceof Error ? `${e.constructor.name}: ${e.message}` : `non-Error ${String(e)}`
  }
}

describe('관계 메서드의 경로 조각 — 다른 파사드 메서드와 같은 인코딩', () => {
  for (const [label, verb, target, call] of POSITIONS) {
    it(`${label}: 'a/b?c#d e%f' 는 한 조각으로 간다`, async () => {
      expect(await outcome(() => call(admin, 'a/b?c#d e%f'))).toBe('ok')
      expect(seen.map((s) => `${s.method} ${s.url}`)).toEqual([
        `${verb} ${target.replace('{}', 'a%2Fb%3Fc%23d%20e%25f')}`,
      ])
    })
    for (const dot of ['.', '..']) {
      it(`${label}: ${JSON.stringify(dot)} 는 토큰도 받기 전에 거부된다`, async () => {
        const before = tokens
        expect(await outcome(() => call(admin, dot))).toBe(
          'KeycloakTransportError: admin request failed: a path segment cannot be "." or ".."',
        )
        expect(seen).toEqual([])
        expect(tokens).toBe(before)
      })
    }
    it(`${label}: 짝 없는 서로게이트는 보내기 전에 거부된다`, async () => {
      expect(await outcome(() => call(admin, String.fromCharCode(0xd800)))).toBe(
        'KeycloakTransportError: admin request failed: a path segment has no valid UTF-8 encoding',
      )
      expect(seen).toEqual([])
    })
  }

  it('표는 일곱 메서드 · 아홉 자리다', () => {
    expect(POSITIONS).toHaveLength(9)
    expect(new Set(POSITIONS.map(([label]) => label.split('(')[0])).size).toBe(7)
  })
})

describe('관계 메서드의 오류 경계 — 상태 → SDK 예외', () => {
  const STATUSES: ReadonlyArray<readonly [number, new (...a: never[]) => Error]> = [
    [404, KeycloakNotFoundError],
    [409, KeycloakConflictError],
    [403, KeycloakForbiddenError],
    [500, KeycloakAdminError],
  ]
  for (const [label, , , call] of POSITIONS) {
    for (const [status, cls] of STATUSES) {
      it(`${label}: ${status} → ${cls.name}`, async () => {
        next = { status, body: '{"errorMessage":"boom"}' }
        const err = await call(admin, 'x').then(
          () => undefined,
          (e: unknown) => e,
        )
        expect(err).toBeInstanceOf(cls)
        expect((err as KeycloakAdminError).status).toBe(status)
        expect((err as Error).message).toContain('boom')
      })
    }
  }

  it('목록 읽기의 2xx 가 배열이 아니면 원인 없는 KeycloakTransportError 다', async () => {
    for (const run of [
      () => admin.users.realmRoles('u'),
      () => admin.users.groups('u'),
      () => admin.groups.members('g'),
    ]) {
      next = { status: 200, body: '{"id":"x"}' }
      const err = await run().then(
        () => undefined,
        (e: unknown) => e,
      )
      expect(err).toBeInstanceOf(KeycloakTransportError)
      expect((err as Error).cause).toBeUndefined()
    }
  })
})
