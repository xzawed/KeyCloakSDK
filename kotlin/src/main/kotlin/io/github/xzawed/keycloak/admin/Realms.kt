package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.adminPathSegment
import io.github.xzawed.keycloak.requireEncodableBody
import org.keycloak.admin.client.resource.RealmResource
import org.keycloak.representations.idm.RealmRepresentation

// Realms.kt — RealmsResource: 공식 admin-client의 org.keycloak.admin.client.resource.RealmsResource를
// 감싸며 모든 호출을 adminCall(AdminClient.kt)로 경계 변환한다(Java RealmsResource 동형).
//
// ⚠️ API 편차(Java와 동일): RealmsResource에는 get(String)/delete(String)가 직접 존재하지 않는다
// (create(RealmRepresentation)만 있고 반환 타입도 void). 개별 렐름 조회/수정/삭제는 `/admin/realms/<이름>` 의
// RealmResource 의 toRepresentation()/update()/remove()다 — 그 경로 조각은 Users.kt 머리 주석과 같다(묶음 w — 1.0.9 생성자로
// 만든 것은 realm(name)). get()은 대상이 없으면 삼키지 않고 KeycloakAdminException.NotFound를 그대로 전파한다
// (UsersResource.get()과 동일한 정책).
public class RealmsResource internal constructor(
    private val delegate: org.keycloak.admin.client.resource.RealmsResource,
) {
    // 인코딩된 조각 하나가 가리키는 그 realm — AdminClient 의 생성자만 준다(adminItems).
    private var items: ((String) -> RealmResource)? = null

    // AdminClient.realms() 의 생성자 — get · update · delete 가 그 realm 을 인코딩된 조각 하나로 겨눈다.
    internal constructor(
        delegate: org.keycloak.admin.client.resource.RealmsResource,
        items: (String) -> RealmResource,
    ) : this(delegate) {
        this.items = items
    }

    public suspend fun create(representation: RealmRepresentation) {
        requireEncodableBody(representation)
        adminCall { delegate.create(representation) }
    }

    public suspend fun get(realmName: String): RealmRepresentation {
        val segment = adminPathSegment(realmName)
        return adminRead { realm(segment, realmName).toRepresentation() }
    }

    /** Only the realms the calling service account can see come back (usually its own realm). */
    public suspend fun list(): List<RealmRepresentation> = adminReadList { delegate.findAll() }

    /**
     * Updates the realm, addressed by its current name. Giving a new name in representation.realm makes it a rename.
     *
     * ⚠️ Do not merge the path (realmName) and the body (representation) — merging them turns a rename into a silent no-op.
     */
    public suspend fun update(
        realmName: String,
        representation: RealmRepresentation,
    ) {
        val segment = adminPathSegment(realmName)
        requireEncodableBody(representation)
        adminCall { realm(segment, realmName).update(representation) }
    }

    public suspend fun delete(realmName: String) {
        val segment = adminPathSegment(realmName)
        adminCall { realm(segment, realmName).remove() }
    }

    // 그 realm — [segment] 는 [realmName] 을 adminPathSegment 로 바꾼 것이다(Users.kt 머리 주석).
    private fun realm(
        segment: String,
        realmName: String,
    ): RealmResource = items?.invoke(segment) ?: delegate.realm(realmName)
}
