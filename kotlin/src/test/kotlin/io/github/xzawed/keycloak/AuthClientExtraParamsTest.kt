package io.github.xzawed.keycloak

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 인가 URL 에 호출자가 더하는 매개변수(`extraParams`) — 규칙 · 순서 · 문구는 아홉 언어가 같다(`extraAuthorizationQuery`). 기록하는
 * IdP(WireMock) 위에서 돌려 요청이 0 인지도 본다. Java 자매(`AuthClientExtraParamsTest`)와 같은 계약이다.
 */
internal class AuthClientExtraParamsTest {
    private lateinit var server: WireMockServer

    @BeforeTest
    fun setUp() {
        server = WireMockServer(wireMockConfig().dynamicPort())
        server.start()
    }

    @AfterTest
    fun tearDown() {
        val hits = server.findAll(anyRequestedFor(anyUrl())).size
        server.stop()
        assertEquals(0, hits, "building the URL must not touch the network")
    }

    private fun client(realm: String = "r"): AuthClient =
        AuthClient(KeycloakConfig(serverUrl = server.baseUrl(), realm = realm, clientId = "app"))

    @ParameterizedTest
    @MethodSource("accepted")
    fun `an extra arrives with the exact value beside the SDK's own`(
        name: String,
        value: String,
    ) {
        val request = client().createAuthorizationRequest(REDIRECT, mapOf(name to value))
        val query = query(request)
        assertEquals(listOf(value), query[name])
        assertSdkParamsOnce(query, request)
        assertEquals(SDK_PARAMS.size + 1, query.size, "${query.keys}")
    }

    @Test
    fun `several extras all arrive and the realm segment is kept`() {
        val extras = accepted().associate { (it.get()[0] as String) to (it.get()[1] as String) }
        val request = client(realm = "a/b é").createAuthorizationRequest(REDIRECT, extras)
        assertEquals("/realms/a%2Fb%20%C3%A9/protocol/openid-connect/auth", URI(request.authorizationUrl).rawPath)
        assertNull(URI(request.authorizationUrl).rawFragment)
        val query = query(request)
        for ((name, value) in extras) assertEquals(listOf(value), query[name], name)
        assertSdkParamsOnce(query, request)
        assertEquals(SDK_PARAMS.size + extras.size, query.size)
    }

    @Test
    fun `without extras the URL has exactly the SDK's parameters`() {
        for (request in listOf(
            client().createAuthorizationRequest(REDIRECT),
            client().createAuthorizationRequest(REDIRECT, emptyMap()),
        )) {
            val query = query(request)
            assertEquals(SDK_PARAMS, query.keys)
            assertSdkParamsOnce(query, request)
        }
    }

    @ParameterizedTest
    @MethodSource("reserved")
    fun `a reserved name is refused in any case`(name: String) {
        assertRefused("extra authorization parameter not allowed: $name", mapOf(name to "CANARY"))
    }

    /** 터키어 로캘의 접기는 CLIENT_ID 를 점 없는 ı 로 바꾼다 — 접기가 로캘을 타면 예약 이름이 지나간다. */
    @ParameterizedTest
    @MethodSource("reserved")
    fun `a reserved name is refused under a Turkish locale`(name: String) {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            assertNotEquals("client_id", "CLIENT_ID".lowercase(Locale.getDefault()), "premise: the default locale folds I to a dotless i")
            val upper = name.uppercase(Locale.ROOT)
            assertRefused("extra authorization parameter not allowed: $upper", mapOf(upper to "v"))
            assertRefused("duplicate extra authorization parameter: KC_IDP_HINT", mapOf("kc_idp_hint" to "a", "KC_IDP_HINT" to "b"))
        } finally {
            Locale.setDefault(before)
        }
    }

    @ParameterizedTest
    @MethodSource("badNames")
    fun `a malformed name is refused without quoting it`(name: String) {
        assertRefused(BAD_NAME, mapOf(name to "v"))
    }

    @Test
    fun `a name given twice ignoring case is refused`() {
        assertRefused("duplicate extra authorization parameter: PROMPT", mapOf("prompt" to "login", "PROMPT" to "none"))
        assertRefused("duplicate extra authorization parameter: prompt", mapOf("Prompt" to "login", "prompt" to "login"))
    }

    @Test
    fun `a value that has no UTF-8 encoding is refused without quoting it`() {
        for (value in listOf("CANARY$LONE_HIGH", "${LONE_LOW}CANARY", "CANARY$LONE_LOW$LONE_HIGH")) {
            assertRefused("invalid value for extra authorization parameter: Login_Hint", mapOf("Login_Hint" to value))
        }
    }

    /** Java 호출자의 맵은 null 과 문자열 아닌 값을 담을 수 있다 — NPE · ClassCastException 이 공개 API 로 새지 않는다. */
    @Test
    fun `a null or a non-string smuggled in from Java is refused`() {
        val value = "invalid value for extra authorization parameter: max_age"
        assertRefused(value, fromJava(mapOf("max_age" to null)))
        assertRefused(value, fromJava(mapOf("max_age" to 0)))
        assertRefused(BAD_NAME, fromJava(mapOf(null to "v")))
        assertRefused(BAD_NAME, fromJava(mapOf(1 to "v")))
    }

    /** 항목은 준 순서대로, 항목 안에서는 이름 → 예약 → 중복 → 값. */
    @Test
    fun `the first offending entry and rule win`() {
        assertRefused("extra authorization parameter not allowed: state", mapOf("state" to LONE_HIGH, "a b" to "v"))
        assertRefused(BAD_NAME, mapOf("a b" to LONE_HIGH, "state" to "v"))
        assertRefused("duplicate extra authorization parameter: PROMPT", mapOf("prompt" to "login", "PROMPT" to LONE_HIGH))
        assertRefused("invalid value for extra authorization parameter: prompt", mapOf("prompt" to LONE_HIGH, "PROMPT" to "v"))
    }

    /** redirect_uri 가 먼저다 — 파싱 · 절대성 검사도, Nimbus 가 build() 에서 하는 검사(fragment · 금지 scheme · 금지 쿼리)도. */
    @ParameterizedTest
    @ValueSource(strings = ["not a url", "/cb", "https://app/cb#f", "javascript:alert(1)", "https://app/cb?code=1"])
    fun `the redirect URI is judged before the extras`(redirect: String) {
        val e = assertFailsWith<KeycloakConfigException> { client().createAuthorizationRequest(redirect, mapOf("state" to "x")) }
        assertTrue(e.message!!.startsWith("invalid redirect_uri: "), e.message)
    }

    private fun assertRefused(
        message: String,
        extras: Map<String, String>,
    ) {
        val e = assertFailsWith<KeycloakConfigException> { client().createAuthorizationRequest(REDIRECT, extras) }
        assertEquals(message, e.message)
        assertNull(e.cause)
        assertFalse("CANARY" in e.stackTraceToString(), e.stackTraceToString())
    }

    private fun assertSdkParamsOnce(
        query: Map<String, List<String>>,
        request: AuthorizationRequest,
    ) {
        for (name in SDK_PARAMS) assertEquals(1, query[name]?.size, name)
        assertEquals(listOf("code"), query["response_type"])
        assertEquals(listOf("app"), query["client_id"])
        assertEquals(listOf(REDIRECT), query["redirect_uri"])
        assertEquals(listOf("openid"), query["scope"])
        assertEquals(listOf(request.state), query["state"])
        assertEquals(listOf(request.nonce), query["nonce"])
        assertEquals(listOf("S256"), query["code_challenge_method"])
        assertEquals(query.size, query.keys.distinctBy { it.lowercase(Locale.ROOT) }.size, "two names equal ignoring case: ${query.keys}")
    }

    private fun query(request: AuthorizationRequest): Map<String, List<String>> =
        URI(request.authorizationUrl).rawQuery.split('&').groupBy(
            { URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) },
            { URLDecoder.decode(it.substringAfter('=', "missing ="), Charsets.UTF_8) },
        )

    @Suppress("UNCHECKED_CAST")
    private fun fromJava(map: Map<*, *>): Map<String, String> = map as Map<String, String>

    companion object {
        private const val REDIRECT = "https://app/cb"
        private const val BAD_NAME = "invalid extra authorization parameter name"
        private val LONE_HIGH = Char(0xD800).toString()
        private val LONE_LOW = Char(0xDC00).toString()
        private val SDK_PARAMS =
            setOf("response_type", "client_id", "redirect_uri", "scope", "state", "nonce", "code_challenge", "code_challenge_method")

        @JvmStatic
        fun accepted(): List<Arguments> =
            listOf(
                Arguments.of("login_hint", "김 철수+a@ex.com"),
                Arguments.of("prompt", "login"),
                Arguments.of("kc_idp_hint", "google"),
                Arguments.of("max_age", "0"),
                Arguments.of("max_age", "abc"),
                Arguments.of("claims", """{"id_token":{"acr":null}}"""),
                Arguments.of("ui_locales", "ko en"),
                Arguments.of("acr_values", ""),
                Arguments.of("login_hint", "&state=x#f%41"),
                Arguments.of("login_hint", String(Character.toChars(0x1F600))),
                Arguments.of("X.y_z~0-9", "v"),
            )

        @JvmStatic
        fun reserved(): List<String> =
            listOf(
                "response_type",
                "client_id",
                "redirect_uri",
                "scope",
                "state",
                "nonce",
                "code_challenge",
                "code_challenge_method",
                "request",
                "request_uri",
                "response_mode",
                "client_secret",
                "client_assertion",
                "client_assertion_type",
                "code_verifier",
                "Client_Id",
                "STATE",
                "Redirect_Uri",
                "CLIENT_ID",
            )

        @JvmStatic
        fun badNames(): List<String> =
            listOf("", "a b", "a=b", "a&b", "${Char(0x017F)}tate", "state\n", "login_hint\n", "login_hint%00", "é")
    }
}
