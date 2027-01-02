# Changelog

이 프로젝트의 주요 변경사항을 기록합니다. 형식은 [Keep a Changelog](https://keepachangelog.com/ko/1.1.0/)를 따르며, 버전은 [SemVer](https://semver.org/lang/ko/)를 지향합니다.

> 이 리포지토리는 **폴리글랏 SDK**입니다. 9개 언어가 독립 배포되며(언어 · 패키지 좌표는 [README](README.md)), 아래 항목은 언어 태그로 구분합니다. 지금까지 아홉 언어 전부가 **`1.0.0`**을 게시했습니다 — 한 물결에 닿은 것은 1.0 기준(`git show d4e8958:docs/superpowers/plans/release-1.0.md`)을 아홉 곳이 함께 충족해서이고, 번호는 언어마다 따로 움직입니다. ⚠️ 어느 레지스트리에 실제로 올라갔는지는 이 파일이 아니라 `scripts/lib/deploy-facts.sh`의 `df_published_version`이 소유합니다 — 태그를 밀었다는 것과 게시됐다는 것은 다릅니다.

> 이전 릴리스(월별 보관본): [2026-12](changelog/2026-12.md) · [2026-11](changelog/2026-11.md) · [2026-10](changelog/2026-10.md) · [2026-09](changelog/2026-09.md) · [2026-08](changelog/2026-08.md)

## [Unreleased]

미출시 변경은 변경마다 `changelog.d/` 의 조각 파일 하나로 둡니다(쓰는 법은 CONTRIBUTING.md) — 모아 보기: `node scripts/changelog.mjs preview`. 릴리스 때 `node scripts/changelog.mjs release` 가 이 절 아래 날짜 절로 옮깁니다.

## [물결] - 2027-01-02 (Python 1.3.0 · .NET 1.3.0 · Ruby 1.7.0 · Node 1.3.0 · Rust 1.4.0 · Java 1.5.0 · Kotlin 1.3.0 · Go 1.5.0)

**2027-01-02 열한째 릴리스 물결 — PHP 를 뺀 여덟 언어가 minor 로 올라갑니다.** PHP 는 보안 수정 때문에 같은 날 먼저 `1.8.0` 으로 나갔고(아래 절), 이 물결은 같은 변경의 나머지 여덟 언어 몫과 언어별 변경을 싣습니다. 여덟 언어 모두 공개 API 는 추가만 있고 삭제는 없습니다 — admin 메서드 22개, 다른 realm 의 admin, 로그인 URL 의 추가 매개변수(아래 Added). .NET · Rust 는 폐기 표시가 있습니다(각 언어 절 Deprecated).

⚠️ 동작이 바뀝니다 — 모든 요청의 `User-Agent` 가 `keycloak-sdk-<언어>/<판>` 이 되고, `crit` 머리가 있는 토큰은 거부됩니다. 경고를 오류로 짓는 .NET · Rust 소비자가 폐기된 생성자를 쓰면 빌드가 멈춥니다. 올리기 전에 Changed · Deprecated · Security 를 읽으십시오.

번호는 Ruby `1.7.0`, Java · Go `1.5.0`, Rust `1.4.0`, Python · .NET · Node · Kotlin `1.3.0` 입니다 — 같은 번호라도 언어마다 다른 릴리스입니다. 실제로 어디까지 게시됐는지는 이 파일이 아니라 `scripts/lib/deploy-facts.sh` 의 `df_published_version` 이 소유합니다.

### Added
- **(Python · .NET · Ruby · Node · Rust · Java · Kotlin · Go)** admin 파사드에 하위 리소스 메서드 열다섯: client role(목록 · 조회 · 생성 · 수정 · 삭제)과 사용자의 client role 매핑(목록 · 부여 · 회수), client secret 조회 · 재발급, 사용자 비밀번호 재설정(`temporary` 는 필수 인자) · 자격증명 목록 · 삭제, 세션 목록 · 전체 로그아웃. 역할 부여 · 회수(realm · client)에 빈 목록을 주면 `[]` 를 보내 아무것도 바꾸지 않는다 — Keycloak 은 본문이 없거나 `null` 인 회수를 「전부 회수」로 읽는다.
- **(Python · .NET · Ruby · Node · Rust · Java · Kotlin · Go)** admin 파사드에 리소스 사이 관계 일곱: 사용자의 realm 역할 매핑(목록 — 직접 매핑만 · 부여 · 회수 — 역할은 `roles.get` 이 돌려준 표현 그대로 넘긴다), 사용자의 그룹 목록 · 그룹 가입 · 탈퇴, 그룹 멤버 목록. 경로의 id 는 기존 메서드와 같은 조각 인코딩을 지나고 오류는 SDK 타입으로 바뀐다. 이름은 언어 관용을 따른다(각 README).
- **(Python · .NET · Ruby · Node · Rust · Java · Kotlin · Go)** 다른 realm 의 사용자 · 클라이언트 · 역할 · 그룹을 같은 admin 클라이언트로 관리한다 — `forRealm(name)`(Python · Ruby · Rust `for_realm` · Go · .NET `ForRealm` · Node `withOptions({ realm })`). 바뀌는 것은 요청 경로의 realm 뿐이다: 토큰은 설정된 realm 에서 받은 하나를 함께 쓰므로 그 서비스 계정이 대상 realm 의 권한을 가져야 한다(예: `master` 의 클라이언트). 이름은 설정의 realm 과 같은 검사 · 인코딩을 지난다. ⚠️ 애플리케이션이 고른 이름만 넘긴다 — 요청에서 받은 이름을 그대로 넘기면 `master` 계정은 모든 realm 을 연다. 전에는 `raw()` 로 내려가야 했다.
- **(Python · .NET · Ruby · Node · Rust · Java · Kotlin · Go)** 로그인(인가) URL 에 추가 매개변수 — `login_hint` · `prompt` · `kc_idp_hint` · `ui_locales` · `acr_values` · `max_age` 등을 이름 → 값으로 넘긴다. 값은 퍼센트 인코딩되어 준 그대로 도착한다. SDK 가 싣는 이름과 URL 에 있어서는 안 되는 이름(`state` · `redirect_uri` · `request` · `response_mode` · `client_secret` 등), 대소문자만 다른 중복, 허용 밖 글자의 이름, UTF-8 이 아닌 값은 설정 오류로 거부하고 문구는 값을 싣지 않는다. 꼴은 언어 관용을 따른다: Go `BuildAuthorizationRequestWithParams` · Rust `create_authorization_request_with_params` · Python `extra_params=` · Ruby `extra_params:` · Node `{ extraParams }` · PHP 둘째 인자 · Java/Kotlin/.NET 오버로드. 기존 호출은 그대로다.

### Changed
- **(Python · .NET · Ruby · Node · Rust · Java · Kotlin · Go)** SDK 가 보내는 모든 요청의 `User-Agent` 가 `keycloak-sdk-<언어>/<판>`(예: `keycloak-sdk-node/1.3.0`) 하나다 — 그랜트 · introspection · logout · JWKS · admin · `raw()`. 전에는 하위 라이브러리의 값이거나(`python-requests/…` · `Java/…` · `Go-http-client/…` · `GuzzleHttp/7` …) 없었다(.NET · Rust). ⚠️ 프록시 · WAF · 로그 규칙이 옛 값을 가리면 고친다. JVM 의 `http.agent` 는 그대로 앞에 붙고 이제 admin 에도 붙는다. 소비자가 주입한 HTTP 클라이언트(Rust 는 `with_http_builder` 의 빌더도)와 `raw()` 에 직접 단 값은 바꾸지 않는다. 판을 알 수 없는 빌드(Go 의 `replace` · 로컬 모듈, PHP 의 브랜치 설치)는 이름만 보낸다.

### Fixed
- **(Java · Kotlin)** 터무니없이 큰 `expires_in` 이 SDK 밖의 예외로 새지 않는다 — Java · Kotlin 은 `DateTimeException`, PHP 의 토큰 공급자는 `TypeError` 였고 PHP auth 는 이미 만료된 토큰을 돌려줬다. 이제 만료 시각이 표현할 수 있는 끝 값으로 포화한다(Go · Rust 와 같다 — .NET 은 정수 범위를 넘는 수명을 「모름」으로 읽는다).
- **(.NET · Ruby · Node · Java · Kotlin · Go)** UTF-8 로 쓸 수 없는 realm 이름(짝 없는 서로게이트 · 잘못된 바이트)을 설정과 다른 realm 의 admin 양쪽에서 설정 오류로 거부한다. 전에는 `%3F` · `%EF%BF%BD` · `%FF` 로 바뀐 이름으로 요청이 나갔고, Ruby 는 UTF-8 문자열이면 Ruby 의 인코딩 예외를 그대로 던졌다. Keycloak 에 있을 수 없는 이름이라 동작하던 설정은 달라지지 않는다.
- **(Node · Rust)** `ClientCredentialsTokenProvider` 가 캐시한 토큰의 기한을 단조 시계로 잰다(Ruby · Go · .NET 과 같다) — 벽시계가 뒤로 가면(NTP · VM 재개 · 수동 변경) 만료된 토큰을 계속 주고, 앞으로 가면 산 토큰을 두고 다시 부여받았다. 앞당김 규칙과 `TokenSet` 의 만료 판정은 그대로다.

### Security
- **(Python · .NET · Node · Rust)** 서명된 토큰의 클레임 모양을 나머지 언어와 맞춘다. `exp` 는 유한한 JSON 수여야 한다 — Node · PHP 는 `1e400` 을 만료되지 않는 토큰으로, PHP · .NET 은 문자열 `exp` 를 받았다. `iss` 는 문자열이어야 한다 — Rust 는 맞는 값이 든 배열도 받았다. 페이로드가 JSON 객체가 아니면 `TokenValidationError` 다 — Python 은 joserfc 1.8 앞 판에서 raw `TypeError` · `ValueError` 를 냈고 이름 · 값 쌍의 목록은 클레임으로 읽었다.
- **(Python · .NET · Ruby · Node · Rust · Java · Kotlin · Go)** `crit` 가 있는 JWT 머리를 아홉 언어 모두 거부한다(RFC 7515 §4.1.11 — 이 SDK 가 처리하는 확장 매개변수는 없다 · 아무것도 부르지 않는 `null` 은 Java · Kotlin · Go · Rust 에서 「없음」과 같다). 전에는 realm 키로 서명된 토큰이면 PHP · Rust · .NET · Ruby 는 무엇이 적혀 있든, Java · Kotlin · Go · Node · Python 은 `b64` 면(Java · Kotlin · Go · Python 은 빈 목록, Python 은 등록된 머리 이름도) 받을 수 있었다. 기본 설정의 Keycloak 은 `crit` 를 쓰지 않으므로 그 토큰은 달라지지 않는다.

## [1.3.0] - 2027-01-02 (Python · .NET · Node · Kotlin)

같은 물결의 머리말과 여러 절에 걸친 항목은 위 `[물결] - 2027-01-02` 절에 있습니다.

**Python · .NET · Node · Kotlin 의 minor 입니다** — 같은 `1.3.0` 이지만 네 언어의 서로 다른 릴리스입니다. 공개 API 는 위 물결 절 Added 넷에 더해 추가만 있습니다: .NET `AddKeycloak` 의 팩토리 오버로드와 `HttpMessageHandler` 를 받는 생성자 둘, Node 의 `AbortSignal` 취소(auth · admin). Python · Kotlin 은 물결 절의 것이 전부입니다. 삭제는 없습니다. ⚠️ .NET 의 `HttpClient` 생성자 둘은 폐기 표시이고 2.0 에서 뺍니다(아래 Deprecated).

### Added
- **(.NET)** .NET: `AddKeycloak(Func<IServiceProvider, KeycloakConfig>)` 오버로드 — 설정을 컨테이너에서(예: `IOptions<KeycloakConfig>`) 받는다. 팩토리는 처음 해석될 때 돌고(던졌으면 다음 해석에서 다시), 잘못된 설정은 그때 `KeycloakConfigException` 이다. 새 의존은 없다. 설정 바인딩은 목록 기본값에 덧붙인다(`SignatureAlgorithms` 에 `ES256` → `["RS256", "ES256"]`) — README 에 경고와 고정 방법을 적었다.
- **(Node)** Node: `AuthClient` 의 네트워크 메서드 다섯(`clientCredentialsToken` · `exchangeCode` · `refresh` · `introspect` · `logout`)이 마지막 인자로 `{ signal }`(`CallOptions`)을 받는다 — 이미 취소된 신호는 아무것도 보내지 않고, 도중 취소는 요청을 닫는다. 어느 쪽이든 신호의 `reason` 으로 거부한다(`KeycloakTransportError` 가 아니다). `readTimeoutMs` 는 그대로다. 교환 뒤 id_token 검사와 `validate` 는 취소하지 않는다(JWKS 조회는 끝까지 간다). 기존 서명은 오버로드로 남아 선언된 API 줄은 사라지지 않는다.
- **(Node)** Node: admin 호출도 `AbortSignal` 로 취소한다 — `admin.withOptions({ signal })` 가 같은 다섯 리소스(`AdminResources`)를 돌려주고, 그것으로 하는 모든 호출이 신호를 받는다. 규칙은 auth 와 같다: 이미 취소된 신호는 아무것도(토큰 발급도) 보내지 않고, 도중 취소는 요청을 닫으며, 신호의 `reason` 으로 거부한다. 쓰기의 취소는 되돌리기가 아니다 — 서버가 이미 적용했을 수 있다. 다른 호출과 나눠 쓰는 토큰 발급은 취소하지 않고 그 호출의 기다림만 끝낸다. `raw()` 와 기존 호출은 그대로다.
- **(.NET)** .NET: `AuthClient` · `JwtValidator` 에 `HttpMessageHandler` 를 받는 생성자 — 완성된 `HttpClient` 대신 핸들러를 받아 그 끝의 `SocketsHttpHandler` · `HttpClientHandler` 에서 리다이렉트를 끈다(`DelegatingHandler` 뒤라도). 이미 요청을 보낸 핸들러가 리다이렉트를 따르면 `KeycloakConfigException` 이다. TLS · 프록시 · 연결 타임아웃은 핸들러의 것이고, 읽기 타임아웃과 토큰 응답 1 MiB 상한은 `KeycloakClient.Create` 와 같이 SDK 가 건다. 핸들러의 해제는 호출자의 몫이다.

### Changed
- **(.NET)** `Microsoft.IdentityModel.JsonWebTokens` · `Microsoft.IdentityModel.Protocols.OpenIdConnect` 의 하한이 8.25.0 → 8.26.0 이다. ⚠️ 8.25.0 을 직접 고정한 프로젝트는 복원이 `NU1605` 로 실패한다 — 고정을 올린다.

### Deprecated
- **(.NET)** .NET: `HttpClient` 를 받는 `AuthClient` · `JwtValidator` 생성자 — 완성된 클라이언트의 리다이렉트 설정은 SDK 가 보지도 바꾸지도 못한다. .NET 기본값이면 다른 오리진으로 간 307 · 308 이 인가 코드와 `code_verifier` · `refresh_token` · introspection 대상 토큰 · (로그아웃) `client_secret` 을 다시 보내고, `JwtValidator` 는 다른 오리진의 키로 검증한다. `HttpMessageHandler` 를 받는 생성자로 옮긴다. 동작은 그대로이고 2.0 에서 뺀다 — 경고를 오류로 짓는 소비자는 CS0618 에 걸리고, 그 자리에 형 없는 `new()` · `null` · `default` 를 적은 코드는 오버로드가 모호해져(CS0121) 컴파일되지 않는다. `KeycloakClient.Create` 만 쓰는 코드는 바꿀 것이 없다.

### Fixed
- **(Node)** Node: `KeycloakClient.close()` 가 아직 생성 중인 `admin()` 을 기다려 함께 닫는다 — 전에는 그 admin 의 연결 풀이 열린 채 남았다. admin 정리가 실패해도 auth 는 닫는다.
- **(Node)** Node 의 프록시 스위치(`NODE_USE_ENV_PROXY=1` · `--use-env-proxy`)를 켜면 SDK 의 요청도 `HTTP_PROXY` · `HTTPS_PROXY` · `NO_PROXY` 를 따른다 — 요청마다 자기 연결 풀을 실어 앱의 다른 요청과 달리 프록시를 건너뛰었다. 스위치가 꺼져 있으면 전과 같다. 쓸 수 없는 프록시 URL 은 값을 인용하지 않는 `KeycloakConfigError` 다.
- **(Python)** Python: 머리 줄(RFC 1421 `이름: 값`)이 달린 RSA PEM 을 `PrivateKeyJwt` 가 받는다 — EC 키는 받으면서 RSA 만 원시 `IndexError` 를 던졌다.
- **(.NET · Node)** `ClientCredentialsTokenProvider` 가 토큰 소스를 60 초까지만 기다린다(Go 와 같다) — 제 타임아웃이 없는 소비자 소스가 한 번 멈추면 그 뒤 모든 admin 호출이 그 부여에 합류해 프로세스를 다시 띄울 때까지 막혔다. 기다리던 호출은 전송 오류(`token source did not answer within 60 seconds`)로 끝나고, 늦은 답은 버리며, 다음 호출이 다시 묻는다. .NET 은 소스에 그때 취소되는 `CancellationToken` 을 준다. ⚠️ 읽기 타임아웃을 60 초 넘게 둔 설정도 admin 토큰 발급은 60 초에 끊긴다.

### Security
- **(Node)** Node: 서명을 보기 전의 토큰이 고른 `crit` 머리 이름이 검증 오류의 메시지와 원인에 그대로(CR · LF 까지) 실리던 것을 막는다 — 키 없는 토큰으로 소비자 로그에 한 줄을 지어낼 수 있었다. 이제 고정 문구로 거부한다. 받아들이는 토큰은 달라지지 않는다.

## [1.7.0] - 2027-01-02 (Ruby)

같은 물결의 머리말과 여러 절에 걸친 항목은 위 `[물결] - 2027-01-02` 절에 있습니다.

**Ruby 의 minor 입니다.** 공개 API 는 위 물결 절 Added 넷이 전부이고 삭제는 없습니다. ⚠️ `create_authorization_request` 가 빈 `state` · `nonce` 를 거부합니다(아래 Security).

### Added
- **(Ruby)** 새 역할 매핑 메서드 넷(`add_realm_roles` · `remove_realm_roles` · `add_client_roles` · `remove_client_roles` — 위 물결 절)은 `nil` · 빈 문자열 · `"null"` 을 요청 전에 `TransportError` 로 거부한다 — 본문 없는 DELETE 를 Keycloak 은 그 경로의 매핑을 **전부** 지우라는 뜻으로 읽는다. 배열과 이미 직렬화한 목록(`"[…]"`)은 받는다.

### Security
- **(Ruby)** Ruby: `create_authorization_request` 에 빈 `state` · `nonce`(빈 문자열 · 공백 · `false`)나 배열 · 해시를 주면 `ConfigError` 로 거부한다 — 전에는 URL 에서 조용히 빠지거나 `state[]=` · 해시의 `inspect` 글로 나가 CSRF · 재생 검사가 없는 로그인이 나갔다. `nil` 은 이제 안 준 것과 같이 새로 만든다(전에는 `nil` 도 URL 에서 빠졌다). ⚠️ 문자열이 아닌 값은 보낸 문자열(`to_s`)로 돌려준다.

## [1.4.0] - 2027-01-02 (Rust)

같은 물결의 머리말과 여러 절에 걸친 항목은 위 `[물결] - 2027-01-02` 절에 있습니다.

**Rust 의 minor 입니다.** 공개 API 는 위 물결 절 Added 넷에 더해 저수준 생성자 넷의 `with_http_builder` 가 생겼고 삭제는 없습니다. ⚠️ 그 넷의 `new` 는 폐기 표시이고 2.0 에서 뺍니다(아래 Deprecated).

### Added
- **(Rust)** Rust: 저수준 생성자 넷에 `with_http_builder` — `AdminClient` · `AuthClient` · `ClientCredentialsTokenProvider` · `jwks::JwksStore` 가 완성된 클라이언트 대신 `reqwest::ClientBuilder` 를 받아 리다이렉트를 끄고 짓는다(빌더에 실린 정책은 덮는다). admin 은 압축 해제도 끈다. TLS · 프록시 · 머리 · 타임아웃은 빌더의 것이다 — reqwest 는 타임아웃 기본값이 없으므로 빌더에 건다(설정의 `connect_timeout` · `read_timeout` 은 여기 쓰이지 않는다). 설정을 받는 셋은 `KeycloakConfig::new` 뒤에 바뀐 `server_url` · `realm` 을 다시 검사해 `KeycloakError::Config` 로 거부한다.

### Changed
- **(Rust)** Rust: `pkcs8` 0.10 → 0.11(`private_key_jwt` 의 PEM·PKCS#8 해석만 — 서명은 그대로 `ring`). 0.11 은 이미 `openidconnect` 가 들이던 판이라 새 패키지는 없다. 0.11 의 `SecretDocument::from_pem` 은 CRLF PEM 을 `Pem(Base64(InvalidEncoding))` 으로 거절하므로(실측) 디코드 전에 CRLF 를 LF 로 읽는다 — Windows 에서 저장한 PEM 은 전과 같이 받는다.

### Deprecated
- **(Rust)** Rust: `AdminClient::new` · `AuthClient::new` · `ClientCredentialsTokenProvider::new` · `JwksStore::new` — 받은 `reqwest::Client` 를 그대로 쓰므로, 그것이 리다이렉트를 따르면(reqwest 기본) SDK 가 막지 못한다. 다른 오리진으로 간 307 · 308 이 다시 보내는 것은 `AuthClient` 가 인가 코드와 `code_verifier` · `refresh_token` · introspection 대상 토큰 · (로그아웃) `client_secret`, `AdminClient` 가 요청 본문(POST 아닌 요청은 301 · 302 도)이고, `JwksStore` 는 다른 오리진의 키로 검증하게 된다. `ClientCredentialsTokenProvider` 의 시크릿은 다시 가지 않는다. `with_http_builder` 로 옮긴다. 동작은 그대로이고 2.0 에서 뺀다 — `-D warnings` 로 짓는 소비자는 폐기 경고에 걸린다. `KeycloakClient` 만 쓰는 코드는 바꿀 것이 없다.

## [1.5.0] - 2027-01-02 (Java · Go)

같은 물결의 머리말과 여러 절에 걸친 항목은 위 `[물결] - 2027-01-02` 절에 있습니다.

**Java · Go 의 minor 입니다** — 같은 `1.5.0` 이지만 두 언어의 서로 다른 릴리스입니다. 공개 API 는 둘 다 위 물결 절 Added 넷이 전부이고 삭제는 없습니다(Java core 에는 SDK 가 제 `User-Agent` 값을 읽는 `UserAgent` 클래스도 보입니다).

### Changed
- **(Go)** Go: 통합 시험을 제 모듈(`go/integration`)로 옮겨 SDK 의 `go.mod` 에서 `testcontainers-go` 와, 그것이 끌어오거나 바닥을 올리던 간접 의존 48개가 빠졌습니다. 전에는 시험에서만 쓰는 모듈이 소비자의 모듈 그래프(`go list -m all`)와 `go.sum` 에 실렸습니다. 공개 API 와 남은 의존의 버전은 그대로입니다.

## [1.8.0] - 2027-01-02 (PHP)

**PHP 만 내보내는 minor 입니다.** 아래 Security 의 넷 때문에 먼저 냅니다 — 그중 `introspect()` 는 `{"active":true}` 를 실은 리다이렉트 응답을 유효한 토큰으로 읽었습니다. 공개 API 는 추가만 있고 삭제는 없습니다(아래 Added 넷).

⚠️ 아래 항목 가운데 여럿이 다른 언어를 함께 말하지만, **이 릴리스가 담은 것은 PHP 뿐입니다.** 같은 변경의 다른 언어 몫은 위 `[물결] - 2027-01-02` 절과 그 언어별 절에 있습니다.

⚠️ 동작이 바뀝니다 — `AuthClient` 를 직접 짓는 코드는 3xx 에서 `KeycloakAuthError` 를 받고, `User-Agent` 가 `keycloak-sdk-php/1.8.0` 이 되며, `crit` 머리나 유한한 수가 아닌 `exp` 를 가진 토큰은 거부됩니다. 올리기 전에 Changed 와 Security 를 읽으십시오.

### Added
- **(PHP)** admin 파사드에 하위 리소스 메서드 열다섯: client role(목록 · 조회 · 생성 · 수정 · 삭제)과 사용자의 client role 매핑(목록 · 부여 · 회수), client secret 조회 · 재발급, 사용자 비밀번호 재설정(`temporary` 는 필수 인자) · 자격증명 목록 · 삭제, 세션 목록 · 전체 로그아웃. 역할 부여 · 회수(realm · client)에 빈 목록을 주면 `[]` 를 보내 아무것도 바꾸지 않는다 — Keycloak 은 본문이 없거나 `null` 인 회수를 「전부 회수」로 읽는다.
- **(PHP)** admin 파사드에 리소스 사이 관계 일곱: 사용자의 realm 역할 매핑(목록 — 직접 매핑만 · 부여 · 회수 — 역할은 `roles.get` 이 돌려준 표현 그대로 넘긴다), 사용자의 그룹 목록 · 그룹 가입 · 탈퇴, 그룹 멤버 목록. 경로의 id 는 기존 메서드와 같은 조각 인코딩을 지나고 오류는 SDK 타입으로 바뀐다. 이름은 언어 관용을 따른다(각 README).
- **(PHP)** 다른 realm 의 사용자 · 클라이언트 · 역할 · 그룹을 같은 admin 클라이언트로 관리한다 — `forRealm(name)`(Python · Ruby · Rust `for_realm` · Go · .NET `ForRealm` · Node `withOptions({ realm })`). 바뀌는 것은 요청 경로의 realm 뿐이다: 토큰은 설정된 realm 에서 받은 하나를 함께 쓰므로 그 서비스 계정이 대상 realm 의 권한을 가져야 한다(예: `master` 의 클라이언트). 이름은 설정의 realm 과 같은 검사 · 인코딩을 지난다. ⚠️ 애플리케이션이 고른 이름만 넘긴다 — 요청에서 받은 이름을 그대로 넘기면 `master` 계정은 모든 realm 을 연다. 전에는 `raw()` 로 내려가야 했다.
- **(PHP)** 로그인(인가) URL 에 추가 매개변수 — `login_hint` · `prompt` · `kc_idp_hint` · `ui_locales` · `acr_values` · `max_age` 등을 이름 → 값으로 넘긴다. 값은 퍼센트 인코딩되어 준 그대로 도착한다. SDK 가 싣는 이름과 URL 에 있어서는 안 되는 이름(`state` · `redirect_uri` · `request` · `response_mode` · `client_secret` 등), 대소문자만 다른 중복, 허용 밖 글자의 이름, UTF-8 이 아닌 값은 설정 오류로 거부하고 문구는 값을 싣지 않는다. 꼴은 언어 관용을 따른다: Go `BuildAuthorizationRequestWithParams` · Rust `create_authorization_request_with_params` · Python `extra_params=` · Ruby `extra_params:` · Node `{ extraParams }` · PHP 둘째 인자 · Java/Kotlin/.NET 오버로드. 기존 호출은 그대로다.

### Changed
- **(PHP)** SDK 가 보내는 모든 요청의 `User-Agent` 가 `keycloak-sdk-<언어>/<판>`(예: `keycloak-sdk-node/1.3.0`) 하나다 — 그랜트 · introspection · logout · JWKS · admin · `raw()`. 전에는 하위 라이브러리의 값이거나(`python-requests/…` · `Java/…` · `Go-http-client/…` · `GuzzleHttp/7` …) 없었다(.NET · Rust). ⚠️ 프록시 · WAF · 로그 규칙이 옛 값을 가리면 고친다. JVM 의 `http.agent` 는 그대로 앞에 붙고 이제 admin 에도 붙는다. 소비자가 주입한 HTTP 클라이언트와 `raw()` 에 직접 단 값은 바꾸지 않는다. 판을 알 수 없는 빌드(Go 의 `replace` · 로컬 모듈, PHP 의 브랜치 설치)는 이름만 보낸다.

### Fixed
- **(PHP)** 터무니없이 큰 `expires_in` 이 SDK 밖의 예외로 새지 않는다 — Java · Kotlin 은 `DateTimeException`, PHP 의 토큰 공급자는 `TypeError` 였고 PHP auth 는 이미 만료된 토큰을 돌려줬다. 이제 만료 시각이 표현할 수 있는 끝 값으로 포화한다(Go · Rust 와 같다 — .NET 은 정수 범위를 넘는 수명을 「모름」으로 읽는다).
- **(PHP)** UTF-8 로 쓸 수 없는 realm 이름(짝 없는 서로게이트 · 잘못된 바이트)을 설정과 다른 realm 의 admin 양쪽에서 설정 오류로 거부한다. 전에는 `%3F` · `%EF%BF%BD` · `%FF` 로 바뀌어 다른 이름으로 요청이 나갔다. Keycloak 에 있을 수 없는 이름이라 동작하던 설정은 달라지지 않는다.

### Security
- **(PHP)** 서명된 토큰의 클레임 모양을 나머지 언어와 맞춘다. `exp` 는 유한한 JSON 수여야 한다 — Node · PHP 는 `1e400` 을 만료되지 않는 토큰으로, PHP · .NET 은 문자열 `exp` 를 받았다. `iss` 는 문자열이어야 한다 — Rust 는 맞는 값이 든 배열도 받았다. 페이로드가 JSON 객체가 아니면 `TokenValidationError` 다 — Python 은 joserfc 1.8 앞 판에서 raw `TypeError` · `ValueError` 를 냈고 이름 · 값 쌍의 목록은 클레임으로 읽었다.
- **(PHP)** `crit` 가 있는 JWT 머리를 아홉 언어 모두 거부한다(RFC 7515 §4.1.11 — 이 SDK 가 처리하는 확장 매개변수는 없다 · 아무것도 부르지 않는 `null` 은 Java · Kotlin · Go · Rust 에서 「없음」과 같다). 전에는 realm 키로 서명된 토큰이면 PHP · Rust · .NET · Ruby 는 무엇이 적혀 있든, Java · Kotlin · Go · Node · Python 은 `b64` 면 받을 수 있었다. 기본 설정의 Keycloak 은 `crit` 를 쓰지 않으므로 그 토큰은 달라지지 않는다.
- **(PHP)** PHP: `AuthClient` 가 받은 Guzzle 클라이언트의 `allow_redirects` 와 무관하게 리다이렉트를 따르지 않는다. 그 클라이언트가 Guzzle 기본값이면 다른 오리진으로 간 307 · 308 이 `client_secret` · 인가 코드와 `code_verifier` · `refresh_token` · introspection 대상 토큰을 다시 보냈고, SDK 는 거기서 온 답을 썼다. 이제 3xx 는 `KeycloakAuthError` 다 — Keycloak 앞의 307 · 308 리다이렉트에 기대던 배포는 최종 주소를 `serverUrl` 에 적는다. `KeycloakClient::create()` 는 원래 따르지 않는다.
- **(PHP)** PHP: `introspect()` 가 200 이 아닌 답의 본문을 결과로 받지 않는다. 전에는 `{"active":true}` 를 실은 3xx 가 유효한 토큰으로 읽혔다 — `KeycloakClient::create()` 도 그랬다(`http_errors` 를 끈 클라이언트를 넘기면 400 · 401 · 500 도). 이제 `KeycloakAuthError`(`introspection failed`)다.

