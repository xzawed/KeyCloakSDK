<!-- doc-budget: max-bytes=9837 -->
# Install-&-Operate Harness

Without a real release (public registry), this harness **installs each language's SDK "as if it were a published package" from a local registry and verifies that it actually operates against a real Keycloak**. Unlike the existing harness (`harness/`), which consumes the SDK via a **source path**, this harness verifies the **install path** of the actual release artifact (manifest, file list, entrypoint, metadata, dependency resolution).

- Exact per-language commands (authoritative source): [`publish/*.sh`](publish/). The scripts are the SSOT; do not keep a second copy of the recipe in prose.

## Running

```bash
cd harness/install
./install-verify.sh                                  # all 9 languages; version per language (see below)
./install-verify.sh go python                        # a subset
./install-verify.sh --version 0.2.0 node             # verify a specific release version
PKG_VER=0.2.0 ./install-verify.sh node               # same, via the environment
```

**The version is part of what is being verified.** `--version` (or `PKG_VER`) is threaded through every
publish and consume step, so the harness publishes *that* version to the local registry and installs
*that* version in the clean consumer. The release workflows pass the tag suffix here — without it a
green run on a `v0.2.0` tag would certify `0.1.0`. The languages whose `df_bump_mode`
(`scripts/lib/deploy-facts.sh`) is `manual` build from their manifest
(python · node · rust · ruby · kotlin) and fail loudly if the requested version does not match it;
the `auto` ones override the version at build time (java · dotnet · go · php) and would otherwise pass while
testing the wrong artifact. Without `--version`, `manual` languages verify their manifest version and `auto`
ones verify `0.1.0`; `scripts/test/test-install-verify.sh` checks both lists here against that function.

Output: `report/INSTALL-MATRIX.md` (per-language step-status table) + `report/signals/<lang>.install.json` (raw signals). Both are git-ignored (generated artifacts).

**A single language's failure is isolated** — it is recorded as `error` in that language's signal and the remaining languages still run. Isolation is not tolerance, though: `install-verify.sh` judges the matrix with `--strict` at the end and **exits non-zero if any language's row is ✗**, so a failing language turns the job RED (the matrix is the result carrier, not the verdict). This matters beyond the nightly run — `install-smoke` is a pre-publish gate for all nine release workflows.

## Pipeline (4 steps per language)

```
A. Publish   publish/<lang>.sh builds the actual release artifact → publishes it to the local registry.
B. Install   consume/<lang>.Dockerfile (files only) → the runtime entrypoint consume/<lang>-run.sh, on
             install-net: installs from the registry → **asserts where the SDK actually came from** →
             runs the quickstart smoke → boots the harness app.
             State is recovered via marker files (installed.ok, quickstart.ok) under the host-mounted /status.
C. Operate   re-runs the existing conformance.mjs (26 contract checks) + security/probe.mjs (9 JWT probes) against the installed-package app.
D. Report    report/install-matrix.mjs turns signals/*.install.json → INSTALL-MATRIX.md.
```

**Maximum reuse**: the app code (`harness/apps/<lang>`), conformance, security, and the Keycloak realm are reused as-is, and **only the dependency-resolution source** changes from a source path to the local registry. Pass/fail therefore means exactly "does the published package actually install and operate?"

⚠️ **Provenance is asserted, not assumed** (issue #167). Five languages (python · java · kotlin · php · go) *add* the local source while leaving the public registry enabled, because pinning every transitive dependency to the local registry would stop testing the real consumer path. That means a package with the same coordinate **and the same version** on the public registry can satisfy the install — so a broken local artifact would still go green, and the harness would silently be verifying the public package instead of the one just built. Measured, not hypothesized: with the local index unreachable, `pip install "keycloak-sdk==0.1.0rc1"` succeeds from `files.pythonhosted.org` and exits 0. Each of those five `*-run.sh` scripts therefore records the actual download source to `/status/provenance.txt` (pip `--report` · Maven `_remote.repositories` · Gradle `--info` · `gem install -V` · `composer.lock` `dist.url` · file-GOPROXY presence) and **only writes `installed.ok` when it points at the local registry**. The other four (node · rust · dotnet · ruby) also isolate structurally (Verdaccio scope without uplink · cargo source replacement · NuGet `packageSourceMapping` · `gem install --clear-sources`, which drops the public source for the SDK coordinate and installs its runtime dependencies afterwards) — but **structural isolation is not a substitute for the assertion, and node and rust carry both**. ⚠️ **Keep the two axes apart**: the isolation model is 5 add-source / 4 structural, while provenance is recorded and asserted by **all nine** legs (npm `--json` `resolved` · dotnet `.nupkg.metadata` `source` · ⚠️ **rust records cargo's log lines**, not `cargo metadata` — under source replacement that field reports the crates.io index whether or not the crate came from there, so it was rejected as the observation point). Dotnet has a `PROVENANCE_OK` path too: the observation point is the `source` field of `.nupkg.metadata`, and `$REG` is the full index URL, so the gate compares by **exact match** (not the origin-prefix match the other languages use). `scripts/test/test-harness-registries.sh` guards that both the record and the assertion stay in place for all nine (`assert_eq "9" "$prov_langs"`), and it also rejects the shapes that would make the gate vacuous.

## Per-language local registry (hybrid = ecosystem-native local)

`$PKG_VER` below is the version under verification. ⚠️ **There is no single default.** With neither `--version` nor `PKG_VER` set, the version is derived **per language** from that language's manifest (`node scripts/check-versions.mjs --list`, fail-closed); only `go`, `php` and `java` fall back to `0.1.0`, because their published version comes from the tag or is injected at build time (`ver_for_lang` in `lib/verify-lib.sh` owns this). Every command pins it
**exactly** — a range would let the consumer resolve some other version still sitting in the local
registry, which is precisely what this gate must not allow.

| Language | Local source | Consumer's real command (only the source URL is local) |
|---|---|---|
| node | Verdaccio (real npm protocol) | `npm install @xzawed/keycloak-sdk@$PKG_VER --registry …` |
| python | pypiserver (PEP 503 simple) | `pip install "keycloak-sdk==$PKG_VER"` (+`PIP_EXTRA_INDEX_URL`) |
| go | file GOPROXY (directory volume) | `GOPROXY=file:///proxy,… go get …/go@v$PKG_VER` |
| dotnet | BaGetter (NuGet V3) | `dotnet add package Xzawed.Keycloak.Sdk --version $PKG_VER` |
| java | nginx static staged .m2 | POM: `keycloak-sdk-bom:$PKG_VER` (import) + `keycloak-sdk` |
| ruby | static gem repo (generate_index) | `gem install keycloak-sdk --version $PKG_VER --clear-sources --source … --ignore-dependencies` (deps installed afterwards from the public source) |
| php | Satis (static type:composer) | `composer require xzawed/keycloak-sdk:$PKG_VER` |
| rust | cargo-local-registry (source replacement) | `cargo build --offline` (Cargo.toml `keycloak-sdk="$PKG_VER"`) |
| kotlin | nginx static staged .m2 (mvn-repo-kotlin) | Gradle: `maven { url }` + `keycloak-sdk-kotlin:$PKG_VER` (transitive deps from Central) |

Files the consume container reads rather than commands it runs — the two Java POMs,
`consume/kotlin-app/build.gradle.kts`, and `quickstart/rust/Cargo.toml` — cannot interpolate an
environment variable, so their run scripts substitute the SDK coordinate's version at container start
and **fail closed** if the substitution does not match (a changed manifest layout must not silently
fall back to the baked-in literal).

Host ports are never fixed: all publish `127.0.0.1::<port>` and `install-verify.sh` reads Docker's pick back (`published_port`, `lib.sh`) to poll health. go and rust mount a directory volume into the consume container instead of running a registry service.

## Reading the report (INSTALL-MATRIX.md)

| Column | Meaning |
|---|---|
| artifact | The actual release artifact built successfully |
| publish | Published to the local registry successfully |
| install | The consume container installed from the registry successfully (marker installed.ok) |
| quickstart | The quickstart smoke succeeded with the installed package (marker quickstart.ok) |
| app-boot | The harness app booted and responded to healthz |
| conformance | Contract-conformance checks passed / total (out of 26) |
| security | JWT hardening probes defended / total (out of 9) |
| notes | Failure reason (error) |

## ⚠️ Notes

- **All containers use an Alpine/musl base** — this avoids the gotcha where the Windows Docker Desktop built-in DNS proxy hands the registry's CNAME chain back to a Debian/glibc resolver as a failure. On install-net, consumers resolve the registry by **service name** (embedded DNS).
- **Local Windows**: the lightweight pure-language ones (node, go, python) are recommended for local runs. The heavier languages (java, dotnet, ruby, php, rust) have long build times, so CI is recommended first.
- **CI**: the `install-all` job in [.github/workflows/harness.yml](../../.github/workflows/harness.yml) runs nightly, on demand and on a PR changing what it reads ([`harness-pr-legs.mjs`](../../scripts/harness-pr-legs.mjs) decides), uploading `INSTALL-MATRIX.md` + `signals/` as artifacts.
- Deploying to real registries is still human-gated ([DEPLOY.md](../../DEPLOY.md)) — this harness serves as the final verification before release.
