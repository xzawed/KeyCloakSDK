//! TokenProvider — the §4-isomorphic async abstraction. admin receives tokens only through this trait.
use crate::config::KeycloakConfig;
use crate::error::{
    AdminError, KeycloakError, Result, answer_refusal, carries_oauth_error, error_answer_code,
    oauth_error_member, refusal_error, token_content_type_is_json, token_http_error, unusable_body,
};
use crate::http_client::{self, Decompress};
use crate::jwks::{TOKEN_RESPONSE_MAX_BYTES, read_capped};
use crate::oidc::OidcEndpoints;
use crate::private_key_jwt::{ClientAssertion, assertion_fields};
use crate::tokens::TokenSet;
use async_trait::async_trait;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::OnceCell;

#[async_trait]
pub trait TokenProvider: Send + Sync {
    async fn access_token(&self) -> Result<String>;

    /// Called by the admin facade when a facade request (not the token grant, not `raw()`) gets HTTP 401, with the
    /// exact Bearer value it sent (the trimmed `b64token`). The call itself still fails with its 401 error and is not
    /// retried. Drop that token from any cache so the next `access_token` call fetches a new one; leave a token that
    /// differs from `token` (one refreshed concurrently) alone. The default does nothing.
    fn invalidate(&self, _token: &str) {}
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
    state: Mutex<GrantState>,
    /// `private_key_jwt` — set only by [`crate::KeycloakClientBuilder`] (the admin lane's provider).
    assertion: Option<ClientAssertion>,
}

/// 한 부여의 결과 — 그 부여에 합류한 호출자 모두가 이것을 받는다. 오류는 호출자마다 [`duplicate`] 로 복제한다.
type Outcome = std::result::Result<String, KeycloakError>;

/// 캐시와 **진행 중인 부여**. ⚠️ 잠금(`std::sync::Mutex`)은 상태를 읽고 쓰는 동안만 쥐고 부여 I/O 를 가로질러 쥐지 않는다
/// — 예전에는 tokio 잠금을 쥔 채 받아, 실패하면 기다리던 호출자가 차례로 제 부여를 다시 보냈다(k 번째가 k × 지연).
/// 진행 중인 부여가 있으면 새 호출자는 그 `OnceCell` 에 합류해 결과(토큰 · 오류)를 함께 받는다. 끝난 부여는 `inflight`
/// 에서 내려가므로, 그 뒤에 와서 캐시가 비었거나 만료된 것을 본 호출자는 새 부여를 연다(실패를 캐시하지 않는다).
#[derive(Default)]
struct GrantState {
    cache: Option<CachedGrant>,
    inflight: Option<Arc<OnceCell<Outcome>>>,
}

/// 캐시한 토큰과 그것을 쓰는 기한 — **단조 시계**의 시각이다. 벽시계(`TokenSet::expires_at`)로 재면 부여 뒤 뒤로 간 시계(NTP ·
/// VM 재개)가 만료된 토큰을 계속 주고, 앞으로 간 시계가 산 토큰을 다시 부여받게 했다(등록부 token-cache-wall-clock).
struct CachedGrant {
    set: TokenSet,
    /// `None` 은 `Instant` 이 담지 못하는 먼 미래다(터무니없는 `expires_in`).
    fresh_until: Option<Instant>,
}

impl CachedGrant {
    /// 지금 받은 토큰의 캐시 — `expires_in` 이 0(없음)이면 만료를 모르므로 캐시하지 않는다.
    fn new(set: TokenSet, clock_skew: u64) -> Option<Self> {
        let lifetime = set.expires_in - cache_lead(set.expires_in, clock_skew);
        (set.expires_in > 0).then(|| Self {
            set,
            fresh_until: Instant::now().checked_add(Duration::from_secs(lifetime)),
        })
    }

    fn is_fresh(&self) -> bool {
        self.fresh_until.is_none_or(|until| Instant::now() < until)
    }
}

/// 합류한 호출자에게 돌려줄 같은 계급 · 같은 문구의 오류. `KeycloakError` 는 `Clone` 이 아니다(공개 API 를 늘리지 않는다)
/// — 변형을 빠짐없이 짚으므로 새 변형이 생기면 여기서 컴파일이 멈춘다.
fn duplicate(e: &KeycloakError) -> KeycloakError {
    match e {
        KeycloakError::Config(m) => KeycloakError::Config(m.clone()),
        KeycloakError::Auth {
            message,
            oauth_error,
        } => KeycloakError::Auth {
            message: message.clone(),
            oauth_error: oauth_error.clone(),
        },
        KeycloakError::Transport(m) => KeycloakError::Transport(m.clone()),
        KeycloakError::Admin(a) => KeycloakError::Admin(match a {
            AdminError::NotFound => AdminError::NotFound,
            AdminError::Conflict => AdminError::Conflict,
            AdminError::Forbidden => AdminError::Forbidden,
            AdminError::Other { status } => AdminError::Other { status: *status },
        }),
        KeycloakError::TokenValidation(m) => KeycloakError::TokenValidation(m.clone()),
    }
}

/// How long before its expiry a cached token stops being served: the clock skew when `expires_in` is longer than it,
/// else `expires_in / 2` (floor). With the skew as every token's lead, one that lived no longer than the skew was never
/// cached and every admin call made a grant (registry `token-cache-margin-is-clock-skew`). An `expires_in` of 0 has no
/// known expiry, so such a token is not cached ([`CachedGrant::new`]), as before.
fn cache_lead(expires_in: u64, clock_skew: u64) -> u64 {
    if expires_in > clock_skew {
        clock_skew
    } else {
        expires_in / 2
    }
}

/// RFC 6749 §2.3.1 — Basic 의 id · secret 은 각각 `application/x-www-form-urlencoded` 로 인코딩한 값이다(oauth2 크레이트의
/// `form_urlencoded::byte_serialize` 와 같은 함수).
fn form_urlencode(s: &str) -> String {
    url::form_urlencoded::byte_serialize(s.as_bytes()).collect()
}

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

impl ClientCredentialsTokenProvider {
    /// Low-level constructor: builds its own HTTP client from `http` with redirects turned off, whatever policy the
    /// builder carries. Everything else stays as you set it: TLS, proxy, default headers and timeouts. reqwest has no
    /// timeout by default and the config's `connect_timeout` and `read_timeout` are not applied here: without `timeout`
    /// or `read_timeout` on the builder, a call to a server that never answers never returns.
    /// [`crate::AuthClient::with_http_builder`] shows how to set them.
    ///
    /// The config is checked again, as its fields are public: a `server_url` or `realm` that [`KeycloakConfig::new`]
    /// refuses is `KeycloakError::Config`, and so is a builder that reqwest cannot build.
    pub fn with_http_builder(config: KeycloakConfig, http: reqwest::ClientBuilder) -> Result<Self> {
        let config = crate::config::rechecked(config)?;
        let http = http_client::build(http, Decompress::AsBuilt)?;
        #[allow(deprecated)] // 2.0 은 `new` 를 `pub(crate)` 로 내린다 — 리다이렉트는 방금 껐다.
        Ok(Self::new(config, http))
    }

    /// Low-level constructor: `http` is used as-is, including its redirect policy.
    /// Build it with `keycloak_sdk::reqwest::redirect::Policy::none()`, as [`crate::KeycloakClient::new`] does.
    /// With reqwest's default policy a 307/308 to another origin re-sends the token request body (`grant_type`,
    /// `scope`, and a public client's `client_id`). The `client_secret` travels in an `Authorization: Basic` header, as
    /// [`crate::AuthClient::client_credentials_token`] sends it (RFC 6749 §2.3.1), which reqwest strips cross-host.
    #[deprecated(
        since = "1.4.0",
        note = "follows redirects when the client does; use `with_http_builder`, which turns them off. Removed in 2.0"
    )]
    pub fn new(config: KeycloakConfig, http: reqwest::Client) -> Self {
        let token_url = OidcEndpoints::new(&config).token();
        Self {
            config,
            token_url,
            http,
            state: Mutex::new(GrantState::default()),
            assertion: None,
        }
    }

    /// Wires `private_key_jwt` (the builder's mode) — every grant then carries a fresh `client_assertion`.
    pub(crate) fn with_client_assertion(mut self, assertion: Option<ClientAssertion>) -> Self {
        self.assertion = assertion;
        self
    }

    /// 상태 잠금 — 쥔 채 `.await` 하지 않는다. 독(poison)은 무시한다: 잠금 안에서 패닉할 코드가 없고, 상태는 늘 일관된 값이다.
    fn state(&self) -> MutexGuard<'_, GrantState> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// 부여 하나 — `OnceCell` 의 초기화자로만 불린다(한 셀에 한 번, 이끄는 호출자가 취소되면 기다리던 다음 호출자가 잇는다).
    /// 끝나면 성공을 캐시하고, `inflight` 가 아직 이 셀이면 내린다.
    async fn grant(&self, cell: &Arc<OnceCell<Outcome>>) -> Outcome {
        let fetched = self.fetch().await;
        let mut state = self.state();
        if state
            .inflight
            .as_ref()
            .is_some_and(|current| Arc::ptr_eq(current, cell))
        {
            state.inflight = None;
        }
        fetched.map(|ts| {
            let token = ts.access_token.clone();
            state.cache = CachedGrant::new(ts, self.config.clock_skew);
            token
        })
    }

    async fn fetch(&self) -> Result<TokenSet> {
        // config.scopes를 공백 조인해 그대로 전달(사용자 커스텀 스코프 반영). 비면 "openid" 폴백.
        let scope = if self.config.scopes.is_empty() {
            "openid".to_string()
        } else {
            self.config.scopes.join(" ")
        };
        // ⚠️ 클라이언트 인증은 `AuthClient::client_credentials_token`(oauth2 5.0.0 `endpoint_request`)과 같은 모양이다
        // (등록부 `client-credentials-implemented-twice` — `provider_matches_auth_*`): 시크릿이 있으면(빈 `Some("")`
        // 도) id · secret 을 **각각** form-urlencode 해(RFC 6749 §2.3.1) `Authorization: Basic` 에 싣고 본문에는 둘 다
        // 싣지 않는다. 시크릿이 없으면(공개 클라이언트) 인증 머리 없이 본문에 `client_id` 만 — `client_secret` 은 빈
        // 값으로도 싣지 않는다(서버 오류가 「시크릿이 틀렸다」로 바뀌어 오설정 진단이 어긋난다).
        let mut params: Vec<(&str, &str)> = vec![
            ("grant_type", "client_credentials"),
            ("scope", scope.as_str()),
        ];
        let secret = self.config.client_secret.as_deref();
        if secret.is_none() {
            params.push(("client_id", self.config.client_id.as_str()));
        }
        // private_key_jwt: 부여마다 새 어서션 — 캐시하는 것은 받은 토큰이지 어서션이 아니다.
        let assertion = self
            .assertion
            .as_ref()
            .map(ClientAssertion::mint)
            .transpose()?;
        params.extend(assertion_fields(assertion.as_deref()));
        let mut req = self.http.post(&self.token_url).form(&params);
        if let Some(secret) = secret {
            req = req.basic_auth(
                form_urlencode(&self.config.client_id),
                Some(form_urlencode(secret)),
            );
        }
        let resp = req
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
            let sent = [secret, assertion.as_deref().unwrap_or_default()];
            let oauth = oauth_error_member(&body)
                .and_then(|v| error_answer_code(v, &sent, unusable.is_some()));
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
            // 서버 값이다 — 터무니없는 수명은 「먼 미래」로 포화한다(감겨 과거가 되거나 패닉하지 않는다).
            expires_at: if expires_in > 0 {
                Some(now_secs().saturating_add(expires_in))
            } else {
                None
            },
        })
    }
}

#[async_trait]
impl TokenProvider for ClientCredentialsTokenProvider {
    /// The cached token while it is fresh; otherwise joins the grant in flight or starts one (single flight).
    async fn access_token(&self) -> Result<String> {
        let cell = {
            let mut state = self.state();
            if let Some(cached) = state.cache.as_ref().filter(|c| c.is_fresh()) {
                return Ok(cached.set.access_token.clone());
            }
            state
                .inflight
                .get_or_insert_with(|| Arc::new(OnceCell::new()))
                .clone()
        };
        match cell.get_or_init(|| self.grant(&cell)).await {
            Ok(token) => Ok(token.clone()),
            Err(e) => Err(duplicate(e)),
        }
    }

    /// Compare-and-invalidate: drops the cached token only when it equals `token`, so a token received since is kept.
    /// A grant in flight is left alone (its result is not the token that got the 401).
    fn invalidate(&self, token: &str) {
        let mut state = self.state();
        if state
            .cache
            .as_ref()
            .is_some_and(|cached| cached.set.access_token == token)
        {
            state.cache = None;
        }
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
    /// 초록이었다). 앞당김(lead)은 expires_in > clock_skew 면 clock_skew, 아니면 floor(expires_in / 2) 다(등록부
    /// token-cache-margin-is-clock-skew — 예전에는 늘 clock_skew 라 expires_in ≤ 30 인 토큰은 받자마자 만료였고 admin 호출마다
    /// 부여했다). 공급자는 `Instant` 를 읽으므로 「k 초 뒤」는 캐시된 기한(`fresh_until`)을 k 초 당기는 것이다 — 같은 비교다.
    /// 각 시점은 경계에서 1 초 넘게 떨어져 있어, 시험이 느려도 결과가 같다.
    async fn short_lived_token_cached_case(expires_in: u64, inside: u64, past_the_boundary: u64) {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": expires_in
            })))
            .mount(&server)
            .await;
        let grants = || async { server.received_requests().await.unwrap().len() };
        let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
        let later = |secs: u64| {
            let mut state = p.state();
            let cached = state.cache.as_mut().expect("a cached token");
            cached.fresh_until = cached
                .fresh_until
                .map(|until| until - Duration::from_secs(secs));
        };
        assert_eq!(p.access_token().await.unwrap(), "AT");
        assert_eq!(p.access_token().await.unwrap(), "AT");
        assert_eq!(grants().await, 1, "two sequential calls: one grant");
        later(inside);
        assert_eq!(p.access_token().await.unwrap(), "AT");
        assert_eq!(
            grants().await,
            1,
            "{inside} s after the grant: still cached"
        );
        later(past_the_boundary - inside);
        assert_eq!(p.access_token().await.unwrap(), "AT");
        assert_eq!(
            grants().await,
            2,
            "{past_the_boundary} s after the grant: a new grant"
        );
    }

    /// expires_in 20 · skew 30 → lead 10: 두 번 연달아 불러도 부여 1 번, 10 초 경계를 넘으면 새 부여.
    #[tokio::test]
    async fn short_lived_token_cached_until_its_lifetime_less_half() {
        short_lived_token_cached_case(20, 5, 11).await;
    }

    /// 대조군 — expires_in 60 · skew 30 → lead 는 30 그대로다(30 초 캐시, 60 초가 아니다).
    #[tokio::test]
    async fn short_lived_token_cached_control_keeps_the_skew_lead_above_it() {
        short_lived_token_cached_case(60, 25, 31).await;
    }

    /// 동시 호출은 한 번의 부여로 합쳐진다(single-flight — 진행 중인 부여에 합류한다). 느린 IdP(200ms) 앞에서 여덟이 함께
    /// 물어도 부여는 1 번이다 — 합류 없이 각자 받는 변이에는 시험 바이너리 15 개가 전부 초록이었다.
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

    /// 진행 중인 부여에 합류한 호출자는 **그 결과**를 받는다(X-02) — 실패도 그렇다. 예전에는 잠금을 쥔 채 받아, 실패하면
    /// 기다리던 호출자가 차례로 제 부여를 다시 보냈다(k 번째가 k × 지연). 실패하는 IdP(지연 D) 앞의 다섯 호출: 부여 1 번,
    /// 다섯 모두 같은 계급 · 문구의 오류, 벽시계 < 2D.
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn shared_grant_failure_reaches_every_joined_caller_once() {
        const D: std::time::Duration = std::time::Duration::from_millis(400);
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(
                ResponseTemplate::new(400)
                    .set_body_json(serde_json::json!({"error": "invalid_client"}))
                    .set_delay(D),
            )
            .mount(&server)
            .await;
        let p = std::sync::Arc::new(ClientCredentialsTokenProvider::new(
            cfg(&server.uri()),
            reqwest::Client::new(),
        ));
        let started = std::time::Instant::now();
        let calls: Vec<_> = (0..5)
            .map(|_| {
                let p = p.clone();
                tokio::spawn(async move { p.access_token().await })
            })
            .collect();
        let mut seen = Vec::new();
        for c in calls {
            match c.await.unwrap() {
                Err(e @ KeycloakError::Auth { .. }) => seen.push(format!("{e:?}")),
                other => panic!("expected Auth, got {other:?}"),
            }
        }
        let elapsed = started.elapsed();
        let grants = server.received_requests().await.unwrap().len();
        assert_eq!(grants, 1, "IdP grant requests: {grants}");
        assert!(elapsed < 2 * D, "wall time {elapsed:?} >= 2 x {D:?}");
        assert!(seen.iter().all(|s| *s == seen[0]), "{seen:?}");
    }

    /// 성공 쌍둥이 — 부여 1 번, 다섯 호출이 같은 토큰. 끝난 부여 뒤에 온 호출은 캐시가 비었으면 새로 받는다(만료 없는 토큰).
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn shared_grant_success_gives_every_joined_caller_one_token() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_json(
                        serde_json::json!({"access_token": "AT", "token_type": "Bearer"}),
                    )
                    .set_delay(std::time::Duration::from_millis(200)),
            )
            .mount(&server)
            .await;
        let p = std::sync::Arc::new(ClientCredentialsTokenProvider::new(
            cfg(&server.uri()),
            reqwest::Client::new(),
        ));
        let calls: Vec<_> = (0..5)
            .map(|_| {
                let p = p.clone();
                tokio::spawn(async move { p.access_token().await })
            })
            .collect();
        for c in calls {
            assert_eq!(c.await.unwrap().unwrap(), "AT");
        }
        assert_eq!(server.received_requests().await.unwrap().len(), 1);
        // 끝난 뒤에 온 호출 — 만료를 모르는 토큰은 캐시되지 않은 것과 같아 새 부여다(합류가 아니다).
        assert_eq!(p.access_token().await.unwrap(), "AT");
        assert_eq!(server.received_requests().await.unwrap().len(), 2);
    }

    /// X-01 (b) — 비교 후 버림: 캐시된 토큰이 아닌 값(그 사이 새로 받은 토큰을 가진 캐시에 늦게 온 401)은 캐시를 두고,
    /// 캐시된 값과 같으면 버려 다음 호출이 새로 부여받는다.
    #[tokio::test]
    async fn admin_401_invalidates_only_the_token_still_cached() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": 300
            })))
            .mount(&server)
            .await;
        let grants = || async { server.received_requests().await.unwrap().len() };
        let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
        assert_eq!(p.access_token().await.unwrap(), "AT");
        p.invalidate("OLD");
        p.invalidate("AT ");
        assert_eq!(p.access_token().await.unwrap(), "AT");
        assert_eq!(
            grants().await,
            1,
            "a non-matching token must not drop the cache"
        );
        p.invalidate("AT");
        assert_eq!(p.access_token().await.unwrap(), "AT");
        assert_eq!(grants().await, 2, "the cached token must be dropped");
    }

    /// 부여를 이끈 호출자가 취소돼도 합류한 호출자는 멈추지 않는다 — `OnceCell` 이 초기화를 다음 대기자에게 넘기고, 그가 새
    /// 부여를 보낸다(버려진 부여의 결과는 아무도 받지 않는다).
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn shared_grant_survives_a_cancelled_leader() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_json(serde_json::json!({
                        "access_token": "AT", "token_type": "Bearer", "expires_in": 300
                    }))
                    .set_delay(std::time::Duration::from_millis(300)),
            )
            .mount(&server)
            .await;
        let p = std::sync::Arc::new(ClientCredentialsTokenProvider::new(
            cfg(&server.uri()),
            reqwest::Client::new(),
        ));
        let leader = {
            let p = p.clone();
            tokio::spawn(async move { p.access_token().await })
        };
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
        let joined = {
            let p = p.clone();
            tokio::spawn(async move { p.access_token().await })
        };
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
        leader.abort();
        let got = tokio::time::timeout(std::time::Duration::from_secs(5), joined)
            .await
            .expect("joined caller must not hang after the leader is cancelled")
            .unwrap();
        assert_eq!(got.unwrap(), "AT");
        assert_eq!(p.access_token().await.unwrap(), "AT", "cached now");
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

    /// 서버가 준 `expires_in` 이 터무니없이 커도(`u64::MAX` · 받은 때와 더하면 꼭 1 넘치는 값) 패닉하지 않고 캐시한다 —
    /// 예전 `now + expires_in` 은 디버그에서 패닉, 릴리스에서 감겨 `expires_at` 이 과거가 되어 매 호출이 다시 부여했다.
    /// 이제 기한은 `Instant` 이고, 담지 못하면 먼 미래(`None`)다. 두 번 불러도 부여는 1 번이다.
    #[tokio::test]
    async fn expires_in_overflow_is_cached_as_far_future() {
        for expires_in in [u64::MAX, u64::MAX - now_secs() + 1] {
            let server = MockServer::start().await;
            Mock::given(method("POST"))
                .and(path("/realms/it-realm/protocol/openid-connect/token"))
                .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                    "access_token": "AT", "token_type": "Bearer", "expires_in": expires_in
                })))
                .expect(1)
                .mount(&server)
                .await;
            let p = ClientCredentialsTokenProvider::new(cfg(&server.uri()), reqwest::Client::new());
            assert_eq!(p.access_token().await.unwrap(), "AT");
            assert_eq!(p.access_token().await.unwrap(), "AT");
            assert_eq!(
                server.received_requests().await.unwrap().len(),
                1,
                "{expires_in}: two calls, one grant"
            );
            let state = p.state();
            let cached = state.cache.as_ref().expect("a cached token");
            assert!(cached.is_fresh(), "{expires_in}");
        }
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

    // 대조군 — 시크릿이 있으면 클라이언트 인증이 실려야 한다: AuthClient 와 같이 `Authorization: Basic`, 본문에는
    // `client_id` · `client_secret` 둘 다 없다(등록부 `client-credentials-implemented-twice` — 예전에는 본문이었다).
    #[tokio::test]
    async fn confidential_client_still_sends_client_authentication() {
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
        assert!(!body.contains("client_secret"), "본문: {body}");
        assert!(!body.contains("client_id"), "본문: {body}");
        // base64("it-client:s")
        assert_eq!(
            reqs[0]
                .headers
                .get("authorization")
                .map(|v| v.to_str().unwrap()),
            Some("Basic aXQtY2xpZW50OnM=")
        );
    }

    /// 같은 설정으로 `AuthClient::client_credentials_token` 과 이 provider 가 보낸 토큰 요청(Authorization 머리 ·
    /// 본문)을 돌려준다 — 등록부 `client-credentials-implemented-twice`. 두 구현은 같은 그랜트다.
    async fn auth_and_provider_token_requests(
        config: &KeycloakConfig,
    ) -> (wiremock::Request, wiremock::Request) {
        let mut sent = Vec::new();
        for use_provider in [false, true] {
            let server = MockServer::start().await;
            Mock::given(method("POST"))
                .and(path("/realms/it-realm/protocol/openid-connect/token"))
                .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                    "access_token": "AT", "token_type": "Bearer", "expires_in": 300
                })))
                .mount(&server)
                .await;
            let mut config = config.clone();
            config.server_url = server.uri();
            if use_provider {
                let p = ClientCredentialsTokenProvider::new(config, reqwest::Client::new());
                assert_eq!(p.access_token().await.unwrap(), "AT");
            } else {
                let endpoints = OidcEndpoints::new(&config);
                let jwks =
                    crate::jwks::JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
                let validator = crate::jwt::JwtValidator::new(&config, &endpoints, jwks).unwrap();
                let auth = crate::auth::AuthClient::new(
                    config,
                    endpoints,
                    reqwest::Client::new(),
                    validator,
                )
                .unwrap();
                auth.client_credentials_token()
                    .await
                    .expect("client_credentials");
            }
            let mut reqs = server
                .received_requests()
                .await
                .expect("received_requests available");
            assert_eq!(reqs.len(), 1);
            sent.push(reqs.remove(0));
        }
        let provider = sent.pop().unwrap();
        (sent.pop().unwrap(), provider)
    }

    fn client_authentication(req: &wiremock::Request) -> (Option<String>, Vec<(String, String)>) {
        let authorization = req
            .headers
            .get("authorization")
            .map(|v| v.to_str().unwrap().to_string());
        let mut body: Vec<(String, String)> = url::form_urlencoded::parse(&req.body)
            .map(|(k, v)| (k.into_owned(), v.into_owned()))
            .collect();
        body.sort();
        (authorization, body)
    }

    async fn assert_provider_matches_auth(config: KeycloakConfig) {
        let (auth, provider) = auth_and_provider_token_requests(&config).await;
        assert_eq!(
            client_authentication(&provider),
            client_authentication(&auth),
            "provider 의 토큰 요청이 AuthClient 와 다르다(client_id {:?})",
            config.client_id
        );
    }

    /// 기밀 클라이언트 — AuthClient(oauth2 크레이트)는 RFC 6749 §2.3.1 대로 id · secret 을 각각 form-urlencode 해
    /// `Authorization: Basic` 에 싣고 본문에는 둘 다 싣지 않는다. provider 도 그래야 한다.
    #[tokio::test]
    async fn provider_matches_auth_client_authentication_basic_form_encoded() {
        let config = KeycloakConfig::new("http://placeholder", "it-realm", "svc:a+b é")
            .unwrap()
            .with_client_secret("p@ss:w/rd+% é&=");
        assert_provider_matches_auth(config).await;
    }

    /// 빈 시크릿(`Some("")`)도 AuthClient 는 Basic 으로 보낸다(auth.rs 의 `set_client_secret` 주석) — 같은 모양이어야 한다.
    #[tokio::test]
    async fn provider_matches_auth_empty_secret() {
        let config = KeycloakConfig::new("http://placeholder", "it-realm", "it-client")
            .unwrap()
            .with_client_secret("");
        assert_provider_matches_auth(config).await;
    }

    /// 공개 클라이언트(시크릿 없음) — 인증 머리 없이 본문의 `client_id` 만.
    #[tokio::test]
    async fn provider_matches_auth_public_client() {
        let config = KeycloakConfig::new("http://placeholder", "it-realm", "it-client").unwrap();
        assert_provider_matches_auth(config).await;
    }

    /// scope — 빈 목록은 둘 다 `openid` 폴백, 설정한 목록은 공백 조인 그대로(바뀌지 않는 축의 대조).
    #[tokio::test]
    async fn provider_matches_auth_scope_fallback() {
        for scopes in [vec![], vec!["openid".to_string(), "profile".to_string()]] {
            let mut config = KeycloakConfig::new("http://placeholder", "it-realm", "it-client")
                .unwrap()
                .with_client_secret("s");
            config.scopes = scopes;
            assert_provider_matches_auth(config).await;
        }
    }
}
