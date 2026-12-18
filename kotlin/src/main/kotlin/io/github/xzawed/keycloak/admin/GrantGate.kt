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
 * admin 레인의 토큰 부여 하나를 동시 호출자가 함께 받는다(X-02 — Java `GrantGate` 와 같은 규칙, Go `singleflight` · Node `#inflight` 선례).
 *
 * 왜: keycloak-admin-client 의 `TokenManager.getAccessToken()` 은 synchronized 로 부여 I/O 를 쥔 채 다른 호출자를 세워 두고, 부여가 실패하면
 * 다음 호출자가 모니터를 얻어 저마다 다시 부여했다 — 실패하는 부여(D) 앞에서 다섯 호출이 5 × D · 부여 다섯(실측 `AdminSharedGrantTest`).
 *
 * 규칙: 요청 필터로 admin-client 의 `BearerAuthFilter`(대상에 우선순위 없이 등록 — USER)보다 먼저 돈다. 처음 온 호출자(선도)가
 * `getAccessToken()` 을 부르고(필요하면 그 안에서 부여한다), 그것이 도는 동안 온 호출자는 모니터 앞에 서지 않고 그 결과를 기다린다 — 성공이면
 * 이어서 `BearerAuthFilter` 가 같은 캐시 토큰을 단다, 실패면 선도가 받은 그 예외를 그대로 던진다(같은 종류 · 메시지 — 경계는 [adminCall] 이
 * 오늘처럼 가른다). 결과가 난 뒤에 온 호출자는 새 선도다 — 캐시가 비었으면 새로 부여한다(실패를 기억하지 않는다 · 잠들지 않는다).
 *
 * 선도의 부여 요청도 같은 클라이언트를 지나 이 필터에 다시 온다 — 그 스레드([inside])와 토큰 · logout 엔드포인트로의 요청은 건너뛴다. 토큰을 고정 문자열로 주는 Keycloak(토큰
 * 관리자 없음)과 아직 묶이지 않은 동안([tokens] 가 null)도 건너뛴다.
 */
internal class GrantGate : ClientRequestFilter {
    @Volatile
    internal var tokens: TokenManager? = null

    private val inflight = AtomicReference<CompletableFuture<Unit>?>()

    override fun filter(requestContext: ClientRequestContext) {
        val manager = tokens ?: return
        // 토큰 · logout 엔드포인트로의 요청은 부여 자신이다 — 거기서 기다리면 `raw().tokenManager()` 를 직접 부른 호출자의 부여가 자기
        // 안에서 한 번 더 부여했다(실측: 첫 getAccessToken 이 부여 2)
        if (inside.get() == true || TokenResponseGuard.guardsErrorBody(requestContext.method, requestContext.uri)) return
        while (true) {
            val running = inflight.get()
            if (running != null) {
                join(running)
                return
            }
            val mine = CompletableFuture<Unit>()
            if (!inflight.compareAndSet(null, mine)) continue
            lead(manager, mine)
            return
        }
    }

    private fun lead(
        manager: TokenManager,
        mine: CompletableFuture<Unit>,
    ) {
        inside.set(true)
        try {
            manager.accessToken
        } catch (failure: Throwable) {
            inflight.compareAndSet(mine, null) // 결과를 알리기 전에 비운다 — 그 뒤에 온 호출자는 새 부여를 시작한다
            mine.completeExceptionally(failure)
            throw failure
        } finally {
            inside.remove()
        }
        inflight.compareAndSet(mine, null)
        mine.complete(Unit)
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

    internal companion object {
        // admin-client 의 BearerAuthFilter(USER)보다 앞 — 그 필터가 모니터에 닿기 전에 합류한다
        internal const val PRIORITY: Int = Priorities.AUTHENTICATION

        // 지금 스레드가 선도로 부여하는 중인가 — 그 부여 요청이 이 필터에 다시 와도 기다리지 않는다
        private val inside = ThreadLocal<Boolean>()
    }
}
