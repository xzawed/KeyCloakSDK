//! Every request the SDK's own client sends carries one `User-Agent`, `keycloak-sdk-rust/<crate version>` — reqwest sends
//! none by default.

use base64::Engine;
use keycloak_sdk::{KeycloakClient, KeycloakConfig};
use wiremock::matchers::any;
use wiremock::{Mock, MockServer, Request, ResponseTemplate};

#[tokio::test]
async fn every_lane_sends_the_sdk_user_agent() {
    let server = MockServer::start().await;
    Mock::given(any())
        .respond_with(|req: &Request| {
            let body = match req.url.path().rsplit('/').next().unwrap() {
                "token" => r#"{"access_token":"AT","token_type":"Bearer","expires_in":300}"#,
                "introspect" => r#"{"active":false}"#,
                "certs" => r#"{"keys":[]}"#,
                "logout" => return ResponseTemplate::new(204),
                _ => r#"{"id":"u1"}"#,
            };
            ResponseTemplate::new(200).set_body_raw(body, "application/json")
        })
        .mount(&server)
        .await;
    let config = KeycloakConfig::new(server.uri(), "r", "c")
        .unwrap()
        .with_client_secret("s");
    let kc = KeycloakClient::new(config).unwrap();
    kc.auth().client_credentials_token().await.unwrap();
    kc.auth().introspect("t").await.unwrap();
    kc.auth().logout("rt").await.unwrap();
    let b64 = |s: &str| base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(s);
    let forged = format!(
        "{}.{}.c2ln",
        b64(r#"{"alg":"RS256","kid":"k1"}"#),
        b64(r#"{"sub":"u"}"#)
    );
    kc.auth().validate(&forged).await.unwrap_err();
    kc.admin().get_user("u1").await.unwrap();

    let want = concat!("keycloak-sdk-rust/", env!("CARGO_PKG_VERSION"));
    let sent: Vec<(String, String)> = server
        .received_requests()
        .await
        .unwrap()
        .iter()
        .map(|r| {
            let lane = r.url.path().rsplit('/').next().unwrap().to_owned();
            let agent = r.headers.get("user-agent").map(|v| v.to_str().unwrap());
            (lane, agent.unwrap_or("<none>").to_owned())
        })
        .collect();
    let lanes = ["token", "introspect", "logout", "certs", "token", "u1"];
    assert_eq!(sent, lanes.map(|l| (l.to_owned(), want.to_owned())));
}
