//! An admin facade read decodes a 2xx JSON body as UTF-8 JSON text whatever `charset` the Content-Type names, and never
//! by guessing an encoding from the bytes (registry `ruby-admin-rest-charset` — python and ruby are the reference lanes).
//! RFC 8259 §8.1: JSON exchanged between systems is UTF-8; §11: `application/json` defines no `charset` parameter.
//!
//! A body that is not UTF-8 JSON text — UTF-16 (either order), a leading EF BB BF, bytes that are not UTF-8, a 0x00 byte —
//! fails exactly like a 2xx body `not json`, **wherever in the body those bytes sit: inside a member the representation does
//! not bind too** (serde skips an unknown member's value through `IgnoredAny`, so that cell is the one a lenient skip would
//! use).
//!
//! The control `not json` is measured per surface first and every refused cell must equal it (`Debug` — variant and
//! message). No message in the source chain may quote the body. `raw()` is not a column: the crate's generated methods read
//! a 2xx with the same `reqwest::Response::json` (`serde_json::from_slice`) the facade's `fetch` uses.
//!
//! The token comes the SDK's default way (`KeycloakClient::new`'s `ClientCredentialsTokenProvider`) from wiremock's token
//! endpoint. Every cell must send exactly one admin request — an error without one is not this body's. `TC_PRINT=1` prints
//! each cell's outcome.

use keycloak_sdk::{AdminClient, KeycloakClient, KeycloakConfig, KeycloakError};
use serde_json::json;
use std::sync::{Arc, Mutex};
use wiremock::matchers::{method, path, path_regex};
use wiremock::{Mock, MockServer, Request, Respond, ResponseTemplate};

const JSON: &str = "application/json";
/// U+00E9 in UTF-8 — the letter a charset-following decoder changes (`Ã©` in latin-1). Built from bytes, no escape.
const E_ACUTE: &[u8] = &[0xC3, 0xA9];
/// 0xC3 opens a two-byte UTF-8 sequence that 0x28 cannot end.
const BAD: &[u8] = &[0xC3, 0x28];
const BOM: &[u8] = &[0xEF, 0xBB, 0xBF];
const NUL: &[u8] = &[0x00];

#[derive(Clone, Copy, Debug)]
enum Surface {
    /// `search_users` — a list.
    SearchUsers,
    /// `get_user` — an object.
    GetUser,
    /// `get_group` — an object.
    GetGroup,
}

const SURFACES: [Surface; 3] = [Surface::SearchUsers, Surface::GetUser, Surface::GetGroup];

impl Surface {
    fn list(self) -> bool {
        matches!(self, Surface::SearchUsers)
    }

    fn id(self) -> &'static str {
        match self {
            Surface::SearchUsers | Surface::GetUser => "u1",
            Surface::GetGroup => "g1",
        }
    }

    /// The member the representation binds and the test reads back.
    fn member(self) -> &'static str {
        match self {
            Surface::SearchUsers | Surface::GetUser => "username",
            Surface::GetGroup => "name",
        }
    }

    /// One call — (items read, the bound member's value).
    async fn call(self, a: &AdminClient) -> Result<(usize, Option<String>), KeycloakError> {
        match self {
            Surface::SearchUsers => {
                let found = a.search_users(None, 0, 100).await?;
                Ok((
                    found.len(),
                    found.into_iter().next().and_then(|u| u.username),
                ))
            }
            Surface::GetUser => Ok((1, a.get_user("u1").await?.username)),
            Surface::GetGroup => Ok((1, a.get_group("g1").await?.name)),
        }
    }
}

/// The surface's JSON text in UTF-8 — its bound member holds `value`, `extra` follows it inside the object.
fn text(s: Surface, value: &[u8], extra: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    if s.list() {
        out.push(b'[');
    }
    out.extend_from_slice(format!("{{\"id\":\"{}\",\"{}\":\"", s.id(), s.member()).as_bytes());
    out.extend_from_slice(value);
    out.push(b'"');
    out.extend_from_slice(extra);
    out.push(b'}');
    if s.list() {
        out.push(b']');
    }
    out
}

fn utf16(utf8: &[u8], little: bool) -> Vec<u8> {
    std::str::from_utf8(utf8)
        .expect("the text is UTF-8")
        .encode_utf16()
        .flat_map(|u| {
            if little {
                u.to_le_bytes()
            } else {
                u.to_be_bytes()
            }
        })
        .collect()
}

fn with_e_acute(s: Surface) -> Vec<u8> {
    text(s, E_ACUTE, b"")
}

/// (cell, Content-Type, the body for a surface).
type Cell = (&'static str, &'static str, fn(Surface) -> Vec<u8>);

/// The bound member's value (`é`) is read as U+00E9.
const USED_CELLS: [Cell; 6] = [
    (
        "n1 charset=utf-16 over UTF-8",
        "application/json; charset=utf-16",
        with_e_acute,
    ),
    (
        "n3 charset=utf-32 over UTF-8",
        "application/json; charset=utf-32",
        with_e_acute,
    ),
    (
        "n9 charset=iso-8859-1 over UTF-8",
        "application/json; charset=iso-8859-1",
        with_e_acute,
    ),
    (
        "charset=utf-16le over UTF-8",
        "application/json; charset=utf-16le",
        with_e_acute,
    ),
    ("control: no charset, UTF-8", JSON, with_e_acute),
    (
        "control: charset=utf-8",
        "application/json; charset=utf-8",
        with_e_acute,
    ),
];

/// The lane's error for a 2xx body `not json`.
const REFUSED_CELLS: [Cell; 10] = [
    (
        "n2 charset=utf-16le over UTF-16LE",
        "application/json; charset=utf-16le",
        |s| utf16(&with_e_acute(s), true),
    ),
    ("n4 no charset over UTF-16LE", JSON, |s| {
        utf16(&with_e_acute(s), true)
    }),
    ("n7 no charset over UTF-16BE", JSON, |s| {
        utf16(&with_e_acute(s), false)
    }),
    (
        "charset=utf-16be over UTF-16BE",
        "application/json; charset=utf-16be",
        |s| utf16(&with_e_acute(s), false),
    ),
    ("n5 a leading UTF-8 BOM", JSON, |s| {
        [BOM, &with_e_acute(s)].concat()
    }),
    (
        "n6 bytes that are not UTF-8 in the bound member",
        JSON,
        |s| text(s, BAD, b""),
    ),
    (
        "bytes that are not UTF-8 in a member the type does not bind",
        JSON,
        |s| text(s, b"alice", &[b",\"zz\":\"", BAD, b"\""].concat()),
    ),
    ("one 0x00 inside the bound string value", JSON, |s| {
        text(s, &[b"a", NUL, b"b"].concat(), b"")
    }),
    (
        "one 0x00 inside a string the type does not bind",
        JSON,
        |s| text(s, b"alice", &[b",\"zz\":\"a", NUL, b"b\""].concat()),
    ),
    ("control: not json", JSON, |_| b"not json".to_vec()),
];

/// What every admin path answers — 200 with exactly this Content-Type and these bytes; changed per cell.
#[derive(Clone)]
struct Plan(Arc<Mutex<(String, Vec<u8>)>>);

impl Respond for Plan {
    fn respond(&self, _: &Request) -> ResponseTemplate {
        let (content_type, body) = self.0.lock().expect("plan").clone();
        ResponseTemplate::new(200).set_body_raw(body, &content_type)
    }
}

struct Idp {
    server: MockServer,
    plan: Plan,
    kc: KeycloakClient,
}

impl Idp {
    async fn start() -> Self {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/r/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(
                json!({"access_token": "AT", "token_type": "Bearer", "expires_in": 300}),
            ))
            .mount(&server)
            .await;
        let plan = Plan(Arc::new(Mutex::new((JSON.to_string(), b"[]".to_vec()))));
        Mock::given(path_regex("^/admin/"))
            .respond_with(plan.clone())
            .mount(&server)
            .await;
        let config = KeycloakConfig::new(server.uri(), "r", "c")
            .expect("config")
            .with_client_secret("s");
        let kc = KeycloakClient::new(config).expect("client");
        Self { server, plan, kc }
    }

    async fn admin_requests(&self) -> usize {
        self.server
            .received_requests()
            .await
            .expect("wiremock records requests")
            .iter()
            .filter(|r| r.url.path().starts_with("/admin/"))
            .count()
    }

    /// One facade call while every admin path answers 200 with `content_type` and `body` — and how many admin requests
    /// it sent.
    async fn outcome(
        &self,
        s: Surface,
        content_type: &str,
        body: Vec<u8>,
    ) -> (Result<(usize, Option<String>), KeycloakError>, usize) {
        *self.plan.0.lock().expect("plan") = (content_type.to_string(), body);
        let before = self.admin_requests().await;
        let r = s.call(self.kc.admin()).await;
        (r, self.admin_requests().await - before)
    }
}

/// The messages of the source chain that hold a fragment of a body served here.
fn quoted_body(e: &KeycloakError) -> Vec<String> {
    let fragments = [
        "\"id\"", "username", "\"name\"", "alice", "\"zz\"", "not json",
    ];
    let chars = [
        char::from(0xE9_u8),
        char::from(0_u8),
        char::REPLACEMENT_CHARACTER,
        char::from_u32(0xFEFF).expect("U+FEFF"),
    ];
    let mut out = Vec::new();
    let mut cur: Option<&dyn std::error::Error> = Some(e);
    while let Some(x) = cur {
        let m = x.to_string();
        if fragments.iter().any(|f| m.contains(f)) || chars.iter().any(|c| m.contains(*c)) {
            out.push(m);
        }
        cur = x.source();
    }
    out
}

fn note(line: &str) {
    if std::env::var("TC_PRINT").as_deref() == Ok("1") {
        eprintln!("{line}");
    }
}

#[tokio::test]
async fn admin_rest_charset_utf8_body_is_used_whatever_the_charset() {
    let idp = Idp::start().await;
    let want = String::from_utf8(E_ACUTE.to_vec()).expect("é");
    let mut wrong = Vec::new();
    for s in SURFACES {
        for (cell, content_type, body) in USED_CELLS {
            let (r, sent) = idp.outcome(s, content_type, body(s)).await;
            note(&format!(
                "[used] {s:?} · {cell}: {r:?} · admin requests {sent}"
            ));
            let ok = matches!(&r, Ok((1, Some(v))) if *v == want) && sent == 1;
            if !ok {
                wrong.push(format!("{s:?} · {cell}: {r:?} · admin requests {sent}"));
            }
        }
    }
    assert!(
        wrong.is_empty(),
        "{} cell(s) wrong:\n{}",
        wrong.len(),
        wrong.join("\n")
    );
}

#[tokio::test]
async fn admin_rest_charset_body_not_utf8_json_is_the_not_json_error() {
    let idp = Idp::start().await;
    let mut wrong = Vec::new();
    for s in SURFACES {
        // The control — measured first: what this lane gives a 2xx body `not json` on this surface.
        let (control, sent) = idp.outcome(s, JSON, b"not json".to_vec()).await;
        note(&format!(
            "[control] {s:?} · not json: {control:?} · admin requests {sent}"
        ));
        let not_json = match control {
            Err(e) if sent == 1 => e,
            other => panic!(
                "{s:?}: the control `not json` did not fail after one request: {other:?} · {sent}"
            ),
        };
        let leaked = quoted_body(&not_json);
        assert!(
            leaked.is_empty(),
            "{s:?} · not json quotes the body: {leaked:?}"
        );
        let want = format!("{not_json:?}");

        for (cell, content_type, body) in REFUSED_CELLS {
            let (r, sent) = idp.outcome(s, content_type, body(s)).await;
            note(&format!(
                "[refused] {s:?} · {cell}: {r:?} · admin requests {sent}"
            ));
            let ok = match &r {
                Err(e) => format!("{e:?}") == want && quoted_body(e).is_empty() && sent == 1,
                Ok(_) => false,
            };
            if !ok {
                wrong.push(format!(
                    "{s:?} · {cell}: {r:?} · admin requests {sent} (want {want})"
                ));
            }
        }
    }
    assert!(
        wrong.is_empty(),
        "{} cell(s) wrong:\n{}",
        wrong.len(),
        wrong.join("\n")
    );
}
