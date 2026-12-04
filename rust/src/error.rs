//! SDK error hierarchy — errors from the underlying crates are converted into this enum at the boundary.
use thiserror::Error;

pub type Result<T> = std::result::Result<T, KeycloakError>;

#[derive(Debug, Error)]
#[non_exhaustive]
pub enum KeycloakError {
    #[error("configuration error: {0}")]
    Config(String),
    #[error("authentication error: {message}")]
    Auth {
        message: String,
        /// The RFC 6749 §5.2 `error` **code only** (e.g. `invalid_grant`) — `None` when it is not code-shaped.
        /// ⚠️ `error_description` and `error_uri` are not carried: they are the server's free-form prose and can echo
        /// back a token it received (`tests/hostile_token_response.rs`).
        oauth_error: Option<String>,
    },
    #[error("transport error: {0}")]
    Transport(String),
    #[error("admin error: {0}")]
    Admin(#[from] AdminError),
    #[error("token validation error: {0}")]
    TokenValidation(String),
}

#[derive(Debug, Error)]
pub enum AdminError {
    #[error("not found")]
    NotFound,
    #[error("conflict")]
    Conflict,
    #[error("forbidden")]
    Forbidden,
    #[error("admin HTTP {status}")]
    Other { status: u16 },
}

impl KeycloakError {
    /// Maps an HTTP status code (u16) to an admin error (the single point for every admin boundary conversion).
    pub fn from_admin_status(status: u16) -> Self {
        let inner = match status {
            404 => AdminError::NotFound,
            409 => AdminError::Conflict,
            403 => AdminError::Forbidden,
            _ => AdminError::Other { status },
        };
        KeycloakError::Admin(inner)
    }
}

/// 서버 오류 본문의 `error` 를 **코드 모양(`[a-z_]{1,64}` — 나머지 여덟과 같다)이고 그 요청이 보낸 비밀(`sent`)과
/// 겹치지 않을 때만** `oauth_error` 로 옮긴다(토큰·provider 두 경로 공용). RFC 6749 §5.2 와 등록된 확장 코드는 전부
/// 그 모양이다(`invalid_grant`·`slow_down`).
/// ⚠️ 그 모양이 아닌 값은 코드가 아니라 서버의 자유 서술이다 — 받은 토큰을 `error` 자리에 되울린 응답이
/// `{:?}` 로 원문 그대로 찍혔다(실측 2026-09-26, `tests/hostile_token_response.rs` 의 `e3`). ⚠️ 소문자뿐인 시크릿은
/// 그 모양이다 — 되울린 `echoedlowersecret` 이 `oauth_error` 와 `{:?}` 에 실렸다(실측 2026-11-11,
/// `tests/oauth_error_code_echo.rs`). 겹침(어느 쪽도 다른 쪽을 품지 않음 — ASCII 대소문자는 무시한다)은 잘린 · 덧붙은 ·
/// 소문자로 바뀐 되울림도 막고, 그 값은 비밀이 등록 코드의 조각일 때(`client`) 그 코드를 잃는 것이다. 빈 비밀(공개
/// 클라이언트)은 비교하지 않는다 — 빈 문자열은 모든 코드의 조각이다.
pub(crate) fn oauth_error_code(raw: &str, sent: &[&str]) -> Option<String> {
    let code_shaped = !raw.is_empty()
        && raw.len() <= 64
        && raw.bytes().all(|b| b.is_ascii_lowercase() || b == b'_');
    // A–Z 만 a–z 로 접는다 — 아홉 언어가 같은 답을 낸다(유니코드 소문자는 U+212A KELVIN SIGN 을 `k` 로 바꾼다).
    let echoed = sent
        .iter()
        .filter(|secret| !secret.is_empty())
        .any(|secret| {
            let folded = secret.to_ascii_lowercase();
            raw.contains(folded.as_str()) || folded.contains(raw)
        });
    (code_shaped && !echoed).then(|| raw.to_string())
}

/// 토큰·introspection 본문의 OAuth `error` 를 코드 후보로 — 본문이 JSON 객체이고 그 멤버가 **비지 않은 JSON 문자열**일 때만 그
/// 값이다(코드는 [`oauth_error_code`] 를 거친다).
pub(crate) fn oauth_error_member(body: &serde_json::Value) -> Option<&str> {
    body.get("error")
        .and_then(serde_json::Value::as_str)
        .filter(|error| !error.is_empty())
}

/// 토큰·introspection 본문이 OAuth 오류를 이름하는가 — JSON 객체이고 그 `error` 가 있고 null 도 `""` 도 아니다. 숫자·객체·배열·
/// 불리언도 이름한다(코드는 없다 — [`oauth_error_member`] 가 `None`. 등록부 `token-response-residual-divergence` A — 예전에는
/// 보지 않아 같이 온 토큰·`active` 를 썼다). 성공 상태로 온 본문이 이것을 가지면 그 레인은 400 의 `error` 와 같은 길로 실패하고,
/// 같이 온 `access_token`·`active` 는 쓰지 않는다 — 아홉 언어 같은 규칙(등록부 `auth-2xx-error-code-divergent`, 토큰·provider
/// 두 경로 공용). 고치기 전에는 그 토큰을 돌려주고 캐시해 admin 요청에 실었고, introspect 는 active=true 였다. 객체가 아닌
/// 본문은 `false` 다. 중복 키는 serde_json 이 마지막 값을 남긴다.
pub(crate) fn names_oauth_error(body: &serde_json::Value) -> bool {
    match body.get("error") {
        None | Some(serde_json::Value::Null) => false,
        Some(serde_json::Value::String(error)) => !error.is_empty(),
        Some(_) => true,
    }
}

/// 200 토큰 응답이 `application/json` 이 아닐 때 그 `Auth` 문구의 끝 — 아홉 언어가 같은 끝말이다(받은 값은 싣지 않는다).
pub(crate) const TOKEN_CONTENT_TYPE_REFUSED: &str =
    "token response Content-Type is not application/json";

/// 토큰 응답의 미디어 타입이 `application/json` 인가(RFC 6749 §5.1) — 첫 `;` 앞을 SP·HTAB 만 떼고 ASCII 대소문자를 무시해
/// 견준다. 헤더가 없거나 그 값이 보이는 ASCII 가 아니면 아니다. 이 답을 언제 쓰는지는 [`token_content_type_refused`] 와
/// (introspection) [`introspection_content_type_refused`] 가 정한다.
pub(crate) fn token_content_type_is_json(headers: &reqwest::header::HeaderMap) -> bool {
    headers
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .is_some_and(|value| {
            value
                .split(';')
                .next()
                .unwrap_or_default()
                .trim_matches([' ', '\t'])
                .eq_ignore_ascii_case("application/json")
        })
}

/// 그랜트의 200 토큰 응답을 Content-Type 때문에 거부하는가 — 200 이고 `error` 를 싣지 않고(`carries_error`) JSON 으로
/// 이름 붙지 않았으며(`json_labelled`) 본문이 JSON 객체일 때다(RFC 6749 §5.1). oauth2 5.0 은 헤더가 **있을 때만**
/// 보고(`check_response_body`) provider 는 보지 않아, 헤더 없는 200 · `text/plain` 200 의 토큰을 썼다(실측 main 9b1b097d,
/// `tests/token_content_type.rs`). 오류 응답(오류 상태 · `error` 를 실은 200)은 Content-Type 과
/// 무관하게 그 코드를 싣고, JSON 객체로 풀리지 않는 본문은 지금의 판정 그대로다 — 남은 200(토큰이 될 객체)만 여기서
/// 본다. 그랜트 셋(`auth.rs` 의 `CappedHttp`)과 provider 가 이 함수 하나를 쓴다. 받은 값은 싣지 않는다.
pub(crate) fn token_content_type_refused(
    status: reqwest::StatusCode,
    carries_error: bool,
    json_labelled: bool,
    body: Option<&serde_json::Value>,
) -> bool {
    status == reqwest::StatusCode::OK
        && !carries_error
        && !json_labelled
        && body.is_some_and(serde_json::Value::is_object)
}

/// Content-Type 거부의 `Auth` — `{request} failed:` 뒤에 [`TOKEN_CONTENT_TYPE_REFUSED`] 를 붙이고 `oauth_error` 는 없다.
pub(crate) fn token_content_type_error(request: &str) -> KeycloakError {
    content_type_error(request, TOKEN_CONTENT_TYPE_REFUSED)
}

/// 200 introspection 응답이 `application/json` 이 아닐 때 그 `Auth` 문구의 끝 — 아홉 언어가 같은 끝말이다(받은 값은 싣지 않는다).
pub(crate) const INTROSPECTION_CONTENT_TYPE_REFUSED: &str =
    "introspection response Content-Type is not application/json";

/// introspection 의 200 을 Content-Type 때문에 거부하는가 — 200 이고 `error` 를 싣지 않고(`carries_error`) JSON 으로 이름
/// 붙지 않았을 때다(헤더 없음 포함 — [`token_content_type_is_json`]). [`token_content_type_refused`] 와 달리 본문 모양을 보지
/// 않는다 — JSON 객체가 아닌 200 도 이 끝말로 거부하고, 본문 해석보다 먼저다(계약 I3 · I4). oauth2 5.0 은 헤더가 **있을
/// 때만** 보고 `application/jsonx` 를 받아, 헤더 없는 200 과 `application/jsonx` 200 이 introspection 결과였다(실측 main
/// 7d942fe2, `tests/introspection_content_type.rs`). 오류 응답(오류 상태 · `error` 를 실은 200)은 Content-Type 과 무관하게
/// 그 코드를 싣는다.
pub(crate) fn introspection_content_type_refused(
    status: reqwest::StatusCode,
    carries_error: bool,
    json_labelled: bool,
) -> bool {
    status == reqwest::StatusCode::OK && !carries_error && !json_labelled
}

/// Content-Type 거부의 `Auth` — `{request} failed: {refused}`, `oauth_error` 는 없다(`refused` 는 끝말 상수 하나).
pub(crate) fn content_type_error(request: &str, refused: &str) -> KeycloakError {
    KeycloakError::Auth {
        message: format!("{request} failed: {refused}"),
        oauth_error: None,
    }
}

/// 상한 클라이언트(`auth.rs` 의 `CappedHttp`)가 200 을 Content-Type 때문에 거부하는가 — 거부면 그 끝말(표식이자 문구의 끝),
/// 아니면 `None`. 그랜트(`grant`)는 [`token_content_type_refused`] · [`TOKEN_CONTENT_TYPE_REFUSED`], introspection 은
/// [`introspection_content_type_refused`] · [`INTROSPECTION_CONTENT_TYPE_REFUSED`] 다. 판정이 여기 있는 이유: `auth.rs` 는 통합
/// 전용 경계라 실서버가 닿지 않는 거부 갈래를 거기 두면 통합 커버리지 하한이 깎인다(단위 시험이 이 함수를 잰다).
pub(crate) fn content_type_refusal(
    grant: bool,
    status: reqwest::StatusCode,
    carries_error: bool,
    json_labelled: bool,
    body: Option<&serde_json::Value>,
) -> Option<&'static str> {
    if grant {
        token_content_type_refused(status, carries_error, json_labelled, body)
            .then_some(TOKEN_CONTENT_TYPE_REFUSED)
    } else {
        introspection_content_type_refused(status, carries_error, json_labelled)
            .then_some(INTROSPECTION_CONTENT_TYPE_REFUSED)
    }
}

/// `CappedHttp` 의 `HttpClientError::Other` 가 [`content_type_refusal`] 의 표식인가 — 그 표식이 곧 문구의 끝이다
/// ([`content_type_error`]).
pub(crate) fn is_content_type_refusal(marker: &str) -> bool {
    marker == TOKEN_CONTENT_TYPE_REFUSED || marker == INTROSPECTION_CONTENT_TYPE_REFUSED
}

/// 토큰·introspection 레인의 reqwest 오류 → 계급(auth 와 provider 두 경로 공용). 리다이렉트 실패(소비자가 준 클라이언트가
/// 따라가다 한도·정책에 걸림)는 3xx 응답들의 머리(상태와 Location)가 왔고 클라이언트가 그만둔 것이라 `Auth` 다 — 공유 클라이언트가
/// 3xx 를 그대로 받아 `Auth` 로 내는 것과 같다. reqwest 는 따라간 3xx 의 본문을 읽지 않으므로 그 본문이 끊겼어도 같다. 나머지(연결 ·
/// 타임아웃 · 본문 도중 끊김 · 요청 생성)는 `Transport` 다. ⚠️ 남은 틈: 따라가는 클라이언트가 http(s) 아닌 Location 을 만나면
/// reqwest 는 리다이렉트가 아니라 빌더 오류를 낸다(`redirect.rs:320`) — 그 3xx 는 `Transport` 로 남는다(#951 둘째 레그).
/// ⚠️ **`is_decode()` 로 가르지 말 것** — reqwest 0.12 의 `chunk()`·`bytes()` 는 본문 오류를 **전부** Decode 로 싼다
/// (`response.rs:296`·`:321`): Content-Length 보다 짧게 끊긴 본문도, 본문 도중 타임아웃도 `is_decode()` 다(단위 시험이 잰다).
/// 그래서 소비자 빌드가 켠 압축 기능(`gzip` 등) 아래의 깨진 Content-Encoding 도 `Transport` 로 남는다 — 틀이 깨진 본문과 같은
/// 계급이다(#951 독립 레그가 그 구성을 찾았다).
pub(crate) fn token_http_error(e: &reqwest::Error, message: String) -> KeycloakError {
    if e.is_redirect() {
        KeycloakError::Auth {
            message,
            oauth_error: None,
        }
    } else {
        KeycloakError::Transport(message)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn oauth_error_code_keeps_only_code_shaped_values() {
        for code in [
            "invalid_grant",
            "unauthorized_client",
            "slow_down",
            "invalid_dpop_proof",
            "consent_required",
            // `[a-z_]{1,64}` is the whole rule, as in the other eight — `_` placement is not part of it.
            "invalid__grant",
            "_invalid",
            "invalid_",
            "_",
            &"a".repeat(64),
        ] {
            assert_eq!(oauth_error_code(code, &[]).as_deref(), Some(code));
        }
        for not_code in [
            "",
            "E3-ERRCODE-CANARY-9K4D",
            "eyJhbGciOiJSUzI1NiJ9.e30.sig",
            "invalid grant",
            "abc123",
            "Invalid_grant",
            "invalid_granté",
            &"a".repeat(65),
        ] {
            assert_eq!(oauth_error_code(not_code, &[]), None, "{not_code:?}");
        }
    }

    /// The rows all nine languages share: the overlap ignores ASCII case (an IdP or proxy that echoes the secret
    /// lowercased), and the shape is exactly `[a-z_]{1,64}`. Every row is checked before the one assertion, so a
    /// failure names each row that broke.
    #[test]
    fn oauth_error_code_shared_rows() {
        // V5: U+212A KELVIN SIGN, then "ey" — built from the code point. The fold is ASCII so the nine agree; a
        // secret's non-ASCII letter is compared as itself.
        let kelvin_ey = format!("{}ey", char::from_u32(0x212A).expect("U+212A"));
        let rows: [(&str, &str, Vec<&str>, Option<&str>); 7] = [
            ("V1 a lowercased echo", "mysecret", vec!["MySecret"], None),
            (
                "V2 a truncated lowercased echo",
                "mysec",
                vec!["MySecret"],
                None,
            ),
            (
                "V3 an extended lowercased echo",
                "invalid_mysecret_x",
                vec!["MySecret"],
                None,
            ),
            (
                "V4 control",
                "invalid_grant",
                vec!["MySecret"],
                Some("invalid_grant"),
            ),
            (
                "V5 the fold is ASCII only",
                "key",
                vec![kelvin_ey.as_str()],
                Some("key"),
            ),
            (
                "V6 the shape",
                "invalid__grant",
                vec![],
                Some("invalid__grant"),
            ),
            ("V6 the shape", "_", vec![], Some("_")),
        ];
        let wrong: Vec<String> = rows
            .iter()
            .filter_map(|(row, raw, sent, want)| {
                let got = oauth_error_code(raw, sent);
                (got.as_deref() != *want)
                    .then(|| format!("{row}: {raw:?} → {got:?}, want {want:?}"))
            })
            .collect();
        assert!(wrong.is_empty(), "{wrong:#?}");
    }

    #[test]
    fn oauth_error_code_withholds_a_value_that_overlaps_a_secret_the_request_sent() {
        let cases: [(&str, &[&str], Option<&str>); 11] = [
            ("invalid_grant", &["s3cret-Value"], Some("invalid_grant")),
            ("mysecret", &["mysecret"], None),
            ("mysecret_x", &["mysecret"], None), // extended echo
            ("mysec", &["mysecret"], None),      // truncated echo
            ("secret", &["mysecret"], None),     // a suffix piece, not only a prefix
            ("yse", &["mysecret"], None),        // a middle piece
            ("x_mysecret", &["mysecret"], None), // the secret behind a prefix
            ("fresh", &["zzz", "myrefresh"], None), // a piece of a later value
            ("mysecret", &["", "other", "mysecret"], None),
            ("invalid_grant", &["", ""], Some("invalid_grant")), // an empty secret is not compared
            ("invalid_client", &["client"], None), // the price: a secret that is a piece of the code
        ];
        for (raw, sent, want) in cases {
            assert_eq!(
                oauth_error_code(raw, sent).as_deref(),
                want,
                "{raw:?} {sent:?}"
            );
        }
    }

    /// 계급은 reqwest 가 실제로 낸 오류로 잰다 — 리다이렉트 한도는 `Auth`, 연결 거부 · 끊긴 본문 · 본문 도중 타임아웃은
    /// `Transport`. ⚠️ 끊긴 본문과 본문 도중 타임아웃이 **`is_decode()`** 라는 것도 여기서 잰다 — 그래서 판정이 그것을 안 본다.
    /// 한 번 그것으로 갈랐다가 이 대조군이 끊긴 본문을 `Auth` 로 잡아냈다(#951).
    #[tokio::test]
    async fn token_http_error_classes_real_reqwest_errors() {
        use std::time::Duration;
        use wiremock::matchers::path;
        use wiremock::{Mock, MockServer, ResponseTemplate};
        let server = MockServer::start().await;
        Mock::given(path("/loop"))
            .respond_with(
                ResponseTemplate::new(307)
                    .insert_header("Location", format!("{}/loop", server.uri())),
            )
            .mount(&server)
            .await;
        let redirect = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::limited(2))
            .build()
            .expect("client")
            .get(format!("{}/loop", server.uri()))
            .send()
            .await
            .expect_err("redirect loop");
        let connect = reqwest::get("http://127.0.0.1:1")
            .await
            .expect_err("refused");
        // 머리는 오고 본문이 Content-Length 보다 짧다 — 하나는 바로 닫고(끊김), 하나는 쥐고 멈춘다(타임아웃).
        let partial = |hold: Duration| {
            let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
            let addr = listener.local_addr().expect("addr");
            let fake = std::thread::spawn(move || {
                use std::io::{Read, Write};
                let (mut s, _) = listener.accept().expect("accept");
                let _ = s.read(&mut [0u8; 4096]);
                let _ = s.write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{\"a\"",
                );
                std::thread::sleep(hold);
            });
            (format!("http://{addr}/"), fake)
        };
        let (url, fake) = partial(Duration::ZERO);
        let cut = reqwest::get(url)
            .await
            .expect("head")
            .bytes()
            .await
            .expect_err("cut body");
        fake.join().expect("fake");
        let (url, fake) = partial(Duration::from_secs(2));
        let stalled = reqwest::Client::builder()
            .timeout(Duration::from_millis(300))
            .build()
            .expect("client")
            .get(url)
            .send()
            .await
            .expect("head")
            .bytes()
            .await
            .expect_err("stalled body");
        fake.join().expect("fake");
        assert!(
            redirect.is_redirect() && connect.is_connect() && stalled.is_timeout(),
            "대조군이 의도한 갈래가 아니다"
        );
        assert!(
            cut.is_decode() && stalled.is_decode(),
            "reqwest 가 본문 오류를 Decode 로 싸지 않게 됐다 — `token_http_error` 의 주석을 다시 본다"
        );
        let class = |e: &reqwest::Error| match token_http_error(e, String::new()) {
            KeycloakError::Auth {
                oauth_error: None, ..
            } => "Auth",
            KeycloakError::Transport(_) => "Transport",
            other => panic!("{other:?}"),
        };
        assert_eq!(
            [
                class(&redirect),
                class(&connect),
                class(&cut),
                class(&stalled)
            ],
            ["Auth", "Transport", "Transport", "Transport"]
        );
    }

    #[test]
    fn maps_admin_status() {
        assert!(matches!(
            KeycloakError::from_admin_status(404),
            KeycloakError::Admin(AdminError::NotFound)
        ));
        assert!(matches!(
            KeycloakError::from_admin_status(409),
            KeycloakError::Admin(AdminError::Conflict)
        ));
        assert!(matches!(
            KeycloakError::from_admin_status(403),
            KeycloakError::Admin(AdminError::Forbidden)
        ));
        assert!(matches!(
            KeycloakError::from_admin_status(500),
            KeycloakError::Admin(AdminError::Other { status: 500 })
        ));
    }

    #[test]
    fn auth_error_display_omits_secret_and_field_carries_oauth_error() {
        let e = KeycloakError::Auth {
            message: "bad".into(),
            oauth_error: Some("invalid_client".into()),
        };
        // Display은 message만 노출(oauth_error는 프로그램 접근용) — thiserror #[error] 형식 검증.
        assert_eq!(e.to_string(), "authentication error: bad");
        // 변형만이 아니라 oauth_error의 정확한 값이 보존되는지 검증한다(감사: vacuous 정정).
        let KeycloakError::Auth { oauth_error, .. } = &e else {
            panic!("expected Auth variant");
        };
        assert_eq!(oauth_error.as_deref(), Some("invalid_client"));
    }

    /// [`token_content_type_refused`] — 참인 줄 하나, 각 연언을 하나만 뒤집은 거짓 줄.
    #[test]
    fn token_content_type_refused_truth_table() {
        let object = serde_json::json!({});
        let not_object = serde_json::json!(1);
        struct Row<'a> {
            name: &'a str,
            status: reqwest::StatusCode,
            carries_error: bool,
            json_labelled: bool,
            body: Option<&'a serde_json::Value>,
            want: bool,
        }
        let ok = reqwest::StatusCode::OK;
        let rows = [
            Row {
                name: "true: 200, no error, unlabelled object",
                status: ok,
                carries_error: false,
                json_labelled: false,
                body: Some(&object),
                want: true,
            },
            Row {
                name: "status 201",
                status: reqwest::StatusCode::from_u16(201).expect("201"),
                carries_error: false,
                json_labelled: false,
                body: Some(&object),
                want: false,
            },
            Row {
                name: "carries_error",
                status: ok,
                carries_error: true,
                json_labelled: false,
                body: Some(&object),
                want: false,
            },
            Row {
                name: "json_labelled",
                status: ok,
                carries_error: false,
                json_labelled: true,
                body: Some(&object),
                want: false,
            },
            Row {
                name: "body none",
                status: ok,
                carries_error: false,
                json_labelled: false,
                body: None,
                want: false,
            },
            Row {
                name: "body not an object",
                status: ok,
                carries_error: false,
                json_labelled: false,
                body: Some(&not_object),
                want: false,
            },
        ];
        let wrong: Vec<&str> = rows
            .iter()
            .filter(|row| {
                token_content_type_refused(
                    row.status,
                    row.carries_error,
                    row.json_labelled,
                    row.body,
                ) != row.want
            })
            .map(|row| row.name)
            .collect();
        assert!(wrong.is_empty(), "{wrong:?}");
    }

    /// [`introspection_content_type_refused`] — 참인 줄 하나, 각 연언을 하나만 뒤집은 거짓 줄.
    #[test]
    fn introspection_content_type_refused_truth_table() {
        let ok = reqwest::StatusCode::OK;
        let created = reqwest::StatusCode::CREATED;
        // (name, status, carries_error, json_labelled, want)
        let rows = [
            ("true: 200, no error, unlabelled", ok, false, false, true),
            ("status 201", created, false, false, false),
            ("carries_error", ok, true, false, false),
            ("json_labelled", ok, false, true, false),
        ];
        let wrong: Vec<&str> = rows
            .iter()
            .filter(|(_, status, carries, labelled, want)| {
                introspection_content_type_refused(*status, *carries, *labelled) != *want
            })
            .map(|row| row.0)
            .collect();
        assert!(wrong.is_empty(), "{wrong:?}");
    }

    /// [`content_type_refusal`] — each lane's rule with its own marker. The rows that tell the two apart: a 200 whose body
    /// is not a JSON object (only introspection refuses it) and a 200 whose body is absent (the same).
    #[test]
    fn content_type_refusal_picks_the_rule_and_marker_of_its_lane() {
        let object = serde_json::json!({});
        let not_object = serde_json::json!(1);
        let ok = reqwest::StatusCode::OK;
        let bad = reqwest::StatusCode::BAD_REQUEST;
        const T: Option<&str> = Some(TOKEN_CONTENT_TYPE_REFUSED);
        const I: Option<&str> = Some(INTROSPECTION_CONTENT_TYPE_REFUSED);
        /// (name, status, carries_error, json_labelled, body, grant want, introspection want)
        type Row<'a> = (
            &'a str,
            reqwest::StatusCode,
            bool,
            bool,
            Option<&'a serde_json::Value>,
            Option<&'a str>,
            Option<&'a str>,
        );
        let rows: [Row<'_>; 6] = [
            (
                "200 unlabelled object",
                ok,
                false,
                false,
                Some(&object),
                T,
                I,
            ),
            (
                "200 unlabelled not an object",
                ok,
                false,
                false,
                Some(&not_object),
                None,
                I,
            ),
            ("200 unlabelled no JSON", ok, false, false, None, None, I),
            (
                "200 labelled object",
                ok,
                false,
                true,
                Some(&object),
                None,
                None,
            ),
            (
                "200 carrying error",
                ok,
                true,
                false,
                Some(&object),
                None,
                None,
            ),
            (
                "400 unlabelled object",
                bad,
                false,
                false,
                Some(&object),
                None,
                None,
            ),
        ];
        let mut wrong = Vec::new();
        for (name, status, carries, labelled, body, grant_want, introspection_want) in rows {
            for (grant, want) in [(true, grant_want), (false, introspection_want)] {
                let got = content_type_refusal(grant, status, carries, labelled, body);
                if got != want {
                    wrong.push(format!(
                        "{name} · grant={grant}: want {want:?}, got {got:?}"
                    ));
                }
            }
        }
        assert!(wrong.is_empty(), "{wrong:#?}");
    }

    /// [`is_content_type_refusal`] — the two markers, and nothing else (the other `Other` markers, a prefix, empty).
    #[test]
    fn is_content_type_refusal_knows_only_the_two_markers() {
        assert!(is_content_type_refusal(TOKEN_CONTENT_TYPE_REFUSED));
        assert!(is_content_type_refusal(INTROSPECTION_CONTENT_TYPE_REFUSED));
        for other in [
            "",
            "response carries bytes after its JSON value",
            "token response exceeds 1048576 bytes",
            "token response Content-Type",
            "introspection response Content-Type is not application/json ",
        ] {
            assert!(!is_content_type_refusal(other), "{other:?}");
        }
    }

    /// [`content_type_error`] with the introspection suffix — the whole message and no code.
    #[test]
    fn introspection_content_type_error_is_request_failed_refusal_without_code() {
        match content_type_error("introspection request", INTROSPECTION_CONTENT_TYPE_REFUSED) {
            KeycloakError::Auth {
                message,
                oauth_error,
            } => {
                assert_eq!(
                    message,
                    "introspection request failed: introspection response Content-Type is not application/json"
                );
                assert_eq!(oauth_error, None);
            }
            other => panic!("{other:?}"),
        }
    }

    /// [`token_content_type_error`] — 문구 전체(`{request} failed: ` 머리까지)와 코드 없음.
    #[test]
    fn token_content_type_error_is_request_failed_refusal_without_code() {
        match token_content_type_error("token request") {
            KeycloakError::Auth {
                message,
                oauth_error,
            } => {
                assert_eq!(
                    message,
                    "token request failed: token response Content-Type is not application/json"
                );
                assert_eq!(oauth_error, None);
            }
            other => panic!("{other:?}"),
        }
    }
}
