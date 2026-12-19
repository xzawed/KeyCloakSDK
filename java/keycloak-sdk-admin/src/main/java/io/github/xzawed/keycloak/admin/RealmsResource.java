package io.github.xzawed.keycloak.admin;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;

/**
 * {@code realms()} resource facade (WBS 4.5). Wraps the official admin-client's
 * {@link org.keycloak.admin.client.resource.RealmsResource} and converts every call at the boundary through
 * {@link AdminExceptions#call}/{@link AdminExceptions#run}.
 *
 * <p>⚠️ API deviation: {@code RealmsResource} has no {@code get(String)}/{@code delete(String)} directly
 * (it only has {@code create(RealmRepresentation)}, and its return type is {@code void}, not {@code Response}).
 * Looking up/updating/deleting an individual realm is {@code RealmResource.toRepresentation()}/{@code update}/{@code remove()}
 * on {@code /admin/realms/<name>}, the name as exactly one path segment ({@link AdminPath#segment} ·
 * {@link AdminPath#items}) — not the admin-client's {@code realm(String)}, whose {@code @PathParam} re-encodes it.
 * {@link #get(String)} follows the same policy as {@link UsersResource#get(String)}: if the target does not
 * exist, it propagates {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException}.
 */
public final class RealmsResource {

  private final org.keycloak.admin.client.resource.RealmsResource delegate;
  /** One realm, addressed by an encoded path segment ({@link AdminPath#items}). */
  private final Function<String, RealmResource> items;

  RealmsResource(org.keycloak.admin.client.resource.RealmsResource delegate, Function<String, RealmResource> items) {
    this.delegate = delegate;
    this.items = items;
  }

  public void create(RealmRepresentation representation) {
    EncodableBody.require(representation);
    AdminExceptions.run(() -> delegate.create(representation));
  }

  /**
   * The realm with this name.
   *
   * <p>The returned {@code Optional} is <b>never empty</b>: a missing realm throws
   * {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException} (HTTP 404). The {@code Optional} return
   * type is kept for compatibility until 2.0.
   */
  public Optional<RealmRepresentation> get(String realmName) {
    String segment = AdminPath.segment(realmName);
    return Optional.of(AdminExceptions.read(() -> items.apply(segment).toRepresentation()));
  }

  /**
   * All realms the caller can see. A service account usually sees only its own realm — do not assume all realms.
   */
  public List<RealmRepresentation> list() {
    return AdminExceptions.readList(delegate::findAll);
  }

  /**
   * Updates the realm, addressed by its current name. Giving a new name in {@code representation.realm} makes it
   * a rename.
   *
   * <p>⚠️ Do not merge the path ({@code realmName}) and the body ({@code representation}) — merging them turns a
   * rename into a silent no-op.
   */
  public void update(String realmName, RealmRepresentation representation) {
    String segment = AdminPath.segment(realmName);
    EncodableBody.require(representation);
    AdminExceptions.run(() -> items.apply(segment).update(representation));
  }

  public void delete(String realmName) {
    String segment = AdminPath.segment(realmName);
    AdminExceptions.run(() -> items.apply(segment).remove());
  }
}
