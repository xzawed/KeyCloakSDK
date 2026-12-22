package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.keycloak.admin.client.resource.RoleMappingResource;
import org.keycloak.admin.client.resource.RoleScopeResource;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;

class UsersResourceTest {

  private static final URI USERS = LocationVectors.sentTo("users");

  /** 그룹 가입 경로를 쓰지 않는 시험의 넷째 인자 — 불리면 시험이 실패한다. */
  static final Function<String, GroupMembership> NO_MEMBERSHIP = path -> {
    throw new AssertionError("no group membership path expected, got " + path);
  };

  @Test void create_extractsIdFromLocationHeader() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserRepresentation rep = new UserRepresentation();
    rep.setUsername("alice");
    Response created = Response.created(URI.create("https://kc.example.com/admin/realms/r/users/abc-123")).build();
    when(kc.create(rep)).thenReturn(created);

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    assertEquals("abc-123", users.create(rep));
  }

  static Stream<Arguments> locations() {
    return LocationVectors.of("users", true);
  }

  /** 풀 수 없는 값(날 공백 — {@link URI} 가 거부한다)과 경로가 없는 불투명 URI({@code mailto:})도 id 없음이다. */
  @Test void create_readsNoIdFromALocationThatDoesNotParseOrHasNoPath() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserRepresentation rep = new UserRepresentation();
    when(kc.create(rep)).thenReturn(
        LocationVectors.created(LocationVectors.BASE + "/admin/realms/r/users/abc 123"),
        LocationVectors.created("mailto:abc-123"));

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    assertNull(users.create(rep));
    assertNull(users.create(rep));
  }

  /** 앞뒤 SP · HTAB 는 값이 아니다 — 그것뿐인 값은 빈 값(id 없음)이다. */
  @Test void create_trimsSpAndHtabFromTheLocation() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserRepresentation rep = new UserRepresentation();
    when(kc.create(rep)).thenReturn(
        LocationVectors.created(" \t/admin/realms/r/users/abc-123\t "),
        LocationVectors.created(" \t "));

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    assertEquals("abc-123", users.create(rep));
    assertNull(users.create(rep));
  }

  /** 열세 벡터 전부({@link LocationVectors}) — 상대 Location 도 풀어 읽고, 쿼리 · 조각은 id 가 아니며, 퍼센트 인코딩은 UTF-8 로 푼다(CreatedIdDecodeTest). */
  @ParameterizedTest(name = "{0}")
  @MethodSource("locations")
  void create_readsTheIdFromTheLocationResolvedAgainstTheRequestUrl(String vector, String location, String id) {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserRepresentation rep = new UserRepresentation();
    when(kc.create(rep)).thenReturn(LocationVectors.created(location));

    assertEquals(id, new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP).create(rep), vector);
  }

  @Test void get_existingUser_returnsRepresentation() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    UserRepresentation rep = new UserRepresentation();
    rep.setId("u1");
    when(kc.get("u1")).thenReturn(ur);
    when(ur.toRepresentation()).thenReturn(rep);

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    Optional<UserRepresentation> result = users.get("u1");
    assertTrue(result.isPresent());
    assertEquals("u1", result.get().getId());
  }

  @Test void get_missingUser_translatesNotFound() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("missing")).thenReturn(ur);
    when(ur.toRepresentation()).thenThrow(new NotFoundException());

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    assertThrows(KeycloakNotFoundException.class, () -> users.get("missing"));
  }

  @Test void search_delegatesWithPaging() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserRepresentation rep = new UserRepresentation();
    when(kc.search("alice", 0, 10)).thenReturn(List.of(rep));

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    List<UserRepresentation> result = users.search("alice", 0, 10);
    assertEquals(1, result.size());
    verify(kc).search("alice", 0, 10);
  }

  @Test void update_delegatesToUserResource() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    UserRepresentation rep = new UserRepresentation();
    when(kc.get("u1")).thenReturn(ur);

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    users.update("u1", rep);
    verify(ur).update(rep);
  }

  /** delete 는 그 사용자의 {@code remove()} 다(묶음 w — 직접 {@code @PathParam} 메서드 {@code delete(id)} 는 {@code /} 를 날것으로 보냈다). */
  @Test void delete_success_noThrow() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("u1")).thenReturn(ur);

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    assertDoesNotThrow(() -> users.delete("u1"));
    verify(ur).remove();
    verify(kc, never()).delete(anyString());
  }

  @Test void delete_notFound_translatesNotFound() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("missing")).thenReturn(ur);
    doThrow(new NotFoundException()).when(ur).remove();

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    assertThrows(KeycloakNotFoundException.class, () -> users.delete("missing"));
  }

  // ───────────── 관계: realm 역할 매핑 · 그룹 가입 (admin-relations-role-mapping-group-membership) ─────────────

  /** 그 사용자의 realm 역할 매핑 자원 — {@code users/<id>/role-mappings/realm}. */
  private static RoleScopeResource realmScope(UserResource ur) {
    RoleMappingResource mappings = mock(RoleMappingResource.class);
    RoleScopeResource realm = mock(RoleScopeResource.class);
    when(ur.roles()).thenReturn(mappings);
    when(mappings.realmLevel()).thenReturn(realm);
    return realm;
  }

  /** 직접 매핑만이다 — {@code listAll()}(경로 {@code /realm}), {@code listEffective()}(합성 포함)가 아니다. */
  @Test void realmRoles_listsTheDirectRealmMappingsOfThatUser() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("u1")).thenReturn(ur);
    RoleScopeResource realm = realmScope(ur);
    RoleRepresentation role = new RoleRepresentation();
    role.setName("reader");
    when(realm.listAll()).thenReturn(List.of(role));

    List<RoleRepresentation> got = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP).realmRoles("u1");

    assertEquals(List.of(role), got);
    verify(realm).listAll();
    verify(realm, never()).listEffective();
  }

  @Test void realmRoles_missingUser_translatesNotFound() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("missing")).thenReturn(ur);
    when(realmScope(ur).listAll()).thenThrow(new NotFoundException());

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    assertThrows(KeycloakNotFoundException.class, () -> users.realmRoles("missing"));
  }

  @Test void addRealmRoles_postsTheGivenRepresentations() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("u1")).thenReturn(ur);
    RoleScopeResource realm = realmScope(ur);
    RoleRepresentation role = new RoleRepresentation();
    role.setId("rid");
    role.setName("reader");

    new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP).addRealmRoles("u1", List.of(role));

    verify(realm).add(List.of(role));
  }

  @Test void addRealmRoles_missingRole_translatesNotFound() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("u1")).thenReturn(ur);
    RoleScopeResource realm = realmScope(ur);
    doThrow(new NotFoundException()).when(realm).add(anyList());

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    assertThrows(KeycloakNotFoundException.class, () -> users.addRealmRoles("u1", List.of(new RoleRepresentation())));
  }

  @Test void removeRealmRoles_deletesTheGivenRepresentations() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("u1")).thenReturn(ur);
    RoleScopeResource realm = realmScope(ur);
    RoleRepresentation role = new RoleRepresentation();
    role.setName("reader");

    new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP).removeRealmRoles("u1", List.of(role));

    verify(realm).remove(List.of(role));
    verify(realm, never()).add(anyList());
  }

  @Test void removeRealmRoles_missingUser_translatesNotFound() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("missing")).thenReturn(ur);
    RoleScopeResource realm = realmScope(ur);
    doThrow(new NotFoundException()).when(realm).remove(anyList());

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    assertThrows(KeycloakNotFoundException.class,
        () -> users.removeRealmRoles("missing", List.of(new RoleRepresentation())));
  }

  @Test void groups_pagesTheUsersGroups() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("u1")).thenReturn(ur);
    GroupRepresentation group = new GroupRepresentation();
    when(ur.groups(5, 7)).thenReturn(List.of(group));

    assertEquals(List.of(group), new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP).groups("u1", 5, 7));
    verify(ur).groups(5, 7);
  }

  @Test void groups_missingUser_translatesNotFound() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get("missing")).thenReturn(ur);
    when(ur.groups(0, 10)).thenThrow(new NotFoundException());

    UsersResource users = new UsersResource(kc, USERS, kc::get, NO_MEMBERSHIP);
    assertThrows(KeycloakNotFoundException.class, () -> users.groups("missing", 0, 10));
  }

  /**
   * 가입 · 탈퇴는 admin-client 의 {@code joinGroup(String)} · {@code leaveGroup(String)}(그룹 id 를 {@code @PathParam} 으로 채운다)를
   * 부르지 않는다 — 두 조각 모두 SDK 가 인코딩해 {@code <사용자 조각>/groups/<그룹 조각>} 을 짓고 그 경로의 {@link GroupMembership} 로
   * 보낸다.
   */
  @Test void joinAndLeaveGroup_goThroughTheSdkBuiltMembershipPath() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    UserResource ur = mock(UserResource.class);
    when(kc.get(anyString())).thenReturn(ur);
    GroupMembership membership = mock(GroupMembership.class);
    List<String> paths = new CopyOnWriteArrayList<>();
    UsersResource users = new UsersResource(kc, USERS, kc::get, path -> {
      paths.add(path);
      return membership;
    });

    users.joinGroup("u 1", "g/1");
    users.leaveGroup("u 1", "g/1");

    assertEquals(List.of("u%201/groups/g%2F1", "u%201/groups/g%2F1"), paths);
    verify(membership).join();
    verify(membership).leave();
    verify(ur, never()).joinGroup(anyString());
    verify(ur, never()).leaveGroup(anyString());
  }

  @Test void joinAndLeaveGroup_missing_translateNotFound() {
    org.keycloak.admin.client.resource.UsersResource kc =
        mock(org.keycloak.admin.client.resource.UsersResource.class);
    GroupMembership membership = mock(GroupMembership.class);
    doThrow(new NotFoundException()).when(membership).join();
    doThrow(new NotFoundException()).when(membership).leave();
    UsersResource users = new UsersResource(kc, USERS, kc::get, path -> membership);

    assertThrows(KeycloakNotFoundException.class, () -> users.joinGroup("u1", "missing"));
    assertThrows(KeycloakNotFoundException.class, () -> users.leaveGroup("u1", "missing"));
  }
}
