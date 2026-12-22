package io.github.xzawed.keycloak.admin;

import io.github.xzawed.keycloak.core.exception.KeycloakConflictException;
import io.github.xzawed.keycloak.core.exception.KeycloakTransportException;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.keycloak.admin.client.resource.RoleScopeResource;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.keycloak.representations.idm.UserSessionRepresentation;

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

  /** 역할 목록이 null — Keycloak 은 본문 없는(또는 {@code null}) 회수를 「그 사용자의 매핑 전부」로 읽는다(실측 26.6). */
  static final String NULL_ROLES = "role list is null";

  private final org.keycloak.admin.client.resource.UsersResource delegate;
  /** The URL a create is sent to — the users collection ({@link AdminClient#users()}). */
  private final URI collection;
  /** One user, addressed by an encoded path segment ({@link AdminPath#items}). */
  private final Function<String, UserResource> items;
  /** One user's membership of one group — {@code <user segment>/groups/<group segment>} ({@link GroupMembership}). */
  private final Function<String, GroupMembership> memberships;
  /** One user's role mappings of one client — {@code <user segment>/role-mappings/clients/<client segment>}. */
  private final Function<String, RoleScopeResource> clientMappings;
  /** One credential of one user — {@code <user segment>/credentials/<credential segment>} ({@link UserCredential}). */
  private final Function<String, UserCredential> credentials;

  UsersResource(org.keycloak.admin.client.resource.UsersResource delegate, URI collection,
                Function<String, UserResource> items, Function<String, GroupMembership> memberships,
                Function<String, RoleScopeResource> clientMappings, Function<String, UserCredential> credentials) {
    this.delegate = delegate;
    this.collection = collection;
    this.items = items;
    this.memberships = memberships;
    this.clientMappings = clientMappings;
    this.credentials = credentials;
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

  /**
   * The realm roles mapped <b>directly</b> to this user ({@code GET …/users/{id}/role-mappings/realm}) — not the effective
   * set: roles reached only through a composite role or a group are not in it. A missing user throws
   * {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException}.
   */
  public List<RoleRepresentation> realmRoles(String userId) {
    String segment = AdminPath.segment(userId);
    return AdminExceptions.readList(() -> items.apply(segment).roles().realmLevel().listAll());
  }

  /**
   * Maps these realm roles to the user ({@code POST …/users/{id}/role-mappings/realm}, the list as the body). Pass the
   * representations as {@link RolesResource#get(String)} returns them (they carry both {@code id} and {@code name}); the
   * SDK does not look roles up by name. An empty list maps nothing; a null list is refused before any request
   * ({@link KeycloakTransportException}).
   */
  public void addRealmRoles(String userId, List<RoleRepresentation> roles) {
    String segment = AdminPath.segment(userId);
    requireRoles(roles);
    AdminExceptions.run(() -> items.apply(segment).roles().realmLevel().add(roles));
  }

  /**
   * Removes these realm-role mappings from the user ({@code DELETE …/users/{id}/role-mappings/realm}, the list as the body).
   * An empty list removes nothing; a null list is refused before any request ({@link KeycloakTransportException}) — Keycloak
   * reads a missing body as "every realm-role mapping of this user".
   */
  public void removeRealmRoles(String userId, List<RoleRepresentation> roles) {
    String segment = AdminPath.segment(userId);
    requireRoles(roles);
    AdminExceptions.run(() -> items.apply(segment).roles().realmLevel().remove(roles));
  }

  /** The groups this user is a member of, one page ({@code GET …/users/{id}/groups?first=&max=}). */
  public List<GroupRepresentation> groups(String userId, int first, int max) {
    String segment = AdminPath.segment(userId);
    return AdminExceptions.readList(() -> items.apply(segment).groups(first, max));
  }

  /**
   * Adds the user to the group ({@code PUT …/users/{id}/groups/{groupId}}). Both ids go into the path as exactly one segment
   * each ({@link AdminPath#segment}) — the admin-client's {@code joinGroup(String)} is not used, because it fills the group id
   * through a {@code @PathParam} that RESTEasy re-encodes ({@link GroupMembership}).
   */
  public void joinGroup(String userId, String groupId) {
    String path = membershipPath(userId, groupId);
    AdminExceptions.run(() -> memberships.apply(path).join());
  }

  /** Removes the user from the group ({@code DELETE …/users/{id}/groups/{groupId}}); the path is built as for {@link #joinGroup}. */
  public void leaveGroup(String userId, String groupId) {
    String path = membershipPath(userId, groupId);
    AdminExceptions.run(() -> memberships.apply(path).leave());
  }

  /**
   * The roles of one client mapped <b>directly</b> to this user
   * ({@code GET …/users/{id}/role-mappings/clients/{clientUuid}}) — not the effective set: roles reached only through a
   * composite role or a group are not in it. {@code clientUuid} is the client's {@code id}, not its {@code clientId}. A
   * missing user or client throws {@link io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException}.
   */
  public List<RoleRepresentation> clientRoles(String userId, String clientUuid) {
    String path = clientMappingsPath(userId, clientUuid);
    return AdminExceptions.readList(() -> clientMappings.apply(path).listAll());
  }

  /**
   * Maps these roles of the client to the user ({@code POST …/users/{id}/role-mappings/clients/{clientUuid}}, the list as the
   * body). Pass the representations as {@link ClientsResource#getRole} or {@link ClientsResource#roles} returns them —
   * Keycloak needs both {@code id} and {@code name}, and answers 404 to either alone. An empty list maps nothing; a null list
   * is refused before any request ({@link KeycloakTransportException}).
   */
  public void addClientRoles(String userId, String clientUuid, List<RoleRepresentation> roles) {
    String path = clientMappingsPath(userId, clientUuid);
    requireRoles(roles);
    AdminExceptions.run(() -> clientMappings.apply(path).add(roles));
  }

  /**
   * Removes these client-role mappings from the user
   * ({@code DELETE …/users/{id}/role-mappings/clients/{clientUuid}}, the list as the body). The representations are as for
   * {@link #addClientRoles}. An empty list removes nothing; a null list is refused before any request
   * ({@link KeycloakTransportException}) — Keycloak reads a missing body as "every mapping of this client's roles".
   */
  public void removeClientRoles(String userId, String clientUuid, List<RoleRepresentation> roles) {
    String path = clientMappingsPath(userId, clientUuid);
    requireRoles(roles);
    AdminExceptions.run(() -> clientMappings.apply(path).remove(roles));
  }

  /**
   * Sets the user's password ({@code PUT …/users/{id}/reset-password}). With {@code temporary} the user must change it at the
   * next login. A password the realm's policy refuses throws
   * {@link io.github.xzawed.keycloak.core.exception.KeycloakAdminException} (HTTP 400).
   */
  public void resetPassword(String userId, String password, boolean temporary) {
    String segment = AdminPath.segment(userId);
    CredentialRepresentation credential = new CredentialRepresentation();
    credential.setType(CredentialRepresentation.PASSWORD);
    credential.setValue(password);
    credential.setTemporary(temporary);
    AdminExceptions.run(() -> items.apply(segment).resetPassword(credential));
  }

  /** The user's stored credentials ({@code GET …/users/{id}/credentials}) — metadata; Keycloak does not return the secret itself. */
  public List<CredentialRepresentation> credentials(String userId) {
    String segment = AdminPath.segment(userId);
    return AdminExceptions.readList(() -> items.apply(segment).credentials());
  }

  /**
   * Deletes one credential of the user ({@code DELETE …/users/{id}/credentials/{credentialId}}). Both ids go into the path as
   * exactly one segment each, as for {@link #joinGroup}.
   */
  public void deleteCredential(String userId, String credentialId) {
    String user = AdminPath.segment(userId);
    String path = user + "/credentials/" + AdminPath.segment(credentialId);
    AdminExceptions.run(() -> credentials.apply(path).remove());
  }

  /** The user's online sessions ({@code GET …/users/{id}/sessions}) — offline sessions are not in it. */
  public List<UserSessionRepresentation> sessions(String userId) {
    String segment = AdminPath.segment(userId);
    return AdminExceptions.readList(() -> items.apply(segment).getUserSessions());
  }

  /** Ends all of the user's sessions ({@code POST …/users/{id}/logout}, no body). */
  public void logout(String userId) {
    String segment = AdminPath.segment(userId);
    AdminExceptions.run(() -> items.apply(segment).logout());
  }

  /** null 목록과 JSON 이 그대로 싣지 못하는 목록을 요청 전에 거부한다. */
  private static void requireRoles(List<RoleRepresentation> roles) {
    if (roles == null) {
      throw new KeycloakTransportException(NULL_ROLES, null);
    }
    EncodableBody.require(roles);
  }

  /** {@code <user segment>/role-mappings/clients/<client segment>} — 그룹 가입과 같이 두 조각 모두 SDK 의 인코딩이다. */
  private static String clientMappingsPath(String userId, String clientUuid) {
    String user = AdminPath.segment(userId);
    return user + "/role-mappings/clients/" + AdminPath.segment(clientUuid);
  }

  /** {@code <user segment>/groups/<group segment>} — both refused or encoded by {@link AdminPath#segment} before any request. */
  private static String membershipPath(String userId, String groupId) {
    String user = AdminPath.segment(userId);
    return user + "/groups/" + AdminPath.segment(groupId);
  }
}
