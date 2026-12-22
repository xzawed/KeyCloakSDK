package io.github.xzawed.keycloak.admin

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.xzawed.keycloak.KeycloakAdminException
import io.github.xzawed.keycloak.KeycloakConfig
import io.github.xzawed.keycloak.KeycloakException
import io.github.xzawed.keycloak.KeycloakTransportException
import io.github.xzawed.keycloak.NotUtf8JsonBody
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.client.ResponseProcessingException
import kotlinx.coroutines.runBlocking
import org.keycloak.representations.idm.GroupRepresentation
import org.keycloak.representations.idm.UserRepresentation
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.Charset
import java.time.Duration
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.zip.GZIPOutputStream
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * An admin facade 2xx JSON body is read as UTF-8 JSON text whatever `charset` its Content-Type names, and never by guessing an
 * encoding from the bytes (registry `ruby-admin-rest-charset` — python's `test_admin_rest_charset.py` is the reference, this is
 * the kotlin twin of Java `AdminRestCharsetTest`). RFC 8259 §8.1: JSON between systems is UTF-8; §11: `application/json` has no
 * charset parameter, adding one has no effect.
 *
 * A body that is not UTF-8 JSON text — a leading EF BB BF, a 0x00 byte anywhere, bytes that are not well-formed UTF-8 anywhere
 * (in a member the target type does not bind too) — gets exactly what the lane gives a 2xx `not json` body:
 * [KeycloakTransportException] [NOT_JSON_MESSAGE], no part of the body in any message of its cause chain. `raw()` keeps its
 * behaviour, and so does the body of an error status.
 *
 * Measured on main 91e6f67a (this class, before the fix): 15 of 27 refused cells were used, the same five on each surface —
 * RESTEasy's Jackson provider sniffed UTF-16 from the 0x00 pattern (n2 · n4 · n7 · utf-16be) and skipped a leading BOM (n5) —
 * and gzip of UTF-16LE was used on all three; the facade read the UTF-16LE `[]` that `raw()` reads. Already refused there, and
 * pinned here: bad UTF-8 in a bound or an unbound member and every ill-formed vector below — jackson-core 2.23.0 validates
 * UTF-8 in the strings it skips as well — and a 0x00 inside a string (an unescaped control character).
 *
 * Batch v: the body is used only under media type `application/json` and only when it is not empty — else exactly the error of
 * the `not json` control on the same surface. Measured on main f43ec4f5 (this class, before the fix): 15 cells wrong, five on
 * each surface — `application/problem+json` was used (RESTEasy's Jackson provider takes `+json`), `application/json,
 * text/plain` escaped as a raw `IllegalArgumentException` (RESTEasy cannot parse it), a 0-byte and a whitespace-only body gave
 * a raw `NullPointerException` (「adminCall(...) must not be null」), and `application/json ;charset=utf-8` was refused. Already
 * the control's error there: `text/plain` (with a charset too), no Content-Type and `application/jsonx` (no reader).
 * `APPLICATION/JSON` was already used.
 */
class AdminRestCharsetTest {
    /** A facade read: the JSON text around the one string value it returns, the call, and how its result renders. */
    private class Surface(
        val name: String,
        val open: String,
        val close: String,
        val id: String,
        val call: suspend (AdminClient) -> String,
    ) {
        fun text(
            value: String,
            charset: Charset = Charsets.UTF_8,
        ): ByteArray = (open + value + close).toByteArray(charset)

        /** The text with value `alice` and one more member `x` the representation does not bind, holding [raw]. */
        fun unbound(raw: ByteArray): ByteArray = concat(utf8(open + "alice\",\"x\":\""), raw, utf8(close))

        fun expected(value: String): String = "$id=$value"
    }

    /** A facade list read — its name, the simple name of the representation its elements are, and the call. */
    private class ListRead(
        val name: String,
        val type: String,
        val call: suspend (AdminClient) -> List<Any?>,
    )

    /** A cell: the Content-Type (null: none) and the body bytes for a surface. */
    private class Cell(
        val id: String,
        val type: String?,
        val body: (Surface) -> ByteArray,
    )

    /** What every admin GET answers — [status], this Content-Type (null: none), this Content-Encoding (null: none), these bytes. */
    private class Reply(
        val type: String?,
        val encoding: String?,
        val body: ByteArray,
    )

    /** An error status on a facade read, and the lane's error for it. */
    private class ErrorStatus(
        val surface: Surface,
        val status: Int,
        val type: KClass<out KeycloakAdminException>,
    )

    /** An error body that is not UTF-8 JSON text, and the text the lane reads from it (UTF-8 decoding, as on main). */
    private class ErrorBody(
        val id: String,
        val body: ByteArray,
        val read: String,
    )

    private lateinit var server: HttpServer
    private val handlers = Executors.newCachedThreadPool()

    @Volatile private var reply: Reply = Reply(JSON, null, utf8("[]"))

    /** The status every admin GET answers — 200 unless an error-status cell sets it. */
    @Volatile private var status: Int = 200

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = handlers
        server.createContext("/") { handle(it) }
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        handlers.shutdownNow()
    }

    private fun handle(ex: HttpExchange) {
        ex.requestBody.readAllBytes()
        val path = ex.requestURI.path
        when {
            ex.requestMethod == "POST" && path == TOKEN_PATH -> send(ex, 200, JSON, null, TOKEN)
            path.startsWith("/admin/") -> reply.let { send(ex, status, it.type, it.encoding, it.body) }
            else -> send(ex, 404, JSON, null, utf8("{\"error\":\"not found\"}"))
        }
    }

    /** [type] null sends no Content-Type; an empty body is sent as Content-Length: 0 (the server's -1 — 0 would be chunked). */
    private fun send(
        ex: HttpExchange,
        status: Int,
        type: String?,
        encoding: String?,
        body: ByteArray,
    ) {
        type?.let { ex.responseHeaders.add("Content-Type", it) }
        encoding?.let { ex.responseHeaders.add("Content-Encoding", it) }
        ex.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    private fun admin(): AdminClient =
        AdminClient(
            KeycloakConfig(
                serverUrl = "http://127.0.0.1:${server.address.port}",
                realm = "r",
                clientId = "app",
                clientSecret = "s3cret".toCharArray(),
                connectTimeout = Duration.ofSeconds(5),
                readTimeout = Duration.ofSeconds(5),
            ),
        )

    /**
     * One facade call against [r] — its rendered value, or the exception it threw. A foreign exception (not a [KeycloakException] —
     * main's raw `NullPointerException` for an empty body) is returned too, so the cell's verdict names it.
     */
    private suspend fun attempt(
        s: Surface,
        r: Reply,
    ): Any {
        reply = r
        return try {
            admin().use { s.call(it) }
        } catch (e: Exception) {
            e
        }
    }

    private fun record(
        table: MutableList<String>,
        wrong: MutableList<String>,
        cell: String,
        bad: String?,
    ) {
        table += cell + (bad?.let { " WRONG — $it" } ?: " ok")
        if (bad != null) wrong += "$cell: $bad"
    }

    private fun report(
        what: String,
        table: List<String>,
        wrong: List<String>,
    ) {
        println("[AdminRestCharsetTest $what]\n  " + table.joinToString("\n  "))
        assertTrue(wrong.isEmpty(), "${wrong.size} cells wrong:\n" + wrong.joinToString("\n"))
    }

    @Test
    fun adminRestCharset_usedCells_returnTheValue_whateverTheCharset(): Unit =
        runBlocking {
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            for (s in SURFACES) {
                for (c in USED_CELLS) {
                    record(table, wrong, "${s.name} · ${c.id}", used(attempt(s, Reply(c.type, null, c.body(s))), s.expected(E_ACUTE)))
                }
            }
            report("used", table, wrong)
        }

    @Test
    fun adminRestCharset_refusedCells_areTheNotJsonError_onEverySurface(): Unit =
        runBlocking {
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            for (s in SURFACES) {
                for (c in REFUSED_CELLS) {
                    record(table, wrong, "${s.name} · ${c.id}", refused(attempt(s, Reply(c.type, null, c.body(s)))))
                }
            }
            report("refused", table, wrong)
        }

    /**
     * Batch v — a facade read uses a 2xx body only under media type `application/json` (the token-response judge
     * `isJsonMediaType`: all Content-Type lines joined, a comma anywhere is not, the text before the first `;` trimmed of SP and
     * HTAB, ASCII case ignored; no Content-Type is not) and only when it is JSON text — an empty or whitespace-only body is not.
     * Each refusal is exactly the `not json` control's error on the same surface.
     */
    @Test
    fun adminRestCharset_otherMediaTypesAndEmptyBodies_failLikeNotJson_onEverySurface(): Unit =
        runBlocking {
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            for (s in SURFACES) {
                val control = attempt(s, Reply(NOT_JSON_CONTROL.type, null, NOT_JSON_CONTROL.body(s)))
                val controlBad = if (control is Throwable) quotesTheBody(control) else "the not json control must fail — used: $control"
                record(table, wrong, "${s.name} · ${NOT_JSON_CONTROL.id}", controlBad)
                for (c in MEDIA_REFUSED_CELLS + EMPTY_CELLS + JSON_NULL) {
                    record(table, wrong, "${s.name} · ${c.id}", likeTheControl(control, attempt(s, Reply(c.type, null, c.body(s)))))
                }
                for (c in NO_CONTENT_CELLS) {
                    status = 204
                    val got = attempt(s, Reply(c.type, null, c.body(s)))
                    status = 200
                    record(table, wrong, "${s.name} · ${c.id}", likeTheControl(control, got))
                }
            }
            report("media type · empty body", table, wrong)
        }

    /**
     * Registry `admin-list-element-shape-divergent` — a list read uses its top-level array only when every element is a JSON object
     * (not null, not an array). An element of any other shape is exactly the `not json` control's error on the same read; `[]`,
     * `[{}]` and an object holding only a member the type does not bind are used. Measured on main 66ff862a (this test, before
     * the fix) — see the commit that adds it.
     */
    @Test
    fun adminRestCharset_listReadElements_mustBeObjects_onEveryListRead(): Unit =
        runBlocking {
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            for (r in LIST_READS) {
                val control = attemptList(r, utf8("not json"))
                val controlBad = if (control is Throwable) quotesTheBody(control) else "the not json control must fail — used: $control"
                record(table, wrong, "${r.name} · not json control", controlBad)
                for ((cell, body) in ELEMENT_REFUSED) {
                    record(table, wrong, "${r.name} · $cell", likeTheControl(control, attemptList(r, utf8(body))))
                }
                for ((cell, body, rendering) in ELEMENT_USED) {
                    record(table, wrong, "${r.name} · $cell", used(attemptList(r, utf8(body)), rendering.replace("T", r.type)))
                }
            }
            report("list element shape", table, wrong)
        }

    /** One facade list read against [body] (200 `application/json`) — its elements' class names, or what it threw. */
    private suspend fun attemptList(
        r: ListRead,
        body: ByteArray,
    ): Any {
        reply = Reply(JSON, null, body)
        return try {
            admin().use { a -> r.call(a).map { e -> e?.javaClass?.simpleName ?: "null" }.toString() }
        } catch (e: Exception) {
            e
        }
    }

    /** Batch v — `application/json` in any ASCII case, OWS before the `;` included, is used. */
    @Test
    fun adminRestCharset_applicationJsonInAnyCase_isUsed_onEverySurface(): Unit =
        runBlocking {
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            for (s in SURFACES) {
                for (c in MEDIA_USED_CELLS) {
                    record(table, wrong, "${s.name} · ${c.id}", used(attempt(s, Reply(c.type, null, c.body(s))), s.expected(MARKER)))
                }
            }
            report("media type used", table, wrong)
        }

    /**
     * Batch v — `raw()` keeps its behaviour under another media type too. Measured on main f43ec4f5 (a probe on this harness):
     * `text/plain` + JSON through `raw()` throws [ResponseProcessingException] around a [ProcessingException] 「RESTEASY003145:
     * Unable to find a MessageBodyReader of content-type text/plain …」 — RESTEasy has no reader for it. The facade on the same
     * client fails like its `not json` control.
     */
    @Test
    fun adminRestCharset_rawIsLeftAlone_underAnotherMediaType(): Unit =
        runBlocking {
            val wrong = mutableListOf<String>()
            admin().use { admin ->
                val rawUsers = admin.raw().realm("r").users()
                reply = Reply(JSON, null, utf8("not json"))
                val control = facadeSearch(admin)
                reply = Reply("text/plain", null, SURFACES.first().text(MARKER))
                rawAsOnMain(rawUsers)?.let { wrong += "raw(): $it" }
                likeTheControl(control, facadeSearch(admin))?.let { wrong += "facade: $it" }
                rawAsOnMain(rawUsers)?.let { wrong += "raw() after the facade call: $it" }
            }
            assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
        }

    private suspend fun facadeSearch(admin: AdminClient): Any =
        try {
            admin.users().search("alice", 0, 10)
        } catch (e: Exception) {
            e
        }

    /** `raw()` users.search under `text/plain` — RESTEasy's no-reader failure, as on main; null when so. */
    private fun rawAsOnMain(rawUsers: org.keycloak.admin.client.resource.UsersResource): String? {
        val e =
            try {
                return "must fail as on main (no reader for text/plain) — read ${rawUsers.search("alice", 0, 10)}"
            } catch (failed: RuntimeException) {
                failed
            }
        if (e::class != ResponseProcessingException::class) return "must be ResponseProcessingException as on main — $e"
        val cause = e.cause
        if (cause == null || cause::class != ProcessingException::class || cause.message?.startsWith(NO_TEXT_PLAIN_READER) != true) {
            return "the cause must be RESTEasy's 「$NO_TEXT_PLAIN_READER …」 as on main — $cause"
        }
        return null
    }

    /**
     * The rule is the 2xx body's — an error status keeps the lane's error for it, its body read as it is on main, not judged as
     * UTF-8 JSON text (review of #1315: with the 2xx condition dropped every other cell here still passed). Measured on main
     * 91e6f67a (a probe on this harness): users.get 404 → KeycloakAdminException.NotFound, users.search 400 · 500 →
     * KeycloakAdminException.Other, message 「Keycloak admin error (HTTP n)」, keycloakError the body decoded as UTF-8 — the
     * UTF-16LE text keeps a 0x00 after each character, C3 28 reads as U+FFFD then 「(」. None is the transport (not json) error.
     */
    @Test
    fun adminRestCharset_errorStatusBodies_areOutsideTheUtf8Rule(): Unit =
        runBlocking {
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            val statuses =
                listOf(
                    ErrorStatus(SURFACES[1], 404, KeycloakAdminException.NotFound::class),
                    ErrorStatus(SURFACES[0], 400, KeycloakAdminException.Other::class),
                    ErrorStatus(SURFACES[0], 500, KeycloakAdminException.Other::class),
                )
            val bodies =
                listOf(
                    ErrorBody("UTF-16LE $ERROR_TEXT", ERROR_TEXT.toByteArray(Charsets.UTF_16LE), eachThenNul(ERROR_TEXT)),
                    ErrorBody("C3 28 in the error value", concat(utf8("{\"error\":\""), BAD, utf8("\"}")), "{\"error\":\"$REPLACEMENT(\"}"),
                )
            for (e in statuses) {
                for (b in bodies) {
                    status = e.status
                    val got = attempt(e.surface, Reply(JSON, null, b.body))
                    record(table, wrong, "${e.surface.name} · ${e.status} · ${b.id}", errorStatus(got, e, b.read))
                }
            }
            report("error status", table, wrong)
        }

    /** The verdict for an error status: the lane's error for it, with the body read as on main — null when right. */
    private fun errorStatus(
        got: Any,
        e: ErrorStatus,
        read: String,
    ): String? {
        val type = e.type.simpleName
        if (got !is KeycloakAdminException || got::class != e.type) return "must be KeycloakAdminException.$type — got $got"
        if (got.status != e.status) return "status must be ${e.status} — ${got.status}"
        val message = "Keycloak admin error (HTTP ${e.status})"
        if (got.message != message) return "message must be 「$message」 — ${got.message}"
        if (got.keycloakError != read) {
            return "keycloakError must be the body read as text, as on main (${visible(read)}) — ${visible(got.keycloakError)}"
        }
        return null
    }

    /**
     * The judgement reads the bytes Jackson reads — after the content-coding is undone (`resteasy.allowGzip` →
     * GZIPDecodingInterceptor). A gzip stream carries 0x00 bytes of its own, so a judgement of the bytes on the wire would refuse
     * the UTF-8 cell.
     */
    @Test
    fun adminRestCharset_judgesTheDecodedBytes_underGzip(): Unit =
        runBlocking {
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            System.setProperty("resteasy.allowGzip", "true")
            try {
                for (s in SURFACES) {
                    val plain = attempt(s, Reply(JSON, "gzip", gzip(s.text(E_ACUTE))))
                    record(table, wrong, "${s.name} · gzip of UTF-8", used(plain, s.expected(E_ACUTE)))
                    val utf16 = attempt(s, Reply(JSON, "gzip", gzip(s.text(E_ACUTE, Charsets.UTF_16LE))))
                    record(table, wrong, "${s.name} · gzip of UTF-16LE", refused(utf16))
                }
            } finally {
                System.clearProperty("resteasy.allowGzip")
            }
            report("gzip", table, wrong)
        }

    @Test
    fun adminRestCharset_judgesEveryByte_ofAMemberTheTypeDoesNotBind(): Unit =
        runBlocking {
            val list = SURFACES.first()
            val table = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            for ((name, vector) in WELL_FORMED) {
                val got = attempt(list, Reply(JSON, null, list.unbound(vector)))
                record(table, wrong, "well-formed $name", used(got, list.expected("alice")))
            }
            for ((name, vector) in ILL_FORMED) {
                record(table, wrong, "ill-formed $name", refused(attempt(list, Reply(JSON, null, list.unbound(vector)))))
            }
            // the body ends inside a sequence — the sequence is owed past the end
            val cut = concat(utf8(list.open + "alice\",\"x\":\""), bytes(0xC3))
            record(table, wrong, "truncated C3 at the end of the body", refused(attempt(list, Reply(JSON, null, cut))))
            report("unbound member", table, wrong)
        }

    /**
     * `raw()` keeps its behaviour — the same UTF-16LE `[]` it reads as an empty list is refused through the facade, on the same
     * client (one RESTEasy client serves both).
     */
    @Test
    fun adminRestCharset_rawIsLeftAlone(): Unit =
        runBlocking {
            reply = Reply(JSON, null, "[]".toByteArray(Charsets.UTF_16LE))
            val wrong = mutableListOf<String>()
            admin().use { admin ->
                val rawUsers = admin.raw().realm("r").users()
                val viaRaw = rawUsers.search("alice", 0, 10)
                if (viaRaw.isNotEmpty()) wrong += "raw() must read the UTF-16LE [] as an empty list — read $viaRaw"
                val viaFacade: Any =
                    try {
                        admin.users().search("alice", 0, 10)
                    } catch (e: KeycloakException) {
                        e
                    }
                refused(viaFacade)?.let { wrong += "facade: $it" }
                val again = rawUsers.search("alice", 0, 10)
                if (again.isNotEmpty()) wrong += "raw() after a facade refusal must still read [] — read $again"
            }
            assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
        }

    private companion object {
        const val TOKEN_PATH = "/realms/r/protocol/openid-connect/token"
        val TOKEN =
            utf8(
                "{\"access_token\":\"eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln\"," +
                    "\"token_type\":\"Bearer\",\"expires_in\":300}",
            )
        const val JSON = "application/json"
        const val NOT_JSON_MESSAGE = "Admin request failed"

        /** U+00E9 — the letter a charset-following decoder changes (`Ã©` in latin-1). Built from a number, no escape. */
        val E_ACUTE = 0xE9.toChar().toString()

        /** The UTF-8 byte order mark. */
        val BOM = bytes(0xEF, 0xBB, 0xBF)

        /** 0xC3 opens a two-byte UTF-8 sequence that 0x28 cannot end. */
        val BAD = bytes(0xC3, 0x28)

        const val ERROR_TEXT = "{\"error\":\"x\"}"

        /** U+FFFD — what a UTF-8 decoder puts for a C3 that 0x28 cannot end. Built from a number, no escape. */
        val REPLACEMENT = 0xFFFD.toChar().toString()

        /** The value the media-type and empty-body cells carry (batch v) — a refusal must not quote it. */
        const val MARKER = "v-marker"

        /** RESTEasy's message when no reader takes `text/plain` — what `raw()` gives on main. */
        const val NO_TEXT_PLAIN_READER = "RESTEASY003145: Unable to find a MessageBodyReader of content-type text/plain"

        /** The value the list-element cells carry (registry admin-list-element-shape-divergent) — a refusal must not quote it. */
        const val W_MARKER = "w-marker"

        /** What a refusal must not quote — fragments of every body below (keys, values, the `not json` text). */
        val BODY_FRAGMENTS = listOf("username", "alice", "u1", "g1", "not json", "'not'", E_ACUTE, "Ã", MARKER, W_MARKER)

        /** The facade list reads — the get reads are outside the element rule. */
        val LIST_READS =
            listOf(
                ListRead("users.search", "UserRepresentation") { a -> a.users().search("alice", 0, 10) },
                ListRead("clients.findByClientId", "ClientRepresentation") { a -> a.clients().findByClientId("c1") },
                ListRead("groups.list", "GroupRepresentation") { a -> a.groups().list(0, 10) },
                ListRead("roles.list", "RoleRepresentation") { a -> a.roles().list() },
                ListRead("realms.list", "RealmRepresentation") { a -> a.realms().list() },
                ListRead("users.realmRoles", "RoleRepresentation") { a -> a.users().realmRoles("u1") },
                ListRead("users.groups", "GroupRepresentation") { a -> a.users().groups("u1", 0, 10) },
                ListRead("groups.members", "UserRepresentation") { a -> a.groups().members("g1", 0, 10) },
                ListRead("clients.roles", "RoleRepresentation") { a -> a.clients().roles("c1") },
                ListRead("users.clientRoles", "RoleRepresentation") { a -> a.users().clientRoles("u1", "c1") },
                ListRead("users.credentials", "CredentialRepresentation") { a -> a.users().credentials("u1") },
                ListRead("users.sessions", "UserSessionRepresentation") { a -> a.users().sessions("u1") },
            )

        /** A top-level array with an element that is not a JSON object — cell to body. */
        val ELEMENT_REFUSED =
            listOf(
                "[null]" to "[null]",
                "[1]" to "[1]",
                "[\"$W_MARKER\"]" to "[\"$W_MARKER\"]",
                "[true]" to "[true]",
                "[[]]" to "[[]]",
                "[[{}]] (an array holding one object)" to "[[{}]]",
                "[\"\"] (an empty string)" to "[\"\"]",
                "an object then null" to "[{},null]",
            )

        /** A top-level array whose elements are all objects — cell, body, rendering with T for the read's type. */
        val ELEMENT_USED =
            listOf(
                Triple("[]", "[]", "[]"),
                Triple("[{}]", "[{}]", "[T]"),
                Triple("[{\"$W_MARKER\":1}]", "[{\"$W_MARKER\":1}]", "[T]"),
            )

        val SURFACES =
            listOf(
                Surface("users.search (a list)", "[{\"id\":\"u1\",\"username\":\"", "\"}]", "u1") { a ->
                    a.users().search("alice", 0, 10).let { users -> users.singleOrNull()?.let(::renderUser) ?: users.toString() }
                },
                Surface("users.get (an object)", "{\"id\":\"u1\",\"username\":\"", "\"}", "u1") { a -> renderUser(a.users().get("u1")) },
                Surface("groups.get (another resource's object)", "{\"id\":\"g1\",\"name\":\"", "\"}", "g1") { a ->
                    renderGroup(a.groups().get("g1"))
                },
            )

        /** The value is returned — `é` included. */
        val USED_CELLS =
            listOf(
                Cell("n1 charset=utf-16 over UTF-8", "$JSON; charset=utf-16") { it.text(E_ACUTE) },
                Cell("n3 charset=utf-32 over UTF-8", "$JSON; charset=utf-32") { it.text(E_ACUTE) },
                Cell("n9 charset=iso-8859-1 over UTF-8", "$JSON; charset=iso-8859-1") { it.text(E_ACUTE) },
                Cell("charset=utf-16le over UTF-8", "$JSON; charset=utf-16le") { it.text(E_ACUTE) },
                Cell("control: no charset, UTF-8", JSON) { it.text(E_ACUTE) },
                Cell("control: charset=utf-8", "$JSON; charset=utf-8") { it.text(E_ACUTE) },
            )

        /** The lane's `not json` error. */
        val REFUSED_CELLS =
            listOf(
                Cell("n2 charset=utf-16le over UTF-16LE", "$JSON; charset=utf-16le") { it.text(E_ACUTE, Charsets.UTF_16LE) },
                Cell("n4 no charset over UTF-16LE", JSON) { it.text(E_ACUTE, Charsets.UTF_16LE) },
                Cell("n7 no charset over UTF-16BE", JSON) { it.text(E_ACUTE, Charsets.UTF_16BE) },
                Cell("charset=utf-16be over UTF-16BE", "$JSON; charset=utf-16be") { it.text(E_ACUTE, Charsets.UTF_16BE) },
                Cell("n5 a leading UTF-8 BOM", JSON) { concat(BOM, it.text(E_ACUTE)) },
                Cell("n6 bytes that are not UTF-8 (C3 28 for é)", JSON) { concat(utf8(it.open), BAD, utf8(it.close)) },
                Cell("bad UTF-8 (C3 28) in a member the type does not bind", JSON) { it.unbound(BAD) },
                Cell("one 0x00 inside a UTF-8 string value", JSON) { concat(utf8(it.open + "a"), bytes(0x00), utf8("b" + it.close)) },
                Cell("control: not json", JSON) { utf8("not json") },
            )

        /** The `not json` control the media-type and empty-body cells are compared with — on the same surface, in the same test. */
        val NOT_JSON_CONTROL = Cell("not json control", JSON) { utf8("not json") }

        /** A media type that is not `application/json` — the body perfect JSON — and the lane's `not json` error. Null: no Content-Type. */
        val MEDIA_REFUSED_CELLS =
            listOf(
                Cell("text/plain", "text/plain") { it.text(MARKER) },
                Cell("text/plain; charset=utf-8", "text/plain; charset=utf-8") { it.text(MARKER) },
                Cell("no Content-Type", null) { it.text(MARKER) },
                Cell("application/problem+json", "application/problem+json") { it.text(MARKER) },
                Cell("application/jsonx", "application/jsonx") { it.text(MARKER) },
                Cell("application/json, text/plain (one line)", "application/json, text/plain") { it.text(MARKER) },
            )

        /** `application/json` in another case or with OWS before the `;` — the value is returned. */
        val MEDIA_USED_CELLS =
            listOf(
                Cell("APPLICATION/JSON", "APPLICATION/JSON") { it.text(MARKER) },
                Cell("application/json ;charset=utf-8", "$JSON ;charset=utf-8") { it.text(MARKER) },
            )

        /** An `application/json` body that is not JSON text (RFC 8259 §2: `ws value ws`) — the lane's `not json` error. */
        val EMPTY_CELLS =
            listOf(
                Cell("a 0-byte body (Content-Length: 0)", JSON) { ByteArray(0) },
                Cell("a body of only SP HTAB CR LF SP", JSON) { utf8(" \t\r\n ") },
            )

        /**
         * A 204 on a facade read — no body at all. RESTEasy returns null for it without a read (`BuiltResponse.readEntity`), so no
         * reader or interceptor sees it; the read itself refuses the null (batch v, JVM-only cells beyond the shared set).
         */
        val NO_CONTENT_CELLS =
            listOf(
                Cell("204 No Content, no Content-Type", null) { ByteArray(0) },
                Cell("204 No Content, application/json", JSON) { ByteArray(0) },
            )

        /**
         * A JSON `null` — JSON text, but no representation: Jackson decodes it to null, which met the facade's non-null return with a
         * raw `NullPointerException` on main. A facade read has no null value, so it is refused like the 204 (JVM-only cell beyond the
         * shared set — the side effect of refusing a null read).
         */
        val JSON_NULL = Cell("a JSON null body", JSON) { utf8("null") }

        /** Well-formed UTF-8 in a member the representation does not bind — used. */
        val WELL_FORMED =
            listOf(
                "U+0080 C2 80" to bytes(0xC2, 0x80),
                "U+07FF DF BF" to bytes(0xDF, 0xBF),
                "U+0800 E0 A0 80" to bytes(0xE0, 0xA0, 0x80),
                "U+1000 E1 80 80" to bytes(0xE1, 0x80, 0x80),
                "U+D7FF ED 9F BF" to bytes(0xED, 0x9F, 0xBF),
                "U+E000 EE 80 80" to bytes(0xEE, 0x80, 0x80),
                "U+FEFF EF BB BF not leading" to bytes(0xEF, 0xBB, 0xBF),
                "U+FFFF EF BF BF" to bytes(0xEF, 0xBF, 0xBF),
                "U+10000 F0 90 80 80" to bytes(0xF0, 0x90, 0x80, 0x80),
                "U+40000 F1 80 80 80" to bytes(0xF1, 0x80, 0x80, 0x80),
                "U+10FFFF F4 8F BF BF" to bytes(0xF4, 0x8F, 0xBF, 0xBF),
            )

        /** Bytes that are not well-formed UTF-8 (RFC 3629), and 0x00, in a member the representation does not bind — refused. */
        val ILL_FORMED =
            listOf(
                "stray continuation 80" to bytes(0x80),
                "stray continuation BF" to bytes(0xBF),
                "overlong C0 80" to bytes(0xC0, 0x80),
                "overlong C1 BF" to bytes(0xC1, 0xBF),
                "overlong E0 80 80" to bytes(0xE0, 0x80, 0x80),
                "overlong E0 9F BF" to bytes(0xE0, 0x9F, 0xBF),
                "overlong F0 80 80 80" to bytes(0xF0, 0x80, 0x80, 0x80),
                "overlong F0 8F BF BF" to bytes(0xF0, 0x8F, 0xBF, 0xBF),
                "surrogate ED A0 80" to bytes(0xED, 0xA0, 0x80),
                "surrogate ED BF BF" to bytes(0xED, 0xBF, 0xBF),
                "above U+10FFFF F4 90 80 80" to bytes(0xF4, 0x90, 0x80, 0x80),
                "F5 80 80 80" to bytes(0xF5, 0x80, 0x80, 0x80),
                "FF" to bytes(0xFF),
                "truncated E2 82 before the quote" to bytes(0xE2, 0x82),
                "truncated F0 9F 98 before the quote" to bytes(0xF0, 0x9F, 0x98),
                "a lead byte where a continuation is owed C2 C2 80" to bytes(0xC2, 0xC2, 0x80),
                "0x00" to bytes(0x00),
            )

        fun renderUser(user: UserRepresentation): String = "${user.id}=${user.username}"

        fun renderGroup(group: GroupRepresentation): String = "${group.id}=${group.name}"

        /** The verdict for a cell whose value must be returned — null when right. */
        fun used(
            got: Any,
            expected: String,
        ): String? =
            when {
                got is Throwable -> "must be used ($expected) — threw $got"
                got == expected -> null
                else -> "must read $expected — read $got"
            }

        /** The verdict for a cell that must be the lane's `not json` error — null when right. */
        fun refused(got: Any): String? {
            if (got !is Throwable) return "must be refused — used: $got"
            if (got::class != KeycloakTransportException::class) return "must be KeycloakTransportException — $got"
            if (got.message != NOT_JSON_MESSAGE) return "message must be 「$NOT_JSON_MESSAGE」 — ${got.message}"
            return quotesTheBody(got)
        }

        /** Whether the refusal [t] lets the body out — a message of its cause chain, or the judgement's own exception; null when not. */
        fun quotesTheBody(t: Throwable): String? {
            for (link in chain(t)) {
                // The judgement's own exception stays out of the SDK exception's reach (FacadeDumpTest exempts it on that ground).
                if (link is NotUtf8JsonBody) return "the original refusal is reachable from the SDK exception — $link"
                val message = link.message.toString()
                BODY_FRAGMENTS.firstOrNull { it in message }?.let { return "a message in the cause chain quotes the body ($it): $message" }
            }
            return null
        }

        /**
         * The verdict for a cell that must fail exactly as the `not json` control did on the same surface — the same class and the
         * same message (compared with the captured control, not a second copy of it), no body text in the cause chain — null when
         * right.
         */
        fun likeTheControl(
            control: Any,
            got: Any,
        ): String? {
            if (control !is Throwable) return "the not json control must fail — used: $control"
            if (got !is Throwable) return "must fail like the not json control — used: $got"
            if (got::class != control::class) return "must be ${control::class.qualifiedName} like the not json control — $got"
            if (got.message != control.message) return "message must be the not json control's 「${control.message}」 — ${got.message}"
            return quotesTheBody(got)
        }

        /** Every throwable in the cause chain, suppressed ones too (a cycle is walked once). */
        fun chain(root: Throwable): List<Throwable> {
            val out = mutableListOf<Throwable>()
            val seen = IdentityHashMap<Throwable, Unit>()
            val todo = ArrayDeque(listOf(root))
            while (todo.isNotEmpty()) {
                val t = todo.removeLast()
                if (seen.put(t, Unit) != null) continue
                out += t
                t.cause?.let { todo += it }
                todo += t.suppressed
            }
            return out
        }

        fun utf8(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)

        /** [s] with a U+0000 after each character — its UTF-16LE bytes read one byte per character. */
        fun eachThenNul(s: String): String = s.map { "$it" + 0.toChar() }.joinToString("")

        /** [s] with each character outside printable ASCII as `<U+XXXX>` — a failure line stays readable. */
        fun visible(s: String?): String =
            s?.map { c -> if (c.code in 0x20 until 0x7F) "$c" else String.format("<U+%04X>", c.code) }?.joinToString("") ?: "null"

        fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

        fun concat(vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()

        fun gzip(plain: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(plain) }
            return out.toByteArray()
        }
    }
}
