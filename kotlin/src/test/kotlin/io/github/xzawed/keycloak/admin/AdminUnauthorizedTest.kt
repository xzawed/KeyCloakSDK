package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.KeycloakAdminException
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

// admin 401 뒤의 캐시 토큰(X-01 측정 — Kotlin 은 admin 토큰을 keycloak-admin-client 가 소유한다). 그 BearerAuthFilter 의 응답 필터가 401 에
// 보낸 토큰을 TokenManager.invalidate(token) 로 넘기고, 그것은 캐시 토큰이 같을 때만 만료로 표시한다(compare-and-invalidate). SDK 는 고칠 것이
// 없었다 — 이 시험이 그 동작을 고정한다: 다음 호출은 새로 부여해 새 토큰을 보내고, 401 호출의 오류는 그대로이며 다시 보내지 않는다.
internal class AdminUnauthorizedTest {
    @Test
    fun `admin 401 invalidates the cached token - the next call grants anew and sends the new token`() =
        runTest {
            val calls = AtomicInteger()
            AdminStubIdp(resource = { if (calls.incrementAndGet() == 1) 401 to """{"error":"HTTP 401 Unauthorized"}""" else 200 to "[]" })
                .use { idp ->
                    AdminClient(idp.config()).use { admin ->
                        val e = assertFailsWith<KeycloakAdminException.Other> { admin.users().search("a", 0, 10) }
                        assertEquals(401, e.status, "401 호출의 오류는 오늘 그대로다")
                        assertEquals(1, idp.seen.size, "401 을 받은 요청을 다시 보내지 않는다")
                        assertEquals(1, idp.grants.get())

                        admin.users().search("a", 0, 10)
                        println("[AdminUnauthorizedTest] 부여 ${idp.grants.get()} · 보낸 토큰 ${idp.seen.map { it.authorization }}")
                        assertEquals(2, idp.grants.get(), "401 뒤의 다음 호출이 새로 부여하지 않았다")
                        assertEquals(listOf("Bearer tok1", "Bearer tok2"), idp.seen.map { it.authorization })
                    }
                }
        }

    // 401 이 보낸 토큰이 이미 캐시 토큰이 아니면(그 사이 갱신됐다) 캐시를 버리지 않는다 — 응답 필터가 부르는 그 invalidate 를 지난 토큰으로
    // 불러 겹침을 만든다.
    @Test
    fun `admin 401 invalidates only the token it was sent with`() =
        runTest {
            AdminStubIdp().use { idp ->
                AdminClient(idp.config()).use { admin ->
                    val manager = admin.raw().tokenManager()
                    assertEquals("tok1", manager.accessToken.token)
                    assertEquals("tok2", manager.grantToken().token) // 동시에 갱신된 캐시
                    manager.invalidate("tok1") // 지난 토큰이 받은 401
                    admin.users().search("a", 0, 10)
                    assertEquals(2, idp.grants.get(), "지난 토큰의 401 이 새 캐시를 버렸다")
                    assertEquals(listOf("Bearer tok2"), idp.seen.map { it.authorization })
                }
            }
        }
}
