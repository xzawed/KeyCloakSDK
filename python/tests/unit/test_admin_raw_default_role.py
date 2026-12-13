"""`admin.raw.get_default_realm_role_id`(sync · `a_`)가 인코딩이 필요한 realm 의 진짜 역할을 찾는다.

묶음 z2(#1422) 부터 `raw.connection.realm_name` 은 realm 의 issuer 조각이다. 상위 python-keycloak
7.1.1 은 그 값으로 `default-roles-<realm>` 을 찾아, `my realm` · `한글Realm` · `%2e%2e` 에서
`IndexError` 였다(Keycloak 26.6 실측). 가짜 IdP 의 역할 목록에는 조각으로 만든 미끼
`default-roles-<조각 소문자>` 를 진짜와 다른 id 로 넣는다 — 상위 동작이면 미끼 id 가 나온다.

가짜 IdP 는 경로마다 다르게 답한다 — 토큰 경로만 그랜트, `/admin/realms/<조각>/roles` 만 역할 목록.
"""

from __future__ import annotations

import contextlib
import json
import threading
from collections.abc import AsyncIterator, Iterator
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig
from keycloak_sdk._internal.sdk_keycloak_admin import default_role_name, realm_name_of
from keycloak_sdk.aio import AsyncKeycloakClient

LANES = ("sync", "aio")
_OC = "/protocol/openid-connect"
_GRANT = {"access_token": "tok-defrole", "token_type": "Bearer", "expires_in": 300}

#: 설정한 realm → admin 이 쓰는 조각.
REALMS: dict[str, str] = {
    "my realm": "my%20realm",
    "한글Realm": "%ED%95%9C%EA%B8%80Realm",
    "%2e%2e": "%252e%252e",
    "MiXed": "MiXed",
}

REAL_ID = "id-real"
DECOY_ID = "id-decoy"


@dataclass
class _Idp:
    #: 역할 목록을 답할 날 요청 경로(쿼리 제외) → 역할 목록
    roles: dict[str, list[dict[str, str]]]
    url: str = ""
    sent: list[tuple[str, str]] = field(default_factory=list)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def seen(self) -> list[tuple[str, str]]:
        with self.lock:
            return list(self.sent)

    def answer(self, verb: str, path: str) -> tuple[int, Any]:
        if verb == "POST" and path.endswith(_OC + "/token"):
            return 200, _GRANT
        if verb == "GET" and path in self.roles:
            return 200, self.roles[path]
        return 404, {"error": "not_found"}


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
            status, body = idp.answer(self.command, target.partition("?")[0])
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
def _fake_idp(roles: dict[str, list[dict[str, str]]]) -> Iterator[_Idp]:
    idp = _Idp(roles=roles)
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


async def _default_role_id(lane: str, raw: Any) -> Any:
    if lane == "sync":
        return raw.get_default_realm_role_id()
    return await raw.a_get_default_realm_role_id()


def _roles(real: str, decoy: str) -> list[dict[str, str]]:
    return [
        {"id": "id-other", "name": "offline_access"},
        {"id": DECOY_ID, "name": decoy},
        {"id": REAL_ID, "name": real},
    ]


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize(("realm", "segment"), list(REALMS.items()), ids=list(REALMS.values()))
async def test_admin_raw_default_role_finds_the_realm_named_role(
    lane: str, realm: str, segment: str
) -> None:
    roles_path = f"/admin/realms/{segment}/roles"
    real = f"default-roles-{realm}".lower()
    decoy = f"default-roles-{segment}".lower()
    roles = _roles(real, decoy) if real != decoy else _roles(real, "default-roles-decoy")
    with _fake_idp({roles_path: roles}) as idp:
        async with _client(lane, idp.url, realm) as kc:
            assert await _default_role_id(lane, kc.admin.raw) == REAL_ID
        assert [(verb, t.partition("?")[0]) for verb, t in idp.seen()] == [
            ("POST", f"/realms/{segment}{_OC}/token"),
            ("GET", roles_path),
        ]


#: `change_current_realm("a%41b")` 뒤 역할 목록 경로로 실측한 날 요청 대상 — requests(sync)는
#: `requote_uri` 가 unreserved `%41` 을 `A` 로 풀고, httpx(aio)는 그대로 보낸다.
_A41B_ROLES_PATH = {"sync": "/admin/realms/aAb/roles", "aio": "/admin/realms/a%41b/roles"}


@pytest.mark.parametrize("lane", LANES)
async def test_admin_raw_default_role_keeps_a_non_canonical_realm_name_raw(lane: str) -> None:
    # `a%41b` 는 어떤 이름의 SDK 정규 조각도 아니다(`aAb` 의 조각은 `aAb`) — 상위처럼 날것을 찾는다.
    roles = [
        {"id": DECOY_ID, "name": "default-roles-aab"},
        {"id": REAL_ID, "name": "default-roles-a%41b"},
    ]
    both = dict.fromkeys(_A41B_ROLES_PATH.values(), roles)
    with _fake_idp(both) as idp:
        async with _client(lane, idp.url, "MiXed") as kc:
            kc.admin.raw.change_current_realm("a%41b")
            assert await _default_role_id(lane, kc.admin.raw) == REAL_ID
        assert [(verb, t.partition("?")[0]) for verb, t in idp.seen()] == [
            ("POST", f"/realms/MiXed{_OC}/token"),
            ("GET", _A41B_ROLES_PATH[lane]),
        ]


@pytest.mark.parametrize("lane", LANES)
async def test_admin_raw_default_role_absent_raises_index_error(lane: str) -> None:
    segment = REALMS["my realm"]
    roles = [{"id": DECOY_ID, "name": f"default-roles-{segment}".lower()}]
    with _fake_idp({f"/admin/realms/{segment}/roles": roles}) as idp:
        async with _client(lane, idp.url, "my realm") as kc:
            with pytest.raises(IndexError):
                await _default_role_id(lane, kc.admin.raw)


@pytest.mark.parametrize(("realm", "segment"), list(REALMS.items()), ids=list(REALMS.values()))
def test_admin_raw_default_role_realm_name_of_reverses_the_canonical_segment(
    realm: str, segment: str
) -> None:
    assert realm_name_of(segment) == realm


@pytest.mark.parametrize(
    "value",
    [
        "a%41b",  # 풀면 `aAb` — 그 조각은 `aAb` 라 정규가 아니다
        "my realm",  # 날 공백 — 조각에 공백은 없다
        "%ed%95%9c",  # 소문자 16진 — 조각은 대문자
        "%2e%2e",  # 풀면 `..` — 그 조각은 `..` 다
        "%",  # 풀 것이 없다 — 그대로가 이름이면 조각은 `%25`
        "\ud800",  # 날 짝 없는 서로게이트 — 조각이 없다(`realm_segment` 가 거부)
    ],
)
def test_admin_raw_default_role_realm_name_of_keeps_a_non_canonical_value(value: str) -> None:
    assert realm_name_of(value) == value


def test_admin_raw_default_role_name_of_none_is_upstreams() -> None:
    # python-keycloak 은 `realm_name` 을 `str | None` 으로 둔다 — 상위 f-string 은 `none` 을 찾는다.
    assert default_role_name(None) == "default-roles-none"
    assert default_role_name("MY%20Realm") == "default-roles-my realm"
