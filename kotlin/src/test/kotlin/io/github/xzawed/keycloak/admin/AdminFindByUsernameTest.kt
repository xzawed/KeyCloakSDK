package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.KeycloakAdminException
import kotlinx.coroutines.test.runTest
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

// 정확한 username 조회(X-04 — Rust `AdminClient::find_user_by_username` 이식). `GET …/users?exact=true&first=0&max=2&username=<u>` —
// 0 건이면 없음(null), 1 건이면 그 사용자, 2 건이면 첫 것을 고르지 않고 Conflict(409). `search` 는 부분 일치다.
internal class AdminFindByUsernameTest {
    private fun query(uri: String): Map<String, String> =
        URI(uri).rawQuery.split('&').associate {
            val (k, v) = it.split('=', limit = 2)
            k to URLDecoder.decode(v, StandardCharsets.UTF_8)
        }

    @Test
    fun `find by username sends the exact query`() =
        runTest {
            AdminStubIdp().use { idp ->
                AdminClient(idp.config()).use { it.users().findByUsername("a b%c+é") }
                assertEquals(1, idp.seen.size)
                val sent = idp.seen[0]
                assertEquals("GET", sent.method)
                assertEquals("/admin/realms/r/users", URI(sent.uri).path)
                assertEquals(mapOf("exact" to "true", "first" to "0", "max" to "2", "username" to "a b%c+é"), query(sent.uri))
            }
        }

    @Test
    fun `find by username returns null when absent`() =
        runTest {
            AdminStubIdp(resource = { 200 to "[]" }).use { idp ->
                assertNull(AdminClient(idp.config()).use { it.users().findByUsername("alice") })
            }
        }

    @Test
    fun `find by username returns the one user`() =
        runTest {
            AdminStubIdp(resource = { 200 to """[{"id":"u1","username":"alice"}]""" }).use { idp ->
                val user = AdminClient(idp.config()).use { it.users().findByUsername("alice") }
                assertEquals("u1", user?.id)
                assertEquals("alice", user?.username)
            }
        }

    @Test
    fun `find by username with two matches is a conflict, never the first`() =
        runTest {
            AdminStubIdp(resource = { 200 to """[{"id":"u1","username":"alice"},{"id":"u2","username":"alice"}]""" }).use { idp ->
                val e =
                    assertFailsWith<KeycloakAdminException.Conflict> {
                        AdminClient(idp.config()).use { it.users().findByUsername("alice") }
                    }
                assertEquals(409, e.status)
            }
        }

    @Test
    fun `find by username translates an admin error like search`() =
        runTest {
            AdminStubIdp(resource = { 403 to """{"error":"forbidden"}""" }).use { idp ->
                assertFailsWith<KeycloakAdminException.Forbidden> {
                    AdminClient(idp.config()).use { it.users().findByUsername("alice") }
                }
            }
        }
}
