package io.github.xzawed.keycloak.admin;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.keycloak.admin.client.resource.ClientResource;
import org.keycloak.representations.idm.ClientRepresentation;

/**
 * {@code clients()} resource facade (WBS 4.4). Wraps the official admin-client's
 * {@link org.keycloak.admin.client.resource.ClientsResource} and converts every call at the boundary through
 * {@link AdminExceptions#call}/{@link AdminExceptions#run}.
 *
 * <p>{@link #get(String)} · {@link #update} · {@link #delete(String)} put the id into the path as exactly one segment
 * ({@link AdminPath#segment}) and address that client through {@link AdminPath#items}.
 *
 * <p>{@link #get(String)} follows the same policy as {@link UsersResource#get(String)}: if the target does not
 * exist, it propagates {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException}.
 */
public final class ClientsResource {

  private final org.keycloak.admin.client.resource.ClientsResource delegate;
  /** The URL a create is sent to — the clients collection ({@link AdminClient#clients()}). */
  private final URI collection;
  /** One client, addressed by an encoded path segment ({@link AdminPath#items}). */
  private final Function<String, ClientResource> items;

  ClientsResource(org.keycloak.admin.client.resource.ClientsResource delegate, URI collection,
                  Function<String, ClientResource> items) {
    this.delegate = delegate;
    this.collection = collection;
    this.items = items;
  }

  /**
   * Creates a client and returns the new client's id — the one the response's {@code Location} header names, resolved
   * against the request URL (the last path segment, in the clients collection, percent-decoded as UTF-8), or the
   * representation's own non-empty {@code id} when it carries one (Keycloak stores that verbatim); null when the
   * {@code Location} names none ({@link CreatedIds}).
   */
  public String create(ClientRepresentation representation) {
    EncodableBody.require(representation);
    return AdminExceptions.call(() -> {
      try (jakarta.ws.rs.core.Response r = delegate.create(representation)) {
        return CreatedIds.of(r, collection, representation == null ? null : representation.getId());
      }
    });
  }

  /**
   * The client with this id.
   *
   * <p>The returned {@code Optional} is <b>never empty</b>: a missing id throws
   * {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException} (HTTP 404). The {@code Optional} return
   * type is kept for compatibility until 2.0.
   */
  public Optional<ClientRepresentation> get(String id) {
    String segment = AdminPath.segment(id);
    return Optional.of(AdminExceptions.read(() -> items.apply(segment).toRepresentation()));
  }

  public List<ClientRepresentation> findByClientId(String clientId) {
    return AdminExceptions.readList(() -> delegate.findByClientId(clientId));
  }

  public void update(String id, ClientRepresentation representation) {
    String segment = AdminPath.segment(id);
    EncodableBody.require(representation);
    AdminExceptions.run(() -> items.apply(segment).update(representation));
  }

  /**
   * Deletes the client through {@code ClientResource.remove()} — a {@code void} proxy method, so a 4xx/5xx throws a
   * {@link jakarta.ws.rs.WebApplicationException} that the {@link AdminExceptions} boundary converts. It used to be
   * {@code ClientsResource.delete(id)}, a direct {@code @PathParam} method that sent a {@code /} in the id unencoded
   * ({@link AdminPath}).
   */
  public void delete(String id) {
    String segment = AdminPath.segment(id);
    AdminExceptions.run(() -> items.apply(segment).remove());
  }
}
