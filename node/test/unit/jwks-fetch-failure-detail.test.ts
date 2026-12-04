/**
 * JWKS 조회 실패의 메시지가 원인을 가른다(등록부 jwks-fetch-failure-surface-divergent). 예전에는 200 이 아닌 응답이 jose 의
 * 문구 「Expected 200 OK from the JSON Web Key Set HTTP response」 만 실어, 503 · 302 · 404 가 상태 번호 없이 같은 문구였다.
 * 그 문구는 접두로 남고(소비자가 그것으로 맞출 수 있다) 뒤에 `(HTTP <상태>)` 가 붙는다. 오류 타입과 원인 사슬의 모양 —
 * `KeycloakTokenValidationError` 에 jose 의 `JOSEError`(code `ERR_JOSE_GENERIC`)의 사본 — 은 그대로다.
 */
import { describe, it, expect, beforeAll, afterAll, vi } from 'vitest'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { generateKeyPair, SignJWT, errors as joseErrors } from 'jose'
import { JwtValidator } from '../../src/jwt.js'
import { KeycloakTokenValidationError } from '../../src/errors.js'

const ISS = 'https://kc.example.com/realms/test'
const JOSE_NOT_200 = 'Expected 200 OK from the JSON Web Key Set HTTP response'

describe('jwks fetch failure detail', () => {
  let srv: Server
  let uri: string
  let status = 503
  let token: string

  beforeAll(async () => {
    const { privateKey } = await generateKeyPair('RS256')
    token = await new SignJWT({ sub: 'u', aud: 'my-client', typ: 'Bearer' })
      .setProtectedHeader({ alg: 'RS256', kid: 'k1' })
      .setIssuer(ISS)
      .setIssuedAt()
      .setExpirationTime('5m')
      .sign(privateKey)
    srv = createServer((_req, res) => {
      if (status >= 300 && status < 400) {
        res.writeHead(status, {
          location: `http://127.0.0.1:${(srv.address() as AddressInfo).port}/elsewhere`,
        })
        res.end()
        return
      }
      res.writeHead(status, { 'content-type': 'application/json' })
      res.end('{"error":"temporarily_unavailable"}')
    })
    await new Promise<void>((resolve) => srv.listen(0, '127.0.0.1', resolve))
    uri = `http://127.0.0.1:${(srv.address() as AddressInfo).port}/certs`
  })

  afterAll(async () => {
    await new Promise<void>((resolve) => srv.close(() => resolve()))
  })

  /** 새 검증기(콜드 캐시)로 한 번 검증해 거부를 돌려준다 — 성공은 실패다. */
  async function refusalAt(answer: number): Promise<Error> {
    status = answer
    const v = JwtValidator.forJwksUri(uri, {
      issuer: ISS,
      audience: 'my-client',
      allowedAlgs: ['RS256'],
      clockSkewSeconds: 30,
      jwksMinRefetchSeconds: 30,
    })
    const refused: unknown = await v.validate(token).then(
      () => undefined,
      (e: unknown) => e,
    )
    expect(refused).toBeInstanceOf(KeycloakTokenValidationError)
    return refused as Error
  }

  it('a 503 carries its status after the jose text; the cause is still the jose generic error', async () => {
    const refused = await refusalAt(503)
    expect(refused.message).toBe(`JWT validation failed: ${JOSE_NOT_200} (HTTP 503)`)
    // 원인은 `scrubCause` 의 사본이라 `instanceof` 가 아니라 이름 · code 로 본다(jwt-jwks.test.ts 의 `refusalCause` 와 같다).
    const cause = refused.cause as { name?: unknown; code?: unknown; message?: unknown } | undefined
    expect({ name: cause?.name, code: cause?.code, message: cause?.message }).toEqual({
      name: joseErrors.JOSEError.name,
      code: 'ERR_JOSE_GENERIC',
      message: `${JOSE_NOT_200} (HTTP 503)`,
    })
  })

  it('a 302 (not followed) reports (HTTP 302)', async () => {
    const refused = await refusalAt(302)
    expect(refused.message).toContain(`${JOSE_NOT_200} (HTTP 302)`)
  })

  // 본문이 없는 응답(204 · 205 · 304 — fetch 의 `body` 가 null 이다)도 번호를 싣는다 — 상태를 본문보다 먼저 본다.
  it('a 204 (no body) reports (HTTP 204)', async () => {
    const refused = await refusalAt(204)
    expect(refused.message).toContain(`${JOSE_NOT_200} (HTTP 204)`)
  })

  // 비-200 의 본문은 읽지 않고 취소한다. 이미 오류 난 본문(본문 도중 끊긴 503 — 실측 `TypeError: terminated`)의 `cancel()`
  // 은 거부하므로, 그 거부가 상태 번호 오류를 가리면 안 된다. 실제 끊김은 시점이 갈려 `fetch` 를 갈아 끼워 결정적으로 만든다.
  it('a 503 whose body already errored still reports (HTTP 503), not the cancel rejection', async () => {
    vi.stubGlobal(
      'fetch',
      async () =>
        new Response(
          new ReadableStream({
            start(c) {
              c.error(new TypeError('terminated'))
            },
          }),
          { status: 503 },
        ),
    )
    try {
      const refused = await refusalAt(503)
      expect(refused.message).toBe(`JWT validation failed: ${JOSE_NOT_200} (HTTP 503)`)
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('two different statuses no longer share one message', async () => {
    expect((await refusalAt(503)).message).not.toBe((await refusalAt(404)).message)
  })
})
