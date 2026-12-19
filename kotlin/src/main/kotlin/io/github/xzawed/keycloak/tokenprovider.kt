package io.github.xzawed.keycloak

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.time.Clock
import java.time.Duration

// tokenprovider.kt — auth와 admin을 잇는 유일한 접착제(§4). AuthClient(Task 7)를 직접 알지 못하고
// `fetch: suspend () -> TokenSet` 공급자만 받는다 — admin은 전용 인스턴스를 주입받아
// 무캐시 AuthClient 직접주입을 피한다(Rust SDK 79ecf76 교훈 선반영).
public fun interface TokenProvider {
    public suspend fun accessToken(): String
}

/**
 * Caches the token [fetch] returns until it is within [skew] of expiry. Concurrent callers share one fetch: a caller that
 * arrives while a fetch is in flight waits for it and receives its outcome — the same token on success, the same failure
 * (same class and message) on failure. A caller that arrives after that fetch finished starts a new one if the cache is
 * still empty or expired; a failure is not remembered. If the caller running the fetch is cancelled, the callers waiting
 * on it are not — one of them runs the fetch again.
 */
public class ClientCredentialsTokenProvider(
    private val fetch: suspend () -> TokenSet,
    private val clock: Clock = Clock.systemUTC(),
    private val skew: Duration = Duration.ofSeconds(30),
) : TokenProvider {
    // 캐시된 토큰과 그 앞당김(만료 얼마 전에 갈아 끼우는가 — [leadFor])을 한 참조로 둔다 — 잠금 밖 빠른 길이 둘을 따로 읽어 엇갈리지 않게.
    @Volatile
    private var cached: Pair<TokenSet, Duration>? = null

    // 진행 중인 fetch 하나(X-02 — Go singleflight · Node #inflight 와 같은 규칙). 결과는 성공 · 실패, 또는 null(선도가 취소됐다 — 기다리던
    // 호출자가 다시 시도한다). fetch 동안 잠금을 쥐지 않는다 — 전에는 Mutex 를 쥔 채 fetch 해, 실패 뒤 다음 대기자가 저마다 다시 fetch 했다
    // (k 번째 호출자가 k × D · `TokenProviderTest` 의 shared grant).
    private val lock = Any()
    private var inflight: CompletableDeferred<Result<TokenSet>?>? = null

    override suspend fun accessToken(): String {
        while (true) {
            cached?.let { (token, margin) -> if (!token.isExpired(clock, margin)) return token.accessToken }
            var lead = false
            val shared =
                synchronized(lock) {
                    cached?.let { (token, margin) -> if (!token.isExpired(clock, margin)) return token.accessToken }
                    inflight ?: CompletableDeferred<Result<TokenSet>?>().also {
                        inflight = it
                        lead = true
                    }
                }
            if (!lead) {
                val outcome = shared.await() ?: continue // 선도가 취소됐다 — 다시 시도한다
                return outcome.getOrThrow().accessToken
            }
            try {
                val obtainedAt = clock.instant().epochSecond
                val fresh = fetch()
                cached = fresh to leadFor(fresh, obtainedAt)
                settle(shared, Result.success(fresh))
                return fresh.accessToken
            } catch (e: CancellationException) {
                settle(shared, null)
                throw e
            } catch (e: Throwable) {
                settle(shared, Result.failure(e))
                throw e
            }
        }
    }

    // 앞당김 — expires_in 이 skew 보다 길면 skew, 아니면 그 반(정수 초). skew 하나만 쓰면 skew 보다 짧게 사는 토큰은 캐시되지 않아 호출마다
    // 새로 부여받았다. expires_in 은 TokenSet 에 없어 만료 시각 − fetch 직전의 초로 잰다(AuthClient 의 만료 시각은 요청 직전의 초 +
    // expires_in 이다 — 그 사이 초가 바뀌면 1 크게 읽히지만 작게는 읽히지 않으므로 skew 보다 긴 토큰은 늘 skew 를 받는다). 만료 시각이 없거나
    // expires_in 이 0 이하면 skew 그대로다(예전처럼 캐시되지 않는다).
    private fun leadFor(
        token: TokenSet,
        obtainedAt: Long,
    ): Duration {
        val expiresIn = (token.expiresAt ?: return skew).epochSecond - obtainedAt
        return if (expiresIn <= 0 || Duration.ofSeconds(expiresIn) > skew) skew else Duration.ofSeconds(expiresIn / 2)
    }

    // 결과를 알리기 전에 비운다 — 그 뒤에 온 호출자는 새 fetch 를 시작한다(합류는 진행 중인 것에만).
    private fun settle(
        shared: CompletableDeferred<Result<TokenSet>?>,
        outcome: Result<TokenSet>?,
    ) {
        synchronized(lock) { if (inflight === shared) inflight = null }
        shared.complete(outcome)
    }
}
