<!-- doc-budget: max-bytes=8676 -->
<!-- 8582 → 8676 (2026-12-22, +94B). 규약 (1) — 교환이다: testcontainers-go 가 go/go.mod 를 떠나 go/integration/go.mod 로
     갔다. 지운 거짓은 go/go.mod 표의 그 행이고, 증가분은 그 핀을 새 매니페스트와 대조하는 `kind=dep` 앵커와 표 머리다
     (없으면 그 핀을 어떤 문서 가드도 보지 않는다). -->
# 확정 의존성

언어별로 **우리가 고른** 직접 의존성과 그 핀이다. 숫자의 원천은 각 매니페스트이고, 표마다 바로 위의 `doc-guard: kind=dep` 앵커를 `scripts/check-docs.mjs`(doc-facts)가 매니페스트와 대조한다 — **핀을 바꾸는 PR은 이 표도 같은 PR에서 고친다.** 앵커와 표를 떼어 놓지 않는다.

언어별 제약·게차는 `.claude/rules/<lang>.md`가 소유하고, 교차언어 계약은 루트 [CLAUDE.md](../../CLAUDE.md)가 소유한다.

**Java 확정 의존성(pom.xml, BOM으로 고정)**:

<!-- doc-guard: kind=dep source=java/pom.xml min=6 undocumented=19 -->
| 의존성 | 좌표 | 버전 |
|---|---|---|
| Keycloak admin-client | `org.keycloak:keycloak-admin-client` | 26.0.13 |
| OAuth2/OIDC SDK | `com.nimbusds:oauth2-oidc-sdk` | 11.39.1 |
| JOSE/JWT | `com.nimbusds:nimbus-jose-jwt` | 10.11.1 |
| Jackson 보안 핀(admin 직접 선언 — 소비자에게 닿는다) | `com.fasterxml.jackson.core:jackson-databind` | 2.23.1 |
| 통합 테스트 | `com.github.dasniko:testcontainers-keycloak` | 4.4.1 |
| Testcontainers | `org.testcontainers:testcontainers` (+ `-junit-jupiter`) | 2.0.5 |
| 단위 테스트 | JUnit · Mockito | — |

**Python 확정 의존성(pyproject.toml, major 상한 고정)**:

<!-- doc-guard: kind=dep source=python/pyproject.toml min=2 undocumented=6 -->
| 의존성 | 배포명 | 버전 |
|---|---|---|
| Admin + 인증 | `python-keycloak` | `>=7.1,<8` |
| JWT(강화 검증) | `joserfc` | `>=1.7,<2` |

dev(비앵커): `pytest`·`pytest-asyncio`·`pytest-cov`·`mypy`(strict)·`ruff`(보안 S/bandit 포함)·`testcontainers[keycloak]`. ⚠️ 버전 상수를 매니페스트와 중복하지 말 것 — `__version__`은 `importlib.metadata` 파생이다(경위: `.claude/rules/python.md`).

**Node 확정 의존성(package.json으로 고정)**:

<!-- doc-guard: kind=dep source=node/package.json min=3 -->
| 의존성 | 패키지 | 버전 |
|---|---|---|
| Admin | `@keycloak/keycloak-admin-client` | `~26.8.0` |
| 인증(OIDC/OAuth2) | `openid-client` | `^6` |
| JWT(강화 검증) | `jose` | `^6` |
| 연결 타임아웃 | `undici` | `^7` |

dev(`devDependencies` — **앵커 있음**):

<!-- doc-guard: kind=dep source=node/package.json min=8 -->
| 의존성 | 좌표 | 버전 |
|---|---|---|
| 타입 | `typescript` | ^6 |
| 테스트 | `vitest` | ~5.1.0 |
| 커버리지 | `@vitest/coverage-v8` | ~5.1.0 |
| 통합 테스트 | `testcontainers` | ^12 |
| 린트 | `eslint` | ^10 |
| 린트(TS) | `typescript-eslint` | ^8 |
| 포맷 | `prettier` | ^3 |
| Node 타입 | `@types/node` | ^22 |

⚠️ vitest 는 v5 다 — 두 핀은 **함께** 움직인다(dependabot `vitest` 그룹). `@types/node`는 "최신 Node"가 아니라 `engines` 하한을 따라가므로 dependabot이 메이저를 못 올린다. `npm audit`(런타임 · dev)은 0건 — 다시 잰다: `cd node && npm audit`.

**Go 확정 의존성(go.mod, major 핀)**:

<!-- doc-guard: kind=dep source=go/go.mod min=4 -->
| 의존성 | 모듈 | 버전 |
|---|---|---|
| Admin | `github.com/Nerzal/gocloak/v13` | `v13.9.0` |
| 인증(OAuth2 흐름) | `golang.org/x/oauth2` | `v0.38.0` |
| JWT(강화 검증) | `github.com/go-jose/go-jose/v4` | `v4.1.9` |
| single-flight | `golang.org/x/sync` | `v0.25.0` |

**Go 통합 시험 모듈(go/integration/go.mod)**:

<!-- doc-guard: kind=dep source=go/integration/go.mod min=1 undocumented=3 -->
| 의존성 | 모듈 | 버전 |
|---|---|---|
| 통합 테스트 | `github.com/testcontainers/testcontainers-go` | `v0.45.0` |

⚠️ **Go에는 dev-dependency 개념이 없다** — `// indirect`는 우리가 고른 것이 아니다(근거·실측: `.claude/rules/go.md`).

**C#/.NET 확정 의존성(csproj, major 핀)**:

<!-- doc-guard: kind=dep source=dotnet/src/Xzawed.Keycloak.Sdk/Xzawed.Keycloak.Sdk.csproj min=5 undocumented=2 -->
| 의존성 | 좌표 | 버전 |
|---|---|---|
| 인증(OIDC/OAuth2) | `Duende.IdentityModel` | 8.1.0 |
| JWT(강화 검증) | `Microsoft.IdentityModel.JsonWebTokens` | 8.25.0 |
| JWT(JWKS/디스커버리) | `Microsoft.IdentityModel.Protocols.OpenIdConnect` | 8.25.0 |
| Admin | `Keycloak.AuthServices.Sdk` | 2.7.0 |
| DI 추상화 | `Microsoft.Extensions.DependencyInjection.Abstractions` | 9.0.23 |

dev(테스트 csproj — **앵커 있음**):

<!-- doc-guard: kind=dep source=dotnet/tests/Xzawed.Keycloak.Sdk.Tests/Xzawed.Keycloak.Sdk.Tests.csproj min=6 -->
| 의존성 | 좌표 | 버전 |
|---|---|---|
| 테스트 호스트 | `Microsoft.NET.Test.Sdk` | 18.13.0 |
| 단위 테스트 | `xunit` | 2.9.3 |
| 테스트 어댑터 | `xunit.runner.visualstudio` | 4.0.2 |
| 커버리지 수집 | `coverlet.collector` | 10.1.1 |
| HTTP 목 | `WireMock.Net` | 2.37.0 |
| 통합 테스트 | `Testcontainers.Keycloak` | 4.17.0 |

**PHP 확정 의존성(composer.json, 정확 핀/범위 지정)**:

<!-- doc-guard: kind=dep source=php/composer.json min=6 undocumented=11 -->
| 의존성 | 좌표 | 버전 |
|---|---|---|
| Admin | `fschmtt/keycloak-rest-api-client-php` | **0.44.0** |
| 인증(OAuth2) | `league/oauth2-client` | `^2.8` |
| 인증(OAuth2, Keycloak 프로바이더) | `stevenmaguire/oauth2-keycloak` | `^6.1` |
| JWT(강화 검증) | `firebase/php-jwt` | `^7.1` |
| HTTP(PSR-18) | `guzzlehttp/guzzle` | `^7.19.1` |
| HTTP(PSR-17) | `guzzlehttp/psr7` | `^2.12.3` |

| 의존성 | 좌표 | 버전 |
|---|---|---|
| 단위 테스트 | `phpunit/phpunit` · `phpstan/phpstan`(+ strict-rules·phpunit 확장) · `friendsofphp/php-cs-fixer` | — |
| 통합 테스트 | (docker CLI 셸아웃 — Windows native PHP 미지원이라 `testcontainers` 는 dev 의존에서도 뺐다) | — |

**Rust 확정 의존성(Cargo.toml, 정확 핀 없음 — 크레이트별로 캐럿/틸드 + 커밋된 `Cargo.lock`)**:

<!-- doc-guard: kind=dep source=rust/Cargo.toml min=5 undocumented=12 -->
| 의존성 | 크레이트 | 버전 |
|---|---|---|
| Admin | `keycloak`(`default-features = false`, features: `tags-all`·`resource-builder`·`reqwest12`) | `~26.6.2` |
| 인증(OIDC/OAuth2) | `openidconnect`(`default-features = false`, feature: `reqwest`) | `4.0.1` |
| JWT(강화 검증) | `jsonwebtoken`(`default-features = false`, features: `rust_crypto`·`use_pem`) | `11.0.0` |
| HTTP | `reqwest`(`default-features = false`, features: `json`·`rustls-tls`) | `0.12` |
| 비동기 런타임 | `tokio`(features: `rt-multi-thread`·`macros`·`time`·`sync`) | `1.52` |

<!-- doc-guard: kind=dep source=rust/Cargo.toml min=1 -->
| 의존성 | 크레이트 | 버전 |
|---|---|---|
| 오류/직렬화 | thiserror · async-trait · serde+serde_json · url | — |
| 단위 테스트 | wiremock(HTTP 목) · rsa+rand+base64(JWKS 공격 프로브 픽스처 생성) | — |
| 통합 테스트 | `testcontainers` — 안정화 전, base `GenericImage`(언어별 편의 모듈 없음) | `0.28.0` |

⚠️ **셋 다 정확 핀(`=`)이 아니다** — `openidconnect`/`jsonwebtoken`은 캐럿, `keycloak`은 틸드 `~26.6.2`(버전이 semver가 아니라 Keycloak 서버 라인을 추종). 라이브러리에서 정확 핀이 왜 소비자 빌드를 하드 실패시키는지, 커밋된 `Cargo.lock`이 소비자에게 왜 닿지 않는지는 `.claude/rules/rust.md`.

**Ruby 확정 의존성(gemspec, 범위 지정)**:

<!-- doc-guard: kind=dep source=ruby/keycloak-sdk.gemspec min=3 undocumented=0 -->
| 의존성 | gem | 버전 |
|---|---|---|
| 인증(OAuth2/OIDC) · Admin | (gem 없음 — faraday로 직접 래핑) | — |
| HTTP | `faraday` | `~> 2.0` |
| HTTP(하한) | `net-http` | `>= 0.9` |
| JWT(강화 검증) | `jwt`(ruby-jwt) | `~> 3.2` |
| 단위 테스트 | rspec · webmock · simplecov · rubocop(+ rubocop-rspec) | — |
| 통합 테스트 | (docker CLI 셸아웃 — Windows native Ruby가 testcontainers-ruby 소켓 트랜스포트 미지원, PHP와 동일 패턴) | — |
| 의존성 감사 | bundler-audit | — |

⚠️ admin gem 후보 3종(`looorent/keycloak-admin` 등)은 **공유 `TokenProvider` 주입 미지원**(CLAUDE.md §4 캐시 불변식 위반)으로 기각했다 — 그래서 `faraday` 직접 래핑이다(상세: `.claude/rules/ruby.md`).

**Kotlin 확정 의존성(build.gradle.kts, JVM 자매 Java SDK 스택 재사용 + 코루틴 경계 신규)**:

<!-- doc-guard: kind=dep source=kotlin/build.gradle.kts min=6 undocumented=16 -->
| 의존성 | 좌표 | 버전 |
|---|---|---|
| Admin(재사용, api) | `org.keycloak:keycloak-admin-client` | 26.0.13 |
| 인증(재사용) | `com.nimbusds:oauth2-oidc-sdk` | 11.39.1 |
| JWT(재사용, 강화 검증) | `com.nimbusds:nimbus-jose-jwt` | 10.11.1 |
| 코루틴(신규, 공개 suspend 노출 → api) | `org.jetbrains.kotlinx:kotlinx-coroutines-core` | 1.11.0 |
| 통합 테스트 | `com.github.dasniko:testcontainers-keycloak` | 4.4.1 |
| Testcontainers | `org.testcontainers:testcontainers` (+ `-junit-jupiter`) | 2.0.5 |

| 의존성 | 좌표 | 버전 |
|---|---|---|
| 단위 테스트 | JUnit · MockK · WireMock · `kotlinx-coroutines-test` · `kotlin-test-junit5` | — |
| 빌드/배포 플러그인 | Kotlin · vanniktech `maven.publish`(Central Portal) · Kover · ktlint gradle · Dokka | — |

Admin·인증·JWT 3좌표는 Java SDK가 실 Keycloak으로 이미 검증한 것과 동일해 **신규 라이브러리 리스크 0** — 차이는 코루틴 래핑뿐이다.

⚠️ 위 표의 Kotlin 플러그인 버전(`build.gradle.kts`)은 **빌드 툴체인(KGP)** 이지 소비자 하한이 아니다 — 게시 jar의 메타데이터는 `languageVersion`/`apiVersion`(=`KOTLIN_2_2`)이 정하므로 **소비자 하한은 2.2+**다(전이 `kotlin-stdlib`까지 함께 내려야 하는 이유는 `.claude/rules/kotlin.md`).
