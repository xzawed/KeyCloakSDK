"""설정의 `signature_algorithms` 는 검증기가 공개 JWK 로 검증하는 alg 만 받는다.

수정 전에는 `rs256` · `none` · `HS256` · 오타(`RS265`)가 설정을 지나고, 그 뒤 **모든** 토큰이
`TokenSignatureError("algorithm not allowed")` 로 거부됐다(실측 — 설정 · 검증기 생성 둘 다 통과).
이제 설정 생성이 `unsupported signature algorithm: <name>` 으로 거부한다 — 대소문자는 정확히,
`none` 과 HS(대칭 — JWKS 는 공개 키뿐이다)는 집합에 없다. 빈 집합은 지금처럼 먼저 걸린다.
"""

from __future__ import annotations

import time

import pytest
from joserfc import jwt as jjwt
from joserfc.jwk import ECKey, Key, OKPKey, RSAKey
from joserfc.jws import JWSRegistry

from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import KeycloakConfigError

ISSUER = "https://kc.example.com/realms/r"


def _config(*algs: str) -> KeycloakConfig:
    return KeycloakConfig(
        server_url="https://kc.example.com",
        realm="r",
        client_id="app",
        signature_algorithms=algs,
    )


@pytest.mark.parametrize(
    "name",
    ["rs256", "none", "HS256", "HS384", "HS512", "RS265", "", "RS256 ", "es256", "eddsa"],
)
def test_unsupported_signature_algorithm_is_refused_at_config(name: str) -> None:
    with pytest.raises(KeycloakConfigError) as refused:
        _config(name)
    assert str(refused.value) == f"unsupported signature algorithm: {name}"


def test_unsupported_signature_algorithm_names_the_first_one_in_order() -> None:
    with pytest.raises(KeycloakConfigError) as refused:
        _config("RS256", "rs256", "none")
    assert str(refused.value) == "unsupported signature algorithm: rs256"


def test_unsupported_signature_algorithm_check_comes_after_empty() -> None:
    with pytest.raises(KeycloakConfigError) as refused:
        _config()
    assert str(refused.value) == "signature_algorithms must be non-empty"


def test_unsupported_signature_algorithm_set_keeps_every_verifiable_alg() -> None:
    from keycloak_sdk._internal.jwt import VERIFIABLE_SIGNATURE_ALGORITHMS

    # 집합은 검증기의 joserfc 레지스트리에서 `none` 과 HS 만 뺀 것이다 — EdDSA 포함
    # (아래 시험이 집합의 모든 alg 를 실제로 검증한다)
    assert set(VERIFIABLE_SIGNATURE_ALGORITHMS) == {
        name for name in JWSRegistry.algorithms if name != "none" and not name.startswith("HS")
    }
    assert "EdDSA" in VERIFIABLE_SIGNATURE_ALGORITHMS
    for name in sorted(VERIFIABLE_SIGNATURE_ALGORITHMS):
        assert _config(name).signature_algorithms == (name,)
    assert _config(*sorted(VERIFIABLE_SIGNATURE_ALGORITHMS)).signature_algorithms == tuple(
        sorted(VERIFIABLE_SIGNATURE_ALGORITHMS)
    )


def _public_key_for(alg: str) -> Key:
    """alg 의 키 — 모르는 alg 는 실패다(joserfc 가 alg 를 더하면 이 시험이 판정을 요구한다)."""
    meta = {"kid": "k", "use": "sig"}
    if alg[:2] in ("RS", "PS"):
        return RSAKey.generate_key(2048, meta)
    curves = {"ES256": "P-256", "ES384": "P-384", "ES512": "P-521", "ES256K": "secp256k1"}
    if alg in curves:
        return ECKey.generate_key(curves[alg], meta)
    okp = {"EdDSA": "Ed25519", "Ed25519": "Ed25519", "Ed448": "Ed448"}
    if alg in okp:
        return OKPKey.generate_key(okp[alg], meta)
    raise AssertionError(f"no key family known for {alg}")


@pytest.mark.filterwarnings("ignore:EdDSA is deprecated")
def test_unsupported_signature_algorithm_set_is_what_the_validator_verifies() -> None:
    """집합의 모든 alg 로 서명한 진짜 토큰이 SDK 의 JWKS 적재 · 검증기를 지난다 — 집합이
    검증할 수 없는 이름을 받지 않는다는 판정이다."""
    from keycloak_sdk._internal.jwks_keys import import_usable_keys
    from keycloak_sdk._internal.jwt import VERIFIABLE_SIGNATURE_ALGORITHMS, JwtValidator

    claims = {
        "iss": ISSUER,
        "aud": "app",
        "sub": "u",
        "exp": int(time.time()) + 60,
        "typ": "Bearer",
    }
    for alg in sorted(VERIFIABLE_SIGNATURE_ALGORITHMS):
        key = _public_key_for(alg)
        token = jjwt.encode(
            {"alg": alg, "kid": "k"}, claims, key, registry=JWSRegistry(algorithms=[alg])
        )
        keys = import_usable_keys({"keys": [key.as_dict(private=False)]})
        validated = JwtValidator(issuer=ISSUER, audience="app", allowed_algs=(alg,)).validate(
            token, keys
        )
        assert validated.subject == "u", alg
