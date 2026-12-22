/**
 * A caller's `AbortSignal` cancels the auth lane's request (registry `audit-1218-extensibility` — node `AbortSignal`).
 * Before this the five network methods of `AuthClient` took no signal: the only cutoff was `readTimeoutMs`, so a caller
 * that gave up (a closed HTTP request, a shutdown) still held the connection until the IdP answered or the timeout hit.
 *
 * The contract, as in .NET (`OperationCanceledException` is not wrapped) and Go (`errors.Is(err, context.Canceled)`):
 * a call whose signal aborts rejects with **the signal's own `reason`** — not a `KeycloakTransportError`, so a caller
 * can tell its own cancellation from a network failure. A signal already aborted sends nothing. The SDK's own deadline
 * is unchanged and still ends in `KeycloakTransportError`.
 *
 * A loopback server stalls (no head) or answers a token; it counts requests and the connections that closed early.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { KeycloakClient, KeycloakTransportError } from '../../src/index.js'

let stall = true
let requests = 0
let closedEarly = 0
let server: Server
let origin = ''
const held: Array<() => void> = []
const arrived: Array<() => void> = []

beforeAll(async () => {
  server = createServer((req, res) => {
    requests += 1
    req.on('end', () => {
      for (const wake of arrived.splice(0)) wake()
      if (stall) {
        res.on('close', () => {
          if (!res.writableEnded) closedEarly += 1
        })
        held.push(() => res.destroy())
        return
      }
      if (req.url?.endsWith('/logout')) {
        res.statusCode = 204
        res.end()
        return
      }
      res.setHeader('content-type', 'application/json')
      res.end(
        JSON.stringify(
          req.url?.endsWith('/introspect')
            ? { active: true }
            : { access_token: 'a', token_type: 'Bearer', expires_in: 60 },
        ),
      )
    })
    req.resume()
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
})

afterAll(async () => {
  for (const release of held.splice(0)) release()
  await new Promise<void>((resolve) => server.close(() => resolve()))
})

beforeEach(() => {
  for (const release of held.splice(0)) release()
  requests = 0
  closedEarly = 0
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

/** Resolves once the server has read a whole request. */
function requestArrived(): Promise<void> {
  return new Promise((resolve) => arrived.push(resolve))
}

const LANES: Array<[string, (kc: KeycloakClient, signal: AbortSignal) => Promise<unknown>]> = [
  ['client credentials', (kc, signal) => kc.auth.clientCredentialsToken({ signal })],
  [
    'authorization code',
    (kc, signal) =>
      kc.auth.exchangeCode('code', 'https://app.example/cb', 'verifier', undefined, { signal }),
  ],
  ['refresh', (kc, signal) => kc.auth.refresh('r', { signal })],
  ['introspection', (kc, signal) => kc.auth.introspect('t', { signal })],
  ['logout', (kc, signal) => kc.auth.logout('r', { signal })],
]

describe.each(LANES)('auth caller signal — %s', (_name, run) => {
  it('an already aborted signal sends nothing and rejects with its reason', async () => {
    stall = false
    const kc = client()
    const reason = new Error('caller gave up')
    try {
      await expect(run(kc, AbortSignal.abort(reason))).rejects.toBe(reason)
      expect(requests).toBe(0)
    } finally {
      await kc.close()
    }
  })

  it('an abort in flight closes the request and rejects with the reason', async () => {
    stall = true
    const kc = client()
    const controller = new AbortController()
    const reason = new Error('shutdown')
    try {
      const arrival = requestArrived()
      const call = run(kc, controller.signal)
      call.catch(() => undefined)
      await arrival
      const started = performance.now()
      controller.abort(reason)
      await expect(call).rejects.toBe(reason)
      expect(performance.now() - started).toBeLessThan(2_000)
      await expect.poll(() => closedEarly).toBe(1)
    } finally {
      await kc.close()
    }
  })

  it("the SDK's own deadline is still a KeycloakTransportError under a live signal", async () => {
    stall = true
    const kc = client(300)
    try {
      const error = await run(kc, new AbortController().signal).then(
        () => undefined,
        (e: unknown) => e,
      )
      expect(error).toBeInstanceOf(KeycloakTransportError)
    } finally {
      await kc.close()
    }
  })

  it('a live signal that never aborts leaves the call as it was', async () => {
    stall = false
    const kc = client()
    try {
      await expect(run(kc, new AbortController().signal)).resolves.not.toBeInstanceOf(Error)
      expect(requests).toBe(1)
    } finally {
      await kc.close()
    }
  })
})

describe('auth caller signal — scope', () => {
  it("one call's abort does not cancel a concurrent call on the same client", async () => {
    stall = true
    const kc = client()
    const controller = new AbortController()
    try {
      const first = requestArrived()
      const cancelled = kc.auth.clientCredentialsToken({ signal: controller.signal })
      cancelled.catch(() => undefined)
      await first
      const second = requestArrived()
      const other = kc.auth.clientCredentialsToken()
      await second
      controller.abort()
      await expect(cancelled).rejects.toMatchObject({ name: 'AbortError' })
      const settled = await Promise.race([
        other.then(
          () => 'settled',
          () => 'settled',
        ),
        new Promise((resolve) => setTimeout(() => resolve('pending'), 200)),
      ])
      expect(settled).toBe('pending')
      // the other request is still open — the server drops it, which the SDK reports as a transport failure
      for (const release of held.splice(0)) release()
      await expect(other).rejects.toBeInstanceOf(KeycloakTransportError)
      await expect.poll(() => closedEarly).toBe(2)
    } finally {
      await kc.close()
    }
  })
})
