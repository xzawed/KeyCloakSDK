package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.adminPathSegment
import io.github.xzawed.keycloak.requireEncodableBody
import org.keycloak.admin.client.resource.RoleResource
import org.keycloak.representations.idm.RoleRepresentation

// Roles.kt — RolesResource: 공식 admin-client의 org.keycloak.admin.client.resource.RolesResource를
// 감싸며 모든 호출을 adminCall(AdminClient.kt)로 경계 변환한다(Java RolesResource 동형).
//
// 단일 역할(get · update · delete)은 RoleResource 이고 그 경로 조각은 Users.kt 머리 주석과 같다(묶음 w — 1.0.9 생성자로 만든 것은
// get(name)). delete 는 그 역할의 remove() 다 — 직접 `@PathParam` 메서드 deleteRole(name) 은 `/` 를 날것으로 보냈다. get()은 대상이
// 없으면 삼키지 않고 KeycloakAdminException.NotFound를 그대로 전파한다(UsersResource.get()과 동일한 정책).
public class RolesResource internal constructor(
    private val delegate: org.keycloak.admin.client.resource.RolesResource,
) {
    // 인코딩된 조각 하나가 가리키는 그 역할 — AdminClient 의 생성자만 준다(adminItems).
    private var items: ((String) -> RoleResource)? = null

    // AdminClient.roles() 의 생성자 — get · update · delete 가 그 역할을 인코딩된 조각 하나로 겨눈다.
    internal constructor(
        delegate: org.keycloak.admin.client.resource.RolesResource,
        items: (String) -> RoleResource,
    ) : this(delegate) {
        this.items = items
    }

    public suspend fun create(representation: RoleRepresentation) {
        requireEncodableBody(representation)
        adminCall { delegate.create(representation) }
    }

    public suspend fun get(name: String): RoleRepresentation {
        val segment = adminPathSegment(name)
        return adminRead { role(segment, name).toRepresentation() }
    }

    public suspend fun list(): List<RoleRepresentation> = adminReadList { delegate.list() }

    /**
     * Updates the role, addressed by its current name. Giving a new name in representation.name makes it a rename.
     *
     * ⚠️ Do not merge the path (name) and the body (representation) — merging them turns a rename into a silent no-op.
     */
    public suspend fun update(
        name: String,
        representation: RoleRepresentation,
    ) {
        val segment = adminPathSegment(name)
        requireEncodableBody(representation)
        adminCall { role(segment, name).update(representation) }
    }

    public suspend fun delete(name: String) {
        val segment = adminPathSegment(name)
        adminCall { role(segment, name).remove() }
    }

    // 그 역할 — [segment] 는 [name] 을 adminPathSegment 로 바꾼 것이다(Users.kt 머리 주석).
    private fun role(
        segment: String,
        name: String,
    ): RoleResource = items?.invoke(segment) ?: delegate.get(name)
}
