"""`RealmAdmin` — the realm-bound admin resources of another realm (`AdminClient.for_realm`)."""

from __future__ import annotations

from collections.abc import Callable

from keycloak import KeycloakAdmin

from .._internal.realm_segment import realm_segment, require_realm
from .._internal.realm_view import realm_view
from .clients import ClientsResource
from .groups import GroupsResource
from .roles import RolesResource
from .users import UsersResource


class RealmAdmin:
    """The users, clients, roles and groups of one realm, administered with the token, connections
    and settings of the `AdminClient` it came from. Get one from `AdminClient.for_realm` — do not
    construct it. It holds nothing to close: closing the `AdminClient` ends it too."""

    def __init__(self, realm: str, raw: Callable[[], KeycloakAdmin]) -> None:
        require_realm(realm)  # 설정의 realm 과 같은 판정 · 같은 문구 — 요청보다 먼저
        self._realm = realm
        self._segment = realm_segment(realm)
        self._raw = raw  # `AdminClient.raw` 를 쓸 때 읽는다 — 지연 생성 · 닫힘이 그대로 걸린다

    def _admin(self) -> KeycloakAdmin:
        return realm_view(self._raw(), self._segment)

    @property
    def users(self) -> UsersResource:
        return UsersResource(self._admin())

    @property
    def clients(self) -> ClientsResource:
        return ClientsResource(self._admin())

    @property
    def roles(self) -> RolesResource:
        return RolesResource(self._admin())

    @property
    def groups(self) -> GroupsResource:
        return GroupsResource(self._admin())

    def __repr__(self) -> str:
        return f"RealmAdmin(realm={self._realm!r})"
