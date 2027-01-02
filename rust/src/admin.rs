//! AdminClient — the admin REST facade. The SDK sends the requests itself and borrows only the representation types
//! from the `keycloak` crate.
//!
//! ⚠️ **The facade does not call the crate's generated methods** — on a non-2xx response those read the whole body
//! with `text()` in `error_check` (a single 64 MiB error body makes the server write all of it and allocation grows to
//! several times that — measured in `tests/admin_response_body.rs`). The facade picks its errors by status alone, so
//! that body is never used. Hence the facade itself sends **the same request** as the crate (the query and its order ·
//! Bearer · JSON body) and drains an error body only up to the cap ([`reject`]). That it is the same request is checked
//! on the wire by that file's `the_facade_sends_what_the_crate_sends` against `raw()`'s crate methods — when upgrading
//! the crate, start there. ⚠️ **Path segments are the one deliberate difference** ([`segment`], batch w): the facade
//! refuses `.` · `..` and encodes every byte outside RFC 3986 unreserved; the crate's set leaves `\` `;` and other
//! reserved bytes raw, and the URL parser resolves dot segments (and reads `\` as `/`) onto the realm path.
//!
//! `admin` does not know `auth` directly — the only glue is `TokenProvider`. Underlying errors (`reqwest::Error`) become
//! our `KeycloakError` at the boundary and do not leak into the public API. The `&KeycloakAdmin` that `raw()` returns
//! and the representation types are documented hiding exceptions (in every SDK the admin representations are
//! leaked-by-design). ⚠️ `raw()` is the crate as-is, so its error bodies **are still read to the end** — reqwest 0.12
//! has no place to intercept the response.
//! Coverage omit (network boundary) — CRUD is verified by the Task 11 integration test, and the request shape by the
//! unit tests below and `tests/admin_response_body.rs`.
use crate::config::{KeycloakConfig, check_realm};
use crate::error::{AdminError, KeycloakError, Result, token_content_type_is_json};
use crate::http_client::{self, Decompress};
use crate::jwks::TOKEN_RESPONSE_MAX_BYTES;
use crate::path_segment::{self, segment};
use crate::token_provider::{TokenProvider, sendable_bearer};
use async_trait::async_trait;
use keycloak::prelude::reqwest;
use keycloak::types::{
    ClientRepresentation, CredentialRepresentation, GroupRepresentation, RealmRepresentation,
    RoleRepresentation, UserRepresentation, UserSessionRepresentation,
};
use keycloak::{KeycloakAdmin, KeycloakError as KcError, KeycloakTokenSupplier};
use serde::de::DeserializeOwned;
use std::sync::Arc;

/// Adapter from our `TokenProvider` to the keycloak crate's `KeycloakTokenSupplier` (`#[async_trait]`) — used by the
/// crate behind `raw()`.
/// The only admin↔auth glue (admin does not reference AuthClient directly). The facade calls `TokenProvider` directly.
/// What the crate is given is the value `sendable_bearer` returned — an unsendable token fails before the crate builds
/// the request.
pub struct SdkTokenSupplier {
    inner: Arc<dyn TokenProvider>,
}

#[async_trait]
impl KeycloakTokenSupplier for SdkTokenSupplier {
    async fn get(&self, _url: &str) -> std::result::Result<String, KcError> {
        // 우리 오류를 keycloak::KeycloakError로 변환(어댑터 경계, 우리→그들).
        // 토큰 획득 실패는 401 HttpFailure 로 표면화한다 — crate 의 오류 타입에는 우리 오류를 실을 자리가 없어 계급(Auth ·
        // Transport)은 `text` 에만 남는다. 파사드는 다르다: 공급자의 오류 그대로다(`AdminClient::send`).
        // 보낼 수 없는 Bearer 도 같은 모양이다 — crate 의 헤더 검사가 내던 `ReqwestFailure` 는 공개 생성자가 없다.
        let failure = |e: KeycloakError| KcError::HttpFailure {
            status: 401,
            body: None,
            text: format!("token supplier: {e}"),
        };
        let token = self.inner.access_token().await.map_err(failure)?;
        sendable_bearer(&token)
            .map(str::to_string)
            .ok_or_else(|| failure(unsendable()))
    }
}

/// 보낼 수 없는 Bearer — 요청을 짓기 전에 거부한다([`sendable_bearer`]). 파사드의 오류는 전에 reqwest 의 헤더 검사가
/// CR·LF·NUL·DEL·VT 에서 내던 것과 같은 `Transport`(`admin request: …`)이고, 토큰을 담지 않는다.
fn unsendable() -> KeycloakError {
    KeycloakError::Transport(
        "admin request: access token is not an RFC 6750 bearer token (b64token)".into(),
    )
}

pub struct AdminClient {
    /// `raw()` 탈출구 — crate 그대로다. 파사드는 이것을 거치지 않는다(같은 `http` 연결 풀을 쓴다). realm 을 쥐지 않으므로
    /// [`Self::for_realm`] 의 클라이언트와 나눈다(crate 의 타입은 `Clone` 이 아니다).
    admin: Arc<KeycloakAdmin<SdkTokenSupplier>>,
    http: reqwest::Client,
    token_provider: Arc<dyn TokenProvider>,
    /// crate 에 준 것과 같은 server_url — 요청 URL 이 crate 의 것과 같은 문자열이 된다.
    url: String,
    realm: String,
}

fn transport(e: reqwest::Error) -> KeycloakError {
    KeycloakError::Transport(format!("admin request: {e}"))
}

/// 2xx 본문을 쓸 수 없을 때의 문구 — reqwest `json()` 의 해석 오류가 [`transport`] 로 내던 것 그대로(해석 오류는 url 없이
/// `error decoding response body` 로 보인다 — reqwest 0.12 `error.rs` 의 `Kind::Decode`).
const UNDECODABLE_BODY: &str = "admin request: error decoding response body";

/// UTF-8 JSON 텍스트의 바이트 조건 — 앞머리 EF BB BF 없음 · 0x00 없음 · 잘 짜인 UTF-8([`std::str::from_utf8`]). serde_json 은
/// 묶지 않는 멤버의 문자열을 UTF-8 검사 없이 건너뛴다(`SliceRead::ignore_str` — serde_json-1.0.154 `read.rs:625`) — 그래서
/// 해석 전에 본문 전체를 본다.
fn utf8_json_text(body: &[u8]) -> bool {
    !body.starts_with(&[0xEF, 0xBB, 0xBF])
        && !body.contains(&0)
        && std::str::from_utf8(body).is_ok()
}

/// 생성된 리소스의 id — 등록부 admin-create-relative-location 의 규칙(id 를 돌려주는 여덟 SDK 가 같다 — PHP 의 생성은 아무것도
/// 돌려주지 않는다). `Location` 값(앞뒤 SP · HTAB 를 뗀)을 요청 URL 에 대해 풀고(RFC 9110 §10.2.2 — 상대 값도), 풀린 경로(끝 `/`
/// 하나는 무시)의 마지막 조각이 id 의 자리다 — 그 앞 조각은 보낸 컬렉션이어야 한다. 쿼리 · 조각은 id 가 아니다. 없거나 비었거나
/// 풀리지 않는 값, 그 컬렉션의 id 를 이름하지 않는 경로(다른 컬렉션의 id 도)는 `None`(id 없음). 검사를 지나면 돌려주는 값은
/// (등록부 admin-created-id-encoding-divergent) `sent`(클라이언트 생성이 보낸 표현의 `id`)가 비지 않았으면 그것 — Keycloak 은
/// 보낸 클라이언트 id 를 그대로 저장하고 `Location` 은 유효한 `%XX` 를 남긴 채 나머지를 인코딩해 조각으로는 되돌릴 수 없다 —,
/// 아니면 그 조각의 [`path_segment::decoded`], 디코딩되지 않으면 조각 그대로다. users · groups 는 `sent` 를 주지 않는다(Keycloak 은
/// 보낸 사용자 id 를 400 으로 거부하고 그룹 id 는 이동으로 읽어 어느 쪽도 저장하지 않는다). crate 의 `DefaultResponse::to_id` 는
/// 원 문자열의 마지막 `/` 조각이다.
fn created_id(resp: &reqwest::Response, sent: Option<&str>) -> Option<String> {
    let location = resp
        .headers()
        .get(reqwest::header::LOCATION)?
        .to_str()
        .ok()?
        .trim_matches([' ', '\t']);
    // 빈 값은 풀지 않는다 — 요청 URL 그대로가 되어 그 마지막 조각(컬렉션)을 id 로 읽는다.
    let resolved = Some(location)
        .filter(|value| !value.is_empty())
        .and_then(|value| resp.url().join(value).ok())?;
    let (collection, id) = last_segments(resolved.path());
    let posted = last_segments(resp.url().path()).1;
    (!id.is_empty() && collection == Some(posted)).then(|| {
        sent.filter(|sent| !sent.is_empty()).map_or_else(
            || path_segment::decoded(id).unwrap_or_else(|| id.to_string()),
            str::to_string,
        )
    })
}

/// URL 경로의 마지막 두 조각(끝 `/` 하나는 무시) — 조각이 하나뿐이면 앞의 것은 `None`.
fn last_segments(path: &str) -> (Option<&str>, &str) {
    let path = path.strip_suffix('/').unwrap_or(path);
    let (head, last) = path
        .rsplit_once('/')
        .map_or((None, path), |(head, last)| (Some(head), last));
    (head.map(|h| h.rsplit_once('/').map_or(h, |(_, s)| s)), last)
}

/// 2xx 가 아닌 응답의 오류 — **상태로 고른다**(404→NotFound·409→Conflict·403→Forbidden·else→Other). 본문은 쓰지 않는다.
///
/// 본문은 HTTP/1.1 연결을 다음 요청이 다시 쓰도록 [`TOKEN_RESPONSE_MAX_BYTES`] 까지만 비워 버린다 — 그보다 길다고 알린
/// 본문은 읽지 않고, 길이를 알리지 않은 본문은 상한을 넘는 순간 버린다(그 연결은 닫힌다). 비우다 난 오류는 삼킨다 —
/// 머리가 왔으니 상태가 답이다. ⚠️ 받은 바이트를 모으지 않는다 — 청크마다 세고 버린다.
/// ⚠️ reqwest 가 압축을 풀면(이 crate 는 그 기능을 켜지 않고 SDK 가 짓는 admin 클라이언트는 기능이 통합돼도 풀지 않는다 —
/// 주입된 클라이언트에서 소비자 빌드의 기능 통합) 푼 본문의 길이를 미리 알 수
/// 없어 `content_length()` 가 `None` 이다(`size_hint` 가 정확하지 않다) — 그 본문은 푼 바이트로 상한까지 비우고, 그
/// 안에서 멈추면 기한까지 기다린다(gzip 을 켠 소비자 빌드로 잰다 — `tests/gzip_consumer`).
async fn reject(mut resp: reqwest::Response) -> KeycloakError {
    let status = resp.status().as_u16();
    if resp
        .content_length()
        .is_none_or(|declared| declared <= TOKEN_RESPONSE_MAX_BYTES as u64)
    {
        let mut seen = 0usize;
        while let Ok(Some(chunk)) = resp.chunk().await {
            seen = seen.saturating_add(chunk.len());
            if seen > TOKEN_RESPONSE_MAX_BYTES {
                break;
            }
        }
    }
    KeycloakError::from_admin_status(status)
}

impl AdminClient {
    /// Low-level constructor: builds its own HTTP client from `http` with redirects turned off, whatever policy the
    /// builder carries, and with response decompression off, as [`crate::KeycloakClient::new`] does for admin (success
    /// bodies are not capped). Its requests send `Accept-Encoding: identity`. [`Self::raw`] uses the same client.
    /// Everything else stays as you set it: TLS, proxy, other default headers and timeouts. reqwest has no timeout by
    /// default and the config's `connect_timeout` and `read_timeout` are not applied here: without `timeout` or
    /// `read_timeout` on the builder, a call to a server that never answers never returns.
    /// [`crate::AuthClient::with_http_builder`] shows how to set them.
    ///
    /// The config is checked again, as its fields are public: a `server_url` or `realm` that [`KeycloakConfig::new`]
    /// refuses is `KeycloakError::Config`, and so is a builder that reqwest cannot build.
    ///
    /// `token_provider` sends its requests with its own client —
    /// [`crate::ClientCredentialsTokenProvider::with_http_builder`] turns redirects off there.
    pub fn with_http_builder(
        config: &KeycloakConfig,
        http: reqwest::ClientBuilder,
        token_provider: Arc<dyn TokenProvider>,
    ) -> Result<Self> {
        let config = crate::config::rechecked(config.clone())?;
        let http = http_client::build(http, Decompress::Never)?;
        #[allow(deprecated)]
        // 2.0 은 `new` 를 `pub(crate)` 로 내린다 — 리다이렉트와 압축은 방금 껐다.
        Ok(Self::new(&config, http, token_provider))
    }

    /// Builds the facade from the shared `http` (the TLS, timeout and SSRF policies come with the client [`crate::KeycloakClient::new`] builds) and the
    /// `TokenProvider`, and assembles `raw()`'s `KeycloakAdmin` from the same two.
    ///
    /// Low-level constructor: `http` is used as-is, including its redirect policy. Build it with
    /// `keycloak_sdk::reqwest::redirect::Policy::none()`, as [`crate::KeycloakClient::new`] does. With reqwest's
    /// default policy a 307/308 to another origin re-sends the Admin API request body (the JSON you send, such as
    /// a user or client representation), and so does a 301/302 for any method but POST (`update_*`,
    /// `remove_user_*_roles`, and `reset_user_password` with the new password). reqwest strips `Authorization` on a
    /// cross-host redirect, not the body.
    /// `raw()` is built from the same `http`, so it inherits the same policy.
    ///
    /// Also build it with `.no_gzip().no_brotli().no_deflate().no_zstd()`, as [`crate::KeycloakClient::new`] does for
    /// admin. Success bodies are not capped, and if any crate in your build turns on a reqwest compression feature, a
    /// client that decompresses inflates a compressed 2xx body without limit. The facade sends
    /// `Accept-Encoding: identity`, but reqwest decides whether to decompress from the client's configuration and the
    /// response's `Content-Encoding`, not from the request header.
    #[deprecated(
        since = "1.4.0",
        note = "follows redirects and decompresses when the client does; use `with_http_builder`, which turns both off. Removed in 2.0"
    )]
    pub fn new(
        config: &KeycloakConfig,
        http: reqwest::Client,
        token_provider: Arc<dyn TokenProvider>,
    ) -> Self {
        let admin = KeycloakAdmin::new(
            &config.server_url,
            SdkTokenSupplier {
                inner: token_provider.clone(),
            },
            http.clone(),
        );
        Self {
            admin: Arc::new(admin),
            http,
            token_provider,
            url: config.server_url.clone(),
            realm: config.realm.clone(),
        }
    }

    /// Returns a client for another realm that shares this one's HTTP client and token provider. The access token
    /// still comes from the configured realm (same token cache, connection pool, timeouts and errors); only the realm
    /// in the request path differs. The account needs rights in that realm; without them its calls fail as any
    /// forbidden call does. This client and other ones made from it are not affected.
    ///
    /// Nothing is sent here. A name [`KeycloakConfig::new`] refuses — blank, `.` or `..` — is refused with the same
    /// `KeycloakError::Config`.
    ///
    /// Every user, client, role and group method then works on `realm`, and [`Self::get_realm`] reads it. The other
    /// realm methods ([`Self::create_realm`], [`Self::list_realms`], [`Self::update_realm`], [`Self::delete_realm`]) are
    /// not bound to a realm and do the same on both, and [`Self::raw`] is the same client.
    ///
    /// ⚠️ Pass a realm name your application chose, never one taken from a request. The server allows whatever the
    /// service account's rights allow, and for an account in the `master` realm that can be every realm.
    ///
    /// ```no_run
    /// # async fn f(admin: &keycloak_sdk::AdminClient) -> Result<(), keycloak_sdk::KeycloakError> {
    /// let user = admin.for_realm("customers")?.get_user("user-id").await?;
    /// # Ok(())
    /// # }
    /// ```
    pub fn for_realm(&self, realm: &str) -> Result<AdminClient> {
        check_realm(realm)?;
        Ok(Self {
            admin: Arc::clone(&self.admin),
            http: self.http.clone(),
            token_provider: Arc::clone(&self.token_provider),
            url: self.url.clone(),
            realm: realm.to_string(),
        })
    }

    /// `{server}/admin/realms/{realm}` — 설정된 realm([`Self::for_realm`] 이면 준 realm)의 주소. realm 도 호출자 값과 같은 [`segment`] 를 지난다 — `.` · `..`
    /// 인 realm 은 요청 전에 거부된다.
    fn realm_url(&self) -> Result<String> {
        Ok(format!(
            "{}/admin/realms/{}",
            self.url,
            segment(&self.realm)?
        ))
    }

    /// 보낸다 — 토큰 → Bearer → 전송. 2xx 면 본문을 **읽지 않은** 응답을, 아니면 상태로 고른 오류([`reject`])를 낸다.
    /// 토큰을 못 얻으면 요청을 보내지 않고 **공급자의 오류 그대로**다 — 끝까지 온 토큰 응답의 실패는 `Auth`, 다 오지 않은
    /// 것(상한 초과 · 연결 실패 · 끊긴 본문)은 `Transport`(auth 레인과 같은 판정 · 등록부 token-response-class-divergent
    /// D4). 예전에는 무엇이든 `Admin(Other { status: 401 })` 이라 연결 실패까지 「401」로 읽혔다(`tests/token_response_class.rs`
    /// 의 admin 열). Bearer 는 [`sendable_bearer`] 가 돌려준 값이고, 보낼 수 없는 토큰이면 요청 없이 [`unsendable`]
    /// 이다(`tests/bearer_grammar.rs`).
    ///
    /// 요청마다 `Accept-Encoding: identity` 를 싣는다 — 2xx 본문(상한 없음)을 압축으로 받지 않겠다는 뜻이다. 머리는 뜻을
    /// 알릴 뿐이고 푸는지는 클라이언트 구성이 정한다(reqwest 0.12 는 tower-http 가 응답의 `Content-Encoding` 과 기능
    /// 구성으로 푼다 — 요청 머리는 보지 않는다): SDK 가 짓는 admin 클라이언트는 풀지 않는다([`crate::KeycloakClient::new`]).
    /// ⚠️ 주입된 클라이언트는 다시 구성할 수 없다 — 소비자 빌드가 `gzip` 을 켰으면 그래도 온 gzip 본문은 풀리고, 풀면
    /// `Content-Encoding` 이 지워져 알아볼 수 없다(`tests/gzip_consumer` 의 `admin_gzip_success_body_injected_client_residual`).
    async fn send(&self, req: reqwest::RequestBuilder) -> Result<reqwest::Response> {
        let token = self.token_provider.access_token().await?;
        let bearer = sendable_bearer(&token).ok_or_else(unsendable)?;
        let resp = req
            .header(reqwest::header::ACCEPT_ENCODING, "identity")
            .bearer_auth(bearer)
            .send()
            .await
            .map_err(transport)?;
        if resp.status().is_success() {
            Ok(resp)
        } else {
            // 401 은 보낸 Bearer 를 공급자에게 알린다(X-01 — [`TokenProvider::invalidate`]) — 캐시하는 공급자는 그 토큰을
            // 버려 다음 호출이 새로 부여받는다. 이 호출은 재시도 없이 지금의 401 오류 그대로다.
            if resp.status() == reqwest::StatusCode::UNAUTHORIZED {
                self.token_provider.invalidate(bearer);
            }
            Err(reject(resp).await)
        }
    }

    /// 응답을 읽는 요청(GET — 과 새 시크릿을 돌려주는 POST) — 2xx 본문을 미디어 타입이 `application/json` 이고 **UTF-8 JSON 텍스트일 때만** 읽는다. 미디어 타입은 토큰 응답과
    /// 같은 판정이다([`token_content_type_is_json`] — 모든 줄을 ", " 로 이은 값, 쉼표가 어디든 있으면 아니다 · 헤더 없음도
    /// 아니다): 아니면 본문을 읽지 않고 같은 오류다(묶음 v — 완전한 JSON 이어도 `text/plain` · `application/problem+json` 은
    /// 쓰지 않는다). Content-Type 의 `charset` 은 보지 않는다(RFC 8259 §8.1 · §11 — 묶음 u, 등록부
    /// `jvm-admin-rest-utf16-accepted` 의 부류). 쓸 수 없는 본문([`utf8_json_text`] 밖이거나 JSON 이 아닌 것 — 빈 본문 · 공백만인
    /// 본문 포함)은 어디에 그 바이트가 있든 [`UNDECODABLE_BODY`] 의 `Transport` 하나다 — `not json` 본문과 같은
    /// 오류(`tests/admin_rest_charset.rs`). 본문을 받다 난 오류는 전처럼 [`transport`] 다. `raw()` 는 crate 그대로라 이 규칙
    /// 밖이다. 상한은 없다(정책 — `tests/token_response_cap.rs` 의 `admin_rest_response_is_not_capped`) — 그래서 압축을 풀지
    /// 않는다([`Self::send`]): 그래도 온 gzip 본문은 날 바이트로 여기 닿아 같은 오류다.
    async fn fetch<T: DeserializeOwned>(&self, req: reqwest::RequestBuilder) -> Result<T> {
        let resp = self.send(req).await?;
        if !token_content_type_is_json(resp.headers()) {
            return Err(KeycloakError::Transport(UNDECODABLE_BODY.into()));
        }
        let body = resp.bytes().await.map_err(transport)?;
        if !utf8_json_text(&body) {
            return Err(KeycloakError::Transport(UNDECODABLE_BODY.into()));
        }
        serde_json::from_slice(&body).map_err(|_| KeycloakError::Transport(UNDECODABLE_BODY.into()))
    }

    // ── Users ──
    /// Creates a user. The created id is the one the response's `Location` header names, resolved against the request URL
    /// (the last path segment, in the posted collection, UTF-8 percent-decoded — as-is when it does not decode) — `None`
    /// when there is none. `user.id` is not used (Keycloak never stores a sent user id). The response body is not read.
    pub async fn create_user(&self, user: UserRepresentation) -> Result<Option<String>> {
        let url = format!("{}/users", self.realm_url()?);
        let resp = self.send(self.http.post(url).json(&user)).await?;
        Ok(created_id(&resp, None))
    }
    /// Gets a single user by id (404→`AdminError::NotFound` when absent).
    pub async fn get_user(&self, user_id: &str) -> Result<UserRepresentation> {
        let url = format!("{}/users/{}", self.realm_url()?, segment(user_id)?);
        self.fetch(self.http.get(url)).await
    }
    /// Searches users (substring match — Keycloak's default matching). **The caller sets the page bounds.**
    ///
    /// - `username`: `None` walks the whole realm page by page with no filter (= users.list).
    ///   `Some(u)` finds users whose username **contains** `u` (for an exact match, [`Self::find_user_by_username`]).
    /// - `first`: 0-based page offset. Keycloak ignores a negative value, treating it as "no offset".
    /// - `max`: the maximum number of results on this page. **A negative value (`-1`) means "no server-side cap"**.
    ///
    /// ⚠️ `max` is deliberately not an `Option` — when `max` is absent, Keycloak silently applies
    /// `Constants.DEFAULT_MAX_RESULTS` (**100**). If it could be omitted, a call that reads as "no cap" would actually
    /// be truncated at 100. The cap must always be a value **visible** at the call site.
    ///
    /// ⚠️ If the returned length equals `max`, **there may be a next page** (the total count is not in this response).
    /// To walk to the end, keep increasing `first` by `max` until the length is < `max`.
    ///
    /// The query is sent in the same order as the crate's `realm_users_get` (`exact`·`first`·`max`·`username` — the
    /// unused ones are not sent). `exact` not sent = Keycloak's default (substring match).
    pub async fn search_users(
        &self,
        username: Option<&str>,
        first: i32,
        max: i32,
    ) -> Result<Vec<UserRepresentation>> {
        let mut req = self
            .http
            .get(format!("{}/users", self.realm_url()?))
            .query(&[("first", first)]) // 페이징 오프셋
            .query(&[("max", max)]); // 페이지 크기 — 호출자 소유
        if let Some(username) = username {
            req = req.query(&[("username", username)]);
        }
        self.fetch(req).await
    }
    /// Gets a single user by **exact** username match (`exact=true`). `Ok(None)` when there is none.
    ///
    /// There are no pagination arguments because truncation is **structurally impossible** — Keycloak enforces
    /// username uniqueness within a realm, so an `exact=true` result is either 0 or 1 entries. It still asks for
    /// `max=2`: with `max=1`, one returned result could be exactly 1 or a truncated list, and the two cannot be told
    /// apart. If 2 arrive, that invariant is broken, so instead of silently picking the first one it surfaces
    /// [`AdminError::Conflict`].
    pub async fn find_user_by_username(
        &self,
        username: &str,
    ) -> Result<Option<UserRepresentation>> {
        let req = self
            .http
            .get(format!("{}/users", self.realm_url()?))
            .query(&[("exact", true)]) // 정확일치
            .query(&[("first", 0)])
            .query(&[("max", 2)]) // 유일성 위반 탐지용(1이면 잘림과 구분 불가)
            .query(&[("username", username)]);
        let found: Vec<UserRepresentation> = self.fetch(req).await?;
        if found.len() > 1 {
            return Err(KeycloakError::Admin(AdminError::Conflict));
        }
        Ok(found.into_iter().next())
    }
    /// Updates a user by id. `user` may be a **partial (sparse) representation**.
    ///
    /// ⚠️ The path (`user_id`) and the body (`user`) are separate — do not merge them (see `update_realm` below).
    pub async fn update_user(&self, user_id: &str, user: UserRepresentation) -> Result<()> {
        let url = format!("{}/users/{}", self.realm_url()?, segment(user_id)?);
        self.send(self.http.put(url).json(&user)).await?;
        Ok(())
    }
    /// Deletes a user by id.
    pub async fn delete_user(&self, user_id: &str) -> Result<()> {
        let url = format!("{}/users/{}", self.realm_url()?, segment(user_id)?);
        self.send(self.http.delete(url)).await?;
        Ok(())
    }

    // ── Clients ──
    /// Creates a client. The created uuid is the one the response's `Location` header names, resolved against the request
    /// URL (the last path segment, in the posted collection) — `None` when there is none. When that check passes, a
    /// non-empty `client.id` is returned as sent (Keycloak stores it verbatim, and its `Location` cannot be decoded back
    /// to it in every case); otherwise the segment is UTF-8 percent-decoded (as-is when it does not decode).
    pub async fn create_client(&self, client: ClientRepresentation) -> Result<Option<String>> {
        let url = format!("{}/clients", self.realm_url()?);
        let resp = self.send(self.http.post(url).json(&client)).await?;
        Ok(created_id(&resp, client.id.as_deref()))
    }
    /// Gets a single client by uuid (404→`AdminError::NotFound` when absent).
    pub async fn get_client(&self, client_uuid: &str) -> Result<ClientRepresentation> {
        let url = format!("{}/clients/{}", self.realm_url()?, segment(client_uuid)?);
        self.fetch(self.http.get(url)).await
    }
    /// Lists clients. **The caller sets the page bounds** (`max` is not an `Option` for the same reason as in
    /// [`Self::search_users`] — the cap must always be a value visible at the call site).
    ///
    /// If the returned length equals `max`, there may be a next page (the total count is not in the response).
    /// No `clientId` filter is sent (for a single exact clientId match, use `raw()`).
    pub async fn list_clients(&self, first: i32, max: i32) -> Result<Vec<ClientRepresentation>> {
        let req = self
            .http
            .get(format!("{}/clients", self.realm_url()?))
            .query(&[("first", first)])
            .query(&[("max", max)]);
        self.fetch(req).await
    }
    /// Updates a client, addressed by uuid. A new value in `client.client_id` is a rename.
    ///
    /// ⚠️ The path (`client_uuid`) and the body (`client`) are separate.
    pub async fn update_client(
        &self,
        client_uuid: &str,
        client: ClientRepresentation,
    ) -> Result<()> {
        let url = format!("{}/clients/{}", self.realm_url()?, segment(client_uuid)?);
        self.send(self.http.put(url).json(&client)).await?;
        Ok(())
    }
    /// Deletes a client by uuid.
    pub async fn delete_client(&self, client_uuid: &str) -> Result<()> {
        let url = format!("{}/clients/{}", self.realm_url()?, segment(client_uuid)?);
        self.send(self.http.delete(url)).await?;
        Ok(())
    }

    // ── Realms ──
    /// Gets the configured realm's — or, on a client from [`Self::for_realm`], that realm's — top-level representation
    /// (nested Users/Clients not included).
    pub async fn get_realm(&self) -> Result<RealmRepresentation> {
        self.fetch(self.http.get(self.realm_url()?)).await
    }
    /// Creates a new realm (`POST /admin/realms`).
    /// ⚠️ This operation requires **master-realm permissions** — with a realm service account it is 403 (Forbidden).
    /// (It is a global bootstrap permission, not a realm-scoped operation, so it is master-only on every Keycloak.)
    /// The typed method exists on the facade regardless of runtime permissions.
    pub async fn create_realm(&self, realm: RealmRepresentation) -> Result<()> {
        let url = format!("{}/admin/realms", self.url);
        self.send(self.http.post(url).json(&realm)).await?;
        Ok(())
    }
    /// Lists the realms the calling service account can see (`GET /admin/realms` — global, not realm-scoped).
    /// Usually only its own realm comes back. This endpoint has no pagination parameters.
    pub async fn list_realms(&self) -> Result<Vec<RealmRepresentation>> {
        self.fetch(self.http.get(format!("{}/admin/realms", self.url)))
            .await
    }
    /// Updates a realm, addressed by its **current name** (`PUT /admin/realms/{name}`).
    /// A new name in `realm.realm` is a rename.
    ///
    /// ⚠️ **Do not merge the path (`name`) and the body (`realm`).** A Keycloak rename is
    /// "PUT the new value at the current address", so building the path from the representation points the rename
    /// request at the new name and makes it a **silent no-op** (the response is 2xx, yet nothing changes).
    /// In the sibling Go SDK, gocloak behaves exactly that way, so that SDK had to route this one spot around it with raw
    /// REST — here the path is built from `name` and the body from `realm`, separately (as the crate's
    /// `realm_put(realm, body)` does).
    pub async fn update_realm(&self, name: &str, realm: RealmRepresentation) -> Result<()> {
        let url = format!("{}/admin/realms/{}", self.url, segment(name)?);
        self.send(self.http.put(url).json(&realm)).await?;
        Ok(())
    }
    /// Deletes a realm (`DELETE /admin/realms/{realm}`).
    /// ⚠️ Like `create_realm`, this requires **master-realm permissions** (403 with a realm service account).
    pub async fn delete_realm(&self, name: &str) -> Result<()> {
        let url = format!("{}/admin/realms/{}", self.url, segment(name)?);
        self.send(self.http.delete(url)).await?;
        Ok(())
    }

    // ── Roles (realm-level) ──
    /// Creates a realm role.
    pub async fn create_role(&self, role: RoleRepresentation) -> Result<()> {
        let url = format!("{}/roles", self.realm_url()?);
        self.send(self.http.post(url).json(&role)).await?;
        Ok(())
    }
    /// Gets a single realm role by name (404→`AdminError::NotFound` when absent).
    pub async fn get_role(&self, name: &str) -> Result<RoleRepresentation> {
        let url = format!("{}/roles/{}", self.realm_url()?, segment(name)?);
        self.fetch(self.http.get(url)).await
    }
    /// Lists realm roles. The caller sets the page bounds (the same contract as [`Self::list_clients`]).
    pub async fn list_roles(&self, first: i32, max: i32) -> Result<Vec<RoleRepresentation>> {
        let req = self
            .http
            .get(format!("{}/roles", self.realm_url()?))
            .query(&[("first", first)])
            .query(&[("max", max)]);
        self.fetch(req).await
    }
    /// Updates a realm role, addressed by its **current name**. A new name in `role.name` is a rename.
    ///
    /// ⚠️ Do not merge the path (`name`) and the body (`role`) — see [`Self::update_realm`] for why.
    pub async fn update_role(&self, name: &str, role: RoleRepresentation) -> Result<()> {
        let url = format!("{}/roles/{}", self.realm_url()?, segment(name)?);
        self.send(self.http.put(url).json(&role)).await?;
        Ok(())
    }
    /// Deletes a realm role by name.
    pub async fn delete_role(&self, name: &str) -> Result<()> {
        let url = format!("{}/roles/{}", self.realm_url()?, segment(name)?);
        self.send(self.http.delete(url)).await?;
        Ok(())
    }

    // ── Groups ──
    /// Creates a group. The created id is the one the response's `Location` header names, resolved against the request
    /// URL (the last path segment, in the posted collection, UTF-8 percent-decoded — as-is when it does not decode) —
    /// `None` when there is none. `group.id` is not used (Keycloak reads a sent group id as a move, not a new id).
    pub async fn create_group(&self, group: GroupRepresentation) -> Result<Option<String>> {
        let url = format!("{}/groups", self.realm_url()?);
        let resp = self.send(self.http.post(url).json(&group)).await?;
        Ok(created_id(&resp, None))
    }
    /// Gets a single group by id (404→`AdminError::NotFound` when absent).
    pub async fn get_group(&self, id: &str) -> Result<GroupRepresentation> {
        let url = format!("{}/groups/{}", self.realm_url()?, segment(id)?);
        self.fetch(self.http.get(url)).await
    }
    /// Lists groups (top level). The caller sets the page bounds (the same contract as [`Self::list_clients`]).
    pub async fn list_groups(&self, first: i32, max: i32) -> Result<Vec<GroupRepresentation>> {
        let req = self
            .http
            .get(format!("{}/groups", self.realm_url()?))
            .query(&[("first", first)])
            .query(&[("max", max)]);
        self.fetch(req).await
    }
    /// Updates a group, addressed by id. A new name in `group.name` is a rename.
    ///
    /// ⚠️ Do not merge the path (`id`) and the body (`group`) — see [`Self::update_realm`] for why.
    pub async fn update_group(&self, id: &str, group: GroupRepresentation) -> Result<()> {
        let url = format!("{}/groups/{}", self.realm_url()?, segment(id)?);
        self.send(self.http.put(url).json(&group)).await?;
        Ok(())
    }
    /// Deletes a group by id.
    pub async fn delete_group(&self, id: &str) -> Result<()> {
        let url = format!("{}/groups/{}", self.realm_url()?, segment(id)?);
        self.send(self.http.delete(url)).await?;
        Ok(())
    }

    // ── Relations (realm role mappings · group membership) ──
    /// `{realm}/users/{user_id}/role-mappings/realm` — the user's **direct** realm role mappings (not composite).
    fn user_realm_roles_url(&self, user_id: &str) -> Result<String> {
        Ok(format!(
            "{}/users/{}/role-mappings/realm",
            self.realm_url()?,
            segment(user_id)?
        ))
    }
    /// `{realm}/users/{user_id}/groups/{group_id}` — one membership.
    fn membership_url(&self, user_id: &str, group_id: &str) -> Result<String> {
        Ok(format!(
            "{}/users/{}/groups/{}",
            self.realm_url()?,
            segment(user_id)?,
            segment(group_id)?
        ))
    }
    /// Lists the realm roles mapped **directly** to a user (`GET …/users/{id}/role-mappings/realm`). Roles that reach
    /// the user only through a composite role or a group are not included. 404→`AdminError::NotFound` when the user
    /// is absent.
    pub async fn user_realm_roles(&self, user_id: &str) -> Result<Vec<RoleRepresentation>> {
        let url = self.user_realm_roles_url(user_id)?;
        self.fetch(self.http.get(url)).await
    }
    /// Maps realm roles to a user (`POST …/users/{id}/role-mappings/realm`, body = the roles as a JSON array).
    /// Pass the representations [`Self::get_role`] returns — the SDK does not resolve names to ids.
    pub async fn add_user_realm_roles(
        &self,
        user_id: &str,
        roles: Vec<RoleRepresentation>,
    ) -> Result<()> {
        let url = self.user_realm_roles_url(user_id)?;
        self.send(self.http.post(url).json(&roles)).await?;
        Ok(())
    }
    /// Removes realm role mappings from a user (`DELETE …/users/{id}/role-mappings/realm`, body = the roles as a
    /// JSON array, as for [`Self::add_user_realm_roles`]). An empty `roles` removes nothing.
    pub async fn remove_user_realm_roles(
        &self,
        user_id: &str,
        roles: Vec<RoleRepresentation>,
    ) -> Result<()> {
        let url = self.user_realm_roles_url(user_id)?;
        // ⚠️ 빈 목록도 본문 `[]` 로 나가야 한다 — 본문이 없거나 `null` 이면 Keycloak 은 그 매핑을 **전부** 지운다(204 — 26.6 실측).
        self.send(self.http.delete(url).json(&roles)).await?;
        Ok(())
    }
    /// Lists the groups a user is a member of (`GET …/users/{id}/groups`). The caller sets the page bounds (the same
    /// contract as [`Self::list_clients`] — `max` is not an `Option`).
    pub async fn user_groups(
        &self,
        user_id: &str,
        first: i32,
        max: i32,
    ) -> Result<Vec<GroupRepresentation>> {
        let req = self
            .http
            .get(format!(
                "{}/users/{}/groups",
                self.realm_url()?,
                segment(user_id)?
            ))
            .query(&[("first", first)])
            .query(&[("max", max)]);
        self.fetch(req).await
    }
    /// Adds a user to a group (`PUT …/users/{id}/groups/{group_id}`, no body).
    pub async fn join_group(&self, user_id: &str, group_id: &str) -> Result<()> {
        let url = self.membership_url(user_id, group_id)?;
        // crate 의 `…_groups_with_group_id_put` 과 같이 빈 PUT 에 길이 0 을 적는다.
        let req = self
            .http
            .put(url)
            .header(reqwest::header::CONTENT_LENGTH, "0");
        self.send(req).await?;
        Ok(())
    }
    /// Removes a user from a group (`DELETE …/users/{id}/groups/{group_id}`).
    pub async fn leave_group(&self, user_id: &str, group_id: &str) -> Result<()> {
        let url = self.membership_url(user_id, group_id)?;
        self.send(self.http.delete(url)).await?;
        Ok(())
    }
    /// Lists a group's direct members (`GET …/groups/{id}/members`). The caller sets the page bounds (the same contract
    /// as [`Self::list_clients`]).
    pub async fn group_members(
        &self,
        group_id: &str,
        first: i32,
        max: i32,
    ) -> Result<Vec<UserRepresentation>> {
        let req = self
            .http
            .get(format!(
                "{}/groups/{}/members",
                self.realm_url()?,
                segment(group_id)?
            ))
            .query(&[("first", first)])
            .query(&[("max", max)]);
        self.fetch(req).await
    }

    // ── Client roles · client secret ──
    /// `{realm}/clients/{client_uuid}/roles` — the roles the client defines.
    fn client_roles_url(&self, client_uuid: &str) -> Result<String> {
        Ok(format!(
            "{}/clients/{}/roles",
            self.realm_url()?,
            segment(client_uuid)?
        ))
    }
    /// `{realm}/clients/{client_uuid}/roles/{name}` — one of them.
    fn client_role_url(&self, client_uuid: &str, name: &str) -> Result<String> {
        Ok(format!(
            "{}/{}",
            self.client_roles_url(client_uuid)?,
            segment(name)?
        ))
    }
    /// `{realm}/clients/{client_uuid}/client-secret`.
    fn client_secret_url(&self, client_uuid: &str) -> Result<String> {
        Ok(format!(
            "{}/clients/{}/client-secret",
            self.realm_url()?,
            segment(client_uuid)?
        ))
    }
    /// Lists the roles a client defines (`GET …/clients/{uuid}/roles`). The caller sets the page bounds (the same
    /// contract as [`Self::list_clients`]).
    pub async fn client_roles(
        &self,
        client_uuid: &str,
        first: i32,
        max: i32,
    ) -> Result<Vec<RoleRepresentation>> {
        let req = self
            .http
            .get(self.client_roles_url(client_uuid)?)
            .query(&[("first", first)])
            .query(&[("max", max)]);
        self.fetch(req).await
    }
    /// Gets a single client role by name (404→`AdminError::NotFound` when the client or the role is absent).
    pub async fn get_client_role(
        &self,
        client_uuid: &str,
        name: &str,
    ) -> Result<RoleRepresentation> {
        let url = self.client_role_url(client_uuid, name)?;
        self.fetch(self.http.get(url)).await
    }
    /// Creates a client role (409→`AdminError::Conflict` when the client already has a role of that name).
    pub async fn create_client_role(
        &self,
        client_uuid: &str,
        role: RoleRepresentation,
    ) -> Result<()> {
        let url = self.client_roles_url(client_uuid)?;
        self.send(self.http.post(url).json(&role)).await?;
        Ok(())
    }
    /// Updates a client role, addressed by its **current name**. A new name in `role.name` is a rename.
    ///
    /// ⚠️ Do not merge the path (`current_name`) and the body (`role`) — see [`Self::update_realm`] for why.
    pub async fn update_client_role(
        &self,
        client_uuid: &str,
        current_name: &str,
        role: RoleRepresentation,
    ) -> Result<()> {
        let url = self.client_role_url(client_uuid, current_name)?;
        self.send(self.http.put(url).json(&role)).await?;
        Ok(())
    }
    /// Deletes a client role by name.
    pub async fn delete_client_role(&self, client_uuid: &str, name: &str) -> Result<()> {
        let url = self.client_role_url(client_uuid, name)?;
        self.send(self.http.delete(url)).await?;
        Ok(())
    }
    /// Gets the client's current secret (`GET …/clients/{uuid}/client-secret`), in the credential's `value`. The answer
    /// for a public client has no value (`None`).
    ///
    /// ⚠️ `CredentialRepresentation` is the crate's type: its `Debug` prints the secret. Do not log it.
    pub async fn get_client_secret(&self, client_uuid: &str) -> Result<CredentialRepresentation> {
        let url = self.client_secret_url(client_uuid)?;
        self.fetch(self.http.get(url)).await
    }
    /// Generates a new client secret and returns it (`POST …/clients/{uuid}/client-secret`, no body).
    ///
    /// ⚠️ The current secret stops working at once. On a public client Keycloak still creates and returns one. As for
    /// [`Self::get_client_secret`], the returned value's `Debug` prints the secret.
    pub async fn regenerate_client_secret(
        &self,
        client_uuid: &str,
    ) -> Result<CredentialRepresentation> {
        let url = self.client_secret_url(client_uuid)?;
        self.fetch(self.http.post(url)).await
    }

    // ── Client role mappings · credentials · sessions of a user ──
    /// `{realm}/users/{user_id}/role-mappings/clients/{client_uuid}` — the user's **direct** mappings of one client's roles.
    fn user_client_roles_url(&self, user_id: &str, client_uuid: &str) -> Result<String> {
        Ok(format!(
            "{}/users/{}/role-mappings/clients/{}",
            self.realm_url()?,
            segment(user_id)?,
            segment(client_uuid)?
        ))
    }
    /// `{realm}/users/{user_id}/{tail}` — `tail` is a literal of this file, never a caller's value.
    fn user_url(&self, user_id: &str, tail: &'static str) -> Result<String> {
        Ok(format!(
            "{}/users/{}/{tail}",
            self.realm_url()?,
            segment(user_id)?
        ))
    }
    /// Lists the roles of one client mapped **directly** to a user (`GET …/users/{id}/role-mappings/clients/{uuid}`).
    /// Roles that reach the user only through a composite role or a group are not included. `client_uuid` is the client's
    /// internal id, not its `clientId`.
    pub async fn user_client_roles(
        &self,
        user_id: &str,
        client_uuid: &str,
    ) -> Result<Vec<RoleRepresentation>> {
        let url = self.user_client_roles_url(user_id, client_uuid)?;
        self.fetch(self.http.get(url)).await
    }
    /// Maps roles of one client to a user (`POST …/users/{id}/role-mappings/clients/{uuid}`, body = the roles as a JSON
    /// array). Pass the representations [`Self::get_client_role`] returns: Keycloak needs both `id` and `name`, and either
    /// alone is a 404 (`AdminError::NotFound`).
    pub async fn add_user_client_roles(
        &self,
        user_id: &str,
        client_uuid: &str,
        roles: Vec<RoleRepresentation>,
    ) -> Result<()> {
        let url = self.user_client_roles_url(user_id, client_uuid)?;
        self.send(self.http.post(url).json(&roles)).await?;
        Ok(())
    }
    /// Removes mappings of one client's roles from a user (`DELETE …/users/{id}/role-mappings/clients/{uuid}`, body = the
    /// roles as a JSON array, as for [`Self::add_user_client_roles`]). An empty `roles` removes nothing.
    pub async fn remove_user_client_roles(
        &self,
        user_id: &str,
        client_uuid: &str,
        roles: Vec<RoleRepresentation>,
    ) -> Result<()> {
        let url = self.user_client_roles_url(user_id, client_uuid)?;
        // ⚠️ 빈 목록도 본문 `[]` 로 나가야 한다 — 본문이 없거나 `null` 이면 Keycloak 은 그 매핑을 **전부** 지운다(204 — 26.6 실측).
        self.send(self.http.delete(url).json(&roles)).await?;
        Ok(())
    }
    /// Sets a user's password (`PUT …/users/{id}/reset-password`). With `temporary` the user must change it at the next
    /// login. A password the realm's policy refuses is `AdminError::Other { status: 400 }`.
    pub async fn reset_user_password(
        &self,
        user_id: &str,
        password: &str,
        temporary: bool,
    ) -> Result<()> {
        let url = self.user_url(user_id, "reset-password")?;
        let credential = CredentialRepresentation {
            type_: Some("password".into()),
            value: Some(password.into()),
            temporary: Some(temporary),
            ..Default::default()
        };
        self.send(self.http.put(url).json(&credential)).await?;
        Ok(())
    }
    /// Lists a user's stored credentials (`GET …/users/{id}/credentials`) — their metadata; Keycloak returns no password.
    pub async fn user_credentials(&self, user_id: &str) -> Result<Vec<CredentialRepresentation>> {
        let url = self.user_url(user_id, "credentials")?;
        self.fetch(self.http.get(url)).await
    }
    /// Deletes one of a user's credentials (`DELETE …/users/{id}/credentials/{credential_id}`), by the `id`
    /// [`Self::user_credentials`] lists.
    pub async fn delete_user_credential(&self, user_id: &str, credential_id: &str) -> Result<()> {
        let url = format!(
            "{}/{}",
            self.user_url(user_id, "credentials")?,
            segment(credential_id)?
        );
        self.send(self.http.delete(url)).await?;
        Ok(())
    }
    /// Lists a user's **online** sessions (`GET …/users/{id}/sessions`) — offline sessions are not included.
    pub async fn user_sessions(&self, user_id: &str) -> Result<Vec<UserSessionRepresentation>> {
        let url = self.user_url(user_id, "sessions")?;
        self.fetch(self.http.get(url)).await
    }
    /// Ends **all** of a user's sessions (`POST …/users/{id}/logout`, no body).
    pub async fn logout_user(&self, user_id: &str) -> Result<()> {
        let url = self.user_url(user_id, "logout")?;
        self.send(self.http.post(url)).await?;
        Ok(())
    }

    /// Escape hatch — the inner `KeycloakAdmin` (every generated method, representation access). A documented hiding
    /// exception.
    /// ⚠️ It is the crate as-is — its methods read the body of a non-2xx response to the end and carry it in
    /// `RawKeycloakError` (no cap).
    pub fn raw(&self) -> &KeycloakAdmin<SdkTokenSupplier> {
        &self.admin
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wiremock::matchers::{
        body_partial_json, method, path, query_param, query_param_is_missing,
    };
    use wiremock::{Mock, MockServer, ResponseTemplate};

    // 네트워크 경계는 omit이므로 CRUD는 Task 11 통합에서 검증. 오류 분류·본문 비우기·crate 와의 요청 동등성은
    // `tests/admin_response_body.rs`. 여기선 경로 조각 인코딩과 와이어에 실리는 쿼리·경로·body 를 본다.

    /// 경로 조각은 RFC 3986 unreserved 밖을 전부 인코딩한다(묶음 w) — 예전에는 crate 의 `encode_url_param` 과 같은
    /// 집합이라 넷째 줄의 열여덟 글자를 그대로 보냈고, URL 파서가 `\` 를 `/` 로 읽어 `x\..\..` 가 realm 경로로 접혔다.
    /// 첫 줄은 crate 자신의 시험 벡터(26.6.2 `src/rest/url_enc.rs` 의 `non_alphanumerics`)다 — 이제 `+` · `*` 도 인코딩한다.
    /// 정확히 `.` · `..` 는 거부되고, 빈 문자열과 `...` 는 그대로다.
    #[test]
    fn path_segments_encode_everything_outside_unreserved() {
        let enc = |s: &str| segment(s).unwrap();
        assert_eq!(
            enc("group / element -+?*"),
            "group%20%2F%20element%20-%2B%3F%2A"
        );
        assert_eq!(enc("a\"<>`#{}%b"), "a%22%3C%3E%60%23%7B%7D%25b");
        assert_eq!(enc("\u{0}\t\u{7F}é"), "%00%09%7F%C3%A9");
        assert_eq!(
            enc("!$&'()*+,-.:;=@[\\]^_|~AZaz09"),
            "%21%24%26%27%28%29%2A%2B%2C-.%3A%3B%3D%40%5B%5C%5D%5E_%7C~AZaz09"
        );
        assert_eq!((enc(""), enc("...")), (String::new(), "...".to_string()));
        for dot in [".", ".."] {
            assert!(
                matches!(segment(dot), Err(KeycloakError::Transport(m)) if m == crate::path_segment::DOT_SEGMENT),
                "{dot:?}"
            );
        }
    }

    struct StubProvider;
    #[async_trait]
    impl TokenProvider for StubProvider {
        async fn access_token(&self) -> Result<String> {
            Ok("AT".to_string())
        }
    }

    fn admin_against(server: &MockServer) -> AdminClient {
        let config = KeycloakConfig::new(server.uri(), "it-realm", "it-client").unwrap();
        AdminClient::new(&config, reqwest::Client::new(), Arc::new(StubProvider))
    }

    // ── search_users: 페이지 경계가 실제로 와이어에 실리는지 ──
    // wiremock은 매치되지 않은 요청에 404를 돌려준다 → 파사드가 그 상태로 Admin(NotFound)를 낸다.
    // 즉 쿼리스트링이 하나라도 어긋나면 이 테스트들은 Ok가 아니라 Err로 떨어져 실패한다.
    // "호출했더니 뭔가 돌아왔다"가 아니라 **서버가 무엇을 받았는지**를 단언하는 구조다.

    #[tokio::test]
    async fn search_users_puts_caller_pagination_on_the_wire() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/users"))
            .and(query_param("username", "ali"))
            .and(query_param("first", "40")) // 하드코딩 0이 아니라 호출자 값
            .and(query_param("max", "25")) // 하드코딩 20이 아니라 호출자 값
            .and(query_param_is_missing("exact")) // 부분일치 = Keycloak 기본
            .respond_with(
                ResponseTemplate::new(200).set_body_json(serde_json::json!([{"id":"u1"}])),
            )
            .expect(1)
            .mount(&server)
            .await;

        let users = admin_against(&server)
            .search_users(Some("ali"), 40, 25)
            .await
            .expect("query string must match: first/max are the caller's, exact unset");
        assert_eq!(users.len(), 1);
    }

    #[tokio::test]
    async fn search_users_without_username_lists_the_realm() {
        // username=None은 필터를 통째로 빼야 한다(빈 문자열 필터가 아니라 users.list).
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/users"))
            .and(query_param_is_missing("username"))
            .and(query_param("first", "0"))
            .and(query_param("max", "100"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!([])))
            .expect(1)
            .mount(&server)
            .await;

        assert!(
            admin_against(&server)
                .search_users(None, 0, 100)
                .await
                .expect("username=None이면 username 파라미터 자체가 없어야 한다")
                .is_empty()
        );
    }

    #[tokio::test]
    async fn search_users_forwards_negative_max_as_no_server_limit() {
        // Keycloak: max 생략 → Constants.DEFAULT_MAX_RESULTS(100), 음수 → 상한 미적용.
        // 그러므로 "상한 없음"은 max를 빼는 게 아니라 음수를 **보내야** 표현된다.
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/users"))
            .and(query_param("max", "-1"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!([])))
            .expect(1)
            .mount(&server)
            .await;

        admin_against(&server)
            .search_users(None, 0, -1)
            .await
            .expect("max=-1이 그대로 전달돼야 서버가 상한을 걸지 않는다");
    }

    #[tokio::test]
    async fn find_user_by_username_asks_for_an_exact_match() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/users"))
            .and(query_param("username", "alice"))
            .and(query_param("exact", "true")) // 부분일치로 새면 안 된다
            .and(query_param("max", "2")) // 유일성 위반 탐지분(1이면 잘림과 구분 불가)
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_json(serde_json::json!([{"id":"u1","username":"alice"}])),
            )
            .expect(1)
            .mount(&server)
            .await;

        let found = admin_against(&server)
            .find_user_by_username("alice")
            .await
            .expect("exact=true·max=2가 와이어에 실려야 한다");
        assert_eq!(found.and_then(|u| u.id).as_deref(), Some("u1"));
    }

    #[tokio::test]
    async fn find_user_by_username_returns_none_when_absent() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/users"))
            .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!([])))
            .mount(&server)
            .await;

        assert!(
            admin_against(&server)
                .find_user_by_username("nobody")
                .await
                .unwrap()
                .is_none(),
            "빈 결과는 NotFound 오류가 아니라 Ok(None)이다"
        );
    }

    #[tokio::test]
    async fn find_user_by_username_surfaces_duplicates_instead_of_picking_one() {
        // exact 조회가 2건이면 username 유일성 불변식이 깨진 것이다 — 첫 건을 조용히 고르지 않는다.
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/users"))
            .respond_with(ResponseTemplate::new(200).set_body_json(
                serde_json::json!([{"id":"u1","username":"alice"},{"id":"u2","username":"alice"}]),
            ))
            .mount(&server)
            .await;

        match admin_against(&server).find_user_by_username("alice").await {
            Err(KeycloakError::Admin(AdminError::Conflict)) => {}
            other => panic!("중복 exact 매치는 Conflict여야 한다, got {other:?}"),
        }
    }

    // ── update_*: 경로(주소)와 body(새 값)가 분리되는지 ──
    //
    // Keycloak의 rename은 `PUT /{현재 주소}` + body에 **새** 이름이다. 경로를 body에서 만들면
    // rename이 조용한 no-op이 된다(2xx인데 아무것도 안 바뀜). 아래 넷은 전부 body의 이름을
    // 경로와 **다르게** 두어, 둘을 합치는 구현에서는 경로가 어긋나 wiremock이 404를 돌려주고
    // 파사드가 그 상태로 Err를 낸다 — 즉 이 어서션은 합침을 구조적으로 잡는다.
    // (자매 Go SDK는 gocloak이 경로를 body에서 만들어 realms.Update만 raw REST로 우회해야 했다.)

    #[tokio::test]
    async fn update_realm_addresses_by_current_name_not_by_the_body() {
        let server = MockServer::start().await;
        Mock::given(method("PUT"))
            .and(path("/admin/realms/it-realm")) // 현재 이름
            .and(body_partial_json(serde_json::json!({"realm": "renamed"}))) // 새 이름은 body
            .respond_with(ResponseTemplate::new(204))
            .expect(1)
            .mount(&server)
            .await;

        admin_against(&server)
            .update_realm(
                "it-realm",
                RealmRepresentation {
                    realm: Some("renamed".into()),
                    ..Default::default()
                },
            )
            .await
            .expect("경로는 현재 이름, body는 새 이름이어야 한다");
    }

    #[tokio::test]
    async fn update_role_addresses_by_current_name_not_by_the_body() {
        let server = MockServer::start().await;
        Mock::given(method("PUT"))
            .and(path("/admin/realms/it-realm/roles/old-role"))
            .and(body_partial_json(serde_json::json!({"name": "new-role"})))
            .respond_with(ResponseTemplate::new(204))
            .expect(1)
            .mount(&server)
            .await;

        admin_against(&server)
            .update_role(
                "old-role",
                RoleRepresentation {
                    name: Some("new-role".into()),
                    ..Default::default()
                },
            )
            .await
            .expect("경로는 현재 이름, body는 새 이름이어야 한다");
    }

    #[tokio::test]
    async fn update_group_addresses_by_id_not_by_the_body() {
        let server = MockServer::start().await;
        Mock::given(method("PUT"))
            .and(path("/admin/realms/it-realm/groups/g-1"))
            .and(body_partial_json(serde_json::json!({"name": "renamed"})))
            .respond_with(ResponseTemplate::new(204))
            .expect(1)
            .mount(&server)
            .await;

        admin_against(&server)
            .update_group(
                "g-1",
                GroupRepresentation {
                    name: Some("renamed".into()),
                    ..Default::default()
                },
            )
            .await
            .expect("경로는 id, body는 새 이름이어야 한다");
    }

    #[tokio::test]
    async fn update_client_addresses_by_uuid_not_by_the_body() {
        let server = MockServer::start().await;
        Mock::given(method("PUT"))
            .and(path("/admin/realms/it-realm/clients/c-uuid"))
            .and(body_partial_json(
                serde_json::json!({"clientId": "renamed"}),
            ))
            .respond_with(ResponseTemplate::new(204))
            .expect(1)
            .mount(&server)
            .await;

        admin_against(&server)
            .update_client(
                "c-uuid",
                ClientRepresentation {
                    client_id: Some("renamed".into()),
                    ..Default::default()
                },
            )
            .await
            .expect("경로는 uuid, body는 새 clientId여야 한다");
    }

    #[tokio::test]
    async fn update_user_addresses_by_id_and_sends_the_sparse_body() {
        let server = MockServer::start().await;
        Mock::given(method("PUT"))
            .and(path("/admin/realms/it-realm/users/u-1"))
            .and(body_partial_json(serde_json::json!({"firstName": "Ada"})))
            .respond_with(ResponseTemplate::new(204))
            .expect(1)
            .mount(&server)
            .await;

        admin_against(&server)
            .update_user(
                "u-1",
                UserRepresentation {
                    first_name: Some("Ada".into()),
                    ..Default::default()
                },
            )
            .await
            .expect("경로는 id, body는 부분 representation이어야 한다");
    }

    // ── create_*: 생성된 id 는 요청 URL 에 대해 푼 `Location` 의 것이다 ──

    /// 여덟 SDK 가 같이 쓰는 `Location` 벡터(등록부 admin-create-relative-location — PHP 의 생성은 id 를 돌려주지 않는다) — `{base}` 는 서버, `{path}` 는 보낸
    /// 컬렉션 경로, `{coll}` 은 그 마지막 조각, `{other}` 는 다른 컬렉션. 셋째는 돌려줄 id 이고 `None` 이면 id 없음이다.
    const LOCATION_VECTORS: &[(&str, Option<&str>, Option<&str>)] = &[
        ("L1 absolute", Some("{base}{path}/abc-123"), Some("abc-123")),
        ("L2 path-absolute", Some("{path}/abc-123"), Some("abc-123")),
        ("L3 relative path", Some("{coll}/abc-123"), Some("abc-123")),
        ("L4 relative", Some("abc-123"), None),
        (
            "L5 another host",
            Some("https://internal.example:8443{path}/abc-123"),
            Some("abc-123"),
        ),
        (
            "L6 gateway prefix",
            Some("https://gw.example/kc{path}/abc-123"),
            Some("abc-123"),
        ),
        (
            "L7 query and fragment",
            Some("{base}{path}/abc-123?x=1#f"),
            Some("abc-123"),
        ),
        (
            "L8 trailing slash",
            Some("{base}{path}/abc-123/"),
            Some("abc-123"),
        ),
        ("L9 another collection", Some("../{other}/abc-123"), None),
        ("L10 root", Some("/"), None),
        ("L11 empty value", Some(""), None),
        ("L12 absent", None, None),
        (
            "L13 percent-encoded",
            Some("{base}{path}/abc%20123"),
            Some("abc 123"),
        ),
    ];

    /// 생성의 id 는 201 의 `Location` 을 요청 URL 에 대해 푼(RFC 9110 §10.2.2) 경로의 마지막 조각이고, 그 앞 조각은 보낸
    /// 컬렉션이어야 한다 — 상대 `Location` 도 읽고, 쿼리 · 조각은 id 가 아니며, 퍼센트 인코딩은 UTF-8 로 푼다(L13 — 규칙은
    /// [`created_id`] · 벡터는 `created_id_decodes_*`). 없거나 빈 값,
    /// 다른 컬렉션이나 id 없는 경로는 `None`(id 없음 — 없을 때의 그 답)이다. users 는 열셋 전부, clients · groups 는 L1 · L2 ·
    /// L4 · L7 · L9.
    #[tokio::test]
    async fn create_reads_the_id_from_the_location_resolved_against_the_request_url() {
        let server = MockServer::start().await;
        let admin = admin_against(&server);
        let mut wrong = Vec::new();
        let mut cells = 0;
        for coll in ["users", "clients", "groups"] {
            let posted = format!("/admin/realms/it-realm/{coll}");
            for (vector, template, want) in LOCATION_VECTORS {
                let label = vector.split(' ').next().unwrap_or_default();
                if coll != "users" && !["L1", "L2", "L4", "L7", "L9"].contains(&label) {
                    continue;
                }
                cells += 1;
                server.reset().await;
                let mut reply = ResponseTemplate::new(201);
                if let Some(template) = template {
                    let other = if coll == "groups" { "users" } else { "groups" };
                    let location = template
                        .replace("{base}", &server.uri())
                        .replace("{path}", &posted)
                        .replace("{coll}", coll)
                        .replace("{other}", other);
                    reply = reply.insert_header("Location", location.as_str());
                }
                Mock::given(method("POST"))
                    .and(path(posted.as_str()))
                    .respond_with(reply)
                    .mount(&server)
                    .await;
                let got = match coll {
                    "users" => admin.create_user(UserRepresentation::default()).await,
                    "clients" => admin.create_client(ClientRepresentation::default()).await,
                    _ => admin.create_group(GroupRepresentation::default()).await,
                };
                let want = want.map(str::to_string);
                if !matches!(&got, Ok(id) if *id == want) {
                    wrong.push(format!("{coll} {vector}: {got:?} — want Ok({want:?})"));
                }
            }
        }
        assert_eq!(cells, 23);
        assert!(
            wrong.is_empty(),
            "{} cell(s) wrong:\n{}",
            wrong.len(),
            wrong.join("\n")
        );
    }

    /// `Location` 값이 보이는 ASCII 가 아니면(obs-text — 0x80 이상 바이트) id 는 `None` 이다 — 값을 디코드해 읽지 않는다.
    /// UTF-8 로 읽으면 보낸 컬렉션의 id(`abc-%C3%A9`)가 될 값도, Latin-1 바이트 하나도 그렇다. 전제 — 그 바이트가 그대로
    /// 클라이언트에 닿는다(안 닿으면 `Location` 없음의 `None` 과 구분되지 않는다).
    #[tokio::test]
    async fn create_returns_no_id_when_the_location_is_not_visible_ascii() {
        let server = MockServer::start().await;
        let admin = admin_against(&server);
        let posted = format!("{}/admin/realms/it-realm/users", server.uri());
        for tail in [&b"abc-\xC3\xA9"[..], &b"abc-\xE9"[..]] {
            let location = [format!("{posted}/").as_bytes(), tail].concat();
            server.reset().await;
            Mock::given(method("POST"))
                .and(path("/admin/realms/it-realm/users"))
                .respond_with(
                    ResponseTemplate::new(201).insert_header(
                        "Location",
                        reqwest::header::HeaderValue::from_bytes(&location)
                            .expect("obs-text is a valid header value"),
                    ),
                )
                .mount(&server)
                .await;
            let probe = reqwest::Client::new()
                .post(posted.as_str())
                .send()
                .await
                .expect("premise: the mock answers");
            let sent = probe.headers().get(reqwest::header::LOCATION);
            assert!(
                sent.is_some_and(|v| v.as_bytes() == location.as_slice() && v.to_str().is_err()),
                "premise: the Location arrives as sent and is not visible ASCII: {sent:?}"
            );
            let got = admin.create_user(UserRepresentation::default()).await;
            assert!(
                matches!(got, Ok(None)),
                "{}: {got:?}",
                String::from_utf8_lossy(tail)
            );
        }
    }

    /// `coll` 에 보낸 생성 하나 — 표현의 `id` 는 `sent`, 서버는 `reply` 로 답한다.
    async fn create_with(
        server: &MockServer,
        admin: &AdminClient,
        coll: &str,
        sent: Option<&str>,
        reply: ResponseTemplate,
    ) -> Result<Option<String>> {
        server.reset().await;
        Mock::given(method("POST"))
            .and(path(format!("/admin/realms/it-realm/{coll}")))
            .respond_with(reply)
            .mount(server)
            .await;
        let id = sent.map(Into::into);
        match coll {
            "users" => {
                let rep = UserRepresentation {
                    id,
                    ..Default::default()
                };
                admin.create_user(rep).await
            }
            "clients" => {
                let rep = ClientRepresentation {
                    id,
                    ..Default::default()
                };
                admin.create_client(rep).await
            }
            _ => {
                let rep = GroupRepresentation {
                    id,
                    ..Default::default()
                };
                admin.create_group(rep).await
            }
        }
    }

    /// 201 + `{server}/admin/realms/it-realm/{coll}/{seg}` 의 `Location`.
    fn located(server: &MockServer, coll: &str, seg: &str) -> ResponseTemplate {
        let location = format!("{}/admin/realms/it-realm/{coll}/{seg}", server.uri());
        ResponseTemplate::new(201).insert_header("Location", location.as_str())
    }

    /// 보낸 id 가 없으면 id 는 `Location` 의 마지막 조각을 UTF-8 퍼센트 디코딩한 것이다 — `%` 뒤 16진 두 자리(대소문자 무관)가
    /// 한 바이트, 그 밖은 그대로(`+` 는 `+`). 디코딩되지 않는 조각(잘못된 `%` · UTF-8 아닌 바이트 · overlong)은 전처럼 조각
    /// 그대로다. 실측(Keycloak 26.6): 클라이언트 id `é-id` 의 201 `Location` 은 `%C3%A9-id` 이고, 그 값으로는 같은 SDK 의
    /// `get_client` 가 404 였다. 세 컬렉션 모두 같다(users 는 표현의 id 없이).
    #[tokio::test]
    async fn created_id_decodes_the_location_segment_when_no_id_is_sent() {
        let vectors: &[(&str, &str)] = &[
            ("%C3%A9-id", "\u{E9}-id"),
            ("sp%20ace", "sp ace"),
            ("%ED%95%9C%EA%B8%80", "\u{D55C}\u{AE00}"),
            ("100%25", "100%"),
            ("a%25zz", "a%zz"),
            ("q%3Fx", "q?x"),
            ("h%23x", "h#x"),
            ("plus+x", "plus+x"),
            ("a%2eb", "a.b"),
            ("%c3%a9", "\u{E9}"),
            (
                "0b0e5a8c-6f1e-4c7e-9a43-2f0d6f1b9c11",
                "0b0e5a8c-6f1e-4c7e-9a43-2f0d6f1b9c11",
            ),
            // 디코딩되지 않는다 — 조각 그대로.
            ("%E9", "%E9"),
            ("a%zz", "a%zz"),
            ("a%2", "a%2"),
            ("%C0%AF", "%C0%AF"),
        ];
        let server = MockServer::start().await;
        let admin = admin_against(&server);
        let mut wrong = Vec::new();
        for coll in ["users", "clients", "groups"] {
            for (seg, want) in vectors {
                let reply = located(&server, coll, seg);
                let got = create_with(&server, &admin, coll, None, reply).await;
                if !matches!(&got, Ok(Some(id)) if id == want) {
                    wrong.push(format!("{coll} {seg}: {got:?} — want {want:?}"));
                }
            }
        }
        assert!(
            wrong.is_empty(),
            "{} cell(s) wrong:\n{}",
            wrong.len(),
            wrong.join("\n")
        );
    }

    /// 클라이언트 생성에 비지 않은 `id` 를 보냈으면 그것이 id 다 — Keycloak 은 보낸 클라이언트 id 를 그대로 저장하고, 그
    /// `Location` 은 유효한 `%XX` 를 남긴 채 나머지를 인코딩해 조각으로는 되돌릴 수 없다(`a%2eb` 와 `a.b` 가 같은 조각이 될 수
    /// 있다). 빈 `id` 는 id 가 아니다 — 조각을 디코딩한다. 응답 검사는 그대로라 다른 컬렉션 · `Location` 없음은 보낸 id 가
    /// 있어도 `None` 이고, 2xx 아닌 상태는 오류다.
    #[tokio::test]
    async fn created_id_decoding_yields_to_the_client_id_that_was_sent() {
        let server = MockServer::start().await;
        let admin = admin_against(&server);
        let mut wrong = Vec::new();
        for (sent, seg, want) in [
            ("a%2eb", "a%2eb", "a%2eb"),
            ("a%252eb", "a%252eb", "a%252eb"),
            ("a%2e?", "a%2e%3F", "a%2e?"),
            ("\u{E9}-id", "%C3%A9-id", "\u{E9}-id"),
            ("", "%C3%A9-id", "\u{E9}-id"),
        ] {
            let reply = located(&server, "clients", seg);
            let got = create_with(&server, &admin, "clients", Some(sent), reply).await;
            if !matches!(&got, Ok(Some(id)) if id == want) {
                wrong.push(format!("sent {sent:?} · {seg}: {got:?} — want {want:?}"));
            }
        }
        let sent = Some("\u{E9}-id");
        let other = located(&server, "groups", "%C3%A9-id");
        let got = create_with(&server, &admin, "clients", sent, other).await;
        if !matches!(got, Ok(None)) {
            wrong.push(format!("another collection: {got:?} — want Ok(None)"));
        }
        let bare = ResponseTemplate::new(201);
        let got = create_with(&server, &admin, "clients", sent, bare).await;
        if !matches!(got, Ok(None)) {
            wrong.push(format!("no Location: {got:?} — want Ok(None)"));
        }
        let conflict = ResponseTemplate::new(409).insert_header(
            "Location",
            format!("{}/admin/realms/it-realm/clients/x", server.uri()).as_str(),
        );
        let got = create_with(&server, &admin, "clients", sent, conflict).await;
        if !matches!(got, Err(KeycloakError::Admin(AdminError::Conflict))) {
            wrong.push(format!("409: {got:?} — want Err(Admin(Conflict))"));
        }
        assert!(
            wrong.is_empty(),
            "{} cell(s) wrong:\n{}",
            wrong.len(),
            wrong.join("\n")
        );
    }

    /// users · groups 는 보낸 표현의 `id` 를 보지 않는다 — Keycloak 은 사용자 생성에 보낸 id 를 400 으로 거부하고, 그룹 생성의
    /// id 는 이동으로 읽어 어느 쪽도 저장하지 않는다. id 는 `Location` 조각(디코딩한)이다.
    #[tokio::test]
    async fn created_id_decoding_ignores_a_sent_user_or_group_id() {
        let uuid = "0b0e5a8c-6f1e-4c7e-9a43-2f0d6f1b9c11";
        let server = MockServer::start().await;
        let admin = admin_against(&server);
        let mut wrong = Vec::new();
        for coll in ["users", "groups"] {
            for (seg, want) in [(uuid, uuid), ("%C3%A9-id", "\u{E9}-id")] {
                let reply = located(&server, coll, seg);
                let got = create_with(&server, &admin, coll, Some("stale-id"), reply).await;
                if !matches!(&got, Ok(Some(id)) if id == want) {
                    wrong.push(format!("{coll} {seg}: {got:?} — want {want:?}"));
                }
            }
        }
        assert!(
            wrong.is_empty(),
            "{} cell(s) wrong:\n{}",
            wrong.len(),
            wrong.join("\n")
        );
    }

    // ── list_*: 호출자의 페이지 경계가 와이어에 실리는지 ──
    // search_users와 같은 이유로 `max`는 Option이 아니다 — 상한은 항상 호출부에 보여야 한다.

    #[tokio::test]
    async fn list_realms_hits_the_global_realms_endpoint() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms")) // realm-scoped가 아니라 전역
            .respond_with(
                ResponseTemplate::new(200).set_body_json(serde_json::json!([{"realm":"it-realm"}])),
            )
            .expect(1)
            .mount(&server)
            .await;

        let realms = admin_against(&server)
            .list_realms()
            .await
            .expect("GET /admin/realms를 쳐야 한다");
        assert_eq!(realms.len(), 1);
    }

    #[tokio::test]
    async fn list_clients_puts_caller_pagination_on_the_wire() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/clients"))
            .and(query_param("first", "10"))
            .and(query_param("max", "5"))
            .respond_with(
                ResponseTemplate::new(200).set_body_json(serde_json::json!([{"id":"c1"}])),
            )
            .expect(1)
            .mount(&server)
            .await;

        assert_eq!(
            admin_against(&server)
                .list_clients(10, 5)
                .await
                .expect("first/max는 호출자 값이어야 한다")
                .len(),
            1
        );
    }

    #[tokio::test]
    async fn list_roles_puts_caller_pagination_on_the_wire() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/roles"))
            .and(query_param("first", "10"))
            .and(query_param("max", "5"))
            .respond_with(
                ResponseTemplate::new(200).set_body_json(serde_json::json!([{"name":"r1"}])),
            )
            .expect(1)
            .mount(&server)
            .await;

        assert_eq!(
            admin_against(&server)
                .list_roles(10, 5)
                .await
                .expect("first/max는 호출자 값이어야 한다")
                .len(),
            1
        );
    }

    #[tokio::test]
    async fn list_groups_puts_caller_pagination_on_the_wire() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/groups"))
            .and(query_param("first", "10"))
            .and(query_param("max", "5"))
            .respond_with(
                ResponseTemplate::new(200).set_body_json(serde_json::json!([{"id":"g1"}])),
            )
            .expect(1)
            .mount(&server)
            .await;

        assert_eq!(
            admin_against(&server)
                .list_groups(10, 5)
                .await
                .expect("first/max는 호출자 값이어야 한다")
                .len(),
            1
        );
    }

    // ── 관계: realm 역할 매핑 · 그룹 멤버십 ──
    // 경로의 id 는 `segment` 를 지난다 — 아래 id 는 공백 · `/` 를 품어 인코딩이 빠지면 경로가 갈려 404(→ Err)다.

    fn role_rep(id: &str, name: &str) -> RoleRepresentation {
        RoleRepresentation {
            id: Some(id.into()),
            name: Some(name.into()),
            ..Default::default()
        }
    }

    #[tokio::test]
    async fn user_realm_roles_reads_the_direct_realm_mappings() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path(
                "/admin/realms/it-realm/users/u%201%2F2/role-mappings/realm",
            ))
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_json(serde_json::json!([{"id":"r-1","name":"reader"}])),
            )
            .expect(1)
            .mount(&server)
            .await;

        let roles = admin_against(&server)
            .user_realm_roles("u 1/2")
            .await
            .expect("GET /users/{id}/role-mappings/realm, id 는 한 조각");
        assert_eq!(roles.len(), 1);
        assert_eq!(roles[0].name.as_deref(), Some("reader"));
    }

    #[tokio::test]
    async fn add_and_remove_user_realm_roles_send_the_representations_as_a_json_array() {
        let server = MockServer::start().await;
        let body = serde_json::json!([{"id":"r-1","name":"reader"},{"id":"r-2","name":"writer"}]);
        for verb in ["POST", "DELETE"] {
            Mock::given(method(verb))
                .and(path("/admin/realms/it-realm/users/u-1/role-mappings/realm"))
                .and(wiremock::matchers::body_json(&body))
                .respond_with(ResponseTemplate::new(204))
                .expect(1)
                .mount(&server)
                .await;
        }
        let admin = admin_against(&server);
        let roles = || vec![role_rep("r-1", "reader"), role_rep("r-2", "writer")];
        admin
            .add_user_realm_roles("u-1", roles())
            .await
            .expect("POST 본문 = RoleRepresentation 배열");
        admin
            .remove_user_realm_roles("u-1", roles())
            .await
            .expect("DELETE 본문 = 같은 배열");
    }

    #[tokio::test]
    async fn user_groups_puts_caller_pagination_on_the_wire() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/users/u%201/groups"))
            .and(query_param("first", "10"))
            .and(query_param("max", "5"))
            .respond_with(
                ResponseTemplate::new(200).set_body_json(serde_json::json!([{"id":"g1"}])),
            )
            .expect(1)
            .mount(&server)
            .await;

        let groups = admin_against(&server)
            .user_groups("u 1", 10, 5)
            .await
            .expect("first/max는 호출자 값이어야 한다");
        assert_eq!(groups[0].id.as_deref(), Some("g1"));
    }

    #[tokio::test]
    async fn join_and_leave_group_address_user_and_group_as_segments() {
        let server = MockServer::start().await;
        for verb in ["PUT", "DELETE"] {
            Mock::given(method(verb))
                .and(path("/admin/realms/it-realm/users/u-1/groups/g%2F1"))
                .respond_with(ResponseTemplate::new(204))
                .expect(1)
                .mount(&server)
                .await;
        }
        let admin = admin_against(&server);
        admin
            .join_group("u-1", "g/1")
            .await
            .expect("PUT /users/{id}/groups/{groupId}");
        admin
            .leave_group("u-1", "g/1")
            .await
            .expect("DELETE /users/{id}/groups/{groupId}");
        let put = &server.received_requests().await.unwrap()[0];
        assert!(put.body.is_empty(), "가입 요청은 본문이 없다");
    }

    #[tokio::test]
    async fn group_members_puts_caller_pagination_on_the_wire() {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/admin/realms/it-realm/groups/g%201/members"))
            .and(query_param("first", "3"))
            .and(query_param("max", "7"))
            .respond_with(
                ResponseTemplate::new(200).set_body_json(serde_json::json!([{"id":"u1"}])),
            )
            .expect(1)
            .mount(&server)
            .await;

        let members = admin_against(&server)
            .group_members("g 1", 3, 7)
            .await
            .expect("first/max는 호출자 값이어야 한다");
        assert_eq!(members[0].id.as_deref(), Some("u1"));
    }

    /// 일곱 모두 404 → `Admin(NotFound)` · 경로의 `..` 는 요청 전에 거부된다.
    #[tokio::test]
    async fn relation_methods_map_404_and_refuse_dot_segments() {
        let server = MockServer::start().await; // 아무것도 마운트하지 않는다 → 전부 404
        let a = admin_against(&server);
        let nf = |r: Result<()>| matches!(r, Err(KeycloakError::Admin(AdminError::NotFound)));
        assert!(nf(a.user_realm_roles("u").await.map(drop)));
        assert!(nf(a.add_user_realm_roles("u", vec![]).await));
        assert!(nf(a.remove_user_realm_roles("u", vec![]).await));
        assert!(nf(a.user_groups("u", 0, 1).await.map(drop)));
        assert!(nf(a.join_group("u", "g").await));
        assert!(nf(a.leave_group("u", "g").await));
        assert!(nf(a.group_members("g", 0, 1).await.map(drop)));

        let dot = |r: Result<()>| matches!(r, Err(KeycloakError::Transport(m)) if m == crate::path_segment::DOT_SEGMENT);
        assert!(dot(a.user_realm_roles("..").await.map(drop)));
        assert!(dot(a.add_user_realm_roles("..", vec![]).await));
        assert!(dot(a.remove_user_realm_roles(".", vec![]).await));
        assert!(dot(a.user_groups("..", 0, 1).await.map(drop)));
        assert!(dot(a.join_group("u", "..").await));
        assert!(dot(a.leave_group("..", "g").await));
        assert!(dot(a.group_members(".", 0, 1).await.map(drop)));
        assert_eq!(
            server.received_requests().await.unwrap().len(),
            7,
            "점 조각은 보내지 않는다"
        );
    }

    // ── 클라이언트 역할 · 시크릿 · 사용자의 자격 증명 · 세션 ──
    // 동사 · 날 대상(자리마다 인코딩 · 점 조각 거부)은 `tests/admin_path_segment.rs`, crate 와 같은 와이어인지는
    // `tests/admin_response_body.rs` 가 잰다. 여기선 본문 · 읽은 값 · 상태의 분류 · 비밀이 오류에 없는지를 본다.

    /// 받은 admin 요청 하나 — 동사 · 경로 · 본문.
    async fn only_request(server: &MockServer) -> (String, String, String) {
        let seen = server.received_requests().await.unwrap();
        assert_eq!(seen.len(), 1, "정확히 한 요청");
        (
            seen[0].method.to_string(),
            seen[0].url.path().to_string(),
            String::from_utf8(seen[0].body.clone()).unwrap(),
        )
    }

    async fn answering(status: u16, body: Option<serde_json::Value>) -> MockServer {
        let server = MockServer::start().await;
        let reply = ResponseTemplate::new(status);
        Mock::given(wiremock::matchers::any())
            .respond_with(match body {
                Some(json) => reply.set_body_json(json),
                None => reply,
            })
            .mount(&server)
            .await;
        server
    }

    /// ⚠️ 빈 역할 목록은 본문 `[]` 그대로 나간다 — Keycloak 26.6 은 역할 매핑 DELETE 의 본문이 `null` · 빈 본문 · 없음이면
    /// 그 경로(realm · 그 client)의 매핑을 **전부** 지우고 204 를 낸다(실측). `null` 인 목록은 타입이 막는다(`Vec`).
    #[tokio::test]
    async fn an_empty_role_list_is_sent_as_an_empty_json_array() {
        const REALM: &str = "/admin/realms/it-realm/users/u/role-mappings/realm";
        const CLIENT: &str = "/admin/realms/it-realm/users/u/role-mappings/clients/c";
        for (verb, target, call) in [
            ("POST", REALM, 0),
            ("DELETE", REALM, 1),
            ("POST", CLIENT, 2),
            ("DELETE", CLIENT, 3),
        ] {
            let server = answering(204, None).await;
            let a = admin_against(&server);
            match call {
                0 => a.add_user_realm_roles("u", vec![]).await,
                1 => a.remove_user_realm_roles("u", vec![]).await,
                2 => a.add_user_client_roles("u", "c", vec![]).await,
                _ => a.remove_user_client_roles("u", "c", vec![]).await,
            }
            .unwrap();
            assert_eq!(
                only_request(&server).await,
                (verb.into(), target.into(), "[]".into())
            );
        }
    }

    #[tokio::test]
    async fn client_role_mapping_writes_send_the_representations_as_a_json_array() {
        for verb in ["POST", "DELETE"] {
            let server = answering(204, None).await;
            let a = admin_against(&server);
            let roles = vec![role_rep("r-1", "reader"), role_rep("r-2", "writer")];
            if verb == "POST" {
                a.add_user_client_roles("u", "c", roles).await.unwrap();
            } else {
                a.remove_user_client_roles("u", "c", roles).await.unwrap();
            }
            let (sent_verb, _, body) = only_request(&server).await;
            assert_eq!(sent_verb, verb);
            assert_eq!(
                body,
                r#"[{"id":"r-1","name":"reader"},{"id":"r-2","name":"writer"}]"#
            );
        }
    }

    /// 경로는 현재 이름, 본문은 새 이름 — 합치면 rename 이 조용한 no-op 이 된다.
    #[tokio::test]
    async fn update_client_role_addresses_by_current_name_not_by_the_body() {
        let server = answering(204, None).await;
        admin_against(&server)
            .update_client_role(
                "c",
                "old-role",
                RoleRepresentation {
                    name: Some("new-role".into()),
                    ..Default::default()
                },
            )
            .await
            .unwrap();
        assert_eq!(
            only_request(&server).await,
            (
                "PUT".into(),
                "/admin/realms/it-realm/clients/c/roles/old-role".into(),
                r#"{"name":"new-role"}"#.into()
            )
        );
    }

    #[tokio::test]
    async fn create_client_role_posts_the_representation() {
        let server = answering(201, None).await;
        admin_against(&server)
            .create_client_role("c", role_rep("r-1", "reader"))
            .await
            .unwrap();
        assert_eq!(
            only_request(&server).await,
            (
                "POST".into(),
                "/admin/realms/it-realm/clients/c/roles".into(),
                r#"{"id":"r-1","name":"reader"}"#.into()
            )
        );
    }

    /// 본문은 정확히 셋이다 — `type` · `value` · `temporary`.
    #[tokio::test]
    async fn reset_user_password_sends_exactly_type_value_and_temporary() {
        for temporary in [false, true] {
            let server = answering(204, None).await;
            admin_against(&server)
                .reset_user_password("u", "fake-password", temporary)
                .await
                .unwrap();
            let (verb, target, body) = only_request(&server).await;
            assert_eq!(
                (verb.as_str(), target.as_str()),
                ("PUT", "/admin/realms/it-realm/users/u/reset-password")
            );
            assert_eq!(
                serde_json::from_str::<serde_json::Value>(&body).unwrap(),
                serde_json::json!({"type":"password","value":"fake-password","temporary":temporary})
            );
        }
    }

    /// 재발급 · 로그아웃은 본문이 없다 · 시크릿 둘은 crate 의 자격 증명 표현이고 공개 클라이언트의 조회에는 값이 없다.
    #[tokio::test]
    async fn the_client_secret_calls_and_logout_send_no_body() {
        const SECRET: &str = "/admin/realms/it-realm/clients/c/client-secret";
        let fake = serde_json::json!({"type":"secret","value":"fake-secret"});

        let server = answering(200, Some(fake.clone())).await;
        let got = admin_against(&server).get_client_secret("c").await.unwrap();
        assert_eq!(got.value.as_deref(), Some("fake-secret"));
        assert_eq!(
            only_request(&server).await,
            ("GET".into(), SECRET.into(), String::new())
        );

        let server = answering(200, Some(fake)).await;
        let got = admin_against(&server)
            .regenerate_client_secret("c")
            .await
            .unwrap();
        assert_eq!(got.value.as_deref(), Some("fake-secret"));
        assert_eq!(
            only_request(&server).await,
            ("POST".into(), SECRET.into(), String::new())
        );

        let server = answering(200, Some(serde_json::json!({"type":"secret"}))).await;
        let got = admin_against(&server).get_client_secret("c").await.unwrap();
        assert_eq!((got.type_.as_deref(), got.value), (Some("secret"), None));

        let server = answering(204, None).await;
        admin_against(&server).logout_user("u").await.unwrap();
        assert_eq!(
            only_request(&server).await,
            (
                "POST".into(),
                "/admin/realms/it-realm/users/u/logout".into(),
                String::new()
            )
        );
    }

    /// 읽기 다섯이 돌려주는 값 — Keycloak 26.6 이 낸 본문의 모양 그대로.
    #[tokio::test]
    async fn the_reads_return_the_representations() {
        let role =
            serde_json::json!({"id":"r-1","name":"reader","clientRole":true,"containerId":"c"});
        let server = answering(200, Some(role.clone())).await;
        let got = admin_against(&server)
            .get_client_role("c", "reader")
            .await
            .unwrap();
        assert_eq!(
            (got.name.as_deref(), got.client_role),
            (Some("reader"), Some(true))
        );

        let server = answering(200, Some(serde_json::json!([role]))).await;
        let a = admin_against(&server);
        assert_eq!(
            a.client_roles("c", 0, 10).await.unwrap()[0].id.as_deref(),
            Some("r-1")
        );
        assert_eq!(
            a.user_client_roles("u", "c").await.unwrap()[0]
                .name
                .as_deref(),
            Some("reader")
        );

        let server = answering(
            200,
            Some(serde_json::json!([{"id":"k","type":"password","createdDate":1797946305664i64,"credentialData":"{}"}])),
        )
        .await;
        let got = admin_against(&server).user_credentials("u").await.unwrap();
        assert_eq!(
            (got[0].type_.as_deref(), got[0].created_date),
            (Some("password"), Some(1_797_946_305_664))
        );

        let server = answering(
            200,
            Some(
                serde_json::json!([{"id":"s","username":"ada","userId":"u","ipAddress":"127.0.0.1",
                "start":1797946305000i64,"lastAccess":1797946305000i64,"rememberMe":false,
                "clients":{"c":"app"},"transientUser":false}]),
            ),
        )
        .await;
        let got = admin_against(&server).user_sessions("u").await.unwrap();
        assert_eq!(
            (got[0].username.as_deref(), got[0].last_access),
            (Some("ada"), Some(1_797_946_305_000))
        );
        assert_eq!(
            got[0].clients.as_ref().unwrap()["c"].to_string(),
            "app".to_string()
        );
    }

    /// 열다섯 모두 상태로 분류한다 — 404 · 403 · 409(생성의 이름 충돌).
    #[tokio::test]
    async fn the_client_role_credential_and_session_methods_map_statuses() {
        for status in [404u16, 403, 409] {
            let server = answering(status, None).await;
            let a = admin_against(&server);
            let got: [(&str, Result<()>); 15] = [
                ("client_roles", a.client_roles("c", 0, 1).await.map(drop)),
                (
                    "get_client_role",
                    a.get_client_role("c", "n").await.map(drop),
                ),
                (
                    "create_client_role",
                    a.create_client_role("c", role_rep("i", "n")).await,
                ),
                (
                    "update_client_role",
                    a.update_client_role("c", "n", role_rep("i", "n")).await,
                ),
                ("delete_client_role", a.delete_client_role("c", "n").await),
                (
                    "get_client_secret",
                    a.get_client_secret("c").await.map(drop),
                ),
                (
                    "regenerate_client_secret",
                    a.regenerate_client_secret("c").await.map(drop),
                ),
                (
                    "user_client_roles",
                    a.user_client_roles("u", "c").await.map(drop),
                ),
                (
                    "add_user_client_roles",
                    a.add_user_client_roles("u", "c", vec![]).await,
                ),
                (
                    "remove_user_client_roles",
                    a.remove_user_client_roles("u", "c", vec![]).await,
                ),
                (
                    "reset_user_password",
                    a.reset_user_password("u", "p", false).await,
                ),
                ("user_credentials", a.user_credentials("u").await.map(drop)),
                (
                    "delete_user_credential",
                    a.delete_user_credential("u", "k").await,
                ),
                ("user_sessions", a.user_sessions("u").await.map(drop)),
                ("logout_user", a.logout_user("u").await),
            ];
            for (name, result) in got {
                let ok = match status {
                    404 => matches!(result, Err(KeycloakError::Admin(AdminError::NotFound))),
                    403 => matches!(result, Err(KeycloakError::Admin(AdminError::Forbidden))),
                    _ => matches!(result, Err(KeycloakError::Admin(AdminError::Conflict))),
                };
                assert!(ok, "{name} {status}: {result:?}");
            }
        }
    }

    /// 오류의 `Display` · `Debug` 와 그 원인 사슬 전부.
    fn rendered(e: &(dyn std::error::Error + 'static)) -> String {
        let mut out = String::new();
        let mut at = Some(e);
        while let Some(e) = at {
            out.push_str(&format!("{e}\n{e:?}\n{e:#?}\n"));
            at = e.source();
        }
        out
    }

    /// 비밀번호와 시크릿 값은 오류 어디에도 없다 — (a) 정책 400 · (b) 본문이 비밀번호를 되돌려 주는 500 · (c) 시크릿이 든
    /// 잘린 JSON 의 200(조회 · 재발급). 서버가 받은 본문에 비밀번호가 있었는지도 본다(없으면 (b) 가 공허하다).
    #[tokio::test]
    async fn passwords_and_client_secrets_never_reach_an_error() {
        const FAKE: &str = "fake-value-not-a-secret";
        for (status, body) in [
            (
                400,
                serde_json::json!({"error":"invalidPasswordMinLengthMessage","error_description":"Invalid password: minimum length 8."}),
            ),
            (
                500,
                serde_json::json!({"error": format!("cannot store {FAKE}")}),
            ),
        ] {
            let server = answering(status, Some(body)).await;
            let e = admin_against(&server)
                .reset_user_password("u", FAKE, false)
                .await
                .unwrap_err();
            assert!(
                matches!(&e, KeycloakError::Admin(AdminError::Other { status: s }) if *s == status),
                "{e:?}"
            );
            assert!(
                !rendered(&e).contains(FAKE),
                "{status}: 오류가 비밀번호를 담았다"
            );
            assert!(only_request(&server).await.2.contains(FAKE));
        }

        let server = MockServer::start().await;
        Mock::given(wiremock::matchers::any())
            .respond_with(ResponseTemplate::new(200).set_body_raw(
                format!(r#"{{"type":"secret","value":"{FAKE}""#),
                "application/json",
            ))
            .mount(&server)
            .await;
        let a = admin_against(&server);
        for result in [
            a.get_client_secret("c").await,
            a.regenerate_client_secret("c").await,
        ] {
            let e = result.expect_err("잘린 JSON 은 오류다");
            assert!(matches!(&e, KeycloakError::Transport(m) if m == UNDECODABLE_BODY));
            assert!(!rendered(&e).contains(FAKE), "오류가 시크릿을 담았다");
        }
    }
}
