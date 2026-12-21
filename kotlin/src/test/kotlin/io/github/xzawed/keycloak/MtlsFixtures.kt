package io.github.xzawed.keycloak

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsExchange
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.TrustManagerFactory

// mTLS 시험 재료 — `scripts/test/gen-test-tls.sh` 가 만든 src/test/resources/tls 의 PEM(시험 CA · localhost/127.0.0.1 서버 · 클라이언트,
// EC P-256 PKCS#8)으로 서버와 클라이언트의 SSLContext 를 짓는다. 키 파일의 표식 「TESTING KEY」 는 메모리에서 「PRIVATE KEY」 로
// 되돌린다(비밀 스캐너가 커밋된 시험 키를 신고하지 않게 — 생성 스크립트의 머리). Java 자매 MtlsFixtures 와 같다.
internal object MtlsFixtures {
    private val password = "changeit".toCharArray()

    fun cert(name: String): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(resource(name).inputStream()) as X509Certificate

    fun key(name: String): PrivateKey {
        val pem = String(resource(name), Charsets.US_ASCII).replace("TESTING KEY", "PRIVATE KEY")
        val body =
            pem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace(Regex("\\s"), "")
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)))
    }

    /** [trustCa] 면 시험 CA 만 믿고(기본 신뢰를 대체), [identity] 가 있으면 그 이름의 인증서 · 키를 내민다. */
    fun context(
        trustCa: Boolean,
        identity: String?,
    ): SSLContext {
        val kmf =
            identity?.let {
                val ks = KeyStore.getInstance("PKCS12")
                ks.load(null, null)
                ks.setKeyEntry(it, key("$it-key.pem"), password, arrayOf<Certificate>(cert("$it.pem"), cert("ca.pem")))
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, password) }
            }
        val tmf =
            if (trustCa) {
                val trust = KeyStore.getInstance("PKCS12")
                trust.load(null, null)
                trust.setCertificateEntry("ca", cert("ca.pem"))
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
            } else {
                null
            }
        return SSLContext.getInstance("TLS").apply { init(kmf?.keyManagers, tmf?.trustManagers, null) }
    }

    /** 시험 CA 가 서명한 클라이언트 인증서를 **요구하는** 루프백 HTTPS 서버(아직 시작하지 않았다). */
    fun server(): HttpsServer {
        val tls = context(true, "server")
        val server = HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.httpsConfigurator =
            object : HttpsConfigurator(tls) {
                override fun configure(params: HttpsParameters) {
                    params.setSSLParameters(tls.defaultSSLParameters.apply { needClientAuth = true })
                }
            }
        return server
    }

    /** 이 교환의 TLS 세션이 내민 클라이언트 인증서의 주체 — 없으면 null. */
    fun peer(ex: HttpsExchange): String? =
        try {
            (ex.sslSession.peerCertificates[0] as X509Certificate).subjectX500Principal.name
        } catch (e: SSLPeerUnverifiedException) {
            null
        }

    private fun resource(name: String): ByteArray =
        MtlsFixtures::class.java.getResourceAsStream("/tls/$name")?.use { it.readAllBytes() }
            ?: error("missing test fixture tls/$name")
}
