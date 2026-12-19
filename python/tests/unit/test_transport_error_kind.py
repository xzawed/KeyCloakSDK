"""연결 실패의 종류가 메시지에 실린다 — `Can't connect to server: <종류>`(등록부
python-transport-errors-indistinct, sync·aio).

python-keycloak 은 requests·httpx 의 실패를 무엇이든 `KeycloakConnectionError("Can't connect to
server")` 로 감싼다 — 연결 거부 · 타임아웃 · TLS 실패 · DNS 실패가 경계에서 같은 문장이었다.
JWKS 조회(상류를 거치지 않는 직접 GET)는 하위 예외의 문장을 그대로 실어 호스트·포트를 옮겼다
(`JWKS fetch failed: HTTPConnectionPool(host='127.0.0.1', port=…)`).

종류는 원인 사슬(`__cause__` · 숨긴 `__context__` · 예외 그룹의 구성원)에서 하위 예외의 **타입**
으로 가리고, 고정 문자열이다 — `timed out` > `DNS resolution failed` > `TLS error` >
`connection refused`(requests 의 `ConnectTimeout` 은 `ConnectionError` 이기도 하다 — 타임아웃이
이긴다). 가릴 수 없으면 예전 문장 그대로다. 클래스(`KeycloakTransportError`)와 원인 사슬은 그대로다.

실제 소켓으로 잰다: 거부 = 묶었다 닫은 포트 · 타임아웃 = 받고 답하지 않는 리스너 · TLS =
평문 리스너에 `https://` · DNS = RFC 6761 `.invalid` 호스트. ⚠️ DNS 는 `socket.getaddrinfo` 에서
목으로 실패시킨다 — 실제 조회는 이 기계(Windows)에서 `.invalid` 하나에 11 초 남짓 걸렸고(실측
2026-12-19), 네트워크 없는 CI 리졸버는 더 오래 붙들 수 있다. requests(urllib3) 와 httpx(anyio)
둘 다 호출 때마다 `socket.getaddrinfo` 를 찾으므로 목이 두 SDK 의 실제 경로에 걸린다.
"""

from __future__ import annotations

import asyncio
import builtins
import contextlib
import importlib
import itertools
import json
import socket
import ssl
import threading
import time
from collections.abc import Iterator
from typing import Any

import httpx
import pytest
import requests
import urllib3
from joserfc import jwt as jjwt
from joserfc.jwk import RSAKey
from keycloak.exceptions import KeycloakConnectionError, KeycloakGetError

from keycloak_sdk._internal.lower import LowerLibraryError, auth_failure
from keycloak_sdk._internal.transport_kind import transport_kind, unreached
from keycloak_sdk.admin._translate import admin_failure, translate
from keycloak_sdk.aio.client import AsyncKeycloakClient
from keycloak_sdk.client import KeycloakClient
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import KeycloakTransportError

pytestmark = pytest.mark.usefixtures("fast_tls")

UNREACHABLE = "Can't connect to server"
JWKS_PREFIX = "JWKS fetch failed: "
SDKS = ("sync", "aio")
#: auth = 토큰 그랜트 · grant = admin 호출의 자체 그랜트 · jwks = 검증의 JWKS 조회.
LANES = ("auth", "grant", "jwks")
KEY = RSAKey.generate_key(2048, {"kid": "k1", "use": "sig"})
SECRET = "s3cret-transport-kind"
DEAD_HOST = "kc-sdk-transport-kind.invalid"
#: 3.11 부터는 내장, 3.10 에서는 anyio 가 쓰는 백포트(`exceptiongroup`).
_GROUP: Any = (
    getattr(builtins, "BaseExceptionGroup", None)
    or importlib.import_module("exceptiongroup").BaseExceptionGroup
)


# ---------------------------------------------------------------------------------------------
# 리스너들
# ---------------------------------------------------------------------------------------------


class _Listener:
    """루프백 리스너 — `reply` 가 있으면 요청 바이트를 받은 뒤 그것을 쓰고 닫는다, 없으면 받고
    아무것도 쓰지 않는다(닫힐 때까지). `token_then_stall` 이면 토큰 엔드포인트에는 그랜트를 답하고
    그 밖의 요청에는 침묵한다(admin REST 의 타임아웃)."""

    def __init__(self, reply: bytes | None = None, *, token_then_stall: bool = False) -> None:
        self.sock = socket.create_server(("127.0.0.1", 0))
        self.port = self.sock.getsockname()[1]
        self.reply = reply
        self.token_then_stall = token_then_stall
        self.stop = threading.Event()
        self.conns: list[socket.socket] = []
        threading.Thread(target=self._serve, daemon=True).start()

    def _serve(self) -> None:
        while True:
            try:
                conn, _ = self.sock.accept()
            except OSError:
                return
            self.conns.append(conn)
            threading.Thread(target=self._one, args=(conn,), daemon=True).start()

    def _one(self, conn: socket.socket) -> None:
        with contextlib.suppress(OSError, ValueError):
            if self.token_then_stall:
                self._token_then_stall(conn)
            elif self.reply is not None:
                conn.recv(65536)
                conn.sendall(self.reply)
                conn.close()
            else:
                self.stop.wait(30)

    def _token_then_stall(self, conn: socket.socket) -> None:
        reader = conn.makefile("rb")
        while line := reader.readline():
            path = line.split(b" ")[1]
            length = 0
            while (field := reader.readline()) not in (b"\r\n", b"\n", b""):
                name, _, value = field.partition(b":")
                if name.strip().lower() == b"content-length":
                    length = int(value)
            reader.read(length)
            if not path.endswith(b"/token"):
                self.stop.wait(30)
                return
            body = json.dumps(
                {"access_token": "AT-kind", "token_type": "Bearer", "expires_in": 300}
            ).encode()
            conn.sendall(
                b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                b"Content-Length: %d\r\n\r\n" % len(body) + body
            )

    def close(self) -> None:
        self.stop.set()
        with contextlib.suppress(OSError):
            self.sock.close()
        for conn in self.conns:
            with contextlib.suppress(OSError):
                conn.close()


@contextlib.contextmanager
def _listening(reply: bytes | None = None, *, token_then_stall: bool = False) -> Iterator[int]:
    listener = _Listener(reply, token_then_stall=token_then_stall)
    try:
        yield listener.port
    finally:
        listener.close()


def _closed_port() -> int:
    """묶었다 닫은 포트 — 거기로의 연결은 거부된다."""
    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port: int = sock.getsockname()[1]
    sock.close()
    return port


@pytest.fixture
def no_dns(monkeypatch: pytest.MonkeyPatch) -> None:
    """`.invalid`(RFC 6761) 의 이름 풀이를 곧바로 실패시킨다 — 그 밖의 이름은 진짜로 푼다."""
    real = socket.getaddrinfo

    def getaddrinfo(host: Any, *args: Any, **kwargs: Any) -> Any:
        name = host.decode("ascii") if isinstance(host, bytes) else host
        if isinstance(name, str) and name.rstrip(".").endswith(".invalid"):
            raise socket.gaierror(socket.EAI_NONAME, "Name or service not known")
        return real(host, *args, **kwargs)

    monkeypatch.setattr(socket, "getaddrinfo", getaddrinfo)


# ---------------------------------------------------------------------------------------------
# 공개 API 로 레인 하나를 부른다
# ---------------------------------------------------------------------------------------------


def _config(url: str, read_timeout: float) -> KeycloakConfig:
    return KeycloakConfig(
        server_url=url,
        realm="r",
        client_id="c",
        client_secret=SECRET,
        read_timeout=read_timeout,
    )


def _signed(url: str) -> str:
    claims = {"iss": f"{url}/realms/r", "aud": "c", "sub": "s", "exp": int(time.time()) + 600}
    claims["typ"] = "Bearer"
    return jjwt.encode({"alg": "RS256", "kid": "k1"}, claims, KEY)


def _sync(kc: KeycloakClient, lane: str, url: str) -> object:
    if lane == "auth":
        return kc.auth.client_credentials_token()
    if lane == "jwks":
        return kc.auth.validate(_signed(url))
    return kc.admin.users.get("x")  # grant · admin


async def _aio(akc: AsyncKeycloakClient, lane: str, url: str) -> object:
    if lane == "auth":
        return await akc.auth.client_credentials_token()
    if lane == "jwks":
        return await akc.auth.validate(_signed(url))
    return await akc.admin.users.get("x")


async def _failure(sdk: str, lane: str, url: str, read_timeout: float) -> BaseException:
    try:
        if sdk == "sync":
            with KeycloakClient.create(_config(url, read_timeout)) as kc:
                result = _sync(kc, lane, url)
        else:
            async with AsyncKeycloakClient.create(_config(url, read_timeout)) as akc:
                result = await _aio(akc, lane, url)
    except Exception as exc:
        return exc
    raise AssertionError(f"{sdk} {lane}: no failure — {result!r}")


def _expected(lane: str, kind: str) -> str:
    message = f"{UNREACHABLE}: {kind}"
    return JWKS_PREFIX + message if lane == "jwks" else message


def _assert_kind(err: BaseException, lane: str, kind: str, *leaks: str) -> None:
    assert type(err) is KeycloakTransportError, f"{type(err).__qualname__}: {err}"
    assert str(err) == _expected(lane, kind), str(err)
    for leak in leaks:
        assert leak not in str(err), f"{leak!r} in {str(err)!r}"
    # 원인 사슬은 예전 그대로 — auth·admin 은 요약 하나, JWKS 는 하위 예외 그대로.
    cause = err.__cause__
    if lane == "jwks":
        assert type(cause).__module__.partition(".")[0] in ("requests", "httpx"), repr(cause)
    else:
        assert type(cause) is LowerLibraryError, repr(cause)
        assert str(cause).startswith("keycloak.exceptions.KeycloakConnectionError"), str(cause)


# ---------------------------------------------------------------------------------------------
# 실제 소켓 — 종류 넷, sync·aio, 레인마다
# ---------------------------------------------------------------------------------------------


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("sdk", SDKS)
async def test_transport_error_kind_connection_refused(sdk: str, lane: str) -> None:
    # ⚠️ Windows 는 루프백의 거부(RST)에도 SYN 을 다시 보내 2 초 남짓 뒤에야 거부를 낸다 — 타임아웃이
    # 그보다 짧으면 거부가 타임아웃으로 보인다(실측). 타임아웃을 넉넉히 둔다.
    port = _closed_port()
    err = await _failure(sdk, lane, f"http://127.0.0.1:{port}", read_timeout=8.0)
    _assert_kind(err, lane, "connection refused", "127.0.0.1", str(port))


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("sdk", SDKS)
async def test_transport_error_kind_timed_out(sdk: str, lane: str) -> None:
    with _listening() as port:
        err = await _failure(sdk, lane, f"http://127.0.0.1:{port}", read_timeout=0.3)
    _assert_kind(err, lane, "timed out", "127.0.0.1", str(port))


@pytest.mark.parametrize("sdk", SDKS)
async def test_transport_error_kind_timed_out_on_the_admin_rest_lane(sdk: str) -> None:
    """admin 의 자체 그랜트는 답을 받고, REST 요청이 답을 받지 못한다 — `translate` 의 자리."""
    with _listening(token_then_stall=True) as port:
        err = await _failure(sdk, "admin", f"http://127.0.0.1:{port}", read_timeout=0.3)
    _assert_kind(err, "admin", "timed out", "127.0.0.1", str(port))


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("sdk", SDKS)
async def test_transport_error_kind_tls_error(sdk: str, lane: str) -> None:
    plain = b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    with _listening(plain) as port:
        err = await _failure(sdk, lane, f"https://127.0.0.1:{port}", read_timeout=5.0)
    _assert_kind(err, lane, "TLS error", "127.0.0.1", str(port), "SSL", "WRONG_VERSION")


@pytest.mark.usefixtures("no_dns")
@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("sdk", SDKS)
async def test_transport_error_kind_dns_resolution_failed(sdk: str, lane: str) -> None:
    err = await _failure(sdk, lane, f"http://{DEAD_HOST}:8080", read_timeout=5.0)
    _assert_kind(err, lane, "DNS resolution failed", DEAD_HOST, "invalid", "8080")


# ---------------------------------------------------------------------------------------------
# SDK 자신의 거부는 다시 이름 붙이지 않는다
# ---------------------------------------------------------------------------------------------


@pytest.mark.parametrize("sdk", SDKS)
async def test_transport_error_kind_leaves_the_sdk_token_cap_refusal_alone(
    sdk: str, token_idp: Any
) -> None:
    """상한을 넘은 토큰 응답은 python-keycloak 이 「Can't connect to server」로 감싸 오지만 SDK 의
    거부다 — 예전 문장 그대로(`token response exceeds 1048576 bytes`), 종류가 붙지 않는다."""
    token_idp.head = b'{"access_token": "AT"'
    token_idp.size = 1_048_576 + 1
    err = await _failure(sdk, "auth", token_idp.url, read_timeout=5.0)
    assert type(err) is KeycloakTransportError
    assert str(err) == "token response exceeds 1048576 bytes", str(err)


def test_transport_error_kind_leaves_other_lower_errors_alone() -> None:
    """종류는 `KeycloakConnectionError` 에만 붙는다 — 상태 없는 다른 python-keycloak 오류와, 종류를
    가릴 수 없는 연결 실패는 예전 문장 그대로다."""
    other = KeycloakGetError("other upstream text")
    try:
        raise other from requests.ConnectTimeout("connect timeout")
    except KeycloakGetError:
        pass
    assert str(auth_failure(other)) == "other upstream text"
    assert str(translate(other)) == "other upstream text"

    def plain(cause: BaseException) -> KeycloakConnectionError:
        try:
            raise KeycloakConnectionError(UNREACHABLE) from cause
        except KeycloakConnectionError as exc:
            return exc

    for cause in (
        requests.ConnectionError("Connection aborted."),
        ConnectionResetError(104, "Connection reset by peer"),
        RuntimeError("anything"),
    ):
        exc = plain(cause)
        assert str(auth_failure(exc)) == UNREACHABLE
        assert str(translate(exc)) == UNREACHABLE
        assert str(admin_failure(exc)) == UNREACHABLE


# ---------------------------------------------------------------------------------------------
# 분류기 — 사슬 · 우선순위
# ---------------------------------------------------------------------------------------------


def _chained(*links: BaseException) -> BaseException:
    """`links[0]` 이 맨 위, 각각이 다음 것의 `__cause__` 다."""
    for upper, lower in itertools.pairwise(links):
        upper.__cause__ = lower
    return links[0]


def test_transport_error_kind_precedence() -> None:
    refused = ConnectionRefusedError(111, "Connection refused")
    # requests 의 ConnectTimeout 은 ConnectionError 이기도 하다 — 타임아웃이 이긴다.
    connect_timeout = requests.ConnectTimeout("HTTPConnectionPool(host='h', port=1)")
    assert isinstance(connect_timeout, requests.ConnectionError)
    assert transport_kind(_chained(connect_timeout, refused)) == "timed out"
    assert transport_kind(_chained(socket.gaierror(-2, "x"), refused)) == "DNS resolution failed"
    assert (
        transport_kind(_chained(ssl.SSLError(1, "x"), socket.gaierror(-2, "x")))
        == "DNS resolution failed"
    )
    assert transport_kind(_chained(ssl.SSLError(1, "x"), refused)) == "TLS error"
    assert transport_kind(_chained(httpx.ReadTimeout("x"), ssl.SSLError(1, "x"))) == "timed out"
    assert transport_kind(refused) == "connection refused"
    assert transport_kind(RuntimeError("x")) is None
    # urllib3 2.x 의 `NewConnectionError` 는 `ConnectTimeoutError` 의 하위 클래스다 — 거부다.
    new_connection = urllib3.exceptions.NewConnectionError(None, "refused")  # type: ignore[arg-type]
    assert isinstance(new_connection, urllib3.exceptions.ConnectTimeoutError)
    assert transport_kind(_chained(new_connection, refused)) == "connection refused"
    assert (
        transport_kind(
            _chained(urllib3.exceptions.ReadTimeoutError(None, "u", "x"), TimeoutError())
        )
        == "timed out"
    )  # type: ignore[arg-type]


_NAME_RESOLUTION = urllib3.exceptions.NameResolutionError(
    "h",
    None,  # type: ignore[arg-type]
    socket.gaierror(),
)


@pytest.mark.parametrize(
    ("exc", "kind"),
    [
        (TimeoutError("timed out"), "timed out"),
        (asyncio.TimeoutError(), "timed out"),
        (requests.ReadTimeout("x"), "timed out"),
        (httpx.ConnectTimeout("x"), "timed out"),
        (socket.gaierror(-2, "x"), "DNS resolution failed"),
        (_NAME_RESOLUTION, "DNS resolution failed"),
        (ssl.SSLCertVerificationError(1, "x"), "TLS error"),
        (requests.exceptions.SSLError("x"), "TLS error"),
        (urllib3.exceptions.SSLError("x"), "TLS error"),
        (ConnectionRefusedError(10061, "x"), "connection refused"),
    ],
)
def test_transport_error_kind_by_type(exc: BaseException, kind: str) -> None:
    assert transport_kind(exc) == kind


def test_transport_error_kind_reaches_hidden_context_and_group_members() -> None:
    """anyio 의 모양 — 주소마다의 거부를 그룹으로 묶어 `OSError` 의 원인으로 달고, httpcore 가 그
    위를 `from None` 으로 다시 던져 그룹은 숨긴 `__context__` 너머다."""
    group = _GROUP("attempts", [ConnectionRefusedError(111, "x"), OSError("y")])
    try:
        try:
            raise OSError("All connection attempts failed") from group
        except OSError:
            raise httpx.ConnectError("All connection attempts failed") from None
    except httpx.ConnectError as exc:
        top = exc
    assert top.__suppress_context__
    assert transport_kind(top) == "connection refused"


def test_transport_error_kind_survives_a_cyclic_chain() -> None:
    first, second = RuntimeError("a"), RuntimeError("b")
    first.__cause__, second.__context__ = second, first
    assert transport_kind(first) is None


def test_transport_error_kind_message_never_carries_the_exception_text() -> None:
    """종류는 고정 문자열이다 — 하위 예외의 문장(호스트 · 포트 · URL)은 실리지 않는다."""
    leaky = "HTTPConnectionPool(host='secret-host.example', port=4443): /realms/r?x=\r\nforged"
    for cause in (
        requests.ConnectTimeout(leaky),
        socket.gaierror(-2, leaky),
        ssl.SSLError(1, leaky),
        ConnectionRefusedError(111, leaky),
    ):
        try:
            raise KeycloakConnectionError(UNREACHABLE) from cause
        except KeycloakConnectionError as exc:
            message = unreached(exc)
        assert message.startswith(f"{UNREACHABLE}: "), message
        assert "secret-host" not in message and "4443" not in message and "\n" not in message
