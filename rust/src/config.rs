//! Immutable configuration. client_secret is masked by a manual Debug impl (a derive would expose it).
use crate::error::{KeycloakError, Result};
pub use crate::private_key_jwt::PrivateKeyJwt;
use std::time::Duration;

// frontend_url 은 여기 필드가 아니다 — 이 구조체는 모든 필드가 pub 인 망라형이라 필드 추가는 semver MAJOR 다
// (cargo-semver-checks). 2.0 에서 `#[non_exhaustive]` 로 바꿀 때 필드로 옮긴다. 그때까지는
// `OidcEndpoints::with_frontend_url` · `KeycloakClient::with_frontend_url` 가 받는다.
#[derive(Clone)]
pub struct KeycloakConfig {
    pub server_url: String,
    pub realm: String,
    pub client_id: String,
    pub client_secret: Option<String>,
    pub scopes: Vec<String>,
    /// Pin of the algorithms allowed for JWT signature verification (default ["RS256"]). Configurable for ES256/PS256
    /// realms — hardcoding it would reject every legitimate token from such a realm. An empty or unsupported value is
    /// rejected in JwtValidator.
    pub signature_algorithms: Vec<String>,
    pub connect_timeout: Duration,
    pub read_timeout: Duration,
    pub clock_skew: u64,
    /// Minimum interval, in seconds (default 30), between JWKS refetches caused by an unresolved kid (key rotation) — the
    /// DoS amplification cap.
    /// Even forged kids injected back to back cannot hit the IdP more often than this interval allows.
    pub jwks_min_refetch_secs: u64,
    /// The value `validate()` looks for in the token's `aud`. `None` — or exactly `Some("")` — expects `client_id`.
    /// A stock realm does not put client_id in a client-credentials token's `aud` (it gets there only once an audience
    /// mapper is added), so when the aud is an API name, as for a resource server, set that value here.
    /// It does not apply to `exchange_code`'s id_token check — the id_token's `aud` is always checked against
    /// `client_id` (OIDC Core §3.1.3.7).
    pub expected_audience: Option<String>,
    pub redirect_uri: Option<String>,
}

fn realm_present(realm: &str) -> Result<()> {
    if realm.trim().is_empty() {
        return Err(KeycloakError::Config("realm is required".into()));
    }
    Ok(())
}

/// The rule for a realm name an application configures: [`KeycloakConfig::new`] and `AdminClient::for_realm`.
/// A realm of exactly "." or ".." is a dot path segment: the URL parser folds it, so the token request went to
/// `/realms/protocol/...` or `/protocol/...` instead of the realm's endpoint.
pub(crate) fn check_realm(realm: &str) -> Result<()> {
    realm_present(realm)?;
    if realm == "." || realm == ".." {
        return Err(KeycloakError::Config(
            r#"realm cannot be "." or "..""#.into(),
        ));
    }
    Ok(())
}

impl KeycloakConfig {
    /// Validates the required values and stores `server_url` in its canonical form (lowercase scheme, host verbatim,
    /// default or zero-padded port normalised, trailing slash stripped). `server_url` must be an absolute http(s) URL
    /// with a host, a 1..=65535 port if written, no query, no fragment, no userinfo and no space or control character —
    /// else `Config("server_url must be an absolute http(s) URL: <reason>")`. Defaults: scopes=["openid"], connect 5s,
    /// read 30s, skew 30s.
    pub fn new(
        server_url: impl Into<String>,
        realm: impl Into<String>,
        client_id: impl Into<String>,
    ) -> Result<Self> {
        let server_url = server_url.into();
        let realm = realm.into();
        let client_id = client_id.into();
        if server_url.trim().is_empty() {
            return Err(KeycloakError::Config("server_url is required".into()));
        }
        realm_present(&realm)?;
        if client_id.trim().is_empty() {
            return Err(KeycloakError::Config("client_id is required".into()));
        }
        check_realm(&realm)?;
        check_server_url(&server_url)?;
        Ok(Self {
            server_url: canonical_server_url(&server_url),
            realm,
            client_id,
            client_secret: None,
            scopes: vec!["openid".to_string()],
            signature_algorithms: vec!["RS256".to_string()],
            connect_timeout: Duration::from_secs(5),
            read_timeout: Duration::from_secs(30),
            clock_skew: 30,
            jwks_min_refetch_secs: 30,
            expected_audience: None,
            redirect_uri: None,
        })
    }

    #[must_use]
    pub fn with_client_secret(mut self, secret: impl Into<String>) -> Self {
        self.client_secret = Some(secret.into());
        self
    }
    #[must_use]
    pub fn with_redirect_uri(mut self, uri: impl Into<String>) -> Self {
        self.redirect_uri = Some(uri.into());
        self
    }
    /// Sets the JWT signature-verification algorithm pin (ES256/PS256 realms, etc.). An empty list or an unsupported
    /// algorithm is rejected with `KeycloakError::Config` when the JwtValidator is built (KeycloakClient::new).
    #[must_use]
    pub fn with_signature_algorithms(mut self, algs: Vec<String>) -> Self {
        self.signature_algorithms = algs;
        self
    }
    /// Sets the minimum interval, in seconds (default 30), between JWKS refetches caused by an unresolved kid (DoS
    /// amplification cap).
    #[must_use]
    pub fn with_jwks_min_refetch_secs(mut self, secs: u64) -> Self {
        self.jwks_min_refetch_secs = secs;
        self
    }
    /// Sets the value `validate()` expects in the token's `aud` (`client_id` when unset — and when set to `""`).
    #[must_use]
    pub fn with_expected_audience(mut self, audience: impl Into<String>) -> Self {
        self.expected_audience = Some(audience.into());
        self
    }

    /// The audience `validate()` expects: `expected_audience`, unless it is unset or exactly `""` — then `client_id`.
    /// `Some("")` reads as unset in all nine SDKs (a literal empty audience would refuse every real token);
    /// whitespace-only stays a literal value.
    pub(crate) fn access_audience(&self) -> String {
        match self.expected_audience.as_deref() {
            Some(aud) if !aud.is_empty() => aud.to_string(),
            _ => self.client_id.clone(),
        }
    }
}

/// The config a `with_http_builder` constructor stores: every field is public, so what [`KeycloakConfig::new`] refused can
/// be put in afterwards — the same checks on `server_url` and `realm`, and the canonical `server_url` again. The timeouts
/// are not looked at: those constructors use the builder's.
pub(crate) fn rechecked(mut config: KeycloakConfig) -> Result<KeycloakConfig> {
    check_server_url(&config.server_url)?;
    check_realm(&config.realm)?;
    config.server_url = canonical_server_url(&config.server_url);
    Ok(config)
}

/// Refuses `read_timeout == Duration::ZERO` — `Config("read_timeout must be > 0")`. It is the shared client's whole-request
/// deadline (`KeycloakClient::new`), and at zero every request fails before it is sent (measured: a wiremock token
/// endpoint answering 200 at once got 0 of 5 grants, 0 hits, `Transport`). `connect_timeout` zero is left alone: the
/// same measurement got 5 of 5 (a loopback connect completes on the first poll).
pub(crate) fn check_read_timeout(config: &KeycloakConfig) -> Result<()> {
    if config.read_timeout.is_zero() {
        return Err(KeycloakError::Config("read_timeout must be > 0".into()));
    }
    Ok(())
}

/// Refuses a `server_url` that is not an absolute http(s) URL with a host, a 1..=65535 port if written (an empty one is
/// not), no query, no fragment and no userinfo (`@` in the authority), or that holds a character <= U+0020 or U+007F —
/// `Config("server_url must be an absolute http(s) URL: <reason>")`. Rule (a) reads the input as given, the rest read
/// it trailing-`/`-stripped (as `new` stores it).
/// `KeycloakClient::new`, `AuthClient::new` and [`rechecked`] call it again: `server_url` is a pub field, changeable after
/// `new`.
/// ⚠️ The message never carries the input (nor the parser's error text).
pub(crate) fn check_server_url(raw: &str) -> Result<()> {
    check_absolute_http_url("server_url", raw)
}

/// [`check_server_url`] 의 규칙 그 자체 — 문구의 머리만 `field` 다(`<field> must be an absolute http(s) URL: <reason>`).
/// server_url 과 frontend_url(`OidcEndpoints::with_frontend_url`)이 같은 판정을 쓴다.
pub(crate) fn check_absolute_http_url(field: &str, raw: &str) -> Result<()> {
    let refuse = |reason: &str| {
        Err(KeycloakError::Config(format!(
            "{field} must be an absolute http(s) URL: {reason}"
        )))
    };
    if raw.chars().any(|c| c <= '\u{20}' || c == '\u{7f}') {
        return refuse("contains a control or space character");
    }
    let s = raw.trim_end_matches('/');
    let lower = s.to_ascii_lowercase();
    if !lower.starts_with("http://") && !lower.starts_with("https://") {
        return refuse("scheme must be http or https");
    }
    let url = match url::Url::parse(s) {
        Ok(url) => url,
        Err(url::ParseError::EmptyHost) => return refuse("missing host"),
        Err(url::ParseError::InvalidPort) => return refuse("port out of range"),
        Err(_) => return refuse("not an absolute URI"),
    };
    if url.host_str().is_none_or(str::is_empty) {
        return refuse("missing host");
    }
    let authority = server_url_parts(s).map_or("", |(_, authority, _)| authority);
    // `host:` — the parser reads an empty port as no port; it is outside 1..=65535 like port 0.
    if url.port() == Some(0) || authority.ends_with(':') {
        return refuse("port out of range");
    }
    if url.query().is_some() || url.fragment().is_some() {
        return refuse("query or fragment not allowed");
    }
    if authority.contains('@') {
        return refuse("userinfo not allowed");
    }
    Ok(())
}

/// `s` split at its `://` and the first `/` after it: scheme, authority, path (`""` or from that `/`).
fn server_url_parts(s: &str) -> Option<(&str, &str, &str)> {
    let (scheme, rest) = s.split_once("://")?;
    let (authority, path) = rest.split_at(rest.find('/').unwrap_or(rest.len()));
    Some((scheme, authority, path))
}

/// The form every URL derived from `server_url` uses — Keycloak writes `iss` this way (measured on 26.6): the scheme
/// lowercased, the host verbatim (never lowercased), the port as its decimal value without leading zeros and dropped
/// when it is the scheme default (http 80, https 443), the path verbatim, trailing `/` stripped. Plain string
/// operations, no URL re-serialisation (`url::Url` lowercases the host and re-encodes the path). `KeycloakConfig::new`
/// stores it, and `OidcEndpoints::new`, `KeycloakClient::new`, `AuthClient::new` and [`rechecked`] apply it again
/// (`server_url` is a pub field). A value the check never saw keeps whatever part it cannot read.
pub(crate) fn canonical_server_url(raw: &str) -> String {
    let s = raw.trim_end_matches('/');
    let Some((scheme, authority, path)) = server_url_parts(s) else {
        return s.to_string();
    };
    let scheme = scheme.to_ascii_lowercase();
    // The port colon is the last `:` after an IPv6 literal's `]` (or of the whole authority).
    let port_colon = authority
        .rfind(':')
        .filter(|&i| authority.rfind(']').is_none_or(|b| i > b));
    let authority = match port_colon.map(|i| (&authority[..i], &authority[i + 1..])) {
        Some((host, port)) if !port.is_empty() && port.bytes().all(|b| b.is_ascii_digit()) => {
            let port = match port.trim_start_matches('0') {
                "" => "0",
                value => value,
            };
            if (scheme == "http" && port == "80") || (scheme == "https" && port == "443") {
                host.to_string()
            } else {
                format!("{host}:{port}")
            }
        }
        _ => authority.to_string(),
    };
    format!("{scheme}://{authority}{path}")
}

/// How the client authenticates at the token, introspection and logout endpoints, when it is not the default. Set it with
/// [`crate::KeycloakClientBuilder::client_authentication`]; unset, the client authenticates with `client_secret` when
/// one is configured and as a public client (`client_id` in the form only) when none is.
///
/// `#[non_exhaustive]` — more methods can be added without a breaking change, so a `match` on it needs a wildcard arm.
/// It does not implement `PartialEq` on purpose: [`Self::PrivateKeyJwt`] holds a private key.
#[non_exhaustive]
#[derive(Clone, Debug)]
pub enum ClientAuthentication {
    /// RFC 8705 §2 `tls_client_auth` — a confidential client that authenticates by its TLS client certificate (Keycloak's
    /// `client-x509` authenticator). Requests carry `client_id` in the form and no `Authorization` header and no
    /// `client_secret`. The certificate may come from [`crate::KeycloakClientBuilder::tls_identity_pem`] or from a mesh
    /// or proxy in front of the SDK — neither is required here. `client_secret` must be unset.
    TlsClientAuth,
    /// RFC 7523 §2.2 `private_key_jwt` — a confidential client that authenticates with a JWT signed by its private key
    /// (Keycloak's *Signed JWT* authenticator). Every request that identifies the client carries `client_id`,
    /// `client_assertion_type` and a freshly signed `client_assertion` in the form and no `Authorization` header and no
    /// `client_secret`. `client_secret` must be unset.
    PrivateKeyJwt(PrivateKeyJwt),
}

impl ClientAuthentication {
    /// The registered OAuth client-authentication method name — `"tls_client_auth"` or `"private_key_jwt"`.
    pub fn method(&self) -> &'static str {
        match self {
            Self::TlsClientAuth => "tls_client_auth",
            Self::PrivateKeyJwt(_) => "private_key_jwt",
        }
    }
}

/// Refuses a configured `client_secret` (an empty one too — the SDK sends `Some("")` as Basic `id:`) under any
/// [`ClientAuthentication`] — `Config("client_secret must not be set when client authentication is <method>")`. The
/// message never carries the secret. With no mode (the default) nothing changes: the request shape follows
/// `client_secret` alone, and no path refuses a secretless client.
pub(crate) fn check_client_authentication(
    config: &KeycloakConfig,
    mode: Option<&ClientAuthentication>,
) -> Result<()> {
    if let Some(mode) = mode
        && config.client_secret.is_some()
    {
        return Err(KeycloakError::Config(format!(
            "client_secret must not be set when client authentication is {}",
            mode.method()
        )));
    }
    Ok(())
}

// 수동 Debug — 시크릿을 절대 노출하지 않는다.
impl std::fmt::Debug for KeycloakConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("KeycloakConfig")
            .field("server_url", &self.server_url)
            .field("realm", &self.realm)
            .field("client_id", &self.client_id)
            .field("client_secret", &self.client_secret.as_ref().map(|_| "***"))
            .field("scopes", &self.scopes)
            .finish_non_exhaustive()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_and_trims() {
        let c = KeycloakConfig::new("http://kc:8080/", "it-realm", "it-client").unwrap();
        assert_eq!(c.server_url, "http://kc:8080");
        assert_eq!(c.scopes, vec!["openid".to_string()]);
        assert_eq!(c.clock_skew, 30);
        assert_eq!(c.jwks_min_refetch_secs, 30);
    }

    #[test]
    fn jwks_min_refetch_default_and_custom() {
        let c = KeycloakConfig::new("http://kc:8080", "r", "c").unwrap();
        assert_eq!(c.jwks_min_refetch_secs, 30);
        assert_eq!(c.with_jwks_min_refetch_secs(120).jwks_min_refetch_secs, 120);
    }

    #[test]
    fn expected_audience_default_none_and_custom() {
        let c = KeycloakConfig::new("http://kc:8080", "r", "c").unwrap();
        assert_eq!(c.expected_audience, None); // 미설정 → JwtValidator가 client_id로 폴백
        assert_eq!(
            c.with_expected_audience("api://orders").expected_audience,
            Some("api://orders".to_string())
        );
    }

    #[test]
    fn signature_algorithms_default_and_custom() {
        let c = KeycloakConfig::new("http://kc:8080", "r", "c").unwrap();
        assert_eq!(c.signature_algorithms, vec!["RS256".to_string()]);
        let c2 = c.with_signature_algorithms(vec!["ES256".to_string(), "RS256".to_string()]);
        assert_eq!(
            c2.signature_algorithms,
            vec!["ES256".to_string(), "RS256".to_string()]
        );
    }

    #[test]
    fn missing_required_fields_err() {
        assert!(KeycloakConfig::new("", "r", "c").is_err());
        assert!(KeycloakConfig::new("http://kc:8080", "", "c").is_err());
        assert!(KeycloakConfig::new("http://kc:8080", "r", "").is_err());
    }

    #[test]
    fn whitespace_only_fields_err() {
        // .trim().is_empty()가 공백만 있는 입력도 거부하는지 검증.
        assert!(KeycloakConfig::new("   ", "r", "c").is_err());
        assert!(KeycloakConfig::new("http://kc:8080", "   ", "c").is_err());
        assert!(KeycloakConfig::new("http://kc:8080", "r", "   ").is_err());
    }

    #[test]
    fn config_realm_dot_segment_refused() {
        for realm in [".", ".."] {
            match KeycloakConfig::new("http://kc:8080", realm, "c") {
                Err(KeycloakError::Config(msg)) => {
                    assert_eq!(msg, r#"realm cannot be "." or "..""#, "realm {realm:?}");
                }
                other => panic!("realm {realm:?}: expected Config error, got {other:?}"),
            }
        }
        for realm in ["%2e%2e", "a/b", "...", "myrealm"] {
            assert!(
                KeycloakConfig::new("http://kc:8080", realm, "c").is_ok(),
                "realm {realm:?} must stay accepted"
            );
        }
    }

    const SERVER_URL_PREFIX: &str = "server_url must be an absolute http(s) URL: ";
    const SERVER_URL_REFUSE: [&str; 21] = [
        "kc.example.com",
        "kc.example:8080",
        "http://kc example.com",
        "ftp://kc.example.com",
        "http:foo",
        "/relative",
        "http://",
        "http://[::1",
        "http://127.0.0.1:65536",
        "http://:8080",
        " http://kc.example.com",
        "http://kc.example.com ",
        "http://kc.exa\tmple.com",
        "http://kc.example.com/?x=1",
        "http://kc.example.com#f",
        "http://kc.example.com:0",
        "http://kc.example.com:",
        "http://[::1]:",
        "http://user@kc.example.com",
        "http://user:pw@kc.example.com:8080",
        "http://@kc.example.com",
    ];
    const SERVER_URL_ACCEPT: [&str; 7] = [
        "http://keycloak_server:8080",
        "https://kc.example.com/auth",
        "http://127.0.0.1:8080",
        "HTTP://kc.example.com",
        "https://kc.example.com////",
        "http://127.0.0.1:65535",
        "http://[::1]:8080",
    ];
    /// server_url → the issuer for realm `r` (Keycloak 26.6 never writes an uppercase scheme, a default or zero-padded
    /// port in `iss`, and keeps host case).
    const SERVER_URL_CANONICAL: [(&str, &str); 13] = [
        ("HTTP://kc.example.com", "http://kc.example.com/realms/r"),
        (
            "Https://KC.example.com:443/auth/",
            "https://KC.example.com/auth/realms/r",
        ),
        ("http://kc.example.com:80", "http://kc.example.com/realms/r"),
        (
            "https://kc.example.com:443",
            "https://kc.example.com/realms/r",
        ),
        (
            "http://kc.example.com:443",
            "http://kc.example.com:443/realms/r",
        ),
        (
            "https://kc.example.com:80",
            "https://kc.example.com:80/realms/r",
        ),
        (
            "http://kc.example.com:080",
            "http://kc.example.com/realms/r",
        ),
        (
            "http://kc.example.com:08080",
            "http://kc.example.com:8080/realms/r",
        ),
        (
            "http://KC.Example.COM:8080",
            "http://KC.Example.COM:8080/realms/r",
        ),
        ("http://[::1]:80", "http://[::1]/realms/r"),
        ("http://[::1]:8080/", "http://[::1]:8080/realms/r"),
        (
            "HTTP://kc.example.com:80/auth",
            "http://kc.example.com/auth/realms/r",
        ),
        (
            "http://kc.example.com:8080/Auth",
            "http://kc.example.com:8080/Auth/realms/r",
        ),
    ];
    const SERVER_URL_USERINFO: [&str; 3] = [
        "http://user@kc.example.com",
        "http://user:pw@kc.example.com:8080",
        "http://@kc.example.com",
    ];
    const SERVER_URL_EMPTY_PORT: [&str; 2] = ["http://kc.example.com:", "http://[::1]:"];

    /// The refusal is exactly the prefix + `reason`. A userinfo refusal carries no part of the input — its reason names
    /// `userinfo`, so `user` is looked for outside that word.
    fn assert_server_url_reason<T>(input: &str, reason: &str, got: Result<T>) {
        match got {
            Err(KeycloakError::Config(m)) => {
                assert_eq!(m, format!("{SERVER_URL_PREFIX}{reason}"), "{input:?}");
                let rest = m.replace("userinfo", "");
                assert!(
                    !rest.contains("user") && !rest.contains("pw"),
                    "{input:?}: {m}"
                );
            }
            Err(e) => panic!("{input:?}: expected Config, got {e:?}"),
            Ok(_) => panic!("{input:?}: must be refused"),
        }
    }

    /// The issuer, the token endpoint and the stored `server_url` all come from the canonical form; userinfo and an
    /// empty port are refused with their exact reasons (an empty port with port 0's).
    #[test]
    fn config_server_url_canonical_vectors() {
        use crate::oidc::OidcEndpoints;
        for (input, issuer) in SERVER_URL_CANONICAL {
            let c = KeycloakConfig::new(input, "r", "c")
                .unwrap_or_else(|e| panic!("{input:?}: must be accepted, got {e:?}"));
            assert_eq!(
                c.server_url,
                issuer.strip_suffix("/realms/r").unwrap(),
                "{input:?}"
            );
            let endpoints = OidcEndpoints::new(&c);
            assert_eq!(endpoints.issuer(), issuer, "{input:?}");
            assert_eq!(
                endpoints.jwks(),
                format!("{issuer}/protocol/openid-connect/certs"),
                "{input:?}"
            );
        }
        let c = KeycloakConfig::new("Https://KC.example.com:443/auth/", "r", "c").unwrap();
        assert_eq!(
            OidcEndpoints::new(&c).token(),
            "https://KC.example.com/auth/realms/r/protocol/openid-connect/token"
        );
        for input in SERVER_URL_USERINFO {
            assert_server_url_reason(
                input,
                "userinfo not allowed",
                KeycloakConfig::new(input, "r", "c"),
            );
        }
        let Err(KeycloakError::Config(zero)) =
            KeycloakConfig::new("http://kc.example.com:0", "r", "c")
        else {
            panic!("port 0 must be refused");
        };
        let zero = zero.strip_prefix(SERVER_URL_PREFIX).unwrap();
        for input in SERVER_URL_EMPTY_PORT {
            assert_server_url_reason(input, zero, KeycloakConfig::new(input, "r", "c"));
        }
    }

    /// `server_url` is a pub field: a value set after `new` reaches `KeycloakClient::new` and the low-level
    /// `AuthClient::new` (endpoints from `OidcEndpoints::new`) un-canonicalised — the issuer both carry (the default
    /// redirect_uri the authorization request sends verbatim) is still the canonical one, and userinfo is refused.
    #[tokio::test]
    async fn config_server_url_canonical_rechecked_by_client_and_auth_constructors() {
        use crate::auth::AuthClient;
        use crate::client::KeycloakClient;
        use crate::jwks::JwksStore;
        use crate::jwt::JwtValidator;
        use crate::oidc::OidcEndpoints;
        let auth_new = |config: KeycloakConfig| {
            let http = keycloak::prelude::reqwest::Client::new();
            let endpoints = OidcEndpoints::new(&config);
            let jwks = JwksStore::new(endpoints.jwks(), http.clone(), 30);
            let validator = JwtValidator::new(&config, &endpoints, jwks)?;
            AuthClient::new(config.clone(), OidcEndpoints::new(&config), http, validator)
        };
        let redirect_uri = |auth: &AuthClient| {
            let req = auth.create_authorization_request();
            url::Url::parse(&req.url)
                .unwrap()
                .query_pairs()
                .find(|(k, _)| k == "redirect_uri")
                .map(|(_, v)| v.into_owned())
                .unwrap()
        };
        for (input, issuer) in SERVER_URL_CANONICAL {
            let mut config = KeycloakConfig::new("http://kc:8080", "r", "c").unwrap();
            config.server_url = input.to_string();
            let client =
                KeycloakClient::new(config.clone()).unwrap_or_else(|e| panic!("{input:?}: {e:?}"));
            assert_eq!(redirect_uri(client.auth()), issuer, "{input:?}");
            let auth = auth_new(config).unwrap_or_else(|e| panic!("{input:?}: {e:?}"));
            assert_eq!(redirect_uri(&auth), issuer, "{input:?}");
        }
        for input in SERVER_URL_USERINFO {
            let mut config = KeycloakConfig::new("http://kc:8080", "r", "c").unwrap();
            config.server_url = input.to_string();
            assert_server_url_reason(
                input,
                "userinfo not allowed",
                KeycloakClient::new(config.clone()),
            );
            assert_server_url_reason(input, "userinfo not allowed", auth_new(config));
        }
    }

    /// `OidcEndpoints::new` is infallible and takes any config — a pub-field value the check never saw keeps whatever
    /// part the canonical form cannot read.
    #[test]
    fn config_server_url_canonical_lenient_on_unchecked_values() {
        use crate::oidc::OidcEndpoints;
        for (input, issuer) in [
            ("kc.example.com/", "kc.example.com/realms/r"),
            ("HTTP://kc:x8/a", "http://kc:x8/a/realms/r"),
            ("http://kc:0", "http://kc:0/realms/r"),
            ("https://kc:0443", "https://kc/realms/r"),
        ] {
            let mut config = KeycloakConfig::new("http://kc:8080", "r", "c").unwrap();
            config.server_url = input.to_string();
            assert_eq!(OidcEndpoints::new(&config).issuer(), issuer, "{input:?}");
        }
    }

    fn assert_server_url_refusal<T>(input: &str, got: Result<T>) {
        match got {
            Err(KeycloakError::Config(m)) => {
                assert!(m.starts_with(SERVER_URL_PREFIX), "{input:?}: {m}");
                assert!(
                    !m.contains(input),
                    "{input:?}: the message quotes the input: {m}"
                );
            }
            Err(e) => panic!("{input:?}: expected Config, got {e:?}"),
            Ok(_) => panic!("{input:?}: must be refused"),
        }
    }

    /// 공유 serverUrl 계약 — `KeycloakConfig::new` 가 절대 http(s) URL 이 아닌 server_url 을 `Config` 로 거부하고(메시지는 입력을
    /// 인용하지 않는다), 나머지는 후행 `/` 를 떼어 받는다.
    #[test]
    fn config_server_url_vectors() {
        for input in SERVER_URL_REFUSE {
            assert_server_url_refusal(input, KeycloakConfig::new(input, "r", "c"));
        }
        for input in SERVER_URL_ACCEPT {
            let c = KeycloakConfig::new(input, "r", "c")
                .unwrap_or_else(|e| panic!("{input:?}: must be accepted, got {e:?}"));
            // The scheme is lowercased (config_server_url_canonical_vectors).
            let want = input
                .trim_end_matches('/')
                .replacen("HTTP://", "http://", 1);
            assert_eq!(c.server_url, want, "{input:?}");
        }
    }

    /// `server_url` 은 pub 필드라 `new` 뒤에 바뀔 수 있다 — `KeycloakClient::new` 와 `AuthClient::new` 가 같은 표를 다시 판정한다.
    #[tokio::test]
    async fn config_server_url_rechecked_by_client_and_auth_constructors() {
        use crate::auth::AuthClient;
        use crate::client::KeycloakClient;
        use crate::jwks::JwksStore;
        use crate::jwt::JwtValidator;
        use crate::oidc::OidcEndpoints;
        let auth_new = |config: KeycloakConfig| {
            let http = keycloak::prelude::reqwest::Client::new();
            let endpoints = OidcEndpoints::new(&config);
            let jwks = JwksStore::new(endpoints.jwks(), http.clone(), 30);
            let validator = JwtValidator::new(&config, &endpoints, jwks)?;
            AuthClient::new(config.clone(), OidcEndpoints::new(&config), http, validator)
        };
        for input in SERVER_URL_REFUSE {
            let mut config = KeycloakConfig::new("http://kc:8080", "r", "c").unwrap();
            config.server_url = input.to_string();
            assert_server_url_refusal(input, KeycloakClient::new(config.clone()));
            assert_server_url_refusal(input, auth_new(config));
        }
        for input in SERVER_URL_ACCEPT {
            let mut config = KeycloakConfig::new("http://kc:8080", "r", "c").unwrap();
            config.server_url = input.trim_end_matches('/').to_string();
            assert!(KeycloakClient::new(config.clone()).is_ok(), "{input:?}");
            assert!(auth_new(config).is_ok(), "{input:?}");
        }
    }

    const FRONTEND_URL_PREFIX: &str = "frontend_url must be an absolute http(s) URL: ";

    /// frontend_url 은 server_url 과 같은 판정이다 — 같은 입력이 같은 이유로 거부되고 머리만 `frontend_url` 이다. 입력을
    /// 인용하지 않는다. 저수준 `OidcEndpoints::with_frontend_url` 과 `KeycloakClient::with_frontend_url` 둘 다.
    #[test]
    fn config_frontend_url_refused_like_server_url() {
        use crate::client::KeycloakClient;
        use crate::oidc::OidcEndpoints;
        let config = KeycloakConfig::new("http://kc-internal:8080", "r", "c").unwrap();
        let extra = ["ftp://x", "https://user@x", "https://x?q", "   "];
        for input in SERVER_URL_REFUSE.iter().chain(extra.iter()) {
            let Err(KeycloakError::Config(server)) = check_server_url(input) else {
                panic!("{input:?}: server_url must refuse it too");
            };
            let reason = server.strip_prefix(SERVER_URL_PREFIX).unwrap();
            let want = format!("{FRONTEND_URL_PREFIX}{reason}");
            let got = [
                OidcEndpoints::with_frontend_url(&config, input).map(|_| ()),
                KeycloakClient::with_frontend_url(config.clone(), input).map(|_| ()),
            ];
            for got in got {
                match got {
                    Err(KeycloakError::Config(m)) => {
                        assert_eq!(m, want, "{input:?}");
                        assert!(!m.contains(input), "{input:?}: the message quotes it: {m}");
                        let rest = m.replace("userinfo", "");
                        assert!(!rest.contains("user"), "{input:?}: {m}");
                    }
                    other => panic!("{input:?}: expected Config({want:?}), got {other:?}"),
                }
            }
        }
    }

    /// frontend_url 은 server_url 과 같은 정규형으로 issuer 를 만든다 — 뒤 채널(JWKS)은 server_url 그대로다.
    #[test]
    fn config_frontend_url_canonical_vectors() {
        use crate::oidc::OidcEndpoints;
        let config = KeycloakConfig::new("http://kc-internal:8080", "r", "c").unwrap();
        for (input, issuer) in SERVER_URL_CANONICAL.iter().chain(
            [(
                "HTTPS://Public.Example:443/",
                "https://Public.Example/realms/r",
            )]
            .iter(),
        ) {
            let e = OidcEndpoints::with_frontend_url(&config, input)
                .unwrap_or_else(|err| panic!("{input:?}: must be accepted, got {err:?}"));
            assert_eq!(e.issuer(), *issuer, "{input:?}");
            assert_eq!(
                e.jwks(),
                "http://kc-internal:8080/realms/r/protocol/openid-connect/certs",
                "{input:?}"
            );
        }
    }

    /// `read_timeout` 0 은 공유 클라이언트의 요청 기한이 0 이라 모든 요청이 보내기 전에 실패한다(실측) — `KeycloakClient::new` 가
    /// `Config` 로 거부한다. `connect_timeout` 0 은 같은 실측에서 성공해 그대로 받는다.
    #[test]
    fn config_zero_timeout_refused() {
        let base = KeycloakConfig::new("http://kc:8080", "r", "c").unwrap();
        let mut read = base.clone();
        read.read_timeout = Duration::ZERO;
        match crate::client::KeycloakClient::new(read.clone()) {
            Err(KeycloakError::Config(m)) => assert_eq!(m, "read_timeout must be > 0"),
            Err(e) => panic!("expected Config, got {e:?}"),
            Ok(_) => panic!("read_timeout ZERO must be refused"),
        }
        assert!(check_read_timeout(&read).is_err());
        assert!(check_read_timeout(&base).is_ok());
        let mut connect = base;
        connect.connect_timeout = Duration::ZERO;
        assert!(crate::client::KeycloakClient::new(connect).is_ok());
    }

    #[test]
    fn debug_masks_secret() {
        let c = KeycloakConfig::new("http://kc:8080", "r", "c")
            .unwrap()
            .with_client_secret("super-secret");
        let s = format!("{c:?}");
        assert!(!s.contains("super-secret"));
        assert!(s.contains("***"));
    }
}
