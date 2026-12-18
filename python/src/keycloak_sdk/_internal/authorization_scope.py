"""The `scope` of an authorization request — `openid` first, once, then the configured scopes.

Without `openid` Keycloak issues no id_token, so an exchange with the nonce the SDK always sends
fails. The nine SDKs send the same string: exact `openid` first, then the configured values split
on spaces, in order, without empty tokens or an exact `openid` (Rust's openidconnect puts `openid`
first). The client_credentials grant sends the configured scopes unchanged.
"""

from __future__ import annotations

from collections.abc import Iterable


def authorization_scope(configured: Iterable[str]) -> str:
    """`openid`, then the configured scopes split on spaces, minus empty and `openid` tokens."""
    rest = [t for s in configured for t in s.split(" ") if t and t != "openid"]
    return " ".join(["openid", *rest])
