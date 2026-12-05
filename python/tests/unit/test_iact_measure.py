"""[측정 전용 · 병합 금지] iact — introspection and admin self-grant Content-Type cells against
scripts/test/iact-idp.mjs (IACT_URL). One line per (call, cell) to stdout (run with -s):
IACT|python-<sync|aio>|<call>|<cell>|<outcome>. No assertions."""

from __future__ import annotations

import os

import pytest

from keycloak_sdk import KeycloakClient, KeycloakConfig
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.exceptions import KeycloakAdminError, KeycloakAuthError

INTRO = ("i0", "i1", "i2", "i3", "i4", "i5", "i6", "i7", "i8")
INTRO += ("s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "u1", "u2", "v1", "v2", "v3", "x2")
INTRO += ("z1", "z2", "z3", "z4", "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "k1", "k2", "k3", "k4", "m1", "m2", "m3", "m4", "m5", "m6", "m7", "m8", "m9", "k5", "k6", "m0")
RCELLS = ("r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "t1", "t2", "w1", "w2", "w3", "x1")
RCELLS += ("y1", "y2", "y3", "y4", "e1", "e2", "e3", "e4", "e5", "e6", "e7", "e8", "e9", "g1", "g2", "g3", "h1", "h2", "h3", "h4", "h5", "h6", "d1", "d2", "d3", "d4", "d5", "d6", "n1", "n2", "n3", "n4", "d7", "d8", "d9", "h7", "h8", "d0")
ADMIN = ("a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7", "a8", "a9", "b0", "b1", "b2", "b3", *RCELLS)
URL = os.environ.get("IACT_URL")


def _cfg(cell: str) -> KeycloakConfig:
    assert URL is not None
    return KeycloakConfig(server_url=URL, realm=f"ia{cell}", client_id="app", client_secret="s3cr3t-value")


def _err(err: BaseException) -> str:
    cls = f"{type(err).__module__}.{type(err).__qualname__}"
    if isinstance(err, KeycloakAuthError):
        return f"{cls}|code={err.error or ''}|msg={err}"
    if isinstance(err, KeycloakAdminError):
        return f"{cls}|code=|status={err.status_code}|keycloak_error={err.keycloak_error}|msg={err}"
    return f"{cls}|code=|msg={err}"


@pytest.mark.skipif(URL is None, reason="IACT_URL unset")
def test_sync() -> None:
    for cell in INTRO:
        with KeycloakClient.create(_cfg(cell)) as kc:
            try:
                r = kc.auth.introspect("tok-ia")
                out = f"ok|active={r.active}/sub=n/a(no field)/username={r.username!r}"
            except Exception as e:  # noqa: BLE001
                out = _err(e)
        print(f"IACT|python-sync|auth.introspect|{cell}|{out}")
    for cell in ADMIN:
        with KeycloakClient.create(_cfg(cell)) as kc:
            try:
                users = kc.admin.users.search(first=0, max=1)
                out = f"ok|users={len(users)}"
            except Exception as e:  # noqa: BLE001
                out = _err(e)
        print(f"IACT|python-sync|admin.users.search|{cell}|{out}")
    for cell in RCELLS:
        with KeycloakClient.create(_cfg(cell)) as kc:
            try:
                ts = kc.auth.client_credentials_token()
                out = f"ok|access_token={ts.access_token}"
            except Exception as e:  # noqa: BLE001
                out = _err(e)
        print(f"IACT|python-sync|auth.clientCredentials|{cell}|{out}")


@pytest.mark.skipif(URL is None, reason="IACT_URL unset")
async def test_aio() -> None:
    for cell in INTRO:
        async with AsyncKeycloakClient.create(_cfg(cell)) as kc:
            try:
                r = await kc.auth.introspect("tok-ia")
                out = f"ok|active={r.active}/sub=n/a(no field)/username={r.username!r}"
            except Exception as e:  # noqa: BLE001
                out = _err(e)
        print(f"IACT|python-aio|auth.introspect|{cell}|{out}")
    for cell in ADMIN:
        async with AsyncKeycloakClient.create(_cfg(cell)) as kc:
            try:
                users = await kc.admin.users.search(first=0, max=1)
                out = f"ok|users={len(users)}"
            except Exception as e:  # noqa: BLE001
                out = _err(e)
        print(f"IACT|python-aio|admin.users.search|{cell}|{out}")
    for cell in RCELLS:
        async with AsyncKeycloakClient.create(_cfg(cell)) as kc:
            try:
                ts = await kc.auth.client_credentials_token()
                out = f"ok|access_token={ts.access_token}"
            except Exception as e:  # noqa: BLE001
                out = _err(e)
        print(f"IACT|python-aio|auth.clientCredentials|{cell}|{out}")
