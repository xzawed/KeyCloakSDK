"""admin 의 401 재전송도 401 이면 그 토큰을 캐시에서 버린다
(등록부 `python-admin-401-retries-resend`).

⚠️ **상류의 재시도는 거부된 토큰을 남긴다.** python-keycloak 7.1.1 의
`KeycloakOpenIDConnection.raw_get/post/put/delete`(와 `a_raw_*`)는 401 을 받으면
`refresh_token()`(client_credentials 면 새 그랜트를 `token` 에 담는다) 뒤 한 번 다시 보낸다. 그
재전송도 401 이면 새(거부된) 토큰이 그대로 캐시에 남아 — 만료까지 — 다음 호출마다 그것으로 먼저
나갔다(수정 전 실측 `tests/unit/test_admin_401_resend.py`: 다음 호출이 `[T2, T3]` — 거부된 T2 를 한
번 더). SDK 의 업로드(`admin_upload.py`)도 같은 재시도를 따로 돈다.

**계약.** 상류의 한 번 재시도는 둔다. 재전송의 응답도 401 이면, 연결에 캐시된 access token 이 그
재전송이 실은 bearer 와 **값으로** 같을 때만(이 모듈의 잠금 아래) 캐시를 비운다(`token = None` —
생성 직후와 같은 상태라 다음 호출의 갱신 자리가 그랜트부터 한다). 그사이 다른 호출자가 실은 토큰은
둔다. 실패한 호출은 오늘과 같은 응답을 그대로 돌려받아 같은 오류로 끝난다.

⚠️ **실은 bearer 는 응답이 답한 요청의 헤더에서 읽는다** — 401 재시도는 갱신 자리
(`_refresh_if_required`)를 지나지 않으므로 연결의 헤더가 아니라 나간 요청의 것이 판정 대상이다
(`.claude/rules/python.md`). 그 헤더는 보내는 순간의 검사(`admin_guard.py` 머리 주석 3)를 지나
다듬어진 값이고, 캐시된 값도 같은 규칙(`bearer.sendable`)으로 다듬어 견준다.

⚠️ **잠금의 범위.** 잠금은 이 모듈의 비교 · 비우기끼리를 한 줄로 세운다. 상류의 토큰 세터(그랜트 ·
공개 세터)는 이 잠금을 쥐지 않는다 — 비교와 비우기는 곧바로 이어지지만 그 사이에 다른 스레드가 실은
토큰이 지워질 틈은 바이트코드 몇 개만큼 남는다(지워져도 다음 호출이 그랜트할 뿐이다).

이 모듈은 연결의 인스턴스 속성으로 걸린다(`admin_guard.py` 머리 주석 2) — 파사드와 탈출구 `raw` 가
같은 연결의 같은 메서드를 지나므로 둘 다 이 경로다.
"""

from __future__ import annotations

import threading
from collections.abc import Awaitable, Callable, Coroutine
from typing import Any

import httpx
from keycloak.exceptions import HTTP_UNAUTHORIZED

from .bearer import sendable, sent_tokens

#: 상류 연결의 재시도하는 송신 — sync · aio 넷씩.
SYNC_SENDS = ("raw_get", "raw_post", "raw_put", "raw_delete")
ASYNC_SENDS = ("a_raw_get", "a_raw_post", "a_raw_put", "a_raw_delete")

_LOCK = threading.Lock()


def _resent_bearers(response: object) -> tuple[str, ...]:
    """`response` 가 답한 요청이 실은 bearer 토큰 — 요청을 모르면 빈 튜플(버리지 않는다)."""
    if isinstance(response, httpx.Response):
        try:
            request = response.request
        except RuntimeError:  # httpx 는 요청 없이 만든 응답에서 이것을 던진다
            return ()
        return sent_tokens(request.headers.get_list("authorization"))
    headers = getattr(getattr(response, "request", None), "headers", None)
    return () if headers is None else sent_tokens([headers.get("Authorization")])


def drop_rejected(conn: Any, response: object) -> None:
    """재전송의 응답(`response`)이 401 이면 캐시된 access token 이 그 요청의 bearer 와 같을 때만
    `conn` 의 토큰 캐시를 비운다. 그 밖에는 아무것도 하지 않는다."""
    if getattr(response, "status_code", None) != HTTP_UNAUTHORIZED:
        return
    bearers = _resent_bearers(response)
    with _LOCK:
        token = conn.token
        cached = token.get("access_token") if isinstance(token, dict) else None
        if isinstance(cached, str) and sendable(cached) in bearers:
            conn.token = None


def resent(conn: Any, send: Callable[..., Any]) -> Callable[..., Any]:
    """상류 `raw_*` 를 감싼다 — 돌아온 응답이 401 이면 그것은 재전송의 응답이다(상류는 첫 401 을
    언제나 한 번 다시 보낸다)."""

    def checked(*args: Any, **kwargs: Any) -> Any:
        response = send(*args, **kwargs)
        drop_rejected(conn, response)
        return response

    return checked


def aresent(
    conn: Any, send: Callable[..., Awaitable[Any]]
) -> Callable[..., Coroutine[Any, Any, Any]]:
    """sync `resent` 와 같다 — 상류 `a_raw_*`."""

    async def checked(*args: Any, **kwargs: Any) -> Any:
        response = await send(*args, **kwargs)
        drop_rejected(conn, response)
        return response

    return checked
