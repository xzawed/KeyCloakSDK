"""TLS 신뢰 앵커 + 클라이언트 신원(mTLS) — `KeycloakConfig.tls_*` 를 python-keycloak 연결에 건다.

python-keycloak 의 `ConnectionManager` 하나는 세션 둘을 든다 — `_s`(requests, 요청마다
`verify=self.verify, cert=self.cert` 를 넘긴다)와 `async_s`(httpx, 생성 때 TLS 를 굳힌다). SDK 의
JWKS fetch(`jwks_fetch.py`)와 인증서 업로드(`admin_upload.py`)도 같은 값·같은 세션을 쓴다.

⚠️ **python-keycloak 에 `verify=<경로>`·`cert=` 를 넘기지 않는다.** 그 생성자가 그대로
`httpx.AsyncClient(verify=..., cert=...)` 를 부르고, httpx 0.28 은 둘 다 `DeprecationWarning` 이다 —
sync 클라이언트도 연결마다 `AsyncClient` 를 만드므로 `-W error` 로 도는 소비자는 생성에서 깨진다
(실측: `tests/unit/test_mtls.py` 의 경고 칸). 그래서 `verify=True` 로 만든 뒤 여기서
(1) requests 쪽 값(`verify`·`cert` 속성)을 바꾸고 (2) `async_s` 를 `ssl.SSLContext` 를 받은 새
`AsyncClient` 로 바꾼다 — httpx 가 문자열에서 만들던 것과 같은 문맥이다(`httpx._config`).

admin 의 그랜트 객체(`connection.keycloak_openid`)는 지연 생성되며 **바깥 연결의 `verify`·`cert`
를 그대로 받는다** — 바꾼 뒤에 만들어지면 위 경고가 난다. 그래서 바깥 연결을 바꾸기 **전에**
만들게 한다(`apply_to_admin`). 무장(`admin_guard.arm_admin`)보다 앞이어야 한다 — 무장은 `async_s`
객체의 `send` 를 감싸므로 그 뒤에 갈면 훅이 빠진다.

미설정이면 아무것도 바꾸지 않는다(오늘 동작 그대로).
"""

from __future__ import annotations

import ssl
from typing import Any

import httpx

from ..config import KeycloakConfig
from ..exceptions import KeycloakConfigError

#: python-keycloak 7.1.1 `ConnectionManager.__init__` 이 `pool_maxsize=None` 일 때 쓰는 값 그대로.
_LIMITS = httpx.Limits(max_connections=100, max_keepalive_connections=20)


def configured(config: KeycloakConfig) -> bool:
    return config.tls_ca_file is not None or config.tls_client_cert is not None


def _requests_cert(config: KeycloakConfig) -> str | tuple[str, str] | None:
    if config.tls_client_cert is None:
        return None
    if config.tls_client_key is None:
        return config.tls_client_cert
    return (config.tls_client_cert, config.tls_client_key)


def ssl_context(config: KeycloakConfig) -> ssl.SSLContext:
    """httpx 용 문맥 — CA 가 있으면 그것만 믿는다(`create_default_context(cafile=)` 는 기본
    저장소를 읽지 않는다), 없으면 httpx 기본(certifi · `SSL_CERT_FILE`). 인증서·호스트 검증은
    켠 채다. 읽을 수 없는 PEM 은 필드 이름만 싣는 설정 오류다(원인 사슬도 끊는다 —
    OpenSSL 메시지에 경로가 실릴 수 있다)."""
    if config.tls_ca_file is not None:
        try:
            context = ssl.create_default_context(cafile=config.tls_ca_file)
        except (ssl.SSLError, OSError, ValueError):
            raise KeycloakConfigError(
                "tls_ca_file could not be loaded as PEM certificates"
            ) from None
    else:
        context = httpx.create_ssl_context()
    if config.tls_client_cert is not None:
        try:
            context.load_cert_chain(config.tls_client_cert, config.tls_client_key)
        except (ssl.SSLError, OSError, ValueError):
            raise KeycloakConfigError(
                "tls_client_cert/tls_client_key could not be loaded as a PEM certificate and key"
            ) from None
    return context


def apply(conn: Any, config: KeycloakConfig, context: ssl.SSLContext | None = None) -> None:
    """python-keycloak `ConnectionManager` 하나에 TLS 설정을 건다(미설정이면 그대로).
    갈아 낀 `async_s` 는 아직 연결을 연 적이 없는 생성 직후의 것이라 닫을 소켓이 없다."""
    if not configured(config):
        return
    context = context if context is not None else ssl_context(config)
    conn.verify = config.tls_ca_file if config.tls_ca_file is not None else True
    conn.cert = _requests_cert(config)
    replaced = httpx.AsyncClient(verify=context, limits=_LIMITS)
    replaced.auth = None  # type: ignore[assignment]  # python-keycloak 과 같다 — httpx 가 인증 헤더를 붙이지 않게
    conn.async_s = replaced


def apply_to_admin(admin: Any, config: KeycloakConfig) -> None:
    """admin 의 두 연결 — REST(`connection`)와 그 자기 그랜트(`connection.keycloak_openid
    .connection`) — 에 건다. 그랜트 객체를 먼저 만들게 해(`verify=True` 일 때) 바깥 값을 물려받는
    지연 생성이 경고를 내지 않게 한다."""
    if not configured(config):
        return
    context = ssl_context(config)
    outer = admin.connection
    grant = outer.keycloak_openid
    apply(grant.connection, config, context)
    apply(outer, config, context)
