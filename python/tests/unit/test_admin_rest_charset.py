"""An admin REST 2xx JSON body is decoded as UTF-8 whatever its `charset` parameter says, and never
by guessing an encoding from the bytes (registry `ruby-admin-rest-charset`, python twin).

RFC 8259 §8.1: JSON exchanged between systems that are not part of a closed ecosystem MUST be
UTF-8; §11: no `charset` parameter is defined for `application/json` — adding one has no effect on
compliant recipients.

Measured on main f8b514c6 (users.search · users.get · groups.get answering 200):

- n1 `charset=utf-16` + UTF-8 `[]` — sync `KeycloakTransportError("Keycloak admin API returned an
  unusable response (TypeError)")` (requests decoded the bytes as UTF-16; groups.get
  `(JSONDecodeError)`); aio used it.
- n2 `charset=utf-16le` + `[]` in UTF-16LE — both mirrors used it (requests followed the charset,
  httpx's `json.loads(bytes)` guessed UTF-16 from the 0x00 bytes).
- n3 `charset=utf-32` + UTF-8 `[]` — as n1.
- n4 no charset + `[]` in UTF-16LE — aio used it (the guess); sync refused it.
- `charset=iso-8859-1` + UTF-8 `é` — sync read `Ã©` (it followed the charset); aio read `é`.
- a leading UTF-8 BOM — aio used it (`json.loads(bytes)` guesses utf-8-sig); sync refused it.
- bytes that are not UTF-8 — sync used them with U+FFFD (requests decodes with
  `errors="replace"`); aio refused them, groups.get with `(UnicodeDecodeError)`.

The rule, sync and aio alike: a body that is no UTF-8 JSON text gets exactly what the lane gives a
2xx body `not json` today — that error is the control here, measured on main and kept.

Batch v adds the media type and the empty body: a facade read uses a 2xx body only under a
Content-Type that is `application/json` by the token path's judge (`is_json_media_type` — ASCII case
ignored, SP · HTAB trimmed before the first `;`, a comma anywhere is not, no header is not), and
never a 0-byte or whitespace-only body (RFC 8259 §2 — not JSON text). Each refused cell is compared
with the `not json` control called first in the same test on the same surface — same class, same
message, and no message on the chain quotes the body. Measured on main f43ec4f5: every other media
type with a perfect JSON body was used (sync and aio); the empty bodies were already refused.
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
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.exceptions import KeycloakTransportError

from .test_admin_grant import LANES, _attempt, _chain

pytestmark = pytest.mark.usefixtures("fast_tls")

_TOKEN = (
    b'{"access_token":"eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln",'
    b'"token_type":"Bearer","expires_in":300}'
)
JSON = "application/json"
#: U+00E9 — the letter a charset-following decoder changes (`Ã©` in latin-1)
E_ACUTE = chr(0xE9)
#: the UTF-8 byte order mark — built from numbers, no escape involved
BOM = bytes([0xEF, 0xBB, 0xBF])
#: 0xC3 opens a two-byte UTF-8 sequence that 0x28 cannot end
BAD = bytes([0xC3, 0x28])

#: surface → (call, the JSON text it reads, the value it returns for that text, the lane's error
#: for a 2xx body `not json` — measured on main, both mirrors)
SURFACES: dict[str, tuple[Callable[[Any], Any], str, object, str]] = {
    "users.search (a list)": (
        lambda c: c.admin.users.search(),
        '[{"id":"u1","username":"' + E_ACUTE + '"}]',
        [{"id": "u1", "username": E_ACUTE}],
        "Keycloak admin API returned an unusable response (TypeError)",
    ),
    "users.get (an object)": (
        lambda c: c.admin.users.get("u1"),
        '{"id":"u1","username":"' + E_ACUTE + '"}',
        {"id": "u1", "username": E_ACUTE},
        "Keycloak admin API returned an unusable response (TypeError)",
    ),
    "groups.get (an object, read with response.json())": (
        lambda c: c.admin.groups.get("g1"),
        '{"id":"g1","name":"' + E_ACUTE + '"}',
        {"id": "g1", "name": E_ACUTE},
        "Keycloak admin API returned an unusable response (JSONDecodeError)",
    ),
}


def _utf8(text: str) -> bytes:
    return text.encode("utf-8")


def _utf16le(text: str) -> bytes:
    return text.encode("utf-16-le")


def _utf16be(text: str) -> bytes:
    return text.encode("utf-16-be")


#: cell → (Content-Type, the body for the surface's JSON text) — the value is used
USED_CELLS: dict[str, tuple[str, Callable[[str], bytes]]] = {
    "n1 charset=utf-16 over UTF-8": (JSON + "; charset=utf-16", _utf8),
    "n3 charset=utf-32 over UTF-8": (JSON + "; charset=utf-32", _utf8),
    "charset=iso-8859-1 over UTF-8": (JSON + "; charset=iso-8859-1", _utf8),
    "charset=utf-16le over UTF-8": (JSON + "; charset=utf-16le", _utf8),
    "control: no charset, UTF-8": (JSON, _utf8),
    "control: charset=utf-8": (JSON + "; charset=utf-8", _utf8),
}

#: cell → (Content-Type, the body for the surface's JSON text) — the lane's `not json` error
REFUSED_CELLS: dict[str, tuple[str, Callable[[str], bytes]]] = {
    "n2 charset=utf-16le over UTF-16LE": (JSON + "; charset=utf-16le", _utf16le),
    "n4 no charset over UTF-16LE": (JSON, _utf16le),
    "no charset over UTF-16BE": (JSON, _utf16be),
    "charset=utf-16be over UTF-16BE": (JSON + "; charset=utf-16be", _utf16be),
    "a leading UTF-8 BOM": (JSON, lambda text: BOM + _utf8(text)),
    "bytes that are not UTF-8": (JSON, lambda text: _utf8(text).replace(_utf8(E_ACUTE), BAD)),
    "control: not json": (JSON, lambda _text: b"not json"),
}

#: the text batch v's cells carry in the surface's name member — read back when used, and never
#: quoted by an error
MARKER = "v-marker"
#: surface → (perfect UTF-8 JSON holding the marker, the value it returns for that text)
MARKED: dict[str, tuple[str, object]] = {
    "users.search (a list)": (
        '[{"id":"u1","username":"' + MARKER + '"}]',
        [{"id": "u1", "username": MARKER}],
    ),
    "users.get (an object)": (
        '{"id":"u1","username":"' + MARKER + '"}',
        {"id": "u1", "username": MARKER},
    ),
    "groups.get (an object, read with response.json())": (
        '{"id":"g1","name":"' + MARKER + '"}',
        {"id": "g1", "name": MARKER},
    ),
}

#: cell → the Content-Type (None: no header) of a perfect JSON body — the lane's `not json` error
MEDIA_REFUSED: dict[str, str | None] = {
    "text/plain": "text/plain",
    "text/plain; charset=utf-8": "text/plain; charset=utf-8",
    "no Content-Type": None,
    "application/problem+json": "application/problem+json",
    "application/jsonx": "application/jsonx",
    "application/json, text/plain (one line)": "application/json, text/plain",
}

#: cell → a Content-Type that is `application/json` by the judge — the value is used
MEDIA_USED: dict[str, str] = {
    "APPLICATION/JSON": "APPLICATION/JSON",
    "application/json ;charset=utf-8": "application/json ;charset=utf-8",
}

#: cell → an `application/json` body that is no JSON text — the lane's `not json` error
EMPTY: dict[str, bytes] = {
    "a 0-byte body": b"",
    "only whitespace": b" \t\r\n ",
}

#: cell → the Content-Type (None: no header) of a 204 — it cannot contain content (RFC 9110
#: §15.3.5), so there is no JSON text: the lane's `not json` error
NO_CONTENT: dict[str, str | None] = {
    "204 with no Content-Type": None,
    "204 with Content-Type application/json": JSON,
}


@contextlib.contextmanager
def _idp(content_type: str | None, body: bytes, status: int = 200) -> Iterator[str]:
    """The token endpoint grants; every admin GET answers `status` with this Content-Type (None: no
    Content-Type line) and body (a 204 carries neither body nor Content-Length)."""

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _answer(self, kind: str | None, payload: bytes, code: int = 200) -> None:
            self.send_response(code)
            if kind is not None:
                self.send_header("Content-Type", kind)
            if code != 204:
                self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            if code != 204:
                self.wfile.write(payload)

        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            self._answer(JSON, _TOKEN)

        def do_GET(self) -> None:
            assert urlsplit(self.path).path.startswith("/admin/")
            self._answer(content_type, body, status)

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield f"http://127.0.0.1:{server.server_address[1]}"
    finally:
        server.shutdown()
        server.server_close()


async def _run(
    lane: str, surface: str, content_type: str | None, body: bytes, status: int = 200
) -> tuple[Any, Any]:
    """(result, error) — one admin call on a new client."""
    act = SURFACES[surface][0]
    with _idp(content_type, body, status) as url:
        cfg = KeycloakConfig(server_url=url, realm="r", client_id="c", client_secret="s")
        if lane == "sync":
            with KeycloakClient.create(cfg) as kc:
                return await _attempt(lane, kc, act)
        async with AsyncKeycloakClient.create(cfg) as akc:
            return await _attempt(lane, akc, act)


@pytest.mark.parametrize("cell", list(USED_CELLS))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_utf8_body_is_used_whatever_the_charset(
    lane: str, surface: str, cell: str
) -> None:
    content_type, encode = USED_CELLS[cell]
    _, text, value, _ = SURFACES[surface]
    result, err = await _run(lane, surface, content_type, encode(text))
    assert err is None, repr(err)
    assert result == value


@pytest.mark.parametrize("cell", list(REFUSED_CELLS))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_body_not_utf8_json_is_the_not_json_error(
    lane: str, surface: str, cell: str
) -> None:
    """Never decoded by the charset or a guess from the bytes — the lane's error for `not json`."""
    content_type, encode = REFUSED_CELLS[cell]
    _, text, _, not_json = SURFACES[surface]
    result, err = await _run(lane, surface, content_type, encode(text))
    assert type(err) is KeycloakTransportError, (repr(err), result)
    assert str(err) == not_json


async def _not_json_control(lane: str, surface: str) -> BaseException:
    """The lane's error for an `application/json` 2xx whose body is the 8 bytes `not json`."""
    result, control = await _run(lane, surface, JSON, b"not json")
    assert type(control) is KeycloakTransportError, (repr(control), result)
    return control


def _like_the_control(err: BaseException | None, control: BaseException, result: object) -> None:
    """The same class and message as the control, and nothing on the chain quotes the body."""
    assert err is not None, f"used: {result!r}"
    assert (type(err), str(err)) == (type(control), str(control)), repr(err)
    for link in [err, *_chain(err)]:
        assert MARKER not in str(link), repr(link)
        assert all(MARKER not in str(arg) for arg in link.args), repr(link)


@pytest.mark.parametrize("cell", list(MEDIA_USED))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_application_json_media_type_is_used(
    lane: str, surface: str, cell: str
) -> None:
    """ASCII case ignored, SP · HTAB before the first `;` trimmed — the token path's judge."""
    text, value = MARKED[surface]
    result, err = await _run(lane, surface, MEDIA_USED[cell], _utf8(text))
    assert err is None, repr(err)
    assert result == value


@pytest.mark.parametrize("cell", list(MEDIA_REFUSED))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_other_media_type_is_the_not_json_error(
    lane: str, surface: str, cell: str
) -> None:
    """A perfect JSON body under any other media type, or none, is not used."""
    control = await _not_json_control(lane, surface)
    text, _ = MARKED[surface]
    result, err = await _run(lane, surface, MEDIA_REFUSED[cell], _utf8(text))
    _like_the_control(err, control, result)


@pytest.mark.parametrize("cell", list(EMPTY))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_empty_body_is_the_not_json_error(
    lane: str, surface: str, cell: str
) -> None:
    """RFC 8259 §2: `JSON-text = ws value ws` — no value, no JSON text."""
    control = await _not_json_control(lane, surface)
    result, err = await _run(lane, surface, JSON, EMPTY[cell])
    _like_the_control(err, control, result)


@pytest.mark.parametrize("cell", list(NO_CONTENT))
@pytest.mark.parametrize("surface", list(SURFACES))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_204_is_the_not_json_error(
    lane: str, surface: str, cell: str
) -> None:
    """A facade read's 204 has no JSON text — python-keycloak's `{}` for a 204 is not a value."""
    control = await _not_json_control(lane, surface)
    result, err = await _run(lane, surface, NO_CONTENT[cell], b"", status=204)
    _like_the_control(err, control, result)
