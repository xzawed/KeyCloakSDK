"""`exp` · `nbf` 는 JSON 수(정수 또는 실수, 불리언 아님)이고 유한해야 한다
(audit-1218-correctness-misc a).

joserfc 는 페이로드를 그냥 `json.loads` 로 읽는다 — `1e400` 은 `inf`, `NaN` · `Infinity` 도 그대로
들어온다. 수정 전 실측(`_internal/jwt.py` 의 `now - skew >= float(exp)`):

* `"exp": 1e400` · `Infinity` · `NaN` → **받아들였다**(만료되지 않는 토큰 — `NaN` 비교는 늘 거짓).
* `"exp": "9999999999"`(문자열) → 받아들였다(`expires_at` 이 문자열로 소비자에게 갔다).
  `"exp": "123"` · `true` → `Token expired` · 10**400 정수 → `Malformed claim value`.
* `"nbf": NaN` · `-1e400` · `"0"` · `false` → 받아들였다.

이제 둘 다(nbf 는 있을 때) 수 · 유한만 받고, 아니면 고정 문구 `Invalid exp claim` ·
`Invalid nbf claim` 이다 — 토큰이 고른 값을 싣지 않는다(`token-value-echo`). 없는 exp(와 null)는
오늘의 `Missing exp claim` 그대로다. sync · aio 는 검증기를 함께 쓴다 — 두 입구 다 잰다.
"""

from __future__ import annotations

import json
import time
from typing import Any
from unittest.mock import AsyncMock, MagicMock

import pytest
from joserfc import jws
from joserfc.jwk import KeySet, RSAKey
from keycloak import KeycloakOpenID

from keycloak_sdk._internal.jwt import JwtValidator
from keycloak_sdk.aio.auth import AsyncAuthClient
from keycloak_sdk.auth import AuthClient
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import TokenValidationError
from keycloak_sdk.oidc import OidcEndpoints

ISSUER = "https://kc.example.com/realms/r"

#: JSON 글자 그대로의 값 — `json.dumps` 는 `1e400` 을 쓰지 못하므로 페이로드를 손으로 짓는다.
_NOT_FINITE_OR_NOT_NUMBER = {
    "1e400": "1e400",
    "-1e400": "-1e400",
    "NaN": "NaN",
    "Infinity": "Infinity",
    "-Infinity": "-Infinity",
    "huge int": "1" + "0" * 400,
    "string past": '"123"',
    "string future": '"9999999999"',
    "string word": '"soon"',
    "true": "true",
    "false": "false",
    "list": "[1]",
    "object": '{"a":1}',
}


def _key() -> RSAKey:
    return RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})


def _token(key: RSAKey, members: str) -> str:
    """iss · aud · typ 에 `members`(JSON 멤버 글자)를 붙여 서명한 토큰."""
    head = json.dumps({"iss": ISSUER, "aud": "app", "typ": "Bearer"})[:-1]
    payload = f"{head}, {members}}}" if members else head + "}"
    return jws.serialize_compact({"alg": "RS256", "kid": "k1"}, payload.encode(), key)


def _future() -> int:
    return int(time.time()) + 60


def _refusal(key: RSAKey, members: str) -> str:
    validator = JwtValidator(issuer=ISSUER, audience="app")
    with pytest.raises(TokenValidationError) as refused:
        validator.validate(_token(key, members), KeySet([key]))
    assert refused.value.__cause__ is None
    assert refused.value.__context__ is None
    return str(refused.value)


@pytest.mark.parametrize("raw", sorted(_NOT_FINITE_OR_NOT_NUMBER))
def test_non_finite_exp_rejected(raw: str) -> None:
    key = _key()
    assert _refusal(key, f'"exp": {_NOT_FINITE_OR_NOT_NUMBER[raw]}') == "Invalid exp claim"


@pytest.mark.parametrize("raw", sorted(_NOT_FINITE_OR_NOT_NUMBER))
def test_non_finite_nbf_rejected(raw: str) -> None:
    key = _key()
    members = f'"exp": {_future()}, "nbf": {_NOT_FINITE_OR_NOT_NUMBER[raw]}'
    assert _refusal(key, members) == "Invalid nbf claim"


@pytest.mark.parametrize("members", ["", '"exp": null'])
def test_non_finite_rule_keeps_the_missing_exp_message(members: str) -> None:
    assert _refusal(_key(), members) == "Missing exp claim"


def test_non_finite_rule_judges_exp_before_nbf() -> None:
    assert _refusal(_key(), '"exp": NaN, "nbf": NaN') == "Invalid exp claim"


@pytest.mark.parametrize(
    ("exp", "nbf"),
    [
        ("{int_future}", None),
        ("{float_future}", None),
        ("{int_future}", "{int_past}"),
        ("{int_future}", "{float_past}"),
        ("{int_future}", "null"),  # null nbf 는 오늘처럼 없는 것이다
    ],
)
def test_non_finite_rule_still_accepts_finite_numbers(exp: str, nbf: str | None) -> None:
    now = int(time.time())
    values = {
        "int_future": now + 60,
        "float_future": now + 60.5,
        "int_past": now - 60,
        "float_past": now - 60.25,
    }
    members = f'"exp": {exp.format(**values)}'
    if nbf is not None:
        members += f', "nbf": {nbf.format(**values)}'
    key = _key()
    validator = JwtValidator(issuer=ISSUER, audience="app")

    result = validator.validate(_token(key, members), KeySet([key]))

    assert isinstance(result.expires_at, (int, float))


def test_non_finite_rule_still_expires_and_waits_for_nbf() -> None:
    key = _key()
    now = int(time.time())
    assert _refusal(key, f'"exp": {now - 60}') == "Token expired"
    assert _refusal(key, f'"exp": {now + 600}, "nbf": {now + 60}') == "Token not yet valid"


# --- 공개 입구 둘(sync · aio) — 같은 검증기다 --------------------------------------------


def _config() -> KeycloakConfig:
    return KeycloakConfig(
        server_url="https://kc.example.com", realm="r", client_id="app", client_secret="s"
    )


_ENTRY_CASES = {
    "exp 1e400": '"exp": 1e400',
    "exp NaN": '"exp": NaN',
    "exp string": '"exp": "9999999999"',
    "nbf NaN": '"exp": {future}, "nbf": NaN',
    "nbf -Infinity": '"exp": {future}, "nbf": -Infinity',
}


def _expected(name: str) -> str:
    return "Invalid exp claim" if name.startswith("exp") else "Invalid nbf claim"


@pytest.mark.parametrize("name", sorted(_ENTRY_CASES))
def test_non_finite_claims_rejected_through_auth_client(jwks: MagicMock, name: str) -> None:
    key = _key()
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    client = AuthClient(
        _config(),
        OidcEndpoints.for_realm(_config()),
        openid=MagicMock(spec=KeycloakOpenID),
    )
    token = _token(key, _ENTRY_CASES[name].format(future=_future()))

    with pytest.raises(TokenValidationError) as refused:
        client.validate(token)

    assert str(refused.value) == _expected(name)


@pytest.mark.parametrize("name", sorted(_ENTRY_CASES))
async def test_non_finite_claims_rejected_through_async_auth_client(
    ajwks: AsyncMock, name: str
) -> None:
    key = _key()
    ajwks.return_value = {"keys": [key.as_dict(private=False)]}
    openid: Any = MagicMock()
    client = AsyncAuthClient(_config(), OidcEndpoints.for_realm(_config()), openid=openid)
    token = _token(key, _ENTRY_CASES[name].format(future=_future()))

    with pytest.raises(TokenValidationError) as refused:
        await client.validate(token)

    assert str(refused.value) == _expected(name)
