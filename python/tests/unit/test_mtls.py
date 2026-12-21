"""TLS trust anchor + client identity (mTLS) — `tls_ca_file` · `tls_client_cert` · `tls_client_key`.

A local HTTPS IdP that **requires** a client certificate signed by the test CA
(`fixtures/tls`, written by `scripts/test/gen-test-tls.sh`) serves the three lanes — token
grant, JWKS fetch, admin (its own client-credentials grant first, then the REST call) — for
the sync client and the aio mirror. Per lane: CA + identity → succeeds and the server saw the
client certificate; unset → fails on the untrusted server certificate (today's behaviour, a
control); CA without an identity → fails at the handshake. Neither failure reaches the request
handler.

The key fixtures carry the marker `TESTING KEY` (secret scanners) — swapped back into a temp file.
"""

from __future__ import annotations

import json
import ssl
import threading
import time
import warnings
from collections.abc import Iterator
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

import pytest

from keycloak_sdk import KeycloakConfig
from keycloak_sdk.aio.client import AsyncKeycloakClient
from keycloak_sdk.client import KeycloakClient
from keycloak_sdk.exceptions import KeycloakConfigError, KeycloakSdkError

FIXTURES = Path(__file__).parent / "fixtures" / "tls"
REALM = "r"
CLIENT_CN = "keycloaksdk-test-client"
TOKEN_BODY = {"access_token": "tok-mtls", "token_type": "Bearer", "expires_in": 300}


def _swapped_key(name: str, into: Path) -> str:
    text = (FIXTURES / name).read_text(encoding="ascii").replace("TESTING KEY", "PRIVATE KEY")
    path = into / name
    path.write_text(text, encoding="ascii")
    return str(path)


@pytest.fixture(scope="module")
def keys(tmp_path_factory: pytest.TempPathFactory) -> dict[str, str]:
    tmp = tmp_path_factory.mktemp("mtls")
    return {
        "ca": str(FIXTURES / "ca.pem"),
        "server": str(FIXTURES / "server.pem"),
        "server_key": _swapped_key("server-key.pem", tmp),
        "client": str(FIXTURES / "client.pem"),
        "client_key": _swapped_key("client-key.pem", tmp),
    }


@dataclass
class MtlsIdp:
    url: str
    hits: list[tuple[str, str, str | None]] = field(default_factory=list)  # (method, path, CN)
    handshake_failures: list[str] = field(default_factory=list)

    def failure_seen(self, needle: str, wait: float = 3.0) -> bool:
        deadline = time.monotonic() + wait
        while time.monotonic() < deadline:
            if any(needle in f for f in self.handshake_failures):
                return True
            time.sleep(0.02)
        return False


def _peer_cn(sock: Any) -> str | None:
    cert = sock.getpeercert()
    for rdn in (cert or {}).get("subject", ()):
        for key, value in rdn:
            if key == "commonName":
                return str(value)
    return None


def _handler(idp: MtlsIdp) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        def setup(self) -> None:
            try:
                self.request.do_handshake()
            except (ssl.SSLError, OSError) as exc:
                idp.handshake_failures.append(str(exc))
                raise
            super().setup()

        def log_message(self, *_args: Any) -> None:
            pass

        def _reply(self, body: object) -> None:
            idp.hits.append((self.command, self.path, _peer_cn(self.request)))
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)
            data = json.dumps(body).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self) -> None:
            if self.path.endswith("/protocol/openid-connect/certs"):
                self._reply({"keys": []})
            else:  # /admin/realms/r/users?...
                self._reply([])

        def do_POST(self) -> None:  # the token endpoint (auth grant · admin's own grant)
            self._reply(TOKEN_BODY)

    return Handler


class _MtlsServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, context: ssl.SSLContext, handler: type[BaseHTTPRequestHandler]) -> None:
        super().__init__(("127.0.0.1", 0), handler)
        self.context = context

    def get_request(self) -> tuple[Any, Any]:
        sock, addr = self.socket.accept()
        sock.settimeout(5)
        # The handshake runs in the handler thread (`Handler.setup`), not in the accept loop.
        return self.context.wrap_socket(sock, server_side=True, do_handshake_on_connect=False), addr

    def handle_error(self, *_args: Any) -> None:
        pass


@pytest.fixture
def mtls_idp(keys: dict[str, str]) -> Iterator[MtlsIdp]:
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(keys["server"], keys["server_key"])
    context.load_verify_locations(keys["ca"])
    context.verify_mode = ssl.CERT_REQUIRED
    idp = MtlsIdp(url="")
    server = _MtlsServer(context, _handler(idp))
    idp.url = f"https://127.0.0.1:{server.server_address[1]}"
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield idp
    server.shutdown()
    server.server_close()


def _config(idp: MtlsIdp, keys: dict[str, str], setting: str) -> KeycloakConfig:
    tls: dict[str, str] = {}
    if setting in ("ca+identity", "ca only"):
        tls["tls_ca_file"] = keys["ca"]
    if setting == "ca+identity":
        tls["tls_client_cert"] = keys["client"]
        tls["tls_client_key"] = keys["client_key"]
    return KeycloakConfig(
        server_url=idp.url,
        realm=REALM,
        client_id="c",
        client_secret="s3cret",
        read_timeout=5.0,
        **tls,  # type: ignore[arg-type]
    )


def _sync_call(client: KeycloakClient, lane: str) -> object:
    if lane == "token":
        return client.auth.client_credentials_token()
    if lane == "jwks":
        return client.auth._fetch_jwks()
    return client.admin.users.search("x")


async def _aio_call(client: AsyncKeycloakClient, lane: str) -> object:
    if lane == "token":
        return await client.auth.client_credentials_token()
    if lane == "jwks":
        return await client.auth._afetch_jwks()
    return await client.admin.users.search("x")


#: What each lane must have sent, in order — admin grants itself before the REST call.
EXPECTED = {
    "token": [("POST", f"/realms/{REALM}/protocol/openid-connect/token")],
    "jwks": [("GET", f"/realms/{REALM}/protocol/openid-connect/certs")],
    "admin": [
        ("POST", f"/realms/{REALM}/protocol/openid-connect/token"),
        ("GET", f"/admin/realms/{REALM}/users?first=0&max=100&username=x"),
    ],
}
LANES = list(EXPECTED)


def _assert_presented_identity(idp: MtlsIdp, lane: str) -> None:
    assert [(m, p) for m, p, _ in idp.hits] == EXPECTED[lane]
    assert {cn for _, _, cn in idp.hits} == {CLIENT_CN}


def _assert_refused(idp: MtlsIdp, err: BaseException, setting: str) -> None:
    assert isinstance(err, KeycloakSdkError), repr(err)
    assert idp.hits == [], "a request reached the handler without a verified handshake"
    # ca only: the server refuses a handshake without a client certificate. unset: the client
    # refuses the server certificate first — the server sees an unknown-CA alert (requests) or a
    # bare EOF (httpx), never the missing client certificate.
    no_identity = "PEER_DID_NOT_RETURN_A_CERTIFICATE"
    if setting == "unset":
        assert idp.failure_seen(""), "the server saw no handshake at all"
        assert not any(no_identity in f for f in idp.handshake_failures)
    else:
        assert idp.failure_seen(no_identity), idp.handshake_failures


# --- sync -----------------------------------------------------------------------------------


@pytest.mark.parametrize("lane", LANES)
def test_mtls_sync_ca_and_identity_succeeds(
    lane: str, mtls_idp: MtlsIdp, keys: dict[str, str]
) -> None:
    with KeycloakClient.create(_config(mtls_idp, keys, "ca+identity")) as client:
        _sync_call(client, lane)
    _assert_presented_identity(mtls_idp, lane)


@pytest.mark.parametrize("setting", ["unset", "ca only"])
@pytest.mark.parametrize("lane", LANES)
def test_mtls_sync_without_trust_or_identity_fails(
    lane: str, setting: str, mtls_idp: MtlsIdp, keys: dict[str, str]
) -> None:
    with (
        KeycloakClient.create(_config(mtls_idp, keys, setting)) as client,
        pytest.raises(KeycloakSdkError) as info,
    ):
        _sync_call(client, lane)
    _assert_refused(mtls_idp, info.value, setting)


# --- aio ------------------------------------------------------------------------------------


@pytest.mark.parametrize("lane", LANES)
async def test_mtls_aio_ca_and_identity_succeeds(
    lane: str, mtls_idp: MtlsIdp, keys: dict[str, str]
) -> None:
    async with AsyncKeycloakClient.create(_config(mtls_idp, keys, "ca+identity")) as client:
        await _aio_call(client, lane)
    _assert_presented_identity(mtls_idp, lane)


@pytest.mark.parametrize("setting", ["unset", "ca only"])
@pytest.mark.parametrize("lane", LANES)
async def test_mtls_aio_without_trust_or_identity_fails(
    lane: str, setting: str, mtls_idp: MtlsIdp, keys: dict[str, str]
) -> None:
    async with AsyncKeycloakClient.create(_config(mtls_idp, keys, setting)) as client:
        with pytest.raises(KeycloakSdkError) as info:
            await _aio_call(client, lane)
    _assert_refused(mtls_idp, info.value, setting)


# --- no deprecated httpx options reach the consumer -----------------------------------------


@pytest.mark.parametrize("lane", LANES)
async def test_mtls_configured_clients_emit_no_deprecation_warning(
    lane: str, mtls_idp: MtlsIdp, keys: dict[str, str]
) -> None:
    """httpx 0.28 deprecates `verify=<str>` and `cert=` (DeprecationWarning) — python-keycloak
    builds an `httpx.AsyncClient` for every connection, sync clients included. The SDK hands
    httpx an `ssl.SSLContext` instead, so a consumer running with `-W error` is not broken."""
    config = _config(mtls_idp, keys, "ca+identity")
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")
        with KeycloakClient.create(config) as client:
            _sync_call(client, lane)
        async with AsyncKeycloakClient.create(config) as aclient:
            await _aio_call(aclient, lane)
    deprecations = [w for w in caught if issubclass(w.category, DeprecationWarning)]
    assert deprecations == [], [str(w.message) for w in deprecations]


# --- config ---------------------------------------------------------------------------------

TLS_FIELDS = ("tls_ca_file", "tls_client_cert", "tls_client_key")


def _base(**tls: Any) -> KeycloakConfig:
    return KeycloakConfig(server_url="https://kc.example", realm=REALM, client_id="c", **tls)


def test_mtls_config_unset_by_default() -> None:
    config = _base()
    assert (config.tls_ca_file, config.tls_client_cert, config.tls_client_key) == (None,) * 3


def test_mtls_config_accepts_readable_files(keys: dict[str, str]) -> None:
    config = _base(
        tls_ca_file=keys["ca"], tls_client_cert=keys["client"], tls_client_key=keys["client_key"]
    )
    assert config.tls_client_key == keys["client_key"]


def test_mtls_config_accepts_a_certificate_without_a_separate_key(
    keys: dict[str, str], tmp_path: Path
) -> None:
    combined = tmp_path / "combined.pem"
    combined.write_text(
        Path(keys["client"]).read_text() + Path(keys["client_key"]).read_text(), encoding="ascii"
    )
    assert _base(tls_client_cert=str(combined)).tls_client_cert == str(combined)


@pytest.fixture
def combined_pem(keys: dict[str, str], tmp_path: Path) -> str:
    """The client certificate and its key in one PEM file."""
    combined = tmp_path / "combined.pem"
    combined.write_text(
        Path(keys["client"]).read_text() + Path(keys["client_key"]).read_text(), encoding="ascii"
    )
    return str(combined)


async def test_mtls_combined_pem_presents_the_identity_sync_and_aio(
    mtls_idp: MtlsIdp, keys: dict[str, str], combined_pem: str
) -> None:
    config = KeycloakConfig(
        server_url=mtls_idp.url,
        realm=REALM,
        client_id="c",
        client_secret="s3cret",
        read_timeout=5.0,
        tls_ca_file=keys["ca"],
        tls_client_cert=combined_pem,
    )
    with KeycloakClient.create(config) as client:
        client.auth.client_credentials_token()
    async with AsyncKeycloakClient.create(config) as aclient:
        await aclient.auth.client_credentials_token()
    assert [(m, cn) for m, _, cn in mtls_idp.hits] == [("POST", CLIENT_CN)] * 2


def test_mtls_config_refuses_a_file_it_cannot_open(
    keys: dict[str, str], monkeypatch: pytest.MonkeyPatch
) -> None:
    """A regular file the process may not read (ACL / mode) — opening is the measurement."""

    def denied(*_args: Any, **_kwargs: Any) -> Any:
        raise PermissionError(13, "denied", keys["ca"])

    monkeypatch.setattr("keycloak_sdk.config.open", denied, raising=False)
    with pytest.raises(KeycloakConfigError) as info:
        _base(tls_ca_file=keys["ca"])
    assert str(info.value) == "tls_ca_file is not a readable file"
    assert info.value.__cause__ is None


@pytest.mark.parametrize("name", TLS_FIELDS)
@pytest.mark.parametrize("kind", ["missing", "directory", "empty string"])
def test_mtls_config_refuses_a_path_that_is_not_a_readable_file(
    name: str, kind: str, keys: dict[str, str], tmp_path: Path
) -> None:
    secret_dir = tmp_path / "secret-dir-name"
    secret_dir.mkdir()
    bad = {
        "missing": str(tmp_path / "secret-missing.pem"),
        "directory": str(secret_dir),
        "empty string": "",
    }[kind]
    tls = {"tls_client_cert": keys["client"]} if name == "tls_client_key" else {}
    tls[name] = bad
    with pytest.raises(KeycloakConfigError) as info:
        _base(**tls)
    assert str(info.value) == f"{name} is not a readable file"
    assert info.value.__cause__ is None


def test_mtls_config_refuses_a_key_without_a_certificate(keys: dict[str, str]) -> None:
    with pytest.raises(KeycloakConfigError) as info:
        _base(tls_client_key=keys["client_key"])
    assert str(info.value) == "tls_client_key requires tls_client_cert"


@pytest.mark.parametrize("name", TLS_FIELDS)
def test_mtls_config_refuses_a_non_string_path(name: str, keys: dict[str, str]) -> None:
    tls: dict[str, Any] = {"tls_client_cert": keys["client"]} if name == "tls_client_key" else {}
    tls[name] = Path(keys["ca"])
    with pytest.raises(KeycloakConfigError) as info:
        _base(**tls)
    assert str(info.value) == f"{name} is not a readable file"


@pytest.mark.parametrize("which", ["certificate", "key", "ca"])
def test_mtls_unloadable_pem_is_a_config_error_naming_the_field(
    which: str, keys: dict[str, str], tmp_path: Path
) -> None:
    junk = tmp_path / "junk.pem"
    junk.write_text("not a pem\n", encoding="ascii")
    tls = {"tls_client_cert": keys["client"], "tls_client_key": keys["client_key"]}
    if which == "ca":
        tls["tls_ca_file"] = str(junk)
        expected = "tls_ca_file could not be loaded as PEM certificates"
    else:
        tls["tls_client_cert" if which == "certificate" else "tls_client_key"] = str(junk)
        expected = "tls_client_cert/tls_client_key could not be loaded as a PEM certificate and key"
    with pytest.raises(KeycloakConfigError) as info:
        KeycloakClient.create(_base(**tls))
    assert str(info.value) == expected
    assert info.value.__cause__ is None
