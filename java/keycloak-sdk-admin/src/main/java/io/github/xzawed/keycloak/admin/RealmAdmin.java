package io.github.xzawed.keycloak.admin;

import jakarta.ws.rs.core.UriBuilder;
import java.net.URI;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.ClientResource;
import org.keycloak.admin.client.resource.GroupResource;
import org.keycloak.admin.client.resource.RoleResource;
import org.keycloak.admin.client.resource.RoleScopeResource;
import org.keycloak.admin.client.resource.UserResource;

/**
 * The realm-bound resources of one realm — what {@link AdminClient#forRealm(String)} returns. Only the realm in the request
 * path differs from the {@link AdminClient} it came from: the token is still the one obtained in the configured realm with
 * the configured client, and the connection pool, timeouts, limits and exceptions are the same. It holds nothing to close —
 * closing the {@link AdminClient} ends it too. The realm collection ({@link AdminClient#realms()}) and
 * {@link AdminClient#raw()} are not bound to a realm, so they stay on the {@link AdminClient}.
 *
 * <p>⚠️ Pass a realm name your application chose, never one taken from a request — see {@link AdminClient#forRealm(String)}.
 */
public final class RealmAdmin {

  // 자원 조립은 여기 하나다 — AdminClient 자신의 접근자도 설정된 realm 의 이것을 쓴다.
  private final Keycloak keycloak;
  private final String serverUrl;
  private final String realm;

  /** {@code realm} 은 설정의 규칙을 지난 값이다({@code KeycloakConfig.Builder#build}) — 여기서 다시 보지 않는다. */
  RealmAdmin(Keycloak keycloak, String serverUrl, String realm) {
    this.keycloak = keycloak;
    this.serverUrl = serverUrl;
    this.realm = realm;
  }

  /** User CRUD facade of this realm. */
  public UsersResource users() {
    URI users = collection("users");
    return new UsersResource(keycloak.realm(realm).users(), users,
        AdminPath.items(keycloak, users, UserResource.class), AdminPath.items(keycloak, users, GroupMembership.class),
        AdminPath.items(keycloak, users, RoleScopeResource.class), AdminPath.items(keycloak, users, UserCredential.class));
  }

  /** Client CRUD facade of this realm. */
  public ClientsResource clients() {
    URI clients = collection("clients");
    return new ClientsResource(keycloak.realm(realm).clients(), clients,
        AdminPath.items(keycloak, clients, ClientResource.class), AdminPath.items(keycloak, clients, RoleResource.class));
  }

  /** Role CRUD facade of this realm. */
  public RolesResource roles() {
    return new RolesResource(keycloak.realm(realm).roles(),
        AdminPath.items(keycloak, collection("roles"), RoleResource.class));
  }

  /** Group CRUD facade of this realm. */
  public GroupsResource groups() {
    URI groups = collection("groups");
    return new GroupsResource(keycloak.realm(realm).groups(), groups,
        AdminPath.items(keycloak, groups, GroupResource.class));
  }

  /**
   * {@code {serverUrl}/admin/realms/{realm}/{name}} — the URL a create of that collection is sent to, built the way the
   * admin-client's proxy builds it (its {@code RealmsResource} path, the realm as one encoded segment, the collection). A
   * create resolves its answer's {@code Location} against it ({@link CreatedIds}); a single item is that URL plus one
   * encoded segment ({@link AdminPath#items}).
   */
  private URI collection(String name) {
    return UriBuilder.fromUri(serverUrl).path("/admin/realms/{realm}").path(name).build(realm);
  }
}
