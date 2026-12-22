"""다른 realm 의 admin — `admin.for_realm(realm)` (등록부 audit-1218-extensibility). sync · aio.

바뀌는 것은 경로의 realm 하나다: 네 자원의 공개 메서드 전부(`test_admin_3xx_response.OPS` — 그 표의
완전성은 그 파일이 단언한다)를 설정한 realm 과 다른 realm 으로 한 번씩 부르고 날 요청 대상을
견준다. 토큰은 설정한 realm 에서 한 번만 받는다. python-keycloak 은 realm 을 연결 객체에 두므로 두
realm 을 **동시에** 쓰는 칸은 서버가 요청 셋이 모두 닿을 때까지 답하지 않는다 — 연결의 realm 을 잠깐
바꾸는 구현은 거기서 섞인다.
"""

from __future__ import annotations

import asyncio
import contextlib
import copy
import json
import threading
from collections.abc import Callable, Iterator
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.exceptions import (
    KeycloakAdminError,
    KeycloakConfigError,
    KeycloakSdkError,
    KeycloakTransportError,
)

from .test_admin_3xx_response import OPS, _body, _client
from .test_admin_grant import LANES, _attempt

pytestmark = pytest.mark.usefixtures("fast_tls")

_TOKEN = "/realms/r/protocol/openid-connect/token"
OTHER = "my realm/é"
OWN_BASE, OTHER_BASE = "/admin/realms/r/", "/admin/realms/my%20realm%2F%C3%A9/"
#: `realms` 는 realm 에 묶이지 않는다 — 뷰에 없다.
REALM_OPS = sorted(op for op in OPS if not op.startswith("realms."))


@dataclass
class _Idp:
    """그랜트는 `tok-1` · `tok-2` … 를 차례로 낸다. admin 요청은 `rejected` 의 bearer 면 401, 아니면
    `op` 의 성공 답이다."""

    op: str = "users.get"
    rejected: frozenset[str] = frozenset()
    location: str | None = None
    #: 있으면 admin 요청은 모두 모일 때까지 답하지 않는다.
    gate: threading.Barrier | None = None
    url: str = ""
    grants: list[str] = field(default_factory=list)
    admin: list[tuple[str, str, str]] = field(default_factory=list)  # (동사, 날 대상, bearer)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def answer(self, verb: str, target: str, bearer: str) -> tuple[int, dict[str, str], bytes]:
        if target.endswith("/token"):
            with self.lock:
                self.grants.append(target)
                token = f"tok-{len(self.grants)}"
            grant = {"access_token": token, "token_type": "Bearer", "expires_in": 300}
            return 200, {}, json.dumps(grant).encode()
        with self.lock:
            self.admin.append((verb, target, bearer))
        if self.gate is not None:
            self.gate.wait(20)
        if bearer in self.rejected:
            return 401, {}, b"{}"
        if verb == "GET" or self.op == "clients.regenerate_secret":
            return 200, {}, _body(self.op)
        if self.op.endswith((".create", ".create_role")):
            return 201, {"Location": self.location or f"{self.url}{target}/new-1"}, b""
        return 204, {}, b""

    def targets(self) -> list[str]:
        with self.lock:
            return [target for _, target, _ in self.admin]

    def paths(self) -> list[str]:
        return [target.partition("?")[0] for target in self.targets()]

    def bearers(self) -> list[str]:
        with self.lock:
            return [bearer for _, _, bearer in self.admin]


def _handler(idp: _Idp) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _serve(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            bearer = (self.headers.get("Authorization") or "").removeprefix("Bearer ")
            status, headers, payload = idp.answer(self.command, self.path, bearer)
            self.send_response(status)
            for name, value in headers.items():
                self.send_header(name, value)
            self.send_header("Content-Type", "application/json")
            if status != 204:
                self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        do_GET = _serve
        do_POST = _serve
        do_PUT = _serve
        do_DELETE = _serve

    return Handler


@contextlib.contextmanager
def _fake_idp(**options: Any) -> Iterator[_Idp]:
    idp = _Idp(**options)
    server = ThreadingHTTPServer(("127.0.0.1", 0), _handler(idp))
    idp.url = f"http://127.0.0.1:{server.server_address[1]}"
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield idp
    finally:
        server.shutdown()
        server.server_close()


@pytest.mark.parametrize("op", REALM_OPS)
@pytest.mark.parametrize("lane", LANES)
async def test_only_the_path_realm_changes(lane: str, op: str) -> None:
    verb, act = OPS[op]
    with _fake_idp(op=op) as idp:
        async with _client(lane, idp.url) as kc:
            own, own_err = await _attempt(lane, kc, lambda c: act(c.admin))
            other, other_err = await _attempt(lane, kc, lambda c: act(c.admin.for_realm(OTHER)))
            again, again_err = await _attempt(lane, kc, lambda c: act(c.admin))
    assert (own_err, other_err, again_err) == (None, None, None)
    assert own == other == again
    if op in ("users.create", "clients.create", "groups.create"):
        assert other == "new-1"
    first, second, third = idp.targets()
    assert first.startswith(OWN_BASE)
    assert second == first.replace(OWN_BASE, OTHER_BASE, 1), f"{lane} {op}"
    assert third == first  # 뷰를 쓴 뒤에도 클라이언트 자신의 호출은 설정한 realm 이다
    assert {sent for sent, _, _ in idp.admin} == {verb}
    # 두 realm 에 그랜트는 하나 — 설정한 realm 에서 받은 그 토큰이다.
    assert idp.grants == [_TOKEN]
    assert idp.bearers() == ["tok-1"] * 3


@pytest.mark.parametrize("lane", LANES)
async def test_the_view_grants_in_the_configured_realm_when_it_goes_first(lane: str) -> None:
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            view = kc.admin.for_realm(OTHER)
            assert kc.admin._admin is None  # 판정만 한다 — 아무것도 만들지 않는다
            users = view.users
            assert (idp.grants, idp.admin) == ([], [])
            _, err = await _attempt(lane, kc, lambda _c: users.get("u1"))
    assert err is None
    assert idp.grants == [_TOKEN]
    assert (idp.paths(), idp.bearers()) == ([f"{OTHER_BASE}users/u1"], ["tok-1"])


@pytest.mark.parametrize("lane", LANES)
async def test_a_created_id_is_read_against_the_collection_of_the_view(lane: str) -> None:
    rep = {"username": "alice"}
    with _fake_idp(op="users.create", location=f"{OTHER_BASE}groups/g1") as idp:
        async with _client(lane, idp.url) as kc:
            _, err = await _attempt(lane, kc, lambda c: c.admin.for_realm(OTHER).users.create(rep))
            idp.location = "users/u%201"  # 상대 값 — 보낸 URL(뷰의 모음)에 대해 푼다
            created, none = await _attempt(
                lane, kc, lambda c: c.admin.for_realm(OTHER).users.create(rep)
            )
    assert type(err) is KeycloakTransportError
    assert (created, none) == ("u 1", None)


def _config_error(realm: Any) -> KeycloakConfigError:
    with pytest.raises(KeycloakConfigError) as caught:
        KeycloakClient.create(
            KeycloakConfig(server_url="http://kc", realm=realm, client_id="c", client_secret="s")
        )
    return caught.value


# 짝 없는 서로게이트는 UTF-8 이 없다 — 설정에서는 클라이언트를 만들 때 거부된다.
@pytest.mark.parametrize("realm", [None, "", "  ", ".", "..", "a" + chr(0xD800)])
@pytest.mark.parametrize("lane", LANES)
async def test_a_name_the_configuration_refuses_is_refused_before_any_request(
    lane: str, realm: Any
) -> None:
    expected = _config_error(realm)
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            with pytest.raises(KeycloakConfigError) as caught:
                kc.admin.for_realm(realm)
    assert (type(caught.value), str(caught.value)) == (type(expected), str(expected))
    assert (idp.grants, idp.admin) == ([], [])


@pytest.mark.parametrize("lane", LANES)
async def test_two_realms_and_the_client_at_the_same_time(lane: str) -> None:
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            _, err = await _attempt(lane, kc, lambda c: c.admin.users.get("warm"))
            assert err is None
            idp.gate = threading.Barrier(3)
            sources = {
                "own": kc.admin,
                "one": kc.admin.for_realm("one"),
                "two": kc.admin.for_realm("two"),
            }
            if lane == "sync":
                with ThreadPoolExecutor(3) as pool:
                    jobs = [
                        pool.submit(lambda t=tag, s=source: [s.users.get(f"{t}{i}") for i in "123"])
                        for tag, source in sources.items()
                    ]
                    for job in jobs:
                        job.result(60)
            else:

                async def calls(tag: str, source: Any) -> None:
                    for i in "123":
                        await source.users.get(f"{tag}{i}")

                await asyncio.gather(*(calls(tag, source) for tag, source in sources.items()))
    realms = {"own": "r", "one": "one", "two": "two"}
    expected = [f"/admin/realms/{realms[tag]}/users/{tag}{i}" for tag in realms for i in "123"]
    assert sorted(idp.paths()[1:]) == sorted(expected)
    assert idp.grants == [_TOKEN]


@pytest.mark.parametrize("lane", LANES)
async def test_a_401_through_a_view_invalidates_the_shared_token(lane: str) -> None:
    def get(of: Callable[[Any], Any]) -> Callable[[Any], Any]:
        return lambda c: of(c.admin).users.get("u1")

    with _fake_idp(rejected=frozenset({"tok-1", "tok-2"})) as idp:
        async with _client(lane, idp.url) as kc:
            _, err = await _attempt(lane, kc, get(lambda a: a.for_realm(OTHER)))
            _, own = await _attempt(lane, kc, get(lambda a: a))
    assert type(err) is KeycloakAdminError and err.status_code == 401
    assert own is None
    # 거부된 tok-2 는 버려졌다 — 클라이언트 자신의 다음 호출이 새로 받는다(설정한 realm 에서).
    assert idp.bearers() == ["tok-1", "tok-2", "tok-3"]
    assert idp.grants == [_TOKEN] * 3


@pytest.mark.parametrize("lane", LANES)
async def test_closing_the_client_ends_the_view(lane: str) -> None:
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            view = kc.admin.for_realm(OTHER)
            admin = kc.admin
        for name in ("users", "clients", "roles", "groups"):
            with pytest.raises(KeycloakSdkError, match="AdminClient is closed"):
                getattr(view, name)
        with pytest.raises(KeycloakSdkError, match="AdminClient is closed"):
            _ = admin.users
    assert (idp.grants, idp.admin) == ([], [])


@pytest.mark.parametrize("lane", LANES)
async def test_the_view_has_the_realm_bound_resources_only_and_prints_the_realm(lane: str) -> None:
    config = KeycloakConfig(server_url="http://kc", realm="r", client_id="c", client_secret="s3")
    kc = (KeycloakClient if lane == "sync" else AsyncKeycloakClient).create(config)
    view = kc.admin.for_realm(OTHER)
    public = {name for name in dir(view) if not name.startswith("_")}
    assert public == {"users", "clients", "roles", "groups"}
    prefix = "" if lane == "sync" else "Async"
    assert repr(view) == f"{prefix}RealmAdmin(realm='my realm/é')"


async def test_the_view_borrows_the_armed_connection_and_keeps_only_the_realm() -> None:
    config = KeycloakConfig(server_url="http://kc", realm="r", client_id="c", client_secret="s")
    with KeycloakClient.create(config) as kc:
        held = kc.admin.for_realm(OTHER).users._admin
        real, seen = kc.admin.raw.connection, held.connection
        assert seen.keycloak_openid is real.keycloak_openid
        assert seen.raw_get is real.raw_get and seen.a_raw_get is real.a_raw_get
        assert (seen.realm_name, real.realm_name) == ("my%20realm%2F%C3%A9", "r")
        # 상류의 공개 세터로 연결째 바꿔도 뷰는 살아 있는 연결을 본다(무장된 채로).
        kc.admin.raw.connection.token = {"access_token": "later", "expires_in": 60}
        assert seen.token == {"access_token": "later", "expires_in": 60}
        with pytest.raises(AttributeError):
            _ = seen._s
        assert copy.copy(seen).realm_name == seen.realm_name
