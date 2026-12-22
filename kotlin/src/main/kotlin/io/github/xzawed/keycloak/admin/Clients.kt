package io.github.xzawed.keycloak.admin

import io.github.xzawed.keycloak.adminPathSegment
import io.github.xzawed.keycloak.createdId
import io.github.xzawed.keycloak.legacyPathSegment
import io.github.xzawed.keycloak.requireEncodableBody
import org.keycloak.admin.client.resource.ClientResource
import org.keycloak.admin.client.resource.RoleResource
import org.keycloak.representations.idm.ClientRepresentation
import org.keycloak.representations.idm.CredentialRepresentation
import org.keycloak.representations.idm.RoleRepresentation
import java.net.URI

// Clients.kt — ClientsResource: 공식 admin-client의 org.keycloak.admin.client.resource.ClientsResource를
// 감싸며 모든 호출을 adminCall(AdminClient.kt)로 경계 변환한다(Java ClientsResource 동형).
//
// get()은 UsersResource.get()과 동일한 정책을 따른다: 대상이 없으면 KeycloakAdminException.NotFound를
// 그대로 전파한다. get · update · delete 의 경로 조각은 Users.kt 머리 주석과 같다(묶음 w).
public class ClientsResource internal constructor(
    private val delegate: org.keycloak.admin.client.resource.ClientsResource,
    // create 를 보내는 URL — clients 컬렉션(AdminClient.clients()). null 이면 아래 1.0.9 생성자로 만든 것이다(createdId.kt).
    private val collection: URI?,
) {
    // 인코딩된 조각 하나가 가리키는 그 클라이언트 — AdminClient 의 생성자만 준다(adminItems).
    private var items: ((String) -> ClientResource)? = null

    // 1.0.9 의 생성자 그대로 — Kotlin `internal` 이어도 생성자는 이름이 망글되지 않아 바이트코드에서 public 이고, 그래서 게시된
    // API 다(지우면 kotlin-ci 의 japicmp 가 CONSTRUCTOR_REMOVED 로 막는다). 보낸 URL 을 모르므로 create 는 이름 `clients` 로 판정한다.
    internal constructor(delegate: org.keycloak.admin.client.resource.ClientsResource) : this(delegate, null)

    // 한 클라이언트의 한 역할 — `<클라이언트 조각>/roles/<역할 조각>`. AdminClient 의 생성자만 준다.
    private var roleItems: ((String) -> RoleResource)? = null

    // 게시된 3 인자 생성자(바이트코드에서 public) — get · update · delete 가 그 클라이언트를 인코딩된 조각 하나로 겨눈다.
    internal constructor(
        delegate: org.keycloak.admin.client.resource.ClientsResource,
        collection: URI,
        items: (String) -> ClientResource,
    ) : this(delegate, collection) {
        this.items = items
    }

    // AdminClient.clients() 의 생성자 — 위 셋에 더해 역할 하나를 두 조각 모두 SDK 가 지은 경로로 겨눈다(Users.kt 의 같은 자리). 이것이
    // 아닌 생성자로 만든 파사드의 역할 이름은 admin-client 의 @PathParam 으로 가고 legacyPathSegment 를 지난다.
    internal constructor(
        delegate: org.keycloak.admin.client.resource.ClientsResource,
        collection: URI,
        items: (String) -> ClientResource,
        roleItems: (String) -> RoleResource,
    ) : this(delegate, collection, items) {
        this.roleItems = roleItems
    }

    /**
     * Creates a client and returns the new client's id — the one the response's Location header names, resolved against the
     * request URL (the last path segment, in the clients collection, percent-decoded as UTF-8), or the representation's own
     * non-empty `id` when it carries one (Keycloak stores that verbatim). Throws
     * [io.github.xzawed.keycloak.KeycloakAdminException] (500) when the Location names none.
     */
    public suspend fun create(representation: ClientRepresentation): String {
        requireEncodableBody(representation)
        return adminCall {
            val response = delegate.create(representation)
            try {
                createdId(response, collection, "clients", representation.id)
            } finally {
                response.close()
            }
        }
    }

    public suspend fun get(id: String): ClientRepresentation {
        val segment = adminPathSegment(id)
        return adminRead { client(segment, id).toRepresentation() }
    }

    public suspend fun findByClientId(clientId: String): List<ClientRepresentation> = adminReadList { delegate.findByClientId(clientId) }

    public suspend fun update(
        id: String,
        representation: ClientRepresentation,
    ) {
        val segment = adminPathSegment(id)
        requireEncodableBody(representation)
        adminCall { client(segment, id).update(representation) }
    }

    /**
     * Deletes the client through `ClientResource.remove()` — a void proxy method, so a 4xx/5xx throws a
     * [jakarta.ws.rs.WebApplicationException] that the [adminCall] boundary converts. It used to be
     * `ClientsResource.delete(id)`, a direct `@PathParam` method that sent a `/` in the id unencoded.
     */
    public suspend fun delete(id: String) {
        val segment = adminPathSegment(id)
        adminCall { client(segment, id).remove() }
    }

    /**
     * All roles of the client (`GET …/clients/{uuid}/roles`). [clientUuid] is the client's `id`, not its `clientId`, here and in
     * every method below.
     */
    public suspend fun roles(clientUuid: String): List<RoleRepresentation> {
        val segment = adminPathSegment(clientUuid)
        return adminReadList { client(segment, clientUuid).roles().list() }
    }

    /**
     * The client role with this name (`GET …/clients/{uuid}/roles/{name}`). A missing client or role throws
     * [io.github.xzawed.keycloak.KeycloakAdminException.NotFound].
     *
     * Both values go into the path as exactly one segment each — the admin-client's `roles().get(String)` is not used, because it
     * fills the name through a `@PathParam` that RESTEasy re-encodes.
     */
    public suspend fun getRole(
        clientUuid: String,
        name: String,
    ): RoleRepresentation {
        val role = role(clientUuid, name)
        return adminRead { role().toRepresentation() }
    }

    /**
     * Creates a role of the client (`POST …/clients/{uuid}/roles`); a name already taken throws
     * [io.github.xzawed.keycloak.KeycloakAdminException.Conflict].
     */
    public suspend fun createRole(
        clientUuid: String,
        representation: RoleRepresentation,
    ) {
        val segment = adminPathSegment(clientUuid)
        requireEncodableBody(representation)
        adminCall { client(segment, clientUuid).roles().create(representation) }
    }

    /**
     * Updates the client role addressed by its **current** name (`PUT …/clients/{uuid}/roles/{currentName}`). A new name in
     * `representation.name` makes it a rename — the path never comes from the representation.
     */
    public suspend fun updateRole(
        clientUuid: String,
        currentName: String,
        representation: RoleRepresentation,
    ) {
        val role = role(clientUuid, currentName)
        requireEncodableBody(representation)
        adminCall { role().update(representation) }
    }

    /** Deletes the client role with this name (`DELETE …/clients/{uuid}/roles/{name}`). */
    public suspend fun deleteRole(
        clientUuid: String,
        name: String,
    ) {
        val role = role(clientUuid, name)
        adminCall { role().remove() }
    }

    /**
     * The client's current secret (`GET …/clients/{uuid}/client-secret`), in the representation's `value`. The answer for a public
     * client has no value (`value` is null).
     */
    public suspend fun getSecret(clientUuid: String): CredentialRepresentation {
        val segment = adminPathSegment(clientUuid)
        return adminRead { client(segment, clientUuid).secret }
    }

    /**
     * Generates a new secret for the client and returns it (`POST …/clients/{uuid}/client-secret`, no body). ⚠️ The current secret
     * stops working at once. On a public client Keycloak still creates one.
     */
    public suspend fun regenerateSecret(clientUuid: String): CredentialRepresentation {
        val segment = adminPathSegment(clientUuid)
        return adminRead { client(segment, clientUuid).generateNewSecret() }
    }

    // 그 클라이언트의 그 역할 — 두 값의 판정은 지금(요청 전), 프록시는 불릴 때 짓는다.
    private fun role(
        clientUuid: String,
        name: String,
    ): () -> RoleResource {
        val clientSegment = adminPathSegment(clientUuid)
        val roles = roleItems
        if (roles != null) {
            val path = "$clientSegment/roles/${adminPathSegment(name)}"
            return { roles(path) }
        }
        val roleName = legacyPathSegment(name, "role name")
        return { client(clientSegment, clientUuid).roles().get(roleName) }
    }

    // 그 클라이언트 — [segment] 는 [id] 를 adminPathSegment 로 바꾼 것이다(Users.kt 머리 주석).
    private fun client(
        segment: String,
        id: String,
    ): ClientResource = items?.invoke(segment) ?: delegate.get(id)
}
