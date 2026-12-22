"""관리 작업 E2E — 실제 Keycloak 컨테이너 대상 (WBS 6.3).

`it-client`의 서비스 계정이 realm JSON에 미리 부여된 `realm-management` 역할
(manage-users/view-users/query-users/manage-clients/view-clients/manage-realm/view-realm)로
users·clients·roles·groups 의 CRUD 와 자기 realm 의 조회·갱신을 수행할 수 있는지, 그리고 `raw`
탈출구가 동작하는지 검증한다.

자원마다 레코드 하나의 생애를 성공 경로로 끝까지 돈다 — create(무작위 접미사 이름) → create 가
돌려준 id·이름으로 get(설정한 필드 단언) → list·search·find 에 포함 → update → get(새 값 단언) →
delete → get 이 `KeycloakNotFoundError`. 단언이 중간에 실패해도 레코드가 남지 않게 `finally` 가
지운다. realm 은 master 관리자로 임시 realm 을 만들어 돈다(`master` 픽스처) — 공유 `it-realm` 은
지우지도 이름을 바꾸지도 않는다.
"""

from __future__ import annotations

from collections.abc import Iterator

import pytest
from testcontainers.keycloak import KeycloakContainer

from keycloak_sdk import (
    KeycloakClient,
    KeycloakConfig,
    KeycloakConflictError,
    KeycloakNotFoundError,
)
from keycloak_sdk.admin import AdminClient
from tests.integration.conftest import master_config, password_login, unique_name

pytestmark = pytest.mark.integration


@pytest.fixture(scope="module")
def kc(keycloak_url: str) -> KeycloakClient:
    config = KeycloakConfig(
        server_url=keycloak_url,
        realm="it-realm",
        client_id="it-client",
        client_secret="it-secret",
    )
    return KeycloakClient.create(config)


@pytest.fixture
def master(keycloak_url: str, keycloak_container: KeycloakContainer) -> Iterator[AdminClient]:
    """master bootstrap 관리자를 SDK 파사드에 주입한 `AdminClient` — 근거는 `master_config`."""
    admin = AdminClient(master_config(keycloak_url), admin=keycloak_container.get_client())
    try:
        yield admin
    finally:
        admin.close()


def test_user_crud_lifecycle(kc: KeycloakClient) -> None:
    username = unique_name("e2e-user")
    user_id = kc.admin.users.create({"username": username, "enabled": True, "firstName": "Created"})
    assert user_id
    deleted = False
    try:
        fetched = kc.admin.users.get(user_id)
        assert fetched["username"] == username
        assert fetched["firstName"] == "Created"

        results = kc.admin.users.search(username, 0, 10)
        assert any(u["id"] == user_id for u in results)
        # Exact lookup on a real server: the name finds this user, a strict prefix finds none.
        exact = kc.admin.users.find_by_username(username)
        assert exact is not None and exact["id"] == user_id
        assert kc.admin.users.find_by_username(username[:-1]) is None

        kc.admin.users.update(user_id, {"firstName": "Updated"})
        assert kc.admin.users.get(user_id)["firstName"] == "Updated"

        kc.admin.users.delete(user_id)
        deleted = True
        with pytest.raises(KeycloakNotFoundError):
            kc.admin.users.get(user_id)
    finally:
        if not deleted:
            kc.admin.users.delete(user_id)


def test_raw_escape_hatch_server_info(kc: KeycloakClient) -> None:
    info = kc.admin.raw.get_server_info()
    assert info


def test_raw_default_role_id_is_the_realm_default_role(kc: KeycloakClient) -> None:
    # `raw` 는 `SdkKeycloakAdmin`(`_internal/sdk_keycloak_admin.py`)이다 — 그 조회를 실서버로 돈다.
    expected = kc.admin.realms.get("it-realm")["defaultRole"]["id"]
    assert kc.admin.raw.get_default_realm_role_id() == expected


def test_client_crud_lifecycle(kc: KeycloakClient) -> None:
    """`id` 는 내부 UUID, `clientId` 는 OAuth2 문자열 — 목록 조회는 `find_by_client_id` 다."""
    client_id = unique_name("e2e-client")
    internal_id = kc.admin.clients.create({"clientId": client_id, "description": "created by e2e"})
    assert internal_id
    deleted = False
    try:
        fetched = kc.admin.clients.get(internal_id)
        assert fetched["clientId"] == client_id
        assert fetched["description"] == "created by e2e"

        assert kc.admin.clients.find_by_client_id(client_id) == internal_id

        kc.admin.clients.update(
            internal_id, {"clientId": client_id, "description": "updated by e2e"}
        )
        assert kc.admin.clients.get(internal_id)["description"] == "updated by e2e"

        kc.admin.clients.delete(internal_id)
        deleted = True
        with pytest.raises(KeycloakNotFoundError):
            kc.admin.clients.get(internal_id)
        assert kc.admin.clients.find_by_client_id(client_id) is None
    finally:
        if not deleted:
            kc.admin.clients.delete(internal_id)


def test_role_crud_lifecycle(kc: KeycloakClient) -> None:
    """⚠️ update 는 **경로(현재 이름)와 body(새 값)를 분리**해 넘긴다 — 합치면 rename 이 조용한
    no-op 이 된다."""
    name = unique_name("e2e-role")
    kc.admin.roles.create({"name": name, "description": "created by e2e"})
    deleted = False
    try:
        fetched = kc.admin.roles.get(name)
        assert fetched["name"] == name
        assert fetched["description"] == "created by e2e"

        assert any(r["name"] == name for r in kc.admin.roles.list())

        kc.admin.roles.update(name, {"name": name, "description": "updated by e2e"})
        assert kc.admin.roles.get(name)["description"] == "updated by e2e"

        kc.admin.roles.delete(name)
        deleted = True
        with pytest.raises(KeycloakNotFoundError):
            kc.admin.roles.get(name)
    finally:
        if not deleted:
            kc.admin.roles.delete(name)


def test_group_crud_lifecycle(kc: KeycloakClient) -> None:
    """rename — 경로는 id, body 에 새 이름. 둘을 합치면 새 이름 단언이 깨진다."""
    name = unique_name("e2e-group")
    gid = kc.admin.groups.create({"name": name})
    assert gid
    deleted = False
    try:
        assert kc.admin.groups.get(gid)["name"] == name

        assert any(g["id"] == gid for g in kc.admin.groups.list())

        kc.admin.groups.update(gid, {"name": f"{name}-renamed"})
        assert kc.admin.groups.get(gid)["name"] == f"{name}-renamed"

        kc.admin.groups.delete(gid)
        deleted = True
        with pytest.raises(KeycloakNotFoundError):
            kc.admin.groups.get(gid)
    finally:
        if not deleted:
            kc.admin.groups.delete(gid)


def test_role_mapping_and_group_membership_flow(kc: KeycloakClient) -> None:
    """관계 일곱 — realm 역할 부여 · 회수(사용자의 직접 매핑 목록으로 확인)와 그룹 가입 ·
    탈퇴(사용자의 그룹 · 그룹 멤버 양쪽으로 확인). 역할은 `roles.get(name)` 이 돌려준
    representation(id · name 둘 다)으로 넘긴다. 사용자 · 역할 · 그룹은 `finally` 가 지운다."""
    username = unique_name("e2e-rel-user")
    role_name = unique_name("e2e-rel-role")
    group_name = unique_name("e2e-rel-group")
    user_id = kc.admin.users.create({"username": username, "enabled": True})
    kc.admin.roles.create({"name": role_name})
    gid = kc.admin.groups.create({"name": group_name})
    try:
        role = kc.admin.roles.get(role_name)
        assert all(r["name"] != role_name for r in kc.admin.users.realm_roles(user_id))
        kc.admin.users.add_realm_roles(user_id, [role])
        assert any(r["name"] == role_name for r in kc.admin.users.realm_roles(user_id))
        kc.admin.users.remove_realm_roles(user_id, [role])
        assert all(r["name"] != role_name for r in kc.admin.users.realm_roles(user_id))

        kc.admin.users.join_group(user_id, gid)
        assert any(g["id"] == gid for g in kc.admin.users.groups(user_id))
        assert any(u["id"] == user_id for u in kc.admin.groups.members(gid, 0, 10))
        kc.admin.users.leave_group(user_id, gid)
        assert all(g["id"] != gid for g in kc.admin.users.groups(user_id, 0, 10))
        assert all(u["id"] != user_id for u in kc.admin.groups.members(gid))
    finally:
        kc.admin.groups.delete(gid)
        kc.admin.roles.delete(role_name)
        kc.admin.users.delete(user_id)


def test_client_roles_secret_credentials_and_sessions_flow(
    kc: KeycloakClient, keycloak_url: str
) -> None:
    """하위 자원 열다섯을 한 흐름으로 — 클라이언트 역할의 생애와 사용자 매핑(빈 목록의 회수는
    아무것도 지우지 않는다 · realm 역할도), 시크릿 재발급(전 것은 곧바로 거부된다), 비밀번호 설정 →
    로그인 → 세션 → 로그아웃 → 자격 증명 삭제. 사용자 · 클라이언트 · realm 역할은 `finally` 가
    지운다."""
    username = unique_name("e2e-sub-user")
    client_id = unique_name("e2e-sub-client")
    realm_role = unique_name("e2e-sub-role")
    password = unique_name("fake-password")
    users, clients, roles = kc.admin.users, kc.admin.clients, kc.admin.roles
    user_id = users.create(
        {
            "username": username,
            "enabled": True,
            "email": f"{username}@example.com",
            "emailVerified": True,
            "firstName": "Sub",
            "lastName": "Resource",
        }
    )
    client = clients.create(
        {"clientId": client_id, "publicClient": False, "directAccessGrantsEnabled": True}
    )
    roles.create({"name": realm_role})
    try:
        # 이름의 `/` 와 공백 — 경로에서는 한 조각이고, `Location` 에는 `a%2Fb%20role` 로 온다.
        assert clients.create_role(client, {"name": "a/b role", "description": "d"}) is None
        with pytest.raises(KeycloakConflictError):
            clients.create_role(client, {"name": "a/b role"})
        created = clients.get_role(client, "a/b role")
        assert (created["name"], created["description"]) == ("a/b role", "d")
        assert [r["id"] for r in clients.roles(client)] == [created["id"]]
        clients.update_role(client, "a/b role", {"name": "renamed"})
        with pytest.raises(KeycloakNotFoundError):
            clients.get_role(client, "a/b role")
        role = clients.get_role(client, "renamed")
        assert role["id"] == created["id"]

        assert users.client_roles(user_id, client) == []
        users.add_client_roles(user_id, client, [])
        assert users.client_roles(user_id, client) == []
        users.add_client_roles(user_id, client, [role])
        users.remove_client_roles(user_id, client, [])  # `[]` 는 아무것도 지우지 않는다
        assert [r["id"] for r in users.client_roles(user_id, client)] == [role["id"]]
        users.remove_client_roles(user_id, client, [role])
        assert users.client_roles(user_id, client) == []

        mapped = roles.get(realm_role)
        users.add_realm_roles(user_id, [mapped])
        before = {r["id"] for r in users.realm_roles(user_id)}
        users.remove_realm_roles(user_id, [])
        assert mapped["id"] in before
        assert {r["id"] for r in users.realm_roles(user_id)} == before

        clients.delete_role(client, "renamed")
        assert clients.roles(client) == []

        old = clients.get_secret(client)["value"]
        new = clients.regenerate_secret(client)["value"]
        rotated = old != new and clients.get_secret(client)["value"] == new
        assert rotated, "시크릿이 바뀌지 않았다 (***)"

        assert users.credentials(user_id) == []
        users.reset_password(user_id, password, False)
        (credential,) = users.credentials(user_id)
        assert credential["type"] == "password"
        assert users.sessions(user_id) == []
        assert password_login(keycloak_url, client_id, old, username, password) == 401
        assert password_login(keycloak_url, client_id, new, username, password) == 200
        assert [s["username"] for s in users.sessions(user_id)] == [username]
        users.logout(user_id)
        assert users.sessions(user_id) == []
        users.delete_credential(user_id, credential["id"])
        assert users.credentials(user_id) == []
        with pytest.raises(KeycloakNotFoundError):
            users.delete_credential(user_id, credential["id"])
    finally:
        roles.delete(realm_role)
        clients.delete(client)
        users.delete(user_id)


def test_service_account_lists_and_updates_its_own_realm(kc: KeycloakClient) -> None:
    # 서비스 계정은 보통 자기 realm만 본다 — 전체 목록을 가정하지 않고 포함 여부만 본다.
    assert any(r["realm"] == "it-realm" for r in kc.admin.realms.list())

    kc.admin.realms.update("it-realm", {"realm": "it-realm", "displayName": "updated by e2e"})
    assert kc.admin.realms.get("it-realm")["displayName"] == "updated by e2e"


def test_realm_crud_lifecycle(master: AdminClient) -> None:
    """임시 realm 하나 — 생성·삭제가 master 전용이라 master 관리자로 돈다(`master_config`)."""
    name = unique_name("e2e-realm")
    master.realms.create({"realm": name, "enabled": True, "displayName": "created by e2e"})
    deleted = False
    try:
        fetched = master.realms.get(name)
        assert fetched["realm"] == name
        assert fetched["displayName"] == "created by e2e"

        assert any(r["realm"] == name for r in master.realms.list())

        # 경로(현재 이름)와 body 분리 — 이름은 그대로 두고 displayName 만 바꾼다.
        master.realms.update(name, {"realm": name, "displayName": "updated by e2e"})
        assert master.realms.get(name)["displayName"] == "updated by e2e"

        master.realms.delete(name)
        deleted = True
        with pytest.raises(KeycloakNotFoundError):
            master.realms.get(name)
    finally:
        if not deleted:
            master.realms.delete(name)
