#!/usr/bin/env sh
# check-dependabot-updates.mjs 의 자가테스트 — 네트워크 없이 판정 함수와 진입점을 태운다.
#
# 검사 대상은 「지금 Dependabot 이 건강한가」가 아니라 **이 장치가 거짓 초록을 내지 않는가**다. 대상별 마지막
# 실행이 실패인데 초록이거나, 응답이 목록이 아닌데 「실패 없음」이 되거나, Dependabot 이 꺼졌는데 조용하면 있으나
# 마나다(등록부 dependabot-updater-failure-blind — 실측 2026-11-14: ruby bundler 업데이트가 09-17 부터 매주
# 실패했고 어떤 CI 에도 닿지 않았다).
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
SH="$DIR/../check-dependabot-updates.mjs"

NOW='2026-11-14T12:00:00Z'
# 모듈 경로를 **인자로 넘기지 않는다** — 그 값이 process.argv[1] 이 되어 진입점 가드가 main() 을 돌린다
# (네트워크를 때린다). scripts/ 로 cd 한 뒤 cwd 상대 지정자로 import 한다. 출력이 비면 즉시 죽는다 — 모듈
# 로드에 실패해 양쪽이 빈 문자열이 되면 비교가 공허하게 통과한다.
verdict() { # <runs-json> → 첫 줄 "targets=N", 이어서 실패 줄들(없으면 "(초록)") · 던지면 "THROW …"
  _o="$(cd "$DIR/.." && printf '%s' "$1" | NOW="$NOW" node -e '
    import("./check-dependabot-updates.mjs").then(({ updatesVerdict }) => {
      let s = ""
      process.stdin.on("data", (d) => (s += d)).on("end", () => {
        let v
        try { v = updatesVerdict(JSON.parse(s), Date.parse(process.env.NOW)) } catch (e) { process.stdout.write("THROW " + e.message); return }
        process.stdout.write("targets=" + v.targets + "\n" + (v.failing.join("\n") || "(초록)"))
      })
    })')"
  if [ -z "$_o" ]; then
    printf 'FATAL: updatesVerdict() 가 빈 출력을 냈다 — 모듈 로드 실패로 테스트가 공허해진다\n' >&2
    exit 1
  fi
  printf '%s' "$_o"
}
run() { # <제목> <결론> <생성 시각> [상태] → 실행 하나(gh run list --json 의 모양)
  printf '{"databaseId":7,"status":"%s","conclusion":"%s","createdAt":"%s","displayTitle":"%s"}' "${4:-completed}" "$2" "$3" "$1"
}

# ── 1. 건강하면 초록이고, 대상을 센다 ──────────────────────────────────────
OK="[$(run 'bundler in /ruby - Update #1' success 2026-11-12T23:33:22Z),$(run 'npm_and_yarn in /node - Update #2' success 2026-11-13T01:00:00Z)]"
assert_contains "$(verdict "$OK")" '(초록)' '대상마다 마지막 실행이 성공이면 초록'
assert_contains "$(verdict "$OK")" 'targets=2' '대상 둘을 센다'

# ── 2. 실측 모양 — 대상의 마지막 실행이 실패면 빨갛고, 그 대상을 이름으로 말한다 ─────────
RED="[$(run 'bundler in /ruby - Update #1699586708' failure 2026-11-12T23:33:22Z),$(run 'bundler in /ruby - Update #1684162671' success 2026-11-05T23:33:35Z),$(run 'npm_and_yarn in /node - Update #3' success 2026-11-13T01:00:00Z)]"
assert_contains "$(verdict "$RED")" 'bundler in /ruby — 마지막 실행이 failure' '마지막 실행이 실패인 대상을 이름으로 말한다'
assert_not_contains "$(verdict "$RED")" 'npm_and_yarn' '건강한 대상은 말하지 않는다'
assert_not_contains "$(verdict "$RED")" '(초록)' '⚠️ 마지막 실행이 실패면 초록이 아니다(이 장치가 있는 이유)'
for _c in startup_failure timed_out; do
  assert_not_contains "$(verdict "[$(run 'pip in /python - Update #4' "$_c" 2026-11-13T00:00:00Z)]")" '(초록)' "$_c 도 실패다"
done

# ── 3. 회복하면 풀린다 — 옛 실패가 영구 빨강으로 남으면 곧 무시당한다 ──────────────
BACK="[$(run 'bundler in /ruby - Update #1' failure 2026-11-05T23:33:35Z),$(run 'bundler in /ruby - Update #2' success 2026-11-12T23:33:22Z)]"
assert_contains "$(verdict "$BACK")" '(초록)' '실패 뒤 성공이면 초록'

# ── 4. 한 의존성만 겨눈 실행(보안 업데이트 · 개별 업데이트)은 그 디렉터리 대상으로 접힌다 ───────
# 실측: 10-31 의 `npm_and_yarn in /node for minimatch` 셋은 security_update_not_possible 이었고 그 뒤 정기
# 실행이 성공했다. 접지 않으면 그 제목은 다시 오지 않아 영구 빨강이 된다.
SEC="[$(run 'npm_and_yarn in /node for minimatch - Update #1668382982' failure 2026-11-10T19:00:13Z),$(run 'npm_and_yarn in /node - Update #5' success 2026-11-12T01:00:00Z)]"
assert_contains "$(verdict "$SEC")" '(초록)' '단건 실패 뒤 그 디렉터리의 정기 실행이 성공하면 초록'
assert_contains "$(verdict "$SEC")" 'targets=1' '단건 제목은 디렉터리 대상 하나로 접힌다'
SEC2="[$(run 'npm_and_yarn in /node - Update #5' success 2026-11-10T01:00:00Z),$(run 'bundler in /ruby for webmock, faraday, net-http - Update #1646709995' failure 2026-11-12T02:51:59Z)]"
assert_contains "$(verdict "$SEC2")" 'bundler in /ruby — 마지막 실행이 failure' '여러 의존성을 겨눈 제목도 「생태계 in 디렉터리」로 접는다'
assert_not_contains "$(verdict "$SEC2")" 'webmock' '대상 이름에 의존성 목록이 섞이지 않는다'

# ── 5. 창(14 일) 밖의 대상은 보지 않는다 — 디렉터리를 옮겨 은퇴한 표기가 영구 빨강이 되지 않게 ─────
OLD="[$(run 'github_actions in / - Update #6' failure 2026-10-20T00:00:00Z),$(run 'npm_and_yarn in /node - Update #7' success 2026-11-12T01:00:00Z)]"
assert_contains "$(verdict "$OLD")" '(초록)' '창 밖의 옛 실패는 판정에 들지 않는다'
assert_contains "$(verdict "$OLD")" 'targets=1' '창 밖의 대상은 세지 않는다'

# ── 6. Dependabot 이 꺼진 것은 「실패 없음」이 아니다 ────────────────────────────
STALE="[$(run 'bundler in /ruby - Update #8' success 2026-11-01T00:00:00Z)]"
assert_contains "$(verdict "$STALE")" '8 일 동안' '8 일 넘게 실행이 없으면 빨강'
assert_contains "$(verdict '[]')" '8 일 동안' '실행이 하나도 없으면 빨강'
assert_contains "$(verdict "[$(run 'x' success not-a-date)]")" '8 일 동안' '시각을 못 읽는 실행은 「돌았다」로 세지 않는다'

# ── 7. 끝나지 않은 실행 — 판정은 끝난 실행으로, 「돌고 있다」는 침묵 판정에만 ──────────────
RUNNING="[$(run 'bundler in /ruby - Update #9' failure 2026-11-12T23:33:22Z),$(run 'bundler in /ruby - Update #10' '' 2026-11-14T11:00:00Z in_progress)]"
assert_contains "$(verdict "$RUNNING")" 'bundler in /ruby — 마지막 실행이 failure' '돌고 있는 실행이 있어도 마지막으로 끝난 실패는 빨강'
CANCEL="[$(run 'bundler in /ruby - Update #11' success 2026-11-05T00:00:00Z),$(run 'bundler in /ruby - Update #12' cancelled 2026-11-12T00:00:00Z)]"
assert_contains "$(verdict "$CANCEL")" '(초록)' 'cancelled 는 실패가 아니다'

# ── 7b. 설정된 대상이 하나만 조용히 멈춘 것도 빨강이다(Grok 레그 Q2) ─────────────────────
# 전역 침묵만 보면 다른 대상이 도는 한 초록이다. 대상 목록은 손으로 적지 않고 dependabot.yml 의 `directory:` 에서
# 파생한다 — 제목의 생태계 이름(`npm_and_yarn`)이 설정(`npm`)과 달라 디렉터리로만 맞춘다. 제목의 `/.` 는 `/` 다(실측).
dirs_verdict() { # <runs-json> <dirs-json> → 실패 줄 또는 "(초록)"
  _o="$(cd "$DIR/.." && printf '%s' "$1" | DIRS="$2" NOW="$NOW" node -e '
    import("./check-dependabot-updates.mjs").then(({ updatesVerdict }) => {
      let s = ""
      process.stdin.on("data", (d) => (s += d)).on("end", () => {
        const v = updatesVerdict(JSON.parse(s), Date.parse(process.env.NOW), JSON.parse(process.env.DIRS))
        process.stdout.write(v.failing.join("\n") || "(초록)")
      })
    })')"
  [ -n "$_o" ] || { printf 'FATAL: dirs_verdict 가 빈 출력을 냈다\n' >&2; exit 1; }
  printf '%s' "$_o"
}
TWO="[$(run 'npm_and_yarn in /node - Update #1' success 2026-11-13T01:00:00Z),$(run 'bundler in /ruby - Update #2' success 2026-11-02T00:00:00Z)]"
assert_contains "$(dirs_verdict "$TWO" '["/node","/ruby"]')" '/ruby' '한 대상(/ruby)만 8 일 넘게 멈추면 그 대상을 말한다'
assert_not_contains "$(dirs_verdict "$TWO" '["/node","/ruby"]')" '/node' '도는 대상은 말하지 않는다'
assert_contains "$(dirs_verdict "$TWO" '["/node"]')" '(초록)' '설정에 없는 대상의 침묵은 보지 않는다'
DOT="[$(run 'github_actions in /. - Update #3' success 2026-11-13T00:00:00Z),$(run 'nuget in /dotnet/src/A, /dotnet/tests/B - Update #4' success 2026-11-13T00:00:00Z),$(run 'nuget in /dotnet - Update #5' success 2026-11-12T00:00:00Z)]"
assert_contains "$(dirs_verdict "$DOT" '["/","/dotnet"]')" '(초록)' '제목의 `/.` 는 설정의 `/` 이고, 여러 디렉터리 제목이 섞여도 /dotnet 을 찾는다'
# ── 7c. 설정에 없는 디렉터리의 단건(보안) 실행 실패는 판정에 들지 않는다 ──────────────────────────
# 실측 2026-12-06: `cargo in /harness/apps/rust for rsa` 보안 업데이트가 경로 의존성을 못 풀어 실패했고, 그 디렉터리는
# dependabot.yml 에 없어 뒤따를 정기 실행이 없다 — 14 일 창이 지날 때까지 영구 빨강이었다. 설정된 디렉터리의 단건
# 실패와, 설정에 없는 디렉터리라도 정기형 제목(「for」 없음)의 실패는 그대로 빨강이다.
UNCFG="[$(run 'npm_and_yarn in /node - Update #1' success 2026-11-13T01:00:00Z),$(run 'cargo in /harness/apps/rust for rsa - Update #2' failure 2026-11-12T00:00:00Z)]"
assert_contains "$(dirs_verdict "$UNCFG" '["/node"]')" '(초록)' '설정에 없는 디렉터리의 단건 실패는 빨강이 아니다'
assert_contains "$(dirs_verdict "$UNCFG" '["/node","/harness/apps/rust"]')" 'cargo in /harness/apps/rust — 마지막 실행이 failure' '설정된 디렉터리의 단건 실패는 빨강이다'
UNCFG2="[$(run 'npm_and_yarn in /node - Update #1' success 2026-11-13T01:00:00Z),$(run 'cargo in /harness/apps/rust - Update #2' failure 2026-11-12T00:00:00Z)]"
assert_contains "$(dirs_verdict "$UNCFG2" '["/node"]')" 'cargo in /harness/apps/rust — 마지막 실행이 failure' '설정에 없는 디렉터리라도 정기형(for 없음) 제목의 실패는 빨강이다'
assert_contains "$(verdict "$UNCFG")" 'cargo in /harness/apps/rust — 마지막 실행이 failure' 'dirs 를 안 주면 종전 판정 그대로(빨강)'
UNCFG3="[$(run 'nuget in /dotnet/x, /dotnet - Update #1' success 2026-11-13T01:00:00Z),$(run 'nuget in /unconfigured, /dotnet for foo - Update #2' failure 2026-11-12T00:00:00Z)]"
assert_contains "$(dirs_verdict "$UNCFG3" '["/dotnet"]')" 'nuget in /unconfigured, /dotnet — 마지막 실행이 failure' '여러 디렉터리 단건 제목은 하나라도 설정돼 있으면 본다(첫째만 보면 가려진다)'
# 실물 설정을 파생해 본다 — 0 개면 이 대조가 공허해진다(파서가 빗나갔다).
_cfg_n="$(cd "$DIR/.." && node -e '
  import("./check-dependabot-updates.mjs").then(({ configuredDirs }) => {
    const fs = require("node:fs")
    process.stdout.write(String(configuredDirs(fs.readFileSync("../.github/dependabot.yml", "utf8")).length))
  })')"
_cfg_want="$(grep -cE '^[[:space:]]*directory:' "$DIR/../../.github/dependabot.yml")"
assert_eq "$_cfg_want" "$_cfg_n" '실물 dependabot.yml 의 directory 를 전부 읽는다'
assert_eq "ok" "$([ "${_cfg_n:-0}" -ge 10 ] && echo ok || echo "ONLY-$_cfg_n")" '설정된 대상이 10 개 미만으로 읽히면 파서가 빗나갔다'

# ── 8. 목록이 아닌 응답은 「실패 없음」이 아니라 던진다(main 이 exit 2 로 받는다) ──────────
for _j in 'null' '{}' '"x"'; do
  assert_contains "$(verdict "$_j")" 'THROW' "배열이 아닌 응답($_j)은 던진다"
done

# ── 9. gh 결과 → 종료 코드(진입점의 계약) ──────────────────────────────────────
# ⚠️ 프로세스를 PATH 스텁 `gh` 로 태우지 않는다 — Windows 의 node spawnSync 는 확장자 없는 스텁을 못 찾고 진짜
# gh 를 불러, 「gh 실패 → 2」 같은 사례가 진짜 gh 의 실패로 **우연히** 통과했다(실측). 판정을 `decide()` 로 빼서 먹인다.
code() { # <ok:0|1> <stdout 본문> → 종료 코드
  _c="$(cd "$DIR/.." && printf '%s' "$2" | OKV="$1" NOW="$NOW" node -e '
    import("./check-dependabot-updates.mjs").then(({ decide }) => {
      let s = ""
      process.stdin.on("data", (d) => (s += d)).on("end", () => {
        process.stdout.write(String(decide({ ok: process.env.OKV === "1", out: s }, Date.parse(process.env.NOW)).code))
      })
    })')"
  [ -n "$_c" ] || { printf 'FATAL: decide() 가 빈 출력을 냈다\n' >&2; exit 1; }
  printf '%s' "$_c"
}
assert_eq "0" "$(code 1 "$OK")" '진입점: 건강하면 exit 0'
assert_eq "1" "$(code 1 "$RED")" '진입점: 마지막 실행이 실패인 대상이 있으면 exit 1'
assert_eq "2" "$(code 0 'boom')" '진입점: gh 가 실패하면 exit 2(「모른다」는 건강이 아니다)'
assert_eq "2" "$(code 1 'not json')" '진입점: JSON 이 아니면 exit 2'
assert_eq "2" "$(code 1 'null')" '진입점: 배열이 아니면 exit 2'
# 소스 대조 — 진입점이 판정을 다시 쓰지 않고 decide() 의 코드로 끝난다.
assert_contains "$(cat "$SH")" 'process.exit(d.code)' 'main() 은 decide() 의 종료 코드로 끝난다'

# ── 10. 진입점 끝까지 — 저장한 실행 목록(--runs)으로 판정이 **프로세스 종료 코드**까지 가는지 ───────
# 위 9 의 소스 대조는 글자만 본다 — 실측(2026-11-14, `scripts/probe.sh`): 모든 실패 종료를 0 으로 바꾸는 변이에
# 이 파일이 SILENT 였다(글자 `process.exit(d.code)` 는 그대로 남는다 · 등록부 selftests-with-no-negative-case).
FX="$(mktemp -d)"
trap 'rm -rf "$FX"' EXIT
NOWZ="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
printf '[%s]' "$(run 'bundler in /ruby - Update #9' failure "$NOWZ")" > "$FX/red.json"
printf 'not json' > "$FX/bad.json"
_o="$(node "$SH" --runs "$FX/red.json" 2>&1)" && _rc=0 || _rc=$?
assert_eq '1' "$_rc" '⚠️ 마지막 실행이 실패면 진입점도 exit 1 — 판정이 종료 코드까지 간다'
assert_contains "$_o" '::error::bundler in /ruby — 마지막 실행이 failure' '진입점이 실패한 대상을 이름으로 말한다'
_rc=0; node "$SH" --runs "$FX/bad.json" >/dev/null 2>&1 || _rc=$?
assert_eq '2' "$_rc" 'JSON 이 아닌 저장 목록이면 진입점도 exit 2'
_rc=0; node "$SH" --runs "$FX/absent.json" >/dev/null 2>&1 || _rc=$?
assert_eq '2' "$_rc" '읽을 수 없는 파일이면 exit 2'
_rc=0; node "$SH" --runs >/dev/null 2>&1 || _rc=$?
assert_eq '2' "$_rc" '--runs 뒤에 파일이 없으면 exit 2'

# ── 11. CI 와 같은 호출(무인자) — 기본 경로의 gh 호출 인자까지 ─────────────────────────────────────
# dependabot-health.yml 은 이 가드를 **인자 없이** 부른다 — 저장소는 러너가 주는 GITHUB_REPOSITORY 에서, 실행 목록은
# `gh run list` 로 받는다. 위 10 의 `--runs` 는 그 길을 안 지난다 — 그 길은 매일 도는 일정 잡만 탔다(등록부
# selftests-miss-the-real-callsite). net-stub.mjs 로 gh 만 가짜로 바꾸고 argv 는 CI 그대로 둔다.
. "$DIR/net-stub.sh"
cat > "$FX/gh.mjs" <<'EOF'
import { readFileSync } from 'node:fs'
const a = process.argv.slice(2).join(' ')
if (a === 'run list -R o/r --workflow Dependabot Updates --limit 200 --json databaseId,status,conclusion,createdAt,displayTitle') {
  process.stdout.write(readFileSync(process.env.GH_ANSWER, 'utf8'))
  process.exit(0)
}
console.error(`가짜 gh: 모르는 호출 — ${a}`)
process.exit(64)
EOF
du_ci() { # <GITHUB_REPOSITORY> <가짜 gh 의 답 파일> → OUT · RC (argv 는 CI 그대로 — 인자 없음)
  : > "$FX/log"
  OUT="$(GITHUB_REPOSITORY="$1" GH_ANSWER="$2" STUB_GH="$FX/gh.mjs" STUB_LOG="$FX/log" NODE_OPTIONS="$NET_STUB_IMPORT" node "$SH" 2>&1)" && RC=0 || RC=$?
}
du_ci o/r "$FX/red.json"
assert_eq '1' "$RC" "CI 와 같은 호출이 실패한 대상에 exit 1 이 아니다 — 출력: $OUT"
assert_contains "$OUT" '::error::bundler in /ruby — 마지막 실행이 failure' 'CI 와 같은 호출이 실패한 대상을 이름으로 말한다'
assert_contains "$(cat "$FX/log")" 'gh run list -R o/r --workflow Dependabot Updates --limit 200 --json databaseId,status,conclusion,createdAt,displayTitle' \
  '기본 경로가 GITHUB_REPOSITORY 의 저장소로 그 실행 목록을 묻는다'
du_ci o/r "$FX/bad.json"
assert_eq '2' "$RC" 'CI 와 같은 호출이 목록 아닌 응답에 exit 2 가 아니다'
# 대조군 — gh 조회가 실패하면 「모른다」(2)다(가짜 gh 는 모르는 호출에 64 로 죽는다 — 저장소가 다르면 인자가 다르다).
du_ci x/y "$FX/red.json"
assert_eq '2' "$RC" "gh 조회가 실패했는데 exit 2 가 아니다 — 출력: $OUT"
# 묶음 — 이 절의 argv 가 워크플로의 실제 호출과 같은가(플래그를 더하면 이 절도 바꿀 것) · 그 잡에 작업 디렉터리가 없는가.
WF_DH="$DIR/../../.github/workflows/dependabot-health.yml"
assert_eq 'node scripts/check-dependabot-updates.mjs' "$(ci_call "$WF_DH" check-dependabot-updates.mjs)" \
  '[CI 호출] dependabot-health.yml 이 이 절과 같은 argv(인자 없음)로 부른다'
assert_eq '' "$(ci_job_wd "$WF_DH" check-dependabot-updates.mjs)" '[CI 호출] 그 잡에 working-directory 가 없다(기본 루트 = 저장소 루트)'

assert_report
