"""`AsyncClientsResource` — client CRUD (async). Wraps the `a_*` methods of `KeycloakAdmin` and
converts python-keycloak exceptions to SDK exceptions with `acall`.
The async mirror of sync `ClientsResource`.

`id` is the client's internal UUID, and `client_id` is the OAuth2 clientId string —
`find_by_client_id` handles the string→UUID lookup.
"""

from __future__ import annotations

from typing import Any

from keycloak import KeycloakAdmin

from ..._internal.admin_path import path_segment
from ...admin._translate import encodable
from ._translate import acreate_call, aget_call, alist_call, awrite_call


class AsyncClientsResource:
    """Client management (async). `admin` is injected as `AsyncAdminClient.raw` (or a test
    mock)."""

    def __init__(self, admin: KeycloakAdmin) -> None:
        self._admin = admin

    async def create(self, rep: dict[str, Any]) -> str:
        """Creates a client and returns its internal UUID — the one the answer's `Location` names,
        resolved against the request URL (the last path segment, in the clients collection). Raises
        `KeycloakTransportError` when it names none. The id returned is `rep["id"]` when that is
        a non-empty string (Keycloak stores a sent client id verbatim), else the `Location`
        segment percent-decoded as UTF-8 (unchanged when it does not decode)."""
        encodable(rep)
        return await acreate_call(self._admin.a_create_client(rep), rep)

    async def get(self, id: str) -> dict[str, Any] | None:
        """Looks up a client by its internal UUID (`id`). If it does not exist,
        `KeycloakNotFoundError` propagates (None is not returned)."""
        segment = path_segment(id)
        return await aget_call(self._admin.a_get_client(segment))

    async def find_by_client_id(self, client_id: str) -> str | None:
        """Looks up the internal UUID by the OAuth2 `clientId` string. `None` if there is none."""
        return await alist_call(self._admin.a_get_client_id(client_id))

    async def update(self, id: str, rep: dict[str, Any]) -> None:
        segment = path_segment(id)
        encodable(rep)
        await awrite_call(self._admin.a_update_client(segment, rep))

    async def delete(self, id: str) -> None:
        segment = path_segment(id)
        await awrite_call(self._admin.a_delete_client(segment))
