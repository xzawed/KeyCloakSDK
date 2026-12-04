//! TokenProvider — the §4-isomorphic async abstraction. admin receives tokens only through this trait.
use crate::config::KeycloakConfig;
use crate::error::{
    KeycloakError, Result, answer_refusal, carries_oauth_error, error_answer_code,
    oauth_error_member, refusal_error, token_content_type_is_json, token_http_error, unusable_body,
};
use crate::jwks::{TOKEN_RESPONSE_MAX_BYTES, read_capped};
use crate::oidc::OidcEndpoints;
use crate::tokens::TokenSet;
use async_trait::async_trait;
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::sync::Mutex;

#[async_trait]
pub trait TokenProvider: Send + Sync {
    async fn access_token(&self) -> Result<String>;
}

/// RFC 6750 §2.1 `b64token` 의 한 글자 — ASCII 영숫자와 `-._~+/`(`=` 는 끝의 덧대기로만 따로 본다).
fn is_b64token_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~' | b'+' | b'/')
}

/// admin 이 Bearer 로 보낼 값 — 아홉 언어가 같은 규칙이다(등록부 `bearer-token-grammar-divergent`). 앞뒤의
/// SP·HTAB·CR·LF 만 떼고(파일에서 읽은 토큰의 끝 개행), 남은 값이 비지 않은 `b64token`(`^[A-Za-z0-9\-._~+/]+=*$`)이면
/// 그 **뗀 값**을, 아니면 `None` 을 돌려준다. ⚠️ `str::trim` 은 유니코드 공백까지 떼므로 쓰지 않는다. 보내는 자리(파사드
/// `AdminClient::send` · `raw()` 의 `SdkTokenSupplier`)와 캐시하는 자리([`ClientCredentialsTokenProvider`])가 이 함수
/// 하나를 쓴다 — 오류는 자리마다 그 레인의 것이다.
pub(crate) fn sendable_bearer(token: &str) -> Option<&str> {
    let trimmed = token.trim_matches([' ', '\t', '\r', '\n']);
    let body = trimmed.trim_end_matches('=');
    (!body.is_empty() && body.bytes().all(is_b64token_char)).then_some(trimmed)
}

pub struct ClientCredentialsTokenProvider {
    config: KeycloakConfig,
    token_url: String,
    http: reqwest::Client,
    cache: Mutex<Option<TokenSet>>,
}

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

impl ClientCredentialsTokenProvider {
    /// Low-level constructor: `http` is used as-is, including its redirect policy.
    /// Build it with `keycloak_sdk::reqwest::redirect::Policy::none()`, as [`crate::KeycloakClient::new`] does.
    /// With reqwest's default policy a 307/308 to another origin re-sends the token request body, which carries
    /// the `client_secret` (a public client omits it).
    pub fn new(config: KeycloakConfig, http: reqwest::Client) -> Self {
        let token_url = OidcEndpoints::new(&config).token();
        Self {
            config,
            token_url,
            http,
            cache: Mutex::new(None),
        }
    }

    async fn fetch(&self) -> Result<TokenSet> {
        // config.scopes를 공백 조인해 그대로 전달(사용자 커스텀 스코프 반영). 비면 "openid" 폴백.
        let scope = if self.config.scopes.is_empty() {
            "openid".to_string()
        } else {
            self.config.scopes.join(" ")
        };
        // ⚠️ 공개 클라이언트에는 `client_secret` 를 **싣지 않는다**(빈 값도 아니다). `auth.rs` 의
        // 같은 계약과 함께 움직인다 — 사본 중 하나만 고치는 것이 이 저장소가 반복해 겪은 부류다.
        // (client_credentials 자체는 기밀 클라이언트용이지만, 빈 시크릿을 보내면 서버가 내는
        //  오류가 「시크릿이 틀렸다」로 바뀌어 오설정 진단이 어긋난다.)
        let mut params: Vec<(&str, &str)> = vec![
            ("grant_type", "client_credentials"),
            ("client_id", self.config.client_id.as_str()),
            ("scope", scope.as_str()),
        ];
        if let Some(secret) = self.config.client_secret.as_deref() {
            params.push(("client_secret", secret));
        }
        let resp = self
            .http
            .post(&self.token_url)
            .form(&params)
            .send()
            .await
            .map_err(|e| token_http_error(&e, format!("token endpoint: {e}")))?;
        let status = resp.status();
        let json_labelled = token_content_type_is_json(resp.headers());
        // ⚠️ 본문은 상한(auth 레인과 한 상수)까지만 읽는다 — `resp.json()` 은 통째로 모았다. 넘으면 admin 요청 없이
        // 실패한다(파사드는 이 `Transport` 그대로, `raw()` 는 `SdkTokenSupplier` 가 401 로 옮긴다).
        let mut resp = resp;
        let body = read_capped(&mut resp, TOKEN_RESPONSE_MAX_BYTES)
            .await
            .map_err(|e| token_http_error(&e, format!("token response: {e}")))?
            .ok_or_else(|| {
                KeycloakError::Transport(format!(
                    "token response exceeds {TOKEN_RESPONSE_MAX_BYTES} bytes"
                ))
            })?;
        // ⚠️ **쓸 수 없는 본문**(UTF-8 아님 · 짝 없는 서러게이트 · 한 이름 두 번 — [`unusable_body`])은 어느 상태에서도 코드를
        // 싣지 않고, 200 이면 그 무엇도 쓰지 않는다(batch r). `serde_json::Value` 는 두 번 댄 이름의 마지막 값을 남겨, 반복된
        // `access_token` 의 둘째 토큰을 캐시하고 두 `error` 의 마지막 코드를 실었다(실측 main aa0a5339).
        let unusable = unusable_body(&body);
        let value = serde_json::from_slice::<serde_json::Value>(&body).ok();
        // ⚠️ **성공 상태의 OAuth 오류는 오류다** — 쓸 수 있는 본문이 `error` 를 이름하면([`carries_oauth_error`] — null 도 `""`
        // 도 아니면 문자열이 아니어도) 같이 온 `access_token` 을 보지 않고 아래 오류 갈래(400 과 같은 문구 · 코드)로 간다. 예전에는
        // 그 토큰을 캐시해 admin 요청에 실었다(문자열이 아닌 `error` 는 그 뒤에도 — 등록부 token-response-residual-divergence A).
        let carried = carries_oauth_error(status, unusable, value.as_ref());
        // ⚠️ **200 토큰 응답은 `application/json` 이다**(RFC 6749 §5.1) — 예전에는 머리를 보지 않고 풀어, `text/plain` ·
        // 헤더 없는 200 의 토큰을 캐시해 admin 요청에 실었다(실측 main 9b1b097d). 오류 응답(위 `carried` · 오류 상태)은
        // Content-Type 과 무관하게 아래 오류 갈래로 코드를 싣는다. 그 밖의 200 은 **본문을 풀기 전에** 그랜트 셋(`auth.rs` 의
        // `CappedHttp`)과 같은 판정([`answer_refusal`] — Content-Type, 그다음 한 이름 두 번)을 받는다 — 예전에는 JSON 이 아닌 ·
        // UTF-8 이 아닌 `text/plain` 200 을 `error decoding response body` 로 냈다(실측 main aa0a5339). 캐시하지 않는다.
        // 상한 넘은 `id_token` 도 같은 판정이다(batch s E1) — 이 레인은 id_token 을 쓰지 않지만 그랜트 셋과 한 규칙이다.
        if let Some(refused) = answer_refusal(
            true,
            status,
            carried,
            json_labelled,
            unusable,
            value.as_ref(),
        ) {
            return Err(refusal_error("client-credentials", refused));
        }
        // 해석 실패 문구는 `resp.json()` 시절 그대로다 — serde 문구는 문자열 값을 인용할 수 있어 옮기지 않는다. 끝까지 온 응답이
        // JSON 이 아니면 쓸 수 없는 토큰 응답이라 `Auth` 다(`access_token` 이 없는 JSON 과 같은 계급 · `auth.rs` 의 `map_token_err`).
        // UTF-8 이 아니거나 짝 없는 서러게이트를 품은 본문도 여기서 이 문구다(`Value` 가 풀지 않는다).
        let body = value.ok_or_else(|| KeycloakError::Auth {
            message: "token response: error decoding response body".into(),
            oauth_error: None,
        })?;
        // ⚠️ **존재 검사는 타입 검사가 아니다.** 예전에는 `is_none()` 만 봐서 `access_token`
        // 이 숫자·객체·null 이어도 통과했고, 아래 `as_str().unwrap_or_default()` 가 그것을
        // **빈 문자열**로 만들어 호출자에게 성공을 돌려줬다. 그 빈 토큰은 `expires_at` 까지
        // 캐시되므로 그 창 내내 admin 호출마다 401 이 난다.
        // 캐시하기 전에 보낼 수 있는 값인지도 본다([`sendable_bearer`] — 빈 값도 여기서 걸린다). 못 보내는 토큰은
        // 캐시하지 않고 이 레인의 `Auth` 로 실패하므로 다음 호출이 IdP 에 다시 묻는다. 캐시하는 것은 뗀 값이다.
        // ⚠️ **성공은 200 뿐이다**(RFC 6749 §5.1 — auth 레인의 oauth2 와 같다) — 다른 2xx 도 같은 오류 갈래다. 예전
        // `is_success()` 는 201–299 의 토큰을 캐시해 admin 요청에 실었다(등록부 token-success-status-range-divergent).
        // 여기 닿은 200 은 쓸 수 있는 본문이다(위 거부 · 해석) — `error` 를 실었으면 `carried` 다.
        let usable = status == reqwest::StatusCode::OK && !carried;
        let access_token = body
            .get("access_token")
            .and_then(serde_json::Value::as_str)
            .and_then(sendable_bearer);
        let Some(access_token) = access_token.filter(|_| usable) else {
            // 코드 모양이고 보낸 시크릿과 겹치지 않을 때만 옮긴다 — `auth.rs` 의 `map_token_err` 와 같은 계약(`oauth_error_code`).
            // 문자열이 아닌 `error` 는 코드가 아니다([`oauth_error_member`]). 쓸 수 없는 본문(두 번 댄 `error` 포함)은 코드가
            // 없다 — 문구는 상태가 정한 그대로다([`error_answer_code`]).
            let secret = self.config.client_secret.as_deref().unwrap_or_default();
            let oauth = oauth_error_member(&body)
                .and_then(|v| error_answer_code(v, &[secret], unusable.is_some()));
            return Err(KeycloakError::Auth {
                message: "client-credentials failed".into(),
                oauth_error: oauth,
            });
        };
        let expires_in = body
            .get("expires_in")
            .and_then(serde_json::Value::as_u64)
            .unwrap_or(0);
        Ok(TokenSet {
            access_token: access_token.to_string(),
            token_type: body
                .get("token_type")
                .and_then(|v| v.as_str())
                .unwrap_or("Bearer")
                .to_string(),
            expires_in,
            refresh_token: body
                .get("refresh_token")
                .and_then(|v| v.as_str())
                .map(str::to_string),
            id_token: None,
            scope: body
                .get("scope")
                .and_then(|v| v.as_str())
                .map(str::to_string),
            expires_at: if expires_in > 0 {
                Some(now_secs() + expires_in)
            } else {
                None
            },
        })
    }
}

#[async_trait]
impl TokenProvider for ClientCredentialsTokenProvider {
    async fn access_token(&self) -> Result<String> {
        let mut guard = self.cache.lock().await; // single-flight: 동시 호출 직렬화
        if let Some(ts) = guard.as_ref()
            && !ts.is_expired(now_secs(), self.config.clock_skew)
        {
            return Ok(ts.access_token.clone());
        }
        let ts = self.fetch().await?;
        let token = ts.access_token.clone();
        *guard = Some(ts);
        Ok(token)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::KeycloakConfig;
    use wiremock::matchers::{body_string_contains, method, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    fn cfg(server: &str) -> KeycloakConfig {
        KeycloakConfig::new(server, "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s")
    }

    #[tokio::test]
    async fn fetches_and_caches() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": 300
            })))
            .expect(1) // 두 번째 access_token()은 캐시 → 네트워크 1회만
            .mount(&server)
            .await;
        let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
        assert_eq!(p.access_token().await.unwrap(), "AT");
        assert_eq!(p.access_token().await.unwrap(), "AT");
    }

    /// 캐시 계약(등록부 tokenprovider-cache-contract-untested) — 위 시험은 「다시 받는다」를 보지 않는다(만료를 안 보는 변이에도
    /// 초록이었다). expires_in 이 clock_skew(30)보다 짧으면 받자마자 만료다 — 둘째 호출이 새로 받는다. 스큐를 안 쓰면 1 번이다.
    #[tokio::test]
    async fn refetches_once_the_cached_token_is_within_the_skew_of_expiry() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": 20
            })))
            .expect(2)
            .mount(&server)
            .await;
        let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
        assert_eq!(p.access_token().await.unwrap(), "AT");
        assert_eq!(p.access_token().await.unwrap(), "AT");
    }

    /// 동시 호출은 한 번의 부여로 합쳐진다(single-flight — 잠금을 쥔 채 받는다). 느린 IdP(200ms) 앞에서 여덟이 함께 물어도
    /// 부여는 1 번이다 — 받는 동안 잠금을 풀면 각자 받는다(그 변이에도 시험 바이너리 15 개가 전부 초록이었다).
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn concurrent_callers_share_one_grant() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_json(serde_json::json!({
                        "access_token": "AT", "token_type": "Bearer", "expires_in": 300
                    }))
                    .set_delay(std::time::Duration::from_millis(200)),
            )
            .expect(1)
            .mount(&server)
            .await;
        let p = std::sync::Arc::new(ClientCredentialsTokenProvider::new(
            cfg(&server.uri()),
            reqwest::Client::new(),
        ));
        let calls: Vec<_> = (0..8)
            .map(|_| {
                let p = p.clone();
                tokio::spawn(async move { p.access_token().await })
            })
            .collect();
        for c in calls {
            assert_eq!(c.await.unwrap().unwrap(), "AT");
        }
    }

    /// 실패를 캐시하지 않는다 — 실패한 부여 뒤의 호출은 다시 묻는다(Grok 레그). 첫 응답만 500(우선순위 1 · 한 번),
    /// 그 뒤는 200. 거부한 토큰을 캐시하지 않는 것은 `tests/bearer_grammar.rs` 가 이미 고정한다.
    #[tokio::test]
    async fn a_failed_grant_is_not_cached() {
        let server = MockServer::start().await;
        let token = || path("/realms/it-realm/protocol/openid-connect/token");
        Mock::given(method("POST"))
            .and(token())
            .respond_with(ResponseTemplate::new(500))
            .up_to_n_times(1)
            .with_priority(1)
            .mount(&server)
            .await;
        Mock::given(method("POST"))
            .and(token())
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT2", "token_type": "Bearer", "expires_in": 300
            })))
            .mount(&server)
            .await;
        let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
        assert!(p.access_token().await.is_err());
        assert_eq!(p.access_token().await.unwrap(), "AT2");
        assert_eq!(server.received_requests().await.unwrap().len(), 2);
    }

    /// expires_in 이 없으면 만료를 모르는 토큰이라 매 호출이 다시 받는다(`TokenSet::is_expired` 의 규칙).
    #[tokio::test]
    async fn a_token_without_expires_in_is_fetched_again_on_every_call() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer"
            })))
            .expect(2)
            .mount(&server)
            .await;
        let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
        assert_eq!(p.access_token().await.unwrap(), "AT");
        assert_eq!(p.access_token().await.unwrap(), "AT");
    }

    #[tokio::test]
    async fn fetches_with_custom_scopes() {
        // config.scopes가 form body의 scope 파라미터로 실제 전달되는지 검증(no-op 아님을 증명).
        // application/x-www-form-urlencoded는 공백을 '+'로 인코딩 → "scope=openid+profile".
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .and(body_string_contains("scope=openid+profile"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT2", "token_type": "Bearer", "expires_in": 300
            })))
            .expect(1)
            .mount(&server)
            .await;
        let mut config = cfg(&server.uri());
        config.scopes = vec!["openid".to_string(), "profile".to_string()];
        let p = ClientCredentialsTokenProvider::new(config, reqwest::Client::new());
        assert_eq!(p.access_token().await.unwrap(), "AT2");
    }

    #[tokio::test]
    async fn oauth_error_mapped() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(
                ResponseTemplate::new(401)
                    .set_body_json(serde_json::json!({"error":"invalid_client"})),
            )
            .mount(&server)
            .await;
        let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
        // 변형만이 아니라 응답의 OAuth error 코드가 실제로 매핑됐는지 검증한다(감사: vacuous 정정).
        match p.access_token().await {
            Err(KeycloakError::Auth { oauth_error, .. }) => {
                assert_eq!(oauth_error.as_deref(), Some("invalid_client"));
            }
            other => panic!("expected Auth with mapped oauth_error, got {other:?}"),
        }
    }

    /// ⚠️ **존재 검사는 타입 검사가 아니다.** `access_token` 이 문자열이 아니면
    /// `as_str().unwrap_or_default()` 가 그것을 **빈 문자열**로 만들고, 호출자는 성공을
    /// 받는다 — 그 빈 토큰이 `expires_at` 까지 캐시되므로 그 창 내내 admin 호출마다 401 이
    /// 난다(패닉도 재시도도 아니라 조용한 반복 실패다).
    ///
    /// 아홉 언어 전수 측정에서 **다섯이 이 부류**였다(java·kotlin·node·go 는 이미 거부).
    #[tokio::test]
    async fn non_string_access_token_is_rejected() {
        for bad in [
            serde_json::json!(12345),
            serde_json::json!(null),
            serde_json::json!({"a": 1}),
            serde_json::json!(""),
        ] {
            let server = MockServer::start().await;
            Mock::given(method("POST"))
                .and(path("/realms/it-realm/protocol/openid-connect/token"))
                .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                    "access_token": bad, "token_type": "Bearer", "expires_in": 300
                })))
                .mount(&server)
                .await;
            let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
            match p.access_token().await {
                Err(KeycloakError::Auth { .. }) => {}
                other => panic!("expected Auth error for access_token={bad}, got {other:?}"),
            }
        }
    }

    /// `=` 는 끝의 덧대기로만 — 정규식 대신 끝의 `=` 를 떼고 나머지를 바이트로 보므로, 그 경계를 따로 고정한다.
    /// 아홉 언어 같은 표 전체는 `tests/bearer_grammar.rs` 가 공개 경로 넷으로 돌린다.
    #[test]
    fn sendable_bearer_allows_padding_only_at_the_end() {
        for (token, want) in [
            ("a", Some("a")),
            ("abc==", Some("abc==")),
            ("\r\n abc= \t", Some("abc=")),
            ("=", None),
            ("==", None),
            (" == ", None),
            ("=abc", None),
            ("abc=d=", None),
            ("abc\u{c}", None),
        ] {
            assert_eq!(sendable_bearer(token), want, "{token:?}");
        }
    }

    /// 음성 대조군 — 정상 응답은 그대로 통과한다(위 거부가 과녁을 넘지 않았다).
    #[tokio::test]
    async fn valid_access_token_still_accepted() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": 300
            })))
            .mount(&server)
            .await;
        let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
        assert_eq!(p.access_token().await.unwrap(), "AT");
    }

    // ⚠️ `auth.rs` 의 같은 계약과 함께 움직인다 — 사본 중 하나만 고치면 그쪽만 초록이 된다.
    // 빈 `client_secret=` 를 보내면 서버가 내는 오류가 「시크릿이 틀렸다」로 바뀌어, 실제 원인인
    // 「이 클라이언트는 client_credentials 를 쓸 수 없다」가 가려진다.
    #[tokio::test]
    async fn public_client_omits_client_secret_field() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": 300
            })))
            .mount(&server)
            .await;
        // ⚠️ `with_client_secret` 를 부르지 않는다 — 그것이 공개 클라이언트다.
        let config = KeycloakConfig::new(server.uri(), "it-realm", "it-client").unwrap();
        let p = ClientCredentialsTokenProvider::new(config, reqwest::Client::new());
        assert_eq!(p.access_token().await.unwrap(), "AT");
        let reqs = server
            .received_requests()
            .await
            .expect("received_requests available");
        let body = String::from_utf8_lossy(&reqs[0].body).to_string();
        assert!(
            !body.contains("client_secret"),
            "공개 클라이언트 본문에 client_secret 이 실렸다: {body}"
        );
        assert!(body.contains("client_id=it-client"), "본문: {body}");
    }

    // 대조군 — 시크릿이 있으면 그대로 실려야 한다.
    #[tokio::test]
    async fn confidential_client_still_sends_client_secret_field() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": 300
            })))
            .mount(&server)
            .await;
        let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
        assert_eq!(p.access_token().await.unwrap(), "AT");
        let reqs = server
            .received_requests()
            .await
            .expect("received_requests available");
        let body = String::from_utf8_lossy(&reqs[0].body).to_string();
        assert!(body.contains("client_secret=s"), "본문: {body}");
    }
}
