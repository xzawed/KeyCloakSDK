//! A 200 token response is used only when it is labelled `application/json` (RFC 6749 §5.1).
//!
//! Measured on main 9b1b097d: `ClientCredentialsTokenProvider` decoded the body as JSON whatever its label, so a
//! `text/plain` or unlabelled 200 became a cached token, and the grants took an unlabelled one — oauth2 5.0 checks the
//! label only when the header is there (`check_response_body`). The rule, the same cells in every lane that posts to the
//! token endpoint:
//!
//! - C-T1 — an error status (201, 4xx, 5xx) whose body is a JSON object carries its `error` under the OAuth-code rule
//!   (`oauth_error_code`) whatever the `Content-Type`, no header included.
//! - C-T2 — a 200 whose body is a JSON object with an `error` that is not null or `""` fails like the 400 carrying it,
//!   whatever the `Content-Type`; it is judged before C-T3, so the code is carried.
//! - C-T3 — any other 200 succeeds only when its media type (the text before the first `;`, trimmed, ASCII case ignored)
//!   is exactly `application/json`; otherwise `KeycloakError::Auth` with no code, its message ending in
//!   `token response Content-Type is not application/json` — the received value is never echoed.
//!
//! Introspection is not this rule's. The admin facade's token is the provider's (a column here).

#![allow(deprecated)] // 폐기된 `new` 는 2.0 까지 지원한다 — `with_http_builder` 는 `http_builder_ctors.rs` 가 잰다

use keycloak_sdk::{
    AuthClient, ClientCredentialsTokenProvider, KeycloakClient, KeycloakConfig, KeycloakError,
    TokenProvider, reqwest,
};
use wiremock::matchers::method;
use wiremock::{Mock, MockServer, ResponseTemplate};

const SUFFIX: &str = "token response Content-Type is not application/json";
const ERR: &[u8] = br#"{"error":"invalid_grant","error_description":"x"}"#;
const TOK: &[u8] = br#"{"access_token":"t","token_type":"Bearer","expires_in":60}"#;
/// A usable token beside a member whose value is not UTF-8 (0xC3 0x28).
const TOK_NOT_UTF8: &[u8] =
    b"{\"access_token\":\"t\",\"token_type\":\"Bearer\",\"expires_in\":60,\"x\":\"\xC3\x28\"}";
/// A usable token beside a member holding an unpaired surrogate escape.
const TOK_SURROGATE: &[u8] =
    br#"{"access_token":"t","token_type":"Bearer","expires_in":60,"x":"\ud800"}"#;
/// A usable token beside an object that names a member twice.
const TOK_REPEATED: &[u8] =
    br#"{"access_token":"t","token_type":"Bearer","expires_in":60,"o":{"a":1,"a":2}}"#;
const VERIFIER: &str = "vvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvv";

/// (cell, status, `Content-Type` — `None` sends no header, body, want: `"ok"` a success, `"invalid_grant"` the code
/// the `Auth` error carries, `""` an `Auth` error with no code and the suffix).
///
/// Batch r: the Content-Type is judged before the body (R3/R4) — a 200 that is not `application/json` is refused for it
/// whatever its body. Main ended r7 · r7n · y1 on the grants with oauth2's own words (`Other error: unexpected response
/// Content-Type …` · `Failed to parse server response`) and on the provider with `error decoding response body`.
type Cell = (
    &'static str,
    u16,
    Option<&'static str>,
    &'static [u8],
    &'static str,
);

#[rustfmt::skip]
const CELLS: &[Cell] = &[
    ("a1 400 application/json ERR",                400, Some("application/json"),                ERR, "invalid_grant"),
    ("a2 400 text/plain ERR",                      400, Some("text/plain"),                      ERR, "invalid_grant"),
    ("a3 400 no header ERR",                       400, None,                                    ERR, "invalid_grant"),
    ("b2 201 text/plain ERR",                      201, Some("text/plain"),                      ERR, "invalid_grant"),
    ("c1 503 text/plain ERR",                      503, Some("text/plain"),                      ERR, "invalid_grant"),
    ("d1 200 text/plain ERR",                      200, Some("text/plain"),                      ERR, "invalid_grant"),
    ("d2 200 text/plain TOK",                      200, Some("text/plain"),                      TOK, ""),
    ("d3 200 application/json; charset=utf-8 TOK", 200, Some("application/json; charset=utf-8"), TOK, "ok"),
    ("d4 200 no header TOK",                       200, None,                                    TOK, ""),
    ("d0 200 application/json TOK",                200, Some("application/json"),                TOK, "ok"),
    ("r7 200 text/plain not json",                 200, Some("text/plain"),                      b"not json", ""),
    ("r7n 200 no header not json",                 200, None,                                    b"not json", ""),
    ("y1 200 text/plain not UTF-8",                200, Some("text/plain"),                      TOK_NOT_UTF8, ""),
    ("y1s 200 text/plain unpaired surrogate",      200, Some("text/plain"),                      TOK_SURROGATE, ""),
    ("y2 200 text/plain repeated name",            200, Some("text/plain"),                      TOK_REPEATED, ""),
    // R5: SP and HTAB alone are trimmed — U+00A0 is not (r9, a control: main refused it too).
    ("r9 200 application/json + U+00A0 TOK",       200, Some("application/json\u{a0}"),          TOK, ""),
    ("r9c 200 application/json SP HTAB ; TOK",     200, Some("application/json \t; charset=utf-8"), TOK, "ok"),
];

/// Every public call that posts to the token endpoint.
const PATHS: [&str; 6] = [
    "client_credentials_token",
    "refresh",
    "exchange_code",
    "exchange_code_with_redirect",
    "AuthClient as TokenProvider",
    "ClientCredentialsTokenProvider",
];

async fn run(path: &str, cfg: &KeycloakConfig) -> Result<String, KeycloakError> {
    let client = KeycloakClient::new(cfg.clone()).expect("client");
    let auth: &AuthClient = client.auth();
    match path {
        "client_credentials_token" => auth
            .client_credentials_token()
            .await
            .map(|t| t.access_token),
        "refresh" => auth.refresh("rt-sent").await.map(|t| t.access_token),
        "exchange_code" => auth
            .exchange_code("code-sent", VERIFIER, None)
            .await
            .map(|t| t.access_token),
        "exchange_code_with_redirect" => auth
            .exchange_code_with_redirect("code-sent", VERIFIER, "http://localhost/cb", None)
            .await
            .map(|t| t.access_token),
        "AuthClient as TokenProvider" => TokenProvider::access_token(auth).await,
        "ClientCredentialsTokenProvider" => {
            // As the SDK's own client: no redirects (registry rust-lowlevel-ctor-redirect-policy).
            let http = reqwest::Client::builder()
                .redirect(reqwest::redirect::Policy::none())
                .build()
                .expect("client");
            ClientCredentialsTokenProvider::new(cfg.clone(), http)
                .access_token()
                .await
        }
        other => unreachable!("{other}"),
    }
}

/// What the cell came to, in the `want` vocabulary — or a description of what it came to instead.
fn verdict(outcome: &Result<String, KeycloakError>) -> String {
    match outcome {
        Ok(token) if token == "t" => "ok".into(),
        Ok(token) => format!("ok with an unexpected token {token:?}"),
        Err(KeycloakError::Auth {
            oauth_error: Some(code),
            ..
        }) => code.clone(),
        Err(KeycloakError::Auth {
            message,
            oauth_error: None,
        }) if message.ends_with(SUFFIX) && !message.contains("text/plain") => String::new(),
        Err(other) => format!("{other:?}"),
    }
}

#[tokio::test]
async fn token_content_type_cells() {
    let mut wrong = Vec::new();
    for &(cell, status, content_type, body, want) in CELLS {
        for path in PATHS {
            let server = MockServer::start().await;
            let answer = ResponseTemplate::new(status);
            // `set_body_bytes` sends no `Content-Type`; `set_body_raw` sends exactly the one given.
            let answer = match content_type {
                Some(ct) => answer.set_body_raw(body, ct),
                None => answer.set_body_bytes(body),
            };
            Mock::given(method("POST"))
                .respond_with(answer)
                .mount(&server)
                .await;
            let cfg = KeycloakConfig::new(server.uri(), "r", "c")
                .expect("config")
                .with_client_secret("s3cr3t-value");
            let got = verdict(&run(path, &cfg).await);
            if got != want {
                wrong.push(format!("{path} · {cell}: want {want:?}, got {got:?}"));
            }
        }
    }
    assert!(
        wrong.is_empty(),
        "{} of {} cells:\n{}",
        wrong.len(),
        CELLS.len() * PATHS.len(),
        wrong.join("\n")
    );
}
