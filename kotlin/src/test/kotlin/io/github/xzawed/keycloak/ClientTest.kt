package io.github.xzawed.keycloak

import io.github.xzawed.keycloak.admin.AdminClient
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

// ClientTest — KeycloakClient 파사드의 지연 생성/close 계약을 검증한다: auth 즉시 생성·admin 지연 생성·
// close()가 미접근 admin을 강제로 실현시키지 않음(핵심 불변식)·admin 접근이 팩토리를 한 번 부름·close()가
// auth와(실현됐다면) admin 둘 다 정리함. 실 `AdminClient(config)`는 KeycloakBuilder로 실 JAX-RS 클라이언트를
// 만들므로 여기서는 절대 실현하지 않는다(대신 `error(...)` 던지는 lazy 팩토리 또는 MockK로 대체) — 오직
// "admin이 실제로 접근됐는가"만 검증하고 admin 자체의 행동은 T8(AdminBoundaryTest)이 이미 커버한다.
internal class ClientTest {
    private fun config() =
        KeycloakConfig(
            serverUrl = "http://localhost:8080",
            realm = "r",
            clientId = "app",
            clientSecret = "secret".toCharArray(),
        )

    @Test
    fun `create eagerly builds auth and leaves admin uninitialized`() {
        val client = KeycloakClient.create(config())

        assertNotNull(client.auth)
        assertFalse(client.isAdminInitialized())
    }

    @Test
    fun `close without ever accessing admin does not initialize it`() {
        // 실 create()를 쓴다 — admin lazy 블록이 실현되면 AdminClient(config)가 실 KeycloakBuilder.build()를
        // 트리거하므로, 이 테스트가 GREEN이라는 사실 자체가 "close()가 admin을 강제생성하지 않는다"는
        // 핵심 불변식의 증거다(실현됐다면 네트워크 없는 단위테스트가 느려지거나 실패했을 것).
        val client = KeycloakClient.create(config())

        client.close()

        assertFalse(client.isAdminInitialized())
    }

    @Test
    fun `close invokes auth close`() {
        val auth = mockk<AuthClient>(relaxed = true)
        val client =
            KeycloakClient(
                config(),
                auth,
                lazy { error("admin must not be realized when it was never accessed") },
            )

        client.close()

        verify(exactly = 1) { auth.close() }
    }

    @Test
    fun `accessing admin builds it exactly once`() {
        val adminMock = mockk<AdminClient>(relaxed = true)
        var builds = 0
        val client =
            KeycloakClient(
                config(),
                AuthClient(config()),
                lazy {
                    builds++
                    adminMock
                },
            )

        val first = client.admin
        val second = client.admin

        assertTrue(client.isAdminInitialized())
        assertEquals(1, builds)
        assertSame(adminMock, first)
        assertSame(adminMock, second)
    }

    @Test
    fun `close after accessing admin closes both auth and admin`() {
        val auth = mockk<AuthClient>(relaxed = true)
        val adminMock = mockk<AdminClient>(relaxed = true)
        val client = KeycloakClient(config(), auth, lazy { adminMock })

        client.admin
        client.close()

        verify(exactly = 1) { auth.close() }
        verify(exactly = 1) { adminMock.close() }
    }

    @Test
    fun `admin of a config without a client secret refuses with a config exception`() {
        // 시크릿 없는(공개 클라이언트) 설정의 admin 은 client-credentials 를 받을 수 없다 — 네트워크 전에 SDK 설정
        // 예외다(§4). admin.* 는 단위 커버리지 밖이라 이 손으로 쓴 거부를 아무 시험도 밟지 않았다(등록부
        // coverage-exclusion-hides-untested-branches — 제외를 풀고 잰 단위 미도달 줄).
        val client = KeycloakClient.create(KeycloakConfig(serverUrl = "http://localhost:8080", realm = "r", clientId = "app"))

        val refused = assertFailsWith<KeycloakConfigException> { client.admin }

        assertEquals("clientSecret is required for admin client-credentials", refused.message)
        assertFalse(client.isAdminInitialized())
        client.close()
    }

    // admin after close — 닫힌 파사드의 admin 은 새 AdminClient 를 짓지도(닫는 사람이 없어 누수) 닫힌 것을 돌려주지도 않는다.
    @Test
    fun `admin after close never accessed throws without building`() {
        var builds = 0
        val client =
            KeycloakClient(
                config(),
                mockk(relaxed = true),
                lazy {
                    builds++
                    mockk<AdminClient>(relaxed = true)
                },
            )

        client.close()

        val e = assertFailsWith<IllegalStateException> { client.admin }
        assertEquals("KeycloakClient is closed", e.message)
        assertEquals(0, builds)
    }

    @Test
    fun `admin after close after admin was accessed throws instead of returning the closed admin`() {
        val adminMock = mockk<AdminClient>(relaxed = true)
        val client = KeycloakClient(config(), mockk(relaxed = true), lazy { adminMock })
        client.admin

        client.close()

        val e = assertFailsWith<IllegalStateException> { client.admin }
        assertEquals("KeycloakClient is closed", e.message)
    }

    @Test
    fun `admin after close - close is idempotent and closes auth and admin exactly once`() {
        val auth = mockk<AuthClient>(relaxed = true)
        val adminMock = mockk<AdminClient>(relaxed = true)
        val client = KeycloakClient(config(), auth, lazy { adminMock })
        client.admin

        client.close()
        client.close()

        verify(exactly = 1) { auth.close() }
        verify(exactly = 1) { adminMock.close() }
    }

    @Test
    fun `admin after close - auth stays available`() {
        val auth = mockk<AuthClient>(relaxed = true)
        val client = KeycloakClient(config(), auth, lazy { error("admin must not be built") })

        client.close()

        assertSame(auth, client.auth)
    }

    /**
     * admin after close, concurrently — 다른 스레드가 admin 을 짓는 동안 close() 가 돌면, 그 admin 은 정확히 한 번 닫힌다(누수 없음).
     * 예전에는 close() 가 `isInitialized()` 거짓(짓는 중)을 보고 지나가 그 admin 을 아무도 닫지 않았다. 짓기를 붙잡은 채 close 가
     * 끝나거나(예전 구현) 짓기를 기다리며 잠금에 막힐 때까지(한 잠금 구현) 기다린 뒤 놓는다 — 고정 sleep 이 아니라 상태로 갈라
     * 첫 mockk 호출이 느려도 판정이 흔들리지 않는다.
     */
    @Test
    fun `admin after close - an admin build in flight while close runs is closed exactly once`() {
        val adminMock = mockk<AdminClient>(relaxed = true)
        val building = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client =
            KeycloakClient(
                config(),
                mockk(relaxed = true),
                lazy {
                    building.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    adminMock
                },
            )
        val pool = Executors.newSingleThreadExecutor()
        try {
            val got = pool.submit<AdminClient> { client.admin }
            assertTrue(building.await(10, TimeUnit.SECONDS))
            val closer = Thread { client.close() }.apply { start() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (closer.isAlive && closer.state != Thread.State.BLOCKED) {
                assertTrue(System.nanoTime() < deadline, "close neither finished nor blocked on the build")
                Thread.sleep(1)
            }
            release.countDown()
            closer.join(10_000)
            assertFalse(closer.isAlive, "close did not finish after the build was released")
            // 짓던 호출은 그 admin 을 받거나(close 전에 지어졌다) 닫힘 거부를 받는다 — 어느 쪽이든 누수는 없어야 한다.
            try {
                got.get(10, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                assertIs<IllegalStateException>(e.cause)
            }
            verify(exactly = 1) { adminMock.close() }
            assertFailsWith<IllegalStateException> { client.admin }
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `use block auto-closes without initializing admin`() {
        val client = KeycloakClient.create(config())

        client.use { c -> assertNotNull(c.auth) }

        assertFalse(client.isAdminInitialized())
    }
}
