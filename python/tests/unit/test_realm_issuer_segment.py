"""realm 이름 → issuer · OIDC 엔드포인트 조각 (묶음 z1).

Keycloak 26.6 의 issuer 는 `{server}/realms/` + realm 의 UTF-8 바이트를 `A-Z a-z 0-9 - . _ ~ '` 만
남기고 대문자 `%XX` 로 쓴 조각이다(실측). 전에는 날것 realm 으로 issuer 를 만들어 그런 realm 의
토큰을 전부 issuer 불일치로 거부했고, 토큰 요청은 python-keycloak 이 `realm_name` 을 그대로 넣어
sync 는 requests 의 `requote_uri` 가 `%2e%2e` 를 `..` 로 풀어 `/realms/../protocol/…` 로 보냈다.

wire 칸은 날 요청 대상(디코딩 · 정규화 없음)을 경로별로 적는 가짜 IdP 로 sync · aio 둘 다 잰다.
"""

from __future__ import annotations

import contextlib
import json
import threading
import time
from collections.abc import AsyncIterator, Callable, Iterator
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import pytest
from joserfc import jwt as jjwt
from joserfc.jwk import RSAKey

from keycloak_sdk import KeycloakClient, KeycloakConfig
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.exceptions import KeycloakConfigError, TokenValidationError
from keycloak_sdk.oidc import OidcEndpoints

SERVER = "https://kc.example"
LANES = ("sync", "aio")

#: realm → `{server}/realms/` 뒤의 조각(봉인 표).
#: é · 😀 · TAB 은 이스케이프를 거치지 않게 코드 포인트로 만든다.
TABLE: dict[str, str] = {
    "x.y": "x.y",
    "my realm": "my%20realm",
    "r~" + chr(0xE9): "r~%C3%A9",
    "s'": "s'",
    "%2e%2e": "%252e%252e",
    "a/b": "a%2Fb",
    "e" + chr(0x1F600): "e%F0%9F%98%80",
    "t" + chr(0x09) + "x": "t%09x",
}


@pytest.mark.parametrize(("realm", "segment"), TABLE.items(), ids=list(TABLE.values()))
def test_realm_issuer_segment_every_oidc_url_derives_from_the_encoded_issuer(
    realm: str, segment: str
) -> None:
    ep = OidcEndpoints.for_realm(KeycloakConfig(server_url=SERVER, realm=realm, client_id="app"))
    issuer = f"{SERVER}/realms/{segment}"
    oc = issuer + "/protocol/openid-connect"
    assert (
        ep.issuer,
        ep.token,
        ep.jwks,
        ep.authorization,
        ep.introspection,
        ep.end_session,
    ) == (
        issuer,
        oc + "/token",
        oc + "/certs",
        oc + "/auth",
        oc + "/token/introspect",
        oc + "/logout",
    )


def test_realm_issuer_segment_keeps_trailing_slash_handling() -> None:
    cfg = KeycloakConfig(server_url=SERVER + "/", realm="my realm", client_id="app")
    assert OidcEndpoints.for_realm(cfg).issuer == f"{SERVER}/realms/my%20realm"


def test_realm_issuer_segment_unencodable_realm_is_a_config_error() -> None:
    cfg = KeycloakConfig(server_url=SERVER, realm="r" + chr(0xD800), client_id="app")
    with pytest.raises(KeycloakConfigError) as info:
        OidcEndpoints.for_realm(cfg)
    assert str(info.value) == "realm has no valid UTF-8 encoding"
    assert info.value.__cause__ is None
    assert info.value.__context__ is None


# --- wire --------------------------------------------------------------------------------------

_OC = "/protocol/openid-connect"
_KEY = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
_GRANT = {"access_token": "at", "token_type": "Bearer", "expires_in": 300}


@dataclass
class _Idp:
    """경로 끝으로 답을 가르고 (동사, 날 요청 대상)을 적는다 — token · introspect 는 200 JSON,
    logout 은 204, certs 는 JWKS, 그 밖은 404."""

    url: str = ""
    sent: list[tuple[str, str]] = field(default_factory=list)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def seen(self) -> list[tuple[str, str]]:
        with self.lock:
            return list(self.sent)


def _handler(idp: _Idp) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _serve(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            target = self.path  # 날 요청 대상 — 디코딩 · 정규화하지 않는다
            with idp.lock:
                idp.sent.append((self.command, target))
            path = target.partition("?")[0]
            body: dict[str, Any] | None
            if path.endswith(_OC + "/token"):
                status, body = 200, _GRANT
            elif path.endswith(_OC + "/token/introspect"):
                status, body = 200, {"active": False}
            elif path.endswith(_OC + "/logout"):
                status, body = 204, None
            elif path.endswith(_OC + "/certs"):
                status, body = 200, {"keys": [_KEY.as_dict(private=False)]}
            else:
                status, body = 404, {"error": "not_found"}
            payload = b"" if body is None else json.dumps(body).encode()
            self.send_response(status)
            if body is not None:
                self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        do_GET = _serve
        do_POST = _serve

    return Handler


@contextlib.contextmanager
def _fake_idp() -> Iterator[_Idp]:
    idp = _Idp()
    server = ThreadingHTTPServer(("127.0.0.1", 0), _handler(idp))
    idp.url = f"http://127.0.0.1:{server.server_address[1]}"
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield idp
    finally:
        server.shutdown()
        server.server_close()


@contextlib.asynccontextmanager
async def _client(lane: str, url: str, realm: str) -> AsyncIterator[Any]:
    cfg = KeycloakConfig(server_url=url, realm=realm, client_id="c", client_secret="s")
    if lane == "sync":
        with KeycloakClient.create(cfg) as kc:
            yield kc
    else:
        async with AsyncKeycloakClient.create(cfg) as akc:
            yield akc


async def _call(lane: str, act: Callable[[], Any]) -> Any:
    result = act()
    return await result if lane == "aio" else result


async def _targets(lane: str, realm: str, act: Callable[[Any], Any]) -> list[tuple[str, str]]:
    with _fake_idp() as idp:
        async with _client(lane, idp.url, realm) as kc:
            await _call(lane, lambda: act(kc.auth))
        return idp.seen()


#: 하위 메서드 → (동사, 조각 뒤의 경로, 부르는 법). 한 메서드가 요청을 둘 이상 보내면 전부 본다.
CALLS: dict[str, tuple[str, str, Callable[[Any], Any]]] = {
    "client_credentials_token": ("POST", _OC + "/token", lambda a: a.client_credentials_token()),
    "introspect": ("POST", _OC + "/token/introspect", lambda a: a.introspect("tok")),
    "logout": ("POST", _OC + "/logout", lambda a: a.logout("rt")),
}


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("call", list(CALLS))
@pytest.mark.parametrize(
    ("realm", "segment"), [("my realm", "my%20realm"), ("%2e%2e", "%252e%252e")]
)
async def test_realm_issuer_segment_lower_requests_go_to_the_encoded_realm_path(
    lane: str, call: str, realm: str, segment: str
) -> None:
    verb, suffix, act = CALLS[call]
    sent = await _targets(lane, realm, act)
    assert sent == [(verb, f"/realms/{segment}{suffix}")]


def _token(iss: str) -> str:
    claims = {"typ": "Bearer", "iss": iss, "aud": "c", "exp": int(time.time()) + 300}
    return jjwt.encode({"alg": "RS256", "kid": _KEY.kid}, claims, _KEY)


@pytest.mark.parametrize("lane", LANES)
async def test_realm_issuer_segment_validate_fetches_jwks_at_and_accepts_the_encoded_issuer(
    lane: str,
) -> None:
    with _fake_idp() as idp:
        async with _client(lane, idp.url, "my realm") as kc:
            ok = await _call(lane, lambda: kc.auth.validate(_token(f"{idp.url}/realms/my%20realm")))
            raw = _token(f"{idp.url}/realms/my realm")
            with pytest.raises(TokenValidationError):
                await _call(lane, lambda: kc.auth.validate(raw))
        sent = idp.seen()
    assert ok.issuer == f"{idp.url}/realms/my%20realm"
    assert sent == [("GET", "/realms/my%20realm" + _OC + "/certs")]
