"""인가 코드 교환 E2E — 실제 Keycloak 이 발급한 코드·id_token 으로 (`keycloak_sdk.aio`).

sync `test_code_exchange_it.py` 의 async 미러다. 로그인(`browser_login`)은 SDK 가 아니라 브라우저
역할이라 sync 그대로 쓴다 — 검증 대상은 `AsyncAuthClient` 다.
"""

from __future__ import annotations

import logging
import traceback
from collections.abc import AsyncIterator

import pytest

from keycloak_sdk import (
    KeycloakAuthError,
    TokenSignatureError,
    TokenValidationError,
)
from keycloak_sdk.aio import AsyncKeycloakClient
from keycloak_sdk.auth import AuthorizationUrl
from tests.integration.browser_login import browser_login, prefilled_username
from tests.integration.conftest import (
    ALICE,
    EXTRA_API,
    REDIRECT_URI,
    WEB_CLIENT_SECRETS,
    Sealed,
    acatch,
    render_with_locals,
    strip_nonce,
    unverified_claims,
    web_config,
)

pytestmark = pytest.mark.integration


@pytest.fixture
async def kc(keycloak_url: str) -> AsyncIterator[AsyncKeycloakClient]:
    async with AsyncKeycloakClient.create(web_config(keycloak_url)) as client:
        yield client


def _login(kc: AsyncKeycloakClient) -> tuple[AuthorizationUrl, str]:
    request = kc.auth.authorization_url(REDIRECT_URI)
    return request, browser_login(request, REDIRECT_URI, *ALICE)


async def test_extra_params_login_hint_prefills_the_username(kc: AsyncKeycloakClient) -> None:
    hint = "김 철수+a@ex.com"
    request = kc.auth.authorization_url(REDIRECT_URI, extra_params={"login_hint": hint})
    assert prefilled_username(request.url) == hint


async def test_exchange_code_binds_tokens_to_the_nonce_and_user(
    kc: AsyncKeycloakClient, alice_id: str
) -> None:
    request, code = _login(kc)
    tokens = await kc.auth.exchange_code(
        code, REDIRECT_URI, request.code_verifier, nonce=request.nonce
    )
    assert tokens.access_token
    assert tokens.refresh_token
    assert tokens.id_token
    # access 검증은 실서버 id_token 을 거부한다 — Keycloak 이 id_token 의 typ 를 `ID` 로 싣는다는
    # 실측 자리이기도 하다.
    with pytest.raises(TokenValidationError) as not_access:
        await kc.auth.validate(tokens.id_token)
    assert str(not_access.value) == "Token is not an access token (typ ID)"
    # 클레임은 교환이 id_token 을 검증한 그 길 — 공개 `validate_id_token` — 으로 읽는다.
    id_claims = (await kc.auth.validate_id_token(tokens.id_token)).claims
    assert id_claims["nonce"] == request.nonce
    assert id_claims["sub"] == alice_id
    assert id_claims["typ"] == "ID"
    # 반대 방향(sync 동형): 서버의 접근 토큰은 공개 id_token 검증이 거부한다 — aud 에 client_id 가
    # 있으면 종류가, 없으면 aud 가 가른다(서버가 보낸 aud 를 검증 없이 읽어 정한다).
    access_aud = unverified_claims(tokens.access_token)["aud"]
    audiences = access_aud if isinstance(access_aud, list) else [access_aud]
    with pytest.raises(TokenValidationError) as not_id:
        await kc.auth.validate_id_token(tokens.access_token)
    assert str(not_id.value) == (
        'Token is not an id_token (typ is not "ID")'
        if "it-web" in audiences
        else "Audience not contained"
    )

    refreshed = await kc.auth.refresh(tokens.refresh_token)
    assert refreshed.access_token
    assert refreshed.access_token != tokens.access_token
    assert refreshed.refresh_token
    active = await kc.auth.introspect(refreshed.access_token)
    assert active.active is True
    assert active.username == ALICE[0]

    await kc.auth.logout(refreshed.refresh_token)
    with pytest.raises(KeycloakAuthError) as ended:
        await kc.auth.refresh(refreshed.refresh_token)
    assert ended.value.error == "invalid_grant"
    assert (await kc.auth.introspect(refreshed.access_token)).active is False


async def test_exchange_code_refuses_a_nonce_the_server_did_not_sign(
    kc: AsyncKeycloakClient,
) -> None:
    request, code = _login(kc)
    with pytest.raises(KeycloakAuthError) as refused:
        await kc.auth.exchange_code(
            code, REDIRECT_URI, request.code_verifier, nonce=f"x{request.nonce}"
        )
    assert str(refused.value) == "authorization code exchange failed: unexpected nonce"
    assert refused.value.error is None  # 서버가 아니라 SDK 가 거부했다


async def test_exchange_code_refuses_an_id_token_that_carries_no_nonce(
    kc: AsyncKeycloakClient,
) -> None:
    """nonce 를 빼고 인가받은 코드 — 서버는 nonce 없는 id_token 을 낸다. 부재도 거부다."""
    request = strip_nonce(kc.auth.authorization_url(REDIRECT_URI))
    # 전제: 서버가 정말 nonce 없이 서명한다(아니면 아래는 부재가 아니라 불일치를 잰다).
    code = browser_login(request, REDIRECT_URI, *ALICE)
    unchecked = await kc.auth.exchange_code(code, REDIRECT_URI, request.code_verifier)
    assert unchecked.id_token
    assert "nonce" not in (await kc.auth.validate_id_token(unchecked.id_token)).claims

    code = browser_login(request, REDIRECT_URI, *ALICE)
    with pytest.raises(KeycloakAuthError) as refused:
        await kc.auth.exchange_code(code, REDIRECT_URI, request.code_verifier, nonce=request.nonce)
    assert str(refused.value) == "authorization code exchange failed: unexpected nonce"


async def test_reused_code_is_refused_without_leaking_it(
    kc: AsyncKeycloakClient,
    caplog: pytest.LogCaptureFixture,
    capsys: pytest.CaptureFixture[str],
) -> None:
    request, code = _login(kc)
    # 로그인 자체의 기록(콜백 URL 에 코드가 실린다)은 SDK 의 누출이 아니다 — 여기서부터 잰다.
    caplog.set_level(logging.DEBUG)
    caplog.clear()
    capsys.readouterr()
    tokens = await kc.auth.exchange_code(
        code, REDIRECT_URI, request.code_verifier, nonce=request.nonce
    )
    with pytest.raises(KeycloakAuthError) as reused:
        await kc.auth.exchange_code(code, REDIRECT_URI, request.code_verifier, nonce=request.nonce)
    assert reused.value.error == "invalid_grant"
    streams = capsys.readouterr()
    # 예외 사슬(logging.exception 이 찍을 것) · 모든 로거의 DEBUG 기록 · stdout/stderr
    printed = "".join(traceback.format_exception(reused.value))
    printed += caplog.text + streams.out + streams.err
    hidden: list[str | None] = [code, request.code_verifier, WEB_CLIENT_SECRETS["it-web"]]
    hidden += [tokens.access_token, tokens.refresh_token, tokens.id_token]
    for secret in hidden:
        assert secret
        assert secret not in str(reused.value)
        assert secret not in repr(reused.value)
        assert secret not in printed


async def test_a_refused_exchange_leaves_no_token_in_frame_locals(
    kc: AsyncKeycloakClient,
) -> None:
    """sync 동형 — 거부된 교환의 프레임 로컬에 실서버 토큰(JWT, `eyJ`)이 없다."""
    request, code = _login(kc)
    sealed = Sealed(code=code, verifier=request.code_verifier, nonce=f"x{request.nonce}")

    err = await acatch(
        lambda: kc.auth.exchange_code(
            sealed.code, REDIRECT_URI, sealed.verifier, nonce=sealed.nonce
        )
    )

    assert str(err) == "authorization code exchange failed: unexpected nonce"
    rendered = render_with_locals(err)
    assert "eyJ" not in rendered
    for secret in (code, request.code_verifier, WEB_CLIENT_SECRETS["it-web"]):
        assert secret not in rendered


async def test_exchange_code_with_the_nonce_succeeds_under_an_expected_audience_override(
    keycloak_url: str, alice_id: str
) -> None:
    """sync 동형 — `expected_audience` 는 접근 토큰 전용, id_token `aud` 는 client_id 로 잰다."""
    config = web_config(keycloak_url, expected_audience=EXTRA_API)
    async with AsyncKeycloakClient.create(config) as kc:
        request, code = _login(kc)
        tokens = await kc.auth.exchange_code(
            code, REDIRECT_URI, request.code_verifier, nonce=request.nonce
        )
        assert tokens.id_token
        # 공개 id_token 검증은 재정의한 이 클라이언트에서도 client_id 로 잰다(sync 동형).
        id_token = await kc.auth.validate_id_token(tokens.id_token)
        assert "it-web" in id_token.audience
        assert EXTRA_API not in id_token.audience
        assert id_token.claims["nonce"] == request.nonce
        access = await kc.auth.validate(tokens.access_token)
        assert EXTRA_API in access.audience
        assert access.subject == alice_id
        # audience 검사가 typ 검사보다 먼저라 거부 이유는 여전히 audience 다(sync 동형).
        with pytest.raises(TokenValidationError, match="Audience not contained"):
            await kc.auth.validate(tokens.id_token)


async def test_exchange_code_refuses_an_id_token_whose_aud_lacks_the_client_id(
    keycloak_url: str,
) -> None:
    """sync 동형 — id_token `aud` 에서 client_id 가 빠지면 거부다(재정의 값 그 자체여도)."""
    config = web_config(keycloak_url, "it-web-foreign-aud", expected_audience=EXTRA_API)
    async with AsyncKeycloakClient.create(config) as kc:
        request = kc.auth.authorization_url(REDIRECT_URI)
        unchecked = await kc.auth.exchange_code(
            browser_login(request, REDIRECT_URI, *ALICE), REDIRECT_URI, request.code_verifier
        )
        assert unchecked.id_token
        # 서명 검증 없이 읽는다 — 맞는 검증 길이 없다(sync 동형: id_token 길은 이 aud 를, access
        # 길은 typ `ID` 를 거부한다).
        aud = unverified_claims(unchecked.id_token)["aud"]
        assert (aud if isinstance(aud, list) else [aud]) == [EXTRA_API]

        request, code = _login(kc)
        with pytest.raises(KeycloakAuthError) as refused:
            await kc.auth.exchange_code(
                code, REDIRECT_URI, request.code_verifier, nonce=request.nonce
            )
    assert str(refused.value) == "authorization code exchange failed: invalid id_token"
    assert type(refused.value.__cause__) is TokenValidationError
    assert str(refused.value.__cause__) == "Audience not contained"


@pytest.mark.parametrize(
    ("algorithms", "reason"),
    [
        # 알고리즘 핀이 먼저 거부한다(joserfc 핀 → alg 를 싣지 않는 고정 문구)
        (("RS256",), "algorithm not allowed"),
        # 핀을 열어도 HS 는 JWKS 를 부르기 전에 거부된다(등록부 hs-refusal-rests-on-libraries)
        (("RS256", "HS256"), "algorithm not allowed: HS256 (a JWKS holds public keys only)"),
    ],
)
async def test_id_token_signed_by_a_key_outside_the_jwks_is_refused(
    keycloak_url: str, algorithms: tuple[str, ...], reason: str
) -> None:
    """`it-web-hs256` 의 id_token 은 realm 의 HMAC 키로 서명된다 — 대칭키는 JWKS 에 없다."""
    config = web_config(keycloak_url, "it-web-hs256", algorithms)
    async with AsyncKeycloakClient.create(config) as kc:
        request, code = _login(kc)
        with pytest.raises(KeycloakAuthError) as refused:
            await kc.auth.exchange_code(
                code, REDIRECT_URI, request.code_verifier, nonce=request.nonce
            )
    assert str(refused.value) == "authorization code exchange failed: invalid id_token"
    assert type(refused.value.__cause__) is TokenSignatureError
    assert str(refused.value.__cause__) == reason
