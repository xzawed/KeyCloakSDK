"""`AsyncClientsResource` — client CRUD, client roles and the client secret (async). Wraps
the `a_*` methods of `KeycloakAdmin` and converts python-keycloak exceptions to SDK exceptions with
`acall`. The async mirror of sync `ClientsResource`.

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

    async def roles(self, id: str) -> list[dict[str, Any]]:
        """Lists every role of the client (brief representations — no `attributes`). One request
        without `first`/`max`: the server answers with all of them."""
        segment = path_segment(id)
        return await alist_call(self._admin.a_get_client_roles(segment))

    async def get_role(self, id: str, name: str) -> dict[str, Any]:
        """Looks up a client role by name. If it does not exist, `KeycloakNotFoundError`
        propagates (None is not returned)."""
        client = path_segment(id)
        role = path_segment(name)
        return await aget_call(self._admin.a_get_client_role(client, role))

    async def create_role(self, id: str, rep: dict[str, Any]) -> None:
        """Creates a client role. Returns nothing, as `roles.create` — the role is addressed by
        its name (`get_role`)."""
        client = path_segment(id)
        encodable(rep)
        await awrite_call(self._admin.a_create_client_role(client, rep))

    async def update_role(self, id: str, current_name: str, rep: dict[str, Any]) -> None:
        """Updates the client role addressed by its current name. A new name in `rep["name"]` is
        a rename.

        Do not merge the path (`current_name`) and the body (`rep`).
        """
        client = path_segment(id)
        role = path_segment(current_name)
        encodable(rep)
        await awrite_call(self._admin.a_update_client_role(client, role, rep))

    async def delete_role(self, id: str, name: str) -> None:
        client = path_segment(id)
        role = path_segment(name)
        await awrite_call(self._admin.a_delete_client_role(client, role))

    async def get_secret(self, id: str) -> dict[str, Any]:
        """Gets the client secret as a credential representation (`type`, `value`). For a public
        client there is no `value`."""
        segment = path_segment(id)
        return await aget_call(self._admin.a_get_client_secrets(segment))

    async def regenerate_secret(self, id: str) -> dict[str, Any]:
        """Generates a new client secret and returns it as a credential representation (`type`,
        `value`). The current secret stops working at once. On a public client Keycloak still
        creates one."""
        segment = path_segment(id)
        return await aget_call(self._admin.a_generate_client_secrets(segment))
