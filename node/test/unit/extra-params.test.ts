/**
 * 인가 URL 의 추가 매개변수(`extraParams`) — 등록부 `audit-1218-extensibility` 의 첫 조각.
 *
 * Keycloak 26.6 은 모르는 이름은 무시하고, 같은 이름이 둘이면 — 대소문자만 달라도 — `invalid_request: duplicated
 * parameter` 로 답한다. 그래서 SDK 가 싣는 이름과 답의 모양을 바꾸는 이름은 거부하고, 추가끼리의 겹침도 거부한다.
 * 보통 문자가 아닌 것은 코드 포인트로 만든다.
 */
import { inspect } from 'node:util'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AuthClient } from '../../src/auth.js'
import { defineConfig } from '../../src/config.js'
import { KeycloakConfigError } from '../../src/errors.js'
import type { AuthorizationRequestOptions } from '../../src/index.js'

const REDIRECT = 'https://app.example/cb'
const NAME = 'invalid extra authorization parameter name'
const NOT_A_MAP = 'invalid extra authorization parameters: not a map of names to string values'
const reserved = (name: string): string => `extra authorization parameter not allowed: ${name}`
const duplicate = (name: string): string => `duplicate extra authorization parameter: ${name}`
const badValue = (name: string): string =>
  `invalid value for extra authorization parameter: ${name}`

const LONG_S = String.fromCodePoint(0x17f)
const HIGH = String.fromCharCode(0xd800)
const LOW = String.fromCharCode(0xdc00)

const SDK_NAMES = [
  'response_type',
  'client_id',
  'redirect_uri',
  'scope',
  'state',
  'nonce',
  'code_challenge',
  'code_challenge_method',
]
const RESERVED = [
  ...SDK_NAMES,
  'request',
  'request_uri',
  'response_mode',
  'client_secret',
  'client_assertion',
  'client_assertion_type',
  'code_verifier',
]

function client(): AuthClient {
  return new AuthClient(
    defineConfig({ serverUrl: 'https://kc.example', realm: 'r', clientId: 'c', clientSecret: 's' }),
  )
}

function build(extraParams?: unknown, redirectUri = REDIRECT): URL {
  const options = { extraParams } as AuthorizationRequestOptions
  return new URL(client().createAuthorizationRequest(redirectUri, options).url)
}

function refusal(fn: () => unknown): KeycloakConfigError {
  try {
    fn()
  } catch (e) {
    expect(e).toBeInstanceOf(KeycloakConfigError)
    return e as KeycloakConfigError
  }
  throw new Error('expected a KeycloakConfigError')
}

/** SDK 매개변수 여덟이 한 번씩이고 값이 SDK 의 것이며, 대소문자를 접어도 같은 이름이 둘 없다. */
function expectSdkParameters(url: URL): void {
  const names = [...url.searchParams.keys()]
  expect(new Set(names.map((n) => n.toLowerCase())).size).toBe(names.length)
  for (const name of SDK_NAMES) expect(url.searchParams.getAll(name), name).toHaveLength(1)
  expect(url.searchParams.get('response_type')).toBe('code')
  expect(url.searchParams.get('client_id')).toBe('c')
  expect(url.searchParams.get('redirect_uri')).toBe(REDIRECT)
  expect(url.searchParams.get('scope')).toBe('openid')
  expect(url.searchParams.get('code_challenge_method')).toBe('S256')
}

describe('createAuthorizationRequest extraParams', () => {
  const fetchSpy = vi.fn(() => Promise.reject(new Error('no network in this test')))
  beforeEach(() => vi.stubGlobal('fetch', fetchSpy))
  afterEach(() => {
    vi.unstubAllGlobals()
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  describe('받는 값은 그대로 되풀린다', () => {
    for (const [name, value] of [
      ['login_hint', '김 철수+a@ex.com'],
      ['prompt', 'login'],
      ['kc_idp_hint', 'google'],
      ['max_age', '0'],
      ['claims', '{"id_token":{"acr":null}}'],
      ['ui_locales', 'ko en'],
      ['acr_values', ''],
      ['kc_action', '&state=x#f%41'],
      ['login_hint', `${String.fromCodePoint(0x1f600)} ok`],
      ['approval_prompt', 'auto'],
      ['A.b_c~d-9', 'x'],
      // 객체의 상속 이름과 같은 이름도 보통 이름이다.
      ['constructor', 'x'],
    ] as const) {
      it(`${name}=${JSON.stringify(value)}`, () => {
        const url = build({ [name]: value })
        expect(url.searchParams.getAll(name)).toEqual([value])
        expect([...url.searchParams.keys()]).toHaveLength(SDK_NAMES.length + 1)
        expect(url.hash).toBe('')
        expectSdkParameters(url)
      })
    }

    it('빈 값은 `name=` 이다', () => {
      expect(build({ acr_values: '' }).search).toMatch(/[?&]acr_values=(&|$)/)
    })

    it('여럿을 함께 싣는다', () => {
      const url = build({ login_hint: 'alice', prompt: 'login' })
      expect(url.searchParams.get('login_hint')).toBe('alice')
      expect(url.searchParams.get('prompt')).toBe('login')
      expectSdkParameters(url)
    })

    it('프로토타입 없는 객체도 받는다', () => {
      const params = Object.assign(Object.create(null), { prompt: 'login' }) as unknown
      expect(build(params).searchParams.get('prompt')).toBe('login')
    })
  })

  describe('추가가 없으면 매개변수는 여덟 그대로다', () => {
    for (const [title, request] of [
      ['인자 하나', () => client().createAuthorizationRequest(REDIRECT)],
      ['options undefined', () => client().createAuthorizationRequest(REDIRECT, undefined)],
      ['options {}', () => client().createAuthorizationRequest(REDIRECT, {})],
      ['extraParams {}', () => client().createAuthorizationRequest(REDIRECT, { extraParams: {} })],
      ['extraParams undefined', () => ({ url: build(undefined).href })],
    ] as const) {
      it(title, () => {
        const url = new URL(request().url)
        expect([...url.searchParams.keys()]).toEqual(SDK_NAMES)
        expectSdkParameters(url)
      })
    }
  })

  describe('SDK 가 정하는 이름은 대소문자와 무관하게 거부한다', () => {
    for (const name of [
      ...RESERVED,
      ...RESERVED.map((n) => n.toUpperCase()),
      'Client_Id',
      'STATE',
      'Redirect_Uri',
    ]) {
      it(name, () => {
        expect(refusal(() => build({ [name]: 'x' })).message).toBe(reserved(name))
      })
    }
  })

  describe('이름이 아닌 것은 이름을 인용하지 않고 거부한다', () => {
    for (const name of [
      '',
      'a b',
      'a=b',
      'a&b',
      `${LONG_S}tate`,
      'state\n',
      'prompt\n',
      '\nprompt',
      'login_hint%00',
      'claims[]',
      'é',
    ]) {
      it(JSON.stringify(name), () => {
        expect(refusal(() => build({ [name]: 'x' })).message).toBe(NAME)
      })
    }
  })

  it('대소문자만 다른 추가 둘은 뒤의 것을 거부한다', () => {
    expect(refusal(() => build({ prompt: 'login', PROMPT: 'none' })).message).toBe(
      duplicate('PROMPT'),
    )
    expect(refusal(() => build({ Prompt: 'login', prompt: 'none' })).message).toBe(
      duplicate('prompt'),
    )
  })

  describe('문자열이 아니거나 UTF-8 로 못 쓰는 값은 거부한다', () => {
    for (const [title, value] of [
      ['null', null],
      ['undefined', undefined],
      ['number', 0],
      ['boolean', true],
      ['array', ['login']],
      ['object', { toString: () => 'login' }],
      ['String object', new String('login')],
      ['symbol', Symbol('login')],
      ['lone high surrogate', `a${HIGH}b`],
      ['lone low surrogate', `a${LOW}`],
      ['reversed pair', LOW + HIGH],
    ] as const) {
      it(title, () => {
        expect(refusal(() => build({ login_hint: value })).message).toBe(badValue('login_hint'))
      })
    }
  })

  describe('맵이 아닌 것은 거부한다', () => {
    class Params {
      prompt = 'login'
    }
    for (const [title, value] of [
      ['null', null],
      ['string', 'prompt=login'],
      ['number', 1],
      ['array', [['prompt', 'login']]],
      ['Map', new Map([['prompt', 'login']])],
      ['URLSearchParams', new URLSearchParams('prompt=login')],
      ['class instance', new Params()],
      ['function', () => ({ prompt: 'login' })],
    ] as const) {
      it(title, () => {
        expect(refusal(() => build(value)).message).toBe(NOT_A_MAP)
      })
    }

    for (const options of [null, 'prompt=login', 1]) {
      it(`options ${JSON.stringify(options)}`, () => {
        const e = refusal(() =>
          client().createAuthorizationRequest(REDIRECT, options as AuthorizationRequestOptions),
        )
        expect(e.message).toBe(NOT_A_MAP)
      })
    }
  })

  describe('순서 — redirect_uri, 다음에 항목마다 이름 · 예약 · 겹침 · 값', () => {
    for (const [title, message, fn] of [
      [
        'redirect_uri 가 먼저',
        'invalid redirect_uri: Invalid URL',
        () => build({ state: 'x' }, 'cb'),
      ],
      ['예약이 값보다 먼저', reserved('state'), () => build({ state: null })],
      ['이름이 값보다 먼저', NAME, () => build({ 'a b': null })],
      ['겹침이 값보다 먼저', duplicate('PROMPT'), () => build({ prompt: 'x', PROMPT: null })],
      [
        '앞 항목의 값이 뒤 항목의 이름보다 먼저',
        badValue('prompt'),
        () => build({ prompt: null, 'a b': 'x' }),
      ],
    ] as const) {
      it(title, () => {
        expect(refusal(fn).message).toBe(message)
      })
    }
  })

  it('거부는 값을 어디에도 싣지 않는다', () => {
    const canary = 'CANARY-7d1f-secret'
    const refused = [
      { client_secret: canary },
      { 'a b': canary },
      { prompt: 'login', PROMPT: canary },
      { login_hint: canary + HIGH },
      { login_hint: [canary] },
      { login_hint: { canary } },
      canary,
    ]
    for (const params of refused) {
      const e = refusal(() => build(params))
      expect(e.cause).toBeUndefined()
      const shown = [
        String(e),
        e.stack,
        JSON.stringify(e),
        inspect(e, { depth: Infinity, showHidden: true }),
      ].join('\n')
      expect(shown).not.toContain(canary)
    }
  })
})
