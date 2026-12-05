package io.github.xzawed.keycloak

import kotlinx.coroutines.runBlocking
import java.time.Duration
import kotlin.test.Test

// [측정 전용 · 병합 금지] iact — introspection and admin self-grant Content-Type cells against scripts/test/iact-idp.mjs
// (IACT_URL). One line per (call, cell): IACT|kotlin|<call>|<cell>|<outcome>. No assertions.
class IactMeasureTest {
    private val intro =
        listOf(
            "i0", "i1", "i2", "i3", "i4", "i5", "i6", "i7", "i8",
            "s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "u1", "u2", "v1", "v2", "v3", "x2",
            "z1", "z2", "z3", "z4", "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "k1", "k2", "k3", "k4", "m1", "m2", "m3", "m4", "m5", "m6", "m7", "m8", "m9", "k5", "k6", "m0",
        )
    private val rcells =
        listOf(
            "r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "t1", "t2", "w1", "w2", "w3", "x1",
            "y1", "y2", "y3", "y4", "e1", "e2", "e3", "e4", "e5", "e6", "e7", "e8", "e9", "g1", "g2", "g3", "h1", "h2", "h3", "h4", "h5", "h6", "d1", "d2", "d3", "d4", "d5", "d6", "n1", "n2", "n3", "n4", "d7", "d8", "d9", "h7", "h8", "d0",
        )
    private val admin = listOf("a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7", "a8", "a9", "b0", "b1", "b2", "b3") + rcells

    private fun cfg(
        url: String,
        cell: String,
    ): KeycloakConfig =
        KeycloakConfig(
            serverUrl = url,
            realm = "ia$cell",
            clientId = "app",
            clientSecret = "s3cr3t-value".toCharArray(),
            connectTimeout = Duration.ofSeconds(5),
            readTimeout = Duration.ofSeconds(5),
        )

    private fun err(e: Throwable): String =
        when (e) {
            is KeycloakAuthException -> e.javaClass.name + "|code=" + (e.oauthError ?: "") + "|msg=" + e.message
            is KeycloakAdminException ->
                e.javaClass.name + "|code=|status=" + e.status + "|keycloakError=" + e.keycloakError + "|msg=" + e.message
            else -> e.javaClass.name + "|code=|msg=" + e.message
        }

    @Test
    fun measure() {
        val url = System.getenv("IACT_URL") ?: return
        for (cell in intro) {
            val out =
                try {
                    KeycloakClient.create(cfg(url, cell)).use { kc ->
                        val r = runBlocking { kc.auth.introspect("tok-ia") }
                        "ok|active=${r.active}/sub=n/a(no field)/username=${r.username}"
                    }
                } catch (e: Throwable) {
                    err(e)
                }
            println("IACT|kotlin|auth.introspect|$cell|$out")
        }
        for (cell in admin) {
            val out =
                try {
                    KeycloakClient.create(cfg(url, cell)).use { kc ->
                        val users = runBlocking { kc.admin.users().search("", 0, 1) }
                        "ok|users=${users.size}"
                    }
                } catch (e: Throwable) {
                    err(e)
                }
            println("IACT|kotlin|admin.users().search|$cell|$out")
        }
        for (cell in rcells) {
            val out =
                try {
                    KeycloakClient.create(cfg(url, cell)).use { kc ->
                        val ts = runBlocking { kc.auth.clientCredentialsToken() }
                        "ok|access_token=${ts.accessToken}"
                    }
                } catch (e: Throwable) {
                    err(e)
                }
            println("IACT|kotlin|auth.clientCredentials|$cell|$out")
        }
    }
}
