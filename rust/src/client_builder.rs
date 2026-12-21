//! [`KeycloakClientBuilder`] and the parsed TLS settings it carries into the clients of [`crate::client`].
//!
//! Kept apart from `client.rs` on purpose: `client.rs` is a network-boundary file that the unit coverage gate omits and
//! only the integration run measures, so the TLS parsing and the builder's setters live here, where the unit gate
//! (`tests/mtls.rs`) measures them.

use crate::client::KeycloakClient;
use crate::config::{ClientAuthentication, KeycloakConfig};
use crate::error::{KeycloakError, Result};
use keycloak::prelude::reqwest;

/// 소비자가 준 TLS 설정 — 파싱이 끝난 신뢰 앵커와 클라이언트 신원. 비어 있으면(기본) 오늘의 동작이다.
#[derive(Clone, Default)]
pub(crate) struct TlsParts {
    /// `Some` 이면 내장 루트(webpki)를 **대체**한다 — `add_root_certificate` 만으로는 내장 루트에 덧붙는다.
    roots: Option<Vec<reqwest::Certificate>>,
    identity: Option<reqwest::Identity>,
}

impl TlsParts {
    /// PEM 을 파싱하고, 각 필드를 따로 reqwest 클라이언트에 실어 지어 본다 — 깨진 DER · 키와 맞지 않는 인증서는 파싱이
    /// 아니라 클라이언트를 지을 때 드러나므로, 그 오류가 어느 필드의 것인지 여기서 정한다. 사유는 고정 문구다 — 입력을
    /// 되풀이하지 않는다.
    pub(crate) fn parse(roots_pem: Option<&[u8]>, identity_pem: Option<&[u8]>) -> Result<Self> {
        let mut tls = Self::default();
        if let Some(pem) = roots_pem {
            let field = |reason: &str| {
                KeycloakError::Config(format!("tls_root_certificates_pem: {reason}"))
            };
            let certs = reqwest::Certificate::from_pem_bundle(pem)
                .map_err(|_| field("not a PEM certificate bundle"))?;
            if certs.is_empty() {
                return Err(field("no certificate found"));
            }
            let probe = Self {
                roots: Some(certs),
                identity: None,
            };
            probe
                .apply(reqwest::Client::builder())
                .build()
                .map_err(|_| field("invalid certificate"))?;
            tls.roots = probe.roots;
        }
        if let Some(pem) = identity_pem {
            let field = |reason: &str| KeycloakError::Config(format!("tls_identity_pem: {reason}"));
            let identity = reqwest::Identity::from_pem(pem)
                .map_err(|_| field("needs one PEM certificate chain and one private key"))?;
            let probe = Self {
                roots: None,
                identity: Some(identity),
            };
            probe
                .apply(reqwest::Client::builder())
                .build()
                .map_err(|_| field("certificate and private key are not a usable pair"))?;
            tls.identity = probe.identity;
        }
        Ok(tls)
    }

    pub(crate) fn apply(&self, mut builder: reqwest::ClientBuilder) -> reqwest::ClientBuilder {
        if let Some(roots) = &self.roots {
            builder = builder.tls_built_in_root_certs(false);
            for cert in roots {
                builder = builder.add_root_certificate(cert.clone());
            }
        }
        if let Some(identity) = &self.identity {
            builder = builder.identity(identity.clone());
        }
        builder
    }
}

/// Builds a [`KeycloakClient`] with the settings [`KeycloakConfig`] cannot carry (that struct is exhaustive, so it
/// cannot grow a field before 2.0): the public `frontend_url`, the TLS trust anchors and client identity (mTLS), and the
/// client authentication method.
/// Start it with [`KeycloakClient::builder`]; each setting left alone keeps the behaviour of [`KeycloakClient::new`].
///
/// The TLS settings reach every request the SDK sends — token grants, introspection, logout, the JWKS fetch, and the
/// admin lane (its client-credentials grant and its requests). Certificate and hostname verification stay on; there
/// is no setting that turns them off. `Debug` never prints the PEM.
#[must_use = "a builder does nothing until `build` is called"]
pub struct KeycloakClientBuilder {
    config: KeycloakConfig,
    frontend_url: String,
    tls_root_certificates_pem: Option<Vec<u8>>,
    tls_identity_pem: Option<Vec<u8>>,
    client_authentication: Option<ClientAuthentication>,
}

impl std::fmt::Debug for KeycloakClientBuilder {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let set = |v: &Option<Vec<u8>>| v.as_ref().map(|_| "***");
        f.debug_struct("KeycloakClientBuilder")
            .field("config", &self.config)
            .field("frontend_url", &self.frontend_url)
            .field(
                "tls_root_certificates_pem",
                &set(&self.tls_root_certificates_pem),
            )
            .field("tls_identity_pem", &set(&self.tls_identity_pem))
            .field("client_authentication", &self.client_authentication)
            .finish()
    }
}

impl KeycloakClientBuilder {
    /// The public URL browsers use and that Keycloak writes in the token `iss` — see
    /// [`KeycloakClient::with_frontend_url`]. Exactly `""` (the default) means unset.
    pub fn frontend_url(mut self, frontend_url: &str) -> Self {
        self.frontend_url = frontend_url.to_owned();
        self
    }

    /// Trust anchors as a PEM bundle of one or more CA certificates. They **replace** the built-in roots: only these
    /// CAs are trusted for the Keycloak server. Unset keeps the built-in roots. `build` refuses a bundle with no
    /// certificate or an unusable one with `Config("tls_root_certificates_pem: <reason>")`, never quoting the input.
    pub fn tls_root_certificates_pem(mut self, pem: impl Into<Vec<u8>>) -> Self {
        self.tls_root_certificates_pem = Some(pem.into());
        self
    }

    /// Client identity for mTLS: the certificate chain (leaf first) and its private key (PKCS#8, PKCS#1 or SEC1) as PEM
    /// in one buffer. Unset sends no client certificate. `build` refuses a buffer without exactly a key and a
    /// certificate, or whose key does not fit the certificate, with `Config("tls_identity_pem: <reason>")`, never
    /// quoting the input.
    pub fn tls_identity_pem(mut self, pem: impl Into<Vec<u8>>) -> Self {
        self.tls_identity_pem = Some(pem.into());
        self
    }

    /// How the client authenticates — [`ClientAuthentication::TlsClientAuth`] for a confidential client that
    /// authenticates by its TLS certificate (RFC 8705 §2). Unset keeps today's behaviour: Basic with `client_secret`
    /// when one is configured (logout sends it in the form), else `client_id` in the form only. Under `TlsClientAuth`
    /// every token grant, introspection, logout and the admin lane's own grant send `client_id` in the form with no
    /// `Authorization` header and no `client_secret`; the certificate may come from [`Self::tls_identity_pem`] or from a
    /// mesh or proxy. Under [`ClientAuthentication::PrivateKeyJwt`] those same requests also carry
    /// `client_assertion_type` and a freshly signed `client_assertion` (RFC 7523 §2.2) whose `aud` is the realm issuer
    /// — the public one when [`Self::frontend_url`] is set. `build` refuses either mode together with a `client_secret`
    /// (an empty one too) with `Config("client_secret must not be set when client authentication is <method>")`.
    pub fn client_authentication(mut self, method: ClientAuthentication) -> Self {
        self.client_authentication = Some(method);
        self
    }

    /// Validates the settings and assembles the client — the same checks and wiring as [`KeycloakClient::new`].
    pub fn build(self) -> Result<KeycloakClient> {
        // 시크릿 없는 모양(client_id 를 폼에만)은 client_secret 이 None 인 것만으로 이미 모든 자리에서 나온다(auth.rs ·
        // token_provider.rs) — 모드는 시크릿과의 충돌을 거르고, private_key_jwt 만 어서션 서명기를 내려보낸다(assemble).
        crate::config::check_client_authentication(
            &self.config,
            self.client_authentication.as_ref(),
        )?;
        let tls = TlsParts::parse(
            self.tls_root_certificates_pem.as_deref(),
            self.tls_identity_pem.as_deref(),
        )?;
        KeycloakClient::assemble(
            self.config,
            &self.frontend_url,
            &tls,
            self.client_authentication.as_ref(),
        )
    }
}

impl KeycloakClientBuilder {
    // KeycloakClient::builder 가 부른다 — 필드가 이 모듈 밖에서 보이지 않게.
    pub(crate) fn new(config: KeycloakConfig) -> Self {
        Self {
            config,
            frontend_url: String::new(),
            tls_root_certificates_pem: None,
            tls_identity_pem: None,
            client_authentication: None,
        }
    }
}
