/**
 * `admin.withOptions({ realm })` administers another realm (registry `audit-1218-extensibility`): every method of the four
 * realm-bound resources goes to that realm's path with the client's own token, granted once in the configured realm.
 * `realms` stays the realm collection. The name passes the rule `realm` of the configuration passes, before any request.
 */
import { inspect } from 'node:util'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import {
  type AdminClient,
  defineConfig,
  KeycloakAdminError,
  KeycloakClient,
  KeycloakConfigError,
  KeycloakTransportError,
} from '../../src/index.js'
import { ALL, LIST } from './admin-calls.js'

const OTHER = 'my realm/é'
const OWN_BASE = '/admin/realms/r/'
const OTHER_BASE = '/admin/realms/my%20realm%2F%C3%A9/'
const TOKEN = '/realms/r/protocol/openid-connect/token'

let grants: string[] = []
let sent: Array<{ method: string; url: string; auth: string | undefined }> = []
let rejected = new Set<string>()
let location: string | undefined
let gate = 0
let waiting: Array<() => void> = []
let server: Server
let origin = ''
let kc: KeycloakClient

beforeAll(async () => {
  server = createServer((req, res) => {
    req.on('end', () => {
      const url = req.url ?? ''
      res.setHeader('content-type', 'application/json')
      if (url.endsWith('/token')) {
        grants.push(url)
        const token = `tok-${String(grants.length)}`
        res.end(JSON.stringify({ access_token: token, token_type: 'Bearer', expires_in: 600 }))
        return
      }
      const auth = req.headers.authorization
      sent.push({ method: req.method ?? '', url, auth })
      const answer = (): void => {
        if (rejected.has(auth ?? '')) res.writeHead(401).end('{"error":"no"}')
        else {
          if (req.method === 'POST')
            res.setHeader('location', location ?? `${origin}${url.replace(/\/$/, '')}/new-1`)
          res.end(LIST.test(url.split('?')[0] ?? '') ? '[]' : '{}')
        }
      }
      if (gate === 0) return answer()
      // `gate` 만큼 모일 때까지 답하지 않는다 — 겹쳐 있는 요청이다.
      waiting.push(answer)
      if (waiting.length === gate) for (const release of waiting.splice(0)) release()
    })
    req.resume()
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${String((server.address() as AddressInfo).port)}`
})

afterAll(async () => {
  await new Promise<void>((resolve) => server.close(() => resolve()))
})

beforeEach(() => {
  grants = []
  sent = []
  rejected = new Set()
  location = undefined
  gate = 0
  waiting = []
  kc = KeycloakClient.create({ serverUrl: origin, realm: 'r', clientId: 'c', clientSecret: 's3' })
})

afterEach(async () => {
  await kc.close()
})

async function failure(p: Promise<unknown>): Promise<unknown> {
  return p.then(
    () => new Error('the call succeeded'),
    (e: unknown) => e,
  )
}

const REALM_BOUND = ALL.filter(([name]) => !name.startsWith('realms.'))

describe('admin other realm — every method of the realm-bound resources', () => {
  it('the table has the four resources', () => {
    const resources = new Set(REALM_BOUND.map(([name]) => name.split('.')[0]))
    expect([...resources].sort()).toEqual(['clients', 'groups', 'roles', 'users'])
  })

  it.each(REALM_BOUND)('%s: only the path realm changes', async (_n, run) => {
    const a = await kc.admin()
    const own = await run(a)
    expect(await run(a.withOptions({ realm: OTHER }))).toEqual(own)
    expect(await run(a)).toEqual(own) // the client's own calls stay on the configured realm
    const [first, second, third] = sent
    expect(first?.url.startsWith(OWN_BASE)).toBe(true)
    expect(second).toEqual({ ...first, url: first?.url.replace(OWN_BASE, OTHER_BASE) })
    expect(third).toEqual(first)
    expect(sent.map((s) => s.auth)).toEqual(Array(3).fill('Bearer tok-1'))
    expect(grants).toEqual([TOKEN])
  })

  it.each(ALL.filter(([name]) => name.startsWith('realms.')))(
    '%s: the realm collection is not bound to the realm',
    async (_n, run) => {
      const a = await kc.admin()
      await run(a)
      await run(a.withOptions({ realm: OTHER }))
      expect(sent[1]).toEqual(sent[0])
    },
  )
})

describe('admin other realm — the name', () => {
  const configError = (realm: unknown): KeycloakConfigError => {
    try {
      defineConfig({ serverUrl: origin, realm: realm as string, clientId: 'c' })
    } catch (e) {
      return e as KeycloakConfigError
    }
    throw new Error('the configuration accepted it')
  }

  it.each([[null], [''], ['  '], ['.'], ['..'], ['a' + String.fromCharCode(0xd800)], [7]])(
    '%j is refused as the configuration refuses it, before any request',
    async (realm) => {
      const expected = configError(realm)
      const a = await kc.admin()
      const act = (): unknown => a.withOptions({ realm: realm as unknown as string })
      expect(act).toThrow(KeycloakConfigError)
      expect(act).toThrow(expected.message)
      expect(sent).toEqual([])
    },
  )

  it('undefined is the configured realm', async () => {
    const a = await kc.admin()
    await a.withOptions({ realm: undefined }).users.get('u1')
    expect(sent.map((s) => s.url.startsWith(OWN_BASE))).toEqual([true])
  })
})

describe('admin other realm — sharing', () => {
  const get = (a: Pick<AdminClient, 'users'>, id: string): Promise<unknown> => a.users.get(id)

  it('two realms and the client at the same time do not mix', async () => {
    const a = await kc.admin()
    gate = 3
    const one = a.withOptions({ realm: 'one' })
    const two = a.withOptions({ realm: 'two' })
    for (const i of ['1', '2']) {
      await Promise.all([get(a, `own${i}`), get(one, `one${i}`), get(two, `two${i}`)])
    }
    const expected = ['1', '2'].flatMap((i) =>
      Object.entries({ own: 'r', one: 'one', two: 'two' }).map(
        ([tag, realm]) => `/admin/realms/${realm}/users/${tag}${i}`,
      ),
    )
    expect(sent.map((s) => s.url).sort()).toEqual(expected.sort())
    expect(grants).toEqual([TOKEN])
  })

  it('a 401 through the view drops the shared token — the next own call grants in the configured realm', async () => {
    const a = await kc.admin()
    rejected = new Set(['Bearer tok-1'])
    const error = await failure(get(a.withOptions({ realm: OTHER }), 'u1'))
    expect(error).toBeInstanceOf(KeycloakAdminError)
    expect((error as KeycloakAdminError).status).toBe(401)
    await get(a, 'u1')
    expect(sent.map((s) => s.auth)).toEqual(['Bearer tok-1', 'Bearer tok-2'])
    expect(grants).toEqual([TOKEN, TOKEN])
  })

  it('realm and signal work together', async () => {
    const a = await kc.admin()
    const live = new AbortController()
    await get(a.withOptions({ realm: OTHER, signal: live.signal }), 'u1')
    expect(sent.map((s) => s.url)).toEqual([`${OTHER_BASE}users/u1`])
    const reason = new Error('caller gave up')
    const view = a.withOptions({ realm: OTHER, signal: AbortSignal.abort(reason) })
    expect(await failure(get(view, 'u1'))).toBe(reason)
    expect(sent).toHaveLength(1)
  })

  it("a created id is read against the view's own collection", async () => {
    const view = (await kc.admin()).withOptions({ realm: OTHER })
    expect(await view.users.create({ username: 'u' })).toBe('new-1')
    location = `${OTHER_BASE}groups/g1`
    const error = await failure(view.users.create({ username: 'u' }))
    expect(error).toBeInstanceOf(KeycloakAdminError)
    expect((error as Error).message).toMatch(/^resourceId is not found/)
  })

  it('closing the client ends the view; the view prints no token or secret', async () => {
    const a = await kc.admin()
    const view = a.withOptions({ realm: OTHER })
    await get(view, 'u1')
    for (const text of [inspect(view, { depth: 10, showHidden: true }), JSON.stringify(view)]) {
      expect(text).not.toMatch(/tok-1|s3/)
    }
    await kc.close()
    expect(await failure(get(view, 'u1'))).toBeInstanceOf(KeycloakTransportError)
  })
})
