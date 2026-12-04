"""Introspection and the admin self-grant follow the token endpoint's Content-Type rule.

Measured on main `7d942fe2`: sync and aio took a 200 introspection answer labelled `text/plain`,
`text/html` or unlabelled as an introspection result, and the admin lane took a 200 `text/plain` ·
`text/html` · unlabelled token from its own grant and sent the admin request with it. The rule
(`test_token_content_type.py` is the grants' side):

- I1 · G — an error status carries the JSON-object body's `error` under the OAuth-code rule
  whatever the Content-Type, no header included.
- I2 · G — a 200 whose body is a JSON object with an `error` that is not null or `""` fails like the
  400 carrying it, whatever the Content-Type; it is judged first, so the code is carried.
- I3 · G — any other 200 is used only when its media type (the text before the first `;`, SP · HTAB
  trimmed, ASCII case ignored) is exactly `application/json`; otherwise `KeycloakAuthError` with no
  code, its message ending in `introspection response Content-Type is not application/json` (or
  `token response …` for the admin grant) — the received value is never echoed, and a refused
  admin grant sends no admin request. For introspection it comes before the body is read, so a
  body that is no JSON at all (form-encoded) is refused for its label.

The client secret is code-shaped (`zebrasecretjk`) — an IdP echoing it in `error` gets no code.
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
from keycloak_sdk.exceptions import KeycloakAuthError

from .test_admin_grant import _attempt
from .test_oauth_error_code_echo import _renderings
from .test_token_content_type import _idp

pytestmark = pytest.mark.usefixtures("fast_tls")

LANES = ("sync", "aio")
SECRET = "zebrasecretjk"
INTROSPECTED = "tok"
INTROSPECTION_SUFFIX = "introspection response Content-Type is not application/json"
TOKEN_SUFFIX = "token response Content-Type is not application/json"

ERR = b'{"error":"invalid_client","error_description":"x"}'
ACTIVE = b'{"active":true,"sub":"u1"}'
ECHO = b'{"error":"zebrasecretjk"}'
JWT = "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln"
TOKEN = ('{"access_token":"' + JWT + '","token_type":"Bearer","expires_in":300}').encode()
CLIENT_ERR = b'{"error":"invalid_client"}'

#: what a cell must come to — `"ok"`, an OAuth code, or None: no code (with the suffix unless
#: `SHOWN`, where the secret must not show)
_Want = str | None

#: cell → (status, Content-Type or None for no header, body, want)
INTROSPECTION_CELLS: dict[str, tuple[int, str | None, bytes, _Want]] = {
    "a1 400 application/json ERR": (400, "application/json", ERR, "invalid_client"),
    "a2 400 text/plain ERR": (400, "text/plain", ERR, "invalid_client"),
    "a3 400 no header ERR": (400, None, ERR, "invalid_client"),
    "a4 401 text/plain ERR": (401, "text/plain", ERR, "invalid_client"),
    "b2 201 text/plain ERR": (201, "text/plain", ERR, "invalid_client"),
    "c1 503 text/plain ERR": (503, "text/plain", ERR, "invalid_client"),
    "d1 200 text/plain ERR": (200, "text/plain", ERR, "invalid_client"),
    "d0 200 application/json ACTIVE": (200, "application/json", ACTIVE, "ok"),
    "d3 200 application/json; charset=utf-8 ACTIVE": (
        200,
        "application/json; charset=utf-8",
        ACTIVE,
        "ok",
    ),
    "d8 200 APPLICATION/JSON ACTIVE": (200, "APPLICATION/JSON", ACTIVE, "ok"),
    "d2 200 text/plain ACTIVE": (200, "text/plain", ACTIVE, None),
    "d7 200 text/html ACTIVE": (200, "text/html", ACTIVE, None),
    "d4 200 no header ACTIVE": (200, None, ACTIVE, None),
    "d9 200 application/jsonx ACTIVE": (200, "application/jsonx", ACTIVE, None),
    "d10 200 text/plain;charset=application/json ACTIVE": (
        200,
        "text/plain;charset=application/json",
        ACTIVE,
        None,
    ),
    "d5 200 text/plain error=invalid_client": (200, "text/plain", b"error=invalid_client", None),
    "d6 200 form active=true&sub=u1": (
        200,
        "application/x-www-form-urlencoded",
        b"active=true&sub=u1",
        None,
    ),
    "e4 400 text/plain echoed secret": (400, "text/plain", ECHO, None),
    "e2 200 text/plain echoed secret": (200, "text/plain", ECHO, None),
}

ADMIN_GRANT_CELLS: dict[str, tuple[int, str | None, bytes, _Want]] = {
    "g0 200 application/json TOKEN": (200, "application/json", TOKEN, "ok"),
    "g3 200 application/json; charset=utf-8 TOKEN": (
        200,
        "application/json; charset=utf-8",
        TOKEN,
        "ok",
    ),
    "g1 200 text/plain TOKEN": (200, "text/plain", TOKEN, None),
    "g2 200 no header TOKEN": (200, None, TOKEN, None),
    "g4 200 text/html TOKEN": (200, "text/html", TOKEN, None),
    "g5 200 text/plain invalid_client": (200, "text/plain", CLIENT_ERR, "invalid_client"),
    "g6 400 text/plain invalid_client": (400, "text/plain", CLIENT_ERR, "invalid_client"),
    "g7 200 text/plain echoed secret": (200, "text/plain", ECHO, None),
    "g8 200 text/plain;charset=application/json TOKEN": (
        200,
        "text/plain;charset=application/json",
        TOKEN,
        None,
    ),
}

#: cells whose body echoes the client secret — no code, and no rendering of the error shows it
SHOWN = {
    "e4 400 text/plain echoed secret",
    "e2 200 text/plain echoed secret",
    "g7 200 text/plain echoed secret",
}


def _config(url: str) -> KeycloakConfig:
    return KeycloakConfig(server_url=url, realm="r", client_id="c", client_secret=SECRET)


async def _call(lane: str, url: str, act: Callable[[Any], Any]) -> tuple[Any, Any]:
    if lane == "sync":
        with KeycloakClient.create(_config(url)) as kc:
            return await _attempt(lane, kc, act)
    async with AsyncKeycloakClient.create(_config(url)) as akc:
        return await _attempt(lane, akc, act)


def _judge(err: Any, want: _Want, suffix: str, cell: str) -> None:
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error == want, (err.error, str(err))
    if cell in SHOWN:
        for text in _renderings(err):
            assert SECRET not in text, text
    elif want is None:
        assert str(err).endswith(suffix), str(err)
        assert "text/" not in str(err) and "jsonx" not in str(err), str(err)


@pytest.mark.parametrize("cell", list(INTROSPECTION_CELLS))
@pytest.mark.parametrize("lane", LANES)
async def test_introspection_content_type_cell(lane: str, cell: str) -> None:
    status, content_type, body, want = INTROSPECTION_CELLS[cell]
    with _idp(status, content_type, body) as url:
        result, err = await _call(lane, url, lambda c: c.auth.introspect(INTROSPECTED))
    if want == "ok":
        assert err is None, repr(err)
        assert result.active is True
        return
    _judge(err, want, INTROSPECTION_SUFFIX, cell)


@contextlib.contextmanager
def _admin_idp(
    status: int, content_type: str | None, body: bytes
) -> Iterator[tuple[str, list[str]]]:
    """The token endpoint answers with exactly this status, Content-Type (none when None) and body;
    the admin users list answers `[]`. Yields the URL and the admin requests it received."""
    admin: list[str] = []
    lock = threading.Lock()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _answer(self, code: int, kind: str | None, payload: bytes) -> None:
            self.send_response(code)
            if kind is not None:
                self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            if urlsplit(self.path).path.endswith("/protocol/openid-connect/token"):
                self._answer(status, content_type, body)
            else:
                self._answer(404, "application/json", b"{}")

        def do_GET(self) -> None:
            path = urlsplit(self.path).path
            if path.startswith("/admin/"):
                with lock:
                    admin.append(path)
                self._answer(200, "application/json", b"[]")
            else:
                self._answer(404, "application/json", b"{}")

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield f"http://127.0.0.1:{server.server_address[1]}", admin
    finally:
        server.shutdown()
        server.server_close()


@pytest.mark.parametrize("cell", list(ADMIN_GRANT_CELLS))
@pytest.mark.parametrize("lane", LANES)
async def test_admin_grant_content_type_cell(lane: str, cell: str) -> None:
    status, content_type, body, want = ADMIN_GRANT_CELLS[cell]
    with _admin_idp(status, content_type, body) as (url, admin):
        result, err = await _call(lane, url, lambda c: c.admin.users.search())
        sent = list(admin)
    if want == "ok":
        assert err is None, repr(err)
        assert result == []
        assert sent == ["/admin/realms/r/users"], sent
        return
    _judge(err, want, TOKEN_SUFFIX, cell)
    assert sent == [], f"a refused grant sends no admin request: {sent}"
