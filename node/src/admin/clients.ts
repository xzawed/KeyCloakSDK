import type ClientRepresentation from '@keycloak/keycloak-admin-client/lib/defs/clientRepresentation.js'
import type CredentialRepresentation from '@keycloak/keycloak-admin-client/lib/defs/credentialRepresentation.js'
import type RoleRepresentation from '@keycloak/keycloak-admin-client/lib/defs/roleRepresentation.js'
import { call, requireFound } from './call.js'
import {
  type AdminHttp,
  adminPath,
  create,
  createNamed,
  omit,
  orEmpty,
  read,
  readOne,
  readSecret,
  write,
} from './http.js'

/**
 * Client CRUD facade. It itself sends the same requests the official admin-client's `clients` resource sends
 * (`http.ts`), and converts at the boundary with {@link call}. `id` is the client's internal UUID; `clientId` is
 * the human-assigned identifier.
 */
export class ClientsResource {
  /**
   * @internal `AdminClient`가 조립한다 — 소비자 생성 경로가 아니다. `@internal` + `stripInternal`로
   * 방출 `.d.ts`에서 지워, 내부 전송 타입이 공개 표면에 오르지 않게 한다(§4).
   */
  constructor(
    private readonly http: AdminHttp,
    private readonly realm: string,
  ) {}

  /**
   * Creates a client and returns the new client's internal id — the representation's `id` when it is a non-empty
   * string (Keycloak stores a sent id verbatim), else the server-assigned UUID.
   */
  async create(representation: ClientRepresentation): Promise<string> {
    return call(() =>
      create(
        this.http,
        adminPath(this.realm, 'clients', ''),
        omit({ ...representation, realm: this.realm }, ['realm']),
        true,
      ),
    )
  }

  /** Looks up a client by internal id (UUID). `KeycloakNotFoundError` if absent. */
  async get(id: string): Promise<ClientRepresentation> {
    return requireFound(
      await call(() =>
        readOne<ClientRepresentation>(this.http, adminPath(this.realm, 'clients', id)),
      ),
      `Client not found: ${id}`,
    )
  }

  /** Searches clients by the human-assigned `clientId` (0..N results). */
  async findByClientId(clientId: string): Promise<ClientRepresentation[]> {
    return call(() =>
      read<ClientRepresentation[]>(this.http, adminPath(this.realm, 'clients', ''), [
        ['clientId', clientId],
      ]),
    )
  }

  async update(id: string, representation: ClientRepresentation): Promise<void> {
    await call(() =>
      write(this.http, 'PUT', adminPath(this.realm, 'clients', id), orEmpty(representation)),
    )
  }

  async delete(id: string): Promise<void> {
    await call(() => write(this.http, 'DELETE', adminPath(this.realm, 'clients', id), {}))
  }

  /** All roles of the client. In every client-role method `clientUuid` is the client's internal id, not its `clientId`. */
  async roles(clientUuid: string): Promise<RoleRepresentation[]> {
    return call(() =>
      read<RoleRepresentation[]>(this.http, adminPath(this.realm, 'clients', clientUuid, 'roles')),
    )
  }

  /** Looks up a client role by name. `KeycloakNotFoundError` if absent. */
  async getRole(clientUuid: string, name: string): Promise<RoleRepresentation> {
    return requireFound(
      await call(() =>
        readOne<RoleRepresentation>(
          this.http,
          adminPath(this.realm, 'clients', clientUuid, 'roles', name),
        ),
      ),
      `Role not found: ${name}`,
    )
  }

  /** Creates a client role. `KeycloakConflictError` if the client already has a role of that name. */
  async createRole(clientUuid: string, representation: RoleRepresentation): Promise<void> {
    await call(() =>
      createNamed(this.http, adminPath(this.realm, 'clients', clientUuid, 'roles'), {
        ...representation,
      }),
    )
  }

  /**
   * Updates a client role, addressed by its current name. A new name in `representation.name` is a rename.
   *
   * ⚠️ **Do not merge** the path (`currentName`) and the body (`representation`).
   */
  async updateRole(
    clientUuid: string,
    currentName: string,
    representation: RoleRepresentation,
  ): Promise<void> {
    await call(() =>
      write(
        this.http,
        'PUT',
        adminPath(this.realm, 'clients', clientUuid, 'roles', currentName),
        orEmpty(representation),
      ),
    )
  }

  /** Deletes a client role by name. */
  async deleteRole(clientUuid: string, name: string): Promise<void> {
    await call(() =>
      write(this.http, 'DELETE', adminPath(this.realm, 'clients', clientUuid, 'roles', name), {}),
    )
  }

  /** The client's secret, in `value`. For a public client the representation has no `value`. */
  async getSecret(clientUuid: string): Promise<CredentialRepresentation> {
    return call(() => readSecret(this.http, 'GET', secretPath(this.realm, clientUuid)))
  }

  /**
   * Generates a new secret and returns it, in `value`. ⚠️ The current secret stops working at once. On a public client it
   * still creates one.
   */
  async regenerateSecret(clientUuid: string): Promise<CredentialRepresentation> {
    return call(() => readSecret(this.http, 'POST', secretPath(this.realm, clientUuid)))
  }
}

/** `/clients/{uuid}/client-secret`. */
function secretPath(realm: string, clientUuid: string): string {
  return adminPath(realm, 'clients', clientUuid, 'client-secret')
}
