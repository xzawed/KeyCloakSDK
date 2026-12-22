package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.keycloak.admin.client.resource.GroupResource;
import org.keycloak.representations.idm.GroupRepresentation;

class GroupsResourceTest {

  private static final URI GROUPS = LocationVectors.sentTo("groups");

  @Test void create_extractsIdFromLocationHeader() {
    org.keycloak.admin.client.resource.GroupsResource kc =
        mock(org.keycloak.admin.client.resource.GroupsResource.class);
    GroupRepresentation rep = new GroupRepresentation();
    rep.setName("my-group");
    Response created = Response.created(URI.create("https://kc.example.com/admin/realms/r/groups/ghi-789")).build();
    when(kc.add(rep)).thenReturn(created);

    GroupsResource groups = new GroupsResource(kc, GROUPS, kc::group);
    assertEquals("ghi-789", groups.create(rep));
  }

  static Stream<Arguments> locations() {
    return LocationVectors.of("groups", false);
  }

  /** L1 · L2 · L4 · L7 · L9({@link LocationVectors}). */
  @ParameterizedTest(name = "{0}")
  @MethodSource("locations")
  void create_readsTheIdFromTheLocationResolvedAgainstTheRequestUrl(String vector, String location, String id) {
    org.keycloak.admin.client.resource.GroupsResource kc =
        mock(org.keycloak.admin.client.resource.GroupsResource.class);
    GroupRepresentation rep = new GroupRepresentation();
    when(kc.add(rep)).thenReturn(LocationVectors.created(location));

    assertEquals(id, new GroupsResource(kc, GROUPS, kc::group).create(rep), vector);
  }

  @Test void get_existingGroup_returnsRepresentation() {
    org.keycloak.admin.client.resource.GroupsResource kc =
        mock(org.keycloak.admin.client.resource.GroupsResource.class);
    GroupResource gr = mock(GroupResource.class);
    GroupRepresentation rep = new GroupRepresentation();
    rep.setId("g1");
    when(kc.group("g1")).thenReturn(gr);
    when(gr.toRepresentation()).thenReturn(rep);

    GroupsResource groups = new GroupsResource(kc, GROUPS, kc::group);
    Optional<GroupRepresentation> result = groups.get("g1");
    assertTrue(result.isPresent());
    assertEquals("g1", result.get().getId());
  }

  @Test void get_missingGroup_translatesNotFound() {
    org.keycloak.admin.client.resource.GroupsResource kc =
        mock(org.keycloak.admin.client.resource.GroupsResource.class);
    GroupResource gr = mock(GroupResource.class);
    when(kc.group("missing")).thenReturn(gr);
    when(gr.toRepresentation()).thenThrow(new NotFoundException());

    GroupsResource groups = new GroupsResource(kc, GROUPS, kc::group);
    assertThrows(KeycloakNotFoundException.class, () -> groups.get("missing"));
  }

  @Test void list_delegatesWithPaging() {
    org.keycloak.admin.client.resource.GroupsResource kc =
        mock(org.keycloak.admin.client.resource.GroupsResource.class);
    GroupRepresentation rep = new GroupRepresentation();
    when(kc.groups(0, 10)).thenReturn(List.of(rep));

    GroupsResource groups = new GroupsResource(kc, GROUPS, kc::group);
    List<GroupRepresentation> result = groups.list(0, 10);
    assertEquals(1, result.size());
    verify(kc).groups(0, 10);
  }

  @Test void delete_delegatesToGroupResourceRemove() {
    org.keycloak.admin.client.resource.GroupsResource kc =
        mock(org.keycloak.admin.client.resource.GroupsResource.class);
    GroupResource gr = mock(GroupResource.class);
    when(kc.group("g1")).thenReturn(gr);

    GroupsResource groups = new GroupsResource(kc, GROUPS, kc::group);
    groups.delete("g1");
    verify(gr).remove();
  }

  @Test void delete_missingGroup_translatesNotFound() {
    org.keycloak.admin.client.resource.GroupsResource kc =
        mock(org.keycloak.admin.client.resource.GroupsResource.class);
    GroupResource gr = mock(GroupResource.class);
    when(kc.group("missing")).thenReturn(gr);
    doThrow(new NotFoundException()).when(gr).remove();

    GroupsResource groups = new GroupsResource(kc, GROUPS, kc::group);
    assertThrows(KeycloakNotFoundException.class, () -> groups.delete("missing"));
  }

  /** 경로(id)와 body(새 이름)를 분리해야 rename이 된다. */
  @Test void update_addressesByIdAndPassesBodyThrough() {
    org.keycloak.admin.client.resource.GroupsResource kc =
        mock(org.keycloak.admin.client.resource.GroupsResource.class);
    org.keycloak.admin.client.resource.GroupResource gr =
        mock(org.keycloak.admin.client.resource.GroupResource.class);
    when(kc.group("g-1")).thenReturn(gr);
    GroupRepresentation rep = new GroupRepresentation();
    rep.setName("team-renamed");

    new GroupsResource(kc, GROUPS, kc::group).update("g-1", rep);

    verify(kc).group("g-1");
    verify(gr).update(rep);
  }

  /** 그룹 멤버 — 그 그룹({@link AdminPath#items} 의 조각)의 {@code members(first, max)}. */
  @Test void members_pagesTheGroupsMembers() {
    org.keycloak.admin.client.resource.GroupsResource kc =
        mock(org.keycloak.admin.client.resource.GroupsResource.class);
    GroupResource gr = mock(GroupResource.class);
    when(kc.group("g1")).thenReturn(gr);
    org.keycloak.representations.idm.UserRepresentation member = new org.keycloak.representations.idm.UserRepresentation();
    when(gr.members(3, 4)).thenReturn(List.of(member));

    assertEquals(List.of(member), new GroupsResource(kc, GROUPS, kc::group).members("g1", 3, 4));
    verify(gr).members(3, 4);
  }

  @Test void members_missingGroup_translatesNotFound() {
    org.keycloak.admin.client.resource.GroupsResource kc =
        mock(org.keycloak.admin.client.resource.GroupsResource.class);
    GroupResource gr = mock(GroupResource.class);
    when(kc.group("missing")).thenReturn(gr);
    when(gr.members(0, 10)).thenThrow(new NotFoundException());

    GroupsResource groups = new GroupsResource(kc, GROUPS, kc::group);
    assertThrows(KeycloakNotFoundException.class, () -> groups.members("missing", 0, 10));
  }
}
