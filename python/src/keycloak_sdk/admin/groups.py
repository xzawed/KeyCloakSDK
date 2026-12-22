"""`GroupsResource` — group CRUD and group members. Wraps `KeycloakAdmin` and converts
python-keycloak exceptions to SDK exceptions with `_translate.call`."""

from __future__ import annotations

import builtins
from typing import Any

from keycloak import KeycloakAdmin

from .._internal.admin_path import path_segment
from ._translate import create_call, encodable, get_call, list_call, write_call


class GroupsResource:
    """Group management. `admin` is injected as `AdminClient.raw` (or a test mock)."""

    def __init__(self, admin: KeycloakAdmin) -> None:
        self._admin = admin

    def create(self, rep: dict[str, Any]) -> str:
        """Creates a group and returns its id — the one the answer's `Location` names, resolved
        against the request URL (the last path segment, in the groups collection). Raises
        `KeycloakTransportError` when it names none. The segment is percent-decoded as UTF-8
        (unchanged when it does not decode); a sent `id` is not read."""
        # python-keycloak's create_group() returns None for an answer without a Location — the
        # facade reads the id from the answer itself (`create_call`), so that is the no-id error.
        encodable(rep)
        return create_call(lambda: self._admin.create_group(rep))

    def get(self, group_id: str) -> dict[str, Any] | None:
        """Looks up a group by `group_id`. If it does not exist, `KeycloakNotFoundError`
        propagates (None is not returned)."""
        segment = path_segment(group_id)
        return get_call(lambda: self._admin.get_group(segment))

    def list(self, first: int = 0, max: int = 100) -> list[dict[str, Any]]:
        return list_call(lambda: self._admin.get_groups({"first": first, "max": max}))

    def update(self, group_id: str, rep: dict[str, Any]) -> None:
        """Updates the group, addressed by id. A new name in `rep["name"]` is a rename.

        Do not merge the path (`group_id`) and the body (`rep`).
        """
        segment = path_segment(group_id)
        encodable(rep)
        write_call(lambda: self._admin.update_group(segment, rep))

    def delete(self, group_id: str) -> None:
        segment = path_segment(group_id)
        write_call(lambda: self._admin.delete_group(segment))

    def members(
        self, group_id: str, first: int = 0, max: int = 100
    ) -> builtins.list[dict[str, Any]]:
        """Lists one page of the group's members (user representations). Always sends `first`
        and `max`: exactly one request, never every page."""
        # `builtins.list` — in this class body `list` is the method above, not the type.
        segment = path_segment(group_id)
        query: dict[str, Any] = {"first": first, "max": max}
        return list_call(lambda: self._admin.get_group_members(segment, query))
