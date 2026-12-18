package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.KeycloakConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

// admin 레인의 풀(RESTEasy 기본 경로당 50)을 넘는 동시 호출은 실패하지 않는다 — Java `AdminPoolLeaseTest` 와 같은 규칙. auth 레인
// (BoundedTransport)과 달리 연결 빌리기에 연결 타임아웃을 걸지 않는다: RESTEasy 의 connectionCheckoutTimeout 기본이 -1 이라 요청 구성에 빌리기
// 시한이 실리지 않고(먼저 빌린 호출은 저마다 응답 마감이 묶는다), 응답 마감은 보낸 때부터다(AdminEngine.Exchange). 연결 1 초 · 읽기 3 초 ·
// 응답 2 초에 60 호출 — 기다린 10 호출도 기다림 2 초 + 응답 2 초로 성공한다(등록부 jvm-transport-50-per-route).
// ⚠️ 단언하는 것은 그 조건의 행동(60 성공)뿐이다 — 빌리기 시한 -1(끝없음)은 javap 로 잰 근거이고 여기서 고정하지 않는다.
internal class AdminPoolLeaseTest {
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `admin pool lease - sixty concurrent calls over the per-route cap wait and succeed`(): Unit =
        runBlocking {
            val open = AtomicInteger()
            val peak = AtomicInteger()
            AdminStubIdp(resource = {
                peak.accumulateAndGet(open.incrementAndGet(), Math::max)
                Thread.sleep(2_000)
                open.decrementAndGet()
                200 to """{"id":"u1","username":"alice"}"""
            }).use { idp ->
                val config =
                    KeycloakConfig(
                        idp.baseUrl(),
                        "r",
                        "c",
                        "s".toCharArray(),
                        connectTimeout = Duration.ofSeconds(1),
                        readTimeout = Duration.ofSeconds(3),
                    )
                AdminClient(config).use { admin ->
                    admin.users().get("u1") // 토큰 · RESTEasy 적재를 데운다
                    val start = System.nanoTime()
                    val outcomes =
                        (1..60)
                            .map {
                                async(Dispatchers.IO) {
                                    try {
                                        admin.users().get("u1").username
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        "${e.javaClass.simpleName}(${e.message}) <- ${e.cause?.javaClass?.simpleName}(${e.cause?.message})"
                                    }
                                }
                            }.awaitAll()
                            .groupingBy { it }
                            .eachCount()
                    val millis = (System.nanoTime() - start) / 1_000_000
                    println("[AdminPoolLeaseTest] 동시 60 (연결 1 s · 읽기 3 s · 지연 2 s) → $millis ms · 동시 최고 $peak · 결말 $outcomes")
                    assertEquals(mapOf("alice" to 60), outcomes)
                }
            }
        }
}
