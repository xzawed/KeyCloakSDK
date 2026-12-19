package io.github.xzawed.keycloak.admin;

import io.github.xzawed.keycloak.core.exception.KeycloakConflictException;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * {@code users()} resource facade (WBS 4.3). Wraps the official admin-client's
 * {@link org.keycloak.admin.client.resource.UsersResource} and converts every call at the boundary through
 * {@link AdminExceptions#call}/{@link AdminExceptions#run}.
 * The model type is admin-client's {@link UserRepresentation}, used as-is (idiomatic facade).
 *
 * <p>{@link #get(String)} · {@link #update} · {@link #delete(String)} put the id into the path as exactly one segment
 * ({@link AdminPath#segment} — {@code .} and {@code ..} are refused before any request) and address that user through
 * {@link AdminPath#items}, not through the admin-client's {@code @PathParam}.
 *
 * <p>When the target does not exist, {@link #get(String)} does not swallow that into {@code Optional.empty()}; it
 * propagates {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException} as-is —
 * {@code Optional} is the return type for cases where a value may be absent without an exception, and this
 * resource has no such path.
 */
public final class UsersResource {

  private final org.keycloak.admin.client.resource.UsersResource delegate;
  /** The URL a create is sent to — the users collection ({@link AdminClient#users()}). */
  private final URI collection;
  /** One user, addressed by an encoded path segment ({@link AdminPath#items}). */
  private final Function<String, UserResource> items;

  UsersResource(org.keycloak.admin.client.resource.UsersResource delegate, URI collection,
                Function<String, UserResource> items) {
    this.delegate = delegate;
    this.collection = collection;
    this.items = items;
  }

  /**
   * Creates a user and returns the new user's id — the one the response's {@code Location} header names, resolved against
   * the request URL (the last path segment, in the users collection, percent-decoded as UTF-8); null when it names none
   * ({@link CreatedIds}). The representation's own {@code id} is not the answer — Keycloak does not store a sent one.
   */
  public String create(UserRepresentation representation) {
    EncodableBody.require(representation);
    return AdminExceptions.call(() -> {
      try (jakarta.ws.rs.core.Response r = delegate.create(representation)) {
        return CreatedIds.of(r, collection);
      }
    });
  }

  /**
   * The user with this id.
   *
   * <p>The returned {@code Optional} is <b>never empty</b>: a missing id throws
   * {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException} (HTTP 404). The {@code Optional} return
   * type is kept for compatibility until 2.0.
   */
  public Optional<UserRepresentation> get(String id) {
    String segment = AdminPath.segment(id);
    return Optional.of(AdminExceptions.read(() -> items.apply(segment).toRepresentation()));
  }

  /**
   * A paged <b>substring</b> search — the value goes out as Keycloak's {@code search} parameter, which matches it inside
   * the username, email, first or last name. It is not an exact username lookup; for that use
   * {@link #findByUsername(String)}.
   */
  public List<UserRepresentation> search(String username, int first, int max) {
    return AdminExceptions.readList(() -> delegate.search(username, first, max));
  }

  /**
   * Gets the one user whose username is exactly {@code username} ({@code GET …/users?username=<u>&first=0&max=2&exact=true}),
   * or {@code Optional.empty()} when there is none. Keycloak keeps usernames unique within a realm, so the answer is 0 or 1
   * users; it still asks for 2 so that a broken invariant is seen instead of a silently truncated list — 2 results throw
   * {@link KeycloakConflictException} (HTTP 409 class) rather than picking the first. Errors are translated as for
   * {@link #search}.
   */
  public Optional<UserRepresentation> findByUsername(String username) {
    List<UserRepresentation> found = AdminExceptions.readList(
        () -> delegate.search(username, null, null, null, 0, 2, null, null, true));
    if (found.size() > 1) {
      // 사용자 이름은 싣지 않는다 — 호출자가 고른 값이 예외 문자열로 새지 않게(토큰 값 되울림 금지와 같은 결)
      throw new KeycloakConflictException(409, "more than one user matched the exact username", null);
    }
    return found.stream().findFirst();
  }

  public void update(String id, UserRepresentation representation) {
    String segment = AdminPath.segment(id);
    EncodableBody.require(representation);
    AdminExceptions.run(() -> items.apply(segment).update(representation));
  }

  /**
   * Deletes the user through {@code UserResource.remove()} — a {@code void} proxy method, so a 4xx/5xx throws a
   * {@link jakarta.ws.rs.WebApplicationException} that the {@link AdminExceptions} boundary converts (the same path as
   * {@link GroupsResource#delete} · {@link RealmsResource#delete}). It used to be {@code UsersResource.delete(id)}, a
   * direct {@code @PathParam} method that sent a {@code /} in the id unencoded ({@link AdminPath}).
   */
  public void delete(String id) {
    String segment = AdminPath.segment(id);
    AdminExceptions.run(() -> items.apply(segment).remove());
  }
}
