---
paths:
  - "dotnet/**"
  - "harness/apps/dotnet/**"
  - "harness/install/consume/dotnet*"
  - "harness/install/consume/dotnet/**"
  - ".github/workflows/dotnet-*.yml"
---
<!-- doc-budget: max-bytes=7355 -->
<!-- 7338 → 7355 (2026-12-18, +17B). 규약 (2) — 사람 판정으로 의존성 표가 CLAUDE.md 에서 docs/governance/dependencies.md 로 옮겨 갔고, 그 표를 가리키는 경로가 길어졌다. -->
<!-- 7323 → 7338 (2026-11-13): 래칫 조건 (1) — 교환이다. 툴체인 첫 줄 「(⚠️ this line claimed SDK 10; measured 8.0.424)」와
     「3.0.0 is net10-only, so net8.0 stays on the 2.x line」은 net8.0;net10.0 다중 대상 뒤 거짓이 됐다(SDK 10 이 필요하고 두 대상이
     2.x 다). 그 자리를 다시 재는 명령(`doctor.mjs dotnet` · `dotnet --list-runtimes`)이 붙은 참인 문장으로 바꿨다. 「local is
     SDK 10」 해명 산문 한 문장을 지워 먼저 지불했다(초안 +59B → +15B). -->
<!-- 7135 → 7323 (2026-10-29): 래칫 조건 (1) — 교환이다. 「it cannot be turned off short of abandoning ConfigurationManager」는
     거짓이 됐다: 강제 재조회는 이제 SDK 가 돌린다(ForcedRefetchConfigurationManager — IdentityModel 의 매니저는 그것을 배경에서
     돌려 요청한 첫 토큰이 IDX10503 으로 거부됐다). 그 절을 지우고 참인 이유(RequestRefresh 는 이유를 싣지 않는다)와, 다시 재는
     시험(JwksKeyRotationTests)을 가리키는 함정 한 문장으로 바꿨다. 압축으로 먼저 지불했다(초안 +206B → +188B). -->
<!-- 7064 → 7135 (2026-10-05): 래칫 조건 (1) — 교환이다. 「The Duende.IdentityModel extension methods do not throw
     (check resp.IsError) … read the error code from resp.Json["error"]」는 거짓이었다: IntrospectTokenAsync 는 던지고
     (InitializeAsync), IsError·AccessToken 같은 getter 는 짝 없는 서로게이트 이스케이프에서 InvalidOperationException 을
     던져 SDK 밖으로 샜다(실측). 그 문장을 지우고, 판정을 다시 재는 시험(UndecodableResponseTests)과 읽는 자리
     (AuthClient.TryDecode)를 가리키는 문장으로 바꿨다. 압축으로 먼저 지불했다(초안 +115B → +71B). -->

# C#/.NET rules

## Toolchain

**SDK 10+** builds both targets (`net8.0;net10.0` — `node scripts/doctor.mjs dotnet` checks it); the `net8.0` tests also need the **.NET 8 runtime** (`dotnet --list-runtimes`). Commands run from `dotnet/`; `-f net8.0` runs one target.

```bash
cd dotnet && dotnet build                                       # warnaserror · Nullable · AnalysisLevel 8.0
cd dotnet && dotnet test --filter "Category!=Integration"       # unit. No Docker
cd dotnet && dotnet test --filter "Category=Integration"        # integration E2E. Needs Docker (KC 26.6)
cd dotnet && dotnet format Keycloak.Sdk.sln --verify-no-changes
cd dotnet && dotnet pack src/Xzawed.Keycloak.Sdk/Xzawed.Keycloak.Sdk.csproj -c Release   # release build check
```

- A single test: `dotnet test --filter "FullyQualifiedName~<TestName>"`
- **Coverage happens in two stages.** Collection is the coverlet **collector**; the verdict is `scripts/check-coverage.mjs` (the SSOT for the exclusion filters is `dotnet/coverlet.runsettings`):
  ```bash
  cd dotnet && dotnet test --filter "Category!=Integration" \
    --collect:"XPlat Code Coverage" --settings coverlet.runsettings --results-directory /tmp/cov
  node ../scripts/check-coverage.mjs /tmp/cov --min-line 90 --min-branch 85
  ```
  ⚠️ **The numbers are not written here.** `check-coverage.mjs` prints lines, branches and the headroom on every run — read them from it. Every figure ever transcribed into this line went false as the denominators moved, while the rule around it still read as verified.
- Releasing goes `dotnet-v*` tag → `dotnet-release.yml` (human approval gate). The `integration` job is in `needs:` ahead of publishing.
- The solution uses the old format, `Keycloak.Sdk.sln` — newer SDKs default to `.slnx`. `AnalysisLevel=8.0` pins the analyzer band so a locally-installed SDK newer than CI's cannot introduce warnings CI never sees. `GenerateDocumentationFile` and the packaging props are conditioned on `IsTestProject != true` — without that, the test projects fail the build with CS1591.

## Two coverage traps

- ⚠️ **Do not use the coverlet **msbuild** integration.** It flushes hits on `ProcessExit`, and VSTest waits only briefly for the process to exit, so on a slow run you get a report where the denominator survives but **the numerator alone is 0**. Its built-in threshold gate reports that in **exactly the same words** as a genuine drop (re-running the same commit passed). The collector flushes on `SessionEnd`, so it has no such path, and `check-coverage.mjs` **looks at the numerator and the denominator separately** (`lines-valid>0` with `lines-covered==0` is a measurement failure, not a drop).
- ⚠️ **Read the headroom on the branch gate as a count, not as a percentage.** The denominator is small enough that a single `if` without an `else` can break the gate. That is why `check-coverage.mjs` prints `브랜치 여유: N개` ("branch headroom: N") on every run. **Seeing 0% and lowering the threshold is precisely the wrong response.**

## admin surface

- ⚠️ **`Raw` is a typed client, so it only covers users, groups and realm-read.** For every other operation, this SDK's idiom is for the facade to implement it directly against the raw Admin REST API (`SendRawAsync` / `GetJsonAsync`) — do not stop just because a new admin operation is missing from the typed client. Currently 25/25.
- ⚠️ **Namespace shadowing**: inside `Xzawed.Keycloak.Admin`, `new KeycloakClient(http)` binds to the facade (whose ctor is private) and gives CS1729 — the alias `using KcAdminClient = Keycloak.AuthServices.Sdk.Admin.KeycloakClient;` is required.
- `CreateUserAsync` returns void, so take the id from `CreateUserWithResponseAsync` plus the `Location` header.
- ⚠️ **`POST /admin/realms` (creating a new realm) is master-realm only** — a service account in any realm gets a 403. The E2E verifies it with the master bootstrap admin.

## Library gotchas

- ⚠️ **`JsonWebTokenHandler.ValidateTokenAsync` does not throw on failure** — checking `result.IsValid` is mandatory. Its defaults are not safe either: `ValidAlgorithms` is `null` (everything allowed), so pin `["RS256"]`; `ClockSkew` 5 minutes → 30 seconds; `RequireExpirationTime=true`. **Test trap**: `CreateToken` injects `exp` automatically, so a no-exp test needs `SetDefaultTimesOnTokenCreation=false`.
- ⚠️ **A forged signature triggers a JWKS refetch — of all nine languages, .NET is the only one where that happens.** `Microsoft.IdentityModel` reads a signature failure as a key-rotation signal, calls `RequestRefresh()` and retries; the call names no reason, so it cannot be turned off without giving up rotation refresh. The SDK runs that refetch (`ForcedRefetchConfigurationManager`): `ConfigurationManager` ran it in the background and the token that asked failed (`JwksKeyRotationTests`). The only thing limiting the actual damage is `RefreshIntervalSeconds` (30 seconds) — measured: 6 forgeries → 1 extra fetch. **Do not change the test to "0 times"** — that would assert something this SDK does not do.
- ⚠️ **An expiring `HttpClient.Timeout` raises `TaskCanceledException`, not `HttpRequestException`** — catch and convert it at the boundary with `catch (OperationCanceledException ex) when (ex.InnerException is TimeoutException)`.
- ⚠️ **Duende reports errors in the response, not by throwing — but its getters decode lazily**: `IsError`, `AccessToken`… and `IntrospectTokenAsync` throw `InvalidOperationException` on an unpaired surrogate escape; read via `AuthClient.TryDecode` (`UndecodableResponseTests`). A 401 is `ErrorType=Http`. No PKCE (generate it); logout is a manual POST.
- ⚠️ **A `record`'s generated `ToString()` exposes every token and secret** — `TokenSet` and `KeycloakConfig` mask them with a `ToString()` override plus a `JsonConverter<T>`. **But Serilog's `{@}` destructuring reads the raw properties directly and bypasses the masking, so never write those two types with `{@}`.**
- ⚠️ **`AddKeycloak(config)` also registers `KeycloakConfig` as a singleton** — a consumer who adds their own `AddSingleton<KeycloakConfig>` makes the resolution ambiguous.

## Dependency and structural decisions

- ⚠️ **`Keycloak.AuthServices.Sdk` 2.7.0 is net8.0-only (3.0.0 net10-only): both targets stay on 2.x, net8.0 is the floor** — its `*Representation` types are public API. Anything below the `DI.Abstractions` floor that line requires is a hard NU1605 error; the floor and the reasoning are in the csproj comment beside the pin.
- ⚠️ **Keep-net8 closes `DI.Abstractions` majors above 9.x and `SourceLink.GitHub` above 10.x** — take patches; why: csproj comments by the pins. The DI pin lives only in the `docs/governance/dependencies.md` table.
- **`IHttpClientFactory` is deliberately not used** — a single long-lived `HttpClient` plus `PooledConnectionLifetime` (5 minutes) avoids stale DNS. This is a library used without DI, so it does not force a factory lifecycle onto the consumer.
- The glue between `admin` and `auth` is `ITokenProvider` alone (`AuthClient : ITokenSource` is the default source) — §4 isomorphic.
