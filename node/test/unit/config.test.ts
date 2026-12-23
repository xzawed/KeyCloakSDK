import { describe, it, expect } from 'vitest'
import { inspect } from 'node:util'
import { defineConfig } from '../../src/config.js'
import { KeycloakConfigError } from '../../src/errors.js'
import { oidcEndpoints } from '../../src/oidc-metadata.js'
import {
  CONFIG_SERVER_URL_CANONICAL_VECTORS,
  CONFIG_SERVER_URL_REFUSAL_REASONS,
  CONFIG_SERVER_URL_VECTORS,
  canonicalServerUrlOf,
} from './server-url-vectors.js'

describe('defineConfig', () => {
  it('필수값 누락 → KeycloakConfigError', () => {
    expect(() => defineConfig({ serverUrl: '', realm: 'r', clientId: 'c' })).toThrow(
      KeycloakConfigError,
    )
    expect(() => defineConfig({ serverUrl: 'https://kc', realm: '   ', clientId: 'c' })).toThrow(
      /realm/,
    )
    expect(() => defineConfig({ serverUrl: 'https://kc', realm: 'r', clientId: '' })).toThrow(
      /clientId/,
    )
  })

  // ⚠️ 슬래시 **여러 개**를 함께 고정한다. 구현이 정규식 `/\/+$/`에서 선형 트림으로 바뀌었는데,
  // 단일 슬래시만 검사하면 "하나만 지우는" 구현으로 퇴화해도 통과한다(내부 슬래시 보존도 함께).
  it('serverUrl 끝 슬래시를 전부 제거하되 내부 슬래시는 보존', () => {
    expect(
      defineConfig({ serverUrl: 'https://kc.example.com////', realm: 'r', clientId: 'c' })
        .serverUrl,
    ).toBe('https://kc.example.com')
    expect(
      defineConfig({ serverUrl: 'https://kc.example.com/auth//', realm: 'r', clientId: 'c' })
        .serverUrl,
    ).toBe('https://kc.example.com/auth')
    expect(
      defineConfig({ serverUrl: 'https://kc.example.com', realm: 'r', clientId: 'c' }).serverUrl,
    ).toBe('https://kc.example.com')
  })

  it('기본값 채움 + serverUrl 끝 슬래시 제거', () => {
    const c = defineConfig({ serverUrl: 'https://kc.example.com/', realm: 'r', clientId: 'c' })
    expect(c.serverUrl).toBe('https://kc.example.com')
    expect(c.clockSkewSeconds).toBe(30)
    expect(c.connectTimeoutMs).toBe(10_000)
    expect(c.readTimeoutMs).toBe(30_000)
    expect(c.scopes).toEqual([])
    expect(c.clientSecret).toBeUndefined()
    expect(c.signatureAlgorithms).toEqual(['RS256'])
    expect(c.jwksMinRefetchSeconds).toBe(30)
    expect(c.expectedAudience).toBeUndefined()
  })

  it('expectedAudience를 설정하면 그대로 유지한다', () => {
    const c = defineConfig({
      serverUrl: 'https://kc',
      realm: 'r',
      clientId: 'c',
      expectedAudience: 'some-api',
    })
    expect(c.expectedAudience).toBe('some-api')
  })

  it('jwksMinRefetchSeconds를 설정하면 유지하고, 음수는 거부', () => {
    expect(
      defineConfig({
        serverUrl: 'https://kc',
        realm: 'r',
        clientId: 'c',
        jwksMinRefetchSeconds: 60,
      }).jwksMinRefetchSeconds,
    ).toBe(60)
    expect(() =>
      defineConfig({
        serverUrl: 'https://kc',
        realm: 'r',
        clientId: 'c',
        jwksMinRefetchSeconds: -1,
      }),
    ).toThrow(KeycloakConfigError)
  })

  it('signatureAlgorithms를 설정하면 유지하고, 빈 배열은 거부', () => {
    expect(
      defineConfig({
        serverUrl: 'https://kc',
        realm: 'r',
        clientId: 'c',
        signatureAlgorithms: ['ES256', 'RS256'],
      }).signatureAlgorithms,
    ).toEqual(['ES256', 'RS256'])
    expect(() =>
      defineConfig({ serverUrl: 'https://kc', realm: 'r', clientId: 'c', signatureAlgorithms: [] }),
    ).toThrow(KeycloakConfigError)
  })

  it('제공한 값은 유지', () => {
    const c = defineConfig({
      serverUrl: 'https://kc',
      realm: 'r',
      clientId: 'c',
      clientSecret: 's',
      scopes: ['profile'],
      clockSkewSeconds: 10,
    })
    expect(c.clientSecret).toBe('s')
    expect(c.scopes).toEqual(['profile'])
    expect(c.clockSkewSeconds).toBe(10)
  })

  it('clientSecret은 로깅/직렬화에서 마스킹된다(속성 접근·스프레드는 유지)', () => {
    const c = defineConfig({
      serverUrl: 'https://kc',
      realm: 'r',
      clientId: 'c',
      clientSecret: 'supersecret',
    })
    // 직렬화·inspect는 마스킹 — 원문 미노출
    expect(JSON.stringify(c)).not.toContain('supersecret')
    expect(JSON.stringify(c)).toContain('***')
    expect(inspect(c)).not.toContain('supersecret')
    expect(inspect(c)).toContain('***')
    // 속성 접근과 스프레드는 실제 값을 유지(내부 사용)
    expect(c.clientSecret).toBe('supersecret')
    expect({ ...c }.clientSecret).toBe('supersecret')
  })

  it('clientSecret이 없으면 마스킹 대신 undefined로 직렬화된다', () => {
    const c = defineConfig({ serverUrl: 'https://kc', realm: 'r', clientId: 'c' })
    expect(JSON.stringify(c)).not.toContain('***')
  })

  // 형식이 틀린 serverUrl 은 생성 시 KeycloakConfigError — 전에는 클라이언트 조립 중 `new URL()` 의
  // TypeError 가 공개 API 로 샜다(실측 2026-09-25). 메시지는 입력을 되울리지 않는다. JVM 짝·ruby·dotnet 과 같다.
  it.each([
    'kc.example.com',
    'http://kc example.com',
    'ftp://kc.example.com',
    'http://127.0.0.1:65536',
  ])('형식이 틀린 serverUrl(%s) → KeycloakConfigError, 입력은 되울리지 않는다', (serverUrl) => {
    let caught: unknown
    try {
      defineConfig({ serverUrl, realm: 'r', clientId: 'c' })
    } catch (e) {
      caught = e
    }
    expect(caught).toBeInstanceOf(KeycloakConfigError)
    const message = (caught as Error).message
    expect(message.startsWith('serverUrl must be an absolute http(s) URL: ')).toBe(true)
    expect(message).not.toContain(serverUrl)
  })

  // 0 이하·NaN·Infinity·2^31 이상의 타임아웃은 생성 시 KeycloakConfigError — 전에는 조용히 받아 쓸 수 없는
  // 클라이언트가 됐다(실측 2026-09-26: -1 은 logout 이 항상 실패, 0 은 즉시 abort, 2^31 이상은 Node 타이머가
  // 1ms 로 바꿔 즉시 abort). ruby·dotnet·JVM 과 같다.
  it.each([0, -1, Number.NaN, Number.POSITIVE_INFINITY, 2_147_483_648])(
    'connectTimeoutMs·readTimeoutMs 가 %s 이면 KeycloakConfigError',
    (value) => {
      for (const key of ['connectTimeoutMs', 'readTimeoutMs'] as const) {
        expect(() =>
          defineConfig({ serverUrl: 'https://kc', realm: 'r', clientId: 'c', [key]: value }),
        ).toThrow(new KeycloakConfigError(`${key} must be > 0 and <= 2147483647`))
      }
    },
  )

  it.each([-1, Number.NaN, Number.POSITIVE_INFINITY])(
    'clockSkewSeconds·jwksMinRefetchSeconds 가 %s 이면 KeycloakConfigError',
    (value) => {
      for (const key of ['clockSkewSeconds', 'jwksMinRefetchSeconds'] as const) {
        expect(() =>
          defineConfig({ serverUrl: 'https://kc', realm: 'r', clientId: 'c', [key]: value }),
        ).toThrow(new KeycloakConfigError(`${key} must be >= 0`))
      }
    },
  )

  // 대조군 — 경계값은 받는다.
  it('타임아웃 경계값(1 · 2147483647)과 0 인 skew·재조회 간격은 받는다', () => {
    for (const value of [1, 2_147_483_647]) {
      const c = defineConfig({
        serverUrl: 'https://kc',
        realm: 'r',
        clientId: 'c',
        connectTimeoutMs: value,
        readTimeoutMs: value,
      })
      expect([c.connectTimeoutMs, c.readTimeoutMs]).toEqual([value, value])
    }
    const z = defineConfig({
      serverUrl: 'https://kc',
      realm: 'r',
      clientId: 'c',
      clockSkewSeconds: 0,
      jwksMinRefetchSeconds: 0,
    })
    expect([z.clockSkewSeconds, z.jwksMinRefetchSeconds]).toEqual([0, 0])
  })

  // 대조군 — 밑줄 호스트(docker compose 서비스 이름)와 경계 포트는 받아야 한다.
  it.each([
    'http://keycloak_server:8080',
    'https://kc.example.com/auth',
    'http://127.0.0.1:8080',
    'HTTP://kc.example.com',
    'http://127.0.0.1:65535',
  ])('절대 http(s) serverUrl(%s)은 받는다', (serverUrl) => {
    expect(defineConfig({ serverUrl, realm: 'r', clientId: 'c' }).serverUrl).toBe(
      canonicalServerUrlOf(serverUrl),
    )
  })

  // 아홉 언어 공유 벡터(config-validation-gaps) — 표는 `server-url-vectors.ts` 하나다. 수락은 생성 성공 + 저장된
  // serverUrl 이 정규형(정규형 표에 없으면 후행 슬래시를 뗀 입력)이다.
  it.each(CONFIG_SERVER_URL_VECTORS)('config server url vectors: %s %j', (verdict, serverUrl) => {
    let caught: unknown
    let built: ReturnType<typeof defineConfig> | undefined
    try {
      built = defineConfig({ serverUrl, realm: 'r', clientId: 'c' })
    } catch (e) {
      caught = e
    }
    if (verdict === 'accept') {
      expect(caught).toBeUndefined()
      expect(built?.serverUrl).toBe(canonicalServerUrlOf(serverUrl))
      return
    }
    expect(caught).toBeInstanceOf(KeycloakConfigError)
    const message = (caught as Error).message
    expect(message.startsWith('serverUrl must be an absolute http(s) URL: ')).toBe(true)
    expect(message).not.toContain(serverUrl)
  })

  // 사유가 정해진 거부 — 메시지는 접두 + 사유 그대로다(입력의 어느 조각도 싣지 않는다: 사유 문장 자체가 `user` 를
  // 품으므로 「user 미포함」 대신 정확한 일치와 `pw` · host 미포함으로 본다).
  it.each(CONFIG_SERVER_URL_REFUSAL_REASONS)(
    'config server url refusal reason %j → %s',
    (serverUrl, reason) => {
      let caught: unknown
      try {
        defineConfig({ serverUrl, realm: 'r', clientId: 'c' })
      } catch (e) {
        caught = e
      }
      expect(caught).toEqual(
        new KeycloakConfigError(`serverUrl must be an absolute http(s) URL: ${reason}`),
      )
      const message = (caught as Error).message
      expect(message).not.toContain('pw')
      expect(message).not.toContain('kc.example')
      expect(message).not.toContain('@')
    },
  )

  // 정규형 — 스킴 소문자 · host 그대로 · 포트의 앞 0 과 기본 포트 제거 · 경로 그대로. issuer 와 토큰 엔드포인트가 그것을 쓴다.
  it.each(CONFIG_SERVER_URL_CANONICAL_VECTORS)(
    'config server url canonical %j → issuer %s',
    (serverUrl, issuer) => {
      const config = defineConfig({ serverUrl, realm: 'r', clientId: 'c' })
      expect(config.serverUrl).toBe(issuer.slice(0, -'/realms/r'.length))
      const endpoints = oidcEndpoints(config)
      expect(endpoints.issuer).toBe(issuer)
      expect(endpoints.token).toBe(`${issuer}/protocol/openid-connect/token`)
      expect(endpoints.jwks).toBe(`${issuer}/protocol/openid-connect/certs`)
    },
  )

  // 포트를 쓰지 않았으면 지울 것이 없다 — 포트 없는 IPv6 리터럴과 host 는 쓴 그대로다.
  it.each([
    ['HTTP://[::1]', 'http://[::1]'],
    ['https://KC.example.com/auth', 'https://KC.example.com/auth'],
  ])('config server url canonical without port %j → %s', (serverUrl, canonical) => {
    expect(defineConfig({ serverUrl, realm: 'r', clientId: 'c' }).serverUrl).toBe(canonical)
  })

  // 숫자만이 아닌 포트 글자는 손대지 않는다 — WHATWG 는 `\` 를 경로 구분자로 읽어 이 값을 받는다(포트 없음 · 경로 `/x`).
  it('config server url canonical — non-digit port text stays verbatim', () => {
    const serverUrl = 'HTTP://kc.example.com:80\\x'
    expect(defineConfig({ serverUrl, realm: 'r', clientId: 'c' }).serverUrl).toBe(
      'http://kc.example.com:80\\x',
    )
  })

  it('config server url canonical — token endpoint of Https://KC.example.com:443/auth/', () => {
    const endpoints = oidcEndpoints(
      defineConfig({ serverUrl: 'Https://KC.example.com:443/auth/', realm: 'r', clientId: 'c' }),
    )
    expect(endpoints.issuer).toBe('https://KC.example.com/auth/realms/r')
    expect(endpoints.token).toBe(
      'https://KC.example.com/auth/realms/r/protocol/openid-connect/token',
    )
  })

  // WHATWG 는 특수 스킴의 백슬래시를 슬래시로 읽어 `http:\\kc` 를 http://kc/ 로 받지만 저장값은 쓰인 그대로라 issuer 가
  // 틀린다 — 규칙 (b) 접두 검사가 막는다(.NET System.Uri 도 같은 입력을 받는다).
  it.each(['http:\\\\kc.example.com', 'http:/\\kc.example.com'])(
    'config server url backslash authority %j 는 거부한다',
    (serverUrl) => {
      expect(() => defineConfig({ serverUrl, realm: 'r', clientId: 'c' })).toThrow(
        new KeycloakConfigError(
          'serverUrl must be an absolute http(s) URL: must start with http:// or https://',
        ),
      )
    },
  )

  // realm 은 경로 조각이다 — 정확히 "." · ".." 는 URL 이 점 조각으로 접어 다른 경로로 보냈다(실측: realm ".." 의
  // client_credentials 가 `POST /protocol/openid-connect/token` 으로 나갔다). 생김새만 닮은 값은 그대로 받는다.
  it.each(['.', '..'])('config realm dot segment %j 는 설정 단계에서 거부한다', (realm) => {
    const build = (): unknown => defineConfig({ serverUrl: 'https://kc', realm, clientId: 'c' })
    expect(build).toThrow(KeycloakConfigError)
    expect(build).toThrow(new KeycloakConfigError('realm cannot be "." or ".."'))
  })

  // 짝 없는 서로게이트는 UTF-8 이 없다 — TextEncoder 가 U+FFFD 로 바꿔 다른 realm 의 이름을 내보냈다.
  it('config realm 에 UTF-8 이 없으면 설정 단계에서 거부한다', () => {
    const config = (realm: string) =>
      defineConfig({ serverUrl: 'https://kc', realm, clientId: 'c' })
    for (const bad of [String.fromCharCode(0xd800), 'a' + String.fromCharCode(0xdc00)]) {
      expect(() => config(bad)).toThrow(
        new KeycloakConfigError('realm has no valid UTF-8 encoding'),
      )
    }
    const ok = String.fromCodePoint(0x1f600, 0xfffd, 0xe9)
    expect(config(ok).realm).toBe(ok)
  })

  it.each(['%2e%2e', 'a/b', '...', 'myrealm'])(
    'config realm dot segment 닮은 값 %j 는 받는다',
    (realm) => {
      expect(defineConfig({ serverUrl: 'https://kc', realm, clientId: 'c' }).realm).toBe(realm)
    },
  )
})
