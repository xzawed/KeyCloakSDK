"""`UsersResource` 단위 테스트. `KeycloakAdmin`을 목으로 주입한다."""

from __future__ import annotations

from unittest.mock import MagicMock

import pytest
from keycloak import KeycloakAdmin
from keycloak.exceptions import KeycloakGetError

from keycloak_sdk.admin.users import UsersResource
from keycloak_sdk.exceptions import KeycloakAdminError, KeycloakNotFoundError


def _admin() -> MagicMock:
    return MagicMock(spec=KeycloakAdmin)


def test_create_returns_id():
    kc = _admin()
    kc.create_user.return_value = "new-id"

    result = UsersResource(kc).create({"username": "a"})

    kc.create_user.assert_called_once_with({"username": "a"})
    assert result == "new-id"


def test_get_returns_representation():
    kc = _admin()
    kc.get_user.return_value = {"id": "u1", "username": "alice"}

    result = UsersResource(kc).get("u1")

    kc.get_user.assert_called_once_with("u1")
    assert result == {"id": "u1", "username": "alice"}


def test_get_missing_translates_notfound():
    kc = _admin()
    kc.get_user.side_effect = KeycloakGetError("no", response_code=404)

    with pytest.raises(KeycloakNotFoundError):
        UsersResource(kc).get("missing")


def test_search_builds_query_with_username_first_max():
    kc = _admin()
    kc.get_users.return_value = [{"id": "u1", "username": "alice"}]

    result = UsersResource(kc).search("alice", 0, 20)

    kc.get_users.assert_called_once_with({"username": "alice", "first": 0, "max": 20})
    assert result == [{"id": "u1", "username": "alice"}]


def test_search_without_username_omits_it_from_query():
    kc = _admin()
    kc.get_users.return_value = []

    UsersResource(kc).search(None, 0, 100)

    kc.get_users.assert_called_once_with({"first": 0, "max": 100})


def test_search_translates_error():
    kc = _admin()
    kc.get_users.side_effect = KeycloakGetError("boom", response_code=500)

    with pytest.raises(KeycloakAdminError):
        UsersResource(kc).search(None, 0, 10)


def test_update_delegates_and_returns_none():
    kc = _admin()

    result = UsersResource(kc).update("u1", {"firstName": "Alice"})

    kc.update_user.assert_called_once_with("u1", {"firstName": "Alice"})
    assert result is None


def test_update_translates_notfound():
    kc = _admin()
    kc.update_user.side_effect = KeycloakGetError("no", response_code=404)

    with pytest.raises(KeycloakNotFoundError):
        UsersResource(kc).update("missing", {})


def test_delete_delegates_and_returns_none():
    kc = _admin()

    result = UsersResource(kc).delete("u1")

    kc.delete_user.assert_called_once_with("u1")
    assert result is None


def test_delete_translates_notfound():
    kc = _admin()
    kc.delete_user.side_effect = KeycloakGetError("no", response_code=404)

    with pytest.raises(KeycloakNotFoundError):
        UsersResource(kc).delete("missing")


# --- 관계: realm 역할 매핑(직접 매핑만) · 그룹 소속 ---------------------------------------------

_ROLES = [{"id": "ro1", "name": "viewer"}]


def test_realm_roles_returns_the_direct_realm_role_mappings():
    kc = _admin()
    kc.get_realm_roles_of_user.return_value = _ROLES

    result = UsersResource(kc).realm_roles("u1")

    kc.get_realm_roles_of_user.assert_called_once_with("u1")
    assert result == _ROLES


def test_add_realm_roles_delegates_the_representations_and_returns_none():
    kc = _admin()

    result = UsersResource(kc).add_realm_roles("u1", _ROLES)

    kc.assign_realm_roles.assert_called_once_with("u1", _ROLES)
    assert result is None


def test_remove_realm_roles_delegates_the_representations_and_returns_none():
    kc = _admin()

    result = UsersResource(kc).remove_realm_roles("u1", _ROLES)

    kc.delete_realm_roles_of_user.assert_called_once_with("u1", _ROLES)
    assert result is None


def test_groups_always_passes_first_and_max():
    # python-keycloak 은 query 에 first · max 가 둘 다 없으면 모든 페이지를 긁는다 —
    # 기본값도 넘긴다.
    kc = _admin()
    kc.get_user_groups.return_value = [{"id": "g1", "name": "eng"}]

    result = UsersResource(kc).groups("u1")

    kc.get_user_groups.assert_called_once_with(
        "u1", {"first": 0, "max": 100}, brief_representation=True
    )
    assert result == [{"id": "g1", "name": "eng"}]


def test_groups_passes_the_given_page():
    kc = _admin()
    kc.get_user_groups.return_value = []

    UsersResource(kc).groups("u1", first=5, max=7)

    kc.get_user_groups.assert_called_once_with(
        "u1", {"first": 5, "max": 7}, brief_representation=True
    )


def test_join_group_delegates_and_returns_none():
    kc = _admin()

    result = UsersResource(kc).join_group("u1", "g1")

    kc.group_user_add.assert_called_once_with("u1", "g1")
    assert result is None


def test_leave_group_delegates_and_returns_none():
    kc = _admin()

    result = UsersResource(kc).leave_group("u1", "g1")

    kc.group_user_remove.assert_called_once_with("u1", "g1")
    assert result is None


@pytest.mark.parametrize(
    ("lower", "act"),
    [
        ("get_realm_roles_of_user", lambda r: r.realm_roles("missing")),
        ("assign_realm_roles", lambda r: r.add_realm_roles("missing", _ROLES)),
        ("delete_realm_roles_of_user", lambda r: r.remove_realm_roles("missing", _ROLES)),
        ("get_user_groups", lambda r: r.groups("missing")),
        ("group_user_add", lambda r: r.join_group("missing", "g1")),
        ("group_user_remove", lambda r: r.leave_group("missing", "g1")),
    ],
)
def test_relations_translate_notfound(lower, act):
    kc = _admin()
    getattr(kc, lower).side_effect = KeycloakGetError("no", response_code=404)

    with pytest.raises(KeycloakNotFoundError):
        act(UsersResource(kc))


# --- 하위 자원: 클라이언트 역할 매핑 · 비밀번호 · 자격 증명 · 세션 ---


@pytest.mark.parametrize(
    ("lower", "act", "args", "returned"),
    [
        ("get_client_roles_of_user", lambda r: r.client_roles("u1", "c1"), ("u1", "c1"), _ROLES),
        (
            "assign_client_role",
            lambda r: r.add_client_roles("u1", "c1", _ROLES),
            ("u1", "c1", _ROLES),
            None,
        ),
        (
            "delete_client_roles_of_user",
            lambda r: r.remove_client_roles("u1", "c1", _ROLES),
            ("u1", "c1", _ROLES),
            None,
        ),
        (
            "set_user_password",
            lambda r: r.reset_password("u1", "fake", False),
            ("u1", "fake", False),
            None,
        ),
        ("get_credentials", lambda r: r.credentials("u1"), ("u1",), [{"id": "cd1"}]),
        ("delete_credential", lambda r: r.delete_credential("u1", "cd1"), ("u1", "cd1"), None),
        ("get_sessions", lambda r: r.sessions("u1"), ("u1",), [{"id": "s1"}]),
        ("user_logout", lambda r: r.logout("u1"), ("u1",), None),
    ],
)
def test_subresources_delegate_and_translate_notfound(lower, act, args, returned):
    kc = _admin()
    getattr(kc, lower).return_value = {} if returned is None else returned

    assert act(UsersResource(kc)) == returned
    getattr(kc, lower).assert_called_once_with(*args)

    getattr(kc, lower).side_effect = KeycloakGetError("no", response_code=404)
    with pytest.raises(KeycloakNotFoundError):
        act(UsersResource(kc))
