# Changelog

이 프로젝트의 주요 변경사항을 기록합니다. 형식은 [Keep a Changelog](https://keepachangelog.com/ko/1.1.0/)를 따르며, 버전은 [SemVer](https://semver.org/lang/ko/)를 지향합니다.

> 이 리포지토리는 **폴리글랏 SDK**입니다. 9개 언어가 독립 배포되며(언어 · 패키지 좌표는 [README](README.md)), 아래 항목은 언어 태그로 구분합니다. 지금까지 아홉 언어 전부가 **`1.0.0`**을 게시했습니다 — 한 물결에 닿은 것은 1.0 기준(`git show d4e8958:docs/superpowers/plans/release-1.0.md`)을 아홉 곳이 함께 충족해서이고, 번호는 언어마다 따로 움직입니다. ⚠️ 어느 레지스트리에 실제로 올라갔는지는 이 파일이 아니라 `scripts/lib/deploy-facts.sh`의 `df_published_version`이 소유합니다 — 태그를 밀었다는 것과 게시됐다는 것은 다릅니다.

> 이전 릴리스(월별 보관본): [2026-12](changelog/2026-12.md) · [2026-11](changelog/2026-11.md) · [2026-10](changelog/2026-10.md) · [2026-09](changelog/2026-09.md) · [2026-08](changelog/2026-08.md)

## [Unreleased]

미출시 변경은 변경마다 `changelog.d/` 의 조각 파일 하나로 둡니다(쓰는 법은 CONTRIBUTING.md) — 모아 보기: `node scripts/changelog.mjs preview`. 릴리스 때 `node scripts/changelog.mjs release` 가 이 절 아래 날짜 절로 옮깁니다.

## [1.8.0] - 2027-01-02 (PHP)

**PHP 만 내보내는 minor 입니다.** 아래 Security 의 넷 때문에 먼저 냅니다 — 그중 `introspect()` 는 `{"active":true}` 를 실은 리다이렉트 응답을 유효한 토큰으로 읽었습니다. 공개 API 는 추가만 있고 삭제는 없습니다(아래 Added 넷).

⚠️ 아래 항목 가운데 여럿이 다른 언어를 함께 말하지만, **이 릴리스가 담은 것은 PHP 뿐입니다.** 같은 변경의 다른 언어 몫은 아직 미출시이고 그 언어의 다음 릴리스에 실립니다.

⚠️ 동작이 바뀝니다 — `AuthClient` 를 직접 짓는 코드는 3xx 에서 `KeycloakAuthError` 를 받고, `User-Agent` 가 `keycloak-sdk-php/1.8.0` 이 되며, `crit` 머리나 유한한 수가 아닌 `exp` 를 가진 토큰은 거부됩니다. 올리기 전에 Changed 와 Security 를 읽으십시오.

### Added
- **(PHP)** admin 파사드에 하위 리소스 메서드 열다섯: client role(목록 · 조회 · 생성 · 수정 · 삭제)과 사용자의 client role 매핑(목록 · 부여 · 회수), client secret 조회 · 재발급, 사용자 비밀번호 재설정(`temporary` 는 필수 인자) · 자격증명 목록 · 삭제, 세션 목록 · 전체 로그아웃. 역할 부여 · 회수(realm · client)에 빈 목록을 주면 `[]` 를 보내 아무것도 바꾸지 않는다 — Keycloak 은 본문이 없거나 `null` 인 회수를 「전부 회수」로 읽는다.
- **(PHP)** admin 파사드에 리소스 사이 관계 일곱: 사용자의 realm 역할 매핑(목록 — 직접 매핑만 · 부여 · 회수 — 역할은 `roles.get` 이 돌려준 표현 그대로 넘긴다), 사용자의 그룹 목록 · 그룹 가입 · 탈퇴, 그룹 멤버 목록. 경로의 id 는 기존 메서드와 같은 조각 인코딩을 지나고 오류는 SDK 타입으로 바뀐다. 이름은 언어 관용을 따른다(각 README).
- **(PHP)** 다른 realm 의 사용자 · 클라이언트 · 역할 · 그룹을 같은 admin 클라이언트로 관리한다 — `forRealm(name)`(Python · Ruby · Rust `for_realm` · Go · .NET `ForRealm` · Node `withOptions({ realm })`). 바뀌는 것은 요청 경로의 realm 뿐이다: 토큰은 설정된 realm 에서 받은 하나를 함께 쓰므로 그 서비스 계정이 대상 realm 의 권한을 가져야 한다(예: `master` 의 클라이언트). 이름은 설정의 realm 과 같은 검사 · 인코딩을 지난다. ⚠️ 애플리케이션이 고른 이름만 넘긴다 — 요청에서 받은 이름을 그대로 넘기면 `master` 계정은 모든 realm 을 연다. 전에는 `raw()` 로 내려가야 했다.
- **(PHP)** 로그인(인가) URL 에 추가 매개변수 — `login_hint` · `prompt` · `kc_idp_hint` · `ui_locales` · `acr_values` · `max_age` 등을 이름 → 값으로 넘긴다. 값은 퍼센트 인코딩되어 준 그대로 도착한다. SDK 가 싣는 이름과 URL 에 있어서는 안 되는 이름(`state` · `redirect_uri` · `request` · `response_mode` · `client_secret` 등), 대소문자만 다른 중복, 허용 밖 글자의 이름, UTF-8 이 아닌 값은 설정 오류로 거부하고 문구는 값을 싣지 않는다. 꼴은 언어 관용을 따른다: Go `BuildAuthorizationRequestWithParams` · Rust `create_authorization_request_with_params` · Python `extra_params=` · Ruby `extra_params:` · Node `{ extraParams }` · PHP 둘째 인자 · Java/Kotlin/.NET 오버로드. 기존 호출은 그대로다.

### Changed
- **(PHP)** SDK 가 보내는 모든 요청의 `User-Agent` 가 `keycloak-sdk-<언어>/<판>`(예: `keycloak-sdk-node/1.2.0`) 하나다 — 그랜트 · introspection · logout · JWKS · admin · `raw()`. 전에는 하위 라이브러리의 값이거나(`python-requests/…` · `Java/…` · `Go-http-client/…` · `GuzzleHttp/7` …) 없었다(.NET · Rust). ⚠️ 프록시 · WAF · 로그 규칙이 옛 값을 가리면 고친다. JVM 의 `http.agent` 는 그대로 앞에 붙고 이제 admin 에도 붙는다. 소비자가 주입한 HTTP 클라이언트와 `raw()` 에 직접 단 값은 바꾸지 않는다. 판을 알 수 없는 빌드(Go 의 `replace` · 로컬 모듈, PHP 의 브랜치 설치)는 이름만 보낸다.

### Fixed
- **(PHP)** 터무니없이 큰 `expires_in` 이 SDK 밖의 예외로 새지 않는다 — Java · Kotlin 은 `DateTimeException`, PHP 의 토큰 공급자는 `TypeError` 였고 PHP auth 는 이미 만료된 토큰을 돌려줬다. 이제 만료 시각이 표현할 수 있는 끝 값으로 포화한다(Go · .NET · Rust 와 같다).
- **(PHP)** UTF-8 로 쓸 수 없는 realm 이름(짝 없는 서로게이트 · 잘못된 바이트)을 설정과 다른 realm 의 admin 양쪽에서 설정 오류로 거부한다. 전에는 `%3F` · `%EF%BF%BD` · `%FF` 로 바뀌어 다른 이름으로 요청이 나갔다. Keycloak 에 있을 수 없는 이름이라 동작하던 설정은 달라지지 않는다.

### Security
- **(PHP)** 서명된 토큰의 클레임 모양을 나머지 언어와 맞춘다. `exp` 는 유한한 JSON 수여야 한다 — Node · PHP 는 `1e400` 을 만료되지 않는 토큰으로, PHP · .NET 은 문자열 `exp` 를 받았다. `iss` 는 문자열이어야 한다 — Rust 는 맞는 값이 든 배열도 받았다. 페이로드가 JSON 객체가 아니면 `TokenValidationError` 다 — Python 은 joserfc 1.8 앞 판에서 raw `TypeError` · `ValueError` 를 냈고 이름 · 값 쌍의 목록은 클레임으로 읽었다.
- **(PHP)** `crit` 가 있는 JWT 머리를 아홉 언어 모두 거부한다(RFC 7515 §4.1.11 — 이 SDK 가 처리하는 확장 매개변수는 없다 · 아무것도 부르지 않는 `null` 은 Java · Kotlin · Go · Rust 에서 「없음」과 같다). 전에는 realm 키로 서명된 토큰이면 PHP · Rust · .NET · Ruby 는 무엇이 적혀 있든, Java · Kotlin · Go · Node · Python 은 `b64` 면 받을 수 있었다. 기본 설정의 Keycloak 은 `crit` 를 쓰지 않으므로 그 토큰은 달라지지 않는다.
- **(PHP)** PHP: `AuthClient` 가 받은 Guzzle 클라이언트의 `allow_redirects` 와 무관하게 리다이렉트를 따르지 않는다. 그 클라이언트가 Guzzle 기본값이면 다른 오리진으로 간 307 · 308 이 `client_secret` · 인가 코드와 `code_verifier` · `refresh_token` · introspection 대상 토큰을 다시 보냈고, SDK 는 거기서 온 답을 썼다. 이제 3xx 는 `KeycloakAuthError` 다 — Keycloak 앞의 307 · 308 리다이렉트에 기대던 배포는 최종 주소를 `serverUrl` 에 적는다. `KeycloakClient::create()` 는 원래 따르지 않는다.
- **(PHP)** PHP: `introspect()` 가 200 이 아닌 답의 본문을 결과로 받지 않는다. 전에는 `{"active":true}` 를 실은 3xx 가 유효한 토큰으로 읽혔다 — `KeycloakClient::create()` 도 그랬다(`http_errors` 를 끈 클라이언트를 넘기면 400 · 401 · 500 도). 이제 `KeycloakAuthError`(`introspection failed`)다.

