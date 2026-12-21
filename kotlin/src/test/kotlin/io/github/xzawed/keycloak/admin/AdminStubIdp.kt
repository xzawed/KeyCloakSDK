package io.github.xzawed.keycloak.admin

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.xzawed.keycloak.KeycloakConfig
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

// admin 레인 시험의 스텁 IdP(루프백만) — 토큰 엔드포인트는 [grant] 가, 그 밖의 요청은 [resource] 가 답한다. 부여 수 · 자원 요청
// (메서드 · 요청 URI 그대로 — 프록시로 오면 절대 URI · Authorization)을 적는다.
internal class AdminStubIdp(
    var grant: (n: Int) -> Pair<Int, String> = { n -> 200 to tokenBody("tok$n") },
    var resource: (AdminStubIdp.Seen) -> Pair<Int, String> = { 200 to "[]" },
) : Closeable {
    data class Seen(
        val method: String,
        val uri: String,
        val authorization: String?,
    )

    // 토큰 엔드포인트가 받은 요청 — Authorization 머리(없으면 null)와 폼 본문 그대로(클라이언트 인증 모양 시험이 읽는다).
    data class Grant(
        val authorization: String?,
        val body: String,
    )

    val grants = AtomicInteger()
    val seen: MutableList<Seen> = Collections.synchronizedList(mutableListOf())
    val grantRequests: MutableList<Grant> = Collections.synchronizedList(mutableListOf())

    // logout 엔드포인트가 받은 요청(admin 이 닫힐 때 TokenManager 가 보낸다) — [seen] 에도 그대로 적힌다. 폼 본문을 클라이언트 인증 시험이 읽는다.
    val logoutRequests: MutableList<Grant> = Collections.synchronizedList(mutableListOf())

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            // 동시 호출 시험이 부여와 자원 요청을 한 스레드에 줄 세우지 않게 한다
            executor =
                java.util.concurrent.Executors
                    .newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
            createContext("/") { answer(it) }
            start()
        }

    val port: Int get() = server.address.port

    fun baseUrl(): String = "http://127.0.0.1:$port"

    fun config(serverUrl: String = baseUrl()): KeycloakConfig =
        KeycloakConfig(
            serverUrl = serverUrl,
            realm = "r",
            clientId = "c",
            clientSecret = "s".toCharArray(),
            readTimeout = Duration.ofSeconds(10),
        )

    private fun answer(ex: HttpExchange) {
        val sent = String(ex.requestBody.readAllBytes(), Charsets.UTF_8)
        val (status, body) =
            if (ex.requestURI.path.endsWith("/protocol/openid-connect/token")) {
                grantRequests += Grant(ex.requestHeaders.getFirst("Authorization"), sent)
                grant(grants.incrementAndGet())
            } else {
                val s = Seen(ex.requestMethod, ex.requestURI.toString(), ex.requestHeaders.getFirst("Authorization"))
                if (ex.requestURI.path.endsWith("/protocol/openid-connect/logout")) logoutRequests += Grant(s.authorization, sent)
                seen += s
                resource(s)
            }
        val bytes = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) } else ex.close()
    }

    override fun close() = server.stop(0)

    companion object {
        fun tokenBody(token: String): String = """{"access_token":"$token","expires_in":300,"token_type":"Bearer"}"""
    }
}
