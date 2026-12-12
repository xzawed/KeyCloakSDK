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

The list reads (registry `admin-list-element-shape-divergent`): `users.search` · `groups.list` ·
`roles.list` · `realms.list` · `clients.find_by_client_id` use a 2xx body only when it is usable
UTF-8 JSON text (as above) whose top level is a JSON array and every element a JSON object — else
one error, `KeycloakTransportError(UNUSABLE_LIST)`, with no cause and no context. Measured on main
66ff862a (sync and aio alike): `[null]` · `[1]` · `["w-marker"]` · `[true]` · `[[]]` were returned
by users.search · roles.list · realms.list and refused by groups.list · find_by_client_id with
`(AttributeError)`; roles.list also returned `[]` for `null` · `{}`, the characters of a string, and
the bytes of `not json` as integers — a regression of the top-level rule; the other four refused
those with `(TypeError)` and a `LowerLibraryError` cause.

The gets (registry `python-admin-get-not-json-wording`, batch y4): `users.get` · `clients.get` ·
`realms.get` · `roles.get` · `groups.get` use a 2xx body only when it is usable UTF-8 JSON text
whose top level is a JSON object — else the same one error as the list reads, with no cause and no
context. Measured on main 9ae5b6e6 (sync and aio alike, 200 `application/json`): for `null` ·
`[]` · `[{}]` · `"x"` · `1` · `true` groups.get said `(AttributeError)` and for `{`
`(JSONDecodeError)`; the other four said `(TypeError)` for all seven — every get with a
`LowerLibraryError` cause.
"""

from __future__ import annotations

import contextlib
import json
import threading
from collections.abc import Callable, Iterator
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import parse_qs, urlsplit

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
        # `(JSONDecodeError)` on main 9ae5b6e6 — every other facade read said `(TypeError)` (y4)
        "Keycloak admin API returned an unusable response (TypeError)",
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


#: `first` (the page offset python-keycloak asks the children collection for) → (Content-Type, body)
Children = Callable[[int], tuple[str | None, bytes]]


@contextlib.contextmanager
def _idp(
    content_type: str | None, body: bytes, status: int = 200, children: Children | None = None
) -> Iterator[str]:
    """The token endpoint grants; every admin GET answers `status` with this Content-Type (None: no
    Content-Type line) and body (a 204 carries neither body nor Content-Length) — except, when
    `children` is given, a GET of a group's `/children`, which answers 200 with what `children`
    gives for the request's `first`."""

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
            target = urlsplit(self.path)
            assert target.path.startswith("/admin/")
            if children is not None and target.path.endswith("/children"):
                first = int(parse_qs(target.query).get("first", ["0"])[0])
                self._answer(*children(first))
                return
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
    return await _run_act(lane, SURFACES[surface][0], content_type, body, status)


async def _run_act(
    lane: str,
    act: Callable[[Any], Any],
    content_type: str | None,
    body: bytes,
    status: int = 200,
    children: Children | None = None,
) -> tuple[Any, Any]:
    """(result, error) — `act` on a new client against the fake IdP."""
    with _idp(content_type, body, status, children) as url:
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


# --- the list reads: top level and elements (registry admin-list-element-shape-divergent) -----

#: the one error of a facade list read whose 2xx body it cannot use — the message `users.search` and
#: `groups.list` already gave a body `not json` (measured on main 66ff862a, sync and aio)
UNUSABLE_LIST = "Keycloak admin API returned an unusable response (TypeError)"

#: the text the list cells hold — read back when used, quoted by no error
W_MARKER = "w-marker"

#: list read → (call, what it returns for a used body). `find_by_client_id` reads the clients list
#: and returns the id of the element whose `clientId` is "x" (None when none is).
LIST_READS: dict[str, tuple[Callable[[Any], Any], Callable[[list[Any]], object]]] = {
    "users.search": (lambda c: c.admin.users.search(), lambda items: items),
    "groups.list": (lambda c: c.admin.groups.list(), lambda items: items),
    "roles.list": (lambda c: c.admin.roles.list(), lambda items: items),
    "realms.list": (lambda c: c.admin.realms.list(), lambda items: items),
    "clients.find_by_client_id": (
        lambda c: c.admin.clients.find_by_client_id("x"),
        lambda items: next((i["id"] for i in items if i.get("clientId") == "x"), None),
    ),
}

#: cell → an `application/json` 200 body: an array holding an element that is not a JSON object
ELEMENT_REFUSED: dict[str, bytes] = {
    "[null]": b"[null]",
    "[1]": b"[1]",
    "[string]": b'["' + W_MARKER.encode() + b'"]',
    "[true]": b"[true]",
    "[false]": b"[false]",
    "[[]]": b"[[]]",
    "[[object]]": b'[[{"id":"' + W_MARKER.encode() + b'"}]]',
    "an object, then null": b'[{"id":"' + W_MARKER.encode() + b'"},null]',
    "an object, then a string": b'[{},"' + W_MARKER.encode() + b'"]',
}

#: cell → an `application/json` 200 body whose top level is not a JSON array
TOP_LEVEL_REFUSED: dict[str, bytes] = {
    "null": b"null",
    "an empty object": b"{}",
    "an object holding the marker": b'{"id":"' + W_MARKER.encode() + b'"}',
    "a string": b'"' + W_MARKER.encode() + b'"',
    "a number": b"0",
    "true": b"true",
}

#: cell → (Content-Type, body, status) of a 2xx that is no usable UTF-8 JSON text (batches t · v)
NO_JSON_TEXT: dict[str, tuple[str | None, bytes, int]] = {
    "not json": (JSON, b"not json", 200),
    "an array opening, then no JSON": (JSON, b"[x", 200),
    "a truncated array": (JSON, b'[{"id":"' + W_MARKER.encode() + b'"}', 200),
    "text/plain": ("text/plain", b'[{"id":"' + W_MARKER.encode() + b'"}]', 200),
    "a 0-byte body": (JSON, b"", 200),
    "a leading UTF-8 BOM": (JSON, BOM + b"[]", 200),
    "204": (None, b"", 204),
}

#: cell → the elements of a used `application/json` 200 body (every one a JSON object)
LIST_USED: dict[str, list[Any]] = {
    "[]": [],
    "[{}]": [{}],
    "[{w-marker: 1}]": [{W_MARKER: 1}],
    "two objects": [{"id": W_MARKER}, {"id": "c1", "clientId": "x"}],
}


def _unusable_list(err: BaseException | None, result: object) -> None:
    """The one error of a facade read (list or get), no cause, no context — nothing reachable holds
    the body."""
    assert err is not None, f"used: {result!r}"
    assert (type(err), str(err)) == (KeycloakTransportError, UNUSABLE_LIST), repr(err)
    assert err.__cause__ is None, repr(err.__cause__)
    assert err.__context__ is None, repr(err.__context__)
    for link in [err, *_chain(err)]:
        assert W_MARKER not in str(link), repr(link)
        assert all(W_MARKER not in str(arg) for arg in link.args), repr(link)


@pytest.mark.parametrize("cell", list(ELEMENT_REFUSED))
@pytest.mark.parametrize("read", list(LIST_READS))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_list_element_not_an_object_is_unusable(
    lane: str, read: str, cell: str
) -> None:
    """Every element of a list read's array is a JSON object — else the read's one error."""
    result, err = await _run_act(lane, LIST_READS[read][0], JSON, ELEMENT_REFUSED[cell])
    _unusable_list(err, result)


@pytest.mark.parametrize("cell", list(TOP_LEVEL_REFUSED))
@pytest.mark.parametrize("read", list(LIST_READS))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_list_top_level_not_an_array_is_unusable(
    lane: str, read: str, cell: str
) -> None:
    """roles.list returned `[]` for `null` · `{}` and the characters of a string (main 66ff862a)."""
    result, err = await _run_act(lane, LIST_READS[read][0], JSON, TOP_LEVEL_REFUSED[cell])
    _unusable_list(err, result)


@pytest.mark.parametrize("cell", list(NO_JSON_TEXT))
@pytest.mark.parametrize("read", list(LIST_READS))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_list_body_no_json_text_is_unusable(
    lane: str, read: str, cell: str
) -> None:
    """roles.list returned the body's bytes as integers for `not json` (main 66ff862a)."""
    content_type, body, status = NO_JSON_TEXT[cell]
    result, err = await _run_act(lane, LIST_READS[read][0], content_type, body, status)
    _unusable_list(err, result)


@pytest.mark.parametrize("cell", list(LIST_USED))
@pytest.mark.parametrize("read", list(LIST_READS))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_list_of_objects_is_used(lane: str, read: str, cell: str) -> None:
    act, returned = LIST_READS[read]
    items = LIST_USED[cell]
    result, err = await _run_act(lane, act, JSON, json.dumps(items).encode())
    assert err is None, repr(err)
    assert result == returned(items)


# --- the gets: the top level is an object (registry python-admin-get-not-json-wording) ----------

#: get → its call. Each reads one JSON object and returns it.
GETS: dict[str, Callable[[Any], Any]] = {
    "users.get": lambda c: c.admin.users.get("u1"),
    "clients.get": lambda c: c.admin.clients.get("c1"),
    "realms.get": lambda c: c.admin.realms.get("r1"),
    "roles.get": lambda c: c.admin.roles.get("n1"),
    "groups.get": lambda c: c.admin.groups.get("g1"),
}

#: cell → an `application/json` 200 body that is no usable JSON object — the gets' one error
GET_REFUSED: dict[str, bytes] = {
    "null": b"null",
    "an empty array": b"[]",
    "an array of an object": b'[{"id":"' + W_MARKER.encode() + b'"}]',
    "a string": b'"' + W_MARKER.encode() + b'"',
    "a number": b"1",
    "true": b"true",
    "an object opening, then no JSON": b"{",
    "a truncated object": b'{"id":"' + W_MARKER.encode() + b'"',
}

#: cell → the used `application/json` 200 body's object
GET_USED: dict[str, dict[str, Any]] = {
    "{}": {},
    "{id: w-marker}": {"id": W_MARKER},
}


@pytest.mark.parametrize("cell", list(GET_REFUSED))
@pytest.mark.parametrize("get", list(GETS))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_get_top_level_not_an_object_is_unusable(
    lane: str, get: str, cell: str
) -> None:
    """groups.get said `(AttributeError)` for `null` · `[]` and `(JSONDecodeError)` for `{` (main
    9ae5b6e6) — now the one error every other facade read gives a body `not json`."""
    result, err = await _run_act(lane, GETS[get], JSON, GET_REFUSED[cell])
    _unusable_list(err, result)


@pytest.mark.parametrize("cell", list(GET_USED))
@pytest.mark.parametrize("get", list(GETS))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_get_object_is_used(lane: str, get: str, cell: str) -> None:
    value = GET_USED[cell]
    result, err = await _run_act(lane, GETS[get], JSON, json.dumps(value).encode())
    assert err is None, repr(err)
    assert result == value


# groups.get on a group with `subGroupCount` reads its children in the same call — python-keycloak
# `get_group` → `get_group_children` → `__fetch_all`: `GET …/groups/g1/children?max=100&first=0`,
# then the next page while a page is full. Only the call's first 2xx is the object; every later 2xx
# is a list read (array of JSON objects). Batch y4's first cut judged them all as the object and
# refused every group with children (PM review of 4aed4832).

#: the group the subgroup cells' group GET answers
GROUP = {"id": "g1", "name": "g", "subGroupCount": 1}
#: a full first page of children (python-keycloak's `PAGE_SIZE`) — it asks for the next page
FULL_PAGE = [{"id": f"c{i}", "name": W_MARKER} for i in range(100)]


def _pages(first_page: bytes, next_page: bytes = b"[]") -> Children:
    """The children collection — `first_page` at `first=0`, `next_page` after it."""
    return lambda first: (JSON, first_page if first == 0 else next_page)


#: cell → (children, the `subGroups` groups.get fills from them)
SUBGROUPS_USED: dict[str, tuple[Children, list[Any]]] = {
    "one child": (_pages(b'[{"id":"c1","name":"child"}]'), [{"id": "c1", "name": "child"}]),
    "no child": (_pages(b"[]"), []),
    "a full page, then one more": (
        _pages(json.dumps(FULL_PAGE).encode(), b'[{"id":"c100"}]'),
        [*FULL_PAGE, {"id": "c100"}],
    ),
}

#: cell → children that are no array of JSON objects
SUBGROUPS_REFUSED: dict[str, Children] = {
    "[null]": _pages(b"[null]"),
    "[1]": _pages(b"[1]"),
    "an empty object": _pages(b"{}"),
    "an object holding the marker": _pages(b'{"id":"' + W_MARKER.encode() + b'"}'),
    "not json": _pages(b"{"),
    "a full page, then [null]": _pages(json.dumps(FULL_PAGE).encode(), b"[null]"),
}


@pytest.mark.parametrize("cell", list(SUBGROUPS_USED))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_get_group_children_are_a_list_read(lane: str, cell: str) -> None:
    """The group with `subGroups` filled, as main 9ae5b6e6 returned it."""
    children, subgroups = SUBGROUPS_USED[cell]
    result, err = await _run_act(
        lane, GETS["groups.get"], JSON, json.dumps(GROUP).encode(), children=children
    )
    assert err is None, repr(err)
    assert result == {**GROUP, "subGroups": subgroups}


@pytest.mark.parametrize("cell", list(SUBGROUPS_REFUSED))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_rest_charset_get_group_children_not_objects_is_unusable(
    lane: str, cell: str
) -> None:
    result, err = await _run_act(
        lane, GETS["groups.get"], JSON, json.dumps(GROUP).encode(), children=SUBGROUPS_REFUSED[cell]
    )
    _unusable_list(err, result)
