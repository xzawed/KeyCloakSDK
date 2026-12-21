"""Immutable configuration."""

from __future__ import annotations

import math
import os
from dataclasses import dataclass
from typing import NoReturn
from urllib.parse import urlsplit

from ._internal.client_assertion import SigningKey, parse_signing_key
from ._internal.frames import scrub_frames
from ._internal.jwt import VERIFIABLE_SIGNATURE_ALGORITHMS
from ._internal.secrets import mask
from .exceptions import KeycloakConfigError

_URL_ERROR_SUFFIX = " must be an absolute http(s) URL: "


def _url_error(field: str, reason: str) -> KeycloakConfigError:
    # 사유만 붙인다 — 입력·파서 메시지는 싣지 않는다(파서 메시지가 입력을 인용할 수 있다).
    # `field` 는 설정 필드 이름(server_url · frontend_url) — 같은 규칙, 이름만 다르다.
    return KeycloakConfigError(field + _URL_ERROR_SUFFIX + reason)


_DEFAULT_PORTS = {"http": "80", "https": "443"}


def _split_authority(url: str) -> tuple[str, str, str]:
    """`scheme://authority/rest` → (scheme, authority, rest) — 문자열 조작만.

    URL 라이브러리의 재직렬화는 쓰지 않는다(host 를 소문자로 바꾸거나 경로를 다시 인코딩한다).
    authority 는 `://` 뒤부터 첫 `/`(없으면 끝)까지다."""
    scheme, _, after = url.partition("://")
    slash = after.find("/")
    if slash < 0:
        return scheme, after, ""
    return scheme, after[:slash], after[slash:]


def _split_port(hostport: str) -> tuple[str, str | None]:
    """host[:port] → (host, 포트 글자 — 구분자가 없으면 None, `host:` 면 "")."""
    if hostport.startswith("["):
        # IPv6 리터럴 — 포트는 `]` 뒤다(urlsplit 이 `]` 뒤의 다른 글자를 이미 거부했다).
        host, _, tail = hostport.partition("]")
        return host + "]", tail[1:] if tail else None
    host, sep, port = hostport.rpartition(":")
    return (host, port) if sep else (hostport, None)


def _canonical_server_url(url: str) -> str:
    """검사를 마친 server_url 의 정규형 — Keycloak 이 iss 에 쓰는 꼴.

    스킴 소문자 · host 그대로(대소문자 보존) · 포트는 앞 0 없이, 스킴 기본값이면 뺀다 ·
    경로 그대로."""
    scheme, authority, rest = _split_authority(url)
    scheme = scheme.lower()
    host, port = _split_port(authority)
    if port is not None:
        digits = str(int(port))
        if digits != _DEFAULT_PORTS[scheme]:
            host += ":" + digits
    return scheme + "://" + host + rest


def _require_absolute_http_url(url: str, field: str = "server_url") -> None:
    """깨진 server_url(· 설정된 frontend_url)은 첫 호출의 전송 오류가 아니라 생성 시 설정
    오류다(아홉 언어 계약). 두 필드가 같은 규칙이고 오류 문구의 필드 이름만 다르다."""
    if any(ch <= " " or ch == "\x7f" for ch in url):
        # urlsplit 은 TAB·CR·LF 를 조용히 지우고 앞뒤 공백을 떼므로 파싱 전에 본다.
        raise _url_error(field, "contains whitespace or control characters")
    if not url[:8].lower().startswith(("http://", "https://")):
        raise _url_error(field, "scheme must be http or https")
    # from None — ValueError 가 원인 사슬에 남지 않게 끊는다.
    try:
        parts = urlsplit(url)
    except ValueError:
        raise _url_error(field, "unparseable") from None
    if not parts.hostname:
        raise _url_error(field, "missing host")
    try:
        port = parts.port  # 숫자가 아니거나 0..65535 밖이면 ValueError
    except ValueError:
        raise _url_error(field, "port out of range") from None
    if port is not None and not 1 <= port <= 65535:
        raise _url_error(field, "port out of range")
    # 빈 포트(`host:`)도 1..65535 밖이다 — urlsplit 은 그것을 "포트 없음"(None)으로 읽는다.
    if _split_port(_split_authority(url)[1].rpartition("@")[2])[1] == "":
        raise _url_error(field, "port out of range")
    if "?" in url or "#" in url:
        raise _url_error(field, "query or fragment not allowed")
    # userinfo 는 Keycloak 이 iss 에 쓰지 않는다 — 받으면 모든 토큰이 issuer 불일치로 거부된다.
    if "@" in _split_authority(url)[1]:
        raise _url_error(field, "userinfo not allowed")


def _require_readable_file(value: object, field: str) -> None:
    """경로가 읽을 수 있는 파일인가 — 오류는 필드 이름만 싣는다(경로·내용을 인용하지 않는다).
    열어 보는 것으로 잰다(`os.access` 는 Windows ACL 을 보지 않는다). `isfile` 이 먼저다 —
    디렉터리 · FIFO(열기가 쓰는 쪽을 기다린다) · 빈 문자열 · NUL 이 든 경로를 거른다."""
    if isinstance(value, str) and os.path.isfile(value):
        try:
            with open(value, "rb"):
                return
        except OSError:
            pass
    raise KeycloakConfigError(f"{field} is not a readable file")


def _require_tls_files(ca_file: object, client_cert: object, client_key: object) -> None:
    """TLS 신뢰 앵커·클라이언트 신원 경로(아홉 언어 계약의 경로 언어 몫 — Python·PHP·Ruby).
    키만 있고 인증서가 없으면 거부한다. 인증서만은 받는다(키를 함께 담은 PEM)."""
    if client_key is not None and client_cert is None:
        raise KeycloakConfigError("tls_client_key requires tls_client_cert")
    for value, field in (
        (ca_file, "tls_ca_file"),
        (client_cert, "tls_client_cert"),
        (client_key, "tls_client_key"),
    ):
        if value is not None:
            _require_readable_file(value, field)


@dataclass(frozen=True)
class TlsClientAuth:
    """Client authentication by the TLS client certificate (`tls_client_auth`, RFC 8705 §2) —
    the Keycloak client authenticator "X509 Certificate".

    Set it as `KeycloakConfig.client_authentication`. The client is confidential, but no secret is
    configured: every request that identifies the client (the grants, introspection, logout and
    admin's own client_credentials grant) sends `client_id` as a form field, with no `client_secret`
    and no `Authorization` header, and admin access does not require a secret. The certificate is
    presented by the TLS layer — `tls_client_cert` or a proxy/mesh in front of the SDK."""

    @property
    def method(self) -> str:
        """The RFC 8705 / OAuth registry name of this method: `"tls_client_auth"`."""
        return "tls_client_auth"


class PrivateKeyJwt:
    """Client authentication by a signed JWT (`private_key_jwt`, RFC 7523 §2.2 / OIDC Core §9) —
    the Keycloak client authenticator "Signed JWT".

    Set it as `KeycloakConfig.client_authentication`. `private_key_pem` is the client's private key
    as an unencrypted PKCS#8 PEM (`-----BEGIN PRIVATE KEY-----`; convert other forms with
    `openssl pkcs8 -topk8 -nocrypt`) — one block, nothing else around it. `algorithm` is one of
    RS256, RS384, RS512, PS256, PS384, PS512 (an `rsaEncryption` RSA key of at least 2048 bits),
    ES256 (P-256) or ES384 (P-384).
    `key_id`, when set, is sent as the assertion's `kid` header — it must match the key Keycloak
    holds for the client (leave it unset when Keycloak has an uploaded certificate without one).

    The key is parsed and checked here, once; a bad value raises `KeycloakConfigError` without
    quoting it. Only the parsed key is kept — not the PEM — and no string form shows it.

    Every request that identifies the client (the grants, introspection, logout and admin's own
    token grants) then sends `client_assertion_type` and a new `client_assertion` — `iss` and
    `sub` the client id, `aud` the realm issuer (`frontend_url`-based when set), a random `jti`,
    `iat` now and `exp` 60 seconds later — with no `client_secret` and no `Authorization` header.
    Admin access does not require a secret. Values compare by identity and cannot be pickled."""

    __slots__ = ("_algorithm", "_key", "_key_id")

    # 실패한 생성의 traceback 프레임이 PEM(인자)과 반쯤 만든 `self` 를 쥔다 — 오류 수집기의 프레임
    # 로컬로 닿지 않게 뗀다(`_internal/frames.py`).
    @scrub_frames
    def __init__(
        self, private_key_pem: str, algorithm: str = "RS256", key_id: str | None = None
    ) -> None:
        key = parse_signing_key(private_key_pem, algorithm)
        if key_id is not None and not isinstance(key_id, str):
            raise KeycloakConfigError("private_key_jwt key_id must be a string or None")
        if key_id == "":
            raise KeycloakConfigError("private_key_jwt key_id must not be empty")
        self._algorithm: str = algorithm
        self._key: SigningKey = key
        self._key_id: str | None = key_id

    @property
    def method(self) -> str:
        """The OAuth registry name of this method: `"private_key_jwt"`."""
        return "private_key_jwt"

    @property
    def algorithm(self) -> str:
        """The JWS algorithm the client assertion is signed with."""
        return self._algorithm

    @property
    def key_id(self) -> str | None:
        """The `kid` header of the client assertion, or `None` for none."""
        return self._key_id

    def __repr__(self) -> str:
        return f"PrivateKeyJwt(algorithm={self._algorithm!r}, key_id={self._key_id!r})"

    def __copy__(self) -> PrivateKeyJwt:
        return self  # immutable

    def __deepcopy__(self, memo: object) -> PrivateKeyJwt:
        return self  # immutable — and the key is not copied anywhere

    def __reduce__(self) -> NoReturn:
        raise TypeError("PrivateKeyJwt cannot be pickled")


@dataclass(frozen=True)
class KeycloakConfig:
    server_url: str
    realm: str
    client_id: str
    client_secret: str | None = None
    scopes: tuple[str, ...] = ("openid",)
    read_timeout: float = 30.0
    clock_skew: float = 30.0
    # JWT 서명 검증 시 허용할 알고리즘(핀). 기본 RS256이나 ES256/PS256 서명 realm을 위해
    # 설정 가능하게 노출한다 — 하드코딩하면 그런 realm의 정상 토큰이 전부 거부된다.
    signature_algorithms: tuple[str, ...] = ("RS256",)
    # 미해결 kid(키 회전)로 인한 JWKS 강제 재조회의 최소 간격(초, 기본 30) — DoS 증폭 상한.
    # 위조 kid를 연속 주입해도 이 간격보다 자주 IdP를 때리지 못한다.
    jwks_min_refetch_seconds: float = 30.0
    # `validate()`가 토큰 `aud`에서 찾을 값. 미지정(None)이면 `client_id`를 기대한다(기존 동작).
    # 기본 realm은 client-credentials 토큰 `aud`에 client_id를 넣지 않으므로(audience 매퍼를
    # 추가해야 들어간다), 리소스 서버처럼 API 이름이 aud인 경우 여기에 그 값을 설정한다.
    # 액세스 토큰 전용이다 — `exchange_code(..., nonce=)` 의 id_token `aud` 는 늘 client_id 로 잰다.
    expected_audience: str | None = None
    frontend_url: str | None = None
    """The public URL browsers use, which Keycloak writes in the token `iss` (its hostname or the
    realm's Frontend URL), when it differs from `server_url` — the URL this SDK itself calls.

    When set, the expected issuer (access tokens and id_tokens) and the authorization URL come from
    it; token, introspection, logout, JWKS and admin requests still go to `server_url`. Only that
    one issuer is accepted. Unset (`None`) or exactly `""` means `server_url`. It is validated and
    canonicalised like `server_url` (same refusals, same canonical form)."""
    tls_ca_file: str | None = None
    """Path to a PEM file of CA certificates the SDK trusts for every HTTPS request (auth, JWKS,
    admin). When set it **replaces** the default trust store — only these CAs are trusted.
    Certificate and hostname verification always stay on. Unset (`None`) keeps the default
    trust."""
    tls_client_cert: str | None = None
    """Path to a PEM client certificate (chain) presented on every HTTPS request (mutual TLS). It
    may also hold the private key; otherwise set `tls_client_key`."""
    tls_client_key: str | None = None
    """Path to the PEM private key of `tls_client_cert` (unencrypted). Requires
    `tls_client_cert`."""
    client_authentication: TlsClientAuth | PrivateKeyJwt | None = None
    """How the client authenticates to Keycloak. `None` (the default): with `client_secret` it is
    sent in the form (`client_secret_post`); without one only `client_id` is sent, and admin
    access is refused. `TlsClientAuth()`: the client authenticates by its TLS certificate — only
    `client_id` is sent, admin access works without a secret, and `client_secret` must not be set
    (a configuration error). No SDK client certificate is required (a proxy may present it).
    `PrivateKeyJwt(...)`: the client authenticates by a signed JWT assertion — admin access works
    without a secret, and `client_secret` must not be set (a configuration error)."""

    def __post_init__(self) -> None:
        for name in ("server_url", "realm", "client_id"):
            v = getattr(self, name)
            if not v or not str(v).strip():
                raise KeycloakConfigError(f"Missing required config: {name}")
        _require_absolute_http_url(self.server_url)
        # 정규형으로 바꿔 둔다 — OIDC 엔드포인트 · JWKS · admin(기반 URL · 자기 그랜트)과
        # (frontend_url 이 없으면) issuer 가 전부 이 값에서 나온다(sync · aio 공통).
        # frozen 이라 object.__setattr__ 로만 쓸 수 있다.
        object.__setattr__(self, "server_url", _canonical_server_url(self.server_url))
        if self.frontend_url:
            # 같은 규칙 · 같은 정규형 — issuer 와 인가 URL 만 이 값에서 나온다(`oidc.py`).
            # None · 정확히 "" 는 미설정(= server_url)이라 검사하지 않는다(오늘과 같다).
            _require_absolute_http_url(self.frontend_url, "frontend_url")
            object.__setattr__(self, "frontend_url", _canonical_server_url(self.frontend_url))
        # realm 은 관리자 경로 조각이다 — 정확히 "." / ".." 는 URL 정규화에서 다른 경로로 접힌다.
        if self.realm in (".", ".."):
            raise KeycloakConfigError('realm cannot be "." or ".."')
        for name in ("scopes", "signature_algorithms"):
            # 문자열 하나는 글자마다 돈다 — `scopes="openid profile"` 이면 그랜트가
            # `scope="o p e n i d ..."` 를 보냈다. 빈 집합 검사보다 먼저다(`""` 도 문자열이다).
            if isinstance(getattr(self, name), (str, bytes)):
                raise KeycloakConfigError(
                    f"{name} must be a sequence of strings, not a single string"
                )
        if not self.signature_algorithms:
            # 빈 집합은 joserfc가 권장 기본(HS256 포함)으로 폴백해 알고리즘 혼동 방어를 무력화한다.
            raise KeycloakConfigError("signature_algorithms must be non-empty")
        for name in self.signature_algorithms:
            # 검증기가 검증할 수 없는 이름(소문자 · `none` · HS · 오타)은 모든 토큰을
            # 거부하게 만든다.
            if name not in VERIFIABLE_SIGNATURE_ALGORITHMS:
                raise KeycloakConfigError(f"unsupported signature algorithm: {name}")
        # read_timeout은 auth·admin 두 레인 모두 python-keycloak에 그대로 넘어간다 — 0 이하·NaN·
        # ±inf는 타임아웃으로 쓸 수 없는 값이다. 음수·비유한 clock_skew도 같다. jwks 간격은
        # `< 0`만으로는 NaN·+inf가 통과한다.
        # 쓸 수 없는 클라이언트가 에러 없이 생기지 않게 생성 시 거부한다(Ruby·.NET·JVM과 동일).
        if self.jwks_min_refetch_seconds < 0 or not math.isfinite(self.jwks_min_refetch_seconds):
            raise KeycloakConfigError("jwks_min_refetch_seconds must be >= 0")
        if not math.isfinite(self.read_timeout) or self.read_timeout <= 0:
            raise KeycloakConfigError("read_timeout must be > 0")
        if not math.isfinite(self.clock_skew) or self.clock_skew < 0:
            raise KeycloakConfigError("clock_skew must be >= 0")
        _require_tls_files(self.tls_ca_file, self.tls_client_cert, self.tls_client_key)
        _require_client_authentication(self.client_authentication, self.client_secret)

    def __repr__(self) -> str:
        return (
            f"KeycloakConfig(server_url={self.server_url!r}, realm={self.realm!r}, "
            f"client_id={self.client_id!r}, client_secret={mask(self.client_secret)!r}, "
            f"scopes={self.scopes!r}, client_authentication={self.client_authentication!r})"
        )


def _require_client_authentication(mode: object, client_secret: str | None) -> None:
    """`client_authentication` 은 `None` · `TlsClientAuth` · `PrivateKeyJwt` — 그 밖의 값은 필드
    이름만 싣는다(값을 인용하지 않는다). 방식과 비밀은 함께 둘 수 없다 — 빈 문자열도 설정한
    값이다(`None` 만 미설정). 오류는 비밀을 싣지 않는다."""
    if mode is None:
        return
    if not isinstance(mode, (TlsClientAuth, PrivateKeyJwt)):
        raise KeycloakConfigError(
            "client_authentication must be TlsClientAuth, PrivateKeyJwt or None"
        )
    if client_secret is not None:
        raise KeycloakConfigError(
            f"client_secret must not be set when client authentication is {mode.method}"
        )
