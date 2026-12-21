//! Unified entry point — injects one shared reqwest client (SSRF, timeouts, TLS) into auth, jwks and the token
//! provider, and gives admin its own client with the same settings and decompression off.
use crate::admin::AdminClient;
use crate::auth::AuthClient;
use crate::config::KeycloakConfig;
use crate::error::{KeycloakError, Result};
use crate::jwks::JwksStore;
use crate::jwt::JwtValidator;
use crate::oidc::OidcEndpoints;
use crate::token_provider::{ClientCredentialsTokenProvider, TokenProvider};
use keycloak::prelude::reqwest;
use std::sync::Arc;

pub struct KeycloakClient {
    auth: Arc<AuthClient>,
    admin: AdminClient,
}

/// SDK 가 짓는 reqwest 의 응답 압축 — 어느 레인의 클라이언트인가.
#[derive(Clone, Copy)]
enum Decompress {
    /// 공유 클라이언트 — auth · JWKS · 토큰 공급자(admin 의 부여 포함). 소비자 빌드가 압축 기능을 켜면 푼다 — 그 레인의
    /// 상한은 푼 바이트를 센다(`tests/gzip_consumer/tests/decoded_cap.rs`).
    AsBuilt,
    /// admin 레인(파사드 · `raw()`) — 기능이 통합돼도 **풀지 않는다**. admin 2xx 본문에는 상한이 없어(목록은 정당하게 크다)
    /// 켜진 gzip 이 65 KB 를 64 MiB 로 풀어 그대로 해석했다. `no_*` 는 기능이 없어도 있는 메서드다(reqwest 0.12 — 기능이
    /// 꺼져 있으면 아무것도 하지 않는다). 기본 머리 `Accept-Encoding: identity` 는 `raw()` 의 crate 요청에도 실린다(파사드는
    /// 요청마다 싣는다 — `AdminClient::send`). 그래도 온 gzip 2xx 는 날 바이트로 파사드의 엄격한 JSON 읽기에 닿아 `not json`
    /// 오류다(`tests/gzip_consumer/tests/admin_gzip_success_body.rs`).
    Never,
}

/// 소비자가 준 TLS 설정 — 파싱이 끝난 신뢰 앵커와 클라이언트 신원. 비어 있으면(기본) 오늘의 동작이다.
#[derive(Clone, Default)]
struct TlsParts {
    /// `Some` 이면 내장 루트(webpki)를 **대체**한다 — `add_root_certificate` 만으로는 내장 루트에 덧붙는다.
    roots: Option<Vec<reqwest::Certificate>>,
    identity: Option<reqwest::Identity>,
}

impl TlsParts {
    /// PEM 을 파싱하고, 각 필드를 따로 reqwest 클라이언트에 실어 지어 본다 — 깨진 DER · 키와 맞지 않는 인증서는 파싱이
    /// 아니라 클라이언트를 지을 때 드러나므로, 그 오류가 어느 필드의 것인지 여기서 정한다. 사유는 고정 문구다 — 입력을
    /// 되풀이하지 않는다.
    fn parse(roots_pem: Option<&[u8]>, identity_pem: Option<&[u8]>) -> Result<Self> {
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

    fn apply(&self, mut builder: reqwest::ClientBuilder) -> reqwest::ClientBuilder {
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

fn build_http(
    config: &KeycloakConfig,
    decompress: Decompress,
    tls: &TlsParts,
) -> Result<reqwest::Client> {
    // SSRF 하드닝(redirect none) + 타임아웃 + rustls(TLS on) + 소비자의 신뢰 앵커 · 클라이언트 신원(있으면).
    let builder = tls.apply(
        reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(config.connect_timeout)
            .timeout(config.read_timeout),
    );
    let builder = match decompress {
        Decompress::AsBuilt => builder,
        Decompress::Never => builder
            .no_gzip()
            .no_brotli()
            .no_deflate()
            .no_zstd()
            .default_headers(reqwest::header::HeaderMap::from_iter([(
                reqwest::header::ACCEPT_ENCODING,
                reqwest::header::HeaderValue::from_static("identity"),
            )])),
    };
    builder
        .build()
        .map_err(|e| KeycloakError::Config(format!("http client: {e}")))
}

/// Builds a [`KeycloakClient`] with the settings [`KeycloakConfig`] cannot carry (that struct is exhaustive, so it
/// cannot grow a field before 2.0): the public `frontend_url` and the TLS trust anchors and client identity (mTLS).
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

    /// Validates the settings and assembles the client — the same checks and wiring as [`KeycloakClient::new`].
    pub fn build(self) -> Result<KeycloakClient> {
        let tls = TlsParts::parse(
            self.tls_root_certificates_pem.as_deref(),
            self.tls_identity_pem.as_deref(),
        )?;
        KeycloakClient::assemble(self.config, &self.frontend_url, &tls)
    }
}

impl KeycloakClient {
    pub fn new(config: KeycloakConfig) -> Result<Self> {
        Self::builder(config).build()
    }

    /// Starts a [`KeycloakClientBuilder`] — for a public `frontend_url` or TLS trust anchors / client identity.
    pub fn builder(config: KeycloakConfig) -> KeycloakClientBuilder {
        KeycloakClientBuilder {
            config,
            frontend_url: String::new(),
            tls_root_certificates_pem: None,
            tls_identity_pem: None,
        }
    }

    /// Like [`Self::new`], with a separate public URL. `frontend_url` is the public URL browsers use and that Keycloak
    /// writes in the token `iss` (its hostname, or the realm's Frontend URL) when it differs from `server_url`, which
    /// the SDK itself calls. When set, the expected issuer (for access tokens and id_tokens), the authorization URL and
    /// the default `redirect_uri` (the issuer, when `redirect_uri` is unset) come from it, while token,
    /// introspection, logout, JWKS and admin requests still go to `server_url`. Exactly `""` means unset — the same
    /// client as [`Self::new`]. It is validated and canonicalised like `server_url` — else
    /// `Config("frontend_url must be an absolute http(s) URL: <reason>")`, a message that never carries the input.
    /// Low-level wiring passes [`OidcEndpoints::with_frontend_url`] to `AuthClient::new` / `JwtValidator::new`.
    /// Equivalent to `KeycloakClient::builder(config).frontend_url(frontend_url).build()`.
    pub fn with_frontend_url(config: KeycloakConfig, frontend_url: &str) -> Result<Self> {
        // KeycloakConfig 필드가 아니라 인자다 — 그 구조체는 망라형이라 필드 추가가 semver MAJOR 다(2.0 `#[non_exhaustive]`).
        Self::builder(config).frontend_url(frontend_url).build()
    }

    fn assemble(mut config: KeycloakConfig, frontend_url: &str, tls: &TlsParts) -> Result<Self> {
        // server_url 은 pub 필드라 KeycloakConfig::new 뒤에 바뀔 수 있다 — 같은 판정을 다시 걸고 정규형으로 바꾼다
        // (config.rs) — auth · token provider · admin 이 모두 그 값을 받는다.
        crate::config::check_server_url(&config.server_url)?;
        config.server_url = crate::config::canonical_server_url(&config.server_url);
        crate::config::check_read_timeout(&config)?;
        // frontend_url("" = 없음)은 issuer · 인가 URL 만 바꾼다 — 보내는 요청은 전부 server_url 이다(oidc.rs).
        let endpoints = OidcEndpoints::with_frontend_url(&config, frontend_url)?;
        let http = build_http(&config, Decompress::AsBuilt, tls)?;

        let jwks = JwksStore::new(endpoints.jwks(), http.clone(), config.jwks_min_refetch_secs);
        let validator = JwtValidator::new(&config, &endpoints, jwks)?;
        let auth = Arc::new(AuthClient::new(
            config.clone(),
            OidcEndpoints::with_frontend_url(&config, frontend_url)?,
            http.clone(),
            validator,
        )?);
        // admin은 캐싱 client-credentials TokenProvider를 쓴다(§4 캐시 불변식 — 만료 전 재사용·
        // single-flight). 우회 없이 AuthClient를 주입하면 admin 호출마다 토큰을 재발급(무캐시)한다.
        // 부여는 공유 `http` 로(토큰 레인 — 상한이 푼 바이트를 센다), admin 요청은 압축을 풀지 않는 자기 클라이언트로
        // 보낸다([`Decompress::Never`]). 두 클라이언트 모두 같은 TLS 설정을 싣는다.
        let admin_token_provider: Arc<dyn TokenProvider> = Arc::new(
            ClientCredentialsTokenProvider::new(config.clone(), http.clone()),
        );
        let admin_http = build_http(&config, Decompress::Never, tls)?;
        let admin = AdminClient::new(&config, admin_http, admin_token_provider);
        Ok(Self { auth, admin })
    }

    pub fn auth(&self) -> &AuthClient {
        &self.auth
    }
    pub fn admin(&self) -> &AdminClient {
        &self.admin
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wiremock::matchers::{header, method, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    /// §4 배선 — 파사드의 admin 은 캐싱 공급자를 받는다. admin 호출 둘이 부여 하나를 나누고 둘 다 그 토큰을 싣는다.
    /// `AuthClient` 를 그대로 주입하면(무캐시) 호출마다 부여가 나가 빨갛다(등록부 facade-wiring-close-contract-unasserted —
    /// 이전 시험은 접근자를 부르기만 했다).
    #[tokio::test]
    async fn admin_calls_share_one_cached_grant() {
        let server = MockServer::start().await;
        let grant = path("/realms/it-realm/protocol/openid-connect/token");
        Mock::given(method("POST"))
            .and(grant)
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": 300
            })))
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm"))
            .and(header("authorization", "Bearer AT"))
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_json(serde_json::json!({ "realm": "it-realm" })),
            )
            .mount(&server)
            .await;
        let cfg = KeycloakConfig::new(server.uri().as_str(), "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        let client = KeycloakClient::new(cfg).unwrap();
        for _ in 0..2 {
            let realm = client.admin().get_realm().await.unwrap();
            assert_eq!(realm.realm.as_deref(), Some("it-realm"));
        }
        let paths: Vec<String> = server
            .received_requests()
            .await
            .unwrap()
            .iter()
            .map(|r| r.url.path().to_string())
            .collect();
        let grants = paths
            .iter()
            .filter(|p| p.ends_with("/openid-connect/token"))
            .count();
        assert_eq!(
            grants, 1,
            "admin calls must share one cached grant: {paths:?}"
        );
    }

    /// frontend_url 을 준 클라이언트 — 브라우저 쪽(인가 URL · 기본 redirect_uri · 기대 issuer)은 frontend 에서, 보내는 요청
    /// 전부(그랜트 · introspection · logout · JWKS · admin 부여와 경로)는 server_url(모의 서버)로 간다. frontend 호스트는
    /// 풀리지 않는 이름이라 그리로 간 요청은 Transport 로 실패한다. server_url issuer 의 토큰은 거부한다.
    #[tokio::test]
    async fn frontend_url_client_sends_every_request_to_server_url() {
        use base64::Engine;
        use base64::engine::general_purpose::URL_SAFE_NO_PAD;
        use jsonwebtoken::{Algorithm, EncodingKey, Header, encode};
        use rsa::pkcs1::{EncodeRsaPrivateKey, LineEnding};
        use rsa::traits::PublicKeyParts;
        use rsa::{RsaPrivateKey, RsaPublicKey};
        use serde_json::json;
        use std::time::{SystemTime, UNIX_EPOCH};
        use wiremock::matchers::{body_string_contains, path_regex};

        let sk = RsaPrivateKey::new(&mut rand::thread_rng(), 2048).unwrap();
        let pk = RsaPublicKey::from(&sk);
        let jwk = json!({"kty":"RSA","kid":"k","use":"sig","alg":"RS256",
            "n": URL_SAFE_NO_PAD.encode(pk.n().to_bytes_be()),
            "e": URL_SAFE_NO_PAD.encode(pk.e().to_bytes_be())});
        let ek =
            EncodingKey::from_rsa_pem(sk.to_pkcs1_pem(LineEnding::LF).unwrap().as_bytes()).unwrap();
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs();
        let sign = |iss: &str, typ: &str| {
            let mut h = Header::new(Algorithm::RS256);
            h.kid = Some("k".into());
            let claims = json!({"sub":"u","iss":iss,"aud":"it-client","exp":now+300,
                "iat":now,"typ":typ,"nonce":"n"});
            encode(&h, &claims, &ek).unwrap()
        };

        let server = MockServer::start().await;
        let frontend = "HTTP://kc-public.example:18481/";
        let front = "http://kc-public.example:18481/realms/split";
        let back = format!("{}/realms/split", server.uri());
        let oidc = "/realms/split/protocol/openid-connect";
        Mock::given(method("GET"))
            .and(path(format!("{oidc}/certs")))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"keys":[jwk]})))
            .mount(&server)
            .await;
        Mock::given(method("POST"))
            .and(path(format!("{oidc}/token")))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({
                "access_token": sign(front, "Bearer"), "token_type": "Bearer",
                "expires_in": 300, "id_token": sign(front, "ID")
            })))
            .mount(&server)
            .await;
        Mock::given(method("POST"))
            .and(path(format!("{oidc}/token/introspect")))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"active": true})))
            .mount(&server)
            .await;
        Mock::given(method("POST"))
            .and(path(format!("{oidc}/logout")))
            .and(body_string_contains("refresh_token=rt"))
            .respond_with(ResponseTemplate::new(204))
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path_regex("^/admin/realms/split$"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({ "realm": "split" })))
            .mount(&server)
            .await;

        let cfg = KeycloakConfig::new(server.uri().as_str(), "split", "it-client")
            .unwrap()
            .with_client_secret("s");
        let client = KeycloakClient::with_frontend_url(cfg, frontend).unwrap();
        let auth = client.auth();

        // 브라우저 쪽 — 인가 URL 과 기본 redirect_uri(= issuer)는 frontend 다.
        let req = auth.create_authorization_request();
        assert!(
            req.url
                .starts_with(&format!("{front}/protocol/openid-connect/auth?")),
            "{}",
            req.url
        );
        let redirect = url::Url::parse(&req.url)
            .unwrap()
            .query_pairs()
            .find(|(k, _)| k == "redirect_uri")
            .map(|(_, v)| v.into_owned());
        assert_eq!(redirect.as_deref(), Some(front));

        // 뒤 채널 — 전부 모의 서버(server_url)에 닿아야 성공한다.
        let set = auth.client_credentials_token().await.unwrap();
        let vt = auth.validate(&set.access_token).await.unwrap();
        assert_eq!(vt.issuer, front);
        auth.exchange_code("code", "verifier", Some("n"))
            .await
            .expect("the frontend-issued id_token passes the nonce exchange");
        assert!(auth.introspect("t").await.unwrap().active);
        auth.logout("rt").await.unwrap();
        assert_eq!(
            client.admin().get_realm().await.unwrap().realm.as_deref(),
            Some("split")
        );

        // 정확히 하나의 issuer — server_url 의 issuer 는 받지 않는다.
        for err in [
            auth.validate(&sign(&back, "Bearer")).await.err(),
            auth.validate_id_token(&sign(&back, "ID")).await.err(),
        ] {
            assert!(
                matches!(err, Some(KeycloakError::TokenValidation(_))),
                "{err:?}"
            );
        }

        let paths: Vec<String> = server
            .received_requests()
            .await
            .unwrap()
            .iter()
            .map(|r| r.url.path().to_string())
            .collect();
        for want in ["/certs", "/token", "/token/introspect", "/logout"] {
            assert!(
                paths.iter().any(|p| *p == format!("{oidc}{want}")),
                "{want}: {paths:?}"
            );
        }
        assert!(
            paths.iter().any(|p| p == "/admin/realms/split"),
            "{paths:?}"
        );
    }

    /// 공유 HTTP 클라이언트가 3xx를 따라가지 않는다(SSRF 하드닝 회귀).
    /// `.redirect(Policy::none())` 가 빠지면 reqwest 기본 정책이 최대 10회 따라가
    /// status 200 + /redirect-target 히트가 되어 이 테스트가 실패해야 한다.
    #[tokio::test]
    async fn shared_http_client_does_not_follow_redirects() {
        let server = MockServer::start().await;

        Mock::given(method("GET"))
            .and(path("/start"))
            .respond_with(
                ResponseTemplate::new(302)
                    .insert_header("location", format!("{}/redirect-target", server.uri())),
            )
            .expect(2)
            .mount(&server)
            .await;

        Mock::given(method("GET"))
            .and(path("/redirect-target"))
            .respond_with(ResponseTemplate::new(200))
            .expect(0)
            .mount(&server)
            .await;

        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        // 두 레인의 클라이언트 모두(admin 은 자기 클라이언트다).
        for decompress in [Decompress::AsBuilt, Decompress::Never] {
            let http = build_http(&cfg, decompress, &TlsParts::default()).unwrap();
            let resp = http
                .get(format!("{}/start", server.uri()))
                .send()
                .await
                .expect("request should complete without following the redirect");
            assert_eq!(
                resp.status().as_u16(),
                302,
                "redirect must surface to the caller, not be followed"
            );
        }

        // drop-time expect(0) 외에 명시적으로 경로 부재를 확인한다.
        let received = server
            .received_requests()
            .await
            .expect("received_requests available");
        assert!(
            received.iter().all(|r| r.url.path() != "/redirect-target"),
            "redirect target must never be requested; got paths: {:?}",
            received.iter().map(|r| r.url.path()).collect::<Vec<_>>()
        );
    }
}
