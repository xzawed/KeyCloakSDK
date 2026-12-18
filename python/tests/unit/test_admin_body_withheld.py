"""admin 오류 본문이 그 요청이 보낸 bearer 를 품으면 싣지 않는다(등록부
`error-message-surface-unspecified` 의 서버 본문 갈래).

규칙(아홉 언어 같은 판정): `sent` 는 그 응답을 받은 요청이 `Authorization: Bearer <sent>` 로 실은
토큰이다(그 요청의 헤더 — 나중에 토큰 공급자를 다시 읽은 값이 아니다). `sent` 가 비어 있지 않고
SDK 오류가 실을 서버 본문이 `sent` 를 대소문자를 가린 부분 문자열로 품으면, 본문 자리에 고정 문구
`response body withheld` 를 싣는다. python 은 접근자 언어라 CR · LF 규칙은 없다. 그 밖의 본문은
예전 그대로다(대조).

여기서 재는 것 — 가짜 IdP 의 토큰 엔드포인트는 그랜트마다 새 토큰을 내고, admin 엔드포인트는 받은
`Authorization` 의 토큰을 본문에 되울린다. 칸마다 sync · aio 두 레인:

- Keycloak 모양 4xx(`{"errorMessage":"bad token <sent>"}`) — 상태 넷 · 파사드 쓰기 · 목록 읽기
- 5xx 의 JSON 이 아닌 본문 · 객체가 아닌 JSON 본문(python-keycloak 이 깨지는 자리) · 3xx 본문
- 401 재시도 — 재시도한 요청의 bearer(새 그랜트의 것)가 `sent` 다
- 대조: `User exists with same username` 409 · 잘린 되울림(`sent` 의 앞 조각)은 그대로 실린다

닿는 글 전부(`str` · `repr` · `args` · 필드 · 원인 사슬의 메시지와 필드 · 프레임 로컬까지 찍는
traceback)에 `sent` 가 없어야 한다. ⚠️ 토큰은 단언 메시지에 찍지 않는다 — 비교 결과만 단언한다.
"""

from __future__ import annotations

import contextlib
import json
import secrets
import threading
import traceback
from collections.abc import Iterator
from dataclasses import dataclass, field
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import urlsplit

import pytest

from keycloak_sdk.exceptions import (
    KeycloakAdminError,
    KeycloakConflictError,
    KeycloakForbiddenError,
    KeycloakNotFoundError,
)

from .test_admin_3xx_response import OPS, _client
from .test_admin_grant import LANES, _attempt, _chain

pytestmark = pytest.mark.usefixtures("fast_tls")

#: 고정 문구 — 아홉 언어가 같다. 소스의 상수를 import 하지 않는다(문구를 시험이 고정한다).
WITHHELD = "response body withheld"
_TOKEN_PATH = "/realms/r/protocol/openid-connect/token"
#: 본문 틀의 자리 — admin 엔드포인트가 그 요청이 받은 bearer 로 바꾼다.
_SENT = "{sent}"
_JSON = "application/json"
_CLASSES: dict[int, type[KeycloakAdminError]] = {
    403: KeycloakForbiddenError,
    404: KeycloakNotFoundError,
    409: KeycloakConflictError,
}


@dataclass
class _Idp:
    """admin 요청에는 `answers`(상태, Content-Type, 본문 틀)를 차례로(마지막 것은 되풀어) 답한다.
    그랜트마다 새 토큰을 내고(`issued`), admin 요청이 실은 bearer 를 적는다(`received`)."""

    answers: list[tuple[int, str, str]]
    url: str = ""
    # ⚠️ 토큰을 쥔 칸은 `repr` 에서 뺀다 — pytest 의 긴 traceback 이 함수 인자를 `repr` 로 찍는다.
    issued: list[str] = field(default_factory=list, repr=False)
    received: list[str] = field(default_factory=list, repr=False)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def grant(self) -> bytes:
        with self.lock:
            token = f"at-{secrets.token_urlsafe(24)}-{len(self.issued)}"
            self.issued.append(token)
        body = {"access_token": token, "token_type": "Bearer", "expires_in": 300}
        return json.dumps(body).encode()

    def answer(self, authorization: str | None) -> tuple[int, str, bytes]:
        sent = (authorization or "").partition(" ")[2]
        with self.lock:
            self.received.append(sent)
            status, content_type, template = self.answers[
                min(len(self.received), len(self.answers)) - 1
            ]
        return status, content_type, template.replace(_SENT, sent).encode()


def _handler(idp: _Idp) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _serve(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            if urlsplit(self.path).path == _TOKEN_PATH:
                status, content_type, payload = 200, _JSON, idp.grant()
            else:
                status, content_type, payload = idp.answer(self.headers.get("Authorization"))
            self.send_response(status, HTTPStatus(status).phrase)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        do_GET = _serve
        do_POST = _serve
        do_PUT = _serve
        do_DELETE = _serve

    return Handler


@contextlib.contextmanager
def _fake_idp(*answers: tuple[int, str, str]) -> Iterator[_Idp]:
    idp = _Idp(list(answers))
    server = ThreadingHTTPServer(("127.0.0.1", 0), _handler(idp))
    idp.url = f"http://127.0.0.1:{server.server_address[1]}"
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield idp
    finally:
        server.shutdown()
        server.server_close()


async def _run(lane: str, op: str, *answers: tuple[int, str, str]) -> tuple[Any, _Idp]:
    """(오류, 가짜 IdP) — 오류는 `_attempt` 가 잡은 것(결과가 있으면 실패다)."""
    _, act = OPS[op]
    with _fake_idp(*answers) as idp:
        async with _client(lane, idp.url) as kc:
            result, err = await _attempt(lane, kc, lambda c: act(c.admin))
    assert err is not None, f"{lane} {op}: 오류 없이 {type(result).__name__} 를 돌려줬다"
    return err, idp


def _reachable_text(err: BaseException) -> str:
    """SDK 오류에서 닿는 글 전부 — 메시지 · `repr` · `args` · 필드, 원인 사슬마다 같은 것, 그리고
    오류 수집기(Sentry Python 기본값)가 찍는 프레임 로컬까지 포함한 traceback."""
    parts: list[str] = []
    for node in [err, *_chain(err)]:
        parts += [str(node), repr(node), *map(repr, node.args)]
        parts += [repr(value) for value in vars(node).values()]
    rendered = traceback.TracebackException.from_exception(err, capture_locals=True).format()
    parts.append("".join(rendered))
    return "\n".join(parts)


def _assert_withheld(cell: str, err: Any, idp: _Idp, status: int) -> None:
    """마지막 admin 요청이 실은 bearer 가 오류의 어디에도 없고, 본문 자리는 고정 문구다. 토큰은
    찍지 않는다."""
    sent = idp.received[-1]
    assert sent in idp.issued, f"{cell}: admin 요청의 bearer 가 그랜트가 낸 토큰이 아니다"
    assert type(err) is _CLASSES.get(status, KeycloakAdminError), f"{cell}: {type(err).__name__}"
    assert err.status_code == status, f"{cell}: 상태 {err.status_code}"
    assert str(err) == f"Keycloak admin error (HTTP {status})", f"{cell}: 메시지가 바뀌었다"
    withheld = err.keycloak_error == WITHHELD
    assert withheld, f"{cell}: keycloak_error 가 고정 문구가 아니다 (***)"
    leaked = sent in _reachable_text(err)
    assert not leaked, f"{cell}: 오류에서 닿는 글에 보낸 bearer 가 있다 (***)"


# --- a) Keycloak 모양 4xx 가 bearer 를 되울린다 ---------------------------------------------

_ECHO = '{"errorMessage":"bad token ' + _SENT + '"}'


@pytest.mark.parametrize("status", [400, 403, 404, 409])
@pytest.mark.parametrize("lane", LANES)
async def test_a_keycloak_shaped_4xx_echoing_the_bearer_is_withheld(lane: str, status: int) -> None:
    err, idp = await _run(lane, "users.get", (status, _JSON, _ECHO))
    _assert_withheld(f"{lane} {status} users.get", err, idp, status)


@pytest.mark.parametrize("op", ["users.create", "users.update", "users.delete", "groups.list"])
@pytest.mark.parametrize("lane", LANES)
async def test_every_facade_shape_withholds_an_echoed_bearer(lane: str, op: str) -> None:
    err, idp = await _run(lane, op, (400, _JSON, _ECHO))
    _assert_withheld(f"{lane} 400 {op}", err, idp, 400)


# --- b) 본문이 JSON 이 아니거나 객체가 아니거나 3xx 여도 ---------------------------------------


@pytest.mark.parametrize("lane", LANES)
async def test_a_5xx_non_json_body_echoing_the_bearer_is_withheld(lane: str) -> None:
    body = "<html><body>upstream rejected Authorization: Bearer " + _SENT + "</body></html>"
    err, idp = await _run(lane, "users.get", (502, "text/html", body))
    _assert_withheld(f"{lane} 502 html", err, idp, 502)


@pytest.mark.parametrize("lane", LANES)
async def test_a_5xx_non_object_json_body_echoing_the_bearer_is_withheld(lane: str) -> None:
    # python-keycloak 은 객체가 아닌 오류 JSON 에서 `TypeError` 로 깨진다 — 경계가 그 호출이 받은
    # 마지막 응답(`Answer`)의 상태와 본문으로 판정하는 길이다.
    err, idp = await _run(lane, "users.get", (500, _JSON, '["bad token ' + _SENT + '"]'))
    _assert_withheld(f"{lane} 500 array", err, idp, 500)


@pytest.mark.parametrize("lane", LANES)
async def test_a_3xx_body_echoing_the_bearer_is_withheld(lane: str) -> None:
    # 파사드의 3xx 는 4xx 와 같은 판정이다(`RedirectionStatus`) — 그 본문도 같은 규칙이다.
    err, idp = await _run(lane, "users.get", (302, _JSON, _ECHO))
    _assert_withheld(f"{lane} 302", err, idp, 302)


# --- 규칙 1: `sent` 는 그 응답을 받은 요청의 bearer ------------------------------------------


@pytest.mark.parametrize("lane", LANES)
async def test_after_a_401_retry_the_retried_requests_bearer_is_compared(lane: str) -> None:
    # python-keycloak 은 401 에 그랜트를 새로 받아 한 번 더 보낸다 — 판정할 본문은 재시도의
    # 응답이고, 그 요청이 실은 것은 새 그랜트의 토큰이다.
    err, idp = await _run(lane, "users.get", (401, _JSON, "{}"), (409, _JSON, _ECHO))
    cell = f"{lane} 401→409"
    assert len(idp.issued) == 2, f"{cell}: 그랜트 {len(idp.issued)}"
    retried = idp.received[-1] == idp.issued[1] != idp.issued[0]
    assert retried, f"{cell}: 재시도가 새 그랜트의 토큰을 싣지 않았다"
    _assert_withheld(cell, err, idp, 409)


# --- e) 대조 — 보낸 bearer 를 품지 않은 본문은 예전 그대로 실린다 ------------------------------


@pytest.mark.parametrize("lane", LANES)
async def test_a_conflict_body_without_the_bearer_is_carried_exactly(lane: str) -> None:
    body = '{"errorMessage":"User exists with same username"}'
    err, _ = await _run(lane, "users.create", (409, _JSON, body))
    assert type(err) is KeycloakConflictError, f"{lane}: {type(err).__name__}"
    assert err.status_code == 409
    assert str(err) == "Keycloak admin error (HTTP 409)"
    assert err.keycloak_error == body


@pytest.mark.parametrize("lane", LANES)
async def test_a_truncated_echo_is_not_the_bearer_and_is_carried(lane: str) -> None:
    # 규칙은 `sent` 전부를 품을 때만이다 — 앞 조각(마지막 글자를 뗀 것)은 `sent` 를 품지 않는다.
    with _fake_idp((404, _JSON, "")) as idp:
        async with _client(lane, idp.url) as kc:
            # 첫 요청으로 이 클라이언트가 실을 토큰을 안다 — 그 토큰의 앞 조각을 다음 본문에 싣는다.
            await _attempt(lane, kc, lambda c: c.admin.users.get("u1"))
            prefix = idp.received[-1][:-1]
            body = '{"errorMessage":"bad token ' + prefix + '"}'
            idp.answers[:] = [(404, _JSON, body)]
            _, err = await _attempt(lane, kc, lambda c: c.admin.users.get("u1"))
    assert type(err) is KeycloakNotFoundError, f"{lane}: {type(err).__name__}"
    same_token = idp.received[-1] == idp.received[0]
    assert same_token, f"{lane}: 두 요청이 같은 토큰을 싣지 않았다"
    carried = err.keycloak_error == body
    assert carried, f"{lane}: 잘린 되울림이 그대로 실리지 않았다 (***)"
