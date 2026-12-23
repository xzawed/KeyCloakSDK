"""AsyncAuthClient — wraps the `a_*` async methods of python-keycloak's `KeycloakOpenID`.

The async mirror of sync `keycloak_sdk.auth.AuthClient`. The value types
(`TokenSet`/`ValidatedToken`/`IntrospectionResult`) · `AuthorizationUrl` · PKCE generation
(`_generate_pkce_pair`) · exceptions · `JwtValidator` (the sync validation logic) are reused as
they are from sync `keycloak_sdk` (no duplication).

`keycloak.exceptions.*` (python-keycloak) types are not exposed in the public API — they are
converted to SDK exceptions at the boundary (`_awrap`). Being a network boundary, it is excluded
from the coverage gate (pyproject `[tool.coverage.run].omit`); `test_auth.py` proves the
behavior with mocks.
"""

from __future__ import annotations

import asyncio
import secrets
import time
from collections.abc import Awaitable, Mapping
from typing import Any, TypeVar
from urllib.parse import urlencode

from joserfc.jwk import KeySet
from keycloak import KeycloakOpenID

from .._internal.authorization_scope import authorization_scope
from .._internal.backoff import JwksFailureBackoff
from .._internal.client_assertion import assertion_fields
from .._internal.client_assertion import install as install_assertion
from .._internal.extra_params import checked_extra_params
from .._internal.frames import ascrub_frames, scrub_frames
from .._internal.jwks_cache import JwksKeyCache
from .._internal.jwks_fetch import afetch_jwks
from .._internal.jwks_keys import import_usable_keys
from .._internal.jwt import (
    UNKNOWN_KID_RATE_LIMITED,
    JwtValidator,
    TokenKind,
    check_token_size,
    refuse_critical_header,
    refuse_hs_algorithm,
    refuse_missing_kid,
)
from .._internal.lower import (
    auth_failure,
    error_in_success,
    is_lower_failure,
    non_200_success,
    non_json_introspection,
    non_json_token,
    oversized_id_token,
    summarize,
)
from .._internal.realm_segment import realm_segment
from .._internal.redirect_uri import checked_redirect_uri
from .._internal.redirects import harden_openid
from .._internal.retries import forbid_retries
from .._internal.tls import apply as apply_tls
from .._internal.token_cap import Answered, answering, cap_openid
from .._internal.upstream_url import upstream_server_url
from .._internal.user_agent import identify
from .._internal.wire import bound_reads
from ..auth import AuthorizationUrl, _generate_pkce_pair
from ..config import KeycloakConfig, PrivateKeyJwt
from ..exceptions import (
    KeycloakAuthError,
    KeycloakTransportError,
    TokenKeyError,
    TokenValidationError,
)
from ..oidc import OidcEndpoints
from ..tokens import IntrospectionResult, TokenSet, ValidatedToken, _introspection_result

T = TypeVar("T")


class AsyncAuthClient:
    """The async authentication facade wrapping the `a_*` methods of `KeycloakOpenID`.

    `openid` is for test injection (when omitted, it is built from config). This client has the
    same method names · value types · exceptions as sync `AuthClient`, except that only
    `authorization_url` needs no network and so remains a synchronous method (the rest are
    `async def`).
    """

    # ⚠️ sync 미러와 같다 — 비밀을 다루는 공개 진입점은 전부 `@scrub_frames`/`@ascrub_frames` 다
    # (`_internal/frames.py`). 동기인 생성자·`authorization_url` 은 sync 데코레이터를 쓴다.
    @scrub_frames
    def __init__(
        self,
        config: KeycloakConfig,
        endpoints: OidcEndpoints,
        openid: KeycloakOpenID | None = None,
    ) -> None:
        self._config = config
        self._endpoints = endpoints
        self._openid = (
            openid
            if openid is not None
            else KeycloakOpenID(
                server_url=upstream_server_url(config.server_url),
                # The issuer's path segment, not the raw name — sync mirror
                # (`_internal/realm_segment.py`).
                realm_name=realm_segment(config.realm),
                client_id=config.client_id,
                client_secret_key=config.client_secret,
                verify=True,
                # 설정값(초, float) 그대로 — sync 미러와 같다(httpx 로 넘어간다).
                timeout=config.read_timeout,  # type: ignore[arg-type]
            )
        )
        if openid is None:
            # TLS 신뢰 앵커·클라이언트 신원 — 하드닝보다 먼저(sync 미러와 같다, `_internal/tls.py`).
            apply_tls(self._openid.connection, config)
            identify(self._openid.connection)
        mode = config.client_authentication
        if isinstance(mode, PrivateKeyJwt):
            # private_key_jwt — 클라이언트를 밝히는 요청마다 새 assertion(aud = 검증기가 기대하는
            # issuer). 주입된 인스턴스도 같다(`_internal/client_assertion.py`).
            install_assertion(
                self._openid, assertion_fields(mode, config.client_id, endpoints.issuer)
            )
        # async 전송(httpx)은 오늘 안전하지만, 이 객체는 쓰이지 않는 sync requests 세션도
        # 함께 들고 있다. 지금은 어떤 `a_*`도 sync `raw_*`로 내려가지 않음을 확인했으나,
        # 한 줄로 그 경로가 생길 가능성을 미리 닫아둔다(비용 0의 심층방어).
        harden_openid(self._openid)
        # 토큰·introspection 응답 본문은 상한까지만 읽는다 — `async_s` 에서는 푸는 일까지 여기서
        # 한다(`_internal/token_cap.py`).
        cap_openid(self._openid)
        # httpx 는 요청을 다시 보내지 않는다 — 쓰이지 않는 sync 세션의 재시도도 끈다(위와 같은
        # 심층방어, `_internal/retries.py`).
        forbid_retries(self._openid)
        # 쓰이지 않는 sync 세션의 응답 읽기에도 마감과 바이트 예산을 건다(같은 심층방어 —
        # `_internal/wire.py`). aio 의 마감은 교환 전체의 `asyncio.wait_for` 다(`deadline.within`).
        bound_reads(self._openid)
        self._jwks_keys = JwksKeyCache()  # 읽는 길은 `fresh()` 하나다(sync 동형)
        # 진행 중인 JWKS fetch — 호출자가 아니라 이 인스턴스가 소유한다(`_load_jwks`).
        self._jwks_fetch: asyncio.Task[KeySet] | None = None
        self._jwks_forced_at = float("-inf")  # 마지막 강제 재조회 시각(monotonic)
        # 강제 재조회 최소 간격(초) — DoS 증폭 상한
        self._jwks_min_refetch = config.jwks_min_refetch_seconds
        # 실패한 fetch 의 백오프 — 위 30초와 **다른 축**이다(콜드 캐시 + IdP 장애).
        self._jwks_backoff = JwksFailureBackoff()

    async def _awrap(
        self,
        awaitable: Awaitable[T],
        *sent: str,
        token_response: bool = True,
        grant: bool = False,
        introspection: bool = False,
    ) -> T:
        """python-keycloak `a_*` 호출을 await하고 그 실패를 SDK 예외로 변환한다.

        sync `AuthClient._wrap`과 동일한 규칙(같은 `_internal/lower.py` 를 쓴다): `response_code`가
        있으면 인증/토큰 흐름 실패로 간주해 `KeycloakAuthError`로, 없으면 `KeycloakTransportError`로
        변환한다. ⚠️ 상류 메시지도 원본 예외도 옮기지 않는다 — 응답 본문을 싣는다. `sent` 는 그
        요청이 client secret 말고 보낸 비밀 값이다(되울림은 싣지 않는다, `carried_code`).
        성공으로 받은 응답(2xx)이 OAuth `error` 를 실었으면 같은 판정으로 실패한다 — sync 동형
        (`error_in_success`). 토큰 · introspection 응답은 200 만 성공이다 — 201 · 204 도 오류 상태의
        판정이다(`non_200_success` · logout 은 `token_response=False` — sync 동형). 그랜트
        (`grant=True`)의 200 은 그 뒤에 Content-Type 이 `application/json` 이어야 한다
        (`non_json_token` — sync 동형), 그다음 상한 밖 id_token 을 싣지 않아야 한다
        (`oversized_id_token` — nonce 와 무관, sync 동형). introspection(`introspection=True`)은
        Content-Type 이 같다(`non_json_introspection`). 둘 다 본문을 읽기 전이다 — sync 동형.
        """
        answered = Answered()  # 그 호출이 받은 마지막 응답의 상태(`token_cap.py`)
        sent_secrets = (self._config.client_secret, *sent)
        error: KeycloakAuthError | KeycloakTransportError
        cause: BaseException | None = None
        try:
            with answering(answered):
                answer = await awaitable
        except Exception as exc:
            if not is_lower_failure(exc):
                raise
            error = (
                (non_json_token(answered) if grant else None)
                or (non_json_introspection(answered) if introspection else None)
                or auth_failure(exc, sent=sent_secrets, answered=answered)
            )
            cause = summarize(exc)
        else:
            named = (
                (non_200_success(answered, sent=sent_secrets) if token_response else None)
                or error_in_success(answer, answered, sent=sent_secrets)
                or (non_json_token(answered) if grant else None)
                or (oversized_id_token(answer) if grant else None)
                or (non_json_introspection(answered) if introspection else None)
            )
            if named is None:
                return answer
            error = named
        raise error from cause

    @scrub_frames
    def authorization_url(
        self, redirect_uri: str, *, extra_params: Mapping[str, str] | None = None
    ) -> AuthorizationUrl:
        """Builds the start URL of a PKCE (S256) authorization-code flow.

        sync uses `openid.auth_url()`, but python-keycloak's `auth_url`/`a_auth_url` can both
        lazily load `well_known()` (the server's discovery document) on the first call
        (`a_auth_url` awaits properly, so it does not block the event loop — the problem is that
        one unnecessary discovery network round trip is added). This method assembles the URL
        directly from `OidcEndpoints` without a network, removing that round trip — which is
        why, unlike sync, it is not `async def`.

        `redirect_uri` must be an absolute URI (RFC 6749 §3.1.2) without a fragment that
        Keycloak can parse (RFC 3986 §2) — otherwise `KeycloakConfigError` is raised before
        anything is generated (the same check as sync). A value that is not a `str` is
        converted with `str()`, as the URL builder always did (a URL object such as Starlette's
        `request.url_for(...)` works; `None` and `bytes` do not); the string checked is the
        string sent, exactly as given — pass the same string to `exchange_code`.

        `extra_params` adds parameters to the URL, name to value: `login_hint`, `prompt`,
        `kc_idp_hint`, `ui_locales`, `acr_values`, `max_age`, `claims`, `kc_action`, ... Each value
        is percent-encoded and otherwise sent as given; `""` is sent as `name=`. Refused with
        `KeycloakConfigError`, also before anything is generated: a name that is not one or more of
        `A-Z a-z 0-9 . _ ~ -`, a name the SDK sets itself or that would replace the request, move
        the answer or leak a secret (`state`, `redirect_uri`, `request`, `response_mode`,
        `client_secret`, ...), a name given twice, and a value that is not a `str` with a UTF-8
        form. Names are compared ignoring case, as Keycloak does. The error never quotes a value.
        """
        redirect_uri = checked_redirect_uri(redirect_uri)
        extra = checked_extra_params(extra_params)
        code_verifier, code_challenge = _generate_pkce_pair()
        state = secrets.token_urlsafe(16)
        nonce = secrets.token_urlsafe(16)
        params = urlencode(
            {
                "response_type": "code",
                "client_id": self._config.client_id,
                "redirect_uri": redirect_uri,
                "scope": authorization_scope(self._config.scopes),
                "state": state,
                "nonce": nonce,
                "code_challenge": code_challenge,
                "code_challenge_method": "S256",
                **extra,
            }
        )
        url = f"{self._endpoints.authorization}?{params}"
        return AuthorizationUrl(url=url, code_verifier=code_verifier, state=state, nonce=nonce)

    @ascrub_frames
    async def client_credentials_token(self) -> TokenSet:
        """Issues a service-account token with the `client_credentials` grant."""
        response = await self._awrap(
            self._openid.a_token(
                grant_type="client_credentials",
                scope=" ".join(self._config.scopes),
            ),
            grant=True,
        )
        return TokenSet.from_response(response, issued_at=time.time())

    @ascrub_frames
    async def exchange_code(
        self, code: str, redirect_uri: str, code_verifier: str, nonce: str | None = None
    ) -> TokenSet:
        """Exchanges an authorization code + PKCE verifier for tokens (`authorization_code` grant).

        When `nonce` is given (the value authorization_url returned), the response's id_token is
        validated with the hardened `JwtValidator` through signature · iss · aud · exp, and then
        its nonce claim is compared — OIDC nonce replay protection (isomorphic with sync
        `AuthClient.exchange_code`). Mismatch, absence and validation failure are rejected
        (fail-closed). The id_token's `aud` is checked against **`client_id`**, not
        `expected_audience` (OIDC Core §2·§3.1.3.7) — `expected_audience` is only for the access
        token that `validate()` checks. Its `azp` must also be `client_id` when present, and must
        be present when `aud` has several values (OIDC Core §3.1.3.7, steps 4 and 5). That
        id_token check is `validate_id_token`'s — the same function, so the payload `typ` must
        also be exactly `"ID"`.
        """
        response = await self._awrap(
            self._openid.a_token(
                grant_type="authorization_code",
                code=code,
                redirect_uri=redirect_uri,
                code_verifier=code_verifier,
            ),
            code,
            code_verifier,
            grant=True,
        )
        token_set = TokenSet.from_response(response, issued_at=time.time())
        if nonce is not None:
            await self._verify_nonce(token_set.id_token, nonce)
        return token_set

    async def _verify_nonce(self, id_token: str | None, expected_nonce: str) -> None:
        if id_token is None:
            raise KeycloakAuthError(
                "authorization code exchange failed: missing id_token for nonce validation"
            )
        try:
            validated = await self._validate_id_token(id_token)
        except TokenValidationError as exc:
            raise KeycloakAuthError("authorization code exchange failed: invalid id_token") from exc
        if validated.claims.get("nonce") != expected_nonce:
            raise KeycloakAuthError("authorization code exchange failed: unexpected nonce")

    @ascrub_frames
    async def refresh(self, refresh_token: str) -> TokenSet:
        """Renews the access token with the `refresh_token` grant."""
        response = await self._awrap(
            self._openid.a_refresh_token(refresh_token), refresh_token, grant=True
        )
        return TokenSet.from_response(response, issued_at=time.time())

    @ascrub_frames
    async def logout(self, refresh_token: str) -> None:
        """Invalidates the session (refresh token revoke)."""
        await self._awrap(self._openid.a_logout(refresh_token), refresh_token, token_response=False)

    @ascrub_frames
    async def introspect(self, token: str) -> IntrospectionResult:
        """RFC 7662 token introspection. For an inactive token, fields other than `active` may
        be omitted."""
        response = await self._awrap(self._openid.a_introspect(token), token, introspection=True)
        return _introspection_result(response)

    @ascrub_frames
    async def validate(self, access_token: str) -> ValidatedToken:
        """Verifies the signature against the realm JWKS and enforces issuer/audience/exp/nbf
        (sync `JwtValidator`), then accepts only an access token: the `typ` claim must equal
        `Bearer` or `DPoP` ignoring ASCII case (isomorphic with sync `AuthClient.validate`). A
        missing, non-string or other `typ` is refused — another Keycloak token (`ID`, `Refresh`,
        `Offline`, `Logout`, `Serialized-ID`) or a realm-signed JWT without `typ` (a JARM
        authorization response) never passes as an access token.

        The JWKS is loaded on the first call and cached on the instance (until 300 seconds after
        it was received — isomorphic with sync). Key-rotation resilience is the same as sync
        `AuthClient.validate` — only for an unresolved signing key (kid) (`TokenKeyError`) is the
        cache invalidated, `a_certs()` refetched once, and the validation retried. A plain forged
        signature (`TokenSignatureError`) is not refetched (blocking DoS amplification), and the
        refetch is rate-limited to the `_jwks_min_refetch` interval. Even if this call is
        cancelled (timeouts included), a refetch that has already started runs to completion and
        fills the cache (`_load_jwks`) — but only while the event loop that started it keeps
        running: `asyncio.run` cancels it when it closes the loop, and tokens signed with the new
        key are then rejected (`TokenKeyError`) until the refetch interval passes. A sync wrapper
        that calls `asyncio.run` per call and cuts it off on a timeout should reuse one loop.
        """
        # `expected_audience`가 설정되면 그 값을, 아니면 client_id를 기대한다(sync 동형).
        return await self._validate_for(
            access_token, self._config.expected_audience or self._config.client_id, kind="access"
        )

    @ascrub_frames
    async def validate_id_token(self, id_token: str) -> ValidatedToken:
        """Validates an id_token with exactly the check `exchange_code` runs on the id_token before
        it compares the nonce — both call the same function (isomorphic with sync
        `AuthClient.validate_id_token`).

        The signature is verified against the realm JWKS through the same key cache `validate()`
        uses (one cache, one forced-refetch window, one backoff), under the
        `signature_algorithms` pin (an HS algorithm is refused even when allowed — a JWKS holds
        public keys only) and the 256,000-byte length cap. `iss` must match exactly, `aud` must
        contain the configured **`client_id`** (not `expected_audience`, which restricts access
        tokens), and `exp` is required, checked with the clock skew. Then the token kind: the
        payload `typ` claim must be exactly the string `"ID"` — a missing, non-string or other
        value is refused. Last, the authorized party (OIDC Core §3.1.3.7, steps 4 and 5): with
        more than one `aud` an `azp` is required, and an `azp` that is present (JSON null
        included) must be `client_id`.

        The nonce is not compared — that stays in `exchange_code`. A failed check raises
        `TokenValidationError` (its `TokenSignatureError` / `TokenKeyError` subtypes for a
        signature or key failure), as `validate()` does.
        """
        return await self._validate_id_token(id_token)

    async def _validate_id_token(self, id_token: str) -> ValidatedToken:
        """id_token 검사의 한 길(sync 동형) — 공개 `validate_id_token` 과 교환(`_verify_nonce`)이
        함께 부른다. 기대 aud(와 azp 의 기준)는 client_id 다."""
        return await self._validate_for(id_token, self._config.client_id, kind="id_token")

    async def _validate_for(self, token: str, audience: str, *, kind: TokenKind) -> ValidatedToken:
        """`validate()` 의 본체(sync `AuthClient._validate_for` 동형) — audience 와 토큰 종류를
        호출자가 정한다. ⚠️ `kind` 는 기본값이 없다 — 두 호출자가 각자 적는다(sync 동형).

        ⚠️ JWKS 상태(캐시·강제 재조회 창·백오프)는 이 인스턴스의 `_load_jwks` 하나가 소유한다.
        ⚠️ 길이 상한이 `_load_jwks()` **보다 앞**이다(sync 동형 — `check_token_size`). 허용된 HS 의
        거부도 그 앞이다(sync 동형 — `refuse_hs_algorithm`).
        """
        check_token_size(token)
        refuse_hs_algorithm(token, self._config.signature_algorithms)
        refuse_missing_kid(token, self._config.signature_algorithms)
        refuse_critical_header(token)
        key_set = await self._load_jwks()
        validator = JwtValidator(
            issuer=self._endpoints.issuer,
            audience=audience,
            allowed_algs=self._config.signature_algorithms,
            clock_skew=self._config.clock_skew,
            kind=kind,
        )
        try:
            return validator.validate(token, key_set)
        except TokenKeyError:
            refreshed = await self._load_jwks(force=True)
        if refreshed is key_set:
            # sync 동형 — 재조회 창 안이라 같은 키 집합이 돌아왔다(진행 중이던 fetch 를 기다렸으면
            # 새 집합이다). `except` 밖에서 던진다 — `__context__` 를 달지 않는다.
            raise TokenKeyError(UNKNOWN_KID_RATE_LIMITED)
        return validator.validate(token, refreshed)

    async def _load_jwks(self, *, force: bool = False) -> KeySet:
        """캐시된 키셋, 아니면 fetch 결과. 창·백오프 판정은 sync 미러와 같고 fetch 의 소유만 다르다.

        ⚠️ **fetch 는 호출자가 아니라 이 인스턴스의 태스크다**(`_refetch_jwks`). 호출자가 그것을
        `asyncio.shield` 너머로 기다리므로, 창에 도장을 찍은 뒤 호출자가 취소돼도(시간 초과 포함)
        fetch 는 SDK 의 HTTP 타임아웃 안에서 끝까지 가서 캐시를 채운다 — 그 루프가 살아 있는
        동안만이다(`asyncio.run` 이 루프를 닫으며 취소한다 — 시험
        `test_a_refetch_ends_with_the_event_loop_that_started_it`). 예전에는 fetch 가 호출자
        안에서 돌아 취소와 함께 버려졌고, 도장은 남아 창 30초 동안 회전한 키의 정상 토큰이
        거부됐다(실측: 요청이 IdP 에 닿기 전·도중 취소 모두). 창 안의 강제 호출자는 낡은 캐시 대신
        진행 중인 그 fetch 를 기다린다. ⚠️ 도장을 되돌리는 것으로 고치지 말 것 — 느린 IdP 앞에서
        시간 초과한 위조 kid 검증마다 IdP 요청이 하나씩 났다(실측 10 대 1). 실패한 fetch 는 여전히
        창을 쓴다.

        자물쇠가 없는 이유: 판정에서 태스크를 만들기까지 `await` 가 없어 다른 코루틴이 끼지 못한다.
        단일 비행(single-flight)은 진행 중인 태스크가 맡는다.
        """
        cached = self._jwks_keys.fresh()
        if not force and cached is not None:
            return cached
        fetch = self._jwks_fetch
        if fetch is None or fetch.done():
            if force and cached is not None:
                # rate-limit: 최근 강제 재조회 직후면 재사용 — kid 변조 위조 토큰의
                # 재조회 폭주 차단(정상 회전은 간격 경과 후 복원).
                now = time.monotonic()
                if now - self._jwks_forced_at < self._jwks_min_refetch:
                    return cached
                self._jwks_forced_at = now
            # ⚠️ sync 미러와 동일 — 백오프 검사는 fetch **직전**이자 30초 게이트 **이후**다.
            # 콜드 캐시에서는 위 분기가 통째로 건너뛰어지므로, 이 줄이 없으면 매 검증이 IdP 로
            # 나간다(원래 결함). 상태 기계는 sync 와 **같은 클래스**를 쓴다.
            remaining = self._jwks_backoff.remaining()
            if remaining > 0:
                raise KeycloakTransportError(
                    f"JWKS fetch backing off after {self._jwks_backoff.failures} "
                    f"consecutive failures (retry in {remaining:.2f}s)"
                )
            fetch = asyncio.ensure_future(self._refetch_jwks())
            fetch.add_done_callback(self._refetch_done)
            self._jwks_fetch = fetch
        return await asyncio.shield(fetch)

    async def _refetch_jwks(self) -> KeySet:
        """fetch → 키셋 → 캐시. 이 인스턴스의 태스크로 돈다 — 호출자의 취소가 닿지 않는다."""
        try:
            # 상류 `a_certs()` 와 달리 이 경로는 바이트 상한을 건다
            # (`_internal/jwks_fetch.py`). sync 미러와 **같은 모듈**을 쓴다.
            certs = await self._afetch_jwks()
            # ⚠️ sync 미러와 같은 모듈 — 못 읽는 키는 건너뛰고 기형·빈 키셋은 SDK 타입으로
            # 거부한다(`_internal/jwks_keys.py`). 두 미러가 갈라지지 않게 한곳에 둔다.
            key_set = import_usable_keys(certs)
        except Exception:
            self._jwks_backoff.record_failure()
            raise
        self._jwks_keys.store(key_set)
        self._jwks_backoff.record_success()
        return key_set

    def _refetch_done(self, fetch: asyncio.Task[KeySet]) -> None:
        """끝난 fetch 를 놓고 그 실패를 거둔다 — 기다리던 호출자가 다 취소됐으면 아무도 거두지
        않아, asyncio 가 GC 때 「Task exception was never retrieved」를 찍는다."""
        if self._jwks_fetch is fetch:
            self._jwks_fetch = None
        if not fetch.cancelled():
            fetch.exception()

    async def _afetch_jwks(self) -> dict[str, Any]:
        """httpx 클라이언트로 JWKS 를 상한 안에서 가져온다.

        ⚠️ **sync 미러와 세션이 다르다** — 그쪽은 `connection._s`(requests), 여기는
        `connection.async_s`(httpx)다. 리다이렉트 방어도 갈린다(그쪽은 훅, 여기는 httpx
        기본값)이라 `jwks_fetch.afetch_jwks` 가 `follow_redirects=False` 를 명시한다.
        """
        conn = self._openid.connection
        return await afetch_jwks(
            conn.async_s,
            self._endpoints.jwks,
            timeout=getattr(conn, "timeout", None),
        )

    async def aclose(self) -> None:
        """Closes the async httpx client (and the sync session) of the underlying `KeycloakOpenID`.

        python-keycloak's `ConnectionManager.aclose()` cleans up the `httpx.AsyncClient` and the
        requests session together — if they are not released, async sockets/FDs leak and a
        long-running service can reach EMFILE. It is guarded so that it stays safe even if the
        internal structure changes.
        """
        conn = getattr(self._openid, "connection", None)
        aclose = getattr(conn, "aclose", None) if conn is not None else None
        if callable(aclose):
            await aclose()
