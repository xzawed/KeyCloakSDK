"""admin 의 401 재전송도 401 이면 그 토큰을 캐시에서 버린다 (python-admin-401-retries-resend).

python-keycloak 7.1.1 의 `KeycloakOpenIDConnection.raw_get/post/put/delete`(와 `a_raw_*`)는 401 을
받으면 `refresh_token()`(client_credentials 면 새 그랜트를 `token` 에 담는다) 뒤 한 번 다시 보낸다.
그 재전송도 401 이면 새(거부된) 토큰이 캐시에 남아 — 만료까지 — 다음 호출마다 그것으로 먼저 나갔다
(수정 전 실측: 다음 호출이 `[T2, T3]` 을 보냈다 — 거부된 T2 를 한 번 더).

계약(고정): 상류의 한 번 재시도는 둔다. 재전송도 401 이면 **캐시된 access token 이 그 재전송이 실은
bearer 와 값으로 같을 때만**(잠금 아래) 버린다 — 그사이 다른 호출자가 실은 토큰은 둔다. 그래서 다음
호출은 그랜트부터 한다. 실패한 호출 자체는 오늘과 똑같은 오류다. sync · aio, 파사드와 탈출구 `raw`
(같은 연결의 같은 메서드를 지난다) 그리고 SDK 의 업로드(`admin_upload.py` — 상류 `raw_post` 와 같은
재시도를 따로 돈다).

가짜 IdP 는 토큰마다 답한다 — 거부 목록의 bearer 면 401, 아니면 200. 그랜트는 각본의 토큰을 차례로
낸다(client_credentials, refresh token 없음 — 상류 `refresh_token()` 이 곧 그랜트다).
"""

from __future__ import annotations

import contextlib
import json
import threading
from collections.abc import Callable, Iterator
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import urlsplit

import httpx
import pytest
import requests
from keycloak.exceptions import KeycloakAuthenticationError

from keycloak_sdk import KeycloakConfig
from keycloak_sdk._internal.admin_resend import drop_rejected
from keycloak_sdk.admin import AdminClient
from keycloak_sdk.aio.admin import AsyncAdminClient
from keycloak_sdk.exceptions import KeycloakAdminError

pytestmark = pytest.mark.usefixtures("fast_tls")

_TOKEN = "/realms/r/protocol/openid-connect/token"
_USER = "/admin/realms/r/users/u1"
T1, T2, T3, T9 = "T1-first", "T2-second", "T3-third", "T9-stored-meanwhile"


@dataclass
class _Idp:
    url: str = ""
    grants: list[str] = field(default_factory=list)
    rejected: set[str] = field(default_factory=set)
    #: admin 요청 n 번째(1 부터)가 닿았을 때 서버 스레드에서 부를 것 — 답하기 전이다.
    on_admin: dict[int, Callable[[], None]] = field(default_factory=dict)
    granted: int = 0
    sent: list[str] = field(default_factory=list)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def answer(self, path: str, authorization: str) -> tuple[int, dict[str, object]]:
        if path == _TOKEN:
            with self.lock:
                token = self.grants[min(self.granted, len(self.grants) - 1)]
                self.granted += 1
            return 200, {"access_token": token, "expires_in": 300, "token_type": "Bearer"}
        if path.startswith("/admin/"):
            bearer = authorization.removeprefix("Bearer ")
            with self.lock:
                self.sent.append(bearer)
                hook = self.on_admin.get(len(self.sent))
            if hook is not None:
                hook()
            if bearer in self.rejected:
                return 401, {"error": "HTTP 401 Unauthorized"}
            return 200, {"id": "u1"}
        return 404, {}


def _handler(idp: _Idp) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _serve(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            path = urlsplit(self.path).path
            status, obj = idp.answer(path, self.headers.get("Authorization") or "")
            payload = json.dumps(obj).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        do_GET = _serve
        do_POST = _serve

    return Handler


@contextlib.contextmanager
def _fake_idp(grants: list[str], rejected: set[str]) -> Iterator[_Idp]:
    idp = _Idp(grants=grants, rejected=rejected)
    server = ThreadingHTTPServer(("127.0.0.1", 0), _handler(idp))
    idp.url = f"http://127.0.0.1:{server.server_address[1]}"
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield idp
    finally:
        server.shutdown()
        server.server_close()


def _client(lane: str, url: str) -> Any:
    config = KeycloakConfig(
        server_url=url, realm="r", client_id="c", client_secret="cs-401", read_timeout=10.0
    )
    return AdminClient(config) if lane == "sync" else AsyncAdminClient(config)


async def _call(lane: str, route: str, client: Any) -> Any:
    """한 번의 admin 호출 — 파사드 · 탈출구 `raw` · SDK 업로드."""
    if route == "facade":
        result = client.users.get("u1")
    elif route == "raw":
        result = client.raw.get_user("u1") if lane == "sync" else client.raw.a_get_user("u1")
    else:
        raw = client.raw
        upload = raw.upload_certificate if lane == "sync" else raw.a_upload_certificate
        result = upload("c1", "-----BEGIN CERTIFICATE-----")
    return await result if lane == "aio" else result


async def _attempt(lane: str, route: str, client: Any) -> tuple[Any, BaseException | None]:
    try:
        return await _call(lane, route, client), None
    except Exception as exc:
        return None, exc


async def _close(lane: str, client: Any) -> None:
    if lane == "aio":
        await client.aclose()
    else:
        client.close()


def _shape(err: BaseException | None) -> tuple[Any, ...]:
    """실패의 모양 — 타입 · 문구 · (파사드면) 상태 · 서버 오류 글."""
    assert err is not None
    return (
        type(err),
        str(err),
        getattr(err, "status_code", None),
        getattr(err, "keycloak_error", None),
    )


_BODY = '{"error": "HTTP 401 Unauthorized"}'
#: python-keycloak 의 오류 문구 — `<상태>: <본문 bytes 의 repr>`.
_RAW = f"401: {_BODY.encode()!r}"
#: 실패한 호출의 오류 — 수정 전 코드에서 잰 그대로(경로마다).
_TODAY: dict[str, tuple[Any, ...]] = {
    "facade": (KeycloakAdminError, "Keycloak admin error (HTTP 401)", 401, _BODY),
    "raw": (KeycloakAuthenticationError, _RAW, None, None),
    "upload": (KeycloakAuthenticationError, _RAW, None, None),
}

LANES = ("sync", "aio")
ROUTES = ("facade", "raw", "upload")


@pytest.mark.parametrize("route", ROUTES)
@pytest.mark.parametrize("lane", LANES)
async def test_admin_401_resend_drops_the_rejected_token(lane: str, route: str) -> None:
    with _fake_idp([T1, T2, T3], {T1, T2}) as idp:
        client = _client(lane, idp.url)
        try:
            _, failed = await _attempt(lane, route, client)
            result, err = await _attempt(lane, route, client)
        finally:
            await _close(lane, client)

    assert _shape(failed) == _TODAY[route]
    assert err is None
    assert result == {"id": "u1"}
    # 다음 호출은 그랜트부터 — 거부된 T2 를 다시 보내지 않는다.
    assert (idp.sent, idp.granted) == ([T1, T2, T3], 3)


@pytest.mark.parametrize("route", ROUTES)
@pytest.mark.parametrize("lane", LANES)
async def test_admin_401_resend_keeps_a_token_stored_meanwhile(lane: str, route: str) -> None:
    """재전송이 나가 있는 동안 다른 호출자가 공개 토큰 세터로 실은 토큰은 버리지 않는다."""
    with _fake_idp([T1, T2, T3], {T1, T2}) as idp:
        client = _client(lane, idp.url)
        conn = client.raw.connection
        idp.on_admin[2] = lambda: setattr(conn, "token", {"access_token": T9, "expires_in": 300})
        try:
            _, failed = await _attempt(lane, route, client)
            result, err = await _attempt(lane, route, client)
        finally:
            await _close(lane, client)

    assert _shape(failed) == _TODAY[route]
    assert (result, err) == ({"id": "u1"}, None)
    assert (idp.sent, idp.granted) == ([T1, T2, T9], 2)


@pytest.mark.parametrize("route", ROUTES)
@pytest.mark.parametrize("lane", LANES)
async def test_admin_401_resend_that_succeeds_keeps_its_token(lane: str, route: str) -> None:
    """대조군 — 재전송이 성공하면 아무것도 버리지 않는다(다음 호출은 그 토큰으로 곧바로)."""
    with _fake_idp([T1, T2, T3], {T1}) as idp:
        client = _client(lane, idp.url)
        try:
            first = await _attempt(lane, route, client)
            second = await _attempt(lane, route, client)
        finally:
            await _close(lane, client)

    assert first == second == ({"id": "u1"}, None)
    assert (idp.sent, idp.granted) == ([T1, T2, T2], 2)


# --- 판정 자체(`drop_rejected`) — 요청을 모르는 응답 · 캐시가 비었거나 다른 값 -----------------


class _Conn:
    """토큰 캐시만 가진 연결 — 비우기는 상류 세터처럼 `token = None` 이다."""

    def __init__(self, token: object) -> None:
        self.token = token


def _requests_401(authorization: str | None) -> requests.Response:
    response = requests.Response()
    response.status_code = 401
    if authorization is not None:
        prepared = requests.PreparedRequest()
        prepared.prepare(method="GET", url="http://kc.test/admin/realms/r/users/u1")
        prepared.headers["Authorization"] = authorization
        response.request = prepared
    return response


def _httpx_401(authorization: str | None) -> httpx.Response:
    if authorization is None:
        return httpx.Response(401)
    request = httpx.Request("GET", "http://kc.test/", headers={"Authorization": authorization})
    return httpx.Response(401, request=request)


@pytest.mark.parametrize("respond", [_requests_401, _httpx_401])
def test_admin_401_resend_judge_drops_only_the_bearer_it_carried(
    respond: Callable[[str | None], Any],
) -> None:
    same = _Conn({"access_token": f" {T2}\t", "expires_in": 300})  # 다듬어 견준다
    other = _Conn({"access_token": T9, "expires_in": 300})
    unknown = _Conn({"access_token": T2, "expires_in": 300})

    drop_rejected(same, respond(f"Bearer {T2}"))
    drop_rejected(other, respond(f"Bearer {T2}"))
    drop_rejected(unknown, respond(None))  # 요청을 모르면 버리지 않는다

    assert (same.token, other.token["access_token"], unknown.token["access_token"]) == (
        None,
        T9,
        T2,
    )


@pytest.mark.parametrize("cached", [None, {}, {"access_token": None}, "not a dict"])
def test_admin_401_resend_judge_leaves_an_empty_or_odd_cache(cached: object) -> None:
    conn = _Conn(cached)

    drop_rejected(conn, _requests_401(f"Bearer {T2}"))

    assert conn.token == cached


def test_admin_401_resend_judge_ignores_other_statuses() -> None:
    conn = _Conn({"access_token": T2, "expires_in": 300})
    response = _requests_401(f"Bearer {T2}")
    response.status_code = 403

    drop_rejected(conn, response)

    assert conn.token == {"access_token": T2, "expires_in": 300}
