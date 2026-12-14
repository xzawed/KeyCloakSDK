/**
 * `exchangeCode` 의 id_token **서명** 검증 — 실서버로는 만들 수 없는 거부 경로라 여기서 잰다.
 *
 * 위조 RS256 id_token(JWKS 의 `k1` 과 kid 만 같고 키는 다르다, nonce 는 맞다)은 Keycloak 이 발급할 수 없다.
 * 통합 테스트(`test/integration/code-exchange.it.test.ts`)의 서명 음성은 HS256 토큰뿐이라, RS256 에서만
 * 검증을 건너뛰는 구현은 거기서 초록이다(python 파일럿의 Grok 레그가 찾은 틈) — 그래서 이 파일이 따로 있다.
 *
 * ⚠️ `auth.test.ts` 는 openid-client 를 **목킹**한다 — 그 파일로는 서명도 nonce 도 실제로 검사되지 않는다.
 * 이 파일은 목 없이 진짜 openid-client 를 로컬 가짜 IdP(token·certs)에 붙인다.
 *
 * ⚠️ 이 파일이 처음 섰을 때 위조 토큰은 **수락됐다** — openid-client v6 는 토큰 엔드포인트가 준 id_token 의
 * 서명을 `enableNonRepudiationChecks` 없이는 보지 않는다(OIDC Core §3.1.3.7). `exchangeCode` 가 nonce 를 받으면
 * id_token 을 SDK `JwtValidator` 에 태워 고쳤다. 같은 가짜 IdP 로 도는 대조군 둘(정상 서명 수락 · nonce 불일치
 * 거부)이 이 파일의 거부가 설정 고장 때문이 아님을 보인다.
 */
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { exportJWK, generateKeyPair, SignJWT, type CryptoKey } from 'jose'
import { KeycloakAuthError, KeycloakClient, KeycloakTokenValidationError } from '../../src/index.js'

const NONCE = 'server-nonce'
const CLIENT_ID = 'c'

interface Idp {
  readonly origin: string
  idToken: string
  /** `/certs` 요청 수 — JWKS 저장소가 하나인지 재는 계수기. */
  certsHits: number
  close(): Promise<void>
}

async function startIdp(jwks: unknown): Promise<Idp> {
  const json = (res: ServerResponse, body: unknown): void => {
    res.writeHead(200, { 'content-type': 'application/json' })
    res.end(JSON.stringify(body))
  }
  const route = (req: IncomingMessage, res: ServerResponse): void => {
    const path = new URL(req.url ?? '/', idp.origin).pathname
    if (path === '/realms/r/protocol/openid-connect/token') {
      return json(res, {
        access_token: 'access',
        token_type: 'Bearer',
        expires_in: 300,
        refresh_token: 'refresh',
        ...(idp.idToken === '' ? {} : { id_token: idp.idToken }),
      })
    }
    if (path === '/realms/r/protocol/openid-connect/certs') {
      idp.certsHits += 1
      return json(res, jwks)
    }
    res.writeHead(404).end()
  }
  const server = createServer((req, res) => {
    req.on('end', () => route(req, res))
    req.resume()
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const idp: Idp = {
    origin: `http://127.0.0.1:${(server.address() as AddressInfo).port}`,
    idToken: '',
    certsHits: 0,
    close: () =>
      new Promise<void>((resolve) => {
        server.closeAllConnections()
        server.close(() => resolve())
      }),
  }
  return idp
}

let idp: Idp
let signed: CryptoKey
let forger: CryptoKey

beforeAll(async () => {
  const published = await generateKeyPair('RS256')
  signed = published.privateKey
  forger = (await generateKeyPair('RS256')).privateKey
  const jwk = { ...(await exportJWK(published.publicKey)), kid: 'k1', alg: 'RS256', use: 'sig' }
  idp = await startIdp({ keys: [jwk] })
})

afterAll(async () => {
  await idp.close()
})

/**
 * JWKS 의 `k1` 로 보이는 RS256 id_token — `key` 가 실제 서명 키다. Keycloak 의 id_token 처럼 typ "ID" 를 싣는다(종류 규칙이
 * 다른 검사의 판정을 가로채지 않게). `extra` 는 더 실을 클레임이다 — `typ: undefined` 는 typ 을 뺀다(JSON 직렬화가 버린다).
 */
function idToken(
  key: CryptoKey,
  nonce: string,
  audience: string | string[] = CLIENT_ID,
  extra: Record<string, unknown> = {},
): Promise<string> {
  return new SignJWT({ nonce, typ: 'ID', ...extra })
    .setProtectedHeader({ alg: 'RS256', kid: 'k1', typ: 'JWT' })
    .setIssuer(`${idp.origin}/realms/r`)
    .setSubject('u1')
    .setAudience(audience)
    .setIssuedAt()
    .setExpirationTime('1m')
    .sign(key)
}

/** nonce 클레임이 없는 id_token — nonce 없이 시작한 흐름에서 Keycloak 이 내는 모양이다. */
function idTokenWithoutNonce(key: CryptoKey): Promise<string> {
  return new SignJWT({})
    .setProtectedHeader({ alg: 'RS256', kid: 'k1', typ: 'JWT' })
    .setIssuer(`${idp.origin}/realms/r`)
    .setSubject('u1')
    .setAudience(CLIENT_ID)
    .setIssuedAt()
    .setExpirationTime('1m')
    .sign(key)
}

/** JWKS 의 `k1` 로 서명한 액세스 토큰(Keycloak 처럼 typ "Bearer") — `validate` 가 재정의 audience 로 잰다. */
function accessToken(audience: string): Promise<string> {
  return new SignJWT({ typ: 'Bearer' })
    .setProtectedHeader({ alg: 'RS256', kid: 'k1', typ: 'JWT' })
    .setIssuer(`${idp.origin}/realms/r`)
    .setSubject('u1')
    .setAudience(audience)
    .setIssuedAt()
    .setExpirationTime('1m')
    .sign(signed)
}

/** 클라이언트마다 JWKS 저장소가 새로 선다(`AuthClient` 생성자). */
function client(expectedAudience?: string): KeycloakClient {
  return KeycloakClient.create({
    serverUrl: idp.origin,
    realm: 'r',
    clientId: CLIENT_ID,
    clientSecret: 's',
    ...(expectedAudience === undefined ? {} : { expectedAudience }),
  })
}

function exchange(kc: KeycloakClient = client()): Promise<unknown> {
  return kc.auth.exchangeCode('code', 'https://app.example/cb', 'verifier', NONCE)
}

async function refusal(call: Promise<unknown>): Promise<Error> {
  const outcome = await call.then(
    () => undefined,
    (e: unknown) => e,
  )
  if (!(outcome instanceof Error)) throw new Error('expected a refusal, got success')
  return outcome
}

function innermost(error: Error): Error {
  let link = error
  while (link.cause instanceof Error) link = link.cause
  return link
}

describe('exchangeCode — 진짜 openid-client 로 id_token 을 잰다', () => {
  it('대조군: JWKS 키로 서명되고 nonce 가 맞는 id_token 은 수락한다', async () => {
    idp.idToken = await idToken(signed, NONCE)
    await expect(exchange()).resolves.toMatchObject({ idToken: idp.idToken })
  })

  it('대조군: nonce 가 틀리면 거부한다(이 설정에서 검사가 실제로 돈다)', async () => {
    idp.idToken = await idToken(signed, `x${NONCE}`)
    const refused = await refusal(exchange())
    expect(refused).toBeInstanceOf(KeycloakAuthError)
    expect(innermost(refused).message).toBe('unexpected ID Token "nonce" claim value')
  })

  it('JWKS 밖 키로 서명된 RS256 id_token 은 nonce 가 맞아도 SDK 검증기에서 거부한다', async () => {
    idp.idToken = await idToken(forger, NONCE)
    const refused = await refusal(exchange())
    expect(refused).toBeInstanceOf(KeycloakAuthError)
    expect(refused.message).toBe('Authorization code exchange failed: invalid id_token')
  })

  // 통합 `code-exchange.it.test.ts` 의 HS256 칸을 단위로 옮긴 것이다 — alg 의 판정자는 SDK 검증기 하나다. openid-client 는
  // id_token 의 alg 를 서버 메타데이터의 목록으로 거르는데, 그 목록이 서명 알고리즘 핀이면 핀 밖 alg 를 라이브러리가 먼저
  // `invalid response encountered` 로 거부한다(PR #1431 통합 실패 — 실 Keycloak 은 discovery 에 HS256 등을 광고했었다).
  it('JWKS 밖 키(HS256)로 서명된 id_token 은 signatureAlgorithms=["RS256"] 에서 SDK 검증기가 거부한다', async () => {
    idp.idToken = await new SignJWT({ nonce: NONCE, typ: 'ID' })
      .setProtectedHeader({ alg: 'HS256', typ: 'JWT' })
      .setIssuer(`${idp.origin}/realms/r`)
      .setSubject('u1')
      .setAudience(CLIENT_ID)
      .setIssuedAt()
      .setExpirationTime('1m')
      .sign(new Uint8Array(32).fill(7))
    const refused = await refusal(exchange())
    expect(refused).toBeInstanceOf(KeycloakAuthError)
    expect(refused.message).toBe('Authorization code exchange failed: invalid id_token')
  })

  it('nonce 를 기대하는데 id_token 이 없으면 거부한다(fail-closed)', async () => {
    idp.idToken = ''
    const refused = await refusal(exchange())
    expect(refused).toBeInstanceOf(KeycloakAuthError)
  })

  // `#verifyIdToken` 의 id_token 없음 갈래(단위 미도달 장부 — coverage-omit-hides-security-paths). 문자열 nonce 면 위 시험처럼
  // openid-client 가 먼저 거부한다 — id_token 을 요구하는 것은 기대 nonce 가 **문자열**일 때뿐이다(실측 openid-client 6.9.0
  // `authorizationCodeGrant` 의 idTokenExpected → oauth4webapi 3.8.8 `processAuthorizationCodeResponse`). SDK 는
  // `nonce !== undefined` 로 가르므로, JS 호출자가 문자열 아닌 nonce 를 넘기면 openid-client 는 id_token 을 요구하지 않는 OAuth2
  // 갈래로 간다 — 그때 없는 id_token 을 거부하는 것은 이 SDK 갈래뿐이다.
  it.each([
    ['null', null],
    ['숫자 0', 0],
  ])(
    'JS 호출자 — 문자열 아닌 nonce(%s)에 id_token 없는 응답이 오면 SDK 가 거부한다(openid-client 는 요구하지 않는다)',
    async (_name, nonce) => {
      idp.idToken = ''
      idp.certsHits = 0
      const refused = await refusal(
        client().auth.exchangeCode('code', 'https://app.example/cb', 'verifier', nonce as never),
      )
      expect(refused).toBeInstanceOf(KeycloakAuthError)
      expect(refused.message).toBe(
        'Authorization code exchange failed: missing id_token for nonce validation',
      )
      expect(refused.cause).toBeUndefined()
      expect(idp.certsHits).toBe(0)
    },
  )

  // ⚠️ 루트 README(영·한)의 「nonce 를 생략하면」 문장의 근거다. 여덟 언어는 하위 라이브러리가 nonce 를 보지 않아
  // SDK 검증만 건너뛰고 교환에 성공한다. node 는 openid-client(oauth4webapi)가 기대 nonce 가 없을 때도 id_token 의
  // nonce 를 「없어야 한다」와 대조해 교환 자체를 거부한다 — `auth.test.ts` 는 openid-client 를 목킹해 이것을 못 본다.
  // `scripts/test/test-readme-contract.sh` 가 아래 제목을 찾는다.
  it('nonce 를 넘기지 않으면 nonce 를 실은 id_token 의 교환을 openid-client 가 거부한다', async () => {
    idp.idToken = await idToken(signed, NONCE)
    const refused = await refusal(
      client().auth.exchangeCode('code', 'https://app.example/cb', 'verifier'),
    )
    expect(refused).toBeInstanceOf(KeycloakAuthError)
    expect(innermost(refused).message).toBe('unexpected ID Token "nonce" claim value')
  })

  it('대조군: nonce 없이 시작한 흐름(id_token 에 nonce 없음)은 nonce 없이 교환된다', async () => {
    idp.idToken = await idTokenWithoutNonce(signed)
    await expect(
      client().auth.exchangeCode('code', 'https://app.example/cb', 'verifier'),
    ).resolves.toMatchObject({ idToken: idp.idToken })
  })
})

/**
 * `expectedAudience` 재정의 — id_token `aud` 는 clientId 로 검사한다(OIDC Core §2·§3.1.3.7). 재정의는 액세스
 * 토큰의 리소스 서버 제한이다.
 *
 * ⚠️ 거부 사유의 **문구는 고정하지 않는다.** 진짜 openid-client(oauth4webapi)는 aud 에 client_id 가 없는
 * id_token 을 SDK 검증기보다 **먼저** 자기 문구로 거부한다 — 그 층의 거부는 `auth.test.ts`(목) 가 SDK 층만
 * 따로 잰다. 여기서 보는 것은 거부 여부와 SDK 오류 타입이다.
 */
describe('exchangeCode — expectedAudience 재정의(진짜 openid-client)', () => {
  const API = 'some-api'

  it('(A1) 재정의해도 aud=clientId 인 id_token 의 교환은 통과한다', async () => {
    idp.idToken = await idToken(signed, NONCE)
    await expect(exchange(client(API))).resolves.toMatchObject({ idToken: idp.idToken })
  })

  it('(A2) aud 에 clientId 가 없는 id_token 은 거부한다 — aud 가 재정의 값과 같아도', async () => {
    idp.idToken = await idToken(signed, NONCE, API)
    expect(await refusal(exchange(client(API)))).toBeInstanceOf(KeycloakAuthError)
  })

  it('(A4) 재정의 아래에서도 nonce 불일치와 JWKS 밖 서명은 거부한다', async () => {
    idp.idToken = await idToken(signed, `x${NONCE}`)
    const badNonce = await refusal(exchange(client(API)))
    expect(badNonce).toBeInstanceOf(KeycloakAuthError)
    expect(innermost(badNonce).message).toBe('unexpected ID Token "nonce" claim value')

    idp.idToken = await idToken(forger, NONCE)
    const forged = await refusal(exchange(client(API)))
    expect(forged).toBeInstanceOf(KeycloakAuthError)
    expect(forged.message).toBe('Authorization code exchange failed: invalid id_token')
  })

  it('(A3·A5) 교환 뒤 액세스 토큰 validate 는 재정의를 쓰고, JWKS 조회를 늘리지 않는다', async () => {
    idp.idToken = await idToken(signed, NONCE)
    const kc = client(API)
    idp.certsHits = 0
    await exchange(kc)
    expect(idp.certsHits).toBe(1) // 콜드 캐시를 채운 한 번
    await expect(kc.auth.validate(await accessToken(API))).resolves.toMatchObject({
      audience: [API],
    })
    await expect(kc.auth.validate(await accessToken(CLIENT_ID))).rejects.toThrow(
      KeycloakTokenValidationError,
    )
    await exchange(kc)
    // id_token 검증기와 액세스 토큰 검증기가 한 저장소를 쓴다 — 둘째 저장소면 여기가 2 다.
    expect(idp.certsHits).toBe(1)
  })

  // 공개 `validateIdToken` 은 교환의 id_token 검사 그 자체다 — 같은 저장소를 쓴다(둘째 저장소면 아래 대조군처럼 2 다).
  it('(A6) 공개 validateIdToken 도 같은 저장소다 — 콜드 캐시를 채운 한 번 뒤로 validate · 교환 · validateIdToken 이 /certs 를 늘리지 않는다', async () => {
    idp.idToken = await idToken(signed, NONCE, CLIENT_ID, { typ: 'ID' })
    const kc = client(API)
    idp.certsHits = 0
    await expect(kc.auth.validateIdToken(idp.idToken)).resolves.toMatchObject({
      audience: [CLIENT_ID],
      claims: { typ: 'ID', nonce: NONCE },
    })
    expect(idp.certsHits).toBe(1) // 콜드 캐시를 채운 한 번
    await expect(kc.auth.validate(await accessToken(API))).resolves.toMatchObject({
      audience: [API],
    })
    await exchange(kc)
    await kc.auth.validateIdToken(idp.idToken)
    expect(idp.certsHits).toBe(1)
  })

  it('대조군: 저장소가 둘이면 이 계수기가 그것을 본다(2)', async () => {
    // 위 단언이 공허하지 않다는 증거 — 교환과 validate 가 서로 다른 저장소를 쓰면 /certs 가 두 번 불린다.
    idp.idToken = await idToken(signed, NONCE)
    const exchanger = client(API)
    const validator = client(API)
    idp.certsHits = 0
    await exchange(exchanger)
    await validator.auth.validate(await accessToken(API))
    expect(idp.certsHits).toBe(2)
  })
})

/**
 * id_token 의 typ · azp — 진짜 openid-client 를 지나서. (A) `validate` 의 typ 거부(액세스 토큰이 아닌 Keycloak 토큰)는
 * 액세스 토큰 자리에만 걸린다 — Keycloak 의 id_token 은 typ "ID" 다. (B) openid-client(oauth4webapi
 * `validateIdTokenAuthorizedParty`)는 aud 가 **배열이고 길이가 1 이 아닐 때만** azp 를 본다 — aud 가 하나인 id_token 의
 * azp 가 다른 클라이언트여도 거기서는 통과하고, SDK 검증기가 거부한다(OIDC Core §3.1.3.7 5).
 */
describe('exchangeCode — id_token 의 typ · azp(진짜 openid-client)', () => {
  it('Keycloak 모양의 id_token(typ "ID" · azp = clientId)은 교환을 통과하고, 같은 토큰을 validate 는 거부한다', async () => {
    idp.idToken = await idToken(signed, NONCE, CLIENT_ID, { typ: 'ID', azp: CLIENT_ID })
    const kc = client()
    await expect(exchange(kc)).resolves.toMatchObject({ idToken: idp.idToken })
    const refused = await refusal(kc.auth.validate(idp.idToken))
    expect(refused).toBeInstanceOf(KeycloakTokenValidationError)
    expect(refused.message).toBe('not an access token (typ "ID")')
  })

  // 종류는 교환과 공개 validateIdToken 의 한 길이다 — openid-client 는 payload typ 을 보지 않으므로 거부는 SDK 검증기의 것이다.
  it.each([
    ['typ 없음', { typ: undefined }],
    ['typ "Bearer"', { typ: 'Bearer' }],
  ])(
    '%s 인 id_token 은 SDK 검증기가 거부한다(openid-client 는 typ 을 보지 않는다)',
    async (_name, extra) => {
      idp.idToken = await idToken(signed, NONCE, CLIENT_ID, { azp: CLIENT_ID, ...extra })
      const kc = client()
      const refused = await refusal(exchange(kc))
      expect(refused).toBeInstanceOf(KeycloakAuthError)
      expect(refused.message).toBe('Authorization code exchange failed: invalid id_token')
      expect((refused.cause as Error).message).toBe('not an id_token (typ is not "ID")')
      // 같은 토큰을 공개 메서드도 같은 문구로 거부한다.
      const direct = await refusal(kc.auth.validateIdToken(idp.idToken))
      expect(direct).toBeInstanceOf(KeycloakTokenValidationError)
      expect(direct.message).toBe('not an id_token (typ is not "ID")')
    },
  )

  it('aud 가 하나인 id_token 의 azp 가 다른 클라이언트면 SDK 검증기가 거부한다(openid-client 는 보지 않는다)', async () => {
    idp.idToken = await idToken(signed, NONCE, CLIENT_ID, { typ: 'ID', azp: 'evil' })
    const refused = await refusal(exchange())
    expect(refused).toBeInstanceOf(KeycloakAuthError)
    expect(refused.message).toBe('Authorization code exchange failed: invalid id_token')
    expect((refused.cause as Error).message).toContain('azp')
  })
})

/** `pad` 클레임을 덧대 길이가 [length - 8, length] 인, JWKS 의 `k1` 로 서명하고 nonce 가 맞는 id_token(typ "ID"). */
async function paddedIdToken(length: number): Promise<string> {
  const make = (n: number) =>
    new SignJWT({ nonce: NONCE, typ: 'ID', pad: 'a'.repeat(n) })
      .setProtectedHeader({ alg: 'RS256', kid: 'k1', typ: 'JWT' })
      .setIssuer(`${idp.origin}/realms/r`)
      .setSubject('u1')
      .setAudience(CLIENT_ID)
      .setIssuedAt()
      .setExpirationTime('1m')
      .sign(signed)
  let n = Math.floor((length - (await make(0)).length) * 0.75)
  let token = await make(n)
  while (token.length > length) {
    n -= 1
    token = await make(n)
  }
  return token
}

/**
 * 받는 토큰의 길이 상한 — 코드 교환의 id_token 도 검증기와 같은 상한(`src/jwt.ts` 의 `JWT_MAX_BYTES`)을 지난다. batch s E1
 * 부터 그 상한은 토큰 응답을 받는 자리(`token-response-cap.ts`)가 건다 — `authorizationCodeGrant`(oauth4webapi
 * `validateJwt`)가 id_token 을 나누고 base64url·JSON 디코드하기 **전**이다. 전에는 그 디코드 뒤 SDK 검증기가 `invalid
 * id_token`(원인 `JWT validation failed: token exceeds 256000 bytes`)으로 거부했다. 여기서는 클레임이 맞는 **진짜 서명**
 * id_token 으로 잰다 — 상한이 없으면 이 교환은 통과한다.
 */
describe('exchangeCode — 받는 토큰의 길이 상한(진짜 openid-client)', () => {
  const CAP = 256_000

  it('상한 밖의 서명 id_token 은 토큰 응답 단계에서 JWKS 요청 없이 거부된다(id token cap)', async () => {
    idp.idToken = await paddedIdToken(CAP + 9)
    expect(idp.idToken.length).toBeGreaterThan(CAP)
    idp.certsHits = 0
    const refused = await refusal(exchange())
    expect(refused).toBeInstanceOf(KeycloakAuthError)
    expect(refused.message).toBe(
      'Authorization code exchange failed: token response id_token exceeds 256000 bytes',
    )
    expect((refused as KeycloakAuthError).oauthError).toBeUndefined()
    expect(idp.certsHits).toBe(0)
  })

  it('상한까지 덧댄 서명 id_token 의 교환은 통과한다(openid-client 와 토큰 응답 상한도 거부하지 않는다)', async () => {
    idp.idToken = await paddedIdToken(CAP)
    expect(idp.idToken.length).toBeGreaterThan(CAP - 8)
    await expect(exchange()).resolves.toMatchObject({ idToken: idp.idToken })
  })
})
