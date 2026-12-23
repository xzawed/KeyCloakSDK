"""`private_key_jwt` client authentication (RFC 7523 §2.2 / OIDC Core §9) — config and wire.

Every request that identifies the client (the three grants, introspection, logout and admin's own
client_credentials grant — and the refresh grant admin sends when its token expires) is read off a
real HTTP server (`test_tls_client_auth._fake_idp`): the form carries `client_assertion_type` and a
fresh `client_assertion`, no `client_secret` key and no `Authorization` header; `client_id` is
absent or exactly the configured client id. The assertion is decoded and verified with the
matching public key (`fixtures/pkjwt/*-pub.pem`).

The key fixtures carry the marker `TESTING KEY` (secret scanners) — swapped back before use.
"""

from __future__ import annotations

import base64
import copy
import pickle
import pprint
import time
from pathlib import Path
from typing import Any

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import dsa, ec, ed25519, x25519
from joserfc import jwt as jjwt
from joserfc.jwk import ECKey, RSAKey

import keycloak_sdk
from keycloak_sdk import (
    KeycloakAuthError,
    KeycloakConfig,
    KeycloakConfigError,
    PrivateKeyJwt,
    TlsClientAuth,
)

from .test_tls_client_auth import LANES, SITES, _call, _client, _fake_idp, _Sent

FIXTURES = Path(__file__).parent / "fixtures" / "pkjwt"
ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
ALG_ERROR = (
    "private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, "
    "ES256, ES384"
)
PEM_ERROR = (
    "private_key_jwt key must be an unencrypted PKCS#8 PEM private key "
    "(convert with: openssl pkcs8 -topk8 -nocrypt)"
)
SIZE_ERROR = "private_key_jwt RSA key must be at least 2048 bits"
KID_ERROR = "private_key_jwt key_id must not be empty"
CONFLICT_ERROR = "client_secret must not be set when client authentication is private_key_jwt"


def _pem(name: str) -> str:
    return (FIXTURES / name).read_text(encoding="ascii").replace("TESTING KEY", "PRIVATE KEY")


RSA = _pem("rsa2048.pem")
EC256 = _pem("ec-p256.pem")
#: A line of the RSA key body — key-specific (line 2 starts with the generic PKCS#8 prefix).
RSA_BODY = RSA.splitlines()[3]
EC_BODY = EC256.splitlines()[2]


def _public(name: str, alg: str) -> RSAKey | ECKey:
    data = (FIXTURES / name).read_bytes()
    return RSAKey.import_key(data) if alg[0] in "RP" else ECKey.import_key(data)


_DUE = {"token_type": "Bearer", "expires_in": 0, "refresh_token": "rt-tls"}


def _cfg(url: str = "https://kc.example", **extra: Any) -> KeycloakConfig:
    extra.setdefault("client_authentication", PrivateKeyJwt(RSA))
    return KeycloakConfig(server_url=url, realm="r", client_id="c", **extra)


async def _requests(lane: str, site: str, times: int = 1, **extra: Any) -> tuple[list[_Sent], str]:
    """The client-identifying requests `times` calls of `site` sent (admin: the grants only), and
    the server_url-based realm issuer of that IdP."""
    act, path = SITES[site]
    with _fake_idp() as idp:
        async with _client(lane, _cfg(idp.url, **extra)) as kc:
            for n in range(times):
                if n and site == "admin_self_grant":
                    # An admin token that is already due — python-keycloak then sends its
                    # refresh grant (its token setter: expires_at = now + 0.9 * expires_in).
                    kc.admin.raw.connection.token = {**_DUE, "access_token": "tok-tls"}
                await _call(lane, lambda: act(kc))
        sent = idp.seen()
    picked = [s for s in sent if s.method == "POST" and s.path == path]
    assert len(picked) == times, sent
    return picked, idp.url + "/realms/r"


def _assertion(request: _Sent) -> str:
    form = request.form
    assert form.get("client_assertion_type") == [ASSERTION_TYPE]
    assert len(form.get("client_assertion", [])) == 1
    assert form.get("client_id") in (None, ["c"])
    assert "client_secret" not in form
    assert request.authorization is None
    return form["client_assertion"][0]


def _verified(
    token: str, alg: str = "RS256", public: str = "rsa2048-pub.pem"
) -> tuple[dict[str, Any], dict[str, Any]]:
    decoded = jjwt.decode(token, _public(public, alg), algorithms=[alg])
    return dict(decoded.header), dict(decoded.claims)


# --- T1 · T2 · T7: request shape and the assertion, every site ---


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("site", list(SITES))
async def test_private_key_jwt_every_site_sends_a_verifiable_assertion(
    lane: str, site: str
) -> None:
    # admin included — no secret is configured and admin is not refused (T7).
    (request,), issuer = await _requests(lane, site)
    header, claims = _verified(_assertion(request))
    assert header == {"alg": "RS256"}  # no kid unless configured, no typ
    assert set(claims) == {"iss", "sub", "aud", "jti", "iat", "exp"}
    assert claims["iss"] == claims["sub"] == "c"
    assert claims["aud"] == issuer
    assert claims["exp"] - claims["iat"] == 60
    assert abs(claims["iat"] - time.time()) <= 5
    assert isinstance(claims["jti"], str)
    assert len(claims["jti"]) >= 32


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("site", ["client_credentials", "admin_self_grant"])
async def test_private_key_jwt_audience_is_the_frontend_issuer(lane: str, site: str) -> None:
    (request,), _ = await _requests(lane, site, frontend_url="https://login.example/auth")
    _, claims = _verified(_assertion(request))
    assert claims["aud"] == "https://login.example/auth/realms/r"


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("site", ["client_credentials", "admin_self_grant"])
async def test_private_key_jwt_audience_is_the_server_issuer(lane: str, site: str) -> None:
    (request,), issuer = await _requests(lane, site)
    _, claims = _verified(_assertion(request))
    assert claims["aud"] == issuer
    assert isinstance(claims["aud"], str)


@pytest.mark.parametrize("lane", LANES)
async def test_private_key_jwt_key_id_goes_in_the_header(lane: str) -> None:
    auth = PrivateKeyJwt(RSA, key_id="kid-1")
    (request,), _ = await _requests(lane, "client_credentials", client_authentication=auth)
    header, _ = _verified(_assertion(request))
    assert header == {"alg": "RS256", "kid": "kid-1"}


@pytest.mark.parametrize("lane", LANES)
async def test_private_key_jwt_admin_uses_the_grant_it_obtained(lane: str) -> None:
    with _fake_idp() as idp:
        async with _client(lane, _cfg(idp.url)) as kc:
            assert await _call(lane, lambda: kc.admin.users.search()) == []
        sent = idp.seen()
    assert [(s.method, s.path, s.authorization) for s in sent] == [
        ("POST", "/realms/r/protocol/openid-connect/token", None),
        ("GET", "/admin/realms/r/users", "Bearer tok-tls"),
    ]
    assert sent[0].form.get("grant_type") == ["client_credentials"]


# --- T3: fresh assertion per request ---


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize("site", ["client_credentials", "introspection", "admin_self_grant"])
async def test_private_key_jwt_each_request_has_a_new_jti(lane: str, site: str) -> None:
    (first, second), _ = await _requests(lane, site, times=2)
    jtis = {_verified(_assertion(r))[1]["jti"] for r in (first, second)}
    assert len(jtis) == 2
    if site == "admin_self_grant":
        # The second one is python-keycloak's refresh grant — it carries the assertion too.
        assert first.form["grant_type"] == ["client_credentials"]
        assert second.form["grant_type"] == ["refresh_token"]


# --- T6: EC and PSS ---


@pytest.mark.parametrize("lane", LANES)
@pytest.mark.parametrize(
    ("alg", "pem", "public"),
    [("ES256", EC256, "ec-p256-pub.pem"), ("PS256", RSA, "rsa2048-pub.pem")],
)
async def test_private_key_jwt_es256_and_ps256_verify(
    lane: str, alg: str, pem: str, public: str
) -> None:
    auth = PrivateKeyJwt(pem, algorithm=alg)
    (request,), _ = await _requests(lane, "client_credentials", client_authentication=auth)
    header, claims = _verified(_assertion(request), alg, public)
    assert header["alg"] == alg
    assert claims["iss"] == "c"


@pytest.mark.parametrize("rsa_alg", ["RS384", "RS512", "PS384", "PS512"])
def test_private_key_jwt_other_algorithms_are_accepted(rsa_alg: str) -> None:
    assert PrivateKeyJwt(_pem("ec-p384.pem"), algorithm="ES384").algorithm == "ES384"
    assert PrivateKeyJwt(RSA, algorithm=rsa_alg).algorithm == rsa_alg


# --- T4: validation ---


def _refused(*args: Any, **kwargs: Any) -> KeycloakConfigError:
    with pytest.raises(KeycloakConfigError) as caught:
        PrivateKeyJwt(*args, **kwargs)
    exc = caught.value
    assert exc.__cause__ is None
    assert exc.__context__ is None
    return exc


def test_private_key_jwt_refusal_traceback_holds_no_key() -> None:
    # A failed construction's frames held the PEM argument and the half-built value (the facade
    # dump walk reached it) — the traceback is detached like every public entry point's.
    exc = _refused(RSA, algorithm="ES256")
    tb = exc.__traceback__
    while tb is not None:
        for value in tb.tb_frame.f_locals.values():
            assert value is not RSA
            assert not isinstance(value, PrivateKeyJwt)
        tb = tb.tb_next


@pytest.mark.parametrize(
    "alg", ["ES512", "rs256", "HS256", "none", "EdDSA", "", "RS256 ", None, 256]
)
def test_private_key_jwt_unsupported_algorithm(alg: Any) -> None:
    assert str(_refused(RSA, algorithm=alg)) == ALG_ERROR


def _sec1() -> str:
    key = serialization.load_pem_private_key(EC256.encode(), password=None)
    return key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.TraditionalOpenSSL,
        serialization.NoEncryption(),
    ).decode()


def _bad_pems() -> dict[str, Any]:
    cert = (Path(__file__).parent / "fixtures" / "tls" / "client.pem").read_text(encoding="ascii")
    return {
        "pkcs1": _pem("rsa2048-pkcs1.pem"),
        "sec1": _sec1(),
        "encrypted": _pem("rsa2048-encrypted.pem"),
        "rsa public": _pem("rsa2048-pub.pem"),
        "ec public": _pem("ec-p256-pub.pem"),
        "certificate": cert,
        "garbage": "CANARY-not-a-pem",
        "empty": "",
        "label only": "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n",
        "two keys": RSA + EC256,
        "same key twice": RSA + RSA,
        "text before": "my key:\n" + RSA,
        "text after": RSA + "# end\n",
        "key then certificate": RSA + cert,
        "bytes": RSA.encode(),
        "none": None,
    }


@pytest.mark.parametrize("case", list(_bad_pems()))
def test_private_key_jwt_rejects_non_pkcs8_pem(case: str) -> None:
    pem = _bad_pems()[case]
    exc = _refused(pem)
    assert str(exc) == PEM_ERROR
    if isinstance(pem, str) and pem:
        for line in pem.splitlines()[1:2]:
            assert line not in repr(exc)
    assert "CANARY" not in repr(exc)


@pytest.mark.parametrize(
    ("alg", "pem"),
    [
        ("ES256", RSA),
        ("RS256", EC256),
        ("PS256", EC256),
        ("ES384", EC256),
        ("ES256", _pem("ec-p384.pem")),
        ("ES256", _pem("ec-p521.pem")),
        ("ES384", _pem("ec-p521.pem")),
    ],
)
def test_private_key_jwt_key_does_not_match_algorithm(alg: str, pem: str) -> None:
    assert (
        str(_refused(pem, algorithm=alg)) == f"private_key_jwt key does not match algorithm {alg}"
    )


def _pkcs8(key: Any) -> str:
    return key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ).decode()


def _rsassa_pss_only() -> str:
    """The rsa2048 fixture re-labelled `id-RSASSA-PSS` (1.2.840.113549.1.1.10, no parameters) —
    the form `openssl genpkey -algorithm RSA-PSS` writes. `cryptography` loads it as an RSA key."""
    der = base64.b64decode("".join(RSA.strip().splitlines()[1:-1]))
    rest = bytes.fromhex("020100300b06092a864886f70d01010a") + der[4 + 18 :]
    pss = b"\x30\x82" + len(rest).to_bytes(2, "big") + rest
    body = base64.encodebytes(pss).decode().replace("\n", "")
    lines = [body[i : i + 64] for i in range(0, len(body), 64)]
    return "\n".join(["-----BEGIN PRIVATE KEY-----", *lines, "-----END PRIVATE KEY-----"])


def _other_families() -> dict[str, str]:
    return {
        "ed25519": _pkcs8(ed25519.Ed25519PrivateKey.generate()),
        "x25519": _pkcs8(x25519.X25519PrivateKey.generate()),
        "dsa": _pkcs8(dsa.generate_private_key(2048)),
        "secp256k1": _pkcs8(ec.generate_private_key(ec.SECP256K1())),
        "rsassa-pss": _rsassa_pss_only(),
    }


@pytest.mark.parametrize("family", list(_other_families()))
@pytest.mark.parametrize("alg", ["RS256", "PS256", "ES256"])
def test_private_key_jwt_other_key_families_do_not_match(family: str, alg: str) -> None:
    pem = _other_families()[family]
    # A loadable PKCS#8 block — rule 3, not rule 2.
    assert serialization.load_pem_private_key(pem.encode(), password=None) is not None
    assert (
        str(_refused(pem, algorithm=alg)) == f"private_key_jwt key does not match algorithm {alg}"
    )


def test_private_key_jwt_surrounding_whitespace_is_ignored() -> None:
    assert PrivateKeyJwt("\n  \t" + RSA + "\n\n  ").algorithm == "RS256"
    assert PrivateKeyJwt(RSA.replace("\n", "\r\n")).algorithm == "RS256"


@pytest.mark.parametrize(("pem", "alg"), [(RSA, "RS256"), (EC256, "ES256")], ids=["rsa", "ec"])
@pytest.mark.parametrize("eol", ["\n", "\r\n"], ids=["lf", "crlf"])
def test_private_key_jwt_rfc1421_headers_are_skipped(pem: str, alg: str, eol: str) -> None:
    """`cryptography` reads a PEM with encapsulated headers; the RSA path decoded them as key bytes
    and leaked an `IndexError`."""
    begin, _, body = pem.partition("\n")
    headed = f"{begin}\nX-Comment: prod key\nX-Owner: ops\n\n{body}".replace("\n", eol)
    PrivateKeyJwt(headed, alg)


def test_private_key_jwt_rsa_key_too_small() -> None:
    assert str(_refused(_pem("rsa1024.pem"))) == SIZE_ERROR
    assert str(_refused(_pem("rsa1024.pem"), algorithm="PS256")) == SIZE_ERROR


def test_private_key_jwt_empty_key_id() -> None:
    assert str(_refused(RSA, key_id="")) == KID_ERROR


def test_private_key_jwt_key_id_not_a_string() -> None:
    assert str(_refused(RSA, key_id=7)) == "private_key_jwt key_id must be a string or None"


def test_private_key_jwt_validation_order() -> None:
    # A value breaking several rules gets the first rule's message.
    assert str(_refused("CANARY-garbage", algorithm="HS256", key_id="")) == ALG_ERROR
    assert str(_refused("CANARY-garbage", algorithm="ES256", key_id="")) == PEM_ERROR
    assert str(_refused(_pem("rsa1024.pem"), algorithm="ES256", key_id="")) == (
        "private_key_jwt key does not match algorithm ES256"
    )
    assert str(_refused(_pem("rsa1024.pem"), key_id="")) == SIZE_ERROR


@pytest.mark.parametrize("secret", ["canary-secret-9f2", ""])
def test_private_key_jwt_with_client_secret_is_a_config_error(secret: str) -> None:
    with pytest.raises(KeycloakConfigError) as caught:
        _cfg(client_secret=secret)
    assert str(caught.value) == CONFLICT_ERROR
    assert caught.value.__cause__ is None
    assert caught.value.__context__ is None
    if secret:
        assert secret not in repr(caught.value)


def test_private_key_jwt_unknown_client_authentication_message() -> None:
    with pytest.raises(KeycloakConfigError) as caught:
        _cfg(client_authentication="private_key_jwt")
    assert str(caught.value) == "client_authentication must be TlsClientAuth, PrivateKeyJwt or None"


def test_private_key_jwt_value() -> None:
    auth = PrivateKeyJwt(RSA, algorithm="PS256", key_id="k1")
    assert (auth.method, auth.algorithm, auth.key_id) == ("private_key_jwt", "PS256", "k1")
    default = PrivateKeyJwt(RSA)
    assert (default.algorithm, default.key_id) == ("RS256", None)
    # Identity equality — two values never compare equal by their keys.
    assert default != PrivateKeyJwt(RSA)
    assert default == default
    with pytest.raises(AttributeError):
        default.algorithm = "RS512"  # type: ignore[misc]
    with pytest.raises(AttributeError):
        default.other = 1  # type: ignore[attr-defined]
    assert "PrivateKeyJwt" in keycloak_sdk.__all__


# --- T5: masking ---


def _forms(value: object) -> list[str]:
    return [repr(value), str(value), f"{value}", f"{value!r}", pprint.pformat(value)]


@pytest.mark.parametrize(("pem", "body"), [(RSA, RSA_BODY), (EC256, EC_BODY)])
def test_private_key_jwt_masking(pem: str, body: str) -> None:
    alg = "RS256" if pem is RSA else "ES256"
    auth = PrivateKeyJwt(pem, algorithm=alg, key_id="kid-9")
    cfg = _cfg(client_authentication=auth)
    for shown in (*_forms(auth), *_forms(cfg)):
        assert body not in shown
        assert "PRIVATE KEY" not in shown
    assert repr(auth) == f"PrivateKeyJwt(algorithm='{alg}', key_id='kid-9')"
    assert "client_authentication=PrivateKeyJwt(algorithm=" in repr(cfg)
    assert "private_key_pem" not in dir(auth)


def test_private_key_jwt_copy_and_pickle() -> None:
    auth = PrivateKeyJwt(RSA)
    assert copy.copy(auth) is auth
    assert copy.deepcopy(auth) is auth
    with pytest.raises(TypeError) as caught:
        pickle.dumps(auth)
    assert str(caught.value) == "PrivateKeyJwt cannot be pickled"
    assert RSA_BODY not in repr(caught.value)


def test_private_key_jwt_tls_mode_still_works() -> None:
    assert _cfg(client_authentication=TlsClientAuth()).client_authentication == TlsClientAuth()


# --- runtime signing failure ---


@pytest.mark.parametrize("lane", LANES)
async def test_private_key_jwt_signing_failure_is_an_sdk_error(
    lane: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    # client_assertion 은 `jwt.encode` 를 모듈 속성으로 부르므로 joserfc 모듈을 바꾸면
    # 그 호출에 닿는다(SDK 모듈의 비공개 이름을 거치지 않는다 — mypy attr-defined).
    from joserfc import jwt as joserfc_jwt

    def broken(*_args: Any, **_kwargs: Any) -> str:
        raise ValueError(RSA_BODY)

    monkeypatch.setattr(joserfc_jwt, "encode", broken)
    with _fake_idp() as idp:
        async with _client(lane, _cfg(idp.url)) as kc:
            with pytest.raises(KeycloakAuthError) as caught:
                await _call(lane, lambda: kc.auth.client_credentials_token())
        assert idp.seen() == []
    assert str(caught.value) == "private_key_jwt client assertion could not be signed"
    assert caught.value.__cause__ is None
    assert caught.value.__context__ is None


# --- python-keycloak without the method the assertion goes through ------------------------------


def test_private_key_jwt_auth_refuses_openid_without_add_secret_key() -> None:
    from types import SimpleNamespace

    from keycloak_sdk._internal.client_assertion import install

    with pytest.raises(KeycloakConfigError) as caught:
        install(SimpleNamespace(), dict)
    assert str(caught.value).startswith(
        "cannot send the private_key_jwt client assertion on the auth requests: this SDK expects "
        "python-keycloak to expose KeycloakOpenID._add_secret_key"
    )


def test_private_key_jwt_admin_refuses_grant_object_without_add_secret_key() -> None:
    from keycloak import KeycloakAdmin

    from keycloak_sdk._internal.admin_guard import arm_admin

    admin = KeycloakAdmin(
        server_url="https://kc.example",
        realm_name="r",
        client_id="c",
        grant_type="client_credentials",
    )
    nested = admin.connection.keycloak_openid
    vars(nested)["_add_secret_key"] = None
    with pytest.raises(KeycloakConfigError) as caught:
        arm_admin(admin, dict)
    assert str(caught.value).startswith(
        "cannot send the private_key_jwt client assertion on the admin token grant"
    )
    # All or nothing — nothing was hooked and the class was not replaced.
    assert type(admin) is KeycloakAdmin
    assert vars(nested)["_add_secret_key"] is None
    assert "__kcsdk_client_assertion__" not in vars(admin)
