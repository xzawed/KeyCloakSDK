package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.adminPathSegment
import io.github.xzawed.keycloak.createdId
import io.github.xzawed.keycloak.requireEncodableBody
import org.keycloak.admin.client.resource.GroupResource
import org.keycloak.representations.idm.GroupRepresentation
import org.keycloak.representations.idm.UserRepresentation
import java.net.URI

// Groups.kt — GroupsResource: 공식 admin-client의 org.keycloak.admin.client.resource.GroupsResource를
// 감싸며 모든 호출을 adminCall(AdminClient.kt)로 경계 변환한다(Java GroupsResource 동형).
//
// ⚠️ API 편차(Java와 동일): 생성 메서드명은 create가 아니라 add(GroupRepresentation)이다. 단일 그룹(get · update ·
// delete)은 GroupResource 이고 그 경로 조각은 Users.kt 머리 주석과 같다(묶음 w — 1.0.9 생성자로 만든 것은 group(id)).
// get()은 대상이 없으면 삼키지 않고 KeycloakAdminException.NotFound를 그대로 전파한다
// (UsersResource.get()과 동일한 정책).
public class GroupsResource internal constructor(
    private val delegate: org.keycloak.admin.client.resource.GroupsResource,
    // create 를 보내는 URL — groups 컬렉션(AdminClient.groups()). null 이면 아래 1.0.9 생성자로 만든 것이다(createdId.kt).
    private val collection: URI?,
) {
    // 인코딩된 조각 하나가 가리키는 그 그룹 — AdminClient 의 생성자만 준다(adminItems).
    private var items: ((String) -> GroupResource)? = null

    // 1.0.9 의 생성자 그대로 — 바이트코드에서 public 인 게시된 API 다(Clients.kt 의 같은 자리). create 는 이름 `groups` 로 판정한다.
    internal constructor(delegate: org.keycloak.admin.client.resource.GroupsResource) : this(delegate, null)

    // AdminClient.groups() 의 생성자 — get · update · delete 가 그 그룹을 인코딩된 조각 하나로 겨눈다.
    internal constructor(
        delegate: org.keycloak.admin.client.resource.GroupsResource,
        collection: URI,
        items: (String) -> GroupResource,
    ) : this(delegate, collection) {
        this.items = items
    }

    /**
     * Creates a group and returns the new group's id — the one the response's Location header names, resolved against the
     * request URL (the last path segment, in the groups collection, percent-decoded as UTF-8). Throws
     * [io.github.xzawed.keycloak.KeycloakAdminException] (500) when it names none. The representation's own `id` is not the
     * answer — Keycloak does not store a sent one.
     */
    public suspend fun create(representation: GroupRepresentation): String {
        requireEncodableBody(representation)
        return adminCall {
            val response = delegate.add(representation)
            try {
                createdId(response, collection, "groups")
            } finally {
                response.close()
            }
        }
    }

    public suspend fun get(id: String): GroupRepresentation {
        val segment = adminPathSegment(id)
        return adminRead { group(segment, id).toRepresentation() }
    }

    public suspend fun list(
        first: Int,
        max: Int,
    ): List<GroupRepresentation> = adminReadList { delegate.groups(first, max) }

    /**
     * Updates the group, addressed by id. Giving a new name in representation.name makes it a rename.
     *
     * ⚠️ Do not merge the path (id) and the body (representation) — merging them turns a rename into a silent no-op.
     */
    public suspend fun update(
        id: String,
        representation: GroupRepresentation,
    ) {
        val segment = adminPathSegment(id)
        requireEncodableBody(representation)
        adminCall { group(segment, id).update(representation) }
    }

    public suspend fun delete(id: String) {
        val segment = adminPathSegment(id)
        adminCall { group(segment, id).remove() }
    }

    /**
     * The group's direct members, one page (`GET …/groups/{id}/members?first=&max=`). A missing group throws
     * [io.github.xzawed.keycloak.KeycloakAdminException.NotFound].
     */
    public suspend fun members(
        groupId: String,
        first: Int,
        max: Int,
    ): List<UserRepresentation> {
        val segment = adminPathSegment(groupId)
        return adminReadList { group(segment, groupId).members(first, max) }
    }

    // 그 그룹 — [segment] 는 [id] 를 adminPathSegment 로 바꾼 것이다(Users.kt 머리 주석).
    private fun group(
        segment: String,
        id: String,
    ): GroupResource = items?.invoke(segment) ?: delegate.group(id)
}
