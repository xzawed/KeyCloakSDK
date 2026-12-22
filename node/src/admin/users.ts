import type GroupRepresentation from '@keycloak/keycloak-admin-client/lib/defs/groupRepresentation.js'
import type RoleRepresentation from '@keycloak/keycloak-admin-client/lib/defs/roleRepresentation.js'
import type UserRepresentation from '@keycloak/keycloak-admin-client/lib/defs/userRepresentation.js'
import { KeycloakConflictError } from '../errors.js'
import { call, requireFound } from './call.js'
import { type AdminHttp, adminPath, create, omit, orEmpty, read, readOne, write } from './http.js'

/**
 * User CRUD facade. It itself sends the same requests the official admin-client's `users` resource sends
 * (`http.ts` — error bodies only up to the cap, and a write's 2xx body is not read), and converts every call at the
 * boundary with {@link call}. The model type is admin-client's {@link UserRepresentation}, exposed as is (reuse of
 * a stable Keycloak type — a documented hiding exception, isomorphic with the Java admin facade).
 */
export class UsersResource {
  /**
   * @internal `AdminClient`가 조립한다 — 소비자 생성 경로가 아니다. `@internal` + `stripInternal`로
   * 방출 `.d.ts`에서 지워, 내부 전송 타입이 공개 표면에 오르지 않게 한다(§4).
   */
  constructor(
    private readonly http: AdminHttp,
    private readonly realm: string,
  ) {}

  /** Creates a user and returns the new user's id. */
  async create(representation: UserRepresentation): Promise<string> {
    return call(() =>
      create(
        this.http,
        adminPath(this.realm, 'users', ''),
        omit({ ...representation, realm: this.realm }, ['realm']),
      ),
    )
  }

  /** Looks up a user by id. `KeycloakNotFoundError` if absent (it does not return null/undefined). */
  async get(id: string): Promise<UserRepresentation> {
    return requireFound(
      await call(() => readOne<UserRepresentation>(this.http, adminPath(this.realm, 'users', id))),
      `User not found: ${id}`,
    )
  }

  /**
   * Searches users by an optional username (pagination first/max). ⚠️ `username` is a **substring** match — `alice`
   * also finds `malice` — so do not take the first result as "the" user; for an exact lookup use
   * {@link findByUsername}.
   */
  async search(username?: string, first = 0, max = 100): Promise<UserRepresentation[]> {
    return call(() =>
      read<UserRepresentation[]>(this.http, adminPath(this.realm, 'users', ''), [
        ['username', username],
        ['first', first],
        ['max', max],
      ]),
    )
  }

  /**
   * Looks up the one user whose username is exactly `username` (`exact=true`) — `null` when there is none. Keycloak
   * keeps usernames unique within a realm, so it asks for at most 2 (`max=2`; with 1, a single result and a truncated
   * list could not be told apart): if 2 arrive, it throws {@link KeycloakConflictError} instead of picking the first.
   * An empty `username` is sent as `username=` (it matches nobody) — it never becomes an unfiltered list. Errors are
   * converted as {@link search} converts them.
   */
  async findByUsername(username: string): Promise<UserRepresentation | null> {
    const found = await call(() =>
      read<UserRepresentation[]>(this.http, adminPath(this.realm, 'users', ''), [
        ['exact', true],
        ['first', 0],
        ['max', 2], // 유일성 위반 탐지용 — 1 이면 잘림과 구분할 수 없다
        ['username', username ?? '', true],
      ]),
    )
    if (found.length > 1) {
      throw new KeycloakConflictError('exact username lookup returned more than one user')
    }
    return found[0] ?? null
  }

  async update(id: string, representation: UserRepresentation): Promise<void> {
    await call(() =>
      write(this.http, 'PUT', adminPath(this.realm, 'users', id), orEmpty(representation)),
    )
  }

  async delete(id: string): Promise<void> {
    await call(() => write(this.http, 'DELETE', adminPath(this.realm, 'users', id), {}))
  }

  /**
   * The realm roles mapped **directly** to the user (`/role-mappings/realm`) — roles reached through a composite role or
   * a group are not listed.
   */
  async realmRoles(userId: string): Promise<RoleRepresentation[]> {
    return call(() => read<RoleRepresentation[]>(this.http, realmRolesPath(this.realm, userId)))
  }

  /**
   * Maps realm roles to the user. Pass the representations a lookup returned (`roles.get(name)` — `id` and `name`);
   * the SDK does not resolve names.
   */
  async addRealmRoles(userId: string, roles: RoleRepresentation[]): Promise<void> {
    await call(() => write(this.http, 'POST', realmRolesPath(this.realm, userId), roles))
  }

  /** Removes realm role mappings from the user — the same representations {@link addRealmRoles} takes. */
  async removeRealmRoles(userId: string, roles: RoleRepresentation[]): Promise<void> {
    await call(() => write(this.http, 'DELETE', realmRolesPath(this.realm, userId), roles))
  }

  /** The groups the user is a member of (pagination first/max). */
  async groups(userId: string, first = 0, max = 100): Promise<GroupRepresentation[]> {
    return call(() =>
      read<GroupRepresentation[]>(this.http, adminPath(this.realm, 'users', userId, 'groups'), [
        ['first', first],
        ['max', max],
      ]),
    )
  }

  /** Adds the user to the group. */
  async joinGroup(userId: string, groupId: string): Promise<void> {
    await call(() =>
      write(this.http, 'PUT', adminPath(this.realm, 'users', userId, 'groups', groupId), {}),
    )
  }

  /** Removes the user from the group. */
  async leaveGroup(userId: string, groupId: string): Promise<void> {
    await call(() =>
      write(this.http, 'DELETE', adminPath(this.realm, 'users', userId, 'groups', groupId), {}),
    )
  }
}

/** `/users/{id}/role-mappings/realm` — the user's direct realm role mappings. */
function realmRolesPath(realm: string, userId: string): string {
  return adminPath(realm, 'users', userId, 'role-mappings', 'realm')
}
