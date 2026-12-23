package io.github.xzawed.keycloak

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * 터무니없는 `expires_in` 은 원시 `DateTimeException` 으로 샜다(더하기가 넘치면 과거로 감겼다) — 먼 미래로 포화한다. 그 값은 소비자가
 * `toEpochMilli` 로 옮길 수 있는 마지막 초다. Java `AuthClientClientCredentialsTest.expires_in_overflow_saturates` 동형.
 */
class ExpiresInOverflowTest {
    private lateinit var server: HttpServer

    @Volatile private var expiresIn = 300L

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.readAllBytes()
            val body = """{"access_token":"AT","token_type":"Bearer","expires_in":$expiresIn}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    @Test
    fun `expires_in overflow saturates`() =
        runBlocking {
            val auth =
                AuthClient(
                    KeycloakConfig("http://127.0.0.1:${server.address.port}", "r", "c", "s".toCharArray()),
                )
            for (lifetime in listOf(Long.MAX_VALUE, 99_999_999_999_999_999L, Long.MAX_VALUE / 1000)) {
                expiresIn = lifetime
                val ts = auth.clientCredentialsToken()
                assertEquals(Instant.ofEpochSecond(Long.MAX_VALUE / 1000), ts.expiresAt, "expires_in $lifetime")
                assertFalse(ts.isExpired(Clock.systemUTC(), Duration.ofSeconds(30)))
            }
        }
}
