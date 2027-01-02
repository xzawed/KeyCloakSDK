//! 소비자 빌드가 reqwest 의 `gzip` 을 켰을 때 상한이 **푼 바이트**를 센다 — 등록부 `wave4-hardening-rust`.
//!
//! 주장의 소재지: `rust/README.md`(1.1.4 문단 — 「the cap counts decompressed bytes」 · 「a compressed error body that
//! stalls while it inflates within the cap waits for the `read_timeout`」) · `src/admin.rs` 의 `reject` 주석 ·
//! `src/jwks.rs` 의 「reqwest 가 디코딩하면 `chunk()` 가 푼 바이트를 준다」.
//!
//! 판정은 시간으로 가른다 — 가짜 서버는 gzip 본문을 **꼬리(CRC·길이 8 바이트)만 빼고** 보낸 뒤 멈춘다. 압축된 바이트는
//! 몇 KiB 라 상한이 압축 바이트를 셌다면 상한에 닿지 못하고 기한(`timeout`)까지 기다린다. 푼 바이트를 세면 상한을 넘는
//! 순간 끝난다. 압축을 아예 풀지 않는 빌드(기능 통합이 안 된 경우)는 대조 행(`*_within_the_cap_*`)이 가른다 — 풀지 않으면
//! 토큰 응답이 JSON 이 아니고, 서버가 `Accept-Encoding: gzip` 을 받지 못한다. admin 은 여기서 주입된 클라이언트로 잰다 —
//! 그 요청은 `Accept-Encoding: identity` 지만 그래도 온 gzip 은 풀린다. SDK 가 짓는 admin 클라이언트는 아예 풀지 않는다
//! (`admin_gzip_success_body.rs`).

#![allow(deprecated)] // 폐기된 `new` 는 2.0 까지 지원한다 — `with_http_builder` 는 `http_builder_ctors.rs` 가 잰다

use async_trait::async_trait;
use flate2::Compression;
use flate2::write::GzEncoder;
use keycloak_sdk::jwks::JwksStore;
use keycloak_sdk::{
    AdminClient, AdminError, KeycloakClient, KeycloakConfig, KeycloakError, TokenProvider,
};
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering::SeqCst};
use std::time::{Duration, Instant};

/// 토큰 응답 · admin 오류 본문의 상한(`TOKEN_RESPONSE_MAX_BYTES`)과 JWKS 상한.
const CAP: usize = 1_048_576;
const JWKS_CAP: usize = 51_200;

fn gzip(body: &[u8]) -> Vec<u8> {
    let mut e = GzEncoder::new(Vec::new(), Compression::best());
    e.write_all(body).unwrap();
    e.finish().unwrap()
}

/// 본문 `plain` 을 gzip 으로 보낸다. `stall` 이면 꼬리 8 바이트를 빼고 보낸 뒤 그만큼 멈췄다 닫는다.
#[derive(Clone)]
struct Reply {
    status: u16,
    content_type: &'static str,
    plain: Vec<u8>,
    stall: Option<Duration>,
}

struct Server {
    url: String,
    saw_gzip: Arc<AtomicBool>,
}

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

/// 연결마다 같은 응답 하나. 본문 길이는 알리지 않는다(`Connection: close` — 끝은 닫힘).
fn serve(reply: Reply) -> Server {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let saw_gzip = Arc::new(AtomicBool::new(false));
    let seen = saw_gzip.clone();
    std::thread::spawn(move || {
        for conn in listener.incoming() {
            let Ok(mut s) = conn else { break };
            let reply = reply.clone();
            let seen = seen.clone();
            std::thread::spawn(move || {
                let head = read_head(&mut s);
                if head
                    .lines()
                    .any(|l| l.starts_with("accept-encoding:") && l.contains("gzip"))
                {
                    seen.store(true, SeqCst);
                }
                let wire = gzip(&reply.plain);
                let body = match reply.stall {
                    Some(_) => &wire[..wire.len() - 8],
                    None => &wire[..],
                };
                let _ = write!(
                    s,
                    "HTTP/1.1 {} X\r\nContent-Type: {}\r\nContent-Encoding: gzip\r\nConnection: close\r\n\r\n",
                    reply.status, reply.content_type
                );
                let _ = s.write_all(body);
                let _ = s.flush();
                if let Some(hold) = reply.stall {
                    std::thread::sleep(hold);
                }
            });
        }
    });
    Server { url, saw_gzip }
}

struct Stub;
#[async_trait]
impl TokenProvider for Stub {
    async fn access_token(&self) -> Result<String, KeycloakError> {
        Ok("AT".to_string())
    }
}

fn admin(url: &str, timeout: Duration) -> AdminClient {
    let config = KeycloakConfig::new(url, "r", "it-client").unwrap();
    let http = keycloak_sdk::reqwest::Client::builder()
        .timeout(timeout)
        .redirect(keycloak_sdk::reqwest::redirect::Policy::none())
        .build()
        .unwrap();
    AdminClient::new(&config, http, Arc::new(Stub))
}

fn error_body(len: usize, stall: Duration) -> Reply {
    Reply {
        status: 404,
        content_type: "application/json",
        plain: vec![b' '; len],
        stall: Some(stall),
    }
}

/// 2 MiB 로 풀리는 404 본문이 압축 바이트 몇 KiB 를 보낸 뒤 멈춘다 — 푼 바이트로 상한을 넘는 순간 버리므로 기한(3 s)을
/// 기다리지 않고 상태(`NotFound`)로 끝난다. 상한이 압축 바이트를 셌다면 기한까지 기다린다.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn admin_error_body_counts_decoded_bytes_against_the_cap() {
    let server = serve(error_body(2 * CAP, Duration::from_secs(6)));
    let a = admin(&server.url, Duration::from_secs(3));
    let start = Instant::now();
    let r = a.get_user("u1").await;
    let ms = start.elapsed().as_millis();
    // admin 요청은 `Accept-Encoding: identity` 다 — reqwest 가 gzip 을 얹지 않는다. 그래도 서버는 gzip 으로 답하고, 주입된
    // 클라이언트는 그것을 푼다(기능 통합 — 풀지 않으면 압축 바이트 몇 KiB 가 상한에 못 닿아 아래 기한을 기다린다).
    assert!(
        !server.saw_gzip.load(SeqCst),
        "an admin request must send Accept-Encoding: identity, not gzip"
    );
    assert!(
        matches!(r, Err(KeycloakError::Admin(AdminError::NotFound))) && ms < 1500,
        "a gzip 404 inflating past the cap must end with its status at once, got {r:?} after {ms} ms"
    );
}

/// 대조 — 상한 안(100 KiB)으로 풀리는 404 본문이 멈추면 연결을 다시 쓰려고 비우다 기한(2 s)을 기다린다. 그래도 상태로
/// 끝난다(README 의 ⚠️ 문장).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn admin_error_body_within_the_cap_that_stalls_waits_for_the_timeout() {
    let server = serve(error_body(100 * 1024, Duration::from_secs(6)));
    let a = admin(&server.url, Duration::from_secs(2));
    let start = Instant::now();
    let r = a.get_user("u1").await;
    let ms = start.elapsed().as_millis();
    assert!(
        matches!(r, Err(KeycloakError::Admin(AdminError::NotFound))) && ms >= 1800,
        "a gzip 404 stalling within the cap must wait for the timeout and keep its status, got {r:?} after {ms} ms"
    );
}

fn token_json(pad: usize) -> Vec<u8> {
    let mut b = br#"{"access_token":"AT-gz","token_type":"Bearer","expires_in":300"#.to_vec();
    b.extend(std::iter::repeat_n(b' ', pad));
    b.push(b'}');
    b
}

fn sdk(url: &str) -> KeycloakClient {
    let cfg = KeycloakConfig::new(url, "r", "it-client")
        .unwrap()
        .with_client_secret("s");
    KeycloakClient::new(cfg).unwrap()
}

/// 대조 — 상한 안의 gzip 토큰 응답은 풀려서 쓰인다(풀지 않으면 JSON 이 아니다). 기능 통합이 실제로 일어났다는 증거다.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn token_response_within_the_cap_is_decoded() {
    let server = serve(Reply {
        status: 200,
        content_type: "application/json",
        plain: token_json(64 * 1024),
        stall: None,
    });
    let r = sdk(&server.url).auth().client_credentials_token().await;
    assert!(
        matches!(&r, Ok(t) if t.access_token == "AT-gz"),
        "a gzip token response within the cap must decode and be used, got {r:?}"
    );
}

/// 2 MiB 로 풀리는 토큰 응답이 몇 KiB 뒤 멈춘다 — 상한 문구로 곧바로 실패한다(압축 바이트를 셌다면 기한까지 기다린다).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn token_response_counts_decoded_bytes_against_the_cap() {
    let server = serve(Reply {
        status: 200,
        content_type: "application/json",
        plain: token_json(2 * CAP),
        stall: Some(Duration::from_secs(40)),
    });
    let start = Instant::now();
    let r = sdk(&server.url).auth().client_credentials_token().await;
    let ms = start.elapsed().as_millis();
    assert!(
        matches!(&r, Err(e) if e.to_string().ends_with("exceeds 1048576 bytes")) && ms < 5000,
        "a gzip token response inflating past the cap must fail at the cap at once, got {r:?} after {ms} ms"
    );
}

/// JWKS — 64 KiB 로 풀리는 본문이 멈추면 상한(51,200)을 넘는 순간 상한 문구로 실패한다.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn jwks_counts_decoded_bytes_against_the_cap() {
    let mut plain = br#"{"keys":[]"#.to_vec();
    plain.extend(std::iter::repeat_n(b' ', JWKS_CAP + 16 * 1024));
    plain.push(b'}');
    let server = serve(Reply {
        status: 200,
        content_type: "application/json",
        plain,
        stall: Some(Duration::from_secs(40)),
    });
    let http = keycloak_sdk::reqwest::Client::builder()
        .timeout(Duration::from_secs(20))
        .build()
        .unwrap();
    let start = Instant::now();
    let r = JwksStore::new(format!("{}/certs", server.url), http, 30)
        .get_key("k1")
        .await;
    let ms = start.elapsed().as_millis();
    assert!(
        matches!(&r, Err(KeycloakError::Transport(m)) if m == "JWKS response exceeds 51200 bytes")
            && ms < 5000,
        "a gzip JWKS inflating past the cap must fail at the cap at once, got {:?} after {ms} ms",
        r.map(|_| ())
    );
}
