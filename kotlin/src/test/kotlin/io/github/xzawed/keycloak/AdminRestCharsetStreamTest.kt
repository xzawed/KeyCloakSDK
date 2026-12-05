package io.github.xzawed.keycloak

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [Utf8JsonInput] read the three ways a reader can read it — one byte at a time (`read()`, which Jackson does not use), one byte
 * per bulk read (every sequence split across reads), and the whole body in one read. Each way passes well-formed bytes through
 * unchanged and refuses the others with the constant message; a leading BOM is refused, the same bytes later are not, and a body
 * with no byte but JSON whitespace (none at all too) is refused at its end — whitespace around a value is not (batch v). The facade
 * cells (`admin.AdminRestCharsetTest`) pin the behaviour end to end. Java `AdminRestCharsetStreamTest` 동형.
 */
class AdminRestCharsetStreamTest {
    @Test
    fun adminRestCharset_theStreamJudgesEveryWayOfReading() {
        val wrong = mutableListOf<String>()
        WAYS.forEachIndexed { way, read ->
            for (body in PASSED) {
                try {
                    val got = Utf8JsonInput(ByteArrayInputStream(body)).use(read)
                    if (!got.contentEquals(body)) wrong += "way $way changed ${body.contentToString()}"
                } catch (e: NotUtf8JsonBody) {
                    wrong += "way $way refused ${body.contentToString()}"
                }
            }
            for (body in REFUSED) {
                try {
                    Utf8JsonInput(ByteArrayInputStream(body)).use(read)
                    wrong += "way $way passed ${body.contentToString()}"
                } catch (e: NotUtf8JsonBody) {
                    if (e.message != AdminJsonBody.NOT_UTF8_JSON) wrong += "message ${e.message}"
                }
            }
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun adminRestCharset_theStreamPassesAvailableAndClose() {
        var closed = false
        val inner =
            object : ByteArrayInputStream(bytes('['.code, ']'.code)) {
                override fun close() {
                    closed = true
                }
            }
        val input = Utf8JsonInput(inner)
        assertEquals(2, input.available(), "available() must be the inner stream's")
        input.close()
        assertTrue(closed, "close() must close the inner stream")
    }

    private companion object {
        fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

        val PASSED =
            listOf(
                bytes('['.code, ']'.code),
                bytes(' '.code, '\t'.code, '['.code, ']'.code, '\r'.code, '\n'.code),
                bytes(0xC3, 0xA9),
                bytes(0xE0, 0xA0, 0x80),
                bytes(0xED, 0x9F, 0xBF),
                bytes(0xF0, 0x90, 0x80, 0x80),
                bytes(0xF4, 0x8F, 0xBF, 0xBF),
                bytes(0xEF, 0xBB, 0xBE),
                bytes('['.code, 0xEF, 0xBB, 0xBF, ']'.code),
                bytes(0xEF, 0xBF, 0xBF),
            )

        val REFUSED =
            listOf(
                bytes(0xEF, 0xBB, 0xBF),
                bytes(0xEF, 0xBB, 0xBF, '['.code, ']'.code),
                bytes('['.code, 0x00, ']'.code),
                bytes(0x80),
                bytes(0xC1, 0xBF),
                bytes(0xE0, 0x9F, 0xBF),
                bytes(0xED, 0xA0, 0x80),
                bytes(0xF0, 0x8F, 0xBF, 0xBF),
                bytes(0xF4, 0x90, 0x80, 0x80),
                bytes(0xF5),
                bytes(0xC3),
                bytes('['.code, 0xE2, 0x82),
                bytes(0xC3, 0x00),
                bytes(),
                bytes(' '.code, '\t'.code, '\r'.code, '\n'.code, ' '.code),
            )

        val WAYS: List<(InputStream) -> ByteArray> =
            listOf(
                { input ->
                    val out = ByteArrayOutputStream()
                    var c = input.read()
                    while (c >= 0) {
                        out.write(c)
                        c = input.read()
                    }
                    out.toByteArray()
                },
                { input ->
                    val out = ByteArrayOutputStream()
                    val one = ByteArray(3)
                    var n = input.read(one, 1, 1)
                    while (n >= 0) {
                        out.write(one, 1, n)
                        n = input.read(one, 1, 1)
                    }
                    out.toByteArray()
                },
                { input -> input.readAllBytes() },
            )
    }
}
