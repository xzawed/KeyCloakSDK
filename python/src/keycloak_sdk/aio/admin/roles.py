"""`AsyncRolesResource` — realm role CRUD (async). Wraps the `a_*` methods of `KeycloakAdmin`
and converts python-keycloak exceptions to SDK exceptions with `acall`.
The async mirror of sync `RolesResource`."""

from __future__ import annotations

from typing import Any

from keycloak import KeycloakAdmin

from ..._internal.admin_path import path_segment
from ...admin._translate import encodable
from ._translate import aget_call, alist_call, awrite_call


class AsyncRolesResource:
    """Realm role management (async). `admin` is injected as `AsyncAdminClient.raw` (or a test
    mock)."""

    def __init__(self, admin: KeycloakAdmin) -> None:
        self._admin = admin

    async def create(self, rep: dict[str, Any]) -> None:
        # 이름으로 주소를 잡는 create — sync `RolesResource.create` 와 같이 Location 규칙 밖이다.
        encodable(rep)
        await awrite_call(self._admin.a_create_realm_role(rep))

    async def get(self, name: str) -> dict[str, Any] | None:
        """Looks up a role by name. If it does not exist, `KeycloakNotFoundError` propagates
        (None is not returned)."""
        segment = path_segment(name)
        return await aget_call(self._admin.a_get_realm_role(segment))

    async def list(self) -> list[dict[str, Any]]:
        return await alist_call(self._admin.a_get_realm_roles())

    async def update(self, name: str, rep: dict[str, Any]) -> None:
        """Updates the role, addressed by its current name (path/body kept separate — rename
        possible)."""
        segment = path_segment(name)
        encodable(rep)
        await awrite_call(self._admin.a_update_realm_role(segment, rep))

    async def delete(self, name: str) -> None:
        segment = path_segment(name)
        await awrite_call(self._admin.a_delete_realm_role(segment))
