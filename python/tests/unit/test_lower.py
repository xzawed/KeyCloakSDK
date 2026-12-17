"""`_internal/lower.py` — 하위 라이브러리 실패를 SDK 예외로 옮길 때 **옮기지 않는 것**.

python-keycloak 의 실패는 응답 본문을 싣는다(`KeycloakError.__str__` 과 본문을 인용한
`TypeError`). 경계는 메시지를 상태·OAuth 코드로 새로 쓰고, 원인으로는 타입 이름·상태·던진 자리만
담은 요약을 단다. 전 경로 측정은 `test_token_response_leaks.py` 다.
"""

from __future__ import annotations

from typing import Any

import pytest
from keycloak.exceptions import KeycloakConnectionError, KeycloakPostError

from keycloak_sdk._internal.lower import (
    LowerLibraryError,
    auth_failure,
    carried_code,
    is_lower_failure,
    oauth_error,
    refused_body,
    summarize,
)
from keycloak_sdk._internal.token_cap import ResponseRefused
from keycloak_sdk.exceptions import KeycloakAuthError, KeycloakTransportError

TOKEN = "ZQ4-token-in-body-canary"
_BODY = b'{"error": "invalid_client", "error_description": "' + TOKEN.encode() + b'"}'


def _raised(fn: Any) -> Exception:
    try:
        fn()
    except Exception as exc:
        return exc
    raise AssertionError("아무것도 던지지 않았다")


# --- is_lower_failure --------------------------------------------------------------------


def test_keycloak_error_is_a_lower_failure_wherever_it_was_raised() -> None:
    assert is_lower_failure(KeycloakPostError("x", response_code=400))


def test_type_error_raised_inside_python_keycloak_is_a_lower_failure(lower_type_error: Any) -> None:
    assert is_lower_failure(lower_type_error(TOKEN.encode()))


def test_our_own_bug_is_not_a_lower_failure() -> None:
    """우리 코드의 버그(호출 서명 불일치 등)는 python-keycloak 프레임을 지나지 않는다 — 옮기지
    않고 그대로 전파돼야 디버깅이 된다."""
    assert not is_lower_failure(_raised(lambda: int("x")))
    assert not is_lower_failure(TypeError("unexpected keyword argument"))


def test_an_sdk_error_is_never_translated_again() -> None:
    assert not is_lower_failure(KeycloakAuthError("already ours"))


# --- summarize ---------------------------------------------------------------------------


def test_summary_keeps_type_status_and_origin_but_not_the_body(lower_post_error: Any) -> None:
    exc = lower_post_error(400, _BODY)
    assert TOKEN in str(exc), "대조군 — python-keycloak 은 본문을 메시지에 싣는다"

    summary = summarize(exc)

    assert isinstance(summary, LowerLibraryError)
    text = str(summary)
    assert text.startswith("keycloak.exceptions.KeycloakPostError (HTTP 400) at ")
    assert "keycloak.exceptions.raise_error_from_response:" in text
    assert TOKEN not in text
    assert summary.__cause__ is None and summary.__context__ is None


def test_summary_of_a_quoting_type_error_names_where_python_keycloak_threw_it(
    lower_type_error: Any,
) -> None:
    text = str(summarize(lower_type_error(TOKEN.encode())))

    assert text.startswith("builtins.TypeError at keycloak.keycloak_openid.token:")
    assert TOKEN not in text and "HTTP" not in text


def test_summary_without_python_keycloak_frames_has_no_origin() -> None:
    assert str(summarize(KeycloakConnectionError("down"))) == (
        "keycloak.exceptions.KeycloakConnectionError"
    )


# --- oauth_error -------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("body", "expected"),
    [
        (None, None),
        (b"", None),
        (b"<html>not json</html>", None),
        (b'["invalid_grant"]', None),
        (b'{"error_description": "x"}', None),
        (b'{"error": "invalid_grant"}', "invalid_grant"),
        (b'{"error": 7}', 7),
    ],
)
def test_oauth_error_is_best_effort(body: bytes | None, expected: object) -> None:
    """The value as it came — what gets carried is `carried_code`'s call."""
    assert oauth_error(KeycloakPostError("x", response_code=400, response_body=body)) == expected


# --- carried_code ------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("value", "sent", "expected"),
    [
        ("invalid_grant", ("s3cret-Value",), "invalid_grant"),
        ("a" * 64, (), "a" * 64),
        ("a" * 65, (), None),
        ("Invalid_grant", (), None),
        ("invalid grant", (), None),
        ("invalid_grant\n", (), None),
        ("", (), None),
        (7, (), None),
        (["invalid_grant"], (), None),
        (None, (), None),
        # overlap with a non-empty value the request sent, either way round
        ("mysecret", ("mysecret",), None),
        ("mysecret_x", ("mysecret",), None),
        ("x_mysecret", ("mysecret",), None),
        ("mysec", ("mysecret",), None),
        ("secret", ("mysecret",), None),  # a suffix piece — not only a prefix
        ("yse", ("mysecret",), None),  # a middle piece
        ("mysecret", (None, "", "other", "mysecret"), None),
        ("fresh", ("zzz", "myrefresh"), None),  # a piece of a later value, not only the first
        # an absent or empty secret is not compared — "" is a piece of every code
        ("invalid_grant", (None, ""), "invalid_grant"),
        # the price: a secret that is a piece of a registered code withholds it
        ("invalid_client", ("client",), None),
    ],
)
def test_carried_code(value: object, sent: tuple[str | None, ...], expected: str | None) -> None:
    assert carried_code(value, sent) == expected


@pytest.mark.parametrize(
    ("value", "sent", "expected"),
    [
        pytest.param("mysecret", ("MySecret",), None, id="V1 a lowercased echo"),
        pytest.param("mysec", ("MySecret",), None, id="V2 a truncated lowercased echo"),
        pytest.param(
            "invalid_mysecret_x", ("MySecret",), None, id="V3 an extended lowercased echo"
        ),
        pytest.param("invalid_grant", ("MySecret",), "invalid_grant", id="V4 control"),
        # U+212A KELVIN SIGN, then "ey" — built from the code point. The fold is ASCII so the nine
        # agree: the sign is dropped (skeleton "ey"), where a Unicode lowercase would keep it as
        # "k" (skeleton "key", which holds "ke").
        pytest.param("ke", (chr(0x212A) + "ey",), "ke", id="V5 the fold is ASCII only"),
        pytest.param("invalid__grant", (), "invalid__grant", id="V6 the shape"),
        pytest.param("_", (), "_", id="V6 the shape (_)"),
        pytest.param("abcde_f", ("Ab3.Cd-9e_F",), None, id="V7 a projected echo"),
        pytest.param("bcde", ("Ab3.Cd-9e_F",), None, id="V8 a truncated projected echo"),
        pytest.param(
            "invalid_abcde_f", ("Ab3.Cd-9e_F",), None, id="V9 an extended projected echo"
        ),
        pytest.param(
            "unauthorized_client",
            ("Un4authorized",),
            None,
            id="V10 the price: a skeleton inside the code",
        ),
        pytest.param(
            "invalid_grant",
            ("eyJhbGciOiJIUzI1NiJ9.e30.sig",),
            "invalid_grant",
            id="V11 control: a JWT's skeleton",
        ),
        pytest.param(
            "invalid_grant",
            ("1234-5678",),
            "invalid_grant",
            id="V12 a secret with no code char is not compared",
        ),
    ],
)
def test_carried_code_shared_rows(value: str, sent: tuple[str, ...], expected: str | None) -> None:
    """The rows all nine languages share: the overlap ignores ASCII case (an IdP or proxy that
    echoes the secret lowercased), sees an echo that also drops every char outside `[a-z_]`, and
    the shape is exactly `[a-z_]{1,64}`."""
    assert carried_code(value, sent) == expected


# --- auth_failure ------------------------------------------------------------------------


def test_http_failure_message_is_status_and_code_not_the_body(lower_post_error: Any) -> None:
    error = auth_failure(lower_post_error(401, _BODY))

    assert isinstance(error, KeycloakAuthError)
    assert str(error) == "Keycloak request failed: HTTP 401 (invalid_client)"
    assert error.error == "invalid_client"


def test_a_code_that_is_not_shaped_like_an_oauth_code_stays_out_of_the_message(
    lower_post_error: Any,
) -> None:
    """`error` 자리에 토큰을 실어 온 응답 — 메시지에도 필드에도 싣지 않는다(예전에는 필드에
    남겼다 — 등록부 `oauth-error-field-echo-unmasked`)."""
    error = auth_failure(lower_post_error(400, b'{"error": "' + TOKEN.encode() + b'"}'))

    assert str(error) == "Keycloak request failed: HTTP 400"
    assert isinstance(error, KeycloakAuthError) and error.error is None


def test_a_code_shaped_echo_of_a_sent_value_stays_out_of_both(lower_post_error: Any) -> None:
    error = auth_failure(lower_post_error(400, b'{"error": "mysecret"}'), sent=(None, "mysecret"))

    assert str(error) == "Keycloak request failed: HTTP 400"
    assert isinstance(error, KeycloakAuthError) and error.error is None


def test_no_response_is_a_transport_error_with_the_upstream_reason() -> None:
    error = auth_failure(KeycloakConnectionError("Can't connect to server (refused)"))

    assert isinstance(error, KeycloakTransportError)
    assert str(error) == "Can't connect to server (refused)"


def test_an_unusable_response_is_an_auth_error_without_the_quoted_body(
    lower_type_error: Any,
) -> None:
    error = auth_failure(lower_type_error(TOKEN.encode()))

    assert isinstance(error, KeycloakAuthError)
    assert str(error) == "Keycloak returned an unusable response (TypeError)"
    assert error.error is None


# --- 응답 본문 상한의 거부(`token_cap.py`) --------------------------------------------------------


def _wrapped_by_python_keycloak(cause: BaseException) -> KeycloakConnectionError:
    """`raw_*` 가 하는 일 그대로 — 세션 안에서 난 무엇이든 `KeycloakConnectionError` 의
    원인이 된다."""
    try:
        raise KeycloakConnectionError("Can't connect to server") from cause
    except KeycloakConnectionError as exc:
        return exc


def test_a_body_over_the_cap_is_a_transport_error_not_a_connection_failure() -> None:
    # 다 읽지 않은 응답은 전송 쪽이다(등록부 token-response-class-divergent — 아홉 언어의
    # 규칙). 1.0.7 까지는 `KeycloakAuthError` 였다. 메시지는 신호의 것 그대로다(「Can't
    # connect to server」가 아니다).
    signal = ResponseRefused("token response exceeds 1048576 bytes", incomplete=True)
    lower = _wrapped_by_python_keycloak(signal)

    for error in (refused_body(lower), auth_failure(lower)):
        assert type(error) is KeycloakTransportError
        assert str(error) == "token response exceeds 1048576 bytes"
        assert error.__cause__ is None and error.__context__ is None  # 신호는 매달지 않는다
    assert refused_body(lower) is not signal


def test_a_refusal_of_a_response_that_arrived_stays_the_auth_error_it_names() -> None:
    # 대조군 — 받은 머리만으로 쓸 수 없는 응답의 거부(두 번 압축 · 본문을 읽기 전)는 auth 다.
    signal = ResponseRefused("token response is compressed more than once (gzip, gzip)")
    lower = _wrapped_by_python_keycloak(signal)

    for error in (refused_body(lower), auth_failure(lower)):
        assert type(error) is KeycloakAuthError
        assert str(error) == "token response is compressed more than once (gzip, gzip)"
        assert error.error is None
        assert error.__cause__ is None and error.__context__ is None


@pytest.mark.parametrize(
    "lower",
    [
        _wrapped_by_python_keycloak(OSError("connection reset")),
        KeycloakConnectionError("Can't connect to server"),
    ],
    ids=["other cause", "no cause"],
)
def test_only_the_sdks_own_refusal_is_recognised(lower: BaseException) -> None:
    assert refused_body(lower) is None
    assert type(auth_failure(lower)) is KeycloakTransportError
