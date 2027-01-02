//! admin 의 2xx 본문은 압축을 풀지 않는다 — 소비자 빌드가 reqwest 의 `gzip` 을 켰을 때(기능 통합).
//!
//! admin 성공 본문(get · search · 목록)에는 상한이 없다(정책 — 목록은 정당하게 크다). 그래서 풀린 바이트가 곧 할당이다 —
//! 65 KB 남짓한 gzip 본문이 64 MiB 로 풀려 그대로 해석됐다(압축 증폭). SDK 가 짓는 admin 레인의 클라이언트는 기능이
//! 통합돼도 압축을 풀지 않고(`no_gzip` · `no_brotli` · `no_deflate` · `no_zstd`), admin 요청은 `Accept-Encoding: identity`
//! 를 보낸다. 그래도 온 gzip 2xx 는 날 바이트로 엄격한 JSON 읽기에 닿아 기존 `not json` 오류다.
//!
//! 토큰 레인(같은 `KeycloakClient` 의 부여)은 그대로 푼다 — 상한이 푼 바이트를 센다(`decoded_cap.rs`). 그래서 가짜 서버는
//! 토큰 응답도 gzip 으로 보내 두 레인을 한 시험에서 가른다.
//!
//! ⚠️ 소비자가 주입한 `reqwest::Client`(저수준 `AdminClient::new`)는 SDK 가 다시 구성할 수 없다 — identity 머리는 가지만
//! 그래도 온 gzip 본문은 풀린다(남긴 자리 — `admin_gzip_success_body_injected_client_residual`). reqwest(tower-http)는 풀면
//! `Content-Encoding` · `Content-Length` 를 지워 SDK 가 풀렸는지 알아볼 흔적도 없다. 빌더를 받는 `with_http_builder` 는 SDK 가
//! 짓는 것이라 풀지 않는다(`admin_gzip_success_body_http_builder_is_not_decoded`).

#![allow(deprecated)] // 폐기된 `new` 는 2.0 까지 지원한다 — `with_http_builder` 는 `http_builder_ctors.rs` 가 잰다

use async_trait::async_trait;
use flate2::Compression;
use flate2::write::GzEncoder;
use keycloak_sdk::{AdminClient, KeycloakClient, KeycloakConfig, KeycloakError, TokenProvider};
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

const MIB: usize = 1024 * 1024;
/// 풀린 본문의 공백 — 64 MiB.
const HUGE: usize = 64 * MIB;
static PAD: [u8; 64 * 1024] = [b' '; 64 * 1024];

/// `[{"username":"u1"}` + 공백 64 MiB + `]` 의 gzip — 유효한 JSON 배열(원소 하나)이다. 큰 본문을 **만들지 않는다**: 정적
/// 공백 버퍼를 조각내 인코더에 흘린다. 한 번만 짓는다.
fn bomb() -> &'static [u8] {
    static WIRE: OnceLock<Vec<u8>> = OnceLock::new();
    WIRE.get_or_init(|| {
        let mut e = GzEncoder::new(Vec::new(), Compression::best());
        e.write_all(br#"[{"username":"u1"}"#).unwrap();
        let mut left = HUGE;
        while left > 0 {
            let n = left.min(PAD.len());
            e.write_all(&PAD[..n]).unwrap();
            left -= n;
        }
        e.write_all(b"]").unwrap();
        e.finish().unwrap()
    })
}

fn gzip(body: &[u8]) -> Vec<u8> {
    let mut e = GzEncoder::new(Vec::new(), Compression::best());
    e.write_all(body).unwrap();
    e.finish().unwrap()
}

/// 요청 머리를 읽는다(본문 포함 — 부여의 폼 본문은 짧다). 소문자로.
fn read_head(s: &mut TcpStream) -> String {
    let mut buf = Vec::new();
    let mut b = [0u8; 4096];
    while !buf.windows(4).any(|w| w == b"\r\n\r\n") {
        match s.read(&mut b) {
            Ok(0) | Err(_) => break,
            Ok(n) => buf.extend_from_slice(&b[..n]),
        }
    }
    String::from_utf8_lossy(&buf).to_ascii_lowercase()
}

/// 받은 요청 — 요청 줄의 경로와 `accept-encoding` 머리 값(없으면 `None`).
#[derive(Debug, Clone)]
struct Seen {
    path: String,
    accept_encoding: Option<String>,
}

struct Server {
    url: String,
    seen: Arc<Mutex<Vec<Seen>>>,
}

/// 연결마다 요청 하나 — 토큰 경로(`/openid-connect/token`)면 gzip 토큰 응답, realm 조회(`/admin/realms/r` — `raw()` 가 부른다)면
/// 풀기만 하면 해석되는 작은 gzip 객체, 아니면 [`bomb`]. 둘 다
/// `Content-Type: application/json` · `Content-Encoding: gzip` · `Connection: close` 이고 길이는 알린다.
fn serve() -> Server {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    std::thread::spawn(move || {
        for conn in listener.incoming() {
            let Ok(mut s) = conn else { break };
            let log = log.clone();
            std::thread::spawn(move || {
                let head = read_head(&mut s);
                let path = head
                    .lines()
                    .next()
                    .and_then(|l| l.split(' ').nth(1))
                    .unwrap_or_default()
                    .to_string();
                let accept_encoding = head.lines().find_map(|l| {
                    l.strip_prefix("accept-encoding:")
                        .map(|v| v.trim().to_string())
                });
                let token = path.ends_with("/openid-connect/token");
                let realm = path == "/admin/realms/r";
                log.lock().unwrap().push(Seen {
                    path,
                    accept_encoding,
                });
                let small;
                let body: &[u8] = if token {
                    small =
                        gzip(br#"{"access_token":"AT-gz","token_type":"Bearer","expires_in":300}"#);
                    &small
                } else if realm {
                    small = gzip(br#"{"realm":"r"}"#);
                    &small
                } else {
                    bomb()
                };
                let _ = write!(
                    s,
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    body.len()
                );
                let _ = s.write_all(body);
                let _ = s.flush();
            });
        }
    });
    Server { url, seen }
}

fn admin_requests(server: &Server) -> Vec<Seen> {
    server
        .seen
        .lock()
        .unwrap()
        .iter()
        .filter(|r| r.path.starts_with("/admin/"))
        .cloned()
        .collect()
}

fn summary(r: &Result<Vec<keycloak_sdk::types::UserRepresentation>, KeycloakError>) -> String {
    match r {
        Ok(users) => format!("Ok(len={})", users.len()),
        Err(e) => format!("Err({e:?})"),
    }
}

/// SDK 가 지은 클라이언트(`KeycloakClient::new`) — gzip 2xx 목록(≈64 KB 와이어 → 64 MiB)을 풀지 않고 `not json` 오류다.
/// admin 요청은 `Accept-Encoding: identity` 를 보낸다. 같은 클라이언트의 토큰 부여는 gzip 그대로 풀려 쓰인다(부여가
/// 성공해야 admin 요청이 나간다).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn admin_gzip_success_body_is_not_decoded() {
    let server = serve();
    let cfg = KeycloakConfig::new(server.url.as_str(), "r", "it-client")
        .unwrap()
        .with_client_secret("s");
    let client = KeycloakClient::new(cfg).unwrap();
    let r = client.admin().search_users(None, 0, -1).await;
    let admin = admin_requests(&server);
    assert_eq!(
        admin.len(),
        1,
        "the token grant (gzip, decoded) must succeed and one admin request go out: {:?} · {}",
        server.seen.lock().unwrap(),
        summary(&r)
    );
    let undecoded = matches!(&r, Err(KeycloakError::Transport(m)) if m == "admin request: error decoding response body");
    assert!(
        undecoded && admin[0].accept_encoding.as_deref() == Some("identity"),
        "a gzip 2xx admin body (wire {} B) must not be decoded and the request must send Accept-Encoding: identity, \
         got {} · accept-encoding {:?}",
        bomb().len(),
        summary(&r),
        admin[0].accept_encoding
    );
}

/// `raw()` 도 SDK 가 지은 admin 클라이언트를 쓴다 — 그 요청도 `Accept-Encoding: identity` 다(crate 의 요청에 머리를 얹을
/// 자리는 클라이언트의 기본 머리뿐이다).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn admin_gzip_success_body_raw_sends_identity() {
    let server = serve();
    let cfg = KeycloakConfig::new(server.url.as_str(), "r", "it-client")
        .unwrap()
        .with_client_secret("s");
    let client = KeycloakClient::new(cfg).unwrap();
    let r = client.admin().raw().realm_get("r").await;
    let admin = admin_requests(&server);
    assert!(
        admin.len() == 1 && admin[0].accept_encoding.as_deref() == Some("identity"),
        "raw() must send Accept-Encoding: identity: {admin:?}"
    );
    assert!(
        r.is_err(),
        "raw() must not decode a gzip 2xx body either, got Ok"
    );
}

struct Stub;
#[async_trait]
impl TokenProvider for Stub {
    async fn access_token(&self) -> Result<String, KeycloakError> {
        Ok("AT".to_string())
    }
}

/// `with_http_builder` — 소비자가 빌더에 gzip 을 **켜 두어도** SDK 가 끄고 짓는다. 아래 대조(같은 서버 · 같은 기능 통합 ·
/// 완성된 클라이언트)는 푼다.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn admin_gzip_success_body_http_builder_is_not_decoded() {
    let server = serve();
    let config = KeycloakConfig::new(server.url.as_str(), "r", "it-client").unwrap();
    let http = keycloak_sdk::reqwest::Client::builder()
        .timeout(Duration::from_secs(60))
        .gzip(true);
    let a = AdminClient::with_http_builder(&config, http, Arc::new(Stub)).unwrap();
    let r = a.search_users(None, 0, -1).await;
    let admin = admin_requests(&server);
    assert!(
        matches!(&r, Err(KeycloakError::Transport(m)) if m == "admin request: error decoding response body"),
        "a gzip 2xx admin body must not be decoded, got {}",
        summary(&r)
    );
    assert!(
        admin.len() == 1 && admin[0].accept_encoding.as_deref() == Some("identity"),
        "{admin:?}"
    );
    assert!(
        a.raw().realm_get("r").await.is_err(),
        "raw() must not decode a gzip 2xx body either, got Ok"
    );
}

/// 남긴 자리(대조) — 소비자가 주입한 클라이언트는 SDK 가 다시 구성할 수 없다. identity 머리는 가지만, 그래도 gzip 으로 온
/// 2xx 본문은 reqwest 가 풀어 목록이 된다. 이 행이 녹색이면 기능 통합이 실제로 일어났다는 증거이기도 하다 — 위 두 시험의
/// 「풀지 않는다」가 기능이 꺼진 탓이 아님을 가른다.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn admin_gzip_success_body_injected_client_residual() {
    let server = serve();
    let config = KeycloakConfig::new(server.url.as_str(), "r", "it-client").unwrap();
    let http = keycloak_sdk::reqwest::Client::builder()
        .timeout(Duration::from_secs(60))
        .redirect(keycloak_sdk::reqwest::redirect::Policy::none())
        .build()
        .unwrap();
    let a = AdminClient::new(&config, http, Arc::new(Stub));
    let r = a.search_users(None, 0, -1).await;
    let admin = admin_requests(&server);
    assert!(
        matches!(&r, Ok(users) if users.len() == 1),
        "residual: an injected client decodes a gzip 2xx (reqwest config, not the request header), got {}",
        summary(&r)
    );
    assert!(
        admin.len() == 1 && admin[0].accept_encoding.as_deref() == Some("identity"),
        "an injected client's admin request must still send Accept-Encoding: identity: {admin:?}"
    );
    let raw = a.raw().realm_get("r").await;
    assert!(
        raw.is_ok(),
        "residual: raw() on an injected client decodes the same body, got {raw:?}"
    );
}
