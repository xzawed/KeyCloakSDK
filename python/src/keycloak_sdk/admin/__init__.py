"""AdminClient — the administration (admin) facade wrapping python-keycloak's `KeycloakAdmin`.

`KeycloakAdmin` is created lazily — it authenticates with the client-credentials grant, so it
needs `config.client_secret`, and its creation is deferred until the point where it is actually
needed (the first `raw`/resource access) so that `AdminClient` itself can be constructed even
with a secretless configuration (supporting the case where a public client uses only auth and
not admin). With `client_authentication=TlsClientAuth()` no secret is needed: the grant sends
`client_id` only and the TLS client certificate authenticates. Being a network boundary, it is
excluded from the coverage gate (pyproject `[tool.coverage.run].omit`); the resource facades
(4.2 through 4.4) carry the logic and are unit-verified with mocks.

The resource accessors (`users`/`clients`/`realms`/`roles`/`groups`) are added step by step in
WBS 4.2 through 4.4.
"""

from __future__ import annotations

import threading

from keycloak import KeycloakAdmin

from .._internal.admin_guard import arm_admin, unarmed_connection
from .._internal.client_assertion import AssertionFields, assertion_fields
from .._internal.frames import scrub_frames
from .._internal.realm_segment import realm_segment
from .._internal.sdk_keycloak_admin import SdkKeycloakAdmin
from .._internal.tls import apply_to_admin as apply_tls
from .._internal.upstream_url import upstream_server_url
from .._internal.user_agent import identify_admin
from ..config import KeycloakConfig, PrivateKeyJwt
from ..exceptions import KeycloakConfigError, KeycloakSdkError
from ..oidc import OidcEndpoints
from .clients import ClientsResource
from .groups import GroupsResource
from .realm_admin import RealmAdmin
from .realms import RealmsResource
from .roles import RolesResource
from .users import UsersResource


def _assertion(config: KeycloakConfig) -> AssertionFields | None:
    """private_key_jwt — the self-grant's assertion fields (aud = the realm issuer), else None."""
    mode = config.client_authentication
    if not isinstance(mode, PrivateKeyJwt):
        return None
    return assertion_fields(mode, config.client_id, OidcEndpoints.for_realm(config).issuer)


class AdminClient:
    """Wraps `KeycloakAdmin`. `admin` is for test injection (when omitted, it is created on
    first use)."""

    def __init__(self, config: KeycloakConfig, admin: KeycloakAdmin | None = None) -> None:
        self._config = config
        if admin is not None:
            arm_admin(
                admin, _assertion(config)
            )  # 주입도 생성과 같은 하드닝 — `_internal/admin_guard.py`
        self._admin = admin
        # 지연 생성은 한 번 — 두 스레드가 각자 만들면 하나가 `close()` 에서 빠졌다. 닫힌 뒤에는 새로
        # 만들지 않는다(만든 것은 그대로 돌려준다 — `close()` 는 캐시를 버리지 않는다).
        self._lock = threading.Lock()
        self._closed = False

    @property
    @scrub_frames  # 생성 실패 시 `KeycloakAdmin` 프레임이 client secret 을 쥔다(`_internal/frames`)
    def raw(self) -> KeycloakAdmin:
        """The inner `KeycloakAdmin` instance (escape hatch). If it has not been created yet, it
        is created now (once, thread-safe) — after `close()` that raises `KeycloakSdkError`."""
        with self._lock:
            return self._raw()

    def _raw(self) -> KeycloakAdmin:
        if self._admin is None:
            if self._closed:
                raise KeycloakSdkError("AdminClient is closed")
            # `tls_client_auth` 는 비밀 없는 기밀 클라이언트다 — 거부하지 않고, 비밀 없이 만든
            # `KeycloakAdmin` 의 자기 그랜트가 폼에 client_id 만 싣는다(python-keycloak 7.1.1
            # `_add_secret_key` · 헤더 없음 — test_tls_client_auth).
            if self._config.client_secret is None and self._config.client_authentication is None:
                raise KeycloakConfigError(
                    "admin API access requires client_secret (client-credentials grant)"
                )
            admin = SdkKeycloakAdmin(
                server_url=upstream_server_url(self._config.server_url),
                # python-keycloak `str.format`s `connection.realm_name` into its own token URL and
                # every admin URL pattern — pass the auth lane's issuer segment, not the raw name
                # (`_internal/realm_segment.py`), so `%2e%2e` is not sent as `..`. So
                # `raw.connection.realm_name` holds the segment; `SdkKeycloakAdmin` decodes it
                # back only where upstream uses it as a name (`default-roles-<realm>`).
                realm_name=realm_segment(self._config.realm),
                client_id=self._config.client_id,
                client_secret_key=self._config.client_secret,
                grant_type="client_credentials",
                verify=True,
                # read_timeout은 초 단위 float — int()로 자르면 0.5초 등이 0이 되어 urllib3가
                # 매 요청마다 ValueError로 거부한다. requests/urllib3는 float 타임아웃을 지원하나
                # python-keycloak 스텁이 timeout을 int로 좁게 타이핑해 float 전달에 mypy가 실패한다
                # (런타임은 requests로 흘러 float 정상 동작 — 스텁 부정확).
                timeout=self._config.read_timeout,  # type: ignore[arg-type]
            )
            # TLS 신뢰 앵커·클라이언트 신원 — 두 연결(REST · 자기 그랜트) 모두, 무장보다 먼저
            # (무장이 감쌀 `async_s` 를 갈아 끼운다 — `_internal/tls.py`).
            apply_tls(admin, self._config)
            identify_admin(admin)
            # 생성 직후·첫 호출 전에 무장한다(`KeycloakAdmin.__init__` 은 네트워크를 타지 않는다).
            # 리다이렉트 하드닝·그랜트 응답 검사·보낼 bearer 검사를 걸고, 이후 admin 요청마다
            # 살아 있는 연결에 다시 본다(`_internal/admin_guard.py`). 무장이 실패하면 캐시하지
            # 않는다 — 실패한 객체를 다음 `raw` 가 무방비로 돌려주면 안 된다.
            arm_admin(admin, _assertion(self._config))
            self._admin = admin
        return self._admin

    @property
    def users(self) -> UsersResource:
        return UsersResource(self.raw)

    @property
    def clients(self) -> ClientsResource:
        return ClientsResource(self.raw)

    @property
    def realms(self) -> RealmsResource:
        return RealmsResource(self.raw)

    @property
    def roles(self) -> RolesResource:
        return RolesResource(self.raw)

    @property
    def groups(self) -> GroupsResource:
        return GroupsResource(self.raw)

    def for_realm(self, realm: str) -> RealmAdmin:
        """The users, clients, roles and groups of another realm, administered with this client's
        token and connections — `admin.for_realm("tenant-a").users.get(user_id)`.

        Only the realm in the request path changes. The token is still granted in the configured
        realm to the configured client, so that service account needs admin rights in `realm`
        (a client in the `master` realm can be given them for any realm). Sends no request. There is
        nothing to close: closing this client ends the view too. This client and other views are
        not affected. A name the configuration would refuse as `realm` raises the same
        `KeycloakConfigError` here.

        ⚠️ Pass a realm name your application chose, never one taken from a request: the service
        account's rights decide what the server allows, and with a `master` account that is every
        realm.
        """
        return RealmAdmin(realm, lambda: self.raw)

    def close(self) -> None:
        """Closes **both** sync `requests.Session`s of the underlying `KeycloakAdmin`.

        ⚠️ This used to be `return None` (a no-op). Yet the aio mirror (`aclose()` in
        `aio/admin/__init__.py`) was actually closing at the same spot — a **sync/aio
        asymmetry**, and `test_close_is_noop` was pinning that asymmetry as "intended".

        `ConnectionManager` has no public `close()` — there are only `aclose()` (async `httpx`
        only) and `__del__`, so the sync session stayed open **until it was GC'd**. In a
        long-running service that moment is not guaranteed.

        ⚠️ There are **two** managers (the structure `_internal/admin_guard.py` deals with in
        redirect hardening):

        1. `connection._s` — the admin REST calls.
        2. `connection.keycloak_openid.connection._s` — admin's own client-credentials
           token grant.

        If `raw` was never created, `self._admin` is None, so this is a no-op (it does not go out
        of its way to create one — the same contract as aio `aclose()`). Even if the nested
        cleanup fails, the outer cleanup is always performed via `finally`: losing the other FD
        as well just because one of the two broke is the worst case. The failure itself is not
        hidden (a loud failure is better than a silent leak).

        ⚠️ **`async_s` cannot be closed here — do not oversell this.** The sync
        `ConnectionManager` also creates an `httpx.AsyncClient`, but closing it requires
        `await`. The resource that can be reclaimed on the sync path is the `requests.Session`,
        and that is all this hook closes.

        The connection is read **without arming it** (`unarmed_connection`) — cleanup sends no
        request, so even a connection that has changed so that it can no longer be protected is
        not prevented from being closed.
        """
        with self._lock:  # 동시에 만들어지는 `raw` 를 기다려 그것도 닫는다
            self._closed = True
            admin = self._admin
        conn = unarmed_connection(admin)
        if conn is None:
            return
        nested = getattr(conn, "keycloak_openid", None)
        nested_conn = getattr(nested, "connection", None) if nested is not None else None
        nested_session = getattr(nested_conn, "_s", None) if nested_conn is not None else None
        try:
            if nested_session is not None:
                nested_session.close()
        finally:
            session = getattr(conn, "_s", None)
            if session is not None:
                session.close()
