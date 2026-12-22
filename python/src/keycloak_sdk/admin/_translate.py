"""python-keycloak 예외 → SDK 예외 경계 변환.

리소스 파사드(4.2~4.4)는 `KeycloakAdmin`을 호출할 때 항상 `call(...)`로 감싼다 —
`keycloak.exceptions.*`(python-keycloak) 타입이 공개 API에 노출되지 않도록 여기서
`KeycloakAdminError` 계층(및 하위 `KeycloakTransportError`)으로 변환한다.

⚠️ **원본 예외를 원인으로 달지 않는다** — python-keycloak 은 거기에 응답 본문을 싣고(admin 의
토큰 그랜트가 받은 토큰·되돌린 `client_secret` 까지), 형식이 틀린 응답에는 본문을 인용한
`TypeError` 를 던진다. 규칙과 실측은 `_internal/lower.py`.
"""

from __future__ import annotations

import json
import re
from collections.abc import Callable, Iterable
from typing import TypeVar, cast
from urllib.parse import urljoin, urlsplit

from keycloak.exceptions import KeycloakError

from .._internal.admin_body import Answer, RedirectionStatus, UnusableBody, facade, no_body
from .._internal.admin_grant import grant_code, is_grant_failure
from .._internal.lower import (
    grant_failure,
    is_lower_failure,
    refused_body,
    summarize,
    transport_failure,
)
from ..exceptions import (
    KeycloakAdminError,
    KeycloakAuthError,
    KeycloakConfigError,
    KeycloakConflictError,
    KeycloakForbiddenError,
    KeycloakNotFoundError,
    KeycloakTransportError,
)

T = TypeVar("T")

#: 파사드 읽기(목록 · get)가 그 2xx 를 쓸 수 없을 때의 하나뿐인 문구(`list_call` · `get_call`) —
#: users.search · groups.list · users.get 이 본문 `not json` 에 이미 내던 그것이다(실측 main
#: 66ff862a · 9ae5b6e6 — groups.get 만 `(JSONDecodeError)` · `(AttributeError)` 였다).
UNUSABLE_BODY = "Keycloak admin API returned an unusable response (TypeError)"

#: 보낼 representation 을 JSON 으로 쓸 수 없을 때의 문구 — node 의
#: `UNENCODABLE_BODY`(`node/src/admin/http.ts`)와 같다.
UNENCODABLE_BODY = "admin request failed: the request body could not be encoded as JSON"


def encodable(rep: object) -> None:
    """보낼 representation 을 python-keycloak 과 **같은 인코더**로 먼저 써 본다 —
    쓰기 열 메서드가 모두 `data=json.dumps(payload)`(기본 설정)다. 못 쓰면(set ·
    bytes · 문자열이 아닌 키 · 순환 · 지나친 중첩, 사용자 정의 컨테이너의 실패까지)
    토큰 그랜트도 요청도 없이 `KeycloakTransportError(UNENCODABLE_BODY)` 다.

    ⚠️ 하나는 그 인코더보다 엄격하다 — `allow_nan=False`. 기본 설정은 NaN · ±Infinity 를
    JSON 이 아닌 토큰 `NaN`·`Infinity`·`-Infinity` 로 써서 그대로 보냈다(수정 전 실측 — 등록부
    admin-unencodable-body-residuals, 문구는 자매 언어와 같다). 짝 없는 서로게이트는 `\\ud800`
    이스케이프로 충실히 쓰므로 받는다.

    예전에는 python-keycloak 안에서 난 그 `TypeError` 를 경계가 「쓸 수 없는 응답」
    으로 분류해, 나가지도 않은 요청을 「Keycloak admin API returned an unusable
    response (TypeError)」라고 했다(등록부
    `python-admin-unencodable-body-message-false`). 원본은 `call` 과 같이 `except`
    **밖에서** 버린다 — 사슬로 닿지 않는다. 쓰기 파사드는 `write_call` 전에, aio 는
    코루틴을 만들기 전에 이것을 부른다.

    ⚠️ 본문은 두 번 인코딩된다(여기와 python-keycloak). 순회에 부작용이 있는 사용자 정의
    컨테이너는 그것을 두 번 겪는다(Grok 레그 — 정상 dict · list 에는 부작용이 없다). 넓은
    `except` 는 일부러다: 사용자 정의 컨테이너의 임의 예외도 SDK 오류로 남긴다."""
    try:
        json.dumps(rep, allow_nan=False)
    except Exception:
        unencodable = True
    else:
        unencodable = False
    if unencodable:
        raise KeycloakTransportError(UNENCODABLE_BODY)


#: 역할 매핑에 `None` 을 넘겼을 때의 문구 — 아홉 언어가 같다.
NULL_ROLES = "role list is null"


def role_list(roles: object) -> None:
    """역할 매핑 쓰기 넷(realm · client 의 add · remove)의 본문을 요청 전에 본다 — `None` 이면
    토큰 그랜트도 요청도 없이 `KeycloakTransportError(NULL_ROLES)`, 그 밖은 `encodable` 그대로다.

    ⚠️ Keycloak 26.6 의 `DELETE …/role-mappings/…` 는 본문이 `null` 이거나 없으면 그 경로(realm · 그
    클라이언트)의 매핑을 **전부** 지운다(204 — 실측). 빈 목록은 글자 그대로 `[]` 로
    나가 아무것도 지우지 않는다.
    python-keycloak 은 목록이 아닌 값을 한 원소로 감싸므로 전에는 `None` 이 `[null]` 로 나갔다."""
    if roles is None:
        raise KeycloakTransportError(NULL_ROLES)
    encodable(roles)


def translate(
    exc: KeycloakError, sent: Iterable[str] = ()
) -> KeycloakAdminError | KeycloakTransportError:
    """`KeycloakError`를 HTTP 상태 코드에 따라 SDK 예외로 매핑한다.

    `response_code`가 없으면(네트워크/전송 계층 실패 — HTTP 응답 자체를 못 받음)
    `KeycloakTransportError`로, 있으면 상태별(`404`→NotFound, `409`→Conflict,
    `403`→Forbidden, 그 외→일반 `KeycloakAdminError`)로 변환한다. `response_body`는
    가능하면 문자열로 보존한다.

    ⚠️ **이 함수는 던지지 않는다** — `call`·`acall` 이 `except` **안에서** 부르므로, 여기서 난
    예외는 SDK 타입이 아닌 채로 새고 그 `__context__` 가 응답 본문을 쥔 python-keycloak 오류다.
    예전의 엄격한 `body.decode()` 가 UTF-8 이 아닌 오류 본문에서 바로 그렇게 raw
    `UnicodeDecodeError` 를 냈다(실측: 0xFF · UTF-8 로 인코딩한 서로게이트 ED A0 80, sync·aio).
    풀 수 없는 바이트는 버리지도 바꾸지도 않고 `\\xff` 처럼 이스케이프로 남긴다.

    ⚠️ admin **자체 토큰 그랜트**의 실패는 여기 오지 않는다 — `admin_failure` 가 auth 레인과
    같은 판정으로 먼저 가른다(`grant_failure`). 여기 오는 것은 admin REST 응답의 오류(리소스의
    401 포함)이고 본문을 싣는다.

    `sent` 는 그 응답을 받은 요청이 실은 bearer 토큰이다(`by_status`).
    """
    status = getattr(exc, "response_code", None)
    if status is None:
        return transport_failure(exc)
    return by_status(status, getattr(exc, "response_body", None), sent)


#: 오류 본문이 그 요청이 보낸 bearer 를 되울릴 때 `keycloak_error` 에 대신 싣는 문구 — 아홉 언어가
#: 같다(등록부 error-message-surface-unspecified 의 서버 본문 갈래).
WITHHELD = "response body withheld"


def by_status(status: int, body: object, sent: Iterable[str] = ()) -> KeycloakAdminError:
    """상태로 고른 admin 오류(`translate` 의 매핑) — 본문은 그대로 문자열로 싣는다. 파사드
    요청이 받은 3xx(`_internal/admin_body.py` 의 `RedirectionStatus`)도 이것으로 4xx 와 같은
    판정을 받는다.

    ⚠️ 그 문자열이 `sent`(그 응답을 받은 요청이 `Authorization: Bearer` 로 실은 토큰 —
    `admin_body.Answer.bearers`) 가운데 비어 있지 않은 것 하나라도 대소문자를 가린 부분 문자열로
    품으면 본문 대신 `WITHHELD` 를 싣는다 — 받은 토큰을 되울리는 서버 · 프록시의 오류 페이지가
    그것을 `keycloak_error` 로 소비자의 로그에 옮겼다. 메시지 · 원인(`lower.summarize`)은 본문을
    싣지 않으므로 그대로다. 접근자 언어라 CR · LF 규칙은 없다(메시지 언어 .NET · Go · Node 만).
    그 밖의 본문은 예전 그대로다."""
    body_str: str | None
    if isinstance(body, (bytes, bytearray)):
        body_str = body.decode("utf-8", "backslashreplace")
    else:
        body_str = str(body) if body else None
    if body_str is not None and any(token and token in body_str for token in sent):
        body_str = WITHHELD
    if status == 404:
        return KeycloakNotFoundError(status, body_str)
    if status == 409:
        return KeycloakConflictError(status, body_str)
    if status == 403:
        return KeycloakForbiddenError(status, body_str)
    return KeycloakAdminError(status, body_str)


def admin_failure(
    exc: BaseException, answer: Answer | None = None
) -> KeycloakAdminError | KeycloakTransportError | KeycloakAuthError:
    """`is_lower_failure` 인 실패의 분류.

    admin **자체 토큰 그랜트**의 실패(`_internal/admin_grant.py` 가 표시한 것)는 auth 레인과
    같은 판정이다(`grant_failure` — 끝까지 온 응답이면 `KeycloakAuthError`, 상한 초과·연결
    실패는 `KeycloakTransportError`). 그랜트 응답을 python-keycloak 이 못 쓴 실패와
    `access_token`·`expires_in` 을 못 쓰는 응답은 여기 오기 전에 그 모듈이 같은 판정의
    `KeycloakAuthError` 로 거부한다(`refused_grant`).

    그 밖의 `KeycloakError`(admin REST 응답)는 `translate` 그대로다. python-keycloak 이 admin
    REST 응답을 못 쓴 실패(`TypeError`·`KeyError`·`RecursionError`)에는 HTTP 상태가 없다 — 그
    호출이 받은 마지막 응답(`answer`, `_internal/admin_body.py`)이 400 이상이면 그 상태의 오류다
    (`by_status`): python-keycloak 이 깨진 자리가 그 오류 본문의 해석이다(JSON 이 객체가 아니면
    `["message"]` 에서 — 예전에는 상태 없는 전송 오류였다, 등록부
    `python-admin-list-error-array-body`). 2xx 를 못 쓴 것은 이 경계의 규칙대로 전송 쪽이다.
    예전에는 raw 로 새어 본문을 인용했다.

    파사드 요청이 받은 3xx 는 python-keycloak 에 닿지 않는다 — 세션이 던진 `RedirectionStatus`
    (`raw_*` 가 감싼 원인)를 그 상태의 오류로 새로 만든다(`by_status` — 4xx 와 같은 판정).

    셋 다 그 호출이 받은 마지막 응답의 요청이 실은 bearer(`answer.bearers`)를 본문과 견준다 —
    python-keycloak 이 던진 오류의 본문도 그 마지막 응답의 것이다(401 재시도면 재시도의 응답).
    """
    if is_grant_failure(exc):
        return grant_failure(exc, grant_code(exc))
    refused = refused_body(exc)
    if refused is not None:
        return refused
    sent = () if answer is None else answer.bearers
    signal = exc.__cause__
    if isinstance(signal, RedirectionStatus):
        return by_status(signal.status, signal.body, sent)
    if isinstance(exc, KeycloakError):
        return translate(exc, sent)
    if answer is not None and answer.status is not None and answer.status >= 400:
        return by_status(answer.status, answer.body, sent)
    return KeycloakTransportError(
        f"Keycloak admin API returned an unusable response ({type(exc).__name__})"
    )


def refused_grant(exc: KeycloakAuthError) -> KeycloakAuthError:
    """admin 자체 그랜트의 응답 검사(`_internal/admin_grant.py`)나 보낼 bearer 검사
    (`_internal/admin_guard.py`)가 python-keycloak **안에서** 던진 거부를 같은 타입·메시지로 새로
    만든다.

    원본은 그 안쪽 프레임(거부된 응답·이전 refresh token·보낼 요청 본문)을 traceback 으로 쥐고,
    `Refresh token expired` 폴백에서 났으면 python-keycloak 의 `except` 안이라 `__context__` 가 그
    400(응답 본문)이다 — 호출자는 원본을 버리고 이것을 `except` **밖에서** 던진다."""
    return KeycloakAuthError(str(exc), exc.error)


def refused_send(exc: BaseException) -> KeycloakAuthError | KeycloakTransportError | None:
    """보내는 순간의 거부(`_internal/admin_guard.py` — REST 세션의 `send`)면 같은
    타입·메시지로 새로 만든다, 아니면 `None`. 거부는 둘이다 — 규칙 밖의 bearer
    (`KeycloakAuthError`)와 그 토큰을 실을 요청 URL(`KeycloakTransportError`).

    그 거부는 세션 안에서 나므로 python-keycloak 의 `raw_*` 가 `KeycloakConnectionError("Can't
    connect to server")` 의 원인으로 감싼다 — 그대로 두면 거부가 연결 실패로 보고된다. 세션 안에서
    `KeycloakAuthError`·`KeycloakTransportError` 를 던지는 자리는 그 검사뿐이다. 원본은 요청
    헤더를 쥔 requests·httpx 프레임을 지나왔으므로 사슬로 달지 않는다(호출자가 `except` 밖에서
    던진다)."""
    signal = exc.__cause__
    if isinstance(signal, KeycloakAuthError):
        return refused_grant(signal)
    if isinstance(signal, KeycloakTransportError):
        return KeycloakTransportError(str(signal))
    return None


def refused_guard(exc: KeycloakConfigError) -> KeycloakConfigError:
    """요청 직전에 살아 있는 연결을 무장하지 못한 거부(`_internal/admin_guard.py`)를 새로 만든다 —
    python-keycloak 의 admin 메서드 프레임 안(보낼 representation 을 쥔다)에서 났기 때문이다."""
    return KeycloakConfigError(str(exc))


def write_call(fn: Callable[[], T], answer: Answer | None = None) -> T:
    """`call` 과 같되 성공 응답의 본문을 읽지 않는다(`_internal/admin_body.py`) — 파사드의
    쓰기 호출(create 는 `Location` 을, update·delete 는 상태만 쓴다). 오류 응답의 본문은
    상한까지 그대로 실린다."""
    with no_body():
        return call(fn, answer)


#: id 없음 — `Location` 없는 201 에 users · clients 가 내던 그 오류의 문구(python-keycloak 의
#: `KeyError` 를 경계가 옮긴 것). id 를 읽지 못한 create 는 모두 이것이다.
NO_CREATED_ID = "Keycloak admin API returned an unusable response (KeyError)"


def create_call(fn: Callable[[], object], client_rep: object = None) -> str:
    """파사드 create — `fn`(python-keycloak 의 create)을 `write_call` 로 부르되, id 는
    python-keycloak 이 읽은 값이 아니라 그 호출이 받은 2xx 의 `Location` 이 이름하는 것이다
    (`created_id` · 등록부 admin-create-relative-location) — 돌려주는 값은 `created_value`
    (등록부 admin-created-id-encoding-divergent). `client_rep` 는 clients 의 create 만 넘기는 보낸
    표현이다(users · groups 는 넘기지 않는다). python-keycloak 은 `Location`
    원문의 마지막 `/` 뒤를 읽어 상대 값을 풀지 않았고, 쿼리 · 조각을 id 에 남겼고, 다른 컬렉션의
    id 도 받았으며, 없거나 `/` 가 없으면 `KeyError` · `ValueError` 로 깨졌다(`create_group` 은
    없으면 None).

    id 가 없으면 `KeycloakTransportError(NO_CREATED_ID)` 다. python-keycloak 이 그 2xx 의
    `Location` 을 읽지 못해 깨진 실패도 같은 판정을 받는다 — 그 둘(없음 · `/` 없음)은 이
    규칙에서도 id 가 없다. 2xx 를 받지 않은 호출(목 · 요청을 보내지 않는 소비자 재정의)은 `fn` 이
    돌려준 값 그대로다."""
    answer = Answer()
    returned: object = None
    unreadable = False
    try:
        returned = write_call(fn, answer)
    except KeycloakTransportError:
        if answer.created is None:
            raise
        unreadable = True  # 그 2xx 를 python-keycloak 이 읽지 못했다 — 오류는 `except` 밖에서
    return created_from(answer, returned, unreadable, client_rep)


def created_from(
    answer: Answer, returned: object, unreadable: bool, client_rep: object = None
) -> str:
    """`create_call` · aio `acreate_call` 의 판정 — 그 호출이 받은 2xx 가 있으면 그 `Location` 이
    이름하는 id(`unreadable` — python-keycloak 이 그것을 읽지 못했다 — 면 없음)의 돌려줄 값
    (`created_value`), 없으면 `returned` 그대로."""
    if answer.created is None:
        return cast(str, returned)
    location, sent_to = answer.created
    created = None if unreadable else created_id(location, sent_to)
    if created is None:
        raise KeycloakTransportError(NO_CREATED_ID)
    return created_value(created, client_rep)


def created_value(segment: str, client_rep: object = None) -> str:
    """`created_id` 가 고른 조각(아직 인코딩된)으로 create 가 돌려줄 id — 여덟 SDK 가 같은
    규칙이다(PHP 의 create 는 아무것도 돌려주지 않는다). clients 의 create 가 보낸 표현
    (`client_rep`)의 `id` 가 비지 않은 문자열이면 그것이다: Keycloak 은 보낸 클라이언트 id 를
    그대로 저장하고, `Location` 은 유효한 `%XX` 는 둔 채 나머지를 인코딩하므로(`a%2e?` →
    `a%2e%3F`) 보낸 값만 정확하다. users · groups 는 보낸 `id` 를 보지 않는다 — Keycloak 은 users
    에 보낸 id 를 400 으로 거부하고 groups 에서는 이동으로 읽어 어느 쪽도 저장하지 않는다. 그 밖은
    조각을 UTF-8 퍼센트 디코딩한 값이다(`percent_decoded`) — 디코딩되지 않으면 조각 그대로(예전
    값 · 새 실패는 없다). 응답 검사는 모두 `created_id` 의 것 그대로다."""
    sent = client_rep.get("id") if isinstance(client_rep, dict) else None
    if isinstance(sent, str) and sent:
        return sent
    decoded = percent_decoded(segment)
    return segment if decoded is None else decoded


_HEX_PAIR = re.compile(r"[0-9A-Fa-f]{2}")


def percent_decoded(segment: str) -> str | None:
    """엄격한 퍼센트 디코딩 — `%` 마다 16진 두 자리(대소문자 무관)가 따라와 한 바이트가 되고, 그
    밖은 그대로다(`+` 도 `+`). 그 바이트가 UTF-8 이어야 한다(지나치게 긴 꼴 · 서로게이트는 아니다).
    아니면 None. `urllib.parse.unquote` 는 잘못된 `%` 를 남기고 성공하므로 쓰지 않는다."""
    out = bytearray()
    i = 0
    while i < len(segment):
        if segment[i] != "%":
            out += segment[i].encode("utf-8", "surrogatepass")
            i += 1
            continue
        pair = segment[i + 1 : i + 3]
        if not _HEX_PAIR.fullmatch(pair):
            return None
        out.append(int(pair, 16))
        i += 3
    try:
        return out.decode("utf-8")
    except UnicodeDecodeError:
        return None


def created_id(location: str | None, sent_to: str) -> str | None:
    """create 의 2xx 가 이름하는 id 조각 — 여덟 SDK 가 같은 규칙이다(돌려줄 값은 `created_value`).
    `Location` 값(앞뒤 SP · HTAB 를 뗀)을 create 를 보낸 URL 에 대해 풀고(RFC 9110 §10.2.2 —
    상대 값도 · `urljoin`), 풀린 경로(여기서는 디코딩하지 않고 · 끝 `/` 하나는 무시)의 마지막
    조각이다 — 그 앞 조각은 보낸 컬렉션이어야 한다. 쿼리 · 조각은 id 가 아니다. 없거나 비었거나
    풀리지 않는 값, 그 컬렉션의 id 를 이름하지 않는 경로(다른 컬렉션의 id 도)는 None."""
    value = (location or "").strip(" \t")
    if not value:
        return None
    try:
        path = urlsplit(urljoin(sent_to, value)).path
    except ValueError:  # 닫히지 않은 IPv6 대괄호 같은 것 — 풀리지 않는다
        return None
    collection, id_ = _last_segments(path)
    if not id_ or collection != _last_segments(urlsplit(sent_to).path)[1]:
        return None
    return id_


def _last_segments(path: str) -> tuple[str | None, str]:
    """URL 경로의 마지막 두 조각(끝 `/` 하나는 무시) — 조각이 하나뿐이면 앞의 것은 None."""
    segments = path.removesuffix("/").split("/")
    return (segments[-2] if len(segments) > 1 else None), segments[-1]


def list_call(fn: Callable[[], T]) -> T:
    """파사드 목록 읽기 — `call` 과 같되 그 호출이 받은 2xx 는 JSON 객체의 배열일 때만 쓴다
    (`_internal/admin_body._utf8_json`). 쓸 수 없는 본문 · 배열이 아닌 최상위 · 객체가 아닌
    원소는 모두 `KeycloakTransportError(UNUSABLE_BODY)` 하나다 — 원인도 문맥도 달지 않는다
    (`call`)."""
    return call(fn, Answer(shape="list"))


def get_call(fn: Callable[[], T]) -> T:
    """파사드 get — `list_call` 과 같되 첫 2xx 는 최상위가 JSON 객체일 때만 쓴다(같은 호출의 뒤
    2xx — `get_group` 의 하위 그룹 페이지 — 는 목록 읽기다). 쓸 수 없는 본문 · 그 모양이 아닌
    최상위는 모두 `KeycloakTransportError(UNUSABLE_BODY)` 하나다(원인 · 문맥 없이)."""
    return call(fn, Answer(shape="object"))


def call(fn: Callable[[], T], answer: Answer | None = None) -> T:
    """`fn`을 실행하고 python-keycloak 의 실패를 SDK 예외로 변환해 재발생시킨다.

    python-keycloak 의 실패가 아닌 예외(우리 코드의 버그)는 그대로 전파한다(변환 대상이 아님).
    admin 하드닝의 거부(그랜트·bearer 검사 — 보내는 순간의 것은 python-keycloak 이 감싼 채 온다
    (`refused_send`) — , 연결 무장 실패)는 같은 타입으로 새로 만든다(`refused_grant`·
    `refused_guard`). 원본은 `except` **밖에서** 다시 던져 `__context__` 로도 닿지 않게 한다.
    파사드 호출임을 표시해(`facade`) 그 요청의 3xx 를 결과로 넘기지 않고, 받은 마지막 응답을
    `answer` 에 둔다(`admin_failure` 가 읽는다 — 넘겨받았으면 그것에 둔다: `create_call` 이 그
    2xx 를 읽는다). 파사드 읽기의 거부 신호(`UnusableBody` — `list_call` · `get_call`)는 원인
    없이 `UNUSABLE_BODY` 다.
    """
    error: KeycloakAuthError | KeycloakConfigError | KeycloakAdminError | KeycloakTransportError
    cause: BaseException | None
    answer = Answer() if answer is None else answer
    try:
        with facade(answer):
            return fn()
    except KeycloakAuthError as e:
        error, cause = refused_grant(e), None
    except KeycloakConfigError as e:
        error, cause = refused_guard(e), None
    except UnusableBody:
        error, cause = KeycloakTransportError(UNUSABLE_BODY), None
    except Exception as e:
        if not is_lower_failure(e):
            raise
        refused = refused_send(e)
        if refused is not None:
            error, cause = refused, None
        else:
            error, cause = admin_failure(e, answer), summarize(e)
    raise error from cause
