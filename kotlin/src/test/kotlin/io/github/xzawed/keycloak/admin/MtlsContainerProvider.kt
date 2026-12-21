package io.github.xzawed.keycloak.admin

import org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext

/**
 * 컨테이너(WildFly Elytron 등)의 [ClientConfigProvider] 대역 — 서비스 파일로만 보이게 한다(`AdminMtlsTest` 가 스레드 문맥 로더에 건다).
 * 그 TLS 정책은 JVM 기본([SSLContext.getDefault] — 시험 CA 를 믿지 않는다)이고, RESTEasy 가 그 정책을 물은 횟수를 센다. 자격 · 토큰은
 * 주지 않는다(null — RESTEasy 의 필터는 아무것도 달지 않는다). Java 자매와 같다.
 */
class MtlsContainerProvider : ClientConfigProvider {
    override fun getUsername(uri: URI?): String? = null

    override fun getPassword(uri: URI?): String? = null

    override fun getBearerToken(uri: URI?): String? = null

    override fun getSSLContext(uri: URI?): SSLContext {
        SSL_CONTEXT_CALLS.incrementAndGet()
        return SSLContext.getDefault()
    }

    companion object {
        val SSL_CONTEXT_CALLS = AtomicInteger()
    }
}
