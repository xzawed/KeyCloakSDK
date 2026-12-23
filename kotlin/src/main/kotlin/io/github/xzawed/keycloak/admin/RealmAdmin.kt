package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.adminItems
import jakarta.ws.rs.core.UriBuilder
import org.keycloak.admin.client.Keycloak
import org.keycloak.admin.client.resource.ClientResource
import org.keycloak.admin.client.resource.GroupResource
import org.keycloak.admin.client.resource.RoleResource
import org.keycloak.admin.client.resource.RoleScopeResource
import org.keycloak.admin.client.resource.UserResource
import java.net.URI

/**
 * The realm-bound resources of one realm — what [AdminClient.forRealm] returns (isomorphic with Java `RealmAdmin`). Only the
 * realm in the request path differs from the [AdminClient] it came from: the token is still the one obtained in the configured
 * realm with the configured client, and the connection pool, timeouts, limits and exceptions are the same. It holds nothing to
 * close — closing the [AdminClient] ends it too. The realm collection ([AdminClient.realms]) and [AdminClient.raw] are not bound
 * to a realm, so they stay on the [AdminClient].
 *
 * Pass a realm name your application chose, never one taken from a request — see [AdminClient.forRealm].
 */
public class RealmAdmin internal constructor(
    private val keycloak: Keycloak,
    private val serverUrl: String,
    private val realm: String,
) {
    // 자원 조립은 여기 하나다 — AdminClient 자신의 접근자도 설정된 realm 의 이것을 쓴다. `realm` 은 설정의 규칙
    // (ConfigRules.requireRealm)을 지난 값이다 — 여기서 다시 보지 않는다.

    /** User CRUD facade of this realm. */
    public fun users(): UsersResource {
        val users = collection("users")
        return UsersResource(
            keycloak.realm(realm).users(),
            users,
            adminItems(keycloak, users, UserResource::class.java),
            adminItems(keycloak, users, GroupMembership::class.java),
            adminItems(keycloak, users, RoleScopeResource::class.java),
            adminItems(keycloak, users, UserCredential::class.java),
        )
    }

    /** Client CRUD facade of this realm. */
    public fun clients(): ClientsResource {
        val clients = collection("clients")
        return ClientsResource(
            keycloak.realm(realm).clients(),
            clients,
            adminItems(keycloak, clients, ClientResource::class.java),
            adminItems(keycloak, clients, RoleResource::class.java),
        )
    }

    /** Role CRUD facade of this realm. */
    public fun roles(): RolesResource =
        RolesResource(keycloak.realm(realm).roles(), adminItems(keycloak, collection("roles"), RoleResource::class.java))

    /** Group CRUD facade of this realm. */
    public fun groups(): GroupsResource {
        val groups = collection("groups")
        return GroupsResource(keycloak.realm(realm).groups(), groups, adminItems(keycloak, groups, GroupResource::class.java))
    }

    // `{serverUrl}/admin/realms/{realm}/{name}` — 그 컬렉션의 create 가 가는 URL, admin-client 의 프록시가 짓는 그대로(그
    // RealmsResource 경로 · 인코딩된 조각 하나인 realm · 컬렉션). create 는 답의 Location 을 이것에 대해 풀고(createdId.kt — Java 동형),
    // 한 자원은 이것에 인코딩된 조각 하나를 붙인 것이다(adminItems).
    private fun collection(name: String): URI =
        UriBuilder
            .fromUri(serverUrl)
            .path("/admin/realms/{realm}")
            .path(name)
            .build(realm)
}
