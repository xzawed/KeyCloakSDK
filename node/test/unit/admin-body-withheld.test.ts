/**
 * Admin 오류 본문 — 보낸 Bearer 를 담은 서버 문구는 싣지 않는다(등록부 `error-message-surface-unspecified` 의 server-body 갈래).
 *
 * 수정 전(main 94d5d6a4): 파사드의 4xx · 5xx 는 서버 본문의 `errorMessage ?? error` 를 메시지에, `error` 다음 `errorMessage`
 * 를 원인(`scrubCause` 의 사본 — 메시지 · 스택)에 그대로 실었다(`src/admin/call.ts` · `src/admin/http.ts` 의 `reject`). 요청의
 * `Authorization: Bearer <보낸 값>` 을 되읊는 서버(또는 그 앞의 프록시)는 그 토큰을 SDK 오류의 메시지 · 원인 · 스택에 넣었고,
 * CR · LF 가 든 문구도 그대로 실었다(실측: `HTTP 500: boom\rforged-cr`).
 *
 * 규칙(서버 문구를 싣는 SDK 들이 같이 따르는 규칙 — 메시지 언어 .NET · Go · Node 는 CR/LF 도): 실린 서버 문구가
 * 그 요청이 보낸 Bearer(`Bearer ` 뒤의 값 그대로 — 나중에 공급자를 다시 읽은 값이 아니다)를 대소문자를 가려 부분
 * 문자열로 담거나 CR · LF 를 담으면, 그 자리에 고정 문구 `response body withheld` 가 들어가고 메시지 모양은 그대로다
 * (403 · 404 · 409 는 그 문구 그대로, 그 밖은 `HTTP <상태>: ` 머리). 그때 오류에서 닿는 어떤 텍스트(메시지 · 문자열화 ·
 * `inspect` · 원인 사슬의 메시지와 스택 · 필드)에도 보낸 값과 그 문구가 없다. 아니면 오늘과 바이트 하나 다르지 않다(대조군).
 *
 * ⚠️ 토큰을 찍지 않는다 — 단언은 `includes` 의 참거짓이고, 메시지를 비교할 때는 보낸 값을 `***` 로 가린 문자열로 비교한다.
 */
import { inspect } from 'node:util'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import {
  AdminClient,
  defineConfig,
  KeycloakAdminError,
  KeycloakClient,
  KeycloakConflictError,
  KeycloakForbiddenError,
  KeycloakNotFoundError,
  type TokenProvider,
} from '../../src/index.js'
import { startFakeIdp, tokenResponse, type FakeIdp } from './fake-idp.js'

const WITHHELD = 'response body withheld'
/** 가짜 IdP 의 토큰 엔드포인트가 내주는 액세스 토큰 — 파사드가 `Authorization: Bearer` 로 보내는 값. */
const SENT = 'sent-Bearer.7Qx_9zK-withheld~probe'

/** 보낸 값을 가린 문자열 — 실패 메시지에 토큰이 찍히지 않게 비교는 늘 이것으로 한다. */
function shown(text: string, secret = SENT): string {
  return text.split(secret).join('***')
}

/** 오류에서 닿는 텍스트 전부 — 문자열화 · `inspect`(숨은 필드까지) · JSON · 원인 사슬 각각의 메시지 · 스택 · 자기 필드. */
function reachable(e: unknown): string {
  const parts: string[] = [
    String(e),
    inspect(e, { depth: Infinity, showHidden: true }),
    JSON.stringify(e) ?? '',
  ]
  let cur: unknown = e
  for (let i = 0; i < 16 && cur instanceof Error; i += 1) {
    parts.push(cur.message, String(cur.stack))
    const own = cur as unknown as Record<string, unknown>
    for (const key of Object.getOwnPropertyNames(cur))
      parts.push(inspect(own[key], { depth: Infinity }))
    cur = cur.cause
  }
  return parts.join('\n')
}

/** 실패 메시지용 — 클래스와 원인 사슬의 이름 · 메시지(보낸 값은 가린다). */
function explain(e: unknown): string {
  const parts: string[] = []
  let cur: unknown = e
  for (let i = 0; i < 16 && cur instanceof Error; i += 1) {
    parts.push(`${cur.constructor.name}(${cur.name}): ${shown(cur.message)}`)
    cur = cur.cause
  }
  return parts.length === 0 ? `non-Error ${typeof e}` : parts.join(' <- ')
}

type Op = readonly [string, (a: AdminClient) => Promise<unknown>]

/** 파사드의 요청 꼴 다섯 — 단건 GET(`readOne`) · 목록(`read`) · 생성(`posted`) · 갱신 PUT · 삭제 DELETE(`write`). */
const OPS: readonly Op[] = [
  ['users.get', (a) => a.users.get('u1')],
  ['users.search', (a) => a.users.search('alice')],
  ['users.create', (a) => a.users.create({ username: 'alice' })],
  ['users.update', (a) => a.users.update('u1', { firstName: 'A' })],
  ['users.delete', (a) => a.users.delete('u1')],
]

async function failure(run: () => Promise<unknown>): Promise<unknown> {
  return run().then(
    () => new Error('the call succeeded'),
    (e: unknown) => e,
  )
}

let idp: FakeIdp
let kc: KeycloakClient
let admin: AdminClient

beforeAll(async () => {
  idp = await startFakeIdp()
  idp.token = { head: tokenResponse(SENT) }
  kc = KeycloakClient.create({
    serverUrl: idp.origin,
    realm: 'r',
    clientId: 'c',
    clientSecret: 's',
  })
  admin = await kc.admin()
  // 전제 — 파사드가 보내는 Bearer 가 그 값이다(아니면 「보낸 값을 되읊는」 본문을 잰 것이 아니다).
  idp.admin = { status: 200, head: '[]' }
  await admin.users.search('x')
  expect(idp.last.adminAuthorization === `Bearer ${SENT}`).toBe(true)
})

afterAll(async () => {
  await kc.close()
  await idp.close()
})

/** 막힌 칸 — 상태 · 본문(본문의 SENT 자리는 `{sent}`) · 기대 클래스 · 기대 메시지 · 닿으면 안 되는 문구 조각. */
interface Withheld {
  readonly name: string
  readonly status: number
  readonly body: string
  readonly cls: typeof KeycloakAdminError
  readonly message: string
  readonly fragment: string
}

const BEARER_ECHO: readonly Withheld[] = [
  {
    name: '400 errorMessage 가 보낸 Bearer 를 되읊는다',
    status: 400,
    body: JSON.stringify({ errorMessage: `bad token ${SENT}` }),
    cls: KeycloakAdminError,
    message: `HTTP 400: ${WITHHELD}`,
    fragment: 'bad token',
  },
  {
    name: '409 errorMessage 가 보낸 Bearer 를 되읊는다',
    status: 409,
    body: JSON.stringify({ errorMessage: `conflict for ${SENT}` }),
    cls: KeycloakConflictError,
    message: WITHHELD,
    fragment: 'conflict for',
  },
  {
    name: '404 error 가 보낸 Bearer 그 자체다',
    status: 404,
    body: JSON.stringify({ error: SENT }),
    cls: KeycloakNotFoundError,
    message: WITHHELD,
    fragment: SENT,
  },
  // 메시지는 errorMessage 가, 원인은 error 가 먼저다 — 원인만 실을 문구가 되읊어도 막힌다(원인 사슬도 닿는 텍스트다).
  {
    name: '403 error 만 보낸 Bearer 를 담는다(errorMessage 는 멀쩡하다)',
    status: 403,
    body: JSON.stringify({ errorMessage: 'forbidden', error: `echo:${SENT}:echo` }),
    cls: KeycloakForbiddenError,
    message: WITHHELD,
    fragment: 'echo:',
  },
  {
    name: '503 errorMessage 가 보낸 Bearer 를 머리 · 꼬리 없이 감싼다',
    status: 503,
    body: JSON.stringify({ errorMessage: `x${SENT}y` }),
    cls: KeycloakAdminError,
    message: `HTTP 503: ${WITHHELD}`,
    fragment: 'x***y',
  },
]

const CR_LF: readonly Withheld[] = [
  {
    name: '400 errorMessage 에 CR LF',
    status: 400,
    body: JSON.stringify({ errorMessage: 'line one\r\nforged: line two' }),
    cls: KeycloakAdminError,
    message: `HTTP 400: ${WITHHELD}`,
    fragment: 'forged: line two',
  },
  {
    name: '409 errorMessage 에 LF 만',
    status: 409,
    body: JSON.stringify({ errorMessage: 'exists\nforged-lf' }),
    cls: KeycloakConflictError,
    message: WITHHELD,
    fragment: 'forged-lf',
  },
  {
    name: '500 error 에 CR 만',
    status: 500,
    body: JSON.stringify({ error: 'boom\rforged-cr' }),
    cls: KeycloakAdminError,
    message: `HTTP 500: ${WITHHELD}`,
    fragment: 'forged-cr',
  },
  // 원인만 실을 문구(error)에 개행이 있다 — 메시지(errorMessage)는 멀쩡해도 원인의 메시지 · 스택이 그 줄을 싣는다.
  {
    name: '404 error 에만 LF(errorMessage 는 멀쩡하다)',
    status: 404,
    body: JSON.stringify({ errorMessage: 'Could not find user', error: 'a\nforged-cause' }),
    cls: KeycloakNotFoundError,
    message: WITHHELD,
    fragment: 'forged-cause',
  },
]

/**
 * 단건 GET 의 404 는 본문을 싣지 않는 부재다(`readOne` → `requireFound` 의 SDK 문구) — 오늘도 그렇고 막을 문구가 없다.
 * 그 칸의 기대 메시지 · 그 밖은 `undefined`.
 */
function absentGet(status: number, op: string): string | undefined {
  return status === 404 && op === 'users.get' ? 'User not found: u1' : undefined
}

function expectWithheld(e: unknown, c: Withheld, op: string): void {
  const where = `${c.name} · ${op}`
  expect(e instanceof c.cls && e.constructor === c.cls, `${where}: class ${explain(e)}`).toBe(true)
  const err = e as KeycloakAdminError
  expect(shown(err.message), where).toBe(absentGet(c.status, op) ?? c.message)
  expect(err.status, where).toBe(c.status)
  const text = reachable(e)
  expect(text.includes(SENT), `${where}: the sent bearer is reachable`).toBe(false)
  expect(text.includes(c.fragment), `${where}: the withheld text is reachable`).toBe(false)
}

describe('(a) 보낸 Bearer 를 되읊는 4xx · 5xx 본문 — 그 자리에 고정 문구', () => {
  for (const c of BEARER_ECHO) {
    for (const [op, run] of OPS) {
      it(`${c.name} · ${op}`, async () => {
        idp.admin = { status: c.status, head: c.body }
        expectWithheld(await failure(() => run(admin)), c, op)
      })
    }
  }
})

describe('(c) CR · LF 가 든 본문 — 토큰이 없어도 막힌다', () => {
  for (const c of CR_LF) {
    for (const [op, run] of OPS) {
      it(`${c.name} · ${op}`, async () => {
        idp.admin = { status: c.status, head: c.body }
        expectWithheld(await failure(() => run(admin)), c, op)
      })
    }
  }
})

describe('(b) JSON 이 아닌(또는 객체가 아닌) 5xx 본문 — 오늘도 본문을 싣지 않는다(고정)', () => {
  const cases: ReadonlyArray<readonly [string, number, string]> = [
    ['500 평문', 500, `upstream rejected Bearer ${SENT}`],
    ['502 JSON 문자열', 502, JSON.stringify(`Bearer ${SENT}`)],
  ]
  for (const [name, status, body] of cases) {
    for (const [op, run] of OPS) {
      it(`${name} · ${op}`, async () => {
        idp.admin = { status, head: body }
        const e = await failure(() => run(admin))
        expect(e instanceof KeycloakAdminError && e.constructor === KeycloakAdminError).toBe(true)
        expect(shown((e as Error).message)).toBe(
          `HTTP ${status}: Unable to determine error message.`,
        )
        expect(reachable(e).includes(SENT), 'the sent bearer is reachable').toBe(false)
      })
    }
  }
})

describe('(e) 대조군 — 막히지 않는 본문은 오늘과 같다', () => {
  const cases: ReadonlyArray<
    readonly [string, number, string, typeof KeycloakAdminError, string, string]
  > = [
    [
      '409 사용자 중복',
      409,
      JSON.stringify({ errorMessage: 'User exists with same username' }),
      KeycloakConflictError,
      'User exists with same username',
      'User exists with same username',
    ],
    [
      '400 둘 다(메시지는 errorMessage · 원인은 error)',
      400,
      JSON.stringify({ errorMessage: 'Invalid', error: 'invalid_request' }),
      KeycloakAdminError,
      'HTTP 400: Invalid',
      'invalid_request',
    ],
    // 보낸 값이 아닌 토큰 모양 · 대소문자만 다른 값 — 대소문자를 가린 부분 문자열 비교라 막지 않는다.
    [
      '400 다른 토큰',
      400,
      JSON.stringify({ errorMessage: 'bad token other-token.abc' }),
      KeycloakAdminError,
      'HTTP 400: bad token other-token.abc',
      'bad token other-token.abc',
    ],
    [
      '400 대문자로 바꾼 보낸 값',
      400,
      JSON.stringify({ errorMessage: `bad token ${SENT.toUpperCase()}` }),
      KeycloakAdminError,
      `HTTP 400: bad token ${SENT.toUpperCase()}`,
      `bad token ${SENT.toUpperCase()}`,
    ],
    // 보낸 값의 앞부분만 — 전부가 아니면 막지 않는다.
    [
      '400 보낸 값의 앞부분',
      400,
      JSON.stringify({ errorMessage: `bad token ${SENT.slice(0, 10)}` }),
      KeycloakAdminError,
      `HTTP 400: bad token ${SENT.slice(0, 10)}`,
      `bad token ${SENT.slice(0, 10)}`,
    ],
    [
      '404 error',
      404,
      JSON.stringify({ error: 'Could not find user' }),
      KeycloakNotFoundError,
      'Could not find user',
      'Could not find user',
    ],
  ]
  for (const [name, status, body, cls, message, causeMessage] of cases) {
    for (const [op, run] of OPS) {
      it(`${name} · ${op}`, async () => {
        idp.admin = { status, head: body }
        const e = await failure(() => run(admin))
        expect(e instanceof cls && e.constructor === cls).toBe(true)
        const err = e as KeycloakAdminError
        const absent = absentGet(status, op)
        expect(shown(err.message)).toBe(absent ?? message)
        expect(err.status).toBe(status)
        if (absent === undefined) {
          const cause = err.cause as Error
          expect(cause.name).toBe('Error')
          expect(shown(cause.message)).toBe(causeMessage)
        } else {
          expect(err.cause).toBeUndefined()
        }
        expect(reachable(e).includes(SENT), 'the sent bearer is reachable').toBe(false)
      })
    }
  }
})

describe('보낸 값은 그 요청의 것이다 — 뒤에 공급자를 다시 읽은 값이 아니다', () => {
  /** 부를 때마다 다음 토큰을 주는 공급자 — 생성의 확보 · 요청 · (그 뒤에 읽는다면) 셋째가 모두 다르다. */
  function rotating(tokens: readonly string[]): TokenProvider {
    let i = 0
    return {
      getAccessToken: () => Promise.resolve(tokens[Math.min(i++, tokens.length - 1)] as string),
    }
  }
  const WARM = 'rotate-warm.aaa'
  const ON_WIRE = 'rotate-on-wire.bbb'
  const AFTER = 'rotate-after.ccc'
  const config = (): ReturnType<typeof defineConfig> =>
    defineConfig({ serverUrl: idp.origin, realm: 'r', clientId: 'c', clientSecret: 's' })

  it('본문이 그 요청의 Bearer 를 되읊으면 막는다(공급자는 그 뒤 다른 값을 준다)', async () => {
    const a = await AdminClient.create(config(), rotating([WARM, ON_WIRE, AFTER]))
    idp.admin = { status: 400, head: JSON.stringify({ errorMessage: `bad token ${ON_WIRE}` }) }
    const e = await failure(() => a.users.get('u1'))
    expect(idp.last.adminAuthorization === `Bearer ${ON_WIRE}`).toBe(true)
    expect(shown((e as Error).message, ON_WIRE)).toBe(`HTTP 400: ${WITHHELD}`)
    expect(reachable(e).includes(ON_WIRE)).toBe(false)
  })

  it('본문이 그 요청이 보내지 않은 값을 담으면 오늘처럼 싣는다', async () => {
    const a = await AdminClient.create(config(), rotating([WARM, ON_WIRE, AFTER]))
    idp.admin = { status: 400, head: JSON.stringify({ errorMessage: `bad token ${AFTER}` }) }
    const e = await failure(() => a.users.get('u1'))
    expect((e as Error).message).toBe(`HTTP 400: bad token ${AFTER}`)
  })
})
