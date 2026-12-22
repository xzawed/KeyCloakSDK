/**
 * A caller's `AbortSignal` cancels admin facade calls (registry `audit-1218-extensibility`): `admin.withOptions({ signal })`
 * gives the same five resources, and every call made through them carries the signal. Before this only the auth lane took
 * one, so a caller that gave up on an admin call held its connection until the server answered or `readTimeoutMs` hit.
 *
 * The contract is the auth lane's (`auth-caller-signal.test.ts`): the call rejects with the signal's own `reason`, not a
 * `KeycloakTransportError`; an already aborted signal sends nothing — no token grant either; the SDK's own deadline is
 * unchanged. The token grant behind a call is shared, so an abort ends only that caller's wait for it.
 *
 * A loopback server holds the token endpoint or the admin answer (before the head, or after the head and one body byte).
 */
import { getEventListeners } from 'node:events'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import {
  type AdminClient,
  type AdminResources,
  KeycloakAdminError,
  KeycloakClient,
  KeycloakTransportError,
} from '../../src/index.js'

type Mode = 'answer' | 'stall' | 'headThenStall'
let admin: Mode = 'answer'
let status = 200
let stallToken = false
let tokenRequests = 0
let adminRequests = 0
let closedEarly = 0
let server: Server
let origin = ''
let kc: KeycloakClient
const held: Array<() => void> = []
const arrived: Array<() => void> = []

const LIST =
  /\/(users|groups|roles|members|realm|clients|credentials|sessions|c1)\/?$|\/admin\/realms\/$/

beforeAll(async () => {
  server = createServer((req, res) => {
    const hold = (release: () => void): void => {
      res.on('close', () => {
        if (!res.writableEnded) closedEarly += 1
      })
      held.push(release)
    }
    req.on('end', () => {
      const token = req.url?.endsWith('/token') === true
      if (token) tokenRequests += 1
      else adminRequests += 1
      for (const wake of arrived.splice(0)) wake()
      if (token) {
        const answer = (): void => {
          res.setHeader('content-type', 'application/json')
          res.end(JSON.stringify({ access_token: 'a', token_type: 'Bearer', expires_in: 600 }))
        }
        if (stallToken) hold(answer)
        else answer()
        return
      }
      if (admin === 'stall') {
        hold(() => res.destroy())
        return
      }
      const headers: Record<string, string> = { 'content-type': 'application/json' }
      if (req.method === 'POST') headers['location'] = `${origin}${req.url?.replace(/\/$/, '')}/new`
      res.writeHead(status, headers)
      if (admin === 'headThenStall') {
        res.write('{')
        hold(() => res.destroy())
        return
      }
      const list = LIST.test((req.url ?? '').split('?')[0] ?? '')
      res.end(status >= 400 ? '{"error":"no"}' : list ? '[]' : '{}')
    })
    req.resume()
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
})

afterAll(async () => {
  await new Promise<void>((resolve) => server.close(() => resolve()))
})

beforeEach(() => {
  admin = 'answer'
  status = 200
  stallToken = false
  kc = client()
})

afterEach(async () => {
  for (const release of held.splice(0)) release()
  await kc.close()
})

function client(readTimeoutMs = 10_000): KeycloakClient {
  return KeycloakClient.create({
    serverUrl: origin,
    realm: 'r',
    clientId: 'c',
    clientSecret: 's',
    readTimeoutMs,
  })
}

/** The admin client, its first token granted — the counters start after it. */
async function ready(): Promise<AdminClient> {
  const a = await kc.admin()
  tokenRequests = 0
  adminRequests = 0
  closedEarly = 0
  return a
}

function requestArrived(): Promise<void> {
  return new Promise((resolve) => arrived.push(resolve))
}

function rejection(p: Promise<unknown>): Promise<unknown> {
  return p.then(
    () => new Error('the call succeeded'),
    (e: unknown) => e,
  )
}

async function state(p: Promise<unknown>): Promise<string> {
  const settled = p.then(
    () => 'settled',
    () => 'settled',
  )
  return Promise.race([
    settled,
    new Promise<string>((resolve) => setTimeout(() => resolve('pending'), 200)),
  ])
}

const ROLE = [{ id: 'i', name: 'n' }]

/** One argument list per public resource method — {@link covered} fails when a new method is not listed. */
const CALLS: {
  [R in keyof AdminResources]: Record<string, (a: AdminResources) => Promise<unknown>>
} = {
  users: {
    create: (a) => a.users.create({ username: 'u' }),
    get: (a) => a.users.get('u1'),
    search: (a) => a.users.search('u'),
    findByUsername: (a) => a.users.findByUsername('u'),
    update: (a) => a.users.update('u1', {}),
    delete: (a) => a.users.delete('u1'),
    realmRoles: (a) => a.users.realmRoles('u1'),
    addRealmRoles: (a) => a.users.addRealmRoles('u1', ROLE),
    removeRealmRoles: (a) => a.users.removeRealmRoles('u1', ROLE),
    clientRoles: (a) => a.users.clientRoles('u1', 'c1'),
    addClientRoles: (a) => a.users.addClientRoles('u1', 'c1', ROLE),
    removeClientRoles: (a) => a.users.removeClientRoles('u1', 'c1', ROLE),
    groups: (a) => a.users.groups('u1'),
    joinGroup: (a) => a.users.joinGroup('u1', 'g1'),
    leaveGroup: (a) => a.users.leaveGroup('u1', 'g1'),
    resetPassword: (a) => a.users.resetPassword('u1', 'p', false),
    credentials: (a) => a.users.credentials('u1'),
    deleteCredential: (a) => a.users.deleteCredential('u1', 'x1'),
    sessions: (a) => a.users.sessions('u1'),
    logout: (a) => a.users.logout('u1'),
  },
  clients: {
    create: (a) => a.clients.create({ clientId: 'c' }),
    get: (a) => a.clients.get('x1'),
    findByClientId: (a) => a.clients.findByClientId('c'),
    update: (a) => a.clients.update('x1', {}),
    delete: (a) => a.clients.delete('x1'),
    roles: (a) => a.clients.roles('x1'),
    getRole: (a) => a.clients.getRole('x1', 'n'),
    createRole: (a) => a.clients.createRole('x1', { name: 'n' }),
    updateRole: (a) => a.clients.updateRole('x1', 'n', {}),
    deleteRole: (a) => a.clients.deleteRole('x1', 'n'),
    getSecret: (a) => a.clients.getSecret('x1'),
    regenerateSecret: (a) => a.clients.regenerateSecret('x1'),
  },
  realms: {
    create: (a) => a.realms.create({ realm: 'n' }),
    get: (a) => a.realms.get('n'),
    list: (a) => a.realms.list(),
    update: (a) => a.realms.update('n', {}),
    delete: (a) => a.realms.delete('n'),
  },
  roles: {
    create: (a) => a.roles.create({ name: 'n' }),
    get: (a) => a.roles.get('n'),
    list: (a) => a.roles.list(),
    update: (a) => a.roles.update('n', {}),
    delete: (a) => a.roles.delete('n'),
  },
  groups: {
    create: (a) => a.groups.create({ name: 'n' }),
    get: (a) => a.groups.get('g1'),
    list: (a) => a.groups.list(),
    update: (a) => a.groups.update('g1', {}),
    delete: (a) => a.groups.delete('g1'),
    members: (a) => a.groups.members('g1'),
  },
}

const ALL = Object.entries(CALLS).flatMap(([resource, methods]) =>
  Object.entries(methods).map(([method, run]) => [`${resource}.${method}`, run] as const),
)

describe('admin caller signal — every resource method', () => {
  it('the list below names every public method of the five resources', async () => {
    const a = await ready()
    for (const [resource, methods] of Object.entries(CALLS)) {
      const proto = Object.getPrototypeOf(a[resource as keyof AdminResources]) as object
      const covered = Object.getOwnPropertyNames(proto).filter((n) => n !== 'constructor')
      expect(Object.keys(methods).sort(), resource).toEqual(covered.sort())
    }
  })

  it.each(ALL)(
    '%s: an aborted signal sends nothing and rejects with its reason',
    async (_n, run) => {
      const a = await ready()
      const reason = new Error('caller gave up')
      expect(await rejection(run(a.withOptions({ signal: AbortSignal.abort(reason) })))).toBe(
        reason,
      )
      expect([tokenRequests, adminRequests]).toEqual([0, 0])
    },
  )

  it.each(ALL)(
    '%s: an abort in flight closes the request, rejects with the reason',
    async (_n, run) => {
      const a = await ready()
      admin = 'stall'
      const controller = new AbortController()
      const reason = new Error('shutdown')
      const arrival = requestArrived()
      const call = rejection(run(a.withOptions({ signal: controller.signal })))
      await arrival
      controller.abort(reason)
      expect(await call).toBe(reason)
      expect(Object.hasOwn(reason, 'cause')).toBe(false)
      await expect.poll(() => closedEarly).toBe(1)
    },
  )

  it.each(ALL)('%s: a live signal leaves the call as it was', async (_n, run) => {
    const a = await ready()
    const { signal } = new AbortController()
    const plain = await run(a)
    expect(await run(a.withOptions({ signal }))).toEqual(plain)
    expect(adminRequests).toBe(2)
    expect(getEventListeners(signal, 'abort')).toHaveLength(0)
  })
})

describe('admin caller signal — what the reason replaces', () => {
  it.each([
    ['a 2xx body', 200],
    ['an error body', 500],
    ['a 404 body', 404],
  ])('an abort while %s is read rejects with the reason', async (_n, code) => {
    const a = await ready()
    admin = 'headThenStall'
    status = code
    const controller = new AbortController()
    const reason = new Error('shutdown')
    const arrival = requestArrived()
    const call = rejection(a.withOptions({ signal: controller.signal }).users.get('u1'))
    await arrival
    await new Promise((resolve) => setTimeout(resolve, 100)) // the head is in; the read waits on the body
    controller.abort(reason)
    expect(await call).toBe(reason)
    await expect.poll(() => closedEarly).toBe(1)
  })

  it('a write whose 2xx head arrived has succeeded — a later abort changes nothing', async () => {
    const a = await ready()
    admin = 'headThenStall'
    const controller = new AbortController()
    await a.withOptions({ signal: controller.signal }).users.update('u1', {})
    controller.abort()
    expect(adminRequests).toBe(1)
  })

  it("the SDK's own deadline is still a KeycloakTransportError, also when the caller aborts after it", async () => {
    kc = client(300)
    const a = await ready()
    admin = 'stall'
    const controller = new AbortController()
    const call = rejection(a.withOptions({ signal: controller.signal }).users.get('u1'))
    const error = await call
    controller.abort()
    expect(error).toBeInstanceOf(KeycloakTransportError)
  })

  it('an HTTP error under a live signal keeps its class and status', async () => {
    const a = await ready()
    status = 500
    const { signal } = new AbortController()
    const error = await rejection(a.withOptions({ signal }).users.get('u1'))
    expect(error).toBeInstanceOf(KeycloakAdminError)
    expect((error as KeycloakAdminError).status).toBe(500)
  })

  it.each([
    ['no reason (AbortError)', undefined, 'AbortError'],
    ['AbortSignal.timeout', 50, 'TimeoutError'],
  ])('%s: the DOMException itself comes back', async (_n, ms, name) => {
    const a = await ready()
    admin = 'stall'
    const controller = new AbortController()
    const signal = ms === undefined ? controller.signal : AbortSignal.timeout(ms)
    const arrival = requestArrived()
    const call = rejection(a.withOptions({ signal }).users.get('u1'))
    await arrival
    controller.abort()
    const error = await call
    expect(error).toBe(signal.reason)
    expect(error).toMatchObject({ name })
  })
})

describe('admin caller signal — scope', () => {
  it('an aborted signal starts no token grant when no token is cached', async () => {
    const a = await ready()
    status = 401 // drops the cached token
    await rejection(a.users.get('u1'))
    status = 200
    tokenRequests = 0
    adminRequests = 0
    const signal = AbortSignal.abort()
    expect(await rejection(a.withOptions({ signal }).users.get('u1'))).toBe(signal.reason)
    await new Promise((resolve) => setTimeout(resolve, 100)) // a grant sent anyway would arrive by now
    expect([tokenRequests, adminRequests]).toEqual([0, 0])
    await a.users.get('u1') // control: this call does grant
    expect([tokenRequests, adminRequests]).toEqual([1, 1])
  })

  it("an abort during the shared token grant ends that caller's wait only", async () => {
    const a = await ready()
    status = 401 // drops the cached token
    await rejection(a.users.get('u1'))
    status = 200
    stallToken = true
    adminRequests = 0
    tokenRequests = 0
    const controller = new AbortController()
    const reason = new Error('shutdown')
    const arrival = requestArrived()
    const cancelled = rejection(a.withOptions({ signal: controller.signal }).users.get('u1'))
    const other = a.users.get('u1')
    await arrival
    controller.abort(reason)
    expect(await cancelled).toBe(reason)
    expect(await state(other)).toBe('pending')
    expect(closedEarly).toBe(0)
    for (const release of held.splice(0)) release()
    await expect(other).resolves.toEqual({})
    expect([tokenRequests, adminRequests]).toEqual([1, 1])
    expect(getEventListeners(controller.signal, 'abort')).toHaveLength(0)
  })

  it('a grant that fails after its caller left is no unhandled rejection', async () => {
    const a = await ready()
    status = 401
    await rejection(a.users.get('u1'))
    stallToken = true
    const controller = new AbortController()
    const arrival = requestArrived()
    const cancelled = rejection(a.withOptions({ signal: controller.signal }).users.get('u1'))
    await arrival
    controller.abort()
    await cancelled
    const unhandled: unknown[] = []
    const record = (e: unknown): void => void unhandled.push(e)
    process.on('unhandledRejection', record)
    try {
      held.splice(0)
      server.closeAllConnections() // the grant fails now
      await new Promise((resolve) => setTimeout(resolve, 200))
      expect(unhandled).toEqual([])
    } finally {
      process.off('unhandledRejection', record)
    }
  })

  it("one view's abort does not reach the client, another view or a concurrent call", async () => {
    const a = await ready()
    admin = 'stall'
    const controller = new AbortController()
    const first = requestArrived()
    const cancelled = rejection(a.withOptions({ signal: controller.signal }).users.get('u1'))
    await first
    const second = requestArrived()
    const other = rejection(a.withOptions({ signal: new AbortController().signal }).users.get('u1'))
    await second
    controller.abort()
    await cancelled
    expect(await state(other)).toBe('pending')
    for (const release of held.splice(0)) release()
    expect(await other).toBeInstanceOf(KeycloakTransportError)
    admin = 'answer'
    await expect(a.users.get('u1')).resolves.toEqual({})
  })

  it('without a signal the view is the client itself', async () => {
    const a = await ready()
    await expect(a.withOptions({}).users.get('u1')).resolves.toEqual({})
  })
})
