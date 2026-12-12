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
        base = config.server_url.rstrip("/") + "/realms/" + realm_segment(config.realm)
        oc = base + "/protocol/openid-connect"
        return OidcEndpoints(
            issuer=base,
            authorization=oc + "/auth",
            token=oc + "/token",
            introspection=oc + "/token/introspect",
            end_session=oc + "/logout",
            jwks=oc + "/certs",
        )
