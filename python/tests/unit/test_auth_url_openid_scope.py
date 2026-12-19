"""인가 URL 의 scope 는 늘 정확한 `openid` 를 맨 앞에 한 번 싣는다.

등록부 `nonce-exchange-needs-openid-scope`. scope 에 `openid` 가 없으면 Keycloak 이 id_token 을 주지
않아, SDK 가 늘 만드는 nonce 로 교환하면 늘 실패했다. 규칙은 아홉 언어가 같다 — `openid` 를 맨 앞에
한 번, 이어서 설정값을 공백으로 나눈 토큰을 순서대로(빈 토큰과 정확한 `openid` 는 뺀다). Rust 는
openidconnect 가 `openid` 를 맨 앞에 붙이므로 같은 문자열이다. client_credentials 는 바뀌지 않는다.
"""

from __future__ import annotations

from unittest.mock import MagicMock
from urllib.parse import parse_qs, urlsplit

import pytest
from keycloak import KeycloakOpenID

from keycloak_sdk.aio.auth import AsyncAuthClient
from keycloak_sdk.auth import AuthClient
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.oidc import OidcEndpoints

#: 설정 scopes → 인가 URL 의 scope. `None` 은 scopes 를 넘기지 않은 기본값이다.
CASES: list[tuple[tuple[str, ...] | None, str]] = [
    (None, "openid"),
    ((), "openid"),
    (("profile",), "openid profile"),
    (("openid", "profile"), "openid profile"),
    (("profile", "openid", "email"), "openid profile email"),
    (("openid profile",), "openid profile"),
    (("OPENID",), "openid OPENID"),
]


def _scope(facade: str, scopes: tuple[str, ...] | None) -> list[str]:
    extra = {} if scopes is None else {"scopes": scopes}
    config = KeycloakConfig(
        server_url="https://kc.example.com", realm="r", client_id="app", **extra
    )
    endpoints = OidcEndpoints.for_realm(config)
    openid = MagicMock(spec=KeycloakOpenID)
    if facade == "sync":
        built = AuthClient(config, endpoints, openid=openid).authorization_url("https://app/cb")
    else:
        built = AsyncAuthClient(config, endpoints, openid=openid).authorization_url(
            "https://app/cb"
        )
    return parse_qs(urlsplit(built.url).query).get("scope", [])


@pytest.mark.parametrize("facade", ["sync", "aio"])
def test_auth_url_openid_scope_is_sent_first_exactly_once(facade: str) -> None:
    wrong = [
        f"{scopes!r} → {got!r}, want {want!r}"
        for scopes, want in CASES
        if (got := _scope(facade, scopes)) != [want]
    ]
    assert wrong == []
