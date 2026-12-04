//! Repeated member name (batch r). A token or introspection body in which some JSON object — at any depth, inside arrays
//! too — names a member more than once cannot be used; names are compared after JSON unescaping (`"\u0061ctive"` is
//! `"active"`, RFC 7493 §2.3). The same name in two different objects is fine.
//!
//! - At 200 every lane refuses it: `KeycloakError::Auth`, no code, nothing in the body used (no token, no `active`, no
//!   admin request), the message ending `<token|introspection> response names a member more than once` and naming
//!   nothing from the body.
//! - At any other status the body carries no OAuth code — the status still decides the class and the message as it did.
//!   A body that is not UTF-8 or holds an unpaired surrogate escape cannot be used either, so it carries no code there too.
//!
//! Measured on main aa0a5339: serde's `duplicate field` refused a repeated `access_token` · `active` · `error` on the
//! grants and introspection with `Failed to parse server response`, but a repeat anywhere else was used (the token, the
//! `active`); the provider and admin's own grant used every 200 cell below (`serde_json::Value` keeps the last value); an
//! error status carried the code of a body that repeats a member beside a unique `error`, and on the provider the code of
//! the last of two `error`s; oauth2 skips an unknown member unread, so not UTF-8 or a lone surrogate escape there did not
//! withhold the code either.

use keycloak_sdk::{
    AuthClient, ClientCredentialsTokenProvider, KeycloakClient, KeycloakConfig, KeycloakError,
    TokenProvider, reqwest,
};
use wiremock::matchers::{method, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

const TOKEN_PATH: &str = "/realms/r/protocol/openid-connect/token";
const INTROSPECTION_PATH: &str = "/realms/r/protocol/openid-connect/token/introspect";
const ADMIN_PATH: &str = "/admin/realms/r/users/u1";
const SECRET: &str = "zebrasecretjk";
const VERIFIER: &str = "vvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvv";
const TOKEN_FIELDS: &str = r#""access_token":"JA","token_type":"Bearer","expires_in":60"#;
const INTROSPECTION_FIELDS: &str = r#""active":true,"sub":"u1""#;
/// Planted in the bodies — no rendering of an error may show one.
const PLANTED: [&str; 2] = ["zq9", "JB"];

/// What the token and introspection endpoints answer — raw bytes, never a serializer (it would drop the repeat).
#[derive(Clone)]
struct Answer {
    status: u16,
    token: Vec<u8>,
    introspection: Vec<u8>,
}

/// The same member text after the token fields and after the introspection fields.
fn both(status: u16, extra: &str) -> Answer {
    Answer {
        status,
        token: format!("{{{TOKEN_FIELDS}{extra}}}").into_bytes(),
        introspection: format!("{{{INTROSPECTION_FIELDS}{extra}}}").into_bytes(),
    }
}

/// One body for both endpoints.
fn same(status: u16, body: &[u8]) -> Answer {
    Answer {
        status,
        token: body.to_vec(),
        introspection: body.to_vec(),
    }
}

fn good() -> Answer {
    both(200, "")
}

/// Which reader a lane's answer goes through — it picks the lane's wording.
#[derive(Clone, Copy, PartialEq, Debug)]
enum Family {
    /// The grants (oauth2 through the SDK's capped client).
    Grant,
    Introspection,
    /// `ClientCredentialsTokenProvider` — the admin facade's own grant too.
    Provider,
}

/// Every lane that reads a token or introspection response.
const LANES: [(&str, Family); 8] = [
    ("client_credentials_token", Family::Grant),
    ("refresh", Family::Grant),
    ("exchange_code", Family::Grant),
    ("exchange_code_with_redirect", Family::Grant),
    ("AuthClient as TokenProvider", Family::Grant),
    ("introspect", Family::Introspection),
    ("ClientCredentialsTokenProvider", Family::Provider),
    ("admin", Family::Provider),
];

/// The whole message of a 200 refused for a repeated member name.
fn refused_message(family: Family) -> &'static str {
    match family {
        Family::Grant => "token request failed: token response names a member more than once",
        Family::Introspection => {
            "introspection request failed: introspection response names a member more than once"
        }
        Family::Provider => {
            "client-credentials failed: token response names a member more than once"
        }
    }
}

/// The lane's message for an error answer it reads as an OAuth error.
fn rejected_message(family: Family) -> &'static str {
    match family {
        Family::Grant => "token endpoint rejected",
        Family::Introspection => "introspection endpoint rejected",
        Family::Provider => "client-credentials failed",
    }
}

/// The lane's message for an answer its own parser could not read — unchanged by batch r.
fn unparsable_message(family: Family) -> &'static str {
    match family {
        Family::Grant => "token request failed: Failed to parse server response",
        Family::Introspection => "introspection request failed: Failed to parse server response",
        Family::Provider => "token response: error decoding response body",
    }
}

/// What a success hands back, as a string — the token, `active`, or the admin user's name.
async fn run(
    lane: &str,
    client: &KeycloakClient,
    cfg: &KeycloakConfig,
) -> Result<String, KeycloakError> {
    let auth: &AuthClient = client.auth();
    match lane {
        "client_credentials_token" => auth
            .client_credentials_token()
            .await
            .map(|t| t.access_token),
        "refresh" => auth.refresh("rt").await.map(|t| t.access_token),
        "exchange_code" => auth
            .exchange_code("code", VERIFIER, None)
            .await
            .map(|t| t.access_token),
        "exchange_code_with_redirect" => auth
            .exchange_code_with_redirect("code", VERIFIER, "http://localhost/cb", None)
            .await
            .map(|t| t.access_token),
        "AuthClient as TokenProvider" => TokenProvider::access_token(auth).await,
        "introspect" => auth.introspect("tok").await.map(|r| r.active.to_string()),
        "ClientCredentialsTokenProvider" => provider(cfg).access_token().await,
        "admin" => client
            .admin()
            .get_user("u1")
            .await
            .map(|u| u.username.map(|n| n.to_string()).unwrap_or_default()),
        other => unreachable!("{other}"),
    }
}

/// As the SDK's own client: no redirects (registry rust-lowlevel-ctor-redirect-policy).
fn provider(cfg: &KeycloakConfig) -> ClientCredentialsTokenProvider {
    let http = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .expect("client");
    ClientCredentialsTokenProvider::new(cfg.clone(), http)
}

/// What a lane's success hands back for [`good`] and the usable controls.
fn success_value(family: Family, lane: &str) -> &'static str {
    match (family, lane) {
        (_, "admin") => "alice",
        (Family::Introspection, _) => "true",
        _ => "JA",
    }
}

/// Mounts the token and introspection answers — `times` limits them to that many requests — and the admin user.
async fn mount(server: &MockServer, answer: &Answer, times: Option<u64>) {
    for (endpoint, body) in [
        (TOKEN_PATH, &answer.token),
        (INTROSPECTION_PATH, &answer.introspection),
    ] {
        let mock = Mock::given(method("POST"))
            .and(path(endpoint))
            .respond_with(
                ResponseTemplate::new(answer.status).set_body_raw(body.clone(), "application/json"),
            );
        match times {
            Some(n) => mock.up_to_n_times(n).mount(server).await,
            None => mock.mount(server).await,
        }
    }
}

async fn mount_admin(server: &MockServer) {
    Mock::given(method("GET"))
        .and(path(ADMIN_PATH))
        .respond_with(ResponseTemplate::new(200).set_body_raw(
            br#"{"id":"u1","username":"alice"}"#.to_vec(),
            "application/json",
        ))
        .mount(server)
        .await;
}

fn config(server: &MockServer) -> KeycloakConfig {
    KeycloakConfig::new(server.uri(), "r", "c")
        .expect("config")
        .with_client_secret(SECRET)
}

/// How many requests `server` saw whose path starts with `prefix`.
async fn requests(server: &MockServer, prefix: &str) -> usize {
    server
        .received_requests()
        .await
        .expect("recording")
        .iter()
        .filter(|r| r.url.path().starts_with(prefix))
        .count()
}

/// The lane's outcome on a new client against `answer`, and how many admin requests it sent.
async fn outcome(lane: &str, answer: &Answer) -> (Result<String, KeycloakError>, usize) {
    let server = MockServer::start().await;
    mount(&server, answer, None).await;
    mount_admin(&server).await;
    let cfg = config(&server);
    let client = KeycloakClient::new(cfg.clone()).expect("client");
    let got = run(lane, &client, &cfg).await;
    (got, requests(&server, "/admin/").await)
}

/// Every shape the error can take in a consumer's hands — down the source chain.
fn renderings(e: &KeycloakError) -> Vec<String> {
    let mut out = vec![e.to_string(), format!("{e:?}"), format!("{e:#?}")];
    let mut source = std::error::Error::source(e);
    while let Some(s) = source {
        out.push(s.to_string());
        out.push(format!("{s:?}"));
        source = s.source();
    }
    out
}

/// Whether `e` is an `Auth` error with no code and exactly `message`, showing nothing planted — `None` when it is.
fn mismatch(e: &KeycloakError, message: &str) -> Option<String> {
    let fits = matches!(e, KeycloakError::Auth { message: m, oauth_error: None } if m == message)
        && renderings(e)
            .iter()
            .all(|text| PLANTED.iter().all(|planted| !text.contains(planted)));
    (!fits).then(|| format!("want Auth {message:?} with no code, got {e:?}"))
}

/// The 200 cells every lane must refuse — the member text after the lane's own fields.
fn refused_at_200() -> Vec<(&'static str, Answer)> {
    vec![
        (
            "a top-level name twice",
            both(200, r#","zq9name":"zq9value1","zq9name":"zq9value2""#),
        ),
        (
            "a name twice in a nested object",
            both(200, r#","o":{"zq9name":1,"zq9name":2}"#),
        ),
        (
            "a name twice in an object inside an array",
            both(200, r#","q":[{"a":1},{"zq9name":1,"zq9name":2}]"#),
        ),
        (
            "a name twice deep in arrays",
            both(200, r#","q":[[{"r":{"zq9name":[1],"zq9name":[2]}}]]"#),
        ),
        (
            "a name and its escaped twin",
            both(200, r#","zq9name":1,"\u007aq9name":2"#),
        ),
        (
            "the lane's own member, the second escaped",
            Answer {
                status: 200,
                token: format!(r#"{{{TOKEN_FIELDS},"\u0061ccess_token":"JB"}}"#).into_bytes(),
                introspection: br#"{"active":false,"sub":"u1","\u0061ctive":true}"#.to_vec(),
            },
        ),
        (
            "the lane's own member twice",
            Answer {
                status: 200,
                token: format!(r#"{{{TOKEN_FIELDS},"access_token":"JB"}}"#).into_bytes(),
                introspection: br#"{"active":false,"sub":"u1","active":true}"#.to_vec(),
            },
        ),
        (
            "`error` twice, a code then \"\"",
            both(200, r#","error":"invalid_grant","error":"""#),
        ),
        (
            "`error` twice, \"\" then a code",
            both(200, r#","error":"","error":"invalid_grant""#),
        ),
        (
            "`error` and its escaped twin",
            both(200, r#","error":"","\u0065rror":"invalid_grant""#),
        ),
    ]
}

#[tokio::test]
async fn repeated_member_name_at_200_is_refused_on_every_lane() {
    let mut wrong = Vec::new();
    let cells = refused_at_200();
    for (lane, family) in LANES {
        for (cell, answer) in &cells {
            let (got, admin_requests) = outcome(lane, answer).await;
            let why = match &got {
                Ok(value) => Some(format!("used the body: {value:?}")),
                Err(e) => mismatch(e, refused_message(family)),
            };
            if let Some(why) = why {
                wrong.push(format!("{lane} · {cell}: {why}"));
            }
            if admin_requests != 0 {
                wrong.push(format!("{lane} · {cell}: {admin_requests} admin requests"));
            }
        }
    }
    // A cell can add two lines (its verdict and its admin requests), so the count is of lines, not cells.
    assert!(
        wrong.is_empty(),
        "{} wrong in {} cells:\n{}",
        wrong.len(),
        LANES.len() * cells.len(),
        wrong.join("\n")
    );
}

/// Controls — passed on main too: a repeat that is not a repeated member name in one object is used.
#[tokio::test]
async fn repeated_member_name_controls_at_200_are_used_on_every_lane() {
    let cells = [
        (
            "names repeated only across different objects",
            both(200, r#","p":{"a":1},"q":[{"a":2},{"a":3}]"#),
        ),
        (
            "a name inside an object of the same name",
            both(200, r#","a":{"a":1}"#),
        ),
        (
            "names that differ only in case",
            both(200, r#","zq9name":1,"ZQ9NAME":2"#),
        ),
        ("the same value twice", both(200, r#","x":"a","y":"a""#)),
        (
            "a repeat inside a string value",
            both(200, r#","x":"{\"a\":1,\"a\":2}""#),
        ),
        (
            "an escaped quote and an escaped backslash in two names",
            both(200, r#","a\"b":1,"a\\b":2"#),
        ),
        ("an empty object and array", both(200, r#","e":{},"f":[]"#)),
    ];
    let mut wrong = Vec::new();
    for (lane, family) in LANES {
        for (cell, answer) in &cells {
            let (got, _) = outcome(lane, answer).await;
            let want = success_value(family, lane);
            match &got {
                Ok(value) if value == want => {}
                other => wrong.push(format!("{lane} · {cell}: want {want:?}, got {other:?}")),
            }
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

/// The provider caches no refused answer: the next call asks the IdP again and takes a usable 200 — and admin's own
/// grant sends no admin request until it has one.
#[tokio::test]
async fn repeated_member_name_refusal_caches_nothing() {
    let bad = both(200, r#","access_token":"JB""#);
    // The provider.
    let server = MockServer::start().await;
    mount(&server, &bad, Some(1)).await;
    mount(&server, &good(), None).await;
    let p = provider(&config(&server));
    let first = p.access_token().await;
    assert!(
        first
            .as_ref()
            .is_err_and(|e| mismatch(e, refused_message(Family::Provider)).is_none()),
        "{first:?}"
    );
    assert_eq!(p.access_token().await.expect("a usable 200"), "JA");
    assert_eq!(requests(&server, TOKEN_PATH).await, 2);
    // Admin's own grant.
    let server = MockServer::start().await;
    mount(&server, &bad, Some(1)).await;
    mount(&server, &good(), None).await;
    mount_admin(&server).await;
    let client = KeycloakClient::new(config(&server)).expect("client");
    let first = client.admin().get_user("u1").await;
    assert!(
        first
            .as_ref()
            .is_err_and(|e| mismatch(e, refused_message(Family::Provider)).is_none()),
        "{first:?}"
    );
    assert_eq!(requests(&server, "/admin/").await, 0);
    let user = client.admin().get_user("u1").await.expect("a usable 200");
    assert_eq!(
        user.username.map(|n| n.to_string()).as_deref(),
        Some("alice")
    );
    assert_eq!(requests(&server, "/admin/").await, 1);
}

/// How a lane reads an error-status body it cannot use — its message as before batch r.
#[derive(Clone, Copy)]
enum Reads {
    /// As an OAuth error ([`rejected_message`]) — the code is what batch r withholds.
    Rejected,
    /// Its own parser refuses it ([`unparsable_message`]) — no code before batch r either.
    Unparsable,
}

/// (cell, body, how the grants and introspection read it, how the provider reads it). oauth2's error type has three
/// fields and skips any other member unread; the provider decodes the whole body into a `serde_json::Value`, which
/// keeps the last of two `error`s.
fn unusable_error_bodies() -> Vec<(&'static str, Vec<u8>, Reads, Reads)> {
    use Reads::{Rejected, Unparsable};
    vec![
        (
            "`error` twice",
            br#"{"error":"invalid_grant","error":"temporarily_unavailable"}"#.to_vec(),
            Unparsable,
            Rejected,
        ),
        (
            "a unique `error` beside a repeated member",
            br#"{"error":"invalid_grant","zq9name":1,"zq9name":2}"#.to_vec(),
            Rejected,
            Rejected,
        ),
        (
            "a unique `error` beside a nested repeat",
            br#"{"error":"invalid_grant","p":[{"zq9name":1,"zq9name":2}]}"#.to_vec(),
            Rejected,
            Rejected,
        ),
        (
            "`error` beside its escaped twin",
            br#"{"error":"invalid_grant","\u0065rror":"temporarily_unavailable"}"#.to_vec(),
            Unparsable,
            Rejected,
        ),
        (
            "not UTF-8 in `error_description`",
            b"{\"error\":\"invalid_grant\",\"error_description\":\"\xC3\x28\"}".to_vec(),
            Unparsable,
            Unparsable,
        ),
        (
            "not UTF-8 in another member",
            b"{\"error\":\"invalid_grant\",\"zq9other\":\"\xFF\"}".to_vec(),
            Rejected,
            Unparsable,
        ),
        (
            "an unpaired surrogate escape in `error_description`",
            br#"{"error":"invalid_grant","error_description":"\ud800"}"#.to_vec(),
            Unparsable,
            Unparsable,
        ),
        (
            "an unpaired surrogate escape in another member",
            br#"{"error":"invalid_grant","zq9other":"\udc00"}"#.to_vec(),
            Rejected,
            Unparsable,
        ),
    ]
}

/// The control beside each error-status cell: a usable body that names the same members in different objects — its
/// code is carried.
const USABLE_ERROR_BODY: &[u8] = br#"{"error":"invalid_grant","p":{"a":1},"q":[{"a":2}]}"#;

#[tokio::test]
async fn repeated_member_name_error_status_carries_no_code_on_every_lane() {
    let mut wrong = Vec::new();
    let bodies = unusable_error_bodies();
    for status in [400, 401, 201, 503] {
        for (lane, family) in LANES {
            // The control: the lane reads this status as an OAuth error and carries its code.
            match outcome(lane, &same(status, USABLE_ERROR_BODY)).await {
                (
                    Err(KeycloakError::Auth {
                        message,
                        oauth_error: Some(code),
                    }),
                    0,
                ) if message == rejected_message(family) && code == "invalid_grant" => {}
                other => wrong.push(format!("{lane} · {status} control: got {other:?}")),
            }
            for (cell, body, oauth2_reads, provider_reads) in &bodies {
                let reads = if family == Family::Provider {
                    provider_reads
                } else {
                    oauth2_reads
                };
                let message = match reads {
                    Reads::Rejected => rejected_message(family),
                    Reads::Unparsable => unparsable_message(family),
                };
                let (got, admin_requests) = outcome(lane, &same(status, body)).await;
                let why = match &got {
                    Ok(value) => Some(format!("used the body: {value:?}")),
                    Err(e) => mismatch(e, message),
                };
                if let Some(why) = why {
                    wrong.push(format!("{lane} · {status} {cell}: {why}"));
                }
                if admin_requests != 0 {
                    wrong.push(format!(
                        "{lane} · {status} {cell}: {admin_requests} admin requests"
                    ));
                }
            }
        }
    }
    assert!(
        wrong.is_empty(),
        "{} wrong:\n{}",
        wrong.len(),
        wrong.join("\n")
    );
}
