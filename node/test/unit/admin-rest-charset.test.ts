/**
 * An admin facade read's 2xx body is used only when it is UTF-8 JSON text — whatever `charset` its Content-Type names,
 * and never by guessing an encoding from the bytes (registry `node-admin-non-json-2xx-string`, the node twin of
 * `ruby-admin-rest-charset`; reference: python `tests/unit/test_admin_rest_charset.py`).
 *
 * RFC 8259 §8.1: JSON exchanged between systems that are not part of a closed ecosystem MUST be UTF-8; §11: no `charset`
 * parameter is defined for `application/json` — adding one has no effect on compliant recipients.
 *
 * Node had no error for a 2xx body that is not JSON. `src/admin/http.ts` read it with `parse(await res.text())` — a copy
 * of admin-client's `parseResponse`, which returns the text itself when `JSON.parse` fails — and `res.text()` drops a
 * leading BOM and turns bytes that are not UTF-8 into U+FFFD. Measured on main 91e6f67a, the three surfaces alike: every
 * USED cell already returned the value (`res.text()` decodes UTF-8 whatever the charset — `é` stayed U+00E9); of the
 * REFUSED cells, UTF-16LE · UTF-16BE text (with or without a matching charset), `not json`, an empty body (`""`) and a raw
 * 0x00 inside a string value came back as a string typed as the representation, a leading BOM was used (the BOM dropped),
 * and bytes that are not UTF-8 were used with U+FFFD — in a member the representation declares and in one it does not.
 *
 * The rule: such a body is `KeycloakTransportError('admin response is not UTF-8 JSON')` with no `cause` (`JSON.parse`'s
 * `SyntaxError` quotes the body). An empty 2xx body is not JSON text either. `raw()` (admin-client) and error bodies
 * (status ≥ 300) are other rules and keep their behaviour. Every cell also checks that exactly one admin request went out —
 * an error raised without one is no verdict on the response.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { AdminClient } from '../../src/admin/index.js'
import { defineConfig } from '../../src/config.js'
import { KeycloakTransportError } from '../../src/errors.js'

const JSON_TYPE = 'application/json'
/** U+00E9 — the letter a charset-following decoder changes (`Ã©` in latin-1); built from a number, no escape involved. */
const E_ACUTE = String.fromCharCode(0xe9)
/** The UTF-8 byte order mark. */
const BOM = Buffer.from([0xef, 0xbb, 0xbf])
/** 0xC3 opens a two-byte UTF-8 sequence that 0x28 cannot end. */
const BAD = Buffer.from([0xc3, 0x28])
const NUL = Buffer.from([0x00])
const MESSAGE = 'admin response is not UTF-8 JSON'

interface Surface {
  readonly call: (a: AdminClient) => Promise<unknown>
  /** The JSON text the call reads — its one `é` is in a member the representation declares. */
  readonly text: string
  /** The value the call returns for {@link text}. */
  readonly value: unknown
  /** The same shape with a member the representation does not declare — its one `é` is in that member. */
  readonly undeclared: string
}

/** A list, an object, and another resource's object. */
const SURFACES: Readonly<Record<string, Surface>> = {
  'users.search (a list)': {
    call: (a) => a.users.search(),
    text: `[{"id":"u1","username":"${E_ACUTE}"}]`,
    value: [{ id: 'u1', username: E_ACUTE }],
    undeclared: `[{"id":"u1","username":"u","kcsdkUndeclared":"${E_ACUTE}"}]`,
  },
  'users.get (an object)': {
    call: (a) => a.users.get('u1'),
    text: `{"id":"u1","username":"${E_ACUTE}"}`,
    value: { id: 'u1', username: E_ACUTE },
    undeclared: `{"id":"u1","username":"u","kcsdkUndeclared":"${E_ACUTE}"}`,
  },
  'groups.get (an object of another resource)': {
    call: (a) => a.groups.get('g1'),
    text: `{"id":"g1","name":"${E_ACUTE}"}`,
    value: { id: 'g1', name: E_ACUTE },
    undeclared: `{"id":"g1","name":"g","kcsdkUndeclared":"${E_ACUTE}"}`,
  },
}

const utf8 = (text: string): Buffer => Buffer.from(text, 'utf8')
const utf16le = (text: string): Buffer => Buffer.from(text, 'utf16le')
const utf16be = (text: string): Buffer => Buffer.from(text, 'utf16le').swap16()

/** The UTF-8 of `text` with the UTF-8 of its one `é` replaced by `bytes`. */
function replaceE(text: string, bytes: Buffer): Buffer {
  const body = utf8(text)
  const e = utf8(E_ACUTE)
  const at = body.indexOf(e)
  if (at < 0 || body.indexOf(e, at + 1) >= 0) throw new Error(`not exactly one é in ${text}`)
  return Buffer.concat([body.subarray(0, at), bytes, body.subarray(at + e.length)])
}

/** A cell — the Content-Type and the body built from the surface. */
type Cell = readonly [contentType: string, body: (s: Surface) => Buffer]

/** The value is returned — `é` read as U+00E9 in every cell, the iso-8859-1 one included. */
const USED_CELLS: Readonly<Record<string, Cell>> = {
  'n1 charset=utf-16 over UTF-8': [`${JSON_TYPE}; charset=utf-16`, (s) => utf8(s.text)],
  'n3 charset=utf-32 over UTF-8': [`${JSON_TYPE}; charset=utf-32`, (s) => utf8(s.text)],
  'charset=iso-8859-1 over UTF-8': [`${JSON_TYPE}; charset=iso-8859-1`, (s) => utf8(s.text)],
  'charset=utf-16le over UTF-8': [`${JSON_TYPE}; charset=utf-16le`, (s) => utf8(s.text)],
  'control: no charset, UTF-8': [JSON_TYPE, (s) => utf8(s.text)],
  'control: charset=utf-8': [`${JSON_TYPE}; charset=utf-8`, (s) => utf8(s.text)],
}

/** `KeycloakTransportError(MESSAGE)` with no cause. */
const REFUSED_CELLS: Readonly<Record<string, Cell>> = {
  'n2 charset=utf-16le over UTF-16LE': [`${JSON_TYPE}; charset=utf-16le`, (s) => utf16le(s.text)],
  'n4 no charset over UTF-16LE': [JSON_TYPE, (s) => utf16le(s.text)],
  'no charset over UTF-16BE': [JSON_TYPE, (s) => utf16be(s.text)],
  'charset=utf-16be over UTF-16BE': [`${JSON_TYPE}; charset=utf-16be`, (s) => utf16be(s.text)],
  'a leading UTF-8 BOM': [JSON_TYPE, (s) => Buffer.concat([BOM, utf8(s.text)])],
  'bytes that are not UTF-8': [JSON_TYPE, (s) => replaceE(s.text, BAD)],
  'bytes that are not UTF-8 in an undeclared member': [
    JSON_TYPE,
    (s) => replaceE(s.undeclared, BAD),
  ],
  'one 0x00 inside a string value': [
    JSON_TYPE,
    (s) => replaceE(s.text, Buffer.concat([utf8(E_ACUTE), NUL])),
  ],
  'an empty body': [JSON_TYPE, () => Buffer.alloc(0)],
  'control: not json': [JSON_TYPE, () => Buffer.from('not json')],
}

let server: Server
let admin: AdminClient
/** What every admin GET answers — status 200, this Content-Type and these bytes. */
let answer: { readonly contentType: string; readonly body: Buffer }
let adminRequests = 0

beforeAll(async () => {
  server = createServer((req, res) => {
    req.on('end', () => {
      if ((req.url ?? '').startsWith('/admin/')) adminRequests += 1
      // `res.end(buffer)` sends the bytes as they are — no charset conversion on the wire.
      res.writeHead(200, {
        'content-type': answer.contentType,
        'content-length': String(answer.body.length),
      })
      res.end(answer.body)
    })
    req.resume()
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
  admin = await AdminClient.create(
    defineConfig({ serverUrl: origin, realm: 'r', clientId: 'c', clientSecret: 's' }),
    { getAccessToken: () => Promise.resolve('AT') },
  )
})

afterAll(async () => {
  await new Promise<void>((resolve) => server.close(() => resolve()))
})

/** One cell — the admin requests that went out and what the call gave (a value, or the error's shape). */
async function attempt(s: Surface, [contentType, encode]: Cell): Promise<unknown> {
  answer = { contentType, body: encode(s) }
  adminRequests = 0
  const got = await s.call(admin).then(
    (value: unknown) => ({ value }),
    (e: unknown) =>
      e instanceof KeycloakTransportError
        ? {
            error: 'KeycloakTransportError',
            message: e.message,
            causeIsUndefined: e.cause === undefined,
          }
        : { error: e instanceof Error ? `${e.constructor.name}: ${e.message}` : String(e) },
  )
  return { requests: adminRequests, ...got }
}

describe('admin REST charset — a facade read uses a 2xx body only when it is UTF-8 JSON text', () => {
  for (const [surface, s] of Object.entries(SURFACES)) {
    describe(surface, () => {
      for (const [cell, c] of Object.entries(USED_CELLS)) {
        it(`used: ${cell}`, async () => {
          expect(await attempt(s, c)).toEqual({ requests: 1, value: s.value })
        })
      }
      for (const [cell, c] of Object.entries(REFUSED_CELLS)) {
        it(`refused: ${cell}`, async () => {
          expect(await attempt(s, c)).toEqual({
            requests: 1,
            error: 'KeycloakTransportError',
            message: MESSAGE,
            causeIsUndefined: true,
          })
        })
      }
    })
  }
})
