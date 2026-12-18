package io.github.xzawed.keycloak

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.JWKSelector
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.JWKSetBasedJWKSource
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator
import com.nimbusds.jose.jwk.source.JWKSetSource
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import java.io.Closeable
import java.net.InetSocketAddress
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// JVM refresh-ahead 스레드 누수(X-03 — Java `JwksRefreshThreadTest` 와 같은 규칙). Nimbus 의 `JWKSourceBuilder…cache(...)` 는
// refresh-ahead 를 켠 채 검증기마다 단일 스레드 실행기(데몬이 아닌 스레드)를 만들고 닫지 않았다 — 검증기 20 개 → 살아 있는 스레드
// 20 개, JVM 종료가 늦어졌다. 이제 프로세스에 하나 · 지연 생성 · 데몬 스레드(`keycloak-sdk-jwks-refresh-<n>`)의 공유 실행기다.
//
// 시계: refresh-ahead 는 캐시 TTL 의 마지막 30초에 온 검증이 연다 — JwksMaxAgeTest 와 같은 방법으로 forRealm 이 만든 체인의 맨 위
// 어댑터만 가짜 시계로 바꿔 299초로 보낸다(체인 · 실행기는 운영 그대로).
internal class JwksRefreshThreadTest {
    @Test
    fun `twenty validators driving refresh-ahead leave no non-daemon refresh thread and a bounded pool`() =
        runTest {
            val k1 = RSAKeyGenerator(2048).keyID("k1").generate()
            Idp(k1).use { idp ->
                val before = Thread.getAllStackTraces().keys.toSet()
                val now = AtomicLong(System.currentTimeMillis())
                val rigs = (1..20).map { rig(idp, now) }
                rigs.forEach { assertEquals("k1", it.validator.validate(it.token(k1)).subject) }
                assertEquals(20, idp.hits.get(), "검증기마다 한 번 가져온다")

                now.addAndGet(299_000L) // 마지막 30초 — 검증마다 백그라운드 조회 하나
                rigs.forEach { assertEquals("k1", it.validator.validate(it.token(k1)).subject) }
                assertEquals(40, settle(idp.hits), "refresh-ahead 가 검증기마다 한 번 돌았어야 한다 — 시험이 공허하다")

                val created = Thread.getAllStackTraces().keys.filter { it.isAlive && it !in before }
                println("[JwksRefreshThreadTest] 새로 생긴 스레드: ${created.map { "${it.name}(daemon=${it.isDaemon})" }}")
                val nonDaemon = created.filter { !it.isDaemon }
                assertTrue(nonDaemon.isEmpty(), "데몬이 아닌 스레드가 남았다 — JVM 종료를 막는다: ${nonDaemon.map { it.name }}")
                val refresh = Thread.getAllStackTraces().keys.filter { it.name.startsWith("keycloak-sdk-jwks-refresh-") }
                assertTrue(refresh.isNotEmpty(), "refresh-ahead 가 공유 실행기에서 돌지 않았다")
                assertTrue(refresh.all { it.isDaemon })
                assertTrue(refresh.size <= 4, "공유 실행기의 스레드가 상한(4)을 넘었다: ${refresh.size}") // 리터럴 — 상수를 따라가지 않는다
            }
        }

    @Test
    fun `AuthClient close closes its validator's key source`() {
        val config = KeycloakConfig(serverUrl = "https://kc.example.com", realm = "r", clientId = "app")
        val endpoints = OidcEndpoints.forRealm(config)
        val closed = AtomicInteger()
        val source =
            object : JWKSource<SecurityContext>, Closeable {
                override fun get(
                    jwkSelector: JWKSelector,
                    context: SecurityContext?,
                ): List<JWK> = emptyList()

                override fun close() {
                    closed.incrementAndGet()
                }
            }
        val validator = JwtValidator.withJwkSource(source, endpoints.issuer, "app", setOf(JWSAlgorithm.RS256), config.clockSkew)
        AuthClient(config, endpoints, validator).close()
        assertEquals(1, closed.get(), "AuthClient.close() 가 검증기의 키 원천을 닫지 않았다")
    }

    @Test
    fun `AuthClient close without a validator or with a non-closeable source does nothing`() {
        val config = KeycloakConfig(serverUrl = "https://kc.example.com", realm = "r", clientId = "app")
        val endpoints = OidcEndpoints.forRealm(config)
        AuthClient(config).close() // 검증기를 만든 적 없다 — 만들지도 않는다
        val static = JwtValidator.withStaticJwks(JWKSet(), endpoints.issuer, "app")
        AuthClient(config, endpoints, static).close()
    }

    // ── 도구 (JwksMaxAgeTest 와 같은 어댑터) ──

    private fun rig(
        idp: Idp,
        now: AtomicLong,
    ): Rig {
        val config = KeycloakConfig(serverUrl = idp.baseUrl(), realm = "r", clientId = "app")
        val endpoints = OidcEndpoints.forRealm(config)
        val production = JwtValidator.forRealm(endpoints, config, "app")
        val clocked =
            JwtValidator.withJwkSource(
                FakeClockJwkSource(production.jwkSource(), now),
                endpoints.issuer,
                "app",
                setOf(JWSAlgorithm.RS256),
                config.clockSkew,
            )
        return Rig(clocked, endpoints.issuer)
    }

    private class Rig(
        val validator: JwtValidator,
        private val issuer: String,
    ) {
        fun token(key: RSAKey): String {
            val jwt =
                SignedJWT(
                    JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build(),
                    JWTClaimsSet
                        .Builder()
                        .claim("typ", "Bearer")
                        .issuer(issuer)
                        .audience("app")
                        .subject(key.keyID)
                        .expirationTime(Date(System.currentTimeMillis() + 600_000))
                        .build(),
                )
            jwt.sign(RSASSASigner(key))
            return jwt.serialize()
        }
    }

    private class FakeClockJwkSource(
        production: JWKSource<SecurityContext>,
        private val now: AtomicLong,
    ) : JWKSource<SecurityContext> {
        @Suppress("UNCHECKED_CAST")
        private val chain: JWKSetSource<SecurityContext> =
            (production as JWKSetBasedJWKSource<*>).getJWKSetSource() as JWKSetSource<SecurityContext>

        override fun get(
            jwkSelector: JWKSelector,
            context: SecurityContext?,
        ): List<JWK> {
            val currentTime = now.get()
            val jwkSet = chain.getJWKSet(JWKSetCacheRefreshEvaluator.noRefresh(), currentTime, context)
            var select = jwkSelector.select(jwkSet)
            if (select.isEmpty()) {
                val recentJwkSet =
                    chain.getJWKSet(JWKSetCacheRefreshEvaluator.referenceComparison(jwkSet), currentTime, context)
                select = jwkSelector.select(recentJwkSet)
            }
            return select
        }
    }

    private fun settle(hits: AtomicInteger): Int {
        var seen: Int
        do {
            seen = hits.get()
            Thread.sleep(300)
        } while (hits.get() != seen)
        return seen
    }

    private class Idp(
        vararg keys: RSAKey,
    ) : Closeable {
        val hits = AtomicInteger()
        private val body: ByteArray = JWKSet(keys.map { it.toPublicJWK() }).toString().toByteArray()

        private val server: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/realms/r/protocol/openid-connect/certs") { ex ->
                    hits.incrementAndGet()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                start()
            }

        fun baseUrl(): String = "http://127.0.0.1:${server.address.port}"

        override fun close() = server.stop(0)
    }
}
