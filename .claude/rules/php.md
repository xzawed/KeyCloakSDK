---
paths:
  - "php/**"
  - "harness/apps/php/**"
  - "harness/install/consume/php*"
  - ".github/workflows/php-*.yml"
---
<!-- doc-budget: max-bytes=7686 -->
<!-- 7388 → 7686 (2026-10-02, 이 PR 합계 +298B = 아래 +288B 에 +10B). 규약 (1) — 교환이다. 지운 거짓 문장: 「A hand-built
     `ClientException` lacks those frames; `AdminFacadeErrorLeakTest` drives the real stack」 — 그 테스트의 전송 실패 두 칸은 가짜
     핸들러가 만든 `ConnectException` 이라 Guzzle 의 진짜 메시지(요청 URL 을 쿼리째 인용한다)를 못 봤다. 실측: 진짜 curl·stream
     핸들러를 붙이자 검색어·username 이 원인 메시지·`(string)`·`var_dump`·`print_r` 에 찍혔다(8 칸 32 건). 바꾼 문장은 가짜
     전부(손으로 만든 예외·가짜 핸들러)가 놓치는 둘을 적고, 같은 테스트가 이제 진짜 핸들러를 붙인다
     (`testRealTransportFailureCauseKeepsTheUrlButNotItsQuery`). -->
<!-- 7388 → 7676 (2026-10-02, +288B). 규약 (1) — 교환이다. 지운 거짓 문장: 「This portable install has no coverage
     driver (`php -m | grep -ciE 'xdebug|pcov'` → 0)」 — 같은 명령이 오늘 2 를 낸다(Xdebug 가 들어왔고 php.ini 가
     `xdebug.mode=off`). 머신 상태를 단언하던 줄을 그 상태를 **다시 재는 명령**으로 바꿨다. 더한 것: ErrorTranslation
     이 원본 대신 `SanitizedCause` 를 다는 이유 한 절과, 그것을 기계 검증하는 테스트 이름(손으로 만든 예외는 그 누출을
     못 본다 — 실측: 수정 전 ErrorTranslationTest·FacadeDumpTest 의 admin 뿌리는 초록인데 실제 스택에서 client secret·
     Bearer 가 var_dump 에 찍혔다). -->
<!-- 7155 → 7388 (2026-09-22). 규약 (1) — **세션이 못 보는 경고**를 보는 자리로 옮긴다.
     Windows 체크아웃에서 포매터가 **깨끗한 트리 전체**를 지적한다(출처: `.claude/rules/ci.md` 의 「Local ↔ CI divergence」 절
     가 go·node·php 셋을 같은 문장으로 적는다. 오늘 다시 잰 것은 go 뿐이다 — `gofmt -l go` → 29
     파일. php 는 로컬에 커버리지 드라이버·vendor 가 없어 재측정하지 않았고, 그래서 이 줄은
     ci.md 를 출처로 단다). 그 설명이 있던 파일의 `paths:` 는
     `.github/**`·`scripts/**`·`harness/**`·`DEPLOY.md` 라 **이 언어 디렉터리에서는 로드되지
     않는다** — 즉 증상을 만나는 세션은 그 문장을 영원히 못 본다. 한 줄만 이리로 온다(교차언어
     판본은 ci.md 가 계속 소유한다). -->

# PHP rules

## Toolchain

Portable PHP 8.3 + Composer (not committed) in `php`, not `php-8.3`. ⚠️ **Never write the patch version here** — ask `php -v` and `node scripts/doctor.mjs php`.

```bash
export KCSDK_PHP="${KCSDK_PHP:-${KCSDK_TOOLS:-$HOME/tools}/php}"
export PATH="$KCSDK_PHP:$PATH" OPENSSL_CONF="${KCSDK_OPENSSL_CNF:-$KCSDK_PHP/extras/ssl/openssl.cnf}"
cd php && composer install
cd php && vendor/bin/phpunit --testsuite unit          # no Docker
cd php && vendor/bin/phpunit --testsuite integration   # needs Docker (docker CLI shell-out, KC 26.6)
cd php && vendor/bin/phpstan analyse                   # level max + strict-rules
cd php && vendor/bin/php-cs-fixer fix --dry-run --allow-risky=yes
```

- ⚠️ **On Windows `php-cs-fixer --dry-run` names the whole clean tree** — CRLF from `core.autocrlf`, not formatting; blobs stay LF, so CI never sees it. Normalise only what you changed to LF and re-check those.
- A single test: `vendor/bin/phpunit --filter <TestName> tests/Unit/<Path>Test.php`
- ⚠️ `OPENSSL_CONF` is required for local RSA key generation (`JwtValidatorTest`) — without it, key generation fails.
- ⚠️ **Ask for a coverage driver first**: `php -m | grep -ciE 'xdebug|pcov'` (0 = none). CI gates logic lines ≥90 with PCOV; with Xdebug run `XDEBUG_MODE=coverage vendor/bin/phpunit --testsuite unit --coverage-clover <file>`.
- ⚠️ **The integration tests shell out to the docker CLI rather than using Testcontainers** (Windows-native PHP has no `unix://` support). The integration testsuite in `phpunit.xml` has to state `suffix="IT.php"` — leave it out and the default pattern `*Test.php` makes the ITs **skip silently**.

## Publishing (the mirror-repository path)

⚠️ **Packagist publishing goes through a mirror repository rather than a webhook — a webhook cannot work here at all.** Composer's VCS driver reads only the composer.json at the **root** of a repository and offers no way to nominate a subdirectory as the package root, and this monorepo has no composer.json at its root. So the split job in `php-release.yml` pushes the `php/` subtree to the read-only mirror `xzawed/keycloak-sdk-php`, and **what Packagist sees is that mirror** (the package name still comes from the `php/composer.json` that travels with it, so it stays `xzawed/keycloak-sdk`).

- Mirror tags have to be **unprefixed `vX.Y.Z`** (Composer cannot parse `php-vX.Y.Z`). The mirror's `main` is force-pushed on every release, but **tags are never force-pushed** — a duplicate has to fail the push so that a human notices the burned version.
- ⚠️ **An unset `PHP_SPLIT_TOKEN` is fail-closed** (neither the mirror push nor the GitHub Release happens). The value is a fine-grained PAT with Contents write on the mirror.
- ⚠️ **`release-readiness.sh` checks the mirror (`git ls-remote`) and Packagist (p2) over the network** and reports php green when both answer; `ℹ️ 수동 확인` means the *lookup* failed, not that no API exists (`test-release-readiness.sh` pins this). [DEPLOY.md §2-D](../../DEPLOY.md).

## Library gotchas

- ⚠️ **fschmtt's `Users::create()` returns void** — look the created id up afterwards with `findIdByUsername()`. For `Clients` and `Realms` it is not `create` but `import` (the id/realm has to be pre-set on the representation). fschmtt does not translate Guzzle exceptions, so `ErrorTranslation` has to absorb the base `RequestException` (TLS failures and the like) as well as 404/409/403 — and attach `SanitizedCause::of($e)`, never the original, whose trace args hold the grant's `client_secret`, the `Bearer` and the sent representation. Fakes miss those frames and Guzzle's query-quoting messages; `AdminFacadeErrorLeakTest` drives the real stack.
- **The facade's `update()` returns void on all five resources (§4) and sends only the PUT** — fschmtt's clients/realms `update()` re-GET by the body's id/name, unencoded, so those go through `RefetchlessUpdates`. `Users::all()` hits the same endpoint as `search()`, so it is not exposed.
- ⚠️ **`roles.update` does not delegate to fschmtt — it goes through `Keycloak::resource(RenamableRoles::class)`.** fschmtt's `Roles::update(string $realm, Role $role)` takes no name argument and builds the path from `$role->getName()`, so path and body come from one value and **a rename cannot be expressed**: measured, the PUT goes to `/roles/{new name}` and the current name appears nowhere in the request. `RenamableRoles` re-issues the same `Command` with the path and body kept apart, which reuses fschmtt's token, HTTP client and serializer — a raw Guzzle PUT would need a bearer that is locked inside fschmtt, and minting a fresh one breaks the §4 token-cache invariant (`RolesRenameTest` asserts the grant count stays 1).
  - ⚠️ **That path stands on `CommandExecutor`, which fschmtt marks `@internal`** — what makes it safe is the **exact pin** in `composer.json`, nothing else. `RolesRenameTest` drives the real stack, so it is the drift guard when that pin moves.
  - ⚠️ **Do not copy the sister Go SDK's assertion placement.** Both languages have the same hazard but break in opposite directions: gocloak puts the `name` argument on the path, so there the path always agrees and the **body** assertion is load-bearing; fschmtt derives the path from the body, so here the **path** assertion is. Measured both ways — with the merge restored and the path assertion alone neutralised, the PHP test still passes.
- ⚠️ **league/stevenmaguire's `pkceMethod` constructor option is a no-op** (it is recomputed internally and ignored) — override `PkceKeycloakProvider::getPkceMethod()`. `exchangeCode()` is stateless, so it does not verify the OAuth `state` (the caller's responsibility — isomorphic with Node, Go and C#).
- ⚠️ **`getAuthorizationUrl(['nonce' => $n])`, by contrast, is a passthrough** — do not assume it falls into the same category as `pkceMethod`. `createAuthorizationRequest()` **always** builds a nonce and puts it in the URL, and **only when a nonce is passed** does `exchangeCode(..., ?string $expectedNonce = null)` fully validate the id_token and then compare the nonce.
- ⚠️ **firebase/php-jwt's `&$headers` out-parameter cannot gate the alg** — `JWT::decode` fills it, and decode already takes the key (`JwtHeadersOutParamTest`), so **base64url-decode the raw token's first segment yourself** and gate the alg up front. The built-in `CachedKeySet` is not used because of a rate-limit bug (#543); we have our own `JwksStore`. The `\TypeError` thrown by a malicious JWKS modulus is a subclass of `\Error`, so `\Exception` does not catch it — `catch(\Throwable)` is required.
- ⚠️ **No `ext-curl` → `StreamHandler`**: `TokenResponseCapTest` runs both (`useTransport`). Body reads stop on `''` — `eof()` alone spins.
- ⚠️ **`JwksStore`'s rate limit is per-instance memory state** — in a long-lived worker (Swoole, RoadRunner) it holds across requests, but classic PHP-FPM builds a new store per request, so the protection only holds within a single request. **Do not oversell a limit that depends on the deployment model.**
- **Secret memory hygiene is impossible at the language level** — there is no erasable type, so `clientSecret` is always a `string` and masking is only defence in depth.
- **`jumbojett/openid-connect-php` was rejected** — it takes ownership of the session superglobals and of the `header()` redirect, which conflicts with a deterministic facade. Hence the `league/oauth2-client` + Keycloak provider combination.
