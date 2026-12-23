"""자체 강화 JWT 검증 (joserfc). python-keycloak의 decode_token에 의존하지 않는다.

joserfc의 `jwt.decode(..., algorithms=[...])`는 서명·알고리즘 핀닝을 수행한다
(`none`/미서명/미허용 알고리즘 토큰을 거부). 그러나 exp/nbf/iss/aud 클레임 검증은
호출자 책임이므로, 이 모듈이 issuer 정확일치·audience 포함검사·exp/nbf(+클록 스큐)를
수동으로 강제한다. 그 뒤에 토큰 종류별 검사(access 의 typ 허용 목록 Bearer · DPoP · id_token 의
typ 허용 목록 ID 와 azp)가 붙는다.
"""

from __future__ import annotations

import math
import time
from collections.abc import Collection
from typing import Any, Literal

from joserfc import jwt as _jwt
from joserfc.errors import (
    InvalidKeyIdError,
    InvalidPayloadError,
    MissingKeyError,
    UnsupportedAlgorithmError,
)
from joserfc.jwk import KeySet
from joserfc.jws import JWSRegistry
from joserfc.util import json_b64decode

from ..exceptions import TokenKeyError, TokenSignatureError, TokenValidationError
from ..tokens import ValidatedToken

#: 받는 토큰의 길이 상한(아홉 언어 공통). Microsoft.IdentityModel 의
#: `DefaultMaximumTokenSizeInBytes` 와 같은 수이고, Keycloak 26.6 기본값이 받는 가장 긴
#: Bearer(65,459 B)의 약 3.9 배라 서버가 낸 토큰은 거부하지 않는다.
JWT_MAX_BYTES = 256_000

#: 이 검증기가 공개 JWK 로 검증하는 JWS `alg` — 검증기가 쓰는 joserfc 레지스트리에서 `none` 과
#: HS(대칭 — JWKS 는 공개 키뿐이다)를 뺀 것. 설정(`KeycloakConfig.signature_algorithms`)은 이 밖의
#: 이름을 대소문자까지 정확히 견주어 거부한다 — 그 밖의 이름은 모든 토큰을 거부하게 만들 뿐이다.
VERIFIABLE_SIGNATURE_ALGORITHMS: frozenset[str] = frozenset(
    name for name in JWSRegistry.algorithms if name != "none" and not name.startswith("HS")
)

#: access 토큰의 `typ` — `org.keycloak.util.TokenUtil`(keycloak-client-common-synced 26.0.12)의
#: `TOKEN_TYPE_BEARER` · `TOKEN_TYPE_DPOP` 를 ASCII 소문자로 접은 값. access 경로는 이 둘만 받는다
#: (허용 목록 — Keycloak 자신의 `TokenVerifier.TokenTypeCheck` 가 `equalsIgnoreCase` 로 견준다).
_ACCESS_TOKEN_TYPES = frozenset({"bearer", "dpop"})

#: Keycloak 이 access 토큰이 **아닌** 토큰에 싣는 `typ` 클레임 값 — 같은 상수 일곱 중 access 토큰의
#: 둘(Bearer · DPoP)을 뺀 다섯. 허용 목록 밖이라 거부되고, 대소문자까지 정확히 이 다섯 중 하나일
#: 때만 거부 문구가 그 값을 말한다.
_NOT_ACCESS_TOKEN_TYPES = frozenset({"ID", "Refresh", "Offline", "Logout", "Serialized-ID"})

#: id_token 경로가 받는 유일한 `typ` — access 경로처럼 **허용 목록**이다.
#: Keycloak 26.6.9 는 id_token 을 한 곳
#: (`TokenManager.AccessTokenResponseBuilder.generateIDToken`)에서만 만들고 거기서 늘 `ID` 를
#: 싣는다(실서버 통합 시험도 `ID` 를 쟀다). 그래서 부재 · 문자열이 아닌 값 · 그 밖의 문자열은
#: 전부 거부다 — aud 에 client_id 가 있고 azp 가 client_id 인 access 토큰(typ `Bearer`,
#: 소문자 `bearer` 도)이 id_token 검사를 지나던 틈을 닫는다.
_ID_TYP = "ID"

#: 서명 키(kid)를 지금의 JWKS 에서 못 찾은 거부의 문구 — kid 는 토큰이 고른 값이라 싣지 않는다.
#: 파사드가 강제 재조회를 마친 뒤에도 못 찾으면 이것이고, 재조회 창(30초) 안이라 다시 가져오지
#: 못했으면 `UNKNOWN_KID_RATE_LIMITED` 다(rust `jwks.rs` 와 같은 문구).
UNKNOWN_KID = "unknown kid"
UNKNOWN_KID_RATE_LIMITED = "unknown kid (refetch rate-limited)"
PAYLOAD_NOT_OBJECT = "JWT payload is not a JSON object"

#: 검증하는 토큰의 종류 — 공통 검사(서명 · iss · aud · exp · nbf) 뒤에 붙는 검사가 종류마다 갈린다.
#: `access` 는 typ 허용 목록(`_ACCESS_TOKEN_TYPES`)을, `id_token` 은 typ 허용 목록
#: (`_ID_TYP`)과 azp 를(OIDC Core §3.1.3.7 ④⑤) 본다.
TokenKind = Literal["access", "id_token"]


def check_token_size(token: str) -> None:
    """상한을 넘는 토큰을 **어떤 일보다 먼저** 거부한다 — 나누기·디코드·JWKS 적재보다 앞이다.

    joserfc 도 조각마다 상한을 두지만(헤더 512 · 페이로드 128,000 · 서명 1,024 B) 그 전에
    토큰 전체를 `bytes` 로 옮기고 나눈다. 그리고 파사드는 그보다 먼저 JWKS 를 적재하므로,
    콜드 캐시에서는 쓰레기 토큰 하나가 IdP 요청 하나였다. 그래서 파사드(`_validate_for`)와
    `JwtValidator.validate` 가 둘 다 맨 앞에서 이것을 부른다.

    `str`·`bytes` 가 아닌 값은 재지 않는다 — 지금처럼 디코더가 SDK 오류로 거부한다
    (`len()` 의 raw `TypeError` 로 바꾸지 않는다).
    """
    # 단위는 `len()` — `str` 은 코드 포인트, `bytes` 는 바이트. 진짜 JWT 는 ASCII 라 둘이 같다.
    if isinstance(token, (str, bytes)) and len(token) > JWT_MAX_BYTES:
        raise TokenValidationError(f"token exceeds {JWT_MAX_BYTES} bytes")


def refuse_hs_algorithm(token: str, allowed_algs: Collection[str]) -> None:
    """⚠️ 허용 목록에 든 HS(대칭) 알고리즘을 **키를 찾기 전에** 거부한다(등록부
    hs-refusal-rests-on-libraries).

    검증 키는 realm JWKS(공개 문서)에서만 오므로 HMAC 비밀이 될 수 있는 것은 공개된 값뿐이다.
    설정 핀은 joserfc 가 디코드 안에서 — 파사드가 JWKS 를 적재한 **뒤**에 — 걸고, 그때까지 이 거부는
    oct 를 버리는 키 적재(`jwks_keys.py`)와 joserfc 의 키 종류 · alg 결합에 기대 있었다. 그래서 헤더
    alg 를 여기서 직접 본다. 허용 목록 밖의 alg 와 읽을 수 없는 헤더는 판정하지 않는다 — 지금처럼
    joserfc 가 거부한다. `check_token_size` 처럼 파사드(`_validate_for`, JWKS 적재 앞)와
    `JwtValidator.validate` 가 둘 다 부른다.
    """
    alg = _header(token).get("alg")
    if isinstance(alg, str) and alg in allowed_algs and alg.startswith("HS"):
        raise TokenSignatureError(f"algorithm not allowed: {alg} (a JWKS holds public keys only)")


def refuse_missing_kid(token: str, allowed_algs: Collection[str]) -> None:
    """비지 않은 문자열 `kid` 가 없는 헤더를 **키를 찾기 전에** 모르는 kid 로 거부한다
    (등록부 kid-missing-divergent).

    Keycloak 은 모든 토큰에 kid 를 쓰고, 재조회는 헤더에 kid 를 더하지 못한다 —
    그래서 JWKS 적재도 강제 재조회도 하지 않는다. joserfc 는 키 집합이 키 하나면 kid
    없는 토큰을 그 키로 받았다(실측). 핀 밖 alg 와 읽을 수 없는 헤더는 판정하지 않는다
    — 지금처럼 joserfc 가 거부한다. `refuse_hs_algorithm` 바로 뒤, 같은 세 자리가 부른다.
    """
    header = _header(token)
    alg = header.get("alg")
    kid = header.get("kid")
    if isinstance(alg, str) and alg in allowed_algs and not (isinstance(kid, str) and kid):
        raise TokenKeyError(UNKNOWN_KID)


def refuse_critical_header(token: str) -> None:
    """`crit` 가 있는 헤더를 **키를 찾기 전에** 거부한다.

    `crit` 는 검증기가 알아야 하는 헤더 매개변수를 부르고(RFC 7515 §4.1.11) 이 SDK 가 아는 것은
    없다. 토큰이 고른 이름은 싣지 않는다. `refuse_missing_kid` 바로 뒤, 같은 세 자리가 부른다.
    """
    if "crit" in _header(token):
        raise TokenValidationError("critical header parameters are not supported")


def _header(token: str | bytes) -> dict[str, Any]:
    """보호 헤더 — joserfc 와 같은 디코더로 읽는다. 읽을 수 없으면(객체가 아니어도) 빈 dict."""
    try:
        raw = token.encode() if isinstance(token, str) else token
        header = json_b64decode(raw.partition(b".")[0])
    except Exception:  # 기형 헤더 · 문자열이 아닌 토큰 — 판정은 지금의 길(joserfc)에 맡긴다
        return {}
    return header if isinstance(header, dict) else {}


def _instant(value: object) -> float | None:
    """`exp` · `nbf` 의 초 — JSON 수(정수 · 실수, 불리언 아님)이고 유한한 double 이면 그 값,
    아니면 `None`(거부). joserfc 는 페이로드를 그냥 `json.loads` 로 읽어 `1e400` 이 `inf`,
    `NaN` · `Infinity` 도 그대로 들어온다 — 예전의 `float(exp)` 비교는 그것을 만료되지 않는 토큰으로
    받았고 문자열 `"9999999999"` 도 받았다. double 로 넘치는 정수(10**400)도 유한하지 않은 것과
    같다(`float()` 가 `OverflowError`)."""
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    try:
        seconds = float(value)
    except OverflowError:
        return None
    return seconds if math.isfinite(seconds) else None


class JwtValidator:
    """joserfc 기반 자체 강화 JWT 검증기.

    - 길이: `JWT_MAX_BYTES` 를 넘으면 디코드 전에 평범한 `TokenValidationError` 다
      (서명 실패 하위 타입이 아니라 JWKS 재조회를 부르지 않는다).
    - 서명 검증 + 알고리즘 핀닝: `allowed_algs`에 없는 알고리즘(`none` 포함)·미서명
      토큰은 joserfc가 디코드 단계에서 거부한다. 허용된 HS 는 그보다 앞, 키를 찾기 전에
      거부한다(`refuse_hs_algorithm`).
    - issuer: 정확 일치(exact match).
    - audience: 포함 검사(containment) — `aud` 클레임이 문자열이면 `==`, 리스트면
      멤버십(`in`)으로 판단한다(다중 audience를 갖는 실제 Keycloak 토큰 대응).
    - exp: 필수 클레임. `now - clock_skew >= exp`이면 만료로 간주.
    - nbf: 선택 클레임. `now + clock_skew < nbf`이면 아직 유효하지 않음으로 간주.
    - 종류(`kind`)별 검사 — 위 검사가 다 통과한 **뒤**다.
      - `access`(기본): `typ` 클레임이 ASCII 대소문자를 무시하고 `Bearer` · `DPoP` 와 같은
        문자열일 때만 받는다(허용 목록 — `_ACCESS_TOKEN_TYPES`). 부재 · 문자열이 아닌 값 · 그 밖의
        문자열은 거부다 — typ 없는 realm 서명 JWT(JARM 인가 응답, aud = client_id)가 통과했다.
        정확히 Keycloak 의 access 아닌 종류(`_NOT_ACCESS_TOKEN_TYPES`)면 문구가 그 값을 말하고,
        나머지는 상수 문구다(토큰이 고른 typ 를 싣지 않는다).
      - `id_token`: typ 가 정확히 문자열 `ID` 여야 한다(허용 목록 — `_ID_TYP`, 문구는
        상수라 토큰이 고른 값을 싣지 않는다). 그다음 OIDC Core §3.1.3.7 ④⑤ — aud 가 둘
        이상이면 azp 가 있어야 하고, 있는 azp 는 `audience` 와 같은 문자열이어야 한다. 이
        종류의 `audience` 는 곧 client_id 다(파사드의 `validate_id_token` 과 코드 교환이 그렇게
        넘긴다).
      ⚠️ 판정이 기본값(`access`)으로 떨어지게 둔다 — 종류를 빠뜨린 검증기는 typ 를
      보는 쪽이다.
    - 서명/알고리즘/키(kid) 결정 실패는 `TokenSignatureError`(`TokenValidationError`의
      하위 타입)로, 클레임(issuer/audience/exp/nbf/typ/azp) 실패는 평범한 `TokenValidationError`
      로 래핑되어 전파된다 — 호출자가 "JWKS 재조회로 복구 가능한 실패"와 "재조회해도
      소용없는 실패"를 구분할 수 있게 하기 위함이다.
    """

    def __init__(
        self,
        issuer: str,
        audience: str,
        allowed_algs: tuple[str, ...] = ("RS256",),
        clock_skew: float = 30.0,
        *,
        kind: TokenKind = "access",
    ) -> None:
        if not allowed_algs:
            # joserfc는 algorithms=[]/None이면 권장 알고리즘 집합(HS256 포함)으로
            # 폴백한다 — 빈 튜플을 허용하면 알고리즘 혼동 방어가 조용히 무력화된다.
            raise ValueError("allowed_algs must be non-empty")
        self._issuer = issuer
        self._audience = audience
        self._kind = kind
        self._algs: list[str] = list(allowed_algs)
        self._skew = clock_skew
        # ⚠️ 레지스트리를 넘기면 joserfc 는 `algorithms=` 를 보지 않는다 — 핀은 레지스트리가 든다.
        self._registry = JWSRegistry(algorithms=self._algs)
        # joserfc 의 페이로드 조각 상한(기본 128,000 B)을 위 상한으로 올린다. 그대로 두면 상한 안의
        # 진짜 서명 토큰(실측: 255,993 자 · 페이로드 조각 255,598 B)이 `ExceededSizeError` 로
        # 거부돼, 상한까지 받는 다른 여덟 언어와 받는 토큰이 갈린다. 조각은 토큰보다 길 수
        # 없으니 길이 상한은 `check_token_size` 하나다.
        self._registry.max_payload_length = JWT_MAX_BYTES

    def validate(self, token: str, key_set: KeySet) -> ValidatedToken:
        check_token_size(token)
        refuse_hs_algorithm(token, self._algs)
        refuse_missing_kid(token, self._algs)
        refuse_critical_header(token)
        decoded = self._decode(token, key_set)
        if isinstance(decoded, TokenValidationError):
            # ⚠️ `except` 블록 **밖**에서 던진다 — 안에서 던지면 `from None` 이어도 `__context__` 에
            # joserfc 예외가 남고, 그 메시지가 kid · alg 를 그대로(CR LF 까지) 싣는다.
            raise decoded

        # joserfc 1.8 앞 판은 유효한 JSON 이면 무엇이든 준다(1.8 부터는 `InvalidPayloadError` —
        # `_decode`) — `dict()` 는 이름 · 값 쌍의 목록도 읽었다.
        payload: object = decoded.claims
        if not isinstance(payload, dict):
            raise TokenValidationError(PAYLOAD_NOT_OBJECT)
        claims: dict[str, Any] = dict(payload)
        # 클레임 검사는 변환하지 않고 타입을 먼저 본다(`_instant`) — 예전의 `float(exp)` 는 문자열을
        # 받아 주고(`"9999999999"`) 그 밖의 값에서 값을 인용하는 raw 예외를 던져 `Malformed claim
        # value` 로 덮었다. 이제 거부는 전부 고정 문구의 `TokenValidationError` 다.
        self._check_claims(claims)

        aud = claims.get("aud")
        if isinstance(aud, list):
            audiences: tuple[str, ...] = tuple(aud)
        else:
            audiences = (aud,) if aud else ()

        return ValidatedToken(
            subject=claims.get("sub"),
            issuer=claims.get("iss"),
            audience=audiences,
            expires_at=claims.get("exp"),
            issued_at=claims.get("iat"),
            claims=claims,
        )

    def _decode(self, token: str, key_set: KeySet) -> _jwt.Token | TokenValidationError:
        """joserfc 디코드 — 실패는 던지지 않고 SDK 거부로 **돌려준다**(던지는 자리는 호출자다).

        거부는 종류마다 고정 문구이고 원인을 달지 않는다: joserfc 의 메시지는 토큰이 고른 값을
        인용한다(`No key for kid: '<kid>'` · `Algorithm of '<alg>' is not supported`).
        """
        try:
            return _jwt.decode(token, key_set, registry=self._registry)
        except (InvalidKeyIdError, MissingKeyError):
            # 현재 JWKS로 서명 키(kid)를 해석 불가 — 키 회전 가능성(재조회 가치 있음).
            # 서명 위조(BadSignatureError)와 구분해, 위조 토큰이 certs() 재조회를
            # 유발하는 미인증 DoS 증폭을 막는다.
            return TokenKeyError(UNKNOWN_KID)
        except UnsupportedAlgorithmError:
            # 허용 목록 밖의 alg(joserfc 레지스트리가 모르거나 핀 밖) — 재조회해도 소용없다.
            return TokenSignatureError("algorithm not allowed")
        except InvalidPayloadError:  # 서명은 맞았다 — 서명 실패로 분류하지 않는다
            return TokenValidationError(PAYLOAD_NOT_OBJECT)
        except Exception:
            # 서명 불일치·미서명·기형 등 — 재조회해도 소용없는 실패
            return TokenSignatureError("JWT signature/algorithm validation failed")

    def _check_claims(self, claims: dict[str, Any]) -> None:
        now = time.time()

        if claims.get("iss") != self._issuer:
            raise TokenValidationError("Issuer mismatch")

        aud = claims.get("aud")
        contained = (aud == self._audience) or (isinstance(aud, list) and self._audience in aud)
        if not contained:
            raise TokenValidationError("Audience not contained")

        exp = claims.get("exp")
        if exp is None:
            raise TokenValidationError("Missing exp claim")
        expires = _instant(exp)
        if expires is None:
            raise TokenValidationError("Invalid exp claim")
        if now - self._skew >= expires:
            raise TokenValidationError("Token expired")

        nbf = claims.get("nbf")
        if nbf is not None:
            not_before = _instant(nbf)
            if not_before is None:
                raise TokenValidationError("Invalid nbf claim")
            if now + self._skew < not_before:
                raise TokenValidationError("Token not yet valid")

        if self._kind == "id_token":
            # 종류가 azp 보다 먼저다 — 그 토큰이 id_token 인지가 azp 를 읽을 전제다.
            self._check_id_token_type(claims)
            self._check_authorized_party(claims)
        else:
            self._check_access_type(claims)

    def _check_access_type(self, claims: dict[str, Any]) -> None:
        """(access) 허용 목록 — typ 가 ASCII 대소문자를 무시하고 `Bearer` · `DPoP` 와 같은 문자열일
        때만 받는다. 서명 · iss · aud · exp 만으로는 id_token · 백채널 로그아웃 토큰 · typ 없는 JARM
        인가 응답이 access 검증을 통과했다(aud 가 client_id 라 기대 audience 의 기본값과 같다)."""
        typ = claims.get("typ")
        if isinstance(typ, str):
            # ASCII 만 접는다 — `isascii()` 뒤의 `lower()` 는 A 부터 Z 까지만 바꾼다.
            if typ.isascii() and typ.lower() in _ACCESS_TOKEN_TYPES:
                return
            if typ in _NOT_ACCESS_TOKEN_TYPES:
                # typ 는 다섯 상수 중 하나라 그대로 실어도 토큰 내용이 새지 않는다.
                raise TokenValidationError(f"Token is not an access token (typ {typ})")
        # 그 밖은 상수 문구 — 토큰이 고른 typ 를 싣지 않는다.
        raise TokenValidationError("Token is not an access token (typ is not Bearer or DPoP)")

    def _check_id_token_type(self, claims: dict[str, Any]) -> None:
        """(id_token) 종류 — typ 가 정확히(대소문자까지) 문자열 `ID` 가 아니면 거부한다."""
        if claims.get("typ") != _ID_TYP:
            # typ 값은 싣지 않는다 — 토큰이 고른 문자열이다(azp 를 싣지 않는 것과 같은 이유).
            raise TokenValidationError('Token is not an id_token (typ is not "ID")')

    def _check_authorized_party(self, claims: dict[str, Any]) -> None:
        """(id_token) OIDC Core §3.1.3.7 ④⑤ — azp 는 이 id_token 을 받은 클라이언트다."""
        aud = claims.get("aud")
        if "azp" not in claims:
            if isinstance(aud, list) and len(aud) > 1:
                raise TokenValidationError("Missing azp claim for multiple audiences")
            return
        azp = claims["azp"]
        if not isinstance(azp, str) or azp != self._audience:
            # azp 값은 싣지 않는다 — 토큰 내용을 오류 문구로 옮기지 않는다.
            raise TokenValidationError("Authorized party (azp) mismatch")
