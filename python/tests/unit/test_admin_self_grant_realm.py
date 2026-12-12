"""admin 레인이 스스로 받는 토큰과 설정한 realm 의 admin 경로 — auth 와 같은 realm 조각 (묶음 z2).

auth 레인은 묶음 z1 부터 realm 을 issuer 조각(`_internal/realm_segment.py`)으로 보낸다. admin 레인은
python-keycloak 의 `KeycloakAdmin` 에 날것 realm 을 넘겨, realm `%2e%2e` 의 자체 그랜트가 sync 는
`/realms/../protocol/…`(requests 의 `requote_uri` 가 `%2e` 를 풀었다) · aio 는 `/realms/%2e%2e/…` 로
나가 Keycloak 26.6 이 400 을 냈고 admin 을 쓸 수 없었다(실측).

wire 칸은 경로마다 다르게 답하는 가짜 IdP 로 날 요청 대상(디코딩 · 정규화 없음)을 전부 적는다 —
하위 메서드 하나가 요청을 둘 이상 보낼 수 있다.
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
_OC = "/protocol/openid-connect"
#: 토큰은 요청 URL 에 나타나지 않는 글이어야 한다 — 나타나면 송신 자리가 거부한다
#: (`admin_guard.IN_URL`).
_GRANT = {"access_token": "tok-z2", "token_type": "Bearer", "expires_in": 300}

#: 설정한 realm → admin 이 쓰는 조각(auth 레인의 issuer 조각과 같다). 한 번만 인코딩한다 —
#: `my%2520realm` 은 실패다.
REALMS: dict[str, str] = {
    "%2e%2e": "%252e%252e",
    "my realm": "my%20realm",
    "s'": "s'",
}


@dataclass
class _Idp:
    url: str = ""
    sent: list[tuple[str, str]] = field(default_factory=list)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def seen(self) -> list[tuple[str, str]]:
        with self.lock:
            return list(self.sent)


def _answer(verb: str, path: str) -> tuple[int, Any]:
    """경로마다 다른 답 — 토큰 엔드포인트만 그랜트, admin 의 users 모음만 배열, 그 밖의 admin 은
    객체, 나머지는 404."""
    if verb == "POST" and path.endswith(_OC + "/token"):
        return 200, _GRANT
    if path.startswith("/admin/realms/"):
        return 200, ([] if path.endswith("/users") else {"id": "x"})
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
            status, body = _answer(self.command, target.partition("?")[0])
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
            await _call(lane, lambda: act(kc.admin))
        return idp.seen()


_REALM_CASES = pytest.mark.parametrize(
    ("realm", "segment"), list(REALMS.items()), ids=list(REALMS.values())
)


@pytest.mark.parametrize("lane", LANES)
@_REALM_CASES
async def test_admin_self_grant_realm_grant_and_users_search_use_the_issuer_segment(
    lane: str, realm: str, segment: str
) -> None:
    sent = await _targets(lane, realm, lambda admin: admin.users.search())
    assert sent == [
        ("POST", f"/realms/{segment}{_OC}/token"),
        ("GET", f"/admin/realms/{segment}/users?first=0&max=100"),
    ]


@pytest.mark.parametrize("lane", LANES)
@_REALM_CASES
async def test_admin_self_grant_realm_facade_id_keeps_its_own_path_rule(
    lane: str, realm: str, segment: str
) -> None:
    sent = await _targets(lane, realm, lambda admin: admin.users.get("a b"))
    # 경로만 본다 — `get_user` 의 쿼리(`userProfileMetadata`)는 sync `False` · aio `false` 다.
    assert [(verb, target.partition("?")[0]) for verb, target in sent] == [
        ("POST", f"/realms/{segment}{_OC}/token"),
        ("GET", f"/admin/realms/{segment}/users/a%20b"),
    ]


def _upload(lane: str) -> Callable[[Any], Any]:
    pem = "-----BEGIN CERTIFICATE-----\nAA==\n-----END CERTIFICATE-----\n"
    if lane == "sync":
        return lambda admin: admin.raw.upload_certificate("cid", pem)
    return lambda admin: admin.raw.a_upload_certificate("cid", pem)


@pytest.mark.parametrize("lane", LANES)
@_REALM_CASES
async def test_admin_self_grant_realm_upload_certificate_uses_the_issuer_segment(
    lane: str, realm: str, segment: str
) -> None:
    # SDK 의 업로드(`_internal/admin_upload.py`)도 연결의 `realm_name` 으로 경로를 만든다.
    sent = await _targets(lane, realm, _upload(lane))
    upload = f"/admin/realms/{segment}/clients/cid/certificates/jwt.credential/upload-certificate"
    assert sent == [("POST", f"/realms/{segment}{_OC}/token"), ("POST", upload)]


@pytest.mark.parametrize("lane", LANES)
@_REALM_CASES
async def test_admin_self_grant_realm_raw_connection_holds_the_segment(
    lane: str, realm: str, segment: str
) -> None:
    # python-keycloak 은 `connection.realm_name` 을 그대로 URL 패턴에 `str.format` 한다 — 날것
    # 이름을 두고 URL 만 바꾸려면 요청 메서드를 감싸야 한다. 그래서 조각을 둔다.
    with _fake_idp() as idp:
        async with _client(lane, idp.url, realm) as kc:
            assert kc.admin.raw.connection.realm_name == segment
            assert kc.admin.raw.connection.keycloak_openid.realm_name == segment
        assert idp.seen() == []
