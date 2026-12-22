"""admin 관계 일곱 — 사용자의 realm 역할 매핑(직접 매핑만) 조회 · 부여 · 회수, 사용자의 그룹 ·
가입 · 탈퇴, 그룹 멤버. 날 요청(동사 · 날 요청 대상 · 쿼리 · 본문)으로 잰다, sync · aio 두 레인.

python-keycloak 7.1.1 의 `get_user_groups` · `get_group_members`(그리고 `a_*` 쌍둥이)는 query 에
`first` · `max` 가 **둘 다 없으면** `__fetch_all` 로 모든 페이지를 긁는다(`keycloak_admin.py` 의
`"first" in query or "max" in query` 분기). 파사드는 기본값(0 · 100)도 늘 넘긴다 — 여기서 그것을
요청 하나로 잰다: 가짜 IdP 는 GET 에 `max` 개(첫 쪽이 1000 미만이면)를 돌려주므로, 페이지를 긁으면
요청이 둘 이상이 된다.

`get_user_groups` 는 `briefRepresentation` 을 기본 `True` 로 보낸다 — 파사드는 그것을 명시해
넘긴다(Keycloak 의 이 경로 기본값과 같다 — 그룹의 attributes 는 빠진다). 값의 글은 sync 가
`True`(requests), aio 가 `true`(httpx)다 — 대소문자를 접어 비교한다.

경로의 id 는 `path_segment` 를 지난다(security.md 「Admin path」) — 봉인 표(`ENCODED`) ·
점 조각(`REFUSED`) · UTF-8 이 없는 값(`UNENCODABLE_VALUES`)을 `test_admin_path_segment.py` 에서
가져와 메서드의 id 자리마다(join · leave 는 둘) 잰다.
"""

from __future__ import annotations

import contextlib
import json
import threading
from collections.abc import Callable, Iterator
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import parse_qs

import pytest

from keycloak_sdk.exceptions import KeycloakNotFoundError

from .test_admin_3xx_response import OPS
from .test_admin_grant import LANES, _attempt
from .test_admin_path_segment import (
    ENCODED,
    REFUSED,
    UNENCODABLE_VALUES,
    _client,
    _refusal_problems,
    _unencodable_problems,
)

#: 테스트마다 새 클라이언트를 만든다 — TLS 문맥만 재사용한다(conftest).
pytestmark = pytest.mark.usefixtures("fast_tls")

_TOKEN = "/realms/r/protocol/openid-connect/token"
_GRANT = {"access_token": "at-relations", "token_type": "Bearer", "expires_in": 300}
_USERS = "/admin/realms/r/users/"
_GROUPS = "/admin/realms/r/groups/"
ROLES = [{"id": "ro1", "name": "viewer"}]
_PAGE = {"first": "0", "max": "100"}


@dataclass(frozen=True)
class Relation:
    """(동사, (사용자 조각, 그룹 조각) → 경로, (admin, 사용자 id, 그룹 id) → 호출, 기본 쿼리,
    보낼 JSON 본문 — 없으면 본문을 재지 않는다, id 자리)."""

    verb: str
    path: Callable[[str, str], str]
    act: Callable[[Any, Any, Any], Any]
    query: dict[str, str]
    body: object
    positions: tuple[str, ...]


def _role_mappings(u: str, _g: str) -> str:
    return f"{_USERS}{u}/role-mappings/realm"


def _membership(u: str, g: str) -> str:
    return f"{_USERS}{u}/groups/{g}"


RELATIONS: dict[str, Relation] = {
    "users.realm_roles": Relation(
        "GET", _role_mappings, lambda a, u, _g: a.users.realm_roles(u), {}, None, ("user",)
    ),
    "users.add_realm_roles": Relation(
        "POST",
        _role_mappings,
        lambda a, u, _g: a.users.add_realm_roles(u, ROLES),
        {},
        ROLES,
        ("user",),
    ),
    "users.remove_realm_roles": Relation(
        "DELETE",
        _role_mappings,
        lambda a, u, _g: a.users.remove_realm_roles(u, ROLES),
        {},
        ROLES,
        ("user",),
    ),
    "users.groups": Relation(
        "GET",
        lambda u, _g: f"{_USERS}{u}/groups",
        lambda a, u, _g: a.users.groups(u),
        {**_PAGE, "briefRepresentation": "true"},
        None,
        ("user",),
    ),
    "users.join_group": Relation(
        "PUT", _membership, lambda a, u, g: a.users.join_group(u, g), {}, None, ("user", "group")
    ),
    "users.leave_group": Relation(
        "DELETE",
        _membership,
        lambda a, u, g: a.users.leave_group(u, g),
        {},
        None,
        ("user", "group"),
    ),
    "groups.members": Relation(
        "GET",
        lambda _u, g: f"{_GROUPS}{g}/members",
        lambda a, _u, g: a.groups.members(g),
        dict(_PAGE),
        None,
        ("group",),
    ),
}
#: 쪽을 받는 목록 — (admin, 사용자 id, 그룹 id, first, max) → 호출.
PAGED: dict[str, Callable[[Any, str, str, int, int], Any]] = {
    "users.groups": lambda a, u, _g, f, m: a.users.groups(u, f, m),
    "groups.members": lambda a, _u, g, f, m: a.groups.members(g, f, m),
}
_CRUD = {
    "create",
    "get",
    "search",
    "find_by_username",
    "find_by_client_id",
    "list",
    "update",
    "delete",
}


@dataclass
class _Sent:
    verb: str
    path: str
    query: dict[str, str]
    body: bytes


@dataclass
class _Idp:
    """토큰 엔드포인트는 정상으로, admin 요청은 `status` 로 답한다(기본: GET 은 200 배열, 그 밖은
    204). GET 의 배열은 쿼리의 `max` 개(없으면 1 개)다 — `first` 가 1000 이상이면 빈 배열."""

    status: int | None = None
    url: str = ""
    admin: list[_Sent] = field(default_factory=list)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def seen(self) -> list[_Sent]:
        with self.lock:
            return list(self.admin)


def _items(query: dict[str, str]) -> list[dict[str, str]]:
    if int(query.get("first", "0")) >= 1000:
        return []
    return [{"id": f"x{i}", "name": f"x{i}"} for i in range(int(query.get("max", "1")))]


def _handler(idp: _Idp) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _serve(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            body = self.rfile.read(length) if length else b""
            path, _, raw_query = self.path.partition("?")  # 날 요청 대상 — 디코딩하지 않는다
            query = {k: v[-1] for k, v in parse_qs(raw_query, keep_blank_values=True).items()}
            payload = b""
            if path == _TOKEN:
                status = 200
                payload = json.dumps(_GRANT).encode()
            else:
                with idp.lock:
                    idp.admin.append(_Sent(self.command, path, query, body))
                status = idp.status or (200 if self.command == "GET" else 204)
                if status == 200:
                    payload = json.dumps(_items(query)).encode()
                elif status >= 400:
                    payload = b'{"error":"not found"}'
            self.send_response(status)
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


def _shape(sent: list[_Sent], relation: Relation) -> list[tuple[str, str, dict[str, str], object]]:
    """비교할 꼴 — 쿼리 값은 대소문자를 접고(`True` · `true`), 본문은 재는 메서드만 JSON 으로."""
    return [
        (
            s.verb,
            s.path,
            {k: v.lower() for k, v in s.query.items()},
            json.loads(s.body) if relation.body is not None else None,
        )
        for s in sent
    ]


def test_the_table_is_relation_operations() -> None:
    # CRUD 가 아닌 연산의 전수(이 일곱 + 하위 자원 열다섯)는 `test_admin_subresources.py` 가 잰다.
    relations = {op for op in OPS if op.rpartition(".")[2] not in _CRUD}
    assert relations >= set(RELATIONS)
    assert set(PAGED) == {op for op, r in RELATIONS.items() if r.query}


@pytest.mark.parametrize("method", sorted(RELATIONS))
@pytest.mark.parametrize("lane", LANES)
async def test_a_relation_is_one_request_to_its_path_and_a_404_is_not_found(
    lane: str, method: str
) -> None:
    rel = RELATIONS[method]
    want = [(rel.verb, rel.path("u1", "g1"), rel.query, rel.body)]
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            result, err = await _attempt(lane, kc, lambda c: rel.act(c.admin, "u1", "g1"))
            assert err is None, repr(err)
            assert _shape(idp.seen(), rel) == want, f"{lane} {method}"
            # 읽기는 받은 배열 그대로(쪽 크기 = 보낸 max — 한 쪽만 읽었다), 쓰기는 None.
            if rel.verb == "GET":
                assert result == _items(idp.seen()[0].query)
            else:
                assert result is None

            if method in PAGED:
                page = PAGED[method]
                before = len(idp.seen())
                result, err = await _attempt(lane, kc, lambda c: page(c.admin, "u1", "g1", 5, 7))
                assert err is None, repr(err)
                got = _shape(idp.seen()[before:], rel)
                assert got == [
                    (rel.verb, want[0][1], {**rel.query, "first": "5", "max": "7"}, None)
                ]
                assert result == _items({"first": "5", "max": "7"})

            idp.status = 404
            before = len(idp.seen())
            _result, err = await _attempt(lane, kc, lambda c: rel.act(c.admin, "u1", "g1"))
            assert type(err) is KeycloakNotFoundError, repr(err)
            assert err.status_code == 404
            assert err.keycloak_error == '{"error":"not found"}'
            assert [s.verb for s in idp.seen()[before:]] == [rel.verb]


_POSITIONS = [(m, p) for m, r in sorted(RELATIONS.items()) for p in r.positions]


@pytest.mark.parametrize(("method", "position"), _POSITIONS)
@pytest.mark.parametrize("lane", LANES)
async def test_every_id_is_one_encoded_segment_and_a_dot_segment_is_refused(
    lane: str, method: str, position: str
) -> None:
    rel = RELATIONS[method]

    def call(c: Any, value: Any) -> Any:
        return rel.act(c.admin, *((value, "g1") if position == "user" else ("u1", value)))

    def path(segment: str) -> str:
        return rel.path(*((segment, "g1") if position == "user" else ("u1", segment)))

    encoded: dict[str, Any] = {}
    refused: dict[str, list[str]] = {}
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            for value in ENCODED:
                before = len(idp.seen())
                _result, err = await _attempt(lane, kc, lambda c, v=value: call(c, v))
                encoded[value] = (err, [(s.verb, s.path) for s in idp.seen()[before:]])
            for value in (*REFUSED, *UNENCODABLE_VALUES):
                before = len(idp.seen())
                _result, err = await _attempt(lane, kc, lambda c, v=value: call(c, v))
                sent = [(s.verb, s.path) for s in idp.seen()[before:]]
                check = _refusal_problems if value in REFUSED else _unencodable_problems
                refused[value] = check(err, sent)
    assert encoded == {v: (None, [(rel.verb, path(s))]) for v, s in ENCODED.items()}, lane
    assert refused == {v: [] for v in refused}, lane
