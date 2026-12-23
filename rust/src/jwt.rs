//! Self-hardened JWT validation: configured algorithm pin ∩ the key's family (default RS256) · none structurally rejected · exact iss · aud
//! containment · exp required · nbf · skew · DoS-safe JWKS.
use crate::config::KeycloakConfig;
use crate::error::{KeycloakError, Result};
use crate::jwks::JwksStore;
use crate::oidc::OidcEndpoints;
use crate::tokens::ValidatedToken;
use jsonwebtoken::{Algorithm, DecodingKey, Validation};

/// 받는 JWT 의 바이트 상한 — `validate_for_audience`(access 토큰도 코드 교환의 id_token 도 이리로 온다)가 **어떤 분해·
/// 디코드·JWKS 적재보다 먼저** 본다. 서명을 보기 전에 SDK 의 `decode_header` 와 jsonwebtoken 의 `decode` 가 헤더를 세 번
/// 디코드해, 상한이 없을 때 위조 토큰이 입력 바이트당 약 141–203 B 의 최고 상주 메모리를 썼다(실측 2026-10-27).
/// 256000 은 Microsoft.IdentityModel 의 `DefaultMaximumTokenSizeInBytes` 와 같고, Keycloak 26.6 이 기본 설정으로 받는 가장
/// 긴 Bearer(65,459 B)의 약 3.9 배라 그 서버가 받는 토큰은 거부하지 않는다. ⚠️ `TOKEN_RESPONSE_MAX_BYTES`(1 MiB)를 빌리지
/// 말 것 — 그것은 본문 읽기의 상한이고 이것은 바이트당 백 B 넘게 쓰는 디코드의 상한이다.
/// ⚠️ 맨 정수 리터럴로 둔다 — 아홉 SDK 가 같은 값을 쓰고 교차언어 가드가 이 줄을 읽는다.
pub(crate) const JWT_MAX_BYTES: usize = 256_000;

/// Keycloak 이 access 토큰이 **아닌** 토큰에 싣는 `typ` 클레임 값 — `org.keycloak.util.TokenUtil`
/// (keycloak-client-common-synced 26.0.12)의 상수 일곱 중 access 토큰의 둘(Bearer · DPoP)을 뺀 다섯. 대소문자까지
/// 정확 일치로만 본다 — 거부 문구에 종류를 이름 붙이는 데만 쓴다(검사 자체는 아래 허용 목록이다).
const NOT_ACCESS_TOKEN_TYPES: [&str; 5] = ["ID", "Refresh", "Offline", "Logout", "Serialized-ID"];

/// access 토큰의 `typ` — Keycloak 자신의 자원 쪽 검사(`TokenVerifier.TokenTypeCheck` · `DPoPUtil`)처럼 ASCII 대소문자를
/// 무시하고 견준다(클라이언트 옵션 「use lower-case bearer type」이면 Keycloak 은 `bearer` 를 쓴다).
const ACCESS_TOKEN_TYPES: [&str; 2] = ["Bearer", "DPoP"];

type Claims = std::collections::BTreeMap<String, serde_json::Value>;

/// (access) Keycloak 자신의 허용 목록 — payload `typ` 가 ASCII 대소문자를 무시하고 Bearer 나 DPoP 와 같은 문자열일 때만
/// 받는다. 서명 · iss · aud · exp 만으로는 id_token 과 백채널 로그아웃 토큰이 `validate()` 를 통과했고(aud 가 client id 라
/// `expected_audience` 의 기본값과 같다), 다섯만 거부하던 동안에는 typ 가 없는 realm 서명 토큰 — JARM 인가 응답 JWT — 이
/// 통과했다. 다섯 종류는 이름을 단 문구로(다섯 상수 중 하나라 토큰 내용이 새지 않는다), 그 밖(없음 · 문자열 아님 · 다른 값)은
/// typ 를 싣지 않는 상수 문구 하나로 거부한다.
fn require_access_token_type(claims: &Claims) -> Result<()> {
    match claims.get("typ").and_then(serde_json::Value::as_str) {
        Some(typ) if NOT_ACCESS_TOKEN_TYPES.contains(&typ) => Err(KeycloakError::TokenValidation(
            format!("not an access token (typ {typ})"),
        )),
        Some(typ)
            if ACCESS_TOKEN_TYPES
                .iter()
                .any(|t| typ.eq_ignore_ascii_case(t)) =>
        {
            Ok(())
        }
        _ => Err(KeycloakError::TokenValidation(
            "not an access token (typ is not Bearer or DPoP)".into(),
        )),
    }
}

/// (id_token) payload `typ` 는 정확히 문자열 `"ID"` 여야 한다 — Keycloak 이 내는 모든 id_token 의 값이다. 정확 일치하는
/// 허용 목록(하나)인 이유: aud 와 azp 가 이 클라이언트인 access 토큰은 다른 id_token 검사를 전부 지나고, 그 typ 는 소문자
/// `bearer` 일 수도 있어(클라이언트 옵션) 거부 목록이 놓친다. 문구는 상수다 — typ 는 토큰을 만든 쪽이 고른 값이라 싣지
/// 않는다.
fn require_id_token_type(claims: &Claims) -> Result<()> {
    match claims.get("typ").and_then(serde_json::Value::as_str) {
        Some("ID") => Ok(()),
        _ => Err(KeycloakError::TokenValidation(
            "not an id_token (typ is not \"ID\")".into(),
        )),
    }
}

/// (id_token) OIDC Core §3.1.3.7 ④⑤ — aud 가 둘 이상이면 azp 가 있어야 하고, 있는 azp 는 `client_id` 와 같은 문자열
/// 이어야 한다(azp 는 이 id_token 을 받은 클라이언트다). azp 값은 문구에 싣지 않는다.
fn check_authorized_party(claims: &Claims, client_id: &str) -> Result<()> {
    match claims.get("azp") {
        None if matches!(claims.get("aud"), Some(serde_json::Value::Array(a)) if a.len() > 1) => {
            Err(KeycloakError::TokenValidation(
                "missing azp claim for multiple audiences".into(),
            ))
        }
        None => Ok(()),
        Some(azp) if azp.as_str() == Some(client_id) => Ok(()),
        Some(_) => Err(KeycloakError::TokenValidation(
            "authorized party (azp) mismatch".into(),
        )),
    }
}

// aud(string 또는 array) → Vec<String>. jsonwebtoken이 aud 포함검사를 하지만 ValidatedToken 매핑용으로 벡터화.
fn aud_to_vec(v: Option<&serde_json::Value>) -> Vec<String> {
    match v {
        Some(serde_json::Value::String(s)) => vec![s.clone()],
        Some(serde_json::Value::Array(a)) => a
            .iter()
            .filter_map(|x| x.as_str().map(String::from))
            .collect(),
        _ => vec![],
    }
}

/// 핀이 받는 서명 알고리즘 — jsonwebtoken 의 `Algorithm` 에서 대칭 HS256/384/512 를 뺀 것이고, 각각 realm JWKS 의 공개 키로
/// 실제 검증된다(`unsupported_signature_algorithm_check_keeps_every_verifiable_one`). HS 는 검증 키가 공개 문서(JWKS)에서만
/// 오므로 HMAC 비밀이 될 수 있는 것이 공개된 값뿐이라 `validate` 가 늘 거부한다 — 그 핀은 모든 HS 토큰을 거부할 뿐이다.
const SUPPORTED_SIGNATURE_ALGORITHMS: &[Algorithm] = &[
    Algorithm::RS256,
    Algorithm::RS384,
    Algorithm::RS512,
    Algorithm::PS256,
    Algorithm::PS384,
    Algorithm::PS512,
    Algorithm::ES256,
    Algorithm::ES384,
    Algorithm::EdDSA,
];

pub struct JwtValidator {
    issuer: String,
    audience: String,
    clock_skew: u64,
    algorithms: Vec<Algorithm>,
    jwks: JwksStore,
}

impl JwtValidator {
    /// Builds the pin by parsing the config's signature-algorithm names into jsonwebtoken `Algorithm`s.
    /// An empty set (which would disable the alg pin) or a name outside RS256/384/512 · PS256/384/512 · ES256/384 · EdDSA
    /// (exact case — `HS*` too: the keys come from the realm JWKS, which holds public keys only) is rejected with
    /// `KeycloakError::Config` (`unsupported signature algorithm: <name>`).
    pub fn new(
        config: &KeycloakConfig,
        endpoints: &OidcEndpoints,
        jwks: JwksStore,
    ) -> Result<Self> {
        Self::build(config, endpoints, jwks, false)
    }

    /// `new` 의 몸통. `allow_symmetric` 은 시험 이음매다 — HS 를 핀에 남겨 `validate` 자신의 HS 거부(키 조회 전)와 oct 를
    /// 버리는 키 저장소를 잰다(`hs_is_refused_before_any_key_lookup_even_when_allowed` 등). 공개 입구는 늘 `false` 다.
    fn build(
        config: &KeycloakConfig,
        endpoints: &OidcEndpoints,
        jwks: JwksStore,
        allow_symmetric: bool,
    ) -> Result<Self> {
        if config.signature_algorithms.is_empty() {
            return Err(KeycloakError::Config(
                "signature_algorithms must be non-empty".into(),
            ));
        }
        let mut algorithms = Vec::with_capacity(config.signature_algorithms.len());
        for name in &config.signature_algorithms {
            let alg = name
                .parse::<Algorithm>()
                .ok()
                .filter(|alg| {
                    SUPPORTED_SIGNATURE_ALGORITHMS.contains(alg)
                        || (allow_symmetric
                            && matches!(
                                alg,
                                Algorithm::HS256 | Algorithm::HS384 | Algorithm::HS512
                            ))
                })
                .ok_or_else(|| {
                    KeycloakError::Config(format!("unsupported signature algorithm: {name}"))
                })?;
            algorithms.push(alg);
        }
        Ok(Self {
            issuer: endpoints.issuer(),
            // expected_audience가 설정되면 그 값을, 아니면(정확히 "" 포함) client_id를 기대한다.
            audience: config.access_audience(),
            clock_skew: config.clock_skew,
            algorithms,
            jwks,
        })
    }

    /// Validates an access token — the expected aud is `expected_audience` (`client_id` when unset). It is accepted only
    /// when its payload `typ` is `Bearer` or `DPoP`, ignoring ASCII case — the access-token types Keycloak writes.
    /// Another Keycloak kind (`typ` `ID`, `Refresh`, `Offline`, `Logout` or `Serialized-ID`) is refused by name;
    /// anything else, a missing `typ` included, is refused without quoting it.
    pub async fn validate(&self, token: &str) -> Result<ValidatedToken> {
        let vt = self.validate_for_audience(token, &self.audience).await?;
        require_access_token_type(&vt.claims)?;
        Ok(vt)
    }

    /// id_token 검증 — `AuthClient::validate_id_token`(그리고 그것을 부르는 코드 교환)의 본체다. 공통 검증을 **코드를
    /// 교환한 client id** 를 aud 로 한 뒤, typ 가 정확히 `"ID"` 인지 보고 azp 를 본다(OIDC Core §3.1.3.7 ④⑤).
    /// `validate()` 의 typ 허용 목록(Bearer · DPoP)은 걸지 않는다 — 이 경로의 허용 목록은 `"ID"` 하나다.
    ///
    /// ⚠️ id_token 의 `aud` 는 client id 를 담아야 한다(OIDC Core §2 · §3.1.3.7). `expected_audience`
    /// 재정의는 access 토큰의 리소스 서버 제한이라 id_token 에 걸면 진짜 id_token 이 거부된다.
    /// ⚠️ **검증기를 따로 만들지 말 것** — 같은 `&self` 라서 JWKS 캐시·30초 재조회 제한·콜드 실패
    /// 백오프가 하나로 공유된다(`exchange_and_validate_share_*` · `validate_id_token_and_validate_share_*` 테스트).
    pub(crate) async fn validate_id_token(
        &self,
        token: &str,
        client_id: &str,
    ) -> Result<ValidatedToken> {
        let vt = self.validate_for_audience(token, client_id).await?;
        require_id_token_type(&vt.claims)?;
        check_authorized_party(&vt.claims, client_id)?;
        Ok(vt)
    }

    /// 두 경로의 공통 강화 검증을 **호출자가 준 aud** 로 한다 — 길이 · alg 핀 · 서명 · iss · aud · exp · nbf · 스큐.
    ///
    /// ⚠️ 종류별 검사(access 의 typ Bearer · DPoP · id_token 의 typ `"ID"` 와 azp)는 여기 없다 — 두 진입점(`validate` · `validate_id_token`)이
    /// 각자 더한다. 그래서 이 모듈 밖에서는 부를 수 없게 둔다(비공개) — 밖에서 이것을 부르면 종류별 검사를 건너뛴다.
    async fn validate_for_audience(&self, token: &str, audience: &str) -> Result<ValidatedToken> {
        // (0) 길이 상한 — 아래 어느 단계든 토큰을 쪼개거나 디코드하기 전에(`JWT_MAX_BYTES`). `len()` 은 바이트다 — 진짜
        //     JWT 는 ASCII 라 바이트·코드포인트·UTF-16 단위가 모두 같다.
        if token.len() > JWT_MAX_BYTES {
            return Err(KeycloakError::TokenValidation(format!(
                "token exceeds {JWT_MAX_BYTES} bytes"
            )));
        }

        // (1) 헤더에서 kid 를 꺼낸다 — 키는 kid 로 고르고 허용 alg 는 설정 핀 ∩ 키 계열이다(아래 3). 헤더 alg 는 그 집합 안에서
        //     검증 알고리즘만 고른다(예: RSA 키에 RS256 · PS256 을 둘 다 허용했으면 어느 쪽으로 검증할지).
        //     Algorithm enum에는 `none` 변형이 없어 alg="none" 헤더는 여기서 구조적으로 거부된다.
        let header = jsonwebtoken::decode_header(token)
            .map_err(|_| KeycloakError::TokenValidation("malformed JWT header".into()))?;
        // ⚠️ HS(대칭)는 설정이 허용해도 kid · 키 조회 · JWKS 요청 **전에** 거부한다(등록부 hs-refusal-rests-on-libraries) —
        //    검증 키는 realm JWKS(공개 문서)에서만 오므로 HMAC 비밀이 될 수 있는 것은 공개된 값뿐이다. 설정 핀은 jsonwebtoken 이
        //    (3) 에서, 키를 찾은 **뒤**에 걸므로 여기서 직접 본다 — 허용 목록 밖의 alg 는 지금처럼 (3) 의 핀이 거부한다.
        if matches!(
            header.alg,
            Algorithm::HS256 | Algorithm::HS384 | Algorithm::HS512
        ) && self.algorithms.contains(&header.alg)
        {
            return Err(KeycloakError::TokenValidation(format!(
                "algorithm not allowed: {:?} (a JWKS holds public keys only)",
                header.alg
            )));
        }
        let kid = header
            .kid
            .as_deref()
            .filter(|k| !k.is_empty())
            .ok_or_else(|| KeycloakError::TokenValidation("missing kid".into()))?;
        // `crit` 는 검증기가 알아야 하는 머리 매개변수를 부른다(RFC 7515 §4.1.11) — 이 SDK 가 아는 것은 없으므로 있으면
        // 거부한다. jsonwebtoken 은 읽기만 하고 보지 않는다. 토큰이 고른 이름은 싣지 않는다.
        if header.crit.is_some() {
            return Err(KeycloakError::TokenValidation(
                "critical header parameters are not supported".into(),
            ));
        }

        // (2) JWKS에서 kid로 키 → DecodingKey (키셋 수명 300초 · 그 안에서는 미해결 kid만 DoS-safe 재조회).
        let jwk = self.jwks.get_key(kid).await?;
        let key = DecodingKey::from_jwk(&jwk)
            .map_err(|_| KeycloakError::TokenValidation("invalid JWKS key".into()))?;

        // (3) 강화 Validation: config 알고리즘 핀·iss 정확·aud 포함·exp 필수·nbf·스큐.
        //     ⚠️ 핀은 **키 계열로 거른 부분집합**으로 넘긴다 — jsonwebtoken 은 넘긴 알고리즘 전부가 헤더 alg 의 계열과 같기를
        //     요구해, 계열을 섞은 설정(RS256 + ES256 …)이면 정상 토큰까지 거부했다. 헤더 alg 가 이 부분집합에 있어야 하므로
        //     설정에 없는 alg · 키와 계열이 다른 alg(혼동)는 그대로 거부되고, 키 계열의 alg 가 설정에 없어 부분집합이 비어도
        //     jsonwebtoken 이 헤더 alg 를 못 찾아 거부한다(같은 InvalidAlgorithm). none 은 여기까지 오지 않는다((1) 의 헤더 해석).
        let mut v = Validation::new(self.algorithms[0]); // non-empty 보장(new에서 검증)
        v.algorithms = self
            .algorithms
            .iter()
            .copied()
            .filter(|a| a.family() == key.family())
            .collect();
        v.set_issuer(&[self.issuer.as_str()]); // 정확 일치(부분/접두/후행슬래시 변형 거부)
        v.set_audience(&[audience]); // 집합 정확 포함(부분문자열 아님)
        v.validate_exp = true; // exp 검증
        v.validate_nbf = true; // 기본 false → 강화(미래 nbf 거부)
        // 기본 60 → config(30). ⚠️ 지금(epoch 초)에서 자른다 — jsonwebtoken 은 `now - leeway`(exp) · `now + leeway`(nbf)를
        // u64 로 계산해, now 보다 큰 스큐는 debug 에서 panic 하고 release 에서 감아 모든 토큰을 거부했다(등록부
        // rust-clock-skew-beyond-now-panics). now 로 자르면 exp 쪽 뜻(0 보다 큰 exp 는 전부 허용 안)은 같고, nbf 상한은
        // 2·now 로 넘치지 않는다. 같은 시계 함수를 쓴다(jsonwebtoken 이 곧 읽을 now 와 같은 출처).
        v.leeway = self.clock_skew.min(jsonwebtoken::get_current_timestamp());
        v.set_required_spec_claims(&["exp", "iss", "aud"]); // exp/iss/aud 부재 시 거부

        // 전체 클레임을 serde_json::Value로 역직렬화한다(자매 SDK의 claims 맵과 동형 — nonce 등
        // 표준 외 클레임 접근용). 서명·exp·aud·iss·nbf 검증은 T와 무관하게 jsonwebtoken이 수행한다.
        let data = jsonwebtoken::decode::<serde_json::Value>(token, &key, &v).map_err(|e| {
            KeycloakError::TokenValidation(format!("token verification failed: {}", e.kind_str()))
        })?;

        let claims: std::collections::BTreeMap<String, serde_json::Value> = match data.claims {
            serde_json::Value::Object(m) => m.into_iter().collect(),
            _ => std::collections::BTreeMap::new(),
        };
        // ⚠️ iss 는 문자열이어야 한다 — jsonwebtoken 은 배열이면 원소 하나만 맞아도 받는다.
        if claims.get("iss").and_then(serde_json::Value::as_str) != Some(self.issuer.as_str()) {
            return Err(KeycloakError::TokenValidation(
                "token verification failed: issuer mismatch".into(),
            ));
        }
        let str_claim = |k: &str| claims.get(k).and_then(|x| x.as_str()).map(String::from);
        Ok(ValidatedToken {
            subject: str_claim("sub").unwrap_or_default(),
            audience: aud_to_vec(claims.get("aud")),
            issuer: str_claim("iss").unwrap_or_default(),
            expires_at: claims.get("exp").and_then(serde_json::Value::as_u64),
            issued_at: claims.get("iat").and_then(serde_json::Value::as_u64),
            claims,
        })
    }
}

// jsonwebtoken ErrorKind → 짧은 메시지(원문 노출 최소화). ErrorKind는 #[non_exhaustive].
trait KindStr {
    fn kind_str(&self) -> &'static str;
}
impl KindStr for jsonwebtoken::errors::Error {
    fn kind_str(&self) -> &'static str {
        use jsonwebtoken::errors::ErrorKind as K;
        match self.kind() {
            K::ExpiredSignature => "expired",
            K::ImmatureSignature => "not yet valid (nbf)",
            K::InvalidSignature => "invalid signature",
            K::InvalidIssuer => "issuer mismatch",
            K::InvalidAudience => "audience mismatch",
            K::MissingRequiredClaim(_) => "missing required claim",
            K::InvalidAlgorithm | K::InvalidAlgorithmName | K::MissingAlgorithm => {
                "algorithm not allowed"
            }
            _ => "invalid token",
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::KeycloakConfig;
    use base64::Engine;
    use jsonwebtoken::{EncodingKey, Header, encode};
    use rsa::pkcs1::EncodeRsaPrivateKey;
    use rsa::pkcs8::EncodePublicKey;
    use rsa::traits::PublicKeyParts;
    use rsa::{RsaPrivateKey, RsaPublicKey};
    use serde_json::json;
    use std::time::{Duration, SystemTime, UNIX_EPOCH};
    use wiremock::matchers::{method, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    fn now() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs()
    }
    fn b64(b: &[u8]) -> String {
        base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(b)
    }

    struct Fixture {
        priv_pem: String,
        pub_pem: String, // SPKI PEM — alg-confusion 프로브의 HMAC "비밀"로 사용(공개키 텍스트)
        jwk: serde_json::Value,
    }

    fn make_key() -> Fixture {
        let mut rng = rand::thread_rng();
        let sk = RsaPrivateKey::new(&mut rng, 2048).unwrap();
        let pk = RsaPublicKey::from(&sk);
        let n = b64(&pk.n().to_bytes_be());
        let e = b64(&pk.e().to_bytes_be());
        let priv_pem = sk
            .to_pkcs1_pem(rsa::pkcs1::LineEnding::LF)
            .unwrap()
            .to_string();
        let pub_pem = pk.to_public_key_pem(rsa::pkcs8::LineEnding::LF).unwrap();
        let jwk = json!({ "kty":"RSA","kid":"test-kid","use":"sig","alg":"RS256","n":n,"e":e });
        Fixture {
            priv_pem,
            pub_pem,
            jwk,
        }
    }

    async fn validator_for(fx: &Fixture) -> JwtValidator {
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
        validator_for_config(fx, cfg).await
    }

    /// `validator_for`의 config 주입 변형 — expected_audience 등 config 배선을 검증할 때 쓴다.
    async fn validator_for_config(fx: &Fixture, cfg: KeycloakConfig) -> JwtValidator {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/certs"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"keys":[fx.jwk]})))
            .mount(&server)
            .await;
        // server 수명: MockServer는 drop되면 종료되므로, validator의 JWKS fetch가 성립하도록
        // Box::leak로 유지(테스트 전용 — 실제 코드 아님).
        let endpoints = OidcEndpoints::new(&cfg);
        let jwks_uri = format!("{}/certs", Box::leak(Box::new(server)).uri());
        let store = JwksStore::new(jwks_uri, reqwest::Client::new(), 60);
        // 시험 이음매 — HS 를 둔 설정도 만든다(`build` 의 `allow_symmetric`). 공개 `new` 의 거부는
        // `unsupported_signature_algorithm_*` 가 잰다.
        JwtValidator::build(&cfg, &endpoints, store, true).unwrap()
    }

    /// `validator_for`의 변형 — 정상 JWK 대신 호출자가 지정한(악의적/기형) JWKS 바디를
    /// `/certs`가 그대로 반환하도록 mount한다. 악성 JWKS 프로브 전용.
    async fn validator_with_raw_jwks(jwks_body: serde_json::Value) -> JwtValidator {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/certs"))
            .respond_with(ResponseTemplate::new(200).set_body_json(jwks_body))
            .mount(&server)
            .await;
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
        let endpoints = OidcEndpoints::new(&cfg);
        let jwks_uri = format!("{}/certs", Box::leak(Box::new(server)).uri());
        let store = JwksStore::new(jwks_uri, reqwest::Client::new(), 60);
        JwtValidator::new(&cfg, &endpoints, store).unwrap()
    }

    fn sign(fx: &Fixture, claims: serde_json::Value, kid: &str) -> String {
        let mut h = Header::new(Algorithm::RS256);
        h.kid = Some(kid.into());
        let ek = EncodingKey::from_rsa_pem(fx.priv_pem.as_bytes()).unwrap();
        encode(&h, &claims, &ek).unwrap()
    }

    /// access 토큰의 클레임 — typ 는 Keycloak 이 쓰는 `Bearer` 다(`validate()` 는 Bearer · DPoP 만 받는다). 다른 종류는
    /// 시험이 typ 를 덮어쓴다.
    fn good_claims() -> serde_json::Value {
        json!({ "sub":"s1", "iss":"http://kc:8080/realms/it-realm",
                "aud":["it-client","account"], "exp": now()+300, "iat": now(), "typ": "Bearer" })
    }

    // config.signature_algorithms가 검증기 alg 핀으로 배선되는지(하드코딩 RS256 제거) — 빈/미지원 거부.
    #[tokio::test]
    async fn new_rejects_empty_signature_algorithms() {
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
            .unwrap()
            .with_signature_algorithms(vec![]);
        let endpoints = OidcEndpoints::new(&cfg);
        let store = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        assert!(matches!(
            JwtValidator::new(&cfg, &endpoints, store),
            Err(KeycloakError::Config(_))
        ));
    }

    #[tokio::test]
    async fn new_rejects_unsupported_algorithm_name() {
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
            .unwrap()
            .with_signature_algorithms(vec!["NOPE999".to_string()]);
        let endpoints = OidcEndpoints::new(&cfg);
        let store = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
        assert!(matches!(
            JwtValidator::new(&cfg, &endpoints, store),
            Err(KeycloakError::Config(_))
        ));
    }

    /// 핀은 검증기가 realm JWKS 의 공개 키로 실제 검증하는 이름만 받는다(등록부 signature-algorithms-unchecked-at-config) —
    /// jsonwebtoken 이 읽는 이름 중 HS256/384/512 는 대칭이라(JWKS 는 공개 문서) 모든 HS 토큰이 거부되는 핀이었다. 대소문자 ·
    /// 오타 · `none` 은 jsonwebtoken 이 읽지 못해 전부터 거부됐다. 목록 순서대로 처음 걸린 이름을 싣는다. 클라이언트 생성
    /// (`KeycloakClient::new`)도 이 생성자를 부른다.
    #[tokio::test]
    async fn unsupported_signature_algorithm_is_refused_when_the_validator_is_built() {
        for (algs, bad) in [
            (&["HS256"][..], "HS256"),
            (&["RS256", "HS384"], "HS384"),
            (&["HS512", "RS256"], "HS512"),
            (&["rs256"], "rs256"),
            (&["none"], "none"),
            (&["RS265"], "RS265"),
            (&["ES512"], "ES512"),
            (&["ES256", "none", "HS256"], "none"),
        ] {
            let cfg = cfg_with(algs);
            let endpoints = OidcEndpoints::new(&cfg);
            let store = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
            let want = format!("unsupported signature algorithm: {bad}");
            let got = JwtValidator::new(&cfg, &endpoints, store).map(|_| ());
            assert!(
                matches!(&got, Err(KeycloakError::Config(m)) if *m == want),
                "{algs:?}: want Config({want:?}), got {got:?}"
            );
            let got = crate::KeycloakClient::new(cfg).map(|_| ());
            assert!(
                matches!(&got, Err(KeycloakError::Config(m)) if *m == want),
                "client {algs:?}: want Config({want:?}), got {got:?}"
            );
        }
    }

    /// 받는 이름은 모두 검증기를 만들고, 각각 그 alg 로 서명한 **진짜** 토큰이 그 이름 하나만 둔 핀에서 통과한다 — 목록은
    /// 이름의 나열이 아니라 검증기가 검증하는 것이다(RSA 픽스처 · RFC 8032 Ed25519 · RFC 7515 P-256 · RFC 6979 P-384).
    #[tokio::test]
    async fn unsupported_signature_algorithm_check_keeps_every_verifiable_one() {
        let fx = make_key();
        let rsa = EncodingKey::from_rsa_pem(fx.priv_pem.as_bytes()).unwrap();
        for alg in SUPPORTED_SIGNATURE_ALGORITHMS {
            let name = format!("{alg:?}");
            let (keys, token) = match alg {
                Algorithm::EdDSA => (json!({"keys":[ed_jwk()]}), sign_ed(good_claims())),
                Algorithm::ES256 => (json!({"keys":[ec_jwk()]}), sign_ec(good_claims())),
                Algorithm::ES384 => (json!({"keys":[ec384_jwk()]}), sign_ec384(good_claims())),
                _ => {
                    let mut h = Header::new(*alg);
                    h.kid = Some("test-kid".into());
                    let mut jwk = fx.jwk.clone();
                    jwk["alg"] = json!(name);
                    (
                        json!({"keys":[jwk]}),
                        encode(&h, &good_claims(), &rsa).unwrap(),
                    )
                }
            };
            let cfg = cfg_with(&[&name]);
            let endpoints = OidcEndpoints::new(&cfg);
            let store = JwksStore::new(endpoints.jwks(), reqwest::Client::new(), 60);
            JwtValidator::new(&cfg, &endpoints, store)
                .unwrap_or_else(|e| panic!("public new refused {name}: {e}"));
            let v = validator_with_keys(cfg, keys).await;
            let vt = v
                .validate(&token)
                .await
                .unwrap_or_else(|e| panic!("{name}: {e}"));
            assert_eq!(vt.subject, "s1", "{name}");
        }
        let names: Vec<String> = SUPPORTED_SIGNATURE_ALGORITHMS
            .iter()
            .map(|a| format!("{a:?}"))
            .collect();
        assert_eq!(
            names,
            [
                "RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "EdDSA"
            ]
        );
    }

    /// RFC 6979 부록 A.2.6 의 P-384 키 — 공개된 시험 벡터라 비밀이 아니다.
    const EC_P384_D: &str = "6B9D3DAD2E1B8C1C05B19875B6659F4DE23C3B667BF297BA9AA47740787137D896D5724E4C70A825F872C9EA60D2EDF5";
    const EC_P384_X: &str = "EC3A4E415B4E19A4568618029F427FA5DA9A8BC4AE92E02E06AAE5286B300C64DEF8F0EA9055866064A254515480BC13";
    const EC_P384_Y: &str = "8015D9B72D7D57244EA8EF9AC0C621896708A59367F9DFB9F54CA84B3F1C9DB1288B231C3AE0D4FE7344FD2533264720";

    fn ec384_jwk() -> serde_json::Value {
        json!({ "kty":"EC","crv":"P-384","kid":"ec384-kid","use":"sig","alg":"ES384",
                "x": b64(&unhex(EC_P384_X)), "y": b64(&unhex(EC_P384_Y)) })
    }

    fn sign_ec384(claims: serde_json::Value) -> String {
        // PKCS#8(RFC 5208) 안의 ECPrivateKey(RFC 5915, 공개키 생략) — secp384r1.
        let mut der = unhex("304e020100301006072a8648ce3d020106052b81040022043730350201010430");
        der.extend(unhex(EC_P384_D));
        let mut h = Header::new(Algorithm::ES384);
        h.kid = Some("ec384-kid".into());
        encode(&h, &claims, &EncodingKey::from_ec_der(&der)).unwrap()
    }

    // ── 브리프 7개: 정상 통과 + 핵심 강화 불변식 거부 ──────────────────────────────

    #[tokio::test]
    async fn valid_token_passes() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let vt = v
            .validate(&sign(&fx, good_claims(), "test-kid"))
            .await
            .unwrap();
        assert_eq!(vt.subject, "s1");
        assert!(vt.audience.contains(&"it-client".to_string()));
        assert_eq!(vt.issuer, "http://kc:8080/realms/it-realm");
    }

    // sub 없는 토큰도 통과하고 subject 는 "" 이다 — 부재 표현은 언어마다 갈린다(java · kotlin · python · ruby 는
    // null/None/nil, 나머지 다섯은 ""). 통일은 공개 표면 변경이라 cross-language-surface-divergence 가 소유한다.
    #[tokio::test]
    async fn sub_absent_token_validates_with_empty_subject() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut c = good_claims();
        c.as_object_mut().unwrap().remove("sub");
        let vt = v.validate(&sign(&fx, c, "test-kid")).await.unwrap();
        assert!(!vt.claims.contains_key("sub"));
        assert_eq!(vt.subject, "");
    }

    #[tokio::test]
    async fn rejects_wrong_issuer() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut c = good_claims();
        c["iss"] = json!("http://evil/realms/it-realm");
        assert!(matches!(
            v.validate(&sign(&fx, c, "test-kid")).await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    /// frontend_url 을 준 endpoints 의 검증기는 issuer 하나만 받는다 — frontend issuer 의 토큰(access · id_token)은 통과하고
    /// server_url issuer 의 토큰은 거부한다(대체 목록 없음).
    #[tokio::test]
    async fn frontend_url_validator_accepts_only_the_frontend_issuer() {
        let fx = make_key();
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/certs"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"keys":[fx.jwk]})))
            .mount(&server)
            .await;
        let cfg = KeycloakConfig::new("http://kc:8080", "my realm", "it-client").unwrap();
        let endpoints =
            OidcEndpoints::with_frontend_url(&cfg, "https://kc-public.example:18481/").unwrap();
        let store = JwksStore::new(
            format!("{}/certs", server.uri()),
            reqwest::Client::new(),
            60,
        );
        let v = JwtValidator::new(&cfg, &endpoints, store).unwrap();
        let front = "https://kc-public.example:18481/realms/my%20realm";
        let back = "http://kc:8080/realms/my%20realm";
        let access = |iss: &str| {
            let mut c = good_claims();
            c["iss"] = json!(iss);
            sign(&fx, c, "test-kid")
        };
        let id_token = |iss: &str| {
            let mut c = good_claims();
            c["iss"] = json!(iss);
            c["typ"] = json!("ID");
            c["aud"] = json!("it-client");
            sign(&fx, c, "test-kid")
        };
        let vt = v.validate(&access(front)).await.expect("frontend issuer");
        assert_eq!(vt.issuer, front);
        let vt = v
            .validate_id_token(&id_token(front), "it-client")
            .await
            .expect("frontend issuer id_token");
        assert_eq!(vt.issuer, front);
        assert!(matches!(
            v.validate(&access(back)).await,
            Err(KeycloakError::TokenValidation(_))
        ));
        assert!(matches!(
            v.validate_id_token(&id_token(back), "it-client").await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    /// realm `my realm` — Keycloak 의 `iss` 는 `{server}/realms/my%20realm` 이다(실측). 그것을 받고, 날것 realm 으로 만든
    /// `{server}/realms/my realm` 은 거부한다(정확 일치 규칙은 그대로).
    #[tokio::test]
    async fn realm_issuer_segment_validator_compares_the_encoded_issuer() {
        let fx = make_key();
        let cfg = KeycloakConfig::new("http://kc:8080", "my realm", "it-client").unwrap();
        let v = validator_for_config(&fx, cfg).await;
        let mut c = good_claims();
        c["iss"] = json!("http://kc:8080/realms/my%20realm");
        let vt = v
            .validate(&sign(&fx, c, "test-kid"))
            .await
            .expect("the encoded issuer is the realm's issuer");
        assert_eq!(vt.issuer, "http://kc:8080/realms/my%20realm");
        let mut raw = good_claims();
        raw["iss"] = json!("http://kc:8080/realms/my realm");
        assert!(matches!(
            v.validate(&sign(&fx, raw, "test-kid")).await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    #[tokio::test]
    async fn rejects_aud_not_containing_client() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut c = good_claims();
        c["aud"] = json!(["other-client"]);
        assert!(matches!(
            v.validate(&sign(&fx, c, "test-kid")).await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    /// expected_audience 미설정(기본): 기대 aud는 client_id — 기존 동작 그대로.
    #[tokio::test]
    async fn expected_audience_unset_falls_back_to_client_id() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        // aud에 client_id가 있으면 통과.
        assert!(
            v.validate(&sign(&fx, good_claims(), "test-kid"))
                .await
                .is_ok()
        );
        // 없으면 여전히 거부.
        let mut c = good_claims();
        c["aud"] = json!(["api://orders"]);
        assert!(matches!(
            v.validate(&sign(&fx, c, "test-kid")).await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    /// expected_audience 를 정확히 `""` 로 두면 미설정과 같다 — 기대 aud 는 client_id 다(`with_expected_audience("")` 든
    /// 필드 `Some("")` 든). 공백만(`" "`)은 그대로 값이라 client_id 토큰을 거부한다.
    #[tokio::test]
    async fn expected_audience_empty_falls_back_to_client_id() {
        let fx = make_key();
        let base = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
        let mut field = base.clone();
        field.expected_audience = Some(String::new());
        for cfg in [base.clone().with_expected_audience(""), field] {
            let v = validator_for_config(&fx, cfg).await;
            assert!(
                v.validate(&sign(&fx, good_claims(), "test-kid"))
                    .await
                    .is_ok(),
                "aud containing client_id must pass under expected_audience \"\""
            );
            let mut c = good_claims();
            c["aud"] = json!(["api://orders"]);
            assert!(matches!(
                v.validate(&sign(&fx, c, "test-kid")).await,
                Err(KeycloakError::TokenValidation(_))
            ));
        }
        let v = validator_for_config(&fx, base.with_expected_audience(" ")).await;
        assert!(matches!(
            v.validate(&sign(&fx, good_claims(), "test-kid")).await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    /// id_token 경로의 공통 검증(`validate_for_audience` — `validate_id_token` 이 그 뒤에 azp 를 본다)은 재정의가 걸린
    /// 검증기에서도 **넘겨받은 aud** 를 본다 — 재정의 값이 아니다(OIDC Core §2 · §3.1.3.7: id_token `aud` 는 client_id 를
    /// 담아야 한다).
    #[tokio::test]
    async fn validate_for_audience_checks_the_given_audience_not_the_override() {
        let fx = make_key();
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
            .unwrap()
            .with_expected_audience("api://orders");
        let v = validator_for_config(&fx, cfg).await;
        // client_id 를 담은 id_token 은 통과한다(재정의 값이 없어도).
        let vt = v
            .validate_for_audience(&sign(&fx, good_claims(), "test-kid"), "it-client")
            .await
            .expect("aud contains the client id");
        assert_eq!(vt.subject, "s1");
        // 재정의 값**만** 담은 토큰은 거부한다 — 재정의가 client_id 를 대신하지 않는다.
        let mut c = good_claims();
        c["aud"] = json!(["api://orders", "account"]);
        match v
            .validate_for_audience(&sign(&fx, c, "test-kid"), "it-client")
            .await
        {
            Err(KeycloakError::TokenValidation(m)) => {
                assert_eq!(m, "token verification failed: audience mismatch")
            }
            other => panic!("expected an audience mismatch, got {other:?}"),
        }
        // 대조군 — 같은 검증기의 `validate()` 는 재정의를 그대로 쓴다(두 경로가 갈렸음을 보인다).
        assert!(
            v.validate(&sign(&fx, good_claims(), "test-kid"))
                .await
                .is_err()
        );
    }

    /// id_token 경로의 나머지 강화는 `validate()` 와 **같은 블록**(`validate_for_audience`)이다 — 재정의 아래에서도
    /// iss 정확·alg 핀·exp 필수·스큐(30)·nbf 가 그대로 걸린다. 그 블록에서는 aud 인자만 다르다(종류별 검사 — access 의
    /// typ · id_token 의 azp — 는 두 진입점이 그 뒤에 더한다).
    #[tokio::test]
    async fn validate_for_audience_keeps_every_other_check_under_an_override() {
        let fx = make_key();
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
            .unwrap()
            .with_expected_audience("api://orders");
        let v = validator_for_config(&fx, cfg).await;
        let rejected = |what: &'static str| {
            move |r: Result<ValidatedToken>| match r {
                Err(KeycloakError::TokenValidation(m)) => m,
                other => panic!("{what} MUST be rejected, got {other:?}"),
            }
        };

        let mut c = good_claims();
        c["iss"] = json!("http://kc:8080/realms/it-realm-evil");
        let m = rejected("issuer superstring")(
            v.validate_for_audience(&sign(&fx, c, "test-kid"), "it-client")
                .await,
        );
        assert_eq!(m, "token verification failed: issuer mismatch");

        let mut h = Header::new(Algorithm::HS256);
        h.kid = Some("test-kid".into());
        let forged = encode(
            &h,
            &good_claims(),
            &EncodingKey::from_secret(fx.pub_pem.as_bytes()),
        )
        .unwrap();
        let m =
            rejected("HS256 alg confusion")(v.validate_for_audience(&forged, "it-client").await);
        assert_eq!(m, "token verification failed: algorithm not allowed");

        let mut c = good_claims();
        c.as_object_mut().unwrap().remove("exp");
        let m = rejected("missing exp")(
            v.validate_for_audience(&sign(&fx, c, "test-kid"), "it-client")
                .await,
        );
        assert_eq!(m, "token verification failed: missing required claim");

        let mut c = good_claims();
        c["exp"] = json!(now() - 45);
        let m = rejected("exp beyond the 30s skew")(
            v.validate_for_audience(&sign(&fx, c, "test-kid"), "it-client")
                .await,
        );
        assert_eq!(m, "token verification failed: expired");

        let mut c = good_claims();
        c["nbf"] = json!(now() + 3600);
        let m = rejected("future nbf")(
            v.validate_for_audience(&sign(&fx, c, "test-kid"), "it-client")
                .await,
        );
        assert_eq!(m, "token verification failed: not yet valid (nbf)");

        // 스큐는 양쪽이다 — 30초 안쪽의 만료는 여전히 통과한다(검사가 더 좁아지지도 않았다).
        let mut c = good_claims();
        c["exp"] = json!(now() - 10);
        assert!(
            v.validate_for_audience(&sign(&fx, c, "test-kid"), "it-client")
                .await
                .is_ok()
        );
    }

    /// expected_audience 설정: 기대 aud가 client_id를 *대체*한다(리소스 서버 케이스 —
    /// aud가 요청 클라이언트가 아니라 API 이름인 토큰).
    #[tokio::test]
    async fn expected_audience_overrides_client_id() {
        let fx = make_key();
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
            .unwrap()
            .with_expected_audience("api://orders");
        let v = validator_for_config(&fx, cfg).await;
        let mut c = good_claims();
        c["aud"] = json!(["api://orders", "account"]);
        assert!(v.validate(&sign(&fx, c, "test-kid")).await.is_ok());
        // client_id만 담은 토큰은 거부 — 추가가 아니라 대체임을 증명.
        assert!(matches!(
            v.validate(&sign(&fx, good_claims(), "test-kid")).await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    #[tokio::test]
    async fn rejects_expired() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut c = good_claims();
        c["exp"] = json!(now() - 100);
        assert!(matches!(
            v.validate(&sign(&fx, c, "test-kid")).await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    #[tokio::test]
    async fn rejects_missing_exp() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut c = good_claims();
        c.as_object_mut().unwrap().remove("exp");
        assert!(matches!(
            v.validate(&sign(&fx, c, "test-kid")).await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    #[tokio::test]
    async fn rejects_unknown_kid() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        assert!(matches!(
            v.validate(&sign(&fx, good_claims(), "other-kid")).await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    #[tokio::test]
    async fn rejects_tampered_signature() {
        let fx = make_key();
        let other = make_key(); // 다른 키로 서명 → JWKS의 키로 검증 실패
        let v = validator_for(&fx).await;
        let tampered = sign(&other, good_claims(), "test-kid");
        assert!(matches!(
            v.validate(&tampered).await,
            Err(KeycloakError::TokenValidation(_))
        ));
    }

    // ── 보안 프로브 5개: 실제 공격 토큰을 구성해 거부를 증명(보안리뷰 선반영) ──────────

    /// RS256→HS256 알고리즘 혼동 공격: 서버 공개키(PEM 텍스트)를 HMAC 비밀로 삼아
    /// HS256으로 유효 서명한 토큰. 기본 핀(RS256)이 서명검증 이전에 헤더 alg를 거부해야 한다(jsonwebtoken 11.1
    /// `decoding.rs` 의 `decode` 첫 검사 — 허용 목록에 헤더 alg 가 없으면 InvalidAlgorithm).
    #[tokio::test]
    async fn rejects_alg_confusion_hs256_with_rsa_pubkey() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut h = Header::new(Algorithm::HS256);
        h.kid = Some("test-kid".into()); // 정상 kid로 위장 → JWKS의 RSA 키를 로드하게 유도
        let ek = EncodingKey::from_secret(fx.pub_pem.as_bytes()); // 공개키 텍스트 = HMAC 비밀(고전 공격)
        let token = encode(&h, &good_claims(), &ek).unwrap();
        assert!(
            matches!(
                v.validate(&token).await,
                Err(KeycloakError::TokenValidation(_))
            ),
            "HS256 alg-confusion token MUST be rejected by the RS256 pin"
        );
    }

    /// 키셋 본문을 그대로 내는 JWKS 로 검증기를 만든다(`validator_for_config` 의 키셋 주입 변형).
    async fn validator_with_keys(cfg: KeycloakConfig, keys: serde_json::Value) -> JwtValidator {
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/certs"))
            .respond_with(ResponseTemplate::new(200).set_body_json(keys))
            .mount(&server)
            .await;
        let endpoints = OidcEndpoints::new(&cfg);
        let jwks_uri = format!("{}/certs", Box::leak(Box::new(server)).uri());
        let store = JwksStore::new(jwks_uri, reqwest::Client::new(), 60);
        JwtValidator::build(&cfg, &endpoints, store, true).unwrap() // HS 를 둔 설정도(시험 이음매)
    }

    fn hs_only() -> KeycloakConfig {
        KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
            .unwrap()
            .with_signature_algorithms(vec!["HS256".to_string()])
    }

    /// ⚠️ JWKS 의 대칭(`oct`) 키는 검증 키가 아니다 — JWKS 는 공개 문서라 그 안의 대칭 키는 비밀이 아니다. HS256 을 허용한
    /// 설정에서 그 키로 서명한 위조 토큰이 통과했다(등록부 jwks-oct-key-usable-with-hs · 아홉 언어 실측은 PR 본문). Keycloak 은
    /// oct 를 내지 않는다. 칸은 `HS256` 만 허용한 설정이다(계열을 섞은 설정은 `mixed_family_config_*` 가 잰다). kid 없는 칸은
    /// 수정 전에도 거부됐다(이 SDK 는 kid 로 키를 고른다) — 아홉 언어가 같은 세 모양을 잰다.
    #[tokio::test]
    async fn jwks_oct_key_is_never_a_verification_key() {
        let secret = b"0123456789abcdef0123456789abcdef";
        for (name, member, kid) in [
            (
                "kid · alg",
                json!({"kid":"hk","alg":"HS256","use":"sig"}),
                Some("hk"),
            ),
            ("alg 없음", json!({"kid":"hk"}), Some("hk")),
            ("kid 없음", json!({"alg":"HS256","use":"sig"}), None),
        ] {
            let fx = make_key();
            let mut oct = json!({"kty":"oct","k":b64(secret)});
            oct.as_object_mut()
                .unwrap()
                .extend(member.as_object().unwrap().clone());
            let v = validator_with_keys(hs_only(), json!({"keys":[oct, fx.jwk]})).await;
            let mut h = Header::new(Algorithm::HS256);
            h.kid = kid.map(String::from);
            let mut c = good_claims();
            c["sub"] = json!("attacker");
            let forged = encode(&h, &c, &EncodingKey::from_secret(secret)).unwrap();
            assert!(
                matches!(
                    v.validate(&forged).await,
                    Err(KeycloakError::TokenValidation(_))
                ),
                "{name}: JWKS 의 oct 키로 서명한 위조 토큰이 통과했다"
            );
        }
    }

    /// 고정 — HS 를 허용해도 RSA 공개키(PEM 텍스트)를 HMAC 비밀로 쓴 RS→HS 혼동은 거부된다. 지금은 키를 찾기 전의 HS 거부가
    /// 먼저 받는다(`hs_is_refused_before_any_key_lookup_even_when_allowed`) — 그 뒤의 jsonwebtoken 키 계열 · alg 결합은 이
    /// 경로에서 닿지 않는 겹친 방어다.
    #[tokio::test]
    async fn rsa_public_key_as_hmac_secret_is_rejected_even_with_hs_allowed() {
        let fx = make_key();
        let v = validator_with_keys(hs_only(), json!({"keys":[fx.jwk]})).await;
        let mut h = Header::new(Algorithm::HS256);
        h.kid = Some("test-kid".into());
        let forged = encode(
            &h,
            &good_claims(),
            &EncodingKey::from_secret(fx.pub_pem.as_bytes()),
        )
        .unwrap();
        assert!(
            matches!(
                v.validate(&forged).await,
                Err(KeycloakError::TokenValidation(_))
            ),
            "RSA 공개키를 HMAC 비밀로 쓴 HS256 토큰이 통과했다"
        );
    }

    /// ⚠️ HS(대칭) 서명은 설정이 허용해도 **키를 찾기 전에** 거부한다(등록부 hs-refusal-rests-on-libraries) — 검증 키는
    /// JWKS(공개 문서)에서만 오므로 HMAC 비밀이 될 수 있는 것은 공개된 값뿐이다. kid 는 JWKS 에 있는 RSA 키를 가리키고,
    /// 검증기는 콜드라 키 조회는 곧 `/certs` 요청이다. 허용 목록 밖의 HS 는 지금의 길과 문구(jsonwebtoken 의 핀)에 남는다.
    #[tokio::test]
    async fn hs_is_refused_before_any_key_lookup_even_when_allowed() {
        let fx = make_key();
        let secret = [7u8; 64];
        for (alg, name) in [
            (Algorithm::HS256, "HS256"),
            (Algorithm::HS384, "HS384"),
            (Algorithm::HS512, "HS512"),
        ] {
            let mut h = Header::new(alg);
            h.kid = Some("test-kid".into());
            let forged = encode(&h, &good_claims(), &EncodingKey::from_secret(&secret)).unwrap();
            let (v, server) =
                validator_and_idp_with(&fx, cfg_with(&["RS256", "HS256", "HS384", "HS512"])).await;
            let got = v.validate(&forged).await.map(|vt| vt.subject);
            let hits = certs_requests(server).await;
            let want = format!("algorithm not allowed: {name} (a JWKS holds public keys only)");
            assert!(
                matches!(&got, Err(KeycloakError::TokenValidation(m)) if *m == want) && hits == 0,
                "{name}: want TokenValidation({want:?}) and 0 /certs requests, got {got:?} and {hits}"
            );
            assert_eq!(
                got.unwrap_err().to_string(),
                format!("token validation error: {want}")
            );
            // 허용 목록 밖이면 지금의 문구 그대로다.
            let pinned = validator_for(&fx).await;
            let got = pinned.validate(&forged).await.map(|vt| vt.subject);
            assert!(
                matches!(&got, Err(KeycloakError::TokenValidation(m))
                    if m == "token verification failed: algorithm not allowed"),
                "{name} outside the allowlist: {got:?}"
            );
            // 대조 — 같은 검증기가 그 RSA 키로 서명한 RS256 토큰은 통과시키고, 그때 /certs 를 부른다(계수기가 살아 있다).
            let vt = v
                .validate(&sign(&fx, good_claims(), "test-kid"))
                .await
                .unwrap_or_else(|e| panic!("{name} control: {e}"));
            assert_eq!(vt.subject, "s1");
            assert_eq!(certs_requests(server).await, 1, "{name}: control fetch");
        }
    }

    /// 길이 상한이 HS 거부보다 먼저다 — HS256 을 허용한 설정에서 상한을 넘은 HS256 토큰은 HS 의 문구가 아니라 상한의 문구로,
    /// 헤더 디코드 · `/certs` 요청 전에 거부된다. 토큰은 헤더를 읽을 수 있는 진짜 HS256 토큰이라 HS 거부가 상한보다 앞에 오면
    /// 그 문구가 나온다. access 와 코드 교환의 id_token 경로(`validate_id_token`) 둘 다다.
    #[tokio::test]
    async fn hs_token_over_the_cap_is_refused_by_the_cap_before_the_hs_refusal() {
        let fx = make_key();
        let mut h = Header::new(Algorithm::HS256);
        h.kid = Some("test-kid".into());
        let mut c = good_claims();
        c["pad"] = json!("x".repeat(JWT_MAX_BYTES * 3 / 4));
        let over = encode(&h, &c, &EncodingKey::from_secret(&[7u8; 64])).unwrap();
        assert!(over.len() > JWT_MAX_BYTES, "fixture: {} bytes", over.len());
        let (v, server) = validator_and_idp_with(&fx, cfg_with(&["RS256", "HS256"])).await;
        let access = v.validate(&over).await.map(|vt| vt.subject);
        let id_token = v
            .validate_id_token(&over, "it-client")
            .await
            .map(|vt| vt.subject);
        for (name, got) in [("access", access), ("id_token", id_token)] {
            assert!(
                matches!(&got, Err(KeycloakError::TokenValidation(m)) if m == "token exceeds 256000 bytes"),
                "{name}: want the cap's refusal, got {got:?}"
            );
        }
        assert_eq!(
            certs_requests(server).await,
            0,
            "a token refused by the cap must not reach the IdP"
        );
    }

    /// RFC 8032 §7.1 TEST 1 의 Ed25519 키 — 공개된 시험 벡터라 비밀이 아니다(EC · Ed 키 생성 의존을 더하지 않는다).
    const ED25519_TEST1_SEED: &str =
        "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60";
    const ED25519_TEST1_PUBLIC: &str =
        "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a";

    fn unhex(s: &str) -> Vec<u8> {
        (0..s.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
            .collect()
    }

    fn ed_jwk() -> serde_json::Value {
        json!({ "kty":"OKP","crv":"Ed25519","kid":"ed-kid","use":"sig","alg":"EdDSA",
                "x": b64(&unhex(ED25519_TEST1_PUBLIC)) })
    }

    fn sign_ed(claims: serde_json::Value) -> String {
        // PKCS#8 v1(RFC 8410 §7) — jsonwebtoken 의 `from_ed_der` 는 PKCS#8 DER 를 받는다.
        let mut der = unhex("302e020100300506032b657004220420");
        der.extend(unhex(ED25519_TEST1_SEED));
        let mut h = Header::new(Algorithm::EdDSA);
        h.kid = Some("ed-kid".into());
        encode(&h, &claims, &EncodingKey::from_ed_der(&der)).unwrap()
    }

    /// RFC 7515 부록 A.3 의 P-256 예시 키 — 공개된 예시라 비밀이 아니다(d 만으로 계산한 공개점이 x · y 와 같다 — 대조군
    /// 있는 측정으로 확인).
    const EC_P256_X: &str = "f83OJ3D2xF1Bg8vub9tLe1gHMzV76e8Tus9uPHvRVEU";
    const EC_P256_Y: &str = "x_FEzRu9m36HLN_tue659LNpXW6pCyStikYjKIWI5a0";
    const EC_P256_D: &str = "jpsQnnGQmL-YBIffH1136cspYG6-0iY7X1fCE9-E9LI";

    fn ec_jwk() -> serde_json::Value {
        json!({ "kty":"EC","crv":"P-256","kid":"ec-kid","use":"sig","alg":"ES256","x":EC_P256_X,"y":EC_P256_Y })
    }

    fn sign_ec(claims: serde_json::Value) -> String {
        // PKCS#8(RFC 5208) 안의 ECPrivateKey(RFC 5915, 공개키 생략) — jsonwebtoken 의 `from_ec_der` 는 PKCS#8 DER 를 받는다.
        let mut der =
            unhex("3041020100301306072a8648ce3d020106082a8648ce3d030107042730250201010420");
        der.extend(
            base64::engine::general_purpose::URL_SAFE_NO_PAD
                .decode(EC_P256_D)
                .unwrap(),
        );
        let mut h = Header::new(Algorithm::ES256);
        h.kid = Some("ec-kid".into());
        encode(&h, &claims, &EncodingKey::from_ec_der(&der)).unwrap()
    }

    fn cfg_with(algs: &[&str]) -> KeycloakConfig {
        KeycloakConfig::new("http://kc:8080", "it-realm", "it-client")
            .unwrap()
            .with_signature_algorithms(algs.iter().map(|s| s.to_string()).collect())
    }

    /// ⚠️ 계열을 섞은 설정에서도 키 계열에 맞는 토큰은 통과한다 — jsonwebtoken 은 설정한 알고리즘 **전부**가 헤더 alg 의
    /// 계열과 같기를 요구해, RS256 + ES256 · + EdDSA · + HS256 이면 정상 토큰까지 「algorithm not allowed」 였다(등록부
    /// rust-mixed-family-algorithms-reject-all). RSA · Ed25519 · P-256 세 키로 잰다 — 하나만 재면 계열을 상수로 박은
    /// 구현이나 한 계열만 예외로 둔 구현이 통과한다(레그 실측: EC 칸이 없을 때 EC 만 되돌린 변이가 살았다).
    #[tokio::test]
    async fn mixed_family_config_validates_a_token_of_the_key_family() {
        let fx = make_key();
        for algs in [
            &["RS256", "ES256"][..],
            &["ES256", "RS256"],
            &["RS256", "EdDSA"],
            &["RS256", "HS256"],
            &["HS256", "ES384", "EdDSA", "RS256"],
            &["PS256", "RS384", "RS256"], // 같은 계열끼리 — 고치기 전에도 통과했다(퇴행 대조)
        ] {
            let v = validator_for_config(&fx, cfg_with(algs)).await;
            let vt = v
                .validate(&sign(&fx, good_claims(), "test-kid"))
                .await
                .unwrap_or_else(|e| panic!("RSA 키 · {algs:?}: {e}"));
            assert_eq!(vt.subject, "s1");
        }
        for algs in [&["RS256", "EdDSA"][..], &["EdDSA", "ES256"], &["EdDSA"]] {
            let v = validator_with_keys(cfg_with(algs), json!({"keys":[ed_jwk()]})).await;
            let vt = v
                .validate(&sign_ed(good_claims()))
                .await
                .unwrap_or_else(|e| panic!("Ed25519 키 · {algs:?}: {e}"));
            assert_eq!(vt.subject, "s1");
        }
        for algs in [
            &["RS256", "ES256"][..],
            &["ES256", "RS256"],
            &["RS256", "EdDSA", "HS256", "ES384", "ES256"],
        ] {
            let v = validator_with_keys(cfg_with(algs), json!({"keys":[ec_jwk()]})).await;
            let vt = v
                .validate(&sign_ec(good_claims()))
                .await
                .unwrap_or_else(|e| panic!("P-256 키 · {algs:?}: {e}"));
            assert_eq!(vt.subject, "s1");
        }
    }

    /// 대조 — 계열로 거르는 것이 핀을 넓히지 않는다. 섞은 설정에서도 (a) 같은 계열이지만 설정에 없는 alg(RS384) ·
    /// (b) 키와 계열이 다른 헤더 alg(HS256 — RSA 공개키 PEM 을 HMAC 비밀로 쓴 고전 혼동. HS 는 키를 찾기 전의 거부가 받으므로
    /// 문구가 그것이다)는 거부하고, (c) 키 계열의 alg 가
    /// 설정에 하나도 없으면(ES256 + EdDSA · RSA 키) 「algorithm not allowed」다. (d) Ed25519 키도 핀에 EdDSA 가 없으면 ·
    /// (e) P-256 키도 핀 밖 ES256(RS256 만 · ES384 + RS256)이면 · (f) 기본 핀(RS256)에서 같은 계열의 PS256 · RS384 도
    /// 거부한다 — (d)–(f) 는 레그가 「모든 시험을 통과하며 핀을 넓히는 변이」로 찾은 자리다.
    #[tokio::test]
    async fn mixed_family_config_keeps_the_algorithm_pin() {
        let fx = make_key();
        let not_allowed = "token verification failed: algorithm not allowed";

        let v = validator_for_config(&fx, cfg_with(&["RS256", "ES256"])).await;
        let mut h = Header::new(Algorithm::RS384);
        h.kid = Some("test-kid".into());
        let rs384 = encode(
            &h,
            &good_claims(),
            &EncodingKey::from_rsa_pem(fx.priv_pem.as_bytes()).unwrap(),
        )
        .unwrap();
        let got = v.validate(&rs384).await;
        assert!(
            matches!(&got, Err(KeycloakError::TokenValidation(m)) if m == not_allowed),
            "(a) {got:?}"
        );

        let v = validator_for_config(&fx, cfg_with(&["RS256", "HS256"])).await;
        let mut h = Header::new(Algorithm::HS256);
        h.kid = Some("test-kid".into());
        let forged = encode(
            &h,
            &good_claims(),
            &EncodingKey::from_secret(fx.pub_pem.as_bytes()),
        )
        .unwrap();
        let got = v.validate(&forged).await;
        assert!(
            matches!(&got, Err(KeycloakError::TokenValidation(m))
                if m == "algorithm not allowed: HS256 (a JWKS holds public keys only)"),
            "(b) {got:?}"
        );

        let v = validator_for_config(&fx, cfg_with(&["ES256", "EdDSA"])).await;
        let got = v.validate(&sign(&fx, good_claims(), "test-kid")).await;
        assert!(
            matches!(&got, Err(KeycloakError::TokenValidation(m)) if m == not_allowed),
            "(c) {got:?}"
        );

        let v =
            validator_with_keys(cfg_with(&["RS256", "ES256"]), json!({"keys":[ed_jwk()]})).await;
        let got = v.validate(&sign_ed(good_claims())).await;
        assert!(
            matches!(&got, Err(KeycloakError::TokenValidation(m)) if m == not_allowed),
            "(d) {got:?}"
        );

        for algs in [&["RS256"][..], &["ES384", "RS256"]] {
            let v = validator_with_keys(cfg_with(algs), json!({"keys":[ec_jwk()]})).await;
            let got = v.validate(&sign_ec(good_claims())).await;
            assert!(
                matches!(&got, Err(KeycloakError::TokenValidation(m)) if m == not_allowed),
                "(e) {algs:?} {got:?}"
            );
        }

        let v = validator_for(&fx).await;
        for alg in [Algorithm::PS256, Algorithm::RS384] {
            let mut h = Header::new(alg);
            h.kid = Some("test-kid".into());
            let t = encode(
                &h,
                &good_claims(),
                &EncodingKey::from_rsa_pem(fx.priv_pem.as_bytes()).unwrap(),
            )
            .unwrap();
            let got = v.validate(&t).await;
            assert!(
                matches!(&got, Err(KeycloakError::TokenValidation(m)) if m == not_allowed),
                "(f) {alg:?} {got:?}"
            );
        }
    }

    /// alg="none" 무서명 토큰: 헤더를 직접 base64url 조립(jsonwebtoken은 none을 인코딩하지 않음).
    /// Algorithm enum에 none 변형이 없어 decode_header에서 구조적으로 거부된다.
    #[tokio::test]
    async fn rejects_none_alg() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let header = json!({ "alg":"none", "typ":"JWT", "kid":"test-kid" });
        let token = format!(
            "{}.{}.",
            b64(header.to_string().as_bytes()),
            b64(good_claims().to_string().as_bytes())
        );
        assert!(
            matches!(
                v.validate(&token).await,
                Err(KeycloakError::TokenValidation(_))
            ),
            "alg=none token MUST be rejected"
        );
    }

    /// iss 접미사 공격: 기대 issuer + 접미사("...it-realm-evil"). set_issuer는 정확 일치이므로
    /// 접두/부분 매칭으로 통과해서는 안 된다.
    #[tokio::test]
    async fn rejects_issuer_superstring() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut c = good_claims();
        c["iss"] = json!("http://kc:8080/realms/it-realm-evil");
        assert!(
            matches!(
                v.validate(&sign(&fx, c, "test-kid")).await,
                Err(KeycloakError::TokenValidation(_))
            ),
            "issuer superstring MUST be rejected (exact match, not prefix)"
        );
    }

    /// aud 부분문자열 공격: aud=["it-client-evil"]는 "it-client"를 부분문자열로 포함하지만
    /// set_audience는 집합 정확 멤버십이므로 거부되어야 한다.
    #[tokio::test]
    async fn rejects_aud_substring() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut c = good_claims();
        c["aud"] = json!(["it-client-evil"]);
        assert!(
            matches!(
                v.validate(&sign(&fx, c, "test-kid")).await,
                Err(KeycloakError::TokenValidation(_))
            ),
            "aud substring MUST be rejected (exact set-membership, not substring)"
        );
    }

    /// 미래 nbf: 유효 서명이지만 nbf=now+3600. validate_nbf=true가 활성이어야 거부된다
    /// (jsonwebtoken 기본 false이므로 강화가 없으면 이 토큰은 통과한다 — 강화 활성 증명).
    #[tokio::test]
    async fn rejects_future_nbf() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut c = good_claims();
        c["nbf"] = json!(now() + 3600);
        assert!(
            matches!(
                v.validate(&sign(&fx, c, "test-kid")).await,
                Err(KeycloakError::TokenValidation(_))
            ),
            "future nbf MUST be rejected (validate_nbf=true active)"
        );
    }

    // ── 보안 하드닝 리뷰 후속: 악성/기형 JWKS 클래스 + 스큐 경계(리뷰 Important+Minor) ──

    /// 악성 JWKS: RSA `n`이 JSON 배열(문자열이 아님). PHP SDK 자매 구현에서 이 클래스가
    /// 일반 리뷰를 뚫고 Critical(경계 미변환 예외 누출)로 실제 배포된 전례가 있다.
    /// 핵심 불변식은 **"panic이 아니라 깨끗한 Err"**(= fail-closed)이며, 그 Err가 어느 단계에서
    /// 나오는지는 하위 크레이트의 관용에 달려 있다.
    ///
    /// ⚠️ jsonwebtoken 11.0.0에서 거부 **단계가 옮겨졌다**("JWKs with unknown key types are now
    /// deserializable"). 10.x는 `JwkSet` serde 역직렬화가 타입 불일치로 실패해 `JwksStore::fetch`가
    /// `Transport`로 흡수했지만, 11.x는 RSA 변형 매칭에 실패한 이 키를 unknown 키타입으로
    /// 역직렬화에 성공시킨다 → 세트는 파싱되고 kid도 찾히며, 한 단계 뒤 `DecodingKey::from_jwk`가
    /// 거부해 `TokenValidation`이 된다(아래 `rejects_jwks_with_invalid_base64_n`과 같은 경로).
    /// 거부 자체는 그대로이므로 fail-closed는 유지된다 — 오히려 **세트 전체가 죽지 않는** 쪽이
    /// 안전하다(`tolerates_unknown_kty_alongside_valid_key` 참고).
    #[tokio::test]
    async fn rejects_jwks_with_n_as_array() {
        let fx = make_key();
        let token = sign(&fx, good_claims(), "test-kid");
        let malformed = json!({ "keys": [ { "kty":"RSA","kid":"test-kid","use":"sig",
            "alg":"RS256","n":["not","a","string"],"e":"AQAB" } ] });
        let v = validator_with_raw_jwks(malformed).await;
        match v.validate(&token).await {
            Err(KeycloakError::TokenValidation(_)) => {} // 기대: from_jwk 거부 → 깨끗한 Err(panic 아님)
            other => panic!(
                "malformed JWKS (n as JSON array) MUST yield a clean Err(TokenValidation(_)), not panic — got {other:?}"
            ),
        }
    }

    /// jsonwebtoken 11.0.0을 수용한 **근거**를 고정하는 회귀 테스트.
    ///
    /// 10.x에서는 JWKS에 우리가 모르는 `kty` 키가 **하나라도** 섞이면 `JwkSet` 역직렬화가 통째로
    /// 실패해 같은 세트의 멀쩡한 RSA 키까지 못 쓰고 **모든 검증이 죽었다**. Keycloak이 realm에
    /// EdDSA 등 키를 추가하면 그대로 발현하는 가용성 사고다. 11.x는 미지 키타입을 관용하므로
    /// 유효한 키로 서명된 토큰은 계속 검증된다 — 이 성질이 깨지면 상향을 되돌려야 한다.
    #[tokio::test]
    async fn tolerates_unknown_kty_alongside_valid_key() {
        let fx = make_key();
        let token = sign(&fx, good_claims(), "test-kid");
        // 미지 kty 키가 유효한 RSA 키보다 **앞에** 오도록 배치(순회 중 조기 실패 방지 확인).
        let mixed = json!({ "keys": [
            { "kty":"OKP","kid":"future-kid","use":"sig","alg":"EdDSA","crv":"Ed25519","x":"11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo" },
            fx.jwk,
        ] });
        let v = validator_with_raw_jwks(mixed).await;
        let out = v.validate(&token).await;
        assert!(
            out.is_ok(),
            "unknown-kty key in the set MUST NOT disable the valid RSA key — got {out:?}"
        );
        assert_eq!(out.unwrap().subject, "s1");
    }

    /// 악성 JWKS: RSA `n`이 문법적으로 유효한 JSON 문자열이지만 base64url이 아니다.
    /// `JwkSet` 역직렬화는 통과(String 타입 일치)하지만 `DecodingKey::from_jwk`의 base64
    /// 디코드 단계에서 실패한다 — `JwtValidator::validate`가 이를 `KeycloakError::TokenValidation`
    /// 으로 흡수해야 한다(panic/unwrap 없이).
    #[tokio::test]
    async fn rejects_jwks_with_invalid_base64_n() {
        let fx = make_key();
        let token = sign(&fx, good_claims(), "test-kid");
        let malformed = json!({ "keys": [ { "kty":"RSA","kid":"test-kid","use":"sig",
            "alg":"RS256","n":"!!!not-base64!!!","e":"AQAB" } ] });
        let v = validator_with_raw_jwks(malformed).await;
        match v.validate(&token).await {
            Err(KeycloakError::TokenValidation(_)) => {} // 기대: from_jwk 실패 → 깨끗한 TokenValidation(panic 아님)
            other => panic!(
                "malformed JWKS (n not valid base64url) MUST yield a clean Err(TokenValidation(_)), not panic — got {other:?}"
            ),
        }
    }

    /// 클록 스큐 경계: exp가 45초 전(만료). config leeway=30이므로 거부되어야 한다
    /// (jsonwebtoken 기본 leeway=60이었다면 이 토큰은 통과했을 것 — 강화된 30이 실제로
    /// 적용되고 있음을 증명, 불변식 6).
    #[tokio::test]
    async fn rejects_expired_beyond_config_skew() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut c = good_claims();
        c["exp"] = json!(now() - 45);
        assert!(
            matches!(
                v.validate(&sign(&fx, c, "test-kid")).await,
                Err(KeycloakError::TokenValidation(_))
            ),
            "exp 45s in the past MUST be rejected under configured leeway=30 \
             (jsonwebtoken's default leeway=60 would have accepted it)"
        );
    }

    // ── 지금(epoch 초)보다 큰 clock_skew 가 검증을 죽이지 않는다 (rust-clock-skew-beyond-now-panics) ──
    //
    // jsonwebtoken 11.1.0 `validation.rs` 는 `now - leeway` · `now + leeway` 를 u64 로 계산한다 — leeway 가 now 보다
    // 크면 debug 는 「attempt to subtract with overflow」로 panic 하고 release 는 감아 돌아 모든 토큰을 거부한다.
    // 그런 스큐의 뜻은 「0 보다 큰 exp 는 전부 허용 안」이다 — 검증은 그 뜻대로 끝나야 한다.

    fn cfg_with_skew(clock_skew: u64) -> KeycloakConfig {
        let mut cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
        cfg.clock_skew = clock_skew;
        cfg
    }

    #[tokio::test]
    async fn clock_skew_beyond_now_accepts_a_long_expired_token_as_the_skew_says() {
        let fx = make_key();
        let v = validator_for_config(&fx, cfg_with_skew(now() * 2)).await;
        let mut c = good_claims();
        c["exp"] = json!(1); // 1970 — 스큐(now 의 두 배) 안이다
        let got = v.validate(&sign(&fx, c, "test-kid")).await;
        assert!(
            got.is_ok(),
            "an exp within a clock_skew larger than now must pass: {got:?}"
        );
    }

    #[tokio::test]
    async fn clock_skew_beyond_now_at_u64_max_validates_without_overflow() {
        let fx = make_key();
        let v = validator_for_config(&fx, cfg_with_skew(u64::MAX)).await;
        let mut c = good_claims();
        c["nbf"] = json!(now()); // `now + leeway` 도 넘치지 않아야 한다
        let got = v.validate(&sign(&fx, c, "test-kid")).await;
        assert!(got.is_ok(), "a current token must pass: {got:?}");
    }

    #[tokio::test]
    async fn clock_skew_beyond_now_keeps_every_other_check() {
        let fx = make_key();
        let v = validator_for_config(&fx, cfg_with_skew(u64::MAX)).await;
        for (claim, value) in [
            ("iss", json!("http://kc:8080/realms/other")),
            ("aud", json!(["someone-else"])),
            ("typ", json!("Refresh")),
        ] {
            let mut c = good_claims();
            c[claim] = value;
            assert!(
                matches!(
                    v.validate(&sign(&fx, c, "test-kid")).await,
                    Err(KeycloakError::TokenValidation(_))
                ),
                "{claim} must still be checked under a clock_skew beyond now"
            );
        }
        let mut c = good_claims();
        c.as_object_mut().unwrap().remove("exp");
        assert!(
            matches!(
                v.validate(&sign(&fx, c, "test-kid")).await,
                Err(KeycloakError::TokenValidation(_))
            ),
            "exp stays required under a clock_skew beyond now"
        );
    }

    // ── 키 회전 직후 시간 초과로 끊긴 검증이 강제 재조회 창을 버리지 않는다 (jwks-forced-refetch-window-burned) ──
    //
    // 소비자가 실제로 쓰는 취소(`tokio::time::timeout`)로 본다 — 저장소 수준의 두 취소 지점(첫 poll · 비행 중)은
    // `jwks.rs` 의 `forced_refetch_cancelled_*` 가 본다. 멈춘 시계라 시간 초과는 런타임이 처음 쉴 때(IdP 응답을
    // 기다릴 때) 터진다. IdP 는 회전한 집합을 실시간 2초 늦게 준다 — 그 전에 #1 이 끊긴다.

    fn keyed(kid: &str) -> Fixture {
        let mut fx = make_key();
        fx.jwk["kid"] = json!(kid);
        fx
    }

    /// 첫 조회에 `k1` 집합, 그 뒤로는 `rotated` 를 주는 IdP 와 그것을 보는 검증기. 클라이언트에 유휴 연결 풀이
    /// 없어야 풀 정리 타이머가 없고, 멈춘 시계가 I/O 를 기다리는 동안 30초 창 너머로 자동 전진하지 않는다.
    async fn rotating_validator(
        k1: &Fixture,
        rotated: ResponseTemplate,
    ) -> (JwtValidator, &'static MockServer) {
        let server: &'static MockServer = Box::leak(Box::new(MockServer::start().await));
        Mock::given(method("GET"))
            .and(path("/certs"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"keys": [k1.jwk]})))
            .up_to_n_times(1)
            .with_priority(1)
            .mount(server)
            .await;
        Mock::given(method("GET"))
            .and(path("/certs"))
            .respond_with(rotated)
            .mount(server)
            .await;
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
        let endpoints = OidcEndpoints::new(&cfg);
        let http = reqwest::Client::builder()
            .pool_max_idle_per_host(0)
            .build()
            .unwrap();
        let store = JwksStore::new(format!("{}/certs", server.uri()), http, 30);
        (JwtValidator::new(&cfg, &endpoints, store).unwrap(), server)
    }

    async fn certs_requests(server: &MockServer) -> usize {
        server
            .received_requests()
            .await
            .expect("request recording is on")
            .iter()
            .filter(|r| r.url.path() == "/certs")
            .count()
    }

    #[tokio::test(start_paused = true)]
    async fn validation_cut_by_a_timeout_does_not_waste_the_forced_refetch_window() {
        let (k1, k2) = (keyed("k1"), keyed("k2"));
        let t1 = sign(&k1, good_claims(), "k1");
        let t2 = sign(&k2, good_claims(), "k2");
        let late = Duration::from_secs(2);

        // (a) 회전 — 창의 fetch 하나가 끝까지 돌아 k2 를 캐시에 올리므로 #2 가 받아들여진다.
        let (v, server) = rotating_validator(
            &k1,
            ResponseTemplate::new(200)
                .set_body_json(json!({"keys": [k2.jwk]}))
                .set_delay(late),
        )
        .await;
        v.validate(&t1).await.expect("warm k1 (cold load)");
        let t0 = tokio::time::Instant::now();
        let cut = tokio::time::timeout(Duration::from_millis(500), v.validate(&t2)).await;
        assert!(cut.is_err(), "#1 must be cut by its timeout, got {cut:?}");
        let ok = v
            .validate(&t2)
            .await
            .expect("#2 with the rotated key inside the window must be accepted");
        assert_eq!(ok.subject, "s1");
        assert_eq!(
            certs_requests(server).await,
            2,
            "exactly one /certs request for the window"
        );
        assert!(
            t0.elapsed() < Duration::from_secs(30),
            "#2 must run inside the window"
        );

        // (b) 장애 — 실패한 강제 fetch 는 그래도 창을 쓴다(의도된 상한). #2 는 IdP 에 가지 않고 거부된다.
        let (v, server) = rotating_validator(&k1, ResponseTemplate::new(503).set_delay(late)).await;
        v.validate(&t1).await.expect("warm k1 (cold load)");
        let t0 = tokio::time::Instant::now();
        let cut = tokio::time::timeout(Duration::from_millis(500), v.validate(&t2)).await;
        assert!(cut.is_err(), "#1 must be cut by its timeout, got {cut:?}");
        match v.validate(&t2).await {
            Err(KeycloakError::TokenValidation(m)) => {
                assert_eq!(m, "unknown kid (refetch rate-limited)")
            }
            other => panic!("a failed forced fetch must still spend the window, got {other:?}"),
        }
        assert_eq!(certs_requests(server).await, 2);
        assert!(t0.elapsed() < Duration::from_secs(30));
    }

    // ── 받는 토큰의 길이 상한(`JWT_MAX_BYTES`) — T1 은 문구와 자리(어떤 디코드·JWKS 적재보다 먼저), T2 는 경계(`>` 이지
    //    `>=` 가 아니다), T3 은 상한까지의 진짜 토큰이 여전히 통과함을 고정한다 ──

    /// `validator_for` 와 같되 IdP 를 함께 돌려준다 — 거부가 요청을 보냈는지 세는 시험용.
    async fn validator_and_idp(fx: &Fixture) -> (JwtValidator, &'static MockServer) {
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
        validator_and_idp_with(fx, cfg).await
    }

    /// `validator_and_idp` 의 config 주입 변형.
    async fn validator_and_idp_with(
        fx: &Fixture,
        cfg: KeycloakConfig,
    ) -> (JwtValidator, &'static MockServer) {
        let server: &'static MockServer = Box::leak(Box::new(MockServer::start().await));
        Mock::given(method("GET"))
            .and(path("/certs"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"keys":[fx.jwk]})))
            .mount(server)
            .await;
        let endpoints = OidcEndpoints::new(&cfg);
        let store = JwksStore::new(
            format!("{}/certs", server.uri()),
            reqwest::Client::new(),
            60,
        );
        // HS 를 둔 설정도(시험 이음매 — `build` 의 `allow_symmetric`).
        let v = JwtValidator::build(&cfg, &endpoints, store, true).unwrap();
        (v, server)
    }

    /// 픽스처 키로 서명한 **진짜** 토큰(유효 클레임) — `pad` 클레임으로 길이를 `[target-8, target]` 에 맞춘다.
    fn sign_padded(fx: &Fixture, target: usize) -> String {
        let mut c = good_claims();
        let mut pad = 0usize;
        loop {
            c["pad"] = json!("x".repeat(pad));
            let t = sign(fx, c.clone(), "test-kid");
            if t.len() > target {
                pad -= 1; // 페이로드 1 바이트는 base64url 1~2 글자라 창을 건너뛰지 못한다
            } else if t.len() < target - 8 {
                pad += (target - t.len()) * 3 / 4; // base64url: 페이로드 3 바이트당 4 글자
            } else {
                return t;
            }
        }
    }

    /// (T1) 상한+1 바이트의 쓰레기 — 디코더라면 기형으로 거부했을 입력이라, 상한의 문구가 **길이를 먼저 봤다**를 증명한다.
    /// 검증기는 콜드다 — 이 거부는 IdP 에 요청을 하나도 보내지 않는다.
    #[tokio::test]
    async fn rejects_token_over_the_cap_before_decoding() {
        let fx = make_key();
        let (v, server) = validator_and_idp(&fx).await;
        let over = format!("{}..", "a".repeat(JWT_MAX_BYTES - 1));
        assert_eq!(over.len(), JWT_MAX_BYTES + 1);
        match v.validate(&over).await {
            Err(e @ KeycloakError::TokenValidation(_)) => assert!(
                e.to_string().contains("exceeds 256000 bytes"),
                "a token over the cap must be refused by the cap, before it is decoded: {e}"
            ),
            other => panic!("expected TokenValidation, got {other:?}"),
        }
        assert_eq!(
            certs_requests(server).await,
            0,
            "a token refused by the cap must not reach the IdP"
        );
    }

    /// (T2) 같은 쓰레기를 정확히 상한 길이로 — 길이 검사를 지나 디코더가 거부한다.
    #[tokio::test]
    async fn leaves_token_at_the_cap_to_the_decoder() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let at = format!("{}..", "a".repeat(JWT_MAX_BYTES - 2));
        assert_eq!(at.len(), JWT_MAX_BYTES);
        match v.validate(&at).await {
            Err(e @ KeycloakError::TokenValidation(_)) => assert!(
                !e.to_string().contains("exceeds"),
                "a token of exactly {JWT_MAX_BYTES} bytes must reach the decoder, not the cap: {e}"
            ),
            other => panic!("expected TokenValidation, got {other:?}"),
        }
    }

    /// (T3) 상한 바로 아래의 진짜 토큰은 통과한다 — Keycloak 26.6 기본이 받는 가장 긴 Bearer(65,459 B) 길이도.
    #[tokio::test]
    async fn accepts_genuine_tokens_up_to_the_cap() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        for target in [JWT_MAX_BYTES, 65_459] {
            let t = sign_padded(&fx, target);
            assert!(
                (target - 8..=target).contains(&t.len()),
                "fixture: {} bytes, want [{}, {target}]",
                t.len(),
                target - 8
            );
            let vt = v.validate(&t).await.unwrap_or_else(|e| {
                panic!("a genuine {}-byte token must validate: {e:?}", t.len())
            });
            assert_eq!(vt.subject, "s1");
        }
    }

    // ── 토큰 종류 — access 검증은 typ 가 Bearer · DPoP(ASCII 대소문자 무시)일 때만 받고(다섯 종류는 이름으로 거부),
    // id_token 검증은 typ `ID` 만 받은 뒤 azp 를 본다(검증기 칸) ──
    //
    // Keycloak 26 이 토큰마다 싣는 `typ` 클레임(`org.keycloak.util.TokenUtil` — keycloak-client-common-synced 26.0.12):
    // Bearer · DPoP 는 access 토큰이고 ID · Refresh · Offline · Logout · Serialized-ID 는 아니다. 수정 전에는 검증기가
    // typ 도 azp 도 읽지 않아 id_token(`ID`)·백채널 로그아웃 토큰(`Logout`)이 `validate()` 를 통과했고, aud 가 여럿이고
    // azp 가 남인 id_token 도 통과했다(실측). 그 뒤에도 id_token 경로는 typ 를 보지 않아, aud 와 azp 가 이 클라이언트인
    // access 토큰이 통과했다. access 경로가 다섯만 거부하던 동안에는 typ 가 아예 없는 realm 서명 토큰 — JARM 인가 응답
    // JWT(aud 가 client id) — 이 통과했다. 어느 경로가 어느 검사를 거는지(파사드 배선)는 `auth.rs` 의 시험이 잰다.

    const NOT_ACCESS_TYPES: [&str; 5] = ["ID", "Refresh", "Offline", "Logout", "Serialized-ID"];

    /// id_token 경로가 typ 가 정확히 `"ID"` 가 아닌 토큰을 거부하는 문구 — 상수다. typ 는 토큰을 만든 쪽이 고른 값이라
    /// 싣지 않는다(azp 도 싣지 않는다).
    const NOT_AN_ID_TOKEN: &str = "not an id_token (typ is not \"ID\")";

    /// (A) — 서명 · iss · aud · exp 가 다 맞아도 Keycloak 의 다른 종류 토큰은 `validate()` 를 통과하지 못한다. 클레임
    /// 실패라 JWKS 를 다시 부르지 않는다.
    #[tokio::test]
    async fn validate_refuses_a_keycloak_token_that_is_not_an_access_token() {
        let fx = make_key();
        let (v, server) = validator_and_idp(&fx).await;
        for typ in NOT_ACCESS_TYPES {
            let mut c = good_claims();
            c["typ"] = json!(typ);
            match v.validate(&sign(&fx, c, "test-kid")).await {
                Err(KeycloakError::TokenValidation(m)) => {
                    assert_eq!(m, format!("not an access token (typ {typ})"))
                }
                other => panic!("typ {typ}: expected TokenValidation, got {other:?}"),
            }
        }
        assert_eq!(
            certs_requests(server).await,
            1,
            "a claims failure must not refetch the JWKS"
        );
    }

    /// access 경로가 다섯 밖의 typ 를 거부하는 문구 — 상수다. 다섯 밖의 typ 는 토큰을 만든 쪽이 고른 값이라 싣지 않는다.
    const NOT_BEARER_OR_DPOP: &str = "not an access token (typ is not Bearer or DPoP)";

    /// (A) 는 Keycloak 자신의 허용 목록이다(`TokenVerifier.TokenTypeCheck` 는 equalsIgnoreCase · `DPoPUtil` 은 Bearer 와
    /// DPoP) — typ 가 ASCII 대소문자를 무시하고 Bearer 나 DPoP 와 같은 문자열일 때만 통과한다(클라이언트 옵션 「use lower-case
    /// bearer type」이면 Keycloak 은 `bearer` 를 쓴다). 그 밖 — 없음(JARM 인가 응답 JWT 는 typ 가 없다) · 문자열 아님 ·
    /// RFC 9068 의 at+jwt · 다섯의 다른 대소문자 · 정확 일치가 아닌 값 · 비ASCII 닮은꼴 — 은 상수 문구 하나로 거부하고, 클레임
    /// 실패라 JWKS 를 다시 부르지 않는다.
    #[tokio::test]
    async fn validate_accepts_only_bearer_or_dpop() {
        let fx = make_key();
        let (v, server) = validator_and_idp(&fx).await;
        // typ 는 늘 이 시험이 정한다 — `None` 이면 싣지 않는다(픽스처의 기본값과 무관하게).
        let with = |typ: Option<serde_json::Value>, extra: serde_json::Value| {
            let mut c = good_claims();
            let m = c.as_object_mut().unwrap();
            m.remove("typ");
            m.extend(extra.as_object().unwrap().clone());
            if let Some(t) = typ {
                m.insert("typ".into(), t);
            }
            sign(&fx, c, "test-kid")
        };
        for typ in ["Bearer", "bearer", "BEARER", "DPoP", "dpop", "DPOP"] {
            let vt = v
                .validate(&with(Some(json!(typ)), json!({})))
                .await
                .unwrap_or_else(|e| panic!("typ {typ}: an access token must pass, got {e:?}"));
            assert_eq!(vt.subject, "s1");
        }
        let canary = "x-canary-typ-3J7K";
        for (name, typ, extra) in [
            ("absent", None, json!({})),
            ("at+jwt", Some(json!("at+jwt")), json!({})),
            ("arbitrary string", Some(json!(canary)), json!({})),
            ("empty", Some(json!("")), json!({})),
            ("trailing space", Some(json!("Bearer ")), json!({})),
            ("another case of ID", Some(json!("id")), json!({})),
            ("exact-match miss", Some(json!("Logout ")), json!({})),
            (
                "fullwidth look-alike",
                Some(json!("Ｂｅａｒｅｒ")),
                json!({}),
            ),
            ("null", Some(json!(null)), json!({})),
            ("array", Some(json!(["Bearer"])), json!({})),
            ("number", Some(json!(1)), json!({})),
            ("boolean", Some(json!(true)), json!({})),
            ("object", Some(json!({"typ": "Bearer"})), json!({})),
            (
                "JARM response, no typ",
                None,
                json!({"code": "c0de", "state": "st4te"}),
            ),
        ] {
            match v.validate(&with(typ, extra)).await {
                Err(KeycloakError::TokenValidation(m)) => {
                    assert_eq!(m, NOT_BEARER_OR_DPOP, "{name}");
                    assert!(
                        !m.contains(canary),
                        "{name}: the refusal quotes the token's typ"
                    );
                }
                other => panic!("{name}: expected the not-Bearer-or-DPoP refusal, got {other:?}"),
            }
        }
        assert_eq!(
            certs_requests(server).await,
            1,
            "a claims failure must not refetch the JWKS"
        );
    }

    /// (A) 는 기존 검사가 다 통과한 **뒤**다 — 기존 실패는 지금의 문구 그대로 나온다.
    #[tokio::test]
    async fn typ_is_judged_after_the_existing_claim_checks() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut foreign = good_claims();
        foreign["typ"] = json!("ID");
        foreign["aud"] = json!(["other-client"]);
        let mut expired = good_claims();
        expired["typ"] = json!("ID");
        expired["exp"] = json!(now() - 100);
        for (c, want) in [
            (foreign, "token verification failed: audience mismatch"),
            (expired, "token verification failed: expired"),
        ] {
            match v.validate(&sign(&fx, c, "test-kid")).await {
                Err(KeycloakError::TokenValidation(m)) => assert_eq!(m, want),
                other => panic!("{want}: got {other:?}"),
            }
        }
    }

    /// (B) 는 access 경로에 걸리지 않는다 — access 토큰의 azp 는 토큰을 받은 클라이언트라 기대 audience 와 다른 것이
    /// 정상이고, aud 가 여럿이어도(`good_claims` 가 그렇다) azp 를 요구하지 않는다.
    #[tokio::test]
    async fn validate_leaves_azp_alone() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        for azp in [None, Some("frontend")] {
            let mut c = good_claims();
            if let Some(a) = azp {
                c["azp"] = json!(a);
            }
            v.validate(&sign(&fx, c, "test-kid"))
                .await
                .unwrap_or_else(|e| {
                    panic!("azp {azp:?}: an access token's azp is not judged, got {e:?}")
                });
        }
    }

    /// id_token 경로의 종류 규칙 — payload `typ` 는 정확히 문자열 `"ID"` 여야 한다. Keycloak 26.6 은 모든 id_token 에 그것을
    /// 싣는다(`TokenManager.AccessTokenResponseBuilder.generateIDToken`). 정확 일치하는 허용 목록(하나)이다 — access
    /// 토큰은 typ 가 소문자 `bearer` 일 수 있어(클라이언트 옵션 "use lower-case bearer type") 거부 목록이 놓친다. 그 밖의 값
    /// (다른 문자열 · 대소문자 · 없음 · 문자열 아님)은 상수 문구 하나로 거부하고, 클레임 실패라 JWKS 를 다시 부르지 않는다.
    #[tokio::test]
    async fn validate_id_token_accepts_only_typ_id() {
        let fx = make_key();
        let (v, server) = validator_and_idp(&fx).await;
        let id_claims = |typ: Option<serde_json::Value>| {
            let mut c = good_claims();
            c.as_object_mut().unwrap().remove("typ"); // `None` 칸은 정말 typ 가 없다(good_claims 의 Bearer 를 물려받지 않는다)
            c["aud"] = json!("it-client");
            c["azp"] = json!("it-client");
            if let Some(t) = typ {
                c["typ"] = t;
            }
            c
        };
        let vt = v
            .validate_id_token(
                &sign(&fx, id_claims(Some(json!("ID"))), "test-kid"),
                "it-client",
            )
            .await
            .expect("an id_token typed ID must pass the id_token check");
        assert_eq!(vt.claims.get("typ"), Some(&json!("ID")));
        for typ in [
            None,
            Some(json!("Bearer")),
            Some(json!("bearer")),
            Some(json!("DPoP")),
            Some(json!("at+jwt")),
            Some(json!("Refresh")),
            Some(json!("Offline")),
            Some(json!("Logout")),
            Some(json!("Serialized-ID")),
            Some(json!("id")),
            Some(json!("ID ")),
            Some(json!("")),
            Some(json!(null)),
            Some(json!(["ID"])),
            Some(json!(1)),
            Some(json!(true)),
            Some(json!({"typ": "ID"})),
        ] {
            match v
                .validate_id_token(&sign(&fx, id_claims(typ.clone()), "test-kid"), "it-client")
                .await
            {
                Err(KeycloakError::TokenValidation(m)) => {
                    assert_eq!(m, NOT_AN_ID_TOKEN, "typ {typ:?}")
                }
                other => panic!("typ {typ:?}: expected the not-an-id_token refusal, got {other:?}"),
            }
        }
        assert_eq!(
            certs_requests(server).await,
            1,
            "a claims failure must not refetch the JWKS"
        );
    }

    /// id_token 경로의 종류 규칙도 기존 검사가 다 통과한 **뒤**다 — 기존 실패는 typ 와 무관하게 지금의 문구 그대로 나온다.
    #[tokio::test]
    async fn validate_id_token_judges_typ_after_the_existing_claim_checks() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mut foreign = good_claims();
        foreign["typ"] = json!("Bearer");
        foreign["aud"] = json!(["other-client"]);
        let mut expired = good_claims();
        expired["typ"] = json!("Bearer");
        expired["aud"] = json!("it-client");
        expired["exp"] = json!(now() - 100);
        for (c, want) in [
            (foreign, "token verification failed: audience mismatch"),
            (expired, "token verification failed: expired"),
        ] {
            match v
                .validate_id_token(&sign(&fx, c, "test-kid"), "it-client")
                .await
            {
                Err(KeycloakError::TokenValidation(m)) => assert_eq!(m, want),
                other => panic!("{want}: got {other:?}"),
            }
        }
    }

    /// (B) — OIDC Core §3.1.3.7 ④⑤: aud 가 여럿이면 azp 가 있어야 하고, 있는 azp 는 client id 와 같은 문자열이어야
    /// 한다. 기준은 넘겨받은 client id(코드를 교환한 클라이언트)다. 클레임 실패라 다른 거부와 같은 `TokenValidation` 이다.
    #[tokio::test]
    async fn validate_id_token_applies_oidc_azp_rules() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let mismatch = "authorized party (azp) mismatch";
        let missing = "missing azp claim for multiple audiences";
        let cases = [
            ("single aud, no azp", json!("it-client"), None, None),
            (
                "one-element aud array, no azp",
                json!(["it-client"]),
                None,
                None,
            ),
            (
                "single aud, azp is the client",
                json!("it-client"),
                Some(json!("it-client")),
                None,
            ),
            (
                "several auds, azp is the client",
                json!(["it-client", "other"]),
                Some(json!("it-client")),
                None,
            ),
            (
                "single aud, foreign azp",
                json!("it-client"),
                Some(json!("evil")),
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
                Some(json!("evil")),
                Some(mismatch),
            ),
            (
                "null azp",
                json!("it-client"),
                Some(json!(null)),
                Some(mismatch),
            ),
            (
                "azp not a string",
                json!("it-client"),
                Some(json!(["it-client"])),
                Some(mismatch),
            ),
        ];
        for (name, aud, azp, want) in cases {
            let mut c = good_claims();
            c["aud"] = aud;
            c["typ"] = json!("ID"); // Keycloak 의 id_token — typ 규칙은 `validate_id_token_accepts_only_typ_id`
            if let Some(a) = azp {
                c["azp"] = a;
            }
            match (
                want,
                v.validate_id_token(&sign(&fx, c, "test-kid"), "it-client")
                    .await,
            ) {
                (None, Ok(vt)) => assert_eq!(vt.subject, "s1", "{name}"),
                (Some(w), Err(KeycloakError::TokenValidation(m))) => assert_eq!(m, w, "{name}"),
                (want, got) => panic!("{name}: want {want:?}, got {got:?}"),
            }
        }
        // (B) 도 기존 검사가 다 통과한 뒤다 — client id 가 aud 에 없으면 azp 가 없어도 지금의 문구다.
        let mut c = good_claims();
        c["aud"] = json!(["evil", "other"]);
        c["typ"] = json!("ID");
        match v
            .validate_id_token(&sign(&fx, c, "test-kid"), "it-client")
            .await
        {
            Err(KeycloakError::TokenValidation(m)) => {
                assert_eq!(m, "token verification failed: audience mismatch")
            }
            other => panic!("foreign audiences: want the audience refusal, got {other:?}"),
        }
    }

    /// kid 없는(또는 빈) 머리는 JWKS 요청 전에 거부한다(등록부 kid-missing-divergent — 아홉 언어 같은 규칙). Rust 는
    /// 없는 kid 는 처음부터 그랬다(`missing kid`). `/certs` 는 한 번도 불리면 안 된다(`expect(0)` 은 서버가
    /// 내려갈 때 본다).
    #[tokio::test]
    async fn kid_missing_is_refused_before_any_jwks_request() {
        let fx = make_key();
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/certs"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"keys":[fx.jwk]})))
            .expect(0)
            .mount(&server)
            .await;
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
        let jwks_uri = format!("{}/certs", server.uri());
        let store = JwksStore::new(jwks_uri, reqwest::Client::new(), 60);
        let v = JwtValidator::new(&cfg, &OidcEndpoints::new(&cfg), store).unwrap();
        let ek = EncodingKey::from_rsa_pem(fx.priv_pem.as_bytes()).unwrap();
        // 빈 kid 도 kid 가 없는 것이다 — 그것은 이 묶음이 새로 막았다.
        for kid in [None, Some(String::new())] {
            let no_kid = |typ: &str| {
                let mut c = good_claims();
                c["typ"] = json!(typ);
                c["azp"] = json!("it-client");
                let mut h = Header::new(Algorithm::RS256);
                h.kid = kid.clone();
                encode(&h, &c, &ek).unwrap()
            };
            match v.validate(&no_kid("Bearer")).await {
                Err(KeycloakError::TokenValidation(m)) => assert_eq!(m, "missing kid", "{kid:?}"),
                other => panic!("access {kid:?}: want missing kid, got {other:?}"),
            }
            match v.validate_id_token(&no_kid("ID"), "it-client").await {
                Err(KeycloakError::TokenValidation(m)) => assert_eq!(m, "missing kid", "{kid:?}"),
                other => panic!("id_token {kid:?}: want missing kid, got {other:?}"),
            }
        }
    }

    /// 등록부 jwt-signed-token-divergences — `crit` 는 값과 무관하게 JWKS 요청 전에 거부한다(RFC 7515 §4.1.11). 배열이 아닌
    /// 값은 jsonwebtoken 의 머리 해석이 거부하고, `null` 만 부재와 같게 읽힌다. 전에는 서명된 토큰이면 받았다.
    #[tokio::test]
    async fn jwt_shape_crit_header_is_refused_before_any_jwks_request() {
        let fx = make_key();
        let server = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/certs"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"keys":[fx.jwk]})))
            .expect(0)
            .mount(&server)
            .await;
        let cfg = KeycloakConfig::new("http://kc:8080", "it-realm", "it-client").unwrap();
        let store = JwksStore::new(
            format!("{}/certs", server.uri()),
            reqwest::Client::new(),
            60,
        );
        let v = JwtValidator::new(&cfg, &OidcEndpoints::new(&cfg), store).unwrap();
        let ek = EncodingKey::from_rsa_pem(fx.priv_pem.as_bytes()).unwrap();
        for crit in [vec!["exp"], vec!["x\r\nforged"], vec!["b64"], vec![]] {
            let signed = |typ: &str| {
                let mut c = good_claims();
                c["typ"] = json!(typ);
                c["azp"] = json!("it-client");
                let mut h = Header::new(Algorithm::RS256);
                h.kid = Some("test-kid".into());
                h.crit = Some(crit.iter().map(|s| (*s).to_string()).collect());
                encode(&h, &c, &ek).unwrap()
            };
            let want = "critical header parameters are not supported";
            match v.validate(&signed("Bearer")).await {
                Err(KeycloakError::TokenValidation(m)) => assert_eq!(m, want, "{crit:?}"),
                other => panic!("access {crit:?}: want a refusal, got {other:?}"),
            }
            match v.validate_id_token(&signed("ID"), "it-client").await {
                Err(KeycloakError::TokenValidation(m)) => assert_eq!(m, want, "{crit:?}"),
                other => panic!("id_token {crit:?}: want a refusal, got {other:?}"),
            }
        }
    }

    /// `iss` 는 문자열이어야 한다(RFC 7519 §4.1.1) — jsonwebtoken 은 배열이면 원소 하나가 맞아도 받았고, `issuer` 는 빈
    /// 문자열로 소비자에게 갔다.
    #[tokio::test]
    async fn jwt_shape_iss_exp_and_payload_types_are_checked() {
        let fx = make_key();
        let v = validator_for(&fx).await;
        let iss = "http://kc:8080/realms/it-realm";
        for bad in [
            json!([iss]),
            json!([iss, "http://evil"]),
            json!({ "a": iss }),
        ] {
            let mut c = good_claims();
            c["iss"] = bad.clone();
            c["azp"] = json!("it-client");
            let access = v.validate(&sign(&fx, c.clone(), "test-kid")).await;
            c["typ"] = json!("ID");
            let id = v
                .validate_id_token(&sign(&fx, c, "test-kid"), "it-client")
                .await;
            for got in [access, id] {
                assert!(
                    matches!(got, Err(KeycloakError::TokenValidation(_))),
                    "{bad}: {got:?}"
                );
            }
        }
        // 수가 아닌 exp · 객체가 아닌 페이로드도 받지 않는다(jsonwebtoken 이 거부한다 — 고정해 둔다).
        let mut c = good_claims();
        c["exp"] = json!("9999999999");
        for bad in [c, json!(7), json!("text"), json!(null), json!([])] {
            let got = v.validate(&sign(&fx, bad.clone(), "test-kid")).await;
            assert!(
                matches!(got, Err(KeycloakError::TokenValidation(_))),
                "{bad}: {got:?}"
            );
        }
        // 대조 — 같은 토큰의 문자열 iss 는 받는다.
        assert!(
            v.validate(&sign(&fx, good_claims(), "test-kid"))
                .await
                .is_ok()
        );
    }
}
