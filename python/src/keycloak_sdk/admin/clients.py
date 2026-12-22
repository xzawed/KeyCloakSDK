"""`ClientsResource` — client CRUD, client roles and the client secret. Wraps
`KeycloakAdmin` and converts python-keycloak exceptions to SDK exceptions with `_translate.call`.

`id` is the client's internal UUID (identical to python-keycloak's `client_id` parameter name,
but actually a UUID), and `client_id` is the OAuth2 clientId string —
`find_by_client_id` handles the string→UUID lookup.
"""

from __future__ import annotations

from typing import Any

from keycloak import KeycloakAdmin

from .._internal.admin_path import path_segment
from ._translate import create_call, encodable, get_call, list_call, write_call


class ClientsResource:
    """Client management. `admin` is injected as `AdminClient.raw` (or a test mock)."""

    def __init__(self, admin: KeycloakAdmin) -> None:
        self._admin = admin

    def create(self, rep: dict[str, Any]) -> str:
        """Creates a client and returns its internal UUID — the one the answer's `Location` names,
        resolved against the request URL (the last path segment, in the clients collection). Raises
        `KeycloakTransportError` when it names none. The id returned is `rep["id"]` when that is
        a non-empty string (Keycloak stores a sent client id verbatim), else the `Location`
        segment percent-decoded as UTF-8 (unchanged when it does not decode)."""
        encodable(rep)
        return create_call(lambda: self._admin.create_client(rep), rep)

    def get(self, id: str) -> dict[str, Any] | None:
        """Looks up a client by its internal UUID (`id`). If it does not exist,
        `KeycloakNotFoundError` propagates (None is not returned)."""
        segment = path_segment(id)
        return get_call(lambda: self._admin.get_client(segment))

    def find_by_client_id(self, client_id: str) -> str | None:
        """Looks up the internal UUID by the OAuth2 `clientId` string. `None` if there is none."""
        return list_call(lambda: self._admin.get_client_id(client_id))

    def update(self, id: str, rep: dict[str, Any]) -> None:
        segment = path_segment(id)
        encodable(rep)
        write_call(lambda: self._admin.update_client(segment, rep))

    def delete(self, id: str) -> None:
        segment = path_segment(id)
        write_call(lambda: self._admin.delete_client(segment))

    def roles(self, id: str) -> list[dict[str, Any]]:
        """Lists every role of the client (brief representations — no `attributes`). One request
        without `first`/`max`: the server answers with all of them."""
        segment = path_segment(id)
        return list_call(lambda: self._admin.get_client_roles(segment))

    def get_role(self, id: str, name: str) -> dict[str, Any]:
        """Looks up a client role by name. If it does not exist, `KeycloakNotFoundError`
        propagates (None is not returned)."""
        client = path_segment(id)
        role = path_segment(name)
        return get_call(lambda: self._admin.get_client_role(client, role))

    def create_role(self, id: str, rep: dict[str, Any]) -> None:
        """Creates a client role. Returns nothing, as `roles.create` — the role is addressed by
        its name (`get_role`)."""
        client = path_segment(id)
        encodable(rep)
        write_call(lambda: self._admin.create_client_role(client, rep))

    def update_role(self, id: str, current_name: str, rep: dict[str, Any]) -> None:
        """Updates the client role addressed by its current name. A new name in `rep["name"]` is
        a rename.

        Do not merge the path (`current_name`) and the body (`rep`).
        """
        client = path_segment(id)
        role = path_segment(current_name)
        encodable(rep)
        write_call(lambda: self._admin.update_client_role(client, role, rep))

    def delete_role(self, id: str, name: str) -> None:
        client = path_segment(id)
        role = path_segment(name)
        write_call(lambda: self._admin.delete_client_role(client, role))

    def get_secret(self, id: str) -> dict[str, Any]:
        """Gets the client secret as a credential representation (`type`, `value`). For a public
        client there is no `value`."""
        segment = path_segment(id)
        return get_call(lambda: self._admin.get_client_secrets(segment))

    def regenerate_secret(self, id: str) -> dict[str, Any]:
        """Generates a new client secret and returns it as a credential representation (`type`,
        `value`). The current secret stops working at once. On a public client Keycloak still
        creates one."""
        segment = path_segment(id)
        return get_call(lambda: self._admin.generate_client_secrets(segment))
