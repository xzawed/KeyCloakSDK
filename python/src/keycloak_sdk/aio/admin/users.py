"""`AsyncUsersResource` — user CRUD, realm and client role mappings, group membership,
credentials and sessions (async). Wraps the `a_*` methods of `KeycloakAdmin` and converts
python-keycloak exceptions to SDK exceptions with `acall`.
The async mirror of sync `UsersResource`."""

from __future__ import annotations

from typing import Any

from keycloak import KeycloakAdmin

from ..._internal.admin_path import path_segment
from ..._internal.exact_username import exact_username_query, single_user
from ...admin._translate import encodable, role_list
from ._translate import acreate_call, aget_call, alist_call, awrite_call


class AsyncUsersResource:
    """User management (async). `admin` is injected as `AsyncAdminClient.raw` (or a test
    mock)."""

    def __init__(self, admin: KeycloakAdmin) -> None:
        self._admin = admin

    async def create(self, rep: dict[str, Any]) -> str:
        """Creates a user and returns its id — the one the answer's `Location` names, resolved
        against the request URL (the last path segment, in the users collection). Raises
        `KeycloakTransportError` when it names none. The segment is percent-decoded as UTF-8
        (unchanged when it does not decode); a sent `id` is not read."""
        encodable(rep)
        return await acreate_call(self._admin.a_create_user(rep))

    async def get(self, user_id: str) -> dict[str, Any] | None:
        """Looks up a user by `user_id`. If it does not exist, `KeycloakNotFoundError`
        propagates (None is not returned)."""
        segment = path_segment(user_id)
        return await aget_call(self._admin.a_get_user(segment))

    async def search(
        self, username: str | None = None, first: int = 0, max: int = 100
    ) -> list[dict[str, Any]]:
        """Lists users. `username` is a **substring** match (Keycloak's default) — for an exact
        match use `find_by_username`."""
        query: dict[str, Any] = {"first": first, "max": max}
        if username is not None:
            query["username"] = username
        return await alist_call(self._admin.a_get_users(query))

    async def find_by_username(self, username: str) -> dict[str, Any] | None:
        """Gets a single user by **exact** username match. `None` when there is none — the
        async mirror of sync `UsersResource.find_by_username` (two results raise
        `KeycloakConflictError` instead of picking the first)."""
        query = exact_username_query(username)
        return single_user(await alist_call(self._admin.a_get_users(query)))

    async def update(self, user_id: str, rep: dict[str, Any]) -> None:
        segment = path_segment(user_id)
        encodable(rep)
        await awrite_call(self._admin.a_update_user(segment, rep))

    async def delete(self, user_id: str) -> None:
        segment = path_segment(user_id)
        await awrite_call(self._admin.a_delete_user(segment))

    async def realm_roles(self, user_id: str) -> list[dict[str, Any]]:
        """Lists the realm roles mapped **directly** to the user — the async mirror of sync
        `UsersResource.realm_roles` (not the effective roles)."""
        segment = path_segment(user_id)
        return await alist_call(self._admin.a_get_realm_roles_of_user(segment))

    async def add_realm_roles(self, user_id: str, roles: list[dict[str, Any]]) -> None:
        """Maps realm roles (role representations, as `roles.get(name)` returns: both `id` and
        `name`) to the user. An empty list maps nothing; `None` raises
        `KeycloakTransportError`."""
        segment = path_segment(user_id)
        role_list(roles)
        await awrite_call(self._admin.a_assign_realm_roles(segment, roles))

    async def remove_realm_roles(self, user_id: str, roles: list[dict[str, Any]]) -> None:
        """Removes direct realm role mappings (role representations) from the user. An empty list
        removes nothing; `None` raises `KeycloakTransportError` (Keycloak would read a null body
        as every realm mapping)."""
        segment = path_segment(user_id)
        role_list(roles)
        await awrite_call(self._admin.a_delete_realm_roles_of_user(segment, roles))

    async def groups(self, user_id: str, first: int = 0, max: int = 100) -> list[dict[str, Any]]:
        """Lists one page of the user's groups (brief representations) — the async mirror of sync
        `UsersResource.groups`; always sends `first` and `max` (one request)."""
        segment = path_segment(user_id)
        query: dict[str, Any] = {"first": first, "max": max}
        return await alist_call(
            self._admin.a_get_user_groups(segment, query, brief_representation=True)
        )

    async def join_group(self, user_id: str, group_id: str) -> None:
        """Adds the user to the group."""
        user = path_segment(user_id)
        group = path_segment(group_id)
        await awrite_call(self._admin.a_group_user_add(user, group))

    async def leave_group(self, user_id: str, group_id: str) -> None:
        """Removes the user from the group."""
        user = path_segment(user_id)
        group = path_segment(group_id)
        await awrite_call(self._admin.a_group_user_remove(user, group))

    async def client_roles(self, user_id: str, client_uuid: str) -> list[dict[str, Any]]:
        """Lists the roles of one client mapped **directly** to the user
        (`role-mappings/clients/{client_uuid}`) — not the effective roles reached through
        composites or groups. `client_uuid` is the client's internal UUID, not its `clientId`."""
        user = path_segment(user_id)
        client = path_segment(client_uuid)
        return await alist_call(self._admin.a_get_client_roles_of_user(user, client))

    async def add_client_roles(
        self, user_id: str, client_uuid: str, roles: list[dict[str, Any]]
    ) -> None:
        """Maps client roles to the user. `roles` are role representations — pass what
        `clients.get_role(id, name)` returns: Keycloak needs both `id` and `name` (either alone is
        a 404). An empty list maps nothing; `None` raises `KeycloakTransportError`."""
        user = path_segment(user_id)
        client = path_segment(client_uuid)
        role_list(roles)
        await awrite_call(self._admin.a_assign_client_role(user, client, roles))

    async def remove_client_roles(
        self, user_id: str, client_uuid: str, roles: list[dict[str, Any]]
    ) -> None:
        """Removes direct client role mappings from the user. `roles` are role representations,
        as for `add_client_roles`. An empty list removes nothing; `None` raises
        `KeycloakTransportError` (Keycloak would read a null body as every mapping of that
        client)."""
        user = path_segment(user_id)
        client = path_segment(client_uuid)
        role_list(roles)
        await awrite_call(self._admin.a_delete_client_roles_of_user(user, client, roles))

    async def reset_password(self, user_id: str, password: str, temporary: bool) -> None:
        """Sets the user's password. With `temporary=True` the user must change it at the next
        login. A password the realm's policy refuses is a `KeycloakAdminError` (HTTP 400)."""
        segment = path_segment(user_id)
        encodable([password, temporary])
        await awrite_call(self._admin.a_set_user_password(segment, password, temporary))

    async def credentials(self, user_id: str) -> list[dict[str, Any]]:
        """Lists the user's stored credentials (credential representations: `id`, `type`, … — no
        secret value)."""
        segment = path_segment(user_id)
        return await alist_call(self._admin.a_get_credentials(segment))

    async def delete_credential(self, user_id: str, credential_id: str) -> None:
        """Deletes one stored credential, addressed by the `id` that `credentials` lists."""
        user = path_segment(user_id)
        credential = path_segment(credential_id)
        await awrite_call(self._admin.a_delete_credential(user, credential))

    async def sessions(self, user_id: str) -> list[dict[str, Any]]:
        """Lists the user's **online** sessions (user session representations) — offline sessions
        are not included."""
        segment = path_segment(user_id)
        return await alist_call(self._admin.a_get_sessions(segment))

    async def logout(self, user_id: str) -> None:
        """Ends all of the user's sessions."""
        segment = path_segment(user_id)
        await awrite_call(self._admin.a_user_logout(segment))
