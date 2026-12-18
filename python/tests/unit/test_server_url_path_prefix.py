"""server_url 의 경로 접두(`…/auth`)가 모든 하위 레인의 요청 경로에 남는다 — sync · aio 둘 다.

python-keycloak 은 요청 URL 을 `urljoin(server_url, "realms/…")` 로 만든다. 끝 `/` 가 없으면
`urljoin` 이 마지막 경로 조각(`auth`)을 버려 grant · introspect · logout · admin 이 전부
`/realms/…` · `/admin/realms/…` 로 갔다(issuer · JWKS 는 SDK 가 직접 만들어 `/auth` 를 지켰다).
그래서 하위 라이브러리에는 끝 `/` 가 정확히 하나인 server_url 을 건넨다.

wire 칸은 날 요청 대상(디코딩 · 정규화 없음)을 적는 가짜 IdP 로 잰다.
"""

from __future__ import annotations

import contextlib
import json
import threading
from collections.abc import AsyncIterator, Callable, Iterator
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig
from keycloak_sdk.aio import AsyncKeycloakClient

LANES = ("sync", "aio")
#: server_url 뒤에 붙일 접두 — 끝 `/` 가 없음 · 하나 · 둘.
PREFIXES = ("/auth", "/auth/", "/auth//")

_OC = "/protocol/openid-connect"
_GRANT = {"access_token": "at", "token_type": "Bearer", "expires_in": 300}


@dataclass
class _Idp:
    """경로 끝으로 답을 가르고 (동사, 날 요청 대상)을 적는다 — token · introspect 는 200 JSON,
    logout 은 204, admin users 는 200 `[]`, 그 밖은 404."""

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
            body: Any
            if path.endswith(_OC + "/token"):
                status, body = 200, _GRANT
            elif path.endswith(_OC + "/token/introspect"):
                status, body = 200, {"active": False}
            elif path.endswith(_OC + "/logout"):
                status, body = 204, None
            elif path.endswith("/users"):
                status, body = 200, []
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
async def _client(lane: str, server_url: str) -> AsyncIterator[Any]:
    cfg = KeycloakConfig(server_url=server_url, realm="r", client_id="c", client_secret="s")
    if lane == "sync":
        with KeycloakClient.create(cfg) as kc:
            yield kc
    else:
        async with AsyncKeycloakClient.create(cfg) as akc:
            yield akc


async def _call(lane: str, act: Callable[[], Any]) -> Any:
    result = act()
    return await result if lane == "aio" else result


#: 레인 → (부르는 법, 보내야 하는 (동사, 경로) 목록). admin 은 자기 grant 를 먼저 보낸다.
CALLS: dict[str, tuple[Callable[[Any], Any], list[tuple[str, str]]]] = {
    "client_credentials_token": (
        lambda kc: kc.auth.client_credentials_token(),
        [("POST", "/auth/realms/r" + _OC + "/token")],
    ),
    "refresh": (
        lambda kc: kc.auth.refresh("rt"),
        [("POST", "/auth/realms/r" + _OC + "/token")],
    ),
    "exchange_code": (
        lambda kc: kc.auth.exchange_code("code", "https://app.example/cb", "v" * 43),
        [("POST", "/auth/realms/r" + _OC + "/token")],
    ),
    "introspect": (
        lambda kc: kc.auth.introspect("tok"),
        [("POST", "/auth/realms/r" + _OC + "/token/introspect")],
    ),
    "logout": (
        lambda kc: kc.auth.logout("rt"),
        [("POST", "/auth/realms/r" + _OC + "/logout")],
    ),
    "admin": (
        lambda kc: kc.admin.users.search(),
        [
            ("POST", "/auth/realms/r" + _OC + "/token"),
            ("GET", "/auth/admin/realms/r/users?first=0&max=100"),
        ],
    ),
}


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("call", list(CALLS))
@pytest.mark.parametrize("prefix", PREFIXES)
async def test_server_url_path_prefix_reaches_every_lower_request(
    lane: str, call: str, prefix: str
) -> None:
    act, expected = CALLS[call]
    with _fake_idp() as idp:
        async with _client(lane, idp.url + prefix) as kc:
            await _call(lane, lambda: act(kc))
        sent = idp.seen()
    assert sent == expected


@pytest.mark.parametrize("lane", LANES)
async def test_server_url_path_prefix_absent_keeps_root_paths(lane: str) -> None:
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            await _call(lane, lambda: kc.auth.client_credentials_token())
            await _call(lane, lambda: kc.admin.users.search())
        sent = idp.seen()
    assert sent == [
        ("POST", "/realms/r" + _OC + "/token"),
        ("POST", "/realms/r" + _OC + "/token"),
        ("GET", "/admin/realms/r/users?first=0&max=100"),
    ]
