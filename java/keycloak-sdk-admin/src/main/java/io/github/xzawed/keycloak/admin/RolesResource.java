package io.github.xzawed.keycloak.admin;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.keycloak.admin.client.resource.RoleResource;
import org.keycloak.representations.idm.RoleRepresentation;

/**
 * {@code roles()} resource facade (WBS 4.6). Wraps the official admin-client's
 * {@link org.keycloak.admin.client.resource.RolesResource} and converts every call at the boundary through
 * {@link AdminExceptions#call}/{@link AdminExceptions#run}.
 *
 * <p>A single role ({@link #get(String)} · {@link #update} · {@link #delete(String)}) is a {@code RoleResource} addressed
 * by its name as exactly one path segment ({@link AdminPath#segment} · {@link AdminPath#items}) — not the admin-client's
 * {@code get(String)} / {@code deleteRole(String)}, whose {@code @PathParam} re-encodes it (and, for
 * {@code deleteRole}, sent a {@code /} unencoded). {@link #get(String)} follows the same policy as
 * {@link UsersResource#get(String)}: if the target does not exist, it propagates
 * {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException}.
 */
public final class RolesResource {

  private final org.keycloak.admin.client.resource.RolesResource delegate;
  /** One role, addressed by an encoded path segment ({@link AdminPath#items}). */
  private final Function<String, RoleResource> items;

  RolesResource(org.keycloak.admin.client.resource.RolesResource delegate, Function<String, RoleResource> items) {
    this.delegate = delegate;
    this.items = items;
  }

  public void create(RoleRepresentation representation) {
    EncodableBody.require(representation);
    AdminExceptions.run(() -> delegate.create(representation));
  }

  /**
   * The realm role with this name.
   *
   * <p>The returned {@code Optional} is <b>never empty</b>: a missing role throws
   * {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException} (HTTP 404). The {@code Optional} return
   * type is kept for compatibility until 2.0.
   */
  public Optional<RoleRepresentation> get(String name) {
    String segment = AdminPath.segment(name);
    return Optional.of(AdminExceptions.read(() -> items.apply(segment).toRepresentation()));
  }

  public List<RoleRepresentation> list() {
    return AdminExceptions.readList(delegate::list);
  }

  /**
   * Updates the role, addressed by its current name. Giving a new name in {@code representation.name} makes it
   * a rename.
   *
   * <p>⚠️ Do not merge the path ({@code name}) and the body ({@code representation}).
   */
  public void update(String name, RoleRepresentation representation) {
    String segment = AdminPath.segment(name);
    EncodableBody.require(representation);
    AdminExceptions.run(() -> items.apply(segment).update(representation));
  }

  public void delete(String name) {
    String segment = AdminPath.segment(name);
    AdminExceptions.run(() -> items.apply(segment).remove());
  }
}
