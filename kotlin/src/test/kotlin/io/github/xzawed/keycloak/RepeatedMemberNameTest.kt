package io.github.xzawed.keycloak

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.reflect.Modifier
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.charset.Charset
import java.time.Duration
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 토큰 · introspection 응답의 JSON 객체가 — 어느 깊이에서든(배열 안도) — 멤버 이름을 두 번 쓰면 그 본문은 **쓸 수 없다**(RFC 7493
 * §2.3 — 이름은 JSON 이스케이프를 푼 뒤 비교한다: 역슬래시 u0061ctive 는 active 다). 묶음 r 계약 — Java `RepeatedMemberNameTest` 동형:
 *
 * - R1 200 · application/json: 코드 없는 인증 오류, 메시지는 「<token|introspection> response names a member more than once」 로
 *   끝나고 본문의 이름 · 값은 어디에도 싣지 않는다 — 토큰도 active 도 쓰지 않는다. 판정 순서는 UTF-8 → 짝 없는 서로게이트 → 이름 반복.
 * - R2 그 밖의 상태: 쓸 수 없는 본문(이름 반복 · UTF-8 아님 · 짝 없는 서로게이트)은 코드를 싣지 않는다 — 판정과 계급은 상태가 정한다.
 * - R3 200 의 순서: 쓸 수 있는 본문의 error → 미디어 타입(application/json 이 아니면 본문이 무엇이든 그 거부) → 위의 판정 → 해석.
 *
 * 같은 이름이 서로 다른 객체에 있는 것은 반복이 아니다(대조군). 경로: P1 `clientCredentialsToken` · P2 [ClientCredentialsTokenProvider] ·
 * P3 `refresh` · P4 `exchangeCode` · P5 `introspect`. 수정 전(main aa0a5339) 실측: 200 의 이름 반복은 Nimbus(json-smart)가 마지막 값을
 * 써 받아들였고, 그 400 은 마지막 error 를 코드로 실었다.
 */
class RepeatedMemberNameTest {
    /** NOT_JSON_BODY 는 그 경로가 JSON 이 아닌 200 application/json 본문에 내는 것과 같은 메시지의 코드 없는 인증 오류([NOT_JSON_REFERENCE]). */
    private enum class Want { OK, REPEATED, CONTENT_TYPE, NOT_UTF8, SURROGATE, NO_CODE, CODE, NOT_JSON_BODY }

    /** 칸 하나 — 토큰 레인과 introspection 레인의 본문(바이트 그대로 — 직렬화기를 지나지 않는다). */
    private class Cell(
        val id: String,
        val status: Int,
        val type: String?,
        val token: ByteArray,
        val intro: ByteArray,
        val want: Want,
        val code: String?,
    )

    private lateinit var server: HttpServer
    private val handlers = Executors.newCachedThreadPool()

    @Volatile private var reply: Cell = REPEATED_AT_200.first()

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = handlers
        server.createContext("/") { handle(it) }
        server.start()
    }

    /** 있으면 칸을 이것이 낸다([DUPLICATE_CONTENT_TYPE]) — [server] 대신. */
    private var raw: RawIdp? = null

    @AfterTest
    fun stop() {
        server.stop(0)
        handlers.shutdownNow()
        raw?.close()
    }

    private fun handle(ex: HttpExchange) {
        ex.requestBody.readAllBytes()
        val r = reply
        val body = if (ex.requestURI.path.endsWith("/introspect")) r.intro else r.token
        r.type?.let { ex.responseHeaders.add("Content-Type", it) }
        ex.sendResponseHeaders(r.status, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    private fun auth(): AuthClient =
        AuthClient(
            KeycloakConfig(
                serverUrl = "http://127.0.0.1:${raw?.port ?: server.address.port}",
                realm = "r",
                clientId = "app",
                clientSecret = "zebrasecretjk".toCharArray(),
                connectTimeout = Duration.ofSeconds(5),
                readTimeout = Duration.ofSeconds(5),
            ),
        )

    private val paths: Map<String, suspend (AuthClient) -> Any?> =
        linkedMapOf(
            "P1 clientCredentialsToken" to { a -> a.clientCredentialsToken().accessToken },
            "P2 ClientCredentialsTokenProvider" to { a ->
                ClientCredentialsTokenProvider(fetch = { a.clientCredentialsToken() }).accessToken()
            },
            "P3 refresh" to { a -> a.refresh("rt-value").accessToken },
            "P4 exchangeCode" to { a -> a.exchangeCode("code-value", VERIFIER, "https://app.example/cb").accessToken },
            "P5 introspect" to { a -> a.introspect("tok").active },
        )

    /** [paths] 와 [WITH_NONCE] — 0x00 칸은 모든 표면에서 돈다. */
    private val nulPaths: Map<String, suspend (AuthClient) -> Any?> =
        LinkedHashMap(paths).apply {
            this[WITH_NONCE] = { a ->
                a.exchangeCode("code-value", VERIFIER, "https://app.example/cb", expectedNonce = "n-123").accessToken
            }
        }

    /** 오류가 닿는 모든 표현 — 스택 트레이스(원인 사슬), 사슬의 toString, 사슬의 인스턴스 필드 값. */
    private fun renderings(e: Throwable): List<String> {
        val out = mutableListOf<String>()
        val trace = StringWriter()
        e.printStackTrace(PrintWriter(trace))
        out += trace.toString()
        for (x in generateSequence(e) { it.cause }) {
            out += x.toString()
            for (c in generateSequence<Class<*>>(x.javaClass) { it.superclass }.takeWhile { !it.name.startsWith("java.") }) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    try {
                        f.isAccessible = true
                        out += f.get(x).toString()
                    } catch (ignored: ReflectiveOperationException) {
                        // 닿지 않는 필드는 로거도 닿지 않는다
                    } catch (ignored: RuntimeException) {
                        // 같다
                    }
                }
            }
        }
        return out
    }

    private fun suffix(
        path: String,
        want: Want,
    ): String? {
        val kind = if (path.startsWith("P5")) "introspection" else "token"
        return when (want) {
            Want.REPEATED -> "$kind response names a member more than once"
            Want.CONTENT_TYPE -> "$kind response Content-Type is not application/json"
            Want.NOT_UTF8 -> "$kind response is not valid UTF-8"
            Want.SURROGATE -> "$kind response holds an unpaired surrogate escape"
            else -> null
        }
    }

    /** 경로 × 칸 하나의 판정 — 맞으면 null, 아니면 무엇이 틀렸는지. [notJson] 은 그 경로의 [NOT_JSON_REFERENCE] 메시지다. */
    private fun verdict(
        path: String,
        cell: Cell,
        result: Any?,
        thrown: Throwable?,
        notJson: String?,
    ): String? {
        if (cell.want == Want.OK && path == WITH_NONCE) {
            return if (thrown is KeycloakAuthException && thrown.message == MISSING_ID_TOKEN) {
                null
            } else {
                "해석된 뒤 「$MISSING_ID_TOKEN」 여야 한다 — $result · $thrown"
            }
        }
        if (cell.want == Want.OK) {
            val ok: Any = if (path.startsWith("P5")) true else "AT-ok"
            return if (ok == result && thrown == null) null else "성공($ok)이어야 한다 — $result · $thrown"
        }
        if (thrown !is KeycloakAuthException) return "KeycloakAuthException 이어야 한다 — $thrown · 결과 $result"
        if (thrown.oauthError != cell.code) return "코드 ${thrown.oauthError} ≠ ${cell.code} (${thrown.message})"
        if (cell.want == Want.NOT_JSON_BODY && (notJson == null || notJson != thrown.message)) {
            return "JSON 이 아닌 본문과 같은 메시지 「$notJson」 여야 한다 — ${thrown.message}"
        }
        val suffix = suffix(path, cell.want)
        if (suffix != null && thrown.message?.endsWith(suffix) != true) return "메시지가 「$suffix」 로 끝나야 한다 — ${thrown.message}"
        for (text in renderings(thrown)) {
            if (PLANTED in text || PLANTED_VALUE in text) return "본문의 이름 · 값이 오류의 표현에 찍혔다 — $text"
        }
        return null
    }

    /** 칸 하나를 한 경로로 — 결과 값, 아니면 던진 예외. */
    private fun outcomeOf(
        call: suspend (AuthClient) -> Any?,
        cell: Cell,
    ): Any? {
        reply = cell
        raw?.reply = cell
        return try {
            runBlocking { auth().use { call(it) } }
        } catch (e: Exception) {
            e
        }
    }

    private fun assertCells(
        label: String,
        cells: List<Cell>,
        on: Map<String, suspend (AuthClient) -> Any?> = paths,
    ) {
        val table = mutableListOf<String>()
        val wrong = mutableListOf<String>()
        for ((path, call) in on) {
            val notJson = (outcomeOf(call, NOT_JSON_REFERENCE) as? KeycloakAuthException)?.message
            for (cell in cells) {
                val outcome = outcomeOf(call, cell)
                val thrown = outcome as? Exception
                val result = if (thrown == null) outcome else null
                val bad = verdict(path, cell, result, thrown, notJson)
                table += "$path ${cell.id}" + (bad?.let { " WRONG — $it" } ?: " ok")
                if (bad != null) wrong += "$path ${cell.id}: $bad"
            }
        }
        println("[RepeatedMemberNameTest $label]\n  " + table.joinToString("\n  "))
        assertTrue(wrong.isEmpty(), "${wrong.size} cells wrong:\n" + wrong.joinToString("\n"))
    }

    @Test
    fun aRepeatedMemberNameAt200IsRefusedWithoutACodeAndNeverQuoted() = assertCells("R1", REPEATED_AT_200)

    /** 대조군 — 수정 전에도 성공한다(이름 반복 판정이 그것을 거부하지 않는다는 고정). */
    @Test
    fun theSameNameInDifferentObjectsIsNotARepeatedMemberName() = assertCells("controls", CONTROLS)

    @Test
    fun anErrorStatusWhoseBodyCannotBeUsedCarriesNoCode() = assertCells("R2", ERROR_STATUS)

    /** 대조군 — 수정 전에도 앞의 판정이 이긴다(순서의 고정: UTF-8 → 짝 없는 서로게이트 → 이름 반복). */
    @Test
    fun aBodyFailingTwoChecksGetsTheFirstOnesRefusal() = assertCells("order", FAMILY_ORDER)

    @Test
    fun theContentTypeIsJudgedBeforeTheBodyThatCannotBeUsed() = assertCells("R3", CONTENT_TYPE_FIRST)

    /** 묶음 s — 맨 앞 BOM(L1–L5). */
    @Test
    fun aLeadingBomMakesTheBodyUnusable() = assertCells("leading BOM", LEADING_BOM)

    /** BOM 없는 UTF-16 · U+0000 을 품은 본문은 JSON 이 아니다 — 코드가 없다. */
    @Test
    fun aUtf16BodyIsNotJsonAndCarriesNoCode() = assertCells("utf16", UTF16)

    /** 0x00 바이트를 품은 본문은 JSON 이 아니다 — 모든 그랜트 · 토큰 공급자 · nonce 가 있든 없든 코드 교환 · introspection. */
    @Test
    fun aNulByteMakesTheBodyNotJsonAndCarriesNoCode() = assertCells("nul", NUL_CELLS, nulPaths)

    /** 묶음 t C1 — 여러 줄 · 쉼표를 품은 Content-Type 은 application/json 이 아니다(모든 그랜트 · 공급자 · nonce 교환 · introspection). */
    @Test
    fun aDuplicateContentTypeIsNotApplicationJson() {
        raw = RawIdp()
        assertCells("duplicate_content_type", DUPLICATE_CONTENT_TYPE, nulPaths)
    }

    /**
     * 판정 함수 [namesAMemberTwice] · [unusableBody] 를 바로 — 이스케이프 · 이름과 `:` 사이의 공백 · 배열 속 배열 · 맨 위 값이 문자열이나
     * 배열인 텍스트 · 해석되지 않는 텍스트. 거짓인 칸이 대조군이다(main 에는 이 함수들이 없다). Java 의 같은 칸.
     */
    @Test
    fun theRepeatedMemberNameScannerComparesNamesAsTheParserReadsThem() {
        val cells =
            linkedMapOf(
                "{\"a\":1,\"a\":2}" to true,
                "{\"a\" :1 ,\n\t\"a\"\r\n: 2}" to true,
                "[[{\"a\":1}],[{\"b\":[],\"b\":{}}]]" to true,
                "{\"a\":\"x$BS$BS\",\"a\":2}" to true,
                "{\"${BS}u0061\":1,\"a\":2}" to true,
                "{\"${BS}b$BS" + "f$BS" + "n$BS" + "r$BS" + "t$BS/$BS\"$BS$BS\":1,\"${BS}u0008${BS}u000c${BS}u000a${BS}u000d${BS}u0009/" +
                    "${BS}u0022${BS}u005c\":2}" to true,
                "{\"${BS}Ua\":1,\"a\":2}" to true,
                "{\"a\":{},\"b\":[],\"c\":\"a\",\"d\":[\"a\",\"a\"]}" to false,
                "{\"a\":{\"a\":{\"a\":1}}}" to false,
                "{\"${BS}u0061\":1,\"${BS}u0062\":2}" to false,
                "{\"a\":\"{$BS\"a$BS\":1,$BS\"a$BS\":2}\"}" to false,
                "\"${BS}u0061\"" to false,
                "\"a\" \n" to false,
                "[\"a\",\"a\"]" to false,
                "[{\"a\":[\"a\",{\"a\":1}],\"b\":\"a\"},{\"a\":2}]" to false,
                "1" to false,
                "{\"a\":1,\"a\":2" to false,
                "not json" to false,
            )
        val wrong = mutableListOf<String>()
        for ((text, want) in cells) if (namesAMemberTwice(text) != want) wrong += "$want 이어야 한다 — $text"
        val order =
            listOf(
                bytes("{\"a\":\"", NOT_UTF8, "\",\"a\":1}") to "is not valid UTF-8",
                bytes("{\"a\":\"", NOT_UTF8, "\"}", NUL) to "is not valid UTF-8",
                bytes("{\"a\":1}", NUL) to NOT_JSON_TEXT,
                bytes("{\"a\":\"" + jsonEscape("dc00") + "\",", NUL, "\"a\":1}") to NOT_JSON_TEXT,
                bytes(BOM, "{\"a\":\"" + jsonEscape("dc00") + "\"}") to NOT_JSON_TEXT,
                bytes("{\"a\":\"${BS}udc00\",\"a\":1}") to "holds an unpaired surrogate escape",
                bytes("{\"a\":1,\"a\":2}") to REPEATED_NAME,
                bytes("{\"a\":1}") to null,
            )
        for ((body, want) in order) {
            val got = unusableBody(body, String(body, Charsets.UTF_8))
            if (got != want) wrong += "unusableBody ${String(body, Charsets.UTF_8)}: $got ≠ $want"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    private companion object {
        const val PLANTED = "zq9name"
        const val PLANTED_VALUE = "zq9value"
        const val BS = "\\"
        const val TOKF = "\"access_token\":\"AT-ok\",\"token_type\":\"Bearer\",\"expires_in\":300"
        const val ACT = "\"active\":true,\"sub\":\"u1\""
        const val JSON = "application/json"
        const val VERIFIER = "ocelotverifierocelotverifierocelotverifierxx"
        val NOT_UTF8 = byteArrayOf(0xC3.toByte(), 0x28)

        fun bytes(vararg parts: Any): ByteArray {
            val out = ByteArrayOutputStream()
            for (p in parts) out.writeBytes(if (p is ByteArray) p else p.toString().toByteArray(Charsets.UTF_8))
            return out.toByteArray()
        }

        /** 토큰 필드 · introspection 필드 뒤에 같은 꼬리를 붙인 200 칸. */
        fun tail(
            id: String,
            type: String?,
            want: Want,
            vararg tail: Any,
        ): Cell = Cell(id, 200, type, bytes("{", TOKF, bytes(*tail), "}"), bytes("{", ACT, bytes(*tail), "}"), want, null)

        fun same(
            id: String,
            status: Int,
            type: String?,
            want: Want,
            code: String?,
            vararg body: Any,
        ): Cell = bytes(*body).let { Cell(id, status, type, it, it, want, code) }

        /** R1 — 200 · application/json 의 이름 반복. */
        val REPEATED_AT_200 =
            listOf(
                tail("top", JSON, Want.REPEATED, ",\"$PLANTED\":\"$PLANTED_VALUE\",\"$PLANTED\":\"$PLANTED_VALUE\""),
                Cell(
                    "r2",
                    200,
                    JSON,
                    bytes("{\"access_token\":\"JA\",\"token_type\":\"Bearer\",\"expires_in\":300,\"access_token\":\"AT-ok\"}"),
                    bytes("{\"active\":false,\"sub\":\"u1\",\"active\":true}"),
                    Want.REPEATED,
                    null,
                ),
                tail("r1", JSON, Want.REPEATED, ",\"error\":\"invalid_grant\",\"error\":\"\""),
                tail("w3", JSON, Want.REPEATED, ",\"error\":\"\",\"error\":\"invalid_grant\""),
                tail("nested", JSON, Want.REPEATED, ",\"o\":{\"$PLANTED\":1,\"$PLANTED\":2}"),
                tail("array", JSON, Want.REPEATED, ",\"q\":[{\"a\":1},{\"$PLANTED\":1,\"$PLANTED\":2}]"),
                tail("deep", JSON, Want.REPEATED, ",\"q\":[[{\"o\":{\"$PLANTED\":[],\"$PLANTED\":{}}}]]"),
                Cell(
                    "w2",
                    200,
                    JSON,
                    bytes("{\"access_token\":\"JA\",\"token_type\":\"Bearer\",\"expires_in\":300,\"${BS}u0061ccess_token\":\"AT-ok\"}"),
                    bytes("{\"active\":false,\"sub\":\"u1\",\"${BS}u0061ctive\":true}"),
                    Want.REPEATED,
                    null,
                ),
                tail("escaped-error", JSON, Want.REPEATED, ",\"${BS}u0065rror\":\"invalid_grant\",\"error\":\"\""),
                tail("both-escaped", JSON, Want.REPEATED, ",\"${BS}u007aq9name\":1,\"zq9n${BS}u0061me\":2"),
                tail("escaped-quote", JSON, Want.REPEATED, ",\"a$BS\"b\":1,\"a${BS}u0022b\":2"),
                // json-smart 의 이스케이프 — 모르는 이스케이프(대문자 U)는 그 글자째 버리고 x 뒤의 16진 둘을 받는다: 해석기에게 같은 이름이다
                tail("smart-dropped-escape", JSON, Want.REPEATED, ",\"${BS}U$PLANTED\":1,\"$PLANTED\":2"),
                tail("smart-hex-escape", JSON, Want.REPEATED, ",\"${BS}x7aq9name\":1,\"$PLANTED\":2"),
            )

        /** 대조군 — 서로 다른 객체의 같은 이름 · 이스케이프를 풀어도 다른 이름 · 문자열 안의 중복은 반복이 아니다(지금도 성공). */
        val CONTROLS =
            listOf(
                tail("y4", JSON, Want.OK, ",\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]"),
                tail("a-in-a", JSON, Want.OK, ",\"a\":{\"a\":1}"),
                tail("distinct-escapes", JSON, Want.OK, ",\"${BS}u0061\":1,\"A\":2,\"a$BS$BS\":3,\"a$BS/\":4"),
                tail("in-a-string", JSON, Want.OK, ",\"s\":\"{$BS\"x$BS\":1,$BS\"x$BS\":2}\",\"t\":\"x\""),
                tail("name-as-value", JSON, Want.OK, ",\"k\":\"$PLANTED\",\"$PLANTED\":\"k\""),
            )

        /** R2 — 오류 상태의 쓸 수 없는 본문은 코드를 싣지 않는다. 마지막 칸은 대조군(쓸 수 있는 본문은 지금처럼 싣는다). */
        private const val TWO_ERRORS = "{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"

        val ERROR_STATUS =
            listOf(
                same("r5", 400, JSON, Want.NO_CODE, null, TWO_ERRORS),
                same("y3", 400, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"$PLANTED\":1,\"$PLANTED\":2}"),
                same("r3", 400, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"error_description\":\"", NOT_UTF8, "\"}"),
                same("x1", 400, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"error_description\":\"${BS}ud800\"}"),
                same(
                    "escaped-error-400",
                    400,
                    JSON,
                    Want.NO_CODE,
                    null,
                    "{\"error\":\"invalid_grant\",\"${BS}u0065rror\":\"invalid_client\"}",
                ),
                same("nested-400", 400, JSON, Want.NO_CODE, null, "{\"error\":\"invalid_grant\",\"o\":[{\"$PLANTED\":1,\"$PLANTED\":2}]}"),
                same("r5-201", 201, JSON, Want.NO_CODE, null, TWO_ERRORS),
                same("r5-503-text", 503, "text/plain", Want.NO_CODE, null, TWO_ERRORS),
                same(
                    "y4-400",
                    400,
                    JSON,
                    Want.CODE,
                    "invalid_grant",
                    "{\"error\":\"invalid_grant\",\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]}",
                ),
            )

        /** R1 의 순서 — 두 판정에 걸리는 본문은 앞의 것의 거부다(지금도 그렇다 — 대조군). */
        val FAMILY_ORDER =
            listOf(
                tail("utf8-and-repeated", JSON, Want.NOT_UTF8, ",\"$PLANTED\":\"", NOT_UTF8, "\",\"$PLANTED\":1"),
                tail("surrogate-and-repeated", JSON, Want.SURROGATE, ",\"$PLANTED\":\"${BS}udc00\",\"$PLANTED\":1"),
            )

        /** R3 — 200 의 미디어 타입이 application/json 이 아니면 본문이 무엇이든 그 거부다. 쓸 수 있는 본문의 error 는 그보다 앞선다. */
        val CONTENT_TYPE_FIRST =
            listOf(
                tail("y1", "text/plain", Want.CONTENT_TYPE, ",\"x\":\"", NOT_UTF8, "\""),
                tail("y2", "text/plain", Want.CONTENT_TYPE, ",\"o\":{\"a\":1,\"a\":2}"),
                tail("surrogate-text", "text/plain", Want.CONTENT_TYPE, ",\"x\":\"${BS}ud800\""),
                same("repeated-error-text", 200, "text/plain", Want.CONTENT_TYPE, null, TWO_ERRORS),
                same("repeated-error-no-type", 200, null, Want.CONTENT_TYPE, null, TWO_ERRORS),
                same("r7", 200, "text/plain", Want.CONTENT_TYPE, null, "not json"),
                same("d1", 200, "text/plain", Want.CODE, "invalid_grant", "{\"error\":\"invalid_grant\"}"),
            )

        /** UTF-8 BOM(EF BB BF) — 숫자로 짓는다. */
        val BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

        /** 그 경로가 JSON 이 아닌 200 application/json 본문에 내는 오류 — NOT_JSON_BODY 칸의 기준(경로마다 한 번 돈다). */
        val NOT_JSON_REFERENCE = same("not-json-reference", 200, JSON, Want.NO_CODE, null, "not json")

        /** [tail] 의 본문 앞에 BOM 을 단 200 칸. */
        fun tailAfterBom(
            id: String,
            type: String?,
            want: Want,
            vararg tail: Any,
        ): Cell = Cell(id, 200, type, bytes(BOM, "{", TOKF, bytes(*tail), "}"), bytes(BOM, "{", ACT, bytes(*tail), "}"), want, null)

        private const val ERROR_BODY = "{\"error\":\"invalid_grant\"}"

        /**
         * 묶음 s N1–N4 — 맨 앞 세 바이트가 UTF-8 BOM 인 본문은 쓸 수 없다(순서: UTF-8 아님 → 맨 앞 BOM → 짝 없는 서로게이트 → 이름 반복).
         * 200 · application/json 은 JSON 이 아닌 본문과 같은 거부(N2 — 그 뒤가 이름을 두 번 쓰거나 error 를 실어도), 그 밖의 상태는 코드가
         * 없고(N3), 다른 미디어 타입의 200 은 Content-Type 의 거부다(N4). 맨 앞이 아닌 BOM 은 세지 않는다(대조군).
         */
        val LEADING_BOM =
            listOf(
                Cell(
                    "L1 leading_bom usable body",
                    200,
                    JSON,
                    bytes(BOM, "{", TOKF, "}"),
                    bytes(BOM, "{", ACT, "}"),
                    Want.NOT_JSON_BODY,
                    null,
                ),
                tailAfterBom("L2 leading_bom repeated name", JSON, Want.NOT_JSON_BODY, ",\"$PLANTED\":\"$PLANTED_VALUE\",\"$PLANTED\":1"),
                same("L2e leading_bom error", 200, JSON, Want.NOT_JSON_BODY, null, BOM, ERROR_BODY),
                same("L3 leading_bom 400", 400, JSON, Want.NO_CODE, null, BOM, ERROR_BODY),
                same("L3b leading_bom 201", 201, JSON, Want.NO_CODE, null, BOM, ERROR_BODY),
                same("L4 leading_bom text/plain", 200, "text/plain", Want.CONTENT_TYPE, null, BOM, ERROR_BODY),
                same("L4b leading_bom no Content-Type", 200, null, Want.CONTENT_TYPE, null, BOM, ERROR_BODY),
                tailAfterBom("L5 leading_bom then not UTF-8", JSON, Want.NOT_UTF8, ",\"x\":\"", NOT_UTF8, "\""),
                tail("leading_bom inside a string (control)", JSON, Want.OK, ",\"x\":\"", BOM, "\""),
            )

        /** BOM 없는 UTF-16 으로 쓴 200 칸 — 토큰 레인은 `{TOKF}`, introspection 레인은 `{ACT}`. */
        fun utf16(
            id: String,
            charset: Charset,
        ): Cell = Cell(id, 200, JSON, "{$TOKF}".toByteArray(charset), "{$ACT}".toByteArray(charset), Want.NOT_JSON_BODY, null)

        /**
         * BOM 없는 UTF-16(LE · BE) · U+0000 — 토큰 · introspection 응답은 UTF-8 글로 읽고 인코딩을 짐작하지 않는다: U+0000 을 품은 본문은
         * JSON 이 아니다. 오류 상태는 코드가 없고, 200 application/json 은 JSON 이 아닌 본문의 거부, 다른 미디어 타입의 200 은
         * Content-Type 의 거부다. 첫 칸은 대조군(같은 오류의 UTF-8). auth 레인은 수정 전(main 1b6ac8b8)에도 이렇다 — 고정이다(admin 자기
         * 부여는 `AdminGrantRepeatedMemberNameTest` 의 같은 칸). Java 의 같은 칸.
         */
        val UTF16 =
            listOf(
                same("utf16 control: the same error in UTF-8 at 400", 400, JSON, Want.CODE, "invalid_grant", ERROR_BODY),
                same("utf16le 400", 400, JSON, Want.NO_CODE, null, ERROR_BODY.toByteArray(Charsets.UTF_16LE)),
                same("utf16be 400", 400, JSON, Want.NO_CODE, null, ERROR_BODY.toByteArray(Charsets.UTF_16BE)),
                same("utf16le 201", 201, JSON, Want.NO_CODE, null, ERROR_BODY.toByteArray(Charsets.UTF_16LE)),
                same("utf16be 201", 201, JSON, Want.NO_CODE, null, ERROR_BODY.toByteArray(Charsets.UTF_16BE)),
                same(
                    "utf16 U+0000 inside a later string at 400",
                    400,
                    JSON,
                    Want.NO_CODE,
                    null,
                    "{\"error\":\"invalid_grant\",\"error_description\":\"a",
                    byteArrayOf(0),
                    "b\"}",
                ),
                same("utf16le 200 error", 200, JSON, Want.NOT_JSON_BODY, null, ERROR_BODY.toByteArray(Charsets.UTF_16LE)),
                same("utf16be 200 error", 200, JSON, Want.NOT_JSON_BODY, null, ERROR_BODY.toByteArray(Charsets.UTF_16BE)),
                utf16("utf16le 200 usable body", Charsets.UTF_16LE),
                utf16("utf16be 200 usable body", Charsets.UTF_16BE),
                same("utf16le 200 text/plain error", 200, "text/plain", Want.CONTENT_TYPE, null, ERROR_BODY.toByteArray(Charsets.UTF_16LE)),
            )

        /** nonce 가 있는 코드 교환 — 쓸 수 있는 본문은 해석된 뒤 nonce 검증에서 거부된다([MISSING_ID_TOKEN]). */
        const val WITH_NONCE = "P4n exchangeCode with a nonce"
        const val MISSING_ID_TOKEN = "Authorization code exchange failed: missing id_token for nonce validation"

        /** 0x00 바이트 하나 — 숫자로 짓는다. */
        val NUL = byteArrayOf(0)

        /** JSON 의 역슬래시-u 이스케이프 — 역슬래시는 글자 번호(92)로 짓는다. */
        fun jsonEscape(hex4: String): String = Char(92).toString() + "u" + hex4

        /** 쓸 수 있는 본문(`{TOKF}` · `{ACT}`) 뒤에 [after] 를 붙인 200 칸. */
        fun after(
            id: String,
            type: String?,
            want: Want,
            vararg after: Any,
        ): Cell = Cell(id, 200, type, bytes("{", TOKF, "}", bytes(*after)), bytes("{", ACT, "}", bytes(*after)), want, null)

        /**
         * 0x00 바이트 — 토큰 · introspection 본문의 어디에든(값 뒤 · 멤버 사이 · 문자열 안에 날것으로) 0x00 이 있으면 JSON 이 아니다(RFC 8259 —
         * 문자열 안의 U+0000 은 이스케이프로만 쓴다). 200 application/json 은 JSON 이 아닌 본문과 같은 거부(아무것도 쓰지 않는다), 그 밖의
         * 상태는 코드가 없고(판정은 상태가 한다), 다른 미디어 타입의 200 은 Content-Type 의 거부다. 순서: UTF-8 아님 → 맨 앞 BOM → 0x00 →
         * 짝 없는 서로게이트 → 이름 반복. 이스케이프로 쓴 U+0000 은 JSON 이다(대조군). 수정 전(3058c486)에는 값 뒤의 0x00 을 json-smart 가
         * 받아들여 토큰 · active=true 를 썼고 그 400 은 코드를 실었다. Java 의 같은 칸.
         */
        val NUL_CELLS =
            listOf(
                after("nul at the end 200", JSON, Want.NOT_JSON_BODY, NUL),
                tail("nul between members 200", JSON, Want.NOT_JSON_BODY, ",", NUL, "\"x\":1"),
                tail("nul inside a string value 200", JSON, Want.NOT_JSON_BODY, ",\"x\":\"a", NUL, "b\""),
                same("nul at the end 200 error", 200, JSON, Want.NOT_JSON_BODY, null, ERROR_BODY, NUL),
                same("nul at the end 400", 400, JSON, Want.NO_CODE, null, ERROR_BODY, NUL),
                same(
                    "nul at the end 400 description not read",
                    400,
                    JSON,
                    Want.NO_CODE,
                    null,
                    "{\"error\":\"invalid_grant\",\"error_description\":\"$PLANTED_VALUE\"}",
                    NUL,
                ),
                same(
                    "nul between members 400",
                    400,
                    JSON,
                    Want.NO_CODE,
                    null,
                    "{\"error\":\"invalid_grant\",",
                    NUL,
                    "\"error_description\":\"d\"}",
                ),
                same(
                    "nul inside a string value 400",
                    400,
                    JSON,
                    Want.NO_CODE,
                    null,
                    "{\"error\":\"invalid_grant\",\"error_description\":\"a",
                    NUL,
                    "b\"}",
                ),
                same("nul at the end 201", 201, JSON, Want.NO_CODE, null, ERROR_BODY, NUL),
                same("nul at the end 200 text/plain error", 200, "text/plain", Want.CONTENT_TYPE, null, ERROR_BODY, NUL),
                after("nul at the end 200 no Content-Type", null, Want.CONTENT_TYPE, NUL),
                tail(
                    "nul before an unpaired surrogate",
                    JSON,
                    Want.NOT_JSON_BODY,
                    ",\"x\":\"" + jsonEscape("dc00") + "\",",
                    NUL,
                    "\"y\":1",
                ),
                tail("nul before a repeated name", JSON, Want.NOT_JSON_BODY, ",\"$PLANTED\":\"$PLANTED_VALUE\",", NUL, "\"$PLANTED\":1"),
                tail("nul after not UTF-8", JSON, Want.NOT_UTF8, ",\"x\":\"", NOT_UTF8, "\",", NUL, "\"y\":1"),
                tailAfterBom(
                    "nul family order: leading BOM before an unpaired surrogate",
                    JSON,
                    Want.NOT_JSON_BODY,
                    ",\"x\":\"" + jsonEscape("dc00") + "\"",
                ),
                tail("nul escaped inside a string value 200 (control)", JSON, Want.OK, ",\"x\":\"a" + jsonEscape("0000") + "b\""),
                same(
                    "nul escaped inside a string value 400 (control)",
                    400,
                    JSON,
                    Want.CODE,
                    "invalid_grant",
                    "{\"error\":\"invalid_grant\",\"error_description\":\"a" + jsonEscape("0000") + "b\"}",
                ),
                // 묶음 t N — BOM 없는 UTF-16 도 0x00 을 품은 본문이다: nonce 가 있는 코드 교환까지 모든 표면에서(utf16 표는 nonce 경로를 돌지 않는다)
                utf16("nul_byte utf16le 200 usable body", Charsets.UTF_16LE),
                utf16("nul_byte utf16be 200 usable body", Charsets.UTF_16BE),
                same("nul_byte utf16le 400", 400, JSON, Want.NO_CODE, null, ERROR_BODY.toByteArray(Charsets.UTF_16LE)),
                same("nul_byte utf16be 400", 400, JSON, Want.NO_CODE, null, ERROR_BODY.toByteArray(Charsets.UTF_16BE)),
            )

        private const val TEXT = "text/plain"

        /** Content-Type 머리 줄 여럿 — [RawIdp] 가 한 줄씩 쓴다. */
        fun lines(vararg values: String): String = values.joinToString("\n")

        /**
         * 묶음 t 계약 C1(등록부 content-type-duplicate-divergent) — 판정이 보는 값은 RFC 9110 §5.3 이 합친 Content-Type 이다: 받은 순서의
         * 모든 줄을 ", " 로 이은 것(머리 이름의 대소문자는 가리지 않는다). 그 값에 쉼표가 하나라도 있으면(따옴표 안이어도) 200 은
         * application/json 이 아니다 — 「… Content-Type is not application/json」, 코드 없음, 토큰 · active 를 쓰지 않는다. 쓸 수 있는 본문의
         * error 는 여전히 어느 Content-Type 에서든 센다(R3 의 순서 그대로). 대조군(한 줄 · charset · 대소문자 · 앞뒤 공백)은 지금처럼 성공한다.
         * 수정 전(main f8b514c6) 실측: D1 · D2 · D4 · D7 · D8 · D9 는 첫 줄만 읽어 성공했다. Java 의 같은 칸.
         */
        val DUPLICATE_CONTENT_TYPE =
            listOf(
                tail("D1 duplicate_content_type json + json", lines(JSON, JSON), Want.CONTENT_TYPE),
                tail("D2 duplicate_content_type json + text/plain", lines(JSON, TEXT), Want.CONTENT_TYPE),
                tail("D3 duplicate_content_type text/plain + json", lines(TEXT, JSON), Want.CONTENT_TYPE),
                tail("D4 duplicate_content_type json + json;charset", lines(JSON, "$JSON; charset=utf-8"), Want.CONTENT_TYPE),
                tail("D6 duplicate_content_type one line json, text/plain", "$JSON, $TEXT", Want.CONTENT_TYPE),
                tail("D7 duplicate_content_type json;charset + text/plain", lines("$JSON; charset=utf-8", TEXT), Want.CONTENT_TYPE),
                tail("D8 duplicate_content_type one line json;charset, text/plain", "$JSON; charset=utf-8, $TEXT", Want.CONTENT_TYPE),
                tail("D9 duplicate_content_type one line json; x=\"a,b\"", "$JSON; x=\"a,b\"", Want.CONTENT_TYPE),
                tail(
                    "D2c duplicate_content_type names differ in case: json + text/plain",
                    lines("Content-Type: $JSON", "content-type: $TEXT"),
                    Want.CONTENT_TYPE,
                ),
                tail(
                    "D3c duplicate_content_type names differ in case: text/plain + json",
                    lines("content-type: $TEXT", "Content-Type: $JSON"),
                    Want.CONTENT_TYPE,
                ),
                tail(
                    "D1u duplicate_content_type json + json, body not UTF-8",
                    lines(JSON, JSON),
                    Want.CONTENT_TYPE,
                    ",\"x\":\"",
                    NOT_UTF8,
                    "\"",
                ),
                same(
                    "D2e duplicate_content_type json + text/plain 200 error",
                    200,
                    lines(JSON, TEXT),
                    Want.CODE,
                    "invalid_grant",
                    ERROR_BODY,
                ),
                same(
                    "D3e duplicate_content_type text/plain + json 400 error",
                    400,
                    lines(TEXT, JSON),
                    Want.CODE,
                    "invalid_grant",
                    ERROR_BODY,
                ),
                tail("duplicate_content_type control: application/json", JSON, Want.OK),
                tail("duplicate_content_type control: application/json; charset=utf-8", "$JSON; charset=utf-8", Want.OK),
                tail("duplicate_content_type control: Application/JSON", "Application/JSON", Want.OK),
                tail("duplicate_content_type control: SP application/json SP", " $JSON ", Want.OK),
            )
    }

    /**
     * 머리 줄을 받은 그대로 쓰는 IdP — [HttpServer] 는 머리 이름을 고쳐 쓴다(「Content-type」 — 대소문자만 다른 두 이름을 지을 수 없다).
     * `type` 의 줄마다 한 머리 줄이다: `:` 가 있으면 그 줄 그대로, 없으면 `Content-Type: ` 뒤의 값이다. 요청마다 연결 하나(`Connection: close`).
     */
    private class RawIdp : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

        @Volatile var reply: Cell? = null

        init {
            Thread(::serve, "raw-idp").apply { isDaemon = true }.start()
        }

        val port: Int get() = socket.localPort

        private fun serve() {
            while (!socket.isClosed) {
                try {
                    socket.accept().use { s ->
                        val path = readRequest(s.getInputStream())
                        val r = checkNotNull(reply)
                        val body = if (path.endsWith("/introspect")) r.intro else r.token
                        val head = StringBuilder("HTTP/1.1 ${r.status} R\r\n")
                        r.type?.split("\n")?.forEach { line ->
                            head
                                .append(
                                    if (':' in
                                        line
                                    ) {
                                        line
                                    } else {
                                        "Content-Type: $line"
                                    },
                                ).append("\r\n")
                        }
                        head.append("Content-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                        s.getOutputStream().apply {
                            write(head.toString().toByteArray(Charsets.ISO_8859_1))
                            write(body)
                            flush()
                        }
                    }
                } catch (closed: IOException) {
                    // 닫혔다 — 고리가 끝난다
                }
            }
        }

        override fun close() = socket.close()

        private companion object {
            /** 요청 머리를 끝까지 읽고 Content-Length 만큼 본문을 버린다 — 요청 줄의 경로를 돌려준다. */
            fun readRequest(input: InputStream): String {
                val head = ByteArrayOutputStream()
                var matched = 0
                while (matched < 4) {
                    val b = input.read()
                    if (b < 0) throw IOException("request head cut")
                    head.write(b)
                    matched =
                        when {
                            b == (if (matched % 2 == 0) '\r'.code else '\n'.code) -> matched + 1
                            b == '\r'.code -> 1
                            else -> 0
                        }
                }
                val lines = head.toString(Charsets.ISO_8859_1).split("\r\n")
                for (line in lines) {
                    if (line.regionMatches(0, "Content-Length:", 0, 15, ignoreCase = true)) {
                        input.readNBytes(line.substring(15).trim().toInt())
                    }
                }
                return lines[0].split(" ")[1]
            }
        }
    }
}
