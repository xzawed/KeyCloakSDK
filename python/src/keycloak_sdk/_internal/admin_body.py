"""admin REST 응답 본문의 끝을 정한다 — 오류 본문은 상한까지, 파사드 쓰기의 2xx 는
읽지 않는다(sync·aio).

⚠️ **상류는 본문을 통째로 읽는다.** python-keycloak 의 `raw_*` 는 `stream` 없이 보내므로
requests 가 `r.content` 로, aio 는 httpx `send` 가 `aread()` 로 본문 전체를 읽은 뒤에야
결과를 본다. 수정 전 실측(2026-10-25, `tests/unit/test_admin_response_body.py` 를 수정 전
코드에 — sync·aio 같다): 파사드 쓰기 열다섯의 2xx + 64 MiB 를 서버가 끝까지 썼고, 201 뒤
멈춘 서버 앞에서 create 가 읽기 타임아웃 끝에 `KeycloakTransportError`(4,008~4,019 ms)
였고, 404 + 64 MiB 는 `keycloak_error` 에 67,108,864 자를 실었다(호출 하나 최대
134~201 MB).

**어디에 거는가.** admin REST 세션 둘(`connection._s` · `connection.async_s`)의 `send` —
`token_cap.py` 가 그랜트 세션에 거는 자리와 같은 자리, 같은 방식(스트리밍으로 받아 상태를
본 뒤 읽을 만큼만 읽는다)이다. 설치와 재설치는 `admin_guard.py` 가 요청마다 맡는다.

- 상태 3xx 이상: 원문을 상한 + 1 까지 받아 **여기서** 푼다(`token_cap._decoder` — 하위
  디코더의 상한에 기대지 않는다). 상한을 넘으면 상한에서 자르고, 압축 스트림이 끝나면 그
  뒤의 꼬리를 읽지 않고 — 둘 다 연결을 버린다.
  python-keycloak 은 상태로 오류를 고르므로(`raise_error_from_response`) 잘린 본문이
  분류를 바꾸지 않는다 — JSON 해석이 실패하면 메시지가 본문 바이트일 뿐이다.
- 파사드 쓰기가 표시한(`no_body`) 요청의 2xx: 읽지 않고 닫는다. 본문이 이미 끝난 응답
  (길이 0 · 204 · 304)은 읽어서 연결을 풀에 돌려준다 — 닫으면 다시 쓸 연결을 버린다
  (urllib3·httpcore 는 끝을 읽어야 연결을 돌려준다).
- 그 밖(성공 본문 · `raw` 로 부른 메서드의 2xx): 원문 그대로 다 읽고 **풀지 않는다** — 성공
  본문에는 상한이 없으므로(목록은 정당하게 크다) 압축을 풀면 증폭이 묶이지 않는다(gzip 65 KB →
  64 MiB, 호출 하나 최대 137~148 MB — 등록부 python-admin-gzip-unbounded). 그래도 압축되어 온
  2xx 는 파사드에서 `_utf8_json` 의 거부(`not json`)이고 `raw` 호출자는 원문 바이트를 받는다.
- 파사드 호출(`facade` — `admin/_translate.call`·`aio/admin/_translate.acall` 이 건다)이 받은
  3xx 는 결과가 아니다: 오류 응답과 똑같이 정리한 뒤 python-keycloak 에 넘기지 않고
  `RedirectionStatus` 를 던진다 — 경계가 그 상태의 `KeycloakAdminError` 로 새로 만든다
  (`_not_a_result`). `raw` 로 부른 메서드와 저수준 `raw_*` 는 3xx 응답을 지금처럼 받는다.
  그 밖의 응답은 python-keycloak 에 넘기되 그 호출의 `Answer` 에 적는다 — python-keycloak 이
  오류 응답을 쓰지 못하고 깨지면 경계가 그 상태로 판정한다.
- 파사드 호출이 받은 2xx 의 JSON 은 미디어 타입이 `application/json` 일 때만, 선언된 charset 과
  무관하게 엄격한 UTF-8 로만 읽는다(`_utf8_json` — 등록부 ruby-admin-rest-charset 의 python 짝).
  파사드 **목록** 읽기(`Answer.shape` 가 `"list"`)는 그 JSON 의 최상위가 배열이고 원소가 모두
  JSON 객체일 때만, **get**(`"object"`)은 그 호출의 첫 2xx 의 최상위가 JSON 객체일 때만 쓴다 —
  같은 호출의 뒤 2xx(`get_group` 이 읽는 하위 그룹 페이지)는 목록이다. 아니면(쓸 수 없는 본문까지)
  `UnusableBody` 다(등록부 admin-list-element-shape-divergent · python-admin-get-not-json-wording).

요청의 `Accept-Encoding` 은 `identity` 다(ruby · .NET 처럼 압축을 청하지 않는다 — 성공 본문을
풀지 않으므로). ⚠️ `stream=True` 로 온 요청(호출자가 스스로 읽는다)은 손대지 않는다. 셋 다
요청을 보낸 때부터 그 요청의 타임아웃 안에 읽는다(`deadline.py`).

sync 는 응답이 소켓에서 읽히는 바이트도 묶는다(`wire.py`) — 오류 본문 상한 + 틀 몫을
요청 전에 걸고, 상태가 「상한 없는 성공 본문」이면 그 예산을 푼다(`exchange` 의
`lift`). 그래서 머리 블록·1xx 는 어느 응답이든 묶이고, 오류 응답의 청크 틀·트레일러는
그 본문 상한 곁에서 묶인다. 성공 본문은 바이트로 묶지 않는다 — 목록은 정당하게 크고,
틀만 따로 세어도 같은 바이트를 본문으로 보내면 그만이다.
"""

from __future__ import annotations

import contextlib
import json
from collections.abc import Awaitable, Callable, Coroutine, Iterator
from contextvars import ContextVar
from typing import Any, Literal

import httpx
import requests

from .bearer import sent_tokens
from .deadline import reader, request_seconds, seconds, within
from .json_text import is_json_media_type
from .token_cap import (
    _CHUNK,
    TOKEN_RESPONSE_MAX_BYTES,
    ResponseRefused,
    _decoder,
    _Ended,
)
from .wire import FRAMING_ALLOWANCE_BYTES, exchange

#: 오류 본문의 상한 — 토큰 응답 상한을 빌린다(python-keycloak 은 오류 본문을 메시지로만 쓴다).
ADMIN_ERROR_BODY_MAX_BYTES = TOKEN_RESPONSE_MAX_BYTES
#: sync 응답 하나가 소켓에서 읽혀도 되는 바이트 — 상태를 보기 전과 오류 응답(`wire.py`). 상한 없는
#: 성공 본문이면 풀린다.
_WIRE_BUDGET = ADMIN_ERROR_BODY_MAX_BYTES + FRAMING_ALLOWANCE_BYTES
#: admin 요청이 청하는 content-coding — 없다. 성공 본문은 풀지 않는다(위 모듈 설명).
_IDENTITY = "identity"

#: 파사드의 쓰기 호출이 성공 본문을 읽지 않음을 표시한다 — `no_body` 만 건다. ⚠️ 응답
#: 모양(201 · PUT 의 답)으로 가르지 않는다: `raw` 로 부르는 python-keycloak 메서드가 그
#: 본문을 결합한다(`create_client_authz_resource` 는 201 본문,
#: `update_client_management_permissions` 는 PUT 의 200 본문).
_NO_BODY: ContextVar[bool] = ContextVar("kcsdk_admin_no_body", default=False)
#: 파사드 호출이 보낸 요청임을 표시하고 그 호출의 `Answer` 를 쥔다 — `facade` 만 건다. 그 요청의
#: 3xx 는 결과가 아니다(`_not_a_result`). `raw` 로 부른 메서드와 저수준 `raw_*` 에는 표시가 없다.
_FACADE: ContextVar[Answer | None] = ContextVar("kcsdk_admin_facade", default=None)

_SyncSend = Callable[..., requests.Response]
_AsyncSend = Callable[..., Awaitable[httpx.Response]]
_Inflate = Callable[[bytes, int], bytes]


class RedirectionStatus(Exception):
    """파사드 요청이 받은 3xx — 경계(`admin/_translate.admin_failure`)가 그 상태의
    `KeycloakAdminError` 로 새로 만드는 신호. 세션 안에서 나므로 python-keycloak 의 `raw_*` 가
    `KeycloakConnectionError` 의 원인으로 감싼다(`token_cap.ResponseRefused` 와 같은 길)."""

    def __init__(self, status: int, body: bytes) -> None:
        super().__init__(f"HTTP {status}")
        self.status = status
        self.body = body


#: 파사드 읽기가 쓰는 2xx JSON 의 최상위 모양 — 목록 읽기는 객체의 배열, get 은 객체.
Shape = Literal["list", "object"]


class UnusableBody(Exception):
    """파사드 읽기(목록 · get)가 받은 2xx 를 쓸 수 없다는 신호(`RedirectionStatus` 처럼 오류가
    아니다) — 경계(`admin/_translate.call`)가 하나의 `KeycloakTransportError(UNUSABLE_BODY)` 로
    새로 만든다(원인 · 문맥 없이). 본문을 싣지 않는다.

    ⚠️ `ValueError` 가 아니다 — python-keycloak 의 `raise_error_from_response` 는
    `response.json()` 의 `ValueError` 를 잡아 본문 바이트를 결과로 돌려줬고, `get_realm_roles` 의
    `__fetch_all` 은 그것을 목록으로 늘려(`results.extend`) `not json` 을 정수 목록으로
    돌려줬다(실측 main 66ff862a — 최상위 `null` · `{}` 는 `[]`, 문자열은 글자 목록). 이 신호는
    python-keycloak 을 그대로 지나 판정을 그 내부 구현에 기대지 않는다 — get 의 문구가 메서드마다
    python-keycloak 이 깨진 자리를 따라 갈렸다(`get_group` 만 `(AttributeError)` ·
    `(JSONDecodeError)`, 실측 main 9ae5b6e6)."""


class Answer:
    """파사드 호출이 받은 **마지막** admin 응답 — 상태와, 400 이상이면 상한 안의 본문.

    python-keycloak 이 오류 응답을 쓰지 못하고 깨지면 그 실패에는 상태가 없다 —
    `raise_error_from_response` 는 오류 본문을 `response.json()["message"]` 로 읽고 `KeyError` ·
    `ValueError` 만 잡아, JSON 이 객체가 아니면 `TypeError`, 아주 깊이 중첩되면 `RecursionError` 로
    깨진다. 경계(`admin/_translate.admin_failure`)가 이것으로 그 상태의 오류를 만든다.

    ⚠️ 오류 응답을 세션에서 가로채지 않는다 — python-keycloak 의 401 재시도(그랜트를 새로 받고 한
    번 더 보낸다)가 그 응답을 봐야 한다. 그래서 마지막 것만 둔다: 재시도가 받은 응답이 앞의 401 을
    덮는다(재시도의 2xx 를 못 쓴 실패를 앞의 401 로 보고하지 않는다). 성공 본문은 담지 않는다.

    `bearers` 는 그 마지막 응답을 받은 **요청**이 `Authorization` 에 실은 bearer 토큰이다(3xx 도) —
    경계가 오류 본문이 그것을 되울렸는지 본다(`admin/_translate.by_status`). 나중에 연결의 토큰을
    다시 읽은 값이 아니다: 그 사이 갱신(401 재시도 · 다른 호출자의 토큰 세터)이면 다른 토큰을
    견준다."""

    __slots__ = ("bearers", "body", "created", "shape", "status")

    def __init__(self, *, shape: Shape | None = None) -> None:
        self.status: int | None = None
        self.body = b""
        self.bearers: tuple[str, ...] = ()
        #: 마지막 2xx 의 (`Location` — 없으면 None, 그 요청의 URL). create 가 id 를 여기서 읽는다
        #: (`admin/_translate.create_call` — python-keycloak 이 읽은 값이 아니다).
        self.created: tuple[str | None, str] | None = None
        #: 파사드 읽기의 호출이면 그 2xx 가 가져야 할 최상위 모양 — 아니면 쓰지 않는다
        #: (`_utf8_json`). get 의 `"object"` 는 첫 2xx 뒤 `"list"` 가 된다(`_not_a_result`).
        self.shape = shape


@contextlib.contextmanager
def no_body() -> Iterator[None]:
    """이 블록 안의 admin 요청은 성공 본문을 읽지 않는다 — 파사드의 쓰기 호출(create 는
    `Location` 을, update·delete 는 상태만 쓴다)."""
    token = _NO_BODY.set(True)
    try:
        yield
    finally:
        _NO_BODY.reset(token)


@contextlib.contextmanager
def facade(answer: Answer) -> Iterator[None]:
    """이 블록 안의 admin 요청은 파사드 호출의 것이다 — 3xx 를 결과로 넘기지 않고, 그 밖의 응답은
    `answer` 에 적는다(`_not_a_result`)."""
    token = _FACADE.set(answer)
    try:
        yield
    finally:
        _FACADE.reset(token)


def _not_a_result(response: requests.Response | httpx.Response, bearers: tuple[str, ...]) -> None:
    """파사드 요청의 3xx 는 결과가 아니다 — 오류 응답과 똑같이 정리된(본문은 상한까지 읽은) 뒤
    그 상태와 본문으로 `RedirectionStatus` 를 던진다. 4xx 처럼 상태가 클래스를 정한다.

    ⚠️ python-keycloak 에 넘기면 둘로 샜다(실측 2026-11-13 `tests/unit/test_admin_3xx_response.py`
    — 300 · 302 · 399, sync · aio 같다): `get_group` 은 400 이상만 오류로 봐 3xx 의 JSON 객체를
    그룹으로 돌려줬고, 목록 다섯은 `raise_error_from_response` 가 배열 본문의
    `response.json()["message"]` 에서 `TypeError` 로 깨져 상태 없는
    `KeycloakTransportError` 였다.

    그 밖의 응답은 그 호출의 `Answer` 에 적는다(성공 본문은 담지 않는다 — 목록은 정당하게 크다).
    2xx 는 `Location` 과 그 요청의 URL 도 적고 — create 의 id 는 거기서 읽는다 — 그 JSON 을
    `application/json` 의 엄격한 UTF-8 로만 읽게 한다(`_utf8_json`).

    ⚠️ 파사드 **읽기**(`no_body` 표시가 없다)의 204 는 결과가 아니다 — 204 는 내용을 담을 수 없어
    (RFC 9110 §15.3.5) JSON 텍스트가 없다. python-keycloak 의 `raise_error_from_response` 는 204 를
    본문을 보기 전에 `{}` 로 돌려줬다(`get_user` 가 `{}` — 실측 93fd208d, sync · aio). 그 상태만 200
    으로 넘겨 빈 2xx 본문과 같은 길(`_utf8_json` 의 거부 → 그 호출의 `not json` 오류)을 타게 한다.
    파사드 쓰기의 204 는 결과다(update · delete 가 그것을 기대한다).

    `bearers` 는 그 요청이 실은 bearer 토큰(`bearer.sent_tokens`)이다 — 어느 응답이든(3xx 도) 그
    호출의 `Answer` 에 둔다."""
    answer = _FACADE.get()
    if answer is None:
        return
    answer.bearers = bearers
    status = response.status_code
    if 300 <= status < 400:
        raise RedirectionStatus(status, response.content)
    answer.status = status
    answer.body = response.content if status >= 400 else b""
    if status < 300:
        answer.created = (response.headers.get("location"), str(response.url))
        response.json = _utf8_json(  # type: ignore[method-assign]
            response.content, response.headers.get("content-type"), shape=answer.shape
        )
        if answer.shape == "object":
            # get 의 객체는 그 호출의 **첫** 2xx 뿐이다 — 뒤의 2xx 는 python-keycloak 이 같은 호출
            # 안에서 더 읽는 목록이다(`get_group` → `get_group_children` 의 `__fetch_all` 페이지들).
            # 2xx 만 센다: 재시도가 대신하는 401 은 객체 읽기를 쓰지 않는다.
            answer.shape = "list"
        if status == 204 and not _NO_BODY.get():
            response.status_code = 200


def _utf8_json(
    content: bytes, content_type: str | None, *, shape: Shape | None = None
) -> Callable[..., Any]:
    """파사드 2xx 의 `response.json` 자리에 둘 것 — 미디어 타입이 `application/json` 일 때만 본문을
    엄격한 UTF-8 로 풀어 JSON 으로 읽는다. 선언된 charset 도, 바이트에서 짐작한 인코딩도 쓰지
    않는다(RFC 8259 §8.1 — 닫힌 생태계 밖의 JSON 은 UTF-8 이어야 한다, §11 — `application/json` 의
    charset 은 효과가 없다).

    미디어 타입은 토큰 응답과 **같은** 판정이다(`json_text.is_json_media_type` — 같은 값: requests ·
    httpx 의 `headers.get` 이 Content-Type 줄 전부를 `", "` 로 잇는다). 그것을 본문보다 먼저 본다 —
    `text/plain` · `application/problem+json` · `application/jsonx` · 쉼표를 품은 값 · 헤더 없음은
    본문이 완전한 JSON 이어도 쓰지 않는다. 빈 본문 · 공백만인 본문은 JSON 텍스트가 아니다(RFC 8259
    §2 — `json.loads` 가 거부한다). 예전에는 미디어 타입을 보지 않아 그 다섯이 쓰였다(실측 main
    f43ec4f5 — `tests/unit/test_admin_rest_charset.py`, sync · aio 같다).

    UTF-8 이 아니거나 미디어 타입이 다르면 JSON 이 아닌 본문과 **같은** 실패(`json.JSONDecodeError`
    — `ValueError`, 본문을 싣지 않는다)다:
    python-keycloak 은 `raise_error_from_response` 에서 그것을 잡아 본문 바이트를 돌려주고
    (목록 · `get_user` 는 그 뒤 `TypeError`), `get_group` 은 그대로 낸다 — 경계는 어느 쪽이든
    본문이 `not json` 일 때와 같은 오류다(`admin/_translate.admin_failure`).

    예전에는 sync 가 charset 을 따랐고(requests `json()` — `charset=utf-16` 의 UTF-8 `[]` 가
    「unusable response (TypeError)」, `charset=utf-16le` 의 UTF-16LE 가 `[]`, `iso-8859-1` 이
    `é` 를 `Ã©` 로, 잘못된 바이트를 U+FFFD 로), aio 는 짐작했다(httpx `json()` 이
    `json.loads(bytes)` — BOM 없는 UTF-16 · 앞머리 BOM 을 읽었다). 실측 main f8b514c6,
    `tests/unit/test_admin_rest_charset.py`.

    파사드 읽기(`shape`)는 그 위에 모양을 본다 — 쓸 수 없는 본문(위의 실패 · `RecursionError`)이거나
    최상위가 그 모양이 아니면(목록: 배열이 아니거나 원소 하나라도 JSON 객체(dict)가 아니다 · get:
    객체가 아니다) `UnusableBody` 다. 예전에는 원소를 보지 않아 `[null]` · `[1]` · `["…"]` ·
    `[true]` · `[[]]` 를 users.search · roles.list · realms.list 가 돌려줬고, groups.list ·
    find_by_client_id 는 python-keycloak 의 `AttributeError` 로 다른 문구였다(실측 main 66ff862a,
    sync · aio 같다). get 은 모양을 보지 않아 groups.get 이 객체가 아닌 최상위에 `(AttributeError)`,
    `not json` 에 `(JSONDecodeError)` 였다(실측 main 9ae5b6e6)."""

    json_media = is_json_media_type(content_type)

    def strict(**kwargs: Any) -> Any:
        if not json_media:
            raise json.JSONDecodeError("admin response Content-Type is not application/json", "", 0)
        try:
            text: str | None = content.decode("utf-8")
        except UnicodeDecodeError:
            text = None
        # ⚠️ 실패는 `except` 밖에서 낸다 — `UnicodeDecodeError.object` 가 본문 전체를 쥔다.
        if text is None:
            raise json.JSONDecodeError("admin response body is not UTF-8", "", 0)
        return json.loads(text, **kwargs)

    def shaped(**kwargs: Any) -> Any:
        try:
            value = strict(**kwargs)
        except (ValueError, RecursionError):
            value = None  # 쓸 수 없는 본문 — `null` 처럼 어느 모양도 아니다
        # ⚠️ 신호는 `except` 밖에서 낸다 — 디코더 오류(`JSONDecodeError.doc`)가 본문 전체를 쥔다.
        if not _has_shape(value, shape):
            raise UnusableBody
        return value

    return strict if shape is None else shaped


def _has_shape(value: object, shape: Shape | None) -> bool:
    """`value`(읽은 JSON)의 최상위가 `shape` 인가 — 목록은 JSON 객체만 담은 배열, get 은 객체."""
    if shape == "object":
        return isinstance(value, dict)
    return isinstance(value, list) and all(isinstance(item, dict) for item in value)


def _ended(status: int, length: str | None) -> bool:
    """본문이 이미 끝났는가 — 읽어도 기다리지 않고 연결을 풀에 돌려준다."""
    return status in (204, 304) or length == "0"


def _error_decoder(codings: list[str]) -> tuple[_Inflate, _Ended | None]:
    """오류 본문을 상한 안에서 푸는 함수와 그 압축 스트림의 끝을 묻는 함수. 묶어서 풀 수 없는
    압축(둘 이상 겹침)은 풀지 않고 원문을 센다 — 토큰 응답과 달리 거부하지 않는다(답의 상태가
    결과다)."""
    try:
        return _decoder(codings, "admin error response")
    except ResponseRefused:
        return (lambda data, limit: data[:limit]), None


def _cut(body: bytearray, inflate: _Inflate, data: bytes) -> bool:
    """원문 조각 하나를 상한 + 1 까지 풀어 쌓는다 — 상한을 넘었으면 참(호출자가 자르고 멈춘다)."""
    body += inflate(data, ADMIN_ERROR_BODY_MAX_BYTES + 1 - len(body))
    return len(body) > ADMIN_ERROR_BODY_MAX_BYTES


def _read_error(response: requests.Response, check: Callable[[], None]) -> tuple[bytes, bool]:
    """오류 본문을 원문으로 상한 + 1 까지 읽어 푼다 — (본문, 연결을 버리나). 압축 스트림이
    끝나면 거기서 멈춘다: 그 뒤의 꼬리는 읽지 않고 연결을 버린다 — 안 그러면 상한과 무관하게
    꼬리를 끝까지 읽었고(gzip 멤버 뒤 2 MiB), 멤버 뒤 멈춘 서버 앞에서는 다 받은 오류가 읽기
    타임아웃 끝에 `KeycloakTransportError` 가 됐다(실측 — main 도 같았다).

    ⚠️ 와 있는 만큼만 받는다(`deadline.reader` — urllib3 의 `read1`) — `read(amt)` 는 청크
    본문에서 `amt` 를 다 채울 때까지 다음 청크를 기다려, 멤버가 이미 와 있어도 멈춘 서버 앞에서
    끝을 보지 못했다(실측). 읽기마다 앞뒤로 마감(`check`)을 본다."""
    inflate, ended = _error_decoder(response.headers.get("content-encoding", "").split(","))
    read = reader(response, check)
    body = bytearray()
    while data := read(
        min(_CHUNK, ADMIN_ERROR_BODY_MAX_BYTES + 1 - len(body)), decode_content=False
    ):
        if _cut(body, inflate, data):
            return bytes(body[:ADMIN_ERROR_BODY_MAX_BYTES]), True
        if ended is not None and ended():
            return bytes(body), True
    return bytes(body), False


def bounded_send(send: _SyncSend) -> _SyncSend:
    """requests `Session.send` 를 감싼다 — 스트리밍으로 받아 상태를 보고 읽을 만큼만 읽는다."""

    def bounded(request: requests.PreparedRequest, **kwargs: Any) -> requests.Response:
        if kwargs.get("stream"):
            return send(request, **kwargs)
        request.headers["Accept-Encoding"] = _IDENTITY
        with exchange(seconds(kwargs.get("timeout")), _WIRE_BUDGET) as (check, lift):
            response = send(request, **{**kwargs, "stream": True})
            try:
                if response.status_code >= 300:
                    body, drop = _read_error(response, check)
                    if drop:
                        response.close()  # 나머지를 읽지 않고 연결째 버린다
                elif _NO_BODY.get() and not _ended(
                    response.status_code, response.headers.get("content-length")
                ):
                    response.close()  # 쓰지 않는 본문 — 읽지 않고 연결째 버린다
                    body = b""
                else:
                    lift()  # 성공 본문에는 바이트 상한이 없다(목록은 정당하게 크다)
                    body = _loaded(response, check)
            except BaseException:
                response.close()
                raise
        # requests 가 `content` 에서 하는 일 그대로다 — 읽은 본문을 응답에 둔다.
        response._content = body
        response._content_consumed = True
        _not_a_result(response, sent_tokens([request.headers.get("Authorization")]))
        return response

    return bounded


def _loaded(response: requests.Response, check: Callable[[], None]) -> bytes:
    """끝까지 원문 그대로 읽는다 — 풀지 않는다(상한 없는 본문의 압축은 증폭이다), 와 있는
    만큼씩 읽기마다 앞뒤로 마감(`check`)을 본다. 성공 본문에는 상한이 없다(목록은 정당하게 크다)."""
    read = reader(response, check)
    body = bytearray()
    while data := read(_CHUNK, decode_content=False):
        body += data
    return bytes(body)


async def _aread_error(response: httpx.Response) -> bytes:
    """sync `_read_error` 와 같다 — 연결을 버릴지는 아래 `aclose` 가 스트림의 상태로 정한다."""
    inflate, ended = _error_decoder(
        response.headers.get_list("content-encoding", split_commas=True)
    )
    body = bytearray()
    async for data in response.aiter_raw():
        if _cut(body, inflate, data):
            return bytes(body[:ADMIN_ERROR_BODY_MAX_BYTES])
        if ended is not None and ended():
            break
    return bytes(body)


def abounded_send(send: _AsyncSend) -> Callable[..., Coroutine[Any, Any, httpx.Response]]:
    """httpx `AsyncClient.send` 를 감싼다 — sync 와 같다."""

    async def bounded(
        request: httpx.Request, *, stream: bool = False, **kwargs: Any
    ) -> httpx.Response:
        if stream:
            return await send(request, stream=True, **kwargs)
        request.headers["Accept-Encoding"] = _IDENTITY

        async def exchange() -> httpx.Response:
            response = await send(request, stream=True, **kwargs)
            try:
                if response.status_code >= 300:
                    body = await _aread_error(response)
                elif _NO_BODY.get() and not _ended(
                    response.status_code, response.headers.get("content-length")
                ):
                    body = b""  # 쓰지 않는 본문 — 아래 닫기가 읽지 않고 연결째 버린다
                else:
                    # 성공 본문: 원문 그대로 끝까지(`aread()` 는 푼다 — sync `_loaded` 와 같다).
                    raw = bytearray()
                    async for data in response.aiter_raw():
                        raw += data
                    body = bytes(raw)
            except BaseException:
                await response.aclose()
                raise
            # 끝까지 읽었으면 연결을 풀에 돌려주고, 아니면(상한을 넘음 · 읽지 않음) 연결째 버린다.
            await response.aclose()
            response._content = body
            return response

        response = await within(request_seconds(request), exchange(), request)
        _not_a_result(response, sent_tokens(request.headers.get_list("authorization")))
        return response

    return bounded
