"""SDK 가 만든 연결의 모든 요청이 싣는 User-Agent — `keycloak-sdk-python/<판>`.

python-keycloak 은 요청마다 자기 머리만 넘기므로 세션의 기본 머리가 남는다(requests 의
`python-requests/…` · httpx 의 `python-httpx/…` 자리). 주입된 인스턴스는 소비자의 것이라
손대지 않는다.
"""

from __future__ import annotations

from importlib import metadata
from typing import Any

_NAME = "keycloak-sdk-python"


def value() -> str:
    """설치된 배포본의 판을 싣는다 — 설치되지 않은 소스 트리면 이름만."""
    try:
        return f"{_NAME}/{metadata.version('keycloak-sdk')}"
    except metadata.PackageNotFoundError:
        return _NAME


def identify(conn: Any) -> None:
    """python-keycloak `ConnectionManager` 하나의 두 세션(requests · httpx)에 건다. TLS 설정이
    `async_s` 를 갈아 끼운 뒤에 부른다(`_internal/tls.py`)."""
    for session in (conn._s, conn.async_s):
        session.headers["User-Agent"] = value()


def identify_admin(admin: Any) -> None:
    """admin 의 두 연결 — REST 와 그 자기 그랜트."""
    identify(admin.connection)
    identify(admin.connection.keycloak_openid.connection)
