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

fn build_http(config: &KeycloakConfig, decompress: Decompress) -> Result<reqwest::Client> {
    // SSRF 하드닝(redirect none) + 타임아웃 + rustls(TLS on).
    let builder = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(config.connect_timeout)
        .timeout(config.read_timeout);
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

impl KeycloakClient {
    pub fn new(mut config: KeycloakConfig) -> Result<Self> {
        // server_url 은 pub 필드라 KeycloakConfig::new 뒤에 바뀔 수 있다 — 같은 판정을 다시 걸고 정규형으로 바꾼다
        // (config.rs) — auth · token provider · admin 이 모두 그 값을 받는다.
        crate::config::check_server_url(&config.server_url)?;
        config.server_url = crate::config::canonical_server_url(&config.server_url);
        crate::config::check_read_timeout(&config)?;
        let endpoints = OidcEndpoints::new(&config);
        let http = build_http(&config, Decompress::AsBuilt)?;

        let jwks = JwksStore::new(endpoints.jwks(), http.clone(), config.jwks_min_refetch_secs);
        let validator = JwtValidator::new(&config, &endpoints, jwks)?;
        let auth = Arc::new(AuthClient::new(
            config.clone(),
            OidcEndpoints::new(&config),
            http.clone(),
            validator,
        )?);
        // admin은 캐싱 client-credentials TokenProvider를 쓴다(§4 캐시 불변식 — 만료 전 재사용·
        // single-flight). 우회 없이 AuthClient를 주입하면 admin 호출마다 토큰을 재발급(무캐시)한다.
        // 부여는 공유 `http` 로(토큰 레인 — 상한이 푼 바이트를 센다), admin 요청은 압축을 풀지 않는 자기 클라이언트로
        // 보낸다([`Decompress::Never`]).
        let admin_token_provider: Arc<dyn TokenProvider> = Arc::new(
            ClientCredentialsTokenProvider::new(config.clone(), http.clone()),
        );
        let admin_http = build_http(&config, Decompress::Never)?;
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
            let http = build_http(&cfg, decompress).unwrap();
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
