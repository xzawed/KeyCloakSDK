"""인가 URL 의 추가 매개변수(`extra_params`) — sync·aio 두 미러가 같은 판정을 한다.

등록부 `audit-1218-extensibility` 의 첫 조각. Keycloak 26.6 은 모르는 이름은 무시하고, 같은 이름이
둘이면 — 대소문자만 달라도 — `invalid_request: duplicated parameter` 로 답한다. 그래서 SDK 가 싣는
이름과 답의 모양을 바꾸는 이름은 거부하고, 추가끼리의 겹침도 거부한다. 보통 문자가 아닌 것은 코드
포인트로 만든다.
"""

from __future__ import annotations

import socket
import traceback
from collections import OrderedDict
from collections.abc import Callable, Iterator, Mapping
from enum import Enum
from types import MappingProxyType
from typing import Any
from unittest.mock import MagicMock
from urllib.parse import parse_qsl, urlsplit

import pytest
from keycloak import KeycloakOpenID

from keycloak_sdk.aio.auth import AsyncAuthClient
from keycloak_sdk.auth import AuthClient, AuthorizationUrl
from keycloak_sdk.config import KeycloakConfig
from keycloak_sdk.exceptions import KeycloakConfigError
from keycloak_sdk.oidc import OidcEndpoints

FACADES = ["sync", "aio"]
REDIRECT = "https://app.example/cb"
NAME = "invalid extra authorization parameter name"
NOT_A_MAP = "invalid extra authorization parameters: not a map of names to string values"
CANARY = "CANARY-7d1f-secret"

SDK_NAMES = [
    "response_type",
    "client_id",
    "redirect_uri",
    "scope",
    "state",
    "nonce",
    "code_challenge",
    "code_challenge_method",
]
RESERVED = [
    *SDK_NAMES,
    "request",
    "request_uri",
    "response_mode",
    "client_secret",
    "client_assertion",
    "client_assertion_type",
    "code_verifier",
]

Build = Callable[..., AuthorizationUrl]


def _reserved(name: str) -> str:
    return f"extra authorization parameter not allowed: {name}"


def _duplicate(name: str) -> str:
    return f"duplicate extra authorization parameter: {name}"


def _bad_value(name: str) -> str:
    return f"invalid value for extra authorization parameter: {name}"


@pytest.fixture(params=FACADES)
def build(request: pytest.FixtureRequest, monkeypatch: pytest.MonkeyPatch) -> Iterator[Build]:
    """그 미러의 공개 `authorization_url` — 요청이 나가면(openid 호출 · 소켓 연결) 실패한다."""
    config = KeycloakConfig(
        server_url="https://kc.example", realm="r", client_id="c", client_secret="s"
    )
    endpoints = OidcEndpoints.for_realm(config)
    openid = MagicMock(spec=KeycloakOpenID)
    client: Any = (
        AuthClient(config, endpoints, openid=openid)
        if request.param == "sync"
        else AsyncAuthClient(config, endpoints, openid=openid)
    )
    before = len(openid.mock_calls)
    connect = MagicMock(side_effect=AssertionError("no network in this test"))
    monkeypatch.setattr(socket, "create_connection", connect)
    yield client.authorization_url
    assert len(openid.mock_calls) == before
    connect.assert_not_called()


def _pairs(result: AuthorizationUrl) -> list[tuple[str, str]]:
    parts = urlsplit(result.url)
    assert parts.fragment == ""
    return parse_qsl(parts.query, keep_blank_values=True, strict_parsing=True, errors="strict")


def _expect_sdk_parameters(result: AuthorizationUrl) -> None:
    """SDK 매개변수 여덟이 한 번씩 제 값으로 있고, 대소문자를 접어도 같은 이름이 둘 없다."""
    pairs = _pairs(result)
    names = [name for name, _ in pairs]
    assert len({name.lower() for name in names}) == len(names)
    sent = dict(pairs)
    assert set(SDK_NAMES) <= set(names)
    assert sent["response_type"] == "code"
    assert sent["client_id"] == "c"
    assert sent["redirect_uri"] == REDIRECT
    assert sent["scope"] == "openid"
    assert sent["state"] == result.state
    assert sent["nonce"] == result.nonce
    assert sent["code_challenge_method"] == "S256"


def _refusal(build: Build, extra_params: object, redirect_uri: str = REDIRECT) -> str:
    with pytest.raises(KeycloakConfigError) as excinfo:
        build(redirect_uri, extra_params=extra_params)
    return str(excinfo.value)


@pytest.mark.parametrize(
    ("name", "value"),
    [
        ("login_hint", "김 철수+a@ex.com"),
        ("prompt", "login"),
        ("kc_idp_hint", "google"),
        ("max_age", "0"),
        ("claims", '{"id_token":{"acr":null}}'),
        ("ui_locales", "ko en"),
        ("acr_values", ""),
        ("kc_action", "&state=x#f%41"),
        ("login_hint", chr(0x1F600)),
        ("approval_prompt", "auto"),
        ("A.b_c~d-9", "x"),
    ],
)
def test_a_value_arrives_exactly_as_given(build: Build, name: str, value: str) -> None:
    result = build(REDIRECT, extra_params={name: value})
    pairs = _pairs(result)
    assert [v for n, v in pairs if n == name] == [value]
    assert len(pairs) == len(SDK_NAMES) + 1
    _expect_sdk_parameters(result)


def test_an_empty_value_is_sent_as_name_equals(build: Build) -> None:
    query = urlsplit(build(REDIRECT, extra_params={"acr_values": ""}).url).query
    assert "acr_values=" in query.split("&")


@pytest.mark.parametrize(
    "extra_params",
    [
        {"login_hint": "alice", "prompt": "login"},
        OrderedDict(login_hint="alice", prompt="login"),
        MappingProxyType({"login_hint": "alice", "prompt": "login"}),
    ],
)
def test_any_mapping_of_several_is_sent(build: Build, extra_params: Mapping[str, str]) -> None:
    result = build(REDIRECT, extra_params=extra_params)
    sent = dict(_pairs(result))
    assert (sent["login_hint"], sent["prompt"]) == ("alice", "login")
    _expect_sdk_parameters(result)


class _Prompt(str, Enum):
    LOGIN = "login"


def test_a_str_subclass_is_sent_as_the_characters_it_holds(build: Build) -> None:
    """3.11+ 의 `str(_Prompt.LOGIN)` 은 "_Prompt.LOGIN" 이다 — `urlencode` 는 그것을 싣는다."""
    result = build(REDIRECT, extra_params={"prompt": _Prompt.LOGIN})
    assert dict(_pairs(result))["prompt"] == "login"


@pytest.mark.parametrize("kwargs", [{}, {"extra_params": None}, {"extra_params": {}}])
def test_without_extras_the_url_has_exactly_the_sdk_parameters(
    build: Build, kwargs: dict[str, Any]
) -> None:
    result = build(REDIRECT, **kwargs)
    assert [name for name, _ in _pairs(result)] == SDK_NAMES
    _expect_sdk_parameters(result)


@pytest.mark.parametrize(
    "name", [*RESERVED, *[n.upper() for n in RESERVED], "Client_Id", "STATE", "Redirect_Uri"]
)
def test_a_reserved_name_is_refused_ignoring_case(build: Build, name: str) -> None:
    assert _refusal(build, {name: "x"}) == _reserved(name)


@pytest.mark.parametrize(
    "name",
    [
        "",
        "a b",
        "a=b",
        "a&b",
        f"{chr(0x17F)}tate",
        "state\n",
        "prompt\n",
        "\nprompt",
        "login_hint%00",
        "claims[]",
        chr(0xE9),
        chr(0xD800),
        None,
        1,
        b"prompt",
        ("prompt",),
    ],
)
def test_a_bad_name_is_refused_without_quoting_it(build: Build, name: object) -> None:
    assert _refusal(build, {name: "x"}) == NAME


def test_a_name_given_twice_ignoring_case_is_refused(build: Build) -> None:
    assert _refusal(build, {"prompt": "login", "PROMPT": "none"}) == _duplicate("PROMPT")
    assert _refusal(build, {"Prompt": "login", "prompt": "none"}) == _duplicate("prompt")


@pytest.mark.parametrize(
    "value",
    [
        None,
        0,
        True,
        b"login",
        ["login"],
        {"a": "b"},
        f"a{chr(0xD800)}b",
        f"a{chr(0xDFFF)}",
        chr(0xD83D) + chr(0xDE00),
    ],
)
def test_a_bad_value_is_refused(build: Build, value: object) -> None:
    assert _refusal(build, {"login_hint": value}) == _bad_value("login_hint")


@pytest.mark.parametrize("extra_params", ["prompt=login", 1, False, [("prompt", "login")], set()])
def test_what_is_not_a_mapping_is_refused(build: Build, extra_params: object) -> None:
    assert _refusal(build, extra_params) == NOT_A_MAP


@pytest.mark.parametrize(
    ("extra_params", "message"),
    [
        ({"state": None}, _reserved("state")),
        ({"a b": None}, NAME),
        ({"prompt": "x", "PROMPT": None}, _duplicate("PROMPT")),
        ({"prompt": None, "a b": "x"}, _bad_value("prompt")),
    ],
)
def test_entries_are_judged_in_order(
    build: Build, extra_params: dict[str, object], message: str
) -> None:
    """항목마다 이름 · 예약 · 겹침 · 값, 앞 항목이 뒤 항목보다 먼저다."""
    assert _refusal(build, extra_params) == message


def test_redirect_uri_is_judged_before_the_extras(build: Build) -> None:
    message = "invalid redirect_uri: not an absolute URI (RFC 6749 §3.1.2)"
    assert _refusal(build, {"state": "x"}, "cb") == message


@pytest.mark.parametrize("module", ["keycloak_sdk.auth", "keycloak_sdk.aio.auth"])
def test_nothing_is_generated_before_the_extras_are_judged(
    module: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    generate = MagicMock(side_effect=AssertionError("generated before the check"))
    monkeypatch.setattr(f"{module}._generate_pkce_pair", generate)
    config = KeycloakConfig(server_url="https://kc.example", realm="r", client_id="c")
    kind: Any = AuthClient if module == "keycloak_sdk.auth" else AsyncAuthClient
    client = kind(config, OidcEndpoints.for_realm(config), openid=MagicMock(spec=KeycloakOpenID))
    assert _refusal(client.authorization_url, {"state": "x"}) == _reserved("state")
    generate.assert_not_called()


@pytest.mark.parametrize(
    "extra_params",
    [
        {"client_secret": CANARY},
        {"a b": CANARY},
        {"prompt": "login", "PROMPT": CANARY},
        {"login_hint": CANARY + chr(0xD800)},
        {"login_hint": [CANARY]},
        {"login_hint": CANARY.encode()},
        CANARY,
    ],
)
def test_a_refusal_never_carries_the_value(build: Build, extra_params: object) -> None:
    """메시지 · repr · 원인 사슬 · traceback 이 닿는 프레임의 로컬까지."""
    with pytest.raises(KeycloakConfigError) as excinfo:
        build(REDIRECT, extra_params=extra_params)
    error = excinfo.value
    assert error.__cause__ is None
    assert error.__context__ is None
    # 이 시험 자신의 프레임(extra_params 를 쥔다)은 뺀다 — SDK 쪽 프레임만 본다.
    own = error.__traceback__
    assert own is not None
    shown = "".join(
        traceback.TracebackException(type(error), error, own.tb_next, capture_locals=True).format()
    )
    assert CANARY not in str(error) + repr(error) + shown
