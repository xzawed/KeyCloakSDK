//! The one place that finishes a `reqwest::ClientBuilder` — [`crate::KeycloakClient`]'s own clients and the
//! `with_http_builder` constructors go through [`build`], so the redirect ban is not repeated at each of them.
//!
//! Kept apart from `client.rs` for the same reason as `client_builder.rs`: the unit coverage gate measures this file.

use crate::error::{KeycloakError, Result};
use keycloak::prelude::reqwest;

/// SDK 가 짓는 reqwest 의 응답 압축 — 어느 레인의 클라이언트인가.
#[derive(Clone, Copy)]
pub(crate) enum Decompress {
    /// auth · JWKS · 토큰 공급자(admin 의 부여 포함). 소비자 빌드가 압축 기능을 켜면 푼다 — 그 레인의 상한은 푼 바이트를
    /// 센다(`tests/gzip_consumer/tests/decoded_cap.rs`).
    AsBuilt,
    /// admin 레인(파사드 · `raw()`) — 기능이 통합돼도 **풀지 않는다**. admin 2xx 본문에는 상한이 없어(목록은 정당하게 크다)
    /// 켜진 gzip 이 65 KB 를 64 MiB 로 풀어 그대로 해석했다. `no_*` 는 기능이 없어도 있는 메서드다(reqwest 0.12 — 기능이
    /// 꺼져 있으면 아무것도 하지 않는다). 기본 머리 `Accept-Encoding: identity` 는 `raw()` 의 crate 요청에도 실린다(파사드는
    /// 요청마다 싣는다 — `AdminClient::send`). 그래도 온 gzip 2xx 는 날 바이트로 파사드의 엄격한 JSON 읽기에 닿아 `not json`
    /// 오류다(`tests/gzip_consumer/tests/admin_gzip_success_body.rs`).
    Never,
}

/// 리다이렉트를 끄고(SSRF — 다른 오리진의 307 · 308 은 본문을 다시 보낸다) 짓는다. ⚠️ 빌더가 실어 온 정책을 **덮는다** —
/// reqwest 는 마지막 설정이 이기므로 여기서, 짓기 직전에 건다. 나머지 설정(TLS · 타임아웃 · 프록시 · 머리)은 빌더의 것이다.
pub(crate) fn build(
    builder: reqwest::ClientBuilder,
    decompress: Decompress,
) -> Result<reqwest::Client> {
    let builder = builder.redirect(reqwest::redirect::Policy::none());
    let builder = match decompress {
        Decompress::AsBuilt => builder,
        Decompress::Never => builder
            .no_gzip()
            .no_brotli()
            .no_deflate()
            .no_zstd()
            .default_headers(reqwest::header::HeaderMap::from_iter([(
                reqwest::header::ACCEPT_ENCODING,
                reqwest::header::HeaderValue::from_static("identity"),
            )])),
    };
    builder.build().map_err(|e| {
        // reqwest 의 문구는 「builder error」뿐이고 까닭은 source 다 — 머리 값 · rustls 의 오류라 머리 값이나 키를
        // 인용하지 않는다(OS 인증서 저장소를 못 읽으면 그 경로는 실린다).
        let cause = std::error::Error::source(&e).map_or_else(String::new, |s| format!(": {s}"));
        KeycloakError::Config(format!("http client: {e}{cause}"))
    })
}
