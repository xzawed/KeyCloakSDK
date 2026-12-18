"""빈 kid · 문자열 아닌 kid · kid 없음은 키를 찾기 전에 모르는 kid 로 거부한다
(kid-missing-divergent).

Keycloak 은 모든 토큰에 kid 를 쓰고, 재조회는 헤더에 kid 를 더하지 못한다 —
JWKS 를 적재하지도
재조회하지도 않는다. 전에는 joserfc 가 키 집합에 키가 하나면 kid 없는 토큰을 그 키로 받았다(실측
2026-12-18). 공개 입구(`validate` · `validate_id_token`, sync 와 aio) 넷을 다 본다.
"""

from __future__ import annotations

import base64
import json
import time
from collections.abc import Awaitable, Callable
from typing import Any
from unittest.mock import AsyncMock, MagicMock

import pytest
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding
from joserfc import jwt as jjwt
from joserfc.jwk import RSAKey
from keycloak import KeycloakOpenID

from keycloak_sdk.aio.auth import AsyncAuthClient
from keycloak_sdk.auth import AuthClient
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import TokenKeyError
from keycloak_sdk.oidc import OidcEndpoints

_CONFIG = KeycloakConfig(
    server_url="https://kc.example.com", realm="r", client_id="app", client_secret="s"
)
_ENDPOINTS = OidcEndpoints.for_realm(_CONFIG)
_KEY = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})


def _sign(header: dict[str, object], typ: str = "Bearer") -> str:
    claims = {
        "iss": _ENDPOINTS.issuer,
        "aud": "app",
        "azp": "app",
        "sub": "u",
        "exp": int(time.time()) + 60,
        "typ": typ,
    }
    if not isinstance(header.get("kid", ""), str):
        # joserfc 는 문자열이 아닌 kid 로 서명하지 않는다 — 손으로 서명한다
        # (RS256 = PKCS#1 v1.5 · SHA-256).
        signing_input = f"{_b64json({'alg': 'RS256', **header})}.{_b64json(claims)}".encode()
        private = _KEY.private_key
        assert private is not None
        signature = private.sign(signing_input, padding.PKCS1v15(), hashes.SHA256())
        b64sig = base64.urlsafe_b64encode(signature).rstrip(b"=").decode()
        return f"{signing_input.decode()}.{b64sig}"
    token = jjwt.encode({"alg": "RS256", **header}, claims, _KEY)
    head = json.loads(base64.urlsafe_b64decode(token.split(".")[0] + "=="))
    assert head.get("kid") == header.get("kid")  # joserfc 가 kid 를 채우거나 바꾸지 않았다
    return token


def _b64json(value: object) -> str:
    return base64.urlsafe_b64encode(json.dumps(value).encode()).rstrip(b"=").decode()


_HEADERS = [
    pytest.param({}, id="no kid"),
    pytest.param({"kid": 7}, id="kid not a string"),
    pytest.param({"kid": ""}, id="empty kid"),
]


@pytest.mark.parametrize("header", _HEADERS)
def test_kid_missing_is_refused_before_any_jwks_request(
    jwks: MagicMock, header: dict[str, object]
) -> None:
    # 키 하나 — 전에는 이 모양에서 받았다
    jwks.return_value = {"keys": [_KEY.as_dict(private=False)]}
    client = AuthClient(_CONFIG, _ENDPOINTS, openid=MagicMock(spec=KeycloakOpenID))
    for call, typ in ((client.validate, "Bearer"), (client.validate_id_token, "ID")):
        with pytest.raises(TokenKeyError) as refused:
            call(_sign(header, typ))
        assert str(refused.value) == "unknown kid"
    assert jwks.call_count == 0


@pytest.mark.parametrize("header", _HEADERS)
async def test_kid_missing_is_refused_before_any_jwks_request_async(
    ajwks: AsyncMock, header: dict[str, object]
) -> None:
    ajwks.return_value = {"keys": [_KEY.as_dict(private=False)]}
    client = AsyncAuthClient(_CONFIG, _ENDPOINTS, openid=MagicMock())
    calls: tuple[tuple[Callable[[str], Awaitable[Any]], str], ...] = (
        (client.validate, "Bearer"),
        (client.validate_id_token, "ID"),
    )
    for call, typ in calls:
        with pytest.raises(TokenKeyError) as refused:
            await call(_sign(header, typ))
        assert str(refused.value) == "unknown kid"
    assert ajwks.call_count == 0


def test_kid_missing_control_the_named_key_is_accepted(jwks: MagicMock) -> None:
    jwks.return_value = {"keys": [_KEY.as_dict(private=False)]}
    client = AuthClient(_CONFIG, _ENDPOINTS, openid=MagicMock(spec=KeycloakOpenID))
    assert client.validate(_sign({"kid": "k1"})).subject == "u"
    assert client.validate_id_token(_sign({"kid": "k1"}, "ID")).subject == "u"
