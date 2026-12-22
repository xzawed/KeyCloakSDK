"""`UsersResource` — user CRUD, realm and client role mappings, group membership, credentials
and sessions. Wraps `KeycloakAdmin` and converts python-keycloak exceptions to SDK exceptions with
`_translate.call`."""

from __future__ import annotations

from typing import Any

from keycloak import KeycloakAdmin

from .._internal.admin_path import path_segment
from .._internal.exact_username import exact_username_query, single_user
from ._translate import create_call, encodable, get_call, list_call, role_list, write_call


class UsersResource:
    """User management. `admin` is injected as `AdminClient.raw` (or a test mock)."""

    def __init__(self, admin: KeycloakAdmin) -> None:
        self._admin = admin

    def create(self, rep: dict[str, Any]) -> str:
        """Creates a user and returns its id — the one the answer's `Location` names, resolved
        against the request URL (the last path segment, in the users collection). Raises
        `KeycloakTransportError` when it names none. The segment is percent-decoded as UTF-8
        (unchanged when it does not decode); a sent `id` is not read."""
        encodable(rep)
        return create_call(lambda: self._admin.create_user(rep))

    def get(self, user_id: str) -> dict[str, Any] | None:
        """Looks up a user by `user_id`. If it does not exist, `KeycloakNotFoundError`
        propagates (None is not returned)."""
        segment = path_segment(user_id)
        return get_call(lambda: self._admin.get_user(segment))

    def search(
        self, username: str | None = None, first: int = 0, max: int = 100
    ) -> list[dict[str, Any]]:
        """Lists users. `username` is a **substring** match (Keycloak's default) — for an exact
        match use `find_by_username`."""
        query: dict[str, Any] = {"first": first, "max": max}
        if username is not None:
            query["username"] = username
        return list_call(lambda: self._admin.get_users(query))

    def find_by_username(self, username: str) -> dict[str, Any] | None:
        """Gets a single user by **exact** username match. `None` when there is none.

        Sends `exact=true&first=0&max=2&username=<username>`. Keycloak keeps usernames unique
        within a realm, so the answer has 0 or 1 entries; `max=2` tells one real result from a
        truncated list. Two results break that invariant: `KeycloakConflictError` (HTTP 409 class,
        no `keycloak_error`) is raised instead of picking the first. Errors are translated as
        `search`'s are."""
        query = exact_username_query(username)
        return single_user(list_call(lambda: self._admin.get_users(query)))

    def update(self, user_id: str, rep: dict[str, Any]) -> None:
        segment = path_segment(user_id)
        encodable(rep)
        write_call(lambda: self._admin.update_user(segment, rep))

    def delete(self, user_id: str) -> None:
        segment = path_segment(user_id)
        write_call(lambda: self._admin.delete_user(segment))

    def realm_roles(self, user_id: str) -> list[dict[str, Any]]:
        """Lists the realm roles mapped **directly** to the user (`role-mappings/realm`) — not the
        effective roles reached through composites or groups."""
        segment = path_segment(user_id)
        return list_call(lambda: self._admin.get_realm_roles_of_user(segment))

    def add_realm_roles(self, user_id: str, roles: list[dict[str, Any]]) -> None:
        """Maps realm roles to the user. `roles` are role representations — pass what
        `roles.get(name)` returns: Keycloak needs both `id` and `name` (either alone is a 404).
        An empty list maps nothing; `None` raises `KeycloakTransportError`."""
        segment = path_segment(user_id)
        role_list(roles)
        write_call(lambda: self._admin.assign_realm_roles(segment, roles))

    def remove_realm_roles(self, user_id: str, roles: list[dict[str, Any]]) -> None:
        """Removes direct realm role mappings from the user. `roles` are role representations,
        as for `add_realm_roles`. An empty list removes nothing; `None` raises
        `KeycloakTransportError` (Keycloak would read a null body as every realm mapping)."""
        segment = path_segment(user_id)
        role_list(roles)
        write_call(lambda: self._admin.delete_realm_roles_of_user(segment, roles))

    def groups(self, user_id: str, first: int = 0, max: int = 100) -> list[dict[str, Any]]:
        """Lists one page of the groups the user is a member of, as brief representations
        (Keycloak's default for this endpoint — no `attributes`). Always sends `first` and `max`:
        exactly one request, never every page."""
        segment = path_segment(user_id)
        query: dict[str, Any] = {"first": first, "max": max}
        return list_call(
            lambda: self._admin.get_user_groups(segment, query, brief_representation=True)
        )

    def join_group(self, user_id: str, group_id: str) -> None:
        """Adds the user to the group."""
        user = path_segment(user_id)
        group = path_segment(group_id)
        write_call(lambda: self._admin.group_user_add(user, group))

    def leave_group(self, user_id: str, group_id: str) -> None:
        """Removes the user from the group."""
        user = path_segment(user_id)
        group = path_segment(group_id)
        write_call(lambda: self._admin.group_user_remove(user, group))

    def client_roles(self, user_id: str, client_uuid: str) -> list[dict[str, Any]]:
        """Lists the roles of one client mapped **directly** to the user
        (`role-mappings/clients/{client_uuid}`) — not the effective roles reached through
        composites or groups. `client_uuid` is the client's internal UUID, not its `clientId`."""
        user = path_segment(user_id)
        client = path_segment(client_uuid)
        return list_call(lambda: self._admin.get_client_roles_of_user(user, client))

    def add_client_roles(self, user_id: str, client_uuid: str, roles: list[dict[str, Any]]) -> None:
        """Maps client roles to the user. `roles` are role representations — pass what
        `clients.get_role(id, name)` returns: Keycloak needs both `id` and `name` (either alone is
        a 404). An empty list maps nothing; `None` raises `KeycloakTransportError`."""
        user = path_segment(user_id)
        client = path_segment(client_uuid)
        role_list(roles)
        write_call(lambda: self._admin.assign_client_role(user, client, roles))

    def remove_client_roles(
        self, user_id: str, client_uuid: str, roles: list[dict[str, Any]]
    ) -> None:
        """Removes direct client role mappings from the user. `roles` are role representations,
        as for `add_client_roles`. An empty list removes nothing; `None` raises
        `KeycloakTransportError` (Keycloak would read a null body as every mapping of that
        client)."""
        user = path_segment(user_id)
        client = path_segment(client_uuid)
        role_list(roles)
        write_call(lambda: self._admin.delete_client_roles_of_user(user, client, roles))

    def reset_password(self, user_id: str, password: str, temporary: bool) -> None:
        """Sets the user's password. With `temporary=True` the user must change it at the next
        login. A password the realm's policy refuses is a `KeycloakAdminError` (HTTP 400)."""
        segment = path_segment(user_id)
        encodable([password, temporary])
        write_call(lambda: self._admin.set_user_password(segment, password, temporary))

    def credentials(self, user_id: str) -> list[dict[str, Any]]:
        """Lists the user's stored credentials (credential representations: `id`, `type`, … — no
        secret value)."""
        segment = path_segment(user_id)
        return list_call(lambda: self._admin.get_credentials(segment))

    def delete_credential(self, user_id: str, credential_id: str) -> None:
        """Deletes one stored credential, addressed by the `id` that `credentials` lists."""
        user = path_segment(user_id)
        credential = path_segment(credential_id)
        write_call(lambda: self._admin.delete_credential(user, credential))

    def sessions(self, user_id: str) -> list[dict[str, Any]]:
        """Lists the user's **online** sessions (user session representations) — offline sessions
        are not included."""
        segment = path_segment(user_id)
        return list_call(lambda: self._admin.get_sessions(segment))

    def logout(self, user_id: str) -> None:
        """Ends all of the user's sessions."""
        segment = path_segment(user_id)
        write_call(lambda: self._admin.user_logout(segment))
