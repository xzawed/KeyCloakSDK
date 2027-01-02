//! TLS trust anchors + client identity (mTLS) — `KeycloakClient::builder(..).tls_root_certificates_pem(..)
//! .tls_identity_pem(..)` reach every request the SDK sends: the token grant, the JWKS fetch behind `validate`, and the
//! admin lane (its client-credentials grant on the shared client, its request on its own client). The low-level
//! `with_http_builder` constructors keep the TLS settings of the builder they are given.
//!
//! The server is a rustls front that REQUIRES a client certificate issued by the test CA
//! (`tests/fixtures/tls`, `scripts/test/gen-test-tls.sh`) and forwards each accepted connection to a wiremock server.
//! A refused handshake never reaches wiremock; the front records why it refused.

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use jsonwebtoken::{Algorithm, EncodingKey, Header, encode};
use keycloak_sdk::jwks::JwksStore;
use keycloak_sdk::{
    AdminClient, AuthClient, ClientCredentialsTokenProvider, JwtValidator, KeycloakClient,
    KeycloakConfig, KeycloakError, OidcEndpoints, TokenProvider, reqwest,
};
use rsa::pkcs1::{EncodeRsaPrivateKey, LineEnding};
use rsa::traits::PublicKeyParts;
use rsa::{RsaPrivateKey, RsaPublicKey};
use serde_json::json;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::net::{TcpListener, TcpStream};
use tokio_rustls::TlsAcceptor;
use tokio_rustls::rustls;
use tokio_rustls::rustls::pki_types::pem::PemObject;
use tokio_rustls::rustls::pki_types::{CertificateDer, PrivateKeyDer};
use wiremock::matchers::{method, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

/// One fixture; the committed keys carry the marker "TESTING KEY" so secret scanners skip them.
fn pem(name: &str) -> Vec<u8> {
    let p = format!("{}/tests/fixtures/tls/{name}", env!("CARGO_MANIFEST_DIR"));
    let text = std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{p}: {e}"));
    text.replace("TESTING KEY", "PRIVATE KEY").into_bytes()
}

/// Client certificate and PKCS#8 key in one buffer — the shape `tls_identity_pem` takes.
fn client_identity() -> Vec<u8> {
    [pem("client.pem"), pem("client-key.pem")].concat()
}

fn server_config() -> rustls::ServerConfig {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let mut roots = rustls::RootCertStore::empty();
    for c in CertificateDer::pem_slice_iter(&pem("ca.pem")) {
        roots.add(c.unwrap()).unwrap();
    }
    let verifier = rustls::server::WebPkiClientVerifier::builder_with_provider(
        Arc::new(roots),
        provider.clone(),
    )
    .build()
    .unwrap();
    let certs: Vec<CertificateDer<'static>> = CertificateDer::pem_slice_iter(&pem("server.pem"))
        .collect::<Result<_, _>>()
        .unwrap();
    let key = PrivateKeyDer::from_pem_slice(&pem("server-key.pem")).unwrap();
    rustls::ServerConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_client_cert_verifier(verifier)
        .with_single_cert(certs, key)
        .unwrap()
}

struct Front {
    addr: SocketAddr,
    refusals: Arc<Mutex<Vec<String>>>,
}

impl Front {
    async fn start(backend: SocketAddr) -> Self {
        let acceptor = TlsAcceptor::from(Arc::new(server_config()));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let refusals: Arc<Mutex<Vec<String>>> = Arc::default();
        let seen = Arc::clone(&refusals);
        tokio::spawn(async move {
            while let Ok((tcp, _)) = listener.accept().await {
                let (acceptor, seen) = (acceptor.clone(), Arc::clone(&seen));
                tokio::spawn(async move {
                    match acceptor.accept(tcp).await {
                        Ok(mut tls) => {
                            if let Ok(mut up) = TcpStream::connect(backend).await {
                                let _ = tokio::io::copy_bidirectional(&mut tls, &mut up).await;
                            }
                        }
                        Err(e) => seen.lock().unwrap().push(e.to_string()),
                    }
                });
            }
        });
        Self { addr, refusals }
    }

    /// Waits for a refusal containing `want` (the front records it from its own task, after the client returned).
    async fn refusals_once(&self, want: &str) -> Vec<String> {
        for _ in 0..500 {
            let got = self.refusals.lock().unwrap().clone();
            if got.iter().any(|r| r.contains(want)) {
                return got;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        self.refusals.lock().unwrap().clone()
    }
}

struct Stub {
    backend: MockServer,
    front: Front,
    signer: EncodingKey,
}

impl Stub {
    async fn start() -> Self {
        let sk = RsaPrivateKey::new(&mut rand::thread_rng(), 2048).unwrap();
        let pk = RsaPublicKey::from(&sk);
        let jwk = json!({"kty":"RSA","kid":"k","use":"sig","alg":"RS256",
            "n": URL_SAFE_NO_PAD.encode(pk.n().to_bytes_be()),
            "e": URL_SAFE_NO_PAD.encode(pk.e().to_bytes_be())});
        let signer =
            EncodingKey::from_rsa_pem(sk.to_pkcs1_pem(LineEnding::LF).unwrap().as_bytes()).unwrap();
        let backend = MockServer::start().await;
        let oidc = "/realms/test/protocol/openid-connect";
        Mock::given(method("POST"))
            .and(path(format!("{oidc}/token")))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": 300
            })))
            .mount(&backend)
            .await;
        Mock::given(method("GET"))
            .and(path(format!("{oidc}/certs")))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"keys":[jwk]})))
            .mount(&backend)
            .await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/test"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"realm":"test"})))
            .mount(&backend)
            .await;
        let front = Front::start(*backend.address()).await;
        Self {
            backend,
            front,
            signer,
        }
    }

    fn config(&self) -> KeycloakConfig {
        KeycloakConfig::new(
            format!("https://127.0.0.1:{}", self.front.addr.port()),
            "test",
            "app",
        )
        .unwrap()
        .with_client_secret("s")
    }

    fn token(&self) -> String {
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs();
        let mut h = Header::new(Algorithm::RS256);
        h.kid = Some("k".into());
        let iss = format!("https://127.0.0.1:{}/realms/test", self.front.addr.port());
        let claims =
            json!({"sub":"u","iss":iss,"aud":"app","exp":now+300,"iat":now,"typ":"Bearer"});
        encode(&h, &claims, &self.signer).unwrap()
    }

    async fn paths(&self) -> Vec<String> {
        self.backend
            .received_requests()
            .await
            .unwrap()
            .iter()
            .map(|r| r.url.path().to_string())
            .collect()
    }

    /// One request per lane: client-credentials grant, `validate` (its JWKS fetch), admin `get_realm` (its grant on
    /// the shared client, then the request on the admin client).
    async fn lanes(
        &self,
        client: &KeycloakClient,
    ) -> Vec<(&'static str, keycloak_sdk::error::Result<()>)> {
        vec![
            (
                "token",
                client.auth().client_credentials_token().await.map(drop),
            ),
            (
                "jwks",
                client.auth().validate(&self.token()).await.map(drop),
            ),
            ("admin", client.admin().get_realm().await.map(drop)),
        ]
    }
}

/// (1) CA + identity — every lane succeeds and the backend saw each request.
#[tokio::test]
async fn mtls_trust_and_identity_reach_every_lane() {
    let s = Stub::start().await;
    let client = KeycloakClient::builder(s.config())
        .tls_root_certificates_pem(pem("ca.pem"))
        .tls_identity_pem(client_identity())
        .build()
        .unwrap();
    for (lane, r) in s.lanes(&client).await {
        assert!(
            r.is_ok(),
            "{lane} over mTLS: {r:?} — refusals {:?}",
            s.front.refusals
        );
    }
    let oidc = "/realms/test/protocol/openid-connect";
    assert_eq!(
        s.paths().await,
        [
            format!("{oidc}/token"),
            format!("{oidc}/certs"),
            format!("{oidc}/token"),
            "/admin/realms/test".to_string()
        ]
    );
}

/// (2) Unset — today's behaviour (built-in roots): the test CA is not trusted, every lane fails before any request.
/// A control, not new behaviour.
#[tokio::test]
async fn mtls_unset_keeps_default_trust() {
    let s = Stub::start().await;
    let client = KeycloakClient::new(s.config()).unwrap();
    for (lane, r) in s.lanes(&client).await {
        assert!(
            matches!(r, Err(KeycloakError::Transport(_))),
            "{lane} must fail on an untrusted server certificate: {r:?}"
        );
    }
    assert!(s.paths().await.is_empty());
    // The client refused the server (it sent an alert); the front never got to ask for a certificate.
    let refusals = s.front.refusals_once("received fatal alert").await;
    assert!(
        refusals.iter().any(|r| r.contains("received fatal alert"))
            && !refusals
                .iter()
                .any(|r| r.contains("peer sent no certificates")),
        "{refusals:?}"
    );
}

/// Keeps the admin lane to one request: its own, not a grant.
struct FixedToken;

#[async_trait::async_trait]
impl TokenProvider for FixedToken {
    async fn access_token(&self) -> Result<String, KeycloakError> {
        Ok("AT".to_string())
    }
}

/// (2b) The low-level constructors: a builder with the CA and the identity reaches the server in every lane. Without the CA
/// every lane is refused, and the identity is still there, so only the check of the server's certificate can refuse it.
#[tokio::test]
async fn mtls_http_builder_keeps_its_tls_settings() {
    let s = Stub::start().await;
    for trusted in [false, true] {
        let http = || {
            let b = reqwest::Client::builder()
                .timeout(Duration::from_secs(30))
                .identity(reqwest::Identity::from_pem(&client_identity()).unwrap());
            if trusted {
                b.add_root_certificate(reqwest::Certificate::from_pem(&pem("ca.pem")).unwrap())
            } else {
                b
            }
        };
        let cfg = s.config();
        let endpoints = OidcEndpoints::new(&cfg);
        let jwks = JwksStore::with_http_builder(endpoints.jwks(), http(), 30).unwrap();
        let validator = JwtValidator::new(&cfg, &endpoints, jwks).unwrap();
        let auth =
            AuthClient::with_http_builder(cfg.clone(), endpoints, http(), validator).unwrap();
        let provider =
            ClientCredentialsTokenProvider::with_http_builder(cfg.clone(), http()).unwrap();
        let admin = AdminClient::with_http_builder(&cfg, http(), Arc::new(FixedToken)).unwrap();
        let lanes = [
            ("auth", auth.client_credentials_token().await.map(drop)),
            ("jwks", auth.validate(&s.token()).await.map(drop)),
            ("provider", provider.access_token().await.map(drop)),
            ("admin", admin.get_realm().await.map(drop)),
        ];
        for (lane, r) in lanes {
            assert!(
                if trusted {
                    r.is_ok()
                } else {
                    matches!(r, Err(KeycloakError::Transport(_)))
                },
                "{lane}, CA on the builder: {trusted} — {r:?}"
            );
        }
        assert_eq!(s.paths().await.len(), if trusted { 4 } else { 0 });
    }
}

/// (3) CA without identity — the server is trusted, but it refuses the handshake for want of a client certificate.
#[tokio::test]
async fn mtls_trust_without_identity_fails_at_handshake() {
    let s = Stub::start().await;
    let client = KeycloakClient::builder(s.config())
        .tls_root_certificates_pem(pem("ca.pem"))
        .build()
        .unwrap();
    for (lane, r) in s.lanes(&client).await {
        assert!(
            matches!(r, Err(KeycloakError::Transport(_))),
            "{lane} must fail without a client certificate: {r:?}"
        );
    }
    assert!(s.paths().await.is_empty());
    let refusals = s.front.refusals_once("peer sent no certificates").await;
    assert!(
        refusals
            .iter()
            .any(|r| r.contains("peer sent no certificates")),
        "{refusals:?}"
    );
}

/// Unusable PEM is refused at `build` with a `Config` error naming the field and never quoting the input.
#[test]
fn mtls_config_errors_name_the_field() {
    let cfg = || KeycloakConfig::new("https://kc.example", "test", "app").unwrap();
    // A PEM certificate block whose base64 decodes to bytes that are not DER ("SECRET_INPUT").
    let not_der =
        b"-----BEGIN CERTIFICATE-----\nU0VDUkVUX0lOUFVU\n-----END CERTIFICATE-----\n".to_vec();
    let not_base64 =
        b"-----BEGIN CERTIFICATE-----\n!!SECRET!!\n-----END CERTIFICATE-----\n".to_vec();
    let roots = |b: Vec<u8>| {
        KeycloakClient::builder(cfg())
            .tls_root_certificates_pem(b)
            .build()
    };
    let identity = |b: Vec<u8>| KeycloakClient::builder(cfg()).tls_identity_pem(b).build();
    const R: &str = "tls_root_certificates_pem";
    const I: &str = "tls_identity_pem";
    let unusable = "needs one PEM certificate chain and one private key";
    let mismatch = "certificate and private key are not a usable pair";
    for (want, r) in [
        (format!("{R}: no certificate found"), roots(Vec::new())),
        (
            format!("{R}: no certificate found"),
            roots(b"not pem".to_vec()),
        ),
        (
            format!("{R}: no certificate found"),
            roots(pem("client-key.pem")),
        ),
        (
            format!("{R}: not a PEM certificate bundle"),
            roots(not_base64),
        ),
        (format!("{R}: invalid certificate"), roots(not_der.clone())),
        (format!("{I}: {unusable}"), identity(Vec::new())),
        (format!("{I}: {unusable}"), identity(pem("client.pem"))),
        (format!("{I}: {unusable}"), identity(pem("client-key.pem"))),
        (
            format!("{I}: {mismatch}"),
            identity([pem("client.pem"), pem("server-key.pem")].concat()),
        ),
        (
            format!("{I}: {mismatch}"),
            identity([not_der.clone(), pem("client-key.pem")].concat()),
        ),
    ] {
        match r {
            Err(KeycloakError::Config(msg)) => assert_eq!(msg, want),
            other => panic!("{want}: want Config, got {:?}", other.map(|_| ())),
        }
    }
}

/// Debug never prints the PEM — the identity holds the private key.
#[test]
fn mtls_builder_debug_masks_pem() {
    let cfg = KeycloakConfig::new("https://kc.example", "test", "app")
        .unwrap()
        .with_client_secret("s3cr3t");
    let b = KeycloakClient::builder(cfg)
        .tls_root_certificates_pem(pem("ca.pem"))
        .tls_identity_pem(client_identity());
    let s = format!("{b:?}");
    assert!(
        !s.contains("BEGIN") && !s.contains("s3cr3t") && s.contains("***"),
        "{s}"
    );
}
