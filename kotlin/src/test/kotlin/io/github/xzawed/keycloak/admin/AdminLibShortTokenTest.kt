package io.github.xzawed.keycloak.admin

import kotlinx.coroutines.runBlocking
import org.keycloak.common.util.Time
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

// admin 토큰 캐시의 앞당김 — 수명(expires_in)이 시계 스큐(30 초)보다 길면 30 초, 아니면 그 절반(내림)이다(등록부
// admin-lib-token-min-validity-30 — 다른 공급자의 token-cache-margin-is-clock-skew 와 같은 규칙, Go cacheLifetime · Java
// AdminLibShortTokenTest 와 같은 행). keycloak-admin-client 의 TokenManager 는 고정 30 초(DEFAULT_MIN_VALIDITY)를 앞당겨, 수명이 30 초
// 이하인 토큰을 받자마자 만료로 보았다 — 파사드 호출마다 client-credentials 부여가 하나씩 나갔다(실측: expires_in 20 에 호출 둘 · 부여 둘).
//
// 시각은 admin-client 의 시계(Time — 초 단위, 정적 오프셋)를 옮겨 잰다. 오프셋은 경계에서 1 초 넘게 떨어뜨린다 — 그 시계가 초 단위라
// 부여와 다음 호출 사이에 초가 넘어갈 수 있다.
class AdminLibShortTokenTest {
    @AfterTest
    fun resetClock() {
        Time.setOffset(0)
    }

    private fun body(
        token: String,
        expiresIn: String?,
    ): String = """{"access_token":"$token","token_type":"Bearer"""" + (expiresIn?.let { ""","expires_in":$it""" } ?: "") + "}"

    private fun idp(expiresIn: (Int) -> String?): AdminStubIdp = AdminStubIdp(grant = { n -> 200 to body("tok$n", expiresIn(n)) })

    private suspend fun AdminClient.read() {
        users().search("a", 0, 10)
    }

    // 수명 20 초 — 앞당김 10 초: 10 초 동안 다시 쓰고, 그 뒤에 다시 부여한다.
    @Test
    fun adminLibShortTokenCachedUntilHalfItsLifetime(): Unit =
        runBlocking {
            idp { "20" }.use { idp ->
                AdminClient(idp.config()).use { admin ->
                    admin.read()
                    admin.read()
                    assertEquals(1, idp.grants.get(), "수명 20 초 토큰을 곧바로 다시 부여받았다")
                    Time.setOffset(8)
                    admin.read()
                    assertEquals(1, idp.grants.get(), "8 초 뒤(앞당김 10 초 전)에 다시 부여받았다")
                    Time.setOffset(11)
                    admin.read()
                    assertEquals(2, idp.grants.get(), "11 초 뒤(수명의 절반 지남)에도 캐시 토큰을 보냈다")
                    assertEquals(
                        listOf("Bearer tok1", "Bearer tok1", "Bearer tok1", "Bearer tok2"),
                        idp.seen.map { it.authorization },
                    )
                }
            }
        }

    // 수명 30 초(스큐와 같다) — 앞당김 15 초. 스큐 이하는 절반이다.
    @Test
    fun adminLibShortTokenAtTheSkewUsesHalf(): Unit =
        runBlocking {
            idp { "30" }.use { idp ->
                AdminClient(idp.config()).use { admin ->
                    admin.read()
                    Time.setOffset(13)
                    admin.read()
                    assertEquals(1, idp.grants.get(), "13 초 뒤(앞당김 15 초 전)에 다시 부여받았다")
                    Time.setOffset(16)
                    admin.read()
                    assertEquals(2, idp.grants.get())
                }
            }
        }

    // 수명 60 초 — 앞당김은 오늘처럼 30 초다(긴 토큰의 동작은 바뀌지 않는다).
    @Test
    fun adminLibShortTokenLongTokenKeepsTheThirtySecondLead(): Unit =
        runBlocking {
            idp { "60" }.use { idp ->
                AdminClient(idp.config()).use { admin ->
                    admin.read()
                    Time.setOffset(28)
                    admin.read()
                    assertEquals(1, idp.grants.get())
                    Time.setOffset(31)
                    admin.read()
                    assertEquals(2, idp.grants.get(), "31 초 뒤(앞당김 30 초 지남)에도 캐시 토큰을 보냈다")
                }
            }
        }

    // 짧은 토큰 뒤에 온 긴 토큰 — 앞당김은 그 응답의 수명에서 다시 정한다(앞 토큰의 앞당김이 남지 않는다).
    @Test
    fun adminLibShortTokenLeadFollowsEachTokenResponse(): Unit =
        runBlocking {
            idp { n -> if (n == 1) "20" else "60" }.use { idp ->
                AdminClient(idp.config()).use { admin ->
                    admin.read()
                    Time.setOffset(11)
                    admin.read() // 부여 둘 — 수명 60 초
                    assertEquals(2, idp.grants.get())
                    Time.setOffset(11 + 28)
                    admin.read()
                    assertEquals(2, idp.grants.get())
                    Time.setOffset(11 + 31)
                    admin.read()
                    assertEquals(3, idp.grants.get(), "60 초 토큰에 앞 토큰의 앞당김(10 초)이 남았다")
                }
            }
        }

    // 규칙 자체 — 스큐보다 길면 30, 아니면 절반(내림), 0 이하는 30(오늘처럼 캐시하지 않는다).
    @Test
    fun adminLibShortTokenLeadRule() {
        assertEquals(
            listOf(30L, 30L, 15L, 10L, 2L, 0L, 30L, 30L),
            listOf(300L, 31L, 30L, 20L, 5L, 1L, 0L, -5L).map { TokenLead.lead(it) },
        )
    }

    // 수명 0 · 음수 · 없음은 캐시하지 않는다 — 오늘처럼 호출마다 부여한다.
    @Test
    fun adminLibShortTokenUnknownLifetimeIsNotCached(): Unit =
        runBlocking {
            for (expiresIn in listOf("0", "-5", null)) {
                idp { expiresIn }.use { idp ->
                    AdminClient(idp.config()).use { admin ->
                        admin.read()
                        admin.read()
                        assertEquals(2, idp.grants.get(), "expires_in $expiresIn 을 캐시했다")
                    }
                }
            }
        }
}
