//! Introspection and the admin self-grant follow the token-endpoint Content-Type rule (`tests/token_content_type.rs`).
//!
//! Measured on main 7d942fe2: introspection refused a `text/plain` or `text/html` 200 with oauth2 5.0's own words
//! (`… unexpected response Content-Type …`) and took a 200 with no `Content-Type` as a result — oauth2 checks the label
//! only when the header is there (`check_response_body`). The rule, the same cells in every lane:
//!
//! - I1 — a status other than 200 carries the JSON-object body's `error` under the OAuth-code rule (`oauth_error_code`,
//!   sent secrets = client secret + the token being introspected) whatever the `Content-Type`, no header included.
//! - I2 — a 200 whose body is a JSON object with an `error` that is not null or `""` fails like the 400 carrying it.
//! - I3 — any other 200 is a result only when its media type (the text before the first `;`, SP/HTAB trimmed, ASCII case
//!   ignored) is exactly `application/json`, a missing header refused: `KeycloakError::Auth` with no code, its message
//!   ending in `introspection response Content-Type is not application/json` — the received value is never echoed.
//!
//! The admin self-grant is the token rule; a refused grant sends no admin request.

use keycloak_sdk::{KeycloakClient, KeycloakConfig, KeycloakError};
use wiremock::matchers::{method, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

const INTROSPECTION_SUFFIX: &str = "introspection response Content-Type is not application/json";
const TOKEN_SUFFIX: &str = "token response Content-Type is not application/json";
const ERR: &[u8] = br#"{"error":"invalid_client","error_description":"x"}"#;
const ACTIVE: &[u8] = br#"{"active":true,"sub":"u1"}"#;
/// Code-shaped, so only the overlap with the secret the request sent keeps it out of `oauth_error`.
const SECRET: &str = "zebrasecretjk";
const ECHO: &[u8] = br#"{"error":"zebrasecretjk"}"#;
const CODE_ONLY: &[u8] = br#"{"error":"invalid_client"}"#;
const TOKEN: &[u8] = br#"{"access_token":"eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln","token_type":"Bearer","expires_in":300}"#;

/// (cell, status, `Content-Type` — `None` sends no header, body, want: `"ok"` a success, `"invalid_client"` the code the
/// `Auth` error carries, `"suffix"` an `Auth` error with no code and the suffix, `"withheld"` an `Auth` error with no code
/// whose renderings never show [`SECRET`]).
type Cell = (
    &'static str,
    u16,
    Option<&'static str>,
    &'static [u8],
    &'static str,
);

/// The bodies of the batch r cells (R3 · R4 · R5): the Content-Type is judged before the body, so a 200 that is not
/// `application/json` is refused for it whatever its body; the media type is trimmed of SP and HTAB alone.
const ACTIVE_NOT_UTF8: &[u8] = b"{\"active\":true,\"sub\":\"u1\",\"x\":\"\xC3\x28\"}";
const ACTIVE_SURROGATE: &[u8] = br#"{"active":true,"sub":"u1","x":"\ud800"}"#;
const ACTIVE_REPEATED: &[u8] = br#"{"active":true,"sub":"u1","o":{"a":1,"a":2}}"#;
const TOKEN_NOT_UTF8: &[u8] =
    b"{\"access_token\":\"t\",\"token_type\":\"Bearer\",\"expires_in\":300,\"x\":\"\xC3\x28\"}";

#[rustfmt::skip]
const INTROSPECTION_CELLS: &[Cell] = &[
    ("a1",  400, Some("application/json"),                    ERR,                   "invalid_client"),
    ("a2",  400, Some("text/plain"),                          ERR,                   "invalid_client"),
    ("a3",  400, None,                                        ERR,                   "invalid_client"),
    ("a4",  401, Some("text/plain"),                          ERR,                   "invalid_client"),
    ("b2",  201, Some("text/plain"),                          ERR,                   "invalid_client"),
    ("c1",  503, Some("text/plain"),                          ERR,                   "invalid_client"),
    ("d1",  200, Some("text/plain"),                          ERR,                   "invalid_client"),
    ("d0",  200, Some("application/json"),                    ACTIVE,                "ok"),
    ("d3",  200, Some("application/json; charset=utf-8"),     ACTIVE,                "ok"),
    ("d8",  200, Some("APPLICATION/JSON"),                    ACTIVE,                "ok"),
    ("d2",  200, Some("text/plain"),                          ACTIVE,                "suffix"),
    ("d7",  200, Some("text/html"),                           ACTIVE,                "suffix"),
    ("d4",  200, None,                                        ACTIVE,                "suffix"),
    ("d9",  200, Some("application/jsonx"),                   ACTIVE,                "suffix"),
    ("d10", 200, Some("text/plain;charset=application/json"), ACTIVE,                "suffix"),
    ("d5",  200, Some("text/plain"),                          b"error=invalid_client", "suffix"),
    ("d6",  200, Some("application/x-www-form-urlencoded"),   b"active=true&sub=u1", "suffix"),
    ("e4",  400, Some("text/plain"),                          ECHO,                  "withheld"),
    ("e2",  200, Some("text/plain"),                          ECHO,                  "withheld"),
    // Batch r — all controls here (main's introspection rule was already body-blind and SP/HTAB-only).
    ("s7",  200, Some("text/plain"),                          b"not json",           "suffix"),
    ("s9",  200, Some("application/json\u{a0}"),              ACTIVE,                "suffix"),
    ("s9c", 200, Some("application/json \t; charset=utf-8"),  ACTIVE,                "ok"),
    ("z1",  200, Some("text/plain"),                          ACTIVE_NOT_UTF8,       "suffix"),
    ("z1s", 200, Some("text/plain"),                          ACTIVE_SURROGATE,      "suffix"),
    ("z2",  200, Some("text/plain"),                          ACTIVE_REPEATED,       "suffix"),
];

#[rustfmt::skip]
const ADMIN_CELLS: &[Cell] = &[
    ("g0", 200, Some("application/json"),                    TOKEN,     "ok"),
    ("g3", 200, Some("application/json; charset=utf-8"),     TOKEN,     "ok"),
    ("g1", 200, Some("text/plain"),                          TOKEN,     "suffix"),
    ("g2", 200, None,                                        TOKEN,     "suffix"),
    ("g4", 200, Some("text/html"),                           TOKEN,     "suffix"),
    ("g5", 200, Some("text/plain"),                          CODE_ONLY, "invalid_client"),
    ("g6", 400, Some("text/plain"),                          CODE_ONLY, "invalid_client"),
    ("g7", 200, Some("text/plain"),                          ECHO,      "withheld"),
    ("g8", 200, Some("text/plain;charset=application/json"), TOKEN,     "suffix"),
    // Batch r — main ended g9 · g10 with `token response: error decoding response body` (the provider decoded before it
    // looked at the label); g11 is a control.
    ("g9",  200, Some("text/plain"),                         b"not json",    "suffix"),
    ("g10", 200, Some("text/plain"),                         TOKEN_NOT_UTF8, "suffix"),
    ("g11", 200, Some("application/json\u{a0}"),             TOKEN,          "suffix"),
];

fn answer(status: u16, content_type: Option<&str>, body: &'static [u8]) -> ResponseTemplate {
    let answer = ResponseTemplate::new(status);
    // `set_body_bytes` sends no `Content-Type`; `set_body_raw` sends exactly the one given.
    match content_type {
        Some(ct) => answer.set_body_raw(body, ct),
        None => answer.set_body_bytes(body),
    }
}

fn config(server: &MockServer) -> KeycloakConfig {
    KeycloakConfig::new(server.uri(), "r", "c")
        .expect("config")
        .with_client_secret(SECRET)
}

/// What a failure came to against `want` — `None` when it matches.
fn failure_mismatch(
    want: &str,
    suffix: &str,
    content_type: Option<&str>,
    e: &KeycloakError,
) -> Option<String> {
    let KeycloakError::Auth {
        message,
        oauth_error,
    } = e
    else {
        return Some(format!("not Auth: {e:?}"));
    };
    let fits = match want {
        "suffix" => {
            oauth_error.is_none()
                && message.ends_with(suffix)
                && !message.contains("text/plain")
                && content_type.is_none_or(|ct| !message.contains(ct))
        }
        "withheld" => {
            oauth_error.is_none()
                && !format!("{e}").contains(SECRET)
                && !format!("{e:?}").contains(SECRET)
        }
        code => oauth_error.as_deref() == Some(code),
    };
    (!fits).then(|| format!("{e:?}"))
}

#[tokio::test]
async fn introspection_content_type_cells() {
    let mut wrong = Vec::new();
    for &(cell, status, content_type, body, want) in INTROSPECTION_CELLS {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/r/protocol/openid-connect/token/introspect"))
            .respond_with(answer(status, content_type, body))
            .mount(&server)
            .await;
        let client = KeycloakClient::new(config(&server)).expect("client");
        let got = client.auth().introspect("tok").await;
        let mismatch = match (&got, want) {
            (Ok(r), "ok") if r.active => None,
            (Ok(r), _) => Some(format!("ok active={}", r.active)),
            (Err(e), "ok") => Some(format!("{e:?}")),
            (Err(e), want) => failure_mismatch(want, INTROSPECTION_SUFFIX, content_type, e),
        };
        if let Some(got) = mismatch {
            wrong.push(format!("{cell}: want {want:?}, got {got}"));
        }
    }
    assert!(
        wrong.is_empty(),
        "{} of {} cells:\n{}",
        wrong.len(),
        INTROSPECTION_CELLS.len(),
        wrong.join("\n")
    );
}

#[tokio::test]
async fn admin_grant_content_type_cells() {
    let mut wrong = Vec::new();
    for &(cell, status, content_type, body, want) in ADMIN_CELLS {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/r/protocol/openid-connect/token"))
            .respond_with(answer(status, content_type, body))
            .mount(&server)
            .await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/r/users"))
            .respond_with(ResponseTemplate::new(200).set_body_raw(&b"[]"[..], "application/json"))
            .mount(&server)
            .await;
        let client = KeycloakClient::new(config(&server)).expect("client");
        let got = client.admin().search_users(None, 0, 10).await;
        let admin_requests = server
            .received_requests()
            .await
            .expect("recording")
            .iter()
            .filter(|r| r.url.path().starts_with("/admin/"))
            .count();
        let mismatch = match (&got, want) {
            (Ok(users), "ok") if users.is_empty() && admin_requests == 1 => None,
            (Ok(users), _) => Some(format!(
                "ok {} users, {admin_requests} admin requests",
                users.len()
            )),
            (Err(e), "ok") => Some(format!("{e:?}")),
            (Err(_), _) if admin_requests != 0 => Some(format!("{admin_requests} admin requests")),
            (Err(e), want) => failure_mismatch(want, TOKEN_SUFFIX, content_type, e),
        };
        if let Some(got) = mismatch {
            wrong.push(format!("{cell}: want {want:?}, got {got}"));
        }
    }
    assert!(
        wrong.is_empty(),
        "{} of {} cells:\n{}",
        wrong.len(),
        ADMIN_CELLS.len(),
        wrong.join("\n")
    );
}
