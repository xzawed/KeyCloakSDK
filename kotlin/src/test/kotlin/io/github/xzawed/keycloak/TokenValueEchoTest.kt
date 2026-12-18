package io.github.xzawed.keycloak

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.Collections
import java.util.Date
import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * 거부된 JWT 의 오류는 토큰이 고른 값을 싣지 않는다 — 헤더 kid · alg · typ, 클레임 iss · aud · azp · typ 어느 것도 메시지에도
 * 원인 사슬(suppressed 포함)에도 없다. 값마다 CR LF 를 섞은 표지(CANARY)를 심어 공개 입구(`AuthClient.validate` ·
 * `validateIdToken`)로 넣고, 종류마다 고정 문구가 서로 다르다는 것까지 본다(Java 자매 `TokenValueEchoTest` 동형).
 */
internal class TokenValueEchoTest {
    private fun b64(json: String) = Base64URL.encode(json.toByteArray(Charsets.UTF_8)).toString()

    private fun signed(
        key: RSAKey,
        header: JWSHeader,
        claims: JWTClaimsSet,
    ): String = SignedJWT(header, claims).also { it.sign(RSASSASigner(key)) }.serialize()

    private fun good(
        issuer: String,
        typ: String,
    ): JWTClaimsSet.Builder =
        JWTClaimsSet
            .Builder()
            .claim("typ", typ)
            .issuer(issuer)
            .audience("app")
            .expirationTime(Date(System.currentTimeMillis() + 60_000))

    private fun header(kid: String): JWSHeader.Builder = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid)

    // 거부의 toString · 메시지 · 원인 사슬(suppressed 포함) 전체 — 순환은 한 번만.
    private fun everything(top: Throwable): String {
        val all = StringBuilder(top.toString())
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val todo = ArrayDeque<Throwable>().apply { add(top) }
        while (todo.isNotEmpty()) {
            val t = todo.removeLast()
            if (!seen.add(t)) continue
            all
                .append('\n')
                .append(t.javaClass.name)
                .append(": ")
                .append(t.message)
                .append('\n')
                .append(t)
            t.cause?.let { todo.add(it) }
            todo.addAll(t.suppressed)
        }
        return all.toString()
    }

    @Test
    fun `a rejection quotes no value the token chose`(): Unit =
        runBlocking {
            val key = RSAKeyGenerator(2048).keyID("k1").generate()
            val body = JWKSet(key.toPublicJWK()).toString().toByteArray(Charsets.UTF_8)
            val server =
                com.sun.net.httpserver.HttpServer
                    .create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/realms/r/protocol/openid-connect/certs") { ex ->
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.start()
            try {
                val cfg = KeycloakConfig(serverUrl = "http://127.0.0.1:${server.address.port}", realm = "r", clientId = "app")
                val iss = OidcEndpoints.forRealm(cfg).issuer
                AuthClient(cfg).use { auth ->
                    // 캐시를 데운다 — 아래 두 kid 거부가 「강제 재조회 뒤」와 「재조회 제한」 두 갈래를 차례로 밟는다.
                    auth.validate(signed(key, header("k1").build(), good(iss, "Bearer").build()))

                    val payload = b64(good(iss, "Bearer").build().toString())
                    val cases =
                        linkedMapOf<String, suspend () -> Any>(
                            "unknown kid after refetch" to {
                                auth.validate(signed(key, header("KIDCANARY\r\nX").build(), good(iss, "Bearer").build()))
                            },
                            "unknown kid rate-limited" to {
                                auth.validate(signed(key, header("KIDCANARY2\r\nX").build(), good(iss, "Bearer").build()))
                            },
                            "alg refused" to {
                                auth.validate(b64("{\"alg\":\"XXALGCANARY\\r\\nINJ\",\"kid\":\"k1\"}") + "." + payload + "." + b64("sig"))
                            },
                            "header typ" to {
                                auth.validate(
                                    signed(key, header("k1").type(JOSEObjectType("HTYPCANARY\r\nX")).build(), good(iss, "Bearer").build()),
                                )
                            },
                            "iss mismatch" to {
                                auth.validate(signed(key, header("k1").build(), good("ISSCANARY\r\nX", "Bearer").build()))
                            },
                            "aud mismatch" to {
                                auth.validate(
                                    signed(key, header("k1").build(), good(iss, "Bearer").audience("AUDCANARY\r\nX").build()),
                                )
                            },
                            "payload typ" to {
                                auth.validate(signed(key, header("k1").build(), good(iss, "TYPCANARY\r\nX").build()))
                            },
                            "id_token azp" to {
                                auth.validateIdToken(
                                    signed(key, header("k1").build(), good(iss, "ID").claim("azp", "AZPCANARY\r\nX").build()),
                                )
                            },
                        )

                    // 모든 경우를 다 돌고 나서 판정한다 — 어느 경우가 새는지 한 번에 보인다.
                    val tops = linkedMapOf<String, String>()
                    val wrong = mutableListOf<String>()
                    for ((name, call) in cases) {
                        val e = assertFailsWith<TokenValidationException>(name) { call() }
                        val top = e.message.orEmpty()
                        if ("CANARY" in everything(e)) wrong += "$name quotes the token: ${everything(e)}"
                        if ('\r' in top || '\n' in top) wrong += "$name has CR/LF: $top"
                        tops[name] = top
                    }
                    assertEquals(
                        listOf<String>() to
                            mapOf(
                                "unknown kid after refetch" to "JWT validation failed: unknown kid",
                                "unknown kid rate-limited" to "JWT validation failed: unknown kid (refetch rate-limited)",
                                "alg refused" to "JWT validation failed: algorithm not allowed",
                                "header typ" to "JWT validation failed: header typ not allowed",
                                "iss mismatch" to "JWT validation failed: issuer mismatch",
                                "aud mismatch" to "JWT validation failed: audience mismatch",
                                "payload typ" to "not an access token (typ is not Bearer or DPoP)",
                                "id_token azp" to "id_token azp is not this client",
                            ),
                        wrong.toList() to tops.toMap(),
                    )
                    assertEquals(cases.size, tops.values.toSet().size, "kinds collapse: $tops")
                }
            } finally {
                server.stop(0)
            }
        }
}
