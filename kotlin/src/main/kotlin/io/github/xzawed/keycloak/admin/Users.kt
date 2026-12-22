package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.KeycloakAdminException
import io.github.xzawed.keycloak.KeycloakTransportException
import io.github.xzawed.keycloak.adminPathSegment
import io.github.xzawed.keycloak.createdId
import io.github.xzawed.keycloak.requireEncodableBody
import org.keycloak.admin.client.resource.UserResource
import org.keycloak.representations.idm.GroupRepresentation
import org.keycloak.representations.idm.RoleRepresentation
import org.keycloak.representations.idm.UserRepresentation
import java.net.URI

private const val LEGACY_GROUP_SEGMENT =
    "admin request failed: this facade was not built by AdminClient and cannot encode the group id"

// Users.kt — UsersResource: 공식 admin-client의 org.keycloak.admin.client.resource.UsersResource를
// 감싸며 모든 호출을 adminCall(AdminClient.kt)로 경계 변환한다(Java UsersResource 동형). 모델 타입은
// admin-client의 UserRepresentation을 그대로 노출한다(§4 문서화된 은닉성 예외).
//
// get()은 대상이 없으면 삼키지 않고 KeycloakAdminException.NotFound를 그대로 전파한다(Java의
// Optional.of(...) 래핑은 항상 non-empty라 사실상 무의미한 관용이었다 — Kotlin은 값을 직접 반환한다).
//
// get · update · delete 는 id 를 경로 조각 하나로 넣는다(adminPathSegment — `.` · `..` 는 요청 전 거부, 묶음 w). AdminClient 가 만든
// 파사드는 그 조각에 겨눈 프록시로 간다(adminItems). 1.0.9 생성자로 만든 것(items 없음)은 admin-client 의 하위 자원 로케이터
// `get(id)` 로 간다 — 값을 그대로 넘기고 RESTEasy 가 인코딩한다(sub-delims · `:` `@` 는 날것 — 그 생성자는 그 밖의 길이 없다).
public class UsersResource internal constructor(
    private val delegate: org.keycloak.admin.client.resource.UsersResource,
    // create 를 보내는 URL — users 컬렉션(AdminClient.users()). null 이면 아래 1.0.9 생성자로 만든 것이다(createdId.kt).
    private val collection: URI?,
) {
    // 인코딩된 조각 하나가 가리키는 그 사용자 — AdminClient 의 생성자만 준다(adminItems).
    private var items: ((String) -> UserResource)? = null

    // 1.0.9 의 생성자 그대로 — 바이트코드에서 public 인 게시된 API 다(Clients.kt 의 같은 자리). create 는 이름 `users` 로 판정한다.
    internal constructor(delegate: org.keycloak.admin.client.resource.UsersResource) : this(delegate, null)

    // AdminClient.users() 의 생성자 — get · update · delete 가 그 사용자를 인코딩된 조각 하나로 겨눈다.
    internal constructor(
        delegate: org.keycloak.admin.client.resource.UsersResource,
        collection: URI,
        items: (String) -> UserResource,
    ) : this(delegate, collection) {
        this.items = items
    }

    // 한 사용자의 한 그룹 가입 — `<사용자 조각>/groups/<그룹 조각>` 에 겨눈 GroupMembership(adminItems). AdminClient 의 생성자만 준다.
    private var memberships: ((String) -> GroupMembership)? = null

    // AdminClient.users() 의 생성자 — 위 셋에 더해 joinGroup · leaveGroup 이 두 조각을 SDK 가 지은 경로로 보낸다. 위의 3 인자 생성자는
    // 바이트코드에서 public 인 게시된 API 라 그대로 둔다(그것으로 만든 파사드의 가입 · 탈퇴는 아래 user(…) 의 joinGroup · leaveGroup 이다).
    internal constructor(
        delegate: org.keycloak.admin.client.resource.UsersResource,
        collection: URI,
        items: (String) -> UserResource,
        memberships: (String) -> GroupMembership,
    ) : this(delegate, collection, items) {
        this.memberships = memberships
    }

    /**
     * Creates a user and returns the new user's id — the one the response's Location header names, resolved against the
     * request URL (the last path segment, in the users collection, percent-decoded as UTF-8). Throws
     * [io.github.xzawed.keycloak.KeycloakAdminException] (500) when it names none. The representation's own `id` is not the
     * answer — Keycloak does not store a sent one.
     */
    public suspend fun create(representation: UserRepresentation): String {
        requireEncodableBody(representation)
        return adminCall {
            val response = delegate.create(representation)
            try {
                createdId(response, collection, "users")
            } finally {
                response.close()
            }
        }
    }

    public suspend fun get(id: String): UserRepresentation {
        val segment = adminPathSegment(id)
        return adminRead { user(segment, id).toRepresentation() }
    }

    /**
     * Searches users whose username, email, first or last name **contains** [username] (Keycloak's `search` parameter —
     * a substring match), on the page [first]/[max]. For the one user with exactly this username, use [findByUsername].
     */
    public suspend fun search(
        username: String,
        first: Int,
        max: Int,
    ): List<UserRepresentation> = adminReadList { delegate.search(username, first, max) }

    /**
     * Gets the user whose username is exactly [username] (`exact=true`), or `null` when there is none. Keycloak keeps
     * usernames unique within a realm, so the answer is zero or one user; it still asks for two (`first=0&max=2`) so that
     * a broken invariant is seen rather than truncated — two matches throw [io.github.xzawed.keycloak.KeycloakAdminException.Conflict]
     * (409) instead of returning the first. Errors are translated like [search].
     */
    public suspend fun findByUsername(username: String): UserRepresentation? {
        val found = adminReadList { delegate.search(username, null, null, null, 0, 2, null, null, true) }
        if (found.size > 1) {
            throw KeycloakAdminException.Conflict(409, "more than one user has this exact username")
        }
        return found.firstOrNull()
    }

    public suspend fun update(
        id: String,
        representation: UserRepresentation,
    ) {
        val segment = adminPathSegment(id)
        requireEncodableBody(representation)
        adminCall { user(segment, id).update(representation) }
    }

    /**
     * Deletes the user through `UserResource.remove()` — a void proxy method, so a 4xx/5xx throws a
     * [jakarta.ws.rs.WebApplicationException] that the [adminCall] boundary converts (the same path as groups and realms). It
     * used to be `UsersResource.delete(id)`, a direct `@PathParam` method that sent a `/` in the id unencoded.
     */
    public suspend fun delete(id: String) {
        val segment = adminPathSegment(id)
        adminCall { user(segment, id).remove() }
    }

    /**
     * The realm roles mapped **directly** to the user (`GET …/users/{id}/role-mappings/realm`) — not the effective set: roles
     * reached only through a composite role or a group are not in it. A missing user throws
     * [io.github.xzawed.keycloak.KeycloakAdminException.NotFound].
     */
    public suspend fun realmRoles(userId: String): List<RoleRepresentation> {
        val segment = adminPathSegment(userId)
        return adminReadList { user(segment, userId).roles().realmLevel().listAll() }
    }

    /**
     * Maps these realm roles to the user (`POST …/users/{id}/role-mappings/realm`, the list as the body). Pass the
     * representations as [RolesResource.get] returns them (they carry both `id` and `name`); the SDK does not look roles up by
     * name.
     */
    public suspend fun addRealmRoles(
        userId: String,
        roles: List<RoleRepresentation>,
    ) {
        val segment = adminPathSegment(userId)
        requireEncodableBody(roles)
        adminCall { user(segment, userId).roles().realmLevel().add(roles) }
    }

    /** Removes these realm-role mappings from the user (`DELETE …/users/{id}/role-mappings/realm`, the list as the body). */
    public suspend fun removeRealmRoles(
        userId: String,
        roles: List<RoleRepresentation>,
    ) {
        val segment = adminPathSegment(userId)
        requireEncodableBody(roles)
        adminCall { user(segment, userId).roles().realmLevel().remove(roles) }
    }

    /** The groups the user is a member of, one page (`GET …/users/{id}/groups?first=&max=`). */
    public suspend fun groups(
        userId: String,
        first: Int,
        max: Int,
    ): List<GroupRepresentation> {
        val segment = adminPathSegment(userId)
        return adminReadList { user(segment, userId).groups(first, max) }
    }

    /**
     * Adds the user to the group (`PUT …/users/{id}/groups/{groupId}`). Both ids go into the path as exactly one segment each —
     * the admin-client's `joinGroup(String)` is not used, because it fills the group id through a `@PathParam` that RESTEasy
     * re-encodes.
     */
    public suspend fun joinGroup(
        userId: String,
        groupId: String,
    ) {
        val userSegment = adminPathSegment(userId)
        val groupSegment = legacyGroupSegment(groupId)
        val membership = memberships
        adminCall {
            if (membership != null) {
                membership("$userSegment/groups/$groupSegment").join()
            } else {
                user(userSegment, userId).joinGroup(groupId)
            }
        }
    }

    /** Removes the user from the group (`DELETE …/users/{id}/groups/{groupId}`); the path is built as for [joinGroup]. */
    public suspend fun leaveGroup(
        userId: String,
        groupId: String,
    ) {
        val userSegment = adminPathSegment(userId)
        val groupSegment = legacyGroupSegment(groupId)
        val membership = memberships
        adminCall {
            if (membership != null) {
                membership("$userSegment/groups/$groupSegment").leave()
            } else {
                user(userSegment, userId).leaveGroup(groupId)
            }
        }
    }

    // groupId 의 조각. AdminClient 가 만들지 않은 파사드(가입 경로 함수 없음)는 groupId 를 admin-client 의 @PathParam 에 넘기고, 그
    // 인코딩은 SDK 규칙이 아니다(`/` 가 그대로 나가 조각이 둘이 된다 · Grok 레그) — 인코딩이 값을 바꾸면 요청 전에 거부한다.
    private fun legacyGroupSegment(groupId: String): String {
        val segment = adminPathSegment(groupId)
        if (memberships == null && segment != groupId) throw KeycloakTransportException(LEGACY_GROUP_SEGMENT)
        return segment
    }

    // 그 사용자 — [segment] 는 [id] 를 adminPathSegment 로 바꾼 것이다(위 머리 주석).
    private fun user(
        segment: String,
        id: String,
    ): UserResource = items?.invoke(segment) ?: delegate.get(id)
}
