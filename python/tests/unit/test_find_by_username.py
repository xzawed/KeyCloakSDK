"""`users.find_by_username` — 정확일치 사용자 조회(sync · aio).

Rust `find_user_by_username` 의 이식이다.

`GET …/users?exact=true&first=0&max=2&username=<u>` — 0 건이면 None, 1 건이면 그 사용자, 2 건이면
(realm 안 username 유일성이 깨졌다) 첫 것을 고르지 않고 `KeycloakConflictError` 다. `max=2` 는
1 건이 진짜 1 건인지 잘린 목록인지 가르기 위해서다. 오류 경계는 `search` 와 같다.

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
from keycloak_sdk.admin._translate import UNUSABLE_BODY
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.exceptions import (
    KeycloakAdminError,
    KeycloakConflictError,
    KeycloakForbiddenError,
    KeycloakTransportError,
)

LANES = ("sync", "aio")

_OC = "/protocol/openid-connect"
_GRANT = {"access_token": "at", "token_type": "Bearer", "expires_in": 300}
_ALICE = {"id": "u1", "username": "alice"}


@dataclass
class _Idp:
    """token 은 200 grant, users 는 `status` · `body` 로 답하고 (동사, 날 요청 대상)을 적는다."""

    status: int = 200
    body: Any = field(default_factory=list)
    url: str = ""
    sent: list[tuple[str, str]] = field(default_factory=list)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def users_requests(self) -> list[str]:
        with self.lock:
            return [target for verb, target in self.sent if "/users" in target]


def _handler(idp: _Idp) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _serve(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            target = self.path
            with idp.lock:
                idp.sent.append((self.command, target))
            path = target.partition("?")[0]
            if path.endswith(_OC + "/token"):
                status, body = 200, _GRANT
            elif path.endswith("/users"):
                status, body = idp.status, idp.body
            else:
                status, body = 404, {"error": "not_found"}
            payload = json.dumps(body).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        do_GET = _serve
        do_POST = _serve

    return Handler


@contextlib.contextmanager
def _fake_idp(status: int = 200, body: Any = None) -> Iterator[_Idp]:
    idp = _Idp(status=status, body=[] if body is None else body)
    server = ThreadingHTTPServer(("127.0.0.1", 0), _handler(idp))
    idp.url = f"http://127.0.0.1:{server.server_address[1]}"
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield idp
    finally:
        server.shutdown()
        server.server_close()


@contextlib.asynccontextmanager
async def _client(lane: str, url: str) -> AsyncIterator[Any]:
    cfg = KeycloakConfig(server_url=url, realm="r", client_id="c", client_secret="s")
    if lane == "sync":
        with KeycloakClient.create(cfg) as kc:
            yield kc
    else:
        async with AsyncKeycloakClient.create(cfg) as akc:
            yield akc


async def _call(lane: str, act: Callable[[], Any]) -> Any:
    result = act()
    return await result if lane == "aio" else result


async def _find(lane: str, idp: _Idp, username: str) -> Any:
    async with _client(lane, idp.url) as kc:
        return await _call(lane, lambda: kc.admin.users.find_by_username(username))


@pytest.mark.parametrize("lane", LANES)
async def test_find_by_username_sends_the_exact_query(lane: str) -> None:
    with _fake_idp() as idp:
        await _find(lane, idp, "a b&c")
        sent = idp.users_requests()
    assert sent == ["/admin/realms/r/users?exact=true&first=0&max=2&username=a+b%26c"]


@pytest.mark.parametrize("lane", LANES)
async def test_find_by_username_absent_is_none(lane: str) -> None:
    with _fake_idp(body=[]) as idp:
        assert await _find(lane, idp, "alice") is None


@pytest.mark.parametrize("lane", LANES)
async def test_find_by_username_one_is_that_user(lane: str) -> None:
    with _fake_idp(body=[_ALICE]) as idp:
        assert await _find(lane, idp, "alice") == _ALICE


@pytest.mark.parametrize("lane", LANES)
async def test_find_by_username_two_is_a_conflict_not_the_first(lane: str) -> None:
    two = [_ALICE, {"id": "u2", "username": "alice"}]
    with _fake_idp(body=two) as idp, pytest.raises(KeycloakConflictError) as info:
        await _find(lane, idp, "alice")
    assert info.value.status_code == 409
    assert info.value.keycloak_error is None
    assert str(info.value) == "Keycloak admin error (HTTP 409)"
    assert info.value.__cause__ is None
    assert info.value.__context__ is None


@pytest.mark.parametrize("lane", LANES)
async def test_find_by_username_error_status_translates_like_search(lane: str) -> None:
    denied = _fake_idp(status=403, body={"error": "forbidden"})
    with denied as idp, pytest.raises(KeycloakForbiddenError) as info:
        await _find(lane, idp, "alice")
    assert isinstance(info.value, KeycloakAdminError)
    assert info.value.status_code == 403


@pytest.mark.parametrize("lane", LANES)
async def test_find_by_username_unusable_body_is_the_list_read_error(lane: str) -> None:
    with _fake_idp(body={"id": "u1"}) as idp, pytest.raises(KeycloakTransportError) as info:
        await _find(lane, idp, "alice")
    assert str(info.value) == UNUSABLE_BODY
