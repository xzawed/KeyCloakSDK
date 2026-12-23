"""SDK 가 만든 연결의 모든 요청이 `keycloak-sdk-python/<판>` 하나를 싣는다 — 전에는
`python-requests/…`(sync) · `python-httpx/…`(aio)였다. TLS 를 설정하면 `async_s` 를 갈아 끼우므로
(`_internal/tls.py`) 그 칸도 잰다.
"""

from __future__ import annotations

import asyncio
import base64
import importlib.metadata
import json
import threading
from collections.abc import Iterator
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import certifi
import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig, TokenValidationError
from keycloak_sdk._internal import user_agent
from keycloak_sdk.aio.client import AsyncKeycloakClient

BODIES: dict[str, Any] = {
    "token": {"access_token": "AT", "token_type": "Bearer", "expires_in": 300},
    "introspect": {"active": False},
    "certs": {"keys": []},
}
LANES = ["token", "introspect", "logout", "certs", "token", "u1"]


def _b64(value: dict[str, str]) -> str:
    return base64.urlsafe_b64encode(json.dumps(value).encode()).rstrip(b"=").decode()


FORGED = f"{_b64({'alg': 'RS256', 'kid': 'k1'})}.{_b64({'sub': 'u'})}.c2ln"


class _Idp(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self) -> None:
        super().__init__(("127.0.0.1", 0), _Handler)
        self.sent: list[tuple[str, str | None]] = []


class _Handler(BaseHTTPRequestHandler):
    server: _Idp

    def log_message(self, *_args: Any) -> None:
        pass

    def _reply(self) -> None:
        self.rfile.read(int(self.headers.get("Content-Length") or 0))
        lane = self.path.split("?")[0].rsplit("/", 1)[-1]
        self.server.sent.append((lane, self.headers.get("User-Agent")))
        body = b"" if lane == "logout" else json.dumps(BODIES.get(lane, {"id": "u1"})).encode()
        self.send_response(200 if body else 204)
        if body:
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    do_GET = do_POST = _reply


@pytest.fixture
def idp() -> Iterator[_Idp]:
    server = _Idp()
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield server
    server.shutdown()
    server.server_close()


@pytest.fixture(params=[False, True], ids=["default-tls", "tls-ca-file"])
def config(request: pytest.FixtureRequest, idp: _Idp) -> KeycloakConfig:
    return KeycloakConfig(
        server_url=f"http://127.0.0.1:{idp.server_address[1]}",
        realm="r",
        client_id="c",
        client_secret="s",
        tls_ca_file=certifi.where() if request.param else None,
    )


def _want() -> list[tuple[str, str]]:
    version = importlib.metadata.version("keycloak-sdk")
    return [(lane, f"keycloak-sdk-python/{version}") for lane in LANES]


def test_every_sync_lane_sends_the_sdk_user_agent(idp: _Idp, config: KeycloakConfig) -> None:
    with KeycloakClient.create(config) as kc:
        kc.auth.client_credentials_token()
        kc.auth.introspect("t")
        kc.auth.logout("rt")
        with pytest.raises(TokenValidationError):
            kc.auth.validate(FORGED)
        kc.admin.users.get("u1")
    assert idp.sent == _want()


def test_every_async_lane_sends_the_sdk_user_agent(idp: _Idp, config: KeycloakConfig) -> None:
    async def run() -> None:
        async with AsyncKeycloakClient.create(config) as kc:
            await kc.auth.client_credentials_token()
            await kc.auth.introspect("t")
            await kc.auth.logout("rt")
            with pytest.raises(TokenValidationError):
                await kc.auth.validate(FORGED)
            await kc.admin.users.get("u1")

    asyncio.run(run())
    assert idp.sent == _want()


def test_an_uninstalled_source_tree_sends_the_name_alone(monkeypatch: pytest.MonkeyPatch) -> None:
    def missing(_name: str) -> str:
        raise importlib.metadata.PackageNotFoundError

    monkeypatch.setattr(user_agent.metadata, "version", missing)
    assert user_agent.value() == "keycloak-sdk-python"
