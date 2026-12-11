"""admin 파사드가 호출자 값을 URL 경로에 넣는 열다섯 메서드(get · update · delete 와 users ·
clients · groups · roles(이름) · realms(realm 이름)의 곱) — 값은 정확히 한 경로 조각이다 (묶음 w).

python-keycloak 7.1.1 은 값을 url 패턴에 `str.format` 으로 넣고(인코딩 없음) `urljoin` 으로
붙인다 — `..` 는 거기서 접히고, requests(sync) · httpx(aio)도 점 조각을 푼다. Keycloak 26.6 은
`DELETE /admin/realms/<realm>/` 에 204 로 답하며 realm 을 지운다.

규칙(봉인 — 브리프 rule-path-segment):
  (a) 값 `.` · `..`(정확히 그 문자열)은 admin 요청을 보내기 전에 `KeycloakTransportError`
      (`admin request failed: a path segment cannot be "." or ".."`)로 거부한다 — 사슬 없음
      (값을 인용하는 원인이 없다), python-keycloak 프레임 없음. 토큰 요청은 어느 쪽이든 된다.
  (b) 그 밖의 값은 UTF-8 바이트 중 RFC 3986 unreserved(`A-Z a-z 0-9 - . _ ~`) 밖을 전부
      대문자 `%XX` 로 쓴 한 조각이다. 서버가 받은 **날 요청 대상**(`BaseHTTPRequestHandler.path`
      — 디코딩 · 정규화 전)으로 잰다. 디코딩한 비교는 바로 이 결함을 감춘다.
비교는 날 요청 대상의 첫 `?` 앞(경로)이다 — users.get 의 쿼리(`userProfileMetadata`)는 규칙 밖이다.

칸(값)마다 새 클라이언트를 만들면 칸 하나가 ≈ 0.45 초다(299 칸 ≈ 2 분 — 실측). 그래서 (레인,
메서드)마다 클라이언트 하나로 값을 차례대로 부르고, 호출마다 그 호출이 보낸 admin 요청만 떼어
값 → 판정 표로 단언한다 — 칸의 판정은 그대로 값마다다.

수정 전(실측 main 2c48156a · Windows · Python 3.13.11 · python-keycloak 7.1.1 · requests 2.34.2 ·
httpx 0.28.1): 두 레인 모두 `..` 는 `/admin/realms/r/`(realms 는 `/admin/`), `.` 는 컬렉션
경로로 나갔다. sync 는 `.%2E` · `%2E%2E` 를 `..` 로 디코딩해 보냈고(requests 의
`unquote_unreserved`), `a/b?c#d e%f` 는 `/users/a/b?c` 로 나갔다. aio 는 그 값을 `/users/a/b` 로
(`?` 뒤를 버렸다), 역슬래시 · `.%2E` · `%2E%2E` 는 그대로 보냈다. `;` 는 두 레인 모두 조각 없이
나갔다(`urljoin` 이 떼어 낸다). `é` · `...` 는 두 레인 모두, 역슬래시 값은 sync 만 이미
맞았다(고정).

`test_the_lower_library_sends_an_encoded_segment_unchanged` 는 파사드가 아니라 `raw` 로
python-keycloak 에 이미 인코딩한 조각을 넘겨, 그것이 requests · httpx 를 거쳐 바뀌지 않고
나가는지(`%2F` 는 그대로, `%25` 는 다시 인코딩되지 않고, 아무것도 디코딩되지 않는다) 잰다 —
파사드가 인코딩한 값을 하위 라이브러리에 그대로 맡겨도 되는 근거다(수정 전에도 초록).
"""

from __future__ import annotations

import contextlib
import json
import threading
import uuid
from collections.abc import AsyncIterator, Callable, Iterator, Sequence
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.exceptions import KeycloakTransportError

from .test_admin_3xx_response import OPS
from .test_admin_grant import LANES, _attempt, _chain, _inner_frames

#: 테스트마다 새 클라이언트를 만든다 — TLS 문맥만 재사용한다(conftest).
pytestmark = pytest.mark.usefixtures("fast_tls")

DOT_SEGMENT = 'admin request failed: a path segment cannot be "." or ".."'
_TOKEN = "/realms/r/protocol/openid-connect/token"
_GRANT = {"access_token": "at-path-segment", "token_type": "Bearer", "expires_in": 300}

_USERS = "/admin/realms/r/users/"
_CLIENTS = "/admin/realms/r/clients/"
_GROUPS = "/admin/realms/r/groups/"
_ROLES = "/admin/realms/r/roles/"
_REALMS = "/admin/realms/"

#: 메서드 → (동사, 조각 앞의 경로, 값을 받아 부르는 법). sync · aio 가 같은 이름이다(aio 는
#: 코루틴 — `_attempt` 가 기다린다). update 는 파사드가 받는 가장 작은 representation(`{}`)이다.
METHODS: dict[str, tuple[str, str, Callable[[Any, str], Any]]] = {
    "users.get": ("GET", _USERS, lambda a, v: a.users.get(v)),
    "users.update": ("PUT", _USERS, lambda a, v: a.users.update(v, {})),
    "users.delete": ("DELETE", _USERS, lambda a, v: a.users.delete(v)),
    "clients.get": ("GET", _CLIENTS, lambda a, v: a.clients.get(v)),
    "clients.update": ("PUT", _CLIENTS, lambda a, v: a.clients.update(v, {})),
    "clients.delete": ("DELETE", _CLIENTS, lambda a, v: a.clients.delete(v)),
    "groups.get": ("GET", _GROUPS, lambda a, v: a.groups.get(v)),
    "groups.update": ("PUT", _GROUPS, lambda a, v: a.groups.update(v, {})),
    "groups.delete": ("DELETE", _GROUPS, lambda a, v: a.groups.delete(v)),
    "roles.get": ("GET", _ROLES, lambda a, v: a.roles.get(v)),
    "roles.update": ("PUT", _ROLES, lambda a, v: a.roles.update(v, {})),
    "roles.delete": ("DELETE", _ROLES, lambda a, v: a.roles.delete(v)),
    "realms.get": ("GET", _REALMS, lambda a, v: a.realms.get(v)),
    "realms.update": ("PUT", _REALMS, lambda a, v: a.realms.update(v, {})),
    "realms.delete": ("DELETE", _REALMS, lambda a, v: a.realms.delete(v)),
}

_BACKSLASH = chr(0x5C)
#: 거부할 값 — 정확히 그 두 문자열.
REFUSED = (".", "..")
#: 값 → 기대 조각(봉인 표 그대로). 역슬래시 · é 는 이스케이프를 거치지 않게 `chr` 로 만든다.
ENCODED: dict[str, str] = {
    "a/b?c#d e%f": "a%2Fb%3Fc%23d%20e%25f",
    chr(0xE9): "%C3%A9",
    "x" + _BACKSLASH + ".." + _BACKSLASH + "..": "x%5C..%5C..",
    ".%2E": ".%252E",
    "%2E%2E": "%252E%252E",
    ";": "%3B",
    "...": "...",  # 점 셋은 합법인 조각 — 그대로 나간다
}

_Sent = list[tuple[str, str]]  # (동사, 날 요청 대상)


@dataclass
class _Idp:
    """토큰 엔드포인트는 정상으로, 그 밖의 요청은 GET 200(JSON 객체) · 그 밖 204 로 답하고
    (동사, 날 요청 대상)을 적는다."""

    url: str = ""
    admin: _Sent = field(default_factory=list)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def seen(self) -> _Sent:
        with self.lock:
            return list(self.admin)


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
            payload = b""
            if target.partition("?")[0] == _TOKEN:
                payload = json.dumps(_GRANT).encode()
                self.send_response(200)
            else:
                with idp.lock:
                    idp.admin.append((self.command, target))
                if self.command == "GET":
                    payload = json.dumps({"id": "x", "name": "x", "realm": "x"}).encode()
                    self.send_response(200)
                else:
                    self.send_response(204)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        do_GET = _serve
        do_PUT = _serve
        do_DELETE = _serve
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
async def _client(lane: str, url: str) -> AsyncIterator[Any]:
    cfg = KeycloakConfig(server_url=url, realm="r", client_id="c", client_secret="s")
    if lane == "sync":
        with KeycloakClient.create(cfg) as kc:
            yield kc
    else:
        async with AsyncKeycloakClient.create(cfg) as akc:
            yield akc


async def _outcomes(
    lane: str, values: Sequence[Any], act: Callable[[Any, Any], Any]
) -> dict[Any, tuple[BaseException | None, _Sent]]:
    """값마다 (오류, 그 호출이 보낸 admin 요청) — 클라이언트 하나로 차례대로 부른다."""
    out: dict[Any, tuple[BaseException | None, _Sent]] = {}
    with _fake_idp() as idp:
        async with _client(lane, idp.url) as kc:
            for value in values:
                before = len(idp.seen())
                _result, err = await _attempt(lane, kc, lambda c, v=value: act(c, v))
                out[value] = (err, idp.seen()[before:])
    return out


def _refusal_problems(err: BaseException | None, sent: _Sent) -> list[str]:
    problems = []
    if sent:
        problems.append(f"admin 요청이 나갔다 {sent}")
    if type(err) is not KeycloakTransportError or str(err) != DOT_SEGMENT:
        problems.append(f"오류 {err!r}")
    if err is not None:
        problems += [f"사슬에 {e!r}" for e in _chain(err)]
        problems += [f"traceback 이 {f} 를 지난다" for f in _inner_frames(err)]
    return problems


def test_the_table_is_every_method_that_puts_a_value_into_the_path() -> None:
    # 파사드 전수 표(OPS)에서 get · update · delete 를 뽑는다 — 새 것이 생기면 운다.
    addressed = {op for op in OPS if op.rpartition(".")[2] in {"get", "update", "delete"}}
    assert addressed == set(METHODS)
    assert len(METHODS) == 15


@pytest.mark.parametrize("method", sorted(METHODS))
@pytest.mark.parametrize("lane", LANES)
async def test_a_dot_segment_is_refused_before_any_admin_request(lane: str, method: str) -> None:
    act = METHODS[method][2]
    outcomes = await _outcomes(lane, REFUSED, lambda c, v: act(c.admin, v))
    got = {value: _refusal_problems(err, sent) for value, (err, sent) in outcomes.items()}
    assert got == {value: [] for value in REFUSED}, f"{lane} {method}"


@pytest.mark.parametrize("method", sorted(METHODS))
@pytest.mark.parametrize("lane", LANES)
async def test_any_other_value_is_sent_as_exactly_one_encoded_segment(
    lane: str, method: str
) -> None:
    verb, prefix, act = METHODS[method]
    outcomes = await _outcomes(lane, list(ENCODED), lambda c, v: act(c.admin, v))
    got = {
        value: (repr(err) if err is not None else None, [(m, t.partition("?")[0]) for m, t in sent])
        for value, (err, sent) in outcomes.items()
    }
    want = {value: (None, [(verb, prefix + segment)]) for value, segment in ENCODED.items()}
    wrong = {value: outcomes[value] for value in ENCODED if got[value] != want[value]}
    assert got == want, f"{lane} {method} — 다른 칸이 보낸 것(날 요청 대상): {wrong}"


#: 봉인 표 밖의 값 → 조각. 수정 전 sync 가 보내던 글 그대로다(실측 main 2c48156a — aio 는 NUL 에
#: 「Can't connect to server」였다): 문자열이 아닌 값은 python-keycloak 의 `str.format` 과 같이
#: `format()` 한 글(`_internal/admin_path.py`). 어느 것도 SDK 밖 예외(`UnicodeEncodeError` ·
#: `TypeError`)를 내지 않는다. 짝 있는 서로게이트(U+1F600) · U+FFFD · U+FFFE 는 합법인 UTF-8 이다.
OUTSIDE: dict[object, str] = {
    "a" + chr(0) + "b": "a%00b",
    chr(0x1F600): "%F0%9F%98%80",
    chr(0xFFFD): "%EF%BF%BD",
    chr(0xFFFE): "%EF%BF%BE",
    uuid.UUID(int=1): "00000000-0000-0000-0000-000000000001",
    7: "7",
}

UNENCODABLE = "admin request failed: a path segment has no valid UTF-8 encoding"
#: UTF-8 이 없는 값 — 짝 없는 높은 · 낮은 서로게이트, 짝이 뒤집힌 쌍, 글 끝의 높은 서로게이트.
#: (수정 전: `surrogatepass` 로 `%ED%A0%80` · `%ED%B3%BF` 가 나갔다.)
UNENCODABLE_VALUES = (
    chr(0xD800),
    chr(0xDC00),
    chr(0xDCFF),
    chr(0xDFFF),
    "a" + chr(0xD83D) + "b",
    chr(0xDE00) + chr(0xD83D),
    "x" + chr(0xD83D),
)


def _unencodable_problems(err: BaseException | None, sent: _Sent) -> list[str]:
    problems = []
    if sent:
        problems.append(f"admin 요청이 나갔다 {sent}")
    if type(err) is not KeycloakTransportError or str(err) != UNENCODABLE:
        problems.append(f"오류 {err!r}")
    if err is not None:
        problems += [f"사슬에 {e!r}" for e in _chain(err)]
        problems += [f"traceback 이 {f} 를 지난다" for f in _inner_frames(err)]
    return problems


@pytest.mark.parametrize("method", sorted(METHODS))
@pytest.mark.parametrize("lane", LANES)
async def test_an_unencodable_admin_path_segment_is_refused_before_any_admin_request(
    lane: str, method: str
) -> None:
    act = METHODS[method][2]
    outcomes = await _outcomes(lane, UNENCODABLE_VALUES, lambda c, v: act(c.admin, v))
    got = {v: _unencodable_problems(err, sent) for v, (err, sent) in outcomes.items()}
    assert got == {v: [] for v in UNENCODABLE_VALUES}, f"{lane} {method}"


@pytest.mark.parametrize("method", ["users.delete", "realms.update"])
@pytest.mark.parametrize("lane", LANES)
async def test_a_value_outside_the_table_is_still_one_segment(lane: str, method: str) -> None:
    verb, prefix, act = METHODS[method]
    outcomes = await _outcomes(lane, list(OUTSIDE), lambda c, v: act(c.admin, v))
    got = {
        v: (err, [(m, t.partition("?")[0]) for m, t in sent]) for v, (err, sent) in outcomes.items()
    }
    assert got == {v: (None, [(verb, prefix + s)]) for v, s in OUTSIDE.items()}, f"{lane} {method}"


#: 하위 라이브러리(`raw`)에 이미 인코딩한 조각을 넘긴다 — (sync, aio, 조각 앞의 경로).
_RAW: dict[str, tuple[Callable[[Any, str], Any], Callable[[Any, str], Any], str]] = {
    "get_user": (lambda r, s: r.get_user(s), lambda r, s: r.a_get_user(s), _USERS),
    "delete_realm": (lambda r, s: r.delete_realm(s), lambda r, s: r.a_delete_realm(s), _REALMS),
}


@pytest.mark.parametrize("call", sorted(_RAW))
@pytest.mark.parametrize("lane", LANES)
async def test_the_lower_library_sends_an_encoded_segment_unchanged(lane: str, call: str) -> None:
    sync_act, aio_act, prefix = _RAW[call]
    act = sync_act if lane == "sync" else aio_act
    segments = sorted(set(ENCODED.values()))
    outcomes = await _outcomes(lane, segments, lambda c, s: act(c.admin.raw, s))
    got = {s: (err, [t.partition("?")[0] for _m, t in sent]) for s, (err, sent) in outcomes.items()}
    assert got == {s: (None, [prefix + s]) for s in segments}, f"{lane} {call}"
