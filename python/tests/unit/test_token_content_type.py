"""A 200 token response is used only when it is labelled `application/json` (RFC 6749 §5.1).

Measured on main `9b1b097d`: a 200 token response labelled `text/plain` was taken as a token by
every grant, sync and aio. The rule, the same cells in every lane that posts to the token endpoint:

- C-T1 — an error status (201, 4xx, 5xx) whose body is a JSON object carries its `error` under the
  OAuth-code rule whatever the Content-Type, no header included.
- C-T2 — a 200 whose body is a JSON object with an `error` that is not null or `""` fails like the
  400 carrying it, whatever the Content-Type. It is judged before C-T3, so the code is carried.
- C-T3 — any other 200 succeeds only when its media type (the text before the first `;`, trimmed,
  ASCII case ignored) is exactly `application/json`; otherwise `KeycloakAuthError` with no code,
  its message ending in `token response Content-Type is not application/json` — the received value
  is never echoed.

Python has no client-credentials token provider, so the grants are the whole surface here.
Introspection and the admin self-grant follow the same rule in
`test_introspection_admin_grant_content_type.py`.
"""

from __future__ import annotations

import contextlib
import threading
from collections.abc import Callable, Iterator
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.exceptions import KeycloakAuthError

from .test_admin_grant import _attempt

pytestmark = pytest.mark.usefixtures("fast_tls")

LANES = ("sync", "aio")
SUFFIX = "token response Content-Type is not application/json"

ERR = b'{"error":"invalid_grant","error_description":"x"}'
TOK = b'{"access_token":"t","token_type":"Bearer","expires_in":60}'

#: cell → (status, Content-Type or None for no header, body)
CELLS: dict[str, tuple[int, str | None, bytes]] = {
    "a1 400 application/json ERR": (400, "application/json", ERR),
    "a2 400 text/plain ERR": (400, "text/plain", ERR),
    "a3 400 no header ERR": (400, None, ERR),
    "b2 201 text/plain ERR": (201, "text/plain", ERR),
    "c1 503 text/plain ERR": (503, "text/plain", ERR),
    "d1 200 text/plain ERR": (200, "text/plain", ERR),
    "d2 200 text/plain TOK": (200, "text/plain", TOK),
    "d3 200 application/json; charset=utf-8 TOK": (200, "application/json; charset=utf-8", TOK),
    "d4 200 no header TOK": (200, None, TOK),
    "d0 200 application/json TOK": (200, "application/json", TOK),
}

#: cell → the code the error carries, `"ok"` for a success, or None for a coded-less refusal
EXPECTED: dict[str, str | None] = {
    "a1 400 application/json ERR": "invalid_grant",
    "a2 400 text/plain ERR": "invalid_grant",
    "a3 400 no header ERR": "invalid_grant",
    "b2 201 text/plain ERR": "invalid_grant",
    "c1 503 text/plain ERR": "invalid_grant",
    "d1 200 text/plain ERR": "invalid_grant",
    "d2 200 text/plain TOK": None,
    "d3 200 application/json; charset=utf-8 TOK": "ok",
    "d4 200 no header TOK": None,
    "d0 200 application/json TOK": "ok",
}

#: grant → the call (no nonce: the exchange checks no id_token here)
GRANTS: dict[str, Callable[[Any], Any]] = {
    "client_credentials_token": lambda c: c.auth.client_credentials_token(),
    "refresh": lambda c: c.auth.refresh("rt-sent"),
    "exchange_code": lambda c: c.auth.exchange_code("code-sent", "http://localhost/cb", "v" * 43),
}


@contextlib.contextmanager
def _idp(status: int, content_type: str | None, body: bytes) -> Iterator[str]:
    """Answers every POST with exactly this status, Content-Type (none when None) and body."""

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            self.send_response(status)
            if content_type is not None:
                self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield f"http://127.0.0.1:{server.server_address[1]}"
    finally:
        server.shutdown()
        server.server_close()


async def _call(lane: str, url: str, act: Callable[[Any], Any]) -> tuple[Any, Any]:
    cfg = KeycloakConfig(server_url=url, realm="r", client_id="c", client_secret="s3cr3t-value")
    if lane == "sync":
        with KeycloakClient.create(cfg) as kc:
            return await _attempt(lane, kc, act)
    async with AsyncKeycloakClient.create(cfg) as akc:
        return await _attempt(lane, akc, act)


@pytest.mark.parametrize("cell", list(CELLS))
@pytest.mark.parametrize("grant", list(GRANTS))
@pytest.mark.parametrize("lane", LANES)
async def test_token_content_type_cell(lane: str, grant: str, cell: str) -> None:
    status, content_type, body = CELLS[cell]
    with _idp(status, content_type, body) as url:
        result, err = await _call(lane, url, GRANTS[grant])
    want = EXPECTED[cell]
    if want == "ok":
        assert err is None, repr(err)
        assert result.access_token == "t"
        return
    assert isinstance(err, KeycloakAuthError), repr(err)
    assert err.error == want, (err.error, str(err))
    if want is None:
        assert str(err).endswith(SUFFIX), str(err)
        assert "text/plain" not in str(err)
