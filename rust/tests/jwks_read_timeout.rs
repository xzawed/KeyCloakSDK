//! The configured read timeout reaches the JWKS fetch (registry `configured-timeout-not-propagated`).
//!
//! `KeycloakClient::new` hands the one shared `reqwest::Client` — `.timeout(config.read_timeout)` — to `JwksStore`
//! (`client.rs`). Before this test the unit suite stayed green with the JWKS store given a client without that timeout
//! (`scripts/probe.sh` SILENT, 2026-12-04). Measured through `KeycloakClient::new` → `auth().validate()` against a server
//! that accepts and writes nothing (2026-12-04): 1,015 ms as wired; with the hand-over dropped (a JWKS client without
//! `.timeout`) 10,003 ms — the server's 10 s hold.
use base64::Engine;
use keycloak_sdk::{KeycloakClient, KeycloakConfig, KeycloakError};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, mpsc};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

/// Accepts the JWKS connection and writes nothing for up to 10 s, then closes it. Dropping it releases the held
/// connection at once and joins the server thread, so nothing outlives the test (a panicking assertion included).
struct SilentServer {
    addr: SocketAddr,
    accepted: Arc<AtomicBool>,
    release: Option<mpsc::Sender<()>>,
    thread: Option<JoinHandle<()>>,
}

impl SilentServer {
    fn start() -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let addr = listener.local_addr().expect("addr");
        let accepted = Arc::new(AtomicBool::new(false));
        let (release, released) = mpsc::channel::<()>();
        let flag = Arc::clone(&accepted);
        let thread = std::thread::spawn(move || {
            // A cold load opens one connection; validation asks for nothing but the JWKS.
            if let Ok((stream, _)) = listener.accept() {
                flag.store(true, Ordering::SeqCst);
                let _ = released.recv_timeout(Duration::from_secs(10));
                drop(stream);
            }
        });
        Self {
            addr,
            accepted,
            release: Some(release),
            thread: Some(thread),
        }
    }
}

impl Drop for SilentServer {
    fn drop(&mut self) {
        drop(self.release.take()); // ends the hold
        if !self.accepted.load(Ordering::SeqCst) {
            let _ = TcpStream::connect(self.addr); // wakes an accept that never got the JWKS request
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
