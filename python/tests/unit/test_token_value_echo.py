"""거부된 JWT 의 오류는 토큰이 고른 값을 싣지 않는다 (token-value-echo).

헤더 kid · alg, 클레임 iss · aud · azp · typ · exp 어느 것도 메시지에도, `__cause__` 와
`__context__` 로 닿는 사슬 어디에도 없다. 값마다 CR LF 를 섞은 표지(CANARY)를 심어 공개 입구
(`AuthClient.validate` · `validate_id_token` — sync 와 aio 둘 다)로 넣고, 종류마다 고정 문구가
서로 다르다는 것까지 본다(한 문구로 뭉개지 않는다). 설정에서 온 값은 실어도 된다.
"""

from __future__ import annotations

import base64
import json
import time
from collections.abc import Awaitable, Callable
from typing import Any
from unittest.mock import AsyncMock, MagicMock

import pytest
from joserfc import jwt as jjwt
from joserfc.jwk import RSAKey
from keycloak import KeycloakOpenID

from keycloak_sdk.aio.auth import AsyncAuthClient
from keycloak_sdk.auth import AuthClient
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import TokenValidationError
from keycloak_sdk.oidc import OidcEndpoints

_EXPECTED = {
    "unknown kid after refetch": "unknown kid",
    "unknown kid rate-limited": "unknown kid (refetch rate-limited)",
    "alg refused": "algorithm not allowed",
    "iss mismatch": "Issuer mismatch",
    "aud mismatch": "Audience not contained",
    "payload typ": "Token is not an access token (typ is not Bearer or DPoP)",
    "id_token azp": "Authorized party (azp) mismatch",
    # exp 는 수만 받는다 — 문자열은 `Invalid exp claim`(`test_jwt_non_finite.py`).
    "malformed exp": "Invalid exp claim",
}


def _b64(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def _everything(top: BaseException) -> str:
    """거부의 str · repr 과 `__cause__` · `__context__` 로 닿는 모든 예외 — 순환은 한 번만."""
    seen: set[int] = set()
    todo: list[BaseException] = [top]
    parts: list[str] = []
    while todo:
        exc = todo.pop()
        if id(exc) in seen:
            continue
        seen.add(id(exc))
        parts += [type(exc).__name__, str(exc), repr(exc)]
        todo += [e for e in (exc.__cause__, exc.__context__) if e is not None]
    return "\n".join(parts)


def _cases(
    endpoints: OidcEndpoints,
    key: RSAKey,
    validate: Callable[[str], Any],
    validate_id_token: Callable[[str], Any],
) -> dict[str, Callable[[], Any]]:
    def claims(**overrides: object) -> dict[str, object]:
        base: dict[str, object] = {
            "iss": endpoints.issuer,
            "aud": "app",
            "sub": "u",
            "exp": int(time.time()) + 60,
            "typ": "Bearer",
        }
        base.update(overrides)
        return base

    def sign(kid: str = "k1", **overrides: object) -> str:
        return jjwt.encode({"alg": "RS256", "kid": kid}, claims(**overrides), key)

    payload = _b64(json.dumps(claims()).encode())
    alg = _b64(b'{"alg":"XXALGCANARY\\r\\nINJ","kid":"k1"}') + "." + payload + "." + _b64(b"sig")
    return {
        "unknown kid after refetch": lambda: validate(sign("KIDCANARY\r\nX")),
        "unknown kid rate-limited": lambda: validate(sign("KIDCANARY2\r\nX")),
        "alg refused": lambda: validate(alg),
        "iss mismatch": lambda: validate(sign(iss="ISSCANARY\r\nX")),
        "aud mismatch": lambda: validate(sign(aud="AUDCANARY\r\nX")),
        "payload typ": lambda: validate(sign(typ="TYPCANARY\r\nX")),
        "id_token azp": lambda: validate_id_token(sign(typ="ID", azp="AZPCANARY\r\nX")),
        "malformed exp": lambda: validate(sign(exp="EXPCANARY\r\nX")),
    }


def _judge(refusals: dict[str, BaseException]) -> None:
    """모든 경우를 다 돌고 나서 판정한다 — 어느 경우가 새는지 한 번에 보인다."""
    leaking = [name for name, e in refusals.items() if "CANARY" in _everything(e)]
    crlf = [name for name, e in refusals.items() if "\r" in str(e) or "\n" in str(e)]
    tops = {name: str(e) for name, e in refusals.items()}
    detail = "\n\n".join(f"{name}: {_everything(refusals[name])!r}" for name in leaking)
    distinct = len(set(tops.values()))
    assert (leaking, crlf, distinct, tops) == ([], [], len(_EXPECTED), _EXPECTED), detail


def _rig() -> tuple[KeycloakConfig, OidcEndpoints, RSAKey, str]:
    """설정 · 끝점 · 서명 키 · 캐시를 데울 정상 토큰."""
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    config = KeycloakConfig(
        server_url="https://kc.example.com", realm="r", client_id="app", client_secret="s"
    )
    endpoints = OidcEndpoints.for_realm(config)
    good = {"iss": endpoints.issuer, "aud": "app", "exp": int(time.time()) + 60, "typ": "Bearer"}
    return config, endpoints, key, jjwt.encode({"alg": "RS256", "kid": "k1"}, good, key)


def test_a_rejection_quotes_no_value_the_token_chose(jwks: MagicMock) -> None:
    config, endpoints, key, good = _rig()
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    client = AuthClient(config, endpoints, openid=MagicMock(spec=KeycloakOpenID))
    client.validate(
        good
    )  # 캐시를 데운다 — 두 kid 거부가 「재조회 뒤」와 「재조회 제한」을 차례로 밟는다

    refusals: dict[str, BaseException] = {}
    for name, call in _cases(endpoints, key, client.validate, client.validate_id_token).items():
        with pytest.raises(TokenValidationError) as refused:
            call()
        refusals[name] = refused.value
    _judge(refusals)


async def test_a_rejection_quotes_no_value_the_token_chose_async(ajwks: AsyncMock) -> None:
    config, endpoints, key, good = _rig()
    ajwks.return_value = {"keys": [key.as_dict(private=False)]}
    client = AsyncAuthClient(config, endpoints, openid=MagicMock())
    await client.validate(good)  # sync 와 같다

    refusals: dict[str, BaseException] = {}
    calls: dict[str, Callable[[], Awaitable[Any]]] = _cases(
        endpoints, key, client.validate, client.validate_id_token
    )
    for name, call in calls.items():
        with pytest.raises(TokenValidationError) as refused:
            await call()
        refusals[name] = refused.value
    _judge(refusals)
