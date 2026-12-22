package io.github.xzawed.keycloak.admin;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.keycloak.admin.client.resource.GroupResource;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * {@code groups()} resource facade (WBS 4.7). Wraps the official admin-client's
 * {@link org.keycloak.admin.client.resource.GroupsResource} and converts every call at the boundary through
 * {@link AdminExceptions#call}/{@link AdminExceptions#run}.
 *
 * <p>⚠️ API deviation: the creation method is named {@code add(GroupRepresentation)}, not {@code create}. A single
 * group ({@link #get(String)} · {@link #update} · {@link #delete(String)}) is a {@code GroupResource} addressed by the id
 * as exactly one path segment ({@link AdminPath#segment} · {@link AdminPath#items}) — not the admin-client's
 * {@code group(String)}, whose {@code @PathParam} re-encodes it. {@link #get(String)} follows the same policy as
 * {@link UsersResource#get(String)}: if the target does not exist, it propagates
 * {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException}.
 */
public final class GroupsResource {

  private final org.keycloak.admin.client.resource.GroupsResource delegate;
  /** The URL a create is sent to — the groups collection ({@link AdminClient#groups()}). */
  private final URI collection;
  /** One group, addressed by an encoded path segment ({@link AdminPath#items}). */
  private final Function<String, GroupResource> items;

  GroupsResource(org.keycloak.admin.client.resource.GroupsResource delegate, URI collection,
                 Function<String, GroupResource> items) {
    this.delegate = delegate;
    this.collection = collection;
    this.items = items;
  }

  /**
   * Creates a group and returns the new group's id — the one the response's {@code Location} header names, resolved
   * against the request URL (the last path segment, in the groups collection, percent-decoded as UTF-8); null when it
   * names none ({@link CreatedIds}). The representation's own {@code id} is not the answer — Keycloak does not store a
   * sent one.
   */
  public String create(GroupRepresentation representation) {
    EncodableBody.require(representation);
    return AdminExceptions.call(() -> {
      try (jakarta.ws.rs.core.Response r = delegate.add(representation)) {
        return CreatedIds.of(r, collection);
      }
    });
  }

  /**
   * The group with this id.
   *
   * <p>The returned {@code Optional} is <b>never empty</b>: a missing id throws
   * {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException} (HTTP 404). The {@code Optional} return
   * type is kept for compatibility until 2.0.
   */
  public Optional<GroupRepresentation> get(String id) {
    String segment = AdminPath.segment(id);
    return Optional.of(AdminExceptions.read(() -> items.apply(segment).toRepresentation()));
  }

  public List<GroupRepresentation> list(int first, int max) {
    return AdminExceptions.readList(() -> delegate.groups(first, max));
  }

  /**
   * Updates the group, addressed by id. Giving a new name in {@code representation.name} makes it a rename.
   *
   * <p>⚠️ Do not merge the path ({@code id}) and the body ({@code representation}).
   */
  public void update(String id, GroupRepresentation representation) {
    String segment = AdminPath.segment(id);
    EncodableBody.require(representation);
    AdminExceptions.run(() -> items.apply(segment).update(representation));
  }

  public void delete(String id) {
    String segment = AdminPath.segment(id);
    AdminExceptions.run(() -> items.apply(segment).remove());
  }

  /**
   * The group's direct members, one page ({@code GET …/groups/{id}/members?first=&max=}). A missing group throws
   * {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException}.
   */
  public List<UserRepresentation> members(String groupId, int first, int max) {
    String segment = AdminPath.segment(groupId);
    return AdminExceptions.readList(() -> items.apply(segment).members(first, max));
  }
}
