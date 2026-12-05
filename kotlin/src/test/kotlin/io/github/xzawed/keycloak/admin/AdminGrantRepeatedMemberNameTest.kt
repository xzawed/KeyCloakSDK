package io.github.xzawed.keycloak.admin

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.xzawed.keycloak.KeycloakAuthException
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.bindingNamesAMemberTwice
import io.github.xzawed.keycloak.cannotBeUsed
import io.github.xzawed.keycloak.judgedTokenBody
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
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * admin 의 자기 그랜트도 이름을 두 번 쓴 토큰 응답을 쓰지 않는다 — auth 레인 `RepeatedMemberNameTest` 의 admin 판(묶음 r 계약 · Java
 * `AdminGrantRepeatedMemberNameTest` 동형).
 *
 * - R1 200 · application/json: 어느 깊이의 객체든(배열 안도) 이름이 두 번이면 — 이스케이프를 푼 뒤 비교한다 — 코드 없는 인증 오류,
 *   메시지는 [REPEATED] 로 끝나고 admin 요청은 하나도 나가지 않는다. 본문의 이름 · 값은 어디에도 싣지 않는다.
 * - R2 그 밖의 상태: 쓸 수 없는 본문(이름 반복 · UTF-8 아님 · 짝 없는 서로게이트)은 코드를 싣지 않는다.
 * - R3 200: 쓸 수 있는 본문의 error → 미디어 타입 → UTF-8 → 짝 없는 서로게이트 → 이름 반복 → 토큰.
 *
 * 수정 전(main aa0a5339) 실측: r1 은 첫 error 를 코드로 실은 거부(invalid_grant), r2 · r6 · w2 는 결합(Jackson)이 마지막 값을 써 admin
 * 요청이 나갔고, 400 의 이름 반복 · 잘못된 UTF-8 · 짝 없는 서로게이트는 첫 error 를 코드로 실었다. y1(200 text/plain · UTF-8 아님)은
 * 「HTTP 200 (unusable token response)」 였다.
 */
class AdminGrantRepeatedMemberNameTest {
    /** [ok] 는 admin 요청 하나로 성공, 아니면 [code] 의 인증 오류와 그 메시지의 끝([suffix] — null 이면 보지 않는다). */
    private class Cell(
        val id: String,
        val status: Int,
        val type: String?,
        val body: ByteArray,
        val ok: Boolean,
        val code: String?,
        val suffix: String?,
    )

    private lateinit var server: HttpServer
    private val handlers = Executors.newCachedThreadPool()
    private val adminHits = AtomicInteger()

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
        val path = ex.requestURI.path
        when {
            path == TOKEN_PATH -> reply.let { send(ex, it.status, it.type, it.body) }
            path.startsWith("/admin/realms/r/users") -> {
                adminHits.incrementAndGet()
                send(ex, 200, JSON, "[]".toByteArray())
            }
            else -> send(ex, 404, JSON, """{"error":"not found"}""".toByteArray())
        }
    }

    private fun send(
        ex: HttpExchange,
        status: Int,
        type: String?,
        body: ByteArray,
    ) {
        type?.let { ex.responseHeaders.add("Content-Type", it) }
        ex.sendResponseHeaders(status, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    private fun admin(): AdminClient =
        AdminClient(
            KeycloakConfig(
                serverUrl = "http://127.0.0.1:${raw?.port ?: server.address.port}",
                realm = "r",
                clientId = "app",
                clientSecret = SECRET.toCharArray(),
                connectTimeout = Duration.ofSeconds(5),
                readTimeout = Duration.ofSeconds(5),
            ),
        )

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

    /** 칸 하나의 판정 — 맞으면 null, 아니면 무엇이 틀렸는지. */
    private fun verdict(
        cell: Cell,
        users: Int?,
        thrown: Throwable?,
        hits: Int,
    ): String? {
        if (cell.ok) {
            return if (users != null && thrown == null && hits == 1) null else "admin 요청 하나로 성공해야 한다 — users=$users · admin $hits · $thrown"
        }
        if (hits != 0) return "거부한 그랜트가 admin 요청을 보냈다 — admin $hits"
        if (thrown !is KeycloakAuthException) return "KeycloakAuthException 이어야 한다 — $thrown · users=$users"
        if (thrown.oauthError != cell.code) return "코드 ${thrown.oauthError} ≠ ${cell.code} (${thrown.message})"
        if (cell.suffix != null && thrown.message?.endsWith(cell.suffix) != true) {
            return "메시지가 「${cell.suffix}」 로 끝나야 한다 — ${thrown.message}"
        }
        for (text in renderings(thrown)) {
            if (PLANTED in text || PLANTED_VALUE in text) return "본문의 이름 · 값이 오류의 표현에 찍혔다 — $text"
        }
        return null
    }

    private fun assertCells(
        label: String,
        cells: List<Cell>,
    ) {
        val table = mutableListOf<String>()
        val wrong = mutableListOf<String>()
        for (cell in cells) {
            reply = cell
            adminHits.set(0)
            var users: Int? = null
            var thrown: Throwable? = null
            try {
                users = runBlocking { admin().use { it.users().search("", 0, 1).size } }
            } catch (e: Exception) {
                thrown = e
            }
            val bad = verdict(cell, users, thrown, adminHits.get())
            table += cell.id + (bad?.let { " WRONG — $it" } ?: " ok")
            if (bad != null) wrong += "${cell.id}: $bad"
        }
        println("[AdminGrantRepeatedMemberNameTest $label]\n  " + table.joinToString("\n  "))
        assertTrue(wrong.isEmpty(), "${wrong.size} cells wrong:\n" + wrong.joinToString("\n"))
    }

    @Test
    fun aRepeatedMemberNameAt200IsRefusedWithoutACodeAndSendsNoAdminRequest() = assertCells("R1", REPEATED_AT_200)

    /** 대조군 — 수정 전에도 성공한다. */
    @Test
    fun theSameNameInDifferentObjectsIsNotARepeatedMemberName() = assertCells("controls", CONTROLS)

    @Test
    fun anErrorStatusWhoseBodyCannotBeUsedCarriesNoCode() = assertCells("R2", ERROR_STATUS)

    @Test
    fun theContentTypeIsJudgedBeforeTheBodyThatCannotBeUsed() = assertCells("R3", ORDER)

    /** 묶음 s — 맨 앞 BOM(L1–L5). */
    @Test
    fun aLeadingBomMakesTheBodyUnusable() = assertCells("leading BOM", LEADING_BOM)

    /** 묶음 s — E1(X1 · X2 · X4 · X5, admin 에는 nonce 가 없다). */
    @Test
    fun anOverCapIdTokenIsRefusedAndSendsNoAdminRequest_idTokenCap() = assertCells("id_token cap", ID_TOKEN_CAP_CELLS)

    /** BOM 없는 UTF-16 · U+0000 을 품은 본문은 JSON 이 아니다 — 코드가 없다. */
    @Test
    fun aUtf16BodyIsNotJsonAndCarriesNoCode() = assertCells("utf16", UTF16)

    /** 묶음 t N — 0x00 바이트를 품은 본문(값 뒤 · 문자열 안 · BOM 없는 UTF-16LE · BE)은 JSON 이 아니다(200 · 400). */
    @Test
    fun aNulByteMakesTheBodyNotJsonAndSendsNoAdminRequest() = assertCells("nul_byte", NUL_BYTE)

    /** 묶음 t C1 — 여러 줄 · 쉼표를 품은 Content-Type 은 application/json 이 아니다 — D3 과 같은 거부, admin 요청 0. */
    @Test
    fun aDuplicateContentTypeIsNotApplicationJsonAndSendsNoAdminRequest() {
        raw = RawIdp()
        assertCells("duplicate_content_type", DUPLICATE_CONTENT_TYPE)
    }

    /** 묶음 t JVM admin — RESTEasy 가 해석하지 못하는 Content-Type 도 판정이 먼저다(전송 실패가 아니다). */
    @Test
    fun anUnparsedContentTypeIsJudgedBeforeRestEasyReadsIt_duplicateContentType() {
        raw = RawIdp()
        assertCells("duplicate_content_type unparsed", UNPARSED_MEDIA_TYPE)
    }

    /** 0x00 · 맨 앞 BOM 은 짝 없는 서로게이트보다 먼저다 — 공개 거부(코드 없음 · admin 요청 0)와 가드의 판정(JSON 이 아닌 본문의 REJECTED). */
    @Test
    fun aNulOrALeadingBomIsJudgedBeforeAnUnpairedSurrogate() {
        assertCells("nul order", NUL_ORDER)
        val table = mutableListOf<String>()
        val wrong = mutableListOf<String>()
        for (cell in NUL_ORDER) {
            val got =
                try {
                    judgedTokenBody(200, { cell.body }, { true }, emptyList(), json = true) {}
                } catch (e: IOException) {
                    e
                }
            val line = "${cell.id} → " + (got?.let { "${it.javaClass.simpleName}(${(it as? Throwable)?.message})" } ?: "null")
            table += line
            if (got !is UnusableTokenResponse || got.message != TokenResponseGuard.REJECTED) {
                wrong += "$line — UnusableTokenResponse(${TokenResponseGuard.REJECTED}) 이어야 한다"
            }
        }
        println("[AdminGrantRepeatedMemberNameTest nul order — guard]\n  " + table.joinToString("\n  "))
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    /**
     * 맨 앞 BOM 의 판정을 바로 — [cannotBeUsed](오류 상태의 코드 · 200 의 error 를 세지 않는 자리)는 맨 앞 BOM 을 쓸 수 없다고 하고 맨 앞이
     * 아닌 BOM 은 아니다. [judgedTokenBody] 의 순서는 UTF-8 아님 → 맨 앞 BOM(JSON 이 아닌 본문의 거부) → 짝 없는 서로게이트 → 이름 반복이다
     * — 공개 메시지는 UTF-8 아님과 BOM 이 같아(「(unusable token response)」) 순서는 여기서만 보인다. Java 의 같은 칸.
     */
    @Test
    fun aLeadingBomIsJudgedAfterUtf8AndBeforeTheRestOfTheFamily() {
        val wrong = mutableListOf<String>()
        if (!cannotBeUsed(bytes(BOM, "{\"a\":1}"))) wrong += "맨 앞 BOM 은 쓸 수 없다"
        if (!cannotBeUsed(BOM)) wrong += "BOM 하나뿐인 본문도 쓸 수 없다"
        if (cannotBeUsed(bytes("{\"a\":\"", BOM, "\"}"))) wrong += "맨 앞이 아닌 BOM 은 세지 않는다"
        if (cannotBeUsed(bytes(" ", BOM, "{\"a\":1}"))) wrong += "공백 뒤의 BOM 은 맨 앞이 아니다"
        val nearMisses =
            mapOf(
                "EF BB BE(U+FEFE)" to byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBE.toByte()),
                "EF BF BB(U+FFFB)" to byteArrayOf(0xEF.toByte(), 0xBF.toByte(), 0xBB.toByte()),
            )
        for ((id, lead) in nearMisses) if (cannotBeUsed(bytes(lead, "{\"a\":1}"))) wrong += "$id 는 BOM 이 아니다"
        val order =
            listOf(
                Triple("not UTF-8 before BOM", bytes(BOM, "{\"a\":\"", NOT_UTF8, "\"}"), TokenResponseGuard.NOT_UTF8),
                Triple("BOM before the surrogate", bytes(BOM, "{\"a\":\"${BS}ud800\"}"), TokenResponseGuard.REJECTED),
                Triple("BOM before the repeated name", bytes(BOM, "{\"a\":1,\"a\":2}"), TokenResponseGuard.REJECTED),
                Triple("BOM before a usable token", bytes(BOM, "{", TOKF, "}"), TokenResponseGuard.REJECTED),
            )
        for ((id, body, message) in order) {
            val got =
                try {
                    judgedTokenBody(200, { body }, { true }, emptyList(), json = true) {}
                } catch (e: IOException) {
                    e
                }
            if (got !is UnusableTokenResponse || got.message != message) wrong += "$id: UnusableTokenResponse($message) 이어야 한다 — $got"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    /**
     * 판정 함수 [bindingNamesAMemberTwice] · [cannotBeUsed] 를 바로 — 이스케이프 · 배열 속 배열 · 맨 위 값이 스칼라 · 빈 본문 · 첫 값 뒤의
     * 꼬리(결합은 첫 값만 읽는다) · 형식이 틀린 본문. 거짓인 칸이 대조군이다(main 에는 이 함수들이 없다). Java 의 같은 칸.
     */
    @Test
    fun theRepeatedMemberNameScannerReadsTheFirstValueAsTheBindingDoes() {
        val cells =
            linkedMapOf(
                "{\"a\":1,\"a\":2}" to true,
                "[[{\"a\":1}],[{\"b\":[],\"b\":{}}]]" to true,
                "{\"${BS}u0061\":1,\"a\":2}" to true,
                "{\"a\":1,\"a\":2} trailing" to true,
                "{\"a\":{},\"b\":[],\"c\":\"a\",\"d\":[\"a\",\"a\"],\"e\":null,\"f\":true,\"g\":1.5}" to false,
                "{\"a\":{\"a\":{\"a\":1}}}" to false,
                "{\"a\":1} {\"a\":1,\"a\":2}" to false,
                "[\"a\",\"a\"]" to false,
                "1" to false,
                "" to false,
                "{\"a\":1,\"a\":2" to false,
                "not json" to false,
            )
        val wrong = mutableListOf<String>()
        for ((text, want) in cells) {
            if (bindingNamesAMemberTwice(bytes(text)) != want) wrong += "$want 이어야 한다 — $text"
            if (cannotBeUsed(bytes(text)) != want) wrong += "cannotBeUsed $want 이어야 한다 — $text"
        }
        if (!cannotBeUsed(bytes("{\"a\":\"", NOT_UTF8, "\"}"))) wrong += "UTF-8 아님은 쓸 수 없다"
        if (!cannotBeUsed(bytes("{\"a\":\"${BS}ud800\"}"))) wrong += "짝 없는 서로게이트는 쓸 수 없다"
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    private companion object {
        const val REPEATED = "Admin token request failed: token response names a member more than once"
        const val NOT_JSON = "Admin token request failed: token response Content-Type is not application/json"
        const val SECRET = "zebrasecretjk"
        const val TOKEN_PATH = "/realms/r/protocol/openid-connect/token"
        const val PLANTED = "zq9name"
        const val PLANTED_VALUE = "zq9value"
        const val BS = "\\"
        const val JWT = "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln"
        const val TOKF = "\"access_token\":\"$JWT\",\"token_type\":\"Bearer\",\"expires_in\":300"
        const val JSON = "application/json"
        val NOT_UTF8 = byteArrayOf(0xC3.toByte(), 0x28)

        fun bytes(vararg parts: Any): ByteArray {
            val out = ByteArrayOutputStream()
            for (p in parts) out.writeBytes(if (p is ByteArray) p else p.toString().toByteArray(Charsets.UTF_8))
            return out.toByteArray()
        }

        fun refused(
            id: String,
            suffix: String,
            vararg tail: Any,
        ): Cell = Cell(id, 200, JSON, bytes("{", TOKF, bytes(*tail), "}"), false, null, suffix)

        fun ok(
            id: String,
            vararg tail: Any,
        ): Cell = Cell(id, 200, JSON, bytes("{", TOKF, bytes(*tail), "}"), true, null, null)

        fun status(
            id: String,
            status: Int,
            type: String?,
            code: String?,
            vararg body: Any,
        ): Cell = Cell(id, status, type, bytes(*body), false, code, null)

        val NUL_AND_ERROR = bytes("{\"error\":\"invalid_grant\"}", byteArrayOf(0))

        val REPEATED_AT_200 =
            listOf(
                refused("top", REPEATED, ",\"$PLANTED\":\"$PLANTED_VALUE\",\"$PLANTED\":\"$PLANTED_VALUE\""),
                Cell(
                    "r2",
                    200,
                    JSON,
                    bytes("{\"access_token\":\"JA\",\"token_type\":\"Bearer\",\"expires_in\":300,\"access_token\":\"$JWT\"}"),
                    false,
                    null,
                    REPEATED,
                ),
                refused("r1", REPEATED, ",\"error\":\"invalid_grant\",\"error\":\"\""),
                refused("w3", REPEATED, ",\"error\":\"\",\"error\":\"invalid_grant\""),
                refused("r6", REPEATED, ",\"o\":{\"a\":1,\"a\":2}"),
                refused("array", REPEATED, ",\"q\":[{\"a\":1},{\"$PLANTED\":1,\"$PLANTED\":2}]"),
                refused("deep", REPEATED, ",\"q\":[[{\"o\":{\"$PLANTED\":[],\"$PLANTED\":{}}}]]"),
                Cell(
                    "w2",
                    200,
                    JSON,
                    bytes("{\"access_token\":\"JA\",\"token_type\":\"Bearer\",\"expires_in\":300,\"${BS}u0061ccess_token\":\"$JWT\"}"),
                    false,
                    null,
                    REPEATED,
                ),
                refused("escaped-error", REPEATED, ",\"${BS}u0065rror\":\"invalid_grant\",\"error\":\"\""),
                refused("both-escaped", REPEATED, ",\"${BS}u007aq9name\":1,\"zq9n${BS}u0061me\":2"),
            )

        /** 대조군 — 서로 다른 객체의 같은 이름 · 풀어도 다른 이름 · 문자열 안의 중복은 반복이 아니다(지금도 성공). */
        val CONTROLS =
            listOf(
                ok("y4", ",\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]"),
                ok("a-in-a", ",\"a\":{\"a\":1}"),
                ok("distinct-escapes", ",\"${BS}u0061\":1,\"A\":2,\"a$BS$BS\":3,\"a$BS/\":4"),
                ok("in-a-string", ",\"s\":\"{$BS\"x$BS\":1,$BS\"x$BS\":2}\""),
            )

        /** R2 — 오류 상태(200 이 아닌 2xx 도)의 쓸 수 없는 본문은 코드를 싣지 않는다. 마지막 칸은 대조군. */
        val ERROR_STATUS =
            listOf(
                status("r5", 400, JSON, null, "{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
                status("y3", 400, JSON, null, "{\"error\":\"invalid_grant\",\"$PLANTED\":1,\"$PLANTED\":2}"),
                status("r3", 400, JSON, null, "{\"error\":\"invalid_grant\",\"error_description\":\"", NOT_UTF8, "\"}"),
                status("x1", 400, JSON, null, "{\"error\":\"invalid_grant\",\"error_description\":\"${BS}ud800\"}"),
                status("escaped-error-401", 401, JSON, null, "{\"error\":\"invalid_grant\",\"${BS}u0065rror\":\"invalid_client\"}"),
                status("r5-201", 201, JSON, null, "{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
                status("r3-201", 201, JSON, null, "{\"error\":\"invalid_grant\",\"error_description\":\"", NOT_UTF8, "\"}"),
                status("y4-400", 400, JSON, "invalid_grant", "{\"error\":\"invalid_grant\",\"p\":{\"a\":1},\"q\":[{\"a\":2},{\"a\":3}]}"),
            )

        /** R1 의 순서와 R3 — 앞의 판정이 이긴다. 미디어 타입이 application/json 이 아니면 본문이 무엇이든 그 거부다. */
        val ORDER =
            listOf(
                Cell(
                    "utf8-and-repeated",
                    200,
                    JSON,
                    bytes("{", TOKF, ",\"$PLANTED\":\"", NOT_UTF8, "\",\"$PLANTED\":1}"),
                    false,
                    null,
                    "HTTP 200 (unusable token response)",
                ),
                Cell("y1", 200, "text/plain", bytes("{", TOKF, ",\"x\":\"", NOT_UTF8, "\"}"), false, null, NOT_JSON),
                Cell("y2", 200, "text/plain", bytes("{", TOKF, ",\"o\":{\"a\":1,\"a\":2}}"), false, null, NOT_JSON),
                Cell(
                    "repeated-error-text",
                    200,
                    "text/plain",
                    bytes("{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
                    false,
                    null,
                    NOT_JSON,
                ),
                Cell(
                    "repeated-error-no-type",
                    200,
                    null,
                    bytes("{\"error\":\"invalid_grant\",\"error\":\"temporarily_unavailable\"}"),
                    false,
                    null,
                    NOT_JSON,
                ),
                Cell("d1", 200, "text/plain", bytes("{\"error\":\"invalid_grant\"}"), false, "invalid_grant", null),
                // 0x00 을 품은 본문의 error 는 세지 않는다(지금처럼 — 대조군): application/json 이면 「(unusable token response)」, 다른
                // 미디어 타입이면 본문이 무엇이든 Content-Type 의 거부다(R3 — 수정 전에는 그것도 「(unusable token response)」 였다)
                Cell("nul-and-error", 200, JSON, NUL_AND_ERROR, false, null, "HTTP 200 (unusable token response)"),
                Cell("nul-and-error-text", 200, "text/plain", NUL_AND_ERROR, false, null, NOT_JSON),
            )

        /** UTF-8 BOM(EF BB BF) — 숫자로 짓는다. */
        val BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

        /** 이 레인이 JSON 이 아닌 200 application/json 본문에 내는 메시지 — 첫 칸(대조군)이 지금도 그렇다는 것을 잰다. */
        const val NOT_JSON_BODY = "Admin token request failed: HTTP 200 (unusable token response)"

        val BOM_ERROR = bytes(BOM, "{\"error\":\"invalid_grant\"}")

        /**
         * 묶음 s N1–N4 — 맨 앞 세 바이트가 UTF-8 BOM 인 본문은 쓸 수 없다(순서: UTF-8 아님 → 맨 앞 BOM → 짝 없는 서로게이트 → 이름 반복).
         * 200 · application/json 은 JSON 이 아닌 본문과 같은 거부이고 admin 요청은 0(N2 — 그 뒤가 이름을 두 번 쓰거나 error 를 실어도), 그
         * 밖의 상태는 코드가 없고(N3), 다른 미디어 타입의 200 은 Content-Type 의 거부다(N4). 맨 앞이 아닌 BOM 은 세지 않는다(대조군). 수정
         * 전(main 1b6ac8b8)에는 Jackson 의 바이트 자동 판별이 BOM 을 떼어 L1 이 admin 요청을 보냈고 L3 이 invalid_grant 를 실었다.
         */
        val LEADING_BOM =
            listOf(
                Cell("not-json (control)", 200, JSON, bytes("not json"), false, null, NOT_JSON_BODY),
                Cell("L1 leading_bom usable body", 200, JSON, bytes(BOM, "{", TOKF, "}"), false, null, NOT_JSON_BODY),
                Cell(
                    "L2 leading_bom repeated name",
                    200,
                    JSON,
                    bytes(BOM, "{", TOKF, ",\"$PLANTED\":\"$PLANTED_VALUE\",\"$PLANTED\":1}"),
                    false,
                    null,
                    NOT_JSON_BODY,
                ),
                Cell("L2e leading_bom error", 200, JSON, BOM_ERROR, false, null, NOT_JSON_BODY),
                status("L3 leading_bom 400", 400, JSON, null, BOM_ERROR),
                status("L3b leading_bom 201", 201, JSON, null, BOM_ERROR),
                Cell("L4 leading_bom text/plain", 200, "text/plain", BOM_ERROR, false, null, NOT_JSON),
                Cell("L4b leading_bom no Content-Type", 200, null, BOM_ERROR, false, null, NOT_JSON),
                Cell(
                    "L5 leading_bom then not UTF-8",
                    200,
                    JSON,
                    bytes(BOM, "{", TOKF, ",\"x\":\"", NOT_UTF8, "\"}"),
                    false,
                    null,
                    NOT_JSON_BODY,
                ),
                ok("leading_bom inside a string (control)", ",\"x\":\"", BOM, "\""),
            )

        /** 묶음 s 계약 E1 의 메시지 끝 — 계약이 고정한 문장이다. */
        const val ID_TOKEN_CAP = "token response id_token exceeds 256000 bytes"

        /** JWT 모양(헤더 · 페이로드는 해석되는 base64url JSON, 서명은 base64url)의 정확히 [length] 글자. */
        fun jwtOfLength(length: Int): String {
            val b64 = Base64.getUrlEncoder().withoutPadding()
            val header = b64.encodeToString(bytes("{\"alg\":\"RS256\",\"kid\":\"k1\"}"))
            val payload = b64.encodeToString(bytes("{\"sub\":\"u\",\"pad\":\"" + "x".repeat(length * 3 / 4 - 200) + "\"}"))
            val jwt = header + "." + payload + "." + "A".repeat(length - header.length - payload.length - 2)
            check(jwt.length == length) { "fixture ${jwt.length}" }
            return jwt
        }

        val OVER_CAP = jwtOfLength(256_001)
        val E_ACUTE = 0xE9.toChar().toString() // UTF-8 두 바이트

        /**
         * 묶음 s 계약 E1(등록부 exchange-id-token-preparsed) — 쓸 수 있는 200 토큰 응답의 id_token 이 JSON 문자열이고 그 UTF-8 바이트가 받는
         * 토큰의 길이 상한(256,000 — 검증기의 `>`)을 넘으면 코드 없는 인증 오류 「… [ID_TOKEN_CAP]」 이고 admin 요청은 0 이다. 순서: 쓸 수
         * 없는 본문 · 쓸 수 있는 error(400 처럼) · Content-Type → E1 → 토큰 판정(access_token 이 없어도 E1). 없거나 null 이거나 문자열이
         * 아닌 id_token 은 이 규칙이 아니다(대조군). Java 의 같은 칸.
         */
        val ID_TOKEN_CAP_CELLS =
            listOf(
                refused("X1 id_token_cap JWT-shaped 256,001 bytes", ID_TOKEN_CAP, ",\"id_token\":\"$OVER_CAP\""),
                refused(
                    "X1u id_token_cap 128,001 x U+00E9 = 256,002 UTF-8 bytes",
                    ID_TOKEN_CAP,
                    ",\"id_token\":\"${E_ACUTE.repeat(128_001)}\"",
                ),
                refused(
                    "X2 id_token_cap first segment not base64url",
                    ID_TOKEN_CAP,
                    ",\"id_token\":\"!${"a".repeat(256_000 - 4)}.b.c\"",
                ),
                Cell(
                    "X1 id_token_cap without an access_token",
                    200,
                    JSON,
                    bytes("{\"id_token\":\"$OVER_CAP\"}"),
                    false,
                    null,
                    ID_TOKEN_CAP,
                ),
                ok("X4 id_token_cap exactly 256,000 bytes", ",\"id_token\":\"${jwtOfLength(256_000)}\""),
                ok("X4u id_token_cap 128,000 x U+00E9 = 256,000 UTF-8 bytes", ",\"id_token\":\"${E_ACUTE.repeat(128_000)}\""),
                Cell(
                    "X5 id_token_cap usable error beside an over-cap id_token",
                    200,
                    JSON,
                    bytes("{\"error\":\"invalid_grant\",\"id_token\":\"$OVER_CAP\"}"),
                    false,
                    "invalid_grant",
                    "HTTP 200",
                ),
                Cell(
                    "id_token_cap after the Content-Type (text/plain)",
                    200,
                    "text/plain",
                    bytes("{", TOKF, ",\"id_token\":\"$OVER_CAP\"}"),
                    false,
                    null,
                    NOT_JSON,
                ),
                refused("id_token_cap after a repeated name", REPEATED, ",\"id_token\":\"$OVER_CAP\",\"x\":1,\"x\":2"),
                Cell(
                    "id_token_cap after a leading BOM",
                    200,
                    JSON,
                    bytes(BOM, "{", TOKF, ",\"id_token\":\"$OVER_CAP\"}"),
                    false,
                    null,
                    NOT_JSON_BODY,
                ),
                ok("id_token_cap null (control)", ",\"id_token\":null"),
                Cell(
                    "id_token_cap an array holding an over-cap string (control)",
                    200,
                    JSON,
                    bytes("{", TOKF, ",\"id_token\":[\"$OVER_CAP\"]}"),
                    false,
                    null,
                    NOT_JSON_BODY,
                ),
            )

        const val ERROR_BODY = "{\"error\":\"invalid_grant\"}"

        /** 오류 상태의 메시지 — 코드가 없어도 바뀌지 않는다. */
        fun failedWith(status: Int): String = "Admin token request failed: HTTP $status"

        fun utf16(
            id: String,
            status: Int,
            type: String?,
            text: String,
            charset: Charset,
            suffix: String,
        ): Cell = Cell(id, status, type, text.toByteArray(charset), false, null, suffix)

        /**
         * BOM 없는 UTF-16(LE · BE) — ASCII 글자마다 곁에 0x00 이 오고, 그 바이트는 모두 UTF-8 로 유효하다(UTF-8 판정을 지난다). 토큰 응답은
         * UTF-8 글로 읽고 인코딩을 짐작하지 않는다: U+0000 을 품은 본문은 JSON 이 아니다 — 오류 상태는 코드가 없고(상태의 메시지는
         * 그대로), 200 application/json 은 JSON 이 아닌 본문의 거부, 다른 미디어 타입의 200 은 Content-Type 의 거부다. 첫 칸은 대조군(같은
         * 오류의 UTF-8). 수정 전(main 1b6ac8b8)에는 Jackson 의 바이트 자동 판별(`ByteSourceJsonBootstrapper`)이 0x00 의 무늬로 UTF-16 을
         * 짐작해 400 · 201 이 invalid_grant 를 코드로 실었다. 200 은 0x00 판정이 이미 거부했다. Java 의 같은 칸.
         */
        val UTF16 =
            listOf(
                Cell(
                    "utf16 control: the same error in UTF-8 at 400",
                    400,
                    JSON,
                    bytes(ERROR_BODY),
                    false,
                    "invalid_grant",
                    failedWith(400),
                ),
                utf16("utf16le 400", 400, JSON, ERROR_BODY, Charsets.UTF_16LE, failedWith(400)),
                utf16("utf16be 400", 400, JSON, ERROR_BODY, Charsets.UTF_16BE, failedWith(400)),
                utf16("utf16le 201", 201, JSON, ERROR_BODY, Charsets.UTF_16LE, failedWith(201)),
                utf16("utf16be 201", 201, JSON, ERROR_BODY, Charsets.UTF_16BE, failedWith(201)),
                Cell("utf16 U+0000 after the object at 400", 400, JSON, bytes(ERROR_BODY, byteArrayOf(0)), false, null, failedWith(400)),
                Cell(
                    "utf16 U+0000 inside a later string at 400",
                    400,
                    JSON,
                    bytes("{\"error\":\"invalid_grant\",\"error_description\":\"a", byteArrayOf(0), "b\"}"),
                    false,
                    null,
                    failedWith(400),
                ),
                utf16("utf16le 200 error", 200, JSON, ERROR_BODY, Charsets.UTF_16LE, NOT_JSON_BODY),
                utf16("utf16be 200 error", 200, JSON, ERROR_BODY, Charsets.UTF_16BE, NOT_JSON_BODY),
                utf16("utf16le 200 usable token", 200, JSON, "{$TOKF}", Charsets.UTF_16LE, NOT_JSON_BODY),
                utf16("utf16be 200 usable token", 200, JSON, "{$TOKF}", Charsets.UTF_16BE, NOT_JSON_BODY),
                utf16("utf16le 200 text/plain error", 200, "text/plain", ERROR_BODY, Charsets.UTF_16LE, NOT_JSON),
            )

        /** 0x00 바이트 하나 — 숫자로 짓는다. */
        val NUL = byteArrayOf(0)

        /** JSON 의 역슬래시-u 이스케이프 — 역슬래시는 글자 번호(92)로 짓는다. */
        fun jsonEscape(hex4: String): String = Char(92).toString() + "u" + hex4

        /**
         * 계약의 순서(UTF-8 아님 → 맨 앞 BOM → 0x00 → 짝 없는 서로게이트 → 이름 반복) — 짝 없는 서로게이트의 이스케이프와 함께 0x00(본문
         * 안의 두 순서) · 맨 앞 BOM 을 실은 200 application/json 은 JSON 이 아닌 본문의 거부다(코드 없음 · admin 요청 0). 공개 메시지는 그
         * 판정들이 같아(「(unusable token response)」) 순서는 가드의 판정([judgedTokenBody])에서 본다. Java 의 같은 칸.
         */
        val NUL_ORDER =
            listOf(
                refused("nul before an unpaired surrogate", NOT_JSON_BODY, ",", NUL, "\"x\":\"" + jsonEscape("dc00") + "\""),
                refused("nul after an unpaired surrogate", NOT_JSON_BODY, ",\"x\":\"" + jsonEscape("dc00") + "\",", NUL, "\"y\":1"),
                Cell(
                    "nul family order: leading BOM with an unpaired surrogate",
                    200,
                    JSON,
                    bytes(BOM, "{", TOKF, ",\"x\":\"" + jsonEscape("dc00") + "\"}"),
                    false,
                    null,
                    NOT_JSON_BODY,
                ),
            )

        /**
         * 묶음 t N(등록부 body-nul-tests-unpinned) — 0x00 바이트를 품은 본문은 JSON 이 아니다: 값 뒤의 0x00 · 문자열 안의 날것 0x00 · BOM 없는
         * UTF-16LE · UTF-16BE. 200 application/json 은 JSON 이 아닌 본문의 거부(코드 없음 · admin 요청 0), 400 은 코드가 없다(상태의 메시지는
         * 그대로). 수정 전(main f8b514c6)에도 이렇다 — 고정이다. Java 의 같은 칸.
         */
        val NUL_BYTE =
            listOf(
                Cell("nul_byte after the value 200", 200, JSON, bytes("{", TOKF, "}", NUL), false, null, NOT_JSON_BODY),
                status("nul_byte after the value 400", 400, JSON, null, ERROR_BODY, NUL).copyWith(failedWith(400)),
                refused("nul_byte inside a string value 200", NOT_JSON_BODY, ",\"x\":\"a", NUL, "b\""),
                status(
                    "nul_byte inside a string value 400",
                    400,
                    JSON,
                    null,
                    "{\"error\":\"invalid_grant\",\"error_description\":\"a",
                    NUL,
                    "b\"}",
                ).copyWith(failedWith(400)),
                utf16("nul_byte utf16le 200", 200, JSON, "{$TOKF}", Charsets.UTF_16LE, NOT_JSON_BODY),
                utf16("nul_byte utf16be 200", 200, JSON, "{$TOKF}", Charsets.UTF_16BE, NOT_JSON_BODY),
                utf16("nul_byte utf16le 400", 400, JSON, ERROR_BODY, Charsets.UTF_16LE, failedWith(400)),
                utf16("nul_byte utf16be 400", 400, JSON, ERROR_BODY, Charsets.UTF_16BE, failedWith(400)),
                status(
                    "nul_byte escaped inside a string value 400 (control)",
                    400,
                    JSON,
                    "invalid_grant",
                    "{\"error\":\"invalid_grant\",\"error_description\":\"a" + jsonEscape("0000") + "b\"}",
                ).copyWith(failedWith(400)),
            )

        /** 같은 칸의 메시지 끝만 바꾼 것. */
        private fun Cell.copyWith(suffix: String): Cell = Cell(id, status, type, body, ok, code, suffix)

        private const val TEXT = "text/plain"

        /** Content-Type 머리 줄 여럿 — [RawIdp] 가 한 줄씩 쓴다. */
        fun lines(vararg values: String): String = values.joinToString("\n")

        /** 쓸 수 있는 토큰 본문을 [type] 으로 실은 200 — 거부(코드 없음 · admin 요청 0)를 기대한다. */
        fun typed(
            id: String,
            type: String,
            suffix: String,
            vararg tail: Any,
        ): Cell = Cell(id, 200, type, bytes("{", TOKF, bytes(*tail), "}"), false, null, suffix)

        /** 쓸 수 있는 토큰 본문을 [type] 으로 실은 200 — admin 요청 하나로 성공한다. */
        fun typedOk(
            id: String,
            type: String,
        ): Cell = Cell(id, 200, type, bytes("{", TOKF, "}"), true, null, null)

        /**
         * 묶음 t 계약 C1(등록부 content-type-duplicate-divergent) — 판정이 보는 값은 RFC 9110 §5.3 이 합친 Content-Type 이다(받은 순서의 모든
         * 줄을 이은 것). 그 값에 쉼표가 하나라도 있으면(따옴표 안이어도) 200 은 application/json 이 아니다 — [NOT_JSON], 코드 없음, admin 요청
         * 0. 쓸 수 있는 본문의 error 는 여전히 어느 Content-Type 에서든 센다. 수정 전(main f8b514c6) 실측: D7 · D8 · D9 는 그 토큰으로 admin
         * 요청을 보냈고, D6 은 「Admin request failed」(KeycloakTransportException — RESTEasy 가 그 값을 미디어 타입으로 해석하지 못했다)였다.
         * Java 의 같은 칸.
         */
        val DUPLICATE_CONTENT_TYPE =
            listOf(
                typed("D1 duplicate_content_type json + json", lines(JSON, JSON), NOT_JSON),
                typed("D2 duplicate_content_type json + text/plain", lines(JSON, TEXT), NOT_JSON),
                typed("D3 duplicate_content_type text/plain + json", lines(TEXT, JSON), NOT_JSON),
                typed("D4 duplicate_content_type json + json;charset", lines(JSON, "$JSON; charset=utf-8"), NOT_JSON),
                typed("D6 duplicate_content_type one line json, text/plain", "$JSON, $TEXT", NOT_JSON),
                typed("D7 duplicate_content_type json;charset + text/plain", lines("$JSON; charset=utf-8", TEXT), NOT_JSON),
                typed("D8 duplicate_content_type one line json;charset, text/plain", "$JSON; charset=utf-8, $TEXT", NOT_JSON),
                typed("D9 duplicate_content_type one line json; x=\"a,b\"", "$JSON; x=\"a,b\"", NOT_JSON),
                typed(
                    "D2c duplicate_content_type names differ in case: json + text/plain",
                    lines("Content-Type: $JSON", "content-type: $TEXT"),
                    NOT_JSON,
                ),
                typed(
                    "D3c duplicate_content_type names differ in case: text/plain + json",
                    lines("content-type: $TEXT", "Content-Type: $JSON"),
                    NOT_JSON,
                ),
                typed("D1u duplicate_content_type json + json, body not UTF-8", lines(JSON, JSON), NOT_JSON, ",\"x\":\"", NOT_UTF8, "\""),
                status("D2e duplicate_content_type json + text/plain 200 error", 200, lines(JSON, TEXT), "invalid_grant", ERROR_BODY)
                    .copyWith(failedWith(200)),
                status("D3e duplicate_content_type text/plain + json 400 error", 400, lines(TEXT, JSON), "invalid_grant", ERROR_BODY)
                    .copyWith(failedWith(400)),
                typedOk("duplicate_content_type control: application/json", JSON),
                typedOk("duplicate_content_type control: application/json; charset=utf-8", "$JSON; charset=utf-8"),
                typedOk("duplicate_content_type control: Application/JSON", "Application/JSON"),
                typedOk("duplicate_content_type control: SP application/json SP", " $JSON "),
            )

        /**
         * RESTEasy 가 미디어 타입으로 해석하지 못하는 Content-Type(JVM admin — 묶음 t) — 판정이 RESTEasy 보다 먼저다: application/json 이 아닌
         * 값은 D3 과 같은 거부(인증 오류 · 코드 없음 · admin 요청 0)이고, application/json 인 값은 그 토큰을 쓴다(auth 레인과 같은 판정).
         */
        val UNPARSED_MEDIA_TYPE =
            listOf(
                typed("duplicate_content_type unparsed: /", "/", NOT_JSON),
                typed("duplicate_content_type unparsed: text/plain;;", "$TEXT;;", NOT_JSON),
                typedOk("duplicate_content_type unparsed: application/json; x=\"a", "$JSON; x=\"a"),
                typedOk("duplicate_content_type unparsed: application/json;;", "$JSON;;"),
                typedOk("duplicate_content_type unparsed: application/json; =x", "$JSON; =x"),
            )

        /** 요청 머리를 끝까지 읽고 Content-Length 만큼 본문을 버린다 — 요청 줄의 경로(질의 앞)를 돌려준다. */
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
                if (line.regionMatches(0, "Content-Length:", 0, 15, ignoreCase = true)) input.readNBytes(line.substring(15).trim().toInt())
            }
            return lines[0].split(" ")[1].substringBefore('?')
        }
    }

    /**
     * 머리 줄을 받은 그대로 쓰는 IdP · admin — [HttpServer] 는 머리 이름을 고쳐 쓴다(「Content-type」 — 대소문자만 다른 두 이름을 지을 수
     * 없다). 토큰 응답의 `type` 줄마다 한 머리 줄이다: `:` 가 있으면 그 줄 그대로, 없으면 `Content-Type: ` 뒤의 값이다. 요청마다 연결
     * 하나(`Connection: close`).
     */
    private inner class RawIdp : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

        init {
            Thread(::serve, "raw-idp").apply { isDaemon = true }.start()
        }

        val port: Int get() = socket.localPort

        private fun serve() {
            while (!socket.isClosed) {
                try {
                    socket.accept().use { s ->
                        val path = readRequest(s.getInputStream())
                        var status = 404
                        var type: String? = JSON
                        var body = """{"error":"not found"}""".toByteArray()
                        if (path == TOKEN_PATH) {
                            val r = reply
                            status = r.status
                            type = r.type
                            body = r.body
                        } else if (path.startsWith("/admin/realms/r/users")) {
                            adminHits.incrementAndGet()
                            status = 200
                            body = "[]".toByteArray()
                        }
                        val head = StringBuilder("HTTP/1.1 $status R\r\n")
                        type?.split("\n")?.forEach { line -> head.append(if (':' in line) line else "Content-Type: $line").append("\r\n") }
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
    }
}
