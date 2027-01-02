<!-- doc-budget: max-bytes=11619 -->
<!-- 11830 → 11619 (2027-01-01). **인하**다 — curve25519-dalek 4.1.4 가 RUSTSEC-2026-0620 을 고쳐 그 예외를 지웠다. 남은 둘의 해제 조건은 판을 지정한 명령으로 고쳤다(`cargo tree -i rsa` 는 두 판이 트리에 있어 모호하다는 오류로 끝난다). 지운 거짓: 「the SDK only verifies signatures with public keys」 — private_key_jwt 는 서명한다(ring). -->
<!-- 11565 → 11830 (2027-01-01, +265B). 규약 (1) — 교환: 「Four documented scope exceptions」가 Ruby 의 simplecov 권고 셋으로
     거짓이 되어 「Five」로 바꾸고, 목록과 다시 재는 명령을 가진 `ruby/.bundler-audit.yml` 을 가리킨다. -->
<!-- 11301 → 11565 (2026-12-01, +264B). 규약 (1) — 교환: 「Three documented scope exceptions」가 cargo audit 의 세 번째
     Rust 예외(RUSTSEC-2026-0620)로 거짓이 되어 「Four」로 바꾸고, 새 항목에 다시 재는 명령
     (`cargo tree -i curve25519-dalek@4.1.3`)을 둔다 — 그 명령이 비면 예외를 지운다. -->
<!-- 11282 → 11301 (2026-11-17, +19B). 규약 (1) — 교환: 「nonce 를 생략하면 아홉 모두 id_token 검증을 건너뛴다」가
     거짓이다. Node 는 nonce 를 실은 id_token 의 교환을 거부한다. -->
<!-- 11211 → 11282 (2026-10-29, +71B). 규약 (1) — 교환: 「eight languages refetch only on an unresolved key id」 가 JWKS
     키 집합 300 초 수명(판정 2026-10-29 — 가드 1h) 뒤로 무조건 문장으로는 거짓이 되어 고쳤다. -->

<!-- 10916 → 11211 (2026-10-27). 규약 (1) — 「Two documented scope exceptions」가 cargo audit 의 두 번째
     Rust 예외(RUSTSEC-2026-0387)로 거짓이 되어 「Three」로 바꾸고, 새 항목에 그 주장을 다시 재는 명령
     (`cargo tree -i crypto-bigint`)을 둔다 — 그 명령이 고친 판을 보이면 예외를 지운다. -->
<!-- 10907 → 10916 (2026-09-26). 규약 (1) — README.md 와 같은 교환이다. 함대가 세 갈래로
     갈려 두 갈래 요약 문장이 거짓이 되고, 새 문장의 버전 집합은 `test-publication-claims.sh`
     축 2 가 SSOT 와 대조한다. 같은 커밋이 Go 태그 괄호의 버전 리터럴을 `go/v*` 로 바꿔
     릴리스마다 낡는 사본 하나를 지웠다. -->
# Security Policy

## Reporting a Vulnerability

**Please do not open a public issue for security vulnerabilities.**

Report suspected vulnerabilities privately through GitHub's
[Private Vulnerability Reporting](https://github.com/xzawed/KeyCloakSDK/security/advisories/new)
(the **Security → Advisories → Report a vulnerability** button on this repository).
This keeps the report confidential until a fix is available and lets us
coordinate a disclosure with you.

When reporting, please include:

- The affected language SDK(s) (Java, Python, Node, Go, C#/.NET, PHP, Rust, Ruby, Kotlin) and version/commit.
- A description of the issue and its impact.
- Reproduction steps or a proof of concept, if possible.

We aim to acknowledge reports within a few business days and will keep you
informed of progress toward a fix.

## Scope

This project is a multi-language SDK for Keycloak covering authentication
(OIDC/OAuth2) and the Admin REST API. Security-relevant areas include, but are
not limited to:

- **JWT validation** — algorithm pinning, `iss`/`aud`/`exp`/`nbf`/`typ` enforcement,
  DoS-safe JWKS refetch (a key set lives 300 seconds on all nine; before that,
  refetch is rate-limited on all nine and eight languages refetch only on an
  unresolved key id — .NET also refetches on a bad signature, bounded by the
  same interval). All nine implement hardened, self-verified validation.
- **OIDC flows** — PKCE (S256) on all nine. nonce/`id_token` replay protection
  on all nine: the authorization request always issues a nonce and `exchange*`
  fully validates the `id_token` (signature · `iss` · `aud` · `azp` · `typ` · `exp`) against it
  when the caller passes that nonce back. The exchange-side argument is
  optional on all nine — omit it and eight skip the id_token check; Node fails
  the exchange when the id_token carries a nonce. State is returned to the caller on all nine (the SDK is
  stateless; the caller compares it).
- **Secret handling** — client-secret and token masking in the default string /
  debug representation of every value type, on all nine languages. Some
  languages additionally mask named dump APIs (PHP `var_dump`/`print_r` via
  `__debugInfo`, Go `%#v` via `GoStringer`, Ruby `pp` via `pretty_print`).
  ⚠️ **This is defence in depth against accidental logging, not a
  confidentiality boundary.** The raw value is still reachable through public
  fields/getters, reflection, and language dump paths that offer no library-side
  hook — measured examples: Python `dataclasses.asdict`, Node object spread
  (`{...tokenSet}`), .NET Serilog destructuring (`{@TokenSet}`), PHP
  `var_export`, Java/Kotlin Jackson or Gson serialization of getters. Masked
  JSON hooks are **dump-only**: they must not be used as round-trip
  serialization, because they persist `***`.
- **Transport** — TLS verification on by default, timeouts, SSRF hardening (no
  automatic redirect following where applicable).

Issues in Keycloak itself (the server) should be reported to the
[Keycloak project](https://www.keycloak.org/), not here.

## Supported Versions

All nine SDKs have shipped a stable release to a public registry — PHP
(Packagist), Python (PyPI), .NET (NuGet), Rust (crates.io), Ruby (RubyGems),
Node (npm), Java · Kotlin (Maven Central) and Go (the Go module
proxy — for Go the git tag *is* the version, so the `go/v*` tag is the
release).
⚠️ **The numbers differ, because a language moves only when something consumer-visible changed in it** — PHP `1.8.0`, Ruby `1.7.0`, Java · Go `1.5.0`, Rust `1.4.0`, Python · .NET · Node · Kotlin `1.3.0`. They reached 1.0 together by earning the same guarantee; alignment was never a policy.
**The newest released version of each language is the supported one** and the
only one that receives fixes; anything older, including every `0.x` release and
the release candidates, stays on its registry but is **not** supported. Each
release is human-gated, see [DEPLOY.md](DEPLOY.md).

What `1.0` means here:

- **A breaking change to the public API requires a major bump — and CI enforces
  it.** Every lane diffs its public API against the **previously published**
  artifact on each build (`japicmp` for Java and Kotlin, `cargo-semver-checks`,
  `griffe`, `gorelease`, .NET Package Validation, `php-semver-checker`,
  `api-extractor` for Node, `yard diff` for Ruby).
- ⚠️ **The gates compare the API _surface_, so they do not see every break.**
  A change that leaves the surface identical but alters behaviour is invisible
  to them — of that class, only the aligned security defaults are separately
  guarded. Two lanes are also narrower than their siblings: **Ruby** catches a
  removed public object but not a changed signature (no equivalent tool exists
  in that ecosystem), and **Node** compares the emitted type surface as text, so
  adding a *required* field to an input interface passes. Review covers those
  two cases, not machinery. **Read the release notes before upgrading.**
- **Only the newest released version of each language SDK receives security
  fixes.** There are no long-term-support lines, and older releases — every
  `0.x` and every release candidate — are not backported to.
- A security fix ships as a new release of the affected SDK plus a
  [GitHub Security Advisory](https://github.com/xzawed/KeyCloakSDK/security/advisories)
  on this repository.

**Each of the nine languages versions independently.** They share a design
contract, not a version number, and they release under separate tag prefixes
(`v*` Java · `py-v*` · `node-v*` · `go/v*` · `dotnet-v*` · `php-v*` · `rust-v*` ·
`ruby-v*` · `kotlin-v*`). A security fix is released for a language **as soon as
it is ready for that language and does not wait for the other eight.**
Cross-language isomorphism is a design goal; it is never a reason to hold a
vulnerability fix. Expect the nine version numbers to diverge after any such fix.

**Keycloak server versions.** Integration tests run against **Keycloak 26.6**.
All nine languages pin the same image tag — `quay.io/keycloak/keycloak:26.6` —
so there is no per-language branch here; the tag is a floating minor, so the
patch level a run actually pulls is whatever `26.6` resolved to that day
(see [docs/reference/compatibility.md](docs/reference/compatibility.md#compatibility)).
That is the only server range verified. Other server versions may work but are untested — do not read
this as a claim about 25.x or 27.x.

## Dependency Security

Every language SDK has a dependency-vulnerability gate in CI, and it is a **hard
gate**: a known-vulnerable dependency fails the build rather than being reported
and ignored.

| Language | Tool | Job / step |
|---|---|---|
| Java | OSV.dev batch query over the resolved runtime tree (`mvn dependency:list -DincludeScope=runtime`) | `dependency-audit` in [`ci.yml`](.github/workflows/ci.yml) |
| Kotlin | OSV.dev batch query over the resolved `runtimeClasspath` | `dependency-audit` in [`kotlin-ci.yml`](.github/workflows/kotlin-ci.yml) |
| Go | `govulncheck` (vuln.go.dev — reachable-symbol analysis, covers the standard library too) | `vulncheck` in [`go-ci.yml`](.github/workflows/go-ci.yml) |
| Python | `pip-audit` over `pip freeze --exclude-editable` | `test` job in [`python-ci.yml`](.github/workflows/python-ci.yml) |
| Node | `npm audit --audit-level=high --omit=dev` | `build` job in [`node-ci.yml`](.github/workflows/node-ci.yml) |
| C#/.NET | `dotnet list package --vulnerable --include-transitive` on the shipped SDK project | `build-test` job in [`dotnet-ci.yml`](.github/workflows/dotnet-ci.yml) |
| PHP | `composer audit` | `build-test` job in [`php-ci.yml`](.github/workflows/php-ci.yml) |
| Rust | `cargo audit` | `audit` job in [`rust-ci.yml`](.github/workflows/rust-ci.yml) |
| Ruby | `bundler-audit check --update` | `build-test` job in [`ruby-ci.yml`](.github/workflows/ruby-ci.yml) |

Java and Kotlin query [OSV.dev](https://osv.dev) rather than running OWASP
dependency-check: dependency-check needs an NVD API key to fetch CVE data at a
usable rate, and this repository holds no such key, so such a job would fail for
environmental reasons on every run and become noise instead of signal.
(⚠️ This used to read "holds no Actions secrets", which is false — the repository
holds release/publish credentials and a Codecov upload token. Re-measure with
`gh secret list`; the argument above stands only on the *absence of an NVD key*,
so adding one is the condition that reopens this choice.)
Both OSV jobs are **fail-closed** — an empty coordinate list, or a response whose
length does not match the query, fails the job instead of reporting "no
vulnerabilities found".

Four documented scope exceptions:

- Rust ignores `RUSTSEC-2023-0071` (`rsa` 0.9 Marvin timing): it leaks
  through private-key operations, and the SDK uses that crate only to verify
  signatures (`private_key_jwt` signs with `ring`). It goes once 0.9 leaves the
  tree (`cargo tree -i rsa@0.9`).
- Rust ignores `RUSTSEC-2026-0387` (`crypto-bigint` 0.5 timing, via `p256`/`p384`):
  the SDK uses those crates only to verify signatures — no signing (that is
  `ring`), key generation or ECDH — so no secret integer reaches it. It goes
  once 0.5 leaves the tree (`cargo tree -i crypto-bigint@0.5`).
- Ruby ignores three advisories in `simplecov` 1.2, a test-only tool whose fix
  needs Ruby 3.3 while the SDK supports 3.2: none of the affected commands is
  used. The list and the command that re-checks it are in
  [`.bundler-audit.yml`](ruby/.bundler-audit.yml).
- .NET audits the shipped SDK project only, so test-only dependencies (for
  example WireMock's transitive tree) are deliberately out of scope.

[Dependabot](.github/dependabot.yml) additionally raises weekly update PRs for
all nine package ecosystems plus GitHub Actions.

**Workflow supply chain.** Every third-party GitHub Action used by this
repository is pinned to a full 40-character commit SHA (with the human-readable
ref in a trailing comment), so a moved or re-pointed tag cannot change what runs
in CI or in a release.

## Compromised or bad release

Publishing is irreversible per `(coordinate, version)` on every registry this
project targets — **no registry lets you re-publish the same version with
different bytes.** If a published release turns out to be compromised, to leak a
secret, or to be dangerously broken, the response is always:

1. publish a **fixed version** of that language SDK,
2. file a **GitHub Security Advisory** on this repository, and
3. apply the registry's own withdrawal mechanism, where one exists.

What each registry actually allows — the withdrawal mechanism, the exact command,
and **what it does not achieve** — is the four-column table in
[DEPLOY.md §6](DEPLOY.md). That table is the single owner; this section states the
policy and does not restate it. The short version: Maven Central and a cached Go
module cannot be withdrawn at all, so a fixed version is the only remedy there.

⚠️ **Have the registry account credentials ready before the first release.**
Yank / deprecate / unlist is generally an interactive, account-authenticated
action (a web UI or a logged-in CLI session), not something the CI publishing
credential can perform — and Python, Node and Ruby publish over OIDC, so there is
no long-lived token to fall back on at all. The account logins and their 2FA
recovery codes must be in place **before** the first publication, not improvised
during an incident.

To verify a download, see [verifying-releases.md](docs/guides/verifying-releases.md).
