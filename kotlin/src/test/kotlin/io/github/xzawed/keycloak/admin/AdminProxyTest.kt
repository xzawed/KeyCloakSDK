package io.github.xzawed.keycloak.admin

import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// admin 레인이 JVM 기본 ProxySelector 를 따른다(X-05 — Java `AdminProxyTest` 와 같은 규칙). auth 레인(BoundedTransport 의
// SystemDefaultRoutePlanner)은 따랐고 admin 레인(RESTEasy 가 지은 HttpClient)은 따르지 않아 프록시 뒤의 소비자에게 admin 만 직접 나갔다.
// 대상은 풀리지 않는 이름(kc.invalid)이다 — 프록시를 지나지 않으면 이름 풀기에서 전송 실패다. 스텁 IdP 가 그대로 프록시다(절대 URI 의
// 요청 줄을 받아 그 경로로 답한다). 기본 선택기는 요청마다 읽힌다 — 클라이언트를 만든 **뒤에** 바꾼다.
internal class AdminProxyTest {
    @Test
    fun `an admin facade call goes through the default ProxySelector`() =
        runTest {
            AdminStubIdp().use { proxy ->
                val admin = AdminClient(proxy.config(serverUrl = "http://kc.invalid"))
                val saved = ProxySelector.getDefault()
                val asked = mutableListOf<String>()
                ProxySelector.setDefault(
                    object : ProxySelector() {
                        override fun select(uri: URI): List<Proxy> {
                            synchronized(asked) { asked += uri.toString() }
                            // 소켓(socket://)의 SOCKS 물음에는 없음 — 프록시로 가는 연결 자체다
                            if (uri.scheme != "http" && uri.scheme != "https") return listOf(Proxy.NO_PROXY)
                            return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getLoopbackAddress(), proxy.port)))
                        }

                        override fun connectFailed(
                            uri: URI,
                            sa: SocketAddress,
                            ioe: IOException,
                        ) = Unit
                    },
                )
                try {
                    admin.use { assertEquals(emptyList(), it.users().search("a", 0, 10)) }
                } finally {
                    ProxySelector.setDefault(saved)
                }
                println("[AdminProxyTest] 선택기가 받은 URI: $asked · 프록시가 받은 자원 요청: ${proxy.seen}")
                assertEquals(1, proxy.grants.get(), "토큰 부여가 프록시를 지나지 않았다")
                assertEquals(1, proxy.seen.size)
                assertTrue(proxy.seen[0].uri.startsWith("http://kc.invalid/admin/realms/r/users?"), "절대 URI 가 아니다: ${proxy.seen[0]}")
            }
        }
}
