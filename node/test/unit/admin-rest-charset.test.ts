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
 *
 * Batch v adds the media type and the empty body: the body is used only when the Content-Type is `application/json` by the
 * token-response judge (`jsonMedia` — every line joined with ", ", a comma anywhere is not, the text before the first `;`
 * trimmed of SP · HTAB, ASCII case ignored; no header is not) and the body is not empty or whitespace only (RFC 8259 §2:
 * `JSON-text = ws value ws`). Measured on main f43ec4f5: every media-refused cell returned the value (`v-marker` read back);
 * the empty and whitespace-only bodies were already the error. Those cells compare with the `not json` control measured
 * first in the same test on the same surface — not with a second copy of its message. A 204 holds no content (RFC 9110
 * §15.3.5), so a facade read answered 204 is that same error, with or without a Content-Type.
 *
 * Batch w adds the top-level shape (registry admin-json-null-2xx-divergent): each of the ten facade reads uses a 2xx
 * `application/json` body only when its top-level JSON value is the read's shape — a list read's an array, a get's an
 * object. Any other top-level value (`null` included) is the `not json` error, compared with the control the same way.
 * Keycloak 26.6 answers all ten with that shape. A get answered 404 stays `KeycloakNotFoundError`.
 */
import { once } from 'node:events'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { brotliCompressSync, createGzip, deflateSync, gzipSync } from 'node:zlib'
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

/** The marker the batch v bodies carry in the member the representation binds — read back when used, quoted by no error. */
const MARKER = 'v-marker'

/** The surface's JSON text with `v-marker` where its one `é` is. */
const marked = (s: Surface): Buffer => utf8(s.text.replace(E_ACUTE, MARKER))

/** Perfect JSON under a media type that is not `application/json` by the judge — `null` sends no Content-Type at all. */
const MEDIA_REFUSED_CELLS: Readonly<Record<string, string | null>> = {
  'text/plain': 'text/plain',
  'text/plain; charset=utf-8': 'text/plain; charset=utf-8',
  'no Content-Type header': null,
  'application/problem+json': 'application/problem+json',
  'application/jsonx': 'application/jsonx',
  'application/json, text/plain (one line)': 'application/json, text/plain',
}

/** Media types the judge takes as `application/json` — the value is returned. */
const MEDIA_USED_CELLS: Readonly<Record<string, string>> = {
  'APPLICATION/JSON': 'APPLICATION/JSON',
  'application/json ;charset=utf-8': 'application/json ;charset=utf-8',
}

/** `application/json` bodies that are no JSON text. */
const EMPTY_CELLS: Readonly<Record<string, Buffer>> = {
  'a 0-byte body (Content-Length: 0)': Buffer.alloc(0),
  'a whitespace-only body': Buffer.from(' \t\r\n '),
}

/** A 204 cannot contain content (RFC 9110 §15.3.5), so it holds no JSON text — this Content-Type, `null` for none. */
const NO_CONTENT_CELLS: Readonly<Record<string, string | null>> = {
  '204 with Content-Type application/json': JSON_TYPE,
  '204 with no Content-Type': null,
}

/** The marker the batch w bodies carry — read back when used, quoted by no error. */
const W_MARKER = 'w-marker'

/** A facade read — the call, and whether it is a list read (a JSON array) or a get (a JSON object). */
interface Read {
  readonly call: (a: AdminClient) => Promise<unknown>
  readonly list: boolean
}

/** The ten facade reads — the get and the list read of users · clients · groups · roles · realms. */
const READS: Readonly<Record<string, Read>> = {
  'users.search': { call: (a) => a.users.search(), list: true },
  'users.get': { call: (a) => a.users.get('u1'), list: false },
  'clients.findByClientId': { call: (a) => a.clients.findByClientId('c1'), list: true },
  'clients.get': { call: (a) => a.clients.get('c1'), list: false },
  'groups.list': { call: (a) => a.groups.list(), list: true },
  'groups.get': { call: (a) => a.groups.get('g1'), list: false },
  'roles.list': { call: (a) => a.roles.list(), list: true },
  'roles.get': { call: (a) => a.roles.get('n1'), list: false },
  'realms.list': { call: (a) => a.realms.list(), list: true },
  'realms.get': { call: (a) => a.realms.get('rx'), list: false },
}

/** Top-level JSON values a list read refuses — none is an array. */
const LIST_REFUSED: Readonly<Record<string, string>> = {
  null: 'null',
  'an empty object': '{}',
  'an object holding the marker': `{"id":"${W_MARKER}"}`,
  'a string': `"${W_MARKER}"`,
  'a number': '0',
  true: 'true',
}

/** Top-level JSON values a list read uses — arrays. */
const LIST_USED: Readonly<Record<string, string>> = {
  'an empty array': '[]',
  'an array holding the marker': `[{"id":"${W_MARKER}"}]`,
}

/** Top-level JSON values a get refuses — none is an object. */
const GET_REFUSED: Readonly<Record<string, string>> = {
  null: 'null',
  'an empty array': '[]',
  'an array holding the marker': `[{"id":"${W_MARKER}"}]`,
  'a string': `"${W_MARKER}"`,
  'a number': '0',
  false: 'false',
}

/** Top-level JSON values a get uses — objects. */
const GET_USED: Readonly<Record<string, string>> = {
  'an empty object': '{}',
  'an object holding the marker': `{"id":"${W_MARKER}"}`,
}

let server: Server
let admin: AdminClient
/** What every admin GET answers — this status (200 when absent), Content-Type (`null`: no header) and these bytes. */
let answer: { readonly contentType: string | null; readonly body: Buffer; readonly status?: number }
let adminRequests = 0
/** The `Content-Encoding` every admin answer carries (none when `undefined`) — the gzip success body cells set it. */
let contentEncoding: string | undefined
/** Each admin request's `accept-encoding` header lines, as received — `[]` when it sent none. */
let acceptEncodings: string[][] = []

beforeAll(async () => {
  server = createServer((req, res) => {
    req.on('end', () => {
      if ((req.url ?? '').startsWith('/admin/')) {
        adminRequests += 1
        acceptEncodings.push(
          req.rawHeaders.filter(
            (_, i, all) => i % 2 === 1 && all[i - 1]?.toLowerCase() === 'accept-encoding',
          ),
        )
      }
      // `res.end(buffer)` sends the bytes as they are — no charset conversion on the wire. node:http adds no
      // Content-Type of its own, so `null` leaves the response without one. A 204 goes out with no Content-Length.
      const status = answer.status ?? 200
      res.writeHead(status, {
        ...(contentEncoding === undefined ? {} : { 'content-encoding': contentEncoding }),
        ...(answer.contentType === null ? {} : { 'content-type': answer.contentType }),
        ...(status === 204 ? {} : { 'content-length': String(answer.body.length) }),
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

/** One batch v cell — the admin requests that went out, and the value or the error (class · message · the cause chain). */
interface Outcome {
  readonly requests: number
  readonly value?: unknown
  readonly error?: { readonly name: string; readonly message: string; readonly causes: string[] }
}

async function outcome(
  s: Pick<Surface, 'call'>,
  contentType: string | null,
  body: Buffer,
  status = 200,
): Promise<Outcome> {
  answer = { contentType, body, status }
  adminRequests = 0
  try {
    const value = await s.call(admin)
    return { requests: adminRequests, value }
  } catch (e) {
    const causes: string[] = []
    for (let c: unknown = (e as Error).cause, i = 0; c !== undefined && i < 10; i += 1) {
      causes.push(c instanceof Error ? `${c.name}: ${c.message}` : String(c))
      c = c instanceof Error ? c.cause : undefined
    }
    const name = e instanceof Error ? e.constructor.name : typeof e
    const message = e instanceof Error ? e.message : String(e)
    return { requests: adminRequests, error: { name, message, causes } }
  }
}

/** The messages of the error and its cause chain that quote a body served here. */
function quotesBody(o: Outcome): string[] {
  const messages = o.error === undefined ? [] : [o.error.message, ...o.error.causes]
  return messages.filter((m) => [MARKER, W_MARKER, '"id"', 'u1', 'g1'].some((f) => m.includes(f)))
}

/**
 * The comparison rule (pinned): in the same test, on the same surface, the `not json` control is measured first; a refused
 * cell must give the same error class with the same message (and here the same cause chain — none) after one request.
 */
async function expectTheNotJsonError(
  s: Pick<Surface, 'call'>,
  contentType: string | null,
  body: Buffer,
  status = 200,
) {
  const control = await outcome(s, JSON_TYPE, Buffer.from('not json'))
  expect(control.error, 'the control: a 2xx body `not json` fails').toBeDefined()
  expect(control.requests).toBe(1)
  const got = await outcome(s, contentType, body, status)
  expect(got).toEqual(control)
  expect(quotesBody(got)).toEqual([])
}

describe('admin REST charset — a facade read uses a 2xx body only under application/json and only when not empty (batch v)', () => {
  for (const [surface, s] of Object.entries(SURFACES)) {
    describe(surface, () => {
      for (const [cell, contentType] of Object.entries(MEDIA_REFUSED_CELLS)) {
        it(`media refused: ${cell}`, async () => {
          await expectTheNotJsonError(s, contentType, marked(s))
        })
      }
      for (const [cell, contentType] of Object.entries(MEDIA_USED_CELLS)) {
        it(`media used: ${cell}`, async () => {
          const got = await outcome(s, contentType, marked(s))
          expect(got).toEqual({ requests: 1, value: JSON.parse(marked(s).toString('utf8')) })
          expect(JSON.stringify(got.value)).toContain(MARKER)
        })
      }
      for (const [cell, body] of Object.entries(EMPTY_CELLS)) {
        it(`empty: ${cell}`, async () => {
          await expectTheNotJsonError(s, JSON_TYPE, body)
        })
      }
    })
  }
})

describe('admin REST charset — a facade read answered 204 is the not json error', () => {
  for (const [surface, s] of Object.entries(SURFACES)) {
    describe(surface, () => {
      for (const [cell, contentType] of Object.entries(NO_CONTENT_CELLS)) {
        it(`204: ${cell}`, async () => {
          await expectTheNotJsonError(s, contentType, Buffer.alloc(0), 204)
        })
      }
    })
  }
})

describe("admin REST charset — a facade read uses a 2xx body only when its top-level value is the read's shape (batch w)", () => {
  for (const [name, r] of Object.entries(READS)) {
    describe(name, () => {
      for (const [cell, body] of Object.entries(r.list ? LIST_REFUSED : GET_REFUSED)) {
        it(`shape refused: a top-level ${cell}`, async () => {
          await expectTheNotJsonError(r, JSON_TYPE, Buffer.from(body))
        })
      }
      for (const [cell, body] of Object.entries(r.list ? LIST_USED : GET_USED)) {
        it(`shape used: a top-level ${cell}`, async () => {
          const got = await outcome(r, JSON_TYPE, Buffer.from(body))
          expect(got).toEqual({ requests: 1, value: JSON.parse(body) })
          expect(JSON.stringify(got.value).includes(W_MARKER)).toBe(body.includes(W_MARKER))
        })
      }
      if (!r.list) {
        it('a 404 is still KeycloakNotFoundError', async () => {
          const got = await outcome(r, JSON_TYPE, Buffer.from('{"error":"not found"}'), 404)
          expect(got).toMatchObject({ requests: 1, error: { name: 'KeycloakNotFoundError' } })
        })
      }
    })
  }
})

/** List bodies with an element that is not a JSON object — a list read refuses each (batch y3). */
const LIST_ELEMENT_REFUSED: Readonly<Record<string, string>> = {
  'a null element': '[null]',
  'a number element': '[1]',
  'a string element': `["${W_MARKER}"]`,
  'a true element': '[true]',
  'an empty-array element': '[[]]',
  'an array element holding an object': '[[{}]]',
  'a null after an object': `[{"id":"${W_MARKER}"},null]`,
  'a number after objects': `[{},{"${W_MARKER}":1},1]`,
}

/** List bodies whose elements are all JSON objects — a list read uses them. */
const LIST_ELEMENT_USED: Readonly<Record<string, string>> = {
  'an empty-object element': '[{}]',
  'an object element holding the marker': `[{"${W_MARKER}":1}]`,
  'two objects': `[{},{"${W_MARKER}":1}]`,
}

describe('admin REST charset — a facade list read uses a 2xx array only when every element is a JSON object (batch y3)', () => {
  for (const [name, r] of Object.entries(READS)) {
    if (!r.list) continue
    describe(name, () => {
      for (const [cell, body] of Object.entries(LIST_ELEMENT_REFUSED)) {
        it(`element refused: ${cell}`, async () => {
          await expectTheNotJsonError(r, JSON_TYPE, Buffer.from(body))
        })
      }
      for (const [cell, body] of Object.entries(LIST_ELEMENT_USED)) {
        it(`element used: ${cell}`, async () => {
          const got = await outcome(r, JSON_TYPE, Buffer.from(body))
          expect(got).toEqual({ requests: 1, value: JSON.parse(body) })
        })
      }
    })
  }
})

/*
 * Admin gzip success body (the node twin of python's `python-admin-gzip-unbounded`): a facade read's 2xx body is never
 * decoded. undici's fetch sends `accept-encoding: gzip, deflate` unless the request sets one, and decodes a gzip ·
 * deflate · br body on read with no way to turn that off — measured on main 44847300: a `users.search` 200 whose 65,267
 * wire bytes inflate to 67,108,876 was read whole and returned (peak RSS +219 MB). Success bodies stay byte-unbounded
 * (lists are legitimately large), so the rule is not a cap: every facade request asks for `identity`, and a 2xx whose
 * `Content-Encoding` is present and not `identity` (ASCII case ignored, SP · HTAB trimmed; any coding list) is
 * cancelled unread and is the `not json` error. Error bodies keep their decoded-byte cap; `raw()` (admin-client) is out of scope.
 */

/** The marker the gzip cells carry where the read binds it — read back when a body is used, quoted by no error. */
const GZ_MARKER = 'gz-marker'

/** A body the read would use — its shape with the marker. */
const gzText = (r: Read): string => (r.list ? `[{"id":"${GZ_MARKER}"}]` : `{"id":"${GZ_MARKER}"}`)

/**
 * The read's shape with 64 MiB of JSON whitespace before its member, gzip-compressed as a stream (level 9) — neither side
 * holds the inflated text. Returns the wire bytes and the inflated length.
 */
async function gzipBomb(r: Read): Promise<{ wire: Buffer; inflated: number }> {
  const [open, close] = r.list ? ['[', `{"id":"${GZ_MARKER}"}]`] : ['{', `"id":"${GZ_MARKER}"}`]
  const gz = createGzip({ level: 9 })
  const out: Buffer[] = []
  gz.on('data', (c: Buffer) => out.push(c))
  const ended = once(gz, 'end')
  const spaces = Buffer.alloc(1024 * 1024, 0x20)
  gz.write(open)
  for (let i = 0; i < 64; i += 1) if (!gz.write(spaces)) await once(gz, 'drain')
  gz.end(close)
  await ended
  return { wire: Buffer.concat(out), inflated: open.length + 64 * spaces.length + close.length }
}

/** Codings a 2xx may name — each with its body encoded as named (so a decoding client reads the marker back). */
const ENCODED_CELLS: Readonly<
  Record<string, readonly [coding: string, encode: (b: Buffer) => Buffer]>
> = {
  gzip: ['gzip', (b) => gzipSync(b)],
  'GZIP (case)': ['GZIP', (b) => gzipSync(b)],
  deflate: ['deflate', (b) => deflateSync(b)],
  br: ['br', (b) => brotliCompressSync(b)],
  'gzip, br (a coding list)': ['gzip, br', (b) => brotliCompressSync(gzipSync(b))],
  'an unknown coding over plain JSON': ['x-kcsdk-unknown', (b) => b],
}

/** Codings that are `identity` — the plain body is used. */
const IDENTITY_CELLS: Readonly<Record<string, string>> = {
  identity: 'identity',
  'IDENTITY (case)': 'IDENTITY',
}

/** {@link outcome} with this `Content-Encoding` on the answer — reset afterwards so the other cells see none. */
async function encodedOutcome(
  r: Pick<Surface, 'call'>,
  coding: string,
  body: Buffer,
): Promise<Outcome> {
  contentEncoding = coding
  try {
    return await outcome(r, JSON_TYPE, body)
  } finally {
    contentEncoding = undefined
  }
}

/** The `not json` control, measured first with no `Content-Encoding`, then the encoded cell — the same error, one request. */
async function expectEncodedNotJson(r: Pick<Surface, 'call'>, coding: string, body: Buffer) {
  const control = await outcome(r, JSON_TYPE, Buffer.from('not json'))
  expect(control.error, 'the control: a 2xx body `not json` fails').toBeDefined()
  expect(control.requests).toBe(1)
  const got = await encodedOutcome(r, coding, body)
  expect(got).toEqual(control)
  expect(quotesBody(got).concat(got.error?.message.includes(GZ_MARKER) ? [GZ_MARKER] : [])).toEqual(
    [],
  )
}

describe('admin gzip success body — every facade request asks for identity', () => {
  const calls: Readonly<Record<string, (a: AdminClient) => Promise<unknown>>> = {
    ...Object.fromEntries(Object.entries(READS).map(([name, r]) => [name, r.call])),
    'users.update': (a) => a.users.update('u1', { username: 'u' }),
    'users.delete': (a) => a.users.delete('u1'),
  }
  for (const [name, call] of Object.entries(calls)) {
    it(`admin gzip success body: ${name} sends accept-encoding: identity`, async () => {
      const r = READS[name]
      answer = { contentType: JSON_TYPE, body: Buffer.from(r === undefined ? '' : gzText(r)) }
      if (r === undefined) answer = { ...answer, status: 204 }
      acceptEncodings = []
      await call(admin)
      expect(acceptEncodings).toEqual([['identity']])
    })
  }
})

describe('admin gzip success body — a facade read never decodes a 2xx body', () => {
  for (const [name, r] of Object.entries(READS)) {
    describe(name, () => {
      for (const [cell, [coding, encode]] of Object.entries(ENCODED_CELLS)) {
        it(`admin gzip success body refused: Content-Encoding ${cell}`, async () => {
          await expectEncodedNotJson(r, coding, encode(Buffer.from(gzText(r))))
        })
      }
      for (const [cell, coding] of Object.entries(IDENTITY_CELLS)) {
        it(`admin gzip success body used: Content-Encoding ${cell}`, async () => {
          const got = await encodedOutcome(r, coding, Buffer.from(gzText(r)))
          expect(got).toEqual({ requests: 1, value: JSON.parse(gzText(r)) })
        })
      }
    })
  }

  for (const name of ['users.search', 'users.get'] as const) {
    const r = READS[name] as Read
    it(`admin gzip success body: ${name} — ≈64 KB of gzip inflating to over 64 MiB of valid JSON is the not json error`, async () => {
      const { wire, inflated } = await gzipBomb(r)
      expect(wire.length).toBeLessThan(128 * 1024)
      expect(inflated).toBeGreaterThan(64 * 1024 * 1024)
      await expectEncodedNotJson(r, 'gzip', wire)
    }, 60_000)
  }
})
