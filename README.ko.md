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

<h1 align="center"><img src="docs/assets/readme/hero.svg" alt="Keycloak SDK — 토큰 발급, 검증, Admin API 호출을 Java · Python · Node · Go · C# / .NET · PHP · Rust · Ruby · Kotlin에서 같은 모양으로" width="100%"></h1>

**[Keycloak](https://www.keycloak.org/)용 SDK를 9개 언어에서 같은 모양으로.**<br>
토큰을 발급하고, 안전하게 검증하고, 관리 REST API(Admin)를 호출합니다 — 위의 모든 언어에서 개념·계층·흐름이 같습니다.

![License](https://img.shields.io/badge/license-Apache--2.0-blue)
![Languages](https://img.shields.io/badge/languages-9-brightgreen)
![Published](https://img.shields.io/badge/published-9%2F9%20registries-brightgreen)
![Status](https://img.shields.io/badge/status-1.1-brightgreen)
![Keycloak](https://img.shields.io/badge/Keycloak-26.6-informational)
![Guards](https://github.com/xzawed/KeyCloakSDK/actions/workflows/repo-hygiene.yml/badge.svg?branch=main)

**[설치](#설치)** · **[빠른 시작](#빠른-시작)** · **[업데이트](#업데이트)** · **[동작 방식](#동작-방식)** · **[구조](#구조)** · **[문서](#문서)** · [English](README.md) · 한국어

</div>

> [!NOTE]
> **아홉 언어 전부 정식 릴리스를 냈고, 번호는 갈렸습니다** — PHP `1.6.0`, Ruby `1.5.0`, Java · Go `1.3.0`, Rust `1.2.0`, Python · .NET · Node · Kotlin `1.1.0`입니다. **함대로 움직이지 않습니다**: 소비자에게 보이는 변경이 있는 언어만 번호가 올라가고, 모든 배포는 사람 승인 게이트를 거칩니다. 올리는 방법은 [업데이트](#업데이트)에 있습니다.

## 한눈에 보기

<table>
<tr>
<td width="50%" valign="top">

**🧭 어느 언어에서나 같은 모양**<br>
동일한 `auth` / `admin` 파사드, 토큰·검증 타입, 오류 계층이 아홉 언어 모두에 있습니다 — Go 서비스와 PHP 서비스를 같은 눈으로 리뷰할 수 있습니다.

</td>
<td width="50%" valign="top">

**🛡️ 기본값부터 안전하게**<br>
토큰 검증은 라이브러리마다의 기본값이 아니라 SDK가 직접 구현한 강화 검사로 돌고, 시크릿은 마스킹되며 TLS 검증은 켜져 있습니다. 자세한 내용: [SECURITY.md](SECURITY.md).

</td>
</tr>
<tr>
<td width="50%" valign="top">

**🧰 빠지는 기능 없음**<br>
각 생태계에서 **가장 좋은 클라이언트를 대체하지 않고 감쌉니다**. 파사드가 못 덮는 것이 있으면 `raw` 탈출구가 그 클라이언트를 그대로 돌려줍니다.

</td>
<td width="50%" valign="top">

**🧪 실제 서버로 시험**<br>
모든 언어가 통합 테스트를 실제 Keycloak 26.6 서버로 돌리고, 모든 릴리스는 게시 전에 그 시험을 다시 돌립니다.

</td>
</tr>
</table>

**무엇인가:** 클라이언트 라이브러리입니다 — Keycloak 서버는 별개 제품이며, [2단계](#2-keycloak-서버-띄우기)에서 임시 서버를 띄웁니다. **누구를 위한 것인가:** 여러 언어로 작성한 서비스들의 인증을 Keycloak으로 처리하는 팀. *여기서 "9개 언어"는 **프로그래밍 언어**를 뜻하며, 자연어 현지화와는 무관합니다.*

## 지원 언어

| 언어 | 런타임 · 실행 방식 | 패키지 *(아홉 전부 공개 레지스트리에 게시됨)* | 문서 |
|---|---|---|---|
| **Java** | JDK 17+ (`1.0.1`부터) · 블로킹 | `io.github.xzawed:keycloak-sdk` (Maven Central) | [README](java/README.md) · [예제](java/keycloak-sdk-examples/src/main/java/io/github/xzawed/keycloak/examples/QuickStart.java) |
| **Python** | 3.10+ · sync + async(`aio`) | `keycloak-sdk` (PyPI) | [README](python/README.md) · [예제](python/examples/quickstart.py) · [async](python/examples/async_quickstart.py) |
| **Node** | 22+ · ESM · async-only | `@xzawed/keycloak-sdk` (npm) | [README](node/README.md) · [예제](node/examples/quickstart.ts) |
| **Go** | 1.26+ · sync + `context.Context` | `github.com/xzawed/KeyCloakSDK/go` | [README](go/README.md) · [예제](go/example_test.go) |
| **C# / .NET** | 8+ · async-first | `Xzawed.Keycloak.Sdk` (NuGet) | [README](dotnet/README.md) · [예제](docs/guides/getting-started.md#c--net) |
| **PHP** | 8.3+ · `final readonly class` | `xzawed/keycloak-sdk` (Packagist) | [README](php/README.md) · [예제](php/examples/quickstart.php) |
| **Rust** | 1.88+ (edition 2024) · async(tokio) | `keycloak-sdk` (crates.io) | [README](rust/README.md) · [예제](rust/examples/quickstart.rs) |
| **Ruby** | 3.2+ · sync-only | `keycloak-sdk` (RubyGems) | [README](ruby/README.md) · [예제](ruby/examples/quickstart.rb) |
| **Kotlin** | 2.2+ / JDK 17+ (`1.0.1`부터) · 코루틴 | `io.github.xzawed:keycloak-sdk-kotlin` (Maven Central) | [README](kotlin/README.md) · [예제](kotlin/examples/quickstart.kt) |

---

## 설치

세 가지가 필요합니다: 패키지, 연결할 Keycloak 서버, 그리고 그 서버 안에서 SDK가 인증에 쓸 클라이언트.

### 1. 패키지 추가

```bash
pip install keycloak-sdk                              # Python
npm install @xzawed/keycloak-sdk                      # Node
go get github.com/xzawed/KeyCloakSDK/go@v1.3.0        # Go
dotnet add package Xzawed.Keycloak.Sdk                # C# / .NET
composer require xzawed/keycloak-sdk                  # PHP
cargo add keycloak-sdk                                # Rust
gem install keycloak-sdk                              # Ruby
```

JVM은 빌드 파일에 좌표를 추가합니다:

```
io.github.xzawed:keycloak-sdk:1.3.0                   # Java   (Maven Central)
io.github.xzawed:keycloak-sdk-kotlin:1.1.0            # Kotlin (Maven Central)
```

빌드 도구별 전체 스니펫(Maven XML · Gradle Kotlin DSL · `Gemfile` · `Cargo.toml`)은 [시작 가이드](docs/guides/getting-started.md)에 있습니다.

<details>
<summary><b>SDK 자체를 개발하나요?</b> 릴리스본 대신 클론에서 설치합니다.</summary>

Python 예시이며, 모든 언어의 동등 절차는 [시작 가이드](docs/guides/getting-started.md)에 있습니다:

```bash
git clone https://github.com/xzawed/KeyCloakSDK.git
pip install -e KeyCloakSDK/python
```

</details>

### 2. Keycloak 서버 띄우기

```bash
# http://localhost:8080 에 뜨는 임시 Keycloak — 관리 콘솔 로그인 admin / admin
docker run -p 8080:8080 \
  -e KC_BOOTSTRAP_ADMIN_USERNAME=admin -e KC_BOOTSTRAP_ADMIN_PASSWORD=admin \
  quay.io/keycloak/keycloak:26.6 start-dev
```

버리는 컨테이너가 아니라 운영 서버가 필요하면 [Keycloak 서버 배포](docs/guides/deploying-keycloak-server.md)를 보세요.

### 3. 클라이언트 설정

관리 콘솔에서 SDK가 인증에 쓸 클라이언트를 이렇게 만듭니다:

| 설정 | 이유 |
|---|---|
| **서비스 계정을 활성화한 confidential 클라이언트**(*Service accounts roles* 켬) | 예제가 받는 `client_id` / `client_secret`이 바로 그 한 쌍입니다 |
| 클라이언트의 **Service account roles** 탭에서 `realm-management` 롤 `manage-users`·`view-users` 부여 | 토글은 토큰을 줄 뿐 권한을 주지 않습니다 — 이 롤이 없으면 Admin 호출이 전부 `403`입니다 |
| 클라이언트에 **Audience** 프로토콜 매퍼 추가 — *또는* SDK에 기대 audience 설정 | `validate()`는 토큰의 `aud`가 기대 audience(기본값은 client id)를 포함하는지 확인하는데, 기본 realm은 client-credentials 토큰의 `aud`에 client id를 넣지 않습니다 |

---

## 빠른 시작

모든 언어가 동일한 3단계를 따릅니다 — **토큰 발급 → 검증 → Admin API 호출**. Python 예:

```python
from keycloak_sdk import KeycloakClient, KeycloakConfig

config = KeycloakConfig(
    server_url="https://keycloak.example.com",
    realm="my-realm",
    client_id="my-client",
    client_secret="…",              # 환경변수/시크릿 매니저에서 로드
)

with KeycloakClient.create(config) as kc:
    token  = kc.auth.client_credentials_token()      # 1. 토큰 발급
    claims = kc.auth.validate(token.access_token)     # 2. 강화된 검증
    users  = kc.admin.users.search(first=0, max=10)   # 3. Admin API 호출
```

> [!TIP]
> 방금 받은 토큰을 2단계가 거부한다면 audience 검사가 제 할 일을 한 것입니다: *다른* audience로 발급된 토큰은 그 기대 audience를 설정하기 전까지 거부됩니다 — SDK 설정으로, 또는 [3단계](#3-클라이언트-설정)의 audience 매퍼로.

나머지 여덟 언어의 동일 흐름과 async 사용법은 [**시작 가이드**](docs/guides/getting-started.md)에 있고, 언어별 실행 가능한 예제는 [지원 언어](#지원-언어) 표에 링크돼 있습니다.

**사용자 로그인이 필요하다면?** PKCE를 쓰는 인가 코드(authorization code) 흐름은 모든 언어가 갖춘 [여덟 가지 인증 오퍼레이션](#인증--여덟-오퍼레이션은-아홉-언어-모두에-있다) 중 하나이며, 시작 가이드에서 [Node](docs/guides/getting-started.md#nodejs--typescript) · [PHP](docs/guides/getting-started.md#php) · [Ruby](docs/guides/getting-started.md#ruby) 예제를 볼 수 있습니다. 다른 언어는 해당 언어의 패키지 README를 보세요.

---

## 업데이트

<img src="docs/assets/readme/updating.svg" alt="업데이트: MAJOR는 공개 API를 깨는 변경이며 CI가 직전 릴리스와 대조합니다. MINOR·PATCH는 API 호환을 지킵니다. CHANGELOG를 읽고, 최신 릴리스로 올리고, 테스트를 돌립니다. 수정은 언어별 최신 릴리스에만 들어갑니다." width="100%">

| 언어 | 최신 릴리스로 올리기 |
|---|---|
| **Java** · **Kotlin** | `pom.xml` / `build.gradle.kts`의 버전을 Maven Central의 최신으로 올립니다 |
| **Python** | `pip install --upgrade keycloak-sdk` |
| **Node** | `npm install @xzawed/keycloak-sdk@latest` |
| **Go** | `go get github.com/xzawed/KeyCloakSDK/go@latest` |
| **C# / .NET** | `dotnet add package Xzawed.Keycloak.Sdk` — 다시 실행하면 참조가 최신으로 바뀝니다 |
| **PHP** | `composer update xzawed/keycloak-sdk` |
| **Rust** | `cargo update -p keycloak-sdk` |
| **Ruby** | `bundle update keycloak-sdk` |

- **먼저 [CHANGELOG](CHANGELOG.md)를 읽으세요** — 릴리스마다 어느 언어의 것인지와 무엇이 바뀌었는지가 적혀 있습니다.
- **공개 API를 깨려면 major가 필요하고**, 언어별 CI가 공개 API를 **직전 게시본**과 대조해 그것을 강제합니다. 그 게이트는 API의 *표면*만 보므로 minor 릴리스에서도 동작은 바뀔 수 있습니다 — 그럴 때는 릴리스 노트가 알려 줍니다.
- Composer · Cargo · Bundler는 매니페스트의 버전 제약을 따르므로 지금의 major 안에서만 올라갑니다. 새 major로 가는 것은 의도적인 수정입니다.
- **지원되는 것은 언어별 최신 릴리스뿐이며** 수정도 거기에만 들어갑니다 — [SECURITY.md](SECURITY.md)를 보세요.

---

## 동작 방식

### 호출 하나의 전체 흐름

<img src="docs/assets/readme/request-flow.svg" alt="내 서비스 · SDK · Keycloak 사이의 순서: auth.client_credentials_token()은 TokenSet을 돌려주고, auth.validate(token.access_token)는 필요할 때만 서명 키를 받아 토큰을 로컬에서 검사한 뒤 ValidatedToken 또는 오류를 돌려주며, admin.users.search(first=0, max=10)는 서비스 계정 토큰으로 Admin REST를 호출해 사용자 목록을 돌려줍니다." width="100%">

`validate`는 로컬에서 돕니다: Keycloak에는 서명 키를 받으러만 가고, 받은 키 집합은 호출 사이에 캐시합니다.

### 변경이 사용자에게 닿기까지

<img src="docs/assets/readme/release-flow.svg" alt="빌드: 풀 리퀘스트, 단위 테스트·린트·커버리지 게이트를 도는 CI, 실제 Keycloak 통합 테스트, 리뷰와 병합. 릴리스: 사람이 승인하면 태그가 생기고, 버전 대조·실제 Keycloak E2E·설치 스모크가 통과해야 패키지가 레지스트리에 게시되며, 거기서 사용자가 업데이트합니다." width="100%">

언어마다 CI 레인과 릴리스 워크플로가 따로 있습니다. 릴리스는 사람이 승인해야 시작되고, 게이트를 모두 통과해야 게시됩니다 — 전체 절차는 [DEPLOY.md](DEPLOY.md)에 있습니다.

---

## 구조

<img src="docs/assets/readme/architecture.svg" alt="계층: 내 서비스, KeycloakClient, 그 아래 auth 파사드(클라이언트와 함께 생성)와 admin 파사드(처음 쓸 때 생성, Rust는 즉시). 그 아래 OIDC 엔드포인트 · SDK의 JWT 검증기 · JWKS 캐시와 admin의 토큰 출처, 공유되는 설정 · 오류 · 마스킹, 감싼 OIDC 클라이언트 · JOSE 라이브러리 · admin 클라이언트(Ruby: Faraday), 그리고 Keycloak 서버." width="100%">

| 구성 요소 | 하는 일 |
|---|---|
| `KeycloakClient` | 진입점입니다. `auth`는 즉시, `admin`은 처음 쓸 때 만들고(Rust만 둘 다 즉시), 닫을 때는 실제로 만든 것만 정리합니다 |
| `auth` | 생태계마다 OIDC/OAuth2 라이브러리를 감싸 토큰 흐름을 맡고, `validate`는 라이브러리 기본값이 아니라 SDK가 직접 구현한 강화 JWT 검사와 DoS-safe JWKS 캐시로 돌립니다 |
| `admin` | 감싼 admin 클라이언트 위의 리소스 다섯입니다. Ruby는 Faraday로 Admin REST API를 직접 호출합니다. `auth`에 의존하지 않습니다 |
| `admin`의 토큰 출처 | Node · Rust · Ruby · .NET · Go: `TokenProvider`(캐시 · single-flight)가 유일한 접착제입니다. Java · Kotlin · PHP · Python: admin 파사드가 토큰을 직접 소유하므로 토큰 소스를 주입할 수 없습니다 |
| `raw` | 파사드가 못 덮는 것을 위해 감싼 클라이언트를 돌려줍니다 — 그 경로의 오류는 하위 라이브러리 자신의 것입니다 |
| 오류 | 하위 라이브러리 오류는 경계에서 SDK 타입으로 변환됩니다: Go·Rust는 error 값을 반환하고, 나머지 일곱은 `Keycloak*` 예외를 던집니다 |

하위 라이브러리 타입은 파사드 뒤에 두고, 예외는 넷입니다 — admin representation과 `raw()`·그 오류([Admin capability matrix](docs/reference/admin-capability.md#admin-capability-matrix)), 그리고 Rust 저수준 생성자가 받는 `reqwest::Client`와 `JwksStore::get_key()`가 돌려주는 `Jwk`(둘 다 `keycloak_sdk` 재노출).

### 저장소 배치

```text
KeyCloakSDK/
├── java/ python/ node/ go/ dotnet/      언어당 디렉터리 하나 —
├── php/ rust/ ruby/ kotlin/             빌드 · CI 레인 · 릴리스가 각자 따로
├── harness/                             언어 간 테스트 하네스
├── docs/                                가이드 · 레퍼런스 · 로드맵 · 거버넌스
└── scripts/                             저장소 가드와 도구
```

---

## 기능 범위

### 인증 — 여덟 오퍼레이션은 아홉 언어 모두에 있다

| | 어디서나 같은 것 | 다른 점 |
|---|---|---|
| **오퍼레이션** | client-credentials 토큰 · 인가 요청(PKCE S256) · 코드 교환 · refresh · introspect · logout · validate · id_token 검증 | PHP·Rust는 `redirectUri`를 인자가 아니라 설정에서 읽고, Python 시작점은 `authorization_url`입니다 |
| **값 타입** | `TokenSet` / `ValidatedToken` / `IntrospectionResult` | 필드 집합은 조금 다릅니다 — `expires_in`은 Java·Python·Kotlin에 없습니다 |
| **`expiresAt` 부재** | 아홉 모두 "만료됨"으로 읽습니다 — 만료 시각을 모르면(서버가 `expires_in`을 안 보냄) 안전한 쪽은 재발급입니다 | — |

<details>
<summary><b>사용자 로그인: nonce와 <code>id_token</code> 처리</b></summary>

- 아홉 모두 인가 요청에서 nonce를 발급하고, 호출자가 그 nonce를 `exchange*`에 넘기면 `id_token`을 검증합니다.<br>인자는 아홉 모두 옵셔널입니다. 생략하면 여덟은 id_token 검증을 건너뛰고, Node는 id_token에 nonce가 있으면 교환이 실패합니다 — 기대하지 않은 nonce를 openid-client가 거부합니다.
- nonce를 넘기면 `exchange*`는 `id_token`의 서명·정확한 `iss`·client id `aud`·`exp`·`typ` `ID`·`azp`를 검사하고 nonce도 대조합니다.
- nonce 대조 없이 같은 검사만 하려면 `validate`가 아니라 `validateIdToken`(Go `ValidateIDToken`, .NET `ValidateIdTokenAsync`, Python·Rust·Ruby `validate_id_token`)을 부르세요 — `validate`는 액세스 토큰 `typ` `Bearer`·`DPoP`만 받습니다.

</details>

### Admin — 리소스 다섯 × 연산 다섯, 어디서나 25/25

| | 생성 | 조회 | 목록 | 갱신 | 삭제 |
|---|:-:|:-:|:-:|:-:|:-:|
| **users** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **clients** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **realms** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **roles** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **groups** | ✅ | ✅ | ✅ | ✅ | ✅ |

남은 차이는 커버리지가 아니라 모양입니다: Rust만 파사드가 평평하고(`admin.update_role(name, rep)`) 나머지는 중첩(`admin.roles().update(…)`)이며, Rust·Go·Java·Kotlin 넷은 목록 페이지네이션을 기본값 없이 명시적으로 받습니다. 언어별 정확한 표는 [Admin capability matrix](docs/reference/admin-capability.md#admin-capability-matrix)에 있습니다.

---

## 현재 상태

| | 현황 |
|---|---|
| **범위** | 아홉 개 SDK 전부 기능 완료·`main` 병합 상태입니다 |
| **실제 서버 테스트** | 각각 **실제 Keycloak 26.6 서버**로 검증됩니다(Testcontainers, PHP·Ruby는 docker CLI 직접 호출) |
| **커버리지 게이트** | 로직 모듈에 라인 ≥ 90% 게이트가 걸려 있고, 여섯 언어는 브랜치 ≥ 85%도 강제합니다(Go·PHP·Rust는 라인만 봅니다) |

아홉 전부 정식 릴리스를 공개 레지스트리에 게시했습니다 — 하나하나가 사람 태그 게이트를 거쳤고, 각각 앞서 릴리스 후보를 한 번씩 태웠습니다(그 RC들은 레지스트리에 그대로 남습니다). 각 언어가 실제로 실은 버전과 감싸는 라이브러리는 [호환성 표](docs/reference/compatibility.md#compatibility)에, 릴리스 절차는 [DEPLOY.md](DEPLOY.md)에 있습니다.

---

## 문서

| 문서 | 여기서 얻는 것 |
|---|---|
| 🚀 **[시작 가이드](docs/guides/getting-started.md)** | 언어별 설치·실행 가능한 예제·async 변형 |
| 📐 **[Admin capability](docs/reference/admin-capability.md)** | 언어별 admin 파사드가 덮는 범위와, 편의 메서드가 없을 때 대신 부를 것 |
| 🧩 **[호환성](docs/reference/compatibility.md)** | 각 게시본이 어떤 Keycloak 서버 범위·감싼 라이브러리로 배포됐는지 |
| 🖥️ **[Keycloak 서버 배포](docs/guides/deploying-keycloak-server.md)** | SDK가 연결할 서버(단일 VM + Docker Compose) |
| 🔍 **[릴리스 검증](docs/guides/verifying-releases.md)** | 설치한 게시물을 확인하는 레지스트리별 명령과, 그것이 증명하지 않는 것 |
| 🔒 **[보안 정책](SECURITY.md)** | 취약점 신고·지원 버전·여기서 `1.0`이 뜻하는 바 |
| 🗺️ **[언어 지원 로드맵](docs/roadmap/language-support.md)** | 지금 있는 언어와 앞으로 올 수 있는 언어 |
| 📦 **[배포](DEPLOY.md)** | 아홉 언어의 사람 승인 게이트 릴리스 절차 |

## 기여하기

| 하고 싶은 것 | 시작점 |
|---|---|
| 코드 변경 기여하기 | [CONTRIBUTING.md](CONTRIBUTING.md) |
| 개발 환경 설정 | [개발 환경 가이드](docs/guides/development-setup.md) — `node scripts/doctor.mjs`가 내 PC에 빠진 것을 알려줍니다 |
| 새 언어 추가 | [새 언어 추가 플레이북](docs/guides/add-a-language-playbook.md) |
| 언어 간 테스트 실행 | [언어 간 테스트 하네스](harness/README.md) |
| 메인테이너 노트 읽기 | 내부 아키텍처는 [CLAUDE.md](CLAUDE.md)에, 설계 스펙·계획서·검증 로그 전체는 [문서 지도](docs/README.md)에 있습니다 |

---

**라이선스:** [Apache-2.0](LICENSE)
