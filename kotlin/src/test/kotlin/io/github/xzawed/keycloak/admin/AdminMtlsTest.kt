package io.github.xzawed.keycloak.admin

import com.sun.net.httpserver.HttpsExchange
import com.sun.net.httpserver.HttpsServer
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.KeycloakException
import io.github.xzawed.keycloak.MtlsFixtures
import kotlinx.coroutines.runBlocking
import org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [KeycloakConfig.sslContext] 가 admin 레인 — admin-client 의 내장 client-credentials 그랜트와 자원 요청 둘 다 — 에 걸린다(Java
 * `AdminMtlsTest` 동형). 서버는 시험 CA 가 서명한 클라이언트 인증서를 요구한다. 경우: (1) CA + 신원 → 성공(그랜트와 자원 요청이 인증서를
 * 내민다), (2) 미설정 → 실패(대조군 — 오늘의 동작), (3) CA 만 → 핸드셰이크에서 실패. 그리고 컨테이너의 [ClientConfigProvider] 가 있을 때
 * RESTEasy 가 무엇을 쓰는지 잰다.
 */
class AdminMtlsTest {
    private lateinit var server: HttpsServer
    private val seen = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun start() {
        server = MtlsFixtures.server()
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            seen += "$path ${MtlsFixtures.peer(ex as HttpsExchange)}"
            ex.requestBody.readAllBytes()
            val body =
                (if (path == GRANT) """{"access_token":"admintoken","token_type":"Bearer","expires_in":300}""" else "[]")
                    .toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterEach
    fun stop() {
        server.stop(0)
    }

    private fun config(tls: SSLContext?) =
        KeycloakConfig(
            serverUrl = "https://127.0.0.1:${server.address.port}",
            realm = "r",
            clientId = "admin-cli",
            clientSecret = "s3cret".toCharArray(),
            connectTimeout = Duration.ofSeconds(5),
            readTimeout = Duration.ofSeconds(5),
            sslContext = tls,
        )

    @Test
    fun `mtls admin with CA and identity grant and request present the client certificate`(): Unit =
        runBlocking {
            AdminClient(config(MtlsFixtures.context(true, "client"))).use { admin ->
                assertEquals(emptyList(), admin.users().search("a", 0, 10))
            }
            assertEquals(listOf("$GRANT $CLIENT_SUBJECT", "$USERS $CLIENT_SUBJECT"), seen)
        }

    @Test
    fun `mtls admin unset fails on the untrusted server certificate`(): Unit =
        runBlocking {
            AdminClient(config(null)).use { admin ->
                assertFailsWith<KeycloakException> { admin.users().search("a", 0, 10) }
            }
            assertEquals(emptyList(), seen)
        }

    @Test
    fun `mtls admin with CA but no identity fails at the handshake`(): Unit =
        runBlocking {
            AdminClient(config(MtlsFixtures.context(true, null))).use { admin ->
                assertFailsWith<KeycloakException> { admin.users().search("a", 0, 10) }
            }
            assertEquals(emptyList(), seen)
        }

    // 컨테이너의 ClientConfigProvider 가 있으면 SDK 는 RESTEasy 의 풀을 그대로 둔다(deadlinedPool). 그때도 RESTEasy 6.2 는 빌더에 준
    // sslContext 를 쓰고 공급자의 SSLContext 는 묻지 않는다 — 공급자는 컨텍스트 · 키 저장소가 없을 때만 묻는다(ClientHttpEngineBuilder43).
    @Test
    fun `mtls admin container provider builder context wins and the provider is not asked`(
        @TempDir dir: Path,
    ): Unit =
        runBlocking {
            MtlsContainerProvider.SSL_CONTEXT_CALLS.set(0)
            val tls = MtlsFixtures.context(true, "client")
            withContainerProvider(dir) { AdminClient(config(tls)) }.use { admin ->
                assertEquals(emptyList(), admin.users().search("a", 0, 10))
            }
            assertEquals(0, MtlsContainerProvider.SSL_CONTEXT_CALLS.get())
            assertEquals(listOf("$GRANT $CLIENT_SUBJECT", "$USERS $CLIENT_SUBJECT"), seen)
        }

    // 대조군: 미설정이면 공급자의 정책(여기서는 시험 CA 를 믿지 않는 JVM 기본)이 admin 의 TLS 를 정한다 — 공급자가 실제로 보였다는 증거.
    @Test
    fun `mtls admin container provider unset leaves the container policy`(
        @TempDir dir: Path,
    ): Unit =
        runBlocking {
            MtlsContainerProvider.SSL_CONTEXT_CALLS.set(0)
            withContainerProvider(dir) { AdminClient(config(null)) }.use { admin ->
                assertFailsWith<KeycloakException> { admin.users().search("a", 0, 10) }
            }
            assertTrue(MtlsContainerProvider.SSL_CONTEXT_CALLS.get() > 0, "공급자가 보이지 않았다 — 이 대조군은 공허하다")
            assertEquals(emptyList(), seen)
        }

    /** 스레드 문맥 로더에 공급자 서비스 파일을 걸고 [build] 를 부른다 — RESTEasy 와 SDK 는 클라이언트를 지을 때 공급자를 찾는다. */
    private fun withContainerProvider(
        dir: Path,
        build: () -> AdminClient,
    ): AdminClient {
        val services = Files.createDirectories(dir.resolve("META-INF/services"))
        Files.writeString(services.resolve(ClientConfigProvider::class.java.name), MtlsContainerProvider::class.java.name)
        val thread = Thread.currentThread()
        val saved = thread.contextClassLoader
        return URLClassLoader(arrayOf(dir.toUri().toURL()), AdminMtlsTest::class.java.classLoader).use { loader ->
            thread.contextClassLoader = loader
            try {
                build()
            } finally {
                thread.contextClassLoader = saved
            }
        }
    }

    private companion object {
        const val CLIENT_SUBJECT = "CN=keycloaksdk-test-client"
        const val GRANT = "/realms/r/protocol/openid-connect/token"
        const val USERS = "/admin/realms/r/users"
    }
}
