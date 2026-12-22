"""admin 하위 자원 열다섯 — 클라이언트 역할(CRUD) · 시크릿, 사용자의 클라이언트 역할 매핑 ·
비밀번호 · 자격 증명 · 세션 · 로그아웃. 날 요청(동사 · 날 요청 대상 · 쿼리 · 본문)으로 잰다, sync ·
aio 두 레인. 경로의 조각 둘은 `test_admin_path_segment.py` 의 봉인 표로 자리마다 잰다.

**빈 목록 규칙**(실측 Keycloak 26.6): `DELETE …/role-mappings/…` 는 본문 `[]` 이면 아무것도 지우지
않지만 `null` · 빈 본문 · 본문 없음이면 그 경로(realm · 그 클라이언트)의 매핑을 **전부**
지운다(204). 그래서 역할 매핑 쓰기 넷(realm · client 의 add · remove)의 빈 목록은 글자 그대로
`[]` 로 나가야 하고, `None` 은 토큰 그랜트도 요청도 없이
`KeycloakTransportError("role list is null")` 다(전에는 python-keycloak 이
`[null]` 로 감싸 보냈다 — 실측 sync · aio).

**비밀**: `reset_password` 의 비밀번호와 `get_secret` · `regenerate_secret` 의 값은 오류의 메시지 ·
`repr` · `args` · 원인 사슬에 없다. ⚠️ `KeycloakAdminError.keycloak_error` 는 서버 본문 그대로다 —
본문이 비밀번호를 되울리면 거기 있다. `users.create` 와 같은 판정이고(보낸 bearer 만 가린다 —
`test_admin_body_withheld.py`), 여기서는 둘이 같다는 것만 잰다.
"""

from __future__ import annotations

import contextlib
import json
import threading
from collections.abc import Callable, Iterator
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import pytest

from keycloak_sdk.exceptions import (
    KeycloakAdminError,
    KeycloakConflictError,
    KeycloakForbiddenError,
    KeycloakNotFoundError,
    KeycloakTransportError,
)

from .test_admin_3xx_response import OPS
from .test_admin_grant import LANES, _attempt, _chain, _inner_frames
from .test_admin_path_segment import (
    ENCODED,
    REFUSED,
    UNENCODABLE_VALUES,
    _client,
    _refusal_problems,
    _unencodable_problems,
)
from .test_admin_relations import _CRUD, RELATIONS

#: 테스트마다 새 클라이언트를 만든다 — TLS 문맥만 재사용한다(conftest).
pytestmark = pytest.mark.usefixtures("fast_tls")

_TOKEN = "/realms/r/protocol/openid-connect/token"
_GRANT = {"access_token": "at-subresources", "token_type": "Bearer", "expires_in": 300}
_USERS = "/admin/realms/r/users/"
_CLIENTS = "/admin/realms/r/clients/"
#: 가짜임이 드러나는 값 — 사전 단어의 나열이다.
FAKE_PASSWORD = "not-a-real-password-canary"
FAKE_SECRET = "not-a-real-client-secret-canary"
ROLE = {"id": "cr1", "name": "viewer"}
ROLES = [ROLE]
_LIST = [{"id": "x1"}, {"id": "x2"}]
_CREDENTIAL = {"type": "secret", "value": FAKE_SECRET}
UNUSABLE = "Keycloak admin API returned an unusable response (TypeError)"
NULL_ROLES = "role list is null"


@dataclass(frozen=True)
class Op:
    """(동사, (첫 조각, 둘째 조각) → 경로, (admin, 첫 값, 둘째 값) → 호출, 성공 상태, 성공 본문 =
    호출의 결과 — None 이면 본문 없음, 기본 쿼리, 보낼 JSON 본문 — None 이면 본문 없음, 조각 수)."""

    verb: str
    path: Callable[[str, str], str]
    act: Callable[[Any, Any, Any], Any]
    status: int
    result: object = None
    query: str = ""
    body: object = None
    segments: int = 1


def _roles(c: str, _r: str) -> str:
    return f"{_CLIENTS}{c}/roles"


def _role(c: str, r: str) -> str:
    return f"{_CLIENTS}{c}/roles/{r}"


def _secret(c: str, _x: str) -> str:
    return f"{_CLIENTS}{c}/client-secret"


def _mapping(u: str, c: str) -> str:
    return f"{_USERS}{u}/role-mappings/clients/{c}"


def _user(tail: str) -> Callable[[str, str], str]:
    return lambda u, _x: f"{_USERS}{u}/{tail}"


_RENAME = {"id": "cr1", "name": "renamed"}
_NEW_PASSWORD = {"type": "password", "value": FAKE_PASSWORD, "temporary": False}

SUBRESOURCES: dict[str, Op] = {
    # 쿼리의 글은 sync 가 `True`(requests), aio 가 `true`(httpx) — 대소문자를 접어 비교한다.
    "clients.roles": Op(
        "GET",
        _roles,
        lambda a, c, _r: a.clients.roles(c),
        200,
        _LIST,
        query="briefrepresentation=true",
    ),
    "clients.get_role": Op(
        "GET", _role, lambda a, c, r: a.clients.get_role(c, r), 200, ROLE, segments=2
    ),
    "clients.create_role": Op(
        "POST", _roles, lambda a, c, _r: a.clients.create_role(c, ROLE), 201, body=ROLE
    ),
    # 경로는 지금 이름, 본문은 새 이름 — 합치면 이름 바꾸기가 되지 않는다.
    "clients.update_role": Op(
        "PUT",
        _role,
        lambda a, c, r: a.clients.update_role(c, r, _RENAME),
        204,
        body=_RENAME,
        segments=2,
    ),
    "clients.delete_role": Op(
        "DELETE", _role, lambda a, c, r: a.clients.delete_role(c, r), 204, segments=2
    ),
    "clients.get_secret": Op(
        "GET", _secret, lambda a, c, _x: a.clients.get_secret(c), 200, _CREDENTIAL
    ),
    "clients.regenerate_secret": Op(
        "POST", _secret, lambda a, c, _x: a.clients.regenerate_secret(c), 200, _CREDENTIAL
    ),
    "users.client_roles": Op(
        "GET", _mapping, lambda a, u, c: a.users.client_roles(u, c), 200, _LIST, segments=2
    ),
    "users.add_client_roles": Op(
        "POST",
        _mapping,
        lambda a, u, c: a.users.add_client_roles(u, c, ROLES),
        204,
        body=ROLES,
        segments=2,
    ),
    "users.remove_client_roles": Op(
        "DELETE",
        _mapping,
        lambda a, u, c: a.users.remove_client_roles(u, c, ROLES),
        204,
        body=ROLES,
        segments=2,
    ),
    "users.reset_password": Op(
        "PUT",
        _user("reset-password"),
        lambda a, u, _x: a.users.reset_password(u, FAKE_PASSWORD, False),
        204,
        body=_NEW_PASSWORD,
    ),
    "users.credentials": Op(
        "GET", _user("credentials"), lambda a, u, _x: a.users.credentials(u), 200, _LIST
    ),
    "users.delete_credential": Op(
        "DELETE",
        lambda u, c: f"{_USERS}{u}/credentials/{c}",
        lambda a, u, c: a.users.delete_credential(u, c),
        204,
        segments=2,
    ),
    "users.sessions": Op(
        "GET", _user("sessions"), lambda a, u, _x: a.users.sessions(u), 200, _LIST
    ),
    "users.logout": Op("POST", _user("logout"), lambda a, u, _x: a.users.logout(u), 204),
}

#: 역할 매핑 쓰기 넷 → (동사, 경로, (admin, 역할 목록) → 호출).
ROLE_WRITES: dict[str, tuple[str, str, Callable[[Any, Any], Any]]] = {
    "users.add_realm_roles": (
        "POST",
        f"{_USERS}u1/role-mappings/realm",
        lambda a, roles: a.users.add_realm_roles("u1", roles),
    ),
    "users.remove_realm_roles": (
        "DELETE",
        f"{_USERS}u1/role-mappings/realm",
        lambda a, roles: a.users.remove_realm_roles("u1", roles),
    ),
    "users.add_client_roles": (
        "POST",
        f"{_USERS}u1/role-mappings/clients/c1",
        lambda a, roles: a.users.add_client_roles("u1", "c1", roles),
    ),
    "users.remove_client_roles": (
        "DELETE",
        f"{_USERS}u1/role-mappings/clients/c1",
        lambda a, roles: a.users.remove_client_roles("u1", "c1", roles),
    ),
}


@dataclass(frozen=True)
class _Sent:
    verb: str
    target: str  # 날 요청 대상 — 디코딩 · 정규화하지 않는다
    body: bytes
    length: str | None  # 받은 `Content-Length` 그대로

    @property
    def path(self) -> str:
        return self.target.partition("?")[0]


@dataclass
class _Idp:
    """토큰 엔드포인트는 정상으로, admin 요청은 `status` · `payload` 로 답한다. 201 에는
    `location` 을 싣는다."""

    status: int = 204
    payload: bytes = b""
    location: str = ""
    url: str = ""
    grants: int = 0
    admin: list[_Sent] = field(default_factory=list)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def answer(self, status: int, value: object = None) -> None:
        with self.lock:
            self.status = status
            self.payload = b"" if value is None else json.dumps(value).encode()
            self.admin.clear()

    def seen(self) -> list[_Sent]:
        with self.lock:
            return list(self.admin)


def _handler(idp: _Idp) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _serve(self) -> None:
            length = self.headers.get("Content-Length")
            body = self.rfile.read(int(length)) if length else b""
            with idp.lock:
                if self.path == _TOKEN:
                    idp.grants += 1
                    status, payload = 200, json.dumps(_GRANT).encode()
                else:
                    idp.admin.append(_Sent(self.command, self.path, body, length))
                    status, payload = idp.status, idp.payload
            self.send_response(status)
            if status == 201:
                self.send_header("Location", idp.location or f"{idp.url}/admin/realms/r/created")
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        do_GET = _serve
        do_POST = _serve
        do_PUT = _serve
        do_DELETE = _serve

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


def test_the_tables_are_every_operation_that_is_not_crud() -> None:
    # 파사드 전수 표(OPS)에서 CRUD 가 아닌 연산 = 관계 일곱 + 하위 자원 열다섯 — 새 것이면 운다.
    others = {op for op in OPS if op.rpartition(".")[2] not in _CRUD}
    assert others == set(RELATIONS) | set(SUBRESOURCES)
    assert set(RELATIONS).isdisjoint(SUBRESOURCES)
    assert len(SUBRESOURCES) == 15


@pytest.mark.parametrize("method", sorted(SUBRESOURCES))
@pytest.mark.parametrize("lane", LANES)
async def test_a_call_is_one_request_and_its_status_picks_the_error(lane: str, method: str) -> None:
    op = SUBRESOURCES[method]
    path = op.path("a1", "b1")
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            idp.answer(op.status, op.result)
            result, err = await _attempt(lane, kc, lambda c: op.act(c.admin, "a1", "b1"))
            assert err is None, repr(err)
            assert result == op.result
            (sent,) = idp.seen()
            got_path, _, query = sent.target.partition("?")
            assert (sent.verb, got_path, query.lower()) == (op.verb, path, op.query)
            if op.body is not None:
                assert json.loads(sent.body) == op.body
            else:
                # 본문 없는 요청 — 본문이 없는 POST 는 길이 0 을 선언한다(두 레인 같다).
                assert sent.body == b""
                if op.verb == "POST":
                    assert sent.length == "0"

            for status, kind in (
                (403, KeycloakForbiddenError),
                (404, KeycloakNotFoundError),
                (409, KeycloakConflictError),
                (400, KeycloakAdminError),
            ):
                idp.answer(status, {"error": "refused"})
                _result, err = await _attempt(lane, kc, lambda c: op.act(c.admin, "a1", "b1"))
                assert type(err) is kind, f"{status}: {err!r}"
                assert (err.status_code, err.keycloak_error) == (status, '{"error": "refused"}')
                assert [s.verb for s in idp.seen()] == [op.verb]


_POSITIONS = [(m, i) for m, op in sorted(SUBRESOURCES.items()) for i in range(op.segments)]


@pytest.mark.parametrize(("method", "position"), _POSITIONS)
@pytest.mark.parametrize("lane", LANES)
async def test_every_value_is_one_encoded_segment_and_a_dot_segment_is_refused(
    lane: str, method: str, position: int
) -> None:
    op = SUBRESOURCES[method]

    def placed(value: Any) -> tuple[Any, Any]:
        return (value, "b1") if position == 0 else ("a1", value)

    encoded: dict[str, Any] = {}
    refused: dict[str, list[str]] = {}
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            for value in (*REFUSED, *UNENCODABLE_VALUES):
                idp.answer(op.status, op.result)
                _r, err = await _attempt(lane, kc, lambda c, v=value: op.act(c.admin, *placed(v)))
                check = _refusal_problems if value in REFUSED else _unencodable_problems
                refused[value] = check(err, [(s.verb, s.path) for s in idp.seen()])
            assert idp.grants == 0, "거부는 토큰 그랜트보다 앞이다"
            for value in ENCODED:
                idp.answer(op.status, op.result)
                _r, err = await _attempt(lane, kc, lambda c, v=value: op.act(c.admin, *placed(v)))
                encoded[value] = (err, [(s.verb, s.path) for s in idp.seen()])
    want = {v: (None, [(op.verb, op.path(*placed(s)))]) for v, s in ENCODED.items()}
    assert encoded == want, lane
    assert refused == {v: [] for v in refused}, lane


# --- 빈 목록 규칙 ---------------------------------------------------------------------------


@pytest.mark.parametrize("method", sorted(ROLE_WRITES))
@pytest.mark.parametrize("lane", LANES)
async def test_an_empty_role_list_is_sent_as_an_empty_array(lane: str, method: str) -> None:
    verb, path, act = ROLE_WRITES[method]
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            result, err = await _attempt(lane, kc, lambda c: act(c.admin, []))
    assert (result, err) == (None, None)
    assert idp.seen() == [_Sent(verb, path, b"[]", "2")]


@pytest.mark.parametrize("method", sorted(ROLE_WRITES))
@pytest.mark.parametrize("lane", LANES)
async def test_a_null_role_list_is_refused_before_any_request(lane: str, method: str) -> None:
    act = ROLE_WRITES[method][2]
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            _result, err = await _attempt(lane, kc, lambda c: act(c.admin, None))
    assert (idp.grants, idp.seen()) == (0, [])
    assert type(err) is KeycloakTransportError, repr(err)
    assert str(err) == NULL_ROLES
    assert (_chain(err), _inner_frames(err)) == ([], [])


# --- 역할 만들기의 Location ------------------------------------------------------------------


@pytest.mark.parametrize("tail", ["a%2Fb%20role", "a/b", "viewer?x=1#f"])
@pytest.mark.parametrize("lane", LANES)
async def test_create_role_returns_none_whatever_name_the_location_ends_with(
    lane: str, tail: str
) -> None:
    with _fake_idp() as idp:
        idp.answer(201)
        idp.location = f"{idp.url}{_CLIENTS}c1/roles/{tail}"
        async with _client(lane, idp.url) as kc:
            result, err = await _attempt(
                lane, kc, lambda c: c.admin.clients.create_role("c1", {"name": "a/b role"})
            )
    assert (result, err) == (None, None)
    assert [json.loads(s.body) for s in idp.seen()] == [{"name": "a/b role"}]


# --- 쓸 수 없는 2xx 본문 ----------------------------------------------------------------------

_READS = sorted(m for m, op in SUBRESOURCES.items() if op.result is not None)


@pytest.mark.parametrize("lane", LANES)
async def test_a_read_uses_only_a_body_of_its_shape(lane: str) -> None:
    # 목록은 객체의 배열, 나머지는 객체 — 규칙과 전 칸은 `test_admin_rest_charset.py` 가 잰다.
    wrong: dict[str, str] = {}
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            for method in _READS:
                op = SUBRESOURCES[method]
                other = b"{}" if isinstance(op.result, list) else b"[]"
                for payload in (b"", b"null", b"not json", b"[null]", b"[{}", other):
                    idp.answer(200)
                    idp.payload = payload
                    result, err = await _attempt(
                        lane, kc, lambda c, op=op: op.act(c.admin, "a1", "b1")
                    )
                    if (type(err), str(err), _chain(err) if err else None) != (
                        KeycloakTransportError,
                        UNUSABLE,
                        [],
                    ):
                        wrong[f"{method} {payload!r}"] = f"{result!r} · {err!r}"
    assert len(_READS) == 7
    assert wrong == {}, lane


# --- 비밀 -----------------------------------------------------------------------------------


def _said(err: BaseException) -> str:
    """오류가 스스로 말하는 글 — 메시지 · `repr` · `args`, 사슬마다 필드까지."""
    chain = _chain(err)
    parts = [t for e in (err, *chain) for t in (str(e), repr(e), repr(e.args))]
    return "\n".join([*parts, *(repr(vars(e)) for e in chain)])


_POLICY = {
    "error": "invalidPasswordMinLengthMessage",
    "error_description": "Invalid password: minimum length 8.",
}


@pytest.mark.parametrize("lane", LANES)
async def test_a_refused_password_is_not_in_the_error(lane: str) -> None:
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            idp.answer(400, _POLICY)
            _r, err = await _attempt(
                lane, kc, lambda c: c.admin.users.reset_password("u1", FAKE_PASSWORD, True)
            )
    assert json.loads(idp.seen()[0].body) == {**_NEW_PASSWORD, "temporary": True}
    assert type(err) is KeycloakAdminError and err.status_code == 400, repr(err)
    assert json.loads(err.keycloak_error) == _POLICY
    assert FAKE_PASSWORD not in _said(err) + repr(vars(err))


@pytest.mark.parametrize("lane", LANES)
async def test_an_echoed_password_is_not_in_the_message_or_the_chain(lane: str) -> None:
    # `keycloak_error`(서버 본문 그대로)는 여기서 빼고 `users.create` 와 같다는 것만 잰다 — 머리말.
    echo = {"error": f"cannot store {FAKE_PASSWORD}"}
    credential = {"type": "password", "value": FAKE_PASSWORD}
    errors = []
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            for act in (
                lambda c: c.admin.users.reset_password("u1", FAKE_PASSWORD, False),
                lambda c: c.admin.users.create({"username": "u", "credentials": [credential]}),
            ):
                idp.answer(500, echo)
                errors.append((await _attempt(lane, kc, act))[1])
    for err in errors:
        assert type(err) is KeycloakAdminError and err.status_code == 500, repr(err)
        assert FAKE_PASSWORD not in _said(err)
    reset, created = errors
    assert (str(reset), reset.keycloak_error) == (str(created), created.keycloak_error)


@pytest.mark.parametrize("method", ["clients.get_secret", "clients.regenerate_secret"])
@pytest.mark.parametrize("lane", LANES)
async def test_a_truncated_secret_body_is_not_in_the_error(lane: str, method: str) -> None:
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            idp.answer(200)
            idp.payload = b'{"type":"secret","value":"' + FAKE_SECRET.encode() + b'"'
            result, err = await _attempt(
                lane, kc, lambda c: SUBRESOURCES[method].act(c.admin, "c1", "")
            )
    assert result is None
    assert (type(err), str(err)) == (KeycloakTransportError, UNUSABLE)
    assert _chain(err) == []
    assert FAKE_SECRET not in _said(err) + repr(vars(err))
