"""서명된 페이로드가 JSON 객체가 아니면 `TokenValidationError` 다
(등록부 jwt-signed-token-divergences).

joserfc 1.8 앞 판은 유효한 JSON 이면 무엇이든 `claims` 로 준다(1.8 은 제가 거부한다).
수정 전 `dict(decoded.claims)` 는
수 · 문자열 · 목록에서 raw `TypeError` · `ValueError` 를 냈고, 이름 · 값 쌍의
목록(`[["iss", …], …]`)은 클레임으로 **읽었다**.
"""

from __future__ import annotations

import json
import time
from typing import Any
from unittest.mock import AsyncMock, MagicMock

import pytest
from cryptography.hazmat.primitives.asymmetric.padding import PKCS1v15
from cryptography.hazmat.primitives.hashes import SHA256
from joserfc.jwk import KeySet, RSAKey
from joserfc.jwt import Token
from joserfc.util import urlsafe_b64encode

from keycloak_sdk._internal.jwt import JwtValidator
from keycloak_sdk.aio.auth import AsyncAuthClient
from keycloak_sdk.auth import AuthClient
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import TokenSignatureError, TokenValidationError
from keycloak_sdk.oidc import OidcEndpoints

ISSUER = "https://kc.example.com/realms/r"
_KEY = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})


def _claims() -> dict[str, object]:
    """부를 때마다 새 `exp` — 모듈 상수면 수집과 실행이 벌어진 만큼(느린 기계) 만료된다."""
    return {"iss": ISSUER, "aud": "app", "typ": "Bearer", "exp": int(time.time()) + 600}


def _signed(payload: str, **header: object) -> str:
    head = json.dumps({"alg": "RS256", "kid": "k1", **header}).encode()
    signing_input = urlsafe_b64encode(head) + b"." + urlsafe_b64encode(payload.encode())
    signature = _KEY.private_key.sign(signing_input, PKCS1v15(), SHA256())
    return (signing_input + b"." + urlsafe_b64encode(signature)).decode()


def _validate(payload: str, **header: object) -> object:
    token = _signed(payload, **header)
    return JwtValidator(issuer=ISSUER, audience="app").validate(token, KeySet([_KEY]))


@pytest.mark.parametrize(
    "payload",
    [
        "{",
        "7",
        '"text"',
        "null",
        "true",
        "[]",
        "[1]",
        '["ab"]',
        json.dumps(list(_claims().items())),
    ],
)
def test_payload_that_is_not_an_object_is_refused(payload: str) -> None:
    with pytest.raises(TokenValidationError) as refused:
        _validate(payload)
    # 서명 실패가 아니다 — 그 하위 타입이면 파사드가 JWKS 를 다시 가져온다.
    assert not isinstance(refused.value, TokenSignatureError)
    assert str(refused.value) == "JWT payload is not a JSON object"
    assert refused.value.__cause__ is None
    assert refused.value.__context__ is None


def test_claims_that_are_not_an_object_are_refused_on_any_joserfc(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """joserfc 1.8 앞 판의 모양 — 설치된 판과 무관하게 이 갈래를 잰다."""
    pairs: Any = list(_claims().items())
    token = _signed(json.dumps(_claims()))
    monkeypatch.setattr("joserfc.jwt.decode", lambda *_a, **_k: Token({}, pairs))
    with pytest.raises(TokenValidationError, match="JWT payload is not a JSON object"):
        JwtValidator(issuer=ISSUER, audience="app").validate(token, KeySet([_KEY]))


_CRIT: list[dict[str, object]] = [
    {"crit": ["exp"]},
    {"crit": ["x\r\nforged"]},
    {"crit": ["b64"]},
    {"crit": ["b64"], "b64": True},
    {"crit": ["b64"], "b64": False},
    {"crit": []},
    {"crit": "exp"},
    {"crit": None},
]


@pytest.mark.parametrize("header", _CRIT, ids=repr)
def test_crit_header_is_refused(header: dict[str, object]) -> None:
    with pytest.raises(TokenValidationError) as refused:
        _validate(json.dumps(_claims()), **header)
    assert str(refused.value) == "critical header parameters are not supported"
    assert not isinstance(refused.value, TokenSignatureError)


async def test_crit_header_is_refused_before_any_jwks_load(
    jwks: MagicMock, ajwks: AsyncMock
) -> None:
    config = KeycloakConfig(server_url="https://kc.example.com", realm="r", client_id="app")
    token = _signed(json.dumps(_claims()), crit=["exp"])
    openid: Any = MagicMock()
    with pytest.raises(TokenValidationError, match="critical header parameters"):
        AuthClient(config, OidcEndpoints.for_realm(config), openid=openid).validate(token)
    aio = AsyncAuthClient(config, OidcEndpoints.for_realm(config), openid=openid)
    with pytest.raises(TokenValidationError, match="critical header parameters"):
        await aio.validate(token)
    jwks.assert_not_called()
    ajwks.assert_not_called()


def test_iss_array_is_refused() -> None:
    with pytest.raises(TokenValidationError, match="Issuer mismatch"):
        _validate(json.dumps({**_claims(), "iss": [ISSUER]}))


def test_control_the_same_claims_as_an_object_are_accepted() -> None:
    assert _validate(json.dumps(_claims())) is not None
