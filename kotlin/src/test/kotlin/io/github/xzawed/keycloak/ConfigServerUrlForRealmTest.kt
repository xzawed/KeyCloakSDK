package io.github.xzawed.keycloak

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * 공개 2문자열 꼴 `OidcEndpoints.forRealm(serverUrl, realm)` 은 설정과 같은 serverUrl · realm 규칙을 따른다 — 모든 입력에서
 * `forRealm(s, r)` 은 `forRealm(KeycloakConfig(serverUrl = s, realm = r, clientId = "c"))` 와 필드마다 같거나, 둘 다 같은 메시지의
 * [KeycloakConfigException] 으로 거부된다. 전에는 끝 슬래시만 떼어 `HTTP://kc:080` 의 issuer 가 Keycloak 의 `iss` 와 어긋났고
 * `kc` · `..` 같은 값으로도 URL 을 지었다.
 */
class ConfigServerUrlForRealmTest {
    private fun viaConfig(
        serverUrl: String,
        realm: String,
    ): Result<OidcEndpoints> = runCatching { OidcEndpoints.forRealm(KeycloakConfig(serverUrl = serverUrl, realm = realm, clientId = "c")) }

    private fun viaStrings(
        serverUrl: String,
        realm: String,
    ): Result<OidcEndpoints> = runCatching { OidcEndpoints.forRealm(serverUrl, realm) }

    @Test
    fun `config server url forRealm strings canonical vectors equal the config route`() {
        val wrong = mutableListOf<String>()
        for ((url, issuer) in CANONICAL) {
            val raw = viaStrings(url, "r")
            val cfg = viaConfig(url, "r").getOrThrow()
            if (raw.getOrNull() != cfg) wrong += "[$url] strings ${raw.getOrNull() ?: raw.exceptionOrNull()} config $cfg"
            if (cfg.issuer != issuer) wrong += "[$url] issuer want $issuer got ${cfg.issuer}"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun `config server url forRealm strings every endpoint derives from the canonical form`() {
        val e = OidcEndpoints.forRealm("HTTP://kc:080", "r")
        val oc = "http://kc/realms/r/protocol/openid-connect"
        assertEquals("http://kc/realms/r", e.issuer)
        assertEquals("$oc/token", e.token)
        assertEquals("$oc/auth", e.authorization)
        assertEquals("$oc/token/introspect", e.introspection)
        assertEquals("$oc/logout", e.logout)
        assertEquals("$oc/userinfo", e.userinfo)
        assertEquals("$oc/certs", e.jwks)
    }

    @Test
    fun `config server url forRealm strings refuses what config refuses with the same message`() {
        val wrong = mutableListOf<String>()
        for ((url, realm) in REFUSED) {
            val cfg = viaConfig(url, realm).exceptionOrNull()
            val raw = viaStrings(url, realm).exceptionOrNull()
            if (cfg !is KeycloakConfigException) {
                wrong += "[$url|$realm] config did not refuse: $cfg"
                continue
            }
            if (raw !is KeycloakConfigException) {
                wrong += "[$url|$realm] strings did not refuse: ${raw ?: viaStrings(url, realm).getOrNull()}"
                continue
            }
            if (raw.message != cfg.message) wrong += "[$url|$realm] strings '${raw.message}' config '${cfg.message}'"
            assertNull(raw.cause, "[$url|$realm]")
            // 고정 사유 문구(그 자체가 입력과 겹칠 수 있다)를 뺀 나머지에 serverUrl 이 실리지 않는다. 한 글자 · 공백 값과 realm
            // (`r` · `.` 은 고정 문구의 글자다)은 부분 문자열 검사가 공허하므로 뺀다.
            val rest = FIXED.fold(raw.message!!) { m, fixed -> m.replace(fixed, "") }
            if (url.isNotBlank() && url.length > 1) {
                assertFalse(url in rest, "[$url|$realm] message echoes the input: ${raw.message}")
            }
            if ("user" in url) assertFalse("user" in rest, "[$url] message echoes userinfo: ${raw.message}")
        }
        assertEquals(emptyList(), wrong)
    }

    // 둘 다 나쁘면 설정의 순서다 — serverUrl 비었음 · realm 비었음 · realm 점 · 그다음 serverUrl 문법.
    @Test
    fun `config server url forRealm strings keeps the config check order`() {
        val cases =
            listOf(
                Triple("", ".", "Missing required config: serverUrl"),
                Triple("/", "", "Missing required config: serverUrl"),
                Triple("kc", "", "Missing required config: realm"),
                Triple("http://kc?x", "  ", "Missing required config: realm"),
                Triple("ftp://kc", "..", "realm cannot be \".\" or \"..\""),
                Triple("http://kc:0", ".", "realm cannot be \".\" or \"..\""),
            )
        for ((url, realm, message) in cases) {
            assertEquals(message, viaConfig(url, realm).exceptionOrNull()?.message, "config [$url|$realm]")
            assertEquals(message, viaStrings(url, realm).exceptionOrNull()?.message, "strings [$url|$realm]")
        }
    }

    // 정규형은 멱등이다 — 정규화된 serverUrl 을 다시 넣어도 같은 값 · 같은 엔드포인트다.
    @Test
    fun `config server url forRealm canonical form is idempotent`() {
        for (url in CANONICAL.keys) {
            val config = KeycloakConfig(serverUrl = url, realm = "r", clientId = "c")
            assertEquals(config.serverUrl, KeycloakConfig(serverUrl = config.serverUrl, realm = "r", clientId = "c").serverUrl, url)
            assertEquals(OidcEndpoints.forRealm(config), OidcEndpoints.forRealm(config.serverUrl, config.realm), url)
        }
    }

    private companion object {
        val CANONICAL: Map<String, String> =
            linkedMapOf(
                "HTTP://kc:080" to "http://kc/realms/r",
                "HTTP://kc.example.com" to "http://kc.example.com/realms/r",
                "Https://KC.example.com:443/auth/" to "https://KC.example.com/auth/realms/r",
                "http://kc.example.com:80" to "http://kc.example.com/realms/r",
                "https://kc.example.com:443" to "https://kc.example.com/realms/r",
                "http://kc.example.com:443" to "http://kc.example.com:443/realms/r",
                "https://kc.example.com:80" to "https://kc.example.com:80/realms/r",
                "http://kc.example.com:080" to "http://kc.example.com/realms/r",
                "http://kc.example.com:08080" to "http://kc.example.com:8080/realms/r",
                "http://KC.Example.COM:8080" to "http://KC.Example.COM:8080/realms/r",
                "http://[::1]:80" to "http://[::1]/realms/r",
                "http://[::1]:8080/" to "http://[::1]:8080/realms/r",
                "HTTP://kc.example.com:80/auth" to "http://kc.example.com/auth/realms/r",
                "http://kc.example.com:8080/Auth" to "http://kc.example.com:8080/Auth/realms/r",
                "https://kc.example.com///" to "https://kc.example.com/realms/r",
            )

        val REFUSED: List<Pair<String, String>> =
            listOf(
                "kc" to "r",
                "ftp://kc" to "r",
                "http://user@kc" to "r",
                "http://user:pw@kc:8080" to "r",
                "http://kc:0" to "r",
                "http://kc:8a" to "r",
                "http://kc:" to "r",
                "http://kc:65536" to "r",
                "http://kc?x" to "r",
                "http://kc#x" to "r",
                "http://k c" to "r",
                "http://kc\t" to "r",
                "http:kc" to "r",
                "http://:8080" to "r",
                "" to "r",
                "  " to "r",
                "/" to "r",
                "http://kc" to ".",
                "http://kc" to "..",
                "http://kc" to "",
                "http://kc" to "  ",
            )

        val FIXED: List<String> = listOf("userinfo not allowed", "realm cannot be \".\" or \"..\"")
    }
}
