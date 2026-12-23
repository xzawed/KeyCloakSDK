"""다른 realm 관리 E2E — `master` 의 서비스 계정이 `admin.for_realm("it-realm")` 로 사용자를 만들고
읽고 지운다. 토큰은 `master` 에서 받는다(그 계정은 `it-realm` 에 없다). sync · aio 두 미러를 같은
계정으로 돈다."""

from __future__ import annotations

import pytest
from testcontainers.keycloak import KeycloakContainer

from keycloak_sdk import KeycloakClient, KeycloakConfig, KeycloakNotFoundError
from keycloak_sdk.admin import AdminClient
from keycloak_sdk.aio import AsyncKeycloakClient
from tests.integration.conftest import master_config, unique_name

pytestmark = pytest.mark.integration


async def test_a_master_service_account_administers_a_user_of_another_realm(
    keycloak_url: str, keycloak_container: KeycloakContainer
) -> None:
    client_id, secret = unique_name("e2e-master-sa"), "e2e-master-sa-secret"
    bootstrap = AdminClient(master_config(keycloak_url), admin=keycloak_container.get_client())
    client_uuid = bootstrap.clients.create(
        {
            "clientId": client_id,
            "secret": secret,
            "publicClient": False,
            "serviceAccountsEnabled": True,
        }
    )
    try:
        account = bootstrap.raw.get_client_service_account_user(client_uuid)
        bootstrap.users.add_realm_roles(account["id"], [bootstrap.roles.get("admin")])
        config = KeycloakConfig(
            server_url=keycloak_url, realm="master", client_id=client_id, client_secret=secret
        )

        username = unique_name("e2e-for-realm")
        with KeycloakClient.create(config) as kc:
            users = kc.admin.for_realm("it-realm").users
            user_id = users.create({"username": username, "enabled": True})
            try:
                assert users.get(user_id)["username"] == username
                # 설정한 realm(`master`)에는 없다 — 뷰의 호출이 정말 다른 realm 으로 갔다.
                with pytest.raises(KeycloakNotFoundError):
                    kc.admin.users.get(user_id)
            finally:
                users.delete(user_id)
            with pytest.raises(KeycloakNotFoundError):
                users.get(user_id)

        async with AsyncKeycloakClient.create(config) as akc:
            ausers = akc.admin.for_realm("it-realm").users
            user_id = await ausers.create({"username": username, "enabled": True})
            try:
                assert (await ausers.get(user_id))["username"] == username
                with pytest.raises(KeycloakNotFoundError):
                    await akc.admin.users.get(user_id)
            finally:
                await ausers.delete(user_id)
            with pytest.raises(KeycloakNotFoundError):
                await ausers.get(user_id)
    finally:
        bootstrap.clients.delete(client_uuid)
        bootstrap.close()
