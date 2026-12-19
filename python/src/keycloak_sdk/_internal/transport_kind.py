"""연결 실패의 종류 — 전송 오류 메시지에 싣는 고정 문자열.

등록부 python-transport-errors-indistinct.

python-keycloak 은 requests·httpx 의 실패를 무엇이든 `KeycloakConnectionError("Can't connect to
server")` 로 감싸므로 연결 거부 · 타임아웃 · TLS 실패 · DNS 실패가 경계에서 한 문장이었다. 종류는
그 원인 사슬(`frames.reachable` — `__cause__` · 숨긴 `__context__` · 그룹의 구성원)에서 하위
예외의 **타입**으로 가린다. 우선순위는 `timed out` > `DNS resolution failed` > `TLS error` >
`connection refused` — requests 의 `ConnectTimeout` 은 `ConnectionError` 이기도 하고, aio 의 마감
(`deadline.within`)은 연결 중의 거부 · 이름 풀이도 타임아웃으로 끊는다.

⚠️ **메시지에는 종류만 싣는다** — 하위 예외의 문장은 호스트 · 포트 · URL 을 품는다(그리고 서버가
고른 바이트일 수 있다: 로그 위조). 종류를 가릴 수 없으면 예전 문장 그대로다.

⚠️ SDK 자신의 거부(본문 상한 `token_cap.ResponseRefused` · 보내는 순간의 거부 `admin_guard` ·
3xx `admin_body.RedirectionStatus`)도 python-keycloak 이 같은 `KeycloakConnectionError` 로 감싸
오지만, 경계가 그것을 **먼저** 가려 제 문장으로 새로 만든다 — 여기 오지 않는다. 와이어 예산
(`wire._over` — `http.client.HTTPException`)은 아래 타입 어느 것도 아니라 종류가 붙지 않는다.
응답 읽기 마감(`deadline`)은 그 레인의 읽기 타임아웃과 같은 오류라는 규칙대로 `timed out` 이다.
"""

from __future__ import annotations

import asyncio
import socket
import ssl

import httpx
import requests
import urllib3.exceptions
from keycloak.exceptions import KeycloakConnectionError

from .frames import reachable

#: python-keycloak 이 연결 실패에 싣는 문장 — 종류는 이 뒤에 `: <종류>` 로 붙는다.
UNREACHABLE = "Can't connect to server"

#: (종류, 그 종류로 보는 하위 예외 타입) — 앞의 것이 이긴다.
_KINDS: tuple[tuple[str, tuple[type[BaseException], ...]], ...] = (
    (
        "timed out",
        (
            TimeoutError,  # socket.timeout 포함(3.10+) · `wire.exchange` 의 마감
            asyncio.TimeoutError,  # 3.10 에서는 내장 TimeoutError 와 다른 타입이다
            requests.exceptions.Timeout,  # ConnectTimeout · ReadTimeout(마감 검사 포함)
            httpx.TimeoutException,  # Connect/Read/Write/PoolTimeout · `deadline.within`
            # ⚠️ urllib3 의 `TimeoutError` 계열은 넣지 않는다 — 거부를 싣는 `NewConnectionError` 가
            # `ConnectTimeoutError` 의 하위 클래스다(urllib3 2.x · 실측: Windows 거부가 `timed out`
            # 으로 읽혔다). urllib3 의 진짜 타임아웃은 그 아래 내장 `TimeoutError` 로 잡힌다.
        ),
    ),
    (
        "DNS resolution failed",
        (socket.gaierror, urllib3.exceptions.NameResolutionError),
    ),
    (
        "TLS error",
        (ssl.SSLError, requests.exceptions.SSLError, urllib3.exceptions.SSLError),
    ),
    ("connection refused", (ConnectionRefusedError,)),
)


def transport_kind(exc: BaseException) -> str | None:
    """`exc` 와 거기서 닿는 예외에서 가린 연결 실패의 종류 — 없으면 `None`."""
    nodes = list(reachable(exc))
    for kind, types in _KINDS:
        if any(isinstance(node, types) for node in nodes):
            return kind
    return None


def unreached(exc: KeycloakConnectionError) -> str:
    """python-keycloak 의 연결 실패에 쓸 SDK 메시지 — `Can't connect to server: <종류>`, 종류를
    가릴 수 없으면 그 실패의 문장 그대로다."""
    kind = transport_kind(exc)
    return str(exc) if kind is None else f"{UNREACHABLE}: {kind}"
