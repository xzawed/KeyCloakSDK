import { createPrivateKey, randomUUID, type KeyObject } from 'node:crypto'
import { SignJWT } from 'jose'
import { KeycloakAuthError, KeycloakConfigError } from './errors.js'

/**
 * `private_key_jwt` client authentication (RFC 7523 §2.2, OIDC Core §9) as stored in a validated configuration — the
 * PEM is parsed once, by `defineConfig` (and the revalidation of `new AuthClient` · `AdminClient.create`), and is not
 * kept: the parsed key lives outside the object, so no dump of the configuration can show it.
 */
export interface ConfiguredPrivateKeyJwt {
  readonly method: 'private_key_jwt'
  /** The JWS algorithm the client assertion is signed with (default `RS256`). */
  readonly algorithm: string
  /** The `kid` header of the client assertion; unset sends none. */
  readonly keyId?: string
}

// 아홉 언어가 같은 허용 목록 · 같은 순서다(메시지가 그대로 싣는다).
const ALGORITHMS: readonly string[] = [
  'RS256',
  'RS384',
  'RS512',
  'PS256',
  'PS384',
  'PS512',
  'ES256',
  'ES384',
]
// ES* 는 곡선이 알고리즘에 묶인다(RFC 7518 §3.4). Node 의 `namedCurve` 는 OpenSSL 이름이다.
const EC_CURVES: Readonly<Record<string, string>> = {
  ES256: 'prime256v1',
  ES384: 'secp384r1',
}
const PKCS8_BEGIN = '-----BEGIN PRIVATE KEY-----'
const PKCS8_END = '-----END PRIVATE KEY-----'
const ASSERTION_TYPE = 'urn:ietf:params:oauth:client-assertion-type:jwt-bearer'

const ALGORITHM_MESSAGE = `private_key_jwt algorithm must be one of ${ALGORITHMS.join(', ')}`
const PEM_MESSAGE =
  'private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)'
const SIGN_MESSAGE = 'private_key_jwt client assertion could not be signed'

/**
 * 검증한 설정 값 → 파싱한 키. 키를 설정 객체 밖에 두어 `JSON.stringify` · `util.inspect`(showHidden 포함) 어디에도 닿지
 * 않게 한다. 이 모듈만 채우므로 여기 있는 값은 이 모듈이 검사를 통과시킨 것이다 — 재검증(`revalidate`)은 그 값을 그대로
 * 돌려준다(PEM 은 이미 버렸다).
 */
const KEYS = new WeakMap<object, KeyObject>()

/**
 * 규칙 2 — PEM 표지가 정확히 PKCS#8(`BEGIN PRIVATE KEY`) 하나인 문자열만. `createPrivateKey` 는 PKCS#1 · SEC1 도 받으므로 표지로
 * 먼저 거른다. 실패는 원인 없이 같은 메시지다 — 입력의 어떤 조각도 되울리지 않는다.
 */
function pkcs8KeyOf(value: unknown): KeyObject {
  if (typeof value !== 'string') throw new KeycloakConfigError(PEM_MESSAGE)
  const pem = value.trim()
  if (
    !pem.startsWith(PKCS8_BEGIN) ||
    !pem.endsWith(PKCS8_END) ||
    pem.indexOf('-----BEGIN', 1) !== -1 ||
    // `createPrivateKey` 는 첫 블록만 읽는다 — 끝 표지가 마지막 한 번뿐이어야 뒤에 붙은 글자가 없다.
    pem.indexOf('-----END') !== pem.length - PKCS8_END.length
  ) {
    throw new KeycloakConfigError(PEM_MESSAGE)
  }
  try {
    return createPrivateKey({ key: pem, format: 'pem' })
  } catch {
    throw new KeycloakConfigError(PEM_MESSAGE)
  }
}

/** 규칙 3 — RS*·PS* 는 RSA, ES* 는 알고리즘의 곡선. */
function keyMatches(algorithm: string, key: KeyObject): boolean {
  const curve = EC_CURVES[algorithm]
  if (curve === undefined) return key.asymmetricKeyType === 'rsa'
  return key.asymmetricKeyType === 'ec' && key.asymmetricKeyDetails?.namedCurve === curve
}

/**
 * `{ method: 'private_key_jwt', privateKeyPem, algorithm?, keyId? }` 를 검사해 얼린 설정 값을 만든다. 규칙 순서는 아홉 언어
 * 공통이다(여러 규칙을 어기는 값은 첫 규칙의 메시지): 1 알고리즘 · 2 PKCS#8 PEM · 3 키 종류 · 4 RSA 2048 비트 · 5 빈 keyId.
 * 이 모듈이 만든 값(재검증)은 그대로 돌려준다. `undefined` · `null` 인 algorithm · keyId 는 미지정이다.
 *
 * @internal
 */
export function privateKeyJwtOf(value: Record<string, unknown>): ConfiguredPrivateKeyJwt {
  if (KEYS.has(value)) return value as unknown as ConfiguredPrivateKeyJwt
  const algorithm = value.algorithm ?? 'RS256'
  if (typeof algorithm !== 'string' || !ALGORITHMS.includes(algorithm)) {
    throw new KeycloakConfigError(ALGORITHM_MESSAGE)
  }
  const key = pkcs8KeyOf(value.privateKeyPem)
  if (!keyMatches(algorithm, key)) {
    throw new KeycloakConfigError(`private_key_jwt key does not match algorithm ${algorithm}`)
  }
  if (key.asymmetricKeyType === 'rsa' && (key.asymmetricKeyDetails?.modulusLength ?? 0) < 2048) {
    throw new KeycloakConfigError('private_key_jwt RSA key must be at least 2048 bits')
  }
  const keyId = value.keyId ?? undefined
  if (keyId !== undefined && typeof keyId !== 'string') {
    throw new KeycloakConfigError('private_key_jwt keyId must be a string')
  }
  if (keyId === '') throw new KeycloakConfigError('private_key_jwt keyId must not be empty')
  const out: ConfiguredPrivateKeyJwt = Object.freeze(
    keyId === undefined
      ? { method: 'private_key_jwt' as const, algorithm }
      : { method: 'private_key_jwt' as const, algorithm, keyId },
  )
  KEYS.set(out, key)
  return out
}

/**
 * 요청마다 새 client assertion 을 서명해 폼에 싣는다 — `client_id`(설정값) · `client_assertion_type` · `client_assertion`
 * 셋을 `set`(덮어쓰기)으로. 클레임은 정확히 iss = sub = clientId, aud = `audience`(검증기가 `iss` 로 기대하는 realm issuer 한
 * 문자열 — frontendUrl 이 있으면 그쪽), jti(UUIDv4 · 122 비트), iat(지금, 정수 초), exp = iat + 60. 헤더는 alg 와 설정한
 * kid 뿐(typ 를 더하지 않는다). openid-client 의 `PrivateKeyJwt` 를 쓰지 않는 까닭: 그것은 `nbf` 를 더하고(실측 6.9.1 ·
 * oauth4webapi 3.8.9 `clientAssertionPayload`) 손으로 짓는 logout 요청에는 닿지 않는다 — 한 자리에서 서명해 둘이 같다.
 *
 * 서명 실패(검사를 지난 키라 일어나지 않아야 한다 · 이 모듈이 검사하지 않은 값)는 원인 없는 {@link KeycloakAuthError} 다 —
 * 키 자료를 어디에도 싣지 않는다. 실패하면 폼을 건드리지 않는다.
 *
 * @internal
 */
export async function clientAssertionFields(
  body: URLSearchParams,
  auth: ConfiguredPrivateKeyJwt,
  clientId: string,
  audience: string,
): Promise<void> {
  const iat = Math.floor(Date.now() / 1000)
  const header =
    auth.keyId === undefined ? { alg: auth.algorithm } : { alg: auth.algorithm, kid: auth.keyId }
  let jwt: string
  try {
    jwt = await new SignJWT({
      iss: clientId,
      sub: clientId,
      aud: audience,
      jti: randomUUID(),
      iat,
      exp: iat + 60,
    })
      .setProtectedHeader(header)
      .sign(KEYS.get(auth) as KeyObject)
  } catch {
    throw new KeycloakAuthError(SIGN_MESSAGE)
  }
  body.set('client_id', clientId)
  body.set('client_assertion_type', ASSERTION_TYPE)
  body.set('client_assertion', jwt)
}
