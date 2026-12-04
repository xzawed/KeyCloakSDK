"""A token or introspection body in which some JSON object names a member more than once cannot be
used (RFC 7493 §2.3 — names compared after unescaping, at any depth, inside arrays too).

Measured on main `aa0a5339`: every grant, introspection and the admin self-grant took such a body —
the last value won (`"active":false,…,"active":true` read active, `"access_token":"JA",…,
"access_token":"JB"` used JB, and the admin request went out with it) — and an error status whose
body named `error` twice carried the last one as the OAuth code. The rule, sync and aio alike:

- R1 — at 200 (`application/json`) the body is refused like one that is not UTF-8:
  `KeycloakAuthError`, no code, nothing in it used (the admin self-grant sends no admin request),
  the message ending `<token|introspection> response names a member more than once` and never
  quoting a name or value. The family's order is fixed: not UTF-8 → unpaired surrogate → repeated
  name.
- R2 — at an error status a body that cannot be used (a repeated name anywhere, not UTF-8, an
  unpaired surrogate escape) carries no OAuth code; the status still decides the verdict.
- R3 — at 200 a usable JSON object's `error` comes first, then the Content-Type (`application/json`
  only, whatever the body is), then the family above.
- R4 — a 200 body that is no JSON at all and is not labelled `application/json` ends with the
  Content-Type suffix on every lane (the grants and the admin self-grant said "unusable response").

The planted name `zq9name` must not show anywhere the error reaches.
"""

from __future__ import annotations

import contextlib
import threading
from collections.abc import Callable, Iterator
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import urlsplit

import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig
from keycloak_sdk._internal.jwt import JWT_MAX_BYTES
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.exceptions import KeycloakAuthError, TokenValidationError

from .test_admin_grant import _attempt
from .test_oauth_error_code_echo import _renderings

pytestmark = pytest.mark.usefixtures("fast_tls")

LANES = ("sync", "aio")
SECRET = "zebrasecretjk"
PLANTED = "zq9name"
JSON = "application/json"
JWT = "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln"
TOKF = ('"access_token":"' + JWT + '","token_type":"Bearer","expires_in":300').encode()
ACTIVE = b'"active":true,"sub":"u1"'
#: the JSON escape `\u` — built so no Python escape is involved
U = b"\\" + b"u"
#: 0xC3 opens a two-byte UTF-8 sequence that 0x28 cannot end
BAD = b"\xc3\x28"

#: surface → (call, the response kind its message names, the lane's own member)
SURFACES: dict[str, tuple[Callable[[Any], Any], str, bytes]] = {
    "client_credentials": (lambda c: c.auth.client_credentials_token(), "token", b"access_token"),
    "refresh": (lambda c: c.auth.refresh("rt-sent"), "token", b"access_token"),
    "exchange_code": (
        lambda c: c.auth.exchange_code("code-sent", "http://localhost/cb", "v" * 43),
        "token",
        b"access_token",
    ),
    "introspect": (lambda c: c.auth.introspect("opaque-1"), "introspection", b"active"),
    "admin": (lambda c: c.admin.users.search(), "token", b"access_token"),
}


def _base(surface: str) -> bytes:
    """The members of a body the surface uses — a token, or an active introspection result."""
    return ACTIVE if SURFACES[surface][1] == "introspection" else TOKF


def _own_twice(surface: str) -> bytes:
    """The surface's own member named twice — the second value differs from the first."""
    if SURFACES[surface][1] == "introspection":
        return b'"active":false,"sub":"u1","active":true'
    return b'"access_token":"JA","token_type":"Bearer","expires_in":300,"access_token":"JB"'


def _own_escaped_twice(surface: str) -> bytes:
    """The surface's own member again, its first letter written as a `\\u` escape."""
    if SURFACES[surface][1] == "introspection":
        return b'"active":false,"sub":"u1","' + U + b'0061ctive":true'
    return (
        b'"access_token":"JA","token_type":"Bearer","expires_in":300,"'
        + U
        + b'0061ccess_token":"JB"'
    )


#: cell → the body's members (inside the outer braces) for a surface
REFUSED_CELLS: dict[str, Callable[[str], bytes]] = {
    "top level: the lane's own member": _own_twice,
    "top level: the lane's own member, escaped": _own_escaped_twice,
    "top level: a planted name": lambda s: _base(s) + b',"zq9name":"zq9value","zq9name":2',
    "nested object": lambda s: _base(s) + b',"o":{"zq9name":1,"zq9name":2}',
    "object inside an array": lambda s: _base(s) + b',"q":[{"a":1},{"zq9name":1,"zq9name":2}]',
    "error then an empty error": lambda s: _base(s) + b',"error":"invalid_grant","error":""',
    "an empty error then error": lambda s: _base(s) + b',"error":"","error":"invalid_grant"',
    "error twice": lambda s: _base(s) + b',"error":"invalid_grant","error":"slow_down"',
    "escaped error beside error": lambda s: (
        _base(s) + b',"error":"","' + U + b'0065rror":"invalid_grant"'
    ),
}

#: controls on main and after — the same name in different objects is no repeat
CONTROL_CELLS: dict[str, Callable[[str], bytes]] = {
    "the same name in different objects": lambda s: (
        _base(s) + b',"p":{"a":1},"q":[{"a":2},{"a":3}]'
    ),
    "an object naming its parent's name": lambda s: _base(s) + b',"a":{"a":1}',
}


#: a Content-Type for the fake IdP — one field line, several in order (a tuple), or none (None)
ContentType = str | tuple[str, ...] | None


@contextlib.contextmanager
def _idp(
    status: int, content_type: ContentType, body: bytes
) -> Iterator[tuple[str, list[str]]]:
    """Every POST (token · introspection) answers with exactly this status, Content-Type field
    line(s) (none when None) and body; an admin GET answers `[]` and is recorded. Yields the URL and
    the admin GETs."""
    admin: list[str] = []
    lock = threading.Lock()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _answer(self, code: int, kind: ContentType, payload: bytes) -> None:
            self.send_response(code)
            for line in (kind,) if isinstance(kind, str) else kind or ():
                self.send_header("Content-Type", line)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            self._answer(status, content_type, body)

        def do_GET(self) -> None:
            path = urlsplit(self.path).path
            if path.startswith("/admin/"):
                with lock:
                    admin.append(path)
                self._answer(200, JSON, b"[]")
            else:
                self._answer(404, JSON, b"{}")

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield f"http://127.0.0.1:{server.server_address[1]}", admin
    finally:
        server.shutdown()
        server.server_close()


async def _run(
    lane: str, surface: str, status: int, content_type: ContentType, body: bytes
) -> tuple[Any, Any, list[str]]:
    """(result, error, admin GETs) — one call on a new client."""
    return await _call(lane, SURFACES[surface][0], status, content_type, body)


async def _call(
    lane: str, act: Callable[[Any], Any], status: int, content_type: ContentType, body: bytes
) -> tuple[Any, Any, list[str]]:
    """`_run` for any call — (result, error, admin GETs)."""
    with _idp(status, content_type, body) as (url, admin):
        cfg = KeycloakConfig(server_url=url, realm="r", client_id="c", client_secret=SECRET)
        if lane == "sync":
            with KeycloakClient.create(cfg) as kc:
                result, err = await _attempt(lane, kc, act)
        else:
            async with AsyncKeycloakClient.create(cfg) as akc:
                result, err = await _attempt(lane, akc, act)
        sent = list(admin)
    return result, err, sent


def _refused(err: Any, sent: list[str], suffix: str) -> None:
    """`KeycloakAuthError`, no code, the message ending in `suffix`, no admin request, and nothing
    planted in the body anywhere the error reaches."""
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error is None, (err.error, str(err))
    assert str(err).endswith(suffix), str(err)
    assert sent == [], f"a refused grant sends no admin request: {sent}"
    for text in _renderings(err):
        assert PLANTED not in text, text
        assert "zq9value" not in text, text


def _succeeded(surface: str, result: Any, err: Any, sent: list[str]) -> None:
    assert err is None, repr(err)
    if surface == "introspect":
        assert result.active is True
    elif surface == "admin":
        assert result == []
        assert sent == ["/admin/realms/r/users"], sent
    else:
        assert result.access_token == JWT


# --- R1: a repeated name at 200 ------------------------------------------------------------------


@pytest.mark.parametrize("cell", list(REFUSED_CELLS))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_repeated_member_name_at_200_is_refused(lane: str, surface: str, cell: str) -> None:
    body = b"{" + REFUSED_CELLS[cell](surface) + b"}"
    _, err, sent = await _run(lane, surface, 200, JSON, body)
    _refused(err, sent, f"{SURFACES[surface][1]} response names a member more than once")


@pytest.mark.parametrize("cell", list(CONTROL_CELLS))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_repeated_member_name_controls_still_succeed(
    lane: str, surface: str, cell: str
) -> None:
    """Controls — they succeed on main too."""
    body = b"{" + CONTROL_CELLS[cell](surface) + b"}"
    result, err, sent = await _run(lane, surface, 200, JSON, body)
    _succeeded(surface, result, err, sent)


#: the family's order — a body failing two gets the first one's refusal (controls: main already
#: judged UTF-8 and the surrogate before anything else at 200)
ORDER_CELLS: dict[str, tuple[Callable[[str], bytes], str]] = {
    "not UTF-8 and a repeated name": (
        lambda s: _base(s) + b',"zq9name":"' + BAD + b'","zq9name":1',
        "is not valid UTF-8",
    ),
    "an unpaired surrogate and a repeated name": (
        lambda s: _base(s) + b',"zq9name":"' + U + b'd800","zq9name":1',
        "holds an unpaired surrogate escape",
    ),
}


@pytest.mark.parametrize("cell", list(ORDER_CELLS))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_repeated_member_name_comes_after_utf8_and_the_surrogate(
    lane: str, surface: str, cell: str
) -> None:
    members, why = ORDER_CELLS[cell]
    _, err, sent = await _run(lane, surface, 200, JSON, b"{" + members(surface) + b"}")
    _refused(err, sent, f"{SURFACES[surface][1]} response {why}")


# --- R2: an error status whose body cannot be used carries no code -------------------------------

#: cell → (400 body, the code it carries)
ERROR_STATUS_CELLS: dict[str, tuple[bytes, str | None]] = {
    "error twice": (b'{"error":"invalid_grant","error":"temporarily_unavailable"}', None),
    "error twice, escaped": (b'{"error":"invalid_grant","' + U + b'0065rror":"slow_down"}', None),
    "a unique error beside a repeated member": (
        b'{"error":"invalid_grant","zq9name":1,"zq9name":2}',
        None,
    ),
    "a unique error beside a repeated nested member": (
        b'{"error":"invalid_grant","o":[{"zq9name":1,"zq9name":2}]}',
        None,
    ),
    "a unique error in a body that is not UTF-8": (
        b'{"error":"invalid_grant","error_description":"' + BAD + b'"}',
        None,
    ),
    "a unique error beside an unpaired surrogate escape": (
        b'{"error":"invalid_grant","error_description":"' + U + b'd800"}',
        None,
    ),
    # control — a usable body carries its code (main too)
    "control: a unique error": (
        b'{"error":"invalid_grant","p":{"a":1},"q":[{"a":2}]}',
        "invalid_grant",
    ),
}


@pytest.mark.parametrize("status", [400, 201])
@pytest.mark.parametrize("cell", list(ERROR_STATUS_CELLS))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_repeated_member_name_error_status_carries_no_code(
    lane: str, surface: str, cell: str, status: int
) -> None:
    """The status decides the verdict as before (the lane's error class, `HTTP <status>`); only the
    code goes empty. A 201 is an error status too (the success is 200 alone)."""
    body, code = ERROR_STATUS_CELLS[cell]
    _, err, sent = await _run(lane, surface, status, JSON, body)
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error == code, (err.error, str(err))
    assert f"HTTP {status}" in str(err), str(err)
    assert sent == [], sent
    for text in _renderings(err):
        assert PLANTED not in text, text


# --- R3 · R4: at 200 the Content-Type comes before the body is judged ----------------------------

#: cell → body for a surface, all labelled `text/plain`
CONTENT_TYPE_CELLS: dict[str, Callable[[str], bytes]] = {
    "a repeated error": lambda s: b"{" + _base(s) + b',"error":"","error":"invalid_grant"}',
    "a repeated planted name": lambda s: b"{" + _base(s) + b',"zq9name":1,"zq9name":2}',
    "not UTF-8": lambda s: b"{" + _base(s) + b',"x":"' + BAD + b'"}',
    "not UTF-8 beside an error": lambda s: b'{"error":"invalid_grant","x":"' + BAD + b'"}',
    "an unpaired surrogate escape beside an error": lambda s: (
        b'{"error":"invalid_grant","x":"' + U + b'd800"}'
    ),
    "not json": lambda s: b"not json",
    "an HTML page": lambda s: b"<html><body>503</body></html>",
}


@pytest.mark.parametrize("cell", list(CONTENT_TYPE_CELLS))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_repeated_member_name_content_type_comes_before_the_body(
    lane: str, surface: str, cell: str
) -> None:
    """A 200 `text/plain` is refused for its label whatever the body is — an unusable body names no
    `error` that counts, and one that is no JSON at all gets the same suffix (R4)."""
    _, err, sent = await _run(lane, surface, 200, "text/plain", CONTENT_TYPE_CELLS[cell](surface))
    _refused(err, sent, f"{SURFACES[surface][1]} response Content-Type is not application/json")


@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_repeated_member_name_control_a_usable_error_still_comes_first(
    lane: str, surface: str
) -> None:
    """Control (main too) — a usable JSON object's `error` at 200 is carried whatever the label."""
    body = b'{"error":"invalid_grant","p":{"a":1},"q":[{"a":2},{"a":3}]}'
    _, err, sent = await _run(lane, surface, 200, "text/plain", body)
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error == "invalid_grant", (err.error, str(err))
    assert sent == [], sent


# --- a leading BOM is unusable (family: not UTF-8 → leading BOM → surrogate → repeat) -------------

#: the UTF-8 byte order mark — built from numbers, no escape involved
BOM = bytes([0xEF, 0xBB, 0xBF])
#: the lane's ending for a 200 `application/json` body that is no JSON text
#: (`test_token_response_class` r12 — a BOM-less UTF-16 body)
NOT_JSON_TEXT = "is not valid JSON"

#: cell → the 200 `application/json` body for a surface, BOM first. Measured on main 1b6ac8b8: aio
#: used L1 (json.loads(bytes) reads utf-8-sig and drops the BOM), sync refused it only because
#: requests' text kept the BOM and python-keycloak then broke ("unusable response (TypeError)").
LEADING_BOM_200_CELLS: dict[str, Callable[[str], bytes]] = {
    "L1 a usable body": lambda s: BOM + b"{" + _base(s) + b"}",
    "L2 the lane's own member named twice": lambda s: BOM + b"{" + _own_twice(s) + b"}",
    "L2 a planted name twice": lambda s: (
        BOM + b"{" + _base(s) + b',"zq9name":"zq9value","zq9name":2}'
    ),
    "an error": lambda s: BOM + b'{"error":"invalid_grant"}',
}


@pytest.mark.parametrize("cell", list(LEADING_BOM_200_CELLS))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_leading_bom_at_200_json_is_refused_as_not_json(
    lane: str, surface: str, cell: str
) -> None:
    """N2 — refused like a body that is no JSON text: `KeycloakAuthError`, no code, nothing used,
    no admin request; never the repeated-name ending, never the `error` behind the BOM."""
    _, err, sent = await _run(lane, surface, 200, JSON, LEADING_BOM_200_CELLS[cell](surface))
    _refused(err, sent, f"{SURFACES[surface][1]} response {NOT_JSON_TEXT}")


@pytest.mark.parametrize("status", [400, 201])
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_leading_bom_at_an_error_status_carries_no_code(
    lane: str, surface: str, status: int
) -> None:
    """L3 · N3 — the status decides the verdict as for a body that is not UTF-8; only the code
    goes. Measured on main 1b6ac8b8: both mirrors carried `invalid_grant` at 400."""
    _, err, sent = await _run(lane, surface, status, JSON, BOM + b'{"error":"invalid_grant"}')
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error is None, (err.error, str(err))
    assert str(err) == f"Keycloak request failed: HTTP {status}", str(err)
    assert sent == [], sent


@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_leading_bom_at_200_text_plain_gets_the_content_type_ending(
    lane: str, surface: str
) -> None:
    """L4 · N4 — a BOM body has no `error` that counts, so the label decides."""
    _, err, sent = await _run(lane, surface, 200, "text/plain", BOM + b'{"error":"invalid_grant"}')
    _refused(err, sent, f"{SURFACES[surface][1]} response Content-Type is not application/json")


@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_leading_bom_comes_after_utf8(lane: str, surface: str) -> None:
    """L5 — not UTF-8 is judged before the BOM."""
    body = BOM + b"{" + _base(surface) + b',"x":"' + BAD + b'"}'
    _, err, sent = await _run(lane, surface, 200, JSON, body)
    _refused(err, sent, f"{SURFACES[surface][1]} response is not valid UTF-8")


@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_leading_bom_control_a_bom_inside_a_string_is_used(lane: str, surface: str) -> None:
    """Control (main too) — only a BOM at byte 0 counts; U+FEFF inside a string is JSON text."""
    body = b"{" + _base(surface) + b',"x":"' + BOM + b'"}'
    result, err, sent = await _run(lane, surface, 200, JSON, body)
    _succeeded(surface, result, err, sent)


#: body → why a 200 cannot use it, or None — the BOM's place in the family
LEADING_BOM_UNUSABLE: dict[bytes, str | None] = {
    BOM + b'{"a":1}': NOT_JSON_TEXT,
    BOM + b'{"a":1,"a":2}': NOT_JSON_TEXT,
    BOM + b'{"a":"' + U + b'dc00"}': NOT_JSON_TEXT,
    BOM + b'{"a":"' + BAD + b'"}': "is not valid UTF-8",
    BOM: NOT_JSON_TEXT,
    BOM + BOM + b'{"a":1}': NOT_JSON_TEXT,
    # only byte 0 counts — a BOM further in is a JSON verdict, not this family's
    b'{"a":"' + BOM + b'"}': None,
    b" " + BOM + b'{"a":1}': None,
    BOM[:2] + b'{"a":1}': "is not valid UTF-8",
}

#: error-status body (bytes, or text as python-keycloak may hand it) → the code read from it
LEADING_BOM_ERROR_MEMBER: dict[bytes | str, object] = {
    BOM + b'{"error":"invalid_grant"}': None,
    chr(0xFEFF) + '{"error":"invalid_grant"}': None,
    b'{"error":"invalid_grant","x":"' + BOM + b'"}': "invalid_grant",
}


@pytest.mark.parametrize("body", list(LEADING_BOM_UNUSABLE), ids=lambda b: b[:24].hex())
def test_leading_bom_judgement(body: bytes) -> None:
    from keycloak_sdk._internal.json_text import unusable

    assert unusable(body) == LEADING_BOM_UNUSABLE[body]


@pytest.mark.parametrize("body", list(LEADING_BOM_ERROR_MEMBER), ids=["bytes", "text", "inside"])
def test_leading_bom_error_member_reads_no_code(body: bytes | str) -> None:
    from keycloak_sdk._internal.lower import error_member

    assert error_member(body) == LEADING_BOM_ERROR_MEMBER[body]


@pytest.mark.parametrize("lane", LANES)
async def test_leading_bom_logout_error_status_carries_no_code(lane: str) -> None:
    """Logout reads an error status's code with the same reader, so a BOM body carries none there
    either — as logout's other unusable bodies already did. Measured on main 1b6ac8b8: both mirrors
    carried `invalid_grant`."""
    body = BOM + b'{"error":"invalid_grant"}'
    _, err, _ = await _call(lane, lambda c: c.auth.logout("rt-sent"), 400, JSON, body)
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error is None, (err.error, str(err))
    assert str(err) == "Keycloak request failed: HTTP 400", str(err)


# --- UTF-16 without a BOM: the error path refuses every body the 200 refuses ----------------------

#: test id → codec. Every byte of an ASCII body in UTF-16 is UTF-8 (0x00 between), so only the
#: 0x00 rule sees it — and `json.loads(bytes)` guessed the encoding and read it. Measured on
#: a4966771: at 400 both mirrors carried `invalid_grant`; at 200 it was already `is not valid JSON`.
UTF16 = {"utf16le": "utf-16-le", "utf16be": "utf-16-be"}


@pytest.mark.parametrize("codec", list(UTF16))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_nul_byte_utf16_error_status_carries_no_code(
    lane: str, surface: str, codec: str
) -> None:
    body = '{"error":"invalid_grant"}'.encode(UTF16[codec])
    _, err, sent = await _run(lane, surface, 400, JSON, body)
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error is None, (err.error, str(err))
    assert str(err) == "Keycloak request failed: HTTP 400", str(err)
    assert sent == [], sent


@pytest.mark.parametrize("codec", list(UTF16))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_nul_byte_utf16_at_200_is_refused_as_not_json(
    lane: str, surface: str, codec: str
) -> None:
    body = (b"{" + _base(surface) + b"}").decode().encode(UTF16[codec])
    _, err, sent = await _run(lane, surface, 200, JSON, body)
    _refused(err, sent, f"{SURFACES[surface][1]} response {NOT_JSON_TEXT}")


@pytest.mark.parametrize("codec", list(UTF16))
def test_utf16_judgement_guesses_no_encoding(codec: str) -> None:
    """`parsed` reads bytes as UTF-8 only; `error_member` refuses what `unusable` refuses."""
    from keycloak_sdk._internal.json_text import NOT_JSON, parsed, unusable
    from keycloak_sdk._internal.lower import error_member

    body = '{"error":"invalid_grant"}'.encode(UTF16[codec])
    assert unusable(body) == NOT_JSON_TEXT
    assert parsed(body) is NOT_JSON
    assert error_member(body) is None
    # controls — UTF-8 bytes and text still read
    assert parsed(b'{"error":"invalid_grant"}') == {"error": "invalid_grant"}
    assert parsed('{"error":"invalid_grant"}') == {"error": "invalid_grant"}
    assert error_member(b'{"error":"invalid_grant"}') == "invalid_grant"


# --- N: a body holding a 0x00 byte is unusable (pins — main already refused every cell) ----------
# The UTF-16 cells (no BOM — every other byte of an ASCII body is 0x00) are the two
# `test_nul_byte_utf16_*` above; these are the 0x00 bytes in a UTF-8 body.

#: the byte itself — built from a number, no escape involved
NUL = bytes([0])

#: cell → the 200 `application/json` body for a surface
NUL_BYTE_200_CELLS: dict[str, Callable[[str], bytes]] = {
    "after the value": lambda s: b"{" + _base(s) + b"}" + NUL,
    "inside a string": lambda s: b"{" + _base(s) + b',"x":"a' + NUL + b'b"}',
}

#: cell → an error-status body that would carry `invalid_grant` without the 0x00
NUL_BYTE_ERROR_CELLS: dict[str, bytes] = {
    "after the value": b'{"error":"invalid_grant"}' + NUL,
    "inside a string": b'{"error":"invalid_grant","x":"a' + NUL + b'b"}',
}


@pytest.mark.parametrize("cell", list(NUL_BYTE_200_CELLS))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_nul_byte_at_200_json_is_refused_as_not_json(
    lane: str, surface: str, cell: str
) -> None:
    """At 200 `application/json` the lane's not-JSON refusal: no token, no code, no admin request."""
    _, err, sent = await _run(lane, surface, 200, JSON, NUL_BYTE_200_CELLS[cell](surface))
    _refused(err, sent, f"{SURFACES[surface][1]} response {NOT_JSON_TEXT}")


@pytest.mark.parametrize("cell", list(NUL_BYTE_ERROR_CELLS))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_nul_byte_error_status_carries_no_code(lane: str, surface: str, cell: str) -> None:
    """At 400 the status decides the verdict; the body carries no OAuth code."""
    _, err, sent = await _run(lane, surface, 400, JSON, NUL_BYTE_ERROR_CELLS[cell])
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error is None, (err.error, str(err))
    assert str(err) == "Keycloak request failed: HTTP 400", str(err)
    assert sent == [], sent


@pytest.mark.parametrize("cell", list(NUL_BYTE_ERROR_CELLS))
def test_nul_byte_judgement(cell: str) -> None:
    from keycloak_sdk._internal.json_text import unusable
    from keycloak_sdk._internal.lower import error_member

    body = NUL_BYTE_ERROR_CELLS[cell]
    assert unusable(body) == NOT_JSON_TEXT
    assert error_member(body) is None


# --- C1: the Content-Type field given more than once ----------------------------------------------
# The predicate sees the field value as RFC 9110 §5.3 combines it — every line, in order, joined with
# ", " (requests and httpx both join) — and refuses any value holding a comma, even inside a
# quoted-string. Measured on main f8b514c6: D1–D4 and D6 were already refused (the join leaves
# `application/json, …` before the first `;`), D7–D9 were used (the comma sat after the `;`).

#: cell → the Content-Type field line(s) of the 200, in order
DUPLICATE_CONTENT_TYPE_CELLS: dict[str, tuple[str, ...]] = {
    "D1 json + json": (JSON, JSON),
    "D2 json + text/plain": (JSON, "text/plain"),
    "D3 text/plain + json": ("text/plain", JSON),
    "D4 json + json with a charset": (JSON, JSON + "; charset=utf-8"),
    "D6 one line: json, text/plain": (JSON + ", text/plain",),
    "D7 json with a charset + text/plain": (JSON + "; charset=utf-8", "text/plain"),
    "D8 one line: json with a charset, text/plain": (JSON + "; charset=utf-8, text/plain",),
    "D9 one line: a comma inside a quoted parameter": (JSON + '; x="a,b"',),
}

#: controls — one line the predicate takes (main too)
DUPLICATE_CONTENT_TYPE_CONTROLS: dict[str, tuple[str, ...]] = {
    "application/json": (JSON,),
    "with a charset": (JSON + "; charset=utf-8",),
    "Application/JSON": ("Application/JSON",),
    "padded with spaces": (" " + JSON + " ",),
}

NONCE = "n-sent"
#: the surfaces plus the code exchange that checks a nonce — the same grant, a second path
DUPLICATE_CONTENT_TYPE_SURFACES: dict[str, tuple[Callable[[Any], Any], str]] = {
    **{surface: (act, kind) for surface, (act, kind, _) in SURFACES.items()},
    "exchange_code with a nonce": (
        lambda c: c.auth.exchange_code("code-sent", "http://localhost/cb", "v" * 43, nonce=NONCE),
        "token",
    ),
}


def _usable_body(kind: str) -> bytes:
    return b"{" + (ACTIVE if kind == "introspection" else TOKF) + b"}"


@pytest.mark.parametrize("cell", list(DUPLICATE_CONTENT_TYPE_CELLS))
@pytest.mark.parametrize("surface", list(DUPLICATE_CONTENT_TYPE_SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_duplicate_content_type_at_200_is_refused(lane: str, surface: str, cell: str) -> None:
    """Every cell is refused like any 200 that is not `application/json`: no token, no code, no
    admin request, the lane's Content-Type ending."""
    act, kind = DUPLICATE_CONTENT_TYPE_SURFACES[surface]
    lines = DUPLICATE_CONTENT_TYPE_CELLS[cell]
    _, err, sent = await _call(lane, act, 200, lines, _usable_body(kind))
    _refused(err, sent, f"{kind} response Content-Type is not application/json")


@pytest.mark.parametrize("cell", list(DUPLICATE_CONTENT_TYPE_CONTROLS))
@pytest.mark.parametrize("surface", list(DUPLICATE_CONTENT_TYPE_SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_duplicate_content_type_controls_are_used(lane: str, surface: str, cell: str) -> None:
    """Controls (main too) — one `application/json` line is used. The nonce exchange gets past the
    Content-Type and stops at the nonce check (the body carries no id_token)."""
    act, kind = DUPLICATE_CONTENT_TYPE_SURFACES[surface]
    lines = DUPLICATE_CONTENT_TYPE_CONTROLS[cell]
    result, err, sent = await _call(lane, act, 200, lines, _usable_body(kind))
    if surface in SURFACES:
        _succeeded(surface, result, err, sent)
    else:
        assert isinstance(err, KeycloakAuthError), repr(err)
        assert str(err).endswith("missing id_token for nonce validation"), str(err)


@pytest.mark.parametrize("status", [400, 200])
@pytest.mark.parametrize("surface", list(DUPLICATE_CONTENT_TYPE_SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_duplicate_content_type_oauth_error_still_counts(
    lane: str, surface: str, status: int
) -> None:
    """A usable body's OAuth `error` counts at any Content-Type — lines `text/plain` +
    `application/json` still carry `invalid_grant` (main too)."""
    act, _ = DUPLICATE_CONTENT_TYPE_SURFACES[surface]
    lines = ("text/plain", JSON)
    _, err, sent = await _call(lane, act, status, lines, b'{"error":"invalid_grant"}')
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error == "invalid_grant", (err.error, str(err))
    assert f"HTTP {status}" in str(err), str(err)
    assert sent == [], sent


@pytest.mark.parametrize("cell", list(DUPLICATE_CONTENT_TYPE_CELLS))
async def test_duplicate_content_type_both_libraries_join_the_lines(cell: str) -> None:
    """What the predicate sees — requests (sync) and httpx (aio) join the lines with ", ", in
    order, as RFC 9110 §5.3 combines them."""
    import httpx
    import requests

    lines = DUPLICATE_CONTENT_TYPE_CELLS[cell]
    with _idp(200, lines, b"{}") as (url, _):
        with requests.Session() as session:
            synced = session.post(url + "/token", timeout=5).headers.get("content-type")
        async with httpx.AsyncClient() as client:
            awaited = (await client.post(url + "/token", timeout=5)).headers.get("content-type")
    assert synced == awaited == ", ".join(lines)


@pytest.mark.parametrize(
    ("content_type", "json"),
    [
        ("application/json, application/json", False),
        ("application/json; charset=utf-8, text/plain", False),
        ('application/json; x="a,b"', False),
        ("application/json,", False),
        (",application/json", False),
        ("application/json; charset=utf-8", True),
    ],
)
def test_duplicate_content_type_predicate_refuses_any_comma(
    content_type: str, json: bool
) -> None:
    from keycloak_sdk._internal.json_text import is_json_media_type

    assert is_json_media_type(content_type) is json


# --- E1: an id_token over the validator's cap is refused before anything decodes it --------------

#: the lane's existing cap (`_internal/jwt.py`) — E1 compares UTF-8 bytes with the validator's `>`
ID_TOKEN_CAP = JWT_MAX_BYTES
ID_TOKEN_CAP_ENDING = "token response id_token exceeds 256000 bytes"
#: the surfaces that read a token endpoint (introspection carries no id_token)
GRANTS = [surface for surface in SURFACES if SURFACES[surface][1] == "token"]


def _jwt_shaped(size: int) -> str:
    """`size` bytes shaped like a JWT — three base64url segments."""
    head, tail = "eyJhbGciOiJSUzI1NiJ9.", ".c2ln"
    return head + "A" * (size - len(head) - len(tail)) + tail


def _not_base64url(size: int) -> str:
    """`size` bytes whose first segment is no base64url — a decoder would fail on its first byte."""
    head, tail = "%%%%.", ".!"
    return head + "A" * (size - len(head) - len(tail)) + tail


def _multibyte(size: int) -> str:
    """At least `size` UTF-8 bytes of two-byte letters — fewer characters than the cap."""
    return chr(0xE9) * ((size + 1) // 2)


def _with_id_token(id_token: str, *, error: bool = False) -> bytes:
    """A token response carrying `id_token` (and, if asked, a usable OAuth `error` first)."""
    head = b'{"error":"invalid_grant",' if error else b"{"
    return head + TOKF + b',"id_token":"' + id_token.encode() + b'"}'


#: cell → the over-cap id_token
ID_TOKEN_CAP_CELLS: dict[str, Callable[[int], str]] = {
    "X1 shaped like a JWT": _jwt_shaped,
    "X2 first segment not base64url": _not_base64url,
    "two-byte letters": _multibyte,
}


@pytest.mark.parametrize("cell", list(ID_TOKEN_CAP_CELLS))
@pytest.mark.parametrize("surface", GRANTS)
@pytest.mark.parametrize("lane", LANES)
async def test_id_token_cap_refuses_an_over_cap_id_token(
    lane: str, surface: str, cell: str
) -> None:
    """X1 · X2 — no nonce: `KeycloakAuthError` (not the validation class), no code, nothing used,
    no admin request. Measured on a4966771: every surface used the token and passed the id_token
    on undecoded."""
    id_token = ID_TOKEN_CAP_CELLS[cell](ID_TOKEN_CAP + 1)
    assert len(id_token.encode()) > ID_TOKEN_CAP
    _, err, sent = await _run(lane, surface, 200, JSON, _with_id_token(id_token))
    assert not isinstance(err, TokenValidationError), repr(err)
    _refused(err, sent, ID_TOKEN_CAP_ENDING)


@pytest.mark.parametrize("lane", LANES)
async def test_id_token_cap_code_exchange_with_a_nonce(lane: str) -> None:
    """X3 — the nonce check never sees it. Measured on a4966771: `authorization code exchange
    failed: invalid id_token` (the validator's cap, under the nonce check)."""

    def act(c: Any) -> Any:
        return c.auth.exchange_code("code-sent", "http://localhost/cb", "v" * 43, nonce="n-sent")

    body = _with_id_token(_jwt_shaped(ID_TOKEN_CAP + 1))
    _, err, sent = await _call(lane, act, 200, JSON, body)
    assert not isinstance(err, TokenValidationError), repr(err)
    _refused(err, sent, ID_TOKEN_CAP_ENDING)


@pytest.mark.parametrize("surface", GRANTS)
@pytest.mark.parametrize("lane", LANES)
async def test_id_token_cap_exactly_at_the_cap_is_not_refused(lane: str, surface: str) -> None:
    """X4 — 256,000 bytes passes (`>`, not `>=`), no nonce: the token is used."""
    id_token = _jwt_shaped(ID_TOKEN_CAP)
    result, err, sent = await _run(lane, surface, 200, JSON, _with_id_token(id_token))
    _succeeded(surface, result, err, sent)
    if surface != "admin":
        assert result.id_token == id_token


@pytest.mark.parametrize("surface", GRANTS)
@pytest.mark.parametrize("lane", LANES)
async def test_id_token_cap_a_usable_error_comes_first(lane: str, surface: str) -> None:
    """X5 — a usable `error` at 200 fails like a 400 carrying it, before E1 (R3 order)."""
    body = _with_id_token(_jwt_shaped(ID_TOKEN_CAP + 1), error=True)
    _, err, sent = await _run(lane, surface, 200, JSON, body)
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error == "invalid_grant", (err.error, str(err))
    assert str(err) == "Keycloak request failed: HTTP 200 (invalid_grant)", str(err)
    assert sent == [], sent


@pytest.mark.parametrize("id_token", [None, 7, ["x"]], ids=["null", "a number", "an array"])
def test_id_token_cap_judges_only_a_string(id_token: object) -> None:
    """An id_token that is absent, null or not a string is not this rule."""
    from keycloak_sdk._internal.lower import oversized_id_token

    assert oversized_id_token({"access_token": "a"}) is None
    assert oversized_id_token({"access_token": "a", "id_token": id_token}) is None
    assert oversized_id_token(b"not a mapping") is None


# --- the judgement itself (`_internal/json_text.py`) ----------------------------------------------

#: JSON text → does some object in it name a member twice
NAMES_TWICE: dict[bytes, bool] = {
    b'{"a":1,"a":2}': True,
    b'{"a":1,"' + U + b'0061":2}': True,
    b'{"o":{"a":1,"a":1}}': True,
    b'[1,{"a":1,"b":2,"a":3}]': True,
    b'{"a":"x","b":[{"c":1},{"c":2,"c":3}]}': True,
    # names compare after unescaping only — a different name is no repeat
    b'{"a":1,"A":2,"' + U + b'0062":3}': False,
    b'{"a":{"a":1}}': False,
    b'[{"a":1},{"a":2}]': False,
    b'{"p":{"a":1},"q":[{"a":2},{"a":3}]}': False,
    b'{"a":"\\"a\\":1"}': False,
    b"[]": False,
    b"{}": False,
    b'"a"': False,
    # no JSON — a repeat is no verdict until the whole text parses
    b'{"a":1,"a":2': False,
    b"not json": False,
    b"[" * 100_000 + b"]" * 100_000: False,
}


def _short(text: bytes) -> str:
    """A test id — the 200 KB nesting cell's full text broke the node id."""
    return text[:40].decode("latin-1") + (f"...({len(text)} B)" if len(text) > 40 else "")


@pytest.mark.parametrize("text", list(NAMES_TWICE), ids=_short)
def test_repeated_member_name_judgement(text: bytes) -> None:
    from keycloak_sdk._internal.json_text import names_a_member_twice

    assert names_a_member_twice(text) is NAMES_TWICE[text]


#: body → why a 200 cannot use it (the first reason, in order), or None
UNUSABLE: dict[bytes, str | None] = {
    b'{"a":"' + BAD + b'","a":1}': "is not valid UTF-8",
    b'{"a":"\x00","a":1}': "is not valid JSON",
    b'{"a":"' + U + b'dc00","a":1}': "holds an unpaired surrogate escape",
    b'{"a":1,"a":2}': "names a member more than once",
    b'{"a":1}': None,
    b"not json": None,
}


@pytest.mark.parametrize("body", list(UNUSABLE))
def test_repeated_member_name_comes_last_in_the_family(body: bytes) -> None:
    from keycloak_sdk._internal.json_text import unusable

    assert unusable(body) == UNUSABLE[body]


#: error-status body (bytes, or text as python-keycloak may hand it) → the code read from it
ERROR_MEMBER: dict[bytes | str, object] = {
    b'{"error":"invalid_grant"}': "invalid_grant",
    '{"error":"invalid_grant"}': "invalid_grant",
    b'{"error":"invalid_grant","error":"slow_down"}': None,
    '{"error":"invalid_grant","error":"slow_down"}': None,
    b'{"error":"invalid_grant","o":{"x":1,"x":2}}': None,
    b'{"error":"invalid_grant","x":"' + BAD + b'"}': None,
    b'{"error":"invalid_grant","x":"' + U + b'd800"}': None,
    '{"error":"invalid_grant","x":"' + chr(0xD800) + '"}': None,
    b'["invalid_grant"]': None,
    b"": None,
}


@pytest.mark.parametrize("body", list(ERROR_MEMBER))
def test_repeated_member_name_error_member_reads_no_code_from_an_unusable_body(
    body: bytes | str,
) -> None:
    from keycloak_sdk._internal.lower import error_member

    assert error_member(body) == ERROR_MEMBER[body]


@pytest.mark.parametrize(
    ("content_type", "json"),
    [
        ("application/json", True),
        (" \tApplication/JSON ; charset=utf-8", True),
        ("application/json\x0b", False),
        ("application/json\xa0", False),
        ("\x0capplication/json", False),
        ("text/plain", False),
        (None, False),
    ],
)
def test_repeated_member_name_media_type_trims_sp_and_htab_only(
    content_type: str | None, json: bool
) -> None:
    """Control — the rule moved to `json_text` (from `lower._is_json_media_type`); the trim set did
    not."""
    from keycloak_sdk._internal.json_text import is_json_media_type

    assert is_json_media_type(content_type) is json
