/**
 * The OAuth `error` code an SDK error carries is a code, never a value the request sent (registry
 * `node-auth-error-no-oauth-code` — the other eight lanes' `token-error-code-secret-echo` · `oauth-error-field-echo-unmasked`;
 * java `OAuthErrorCodeEchoTest` · dotnet `OAuthErrorCodeEchoTests` 의 이식).
 *
 * 고치기 전(main 9b1c92b1): node 의 `KeycloakAuthError` 에는 코드 필드가 없었고 `scrubCause` 가 원인의 name · message · code ·
 * stack 만 남겨, `invalid_grant` 를 공개 API 로 가를 길이 없었다. 이제 `oauthError` 가 싣는다 — 단 IdP 의 `error` 도 응답
 * 본문이라, 받은 것을 되울리는 IdP(나 그 앞의 프록시)는 client secret · refresh token · code · verifier · introspect 한
 * 토큰을 거기 싣는다. 규칙은 아홉 언어의 하나다: `[a-z_]{1,64}` 이고 그 요청이 보낸 비어 있지 않은 비밀 어느 것과도
 * 겹치지 않을 때만(`src/oauth-error-code.ts`). 값은 아래에 고정한다 — 비밀이 등록 코드의 조각이면(`client`) 그 코드를 잃는다.
 *
 * 진짜 openid-client 를 루프백 가짜 IdP 에 붙인다. 오류 본문의 `error` 를 싣는 openid-client 오류는 `ResponseBodyError`
 * 하나다(4xx · `application/json` · 비어 있지 않은 문자열 `error` — 401 도). `WWW-Authenticate` 가 붙은 401 은 본문을 읽기
 * 전에 `WWWAuthenticateChallengeError` 로 끝나 코드가 없다(아래 고정). 메시지는 그대로다 — 이 변경의 범위는 필드다.
 */
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { format, inspect } from 'node:util'
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import {
  ClientCredentialsTokenProvider,
  KeycloakAuthError,
  KeycloakClient,
  KeycloakTransportError,
} from '../../src/index.js'
import { discoveryDocument } from './fake-idp.js'

// Code-shaped on purpose (the shape alone cannot withhold them), and no two share a piece — an echo of one value must
// be withheld by comparing against THAT value, not a sibling's prefix.
const SECRET = 'zebrasecretjk'
const REFRESH = 'yakrefreshvq'
const TOKEN = 'walrustokenpx'
const CODE = 'vulturecodeby'
const VERIFIER = `${'ocelotverifier'.repeat(3)}xx`

/** What one request sent — its form, plus the client secret from `Authorization: Basic` when it went there. */
type Sent = Record<string, string>

let server: Server
let origin = ''
const sent: Sent[] = []
let status = 400
let headers: Record<string, string> = {}
let errorOf: (s: Sent) => unknown = () => 'invalid_request'
/** Bytes of JSON whitespace after the error body — past the 1,048,576-byte cap the response never fully arrives. */
let padding = 0
/** The path of every request but discovery, in order — the token and admin hits are counted from it. */
const paths: string[] = []
/** When set, each endpoint's whole body instead of `{"error": …}` — the success-status cases send more than that. */
let bodies: { token: string; introspect: string; admin: string } | undefined
/** Every request but discovery as `METHOD /path`, in order — the 3xx cells read which method reached {@link REDIRECT_TARGET}. */
const requests: string[] = []
/** Where the 3xx cells point `Location` (this server, same origin) — a client that follows it shows up in {@link requests}. */
const REDIRECT_TARGET = '/redirect-target'

beforeAll(async () => {
  server = createServer((req, res) => {
    res.on('error', () => undefined) // the client cancels the over-cap body mid-write
    const chunks: Buffer[] = []
    req.on('data', (c: Buffer) => chunks.push(c))
    req.on('end', () => {
      const path = new URL(req.url ?? '/', origin).pathname
      if (path === '/realms/r/.well-known/openid-configuration') {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(JSON.stringify(discoveryDocument(`${origin}/realms/r`)))
        return
      }
      requests.push(`${req.method ?? '?'} ${path}`)
      if (path === REDIRECT_TARGET) {
        res.writeHead(400, { 'content-type': 'application/json' })
        res.end('{"error":"redirect_target_reached"}')
        return
      }
      const form: Sent = Object.fromEntries(
        new URLSearchParams(Buffer.concat(chunks).toString('utf8')),
      )
      const auth = req.headers.authorization
      if (auth?.startsWith('Basic ')) {
        const pair = Buffer.from(auth.slice('Basic '.length), 'base64').toString('utf8')
        form['client_secret'] = decodeURIComponent(
          pair.slice(pair.indexOf(':') + 1).replace(/\+/g, ' '),
        )
      }
      sent.push(form)
      paths.push(path)
      res.writeHead(status, { 'content-type': 'application/json', ...headers })
      if (bodies !== undefined) {
        const admin = path.startsWith('/admin/')
        res.end(
          admin ? bodies.admin : path.endsWith('/introspect') ? bodies.introspect : bodies.token,
        )
        return
      }
      res.end(JSON.stringify({ error: errorOf(form) }) + ' '.repeat(padding))
    })
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`
})

afterAll(async () => {
  await new Promise<void>((resolve) => server.close(() => resolve()))
})

beforeEach(() => {
  status = 400
  headers = {}
  errorOf = () => 'invalid_request'
  padding = 0
  bodies = undefined
})

interface Surface {
  /** The secret form fields it sends besides the client secret. */
  readonly params: readonly string[]
  /** The head of its failure message. */
  readonly prefix: string
  readonly run: (kc: KeycloakClient) => Promise<unknown>
}

/** Every public call that reads an OAuth error body — the provider and admin reach the client-credentials grant. */
const SURFACES: Readonly<Record<string, Surface>> = {
  clientCredentialsToken: {
    params: [],
    prefix: 'Client credentials grant failed',
    run: (kc) => kc.auth.clientCredentialsToken(),
  },
  provider: {
    params: [],
    prefix: 'Client credentials grant failed',
    run: (kc) => new ClientCredentialsTokenProvider(kc.auth).getAccessToken(),
  },
  admin: { params: [], prefix: 'Client credentials grant failed', run: (kc) => kc.admin() },
  refresh: {
    params: ['refresh_token'],
    prefix: 'Token refresh failed',
    run: (kc) => kc.auth.refresh(REFRESH),
  },
  exchangeCode: {
    params: ['code', 'code_verifier'],
    prefix: 'Authorization code exchange failed',
    run: (kc) => kc.auth.exchangeCode(CODE, 'https://app.example/cb', VERIFIER, 'the-nonce'),
  },
  introspect: {
    params: ['token'],
    prefix: 'Token introspection failed',
    run: (kc) => kc.auth.introspect(TOKEN),
  },
}
const NAMES = Object.keys(SURFACES)
const BODY_ERROR = 'server responded with an error in the response body'

function surface(name: string): Surface {
  const s = SURFACES[name]
  if (s === undefined) throw new Error(`no surface ${name}`)
  return s
}

/** The surface's failure — any other outcome fails the test. `secret: null` is a public client (no secret). */
async function failing(name: string, secret: string | null = SECRET): Promise<Error> {
  sent.length = 0
  paths.length = 0
  const kc = KeycloakClient.create({
    serverUrl: origin,
    realm: 'r',
    clientId: 'app',
    ...(secret === null ? {} : { clientSecret: secret }),
  })
  try {
    await surface(name).run(kc)
  } catch (e) {
    if (e instanceof Error) return e
    throw new Error(`${name}: threw a non-Error ${String(e)}`)
  } finally {
    await kc.close()
  }
  throw new Error(`${name} did not fail`)
}

async function authFailure(
  name: string,
  secret: string | null = SECRET,
): Promise<KeycloakAuthError> {
  const e = await failing(name, secret)
  expect(e, `${name}: ${String(e)}`).toBeInstanceOf(KeycloakAuthError)
  return e as KeycloakAuthError
}

/** The token or introspection request the surface sent — the first form the IdP saw. */
function firstSent(): Sent {
  const first = sent[0]
  if (first === undefined) throw new Error('no token request reached the IdP')
  return first
}

function sentValue(param: string): string {
  const value = firstSent()[param]
  if (value === undefined || value === '') throw new Error(`the request carried no ${param}`)
  return value
}

/** Every shape the error can take in a consumer's hands — down the cause chain. */
function renderings(e: Error): string[] {
  const out = [
    String(e),
    JSON.stringify(e),
    inspect(e, { depth: Infinity, showHidden: true }),
    format('%o', e),
  ]
  for (let link: unknown = e; link instanceof Error; link = link.cause) {
    out.push(link.message, link.stack ?? '', String(link), JSON.stringify(link))
  }
  return out
}

function assertWithheld(label: string, e: KeycloakAuthError, value: string): void {
  expect(e.oauthError, label).toBeUndefined()
  for (const text of renderings(e)) {
    expect(text.includes(value), `${label}: a rendering shows ${value}: ${text}`).toBe(false)
  }
}

/** Every piece and every padding, so each direction of the overlap is pinned. */
const ECHO_FORMS: ReadonlyArray<readonly [string, (v: string) => string]> = [
  ['whole', (v) => v],
  ['prefix', (v) => v.slice(0, 11)],
  ['suffix', (v) => v.slice(-11)],
  ['middle', (v) => v.slice(2, 11)],
  ['extended', (v) => `${v}_x`],
  ['prefixed', (v) => `x_${v}`],
  ['wrapped', (v) => `x_${v}_x`],
]

describe('오류 본문의 코드를 싣는다 — 부르는 자리마다', () => {
  it.each(NAMES)('%s — 400 invalid_grant · 메시지는 그대로', async (name) => {
    errorOf = () => 'invalid_grant'
    const e = await authFailure(name)
    expect(e.oauthError).toBe('invalid_grant')
    expect(e.message).toBe(`${surface(name).prefix}: ${BODY_ERROR}`)
    expect(firstSent()['client_secret']).toBe(SECRET)
  })

  // Keycloak 은 틀린 클라이언트 자격에 400 이 아니라 401 + JSON `{"error":"unauthorized_client",…}` 로 답한다(WWW-Authenticate
  // 없이) — openid-client 는 그것도 ResponseBodyError 로 던진다(실측).
  it.each(NAMES)('%s — 401 unauthorized_client', async (name) => {
    status = 401
    errorOf = () => 'unauthorized_client'
    const e = await authFailure(name)
    expect(e.oauthError).toBe('unauthorized_client')
    expect(e.message).toBe(`${surface(name).prefix}: ${BODY_ERROR}`)
  })

  it.each(NAMES)('%s — 등록 코드 모양 셋과 가장 긴 코드(64)', async (name) => {
    for (const code of ['invalid_client', 'slow_down', 'access_denied', 'a'.repeat(64)]) {
      errorOf = () => code
      expect((await authFailure(name)).oauthError, `${name} · ${code}`).toBe(code)
    }
  })

  it.each(NAMES)(
    '%s — WWW-Authenticate 도전이 붙은 401 은 본문을 읽기 전에 끝나 코드가 없다',
    async (name) => {
      status = 401
      headers = { 'www-authenticate': 'Basic realm="r"' }
      errorOf = () => 'unauthorized_client'
      const e = await authFailure(name)
      expect(e.oauthError).toBeUndefined()
      expect(e.message).toBe(
        `${surface(name).prefix}: server responded with a challenge in the WWW-Authenticate HTTP Header`,
      )
    },
  )
})

describe('되울린 비밀은 싣지 않는다', () => {
  it.each(NAMES)('%s — 401 에서 되울린 값', async (name) => {
    status = 401
    for (const param of ['client_secret', ...surface(name).params]) {
      errorOf = (s) => s[param] ?? ''
      const e = await authFailure(name)
      assertWithheld(`${name} · 401 · ${param}`, e, sentValue(param))
    }
  })

  it.each(NAMES)('%s — 되울린 client secret(통째 · 조각 · 덧붙음)', async (name) => {
    for (const [form, shape] of ECHO_FORMS) {
      errorOf = (s) => shape(s['client_secret'] ?? '')
      const e = await authFailure(name)
      expect(sentValue('client_secret')).toBe(SECRET)
      assertWithheld(`${name} · ${form}`, e, shape(SECRET))
    }
  })

  // 비밀을 소문자로 되울리는 IdP 나 프록시 — 겹침은 ASCII 대소문자를 무시한다.
  it.each(NAMES)('%s — 소문자로 되울린 client secret', async (name) => {
    errorOf = (s) => (s['client_secret'] ?? '').toLowerCase()
    const e = await authFailure(name, 'EchoMixedCase')
    expect(sentValue('client_secret')).toBe('EchoMixedCase')
    assertWithheld(`${name} · lowercased`, e, 'echomixedcase')
  })

  it.each(NAMES.filter((n) => surface(n).params.length > 0))(
    '%s — 되울린 그랜트 값(통째 · 조각 · 덧붙음)',
    async (name) => {
      for (const param of surface(name).params) {
        for (const [form, shape] of ECHO_FORMS) {
          errorOf = (s) => shape(s[param] ?? '')
          const e = await authFailure(name)
          assertWithheld(`${name} · ${param} · ${form}`, e, shape(sentValue(param)))
        }
      }
    },
  )

  it('공개 클라이언트(시크릿 없음)도 되울린 refresh token 을 싣지 않고, 코드는 그대로 싣는다', async () => {
    errorOf = (s) => s['refresh_token'] ?? ''
    assertWithheld('public · echo', await authFailure('refresh', null), REFRESH)
    expect(firstSent()['client_secret'] ?? '').toBe('')
    errorOf = () => 'invalid_grant'
    expect((await authFailure('refresh', null)).oauthError).toBe('invalid_grant')
  })

  // 빈 비밀은 대지 않는다 — 빈 문자열은 모든 코드의 조각이라 대면 코드를 전부 잃는다(dotnet
  // `An_empty_grant_value_is_not_compared` 의 자리). openid-client 는 빈 시크릿을 보내지 않는다(실측 — 본문에
  // client_secret 이 없다).
  it.each(['clientCredentialsToken', 'refresh'])(
    '%s — 빈 시크릿(clientSecret "")은 대지 않고, 코드를 그대로 싣는다',
    async (name) => {
      errorOf = () => 'invalid_grant'
      const e = await authFailure(name, '')
      expect(firstSent()['client_secret'] ?? '').toBe('')
      expect(e.oauthError).toBe('invalid_grant')
    },
  )

  it.each(['clientCredentialsToken', 'provider', 'admin'])(
    '%s — 값: 시크릿이 등록 코드의 조각이면(client) 그 코드를 잃는다',
    async (name) => {
      errorOf = () => 'invalid_client'
      expect((await authFailure(name, 'client')).oauthError).toBeUndefined()
    },
  )
})

describe('코드 모양이 아닌 값은 싣지 않는다', () => {
  const NOT_A_CODE: ReadonlyArray<readonly [string, string]> = [
    ['Keycloak 모양 시크릿', 'Kx7mQ2vT9pLr4WzN8bYc3FhJ6sDa1gE5'],
    ['JWT', 'eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJlLXZhbHVl'],
    ['대문자', 'Invalid_client'],
    ['공백', 'invalid client'],
    ['숫자 글자', 'invalid_client2'],
    ['제어 문자', `invalid_client${String.fromCharCode(0x0a)}`],
    ['65 자', 'a'.repeat(65)],
  ]
  it.each(NAMES)('%s — 문자열', async (name) => {
    for (const [label, value] of NOT_A_CODE) {
      errorOf = () => value
      assertWithheld(`${name} · ${label}`, await authFailure(name), value)
    }
  })

  // 문자열이 아니거나 빈 `error` 는 openid-client 가 오류 본문으로 보지 않는다(ClientError) — 코드는 없다.
  it.each(NAMES)('%s — 수 · 객체 · null · 빈 문자열', async (name) => {
    for (const value of [400, { code: 'invalid_client' }, null, '']) {
      errorOf = () => value
      expect((await authFailure(name)).oauthError, `${name} · ${JSON.stringify(value)}`).toBe(
        undefined,
      )
    }
  })
})

describe('KeycloakTransportError 는 코드를 싣지 않는다', () => {
  it.each(NAMES)('%s — 상한을 넘은 오류 본문(끝까지 오지 않은 응답)', async (name) => {
    errorOf = () => 'invalid_grant'
    padding = 1_048_576
    const e = await failing(name)
    expect(e).toBeInstanceOf(KeycloakTransportError)
    expect('oauthError' in e).toBe(false)
  })
})

// A token or introspection response at the status the lane takes as success (200) whose body is a JSON object with a
// non-empty string `error` is the IdP's error answer: it fails as a 400 carrying that `error` does — same error, same
// message, the code through the same rule — and nothing else in it is used (registry `auth-2xx-error-code-divergent`).
// Before the fix (main 350836b9): openid-client read B1 as "invalid response encountered" (no code) and B2 as a success —
// the token was returned, cached and sent to admin, and introspection reported active.
const AT = 'eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJlLXZhbHVl'
const USER = '{"id":"u1","username":"alice"}'
/** The error alone. */
const B1 = {
  token: '{"error":"invalid_grant","error_description":"d"}',
  introspect: '{"error":"invalid_token"}',
  admin: USER,
}
/** The error beside everything a success carries. */
const B2 = {
  token: `{"error":"invalid_grant","access_token":"${AT}","token_type":"Bearer","expires_in":300}`,
  introspect: '{"error":"invalid_token","active":true}',
  admin: USER,
}
/** A plain success — for the follow-up call and the controls. */
const GOOD = {
  token: '{"access_token":"freshtoken","token_type":"Bearer","expires_in":300}',
  introspect: '{"active":true}',
  admin: USER,
}
const codeOf = (name: string): string => (name === 'introspect' ? 'invalid_token' : 'invalid_grant')
const adminHits = (): string[] => paths.filter((p) => p.startsWith('/admin/'))

function newClient(secret = SECRET): KeycloakClient {
  return KeycloakClient.create({
    serverUrl: origin,
    realm: 'r',
    clientId: 'app',
    clientSecret: secret,
  })
}

describe('success-status OAuth error — a 200 carrying `error` fails as a 400 does, nothing from it is used', () => {
  it.each(NAMES)('%s — success-status OAuth error, the error alone (B1)', async (name) => {
    status = 200
    bodies = B1
    const e = await authFailure(name)
    expect(e.message).toBe(`${surface(name).prefix}: ${BODY_ERROR}`)
    expect(e.oauthError).toBe(codeOf(name))
  })

  it.each(NAMES)(
    '%s — success-status OAuth error beside a token or active (B2): fails, nothing used',
    async (name) => {
      status = 200
      bodies = B2
      const e = await authFailure(name)
      expect(e.message).toBe(`${surface(name).prefix}: ${BODY_ERROR}`)
      expect(e.oauthError).toBe(codeOf(name))
      expect(adminHits()).toEqual([])
      for (const text of renderings(e)) expect(text.includes(AT), text).toBe(false)
    },
  )

  it('admin — success-status OAuth error (B2): the facade sends no admin request with that token', async () => {
    status = 200
    bodies = B2
    paths.length = 0
    const kc = newClient()
    try {
      const got = await kc
        .admin()
        .then((admin) => admin.users.get('u1'))
        .then(
          () => undefined,
          (e: unknown) => e,
        )
      expect(got).toBeInstanceOf(KeycloakAuthError)
      expect((got as KeycloakAuthError).oauthError).toBe('invalid_grant')
      expect(adminHits()).toEqual([])
    } finally {
      await kc.close()
    }
  })

  it('provider — success-status OAuth error (B2): nothing is cached, the next call asks the IdP again', async () => {
    status = 200
    bodies = B2
    paths.length = 0
    const kc = newClient()
    try {
      const provider = new ClientCredentialsTokenProvider(kc.auth)
      const first = await provider.getAccessToken().then(
        () => undefined,
        (e: unknown) => e,
      )
      expect(first).toBeInstanceOf(KeycloakAuthError)
      expect((first as KeycloakAuthError).oauthError).toBe('invalid_grant')
      bodies = GOOD
      expect(await provider.getAccessToken()).toBe('freshtoken')
      expect(paths.filter((p) => p.endsWith('/token'))).toHaveLength(2)
    } finally {
      await kc.close()
    }
  })

  it('clientCredentialsToken — success-status OAuth error: the secret echoed lowercased is not carried', async () => {
    status = 200
    bodies = { ...B1, token: '{"error":"echoedsecret","error_description":"d"}' }
    const e = await authFailure('clientCredentialsToken', 'EchoedSecret')
    expect(sentValue('client_secret')).toBe('EchoedSecret')
    expect(e.message).toBe(`${surface('clientCredentialsToken').prefix}: ${BODY_ERROR}`)
    assertWithheld('200 · lowercased secret', e, 'echoedsecret')
    for (const text of renderings(e)) expect(text.includes('EchoedSecret'), text).toBe(false)
  })

  const IGNORED: Array<[string, (value: string) => string]> = [
    [
      'clientCredentialsToken',
      (v) => `{"error":${v},"access_token":"freshtoken","token_type":"Bearer"}`,
    ],
    ['introspect', (v) => `{"error":${v},"active":true}`],
  ]
  // An `error` that is no string — a number, an object, an array, a boolean — names an error all the same: the lane fails as
  // for B1, with no code (registry `token-response-residual-divergence` A — it was a control below: the token and `active`
  // beside it were used).
  it.each(IGNORED)(
    '%s — success-status OAuth error: an `error` that is no string fails, with no code',
    async (name, body) => {
      status = 200
      for (const value of ['400', '{"code":"invalid_grant"}', '["invalid_grant"]', 'true']) {
        bodies = { ...GOOD, token: body(value), introspect: body(value) }
        const e = await authFailure(name)
        expect(e.message, `${name} · ${value}`).toBe(`${surface(name).prefix}: ${BODY_ERROR}`)
        expect(e.oauthError, `${name} · ${value}`).toBeUndefined()
      }
    },
  )

  // Controls — they pass before and after: the rule reaches no `error` that is null or "".
  it.each(IGNORED)(
    '%s — success-status OAuth error control: an `error` that is null or empty is ignored',
    async (name, body) => {
      status = 200
      for (const value of ['null', '""']) {
        bodies = { ...GOOD, token: body(value), introspect: body(value) }
        const kc = newClient()
        try {
          const got = await surface(name).run(kc)
          expect(got, `${name} · ${value}`).toMatchObject(
            name === 'introspect' ? { active: true } : { accessToken: 'freshtoken' },
          )
        } finally {
          await kc.close()
        }
      }
    },
  )

  it.each(['clientCredentialsToken', 'introspect'])(
    '%s — success-status OAuth error control: a body that is not a JSON object is judged as before',
    async (name) => {
      status = 200
      for (const body of [
        'null',
        '["invalid_grant"]',
        '"invalid_grant"',
        '5',
        '{"error":"invalid_grant"',
      ]) {
        bodies = { ...GOOD, token: body, introspect: body }
        const e = await authFailure(name)
        expect(e.oauthError, `${name} · ${body}`).toBeUndefined()
        expect(e.message, `${name} · ${body}`).not.toBe(`${surface(name).prefix}: ${BODY_ERROR}`)
      }
    },
  )

  // Another 2xx is no success either (registry `token-success-status-range-divergent`) — carrying `error` it fails as the
  // 4xx carrying it does, code included. Before (main c4b5096a) it was "unexpected HTTP response status code" without the
  // code: oauth4webapi reads an error body at 4xx only.
  it.each(NAMES)(
    '%s — success-status OAuth error at 201 fails as a 400 carrying it does, nothing used',
    async (name) => {
      status = 201
      bodies = B2
      const e = await authFailure(name)
      expect(e.message).toBe(`${surface(name).prefix}: ${BODY_ERROR}`)
      expect(e.oauthError).toBe(codeOf(name))
      expect(adminHits()).toEqual([])
      for (const text of renderings(e)) expect(text.includes(AT), text).toBe(false)
    },
  )
})

// A token or introspection response is a success only at HTTP 200 (RFC 6749 §5.1; for introspection the SDK's rule — RFC
// 7662 §2.2 names no status, its examples and Keycloak answer 200), in all nine languages:
// any other 2xx fails as a 400 with the same body does — the same error and message, no token, nothing cached, no admin
// request, no `active` (registry `token-success-status-range-divergent`). oauth4webapi takes only 200 as success
// (`checkOAuthBodyError`), so the plain bodies are a pin (they failed so on main c4b5096a); 201 carrying `error` was
// "unexpected HTTP response status code" without the code there, until `fetchTokenEndpointBounded` read it at every 2xx.
const NON_200_SUCCESS = [201, 202, 203, 204, 206, 299]
const STATUS_ERROR = 'unexpected HTTP response status code'
/** A lane's success at 200 with {@link GOOD} — the token, introspection's `active`, admin's user. */
const SUCCESS: Readonly<Record<string, string>> = {
  introspect: 'success(true)',
  admin: 'success(alice)',
}
/** No body at the token and introspection endpoints. */
const EMPTY = { token: '', introspect: '', admin: USER }
type CellBody = 'good' | 'empty' | 'B1'

/**
 * A lane on one client, as a call that can be made again on the same provider or facade (the follow-up shows nothing was
 * cached). The code exchange sends no nonce, so a 200 without an id_token is its success.
 */
function laneOn(name: string, kc: KeycloakClient): () => Promise<unknown> {
  const provider = new ClientCredentialsTokenProvider(kc.auth)
  switch (name) {
    case 'clientCredentialsToken':
      return async () => (await kc.auth.clientCredentialsToken()).accessToken
    case 'provider':
      return () => provider.getAccessToken()
    case 'refresh':
      return async () => (await kc.auth.refresh(REFRESH)).accessToken
    case 'exchangeCode':
      return async () =>
        (await kc.auth.exchangeCode(CODE, 'https://app.example/cb', VERIFIER)).accessToken
    case 'introspect':
      return async () => (await kc.auth.introspect(TOKEN)).active
    case 'admin':
      return async () => (await (await kc.admin()).users.get('u1'))?.username
    default:
      throw new Error(`no lane ${name}`)
  }
}

/** What a call came to, as one line: the value, or the error's class, message and `oauthError`. */
async function outcomeOf(call: () => Promise<unknown>): Promise<string> {
  try {
    return `success(${String(await call())})`
  } catch (e) {
    if (!(e instanceof Error)) return `non-Error(${String(e)})`
    return `${e.constructor.name}(${e.message}) code=${String((e as KeycloakAuthError).oauthError)}`
  }
}

describe('non-200 success status — only 200 is a token or introspection success', () => {
  it('non-200 success status fails as the lanes error response', async () => {
    const wrong: string[] = []
    const table: string[] = []
    const tokenHits = (): number => paths.filter((p) => p.endsWith('/token')).length
    for (const name of NAMES) {
      const { prefix } = surface(name)
      const success = SUCCESS[name] ?? 'success(freshtoken)'
      // The same body at 400 — what any other status is held to (a 204 carries none, so the 400 without one) — then 200,
      // the other 2xx, and 201 carrying `error`.
      const cells: Array<[number, CellBody, string]> = [
        [400, 'good', `KeycloakAuthError(${prefix}: ${STATUS_ERROR}) code=undefined`],
        [400, 'empty', `KeycloakAuthError(${prefix}: ${STATUS_ERROR}) code=undefined`],
        [200, 'good', success],
        ...NON_200_SUCCESS.map((s): [number, CellBody, string] => [s, 'good', '']),
        [400, 'B1', `KeycloakAuthError(${prefix}: ${BODY_ERROR}) code=${codeOf(name)}`],
        [201, 'B1', ''],
      ]
      const at400 = new Map<string, string>()
      for (const [s, kind, pinned] of cells) {
        const label = `${s} ${kind} ${name}`
        const kc = newClient()
        try {
          const call = laneOn(name, kc)
          status = s
          bodies = kind === 'B1' ? B1 : kind === 'empty' ? EMPTY : GOOD
          paths.length = 0
          const got = await outcomeOf(call)
          table.push(`${label} → ${got}`)
          const expected = pinned !== '' ? pinned : (at400.get(s === 204 ? 'empty' : kind) ?? '?')
          if (got !== expected) wrong.push(`${label}: ${got} ≠ ${expected}`)
          if (s === 400) at400.set(kind, got)
          const admin = adminHits().length
          const adminSent = s === 200 && name === 'admin' ? 1 : 0
          if (admin !== adminSent) wrong.push(`${label}: ${admin} admin requests`)
          // Nothing was cached — the same provider and the same facade ask the IdP again, and use what a 200 gives.
          if (s !== 200 && (name === 'provider' || name === 'admin')) {
            status = 200
            bodies = GOOD
            paths.length = 0
            const again = await outcomeOf(call)
            if (again !== success || tokenHits() !== 1)
              wrong.push(`${label}: then 200 gave ${again} after ${tokenHits()} token requests`)
          }
        } finally {
          await kc.close()
        }
      }
    }
    expect(wrong, table.join('\n')).toEqual([])
  })
})

// The OAuth `error` at a 3xx and a 5xx (registry `node-5xx-oauth-error-code-empty`). The contract puts it in the code field
// "at any status"; that was measured at 400 · 401 (#1199) and the other 2xx (#1207) only. Pinned as the contract reads at 500 ·
// 503 and at 302 (`Location` on this server — a 3xx is an error status too), which is never followed.
const B5 = '{"error":"temporarily_unavailable","error_description":"down"}'
const NO_ERROR = '{"message":"down"}'

/** One lane on a new client at one status and body: its `oauthError` and one line — outcome and every request seen. */
async function errorStatusCell(
  name: string,
  s: number,
  body: string,
  location?: string,
): Promise<{ code: string | undefined; line: string }> {
  const kc = newClient()
  try {
    const call = laneOn(name, kc)
    status = s
    bodies = { token: body, introspect: body, admin: USER }
    headers = location === undefined ? {} : { location }
    paths.length = 0
    requests.length = 0
    let code: string | undefined
    const outcome = await outcomeOf(() =>
      call().catch((e: unknown) => {
        if (e instanceof KeycloakAuthError) code = e.oauthError
        throw e
      }),
    )
    return { code, line: `${s} ${name} → ${outcome} requests=[${requests.join(', ')}]` }
  } finally {
    await kc.close()
  }
}

describe('error status OAuth error — a 3xx and a 5xx', () => {
  it.each(NAMES.flatMap((n) => [500, 503].map((s) => [n, s] as const)))(
    '%s — error status %i carries the OAuth error',
    async (name, s) => {
      const cell = await errorStatusCell(name, s, B5)
      expect(cell.code, cell.line).toBe('temporarily_unavailable')
    },
  )

  // Controls: the same body at 400 carries it; a 503 whose body names no `error` carries none.
  it.each(NAMES)(
    '%s — error status controls: 400 carries it, a 503 without one carries none',
    async (name) => {
      const at400 = await errorStatusCell(name, 400, B5)
      const none = await errorStatusCell(name, 503, NO_ERROR)
      expect(at400.code, at400.line).toBe('temporarily_unavailable')
      expect(none.code, none.line).toBeUndefined()
    },
  )

  it.each(NAMES)(
    '%s — error status 302 to this server carries the OAuth error, never followed',
    async (name) => {
      const cell = await errorStatusCell(name, 302, B5, `${origin}${REDIRECT_TARGET}`)
      expect(
        requests.filter((r) => r.endsWith(` ${REDIRECT_TARGET}`)),
        cell.line,
      ).toEqual([])
      expect(cell.code, cell.line).toBe('temporarily_unavailable')
    },
  )
})

// Registry `token-response-residual-divergence`: the residual divergences — an `error` that is not a string at 200 (A), a
// duplicated `error` key (B), a 201 beside a 400 on a body that is not readable JSON (C) — measured lane by lane on raw
// bytes, which no JSON serializer would write (a duplicate key, invalid UTF-8; a plain HTTP client first checks the fake
// serves them as written). The targets: (A) a 200 whose `error` is present
// and neither null nor "" fails like a 400 carrying it — the lane's error class, no code unless a string the echo filter
// lets through, nothing in the body used (A1–A4); null and "" still succeed (A5 · A6). (B) a body that names `error` twice
// cannot be used (batch r — `repeated-member-name.test.ts`): at an error status it carries no code (B1 · B3 · B4), at 200
// it is refused with no code and nothing used (B2 · B5). (C) a 2xx other than 200 gets the verdict the lane gives a 400
// with the same body — class and code; the message may differ only by the status number (C1 ~ C2 · C3 ~ C4) — and a body
// that is not UTF-8 carries no code (C1 · C2).
describe('residual divergence cells', () => {
  interface ResidualCell {
    readonly id: string
    readonly status: number
    readonly token: Buffer
    readonly introspect: Buffer
  }
  const bytes = (s: string): Buffer => Buffer.from(s, 'latin1')
  const both = (id: string, status: number, body: Buffer): ResidualCell => ({
    id,
    status,
    token: body,
    introspect: body,
  })
  const TOKEN_OK = '{"access_token":"AT-ok","token_type":"Bearer","expires_in":300'
  const ACTIVE_OK = '{"active":true,"username":"svc"'
  const BAD_UTF8 = Buffer.concat([
    bytes('{"error":"invalid_grant","error_description":"'),
    Buffer.from([0xc3, 0x28]),
    bytes('"}'),
  ])
  const NOT_STRING: ReadonlyArray<readonly [string, string]> = [
    ['A1', '123'],
    ['A2', '{"a":1}'],
    ['A3', '["x"]'],
    ['A4', 'true'],
    ['A5', 'null'],
    ['A6', '""'],
  ]
  const CELLS: readonly ResidualCell[] = [
    { id: 'A0', status: 200, token: bytes(`${TOKEN_OK}}`), introspect: bytes(`${ACTIVE_OK}}`) },
    ...NOT_STRING.map(([id, x]) => ({
      id,
      status: 200,
      token: bytes(`${TOKEN_OK},"error":${x}}`),
      introspect: bytes(`${ACTIVE_OK},"error":${x}}`),
    })),
    both('B1', 400, bytes('{"error":"invalid_grant","error":"temporarily_unavailable"}')),
    {
      id: 'B2',
      status: 200,
      token: bytes(`${TOKEN_OK},"error":"invalid_grant","error":"temporarily_unavailable"}`),
      introspect: bytes(
        '{"active":true,"error":"invalid_grant","error":"temporarily_unavailable"}',
      ),
    },
    both('B3', 400, bytes('{"error":"invalid_grant","error":123}')),
    both('B4', 400, bytes('{"error":123,"error":"invalid_grant"}')),
    {
      id: 'B5',
      status: 200,
      token: bytes(`${TOKEN_OK},"error":"invalid_grant","error":""}`),
      introspect: bytes('{"active":true,"error":"invalid_grant","error":""}'),
    },
    both('C1', 201, BAD_UTF8),
    both('C2', 400, BAD_UTF8),
    both('C3', 201, bytes('not json')),
    both('C4', 400, bytes('not json')),
  ]

  let cellServer: Server
  let cellOrigin = ''
  let current: ResidualCell = both('none', 500, bytes(''))
  /** The `Authorization` header of every admin request, in order. */
  const adminAuth: string[] = []

  beforeAll(async () => {
    cellServer = createServer((req, res) => {
      req.resume()
      req.on('end', () => {
        const path = new URL(req.url ?? '/', cellOrigin).pathname
        if (path === '/realms/r/.well-known/openid-configuration') {
          res.writeHead(200, { 'content-type': 'application/json' })
          res.end(JSON.stringify(discoveryDocument(`${cellOrigin}/realms/r`)))
          return
        }
        if (path.startsWith('/admin/')) {
          adminAuth.push(req.headers.authorization ?? '(none)')
          res.writeHead(200, { 'content-type': 'application/json' })
          res.end(USER)
          return
        }
        const body = path.endsWith('/protocol/openid-connect/token/introspect')
          ? current.introspect
          : path.endsWith('/protocol/openid-connect/token')
            ? current.token
            : undefined
        if (body === undefined) {
          res.writeHead(404)
          res.end()
          return
        }
        res.writeHead(current.status, {
          'content-type': 'application/json',
          'content-length': String(body.length),
        })
        res.end(body)
      })
    })
    await new Promise<void>((resolve) => cellServer.listen(0, '127.0.0.1', resolve))
    cellOrigin = `http://127.0.0.1:${(cellServer.address() as AddressInfo).port}`
  })

  afterAll(async () => {
    await new Promise<void>((resolve) => cellServer.close(() => resolve()))
  })

  /** Printable ASCII as itself, every other code point as `\u{XXXX}`. */
  const visible = (s: string): string => {
    let out = ''
    for (const ch of s) {
      const cp = ch.codePointAt(0) ?? 0
      out += cp >= 0x20 && cp <= 0x7e ? ch : `\\u{${cp.toString(16).toUpperCase()}}`
    }
    return out
  }
  const classOf = (e: unknown): string =>
    e instanceof Error ? e.constructor.name : `non-Error ${typeof e}`
  const messageOf = (e: unknown): string => (e instanceof Error ? e.message : String(e))
  const codeField = (e: unknown): string => {
    if (typeof e !== 'object' || e === null || !('oauthError' in e)) return 'n/a'
    const value: unknown = (e as { oauthError?: unknown }).oauthError
    return value === undefined || value === null ? 'null' : `"${visible(String(value))}"`
  }
  class CellTimeout extends Error {}
  const within = <T>(p: Promise<T>, ms: number): Promise<T> =>
    new Promise<T>((resolve, reject) => {
      const timer = setTimeout(() => reject(new CellTimeout(`no outcome after ${ms} ms`)), ms)
      p.then(
        (v) => {
          clearTimeout(timer)
          resolve(v)
        },
        (e: unknown) => {
          clearTimeout(timer)
          reject(e)
        },
      )
    })

  /** One lane × cell's outcome — `row` is [outcome, code, message], `used` whether anything in the body was used. */
  interface Recorded {
    readonly row: [string, string, string]
    readonly outcome: string
    readonly used: boolean
  }

  /** One lane × cell. Never throws: a failure of any type is the recorded outcome. */
  async function record(name: string, cell: ResidualCell): Promise<Recorded> {
    current = cell
    adminAuth.length = 0
    let result: { ok: true; value: unknown } | { ok: false; error: unknown }
    const kc = KeycloakClient.create({
      serverUrl: cellOrigin,
      realm: 'r',
      clientId: 'app',
      clientSecret: SECRET,
    })
    try {
      result = { ok: true, value: await within(laneOn(name, kc)(), 15_000) }
    } catch (e) {
      result = { ok: false, error: e }
    } finally {
      try {
        await kc.close()
      } catch {
        // record only
      }
    }
    let fields: [string, string, string]
    if (name === 'admin' && adminAuth.length > 0) {
      const auth = adminAuth[0] ?? ''
      const call = result.ok ? 'ok' : `${classOf(result.error)}: ${messageOf(result.error)}`
      const more = adminAuth.length > 1 ? ` (${adminAuth.length} admin requests)` : ''
      fields = [
        auth === 'Bearer AT-ok' ? 'SUCCESS' : 'ADMIN-SENT-OTHER-TOKEN',
        '-',
        visible(`admin request sent, Authorization=${auth}; call=${call}${more}`),
      ]
    } else if (result.ok) {
      fields =
        name === 'admin'
          ? ['NO-ADMIN-REQUEST', '-', visible(`call resolved ${String(result.value)}`)]
          : [
              'SUCCESS',
              '-',
              visible(
                name === 'introspect'
                  ? `active=${String(result.value)}`
                  : `access_token=${String(result.value)}`,
              ),
            ]
    } else {
      fields = [classOf(result.error), codeField(result.error), visible(messageOf(result.error))]
    }
    const used = name === 'admin' ? adminAuth.length > 0 : result.ok
    return { row: fields, outcome: result.ok || used ? 'SUCCESS' : classOf(result.error), used }
  }

  /** The message with its status number named alike — (C) lets the message differ by it alone. */
  const statusBlind = (message: string, status: number): string =>
    message.split(`HTTP ${status}`).join('HTTP <status>')

  /** Each cell of one lane that misses its target (A · B · C) — none means the lane meets them. */
  function residualWrong(
    name: string,
    rows: ReadonlyMap<string, [string, string, string]>,
  ): string[] {
    const row = (id: string): [string, string, string] => rows.get(id) ?? ['(none)', '', '']
    const wrong: string[] = []
    // (A) the cells a token or introspection lane takes as success — no `error`, a null one, ""
    for (const id of ['A0', 'A5', 'A6']) {
      if (row(id)[0] !== 'SUCCESS')
        wrong.push(`${name} ${id}: ${row(id).join('|')} -- wants SUCCESS`)
    }
    // (A) a 200 whose `error` is a number, an object, an array, a boolean — and (B) a duplicated `error` at any status
    for (const id of ['A1', 'A2', 'A3', 'A4', 'B1', 'B2', 'B3', 'B4', 'B5']) {
      const [outcome, code] = row(id)
      if (outcome !== 'KeycloakAuthError' || code !== 'null')
        wrong.push(`${name} ${id}: ${row(id).join('|')} -- wants KeycloakAuthError, no code`)
    }
    for (const [created, refused] of [
      ['C1', 'C2'],
      ['C3', 'C4'],
    ] as const) {
      const got = row(created)
      const want = row(refused)
      if (
        got[0] !== want[0] ||
        got[1] !== want[1] ||
        statusBlind(got[2], 201) !== statusBlind(want[2], 400)
      )
        wrong.push(`${name} ${created} ${got.join('|')} != ${refused} ${want.join('|')}`)
    }
    // (C) the body that is not UTF-8 carries no code — C1 follows C2 above
    if (row('C2')[1] !== 'null') wrong.push(`${name} C2: ${row('C2').join('|')} -- wants no code`)
    return wrong
  }

  it('meets the residual divergence targets', { timeout: 600_000 }, async () => {
    const wrong: string[] = []
    // The instrument first: a plain HTTP client reads off the wire the exact bytes and status of the cells a serializer
    // could not write — else the cells below would not be measuring what they name.
    for (const cell of CELLS.filter((c) => /^[BC]/.test(c.id))) {
      current = cell
      for (const [endpoint, want] of [
        ['token', cell.token],
        ['token/introspect', cell.introspect],
      ] as const) {
        const r = await fetch(`${cellOrigin}/realms/r/protocol/openid-connect/${endpoint}`, {
          method: 'POST',
        })
        const same = Buffer.from(await r.arrayBuffer()).equals(want)
        if (r.status !== cell.status || !same)
          wrong.push(
            `fake ${cell.id} ${endpoint}: status ${r.status}, bytes ${same ? 'equal' : 'differ'}`,
          )
      }
    }
    // The cells' text is the assertion's message alone — nothing is logged (CodeQL js/clear-text-logging flags a log line
    // built from `oauthError`).
    for (const name of NAMES) {
      const rows = new Map<string, [string, string, string]>()
      for (const cell of CELLS) {
        const recorded = await record(name, cell)
        rows.set(cell.id, recorded.row)
        if (recorded.used && /^B/.test(cell.id)) wrong.push(`${name} ${cell.id}: the body was used`)
      }
      wrong.push(...residualWrong(name, rows))
    }
    expect(wrong, wrong.join('\n')).toEqual([])
  })
})
