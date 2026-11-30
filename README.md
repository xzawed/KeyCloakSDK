<!-- doc-budget: max-bytes=18508 -->
<!-- 13044 → 18508 (2026-11-30, +5464B). 규약 (2) — 사람이 이 문서의 역할을 바꿨다: 「현재 ReadMe의 퀄리티를 최상으로 올리고 싶습니다.
     이미지와 표, 다이어그램을 적극활용해주시고 가독성과 가시성이 좋게 작성을 해주세요. 사용자에게 유용한 정보를 제공해주세요.」 ·
     「이번 PR에 한해 상한 인상 (권장)」. 산문을 표 · Mermaid 둘 · 히어로 SVG 로 재편했다(사실은 옮기고 새로 만들지 않았다). -->
<!-- 12837 → 13044 (2026-11-17, +207B). 규약 (1) — 교환: Status 의 「nonce 를 생략하면 아홉 모두 id_token 검증을
     건너뛴다」와 검사 목록(signature·iss·aud·exp)이 거짓이다. Node 는 nonce 를 실은 id_token 교환을 거부하고,
     검사는 typ "ID"·azp 를 포함하며, nonce 대조 없는 공개 입구는 validateIdToken 류다. -->
<!-- 12549 → 12837 (2026-11-14, +288B). 규약 (1) — 교환: §4 계약의 거짓 둘을 고쳤다 — 「nonce 를 생략하면 아홉 모두
     id_token 검증을 건너뛴다」(node 는 교환이 실패한다) · 「예외는 representation 과 raw()」(Rust 의 reqwest · Jwk 가
     빠졌다). 증가분을 test-readme-contract.sh 가 lib.rs 재노출 · node 시험과 대조한다. -->
<!-- 12497 → 12549 (2026-10-29, +52B). 규약 (1) — 교환: 「JWKS refetch … only on an unresolved key id」 가 JWKS 키 집합
     300 초 수명(판정 2026-10-29 — 가드 1h 가 아홉 선언을 대조한다) 뒤로 무조건 문장으로는 거짓이 되어 그 자리를 고쳤다. -->

<!-- 12492 → 12497 (2026-09-26). 규약 (1) — 함대가 **세 갈래**로 갈렸다. 두 갈래를 말하던 요약
     문장은 이 릴리스 범프로 거짓이 되고, 새 문장의 버전 집합은 `test-publication-claims.sh`
     축 2 가 SSOT(`df_published_version`)와 대조한다. 압축을 먼저 했다 — 언어 넷을 「the rest」
     로 접어 증가분을 31B 에서 5B 로 낮췄다(README.ko.md·SECURITY.md 도 같은 교환). -->
<!-- 12484 → 12492 (2026-09-23). 규약 (1) — 태그 `kotlin-v1.0.1` 이 생겨 kotlin 앵커의
     `published=21` 도 반대 방향으로 실패했다. java 와 같은 정정을 kotlin 자리에 한다.
     이제 **JVM 둘 다 17** 이므로 「어느 쪽이 아직 안 내려갔는가」 단서는 필요 없어졌고,
     대신 **다음 격차에서 무엇을 읽어야 하는가**(매니페스트가 아니라 태그)를 남긴다 —
     그 지침이 없으면 다음 세션이 같은 실수를 반복한다. -->
<!-- 12476 → 12484 (2026-09-23). 규약 (1) — 태그 `v1.0.1` 이 생기면서 `kind=runtime` 오라클이
     **반대 방향으로** 실패했다(「격차가 없는데 published=21 가 남아 있다」). 그 속성과 격차 서술을
     지우고, 소비자에게 21 을 말하던 java 자리를 17 로 내린다.
     ⚠️ **kotlin 은 그대로 21 이다** — `kotlin-v1.0.1` 이 아직 없다. 늘어난 것은 **어느 쪽이 아직
     안 내려갔는지**와 그것을 다시 재는 명령(`git show kotlin-v1.0.0:…`)이다. 그 한 줄이 없으면
     다음 세션이 kotlin 행을 읽고 17 로 「고쳐」 게시본에 대해 거짓을 말하게 된다. -->
<!-- 12435 → 12476 (2026-09-23). 규약 (1) — **함대 정렬 분기가 뒤집혔다.** JVM 짝이
     `1.0.1` 로 가면서 「아홉이 모두 1.0.0」이 거짓이 되고, `test-publication-claims.sh` 가
     요구하는 문장 자체가 **다른 갈래**로 바뀐다(정렬 갈래 ↔ 갈림 갈래는 상호배타라 문서가
     하나만 들 수 있다). 늘어난 것은 「어느 쪽이 어느 번호인가」 한 구절뿐이다 —
     DEPLOY.md §4 step 1 이 예고한 「미리 쓸 수 없는 문장 뒤집기」가 이것이다. -->
<!-- 12322 → 12435 (2026-09-22, +113B). 규약 (1) — 거짓 절차를 참으로. 「서비스 계정을 켠
     confidential 클라이언트를 만들라」로 끝나 있었는데, 그것만으로는 Admin 호출이 전부
     403 이다(토큰은 나오고 권한이 없다). `realm-management` 롤 부여를 같은 문장에 넣는다.
     ↔ README.ko.md 도 같은 문장을 받는다(미러 가드가 구조를 대조한다). -->
<div align="center">

<h1 align="center"><img src="docs/assets/readme/hero.svg" alt="Keycloak SDK — get a token, validate it, call the Admin API, in Java, Python, Node, Go, C# / .NET, PHP, Rust, Ruby and Kotlin" width="100%"></h1>

**One SDK shape for [Keycloak](https://www.keycloak.org/), in all nine languages.**<br>
Issue a token, validate it safely, and drive the Admin REST API — with the same concepts, layers and flows whether the service in front of you is Java, Python, Node, Go, C#, PHP, Rust, Ruby or Kotlin.

![License](https://img.shields.io/badge/license-Apache--2.0-blue)
![Languages](https://img.shields.io/badge/languages-9-brightgreen)
![Published](https://img.shields.io/badge/published-9%2F9%20registries-brightgreen)
![Status](https://img.shields.io/badge/status-1.0-brightgreen)
![Keycloak](https://img.shields.io/badge/Keycloak-26.6-informational)
![Guards](https://github.com/xzawed/KeyCloakSDK/actions/workflows/repo-hygiene.yml/badge.svg?branch=main)

**[Quick start](#quick-start)** · **[Install](#1-install)** · **[Languages](#languages)** · **[How it fits](#how-it-fits-together)** · **[Docs](#docs)** · English · [한국어](README.ko.md)

</div>

**Who it's for:** teams running Keycloak behind services written in more than one language, who would rather not re-learn a client — and re-decide JWT validation — in every stack. *"Polyglot" here means **programming languages**, not natural-language localization (i18n).*

**What it is:** a client library. The Keycloak server is a separate product — [step 2](#2-run-a-keycloak-server) starts a throwaway one.

> [!NOTE]
> **All nine languages have shipped a stable release, and the numbers differ** — PHP `1.5.2`, Ruby `1.4.1`, Go `1.2.5`, Java `1.2.4`, Rust `1.1.5`, Kotlin `1.0.9`, Python · .NET · Node `1.0.7`. **They do not move as a fleet**: a language gets a new number only when something consumer-visible changed in it, and every release is human-gated. What `1.0` guarantees is under [Status](#status).

---

## Why not just use `python-keycloak` / `gocloak` / the official client?

You still do — this SDK **wraps the best client in each ecosystem** instead of replacing it, and adds the three things those clients leave to you:

| | The wrapped client on its own | With this SDK on top |
|---|---|---|
| 🔐 **JWT validation** | Permissive defaults, or only building blocks | **Hardened by default in all nine** — algorithm pinning, exact `iss`, `aud` checking, mandatory `exp`, bounded clock skew, rate-limited JWKS refetch |
| 🧭 **Mental model** | A different API shape in every ecosystem | **One model across the fleet** — the same `auth` / `admin` facade, token and validation types and error hierarchy, so the Go service and the PHP service review the same way |
| 🧰 **Reach** | Everything the client exposes | **Nothing taken away** — a `raw` escape hatch returns the wrapped client whenever the facade doesn't cover what you need |

---

## Quick start

Four steps from nothing to the three calls: install the package, start a throwaway Keycloak, give the SDK a client, then call it.

### 1. Install

```bash
pip install keycloak-sdk                              # Python
npm install @xzawed/keycloak-sdk                      # Node
go get github.com/xzawed/KeyCloakSDK/go@v1.2.5        # Go
dotnet add package Xzawed.Keycloak.Sdk                # C# / .NET
composer require xzawed/keycloak-sdk                  # PHP
cargo add keycloak-sdk                                # Rust
gem install keycloak-sdk                              # Ruby
```

JVM — add the coordinate to your build file:

```
io.github.xzawed:keycloak-sdk:1.2.4                   # Java   (Maven Central)
io.github.xzawed:keycloak-sdk-kotlin:1.0.9            # Kotlin (Maven Central)
```

Full snippets per build tool (Maven XML, Gradle Kotlin DSL, `Gemfile`, `Cargo.toml`) are in the [getting-started guide](docs/guides/getting-started.md).

<details>
<summary><b>Developing the SDK itself?</b> Install from a clone instead of a release.</summary>

Python shown — every language has an equivalent in the [getting-started guide](docs/guides/getting-started.md):

```bash
git clone https://github.com/xzawed/KeyCloakSDK.git
pip install -e KeyCloakSDK/python
```

</details>

### 2. Run a Keycloak server

You need a Keycloak **server** to talk to — this is a client library, and the server is a separate product:

```bash
# a throwaway Keycloak on http://localhost:8080 — admin console login admin / admin
docker run -p 8080:8080 \
  -e KC_BOOTSTRAP_ADMIN_USERNAME=admin -e KC_BOOTSTRAP_ADMIN_PASSWORD=admin \
  quay.io/keycloak/keycloak:26.6 start-dev
```

For a production server rather than a throwaway container, see [deploying a Keycloak server](docs/guides/deploying-keycloak-server.md).

### 3. Configure a client

In the admin console, set up the client the SDK will authenticate as:

| Set this | Why |
|---|---|
| A **confidential client with its service account enabled** (*Service accounts roles* on) | That pair is the `client_id` / `client_secret` the examples take |
| On the client's **Service account roles** tab, the `realm-management` roles `manage-users` and `view-users` | The toggle grants a token, not permission — without these roles every Admin call is `403` |
| An **Audience** protocol mapper on the client — *or* the expected audience configured in the SDK | `validate()` requires the token's `aud` to contain the audience you expect (your client id by default), and a stock realm does not put the client id into a client-credentials token |

### 4. Make the three calls

Every language follows the same three steps — **get a token → validate it → call the Admin API**. In Python:

```python
from keycloak_sdk import KeycloakClient, KeycloakConfig

config = KeycloakConfig(
    server_url="https://keycloak.example.com",
    realm="my-realm",
    client_id="my-client",
    client_secret="…",              # load from env / a secret manager
)

with KeycloakClient.create(config) as kc:
    token  = kc.auth.client_credentials_token()      # 1. get a token
    claims = kc.auth.validate(token.access_token)     # 2. verify it (hardened)
    users  = kc.admin.users.search(first=0, max=10)   # 3. call the Admin API
```

> [!TIP]
> If step 2 rejects a token you just received, it is the audience check doing its job: a token minted for a *different* audience is rejected until that expected audience is configured — in the SDK, or via the audience mapper from [step 3](#3-configure-a-client).

**What happens under the hood** (method names in Python spelling):

```mermaid
sequenceDiagram
    autonumber
    participant App as Your service
    participant SDK as KeycloakClient
    participant KC as Keycloak
    rect rgba(56,189,248,0.10)
        App->>SDK: auth.client_credentials_token()
        SDK->>KC: token request (client credentials)
        KC-->>SDK: access token
        SDK-->>App: TokenSet
    end
    rect rgba(167,139,250,0.10)
        App->>SDK: auth.validate(access_token)
        opt key set not cached yet (refetch is rate-limited)
            SDK->>KC: fetch JWKS
        end
        Note over SDK: algorithm pin · exact iss · aud contains · exp required · bounded clock skew
        SDK-->>App: ValidatedToken, or an error
    end
    rect rgba(52,211,153,0.10)
        App->>SDK: admin.users.search(first=0, max=10)
        SDK->>KC: Admin REST call (service-account token)
        KC-->>SDK: users
        SDK-->>App: users
    end
```

The same three steps in the other eight languages, plus async variants, are in the **[getting-started guide](docs/guides/getting-started.md)**; each language's runnable example is linked in the table below.

**Signing users in instead?** The authorization-code flow with PKCE is one of the [eight auth operations](#auth--the-same-eight-operations-in-all-nine) every language has; the getting-started guide shows its calls for [Node](docs/guides/getting-started.md#nodejs--typescript), [PHP](docs/guides/getting-started.md#php) and [Ruby](docs/guides/getting-started.md#ruby).

---

## Languages

| Language | Runtime · idiom | Package *(all on public registries)* | Docs |
|---|---|---|---|
| **Java** | JDK 17+ (since `1.0.1`) · blocking | `io.github.xzawed:keycloak-sdk` (Maven Central) | [README](java/README.md) · [example](java/keycloak-sdk-examples/src/main/java/io/github/xzawed/keycloak/examples/QuickStart.java) |
| **Python** | 3.10+ · sync + async (`aio`) | `keycloak-sdk` (PyPI) | [README](python/README.md) · [example](python/examples/quickstart.py) · [async](python/examples/async_quickstart.py) |
| **Node** | 22+ · ESM · async-only | `@xzawed/keycloak-sdk` (npm) | [README](node/README.md) · [example](node/examples/quickstart.ts) |
| **Go** | 1.26+ · sync + `context.Context` | `github.com/xzawed/KeyCloakSDK/go` | [README](go/README.md) · [example](go/example_test.go) |
| **C# / .NET** | 8+ · async-first | `Xzawed.Keycloak.Sdk` (NuGet) | [README](dotnet/README.md) · [example](docs/guides/getting-started.md#c--net) |
| **PHP** | 8.3+ · `final readonly class` | `xzawed/keycloak-sdk` (Packagist) | [README](php/README.md) · [example](php/examples/quickstart.php) |
| **Rust** | 1.88+ (edition 2024) · async (tokio) | `keycloak-sdk` (crates.io) | [README](rust/README.md) · [example](rust/examples/quickstart.rs) |
| **Ruby** | 3.2+ · sync-only | `keycloak-sdk` (RubyGems) | [README](ruby/README.md) · [example](ruby/examples/quickstart.rb) |
| **Kotlin** | 2.2+ / JDK 17+ (since `1.0.1`) · coroutines | `io.github.xzawed:keycloak-sdk-kotlin` (Maven Central) | [README](kotlin/README.md) · [example](kotlin/examples/quickstart.kt) |

---

## How it fits together

```mermaid
flowchart TB
    app["Your service"]
    subgraph sdk["Keycloak SDK"]
        client["KeycloakClient"]
        auth["auth<br/>token flows · validate"]
        admin["admin<br/>users · clients · realms · roles · groups"]
        jwt["hardened JWT validator<br/>+ DoS-safe JWKS cache"]
        tok["admin token source<br/>TokenProvider:<br/>Node, Rust, Ruby, .NET, Go<br/>owned by admin:<br/>Java, Kotlin, PHP, Python"]
    end
    subgraph wrapped["wrapped per-language libraries"]
        oidc["OIDC / OAuth2 library"]
        lib["admin client<br/>(Ruby: Faraday)"]
    end
    kc[("Keycloak server")]
    app --> client
    client -->|"built immediately"| auth
    client -.->|"built on first use<br/>(Rust: immediately)"| admin
    auth --> jwt
    auth --> oidc
    admin --> tok
    admin -->|"raw() hands it to you"| lib
    jwt -->|"JWKS"| kc
    tok -->|"client credentials"| kc
    wrapped -->|"OIDC · Admin REST"| kc
```

| Piece | What it does |
|---|---|
| `KeycloakClient` | The entry point. Builds `auth` immediately and `admin` lazily on first use (Rust builds both up front); closing it releases only what was actually built |
| `auth` | Wraps each ecosystem's OIDC/OAuth2 library for the token flows, and runs `validate` through the SDK's own hardened JWT checks and JWKS cache — not the library's defaults |
| `admin` | Five resources over the wrapped admin client; Ruby calls the Admin REST API directly over Faraday. It does not depend on `auth` |
| Token source for `admin` | Node · Rust · Ruby · .NET · Go: a `TokenProvider` (cache · single-flight) is the only glue. Java · Kotlin · PHP · Python: the admin facade owns its token, so you cannot inject a token source |
| `raw` | Returns the wrapped client for anything the facade doesn't cover — errors on that path are the lower library's own |
| Errors | Lower-library errors are converted to SDK types at the boundary: Go and Rust return error values; the other seven raise a `Keycloak*` hierarchy |

---

## Hardened by default

All nine ship **the same claim-check rules** — not the underlying library defaults:

| Check | What every SDK enforces |
|---|---|
| Algorithm | pinned (`none` is rejected); the accepted signature algorithms are configurable |
| `iss` | exact match |
| `aud` | must contain the expected audience — your client id by default |
| `exp` | mandatory |
| Clock skew | bounded |
| Token type | `validate` accepts access-token `typ` `Bearer` or `DPoP`; id_token checks require `typ` `ID` and `azp` |
| JWKS | a key set lives 300 seconds and refetch is rate-limited on all nine; refetch **only on an unresolved key id** on eight (.NET: below) |
| Secrets and tokens | masked in logs and serialization |
| TLS | verification on by default |

**.NET's JWKS refetch:** `Microsoft.IdentityModel`'s `ConfigurationManager` also refetches on a bad signature, so on .NET the rate-limit is the amplification cap ([dotnet/README.md](dotnet/README.md)).

Lower-library types stay behind the facade except in four places: admin representations and `raw()` with its errors ([Admin capability matrix](docs/reference/admin-capability.md#admin-capability-matrix)), and in Rust the `reqwest::Client` the low-level constructors take and the `Jwk` that `JwksStore::get_key()` returns (both re-exported from `keycloak_sdk`).

---

## What's identical, and what isn't

### Auth — the same eight operations in all nine

| | Same everywhere | Where it differs |
|---|---|---|
| **Operations** | client-credentials token · authorization request (PKCE S256) · code exchange · refresh · introspect · logout · validate · validate id_token | PHP and Rust take `redirectUri` from config rather than as an argument; Python names the start `authorization_url` |
| **Value types** | `TokenSet` / `ValidatedToken` / `IntrospectionResult` | a few fields differ — `expires_in` is not on Java/Python/Kotlin |
| **Missing `expiresAt`** | read as *expired*, not as fresh — an unknown expiry means the server omitted `expires_in`, so the safe reading is "re-issue" | — |

**Nonce / `id_token` replay protection is in all nine:**

- All nine issue a nonce on the authorization request; `exchange*` validates the `id_token` against it when the caller passes that nonce back.<br>The parameter is optional on all nine: omit it and eight skip id_token validation, while Node fails the exchange if the id_token carries a nonce — openid-client refuses an unexpected one.
- With the nonce passed back, `exchange*` checks the `id_token`'s signature, exact `iss`, client-id `aud`, `exp`, `typ` exactly `ID` and `azp`, and the nonce itself.
- Without the nonce compare, call `validateIdToken` (Go `ValidateIDToken`, .NET `ValidateIdTokenAsync`, Python · Rust · Ruby `validate_id_token`) — not `validate`, which accepts only access-token `typ` `Bearer` or `DPoP`.

### Admin — five resources × five operations, 25/25 everywhere

| | create | get | list | update | delete |
|---|:-:|:-:|:-:|:-:|:-:|
| **users** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **clients** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **realms** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **roles** | ✅ | ✅ | ✅ | ✅ | ✅ |
| **groups** | ✅ | ✅ | ✅ | ✅ | ✅ |

Every language exposes all 25, plus a `raw` escape hatch for anything past that. What still differs is shape, not coverage:

| Differs in | How |
|---|---|
| Facade shape | Rust's facade is flat (`admin.update_role(name, rep)`); the rest nest (`admin.roles().update(…)`) |
| List pagination | explicit — the caller must pass it, with no defaults — in **four**: Rust, Go, Java and Kotlin |

The exact per-language table, return types and known rough edges are in the [Admin capability matrix](docs/reference/admin-capability.md#admin-capability-matrix).

---

## Status

| | Where it stands |
|---|---|
| **Scope** | All nine SDKs are feature-complete and merged to `main` |
| **Real-server tests** | each is verified against a **real Keycloak 26.6 server** (Testcontainers; PHP and Ruby shell out to the docker CLI) |
| **Coverage gates** | logic modules are held to a line ≥ 90% gate; six languages also gate branch ≥ 85% (Go, PHP and Rust measure lines only) |
| **Security** | security cores were reviewed adversarially; configurable JWT signature algorithms and dependency CVE audits apply across all nine |
| **What `1.0` means** | a breaking change to the public API requires a **major** bump, and each language's CI enforces that by diffing its API against its previously published artifact |

All nine have shipped a stable release to a public registry, each behind a human tag gate, and each preceded by a release candidate that stays on its registry. Commands are under [Install](#1-install); the exact version each language shipped, with the libraries it wraps, is the [compatibility table](docs/reference/compatibility.md#compatibility). See [DEPLOY.md](DEPLOY.md) for the release procedure, and [SECURITY.md](SECURITY.md) for the security policy and what `1.0` means here.

---

## Docs

| Document | What you'll find |
|---|---|
| 🚀 **[Getting started](docs/guides/getting-started.md)** | per-language install, runnable example, async variants |
| 📐 **[Admin capability](docs/reference/admin-capability.md)** | what each language's admin facade covers, and what to call when a method is absent |
| 🧩 **[Compatibility](docs/reference/compatibility.md)** | the Keycloak server range and wrapped libraries each published version shipped against |
| 🖥️ **[Deploying a Keycloak server](docs/guides/deploying-keycloak-server.md)** | the server your SDK connects to (single VM + Docker Compose) |
| 🔍 **[Verifying a release](docs/guides/verifying-releases.md)** | per-registry commands to check what you installed — signatures, provenance, rebuilds — and what they do not prove |
| 🔒 **[Security policy](SECURITY.md)** | reporting, hardening scope, supported versions |
| 🗺️ **[Language roadmap](docs/roadmap/language-support.md)** | what exists today and what may come next |
| 📦 **[Deploy](DEPLOY.md)** | the human-gated release procedure for all nine |

## Contributing

| I want to… | Start here |
|---|---|
| contribute a change | [CONTRIBUTING.md](CONTRIBUTING.md) |
| set up a dev machine | [development setup](docs/guides/development-setup.md) — `node scripts/doctor.mjs` reports what your machine is missing |
| add a language | [add-a-language playbook](docs/guides/add-a-language-playbook.md) |
| run the cross-language tests | [cross-language test harness](harness/README.md) |
| read maintainer notes | [CLAUDE.md](CLAUDE.md) for internal architecture; every design spec, plan and verification log is indexed in the [documentation map](docs/README.md) |

---

**License:** [Apache-2.0](LICENSE)
