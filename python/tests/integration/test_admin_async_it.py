"""async 관리 작업 E2E — 실제 Keycloak 컨테이너 대상 (WBS 5, `keycloak_sdk.aio`).

sync `test_admin_it.py`의 async 미러다 — 같은 생애(create → get → list·search·find → update →
get → delete → get 이 `KeycloakNotFoundError`, 실패해도 `finally` 가 지운다)를 같은 자원 다섯에
돈다. 근거·권한은 sync 쪽 머리말이 소유한다.

`raw`는 sync/async 메서드를 모두 가진 `KeycloakAdmin` 인스턴스다 — 이벤트 루프를
블로킹하지 않으려면 async 경계에서는 `a_get_server_info()`를 써야 한다(동기
`get_server_info()`가 아님, `inspect.iscoroutinefunction`로 확인됨).
"""

from __future__ import annotations

from collections.abc import AsyncIterator

import pytest
from testcontainers.keycloak import KeycloakContainer

from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.aio.admin import AsyncAdminClient
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import KeycloakConflictError, KeycloakNotFoundError
from tests.integration.conftest import master_config, password_login, unique_name

pytestmark = pytest.mark.integration


def _config(keycloak_url: str) -> KeycloakConfig:
    return KeycloakConfig(
        server_url=keycloak_url,
        realm="it-realm",
        client_id="it-client",
        client_secret="it-secret",
    )


@pytest.fixture
async def master(
    keycloak_url: str, keycloak_container: KeycloakContainer
) -> AsyncIterator[AsyncAdminClient]:
    """sync `master` 와 같다 — master bootstrap 관리자를 `AsyncAdminClient` 에 주입한다."""
    admin = AsyncAdminClient(master_config(keycloak_url), admin=keycloak_container.get_client())
    try:
        yield admin
    finally:
        await admin.aclose()


async def test_user_crud_lifecycle(keycloak_url: str) -> None:
    async with AsyncKeycloakClient.create(_config(keycloak_url)) as kc:
        username = unique_name("e2e-user-async")
        user_id = await kc.admin.users.create(
            {"username": username, "enabled": True, "firstName": "Created"}
        )
        assert user_id
        deleted = False
        try:
            fetched = await kc.admin.users.get(user_id)
            assert fetched["username"] == username
            assert fetched["firstName"] == "Created"

            results = await kc.admin.users.search(username, 0, 10)
            assert any(u["id"] == user_id for u in results)
            # Exact lookup on a real server: the name finds this user, a strict prefix finds none.
            exact = await kc.admin.users.find_by_username(username)
            assert exact is not None and exact["id"] == user_id
            assert await kc.admin.users.find_by_username(username[:-1]) is None

            await kc.admin.users.update(user_id, {"firstName": "Updated"})
            updated = await kc.admin.users.get(user_id)
            assert updated["firstName"] == "Updated"

            await kc.admin.users.delete(user_id)
            deleted = True
            with pytest.raises(KeycloakNotFoundError):
                await kc.admin.users.get(user_id)
        finally:
            if not deleted:
                await kc.admin.users.delete(user_id)


async def test_raw_escape_hatch_server_info(keycloak_url: str) -> None:
    async with AsyncKeycloakClient.create(_config(keycloak_url)) as kc:
        info = await kc.admin.raw.a_get_server_info()
        assert info


async def test_raw_default_role_id_is_the_realm_default_role(keycloak_url: str) -> None:
    """sync 와 같다 — `a_get_default_realm_role_id` 를 실서버로 돈다."""
    async with AsyncKeycloakClient.create(_config(keycloak_url)) as kc:
        expected = (await kc.admin.realms.get("it-realm"))["defaultRole"]["id"]
        assert await kc.admin.raw.a_get_default_realm_role_id() == expected


async def test_client_crud_lifecycle(keycloak_url: str) -> None:
    """sync 와 같다 — `id` 는 내부 UUID, 목록 조회는 `find_by_client_id` 다."""
    async with AsyncKeycloakClient.create(_config(keycloak_url)) as kc:
        client_id = unique_name("e2e-client-async")
        internal_id = await kc.admin.clients.create(
            {"clientId": client_id, "description": "created by e2e"}
        )
        assert internal_id
        deleted = False
        try:
            fetched = await kc.admin.clients.get(internal_id)
            assert fetched["clientId"] == client_id
            assert fetched["description"] == "created by e2e"

            assert await kc.admin.clients.find_by_client_id(client_id) == internal_id

            await kc.admin.clients.update(
                internal_id, {"clientId": client_id, "description": "updated by e2e"}
            )
            updated = await kc.admin.clients.get(internal_id)
            assert updated["description"] == "updated by e2e"

            await kc.admin.clients.delete(internal_id)
            deleted = True
            with pytest.raises(KeycloakNotFoundError):
                await kc.admin.clients.get(internal_id)
            assert await kc.admin.clients.find_by_client_id(client_id) is None
        finally:
            if not deleted:
                await kc.admin.clients.delete(internal_id)


async def test_role_crud_lifecycle(keycloak_url: str) -> None:
    """sync 와 같다 — 경로(현재 이름)와 body 분리(rename 가능)."""
    async with AsyncKeycloakClient.create(_config(keycloak_url)) as kc:
        name = unique_name("e2e-role-async")
        await kc.admin.roles.create({"name": name, "description": "created by e2e"})
        deleted = False
        try:
            fetched = await kc.admin.roles.get(name)
            assert fetched["name"] == name
            assert fetched["description"] == "created by e2e"

            roles = await kc.admin.roles.list()
            assert any(r["name"] == name for r in roles)

            await kc.admin.roles.update(name, {"name": name, "description": "updated by e2e"})
            role = await kc.admin.roles.get(name)
            assert role["description"] == "updated by e2e"

            await kc.admin.roles.delete(name)
            deleted = True
            with pytest.raises(KeycloakNotFoundError):
                await kc.admin.roles.get(name)
        finally:
            if not deleted:
                await kc.admin.roles.delete(name)


async def test_group_crud_lifecycle(keycloak_url: str) -> None:
    """sync 와 같다 — rename 은 경로 id, body 새 이름."""
    async with AsyncKeycloakClient.create(_config(keycloak_url)) as kc:
        name = unique_name("e2e-group-async")
        gid = await kc.admin.groups.create({"name": name})
        assert gid
        deleted = False
        try:
            fetched = await kc.admin.groups.get(gid)
            assert fetched["name"] == name

            groups = await kc.admin.groups.list()
            assert any(g["id"] == gid for g in groups)

            await kc.admin.groups.update(gid, {"name": f"{name}-renamed"})
            group = await kc.admin.groups.get(gid)
            assert group["name"] == f"{name}-renamed"

            await kc.admin.groups.delete(gid)
            deleted = True
            with pytest.raises(KeycloakNotFoundError):
                await kc.admin.groups.get(gid)
        finally:
            if not deleted:
                await kc.admin.groups.delete(gid)


async def test_role_mapping_and_group_membership_flow(keycloak_url: str) -> None:
    """sync 와 같다 — 관계 일곱을 한 흐름으로 돈다."""
    async with AsyncKeycloakClient.create(_config(keycloak_url)) as kc:
        username = unique_name("e2e-rel-user-async")
        role_name = unique_name("e2e-rel-role-async")
        group_name = unique_name("e2e-rel-group-async")
        user_id = await kc.admin.users.create({"username": username, "enabled": True})
        await kc.admin.roles.create({"name": role_name})
        gid = await kc.admin.groups.create({"name": group_name})
        try:
            role = await kc.admin.roles.get(role_name)
            mapped = await kc.admin.users.realm_roles(user_id)
            assert all(r["name"] != role_name for r in mapped)
            await kc.admin.users.add_realm_roles(user_id, [role])
            mapped = await kc.admin.users.realm_roles(user_id)
            assert any(r["name"] == role_name for r in mapped)
            await kc.admin.users.remove_realm_roles(user_id, [role])
            mapped = await kc.admin.users.realm_roles(user_id)
            assert all(r["name"] != role_name for r in mapped)

            await kc.admin.users.join_group(user_id, gid)
            assert any(g["id"] == gid for g in await kc.admin.users.groups(user_id))
            assert any(u["id"] == user_id for u in await kc.admin.groups.members(gid, 0, 10))
            await kc.admin.users.leave_group(user_id, gid)
            assert all(g["id"] != gid for g in await kc.admin.users.groups(user_id, 0, 10))
            assert all(u["id"] != user_id for u in await kc.admin.groups.members(gid))
        finally:
            await kc.admin.groups.delete(gid)
            await kc.admin.roles.delete(role_name)
            await kc.admin.users.delete(user_id)


async def test_client_roles_secret_credentials_and_sessions_flow(keycloak_url: str) -> None:
    """sync 와 같다 — 하위 자원 열다섯을 한 흐름으로 돈다."""
    async with AsyncKeycloakClient.create(_config(keycloak_url)) as kc:
        username = unique_name("e2e-sub-user-async")
        client_id = unique_name("e2e-sub-client-async")
        realm_role = unique_name("e2e-sub-role-async")
        password = unique_name("fake-password")
        users, clients, roles = kc.admin.users, kc.admin.clients, kc.admin.roles
        user_id = await users.create(
            {
                "username": username,
                "enabled": True,
                "email": f"{username}@example.com",
                "emailVerified": True,
                "firstName": "Sub",
                "lastName": "Resource",
            }
        )
        client = await clients.create(
            {"clientId": client_id, "publicClient": False, "directAccessGrantsEnabled": True}
        )
        await roles.create({"name": realm_role})
        try:
            # 이름의 `/` 와 공백 — 경로에서는 한 조각이고, `Location` 에는 `a%2Fb%20role` 로 온다.
            assert (
                await clients.create_role(client, {"name": "a/b role", "description": "d"}) is None
            )
            with pytest.raises(KeycloakConflictError):
                await clients.create_role(client, {"name": "a/b role"})
            created = await clients.get_role(client, "a/b role")
            assert (created["name"], created["description"]) == ("a/b role", "d")
            assert [r["id"] for r in await clients.roles(client)] == [created["id"]]
            await clients.update_role(client, "a/b role", {"name": "renamed"})
            with pytest.raises(KeycloakNotFoundError):
                await clients.get_role(client, "a/b role")
            role = await clients.get_role(client, "renamed")
            assert role["id"] == created["id"]

            assert await users.client_roles(user_id, client) == []
            await users.add_client_roles(user_id, client, [])
            assert await users.client_roles(user_id, client) == []
            await users.add_client_roles(user_id, client, [role])
            await users.remove_client_roles(user_id, client, [])  # `[]` 는 아무것도 지우지 않는다
            assert [r["id"] for r in await users.client_roles(user_id, client)] == [role["id"]]
            await users.remove_client_roles(user_id, client, [role])
            assert await users.client_roles(user_id, client) == []

            mapped = await roles.get(realm_role)
            await users.add_realm_roles(user_id, [mapped])
            before = {r["id"] for r in await users.realm_roles(user_id)}
            await users.remove_realm_roles(user_id, [])
            assert mapped["id"] in before
            assert {r["id"] for r in await users.realm_roles(user_id)} == before

            await clients.delete_role(client, "renamed")
            assert await clients.roles(client) == []

            old = (await clients.get_secret(client))["value"]
            new = (await clients.regenerate_secret(client))["value"]
            rotated = old != new and (await clients.get_secret(client))["value"] == new
            assert rotated, "시크릿이 바뀌지 않았다 (***)"

            assert await users.credentials(user_id) == []
            await users.reset_password(user_id, password, False)
            (credential,) = await users.credentials(user_id)
            assert credential["type"] == "password"
            assert await users.sessions(user_id) == []
            assert password_login(keycloak_url, client_id, old, username, password) == 401
            assert password_login(keycloak_url, client_id, new, username, password) == 200
            assert [s["username"] for s in await users.sessions(user_id)] == [username]
            await users.logout(user_id)
            assert await users.sessions(user_id) == []
            await users.delete_credential(user_id, credential["id"])
            assert await users.credentials(user_id) == []
            with pytest.raises(KeycloakNotFoundError):
                await users.delete_credential(user_id, credential["id"])
        finally:
            await roles.delete(realm_role)
            await clients.delete(client)
            await users.delete(user_id)


async def test_service_account_lists_and_updates_its_own_realm(keycloak_url: str) -> None:
    async with AsyncKeycloakClient.create(_config(keycloak_url)) as kc:
        realms = await kc.admin.realms.list()
        assert any(r["realm"] == "it-realm" for r in realms)

        await kc.admin.realms.update(
            "it-realm", {"realm": "it-realm", "displayName": "updated by e2e async"}
        )
        realm = await kc.admin.realms.get("it-realm")
        assert realm["displayName"] == "updated by e2e async"


async def test_realm_crud_lifecycle(master: AsyncAdminClient) -> None:
    """sync 와 같다 — 임시 realm 하나를 master 관리자로 돈다."""
    name = unique_name("e2e-realm-async")
    await master.realms.create({"realm": name, "enabled": True, "displayName": "created by e2e"})
    deleted = False
    try:
        fetched = await master.realms.get(name)
        assert fetched["realm"] == name
        assert fetched["displayName"] == "created by e2e"

        realms = await master.realms.list()
        assert any(r["realm"] == name for r in realms)

        await master.realms.update(name, {"realm": name, "displayName": "updated by e2e"})
        realm = await master.realms.get(name)
        assert realm["displayName"] == "updated by e2e"

        await master.realms.delete(name)
        deleted = True
        with pytest.raises(KeycloakNotFoundError):
            await master.realms.get(name)
    finally:
        if not deleted:
            await master.realms.delete(name)
