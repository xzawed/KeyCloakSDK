//! The rules for the extra query parameters of an authorization request
//! (`AuthClient::create_authorization_request_with_params`). They live here, not in `auth.rs`, for the reason
//! `redirect_uri.rs` does: `auth.rs` is the network boundary and is left out of unit coverage. They only judge.
// 등록부 audit-1218-extensibility 의 첫 조각.
//
// 이름이 ASCII 인 까닭 — Keycloak 은 파라미터 이름을 대소문자 없이 비교하고(같은 이름이 두 번이면 invalid_request) Java 는
// U+017F 를 `S` 로 접는다. 값의 검사는 없다 — `&str` 은 늘 올바른 UTF-8 이라 나머지 여덟 언어가 거부하는 값을 담을 수 없다.

use crate::error::{KeycloakError, Result};

/// What an extra parameter cannot be, in lower case: the eight the SDK sets itself, those that replace the request or
/// move its answer, and the secrets a URL would only leak.
const RESERVED: [&str; 15] = [
    "response_type",
    "client_id",
    "redirect_uri",
    "scope",
    "state",
    "nonce",
    "code_challenge",
    "code_challenge_method",
    "request",
    "request_uri",
    "response_mode",
    "client_secret",
    "client_assertion",
    "client_assertion_type",
    "code_verifier",
];

/// Entry by entry in the given order: the name's characters, a reserved name, a name given before — the last two ignoring
/// ASCII case. The messages quote a well-formed name, never a value.
pub(crate) fn check_extra_params(extra_params: &[(&str, &str)]) -> Result<()> {
    for (i, (name, _)) in extra_params.iter().enumerate() {
        let same = |other: &str| other.eq_ignore_ascii_case(name);
        let refused = if !well_formed(name) {
            "invalid extra authorization parameter name".to_string()
        } else if RESERVED.into_iter().any(same) {
            format!("extra authorization parameter not allowed: {name}")
        } else if extra_params[..i].iter().any(|(earlier, _)| same(earlier)) {
            format!("duplicate extra authorization parameter: {name}")
        } else {
            continue;
        };
        return Err(KeycloakError::Config(refused));
    }
    Ok(())
}

/// One or more of RFC 3986's unreserved characters, `A-Z a-z 0-9 . _ ~ -`.
fn well_formed(name: &str) -> bool {
    !name.is_empty()
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'~' | b'-'))
}

#[cfg(test)]
mod tests {
    // 공개 메서드(`create_authorization_request_with_params`)로 잰다 — 규칙과 배선을 함께 본다.
    use crate::client::KeycloakClient;
    use crate::config::KeycloakConfig;
    use crate::error::{KeycloakError, Result};
    use crate::tokens::AuthorizationRequest;
    use std::collections::{BTreeMap, BTreeSet};
    use wiremock::MockServer;

    const NAME: &str = "invalid extra authorization parameter name";
    const CONFIG_REDIRECT: &str = "https://app/config-cb";
    const CALL_REDIRECT: &str = "https://app/call-cb";
    const SDK_PARAMS: [&str; 8] = [
        "response_type",
        "client_id",
        "redirect_uri",
        "scope",
        "state",
        "nonce",
        "code_challenge",
        "code_challenge_method",
    ];

    fn reserved(name: &str) -> String {
        format!("extra authorization parameter not allowed: {name}")
    }

    fn duplicate(name: &str) -> String {
        format!("duplicate extra authorization parameter: {name}")
    }

    fn client(server_url: &str) -> KeycloakClient {
        let config = KeycloakConfig::new(server_url, "demo", "app")
            .unwrap()
            .with_redirect_uri(CONFIG_REDIRECT);
        KeycloakClient::new(config).unwrap()
    }

    fn build(
        kc: &KeycloakClient,
        redirect: Option<&str>,
        extras: &[(&str, &str)],
    ) -> Result<AuthorizationRequest> {
        kc.auth()
            .create_authorization_request_with_params(redirect, extras)
    }

    fn refusal(r: Result<AuthorizationRequest>) -> String {
        match r {
            Err(e @ KeycloakError::Config(_)) => {
                assert!(std::error::Error::source(&e).is_none(), "{e:?} has a cause");
                let KeycloakError::Config(m) = e else {
                    unreachable!()
                };
                m
            }
            other => panic!("expected KeycloakError::Config, got {other:?}"),
        }
    }

    /// URL 에 SDK 의 여덟 파라미터가 한 번씩 SDK 의 값으로, extras 가 준 값 그대로 있고, 그 밖에 아무것도 없으며, 대소문자를
    /// 무시해 같은 이름이 둘 없다.
    fn assert_carried(req: &AuthorizationRequest, redirect: &str, extras: &[(&str, &str)]) {
        let url = url::Url::parse(&req.url).expect("authorization URL");
        let pairs: Vec<(String, String)> = url.query_pairs().into_owned().collect();
        let folded: BTreeSet<String> = pairs.iter().map(|(k, _)| k.to_ascii_lowercase()).collect();
        assert_eq!(
            folded.len(),
            pairs.len(),
            "a name is on the URL twice: {url}"
        );
        assert_eq!(pairs.len(), SDK_PARAMS.len() + extras.len(), "{url}");
        let got: BTreeMap<&str, &str> = pairs
            .iter()
            .map(|(k, v)| (k.as_str(), v.as_str()))
            .collect();
        for name in SDK_PARAMS {
            assert!(!got[name].is_empty(), "{name} is empty: {url}");
        }
        let sdk = [
            ("response_type", "code"),
            ("client_id", "app"),
            ("redirect_uri", redirect),
            ("scope", "openid"),
            ("state", req.state.as_str()),
            ("nonce", req.nonce.as_str()),
            ("code_challenge_method", "S256"),
        ];
        for (name, value) in sdk.iter().chain(extras) {
            assert_eq!(got.get(name), Some(value), "{name}: {url}");
        }
    }

    #[tokio::test]
    async fn accepted_values_arrive_exactly_and_no_request_is_sent() {
        let server = MockServer::start().await;
        let kc = client(&server.uri());
        let astral = format!("{}\r\n\0", char::from_u32(0x1f600).unwrap());
        let cases = [
            ("login_hint", "김 철수+a@ex.com"),
            ("prompt", "login"),
            ("kc_idp_hint", "google"),
            ("max_age", "0"),
            ("claims", r#"{"id_token":{"acr":null}}"#),
            ("ui_locales", "ko en"),
            ("acr_values", ""),
            ("kc_action", "&state=x#f%41"),
            ("Az09._~-", "every name character"),
            ("astral", astral.as_str()),
        ];
        for (redirect, sent) in [
            (None, CONFIG_REDIRECT),
            (Some(CALL_REDIRECT), CALL_REDIRECT),
        ] {
            for case in cases {
                let req = build(&kc, redirect, &[case]).unwrap_or_else(|e| panic!("{case:?}: {e}"));
                assert_carried(&req, sent, &[case]);
            }
            let req = build(&kc, redirect, &cases).expect("all together");
            assert_carried(&req, sent, &cases);
            assert!(req.url.contains("&acr_values=&"), "{}", req.url);
        }
        let _ = refusal(build(&kc, None, &[("state", "x")]));
        assert_eq!(server.received_requests().await.unwrap().len(), 0);
    }

    /// extras 가 없으면 파라미터는 기존 두 메서드가 싣는 것과 정확히 같다.
    #[tokio::test]
    async fn without_extras_the_url_has_todays_parameters() {
        let kc = client("http://kc:8080");
        assert_carried(
            &kc.auth().create_authorization_request(),
            CONFIG_REDIRECT,
            &[],
        );
        assert_carried(&build(&kc, None, &[]).unwrap(), CONFIG_REDIRECT, &[]);
        let per_call = kc
            .auth()
            .create_authorization_request_with_redirect(CALL_REDIRECT)
            .unwrap();
        assert_carried(&per_call, CALL_REDIRECT, &[]);
        assert_carried(
            &build(&kc, Some(CALL_REDIRECT), &[]).unwrap(),
            CALL_REDIRECT,
            &[],
        );
    }

    #[tokio::test]
    async fn reserved_names_are_refused_in_any_case() {
        let kc = client("http://kc:8080");
        let mut accepted = Vec::new();
        for name in [
            "response_type",
            "client_id",
            "redirect_uri",
            "scope",
            "state",
            "nonce",
            "code_challenge",
            "code_challenge_method",
            "request",
            "request_uri",
            "response_mode",
            "client_secret",
            "client_assertion",
            "client_assertion_type",
            "code_verifier",
            "Client_Id",
            "CLIENT_ID",
            "STATE",
            "Redirect_Uri",
        ] {
            match build(&kc, None, &[(name, "x")]) {
                Ok(_) => accepted.push(name),
                refused => assert_eq!(refusal(refused), reserved(name)),
            }
        }
        assert!(accepted.is_empty(), "accepted: {accepted:?}");
    }

    #[tokio::test]
    async fn a_name_outside_the_unreserved_characters_is_refused_unquoted() {
        let kc = client("http://kc:8080");
        // U+017F — Java 는 이것을 `S` 로 접는다.
        let long_s = format!("{}tate", char::from_u32(0x17f).unwrap());
        let mut accepted = Vec::new();
        for name in [
            "",
            "a b",
            "a=b",
            "a&b",
            long_s.as_str(),
            "state\n",
            "login_hint\n",
            "login_hint%00",
            "login_hint\0",
            "a+b",
            "a/b",
        ] {
            match build(&kc, None, &[(name, "x")]) {
                Ok(_) => accepted.push(name),
                refused => assert_eq!(refusal(refused), NAME, "{name:?}"),
            }
        }
        assert!(accepted.is_empty(), "accepted: {accepted:?}");
    }

    #[tokio::test]
    async fn a_name_given_twice_is_refused_ignoring_case() {
        let kc = client("http://kc:8080");
        for second in ["prompt", "PROMPT"] {
            let extras = [("prompt", "login"), ("max_age", "0"), (second, "none")];
            assert_eq!(refusal(build(&kc, None, &extras)), duplicate(second));
        }
    }

    /// redirect_uri 가 먼저이고, 항목은 준 순서대로, 항목 안에서는 이름 · 예약 · 중복의 차례다.
    #[tokio::test]
    async fn checks_run_in_order() {
        let kc = client("http://kc:8080");
        let message = |redirect, extras: &[(&str, &str)]| refusal(build(&kc, redirect, extras));
        assert!(message(Some("cb"), &[("state", "x")]).starts_with("invalid redirect_uri: "));
        assert_eq!(
            message(Some("https://app/cb#f"), &[("a b", "x")]),
            "invalid redirect_uri: a fragment is not allowed (RFC 6749 §3.1.2)"
        );
        assert_eq!(
            message(None, &[("nonce", "x"), ("a b", "x")]),
            reserved("nonce")
        );
        assert_eq!(message(None, &[("a b", "x"), ("nonce", "x")]), NAME);
        assert_eq!(
            message(None, &[("prompt", "x"), ("Prompt", "x"), ("state", "x")]),
            duplicate("Prompt")
        );
    }

    /// 거부는 값을 어디에도 싣지 않는다 — Display · Debug(원인 없음은 `refusal` 이 본다).
    #[tokio::test]
    async fn a_refusal_never_quotes_the_value() {
        let kc = client("http://kc:8080");
        let canary = "s3cr3t-CANARY-7d1f";
        for extras in [
            vec![("client_secret", canary)],
            vec![("bad name", canary)],
            vec![("prompt", canary), ("PROMPT", canary)],
        ] {
            let err = build(&kc, None, &extras).expect_err("must be refused");
            let shown = format!("{err} {err:?} {err:#?}");
            assert!(!shown.contains("CANARY"), "{shown}");
        }
    }
}
