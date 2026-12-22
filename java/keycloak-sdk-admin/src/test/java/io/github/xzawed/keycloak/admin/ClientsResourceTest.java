package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.keycloak.admin.client.resource.ClientResource;
import org.keycloak.admin.client.resource.RoleResource;
import org.keycloak.representations.idm.ClientRepresentation;

class ClientsResourceTest {

  private static final URI CLIENTS = LocationVectors.sentTo("clients");

  /** 클라이언트 역할 경로를 쓰지 않는 시험의 넷째 인자 — 불리면 시험이 실패한다. */
  static final Function<String, RoleResource> NO_ROLE = path -> {
    throw new AssertionError("no client role path expected, got " + path);
  };

  private static ClientsResource facade(org.keycloak.admin.client.resource.ClientsResource kc) {
    return new ClientsResource(kc, CLIENTS, kc::get, NO_ROLE);
  }

  @Test void create_extractsIdFromLocationHeader() {
    org.keycloak.admin.client.resource.ClientsResource kc =
        mock(org.keycloak.admin.client.resource.ClientsResource.class);
    ClientRepresentation rep = new ClientRepresentation();
    rep.setClientId("my-app");
    Response created = Response.created(URI.create("https://kc.example.com/admin/realms/r/clients/def-456")).build();
    when(kc.create(rep)).thenReturn(created);

    ClientsResource clients = facade(kc);
    assertEquals("def-456", clients.create(rep));
  }

  static Stream<Arguments> locations() {
    return LocationVectors.of("clients", false);
  }

  /** L1 · L2 · L4 · L7 · L9({@link LocationVectors}). */
  @ParameterizedTest(name = "{0}")
  @MethodSource("locations")
  void create_readsTheIdFromTheLocationResolvedAgainstTheRequestUrl(String vector, String location, String id) {
    org.keycloak.admin.client.resource.ClientsResource kc =
        mock(org.keycloak.admin.client.resource.ClientsResource.class);
    ClientRepresentation rep = new ClientRepresentation();
    when(kc.create(rep)).thenReturn(LocationVectors.created(location));

    assertEquals(id, facade(kc).create(rep), vector);
  }

  @Test void get_existingClient_returnsRepresentation() {
    org.keycloak.admin.client.resource.ClientsResource kc =
        mock(org.keycloak.admin.client.resource.ClientsResource.class);
    ClientResource cr = mock(ClientResource.class);
    ClientRepresentation rep = new ClientRepresentation();
    rep.setId("c1");
    when(kc.get("c1")).thenReturn(cr);
    when(cr.toRepresentation()).thenReturn(rep);

    ClientsResource clients = facade(kc);
    Optional<ClientRepresentation> result = clients.get("c1");
    assertTrue(result.isPresent());
    assertEquals("c1", result.get().getId());
  }

  @Test void get_missingClient_translatesNotFound() {
    org.keycloak.admin.client.resource.ClientsResource kc =
        mock(org.keycloak.admin.client.resource.ClientsResource.class);
    ClientResource cr = mock(ClientResource.class);
    when(kc.get("missing")).thenReturn(cr);
    when(cr.toRepresentation()).thenThrow(new NotFoundException());

    ClientsResource clients = facade(kc);
    assertThrows(KeycloakNotFoundException.class, () -> clients.get("missing"));
  }

  @Test void findByClientId_delegates() {
    org.keycloak.admin.client.resource.ClientsResource kc =
        mock(org.keycloak.admin.client.resource.ClientsResource.class);
    ClientRepresentation rep = new ClientRepresentation();
    when(kc.findByClientId("my-app")).thenReturn(List.of(rep));

    ClientsResource clients = facade(kc);
    List<ClientRepresentation> result = clients.findByClientId("my-app");
    assertEquals(1, result.size());
    verify(kc).findByClientId("my-app");
  }

  @Test void update_delegatesToClientResource() {
    org.keycloak.admin.client.resource.ClientsResource kc =
        mock(org.keycloak.admin.client.resource.ClientsResource.class);
    ClientResource cr = mock(ClientResource.class);
    ClientRepresentation rep = new ClientRepresentation();
    when(kc.get("c1")).thenReturn(cr);

    ClientsResource clients = facade(kc);
    clients.update("c1", rep);
    verify(cr).update(rep);
  }

  /** delete 는 그 클라이언트의 {@code remove()} 다(묶음 w — 직접 {@code @PathParam} 메서드 {@code delete(id)} 는 {@code /} 를 날것으로 보냈다). */
  @Test void delete_success_noThrow() {
    org.keycloak.admin.client.resource.ClientsResource kc =
        mock(org.keycloak.admin.client.resource.ClientsResource.class);
    ClientResource cr = mock(ClientResource.class);
    when(kc.get("c1")).thenReturn(cr);

    ClientsResource clients = facade(kc);
    assertDoesNotThrow(() -> clients.delete("c1"));
    verify(cr).remove();
    verify(kc, never()).delete(anyString());
  }

  @Test void delete_notFound_translatesNotFound() {
    org.keycloak.admin.client.resource.ClientsResource kc =
        mock(org.keycloak.admin.client.resource.ClientsResource.class);
    ClientResource cr = mock(ClientResource.class);
    when(kc.get("missing")).thenReturn(cr);
    doThrow(new NotFoundException()).when(cr).remove();

    ClientsResource clients = facade(kc);
    assertThrows(KeycloakNotFoundException.class, () -> clients.delete("missing"));
  }
}
