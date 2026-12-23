import { afterEach, beforeEach, describe, it, expect, vi } from 'vitest'
import { ClientCredentialsTokenProvider } from '../../src/token-provider.js'
import { KeycloakTransportError } from '../../src/errors.js'
import { TokenSet } from '../../src/tokens.js'
import { defineConfig } from '../../src/config.js'

// ⚠️ 4번째 인자 `expiresAt`을 빠뜨린 채로 오래 있었다 — 테스트가 타입검사를 안 받아서
// (tsconfig `include: ["src"]`) 아무도 못 봤고, vitest는 esbuild로 타입을 벗겨 실행하므로
// 통과했다. 프로덕션 규칙은 `tokenSetFromResponse`에 있다: expiresIn>0이면 issuedAt+expiresIn,
// 아니면 undefined. 헬퍼가 그 규칙을 따르므로 여기서 다시 갈리지 않는다.
const tokenSet = (accessToken: string, expiresIn: number): TokenSet =>
  new TokenSet(
    accessToken,
    'Bearer',
    expiresIn,
    expiresIn > 0 ? Math.floor(Date.now() / 1000) + expiresIn : undefined,
  )

describe('ClientCredentialsTokenProvider', () => {
  it('만료 전에는 캐시 재사용(1회만 발급)', async () => {
    const source = {
      clientCredentialsToken: vi.fn().mockResolvedValue(tokenSet('t1', 300)),
    }
    const p = new ClientCredentialsTokenProvider(source, 30)
    expect(await p.getAccessToken()).toBe('t1')
    expect(await p.getAccessToken()).toBe('t1')
    expect(source.clientCredentialsToken).toHaveBeenCalledTimes(1)
  })

  it('동시 호출은 single-flight로 1회만 발급', async () => {
    const source = {
      clientCredentialsToken: vi.fn().mockImplementation(async () => {
        await new Promise((r) => setTimeout(r, 10))
        return tokenSet('t', 300)
      }),
    }
    const p = new ClientCredentialsTokenProvider(source)
    const [a, b] = await Promise.all([p.getAccessToken(), p.getAccessToken()])
    expect(a).toBe('t')
    expect(b).toBe('t')
    expect(source.clientCredentialsToken).toHaveBeenCalledTimes(1)
  })

  it('만료되면 재발급', async () => {
    const source = {
      clientCredentialsToken: vi
        .fn()
        .mockResolvedValueOnce(tokenSet('t1', 0))
        .mockResolvedValueOnce(tokenSet('t2', 300)),
    }
    const p = new ClientCredentialsTokenProvider(source, 0)
    expect(await p.getAccessToken()).toBe('t1')
    expect(await p.getAccessToken()).toBe('t2')
    expect(source.clientCredentialsToken).toHaveBeenCalledTimes(2)
  })

  it('발급 실패는 전파되고 이후 재시도 가능', async () => {
    const source = {
      clientCredentialsToken: vi
        .fn()
        .mockRejectedValueOnce(new Error('boom'))
        .mockResolvedValueOnce(tokenSet('t', 300)),
    }
    const p = new ClientCredentialsTokenProvider(source)
    await expect(p.getAccessToken()).rejects.toThrow('boom')
    expect(await p.getAccessToken()).toBe('t')
  })

  // 등록부 token-cache-margin-is-clock-skew — 캐시는 `expiresIn - skew` 까지였어서 expiresIn ≤ skew 인 토큰은 한 번도
  // 캐시되지 않았다(admin 호출마다 부여). 이제 앞당김(lead)은 expiresIn > skew 면 skew, 아니면 floor(expiresIn / 2) 다.
  // 시계는 vitest 의 가짜 performance 다(공급자는 단조 시계 performance.now 만 읽는다).
  describe('short-lived token cached for its lifetime less the lead', () => {
    let t0 = 0
    const at = (seconds: number): void => {
      vi.advanceTimersByTime(t0 + seconds * 1000 - performance.now())
    }
    const provider = (expiresIn: number) => {
      let n = 0
      const source = {
        clientCredentialsToken: vi.fn(async () => tokenSet(`t${++n}`, expiresIn)),
      }
      return { source, p: new ClientCredentialsTokenProvider(source, 30) }
    }
    beforeEach(() => {
      vi.useFakeTimers({ toFake: ['performance'] })
      t0 = performance.now()
    })
    afterEach(() => {
      vi.useRealTimers()
    })

    it('short-lived token cached: expires_in 20, skew 30 — two sequential calls are one grant', async () => {
      const { source, p } = provider(20)
      expect(await p.getAccessToken()).toBe('t1')
      expect(await p.getAccessToken()).toBe('t1')
      expect(source.clientCredentialsToken).toHaveBeenCalledTimes(1)
    })

    it('short-lived token cached: expires_in 20, skew 30 — lead 10, so a new grant at 10 s and not before', async () => {
      const { source, p } = provider(20)
      expect(await p.getAccessToken()).toBe('t1')
      at(9.999)
      expect(await p.getAccessToken()).toBe('t1')
      at(10)
      expect(await p.getAccessToken()).toBe('t2')
      expect(source.clientCredentialsToken).toHaveBeenCalledTimes(2)
    })

    it('short-lived token cached control: expires_in 60, skew 30 — the lead stays 30 (cached 30 s, not 60)', async () => {
      const { source, p } = provider(60)
      expect(await p.getAccessToken()).toBe('t1')
      at(29.999)
      expect(await p.getAccessToken()).toBe('t1')
      at(30)
      expect(await p.getAccessToken()).toBe('t2')
      expect(source.clientCredentialsToken).toHaveBeenCalledTimes(2)
    })
  })

  // 등록부 token-cache-wall-clock — 벽시계로 재면 뒤로 간 시계(NTP · VM 재개)가 만료된 토큰을 계속 주고, 앞으로 간 시계는
  // 산 토큰을 다시 부여받게 했다. 캐시 판정은 단조 시계(performance.now)만 읽는다.
  it('monotonic cache clock: a wall clock step neither keeps nor drops the cached token', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'performance'] })
    try {
      let n = 0
      const source = { clientCredentialsToken: vi.fn(async () => tokenSet(`t${++n}`, 300)) }
      const p = new ClientCredentialsTokenProvider(source, 30)
      const wall = Date.now()
      expect(await p.getAccessToken()).toBe('t1')
      vi.setSystemTime(wall + 86_400_000) // 하루 앞으로 — 토큰은 아직 산다
      expect(await p.getAccessToken()).toBe('t1')
      vi.setSystemTime(wall - 86_400_000) // 하루 뒤로 — 그래도 270 초가 지나면 만료다
      vi.advanceTimersByTime(270_000)
      expect(await p.getAccessToken()).toBe('t2')
    } finally {
      vi.useRealTimers()
    }
  })

  // 끝나지 않는 소비자 TokenSource 하나가 공급자를 영구히 막았다 — 그 뒤 모든 호출이 그 부여에 합류한다. Go 는 60 초
  // 상한이 있다(tokenRefreshTimeout). 상한 뒤에 도착한 답은 버린다.
  it('source deadline: a source that never settles fails its callers after 60 s and the next call asks again', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'performance'] })
    try {
      let late: (ts: TokenSet) => void = () => {}
      const source = {
        clientCredentialsToken: vi
          .fn()
          .mockImplementationOnce(() => new Promise<TokenSet>((resolve) => (late = resolve)))
          .mockImplementation(async () => tokenSet('t2', 300)),
      }
      const p = new ClientCredentialsTokenProvider(source, 30)
      const settled: unknown[] = []
      const calls = [p.getAccessToken(), p.getAccessToken()].map((c) =>
        c.then(
          () => settled.push('token'),
          (e: unknown) => settled.push(e),
        ),
      )
      await vi.advanceTimersByTimeAsync(59_999)
      expect(settled).toEqual([])
      await vi.advanceTimersByTimeAsync(1)
      expect(settled).toHaveLength(2)
      expect(settled[0]).toBeInstanceOf(KeycloakTransportError)
      expect((settled[0] as Error).message).toBe('token source did not answer within 60 seconds')
      expect(settled[1]).toBe(settled[0])
      await Promise.all(calls)
      late(tokenSet('late', 300))
      await vi.advanceTimersByTimeAsync(0)
      expect(await p.getAccessToken()).toBe('t2')
      expect(source.clientCredentialsToken).toHaveBeenCalledTimes(2)
      expect(vi.getTimerCount()).toBe(0) // 끝난 부여의 타이머는 남지 않는다
    } finally {
      vi.useRealTimers()
    }
  })

  // ⚠️ **생성자 기본값이 `config.clockSkewSeconds` 와 같은지 아무도 안 봤다.** 교차언어 가드의
  // 코드 축은 언어당 파일 하나만 읽고 node 는 `config.ts` 라, 이 자리의 `= 30` 은 어느 축에도
  // 안 걸린다. 위 테스트들도 못 잡는다 — 인자를 생략하는 것들은 `expiresIn: 300` 을 쓰므로
  // 기본값이 0·10·60 이어도 전부 통과한다(실측 2026-09-09).
  //
  // ⚠️ **여기에 `30` 을 다시 적지 않는다** — `defineConfig` 로 값을 **파생**한다. 테스트에
  // 상수를 또 적으면 두 번째 정의 자리를 한 층 위에 만드는 것이다.
  it('생성자 기본 skew 는 config.clockSkewSeconds 와 같다', async () => {
    const skew = defineConfig({
      serverUrl: 'https://kc.example',
      realm: 'r',
      clientId: 'c',
    }).clockSkewSeconds

    // expiresIn 300(> skew)의 앞당김은 skew 그대로라 캐시 수명은 정확히 300 - skew 초다 — 가짜 단조 시계로 그 경계 양쪽을 본다.
    // 기본값이 **작아지면** 경계에서 아직 캐시라 1회로 끝나고, **커지면** 경계 1ms 앞에서 이미 재발급이라 깨진다.
    // ⚠️ 예전에는 「expiresIn == skew 면 수명 0」으로 쟀다 — 짧은 토큰도 이제 floor(expiresIn / 2) 앞당김으로 캐시되므로
    // (등록부 token-cache-margin-is-clock-skew) 시계 없이는 경계를 볼 수 없다.
    vi.useFakeTimers({ toFake: ['performance'] })
    try {
      let n = 0
      const source = {
        clientCredentialsToken: vi.fn(async () => tokenSet(`a${++n}`, 300)),
      }
      const p = new ClientCredentialsTokenProvider(source)
      expect(await p.getAccessToken()).toBe('a1')
      vi.advanceTimersByTime((300 - skew) * 1000 - 1)
      expect(await p.getAccessToken()).toBe('a1')
      vi.advanceTimersByTime(1)
      expect(await p.getAccessToken()).toBe('a2')
      expect(source.clientCredentialsToken).toHaveBeenCalledTimes(2)
    } finally {
      vi.useRealTimers()
    }
  })
})
