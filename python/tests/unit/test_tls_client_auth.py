"""Secretless client authentication and `tls_client_auth` (RFC 8705 §2) — what goes on the wire.

Every request that identifies the client (the grants — client_credentials · authorization_code ·
refresh_token —, introspection, logout and admin's own client_credentials grant) is read off a real
HTTP server: the form fields as sent and the `Authorization` header. Without a configured secret
(default mode or `tls_client_auth`) the form carries `client_id` and **no** `client_secret` key —
not empty, not bare — and there is no `Authorization` header (Keycloak 26.6 `client-x509` refuses
HTTP Basic `id:` with 400 and introspection with 401). With a secret the placement is unchanged:
python-keycloak puts it in the form (`client_secret_post`), never in a header.

python-keycloak 7.1.1 is what builds these requests (`KeycloakOpenID._add_secret_key` adds the
field only when the secret is truthy; nothing sets `Authorization` on a grant) — this file pins
that, so a python-keycloak change that starts sending Basic or an empty `client_secret` fails here.
"""

from __future__ import annotations

import contextlib
import json
import threading
from collections.abc import AsyncIterator, Callable, Iterator
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import parse_qs

import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig, KeycloakConfigError, TlsClientAuth
from keycloak_sdk.aio import AsyncKeycloakClient

LANES = ("sync", "aio")
_OC = "/realms/r/protocol/openid-connect"
_GRANT = {
    "access_token": "tok-tls",
    "token_type": "Bearer",
    "expires_in": 300,
    "refresh_token": "rt-tls",
}


@dataclass
class _Sent:
    method: str
    path: str
    authorization: str | None
    form: dict[str, list[str]]


@dataclass
class _Idp:
    url: str = ""
    sent: list[_Sent] = field(default_factory=list)
    lock: threading.Lock = field(default_factory=threading.Lock)

    def seen(self) -> list[_Sent]:
        with self.lock:
            return list(self.sent)


def _answer(method: str, path: str) -> tuple[int, Any]:
    if method == "POST" and path == _OC + "/token":
        return 200, _GRANT
    if method == "POST" and path == _OC + "/token/introspect":
        return 200, {"active": False}
    if method == "POST" and path == _OC + "/logout":
        return 204, None
    if method == "GET" and path == "/admin/realms/r/users":
        return 200, []
    return 404, {"error": "not_found"}


def _handler(idp: _Idp) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args: Any) -> None:
            pass

        def _serve(self) -> None:
            length = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(length).decode("ascii", "replace") if length else ""
            path = self.path.partition("?")[0]
            with idp.lock:
                idp.sent.append(
                    _Sent(
                        self.command,
                        path,
                        self.headers.get("Authorization"),
                        # keep_blank_values — an empty `client_secret=` must show up as a key.
                        parse_qs(raw, keep_blank_values=True),
                    )
                )
            status, body = _answer(self.command, path)
            payload = b"" if body is None else json.dumps(body).encode()
            self.send_response(status)
            if body is not None:
                self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        do_GET = _serve
        do_POST = _serve

    return Handler


@contextlib.contextmanager
def _fake_idp() -> Iterator[_Idp]:
    idp = _Idp()
    server = ThreadingHTTPServer(("127.0.0.1", 0), _handler(idp))
    idp.url = f"http://127.0.0.1:{server.server_address[1]}"
    threading.Thread(target=server.serve_forever, args=(0.01,), daemon=True).start()
    try:
        yield idp
    finally:
        server.shutdown()
        server.server_close()


#: mode → the config fields beyond server_url · realm · client_id.
MODES: dict[str, dict[str, Any]] = {
    "secretless": {},
    "tls_client_auth": {"client_authentication": TlsClientAuth()},
    "secret": {"client_secret": "s3cret-post"},
}


def _config(url: str, mode: str) -> KeycloakConfig:
    return KeycloakConfig(server_url=url, realm="r", client_id="c", **MODES[mode])


@contextlib.asynccontextmanager
async def _client(lane: str, cfg: KeycloakConfig) -> AsyncIterator[Any]:
    if lane == "sync":
        with KeycloakClient.create(cfg) as kc:
            yield kc
    else:
        async with AsyncKeycloakClient.create(cfg) as akc:
            yield akc


async def _call(lane: str, act: Callable[[], Any]) -> Any:
    result = act()
    return await result if lane == "aio" else result


#: site → (the call, the path of the request that identifies the client).
SITES: dict[str, tuple[Callable[[Any], Any], str]] = {
    "client_credentials": (lambda kc: kc.auth.client_credentials_token(), _OC + "/token"),
    "authorization_code": (
        lambda kc: kc.auth.exchange_code("code-1", "https://app.example/cb", "verifier-1"),
        _OC + "/token",
    ),
    "refresh_token": (lambda kc: kc.auth.refresh("rt-1"), _OC + "/token"),
    "introspection": (lambda kc: kc.auth.introspect("tok-1"), _OC + "/token/introspect"),
    "logout": (lambda kc: kc.auth.logout("rt-1"), _OC + "/logout"),
    "admin_self_grant": (lambda kc: kc.admin.users.search(), _OC + "/token"),
}


async def _identifying_request(lane: str, mode: str, site: str) -> _Sent:
    act, path = SITES[site]
    with _fake_idp() as idp:
        async with _client(lane, _config(idp.url, mode)) as kc:
            await _call(lane, lambda: act(kc))
        sent = idp.seen()
    assert sent, "no request reached the server"
    assert sent[0].method == "POST"
    assert sent[0].path == path
    return sent[0]


def _assert_secretless_shape(request: _Sent) -> None:
    assert request.form.get("client_id") == ["c"]
    assert "client_secret" not in request.form
    assert "client_assertion" not in request.form
    assert request.authorization is None


_AUTH_SITES = [site for site in SITES if site != "admin_self_grant"]


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("site", _AUTH_SITES)
async def test_secretless_default_mode_sends_client_id_only(lane: str, site: str) -> None:
    _assert_secretless_shape(await _identifying_request(lane, "secretless", site))


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("site", list(SITES))
async def test_tls_client_auth_sends_client_id_only(lane: str, site: str) -> None:
    # admin included — in this mode its own grant is not refused (no secret is expected).
    _assert_secretless_shape(await _identifying_request(lane, "tls_client_auth", site))


@pytest.mark.parametrize("lane", LANES)
async def test_tls_client_auth_admin_uses_the_grant_it_obtained(lane: str) -> None:
    # The admin REST call that follows carries the bearer from that secretless grant — the header
    # capture above is live (a `None` there is not a broken recorder).
    with _fake_idp() as idp:
        async with _client(lane, _config(idp.url, "tls_client_auth")) as kc:
            assert await _call(lane, lambda: kc.admin.users.search()) == []
        sent = idp.seen()
    assert [(s.method, s.path, s.authorization) for s in sent] == [
        ("POST", _OC + "/token", None),
        ("GET", "/admin/realms/r/users", "Bearer tok-tls"),
    ]


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("site", list(SITES))
async def test_secretless_contrast_secret_stays_in_the_form(lane: str, site: str) -> None:
    # With a secret configured the placement is today's: in the form, no header.
    request = await _identifying_request(lane, "secret", site)
    assert request.form.get("client_id") == ["c"]
    assert request.form.get("client_secret") == ["s3cret-post"]
    assert request.authorization is None


@pytest.mark.parametrize("lane", LANES)
async def test_secretless_default_mode_admin_still_refuses(lane: str) -> None:
    with _fake_idp() as idp:
        async with _client(lane, _config(idp.url, "secretless")) as kc:
            with pytest.raises(KeycloakConfigError) as exc:
                await _call(lane, lambda: kc.admin.users.search())
        assert idp.seen() == []
    assert str(exc.value) == "admin API access requires client_secret (client-credentials grant)"


# --- configuration ---------------------------------------------------------------------------

_BASE = {"server_url": "https://kc.example", "realm": "r", "client_id": "c"}


def test_tls_client_auth_value() -> None:
    mode = TlsClientAuth()
    assert mode.method == "tls_client_auth"
    assert mode == TlsClientAuth()
    assert hash(mode) == hash(TlsClientAuth())
    assert repr(mode) == "TlsClientAuth()"


def test_tls_client_auth_is_off_by_default() -> None:
    assert KeycloakConfig(**_BASE).client_authentication is None


def test_tls_client_auth_without_tls_client_cert_is_allowed() -> None:
    # A mesh or proxy may present the certificate — the SDK does not require its own.
    cfg = KeycloakConfig(**_BASE, client_authentication=TlsClientAuth())
    assert cfg.client_authentication == TlsClientAuth()
    assert cfg.tls_client_cert is None


@pytest.mark.parametrize("secret", ["canary-secret-9f2", ""])
def test_tls_client_auth_with_client_secret_is_a_config_error(secret: str) -> None:
    with pytest.raises(KeycloakConfigError) as exc:
        KeycloakConfig(**_BASE, client_secret=secret, client_authentication=TlsClientAuth())
    assert str(exc.value) == (
        "client_secret must not be set when client authentication is tls_client_auth"
    )
    assert exc.value.__cause__ is None
    assert exc.value.__context__ is None
    if secret:
        assert secret not in repr(exc.value)
        assert secret not in str(exc.value.args)


@pytest.mark.parametrize("value", ["tls_client_auth", "canary-mode-7c1", object()])
def test_tls_client_auth_unknown_client_authentication_is_a_config_error(value: object) -> None:
    with pytest.raises(KeycloakConfigError) as exc:
        KeycloakConfig(**_BASE, client_authentication=value)  # type: ignore[arg-type]
    assert str(exc.value) == "client_authentication must be TlsClientAuth, PrivateKeyJwt or None"
    assert "canary-mode-7c1" not in repr(exc.value)


def test_tls_client_auth_shows_in_config_repr() -> None:
    shown = repr(KeycloakConfig(**_BASE, client_authentication=TlsClientAuth()))
    assert "client_authentication=TlsClientAuth()" in shown
    assert "client_authentication=None" in repr(KeycloakConfig(**_BASE))
