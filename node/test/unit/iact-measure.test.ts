/**
 * [측정 전용 · 병합 금지] iact — introspection and admin self-grant Content-Type cells against scripts/test/iact-idp.mjs
 * (IACT_URL). The shared IdP also answers discovery (openid-client needs it), so serverUrl is IACT_URL itself. Paths:
 * `KeycloakClient.auth.introspect` and `KeycloakClient.admin()` → `users.search(undefined, 0, 1)`. No assertions — one
 * line per (call, cell): IACT|node|<call>|<cell>|<outcome>.
 *
 * Run: cd node && IACT_URL=http://127.0.0.1:<port> npx vitest run test/unit/iact-measure.test.ts --silent=false
 */
import { describe, it } from 'vitest'
import { KeycloakClient } from '../../src/client.js'


const IACT_URL = process.env.IACT_URL
const INTRO = ['i0', 'i1', 'i2', 'i3', 'i4', 'i5', 'i6', 'i7', 'i8',
  's0', 's1', 's2', 's3', 's4', 's5', 's6', 's7', 's8', 's9', 'u1', 'u2', 'v1', 'v2', 'v3', 'x2',
  'z1', 'z2', 'z3', 'z4', 'f1', 'f2', 'f3', 'f4', 'f5', 'f6', 'f7', 'f8', 'f9', 'k1', 'k2', 'k3', 'k4', 'm1', 'm2', 'm3', 'm4', 'm5', 'm6', 'm7', 'm8', 'm9', 'k5', 'k6', 'm0']
const RCELLS = ['r0', 'r1', 'r2', 'r3', 'r4', 'r5', 'r6', 'r7', 'r8', 'r9', 't1', 't2', 'w1', 'w2', 'w3', 'x1',
  'y1', 'y2', 'y3', 'y4', 'e1', 'e2', 'e3', 'e4', 'e5', 'e6', 'e7', 'e8', 'e9', 'g1', 'g2', 'g3', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'd1', 'd2', 'd3', 'd4', 'd5', 'd6', 'n1', 'n2', 'n3', 'n4', 'd7', 'd8', 'd9', 'h7', 'h8', 'd0']
const ADMIN = ['a0', 'a1', 'a2', 'a3', 'a4', 'a5', 'a6', 'a7', 'a8', 'a9', 'b0', 'b1', 'b2', 'b3', ...RCELLS]

const client = (cell: string): KeycloakClient =>
  KeycloakClient.create(
    { serverUrl: IACT_URL as string, realm: `ia${cell}`, clientId: 'app', clientSecret: 's3cr3t-value' },
  )

const errLine = (e: unknown): string => {
  const err = e as Error & { oauthError?: string; status?: number }
  const extra = err.status !== undefined ? `|status=${err.status}` : ''
  return `${err.constructor.name}|code=${err.oauthError ?? ''}${extra}|msg=${String(err.message)}`
}

describe.skipIf(IACT_URL === undefined)('iact measure (node)', () => {
  it('prints one line per call x cell', async () => {
    const lines: string[] = []
    for (const cell of INTRO) {
      const kc = client(cell)
      let out: string
      try {
        const r = await kc.auth.introspect('tok-ia')
        out = `ok|active=${r.active}/sub=${String(r.claims?.sub)}/username=${String(r.username)}`
      } catch (e) {
        out = errLine(e)
      }
      await kc.close()
      lines.push(`IACT|node|auth.introspect|${cell}|${out}`)
    }
    for (const cell of ADMIN) {
      const kc = client(cell)
      let out: string
      let stage = 'admin()'
      try {
        const admin = await kc.admin()
        stage = 'users.search'
        const users = await admin.users.search(undefined, 0, 1)
        out = `ok|users=${users.length}`
      } catch (e) {
        out = errLine(e)
      }
      await kc.close()
      lines.push(`IACT|node|admin()+users.search[failed-at=${stage}]|${cell}|${out}`)
    }
    for (const cell of RCELLS) {
      const kc = client(cell)
      let out: string
      try {
        const ts = await kc.auth.clientCredentialsToken()
        out = `ok|access_token=${ts.accessToken}`
      } catch (e) {
        out = errLine(e)
      }
      await kc.close()
      lines.push(`IACT|node|auth.clientCredentials|${cell}|${out}`)
    }
    console.log(lines.join('\n'))
  }, 300_000)
})
