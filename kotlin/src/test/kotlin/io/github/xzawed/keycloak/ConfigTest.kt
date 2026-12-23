package io.github.xzawed.keycloak

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class ConfigTest {
    @Test
    fun `blank serverUrl throws KeycloakConfigException`() {
        assertFailsWith<KeycloakConfigException> {
            KeycloakConfig(serverUrl = "", realm = "r", clientId = "c")
        }
    }

    @Test
    fun `blank realm throws KeycloakConfigException`() {
        assertFailsWith<KeycloakConfigException> {
            KeycloakConfig(serverUrl = "http://x", realm = "", clientId = "c")
        }
    }

    @Test
    fun `blank clientId throws KeycloakConfigException`() {
        assertFailsWith<KeycloakConfigException> {
            KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "")
        }
    }

    @Test
    fun `whitespace-only serverUrl throws KeycloakConfigException`() {
        assertFailsWith<KeycloakConfigException> {
            KeycloakConfig(serverUrl = "   ", realm = "r", clientId = "c")
        }
    }

    @Test
    fun `serverUrl trailing slash is trimmed`() {
        val config = KeycloakConfig(serverUrl = "http://x/", realm = "r", clientId = "c")
        assertEquals("http://x", config.serverUrl)
    }

    @Test
    fun `serverUrl without trailing slash is unchanged`() {
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c")
        assertEquals("http://x", config.serverUrl)
    }

    @Test
    fun `toString masks clientSecret and never contains raw secret`() {
        val config =
            KeycloakConfig(
                serverUrl = "http://x",
                realm = "r",
                clientId = "c",
                clientSecret = "super-secret-value".toCharArray(),
            )
        val s = config.toString()
        assertTrue(s.contains("clientSecret=***"))
        assertFalse(s.contains("super-secret-value"))
    }

    @Test
    fun `toString shows serverUrl realm and clientId`() {
        val config = KeycloakConfig(serverUrl = "http://x/", realm = "myrealm", clientId = "myclient")
        val s = config.toString()
        assertTrue(s.contains("serverUrl=http://x"))
        assertTrue(s.contains("realm=myrealm"))
        assertTrue(s.contains("clientId=myclient"))
    }

    @Test
    fun `toString shows empty mask for null clientSecret`() {
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", clientSecret = null)
        val s = config.toString()
        assertTrue(s.contains("clientSecret="))
        assertFalse(s.contains("clientSecret=***"))
    }

    @Test
    fun `clientSecret getter returns a defensive copy on input`() {
        val original = "mysecret".toCharArray()
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", clientSecret = original)
        original[0] = 'X'
        val returned = config.clientSecret
        assertEquals('m', returned!![0])
    }

    @Test
    fun `clientSecret getter returns a defensive copy on output`() {
        val config =
            KeycloakConfig(
                serverUrl = "http://x",
                realm = "r",
                clientId = "c",
                clientSecret = "mysecret".toCharArray(),
            )
        val firstCopy = config.clientSecret
        firstCopy!![0] = 'X'
        val secondCopy = config.clientSecret
        assertEquals('m', secondCopy!![0])
    }

    @Test
    fun `clientSecret defaults to null`() {
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c")
        assertEquals(null, config.clientSecret)
    }

    @Test
    fun `default connectTimeout is 10 seconds`() {
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c")
        assertEquals(Duration.ofSeconds(10), config.connectTimeout)
    }

    @Test
    fun `default readTimeout is 30 seconds`() {
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c")
        assertEquals(Duration.ofSeconds(30), config.readTimeout)
    }

    @Test
    fun `default clockSkew is 30 seconds`() {
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c")
        assertEquals(Duration.ofSeconds(30), config.clockSkew)
    }

    @Test
    fun `default jwksMinRefetch is 30 seconds`() {
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c")
        assertEquals(Duration.ofSeconds(30), config.jwksMinRefetch)
    }

    @Test
    fun `custom jwksMinRefetch is preserved`() {
        val config =
            KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", jwksMinRefetch = Duration.ofSeconds(120))
        assertEquals(Duration.ofSeconds(120), config.jwksMinRefetch)
    }

    @Test
    fun `default scopes is empty list`() {
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c")
        assertTrue(config.scopes.isEmpty())
    }

    @Test
    fun `expectedAudience defaults to clientId`() {
        // 미설정이면 기존 동작 그대로 — 기대 audience는 clientId다(하위 호환).
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c")
        assertEquals("c", config.expectedAudience)
    }

    @Test
    fun `custom expectedAudience overrides clientId`() {
        // 기본 realm은 client-credentials 토큰의 aud에 client id를 넣지 않는다 — 리소스 서버 이름 등
        // 실제 발급되는 audience로 재정의할 수 있어야 한다.
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", expectedAudience = "my-api")
        assertEquals("my-api", config.expectedAudience)
    }

    @Test
    fun `default signatureAlgorithms is RS256`() {
        val config = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c")
        assertEquals(listOf("RS256"), config.signatureAlgorithms)
    }

    @Test
    fun `custom signatureAlgorithms are preserved`() {
        val config =
            KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", signatureAlgorithms = listOf("ES256", "RS256"))
        assertEquals(listOf("ES256", "RS256"), config.signatureAlgorithms)
    }

    @Test
    fun `empty signatureAlgorithms throws KeycloakConfigException`() {
        assertFailsWith<KeycloakConfigException> {
            KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", signatureAlgorithms = emptyList())
        }
    }

    @Test
    fun `malformed serverUrl throws KeycloakConfigException without echoing the input`() {
        // 상대 경로·공백·비-http(s)·toURL() 실패는 Nimbus/JDK 예외로 새지 않고, 입력 전체를 되울리지 않는다.
        // 범위 밖 포트는 URI·URL 어느 쪽도 보지 않아 연결 시점에 IAE("port out of range")로 샜다(독립 레그 실측,
        // Java 자매). 밑줄 호스트는 URI 가 포트를 읽지 못하므로 그쪽도 함께 본다.
        val malformed =
            listOf(
                "kc.example.com",
                "http://kc example.com",
                "ftp://kc.example.com",
                "http://::1",
                "http://127.0.0.1:65536",
                "http://kc_server:70000",
            )
        for (serverUrl in malformed) {
            val e =
                assertFailsWith<KeycloakConfigException>(serverUrl) {
                    KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = "c")
                }
            assertTrue(e.message!!.startsWith("serverUrl must be an absolute http(s) URL: "), e.message)
            assertFalse(e.message!!.contains(serverUrl), e.message)
        }
    }

    @Test
    fun `absolute http and https serverUrl is accepted including underscore host`() {
        // getHost() 가 null 인 언더스코어 호스트도 registry-based authority 로 받는다.
        val accepted =
            listOf(
                "http://keycloak_server:8080",
                "https://kc.example.com/auth",
                "http://127.0.0.1:8080",
                "http://127.0.0.1:65535",
            )
        for (serverUrl in accepted) {
            val config = KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = "c")
            assertEquals(serverUrl, config.serverUrl)
        }
        // 스킴은 정규형(소문자)으로 저장한다 — Keycloak 의 iss 가 그 모양이다.
        assertEquals("http://kc.example.com", KeycloakConfig(serverUrl = "HTTP://kc.example.com", realm = "r", clientId = "c").serverUrl)
    }

    // 아홉 언어 공유 벡터(한 표) — 거부: 설정 오류 · 메시지 접두 · 메시지와 원인 사슬 어디에도 입력이 없다. 수락: 생성되고
    // 저장값은 끝 슬래시를 뗀 입력이다. 실패를 모아 한 번에 보인다.
    @Test
    fun `config server url vectors`() {
        val refuse =
            listOf(
                "kc.example.com",
                "kc.example:8080",
                "http://kc example.com",
                "ftp://kc.example.com",
                "http:foo",
                "/relative",
                "http://",
                "http://[::1",
                "http://127.0.0.1:65536",
                "http://:8080",
                " http://kc.example.com",
                "http://kc.example.com ",
                "http://kc.exa${Char(9)}mple.com",
                "http://kc.example.com/?x=1",
                "http://kc.example.com#f",
                "http://kc.example.com:0",
                "http://kc.example.com:+80",
                "http://::1:80",
                "http://kc.example.com:65536x",
                "http://user@kc.example.com",
                "http://user:pw@kc.example.com:8080",
                "http://@kc.example.com",
                "http://kc.example.com:",
                "http://[::1]:",
            )
        // 사유는 고정 문자열뿐이다 — 입력 조각(따옴표로 인용된 파서 텍스트)이 실리면 안 된다. URI 사유(reason)는 입력을 싣지 않는다.
        val reasons =
            setOf(
                "contains whitespace or a control character",
                "not absolute",
                "scheme must be http or https",
                "missing authority",
                "query or fragment not allowed",
                "unparseable",
                "missing host",
                "port must be digits",
                "port out of range",
                "Expected scheme-specific part",
                "Expected closing bracket for IPv6 address",
                "userinfo not allowed",
            )
        val prefix = "serverUrl must be an absolute http(s) URL: "
        // 수락 → 저장값(끝 슬래시를 뗀 정규형: 스킴 소문자 · 기본 포트 생략).
        val accept =
            linkedMapOf(
                "http://keycloak_server:8080" to "http://keycloak_server:8080",
                "https://kc.example.com/auth" to "https://kc.example.com/auth",
                "http://127.0.0.1:8080" to "http://127.0.0.1:8080",
                "HTTP://kc.example.com" to "http://kc.example.com",
                "https://kc.example.com////" to "https://kc.example.com",
                "http://127.0.0.1:65535" to "http://127.0.0.1:65535",
                "http://[::1]:8080" to "http://[::1]:8080",
            )
        val failures = mutableListOf<String>()
        for (url in refuse) {
            val built =
                try {
                    KeycloakConfig(serverUrl = url, realm = "r", clientId = "c")
                } catch (e: KeycloakConfigException) {
                    val message = e.message!!
                    if (!message.startsWith(prefix) || '"' in message || message.removePrefix(prefix) !in reasons) {
                        failures += "[$url] message: ${e.message}"
                    }
                    generateSequence<Throwable>(e) { it.cause }
                        .filter { it.message.orEmpty().contains(url) }
                        .forEach { failures += "[$url] echoed by ${it.javaClass.name}" }
                    continue
                }
            failures += "[$url] accepted as ${built.serverUrl}"
        }
        for ((url, want) in accept) {
            try {
                val stored = KeycloakConfig(serverUrl = url, realm = "r", clientId = "c").serverUrl
                if (stored != want) failures += "[$url] stored as $stored"
            } catch (e: KeycloakConfigException) {
                failures += "[$url] refused: ${e.message}"
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun `expectedAudience empty string means unset, whitespace stays literal`() {
        assertEquals("c", KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", expectedAudience = "").expectedAudience)
        assertEquals(" ", KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", expectedAudience = " ").expectedAudience)
    }

    @Test
    fun `serverUrl without an authority is rejected`() {
        // "http:foo" 는 스킴이 http 이고 toURL() 도 성공하지만 rawAuthority 가 null 이다.
        val serverUrl = "http:foo"
        val e =
            assertFailsWith<KeycloakConfigException> {
                KeycloakConfig(serverUrl = serverUrl, realm = "r", clientId = "c")
            }
        assertTrue(e.message!!.startsWith("serverUrl must be an absolute http(s) URL: "), e.message)
        assertFalse(e.message!!.contains(serverUrl), e.message)
    }

    @Test
    fun `connectTimeout and readTimeout must be between 1 ms and Int MAX_VALUE`() {
        val rejected =
            listOf(
                Duration.ofMillis(0),
                Duration.ofMillis(-1),
                Duration.ofNanos(1),
                Duration.ofMillis(Int.MAX_VALUE.toLong() + 1),
                Duration.ofSeconds(Long.MAX_VALUE),
            )
        for (timeout in rejected) {
            val connect =
                assertFailsWith<KeycloakConfigException>("connectTimeout $timeout") {
                    KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", connectTimeout = timeout)
                }
            assertTrue(connect.message!!.contains("connectTimeout"), connect.message)
            val read =
                assertFailsWith<KeycloakConfigException>("readTimeout $timeout") {
                    KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", readTimeout = timeout)
                }
            assertTrue(read.message!!.contains("readTimeout"), read.message)
        }
        for (timeout in listOf(Duration.ofMillis(1), Duration.ofMillis(Int.MAX_VALUE.toLong()))) {
            val byConnect =
                KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", connectTimeout = timeout)
            assertEquals(timeout, byConnect.connectTimeout)
            val byRead = KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", readTimeout = timeout)
            assertEquals(timeout, byRead.readTimeout)
        }
    }

    /** 음수는 의미가 없어 자매(go·dotnet·node·python·php)와 Java 처럼 생성 시 거부한다. 0 은 허용한다. */
    @Test
    fun `negative clockSkew or jwksMinRefetch throws KeycloakConfigException`() {
        val skew =
            assertFailsWith<KeycloakConfigException> {
                KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", clockSkew = Duration.ofSeconds(-1))
            }
        assertEquals("clockSkew must be >= 0", skew.message)
        val refetch =
            assertFailsWith<KeycloakConfigException> {
                KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", jwksMinRefetch = Duration.ofSeconds(-1))
            }
        assertEquals("jwksMinRefetch must be >= 0", refetch.message)
        val zero =
            KeycloakConfig(
                serverUrl = "http://x",
                realm = "r",
                clientId = "c",
                clockSkew = Duration.ZERO,
                jwksMinRefetch = Duration.ZERO,
            )
        assertEquals(Duration.ZERO, zero.clockSkew)
        assertEquals(Duration.ZERO, zero.jwksMinRefetch)
    }

    /**
     * 검증기는 clockSkew 를 Nimbus 의 Int 초(setMaxClockSkew)로 넘긴다 — 정수 초가 Int.MAX_VALUE 를 넘으면 `toInt()` 가 감겨
     * 2^31 초는 음수가, 2^32+30 초는 30 초가 됐다(조용히 다른 허용폭). 설정이 음수 거부와 같은 모양으로 거부한다(Java 자매 동형).
     */
    @Test
    fun `clock skew overflow beyond Int MAX_VALUE seconds throws KeycloakConfigException`() {
        val max = Int.MAX_VALUE.toLong()
        for (skew in listOf(
            Duration.ofSeconds(max + 1),
            Duration.ofSeconds((1L shl 32) + 30),
            Duration.ofSeconds(Long.MAX_VALUE),
            Duration.ofSeconds(max + 1, 1),
        )) {
            val e =
                assertFailsWith<KeycloakConfigException>("clockSkew $skew") {
                    KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", clockSkew = skew)
                }
            assertEquals("clockSkew must be <= ${Int.MAX_VALUE} seconds", e.message)
            assertEquals(null, e.cause)
        }
    }

    /** 경계와 소수 초 — 정수 초가 Int.MAX_VALUE 이하면 받는다. 소수 초는 예전처럼 내림이다(1500 ms 는 오늘 빌드되고 계속 빌드돼야 한다). */
    @Test
    fun `clock skew overflow boundary Int MAX_VALUE seconds and sub-second values are still accepted`() {
        for (skew in listOf(
            Duration.ofSeconds(Int.MAX_VALUE.toLong()),
            Duration.ofSeconds(Int.MAX_VALUE.toLong(), 999_999_999),
            Duration.ofMillis(1500),
            Duration.ofMillis(1),
        )) {
            assertEquals(skew, KeycloakConfig(serverUrl = "http://x", realm = "r", clientId = "c", clockSkew = skew).clockSkew)
        }
    }

    /** 밀리초로 못 나타내는 jwksMinRefetch 는 첫 validate() 의 toMillis() 에서 ArithmeticException 으로 샜다(Java 자매 실측). */
    @Test
    fun `jwksMinRefetch beyond millis throws KeycloakConfigException`() {
        val e =
            assertFailsWith<KeycloakConfigException> {
                KeycloakConfig(
                    serverUrl = "http://x",
                    realm = "r",
                    clientId = "c",
                    jwksMinRefetch = Duration.ofSeconds(Long.MAX_VALUE),
                )
            }
        assertEquals("jwksMinRefetch is too large", e.message)
    }

    @Test
    fun `configRealmDotSegment dot and dotdot are rejected at construction`() {
        for (bad in listOf(".", "..")) {
            val e =
                assertFailsWith<KeycloakConfigException> {
                    KeycloakConfig(serverUrl = "http://x", realm = bad, clientId = "c")
                }
            assertTrue(e.message!!.contains("cannot be \".\" or \"..\""), e.message)
            assertTrue(e.message!!.contains("realm"), e.message)
        }
    }

    // 짝 없는 서로게이트는 UTF-8 이 없다 — toByteArray 가 '?' 로 바꿔 다른 realm 의 이름(%3F)을 내보냈다.
    @Test
    fun `config realm without a UTF-8 encoding is rejected at construction`() {
        for (bad in listOf(Char(0xD800).toString(), "a" + Char(0xDC00))) {
            val e =
                assertFailsWith<KeycloakConfigException> {
                    KeycloakConfig(serverUrl = "http://x", realm = bad, clientId = "c")
                }
            assertEquals("realm has no valid UTF-8 encoding", e.message)
        }
        val ok = String(Character.toChars(0x1F600)) + Char(0xFFFD) + Char(0xE9)
        assertEquals(ok, KeycloakConfig(serverUrl = "http://x", realm = ok, clientId = "c").realm)
    }

    @Test
    fun `configRealmDotSegment other values stay accepted`() {
        for (ok in listOf("%2e%2e", "a/b", "...", "myrealm", "a b")) {
            assertEquals(ok, KeycloakConfig(serverUrl = "http://x", realm = ok, clientId = "c").realm)
        }
    }
}
