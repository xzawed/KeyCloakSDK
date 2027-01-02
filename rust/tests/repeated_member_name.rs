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

#![allow(deprecated)] // 폐기된 `new` 는 2.0 까지 지원한다 — `with_http_builder` 는 `http_builder_ctors.rs` 가 잰다

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use keycloak_sdk::{
    AuthClient, ClientCredentialsTokenProvider, KeycloakClient, KeycloakConfig, KeycloakError,
    TokenProvider, reqwest,
};
use serde_json::json;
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
        // Only the id token cap cells drive it (X3) — the other cells' bodies carry no id_token.
        NONCE_LANE => auth
            .exchange_code("code", VERIFIER, Some(NONCE))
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
    mount_labelled(server, answer, times, JSON).await;
}

const JSON: &str = "application/json";

/// [`mount`] with both answers labelled `content_type`.
async fn mount_labelled(
    server: &MockServer,
    answer: &Answer,
    times: Option<u64>,
    content_type: &str,
) {
    mount_lines(server, answer, times, &[content_type]).await;
}

/// [`mount`] with both answers carrying one `Content-Type` field line per entry of `lines`, in order.
async fn mount_lines(server: &MockServer, answer: &Answer, times: Option<u64>, lines: &[&str]) {
    let lines: Vec<&[u8]> = lines.iter().map(|line| line.as_bytes()).collect();
    mount_raw_lines(server, answer, times, &lines).await;
}

/// [`mount_lines`] with each field line given as its bytes — sent as they are, obs-text (RFC 9110 §5.5) too.
async fn mount_raw_lines(
    server: &MockServer,
    answer: &Answer,
    times: Option<u64>,
    lines: &[&[u8]],
) {
    for (endpoint, body) in [
        (TOKEN_PATH, &answer.token),
        (INTROSPECTION_PATH, &answer.introspection),
    ] {
        // wiremock writes a non-empty `set_body_raw` mime over every `content-type` appended — so none, and the lines.
        let template = lines.iter().fold(
            ResponseTemplate::new(answer.status).set_body_raw(body.clone(), ""),
            |template, line| {
                template.append_header(
                    "content-type",
                    reqwest::header::HeaderValue::from_bytes(line).expect("field line"),
                )
            },
        );
        let mock = Mock::given(method("POST"))
            .and(path(endpoint))
            .respond_with(template);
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
    outcome_labelled(lane, answer, JSON).await
}

/// [`outcome`] with both answers labelled `content_type`.
async fn outcome_labelled(
    lane: &str,
    answer: &Answer,
    content_type: &str,
) -> (Result<String, KeycloakError>, usize) {
    outcome_lines(lane, answer, &[content_type]).await
}

/// [`outcome`] with both answers carrying one `Content-Type` field line per entry of `lines`.
async fn outcome_lines(
    lane: &str,
    answer: &Answer,
    lines: &[&str],
) -> (Result<String, KeycloakError>, usize) {
    let lines: Vec<&[u8]> = lines.iter().map(|line| line.as_bytes()).collect();
    outcome_raw_lines(lane, answer, &lines).await
}

/// [`outcome_lines`] with each field line given as its bytes ([`mount_raw_lines`]).
async fn outcome_raw_lines(
    lane: &str,
    answer: &Answer,
    lines: &[&[u8]],
) -> (Result<String, KeycloakError>, usize) {
    let server = MockServer::start().await;
    mount_raw_lines(&server, answer, None, lines).await;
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

// Leading BOM (batch s N1–N4). A body whose first three bytes are EF BB BF cannot be used — after not UTF-8, before an
// unpaired surrogate escape and a repeated name. Pin only: serde_json takes no BOM, so on main 1b6ac8b8 every lane
// already refused these cells with its not-JSON wording and carried no code (measured before these tests were added).

/// UTF-8's byte order mark, from its bytes.
const BOM: [u8; 3] = [0xEF, 0xBB, 0xBF];

/// `body` behind a leading BOM.
fn bom(body: &[u8]) -> Vec<u8> {
    [&BOM[..], body].concat()
}

/// Both bodies of `answer` behind a leading BOM.
fn behind_bom(answer: Answer) -> Answer {
    Answer {
        status: answer.status,
        token: bom(&answer.token),
        introspection: bom(&answer.introspection),
    }
}

/// A 200 `application/json` body that is not JSON — its refusal is the lane's not-JSON verdict.
fn not_json() -> Answer {
    same(200, br#"{"access_token":"#)
}

/// The lane's message for a 200 labelled anything but `application/json`.
fn content_type_message(family: Family) -> &'static str {
    match family {
        Family::Grant => {
            "token request failed: token response Content-Type is not application/json"
        }
        Family::Introspection => {
            "introspection request failed: introspection response Content-Type is not application/json"
        }
        Family::Provider => {
            "client-credentials failed: token response Content-Type is not application/json"
        }
    }
}

/// L1 · L2: a 200 `application/json` body behind a BOM is refused as one that is not JSON — whatever follows it, a
/// repeated name or an `error` too — with no code and no admin request.
#[tokio::test]
async fn leading_bom_at_200_json_is_refused_as_not_json_on_every_lane() {
    let cells = [
        ("a leading BOM before a usable body", behind_bom(good())),
        (
            "a leading BOM before a body naming a member twice",
            behind_bom(both(200, r#","zq9name":"zq9value1","zq9name":"zq9value2""#)),
        ),
        (
            "a leading BOM before a body carrying `error`",
            behind_bom(both(200, r#","error":"invalid_grant""#)),
        ),
    ];
    let mut wrong = Vec::new();
    for (lane, family) in LANES {
        // The control: the lane's refusal of a body that is not JSON — the verdict the BOM cells must equal.
        match outcome(lane, &not_json()).await {
            (Err(e), 0) if mismatch(&e, unparsable_message(family)).is_none() => {}
            other => wrong.push(format!("{lane} · not-JSON control: got {other:?}")),
        }
        for (cell, answer) in &cells {
            let (got, admin_requests) = outcome(lane, answer).await;
            let why = match &got {
                Ok(value) => Some(format!("used the body: {value:?}")),
                Err(e) => mismatch(e, unparsable_message(family)),
            };
            if let Some(why) = why {
                wrong.push(format!("{lane} · {cell}: {why}"));
            }
            if admin_requests != 0 {
                wrong.push(format!("{lane} · {cell}: {admin_requests} admin requests"));
            }
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

/// Control: a BOM that is not at byte 0 — inside a string value — is not a leading BOM, and the body is used.
#[tokio::test]
async fn leading_bom_only_at_byte_0_counts_on_every_lane() {
    let inside = format!(r#","x":"{}""#, std::str::from_utf8(&BOM).expect("UTF-8"));
    let answer = both(200, &inside);
    let mut wrong = Vec::new();
    for (lane, family) in LANES {
        let want = success_value(family, lane);
        match outcome(lane, &answer).await {
            (Ok(value), _) if value == want => {}
            other => wrong.push(format!("{lane}: want {want:?}, got {other:?}")),
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

/// L3: at an error status a body behind a BOM carries no code — the lane's own parser refuses it, as it does a body
/// that is not UTF-8 ([`Reads::Unparsable`] on both readers).
#[tokio::test]
async fn leading_bom_error_status_carries_no_code_on_every_lane() {
    let body = bom(br#"{"error":"invalid_grant"}"#);
    let mut wrong = Vec::new();
    for status in [400, 401, 201, 503] {
        for (lane, family) in LANES {
            // The control: the same status with a usable body carries the code.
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
            match outcome(lane, &same(status, &body)).await {
                (Err(e), 0) if mismatch(&e, unparsable_message(family)).is_none() => {}
                other => wrong.push(format!("{lane} · {status} leading BOM: got {other:?}")),
            }
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

/// L4 · L5: a 200 labelled `text/plain` behind a BOM ends with the Content-Type (the `error` behind it is not used),
/// and a BOM before a byte that is not UTF-8 gets the lane's not-UTF-8 verdict — the same as that body without the BOM.
#[tokio::test]
async fn leading_bom_other_200s_keep_their_verdict_on_every_lane() {
    let error = bom(br#"{"error":"invalid_grant"}"#);
    let not_utf8 = |head: &str| [head.as_bytes(), &[0xFF], br#""}"#].concat();
    let bad = Answer {
        status: 200,
        token: not_utf8(&format!(r#"{{{TOKEN_FIELDS},"x":""#)),
        introspection: not_utf8(&format!(r#"{{{INTROSPECTION_FIELDS},"x":""#)),
    };
    let mut wrong = Vec::new();
    for (lane, family) in LANES {
        match outcome_labelled(lane, &same(200, &error), "text/plain").await {
            (Err(e), 0) if mismatch(&e, content_type_message(family)).is_none() => {}
            other => wrong.push(format!("{lane} · text/plain leading BOM: got {other:?}")),
        }
        // The control: the not-UTF-8 body without the BOM — the verdict the BOM cell must equal.
        match outcome(lane, &bad).await {
            (Err(e), 0) if mismatch(&e, unparsable_message(family)).is_none() => {}
            other => wrong.push(format!("{lane} · not-UTF-8 control: got {other:?}")),
        }
        match outcome(lane, &behind_bom(bad.clone())).await {
            (Err(e), 0) if mismatch(&e, unparsable_message(family)).is_none() => {}
            other => wrong.push(format!(
                "{lane} · leading BOM before not UTF-8: got {other:?}"
            )),
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

// Duplicate Content-Type (batch t C1). The media type a 200 is judged by is the Content-Type field's value as RFC 9110
// §5.3 combines it — every field line, in received order, joined with ", " — and a value holding a comma anywhere (inside
// a quoted-string too) is not application/json. On main f8b514c6 the lanes read the first line only (`headers().get`),
// so two lines whose first was `application/json` (D1 · D2 · D4 · D7) and one line with a comma behind a `;` (D8 · D9)
// were used — a token, `active`, an admin request.

/// Every lane C1 drives — the code exchange with an expected nonce too (the refusal comes before its id_token check).
fn duplicate_content_type_lanes() -> Vec<(&'static str, Family)> {
    LANES
        .into_iter()
        .chain([(NONCE_LANE, Family::Grant)])
        .collect()
}

/// 200 cells refused for their Content-Type — one field line per entry.
const DUPLICATE_CONTENT_TYPE_AT_200: [(&str, &[&str]); 8] = [
    (
        "D1 application/json twice",
        &["application/json", "application/json"],
    ),
    (
        "D2 application/json then text/plain",
        &["application/json", "text/plain"],
    ),
    (
        "D3 text/plain then application/json",
        &["text/plain", "application/json"],
    ),
    (
        "D4 application/json then application/json; charset=utf-8",
        &["application/json", "application/json; charset=utf-8"],
    ),
    (
        "D6 one line application/json, text/plain",
        &["application/json, text/plain"],
    ),
    (
        "D7 application/json; charset=utf-8 then text/plain",
        &["application/json; charset=utf-8", "text/plain"],
    ),
    (
        "D8 one line application/json; charset=utf-8, text/plain",
        &["application/json; charset=utf-8, text/plain"],
    ),
    (
        "D9 one line application/json; x=\"a,b\"",
        &[r#"application/json; x="a,b""#],
    ),
];

#[tokio::test]
async fn duplicate_content_type_at_200_is_refused_on_every_lane() {
    let mut wrong = Vec::new();
    let lanes = duplicate_content_type_lanes();
    for (lane, family) in &lanes {
        for (cell, lines) in DUPLICATE_CONTENT_TYPE_AT_200 {
            let (got, admin_requests) = outcome_lines(lane, &good(), lines).await;
            let why = match &got {
                Ok(value) => Some(format!("used the body: {value:?}")),
                Err(e) if renderings(e).iter().any(|t| t.contains("text/plain")) => {
                    Some(format!("shows the received value: {e:?}"))
                }
                Err(e) => mismatch(e, content_type_message(*family)),
            };
            if let Some(why) = why {
                wrong.push(format!("{lane} · {cell}: {why}"));
            }
            if admin_requests != 0 {
                wrong.push(format!("{lane} · {cell}: {admin_requests} admin requests"));
            }
        }
    }
    assert!(
        wrong.is_empty(),
        "{} wrong in {} cells:\n{}",
        wrong.len(),
        lanes.len() * DUPLICATE_CONTENT_TYPE_AT_200.len(),
        wrong.join("\n")
    );
}

/// The provider caches no answer refused for its Content-Type — the next call asks the IdP again — and admin's own grant
/// sends no admin request until it has a usable one.
#[tokio::test]
async fn duplicate_content_type_refusal_caches_nothing() {
    let lines: &[&str] = &["application/json; charset=utf-8", "text/plain"];
    // The provider.
    let server = MockServer::start().await;
    mount_lines(&server, &good(), Some(1), lines).await;
    mount(&server, &good(), None).await;
    let p = provider(&config(&server));
    let first = p.access_token().await;
    assert!(
        first
            .as_ref()
            .is_err_and(|e| mismatch(e, content_type_message(Family::Provider)).is_none()),
        "{first:?}"
    );
    assert_eq!(p.access_token().await.expect("a usable 200"), "JA");
    assert_eq!(requests(&server, TOKEN_PATH).await, 2);
    // Admin's own grant.
    let server = MockServer::start().await;
    mount_lines(&server, &good(), Some(1), &[r#"application/json; x="a,b""#]).await;
    mount(&server, &good(), None).await;
    mount_admin(&server).await;
    let client = KeycloakClient::new(config(&server)).expect("client");
    let first = client.admin().get_user("u1").await;
    assert!(
        first
            .as_ref()
            .is_err_and(|e| mismatch(e, content_type_message(Family::Provider)).is_none()),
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

/// Controls — one line without a comma: used on main and after.
#[tokio::test]
async fn duplicate_content_type_controls_one_line_is_used_on_every_lane() {
    let mut wrong = Vec::new();
    for (lane, family) in LANES {
        for line in [
            "application/json",
            "application/json; charset=utf-8",
            "Application/JSON",
            " application/json ",
        ] {
            let want = success_value(family, lane);
            match outcome_lines(lane, &good(), &[line]).await {
                (Ok(value), _) if value == want => {}
                other => wrong.push(format!("{lane} · {line:?}: want {want:?}, got {other:?}")),
            }
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

/// An OAuth `error` still counts at any Content-Type: a 400 with lines `text/plain` + `application/json` carries its
/// code, and a 200 with lines `application/json` + `text/plain` whose usable body names `error` fails like that 400.
#[tokio::test]
async fn duplicate_content_type_oauth_error_still_counts_on_every_lane() {
    let error = br#"{"error":"invalid_grant"}"#;
    let cells: [(&str, Answer, &[&str]); 2] = [
        (
            "400 text/plain + application/json",
            same(400, error),
            &["text/plain", "application/json"],
        ),
        (
            "200 application/json + text/plain carrying `error`",
            both(200, r#","error":"invalid_grant""#),
            &["application/json", "text/plain"],
        ),
    ];
    let mut wrong = Vec::new();
    for (lane, family) in duplicate_content_type_lanes() {
        for (cell, answer, lines) in &cells {
            match outcome_lines(lane, answer, lines).await {
                (
                    Err(KeycloakError::Auth {
                        message,
                        oauth_error: Some(code),
                    }),
                    0,
                ) if message == rejected_message(family) && code == "invalid_grant" => {}
                other => wrong.push(format!("{lane} · {cell}: got {other:?}")),
            }
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

// Obs-text in the Content-Type (batch u U1). A field line may carry a byte outside visible ASCII (obs-text, RFC 9110
// §5.5); the media type is still the text before the first `;` and parameters are not validated, so a 200 whose media
// type is application/json is used whatever byte a parameter holds — as the other eight SDKs do. On main 91e6f67a every
// lane refused `application/json; x=<0x80>` with its Content-Type wording (`HeaderValue::to_str` fails on obs-text).

/// U1: a parameter holding 0x80 — bare or in a quoted-string — is used; the control, 0x80 inside the media type itself,
/// is refused for its Content-Type on main and after, with no admin request.
/// Used cells: [`LANES`] only (the nonce lane needs an id_token, which [`good`] lacks); the control: all nine.
#[tokio::test]
async fn token_content_type_obs_text_parameter_is_used_on_every_lane() {
    const USED: [(&str, &[u8]); 2] = [
        ("application/json; x=<0x80>", b"application/json; x=\x80"),
        (
            "application/json; x=\"<0x80>\"",
            b"application/json; x=\"\x80\"",
        ),
    ];
    const CONTROL: &[u8] = b"application/json\x80";
    let mut wrong = Vec::new();
    for (lane, family) in LANES {
        let want = success_value(family, lane);
        for (cell, line) in USED {
            match outcome_raw_lines(lane, &good(), &[line]).await {
                (Ok(value), _) if value == want => {}
                other => wrong.push(format!("{lane} · {cell}: want {want:?}, got {other:?}")),
            }
        }
    }
    let lanes = duplicate_content_type_lanes();
    for (lane, family) in &lanes {
        let (got, admin_requests) = outcome_raw_lines(lane, &good(), &[CONTROL]).await;
        let why = match &got {
            Ok(value) => Some(format!("used the body: {value:?}")),
            Err(e) => mismatch(e, content_type_message(*family)),
        };
        if let Some(why) = why {
            wrong.push(format!("{lane} · control application/json<0x80>: {why}"));
        }
        if admin_requests != 0 {
            wrong.push(format!(
                "{lane} · control application/json<0x80>: {admin_requests} admin requests"
            ));
        }
    }
    assert!(
        wrong.is_empty(),
        "{} wrong in {} cells:\n{}",
        wrong.len(),
        LANES.len() * USED.len() + lanes.len(),
        wrong.join("\n")
    );
}

// Nul byte (batch t N — pins only). A token or introspection body holding a 0x00 byte cannot be used: at 200
// `application/json` it is refused with the lane's not-JSON wording (serde_json takes no 0x00 after the value, none
// unescaped in a string, and none between the tokens of a UTF-16 text), and at any other status it carries no code.
// Measured before these tests were added: main f8b514c6 already did both.

/// What a 0x00 cell does to a body that is otherwise usable.
type NulByteBody = fn(&[u8]) -> Vec<u8>;

/// The 0x00 cells.
fn nul_byte_bodies() -> [(&'static str, NulByteBody); 4] {
    [
        ("a 0x00 after the JSON value", |b| [b, &[0x00]].concat()),
        ("an unescaped 0x00 inside a string value", |b| {
            [&b[..b.len() - 1], b",\"x\":\"a\x00b\"}"].concat()
        }),
        ("UTF-16LE without a BOM", |b| {
            b.iter().flat_map(|&c| [c, 0x00]).collect()
        }),
        ("UTF-16BE without a BOM", |b| {
            b.iter().flat_map(|&c| [0x00, c]).collect()
        }),
    ]
}

#[tokio::test]
async fn nul_byte_at_200_json_is_refused_as_not_json_on_every_lane() {
    let mut wrong = Vec::new();
    for (lane, family) in LANES {
        // The control: the lane's refusal of a body that is not JSON — the verdict the 0x00 cells must equal.
        match outcome(lane, &not_json()).await {
            (Err(e), 0) if mismatch(&e, unparsable_message(family)).is_none() => {}
            other => wrong.push(format!("{lane} · not-JSON control: got {other:?}")),
        }
        for (cell, make) in nul_byte_bodies() {
            let answer = Answer {
                status: 200,
                token: make(&good().token),
                introspection: make(&good().introspection),
            };
            match outcome(lane, &answer).await {
                (Err(e), 0) if mismatch(&e, unparsable_message(family)).is_none() => {}
                other => wrong.push(format!("{lane} · {cell}: got {other:?}")),
            }
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

#[tokio::test]
async fn nul_byte_error_status_carries_no_code_on_every_lane() {
    let error = br#"{"error":"invalid_grant"}"#;
    let mut wrong = Vec::new();
    for status in [400, 401, 201, 503] {
        for (lane, family) in LANES {
            // The control: the same status with a usable body carries the code.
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
            for (cell, make) in nul_byte_bodies() {
                match outcome(lane, &same(status, &make(error))).await {
                    (Err(e), 0) if mismatch(&e, unparsable_message(family)).is_none() => {}
                    other => wrong.push(format!("{lane} · {status} {cell}: got {other:?}")),
                }
            }
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

// Id token cap (batch s E1). A usable 200 token response whose `id_token` is a string over 256,000 UTF-8 bytes is refused
// before anything decodes it — with or without an expected nonce, on every grant, the provider and admin's own grant.
// openidconnect deserialises (splits and base64url-decodes) the id_token of every grant, so on main the SDK's cap (the
// validator's) ran only after that, and only with a nonce; the provider did not look at the id_token at all.

const ID_TOKEN_CAP: usize = 256_000;
const ID_TOKEN_CAP_ENDING: &str = "token response id_token exceeds 256000 bytes";
/// The code exchange with an expected nonce — X3 only.
const NONCE_LANE: &str = "exchange_code with a nonce";
const NONCE: &str = "nonce-x3";

/// Every lane that reads a token response — introspection carries no id_token.
fn id_token_lanes() -> Vec<(&'static str, Family)> {
    LANES
        .into_iter()
        .filter(|(_, family)| *family != Family::Introspection)
        .collect()
}

/// The lane's whole message for an id_token over the cap.
fn id_token_cap_message(family: Family) -> String {
    let request = match family {
        Family::Provider => "client-credentials failed",
        _ => "token request failed",
    };
    format!("{request}: {ID_TOKEN_CAP_ENDING}")
}

fn b64url(value: &serde_json::Value) -> String {
    URL_SAFE_NO_PAD.encode(value.to_string())
}

/// An id_token of exactly `bytes` bytes shaped like a JWT with the claims openidconnect needs to deserialise one (and
/// `nonce` when given). Unsigned: the third segment is filler, of a length base64url can decode.
fn jwt_shaped(bytes: usize, nonce: Option<&str>) -> String {
    let head = b64url(&json!({"alg": "RS256", "typ": "JWT"}));
    let mut claims = json!({
        "iss": "http://idp.invalid/realms/r", "aud": "c", "sub": "u1", "iat": 1, "exp": 4_102_444_800u64,
    });
    if let Some(nonce) = nonce {
        claims["nonce"] = json!(nonce);
    }
    let mut pad = (bytes - 600) * 3 / 4;
    loop {
        claims["pad"] = json!("x".repeat(pad));
        let front = format!("{head}.{}.", b64url(&claims));
        let filler = bytes.saturating_sub(front.len());
        if front.len() + 64 <= bytes && filler % 4 != 1 {
            return format!("{front}{}", "A".repeat(filler));
        }
        pad -= 1;
    }
}

/// The token answer carrying `id_token` (and `extra` before it); introspection stays usable.
fn with_id_token(id_token: &str, extra: &str) -> Answer {
    Answer {
        status: 200,
        token: format!(r#"{{{TOKEN_FIELDS}{extra},"id_token":"{id_token}"}}"#).into_bytes(),
        introspection: good().introspection,
    }
}

/// X1 · X2 · X3: an id_token of 256,001 bytes is refused — shaped like a JWT, not base64url at all (so no decode ran
/// first), and with a nonce expected — with the lane's `Auth`, no code, nothing used, no admin request.
#[tokio::test]
async fn id_token_cap_refuses_an_over_cap_id_token_on_every_grant() {
    let not_base64url = format!("{}..", "!".repeat(ID_TOKEN_CAP - 1));
    let shaped = jwt_shaped(ID_TOKEN_CAP + 1, None);
    let with_nonce = jwt_shaped(ID_TOKEN_CAP + 1, Some(NONCE));
    let mut cells: Vec<(&str, Family, &str, &str)> = Vec::new();
    for (lane, family) in id_token_lanes() {
        cells.push((lane, family, "X1 a JWT-shaped id_token", &shaped));
        cells.push((
            lane,
            family,
            "X2 a first segment not base64url",
            &not_base64url,
        ));
    }
    cells.push((
        NONCE_LANE,
        Family::Grant,
        "X3 a nonce expected",
        &with_nonce,
    ));
    let mut wrong = Vec::new();
    for (lane, family, cell, id_token) in cells {
        assert_eq!(id_token.len(), ID_TOKEN_CAP + 1, "{cell}");
        let (got, admin_requests) = outcome(lane, &with_id_token(id_token, "")).await;
        let why = match &got {
            Ok(value) => Some(format!("used the body: {value:?}")),
            Err(e) => mismatch(e, &id_token_cap_message(family)).or_else(|| {
                renderings(e)
                    .iter()
                    .any(|text| text.contains(&id_token[..64]))
                    .then(|| "shows the id_token".to_string())
            }),
        };
        if let Some(why) = why {
            wrong.push(format!("{lane} · {cell}: {why}"));
        }
        if admin_requests != 0 {
            wrong.push(format!("{lane} · {cell}: {admin_requests} admin requests"));
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

/// X4: an id_token of exactly 256,000 bytes is not refused by the id token cap — every lane uses the answer.
#[tokio::test]
async fn id_token_cap_lets_an_id_token_of_exactly_256000_bytes_through() {
    let at_cap = jwt_shaped(ID_TOKEN_CAP, None);
    assert_eq!(at_cap.len(), ID_TOKEN_CAP);
    let mut wrong = Vec::new();
    for (lane, family) in id_token_lanes() {
        let want = success_value(family, lane);
        match outcome(lane, &with_id_token(&at_cap, "")).await {
            (Ok(value), _) if value == want => {}
            (Err(e), _) if e.to_string().contains(ID_TOKEN_CAP_ENDING) => {
                wrong.push(format!("{lane}: refused by the id token cap: {e:?}"));
            }
            other => wrong.push(format!("{lane}: want {want:?}, got {other:?}")),
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}

/// X5: a usable `error` beside an over-cap id_token fails like a 400 carrying it — the id token cap comes after R3.
#[tokio::test]
async fn id_token_cap_comes_after_a_usable_error_on_every_grant() {
    let over = jwt_shaped(ID_TOKEN_CAP + 1, None);
    let answer = with_id_token(&over, r#","error":"invalid_grant""#);
    let mut wrong = Vec::new();
    for (lane, family) in id_token_lanes() {
        match outcome(lane, &answer).await {
            (
                Err(KeycloakError::Auth {
                    message,
                    oauth_error: Some(code),
                }),
                0,
            ) if message == rejected_message(family) && code == "invalid_grant" => {}
            other => wrong.push(format!("{lane}: got {other:?}")),
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));
}
