"""`scopes` · `signature_algorithms` 에 문자열 하나를 주면 설정이 거부한다
(audit-1218-correctness-misc b).

둘 다 `tuple[str, ...]` 인데 생성자가 모양을 보지 않았다 — 수정 전 실측: `scopes="openid profile"`
은 설정을 지나 글자마다 돌았고(그랜트가 `scope="o p e n i d ..."` 를 보냈다), `b"openid"` 도
지났다. `signature_algorithms="RS256"` 은 글자 `R` 로 `unsupported signature algorithm: R`,
`b"RS256"` 은 `... : 82` 였다(원인을 말하지 않는 문구). 리스트 · 튜플은 오늘 그대로다.
"""

from __future__ import annotations

from typing import Any

import pytest

from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import KeycloakConfigError


def _config(**overrides: Any) -> KeycloakConfig:
    return KeycloakConfig(
        server_url="https://kc.example.com", realm="r", client_id="app", **overrides
    )


@pytest.mark.parametrize("value", ["openid profile", "openid", "", b"openid", b""])
def test_scopes_single_string_refused(value: Any) -> None:
    with pytest.raises(KeycloakConfigError) as refused:
        _config(scopes=value)
    assert str(refused.value) == "scopes must be a sequence of strings, not a single string"


@pytest.mark.parametrize("value", ["RS256", "RS256 ES256", "", b"RS256"])
def test_signature_algorithms_single_string_refused(value: Any) -> None:
    with pytest.raises(KeycloakConfigError) as refused:
        _config(signature_algorithms=value)
    assert str(refused.value) == (
        "signature_algorithms must be a sequence of strings, not a single string"
    )


def test_single_string_rule_keeps_lists_and_tuples() -> None:
    listed = _config(scopes=["openid", "profile"], signature_algorithms=["RS256", "ES256"])
    tupled = _config(scopes=("openid", "profile"), signature_algorithms=("RS256",))

    assert list(listed.scopes) == ["openid", "profile"]
    assert list(listed.signature_algorithms) == ["RS256", "ES256"]
    assert tupled.scopes == ("openid", "profile")
    assert tupled.signature_algorithms == ("RS256",)


def test_single_string_rule_keeps_the_defaults() -> None:
    config = _config()

    assert config.scopes == ("openid",)
    assert config.signature_algorithms == ("RS256",)
