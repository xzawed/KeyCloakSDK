<!-- doc-budget: max-bytes=20262 -->
<!-- 14110 → 20262 (2026-11-30, +6152B). 규약 (2) — 사람이 이 문서의 역할을 바꿨다: 「현재 ReadMe의 퀄리티를 최상으로 올리고 싶습니다.
     이미지와 표, 다이어그램을 적극활용해주시고 가독성과 가시성이 좋게 작성을 해주세요. 사용자에게 유용한 정보를 제공해주세요.」 ·
     「이번 PR에 한해 상한 인상 (권장)」. README.md 와 같은 재편의 한글 미러다(미러 가드가 구조를 대조한다). -->
<!-- 13862 → 14110 (2026-11-17, +248B). 규약 (1) — 교환: README.md 와 같은 Status 문장. 「nonce 생략은 아홉 공통」과
     서명·iss·aud·exp 목록이 거짓이다. -->
<!-- 13568 → 13862 (2026-11-14, +294B). 규약 (1) — 교환: README.md 와 같은 두 자리(nonce 생략 · 은닉 예외 넷) —
     test-readme-contract.sh 가 대조한다. -->
<!-- 13527 → 13568 (2026-10-29, +41B). 규약 (1) — 교환: README.md 와 같은 자리(「미해결 kid에만」이 300 초 수명 뒤로
     무조건 문장으로는 거짓 — 가드 1h). -->

<!-- 13513 → 13527 (2026-09-26). 규약 (1) — README.md 와 같은 교환이다. 함대가 세 갈래로
     갈려 두 갈래 요약 문장이 거짓이 되고, 새 문장의 버전 집합은 `test-publication-claims.sh`
     축 2 가 SSOT 와 대조한다. 언어 넷을 「나머지」로 접어 증가분을 줄였다(한글은 3B/자). -->
<!-- 13505 → 13513 (2026-09-23). 규약 (1) — 태그 `kotlin-v1.0.1` 이 생겨 kotlin 앵커의
     `published=21` 도 반대 방향으로 실패했다. java 와 같은 정정을 kotlin 자리에 한다.
     이제 **JVM 둘 다 17** 이므로 「어느 쪽이 아직 안 내려갔는가」 단서는 필요 없어졌고,
     대신 **다음 격차에서 무엇을 읽어야 하는가**(매니페스트가 아니라 태그)를 남긴다 —
     그 지침이 없으면 다음 세션이 같은 실수를 반복한다. -->
<!-- 13497 → 13505 (2026-09-23). 규약 (1) — 태그 `v1.0.1` 이 생기면서 `kind=runtime` 오라클이
     **반대 방향으로** 실패했다(「격차가 없는데 published=21 가 남아 있다」). 그 속성과 격차 서술을
     지우고, 소비자에게 21 을 말하던 java 자리를 17 로 내린다.
     ⚠️ **kotlin 은 그대로 21 이다** — `kotlin-v1.0.1` 이 아직 없다. 늘어난 것은 **어느 쪽이 아직
     안 내려갔는지**와 그것을 다시 재는 명령(`git show kotlin-v1.0.0:…`)이다. 그 한 줄이 없으면
     다음 세션이 kotlin 행을 읽고 17 로 「고쳐」 게시본에 대해 거짓을 말하게 된다. -->
<!-- 13479 → 13497 (2026-09-23). 규약 (1) — **함대 정렬 분기가 뒤집혔다.** JVM 짝이
     `1.0.1` 로 가면서 「아홉이 모두 1.0.0」이 거짓이 되고, `test-publication-claims.sh` 가
     요구하는 문장 자체가 **다른 갈래**로 바뀐다(정렬 갈래 ↔ 갈림 갈래는 상호배타라 문서가
     하나만 들 수 있다). 늘어난 것은 「어느 쪽이 어느 번호인가」 한 구절뿐이다 —
     DEPLOY.md §4 step 1 이 예고한 「미리 쓸 수 없는 문장 뒤집기」가 이것이다. -->
<!-- 13329 → 13479 (2026-09-22, +150B). 규약 (1) — [README.md](README.md) 와 같은 정정의
     한글 쪽. 영↔한은 「동일 구조」라 한쪽만 고치면 미러 가드가 문다. -->
<div align="center">

<h1 align="center"><img src="docs/assets/readme/hero.svg" alt="Keycloak SDK — Java · Python · Node · Go · C# / .NET · PHP · Rust · Ruby · Kotlin에서 같은 방식으로 토큰 발급 · 검증 · Admin API 호출" width="100%"></h1>

**9개 언어에서 같은 방식으로 쓰는 [Keycloak](https://www.keycloak.org/) SDK입니다.**<br>
토큰을 발급하고, 안전하게 검증하고, 관리 REST API(Admin API)를 호출합니다. 어느 언어든 개념·구조·사용 흐름이 같습니다.

![License](https://img.shields.io/badge/license-Apache--2.0-blue)
![Languages](https://img.shields.io/badge/languages-9-brightgreen)
![Published](https://img.shields.io/badge/published-9%2F9%20registries-brightgreen)
![Status](https://img.shields.io/badge/status-1.3-brightgreen)
![Keycloak](https://img.shields.io/badge/Keycloak-26.6-informational)
![Guards](https://github.com/xzawed/KeyCloakSDK/actions/workflows/repo-hygiene.yml/badge.svg?branch=main)

**[설치](#설치)** · **[빠른 시작](#빠른-시작)** · **[업데이트](#업데이트)** · **[동작 방식](#동작-방식)** · **[구조](#구조)** · **[문서](#문서)** · [English](README.md) · 한국어

</div>

> [!NOTE]
> **아홉 언어 모두 정식 버전을 출시했고, 버전 번호는 언어마다 다릅니다** — PHP `1.8.0`, Ruby `1.7.0`, Java · Go `1.5.0`, Rust `1.4.0`, Python · .NET · Node · Kotlin `1.3.0`. 모든 언어의 버전을 한꺼번에 올리지 않습니다. 사용자에게 보이는 변경이 있는 언어만 새 버전을 내고, 모든 배포는 사람이 승인합니다. 버전을 올리는 방법은 [업데이트](#업데이트)에 있습니다.

## 한눈에 보기

<table>
<tr>
<td width="50%" valign="top">

**🧭 어느 언어에서나 같은 사용법**<br>
아홉 언어 모두 같은 `auth` / `admin` 파사드, 토큰·검증 타입, 오류 계층을 갖추고 있습니다. Go 서비스와 PHP 서비스를 같은 기준으로 리뷰할 수 있습니다.

</td>
<td width="50%" valign="top">

**🛡️ 기본값부터 안전하게**<br>
토큰 검증은 라이브러리 기본값이 아니라 SDK가 직접 구현한 강화된 검사로 처리합니다. 시크릿은 마스킹되고 TLS 검증은 켜져 있습니다. 자세한 내용은 [SECURITY.md](SECURITY.md)를 보세요.

</td>
</tr>
<tr>
<td width="50%" valign="top">

**🧰 기존 기능은 그대로**<br>
각 언어에서 가장 좋은 클라이언트를 **대체하지 않고 감쌉니다**. 파사드에 없는 기능은 `raw`로 원래 클라이언트를 꺼내 쓰면 됩니다.

</td>
<td width="50%" valign="top">

**🧪 실제 서버로 테스트**<br>
모든 언어가 실제 Keycloak 26.6 서버로 통합 테스트를 돌리고, 릴리스할 때마다 게시 전에 다시 돌립니다.

</td>
</tr>
</table>

**무엇인가요?** 클라이언트 라이브러리입니다. Keycloak 서버는 별도 제품이며, [2단계](#2-keycloak-서버-실행하기)에서 임시 서버를 실행합니다. **누구를 위한 것인가요?** 여러 언어로 만든 서비스의 인증을 Keycloak으로 처리하는 팀입니다. *"9개 언어"는 **프로그래밍 언어**를 말하며, 다국어 번역과는 관계없습니다.*

## 지원 언어

| 언어 | 런타임 · 방식 | 패키지 *(모두 공개 레지스트리에 게시됨)* | 문서 |
|---|---|---|---|
| **Java** | JDK 17+ (`1.0.1`부터) · 블로킹 | `io.github.xzawed:keycloak-sdk` (Maven Central) | [README](java/README.md) · [예제](java/keycloak-sdk-examples/src/main/java/io/github/xzawed/keycloak/examples/QuickStart.java) |
| **Python** | 3.10+ · 동기 + 비동기(`aio`) | `keycloak-sdk` (PyPI) | [README](python/README.md) · [예제](python/examples/quickstart.py) · [비동기](python/examples/async_quickstart.py) |
| **Node** | 22+ · ESM · 비동기 전용 | `@xzawed/keycloak-sdk` (npm) | [README](node/README.md) · [예제](node/examples/quickstart.ts) |
| **Go** | 1.26+ · 동기 + `context.Context` | `github.com/xzawed/KeyCloakSDK/go` | [README](go/README.md) · [예제](go/example_test.go) |
| **C# / .NET** | 8+ · 비동기 우선 | `Xzawed.Keycloak.Sdk` (NuGet) | [README](dotnet/README.md) · [예제](docs/guides/getting-started.md#c--net) |
| **PHP** | 8.3+ · `final readonly class` | `xzawed/keycloak-sdk` (Packagist) | [README](php/README.md) · [예제](php/examples/quickstart.php) |
| **Rust** | 1.88+ (edition 2024) · 비동기(tokio) | `keycloak-sdk` (crates.io) | [README](rust/README.md) · [예제](rust/examples/quickstart.rs) |
| **Ruby** | 3.2+ · 동기 전용 | `keycloak-sdk` (RubyGems) | [README](ruby/README.md) · [예제](ruby/examples/quickstart.rb) |
| **Kotlin** | 2.2+ / JDK 17+ (`1.0.1`부터) · 코루틴 | `io.github.xzawed:keycloak-sdk-kotlin` (Maven Central) | [README](kotlin/README.md) · [예제](kotlin/examples/quickstart.kt) |

---

## 설치

필요한 것은 세 가지입니다: 패키지, 접속할 Keycloak 서버, 그 서버에 만들 SDK용 클라이언트.

### 1. 패키지 설치

```bash
pip install keycloak-sdk                              # Python
npm install @xzawed/keycloak-sdk                      # Node
go get github.com/xzawed/KeyCloakSDK/go@v1.5.0        # Go
dotnet add package Xzawed.Keycloak.Sdk                # C# / .NET
composer require xzawed/keycloak-sdk                  # PHP
cargo add keycloak-sdk                                # Rust
gem install keycloak-sdk                              # Ruby
```

Java와 Kotlin은 빌드 파일에 좌표를 추가합니다.

```
io.github.xzawed:keycloak-sdk:1.5.0                   # Java   (Maven Central)
io.github.xzawed:keycloak-sdk-kotlin:1.3.0            # Kotlin (Maven Central)
```

빌드 도구별 전체 예시(Maven XML · Gradle Kotlin DSL · `Gemfile` · `Cargo.toml`)는 [시작 가이드](docs/guides/getting-started.md)에 있습니다.

<details>
<summary><b>SDK 자체를 개발하나요?</b> 배포판 대신 클론한 저장소에서 설치합니다.</summary>

Python 예시입니다. 다른 언어는 [시작 가이드](docs/guides/getting-started.md)를 보세요.

```bash
git clone https://github.com/xzawed/KeyCloakSDK.git
pip install -e KeyCloakSDK/python
```

</details>

### 2. Keycloak 서버 실행하기

```bash
# http://localhost:8080 에 뜨는 임시 Keycloak — 관리 콘솔 로그인 admin / admin
docker run -p 8080:8080 \
  -e KC_BOOTSTRAP_ADMIN_USERNAME=admin -e KC_BOOTSTRAP_ADMIN_PASSWORD=admin \
  quay.io/keycloak/keycloak:26.6 start-dev
```

임시 컨테이너가 아니라 운영 서버가 필요하면 [Keycloak 서버 배포](docs/guides/deploying-keycloak-server.md)를 보세요.

### 3. 클라이언트 설정

관리 콘솔에서 SDK가 인증에 쓸 클라이언트를 다음처럼 만듭니다.

| 설정 | 이유 |
|---|---|
| **서비스 계정을 켠 confidential 클라이언트**(*Service accounts roles* 켬) | 예제의 `client_id` / `client_secret`이 이 클라이언트의 값입니다 |
| 클라이언트의 **Service account roles** 탭에서 `realm-management`의 `manage-users`·`view-users` 역할 부여 | 서비스 계정을 켜면 토큰은 나오지만 권한은 없습니다. 이 역할이 없으면 Admin 호출이 모두 `403`입니다 |
| 클라이언트에 **Audience** 프로토콜 매퍼 추가 — *또는* SDK에 기대 audience 설정 | `validate()`는 토큰의 `aud`에 기대 audience(기본값은 client id)가 있는지 확인합니다. 그런데 기본 realm은 client-credentials 토큰의 `aud`에 client id를 넣지 않습니다 |

---

## 빠른 시작

어느 언어든 **토큰 발급 → 검증 → Admin API 호출** 세 단계로 씁니다. Python 예시:

```python
from keycloak_sdk import KeycloakClient, KeycloakConfig

config = KeycloakConfig(
    server_url="https://keycloak.example.com",
    realm="my-realm",
    client_id="my-client",
    client_secret="…",              # 환경 변수나 시크릿 매니저에서 읽습니다
)

with KeycloakClient.create(config) as kc:
    token  = kc.auth.client_credentials_token()      # 1. 토큰 발급
    claims = kc.auth.validate(token.access_token)     # 2. 강화된 검증
    users  = kc.admin.users.search(first=0, max=10)   # 3. Admin API 호출
```

> [!TIP]
> 방금 받은 토큰이 2단계에서 거부된다면 audience 검사가 제 역할을 한 것입니다. *다른* audience로 발급된 토큰은 기대 audience를 설정하기 전까지 거부됩니다. SDK 설정이나 [3단계](#3-클라이언트-설정)의 audience 매퍼로 지정하세요.

나머지 여덟 언어의 같은 흐름과 비동기 사용법은 [**시작 가이드**](docs/guides/getting-started.md)에, 언어별 실행 예제는 [지원 언어](#지원-언어) 표에 있습니다.

**사용자 로그인이 필요하다면?** PKCE를 쓰는 인가 코드(authorization code) 흐름도 모든 언어가 갖춘 [8가지 인증 기능](#인증--아홉-언어-모두-같은-8가지-기능) 중 하나입니다. 시작 가이드에 [Node](docs/guides/getting-started.md#nodejs--typescript) · [PHP](docs/guides/getting-started.md#php) · [Ruby](docs/guides/getting-started.md#ruby) 예제가 있고, 다른 언어는 각 패키지 README를 보세요.

---

## 업데이트

<img src="docs/assets/readme/updating.svg" alt="업데이트: MAJOR는 공개 API를 깨는 변경이며 CI가 직전 릴리스와 비교합니다. MINOR·PATCH는 API 호환을 유지합니다. CHANGELOG를 읽고, 최신 버전으로 올리고, 테스트를 돌립니다. 수정은 언어별 최신 버전에만 들어갑니다." width="100%">

| 언어 | 최신 버전으로 올리기 |
|---|---|
| **Java** · **Kotlin** | `pom.xml` / `build.gradle.kts`의 버전을 Maven Central 최신 버전으로 바꿉니다 |
| **Python** | `pip install --upgrade keycloak-sdk` |
| **Node** | `npm install @xzawed/keycloak-sdk@latest` |
| **Go** | `go get github.com/xzawed/KeyCloakSDK/go@latest` |
| **C# / .NET** | `dotnet add package Xzawed.Keycloak.Sdk` — 다시 실행하면 최신 버전으로 바뀝니다 |
| **PHP** | `composer update xzawed/keycloak-sdk` |
| **Rust** | `cargo update -p keycloak-sdk` |
| **Ruby** | `bundle update keycloak-sdk` |

- **먼저 [CHANGELOG](CHANGELOG.md)를 읽으세요.** 릴리스마다 어느 언어의 것인지, 무엇이 바뀌었는지 적혀 있습니다.
- **공개 API를 깨는 변경은 major 버전에서만 합니다.** 언어별 CI가 공개 API를 **직전 게시본**과 비교해 이를 잡아냅니다. 이 비교는 API의 *시그니처*만 보고 Ruby·Node에서는 범위가 더 좁습니다([SECURITY.md](SECURITY.md)). minor 릴리스에서도 동작은 바뀔 수 있으니 쓰고 있는 버전 이후의 **Changed** 항목을 읽어 보세요.
- Composer · Cargo · Bundler는 매니페스트의 버전 제약을 따르므로 현재 major 안에서만 올라갑니다. 새 major로 옮기려면 제약을 직접 고쳐야 합니다.
- **지원하는 것은 언어별 최신 버전뿐이며** 수정도 최신 버전에만 들어갑니다. [SECURITY.md](SECURITY.md)를 보세요.

---

## 동작 방식

### 호출 한 번의 흐름

<img src="docs/assets/readme/request-flow.svg" alt="내 서비스 · SDK · Keycloak 사이의 순서: auth.client_credentials_token()은 TokenSet을 돌려줍니다. auth.validate(token.access_token)는 필요할 때만 서명 키를 받아 토큰을 로컬에서 검사하고 ValidatedToken 또는 오류를 돌려줍니다. admin.users.search(first=0, max=10)는 서비스 계정 토큰으로 Admin REST API를 호출해 사용자 목록을 돌려줍니다." width="100%">

`validate`는 로컬에서 실행됩니다. Keycloak에는 서명 키를 받을 때만 가고, 받은 키 집합은 캐시해 두고 다시 씁니다.

### 변경 사항이 사용자에게 전달되기까지

<img src="docs/assets/readme/release-flow.svg" alt="빌드: 풀 리퀘스트, 단위 테스트·린트·커버리지 기준을 확인하는 CI, 실제 Keycloak 통합 테스트, 리뷰와 병합. 릴리스: 사람이 승인하면 태그가 만들어지고, 태그에서 버전을 읽은 뒤 실제 Keycloak E2E 테스트와 설치 스모크 테스트를 통과해야 패키지가 레지스트리에 게시됩니다. 사용자는 거기서 업데이트합니다." width="100%">

언어마다 CI와 릴리스 워크플로가 따로 있습니다. 릴리스는 사람이 승인해야 시작되고, 모든 검증을 통과해야 게시됩니다([DEPLOY.md](DEPLOY.md)).

---

## 구조

<img src="docs/assets/readme/architecture.svg" alt="계층: 내 서비스, KeycloakClient, auth · admin 파사드, SDK의 OIDC 엔드포인트 · JWT 검증기 · JWKS 캐시 · admin 토큰 공급원, 감싼 라이브러리, Keycloak 서버." width="100%">

| 구성 요소 | 역할 |
|---|---|
| `KeycloakClient` | 진입점입니다. `auth`는 바로, `admin`은 처음 쓸 때 만들고(Rust만 둘 다 바로), 닫을 때는 실제로 만든 것만 정리합니다 |
| `auth` | 언어별 OIDC/OAuth2 라이브러리를 감싸 토큰 흐름을 처리합니다. `validate`는 라이브러리 기본값 대신 SDK가 직접 구현한 강화 JWT 검사와 DoS에 안전한 JWKS 캐시를 씁니다 |
| `admin` | 감싼 admin 클라이언트 위에 리소스 5종을 제공합니다(Ruby는 Faraday로 Admin REST API를 직접 호출). `auth`에 의존하지 않습니다 |
| `admin`의 토큰 공급 | Node · Rust · Ruby · .NET · Go: `TokenProvider`(캐시 · single-flight)로만 토큰을 받습니다. Java · Kotlin · PHP · Python: admin 파사드가 토큰을 직접 관리해서 토큰 공급원을 주입할 수 없습니다 |
| `raw` | 파사드에 없는 기능을 위해 감싼 클라이언트를 그대로 돌려줍니다. 이 경로의 오류는 하위 라이브러리의 오류입니다 |
| 오류 | 하위 라이브러리 오류는 경계에서 SDK 타입으로 바뀝니다. Go·Rust는 error 값을 반환하고, 나머지 일곱 언어는 `Keycloak*` 계열 예외를 던집니다 |

하위 라이브러리 타입은 파사드 뒤에 감추며, 예외는 네 가지입니다: admin representation 타입, `raw()`와 그 오류([Admin capability matrix](docs/reference/admin-capability.md#admin-capability-matrix)), Rust 저수준 생성자가 받는 `reqwest` 클라이언트나 빌더, `JwksStore::get_key()`가 반환하는 `Jwk`(이 둘은 `keycloak_sdk`에서 다시 내보냅니다).

### 저장소 구성

```text
KeyCloakSDK/
├── java/ python/ node/ go/ dotnet/      언어마다 디렉터리 하나 —
├── php/ rust/ ruby/ kotlin/             빌드 · CI · 릴리스가 각각 따로
├── harness/                             언어 간 교차 테스트 하네스
├── docs/                                가이드 · 레퍼런스 · 로드맵 · 거버넌스
└── scripts/                             저장소 검사 스크립트와 도구
```

---

## 지원 기능

### 인증 — 아홉 언어 모두 같은 8가지 기능

| | 모든 언어 공통 | 언어별 차이 |
|---|---|---|
| **기능** | client-credentials 토큰 · 인가 요청(PKCE S256) · 코드 교환 · refresh · introspect · logout · validate · id_token 검증 | Rust는 호출별 redirect를 별도의 `*_with_redirect` 메서드로 받고, Python은 인가 요청 메서드 이름이 `authorization_url`입니다 |
| **값 타입** | `TokenSet` / `ValidatedToken` / `IntrospectionResult` | 필드는 언어마다 조금 다릅니다(`expires_in`은 Java·Python·Kotlin에 없음) |
| **`expiresAt`이 없을 때** | 모든 언어가 "만료됨"으로 처리합니다. 서버가 `expires_in`을 보내지 않아 만료 시각을 모르면 재발급이 안전하기 때문입니다 | — |

<details>
<summary><b>사용자 로그인: nonce와 <code>id_token</code> 처리</b></summary>

- 모든 언어가 인가 요청에서 nonce를 발급하고, 그 nonce를 `exchange*`에 넘기면 `id_token`을 검증합니다.<br>nonce 인자는 선택 사항입니다. 생략하면 여덟 언어는 id_token 검증을 건너뛰고, Node는 id_token에 nonce가 있으면 교환에 실패합니다 — openid-client가 예상하지 못한 nonce를 거부하기 때문입니다.
- nonce를 넘기면 `exchange*`는 `id_token`의 서명, `iss`(정확히 일치), `aud`(client id), `exp`, `typ`(`ID`), `azp`를 검사하고 nonce도 비교합니다.
- nonce 비교 없이 같은 검사만 하려면 `validate`가 아니라 `validateIdToken`(Go `ValidateIDToken`, .NET `ValidateIdTokenAsync`, Python·Rust·Ruby `validate_id_token`)을 호출하세요. `validate`는 `typ`이 `Bearer`·`DPoP`인 액세스 토큰만 받습니다.

</details>

### Admin — 리소스 5종 × 작업 5종, 모든 언어 25/25

| | 생성 | 조회 | 목록 | 수정 | 삭제 |
|---|:-:|:-:|:-:|:-:|:-:|
| **users** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **clients** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **realms** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **roles** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **groups** | ✅ | ✅ | ✅ | ✅ | ✅ |

언어 간 차이는 지원 범위가 아니라 호출 형태뿐입니다. Rust만 파사드가 한 단계이고(`admin.update_role(name, rep)`) 나머지는 리소스별로 나뉩니다(`admin.roles().update(…)`). Rust·Go·Java·Kotlin은 목록 페이지네이션 값을 기본값 없이 직접 넘깁니다. 언어별 상세 표는 [Admin capability matrix](docs/reference/admin-capability.md#admin-capability-matrix)에 있습니다.

---

## 현재 상태

| | 현황 |
|---|---|
| **범위** | 아홉 SDK 모두 기능을 완성해 `main`에 병합했습니다 |
| **실제 서버 테스트** | 모두 **실제 Keycloak 26.6 서버**로 검증합니다(Testcontainers, PHP·Ruby는 docker CLI 직접 호출) |
| **커버리지 기준** | 로직 모듈은 라인 90% 이상이 필수이고, 여섯 언어는 브랜치 85% 이상도 요구합니다(Go·PHP·Rust는 라인만 측정) |

아홉 언어 모두 정식 버전을 공개 레지스트리에 게시했습니다. 모두 사람의 승인을 거쳐 배포했고, 그 전에 릴리스 후보(RC)를 한 번씩 냈습니다(RC도 레지스트리에 남아 있습니다). 언어별 게시 버전과 감싼 라이브러리는 [호환성 표](docs/reference/compatibility.md#compatibility)에, 릴리스 절차는 [DEPLOY.md](DEPLOY.md)에 있습니다.

---

## 문서

| 문서 | 내용 |
|---|---|
| 🚀 **[시작 가이드](docs/guides/getting-started.md)** | 언어별 설치, 실행 가능한 예제, 비동기 사용법 |
| 📐 **[Admin capability](docs/reference/admin-capability.md)** | 언어별 admin 파사드의 지원 범위와, 편의 메서드가 없을 때 대신 쓸 방법 |
| 🧩 **[호환성](docs/reference/compatibility.md)** | 게시된 버전별 Keycloak 서버 범위와 감싼 라이브러리 |
| 🖥️ **[Keycloak 서버 배포](docs/guides/deploying-keycloak-server.md)** | SDK가 접속할 서버 구축(단일 VM + Docker Compose) |
| 🔍 **[릴리스 검증](docs/guides/verifying-releases.md)** | 설치한 패키지를 확인하는 레지스트리별 명령과, 그 명령이 보장하지 않는 것 |
| 🔒 **[보안 정책](SECURITY.md)** | 취약점 신고, 지원 버전, 이 프로젝트에서 `1.0`의 의미 |
| 🗺️ **[언어 지원 로드맵](docs/roadmap/language-support.md)** | 지금 지원하는 언어와 앞으로 추가될 수 있는 언어 |
| 📦 **[배포](DEPLOY.md)** | 아홉 언어의 릴리스 절차(사람 승인 필수) |

## 기여하기

| 하고 싶은 일 | 시작점 |
|---|---|
| 코드 기여 | [CONTRIBUTING.md](CONTRIBUTING.md) |
| 개발 환경 설정 | [개발 환경 가이드](docs/guides/development-setup.md) — `node scripts/doctor.mjs`가 내 PC에 없는 도구를 알려 줍니다 |
| 새 언어 추가 | [새 언어 추가 플레이북](docs/guides/add-a-language-playbook.md) |
| 언어 간 교차 테스트 실행 | [언어 간 테스트 하네스](harness/README.md) |
| 메인테이너 문서 보기 | 내부 아키텍처는 [CLAUDE.md](CLAUDE.md)에, 설계 명세 · 계획서 · 검증 기록 전체는 [문서 지도](docs/README.md)에 있습니다 |

---

**라이선스:** [Apache-2.0](LICENSE)
