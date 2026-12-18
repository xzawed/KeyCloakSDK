"""python-keycloak 에 건네는 server_url — 끝 `/` 가 정확히 하나.

python-keycloak 은 요청 URL 을 `urljoin(server_url, "realms/…")` 로 만든다. 끝 `/` 가 없으면
`urljoin` 이 마지막 경로 조각을 버려 `https://h/auth` 의 grant · introspect · logout · admin 이
`/realms/…` · `/admin/realms/…` 로 간다(issuer · JWKS 는 `oidc.py` 가 직접 만들어
`/auth` 를 지킨다).
측정: `tests/unit/test_server_url_path_prefix.py`.
"""

from __future__ import annotations


def upstream_server_url(server_url: str) -> str:
    """`server_url` with exactly one trailing `/` — the form python-keycloak's `urljoin` keeps."""
    return server_url.rstrip("/") + "/"
