"""admin 이 보낼 `Authorization: Bearer <토큰>` 의 문법 — 아홉 언어 공통 규칙(등록부
`bearer-token-grammar-divergent`, 2026-10-29 판정).

**규칙(`sendable`).** 토큰의 앞뒤에서 SP·HTAB·CR·LF **만** 떼고(NBSP·U+3000·VT·FF
같은 다른 공백은 떼지 않는다 — 인자 없는 `str.strip()` 은 유니코드 공백을 떼므로 쓰지
않는다), 남은 것이 비어 있지 않은 RFC 6750 `b64token`(ASCII `[A-Za-z0-9\\-._~+/]+=*` —
`=` 는 끝의 채움으로만)이면 그것을 보낸다. 아니면 보내지 않는다. sync·aio 가 같은
판정이다 — 예전에는 그 레인의 전송이 헤더로 실을 수 있는가가 기준이라 sync(requests)는
Latin-1·끝 SP 를 그대로 보내고 aio(httpx·h11)는 거부했다(실측
`tests/unit/test_admin_bearer_header.py`).

**어디서.** 받는 자리(`admin_grant.py` 의 그랜트 래퍼 — 토큰 세터 앞이다. 거부한 토큰은
캐시되지 않고 다음 호출이 다시 그랜트하며, 받아들인 토큰은 다듬은 값으로 세터에 넘긴다)와
보내는 자리 둘(`admin_guard.py`): 갱신 뒤 검사 — 그랜트를 거치지 않고 연결의 헤더에 실린
bearer, 곧 주입·토큰 세터의 것을 다듬은 값으로 바꿔 싣거나 거부한다 — 와, 그것을 거치지 않는
python-keycloak 의 401 재시도까지 지나는 송신 자리의 검사(나갈 헤더 그대로 — 세션 기본값과
합친 것, 이름·scheme 의 대소문자 무관). 타입은 쓸 수 없는 access_token 의
선례(`tokens._usable_access_token`)와 같은 `KeycloakAuthError` 이고, 메시지는 토큰을 인용하지
않는다 — 규칙만 말한다.
"""

from __future__ import annotations

import re
from collections.abc import Iterable

_RULE = "after trimming SP, HTAB, CR and LF it must be a non-empty RFC 6750 b64token"
#: 받는 자리·보내는 자리의 거부 메시지.
GRANTED = f"admin token grant returned an access token that is not a bearer token ({_RULE})"
SENDING = f"admin request not sent: the access token is not a bearer token ({_RULE})"

#: 앞뒤에서 떼는 글자 — 이 넷뿐이다.
_TRIM = " \t\r\n"
#: RFC 6750 §2.1 `b64token`. ⚠️ `fullmatch` 로 본다 — `$` 는 끝의 개행 앞에서도 맞는다.
_B64TOKEN = re.compile(r"[A-Za-z0-9\-._~+/]+=*")


#: RFC 7235 §2.1 — auth-scheme 은 대소문자를 가리지 않는다(ASCII). 이 scheme 의 자격증명만 본다.
_SCHEME = "bearer"


def sendable(token: str) -> str | None:
    """`Bearer ` 뒤에 실을 값 — 규칙에 맞으면 다듬은 토큰, 아니면 `None`."""
    trimmed = token.strip(_TRIM)
    return trimmed if _B64TOKEN.fullmatch(trimmed) else None


def header_text(value: object) -> str | None:
    """헤더 값의 글자 — bytes 는 HTTP 가 싣는 그대로(latin-1) 읽는다(requests 는 bytes 값을 그대로
    보낸다). 둘 다 아니면 `None` — 보지 않는다."""
    if isinstance(value, (bytes, bytearray)):
        return bytes(value).decode("latin-1")
    return value if isinstance(value, str) else None


def bearer_parts(value: str) -> tuple[str, str] | None:
    """`value`(Authorization 값 하나)가 bearer 자격증명이면 (scheme 철자, 토큰 자리), 아니면 `None`.

    scheme 은 첫 SP·HTAB·CR·LF 앞까지(없으면 끝까지)이고 ASCII 대소문자를 가리지 않는다 —
    `bearer …`·`BEARER …`·토큰 없는 `Bearer` 도 bearer 다. 토큰 자리는 그 뒤에서 가르는 SP 하나를
    뗀 나머지다 — 다른 공백은 규칙(`sendable`)이 다듬거나 거부한다. `Bearer <토큰>` 은 `<토큰>` 을
    낸다."""
    end = next((i for i, ch in enumerate(value) if ch in _TRIM), len(value))
    scheme = value[:end]
    if not (scheme.isascii() and scheme.lower() == _SCHEME):
        return None
    return scheme, value[end + 1 :] if value.startswith(" ", end) else value[end:]


def sent_tokens(values: Iterable[object]) -> tuple[str, ...]:
    """나간 요청의 Authorization 값들(`values`)이 실은 bearer 토큰 — 보내는 자리의 검사
    (`admin_guard.py`)를 지난 뒤의 값이라 토큰 자리는 다듬어진 b64token 이다. bearer 가 아닌 값과
    값이 아닌 것(헤더 없음 · `None`)은 건너뛴다. admin 오류 본문의 판정(`admin/_translate.by_status`
    — 그 요청이 보낸 bearer 를 되울린 본문은 싣지 않는다)이 쓴다."""
    texts = (header_text(value) for value in values)
    parts = (bearer_parts(text) for text in texts if text is not None)
    return tuple(part[1] for part in parts if part is not None)
