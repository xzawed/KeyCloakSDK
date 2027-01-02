//! Secretless client authentication and the opt-in `tls_client_auth` mode (RFC 8705 §2) — through the public API only.
//!
//! B1: with no client secret configured, every request that identifies the client — the three grants
//! (client_credentials · authorization_code · refresh_token), introspection, logout, the admin lane's own
//! client-credentials grant and the low-level `ClientCredentialsTokenProvider` — carries `client_id` as a form field and
//! carries neither an `Authorization` header nor a `client_secret` field (not even an empty one). Keycloak's
//! `client-x509` authenticator answers a Basic `id:` with 400 "Missing client_id parameter" (measured on 26.6).
//! B2: `KeycloakClient::builder(config).client_authentication(ClientAuthentication::TlsClientAuth)` sends that same
//! shape; the Rust SDK has no "a secret is required" refusal on any of these paths, in either mode.
//! B3: a secret together with `tls_client_auth` is a configuration error that never quotes the secret.
//! The control (`secret_placement_is_unchanged_when_a_secret_is_configured`) pins today's placement with a secret.

#![allow(deprecated)] // 폐기된 `new` 는 2.0 까지 지원한다 — `with_http_builder` 는 `http_builder_ctors.rs` 가 잰다

use keycloak_sdk::{
    ClientAuthentication, ClientCredentialsTokenProvider, KeycloakClient, KeycloakConfig,
    KeycloakError, TokenProvider, reqwest,
};
use serde_json::json;
use wiremock::matchers::{method, path};
use wiremock::{Mock, MockServer, Request, ResponseTemplate};

const REALM: &str = "mesh";
const CLIENT_ID: &str = "svc:a+b é";
const OIDC: &str = "/realms/mesh/protocol/openid-connect";

/// A fake IdP answering every request the SDK sends for the sites under test.
async fn idp() -> MockServer {
    let server = MockServer::start().await;
    Mock::given(method("POST"))
        .and(path(format!("{OIDC}/token")))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({
            "access_token": "AT", "token_type": "Bearer", "expires_in": 300, "refresh_token": "RT"
        })))
        .mount(&server)
        .await;
    Mock::given(method("POST"))
        .and(path(format!("{OIDC}/token/introspect")))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({"active": true})))
        .mount(&server)
        .await;
    Mock::given(method("POST"))
        .and(path(format!("{OIDC}/logout")))
        .respond_with(ResponseTemplate::new(204))
        .mount(&server)
        .await;
    Mock::given(method("GET"))
        .and(path(format!("/admin/realms/{REALM}")))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({ "realm": REALM })))
        .mount(&server)
        .await;
    server
}

fn config(server: &MockServer) -> KeycloakConfig {
    KeycloakConfig::new(server.uri(), REALM, CLIENT_ID).unwrap()
}

/// The two secretless clients: (a) default mode, no secret; (b) `tls_client_auth`, no TLS identity in the SDK (B4 — a
/// mesh or proxy may present the certificate).
fn secretless_clients(server: &MockServer) -> Vec<(&'static str, KeycloakClient)> {
    vec![
        ("default mode", KeycloakClient::new(config(server)).unwrap()),
        (
            "tls_client_auth",
            KeycloakClient::builder(config(server))
                .client_authentication(ClientAuthentication::TlsClientAuth)
                .build()
                .unwrap(),
        ),
    ]
}

fn form(req: &Request) -> Vec<(String, String)> {
    url::form_urlencoded::parse(&req.body)
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect()
}

/// The latest request the server received on `<OIDC><suffix>`.
async fn last_on(server: &MockServer, suffix: &str) -> Request {
    let reqs = server.received_requests().await.unwrap();
    reqs.into_iter()
        .rev()
        .find(|r| r.url.path() == format!("{OIDC}{suffix}"))
        .unwrap_or_else(|| panic!("no request on {suffix}"))
}

/// B1 — `client_id=<id>` exactly once in the form, no `client_secret` key at all, no `Authorization` header.
fn assert_secretless(req: &Request, site: &str, mode: &str) {
    let fields = form(req);
    let ids: Vec<&str> = fields
        .iter()
        .filter(|(k, _)| k == "client_id")
        .map(|(_, v)| v.as_str())
        .collect();
    assert_eq!(
        ids,
        vec![CLIENT_ID],
        "{mode} {site}: client_id in the form: {fields:?}"
    );
    assert!(
        fields.iter().all(|(k, _)| k != "client_secret"),
        "{mode} {site}: a client_secret field was sent: {fields:?}"
    );
    assert!(
        req.headers.get("authorization").is_none(),
        "{mode} {site}: an Authorization header was sent: {:?}",
        req.headers.get("authorization")
    );
}

#[tokio::test]
async fn secretless_and_tls_client_auth_client_credentials_send_client_id_only() {
    let server = idp().await;
    for (mode, client) in secretless_clients(&server) {
        // B2 — no "secret required" refusal: the grant goes out and succeeds.
        let set = client.auth().client_credentials_token().await.unwrap();
        assert_eq!(set.access_token, "AT");
        assert_secretless(
            &last_on(&server, "/token").await,
            "client_credentials",
            mode,
        );
        // `AuthClient` as a `TokenProvider` is the same grant.
        assert_eq!(
            TokenProvider::access_token(client.auth()).await.unwrap(),
            "AT"
        );
        assert_secretless(&last_on(&server, "/token").await, "TokenProvider", mode);
    }
}

#[tokio::test]
async fn secretless_and_tls_client_auth_authorization_code_sends_client_id_only() {
    let server = idp().await;
    for (mode, client) in secretless_clients(&server) {
        client
            .auth()
            .exchange_code("code", "verifier", None)
            .await
            .unwrap();
        let req = last_on(&server, "/token").await;
        assert!(
            form(&req).contains(&("grant_type".into(), "authorization_code".into())),
            "{mode}: {:?}",
            form(&req)
        );
        assert_secretless(&req, "authorization_code", mode);
        client
            .auth()
            .exchange_code_with_redirect("code", "verifier", "https://app.example/cb", None)
            .await
            .unwrap();
        assert_secretless(
            &last_on(&server, "/token").await,
            "authorization_code (redirect)",
            mode,
        );
    }
}

#[tokio::test]
async fn secretless_and_tls_client_auth_refresh_sends_client_id_only() {
    let server = idp().await;
    for (mode, client) in secretless_clients(&server) {
        client.auth().refresh("RT").await.unwrap();
        let req = last_on(&server, "/token").await;
        assert!(
            form(&req).contains(&("grant_type".into(), "refresh_token".into())),
            "{mode}: {:?}",
            form(&req)
        );
        assert_secretless(&req, "refresh_token", mode);
    }
}

#[tokio::test]
async fn secretless_and_tls_client_auth_introspection_sends_client_id_only() {
    let server = idp().await;
    for (mode, client) in secretless_clients(&server) {
        // B2 — no "secret required" refusal: introspection goes out and succeeds.
        assert!(client.auth().introspect("t").await.unwrap().active);
        assert_secretless(
            &last_on(&server, "/token/introspect").await,
            "introspection",
            mode,
        );
    }
}

#[tokio::test]
async fn secretless_and_tls_client_auth_logout_sends_client_id_only() {
    let server = idp().await;
    for (mode, client) in secretless_clients(&server) {
        client.auth().logout("RT").await.unwrap();
        assert_secretless(&last_on(&server, "/logout").await, "logout", mode);
    }
}

#[tokio::test]
async fn secretless_and_tls_client_auth_admin_grant_sends_client_id_only() {
    for mode in ["default mode", "tls_client_auth"] {
        // A fresh server per mode — the admin lane caches its token, so each client makes exactly one grant.
        let server = idp().await;
        let client = secretless_clients(&server)
            .into_iter()
            .find(|(m, _)| *m == mode)
            .unwrap()
            .1;
        // B2 — admin construction and its own grant do not refuse a secretless client.
        let realm = client.admin().get_realm().await.unwrap();
        assert_eq!(realm.realm.as_deref(), Some(REALM));
        assert_secretless(&last_on(&server, "/token").await, "admin grant", mode);
    }
}

#[tokio::test]
async fn secretless_low_level_token_provider_sends_client_id_only() {
    let server = idp().await;
    let provider = ClientCredentialsTokenProvider::new(config(&server), reqwest::Client::new());
    assert_eq!(provider.access_token().await.unwrap(), "AT");
    assert_secretless(
        &last_on(&server, "/token").await,
        "token provider",
        "default mode",
    );
}

/// Control — with a secret, placement stays as it was: the oauth2-driven sites and both client-credentials grants send
/// `Authorization: Basic` and keep `client_id`/`client_secret` out of the form; logout sends both in the form and no
/// `Authorization`. (Also pinned: `auth.rs` `confidential_client_still_sends_basic_auth`, `token_provider.rs`
/// `confidential_client_still_sends_client_authentication` and `provider_matches_auth_*`.)
#[tokio::test]
async fn secret_placement_is_unchanged_when_a_secret_is_configured_secretless_control() {
    let server = idp().await;
    let client = KeycloakClient::new(config(&server).with_client_secret("s3cr:et")).unwrap();
    let basic = |req: &Request, site: &str| {
        let fields = form(req);
        assert!(
            fields
                .iter()
                .all(|(k, _)| k != "client_secret" && k != "client_id"),
            "{site}: {fields:?}"
        );
        // base64("svc%3Aa%2Bb+%C3%A9:s3cr%3Aet") — RFC 6749 §2.3.1 form-encodes each half.
        assert_eq!(
            req.headers
                .get("authorization")
                .map(|v| v.to_str().unwrap().to_string()),
            Some("Basic c3ZjJTNBYSUyQmIrJUMzJUE5OnMzY3IlM0FldA==".to_string()),
            "{site}"
        );
    };
    client.auth().client_credentials_token().await.unwrap();
    basic(&last_on(&server, "/token").await, "client_credentials");
    client
        .auth()
        .exchange_code("code", "verifier", None)
        .await
        .unwrap();
    basic(&last_on(&server, "/token").await, "authorization_code");
    client.auth().refresh("RT").await.unwrap();
    basic(&last_on(&server, "/token").await, "refresh_token");
    client.auth().introspect("t").await.unwrap();
    basic(
        &last_on(&server, "/token/introspect").await,
        "introspection",
    );
    client.admin().get_realm().await.unwrap();
    basic(&last_on(&server, "/token").await, "admin grant");

    client.auth().logout("RT").await.unwrap();
    let req = last_on(&server, "/logout").await;
    let fields = form(&req);
    assert!(
        fields.contains(&("client_id".into(), CLIENT_ID.into()))
            && fields.contains(&("client_secret".into(), "s3cr:et".into())),
        "logout: {fields:?}"
    );
    assert!(req.headers.get("authorization").is_none(), "logout");
}

/// B3 — a secret (an empty one too: Rust sends `Some("")` as Basic `id:`) with `tls_client_auth` is refused at `build`
/// with the exact message, which does not carry the secret.
#[test]
fn tls_client_auth_with_a_client_secret_is_a_config_error() {
    const CANARY: &str = "TLS-CLIENT-AUTH-SECRET-CANARY";
    for secret in [CANARY, ""] {
        let cfg = KeycloakConfig::new("https://kc.example", REALM, CLIENT_ID)
            .unwrap()
            .with_client_secret(secret);
        let err = KeycloakClient::builder(cfg)
            .client_authentication(ClientAuthentication::TlsClientAuth)
            .build()
            .err()
            .expect("a secret with tls_client_auth must be refused");
        match &err {
            KeycloakError::Config(msg) => assert_eq!(
                msg,
                "client_secret must not be set when client authentication is tls_client_auth"
            ),
            other => panic!("expected Config, got {other:?}"),
        }
        for shown in [format!("{err}"), format!("{err:?}"), format!("{err:#?}")] {
            assert!(!shown.contains(CANARY), "the secret leaked: {shown}");
        }
    }
}

/// The default mode keeps accepting a secret (and no secret) — B3 fires only for `tls_client_auth`.
#[test]
fn default_mode_still_accepts_a_secret_tls_client_auth_control() {
    let cfg = KeycloakConfig::new("https://kc.example", REALM, CLIENT_ID).unwrap();
    assert!(KeycloakClient::builder(cfg.clone()).build().is_ok());
    assert!(
        KeycloakClient::builder(cfg.with_client_secret("s"))
            .build()
            .is_ok()
    );
}

/// The method name, and the builder's `Debug` shows the mode (B5) — it shows other non-secret settings.
#[test]
fn tls_client_auth_method_and_builder_debug() {
    assert_eq!(
        ClientAuthentication::TlsClientAuth.method(),
        "tls_client_auth"
    );
    assert_eq!(
        format!("{:?}", ClientAuthentication::TlsClientAuth),
        "TlsClientAuth"
    );
    let cfg = KeycloakConfig::new("https://kc.example", REALM, CLIENT_ID).unwrap();
    let default = format!("{:?}", KeycloakClient::builder(cfg.clone()));
    assert!(default.contains("client_authentication: None"), "{default}");
    let tls = format!(
        "{:?}",
        KeycloakClient::builder(cfg).client_authentication(ClientAuthentication::TlsClientAuth)
    );
    assert!(
        tls.contains("client_authentication: Some(TlsClientAuth)"),
        "{tls}"
    );
}
