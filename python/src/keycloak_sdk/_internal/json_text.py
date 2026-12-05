"""토큰 · introspection 응답 본문을 **쓸 수 있는가** — 200 의 거부(`token_cap._usable`)와 오류
상태의 코드 판독(`lower.error_member`)이 같은 판정을 쓴다.

쓸 수 없는 본문: UTF-8 이 아니다 · **0 번 바이트에 UTF-8 BOM(EF BB BF)이 있다** · 짝 없는
서로게이트 이스케이프를 품는다 · **어느 JSON 객체가 같은 이름을 두 번 싣는다**(RFC 7493 §2.3 —
이름은 이스케이프를 푼 뒤 견준다: `"\\u0061ctive"` 와
`"active"` 는 같은 이름이다. 깊이 무관, 배열 안의 객체도. 서로 다른 객체의 같은 이름은 반복이
아니다). 예전에는 마지막 값이 이겼다 — `"active":false,…,"active":true` 가 활성, 두 `access_token`
중 뒤의 것이 토큰이었고(admin 은 그것으로 요청을 보냈다) 오류 상태의 `error` 둘 중 뒤의 것이 코드로
실렸다(실측 main aa0a5339).

⚠️ 반복은 **이름을 푸는 JSON 파서**로 잰다 — 정규식도, 맵으로 푼 뒤 보는 것도 아니다(맵은 이미
하나로 접었다). `json.loads` 의 `object_pairs_hook` 이 객체마다 (이름, 값) 쌍을 접기 전에 받는다.
JSON 으로 풀리지 않는 본문(`not json`)은 이 부류가 아니다 — 예전 판정 그대로다(반복을 보았더라도
끝까지 풀리지 않으면 반복이라 하지 않는다).

⚠️ **BOM 은 바이트에서 우리가 본다 — `json.loads(bytes)` 에 맡기지 않는다.** 그것은 utf-8-sig
를 짐작해 BOM 을 떼고 푼다(RFC 8259 §8.1 은 보내는 쪽에 BOM 을 금하고 파서에는 무시를 허락한다).
예전에는 aio 가 BOM 뒤의 토큰을 받아들였고(httpx `json()` 이 `json.loads(self.content)`), 두
미러 모두 BOM 뒤의 400 `error` 를 코드로 실었으며, BOM 뒤에서 같은 이름 둘을 보아 반복의 끝말을
냈다. sync 의 200 은 requests 의 `text` 가 BOM 을 남겨 JSON 이 아닌 본문의 길(「unusable response
(TypeError)」)로 갔다 — 두 미러가 다른 판정이었다(실측 main 1b6ac8b8).
"""

from __future__ import annotations

import json
import string
from codecs import BOM_UTF8
from typing import Any, Final

#: A-Z 만 a-z 로 — 미디어 타입 비교(`is_json_media_type`)는 ASCII 대소문자만 무시한다.
_ASCII_LOWER = str.maketrans(string.ascii_uppercase, string.ascii_lowercase)
#: `parsed` 의 답 — 텍스트가 JSON 으로 풀리지 않는다(깊은 중첩의 `RecursionError` 도 —
#: python-keycloak 의 판정이 그 본문을 따로 낸다).
NOT_JSON: Final = object()
#: `parsed` 의 답 — 풀리지만 어느 객체가 같은 이름을 두 번 싣는다.
REPEATED: Final = object()

#: 200 본문을 쓸 수 없는 까닭 — 메시지 끝말(`<token|introspection> response …`). 이름도 값도 싣지
#: 않는다(파서의 중복 키 오류는 이름을 인용한다 — 그것을 옮기지 않는다).
NOT_UTF8: Final = "is not valid UTF-8"
NOT_JSON_TEXT: Final = "is not valid JSON"
UNPAIRED_SURROGATE: Final = "holds an unpaired surrogate escape"
REPEATED_NAME: Final = "names a member more than once"


def parsed(json_text: bytes | str) -> object:
    """`json_text` 의 JSON 값 — 풀리지 않으면 `NOT_JSON`, 풀리지만 어느 객체가 같은 이름을 두 번
    실으면 `REPEATED`. 바이트는 엄격한 UTF-8 로만 읽어 텍스트로 푼다 — 인코딩을 짐작하지 않는다.
    `json.loads(bytes)` 는 BOM 없는 UTF-16 · UTF-32 를 짐작해 읽고 0 번 바이트의 BOM 을 뗐다
    (실측 a4966771 — 400 의 UTF-16 본문이 `invalid_grant` 를 실었다). UTF-8 이 아니면, 텍스트가
    U+FEFF 로 시작하면 `NOT_JSON` 이다."""
    twice = False

    def members(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
        nonlocal twice
        if len({name for name, _ in pairs}) != len(pairs):
            twice = True
        return dict(pairs)

    try:
        text = json_text.decode("utf-8") if isinstance(json_text, bytes) else json_text
        value = json.loads(text, object_pairs_hook=members)
    except (ValueError, RecursionError):
        return NOT_JSON
    return REPEATED if twice else value


def names_a_member_twice(json_text: bytes) -> bool:
    """JSON 으로 끝까지 풀리는 `json_text` 의 어느 객체가 같은 이름을 두 번 싣는가."""
    return parsed(json_text) is REPEATED


def leads_with_bom(json_text: bytes) -> bool:
    """`json_text` 가 UTF-8 BOM(EF BB BF)으로 시작하는가 — 0 번 바이트의 것만 센다(문자열 안의
    U+FEFF 는 JSON 텍스트다)."""
    return json_text.startswith(BOM_UTF8)


def unusable(body: bytes) -> str | None:
    """200 토큰 · introspection 본문을 쓸 수 없는 까닭(`NOT_UTF8` · `NOT_JSON_TEXT` ·
    `UNPAIRED_SURROGATE` · `REPEATED_NAME`) — 쓸 수 있으면 None. 순서가 판정이다: 둘에 걸리는 본문은
    앞의 것으로 거부된다 — UTF-8 아님 → 앞선 BOM → 짝 없는 서로게이트 → 같은 이름 둘.

    앞선 BOM 은 JSON 텍스트가 아니다(`NOT_JSON_TEXT` — 0x00 과 같은 끝말, 새 문구를 짓지 않는다):
    BOM 뒤가 같은 이름을 두 번 싣거나 `error` 를 실어도 그 끝말이다.

    0x00 은 UTF-8 JSON 텍스트에 없다(RFC 8259 §7) — 모든 바이트가 UTF-8 인 BOM 없는 UTF-16 본문을
    aio 의 `json.loads(bytes)` 가 인코딩을 짐작해 받아들였다(등록부 token-response-class-residue).
    짝 없는 서로게이트 이스케이프는 어디에 있든 쓸 수 없다(판정 Q2) — 그 값은 UTF-8 로 보낼 수
    없다."""
    try:
        body.decode("utf-8")
    except UnicodeDecodeError:
        return NOT_UTF8
    if leads_with_bom(body):
        return NOT_JSON_TEXT
    if b"\x00" in body:
        return NOT_JSON_TEXT
    if holds_unpaired_surrogate(body):
        return UNPAIRED_SURROGATE
    if names_a_member_twice(body):
        return REPEATED_NAME
    return None


def is_json_media_type(content_type: str | None) -> bool:
    """미디어 타입(첫 `;` 앞, SP · HTAB 만 뗀다)이 ASCII 대소문자를 무시해 `application/json` 인가 —
    헤더가 없으면(None) 아니다. VT · FF · NBSP 는 떼지 않는다.

    ⚠️ 값에 쉼표가 **어디든** 있으면 아니다 — 따옴표 문자열 안이어도(스캐너를 짓지 않는다, 등록부
    content-type-duplicate-divergent). 받는 값은 RFC 9110 §5.3 이 합친 필드 값이다: requests ·
    httpx 의 `headers.get` 이 Content-Type 줄 전부를 받은 순서대로 `", "` 로 잇는다
    (`test_duplicate_content_type_both_libraries_join_the_lines`). 예전에는 첫 `;` 앞만 봐서
    `application/json; charset=utf-8` + `text/plain` 두 줄과 `application/json; x="a,b"` 의 200
    토큰을 썼다(실측 main f8b514c6)."""
    if content_type is None or "," in content_type:
        return False
    media = content_type.split(";", 1)[0].strip(" \t")
    return media.translate(_ASCII_LOWER) == "application/json"


def holds_unpaired_surrogate(json_text: bytes) -> bool:
    """JSON 텍스트가 짝 없는 UTF-16 서로게이트의 `\\u` 이스케이프를 품는가 — 문자열 값이든 멤버
    이름이든(RFC 8259 §8.2 의 문법은 싣지만 I-JSON §2.1 은 금한다). 엄격한 UTF-8 인 바이트를
    그대로 훑는다 — 이스케이프는 ASCII 이고 여러 바이트 글자의 바이트는 `"` 나 `\\` 와 겹치지
    않는다. 이스케이프된 역슬래시 뒤의 `u` 는 이스케이프가 아니고, 형식이 틀린 이스케이프는
    건너뛰고 계속 훑는다(파서의 몫 — 거기서 멈추면 뒤의 것을 못 본다). JVM 의
    `holdsUnpairedSurrogate` 동형."""
    in_string = False
    i = 0
    n = len(json_text)
    while i < n:
        b = json_text[i]
        if not in_string:
            in_string = b == 0x22
        elif b == 0x22:
            in_string = False
        elif b == 0x5C and i + 1 < n:
            if json_text[i + 1] != 0x75:  # 두 글자 이스케이프 — 이스케이프된 글자를 건너뛴다
                i += 2
                continue
            unit = _hex4(json_text, i + 2)
            if unit < 0:
                i += 2
                continue
            i += 5
            if 0xDC00 <= unit <= 0xDFFF:
                return True  # 앞에 높은 서로게이트가 없는 낮은 서로게이트
            if 0xD800 <= unit <= 0xDBFF:
                follows = i + 2 < n and json_text[i + 1] == 0x5C and json_text[i + 2] == 0x75
                low = _hex4(json_text, i + 3) if follows else -1
                if not 0xDC00 <= low <= 0xDFFF:
                    return True
                i += 6
        i += 1
    return False


def _hex4(json_text: bytes, at: int) -> int:
    """`at` 의 16진 넷(대소문자 무관)의 값, 아니면 -1."""
    digits = json_text[at : at + 4]
    if len(digits) != 4 or any(d not in b"0123456789abcdefABCDEF" for d in digits):
        return -1
    return int(digits, 16)
