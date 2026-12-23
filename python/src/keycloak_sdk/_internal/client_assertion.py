"""`private_key_jwt` (RFC 7523 §2.2 · OIDC Core §9) — the key, parsed once, and the assertion,
signed fresh for every request.

**Parsing (config time, `PrivateKeyJwt.__init__`).** Rules in a fixed order — a value breaking
several gets the first one's message (nine-language contract): (1) the algorithm is on the allowlist
(exact, case-sensitive — no ES512: not every SDK of the nine can sign P-521); (2) after trimming
surrounding whitespace the text is exactly one `-----BEGIN PRIVATE KEY-----` …
`-----END PRIVATE KEY-----` block and nothing else (not `RSA PRIVATE KEY` · `EC PRIVATE KEY` ·
`ENCRYPTED PRIVATE KEY` · a public key or certificate · text around it · a second block) **and**
`cryptography` loads it; (3) the key family (and curve) matches the algorithm — the PKCS#8
algorithm identifier too: an RSASSA-PSS-only key (`id-RSASSA-PSS`) loads as an RSA key, yet it is
not an `rsaEncryption` key; Ed25519 · X25519 · DSA keys also land here; (4) an RSA modulus has
≥ 2048 bits. No message quotes the input, and every refusal is
raised outside the `except` that saw the parser fail — no `__cause__` / `__context__` carries it.

**Signing (each request).** python-keycloak 7.1.1 puts the client credential into every request
that identifies the client through one instance method, `KeycloakOpenID._add_secret_key(payload)` —
the grants (`token` · `refresh_token` and their `a_` mirrors), `introspect`, `logout`. `asserting`
wraps it: the wrapped call keeps its own behaviour (it adds `client_secret` only when one is set —
never in this mode) and then **sets** `client_assertion_type` · `client_assertion`, with a new
assertion each call. The auth lane installs the wrapper on its `KeycloakOpenID` (`install`); the
admin lane installs it on the nested grant object through the admin guard (`admin_guard._plan`),
which re-checks it before every admin request.

`cryptography` is not a declared dependency of this SDK — it is joserfc's (and jwcrypto's) runtime
requirement, which joserfc itself parses PEM keys with.
"""

from __future__ import annotations

import base64
import contextlib
import re
import time
import uuid
from collections.abc import Callable
from typing import TYPE_CHECKING, Any

from cryptography.exceptions import UnsupportedAlgorithm
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa
from joserfc import jwt
from joserfc.jwk import ECKey, RSAKey

from ..exceptions import KeycloakAuthError, KeycloakConfigError

if TYPE_CHECKING:
    from ..config import PrivateKeyJwt

#: The algorithms a client assertion may be signed with — the asymmetric JWS algorithms Keycloak's
#: "Signed JWT" authenticator verifies.
ALGORITHMS = ("RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384")
ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
#: The assertion's lifetime in seconds (`exp - iat`).
LIFETIME = 60
_CURVES: dict[str, type[ec.EllipticCurve]] = {
    "ES256": ec.SECP256R1,
    "ES384": ec.SECP384R1,
}
_MIN_RSA_BITS = 2048
_BEGIN = "-----BEGIN PRIVATE KEY-----"
_END = "-----END PRIVATE KEY-----"
#: The DER value of the PKCS#8 algorithm OID `rsaEncryption` (1.2.840.113549.1.1.1).
_RSA_ENCRYPTION = bytes.fromhex("2a864886f70d010101")
_ALGORITHM_ERROR = "private_key_jwt algorithm must be one of " + ", ".join(ALGORITHMS)
_PEM_ERROR = (
    "private_key_jwt key must be an unencrypted PKCS#8 PEM private key "
    "(convert with: openssl pkcs8 -topk8 -nocrypt)"
)
_SIZE_ERROR = f"private_key_jwt RSA key must be at least {_MIN_RSA_BITS} bits"
SIGNING_ERROR = "private_key_jwt client assertion could not be signed"
_SUPPORT = (
    "Pin python-keycloak to a supported version (>=7.1,<8) and report this at "
    "https://github.com/xzawed/KeyCloakSDK/issues."
)

SigningKey = RSAKey | ECKey
#: The form fields of one client assertion — a new one per call.
AssertionFields = Callable[[], dict[str, str]]


def _loaded(pem: object) -> tuple[object, bytes]:
    """Rule 2 — the one unencrypted PKCS#8 private key `pem` is, as `cryptography` loads it, and
    the algorithm OID (DER value) its PKCS#8 names. The two markers are the text's only
    `-----` runs, at its two ends."""
    text = pem.strip() if isinstance(pem, str) else ""
    if not (text.startswith(_BEGIN) and text.endswith(_END) and text.count("-----") == 4):
        raise KeycloakConfigError(_PEM_ERROR)
    key: object = None
    algorithm = b""
    # Refused below, outside this block — nothing of the parser's error is kept.
    with contextlib.suppress(ValueError, TypeError, UnsupportedAlgorithm, IndexError):
        loaded = serialization.load_pem_private_key(text.encode("utf-8"), password=None)
        body = text[len(_BEGIN) : -len(_END)]
        if ":" in body:  # RFC 1421 headers (`Name: value` lines up to a blank line) — skipped
            body = re.split(r"\r?\n[ \t]*\r?\n", body.strip(), maxsplit=1)[-1]
        algorithm = _key_algorithm(base64.b64decode(body))
        key = loaded
    if key is None:
        raise KeycloakConfigError(_PEM_ERROR)
    return key, algorithm


def _content(der: bytes, at: int) -> tuple[int, int]:
    """(start, length) of the content of the DER element at `at` — short or long form length."""
    first = der[at + 1]
    if first < 0x80:
        return at + 2, first
    size = first & 0x7F
    return at + 2 + size, int.from_bytes(der[at + 2 : at + 2 + size], "big")


def _key_algorithm(der: bytes) -> bytes:
    """The algorithm OID (DER value) of a PKCS#8 `PrivateKeyInfo` `cryptography` already loaded —
    SEQUENCE { version INTEGER, privateKeyAlgorithm SEQUENCE { algorithm OID, … }, … }."""
    version, _ = _content(der, 0)
    start, length = _content(der, version)
    algorithm, _ = _content(der, start + length)
    start, length = _content(der, algorithm)
    return der[start : start + length]


def parse_signing_key(pem: object, algorithm: object) -> SigningKey:
    """The signing key of `pem` for `algorithm`, after rules 1 to 4 (module docstring).
    `KeycloakConfigError` otherwise."""
    if not isinstance(algorithm, str) or algorithm not in ALGORITHMS:
        raise KeycloakConfigError(_ALGORITHM_ERROR)
    key, key_algorithm = _loaded(pem)
    mismatch = KeycloakConfigError(f"private_key_jwt key does not match algorithm {algorithm}")
    curve = _CURVES.get(algorithm)
    if curve is not None:
        if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, curve):
            raise mismatch
        ec_key: ECKey = ECKey.import_key(key)  # joserfc 1.8 types import_key as Any
        return ec_key
    if not isinstance(key, rsa.RSAPrivateKey) or key_algorithm != _RSA_ENCRYPTION:
        raise mismatch
    if key.key_size < _MIN_RSA_BITS:
        raise KeycloakConfigError(_SIZE_ERROR)
    rsa_key: RSAKey = RSAKey.import_key(key)
    return rsa_key


def assertion_fields(auth: PrivateKeyJwt, client_id: str, audience: str) -> AssertionFields:
    """The form fields of a fresh client assertion for `client_id`, audience `audience` (the
    realm issuer the SDK validates tokens against) — signed when called, never cached."""
    algorithm = auth.algorithm
    header: dict[str, Any] = {"alg": algorithm}
    if auth.key_id is not None:
        header["kid"] = auth.key_id
    key = auth._key

    def fields() -> dict[str, str]:
        now = int(time.time())
        claims = {
            "iss": client_id,
            "sub": client_id,
            "aud": audience,
            "jti": str(uuid.uuid4()),
            "iat": now,
            "exp": now + LIFETIME,
        }
        signed: str | None = None
        # Refused below, outside this block — no cause or context.
        with contextlib.suppress(Exception):
            signed = jwt.encode(header, claims, key, algorithms=[algorithm], default_type=None)
        if signed is None:
            raise KeycloakAuthError(SIGNING_ERROR)
        return {"client_assertion_type": ASSERTION_TYPE, "client_assertion": signed}

    return fields


def asserting(
    add_secret_key: Callable[[dict[str, Any]], dict[str, Any]], fields: AssertionFields
) -> Callable[[dict[str, Any]], dict[str, Any]]:
    """`KeycloakOpenID._add_secret_key` that also sets the two assertion fields (replacing, never
    appending) — a new assertion each call."""

    def added(payload: dict[str, Any]) -> dict[str, Any]:
        result = add_secret_key(payload)
        result.update(fields())
        return result

    return added


def missing(what: str) -> KeycloakConfigError:
    """The refusal when python-keycloak no longer has the method the assertion goes through."""
    return KeycloakConfigError(
        f"cannot send the private_key_jwt client assertion on the {what}: this SDK expects "
        f"python-keycloak to expose KeycloakOpenID._add_secret_key, but it is missing or not "
        f"callable. {_SUPPORT}"
    )


def install(openid: Any, fields: AssertionFields) -> None:
    """Every client-identifying request of the auth lane's `openid` carries a fresh assertion."""
    add = getattr(openid, "_add_secret_key", None)
    if not callable(add):
        raise missing("auth requests")
    vars(openid)["_add_secret_key"] = asserting(add, fields)
