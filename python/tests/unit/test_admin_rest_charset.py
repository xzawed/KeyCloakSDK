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

from .test_admin_grant import LANES, _attempt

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


@contextlib.contextmanager
def _idp(content_type: str, body: bytes) -> Iterator[str]:
    """The token endpoint grants; every admin GET answers 200 with this Content-Type and body."""

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _answer(self, kind: str, payload: bytes) -> None:
            self.send_response(200)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            self._answer(JSON, _TOKEN)

        def do_GET(self) -> None:
            assert urlsplit(self.path).path.startswith("/admin/")
            self._answer(content_type, body)

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield f"http://127.0.0.1:{server.server_address[1]}"
    finally:
        server.shutdown()
        server.server_close()


async def _run(lane: str, surface: str, content_type: str, body: bytes) -> tuple[Any, Any]:
    """(result, error) — one admin call on a new client."""
    act = SURFACES[surface][0]
    with _idp(content_type, body) as url:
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
