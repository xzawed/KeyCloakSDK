//! `private_key_jwt` client authentication (RFC 7523 §2.2 · OIDC Core §9) — the key is parsed and checked once, when
//! [`PrivateKeyJwt::new`] runs, and every request that identifies the client signs a fresh assertion with it.
//!
//! ⚠️ **Every private-key operation is `ring`'s** (`RsaKeyPair` · `EcdsaKeyPair`, already in the tree through rustls).
//! Never sign with `jsonwebtoken`'s `encode`/`EncodingKey` here: with `rust_crypto` that is `rsa` 0.9 (RUSTSEC-2023-0071,
//! Marvin timing) and `p256`/`p384` on `crypto-bigint` 0.5 (RUSTSEC-2026-0387, not constant time) — `rust-ci.yml`'s
//! `cargo audit` ignores both only because shipped code does no private-key operation with them. The PEM label, the
//! PKCS#8 structure, the algorithm / curve OIDs and the RSA modulus length are read with `pkcs8`/`der` (decoding only,
//! no arithmetic on secret values), so the rule order holds before `ring` sees the key. The JWS is built here:
//! base64url(header) `.` base64url(claims), signed, and the signature appended.
use crate::error::{KeycloakError, Result};
use pkcs8::der::asn1::{AnyRef, UintRef};
use pkcs8::der::{Decode, SliceReader, Tag, Tagged};
use pkcs8::{ObjectIdentifier, PrivateKeyInfoRef, SecretDocument};
use ring::rand::SystemRandom;
use ring::signature::{
    ECDSA_P256_SHA256_FIXED_SIGNING, ECDSA_P384_SHA384_FIXED_SIGNING, EcdsaKeyPair,
    EcdsaSigningAlgorithm, RSA_PKCS1_SHA256, RSA_PKCS1_SHA384, RSA_PKCS1_SHA512, RSA_PSS_SHA256,
    RSA_PSS_SHA384, RSA_PSS_SHA512, RsaEncoding, RsaKeyPair,
};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

/// RFC 7523 §2.2 `client_assertion_type`.
const JWT_BEARER: &str = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

/// The form fields one request adds: `client_assertion_type` and `client_assertion` when `jwt` is set, none otherwise.
/// Every request site calls it in every mode, so the branch lives here (unit-gated), not in the boundary files.
pub(crate) fn assertion_fields(jwt: Option<&str>) -> Vec<(&'static str, &str)> {
    jwt.map(|jwt| {
        vec![
            ("client_assertion_type", JWT_BEARER),
            ("client_assertion", jwt),
        ]
    })
    .unwrap_or_default()
}

/// The assertion lifetime in seconds (`exp` − `iat`).
const LIFETIME_SECS: u64 = 60;

const NOT_PKCS8: &str = "private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)";
const BEGIN: &str = "-----BEGIN PRIVATE KEY-----";
const END: &str = "-----END PRIVATE KEY-----";

const RSA_ENCRYPTION: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.113549.1.1.1");
const EC_PUBLIC_KEY: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.10045.2.1");
const P256: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.10045.3.1.7");
const P384: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.3.132.0.34");

/// The key family an algorithm needs — and what a parsed PKCS#8 key is (P-521, Ed25519 and the rest are `Other`).
#[derive(Clone, Copy, PartialEq)]
enum Family {
    Rsa,
    P256,
    P384,
    Other,
}

/// The cross-language allowlist, in its message order.
const ALLOWED: [(&str, Family); 8] = [
    ("RS256", Family::Rsa),
    ("RS384", Family::Rsa),
    ("RS512", Family::Rsa),
    ("PS256", Family::Rsa),
    ("PS384", Family::Rsa),
    ("PS512", Family::Rsa),
    ("ES256", Family::P256),
    ("ES384", Family::P384),
];

/// `ring`'s RSA padding for an RS*/PS* name (only called with an allowlisted RSA name).
fn rsa_padding(alg: &str) -> &'static dyn RsaEncoding {
    match alg {
        "RS384" => &RSA_PKCS1_SHA384,
        "RS512" => &RSA_PKCS1_SHA512,
        "PS256" => &RSA_PSS_SHA256,
        "PS384" => &RSA_PSS_SHA384,
        "PS512" => &RSA_PSS_SHA512,
        _ => &RSA_PKCS1_SHA256,
    }
}

/// A `ring` key pair — the only holder of the private key.
enum KeyPair {
    Rsa(RsaKeyPair, &'static dyn RsaEncoding),
    Ec(EcdsaKeyPair),
}

fn config(message: impl Into<String>) -> KeycloakError {
    KeycloakError::Config(message.into())
}

/// Rule 2's shape: after trimming ASCII whitespace, exactly one `PRIVATE KEY` block and nothing else; the base64 body
/// decodes (pem-rfc7468, strict). Never quotes the input. CRLF line endings (a PEM saved on Windows) are read as LF —
/// under pkcs8 0.11 (pem-rfc7468 1.0) `SecretDocument::from_pem` fails a CRLF PEM with `Pem(Base64(InvalidEncoding))`
/// (measured), which 0.10 accepted.
fn decode_pem(pem: &str) -> Result<SecretDocument> {
    let lf: std::borrow::Cow<'_, str> = if pem.contains('\r') {
        pem.replace("\r\n", "\n").into()
    } else {
        pem.into()
    };
    let pem = lf.trim_matches(|c: char| c.is_ascii_whitespace());
    let body = pem
        .strip_prefix(BEGIN)
        .and_then(|rest| rest.strip_suffix(END))
        .ok_or_else(|| config(NOT_PKCS8))?;
    if body.contains("-----") {
        return Err(config(NOT_PKCS8));
    }
    match SecretDocument::from_pem(pem) {
        Ok(("PRIVATE KEY", doc)) => Ok(doc),
        _ => Err(config(NOT_PKCS8)),
    }
}

/// The bit length of the modulus of a PKCS#1 `RSAPrivateKey` (`SEQUENCE { version, modulus, … }`) — DER decoding of
/// the public modulus only.
fn modulus_bits(pkcs1: &[u8]) -> Option<usize> {
    let seq = AnyRef::from_der(pkcs1)
        .ok()
        .filter(|a| a.tag() == Tag::Sequence)?;
    let mut reader = SliceReader::new(seq.value()).ok()?;
    UintRef::decode(&mut reader).ok()?;
    let modulus = UintRef::decode(&mut reader).ok()?;
    let bytes = modulus.as_bytes();
    let first = bytes.iter().position(|b| *b != 0)?;
    Some((bytes.len() - first - 1) * 8 + (8 - bytes[first].leading_zeros() as usize))
}

/// A parsed key: its family, the RSA modulus length (0 otherwise), and the `ring` key pair — `None` for a family this
/// SDK does not sign or an RSA key under 2048 bits (rule 4 refuses it; `ring` would too).
type Parsed = (Family, usize, Option<KeyPair>);

/// Rule 2 — the PEM shape, a PKCS#8 `PrivateKeyInfo`, and a key `ring` accepts. Never quotes the input.
fn parse(pem: &str, rsa_padding: &'static dyn RsaEncoding) -> Result<Parsed> {
    let doc = decode_pem(pem)?;
    let der = doc.as_bytes();
    let info = PrivateKeyInfoRef::try_from(der).map_err(|_| config(NOT_PKCS8))?;
    let rejected = |_| config(NOT_PKCS8);
    if info.algorithm.oid == RSA_ENCRYPTION {
        let bits = modulus_bits(info.private_key.as_bytes()).ok_or_else(|| config(NOT_PKCS8))?;
        if bits < 2048 {
            return Ok((Family::Rsa, bits, None));
        }
        let pair = RsaKeyPair::from_pkcs8(der).map_err(rejected)?;
        return Ok((Family::Rsa, bits, Some(KeyPair::Rsa(pair, rsa_padding))));
    }
    if info.algorithm.oid != EC_PUBLIC_KEY {
        return Ok((Family::Other, 0, None));
    }
    let (family, alg): (Family, &'static EcdsaSigningAlgorithm) =
        match info.algorithm.parameters_oid().ok() {
            Some(curve) if curve == P256 => (Family::P256, &ECDSA_P256_SHA256_FIXED_SIGNING),
            Some(curve) if curve == P384 => (Family::P384, &ECDSA_P384_SHA384_FIXED_SIGNING),
            _ => return Ok((Family::Other, 0, None)),
        };
    let pair = EcdsaKeyPair::from_pkcs8(alg, der, &SystemRandom::new()).map_err(rejected)?;
    Ok((family, 0, Some(KeyPair::Ec(pair))))
}

/// RFC 7515 base64url without padding.
fn b64url(bytes: &[u8]) -> String {
    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let n = chunk
            .iter()
            .enumerate()
            .fold(0u32, |n, (i, b)| n | u32::from(*b) << (16 - 8 * i));
        for i in 0..=chunk.len() {
            out.push(char::from(ALPHABET[(n >> (18 - 6 * i) & 63) as usize]));
        }
    }
    out
}

/// `private_key_jwt` client authentication (RFC 7523 §2.2): every request that identifies the client — the token grants,
/// introspection, logout and the admin lane's own grant — carries a freshly signed JWT as `client_assertion` instead of
/// a secret. Pass it as [`crate::ClientAuthentication::PrivateKeyJwt`] to
/// [`crate::KeycloakClientBuilder::client_authentication`].
///
/// The key is parsed and checked once, by [`Self::new`]; only the parsed key is kept. `Debug` shows the method, the
/// algorithm and the key id — never the key.
#[derive(Clone)]
pub struct PrivateKeyJwt {
    alg_name: &'static str,
    kid: Option<String>,
    key_pair: Arc<KeyPair>,
}

impl PrivateKeyJwt {
    /// Parses and checks the signing key. `algorithm` `None` is `RS256`; `key_id` `None` sends no `kid` header.
    ///
    /// Refused, in this order, with `Config`, never quoting the input:
    /// 1. an algorithm other than RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384 (exact) —
    ///    `private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384`;
    /// 2. anything but exactly one unencrypted PKCS#8 `-----BEGIN PRIVATE KEY-----` block (surrounding whitespace
    ///    aside) holding a usable key — `private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert
    ///    with: openssl pkcs8 -topk8 -nocrypt)`;
    /// 3. a key that does not fit the algorithm (RS*/PS* need RSA, ES256 P-256, ES384 P-384) —
    ///    `private_key_jwt key does not match algorithm <ALG>`;
    /// 4. an RSA modulus under 2048 bits — `private_key_jwt RSA key must be at least 2048 bits`;
    /// 5. `key_id` `Some("")` — `private_key_jwt key_id must not be empty`.
    pub fn new(
        private_key_pem: &str,
        algorithm: Option<&str>,
        key_id: Option<&str>,
    ) -> Result<PrivateKeyJwt> {
        let wanted = algorithm.unwrap_or("RS256");
        let Some(&(alg_name, family)) = ALLOWED.iter().find(|(n, _)| *n == wanted) else {
            return Err(config(
                "private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384",
            ));
        };
        let (parsed_family, bits, key_pair) = parse(private_key_pem, rsa_padding(alg_name))?;
        if parsed_family != family {
            return Err(config(format!(
                "private_key_jwt key does not match algorithm {alg_name}"
            )));
        }
        let Some(key_pair) = key_pair.filter(|_| family != Family::Rsa || bits >= 2048) else {
            return Err(config("private_key_jwt RSA key must be at least 2048 bits"));
        };
        if key_id == Some("") {
            return Err(config("private_key_jwt key_id must not be empty"));
        }
        Ok(PrivateKeyJwt {
            alg_name,
            kid: key_id.map(str::to_owned),
            key_pair: Arc::new(key_pair),
        })
    }

    /// A new signed assertion: header `alg` (and `kid` when set); claims `iss` = `sub` = `client_id`, `aud` =
    /// `audience` (one string), a random `jti`, `iat` = now, `exp` = `iat` + 60 — no other member.
    fn sign(&self, client_id: &str, audience: &str) -> Result<String> {
        let iat = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        // 16 bytes from oauth2's CSPRNG (`rand::thread_rng`), base64url — 128 bits, ≥ the 122 of a UUIDv4.
        let jti = openidconnect::CsrfToken::new_random_len(16).into_secret();
        let mut header = serde_json::json!({ "alg": self.alg_name });
        if let Some(kid) = &self.kid {
            header["kid"] = serde_json::Value::from(kid.as_str());
        }
        let claims = serde_json::json!({
            "iss": client_id,
            "sub": client_id,
            "aud": audience,
            "jti": jti,
            "iat": iat,
            "exp": iat + LIFETIME_SECS,
        });
        let input = format!(
            "{}.{}",
            b64url(header.to_string().as_bytes()),
            b64url(claims.to_string().as_bytes())
        );
        let rng = SystemRandom::new();
        let signature = match &*self.key_pair {
            KeyPair::Rsa(pair, padding) => {
                let mut out = vec![0; pair.public().modulus_len()];
                pair.sign(*padding, &rng, input.as_bytes(), &mut out)
                    .map(|()| out)
            }
            KeyPair::Ec(pair) => pair
                .sign(&rng, input.as_bytes())
                .map(|s| s.as_ref().to_vec()),
        }
        .map_err(|_| KeycloakError::Auth {
            message: "private_key_jwt client assertion could not be signed".into(),
            oauth_error: None,
        })?;
        Ok(format!("{input}.{}", b64url(&signature)))
    }
}

impl std::fmt::Debug for PrivateKeyJwt {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PrivateKeyJwt")
            .field("method", &"private_key_jwt")
            .field("algorithm", &self.alg_name)
            .field("key_id", &self.kid)
            .finish_non_exhaustive()
    }
}

/// The signer as wired into one client: the configured key plus the `client_id` and the realm issuer (the `aud` —
/// the value the SDK's validator expects as `iss`, so the public one when `frontend_url` is set).
#[derive(Clone)]
pub(crate) struct ClientAssertion {
    signer: PrivateKeyJwt,
    client_id: String,
    audience: String,
}

impl ClientAssertion {
    /// The assertion settings for `mode`, or `None` when the mode signs none.
    pub(crate) fn for_mode(
        mode: Option<&crate::config::ClientAuthentication>,
        client_id: &str,
        issuer: String,
    ) -> Option<Self> {
        match mode {
            Some(crate::config::ClientAuthentication::PrivateKeyJwt(signer)) => Some(Self {
                signer: signer.clone(),
                client_id: client_id.to_owned(),
                audience: issuer,
            }),
            _ => None,
        }
    }

    /// A fresh `client_assertion` — never cached, never reused.
    pub(crate) fn mint(&self) -> Result<String> {
        self.signer.sign(&self.client_id, &self.audience)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture(name: &str) -> String {
        let path = format!("{}/tests/fixtures/pkjwt/{name}", env!("CARGO_MANIFEST_DIR"));
        std::fs::read_to_string(path)
            .unwrap()
            .replace("TESTING KEY", "PRIVATE KEY")
    }

    fn family(name: &str) -> (Family, usize, bool) {
        let (f, bits, pair) = parse(&fixture(name), &RSA_PKCS1_SHA256).unwrap();
        (f, bits, pair.is_some())
    }

    #[test]
    fn private_key_jwt_families_from_fixtures() {
        assert!(family("rsa2048.pem") == (Family::Rsa, 2048, true));
        assert!(family("rsa1024.pem") == (Family::Rsa, 1024, false));
        assert!(family("ec-p256.pem") == (Family::P256, 0, true));
        assert!(family("ec-p384.pem") == (Family::P384, 0, true));
        assert!(family("ec-p521.pem") == (Family::Other, 0, false));
    }

    /// Structurally valid PKCS#8 keys no allowed algorithm fits — secp256k1 (EC, unknown curve) and Ed25519 (not EC or
    /// RSA) — are `Other`, so `new` refuses them with the rule-3 message.
    #[test]
    fn private_key_jwt_unknown_key_families_are_other() {
        let secp256k1 = "-----BEGIN TESTING KEY-----\n\
            MIGEAgEAMBAGByqGSM49AgEGBSuBBAAKBG0wawIBAQQg5aDSglvTFwTNsOYjYeP1\n\
            +RkLriF7CHlZSwta8KPNpPihRANCAATJH+SFWM+PbOumGhvJMQem1XSjWk04Iu7w\n\
            AqO4ZZdzRHdcNGqaeaWViotG7PpsuXIWwBjI1ckqfesuItiXlE4h\n\
            -----END TESTING KEY-----\n";
        let ed25519 = "-----BEGIN TESTING KEY-----\n\
            MC4CAQAwBQYDK2VwBCIEIJ7j0SnuS9u6hVxp70n5rAxkUqiFhF8UGhI/g46P4+Ov\n\
            -----END TESTING KEY-----\n";
        for pem in [secp256k1, ed25519] {
            let pem = pem.replace("TESTING KEY", "PRIVATE KEY");
            let (f, _, pair) = parse(&pem, &RSA_PKCS1_SHA256).unwrap();
            assert!(f == Family::Other && pair.is_none());
            let err = PrivateKeyJwt::new(&pem, Some("ES256"), None).unwrap_err();
            assert_eq!(
                err.to_string(),
                "configuration error: private_key_jwt key does not match algorithm ES256"
            );
        }
    }

    #[test]
    fn private_key_jwt_modulus_bits_reads_only_a_pkcs1_sequence() {
        assert_eq!(modulus_bits(b""), None);
        // SEQUENCE { INTEGER 0 } — no modulus.
        assert_eq!(modulus_bits(&[0x30, 0x03, 0x02, 0x01, 0x00]), None);
        // SEQUENCE { INTEGER 0, INTEGER 0 } — a zero modulus has no bits.
        assert_eq!(
            modulus_bits(&[0x30, 0x06, 0x02, 0x01, 0x00, 0x02, 0x01, 0x00]),
            None
        );
        // SEQUENCE { INTEGER 0, INTEGER 0x0101 } — 9 bits.
        assert_eq!(
            modulus_bits(&[0x30, 0x07, 0x02, 0x01, 0x00, 0x02, 0x02, 0x01, 0x01]),
            Some(9)
        );
        // An INTEGER where the SEQUENCE belongs.
        assert_eq!(modulus_bits(&[0x02, 0x01, 0x00]), None);
    }

    #[test]
    fn private_key_jwt_b64url_matches_rfc4648_vectors() {
        for (input, want) in [
            ("", ""),
            ("f", "Zg"),
            ("fo", "Zm8"),
            ("foo", "Zm9v"),
            ("foob", "Zm9vYg"),
            ("fooba", "Zm9vYmE"),
            ("foobar", "Zm9vYmFy"),
        ] {
            assert_eq!(b64url(input.as_bytes()), want);
        }
        assert_eq!(b64url(&[0xfb, 0xff, 0xbf]), "-_-_");
    }

    #[test]
    fn private_key_jwt_assertion_for_mode_only_signs_for_private_key_jwt() {
        let tls = crate::config::ClientAuthentication::TlsClientAuth;
        assert!(ClientAssertion::for_mode(Some(&tls), "c", "i".into()).is_none());
        assert!(ClientAssertion::for_mode(None, "c", "i".into()).is_none());
    }
}
