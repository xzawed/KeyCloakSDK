package io.github.xzawed.keycloak

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

// 취소된 코루틴의 validate(와 인증 호출)는 CancellationException 으로 끝난다 — 이미 시작한 JWKS 조회는 끝까지 기다린 뒤에(캐시를
// 채우고 재조회 창을 지키려는 의도된 동작 — `.claude/rules/security.md` 「a stamped fetch must run to completion」 ·
// NoRedirectResourceRetriever.fetchToCompletion). 기다림은 그대로이고 결말만 바뀌었다.
//
// 수정 전 실측(2026-12-04): JWKS 가 답하지 않는 동안 300 ms 에 취소 → 읽기 타임아웃 1 s 이면 취소 695 ms 뒤, 20 s 이면 19,704 ms 뒤
// TokenValidationException(원인 JWKSetRetrievalException "Read timed out")으로 끝났다. onIo 가 InterruptedIOException 만 취소로
// 돌렸고, Nimbus 가 감싼 읽기 타임아웃은 그 타입이 아니라 runInterruptible 을 보통의 실패로 빠져나왔다.
//
// ⚠️ 풀은 프로세스에 하나다(BoundedTransport) — 시험마다 새 서버(새 포트)를 쓴다. 시간 한도는 별도 스레드에서 끊는다.
internal class JwksFetchCancellationTest {
    private val k1: RSAKey = RSAKeyGenerator(2048).keyID("k1").generate()

    /** 끝점이 요청에 하는 일. */
    private enum class Answer {
        /** 아무것도 보내지 않는다 — 읽기 타임아웃이 끝낸다. */
        SILENT,

        /** 600 ms 뒤 [k1] 의 키 집합. */
        KEYS_AFTER_600_MS,

        /** 600 ms 뒤 200 과 JSON 이 아닌 본문 — 응답은 왔고 블록 안에서 파싱이 실패한다. */
        NOT_JSON_AFTER_600_MS,
    }

    // 원시 IdP — /certs 와 /token 을 각자의 [Answer] 로 답하고 요청을 센다. 연결마다 새 데몬 스레드.
    private class Idp(
        private val certs: Answer,
        private val token: Answer,
        private val jwks: ByteArray,
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val accepted = CopyOnWriteArrayList<Socket>()
        val certsHits = AtomicInteger()
        val tokenHits = AtomicInteger()

        init {
            Thread(::serve, "cancel-idp").apply { isDaemon = true }.start()
        }

        val url: String get() = "http://127.0.0.1:${socket.localPort}"

        private fun serve() {
            while (!socket.isClosed) {
                val s =
                    try {
                        socket.accept()
                    } catch (closed: IOException) {
                        return
                    }
                accepted += s
                Thread({ handle(s) }, "cancel-idp-connection").apply { isDaemon = true }.start()
            }
        }

        private fun handle(s: Socket) {
            try {
                s.use {
                    val line = requestLine(s) ?: return
                    val answer =
                        if (line.contains("/certs")) {
                            certsHits.incrementAndGet()
                            certs
                        } else {
                            tokenHits.incrementAndGet()
                            token
                        }
                    when (answer) {
                        Answer.SILENT -> while (s.getInputStream().read() >= 0) Unit // 클라이언트가 끊을 때까지
                        Answer.KEYS_AFTER_600_MS -> {
                            Thread.sleep(600)
                            write(s, jwks)
                        }
                        Answer.NOT_JSON_AFTER_600_MS -> {
                            Thread.sleep(600)
                            write(s, "not json".toByteArray())
                        }
                    }
                }
            } catch (gone: IOException) {
                // 클라이언트가 끊었다
            }
        }

        // 요청 머리를 빈 줄까지 읽고 첫 줄을 돌려준다(본문은 읽지 않는다 — 응답은 Connection: close 다).
        private fun requestLine(s: Socket): String? {
            val input = s.getInputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val b = input.read()
                if (b < 0) return null
                head.append(b.toChar())
            }
            return head.lineSequence().first()
        }

        private fun write(
            s: Socket,
            body: ByteArray,
        ) {
            val out = s.getOutputStream()
            out.write(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    .toByteArray(Charsets.US_ASCII),
            )
            out.write(body)
            out.flush()
        }

        override fun close() {
            socket.close()
            accepted.forEach { runCatching { it.close() } }
        }
    }

    // 취소된 호출의 끝 — 호출 자신이 던진 것, 그 Deferred 를 기다리면 나오는 것, 취소됐는가, 시작부터 끝까지의 시간.
    private class Ended(
        val thrown: Throwable?,
        val awaited: Throwable?,
        val cancelled: Boolean,
        val millis: Long,
    )

    // [call] 을 부모 없는 코루틴에서 시작하고 300 ms 에 취소한 뒤 끝을 기다린다 — 부모가 없어 그 실패가 이 시험의 runBlocking 을
    // 깨지 않고, 그 결말을 그대로 잰다.
    private fun cancelledAt300Ms(call: suspend () -> Any?): Ended =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val thrown = AtomicReference<Throwable?>()
                val start = System.nanoTime()
                val deferred =
                    scope.async {
                        try {
                            call()
                        } catch (t: Throwable) {
                            thrown.set(t)
                            throw t
                        }
                    }
                delay(300)
                deferred.cancel()
                val awaited = runCatching { deferred.await() }.exceptionOrNull()
                Ended(thrown.get(), awaited, deferred.isCancelled, (System.nanoTime() - start) / 1_000_000)
            } finally {
                scope.cancel()
            }
        }

    private fun config(idp: Idp): KeycloakConfig =
        KeycloakConfig(
            idp.url,
            "r",
            "app",
            "s3cr3t".toCharArray(),
            connectTimeout = Duration.ofSeconds(1),
            readTimeout = Duration.ofSeconds(1),
        )

    private fun validator(idp: Idp): JwtValidator {
        val config = config(idp)
        return JwtValidator.forRealm(OidcEndpoints.forRealm(config), config, "app")
    }

    private fun token(idp: Idp): String =
        SignedJWT(
            JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
            JWTClaimsSet
                .Builder()
                .issuer("${idp.url}/realms/r")
                .audience("app")
                .subject("u1")
                .claim("typ", "Bearer")
                .expirationTime(Date(System.currentTimeMillis() + 600_000))
                .build(),
        ).apply { sign(RSASSASigner(k1)) }.serialize()

    private fun idp(
        certs: Answer,
        token: Answer = Answer.SILENT,
    ): Idp = Idp(certs, token, JWKSet(k1.toPublicJWK()).toString().toByteArray())

    // (1) JWKS 가 답하지 않는 동안 취소 — 이미 시작한 조회를 기다린 뒤(읽기 타임아웃 1 s) CancellationException 이다.
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a validate cancelled during a silent JWKS fetch ends with CancellationException after the fetch`() {
        idp(Answer.SILENT).use { idp ->
            val v = validator(idp)
            val ended = cancelledAt300Ms { v.validate(token(idp)) }
            println("[JwksFetchCancellationTest] 조용한 JWKS · 300 ms 취소 → ${ended.thrown} · ${ended.millis} ms · /certs ${idp.certsHits}")
            assertIs<CancellationException>(ended.thrown, "validate ended with ${ended.thrown}")
            assertIs<CancellationException>(ended.awaited, "awaiting it threw ${ended.awaited}")
            assertTrue(ended.cancelled)
            assertEquals(1, idp.certsHits.get())
            // 기다림은 의도다 — 조회는 읽기 타임아웃(1 s)까지 갔고 호출은 그 끝을 기다렸다.
            assertTrue(ended.millis >= 900, "the fetch it had started was not awaited: ${ended.millis} ms")
        }
    }

    // (2) 조회가 600 ms 에 키를 들고 오는 동안 300 ms 에 취소 — CancellationException 이고, 취소된 호출이 캐시를 채웠다: 같은 검증기의
    // 다음 검증은 /certs 를 더 치지 않고 성공한다(수정이 깨면 안 되는 불변식).
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a validate cancelled while its JWKS fetch is under way still fills the cache`() {
        idp(Answer.KEYS_AFTER_600_MS).use { idp ->
            val v = validator(idp)
            val ended = cancelledAt300Ms { v.validate(token(idp)) }
            println("[JwksFetchCancellationTest] 600 ms 뒤 키 · 300 ms 취소 → ${ended.thrown} · ${ended.millis} ms · /certs ${idp.certsHits}")
            assertIs<CancellationException>(ended.thrown, "validate ended with ${ended.thrown}")
            assertIs<CancellationException>(ended.awaited, "awaiting it threw ${ended.awaited}")
            assertTrue(ended.cancelled)
            assertTrue(ended.millis >= 550, "the fetch it had started was not awaited: ${ended.millis} ms")

            assertEquals("u1", runBlocking { v.validate(token(idp)).subject })
            assertEquals(1, idp.certsHits.get(), "the cancelled call did not fill the cache")
        }
    }

    // (3) 대조군: 취소하지 않으면 지금 그대로 — 조용한 JWKS 는 읽기 타임아웃 뒤 TokenValidationException.
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `control - a validate not cancelled during a silent JWKS fetch fails as before`() {
        idp(Answer.SILENT).use { idp ->
            val v = validator(idp)
            val e = assertFailsWith<TokenValidationException> { runBlocking { v.validate(token(idp)) } }
            assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it is SocketTimeoutException }, e.stackTraceToString())
            assertEquals(1, idp.certsHits.get())
        }
    }

    // (4) 인증 호출도 같은 onIo 다 — 답하지 않는 토큰 끝점 앞에서 취소된 client-credentials 는 CancellationException 이다.
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a client-credentials call cancelled against a silent token endpoint ends with CancellationException`() {
        idp(Answer.SILENT, token = Answer.SILENT).use { idp ->
            val auth = AuthClient(config(idp))
            val ended = cancelledAt300Ms { auth.clientCredentialsToken() }
            println("[JwksFetchCancellationTest] 조용한 토큰 끝점 · 300 ms 취소 → ${ended.thrown} · ${ended.millis} ms")
            assertIs<CancellationException>(ended.thrown, "clientCredentialsToken ended with ${ended.thrown}")
            assertIs<CancellationException>(ended.awaited)
            assertTrue(ended.cancelled)
            assertEquals(1, idp.tokenHits.get())
        }
    }

    // (4b) 취소 뒤 블록 안에서 난 실패가 IO 가 아니어도 — 토큰 끝점이 600 ms 에 JSON 이 아닌 200 을 답하고 그 파싱이 실패한다 —
    // 취소된 호출은 CancellationException 이다.
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a client-credentials call cancelled before a malformed answer ends with CancellationException`() {
        idp(Answer.SILENT, token = Answer.NOT_JSON_AFTER_600_MS).use { idp ->
            val auth = AuthClient(config(idp))
            val ended = cancelledAt300Ms { auth.clientCredentialsToken() }
            println("[JwksFetchCancellationTest] 600 ms 뒤 기형 토큰 응답 · 300 ms 취소 → ${ended.thrown} · ${ended.millis} ms")
            assertIs<CancellationException>(ended.thrown, "clientCredentialsToken ended with ${ended.thrown}")
            assertIs<CancellationException>(ended.awaited)
            assertTrue(ended.cancelled)
            assertEquals(1, idp.tokenHits.get())
        }
    }

    // (4b) 의 대조군: 취소하지 않으면 지금 그대로 — 기형 응답은 KeycloakAuthException.
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `control - a client-credentials call not cancelled before a malformed answer fails as before`() {
        idp(Answer.SILENT, token = Answer.NOT_JSON_AFTER_600_MS).use { idp ->
            val auth = AuthClient(config(idp))
            val e = assertFailsWith<KeycloakAuthException> { runBlocking { auth.clientCredentialsToken() } }
            assertEquals("Malformed auth response", e.message)
        }
    }
}
