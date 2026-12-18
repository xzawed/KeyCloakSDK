package io.github.xzawed.keycloak.admin

import jakarta.ws.rs.Priorities
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientRequestFilter
import org.keycloak.admin.client.token.TokenManager
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicReference

/**
 * admin 파사드 호출의 토큰 부여 하나를 동시 호출자가 함께 받는다(X-02 — Java `GrantGate` 와 같은 규칙, Go `singleflight` · Node `#inflight` 선례).
 *
 * 왜: keycloak-admin-client 의 `TokenManager.getAccessToken()` 은 synchronized 로 부여 I/O 를 쥔 채 다른 호출자를 세워 두고, 부여가 실패하면
 * 다음 호출자가 모니터를 얻어 저마다 다시 부여했다 — 실패하는 부여(D) 앞에서 다섯 호출이 5 × D · 부여 다섯(실측 `AdminSharedGrantTest`).
 *
 * 규칙: admin-client 의 `BearerAuthFilter`(대상에 우선순위 없이 등록 — USER)가 `getAccessToken()` 을 부르는 자리를 앞뒤로 감싼다 — 앞
 * 필터(이것, [PRIORITY])와 뒤 필터([after], [AFTER_PRIORITY]). 처음 온 파사드 요청(선도)은 그대로 지나가 제 `BearerAuthFilter` 가 토큰을
 * 얻고(필요하면 부여한다), 그동안 온 요청은 모니터 앞에 서지 않고 선도의 결과를 기다린다. 선도가 토큰을 얻으면 뒤 필터가 알리고(기다린
 * 요청은 이어서 제 `BearerAuthFilter` 로 같은 캐시 토큰을 단다), 실패하면 그 요청은 뒤 필터에 닿지 못하므로 파사드 호출의 끝
 * ([refusingRedirects])이 그 실패를 알린다 — 기다린 요청은 그 예외를 그대로 던진다(같은 종류 · 메시지 — 경계는 [adminCall] 이 오늘처럼 가른다).
 * 결과가 난 뒤에 온 요청은 새 선도다 — 캐시가 비었으면 새로 부여한다(실패를 기억하지 않는다 · 잠들지 않는다).
 *
 * ⚠️ 선도가 `getAccessToken()` 을 따로 한 번 더 부르지 않는다 — 수명이 짧은 토큰(만료 30초 안)은 부를 때마다 갱신돼, 그렇게 하면 요청
 * 하나에 갱신이 둘이었다(실측 `AdminTokenResponseTest` · `BearerTokenGrammarTest` 의 갱신 행).
 * 파사드 호출 밖(`raw()`)과 토큰 · logout 엔드포인트로의 요청(부여 자신)은 건너뛴다 — 끝을 알릴 자리가 없거나 부여 안이다. 토큰을 고정
 * 문자열로 주는 Keycloak(토큰 관리자 없음)과 아직 묶이지 않은 동안([tokens] 가 null)도 건너뛴다.
 */
internal class GrantGate : ClientRequestFilter {
    @Volatile
    internal var tokens: TokenManager? = null

    private val inflight = AtomicReference<CompletableFuture<Unit>?>()

    /** 선도의 `BearerAuthFilter` 가 토큰을 얻은 뒤 — 그 결과(성공)를 알린다([After]). */
    internal val after: ClientRequestFilter = After()

    override fun filter(requestContext: ClientRequestContext) {
        if (tokens == null || !inFacadeCall() || LEADING.get() != null) return
        if (TokenResponseGuard.guardsErrorBody(requestContext.method, requestContext.uri)) return
        while (true) {
            val running = inflight.get()
            if (running != null) {
                join(running)
                return
            }
            val mine = CompletableFuture<Unit>()
            if (inflight.compareAndSet(null, mine)) {
                LEADING.set(this)
                return
            }
        }
    }

    // 결과를 알리기 전에 비운다 — 그 뒤에 온 요청은 새 선도다.
    private fun publish(
        mine: CompletableFuture<Unit>,
        failure: Throwable?,
    ) {
        inflight.compareAndSet(mine, null)
        if (failure == null) mine.complete(Unit) else mine.completeExceptionally(failure)
    }

    private fun join(running: CompletableFuture<Unit>) {
        try {
            running.get()
        } catch (shared: ExecutionException) {
            val failure = shared.cause ?: shared
            if (failure is IOException) throw failure
            throw failure as? RuntimeException ?: failure as? Error ?: IOException(failure)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("interrupted while waiting for the admin token grant")
        }
    }

    /**
     * 뒤 필터 — 상태가 없다. ⚠️ 부여 자신(토큰 엔드포인트로의 요청)도 같은 스레드에서 이 필터를 지난다 — 그것은 아직 결과가 아니다(실측: 거기서
     * 알리면 기다린 호출이 풀려 모니터 앞에 줄을 섰다 — 부여 다섯). 람다가 아니라 이름 있는 클래스다 — 람다의 숨은 클래스는 이름으로 적재되지 않아
     * 파사드를 걷는 시험(HostilePathMatrixTest)이 실패했다(실측).
     */
    private class After : ClientRequestFilter {
        override fun filter(requestContext: ClientRequestContext) {
            if (!TokenResponseGuard.guardsErrorBody(requestContext.method, requestContext.uri)) settle(null)
        }
    }

    internal companion object {
        // admin-client 의 BearerAuthFilter(USER)보다 앞 — 그 필터가 모니터에 닿기 전에 합류한다
        internal const val PRIORITY: Int = Priorities.AUTHENTICATION

        // BearerAuthFilter(USER) 바로 뒤 — 선도가 토큰을 얻었다
        internal const val AFTER_PRIORITY: Int = Priorities.USER + 1

        // 지금 스레드가 선도인 게이트(파사드 호출은 IO 스레드 하나에서 동기로 돈다) — 그 게이트의 진행 중 부여([inflight])가 이 스레드의 것이다:
        // 그것을 비우는 것은 선도뿐이다
        private val LEADING = ThreadLocal<GrantGate?>()

        /**
         * 지금 스레드가 선도로 남아 있으면 그 결과를 알린다 — [failure] 가 null 이면 성공이다. 뒤 필터와 파사드 호출의 끝([refusingRedirects])이
         * 부른다: 선도의 요청이 뒤 필터에 닿지 못하고 끝났으면(부여 실패 · 취소) 그 예외가 결과다.
         */
        internal fun settle(failure: Throwable?) {
            val gate = LEADING.get() ?: return
            LEADING.remove()
            gate.inflight.get()?.let { gate.publish(it, failure) }
        }
    }
}
