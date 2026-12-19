"""지연 admin 의 수명 — 한 번만 만들고, 닫힌 뒤에는 만들지 않는다 (audit-1218-lifecycle-races).

수정 전(실측): `KeycloakClient.admin` · `AsyncKeycloakClient.admin` 과 그 안의 `AdminClient.raw` ·
`AsyncAdminClient.raw` 는 잠금 없는 「None 이면 만든다」였다 — 두 스레드가 동시에 읽으면 각자 하나씩
만들어 하나가 정리에서 빠졌고(누수), 닫힌 클라이언트의 `admin` 은 새것을 만들었다(역시 정리되지
않는다). `close()` 와 동시에 만들어진 admin 도 정리에서 빠졌다.

이제 생성은 `threading.Lock` 아래(aio 도 — 스레드가 함께 쓸 수 있다)이고, 닫힌 뒤의 `admin` 은
`KeycloakSdkError("KeycloakClient is closed")` 다. 닫기는 두 번째부터 아무것도 하지 않는다.
`auth` 는 닫힌 뒤에도 오늘 그대로다(범위 밖).

순서: 첫 생성을 생성자 안에서 붙잡고(이벤트), 둘째 호출자를 띄운 뒤 짧게 기다렸다가(`join(0.2)`)
놓아 준다. 수정 뒤에는 둘째가 잠금에서 기다리므로 기다린 시간과 무관하게 한 번이다 — 그 기다림은
수정 전 코드가 경쟁을 실제로 밟게 하는 몫이다.
"""

from __future__ import annotations

import asyncio
import threading
from collections.abc import Callable, Iterator
from typing import Any
from unittest.mock import AsyncMock, MagicMock, patch

import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig
from keycloak_sdk.admin import AdminClient
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.aio.admin import AsyncAdminClient
from keycloak_sdk.exceptions import KeycloakSdkError

_CLOSED = "KeycloakClient is closed"
_ADMIN_CLOSED = "AdminClient is closed"


def _config() -> KeycloakConfig:
    return KeycloakConfig(
        server_url="https://kc.example.com", realm="r", client_id="app", client_secret="s3cret"
    )


class _Held:
    """생성자 자리 — 첫 호출을 `released` 까지 붙잡고, 부를 때마다 새 목을 낸다."""

    def __init__(self, make: Callable[[], Any]) -> None:
        self.make = make
        self.calls = 0
        self.built: list[Any] = []
        self.entered = threading.Event()
        self.released = threading.Event()
        self._lock = threading.Lock()

    def __call__(self, *_args: Any, **_kwargs: Any) -> Any:
        with self._lock:
            self.calls += 1
            first = self.calls == 1
        if first:
            self.entered.set()
            self.released.wait(30)
        made = self.make()
        self.built.append(made)
        return made


def _race(first: Callable[[], Any], second: Callable[[], Any], held: _Held) -> list[Any]:
    """`first` 가 생성자 안에 붙잡힌 동안 `second` 를 다른 스레드에서 돌린다 — 놓아 준 뒤 둘의
    결과."""
    out: dict[str, Any] = {}

    def run(name: str, call: Callable[[], Any]) -> None:
        try:
            out[name] = call()
        except Exception as exc:  # 결과로 돌려 판정한다
            out[name] = exc

    a = threading.Thread(target=run, args=("first", first))
    a.start()
    assert held.entered.wait(30), "첫 생성이 생성자에 닿지 않았다"
    b = threading.Thread(target=run, args=("second", second))
    b.start()
    b.join(0.2)  # 수정 전 코드가 경쟁을 밟을 몫 — 수정 뒤에는 둘째가 잠금에서 기다린다
    held.released.set()
    a.join(30)
    b.join(30)
    return [out["first"], out["second"]]


def _admin_mock() -> MagicMock:
    admin = MagicMock(spec=AdminClient)
    return admin


def _async_admin_mock() -> MagicMock:
    admin = MagicMock(spec=AsyncAdminClient)
    admin.aclose = AsyncMock()
    return admin


@pytest.fixture
def held_sync_admin() -> Iterator[_Held]:
    held = _Held(_admin_mock)
    with patch("keycloak_sdk.client.AdminClient", side_effect=held):
        yield held
    held.released.set()


@pytest.fixture
def held_async_admin() -> Iterator[_Held]:
    held = _Held(_async_admin_mock)
    with patch("keycloak_sdk.aio.client.AsyncAdminClient", side_effect=held):
        yield held
    held.released.set()


# --- KeycloakClient (sync) ------------------------------------------------------------


def test_lazy_admin_once_across_threads(held_sync_admin: _Held) -> None:
    kc = KeycloakClient.create(_config())

    first, second = _race(lambda: kc.admin, lambda: kc.admin, held_sync_admin)

    assert held_sync_admin.calls == 1
    assert first is second is held_sync_admin.built[0]
    kc.close()


def test_admin_after_close_raises_and_builds_nothing() -> None:
    kc = KeycloakClient.create(_config())
    kc.close()

    with (
        patch("keycloak_sdk.client.AdminClient") as built,
        pytest.raises(KeycloakSdkError) as refused,
    ):
        _ = kc.admin

    assert (type(refused.value), str(refused.value)) == (KeycloakSdkError, _CLOSED)
    built.assert_not_called()


def test_admin_after_close_raises_for_an_injected_admin() -> None:
    kc = KeycloakClient._of(MagicMock(), MagicMock())
    kc.close()

    with pytest.raises(KeycloakSdkError, match=f"^{_CLOSED}$"):
        _ = kc.admin


def test_admin_after_close_close_is_idempotent() -> None:
    auth, admin = MagicMock(), MagicMock()
    kc = KeycloakClient._of(auth, admin)

    kc.close()
    kc.close()

    auth.close.assert_called_once()
    admin.close.assert_called_once()


def test_admin_after_close_leaves_auth_as_today() -> None:
    auth = MagicMock()
    kc = KeycloakClient._of(auth, MagicMock())
    kc.close()

    assert kc.auth is auth


def test_admin_after_close_built_concurrently_is_closed(held_sync_admin: _Held) -> None:
    """close 와 동시에 만들어진 admin 은 정리에서 빠지지 않는다 — 만드는 쪽이 잠금 아래에서 닫힘을
    보거나, 닫는 쪽이 그것을 닫는다."""
    kc = KeycloakClient.create(_config())

    built, _closed = _race(lambda: kc.admin, kc.close, held_sync_admin)

    assert held_sync_admin.calls == 1
    made = held_sync_admin.built[0]
    if isinstance(built, KeycloakSdkError):
        made.close.assert_called_once()  # 만들다 닫힘을 본 경우 — 그래도 남기지 않는다
    else:
        assert built is made
        made.close.assert_called_once()


# --- AsyncKeycloakClient ---------------------------------------------------------------


def test_lazy_admin_once_across_threads_async(held_async_admin: _Held) -> None:
    akc = AsyncKeycloakClient.create(_config())

    first, second = _race(lambda: akc.admin, lambda: akc.admin, held_async_admin)

    assert held_async_admin.calls == 1
    assert first is second is held_async_admin.built[0]
    asyncio.run(akc.aclose())


async def test_admin_after_close_raises_and_builds_nothing_async() -> None:
    akc = AsyncKeycloakClient.create(_config())
    await akc.aclose()

    with (
        patch("keycloak_sdk.aio.client.AsyncAdminClient") as built,
        pytest.raises(KeycloakSdkError) as refused,
    ):
        _ = akc.admin

    assert (type(refused.value), str(refused.value)) == (KeycloakSdkError, _CLOSED)
    built.assert_not_called()


async def test_admin_after_close_close_is_idempotent_async() -> None:
    auth, admin = MagicMock(), _async_admin_mock()
    auth.aclose = AsyncMock()
    akc = AsyncKeycloakClient._of(auth, admin)

    await akc.aclose()
    await akc.aclose()

    auth.aclose.assert_awaited_once()
    admin.aclose.assert_awaited_once()
    with pytest.raises(KeycloakSdkError, match=f"^{_CLOSED}$"):
        _ = akc.admin
    assert akc.auth is auth


def test_admin_after_close_built_concurrently_is_closed_async(held_async_admin: _Held) -> None:
    akc = AsyncKeycloakClient.create(_config())

    built, _closed = _race(lambda: akc.admin, lambda: asyncio.run(akc.aclose()), held_async_admin)

    assert held_async_admin.calls == 1
    made = held_async_admin.built[0]
    if not isinstance(built, KeycloakSdkError):
        assert built is made
    made.aclose.assert_awaited_once()


# --- AdminClient.raw · AsyncAdminClient.raw ------------------------------------------------


@pytest.fixture(params=["sync", "aio"])
def raw_lane(request: pytest.FixtureRequest) -> Iterator[tuple[str, _Held]]:
    """(lane, 붙잡힌 생성자) — `SdkKeycloakAdmin` 생성자를 붙잡고 무장(`arm_admin`)은 건너뛴다."""
    module = "keycloak_sdk.admin" if request.param == "sync" else "keycloak_sdk.aio.admin"
    held = _Held(MagicMock)
    with patch(f"{module}.SdkKeycloakAdmin", side_effect=held), patch(f"{module}.arm_admin"):
        yield request.param, held
    held.released.set()


def _admin_client(lane: str) -> Any:
    return AdminClient(_config()) if lane == "sync" else AsyncAdminClient(_config())


def _close_admin(lane: str, client: Any) -> None:
    if lane == "sync":
        client.close()
    else:
        asyncio.run(client.aclose())


def test_lazy_admin_once_for_raw(raw_lane: tuple[str, _Held]) -> None:
    lane, held = raw_lane
    client = _admin_client(lane)

    first, second = _race(lambda: client.raw, lambda: client.raw, held)

    assert held.calls == 1
    assert first is second is held.built[0]


def test_admin_after_close_raw_is_not_built(raw_lane: tuple[str, _Held]) -> None:
    """닫힌 뒤에는 `raw` 를 새로 만들지 않는다 — 만들어 둔 것은 오늘처럼 그대로 돌려준다
    (`test_close_keeps_the_raw_cache`)."""
    lane, held = raw_lane
    held.released.set()
    client = _admin_client(lane)
    _close_admin(lane, client)

    with pytest.raises(KeycloakSdkError) as refused:
        _ = client.raw

    assert (type(refused.value), str(refused.value)) == (KeycloakSdkError, _ADMIN_CLOSED)
    assert held.calls == 0


def test_admin_after_close_raw_built_concurrently_is_closed(raw_lane: tuple[str, _Held]) -> None:
    lane, held = raw_lane
    client = _admin_client(lane)
    closed: list[Any] = []

    def close() -> None:
        with patch(
            f"keycloak_sdk.{'admin' if lane == 'sync' else 'aio.admin'}.unarmed_connection",
            side_effect=lambda admin: closed.append(admin),
        ):
            _close_admin(lane, client)

    built, _ = _race(lambda: client.raw, close, held)

    assert held.calls == 1
    assert closed == [held.built[0]], "close 가 동시에 만들어진 KeycloakAdmin 을 정리하지 않았다"
    if not isinstance(built, KeycloakSdkError):
        assert built is held.built[0]
