//! AuthClient — wraps openidconnect (auth flows) + introspect/logout by hand. Coverage omit (network boundary).
//!
//! `openidconnect` 4.0's `CoreClient` has six endpoint typestate parameters. Here
//! auth/introspection/token are set explicitly so that the exchange builders (`exchange_*`·`introspect`)
//! get a concrete type, `KcOidcClient`, that is callable without `?` (infallible). The id_token is validated by the
//! hardened `JwtValidator` instead of openidconnect's own validator, so the `JsonWebKeySet` is left empty.
use crate::config::KeycloakConfig;
use crate::error::{
    KeycloakError, Result, answer_refusal, carries_oauth_error, error_answer_code,
    is_answer_refusal, refusal_error, token_content_type_is_json, token_http_error, unusable_body,
};
use crate::extra_params::check_extra_params;
use crate::http_client::{self, Decompress};
use crate::jwks::{TOKEN_RESPONSE_MAX_BYTES, drain_capped, read_capped};
use crate::jwt::JwtValidator;
use crate::oidc::{OidcEndpoints, authorization_scopes};
use crate::private_key_jwt::{ClientAssertion, assertion_fields};
use crate::redirect_uri::check_redirect_uri;
use crate::token_provider::TokenProvider;
use crate::tokens::{AuthorizationRequest, IntrospectionResult, TokenSet, ValidatedToken};
use async_trait::async_trait;
use openidconnect::core::{
    CoreClient, CoreErrorResponseType, CoreJsonWebKey, CoreResponseType, CoreTokenResponse,
    CoreTokenType,
};
use openidconnect::{
    AccessToken, AuthUrl, AuthenticationFlow, AuthorizationCode, ClientId, ClientSecret, CsrfToken,
    EndpointNotSet, EndpointSet, IntrospectionUrl, IssuerUrl, JsonWebKeySet, Nonce,
    OAuth2TokenResponse, PkceCodeChallenge, PkceCodeVerifier, RedirectUrl, RefreshToken,
    RequestTokenError, Scope, StandardErrorResponse, TokenIntrospectionResponse, TokenResponse,
    TokenUrl,
};
use openidconnect::{AsyncHttpClient, HttpClientError, HttpRequest, HttpResponse};
use std::future::Future;
use std::pin::Pin;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

// 수동 EndpointSet 구성으로 exchange 빌더를 infallible하게 만든다.
// CoreClient 타입 파라미터 순서: auth, device, introspection, revocation, token, userinfo.
// auth=Set · introspection=Set · token=Set (device/revocation/userinfo=NotSet).
type KcOidcClient = CoreClient<
    EndpointSet,    // HasAuthUrl
    EndpointNotSet, // HasDeviceAuthUrl
    EndpointSet,    // HasIntrospectionUrl
    EndpointNotSet, // HasRevocationUrl
    EndpointSet,    // HasTokenUrl
    EndpointNotSet, // HasUserInfoUrl
>;

pub struct AuthClient {
    config: KeycloakConfig,
    endpoints: OidcEndpoints,
    http: reqwest::Client,
    oidc: KcOidcClient,
    validator: JwtValidator,
    /// `private_key_jwt` — set only by [`crate::KeycloakClientBuilder`]; `None` keeps the secret / secretless shape.
    assertion: Option<ClientAssertion>,
}

/// openidconnect(oauth2) 에 넘기는 HTTP 클라이언트 — 공유 `reqwest::Client` 로 보내되 본문은
/// [`TOKEN_RESPONSE_MAX_BYTES`] 까지만 읽는다. ⚠️ `request_async(&self.http)` 로 되돌리지 말 것 — oauth2 5.0 의
/// reqwest 구현은 `response.bytes()` 로 통째로 읽는다(`reqwest_client.rs`). 비공개 타입이라 §4 표면은 그대로다.
struct CappedHttp<'a> {
    http: &'a reqwest::Client,
    /// 상한 초과 문구의 주어 — `"token response"` · `"introspection response"`.
    what: &'static str,
    /// 그랜트(토큰 엔드포인트)의 응답인가 — 그 200 거부의 끝말을 고른다([`answer_refusal`]: `token response …`, 아니면
    /// `introspection response …`).
    grant: bool,
    /// 받은 본문을 쓸 수 없었는가([`unusable_body`]) — `map_token_err` 가 오류 응답의 코드를 싣지 않는다(batch r R2). oauth2 의
    /// 오류 타입은 모르는 멤버를 읽지 않고 건너뛰어(UTF-8 · 서러게이트도 보지 않는다) 그 본문의 `error` 를 코드로 내므로, 그
    /// 판정을 이 호출의 깃발로 넘긴다. 요청마다 새 `CappedHttp` 다(`AuthClient::capped`).
    withheld: AtomicBool,
    /// 받은 본문의 `token_type` 문자열 그대로 — oauth2 는 그것을 소문자로 접어 열거형으로 읽어 원래 철자를 잃는다
    /// ([`to_token_set`]). 문자열이 아니거나 없으면 비어 있다.
    served_type: OnceLock<String>,
}

impl<'c> AsyncHttpClient<'c> for CappedHttp<'_> {
    // ⚠️ oauth2 reqwest 구현과 같은 오류 타입 — 전송 실패의 문구(`map_token_err`)가 그대로다. 다른 것은 본문 읽기뿐.
    type Error = HttpClientError<reqwest::Error>;
    type Future =
        Pin<Box<dyn Future<Output = std::result::Result<HttpResponse, Self::Error>> + Send + 'c>>;

    fn call(&'c self, request: HttpRequest) -> Self::Future {
        Box::pin(async move {
            let mut response = self
                .http
                .execute(request.try_into().map_err(Box::new)?)
                .await
                .map_err(Box::new)?;
            let status = response.status();
            let json_labelled = token_content_type_is_json(response.headers());
            let mut builder = openidconnect::http::Response::builder()
                .status(status)
                .version(response.version());
            // ⚠️ Content-Type 은 줄을 옮기지 않고 SDK 의 판정만 넘긴다 — oauth2 5.0 의 `check_response_body` 는 첫 줄에
            // `to_str()` 을 불러 obs-text(0x80 …)를 품은 `application/json` 을 거부한다. 미디어 타입은 이미
            // [`token_content_type_is_json`] 이 판정했다(batch u U1) — 맞으면 `application/json` 한 줄, 아니면 없다.
            for (name, value) in response.headers() {
                if *name != reqwest::header::CONTENT_TYPE {
                    builder = builder.header(name, value);
                }
            }
            if json_labelled {
                builder = builder.header(reqwest::header::CONTENT_TYPE, "application/json");
            }
            let body = read_capped(&mut response, TOKEN_RESPONSE_MAX_BYTES)
                .await
                .map_err(Box::new)?
                .ok_or_else(|| {
                    HttpClientError::Other(format!(
                        "{} exceeds {TOKEN_RESPONSE_MAX_BYTES} bytes",
                        self.what
                    ))
                })?;
            // ⚠️ **쓸 수 없는 본문**(UTF-8 아님 · 짝 없는 서러게이트 · 한 이름 두 번 — [`unusable_body`])은 어느 상태에서도
            // 코드를 싣지 않는다(batch r R2 — 깃발을 `map_token_err` 가 읽는다).
            let unusable = unusable_body(&body);
            self.withheld.store(unusable.is_some(), Ordering::Relaxed);
            // ⚠️ **성공 상태의 OAuth 오류는 오류다** — oauth2 5.0 은 200 만 성공으로 읽고(`check_response_status`) 그 본문의
            // `error` 를 보지 않아, 같이 온 `access_token`·`active` 를 그대로 썼다(등록부 `auth-2xx-error-code-divergent`).
            // 같은 본문을 400 으로 넘겨 400 의 `error` 와 한 길로 보낸다 — `map_token_err` 의 `ServerResponse`(같은 문구 ·
            // `oauth_error_code`)이고, 그 본문의 토큰은 아무도 읽지 않는다. 문자열이 아닌 `error` 도 그렇다(400 처럼 오류 본문의
            // 해석이 실패해 코드 없는 `Auth` — 등록부 `token-response-residual-divergence` A). 쓸 수 있는 본문만이다
            // ([`carries_oauth_error`]). 200 아닌 상태는 oauth2 가 이미 오류 본문으로 읽는다.
            // 다른 본문 검사보다 먼저다 — 꼬리 붙은 본문은 JSON 객체로 풀리지 않아 여기서 걸리지 않고 아래 규칙이 정한다.
            let value = serde_json::from_slice::<serde_json::Value>(&body).ok();
            if let Some(served) = value
                .as_ref()
                .and_then(|v| v.get("token_type"))
                .and_then(serde_json::Value::as_str)
            {
                let _ = self.served_type.set(served.to_string()); // 호출마다 새 `CappedHttp` · 요청 하나다
            }
            let carried = carries_oauth_error(status, unusable, value.as_ref());
            if carried {
                builder = builder.status(reqwest::StatusCode::BAD_REQUEST);
            }
            // 그 밖의 200 은 [`answer_refusal`] 이 R3 의 순서로 정한다 — Content-Type(본문과 무관하게), 그다음 한 이름 두 번,
            // 그다음 그랜트의 상한 넘은 `id_token`(batch s E1 — openidconnect 가 그것을 풀기 전이다). 아래 꼬리 검사(해석)보다
            // 먼저다. 받은 값도 본문의 이름 · 값도 싣지 않는다.
            if let Some(refused) = answer_refusal(
                self.grant,
                status,
                carried,
                json_labelled,
                unusable,
                value.as_ref(),
            ) {
                return Err(HttpClientError::Other(refused.into()));
            }
            // ⚠️ **본문은 JSON 값 하나다** — oauth2 5.0 은 값 하나만 읽고 `end()` 를 부르지 않아(`endpoint.rs` 의
            // `endpoint_response`·`check_response_status`) `{…}garbage` 를 받았다. admin provider·JWKS·admin 파사드는
            // `from_slice` 라 거부한다 — 그 답에 맞춘다. 상태와 무관하다(오류 본문도). 분류는 다른 형식 오류와 같다.
            if trails_json_value(&body) {
                return Err(HttpClientError::Other(TRAILING_BYTES.into()));
            }
            builder.body(body).map_err(HttpClientError::Http)
        })
    }
}

/// `CappedHttp` 가 JSON 값 뒤 꼬리를 거부할 때 `HttpClientError::Other` 에 싣는 표식 — `map_token_err` 가 같음으로 알아보고
/// 그 요청의 형식 오류 문구(`Endpoint::unparsable`)로 바꾼다. 사용자에게 닿지 않는다(`CappedHttp` 의 `Other` 는 이것과 상한
/// 초과 · [`answer_refusal`] 의 표식뿐이다).
const TRAILING_BYTES: &str = "response carries bytes after its JSON value";

/// 오류 문구가 대는 엔드포인트 — 그랜트 셋은 토큰 엔드포인트, `introspect` 는 introspection 엔드포인트다. introspection 의
/// 실패도 「token endpoint rejected」 · 「token request …」 였다(등록부 `auth-error-message-misnames`). 문구만 고른다 — 계급은
/// `map_token_err` 의 갈래가 정한다.
struct Endpoint {
    /// 서버 OAuth 오류(`ServerResponse`).
    rejected: &'static str,
    /// 요청의 이름 — reqwest 오류와 oauth2 `Other` 문구의 머리.
    request: &'static str,
    /// 형식이 틀린 응답 — oauth2 의 `Parse` 와 `CappedHttp` 의 꼬리 거부([`TRAILING_BYTES`])가 함께 쓴다.
    unparsable: &'static str,
}

const TOKEN_ENDPOINT: Endpoint = Endpoint {
    rejected: "token endpoint rejected",
    request: "token request",
    unparsable: "token request failed: Failed to parse server response",
};

const INTROSPECTION_ENDPOINT: Endpoint = Endpoint {
    rejected: "introspection endpoint rejected",
    request: "introspection request",
    unparsable: "introspection request failed: Failed to parse server response",
};

/// JSON 값 하나 **뒤에** JSON 공백(SP·HTAB·LF·CR) 아닌 바이트가 있는가 — `serde_json::from_slice` 가 거부하는 모양
/// (`Deserializer::end`). 첫 값부터 안 풀리면 `false` 다 — 그 본문은 oauth2 가 지금처럼 거부한다(빈 본문의 문구 포함).
/// `IgnoredAny` 라 값을 만들지 않는다 — 중첩 한 단계에 1 바이트인 스택만 본문 상한 안에서 자란다.
fn trails_json_value(body: &[u8]) -> bool {
    let mut de = serde_json::Deserializer::from_slice(body);
    <serde::de::IgnoredAny as serde::Deserialize>::deserialize(&mut de).is_ok() && de.end().is_err()
}

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

impl AuthClient {
    /// Low-level constructor: builds its own HTTP client from `http` with redirects turned off, whatever policy the
    /// builder carries. Everything else stays as you set it: TLS, proxy, default headers and timeouts. reqwest has no
    /// timeout by default and the config's `connect_timeout` and `read_timeout` are not applied here: without `timeout`
    /// or `read_timeout` on the builder, a call to a server that never answers never returns.
    ///
    /// The config is checked again, as its fields are public: a `server_url` or `realm` that [`KeycloakConfig::new`]
    /// refuses is `KeycloakError::Config`. So are a builder that reqwest cannot build and a config `redirect_uri` that
    /// [`Self::create_authorization_request_with_redirect`] would refuse.
    ///
    /// `validator` fetches its keys with the client of the [`crate::jwks::JwksStore`] it was given, not with this one.
    ///
    /// ```no_run
    /// use keycloak_sdk::jwks::JwksStore;
    /// use keycloak_sdk::{AuthClient, JwtValidator, KeycloakConfig, KeycloakError, OidcEndpoints, reqwest};
    /// use std::time::Duration;
    ///
    /// fn auth_client(config: KeycloakConfig) -> Result<AuthClient, KeycloakError> {
    ///     // One builder for each constructor: it is not `Clone`.
    ///     let http = || {
    ///         reqwest::Client::builder()
    ///             .connect_timeout(Duration::from_secs(5))
    ///             .timeout(Duration::from_secs(30))
    ///     };
    ///     let endpoints = OidcEndpoints::new(&config);
    ///     let jwks = JwksStore::with_http_builder(endpoints.jwks(), http(), config.jwks_min_refetch_secs)?;
    ///     let validator = JwtValidator::new(&config, &endpoints, jwks)?;
    ///     AuthClient::with_http_builder(config, endpoints, http(), validator)
    /// }
    /// ```
    pub fn with_http_builder(
        config: KeycloakConfig,
        endpoints: OidcEndpoints,
        http: reqwest::ClientBuilder,
        validator: JwtValidator,
    ) -> Result<Self> {
        let config = crate::config::rechecked(config)?;
        let http = http_client::build(http, Decompress::AsBuilt)?;
        #[allow(deprecated)] // 2.0 은 `new` 를 `pub(crate)` 로 내린다 — 리다이렉트는 방금 껐다.
        Self::new(config, endpoints, http, validator)
    }

    /// Assembles the openidconnect client. A URL parse failure is converted to `KeycloakError::Config`, and so is a
    /// config `redirect_uri` that [`Self::create_authorization_request_with_redirect`] would refuse (a fragment, a
    /// character outside RFC 3986 §2, or a shape Keycloak cannot parse).
    /// No client of its own is built; the TLS, timeout and SSRF policies come with the client that
    /// [`crate::KeycloakClient::new`] builds and passes here.
    ///
    /// Low-level constructor: `http` is used as-is, including its redirect policy. Build it with
    /// `keycloak_sdk::reqwest::redirect::Policy::none()`, as [`crate::KeycloakClient::new`] does. With reqwest's
    /// default policy a 307/308 to another origin re-sends the request body: the authorization code and PKCE
    /// `code_verifier`, the `refresh_token`, the token being introspected, or (`logout`, confidential client) the
    /// `client_secret`. Elsewhere the secret travels in an `Authorization: Basic` header, which reqwest strips
    /// cross-host.
    #[deprecated(
        since = "1.4.0",
        note = "follows redirects when the client does; use `with_http_builder`, which turns them off. Removed in 2.0"
    )]
    pub fn new(
        mut config: KeycloakConfig,
        endpoints: OidcEndpoints,
        http: reqwest::Client,
        validator: JwtValidator,
    ) -> Result<Self> {
        // server_url 은 pub 필드라 KeycloakConfig::new 뒤에 바뀔 수 있다 — 같은 판정을 다시 걸고 정규형으로 둔다(config.rs).
        crate::config::check_server_url(&config.server_url)?;
        config.server_url = crate::config::canonical_server_url(&config.server_url);
        let base = endpoints.issuer();
        let core = CoreClient::new(
            ClientId::new(config.client_id.clone()),
            IssuerUrl::new(base.clone())
                .map_err(|e| KeycloakError::Config(format!("issuer url: {e}")))?,
            // 비어있는 JWKS: id_token 검증에 미사용(자체 JwtValidator가 access_token을 강화 검증).
            JsonWebKeySet::<CoreJsonWebKey>::new(Vec::new()),
        );
        // ⚠️ **빈 시크릿은 「시크릿 없음」이 아니다 — 공개 클라이언트를 기밀처럼 인증시킨다.**
        // `oauth2` 5.0.0 은 `Some(ClientSecret(""))` 을 기본 `AuthType::BasicAuth` 로 처리해
        // `Authorization: Basic base64(client_id:)` 를 붙이고 `client_id` 를 본문에서 뺀다
        // (`endpoint.rs` 의 `match (auth_type, client_secret)`). 호출하지 않으면 그 크레이트가
        // 스스로 RequestBody 로 떨어져 `client_id` 만 싣는다 — 그것이 공개 클라이언트의 계약이다.
        // 자매 구현 동형: java 는 `getClientSecret() != null` 로 갈라 `ClientID` 만 싣고,
        // go 는 `if a.cfg.ClientSecret != ""` 로 감싼다.
        let core = match config.client_secret.as_deref() {
            Some(s) => core.set_client_secret(ClientSecret::new(s.to_string())),
            None => core,
        };
        let redirect =
            RedirectUrl::new(config.redirect_uri.clone().unwrap_or_else(|| base.clone()))
                .map_err(|e| KeycloakError::Config(format!("redirect uri: {e}")))?;
        // `create_authorization_request()` 가 이 값을 싣는다 — 호출당 판과 같은 R2 · R3 · R4.
        // redirect_uri 를 설정하지 않았으면 그 자리는 issuer 다 — 거부는 설정한 적 없는 redirect_uri 가 아니라 issuer 를
        // 가리킨다(realm 은 인코딩된 조각이라 남는 원인은 server_url 이다).
        check_redirect_uri(&redirect).map_err(|e| match (&config.redirect_uri, e) {
            (None, KeycloakError::Config(m)) => KeycloakError::Config(format!(
                "issuer url: {}",
                m.strip_prefix("invalid redirect_uri: ").unwrap_or(&m)
            )),
            (_, e) => e,
        })?;
        let oidc = core
            .set_auth_uri(
                AuthUrl::new(endpoints.authorization())
                    .map_err(|e| KeycloakError::Config(format!("auth url: {e}")))?,
            )
            .set_token_uri(
                TokenUrl::new(endpoints.token())
                    .map_err(|e| KeycloakError::Config(format!("token url: {e}")))?,
            )
            .set_introspection_url(
                IntrospectionUrl::new(endpoints.introspection())
                    .map_err(|e| KeycloakError::Config(format!("introspect url: {e}")))?,
            )
            .set_redirect_uri(redirect);
        Ok(Self {
            config,
            endpoints,
            http,
            oidc,
            validator,
            assertion: None,
        })
    }

    /// Wires `private_key_jwt` (the builder's mode) — every grant, introspection and logout then carries a fresh
    /// `client_assertion`.
    pub(crate) fn with_client_assertion(mut self, assertion: Option<ClientAssertion>) -> Self {
        self.assertion = assertion;
        self
    }

    /// A fresh `client_assertion` for one request, when `private_key_jwt` is wired.
    fn client_assertion(&self) -> Result<Option<String>> {
        self.assertion
            .as_ref()
            .map(ClientAssertion::mint)
            .transpose()
    }

    /// Assembles an Authorization Code + PKCE (S256) request. Returns the CSRF state and the PKCE verifier to the caller.
    /// Verifying the state (matching it at the callback) is the caller's responsibility, since this is stateless
    /// (isomorphic with the other SDKs).
    ///
    /// `redirect_uri` is taken from the config — an app with several callbacks uses
    /// [`Self::create_authorization_request_with_redirect`].
    pub fn create_authorization_request(&self) -> AuthorizationRequest {
        self.authorization_request(None, &[])
    }

    /// The variant that takes a callback URL for this request only. It is there so that an app with several callbacks
    /// (multi-tenant, per environment) can serve them with one client, and it is isomorphic with the other eight SDKs.
    ///
    /// ⚠️ **The same value must be passed to [`Self::exchange_code_with_redirect`]** — OAuth requires the token
    /// exchange's `redirect_uri` to equal the value used at authorization (RFC 6749 §4.1.3).
    ///
    /// ⚠️ An invalid URL is `KeycloakError::Config` — per §4, the underlying type (`RedirectUrl`) and its
    /// parse error do not leak out of the facade. So is, in this order, a value with a fragment component, an empty
    /// one included (RFC 6749 §3.1.2), and a value Keycloak cannot parse (RFC 3986 §2): a control character, a space,
    /// U+007F–U+00A0 or another Unicode space separator (U+1680, U+2000–U+200A, U+2028, U+2029, U+202F, U+205F,
    /// U+3000), one of `"` `<` `>` `\` `^` `` ` `` `{` `|` `}`, or a `%` not followed by two hex digits — then nothing,
    /// or only `//`, after the scheme's `:`, or a `[` or `]` before the query of a value whose part after the scheme
    /// starts with `/`, except around one bracketed host in its authority. An accepted value is sent exactly as given.
    pub fn create_authorization_request_with_redirect(
        &self,
        redirect_uri: &str,
    ) -> Result<AuthorizationRequest> {
        self.create_authorization_request_with_params(Some(redirect_uri), &[])
    }

    /// The variant that adds query parameters to the authorization URL — `login_hint`, `prompt`, `kc_idp_hint`,
    /// `ui_locales`, `acr_values`, `max_age`, `claims`, `kc_action` and any other name the server knows. Each value is
    /// percent-encoded and arrives exactly as given; an empty one is sent as `name=`.
    ///
    /// `redirect_uri`: `None` uses the config value, as [`Self::create_authorization_request`] does; `Some` goes through
    /// the checks of [`Self::create_authorization_request_with_redirect`], and the same value must then be passed to
    /// [`Self::exchange_code_with_redirect`].
    ///
    /// ⚠️ The redirect URI is judged first, then `extra_params` entry by entry in the given order, all before anything is
    /// generated. Each refusal is `KeycloakError::Config` and never quotes a value: a name that is not one or more of
    /// `A-Z a-z 0-9 . _ ~ -`; a name the SDK sets itself or that must not be on this URL, ignoring case
    /// (`response_type`, `client_id`, `redirect_uri`, `scope`, `state`, `nonce`, `code_challenge`,
    /// `code_challenge_method`, `request`, `request_uri`, `response_mode`, `client_secret`, `client_assertion`,
    /// `client_assertion_type`, `code_verifier`); and a name given twice, ignoring case — Keycloak answers a repeated
    /// name with `invalid_request`.
    pub fn create_authorization_request_with_params(
        &self,
        redirect_uri: Option<&str>,
        extra_params: &[(&str, &str)],
    ) -> Result<AuthorizationRequest> {
        let uri = redirect_uri.map(Self::checked_redirect_url).transpose()?;
        check_extra_params(extra_params)?;
        Ok(self.authorization_request(uri, extra_params))
    }

    /// 인가요청이 싣는 호출당 redirect_uri — 상류의 파싱(R1) 뒤 `check_redirect_uri`(R2 · R3 · R4).
    fn checked_redirect_url(redirect_uri: &str) -> Result<RedirectUrl> {
        let uri = Self::redirect_url(redirect_uri)?;
        check_redirect_uri(&uri)?;
        Ok(uri)
    }

    /// 상류 `RedirectUrl` 조립 — 파싱 오류를 경계에서 SDK 타입으로 바꾼다(§4).
    fn redirect_url(redirect_uri: &str) -> Result<RedirectUrl> {
        RedirectUrl::new(redirect_uri.to_string())
            .map_err(|e| KeycloakError::Config(format!("invalid redirect_uri: {e}")))
    }

    /// 세 공개 메서드의 몸통 — `extra_params` 는 이미 검사한 것이다(`check_extra_params`).
    fn authorization_request(
        &self,
        redirect_uri: Option<RedirectUrl>,
        extra_params: &[(&str, &str)],
    ) -> AuthorizationRequest {
        let (challenge, verifier) = PkceCodeChallenge::new_random_sha256();
        // nonce는 openidconnect가 auth URL에 실어 Keycloak이 id_token에 담아 돌려준다. 호출자에게
        // 함께 돌려줘 콜백 후 exchange_code(expected_nonce)로 넘기면 id_token 재생을 막는다.
        // config.scopes를 반영(사용자 커스텀 스코프) — 정확한 "openid" 는 빼고 싣는다. `authorize_url` 이
        // 그것을 늘 맨 앞에 더하므로 그대로 더하면 `scope=openid+openid` 였다(`authorization_scopes`).
        let scopes = authorization_scopes(&self.config.scopes);
        let mut builder = self
            .oidc
            .authorize_url(
                AuthenticationFlow::<CoreResponseType>::AuthorizationCode,
                CsrfToken::new_random,
                Nonce::new_random,
            )
            .add_scopes(scopes)
            .set_pkce_challenge(challenge);
        // ⚠️ `None`이면 **건드리지 않는다** — 상류가 생성 시 값(config)을 그대로 쓴다.
        if let Some(uri) = redirect_uri {
            builder = builder.set_redirect_uri(std::borrow::Cow::Owned(uri));
        }
        let builder = extra_params
            .iter()
            .fold(builder, |b, &(name, value)| b.add_extra_param(name, value));
        let (url, csrf, nonce) = builder.url();
        AuthorizationRequest {
            url: url.to_string(),
            state: csrf.secret().clone(),
            code_verifier: verifier.into_secret(),
            nonce: nonce.secret().clone(),
        }
    }

    /// Authorization Code → token exchange. The PKCE verifier must be passed (S256 proof).
    ///
    /// When `expected_nonce` is `Some` (the nonce create_authorization_request returned), the response's id_token is
    /// checked by [`Self::validate_id_token`] (signature, iss, an `aud` containing `client_id`, exp, `typ` `"ID"` and
    /// `azp`) and then its nonce claim is compared — OIDC nonce replay protection. A mismatch, an absence or a failed
    /// verification are all rejected (fail-closed); a failed verification is the `invalid id_token` `Auth` error. `None`
    /// skips id_token validation. `expected_audience` applies only to [`Self::validate`].
    pub async fn exchange_code(
        &self,
        code: &str,
        code_verifier: &str,
        expected_nonce: Option<&str>,
    ) -> Result<TokenSet> {
        self.code_exchange(code, code_verifier, None, expected_nonce)
            .await
    }

    /// The variant that passes on the callback URL used at authorization as-is — the counterpart of
    /// [`Self::create_authorization_request_with_redirect`].
    ///
    /// ⚠️ **The pair must match.** OAuth requires the token exchange's `redirect_uri` to equal the value used at
    /// authorization (RFC 6749 §4.1.3), and when they differ Keycloak rejects it with `invalid_grant`.
    pub async fn exchange_code_with_redirect(
        &self,
        code: &str,
        code_verifier: &str,
        redirect_uri: &str,
        expected_nonce: Option<&str>,
    ) -> Result<TokenSet> {
        let uri = Self::redirect_url(redirect_uri)?;
        self.code_exchange(code, code_verifier, Some(uri), expected_nonce)
            .await
    }

    async fn code_exchange(
        &self,
        code: &str,
        code_verifier: &str,
        redirect_uri: Option<RedirectUrl>,
        expected_nonce: Option<&str>,
    ) -> Result<TokenSet> {
        let mut req = self
            .oidc
            .exchange_code(AuthorizationCode::new(code.to_string()))
            .set_pkce_verifier(PkceCodeVerifier::new(code_verifier.to_string()));
        // ⚠️ `None`이면 건드리지 않는다 — 상류가 생성 시 값(config)을 그대로 쓴다.
        if let Some(uri) = redirect_uri {
            req = req.set_redirect_uri(std::borrow::Cow::Owned(uri));
        }
        let assertion = self.client_assertion()?;
        // 기본 모드에서는 빈 목록이다 — 이 줄들은 모드와 무관하게 돈다(통합 경계 커버리지).
        let req = assertion_fields(assertion.as_deref())
            .into_iter()
            .fold(req, |r, (k, v)| r.add_extra_param(k, v.to_owned()));
        let sent = [
            self.sent_secret(),
            code,
            code_verifier,
            assertion.as_deref().unwrap_or_default(),
        ];
        let http = self.capped("token response");
        let resp = req
            .request_async(&http)
            .await
            .map_err(|e| map_token_err(e, &sent, &TOKEN_ENDPOINT, &http.withheld))?;
        let token_set = to_token_set(&resp, &http)?;
        if let Some(nonce) = expected_nonce {
            self.verify_nonce(token_set.id_token.as_deref(), nonce)
                .await?;
        }
        Ok(token_set)
    }

    // id_token의 nonce 클레임을 대조하기 전에 공개 `validate_id_token` 으로 검증한다 — id_token 검사는 하나라서
    // 교환과 소비자의 직접 호출이 갈라질 수 없다. 실패는 교환 자신의 모양(`invalid id_token: …`)으로 바꾼다.
    async fn verify_nonce(&self, id_token: Option<&str>, expected_nonce: &str) -> Result<()> {
        let id_token = id_token.ok_or_else(|| KeycloakError::Auth {
            message: "authorization code exchange failed: missing id_token for nonce validation"
                .to_string(),
            oauth_error: None,
        })?;
        let validated =
            self.validate_id_token(id_token)
                .await
                .map_err(|e| KeycloakError::Auth {
                    message: format!("authorization code exchange failed: invalid id_token: {e}"),
                    oauth_error: None,
                })?;
        let actual = validated.claims.get("nonce").and_then(|v| v.as_str());
        if actual != Some(expected_nonce) {
            return Err(KeycloakError::Auth {
                message: "authorization code exchange failed: unexpected nonce".to_string(),
                oauth_error: None,
            });
        }
        Ok(())
    }

    /// 토큰·introspection 요청에 넘길 상한 클라이언트(`CappedHttp`) — 공유 `http` 를 그대로 쓴다.
    fn capped(&self, what: &'static str) -> CappedHttp<'_> {
        CappedHttp {
            http: &self.http,
            what,
            // 그랜트 넷(client credentials · refresh · 코드 교환 둘)이 `"token response"` 로 부른다.
            grant: what == "token response",
            withheld: AtomicBool::new(false),
            served_type: OnceLock::new(),
        }
    }

    /// The client secret this client sends (empty for a public client) — what an echoed `error` is compared against
    /// (`oauth_error_code`).
    fn sent_secret(&self) -> &str {
        self.config.client_secret.as_deref().unwrap_or_default()
    }

    /// config.scopes를 openidconnect `Scope` 벡터로 변환한다(client-credentials — 인가요청은 `authorization_scopes`).
    /// 비면 "openid" 폴백 — token_provider(admin 경로)와 동형.
    fn scopes(&self) -> Vec<Scope> {
        if self.config.scopes.is_empty() {
            vec![Scope::new("openid".to_string())]
        } else {
            self.config
                .scopes
                .iter()
                .map(|s| Scope::new(s.clone()))
                .collect()
        }
    }

    /// Client Credentials flow (admin glue, service accounts). Puts config.scopes on the request
    /// (without that, custom scopes would be ignored and an under-scoped token issued — isomorphic with authz-url and
    /// token_provider).
    pub async fn client_credentials_token(&self) -> Result<TokenSet> {
        let assertion = self.client_assertion()?;
        let sent = [self.sent_secret(), assertion.as_deref().unwrap_or_default()];
        let http = self.capped("token response");
        let req = self
            .oidc
            .exchange_client_credentials()
            .add_scopes(self.scopes());
        // 기본 모드에서는 빈 목록이다 — 이 줄들은 모드와 무관하게 돈다(통합 경계 커버리지).
        let req = assertion_fields(assertion.as_deref())
            .into_iter()
            .fold(req, |r, (k, v)| r.add_extra_param(k, v.to_owned()));
        let resp = req
            .request_async(&http)
            .await
            .map_err(|e| map_token_err(e, &sent, &TOKEN_ENDPOINT, &http.withheld))?;
        to_token_set(&resp, &http)
    }

    /// Refresh Token → a new token set.
    pub async fn refresh(&self, refresh_token: &str) -> Result<TokenSet> {
        let rt = RefreshToken::new(refresh_token.to_string());
        let assertion = self.client_assertion()?;
        let sent = [
            self.sent_secret(),
            refresh_token,
            assertion.as_deref().unwrap_or_default(),
        ];
        let http = self.capped("token response");
        let req = self.oidc.exchange_refresh_token(&rt);
        // 기본 모드에서는 빈 목록이다 — 이 줄들은 모드와 무관하게 돈다(통합 경계 커버리지).
        let req = assertion_fields(assertion.as_deref())
            .into_iter()
            .fold(req, |r, (k, v)| r.add_extra_param(k, v.to_owned()));
        let resp = req
            .request_async(&http)
            .await
            .map_err(|e| map_token_err(e, &sent, &TOKEN_ENDPOINT, &http.withheld))?;
        to_token_set(&resp, &http)
    }

    /// Delegates access_token validation to the hardened `JwtValidator` (RS256 pin · iss · aud · exp · nbf · skew ·
    /// DoS-safe JWKS), which accepts it only when its payload `typ` is `Bearer` or `DPoP`, ignoring ASCII case — another
    /// Keycloak kind (`typ` claim `ID`, `Refresh`, `Offline`, `Logout` or `Serialized-ID`) is refused by name, anything
    /// else (a missing `typ` included) without quoting it. An id_token is [`Self::validate_id_token`]'s.
    ///
    /// ⚠️ A forced JWKS refetch (unknown kid) runs to completion even if this call is cancelled, but it ends together with
    /// the tokio runtime that spawned it if that runtime shuts down first, and tokens signed with the new key are then
    /// rejected with `unknown kid (refetch rate-limited)` until the window (`jwks_min_refetch_secs`) passes — a sync
    /// wrapper that builds a runtime per call and cuts it off on a timeout should reuse the runtime.
    pub async fn validate(&self, access_token: &str) -> Result<ValidatedToken> {
        self.validator.validate(access_token).await
    }

    /// Validates an id_token exactly as [`Self::exchange_code`] does before it compares the nonce: the signature against
    /// the key store [`Self::validate`] uses (one JWKS cache, one set of refetch gates), the algorithm pin, the length
    /// cap, an exact `iss`, an `aud` that contains this client's `client_id` — whatever `expected_audience` says, which
    /// names the access-token audience — `exp` with the clock skew, a payload `typ` that is exactly `"ID"` (what Keycloak
    /// puts on every id_token), and `azp` per OIDC Core §3.1.3.7 steps 4–5: required when `aud` has several values, and
    /// equal to `client_id` when present. It takes no nonce — comparing one is [`Self::exchange_code`]'s. A failure is
    /// `KeycloakError::TokenValidation`, as with [`Self::validate`].
    pub async fn validate_id_token(&self, id_token: &str) -> Result<ValidatedToken> {
        self.validator
            .validate_id_token(id_token, &self.config.client_id)
            .await
    }

    /// RFC7662 introspection. The openidconnect builder parses the response → converted at the boundary to
    /// `IntrospectionResult`.
    pub async fn introspect(&self, token: &str) -> Result<IntrospectionResult> {
        let at = AccessToken::new(token.to_string());
        let assertion = self.client_assertion()?;
        let sent = [
            self.sent_secret(),
            token,
            assertion.as_deref().unwrap_or_default(),
        ];
        let http = self.capped("introspection response");
        let req = self.oidc.introspect(&at);
        // 기본 모드에서는 빈 목록이다 — 이 줄들은 모드와 무관하게 돈다(통합 경계 커버리지).
        let req = assertion_fields(assertion.as_deref())
            .into_iter()
            .fold(req, |r, (k, v)| r.add_extra_param(k, v.to_owned()));
        let resp = req
            .request_async(&http)
            .await
            .map_err(|e| map_token_err(e, &sent, &INTROSPECTION_ENDPOINT, &http.withheld))?;
        Ok(IntrospectionResult {
            active: resp.active(),
            username: resp.username().map(str::to_string),
            client_id: resp.client_id().map(|c| c.as_str().to_string()),
        })
    }

    /// Back-channel logout (invalidates the refresh_token). openidconnect has no builder for it, so this is a hand-written
    /// POST over the shared http.
    ///
    /// ⚠️ **The status code is always checked.** `reqwest`'s `send()` returns `Err` **only on a transport failure** and
    /// hands back 400/401/404 as `Ok(Response)` — so written as `send().await?; Ok(())`, the caller believes the logout
    /// succeeded while the session is still alive. The eight sibling languages all surface a non-2xx as an error
    /// (measured on Node, .NET, Ruby, PHP and Go). Only this one did not.
    ///
    /// ⚠️ **No status code gets special treatment.** A 404 is usually a misconfigured end-session path or realm, so
    /// swallowing it would keep the misconfiguration invisible forever, and letting a 400 ("refresh_token already
    /// invalidated") through would also let through genuine client errors of the same class.
    ///
    /// Only HTTP 204, Keycloak's answer, is success. Any other status is `KeycloakError::Auth`
    /// (`logout failed (HTTP <status>)`) once its body has arrived — the body is read up to 1,048,576 bytes and dropped.
    /// An answer that does not arrive in full (its body cut short, stalled past the HTTP client's timeout or over that cap) is
    /// `KeycloakError::Transport`, like a request that gets no answer.
    pub async fn logout(&self, refresh_token: &str) -> Result<()> {
        // ⚠️ 공개 클라이언트에는 `client_secret` 를 **싣지 않는다**(빈 값도 아니다) — go 의
        // `if a.cfg.ClientSecret != ""` · .NET 의 `if (_cfg.ClientSecret is { } secret)` 와 동형.
        let mut params: Vec<(&str, &str)> = vec![
            ("client_id", self.config.client_id.as_str()),
            ("refresh_token", refresh_token),
        ];
        if let Some(secret) = self.config.client_secret.as_deref() {
            params.push(("client_secret", secret));
        }
        let assertion = self.client_assertion()?;
        params.extend(assertion_fields(assertion.as_deref()));
        let mut resp = self
            .http
            .post(self.endpoints.end_session())
            .form(&params)
            .send()
            .await
            .map_err(|e| KeycloakError::Transport(format!("logout: {e}")))?;
        let status = resp.status();
        // Keycloak 의 성공은 204 뿐이다 — is_success()(2xx 전부)는 가로챈 200 로그인 페이지도 성공으로 봤다
        // (등록부 logout-2xx-html-false-success, 2026-11-12 판정).
        if status != reqwest::StatusCode::NO_CONTENT {
            // 판정은 상태가 하고 본문은 버리지만, 계급은 그 답이 끝까지 왔는가가 정한다 — 끊김 · 기한 · 상한 초과는
            // `Transport` 다(측정되는 `jwks.rs` 의 `drain_capped` · 등록부 logout-body-unread-class-divergent: 일곱 언어와 같다).
            drain_capped(&mut resp, TOKEN_RESPONSE_MAX_BYTES, "logout response").await?;
            return Err(KeycloakError::Auth {
                message: format!("logout failed (HTTP {})", status.as_u16()),
                oauth_error: None,
            });
        }
        Ok(())
    }
}

/// 받은 `token_type` 문자열, 없으면 열거형의 철자(bearer 는 Keycloak 의 `Bearer`) — [`to_token_set`].
fn token_type_of(served: Option<&String>, parsed: &CoreTokenType) -> String {
    match (served, parsed) {
        (Some(served), _) => served.clone(),
        (None, CoreTokenType::Bearer) => "Bearer".to_string(),
        (None, other) => other.as_ref().to_string(),
    }
}

/// openidconnect 토큰 응답 → SDK `TokenSet`(하위 타입을 공개 API에서 은닉).
/// ⚠️ **타입이 안전해도 빈 값은 남는다.** `CoreTokenResponse` 는 `access_token` 이 문자열이
/// 아니면 역직렬화에서 떨어지지만 **빈 문자열은 통과**시킨다. `token_provider` 와 같은 계약을
/// 여기서도 건다 — 쓸 수 없는 토큰으로 성공을 돌려주지 않는다.
/// `token_type` 은 서버가 보낸 문자열 그대로다(`CappedHttp::served_type` — 자매 여덟과 같다). oauth2 의 `BasicTokenType` 은
/// 소문자로 접은 값이라 그것을 찍으면 `DPoP` 가 `Extension("dpop")` 이었다. 받은 문자열이 없을 때만(오지 않는다 — oauth2 가
/// `token_type` 없는 본문을 거부한다) 열거형의 철자를 쓰고, bearer 는 Keycloak 의 `Bearer` 다.
fn to_token_set(resp: &CoreTokenResponse, http: &CappedHttp<'_>) -> Result<TokenSet> {
    let access_token = resp.access_token().secret();
    if access_token.is_empty() {
        return Err(KeycloakError::Auth {
            message: "token response has no usable access_token".into(),
            oauth_error: None,
        });
    }
    let expires_in = resp.expires_in().map(|d| d.as_secs()).unwrap_or(0);
    Ok(TokenSet {
        access_token: access_token.clone(),
        token_type: token_type_of(http.served_type.get(), resp.token_type()),
        expires_in,
        refresh_token: resp.refresh_token().map(|r| r.secret().clone()),
        id_token: resp.id_token().map(|t| t.to_string()),
        scope: resp
            .scopes()
            .map(|s| s.iter().map(|x| x.as_str()).collect::<Vec<_>>().join(" ")),
        // 서버 값이다 — 터무니없는 수명은 「먼 미래」로 포화한다(감겨 과거가 되거나 패닉하지 않는다).
        expires_at: if expires_in > 0 {
            Some(now_secs().saturating_add(expires_in))
        } else {
            None
        },
    })
}

/// openidconnect `RequestTokenError` → `KeycloakError`. 서버 OAuth 오류와, **끝까지 온 쓸 수 없는 응답**(JSON 아님 · 틀린
/// 타입 · `access_token` 없음 · 빈 오류 본문 · 틀린 Content-Type · 값 뒤 꼬리 · 따라가다 실패한 리다이렉트 — 마지막은
/// 소비자가 준 클라이언트에서만 난다)은 `Auth` 다. `Transport` 는 응답이 다 오지 않은
/// 것(네트워크 · 타임아웃 · 상한 초과)과 보내지 못한 요청뿐이다 — 아홉 언어 판정(#935: 「응답이 끝까지 왔고 쓸 토큰 응답이 아닌 것은
/// auth」 · 등록부 `token-response-class-divergent`). 예전에는 형식 오류를 전부 `Transport` 로 냈고, 같은 응답을
/// [`ClientCredentialsTokenProvider`](crate::ClientCredentialsTokenProvider) 는 `access_token` 이 없으면 `Auth` 로 냈다(언어 안 분리).
///
/// ⚠️ **응답이 보낸 글자를 옮기지 않는다 — OAuth 오류 코드 하나만 옮긴다.** 예전에는 `oauth_error` 에
/// `StandardErrorResponse` 의 `Display`(`error: error_description (see error_uri)`)를 통째로 실어, 받은
/// 토큰을 되울리는 `error_description`·`error_uri` 가 `{:?}` 로 원문 그대로 찍혔고, `Other` 문구는 응답
/// Content-Type 헤더 값을 인용했다(실측 2026-09-26 — `tests/hostile_token_response.rs`). `Parse` 의 serde
/// 오류는 틀린 타입의 문자열 값을 인용하고 원 본문을 품으므로 그 문구도 옮기지 않는다.
///
/// `endpoint` 는 문구가 대는 엔드포인트다([`TOKEN_ENDPOINT`] · [`INTROSPECTION_ENDPOINT`]) — 계급은 아래 갈래가 정하고 그것과
/// 무관하다. `withheld` 는 그 요청의 `CappedHttp` 가 받은 본문을 쓸 수 없었는가다 — 그러면 오류 응답의 코드를 싣지 않는다.
fn map_token_err(
    e: RequestTokenError<HttpClientError<reqwest::Error>, TokenErrorResponse>,
    sent: &[&str],
    endpoint: &Endpoint,
    withheld: &AtomicBool,
) -> KeycloakError {
    use openidconnect::RequestTokenError as RTE;
    match e {
        // 200 이 `error` 를 실어 온 본문도 여기로 온다(`CappedHttp` 가 400 으로 넘긴다).
        RTE::ServerResponse(resp) => KeycloakError::Auth {
            message: endpoint.rejected.into(),
            // RFC 6749 §5.2 의 `error` — 코드다. description·uri 는 서버의 자유 서술이라 싣지 않는다.
            // 코드 자리에 코드 아닌 값(되울린 토큰)이나 그 요청이 보낸 비밀(`sent`)과 겹치는 값이 오면 그것도 싣지
            // 않고(`oauth_error_code`), 쓸 수 없는 본문이면 어떤 코드도 싣지 않는다(`error_answer_code`).
            oauth_error: error_answer_code(
                resp.error().as_ref(),
                sent,
                withheld.load(Ordering::Relaxed),
            ),
        },
        // `Other` 는 `CappedHttp` 만 만든다 — 값 뒤 바이트(표식 [`TRAILING_BYTES`])는 끝까지 온 쓸 수 없는 응답이라 아래
        // `Parse` 와 같은 `Auth` · 같은 문구다. 상한 초과는 다 받지 않은 응답이라 `Transport` 이고 `CappedHttp` 의 고정 문구 그대로다
        // (admin 레인과 같다). 나머지 표식은 200 의 거부다(아래).
        RTE::Request(HttpClientError::Other(msg)) if msg == TRAILING_BYTES => KeycloakError::Auth {
            message: endpoint.unparsable.into(),
            oauth_error: None,
        },
        // `application/json` 이 아닌 · 한 이름을 두 번 댄 200 토큰 · introspection 응답(`CappedHttp` — 표식이 곧 문구의
        // 끝)도 끝까지 온 쓸 수 없는 응답이라 코드 없는 `Auth` 다.
        RTE::Request(HttpClientError::Other(msg)) if is_answer_refusal(&msg) => {
            refusal_error(endpoint.request, &msg)
        }
        RTE::Request(HttpClientError::Other(msg)) => KeycloakError::Transport(msg),
        // reqwest 오류의 계급은 provider 와 한 함수다(`token_http_error` — 리다이렉트 실패만 온 응답이라 `Auth`).
        RTE::Request(re) => {
            let message = format!("{}: {re}", endpoint.request);
            match &re {
                HttpClientError::Reqwest(e) => token_http_error(e, message),
                _ => KeycloakError::Transport(message),
            }
        }
        RTE::Parse(..) => KeycloakError::Auth {
            message: endpoint.unparsable.into(),
            oauth_error: None,
        },
        RTE::Other(msg) => {
            let message = format!(
                "{} failed: Other error: {}",
                endpoint.request,
                other_message(&msg)
            );
            // 보내지도 못한 요청(준비 실패)만 전송이다 — 빈 오류 본문 · 틀린 Content-Type 은 끝까지 온 응답이다.
            // ⚠️ oauth2 의 device flow(`devicecode.rs` 의 `compute_timeout`)는 접두 없이 보내기 전 `Other` 를 만든다 — 이
            // SDK 는 그 흐름을 쓰지 않는다. 쓰게 되면 이 갈래를 다시 본다(#951 독립 레그).
            if msg.starts_with("failed to prepare request: ") {
                KeycloakError::Transport(message)
            } else {
                KeycloakError::Auth {
                    message,
                    oauth_error: None,
                }
            }
        }
    }
}

/// openidconnect `CoreClient` 의 토큰·introspect 오류 응답 타입.
type TokenErrorResponse = StandardErrorResponse<CoreErrorResponseType>;

/// oauth2 5.0 이 `RequestTokenError::Other` 에 싣는 문구 중 **응답 입력을 인용하지 않는 것**만 옮긴다.
/// ⚠️ 허용 목록이다 — 모르는 문구는 숨기는 쪽으로 떨어진다(상류가 문구를 바꿔도 새지 않는다).
fn other_message(msg: &str) -> &str {
    const FIXED: [&str; 2] = [
        "server returned empty error response",
        "server returned empty response body",
    ];
    if FIXED.contains(&msg) || msg.starts_with("failed to prepare request: ") {
        msg
    } else if msg.starts_with("unexpected response Content-Type") {
        // 원문은 헤더 값을 인용한다 — 값은 빼고 의미만 남긴다.
        "unexpected response Content-Type (value withheld), should be `application/json`"
    } else {
        "unexpected response (detail withheld)"
    }
}

// AuthClient는 client-credentials 소스로서 TokenProvider를 구현(admin이 이 trait로만 토큰을 받는다).
#[async_trait]
impl TokenProvider for AuthClient {
    async fn access_token(&self) -> Result<String> {
        Ok(self.client_credentials_token().await?.access_token)
    }
}

#[cfg(test)]
mod tests {
    // introspect 매핑 스모크(wiremock): openidconnect introspect 빌더가 RFC7662 응답을
    // 파싱하고 경계에서 IntrospectionResult로 변환되는지 확인. 전 흐름은 Task 11 통합테스트.
    use super::*;
    use crate::jwks::JwksStore;
    use crate::jwt::JWT_MAX_BYTES;
    use base64::Engine;
    use base64::engine::general_purpose::URL_SAFE_NO_PAD;
    use jsonwebtoken::{Algorithm, EncodingKey, Header, encode};
    use rsa::pkcs1::{EncodeRsaPrivateKey, LineEnding};
    use rsa::traits::PublicKeyParts;
    use rsa::{RsaPrivateKey, RsaPublicKey};
    use serde_json::json;
    use std::time::{SystemTime, UNIX_EPOCH};
    use wiremock::matchers::{method, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    // (priv_pem, jwk) 픽스처 — jwt.rs 테스트와 동일 패턴. kid="test-kid".
    fn make_rsa() -> (String, serde_json::Value) {
        let mut rng = rand::thread_rng();
        let sk = RsaPrivateKey::new(&mut rng, 2048).unwrap();
        let pk = RsaPublicKey::from(&sk);
        let n = URL_SAFE_NO_PAD.encode(pk.n().to_bytes_be());
        let e = URL_SAFE_NO_PAD.encode(pk.e().to_bytes_be());
        let priv_pem = sk.to_pkcs1_pem(LineEnding::LF).unwrap().to_string();
        let jwk = json!({"kty":"RSA","kid":"test-kid","use":"sig","alg":"RS256","n":n,"e":e});
        (priv_pem, jwk)
    }

    /// typ 는 `ID` 다 — Keycloak 이 모든 id_token 에 싣는 값이고, id_token 검사는 그 밖을 거부한다.
    fn sign_id_token(priv_pem: &str, iss: &str, aud: &str, nonce: &str) -> String {
        let mut h = Header::new(Algorithm::RS256);
        h.kid = Some("test-kid".into());
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs();
        let claims =
            json!({"sub":"u","iss":iss,"aud":aud,"exp":now+300,"iat":now,"nonce":nonce,"typ":"ID"});
        let ek = EncodingKey::from_rsa_pem(priv_pem.as_bytes()).unwrap();
        encode(&h, &claims, &ek).unwrap()
    }

    // AuthClient + JWKS(/certs)를 mount한 MockServer + issuer를 돌려준다. jwk를 서명 키의 공개키로
    // mount하므로 sign_id_token(priv_pem, ...)이 만든 id_token이 검증을 통과한다.
    async fn nonce_fixture() -> (AuthClient, String, String) {
        let (priv_pem, jwk) = make_rsa();
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/realms/it-realm/protocol/openid-connect/certs"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"keys":[jwk]})))
            .mount(&server)
            .await;
        let uri = Box::leak(Box::new(server)).uri();
        let config = KeycloakConfig::new(uri, "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        let endpoints = OidcEndpoints::new(&config);
        let issuer = endpoints.issuer();
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        let auth = AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap();
        (auth, priv_pem, issuer)
    }

    // ── 인가요청·토큰교환의 redirect_uri 를 호출당 받는가 (나머지 여덟 SDK 와 동형) ──
    //
    // 왜: 콜백이 여럿인 앱(멀티테넌트·환경별)이 클라이언트 하나로 그것을 섬겨야 한다. rust 와 php
    // 만 생성 시 config 값에 묶여 있었고, 하네스 conformance 가 그 비대칭을 빨갛게 냈다.
    // ⚠️ rust 는 기본 인자가 없으므로 **새 메서드**다(가산적 — semver 파괴 아님).
    fn test_auth() -> AuthClient {
        let config = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
        let endpoints = OidcEndpoints::new(&config);
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap()
    }

    #[tokio::test]
    async fn authorization_request_uses_per_call_redirect_uri() {
        let auth = test_auth();
        let req = auth
            .create_authorization_request_with_redirect("https://tenant-b.app/callback")
            .expect("valid redirect uri must be accepted");
        assert!(
            req.url
                .contains("redirect_uri=https%3A%2F%2Ftenant-b.app%2Fcallback"),
            "per-call redirect_uri must land on the authorization URL, got: {}",
            req.url
        );
    }

    #[tokio::test]
    async fn authorization_request_without_redirect_keeps_config_value() {
        // 기존 메서드는 그대로다 — 가산적 변경임을 고정한다.
        let auth = test_auth();
        let req = auth.create_authorization_request();
        assert!(
            req.url.contains("redirect_uri="),
            "config redirect_uri must still be used by the existing method"
        );
        assert!(
            !req.url.contains("tenant-b"),
            "existing method must not pick up a per-call value"
        );
    }

    #[tokio::test]
    async fn per_call_redirect_uri_is_validated_at_the_boundary() {
        // ⚠️ §4 — 하위 타입(`RedirectUrl`)은 파사드 뒤에 숨는다. 잘못된 URL 은 상류 오류가
        // 새지 않고 `KeycloakError::Config` 로 변환돼야 한다.
        let auth = test_auth();
        let err = auth
            .create_authorization_request_with_redirect("not a url")
            .expect_err("invalid redirect uri must be rejected");
        assert!(
            matches!(err, KeycloakError::Config(_)),
            "boundary must translate to KeycloakError::Config, got: {err:?}"
        );
    }

    // ── RFC 6749 §3.1.2 — 인가요청의 redirect_uri (등록부 authz-request-redirect-unvalidated) ──
    //
    // 절대 URI(R1)는 `url::Url` 파싱이 이미 강제한다 — 그 문구(`invalid redirect_uri: <파싱 오류>`)를 그대로 둔다.
    // 새 것은 fragment(R2)와 RFC 3986 §2 밖의 문자(R3)다: `Url::parse` 는 둘 다 받아 주고(R3 은 자기 사본에서 퍼센트
    // 인코딩한다), 상류(oauth2 `RedirectUrl`)는 호출자의 문자열 **원본**을 두 요청에 그대로 싣는다(실측) — 그 원본을
    // Keycloak 이 `java.net.URI.create` 로 파싱해 거부한다. 검사만 한다 — 고치지 않는다.
    const REDIRECT_R2: &str = "invalid redirect_uri: a fragment is not allowed (RFC 6749 §3.1.2)";
    const REDIRECT_R3: &str = "invalid redirect_uri: not a valid URI (RFC 3986 §2)";

    fn with_char(cp: u32) -> String {
        format!(
            "https://app/c{}b",
            char::from_u32(cp).expect("a scalar value")
        )
    }

    fn redirect_refusal(r: Result<AuthorizationRequest>) -> String {
        match r {
            Err(KeycloakError::Config(m)) => m,
            other => panic!("expected KeycloakError::Config, got {other:?}"),
        }
    }

    /// 절대 URI 가 아니면 파싱 오류 문구 그대로다(R1 — 새 문구 없음). `cb#f` 도 R1 이다(R1 이 R2 보다 먼저).
    #[tokio::test]
    async fn authorization_request_refuses_a_relative_redirect_uri_with_the_parse_message() {
        let auth = test_auth();
        for input in ["", "cb", "/cb", "//app/cb", "not a url", "cb#f"] {
            let msg = redirect_refusal(auth.create_authorization_request_with_redirect(input));
            assert!(
                msg.starts_with("invalid redirect_uri: "),
                "{input:?}: {msg}"
            );
            assert_ne!(msg, REDIRECT_R2, "{input:?}: R1 comes before R2");
        }
    }

    /// fragment 성분 — 빈 fragment(`…#`)도 fragment 다.
    #[tokio::test]
    async fn authorization_request_refuses_a_redirect_uri_with_a_fragment() {
        let auth = test_auth();
        for input in ["https://app/cb#", "https://app/cb#f"] {
            let msg = redirect_refusal(auth.create_authorization_request_with_redirect(input));
            assert_eq!(msg, REDIRECT_R2, "{input:?}");
        }
    }

    /// R3 — Keycloak 의 `URI.create` 가 던지는 값(Amendment 1·3). `https://app/c b#f` 는 R2 다(R2 가 R3 보다 먼저).
    #[tokio::test]
    async fn authorization_request_refuses_a_redirect_uri_keycloak_cannot_parse() {
        let auth = test_auth();
        for input in [
            "https://app/c b".to_string(),
            "https://app/cb\n".to_string(),
            "https://app/c\\b".to_string(),
            "https://app/c%zz".to_string(),
            with_char(0xa0),
            with_char(0x3000),
            with_char(0x2028),
        ] {
            let msg = redirect_refusal(auth.create_authorization_request_with_redirect(&input));
            assert_eq!(msg, REDIRECT_R3, "{input:?}");
        }
        let msg =
            redirect_refusal(auth.create_authorization_request_with_redirect("https://app/c b#f"));
        assert_eq!(msg, REDIRECT_R2, "R2 comes before R3");
    }

    /// R3 의 문자 집합 전수 — U+0000–U+0020 · U+007F–U+00A0 · 유니코드 공백 구분자 · ASCII 아홉 · 16진 두 자리가
    /// 따르지 않는 `%`. 파싱(R1)이 먼저 거부하는 것이 없음까지 본다 — 전부 R3 문구여야 한다.
    #[tokio::test]
    async fn authorization_request_r3_character_set() {
        let auth = test_auth();
        let mut refused: Vec<String> = (0x00..=0x20).chain(0x7f..=0xa0).map(with_char).collect();
        refused.extend(
            [0x1680, 0x2028, 0x2029, 0x202f, 0x205f, 0x3000]
                .into_iter()
                .chain(0x2000..=0x200a)
                .map(with_char),
        );
        refused.extend("\"<>\\^`{|}".chars().map(|c| with_char(c as u32)));
        refused.extend(
            [
                "https://app/cb%",
                "https://app/cb%2",
                "https://app/c%2zb",
                "https://app/c%z2b",
                "https://app/c%%20b",
                "https://app/cb?x=%G0",
            ]
            .map(String::from),
        );
        for input in refused {
            let msg = redirect_refusal(auth.create_authorization_request_with_redirect(&input));
            assert_eq!(msg, REDIRECT_R3, "{input:?}");
        }
    }

    #[tokio::test]
    async fn authorization_request_refusal_does_not_quote_the_input() {
        let auth = test_auth();
        for input in [
            "cb-CANARY-7d1f",
            "https://app/cb#CANARY-7d1f",
            "https://app/c CANARY-7d1f",
        ] {
            let msg = redirect_refusal(auth.create_authorization_request_with_redirect(input));
            assert!(!msg.contains("CANARY"), "{input:?}: {msg}");
        }
    }

    /// 받은 값은 고치지 않는다 — URL 의 redirect_uri 를 디코드하면 입력과 정확히 같다(대문자 스킴·호스트도).
    /// R3 대조: `%20` · `ü` · 쿼리의 `[ ]` 와, 공백 구분자가 아닌 이웃(U+00A1 · U+00AD · U+200B · U+FEFF · U+1F600 —
    /// URI.create 가 받는다, JDK 21.0.8 실측)은 받는다.
    #[tokio::test]
    async fn authorization_request_carries_an_accepted_redirect_uri_verbatim() {
        let auth = test_auth();
        let mut accepted: Vec<String> = [
            "https://app/cb",
            "https://app/cb?x=1",
            "myapp:/cb",
            "com.example.app:/oauth2redirect",
            "HTTP://LOCALHOST/cb",
            "https://app/c%20b",
            "https://app/cüb",
            "https://app/cb?x=[1]",
            "https://app/c'b",
            "https://app/cb?x=$&y=(+*,;=)@:",
            // R4 대조 — 괄호 친 호스트 하나(userinfo · 포트 포함) · query 의 괄호 · 불투명 값의 괄호(JDK 21.0.8 실측).
            "https://[::1]/cb",
            "https://[::1]:8443/cb",
            "https://u@[::1]:8443/cb",
            "https://[::1]",
            "https://[::1]:/cb",
            "https://[::1]?x=[2]",
            "myapp:c[b",
            "urn:x[y]",
        ]
        .map(String::from)
        .to_vec();
        accepted.extend([0xa1, 0xad, 0x200b, 0xfeff, 0x1f600].map(with_char));
        for input in accepted {
            let input = input.as_str();
            let req = auth
                .create_authorization_request_with_redirect(input)
                .unwrap_or_else(|e| panic!("{input:?} refused: {e:?}"));
            let url = url::Url::parse(&req.url).expect("authorization URL");
            let sent: Vec<String> = url
                .query_pairs()
                .filter(|(k, _)| k == "redirect_uri")
                .map(|(_, v)| v.into_owned())
                .collect();
            assert_eq!(sent, vec![input.to_string()], "{input:?}: {}", req.url);
        }
    }

    // ── R4 — Keycloak 의 `URI.create` 가 거부하는 모양 (등록부 redirect-uri-r3-narrower-than-keycloak) ──
    //
    // 문자는 R3 안이지만 JDK 21.0.8 의 `URI.create` 가 거부한다: scheme 뒤가 빈 값, query 앞의 `[` `]`(괄호 친 호스트
    // 하나 밖). 문구는 R3 과 같다. R1 은 `url::Url` 파싱이다 — 그것이 먼저 거부하는 값은 파싱 문구 그대로다(WHATWG
    // 파서는 호스트 자리의 괄호 · 숫자 아닌 포트 · 빈 호스트를 거부한다). 판정은 원본 문자열이다 — 그것이 나간다.

    /// 호출당 인가요청 하나의 판정 — 받음 · R2 · R3 문구, 그 밖의 `invalid redirect_uri: …` 는 R1(파싱) 문구.
    fn redirect_outcome(auth: &AuthClient, input: &str) -> &'static str {
        match auth.create_authorization_request_with_redirect(input) {
            Ok(_) => "accepted",
            Err(KeycloakError::Config(m)) if m == REDIRECT_R2 => "R2",
            Err(KeycloakError::Config(m)) if m == REDIRECT_R3 => "R3",
            Err(KeycloakError::Config(m)) if m.starts_with("invalid redirect_uri: ") => "R1",
            Err(e) => panic!("{input:?}: expected KeycloakError::Config, got {e:?}"),
        }
    }

    #[tokio::test]
    async fn authorization_request_refuses_a_shape_keycloak_cannot_parse() {
        let auth = test_auth();
        let cases = [
            // R4 — `URI.create` 가 거부하고 `Url::parse` 는 받는 값.
            ("myapp:", "R3"),
            ("https://app/c[b", "R3"),
            ("https://app/c]b", "R3"),
            ("myapp:/c[b", "R3"),
            ("https://[::1]/c[b", "R3"),
            ("https://u[@[::1]/cb", "R3"),
            // `Url::parse`(R1)가 먼저 거부한다 — `https:/` 는 `URI.create` 가 받지만 WHATWG 파서가 빈 호스트로 거부한다
            // (R1 이 Keycloak 보다 좁은 자리 — 이 시험은 그대로임을 적어 둔다).
            ("https:", "R1"),
            ("https:/", "R1"),
            ("https://app[1]/cb", "R1"),
            ("https://[::1]]/cb", "R1"),
            ("https://[::1][::2]/cb", "R1"),
            ("https://[::1]:x/cb", "R1"),
            // 순서 — R2 가 R4 보다 먼저, R3 · R4 둘 다면 R3 의 칸(같은 문구 — 갈래는 redirect_uri.rs 의 시험이 본다).
            ("https://app/c[b#f", "R2"),
            ("https://app/c[b c", "R3"),
        ];
        let wrong: Vec<String> = cases
            .iter()
            .filter_map(|(input, want)| {
                let got = redirect_outcome(&auth, input);
                (got != *want).then(|| format!("{input:?} → {got}, want {want}"))
            })
            .collect();
        assert!(wrong.is_empty(), "redirect_uri outcomes: {wrong:#?}");
    }

    /// 벡터 표(Keycloak 의 `URI.create` 판정 — `redirect_uri.rs`)의 행 전부를 공개 메서드로. R1(`url::Url` — WHATWG)이 먼저
    /// 거부하는 행은 파싱 문구이고, R1 을 지난 행은 Keycloak 과 같다 — 받는 행은 URL 에 그대로 실리고, 거부 행은 R3 문구다
    /// (zone id 셋도 R3 — 의도한 차이). R1 은 Keycloak 보다 좁다: 빈 호스트 · 앞 0 이 붙은 IPv4 조각 · zone id · 65535 위의
    /// 포트 · 숫자 아닌 포트 · 범위 밖 IPv4 호스트는 받는 행이어도 R1 에서 끝난다(이 시험은 그대로임을 적어 둔다).
    #[tokio::test]
    async fn authorization_request_judges_the_uri_create_vectors_as_keycloak_does() {
        use crate::redirect_uri::{URI_CREATE_VECTORS, ZONE_ID_R3};
        let auth = test_auth();
        let mut wrong = Vec::new();
        let mut past_r1 = Vec::new();
        for &(input, keycloak_accepts) in URI_CREATE_VECTORS {
            let want = if url::Url::parse(input).is_err() {
                "R1"
            } else if keycloak_accepts && !ZONE_ID_R3.contains(&input) {
                "accepted"
            } else {
                "R3"
            };
            let got = redirect_outcome(&auth, input);
            if got != want {
                wrong.push(format!("{input:?} → {got}, want {want}"));
            } else if want == "accepted" {
                let req = auth
                    .create_authorization_request_with_redirect(input)
                    .expect("accepted above");
                let url = url::Url::parse(&req.url).expect("authorization URL");
                let sent: Vec<String> = url
                    .query_pairs()
                    .filter(|(k, _)| k == "redirect_uri")
                    .map(|(_, v)| v.into_owned())
                    .collect();
                assert_eq!(sent, [input], "{input:?}: {}", req.url);
            }
            if want != "R1" {
                past_r1.push(want);
            }
        }
        assert!(wrong.is_empty(), "redirect_uri outcomes: {wrong:#?}");
        // 표가 R1 에서 다 끝나 이 시험이 아무것도 재지 않는 일이 없다 — R1 을 지난 행에 받음과 R3 이 둘 다 있다.
        assert!(
            past_r1.contains(&"accepted") && past_r1.contains(&"R3"),
            "{past_r1:?}"
        );
    }

    /// 생성 때 config 의 redirect_uri 도 같은 R2 · R3 · R4 를 지난다 — 그 값이 `create_authorization_request()` 가 싣는다.
    /// 대조 — config 에 redirect_uri 가 없으면 issuer 가 그 자리다: IPv6 호스트의 서버(괄호 친 호스트)도 만들어진다.
    #[tokio::test]
    async fn construction_applies_r4_to_the_config_redirect_uri() {
        for (input, want) in [
            ("https://app/c[b", REDIRECT_R3),
            ("myapp:", REDIRECT_R3),
            ("myapp://", REDIRECT_R3),
        ] {
            let config = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
                .unwrap()
                .with_redirect_uri(input);
            match crate::client::KeycloakClient::new(config) {
                Err(KeycloakError::Config(m)) => assert_eq!(m, want, "{input:?}"),
                Err(e) => panic!("{input:?}: expected Config, got {e:?}"),
                Ok(_) => panic!("{input:?}: an unusable config redirect_uri was accepted"),
            }
        }
        let config = KeycloakConfig::new("http://[::1]:8080", "it-realm", "it-client").unwrap();
        let client = crate::client::KeycloakClient::new(config).expect("an IPv6 server constructs");
        let req = client.auth().create_authorization_request();
        let url = url::Url::parse(&req.url).expect("authorization URL");
        let sent: Vec<String> = url
            .query_pairs()
            .filter(|(k, _)| k == "redirect_uri")
            .map(|(_, v)| v.into_owned())
            .collect();
        assert_eq!(sent, ["http://[::1]:8080/realms/it-realm"], "{}", req.url);
    }

    /// realm `my realm` 은 생성된다 — redirect_uri 를 설정하지 않으면 그 자리는 issuer 이고, issuer 는 Keycloak 의 형태
    /// (`my%20realm`)다. 고치기 전에는 날것 issuer(`…/realms/my realm`)가 R3 에 걸려, 설정한 적 없는 redirect_uri 의
    /// 문구(`invalid redirect_uri: not a valid URI (RFC 3986 §2)`)로 `KeycloakClient::new` 가 실패했다.
    #[tokio::test]
    async fn realm_issuer_segment_client_constructs_for_a_realm_with_a_space() {
        let config = KeycloakConfig::new("http://kc:8080", "my realm", "it-client").unwrap();
        let client = match crate::client::KeycloakClient::new(config) {
            Ok(c) => c,
            Err(e) => panic!("realm \"my realm\" must construct, got {e:?}"),
        };
        let req = client.auth().create_authorization_request();
        assert!(
            req.url
                .starts_with("http://kc:8080/realms/my%20realm/protocol/openid-connect/auth?"),
            "{}",
            req.url
        );
        let url = url::Url::parse(&req.url).expect("authorization URL");
        let sent: Vec<String> = url
            .query_pairs()
            .filter(|(k, _)| k == "redirect_uri")
            .map(|(_, v)| v.into_owned())
            .collect();
        assert_eq!(sent, ["http://kc:8080/realms/my%20realm"], "{}", req.url);
    }

    /// redirect_uri 를 설정하지 않았는데 기본값(issuer)이 R2 · R3 에 걸리면 — 남는 원인은 server_url 뿐이다 — 오류는 그
    /// 필드를 가리킨다(`issuer url: …`). 설정한 redirect_uri 의 거부 문구는 그대로다. 공백은 server_url 판정(config.rs)이 먼저
    /// 거부하므로 그 판정을 지나는 R3 문자(`<`)로 잰다.
    #[tokio::test]
    async fn realm_issuer_segment_default_redirect_error_names_the_issuer() {
        let config = KeycloakConfig::new("http://kc:8080/a<b", "it-realm", "it-client").unwrap();
        match crate::client::KeycloakClient::new(config) {
            Err(KeycloakError::Config(m)) => {
                assert_eq!(m, "issuer url: not a valid URI (RFC 3986 §2)")
            }
            Err(e) => panic!("expected Config, got {e:?}"),
            Ok(_) => panic!("a server_url the issuer cannot carry was accepted"),
        }
        let config = KeycloakConfig::new("http://kc:8080/a<b", "it-realm", "it-client")
            .unwrap()
            .with_redirect_uri("https://app/c b");
        match crate::client::KeycloakClient::new(config) {
            Err(KeycloakError::Config(m)) => assert_eq!(m, REDIRECT_R3),
            Err(e) => panic!("expected Config, got {e:?}"),
            Ok(_) => panic!("an unusable config redirect_uri was accepted"),
        }
    }

    /// 생성 때 config 의 redirect_uri 도 같은 R2 · R3 를 지난다 — 그 값이 `create_authorization_request()` 가 싣는다.
    #[tokio::test]
    async fn construction_refuses_a_config_redirect_uri_with_a_fragment_or_invalid_chars() {
        let config = |uri: &str| {
            KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
                .unwrap()
                .with_redirect_uri(uri)
        };
        let cases = [
            ("https://app/cb#".to_string(), REDIRECT_R2),
            ("https://app/cb#f".to_string(), REDIRECT_R2),
            ("https://app/c b#f".to_string(), REDIRECT_R2),
            ("https://app/c b".to_string(), REDIRECT_R3),
            ("https://app/cb\n".to_string(), REDIRECT_R3),
            (with_char(0x3000), REDIRECT_R3),
        ];
        for (input, want) in cases {
            match crate::client::KeycloakClient::new(config(&input)) {
                Err(KeycloakError::Config(m)) => assert_eq!(m, want, "{input:?}"),
                Err(e) => panic!("{input:?}: expected Config, got {e:?}"),
                Ok(_) => panic!("{input:?}: an unusable config redirect_uri was accepted"),
            }
        }
        // 대조 — fragment 가 없으면 만들어지고, 인자 없는 인가요청이 그 값을 그대로 싣는다.
        let client =
            crate::client::KeycloakClient::new(config("HTTP://LOCALHOST/cb")).expect("constructs");
        let req = client.auth().create_authorization_request();
        let url = url::Url::parse(&req.url).expect("authorization URL");
        let sent: Vec<String> = url
            .query_pairs()
            .filter(|(k, _)| k == "redirect_uri")
            .map(|(_, v)| v.into_owned())
            .collect();
        assert_eq!(sent, vec!["HTTP://LOCALHOST/cb".to_string()], "{}", req.url);
    }

    /// 생성 때 server_url 이 절대 http(s) URL 이 아니면 `Config`(`server_url must be an absolute http(s) URL: …`)다 —
    /// `KeycloakConfig::new` 뒤에 pub 필드로 바꾼 값도 생성자가 다시 판정한다(config.rs). 스킴 없는 값 · 범위 밖 포트.
    #[tokio::test]
    async fn construction_refuses_a_server_url_that_does_not_parse() {
        for server_url in ["kc.example.com", "http://kc:99999"] {
            let mut config =
                KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
            config.server_url = server_url.to_string();
            match crate::client::KeycloakClient::new(config) {
                Err(KeycloakError::Config(m)) => assert!(
                    m.starts_with("server_url must be an absolute http(s) URL: "),
                    "{server_url:?}: {m}"
                ),
                Err(e) => panic!("{server_url:?}: expected Config, got {e:?}"),
                Ok(_) => panic!("{server_url:?}: an unparsable server_url was accepted"),
            }
        }
    }

    /// 저수준 `AuthClient::new` 는 `endpoints` 를 `config` 와 따로 받는다 — config 의 server_url 이 판정을 지나도 다른 server_url
    /// 로 만든 endpoints 의 issuer 가 URL 로 풀리지 않으면 `Config`(`issuer url: …`)다(범위 밖 포트 · 공백 호스트).
    #[tokio::test]
    async fn construction_refuses_mismatched_endpoints_whose_issuer_does_not_parse() {
        for bad in ["http://kc:99999", "http://kc example.com"] {
            let config = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
            let mut other = config.clone();
            other.server_url = bad.to_string();
            let endpoints = OidcEndpoints::new(&config);
            let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 30);
            let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
            match AuthClient::new(
                config,
                OidcEndpoints::new(&other),
                reqwest::Client::new(),
                validator,
            ) {
                // IssuerUrl::new 의 map_err 다 — 기본 redirect(issuer)의 R3 갈래가 내는 같은 접두의 문구가 아니다.
                Err(KeycloakError::Config(m)) => {
                    assert!(m.starts_with("issuer url: "), "{bad:?}: {m}");
                    assert_ne!(m, "issuer url: not a valid URI (RFC 3986 §2)", "{bad:?}");
                }
                Err(e) => panic!("{bad:?}: expected Config, got {e:?}"),
                Ok(_) => panic!("{bad:?}: an issuer that does not parse was accepted"),
            }
        }
    }

    /// 생성 때 config 의 redirect_uri 가 절대 URL 로 풀리지 않으면 `Config`(`redirect uri: …`)다 — `with_redirect_uri` 는
    /// 아무 문자열이나 받는다. 파싱이 R2 · R3 보다 먼저다(`cb#f` 도 이 문구 — 호출당 판의 R1 과 같은 순서).
    #[tokio::test]
    async fn construction_refuses_a_config_redirect_uri_that_does_not_parse() {
        for input in ["", "cb", "/cb", "not a url", "cb#f"] {
            let config = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
                .unwrap()
                .with_redirect_uri(input);
            match crate::client::KeycloakClient::new(config) {
                Err(KeycloakError::Config(m)) => {
                    assert!(m.starts_with("redirect uri: "), "{input:?}: {m}")
                }
                Err(e) => panic!("{input:?}: expected Config, got {e:?}"),
                Ok(_) => panic!("{input:?}: an unparsable config redirect_uri was accepted"),
            }
        }
    }

    /// 교환은 바뀌지 않는다 — R2 · R3 은 인가요청 쪽에만 걸었다(공유 `redirect_url` 에 넣지 않았다). 교환은 호출자의
    /// 문자열을 그대로 보낸다 — R3 이 원본을 보는 까닭이기도 하다(oauth2 5.0.0 은 정규화하지 않는다).
    #[tokio::test]
    async fn exchange_with_redirect_is_unchanged_and_sends_the_value_verbatim() {
        for input in ["https://app/cb#f", "https://app/c b"] {
            let (auth, server) = public_client_token_fixture().await;
            auth.exchange_code_with_redirect("code", "verifier", input, None)
                .await
                .unwrap_or_else(|e| panic!("{input:?}: the exchange does not judge it: {e:?}"));
            let reqs = server
                .received_requests()
                .await
                .expect("received_requests available");
            let token = reqs
                .iter()
                .find(|r| r.url.path().ends_with("/token"))
                .expect("token endpoint must have been called");
            let sent: Vec<String> = url::form_urlencoded::parse(&token.body)
                .filter(|(k, _)| k == "redirect_uri")
                .map(|(_, v)| v.into_owned())
                .collect();
            assert_eq!(sent, vec![input.to_string()], "{input:?}");
        }
    }

    #[tokio::test]
    async fn create_authorization_request_returns_nonce() {
        let config = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
        let endpoints = OidcEndpoints::new(&config);
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        let auth = AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap();
        let req = auth.create_authorization_request();
        assert!(
            !req.nonce.is_empty(),
            "nonce must be returned to the caller"
        );
        assert!(
            req.url.contains("nonce="),
            "nonce must be on the authorization URL"
        );
    }

    // ── 인가요청의 scope — openid 는 한 번 (등록부 rust-authz-scope-openid-duplicated) ──
    //
    // openidconnect 의 `authorize_url(AuthenticationFlow…)` 는 `openid` 를 늘 맨 앞에 더한다. 설정의 scope(기본
    // `["openid"]`)를 그대로 더하면 URL 이 `scope=openid+openid` 였다. 인가요청에서만 설정의 정확한 `openid` 를
    // 빼고, client_credentials 는 설정 그대로 보낸다.
    fn scoped_auth(server_uri: &str, scopes: Option<&[&str]>) -> AuthClient {
        let mut config = KeycloakConfig::new(server_uri, "it-realm", "it-client").unwrap();
        if let Some(scopes) = scopes {
            config.scopes = scopes.iter().map(|s| s.to_string()).collect();
        }
        let endpoints = OidcEndpoints::new(&config);
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap()
    }

    fn scope_values(pairs: url::form_urlencoded::Parse<'_>) -> Vec<String> {
        pairs
            .filter(|(k, _)| k == "scope")
            .map(|(_, v)| v.into_owned())
            .collect()
    }

    /// 기본(설정을 건드리지 않음) · 빈 목록 · `openid` 가 든 목록은 `openid` 한 번, `openid` 가 없는 목록은 그 앞에
    /// `openid` — 두 인가요청 메서드 모두. 값은 공백으로 나눠 본다(`"openid profile"` 한 원소도 openid 한 번) — 아홉 언어가
    /// 같은 문자열을 낸다(등록부 nonce-exchange-needs-openid-scope).
    #[tokio::test]
    async fn auth_url_openid_scope_is_sent_first_exactly_once() {
        let cases: [(Option<&[&str]>, &str); 8] = [
            (None, "openid"),
            (Some(&[]), "openid"),
            (Some(&["openid", "profile"]), "openid profile"),
            (Some(&["profile"]), "openid profile"),
            (
                Some(&["profile", "openid", "email"]),
                "openid profile email",
            ),
            (Some(&["openid profile"]), "openid profile"),
            (Some(&["OPENID"]), "openid OPENID"),
            (Some(&["", "profile  email"]), "openid profile email"),
        ];
        let mut wrong = Vec::new();
        for (scopes, want) in cases {
            let auth = scoped_auth("http://kc:8080", scopes);
            let per_call = auth
                .create_authorization_request_with_redirect("https://app/cb")
                .expect("valid redirect uri");
            for url in [auth.create_authorization_request().url, per_call.url] {
                let parsed = url::Url::parse(&url).expect("authorization URL");
                let sent = scope_values(parsed.query_pairs());
                if sent != vec![want.to_string()] {
                    wrong.push(format!("{scopes:?} → {sent:?}, want {want:?}"));
                }
            }
        }
        assert!(wrong.is_empty(), "scope parameter: {wrong:#?}");
    }

    /// 대조 — client_credentials 는 설정의 scope 를 그대로 보낸다(빈 목록은 `openid` 폴백, 오늘과 같다).
    #[tokio::test]
    async fn client_credentials_sends_the_configured_scopes_unchanged() {
        let cases: [(Option<&[&str]>, &str); 4] = [
            (None, "openid"),
            (Some(&[]), "openid"),
            (Some(&["openid", "profile"]), "openid profile"),
            (Some(&["profile"]), "profile"),
        ];
        for (scopes, want) in cases {
            let server = MockServer::start().await;
            Mock::given(method("POST"))
                .and(path("/realms/it-realm/protocol/openid-connect/token"))
                .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                    "access_token": "AT", "token_type": "Bearer", "expires_in": 300
                })))
                .mount(&server)
                .await;
            let auth = scoped_auth(&server.uri(), scopes);
            auth.client_credentials_token()
                .await
                .expect("client_credentials");
            let reqs = server
                .received_requests()
                .await
                .expect("received_requests available");
            assert_eq!(reqs.len(), 1, "{scopes:?}");
            assert_eq!(
                scope_values(url::form_urlencoded::parse(&reqs[0].body)),
                vec![want.to_string()],
                "{scopes:?}"
            );
        }
    }

    /// 받은 문자열이 없을 때의 철자 — oauth2 가 `token_type` 없는 본문을 거부해 그랜트로는 닿지 않는 갈래다.
    #[test]
    fn token_type_of_falls_back_to_the_enum_spelling() {
        let served = "DPoP".to_string();
        assert_eq!(token_type_of(Some(&served), &CoreTokenType::Bearer), "DPoP");
        assert_eq!(token_type_of(None, &CoreTokenType::Bearer), "Bearer");
        assert_eq!(
            token_type_of(None, &CoreTokenType::Extension("dpop".into())),
            "dpop"
        );
    }

    /// `TokenSet::token_type` 은 서버가 보낸 문자열 그대로다(자매 여덟과 같다) — 예전에는 oauth2 의 열거형을 `{:?}` 로 찍어
    /// DPoP 토큰이 `Extension("dpop")` 이었다(oauth2 가 소문자로 접어 원래 철자도 잃었다 · 등록부 audit-1218-hidden-behaviour).
    #[tokio::test]
    async fn token_type_is_the_served_value() {
        for served in ["Bearer", "bearer", "DPoP", "N_A"] {
            let server = MockServer::start().await;
            Mock::given(method("POST"))
                .and(path("/realms/it-realm/protocol/openid-connect/token"))
                .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                    "access_token": "AT", "token_type": served, "expires_in": 300
                })))
                .mount(&server)
                .await;
            let auth = scoped_auth(&server.uri(), None);
            let cc = auth
                .client_credentials_token()
                .await
                .expect("client_credentials");
            assert_eq!(cc.token_type, served, "client_credentials");
            let rt = auth.refresh("RT").await.expect("refresh");
            assert_eq!(rt.token_type, served, "refresh");
        }
    }

    #[tokio::test]
    async fn verify_nonce_accepts_match_rejects_mismatch_and_missing() {
        let (auth, priv_pem, issuer) = nonce_fixture().await;
        let id_token = sign_id_token(&priv_pem, &issuer, "it-client", "server-nonce");

        // Matching nonce → accepted.
        assert!(
            auth.verify_nonce(Some(&id_token), "server-nonce")
                .await
                .is_ok()
        );
        // Mismatched nonce → rejected.
        assert!(matches!(
            auth.verify_nonce(Some(&id_token), "attacker-nonce").await,
            Err(KeycloakError::Auth { .. })
        ));
        // Missing id_token while a nonce is expected → rejected (fail-closed).
        assert!(matches!(
            auth.verify_nonce(None, "server-nonce").await,
            Err(KeycloakError::Auth { .. })
        ));
    }

    #[tokio::test]
    async fn verify_nonce_rejects_untrusted_id_token() {
        let (auth, _priv_pem, issuer) = nonce_fixture().await;
        // Signed by a key that is NOT in the served JWKS → signature verification fails.
        let (other_pem, _) = make_rsa();
        let forged = sign_id_token(&other_pem, &issuer, "it-client", "server-nonce");
        assert!(matches!(
            auth.verify_nonce(Some(&forged), "server-nonce").await,
            Err(KeycloakError::Auth { .. })
        ));
    }

    // `verify_nonce` 단위 테스트는 `code_exchange` 안의 호출을 지우면 그대로 통과한다.
    // 토큰 응답의 id_token(있으면 서명)까지 거친 `exchange_code`가 nonce를 강제하는지 고정한다.
    /// 토큰 응답에 실을 id_token 의 모양.
    enum IdTok<'a> {
        Absent,
        Nonce(&'a str),
        /// 서명은 유효하지만 `nonce` 클레임이 **없다** — 「있고 다를 때만 거부」로 약해지면 통과한다.
        NoNonceClaim,
    }

    /// 거부가 **nonce 판정 때문**인지까지 본다 — 다른 `Auth` 실패가 초록을 대신 채우지 못하게.
    fn assert_auth_err(r: Result<TokenSet>, needle: &str) {
        match r {
            Err(KeycloakError::Auth { message, .. }) => {
                assert!(message.contains(needle), "{message}")
            }
            other => panic!("expected Auth error containing {needle:?}, got {other:?}"),
        }
    }

    async fn exchange_fixture(id_token: IdTok<'_>) -> AuthClient {
        exchange_fixture_with(ExchangeSpec::default(), |t| match id_token {
            IdTok::Absent => None,
            IdTok::Nonce(nonce) => Some(t.id_token(json!("it-client"), Some(nonce))),
            IdTok::NoNonceClaim => Some(t.id_token(json!("it-client"), None)),
        })
        .await
        .auth
    }

    /// 교환 픽스처의 손잡이 — 기본값은 재정의 없음 · JWKS 200.
    struct ExchangeSpec {
        expected_audience: Option<&'static str>,
        /// 토큰 응답 access_token(서명된 JWT)의 `aud`.
        access_aud: serde_json::Value,
        jwks_status: u16,
        /// `Some` 이면 검증기만 이 client id 의 config 로 만든다(AuthClient 는 `it-client`).
        validator_client_id: Option<&'static str>,
    }

    impl Default for ExchangeSpec {
        fn default() -> Self {
            Self {
                expected_audience: None,
                access_aud: json!(["it-client", "account"]),
                jwks_status: 200,
                validator_client_id: None,
            }
        }
    }

    /// id_token·access_token 을 서명하는 손 — 픽스처의 키와 issuer 를 안다.
    struct Signer {
        priv_pem: String,
        issuer: String,
    }

    impl Signer {
        fn claims(&self, aud: serde_json::Value, nonce: Option<&str>) -> serde_json::Value {
            let now = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_secs();
            let mut c = json!({"sub":"u","iss":self.issuer,"aud":aud,"exp":now+300,"iat":now});
            if let Some(n) = nonce {
                c["nonce"] = json!(n);
            }
            c
        }

        fn sign(&self, claims: &serde_json::Value, kid: &str) -> String {
            let mut h = Header::new(Algorithm::RS256);
            h.kid = Some(kid.into());
            let ek = EncodingKey::from_rsa_pem(self.priv_pem.as_bytes()).unwrap();
            encode(&h, claims, &ek).unwrap()
        }

        /// access 토큰의 클레임 — typ 는 Keycloak 이 쓰는 `Bearer` 다(`validate()` 는 Bearer · DPoP 만 받는다). `claims` 는
        /// id_token 도 만들므로 typ 를 싣지 않는다.
        fn access_claims(&self, aud: serde_json::Value) -> serde_json::Value {
            let mut c = self.claims(aud, None);
            c["typ"] = json!("Bearer");
            c
        }

        /// Keycloak 이 내는 모양의 id_token — typ `ID`(id_token 검사가 그 밖을 거부한다). `claims` 는 typ 를 싣지 않는다
        /// (access 토큰도 그것으로 만든다).
        fn id_token(&self, aud: serde_json::Value, nonce: Option<&str>) -> String {
            let mut c = self.claims(aud, nonce);
            c["typ"] = json!("ID");
            self.sign(&c, "test-kid")
        }
    }

    struct Exchange {
        auth: AuthClient,
        server: &'static MockServer,
        signer: Signer,
    }

    impl Exchange {
        /// 이 픽스처의 IdP 가 받은 JWKS 요청 수 — 키 저장소가 몇 개였는지의 관측값이다.
        async fn jwks_fetches(&self) -> usize {
            self.server
                .received_requests()
                .await
                .expect("request recording is on")
                .iter()
                .filter(|r| r.url.path().ends_with("/certs"))
                .count()
        }
    }

    /// `id_token` 은 토큰 응답에 실을 id_token 을 만든다(`None` = 싣지 않는다). access_token 은 같은
    /// 키로 서명한 JWT 라서 교환 뒤 `validate()` 로 이어 부를 수 있다 — 두 경로가 **한** JWKS 저장소를
    /// 쓰는지 재려면 둘 다 그 저장소에 닿아야 한다.
    async fn exchange_fixture_with(
        spec: ExchangeSpec,
        id_token: impl FnOnce(&Signer) -> Option<String>,
    ) -> Exchange {
        let (priv_pem, jwk) = make_rsa();
        let server: &'static MockServer = Box::leak(Box::new(MockServer::start().await));
        let jwks_body = if spec.jwks_status == 200 {
            json!({"keys": [jwk]})
        } else {
            json!({"error": "unavailable"})
        };
        Mock::given(method("GET"))
            .and(path("/realms/it-realm/protocol/openid-connect/certs"))
            .respond_with(ResponseTemplate::new(spec.jwks_status).set_body_json(jwks_body))
            .mount(server)
            .await;
        let mut config = KeycloakConfig::new(server.uri(), "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        if let Some(aud) = spec.expected_audience {
            config = config.with_expected_audience(aud);
        }
        let endpoints = OidcEndpoints::new(&config);
        let signer = Signer {
            priv_pem,
            issuer: endpoints.issuer(),
        };
        let mut body = json!({
            "access_token": signer.sign(&signer.access_claims(spec.access_aud), "test-kid"),
            "token_type": "Bearer",
            "expires_in": 300,
        });
        if let Some(t) = id_token(&signer) {
            body["id_token"] = json!(t);
        }
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(body))
            .mount(server)
            .await;
        // `KeycloakClient::new` 와 같은 배선 — 저장소 **하나**를 검증기 하나가 소유한다.
        let jwks = JwksStore::new(
            endpoints.jwks(),
            reqwest::Client::new(),
            config.jwks_min_refetch_secs,
        );
        // 저수준 주입은 검증기와 AuthClient 에 **다른** config 를 줄 수 있다 — 그 갈래를 재는 손잡이.
        let validator_config = match spec.validator_client_id {
            Some(id) => KeycloakConfig {
                client_id: id.to_string(),
                ..config.clone()
            },
            None => config.clone(),
        };
        let validator = JwtValidator::new(&validator_config, &endpoints, jwks).unwrap();
        let auth = AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap();
        Exchange {
            auth,
            server,
            signer,
        }
    }

    /// 리소스 서버 재정의 — access 토큰의 aud 는 API 이름이고, id_token 의 aud 는 여전히 client id 다.
    fn override_spec() -> ExchangeSpec {
        ExchangeSpec {
            expected_audience: Some("api://orders"),
            access_aud: json!(["api://orders", "account"]),
            ..ExchangeSpec::default()
        }
    }

    // ── id_token audience 는 client id 로 본다 (OIDC Core §2 · §3.1.3.7) ─────────────────────
    //
    // 예전에는 id_token 을 access 검증기 그대로 검증해, `expected_audience` 를 재정의하면 client id 를
    // 담은 **진짜** id_token 이 거부됐다(nonce 교환이 막혔다). 재정의는 access 토큰의 리소스 서버
    // 제한이다(RFC 9700 §2.3 · §4.10.2) — id_token 의 aud 는 client id 를 담아야 한다.

    /// (A1) 재정의 아래에서도 aud 에 client id 가 있으면 교환이 통과한다 — 단일 값과 배열 둘 다. azp 는 Keycloak 의
    /// id_token 처럼 client id 다 — aud 가 여럿이면 OIDC Core §3.1.3.7 ④ 가 그것을 요구한다.
    #[tokio::test]
    async fn exchange_code_accepts_client_id_audience_under_expected_audience_override() {
        for aud in [json!("it-client"), json!(["it-client", "api://orders"])] {
            let fx = exchange_fixture_with(override_spec(), |t| {
                let mut c = t.claims(aud.clone(), Some("expected-nonce"));
                c["azp"] = json!("it-client");
                c["typ"] = json!("ID");
                Some(t.sign(&c, "test-kid"))
            })
            .await;
            let ts = fx
                .auth
                .exchange_code("c", "v", Some("expected-nonce"))
                .await
                .unwrap_or_else(|e| panic!("aud={aud} carries the client id, got {e:?}"));
            assert!(ts.id_token.is_some());
        }
    }

    /// (A2) aud 에 client id 가 없는 id_token 은 거부한다 — aud 가 재정의 값과 **같아도**.
    #[tokio::test]
    async fn exchange_code_rejects_id_token_audienced_only_at_the_override() {
        for aud in [json!("api://orders"), json!(["api://orders", "account"])] {
            let fx = exchange_fixture_with(override_spec(), |t| {
                Some(t.id_token(aud.clone(), Some("expected-nonce")))
            })
            .await;
            assert_auth_err(
                fx.auth
                    .exchange_code("c", "v", Some("expected-nonce"))
                    .await,
                "invalid id_token: token validation error: token verification failed: audience mismatch",
            );
        }
        // 재정의가 없어도 같다 — client id 밖의 aud 는 거부.
        let fx = exchange_fixture_with(ExchangeSpec::default(), |t| {
            Some(t.id_token(json!(["other-client"]), Some("expected-nonce")))
        })
        .await;
        assert_auth_err(
            fx.auth
                .exchange_code("c", "v", Some("expected-nonce"))
                .await,
            "audience mismatch",
        );
    }

    /// (A3) 교환이 client id 로 id_token 을 본 뒤에도 `validate()` 는 재정의를 쓴다.
    #[tokio::test]
    async fn validate_keeps_the_expected_audience_override_after_an_exchange() {
        let fx = exchange_fixture_with(override_spec(), |t| {
            Some(t.id_token(json!("it-client"), Some("expected-nonce")))
        })
        .await;
        let ts = fx
            .auth
            .exchange_code("c", "v", Some("expected-nonce"))
            .await
            .expect("the id_token carries the client id");
        let vt = fx
            .auth
            .validate(&ts.access_token)
            .await
            .expect("the access token carries the override");
        assert!(vt.audience.contains(&"api://orders".to_string()));
        // client id 만 담은 토큰(여기선 id_token)은 access 검증에서 거부 — 재정의는 대체다.
        match fx.auth.validate(ts.id_token.as_deref().unwrap()).await {
            Err(KeycloakError::TokenValidation(m)) => {
                assert_eq!(m, "token verification failed: audience mismatch")
            }
            other => panic!("validate() must look for the override, got {other:?}"),
        }
    }

    /// 저수준 주입(`AuthClient::new` 에 검증기를 따로 만든 config)에서 id_token 의 aud 는 **코드를
    /// 교환한 클라이언트**(AuthClient config 의 client id — 토큰 엔드포인트에서 인증한 신원)를 따른다.
    /// OIDC Core §3.1.3.7 의 「its client_id」다. 검증기 config 의 client id 는 access 경로만 쓴다.
    #[tokio::test]
    async fn id_token_audience_follows_the_client_that_exchanged_the_code() {
        let spec = || ExchangeSpec {
            validator_client_id: Some("validator-only-client"),
            ..ExchangeSpec::default()
        };
        let fx = exchange_fixture_with(spec(), |t| {
            Some(t.id_token(json!("it-client"), Some("expected-nonce")))
        })
        .await;
        fx.auth
            .exchange_code("c", "v", Some("expected-nonce"))
            .await
            .expect("aud carries the client that exchanged the code");
        let fx = exchange_fixture_with(spec(), |t| {
            Some(t.id_token(json!("validator-only-client"), Some("expected-nonce")))
        })
        .await;
        assert_auth_err(
            fx.auth
                .exchange_code("c", "v", Some("expected-nonce"))
                .await,
            "audience mismatch",
        );
    }

    /// (A4) 재정의 아래의 교환도 iss · alg 핀 · exp/스큐 · nonce 대조를 그대로 건다.
    #[tokio::test]
    async fn exchange_code_under_override_keeps_issuer_alg_expiry_and_nonce_checks() {
        // ⚠️ 만료는 서명하는 순간의 `iat` 에서 잰다 — 테스트 머리의 시각을 쓰면 픽스처마다 도는
        // RSA 키 생성(디버그 빌드에서 수 초)이 그 사이에 쌓여 「스큐 안쪽」이 밖으로 밀려난다(실측).
        fn expired_by(t: &Signer, secs: u64) -> String {
            let mut c = t.claims(json!("it-client"), Some("expected-nonce"));
            c["exp"] = json!(c["iat"].as_u64().unwrap() - secs);
            c["typ"] = json!("ID");
            t.sign(&c, "test-kid")
        }
        type Build = Box<dyn FnOnce(&Signer) -> Option<String>>;
        let cases: Vec<(&str, Build)> = vec![
            (
                "unexpected nonce",
                Box::new(|t: &Signer| Some(t.id_token(json!("it-client"), Some("attacker-nonce")))),
            ),
            (
                "issuer mismatch",
                Box::new(|t: &Signer| {
                    let mut c = t.claims(json!("it-client"), Some("expected-nonce"));
                    c["iss"] = json!(format!("{}-evil", t.issuer));
                    Some(t.sign(&c, "test-kid"))
                }),
            ),
            (
                "expired",
                Box::new(|t: &Signer| Some(expired_by(t, 45))), // 스큐 30 밖
            ),
            (
                "algorithm not allowed",
                Box::new(|t: &Signer| {
                    let mut h = Header::new(Algorithm::HS256);
                    h.kid = Some("test-kid".into());
                    let c = t.claims(json!("it-client"), Some("expected-nonce"));
                    Some(encode(&h, &c, &EncodingKey::from_secret(b"guessed")).unwrap())
                }),
            ),
        ];
        for (needle, build) in cases {
            let fx = exchange_fixture_with(override_spec(), build).await;
            assert_auth_err(
                fx.auth
                    .exchange_code("c", "v", Some("expected-nonce"))
                    .await,
                needle,
            );
        }
        // 스큐는 넓어지지도 좁아지지도 않았다 — 30초 안쪽 만료는 통과한다.
        let fx = exchange_fixture_with(override_spec(), |t| Some(expired_by(t, 10))).await;
        fx.auth
            .exchange_code("c", "v", Some("expected-nonce"))
            .await
            .expect("an expiry inside the 30s skew is tolerated");
    }

    // ── (A5) 두 경로는 JWKS 저장소 **하나**를 쓴다 ──────────────────────────────────────────
    //
    // 저장소가 둘로 갈리면(id_token 용 검증기를 따로 만들면) 캐시 · 30초 재조회 제한 · 콜드 실패
    // 백오프가 모두 둘이 되어 IdP 요청이 늘어난다. 셋 다 IdP 가 받은 `/certs` 요청 수로 잰다.

    /// 캐시: 교환이 채운 키로 `validate()` 가 검증한다 — JWKS 조회는 한 번.
    #[tokio::test]
    async fn exchange_and_validate_share_one_jwks_cache() {
        let fx = exchange_fixture_with(override_spec(), |t| {
            Some(t.id_token(json!("it-client"), Some("expected-nonce")))
        })
        .await;
        let ts = fx
            .auth
            .exchange_code("c", "v", Some("expected-nonce"))
            .await
            .unwrap();
        assert_eq!(fx.jwks_fetches().await, 1, "the exchange loads the key set");
        fx.auth.validate(&ts.access_token).await.unwrap();
        fx.auth.validate(&ts.access_token).await.unwrap();
        assert_eq!(
            fx.jwks_fetches().await,
            1,
            "validate() after an exchange must reuse the exchange's key set"
        );

        // 대조군 — 저장소를 하나 더 만들면 이 계수가 **보인다**(계수가 눈멀지 않았음을 증명).
        let config = KeycloakConfig::new(fx.server.uri(), "it-realm", "it-client")
            .unwrap()
            .with_expected_audience("api://orders");
        let endpoints = OidcEndpoints::new(&config);
        let second = JwtValidator::new(
            &config,
            &endpoints,
            JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 30),
        )
        .unwrap();
        second.validate(&ts.access_token).await.unwrap();
        assert_eq!(fx.jwks_fetches().await, 2, "a second store fetches again");
    }

    /// 30초 재조회 제한: 교환의 미해결 kid 가 게이트를 찍으면, 이어진 `validate()` 의 미해결 kid 는
    /// IdP 에 닿지 않는다.
    #[tokio::test]
    async fn exchange_and_validate_share_the_refetch_rate_limit() {
        let fx = exchange_fixture_with(override_spec(), |t| {
            let c = t.claims(json!("it-client"), Some("expected-nonce"));
            Some(t.sign(&c, "rotated-kid"))
        })
        .await;
        // 캐시를 채운다(콜드 로드는 재조회 예산을 쓰지 않는다).
        let warm = fx
            .signer
            .sign(&fx.signer.access_claims(json!("api://orders")), "test-kid");
        fx.auth.validate(&warm).await.unwrap();
        assert_eq!(fx.jwks_fetches().await, 1);
        // 교환: id_token 의 kid 가 캐시에 없다 → 강제 재조회 한 번(게이트를 찍는다).
        assert_auth_err(
            fx.auth
                .exchange_code("c", "v", Some("expected-nonce"))
                .await,
            "unknown kid",
        );
        assert_eq!(fx.jwks_fetches().await, 2);
        // 같은 창 안의 `validate()` 미해결 kid — 같은 게이트라 IdP 에 가지 않는다.
        let forged = fx
            .signer
            .sign(&fx.signer.access_claims(json!("api://orders")), "other-kid");
        match fx.auth.validate(&forged).await {
            Err(KeycloakError::TokenValidation(m)) => {
                assert_eq!(m, "unknown kid (refetch rate-limited)")
            }
            other => panic!("expected the shared rate limit to refuse, got {other:?}"),
        }
        assert_eq!(
            fx.jwks_fetches().await,
            2,
            "one refetch per window across both paths"
        );
    }

    /// 콜드 실패 백오프: 교환의 JWKS 실패가 백오프를 열면, 바로 이어진 `validate()` 는 IdP 에 가지 않고
    /// 즉시 실패한다.
    ///
    /// ⚠️ **`start_paused` 를 떼지 말 것 — 실시간 시계에서는 이 단언이 러너 속도를 잰다.** 첫 실패의 창은
    /// 0.2초 × jitter[0.5, 1.0) 라 0.1초까지 좁고, 그 사이의 RSA 서명이 느린 러너에서 창을 넘기면
    /// `validate()` 가 IdP 로 다시 나가 `JWKS fetch failed: HTTP 503` 으로 깨진다. 게이트 시계가
    /// `tokio::time::Instant` 라 멈춘 시계에서는 그 사이 경과가 0 이다(`jwks.rs` 의 백오프 시험과 같은 틀).
    /// 자동 전진이 터뜨릴 타임아웃은 없다 — 픽스처의 `reqwest::Client::new()` 는 요청·연결·읽기 타임아웃이
    /// 없고, 남는 타이머(풀 유휴 정리)는 유휴 연결을 닫을 뿐이다.
    #[tokio::test(start_paused = true)]
    async fn exchange_and_validate_share_the_cold_fetch_backoff() {
        let fx = exchange_fixture_with(
            ExchangeSpec {
                jwks_status: 503,
                ..override_spec()
            },
            |t| Some(t.id_token(json!("it-client"), Some("expected-nonce"))),
        )
        .await;
        assert_auth_err(
            fx.auth
                .exchange_code("c", "v", Some("expected-nonce"))
                .await,
            "JWKS fetch failed: HTTP 503",
        );
        assert_eq!(fx.jwks_fetches().await, 1);
        let access = fx
            .signer
            .sign(&fx.signer.access_claims(json!("api://orders")), "test-kid");
        match fx.auth.validate(&access).await {
            Err(KeycloakError::Transport(m)) => assert!(m.contains("backing off"), "{m}"),
            other => panic!("expected the shared backoff to fail fast, got {other:?}"),
        }
        assert_eq!(
            fx.jwks_fetches().await,
            1,
            "the backoff opened by the exchange must hold for validate()"
        );
    }

    // ── typ · azp — 두 경로가 갈리는 두 검사(파사드 배선) ──────────────────────────────────────
    //
    // (A) `validate()` 는 Keycloak 의 access 아닌 토큰(typ ID · Refresh · Offline · Logout · Serialized-ID)을 거부한다.
    // (B) `validate_id_token` 의 — 그래서 nonce 교환의 — id_token 은 OIDC Core §3.1.3.7 ④⑤ 를 지킨다 — aud 가 여럿이면
    // azp 가 있어야 하고, 있는 azp 는 코드를 교환한 client id 다. 어느 검사도 다른 경로에 걸리지 않는다 — id_token 경로는
    // 대신 자기 typ 규칙(정확히 `"ID"`)을 건다. 검증기 칸(다섯 typ 전부 · 경계값)은 `jwt.rs` 다.

    /// (A) — id_token · 백채널 로그아웃 토큰 · refresh 토큰이 `validate()` 를 통과하지 못하고 access 토큰의 typ 는 지금처럼
    /// 통과한다. (B) 는 `validate()` 에 걸리지 않는다 — aud 가 여럿이고 azp 가 없거나 남이어도 통과한다.
    #[tokio::test]
    async fn validate_judges_typ_and_leaves_azp_alone() {
        let fx = exchange_fixture_with(ExchangeSpec::default(), |_| None).await;
        let access = |extra: serde_json::Value| {
            let mut c = fx.signer.access_claims(json!(["it-client", "account"]));
            c.as_object_mut()
                .unwrap()
                .extend(extra.as_object().unwrap().clone());
            fx.signer.sign(&c, "test-kid")
        };
        for typ in ["ID", "Logout", "Refresh"] {
            match fx.auth.validate(&access(json!({ "typ": typ }))).await {
                Err(KeycloakError::TokenValidation(m)) => {
                    assert_eq!(m, format!("not an access token (typ {typ})"))
                }
                other => {
                    panic!("typ {typ}: expected the not-an-access-token refusal, got {other:?}")
                }
            }
        }
        for extra in [
            json!({ "typ": "Bearer" }),
            json!({ "typ": "bearer" }),
            json!({ "typ": "DPoP" }),
            json!({ "typ": "dpop" }),
            json!({ "azp": "frontend" }),
        ] {
            fx.auth
                .validate(&access(extra.clone()))
                .await
                .unwrap_or_else(|e| panic!("{extra}: an access token must pass, got {e:?}"));
        }
    }

    /// access 경로의 허용 목록을 파사드에서 잰다 — `validate()` 는 payload typ 가 ASCII 대소문자를 무시하고 Bearer 나
    /// DPoP 일 때만 받는다(Keycloak 자신의 `TokenVerifier.TokenTypeCheck`). 첫 거부 칸이 이 규칙이 닫는 구멍이다 —
    /// Keycloak 의 JARM 인가 응답 JWT(response_mode=query.jwt): realm 이 서명하고 iss 가 realm · aud 가 client id(기대
    /// audience 의 기본값) · exp 가 있고 typ 가 없다. 상수 문구는 토큰의 typ 를 싣지 않는다.
    #[tokio::test]
    async fn validate_accepts_only_bearer_or_dpop() {
        let fx = exchange_fixture_with(ExchangeSpec::default(), |_| None).await; // 기대 aud = client id
        let token = |typ: Option<serde_json::Value>, extra: serde_json::Value| {
            let mut c = fx.signer.claims(json!("it-client"), None);
            let m = c.as_object_mut().unwrap();
            m.remove("typ");
            m.extend(extra.as_object().unwrap().clone());
            if let Some(t) = typ {
                m.insert("typ".into(), t);
            }
            fx.signer.sign(&c, "test-kid")
        };
        let canary = "x-canary-typ-6N1P";
        for (name, typ, extra) in [
            (
                "JARM response (no typ)",
                None,
                json!({"code": "c0de", "state": "st4te"}),
            ),
            ("no typ", None, json!({})),
            ("typ a number", Some(json!(1)), json!({})),
            ("typ null", Some(json!(null)), json!({})),
            ("typ an array", Some(json!(["Bearer"])), json!({})),
            ("typ at+jwt", Some(json!("at+jwt")), json!({})),
            ("typ an arbitrary value", Some(json!(canary)), json!({})),
        ] {
            match fx.auth.validate(&token(typ, extra)).await {
                Err(e @ KeycloakError::TokenValidation(_)) => {
                    assert_eq!(
                        e.to_string(),
                        "token validation error: not an access token (typ is not Bearer or DPoP)",
                        "{name}"
                    );
                    assert!(
                        !format!("{e} {e:?} {e:#?}").contains(canary),
                        "{name}: the refusal quotes the token's typ"
                    );
                }
                other => panic!("{name}: expected the not-Bearer-or-DPoP refusal, got {other:?}"),
            }
        }
        for typ in ["Bearer", "bearer", "DPoP", "dpop"] {
            fx.auth
                .validate(&token(Some(json!(typ)), json!({})))
                .await
                .unwrap_or_else(|e| panic!("typ {typ}: an access token must pass, got {e:?}"));
        }
        assert_eq!(
            fx.jwks_fetches().await,
            1,
            "a claims refusal must not refetch the JWKS"
        );
    }

    /// (A) 는 교환의 id_token 경로에 걸리지 않는다 — Keycloak 의 id_token 은 typ 가 `ID` 이고, 그것이 정확히 id_token 경로가
    /// 요구하는 값이다.
    #[tokio::test]
    async fn exchange_code_accepts_an_id_token_typed_id() {
        let fx = exchange_fixture_with(ExchangeSpec::default(), |t| {
            let mut c = t.claims(json!("it-client"), Some("expected-nonce"));
            c["typ"] = json!("ID");
            c["azp"] = json!("it-client");
            Some(t.sign(&c, "test-kid"))
        })
        .await;
        fx.auth
            .exchange_code("c", "v", Some("expected-nonce"))
            .await
            .expect("an id_token typed ID must pass the exchange");
    }

    /// (B) — 실패는 다른 id_token 실패와 같은 모양이다(`invalid id_token: …`, 이유가 azp 를 말한다). 기준은
    /// `expected_audience` 가 아니라 코드를 교환한 client id 다 — 그래서 재정의 아래에서 잰다. 두 진입점이 **한** 검사를
    /// 부른다 — 같은 클레임을 `validate_id_token` 에 직접 넣으면 교환 접두 없이 같은 이유의 `TokenValidation` 이다.
    #[tokio::test]
    async fn exchange_code_applies_oidc_azp_rules_to_the_id_token() {
        let mismatch = "authorized party (azp) mismatch";
        let missing = "missing azp claim for multiple audiences";
        let cases = [
            ("single aud, no azp", json!("it-client"), None, None),
            (
                "several auds, azp is the client",
                json!(["it-client", "other"]),
                Some("it-client"),
                None,
            ),
            (
                "single aud, foreign azp",
                json!("it-client"),
                Some("evil"),
                Some(mismatch),
            ),
            (
                "several auds, no azp",
                json!(["it-client", "evil"]),
                None,
                Some(missing),
            ),
            (
                "several auds, foreign azp",
                json!(["it-client", "evil"]),
                Some("evil"),
                Some(mismatch),
            ),
            (
                "azp is the override",
                json!(["it-client", "api://orders"]),
                Some("api://orders"),
                Some(mismatch),
            ),
        ];
        for (name, aud, azp, want) in cases {
            let id_claims = |t: &Signer| {
                let mut c = t.claims(aud.clone(), Some("expected-nonce"));
                c["typ"] = json!("ID"); // Keycloak 의 id_token — typ 규칙은 아래 자기 시험이 있다
                if let Some(a) = azp {
                    c["azp"] = json!(a);
                }
                c
            };
            let fx =
                exchange_fixture_with(override_spec(), |t| Some(t.sign(&id_claims(t), "test-kid")))
                    .await;
            match (
                want,
                fx.auth
                    .exchange_code("c", "v", Some("expected-nonce"))
                    .await,
            ) {
                (None, Ok(ts)) => assert!(ts.id_token.is_some(), "{name}"),
                (
                    Some(w),
                    Err(KeycloakError::Auth {
                        message,
                        oauth_error: None,
                    }),
                ) => assert_eq!(
                    message,
                    format!(
                        "authorization code exchange failed: invalid id_token: \
                         token validation error: {w}"
                    ),
                    "{name}"
                ),
                (want, got) => panic!("{name}: want {want:?}, got {got:?}"),
            }
            let direct = fx
                .auth
                .validate_id_token(&fx.signer.sign(&id_claims(&fx.signer), "test-kid"))
                .await;
            match (want, direct) {
                (None, Ok(vt)) => assert_eq!(vt.subject, "u", "{name}"),
                (Some(w), Err(KeycloakError::TokenValidation(m))) => assert_eq!(m, w, "{name}"),
                (want, got) => panic!("{name}: validate_id_token: want {want:?}, got {got:?}"),
            }
        }
    }

    // ── validate_id_token — id_token 검사를 공개한다(등록부 id-token-validator-not-public) ──────────────────────
    //
    // 교환의 id_token 검사는 nonce 를 준 교환으로만 닿았고(`JwtValidator::validate_id_token` 은 `pub(crate)`),
    // `validate()` 는 typ `ID` 를 거부한다 — id_token 을 쥔 소비자는 이 SDK 로 그것을 검증할 길이 없었다.
    // `AuthClient::validate_id_token` 이 그 검사다: 교환이 nonce 를 대조하기 전에 부르는 바로 그것이다. nonce 는 받지 않고,
    // typ 는 `"ID"` 만 받는다(검증기 칸은 `jwt.rs` 의 `validate_id_token_accepts_only_typ_id`).

    /// Keycloak 이 내는 id_token(typ `ID` · aud 와 azp 가 client id)은 그것을 담지 않은 재정의 아래에서도 통과하고 클레임을
    /// 돌려준다.
    #[tokio::test]
    async fn validate_id_token_accepts_a_keycloak_id_token() {
        let fx = exchange_fixture_with(override_spec(), |_| None).await;
        let mut c = fx.signer.claims(json!("it-client"), Some("n"));
        c["typ"] = json!("ID");
        c["azp"] = json!("it-client");
        c["sid"] = json!("s1");
        let vt = fx
            .auth
            .validate_id_token(&fx.signer.sign(&c, "test-kid"))
            .await
            .expect("a Keycloak id_token must pass validate_id_token");
        assert_eq!(vt.subject, "u");
        assert_eq!(vt.issuer, fx.signer.issuer);
        assert_eq!(vt.audience, vec!["it-client".to_string()]);
        assert!(vt.expires_at.is_some() && vt.issued_at.is_some());
        for (k, want) in [
            ("typ", "ID"),
            ("azp", "it-client"),
            ("nonce", "n"),
            ("sid", "s1"),
        ] {
            assert_eq!(vt.claims.get(k), Some(&json!(want)), "claim {k}");
        }
    }

    /// typ 가 정확히 `"ID"` 가 아닌 토큰은 나머지가 다 맞아도 상수 문구로 거부한다. 첫 칸이 이 규칙이 닫는 구멍이다 — 이
    /// 클라이언트가 받은 access 토큰(audience 매퍼가 aud 에 client id 를 싣고 azp 가 이 클라이언트다)은 다른 id_token 검사를
    /// 전부 지난다. 마지막 칸은 백채널 로그아웃 토큰이다(aud 가 client id · azp 없음 · exp 있음).
    #[tokio::test]
    async fn validate_id_token_refuses_a_token_not_typed_id() {
        let fx = exchange_fixture_with(override_spec(), |_| None).await;
        let logout_events = json!({"http://schemas.openid.net/event/backchannel-logout": {}});
        let cases = [
            (
                "access token, typ Bearer",
                json!({"typ": "Bearer", "azp": "it-client", "scope": "openid"}),
            ),
            ("no typ", json!({"azp": "it-client", "nonce": "n"})),
            (
                "typ bearer (lowercase)",
                json!({"typ": "bearer", "azp": "it-client"}),
            ),
            ("typ a number", json!({"typ": 1, "azp": "it-client"})),
            ("typ null", json!({"typ": null, "azp": "it-client"})),
            ("typ an array", json!({"typ": ["ID"], "azp": "it-client"})),
            (
                "logout token",
                json!({"typ": "Logout", "sid": "s1", "events": logout_events}),
            ),
        ];
        for (name, extra) in cases {
            let mut c = fx.signer.claims(json!("it-client"), None);
            c.as_object_mut()
                .unwrap()
                .extend(extra.as_object().unwrap().clone());
            match fx
                .auth
                .validate_id_token(&fx.signer.sign(&c, "test-kid"))
                .await
            {
                Err(KeycloakError::TokenValidation(m)) => {
                    assert_eq!(m, "not an id_token (typ is not \"ID\")", "{name}")
                }
                other => panic!("{name}: expected the not-an-id_token refusal, got {other:?}"),
            }
        }
        assert_eq!(
            fx.jwks_fetches().await,
            1,
            "a claims refusal must not refetch the JWKS"
        );
    }

    /// aud 는 client id 를 담아야 한다 — 재정의 값(`validate()` 가 찾는 aud)만 담은 id_token 은 aud 검사에서 거부된다.
    #[tokio::test]
    async fn validate_id_token_audience_is_the_client_id_under_an_override() {
        let fx = exchange_fixture_with(override_spec(), |_| None).await;
        let mut c = fx.signer.claims(json!("api://orders"), None);
        c["typ"] = json!("ID");
        c["azp"] = json!("it-client");
        match fx
            .auth
            .validate_id_token(&fx.signer.sign(&c, "test-kid"))
            .await
        {
            Err(KeycloakError::TokenValidation(m)) => {
                assert_eq!(m, "token verification failed: audience mismatch")
            }
            other => {
                panic!("aud = the override only: expected the audience refusal, got {other:?}")
            }
        }
    }

    /// `validate_id_token` 도 `validate()` 와 **한** JWKS 저장소를 쓴다 — 콜드 로드 하나 · 재조회 창 하나. 저장소가 둘이면
    /// 이 계수가 보인다(`exchange_and_validate_share_one_jwks_cache` 의 대조군이 그것을 보인다).
    #[tokio::test]
    async fn validate_id_token_and_validate_share_one_jwks_store() {
        let fx = exchange_fixture_with(override_spec(), |_| None).await;
        let id_token = |kid: &str| {
            let mut c = fx.signer.claims(json!("it-client"), None);
            c["typ"] = json!("ID");
            fx.signer.sign(&c, kid)
        };
        let access = |kid: &str| {
            fx.signer
                .sign(&fx.signer.access_claims(json!("api://orders")), kid)
        };
        fx.auth
            .validate_id_token(&id_token("test-kid"))
            .await
            .expect("id_token");
        fx.auth
            .validate(&access("test-kid"))
            .await
            .expect("access token");
        assert_eq!(
            fx.jwks_fetches().await,
            1,
            "validate() after validate_id_token must reuse its key set"
        );
        // 재조회 창도 하나다 — validate() 의 미해결 kid 가 창을 찍으면 validate_id_token 의 미해결 kid 는 IdP 에 가지 않는다.
        assert!(fx.auth.validate(&access("rotated-a")).await.is_err());
        assert_eq!(
            fx.jwks_fetches().await,
            2,
            "the first unresolved kid refetches"
        );
        match fx.auth.validate_id_token(&id_token("rotated-b")).await {
            Err(KeycloakError::TokenValidation(m)) => {
                assert_eq!(m, "unknown kid (refetch rate-limited)")
            }
            other => panic!("expected the shared rate limit to refuse, got {other:?}"),
        }
        assert_eq!(
            fx.jwks_fetches().await,
            2,
            "one refetch per window across both paths"
        );
    }

    /// 교환은 id_token 을 `validate_id_token` 으로 검사한다 — 그래서 typ 규칙이 교환에도 걸리고, 거부는 nonce 대조 전에
    /// 교환 자신의 모양(`invalid id_token: …`)으로 나온다.
    #[tokio::test]
    async fn exchange_code_refuses_an_id_token_not_typed_id() {
        for typ in [None, Some("Bearer")] {
            let fx = exchange_fixture_with(ExchangeSpec::default(), |t| {
                let mut c = t.claims(json!("it-client"), Some("expected-nonce"));
                c["azp"] = json!("it-client");
                if let Some(v) = typ {
                    c["typ"] = json!(v);
                }
                Some(t.sign(&c, "test-kid"))
            })
            .await;
            match fx
                .auth
                .exchange_code("c", "v", Some("expected-nonce"))
                .await
            {
                Err(KeycloakError::Auth {
                    message,
                    oauth_error: None,
                }) => assert_eq!(
                    message,
                    "authorization code exchange failed: invalid id_token: \
                     token validation error: not an id_token (typ is not \"ID\")",
                    "typ {typ:?}"
                ),
                other => {
                    panic!("typ {typ:?}: expected the invalid-id_token refusal, got {other:?}")
                }
            }
        }
    }

    #[tokio::test]
    async fn exchange_code_rejects_mismatched_nonce_end_to_end() {
        let auth = exchange_fixture(IdTok::Nonce("attacker-nonce")).await;
        assert_auth_err(
            auth.exchange_code("c", "v", Some("expected-nonce")).await,
            "unexpected nonce",
        );
    }

    #[tokio::test]
    async fn exchange_code_rejects_missing_id_token_when_nonce_expected() {
        let auth = exchange_fixture(IdTok::Absent).await;
        assert_auth_err(
            auth.exchange_code("c", "v", Some("expected-nonce")).await,
            "missing id_token",
        );
    }

    #[tokio::test]
    async fn exchange_code_rejects_id_token_without_nonce_claim() {
        let auth = exchange_fixture(IdTok::NoNonceClaim).await;
        assert_auth_err(
            auth.exchange_code("c", "v", Some("expected-nonce")).await,
            "unexpected nonce",
        );
    }

    #[tokio::test]
    async fn exchange_code_accepts_matching_nonce_end_to_end() {
        let auth = exchange_fixture(IdTok::Nonce("expected-nonce")).await;
        let ts = auth
            .exchange_code("c", "v", Some("expected-nonce"))
            .await
            .expect("matching nonce must be accepted");
        assert!(ts.id_token.is_some());
    }

    /// 코드 교환의 id_token 도 길이 상한(`JWT_MAX_BYTES`)을 지난다 — 진짜로 서명된 상한 초과 id_token 은 상한이 없으면
    /// 검증을 통과했을 것이다. 이 거부는 JWKS 요청을 하나도 보내지 않는다.
    /// batch s E1 부터 그 상한은 검증기가 아니라 `CappedHttp` 가 먼저 건다([`answer_refusal`]) — openidconnect 가 토큰 응답을
    /// 역직렬화하며 id_token 을 디코드하기(`CoreTokenResponse` 의 `IdToken`) 전이다. 그래서 문구는 토큰 응답의 끝말이다(전에는
    /// `invalid id_token: token validation error: token exceeds 256000 bytes`). 진짜 토큰을 싣는 것은 그대로다 — 상한이
    /// 없으면 이 교환이 통과한다는 대조를 지킨다(쓰레기는 openidconnect 의 파싱이 먼저 거부했다).
    #[tokio::test]
    async fn exchange_code_refuses_an_over_cap_id_token_before_any_jwks_request() {
        let fx = exchange_fixture_with(ExchangeSpec::default(), |t| {
            let mut c = t.claims(json!("it-client"), Some("expected-nonce"));
            let mut pad = 0usize;
            loop {
                c["pad"] = json!("x".repeat(pad));
                let tok = t.sign(&c, "test-kid");
                if tok.len() > JWT_MAX_BYTES {
                    return Some(tok);
                }
                pad += ((JWT_MAX_BYTES + 1 - tok.len()) * 3 / 4).max(1);
            }
        })
        .await;
        match fx
            .auth
            .exchange_code("c", "v", Some("expected-nonce"))
            .await
        {
            Err(KeycloakError::Auth {
                message,
                oauth_error: None,
            }) => assert_eq!(
                message,
                "token request failed: token response id_token exceeds 256000 bytes"
            ),
            other => panic!("{other:?}"),
        }
        assert_eq!(
            fx.jwks_fetches().await,
            0,
            "an id_token refused by the cap must not reach the IdP"
        );
    }

    /// ⚠️ **타입이 안전해도 빈 값은 남는다.** `CoreTokenResponse` 는 `access_token` 이
    /// 문자열이 아니면 역직렬화에서 떨어지지만 **빈 문자열은 통과**시킨다 — 그러면
    /// `refresh()`/`exchange_code()` 가 쓸 수 없는 토큰으로 성공을 돌려주고, 소비자는
    /// 그것을 Bearer 로 실어 보내 매번 401 을 받는다. `token_provider` 와 같은 계약이다.
    #[tokio::test]
    async fn refresh_rejects_empty_access_token() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "", "token_type": "bearer", "expires_in": 300
            })))
            .mount(&server)
            .await;

        let config = KeycloakConfig::new(server.uri(), "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        let endpoints = OidcEndpoints::new(&config);
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        let auth = AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap();

        assert!(matches!(
            auth.refresh("RT").await,
            Err(KeycloakError::Auth { .. })
        ));
    }

    /// `expires_in` 이 없거나 0 인 토큰 응답은 만료를 모르는 토큰이다 — `expires_in` 0 · `expires_at` `None`(`TokenSet::is_expired`
    /// 가 만료로 본다 — provider 의 `a_token_without_expires_in_is_fetched_again_on_every_call` 과 같은 규칙). 세 부여가 같다.
    /// 대조 — 300 이면 `expires_at` 은 받은 때 + 300 이다(늘 `None` 인 구현이 이 시험을 통과하지 못하게).
    #[tokio::test]
    async fn a_token_without_expires_in_has_no_expiry_on_every_grant() {
        let server = MockServer::start().await;
        let config = KeycloakConfig::new(server.uri(), "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        let client = crate::client::KeycloakClient::new(config).unwrap();
        let auth = client.auth();
        for expires_in in [None, Some(0), Some(300)] {
            let mut body = json!({"access_token": "AT", "token_type": "Bearer"});
            if let Some(secs) = expires_in {
                body["expires_in"] = json!(secs);
            }
            server.reset().await;
            Mock::given(method("POST"))
                .and(path("/realms/it-realm/protocol/openid-connect/token"))
                .respond_with(ResponseTemplate::new(200).set_body_json(body))
                .mount(&server)
                .await;
            let before = now_secs();
            for (grant, got) in [
                ("client_credentials", auth.client_credentials_token().await),
                ("refresh", auth.refresh("RT").await),
                (
                    "exchange_code",
                    auth.exchange_code("code", "verifier", None).await,
                ),
            ] {
                let ts = got.unwrap_or_else(|e| panic!("{grant} {expires_in:?}: {e:?}"));
                let want = expires_in.unwrap_or(0);
                assert_eq!(ts.expires_in, want, "{grant} {expires_in:?}");
                if want == 0 {
                    assert_eq!(ts.expires_at, None, "{grant} {expires_in:?}");
                } else {
                    assert!(
                        ts.expires_at
                            .is_some_and(|at| (before + want..=now_secs() + want).contains(&at)),
                        "{grant} {expires_in:?}: expires_at {:?}",
                        ts.expires_at
                    );
                }
            }
        }
    }

    /// 서버가 준 `expires_in` 이 터무니없이 커도(`u64::MAX` · 받은 때와 더하면 꼭 1 넘치는 값) `받은 때 + expires_in` 은
    /// 넘치지 않는다 — 디버그 빌드는 `attempt to add with overflow` 로 패닉했고, 릴리스 빌드는 값이 감겨 `expires_at` 이
    /// 과거가 되어 받자마자 만료였다. 포화 덧셈이라 `expires_at` 은 `u64::MAX`(먼 미래)이고 만료가 아니다. 세 부여가 같다.
    #[tokio::test]
    async fn expires_in_overflow_saturates_on_every_grant() {
        let server = MockServer::start().await;
        let config = KeycloakConfig::new(server.uri(), "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        let client = crate::client::KeycloakClient::new(config).unwrap();
        let auth = client.auth();
        for expires_in in [u64::MAX, u64::MAX - now_secs() + 1] {
            server.reset().await;
            Mock::given(method("POST"))
                .and(path("/realms/it-realm/protocol/openid-connect/token"))
                .respond_with(ResponseTemplate::new(200).set_body_json(json!({
                    "access_token": "AT", "token_type": "Bearer", "expires_in": expires_in
                })))
                .mount(&server)
                .await;
            for (grant, got) in [
                ("client_credentials", auth.client_credentials_token().await),
                ("refresh", auth.refresh("RT").await),
                (
                    "exchange_code",
                    auth.exchange_code("code", "verifier", None).await,
                ),
            ] {
                let ts = got.unwrap_or_else(|e| panic!("{grant} {expires_in}: {e:?}"));
                assert_eq!(ts.expires_in, expires_in, "{grant}");
                assert_eq!(ts.expires_at, Some(u64::MAX), "{grant} {expires_in}");
                assert!(!ts.is_expired(now_secs(), 30), "{grant} {expires_in}");
            }
        }
    }

    /// `Other` 문구는 허용 목록이다 — 응답 입력을 인용하지 않는 고정 문구만 옮기고, 나머지는 숨긴다.
    /// ⚠️ 마지막 줄(모르는 문구)을 지우지 말 것 — 상류가 새 문구에 응답을 인용해도 안 새게 하는 것이
    /// 그 갈래이고, 적대적 응답 시험(`tests/hostile_token_response.rs`)은 그 갈래에 닿지 못한다.
    #[test]
    fn other_message_passes_only_fixed_phrases() {
        for fixed in [
            "server returned empty error response",
            "server returned empty response body",
            "failed to prepare request: builder error",
        ] {
            assert_eq!(other_message(fixed), fixed);
        }
        let ct = other_message(
            "unexpected response Content-Type: \"text/plain; t=SECRET-TOKEN\", should be `application/json`",
        );
        assert!(ct.starts_with("unexpected response Content-Type") && !ct.contains("SECRET"));
        assert_eq!(
            other_message("some new upstream phrase quoting SECRET-TOKEN"),
            "unexpected response (detail withheld)"
        );
    }

    /// `Other` 의 계급 — 보내지 못한 요청(준비 실패)만 `Transport` 이고, oauth2 가 끝까지 온 응답에서 만드는
    /// `Other`(빈 오류 본문 · 빈 본문 · 틀린 Content-Type)는 `Auth` 다. 공개 API 로는 준비 실패에 비정상 설정으로만 닿는다
    /// (70,000 자 realm → `uri too long` — `tests/token_response_class.rs` 의 `u-uri-too-long` 행) — 문구 판정은 여기서 직접 잰다.
    #[test]
    fn map_token_err_other_is_transport_only_for_an_unsent_request() {
        use openidconnect::RequestTokenError as RTE;
        let withheld = AtomicBool::new(false);
        let class = |msg: &str| match map_token_err(
            RTE::Other(msg.into()),
            &[],
            &TOKEN_ENDPOINT,
            &withheld,
        ) {
            KeycloakError::Transport(_) => "Transport",
            KeycloakError::Auth {
                oauth_error: None, ..
            } => "Auth",
            other => panic!("{other:?}"),
        };
        assert_eq!(
            class("failed to prepare request: builder error"),
            "Transport"
        );
        for arrived in [
            "server returned empty error response",
            "server returned empty response body",
            "unexpected response Content-Type: \"text/html\", should be `application/json`",
        ] {
            assert_eq!(class(arrived), "Auth", "{arrived}");
        }
    }

    #[tokio::test]
    async fn introspect_maps_active_response() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path(
                "/realms/it-realm/protocol/openid-connect/token/introspect",
            ))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "active": true, "username": "alice", "client_id": "it-client"
            })))
            .mount(&server)
            .await;

        let config = KeycloakConfig::new(server.uri(), "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        let endpoints = OidcEndpoints::new(&config);
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        let auth = AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap();

        let r = auth.introspect("some-token").await.unwrap();
        assert!(r.active);
        assert_eq!(r.username.as_deref(), Some("alice"));
        assert_eq!(r.client_id.as_deref(), Some("it-client"));
    }

    // `server` 를 IdP 로 삼는 기밀 클라이언트(시크릿 `s` — 아래 코드들과 겹치지 않는다).
    fn auth_at(server: &MockServer) -> AuthClient {
        auth_for(server.uri())
    }

    fn auth_for(uri: String) -> AuthClient {
        let config = KeycloakConfig::new(uri, "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        let endpoints = OidcEndpoints::new(&config);
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap()
    }

    /// 거절 문구는 거절한 엔드포인트를 댄다 — introspection 의 OAuth 오류가 「token endpoint rejected」 였다(다른 엔드포인트 ·
    /// 등록부 `auth-error-message-misnames`). 오류 상태(400)와 `CappedHttp` 가 400 으로 넘기는 200 의 `error` 가 같은 갈래다.
    /// 코드는 그대로 싣는다(`oauth_error_code`).
    #[tokio::test]
    async fn introspect_rejection_names_the_introspection_endpoint() {
        for status in [400, 200] {
            let server = MockServer::start().await;
            Mock::given(method("POST"))
                .and(path(
                    "/realms/it-realm/protocol/openid-connect/token/introspect",
                ))
                .respond_with(
                    ResponseTemplate::new(status).set_body_json(serde_json::json!({
                        "error": "invalid_token", "error_description": "d"
                    })),
                )
                .mount(&server)
                .await;
            match auth_at(&server).introspect("some-token").await {
                Err(KeycloakError::Auth {
                    message,
                    oauth_error,
                }) => {
                    assert_eq!(message, "introspection endpoint rejected", "HTTP {status}");
                    assert!(!message.contains("token endpoint"), "HTTP {status}");
                    assert_eq!(
                        oauth_error.as_deref(),
                        Some("invalid_token"),
                        "HTTP {status}"
                    );
                }
                other => panic!("HTTP {status}: {other:?}"),
            }
        }
    }

    /// 대조군 — 토큰 그랜트의 거절은 그대로 「token endpoint rejected」 이고 코드도 그대로다(세 그랜트가 한 갈래).
    #[tokio::test]
    async fn token_grant_rejection_still_names_the_token_endpoint() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(400).set_body_json(serde_json::json!({
                "error": "invalid_grant", "error_description": "d"
            })))
            .mount(&server)
            .await;
        let auth = auth_at(&server);
        let verifier = "v".repeat(43);
        for (grant, result) in [
            ("client_credentials", auth.client_credentials_token().await),
            ("refresh", auth.refresh("RT").await),
            (
                "exchange_code",
                auth.exchange_code("code", &verifier, None).await,
            ),
        ] {
            match result {
                Err(KeycloakError::Auth {
                    message,
                    oauth_error,
                }) => {
                    assert_eq!(message, "token endpoint rejected", "{grant}");
                    assert_eq!(oauth_error.as_deref(), Some("invalid_grant"), "{grant}");
                }
                other => panic!("{grant}: {other:?}"),
            }
        }
    }

    /// 끝까지 온 쓸 수 없는 응답의 문구도 그 요청을 댄다 — introspection 에서 「token request …」 였다(등록부
    /// `auth-error-message-misnames`). 칸: oauth2 `Parse`(JSON 아님) · `CappedHttp` 의 꼬리 거부(값 뒤 바이트) · JSON 아닌
    /// Content-Type(`CappedHttp` 의 거부 — [`answer_refusal`]; 그랜트도 batch r 부터 본문과 무관하게 이 끝말이다 — 그 전에는
    /// JSON 객체가 아닌 본문을 oauth2 `Other` 문구 `Other error: unexpected response Content-Type (value withheld), …` 로 냈다).
    /// 계급은 둘 다 `Auth` 그대로.
    #[tokio::test]
    async fn unusable_answers_name_the_request_that_got_them() {
        let html: &[u8] = b"<html><body>oops</body></html>";
        let parse = "failed: Failed to parse server response";
        let content_type = "failed: token response Content-Type is not application/json";
        let introspection_content_type =
            "failed: introspection response Content-Type is not application/json";
        // (cell, mime, body, introspection tail, token tail)
        let cells: [(&str, &str, &[u8], &str, &str); 3] = [
            ("200 not JSON", "application/json", html, parse, parse),
            (
                "200 a JSON value then bytes",
                "application/json",
                br#"{"active":true}x"#,
                parse,
                parse,
            ),
            (
                "200 text/html",
                "text/html",
                html,
                introspection_content_type,
                content_type,
            ),
        ];
        let mut wrong = Vec::new();
        for (cell, mime, body, introspection_tail, token_tail) in cells {
            let server = MockServer::start().await;
            Mock::given(method("POST"))
                .respond_with(ResponseTemplate::new(200).set_body_raw(body, mime))
                .mount(&server)
                .await;
            let auth = auth_at(&server);
            for (request, tail, result) in [
                (
                    "introspection request",
                    introspection_tail,
                    auth.introspect("t").await.map(|_| ()),
                ),
                (
                    "token request",
                    token_tail,
                    auth.client_credentials_token().await.map(|_| ()),
                ),
            ] {
                let want = format!("{request} {tail}");
                match result {
                    Err(KeycloakError::Auth {
                        message,
                        oauth_error: None,
                    }) if message == want => {}
                    other => wrong.push(format!(
                        "{cell} · {request}: want Auth {want:?}, got {other:?}"
                    )),
                }
            }
        }
        assert!(wrong.is_empty(), "{}", wrong.join("\n"));
    }

    /// 보내지 못한 요청(닫힌 포트 — reqwest 오류)의 문구도 그 요청을 대고, 계급은 그대로 `Transport` 다. 그랜트는 대조군이다.
    #[tokio::test]
    async fn an_unsent_request_names_the_request_and_stays_transport() {
        let closed = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let uri = format!("http://{}", closed.local_addr().unwrap());
        drop(closed);
        let auth = auth_for(uri);
        let mut wrong = Vec::new();
        for (request, result) in [
            (
                "introspection request",
                auth.introspect("t").await.map(|_| ()),
            ),
            (
                "token request",
                auth.client_credentials_token().await.map(|_| ()),
            ),
        ] {
            let want = format!("{request}: client error");
            match result {
                Err(KeycloakError::Transport(message)) if message == want => {}
                other => wrong.push(format!("{request}: want Transport {want:?}, got {other:?}")),
            }
        }
        assert!(wrong.is_empty(), "{}", wrong.join("\n"));
    }

    // end_session 이 `status` 를 돌려주도록 mount 한 AuthClient.
    async fn logout_fixture(status: u16) -> (AuthClient, MockServer) {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/logout"))
            .respond_with(ResponseTemplate::new(status))
            .mount(&server)
            .await;
        let config = KeycloakConfig::new(server.uri(), "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        let endpoints = OidcEndpoints::new(&config);
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        let auth = AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap();
        (auth, server)
    }

    // `reqwest`의 send()는 4xx/5xx에 Err를 주지 않는다 — 상태코드를 직접 보지 않으면 이 셋이
    // 전부 Ok(())가 되어 "세션이 살아있는데 로그아웃 성공"이 된다.
    #[tokio::test]
    async fn logout_surfaces_non_2xx_status() {
        for status in [400_u16, 401, 404, 500] {
            let (auth, _server) = logout_fixture(status).await;
            let err = auth.logout("rt").await.expect_err(
                "비-2xx 는 오류여야 한다 — Ok(())면 호출자가 무효화되지 않은 세션을 무효화됐다고 믿는다",
            );
            match err {
                KeycloakError::Auth { message, .. } => assert!(
                    message.contains(&status.to_string()),
                    "오류 메시지가 실제 상태코드를 담아야 한다: {message}",
                ),
                other => panic!("Auth 오류를 기대했다(HTTP {status}), 실제: {other:?}"),
            }
        }
    }

    // ⚠️ 대조군을 지우지 말 것 — 위 테스트가 "logout이 늘 실패한다"로도 통과하는 것을 막는
    // 유일한 수단이다. 204(Keycloak의 실제 성공 응답)만 Ok 이고, 다른 2xx 는 Auth 다 — 가로챈 200
    // 로그인 페이지가 성공이었다(등록부 logout-2xx-html-false-success, 2026-11-12 판정).
    #[tokio::test]
    async fn logout_accepts_only_204() {
        let (auth, _server) = logout_fixture(204).await;
        auth.logout("rt")
            .await
            .unwrap_or_else(|e| panic!("HTTP 204는 성공이어야 한다, 실제: {e:?}"));
        // 205 · 206 · 3xx · 4xx · 5xx 와 정확한 문구 — 실행 레그가 살린 편집(205 수용 · 5xx 를 Transport 로 ·
        // 문구에서 상태 빼기)을 잡는다.
        for status in [
            200_u16, 201, 202, 205, 206, 302, 400, 401, 404, 500, 502, 503, 504,
        ] {
            let (auth, _server) = logout_fixture(status).await;
            match auth.logout("rt").await {
                Err(KeycloakError::Auth {
                    message,
                    oauth_error: None,
                }) => {
                    assert_eq!(message, format!("logout failed (HTTP {status})"));
                }
                other => panic!("HTTP {status}는 Auth 실패여야 한다, 실제: {other:?}"),
            }
        }
    }

    // ── 204 아닌 답의 계급은 그 답이 끝까지 왔는가가 정한다 ──────────────────────────────────
    //
    // 판정(실패 · 문구)은 상태가 하지만, 끊긴 · 멈춘 본문은 다 오지 않은 응답이라 `Transport` 다(등록부
    // logout-body-unread-class-divergent). 고치기 전(main 6d9c0c4f)에는 본문을 읽지 않아 둘 다 `Auth` 였다. 상한의 두 끝은
    // `tests/token_response_cap.rs` 의 `logout_*` 가 잰다.

    /// 400 머리와 본문 앞부분(Content-Length 100 중 8 바이트)을 보내는 날 TCP end_session — `hold` 동안 쥐었다가 닫는다.
    /// 요청을 끝까지 읽은 뒤 답한다 — 안 읽은 바이트를 남기고 닫으면 RST 가 머리보다 먼저 닿을 수 있다.
    fn partial_logout(hold: std::time::Duration) -> (String, std::thread::JoinHandle<()>) {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
        let addr = listener.local_addr().expect("addr");
        let fake = std::thread::spawn(move || {
            let (mut s, _) = listener.accept().expect("accept");
            let mut seen = Vec::new();
            let mut buf = [0u8; 4096];
            let body_at = loop {
                let n = s.read(&mut buf).expect("read");
                assert!(n > 0, "the client closed before its request ended");
                seen.extend_from_slice(&buf[..n]);
                if let Some(i) = seen.windows(4).position(|w| w == b"\r\n\r\n") {
                    break i + 4;
                }
            };
            let head = String::from_utf8_lossy(&seen[..body_at]).to_ascii_lowercase();
            let length: usize = head
                .lines()
                .find_map(|l| l.strip_prefix("content-length:"))
                .and_then(|v| v.trim().parse().ok())
                .unwrap_or(0);
            while seen.len() - body_at < length {
                let n = s.read(&mut buf).expect("read");
                if n == 0 {
                    break;
                }
                seen.extend_from_slice(&buf[..n]);
            }
            s.write_all(
                b"HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{\"error\"",
            )
            .expect("write");
            std::thread::sleep(hold);
        });
        (format!("http://{addr}"), fake)
    }

    /// 공개 진입점(`KeycloakClient` — 공유 클라이언트의 `read_timeout` 이 요청 전체의 기한이다)으로 logout 한다.
    async fn logout_through_client(
        server_url: &str,
        read_timeout: std::time::Duration,
    ) -> Result<()> {
        let mut config = KeycloakConfig::new(server_url, "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        config.read_timeout = read_timeout;
        crate::KeycloakClient::new(config)
            .unwrap()
            .auth()
            .logout("rt")
            .await
    }

    #[tokio::test]
    async fn logout_non_204_body_cut_short_is_transport() {
        let (url, fake) = partial_logout(std::time::Duration::ZERO);
        let r = logout_through_client(&url, std::time::Duration::from_secs(30)).await;
        fake.join().expect("fake");
        match r {
            // 「logout response:」 — 머리가 왔고 본문 읽기에서 실패했다(보내기 실패면 「logout:」).
            Err(KeycloakError::Transport(m)) => assert!(m.starts_with("logout response: "), "{m}"),
            other => panic!("Content-Length 전에 끊긴 본문은 Transport 여야 한다, 실제: {other:?}"),
        }
    }

    #[tokio::test]
    async fn logout_non_204_body_stalled_past_the_read_timeout_is_transport() {
        let hold = std::time::Duration::from_secs(2);
        let (url, fake) = partial_logout(hold);
        let started = std::time::Instant::now();
        let r = logout_through_client(&url, std::time::Duration::from_millis(300)).await;
        let took = started.elapsed();
        match r {
            Err(KeycloakError::Transport(m)) => assert!(m.starts_with("logout response: "), "{m}"),
            other => panic!("기한을 넘겨 멈춘 본문은 Transport 여야 한다, 실제: {other:?}"),
        }
        assert!(
            took < hold,
            "끝낸 것은 서버가 아니라 read_timeout 이어야 한다: {took:?}"
        );
        fake.join().expect("fake");
    }

    /// 대조군 — 끝까지 온 400(Keycloak 이 무효 refresh token 에 주는 JSON 오류 본문)은 그대로 상태의 `Auth` 다. 본문을 읽어도
    /// 문구는 상태뿐이고 OAuth 코드는 싣지 않는다.
    #[tokio::test]
    async fn logout_non_204_body_that_arrives_in_full_stays_auth() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/logout"))
            .respond_with(ResponseTemplate::new(400).set_body_json(json!({
                "error": "invalid_grant", "error_description": "Invalid refresh token"
            })))
            .mount(&server)
            .await;
        match logout_through_client(&server.uri(), std::time::Duration::from_secs(30)).await {
            Err(KeycloakError::Auth {
                message,
                oauth_error: None,
            }) => assert_eq!(message, "logout failed (HTTP 400)"),
            other => panic!("끝까지 온 400 은 Auth 여야 한다, 실제: {other:?}"),
        }
    }

    // ── 공개 클라이언트(시크릿 없음)는 클라이언트 인증을 **보내지 않는다** ──────────────
    //
    // ⚠️ 빈 시크릿은 「시크릿 없음」이 아니다. `oauth2` 5.0.0 은 `Some(ClientSecret(""))` 을
    // 받으면 기본 `AuthType::BasicAuth` 분기를 타 `Authorization: Basic base64(client_id:)` 를
    // 붙이고 `client_id` 를 **본문에서 뺀다**(`oauth2-5.0.0/src/endpoint.rs` 의
    // `match (auth_type, client_secret)`). `None` 이면 그 크레이트가 스스로 RequestBody 로
    // 떨어져 `client_id` 만 싣는다. 즉 `unwrap_or_default()` 한 줄이 공개 클라이언트를
    // **기밀 클라이언트처럼 인증시킨다**.
    //
    // 자매 구현: java 는 `getClientSecret() != null` 로 갈라 `ClientID` 만 싣고
    // (`AuthClientPublicClientTest` 가 `assertNull(req.getAuthorization())` 로 못박는다),
    // go 는 `if a.cfg.ClientSecret != ""` 로 감싼다. rust 만 강제하고 있었다.
    async fn public_client_token_fixture() -> (AuthClient, MockServer) {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": 300
            })))
            .mount(&server)
            .await;
        // ⚠️ `with_client_secret` 를 **부르지 않는다** — 그것이 공개 클라이언트다.
        let config = KeycloakConfig::new(server.uri(), "it-realm", "it-client").unwrap();
        let endpoints = OidcEndpoints::new(&config);
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        let auth = AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap();
        (auth, server)
    }

    #[tokio::test]
    async fn public_client_sends_no_client_authentication() {
        let (auth, server) = public_client_token_fixture().await;
        let _ = auth.client_credentials_token().await;
        let reqs = server
            .received_requests()
            .await
            .expect("received_requests available");
        let token = reqs
            .iter()
            .find(|r| r.url.path().ends_with("/token"))
            .expect("token endpoint must have been called");
        assert!(
            token.headers.get("authorization").is_none(),
            "공개 클라이언트에 Authorization 이 붙었다: {:?}",
            token.headers.get("authorization")
        );
        let body = String::from_utf8_lossy(&token.body);
        assert!(
            !body.contains("client_secret"),
            "공개 클라이언트 본문에 client_secret 이 실렸다: {body}"
        );
        assert!(
            body.contains("client_id=it-client"),
            "인증을 안 보내면 client_id 는 본문에 실려야 한다: {body}"
        );
    }

    // 대조군 — 시크릿이 있으면 Basic 이 **붙어야** 한다. 없으면 위 테스트가
    // 「이 코드가 인증을 아예 안 보낸다」와 구분되지 않는다.
    #[tokio::test]
    async fn confidential_client_still_sends_basic_auth() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/token"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({
                "access_token": "AT", "token_type": "Bearer", "expires_in": 300
            })))
            .mount(&server)
            .await;
        let config = KeycloakConfig::new(server.uri(), "it-realm", "it-client")
            .unwrap()
            .with_client_secret("s");
        let endpoints = OidcEndpoints::new(&config);
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        let auth = AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap();
        let _ = auth.client_credentials_token().await;
        let reqs = server
            .received_requests()
            .await
            .expect("received_requests available");
        let token = reqs
            .iter()
            .find(|r| r.url.path().ends_with("/token"))
            .expect("token endpoint must have been called");
        assert!(
            token.headers.get("authorization").is_some(),
            "기밀 클라이언트에는 Basic 이 붙어야 한다"
        );
    }

    #[tokio::test]
    async fn public_client_logout_omits_client_secret() {
        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/realms/it-realm/protocol/openid-connect/logout"))
            .respond_with(ResponseTemplate::new(204))
            .mount(&server)
            .await;
        let config = KeycloakConfig::new(server.uri(), "it-realm", "it-client").unwrap();
        let endpoints = OidcEndpoints::new(&config);
        let jwks = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        let validator = JwtValidator::new(&config, &endpoints, jwks).unwrap();
        let auth = AuthClient::new(config, endpoints, reqwest::Client::new(), validator).unwrap();
        auth.logout("rt").await.expect("204 는 성공이어야 한다");
        let reqs = server
            .received_requests()
            .await
            .expect("received_requests available");
        let body = String::from_utf8_lossy(&reqs[0].body).to_string();
        assert!(
            !body.contains("client_secret"),
            "공개 클라이언트 로그아웃에 client_secret 이 실렸다: {body}"
        );
        assert!(body.contains("refresh_token=rt"), "본문: {body}");
    }
}
