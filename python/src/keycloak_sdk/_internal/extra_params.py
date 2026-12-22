"""The extra parameters a caller adds to an authorization URL -- checked, never rewritten.

Both mirrors' `authorization_url` call `checked_extra_params` right after the `redirect_uri` check,
before PKCE, state or nonce exist. Each entry is judged in the given order: name, reserved,
duplicate, value.

- Name: one or more of `A-Z a-z 0-9 . _ ~ -`. ASCII only, because Keycloak compares names ignoring
  case and Java folds U+017F to `S`: a name spelled with it would collide with `state`.
- Reserved: what the SDK sends itself, what would replace the request or move the answer, and
  secrets a URL would only leak (Keycloak 26.6 ignores those silently).
- Duplicate: Keycloak 26.6 answers `invalid_request` to a name given twice, case ignored.
- Value: a `str` that encodes to UTF-8. `""` is allowed and sent as `name=`.

A refusal is `KeycloakConfigError` with a fixed message: it may quote the (already checked) name,
never the value, and it has no cause.
"""

from __future__ import annotations

import re
from collections.abc import Mapping

from ..exceptions import KeycloakConfigError

NOT_A_MAP = "invalid extra authorization parameters: not a map of names to string values"
BAD_NAME = "invalid extra authorization parameter name"

RESERVED = frozenset(
    {
        "response_type",
        "client_id",
        "redirect_uri",
        "scope",
        "state",
        "nonce",
        "code_challenge",
        "code_challenge_method",
        "request",
        "request_uri",
        "response_mode",
        "client_secret",
        "client_assertion",
        "client_assertion_type",
        "code_verifier",
    }
)

_NAME = re.compile(r"[A-Za-z0-9._~-]+")
#: A `str` never holds a paired surrogate, so any of them has no UTF-8 form.
_SURROGATE = re.compile(r"[\U0000d800-\U0000dfff]")


def _plain(value: object) -> str | None:
    """The characters `value` holds, as a plain `str` -- `None` when it is not a `str`.

    `urlencode` sends `str(value)`, which a subclass may override (`class P(str, Enum)` gives
    "P.LOGIN"); reading the characters keeps the string sent the one that was checked."""
    return str.__str__(value) if isinstance(value, str) else None


def checked_extra_params(extra_params: object) -> dict[str, str]:
    """`extra_params` as a new dict once every entry passes -- `None` is no extras."""
    if extra_params is None:
        return {}
    if not isinstance(extra_params, Mapping):
        raise KeycloakConfigError(NOT_A_MAP)
    checked: dict[str, str] = {}
    seen: set[str] = set()
    for given_name, given_value in extra_params.items():
        name = _plain(given_name)
        if name is None or _NAME.fullmatch(name) is None:
            raise KeycloakConfigError(BAD_NAME)
        folded = name.lower()  # ASCII already, so this is ASCII folding
        if folded in RESERVED:
            raise KeycloakConfigError(f"extra authorization parameter not allowed: {name}")
        if folded in seen:
            raise KeycloakConfigError(f"duplicate extra authorization parameter: {name}")
        value = _plain(given_value)
        if value is None or _SURROGATE.search(value) is not None:
            raise KeycloakConfigError(f"invalid value for extra authorization parameter: {name}")
        seen.add(folded)
        checked[name] = value
    return checked
