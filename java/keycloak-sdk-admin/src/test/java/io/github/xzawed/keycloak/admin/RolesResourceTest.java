package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException;
import jakarta.ws.rs.NotFoundException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.resource.RoleResource;
import org.keycloak.representations.idm.RoleRepresentation;

class RolesResourceTest {

  @Test void create_delegatesToRolesResource() {
    org.keycloak.admin.client.resource.RolesResource kc =
        mock(org.keycloak.admin.client.resource.RolesResource.class);
    RoleRepresentation rep = new RoleRepresentation();
    rep.setName("admin-role");

    RolesResource roles = new RolesResource(kc, kc::get);
    roles.create(rep);
    verify(kc).create(rep);
  }

  @Test void get_existingRole_returnsRepresentation() {
    org.keycloak.admin.client.resource.RolesResource kc =
        mock(org.keycloak.admin.client.resource.RolesResource.class);
    RoleResource rr = mock(RoleResource.class);
    RoleRepresentation rep = new RoleRepresentation();
    rep.setName("admin-role");
    when(kc.get("admin-role")).thenReturn(rr);
    when(rr.toRepresentation()).thenReturn(rep);

    RolesResource roles = new RolesResource(kc, kc::get);
    Optional<RoleRepresentation> result = roles.get("admin-role");
    assertTrue(result.isPresent());
    assertEquals("admin-role", result.get().getName());
  }

  @Test void get_missingRole_translatesNotFound() {
    org.keycloak.admin.client.resource.RolesResource kc =
        mock(org.keycloak.admin.client.resource.RolesResource.class);
    RoleResource rr = mock(RoleResource.class);
    when(kc.get("missing")).thenReturn(rr);
    when(rr.toRepresentation()).thenThrow(new NotFoundException());

    RolesResource roles = new RolesResource(kc, kc::get);
    assertThrows(KeycloakNotFoundException.class, () -> roles.get("missing"));
  }

  @Test void list_delegatesToRolesResource() {
    org.keycloak.admin.client.resource.RolesResource kc =
        mock(org.keycloak.admin.client.resource.RolesResource.class);
    RoleRepresentation rep = new RoleRepresentation();
    when(kc.list()).thenReturn(List.of(rep));

    RolesResource roles = new RolesResource(kc, kc::get);
    List<RoleRepresentation> result = roles.list();
    assertEquals(1, result.size());
    verify(kc).list();
  }

  /** delete 는 그 역할의 {@code remove()} 다(묶음 w — 직접 {@code @PathParam} 메서드 {@code deleteRole(name)} 은 {@code /} 를 날것으로 보냈다). */
  @Test void delete_delegatesToRoleResourceRemove() {
    org.keycloak.admin.client.resource.RolesResource kc =
        mock(org.keycloak.admin.client.resource.RolesResource.class);
    RoleResource rr = mock(RoleResource.class);
    when(kc.get("admin-role")).thenReturn(rr);

    RolesResource roles = new RolesResource(kc, kc::get);
    roles.delete("admin-role");
    verify(rr).remove();
    verify(kc, never()).deleteRole(anyString());
  }

  @Test void delete_missingRole_translatesNotFound() {
    org.keycloak.admin.client.resource.RolesResource kc =
        mock(org.keycloak.admin.client.resource.RolesResource.class);
    RoleResource rr = mock(RoleResource.class);
    when(kc.get("missing")).thenReturn(rr);
    doThrow(new NotFoundException()).when(rr).remove();

    RolesResource roles = new RolesResource(kc, kc::get);
    assertThrows(KeycloakNotFoundException.class, () -> roles.delete("missing"));
  }

  /** 경로(현재 이름)와 body(새 이름)를 분리해야 rename이 된다. */
  @Test void update_addressesByCurrentNameAndPassesBodyThrough() {
    org.keycloak.admin.client.resource.RolesResource kc =
        mock(org.keycloak.admin.client.resource.RolesResource.class);
    org.keycloak.admin.client.resource.RoleResource rr =
        mock(org.keycloak.admin.client.resource.RoleResource.class);
    when(kc.get("r1")).thenReturn(rr);
    RoleRepresentation rep = new RoleRepresentation();
    rep.setName("r1-renamed");

    new RolesResource(kc, kc::get).update("r1", rep);

    verify(kc).get("r1");
    verify(rr).update(rep);
  }

}
