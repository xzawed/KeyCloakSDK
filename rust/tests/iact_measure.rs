//! [측정 전용 · 병합 금지] iact — introspection and admin self-grant Content-Type cells against
//! scripts/test/iact-idp.mjs (IACT_URL). One line per (call, cell): IACT|rust|<call>|<cell>|<outcome>.
//! Run with `-- --nocapture`.
use keycloak_sdk::{KeycloakClient, KeycloakConfig, KeycloakError};

const INTRO: [&str; 54] = [
    "i0", "i1", "i2", "i3", "i4", "i5", "i6", "i7", "i8", "s0", "s1", "s2", "s3", "s4", "s5", "s6",
    "s7", "s8", "s9", "u1", "u2", "v1", "v2", "v3", "x2", "z1", "z2", "z3", "z4",
    "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "k1", "k2", "k3", "k4", "m1", "m2", "m3", "m4", "m5", "m6", "m7", "m8", "m9", "k5", "k6", "m0",
];
const RCELLS: [&str; 54] = [
    "r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "t1", "t2", "w1", "w2", "w3", "x1",
    "y1", "y2", "y3", "y4",
    "e1", "e2", "e3", "e4", "e5", "e6", "e7", "e8", "e9", "g1", "g2", "g3", "h1", "h2", "h3", "h4", "h5", "h6", "d1", "d2", "d3", "d4", "d5", "d6", "n1", "n2", "n3", "n4", "d7", "d8", "d9", "h7", "h8", "d0",
];
const ADMIN: [&str; 68] = [
    "a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7", "a8", "a9", "b0", "b1", "b2", "b3", "r0", "r1",
    "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "t1", "t2", "w1", "w2", "w3", "x1", "y1", "y2",
    "y3", "y4",
    "e1", "e2", "e3", "e4", "e5", "e6", "e7", "e8", "e9", "g1", "g2", "g3", "h1", "h2", "h3", "h4", "h5", "h6", "d1", "d2", "d3", "d4", "d5", "d6", "n1", "n2", "n3", "n4", "d7", "d8", "d9", "h7", "h8", "d0",
];

fn err(e: KeycloakError) -> String {
    match e {
        KeycloakError::Auth {
            message,
            oauth_error,
        } => format!(
            "KeycloakError::Auth|code={}|msg={message}",
            oauth_error.unwrap_or_default()
        ),
        other => format!("KeycloakError::{other:?}|code=|msg={other}"),
    }
}

fn client(url: &str, cell: &str) -> KeycloakClient {
    let cfg = KeycloakConfig::new(url.to_string(), format!("ia{cell}"), "app")
        .expect("config")
        .with_client_secret("s3cr3t-value");
    KeycloakClient::new(cfg).expect("client")
}

#[tokio::test]
async fn iact_measure() {
    let Ok(url) = std::env::var("IACT_URL") else {
        eprintln!("IACT_URL unset");
        return;
    };
    for cell in INTRO {
        let kc = client(&url, cell);
        let out = match kc.auth().introspect("tok-ia").await {
            Ok(r) => format!(
                "ok|active={}/sub=n/a(no field)/username={:?}",
                r.active, r.username
            ),
            Err(e) => err(e),
        };
        println!("IACT|rust|auth().introspect|{cell}|{out}");
    }
    for cell in ADMIN {
        let kc = client(&url, cell);
        let out = match kc.admin().search_users(None, 0, 1).await {
            Ok(users) => format!("ok|users={}", users.len()),
            Err(e) => err(e),
        };
        println!("IACT|rust|admin().search_users|{cell}|{out}");
    }
    for cell in RCELLS {
        let kc = client(&url, cell);
        let out = match kc.auth().client_credentials_token().await {
            Ok(ts) => format!("ok|access_token={}", ts.access_token),
            Err(e) => err(e),
        };
        println!("IACT|rust|auth.clientCredentials|{cell}|{out}");
    }
}
