//! OIDC endpoint assembly and the authorization request's scopes (no network).
use crate::config::KeycloakConfig;
use crate::error::Result;
use openidconnect::Scope;

/// The scopes the authorization request adds to the `openid` that openidconnect's `authorize_url` always puts first:
/// the configured values split on spaces, in order, without empty tokens or an exact `openid`, which would otherwise be
/// sent twice (`scope=openid+openid`). All nine SDKs send this same string. Only the authorization request —
/// client_credentials sends the configured scopes as they are.
// 등록부 rust-authz-scope-openid-duplicated · nonce-exchange-needs-openid-scope. auth.rs 는 커버리지 경계라 규칙은 여기
// 있고 auth.rs 는 한 줄로 부른다.
pub(crate) fn authorization_scopes(configured: &[String]) -> Vec<Scope> {
    configured
        .iter()
        .flat_map(|s| s.split(' '))
        .filter(|t| !t.is_empty() && *t != "openid")
        .map(|t| Scope::new(t.to_string()))
        .collect()
}

/// The realm's segment in its issuer — what Keycloak 26.6 writes after `{server}/realms/` in the discovery `issuer`
/// and the token `iss` (measured): every UTF-8 byte outside `A-Z a-z 0-9 - . _ ~ '` becomes `%XX`, uppercase hex.
/// The realm is a NAME — a pre-encoded `my%20realm` is encoded again. Not the admin path segment
/// (`path_segment::segment`): that one also encodes `'`, and admin paths stay as they are.
fn realm_issuer_segment(realm: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = String::with_capacity(realm.len());
    for &b in realm.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~' | b'\'') {
            out.push(char::from(b));
        } else {
            out.push('%');
            out.push(char::from(HEX[usize::from(b >> 4)]));
            out.push(char::from(HEX[usize::from(b & 0x0F)]));
        }
    }
    out
}

/// The realm's issuer and its OIDC endpoints. The issuer is `{server_url}/realms/{segment}` — or
/// `{frontend_url}/realms/{segment}` when built by [`Self::with_frontend_url`] — the segment being the realm's UTF-8
/// bytes with everything outside `A-Z a-z 0-9 - . _ ~ '` as uppercase `%XX`, the form Keycloak writes in `iss`. It is
/// the string the validator compares `iss` against. The authorization endpoint shares its base; the token,
/// introspection, end-session and JWKS endpoints always derive from `server_url`.
pub struct OidcEndpoints {
    // 뒤 채널 — `{server_url}/realms/{segment}`. SDK 가 요청을 보내는 엔드포인트 넷(토큰 · introspection · end-session ·
    // JWKS)이 여기서 나온다.
    base: String,
    // 브라우저 쪽 — issuer 이자 인가 엔드포인트의 바탕. frontend_url 이 없으면 `base` 와 같다.
    issuer: String,
}

impl OidcEndpoints {
    /// `server_url` is a pub field, so it is canonicalised here too (`config::canonical_server_url`) — every endpoint
    /// derives from the canonical form whichever constructor built the config.
    pub fn new(config: &KeycloakConfig) -> Self {
        let base = format!(
            "{}/realms/{}",
            crate::config::canonical_server_url(&config.server_url),
            realm_issuer_segment(&config.realm)
        );
        Self {
            issuer: base.clone(),
            base,
        }
    }

    /// Like [`Self::new`], with a separate public URL. `frontend_url` is the public URL browsers use and that Keycloak
    /// writes in the token `iss` (its hostname, or the realm's Frontend URL) when it differs from `server_url`, which
    /// the SDK itself calls. When set, the expected issuer ([`Self::issuer`]) and the authorization endpoint
    /// ([`Self::authorization`]) come from it, while the token, introspection, end-session (logout) and JWKS
    /// endpoints — and admin requests — still go to `server_url`. Exactly `""` means unset: the result is
    /// [`Self::new`]'s. It is validated and canonicalised like `server_url` — else
    /// `Config("frontend_url must be an absolute http(s) URL: <reason>")`, a message that never carries the input.
    pub fn with_frontend_url(config: &KeycloakConfig, frontend_url: &str) -> Result<Self> {
        let mut endpoints = Self::new(config);
        if !frontend_url.is_empty() {
            crate::config::check_absolute_http_url("frontend_url", frontend_url)?;
            endpoints.issuer = format!(
                "{}/realms/{}",
                crate::config::canonical_server_url(frontend_url),
                realm_issuer_segment(&config.realm)
            );
        }
        Ok(endpoints)
    }
    pub fn issuer(&self) -> String {
        self.issuer.clone()
    }
    pub fn token(&self) -> String {
        format!("{}/protocol/openid-connect/token", self.base)
    }
    /// The browser-facing authorization endpoint — from `frontend_url` when [`Self::with_frontend_url`] set one.
    pub fn authorization(&self) -> String {
        format!("{}/protocol/openid-connect/auth", self.issuer)
    }
    pub fn introspection(&self) -> String {
        format!("{}/protocol/openid-connect/token/introspect", self.base)
    }
    pub fn end_session(&self) -> String {
        format!("{}/protocol/openid-connect/logout", self.base)
    }
    pub fn jwks(&self) -> String {
        format!("{}/protocol/openid-connect/certs", self.base)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::KeycloakConfig;

    #[test]
    fn assembly() {
        let c = KeycloakConfig::new("http://kc:8080", "it-realm", "c").unwrap();
        let e = OidcEndpoints::new(&c);
        assert_eq!(e.issuer(), "http://kc:8080/realms/it-realm");
        assert_eq!(
            e.token(),
            "http://kc:8080/realms/it-realm/protocol/openid-connect/token"
        );
        assert_eq!(
            e.authorization(),
            "http://kc:8080/realms/it-realm/protocol/openid-connect/auth"
        );
        assert_eq!(
            e.introspection(),
            "http://kc:8080/realms/it-realm/protocol/openid-connect/token/introspect"
        );
        assert_eq!(
            e.end_session(),
            "http://kc:8080/realms/it-realm/protocol/openid-connect/logout"
        );
        assert_eq!(
            e.jwks(),
            "http://kc:8080/realms/it-realm/protocol/openid-connect/certs"
        );
    }

    /// realm 이름 → `{server}/realms/` 뒤의 조각 — Keycloak 26.6 이 discovery `issuer` 와 토큰 `iss` 에 쓰는 형태(실측):
    /// UTF-8 바이트 중 `A-Z a-z 0-9 - . _ ~ '` 밖은 전부 대문자 `%XX`. issuer 와 OIDC 엔드포인트 다섯이 모두 그 조각을 쓴다.
    #[test]
    fn realm_issuer_segment_table() {
        let tab = format!("t{}x", char::from(0x09));
        let e_acute = format!("r~{}", char::from_u32(0xE9).unwrap());
        let emoji = format!("e{}", char::from_u32(0x1F600).unwrap());
        let cases: [(&str, &str); 8] = [
            ("x.y", "x.y"),
            ("my realm", "my%20realm"),
            (&e_acute, "r~%C3%A9"),
            ("s'", "s'"),
            ("%2e%2e", "%252e%252e"),
            ("a/b", "a%2Fb"),
            (&emoji, "e%F0%9F%98%80"),
            (&tab, "t%09x"),
        ];
        let mut wrong = Vec::new();
        for (realm, seg) in cases {
            let c = KeycloakConfig::new("http://kc:8080", realm, "c").unwrap();
            let e = OidcEndpoints::new(&c);
            let issuer = format!("http://kc:8080/realms/{seg}");
            let got = [
                e.issuer(),
                e.token(),
                e.jwks(),
                e.authorization(),
                e.introspection(),
                e.end_session(),
            ];
            let want = [
                issuer.clone(),
                format!("{issuer}/protocol/openid-connect/token"),
                format!("{issuer}/protocol/openid-connect/certs"),
                format!("{issuer}/protocol/openid-connect/auth"),
                format!("{issuer}/protocol/openid-connect/token/introspect"),
                format!("{issuer}/protocol/openid-connect/logout"),
            ];
            if got != want {
                wrong.push((realm.to_string(), got));
            }
        }
        assert!(wrong.is_empty(), "realm issuer segment: {wrong:#?}");
    }

    fn all_six(e: &OidcEndpoints) -> [String; 6] {
        [
            e.issuer(),
            e.authorization(),
            e.token(),
            e.introspection(),
            e.end_session(),
            e.jwks(),
        ]
    }

    /// frontend_url 을 비우면(`""`) `new` 와 여섯 값이 전부 같다 — 오늘의 동작 그대로.
    #[test]
    fn frontend_url_empty_keeps_every_endpoint_of_new() {
        for realm in ["it-realm", "my realm"] {
            let c = KeycloakConfig::new("http://kc:8080", realm, "c").unwrap();
            let today = all_six(&OidcEndpoints::new(&c));
            let empty = all_six(&OidcEndpoints::with_frontend_url(&c, "").unwrap());
            assert_eq!(empty, today, "{realm:?}");
        }
    }

    /// frontend_url 을 주면 issuer 와 authorization 만 그 정규형에서 나오고, 토큰 · introspection · end-session · JWKS 는
    /// server_url 에 남는다(호스트도 다르고, realm 은 인코딩이 필요한 이름이다).
    #[test]
    fn frontend_url_splits_issuer_and_authorization_from_the_back_channel() {
        let c = KeycloakConfig::new("http://kc-internal:8080", "my realm", "c").unwrap();
        let e = OidcEndpoints::with_frontend_url(&c, "HTTPS://Public.Example:443/").unwrap();
        let front = "https://Public.Example/realms/my%20realm";
        let back = "http://kc-internal:8080/realms/my%20realm";
        assert_eq!(
            all_six(&e),
            [
                front.to_string(),
                format!("{front}/protocol/openid-connect/auth"),
                format!("{back}/protocol/openid-connect/token"),
                format!("{back}/protocol/openid-connect/token/introspect"),
                format!("{back}/protocol/openid-connect/logout"),
                format!("{back}/protocol/openid-connect/certs"),
            ]
        );
    }

    /// 정확한 `openid` 만 뺀다 — 순서는 그대로, 다른 철자(`OpenID`)는 남긴다. 값은 공백으로 나누고 빈 토큰은 버린다.
    #[test]
    fn authorization_scopes_leave_out_an_exact_openid() {
        let names = |configured: &[&str]| -> Vec<String> {
            let configured: Vec<String> = configured.iter().map(|s| s.to_string()).collect();
            authorization_scopes(&configured)
                .iter()
                .map(|s| s.as_str().to_string())
                .collect()
        };
        assert!(names(&[]).is_empty());
        assert!(names(&["openid"]).is_empty());
        assert_eq!(names(&["openid", "profile"]), ["profile"]);
        assert_eq!(names(&["email", "openid", "OpenID"]), ["email", "OpenID"]);
        assert_eq!(
            names(&["openid profile", "", " email "]),
            ["profile", "email"]
        );
    }
}
