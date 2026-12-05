package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.KeycloakTransportException
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.keycloak.representations.idm.ClientRepresentation
import org.keycloak.representations.idm.GroupRepresentation
import org.keycloak.representations.idm.RealmRepresentation
import org.keycloak.representations.idm.RoleRepresentation
import org.keycloak.representations.idm.UserRepresentation
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

// AdminResourceDelegationTest — list/update 위임이 **경로와 body를 분리**하는지 고정한다.
//
// 왜 이 어서션인가: Keycloak의 rename은 `PUT /{현재주소}` + body에 새 이름이다. 경로 인자를 body의
// 이름으로 덮어쓰면 rename이 **조용한 no-op**이 되는데 종료코드로는 구분되지 않는다(Go에서 실제로
// 걸린 함정 — gocloak은 경로를 body에서 만들어 이 분리 자체가 불가능했다).
//
// ⚠️ 여기서 모킹하는 것은 전부 **인터페이스**다(RealmsResource·RealmResource·RolesResource 등).
// JAX-RS 추상 클래스(Response·WebApplicationException)를 MockK로 모킹하면 JDK 21에서 무기한
// hang한다 — 그 경계는 AdminBoundaryTest가 실객체로 다룬다.
internal class AdminResourceDelegationTest {
    @Test
    fun `realms list delegates to findAll`() =
        runTest {
            val delegate = mockk<org.keycloak.admin.client.resource.RealmsResource>()
            every { delegate.findAll() } returns listOf(RealmRepresentation())

            assertEquals(1, RealmsResource(delegate).list().size)
            verify { delegate.findAll() }
        }

    @Test
    fun `realms update addresses by current name and passes body through`() =
        runTest {
            val delegate = mockk<org.keycloak.admin.client.resource.RealmsResource>()
            val realm = mockk<org.keycloak.admin.client.resource.RealmResource>(relaxed = true)
            every { delegate.realm("r1") } returns realm
            val rep = RealmRepresentation().apply { this.realm = "r1-renamed" }

            RealmsResource(delegate).update("r1", rep)

            verify { delegate.realm("r1") }
            verify { realm.update(rep) }
        }

    @Test
    fun `roles update addresses by current name and passes body through`() =
        runTest {
            val delegate = mockk<org.keycloak.admin.client.resource.RolesResource>()
            val role = mockk<org.keycloak.admin.client.resource.RoleResource>(relaxed = true)
            every { delegate.get("r1") } returns role
            val rep = RoleRepresentation().apply { name = "r1-renamed" }

            RolesResource(delegate).update("r1", rep)

            verify { delegate.get("r1") }
            verify { role.update(rep) }
        }

    @Test
    fun `groups update addresses by id and passes body through`() =
        runTest {
            val delegate = mockk<org.keycloak.admin.client.resource.GroupsResource>()
            val group = mockk<org.keycloak.admin.client.resource.GroupResource>(relaxed = true)
            every { delegate.group("g-1") } returns group
            val rep = GroupRepresentation().apply { name = "team-renamed" }

            GroupsResource(delegate, URI("https://kc.example.com/admin/realms/r/groups")).update("g-1", rep)

            verify { delegate.group("g-1") }
            verify { group.update(rep) }
        }

    // 1.0.9 생성자(조각 함수 없음)로 만든 파사드 — 값은 admin-client 의 하위 자원 로케이터로 가고, delete 도 그 자원의 remove() 다(직접
    // 메서드 delete(id) · deleteRole(name) 은 `/` 를 날것으로 보냈다, 묶음 w). 컬렉션 목은 relaxed 가 아니라서 그 직접 메서드가 불리면
    // MockK 가 던진다. 점 조각은 이 길에서도 요청 전에 거부한다.
    @Test
    fun `facades from the 1_0_9 constructors address one resource through the locator`(): Unit =
        runTest {
            val users = mockk<org.keycloak.admin.client.resource.UsersResource>()
            val user = mockk<org.keycloak.admin.client.resource.UserResource>(relaxed = true)
            every { users.get("u-1") } returns user
            every { user.toRepresentation() } returns UserRepresentation()
            val clients = mockk<org.keycloak.admin.client.resource.ClientsResource>()
            val client = mockk<org.keycloak.admin.client.resource.ClientResource>(relaxed = true)
            every { clients.get("c-1") } returns client
            every { client.toRepresentation() } returns ClientRepresentation()
            val roles = mockk<org.keycloak.admin.client.resource.RolesResource>()
            val role = mockk<org.keycloak.admin.client.resource.RoleResource>(relaxed = true)
            every { roles.get("r-1") } returns role

            UsersResource(users).get("u-1")
            UsersResource(users).update("u-1", UserRepresentation())
            UsersResource(users).delete("u-1")
            ClientsResource(clients).get("c-1")
            ClientsResource(clients).update("c-1", ClientRepresentation())
            ClientsResource(clients).delete("c-1")
            RolesResource(roles).delete("r-1")

            verify(exactly = 3) { users.get("u-1") }
            verify { user.remove() }
            verify(exactly = 3) { clients.get("c-1") }
            verify { client.remove() }
            verify { role.remove() }

            val refused =
                listOf<suspend () -> Unit>(
                    { UsersResource(users).delete("..") },
                    { ClientsResource(clients).delete("..") },
                    { RolesResource(roles).delete(".") },
                    { GroupsResource(mockk()).delete("..") },
                    { RealmsResource(mockk()).delete(".") },
                )
            for (call in refused) {
                val e = assertFailsWith<KeycloakTransportException> { call() }
                assertEquals("admin request failed: a path segment cannot be \".\" or \"..\"", e.message)
            }
        }
}
