//! `private_key_jwt` client authentication (RFC 7523 §2.2 · OIDC Core §9) — the key is parsed and checked once, when
//! [`PrivateKeyJwt::new`] runs, and every request that identifies the client signs a fresh assertion with it.
//!
//! ⚠️ The PEM is parsed here, not by `jsonwebtoken`'s `from_rsa_pem`/`from_ec_pem` — those also take PKCS#1
//! (`RSA PRIVATE KEY`) and report neither the RSA modulus size nor the EC curve. `rsa`'s `pkcs8`/`der` (already in the
//! tree through `jsonwebtoken`'s `rust_crypto`) read the label, the PKCS#8 structure, the algorithm OID and the curve
//! OID; `rsa` decodes the RSA key (modulus size), and every RSA and P-256/P-384 key is probe-signed once, so a key that
//! parses but cannot sign fails here, not at request time. ⚠️ **ES512 is refused** — `jsonwebtoken` 11 has no ES512
//! signer and no P-521 implementation is in the dependency tree.
use crate::error::{KeycloakError, Result};
use jsonwebtoken::{Algorithm, EncodingKey, Header, encode};
use rsa::pkcs8::der::SecretDocument;
use rsa::pkcs8::{DecodePrivateKey, ObjectIdentifier, PrivateKeyInfo};
use rsa::traits::PublicKeyParts;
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

const RSA_ENCRYPTION: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.113549.1.1.1");
const EC_PUBLIC_KEY: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.10045.2.1");
const P256: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.2.840.10045.3.1.7");
const P384: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.3.132.0.34");
const P521: ObjectIdentifier = ObjectIdentifier::new_unwrap("1.3.132.0.35");

/// The key family an algorithm needs — and what a parsed PKCS#8 key is.
#[derive(Clone, Copy, PartialEq)]
enum Family {
    Rsa,
    P256,
    P384,
    P521,
    Other,
}

/// The cross-language allowlist, in its message order: name, key family, `jsonwebtoken` algorithm (`None` = allowed by
/// the contract but not signable here — ES512).
const ALLOWED: [(&str, Family, Option<Algorithm>); 9] = [
    ("RS256", Family::Rsa, Some(Algorithm::RS256)),
    ("RS384", Family::Rsa, Some(Algorithm::RS384)),
    ("RS512", Family::Rsa, Some(Algorithm::RS512)),
    ("PS256", Family::Rsa, Some(Algorithm::PS256)),
    ("PS384", Family::Rsa, Some(Algorithm::PS384)),
    ("PS512", Family::Rsa, Some(Algorithm::PS512)),
    ("ES256", Family::P256, Some(Algorithm::ES256)),
    ("ES384", Family::P384, Some(Algorithm::ES384)),
    ("ES512", Family::P521, None),
];

/// A parsed key: its family, the RSA modulus size (0 otherwise) and the `jsonwebtoken` key (`None` when this SDK
/// cannot sign with that family).
struct Parsed {
    family: Family,
    bits: usize,
    encoding_key: Option<EncodingKey>,
}

fn config(message: impl Into<String>) -> KeycloakError {
    KeycloakError::Config(message.into())
}

/// Signs `()` once — a key that parsed but cannot sign is refused now, with the PKCS#8 message.
fn probe(alg: Algorithm, encoding_key: EncodingKey) -> Result<EncodingKey> {
    encode(&Header::new(alg), &(), &encoding_key).map_err(|_| config(NOT_PKCS8))?;
    Ok(encoding_key)
}

/// Rule 2 — an unencrypted PKCS#8 `PRIVATE KEY` PEM whose key decodes (and, for the families this SDK can sign,
/// signs). Never quotes the input.
fn parse(pem: &str) -> Result<Parsed> {
    let (label, doc) = SecretDocument::from_pem(pem).map_err(|_| config(NOT_PKCS8))?;
    if label != "PRIVATE KEY" {
        return Err(config(NOT_PKCS8));
    }
    let der = doc.as_bytes();
    let info = PrivateKeyInfo::try_from(der).map_err(|_| config(NOT_PKCS8))?;
    let parsed = |family, bits, encoding_key| Parsed {
        family,
        bits,
        encoding_key,
    };
    if info.algorithm.oid == RSA_ENCRYPTION {
        let decoded = rsa::RsaPrivateKey::from_pkcs8_der(der).map_err(|_| config(NOT_PKCS8))?;
        // jsonwebtoken's RSA signer reads PKCS#1 — the PKCS#8 `privateKey` octets.
        let signer = probe(
            Algorithm::RS256,
            EncodingKey::from_rsa_der(info.private_key),
        )?;
        return Ok(parsed(Family::Rsa, decoded.n().bits(), Some(signer)));
    }
    if info.algorithm.oid != EC_PUBLIC_KEY {
        return Ok(parsed(Family::Other, 0, None));
    }
    let (family, alg) = match info.algorithm.parameters_oid().ok() {
        Some(curve) if curve == P256 => (Family::P256, Algorithm::ES256),
        Some(curve) if curve == P384 => (Family::P384, Algorithm::ES384),
        Some(curve) if curve == P521 => return Ok(parsed(Family::P521, 0, None)),
        _ => return Ok(parsed(Family::Other, 0, None)),
    };
    // jsonwebtoken's ECDSA signer reads the whole PKCS#8 document.
    let signer = probe(alg, EncodingKey::from_ec_der(der))?;
    Ok(parsed(family, 0, Some(signer)))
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
    algorithm: Algorithm,
    kid: Option<String>,
    encoding_key: Arc<EncodingKey>,
}

impl PrivateKeyJwt {
    /// Parses and checks the signing key. `algorithm` `None` is `RS256`; `key_id` `None` sends no `kid` header.
    ///
    /// Refused, in this order, with `Config`, never quoting the input:
    /// 1. an algorithm other than RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384, ES512 (exact) —
    ///    `private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384, ES512`;
    /// 2. a PEM that is not an unencrypted PKCS#8 private key (`-----BEGIN PRIVATE KEY-----`) —
    ///    `private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)`;
    /// 3. a key that does not fit the algorithm (RS*/PS* need RSA, ES256 P-256, ES384 P-384, ES512 P-521) —
    ///    `private_key_jwt key does not match algorithm <ALG>`;
    /// 4. an RSA modulus under 2048 bits — `private_key_jwt RSA key must be at least 2048 bits`;
    /// 5. `key_id` `Some("")` — `private_key_jwt key_id must not be empty`;
    /// 6. ES512, which this SDK cannot sign (no P-521 signer) —
    ///    `private_key_jwt algorithm ES512 is not supported by the Rust SDK`.
    pub fn new(
        private_key_pem: &str,
        algorithm: Option<&str>,
        key_id: Option<&str>,
    ) -> Result<PrivateKeyJwt> {
        let wanted = algorithm.unwrap_or("RS256");
        let Some(&(alg_name, family, signable)) = ALLOWED.iter().find(|(n, ..)| *n == wanted)
        else {
            return Err(config(
                "private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384, ES512",
            ));
        };
        let parsed = parse(private_key_pem)?;
        if parsed.family != family {
            return Err(config(format!(
                "private_key_jwt key does not match algorithm {alg_name}"
            )));
        }
        if family == Family::Rsa && parsed.bits < 2048 {
            return Err(config("private_key_jwt RSA key must be at least 2048 bits"));
        }
        if key_id == Some("") {
            return Err(config("private_key_jwt key_id must not be empty"));
        }
        let (Some(algorithm), Some(encoding_key)) = (signable, parsed.encoding_key) else {
            return Err(config(format!(
                "private_key_jwt algorithm {alg_name} is not supported by the Rust SDK"
            )));
        };
        Ok(PrivateKeyJwt {
            alg_name,
            algorithm,
            kid: key_id.map(str::to_owned),
            encoding_key: Arc::new(encoding_key),
        })
    }

    /// A new signed assertion: header `alg` (and `kid` when set); claims `iss` = `sub` = `client_id`, `aud` =
    /// `audience` (one string), a random `jti`, `iat` = now, `exp` = `iat` + 60.
    fn sign(&self, client_id: &str, audience: &str) -> Result<String> {
        let iat = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        // 16 bytes from oauth2's CSPRNG (`rand::thread_rng`), base64url — 128 bits, ≥ the 122 of a UUIDv4.
        let jti = openidconnect::CsrfToken::new_random_len(16).into_secret();
        let claims = serde_json::json!({
            "iss": client_id,
            "sub": client_id,
            "aud": audience,
            "jti": jti,
            "iat": iat,
            "exp": iat + LIFETIME_SECS,
        });
        let mut header = Header::new(self.algorithm);
        header.kid = self.kid.clone();
        encode(&header, &claims, &self.encoding_key).map_err(|_| KeycloakError::Auth {
            message: "private_key_jwt client assertion could not be signed".into(),
            oauth_error: None,
        })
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

    #[test]
    fn private_key_jwt_families_from_fixtures() {
        let rsa = parse(&fixture("rsa2048.pem")).unwrap();
        assert!(rsa.family == Family::Rsa && rsa.bits == 2048);
        assert_eq!(parse(&fixture("rsa1024.pem")).unwrap().bits, 1024);
        assert!(parse(&fixture("ec-p256.pem")).unwrap().family == Family::P256);
        assert!(parse(&fixture("ec-p384.pem")).unwrap().family == Family::P384);
        let p521 = parse(&fixture("ec-p521.pem")).unwrap();
        assert!(p521.family == Family::P521 && p521.encoding_key.is_none());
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
            let parsed = parse(&pem).unwrap();
            assert!(parsed.family == Family::Other && parsed.encoding_key.is_none());
            let err = PrivateKeyJwt::new(&pem, Some("ES256"), None).unwrap_err();
            assert_eq!(
                err.to_string(),
                "configuration error: private_key_jwt key does not match algorithm ES256"
            );
        }
    }

    #[test]
    fn private_key_jwt_assertion_for_mode_only_signs_for_private_key_jwt() {
        let tls = crate::config::ClientAuthentication::TlsClientAuth;
        assert!(ClientAssertion::for_mode(Some(&tls), "c", "i".into()).is_none());
        assert!(ClientAssertion::for_mode(None, "c", "i".into()).is_none());
    }
}
