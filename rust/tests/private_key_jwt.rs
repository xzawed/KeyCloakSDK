//! `private_key_jwt` client authentication (RFC 7523 §2.2) — through the public API only.
//!
//! T1 every request that identifies the client — the three grants, `AuthClient` as a `TokenProvider`, introspection,
//!    logout and the admin lane's own grant — carries `client_assertion_type` + `client_assertion` exactly once, no
//!    `Authorization` header, no `client_secret`, and `client_id` absent or exactly the configured id.
//! T2 the assertion verifies with the matching public key: `alg` as configured, `kid` iff set, `iss` = `sub` = client id,
//!    `aud` = the realm issuer as one string (the public one under `frontend_url`), `exp` − `iat` = 60, `iat` ≈ now, `jti`.
//! T3 two requests carry different `jti` (grants and the admin lane's re-grant).
//! T4 `PrivateKeyJwt::new`'s rules, their order, and the secret conflict. T5 no string form shows the key.
//! T6 ES256 and PS256 assertions verify. T7 admin works with no secret.

use jsonwebtoken::{Algorithm, DecodingKey, Validation, decode, decode_header};
use keycloak_sdk::{
    ClientAuthentication, KeycloakClient, KeycloakConfig, KeycloakError, PrivateKeyJwt,
    TokenProvider,
};
use serde_json::{Value, json};
use std::time::{SystemTime, UNIX_EPOCH};
use wiremock::matchers::{method, path};
use wiremock::{Mock, MockServer, Request, ResponseTemplate};

const REALM: &str = "mesh";
const CLIENT_ID: &str = "svc:a+b é";
const OIDC: &str = "/realms/mesh/protocol/openid-connect";
const JWT_BEARER: &str = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

fn fixture(name: &str) -> String {
    let path = format!("{}/tests/fixtures/pkjwt/{name}", env!("CARGO_MANIFEST_DIR"));
    std::fs::read_to_string(path)
        .unwrap()
        .replace("TESTING KEY", "PRIVATE KEY")
}

/// A distinctive piece of the RSA key's PEM body — no string form may carry it.
fn rsa_body_canary() -> String {
    fixture("rsa2048.pem").lines().nth(5).unwrap().to_string()
}

fn rsa_key(alg: Option<&str>, kid: Option<&str>) -> PrivateKeyJwt {
    PrivateKeyJwt::new(&fixture("rsa2048.pem"), alg, kid).unwrap()
}

/// A fake IdP answering every request the SDK sends; `expires_in` is the admin token's lifetime (0 = re-grant per call).
async fn idp(expires_in: u64) -> MockServer {
    let server = MockServer::start().await;
    Mock::given(method("POST"))
        .and(path(format!("{OIDC}/token")))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({
            "access_token": "AT", "token_type": "Bearer", "expires_in": expires_in, "refresh_token": "RT"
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

fn issuer(server: &MockServer) -> String {
    format!("{}/realms/{REALM}", server.uri())
}

fn client(server: &MockServer, key: PrivateKeyJwt) -> KeycloakClient {
    KeycloakClient::builder(config(server))
        .client_authentication(ClientAuthentication::PrivateKeyJwt(key))
        .build()
        .unwrap()
}

fn form(req: &Request) -> Vec<(String, String)> {
    url::form_urlencoded::parse(&req.body)
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect()
}

async fn last_on(server: &MockServer, suffix: &str) -> Request {
    let reqs = server.received_requests().await.unwrap();
    reqs.into_iter()
        .rev()
        .find(|r| r.url.path() == format!("{OIDC}{suffix}"))
        .unwrap_or_else(|| panic!("no request on {suffix}"))
}

fn values<'a>(fields: &'a [(String, String)], name: &str) -> Vec<&'a str> {
    fields
        .iter()
        .filter(|(k, _)| k == name)
        .map(|(_, v)| v.as_str())
        .collect()
}

/// T1 — the request shape. Returns the assertion it carried.
fn assertion_of(req: &Request, site: &str) -> String {
    let fields = form(req);
    assert_eq!(
        values(&fields, "client_assertion_type"),
        vec![JWT_BEARER],
        "{site}: client_assertion_type: {fields:?}"
    );
    let assertions = values(&fields, "client_assertion");
    assert_eq!(assertions.len(), 1, "{site}: client_assertion: {fields:?}");
    let ids = values(&fields, "client_id");
    assert!(
        ids.is_empty() || ids == vec![CLIENT_ID],
        "{site}: client_id must be absent or the configured id: {fields:?}"
    );
    assert!(
        fields.iter().all(|(k, _)| k != "client_secret"),
        "{site}: a client_secret field was sent: {fields:?}"
    );
    assert!(
        req.headers.get("authorization").is_none(),
        "{site}: an Authorization header was sent"
    );
    assertions[0].to_string()
}

/// T2 — verifies `jwt` with `key` and checks every claim the SDK sets. Returns the claims.
fn verify(jwt: &str, key: &DecodingKey, alg: Algorithm, kid: Option<&str>, aud: &str) -> Value {
    let header = decode_header(jwt).unwrap();
    assert_eq!(header.alg, alg);
    assert_eq!(header.kid.as_deref(), kid);
    let mut validation = Validation::new(alg);
    validation.set_audience(&[aud]);
    validation.set_issuer(&[CLIENT_ID]);
    validation.set_required_spec_claims(&["exp", "iss", "aud", "sub"]);
    validation.leeway = 0;
    let claims = decode::<Value>(jwt, key, &validation).unwrap().claims;
    assert_eq!(claims["sub"], CLIENT_ID);
    // aud is one string, not an array (Keycloak: "Multiple audiences not allowed").
    assert_eq!(claims["aud"], aud);
    let iat = claims["iat"].as_u64().unwrap();
    assert_eq!(claims["exp"].as_u64().unwrap() - iat, 60);
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs();
    assert!(now.abs_diff(iat) <= 5, "iat {iat} vs now {now}");
    assert!(!claims["jti"].as_str().unwrap().is_empty());
    let mut names: Vec<&str> = claims
        .as_object()
        .unwrap()
        .keys()
        .map(String::as_str)
        .collect();
    names.sort_unstable();
    assert_eq!(names, ["aud", "exp", "iat", "iss", "jti", "sub"]);
    claims
}

fn rsa_public() -> DecodingKey {
    DecodingKey::from_rsa_pem(fixture("rsa2048-pub.pem").as_bytes()).unwrap()
}

#[tokio::test]
async fn private_key_jwt_every_auth_site_sends_a_verifiable_assertion() {
    let server = idp(300).await;
    let client = client(&server, rsa_key(None, None));
    let iss = issuer(&server);
    let mut jtis = Vec::new();
    let mut check = |req: &Request, site: &str| {
        let jwt = assertion_of(req, site);
        let claims = verify(&jwt, &rsa_public(), Algorithm::RS256, None, &iss);
        jtis.push(claims["jti"].as_str().unwrap().to_string());
    };

    assert_eq!(
        client
            .auth()
            .client_credentials_token()
            .await
            .unwrap()
            .access_token,
        "AT"
    );
    check(&last_on(&server, "/token").await, "client_credentials");
    assert_eq!(
        TokenProvider::access_token(client.auth()).await.unwrap(),
        "AT"
    );
    check(
        &last_on(&server, "/token").await,
        "AuthClient TokenProvider",
    );
    client
        .auth()
        .exchange_code("code", "verifier", None)
        .await
        .unwrap();
    check(&last_on(&server, "/token").await, "authorization_code");
    client
        .auth()
        .exchange_code_with_redirect("code", "verifier", "https://app.example/cb", None)
        .await
        .unwrap();
    check(
        &last_on(&server, "/token").await,
        "authorization_code (redirect)",
    );
    client.auth().refresh("RT").await.unwrap();
    let req = last_on(&server, "/token").await;
    assert!(form(&req).contains(&("grant_type".into(), "refresh_token".into())));
    check(&req, "refresh_token");
    assert!(client.auth().introspect("t").await.unwrap().active);
    check(
        &last_on(&server, "/token/introspect").await,
        "introspection",
    );
    client.auth().logout("RT").await.unwrap();
    check(&last_on(&server, "/logout").await, "logout");

    // T3 — every assertion was freshly minted.
    let distinct: std::collections::BTreeSet<&String> = jtis.iter().collect();
    assert_eq!(distinct.len(), jtis.len(), "a jti was reused: {jtis:?}");
}

/// T1 · T3 · T7 — the admin lane's own grant signs too, needs no secret, and every re-grant carries a new jti.
#[tokio::test]
async fn private_key_jwt_admin_self_grant_signs_a_fresh_assertion_each_grant() {
    // expires_in 0 — the admin provider does not cache the token, so each admin call grants again.
    let server = idp(0).await;
    let client = client(&server, rsa_key(Some("PS256"), Some("kid-1")));
    let iss = issuer(&server);
    let mut jtis = Vec::new();
    for _ in 0..2 {
        let realm = client.admin().get_realm().await.unwrap();
        assert_eq!(realm.realm.as_deref(), Some(REALM));
        let jwt = assertion_of(&last_on(&server, "/token").await, "admin grant");
        let claims = verify(&jwt, &rsa_public(), Algorithm::PS256, Some("kid-1"), &iss);
        jtis.push(claims["jti"].as_str().unwrap().to_string());
    }
    assert_ne!(jtis[0], jtis[1], "the admin re-grant reused its jti");
}

/// T3 — two consecutive grants carry different jti.
#[tokio::test]
async fn private_key_jwt_two_requests_carry_different_jti() {
    let server = idp(300).await;
    let client = client(&server, rsa_key(None, None));
    let mut jtis = Vec::new();
    for _ in 0..2 {
        client.auth().client_credentials_token().await.unwrap();
        let jwt = assertion_of(&last_on(&server, "/token").await, "client_credentials");
        let claims = verify(
            &jwt,
            &rsa_public(),
            Algorithm::RS256,
            None,
            &issuer(&server),
        );
        jtis.push(claims["jti"].as_str().unwrap().to_string());
    }
    assert_ne!(jtis[0], jtis[1]);
}

/// T2 — under `frontend_url` the `aud` is the public issuer (Keycloak refuses one built from the internal URL), while
/// the request still goes to `server_url`.
#[tokio::test]
async fn private_key_jwt_audience_is_the_frontend_issuer_when_set() {
    let server = idp(300).await;
    let client = KeycloakClient::builder(config(&server))
        .frontend_url("https://kc-public.example")
        .client_authentication(ClientAuthentication::PrivateKeyJwt(rsa_key(None, None)))
        .build()
        .unwrap();
    client.auth().client_credentials_token().await.unwrap();
    let jwt = assertion_of(&last_on(&server, "/token").await, "client_credentials");
    verify(
        &jwt,
        &rsa_public(),
        Algorithm::RS256,
        None,
        "https://kc-public.example/realms/mesh",
    );
    client.admin().get_realm().await.unwrap();
    let jwt = assertion_of(&last_on(&server, "/token").await, "admin grant");
    verify(
        &jwt,
        &rsa_public(),
        Algorithm::RS256,
        None,
        "https://kc-public.example/realms/mesh",
    );
}

/// T6 — ES256 (P-256) and PS256 assertions verify with the matching public key; `kid` appears iff set.
#[tokio::test]
async fn private_key_jwt_es256_and_ps256_assertions_verify() {
    let server = idp(300).await;
    let ec_public = DecodingKey::from_ec_pem(fixture("ec-p256-pub.pem").as_bytes()).unwrap();
    let cases = [
        (
            PrivateKeyJwt::new(&fixture("ec-p256.pem"), Some("ES256"), None).unwrap(),
            Algorithm::ES256,
            None,
            &ec_public,
        ),
        (
            PrivateKeyJwt::new(&fixture("ec-p256.pem"), Some("ES256"), Some("ec-kid")).unwrap(),
            Algorithm::ES256,
            Some("ec-kid"),
            &ec_public,
        ),
        (
            rsa_key(Some("PS256"), None),
            Algorithm::PS256,
            None,
            &rsa_public(),
        ),
        (
            rsa_key(Some("RS512"), Some("r")),
            Algorithm::RS512,
            Some("r"),
            &rsa_public(),
        ),
    ];
    for (key, alg, kid, public) in cases {
        let client = client(&server, key);
        client.auth().client_credentials_token().await.unwrap();
        let jwt = assertion_of(&last_on(&server, "/token").await, "client_credentials");
        verify(&jwt, public, alg, kid, &issuer(&server));
    }
    // ES384 signs too (no public-key fixture — the header is what this pins).
    let client = client(
        &server,
        PrivateKeyJwt::new(&fixture("ec-p384.pem"), Some("ES384"), None).unwrap(),
    );
    client.auth().client_credentials_token().await.unwrap();
    let jwt = assertion_of(&last_on(&server, "/token").await, "client_credentials");
    assert_eq!(decode_header(&jwt).unwrap().alg, Algorithm::ES384);
}

fn config_error(result: Result<PrivateKeyJwt, KeycloakError>) -> String {
    match result {
        Err(KeycloakError::Config(message)) => message,
        Err(other) => panic!("expected Config, got {other:?}"),
        Ok(key) => panic!("expected a refusal, got {key:?}"),
    }
}

const ALG_RULE: &str = "private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384";
const PKCS8_RULE: &str = "private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)";

/// T4 rule 1 — the allowlist is exact and case-sensitive. ES512 is not on it (all nine SDKs), with a P-521 key too.
#[test]
fn private_key_jwt_rule_1_unsupported_algorithm() {
    let pem = fixture("rsa2048.pem");
    for alg in ["HS256", "rs256", "none", "", "EdDSA", "RS256 ", "ES512"] {
        assert_eq!(
            config_error(PrivateKeyJwt::new(&pem, Some(alg), None)),
            ALG_RULE,
            "{alg:?}"
        );
    }
    assert_eq!(
        config_error(PrivateKeyJwt::new(
            &fixture("ec-p521.pem"),
            Some("ES512"),
            None
        )),
        ALG_RULE
    );
}

/// T4 rule 2 — only an unencrypted PKCS#8 private key; the message never echoes the input.
#[test]
fn private_key_jwt_rule_2_not_pkcs8() {
    let cert = std::fs::read_to_string(format!(
        "{}/tests/fixtures/tls/client.pem",
        env!("CARGO_MANIFEST_DIR")
    ))
    .unwrap();
    let truncated: String = fixture("rsa2048.pem")
        .lines()
        .take(4)
        .collect::<Vec<_>>()
        .join("\n");
    let good = fixture("rsa2048.pem");
    let cases = [
        ("PKCS#1", fixture("rsa2048-pkcs1.pem")),
        ("encrypted PKCS#8", fixture("rsa2048-encrypted.pem")),
        ("public key", fixture("rsa2048-pub.pem")),
        ("EC public key", fixture("ec-p256-pub.pem")),
        ("certificate", cert),
        (
            "SEC1",
            "-----BEGIN EC PRIVATE KEY-----\nAAAA\n-----END EC PRIVATE KEY-----\n".into(),
        ),
        ("garbage", "GARBAGE-PEM-CANARY".into()),
        ("empty", String::new()),
        ("truncated", truncated),
        (
            "label without a key",
            "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n".into(),
        ),
        ("text before the block", format!("key:\n{good}")),
        ("text after the block", format!("{good}trailer\n")),
        ("two blocks", format!("{good}{good}")),
        (
            "the key after a certificate",
            format!("{}{good}", fixture("rsa2048-pub.pem")),
        ),
    ];
    for (name, pem) in cases {
        let message = config_error(PrivateKeyJwt::new(&pem, None, None));
        assert_eq!(message, PKCS8_RULE, "{name}");
    }
}

/// T4 rule 3 — the key family must fit the algorithm.
#[test]
fn private_key_jwt_rule_3_key_does_not_match_algorithm() {
    let cases = [
        ("ec-p256.pem", "RS256"),
        ("ec-p256.pem", "PS512"),
        ("rsa2048.pem", "ES256"),
        ("ec-p384.pem", "ES256"),
        ("ec-p256.pem", "ES384"),
        ("ec-p521.pem", "ES256"),
        ("ec-p521.pem", "ES384"),
        ("ec-p521.pem", "RS256"),
    ];
    for (file, alg) in cases {
        assert_eq!(
            config_error(PrivateKeyJwt::new(&fixture(file), Some(alg), None)),
            format!("private_key_jwt key does not match algorithm {alg}"),
            "{file} {alg}"
        );
    }
    // The default algorithm is RS256.
    assert_eq!(
        config_error(PrivateKeyJwt::new(&fixture("ec-p256.pem"), None, None)),
        "private_key_jwt key does not match algorithm RS256"
    );
}

/// T4 rule 4 — RSA modulus ≥ 2048 bits.
#[test]
fn private_key_jwt_rule_4_rsa_key_too_small() {
    for alg in [None, Some("PS256")] {
        assert_eq!(
            config_error(PrivateKeyJwt::new(&fixture("rsa1024.pem"), alg, None)),
            "private_key_jwt RSA key must be at least 2048 bits"
        );
    }
}

/// T4 rule 5 — a given key id must not be empty.
#[test]
fn private_key_jwt_rule_5_empty_key_id() {
    assert_eq!(
        config_error(PrivateKeyJwt::new(&fixture("rsa2048.pem"), None, Some(""))),
        "private_key_jwt key_id must not be empty"
    );
}

/// T4 order — a value breaking several rules gets the first rule's message.
#[test]
fn private_key_jwt_rule_order() {
    // 1 before 2: unsupported algorithm and garbage PEM.
    assert_eq!(
        config_error(PrivateKeyJwt::new("garbage", Some("HS256"), Some(""))),
        ALG_RULE
    );
    // 2 before 3 · 5.
    assert_eq!(
        config_error(PrivateKeyJwt::new(
            &fixture("rsa2048-pkcs1.pem"),
            Some("ES256"),
            Some("")
        )),
        PKCS8_RULE
    );
    // 3 before 4 · 5: a 1024-bit RSA key for ES256.
    assert_eq!(
        config_error(PrivateKeyJwt::new(
            &fixture("rsa1024.pem"),
            Some("ES256"),
            Some("")
        )),
        "private_key_jwt key does not match algorithm ES256"
    );
    // 4 before 5.
    assert_eq!(
        config_error(PrivateKeyJwt::new(&fixture("rsa1024.pem"), None, Some(""))),
        "private_key_jwt RSA key must be at least 2048 bits"
    );
}

/// T4 — every allowed algorithm the SDK signs accepts its key family.
#[test]
fn private_key_jwt_accepts_each_signable_algorithm() {
    for alg in ["RS256", "RS384", "RS512", "PS256", "PS384", "PS512"] {
        assert!(
            PrivateKeyJwt::new(&fixture("rsa2048.pem"), Some(alg), None).is_ok(),
            "{alg}"
        );
    }
    assert!(PrivateKeyJwt::new(&fixture("ec-p256.pem"), Some("ES256"), Some("k")).is_ok());
    assert!(PrivateKeyJwt::new(&fixture("ec-p384.pem"), Some("ES384"), None).is_ok());
    // CRLF line endings (a PEM saved on Windows) are the same key.
    let crlf = fixture("rsa2048.pem").replace('\n', "\r\n");
    assert!(PrivateKeyJwt::new(&crlf, None, None).is_ok());
    // Whitespace around the one block is trimmed.
    let padded = format!(" \t\r\n{}\n\n", fixture("rsa2048.pem").trim());
    assert!(PrivateKeyJwt::new(&padded, None, None).is_ok());
}

/// T4 — a secret (an empty one too) with private_key_jwt is refused at `build`, never quoting the secret.
#[test]
fn private_key_jwt_with_a_client_secret_is_a_config_error() {
    const CANARY: &str = "PRIVATE-KEY-JWT-SECRET-CANARY";
    for secret in [CANARY, ""] {
        let cfg = KeycloakConfig::new("https://kc.example", REALM, CLIENT_ID)
            .unwrap()
            .with_client_secret(secret);
        let err = KeycloakClient::builder(cfg)
            .client_authentication(ClientAuthentication::PrivateKeyJwt(rsa_key(None, None)))
            .build()
            .err()
            .expect("a secret with private_key_jwt must be refused");
        match &err {
            KeycloakError::Config(msg) => assert_eq!(
                msg,
                "client_secret must not be set when client authentication is private_key_jwt"
            ),
            other => panic!("expected Config, got {other:?}"),
        }
        for shown in [format!("{err}"), format!("{err:?}"), format!("{err:#?}")] {
            assert!(!shown.contains(CANARY), "the secret leaked: {shown}");
        }
    }
}

/// T5 — the method is shown, the key never is: `PrivateKeyJwt`, `ClientAuthentication`, the builder, and the errors of
/// a refused key.
#[test]
fn private_key_jwt_masking() {
    let canary = rsa_body_canary();
    let key = rsa_key(Some("PS256"), Some("kid-1"));
    let mode = ClientAuthentication::PrivateKeyJwt(key.clone());
    assert_eq!(mode.method(), "private_key_jwt");
    let cfg = KeycloakConfig::new("https://kc.example", REALM, CLIENT_ID).unwrap();
    let builder = KeycloakClient::builder(cfg).client_authentication(mode.clone());
    let shown = [
        format!("{key:?}"),
        format!("{key:#?}"),
        format!("{mode:?}"),
        format!("{mode:#?}"),
        format!("{builder:?}"),
        format!("{builder:#?}"),
    ];
    for s in &shown {
        assert!(s.contains("private_key_jwt"), "{s}");
        assert!(s.contains("PS256") && s.contains("kid-1"), "{s}");
        for piece in canary.as_bytes().chunks(8) {
            let piece = std::str::from_utf8(piece).unwrap();
            assert!(!s.contains(piece), "a piece of the key leaked: {s}");
        }
    }
    assert_eq!(
        format!("{key:?}"),
        r#"PrivateKeyJwt { method: "private_key_jwt", algorithm: "PS256", key_id: Some("kid-1"), .. }"#
    );
    // A refused key — the 1024-bit one, and a PKCS#1 key with the body of the real one — is not echoed.
    let pkcs1 = fixture("rsa2048-pkcs1.pem");
    let pkcs1_piece = pkcs1.lines().nth(5).unwrap().to_string();
    for (pem, piece) in [
        (pkcs1.clone(), pkcs1_piece),
        (
            fixture("rsa1024.pem"),
            fixture("rsa1024.pem").lines().nth(3).unwrap().to_string(),
        ),
    ] {
        let err = PrivateKeyJwt::new(&pem, None, None).unwrap_err();
        for s in [format!("{err}"), format!("{err:?}"), format!("{err:#?}")] {
            assert!(!s.contains(&piece[..16]), "the refused key leaked: {s}");
        }
    }
}
