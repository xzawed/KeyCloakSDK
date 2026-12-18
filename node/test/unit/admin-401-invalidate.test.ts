/**
 * admin 401 invalidates — 파사드 요청이 HTTP 401 을 받으면 그 요청이 보낸 Bearer(`sendableBearer` 가 돌려준 값)로
 * 공급자의 선택 훅 `invalidate(token)` 을 부른다. 호출은 오늘의 401 오류 그대로 실패하고 다시 보내지 않는다. SDK 의
 * `ClientCredentialsTokenProvider` 는 비교 후 무효화다 — 캐시가 그 값일 때만 버린다(그 사이 갱신된 토큰은 남는다).
 *
 * 수정 전(main d6ccf64c): 401 뒤에도 캐시는 만료까지 같은 토큰을 내줬다 — 서버가 폐기한 토큰(세션 끊김 · 키 교체 ·
 * 클라이언트 시크릿 교체)으로 다음 호출들이 최대 토큰 수명 동안 계속 401 이었다. `raw()` 와 토큰 발급은 이 훅의 자리가
 * 아니다.
 */
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import {
  AdminClient,
  ClientCredentialsTokenProvider,
  defineConfig,
  KeycloakAdminError,
  KeycloakClient,
  KeycloakForbiddenError,
  type TokenProvider,
} from '../../src/index.js'
import { TokenSet } from '../../src/tokens.js'
import { startFakeIdp, tokenResponse, type FakeIdp } from './fake-idp.js'

const UNAUTHORIZED = { status: 401, head: JSON.stringify({ error: 'HTTP 401 Unauthorized' }) }

let idp: FakeIdp

beforeEach(async () => {
  idp = await startFakeIdp()
})

afterEach(async () => {
  await idp.close()
})

async function failure(run: () => Promise<unknown>): Promise<unknown> {
  return run().then(
    () => new Error('the call succeeded'),
    (e: unknown) => e,
  )
}

/** 공급자 — 주어진 값을 그대로 내주고 `invalidate` 에 넘어온 값을 적는다. */
function recording(token: string): TokenProvider & { readonly invalidated: string[] } {
  const invalidated: string[] = []
  return {
    invalidated,
    getAccessToken: () => Promise.resolve(token),
    invalidate: (t: string) => {
      invalidated.push(t)
    },
  }
}

function config() {
  return defineConfig({ serverUrl: idp.origin, realm: 'r', clientId: 'c', clientSecret: 's' })
}

type Op = readonly [string, (a: AdminClient) => Promise<unknown>]

/** 파사드의 요청 꼴 다섯 — 단건 GET · 목록 · 생성(id · 이름) · 갱신 PUT · 삭제 DELETE. */
const OPS: readonly Op[] = [
  ['users.get', (a) => a.users.get('u1')],
  ['users.search', (a) => a.users.search('alice')],
  ['users.create', (a) => a.users.create({ username: 'alice' })],
  ['roles.create', (a) => a.roles.create({ name: 'r1' })],
  ['users.update', (a) => a.users.update('u1', { firstName: 'A' })],
  ['users.delete', (a) => a.users.delete('u1')],
]

describe('admin 401 invalidates the cached token', () => {
  it('admin 401 invalidates — the next facade call grants again (1 → 2) and sends the new token', async () => {
    idp.token = { head: tokenResponse('token-A') }
    const kc = KeycloakClient.create({
      serverUrl: idp.origin,
      realm: 'r',
      clientId: 'c',
      clientSecret: 's',
    })
    try {
      const admin = await kc.admin()
      expect(idp.counts.token).toBe(1)

      idp.admin = UNAUTHORIZED
      await failure(() => admin.users.search('x'))
      expect(idp.last.adminAuthorization).toBe('Bearer token-A')
      expect(idp.counts.token).toBe(1) // 401 은 그 자리에서 다시 발급하지 않는다

      idp.token = { head: tokenResponse('token-B') }
      idp.admin = { status: 200, head: '[]' }
      await admin.users.search('x')
      expect(idp.counts.token).toBe(2)
      expect(idp.last.adminAuthorization).toBe('Bearer token-B')
    } finally {
      await kc.close()
    }
  })

  it('admin 401 invalidates — the 401 call fails with the same error and is not resent', async () => {
    const provider = recording('tok')
    const admin = await AdminClient.create(config(), provider)
    idp.admin = UNAUTHORIZED
    const before = idp.counts.admin
    const e = await failure(() => admin.users.search('x'))
    expect(idp.counts.admin - before).toBe(1)
    expect(e).toBeInstanceOf(KeycloakAdminError)
    expect((e as KeycloakAdminError).message).toBe('HTTP 401: HTTP 401 Unauthorized')
    expect((e as KeycloakAdminError).status).toBe(401)
    expect(provider.invalidated).toEqual(['tok'])
  })

  it.each(OPS)('admin 401 invalidates — %s passes the bearer it sent', async (_name, op) => {
    // 공급자가 낸 값의 앞뒤 공백을 뗀 값이 보낸 값이고, 훅이 받는 값이다.
    const provider = recording(' tok-sent\n')
    const admin = await AdminClient.create(config(), provider)
    idp.admin = UNAUTHORIZED
    const before = idp.counts.admin
    const e = await failure(() => op(admin))
    expect(e).toBeInstanceOf(KeycloakAdminError)
    expect((e as KeycloakAdminError).status).toBe(401)
    expect(idp.counts.admin - before).toBe(1)
    expect(idp.last.adminAuthorization).toBe('Bearer tok-sent')
    expect(provider.invalidated).toEqual(['tok-sent'])
  })

  it('admin 401 invalidates — not on another status (403, 404, 500)', async () => {
    const provider = recording('tok')
    const admin = await AdminClient.create(config(), provider)
    idp.admin = { status: 403, head: JSON.stringify({ error: 'forbidden' }) }
    expect(await failure(() => admin.users.search('x'))).toBeInstanceOf(KeycloakForbiddenError)
    idp.admin = { status: 404, head: '{}' }
    await failure(() => admin.users.get('u1'))
    idp.admin = { status: 500, head: '{}' }
    await failure(() => admin.users.delete('u1'))
    expect(provider.invalidated).toEqual([])
  })

  it('admin 401 invalidates — not on raw()', async () => {
    const provider = recording('tok')
    const admin = await AdminClient.create(config(), provider)
    idp.admin = UNAUTHORIZED
    await failure(() => admin.raw().users.find())
    expect(idp.counts.admin).toBeGreaterThan(0)
    expect(provider.invalidated).toEqual([])
  })

  it('admin 401 invalidates — a provider without the hook is unaffected', async () => {
    const admin = await AdminClient.create(config(), {
      getAccessToken: () => Promise.resolve('tok'),
    })
    idp.admin = UNAUTHORIZED
    const e = await failure(() => admin.users.search('x'))
    expect(e).toBeInstanceOf(KeycloakAdminError)
    expect((e as KeycloakAdminError).message).toBe('HTTP 401: HTTP 401 Unauthorized')
  })

  it('admin 401 invalidates — a hook that throws does not change the 401 error', async () => {
    const admin = await AdminClient.create(config(), {
      getAccessToken: () => Promise.resolve('tok'),
      invalidate: () => {
        throw new Error('hook failed')
      },
    })
    idp.admin = UNAUTHORIZED
    const e = await failure(() => admin.users.search('x'))
    expect(e).toBeInstanceOf(KeycloakAdminError)
    expect((e as KeycloakAdminError).message).toBe('HTTP 401: HTTP 401 Unauthorized')
    expect((e as KeycloakAdminError).status).toBe(401)
  })
})

describe('admin 401 invalidates — ClientCredentialsTokenProvider compare-and-invalidate', () => {
  const tokenSet = (accessToken: string): TokenSet =>
    new TokenSet(accessToken, 'Bearer', 300, Math.floor(Date.now() / 1000) + 300)

  function provider(tokens: string[]) {
    let grants = 0
    const p = new ClientCredentialsTokenProvider({
      clientCredentialsToken: () => Promise.resolve(tokenSet(tokens[grants++] as string)),
    })
    return { p, grants: () => grants }
  }

  it('admin 401 invalidates — the cached token drops and the next call grants again', async () => {
    const { p, grants } = provider(['t1', 't2'])
    expect(await p.getAccessToken()).toBe('t1')
    p.invalidate('t1')
    expect(await p.getAccessToken()).toBe('t2')
    expect(grants()).toBe(2)
  })

  it('admin 401 invalidates — a token that is no longer the cached one keeps the cache', async () => {
    const { p, grants } = provider(['t1', 't2'])
    expect(await p.getAccessToken()).toBe('t1')
    p.invalidate('t0-stale')
    expect(await p.getAccessToken()).toBe('t1')
    expect(grants()).toBe(1)
  })

  it('admin 401 invalidates — with nothing cached it is a no-op', async () => {
    const { p, grants } = provider(['t1'])
    p.invalidate('t1')
    expect(await p.getAccessToken()).toBe('t1')
    expect(grants()).toBe(1)
  })

  it('admin 401 invalidates — a grant in flight is kept (its token is newer than the 401)', async () => {
    let release!: (ts: TokenSet) => void
    let grants = 0
    const p = new ClientCredentialsTokenProvider({
      clientCredentialsToken: () => {
        grants += 1
        return grants === 1
          ? Promise.resolve(tokenSet('t1'))
          : new Promise<TokenSet>((r) => {
              release = r
            })
      },
    })
    expect(await p.getAccessToken()).toBe('t1')
    p.invalidate('t1')
    const pending = p.getAccessToken() // 두 번째 발급이 진행 중
    p.invalidate('t1') // 늦게 도착한 같은 401 — 아직 캐시는 비어 있다
    release(tokenSet('t2'))
    expect(await pending).toBe('t2')
    p.invalidate('t1') // 더 늦게 — 이제 캐시는 t2 다
    expect(await p.getAccessToken()).toBe('t2')
    expect(grants).toBe(2)
  })
})
