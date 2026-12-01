<!-- doc-budget: max-bytes=13435 -->
<!-- 13256 → 13435 (2026-12-01, +179B). 규약 (1) — 증가분이 기계 검증을 사 온다: Layout 에 빠진 최상위 `lib/`(#1210)를
     더하고 `scripts/test/test-harness-readme-layout.sh` 가 최상위 노드 집합을 트리와 대조한다(등록부 H7-harness-readme-vs-tree).
     install/ 줄의 하위 목록도 실제 디렉터리(lib/ · quickstart/ · report/)로 채웠다. -->
# Virtual-User Test Harness

A **virtual-user load / regression testing + comprehensive verification & scoring harness** for the polyglot Keycloak SDK (Go/C#/Node/Python/Java/PHP/Rust/Ruby/Kotlin — 9 languages). It brings up a real Keycloak 26.6 (`it-realm` — the same realm as the per-language integration tests) via Docker Compose, and exposes sample apps written with each language's SDK to the same spec (all 9 languages complete, [`contract/CONTRACT.md`](contract/CONTRACT.md) v2) over a common HTTP contract, verifying along two axes: (1) a k6-based driver measures and compares isomorphic load scenarios (legacy `run.sh`), and (2) it runs contract conformance, security-hardening probes, and each SDK's own suite (unit + coverage + lint) per language and aggregates them into a 4-dimensional score (`verify.sh` → `report/SCORECARD.md` — see the "Verification & Scoring" section below).

Each app consumes the SDK through that language's **idiomatic framework** — so the performance measurements are not pure SDK cost but "SDK-in-idiomatic-app" (framework overhead included) measurements.

| Language | Framework | App directory | Host port |
|---|---|---|---|
| go | net/http | [`apps/go/`](apps/go/) | 8090 |
| dotnet | ASP.NET Core | [`apps/dotnet/`](apps/dotnet/) | 8091 |
| node | Express 5 | [`apps/node/`](apps/node/) | 8092 |
| python | FastAPI | [`apps/python/`](apps/python/) | 8093 |
| java | Spring Boot | [`apps/java/`](apps/java/) | 8094 |
| php | Slim 4 | [`apps/php/`](apps/php/) | 8095 |
| rust | axum | [`apps/rust/`](apps/rust/) | 8096 |
| ruby | Sinatra 4 (Puma) | [`apps/ruby/`](apps/ruby/) | 8097 |
| kotlin | Ktor(Netty) | [`apps/kotlin/`](apps/kotlin/) | 8098 |

Every app uses container-**internal 8090** (to simplify the contract), and only maps differently to the host as 8090–8098.

> **Host ports are overridable, and the defaults above are what you get when you override nothing.** Keycloak publishes `HARNESS_KC_PORT` (default 8080) and each app publishes `HARNESS_PORT_<LANG>` (defaults 8090–8098). Set them when another process already holds a port: `HARNESS_KC_PORT=18080 ./verify.sh ruby`. Nothing in the verification path depends on the host port — conformance, security probes and k6 all reach the apps over the compose network (`http://app-<lang>:8090`), and `run.sh`/`verify.sh` read the actual host port back with `docker compose port`. Publishing exists for humans with a browser.

> ⚠️ **App build images use an Alpine (musl) base.** With Debian/glibc build images, Docker Desktop's (Windows) built-in DNS proxy returns the package registries (nuget/pypi/maven, and npm's Fastly CNAME chain) to the glibc resolver as failures, so `dotnet restore`/`pip install`/Maven downloads get blocked by DNS errors. The musl resolver works fine in the same environment and has no problems on Linux-native Docker (CI) either, making this the fundamental fix that works portably without per-host `extra_hosts`/IP pinning (the shared compose file has no hardcoded IPs).

## Layout

```
harness/
├─ docker-compose.yml     # keycloak(default) + app-{go,dotnet,node,python,java,php,rust,ruby,kotlin}(profile: apps)
├─ keycloak/
│  └─ harness-realm.json  # reuses go/testdata/it-realm-realm.json (realm import)
├─ contract/
│  └─ CONTRACT.md         # common HTTP contract (source of truth, v2) — every language app implements it identically
├─ apps/
│  ├─ go/                 # Go sample app (net/http)
│  ├─ dotnet/             # C# sample app (ASP.NET Core)
│  ├─ node/               # Node sample app (Express 5)
│  ├─ python/             # Python sample app (FastAPI)
│  ├─ java/               # Java sample app (Spring Boot)
│  ├─ php/                # PHP sample app (Slim 4)
│  ├─ rust/               # Rust sample app (axum)
│  ├─ ruby/               # Ruby sample app (Sinatra 4, served by Puma)
│  └─ kotlin/             # Kotlin sample app (Ktor/Netty)
├─ driver/                # k6 load driver (scenarios.js)
├─ conformance/
│  └─ conformance.mjs     # contract-conformance checks (per-endpoint asserts from CONTRACT.md) → signals/<lang>.conformance.json
├─ security/
│  └─ probe.mjs           # JWT-validation hardening attack probes (alg=none·HS/RS confusion·flood, etc.) → signals/<lang>.security.json
├─ suites/
│  ├─ run-suite.sh        # orchestrator that runs each language's suites/<lang>.sh
│  └─ <lang>.sh           # runs each SDK's own unit tests + coverage + lint in the toolchain image → signals/<lang>.suite.json
├─ report/
│  ├─ score.mjs           # 4-dimensional weighted scoring → SCORECARD.md
│  ├─ aggregate.mjs       # (for the legacy run.sh) k6 results → RESULTS.md
│  └─ signals/            # conformance/security/suite signal JSON (generated, not committed)
├─ lib/
│  └─ build-retry.sh      # Docker build retry, sourced by every script that builds (never run directly)
├─ run.sh                 # legacy: k6 performance comparison only (one command) → report/RESULTS.md
├─ verify.sh              # comprehensive pipeline: KC→apps→conformance+security+k6→suites→score → report/SCORECARD.md
└─ install/               # the Install-&-Operate harness — its own README, compose.install.yml,
                          # install-verify.sh, lib/, publish/, consume/, quickstart/, registries/, report/
                          # (committed; see below)
```

## Usage (legacy — k6 performance comparison only)

A one-command pipeline — `run.sh` brings up Keycloak (waiting for health) → builds and starts each language app (waiting for healthz) → runs the k6 load (containers inside the compose network) → aggregates the report → runs compose down, in that order, and exits non-zero if the functional gate (checks 100%) fails. Use it **when you only need k6 performance measurement/comparison** — for comprehensive verification that also includes conformance/security/suite/scoring, use `verify.sh` below.

```bash
cd harness
./run.sh go                                    # run just the Go app → report/RESULTS.md (go is also the default)
./run.sh go dotnet node python java            # run and compare 5 languages (legacy targets) sequentially — any of the 9 languages can be passed as args
cat report/RESULTS.md                          # functional correctness gate + cross-language performance table
```

`report/RESULTS.md` produces both (1) a **functional correctness gate** (each language's checks PASS rate — 100% required, exits non-zero if below) and (2) a **performance comparison table** (validate p95 · admin CRUD p95 · RPS · error rate). The performance numbers are for measurement/comparison (not enforced thresholds) and, as noted above, include framework overhead — they are relative comparison values that vary by host/load.

The resulting `report/RESULTS.md` (and the `report/<lang>.json` k6 summaries) are generated artifacts and are not committed (`report/.gitignore`).

Running the steps manually (for debugging):

```bash
docker compose up -d keycloak                  # bring up only Keycloak (including realm import)
docker compose --profile apps up -d --build    # bring up the language sample apps too
docker compose down -v
```

## Verification & Scoring (verify.sh)

`verify.sh` includes the k6 performance comparison but is a broader **comprehensive verification & scoring pipeline** — it aggregates, with a language-neutral scorer, whether each language SDK implements the contract correctly (functional), validates JWTs safely (security), keeps its own tests green (coverage/quality), and how completely it implements the contract surface (isomorphism approximation, with performance to follow), producing `report/SCORECARD.md`.

```bash
cd harness
./verify.sh go dotnet node python java php rust ruby kotlin   # all 9 languages (this same 9 is also the default)
./verify.sh go node                                     # just 1–2 languages for a local smoke test
cat report/SCORECARD.md
```

Pipeline stages (repeated per language): bring up Keycloak once (wait for health) → build and start each language app (wait for healthz) → **conformance** ([`conformance/conformance.mjs`](conformance/conformance.mjs), per-endpoint asserts from CONTRACT.md v2) → **security** ([`security/probe.mjs`](security/probe.mjs), JWT-validation hardening attack probes — alg=none · HS/RS confusion · unknown/missing kid · malformed · flood, etc.) → **k6 performance** (`driver/scenarios.js`, inside the compose network) → stop the app → after all languages complete, **suites** ([`suites/run-suite.sh`](suites/run-suite.sh), runs each SDK's own unit tests + coverage + lint in the language toolchain image — not a reimplementation) → **score** ([`report/score.mjs`](report/score.mjs)). A single language's failure does not stop the others, but read the two halves precisely. **`<lang>.error.json` is written only for a build/up failure or a healthz timeout** — a conformance or security probe failure leaves no `error.json` and shows up in that language's signal file instead. And `|| true` is on three lines (cleanup, chmod, k6), not "throughout": since the fail-closed pass, **`verify.sh` exits 1 if any language failed**, which is what makes the nightly `score-all` job go red.

### 4-dimensional Scorecard

| Dimension | Weight | Source signal | Formula |
|---|---|---|---|
| functional | 30% | `signals/<lang>.conformance.json` `{passed,failed,checks[]}` | `passed / (passed+failed) * 100` |
| security | 30% | `signals/<lang>.security.json` `{defended,total,probes[]}` | `defended / total * 100` |
| coverage/quality | 20% | `signals/<lang>.suite.json` `{coverageLine,coverageBranch,lintClean,ran,unit,testsPassed}` | **0 unless `ran && testsPassed === true`** (fail-closed — a broken suite must not still earn full coverage marks); then for languages where branch is measured (>0), `line*0.6+branch*0.3+lint*0.1`; for unmeasured languages, fall back to `line*0.9+lint*0.1` (so as not to penalize the unmeasured with 0%) |
| performance/isomorphism (perfiso) | 20% | `report/<lang>.json` (k6 summary, `validate_duration` p95) + conformance pass rate | `perf*0.5 + iso*0.5` when k6 data is present; otherwise `iso` only (no penalty for unmeasured languages). `perf = min(100, (bestP95 / p) * 100)` — fastest language scores 100, one k× slower scores 100/k |

The overall score is the weighted sum of the 4 dimensions; grades are `overall≥90 → A` · `≥80 → B` · `≥70 → C` · otherwise `D`. `report/SCORECARD.md` contains a table sorted by overall score descending, plus per-language rule-based remediation feedback (which probe failed, which coverage is lacking, etc.).

> **Performance/isomorphism (20%)** is wired to k6. `score.mjs` reads the k6 summary at `report/<lang>.json`, extracts `metrics.validate_duration.values["p(95)"]`, and scores each language relative to the fastest in the run (`perf = min(100, (bestP95 / p) * 100)`). The dimension is then `perf * 0.5 + iso * 0.5` (iso = conformance pass rate). Languages with no k6 data fall back to isomorphism only — no penalty for unmeasured languages. Missing signals (e.g., app build failure) are scored as 0 without crashing.

### Signal files (`report/signals/`)

Generated artifacts (not committed, `report/.gitignore`) that `verify.sh`/`suites/run-suite.sh` write per language and `score.mjs` reads:

- `<lang>.conformance.json` — produced by conformance.mjs (§functional)
- `<lang>.security.json` — produced by probe.mjs (§security)
- `<lang>.suite.json` — the last-line JSON from `suites/<lang>.sh` (§coverage/quality — scored as above). Falls back to `{"ran":false}` if `suites/<lang>.sh` is missing or violates the convention (a single last line of JSON). On a test failure `<lang>.suite.raw` also keeps the captured run (`___SUITE_LOG_*`); `run-suite.sh` prints its failure lines to the job log.
- `<lang>.error.json` — an isolated record written on app-build/startup failure (that language then skips conformance/security/k6 and may only reflect coverage/quality).

### Execution scope — CI first, local for smoke

Running the full `verify.sh` across 9 languages is heavy (tens of minutes). **CI is the primary execution vehicle** — the `score-all` job in `.github/workflows/harness.yml` runs the full 9 languages nightly, on demand and on a PR changing what it reads (rule: [install/README.md](install/README.md)), and uploads `SCORECARD.md` + `report/signals/` as artifacts. **Locally (especially on Windows Docker Desktop) limit it to a 1–2 language smoke.**

A **scheduled** run failing on an upstream download refusal (Maven Central 429/absent, Gradle plugin portal, GitHub zipball 5xx — `scripts/harness-upstream-signature.mjs`) has its failed jobs re-run **once** on a new runner (`.github/workflows/harness-rerun.yml`); other failures stay red.

## Contract

Every language sample app implements the endpoints, request/response schemas, and error mappings defined in [`contract/CONTRACT.md`](contract/CONTRACT.md) identically (only the port differs via `APP_PORT`; v2 adds auth extensions, 5 admin resources, and error paths). The k6 driver, conformance, and security probes all need to know only this single contract to drive and verify every language app identically.
