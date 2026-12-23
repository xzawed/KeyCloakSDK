import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'

// @keycloak/keycloak-admin-client 는 `raw()` 의 탈출구로만 남았다 — 목킹해 생성 인자·토큰 배선을 격리 검증한다.
// 파사드의 요청은 전역 `fetch` 로 직접 나가므로(`src/admin/http.ts`) 그 자리를 스텁으로 갈아 요청을 본다.
// 와이어 그대로의 대조(머리 순서 · 본문 바이트)와 본문 상한은 `admin-response-body.test.ts` 가 진짜 서버로 잰다.
const h = vi.hoisted(() => {
  const kc = {
    baseUrl: '',
    realmName: '',
    timeout: undefined as number | undefined,
    auth: vi.fn().mockResolvedValue(undefined),
    registerTokenProvider: vi.fn(),
    users: { create: vi.fn(), findOne: vi.fn(), find: vi.fn(), update: vi.fn(), del: vi.fn() },
    clients: { create: vi.fn(), findOne: vi.fn(), find: vi.fn(), update: vi.fn(), del: vi.fn() },
    realms: { create: vi.fn(), findOne: vi.fn(), find: vi.fn(), update: vi.fn(), del: vi.fn() },
    roles: {
      create: vi.fn(),
      findOneByName: vi.fn(),
      find: vi.fn(),
      updateByName: vi.fn(),
      delByName: vi.fn(),
    },
    groups: { create: vi.fn(), findOne: vi.fn(), find: vi.fn(), update: vi.fn(), del: vi.fn() },
  }
  // ⚠️ vitest 4: 생성자로 쓰이는 목은 `function`/`class` 여야 한다(화살표 함수 불가).
  const ctor = vi.fn(function (config: Record<string, unknown>) {
    Object.assign(kc, config)
    return kc
  })
  return { kc, ctor }
})

vi.mock('@keycloak/keycloak-admin-client', () => ({ default: h.ctor }))

import { AdminClient } from '../../src/admin/index.js'
import { defineConfig } from '../../src/config.js'
import { TOKEN_RESPONSE_MAX_BYTES } from '../../src/token-response-cap.js'
import { USER_AGENT } from '../../src/user-agent.js'
import {
  KeycloakNotFoundError,
  KeycloakConflictError,
  KeycloakForbiddenError,
  KeycloakAdminError,
  KeycloakConfigError,
  KeycloakTransportError,
} from '../../src/errors.js'

const cfg = defineConfig({
  serverUrl: 'https://kc.example.com',
  realm: 'demo',
  clientId: 'svc',
  clientSecret: 'sekret',
  readTimeoutMs: 12345,
})

const BASE = 'https://kc.example.com/admin/realms'

// admin은 core의 TokenProvider 인터페이스로 토큰을 주입받는다(파사드가 캐싱 provider를 배선).
// 여기서는 provider를 목킹해 admin의 등록/초기획득/경계변환 배선을 격리 검증한다.
const provider = { getAccessToken: vi.fn() }

const fetchMock = vi.fn<typeof fetch>()

/**
 * 다음 fetch 하나의 응답을 정한다 — 본문이 문자열이 아니면 Keycloak 처럼 `application/json` 으로 싣는다(파사드 읽기는 그
 * 미디어 타입의 2xx 만 쓴다 — 묶음 v. 문자열 본문의 `Response` 는 `text/plain;charset=UTF-8` 이다).
 */
function reply(status: number, body?: unknown, headers?: Record<string, string>): void {
  const payload = body === undefined ? null : typeof body === 'string' ? body : JSON.stringify(body)
  const json = body !== undefined && typeof body !== 'string'
  fetchMock.mockResolvedValueOnce(
    new Response(payload, {
      status,
      headers: { ...(json ? { 'content-type': 'application/json' } : {}), ...headers },
    }),
  )
}

/** 마지막 fetch 의 요청 — URL · 메서드 · 본문 · 머리 · 옵션. */
function sent(): {
  url: string
  method?: string
  body: unknown
  headers: Headers
  init?: RequestInit
} {
  const last = fetchMock.mock.calls.at(-1)
  if (last === undefined) throw new Error('fetch was not called')
  const [input, init] = last
  return {
    url: String(input),
    method: init?.method,
    body: init?.body,
    headers: new Headers(init?.headers),
    init,
  }
}

beforeEach(() => {
  // resetAllMocks: 호출 기록 + 구현 모두 초기화(테스트 간 mockRejectedValue 오염 방지).
  // 이후 ctor/auth/fetch 기본 구현을 재확립한다.
  vi.resetAllMocks()
  h.ctor.mockImplementation(function (config: Record<string, unknown>) {
    Object.assign(h.kc, config)
    return h.kc
  })
  h.kc.auth.mockResolvedValue(undefined)
  provider.getAccessToken.mockResolvedValue('access-token')
  fetchMock.mockImplementation(() => Promise.resolve(new Response(null, { status: 204 })))
  vi.stubGlobal('fetch', fetchMock)
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('AdminClient.create — 생성/인증/타임아웃 주입', () => {
  it('baseUrl/realmName/timeout(ms)+리다이렉트 차단을 주입하고 SDK TokenProvider를 등록한다(내장 auth 미사용)', async () => {
    await AdminClient.create(cfg, provider)
    expect(h.ctor).toHaveBeenCalledWith({
      baseUrl: 'https://kc.example.com',
      realmName: 'demo',
      timeout: 12345, // ms — admin-client가 AbortSignal.timeout(ms)로 적용(무한대기 방지)
      // SSRF 하드닝 — admin REST가 3xx를 따라가면 **Authorization 헤더를 리다이렉트 대상까지
      // 들고 가고**(실측) 호출은 성공으로 resolve된다. 이 옵션은 admin-client가 모든 리소스
      // fetch에 전달한다(`raw()` 의 요청). 여기서 함께 고정하지 않으면 생성자 옵션 리팩터에서 조용히 사라진다.
      // dispatcher — AdminClient 의 연결 풀(connectTimeoutMs). `connect-timeout.test.ts` 가 와이어로 잰다.
      requestOptions: {
        redirect: 'manual',
        dispatcher: expect.any(Object),
        headers: new Headers({ 'user-agent': USER_AGENT }),
      },
    })
    // 만료 시 재인증하는 SDK provider를 등록하고, 크래시·refresh-only 만료버그의 원인인 kc.auth()는
    // 호출하지 않는다.
    expect(h.kc.registerTokenProvider).toHaveBeenCalledOnce()
    expect(h.kc.auth).not.toHaveBeenCalled()
    // 초기 토큰 확보(fail-fast + 캐시 워밍)로 provider에서 한 번 이상 토큰을 얻는다.
    expect(provider.getAccessToken).toHaveBeenCalled()
  })

  // 주입된 provider 가 인증한다 — clientSecret 은 이 경로에서 읽히지 않는다(파사드 `admin()` 은 여전히 요구한다).
  it('admin injected provider no secret — clientSecret 없이도 provider 로 생성된다', async () => {
    const noSecret = defineConfig({ serverUrl: 'https://kc', realm: 'r', clientId: 'c' })
    await expect(AdminClient.create(noSecret, provider)).resolves.toBeInstanceOf(AdminClient)
    expect(h.ctor).toHaveBeenCalledTimes(1)
    expect(provider.getAccessToken).toHaveBeenCalledTimes(1)
  })

  it('raw()는 하위 admin-client(탈출구)를 노출한다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    expect(admin.raw()).toBe(h.kc)
  })

  it('초기 토큰 획득 전송 실패는 KeycloakTransportError로 변환한다(raw 누출 금지)', async () => {
    provider.getAccessToken.mockRejectedValue(
      new TypeError('fetch failed', {
        cause: Object.assign(new Error('connect ECONNREFUSED'), { code: 'ECONNREFUSED' }),
      }),
    )
    await expect(AdminClient.create(cfg, provider)).rejects.toBeInstanceOf(KeycloakTransportError)
  })
})

describe('파사드의 요청 — admin-client 메서드를 거치지 않는다', () => {
  it('요청마다 Bearer · 리다이렉트 금지 · 읽기 기한을 싣는다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    provider.getAccessToken.mockResolvedValue('fresh-token')
    await admin.users.update('u-1', { firstName: 'B' })
    const { headers, init } = sent()
    expect(headers.get('authorization')).toBe('Bearer fresh-token')
    expect(headers.get('accept')).toBe('application/json, text/plain, */*')
    expect(headers.get('content-type')).toBe('application/json')
    expect(init?.redirect).toBe('manual')
    expect(init?.signal).toBeInstanceOf(AbortSignal)
  })

  it('본문 없는 요청(GET)에는 content-type 을 싣지 않는다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(200, [])
    await admin.realms.list()
    expect(sent().headers.has('content-type')).toBe(false)
    expect(sent().body).toBeUndefined()
  })

  // 손으로 지은 설정의 읽기 기한 0 — 전에는 기한 없이(admin-client 처럼) 받았다. 이제 주입 경로도 defineConfig 와 같은
  // 규칙을 타므로(admin-create-config.test.ts) 생성 단계에서 거부하고 아무것도 짓지 않는다 — .NET CreateAsync 와 같다.
  it('읽기 기한이 0 이면(손으로 지은 설정) 생성 단계에서 거부한다', async () => {
    await expect(AdminClient.create({ ...cfg, readTimeoutMs: 0 }, provider)).rejects.toEqual(
      new KeycloakConfigError('readTimeoutMs must be > 0 and <= 2147483647'),
    )
    expect(h.ctor).not.toHaveBeenCalled()
  })

  it('본문 취소가 실패해도 결과는 그대로다 — 쓰기의 2xx · 상한보다 길다고 알린 오류 본문', async () => {
    const admin = await AdminClient.create(cfg, provider)
    const stubborn = (status: number, length: string): Response =>
      new Response(
        new ReadableStream({
          cancel() {
            throw new Error('cancel failed')
          },
        }),
        { status, headers: { 'content-length': length } },
      )
    fetchMock.mockResolvedValueOnce(stubborn(200, '10'))
    await expect(admin.users.update('u-1', {})).resolves.toBeUndefined()
    fetchMock.mockResolvedValueOnce(stubborn(404, '2000000'))
    await expect(admin.users.delete('u-1')).rejects.toBeInstanceOf(KeycloakNotFoundError)
  })

  /**
   * 오류 본문은 상한 + 1 바이트(넘는지 보는 한 바이트)까지만 꺼낸다 — 조각이 커도. 길이를 알리지 않은 바이트 스트림이
   * 64 KiB 조각을 내면, 청하는 길이를 정하는 BYOB 읽기는 상한 + 1 에서 멈추고 기본 리더는 조각 하나만큼 넘는다. 루프백
   * 시험은 서버가 쓴 양만 보고 우리가 꺼낸 양은 못 보므로 여기서 센다.
   */
  it('오류 본문은 상한 + 1 바이트까지만 꺼낸다 — 길이를 알리지 않은 큰 조각이어도', async () => {
    const admin = await AdminClient.create(cfg, provider)
    const piece = 65_536
    let delivered = 0
    const endless = new ReadableStream({
      type: 'bytes',
      pull(controller) {
        const request = controller.byobRequest
        if (request?.view) {
          const n = Math.min(request.view.byteLength, piece)
          new Uint8Array(request.view.buffer, request.view.byteOffset, n).fill(0x20)
          delivered += n
          request.respond(n)
        } else {
          controller.enqueue(new Uint8Array(piece).fill(0x20))
          delivered += piece
        }
      },
    })
    fetchMock.mockResolvedValueOnce(new Response(endless, { status: 404 }))
    await expect(admin.users.update('u-1', {})).rejects.toBeInstanceOf(KeycloakNotFoundError)
    expect(delivered).toBeGreaterThan(TOKEN_RESPONSE_MAX_BYTES)
    expect(delivered).toBeLessThanOrEqual(TOKEN_RESPONSE_MAX_BYTES + 1)
  })

  it('다섯 리소스 어느 것도 admin-client 메서드를 부르지 않는다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    await admin.users.delete('u')
    await admin.clients.delete('c')
    await admin.realms.delete('r')
    await admin.roles.delete('n')
    await admin.groups.delete('g')
    for (const resource of [h.kc.users, h.kc.clients, h.kc.realms, h.kc.roles, h.kc.groups])
      for (const method of Object.values(resource)) expect(method).not.toHaveBeenCalled()
    expect(fetchMock).toHaveBeenCalledTimes(5)
  })
})

describe('예외 경계 변환 (HTTP 상태 → SDK 예외)', () => {
  it('404 → KeycloakNotFoundError', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(404, { errorMessage: 'boom' })
    await expect(admin.users.update('id', {})).rejects.toBeInstanceOf(KeycloakNotFoundError)
  })
  it('409 → KeycloakConflictError', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(409, { errorMessage: 'boom' })
    await expect(admin.users.create({})).rejects.toBeInstanceOf(KeycloakConflictError)
  })
  it('403 → KeycloakForbiddenError', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(403, { errorMessage: 'boom' })
    await expect(admin.users.delete('id')).rejects.toBeInstanceOf(KeycloakForbiddenError)
  })
  it('그 외 상태 → KeycloakAdminError', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(500, { errorMessage: 'boom' })
    await expect(admin.users.search()).rejects.toBeInstanceOf(KeycloakAdminError)
  })
  it('상태 없는 프로그래밍 오류(cause 없는 TypeError)는 그대로 전파한다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    const raw = new TypeError('bug')
    fetchMock.mockRejectedValueOnce(raw)
    await expect(admin.users.search()).rejects.toBe(raw)
  })
  it('전송 실패(undici fetch failed = cause 있는 TypeError)는 KeycloakTransportError로 변환한다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    const fetchFailed = new TypeError('fetch failed', {
      cause: Object.assign(new Error('connect ECONNREFUSED 127.0.0.1:8080'), {
        code: 'ECONNREFUSED',
      }),
    })
    fetchMock.mockRejectedValueOnce(fetchFailed)
    await expect(admin.users.search()).rejects.toBeInstanceOf(KeycloakTransportError)
  })
  it('타임아웃(AbortError)은 KeycloakTransportError로 변환한다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    const timeout = Object.assign(new Error('The operation was aborted'), { name: 'AbortError' })
    fetchMock.mockRejectedValueOnce(timeout)
    await expect(admin.users.search()).rejects.toBeInstanceOf(KeycloakTransportError)
  })
})

describe('UsersResource', () => {
  it('create는 realm 의 컬렉션에 POST 하고 Location 의 마지막 조각을 id 로 돌려준다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(201, undefined, { location: `${BASE}/demo/users/u-1` })
    expect(await admin.users.create({ username: 'bob' })).toBe('u-1')
    expect(sent()).toMatchObject({
      url: `${BASE}/demo/users/`,
      method: 'POST',
      body: '{"username":"bob"}',
    })
  })
  it('get은 id 로 GET 하고, 404 면 KeycloakNotFoundError', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(200, { id: 'u-1', username: 'bob' })
    expect(await admin.users.get('u-1')).toEqual({ id: 'u-1', username: 'bob' })
    expect(sent()).toMatchObject({ url: `${BASE}/demo/users/u-1`, method: 'GET' })
    reply(404, { error: 'User not found' })
    await expect(admin.users.get('missing')).rejects.toThrow('User not found: missing')
    reply(404, { error: 'User not found' })
    await expect(admin.users.get('missing')).rejects.toBeInstanceOf(KeycloakNotFoundError)
  })
  it('search는 username/first/max 를 쿼리로 보낸다 — 없는 username 은 뺀다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(200, [{ id: 'u-1' }])
    expect(await admin.users.search('bob', 5, 10)).toEqual([{ id: 'u-1' }])
    expect(sent().url).toBe(`${BASE}/demo/users/?username=bob&first=5&max=10`)
    reply(200, [])
    await admin.users.search()
    expect(sent().url).toBe(`${BASE}/demo/users/?first=0&max=100`)
  })
  it('update/delete는 id 로 주소를 잡는다 — update 는 본문 그대로, delete 는 빈 객체', async () => {
    const admin = await AdminClient.create(cfg, provider)
    await admin.users.update('u-1', { firstName: 'B' })
    expect(sent()).toMatchObject({
      url: `${BASE}/demo/users/u-1`,
      method: 'PUT',
      body: '{"firstName":"B"}',
    })
    await admin.users.delete('u-1')
    expect(sent()).toMatchObject({ url: `${BASE}/demo/users/u-1`, method: 'DELETE', body: '{}' })
  })
})

describe('ClientsResource', () => {
  it('create→id, findByClientId, get(없으면 NotFound), update, delete', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(201, undefined, { location: `${BASE}/demo/clients/c-1` })
    expect(await admin.clients.create({ clientId: 'app' })).toBe('c-1')
    expect(sent()).toMatchObject({ url: `${BASE}/demo/clients/`, body: '{"clientId":"app"}' })
    reply(200, [{ id: 'c-1', clientId: 'app' }])
    expect(await admin.clients.findByClientId('app')).toHaveLength(1)
    expect(sent().url).toBe(`${BASE}/demo/clients/?clientId=app`)
    reply(404, {})
    await expect(admin.clients.get('missing')).rejects.toThrow('Client not found: missing')
    await admin.clients.update('c-1', { name: 'x' })
    expect(sent()).toMatchObject({
      url: `${BASE}/demo/clients/c-1`,
      method: 'PUT',
      body: '{"name":"x"}',
    })
    await admin.clients.delete('c-1')
    expect(sent()).toMatchObject({ url: `${BASE}/demo/clients/c-1`, method: 'DELETE' })
  })
})

describe('RealmsResource', () => {
  it('create는 payload를 그대로, get/delete는 realm 이름으로 주소를 잡는다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(201, undefined, { location: `${BASE}/new-realm` })
    await admin.realms.create({ realm: 'new-realm', enabled: true })
    expect(sent()).toMatchObject({
      url: `${BASE}/`,
      method: 'POST',
      body: '{"realm":"new-realm","enabled":true}',
    })
    reply(200, { realm: 'new-realm' })
    expect(await admin.realms.get('new-realm')).toEqual({ realm: 'new-realm' })
    expect(sent().url).toBe(`${BASE}/new-realm`)
    reply(404, {})
    await expect(admin.realms.get('nope')).rejects.toThrow('Realm not found: nope')
    await admin.realms.delete('new-realm')
    expect(sent()).toMatchObject({ url: `${BASE}/new-realm`, method: 'DELETE' })
  })

  // ⚠️ 경로(현재 이름)와 body(새 이름)를 **분리**해 넘겨야 rename이 된다.
  it('list는 렐름 컬렉션, update는 현재 이름으로 주소를 잡고 body는 그대로 넘긴다(rename 가능)', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(200, [{ realm: 'demo' }, { realm: 'other' }])
    expect(await admin.realms.list()).toHaveLength(2)
    expect(sent()).toMatchObject({ url: `${BASE}/`, method: 'GET' })
    await admin.realms.update('demo', { realm: 'demo-renamed', displayName: 'D' })
    expect(sent()).toMatchObject({
      url: `${BASE}/demo`,
      method: 'PUT',
      body: '{"realm":"demo-renamed","displayName":"D"}',
    })
  })
})

describe('RolesResource (API 편차: 이름으로 주소를 잡는다)', () => {
  it('create, get(name), list, delete(name)', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(201, undefined, { location: `${BASE}/demo/roles/admin` })
    await admin.roles.create({ name: 'admin' })
    expect(sent()).toMatchObject({
      url: `${BASE}/demo/roles`,
      method: 'POST',
      body: '{"name":"admin"}',
    })
    reply(200, { name: 'admin' })
    expect(await admin.roles.get('admin')).toEqual({ name: 'admin' })
    expect(sent().url).toBe(`${BASE}/demo/roles/admin`)
    reply(404, {})
    await expect(admin.roles.get('nope')).rejects.toThrow('Role not found: nope')
    reply(200, [{ name: 'admin' }])
    expect(await admin.roles.list()).toHaveLength(1)
    expect(sent().url).toBe(`${BASE}/demo/roles`)
    await admin.roles.delete('admin')
    expect(sent()).toMatchObject({ url: `${BASE}/demo/roles/admin`, method: 'DELETE' })
  })

  // ⚠️ 경로(현재 이름)와 body(새 이름)를 **분리**해 넘겨야 rename이 된다.
  // 경로 인자를 body의 name으로 덮어쓰면 rename이 조용한 no-op이 된다(Go에서 실제로 걸린 함정).
  it('update는 현재 이름으로 주소를 잡고 body는 그대로 넘긴다(rename 가능)', async () => {
    const admin = await AdminClient.create(cfg, provider)
    await admin.roles.update('admin', { name: 'admin-renamed', description: 'x' })
    expect(sent()).toMatchObject({
      url: `${BASE}/demo/roles/admin`,
      method: 'PUT',
      body: '{"name":"admin-renamed","description":"x"}',
    })
  })
})

describe('GroupsResource', () => {
  it('create→id, get(없으면 NotFound), list(first/max), delete', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(201, undefined, { location: `${BASE}/demo/groups/g-1` })
    expect(await admin.groups.create({ name: 'team' })).toBe('g-1')
    expect(sent()).toMatchObject({ url: `${BASE}/demo/groups/`, body: '{"name":"team"}' })
    reply(200, { id: 'g-1', name: 'team' })
    expect(await admin.groups.get('g-1')).toEqual({ id: 'g-1', name: 'team' })
    reply(404, {})
    await expect(admin.groups.get('nope')).rejects.toThrow('Group not found: nope')
    reply(200, [{ id: 'g-1' }])
    await admin.groups.list(2, 20)
    expect(sent().url).toBe(`${BASE}/demo/groups/?first=2&max=20`)
    await admin.groups.delete('g-1')
    expect(sent()).toMatchObject({ url: `${BASE}/demo/groups/g-1`, method: 'DELETE' })
  })

  it('update는 id로 주소를 잡고 body는 그대로 넘긴다(rename 가능)', async () => {
    const admin = await AdminClient.create(cfg, provider)
    await admin.groups.update('g-1', { name: 'team-renamed' })
    expect(sent()).toMatchObject({
      url: `${BASE}/demo/groups/g-1`,
      method: 'PUT',
      body: '{"name":"team-renamed"}',
    })
  })
})

/**
 * 아홉 SDK 가 같이 쓰는 `Location` 벡터(등록부 admin-create-relative-location) — `{base}` 는 서버, `{path}` 는 보낸 컬렉션
 * 경로(끝 `/` 없이), `{coll}` 은 그 마지막 조각, `{other}` 는 다른 컬렉션. 셋째는 돌려줄 id, `null` 이면 id 없음 오류다.
 */
const LOCATION_VECTORS: ReadonlyArray<readonly [string, string | null, string | null]> = [
  ['L1 absolute', '{base}{path}/abc-123', 'abc-123'],
  ['L2 path-absolute', '{path}/abc-123', 'abc-123'],
  ['L3 relative path', '{coll}/abc-123', 'abc-123'],
  ['L4 relative', 'abc-123', null],
  ['L5 another host', 'https://internal.example:8443{path}/abc-123', 'abc-123'],
  ['L6 gateway prefix', 'https://gw.example/kc{path}/abc-123', 'abc-123'],
  ['L7 query and fragment', '{base}{path}/abc-123?x=1#f', 'abc-123'],
  ['L8 trailing slash', '{base}{path}/abc-123/', 'abc-123'],
  ['L9 another collection', '../{other}/abc-123', null],
  ['L10 root', '/', null],
  ['L11 empty value', '', null],
  ['L12 absent', null, null],
  ['L13 percent-encoded', '{base}{path}/abc%20123', 'abc 123'],
]

/** 그 create 가 낸 결과 — `ok <값>` 이거나 `<오류 클래스>(<상태>): <문구>`. */
async function outcome(run: () => Promise<unknown>): Promise<string> {
  try {
    return `ok ${String(await run())}`
  } catch (e) {
    return e instanceof KeycloakAdminError
      ? `${e.constructor.name}(${String(e.status)}): ${e.message}`
      : String(e)
  }
}

describe('create — Location 은 보낸 요청의 URL 에 대해 풀어 읽는다(RFC 9110 §10.2.2)', () => {
  /**
   * 서버가 id 를 매기는 users · clients · groups — 풀린 경로의 마지막 조각이 id 이고, 그 앞 조각은 보낸 컬렉션이어야 한다.
   * 쿼리 · 조각은 id 가 아니고 퍼센트 인코딩은 UTF-8 로 푼다(아래 createdIdDecodes). 없거나 빈 값, 다른 컬렉션 · id 없는 경로는 id 없음 오류다(그 응답의
   * 상태를 실은 `KeycloakAdminError` — 문구는 예전 그대로). users 는 열세 벡터 전부, clients · groups 는 L1 · L2 · L4 · L7 · L9.
   * ⚠️ node 는 셋을 admin-client 처럼 끝 `/` 로 보낸다(`POST /users/`) — 그 URL 에 대해 `abc-123` 은 컬렉션 안이다(L4 가 id 다).
   */
  it('열세 벡터 — users 전부, clients · groups 는 L1 · L2 · L4 · L7 · L9', async () => {
    const admin = await AdminClient.create(cfg, provider)
    const creates = [
      { coll: 'users', run: () => admin.users.create({ username: 'bob' }) },
      { coll: 'clients', run: () => admin.clients.create({ clientId: 'app' }) },
      { coll: 'groups', run: () => admin.groups.create({ name: 'team' }) },
    ]
    const wrong: string[] = []
    let cells = 0
    for (const { coll, run } of creates) {
      for (const [vector, template, want] of LOCATION_VECTORS) {
        const label = vector.split(' ')[0] ?? ''
        if (coll !== 'users' && !['L1', 'L2', 'L4', 'L7', 'L9'].includes(label)) continue
        cells++
        const location =
          template === null
            ? null
            : template
                .replaceAll('{base}', 'https://kc.example.com')
                .replaceAll('{path}', `/admin/realms/demo/${coll}`)
                .replaceAll('{coll}', coll)
                .replaceAll('{other}', coll === 'groups' ? 'users' : 'groups')
        const id = label === 'L4' ? 'abc-123' : want
        reply(201, undefined, location === null ? undefined : { location })
        const got = await outcome(run)
        const expected =
          id !== null
            ? `ok ${id}`
            : template === null
              ? 'KeycloakAdminError(201): location header is not found in request: '
              : 'KeycloakAdminError(201): resourceId is not found in Location header from request: '
        if (got !== expected) wrong.push(`${coll} ${vector}: ${got} — want ${expected}`)
      }
    }
    expect(cells).toBe(23)
    expect(wrong).toEqual([])
  })

  /**
   * 대조 — 이름으로 주소를 잡는 roles · realms 의 create 는 이 규칙 밖이고 예전 그대로다(admin-client 처럼 `Location` 을 요구하고
   * 마지막 `/` 조각이 비지 않기만 본다). 서버가 매기는 id 가 없고 `Location` 은 이름으로 끝난다 — `/` 를 품은 이름 `a/b` 의
   * `…/roles/a/b` 가 서버가 만든 뒤 실패하면 안 된다. 그 밖의 벡터도 예전 결과 그대로다.
   */
  it('roles · realms 는 예전 그대로 — 이름의 `/` · 상대 값 · 다른 컬렉션 · 쿼리도 성공, 없거나 끝이 `/` 면 오류', async () => {
    const admin = await AdminClient.create(cfg, provider)
    const named: ReadonlyArray<readonly [string, () => Promise<unknown>]> = [
      ['roles', () => admin.roles.create({ name: 'a/b' })],
      ['realms', () => admin.realms.create({ realm: 'n' })],
    ]
    const cases: ReadonlyArray<readonly [string | null, string]> = [
      [`${BASE}/demo/roles/a/b`, 'ok undefined'],
      [`${BASE}/demo/roles/abc-123`, 'ok undefined'],
      ['/admin/realms/demo/roles/abc-123', 'ok undefined'],
      ['abc-123', 'ok undefined'],
      ['../groups/abc-123', 'ok undefined'],
      [`${BASE}/demo/roles/abc-123?x=1#f`, 'ok undefined'],
      [
        `${BASE}/demo/roles/abc-123/`,
        'KeycloakAdminError(201): resourceId is not found in Location header from request: ',
      ],
      [null, 'KeycloakAdminError(201): location header is not found in request: '],
    ]
    const wrong: string[] = []
    for (const [name, run] of named) {
      for (const [location, expected] of cases) {
        reply(201, undefined, location === null ? undefined : { location })
        const got = await outcome(run)
        if (got !== expected) wrong.push(`${name} ${String(location)}: ${got} — want ${expected}`)
      }
    }
    expect(wrong).toEqual([])
  })

  it('풀리지 않는 값(범위 밖 포트)도 id 없음 오류다', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(201, undefined, {
      location: 'https://kc.example.com:99999/admin/realms/demo/users/abc-123',
    })
    const failure = await admin.users.create({ username: 'bob' }).catch((e: unknown) => e)
    expect(failure).toBeInstanceOf(KeycloakAdminError)
    expect(failure).toMatchObject({
      status: 201,
      message: 'resourceId is not found in Location header from request: ',
    })
  })
})

/**
 * create 가 돌려주는 id(등록부 admin-created-id-encoding-divergent) — Keycloak 26.6 은 보낸 클라이언트 `id` 를 그대로 저장하고
 * `Location` 은 그것을 퍼센트 인코딩해(손실 있게) 싣는다. clients 만 보낸 표현에 비지 않은 문자열 `id` 가 있으면 그것, 그 밖은
 * 마지막 조각을 UTF-8 퍼센트 디코딩한 값(`+` 는 그대로), 디코딩되지 않으면 조각 그대로다. 응답 검사는 그대로다.
 */
describe('create — createdIdDecodes: id 는 Keycloak 이 저장한 값이다', () => {
  const E = String.fromCodePoint(0xe9) // é
  const HANGUL = String.fromCodePoint(0xd55c, 0xae00) // 한글
  const UUID = '7f3c1e2a-4b5d-4e6f-8a9b-0c1d2e3f4a5b'

  /** 보낸 `id` 가 없을 때 — `Location` 의 마지막 조각과 돌려줄 id. */
  const ABSENT: ReadonlyArray<readonly [string, string]> = [
    ['%C3%A9-id', `${E}-id`],
    ['sp%20ace', 'sp ace'],
    ['%ED%95%9C%EA%B8%80', HANGUL],
    ['100%25', '100%'],
    ['a%25zz', 'a%zz'],
    ['q%3Fx', 'q?x'],
    ['h%23x', 'h#x'],
    ['plus+x', 'plus+x'],
    ['a%2eb', 'a.b'],
    ['%c3%a9', E],
    [UUID, UUID],
    // 디코딩되지 않는 조각은 그대로 — 잘못된 UTF-8 · 잘못된 escape · 잘린 escape · overlong
    ['%E9', '%E9'],
    ['a%zz', 'a%zz'],
    ['a%2', 'a%2'],
    ['%C0%AF', '%C0%AF'],
  ]

  it('createdIdDecodes the Location segment when no id was sent (users · clients · groups)', async () => {
    const admin = await AdminClient.create(cfg, provider)
    const creates = [
      { coll: 'users', run: () => admin.users.create({ username: 'bob' }) },
      { coll: 'clients', run: () => admin.clients.create({ clientId: 'app' }) },
      { coll: 'groups', run: () => admin.groups.create({ name: 'team' }) },
    ]
    const wrong: string[] = []
    for (const { coll, run } of creates) {
      for (const [seg, want] of ABSENT) {
        reply(201, undefined, { location: `${BASE}/demo/${coll}/${seg}` })
        const got = await outcome(run)
        if (got !== `ok ${want}`) wrong.push(`${coll} ${seg}: ${got} — want ok ${want}`)
      }
    }
    expect(wrong).toEqual([])
  })

  it('createdIdDecodes: users.create without id returns the decoded segment', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(201, undefined, { location: `${BASE}/demo/users/%C3%A9-id` })
    expect(await admin.users.create({ username: 'bob' })).toBe(`${E}-id`)
  })

  // Keycloak 은 보낸 user id 를 400 으로 거부하고 보낸 group id 는 이동으로 읽는다 — 저장하지 않으므로 보낸 id 를 쓰지 않는다.
  it('createdIdDecodes: users · groups ignore a sent id and return the Location segment', async () => {
    const admin = await AdminClient.create(cfg, provider)
    reply(201, undefined, { location: `${BASE}/demo/users/${UUID}` })
    expect(await admin.users.create({ username: 'bob', id: 'stale-id' })).toBe(UUID)
    reply(201, undefined, { location: `${BASE}/demo/groups/${UUID}` })
    expect(await admin.groups.create({ name: 'team', id: 'stale-id' })).toBe(UUID)
    reply(201, undefined, { location: `${BASE}/demo/users/%C3%A9-id` })
    expect(await admin.users.create({ username: 'bob', id: `${E}-id-sent` })).toBe(`${E}-id`)
  })

  it('createdIdDecodes: clients.create returns the sent id, not the Location segment', async () => {
    const admin = await AdminClient.create(cfg, provider)
    const cases: ReadonlyArray<readonly [string, string, string]> = [
      ['a%2eb', 'a%2eb', 'a%2eb'],
      ['a%252eb', 'a%252eb', 'a%252eb'],
      ['a%2e?', 'a%2e%3F', 'a%2e?'],
      [`${E}-id`, '%C3%A9-id', `${E}-id`],
      ['', '%C3%A9-id', `${E}-id`], // 빈 문자열은 id 가 아니다
    ]
    const wrong: string[] = []
    for (const [id, seg, want] of cases) {
      reply(201, undefined, { location: `${BASE}/demo/clients/${seg}` })
      const got = await outcome(() => admin.clients.create({ clientId: 'app', id }))
      if (got !== `ok ${want}`)
        wrong.push(`id ${JSON.stringify(id)} seg ${seg}: ${got} — want ok ${want}`)
    }
    expect(wrong).toEqual([])
    expect(sent().body).toBe(`{"clientId":"app","id":""}`)
  })

  it('createdIdDecodes: a sent id does not lift any response check', async () => {
    const admin = await AdminClient.create(cfg, provider)
    const run = (): Promise<string> => admin.clients.create({ clientId: 'app', id: 'my-id' })
    const noId =
      'KeycloakAdminError(201): resourceId is not found in Location header from request: '
    const cases: ReadonlyArray<readonly [string | null, string]> = [
      ['../groups/my-id', noId],
      [`${BASE}/demo/clients/`, noId],
      ['/', noId],
      ['', noId],
      ['https://kc.example.com:99999/admin/realms/demo/clients/my-id', noId],
      [null, 'KeycloakAdminError(201): location header is not found in request: '],
    ]
    const wrong: string[] = []
    for (const [location, expected] of cases) {
      reply(201, undefined, location === null ? undefined : { location })
      const got = await outcome(run)
      if (got !== expected) wrong.push(`${String(location)}: ${got} — want ${expected}`)
    }
    expect(wrong).toEqual([])
    reply(409, { errorMessage: 'Client my-id already exists' })
    await expect(run()).rejects.toBeInstanceOf(KeycloakConflictError)
  })
})

describe('close', () => {
  it('resolves (자원 정리 대칭 훅)', async () => {
    const admin = await AdminClient.create(cfg, provider)
    await expect(admin.close()).resolves.toBeUndefined()
  })
})
