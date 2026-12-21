"""`frontend_url` — Keycloak 의 공개 URL(브라우저 · 토큰 `iss`)이 SDK 가 부르는
server_url 과 다를 때.

프록시 뒤 Keycloak 26.6 실측(PM): `--hostname=<공개>` 또는 realm `frontendUrl` 이면 토큰 `iss` 는
공개 URL 이고, 그랜트 · introspection · logout · JWKS 는 내부 URL 에서 그대로 된다. 그래서
issuer 와 인가 URL 만 frontend_url 에서, 나머지 전부는 server_url 에서 나온다.
sync · aio 둘 다 잰다.
"""

from __future__ import annotations

from typing import Any

import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.exceptions import KeycloakConfigError, TokenValidationError
from keycloak_sdk.oidc import OidcEndpoints

from .test_config import SERVER_URL_ACCEPT, SERVER_URL_CANONICAL, SERVER_URL_REFUSE
from .test_realm_issuer_segment import _OC, LANES, _call, _fake_idp, _token

SERVER = "http://kc-internal.example:18480"
FRONTEND = "https://kc-public.example:18481"
REALM = "my realm"
SEGMENT = "my%20realm"
FRONTEND_URL_ERROR_PREFIX = "frontend_url must be an absolute http(s) URL: "


def _cfg(server: str = SERVER, **kw: Any) -> KeycloakConfig:
    return KeycloakConfig(server_url=server, realm=REALM, client_id="c", client_secret="s", **kw)


def _endpoints(ep: OidcEndpoints) -> tuple[str, ...]:
    return (ep.issuer, ep.authorization, ep.token, ep.introspection, ep.end_session, ep.jwks)


# --- a. 미설정 · "" → 오늘과 같다 -------------------------------------------------------------


def test_frontend_url_defaults_to_none() -> None:
    assert _cfg().frontend_url is None


@pytest.mark.parametrize("unset", [None, ""])
def test_frontend_url_unset_or_empty_keeps_every_endpoint(unset: str | None) -> None:
    issuer = f"{SERVER}/realms/{SEGMENT}"
    oc = issuer + _OC
    expected = (
        issuer,
        oc + "/auth",
        oc + "/token",
        oc + "/token/introspect",
        oc + "/logout",
        oc + "/certs",
    )
    assert _endpoints(OidcEndpoints.for_realm(_cfg(frontend_url=unset))) == expected
    assert _endpoints(OidcEndpoints.for_realm(_cfg())) == expected


# --- b. 설정 → issuer · authorization 만 frontend --------------------------------------------


def test_frontend_url_set_moves_only_issuer_and_authorization() -> None:
    ep = OidcEndpoints.for_realm(_cfg(frontend_url=FRONTEND))
    back = f"{SERVER}/realms/{SEGMENT}" + _OC
    assert _endpoints(ep) == (
        f"{FRONTEND}/realms/{SEGMENT}",
        f"{FRONTEND}/realms/{SEGMENT}" + _OC + "/auth",
        back + "/token",
        back + "/token/introspect",
        back + "/logout",
        back + "/certs",
    )


def test_frontend_url_keeps_its_path_prefix_and_strips_trailing_slashes() -> None:
    ep = OidcEndpoints.for_realm(_cfg(frontend_url=FRONTEND + "/auth//"))
    assert ep.issuer == f"{FRONTEND}/auth/realms/{SEGMENT}"
    assert ep.token == f"{SERVER}/realms/{SEGMENT}{_OC}/token"


# --- c. 인가 요청 URL 은 frontend 의 인가 엔드포인트로 시작한다 ------------------------------


@pytest.mark.parametrize("lane", LANES)
async def test_frontend_url_authorization_request_url_starts_at_frontend(lane: str) -> None:
    cfg = _cfg(frontend_url=FRONTEND)
    kc: Any = KeycloakClient.create(cfg) if lane == "sync" else AsyncKeycloakClient.create(cfg)
    try:
        auth_url = kc.auth.authorization_url("https://app.example/cb")
    finally:
        closed = kc.close() if lane == "sync" else kc.aclose()
        if lane == "aio":
            await closed
    assert auth_url.url.startswith(f"{FRONTEND}/realms/{SEGMENT}{_OC}/auth?")


# --- d · e. 검증은 frontend issuer 하나만 받고, 요청은 전부 server_url 로 간다 --------------


@pytest.mark.parametrize("lane", LANES)
async def test_frontend_url_validator_accepts_frontend_issuer_only_and_calls_server(
    lane: str,
) -> None:
    with _fake_idp() as server, _fake_idp() as public:
        # 다른 host 이름(localhost ≠ 127.0.0.1) — 잘못 부르면 그 가짜 IdP 가 적거나 연결이 실패한다.
        frontend = "http://localhost:" + public.url.rpartition(":")[2]
        cfg = _cfg(server=server.url, frontend_url=frontend)
        kc: Any = KeycloakClient.create(cfg) if lane == "sync" else AsyncKeycloakClient.create(cfg)
        try:
            ok = await _call(lane, lambda: kc.auth.validate(_token(f"{frontend}/realms/{SEGMENT}")))
            # 정확히 issuer 하나 — server_url 로 만든 issuer 의 토큰은 거부한다(대체 목록 없음).
            backchannel_token = _token(f"{server.url}/realms/{SEGMENT}")
            with pytest.raises(TokenValidationError):
                await _call(lane, lambda: kc.auth.validate(backchannel_token))
            await _call(lane, lambda: kc.auth.client_credentials_token())
            await _call(lane, lambda: kc.auth.introspect("tok"))
            await _call(lane, lambda: kc.auth.logout("rt"))
        finally:
            closed = kc.close() if lane == "sync" else kc.aclose()
            if lane == "aio":
                await closed
        sent = server.seen()
        seen_public = public.seen()
    assert ok.issuer == f"{frontend}/realms/{SEGMENT}"
    base = f"/realms/{SEGMENT}{_OC}"
    assert sent == [
        ("GET", base + "/certs"),
        ("POST", base + "/token"),
        ("POST", base + "/token/introspect"),
        ("POST", base + "/logout"),
    ]
    assert seen_public == []


@pytest.mark.parametrize("lane", LANES)
async def test_frontend_url_admin_stays_on_server_url(lane: str) -> None:
    cfg = _cfg(frontend_url=FRONTEND)
    kc: Any = KeycloakClient.create(cfg) if lane == "sync" else AsyncKeycloakClient.create(cfg)
    try:
        raw = kc.admin.raw
        assert raw.connection.server_url == SERVER + "/"
        assert raw.connection.keycloak_openid.connection.base_url == SERVER + "/"
        assert kc.auth._openid.connection.base_url == SERVER + "/"
    finally:
        closed = kc.close() if lane == "sync" else kc.aclose()
        if lane == "aio":
            await closed


# --- f. 같은 규칙으로 거부 · 같은 정규형 ----------------------------------------------------


def test_frontend_url_refused_like_server_url_without_echo() -> None:
    for url in (*SERVER_URL_REFUSE, "ftp://x", "https://user@x", "https://x?q"):
        with pytest.raises(KeycloakConfigError) as exc:
            _cfg(frontend_url=url)
        with pytest.raises(KeycloakConfigError) as server_exc:
            _cfg(server=url)
        message = str(exc.value)
        assert message.startswith(FRONTEND_URL_ERROR_PREFIX), (url, message)
        # 사유는 server_url 과 같다 — 필드 이름만 다르다.
        assert message.removeprefix("frontend_url") == str(server_exc.value).removeprefix(
            "server_url"
        )
        assert url not in message, url
        assert exc.value.__cause__ is None, url
        assert exc.value.__suppress_context__ or exc.value.__context__ is None, url


@pytest.mark.parametrize(
    ("url", "reason"),
    [
        ("ftp://x", "scheme must be http or https"),
        ("https://user@x", "userinfo not allowed"),
        ("https://x?q", "query or fragment not allowed"),
    ],
)
def test_frontend_url_pinned_refusal_messages(url: str, reason: str) -> None:
    with pytest.raises(KeycloakConfigError) as exc:
        _cfg(frontend_url=url)
    assert str(exc.value) == FRONTEND_URL_ERROR_PREFIX + reason


def test_frontend_url_canonicalised_like_server_url() -> None:
    for url, exposed in SERVER_URL_ACCEPT.items():
        assert _cfg(frontend_url=url).frontend_url == exposed
    for url, issuer in SERVER_URL_CANONICAL.items():
        cfg = KeycloakConfig(server_url=SERVER, realm="r", client_id="c", frontend_url=url)
        assert OidcEndpoints.for_realm(cfg).issuer == issuer
    cfg = _cfg(frontend_url="HTTPS://Public.Example:443/")
    assert OidcEndpoints.for_realm(cfg).issuer == f"https://Public.Example/realms/{SEGMENT}"


def test_frontend_url_whitespace_only_is_refused_not_unset() -> None:
    with pytest.raises(KeycloakConfigError) as exc:
        _cfg(frontend_url=" ")
    assert str(exc.value) == FRONTEND_URL_ERROR_PREFIX + "contains whitespace or control characters"
