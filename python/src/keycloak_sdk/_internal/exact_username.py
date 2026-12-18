"""`users.find_by_username` 의 질의와 판정 — sync · aio 가 같이 쓴다(Rust `find_user_by_username`).

`max=2` 는 1 건이 진짜 1 건인지 잘린 목록인지 가르기 위해서다. 2 건은 realm 안 username 유일성이
깨졌다는 뜻이라 첫 것을 고르지 않고 `KeycloakConflictError` 다.
측정: `tests/unit/test_find_by_username.py`.
"""

from __future__ import annotations

from typing import Any

from ..exceptions import KeycloakConflictError


def exact_username_query(username: str) -> dict[str, Any]:
    """The query, in Rust's order: `exact=true&first=0&max=2&username=<username>`."""
    return {"exact": "true", "first": 0, "max": 2, "username": username}


def single_user(found: list[dict[str, Any]]) -> dict[str, Any] | None:
    """0 → None, 1 → that user, more → `KeycloakConflictError(409)` (never the first one)."""
    if len(found) > 1:
        raise KeycloakConflictError(409)
    return found[0] if found else None
