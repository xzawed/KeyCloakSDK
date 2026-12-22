package io.github.xzawed.keycloak.admin;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.keycloak.admin.client.resource.ClientResource;
import org.keycloak.admin.client.resource.RoleResource;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;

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
  /** One role of one client — {@code <client segment>/roles/<role segment>}. */
  private final Function<String, RoleResource> roleItems;

  ClientsResource(org.keycloak.admin.client.resource.ClientsResource delegate, URI collection,
                  Function<String, ClientResource> items, Function<String, RoleResource> roleItems) {
    this.delegate = delegate;
    this.collection = collection;
    this.items = items;
    this.roleItems = roleItems;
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

  /**
   * All roles of the client ({@code GET …/clients/{uuid}/roles}). {@code clientUuid} is the client's {@code id}, not its
   * {@code clientId}, here and in every method below.
   */
  public List<RoleRepresentation> roles(String clientUuid) {
    String segment = AdminPath.segment(clientUuid);
    return AdminExceptions.readList(() -> items.apply(segment).roles().list());
  }

  /**
   * The client role with this name ({@code GET …/clients/{uuid}/roles/{name}}). A missing client or role throws
   * {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException}.
   *
   * <p>Both values go into the path as exactly one segment each ({@link AdminPath#segment}) — the admin-client's
   * {@code roles().get(String)} is not used, because it fills the name through a {@code @PathParam} that RESTEasy re-encodes.
   */
  public RoleRepresentation getRole(String clientUuid, String name) {
    String path = rolePath(clientUuid, name);
    return AdminExceptions.read(() -> roleItems.apply(path).toRepresentation());
  }

  /** Creates a role of the client ({@code POST …/clients/{uuid}/roles}); a name already taken is a 409 conflict. */
  public void createRole(String clientUuid, RoleRepresentation representation) {
    String segment = AdminPath.segment(clientUuid);
    EncodableBody.require(representation);
    AdminExceptions.run(() -> items.apply(segment).roles().create(representation));
  }

  /**
   * Updates the client role addressed by its <b>current</b> name ({@code PUT …/clients/{uuid}/roles/{currentName}}). A new
   * name in {@code representation.name} makes it a rename — the path never comes from the representation.
   */
  public void updateRole(String clientUuid, String currentName, RoleRepresentation representation) {
    String path = rolePath(clientUuid, currentName);
    EncodableBody.require(representation);
    AdminExceptions.run(() -> roleItems.apply(path).update(representation));
  }

  /** Deletes the client role with this name ({@code DELETE …/clients/{uuid}/roles/{name}}). */
  public void deleteRole(String clientUuid, String name) {
    String path = rolePath(clientUuid, name);
    AdminExceptions.run(() -> roleItems.apply(path).remove());
  }

  /**
   * The client's current secret ({@code GET …/clients/{uuid}/client-secret}), in the representation's {@code value}. The
   * answer for a public client has no value ({@code getValue()} is null).
   */
  public CredentialRepresentation getSecret(String clientUuid) {
    String segment = AdminPath.segment(clientUuid);
    return AdminExceptions.read(() -> items.apply(segment).getSecret());
  }

  /**
   * Generates a new secret for the client and returns it ({@code POST …/clients/{uuid}/client-secret}, no body). ⚠️ The current
   * secret stops working at once. On a public client Keycloak still creates one.
   */
  public CredentialRepresentation regenerateSecret(String clientUuid) {
    String segment = AdminPath.segment(clientUuid);
    return AdminExceptions.read(() -> items.apply(segment).generateNewSecret());
  }

  /** {@code <client segment>/roles/<role segment>} — both refused or encoded by {@link AdminPath#segment} before any request. */
  private static String rolePath(String clientUuid, String name) {
    String client = AdminPath.segment(clientUuid);
    return client + "/roles/" + AdminPath.segment(name);
  }
}
