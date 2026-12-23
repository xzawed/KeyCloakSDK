package io.github.xzawed.keycloak

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

// auth · admin 레인의 모든 요청이 SDK 의 User-Agent 하나를 싣는다 — 전에는 auth 가 `Java/<JDK 판>`, admin 이 `Apache-HttpClient/…` 였다.
internal class UserAgentWireTest {
    private val bodies =
        mapOf(
            "token" to """{"access_token":"AT","token_type":"Bearer","expires_in":300}""",
            "introspect" to """{"active":false}""",
            "certs" to """{"keys":[]}""",
            "logout" to "",
        )

    private fun b64(json: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())

    @Test
    fun `every request carries the SDK user agent`() =
        runBlocking {
            val sent = CopyOnWriteArrayList<String>()
            val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            server.createContext("/") { ex ->
                val lane = ex.requestURI.path.substringAfterLast('/')
                sent += "$lane ${ex.requestHeaders["User-Agent"]}"
                ex.requestBody.readAllBytes()
                val body = (bodies[lane] ?: """{"id":"u1"}""").toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(if (body.isEmpty()) 204 else 200, if (body.isEmpty()) -1 else body.size.toLong())
                if (body.isNotEmpty()) ex.responseBody.write(body)
                ex.close()
            }
            server.start()
            try {
                val config = KeycloakConfig("http://127.0.0.1:${server.address.port}", "r", "c", "s".toCharArray())
                KeycloakClient.create(config).use { kc ->
                    kc.auth.clientCredentialsToken()
                    kc.auth.introspect("t")
                    kc.auth.logout("rt")
                    val forged = b64("""{"alg":"RS256","kid":"k1"}""") + "." + b64("""{"sub":"u"}""") + ".c2ln"
                    assertFailsWith<TokenValidationException> { kc.auth.validate(forged) }
                    kc.admin.users().get("u1")
                }
            } finally {
                server.stop(0)
            }
            val lanes = listOf("token", "introspect", "logout", "certs", "token", "u1")
            // admin 이 닫히며 보내는 logout 은 그 뒤에 온다
            assertEquals(lanes.map { "$it [${UserAgent.value}]" }, sent.take(lanes.size))
        }

    @Test
    fun `the value carries the built version, http agent first`() {
        assertTrue(Regex("keycloak-sdk-kotlin/[0-9]+\\.[0-9]+\\.[0-9]+[0-9A-Za-z.-]*").matches(UserAgent.value), UserAgent.value)
        assertEquals("keycloak-sdk-kotlin/1.2.0", UserAgent.of(null, "1.2.0"))
        assertEquals("probe/1 keycloak-sdk-kotlin/1.2.0", UserAgent.of("probe/1", "1.2.0"))
        assertEquals("keycloak-sdk-kotlin", UserAgent.of(" ", null))
        assertEquals("keycloak-sdk-kotlin", UserAgent.of(null, "\${version}"))
    }
}
