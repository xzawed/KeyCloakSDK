---
paths:
  - "java/**"
  - "harness/apps/java/**"
  - "harness/install/consume/java*"
---
<!-- doc-budget: max-bytes=7045 -->
<!-- 6965 → 7045 (2026-12-02, +80B). 규약 (1) — 증가분이 **다시 재는 판정**을 사 온다: Static analysis 줄의 ⚠️ 「without
     `clean` an up-to-date tree compiles nothing and passes」 가 공허한 초록을 알아보는 법이다(로그의 「Nothing to compile」).
     같은 커밋이 거짓 문장을 고친다 — 「`-Perrorprone test-compile` … fails on ERROR checks」 는 이미 컴파일된 트리에서
     거짓이었다(실측: core 에 결함을 심고 기본 compile 뒤 -Perrorprone compile → rc=0 · clean 을 붙이면 rc=1, 독립 리뷰 지목).
     초안 +146B → 압축 +80B. -->
<!-- 6869 → 6965 (2026-10-23, +96B). 규약 (1) — 증가분이 **태그 전에 다시 재는 잡**을 사 온다: 바뀐 문장이
     `ci.yml` 의 release-bundle(러너 Maven 으로 번들을 만들어 scripts/check-central-bundle.mjs 로 잰다)을
     가리킨다. 같은 문장이 거짓을 고친다 — 「Maven 3.9.x for building」 은 러너가 3.10.0 이 된 뒤(이미지
     20261004) CI·release 에 대해 거짓이었고, 그 차이로 v1.2.0·v1.2.1 이 Portal 에서 거부됐다. 초안 +118B →
     압축 +96B. -->
<!-- 6572 → 6869 (2026-10-09, +297B). 규약 (1) — 증가분이 **다시 재는 시험**을 사 온다: auth·JWKS 운송의 프로세스 풀
     함정 한 줄이 `ConnectionReuseTest`(다 읽지 않은 연결은 끊긴다 · 거부 60 번 뒤 빌린 연결 0 · 조용한 TLS 서버 앞 거부
     7–29 ms)를 가리킨다. 같은 커밋이 거짓 문장 하나를 고친다 — 「It is now 148/150」 은 실측 198/200 이다(auth 모듈
     `jacoco.xml` BRANCH missed=2 covered=198 — 미커버 둘은 여전히 다음 줄의 둘). 초안 +308B(검사 8b 의 300B 상한) →
     「connection pool」 을 「pool」 로 줄여 +297B. -->
<!-- 6274 → 6572 (2026-09-25, +298B). 규약 (1) — 증가분이 **다시 재는 테스트**를 사 온다: Nimbus 로컬 검증
     함정 한 줄이 `AuthClientInputBoundaryTest`(거부 케이스마다 요청 적중 0 까지 단언, #585)를 가리킨다.
     같은 커밋이 거짓 문장 하나를 고친다 — 「It is now 18/20」 은 실측 20/22 였다(auth 모듈 `jacoco.xml`
     의 BRANCH 카운터 missed=2 covered=20, 미커버 둘은 여전히 `ValidatedToken.from`·`stripTrailingSlashes`).
     수를 지우지 않고 고친 것은 다음 문장의 「two branches」 가 그 차로 유도되기 때문이다(등록부 함정 (a)).
     문구는 독립 레그(Grok) 검토로 좁혔다 — 「caller/config」 는 과대(설정값은 아직 열림), `configuredScope`
     는 catch 가 아니라 사전 필터, `build()` catch 가 처방에서 빠져 있었다. 초안 +317B → 압축 +298B. -->
<!-- 6026 → 6274 (2026-09-06, +248B). 규약 (1) — 증가분이 전부 **다시 재는 명령**을 사 온다:
     (a) 단일 테스트 레시피가 `-am` 과 surefire 플래그 없이 실패했다(세 형태 다 실행해 확인),
     (b) `close()` 서술이 뒤집혀 있었다(구현은 admin 만 닫는다), (c) CI 잡 이름이 `invariant`
     가 아니라 `security-invariant` 이고 required 가 아니다, (d) admin-client 핀의 SSOT 는
     pom 이고 CLAUDE.md 표가 파생본이다.
     ⚠️ **두 번 압축했다** — 초안 +559B → 압축 +393B(검사 8b 가 300B 상한으로 막았다) →
     이력 서술 두 개를 커밋 메시지로 보내 +248B. 보낸 것은 「단일플라이트 패자 경로 테스트
     이후 18/20 이 됐다」와 「패치 버전 둘이 이 파일 안에서 갈렸다」로, **둘 다 git 이 소유한
     경위**다. 판정 방법은 하나도 지우지 않았다(그건 손실이지 교환이 아니다). -->
<!-- 5788 → 6026 (2026-09-03, +238B). 규약 (1) — 증가분이 **기계 검증을 사 온다**: 소비자 하한을
     21 → 17 로 내리면서 `scripts/check-jvm-bytecode-floor.mjs`(신규 가드)와 `check-docs.mjs` 의
     runtime 추출기 수정이 함께 들어왔고, 이 문단이 그 둘의 조준점을 가리킨다. 압축을 먼저 시도해
     한 문단으로 줄였으나(초기 +367B → +237B) 더 줄이면 「빌드 JDK ≠ 소비자 하한」이라는 판정
     자체가 사라져 다음 세션이 같은 실수를 반복한다. -->


# Java rules

## Toolchain

JDK 21 + Maven 3.9+ for **building** (CI/release use the runner's Maven; `ci.yml` `release-bundle` checks the Central bundle pre-tag); the **consumer floor is JDK 17** (`maven.compiler.release=17`, enforcer `[17,)`) — do not read the build JDK as the floor. CI runs 17·21·25 and `check-jvm-bytecode-floor.mjs` re-reads the class files (major ≤ 61). The harness shell does not source a profile, so specify the environment inline.

```bash
JAVA_HOME="${KCSDK_JDK21:?see \`node scripts/doctor.mjs java\`}" \
PATH="${KCSDK_TOOLS:-$HOME/tools}/apache-maven-3.9.9/bin:$PATH" mvn -f java/pom.xml <goal>
```

- Full build and verification: `mvn -f java/pom.xml verify` (includes the coverage gate 90/85 and the integration tests; needs Docker)
- Static analysis: `mvn -f java/pom.xml -Perrorprone clean test-compile` (Error Prone, JDK 21+; fails on ERROR checks; CI `static-analysis`) — ⚠️ without `clean` an up-to-date tree compiles nothing and passes
- Unit only: `mvn -f java/pom.xml test -DskipITs=true` · a single test: `-pl <module> -am -Dtest=<Class>#<method> -Dsurefire.failIfNoSpecifiedTests=false` (⚠️ **both extra flags are load-bearing** — `-pl` alone takes sibling `1.0.0-SNAPSHOT`s from `~/.m2` (absent: fails · **stale**: used silently), and `-am` alone dies on "no tests matching pattern" in the modules it pulled in)
- Checking the release artifacts locally: `mvn -f java/pom.xml -Prelease -DskipTests -DskipITs=true -Dgpg.skip=true package`
- The real release goes `v*` tag → `release.yml` (human approval gate).
- ⚠️ **Do not write the exact patch versions here** — measure them with `java -version` and `node scripts/doctor.mjs java`.
- ⚠️ **`jacoco:check` is bound to the `verify` phase, so `mvn test` never verifies the coverage gate at all.**
- ⚠️ **JaCoCo checks each module separately, so the repository total hides the module that is actually at risk.** `keycloak-sdk-auth` sat at **exactly 85.00% branches** (17 of 20, gate 85) while the four modules summed to a comfortable 93.9%. Read the per-module figure, not the sum.
- ⚠️ **The two branches still uncovered in that module are unreachable, not missing tests.** `ValidatedToken.from` guards `getAudience() == null`, which a real Nimbus `JWTClaimsSet` never returns, and `OidcMetadata.stripTrailingSlashes` guards an all-slash or empty server URL, which config validation rejects earlier. Both need a mock to reach. **Do not chase 100% here.**

## Gotchas

- ⚠️ **Stringifying a `char[]` secret unconditionally is a bare NPE on a public/PKCE client.** `getClientSecret()` is null on a public client. Only client-credentials and introspect throw `KeycloakConfigException` (Keycloak refuses those too); **refresh and logout send `client_id` — Keycloak allows them** (pinned by `AuthFlowIT`). **Every point that stringifies a `char[]` secret must be preceded by a null guard.**
- ⚠️ **admin-client and the Keycloak server are independent version tracks** — there is no admin-client numbered like the server line. `representation` fields can disagree with the server, so verify any field you depend on against a real server. The pin's SSOT is `java/pom.xml`; the root `CLAUDE.md` table is the `doc-guard`-checked copy. Kotlin reuses the same coordinate.
- ⚠️ **admin timeouts and resource cleanup.** `AdminClient` has to inject connect/read timeouts through `KeycloakBuilder.resteasyClient(...)` to stop an unbounded wait (not injecting = thread-exhaustion DoS). `KeycloakClient.close()` closes **admin only, and only if it was created** — `AuthClient` is not `AutoCloseable` (not closing admin = FD and connection-pool leak).
- ⚠️ **But injecting `resteasyClient(...)` bypasses the admin-client's `JacksonProvider` registration entirely.** That loses `NON_NULL` (null fields not sent) together with `FAIL_ON_UNKNOWN_PROPERTIES=false`, which breaks version skew in both directions — client ahead gives a 400 *Unrecognized field*, server ahead breaks deserialization. `buildTimeoutClient` registers `JacksonProvider` and `StreamMessageBodyReader` itself. **Keep `ClientBuilder.newBuilder()`** — switching to `createClientBuilder()` silently drops the connection pool from 50 to 10.
  - **Behavioural contract**: with `NON_NULL` on, a partial update cannot blank a field by setting it to null (an unset field is not sent, so the server treats it as unchanged) — this matches the official admin-client. To blank one, use an empty string or the dedicated API.
- ⚠️ **auth/JWKS share one process-wide pool** (`BoundedTransport`): only a body read to EOF returns its connection; every other exit aborts it with SO_TIMEOUT 0 — never close/`consume` the entity (HttpCore drains to EOF; JSSE's TLS 1.3 close waits a read). Pinned by `ConnectionReuseTest`.
- ⚠️ **jackson-databind is fixed through `dependencyManagement`** (the pin lives in `java/pom.xml`'s `dependencyManagement`, mirrored in `kotlin/build.gradle.kts` — ⚠️ **not** in the root `CLAUDE.md` table, which carries no jackson row and no `doc-guard` anchor for it; nothing cross-checks the two manifests). **Security invariant**: we never use our own `ObjectMapper` or default/polymorphic typing, and only deserialize trusted Keycloak responses into fixed POJOs — enabling default typing, registering a custom JAX-RS Jackson provider, and introducing polymorphic deserialization of untrusted JSON are **all forbidden**, and `scripts/test/test-jackson-invariant.sh` blocks them inside the required `doc-facts` job.
- ⚠️ **`jwksMinRefetch` must stay below the cache TTL (`JWKS_MAX_AGE_SECONDS`)** — above it, `JWKSourceBuilder.build()` throws, and letting that foreign exception escape through the public API is a §4 violation. Convert it at the boundary to `KeycloakConfigException`. ⚠️ **A JWKS rate-limit test must always include a control case (interval 0, or a rebuilt validator)** — the cache alone makes it pass, so the test stays green even after a line of the hardening is deleted.
- ⚠️ **Nimbus rejects bad input locally** (value-type constructors: IAE · `AuthenticationRequest.Builder.build()`: ISE) — neither may escape (§4). Wrap call-site strings in `AuthClient.requestValue`, keep the `build()` catch, take scopes from `configuredScope` (`AuthClientInputBoundaryTest`); config values: still open.
- **admin owns its token** — `AdminClient(KeycloakConfig)` uses the admin-client's built-in client-credentials, and the `TokenProvider`-based constructor was removed because of a RESTEasy filter clash. admin does not know about auth directly (§4).
- **No Java OIDC library is itself OIDF-certified** — if certification is needed, certify the finished product with the OIDF separately.
- **The `release` profile's `maven-javadoc-plugin` needs `<doclint>none</doclint>`** — doclint is strict by default on Java 17+, so a documentation warning alone fails the `-javadoc.jar` build.
