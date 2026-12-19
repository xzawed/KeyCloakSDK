package io.github.xzawed.keycloak

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal class TokenProviderTest {
    private fun tokenSet(
        accessToken: String,
        expiresAt: Instant?,
    ) = TokenSet(accessToken, null, null, "Bearer", null, expiresAt)

    @Test
    fun `first accessToken call fetches once and returns its accessToken`() =
        runTest {
            val fixed = Instant.parse("2026-01-01T00:00:00Z")
            val clock = Clock.fixed(fixed, ZoneOffset.UTC)
            val calls = AtomicInteger(0)
            val provider =
                ClientCredentialsTokenProvider(
                    fetch = {
                        calls.incrementAndGet()
                        tokenSet("token-1", fixed.plusSeconds(300))
                    },
                    clock = clock,
                )

            val result = provider.accessToken()

            assertEquals("token-1", result)
            assertEquals(1, calls.get())
        }

    @Test
    fun `second call within validity returns cached token without refetching`() =
        runTest {
            val fixed = Instant.parse("2026-01-01T00:00:00Z")
            val clock = Clock.fixed(fixed, ZoneOffset.UTC)
            val calls = AtomicInteger(0)
            val provider =
                ClientCredentialsTokenProvider(
                    fetch = {
                        calls.incrementAndGet()
                        tokenSet("token-1", fixed.plusSeconds(300))
                    },
                    clock = clock,
                )

            provider.accessToken()
            val second = provider.accessToken()

            assertEquals("token-1", second)
            assertEquals(1, calls.get())
        }

    @Test
    fun `fetch is called again after the cached token expires`() =
        runTest {
            val start = Instant.parse("2026-01-01T00:00:00Z")
            var now = start
            val mutableClock =
                object : Clock() {
                    override fun getZone() = ZoneOffset.UTC

                    override fun withZone(zone: java.time.ZoneId?) = this

                    override fun instant() = now
                }
            val calls = AtomicInteger(0)
            val provider =
                ClientCredentialsTokenProvider(
                    fetch = {
                        val n = calls.incrementAndGet()
                        tokenSet("token-$n", now.plusSeconds(60))
                    },
                    clock = mutableClock,
                    skew = Duration.ofSeconds(30),
                )

            val first = provider.accessToken()
            assertEquals("token-1", first)
            assertEquals(1, calls.get())

            // advance clock well past expiry (60s validity, 30s skew)
            now = start.plusSeconds(120)

            val second = provider.accessToken()
            assertEquals("token-2", second)
            assertEquals(2, calls.get())
        }

    @Test
    fun `concurrent callers single-flight to exactly one fetch`() =
        runTest {
            val fixed = Instant.parse("2026-01-01T00:00:00Z")
            val clock = Clock.fixed(fixed, ZoneOffset.UTC)
            val calls = AtomicInteger(0)
            val provider =
                ClientCredentialsTokenProvider(
                    fetch = {
                        calls.incrementAndGet()
                        delay(100)
                        tokenSet("token-1", fixed.plusSeconds(300))
                    },
                    clock = clock,
                )

            val results =
                (1..10)
                    .map { async { provider.accessToken() } }
                    .awaitAll()

            assertEquals(1, calls.get())
            assertEquals(List(10) { "token-1" }, results)
        }

    // 진행 중인 부여에 합류한 호출자는 그 결과를 받는다(X-02) — 실패도. 전에는 Mutex 를 쥔 채 부여해 실패 뒤 다음 대기자가 저마다 다시
    // 부여했다(k 번째 호출자가 k × D). 가상 시간: 다섯 호출의 끝이 D 하나 안이고, fetch 는 한 번이다.
    @Test
    fun `shared grant - concurrent callers share one failing fetch`() =
        runTest {
            val calls = AtomicInteger(0)
            val provider =
                ClientCredentialsTokenProvider(
                    fetch = {
                        calls.incrementAndGet()
                        delay(1_000)
                        throw KeycloakAuthException("grant failed", oauthError = "invalid_client")
                    },
                )
            val started = testScheduler.currentTime
            val outcomes = (1..5).map { async { runCatching { provider.accessToken() }.exceptionOrNull() } }.awaitAll()
            val elapsed = testScheduler.currentTime - started
            outcomes.forEach {
                assertIs<KeycloakAuthException>(it)
                assertEquals("grant failed", it.message)
            }
            assertEquals(1, calls.get(), "fetch 는 한 번이어야 한다")
            assertTrue(elapsed < 2_000, "다섯 호출이 ${elapsed}ms(가상) — 부여 하나의 두 배를 넘었다")

            // 끝난 뒤에 온 호출자는 새로 부여한다 — 실패를 기억하지 않는다
            assertIs<KeycloakAuthException>(runCatching { provider.accessToken() }.exceptionOrNull())
            assertEquals(2, calls.get())
        }

    @Test
    fun `shared grant - concurrent callers share one successful fetch`() =
        runTest {
            val fixed = Instant.parse("2026-01-01T00:00:00Z")
            val calls = AtomicInteger(0)
            val provider =
                ClientCredentialsTokenProvider(
                    fetch = {
                        val n = calls.incrementAndGet()
                        delay(1_000)
                        tokenSet("token-$n", fixed.plusSeconds(300))
                    },
                    clock = Clock.fixed(fixed, ZoneOffset.UTC),
                )
            val results = (1..5).map { async { provider.accessToken() } }.awaitAll()
            assertEquals(1, calls.get())
            assertEquals(List(5) { "token-1" }, results)
        }

    // 합류한 호출자의 취소는 선도의 부여를 끊지 않고, 선도가 취소되면 기다리던 호출자가 새 선도로 부여한다(취소는 공유하지 않는다).
    @Test
    fun `shared grant - a cancelled leader does not fail the callers that joined it`() =
        runTest {
            val fixed = Instant.parse("2026-01-01T00:00:00Z")
            val calls = AtomicInteger(0)
            val provider =
                ClientCredentialsTokenProvider(
                    fetch = {
                        val n = calls.incrementAndGet()
                        delay(1_000)
                        tokenSet("token-$n", fixed.plusSeconds(300))
                    },
                    clock = Clock.fixed(fixed, ZoneOffset.UTC),
                )
            val leader = async { provider.accessToken() }
            testScheduler.runCurrent()
            val follower = async { provider.accessToken() }
            testScheduler.runCurrent()
            leader.cancel()
            assertEquals("token-2", follower.await())
            assertEquals(2, calls.get())
        }

    // ⚠️ 이 생성자의 `skew` 기본값은 `TokenSet.isExpired` 의 기본값과 **별개의 사본**이다 —
    // provider 는 자기 필드를 `isExpired(clock, skew)` 로 항상 넘기므로 `TokensTest` 의 핀이
    // 여기를 덮지 않는다. 그래서 같은 계약을 여기서 따로 잰다(둘 다 어느 가드도 안 보던 자리다).
    //
    // ⚠️ **`30` 을 다시 적지 않는다** — `KeycloakConfig` 를 인자 없이 만들어 파생한다.
    private fun derivedClockSkew(): Duration = KeycloakConfig(serverUrl = "http://kc.example", realm = "r", clientId = "c").clockSkew

    @Test
    fun `constructor default skew equals KeycloakConfig clockSkew`() =
        runTest {
            val skew = derivedClockSkew()
            val start = Instant.parse("2026-01-01T00:00:00Z")
            var now = start
            val movingClock =
                object : Clock() {
                    override fun getZone() = ZoneOffset.UTC

                    override fun withZone(zone: java.time.ZoneId?): Clock = this

                    override fun instant(): Instant = now
                }

            // (1) 기본값이 **커지면** 잡는다 — skew 의 두 배를 사는 토큰은 받은 뒤 skew-1ms 에 아직 캐시여야 한다(skew 보다 짧게 사는
            // 토큰은 앞당김이 그 반이라 skew 를 재지 못한다 — 그래서 skew+1ms 토큰이 아니다).
            val tightCalls = AtomicInteger(0)
            val tight =
                ClientCredentialsTokenProvider(
                    fetch = {
                        tightCalls.incrementAndGet()
                        tokenSet("tight", start.plus(skew).plus(skew))
                    },
                    clock = movingClock,
                )
            tight.accessToken()
            now = start.plus(skew).minusMillis(1)
            tight.accessToken()
            assertEquals(1, tightCalls.get(), "기본 skew 가 config.clockSkew($skew) 보다 크다 — 너무 일찍 재발급한다")

            // (2) 기본값이 **작아지면** 잡는다 — skew+1ms 를 지나면 재발급이어야 한다.
            val wideCalls = AtomicInteger(0)
            val wide =
                ClientCredentialsTokenProvider(
                    fetch = {
                        wideCalls.incrementAndGet()
                        tokenSet("wide", start.plus(skew).plus(skew))
                    },
                    clock = movingClock,
                )
            now = start
            wide.accessToken()
            now = start.plus(skew).plusMillis(1)
            wide.accessToken()
            assertEquals(2, wideCalls.get(), "기본 skew 가 config.clockSkew($skew) 보다 작다 — 만료 직전 토큰을 계속 쓴다")
        }

    // ── short-lived token — 앞당김은 expires_in > skew 일 때만 skew 이고, 아니면 floor(expires_in / 2) 다. 예전에는 expires_in <= skew(30)
    // 인 토큰을 캐시하지 않아 호출마다 새로 부여받았다. ──

    private class MovingClock(
        var now: Instant = Instant.parse("2026-12-19T00:00:00Z"),
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant() = now
    }

    /** 부를 때마다 받은 때(그 시계) + [expiresIn] 초에 만료되는 token-1, token-2, … — AuthClient 가 그 시각에 부여받은 것처럼. */
    private fun livingProvider(
        expiresIn: Long,
        clock: MovingClock,
        calls: AtomicInteger,
    ) = ClientCredentialsTokenProvider(
        fetch = { tokenSet("token-${calls.incrementAndGet()}", clock.now.plusSeconds(expiresIn)) },
        clock = clock,
        skew = Duration.ofSeconds(30),
    )

    @Test
    fun `short-lived token cached across two calls`() =
        runTest {
            val calls = AtomicInteger(0)
            val provider = livingProvider(20, MovingClock(), calls)
            assertEquals("token-1", provider.accessToken())
            assertEquals("token-1", provider.accessToken())
            assertEquals(1, calls.get(), "expires_in 20 · skew 30 → 앞당김 10s — 캐시된다")
        }

    @Test
    fun `short-lived token cached until its lead then regranted`() =
        runTest {
            val clock = MovingClock()
            val calls = AtomicInteger(0)
            val provider = livingProvider(20, clock, calls)
            assertEquals("token-1", provider.accessToken())
            clock.now = clock.now.plusSeconds(9) // 받은 때 + 20 - 10 의 1s 전
            assertEquals("token-1", provider.accessToken())
            clock.now = clock.now.plusSeconds(1) // 받은 때 + 10 — 앞당김을 지났다
            assertEquals("token-2", provider.accessToken())
            assertEquals(2, calls.get())
        }

    /** 대조군 — skew 보다 긴 토큰은 앞당김이 skew 그대로다: 60(그대로 30) · 300(반이면 150). */
    @Test
    fun `short-lived token cached control - a longer token keeps the skew lead`() =
        runTest {
            for (expiresIn in listOf(60L, 300L)) {
                val clock = MovingClock()
                val calls = AtomicInteger(0)
                val provider = livingProvider(expiresIn, clock, calls)
                assertEquals("token-1", provider.accessToken())
                clock.now = clock.now.plusSeconds(expiresIn - 31) // 받은 때 + expires_in - 30 의 1s 전
                assertEquals("token-1", provider.accessToken(), "expires_in $expiresIn")
                clock.now = clock.now.plusSeconds(1)
                assertEquals("token-2", provider.accessToken(), "expires_in $expiresIn")
                assertEquals(2, calls.get())
            }
        }
}
