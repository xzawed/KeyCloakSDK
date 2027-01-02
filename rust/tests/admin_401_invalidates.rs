//! admin 파사드의 401 은 캐시된 토큰을 버리게 한다(X-01) — 아홉 언어 같은 계약.
//!
//! 파사드 요청(토큰 부여도 `raw()` 도 아닌)이 HTTP 401 을 받으면 파사드는 보낸 Bearer 값(뗀 `b64token`)으로
//! [`TokenProvider::invalidate`] 를 부른다. 그 호출은 지금처럼 `Admin(Other { status: 401 })` 로 실패한다 — 재시도는 없다.
//! SDK 의 `ClientCredentialsTokenProvider` 는 캐시된 토큰이 그 값과 같을 때만 버리고, 다음 호출이 새로 부여받는다.
//! 예전에는 401 뒤에도 만료까지 같은 토큰을 보내, 서버가 그 토큰을 거부하는 동안(세션 폐기 · 키 회전) 모든 호출이 401 이었다.

#![allow(deprecated)] // 폐기된 `new` 는 2.0 까지 지원한다 — `with_http_builder` 는 `http_builder_ctors.rs` 가 잰다

use async_trait::async_trait;
use keycloak_sdk::{
    AdminClient, AdminError, ClientCredentialsTokenProvider, KeycloakConfig, KeycloakError,
    TokenProvider, reqwest,
};
use std::sync::{Arc, Mutex};
use wiremock::matchers::{header, method, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

const TOKEN_PATH: &str = "/realms/it-realm/protocol/openid-connect/token";
const USER_PATH: &str = "/admin/realms/it-realm/users/u1";

fn config(server: &MockServer) -> KeycloakConfig {
    KeycloakConfig::new(server.uri(), "it-realm", "it-client")
        .unwrap()
        .with_client_secret("s")
}

async fn count(server: &MockServer, p: &str) -> usize {
    server
        .received_requests()
        .await
        .unwrap()
        .iter()
        .filter(|r| r.url.path() == p)
        .count()
}

fn is_admin_401(e: &KeycloakError) -> bool {
    matches!(e, KeycloakError::Admin(AdminError::Other { status: 401 }))
}

/// (a) 401 뒤의 다음 파사드 호출은 새로 부여받고(부여 1 → 2) 새 토큰을 보낸다. (c) 401 호출의 오류는 그대로다.
/// (d) 401 받은 요청은 다시 보내지 않는다.
#[tokio::test]
async fn admin_401_invalidates_the_cached_token_and_the_next_call_grants_again() {
    let server = MockServer::start().await;
    Mock::given(method("POST"))
        .and(path(TOKEN_PATH))
        .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
            "access_token": "tokenA", "token_type": "Bearer", "expires_in": 300
        })))
        .up_to_n_times(1)
        .with_priority(1)
        .mount(&server)
        .await;
    Mock::given(method("POST"))
        .and(path(TOKEN_PATH))
        .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
            "access_token": "tokenB", "token_type": "Bearer", "expires_in": 300
        })))
        .mount(&server)
        .await;
    Mock::given(method("GET"))
        .and(path(USER_PATH))
        .and(header("authorization", "Bearer tokenA"))
        .respond_with(ResponseTemplate::new(401))
        .mount(&server)
        .await;
    Mock::given(method("GET"))
        .and(path(USER_PATH))
        .and(header("authorization", "Bearer tokenB"))
        .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({"id": "u1"})))
        .mount(&server)
        .await;

    let http = reqwest::Client::new();
    let provider = Arc::new(ClientCredentialsTokenProvider::new(
        config(&server),
        http.clone(),
    ));
    let admin = AdminClient::new(&config(&server), http, provider);

    let err = admin.get_user("u1").await.unwrap_err();
    assert!(is_admin_401(&err), "{err:?}");
    assert_eq!(err.to_string(), "admin error: admin HTTP 401");
    assert_eq!(count(&server, USER_PATH).await, 1, "401 request resent");
    assert_eq!(count(&server, TOKEN_PATH).await, 1);

    let user = admin
        .get_user("u1")
        .await
        .expect("the next call must re-grant and send tokenB");
    assert_eq!(user.id.as_deref(), Some("u1"));
    assert_eq!(count(&server, TOKEN_PATH).await, 2, "grant count");
    let sent: Vec<String> = server
        .received_requests()
        .await
        .unwrap()
        .iter()
        .filter(|r| r.url.path() == USER_PATH)
        .map(|r| {
            r.headers
                .get("authorization")
                .unwrap()
                .to_str()
                .unwrap()
                .to_string()
        })
        .collect();
    assert_eq!(sent, ["Bearer tokenA", "Bearer tokenB"]);
}

/// 소비자 공급자 — 낸 값과 `invalidate` 로 받은 값을 적는다.
struct Recording {
    token: &'static str,
    invalidated: Mutex<Vec<String>>,
}

#[async_trait]
impl TokenProvider for Recording {
    async fn access_token(&self) -> Result<String, KeycloakError> {
        Ok(self.token.to_string())
    }
    fn invalidate(&self, token: &str) {
        self.invalidated.lock().unwrap().push(token.to_string());
    }
}

/// 파사드가 넘기는 값은 **보낸 Bearer** 다 — 공급자가 낸 앞뒤 공백 · 개행을 뗀 값. 401 이 아닌 오류(403 · 404 · 500)는 부르지 않는다.
#[tokio::test]
async fn admin_401_invalidates_with_the_exact_bearer_it_sent_and_only_on_401() {
    for (status, want) in [
        (401, vec!["AT".to_string()]),
        (403, vec![]),
        (404, vec![]),
        (500, vec![]),
    ] {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path(USER_PATH))
            .respond_with(ResponseTemplate::new(status))
            .mount(&server)
            .await;
        let provider = Arc::new(Recording {
            token: " AT\r\n",
            invalidated: Mutex::new(Vec::new()),
        });
        let admin = AdminClient::new(&config(&server), reqwest::Client::new(), provider.clone());
        let err = admin.get_user("u1").await.unwrap_err();
        assert_eq!(
            err.to_string(),
            KeycloakError::from_admin_status(status).to_string()
        );
        assert_eq!(count(&server, USER_PATH).await, 1, "status {status}");
        assert_eq!(
            *provider.invalidated.lock().unwrap(),
            want,
            "status {status}"
        );
    }
}

/// 훅이 없는 소비자 공급자는 영향이 없다 — 기본 구현은 아무것도 하지 않고, 호출은 같은 401 이다.
#[tokio::test]
async fn admin_401_invalidates_nothing_for_a_provider_without_the_hook() {
    struct Plain;
    #[async_trait]
    impl TokenProvider for Plain {
        async fn access_token(&self) -> Result<String, KeycloakError> {
            Ok("AT".into())
        }
    }
    let server = MockServer::start().await;
    Mock::given(method("GET"))
        .and(path(USER_PATH))
        .respond_with(ResponseTemplate::new(401))
        .mount(&server)
        .await;
    let admin = AdminClient::new(&config(&server), reqwest::Client::new(), Arc::new(Plain));
    for _ in 0..2 {
        let err = admin.get_user("u1").await.unwrap_err();
        assert!(is_admin_401(&err), "{err:?}");
    }
    assert_eq!(count(&server, USER_PATH).await, 2);
}
