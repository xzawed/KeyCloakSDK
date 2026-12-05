# Deployment Guide (DEPLOY)
<!-- doc-budget: max-bytes=74603 -->
<!-- 74310 → 74603 (2026-11-30, +293B · check-docs 가 잰 적재): 래칫 조건 (1) — §4 1단계의 거짓 문장을 교환했다. `changelog.mjs release` 가 「수동 범프 언어라면」 조건 아래 있어 자동 범프 언어(go · php · dotnet · java)는 그 항목을 통째로 건너뛸 수 있었다 — 모든 릴리스가 돈다. 증가분은 그 단계를 기계로 다시 재는 명령 둘(맨 `changelog.mjs published` — doc-facts · `published <lang>=<ver>` — 태그 자리)과 5단계가 인용하는 Go 태그 줄(test-release-trigger.sh 가 인쇄 줄의 꼴과 대조)이다. 5단계의 늦은 조각 복구 구절은 상한 300 안에 들지 않아 실패 메시지에만 둔다. -->
<!-- 74295 → 74310 (2026-11-30): 래칫 조건 (1) — §4 1단계의 복구 명령을 교환했다(+15B). 옛 `git checkout -- CHANGELOG.md changelog.d/` 는 추적 조각이 0 이면 pathspec 오류로 실패하고 루트도 못 되살리는 거짓이었다. 새 명령은 `test-deploy-md.sh` 가 문서에서 글자 그대로 뽑아 일회용 저장소에서 실행한다. -->
<!-- 74002 → 74295 (2026-11-29): 사용자 결정(2026-11-24)으로 이 문서가 조각 안내를 맡는다 — §4 1단계의 마지막 문장을 `changelog.mjs release` 절차로 바꿨다(+293B). -->
<!-- 73940 → 74002 (2026-11-14): 래칫 조건 (1) — §9 PHP 게시 확인의 눈 확인 둘(미러 태그 · Packagist 페이지)을
     `check-php-mirror.sh <X.Y.Z>` 로 바꾸고 그 출력을 읽는 법(`ℹ️` 는 exit 0 이다)을 적었다. 같은 변경이 거짓 넷을
     지웠다 — §5 「green = 레지스트리 URL 2xx 아님」 · 「Go 만 ℹ️ 가 아니다」 두 자리 · §2-D 의 없는 「§0 Step 0 rehearsal」. -->
<!-- 76133 → 73940 (2026-10-28, 둘째 회차): §1 · §4 · §5 의 이력 산문과 사본을 덜었다 — 「used to be · now」 경위,
     증명 실행 괄호, PR 번호 목록, 날짜 붙은 측정 문장, §4 step 4 와 §7 이 같이 하던 설명. 거짓 셋을 고쳤다: §4 step 1 의
     「npm lockfile 드리프트는 아무것도 안 잡는다」(지금은 `scripts/check-versions.mjs` 가 잡는다) · §5 가 가리키던 §0 의
     옛 절 이름 · §5 ↔ §7 의 순환 포인터. 원문과 옛 예산 기록 주석은 `git show 7a4763a:DEPLOY.md`. 검사 8e 가 이 인하를 강제했다. -->


All nine language SDKs have a **tag-driven release CI** wired up, and every one of them has published at least once. ⚠️ **This document deliberately does not state what is live right now.** That is a fact with three independent axes — how many languages, on which channel, at which version — and a snapshot pasted here rots on all three while reading correct on one. The authority is `scripts/lib/deploy-facts.sh`, and the way to ask is `./scripts/release-readiness.sh --version <X.Y.Z>` (§0). What this file owns is the **procedure**: which tag, which manifest, which secret, which gate — plus the first tag each language spent (§7). Actual deployment is human-gated: it is triggered by a tag, which a human pushes or `dispatch-release.yml` cuts after a human merges a release PR (§1), and the prerequisites below (accounts, keys, tokens) can only be performed by the repository owner.

> ⚠️ Deployment is irreversible (you cannot re-publish the same coordinate/version). Verify your artifacts first with a dry-run (at the end of each section), and read §6 **before** you need it — what "irreversible" costs you differs enormously per registry.
>
> ✅ **Pre-check before real deployment**: the install-&-operate verification harness in [`harness/install/`](harness/install/README.md) installs each SDK **from a local registry, as if it were a published package**, and verifies that it actually works (quickstart + conformance + security) against a real Keycloak. `cd harness/install && ./install-verify.sh <lang>`. Passing it for a language is a useful pre-check of the install path before you push that language's tag.
>
> ⚠️ **What that harness does not prove.** It swaps only the *dependency-resolution source* — a local Verdaccio / pypiserver / BaGetter / Satis / staged `.m2` / file `GOPROXY` — for the real one. Every failure mode that is unique to a **public** registry is therefore outside its reach: PyPI, npm and RubyGems OIDC trusted publishing; GPG signing and Central Portal staging; Packagist's view of the repository; crates.io name ownership; npm provenance attestation; Go module-proxy immutability. It is **not** "isomorphic to real deployment", and passing it is not a release gate. (A real failure mode it *did* catch: a Kotlin jar built without `languageVersion`/`apiVersion` = 2.2 is unreadable by a 2.2 consumer — [`.claude/rules/kotlin.md`](.claude/rules/kotlin.md). **That fix then passed the harness**: run `30676364773` finished `install-all: success` with all nine rows ✓ in `INSTALL-MATRIX.md` (Kotlin included, conformance 26/26 · security 9/9). A green matrix is still only evidence about the *install path*.)
>
> 🛠️ **Helper scripts**: the tables and commands in this document come from `scripts/lib/deploy-facts.sh` (single source of truth). Rather than scanning the tables yourself, use the two helpers below to check status and obtain the commands.
> - `./scripts/release-readiness.sh [--version <X.Y.Z>] [lang ...]` — reports each language's secret/registry/tag readiness read-only (no values exposed; with no arguments, all nine). ⚠️ **Pass `--version` for anything after a language's first publish.** Without it the tool asks "has this language ever been published?", and now that all nine have, both of its short-circuits are permanently true and every row reports only `ℹ️ 태그 이미 존재` — the secret verdict is never reached. With `--version` it checks that exact tag and skips the "already published" short-circuit, so you get the real answer for the release you are about to cut.
> - `./scripts/release-trigger.sh <lang> <version>` — **only prints** the version-bump guidance + dry-run command + exact tag push command (human-gate — it never runs `git tag`/`push` itself).

---

## §0. Overview + Readiness Matrix

Rows are in the recommended deployment order explained below.

| Language | Registry | Auth | Tag | Version bump | Secrets (count) | Install after release |
|---|---|---|---|---|---|---|
| **Python** | PyPI | OIDC | `py-v*` | `python/pyproject.toml` `[project].version` | 0 (OIDC) | `pip install keycloak-sdk` |
| **.NET** | NuGet | api-token | `dotnet-v*` | none (tag injected via `-p:Version`) | 1 (`NUGET_API_KEY` · **hard-fails if unset**) | `dotnet add package Xzawed.Keycloak.Sdk` |
| **Ruby** | RubyGems | OIDC | `ruby-v*` | `ruby/lib/keycloak_sdk/version.rb` `VERSION` | 0 (OIDC + `release` environment) | `gem install keycloak-sdk` |
| **Node** | npm | OIDC | `node-v*` | `node/package.json` `version` | 0 (OIDC + provenance) | `npm install @xzawed/keycloak-sdk` |
| **Rust** | crates.io | api-token | `rust-v*` | `rust/Cargo.toml` `[package].version` | 1 (`CARGO_REGISTRY_TOKEN` · hard-fails if unset) | `cargo add keycloak-sdk` |
| **Java** | Maven Central | maven-gpg | `v*` | automatic (versions-maven-plugin, tag value injected) | 4 (GPG 2 + Portal token 2 · **all four checked, hard-fails if any is unset**) | `io.github.xzawed:keycloak-sdk` |
| **Kotlin** | Maven Central | maven-gpg | `kotlin-v*` | `kotlin/build.gradle.kts` `version` (manual) | 4 (vanniktech names · **all four checked, hard-fails if any is unset**) | `io.github.xzawed:keycloak-sdk-kotlin` |
| **Go** | Go module proxy (proxy.golang.org) | none | `go/v*` | none (tag = SSOT) | 0 | `go get github.com/xzawed/KeyCloakSDK/go@vX.Y.Z` |
| **PHP** | Packagist — **via the mirror repository `xzawed/keycloak-sdk-php`** | split-token | `php-v*` | none (tag = SSOT) | 1 (`PHP_SPLIT_TOKEN` · **hard-fails if unset**) | `composer require xzawed/keycloak-sdk` |

> ⚠️ **PHP does not publish from this repository, and it never could.** `php-release.yml` runs `git subtree split --prefix=php` into the mirror **`xzawed/keycloak-sdk-php`**. That setup is done (`php-v0.1.0-rc.1` populated the mirror; Packagist is registered). Why a webhook was never possible, and the one-time steps: §2-D.

**Recommended deployment order — ordered by recoverability, not by how easy the auth setup is**:

```
python → dotnet → ruby → node → rust → java → kotlin → go → php
```

### Why that order

The first publish of a coordinate is irreversible everywhere, so the axis that actually matters is "if this version turns out to be broken, what can I do about it?" (§6 has the per-registry detail):

1. **python · dotnet · ruby · node · rust** — the registry supports yank / unlist / deprecate, so a bad version can at least be pulled out of resolution.
2. **java · kotlin** — Maven Central is immutable once released, but the Central Portal puts a human staging step in front of it: a bad upload can be dropped *before* it is published, at zero cost.
3. **go** — nothing to set up, and the weakest recovery of all nine. Once `proxy.golang.org` has cached the version it is immutable and there is no yank; the only remedy is a `retract` directive in a *later* release.
4. **php** — recovery was the *best* of the nine while Packagist registration was still pending (§2-D), which is why it moved to the front rather than the back. The mirror **is** now registered, so PHP has joined group 1: withdrawal is a tag delete on the mirror plus a Packagist update.

### Before a tag — pre-flight, and what counts as proof

Tier-1 pre-flight (no public registry): run the language's §3 dry-run. `./scripts/release-trigger.sh <lang> <ver>` prints the command. `cargo publish --dry-run --locked` is the only dry-run of the nine that is actually registry-equivalent (it packages *and* compiles the packaged tree). Name-collision checks belong in §5, not in a snapshot of who was unregistered on a given day.

⚠️ **A mechanism is proven by the run that exercised *it*, not by the registry showing a version** — npm had published on a temporary token while its OIDC path was still unproven, and only `0.1.0` separated the two. Before writing that something is proven, name the run and the line in its log. Every publish path of the nine has been proven that way; the per-registry evidence (run ids, transparency-log entries, outside-the-pipeline installs) is in `git show eeea378:DEPLOY.md`.

**Check the current status**: `./scripts/release-readiness.sh --version <X.Y.Z>` (with no language argument it reports all nine at once, in this order). Now that every language has published, drop `--version` only when you genuinely mean "has this ever been published?" — see the caveat at the top of this file.

---

## §1. Common Principles

- **Tag-driven**: all nine release workflows are triggered only by pushing a tag in a specific format (the "Tag" column of the §0 table).
- **`needs:` gate**: nothing publishes unless the tagged commit's checks are green. All **nine** release workflows run their **integration suite against a real Keycloak** in a dedicated `integration` job that the publishing job (`release` · `publish` · PHP's `split`) lists in `needs:`, so a tag cannot publish on unit tests alone. Keep that gate at a **job boundary**, not inside a build lifecycle: a guarantee that lives in the lifecycle can be removed silently by a single flag such as `-DskipITs` — which is why Java runs `mvn -B -f java/pom.xml verify` as its own job.
- **`install-smoke` gate**: unit and integration suites both run *inside the monorepo*, so neither can catch a defect that only exists in the **packaged artifact** — manifest metadata, file include/exclude rules, published-artifact compatibility. Every release workflow calls the reusable [`install-smoke.yml`](.github/workflows/install-smoke.yml) for its own language before publishing: it publishes to a **local** registry and then installs from it into a clean container outside the monorepo and runs the quickstart. The publishing job lists `install-smoke` in `needs:`, so a package that cannot actually be consumed never reaches a public registry. It reuses `harness/install/install-verify.sh` — the same recipe the nightly `harness` workflow already runs — and that script exits non-zero if any language's matrix row is ✗. ⚠️ It builds Docker images, so it is slow (45-minute timeout) and is deliberately wired only into the tag path, never into PRs.
- **Go's gate is different in kind**: `go-release.yml`'s `verify`/`integration` jobs run before the `release` job, but the module proxy serves whatever the *tag* points at — it does not wait for CI. Once the tag is pushed, the version is effectively public.
- **PHP's gate**: `version` + `verify` + `integration` + `install-smoke` → `split`, and GitHub Release creation lives inside `split`, **after** the mirror push succeeds — so the release notes cannot announce a publication that did not happen.
- **human-gate**: the deployment decision must always be made **by a human**. There are two
  supported ways to express it. (1) **Merge a release PR** — Claude prepares a PR that bumps
  the version and writes `.github/release-request.json`; merging it is the approval, and
  `dispatch-release.yml` cuts the tag from `lang` + `version` (never from a `tag` field, which
  would let a cheap language declare an expensive tag).
  ⚠️ **`.github/release-request.json` must never land on `main` except as the approval itself.**
  `dispatch-release.yml` triggers on a `push` that touches that path, so any other PR that creates
  or edits it — scaffolding the automation, adding a fixture, "just an example" — **cuts a real tag**.
  Tests must write it to a temp directory, never to `.github/`. ⚠️ **This path does not work until the
  one-time setup in §2-F is complete** — the tag-cutting App and the tag rulesets must both
  exist, and until they do the workflow fails closed without creating anything. ⚠️ Merge release
  PRs **one at a time** (see §4 step 5). (2) **Push the tag by hand** — still supported, and
  **mandatory for Go**, whose tag *is* its publication. `release-trigger.sh` only prints the
  commands and never runs `git tag`/`git push` itself.
- **Tag creation is enforced, not merely conventional.** Two tag rulesets restrict who
  may create release tags (a third forbids moving or deleting them); `go/v*` is restricted to the repository admin, so no workflow change
  can make Go release automatically. The definitions are committed under `.github/rulesets/`,
  but a committed definition is not an applied one — see §2-F step 3, and CONTRIBUTING §4.
- **Irreversible**: no registry allows re-publishing the same version — if you push a wrong tag, that version number is effectively burned.
- **Dry-run required**: before pushing a tag, always confirm with a local dry-run (building only the artifacts, without deploying) that the artifacts are generated correctly (per-language in the §0 table; also included in the `release-trigger.sh` output).

**Version-bump rules**:

| Type | Languages | Description |
|---|---|---|
| Automatic (4) | go · php · dotnet · java | The tag itself is the version SSOT — the workflow injects the tag value into the build (no file edits needed). Java is the sole exception: `versions-maven-plugin` replaces the POM's `-SNAPSHOT` with the tag value before deploying (the main POM keeps `-SNAPSHOT`). |
| Manual (5) | rust · python · node · ruby · kotlin | **Before** pushing the tag, a human must bump the source's version field directly and commit (the exact location is in the "Version bump" column of the §0 table). |

**Tag ↔ version guard (the five manual-bump languages)** — bumping the version file is a human responsibility, but not *only* that. `rust-release.yml` · `python-release.yml` · `node-release.yml` · `ruby-release.yml` · `kotlin-release.yml` each run a `version` job that extracts the declared version from the manifest (`Cargo.toml` · `pyproject.toml` · `package.json` · `lib/keycloak_sdk/version.rb` · `build.gradle.kts`) and compares it with the version implied by the tag. On mismatch it stops with `::error::`, and the publishing job, which `needs:` it, never starts. An empty extraction is treated as failure too (fail-closed) — a silently blank value would never compare "different" from anything and would let the check pass vacuously. So `py-v0.2.0` pushed while `pyproject.toml` still says `0.1.0` stops in CI, not at PyPI.

The comparison is **literal string equality** against the tag suffix, which matters for prerelease spellings (§7). The four auto-bump languages (go · php · dotnet · java) have no such guard and need none: the tag *is* the version there, so there is no second place for it to disagree with.

---

## §2. One-Time Setup per Auth Model

Since the same auth model has the same setup procedure, it is explained once per group. Only the secret **names** differ per language.

### A. Maven Central + GPG (Java · Kotlin)

1. **Namespace verification (one-time)**: log in to https://central.sonatype.com **with your GitHub account (`xzawed`)** → the `io.github.xzawed` namespace is automatically verified/provisioned (if not, go to View Namespaces → add `io.github.xzawed` → create a **public temporary repository** with the displayed key name on GitHub to confirm ownership).
2. **Central Portal token issuance (one-time)**: Central Portal → Account → **Generate User Token** → obtain a username/password.
3. **GPG signing key generation and keyserver distribution (one-time)**:
   ```bash
   gpg --gen-key                          # enter name / email (xzawed31@gmail.com) / passphrase
   gpg --list-secret-keys --keyid-format=long   # find the KEYID
   gpg --keyserver keyserver.ubuntu.com --send-keys <KEYID>   # distribute the public key (required — signature verification fails if not done first)
   gpg --armor --export-secret-keys <KEYID> > private.asc     # export the private key armored
   ```
4. **Register GitHub Secrets** (Settings → Secrets and variables → Actions) — **the names differ per language**:

   | Secret | Java | Kotlin | Value |
   |---|---|---|---|
   | GPG/signing private key | `MAVEN_GPG_PRIVATE_KEY` | `SIGNING_IN_MEMORY_KEY` | full contents of `private.asc` (armored) |
   | GPG/signing passphrase | `MAVEN_GPG_PASSPHRASE` | `SIGNING_IN_MEMORY_KEY_PASSWORD` | the GPG passphrase |
   | Portal token username | `CENTRAL_TOKEN_USER` | `MAVEN_CENTRAL_USERNAME` | the token username from step 2 |
   | Portal token password | `CENTRAL_TOKEN_PW` | `MAVEN_CENTRAL_PASSWORD` | the token password from step 2 |

5. **Behavior when a secret is unset — both languages fail closed, and both now name the missing secret**: each job checks **all four** of its own secrets in a step and, if any are missing, emits `::error::` naming exactly which ones and exits 1. Java (`MAVEN_GPG_PRIVATE_KEY` · `MAVEN_GPG_PASSPHRASE` · `CENTRAL_TOKEN_USER` · `CENTRAL_TOKEN_PW`) does this in a preflight right after checkout, before `setup-java` even imports the GPG key; Kotlin (`MAVEN_CENTRAL_USERNAME` · `MAVEN_CENTRAL_PASSWORD` · `SIGNING_IN_MEMORY_KEY` · `SIGNING_IN_MEMORY_KEY_PASSWORD`) does it immediately before the upload. Java previously failed later instead, inside `mvn -Prelease deploy` — fail-closed either way, but a noisier error that never said the cause was an unset secret.

   > A job-level `if:` cannot read the `secrets` context in GitHub Actions, which is why the guard has to live inside the step, on env-mapped values.
6. **Two-step manual release**: the workflow only auto-uploads **as far as Central Portal staging**. The actual public release (Publish) is completed only when **a human manually Publishes** from the Deployments screen in the [Central Portal](https://central.sonatype.com) (when autoPublish is not configured).

### B. OIDC / Trusted Publisher (Python · Node · Ruby)

⚠️ **These three registries do not behave the same way, and the difference decides whether the first publish can use OIDC at all.** Verified against each registry's own documentation:

| Registry | Pending publisher for a package that does not exist yet? | First publish over OIDC with no stored secret? |
|---|---|---|
| **PyPI** | **Yes** — *"Trusted Publishers are not just for pre-existing PyPI projects: you can also use them to create a PyPI project!"* | Yes. Pending publishers *"are converted into 'normal' publishers on first use"* |
| **RubyGems** | **Yes** — *"Trusted publishers are not just for existing gems, they can also be used to push new gems!"* Register a *pending* publisher under your profile | Yes. Converted to a normal publisher on first successful push, and you are added as gem owner |
| **npm** | **No.** `npm trust` states the prerequisite plainly: *"The package you're configuring must already exist on the npm registry."* The trusted-publishers guide never mentions it | **No** — one bootstrap publish is required first (see below) |

1. **Pre-register a Pending Publisher (Python and Ruby only — one-time, no secret needed)**: register in the registry's Publishing settings **before** pushing the tag. Values are **owner=`xzawed`** · **repo=`KeyCloakSDK`**, workflow filename per language:
   - Python: `python-release.yml` — no expiry is documented for a pending publisher, so this can be registered well in advance. *(Done — each first OIDC release turned its pending publisher into a normal one; **none outstanding**.)*
   - Ruby: `ruby-release.yml` · **environment is `release`** (Python leaves it blank). *(The GitHub Environment itself now exists — created 2026-08-05 with no protection rules, per the release-automation design §7-A. Nothing to do on the repository side; the value above just has to match what you type into the RubyGems form.)* ⚠️ **Register it and push the tag in the same sitting.** RubyGems creates pending publishers with `expires_at: 12.hours.from_now` (read from the `pending_trusted_publishers_controller` source — this is *not* in the published guide, so treat it as a strong operational assumption rather than a documented contract).
2. **Node.** The bootstrap below has been run, and `npm trust list @xzawed/keycloak-sdk` is what confirms it — it should report `type: github · file: node-release.yml · repository: xzawed/KeyCloakSDK · permissions: publish`. The temporary secret and the `NODE_AUTH_TOKEN` mapping are gone, so Node now publishes with **no stored credential**. ⚠️ **Two things cost real attempts here — read them before doing the same for another registry.** (a) The token's *kind* is load-bearing: a granular token **without** bypass-2FA authenticates fine and then fails the `PUT` with `403`, which spent `node-v0.1.0-rc.1`. (b) `npm trust` is an **account-governance** action, so the npm account must have **2FA enabled** — with 2FA off it does not even prompt for an OTP, it returns `403 POST /-/package/…/trust`, and a bypass-2FA token does not help (npm: *"Starting August 2026, the Bypass 2FA setting does not apply to account-identity or account-governance actions"*). The original procedure follows, kept for the next npm package.

   **Node needs one bootstrap publish, and the safe way to do it is through CI.** Because `npm trust` requires the package to exist, the OIDC path cannot make the *first* publish. ⚠️ **Do not learn this by trying it.** A `node-v*` tag pushed before step 1 below reaches the publish step and fails authentication — the npm coordinate survives (npm never receives the tarball), **but the git tag does not**: `RELEASE-TAGS-IMMUTABLE` blocks update and deletion for all nine prefixes, so that version number is spent and you continue at `-rc.2`. Do step 1 first and the first tag succeeds.
   ⚠️ **Do not bootstrap with a local `npm publish`.** `node/package.json` sets `publishConfig.provenance: true`, and provenance cannot be generated outside a supported CI — a local publish errors, and reaching for `--provenance=false` hand-publishes the real coordinate with no provenance, no `install-smoke`, no integration gate and no tag↔manifest check. Do it in CI instead, keeping every gate:
   1. Add a temporary `NPM_TOKEN` secret and map it as `NODE_AUTH_TOKEN` on the existing publish step in `node-release.yml`. ⚠️ **It must be a granular access token with bypass-2FA enabled, and it must be granted by *scope* (`@xzawed`), not by package name** — the package does not exist yet, so it cannot appear in a per-package picker. A token that authenticates but cannot bypass 2FA still fails at the `PUT` with `403 — Two-factor authentication or granular access token with bypass 2fa enabled is required`; that is what spent `node-v0.1.0-rc.1` (§7). npm is also restricting the older classic bypass-2FA tokens, so do not reach for `Automation`.
   2. Push the RC tag (`node-v0.1.0-rc.1`) through the normal pipeline.
   3. `npm trust github @xzawed/keycloak-sdk --repo xzawed/KeyCloakSDK --file node-release.yml --allow-publish` — requires **npm ≥ 11.15.0** (higher than the version needed for trusted publishing itself) and **account-level 2FA**; granular tokens with the bypass-2FA option are rejected. Do **not** pass `--env`: `node-release.yml` declares no `environment:` (only `ruby-release.yml` does), and specifying one that the workflow does not use makes the OIDC claim mismatch. ⚠️ If you get `npm error code EUSAGE / Unknown flag: --allow-publish`, **upgrade npm — do not drop the flag.** Measured: the flag does not exist before 11.15.0, but `npm trust github` itself does, so on an older client the command minus the flag *succeeds* and quietly creates a trust relationship that was never granted publish. Run `npm install -g npm@^11.15.0` first.
   4. Delete the secret and the env mapping, then let `0.1.0` go out over pure OIDC. ✅ Done — npmjs.com token deleted and the `NPM_TOKEN` secret removed.
3. Since this is OIDC, no stored secrets are needed **after** the bootstrap above (the workflow exchanges directly with the registry using a GitHub Actions OIDC token).

> ⚠️ Do not hand-push a first `gem push` — it bypasses `install-smoke`, the integration gate and the tag↔version guard, and burns the coordinate outside the pipeline.

### C. API Token (.NET · Rust)

1. Issue an API token from the registry (NuGet: nuget.org → API Keys, crates.io: Account Settings → API Tokens).
2. Register it in GitHub Secrets:
   - .NET: `NUGET_API_KEY` — exercised for real by the `dotnet-v0.1.0-rc.1` release
   - Rust: `CARGO_REGISTRY_TOKEN`
   - ⚠️ **crates.io additionally requires a verified email on the publishing account** — <https://crates.io/settings/profile>. Setting the address is not enough; the confirmation link must be clicked. A registered secret tells you nothing about this: the first `rust-v0.1.0-rc.1` attempt passed every gate and then died on `400 Bad Request: A verified email address is required to publish crates to crates.io`. Nothing was published, but the tag was spent. See §5 for the full list of account-state preconditions no local check can reach.
3. **Behavior when unset — both fail closed now**:
   - .NET: if `NUGET_API_KEY` is missing, the publish step emits `::error::` and exits 1.
   - Rust: if `CARGO_REGISTRY_TOKEN` is missing, a step before `cargo publish` emits `::error::` and exits 1.
4. **`--skip-duplicate` has been removed from `dotnet nuget push`.** It reported a push of an already-published version as success, which is exactly the signal you need when a version has been burned. A duplicate now fails the job.

### D. Subtree Split → Mirror Repository (PHP)

**There is no webhook path for PHP, and there never was.** Composer's VCS driver reads only the `composer.json` at a repository's **root**; there is no way to point it at a subdirectory, and Packagist does not support subdirectories either. This monorepo has no root `composer.json` — only `php/composer.json` — so "push a tag and Packagist picks it up" could not have worked here at any point.

What `php-release.yml` does instead: once `version`, `verify`, `integration` and `install-smoke` pass, the `split` job runs `git subtree split --prefix=php`, force-pushes the resulting history to the `main` branch of a **separate read-only mirror repository**, and pushes a bare `vX.Y.Z` tag there (derived from `php-vX.Y.Z`, because Composer cannot parse the prefixed tag as a version). Packagist watches that mirror.

**One-time human setup:**

⚠️ **The Packagist registration cannot come before the first release.** Packagist reads a `composer.json` from the default branch of the repository you submit; the mirror starts out empty, with no default branch and no files, so a submission at that point has nothing to read. The workable order is therefore **create → token → first release (this populates the mirror) → register**, not create → register → token.

1. ✅ **Create the mirror repository `xzawed/keycloak-sdk-php`** — public and empty (no README, no license, no initial commit; the split force-pushes over `main`). It is a generated artifact: never commit to it directly. *(Done.)*
2. ✅ **Create the `PHP_SPLIT_TOKEN` secret in *this* repository** (Settings → Secrets and variables → Actions) — a token with write access to the mirror (a fine-grained PAT scoped to `xzawed/keycloak-sdk-php` with Contents: read and write suffices; `Workflows` is **not** needed, because the split carries no workflow files — `php/vendor/` is untracked). If it is unset, the `split` job emits `::error::` and exits 1; nothing is pushed and no GitHub Release is created. *(Done — verify with `./scripts/release-readiness.sh --version <X.Y.Z> php`, which reports `secrets=set`.)*
3. ✅ **Register the mirror on Packagist**, *after* the first `php-v*` release has populated it — https://packagist.org → Submit → `https://github.com/xzawed/keycloak-sdk-php`. Register the **mirror**, not this monorepo. *(Done.)*

**Notes:**

- The package name on Packagist is still `xzawed/keycloak-sdk` — it comes from `php/composer.json`, which the split carries along. Only the *source repository* Packagist reads is different.
- The mirror's `main` is force-pushed on every release; the version tag is **not** forced. If `vX.Y.Z` already exists on the mirror the tag push fails on purpose, so a burned version cannot be silently overwritten — the same principle as removing `--skip-duplicate` from the .NET push.
- GitHub Release creation lives in the `split` job, after the mirror push. That ordering is deliberate: the notes cannot claim a publication that did not happen.
- **What watches the mirror**: the non-required CI job `php-mirror` runs `scripts/check-php-mirror.sh` on every PR and `main` push against the last *confirmed* publication (`df_api_baseline php` — not `df_published_version`, which moves before the tag). Only a confirmed mismatch fails it.
- **The mirror's own rulesets** (`.github/rulesets-mirror/`, compared with the live mirror by `node scripts/repo-config.mjs check`): `MIRROR-MAIN-NO-DELETE` keeps `main`, `MIRROR-TAGS-IMMUTABLE` keeps `v*` tags from moving or deletion; only the admin role bypasses them.

### E. No Setup (Go)

1. No prior setup is needed at all. When you push a `go/v*` tag, `proxy.golang.org` caches the module on-demand on the first `go get`/`go install` request. Since it is a monorepo submodule, the tag must have the `go/` prefix.

### F. Release automation — the tag-cutting GitHub App (every language except Go)

This is what makes the "merge a release PR" path of §1 work. **Whether steps 3–4 below are applied is answered by `node scripts/repo-config.mjs check`; steps 1–2 are not (`gh secret list` names the two secrets)** — read it from the command, not from a date written here. The steps are kept below because they are the recovery procedure, not a to-do list: if a secret is deleted or a ruleset is deactivated, `dispatch-release.yml` fails closed again — it names the missing secret, or reports that the tag rulesets are absent or not yet applied — and no tag is created. Nothing is published and nothing is burned; you simply fall back to pushing the tag by hand, which is the only supported path for Go anyway.

⚠️ **The order matters, and step 4 will be silently undone if you take a shortcut.** Read it before re-running any of this.

1. **Create and install a GitHub App** — Settings → Developer settings → GitHub Apps → New GitHub App. Permissions: **Contents: Read and write, and nothing else**. Install it on `xzawed/KeyCloakSDK` only. Keep the numeric **App ID** and generate a **private key** (`.pem`).

   > Why an App is required at all: a tag created with the default `GITHUB_TOKEN` does **not** trigger other workflows (GitHub's recursion guard), so the nine release workflows would never fire. That single constraint is the entire reason this credential exists. `main.json`'s `bypass_actors: []` still stops this token from pushing to `main`, so its blast radius is release tags and nothing else.

2. **Register two secrets in this repository** (Settings → Secrets and variables → Actions): `RELEASE_APP_ID` (the numeric App ID) and `RELEASE_APP_PRIVATE_KEY` (the whole `.pem`, BEGIN/END lines included). If either is unset the workflow emits `::error::` and exits 1 — it never skips silently, for the same reason .NET and Kotlin no longer do (§2-A step 5, §2-C step 3).

3. **Apply the tag rulesets**: `node scripts/repo-config.mjs apply` (needs an admin token). Confirm with `node scripts/repo-config.mjs check` — that command, not a date in this file, is what says whether they are live (do not paste the numeric IDs here; they are server-assigned). The open question this step carried — whether a `target: "tag"` ruleset returns server-managed fields the checker only knew about for branch rulesets — **resolved as "no"**: `check` passed immediately after `apply` with no `SERVER_FIELDS` extension needed. Nothing further is required here.

   ⚠️ Applying these does **not** close the hand-pushed release path: all three carry `{"actor_id":5,"actor_type":"RepositoryRole","bypass_mode":"always"}`, so the repository admin still creates, updates and deletes tags freely. What they stop is *everything else* — which is the point, since a `contents: write` credential could otherwise mint a release tag.

4. **Add the App to `RELEASE-TAGS-CREATE`, and to nothing else.** The App is `keycloaksdk-release-tagger`. `.github/rulesets/tags-create.json` now carries its `Integration` entry next to the admin, while `tags-create-go.json` and `tags-immutable.json` still carry the admin alone — `node scripts/repo-config.mjs check` compares them with the live API. `scripts/test/test-repo-config.sh` pins that 1/0/0 split, so the two ⚠️ below are enforced by a guard rather than remembered. If you ever have to redo this, the entry added to the `bypass_actors` array of **`.github/rulesets/tags-create.json`** — committed, then `apply` again — has this shape:

   ```json
   { "actor_id": <APP_ID>, "actor_type": "Integration", "bypass_mode": "always" }
   ```

   > ⚠️ **Never add it to `tags-create-go.json`.** That file is the only reason "Go is released by a human" is a fact about server state rather than a promise inside a workflow file — and a workflow file can be rewritten by a single merge. Go's tag *is* its publication, `sum.golang.org` is append-only, and it is the one registry where the recovery attempt is worse than the original mistake (§6).
   >
   > ⚠️ **Never add it to `tags-immutable.json`.** The App must not be able to move or delete a release tag. Recovery from a failed release is always "go forward to a new version", never "delete and retry".
   >
   > ⚠️ **Edit the file, not the web UI.** `repo-config.mjs apply` sends a full `PUT` of each committed definition, so a bypass actor added through the web UI is erased the next time anyone applies — and CI never runs `check`, so nothing would report the drift. This is exactly why the workflow's own recovery hint points at `apply` with that caveat attached.

---

## §3. Per-Language Details (in the §0 recommended order)

For each language: one-time setup (see §2) → version-bump location → dry-run → tag/trigger → deployment check → install coordinate.

⚠️ **The example version in each block is that language's release-candidate spelling, and the four spellings are not interchangeable.** §7 explains why a first release should be an RC; this section shows it inline so you do not have to have read §7 first. Python uses PEP 440 (`0.1.0rc1`), RubyGems uses dots (`0.1.0.rc1`), Maven uses an uppercase suffix (`0.1.0-RC1`), and the rest use SemVer (`0.1.0-rc.1`). The machine-readable source is `df_version_re` in `scripts/lib/deploy-facts.sh`, and `release-trigger.sh` rejects the wrong one with the expected form in the error — **these blocks previously all showed `0.1.0`, which for an unpublished language would have burned the stable coordinate on the first attempt.**

### 1. Python

- One-time setup: §2-B (Pending Publisher, workflow=`python-release.yml`).
- Version bump: `python/pyproject.toml` `[project].version` — the tag↔version guard (§1) stops the job before the build if it disagrees with the tag.
- dry-run: `cd python && python -m build` (with the repo-local venv on Windows: `cd python && .venv/Scripts/python.exe -m build`)
- Tag: `py-vX.Y.Z` — guidance command: `./scripts/release-trigger.sh python 0.1.0rc1`
  ```bash
  git tag py-v0.1.0rc1 && git push origin py-v0.1.0rc1
  ```
- Deployment check: confirm GitHub Actions `python-release.yml` succeeded → https://pypi.org/project/keycloak-sdk/
- Install: `pip install keycloak-sdk`

### 2. .NET

- One-time setup: §2-C (`NUGET_API_KEY`).
- Version bump: none (the tag is injected via `-p:Version`).
- dry-run: `dotnet pack dotnet/src/Xzawed.Keycloak.Sdk/Xzawed.Keycloak.Sdk.csproj -c Release` — confirm the `.nupkg` contains the README and the licence (both are now packed).
- Tag: `dotnet-vX.Y.Z` — guidance command: `./scripts/release-trigger.sh dotnet 0.1.0-rc.1`
  ```bash
  git tag dotnet-v0.1.0-rc.1 && git push origin dotnet-v0.1.0-rc.1
  ```
- Deployment check: confirm GitHub Actions `dotnet-release.yml` succeeded → https://www.nuget.org/packages/Xzawed.Keycloak.Sdk. A green run now means the push actually happened: a missing `NUGET_API_KEY` fails the job, and `--skip-duplicate` is gone, so an already-published version fails rather than reporting success (§2-C).
- Install: `dotnet add package Xzawed.Keycloak.Sdk`

### 3. Ruby

- One-time setup: §2-B (Pending Publisher, workflow=`ruby-release.yml`, environment=`release`, chicken-and-egg caution).
- Version bump: `ruby/lib/keycloak_sdk/version.rb` `VERSION` — guarded against the tag (§1).
- dry-run: `cd ruby && gem build keycloak-sdk.gemspec`
- Tag: `ruby-vX.Y.Z` — guidance command: `./scripts/release-trigger.sh ruby 0.1.0.rc1`
  ```bash
  git tag ruby-v0.1.0.rc1 && git push origin ruby-v0.1.0.rc1
  ```
- Deployment check: confirm GitHub Actions `ruby-release.yml` succeeded → https://rubygems.org/gems/keycloak-sdk
- Install: `gem install keycloak-sdk`

### 4. Node

- One-time setup: §2-B (Pending Publisher, workflow=`node-release.yml`).
- Version bump: `node/package.json` `version` — guarded against the tag (§1).
- dry-run: `cd node && npm run build && npm pack --dry-run` — check the printed file list, not just the exit code: it must include `LICENSE` and `README.md` alongside `dist/`.
- Tag: `node-vX.Y.Z` — guidance command: `./scripts/release-trigger.sh node 0.1.0-rc.1`
  ```bash
  git tag node-v0.1.0-rc.1 && git push origin node-v0.1.0-rc.1
  ```
- Deployment check: confirm GitHub Actions `node-release.yml` (OIDC + provenance, including `npm install -g npm@latest`) succeeded → https://www.npmjs.com/package/@xzawed/keycloak-sdk
- Install: `npm install @xzawed/keycloak-sdk`
- ⚠️ The publish step derives the dist-tag from the version: a SemVer prerelease (anything containing a hyphen, e.g. `0.1.0-rc.1`) publishes under `rc`, anything else under `latest`. That matters for a release candidate — see §7.

### 5. Rust

- One-time setup: §2-C (`CARGO_REGISTRY_TOKEN`).
- Version bump: `rust/Cargo.toml` `[package].version` — guarded against the tag (§1).
- dry-run: `cd rust && cargo build --locked --all-targets && cargo test --locked && cargo clippy --all-targets -- -D warnings && cargo fmt --all --check && cargo publish --dry-run --locked`
  > `rust/Cargo.lock` is committed, so `--locked` verifies exactly the dependency graph that will be built. `cargo publish --dry-run` is the only way to see the file list that would actually be uploaded (the crate now declares an `exclude` for `tests/`) and to validate the packaging metadata — a plain `cargo build` does not check any of it. Judge that list by **kind**, not by count: `tests/` must be absent (`rust/Cargo.toml` `exclude = ["/tests", "/rustfmt.toml"]`). Do not pin a file count — it has no guard and goes stale when any source file is added.
  >
  > The `75 files, 38.7 kB` comment on `npm pack --dry-run` in [`docs/guides/getting-started.md`](docs/guides/getting-started.md) (Node section) is the same *class* of unguarded snapshot. It stays: that fence is a consumer-tutorial example of expected output, already paired with the kind-check (`dist/` plus `README.md` and `LICENSE`), and the operator-facing criterion is §3 Node above. Restoring cargo's old "19 files packaged" as a pass/fail baseline would have been the opposite role.
- Tag: `rust-vX.Y.Z` — guidance command: `./scripts/release-trigger.sh rust 0.1.0-rc.1`
  ```bash
  git tag rust-v0.1.0-rc.1 && git push origin rust-v0.1.0-rc.1
  ```
- Deployment check: confirm GitHub Actions `rust-release.yml` (`cargo publish`) succeeded → https://crates.io/crates/keycloak-sdk. A missing secret surfaces immediately as a hard failure.
- Install: `cargo add keycloak-sdk`

### 6. Java

- One-time setup: §2-A (secrets `MAVEN_GPG_PRIVATE_KEY`/`MAVEN_GPG_PASSPHRASE`/`CENTRAL_TOKEN_USER`/`CENTRAL_TOKEN_PW`).
- Version bump: automatic (`versions-maven-plugin` injects the tag value — `java/pom.xml` keeps `-SNAPSHOT`, no file edits needed).
- dry-run:
  ```bash
  export JAVA_HOME="${KCSDK_JDK21:?see \`node scripts/doctor.mjs java\`}" PATH="${KCSDK_TOOLS:-$HOME/tools}/apache-maven-3.9.9/bin:$PATH"
  mvn -f java/pom.xml -Prelease -DskipTests -DskipITs=true -Dgpg.skip=true package
  # → jars only (incl. -sources/-javadoc); the Central bundle: ci.yml release-bundle
  ```
- Tag: `vX.Y.Z` — guidance command: `./scripts/release-trigger.sh java 0.1.0-RC1`
  ```bash
  git tag v0.1.0-RC1 && git push origin v0.1.0-RC1
  ```
  > ℹ️ The tag value **determines the release version** — match the tag exactly to the desired release version.
- Deployment check: confirm GitHub Actions `release.yml` succeeded (through the staging upload) → verify in the [Central Portal](https://central.sonatype.com) Deployments, then **a human manually Publishes**. This staging step is your last chance to reject the build: once published, Maven Central is immutable (§6).
- Install: `io.github.xzawed:keycloak-sdk:1.3.0` (+ BOM)

### 7. Kotlin

- One-time setup: §2-A (secrets `SIGNING_IN_MEMORY_KEY`/`SIGNING_IN_MEMORY_KEY_PASSWORD`/`MAVEN_CENTRAL_USERNAME`/`MAVEN_CENTRAL_PASSWORD`).
- Version bump: `kotlin/build.gradle.kts` `version` (**manual** — unlike Java, the tag does not auto-inject it; commit it matching the tag value exactly). The tag↔version guard (§1) enforces this.
- dry-run:
  ```bash
  export JAVA_HOME="${KCSDK_JDK21:?see \`node scripts/doctor.mjs kotlin\`}" GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
  cd kotlin && ./gradlew publishToMavenLocal
  # → confirm keycloak-sdk-kotlin-<version>.jar (+sources/javadoc) is generated in the local ~/.m2
  ```
- Tag: `kotlin-vX.Y.Z` — guidance command: `./scripts/release-trigger.sh kotlin 0.1.0-RC1`
  ```bash
  git tag kotlin-v0.1.0-RC1 && git push origin kotlin-v0.1.0-RC1
  ```
- Deployment check: confirm GitHub Actions `kotlin-release.yml` (vanniktech `publishToMavenCentral`, Central Portal staging) succeeded → **a human manually Publishes** in the [Central Portal](https://central.sonatype.com) Deployments (same two steps as Java). A green run now also means all four secrets were present (§2-A step 5).
- ⚠️ **Consumer floor**: the build pins `languageVersion`/`apiVersion` to `KOTLIN_2_2`, so the published jar carries `@Metadata(mv=[2,2,0])` and consumers need **Kotlin 2.2+** — not the 2.4 that builds it. Say so in the release notes; raising this floor later cuts consumers off.
- Install: `io.github.xzawed:keycloak-sdk-kotlin:1.1.0`

### 8. Go

- One-time setup: §2-E (none).
- Version bump: none (the tag is the SSOT).
- dry-run: `go -C go build ./... && go -C go vet ./... && go -C go test ./...`
- Tag: `go/vX.Y.Z` — guidance command: `./scripts/release-trigger.sh go 0.1.0-rc.1`
  ```bash
  git tag go/v0.1.0-rc.1 && git push origin go/v0.1.0-rc.1
  ```
- Deployment check: confirm GitHub Actions `go-release.yml` succeeded. The proxy caches on the first `go get` request, so the version may not be queryable immediately.
- Install: `go get github.com/xzawed/KeyCloakSDK/go@v1.3.0`
- ⚠️ **The weakest recovery of the nine.** The tag alone makes the version fetchable — CI does not gate that — and once the proxy has cached it, it is immutable and cannot be yanked. Your only remedy is a `retract` directive in a later release (§6). Be correspondingly careful with the tag.

### 9. PHP

- One-time setup: §2-D — **all done**: the mirror repository `xzawed/keycloak-sdk-php`, the `PHP_SPLIT_TOKEN` secret, and the Packagist registration (completed after the `php-v0.1.0-rc.1` release populated the mirror).
- Version bump: none (the tag is the SSOT; the mirror tag `vX.Y.Z` is derived from `php-vX.Y.Z`).
- dry-run: `cd php && composer install && composer audit && vendor/bin/phpstan analyse && vendor/bin/phpunit --testsuite unit`
  > This mirrors the tag path's `verify` job exactly. The integration suite that `split` now also requires (§1) needs Docker and runs in CI, not here.
- Tag: `php-vX.Y.Z` — guidance command: `./scripts/release-trigger.sh php 0.1.0-rc.1`
  ```bash
  git tag php-v0.1.0-rc.1 && git push origin php-v0.1.0-rc.1
  ```
- Deployment check: confirm the `split` job of GitHub Actions `php-release.yml` succeeded (it prints the pushed mirror commit) → `sh scripts/check-php-mirror.sh <X.Y.Z>`, every line `✅` (`ℹ️` = could not look; it exits 0 on that): the mirror carries `vX.Y.Z`, Packagist serves the mirror and lists `vX.Y.Z` (a miss right after the split is usually lag — re-run in a few minutes; a persistent one means Packagist no longer follows the mirror). The GitHub Release here is created *after* the mirror push, so its existence is evidence the push happened.
- Install: `composer require xzawed/keycloak-sdk`

---

## §4. Release Procedure Summary

0. **Decide the version** — for a language's *first* release, make it a release candidate (§7), not `0.1.0`. After 1.0 the number is SemVer against the **published** API surface, which is what step 9's baselines measure: *removed* is **major**, additions-only is **minor**, nothing visible is **patch**. ⚠️ **Two of the seven gated lanes see less, so there the call is human**: node's api-extractor diff reads only lines that *disappeared*, so a **new required field** on an input interface passes as additive though it breaks callers; ruby's `yard diff` looks for deletions (`^D `) alone, so a changed signature is invisible.
1. **Release commit** — every release. A manual-bump language (§1 table) bumps its version here; the tag↔version guard rejects a mismatch, so it must land before the tag. Run `node scripts/changelog.mjs release <lang>=<ver> …` once per wave: it writes the dated sections under `[Unreleased]` (a common wave section first when versions differ) and removes the shipped languages from `changelog.d/`. Replace each `TODO(release-notes)` paragraph with the wave intro and per-language lines (`check-docs` fails while one remains). No `ok` line printed → `git checkout -- CHANGELOG.md $(git ls-files changelog.d)` and rerun. Bare `node scripts/changelog.mjs published` (doc-facts) fails on a `df_published_version` with no dated section; the tag's `published <lang>=<ver>` also needs df = `<ver>` and no fragment listing the language (an `rc1`-style spelling only warns; its notes stay pending).

   ⚠️ **The same commit must also move that language's README banner and its `df_published_version`.** Each `<lang>/README.md` ships inside the package and *becomes the registry landing page*, and its banner states a **version** — so **every** release moves it, not only a newly added language. Fixing it afterwards costs a new version, because registries pin the README per version. `test-publication-claims.sh` asserts banner ↔ `df_published_version` for all nine, so the SSOT moves in this same commit. Two things to correct:
   - the banner — state the version being released (for an RC, that it *is* published);
   - the install command — **a bare install does not get a prerelease in most ecosystems**, and the exceptions are not intuitive. Measured: pip *does* fall back to a prerelease when only prereleases exist; Cargo *does* too (`cargo add` picks it, though a hand-written `"0.1"` requirement never matches); RubyGems does **not** (`gem install` needs `--pre` or an exact version); npm does **not** (the workflow publishes a hyphenated version under dist-tag `rc`, and a bare `npm i` only reads `latest`). Check your ecosystem rather than copying another language's wording.

   ⚠️ **Get the list of strings this release must change *before* the PR**: bump that language's `df_published_version` in a scratch worktree and run `sh scripts/test/test-publication-claims.sh`. Each failure names the exact string required. Some sentences branch on whether the fleet's numbers agree — the two branches are mutually exclusive, so they cannot be written in advance; the test tells you which branch this release flips.

   ⚠️ **Node only**: `node/package-lock.json` records the root package's own version. Regenerate it in the same commit (`npm install --package-lock-only`). `npm ci` does **not** fail on that drift; `scripts/check-versions.mjs` does, so a stale lock stops the release PR.
2. **dry-run** — locally confirm artifact generation without deploying (the relevant language in §3).
3. **`./scripts/release-readiness.sh --version <X.Y.Z> <lang>`** — check the secret/registry/tag readiness for that exact version (omit `--version` only for a language that has never been published).
4. **`./scripts/release-trigger.sh <lang> <ver>`** — prints the version-bump guidance, dry-run command, pre-checks, and exact tag command (does not execute them). It validates the version per language — **do not skip it for an RC** (§7 explains why).
5. **A human approves** — either merge the release PR (step 1 is in the PR; steps 2–4 still happen
   before you open it), or, for Go, copy and run the printed
   `node scripts/changelog.mjs published go=<ver> && git tag ... && git push origin ...` as-is. The PR path requires the one-time setup in §2-F.
   > ⚠️ **Merging is not the trigger — `.github/release-request.json` is** (§1; validate it with
   > `sh scripts/release-request.sh`). A PR that only bumps the version cuts no tag and no error.
   > ⚠️ **Merge release PRs one at a time, and confirm the tag exists before merging the next.**
   > `dispatch-release.yml` serialises itself with a `concurrency` group, which protects a run that
   > is already executing — but GitHub *cancels* a **pending** run in a group when a newer one is
   > queued. Merge three release PRs back to back and the middle one is silently dropped: no tag,
   > no error. The `push` path cannot replay it — the next PR overwrote `.github/release-request.json`
   > and an unchanged file does not re-trigger it — but `workflow_dispatch` (`lang`, `version`) on
   > `main` can, tagging `main`'s head at that moment.
6. **Check GitHub Actions** — confirm the relevant release workflow ended green. Every secret-backed path fails closed when its secret is unset, so green does not hide a skipped publish. Note the phrasing: Go has no secret at all, and the three OIDC languages authenticate by a registered publisher rather than a stored secret — for those, an unset/misregistered publisher fails at the publish call, not at a preflight. What green still does *not* tell you: for Java and Kotlin it means "uploaded to Central Portal staging", not "published" (step 7); for Go it means "tag and GitHub Release created", not "the proxy serves the module"; for PHP it means "pushed to the mirror", after which Packagist still has to pick the tag up.

   ⚠️ **.NET or PHP red at or after its publish step** (a `409`/tag-exists at publish, or the `GitHub Release` step failed): **do not re-run**. A re-run restarts the whole job and fails at publish again (NuGet `409`; the mirror tag is never force-pushed) — and PHP's first force-pushes mirror `main`, rewinding it if a newer release exists. The Release is a page, not an install source; finish it by hand:
   1. Prove the published bytes came from this tag. .NET: the `commit=` in `https://api.nuget.org/v3-flatcontainer/xzawed.keycloak.sdk/<ver>/xzawed.keycloak.sdk.nuspec` vs `git rev-parse 'dotnet-v<ver>^{commit}'`. PHP: the SHA column of `git ls-remote https://github.com/xzawed/keycloak-sdk-php.git refs/tags/v<ver>` vs `git subtree split --prefix=php php-v<ver>` (deterministic; takes minutes). **Registry side missing**: wait (NuGet can lag an hour); if it appears, go to 2 — only if it never does was nothing published, so re-run. **Both present and different**: the version is burned — go forward (§6).
   2. `gh release view <tag>` (the triggering tag, e.g. `php-v1.0.0`) — if it exists, finish it (`gh release upload`, `gh release edit --draft=false`). Otherwise `gh release create <tag> --prerelease=<p> --title <tag>` with `--generate-notes` (.NET; the `.nupkg` is in the flat container) or `--notes-file` holding the four `printf` lines of `php-release.yml`'s `GitHub Release` step (PHP). `<p>` is `false` when the version minus any `+…` is digits and dots only, else `true` — never omit it.

   Other lanes re-run. Node · Python · Ruby · Rust publish as their last step; Go's first write is the Release (if it exists, you are done); Java/Kotlin only stage, then attest — first drop the red run's deployment once it reads `VALIDATED` or `FAILED` (Portal Deployments, or `DELETE /api/v1/publisher/deployment/<id>`); a Java `FAILED` names its reason in the log (`grep -A3 'Deployment .* failed'`) — read it before guessing.
7. **(Maven Central family only) Portal manual release** — for Java and Kotlin, a human must click Publish in the Central Portal Deployments for the final public release. **Only for a run that is green through its last step** — `Attest build provenance` runs *after* the upload, so a red run can still have staged a deployment; do not publish that one.
8. **Verify on the registry itself** — `node scripts/check-registry-truth.mjs --lang=<lang>` must print `LIVE` (`PENDING` = inside the 72h Maven / 24h grace; a first 404 is not failure), then check the package page's README and file list.

   ⚠️ **(Kotlin) until this step succeeds the scheduled `harness-kotlin` audit is red — expected.** It pins the SDK by the *manifest* version (`check-versions.mjs` enforces that) and the runner's `mavenLocal` is empty, so it resolves from Central, which does not have it yet; it fails closed on any unresolved coordinate and names this window in its own error. After this step pull the run forward — `gh workflow run security-audit.yml` — rather than waiting for the Monday cron.
9. **(after step 8 confirms) raise that lane's API-gate baseline** — the gate compares against the **previously published** artifact, which every `<lang>/README.md` and `SECURITY.md` promise consumers. Seven lanes carry a literal: `java/pom.xml` (`japicmp.baseline`) · `kotlin-ci.yml` (`BASELINE`) · `python-ci.yml` (`--against`) · `php-ci.yml` (the tag in `git archive`) · `ruby-ci.yml` (`BASELINE`) · `node-ci.yml` (`BASELINE`) · the .NET csproj (`PackageValidationBaselineVersion`). Rust and Go have none — their tools infer the previous release.

   ⚠️ **This cannot move before step 8, and `df_published_version` cannot move after step 1.** The two SSOTs run on opposite schedules: the banner/SSOT commit precedes the tag, the baselines follow publication. Raising a baseline early makes CI fetch a version that does not exist yet; leaving it late makes the README's "previously published" claim false. Preconditions differ per lane — php and ruby need only the **tag** (`git archive`), while java, kotlin, node and .NET need the **remote artifact** and must be polled for propagation. ⚠️ .NET also needs the csproj `<Version>` raised to the new baseline in the same PR — CI packs with it, and package validation rejects a lower assembly version (CP0003).

---

## §5. Common Cautions

- **When bumping the version**: bump the exact file/field in the "Version bump" column of the §0 table together, and match the tag (the "Tag" column of the §0 table) to that version. Auto-bump languages (go/php/dotnet/java) need no file edits.
- **Post-deployment coordinate**: see the "Install after release" column of the §0 table. SemVer is based on the SDK's own API and is decoupled from Keycloak/dependency library versions (compatibility is guided by the README matrix).
- **⚠️ What "the release workflows work" does and does not mean.** This document and `scripts/release-readiness.sh`/`scripts/release-trigger.sh` only guide the nine release workflows; they do not modify them. **Which channel and which version are live is not stated here** (see the lede: `deploy-facts.sh` owns it), and what counts as proof that a publish path works is §0 "Before a tag". ⚠️ **Two Maven Central timing traps.** Portal staging is not publication — a green workflow means "uploaded", not "released". After the Publish click, propagation is not instant: measured, `repo1` answered **404 on the first check and 200 about three minutes later**, while `search.maven.org` still returned `numFound: 0` well after the artifacts were downloadable. Judge by the Portal's deployment state, then poll `repo1`; never conclude "the publish failed" from one 404. Treat the first tag of any *newly added* language as a first execution, not a regression check — that is why §7 recommends spending a release candidate on it.
- **⚠️ Name-collision caution**: even if `release-readiness.sh` reports `registry=published` (already published), it does not rule out the possibility that this is **a same-named package registered by someone else first** (a registry existence check only looks at whether the response is HTTP 200, not who owns it). **Before the first deployment** of each language, a human must directly confirm on the relevant registry (PyPI `keycloak-sdk`, npm `@xzawed/keycloak-sdk`, crates.io `keycloak-sdk`, RubyGems `keycloak-sdk`, NuGet `Xzawed.Keycloak.Sdk`, Packagist `xzawed/keycloak-sdk`, etc.) that the deployment name is **unclaimed or owned by you (`xzawed`)** — scoped packages (`@xzawed/keycloak-sdk`) and Maven Central where the groupId belongs to a GitHub account (`io.github.xzawed`) have low collision risk, but PyPI/crates.io/RubyGems, which use short generic names (`keycloak-sdk`), have a relatively higher chance of having been claimed by someone else.
- **Never query/record secret values**: `release-readiness.sh` uses `gh secret list` to confirm only names and existence and never prints values. This document also records no actual token/key values.
- **⚠️ What `release-readiness.sh` cannot see: the registry account behind the credential.** The script is a **repository-side** preflight. A green line means the expected secret *names* appear in `gh secret list` (values are never read) and the local clone has no tag for that `--version` — the registry column is shown, not judged (without `--version`, green also needs the coordinate unpublished). It cannot reach the account state on the other side of the token, and **that layer fails at the publish step — after the tag is already spent and after `version` / real-Keycloak `integration` / `install-smoke` have all passed.**

  Measured once: rust passed readiness and all three gates, then `cargo publish` returned `400 Bad Request: A verified email address is required to publish crates to crates.io` — nothing was published (the coordinate survived; the failure is fail-closed), but the tag was spent for nothing. That is why the verdict reads `✅ 저장소측 OK` ("repo-side OK") and every auth model except Go and PHP shows `ℹ️ 수동 확인`: the line is not permission to publish. PHP's line is measured instead: green = the last confirmed publication is on the mirror, Packagist serves it, `vX.Y.Z` is not there yet (`⚠️` if it is — the split's tag push would fail).

  Before the **first** tag of any language, open the registry account UI and confirm the row below. A dry-run, a green install-harness and a green readiness line do **not** substitute for it.

  | Registry | Account state no local check can see |
  |---|---|
  | **crates.io** (rust) | **Verified email** on the account owning the token · token not revoked · token scopes cover `publish-new` for a crate that does not exist yet |
  | **NuGet** (dotnet) | API key still valid and permitted to push this package id |
  | **npm** (node) | The package must already exist before `npm trust` — hence the bootstrap in §2-B · account-level 2FA · `npm ≥ 11.15.0` |
  | **RubyGems** (ruby) | Pending trusted publisher registered **and not expired** (~12h) · its `environment` value matching `release` · account MFA policy vs. the gemspec's `rubygems_mfa_required` |
  | **PyPI** (python) | Trusted publisher still bound to `python-release.yml` |
  | **Maven Central** (java · kotlin) | Namespace `io.github.xzawed` verified · GPG **public key actually distributed to a keyserver** (not just generated) · Portal token valid · and after a green workflow, the **human Publish click** — the workflow only stages |
  | **Packagist** (php) | `PHP_SPLIT_TOKEN` still has write access to the mirror · Packagist still auto-updating from it (seen only after the split, by `check-php-mirror.sh <X.Y.Z>`) |
  | **Go proxy** (go) | No account exists — for Go the repo-side check genuinely is the whole story, which is why its line stays `✅ 저장소측 OK` |

---

## §6. When a Bad Version Is Already Public

Publishing is irreversible everywhere, but "irreversible" costs a different amount in each registry. Know which situation you are in **before** you push the tag — this table is the reasoning behind the deployment order in §0.

| Registry | What you can do | What that achieves | What it does *not* do |
|---|---|---|---|
| **PyPI** (python) | **Yank** the release — project page → Manage → Releases → Options → Yank | Resolvers skip it; an exact pin (`==0.1.0`) still installs it | Does not free the version number. Deleting a release does not free it either — the filename is burned permanently |
| **npm** (node) | `npm deprecate @xzawed/keycloak-sdk@0.1.0 "reason"` — always available. `npm unpublish` **only within 72 hours** of publishing, and only if no other package depends on it | Deprecate attaches a warning to every install; unpublish removes the version | After an unpublish the same version cannot be republished for 24 hours, and the number stays burned |
| **crates.io** (rust) | `cargo yank --version 0.1.0` (reversible with `--undo`) | New resolutions skip it; existing `Cargo.lock`s can still download it | Deletion is impossible; the version number is permanently taken |
| **RubyGems** (ruby) | `gem yank keycloak-sdk -v 0.1.0` | Removes the version from the index | The version number cannot be reused |
| **NuGet** (dotnet) | **Unlist** — nuget.org → Manage package → Listing, or `dotnet nuget delete <id> <version>`, which unlists rather than deletes | Hidden from search and from floating version ranges | Restoring by exact version keeps working. Unlist is not deletion |
| **Maven Central** (java · kotlin) | **Nothing.** Released coordinates are immutable — no yank, no unlist, no delete | — | Your only remedy is publishing a corrected higher version, plus a public advisory if it is a security issue. This is why the Central Portal's manual Publish step is the real last line of defence: dropping a *staged* deployment costs nothing |
| **Go proxy** (go) | Add a `retract` directive for the bad version to `go/go.mod` and **release a new version containing it** | `go get` and `go list -m -u` then warn about / skip the retracted version | The old version stays in the proxy cache forever and remains fetchable by exact version. A retraction that is never itself released does nothing at all |
| **Packagist** (php) | Delete the `vX.Y.Z` tag in the mirror `xzawed/keycloak-sdk-php`, then trigger an Update on the Packagist page | The version disappears from Packagist's metadata | Composer caches and existing `composer.lock` files are unaffected, and anyone who already installed keeps the code |

**⚠️ Go: never move a `go/v*` tag once it is pushed — go forward only.** The withdrawal row above understates Go, because the proxy cache is not the whole story: `sum.golang.org` is an append-only **transparency log**, and once `github.com/xzawed/KeyCloakSDK/go@vX.Y.Z` is recorded there, the hash of that exact tree is public and permanent. So the obvious instinct — delete the tag, fix the commit, re-push the same tag — does not undo anything. It makes things strictly worse: every consumer who already fetched the module now gets a `checksum mismatch / SECURITY ERROR` from `go get`, which reads as "this module may have been compromised". Leaving a bad version in place and releasing a fixed one with a `retract` directive is the *better* outcome. This is the only registry of the nine where the recovery attempt is more damaging than the original mistake.

**⚠️ Get the incident-response credentials in place before the first release, not during the incident.** The credential that publishes and the credential that withdraws are usually not the same thing:

- **python · node · ruby** publish via OIDC, and this repository stores **no secret at all** for them (`release-readiness.sh` shows `secrets=na`). There is therefore nothing anywhere that can withdraw a release — a yank/deprecate needs an interactive, logged-in account session, and PyPI's yank is web-UI only. Confirm you can log in to pypi.org, npmjs.com and rubygems.org — including 2FA and recovery codes — **before** you publish.
- **rust · dotnet** can yank/unlist with an API token, but those tokens live in GitHub Actions secrets, where you cannot read them back. Keep a usable copy, or make sure you can log in to crates.io and nuget.org.
- **java · kotlin** have no withdrawal mechanism whatsoever. All of your leverage is in the Central Portal staging step, so do not skip the manual review there.
- **php** withdrawal is a `git push --delete` against the mirror repository, and `MIRROR-TAGS-IMMUTABLE` lets only the admin role delete a `v*` tag — use the admin's own access to `xzawed/keycloak-sdk-php`.

---

## §7. Make the First Tag a Release Candidate

All nine registries support prerelease versions, and most resolvers exclude them from ordinary version ranges by default. All nine languages have now published (§5), and **every one of them spent its first tag on a release candidate** — `php-v0.1.0-rc.1` · `py-v0.1.0rc1` · `dotnet-v0.1.0-rc.1` · `rust-v0.1.0-rc.1` · `ruby-v0.1.0.rc1` · `node-v0.1.0-rc.2` · `v0.1.0-RC1` · `kotlin-v0.1.0-RC1` · `go/v0.1.0-rc.1`. Keep doing that for any language added later: a first tag is a **first execution of an irreversible pipeline**, so spend a release candidate on it instead of `0.1.0`. If the OIDC claim does not match or the GPG public key was never distributed, you find that out on `0.1.0-rc.1` and `0.1.0` is still yours to use. Two of the nine proved the point — Rust's account lacked a verified email (§5) and npm's token was the wrong *kind* (§2-B); both passed every gate, were refused at upload, and burned only an RC tag.

| Language | Version to write in the manifest | Tag to push | Resolver behaviour |
|---|---|---|---|
| Python | `0.1.0rc1` (PEP 440 normal form) | `py-v0.1.0rc1` | ⚠️ pip skips prereleases **only when a stable release also exists** — while an RC is the *only* release on PyPI, a bare `pip install keycloak-sdk` falls back to it and installs the RC (measured live on `0.1.0rc1` in a clean container; NuGet and Composer refuse instead). `--pre` or an exact pin opts in explicitly; publishing stable `0.1.0` restores the skip-prereleases default |
| .NET | — (injected from the tag) | `dotnet-v0.1.0-rc.1` | `dotnet add package` skips prereleases unless given `--prerelease` |
| Ruby | `0.1.0.rc1` (a letter in a segment marks it prerelease) | `ruby-v0.1.0.rc1` | `gem install` skips it unless given `--prerelease` |
| Node | `0.1.0-rc.2` (SemVer) | `node-v0.1.0-rc.2` | `^0.1.0` excludes prereleases — see the dist-tag note below |
| Rust | `0.1.0-rc.1` (SemVer) | `rust-v0.1.0-rc.1` | `^0.1.0` excludes prereleases |
| Java | — (injected from the tag) | `v0.1.0-RC1` | Maven has no prerelease concept; this is simply a different, lower-sorting coordinate — and just as immutable |
| Kotlin | `0.1.0-RC1` | `kotlin-v0.1.0-RC1` | Same as Java |
| Go | — (the tag is the version) | `go/v0.1.0-rc.1` | `go get …@latest` prefers released versions and will not select a prerelease |
| PHP | — (the tag is the version) | `php-v0.1.0-rc.1` → mirror tag `v0.1.0-rc.1` | Composer's default `minimum-stability: stable` excludes it; `composer require xzawed/keycloak-sdk:^0.1@rc` opts in |

**npm's dist-tag is handled for you — but read the next paragraph before writing install instructions.** `node-release.yml` derives the dist-tag from the version: a SemVer prerelease (anything containing a hyphen — `0.1.0-rc.1`) publishes under `rc`, a normal version under `latest`. (npm ≥ 11 in fact *refuses* to publish a prerelease under the default tag at all — `publish.js`: `You must specify a tag using --tag when publishing a prerelease version.` — so this derivation is now required, not merely polite. The CI runner installs `npm@latest`, currently 12.x.)

⚠️⚠️ **The very first publish of a package gets `latest` anyway — `--tag` does not prevent it.** Measured on the real registry: `node-v0.1.0-rc.2` published with `--tag rc` (workflow log: `publishing 0.1.0-rc.2 under dist-tag 'rc'`) and npm still produced `dist-tags: {"rc":"0.1.0-rc.2","latest":"0.1.0-rc.2"}`. The `npm-dist-tag` docs do not describe this — they say publishing sets `latest` *unless* `--tag` is used, which is not what happens on a package's first version. The consequence is exactly what §7 exists to prevent: a bare install hands everyone the RC. ⚠️⚠️ **And you cannot undo it.** `npm dist-tag rm @xzawed/keycloak-sdk latest` is refused — `403 Forbidden — DELETE /-/package/@xzawed%2fkeycloak-sdk/dist-tags/latest`, using the very token that had published the package minutes earlier. The `npm-dist-tag` docs say nothing about `latest` being protected; the registry simply is. **So for npm this is not a mistake you fix, it is a state you inherit**: a package whose first release is a prerelease has `latest` pointing at that prerelease until a stable version takes it over, and §7's "an RC must not be the default install" cannot be enforced there. Plan for it — say so in the package README rather than claiming a bare install fails. **Check `npm view <pkg> dist-tags` after any first publish** and do not assume `--tag` was honoured.

⚠️ **What a missing `latest` would do (for reference — it is not this package's situation).** Measured against a synthetic registry serving `dist-tags: {"rc": "0.1.0-rc.1"}` and nothing else, npm does **not** fall back to the prerelease the way pip and Cargo do — it errors:

| consumer form | result |
|---|---|
| `npm install @xzawed/keycloak-sdk` | ❌ `ETARGET — No matching version found for …@*` |
| `"@xzawed/keycloak-sdk": "^0.1.0"` | ❌ `ETARGET` |
| `npm install @xzawed/keycloak-sdk@rc` | ✅ |
| `npm install @xzawed/keycloak-sdk@0.1.0-rc.2` | ✅ |

This is **not** the pip or Cargo behaviour (both fall back to a prerelease when no stable exists) and it is harsher than RubyGems (which resolves nothing rather than erroring). A stable release takes `latest` back and the bare form resolves to it again — which is where node is now. **While only a prerelease exists**, every install instruction for that package must say `@rc` or pin the exact version. Nothing to do by hand — should you ever need to move the pointer yourself, it is `npm dist-tag add @xzawed/keycloak-sdk@<real-version> latest`.

**The GitHub Release prerelease flag is handled for you.** Only three workflows create a GitHub Release — `go-release.yml`, `dotnet-release.yml`, `php-release.yml`. The other six publish to their registries and create none. ⚠️ **That asymmetry is deliberate, so do not "fix" it.** Creating a Release requires `contents: write`; the six that skip it keep their publish job at `contents: read`, and each of `release.yml`, `rust-release.yml` and `kotlin-release.yml` says so on the `permissions:` block. The three that do have a reason the other six do not: Go has **no registry page at all** (the tag *is* the publication, so the Release is the only human-readable record), .NET **attaches the `.nupkg` artifacts**, and PHP publishes through a mirror, so its Release is the only trace left in *this* repository. Making the six symmetric would hand `contents: write` to six more publishing jobs in exchange for cosmetics. Without `--prerelease` GitHub shows an RC as the **Latest release**, and no pipeline can fail on that. They derive the flag in the same `version` job that derives the version — one derivation, threaded like the version itself — and pass `--prerelease=true|false` explicitly, so a corrupted value makes `gh` exit rather than quietly defaulting to "release".

The rule is deliberately not a list of suffixes, because the nine registries spell prereleases four different ways (see the table above) and a list is silently wrong the moment a spelling shifts. Instead: build metadata (`+…`) is stripped first — `1.0.0+incompatible` is a *release* in Go — then a version that is only digits and dots (`0.1.0`, `0.10.0`, `1.2.3.4`) is a release, one containing a hyphen or a letter (`0.1.0-rc.1`, `0.1.0-RC1`, `0.1.0rc1`, `0.1.0.rc1`, `0.1.0-SNAPSHOT`) is a prerelease, and anything matching neither **fails the job** instead of guessing. Failing closed is the right trade here: marking a real `0.1.0` as a prerelease would hide it from `releases/latest`, which is worse than the bug this replaces. `scripts/test/test-release-prerelease.sh` lifts the block straight out of the three workflows, asserts they are byte-identical, and runs it against that table — verifying the shipped logic without burning a tag.

**✅ `release-trigger.sh` handles prereleases — use it, do not skip it.** It validates the version against a **per-language** pattern (`df_version_re` in `scripts/lib/deploy-facts.sh`), so it accepts `0.1.0rc1` for Python and rejects `0.1.0-rc.1` with the expected spelling in the error message. Since the tag↔manifest guard is literal string equality (next note), getting that spelling right is exactly the failure this helper prevents — it is the *most* useful for an RC, not the least. Verified by running it: `sh scripts/release-trigger.sh python 0.1.0rc1` prints an RC advisory block and the `git tag py-v0.1.0rc1` command.
**⚠️ The tag↔version guard is literal string equality** (§1), so for the five manual-bump languages the manifest must carry exactly the spelling in the "Version to write" column — `0.1.0rc1` for Python, not `0.1.0-rc1`; `0.1.0.rc1` for Ruby, not `0.1.0-rc.1`.

**⚠️ An RC still burns its own coordinate.** `0.1.0-rc.1` is as unrepublishable as `0.1.0` — if the RC needs a fix, go to `-rc.2`. And on Maven Central an RC is a permanent public artifact like any other; it protects `0.1.0`, it does not make the upload reversible.
