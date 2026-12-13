"""python-keycloak 예외 → SDK 예외 async 경계 변환.

sync `keycloak_sdk.admin._translate`(분류 `admin_failure`)를 그대로 재사용한다(중복 금지) —
`acall`은 `await` 후 예외 변환만 담당한다. ⚠️ 원본 예외를 원인으로 달지 않는 이유는 sync 쪽과
`_internal/lower.py` 에 있다.
"""

from __future__ import annotations

from collections.abc import Awaitable
from typing import TypeVar

from ..._internal.admin_body import Answer, UnusableBody, facade, no_body
from ..._internal.lower import is_lower_failure, summarize
from ...admin._translate import (
    UNUSABLE_BODY,
    admin_failure,
    created_from,
    refused_grant,
    refused_guard,
    refused_send,
)
from ...exceptions import (
    KeycloakAdminError,
    KeycloakAuthError,
    KeycloakConfigError,
    KeycloakTransportError,
)

T = TypeVar("T")


async def awrite_call(awaitable: Awaitable[T], answer: Answer | None = None) -> T:
    """`acall` 과 같되 성공 응답의 본문을 읽지 않는다(sync `write_call` 과 같다 —
    `_internal/admin_body.py`). 코루틴은 이 태스크 안에서 돌므로 표시(contextvar)가 그
    요청에 닿는다."""
    with no_body():
        return await acall(awaitable, answer)


async def acreate_call(awaitable: Awaitable[object], client_rep: object = None) -> str:
    """sync `create_call` 과 같다 — id 는 python-keycloak 이 읽은 값이 아니라 그 호출이 받은 2xx 의
    `Location` 이 이름하는 것이고(`created_from`), 없으면 `KeycloakTransportError` 다. 돌려주는 값은
    clients 의 create 가 넘긴 보낸 표현(`client_rep`)의 비지 않은 문자열 `id`, 아니면 그 조각을
    UTF-8 퍼센트 디코딩한 것이다(`created_value` — 디코딩되지 않으면 조각 그대로)."""
    answer = Answer()
    returned: object = None
    unreadable = False
    try:
        returned = await awrite_call(awaitable, answer)
    except KeycloakTransportError:
        if answer.created is None:
            raise
        unreadable = True  # 그 2xx 를 python-keycloak 이 읽지 못했다 — 오류는 `except` 밖에서
    return created_from(answer, returned, unreadable, client_rep)


async def alist_call(awaitable: Awaitable[T]) -> T:
    """sync `list_call` 과 같다 — 그 호출이 받은 2xx 는 JSON 객체의 배열일 때만 쓰고, 아니면
    `KeycloakTransportError(UNUSABLE_BODY)` 다(원인 · 문맥 없이)."""
    return await acall(awaitable, Answer(shape="list"))


async def aget_call(awaitable: Awaitable[T]) -> T:
    """sync `get_call` 과 같다 — 그 호출이 받은 2xx 는 최상위가 JSON 객체일 때만 쓰고, 아니면
    `KeycloakTransportError(UNUSABLE_BODY)` 다(원인 · 문맥 없이)."""
    return await acall(awaitable, Answer(shape="object"))


async def acall(awaitable: Awaitable[T], answer: Answer | None = None) -> T:
    """`awaitable`을 await하고 python-keycloak 의 실패를 SDK 예외로 변환해 재발생시킨다.

    python-keycloak 의 실패가 아닌 예외는 그대로 전파한다(변환 대상이 아님). admin 하드닝의 거부는
    sync `call` 과 같이 새로 만든다(`refused_grant`·`refused_send`·`refused_guard`). 리소스
    파사드는 `await acall(self._admin.a_...(...))` 형태로 이 함수를 사용한다. sync `call` 과 같이
    파사드 호출임을 표시하고(`facade` — 그 요청의 3xx 는 결과가 아니다) 받은 마지막 응답을
    `answer` 에 둔다(`admin_failure` 가 읽는다). 파사드 읽기의 거부 신호(`UnusableBody`)는 sync 와
    같이 원인 없이 `UNUSABLE_BODY` 다.
    """
    error: KeycloakAuthError | KeycloakConfigError | KeycloakAdminError | KeycloakTransportError
    cause: BaseException | None
    answer = Answer() if answer is None else answer
    try:
        with facade(answer):
            return await awaitable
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
