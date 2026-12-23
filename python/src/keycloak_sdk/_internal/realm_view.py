"""다른 realm 의 admin 요청 — 무장된 연결 **하나**를 realm 만 바꿔 보는 `KeycloakAdmin`.

python-keycloak 7.1.1 의 admin 메서드는 전부 `self.connection.realm_name` 으로 경로를 만들고
`self.connection.raw_*`(aio 는 `a_raw_*`)로 보낸다 — realm 은 연결 객체의 상태다. 그래서
`change_current_realm` 은 그 연결을 쓰는 모든 호출(다른 스레드의 것까지)의 realm 을 바꾸고,
admin 이나 연결의 얕은 복사본은 원본에 묶인 훅을 물려받는다(`admin_guard.py` 의 `_OWNER`).

여기서는 아무것도 바꾸지도 복사하지도 않는다. `RealmConnection` 은 `realm_name` 만 스스로 답하고
나머지는 읽을 때마다 원래 admin 의 살아 있는 `connection` 에서 가져온다 — 그 읽기가 곧 무장이므로
(`admin_guard.py` 머리 주석 1) 세션 · 토큰 캐시 · 하드닝 · 401 처리가 전부 그 연결의 것이다. 토큰은
설정한 realm 에서 받는다: 그랜트 객체(`keycloak_openid`)도 그 연결의 것이다.

⚠️ 주입한 `KeycloakAdmin` 하위 클래스가 **덮은 메서드**는 뷰에서 돌지 않는다 — 뷰가 빌리는 것은
연결이지 메서드가 아니다(주입은 시험용이다 — `AdminClient`).
"""

from __future__ import annotations

from typing import Any, cast

from keycloak import KeycloakAdmin, KeycloakOpenIDConnection

from .sdk_keycloak_admin import SdkKeycloakAdmin


class RealmConnection:
    """`realm_name` 은 뷰의 것, 나머지 공개 속성은 `admin.connection` 의 것."""

    __slots__ = ("_admin", "realm_name")

    def __init__(self, admin: KeycloakAdmin, segment: str) -> None:
        self._admin = admin
        self.realm_name = segment

    def __getattr__(self, name: str) -> Any:
        # 비공개 이름은 넘기지 않는다 — 상류 admin 메서드는 읽지 않고, 복사 · 피클이 채워지지 않은
        # `_admin` 을 찾으며 끝없이 되돈다.
        if name.startswith("_"):
            raise AttributeError(name)
        return getattr(self._admin.connection, name)


def realm_view(admin: KeycloakAdmin, segment: str) -> KeycloakAdmin:
    """`admin` 의 연결로 보내되 경로의 realm 이 `segment`(`realm_segment` 의 결과)인
    `KeycloakAdmin`. 네트워크를 타지 않고, 닫을 것도 새로 만들지 않는다."""
    connection = cast("KeycloakOpenIDConnection", RealmConnection(admin, segment))
    return SdkKeycloakAdmin(connection=connection)
