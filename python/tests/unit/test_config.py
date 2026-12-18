import math
from typing import Any

import pytest

from keycloak_sdk import KeycloakClient
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import KeycloakConfigError
from keycloak_sdk.oidc import OidcEndpoints

from .test_realm_issuer_segment import LANES, _call, _fake_idp, _token


def test_defaults():
    c = KeycloakConfig(server_url="https://kc", realm="r", client_id="app")
    assert c.clock_skew == 30.0
    assert c.scopes == ("openid",)
    assert c.jwks_min_refetch_seconds == 30.0
    assert c.expected_audience is None


def test_expected_audience_is_kept_when_set():
    c = KeycloakConfig(
        server_url="https://kc", realm="r", client_id="app", expected_audience="some-api"
    )
    assert c.expected_audience == "some-api"


def test_jwks_min_refetch_custom_and_negative():
    c = KeycloakConfig(
        server_url="https://kc", realm="r", client_id="app", jwks_min_refetch_seconds=120.0
    )
    assert c.jwks_min_refetch_seconds == 120.0
    with pytest.raises(KeycloakConfigError) as exc:
        KeycloakConfig(
            server_url="https://kc", realm="r", client_id="app", jwks_min_refetch_seconds=-1
        )
    assert str(exc.value) == "jwks_min_refetch_seconds must be >= 0"


@pytest.mark.parametrize("value", [0, 0.0, -1.0, math.nan, math.inf, -math.inf])
def test_read_timeout_rejects_non_positive_and_non_finite(value: float) -> None:
    with pytest.raises(KeycloakConfigError) as exc:
        KeycloakConfig(server_url="https://kc", realm="r", client_id="app", read_timeout=value)
    assert str(exc.value) == "read_timeout must be > 0"


@pytest.mark.parametrize("value", [0.001, 30.0])
def test_read_timeout_accepts_positive_boundary(value: float) -> None:
    c = KeycloakConfig(server_url="https://kc", realm="r", client_id="app", read_timeout=value)
    assert c.read_timeout == value


@pytest.mark.parametrize("value", [-1.0, math.nan, math.inf, -math.inf])
def test_clock_skew_rejects_negative_and_non_finite(value: float) -> None:
    with pytest.raises(KeycloakConfigError) as exc:
        KeycloakConfig(server_url="https://kc", realm="r", client_id="app", clock_skew=value)
    assert str(exc.value) == "clock_skew must be >= 0"


@pytest.mark.parametrize("value", [0, 30.0])
def test_clock_skew_accepts_non_negative_boundary(value: float) -> None:
    c = KeycloakConfig(server_url="https://kc", realm="r", client_id="app", clock_skew=value)
    assert c.clock_skew == value


@pytest.mark.parametrize("value", [math.nan, math.inf, -math.inf])
def test_jwks_min_refetch_rejects_non_finite(value: float) -> None:
    with pytest.raises(KeycloakConfigError) as exc:
        KeycloakConfig(
            server_url="https://kc", realm="r", client_id="app", jwks_min_refetch_seconds=value
        )
    assert str(exc.value) == "jwks_min_refetch_seconds must be >= 0"


def test_jwks_min_refetch_accepts_zero():
    c = KeycloakConfig(
        server_url="https://kc", realm="r", client_id="app", jwks_min_refetch_seconds=0
    )
    assert c.jwks_min_refetch_seconds == 0


def test_missing_realm_raises():
    with pytest.raises(KeycloakConfigError):
        KeycloakConfig(server_url="https://kc", realm="", client_id="app")


def test_empty_signature_algorithms_raises():
    with pytest.raises(KeycloakConfigError):
        KeycloakConfig(server_url="https://kc", realm="r", client_id="app", signature_algorithms=())


def test_signature_algorithms_default_is_rs256():
    c = KeycloakConfig(server_url="https://kc", realm="r", client_id="app")
    assert c.signature_algorithms == ("RS256",)


def test_repr_masks_secret():
    c = KeycloakConfig(
        server_url="https://kc", realm="r", client_id="app", client_secret="supersecret"
    )
    assert "supersecret" not in repr(c)


@pytest.mark.parametrize("realm", [".", ".."])
def test_config_realm_dot_segment_rejected(realm):
    with pytest.raises(KeycloakConfigError, match=r'cannot be "\." or "\.\."'):
        KeycloakConfig(server_url="https://kc", realm=realm, client_id="app")


SERVER_URL_USERINFO = (
    "http://user@kc.example.com",
    "http://user:pw@kc.example.com:8080",
    "http://@kc.example.com",
)
SERVER_URL_EMPTY_PORT = ("http://kc.example.com:", "http://[::1]:")
#: 정규형 — Keycloak 26.6 의 iss 는 스킴을 소문자로 · 기본 포트 없이 · 앞 0 없이 쓰고
#: host 대소문자는 지킨다(실측). realm `r` 의 issuer.
SERVER_URL_CANONICAL = {
    "HTTP://kc.example.com": "http://kc.example.com/realms/r",
    "Https://KC.example.com:443/auth/": "https://KC.example.com/auth/realms/r",
    "http://kc.example.com:80": "http://kc.example.com/realms/r",
    "https://kc.example.com:443": "https://kc.example.com/realms/r",
    "http://kc.example.com:443": "http://kc.example.com:443/realms/r",
    "https://kc.example.com:80": "https://kc.example.com:80/realms/r",
    "http://kc.example.com:080": "http://kc.example.com/realms/r",
    "http://kc.example.com:08080": "http://kc.example.com:8080/realms/r",
    "http://KC.Example.COM:8080": "http://KC.Example.COM:8080/realms/r",
    "http://[::1]:80": "http://[::1]/realms/r",
    "http://[::1]:8080/": "http://[::1]:8080/realms/r",
    "HTTP://kc.example.com:80/auth": "http://kc.example.com/auth/realms/r",
    "http://kc.example.com:8080/Auth": "http://kc.example.com:8080/Auth/realms/r",
}
# 아홉 언어 공유 벡터 — 표 하나에 둔다(REFUSE 16 + userinfo 3 + 빈 포트 2 · ACCEPT 7).
SERVER_URL_REFUSE = (
    "kc.example.com",
    "kc.example:8080",
    "http://kc example.com",
    "ftp://kc.example.com",
    "http:foo",
    "/relative",
    "http://",
    "http://[::1",
    "http://127.0.0.1:65536",
    "http://:8080",
    " http://kc.example.com",
    "http://kc.example.com ",
    "http://kc.exa\tmple.com",
    "http://kc.example.com/?x=1",
    "http://kc.example.com#f",
    "http://kc.example.com:0",
    *SERVER_URL_USERINFO,
    *SERVER_URL_EMPTY_PORT,
)
#: 받는 값 → 설정이 내놓는 server_url(정규형 — 스킴만 소문자로, 나머지는 그대로).
SERVER_URL_ACCEPT = {
    "http://keycloak_server:8080": "http://keycloak_server:8080",
    "https://kc.example.com/auth": "https://kc.example.com/auth",
    "http://127.0.0.1:8080": "http://127.0.0.1:8080",
    "HTTP://kc.example.com": "http://kc.example.com",
    "https://kc.example.com////": "https://kc.example.com////",
    "http://127.0.0.1:65535": "http://127.0.0.1:65535",
    "http://[::1]:8080": "http://[::1]:8080",
}
SERVER_URL_ERROR_PREFIX = "server_url must be an absolute http(s) URL: "


def test_config_server_url_vectors():
    for url in SERVER_URL_REFUSE:
        with pytest.raises(KeycloakConfigError) as exc:
            KeycloakConfig(server_url=url, realm="r", client_id="app")
        message = str(exc.value)
        assert message.startswith(SERVER_URL_ERROR_PREFIX), (url, message)
        assert url not in message, url
        # 원인 사슬에도 입력(파서 메시지)이 남지 않는다.
        assert exc.value.__cause__ is None, url
        assert exc.value.__suppress_context__ or exc.value.__context__ is None, url
    for url, exposed in SERVER_URL_ACCEPT.items():
        # 설정은 정규형을 내놓는다(후행 슬래시는 oidc.py 가 조립 때 뗀다).
        assert KeycloakConfig(server_url=url, realm="r", client_id="app").server_url == exposed


@pytest.mark.parametrize("url", SERVER_URL_USERINFO)
def test_config_server_url_canonical_userinfo_refused(url: str) -> None:
    with pytest.raises(KeycloakConfigError) as exc:
        KeycloakConfig(server_url=url, realm="r", client_id="app")
    message = str(exc.value)
    assert message == SERVER_URL_ERROR_PREFIX + "userinfo not allowed"
    # 정해진 사유 낱말 `userinfo` 자체가 `user` 를 품으므로 그것을 뺀 나머지에서 입력 조각을 찾는다.
    rest = message.replace("userinfo", "")
    assert "user" not in rest
    assert "pw" not in rest


@pytest.mark.parametrize("url", SERVER_URL_EMPTY_PORT)
def test_config_server_url_canonical_empty_port_refused_like_port_zero(url: str) -> None:
    with pytest.raises(KeycloakConfigError) as zero:
        KeycloakConfig(server_url="http://kc.example.com:0", realm="r", client_id="app")
    with pytest.raises(KeycloakConfigError) as exc:
        KeycloakConfig(server_url=url, realm="r", client_id="app")
    assert str(exc.value) == str(zero.value) == SERVER_URL_ERROR_PREFIX + "port out of range"


@pytest.mark.parametrize(("url", "issuer"), SERVER_URL_CANONICAL.items())
def test_config_server_url_canonical_issuer(url: str, issuer: str) -> None:
    ep = OidcEndpoints.for_realm(KeycloakConfig(server_url=url, realm="r", client_id="app"))
    assert ep.issuer == issuer
    assert ep.token == issuer + "/protocol/openid-connect/token"
    assert ep.jwks == issuer + "/protocol/openid-connect/certs"


def test_config_server_url_canonical_token_endpoint_and_exposed_value() -> None:
    cfg = KeycloakConfig(server_url="Https://KC.example.com:443/auth/", realm="r", client_id="app")
    ep = OidcEndpoints.for_realm(cfg)
    assert cfg.server_url == "https://KC.example.com/auth/"
    assert ep.issuer == "https://KC.example.com/auth/realms/r"
    assert ep.token == "https://KC.example.com/auth/realms/r/protocol/openid-connect/token"


@pytest.mark.parametrize("lane", LANES)
async def test_config_server_url_canonical_lanes_derive_every_url(lane: str) -> None:
    # sync · aio 둘 다 — auth 하위 클라이언트 · admin 기반 URL · admin 자기 그랜트가 정규형을 쓰고,
    # 대문자 스킴 + 0 채운 포트로 설정한 클라이언트가 Keycloak 이 내는 iss 를 받는다.
    with _fake_idp() as idp:
        port = idp.url.rpartition(":")[2]
        url = "HTTP://127.0.0.1:0" + port
        cfg = KeycloakConfig(server_url=url, realm="r", client_id="c", client_secret="s")
        assert cfg.server_url == idp.url
        kc: Any = KeycloakClient.create(cfg) if lane == "sync" else AsyncKeycloakClient.create(cfg)
        try:
            assert kc.auth._endpoints.token == idp.url + "/realms/r/protocol/openid-connect/token"
            # python-keycloak 은 끝 `/` 하나를 붙여 받는다 — `urljoin` 이 경로 접두를 지키게
            # (`_internal/upstream_url.py` · `test_server_url_path_prefix.py`).
            lower = idp.url + "/"
            assert kc.auth._openid.connection.base_url == lower
            raw = kc.admin.raw
            assert raw.connection.server_url == lower
            assert raw.connection.keycloak_openid.connection.base_url == lower
            ok = await _call(lane, lambda: kc.auth.validate(_token(f"{idp.url}/realms/r")))
        finally:
            closed = kc.close() if lane == "sync" else kc.aclose()
            if lane == "aio":
                await closed
        sent = idp.seen()
    assert ok.issuer == f"{idp.url}/realms/r"
    assert sent == [("GET", "/realms/r/protocol/openid-connect/certs")]


@pytest.mark.parametrize("realm", ["%2e%2e", "a/b", "...", "myrealm", "a b"])
def test_config_realm_dot_segment_lookalikes_accepted(realm):
    assert KeycloakConfig(server_url="https://kc", realm=realm, client_id="app").realm == realm
