"""AuthClient 단위 테스트. python-keycloak `KeycloakOpenID`를 목으로 주입한다.

`auth.py`는 네트워크 경계라 커버리지 게이트(G3)에서 제외되지만(pyproject omit), 이
스위트는 커버리지가 아니라 매핑·PKCE·에러 변환·JWKS 배선 "행동"을 증명하기 위한 것이다.
"""

from __future__ import annotations

import base64
import hashlib
import os
import time
from unittest.mock import MagicMock
from urllib.parse import parse_qs, urlparse

import pytest
from joserfc import jwt as jjwt
from joserfc.jwk import ECKey, RSAKey
from keycloak import KeycloakOpenID
from keycloak.exceptions import KeycloakAuthenticationError, KeycloakGetError

from keycloak_sdk._internal.backoff import JwksFailureBackoff
from keycloak_sdk._internal.jwt import JWT_MAX_BYTES
from keycloak_sdk.auth import AuthClient
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import (
    KeycloakAuthError,
    KeycloakTransportError,
    TokenKeyError,
    TokenSignatureError,
    TokenValidationError,
)
from keycloak_sdk.oidc import OidcEndpoints
from keycloak_sdk.tokens import IntrospectionResult, TokenSet, ValidatedToken
from tests.unit.conftest import OCT_SHAPES, UNREADABLE_JWKS, b64u, hs_token


class _FakeClock:
    """백오프 창을 결정적으로 넘기기 위한 시계 — sleep 하지 않는다."""

    def __init__(self) -> None:
        self.t = 1000.0

    def __call__(self) -> float:
        return self.t

    def advance(self, seconds: float) -> None:
        self.t += seconds


def _config(**overrides: object) -> KeycloakConfig:
    defaults: dict[str, object] = {
        "server_url": "https://kc.example.com",
        "realm": "r",
        "client_id": "app",
        "client_secret": "s3cret",
    }
    defaults.update(overrides)
    return KeycloakConfig(**defaults)  # type: ignore[arg-type]


def _client(openid: MagicMock, config: KeycloakConfig | None = None) -> AuthClient:
    cfg = config or _config()
    endpoints = OidcEndpoints.for_realm(cfg)
    return AuthClient(cfg, endpoints, openid=openid)


def test_constructs_real_openid_when_not_injected():
    """openid 미지정 시 config로부터 실제 KeycloakOpenID를 생성한다(네트워크 호출 없음)."""
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)

    client = AuthClient(config, endpoints)

    assert isinstance(client._openid, KeycloakOpenID)
    assert client._openid.realm_name == "r"
    assert client._openid.client_id == "app"


def test_injected_openid_is_used_verbatim():
    openid = MagicMock(spec=KeycloakOpenID)
    client = _client(openid)

    assert client._openid is openid


def test_wrap_translates_authentication_error_to_auth_error():
    """`_wrap`은 401(KeycloakAuthenticationError)을 KeycloakAuthError로 변환하고
    OAuth `error` 코드를 response_body에서 파싱해 보존한다."""
    client = _client(MagicMock(spec=KeycloakOpenID))

    def boom() -> None:
        raise KeycloakAuthenticationError(
            error_message=b'{"error": "invalid_grant", "error_description": "bad creds"}',
            response_code=401,
            response_body=b'{"error": "invalid_grant", "error_description": "bad creds"}',
        )

    with pytest.raises(KeycloakAuthError) as excinfo:
        client._wrap(boom)

    assert excinfo.value.error == "invalid_grant"


def test_wrap_translates_error_with_response_code_but_no_json_body():
    """response_body가 JSON이 아니거나 없으면 error 코드는 None으로 남는다(크래시 없음)."""
    client = _client(MagicMock(spec=KeycloakOpenID))

    def boom() -> None:
        raise KeycloakAuthenticationError(error_message="nope", response_code=400)

    with pytest.raises(KeycloakAuthError) as excinfo:
        client._wrap(boom)

    assert excinfo.value.error is None


def test_wrap_translates_error_without_response_code_to_transport_error():
    """response_code가 없으면(네트워크/전송 계층 오류) KeycloakTransportError로 변환한다."""
    client = _client(MagicMock(spec=KeycloakOpenID))

    def boom() -> None:
        raise KeycloakGetError(error_message="connection reset")

    with pytest.raises(KeycloakTransportError):
        client._wrap(boom)


def test_wrap_passes_through_successful_result():
    client = _client(MagicMock(spec=KeycloakOpenID))

    assert client._wrap(lambda: 42) == 42


def test_wrap_reraises_an_sdk_exception_unchanged():
    """`keycloak_sdk` 예외는 python-keycloak 실패가 아니다 — 같은 객체를 변환 없이 다시 던진다."""
    client = _client(MagicMock(spec=KeycloakOpenID))
    original = KeycloakTransportError("already ours")

    def boom() -> None:
        raise original

    with pytest.raises(KeycloakTransportError) as excinfo:
        client._wrap(boom)

    assert excinfo.value is original


def test_wrap_reraises_a_runtime_error_from_the_callable_unchanged():
    """호출 자체가 던진 `RuntimeError`(우리 버그)는 `KeycloakError` 도 아니고 python-keycloak
    프레임을 지나지도 않는다 — 같은 객체 그대로 전파된다."""
    client = _client(MagicMock(spec=KeycloakOpenID))
    original = RuntimeError("bug in the callable")

    def boom() -> None:
        raise original

    with pytest.raises(RuntimeError) as excinfo:
        client._wrap(boom)

    assert excinfo.value is original


# --- 3.3: client_credentials_token + PKCE authorization_url ---------------------


def test_client_credentials_token_maps_response():
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.return_value = {
        "access_token": "acc",
        "refresh_token": "ref",
        "token_type": "Bearer",
        "scope": "openid",
        "expires_in": 300,
    }
    client = _client(openid)

    before = time.time()
    result = client.client_credentials_token()
    after = time.time()

    openid.token.assert_called_once_with(grant_type="client_credentials", scope="openid")
    assert isinstance(result, TokenSet)
    assert result.access_token == "acc"
    assert result.refresh_token == "ref"
    assert result.expires_at is not None
    assert before + 300 <= result.expires_at <= after + 300


def test_client_credentials_passes_scopes():
    """`config.scopes`가 `token()` 호출에 스페이스 조인된 `scope`로 전달돼야 한다 —
    미전달 시 python-keycloak이 `"openid"`로 고정해 추가 스코프가 무시된다."""
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.return_value = {
        "access_token": "acc",
        "token_type": "Bearer",
        "scope": "openid profile",
        "expires_in": 300,
    }
    config = _config(scopes=("openid", "profile"))
    client = _client(openid, config=config)

    client.client_credentials_token()

    _, kwargs = openid.token.call_args
    assert "profile" in kwargs["scope"]
    openid.token.assert_called_once_with(grant_type="client_credentials", scope="openid profile")


def test_client_credentials_token_wraps_auth_error():
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.side_effect = KeycloakAuthenticationError(
        error_message="bad secret",
        response_code=401,
    )
    client = _client(openid)

    with pytest.raises(KeycloakAuthError):
        client.client_credentials_token()


def test_authorization_url_contains_pkce_state_and_nonce():
    """sync도 async 미러와 동형으로 `OidcEndpoints`에서 직접 조립한다(네트워크 없음).

    ⚠️ 예전에는 `openid.auth_url()`에 위임했다. 그 헬퍼는 `URL_AUTH.format()`뿐이라
    **퍼센트 인코딩을 하지 않는다**(python-keycloak 7.1.1을 직접 실행해 확인:
    공백이 원문으로 남고 `redirect_uri` 안의 `&`가 그대로 나가 뒤따르는 값이 별도
    파라미터로 주입됐다). 덤으로 그 경로는 discovery 왕복을 한 번 더 탔다.
    """
    openid = MagicMock(spec=KeycloakOpenID)
    config = _config(scopes=("openid", "profile"))
    client = _client(openid, config=config)
    openid.reset_mock()  # 생성은 세션의 어댑터 표를 읽는다(재시도 끄기) — 재는 것은 조립이다

    result = client.authorization_url("https://app.example.com/callback")

    assert result.code_verifier and result.state and result.nonce
    # PKCE verifier/state/nonce are unpredictable secrets — ensure the client
    # doesn't degenerate to fixed/empty values.
    assert len(result.code_verifier) >= 43  # RFC 7636 minimum length
    assert result.state != result.nonce

    endpoints = OidcEndpoints.for_realm(config)
    assert result.url.startswith(endpoints.authorization)
    qs = parse_qs(urlparse(result.url).query)
    assert qs["response_type"] == ["code"]
    assert qs["client_id"] == ["app"]
    assert qs["redirect_uri"] == ["https://app.example.com/callback"]
    assert qs["scope"] == ["openid profile"]
    assert qs["state"] == [result.state]
    assert qs["nonce"] == [result.nonce]
    assert qs["code_challenge_method"] == ["S256"]

    expected_challenge = (
        base64.urlsafe_b64encode(hashlib.sha256(result.code_verifier.encode()).digest())
        .rstrip(b"=")
        .decode()
    )
    assert qs["code_challenge"] == [expected_challenge]

    # 조립은 네트워크를 타지 않는다 — 주입된 openid 목이 손대지지 않아야 한다.
    assert not openid.mock_calls


def test_authorization_url_percent_encodes_and_resists_param_injection():
    """인코딩이 없으면 `redirect_uri` 안의 `&`가 **별도 파라미터를 주입**한다.

    실측(python-keycloak 7.1.1 직접 실행): `auth_url`이
    `redirect_uri=https://app.example/cb?x=1 y&z=2` 를 그대로 이어 붙여 `z=2`가
    최상위 쿼리 파라미터가 됐고 공백도 원문으로 남았다.
    """
    openid = MagicMock(spec=KeycloakOpenID)
    client = _client(openid, config=_config(scopes=("openid",)))

    # 원문 공백은 이제 조립 전에 거부된다(R3 —
    # test_authorization_redirect_uri.py). 그래서 인코딩된 공백 `%20` 을 싣는다 —
    # 왕복 단언이 `%` 자신의 인코딩까지 본다.
    hostile = "https://app.example.com/cb?x=1%20y&z=2"
    result = client.authorization_url(hostile)

    assert " " not in result.url, f"원문 공백이 남았다: {result.url}"
    qs = parse_qs(urlparse(result.url).query)
    # 왕복해서 원래 값 그대로 읽혀야 한다.
    assert qs["redirect_uri"] == [hostile]
    # 그리고 주입된 파라미터가 없어야 한다.
    assert "z" not in qs, f"redirect_uri 의 &가 파라미터를 주입했다: {sorted(qs)}"


def test_authorization_url_repr_masks_verifier():
    """`AuthorizationUrl.__repr__`은 PKCE `code_verifier`를 마스킹해야 한다 — 기본
    dataclass repr은 평문 verifier를 로그/예외 트레이스에 노출시킨다(보안 결함)."""
    openid = MagicMock(spec=KeycloakOpenID)
    openid.auth_url.return_value = "https://kc.example.com/auth?mocked=1"
    client = _client(openid)

    result = client.authorization_url("https://app.example.com/callback")

    rendered = repr(result)
    assert result.code_verifier not in rendered
    assert result.url in rendered
    assert result.state in rendered
    assert result.nonce in rendered


def test_authorization_url_generates_distinct_verifiers_per_call():
    openid = MagicMock(spec=KeycloakOpenID)
    openid.auth_url.return_value = "https://kc.example.com/auth"
    client = _client(openid)

    first = client.authorization_url("https://app/cb")
    second = client.authorization_url("https://app/cb")

    assert first.code_verifier != second.code_verifier
    assert first.state != second.state
    assert first.nonce != second.nonce


def test_authorization_url_makes_no_network_call():
    """⚠️ 이 테스트는 전에 「전송 오류를 감싼다」였다 — 그 자체가 결함의 증거였다.

    조립에 네트워크가 필요했던 이유는 `openid.auth_url()`이 `well_known()` discovery를
    지연 로드했기 때문이다. 이제 `OidcEndpoints`에서 직접 조립하므로 감쌀 전송 오류가
    없다(`aio` 미러와 동형). IdP가 죽어 있어도 인가 URL은 만들어져야 한다.
    """
    openid = MagicMock(spec=KeycloakOpenID)
    openid.auth_url.side_effect = KeycloakGetError(error_message="dns failure")
    client = _client(openid)
    openid.reset_mock()  # 생성은 세션의 어댑터 표를 읽는다(재시도 끄기) — 재는 것은 조립이다

    result = client.authorization_url("https://app/cb")

    assert result.url.startswith("https://")
    assert not openid.mock_calls, f"네트워크를 탔다: {openid.mock_calls}"


# --- 3.4: exchange_code / refresh / logout / introspect --------------------------


def test_exchange_code_maps_response_and_delegates_pkce_args():
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.return_value = {
        "access_token": "acc2",
        "refresh_token": "ref2",
        "id_token": "id2",
        "token_type": "Bearer",
        "scope": "openid profile",
        "expires_in": 60,
    }
    client = _client(openid)

    result = client.exchange_code("auth-code", "https://app/cb", "verifier-xyz")

    openid.token.assert_called_once_with(
        grant_type="authorization_code",
        code="auth-code",
        redirect_uri="https://app/cb",
        code_verifier="verifier-xyz",
    )
    assert isinstance(result, TokenSet)
    assert result.access_token == "acc2"
    assert result.id_token == "id2"


def test_exchange_code_wraps_auth_error_on_invalid_grant():
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.side_effect = KeycloakAuthenticationError(
        error_message='{"error": "invalid_grant"}',
        response_code=400,
        response_body=b'{"error": "invalid_grant"}',
    )
    client = _client(openid)

    with pytest.raises(KeycloakAuthError) as excinfo:
        client.exchange_code("bad-code", "https://app/cb", "verifier")

    assert excinfo.value.error == "invalid_grant"


def _exchange_client_with_id_token(id_token: str | None, jwks) -> tuple[AuthClient, RSAKey]:
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    config = _config()
    openid = MagicMock(spec=KeycloakOpenID)
    response: dict[str, object] = {"access_token": "acc", "token_type": "Bearer", "expires_in": 60}
    if id_token is not None:
        response["id_token"] = id_token
    openid.token.return_value = response
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    return _client(openid, config=config), key


def test_exchange_code_validates_id_token_and_accepts_matching_nonce(jwks):
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    id_token = _signed_token(
        key, issuer=endpoints.issuer, audience=config.client_id, nonce="server-nonce", typ="ID"
    )
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.return_value = {
        "access_token": "acc",
        "id_token": id_token,
        "token_type": "Bearer",
        "expires_in": 60,
    }
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    client = _client(openid, config=config)

    result = client.exchange_code("code", "https://app/cb", "verifier", nonce="server-nonce")

    assert result.access_token == "acc"


def test_exchange_code_rejects_mismatched_nonce(jwks):
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    id_token = _signed_token(
        key, issuer=endpoints.issuer, audience=config.client_id, nonce="server-nonce", typ="ID"
    )
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.return_value = {
        "access_token": "acc",
        "id_token": id_token,
        "token_type": "Bearer",
        "expires_in": 60,
    }
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    client = _client(openid, config=config)

    with pytest.raises(KeycloakAuthError, match="nonce"):
        client.exchange_code("code", "https://app/cb", "verifier", nonce="attacker-nonce")


def test_exchange_code_rejects_missing_id_token_when_nonce_expected(jwks):
    client, _ = _exchange_client_with_id_token(id_token=None, jwks=jwks)

    with pytest.raises(KeycloakAuthError, match="id_token"):
        client.exchange_code("code", "https://app/cb", "verifier", nonce="server-nonce")


def test_exchange_code_rejects_a_forged_rs256_id_token_whose_nonce_matches(jwks):
    """서명만 틀린 RS256 id_token — 실서버로는 만들 수 없는 거부 경로라 여기서 증명한다.

    통합 테스트(`test_code_exchange_it.py`)의 서명 음성은 HS256 토큰뿐이라, RS256 에서만 검증을
    건너뛰는 구현은 거기서 초록이다(Grok 레그가 찾고 실측으로 확인)."""
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    forger = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})  # JWKS 의 k1 과 kid 만 같다
    forged = _signed_token(
        forger, issuer=endpoints.issuer, audience=config.client_id, nonce="server-nonce", typ="ID"
    )
    client, _ = _exchange_client_with_id_token(id_token=forged, jwks=jwks)

    with pytest.raises(KeycloakAuthError, match="invalid id_token") as refused:
        client.exchange_code("code", "https://app/cb", "verifier", nonce="server-nonce")
    assert type(refused.value.__cause__) is TokenSignatureError


def test_exchange_code_skips_id_token_validation_without_nonce(jwks):
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    id_token = _signed_token(
        key, issuer=endpoints.issuer, audience=config.client_id, nonce="server-nonce"
    )
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.return_value = {
        "access_token": "acc",
        "id_token": id_token,
        "token_type": "Bearer",
        "expires_in": 60,
    }
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    client = _client(openid, config=config)

    result = client.exchange_code("code", "https://app/cb", "verifier")

    assert result.access_token == "acc"
    jwks.assert_not_called()


# --- id_token 의 aud 는 client_id 로 잰다 — `expected_audience` 는 access 전용이다 ------------
# OIDC Core §2·§3.1.3.7: id_token `aud` 는 client_id 를 MUST 담는다. `expected_audience` 는
# 액세스 토큰의 리소스 서버 제한(RFC 9700 §2.3)이라 id_token 에 걸면, 재정의한 소비자는 nonce 를
# 넘긴 코드 교환을 전혀 할 수 없었다(실서버 실측: `Audience not contained`).

_API = "some-api"


def _override_setup(jwks) -> tuple[AuthClient, MagicMock, RSAKey, OidcEndpoints]:
    """`expected_audience` 를 리소스 서버로 재정의한 클라이언트. 토큰 응답은 `_answer` 가 싣는다."""
    config = _config(expected_audience=_API)
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    openid = MagicMock(spec=KeycloakOpenID)
    return _client(openid, config=config), openid, key, OidcEndpoints.for_realm(config)


def _answer(openid: MagicMock, id_token: str, access: str = "acc") -> None:
    openid.token.return_value = {
        "access_token": access,
        "id_token": id_token,
        "token_type": "Bearer",
        "expires_in": 60,
    }


@pytest.mark.parametrize("aud", ["app", ["app", _API], [_API, "app"]])
def test_exchange_code_checks_the_id_token_aud_against_the_client_id_under_an_override(jwks, aud):
    """A1 — 재정의가 있어도 `aud` 에 client_id 가 있는 id_token 의 교환은 통과한다. azp 는
    Keycloak 의 id_token 처럼 client_id 다 — aud 가 여럿이면 OIDC Core §3.1.3.7 ④ 가 그것을
    요구한다."""
    client, openid, key, endpoints = _override_setup(jwks)
    claims = {"nonce": "n", "azp": "app", "typ": "ID"}
    _answer(openid, _signed_token(key, issuer=endpoints.issuer, audience=aud, **claims))

    tokens = client.exchange_code("code", "https://app/cb", "verifier", nonce="n")

    assert tokens.id_token


@pytest.mark.parametrize("aud", [_API, [_API], [_API, "other"]])
def test_exchange_code_refuses_an_id_token_without_the_client_id_even_if_aud_is_the_override(
    jwks, aud
):
    """A2 — `aud` 가 재정의 값뿐인 id_token 은 거부다. 재정의 값은 id_token 을 통과시키지 않는다."""
    client, openid, key, endpoints = _override_setup(jwks)
    _answer(openid, _signed_token(key, issuer=endpoints.issuer, audience=aud, nonce="n", typ="ID"))

    with pytest.raises(KeycloakAuthError, match="invalid id_token") as refused:
        client.exchange_code("code", "https://app/cb", "verifier", nonce="n")
    assert type(refused.value.__cause__) is TokenValidationError
    assert str(refused.value.__cause__) == "Audience not contained"


def test_validate_keeps_the_override_for_access_tokens_after_an_exchange(jwks):
    """A3 — access 검증은 재정의를 계속 쓴다. 교환이 기대 audience 를 바꿔 놓지 않는다."""
    client, openid, key, endpoints = _override_setup(jwks)
    id_token = _signed_token(key, issuer=endpoints.issuer, audience="app", nonce="n", typ="ID")
    access = _signed_token(key, issuer=endpoints.issuer, audience=_API)
    _answer(openid, id_token, access)

    tokens = client.exchange_code("code", "https://app/cb", "verifier", nonce="n")

    assert _API in client.validate(tokens.access_token).audience
    # 반대편: `validate()` 는 client_id 를 기대하지 않는다 — 교환이 통과시킨 id_token 도 거부다.
    with pytest.raises(TokenValidationError, match="Audience not contained"):
        client.validate(id_token)


def _id_claims(endpoints: OidcEndpoints, **changes: object) -> dict[str, object]:
    """Keycloak 의 id_token 모양(typ `ID`) — `changes` 가 덮고, 값이 None 인 클레임은 뺀다."""
    claims: dict[str, object] = {
        "iss": endpoints.issuer,
        "aud": "app",
        "sub": "user-1",
        "exp": int(time.time()) + 60,
        "nonce": "n",
        "typ": "ID",
    }
    claims.update(changes)
    return {k: v for k, v in claims.items() if v is not None}


@pytest.mark.parametrize(
    ("changes", "nonce", "cause", "reason"),
    [
        (
            {"iss": "https://evil.example.com/realms/r"},
            "n",
            TokenValidationError,
            "Issuer mismatch",
        ),
        ({"exp": None}, "n", TokenValidationError, "Missing exp claim"),
        ({"exp": -60}, "n", TokenValidationError, "Token expired"),  # 스큐(30초) 밖
        ({"nbf": 60}, "n", TokenValidationError, "Token not yet valid"),  # 스큐 밖
        ({}, "other", None, "unexpected nonce"),
    ],
)
def test_exchange_code_keeps_iss_exp_skew_and_nonce_checks_under_an_override(
    jwks, changes, nonce, cause, reason
):
    """A4 — 재정의 아래에서도 aud 만 바뀐다. iss·exp·스큐·nonce 대조는 그대로다."""
    client, openid, key, endpoints = _override_setup(jwks)
    now = int(time.time())
    timed = {k: now + v for k, v in changes.items() if k in ("exp", "nbf") and v is not None}
    claims = _id_claims(endpoints, **{**changes, **timed})
    _answer(openid, jjwt.encode({"alg": "RS256", "kid": key.kid}, claims, key))

    with pytest.raises(KeycloakAuthError) as refused:
        client.exchange_code("code", "https://app/cb", "verifier", nonce=nonce)
    if cause is None:
        assert str(refused.value) == f"authorization code exchange failed: {reason}"
    else:
        assert str(refused.value) == "authorization code exchange failed: invalid id_token"
        assert type(refused.value.__cause__) is cause
        assert str(refused.value.__cause__) == reason


def test_exchange_code_keeps_the_clock_skew_under_an_override(jwks):
    """A4 대조군 — 스큐 안(10초 전 만료)의 id_token 은 통과한다. 스큐가 0 이 되면 여기서 깨진다."""
    client, openid, key, endpoints = _override_setup(jwks)
    claims = _id_claims(endpoints, exp=int(time.time()) - 10)
    _answer(openid, jjwt.encode({"alg": "RS256", "kid": key.kid}, claims, key))

    assert client.exchange_code("code", "https://app/cb", "verifier", nonce="n").id_token


def test_exchange_code_keeps_the_algorithm_pin_under_an_override(jwks):
    """A4 — 알고리즘 핀(기본 RS256)도 그대로다: ES256 id_token 은 서명 단계에서 거부된다."""
    config = _config(expected_audience=_API)
    endpoints = OidcEndpoints.for_realm(config)
    key = ECKey.generate_key("P-256", {"kid": "k1", "use": "sig"})
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    openid = MagicMock(spec=KeycloakOpenID)
    _answer(openid, jjwt.encode({"alg": "ES256", "kid": key.kid}, _id_claims(endpoints), key))
    client = _client(openid, config=config)

    with pytest.raises(KeycloakAuthError, match="invalid id_token") as refused:
        client.exchange_code("code", "https://app/cb", "verifier", nonce="n")
    assert type(refused.value.__cause__) is TokenSignatureError


def test_exchange_and_validate_share_one_jwks_store(jwks):
    """A5 — 교환 뒤 access 검증은 JWKS 를 다시 가져오지 않는다. 키 저장소는 하나다.

    대조군: 두 번째 저장소(다른 `AuthClient`)는 **실제로** 한 번 더 가져온다 — 이 카운터가 두 번째
    저장소를 볼 수 있다는 증거다. id_token 경로가 제 저장소를 만들면 첫 단언에서 2 가 된다."""
    client, openid, key, endpoints = _override_setup(jwks)
    access = _signed_token(key, issuer=endpoints.issuer, audience=_API)
    id_token = _signed_token(key, issuer=endpoints.issuer, audience="app", nonce="n", typ="ID")
    _answer(openid, id_token, access)

    client.exchange_code("code", "https://app/cb", "verifier", nonce="n")
    assert jwks.call_count == 1
    assert client._jwks_keys.fresh() is not None  # 교환이 채운 것이 **이** 저장소다
    client.validate(access)
    assert jwks.call_count == 1

    second_store = _client(MagicMock(spec=KeycloakOpenID), config=_config(expected_audience=_API))
    second_store.validate(access)
    assert jwks.call_count == 2


def test_exchange_and_validate_share_one_forced_refetch_window(jwks):
    """A5 — 교환의 미해결 kid 가 연 30초 창을 `validate()` 가 이어받는다. 재조회 제한이 하나다."""
    client, openid, _, endpoints = _override_setup(jwks)
    stranger = RSAKey.generate_key(2048, {"kid": "x1", "use": "sig"})
    other = RSAKey.generate_key(2048, {"kid": "x2", "use": "sig"})
    claims = {"nonce": "n", "typ": "ID"}
    _answer(openid, _signed_token(stranger, issuer=endpoints.issuer, audience="app", **claims))

    with pytest.raises(KeycloakAuthError, match="invalid id_token"):
        client.exchange_code("code", "https://app/cb", "verifier", nonce="n")
    assert jwks.call_count == 2  # 최초 로드 + 강제 재조회 1

    with pytest.raises(TokenKeyError):
        client.validate(_signed_token(other, issuer=endpoints.issuer, audience=_API))
    assert jwks.call_count == 2  # 교환이 연 창 안이다 — 나가지 않는다


def test_exchange_and_validate_share_one_cold_cache_backoff(jwks):
    """A5 — 콜드 캐시 + IdP 장애의 백오프도 하나다.

    교환이 실패시킨 창 안에서 `validate()` 는 IdP 로 나가지 않는다."""
    client, openid, key, endpoints = _override_setup(jwks)
    client._jwks_backoff = JwksFailureBackoff(clock=_FakeClock(), jitter=lambda: 1.0)
    jwks.side_effect = KeycloakTransportError("idp down")
    id_token = _signed_token(key, issuer=endpoints.issuer, audience="app", nonce="n", typ="ID")
    _answer(openid, id_token)

    with pytest.raises(KeycloakTransportError, match="idp down"):
        client.exchange_code("code", "https://app/cb", "verifier", nonce="n")
    with pytest.raises(KeycloakTransportError, match="backing off"):
        client.validate(_signed_token(key, issuer=endpoints.issuer, audience=_API))
    assert jwks.call_count == 1


# --- typ · azp — 두 경로가 갈리는 두 검사(파사드 배선) ---------------------------------
# (A) `validate()` 는 Keycloak 의 access 아닌 토큰(typ ID · Refresh · Offline · Logout ·
# Serialized-ID)을 거부한다. (B) nonce 교환의 id_token 은 OIDC Core §3.1.3.7 ④⑤ 를
# 지킨다 — aud 가 여럿이면 azp 가 있어야 하고, 있는 azp 는 client_id 다. 어느 검사도 다른
# 경로에 걸리지 않는다. 검증기 칸(다섯 typ 전부 · 경계값)은 `test_jwt.py` 다.

_NO_AZP = object()  # azp 클레임 자체가 없다
#: typ 클레임 자체가 없다 — `_signed_token` 이 그 클레임을 뺀다(None 은 JSON null 로 남는다).
_NO_TYP = object()
_AZP_MISMATCH = "Authorized party (azp) mismatch"
_AZP_MISSING = "Missing azp claim for multiple audiences"


def _exchange_setup(jwks) -> tuple[AuthClient, MagicMock, RSAKey, OidcEndpoints]:
    """재정의 없는 교환 클라이언트(client_id `app`). 토큰 응답은 `_answer` 가 싣는다."""
    config = _config()
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    openid = MagicMock(spec=KeycloakOpenID)
    return _client(openid, config=config), openid, key, OidcEndpoints.for_realm(config)


def _azp(azp: object) -> dict[str, object]:
    return {} if azp is _NO_AZP else {"azp": azp}


@pytest.mark.parametrize("typ", ["ID", "Logout", "Refresh"])
def test_validate_refuses_a_keycloak_token_that_is_not_an_access_token(jwks, typ):
    """(A) — id_token · 백채널 로그아웃 토큰 · refresh 토큰이 `validate()` 를 통과하지
    못한다. 클레임 실패라 JWKS 를 다시 가져오지 않는다."""
    client, key, endpoints = _validate_client(_config(), jwks)
    token = _signed_token(key, issuer=endpoints.issuer, audience="app", typ=typ)

    with pytest.raises(TokenValidationError) as refused:
        client.validate(token)

    assert type(refused.value) is TokenValidationError
    assert str(refused.value) == f"Token is not an access token (typ {typ})"
    assert jwks.call_count == 1


@pytest.mark.parametrize("typ", ["Bearer", "bearer", "DPoP", "dpop"])
def test_validate_accepts_an_access_token_typ(jwks, typ):
    """(A) 허용 목록 — typ 가 ASCII 대소문자를 무시하고 `Bearer` · `DPoP` 면 통과한다
    (등록부 access-token-typ-deny-list)."""
    client, key, endpoints = _validate_client(_config(), jwks)

    result = client.validate(_signed_token(key, issuer=endpoints.issuer, audience="app", typ=typ))

    assert (result.subject, result.claims["typ"]) == ("user-1", typ)


_NOT_ACCESS = "Token is not an access token (typ is not Bearer or DPoP)"


@pytest.mark.parametrize(
    "typ",
    [
        pytest.param(_NO_TYP, id="absent"),
        pytest.param("at+jwt", id="at+jwt"),
        pytest.param("CANARY-TYP-7c2e", id="token-chosen string"),
        pytest.param(1, id="number"),
        pytest.param(None, id="null"),
        pytest.param(["Bearer"], id="array"),
    ],
)
def test_validate_refuses_a_token_not_typed_bearer_or_dpop(jwks, typ):
    """(A) — 허용 목록 밖은 상수 문구로 거부한다(토큰이 고른 typ 를 싣지 않는다). 클레임 실패라
    JWKS 를 다시 가져오지 않는다."""
    client, key, endpoints = _validate_client(_config(), jwks)
    token = _signed_token(key, issuer=endpoints.issuer, audience="app", typ=typ)

    with pytest.raises(TokenValidationError) as refused:
        client.validate(token)

    assert type(refused.value) is TokenValidationError
    assert str(refused.value) == _NOT_ACCESS
    assert jwks.call_count == 1


def test_validate_refuses_a_jarm_authorization_response(jwks):
    """JARM 인가 응답(Keycloak `AuthorizationResponseToken`) — typ 가 없고 iss = realm · aud =
    client_id · exp · code · state. 기본 설정(기대 audience = client_id)의 aud 검사를 지나 액세스
    토큰으로 받아들여지던 모양이다."""
    client, key, endpoints = _validate_client(_config(), jwks)
    claims = {"iss": endpoints.issuer, "aud": "app", "exp": int(time.time()) + 60, "code": "c0de"}
    jarm = jjwt.encode({"alg": "RS256", "kid": key.kid}, {**claims, "state": "s1"}, key)

    with pytest.raises(TokenValidationError) as refused:
        client.validate(jarm)

    assert str(refused.value) == _NOT_ACCESS


def test_validate_does_not_judge_azp(jwks):
    """(B) 는 access 경로에 걸리지 않는다 — aud 가 여럿이고 azp 가 없거나 남인 access
    토큰도 통과한다."""
    client, key, endpoints = _validate_client(_config(), jwks)

    for azp in (_NO_AZP, "frontend"):
        token = _signed_token(key, issuer=endpoints.issuer, audience=["app", "x"], **_azp(azp))
        assert client.validate(token).subject == "user-1"


def test_exchange_code_accepts_an_id_token_whose_typ_is_id(jwks):
    """(A) 는 교환의 id_token 경로에 걸리지 않는다 — Keycloak 의 id_token 은 typ 가 `ID` 다."""
    client, openid, key, endpoints = _exchange_setup(jwks)
    claims = {"nonce": "n", "typ": "ID", "azp": "app"}
    _answer(openid, _signed_token(key, issuer=endpoints.issuer, audience="app", **claims))

    tokens = client.exchange_code("code", "https://app/cb", "verifier", nonce="n")

    assert tokens.id_token


@pytest.mark.parametrize(
    ("aud", "azp"),
    [
        pytest.param("app", _NO_AZP, id="single aud, no azp"),
        pytest.param(["app", "other"], "app", id="several auds, azp is the client"),
    ],
)
def test_exchange_code_accepts_an_id_token_whose_azp_names_the_client(jwks, aud, azp):
    """(B) 통과 칸 — aud 가 하나면 azp 는 없어도 되고, aud 가 여럿이면 azp 가 client_id 다."""
    client, openid, key, endpoints = _exchange_setup(jwks)
    claims = {"nonce": "n", "typ": "ID", **_azp(azp)}
    _answer(openid, _signed_token(key, issuer=endpoints.issuer, audience=aud, **claims))

    tokens = client.exchange_code("code", "https://app/cb", "verifier", nonce="n")

    assert tokens.id_token


@pytest.mark.parametrize(
    ("aud", "azp", "reason"),
    [
        pytest.param("app", "evil", _AZP_MISMATCH, id="single aud, foreign azp"),
        pytest.param(["app", "evil"], _NO_AZP, _AZP_MISSING, id="several auds, no azp"),
        pytest.param(["app", "evil"], "evil", _AZP_MISMATCH, id="several auds, foreign azp"),
    ],
)
def test_exchange_code_refuses_an_id_token_whose_azp_breaks_oidc_core(jwks, aud, azp, reason):
    """(B) — 실패는 다른 id_token 실패와 같은 모양이다(`invalid id_token`, 원인이 이유를 말한다)."""
    client, openid, key, endpoints = _exchange_setup(jwks)
    claims = {"nonce": "n", "typ": "ID", **_azp(azp)}
    _answer(openid, _signed_token(key, issuer=endpoints.issuer, audience=aud, **claims))

    with pytest.raises(KeycloakAuthError) as refused:
        client.exchange_code("code", "https://app/cb", "verifier", nonce="n")

    assert str(refused.value) == "authorization code exchange failed: invalid id_token"
    assert type(refused.value.__cause__) is TokenValidationError
    assert str(refused.value.__cause__) == reason


def test_exchange_code_checks_azp_against_the_client_id_under_an_override(jwks):
    """(B) 의 기준은 `expected_audience` 가 아니라 client_id 다 — 재정의 값을 azp 로 단
    id_token 은 거부다."""
    client, openid, key, endpoints = _override_setup(jwks)
    aud = ["app", _API]
    for_client = {"nonce": "n", "typ": "ID", "azp": "app"}
    _answer(openid, _signed_token(key, issuer=endpoints.issuer, audience=aud, **for_client))
    assert client.exchange_code("code", "https://app/cb", "verifier", nonce="n").id_token

    for_api = {**for_client, "azp": _API}
    _answer(openid, _signed_token(key, issuer=endpoints.issuer, audience=aud, **for_api))
    with pytest.raises(KeycloakAuthError, match="invalid id_token") as refused:
        client.exchange_code("code", "https://app/cb", "verifier", nonce="n")
    assert str(refused.value.__cause__) == _AZP_MISMATCH


# --- validate_id_token — 공개 id_token 검증(등록부 id-token-validator-not-public) -----------------
# 교환이 nonce 를 대조하기 **전에** 돌리는 그 검사다(같은 내부 함수): 서명(`validate()` 와 같은 키
# 저장소) · alg 핀 · 길이 상한 · iss · aud ∋ client_id(`expected_audience` 가 아니다) · exp · 스큐 ·
# 종류(payload typ 가 정확히 `ID`) · azp(OIDC Core §3.1.3.7 ④⑤). nonce 는 보지 않는다. 실패는
# `validate()` 와 같은 `TokenValidationError` 다.

_NOT_ID_TOKEN = 'Token is not an id_token (typ is not "ID")'


def test_validate_id_token_accepts_a_keycloak_id_token_and_returns_its_claims(jwks):
    client, key, endpoints = _validate_client(_config(), jwks)
    token = _signed_token(
        key, issuer=endpoints.issuer, audience="app", azp="app", typ="ID", nonce="n"
    )

    result = client.validate_id_token(token)

    assert result.subject == "user-1"
    assert result.issuer == endpoints.issuer
    assert result.audience == ("app",)
    assert {k: result.claims[k] for k in ("typ", "azp", "nonce")} == {
        "typ": "ID",
        "azp": "app",
        "nonce": "n",
    }


def test_validate_id_token_refuses_an_access_token_issued_to_the_client(jwks):
    """이 규칙이 닫는 틈 — aud 에 client_id 가 있고 azp 가 client_id 인 액세스 토큰(typ `Bearer`)은
    종류 말고는 id_token 검사를 전부 지난다. 같은 토큰을 `validate()` 는 받는다(전제)."""
    client, key, endpoints = _validate_client(_config(), jwks)
    token = _signed_token(
        key, issuer=endpoints.issuer, audience=["app", "account"], azp="app", typ="Bearer"
    )
    assert client.validate(token).audience == ("app", "account")

    with pytest.raises(TokenValidationError) as refused:
        client.validate_id_token(token)

    assert type(refused.value) is TokenValidationError
    assert str(refused.value) == _NOT_ID_TOKEN


@pytest.mark.parametrize(
    "extra",
    [
        pytest.param({"typ": _NO_TYP}, id="absent"),
        pytest.param({"typ": "bearer"}, id="lowercase bearer"),
        pytest.param({"typ": "id"}, id="lowercase id"),
        pytest.param({"typ": "ID "}, id="trailing space"),
        pytest.param({"typ": ""}, id="empty"),
        pytest.param({"typ": 1}, id="number"),
        pytest.param({"typ": None}, id="null"),
        pytest.param({"typ": ["ID"]}, id="array"),
        pytest.param({"typ": {"typ": "ID"}}, id="object"),
        pytest.param({"typ": "Refresh"}, id="Refresh"),
        pytest.param({"typ": "Serialized-ID"}, id="Serialized-ID"),
        pytest.param({"typ": "CANARY-TYP-0f3a"}, id="token-chosen string"),
    ],
)
def test_validate_id_token_refuses_any_typ_but_id(jwks, extra):
    """종류는 허용 목록이다 — 문구는 상수이고 토큰이 고른 typ 를 싣지 않는다. 클레임 실패라 JWKS 를
    다시 가져오지 않는다."""
    client, key, endpoints = _validate_client(_config(), jwks)
    token = _signed_token(key, issuer=endpoints.issuer, audience="app", azp="app", **extra)

    with pytest.raises(TokenValidationError) as refused:
        client.validate_id_token(token)

    assert type(refused.value) is TokenValidationError
    assert str(refused.value) == _NOT_ID_TOKEN
    assert jwks.call_count == 1


def test_validate_id_token_refuses_a_back_channel_logout_token(jwks):
    """백채널 로그아웃 토큰 모양 — typ `Logout` · aud = client_id · azp 없음 · exp 있음."""
    client, key, endpoints = _validate_client(_config(), jwks)
    events = {"http://schemas.openid.net/event/backchannel-logout": {}}
    token = _signed_token(
        key, issuer=endpoints.issuer, audience="app", typ="Logout", sid="s-1", events=events
    )

    with pytest.raises(TokenValidationError) as refused:
        client.validate_id_token(token)

    assert str(refused.value) == _NOT_ID_TOKEN


def test_validate_id_token_holds_aud_to_the_client_id_under_an_override(jwks):
    """aud 가 `expected_audience` 재정의 값뿐인 id_token 은 거부다 — 기대 aud 는 client_id 다. 대조:
    같은 재정의 아래 aud 가 client_id 인 id_token 은 받는다."""
    client, key, endpoints = _validate_client(_config(expected_audience=_API), jwks)

    with pytest.raises(TokenValidationError) as refused:
        client.validate_id_token(
            _signed_token(key, issuer=endpoints.issuer, audience=_API, typ="ID")
        )
    assert str(refused.value) == "Audience not contained"

    accepted = client.validate_id_token(
        _signed_token(key, issuer=endpoints.issuer, audience="app", typ="ID")
    )
    assert accepted.audience == ("app",)


@pytest.mark.parametrize(
    ("changes", "reason"),
    [
        ({"aud": ["app", "evil"]}, _AZP_MISSING),
        ({"azp": "evil"}, _AZP_MISMATCH),
        ({"iss": "https://evil.example.com/realms/r"}, "Issuer mismatch"),
        ({"exp": -60}, "Token expired"),  # 스큐(30초) 밖
    ],
)
def test_validate_id_token_keeps_the_exchange_checks(jwks, changes, reason):
    """azp · iss · exp 도 교환의 검사 그대로다."""
    client, key, endpoints = _validate_client(_config(), jwks)
    timed = {k: int(time.time()) + v for k, v in changes.items() if k == "exp"}
    claims = _id_claims(endpoints, **{**changes, **timed, "typ": "ID"})

    with pytest.raises(TokenValidationError) as refused:
        client.validate_id_token(jjwt.encode({"alg": "RS256", "kid": key.kid}, claims, key))

    assert str(refused.value) == reason


def test_validate_id_token_shares_one_jwks_store_with_validate_and_the_exchange(jwks):
    """키 저장소는 하나다 — 콜드 캐시를 채운 한 번 뒤로 `validate()` · 교환 · `validate_id_token`
    이 JWKS 를 더 가져오지 않는다. 대조군: 두 번째 저장소(다른 `AuthClient`)는 실제로 가져온다."""
    client, openid, key, endpoints = _exchange_setup(jwks)
    id_token = _signed_token(key, issuer=endpoints.issuer, audience="app", nonce="n", typ="ID")

    client.validate_id_token(id_token)
    assert jwks.call_count == 1
    client.validate(_signed_token(key, issuer=endpoints.issuer, audience="app"))
    _answer(openid, id_token)
    client.exchange_code("code", "https://app/cb", "verifier", nonce="n")
    client.validate_id_token(id_token)
    assert jwks.call_count == 1

    second_store = _client(MagicMock(spec=KeycloakOpenID), config=_config())
    second_store.validate_id_token(id_token)
    assert jwks.call_count == 2


@pytest.mark.parametrize(
    "extra",
    [
        pytest.param({"typ": _NO_TYP}, id="absent"),
        pytest.param({"typ": "Bearer"}, id="Bearer"),
        pytest.param({"typ": "bearer"}, id="lowercase bearer"),
        pytest.param({"typ": 1}, id="number"),
        pytest.param({"typ": "Logout"}, id="Logout"),
    ],
)
def test_exchange_code_refuses_an_id_token_that_is_not_typed_id(jwks, extra):
    """교환과 공개 메서드는 한 길이다 — 종류 규칙이 교환에도 걸리고, 대응은 지금처럼 `invalid
    id_token`(원인이 종류를 말한다)이다. 같은 토큰을 공개 메서드도 같은 문구로 거부한다."""
    client, openid, key, endpoints = _exchange_setup(jwks)
    id_token = _signed_token(
        key, issuer=endpoints.issuer, audience="app", nonce="n", azp="app", **extra
    )
    _answer(openid, id_token)

    with pytest.raises(KeycloakAuthError) as refused:
        client.exchange_code("code", "https://app/cb", "verifier", nonce="n")

    assert str(refused.value) == "authorization code exchange failed: invalid id_token"
    assert type(refused.value.__cause__) is TokenValidationError
    assert str(refused.value.__cause__) == _NOT_ID_TOKEN
    with pytest.raises(TokenValidationError, match="not an id_token"):
        client.validate_id_token(id_token)


def test_refresh_maps_response_and_delegates():
    openid = MagicMock(spec=KeycloakOpenID)
    openid.refresh_token.return_value = {
        "access_token": "acc3",
        "refresh_token": "ref3",
        "token_type": "Bearer",
        "scope": "openid",
        "expires_in": 120,
    }
    client = _client(openid)

    result = client.refresh("old-refresh")

    openid.refresh_token.assert_called_once_with("old-refresh")
    assert isinstance(result, TokenSet)
    assert result.access_token == "acc3"
    assert result.refresh_token == "ref3"


def test_refresh_wraps_transport_error():
    openid = MagicMock(spec=KeycloakOpenID)
    openid.refresh_token.side_effect = KeycloakGetError(error_message="conn reset")
    client = _client(openid)

    with pytest.raises(KeycloakTransportError):
        client.refresh("old-refresh")


def test_logout_delegates_and_returns_none():
    openid = MagicMock(spec=KeycloakOpenID)
    openid.logout.return_value = {}
    client = _client(openid)

    result = client.logout("some-refresh")

    openid.logout.assert_called_once_with("some-refresh")
    assert result is None


def test_logout_wraps_auth_error():
    openid = MagicMock(spec=KeycloakOpenID)
    openid.logout.side_effect = KeycloakAuthenticationError(
        error_message="already invalidated",
        response_code=400,
    )
    client = _client(openid)

    with pytest.raises(KeycloakAuthError):
        client.logout("some-refresh")


def test_introspect_maps_active_token():
    openid = MagicMock(spec=KeycloakOpenID)
    openid.introspect.return_value = {
        "active": True,
        "username": "alice",
        "client_id": "app",
    }
    client = _client(openid)

    result = client.introspect("some-token")

    openid.introspect.assert_called_once_with("some-token")
    assert result == IntrospectionResult(active=True, username="alice", client_id="app")


def test_introspect_maps_inactive_token_with_missing_fields():
    """비활성 토큰은 RFC 7662상 `active` 외 필드가 생략될 수 있다."""
    openid = MagicMock(spec=KeycloakOpenID)
    openid.introspect.return_value = {"active": False}
    client = _client(openid)

    result = client.introspect("expired-token")

    assert result == IntrospectionResult(active=False, username=None, client_id=None)


#: python-keycloak 이 성공으로 받은 응답(2xx)이 OAuth `error` 를 실었다 — 등록부
#: auth-2xx-error-code-divergent. B2 는 쓸 수 있어 보이는 토큰 · `active: true` 까지 싣는다.
_SUCCESS_STATUS_OAUTH_ERROR: dict[str, tuple[dict[str, object], dict[str, object]]] = {
    "B1": ({"error": "invalid_grant", "error_description": "d"}, {"error": "invalid_token"}),
    "B2": (
        {
            "error": "invalid_grant",
            "access_token": "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJlLXZhbHVl",
            "token_type": "Bearer",
            "expires_in": 300,
        },
        {"error": "invalid_token", "active": True},
    ),
}
_LANE_CALLS = {
    "client_credentials_token": lambda c: c.client_credentials_token(),
    "refresh": lambda c: c.refresh("old-refresh"),
    "exchange_code": lambda c: c.exchange_code("auth-code", "https://app/cb", "verifier-xyz"),
    "introspect": lambda c: c.introspect("some-token"),
}


@pytest.mark.parametrize("body", list(_SUCCESS_STATUS_OAUTH_ERROR))
@pytest.mark.parametrize("lane", list(_LANE_CALLS))
def test_success_status_oauth_error_fails_like_an_error_status(lane, body):
    """4xx 가 그 `error` 를 실었을 때와 같은 `KeycloakAuthError` · 같은 코드이고, 본문의 나머지는
    쓰지 않는다. 목은 HTTP 상태를 남기지 않는다(상태는 세션이 적는다) — 메시지는 상태 없이 코드만
    싣는다. 상태를 싣는 실제 왕복은 test_token_response_class.py 다."""
    token, introspection = _SUCCESS_STATUS_OAUTH_ERROR[body]
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.return_value = token
    openid.refresh_token.return_value = token
    openid.introspect.return_value = introspection
    client = _client(openid)

    with pytest.raises(KeycloakAuthError) as excinfo:
        _LANE_CALLS[lane](client)

    code = "invalid_token" if lane == "introspect" else "invalid_grant"
    assert excinfo.value.error == code
    assert str(excinfo.value) == f"Keycloak request failed ({code})"


# --- 3.5: validate() — JWKS 로드(+캐시) 후 JwtValidator에 위임 -------------------


def _signed_token(
    key: RSAKey, issuer: str, audience: str | list[str], **extra_claims: object
) -> str:
    """realm 키로 서명한다. typ 를 주지 않으면 Keycloak 의 액세스 토큰처럼 `Bearer` 다(access 검증은
    Bearer · DPoP 만 받는다) — id_token 은 `typ="ID"` 를 준다. `typ=_NO_TYP` 은 그 클레임을 뺀다."""
    claims: dict[str, object] = {
        "iss": issuer,
        "aud": audience,
        "sub": "user-1",
        "exp": int(time.time()) + 60,
        "typ": "Bearer",
    }
    claims.update(extra_claims)
    if claims.get("typ") is _NO_TYP:
        del claims["typ"]
    return jjwt.encode({"alg": "RS256", "kid": key.kid}, claims, key)


def test_validate_loads_jwks_and_delegates_to_jwt_validator(jwks):
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    client = _client(openid, config=config)
    token = _signed_token(key, issuer=endpoints.issuer, audience=config.client_id)

    result = client.validate(token)

    jwks.assert_called_once()
    assert isinstance(result, ValidatedToken)
    assert result.issuer == endpoints.issuer
    assert result.subject == "user-1"
    assert config.client_id in result.audience


def test_validate_caches_jwks_across_calls(jwks):
    """JWKS는 인스턴스에 캐시돼야 한다 — 두 번째 validate()는 JWKS fetch를 재호출하지 않는다."""
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    client = _client(openid, config=config)
    token = _signed_token(key, issuer=endpoints.issuer, audience=config.client_id)

    client.validate(token)
    client.validate(token)

    assert jwks.call_count == 1


def test_validate_rejects_token_with_wrong_audience(jwks):
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    client = _client(openid, config=config)
    token = _signed_token(key, issuer=endpoints.issuer, audience="someone-else")

    with pytest.raises(TokenValidationError):
        client.validate(token)


def _validate_client(config: KeycloakConfig, jwks) -> tuple[AuthClient, RSAKey, OidcEndpoints]:
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    return _client(openid, config=config), key, OidcEndpoints.for_realm(config)


def test_validate_defaults_expected_audience_to_client_id(jwks):
    """`expected_audience` 미지정 시 기대 audience는 client_id다(기존 동작 유지)."""
    client, key, endpoints = _validate_client(_config(), jwks)
    client_id_token = _signed_token(key, issuer=endpoints.issuer, audience="app")
    api_token = _signed_token(key, issuer=endpoints.issuer, audience="some-api")

    result = client.validate(client_id_token)

    assert "app" in result.audience
    with pytest.raises(TokenValidationError):
        client.validate(api_token)


def test_validate_uses_configured_expected_audience(jwks):
    """`expected_audience`를 설정하면 client_id가 아니라 그 값을 토큰 `aud`에서 찾는다 —
    기본 realm은 client-credentials 토큰 aud에 client_id를 넣지 않으므로 필요한 탈출구다."""
    client, key, endpoints = _validate_client(_config(expected_audience="some-api"), jwks)
    api_token = _signed_token(key, issuer=endpoints.issuer, audience="some-api")
    client_id_token = _signed_token(key, issuer=endpoints.issuer, audience="app")

    result = client.validate(api_token)

    assert "some-api" in result.audience
    with pytest.raises(TokenValidationError):
        client.validate(client_id_token)


def test_validate_expected_audience_empty_means_unset(jwks):
    """정확히 "" 인 `expected_audience` 는 미지정과 같다 — 기대 aud 는 client_id(아홉 언어 계약)."""
    client, key, endpoints = _validate_client(_config(expected_audience=""), jwks)
    client_id_token = _signed_token(key, issuer=endpoints.issuer, audience="app")
    api_token = _signed_token(key, issuer=endpoints.issuer, audience="some-api")

    result = client.validate(client_id_token)

    assert "app" in result.audience
    with pytest.raises(TokenValidationError):
        client.validate(api_token)


def _es256_setup(config: KeycloakConfig, jwks):
    key = ECKey.generate_key("P-256", {"kid": "k1", "use": "sig"})
    endpoints = OidcEndpoints.for_realm(config)
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    client = _client(openid, config=config)
    token = jjwt.encode(
        {"alg": "ES256", "kid": key.kid},
        {
            "iss": endpoints.issuer,
            "aud": config.client_id,
            "sub": "user-1",
            "exp": int(time.time()) + 60,
            "typ": "Bearer",  # Keycloak 의 액세스 토큰 모양 — access 검증은 Bearer · DPoP 만 받는다
        },
        key,
    )
    return client, token


def test_validate_accepts_token_signed_with_configured_algorithm(jwks):
    """signature_algorithms를 ES256으로 설정한 realm의 ES256 토큰이 통과해야 한다
    (기존 RS256 하드코딩은 ES256/PS256 realm의 정상 토큰을 전부 거부했다)."""
    client, token = _es256_setup(_config(signature_algorithms=("ES256",)), jwks)

    result = client.validate(token)

    assert result.subject == "user-1"


def test_validate_rejects_algorithm_not_in_configured_set(jwks):
    """기본(RS256만) 설정에서는 ES256 토큰이 알고리즘 핀에 의해 거부돼야 한다."""
    client, token = _es256_setup(_config(), jwks)

    with pytest.raises(TokenValidationError):
        client.validate(token)


def test_validate_wraps_certs_transport_error(jwks):
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.side_effect = KeycloakTransportError("conn reset")
    client = _client(openid)

    with pytest.raises(KeycloakTransportError):
        client.validate("irrelevant-token")


# --- 받는 토큰의 길이 상한 — 콜드 캐시에서도 JWKS 를 가져오기 전에 거부한다 ------------
# 검증기 자체의 T1-T3 은 `test_jwt.py` 다. 여기서는 파사드의 자리(`_load_jwks()` 보다 앞)를
# 잰다 — 검증기 안의 같은 검사도 `exceeds` 를 말하므로, 자리를 가르는 것은 JWKS 요청 수다.


def test_validate_rejects_a_token_over_the_cap_without_a_jwks_request(jwks):
    """T1 — 콜드 캐시의 파사드. 상한 밖 쓰레기 하나가 JWKS 요청을 내지 않는다."""
    client = _client(MagicMock(spec=KeycloakOpenID))

    with pytest.raises(TokenValidationError, match="exceeds 256000 bytes"):
        client.validate("a" * (JWT_MAX_BYTES - 1) + "..")

    jwks.assert_not_called()
    assert client._jwks_keys.fresh() is None


def test_validate_lets_a_token_at_the_cap_through_to_the_jwks_load_and_decoder(jwks):
    """T2 — 상한 길이의 쓰레기는 파사드 문을 지나 JWKS 적재와 디코더에 닿는다(`>=` 가 아니다)."""
    client = _client(MagicMock(spec=KeycloakOpenID))

    with pytest.raises(TokenValidationError) as refused:
        client.validate("a" * (JWT_MAX_BYTES - 2) + "..")

    assert "exceeds" not in str(refused.value)
    assert jwks.call_count == 1


def test_exchange_code_rejects_an_id_token_over_the_cap_without_a_jwks_request(jwks):
    """T1 — 코드 교환의 상한 밖 id_token 은 nonce 대조에 닿기 전에 토큰 응답의 거부다(E1 —
    `test_repeated_member_name.py` 의 id_token_cap). 예전에는 검증기의 상한이 원인인
    `invalid id_token` 이었다. JWKS 요청 0 은 그대로다."""
    client, _ = _exchange_client_with_id_token("a" * (JWT_MAX_BYTES - 1) + "..", jwks)

    with pytest.raises(KeycloakAuthError) as refused:
        client.exchange_code("code", "https://app/cb", "verifier", nonce="server-nonce")

    assert str(refused.value) == "token response id_token exceeds 256000 bytes"
    assert refused.value.error is None
    assert refused.value.__cause__ is None
    jwks.assert_not_called()


# --- FIX I.2: JWKS 키 회전 복원력 — 서명 실패 시 JWKS fetch 재조회 + 1회 재시도 -----


def test_validate_refetches_jwks_and_retries_once_on_signature_failure(jwks):
    """키 회전 시나리오: 캐시된 JWKS에는 없는 새 kid로 서명된 토큰이 도착하면, 최초
    검증은 서명 실패(TokenSignatureError)하지만 JWKS fetch를 한 번 재조회한 뒤 재시도해
    성공해야 한다. JWKS fetch는 정확히 두 번 호출돼야 한다(최초 로드 + 재조회 1회)."""
    old_key = RSAKey.generate_key(2048, {"kid": "old-kid", "use": "sig"})
    new_key = RSAKey.generate_key(2048, {"kid": "new-kid", "use": "sig"})
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.side_effect = [
        {"keys": [old_key.as_dict(private=False)]},
        {"keys": [old_key.as_dict(private=False), new_key.as_dict(private=False)]},
    ]
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    client = _client(openid, config=config)
    token = _signed_token(new_key, issuer=endpoints.issuer, audience=config.client_id)

    result = client.validate(token)

    assert isinstance(result, ValidatedToken)
    assert result.subject == "user-1"
    assert jwks.call_count == 2


def test_validate_does_not_refetch_jwks_on_claim_failure(jwks):
    """클레임 실패(예: audience 불일치)는 서명 실패가 아니므로 JWKS 재조회를 트리거
    하면 안 된다 — 그렇지 않으면 무효 토큰 하나마다 JWKS fetch 호출이 발생한다.
    JWKS fetch는 정확히 한 번만 호출돼야 한다(최초 로드뿐, 재조회 없음)."""
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    client = _client(openid, config=config)
    token = _signed_token(key, issuer=endpoints.issuer, audience="someone-else")

    with pytest.raises(TokenValidationError):
        client.validate(token)

    assert jwks.call_count == 1


# --- 보안: JWKS 강제 재조회 DoS 증폭 방지 (감사 후속) ----------------------------


def test_signature_forgery_does_not_refetch_jwks(jwks):
    """서명 위조(kid는 캐시에 있으나 서명 불일치)는 JWKS 재조회를 유발하지 않는다 —
    위조 Bearer 토큰마다 JWKS fetch 왕복이 강제되는 미인증 DoS 증폭을 막는다."""
    cached_key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    forger_key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})  # 동일 kid, 다른 키
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.return_value = {"keys": [cached_key.as_dict(private=False)]}
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    client = _client(openid, config=config)
    token = _signed_token(forger_key, issuer=endpoints.issuer, audience=config.client_id)

    with pytest.raises(TokenValidationError):
        client.validate(token)

    assert jwks.call_count == 1  # 재조회 없음(서명 위조는 TokenKeyError가 아님)


def test_forced_jwks_refetch_is_rate_limited(jwks):
    """kid를 무작위로 바꾼 위조 토큰이 연속 도착해도 강제 재조회는 rate-limit되어
    JWKS fetch 가 상한(최초 로드 1 + 최초 강제 재조회 1 = 2)을 넘지 않는다."""
    cached_key = RSAKey.generate_key(2048, {"kid": "cached", "use": "sig"})
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.return_value = {"keys": [cached_key.as_dict(private=False)]}  # 항상 'cached'만
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    client = _client(openid, config=config)
    tok1 = _signed_token(
        RSAKey.generate_key(2048, {"kid": "x1", "use": "sig"}),
        issuer=endpoints.issuer,
        audience=config.client_id,
    )
    tok2 = _signed_token(
        RSAKey.generate_key(2048, {"kid": "x2", "use": "sig"}),
        issuer=endpoints.issuer,
        audience=config.client_id,
    )

    for tok in (tok1, tok2):
        with pytest.raises(TokenValidationError):
            client.validate(tok)

    # tok1이 1회 강제 재조회, tok2의 강제 재조회는 rate-limit되어 발생하지 않음
    assert jwks.call_count == 2


def test_a_forced_refetch_that_fails_is_a_transport_error_and_still_spends_the_window(jwks):
    """웜 캐시의 강제 재조회가 IdP 장애로 실패하면 전송 실패다(「kid 가 없다」가
    아니다) — 그리고 창은 쓰였다.

    aio 의 `test_a_refetch_that_fails_still_uses_the_window` 와 짝이다. ⚠️ 이 시험이
    없던 동안 실패한 강제 재조회를 `TokenKeyError` 로 보고하는 변이에 동기 단위
    스위트가 전부 초록이었다(probes-that-discard-the-result).
    """
    cached_key = RSAKey.generate_key(2048, {"kid": "cached", "use": "sig"})
    jwks.side_effect = [
        {"keys": [cached_key.as_dict(private=False)]},  # 콜드 적재
        KeycloakTransportError("JWKS endpoint returned HTTP 503"),  # x1 의 강제 재조회
    ]
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    client = _client(MagicMock(spec=KeycloakOpenID), config=config)

    def unresolved(kid: str) -> str:
        key = RSAKey.generate_key(2048, {"kid": kid, "use": "sig"})
        return _signed_token(key, issuer=endpoints.issuer, audience=config.client_id)

    with pytest.raises(KeycloakTransportError, match="503"):
        client.validate(unresolved("x1"))
    with pytest.raises(TokenKeyError):  # 창 안 — IdP 없이 거부한다
        client.validate(unresolved("x2"))
    assert jwks.call_count == 2


def test_close_closes_underlying_requests_session():
    """close()는 python-keycloak 내부 requests 세션을 닫아 커넥션 풀 누수를 막는다."""
    openid = MagicMock()
    session = MagicMock()
    openid.connection._s = session
    client = _client(openid)

    client.close()

    session.close.assert_called_once_with()


def test_malformed_jwks_yields_sdk_error_not_a_raw_library_exception(jwks):
    """기형 JWKS(base64url 아닌 modulus)는 SDK 오류로 나와야 한다 — 동형 최소집합 5번.

    ⚠️ 이 프로브가 없을 때 `KeySet.import_key_set`이 `binascii.Error`(stdlib 예외)를 그대로
    던졌다. joserfc 타입도 아니어서 `keycloak_sdk.exceptions`를 잡는 소비자는 **아무것도 잡지
    못한다** — §4(경계에서 SDK 타입으로 변환) 위반이다. PHP 자매 구현에서 같은 클래스가 일반
    리뷰를 뚫고 Critical로 배포된 전례가 있어 아홉 언어에 같은 프로브를 둔다.

    IdP가 기형 JWKS를 주는 것은 가정이 아니다 — 프록시 오구성·부분 배포·중간자 모두 이 모양이 된다.
    """
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    token = _signed_token(key, issuer=endpoints.issuer, audience=config.client_id)

    openid = MagicMock(spec=KeycloakOpenID)
    jwks.return_value = {
        "keys": [
            {
                "kty": "RSA",
                "kid": "k1",
                "use": "sig",
                "alg": "RS256",
                "n": "!!!not-base64!!!",
                "e": "AQAB",
            }
        ]
    }
    client = _client(openid, config=config)

    with pytest.raises(TokenValidationError):
        client.validate(token)


def test_jwks_key_it_cannot_read_is_skipped_not_the_whole_set(jwks, unreadable_jwk):
    """⚠️ 못 읽는 키 하나가 키셋 전체를 버리면 안 된다(RFC 7517 §5 — 이해 못 하는 kty ·
    범위 밖 값의 키는 무시한다). joserfc 의 `import_key_set` 은 1.7.x 에서 그런 키 하나로
    키셋 전체를 거부하고, 1.8.0 도 `InvalidKeyTypeError` 만 건너뛴다 — 곡선이 범위 밖인 키
    (P-192) · 기형/빠진 멤버 하나로 전체가 실패해 같은 키셋의 정상 키로 서명한 토큰까지
    거부됐다(등록부 jwks-unsupported-key-rejects-set). 못 읽는 키를 **앞**에 둔다.
    """
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    token = _signed_token(key, issuer=endpoints.issuer, audience=config.client_id)
    jwks.return_value = {"keys": [unreadable_jwk, key.as_dict(private=False)]}
    client = _client(MagicMock(spec=KeycloakOpenID), config=config)

    assert client.validate(token).subject


def test_jwks_with_only_keys_it_cannot_read_is_refused_and_keeps_the_cached_set(jwks):
    """대조 — 쓸 수 있는 키가 하나도 없는 키셋은 여전히 `TokenValidationError` 이고 신뢰 키
    캐시를 덮지 않는다. 건너뛰기가 「다 건너뛰고 빈 키셋을 설치」로 새면 마지막 검증이 운다."""
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    good = _signed_token(key, issuer=endpoints.issuer, audience=config.client_id)
    unknown = _signed_token(
        RSAKey.generate_key(2048, {"kid": "kZ", "use": "sig"}),
        issuer=endpoints.issuer,
        audience=config.client_id,
    )
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    client = _client(MagicMock(spec=KeycloakOpenID), config=config)
    client.validate(good)

    jwks.return_value = {"keys": list(UNREADABLE_JWKS.values())}
    with pytest.raises(TokenValidationError, match="no usable keys"):
        client.validate(unknown)
    assert jwks.call_count == 2  # 강제 재조회가 정말 일어났다

    assert client.validate(good).subject  # 신뢰 키 캐시가 그대로다


def test_empty_jwks_is_refused_and_keeps_the_cached_set(jwks):
    """200 + `{"keys": []}` 는 `TokenValidationError` 이고 신뢰 키 캐시를 덮지 않는다
    (go #380 의 부류 — 빈 키셋 하나로 좋은 캐시가 덮였다). 보안 기본값 가드의
    빈 키셋 축이 이 이름을 본다."""
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    config = _config()
    endpoints = OidcEndpoints.for_realm(config)
    good = _signed_token(key, issuer=endpoints.issuer, audience=config.client_id)
    unknown = _signed_token(
        RSAKey.generate_key(2048, {"kid": "kZ", "use": "sig"}),
        issuer=endpoints.issuer,
        audience=config.client_id,
    )
    jwks.return_value = {"keys": [key.as_dict(private=False)]}
    client = _client(MagicMock(spec=KeycloakOpenID), config=config)
    client.validate(good)

    jwks.return_value = {"keys": []}
    with pytest.raises(TokenValidationError, match="no keys"):
        client.validate(unknown)
    assert jwks.call_count == 2  # 강제 재조회가 정말 일어났다

    assert client.validate(good).subject  # 신뢰 키 캐시가 그대로다


@pytest.mark.parametrize(("member", "kid"), OCT_SHAPES)
def test_jwks_oct_key_is_never_a_verification_key(jwks, member, kid):
    """⚠️ JWKS 의 대칭(`oct`) 키는 검증 키가 아니다 — JWKS 는 공개 문서라 그 안의 대칭 키는
    비밀이 아니다. HS256 을 허용한 설정에서 그 키로 서명한 위조 토큰이 통과했다(등록부
    jwks-oct-key-usable-with-hs · 아홉 언어 실측은 PR 본문). Keycloak 은 oct 를 내지 않는다.
    같은 키셋의 RSA 토큰은 그대로 통과한다(대조 — oct 를 버리는 것이 키셋 전체를 버리지 않는다)."""
    secret = os.urandom(32)
    rsa = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    config = _config(signature_algorithms=("RS256", "HS256"))
    endpoints = OidcEndpoints.for_realm(config)
    jwks.return_value = {
        "keys": [{"kty": "oct", "k": b64u(secret), **member}, rsa.as_dict(private=False)]
    }
    client = _client(MagicMock(spec=KeycloakOpenID), config=config)

    with pytest.raises(TokenValidationError):
        client.validate(hs_token(secret, endpoints.issuer, config.client_id, kid))
    assert client.validate(
        _signed_token(rsa, issuer=endpoints.issuer, audience=config.client_id)
    ).subject


def test_jwks_with_only_an_oct_key_has_no_usable_keys(jwks):
    """oct 만 있는 키셋은 쓸 수 있는 키가 없는 키셋이다 — 빈 키셋처럼 거부하고 설치하지 않는다."""
    rsa = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    config = _config(signature_algorithms=("RS256", "HS256"))
    endpoints = OidcEndpoints.for_realm(config)
    jwks.return_value = {"keys": [{"kty": "oct", "kid": "k1", "k": b64u(os.urandom(32))}]}
    client = _client(MagicMock(spec=KeycloakOpenID), config=config)

    with pytest.raises(TokenValidationError, match="no usable keys"):
        client.validate(_signed_token(rsa, issuer=endpoints.issuer, audience=config.client_id))


@pytest.mark.parametrize("encoding", ["pem", "der", "n"])
def test_rsa_public_key_bytes_as_hmac_secret_are_rejected_even_with_hs_allowed(jwks, encoding):
    """고정 — HS 를 허용해도 RSA 공개키 바이트를 HMAC 비밀로 쓴 고전 RS→HS 혼동은 거부된다.
    지금은 JWKS 를 부르기 전의 HS 거부가 먼저 받는다(아래
    `test_hs_is_refused_before_the_jwks_is_fetched_even_when_allowed`) — 그 뒤의 joserfc 키 종류 ·
    alg 결합은 이 경로에서 닿지 않는 겹친 방어다."""
    rsa = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    public = rsa.as_dict(private=False)
    secret = {
        "pem": rsa.as_pem(private=False),
        "der": rsa.as_der(private=False),
        "n": base64.urlsafe_b64decode(str(public["n"]) + "=="),
    }[encoding]
    config = _config(signature_algorithms=("RS256", "HS256"))
    endpoints = OidcEndpoints.for_realm(config)
    jwks.return_value = {"keys": [public]}
    client = _client(MagicMock(spec=KeycloakOpenID), config=config)

    with pytest.raises(TokenValidationError):
        client.validate(hs_token(secret, endpoints.issuer, config.client_id, "k1"))


@pytest.mark.parametrize("alg", ["HS256", "HS384", "HS512"])
def test_hs_is_refused_before_the_jwks_is_fetched_even_when_allowed(jwks, alg):
    """⚠️ HS(대칭) 서명은 설정이 허용해도 JWKS 를 부르기 전에 거부한다(등록부
    hs-refusal-rests-on-libraries) — `validate` 와 코드 교환의 id_token 둘 다. kid 는
    JWKS 의 RSA 키를 가리킨다. 검증 키는 JWKS(공개 문서)에서만 오므로 HMAC 비밀이 될 수
    있는 것은 공개된 값뿐이다."""
    rsa = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    config = _config(signature_algorithms=("RS256", "HS256", "HS384", "HS512"))
    endpoints = OidcEndpoints.for_realm(config)
    jwks.return_value = {"keys": [rsa.as_dict(private=False)]}
    forged = hs_token(os.urandom(64), endpoints.issuer, config.client_id, "k1", alg=alg)
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.return_value = {
        "access_token": "acc",
        "id_token": forged,
        "token_type": "Bearer",
        "expires_in": 60,
    }
    client = _client(openid, config=config)

    with pytest.raises(TokenSignatureError) as refused:
        client.validate(forged)
    with pytest.raises(KeycloakAuthError) as exchanged:
        client.exchange_code("code", "https://app/cb", "verifier", nonce="n")

    want = f"algorithm not allowed: {alg} (a JWKS holds public keys only)"
    cause = exchanged.value.__cause__
    assert (str(refused.value), refused.value.__cause__, jwks.call_count) == (want, None, 0)
    assert str(exchanged.value) == "authorization code exchange failed: invalid id_token"
    assert (type(cause), str(cause)) == (TokenSignatureError, want)
    # 대조 — 같은 클라이언트가 그 RSA 키로 서명한 RS256 토큰은 통과시키고, 그때 JWKS 를 부른다.
    good = _signed_token(rsa, issuer=endpoints.issuer, audience=config.client_id)
    assert client.validate(good).subject == "user-1"
    assert jwks.call_count == 1


def test_an_hs_token_over_the_cap_is_refused_by_the_cap_before_the_hs_refusal(jwks):
    """길이 상한이 HS 거부보다 먼저다 — HS256 을 허용한 설정에서 상한을 넘은 HS256 토큰은 HS 의
    문구가 아니라 상한의 문구(평범한 `TokenValidationError`)로, JWKS 를 부르기 전에 거부된다.
    머리는 읽을 수 있어 HS 거부가 상한보다 앞이면 그 문구가 나온다. `validate` 와 코드 교환의
    id_token 둘 다."""
    config = _config(signature_algorithms=("RS256", "HS256"))
    endpoints = OidcEndpoints.for_realm(config)
    pad = "x" * (JWT_MAX_BYTES * 3 // 4)
    over = hs_token(os.urandom(64), endpoints.issuer, config.client_id, "k1", pad=pad)
    assert len(over) > JWT_MAX_BYTES
    openid = MagicMock(spec=KeycloakOpenID)
    openid.token.return_value = {
        "access_token": "acc",
        "id_token": over,
        "token_type": "Bearer",
        "expires_in": 60,
    }
    client = _client(openid, config=config)

    with pytest.raises(TokenValidationError) as refused:
        client.validate(over)
    with pytest.raises(KeycloakAuthError) as exchanged:
        client.exchange_code("code", "https://app/cb", "verifier", nonce="n")

    want = f"token exceeds {JWT_MAX_BYTES} bytes"
    cause = exchanged.value.__cause__
    assert (type(refused.value), str(refused.value), jwks.call_count) == (
        TokenValidationError,
        want,
        0,
    )
    # 교환의 id_token 은 그보다도 앞, 토큰 응답의 상한(E1)이 거부한다 — 예전에는 원인이 `want` 였다
    refused_response = f"token response id_token exceeds {JWT_MAX_BYTES} bytes"
    assert (str(exchanged.value), cause) == (refused_response, None)


def test_a_lowercase_hs_alg_the_pin_names_is_left_to_joserfc(jwks):
    """대소문자는 joserfc 의 핀처럼 정확히 견준다 — 설정 핀 ("RS256", "hs256") 에서 머리 alg
    `hs256` 은 「HS」 접두가 아니므로 HS 거부가 아니라 지금의 길이다: JWKS 를 적재하고, joserfc 가
    그 이름을 모른다고 거부한다(`UnsupportedAlgorithmError` → 고정 문구, 원인 없음)."""
    rsa = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    config = _config(signature_algorithms=("RS256", "hs256"))
    endpoints = OidcEndpoints.for_realm(config)
    jwks.return_value = {"keys": [rsa.as_dict(private=False)]}
    forged = hs_token(os.urandom(64), endpoints.issuer, config.client_id, "k1", alg="hs256")
    client = _client(MagicMock(spec=KeycloakOpenID), config=config)

    with pytest.raises(TokenSignatureError) as refused:
        client.validate(forged)

    # 「algorithm not allowed」(HS 거부와 다른, alg 를 싣지 않는 문구)는 joserfc 의 핀 거부
    # (`UnsupportedAlgorithmError`)에서만 나온다 — 원인은 달지 않는다(그 메시지가 alg 를 인용한다).
    assert (str(refused.value), refused.value.__cause__, jwks.call_count) == (
        "algorithm not allowed",
        None,
        1,
    )


# ⚠️ 여기부터가 콜드 캐시 + IdP 장애 축이다. 위 `test_forced_jwks_refetch_is_rate_limited`
# 의 30초 게이트는 *캐시가 찬 뒤*에만 걸린다 — 캐시가 비어 있고 fetch 가 계속 실패하면
# 그 게이트에 닿지도 못한다. 실측(2026-09-04): 20회 검증 → JWKS fetch 20회, 7개 언어 동일.
# 상태 기계 자체는 `test_backoff.py` 가 재고, 여기서는 **배선**만 증명한다.
def test_cold_cache_failing_idp_collapses_to_one_certs_call(jwks):
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.side_effect = KeycloakTransportError("idp down")
    client = _client(openid)
    # ⚠️ 멈춘 시계다 — 실제 시계면 스무 번이 첫 창(최소 100 ms) 안에
    # 끝나야 해 느린 러너에서 거짓 실패한다(wall-clock-ordering-in-tests).
    # jitter 는 기본값이다 — 0 으로 무너지면 창이 0 이라 여기서 잡힌다.
    # 창이 끝나는 쪽은 아래 시험이 잰다.
    client._jwks_backoff = JwksFailureBackoff(clock=_FakeClock())

    for _ in range(20):
        with pytest.raises((KeycloakTransportError, KeycloakAuthError)):
            client._load_jwks()

    assert jwks.call_count == 1, (
        "cold cache + failing IdP: 20 loads must collapse to one outbound request"
    )


# ⚠️ **이 테스트를 지우지 말 것 — 위 단언은 「한 번 실패하면 영원히 차단」으로도 통과한다.**
def test_backoff_window_expires_and_the_next_load_reaches_the_idp(jwks):
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.side_effect = KeycloakTransportError("idp down")
    client = _client(openid)
    clock = _FakeClock()
    client._jwks_backoff = JwksFailureBackoff(clock=clock, jitter=lambda: 1.0)

    with pytest.raises((KeycloakTransportError, KeycloakAuthError)):
        client._load_jwks()
    assert jwks.call_count == 1

    # 창 안 — 네트워크로 나가지 않고 즉시 실패한다(sleep 하지 않는다).
    with pytest.raises(KeycloakTransportError, match="backing off"):
        client._load_jwks()
    assert jwks.call_count == 1

    # 창을 넘기면(상한 5초보다 크게 민다) 다시 나간다.
    clock.advance(10.0)
    with pytest.raises((KeycloakTransportError, KeycloakAuthError)):
        client._load_jwks()
    assert jwks.call_count == 2


def test_recovered_idp_resets_the_backoff(jwks):
    """대조군 — 복구 후 성공이 카운터를 되돌린다(배선 확인)."""
    key = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
    openid = MagicMock(spec=KeycloakOpenID)
    jwks.side_effect = [
        KeycloakTransportError("idp down"),
        {"keys": [key.as_dict(private=False)]},
    ]
    client = _client(openid)
    clock = _FakeClock()
    client._jwks_backoff = JwksFailureBackoff(clock=clock, jitter=lambda: 1.0)

    with pytest.raises((KeycloakTransportError, KeycloakAuthError)):
        client._load_jwks()
    clock.advance(10.0)
    client._load_jwks()

    assert client._jwks_backoff.failures == 0
    assert client._jwks_backoff.remaining() == 0.0
