package io.github.xzawed.keycloak.admin

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.xzawed.keycloak.KeycloakAdminException
import io.github.xzawed.keycloak.KeycloakConfig
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.keycloak.representations.idm.UserRepresentation
import java.lang.reflect.Modifier
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// admin 자원 응답의 오류 본문을 keycloakError 로 싣는 레인(Java `AdminBodyWithheldTest` 동형) — 그 본문이 그 요청이 보낸 bearer 를
// 되울리면(그대로 품으면) 본문 대신 상수 「response body withheld」 를 싣고, SDK 오류에서 닿는 어느 것(메시지 · 문자열 꼴 · 원인 사슬의
// 메시지와 필드 · 쥔 Response 의 본문)에도 그 토큰이 남지 않는다(등록부 error-message-surface-unspecified 의 서버 본문 갈래). 그 밖의
// 본문은 오늘 그대로 싣는다(대조). sent 는 그 응답을 받은 요청이 `Authorization: Bearer <sent>` 에 실은 값이다 — 서버가 받은 머리에서
// 확인한다. 실패 메시지는 토큰을 찍지 않는다(***). 네트워크는 루프백만.
private const val ABW_WITHHELD = "response body withheld"
private const val ABW_CONTROL = """{"errorMessage":"User exists with same username"}"""

// 그 대조 본문에 오늘(main 94d5d6a4) 실리는 create 409 의 keycloakError — admin-client 의 CreatedResponseUtil 이 본문을 읽고 그
// errorMessage 를 메시지에 싣는다(실측).
private const val ABW_CONTROL_CREATE_409 =
    "Create method returned status Conflict (Code: 409); expected status: Created (201). ErrorMessage: User exists with same username"

internal class AdminBodyWithheldTest {
    // 토큰 엔드포인트가 내준 access token — b64token 문법 안의 무작위 값.
    private val issued = "tok." + HexFormat.of().formatHex(SecureRandom().generateSeed(16))

    private lateinit var server: HttpServer

    @Volatile private var status = 0

    @Volatile private var contentType = ""

    @Volatile private var body = ""

    // admin 요청이 실은 Authorization 머리.
    private val sentHeaders = CopyOnWriteArrayList<String>()

    // 칸 모두가 쓰는 클라이언트 하나 — 토큰은 한 번 받고 연결은 풀에서 다시 쓴다(새 연결을 덜 연다).
    private lateinit var admin: AdminClient

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { answer(it) }
        server.start()
        admin =
            AdminClient(
                KeycloakConfig(
                    serverUrl = "http://127.0.0.1:${server.address.port}",
                    realm = "r",
                    clientId = "app",
                    clientSecret = "s3cr3t".toCharArray(),
                    connectTimeout = Duration.ofSeconds(5),
                    readTimeout = Duration.ofSeconds(5),
                ),
            )
    }

    @AfterTest
    fun stop() {
        admin.close()
        server.stop(0)
    }

    private fun answer(ex: HttpExchange) {
        ex.requestBody.readAllBytes()
        if (ex.requestURI.rawPath.endsWith("/protocol/openid-connect/token")) {
            send(ex, 200, "application/json", """{"access_token":"$issued","token_type":"Bearer","expires_in":300}""")
            return
        }
        sentHeaders += ex.requestHeaders.getFirst("Authorization").toString()
        send(ex, status, contentType, body)
    }

    private fun send(
        ex: HttpExchange,
        status: Int,
        contentType: String,
        body: String,
    ) {
        val bytes = body.toByteArray()
        ex.responseHeaders.add("Content-Type", contentType)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private suspend fun attempt(
        status: Int,
        contentType: String,
        body: String,
        call: suspend (AdminClient) -> Unit,
    ): Throwable? {
        this.status = status
        this.contentType = contentType
        this.body = body
        sentHeaders.clear()
        return try {
            call(admin)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
    }

    private fun user(): UserRepresentation = UserRepresentation().apply { username = "alice" }

    // 토큰을 지운 꼴 — 실패 메시지에 토큰을 찍지 않는다.
    private fun masked(o: Any?): String = o.toString().replace(issued, "***")

    // SDK 오류에서 닿는 문자열 전부 — 메시지 · toString · 스택 트레이스 · 원인 사슬(원인 · suppressed) 각각의 메시지와 필드(문자열) · 쥔
    // Response 의 본문 · keycloakError.
    private fun reachable(thrown: Throwable): String =
        buildString {
            append(thrown).append('\n').append(thrown.stackTraceToString()).append('\n')
            if (thrown is KeycloakAdminException) append(thrown.keycloakError).append('\n')
            for (t in aeGraph(thrown)) {
                append(t.message).append('\n').append(t.localizedMessage).append('\n')
                var k: Class<*>? = t.javaClass
                while (k != null && k != Any::class.java) {
                    for (f in k.declaredFields) {
                        if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                        runCatching {
                            f.isAccessible = true
                            val value = f.get(t)
                            if (value is CharSequence) append(value).append('\n')
                        } // 모듈이 막은 필드 — 아래 Response 본문 읽기가 그 길을 따로 본다
                    }
                    k = k.superclass
                }
                if (t is WebApplicationException && t.response != null) {
                    append(runCatching { t.response.readEntity(String::class.java) }.getOrElse { "(unreadable)" }).append('\n')
                }
            }
        }

    // 본문이 보낸 bearer 를 품으면 — 그 클래스와 상태의 admin 오류, keycloakError 는 상수, 닿는 어디에도 토큰이 없다.
    private fun expectWithheld(
        wrong: MutableList<String>,
        label: String,
        thrown: Throwable?,
        type: KClass<out KeycloakAdminException>,
        expectStatus: Int,
    ) {
        if ("Bearer $issued" !in sentHeaders) {
            wrong += "$label: admin 요청이 발급된 bearer 를 싣지 않았다 — ${masked(sentHeaders)}"
            return
        }
        if (thrown !is KeycloakAdminException || !type.isInstance(thrown) || thrown.status != expectStatus) {
            wrong += "$label: ${type.simpleName}($expectStatus) 가 아니다 — ${masked(thrown)}"
            return
        }
        if (thrown.keycloakError != ABW_WITHHELD) wrong += "$label: keycloakError 가 상수가 아니다 — ${masked(thrown.keycloakError)}"
        if (issued in reachable(thrown)) wrong += "$label: SDK 오류에서 닿는 문자열이 보낸 bearer(***)를 품는다"
        for (t in aeGraph(thrown)) {
            aeResponseHandle(t)?.let { wrong += "$label: 원인 사슬에서 Response 에 닿는다 — $it" }
        }
    }

    @Test
    fun `a bearer echoing error body is withheld and the control is carried`() =
        runTest {
            val wrong = mutableListOf<String>()

            // (a) 타입 있는 파사드 읽기 — Keycloak 모양 본문이 bearer 를 되울린다
            val echo = """{"errorMessage":"bad token $issued"}"""
            expectWithheld(
                wrong,
                "a · users.get 404",
                attempt(404, "application/json", echo) { it.users().get("x") },
                KeycloakAdminException.NotFound::class,
                404,
            )
            // (a) 타입 있는 파사드 쓰기 — 409 가 bearer 를 되울린다
            expectWithheld(
                wrong,
                "a · users.create 409",
                attempt(409, "application/json", echo) { it.users().create(user()) },
                KeycloakAdminException.Conflict::class,
                409,
            )
            // (a) 되울림이 본문 한가운데 — 앞뒤가 붙어 있어도 포함이면 보류
            expectWithheld(
                wrong,
                "a · users.update 400",
                attempt(400, "application/json", """{"error":"x${issued}y"}""") { it.users().update("x", user()) },
                KeycloakAdminException::class,
                400,
            )
            // (b) JSON 이 아닌 5xx 본문이 bearer 를 품는다
            expectWithheld(
                wrong,
                "b · users.get 500 text",
                attempt(500, "text/plain", "upstream failure: Authorization: Bearer $issued") { it.users().get("x") },
                KeycloakAdminException::class,
                500,
            )

            // (e) 대조 — 토큰을 품지 않은 409 는 오늘 그대로(create 는 admin-client 가 옮긴 메시지 · 원인은 그 WebApplicationException)
            val control = attempt(409, "application/json", ABW_CONTROL) { it.users().create(user()) }
            if (control !is KeycloakAdminException.Conflict) {
                wrong += "e · users.create 409 control: Conflict 가 아니다 — ${masked(control)}"
            } else {
                if (control.keycloakError != ABW_CONTROL_CREATE_409) wrong += "e · control: 오늘 그대로가 아니다 — ${masked(control.keycloakError)}"
                if (control.cause !is WebApplicationException) {
                    wrong += "e · control: 원인이 WebApplicationException 그대로가 아니다 — ${masked(control.cause)}"
                }
                if (control.message != "Keycloak admin error (HTTP 409)") wrong += "e · control: 메시지 — ${control.message}"
            }
            // (e) 대조 — 같은 본문을 읽기의 409 로: 본문 원문이 그대로
            val read409 = attempt(409, "application/json", ABW_CONTROL) { it.users().get("x") }
            if (read409 !is KeycloakAdminException.Conflict || read409.keycloakError != ABW_CONTROL) {
                wrong += "e · users.get 409 control: 본문 원문이 그대로 실리지 않았다 — ${masked(read409)}"
            }
            // (e) 대조 — 토큰의 일부만(앞 절반) 품은 본문은 포함이 아니다 → 그대로
            val partial = """{"errorMessage":"bad token ${issued.substring(0, issued.length / 2)}"}"""
            val near = attempt(404, "application/json", partial) { it.users().get("x") }
            if (near !is KeycloakAdminException.NotFound || near.keycloakError != partial) {
                wrong += "e · partial token: 그대로 실리지 않았다 — ${masked(near)}"
            }

            assertTrue(wrong.isEmpty(), "${wrong.size} 건:\n" + wrong.joinToString("\n"))
        }

    // 대조 — 파사드 밖의 변환(보낸 bearer 를 모른다)은 오늘 그대로다.
    @Test
    fun `a translation outside a facade call carries the body as today`() {
        assertEquals("plain message", translateAdminException(WebApplicationException("plain message", 500)).keycloakError)
    }
}
