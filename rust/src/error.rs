//! SDK error hierarchy — errors from the underlying crates are converted into this enum at the boundary.
use crate::jwt::JWT_MAX_BYTES;
use thiserror::Error;

pub type Result<T> = std::result::Result<T, KeycloakError>;

#[derive(Debug, Error)]
#[non_exhaustive]
pub enum KeycloakError {
    #[error("configuration error: {0}")]
    Config(String),
    #[error("authentication error: {message}")]
    Auth {
        message: String,
        /// The RFC 6749 §5.2 `error` **code only** (e.g. `invalid_grant`) — `None` when it is not code-shaped.
        /// ⚠️ `error_description` and `error_uri` are not carried: they are the server's free-form prose and can echo
        /// back a token it received (`tests/hostile_token_response.rs`).
        oauth_error: Option<String>,
    },
    #[error("transport error: {0}")]
    Transport(String),
    #[error("admin error: {0}")]
    Admin(#[from] AdminError),
    #[error("token validation error: {0}")]
    TokenValidation(String),
}

#[derive(Debug, Error)]
pub enum AdminError {
    #[error("not found")]
    NotFound,
    #[error("conflict")]
    Conflict,
    #[error("forbidden")]
    Forbidden,
    #[error("admin HTTP {status}")]
    Other { status: u16 },
}

impl KeycloakError {
    /// Maps an HTTP status code (u16) to an admin error (the single point for every admin boundary conversion).
    pub fn from_admin_status(status: u16) -> Self {
        let inner = match status {
            404 => AdminError::NotFound,
            409 => AdminError::Conflict,
            403 => AdminError::Forbidden,
            _ => AdminError::Other { status },
        };
        KeycloakError::Admin(inner)
    }
}

/// 서버 오류 본문의 `error` 를 **코드 모양(`[a-z_]{1,64}` — 나머지 여덟과 같다)이고 그 요청이 보낸 비밀(`sent`)과
/// 겹치지 않을 때만** `oauth_error` 로 옮긴다(토큰·provider 두 경로 공용). RFC 6749 §5.2 와 등록된 확장 코드는 전부
/// 그 모양이다(`invalid_grant`·`slow_down`).
/// ⚠️ 그 모양이 아닌 값은 코드가 아니라 서버의 자유 서술이다 — 받은 토큰을 `error` 자리에 되울린 응답이
/// `{:?}` 로 원문 그대로 찍혔다(실측 2026-09-26, `tests/hostile_token_response.rs` 의 `e3`). ⚠️ 소문자뿐인 시크릿은
/// 그 모양이다 — 되울린 `echoedlowersecret` 이 `oauth_error` 와 `{:?}` 에 실렸다(실측 2026-11-11,
/// `tests/oauth_error_code_echo.rs`). 겹침(비밀의 뼈대 `code_skeleton` 과 어느 쪽도 다른 쪽을 품지 않음)은 잘린 ·
/// 덧붙은 · 소문자로 바뀐 · 코드 글자만 남긴 되울림도 막고, 그 값은 비밀이 등록 코드의 조각일 때(`client`) 그 코드를
/// 잃는 것이다. 빈 뼈대(빈 비밀 — 공개 클라이언트 — 나 코드 글자가 없는 비밀)는 비교하지 않는다 — 빈 문자열은 모든
/// 코드의 조각이다.
pub(crate) fn oauth_error_code(raw: &str, sent: &[&str]) -> Option<String> {
    let code_shaped = !raw.is_empty()
        && raw.len() <= 64
        && raw.bytes().all(|b| b.is_ascii_lowercase() || b == b'_');
    let echoed = sent.iter().any(|secret| {
        let skeleton = code_skeleton(secret);
        !skeleton.is_empty() && (raw.contains(skeleton.as_str()) || skeleton.contains(raw))
    });
    (code_shaped && !echoed).then(|| raw.to_string())
}

/// 소문자로 접고 코드 글자만 남기는 되울림이 `secret` 에서 남기는 것 — 바이트마다 A–Z 만 a–z 로 접고(아홉 언어가 같은
/// 답을 낸다 — 유니코드 소문자는 U+212A KELVIN SIGN 을 `k` 로 바꾼다) `[a-z_]` 밖 바이트(비 ASCII 바이트 전부 포함)를
/// 지운다. 코드 글자까지 지운 되울림(부분열)은 여전히 못 본다.
fn code_skeleton(secret: &str) -> String {
    secret
        .bytes()
        .map(|b| b.to_ascii_lowercase())
        .filter(|b| b.is_ascii_lowercase() || *b == b'_')
        .map(char::from)
        .collect()
}

/// 토큰·introspection 본문의 OAuth `error` 를 코드 후보로 — 본문이 JSON 객체이고 그 멤버가 **비지 않은 JSON 문자열**일 때만 그
/// 값이다(코드는 [`oauth_error_code`] 를 거친다).
pub(crate) fn oauth_error_member(body: &serde_json::Value) -> Option<&str> {
    body.get("error")
        .and_then(serde_json::Value::as_str)
        .filter(|error| !error.is_empty())
}

/// 토큰·introspection 본문이 OAuth 오류를 이름하는가 — JSON 객체이고 그 `error` 가 있고 null 도 `""` 도 아니다. 숫자·객체·배열·
/// 불리언도 이름한다(코드는 없다 — [`oauth_error_member`] 가 `None`. 등록부 `token-response-residual-divergence` A — 예전에는
/// 보지 않아 같이 온 토큰·`active` 를 썼다). 성공 상태로 온 본문이 이것을 가지면 그 레인은 400 의 `error` 와 같은 길로 실패하고,
/// 같이 온 `access_token`·`active` 는 쓰지 않는다 — 아홉 언어 같은 규칙(등록부 `auth-2xx-error-code-divergent`, 토큰·provider
/// 두 경로 공용). 고치기 전에는 그 토큰을 돌려주고 캐시해 admin 요청에 실었고, introspect 는 active=true 였다. 객체가 아닌
/// 본문은 `false` 다. 중복 키는 serde_json 이 마지막 값을 남긴다.
pub(crate) fn names_oauth_error(body: &serde_json::Value) -> bool {
    match body.get("error") {
        None | Some(serde_json::Value::Null) => false,
        Some(serde_json::Value::String(error)) => !error.is_empty(),
        Some(_) => true,
    }
}

/// 토큰·introspection 본문을 쓸 수 없는 까닭 — 아홉 언어가 같은 순서로 본다(batch r): UTF-8 이 아니다 → 짝 없는 서러게이트
/// 이스케이프를 품는다 → 어느 객체가 한 이름을 두 번 댄다([`names_a_member_twice`]). JSON 이 아닌 본문은 이 가족이 아니다 —
/// 그 본문은 레인의 해석이 판정한다. `Debug` 는 두지 않는다 — 공개 뿌리가 찍지 않는 바닥 타입은 `tests/facade_dump.rs` 가 거부한다.
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum Unusable {
    NotUtf8,
    UnpairedSurrogate,
    RepeatedName,
}

/// [`Unusable`] 의 순서로 본 판정 — 쓸 수 있으면 `None`. 200 이면 반복 이름만 여기서 거부하고([`answer_refusal`]) 앞의 둘은
/// 레인의 해석이 지금 문구로 거부한다. 다른 상태에서는 무엇이든 코드를 싣지 않는다([`error_answer_code`]).
pub(crate) fn unusable_body(body: &[u8]) -> Option<Unusable> {
    let Ok(text) = std::str::from_utf8(body) else {
        return Some(Unusable::NotUtf8);
    };
    if holds_unpaired_surrogate(body) {
        Some(Unusable::UnpairedSurrogate)
    } else if names_a_member_twice(text) {
        Some(Unusable::RepeatedName)
    } else {
        None
    }
}

/// 문자열 안의 `\uXXXX` 가 짝 없는 서러게이트인가 — 뒤에 낮은 서러게이트가 없는 높은 것, 앞에 높은 것이 없는 낮은 것. JSON
/// 이 아니어도 문자열만 따라 본다(node `holdsUnpairedSurrogate` 의 이식). ⚠️ serde_json 은 건너뛰는 멤버의 값
/// (`IgnoredAny` — oauth2 오류 타입의 모르는 멤버)을 서러게이트로 검사하지 않는다(`read.rs` 의 `ignore_escape`) — 그래서
/// 해석에 맡기지 않고 여기서 센다.
fn holds_unpaired_surrogate(json: &[u8]) -> bool {
    let mut in_string = false;
    let mut i = 0;
    while i < json.len() {
        let c = json[i];
        if !in_string {
            in_string = c == b'"';
        } else if c == b'"' {
            in_string = false;
        } else if c == b'\\' && i + 1 < json.len() {
            // 두 글자 이스케이프 · 틀린 `\u` 는 그 두 글자를 건너뛴다.
            let Some(unit) = (json[i + 1] == b'u').then(|| hex4(json, i + 2)).flatten() else {
                i += 2;
                continue;
            };
            i += 5;
            if (0xDC00..=0xDFFF).contains(&unit) {
                return true;
            }
            if (0xD800..=0xDBFF).contains(&unit) {
                let low = (json.get(i + 1..i + 3) == Some(b"\\u".as_slice()))
                    .then(|| hex4(json, i + 3))
                    .flatten();
                if !low.is_some_and(|low| (0xDC00..=0xDFFF).contains(&low)) {
                    return true;
                }
                i += 6;
            }
        }
        i += 1;
    }
    false
}

/// `json[at..at + 4]` 의 16진 네 자리(대소문자 무관) 값 — 아니면 `None`.
fn hex4(json: &[u8], at: usize) -> Option<u32> {
    json.get(at..at + 4)?
        .iter()
        .try_fold(0, |unit, &b| Some(unit * 16 + char::from(b).to_digit(16)?))
}

/// JSON 텍스트의 어느 객체가 — 어느 깊이든, 배열 안도 — 한 멤버 이름을 두 번 대는가. 이름은 이스케이프를 푼 뒤 견준다
/// (`"\u0061ctive"` 는 `"active"` — RFC 7493 §2.3). 서로 다른 객체의 같은 이름은 반복이 아니다. JSON 값 하나로 끝까지
/// 풀리지 않는 텍스트는 `false` 다(이 가족이 아니다).
/// ⚠️ serde_json 의 `Value` 는 마지막 값을 남기고 파생 `Deserialize` 는 아는 필드만 센다 — 맵으로 풀어서는 볼 수 없다. 그래서
/// `IgnoredAny` 로 모양만 확인한 뒤(반복 없는 스택 — 깊이 한도 없음) 텍스트를 걸으며 이름 자리(`{` 나 객체의 `,` 뒤)의
/// 문자열만 풀어 객체 번호와 함께 센다. 문자열은 통째로 건너뛰므로(이스케이프된 `"` 는 끝이 아니다) 그 안의 괄호 · 쉼표는
/// 구조가 아니다.
pub(crate) fn names_a_member_twice(text: &str) -> bool {
    let mut de = serde_json::Deserializer::from_str(text);
    let json = <serde::de::IgnoredAny as serde::Deserialize>::deserialize(&mut de).is_ok()
        && de.end().is_ok();
    if !json {
        return false;
    }
    let bytes = text.as_bytes();
    // 열린 것마다 한 칸 — 객체는 그 번호, 배열은 `None`.
    let mut open: Vec<Option<usize>> = Vec::new();
    let mut seen: std::collections::HashSet<(usize, String)> = std::collections::HashSet::new();
    let mut objects = 0;
    let mut name_next = false;
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'"' => {
                let start = i;
                i += 1;
                while bytes[i] != b'"' {
                    i += if bytes[i] == b'\\' { 2 } else { 1 };
                }
                if name_next && let Some(Some(object)) = open.last() {
                    let raw = &text[start..=i];
                    // 짝 없는 서러게이트 이름은 풀리지 않는다 — 그 글자 그대로 센다.
                    let name = serde_json::from_str::<String>(raw).unwrap_or_else(|_| raw.into());
                    if !seen.insert((*object, name)) {
                        return true;
                    }
                }
                name_next = false;
            }
            b'{' => {
                open.push(Some(objects));
                objects += 1;
                name_next = true;
            }
            b'[' => open.push(None),
            b'}' | b']' => {
                open.pop();
                name_next = false;
            }
            b',' => name_next = matches!(open.last(), Some(Some(_))),
            _ => {}
        }
        i += 1;
    }
    false
}

/// 200 토큰 응답이 `application/json` 이 아닐 때 그 `Auth` 문구의 끝 — 아홉 언어가 같은 끝말이다(받은 값은 싣지 않는다).
pub(crate) const TOKEN_CONTENT_TYPE_REFUSED: &str =
    "token response Content-Type is not application/json";

/// 200 토큰 응답이 한 이름을 두 번 댈 때 그 `Auth` 문구의 끝 — 아홉 언어가 같은 끝말이다(본문의 이름 · 값은 싣지 않는다).
pub(crate) const TOKEN_REPEATED_NAME: &str = "token response names a member more than once";

/// 토큰 응답의 미디어 타입이 `application/json` 인가(RFC 6749 §5.1) — 필드 값([`content_type_field`])의 첫 `;` 앞을 SP·HTAB
/// 만 떼고 ASCII 대소문자를 무시해 견준다. 헤더가 없거나 **쉼표를 어디든 품으면**(따옴표 문자열 안도 — batch t C1) 아니다.
/// 그래서 두 줄은 늘 아니다. 매개변수는 따지지 않는다 — 보이는 ASCII 밖 바이트를 품어도 미디어 타입이 `application/json`
/// 이면 맞다(batch u U1). 이 답을 언제 쓰는지는 [`content_type_refused`] 가 정한다.
pub(crate) fn token_content_type_is_json(headers: &reqwest::header::HeaderMap) -> bool {
    content_type_field(headers).is_some_and(|value| {
        !value.contains(',')
            && value
                .split(';')
                .next()
                .unwrap_or_default()
                .trim_matches([' ', '\t'])
                .eq_ignore_ascii_case("application/json")
    })
}

/// 응답의 Content-Type 필드 값 — RFC 9110 §5.3 이 합치는 대로, 받은 순서의 모든 줄(`get_all`)을 `", "` 로 이은 것(batch t
/// C1). 줄이 없을 때만 `None` 이다. 각 줄은 바이트(`as_bytes`)를 같은 코드 포인트의 char 로 옮긴다(ISO-8859-1) — 보이는
/// ASCII 밖 바이트(obs-text, RFC 9110 §5.5)도 값에 남는다(batch u U1). 예전 `to_str` 은 그런 줄 하나로 값 전체를 `None` 으로
/// 만들어, 매개변수에 0x80 을 품은 `application/json` 200 을 거부했다(실측 main 91e6f67a — 다른 여덟 SDK 는 쓴다). 예전
/// `headers().get` 은 첫 줄만 돌려줘 `application/json` + `text/plain` 의 200 을 썼다(실측 main f8b514c6).
fn content_type_field(headers: &reqwest::header::HeaderMap) -> Option<String> {
    let lines: Vec<String> = headers
        .get_all(reqwest::header::CONTENT_TYPE)
        .iter()
        .map(|value| value.as_bytes().iter().map(|&b| b as char).collect())
        .collect();
    (!lines.is_empty()).then(|| lines.join(", "))
}

/// 200 introspection 응답이 `application/json` 이 아닐 때 그 `Auth` 문구의 끝 — 아홉 언어가 같은 끝말이다(받은 값은 싣지 않는다).
pub(crate) const INTROSPECTION_CONTENT_TYPE_REFUSED: &str =
    "introspection response Content-Type is not application/json";

/// 200 introspection 응답이 한 이름을 두 번 댈 때 그 `Auth` 문구의 끝 — 아홉 언어가 같은 끝말이다.
pub(crate) const INTROSPECTION_REPEATED_NAME: &str =
    "introspection response names a member more than once";

/// 200 을 Content-Type 때문에 거부하는가 — 200 이고 `error` 를 싣지 않고(`carries_error` — [`carries_oauth_error`]) JSON 으로
/// 이름 붙지 않았을 때다(헤더 없음 포함 — [`token_content_type_is_json`]). **본문은 보지 않는다**(batch r R3 · R4) — JSON 이
/// 아니어도, UTF-8 이 아니어도, 이름을 두 번 대도 이 끝말이다. oauth2 5.0 은 헤더가 **있을 때만** 보고 provider 는 보지 않아,
/// 헤더 없는 200 · `text/plain` 200 의 토큰을 썼고(실측 main 9b1b097d) 그랜트는 JSON 객체 아닌 200 을 oauth2 의 문구
/// (`Other error: unexpected response Content-Type …`)로, provider 는 `error decoding response body` 로 냈다(실측 main
/// aa0a5339). 오류 응답(오류 상태 · `error` 를 실은 200)은 Content-Type 과 무관하게 그 코드를 싣는다. 받은 값은 싣지 않는다.
pub(crate) fn content_type_refused(
    status: reqwest::StatusCode,
    carries_error: bool,
    json_labelled: bool,
) -> bool {
    status == reqwest::StatusCode::OK && !carries_error && !json_labelled
}

/// 200 이 OAuth 오류를 실어 400 처럼 실패하는가(R3 의 첫째) — 쓸 수 있는 본문(`unusable` 없음)이고 그 `error` 를
/// 이름할 때다([`names_oauth_error`]). 쓸 수 없는 본문의 `error` 는 싣지 않는다 — `Value` 는 두 `error` 중 마지막을 남긴다.
pub(crate) fn carries_oauth_error(
    status: reqwest::StatusCode,
    unusable: Option<Unusable>,
    body: Option<&serde_json::Value>,
) -> bool {
    status == reqwest::StatusCode::OK && unusable.is_none() && body.is_some_and(names_oauth_error)
}

/// 200 토큰 응답의 `id_token` 이 상한을 넘을 때 그 `Auth` 문구의 끝 — 아홉 언어가 같은 끝말이다(batch s E1). 수는
/// [`JWT_MAX_BYTES`] 다(단위 시험이 대조한다).
pub(crate) const TOKEN_ID_TOKEN_OVER_CAP: &str = "token response id_token exceeds 256000 bytes";

/// 본문의 `id_token` 이 문자열이고 그 UTF-8 바이트 수가 [`JWT_MAX_BYTES`] 를 넘는가 — 검증기와 같은 `>` 다(`jwt.rs`). 없거나
/// null 이거나 문자열이 아니면 아니다. 이미 풀린 `Value` 만 본다 — id_token 을 나누거나 base64url 로 풀지 않는다.
pub(crate) fn id_token_over_cap(body: Option<&serde_json::Value>) -> bool {
    body.and_then(|b| b.get("id_token"))
        .and_then(serde_json::Value::as_str)
        .is_some_and(|t| t.len() > JWT_MAX_BYTES)
}

/// 200 을 거부하는가, R3 의 순서로 — 거부면 그 끝말(표식이자 문구의 끝), 아니면 `None`. 먼저 Content-Type
/// ([`content_type_refused`]), 다음 반복 이름([`Unusable::RepeatedName`]), 그다음 그랜트(provider 포함)의 상한 넘은
/// `id_token`([`id_token_over_cap`] — 쓸 수 있는 본문 `body` 의, batch s E1). openidconnect 가 모든 그랜트의 id_token 을 풀기
/// (나누고 base64url 디코드) 전이다 — 검증기의 상한은 그 뒤, nonce 가 있을 때만 돌았고 provider 는 id_token 을 보지 않았다.
/// UTF-8 이 아니거나 짝 없는 서러게이트인 200 은 여기서 거부하지 않는다 — 레인의 해석이 지금 문구(`Failed to parse server
/// response` · `error decoding response body`)로 거부한다. 그랜트(`grant` — provider 포함)는 `token response …`, 아니면
/// `introspection response …` 다. 판정이 여기 있는 이유: `auth.rs` 는 통합 전용 경계라 실서버가 닿지 않는 거부 갈래를 거기
/// 두면 통합 커버리지 하한이 깎인다(단위 시험이 이 함수를 잰다).
pub(crate) fn answer_refusal(
    grant: bool,
    status: reqwest::StatusCode,
    carries_error: bool,
    json_labelled: bool,
    unusable: Option<Unusable>,
    body: Option<&serde_json::Value>,
) -> Option<&'static str> {
    let (content_type, repeated) = if grant {
        (TOKEN_CONTENT_TYPE_REFUSED, TOKEN_REPEATED_NAME)
    } else {
        (
            INTROSPECTION_CONTENT_TYPE_REFUSED,
            INTROSPECTION_REPEATED_NAME,
        )
    };
    if content_type_refused(status, carries_error, json_labelled) {
        Some(content_type)
    } else if status == reqwest::StatusCode::OK && unusable == Some(Unusable::RepeatedName) {
        Some(repeated)
    } else if grant
        && status == reqwest::StatusCode::OK
        && !carries_error
        && unusable.is_none()
        && id_token_over_cap(body)
    {
        Some(TOKEN_ID_TOKEN_OVER_CAP)
    } else {
        None
    }
}

/// `CappedHttp` 의 `HttpClientError::Other` 가 [`answer_refusal`] 의 표식인가 — 그 표식이 곧 문구의 끝이다
/// ([`refusal_error`]).
pub(crate) fn is_answer_refusal(marker: &str) -> bool {
    [
        TOKEN_CONTENT_TYPE_REFUSED,
        INTROSPECTION_CONTENT_TYPE_REFUSED,
        TOKEN_REPEATED_NAME,
        INTROSPECTION_REPEATED_NAME,
        TOKEN_ID_TOKEN_OVER_CAP,
    ]
    .contains(&marker)
}

/// [`answer_refusal`] 의 `Auth` — `{request} failed: {refused}`, `oauth_error` 는 없다(`refused` 는 끝말 상수 하나).
pub(crate) fn refusal_error(request: &str, refused: &str) -> KeycloakError {
    KeycloakError::Auth {
        message: format!("{request} failed: {refused}"),
        oauth_error: None,
    }
}

/// 오류 응답(오류 상태 · `error` 를 실은 200)이 싣는 코드 — 본문을 쓸 수 없으면(`body_unusable` — [`unusable_body`]) 없다
/// (batch r R2: 상태가 계급과 문구를 지금처럼 정하고 코드 자리만 빈다). 나머지는 [`oauth_error_code`] 다. 그랜트 셋 ·
/// introspection(`auth.rs` 의 `map_token_err`)과 provider 가 이 함수 하나를 쓴다.
pub(crate) fn error_answer_code(raw: &str, sent: &[&str], body_unusable: bool) -> Option<String> {
    if body_unusable {
        None
    } else {
        oauth_error_code(raw, sent)
    }
}

/// 토큰·introspection 레인의 reqwest 오류 → 계급(auth 와 provider 두 경로 공용). 리다이렉트 실패(소비자가 준 클라이언트가
/// 따라가다 한도·정책에 걸림)는 3xx 응답들의 머리(상태와 Location)가 왔고 클라이언트가 그만둔 것이라 `Auth` 다 — 공유 클라이언트가
/// 3xx 를 그대로 받아 `Auth` 로 내는 것과 같다. reqwest 는 따라간 3xx 의 본문을 읽지 않으므로 그 본문이 끊겼어도 같다. 나머지(연결 ·
/// 타임아웃 · 본문 도중 끊김 · 요청 생성)는 `Transport` 다. ⚠️ 남은 틈: 따라가는 클라이언트가 http(s) 아닌 Location 을 만나면
/// reqwest 는 리다이렉트가 아니라 빌더 오류를 낸다(`redirect.rs:320`) — 그 3xx 는 `Transport` 로 남는다(#951 둘째 레그).
/// ⚠️ **`is_decode()` 로 가르지 말 것** — reqwest 0.12 의 `chunk()`·`bytes()` 는 본문 오류를 **전부** Decode 로 싼다
/// (`response.rs:296`·`:321`): Content-Length 보다 짧게 끊긴 본문도, 본문 도중 타임아웃도 `is_decode()` 다(단위 시험이 잰다).
/// 그래서 소비자 빌드가 켠 압축 기능(`gzip` 등) 아래의 깨진 Content-Encoding 도 `Transport` 로 남는다 — 틀이 깨진 본문과 같은
/// 계급이다(#951 독립 레그가 그 구성을 찾았다).
pub(crate) fn token_http_error(e: &reqwest::Error, message: String) -> KeycloakError {
    if e.is_redirect() {
        KeycloakError::Auth {
            message,
            oauth_error: None,
        }
    } else {
        KeycloakError::Transport(message)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn oauth_error_code_keeps_only_code_shaped_values() {
        for code in [
            "invalid_grant",
            "unauthorized_client",
            "slow_down",
            "invalid_dpop_proof",
            "consent_required",
            // `[a-z_]{1,64}` is the whole rule, as in the other eight — `_` placement is not part of it.
            "invalid__grant",
            "_invalid",
            "invalid_",
            "_",
            &"a".repeat(64),
        ] {
            assert_eq!(oauth_error_code(code, &[]).as_deref(), Some(code));
        }
        for not_code in [
            "",
            "E3-ERRCODE-CANARY-9K4D",
            "eyJhbGciOiJSUzI1NiJ9.e30.sig",
            "invalid grant",
            "abc123",
            "Invalid_grant",
            "invalid_granté",
            &"a".repeat(65),
        ] {
            assert_eq!(oauth_error_code(not_code, &[]), None, "{not_code:?}");
        }
    }

    /// The rows all nine languages share: the overlap ignores ASCII case (an IdP or proxy that echoes the secret
    /// lowercased), sees an echo that also drops every char outside `[a-z_]`, and the shape is exactly `[a-z_]{1,64}`.
    /// Every row is checked before the one assertion, so a failure names each row that broke.
    #[test]
    fn oauth_error_code_shared_rows() {
        // V5: U+212A KELVIN SIGN, then "ey" — built from the code point. The fold is ASCII so the nine agree: the sign
        // is dropped (skeleton "ey"), where a Unicode lowercase would keep it as "k" (skeleton "key", which holds "ke").
        let kelvin_ey = format!("{}ey", char::from_u32(0x212A).expect("U+212A"));
        let rows: [(&str, &str, Vec<&str>, Option<&str>); 13] = [
            ("V1 a lowercased echo", "mysecret", vec!["MySecret"], None),
            (
                "V2 a truncated lowercased echo",
                "mysec",
                vec!["MySecret"],
                None,
            ),
            (
                "V3 an extended lowercased echo",
                "invalid_mysecret_x",
                vec!["MySecret"],
                None,
            ),
            (
                "V4 control",
                "invalid_grant",
                vec!["MySecret"],
                Some("invalid_grant"),
            ),
            (
                "V5 the fold is ASCII only",
                "ke",
                vec![kelvin_ey.as_str()],
                Some("ke"),
            ),
            (
                "V6 the shape",
                "invalid__grant",
                vec![],
                Some("invalid__grant"),
            ),
            ("V6 the shape", "_", vec![], Some("_")),
            ("V7 a projected echo", "abcde_f", vec!["Ab3.Cd-9e_F"], None),
            (
                "V8 a truncated projected echo",
                "bcde",
                vec!["Ab3.Cd-9e_F"],
                None,
            ),
            (
                "V9 an extended projected echo",
                "invalid_abcde_f",
                vec!["Ab3.Cd-9e_F"],
                None,
            ),
            (
                "V10 the price: a skeleton inside the code",
                "unauthorized_client",
                vec!["Un4authorized"],
                None,
            ),
            (
                "V11 control: a JWT's skeleton",
                "invalid_grant",
                vec!["eyJhbGciOiJIUzI1NiJ9.e30.sig"],
                Some("invalid_grant"),
            ),
            (
                "V12 a secret with no code char is not compared",
                "invalid_grant",
                vec!["1234-5678"],
                Some("invalid_grant"),
            ),
        ];
        let wrong: Vec<String> = rows
            .iter()
            .filter_map(|(row, raw, sent, want)| {
                let got = oauth_error_code(raw, sent);
                (got.as_deref() != *want)
                    .then(|| format!("{row}: {raw:?} → {got:?}, want {want:?}"))
            })
            .collect();
        assert!(wrong.is_empty(), "{wrong:#?}");
    }

    #[test]
    fn oauth_error_code_withholds_a_value_that_overlaps_a_secret_the_request_sent() {
        let cases: [(&str, &[&str], Option<&str>); 11] = [
            ("invalid_grant", &["s3cret-Value"], Some("invalid_grant")),
            ("mysecret", &["mysecret"], None),
            ("mysecret_x", &["mysecret"], None), // extended echo
            ("mysec", &["mysecret"], None),      // truncated echo
            ("secret", &["mysecret"], None),     // a suffix piece, not only a prefix
            ("yse", &["mysecret"], None),        // a middle piece
            ("x_mysecret", &["mysecret"], None), // the secret behind a prefix
            ("fresh", &["zzz", "myrefresh"], None), // a piece of a later value
            ("mysecret", &["", "other", "mysecret"], None),
            ("invalid_grant", &["", ""], Some("invalid_grant")), // an empty secret is not compared
            ("invalid_client", &["client"], None), // the price: a secret that is a piece of the code
        ];
        for (raw, sent, want) in cases {
            assert_eq!(
                oauth_error_code(raw, sent).as_deref(),
                want,
                "{raw:?} {sent:?}"
            );
        }
    }

    /// 계급은 reqwest 가 실제로 낸 오류로 잰다 — 리다이렉트 한도는 `Auth`, 연결 거부 · 끊긴 본문 · 본문 도중 타임아웃은
    /// `Transport`. ⚠️ 끊긴 본문과 본문 도중 타임아웃이 **`is_decode()`** 라는 것도 여기서 잰다 — 그래서 판정이 그것을 안 본다.
    /// 한 번 그것으로 갈랐다가 이 대조군이 끊긴 본문을 `Auth` 로 잡아냈다(#951).
    #[tokio::test]
    async fn token_http_error_classes_real_reqwest_errors() {
        use std::time::Duration;
        use wiremock::matchers::path;
        use wiremock::{Mock, MockServer, ResponseTemplate};
        let server = MockServer::start().await;
        Mock::given(path("/loop"))
            .respond_with(
                ResponseTemplate::new(307)
                    .insert_header("Location", format!("{}/loop", server.uri())),
            )
            .mount(&server)
            .await;
        let redirect = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::limited(2))
            .build()
            .expect("client")
            .get(format!("{}/loop", server.uri()))
            .send()
            .await
            .expect_err("redirect loop");
        let connect = reqwest::get("http://127.0.0.1:1")
            .await
            .expect_err("refused");
        // 머리는 오고 본문이 Content-Length 보다 짧다 — 하나는 바로 닫고(끊김), 하나는 쥐고 멈춘다(타임아웃).
        let partial = |hold: Duration| {
            let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
            let addr = listener.local_addr().expect("addr");
            let fake = std::thread::spawn(move || {
                use std::io::{Read, Write};
                let (mut s, _) = listener.accept().expect("accept");
                let _ = s.read(&mut [0u8; 4096]);
                let _ = s.write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{\"a\"",
                );
                std::thread::sleep(hold);
            });
            (format!("http://{addr}/"), fake)
        };
        let (url, fake) = partial(Duration::ZERO);
        let cut = reqwest::get(url)
            .await
            .expect("head")
            .bytes()
            .await
            .expect_err("cut body");
        fake.join().expect("fake");
        let (url, fake) = partial(Duration::from_secs(2));
        let stalled = reqwest::Client::builder()
            .timeout(Duration::from_millis(300))
            .build()
            .expect("client")
            .get(url)
            .send()
            .await
            .expect("head")
            .bytes()
            .await
            .expect_err("stalled body");
        fake.join().expect("fake");
        assert!(
            redirect.is_redirect() && connect.is_connect() && stalled.is_timeout(),
            "대조군이 의도한 갈래가 아니다"
        );
        assert!(
            cut.is_decode() && stalled.is_decode(),
            "reqwest 가 본문 오류를 Decode 로 싸지 않게 됐다 — `token_http_error` 의 주석을 다시 본다"
        );
        let class = |e: &reqwest::Error| match token_http_error(e, String::new()) {
            KeycloakError::Auth {
                oauth_error: None, ..
            } => "Auth",
            KeycloakError::Transport(_) => "Transport",
            other => panic!("{other:?}"),
        };
        assert_eq!(
            [
                class(&redirect),
                class(&connect),
                class(&cut),
                class(&stalled)
            ],
            ["Auth", "Transport", "Transport", "Transport"]
        );
    }

    #[test]
    fn maps_admin_status() {
        assert!(matches!(
            KeycloakError::from_admin_status(404),
            KeycloakError::Admin(AdminError::NotFound)
        ));
        assert!(matches!(
            KeycloakError::from_admin_status(409),
            KeycloakError::Admin(AdminError::Conflict)
        ));
        assert!(matches!(
            KeycloakError::from_admin_status(403),
            KeycloakError::Admin(AdminError::Forbidden)
        ));
        assert!(matches!(
            KeycloakError::from_admin_status(500),
            KeycloakError::Admin(AdminError::Other { status: 500 })
        ));
    }

    #[test]
    fn auth_error_display_omits_secret_and_field_carries_oauth_error() {
        let e = KeycloakError::Auth {
            message: "bad".into(),
            oauth_error: Some("invalid_client".into()),
        };
        // Display은 message만 노출(oauth_error는 프로그램 접근용) — thiserror #[error] 형식 검증.
        assert_eq!(e.to_string(), "authentication error: bad");
        // 변형만이 아니라 oauth_error의 정확한 값이 보존되는지 검증한다(감사: vacuous 정정).
        let KeycloakError::Auth { oauth_error, .. } = &e else {
            panic!("expected Auth variant");
        };
        assert_eq!(oauth_error.as_deref(), Some("invalid_client"));
    }

    /// [`token_content_type_is_json`] over the field value [`content_type_field`] combines (batch t C1) — every line in
    /// order, joined with ", "; a comma anywhere is not JSON; a byte outside visible ASCII (obs-text, RFC 9110 §5.5) is
    /// kept as the char of the same code point (batch u U1), so only the media type before the first `;` decides.
    #[test]
    fn duplicate_content_type_field_value_and_predicate() {
        use reqwest::header::{CONTENT_TYPE, HeaderMap, HeaderValue};
        let map = |lines: &[&[u8]]| {
            let mut headers = HeaderMap::new();
            for line in lines {
                headers.append(CONTENT_TYPE, HeaderValue::from_bytes(line).expect("value"));
            }
            headers
        };
        /// (name, lines, field value, is JSON)
        type Row<'a> = (&'a str, &'a [&'a [u8]], Option<&'a str>, bool);
        let rows: [Row; 17] = [
            ("absent", &[], None, false),
            (
                "one line",
                &[b"application/json"],
                Some("application/json"),
                true,
            ),
            (
                "one line with a parameter",
                &[b"application/json; charset=utf-8"],
                Some("application/json; charset=utf-8"),
                true,
            ),
            (
                "case",
                &[b"Application/JSON"],
                Some("Application/JSON"),
                true,
            ),
            (
                "D1 twice",
                &[b"application/json", b"application/json"],
                Some("application/json, application/json"),
                false,
            ),
            (
                "D3 in order",
                &[b"text/plain", b"application/json"],
                Some("text/plain, application/json"),
                false,
            ),
            (
                "D7 a parameter, then another type",
                &[b"application/json; charset=utf-8", b"text/plain"],
                Some("application/json; charset=utf-8, text/plain"),
                false,
            ),
            (
                "D8 one line, a comma behind ;",
                &[b"application/json; charset=utf-8, text/plain"],
                Some("application/json; charset=utf-8, text/plain"),
                false,
            ),
            (
                "D9 a comma in a quoted-string",
                &[br#"application/json; x="a,b""#],
                Some(r#"application/json; x="a,b""#),
                false,
            ),
            (
                "not visible ASCII",
                &[b"application/json\xff"],
                Some("application/json\u{ff}"),
                false,
            ),
            (
                "a second line not visible ASCII",
                &[b"application/json", b"text/plain\xff"],
                Some("application/json, text/plain\u{ff}"),
                false,
            ),
            (
                "obs-text in a parameter",
                &[b"application/json; x=\x80"],
                Some("application/json; x=\u{80}"),
                true,
            ),
            (
                "obs-text in a quoted-string",
                &[b"application/json; x=\"\x80\""],
                Some("application/json; x=\"\u{80}\""),
                true,
            ),
            (
                "obs-text in the media type",
                &[b"application/json\x80"],
                Some("application/json\u{80}"),
                false,
            ),
            (
                "NBSP before the media type",
                &[b"\xa0application/json"],
                Some("\u{a0}application/json"),
                false,
            ),
            (
                "NEL between the media type and ;",
                &[b"application/json\x85; x=1"],
                Some("application/json\u{85}; x=1"),
                false,
            ),
            (
                "NBSP in a parameter",
                &[b"application/json; x=\xa0"],
                Some("application/json; x=\u{a0}"),
                true,
            ),
        ];
        let wrong: Vec<String> = rows
            .iter()
            .filter_map(|(name, lines, value, json)| {
                let headers = map(lines);
                let got = (
                    content_type_field(&headers),
                    token_content_type_is_json(&headers),
                );
                (got != (value.map(str::to_owned), *json)).then(|| format!("{name}: got {got:?}"))
            })
            .collect();
        assert!(wrong.is_empty(), "{wrong:?}");
    }

    /// [`content_type_refused`] — 참인 줄 하나, 각 연언을 하나만 뒤집은 거짓 줄. 본문은 묻지 않는다(batch r R3 · R4 — 그랜트도
    /// introspection 처럼 JSON 객체가 아닌 200 을 이 끝말로 거부한다).
    #[test]
    fn content_type_refused_truth_table() {
        let ok = reqwest::StatusCode::OK;
        let created = reqwest::StatusCode::CREATED;
        // (name, status, carries_error, json_labelled, want)
        let rows = [
            ("true: 200, no error, unlabelled", ok, false, false, true),
            ("status 201", created, false, false, false),
            ("carries_error", ok, true, false, false),
            ("json_labelled", ok, false, true, false),
        ];
        let wrong: Vec<&str> = rows
            .iter()
            .filter(|(_, status, carries, labelled, want)| {
                content_type_refused(*status, *carries, *labelled) != *want
            })
            .map(|row| row.0)
            .collect();
        assert!(wrong.is_empty(), "{wrong:?}");
    }

    /// [`answer_refusal`] — the order of R3 (Content-Type, then a repeated name) with each lane's own marker; a body that
    /// is not UTF-8 or holds an unpaired surrogate is left to the lane's parser, and no status but 200 is refused.
    #[test]
    fn answer_refusal_orders_content_type_before_a_repeated_name() {
        let ok = reqwest::StatusCode::OK;
        let bad = reqwest::StatusCode::BAD_REQUEST;
        let repeated = Some(Unusable::RepeatedName);
        /// (name, status, carries_error, json_labelled, unusable, grant want, introspection want)
        type Row<'a> = (
            &'a str,
            reqwest::StatusCode,
            bool,
            bool,
            Option<Unusable>,
            Option<&'a str>,
            Option<&'a str>,
        );
        const TC: Option<&str> = Some(TOKEN_CONTENT_TYPE_REFUSED);
        const IC: Option<&str> = Some(INTROSPECTION_CONTENT_TYPE_REFUSED);
        const TR: Option<&str> = Some(TOKEN_REPEATED_NAME);
        const IR: Option<&str> = Some(INTROSPECTION_REPEATED_NAME);
        let rows: [Row<'_>; 9] = [
            ("200 unlabelled usable", ok, false, false, None, TC, IC),
            (
                "200 unlabelled repeated name",
                ok,
                false,
                false,
                repeated,
                TC,
                IC,
            ),
            (
                "200 unlabelled not UTF-8",
                ok,
                false,
                false,
                Some(Unusable::NotUtf8),
                TC,
                IC,
            ),
            (
                "200 labelled repeated name",
                ok,
                false,
                true,
                repeated,
                TR,
                IR,
            ),
            ("200 labelled usable", ok, false, true, None, None, None),
            (
                "200 labelled not UTF-8",
                ok,
                false,
                true,
                Some(Unusable::NotUtf8),
                None,
                None,
            ),
            (
                "200 labelled unpaired surrogate",
                ok,
                false,
                true,
                Some(Unusable::UnpairedSurrogate),
                None,
                None,
            ),
            (
                "200 carrying error, unlabelled",
                ok,
                true,
                false,
                None,
                None,
                None,
            ),
            (
                "400 labelled repeated name",
                bad,
                false,
                true,
                repeated,
                None,
                None,
            ),
        ];
        let mut wrong = Vec::new();
        for (name, status, carries, labelled, unusable, grant_want, introspection_want) in rows {
            for (grant, want) in [(true, grant_want), (false, introspection_want)] {
                let got = answer_refusal(grant, status, carries, labelled, unusable, None);
                if got != want {
                    wrong.push(format!(
                        "{name} · grant={grant}: want {want:?}, got {got:?}"
                    ));
                }
            }
        }
        assert!(wrong.is_empty(), "{wrong:#?}");
    }

    /// [`answer_refusal`] — batch s E1: a grant's 200 whose usable body's `id_token` is over the cap is refused, after
    /// Content-Type and a repeated name; not when the body carries `error` (that fails like a 400), not for introspection,
    /// not at another status, not at the cap itself.
    #[test]
    fn answer_refusal_id_token_cap_comes_after_r3() {
        let over =
            serde_json::json!({"access_token": "a", "id_token": "a".repeat(JWT_MAX_BYTES + 1)});
        let at = serde_json::json!({"access_token": "a", "id_token": "a".repeat(JWT_MAX_BYTES)});
        let ok = reqwest::StatusCode::OK;
        let bad = reqwest::StatusCode::BAD_REQUEST;
        /// (name, grant, status, carries_error, json_labelled, unusable, body, want)
        type Row<'a> = (
            &'a str,
            bool,
            reqwest::StatusCode,
            bool,
            bool,
            Option<Unusable>,
            Option<&'a serde_json::Value>,
            Option<&'a str>,
        );
        let rows: [Row<'_>; 9] = [
            (
                "grant 200 over the cap",
                true,
                ok,
                false,
                true,
                None,
                Some(&over),
                Some(TOKEN_ID_TOKEN_OVER_CAP),
            ),
            (
                "grant 200 at the cap",
                true,
                ok,
                false,
                true,
                None,
                Some(&at),
                None,
            ),
            (
                "introspection 200 over the cap",
                false,
                ok,
                false,
                true,
                None,
                Some(&over),
                None,
            ),
            (
                "grant 200 unlabelled over the cap",
                true,
                ok,
                false,
                false,
                None,
                Some(&over),
                Some(TOKEN_CONTENT_TYPE_REFUSED),
            ),
            (
                "grant 200 repeated name over the cap",
                true,
                ok,
                false,
                true,
                Some(Unusable::RepeatedName),
                Some(&over),
                Some(TOKEN_REPEATED_NAME),
            ),
            (
                "grant 200 carrying error over the cap",
                true,
                ok,
                true,
                true,
                None,
                Some(&over),
                None,
            ),
            (
                "grant 200 not UTF-8",
                true,
                ok,
                false,
                true,
                Some(Unusable::NotUtf8),
                Some(&over),
                None,
            ),
            (
                "grant 400 over the cap",
                true,
                bad,
                false,
                true,
                None,
                Some(&over),
                None,
            ),
            (
                "grant 200 no JSON value",
                true,
                ok,
                false,
                true,
                None,
                None,
                None,
            ),
        ];
        let wrong: Vec<_> = rows
            .iter()
            .filter(
                |(_, grant, status, carries, labelled, unusable, body, want)| {
                    answer_refusal(*grant, *status, *carries, *labelled, *unusable, *body) != *want
                },
            )
            .map(|row| row.0)
            .collect();
        assert!(wrong.is_empty(), "{wrong:?}");
    }

    /// [`id_token_over_cap`] — only an `id_token` string, counted in UTF-8 bytes with the validator's `>`; the ending names
    /// [`JWT_MAX_BYTES`].
    #[test]
    fn id_token_cap_counts_utf8_bytes_of_a_string_only() {
        let two_bytes = char::from_u32(0xE9).expect("a char").to_string();
        assert_eq!(two_bytes.len(), 2);
        let cells = [
            (
                serde_json::json!({"id_token": "a".repeat(JWT_MAX_BYTES + 1)}),
                true,
            ),
            (
                serde_json::json!({"id_token": "a".repeat(JWT_MAX_BYTES)}),
                false,
            ),
            // 128,001 chars, 256,002 bytes — bytes decide.
            (
                serde_json::json!({"id_token": two_bytes.repeat(JWT_MAX_BYTES / 2 + 1)}),
                true,
            ),
            (
                serde_json::json!({"access_token": "a".repeat(JWT_MAX_BYTES + 1)}),
                false,
            ),
            (serde_json::json!({"id_token": null}), false),
            (serde_json::json!({"id_token": 1}), false),
            (
                serde_json::json!({"id_token": ["a".repeat(JWT_MAX_BYTES + 1)]}),
                false,
            ),
            (serde_json::json!(["a".repeat(JWT_MAX_BYTES + 1)]), false),
        ];
        for (body, want) in &cells {
            assert_eq!(
                id_token_over_cap(Some(body)),
                *want,
                "{:.80}",
                body.to_string()
            );
        }
        assert!(!id_token_over_cap(None));
        assert_eq!(
            TOKEN_ID_TOKEN_OVER_CAP,
            format!("token response id_token exceeds {JWT_MAX_BYTES} bytes")
        );
    }

    /// [`is_answer_refusal`] — the five markers, and nothing else (the other `Other` markers, a prefix, empty).
    #[test]
    fn is_answer_refusal_knows_only_the_five_markers() {
        for marker in [
            TOKEN_CONTENT_TYPE_REFUSED,
            INTROSPECTION_CONTENT_TYPE_REFUSED,
            TOKEN_REPEATED_NAME,
            INTROSPECTION_REPEATED_NAME,
            TOKEN_ID_TOKEN_OVER_CAP,
        ] {
            assert!(is_answer_refusal(marker), "{marker:?}");
        }
        for other in [
            "",
            "response carries bytes after its JSON value",
            "token response exceeds 1048576 bytes",
            "token response Content-Type",
            "introspection response Content-Type is not application/json ",
            "token response names a member",
            "token response id_token exceeds 256000",
        ] {
            assert!(!is_answer_refusal(other), "{other:?}");
        }
    }

    /// [`refusal_error`] — the whole message (`{request} failed: ` and the marker) and no code, for each marker.
    #[test]
    fn refusal_error_is_request_failed_marker_without_code() {
        for (request, marker, want) in [
            (
                "introspection request",
                INTROSPECTION_CONTENT_TYPE_REFUSED,
                "introspection request failed: introspection response Content-Type is not application/json",
            ),
            (
                "token request",
                TOKEN_CONTENT_TYPE_REFUSED,
                "token request failed: token response Content-Type is not application/json",
            ),
            (
                "client-credentials",
                TOKEN_REPEATED_NAME,
                "client-credentials failed: token response names a member more than once",
            ),
            (
                "introspection request",
                INTROSPECTION_REPEATED_NAME,
                "introspection request failed: introspection response names a member more than once",
            ),
        ] {
            match refusal_error(request, marker) {
                KeycloakError::Auth {
                    message,
                    oauth_error,
                } => {
                    assert_eq!(message, want);
                    assert_eq!(oauth_error, None);
                }
                other => panic!("{other:?}"),
            }
        }
    }

    /// [`carries_oauth_error`] — 200, a usable body, an `error` it names; each conjunct flipped alone.
    #[test]
    fn carries_oauth_error_truth_table() {
        let named = serde_json::json!({"error": "invalid_grant"});
        let unnamed = serde_json::json!({"error": ""});
        let ok = reqwest::StatusCode::OK;
        assert!(carries_oauth_error(ok, None, Some(&named)));
        assert!(!carries_oauth_error(
            reqwest::StatusCode::BAD_REQUEST,
            None,
            Some(&named)
        ));
        assert!(!carries_oauth_error(
            ok,
            Some(Unusable::RepeatedName),
            Some(&named)
        ));
        assert!(!carries_oauth_error(ok, None, Some(&unnamed)));
        assert!(!carries_oauth_error(ok, None, None));
    }

    /// [`error_answer_code`] — a body that cannot be used carries no code; else [`oauth_error_code`] decides.
    #[test]
    fn error_answer_code_withholds_the_code_of_an_unusable_body() {
        assert_eq!(
            error_answer_code("invalid_grant", &[], false).as_deref(),
            Some("invalid_grant")
        );
        assert_eq!(error_answer_code("invalid_grant", &[], true), None);
        assert_eq!(error_answer_code("Not A Code", &[], false), None);
    }

    /// [`unusable_body`] — the family in its order (not UTF-8 → unpaired surrogate → repeated name) and what is not in it.
    #[test]
    fn unusable_body_checks_in_the_order_of_the_nine() {
        let cases: [(&[u8], Option<Unusable>); 9] = [
            (br#"{"a":1}"#, None),
            (b"not json", None),
            (b"{\"a\":\"\xC3\x28\"}", Some(Unusable::NotUtf8)),
            // Not UTF-8 is judged first, whatever else the body holds.
            (
                b"{\"a\":\"\xFF\",\"a\":\"\\ud800\"}",
                Some(Unusable::NotUtf8),
            ),
            (br#"{"a":"\ud800"}"#, Some(Unusable::UnpairedSurrogate)),
            // An unpaired surrogate escape is judged before a repeated name.
            (
                br#"{"a":"\udc00","a":1}"#,
                Some(Unusable::UnpairedSurrogate),
            ),
            (br#"{"a":1,"a":2}"#, Some(Unusable::RepeatedName)),
            (br#"{"a":"\ud83d\ude00"}"#, None),
            // Not JSON at all — not this family, even with a repeat in it.
            (br#"{"a":1,"a":2"#, None),
        ];
        /// One word per verdict, one-to-one — `Unusable` has no `Debug` for `assert_eq!` to print.
        fn word(verdict: Option<Unusable>) -> &'static str {
            match verdict {
                None => "usable",
                Some(Unusable::NotUtf8) => "not UTF-8",
                Some(Unusable::UnpairedSurrogate) => "unpaired surrogate",
                Some(Unusable::RepeatedName) => "repeated name",
            }
        }
        for (body, want) in cases {
            assert_eq!(
                word(unusable_body(body)),
                word(want),
                "{}",
                String::from_utf8_lossy(body)
            );
        }
    }

    /// `holds_unpaired_surrogate` — pairs, lone highs and lows, malformed escapes, escapes outside strings, both cases.
    #[test]
    fn holds_unpaired_surrogate_finds_only_an_unpaired_escape() {
        let cases: [(&str, bool); 14] = [
            (r#""\ud800""#, true),
            (r#""\udfff""#, true),
            (r#""\ud800x""#, true),
            (r#""\ud800\u0041""#, true),
            (r#""\ud800\ud800""#, true),
            (r#""\ud800\u""#, true),
            (r#""\ud800"#, true),
            (r#""\ud83d\ude00""#, false),
            (r#""\uD83D\uDE00""#, false),
            (r#""\u0041\n\"\\""#, false),
            (r#""\\ud800""#, false),
            (r#""\uzzzz""#, false),
            (r"\ud800", false),
            (r#""a"\ud800"#, false),
        ];
        for (json, want) in cases {
            assert_eq!(holds_unpaired_surrogate(json.as_bytes()), want, "{json}");
        }
    }

    /// [`names_a_member_twice`] — at any depth, inside arrays too, names compared after unescaping; the same name in
    /// different objects, string contents and text that is not JSON are not repeats.
    #[test]
    fn names_a_member_twice_compares_names_after_unescaping_per_object() {
        let cases: [(&str, bool); 27] = [
            (r#"{"a":1,"a":2}"#, true),
            (r#"{"a":1,"b":2,"a":3}"#, true),
            (r#" { "a" : 1 , "a" : 2 } "#, true),
            (r#"{"o":{"a":1,"a":2}}"#, true),
            (r#"[{"a":1,"a":2}]"#, true),
            (r#"{"q":[1,{"a":1},{"b":[{"c":1,"c":2}]}]}"#, true),
            (r#"{"a":1,"\u0061":2}"#, true),
            (r#"{"\u0061ctive":true,"active":false}"#, true),
            (r#"{"a\"b":1,"a\u0022b":2}"#, true),
            // A surrogate pair and the character it spells.
            (
                concat!(r#"{"\ud83d\ude00":1,""#, "\u{1F600}", r#"":2}"#),
                true,
            ),
            (r#"{"":1,"":2}"#, true),
            (r#"{"a":{},"a":[]}"#, true),
            (r#"{"a":{"b":{}},"c":1,"c":2}"#, true),
            (r#"{"a":1,"b":2}"#, false),
            (r#"{"a":{"a":1}}"#, false),
            (r#"{"p":{"a":1},"q":[{"a":2},{"a":3}]}"#, false),
            (r#"{"a":1,"A":2}"#, false),
            (r#"{"x":"a","y":"a"}"#, false),
            (r#"{"x":"{\"a\":1,\"a\":2}"}"#, false),
            (r#"{"a\\":1,"a":2}"#, false),
            (r#"["a","a"]"#, false),
            (r#"{}"#, false),
            (r#""a""#, false),
            (r#"{"a":1,"a":2"#, false),
            (r#"{"a":1,"a":2}x"#, false),
            ("not json", false),
            ("", false),
        ];
        for (text, want) in cases {
            assert_eq!(names_a_member_twice(text), want, "{text}");
        }
        // A name that holds a lone surrogate escape does not decode — it is counted as written.
        assert!(names_a_member_twice(r#"{"\ud800":1,"\ud800":2}"#));
        assert!(!names_a_member_twice(r#"{"\ud800":1,"\udc00":2}"#));
        // Deeper than serde_json's 128-level recursion limit — the scan has none.
        let deep = format!("{}{{\"a\":1,\"a\":2}}{}", "[".repeat(200), "]".repeat(200));
        assert!(names_a_member_twice(&deep));
    }
}
