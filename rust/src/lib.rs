//! Keycloak SDK for Rust — async OIDC auth + Admin REST.
#![forbid(unsafe_code)]
// 단위 시험은 폐기된 `new` 넷을 그대로 쓴다 — 2.0 까지 지원하는 생성자이고, 새 `with_http_builder` 가 그 위에 선다.
#![cfg_attr(test, allow(deprecated))]

pub mod admin;
pub mod auth;
pub mod client;
mod client_builder;
pub mod config;
pub mod error;
mod extra_params;
mod http_client;
pub mod jwks;
pub mod jwt;
pub mod oidc;
mod path_segment;
mod private_key_jwt;
mod redirect_uri;
pub mod token_provider;
pub mod tokens;

// re-exports 활성화는 각 타입 구현 후(Task 2~10)
pub use admin::AdminClient;
pub use auth::AuthClient;
pub use client::{KeycloakClient, KeycloakClientBuilder};
pub use config::{ClientAuthentication, KeycloakConfig, PrivateKeyJwt};
pub use error::{AdminError, KeycloakError};
pub use jwt::JwtValidator;
pub use oidc::OidcEndpoints;
pub use token_provider::{ClientCredentialsTokenProvider, TokenProvider};
pub use tokens::{AuthorizationRequest, IntrospectionResult, TokenSet, ValidatedToken};

// ── 하위 crate 타입 재노출 ──
// 공개 API가 실제로 받거나 돌려주는 foreign 타입만 재노출한다(§4(b) 문서화된 은닉성 예외).
// 이게 없으면 소비자가 `keycloak`/`reqwest`를 자기 Cargo.toml에 버전까지 맞춰 직접 추가해야만
// admin 파사드를 호출할 수 있다(공개 퀵스타트가 그대로는 컴파일되지 않는다).

/// The representation types that the admin facade exposes, unchanged, as its data model (a mirror of `keycloak::types`).
/// These are all seven that appear in admin.rs's public signatures.
pub mod types {
    pub use keycloak::types::{
        ClientRepresentation, CredentialRepresentation, GroupRepresentation, RealmRepresentation,
        RoleRepresentation, UserRepresentation, UserSessionRepresentation,
    };
}

// `AdminClient::raw()`의 반환 타입 `&KeycloakAdmin<SdkTokenSupplier>`를 이름 붙이는 데 필요한 둘
// (`KeycloakAdmin`은 foreign, `SdkTokenSupplier`는 우리 것이지만 루트에 없었다).
pub use admin::SdkTokenSupplier;
pub use keycloak::KeycloakAdmin;
// 저수준 주입 지점(`AdminClient`·`AuthClient`·`ClientCredentialsTokenProvider`·`JwksStore`)이 받는 HTTP 클라이언트의
// 빌더(`with_http_builder` — `reqwest::ClientBuilder`)와 완성품(폐기된 `new` — `reqwest::Client`). SDK가 실제로 쓰는
// crate를 그대로 재노출한다.
pub use reqwest;
// `raw()` 로 얻은 `KeycloakAdmin` 의 **모든** 메서드가 돌려주는 오류다. 루트의 `KeycloakError`
// 는 **우리 타입**이라 이름이 겹치므로 별칭으로 낸다 — 별칭이 없으면 `raw()` 소비자는 오류를
// 이름 붙일 수 없어 `keycloak` crate 를 자기 Cargo.toml 에 직접 넣어야 한다(재노출이 막으려던 그것).
pub use keycloak::KeycloakError as RawKeycloakError;
// `JwksStore::get_key()` 가 돌려주는 JWK. `jwks` 는 `pub mod` 이고 `JwksStore::new` 는 문서화된
// 저수준 주입 지점이라, 이 타입은 공개 표면에 실재한다(감사 실측 2026-09-22).
pub use jsonwebtoken::jwk::Jwk;
