//! realm 이름의 issuer 조각 — 묶음 z1.
//!
//! Keycloak 26.6 은 realm 의 issuer 를 `{server}/realms/` + 조각으로 쓴다 — 조각은 realm 의 UTF-8 바이트 중
//! `A-Z a-z 0-9 - . _ ~ '` 밖을 전부 대문자 `%XX` 로 바꾼 것(실측). 고치기 전에는 날것 realm 을 URL 에 넣어 `my realm` 은
//! `KeycloakClient::new` 에서 redirect_uri 문구로 실패했고, `%2e%2e` 는 URL 파서가 점 조각으로 풀었다.
//!
//! 서버가 받은 **날** 요청 대상(요청 줄 그대로 — 원시 TCP 서버)을 비교한다. wiremock 의 `Request::url` 은 다시 파싱한
//! URL 이라 `%2E%2E` 같은 대상을 풀어 보여 준다.

#![allow(deprecated)] // 폐기된 `new` 는 2.0 까지 지원한다 — `with_http_builder` 는 `http_builder_ctors.rs` 가 잰다

use keycloak_sdk::jwks::JwksStore;
use keycloak_sdk::{
    ClientCredentialsTokenProvider, KeycloakClient, KeycloakConfig, OidcEndpoints, TokenProvider,
    reqwest,
};
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{Arc, Mutex};
use std::time::Duration;

struct Server {
    url: String,
    seen: Arc<Mutex<Vec<String>>>,
}

const TOKEN_BODY: &str = r#"{"access_token":"AT","token_type":"Bearer","expires_in":300}"#;
const JWKS_BODY: &str = r#"{"keys":[]}"#;

/// 경로마다 다르게 답한다 — `…/protocol/openid-connect/token` 은 토큰 JSON, `…/certs` 는 빈 JWKS, 그 밖은 404.
fn handle(mut s: TcpStream, seen: &Mutex<Vec<String>>) {
    let mut buf = Vec::new();
    let mut tmp = [0u8; 4096];
    let head_end = loop {
        if let Some(i) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break i + 4;
        }
        match s.read(&mut tmp) {
            Ok(0) | Err(_) => return,
            Ok(n) => buf.extend_from_slice(&tmp[..n]),
        }
    };
    let head = String::from_utf8_lossy(&buf[..head_end]).into_owned();
    let declared = head
        .lines()
        .find_map(|l| {
            let (name, value) = l.split_once(':')?;
            name.eq_ignore_ascii_case("content-length")
                .then(|| value.trim().parse::<usize>().ok())?
        })
        .unwrap_or(0);
    while buf.len() < head_end + declared {
        match s.read(&mut tmp) {
            Ok(0) | Err(_) => return,
            Ok(n) => buf.extend_from_slice(&tmp[..n]),
        }
    }
    let line = head.lines().next().unwrap_or_default();
    let mut parts = line.split(' ');
    let (method, target) = (
        parts.next().unwrap_or_default(),
        parts.next().unwrap_or_default(),
    );
    seen.lock().unwrap().push(format!("{method} {target}"));
    let body = if target.ends_with("/protocol/openid-connect/token") {
        Some(TOKEN_BODY)
    } else if target.ends_with("/protocol/openid-connect/certs") {
        Some(JWKS_BODY)
    } else {
        None
    };
    let reply = match body {
        Some(b) => format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{b}",
            b.len()
        ),
        None => {
            "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".to_string()
        }
    };
    let _ = s.write_all(reply.as_bytes());
    let _ = s.flush();
}

fn serve() -> Server {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    std::thread::spawn(move || {
        for s in listener.incoming().flatten() {
            handle(s, &log);
        }
    });
    Server { url, seen }
}

fn http() -> reqwest::Client {
    reqwest::Client::builder()
        .timeout(Duration::from_secs(5))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .unwrap()
}

fn config(url: &str, realm: &str) -> KeycloakConfig {
    KeycloakConfig::new(url, realm, "it-client")
        .unwrap()
        .with_client_secret("s3cr3t")
}

/// realm → 보내야 할 조각.
const TOKEN_CASES: [(&str, &str); 2] = [("my realm", "my%20realm"), ("%2e%2e", "%252e%252e")];

/// client_credentials 토큰 요청 — 파사드(`KeycloakClient::auth()`)와 admin 이 쓰는 캐싱 공급자 둘 다.
#[tokio::test]
async fn realm_issuer_segment_client_credentials_request_target() {
    let mut wrong = Vec::new();
    for (realm, seg) in TOKEN_CASES {
        let want = format!("POST /realms/{seg}/protocol/openid-connect/token");

        let server = serve();
        let kc = match KeycloakClient::new(config(&server.url, realm)) {
            Ok(kc) => kc,
            Err(e) => {
                wrong.push(format!("{realm:?}: KeycloakClient::new failed: {e:?}"));
                continue;
            }
        };
        let got = kc.auth().client_credentials_token().await;
        let seen = server.seen.lock().unwrap().clone();
        if got.is_err() || seen != [want.clone()] {
            wrong.push(format!("{realm:?} auth: {got:?} {seen:?}, want [{want}]"));
        }

        let server = serve();
        let provider = ClientCredentialsTokenProvider::new(config(&server.url, realm), http());
        let got = provider.access_token().await;
        let seen = server.seen.lock().unwrap().clone();
        if got.as_deref().ok() != Some("AT") || seen != [want.clone()] {
            wrong.push(format!(
                "{realm:?} provider: {got:?} {seen:?}, want [{want}]"
            ));
        }
    }
    assert!(wrong.is_empty(), "{wrong:#?}");
}

/// JWKS 조회 — realm `my realm` 의 `certs` 요청 대상. 빈 키 집합이라 키 찾기는 실패하고, 판정은 요청 대상이다.
#[tokio::test]
async fn realm_issuer_segment_jwks_request_target() {
    let server = serve();
    let endpoints = OidcEndpoints::new(&config(&server.url, "my realm"));
    let store = JwksStore::new(endpoints.jwks(), http(), 30);
    let _ = store.get_key("kid-1").await;
    let seen = server.seen.lock().unwrap().clone();
    assert_eq!(
        seen.first().map(String::as_str),
        Some("GET /realms/my%20realm/protocol/openid-connect/certs"),
        "{seen:?}"
    );
    assert!(
        seen.iter()
            .all(|s| s == "GET /realms/my%20realm/protocol/openid-connect/certs"),
        "{seen:?}"
    );
}
