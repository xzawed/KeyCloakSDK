"""OIDC endpoints."""

from __future__ import annotations

from dataclasses import dataclass

from ._internal.realm_segment import realm_segment
from .config import KeycloakConfig


@dataclass(frozen=True)
class OidcEndpoints:
    issuer: str
    authorization: str
    token: str
    introspection: str
    end_session: str
    jwks: str

    @staticmethod
    def for_realm(config: KeycloakConfig) -> OidcEndpoints:
        # The issuer is the realm NAME in Keycloak's own path-segment form (UTF-8 percent-encoding,
        # `'` kept) — every OIDC URL derives from it (`_internal/realm_segment.py`).
        # ⚠️ 두 기반이다 — 백채널(token · introspection · logout · JWKS)은 늘 server_url 에서,
        # issuer 와 브라우저용 인가 URL 만 frontend_url(설정 시)에서. 백채널 기반을 issuer 에서
        # 만들면 SDK 가 공개 URL 로 요청을 보낸다.
        segment = "/realms/" + realm_segment(config.realm)
        base = config.server_url.rstrip("/") + segment
        issuer = config.frontend_url.rstrip("/") + segment if config.frontend_url else base
        oc = base + "/protocol/openid-connect"
        return OidcEndpoints(
            issuer=issuer,
            authorization=issuer + "/protocol/openid-connect/auth",
            token=oc + "/token",
            introspection=oc + "/token/introspect",
            end_session=oc + "/logout",
            jwks=oc + "/certs",
        )
