"""admin 파사드가 호출자 값(id · 역할 이름 · realm 이름)을 URL 경로에 넣을 때의 한 조각 (묶음 w).

python-keycloak 7.1.1 은 값을 url 패턴에 `str.format` 으로 그대로 넣고 `urljoin` 으로 붙인다 —
`..` 는 거기서 접혀(requests · httpx 도 점 조각을 푼다) `users.delete("..")` 가
`DELETE /admin/realms/<realm>/` 를 보냈고, Keycloak 26.6 은 그것에 204 로 답하며 realm 을 지운다.
`/ ? # ;` 도 인코딩하지 않아 다른 admin 경로 · 쿼리로 샜다(sync 는 `%2E` 를 `.` 로 풀어
`..` 로 보내기까지 했다 — requests 의 `unquote_unreserved`).

규칙(아홉 레인이 같다): `.` · `..`(정확히 그 문자열)는 요청 전에
`KeycloakTransportError(DOT_SEGMENT)` 다 — 값을 인용하지 않고 원인도 없다(쓸 수 없는 본문의
거부 `encodable` 과 같은 꼴). 그 밖의 값은 UTF-8 바이트 중 RFC 3986 unreserved
(`A-Z a-z 0-9 - . _ ~`) 밖을 전부 대문자 `%XX` 로 쓴 한 조각이다 — `quote(…, safe="")` 의 늘
안전한 집합이 정확히 unreserved 다. 인코딩한 조각은 python-keycloak · requests · httpx 가 바꾸지
않고 보낸다(실측 — `tests/unit/test_admin_path_segment.py` 의 raw 칸: `%2F` 는 그대로, `%25` 는
다시 인코딩되지 않는다). 빈 문자열은 빈 조각 그대로다(컬렉션 경로 — 이 규칙 밖).

⚠️ 짝 없는 서로게이트(U+D800 ~ U+DFFF)는 UTF-8 이 없다 — 요청 전에 `KeycloakTransportError(
UNENCODABLE)` 다(값 인용 · 원인 없음). 전에는 `surrogatepass` 로 `%ED%A0%80` 을 써서 보냈다.
문자열이 아닌 값(`uuid.UUID` · 정수)은 python-keycloak 의 `str.format` 과 같이 `format()` 한 글로
판정 · 인코딩한다 — 수정 전에도 그 글이 나갔다.
"""

from __future__ import annotations

from urllib.parse import quote

from ..exceptions import KeycloakTransportError

#: `.` · `..` 의 거부 문구 — 아홉 레인이 같다.
DOT_SEGMENT = 'admin request failed: a path segment cannot be "." or ".."'
#: UTF-8 이 없는 값(짝 없는 서로게이트)의 거부 문구 — 아홉 레인이 같다.
UNENCODABLE = "admin request failed: a path segment has no valid UTF-8 encoding"


def path_segment(value: str) -> str:
    """`value` 를 경로 한 조각으로 — `.` · `..` 면 `KeycloakTransportError(DOT_SEGMENT)`.

    파사드가 python-keycloak 을 부르기 **전에**(aio 는 코루틴을 만들기 전에) 부른다 — 거부하면
    토큰 그랜트도 admin 요청도 없다."""
    text = f"{value}"
    if text in {".", ".."}:
        raise KeycloakTransportError(DOT_SEGMENT)
    try:
        data: bytes | None = text.encode("utf-8")
    except UnicodeEncodeError:
        data = None
    if data is None:  # raised outside the `except`: no `__context__` chain either
        raise KeycloakTransportError(UNENCODABLE)
    return quote(data, safe="")
