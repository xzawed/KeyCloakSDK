"""`AsyncUsersResource` — user CRUD (async). Wraps the `a_*` methods of `KeycloakAdmin` and
converts python-keycloak exceptions to SDK exceptions with `acall`. The async mirror of sync
`UsersResource`."""

from __future__ import annotations

from typing import Any

from keycloak import KeycloakAdmin

from ..._internal.admin_path import path_segment
from ...admin._translate import encodable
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
        query: dict[str, Any] = {"first": first, "max": max}
        if username is not None:
            query["username"] = username
        return await alist_call(self._admin.a_get_users(query))

    async def update(self, user_id: str, rep: dict[str, Any]) -> None:
        segment = path_segment(user_id)
        encodable(rep)
        await awrite_call(self._admin.a_update_user(segment, rep))

    async def delete(self, user_id: str) -> None:
        segment = path_segment(user_id)
        await awrite_call(self._admin.a_delete_user(segment))
