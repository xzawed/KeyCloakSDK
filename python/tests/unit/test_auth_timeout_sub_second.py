"""auth 레인은 설정한 읽기 타임아웃을 그대로 쓴다 — 정수 초로 반올림하지 않고 1 초
하한도 없다(등록부 timeout-rounded-to-seconds — python 칸, sync·aio).

수정 전에는 `KeycloakOpenID(timeout=max(1, round(config.read_timeout)))` 이라
0.4 초도 1.4 초도 1 초가 됐다 — admin 레인은 같은 설정의 float 를 그대로 넘긴다.
python-keycloak 7.1.1 은 받은 값을 `ConnectionManager.timeout` 에 그대로 두고 매
요청에 `timeout=self.timeout` 으로 requests(sync)·httpx(aio) 에 넘긴다(`int()` 하는
자리가 없다).

루프백의 날 소켓 서버가 연결을 받고 요청을 읽기만 하고 답하지 않는다. 공개 API
(`KeycloakClient` · `AsyncKeycloakClient`)로 그랜트 · introspection · refresh · logout 을
부르고 `KeycloakTransportError` 까지의 시간을 잰다: 0.4 초 설정은 0.9 초 안에, 1.4 초
설정은 1.3 초가 지나서야 실패한다(수정 전에는 둘 다 1 초 남짓).
"""

from __future__ import annotations

import asyncio
import socket
import threading
import time
from collections.abc import Awaitable, Callable, Iterator
from typing import Any

import pytest

from keycloak_sdk.aio.client import AsyncKeycloakClient
from keycloak_sdk.client import KeycloakClient
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import KeycloakTransportError

SUB_SECOND = 0.4
#: 수정 전(1 초로 반올림)과 가를 상한 — 느린 CI 의 깨움 지연을 덮을 여유를 둔다.
SUB_SECOND_BOUND = 0.9
OVER_A_SECOND = 1.4
#: 수정 전(1.4 → 1 초로 반올림)과 가를 하한.
OVER_A_SECOND_FLOOR = 1.3

SYNC_LANES: dict[str, Callable[[KeycloakClient], Any]] = {
    "client_credentials": lambda kc: kc.auth.client_credentials_token(),
    "introspect": lambda kc: kc.auth.introspect("some-token"),
    "refresh": lambda kc: kc.auth.refresh("some-refresh-token"),
    "logout": lambda kc: kc.auth.logout("some-refresh-token"),
}
AIO_LANES: dict[str, Callable[[AsyncKeycloakClient], Awaitable[Any]]] = {
    "client_credentials": lambda akc: akc.auth.client_credentials_token(),
    "introspect": lambda akc: akc.auth.introspect("some-token"),
    "refresh": lambda akc: akc.auth.refresh("some-refresh-token"),
    "logout": lambda akc: akc.auth.logout("some-refresh-token"),
}


class _Silent:
    """연결을 받고 요청을 읽기만 한다 — 머리 한 바이트도 보내지 않는다."""

    def __init__(self) -> None:
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(16)
        self.url = f"http://127.0.0.1:{self.sock.getsockname()[1]}"
        self.conns: list[socket.socket] = []
        self.closed = threading.Event()
        threading.Thread(target=self._accept, daemon=True).start()

    def _accept(self) -> None:
        while not self.closed.is_set():
            try:
                conn, _ = self.sock.accept()
            except OSError:
                return
            self.conns.append(conn)
            threading.Thread(target=self._drain, args=(conn,), daemon=True).start()

    @staticmethod
    def _drain(conn: socket.socket) -> None:
        try:
            while conn.recv(65536):
                pass
        except OSError:
            return

    def close(self) -> None:
        self.closed.set()
        self.sock.close()
        for conn in self.conns:
            conn.close()


@pytest.fixture
def silent() -> Iterator[_Silent]:
    idp = _Silent()
    try:
        yield idp
    finally:
        idp.close()


def _config(url: str, read_timeout: float) -> KeycloakConfig:
    return KeycloakConfig(
        server_url=url, realm="r", client_id="c", client_secret="s3cret", read_timeout=read_timeout
    )


def _sync_elapsed(url: str, read_timeout: float, lane: str) -> float:
    kc = KeycloakClient.create(_config(url, read_timeout))
    try:
        started = time.monotonic()
        with pytest.raises(KeycloakTransportError):
            SYNC_LANES[lane](kc)
        return time.monotonic() - started
    finally:
        kc.close()


def _aio_elapsed(url: str, read_timeout: float, lane: str) -> float:
    async def run() -> float:
        akc = AsyncKeycloakClient.create(_config(url, read_timeout))
        try:
            started = time.monotonic()
            with pytest.raises(KeycloakTransportError):
                await AIO_LANES[lane](akc)
            return time.monotonic() - started
        finally:
            await akc.aclose()

    return asyncio.run(run())


@pytest.mark.parametrize("lane", sorted(SYNC_LANES))
def test_auth_timeout_sub_second_sync(silent: _Silent, lane: str) -> None:
    elapsed = _sync_elapsed(silent.url, SUB_SECOND, lane)
    assert SUB_SECOND * 0.75 <= elapsed < SUB_SECOND_BOUND, f"{lane}: {elapsed:.3f} s"


@pytest.mark.parametrize("lane", sorted(AIO_LANES))
def test_auth_timeout_sub_second_aio(silent: _Silent, lane: str) -> None:
    elapsed = _aio_elapsed(silent.url, SUB_SECOND, lane)
    assert SUB_SECOND * 0.75 <= elapsed < SUB_SECOND_BOUND, f"{lane}: {elapsed:.3f} s"


def test_auth_timeout_not_rounded_down_sync(silent: _Silent) -> None:
    elapsed = _sync_elapsed(silent.url, OVER_A_SECOND, "client_credentials")
    assert elapsed >= OVER_A_SECOND_FLOOR, f"{elapsed:.3f} s"


def test_auth_timeout_not_rounded_down_aio(silent: _Silent) -> None:
    elapsed = _aio_elapsed(silent.url, OVER_A_SECOND, "client_credentials")
    assert elapsed >= OVER_A_SECOND_FLOOR, f"{elapsed:.3f} s"
