"""`AsyncRealmsResource` — realm CRUD (async). Wraps the `a_*` methods of `KeycloakAdmin` and
converts python-keycloak exceptions to SDK exceptions with `acall`. The async mirror of sync
`RealmsResource`."""

from __future__ import annotations

from typing import Any

from keycloak import KeycloakAdmin

from ..._internal.admin_path import path_segment
from ...admin._translate import encodable
from ._translate import aget_call, alist_call, awrite_call


class AsyncRealmsResource:
    """Realm management (async). `admin` is injected as `AsyncAdminClient.raw` (or a test
    mock)."""

    def __init__(self, admin: KeycloakAdmin) -> None:
        self._admin = admin

    async def create(self, rep: dict[str, Any]) -> None:
        encodable(rep)
        await awrite_call(self._admin.a_create_realm(rep))

    async def get(self, realm_name: str) -> dict[str, Any] | None:
        """Looks up a realm by name. If it does not exist, `KeycloakNotFoundError` propagates
        (None is not returned)."""
        segment = path_segment(realm_name)
        return await aget_call(self._admin.a_get_realm(segment))

    async def list(self) -> list[dict[str, Any]]:
        """Every realm the caller can see. Isomorphic with sync `RealmsResource.list`."""
        return await alist_call(self._admin.a_get_realms())

    async def update(self, realm_name: str, rep: dict[str, Any]) -> None:
        """Updates the realm, addressed by its current name (path/body kept separate — rename
        possible)."""
        segment = path_segment(realm_name)
        encodable(rep)
        await awrite_call(self._admin.a_update_realm(segment, rep))

    async def delete(self, realm_name: str) -> None:
        segment = path_segment(realm_name)
        await awrite_call(self._admin.a_delete_realm(segment))
