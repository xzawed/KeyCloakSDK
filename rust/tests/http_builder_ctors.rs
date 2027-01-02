//! The low-level constructors that take a `reqwest::ClientBuilder` (`with_http_builder`) — the SDK finishes the client, so
//! the redirect policy is the SDK's, not the caller's. The deprecated `new` takes a finished `reqwest::Client`, and reqwest
//! has no API to check or change the policy of one; its rows here are the control that shows the probe sees a followed redirect.

use async_trait::async_trait;
use keycloak_sdk::jwks::JwksStore;
use keycloak_sdk::reqwest::redirect::Policy;
use keycloak_sdk::reqwest::{Client, ClientBuilder, Proxy};
use keycloak_sdk::{
    AdminClient, AuthClient, ClientCredentialsTokenProvider, JwtValidator, KeycloakConfig,
    KeycloakError, OidcEndpoints, TokenProvider,
};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use wiremock::matchers::any;
use wiremock::{Mock, MockServer, Request, ResponseTemplate};

const LANES: [&str; 5] = ["provider", "auth", "admin", "admin raw()", "jwks"];

/// A change made to a config after `KeycloakConfig::new` accepted it.
type Change = fn(&mut KeycloakConfig);

struct Stub;
#[async_trait]
impl TokenProvider for Stub {
    async fn access_token(&self) -> Result<String, KeycloakError> {
        Ok("AT".to_string())
    }
}

fn config(server_url: &str) -> KeycloakConfig {
    KeycloakConfig::new(server_url, "r", "c")
        .unwrap()
        .with_client_secret("s")
}

/// A server that answers every request as a working Keycloak would, so a lane that reaches it succeeds.
async fn keycloak() -> MockServer {
    keycloak_after(Duration::ZERO).await
}

async fn keycloak_after(delay: Duration) -> MockServer {
    let server = MockServer::start().await;
    Mock::given(any())
        .respond_with(move |req: &Request| {
            let body = match req.url.path().rsplit('/').next().unwrap() {
                "token" => r#"{"access_token":"AT","token_type":"Bearer","expires_in":300}"#,
                "certs" => r#"{"keys":[{"kty":"RSA","kid":"k","n":"AQAB","e":"AQAB"}]}"#,
                _ => r#"{"id":"u1","realm":"r"}"#,
            };
            ResponseTemplate::new(200)
                .set_body_raw(body, "application/json")
                .set_delay(delay)
        })
        .mount(&server)
        .await;
    server
}

/// A server that redirects every request to the same path on `target`.
async fn redirector(status: u16, target: &MockServer) -> MockServer {
    let server = MockServer::start().await;
    let target = target.uri();
    Mock::given(any())
        .respond_with(move |req: &Request| {
            ResponseTemplate::new(status)
                .insert_header("location", format!("{target}{}", req.url.path()).as_str())
        })
        .mount(&server)
        .await;
    server
}

async fn hits(server: &MockServer) -> usize {
    server.received_requests().await.unwrap().len()
}

fn auth_parts(cfg: &KeycloakConfig) -> (OidcEndpoints, JwtValidator) {
    let endpoints = OidcEndpoints::new(cfg);
    let jwks =
        JwksStore::with_http_builder(endpoints.jwks(), ClientBuilder::new(), 30).expect("jwks");
    let validator = JwtValidator::new(cfg, &endpoints, jwks).expect("validator");
    (endpoints, validator)
}

/// Sends one request through `lane`, wired with `with_http_builder`. `Ok` when the lane got a usable answer.
async fn via_builder(
    lane: &str,
    cfg: KeycloakConfig,
    http: ClientBuilder,
) -> Result<(), KeycloakError> {
    match lane {
        "provider" => ClientCredentialsTokenProvider::with_http_builder(cfg, http)?
            .access_token()
            .await
            .map(drop),
        "auth" => {
            let (endpoints, validator) = auth_parts(&cfg);
            AuthClient::with_http_builder(cfg, endpoints, http, validator)?
                .refresh("rt")
                .await
                .map(drop)
        }
        "admin" => AdminClient::with_http_builder(&cfg, http, Arc::new(Stub))?
            .get_user("u1")
            .await
            .map(drop),
        "admin raw()" => AdminClient::with_http_builder(&cfg, http, Arc::new(Stub))?
            .raw()
            .realm_get("r")
            .await
            .map(drop)
            .map_err(|e| KeycloakError::Transport(format!("raw: {e:?}"))),
        "jwks" => JwksStore::with_http_builder(OidcEndpoints::new(&cfg).jwks(), http, 30)?
            .get_key("k")
            .await
            .map(drop),
        other => panic!("unknown lane {other}"),
    }
}

/// The same request through the deprecated `new`, with a client the caller finished.
#[allow(deprecated)]
async fn via_client(lane: &str, url: &str, http: Client) -> Result<(), KeycloakError> {
    let cfg = config(url);
    match lane {
        "provider" => ClientCredentialsTokenProvider::new(cfg, http)
            .access_token()
            .await
            .map(drop),
        "auth" => {
            let (endpoints, validator) = auth_parts(&cfg);
            AuthClient::new(cfg, endpoints, http, validator)?
                .refresh("rt")
                .await
                .map(drop)
        }
        "admin" => AdminClient::new(&cfg, http, Arc::new(Stub))
            .get_user("u1")
            .await
            .map(drop),
        "admin raw()" => AdminClient::new(&cfg, http, Arc::new(Stub))
            .raw()
            .realm_get("r")
            .await
            .map(drop)
            .map_err(|e| KeycloakError::Transport(format!("raw: {e:?}"))),
        "jwks" => JwksStore::new(OidcEndpoints::new(&cfg).jwks(), http, 30)
            .get_key("k")
            .await
            .map(drop),
        other => panic!("unknown lane {other}"),
    }
}

/// Every lane, every redirect status, two callers: one who left reqwest's default policy (follow up to 10) and one who
/// asked for following. Neither reaches the other origin; the request itself went out and failed.
#[tokio::test]
async fn a_builder_never_follows_a_redirect_whatever_policy_it_carries() {
    let mut wrong = Vec::new();
    for status in [301, 302, 303, 307, 308] {
        for lane in LANES {
            for asked in [false, true] {
                let other = keycloak().await;
                let front = redirector(status, &other).await;
                let http = match asked {
                    false => ClientBuilder::new(),
                    true => ClientBuilder::new().redirect(Policy::limited(10)),
                };
                let result = via_builder(lane, config(&front.uri()), http).await;
                let seen = (hits(&front).await, hits(&other).await, result.is_err());
                if seen != (1, 0, true) {
                    wrong.push(format!("{lane} {status} asked={asked}: {seen:?}"));
                }
            }
        }
    }
    assert!(
        wrong.is_empty(),
        "want (1 request to the redirector, 0 to the other origin, an error): {wrong:#?}"
    );
}

/// Control — the same probe with a finished client does see the other origin reached, so the zeroes above are not a probe
/// that cannot count. It also pins what the deprecation note says about `new`.
#[tokio::test]
async fn a_finished_client_follows_the_redirect_in_every_lane() {
    for lane in LANES {
        let other = keycloak().await;
        let front = redirector(307, &other).await;
        let result = via_client(lane, &front.uri(), Client::new()).await;
        assert!(
            result.is_ok() && hits(&other).await == 1,
            "{lane}: a finished client keeps its own policy, got {result:?}"
        );
    }
}

/// Without a redirect every lane works, and what the caller set on the builder is kept: the `User-Agent` and a default
/// header arrive on each request.
#[tokio::test]
async fn the_rest_of_the_builder_is_kept() {
    for lane in LANES {
        let server = keycloak().await;
        let http = ClientBuilder::new().user_agent("my-app/1").default_headers(
            [("x-tenant".parse().unwrap(), "t1".parse().unwrap())]
                .into_iter()
                .collect(),
        );
        via_builder(lane, config(&server.uri()), http)
            .await
            .unwrap_or_else(|e| panic!("{lane}: {e:?}"));
        let requests = server.received_requests().await.unwrap();
        assert_eq!(requests.len(), 1, "{lane}");
        for (name, want) in [("user-agent", "my-app/1"), ("x-tenant", "t1")] {
            assert_eq!(
                requests[0].headers.get(name).map(|v| v.to_str().unwrap()),
                Some(want),
                "{lane} {name}"
            );
        }
    }
}

/// The timeouts are the builder's. A short one ends the call although the config allows 30 s, and a short one in the config
/// does nothing — applying it would replace, unseen, what the caller set.
#[tokio::test]
async fn the_timeouts_are_the_builders_not_the_configs() {
    for lane in LANES {
        let server = keycloak_after(Duration::from_secs(20)).await;
        let http = ClientBuilder::new().timeout(Duration::from_millis(200));
        let started = Instant::now();
        let result = via_builder(lane, config(&server.uri()), http).await;
        assert!(
            result.is_err() && started.elapsed() < Duration::from_secs(10),
            "{lane}: the builder's 200 ms must end the call, got {result:?} after {:?}",
            started.elapsed()
        );

        let server = keycloak_after(Duration::from_millis(400)).await;
        let mut cfg = config(&server.uri());
        cfg.read_timeout = Duration::from_millis(50);
        let http = ClientBuilder::new().timeout(Duration::from_secs(20));
        let result = via_builder(lane, cfg, http).await;
        assert!(
            result.is_ok(),
            "{lane}: the config's 50 ms must not apply, got {result:?}"
        );
    }
}

/// A proxy on the builder carries the request — `kc.invalid` resolves nowhere, so only the proxy can have received it.
#[tokio::test]
async fn a_proxy_on_the_builder_is_used() {
    for lane in LANES {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let proxy = Proxy::all(format!("http://{}", listener.local_addr().unwrap())).unwrap();
        let first_line = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            let mut head = vec![0; 4096];
            let n = stream.read(&mut head).await.unwrap();
            stream
                .write_all(b"HTTP/1.1 503 Service Unavailable\r\ncontent-length: 0\r\nconnection: close\r\n\r\n")
                .await
                .unwrap();
            let head = String::from_utf8_lossy(&head[..n]).into_owned();
            head.lines().next().unwrap_or_default().to_owned()
        });
        let result = via_builder(
            lane,
            config("http://kc.invalid"),
            ClientBuilder::new().proxy(proxy),
        )
        .await;
        assert!(result.is_err(), "{lane}: the proxy answered 503");
        let line = tokio::time::timeout(Duration::from_secs(5), first_line)
            .await
            .unwrap_or_else(|_| panic!("{lane}: nothing reached the proxy, got {result:?}"))
            .unwrap();
        assert!(line.contains(" http://kc.invalid/"), "{lane}: {line}");
    }
}

/// admin asks for uncompressed bodies on `raw()` too — only the client's default headers reach the crate's own requests.
/// (That a compressed body is not inflated needs a build with reqwest's `gzip`: `tests/gzip_consumer`.)
#[tokio::test]
async fn admin_asks_for_identity_even_when_the_builder_asked_for_gzip() {
    for lane in ["admin", "admin raw()"] {
        let server = keycloak().await;
        let http = ClientBuilder::new().default_headers(
            [("accept-encoding".parse().unwrap(), "gzip".parse().unwrap())]
                .into_iter()
                .collect(),
        );
        via_builder(lane, config(&server.uri()), http)
            .await
            .unwrap();
        let requests = server.received_requests().await.unwrap();
        let sent: Vec<_> = requests[0]
            .headers
            .get_all("accept-encoding")
            .iter()
            .collect();
        assert_eq!(sent, ["identity"], "{lane}");
    }
}

/// The three constructors that take a config read it again — its fields are public, so they can change after
/// `KeycloakConfig::new`. `new` could not refuse (the provider and admin return `Self`, not a `Result`).
#[tokio::test]
async fn a_config_changed_after_new_is_refused() {
    let changed: [(&str, Change, &str); 4] = [
        (
            "scheme",
            |c| c.server_url = "ftp://kc".into(),
            "server_url must be an absolute http(s) URL: scheme must be http or https",
        ),
        (
            "userinfo",
            |c| c.server_url = "https://u:p@kc".into(),
            "server_url must be an absolute http(s) URL: userinfo not allowed",
        ),
        (
            "dot realm",
            |c| c.realm = "..".into(),
            r#"realm cannot be "." or "..""#,
        ),
        ("blank realm", |c| c.realm = " ".into(), "realm"),
    ];
    for (name, change, want) in changed {
        let good = config("https://kc");
        let mut bad = good.clone();
        change(&mut bad);
        let (endpoints, validator) = auth_parts(&good);
        let results = [
            (
                "provider",
                ClientCredentialsTokenProvider::with_http_builder(
                    bad.clone(),
                    ClientBuilder::new(),
                )
                .map(drop),
            ),
            (
                "auth",
                AuthClient::with_http_builder(
                    bad.clone(),
                    endpoints,
                    ClientBuilder::new(),
                    validator,
                )
                .map(drop),
            ),
            (
                "admin",
                AdminClient::with_http_builder(&bad, ClientBuilder::new(), Arc::new(Stub))
                    .map(drop),
            ),
        ];
        for (lane, result) in results {
            assert!(
                matches!(&result, Err(KeycloakError::Config(m)) if m.starts_with(want)),
                "{lane} · {name}: {result:?}"
            );
        }
    }
}

/// …and puts an accepted `server_url` back in its canonical form: a trailing `/` would have sent `//realms/…`.
#[tokio::test]
async fn a_changed_server_url_is_made_canonical_again() {
    let server = keycloak().await;
    let mut cfg = config(&server.uri());
    cfg.server_url = format!("{}//", server.uri().replace("http://", "HTTP://"));
    ClientCredentialsTokenProvider::with_http_builder(cfg.clone(), ClientBuilder::new())
        .unwrap()
        .access_token()
        .await
        .unwrap();
    let admin = AdminClient::with_http_builder(&cfg, ClientBuilder::new(), Arc::new(Stub)).unwrap();
    admin.get_user("u1").await.unwrap();
    admin.raw().realm_get("r").await.unwrap();
    let paths: Vec<String> = server
        .received_requests()
        .await
        .unwrap()
        .iter()
        .map(|r| r.url.path().to_string())
        .collect();
    assert_eq!(
        paths,
        [
            "/realms/r/protocol/openid-connect/token",
            "/admin/realms/r/users/u1",
            "/admin/realms/r",
        ]
    );
}

/// A builder reqwest cannot build is a `Config` error from each constructor, not a panic or an error at the first request.
#[tokio::test]
async fn a_builder_that_cannot_be_built_is_a_config_error() {
    for lane in LANES {
        let http = ClientBuilder::new().user_agent("bad\nagent");
        let result = via_builder(lane, config("https://kc.invalid"), http).await;
        assert!(
            matches!(&result, Err(KeycloakError::Config(m)) if m == "http client: builder error: failed to parse header value"),
            "{lane}: {result:?}"
        );
    }
}
