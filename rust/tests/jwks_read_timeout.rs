//! The configured read timeout reaches the JWKS fetch (registry `configured-timeout-not-propagated`).
//!
//! `KeycloakClient::new` hands the one shared `reqwest::Client` — `.timeout(config.read_timeout)` — to `JwksStore`
//! (`client.rs`). Before this test the unit suite stayed green with the JWKS store given a client without that timeout
//! (`scripts/probe.sh` SILENT, 2026-12-04). Measured through `KeycloakClient::new` → `auth().validate()` against a server
//! that accepts and writes nothing (2026-12-04): 1,015 ms as wired; with the hand-over dropped (a JWKS client without
//! `.timeout`) 10,003 ms — the server's 10 s hold.
use base64::Engine;
use keycloak_sdk::{KeycloakClient, KeycloakConfig, KeycloakError};
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, mpsc};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

/// Holds only the JWKS request — accepted, answered with nothing for up to 10 s — and answers any other path with a
/// 404 at once (as the go and php fakes do), so no other request can occupy the hold and pass the window by accident.
/// Dropping it releases the hold at once and joins the server thread, so nothing outlives the test (a panicking
/// assertion included).
struct SilentServer {
    addr: SocketAddr,
    held: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
    release: Option<mpsc::Sender<()>>,
    thread: Option<JoinHandle<()>>,
}

const NOT_FOUND: &[u8] = b"HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\nContent-Length: 21\r\nConnection: close\r\n\r\n{\"error\":\"not_found\"}";

impl SilentServer {
    fn start() -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let addr = listener.local_addr().expect("addr");
        let held = Arc::new(AtomicBool::new(false));
        let stop = Arc::new(AtomicBool::new(false));
        let (release, released) = mpsc::channel::<()>();
        let (h, s) = (Arc::clone(&held), Arc::clone(&stop));
        let thread = std::thread::spawn(move || {
            for conn in listener.incoming() {
                if s.load(Ordering::SeqCst) {
                    break;
                }
                let Ok(mut stream) = conn else { continue };
                if request_path(&mut stream)
                    .is_some_and(|p| p.ends_with("/protocol/openid-connect/certs"))
                {
                    h.store(true, Ordering::SeqCst);
                    let _ = released.recv_timeout(Duration::from_secs(10));
                    break; // the held stream drops here
                }
                let _ = stream.write_all(NOT_FOUND); // validation needs no other endpoint
            }
        });
        Self {
            addr,
            held,
            stop,
            release: Some(release),
            thread: Some(thread),
        }
    }

    /// Whether the JWKS request reached the hold — without it the timing proves nothing.
    fn held(&self) -> bool {
        self.held.load(Ordering::SeqCst)
    }
}

/// The request target of one HTTP/1.1 request, read up to the end of its headers (≤ 16 KiB, 5 s).
fn request_path(stream: &mut TcpStream) -> Option<String> {
    stream.set_read_timeout(Some(Duration::from_secs(5))).ok()?;
    let mut head = Vec::new();
    let mut byte = [0u8; 1];
    while !head.ends_with(b"\r\n\r\n") && head.len() < 16 * 1024 {
        if stream.read(&mut byte).ok()? == 0 {
            return None;
        }
        head.push(byte[0]);
    }
    String::from_utf8_lossy(&head)
        .split_whitespace()
        .nth(1)
        .map(str::to_owned)
}

impl Drop for SilentServer {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        drop(self.release.take()); // ends the hold
        if !self.held() {
            // wakes an accept still waiting — only then: a refused connect to a closed port costs ≈2 s on Windows
            let _ = TcpStream::connect(self.addr);
        }
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

#[tokio::test]
async fn jwks_read_timeout_configured_value_reaches_fetch() {
    let server = SilentServer::start();
    let url = format!("http://{}", server.addr);
    let mut config = KeycloakConfig::new(&url, "r", "c").expect("config");
    config.read_timeout = Duration::from_secs(1);
    let kc = KeycloakClient::new(config).expect("client");
    // A well-formed RS256 header with a kid gets the validator as far as loading the key set; the signature is never reached.
    let b64 = base64::engine::general_purpose::URL_SAFE_NO_PAD;
    let token = format!(
        "{}.{}.{}",
        b64.encode(r#"{"alg":"RS256","kid":"k1","typ":"JWT"}"#),
        b64.encode(format!(
            r#"{{"sub":"u","iss":"{url}/realms/r","aud":"c","typ":"Bearer","exp":4102444800}}"#
        )),
        b64.encode("not-a-signature")
    );

    let start = Instant::now();
    let r = kc.auth().validate(&token).await;
    let took = start.elapsed();

    // Every library default lies outside [800, 4000] ms (reqwest: no timeout — only the 10 s hold ends the call),
    // so a dropped hand-over fails here.
    assert!(
        server.held(),
        "the JWKS request never reached the silent endpoint (got {r:?} after {} ms)",
        took.as_millis()
    );
    assert!(
        matches!(r, Err(KeycloakError::Transport(_))),
        "validate must fail with the Transport variant, got {r:?} after {} ms",
        took.as_millis()
    );
    assert!(
        took >= Duration::from_millis(800) && took <= Duration::from_millis(4000),
        "the configured 1 s read timeout must end the JWKS fetch within [800, 4000] ms, took {} ms",
        took.as_millis()
    );
    drop(server);
}
