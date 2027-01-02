//! Token value echo: a JWT rejection from the SDK's own validator quotes no value the token chose — header kid and
//! alg, claims iss, aud, azp, payload typ — neither in `Display` nor `Debug` of the error nor anywhere in its
//! `source()` chain. Each kind keeps its own fixed text, and no message carries a CR or LF.
//!
//! Rust already holds this (no source change; measured on main 742edf07) — a pin, driving the public
//! `JwtValidator::validate` / `validate_id_token` against a mock JWKS.

#![allow(deprecated)] // 폐기된 `new` 는 2.0 까지 지원한다 — `with_http_builder` 는 `http_builder_ctors.rs` 가 잰다

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use jsonwebtoken::{Algorithm, EncodingKey, Header, encode};
use keycloak_sdk::jwks::JwksStore;
use keycloak_sdk::{
    AuthClient, JwtValidator, KeycloakConfig, KeycloakError, OidcEndpoints, ValidatedToken,
};
use rsa::pkcs1::{EncodeRsaPrivateKey, LineEnding};
use rsa::traits::PublicKeyParts;
use rsa::{RsaPrivateKey, RsaPublicKey};
use serde_json::json;
use std::collections::BTreeMap;
use std::error::Error as _;
use std::time::{SystemTime, UNIX_EPOCH};
use wiremock::matchers::{method, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

const ISS: &str = "http://kc:8080/realms/it-realm";

fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
}

fn claims() -> serde_json::Value {
    json!({ "sub": "s1", "iss": ISS, "aud": ["it-client", "account"], "exp": now() + 300, "iat": now(),
            "typ": "Bearer" })
}

struct Fixture {
    pem: String,
    _server: MockServer,
    jwks_uri: String,
}

async fn fixture() -> Fixture {
    let private = RsaPrivateKey::new(&mut rand::thread_rng(), 2048).unwrap();
    let public = RsaPublicKey::from(&private);
    let jwk = json!({
        "kty": "RSA", "kid": "k1", "use": "sig", "alg": "RS256",
        "n": URL_SAFE_NO_PAD.encode(public.n().to_bytes_be()),
        "e": URL_SAFE_NO_PAD.encode(public.e().to_bytes_be()),
    });
    let server = MockServer::start().await;
    Mock::given(method("GET"))
        .and(path("/certs"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({ "keys": [jwk] })))
        .mount(&server)
        .await;
    Fixture {
        pem: private.to_pkcs1_pem(LineEnding::LF).unwrap().to_string(),
        jwks_uri: format!("{}/certs", server.uri()),
        _server: server,
    }
}

fn config() -> KeycloakConfig {
    KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap()
}

fn validator(fx: &Fixture) -> JwtValidator {
    let cfg = config();
    let store = JwksStore::new(
        fx.jwks_uri.clone(),
        keycloak_sdk::reqwest::Client::new(),
        30,
    );
    JwtValidator::new(&cfg, &OidcEndpoints::new(&cfg), store).unwrap()
}

/// The public id_token path (`AuthClient::validate_id_token`) over its own validator.
fn auth(fx: &Fixture) -> AuthClient {
    let cfg = config();
    let endpoints = OidcEndpoints::new(&cfg);
    AuthClient::new(
        cfg,
        endpoints,
        keycloak_sdk::reqwest::Client::new(),
        validator(fx),
    )
    .unwrap()
}

fn sign(fx: &Fixture, claims: &serde_json::Value, kid: &str) -> String {
    let mut header = Header::new(Algorithm::RS256);
    header.kid = Some(kid.into());
    encode(
        &header,
        claims,
        &EncodingKey::from_rsa_pem(fx.pem.as_bytes()).unwrap(),
    )
    .unwrap()
}

fn with(key: &str, value: &str) -> serde_json::Value {
    let mut c = claims();
    c[key] = json!(value);
    c
}

/// Every text a consumer can print from the error: `Display` and `Debug`, then each `source()`'s.
fn texts(error: &KeycloakError) -> Vec<String> {
    let mut out = vec![error.to_string(), format!("{error:?}")];
    let mut link = error.source();
    while let Some(e) = link {
        out.push(e.to_string());
        out.push(format!("{e:?}"));
        link = e.source();
    }
    out
}

#[tokio::test]
async fn jwt_rejections_quote_no_value_the_token_chose() {
    let fx = fixture().await;
    let kid_v = validator(&fx);
    kid_v
        .validate(&sign(&fx, &claims(), "k1"))
        .await
        .expect("warm load");
    let v = validator(&fx);
    let alg_token = format!(
        "{}.{}.{}",
        URL_SAFE_NO_PAD.encode(r#"{"alg":"XXALGCANARY\r\nINJ","kid":"k1"}"#),
        URL_SAFE_NO_PAD.encode(claims().to_string()),
        URL_SAFE_NO_PAD.encode(b"sig"),
    );
    let mut id_claims = with("typ", "ID");
    id_claims["aud"] = json!("it-client");
    id_claims["azp"] = json!("AZPCANARY\r\nX");

    let results: Vec<(&str, keycloak_sdk::error::Result<ValidatedToken>)> = vec![
        (
            "unknown kid after refetch",
            kid_v
                .validate(&sign(&fx, &claims(), "KIDCANARY\r\nINJECTED-LINE"))
                .await,
        ),
        (
            "unknown kid rate-limited",
            kid_v
                .validate(&sign(&fx, &claims(), "KIDCANARY2\r\nINJECTED-LINE"))
                .await,
        ),
        ("alg refused", v.validate(&alg_token).await),
        (
            "iss mismatch",
            v.validate(&sign(&fx, &with("iss", "ISSCANARY\r\nX"), "k1"))
                .await,
        ),
        (
            "aud mismatch",
            v.validate(&sign(&fx, &with("aud", "AUDCANARY\r\nX"), "k1"))
                .await,
        ),
        (
            "payload typ wrong",
            v.validate(&sign(&fx, &with("typ", "TYPCANARY\r\nX"), "k1"))
                .await,
        ),
        (
            "azp mismatch on the id_token path",
            auth(&fx)
                .validate_id_token(&sign(&fx, &id_claims, "k1"))
                .await,
        ),
    ];

    let mut failures = Vec::new();
    let mut tops: BTreeMap<String, &str> = BTreeMap::new();
    let cases = results.len();
    for (name, result) in results {
        let Err(error) = result else {
            failures.push(format!("{name}: accepted, want a rejection"));
            continue;
        };
        let top = error.to_string();
        if top.contains(['\r', '\n']) {
            failures.push(format!("{name}: top message carries CR/LF: {top:?}"));
        }
        for (i, text) in texts(&error).iter().enumerate() {
            if text.contains("CANARY") {
                failures.push(format!(
                    "{name}: text[{i}] quotes the token's value: {text:?}"
                ));
            }
        }
        if let Some(prev) = tops.insert(top.clone(), name) {
            failures.push(format!("{name}: same message as {prev}: {top:?}"));
        }
    }
    assert!(failures.is_empty(), "{}", failures.join("\n"));
    assert_eq!(tops.len(), cases);
}
