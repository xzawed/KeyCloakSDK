"""`AsyncRealmAdmin` — the async mirror of `RealmAdmin` (`AsyncAdminClient.for_realm`)."""

from __future__ import annotations

from collections.abc import Callable

from keycloak import KeycloakAdmin

from ..._internal.realm_segment import realm_segment, require_realm
from ..._internal.realm_view import realm_view
from .clients import AsyncClientsResource
from .groups import AsyncGroupsResource
from .roles import AsyncRolesResource
from .users import AsyncUsersResource


class AsyncRealmAdmin:
    """The users, clients, roles and groups of one realm, administered with the token, connections
    and settings of the `AsyncAdminClient` it came from. Get one from `AsyncAdminClient.for_realm` —
    do not construct it. It holds nothing to close: closing the `AsyncAdminClient` ends it too."""

    def __init__(self, realm: str, raw: Callable[[], KeycloakAdmin]) -> None:
        require_realm(realm)  # sync 미러와 같다(`admin/realm_admin.py`)
        self._realm = realm
        self._segment = realm_segment(realm)
        self._raw = raw

    def _admin(self) -> KeycloakAdmin:
        return realm_view(self._raw(), self._segment)

    @property
    def users(self) -> AsyncUsersResource:
        return AsyncUsersResource(self._admin())

    @property
    def clients(self) -> AsyncClientsResource:
        return AsyncClientsResource(self._admin())

    @property
    def roles(self) -> AsyncRolesResource:
        return AsyncRolesResource(self._admin())

    @property
    def groups(self) -> AsyncGroupsResource:
        return AsyncGroupsResource(self._admin())

    def __repr__(self) -> str:
        return f"AsyncRealmAdmin(realm={self._realm!r})"
