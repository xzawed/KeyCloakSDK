//! 바닥 계약 — 기본 표현(`{:?}`·`{:#?}`·`{}`)이 비밀을 찍지 않는다 — 을 **손으로 고른 값 타입이
//! 아니라 이 크레이트가 선언한 타입 전부**에 건다. go `facade_dump_test.go`·php `FacadeDumpTest.php`
//! 의 rust 판이다.
//!
//! ⚠️ rust 에는 런타임 리플렉션이 없어서 그 둘의 「비공개 필드까지 걷기」가 옮겨지지 않는다. 대신 셋이다.
//!
//! 1. **파생** — `rust/src/**/*.rs` 의 소스 텍스트에서 struct/enum 선언과, 그중 바닥(`Debug`·`Display`)
//!    을 가진 것(derive · 손 impl · thiserror `derive(Error)`)을 뽑는다. 손 목록이 아니다.
//! 2. **걷기** — 공개 API 로 카나리아를 심어 만든 뿌리에서 공개 접근자로 닿는 SDK 값을 따라가며, 각 값을
//!    **컴파일러가 허락하는** 바닥 경로 전부로 찍는다(autoref 특수화 — 바닥이 없는 타입은 `{:?}` 가
//!    컴파일되지 않으므로 그 자체가 판정이다). 비공개 필드는 그 타입의 `Debug` 출력이 대신 걷는다.
//! 3. **대조** — 바닥이 있는 선언 타입은 전부 걷기에서 찍혀야 하고(열거형은 **변형마다**), 아니면 이유와
//!    함께 면제한다. 바닥이 없는 공개 선언 타입은 전부 프로브 표에 올라 「바닥 없음」이 컴파일 수준에서
//!    단언돼야 한다. 파사드 넷(`AuthClient`·`KeycloakClient`·`AdminClient`·`ClientCredentialsTokenProvider`)
//!    에 `derive(Debug)` 한 줄이 붙으면 — 안의 필드가 스스로 가려 누출이 없더라도 — 여기서 떨어진다.
//! 4. **비밀 이름 필드** — 렌더는 뿌리가 카나리아로 채운 인스턴스만 증명한다. 아무 뿌리도 안 채우는 새 비밀 필드는
//!    빈 값으로 닿아 공허하게 통과한다(등록부 `facade-dump-reached-empty-secret-field`). rust 는 필드를 런타임에 열거할
//!    수 없으므로 선언으로 간다 — 판독기가 `rust/src` 의 이름 있는 필드를 모으고, 이름이 비밀 낱말(SECRET_WORDS)인
//!    필드마다 [`secret_fields`] 에 **증명**(도달한 뿌리에서 공개 접근자로 읽어 비어 있지 않음을 보이는 클로저) 또는
//!    **면제 이유**가 있어야 한다. 표와 판독이 하나씩 맞아야 한다(빠짐 · 낡음 둘 다 실패).
//!
//! ⚠️ 한계: 카나리아는 뿌리를 만드는 호출이 흘려 넣은 비밀뿐이다. 부분 노출은 8자 조각부터 본다(앞 4자만
//! 보이는 마스킹은 우연 일치와 구분할 수 없다). `macro_rules!` 가 찍어 내는 타입과 `Serialize` 경로는 파생이
//! 보지 않는다(지금 SDK 타입 중 `Serialize` 를 가진 것은 없다). 4 는 이름과 빈 값만 본다 — 비밀 이름 필드가 비어 있지
//! 않은 자리표시자(`"x"` · `"***"`)를 쥐면 증명이 통과하고, 평범한 이름(`data` · `blob`)의 필드나 인코딩된(base64 등)
//! 비밀은 이름으로도 카나리아로도 못 잡는다.

#![allow(deprecated)] // 폐기된 `new` 는 2.0 까지 지원한다 — `with_http_builder` 는 `http_builder_ctors.rs` 가 잰다

mod source_scan;

use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use keycloak_sdk::jwks::JwksStore;
use keycloak_sdk::types::UserRepresentation;
use keycloak_sdk::{
    AdminClient, AdminError, AuthClient, AuthorizationRequest, ClientAuthentication,
    ClientCredentialsTokenProvider, IntrospectionResult, JwtValidator, KeycloakAdmin,
    KeycloakClient, KeycloakClientBuilder, KeycloakConfig, KeycloakError, OidcEndpoints,
    PrivateKeyJwt, SdkTokenSupplier, TokenProvider, TokenSet, ValidatedToken, reqwest,
};
use serde_json::json;
use source_scan::{Scan, is_ident_char, read_sources, scan};
use std::collections::{BTreeMap, BTreeSet};
use std::fmt;
use std::marker::PhantomData;
use std::path::Path;
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};
use wiremock::matchers::{method, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

// ── 카나리아 ─────────────────────────────────────────────────────────────────────────────
// ⚠️ 원문뿐 아니라 **어느 8자 조각**이든 찍히면 누출로 본다(마스킹 계약: 「접두 노출 없음」). 그래서
// 대문자·하이픈으로 지었다 — 필드 이름(소문자 snake)이나 오류 문구의 8자 조각과 겹치면 안 된다.
const SECRET: &str = "CLIENT-SECRET-CANARY-DUMP";
const ACCESS: &str = "ACCESS-TOKEN-CANARY-DUMP";
const REFRESH: &str = "REFRESH-TOKEN-CANARY-DUMP";
const GARBAGE: &str = "GARBAGE-TOKEN-CANARY-DUMP";
const PASSWORD: &str = "ADMIN-PASSWORD-CANARY-DUMP";
/// `KeycloakClient::builder` 가 쥔 PEM — 신원 PEM 은 개인 키를 담는다. `build` 전까지는 파싱하지 않으므로 아무 바이트나 된다.
const TLS_IDENTITY: &str = "TLS-IDENTITY-PEM-CANARY-DUMP";
const TLS_ROOTS: &str = "TLS-ROOTS-PEM-CANARY-DUMP";

/// A `private_key_jwt` test key (`tests/fixtures/pkjwt`, `TESTING KEY` marker swapped back) and its PEM body — the
/// canary: the base64 body lines joined, so any 8-byte window of the key material counts.
fn pkjwt_pem(name: &str) -> (String, String) {
    let pem = std::fs::read_to_string(format!(
        "{}/tests/fixtures/pkjwt/{name}",
        env!("CARGO_MANIFEST_DIR")
    ))
    .expect("pkjwt fixture")
    .replace("TESTING KEY", "PRIVATE KEY");
    let body = pem.lines().filter(|l| !l.starts_with("-----")).collect();
    (pem, body)
}
const REALM: &str = "r";
const CLIENT_ID: &str = "c";

/// 걷기에 안 닿아도 되는 **SDK 선언** 바닥 타입과 그 이유. ⚠️ 이유 없는 면제는 넣지 않는다.
const EXEMPT: &[(&str, &str)] = &[];

/// 루트가 재노출하는 foreign 타입(§4(b) 문서화된 은닉성 예외)과 그 이유. 이 타입들의 바닥은 하위
/// crate 의 것이라 이 SDK 가 소유하지 않는다 — 대신 **SDK 가 그 안에 비밀을 심지 않는다**를 이유로 적는다.
const FOREIGN_EXEMPT: &[(&str, &str)] = &[
    (
        "ClientRepresentation",
        "§4(b) admin 데이터 모델 — keycloak crate derive(Debug). SDK 는 소비자 입력·서버 응답을 그대로 옮길 뿐 비밀을 심지 않는다",
    ),
    (
        "CredentialRepresentation",
        "§4(b) admin 데이터 모델 — keycloak crate derive(Debug) 라 get_client_secret · regenerate_client_secret 이 돌려준 시크릿(value)을 원문으로 찍는다. 두 메서드의 문서와 README 가 로깅하지 말라고 적는다",
    ),
    (
        "GroupRepresentation",
        "§4(b) admin 데이터 모델 — keycloak crate derive(Debug). SDK 가 비밀을 심지 않는다",
    ),
    (
        "RealmRepresentation",
        "§4(b) admin 데이터 모델 — keycloak crate derive(Debug). SDK 가 비밀을 심지 않는다",
    ),
    (
        "RoleRepresentation",
        "§4(b) admin 데이터 모델 — keycloak crate derive(Debug). SDK 가 비밀을 심지 않는다",
    ),
    (
        "UserRepresentation",
        "§4(b) admin 데이터 모델 — keycloak crate derive(Debug) 라 소비자가 넣은 credentials[].value 를 원문으로 찍는다. SDK 는 그 값을 요청으로 옮길 뿐 돌려주지 않는다",
    ),
    (
        "UserSessionRepresentation",
        "§4(b) admin 데이터 모델 — keycloak crate derive(Debug). 세션 id · 사용자 · IP 뿐이고 토큰 · 비밀을 담는 필드가 없다",
    ),
    (
        "KeycloakAdmin",
        "§4(b) raw() 탈출구 — 바닥이 없다(아래 FOREIGN 프로브가 컴파일 수준에서 단언)",
    ),
    (
        "RawKeycloakError",
        "§4(b) raw() 가 돌려주는 하위 오류 — SDK 파사드는 crate 를 거치지 않아 이 오류를 만나지 않는다",
    ),
    (
        "Jwk",
        "§4(b) JwksStore::get_key() 의 공개키 JWK — 비밀 재료가 없다",
    ),
];

/// 알려진 누출 — `"뿌리|카나리아"` → 사유. ⚠️ 고쳐져 더 안 새면 **여기서 지워야 통과한다**(낡은 항목 검사).
const KNOWN_LEAKS: &[(&str, &str)] = &[];

/// 뿌리가 낼 수 없는 **열거형 변형**(`"타입::변형"`)과 그 이유. ⚠️ 이유 없는 면제는 넣지 않는다.
const EXEMPT_VARIANTS: &[(&str, &str)] = &[];

// ── 비밀 이름 필드(4) ─────────────────────────────────────────────────────────────────────────

/// 비밀 이름의 낱말(등록부 facade-dump-reached-empty-secret-field 의 규칙 1).
const SECRET_WORDS: &[&str] = &[
    "secret",
    "password",
    "passwd",
    "passphrase",
    "token",
    "credential",
    "verifier",
    "private",
    "key",
    "bearer",
];

/// 필드 이름 → 낱말. 낙타 표기 경계(약어 묶음은 다음 대문자 낱말 앞에서 끝난다 — `IDToken` → id · token)와 `_` `-`
/// `$` `.`. 낱말마다 소문자로 바꾸고 끝의 s 하나를 뗀다.
fn secret_words(name: &str) -> Vec<String> {
    let cs: Vec<char> = name.chars().collect();
    let mut words = Vec::new();
    let mut cur = String::new();
    let mut flush = |cur: &mut String| {
        if !cur.is_empty() {
            let w = cur.to_lowercase();
            words.push(w.strip_suffix('s').map_or(w.clone(), str::to_string));
            cur.clear();
        }
    };
    for (i, &c) in cs.iter().enumerate() {
        if matches!(c, '_' | '-' | '$' | '.') {
            flush(&mut cur);
            continue;
        }
        if i > 0 && c.is_uppercase() {
            let prev = cs[i - 1];
            let next_lower = cs.get(i + 1).is_some_and(|n| n.is_lowercase());
            if prev.is_lowercase() || prev.is_ascii_digit() || (prev.is_uppercase() && next_lower) {
                flush(&mut cur);
            }
        }
        cur.push(c);
    }
    flush(&mut cur);
    words
}

/// 낱말 하나라도 비밀 낱말이면 비밀 이름이다(낱말 전체만 — `keycloak` 은 `key` 가 아니다).
fn secret_named(name: &str) -> bool {
    secret_words(name)
        .iter()
        .any(|w| SECRET_WORDS.contains(&w.as_str()))
}

/// 비밀 이름 필드 하나의 판정.
enum SecretField {
    /// 도달한 뿌리에서 공개 접근자로 읽어 **하나라도** 비어 있지 않으면 참.
    Proof(fn(&Fixture) -> bool),
    /// 면제 이유. ⚠️ 이유 없는 면제는 넣지 않는다.
    Exempt(&'static str),
}

/// 비밀 이름 필드(`타입.필드`, 열거형 구조체 변형이면 `타입::변형.필드`)마다 증명 또는 면제 — 판독기의 비밀 이름 필드와
/// 하나씩 맞아야 한다(빠지면 · 낡으면 실패).
fn secret_fields() -> Vec<(&'static str, SecretField)> {
    vec![
        (
            "KeycloakConfig.client_secret",
            SecretField::Proof(|fx| {
                fx.cfg
                    .client_secret
                    .as_deref()
                    .is_some_and(|s| !s.is_empty())
            }),
        ),
        (
            "TokenSet.access_token",
            SecretField::Proof(|fx| fx.tokens.iter().any(|(_, t)| !t.access_token.is_empty())),
        ),
        (
            "TokenSet.token_type",
            SecretField::Proof(|fx| fx.tokens.iter().any(|(_, t)| !t.token_type.is_empty())),
        ),
        (
            "TokenSet.refresh_token",
            SecretField::Proof(|fx| {
                fx.tokens
                    .iter()
                    .any(|(_, t)| t.refresh_token.as_deref().is_some_and(|s| !s.is_empty()))
            }),
        ),
        (
            "TokenSet.id_token",
            SecretField::Proof(|fx| {
                fx.tokens
                    .iter()
                    .any(|(_, t)| t.id_token.as_deref().is_some_and(|s| !s.is_empty()))
            }),
        ),
        (
            "AuthorizationRequest.code_verifier",
            SecretField::Proof(|fx| fx.requests.iter().any(|(_, r)| !r.code_verifier.is_empty())),
        ),
        (
            "AdminClient.token_provider",
            SecretField::Exempt(
                "비공개 필드라 공개 접근자가 없다. `Arc<dyn TokenProvider>` 는 늘 null 아닌 객체다(규칙 3 — 비어 있을 수 \
                 없다). 그것이 내는 캐시된 액세스 토큰은 fixture 의 흐름 검사(`default+injected admin cached token`)가 \
                 카나리아 Bearer 로 나갔음을 본다",
            ),
        ),
        (
            "ClientCredentialsTokenProvider.token_url",
            SecretField::Exempt(
                "토큰 엔드포인트 URL 이다 — 낱말 `token` 이 겹친 이름뿐인 일치이고 비밀이 아니다. 비공개 필드라 공개 \
                 접근자가 없다",
            ),
        ),
        (
            "PrivateKeyJwt.key_pair",
            SecretField::Exempt(
                "개인 키(`ring` 키 쌍)다 — 공개 접근자가 없다(의도). 손 `Debug` 가 방식 · alg · kid 만 찍고, 뿌리 \
                 `PrivateKeyJwt::new` · `ClientAuthentication::PrivateKeyJwt` 가 그 PEM 본문을 카나리아(`PKJWT_PEM`)로 \
                 심어 어느 8자 조각도 안 찍힘을 잰다",
            ),
        ),
        (
            "RawSet.keys",
            SecretField::Exempt(
                "JwksStore 의 JWKS 응답을 원소마다 풀려고 fetch 안에서만 사는 지역 역직렬화 틀이다 — 도달 가능한 값이 \
                 쥐지 않고, 담는 것은 JWKS 문서의 **공개** 키다",
            ),
        ),
    ]
}

// ── 바닥 프로브(autoref 특수화) ─────────────────────────────────────────────────────────────
// `(&Floor(v)).debug_floor()` 는 `T: Debug` 이면 by-value 단계에서 `Floor<T>` impl 을, 아니면 autoref
// 단계에서 `&Floor<T>` 의 폴백을 고른다. 호출 자리의 **구체 타입**으로 풀리므로 매크로 안에서만 쓴다.

struct Floor<'a, T: ?Sized>(&'a T);

trait DebugFloor {
    fn debug_floor(&self) -> Option<[String; 2]>;
}
impl<T: fmt::Debug + ?Sized> DebugFloor for Floor<'_, T> {
    fn debug_floor(&self) -> Option<[String; 2]> {
        Some([format!("{:?}", self.0), format!("{:#?}", self.0)])
    }
}
trait NoDebugFloor {
    fn debug_floor(&self) -> Option<[String; 2]> {
        None
    }
}
impl<T: ?Sized> NoDebugFloor for &Floor<'_, T> {}

trait DisplayFloor {
    fn display_floor(&self) -> Option<[String; 2]>;
}
impl<T: fmt::Display + ?Sized> DisplayFloor for Floor<'_, T> {
    fn display_floor(&self) -> Option<[String; 2]> {
        Some([format!("{}", self.0), format!("{:#}", self.0)])
    }
}
trait NoDisplayFloor {
    fn display_floor(&self) -> Option<[String; 2]> {
        None
    }
}
impl<T: ?Sized> NoDisplayFloor for &Floor<'_, T> {}

/// 값 → (타입 이름, Debug 두 형태, Display 두 형태). 바닥이 없으면 `None`.
macro_rules! floors {
    ($v:expr) => {{
        let v = $v;
        (
            std::any::type_name_of_val(v),
            (&Floor(v)).debug_floor(),
            (&Floor(v)).display_floor(),
        )
    }};
}

/// 타입 → (타입 이름, Debug 있음, Display 있음). 값이 필요 없다 — 생성 경로가 없는 타입도 잰다.
macro_rules! probe {
    ($t:ty) => {
        (
            std::any::type_name::<$t>(),
            (&TypeFloor::<$t>(PhantomData)).has_debug(),
            (&TypeFloor::<$t>(PhantomData)).has_display(),
        )
    };
}

struct TypeFloor<T: ?Sized>(PhantomData<T>);
trait HasDebug {
    fn has_debug(&self) -> bool;
}
impl<T: fmt::Debug + ?Sized> HasDebug for TypeFloor<T> {
    fn has_debug(&self) -> bool {
        true
    }
}
trait LacksDebug {
    fn has_debug(&self) -> bool {
        false
    }
}
impl<T: ?Sized> LacksDebug for &TypeFloor<T> {}
trait HasDisplay {
    fn has_display(&self) -> bool;
}
impl<T: fmt::Display + ?Sized> HasDisplay for TypeFloor<T> {
    fn has_display(&self) -> bool {
        true
    }
}
trait LacksDisplay {
    fn has_display(&self) -> bool {
        false
    }
}
impl<T: ?Sized> LacksDisplay for &TypeFloor<T> {}

/// 바닥이 **없어야** 하는 공개 SDK 타입. ⚠️ 이 목록은 손으로 쓰지만 아래 대조가 소스에서 파생한
/// 「공개·무바닥 선언」 집합과 **같기**를 요구한다 — 새 공개 타입이 생기면 여기 한 줄이 강제된다.
fn floorless_probes() -> Vec<(&'static str, bool, bool)> {
    vec![
        // 과제가 명시한 파사드 넷 — 비밀(클라이언트 시크릿·캐시된 토큰)을 품는다.
        probe!(AuthClient),
        probe!(KeycloakClient),
        probe!(AdminClient),
        probe!(ClientCredentialsTokenProvider),
        // 나머지 공개 무바닥 선언.
        probe!(JwksStore),
        probe!(JwtValidator),
        probe!(OidcEndpoints),
        probe!(SdkTokenSupplier),
    ]
}

/// `AdminClient::raw()` 가 돌려주는 foreign 타입도 바닥이 없어야 한다 — 안에 `SdkTokenSupplier`(→ 캐시된
/// 토큰을 쥔 provider)가 있다.
fn foreign_probes() -> Vec<(&'static str, bool, bool)> {
    vec![probe!(KeycloakAdmin<SdkTokenSupplier>)]
}

// ── 가짜 IdP ────────────────────────────────────────────────────────────────────────────

struct Key {
    pem: String,
    jwk: serde_json::Value,
}

fn rsa_key() -> Key {
    use rsa::pkcs1::{EncodeRsaPrivateKey, LineEnding};
    use rsa::traits::PublicKeyParts;
    let sk = rsa::RsaPrivateKey::new(&mut rand::thread_rng(), 2048).expect("rsa key");
    let pk = rsa::RsaPublicKey::from(&sk);
    Key {
        pem: sk.to_pkcs1_pem(LineEnding::LF).expect("pem").to_string(),
        jwk: json!({"kty":"RSA","kid":"k1","use":"sig","alg":"RS256",
            "n": URL_SAFE_NO_PAD.encode(pk.n().to_bytes_be()),
            "e": URL_SAFE_NO_PAD.encode(pk.e().to_bytes_be())}),
    }
}

fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .expect("clock")
        .as_secs()
}

fn sign(key: &Key, claims: &serde_json::Value) -> String {
    let mut h = jsonwebtoken::Header::new(jsonwebtoken::Algorithm::RS256);
    h.kid = Some("k1".into());
    let ek = jsonwebtoken::EncodingKey::from_rsa_pem(key.pem.as_bytes()).expect("encoding key");
    jsonwebtoken::encode(&h, claims, &ek).expect("sign")
}

/// 경로로 응답을 고른다(순서 큐가 아니라 호출 순서가 바뀌어도 안 깨진다). 매치되지 않으면 wiremock 404.
async fn mount_idp(server: &MockServer, key: &Key, id_token: &str) {
    let oidc = format!("/realms/{REALM}/protocol/openid-connect");
    let ok = |body: serde_json::Value| ResponseTemplate::new(200).set_body_json(body);
    let mounts = [
        (
            "POST",
            format!("{oidc}/token"),
            ok(json!({
                "access_token": ACCESS, "token_type": "Bearer", "expires_in": 300,
                "refresh_token": REFRESH, "id_token": id_token, "scope": "openid",
            })),
        ),
        (
            "POST",
            format!("{oidc}/token/introspect"),
            ok(json!({"active": true, "username": "svc", "client_id": CLIENT_ID})),
        ),
        (
            "GET",
            format!("{oidc}/certs"),
            ok(json!({"keys": [key.jwk]})),
        ),
        (
            "POST",
            format!("{oidc}/logout"),
            ResponseTemplate::new(401),
        ),
        (
            "POST",
            "/realms/bad/protocol/openid-connect/token".to_string(),
            ResponseTemplate::new(401).set_body_json(
                json!({"error": "invalid_client", "error_description": "Invalid client credentials"}),
            ),
        ),
        (
            "GET",
            format!("/admin/realms/{REALM}/users/missing"),
            ResponseTemplate::new(404),
        ),
        (
            "POST",
            format!("/admin/realms/{REALM}/users"),
            ResponseTemplate::new(409),
        ),
        (
            "GET",
            format!("/admin/realms/{REALM}/roles/forbidden"),
            ResponseTemplate::new(403),
        ),
        (
            "GET",
            format!("/admin/realms/{REALM}/groups/boom"),
            ResponseTemplate::new(500),
        ),
    ];
    for (m, p, resp) in mounts {
        Mock::given(method(m))
            .and(path(p))
            .respond_with(resp)
            .mount(server)
            .await;
    }
}

// ── 뿌리 ─────────────────────────────────────────────────────────────────────────────────

/// 공개 API 로 만든 뿌리와, 그 과정이 흘려 넣은 비밀 전부. 하네스 자신의 객체는 여기 없다 —
/// 뿌리는 전부 SDK 값이고 카나리아는 이름·값 쌍으로만 들고 간다.
struct Fixture {
    cfg: KeycloakConfig,
    client: KeycloakClient,
    builder: KeycloakClientBuilder,
    client_authentication: ClientAuthentication,
    pkjwt_authentication: ClientAuthentication,
    private_key_jwt: PrivateKeyJwt,
    injected: AdminClient,
    provider: Arc<ClientCredentialsTokenProvider>,
    low_auth: AuthClient,
    validator: JwtValidator,
    jwks: JwksStore,
    endpoints: OidcEndpoints,
    tokens: Vec<(&'static str, TokenSet)>,
    requests: Vec<(&'static str, AuthorizationRequest)>,
    introspection: IntrospectionResult,
    validated: Vec<(&'static str, ValidatedToken)>,
    errors: Vec<(&'static str, KeycloakError)>,
    canaries: Vec<(&'static str, String)>,
}

/// 실패 호출에서 오류 뿌리를 꺼낸다. 성공하거나 다른 변형이 나면 뿌리를 못 만든 것이다.
macro_rules! fail_as {
    ($what:expr, $call:expr, $pat:pat) => {{
        match $call {
            Err(e @ $pat) => ($what, e),
            Err(other) => panic!("{}: 기대와 다른 실패 — {other:?}", $what),
            Ok(_) => panic!(
                "{}: 실패 뿌리를 못 만들었다 — 가짜 IdP 가 실패를 안 냈다",
                $what
            ),
        }
    }};
}

fn bearer_seen(reqs: &[wiremock::Request], p: &str) -> bool {
    reqs.iter().any(|r| {
        r.url.path() == p
            && r.headers.get("authorization").and_then(|v| v.to_str().ok())
                == Some(format!("Bearer {ACCESS}").as_str())
    })
}

async fn fixture() -> Fixture {
    let key = rsa_key();
    let server = MockServer::start().await;
    let issuer = format!("{}/realms/{REALM}", server.uri());
    let claims = |extra: serde_json::Value| {
        let mut c =
            json!({"iss": issuer, "sub": "u1", "aud": CLIENT_ID, "exp": now() + 300, "iat": now()});
        c.as_object_mut()
            .expect("object")
            .extend(extra.as_object().expect("object").clone());
        c
    };
    // id_token 은 openidconnect 가 JWT 로 파싱하므로 형식이 맞아야 한다 — 그 JWT 문자열 전체가 카나리아다. typ `ID` 라서
    // 아래 「nonce mismatch」 뿌리는 종류(typ)가 아니라 정말 nonce 대조에서 거부된다.
    let id_jwt = sign(&key, &claims(json!({"nonce": "server-nonce", "typ": "ID"})));
    // access 토큰 — typ 는 Keycloak 이 쓰는 `Bearer` 다(`validate()` 는 Bearer · DPoP 만 받는다).
    let raw_jwt = sign(&key, &claims(json!({"typ": "Bearer"})));
    mount_idp(&server, &key, &id_jwt).await;

    let cfg = KeycloakConfig::new(server.uri(), REALM, CLIENT_ID)
        .expect("config")
        .with_client_secret(SECRET)
        .with_redirect_uri("https://app.example/cb");
    let client = KeycloakClient::new(cfg.clone()).expect("client");
    let http = reqwest::Client::new();
    let mut errors = Vec::new();
    let (pkjwt, pkjwt_body) = pkjwt_pem("rsa2048.pem");
    let private_key_jwt = PrivateKeyJwt::new(&pkjwt, Some("PS256"), Some("k1")).expect("pkjwt key");
    // 거부된 키(1024 비트)의 오류도 뿌리다 — 그 PEM 도 카나리아다.
    let (small, small_body) = pkjwt_pem("rsa1024.pem");
    errors.push(fail_as!(
        "PrivateKeyJwt::new (rsa1024)",
        PrivateKeyJwt::new(&small, None, None),
        KeycloakError::Config(_)
    ));

    // ── 기본 경로 admin: 내부 provider 가 토큰을 캐시한 **뒤**라야 그 캐시가 뿌리에 들어 있다.
    errors.push(fail_as!(
        "admin get_user 404 (default)",
        client.admin().get_user("missing").await,
        KeycloakError::Admin(AdminError::NotFound)
    ));
    errors.push(fail_as!(
        "admin get_role 403 (default)",
        client.admin().get_role("forbidden").await,
        KeycloakError::Admin(AdminError::Forbidden)
    ));
    errors.push(fail_as!(
        "admin get_group 500 (default)",
        client.admin().get_group("boom").await,
        KeycloakError::Admin(AdminError::Other { .. })
    ));
    // 관리자 비밀번호 — 소비자가 representation 에 넣는 비밀. foreign 이름 없이 공개 API 로만 만든다.
    let mut user = UserRepresentation {
        username: Some("dump-user".into()),
        ..Default::default()
    };
    user.credentials = Some(vec![Default::default()]);
    if let Some(c) = user.credentials.as_mut().and_then(|v| v.first_mut()) {
        c.type_ = Some("password".into());
        c.value = Some(PASSWORD.into());
    }
    errors.push(fail_as!(
        "admin create_user 409 (password)",
        client.admin().create_user(user).await,
        KeycloakError::Admin(AdminError::Conflict)
    ));

    // ── 소비자 주입 경로: SDK 의 캐싱 provider 를 소비자가 직접 만들어 admin 에 꽂는다.
    let provider = Arc::new(ClientCredentialsTokenProvider::new(
        cfg.clone(),
        http.clone(),
    ));
    let provided = provider.access_token().await.expect("provider token");
    let injected = AdminClient::new(&cfg, http.clone(), provider.clone());
    errors.push(fail_as!(
        "admin get_user 404 (injected)",
        injected.get_user("missing").await,
        KeycloakError::Admin(AdminError::NotFound)
    ));

    // ── 인증 표면.
    let auth = client.auth();
    let cc = auth
        .client_credentials_token()
        .await
        .expect("client credentials");
    let refreshed = auth.refresh(REFRESH).await.expect("refresh");
    let ar = auth.create_authorization_request();
    let ar2 = auth
        .create_authorization_request_with_redirect("https://tenant-b.example/cb")
        .expect("per-call redirect");
    let exchanged = auth
        .exchange_code("code", &ar.code_verifier, None)
        .await
        .expect("exchange");
    let introspection = auth.introspect(ACCESS).await.expect("introspect");
    let vt = auth.validate(&raw_jwt).await.expect("validate");

    // ── 저수준 주입 지점(문서화된 공개 생성자).
    let endpoints = OidcEndpoints::new(&cfg);
    let jwks = JwksStore::new(endpoints.jwks(), http.clone(), 30);
    let jwk = jwks.get_key("k1").await.expect("jwks get_key");
    let validator = JwtValidator::new(
        &cfg,
        &endpoints,
        JwksStore::new(endpoints.jwks(), http.clone(), 30),
    )
    .expect("validator");
    let vt_low = validator.validate(&raw_jwt).await.expect("low validate");
    let low_auth = AuthClient::new(
        cfg.clone(),
        OidcEndpoints::new(&cfg),
        http.clone(),
        JwtValidator::new(
            &cfg,
            &endpoints,
            JwksStore::new(endpoints.jwks(), http.clone(), 30),
        )
        .expect("validator"),
    )
    .expect("low-level auth");

    // ── 오류 — 실제 실패 호출에서 얻는다.
    let bad_cfg = KeycloakConfig::new(server.uri(), "bad", CLIENT_ID)
        .expect("config")
        .with_client_secret(SECRET);
    let bad = KeycloakClient::new(bad_cfg.clone()).expect("bad client");
    errors.push(fail_as!(
        "client_credentials_token 401",
        bad.auth().client_credentials_token().await,
        KeycloakError::Auth { .. }
    ));
    errors.push(fail_as!(
        "refresh 401",
        bad.auth().refresh(REFRESH).await,
        KeycloakError::Auth { .. }
    ));
    errors.push(fail_as!(
        "provider access_token 401",
        ClientCredentialsTokenProvider::new(bad_cfg, http.clone())
            .access_token()
            .await,
        KeycloakError::Auth { .. }
    ));
    errors.push(fail_as!(
        "validate garbage",
        auth.validate(GARBAGE).await,
        KeycloakError::TokenValidation(_)
    ));
    errors.push(fail_as!(
        "exchange_code nonce mismatch",
        auth.exchange_code("code", &ar.code_verifier, Some("other-nonce"))
            .await,
        KeycloakError::Auth { .. }
    ));
    errors.push(fail_as!(
        "logout 401",
        auth.logout(REFRESH).await,
        KeycloakError::Auth { .. }
    ));
    errors.push(fail_as!(
        "invalid redirect_uri",
        auth.create_authorization_request_with_redirect("not a url"),
        KeycloakError::Config(_)
    ));
    errors.push(fail_as!(
        "config missing server_url",
        KeycloakConfig::new("", REALM, CLIENT_ID),
        KeycloakError::Config(_)
    ));
    errors.push(fail_as!(
        "client unsupported algorithm",
        KeycloakClient::new(
            cfg.clone()
                .with_signature_algorithms(vec!["NOPE999".to_string()])
        ),
        KeycloakError::Config(_)
    ));
    // 도달 불가 서버 — 동시에 부른다(윈도에서 거부된 연결은 한 번에 수 초가 걸린다).
    let down_cfg = KeycloakConfig::new("http://127.0.0.1:1", REALM, CLIENT_ID)
        .expect("config")
        .with_client_secret(SECRET);
    let down = KeycloakClient::new(down_cfg.clone()).expect("down client");
    let down_provider = ClientCredentialsTokenProvider::new(down_cfg, http.clone());
    let (d_introspect, d_logout, d_cc, d_provider, d_admin) = tokio::join!(
        down.auth().introspect(ACCESS),
        down.auth().logout(REFRESH),
        down.auth().client_credentials_token(),
        down_provider.access_token(),
        down.admin().get_user("u"),
    );
    errors.push(fail_as!(
        "introspect unreachable",
        d_introspect,
        KeycloakError::Transport(_)
    ));
    errors.push(fail_as!(
        "logout unreachable",
        d_logout,
        KeycloakError::Transport(_)
    ));
    errors.push(fail_as!(
        "client_credentials_token unreachable",
        d_cc,
        KeycloakError::Transport(_)
    ));
    errors.push(fail_as!(
        "provider access_token unreachable",
        d_provider,
        KeycloakError::Transport(_)
    ));
    // admin 은 토큰을 못 얻으면 공급자의 오류 그대로다 — 연결 실패는 `Transport`(전에는 `Admin(Other { status: 401 })`).
    errors.push(fail_as!(
        "admin get_user unreachable",
        d_admin,
        KeycloakError::Transport(_)
    ));

    // ── ⚠️ 흐름 검사 — 카나리아가 실제로 뿌리에 흘렀는가. 안 흘렀으면 누출 검사는 없는 것을 찾으며 통과한다.
    let basic = STANDARD.encode(format!("{CLIENT_ID}:{SECRET}"));
    let reqs = server.received_requests().await.expect("recording");
    let flow = [
        (
            "config.client_secret",
            cfg.client_secret.as_deref() == Some(SECRET),
        ),
        ("client_credentials.access_token", cc.access_token == ACCESS),
        (
            "client_credentials.refresh_token",
            cc.refresh_token.as_deref() == Some(REFRESH),
        ),
        (
            "client_credentials.id_token",
            cc.id_token.as_deref() == Some(id_jwt.as_str()),
        ),
        ("refresh.access_token", refreshed.access_token == ACCESS),
        (
            "exchange_code.id_token",
            exchanged.id_token.as_deref() == Some(id_jwt.as_str()),
        ),
        ("provider.access_token", provided == ACCESS),
        (
            "authorization_request.code_verifier",
            ar.code_verifier.len() >= 43 && ar2.code_verifier.len() >= 43,
        ),
        (
            "introspect.username",
            introspection.active && introspection.username.as_deref() == Some("svc"),
        ),
        (
            "validate.subject",
            vt.subject == "u1" && vt_low.subject == "u1",
        ),
        ("jwks.get_key", jwk.common.key_id.as_deref() == Some("k1")),
        // 기본 경로·주입 경로 admin 의 캐시가 실제로 카나리아 토큰을 쥐었다 — 그 토큰이 Bearer 로 나갔다.
        (
            "default admin cached token",
            bearer_seen(&reqs, &format!("/admin/realms/{REALM}/roles/forbidden")),
        ),
        (
            // users/missing 은 기본 경로와 주입 경로가 한 번씩 친다 — 둘 다 카나리아 Bearer 여야 2 다.
            "default+injected admin cached token (users/missing x2)",
            reqs.iter()
                .filter(|r| r.url.path() == format!("/admin/realms/{REALM}/users/missing"))
                .filter(|r| {
                    r.headers.get("authorization").and_then(|v| v.to_str().ok())
                        == Some(format!("Bearer {ACCESS}").as_str())
                })
                .count()
                == 2,
        ),
        // 비밀번호·시크릿이 실패한 요청에 실제로 실렸다 — 오류가 요청을 품었다면 여기서 샜을 것이다.
        (
            "admin create_user carried password",
            reqs.iter().any(|r| {
                r.url.path() == format!("/admin/realms/{REALM}/users")
                    && String::from_utf8_lossy(&r.body).contains(PASSWORD)
            }),
        ),
        (
            "401 token request carried basic secret",
            reqs.iter().any(|r| {
                r.url.path() == "/realms/bad/protocol/openid-connect/token"
                    && r.headers.get("authorization").and_then(|v| v.to_str().ok())
                        == Some(format!("Basic {basic}").as_str())
            }),
        ),
    ];
    let dry: Vec<_> = flow.iter().filter(|(_, ok)| !ok).map(|(n, _)| *n).collect();
    assert!(
        dry.is_empty(),
        "카나리아가 뿌리에 안 흘렀다 — 가짜 IdP 응답이나 매핑이 바뀌었다: {dry:?}"
    );

    Fixture {
        canaries: vec![
            ("SECRET", SECRET.to_string()),
            ("BASIC", basic),
            ("ACCESS", ACCESS.to_string()),
            ("REFRESH", REFRESH.to_string()),
            ("ID", id_jwt),
            ("JWT", raw_jwt),
            ("GARBAGE", GARBAGE.to_string()),
            ("PASSWORD", PASSWORD.to_string()),
            ("TLS_IDENTITY", TLS_IDENTITY.to_string()),
            ("TLS_ROOTS", TLS_ROOTS.to_string()),
            ("PKJWT_PEM", pkjwt_body),
            ("PKJWT_SMALL_PEM", small_body),
            ("VERIFIER", ar.code_verifier.clone()),
            ("VERIFIER2", ar2.code_verifier.clone()),
        ],
        builder: KeycloakClient::builder(cfg.clone())
            .frontend_url("https://kc-public.example")
            .tls_root_certificates_pem(TLS_ROOTS)
            .tls_identity_pem(TLS_IDENTITY)
            .client_authentication(ClientAuthentication::TlsClientAuth),
        client_authentication: ClientAuthentication::TlsClientAuth,
        pkjwt_authentication: ClientAuthentication::PrivateKeyJwt(private_key_jwt.clone()),
        private_key_jwt,
        cfg,
        client,
        injected,
        provider,
        low_auth,
        validator,
        jwks,
        endpoints,
        tokens: vec![
            ("client_credentials_token", cc),
            ("refresh", refreshed),
            ("exchange_code", exchanged),
        ],
        requests: vec![
            ("create_authorization_request", ar),
            ("create_authorization_request_with_redirect", ar2),
        ],
        introspection,
        validated: vec![
            ("AuthClient::validate", vt),
            ("JwtValidator::validate", vt_low),
        ],
        errors,
    }
}

// ── 걷기 ─────────────────────────────────────────────────────────────────────────────────

/// 걷기가 아는 SDK 값. ⚠️ 새 SDK 타입이 생기면 아래 대조가 여기 변형을 더하라고 요구한다.
#[derive(Clone, Copy)]
enum Node<'a> {
    Config(&'a KeycloakConfig),
    Tokens(&'a TokenSet),
    Validated(&'a ValidatedToken),
    Introspection(&'a IntrospectionResult),
    AuthRequest(&'a AuthorizationRequest),
    Error(&'a KeycloakError),
    AdminError(&'a AdminError),
    Client(&'a KeycloakClient),
    Builder(&'a KeycloakClientBuilder),
    ClientAuth(&'a ClientAuthentication),
    PrivateKeyJwt(&'a PrivateKeyJwt),
    Auth(&'a AuthClient),
    Admin(&'a AdminClient),
    Provider(&'a ClientCredentialsTokenProvider),
    Validator(&'a JwtValidator),
    Jwks(&'a JwksStore),
    Endpoints(&'a OidcEndpoints),
}

fn roots(fx: &Fixture) -> Vec<(String, Node<'_>)> {
    let mut out: Vec<(String, Node<'_>)> = vec![
        ("KeycloakConfig::new".into(), Node::Config(&fx.cfg)),
        ("KeycloakClient::new".into(), Node::Client(&fx.client)),
        ("KeycloakClient::builder".into(), Node::Builder(&fx.builder)),
        (
            "ClientAuthentication::TlsClientAuth".into(),
            Node::ClientAuth(&fx.client_authentication),
        ),
        (
            "ClientAuthentication::PrivateKeyJwt".into(),
            Node::ClientAuth(&fx.pkjwt_authentication),
        ),
        (
            "PrivateKeyJwt::new".into(),
            Node::PrivateKeyJwt(&fx.private_key_jwt),
        ),
        (
            "AdminClient::new (injected)".into(),
            Node::Admin(&fx.injected),
        ),
        (
            "ClientCredentialsTokenProvider::new".into(),
            Node::Provider(&fx.provider),
        ),
        (
            "AuthClient::new (low-level)".into(),
            Node::Auth(&fx.low_auth),
        ),
        ("JwtValidator::new".into(), Node::Validator(&fx.validator)),
        ("JwksStore::new".into(), Node::Jwks(&fx.jwks)),
        ("OidcEndpoints::new".into(), Node::Endpoints(&fx.endpoints)),
        ("introspect".into(), Node::Introspection(&fx.introspection)),
    ];
    out.extend(
        fx.tokens
            .iter()
            .map(|(n, v)| (n.to_string(), Node::Tokens(v))),
    );
    out.extend(
        fx.requests
            .iter()
            .map(|(n, v)| (n.to_string(), Node::AuthRequest(v))),
    );
    out.extend(
        fx.validated
            .iter()
            .map(|(n, v)| (n.to_string(), Node::Validated(v))),
    );
    out.extend(
        fx.errors
            .iter()
            .map(|(n, v)| (n.to_string(), Node::Error(v))),
    );
    out
}

/// 공개 접근자로 닿는 SDK 하위 값. 비공개 필드는 소비자가 못 꺼내고, 찍힌다면 그 소유 타입의 `Debug`
/// 로만 찍히므로 소유 타입을 찍는 것이 곧 그 필드를 찍는 것이다.
fn children(node: Node<'_>) -> Vec<(&'static str, Node<'_>)> {
    match node {
        Node::Error(KeycloakError::Admin(inner)) => vec![(".Admin.0", Node::AdminError(inner))],
        Node::Client(c) => vec![
            (".auth()", Node::Auth(c.auth())),
            (".admin()", Node::Admin(c.admin())),
        ],
        Node::ClientAuth(ClientAuthentication::PrivateKeyJwt(k)) => {
            vec![(".0", Node::PrivateKeyJwt(k))]
        }
        _ => Vec::new(),
    }
}

#[derive(Default)]
struct Walker {
    canaries: Vec<(&'static str, String)>,
    /// 카나리아마다 **그 카나리아에만 있는** 8자 조각(부분 노출 판정용).
    partial: Vec<BTreeSet<String>>,
    /// 짧은 타입 이름 → 컴파일러가 허락한 바닥 (Debug, Display).
    rendered: BTreeMap<String, (bool, bool)>,
    /// 걷기가 닿았지만 컴파일러가 바닥이 없다고 한 타입.
    floorless: BTreeSet<String>,
    leaks: Vec<String>,
    known_seen: BTreeSet<String>,
    shape_errors: Vec<String>,
    /// 짧은 타입 이름 → `{:?}` 출력의 첫 식별자(열거형이면 변형 이름). 변형 대조에 쓴다.
    variants: BTreeMap<String, BTreeSet<String>>,
}

/// ⚠️ 짧은 이름으로 대조한다 — 그래서 `scan` 이 같은 짧은 이름의 두 선언을 판독 불가로 떨어뜨린다.
fn short_name(type_name: &str) -> String {
    let base = type_name.split('<').next().unwrap_or(type_name);
    base.rsplit("::").next().unwrap_or(base).to_string()
}

/// 부분 노출 창. 원문이 아니라 **어느 8자 조각**이든 찍히면 누출이다(앞·뒤·가운데 부분 마스킹).
/// ⚠️ 8자 미만(예: 앞 4자만 보이기)은 우연 일치와 구분할 수 없어 여기서 보지 않는다.
const WINDOW: usize = 8;

/// 카나리아마다 그 카나리아에만 있는 8자 조각. ⚠️ 둘 이상이 공유하는 조각(`-CANARY-DUMP`·JWT 머리
/// `eyJ0eXAi…`)은 빼야 한다 — 안 빼면 ACCESS 하나가 새도 SECRET·REFRESH… 가 「부분」으로 함께 잡혀
/// 어느 비밀이 샜는지 가를 수 없다(실측: 변이 (a) 가 다섯 카나리아를 보고했다). 원문 판정과는 무관하다.
fn unique_windows(canaries: &[(&'static str, String)]) -> Vec<BTreeSet<String>> {
    let windows = |v: &str| -> BTreeSet<String> {
        v.as_bytes()
            .windows(WINDOW)
            .filter_map(|w| std::str::from_utf8(w).ok())
            .map(str::to_string)
            .collect()
    };
    let all: Vec<BTreeSet<String>> = canaries.iter().map(|(_, v)| windows(v)).collect();
    all.iter()
        .map(|mine| {
            mine.iter()
                .filter(|w| all.iter().filter(|o| o.contains(*w)).count() == 1)
                .cloned()
                .collect()
        })
        .collect()
}

/// `{:?}` 출력의 첫 식별자 — derive(Debug) 열거형이면 변형 이름이다.
fn leading_ident(out: &str) -> String {
    out.chars().take_while(|c| is_ident_char(*c)).collect()
}

impl Walker {
    fn new(canaries: Vec<(&'static str, String)>) -> Self {
        Self {
            partial: unique_windows(&canaries),
            canaries,
            ..Self::default()
        }
    }

    fn visit(&mut self, root: &str, path: &str, node: Node<'_>, depth: usize) {
        assert!(depth < 8, "{path}: 걷기가 8단을 넘었다 — 순환이다");
        let (ty, dbg, disp) = match node {
            Node::Config(v) => floors!(v),
            Node::Tokens(v) => floors!(v),
            Node::Validated(v) => floors!(v),
            Node::Introspection(v) => floors!(v),
            Node::AuthRequest(v) => floors!(v),
            Node::Error(v) => floors!(v),
            Node::AdminError(v) => floors!(v),
            Node::Client(v) => floors!(v),
            Node::Builder(v) => floors!(v),
            Node::ClientAuth(v) => floors!(v),
            Node::PrivateKeyJwt(v) => floors!(v),
            Node::Auth(v) => floors!(v),
            Node::Admin(v) => floors!(v),
            Node::Provider(v) => floors!(v),
            Node::Validator(v) => floors!(v),
            Node::Jwks(v) => floors!(v),
            Node::Endpoints(v) => floors!(v),
        };
        self.record(root, path, ty, dbg, disp);
        if let Node::Error(e) = node {
            // 오류의 source() 사슬 — 타입을 모르는 `dyn Error` 로도 찍어 본다.
            let mut src = std::error::Error::source(e);
            let mut n = 0;
            while let Some(s) = src {
                n += 1;
                let p = format!("{path}.source()#{n}");
                let outs = [
                    ("{}", format!("{s}")),
                    ("{:#}", format!("{s:#}")),
                    ("{:?}", format!("{s:?}")),
                    ("{:#?}", format!("{s:#?}")),
                ];
                for (how, out) in outs {
                    self.check(root, &p, "dyn Error", how, &out);
                }
                src = s.source();
            }
        }
        for (step, child) in children(node) {
            self.visit(root, &format!("{path}{step}"), child, depth + 1);
        }
    }

    fn record(
        &mut self,
        root: &str,
        path: &str,
        type_name: &str,
        dbg: Option<[String; 2]>,
        disp: Option<[String; 2]>,
    ) {
        let ty = short_name(type_name);
        let floors = (dbg.is_some(), disp.is_some());
        if floors == (false, false) {
            self.floorless.insert(ty);
            return;
        }
        if let Some(prev) = self.rendered.insert(ty.clone(), floors)
            && prev != floors
        {
            self.shape_errors.push(format!(
                "{ty}: 같은 타입의 바닥이 뿌리마다 다르다 {prev:?} → {floors:?}"
            ));
        }
        if let Some([plain, _]) = &dbg {
            self.variants
                .entry(ty.clone())
                .or_default()
                .insert(leading_ident(plain));
        }
        let outs = dbg
            .into_iter()
            .flat_map(|[a, b]| [("{:?}", a), ("{:#?}", b)])
            .chain(disp.into_iter().flat_map(|[a, b]| [("{}", a), ("{:#}", b)]));
        for (how, out) in outs {
            self.check(root, path, &ty, how, &out);
        }
    }

    fn check(&mut self, root: &str, path: &str, ty: &str, how: &str, out: &str) {
        let hits: Vec<(&'static str, &'static str)> = self
            .canaries
            .iter()
            .zip(&self.partial)
            .filter_map(|((name, value), windows)| {
                if out.contains(value.as_str()) {
                    Some((*name, "원문"))
                } else if windows.iter().any(|w| out.contains(w.as_str())) {
                    Some((*name, "부분"))
                } else {
                    None
                }
            })
            .collect();
        for (name, kind) in hits {
            let key = format!("{root}|{name}");
            if KNOWN_LEAKS.iter().any(|(k, _)| *k == key) {
                self.known_seen.insert(key);
                continue;
            }
            self.leaks.push(format!(
                "{path} [{ty}] {how}: 비밀 {name} 이(가) {kind}으로 찍혔다"
            ));
        }
    }
}

// ── 소스 파생 ───────────────────────────────────────────────────────────────────────────
// 판독기(선언·바닥·변형·재노출)는 `source_scan` 모듈이 소유한다 — `hostile_path_matrix.rs` 가 같은 판독기로
// 공개 fn 을 파생하므로 둘이 한 사본을 쓴다(판독기를 둘로 만들지 않는다).

// ── 대조 ─────────────────────────────────────────────────────────────────────────────────

/// 바닥 있는 선언 = 걷기가 찍은 타입 ∪ EXEMPT. 판독기 자기검사(소스 바닥 = 컴파일러 바닥)도 여기서 한다.
fn reconcile_floored(w: &Walker, sc: &Scan) -> Vec<String> {
    let exempt: BTreeMap<&str, &str> = EXEMPT.iter().copied().collect();
    let mut out = Vec::new();
    for (name, d) in sc.decls.iter().filter(|(_, d)| d.debug || d.display) {
        match (w.rendered.get(name), exempt.get(name.as_str())) {
            (Some(_), Some(reason)) => out.push(format!(
                "{name}: 걷기에 닿는데 면제 표에도 있다 — 면제를 지워라({reason})"
            )),
            (None, None) => out.push(format!(
                "{name} ({}): 바닥(Debug {}, Display {})이 있는데 공개 API 뿌리에서 찍히지 않았다 — 그 타입을 내는 경로를 뿌리와 Node 에 더하거나, 이유와 함께 EXEMPT 에 적어라",
                d.file, d.debug, d.display
            )),
            (Some(&(cd, cs)), None) if (cd, cs) != (d.debug, d.display) => out.push(format!(
                "{name}: 소스 파생 바닥 (Debug {}, Display {}) ≠ 컴파일러 (Debug {cd}, Display {cs}) — 판독기가 틀렸다",
                d.debug, d.display
            )),
            _ => {}
        }
    }
    for (name, _) in EXEMPT {
        if !sc.decls.contains_key(*name) {
            out.push(format!(
                "{name}: EXEMPT 에 있지만 선언이 없다 — 낡은 면제다"
            ));
        }
    }
    out
}

/// 열거형은 **변형마다** 바닥 출력이 다르다(메시지·페이로드). 타입이 한 번 찍혔다고 새 변형 —
/// 예: 응답 본문을 품은 `KeycloakError::Http { body }` — 이 찍힌 것이 아니므로 변형 단위로 대조한다.
fn reconcile_variants(w: &Walker, sc: &Scan) -> Vec<String> {
    let exempt: BTreeMap<&str, &str> = EXEMPT_VARIANTS.iter().copied().collect();
    let mut out = Vec::new();
    let mut declared = BTreeSet::new();
    let enums = sc
        .decls
        .iter()
        .filter(|(_, d)| (d.debug || d.display) && !d.variants.is_empty());
    for (name, d) in enums {
        let seen = w.variants.get(name);
        for v in &d.variants {
            let key = format!("{name}::{v}");
            let reached = seen.is_some_and(|s| s.contains(v));
            match (reached, exempt.get(key.as_str())) {
                (true, Some(reason)) => out.push(format!(
                    "{key}: 걷기에 닿는데 EXEMPT_VARIANTS 에도 있다 — 면제를 지워라({reason})"
                )),
                (false, None) => out.push(format!(
                    "{key} ({}): 이 변형을 내는 공개 API 뿌리가 없다 — 실패 호출을 뿌리에 더하거나 이유와 함께 EXEMPT_VARIANTS 에 적어라",
                    d.file
                )),
                _ => {}
            }
            declared.insert(key);
        }
        // 판독기 자기검사 — `{:?}` 의 첫 식별자는 선언된 변형이어야 한다.
        for v in seen.into_iter().flatten() {
            if !d.variants.contains(v) {
                out.push(format!(
                    "{name}: {{:?}} 의 첫 식별자 {v} 가 선언된 변형이 아니다 — 판독기가 틀렸거나 Debug 가 손 impl 이다"
                ));
            }
        }
    }
    for (key, _) in EXEMPT_VARIANTS {
        if !declared.contains(*key) {
            out.push(format!(
                "{key}: EXEMPT_VARIANTS 에 있지만 선언이 없다 — 낡은 면제다"
            ));
        }
    }
    out
}

/// 바닥 없는 공개 선언 = 프로브 표. 비공개·무바닥 선언(`Gate` 등)은 소비자가 이름 붙일 수도 찍을
/// 수도 없으므로 파생 규칙으로 빠진다.
fn reconcile_floorless(w: &Walker, sc: &Scan) -> Vec<String> {
    let mut out = Vec::new();
    // 프로브 대조군 — 프로브가 늘 「없음」을 내면 아래 「바닥 없음」 단언은 공허하다.
    let control = [probe!(TokenSet), probe!(KeycloakError)];
    if control.map(|(_, d, s)| (d, s)) != [(true, false), (true, true)] {
        out.push(format!(
            "autoref 프로브가 바닥 있는 타입을 못 알아본다 {control:?} — 「바닥 없음」 단언이 공허하다"
        ));
    }
    let floorless_public: BTreeSet<&str> = sc
        .decls
        .iter()
        .filter(|(_, d)| d.public && !d.debug && !d.display)
        .map(|(n, _)| n.as_str())
        .collect();
    let probes = floorless_probes();
    let probed: BTreeSet<String> = probes.iter().map(|(t, _, _)| short_name(t)).collect();
    for (t, has_debug, has_display) in probes.iter().chain(foreign_probes().iter()) {
        if *has_debug || *has_display {
            out.push(format!(
                "{t}: 바닥이 생겼다(Debug {has_debug}, Display {has_display}) — 비밀을 쥔 파사드는 기본 표현이 없어야 한다. 넣으려면 마스킹하는 손 impl 로 쓰고 걷기에 뿌리를 더하라"
            ));
        }
    }
    for name in &floorless_public {
        if !probed.contains(*name) {
            out.push(format!(
                "{name}: 바닥 없는 공개 선언인데 프로브 표에 없다 — floorless_probes() 에 한 줄 더하라"
            ));
        }
    }
    for name in &probed {
        if !floorless_public.contains(name.as_str()) {
            out.push(format!(
                "{name}: 프로브 표에 있지만 바닥 없는 공개 선언이 아니다 — 없어졌거나 바닥이 생겼다(낡은 항목)"
            ));
        }
    }
    for facade in [
        "AuthClient",
        "KeycloakClient",
        "AdminClient",
        "ClientCredentialsTokenProvider",
    ] {
        // 닿음 = 무바닥으로 닿았거나(정상) 바닥을 얻어 찍혔거나(위 프로브 단언이 따로 잡는다).
        if !w.floorless.contains(facade) && !w.rendered.contains_key(facade) {
            out.push(format!(
                "{facade}: 걷기가 이 파사드에 닿지 않았다 — 뿌리가 빠졌다"
            ));
        }
    }
    out
}

/// §4(b) foreign 재노출 — 면제 표와 정확히 같아야 하고, 걷기가 찍어서는 안 된다.
fn reconcile_foreign(w: &Walker, sc: &Scan) -> Vec<String> {
    let exempt: BTreeMap<&str, &str> = FOREIGN_EXEMPT.iter().copied().collect();
    let mut out = Vec::new();
    for (name, from) in &sc.foreign_reexports {
        if !exempt.contains_key(name.as_str()) {
            out.push(format!(
                "{name} (= {from}): 루트가 재노출하는 foreign 타입인데 FOREIGN_EXEMPT 에 없다 — 비밀을 쥘 수 있는지 보고 이유를 적어라"
            ));
        }
        if w.rendered.contains_key(name) {
            out.push(format!("{name}: foreign 면제 타입인데 걷기가 찍었다"));
        }
    }
    for (name, _) in FOREIGN_EXEMPT {
        if !sc.foreign_reexports.contains_key(*name) {
            out.push(format!(
                "{name}: FOREIGN_EXEMPT 에 있지만 재노출이 없다 — 낡은 면제다"
            ));
        }
    }
    out
}

/// (4) 비밀 이름 필드 = 표. 판독기가 모은 필드 중 비밀 이름인 것과 [`secret_fields`] 가 하나씩 맞고, 증명은 참이어야 한다.
fn reconcile_secret_fields(fx: &Fixture, sc: &Scan) -> Vec<String> {
    let table = secret_fields();
    let declared: BTreeSet<String> = sc
        .fields
        .iter()
        .filter(|f| secret_named(&f.name))
        .map(|f| f.key())
        .collect();
    let listed: BTreeSet<&str> = table.iter().map(|(k, _)| *k).collect();
    let mut out = Vec::new();
    for key in &declared {
        if !listed.contains(key.as_str()) {
            out.push(format!(
                "{key}: 비밀 이름 필드인데 secret_fields() 에 없다 — 도달한 뿌리에서 공개 접근자로 읽어 비어 있지 않음을 \
                 보이는 증명을 더하거나, 이유와 함께 면제하라"
            ));
        }
    }
    let mut only_empty = Vec::new();
    for (key, verdict) in &table {
        let reason = match verdict {
            SecretField::Proof(_) => "증명",
            SecretField::Exempt(reason) => reason,
        };
        if !declared.contains(*key) {
            out.push(format!(
                "secret_fields()[{key}]: 낡은 항목이다 — 판독기가 그런 비밀 이름 필드를 더는 모으지 않는다({reason})"
            ));
        } else if reason.trim().is_empty() {
            out.push(format!(
                "secret_fields()[{key}]: 이유 없는 면제다 — 이유를 적거나 증명으로 바꿔라"
            ));
        } else if let SecretField::Proof(proof) = verdict
            && !proof(fx)
        {
            only_empty.push(format!(
                "{key}: secret-named but every reached instance holds an empty value — fill it from a root with a \
                 canary, or exempt it with a reason"
            ));
        }
    }
    if !only_empty.is_empty() {
        out.push(only_empty.join("\n"));
    }
    out
}

// ── 시험 ─────────────────────────────────────────────────────────────────────────────────

#[tokio::test]
async fn reachable_objects_do_not_render_secrets() {
    let fx = fixture().await;
    let mut w = Walker::new(fx.canaries.clone());
    // 부분 노출 판정이 공허하지 않은가 — 고유 조각이 없는 카나리아는 원문으로만 잡힌다.
    let blind: Vec<_> = (w.canaries.iter().zip(&w.partial))
        .filter(|(_, windows)| windows.is_empty())
        .map(|((name, _), _)| *name)
        .collect();
    assert!(
        blind.is_empty(),
        "그 카나리아에만 있는 8자 조각이 없다 — 부분 노출을 못 본다: {blind:?}"
    );
    for (name, node) in roots(&fx) {
        w.visit(&name, &name, node, 0);
    }

    // (1) 누출
    assert!(
        w.leaks.is_empty(),
        "기본 표현이 비밀을 찍는다:\n{}",
        w.leaks.join("\n")
    );
    let stale: Vec<_> = KNOWN_LEAKS
        .iter()
        .filter(|(k, _)| !w.known_seen.contains(*k))
        .map(|(k, _)| *k)
        .collect();
    assert!(
        stale.is_empty(),
        "알려진 누출이 더 안 난다 — 고쳐졌으면 KNOWN_LEAKS 와 등록부 항목을 함께 닫아라: {stale:?}"
    );
    assert!(w.shape_errors.is_empty(), "{}", w.shape_errors.join("\n"));

    // (2) 대조 — 선언은 트리에서 파생한다.
    let mut files = Vec::new();
    read_sources(
        &Path::new(env!("CARGO_MANIFEST_DIR")).join("src"),
        &mut files,
    );
    let sc = scan(&files);
    let floored = sc.decls.values().filter(|d| d.debug || d.display).count();
    assert!(
        sc.decls.len() >= 10 && floored >= 5,
        "src 파생이 선언을 거의 못 찾았다(선언 {} · 바닥 {floored}) — 파생이 공허하다",
        sc.decls.len()
    );
    let mut problems = sc.unreadable.clone();
    problems.extend(reconcile_floored(&w, &sc));
    problems.extend(reconcile_variants(&w, &sc));
    problems.extend(reconcile_floorless(&w, &sc));
    problems.extend(reconcile_foreign(&w, &sc));
    problems.extend(reconcile_secret_fields(&fx, &sc));
    assert!(problems.is_empty(), "{}", problems.join("\n"));
    let secret_keys: Vec<String> = sc
        .fields
        .iter()
        .filter(|f| secret_named(&f.name))
        .map(|f| f.key())
        .collect();
    assert!(
        sc.fields.len() >= 20 && !secret_keys.is_empty(),
        "필드 판독이 거의 못 모았다(필드 {} · 비밀 이름 {}) — 대조가 공허하다",
        sc.fields.len(),
        secret_keys.len()
    );
    eprintln!("필드 {} · 비밀 이름 필드 {secret_keys:?}", sc.fields.len());
    eprintln!(
        "선언 {} · 바닥 {floored} → 찍음 {:?} · 변형 {:?} · 걷기가 닿은 무바닥 {:?} · foreign 재노출 {} · 카나리아 {}",
        sc.decls.len(),
        w.rendered.keys().collect::<Vec<_>>(),
        sc.decls
            .iter()
            .filter(|(_, d)| !d.variants.is_empty())
            .map(|(n, d)| format!("{n}{:?}", d.variants))
            .collect::<Vec<_>>(),
        w.floorless,
        sc.foreign_reexports.len(),
        fx.canaries.len(),
    );
}

/// 판독기가 기대는 모양 — 문자열 속 가짜 선언·중괄호, cfg(test) 모듈, 인자 위치 `impl Trait`,
/// thiserror derive, `pub(crate)`, 열거형 변형, foreign/로컬 재노출 구분, 같은 짧은 이름.
#[test]
fn scanner_reads_the_shapes_the_reconcile_relies_on() {
    let src = r##"
        //! #[derive(Debug)] pub struct InDocComment;
        #[derive(Clone, Debug)]
        pub struct A { x: u8 }
        pub struct B;
        impl std::fmt::Display for B {
            fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { write!(f, "{{") }
        }
        #[derive(Debug, thiserror::Error)]
        #[non_exhaustive]
        pub(crate) enum C { #[error("c {0}")] X(String) }
        struct D<'a> { s: &'a str }
        impl<'a> From<&'a str> for D<'a> { fn from(s: &'a str) -> Self { D { s } } }
        fn f(x: impl Into<String>) -> char {
            let _ = "struct Fake {";
            let _ = r#"impl Debug for D { "#;
            let _ = b'{';
            let _ = '\'';
            '{'
        }
        #[cfg(test)]
        mod tests { #[derive(Debug)] pub struct E; impl std::fmt::Debug for D<'_> {} }
        pub mod types { pub use keycloak::types::{UserRepresentation as U, RealmRepresentation}; }
        pub use admin::AdminClient;
        pub use reqwest;
        pub struct G<T: Clone>(T);
        impl<T: Clone + fmt::Debug> fmt::Debug for G<T> where T: Send { }
        #[derive(Debug)]
        pub enum V {
            #[doc = "x"]
            Plain,
            Tuple(Vec<u8>, String),
            Struct { a: std::collections::HashMap<u8, u8> },
        }
    "##;
    let sc = scan(&[("lib".into(), src.into()), ("admin".into(), String::new())]);
    let got: BTreeMap<&str, (bool, bool, bool)> = sc
        .decls
        .iter()
        .map(|(n, d)| (n.as_str(), (d.public, d.debug, d.display)))
        .collect();
    let want: BTreeMap<&str, (bool, bool, bool)> = [
        ("A", (true, true, false)),
        ("B", (true, false, true)),
        ("C", (false, true, true)),
        ("D", (false, false, false)),
        ("G", (true, true, false)),
        ("V", (true, true, false)),
    ]
    .into_iter()
    .collect();
    assert_eq!(got, want);
    assert_eq!(sc.decls["C"].variants, ["X"]);
    assert_eq!(sc.decls["V"].variants, ["Plain", "Tuple", "Struct"]);
    let foreign: Vec<&str> = sc.foreign_reexports.keys().map(String::as_str).collect();
    assert_eq!(foreign, ["RealmRepresentation", "U"]);
    assert!(sc.unreadable.is_empty(), "{:?}", sc.unreadable);

    // 같은 짧은 이름 둘은 판독 불가로 떨어진다 — 하나가 찍힌 것으로 다른 하나가 통과하지 않게.
    let dup = scan(&[
        ("a".into(), "pub struct Same;".into()),
        ("b".into(), "#[derive(Debug)] pub struct Same;".into()),
    ]);
    assert_eq!(dup.unreadable.len(), 1, "{:?}", dup.unreadable);

    // (4) 이름 있는 필드 — 위 조각: A.x · D.s · V::Struct.a(튜플 G · 변형 Tuple · cfg(test) 의 E 는 이름이 없거나 빠진다).
    let fields: Vec<String> = sc.fields.iter().map(|f| f.key()).collect();
    assert_eq!(fields, ["A.x", "D.s", "V::Struct.a"]);
}

/// (4) 필드 판독이 기대는 모양 — 제네릭 · `where` 절 · 필드 속성 · `pub(crate)` · 꺾쇠 안 쉼표 · fn 포인터 타입 · 튜플 ·
/// 단위 · 열거형 구조체 변형 · fn 몸통 안의 지역 구조체 · cfg(test) 모듈.
#[test]
fn scanner_reads_named_fields() {
    let src = r##"
        pub struct S<'a, T> where T: Into<String> {
            #[serde(rename = "x")]
            pub client_secret: Option<String>,
            pub(crate) map: std::collections::HashMap<String, Vec<u8>>,
            f: fn(u8, u8) -> u8,
            r: &'a str,
            t: T,
        }
        pub struct Tuple(pub String, u8);
        pub struct Unit;
        pub enum E { A, B(String), C { token: String, n: u8 } }
        fn body() { struct Local { keys: Vec<u8> } }
        #[cfg(test)]
        mod tests { struct Hidden { password: String } }
    "##;
    let sc = scan(&[("lib".into(), src.into())]);
    let got: Vec<String> = sc.fields.iter().map(|f| f.key()).collect();
    assert_eq!(
        got,
        [
            "S.client_secret",
            "S.map",
            "S.f",
            "S.r",
            "S.t",
            "E::C.token",
            "E::C.n",
            "Local.keys"
        ]
    );
}

/// (4) 비밀 이름 판정(규칙 1) — 낱말 경계 · 약어 묶음 · 끝 s · 낱말 전체만.
#[test]
fn secret_named_splits_whole_words() {
    for (name, want) in [
        ("client_secret", true),
        ("access_token", true),
        ("token_type", true),
        ("id_token", true),
        ("code_verifier", true),
        ("token_provider", true),
        ("keys", true),
        ("IDToken", true),
        ("apiKey", true),
        ("API_KEY", true),
        ("x$credentials", true),
        ("bearer-value", true),
        ("a.passphrase", true),
        ("passwd", true),
        ("private_keys", true),
        ("keycloak_url", false),
        ("Keycloak", false),
        ("oauth_error", false),
        ("jwks_uri", false),
        ("secretary", false),
        ("tokenizer", false),
        ("monkey", false),
    ] {
        assert_eq!(
            secret_named(name),
            want,
            "{name}: words {:?}",
            secret_words(name)
        );
    }
    assert_eq!(secret_words("IDToken"), ["id", "token"]);
}
