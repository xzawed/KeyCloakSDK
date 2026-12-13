"""`KeycloakAdmin` 의 default-role 조회 — 연결이 쥔 realm 조각을 이름으로 되돌려 찾는다.

두 `AdminClient` 는 python-keycloak 7.1.1 `KeycloakAdmin` 에
`realm_name=realm_segment(config.realm)` 을 넘긴다(묶음 z2 — 그 값이 토큰 URL 과 모든 admin
URL 패턴에 `str.format` 된다). 그런데 상위 `get_default_realm_role_id`(sync · `a_`)는 그 값을
**이름**으로 써 `default-roles-<realm>` 을 찾는다 — 인코딩이 필요한 realm
(`my realm` · `한글Realm` · `%2e%2e`)에서는 Keycloak 의 역할 이름
(`default-roles-my realm` · `default-roles-한글realm` · `default-roles-%2e%2e`)과 맞지 않아
`IndexError` 였다(Keycloak 26.6 실측).

이 하위 클래스는 그 두 메서드만 바꾼다 — 같은 알고리즘 · 같은 실패(없는 역할은 여전히
`IndexError`)이고, 찾는 이름만 `realm_name_of` 로 되돌린 realm 이다.
"""

from __future__ import annotations

import functools
from typing import cast
from urllib.parse import unquote

from keycloak import KeycloakAdmin

from ..exceptions import KeycloakConfigError
from .realm_segment import realm_segment


def realm_name_of(value: str) -> str:
    """연결의 `realm_name` → realm 이름. `value` 가 어떤 이름의 SDK 정규 조각일 때만 되돌린다.

    정규 조각이 아닌 값(소비자의 `change_current_realm("a%41b")` 따위)은 그대로 둔다 — 상위 동작.
    """
    name = unquote(value)
    try:
        canonical = realm_segment(name)
    except KeycloakConfigError:  # 날것 짝 없는 서로게이트 — UTF-8 이 없어 조각이 될 수 없다
        return value
    return name if canonical == value else value


def default_role_name(realm_name: str | None) -> str:
    """찾을 역할 이름. 상위처럼 소문자로 — `None`(상위 타입이 허용한다)도 상위처럼 `none` 이다."""
    name = realm_name if realm_name is None else realm_name_of(realm_name)
    return f"default-roles-{name}".lower()


def _sdk_admin_type() -> type[KeycloakAdmin]:
    """`get_default_realm_role_id` · `a_get_default_realm_role_id` 만 바꾼 `KeycloakAdmin`.

    `admin_guard._watched_type` 과 같은 규약이다 — 이름·모듈·덮은 메서드의 이름·문서·서명이
    `KeycloakAdmin` 그대로라 `raw` 는 §4(b) 탈출구, 곧 python-keycloak 의 객체로 보이고 분류된다.
    `class` 문으로 두면 SDK 모듈의 타입이 되어 걷기 도구(`test_facade_dump` ·
    `test_hostile_path_matrix`)가 상위 메서드 전부를 SDK 표면으로 세고, 상위 예외가 경계를
    넘었다고 판정한다.
    """

    def get_default_realm_role_id(self: KeycloakAdmin) -> str:
        all_realm_roles = self.get_realm_roles()
        needle = default_role_name(self.connection.realm_name)
        default_realm_roles = [role for role in all_realm_roles if role["name"] == needle]
        role_id: str = default_realm_roles[0]["id"]  # 없으면 상위와 같이 IndexError
        return role_id

    async def a_get_default_realm_role_id(self: KeycloakAdmin) -> str:
        all_realm_roles = await self.a_get_realm_roles()
        needle = default_role_name(self.connection.realm_name)
        default_realm_roles = [role for role in all_realm_roles if role["name"] == needle]
        role_id: str = default_realm_roles[0]["id"]  # 없으면 상위와 같이 IndexError
        return role_id

    namespace = {
        "__module__": KeycloakAdmin.__module__,
        "__qualname__": KeycloakAdmin.__qualname__,
        "get_default_realm_role_id": functools.wraps(KeycloakAdmin.get_default_realm_role_id)(
            get_default_realm_role_id
        ),
        "a_get_default_realm_role_id": functools.wraps(KeycloakAdmin.a_get_default_realm_role_id)(
            a_get_default_realm_role_id
        ),
    }
    return cast("type[KeycloakAdmin]", type(KeycloakAdmin.__name__, (KeycloakAdmin,), namespace))


SdkKeycloakAdmin = _sdk_admin_type()
