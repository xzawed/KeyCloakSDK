package io.github.xzawed.keycloak

import com.nimbusds.jose.jwk.source.CachingJWKSetSource
import com.nimbusds.jose.jwk.source.JWKSetBasedJWKSource
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

// 다른 호출의 JWKS 조회 뒤에서 기다리는 호출자의 대기 상한(등록부 audit-1218-hardcoding (d)) — Java `JwksRefreshWaitTest` 와 동형.
//
// Nimbus 캐시는 조회를 하나만 내보내고 나머지 호출자를 cacheRefreshTimeout 동안 잠금에서 기다리게 한다. 그 값이 Nimbus
// 기본(15초)이면 설정의 connect + read 타임아웃(기본 40초)이 허용하는 조회가 끝나기 전에 기다리던 호출자가 실패한다.
// ⚠️ 기대값은 리터럴이다 — 설정에서 파생하면 배선을 지운 변이와 같은 식을 계산해 초록으로 남는다.
class JwksRefreshWaitTest {
    private fun refreshWaitOf(config: KeycloakConfig): Long {
        val src = JwtValidator.forRealm(OidcEndpoints.forRealm(config), config, "app").jwkSource()
        val top = assertIs<JWKSetBasedJWKSource<*>>(src).getJWKSetSource()
        return assertIs<CachingJWKSetSource<*>>(top).getCacheRefreshTimeout()
    }

    private fun config(
        connect: Duration = Duration.ofSeconds(10),
        read: Duration = Duration.ofSeconds(30),
    ) = KeycloakConfig(
        serverUrl = "https://kc.example.com",
        realm = "r",
        clientId = "app",
        connectTimeout = connect,
        readTimeout = read,
    )

    @Test
    fun `jwks refresh wait is connect plus read timeout`() {
        assertEquals(
            27_000L,
            refreshWaitOf(config(Duration.ofSeconds(7), Duration.ofSeconds(20))),
            "기다리는 호출자가 조회 하나의 최대 시간(connect + read)보다 먼저 포기한다",
        )
    }

    @Test
    fun `jwks refresh wait defaults to forty seconds not nimbus fifteen`() {
        assertEquals(40_000L, refreshWaitOf(KeycloakConfig(serverUrl = "https://kc.example.com", realm = "r", clientId = "app")))
    }

    // 상한 270초 — Nimbus 는 refresh-ahead(30초) + 대기 상한이 캐시 TTL(300초)을 넘으면 build() 에서
    // IllegalArgumentException 을 던진다(경계가 잡지 않아 공개 API 로 샌다). 정확히 270초는 그대로, 1 ms 넘으면 270초,
    // 두 타임아웃이 각각 Int 최대여도(합이 Int 를 넘는다) 270초다.
    @Test
    fun `jwks refresh wait is capped at 270 s below the cache lifetime`() {
        assertEquals(270_000L, refreshWaitOf(config(Duration.ofSeconds(100), Duration.ofSeconds(170))))
        assertEquals(270_000L, refreshWaitOf(config(Duration.ofSeconds(100), Duration.ofMillis(170_001))))
        val max = Duration.ofMillis(Int.MAX_VALUE.toLong())
        assertEquals(270_000L, refreshWaitOf(config(max, max)))
    }
}
