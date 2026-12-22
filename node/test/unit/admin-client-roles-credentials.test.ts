/**
 * admin 파사드의 클라이언트 역할 · 클라이언트 시크릿 · 사용자 자격 증명과 세션 — 열다섯 메서드. 그리고 역할 매핑 쓰기 넷
 * (realm · client × add · remove)의 빈 목록 규칙.
 *
 * 서버가 받은 **날** 요청 대상(`req.url`)과 본문 바이트를 비교한다. id 를 넣는 자리마다 한 행(스물둘)이고 각 자리는 한
 * 조각(`segment`)이다. admin-client 와의 와이어 대조는 `admin-response-body.test.ts` 가 한다.
 *
 * ⚠️ 빈 목록 규칙(Keycloak 26.6 실측): `DELETE …/role-mappings/…` 는 본문 `[]` 에 아무것도 지우지 않지만, 본문이 `null`
 * 이거나 없으면 그 사용자의 매핑을 **전부** 지우고 204 로 답한다. 그래서 빈 배열은 글자 그대로 `[]` 로 가고 `null` ·
 * `undefined` 는 토큰도 받기 전에 거부된다.
 */
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { inspect } from 'node:util'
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
  readonly contentLength: string | undefined
  readonly body: string
}

/** 다음 응답 하나 — 없으면 요청에 맞는 성공({@link success}). */
let next: { status: number; body: string } | undefined
const seen: Seen[] = []
let server: Server
let admin: AdminClient
let tokens = 0

const ROLE = { id: 'ro-1', name: 'client role' }
const BASE = '/admin/realms/r'
const FAKE_PASSWORD = 'not-a-real-password'
const FAKE_SECRET = 'not-a-real-secret'

/** 성공 — 역할 하나 · 시크릿은 객체, 그 밖의 GET 은 배열, 역할 생성은 201 + Location, 나머지는 204. */
function success(method: string, url: string): { status: number; body: string; location?: string } {
  if (url.endsWith('/client-secret'))
    return { status: 200, body: JSON.stringify({ type: 'secret', value: FAKE_SECRET }) }
  if (method === 'GET')
    return /\/clients\/[^/]*\/roles\/[^/]+$/.test(url)
      ? { status: 200, body: JSON.stringify(ROLE) }
      : { status: 200, body: '[{"id":"x"}]' }
  return method === 'POST' && url.endsWith('/roles')
    ? { status: 201, body: '', location: `http://kc${url}/new` }
    : { status: 204, body: '' }
}

beforeAll(async () => {
  server = createServer((req, res) => {
    const chunks: Buffer[] = []
    req.on('data', (c: Buffer) => chunks.push(c))
    req.on('end', () => {
      const method = req.method ?? ''
      const url = req.url ?? ''
      seen.push({
        method,
        url,
        contentType: req.headers['content-type'],
        contentLength: req.headers['content-length'],
        body: Buffer.concat(chunks).toString('utf8'),
      })
      const reply: { status: number; body: string; location?: string } =
        next ?? success(method, url)
      next = undefined
      res.writeHead(reply.status, {
        ...(reply.body === '' ? {} : { 'content-type': 'application/json' }),
        ...(reply.location === undefined ? {} : { location: reply.location }),
      })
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

type Call = (a: AdminClient, value: string) => Promise<unknown>

const JSON_ROLE = JSON.stringify([ROLE])
const PASSWORD_BODY = `{"type":"password","value":"${FAKE_PASSWORD}","temporary":true}`

/** 메서드(자리) · 동사 · 대상(`{}` 자리에 조각) · 본문(`''` 는 본문 없음) · 성공 값 · 부르는 법. */
const POSITIONS: ReadonlyArray<readonly [string, string, string, string, unknown, Call]> = [
  ['clients.roles', 'GET', 'clients/{}/roles', '', [{ id: 'x' }], (a, v) => a.clients.roles(v)],
  [
    'clients.getRole(clientUuid)',
    'GET',
    'clients/{}/roles/n',
    '',
    ROLE,
    (a, v) => a.clients.getRole(v, 'n'),
  ],
  [
    'clients.getRole(name)',
    'GET',
    'clients/c/roles/{}',
    '',
    ROLE,
    (a, v) => a.clients.getRole('c', v),
  ],
  [
    'clients.createRole',
    'POST',
    'clients/{}/roles',
    '{"name":"n","description":"d"}',
    undefined,
    (a, v) => a.clients.createRole(v, { name: 'n', description: 'd' }),
  ],
  [
    'clients.updateRole(clientUuid)',
    'PUT',
    'clients/{}/roles/old',
    '{"name":"new"}',
    undefined,
    (a, v) => a.clients.updateRole(v, 'old', { name: 'new' }),
  ],
  [
    'clients.updateRole(currentName)',
    'PUT',
    'clients/c/roles/{}',
    '{"name":"new"}',
    undefined,
    (a, v) => a.clients.updateRole('c', v, { name: 'new' }),
  ],
  [
    'clients.deleteRole(clientUuid)',
    'DELETE',
    'clients/{}/roles/n',
    '{}',
    undefined,
    (a, v) => a.clients.deleteRole(v, 'n'),
  ],
  [
    'clients.deleteRole(name)',
    'DELETE',
    'clients/c/roles/{}',
    '{}',
    undefined,
    (a, v) => a.clients.deleteRole('c', v),
  ],
  [
    'clients.getSecret',
    'GET',
    'clients/{}/client-secret',
    '',
    { type: 'secret', value: FAKE_SECRET },
    (a, v) => a.clients.getSecret(v),
  ],
  [
    'clients.regenerateSecret',
    'POST',
    'clients/{}/client-secret',
    '',
    { type: 'secret', value: FAKE_SECRET },
    (a, v) => a.clients.regenerateSecret(v),
  ],
  [
    'users.clientRoles(userId)',
    'GET',
    'users/{}/role-mappings/clients/c',
    '',
    [{ id: 'x' }],
    (a, v) => a.users.clientRoles(v, 'c'),
  ],
  [
    'users.clientRoles(clientUuid)',
    'GET',
    'users/u/role-mappings/clients/{}',
    '',
    [{ id: 'x' }],
    (a, v) => a.users.clientRoles('u', v),
  ],
  [
    'users.addClientRoles(userId)',
    'POST',
    'users/{}/role-mappings/clients/c',
    JSON_ROLE,
    undefined,
    (a, v) => a.users.addClientRoles(v, 'c', [ROLE]),
  ],
  [
    'users.addClientRoles(clientUuid)',
    'POST',
    'users/u/role-mappings/clients/{}',
    JSON_ROLE,
    undefined,
    (a, v) => a.users.addClientRoles('u', v, [ROLE]),
  ],
  [
    'users.removeClientRoles(userId)',
    'DELETE',
    'users/{}/role-mappings/clients/c',
    JSON_ROLE,
    undefined,
    (a, v) => a.users.removeClientRoles(v, 'c', [ROLE]),
  ],
  [
    'users.removeClientRoles(clientUuid)',
    'DELETE',
    'users/u/role-mappings/clients/{}',
    JSON_ROLE,
    undefined,
    (a, v) => a.users.removeClientRoles('u', v, [ROLE]),
  ],
  [
    'users.resetPassword',
    'PUT',
    'users/{}/reset-password',
    PASSWORD_BODY,
    undefined,
    (a, v) => a.users.resetPassword(v, FAKE_PASSWORD, true),
  ],
  [
    'users.credentials',
    'GET',
    'users/{}/credentials',
    '',
    [{ id: 'x' }],
    (a, v) => a.users.credentials(v),
  ],
  [
    'users.deleteCredential(userId)',
    'DELETE',
    'users/{}/credentials/cr',
    '{}',
    undefined,
    (a, v) => a.users.deleteCredential(v, 'cr'),
  ],
  [
    'users.deleteCredential(credentialId)',
    'DELETE',
    'users/u/credentials/{}',
    '{}',
    undefined,
    (a, v) => a.users.deleteCredential('u', v),
  ],
  ['users.sessions', 'GET', 'users/{}/sessions', '', [{ id: 'x' }], (a, v) => a.users.sessions(v)],
  ['users.logout', 'POST', 'users/{}/logout', '', undefined, (a, v) => a.users.logout(v)],
]

/** 거절된 오류 — 성공이면 시험이 실패한다. */
async function rejected(run: () => Promise<unknown>): Promise<Error> {
  const e = await run().then(
    (v) => new Error(`resolved with ${JSON.stringify(v)}`),
    (x: unknown) => x,
  )
  expect(e).toBeInstanceOf(Error)
  return e as Error
}

const named = (e: Error): string => `${e.constructor.name}: ${e.message}`

describe('클라이언트 역할 · 시크릿 · 자격 증명 · 세션 — 동사 · 날 대상 · 본문 · 결과', () => {
  for (const [label, method, target, body, value, call] of POSITIONS) {
    it(`${label}: ${method} ${target}`, async () => {
      expect(await call(admin, 'a/b?c#d e%f')).toEqual(value)
      const hasBody = body !== ''
      expect(seen).toEqual([
        {
          method,
          url: `${BASE}/${target.replace('{}', 'a%2Fb%3Fc%23d%20e%25f')}`,
          contentType: hasBody ? 'application/json' : undefined,
          contentLength: hasBody
            ? String(Buffer.byteLength(body))
            : method === 'POST'
              ? '0'
              : undefined,
          body,
        },
      ])
    })
    for (const [name, value_, message] of [
      ['"."', '.', 'a path segment cannot be "." or ".."'],
      ['".."', '..', 'a path segment cannot be "." or ".."'],
      [
        '짝 없는 서로게이트',
        String.fromCharCode(0xd800),
        'a path segment has no valid UTF-8 encoding',
      ],
    ] as const) {
      it(`${label}: ${name} 는 토큰도 받기 전에 거부된다`, async () => {
        const before = tokens
        const e = await rejected(() => call(admin, value_))
        expect(named(e)).toBe(`KeycloakTransportError: admin request failed: ${message}`)
        expect(e.cause).toBeUndefined()
        expect(seen).toEqual([])
        expect(tokens).toBe(before)
      })
    }
  }

  it('두 id 는 경로 순서대로 자기 자리에 간다', async () => {
    await admin.users.clientRoles('U 1', 'C 2')
    await admin.users.addClientRoles('U 1', 'C 2', [])
    await admin.users.removeClientRoles('U 1', 'C 2', [])
    await admin.users.deleteCredential('U 1', 'K 2')
    await admin.clients.getRole('C 1', 'N 2')
    await admin.clients.updateRole('C 1', 'N 2', {})
    await admin.clients.deleteRole('C 1', 'N 2')
    expect(seen.map((s) => `${s.method} ${s.url.slice(BASE.length)}`)).toEqual([
      'GET /users/U%201/role-mappings/clients/C%202',
      'POST /users/U%201/role-mappings/clients/C%202',
      'DELETE /users/U%201/role-mappings/clients/C%202',
      'DELETE /users/U%201/credentials/K%202',
      'GET /clients/C%201/roles/N%202',
      'PUT /clients/C%201/roles/N%202',
      'DELETE /clients/C%201/roles/N%202',
    ])
  })

  it('resetPassword 는 temporary 를 준 대로 싣는다', async () => {
    await admin.users.resetPassword('u', FAKE_PASSWORD, false)
    expect(seen.map((s) => s.body)).toEqual([PASSWORD_BODY.replace('true', 'false')])
  })

  it('getSecret 은 공개 클라이언트의 value 없는 표현을 그대로 돌려준다', async () => {
    next = { status: 200, body: '{"type":"secret"}' }
    expect(await admin.clients.getSecret('c')).toEqual({ type: 'secret' })
  })

  it('표는 열다섯 메서드 · 스물두 자리다', () => {
    expect(POSITIONS).toHaveLength(22)
    expect(new Set(POSITIONS.map(([label]) => label.split('(')[0])).size).toBe(15)
  })
})

describe('클라이언트 역할 · 시크릿 · 자격 증명 · 세션 — 오류 경계', () => {
  const STATUSES: ReadonlyArray<readonly [number, new (...a: never[]) => Error]> = [
    [404, KeycloakNotFoundError],
    [409, KeycloakConflictError],
    [403, KeycloakForbiddenError],
    [500, KeycloakAdminError],
    [302, KeycloakAdminError],
  ]
  for (const [label, , , , , call] of POSITIONS) {
    for (const [status, cls] of STATUSES) {
      it(`${label}: ${status} → ${cls.name}`, async () => {
        next = { status, body: '{"errorMessage":"boom"}' }
        const e = await rejected(() => call(admin, 'x'))
        expect(e.constructor).toBe(cls)
        expect((e as KeycloakAdminError).status).toBe(status)
        // getRole 의 404 만 roles.get 처럼 파사드의 문구다 — 나머지는 서버의 것이다.
        const lookup = label.startsWith('clients.getRole') && status === 404
        expect(e.message).toContain(lookup ? 'Role not found: ' : 'boom')
      })
    }
  }

  /** 2xx 본문을 읽는 메서드 — 모양이 목록인가. */
  const READS: ReadonlyArray<readonly [string, boolean, (a: AdminClient) => Promise<unknown>]> = [
    ['clients.roles', true, (a) => a.clients.roles('c')],
    ['clients.getRole', false, (a) => a.clients.getRole('c', 'n')],
    ['clients.getSecret', false, (a) => a.clients.getSecret('c')],
    ['clients.regenerateSecret', false, (a) => a.clients.regenerateSecret('c')],
    ['users.clientRoles', true, (a) => a.users.clientRoles('u', 'c')],
    ['users.credentials', true, (a) => a.users.credentials('u')],
    ['users.sessions', true, (a) => a.users.sessions('u')],
  ]
  for (const [label, list, call] of READS) {
    for (const body of [list ? '{"id":"x"}' : '[{"id":"x"}]', 'null', '[1]', '"s"', '{"id":']) {
      it(`${label}: 200 ${body} 는 원인 없는 KeycloakTransportError 다`, async () => {
        next = { status: 200, body }
        const e = await rejected(() => call(admin))
        expect(named(e)).toBe('KeycloakTransportError: admin response is not UTF-8 JSON')
        expect(e.cause).toBeUndefined()
      })
    }
  }
})

describe('역할 매핑 쓰기 — 빈 목록 규칙', () => {
  const REALM_PATH = `${BASE}/users/u/role-mappings/realm`
  const CLIENT_PATH = `${BASE}/users/u/role-mappings/clients/c`
  const WRITES: ReadonlyArray<
    readonly [string, string, string, (roles: never) => Promise<unknown>]
  > = [
    ['addRealmRoles', 'POST', REALM_PATH, (r) => admin.users.addRealmRoles('u', r)],
    ['removeRealmRoles', 'DELETE', REALM_PATH, (r) => admin.users.removeRealmRoles('u', r)],
    ['addClientRoles', 'POST', CLIENT_PATH, (r) => admin.users.addClientRoles('u', 'c', r)],
    ['removeClientRoles', 'DELETE', CLIENT_PATH, (r) => admin.users.removeClientRoles('u', 'c', r)],
  ]
  for (const [label, method, url, call] of WRITES) {
    it(`${label}([]) 는 본문 [] 를 글자 그대로 싣는다`, async () => {
      expect(await call([] as never)).toBeUndefined()
      expect(seen).toEqual([
        { method, url, contentType: 'application/json', contentLength: '2', body: '[]' },
      ])
    })
    for (const roles of [null, undefined]) {
      it(`${label}(${String(roles)}) 는 토큰도 받기 전에 거부된다`, async () => {
        const before = tokens
        const e = await rejected(() => call(roles as never))
        expect(named(e)).toBe('KeycloakTransportError: role list is null')
        expect(e.cause).toBeUndefined()
        expect(seen).toEqual([])
        expect(tokens).toBe(before)
      })
    }
  }
})

// ⚠️ 남긴 자리 — 서버가 비밀번호를 본문의 `error` · `errorMessage` 멤버에 되읊으면 메시지에 실린다. `users.create` 의
// credentials 도 같다: `http.ts` 의 `withholds` 는 보낸 bearer 와 CR/LF 만 본다.
describe('비밀번호와 시크릿은 오류에 실리지 않는다', () => {
  /** 오류가 드러내는 모든 글 — 메시지 · 문자열 · inspect · 스택 · JSON · 원인 사슬. */
  function exposed(e: unknown): string {
    const parts: string[] = [inspect(e, { depth: 20, showHidden: true })]
    for (let x = e; x instanceof Error; x = x.cause)
      parts.push(x.message, String(x), x.stack ?? '', JSON.stringify(x))
    return parts.join('\n')
  }

  it('resetPassword → 400 정책 위반', async () => {
    next = {
      status: 400,
      body: '{"error":"invalidPasswordMinLengthMessage","error_description":"Invalid password: minimum length 8."}',
    }
    const e = await rejected(() => admin.users.resetPassword('u', FAKE_PASSWORD, false))
    expect(named(e)).toBe('KeycloakAdminError: HTTP 400: invalidPasswordMinLengthMessage')
    expect((e as KeycloakAdminError).status).toBe(400)
    expect(exposed(e)).not.toContain(FAKE_PASSWORD)
  })

  for (const [where, body] of [
    ['평문', `cannot store ${FAKE_PASSWORD}`],
    ['error_description', `{"error":"unknown_error","error_description":"${FAKE_PASSWORD}"}`],
    ['요청 본문 그대로', PASSWORD_BODY],
  ] as const) {
    it(`resetPassword → 500 이 비밀번호를 되읊는다(${where})`, async () => {
      next = { status: 500, body }
      const e = await rejected(() => admin.users.resetPassword('u', FAKE_PASSWORD, true))
      expect(e.constructor).toBe(KeycloakAdminError)
      expect((e as KeycloakAdminError).status).toBe(500)
      expect(exposed(e)).not.toContain(FAKE_PASSWORD)
    })
  }

  for (const [label, call] of [
    ['getSecret', () => admin.clients.getSecret('c')],
    ['regenerateSecret', () => admin.clients.regenerateSecret('c')],
  ] as const) {
    it(`${label} → 200 의 잘린 JSON 이 시크릿을 담는다`, async () => {
      next = { status: 200, body: `{"type":"secret","value":"${FAKE_SECRET}"` }
      const e = await rejected(call)
      expect(e).toBeInstanceOf(KeycloakTransportError)
      expect(exposed(e)).not.toContain(FAKE_SECRET)
    })
  }
})
