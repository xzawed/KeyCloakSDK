"""realm 이름 → Keycloak 이 issuer 에 쓰는 경로 조각 (묶음 z1).

Keycloak 26.6 은 realm 마다 access token `iss` == discovery `issuer` ==
`{server}/realms/` + 조각이고, 조각은 realm 의 UTF-8 바이트 중 `A-Z a-z 0-9 - . _ ~ '` 는
그대로, 나머지 바이트는 전부 대문자 `%XX` 다(실측 — `my realm` → `my%20realm`,
`%2e%2e` → `%252e%252e`, `s'` → `s'`). 날것 realm 으로 issuer 를 만들면 그런 realm 의 토큰이
전부 issuer 불일치로 거부됐고, sync 토큰 요청은 requests 의 `requote_uri` 가 `%2e` 를 `.` 로
풀어 `/realms/../protocol/…` 로 나갔다(aio 는 `%2e%2e` 를 날것으로 보냈다).

⚠️ admin 의 `_internal/admin_path.py` 와 **다른 규칙**이다 — 그쪽은 `'` 도 인코딩하고 admin 경로는
바이트 그대로 남아야 한다. 그래서 이 헬퍼를 따로 둔다.

인코딩한 조각은 python-keycloak(`str.format` + `urljoin`) · requests · httpx 가 바꾸지 않고
보낸다(`tests/unit/test_realm_issuer_segment.py` 의 wire 칸). 짝 없는 서로게이트는 UTF-8 이 없다 —
그런 realm 은 Keycloak 에 있을 수 없으므로 클라이언트를 만들 때 `KeycloakConfigError` 다.
"""

from __future__ import annotations

from urllib.parse import quote

from ..exceptions import KeycloakConfigError

#: UTF-8 이 없는 realm(짝 없는 서로게이트)의 거부 문구.
UNENCODABLE_REALM = "realm has no valid UTF-8 encoding"


def require_present(name: str, value: object) -> None:
    """필수 설정 하나 — 없거나 빈 · 공백뿐인 값이면 `KeycloakConfigError`."""
    if not value or not str(value).strip():
        raise KeycloakConfigError(f"Missing required config: {name}")


def require_realm(realm: str) -> None:
    """realm 이름의 판정 — 설정의 realm 과 `for_realm` 의 것이 같은 규칙 · 같은 문구다. realm 은
    관리자 경로 조각이다 — 정확히 "." / ".." 는 URL 정규화에서 다른 경로로 접힌다."""
    require_present("realm", realm)
    if realm in (".", ".."):
        raise KeycloakConfigError('realm cannot be "." or ".."')


def realm_segment(realm: str) -> str:
    """`realm` 이름을 issuer · OIDC 엔드포인트의 경로 조각으로 — Keycloak 이 쓰는 형태 그대로."""
    try:
        data: bytes | None = realm.encode("utf-8")
    except UnicodeEncodeError:
        data = None
    if data is None:  # raised outside the `except`: no `__context__` chain either
        raise KeycloakConfigError(UNENCODABLE_REALM)
    # `quote` 의 늘 안전한 집합이 RFC 3986 unreserved(`A-Z a-z 0-9 _ . - ~`)다 — `'` 만 더한다.
    return quote(data, safe="'")
