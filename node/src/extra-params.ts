import { KeycloakConfigError } from './errors.js'

/** Options of `createAuthorizationRequest`. */
export interface AuthorizationRequestOptions {
  /**
   * Extra parameters for the authorization URL, name to value: `login_hint`, `prompt`, `kc_idp_hint`, `ui_locales`,
   * `acr_values`, `max_age`, `claims`, `kc_action`, … Each value is percent-encoded and otherwise sent as given; an empty
   * value is sent as `name=`.
   *
   * A `KeycloakConfigError` refuses a name that is not one or more of `A-Z a-z 0-9 . _ ~ -`, a name the SDK sets itself
   * or that would change how the answer comes back or leak a secret (`state`, `redirect_uri`, `response_mode`,
   * `client_secret`, …), a name given twice, and a value that is not a well-formed string. Names are compared ignoring
   * case, as Keycloak does. The error never quotes a value.
   */
  extraParams?: Readonly<Record<string, string>>
}

const NAME = /^[A-Za-z0-9._~-]+$/

// SDK 가 싣는 여덟, 요청을 통째로 갈아 끼우는 둘(request · request_uri), 답의 자리를 옮기는 response_mode, 그리고 URL 에 실으면
// 새기만 하는 비밀 넷(Keycloak 26.6 은 조용히 무시한다). 아홉 언어가 같은 목록이다.
const RESERVED: ReadonlySet<string> = new Set([
  'response_type',
  'client_id',
  'redirect_uri',
  'scope',
  'state',
  'nonce',
  'code_challenge',
  'code_challenge_method',
  'request',
  'request_uri',
  'response_mode',
  'client_secret',
  'client_assertion',
  'client_assertion_type',
  'code_verifier',
])

/**
 * The extra parameters of an authorization request, checked entry by entry in the given order: name, reserved, duplicate,
 * value. Anything refused is a `KeycloakConfigError` that carries neither the value nor a cause.
 *
 * It lives outside `auth.ts` for the same reason as `redirectUrl`: `auth.ts` is excluded from unit coverage.
 */
export function extraParameters(
  options: AuthorizationRequestOptions | undefined,
): ReadonlyArray<readonly [string, string]> {
  if (options === undefined) return []
  if (typeof options !== 'object' || options === null) throw notAMap()
  const params: unknown = options.extraParams
  if (params === undefined) return []
  if (!isPlainObject(params)) throw notAMap()

  const seen = new Set<string>()
  const checked: Array<readonly [string, string]> = []
  for (const [name, value] of Object.entries(params)) {
    if (!NAME.test(name)) {
      throw new KeycloakConfigError('invalid extra authorization parameter name')
    }
    // 이름은 이미 ASCII 뿐이라 toLowerCase 는 ASCII 접기다(로캘을 보지 않는다).
    const folded = name.toLowerCase()
    if (RESERVED.has(folded)) {
      throw new KeycloakConfigError(`extra authorization parameter not allowed: ${name}`)
    }
    if (seen.has(folded)) {
      throw new KeycloakConfigError(`duplicate extra authorization parameter: ${name}`)
    }
    // 홀로 선 서로게이트는 URLSearchParams 가 말없이 U+FFFD 로 바꾼다 — 준 값과 다른 값이 나간다.
    if (typeof value !== 'string' || !value.isWellFormed()) {
      throw new KeycloakConfigError(`invalid value for extra authorization parameter: ${name}`)
    }
    seen.add(folded)
    checked.push([name, value])
  }
  return checked
}

function notAMap(): KeycloakConfigError {
  return new KeycloakConfigError(
    'invalid extra authorization parameters: not a map of names to string values',
  )
}

// `Map` · `URLSearchParams` 는 자기 열거 속성이 없어 말없이 버려진다 — 평범한 객체(프로토타입이 없거나 그 끝인 것, 다른 realm
// 의 것도)만 받는다.
function isPlainObject(value: unknown): value is Record<string, unknown> {
  if (typeof value !== 'object' || value === null) return false
  const proto: unknown = Object.getPrototypeOf(value)
  return proto === null || Object.getPrototypeOf(proto) === null
}
