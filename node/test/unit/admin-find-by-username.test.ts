/**
 * find by username — `users.findByUsername(username)` 는 정확일치 한 명을 찾는다(rust `find_user_by_username` 의 이식).
 * 와이어는 `GET …/users/?exact=true&first=0&max=2&username=<u>` 다. 0 명이면 `null`, 1 명이면 그 사용자, 2 명이면
 * 첫 사람을 고르지 않고 `KeycloakConflictError`(409 부류)다 — Keycloak 은 realm 안에서 username 의 유일성을 지키므로
 * 2 명은 그 불변식이 깨진 것이고, `max=1` 이면 1 명과 잘린 목록을 가를 수 없다. 오류 경계는 `search` 와 같다.
 *
 * 수정 전(main d6ccf64c): 이 메서드가 없었고 `search(username)` 은 부분일치라(`alice` 가 `malice` 도 찾는다) 소비자가
 * 결과의 첫 원소를 골랐다.
 */
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import {
  type AdminClient,
  KeycloakAdminError,
  KeycloakClient,
  KeycloakConflictError,
  KeycloakForbiddenError,
  KeycloakTransportError,
} from '../../src/index.js'
import { startFakeIdp, type FakeIdp } from './fake-idp.js'

let idp: FakeIdp
let kc: KeycloakClient
let admin: AdminClient

beforeAll(async () => {
  idp = await startFakeIdp()
  kc = KeycloakClient.create({
    serverUrl: idp.origin,
    realm: 'r',
    clientId: 'c',
    clientSecret: 's',
  })
  admin = await kc.admin()
})

afterAll(async () => {
  await kc.close()
  await idp.close()
})

async function failure(run: () => Promise<unknown>): Promise<unknown> {
  return run().then(
    () => new Error('the call succeeded'),
    (e: unknown) => e,
  )
}

const ALICE = { id: 'u-1', username: 'alice' }

describe('users.findByUsername', () => {
  it('find by username — wire query is exact=true&first=0&max=2&username=<u>, in that order', async () => {
    idp.admin = { status: 200, head: '[]' }
    await admin.users.findByUsername('alice')
    expect(idp.last.adminUrl).toBe('/admin/realms/r/users/?exact=true&first=0&max=2&username=alice')
  })

  it('find by username — the username is query-encoded (space, &, +, %, non-ASCII)', async () => {
    idp.admin = { status: 200, head: '[]' }
    await admin.users.findByUsername('a b&c+d%e=é')
    const url = new URL(idp.last.adminUrl ?? '', idp.origin)
    expect(url.searchParams.get('username')).toBe('a b&c+d%e=é')
    expect([...url.searchParams.keys()]).toEqual(['exact', 'first', 'max', 'username'])
  })

  it('find by username — an empty username is sent as username= (not dropped into an unfiltered list)', async () => {
    idp.admin = { status: 200, head: '[]' }
    expect(await admin.users.findByUsername('')).toBeNull()
    expect(idp.last.adminUrl).toBe('/admin/realms/r/users/?exact=true&first=0&max=2&username=')
  })

  it('find by username — a JS caller passing undefined or null sends username= too', async () => {
    idp.admin = { status: 200, head: '[]' }
    for (const missing of [undefined, null]) {
      expect(await admin.users.findByUsername(missing as unknown as string)).toBeNull()
      expect(idp.last.adminUrl).toBe('/admin/realms/r/users/?exact=true&first=0&max=2&username=')
    }
  })

  it('find by username — absent: 0 results → null', async () => {
    idp.admin = { status: 200, head: '[]' }
    expect(await admin.users.findByUsername('alice')).toBeNull()
  })

  it('find by username — one result → that user', async () => {
    idp.admin = { status: 200, head: JSON.stringify([ALICE]) }
    expect(await admin.users.findByUsername('alice')).toEqual(ALICE)
  })

  it('find by username — two results → KeycloakConflictError (never the first)', async () => {
    idp.admin = { status: 200, head: JSON.stringify([ALICE, { id: 'u-2', username: 'alice' }]) }
    const e = await failure(() => admin.users.findByUsername('alice'))
    expect(e).toBeInstanceOf(KeycloakConflictError)
    expect((e as KeycloakConflictError).status).toBe(409)
    // 메시지는 찾은 이름을 인용하지 않는다.
    expect((e as Error).message.includes('alice')).toBe(false)
  })

  it('find by username — same error boundary as search (status → class, non-array body → transport)', async () => {
    idp.admin = { status: 403, head: JSON.stringify({ error: 'forbidden' }) }
    expect(await failure(() => admin.users.findByUsername('alice'))).toBeInstanceOf(
      KeycloakForbiddenError,
    )
    idp.admin = { status: 500, head: JSON.stringify({ errorMessage: 'boom' }) }
    const e = await failure(() => admin.users.findByUsername('alice'))
    expect(e).toBeInstanceOf(KeycloakAdminError)
    expect((e as Error).message).toBe('HTTP 500: boom')
    idp.admin = { status: 200, head: JSON.stringify(ALICE) }
    expect(await failure(() => admin.users.findByUsername('alice'))).toBeInstanceOf(
      KeycloakTransportError,
    )
  })
})
