package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.KeycloakAuthException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

// 동시 호출자는 진행 중인 부여 하나의 결과를 함께 받는다(X-02 — Java `AdminSharedGrantTest` 와 같은 규칙). keycloak-admin-client 의
// TokenManager.getAccessToken() 은 synchronized 로 부여 I/O 를 쥔 채 기다리게 해, 실패하는 부여 앞에서 k 번째 호출자가 k × D 를 기다리고
// 저마다 부여를 다시 보냈다. 이제 도착한 호출자는 진행 중인 부여에 합류한다 — 성공이면 같은 토큰, 실패면 같은 종류 · 메시지의 오류.
internal class AdminSharedGrantTest {
    private val delayMillis = 2_000L // 첫 호출의 RESTEasy 적재(실측 약 0.7초)가 2 × D 안에 들게 넉넉히

    @Test
    fun `admin shared grant - five callers share one failing grant`(): Unit =
        runBlocking {
            AdminStubIdp(grant = {
                Thread.sleep(delayMillis)
                401 to """{"error":"invalid_client"}"""
            }).use { idp ->
                AdminClient(idp.config()).use { admin ->
                    val started = System.nanoTime()
                    val outcomes =
                        (1..5)
                            .map {
                                async(Dispatchers.Default) {
                                    try {
                                        admin.users().search("a", 0, 10)
                                        null
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        e
                                    }
                                }
                            }.awaitAll()
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    println(
                        "[AdminSharedGrantTest] 실패 · ${elapsed}ms · 부여 ${idp.grants.get()} · ${outcomes.map {
                            "${it?.javaClass?.simpleName}(${it?.message})"
                        }}",
                    )
                    outcomes.forEach {
                        assertIs<KeycloakAuthException>(it)
                        assertEquals("Admin token request failed: HTTP 401", it.message)
                    }
                    assertEquals(1, idp.grants.get(), "IdP 는 부여 하나만 봐야 한다")
                    assertTrue(elapsed < 2 * delayMillis, "다섯 호출이 ${elapsed}ms — 부여 하나(${delayMillis}ms)의 두 배를 넘었다")
                    assertTrue(idp.seen.isEmpty(), "토큰 없이 자원 요청이 나갔다 — ${idp.seen}")

                    // 끝난 뒤에 온 호출자는 새 부여를 시작한다(부정 캐시 없음)
                    assertIs<KeycloakAuthException>(runCatching { admin.users().search("a", 0, 10) }.exceptionOrNull())
                    assertEquals(2, idp.grants.get())
                }
            }
        }

    @Test
    fun `admin shared grant - five callers share one successful grant`(): Unit =
        runBlocking {
            AdminStubIdp(grant = { n ->
                Thread.sleep(delayMillis)
                200 to AdminStubIdp.tokenBody("tok$n")
            }).use { idp ->
                AdminClient(idp.config()).use { admin ->
                    val started = System.nanoTime()
                    (1..5).map { async(Dispatchers.Default) { admin.users().search("a", 0, 10) } }.awaitAll()
                    val elapsed = (System.nanoTime() - started) / 1_000_000
                    println("[AdminSharedGrantTest] 성공 · ${elapsed}ms · 부여 ${idp.grants.get()} · ${idp.seen.map { it.authorization }}")
                    assertEquals(1, idp.grants.get())
                    assertEquals(5, idp.seen.size)
                    assertEquals(setOf("Bearer tok1"), idp.seen.map { it.authorization }.toSet())
                }
            }
        }

    // 부여 요청 자신은 합류하지 않는다 — `raw().tokenManager()` 를 직접 부른 부여가 게이트에서 선도가 되어 자기 안에서 한 번 더 부여했다(부여 2).
    @Test
    fun `admin shared grant - a direct token manager grant is one grant request`() =
        runTest {
            AdminStubIdp().use { idp ->
                AdminClient(idp.config()).use { admin ->
                    assertEquals(
                        "tok1",
                        admin
                            .raw()
                            .tokenManager()
                            .accessToken.token,
                    )
                    assertEquals(1, idp.grants.get())
                }
            }
        }

    // 합류해 기다리던 호출이 취소되면 그 호출만 곧바로 끝난다 — 선도의 부여는 그대로 돌고 그 결과는 선도의 것이다.
    @Test
    fun `admin shared grant - a cancelled waiter ends at once and leaves the grant to the leader`(): Unit =
        runBlocking {
            AdminStubIdp(grant = {
                Thread.sleep(delayMillis)
                401 to """{"error":"invalid_client"}"""
            }).use { idp ->
                AdminClient(idp.config()).use { admin ->
                    val leader = async(Dispatchers.Default) { runCatching { admin.users().search("a", 0, 10) }.exceptionOrNull() }
                    while (idp.grants.get() == 0) delay(10) // 선도가 부여 안에 있다
                    val waiter = launch(Dispatchers.Default) { admin.users().search("a", 0, 10) }
                    delay(200)
                    val started = System.nanoTime()
                    waiter.cancelAndJoin()
                    val cancelMillis = (System.nanoTime() - started) / 1_000_000
                    assertTrue(cancelMillis < delayMillis / 2, "기다리던 호출의 취소가 ${cancelMillis}ms — 부여를 기다렸다")
                    assertIs<KeycloakAuthException>(leader.await())
                    assertEquals(1, idp.grants.get())
                }
            }
        }
}
