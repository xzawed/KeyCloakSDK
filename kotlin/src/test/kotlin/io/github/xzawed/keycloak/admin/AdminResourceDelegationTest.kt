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

    // 관계 일곱 — 1.0.9 생성자로 만든 파사드(조각 함수 · 가입 경로 함수 없음)는 admin-client 의 하위 자원으로 간다: realm 역할은 그
    // 사용자의 roles().realmLevel() 의 listAll(직접 매핑만 — listEffective 아님) · add · remove, 그룹은 groups(first, max), 가입 · 탈퇴는
    // joinGroup · leaveGroup, 멤버는 그 그룹의 members(first, max). 점 조각은 두 자리 모두 이 길에서도 요청 전에 거부한다.
    @Test
    fun `relation methods of 1_0_9 facades delegate to the admin-client resources`(): Unit =
        runTest {
            val users = mockk<org.keycloak.admin.client.resource.UsersResource>()
            val user = mockk<org.keycloak.admin.client.resource.UserResource>(relaxed = true)
            val mappings = mockk<org.keycloak.admin.client.resource.RoleMappingResource>()
            val realm = mockk<org.keycloak.admin.client.resource.RoleScopeResource>(relaxed = true)
            every { users.get("u-1") } returns user
            every { user.roles() } returns mappings
            every { mappings.realmLevel() } returns realm
            val reader = RoleRepresentation().apply { name = "reader" }
            every { realm.listAll() } returns listOf(reader)
            every { user.groups(5, 7) } returns listOf(GroupRepresentation())
            val groups = mockk<org.keycloak.admin.client.resource.GroupsResource>()
            val group = mockk<org.keycloak.admin.client.resource.GroupResource>()
            every { groups.group("g-1") } returns group
            every { group.members(3, 4) } returns listOf(UserRepresentation())

            assertEquals(listOf(reader), UsersResource(users).realmRoles("u-1"))
            UsersResource(users).addRealmRoles("u-1", listOf(reader))
            UsersResource(users).removeRealmRoles("u-1", listOf(reader))
            assertEquals(1, UsersResource(users).groups("u-1", 5, 7).size)
            UsersResource(users).joinGroup("u-1", "g-1")
            UsersResource(users).leaveGroup("u-1", "g-1")
            assertEquals(1, GroupsResource(groups).members("g-1", 3, 4).size)

            verify { realm.listAll() }
            verify(exactly = 0) { realm.listEffective() }
            verify { realm.add(listOf(reader)) }
            verify { realm.remove(listOf(reader)) }
            verify { user.groups(5, 7) }
            verify { user.joinGroup("g-1") }
            verify { user.leaveGroup("g-1") }
            verify { group.members(3, 4) }

            val refused =
                listOf<suspend () -> Unit>(
                    { UsersResource(users).realmRoles("..") },
                    { UsersResource(users).joinGroup("u-1", "..") },
                    { UsersResource(users).leaveGroup(".", "g-1") },
                    { GroupsResource(groups).members("..", 0, 1) },
                )
            for (call in refused) {
                val e = assertFailsWith<KeycloakTransportException> { call() }
                assertEquals("admin request failed: a path segment cannot be \".\" or \"..\"", e.message)
            }

            // 이 길의 가입 · 탈퇴는 groupId 를 admin-client 의 @PathParam 에 넘긴다 — 그 인코딩은 SDK 규칙이 아니다(`/` 가 그대로
            // 나가 조각이 둘이 된다 · Grok 레그). 인코딩이 값을 바꾸는 groupId 는 요청 전에 거부한다.
            for (groupId in listOf("a/b", "g;1", "100%", "a b")) {
                val join = assertFailsWith<KeycloakTransportException> { UsersResource(users).joinGroup("u-1", groupId) }
                assertEquals(legacy("group id"), join.message)
                val leave = assertFailsWith<KeycloakTransportException> { UsersResource(users).leaveGroup("u-1", groupId) }
                assertEquals(legacy("group id"), leave.message)
                verify(exactly = 0) { user.joinGroup(groupId) }
                verify(exactly = 0) { user.leaveGroup(groupId) }
            }
        }

    // 클라이언트 역할 · 자격 — 두 조각 경로의 함수가 없는 파사드(1.0.9 생성자 · 게시된 3 인자 생성자)의 둘째 값도 admin-client 의
    // @PathParam 으로 간다. 인코딩이 바꾸는 값은 요청 전에 거부하고(값은 인용하지 않는다), 바꾸지 않는 값만 넘긴다.
    @Test
    fun `second path values of legacy facades delegate or are refused`(): Unit =
        runTest {
            val clients = mockk<org.keycloak.admin.client.resource.ClientsResource>()
            val client = mockk<org.keycloak.admin.client.resource.ClientResource>()
            val roles = mockk<org.keycloak.admin.client.resource.RolesResource>()
            val role = mockk<org.keycloak.admin.client.resource.RoleResource>(relaxed = true)
            every { clients.get("c-1") } returns client
            every { client.roles() } returns roles
            every { roles.get("reader") } returns role
            every { role.toRepresentation() } returns RoleRepresentation().apply { name = "reader" }
            val users = mockk<org.keycloak.admin.client.resource.UsersResource>()
            val user = mockk<org.keycloak.admin.client.resource.UserResource>(relaxed = true)
            val mappings = mockk<org.keycloak.admin.client.resource.RoleMappingResource>()
            val scope = mockk<org.keycloak.admin.client.resource.RoleScopeResource>(relaxed = true)
            every { users.get("u-1") } returns user
            every { user.roles() } returns mappings
            every { mappings.clientLevel("c-1") } returns scope
            every { scope.listAll() } returns listOf(RoleRepresentation())
            val base = "https://kc.example.com/admin/realms/r"
            val rep = RoleRepresentation().apply { name = "renamed" }

            for (facade in listOf(ClientsResource(clients), ClientsResource(clients, URI("$base/clients")) { client })) {
                assertEquals("reader", facade.getRole("c-1", "reader").name)
                facade.updateRole("c-1", "reader", rep)
                facade.deleteRole("c-1", "reader")
                for (name in listOf("a/b", "r;1", "100%", "a b")) {
                    val calls =
                        listOf<suspend () -> Unit>(
                            { facade.getRole("c-1", name) },
                            { facade.updateRole("c-1", name, rep) },
                            { facade.deleteRole("c-1", name) },
                        )
                    for (call in calls) assertEquals(legacy("role name"), assertFailsWith<KeycloakTransportException> { call() }.message)
                }
            }
            verify(exactly = 2) { role.update(rep) }
            verify(exactly = 2) { role.remove() }

            for (facade in listOf(UsersResource(users), UsersResource(users, URI("$base/users")) { user })) {
                assertEquals(1, facade.clientRoles("u-1", "c-1").size)
                facade.addClientRoles("u-1", "c-1", listOf(rep))
                facade.removeClientRoles("u-1", "c-1", listOf(rep))
                facade.deleteCredential("u-1", "k-1")
                for (id in listOf("a/b", "c;1", "100%", "a b")) {
                    val calls =
                        listOf<suspend () -> Unit>(
                            { facade.clientRoles("u-1", id) },
                            { facade.addClientRoles("u-1", id, listOf(rep)) },
                            { facade.removeClientRoles("u-1", id, listOf(rep)) },
                        )
                    for (call in calls) assertEquals(legacy("client id"), assertFailsWith<KeycloakTransportException> { call() }.message)
                    val credential = assertFailsWith<KeycloakTransportException> { facade.deleteCredential("u-1", id) }
                    assertEquals(legacy("credential id"), credential.message)
                }
            }
            verify(exactly = 2) { scope.add(listOf(rep)) }
            verify(exactly = 2) { scope.remove(listOf(rep)) }
            verify(exactly = 2) { user.removeCredential("k-1") }
            verify(exactly = 2) { user.removeCredential(any()) } // 거부한 값은 하나도 넘어가지 않았다
        }

    private fun legacy(what: String): String = "admin request failed: this facade was not built by AdminClient and cannot encode the $what"

    // AdminClient 가 만든 파사드의 가입 · 탈퇴 — admin-client 의 joinGroup(@PathParam) 을 부르지 않고, 두 조각 모두 SDK 가 인코딩한
    // `<사용자 조각>/groups/<그룹 조각>` 의 GroupMembership 으로 보낸다.
    @Test
    fun `join and leave group go through the SDK-built membership path`(): Unit =
        runTest {
            val users = mockk<org.keycloak.admin.client.resource.UsersResource>()
            val user = mockk<org.keycloak.admin.client.resource.UserResource>(relaxed = true)
            val membership = mockk<GroupMembership>(relaxed = true)
            val paths = mutableListOf<String>()
            val facade =
                UsersResource(
                    users,
                    URI("https://kc.example.com/admin/realms/r/users"),
                    { user },
                    { path ->
                        paths += path
                        membership
                    },
                    { error("no client role mapping path expected, got $it") },
                    { error("no credential path expected, got $it") },
                )

            facade.joinGroup("u 1", "g/1")
            facade.leaveGroup("u 1", "g/1")

            assertEquals(listOf("u%201/groups/g%2F1", "u%201/groups/g%2F1"), paths)
            verify { membership.join() }
            verify { membership.leave() }
            verify(exactly = 0) { user.joinGroup(any()) }
            verify(exactly = 0) { user.leaveGroup(any()) }
        }
}
