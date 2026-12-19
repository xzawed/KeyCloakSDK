/**
 * The auth lane gives up after exactly the configured `readTimeoutMs` — not rounded to whole seconds, no 1 s floor
 * (registry `timeout-rounded-to-seconds` — the node cell). Before the fix `#config()` set openid-client's
 * `Configuration.timeout` (seconds) to `Math.max(1, Math.round(readTimeoutMs / 1000))`, so 400 ms waited 1 s and
 * 1,400 ms waited 1 s, while the admin lane used the exact milliseconds.
 *
 * The plain fix `readTimeoutMs / 1000` is not one: openid-client 6.9.1 hands `timeout * 1000` to `AbortSignal.timeout`,
 * which on Node 22 throws `ERR_OUT_OF_RANGE` for a non-integer (measured 2026-12-19: `(1001 / 1000) * 1000` is
 * `1000.9999999999999`, and 48,318,375 of the integers 1..2^31-1 do not survive the round trip). So the controls
 * below configure 1,001 ms and 400.5 ms and expect a grant to succeed.
 *
 * A loopback server accepts each request and never answers; the public API calls each lane and times the
 * `KeycloakTransportError`.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { AdminClient } from '../../src/admin/index.js'
import { defineConfig, type KeycloakConfigInput } from '../../src/config.js'
import { KeycloakClient, KeycloakTransportError } from '../../src/index.js'
import { tokenEndpointFetch } from '../../src/token-response-cap.js'

/** Before the fix every lane failed at ~1,000 ms; the bound leaves slack for a slow CI machine. */
const SUB_SECOND_MS = 400
const SUB_SECOND_BOUND_MS = 900
/** Before the fix 1,400 ms was rounded down to 1 s. */
const OVER_A_SECOND_MS = 1400
const OVER_A_SECOND_FLOOR_MS = 1300

let stall = true
let server: Server
let origin = ''
const held: Array<() => void> = []

beforeAll(async () => {
  server = createServer((req, res) => {
    req.on('end', () => {
      if (stall) {
        held.push(() => res.destroy()) // no head at all — released at the end
        return
      }
      res.setHeader('content-type', 'application/json')
      res.end(JSON.stringify({ access_token: 'a', token_type: 'Bearer', expires_in: 60 }))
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

const LANES: Array<[string, (kc: KeycloakClient) => Promise<unknown>]> = [
  ['client credentials', (kc) => kc.auth.clientCredentialsToken()],
  ['refresh', (kc) => kc.auth.refresh('r')],
  ['introspection', (kc) => kc.auth.introspect('t')],
  ['logout', (kc) => kc.auth.logout('r')],
]

function client(readTimeoutMs: number): KeycloakClient {
  return KeycloakClient.create({
    serverUrl: origin,
    realm: 'r',
    clientId: 'c',
    clientSecret: 's',
    readTimeoutMs,
  })
}

async function timedFailure(
  run: (kc: KeycloakClient) => Promise<unknown>,
  readTimeoutMs: number,
): Promise<{ ms: number; error: unknown }> {
  stall = true
  const kc = client(readTimeoutMs)
  const started = performance.now()
  try {
    await run(kc)
    throw new Error('expected a failure')
  } catch (error) {
    return { ms: performance.now() - started, error }
  } finally {
    await kc.close()
  }
}

describe('auth lane read timeout', () => {
  it.each(LANES)('auth timeout sub-second — %s gives up at 400 ms', async (_lane, run) => {
    const { ms, error } = await timedFailure(run, SUB_SECOND_MS)
    expect(error).toBeInstanceOf(KeycloakTransportError)
    expect(ms).toBeGreaterThanOrEqual(SUB_SECOND_MS * 0.75)
    expect(ms).toBeLessThan(SUB_SECOND_BOUND_MS)
  })

  it('auth timeout not rounded down — 1,400 ms waits past 1,300 ms', async () => {
    const { ms, error } = await timedFailure(
      (kc) => kc.auth.clientCredentialsToken(),
      OVER_A_SECOND_MS,
    )
    expect(error).toBeInstanceOf(KeycloakTransportError)
    expect(ms).toBeGreaterThanOrEqual(OVER_A_SECOND_FLOOR_MS)
  })

  it.each([1001, 400.5])(
    'auth timeout not rounded — %s ms (no exact seconds) still grants',
    async (readTimeoutMs) => {
      stall = false
      const kc = client(readTimeoutMs)
      try {
        const tokens = await kc.auth.clientCredentialsToken()
        expect(tokens.accessToken).toBe('a')
      } finally {
        await kc.close()
      }
    },
  )

  it('fractional ms timeouts are rounded up to a whole millisecond in the config', () => {
    const c = defineConfig({
      serverUrl: origin,
      realm: 'r',
      clientId: 'c',
      readTimeoutMs: 400.5,
      connectTimeoutMs: 0.2,
    })
    expect([c.readTimeoutMs, c.connectTimeoutMs]).toEqual([401, 1])
  })

  // `AbortSignal.timeout` takes only an integer delay — before the config rounded up, 400.5 ms made logout and every
  // admin facade request fail with a RangeError at once instead of a timeout.
  it.each<[string, (input: KeycloakConfigInput) => Promise<unknown>]>([
    ['logout', (input) => KeycloakClient.create(input).auth.logout('r')],
    [
      'admin users.get',
      async (input) => {
        const provider = { getAccessToken: () => Promise.resolve('AT') }
        const admin = await AdminClient.create(defineConfig(input), provider)
        return admin.users.get('u1')
      },
    ],
  ])('fractional ms timeout — %s times out at 400.5 ms', async (_lane, run) => {
    stall = true
    const input: KeycloakConfigInput = {
      serverUrl: origin,
      realm: 'r',
      clientId: 'c',
      clientSecret: 's',
      readTimeoutMs: 400.5,
    }
    const started = performance.now()
    const error = await run(input).then(
      () => new Error('expected a failure'),
      (e: unknown) => e,
    )
    const ms = performance.now() - started
    expect(error).toBeInstanceOf(KeycloakTransportError)
    expect(String((error as Error).message)).not.toMatch(/out of range/)
    expect(ms).toBeGreaterThanOrEqual(SUB_SECOND_MS * 0.75)
    expect(ms).toBeLessThan(SUB_SECOND_BOUND_MS)
  })

  it('auth timeout sub-second — the deadline joins a signal the caller already passed', async () => {
    stall = false
    const caller = new AbortController()
    caller.abort(new Error('caller gave up'))
    await expect(
      tokenEndpointFetch(30_000)(`${origin}/realms/r/protocol/openid-connect/token`, {
        method: 'POST',
        signal: caller.signal,
      }),
    ).rejects.toThrow('caller gave up')
  })
})
