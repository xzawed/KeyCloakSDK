#!/usr/bin/env sh
# revive-watch.mjs 자가테스트 — 기각 레지스트리의 행마다 탐침 또는 수동 사유가 있는가(분할), 그리고 탐침마다 그 되살릴 조건이
# 오면 그 행의 이름으로 exit 1 인가(등록부 revive-conditions-unmeasured).
#
# 트리 탐침은 임시 git 저장소 픽스처에서 하나씩 뒤집는다(열 번째 언어는 df_tree_langs 가 git 추적 매니페스트를 보므로 저장소여야
# 한다). gh 탐침은 net-stub 의 STUB_GH 로 가짜 gh 를 대고(네트워크 없음 · CI 와 같은 argv), mypy 탐침은 --mypy-output 으로 잰다.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
. "$DIR/net-stub.sh"
ROOT="$(cd "$DIR/../.." && pwd)"
RW="$ROOT/scripts/revive-watch.mjs"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
# 가짜 gh 가 바깥 저장소 이름에 기대지 않게 — CI 는 GITHUB_REPOSITORY 를 준다(그때 -R 이 붙어도 가짜는 무시한다).
unset GITHUB_REPOSITORY 2>/dev/null || true

# ── 진짜 트리 ─────────────────────────────────────────────────────────────────────────────────────
_rc=0
_o="$(node "$RW" --partition "$ROOT" 2>&1)" || _rc=$?
assert_eq "0" "$_rc" "[되살림] 진짜 레지스트리의 분할이 어긋났다: $_o"
_n="$(printf '%s\n' "$_o" | sed -n 's/^기각 행 \([0-9]*\) .*/\1/p')"
# 공허 하한 — 표 파서가 깨져 행이 줄면 분할이 「대상이 없어서」 통과한다. ⚠️ 세어서 박는다: 실측 22(2026-12-01 —
# 25 에서 SonarCloud 퇴역으로 셋이 나갔다: `sonar.tests` · SONAR_TOKEN 복제는 전제 소멸, java 린트 게이트는 등록부로 되살림).
assert_eq "ok" "$(ok_if "$([ "${_n:-0}" -ge 22 ] && echo 0 || echo 1)" "${_n:-0}")" "[되살림] 기각 행이 22 미만이다(${_n:-?}) — 표 파서가 깨졌나?"
_s="$(printf '%s\n' "$_o" | sed -n 's/^기각 행 .* 대체물에 기대는 행 \([0-9]*\)$/\1/p')"
# 대체물 단언의 공허 하한 — 분류가 전부 「기대지 않는다」로 미끄러지면 아래 뒤집기만 남고 진짜 트리는 아무것도 안 잰다.
# ⚠️ 세어서 박는다: 실측 10(2026-12-02 — 22 행 중 근거가 기대는 것을 트리에서 단언하는 행).
assert_eq "ok" "$(ok_if "$([ "${_s:-0}" -ge 10 ] && echo 0 || echo 1)" "${_s:-0}")" "[되살림] 대체물에 기대는 행이 10 미만이다(${_s:-?}) — 분류가 미끄러졌나?"
_rc=0
_o="$(node "$RW" --tree "$ROOT" 2>&1)" || _rc=$?
assert_eq "0" "$_rc" "[되살림] 진짜 트리에서 트리 탐침이 되살릴 조건을 말한다 — 그 행을 재판정하라: $_o"

# ── 픽스처 저장소 ─────────────────────────────────────────────────────────────────────────────────
F="$TMP/f"
# 대체물 단언이 가리키는 파일 전부 — 모듈에서 읽는다(손 목록이면 새 대체물이 「손대지 않은 픽스처」를 깬다).
# ⚠️ 경로는 env 로 넘긴다 — argv[1] 로 넘기면 모듈의 main 가드(파일 이름 비교)가 참이 되어 본문이 돈다(실측).
SUBFILES="$(RW_PATH="$RW" node --input-type=module -e '
const { pathToFileURL } = await import("node:url")
const { SUBSTITUTES } = await import(pathToFileURL(process.env.RW_PATH).href)
console.log([...new Set(Object.values(SUBSTITUTES).filter(Array.isArray).flat().map((c) => c.file))].join("\n"))')"
fresh() {
  rm -rf "$F"
  mkdir -p "$F"
  # shellcheck disable=SC2086 # 줄마다 경로 하나 — 공백 없는 저장소 경로다
  for p in docs/governance/rejected.md .github/rulesets/main.json java/pom.xml dotnet/Directory.Build.props \
           .github/workflows/dotnet-release.yml .github/workflows/php-release.yml $SUBFILES; do
    mkdir -p "$F/$(dirname "$p")"
    cp "$ROOT/$p" "$F/$p"
  done
  # 아홉 언어의 매니페스트 자리(빈 파일) — 진짜 트리가 df_tree_langs 에 주는 그 경로들.
  . "$ROOT/scripts/lib/deploy-facts.sh"
  ( cd "$ROOT" && git ls-files ) | grep -E "^[^/]+/$DF_MANIFEST" | while IFS= read -r m; do
    mkdir -p "$F/$(dirname "$m")"
    [ -f "$F/$m" ] || : > "$F/$m"
  done
  git -C "$F" init -q
  git -C "$F" add -A
}
flip() { # name expected-row-substring
  _frc=0
  _fo="$(node "$RW" --tree "$F" 2>&1)" || _frc=$?
  assert_eq "1" "$_frc" "[되살림·트리] $1 — 되살릴 조건이 왔는데 exit 1 이 아니다: $_fo"
  assert_contains "$_fo" "되살릴 조건이 왔다 — $2" "[되살림·트리] $1 — 그 행의 이름으로 말하지 않는다"
}
fresh
_rc=0
_o="$(node "$RW" --tree "$F" 2>&1)" || _rc=$?
assert_eq "0" "$_rc" "[되살림] 손대지 않은 픽스처가 되살릴 조건을 말한다 — 아래 뒤집기가 공허하다: $_o"

fresh; sed 's/"bypass_actors": *\[\]/"bypass_actors": [{"actor_id": 5, "actor_type": "RepositoryRole", "bypass_mode": "always"}]/' "$ROOT/.github/rulesets/main.json" > "$F/.github/rulesets/main.json"
flip bypass '`repo-config`를 required 체크로'
# examples 뒤에 모듈 하나 — examples 가 더는 마지막이 아니다.
fresh; awk '/<\/modules>/ && !done { print "    <module>keycloak-sdk-extra</module>"; done = 1 } { print }' "$ROOT/java/pom.xml" > "$F/java/pom.xml"
flip modules-order 'examples 모듈에 `<skipPublishing>`'
fresh; sed 's#<TargetFrameworks>[^<]*</TargetFrameworks>#<TargetFrameworks>net8.0;net10.0;net11.0</TargetFrameworks>#' "$ROOT/dotnet/Directory.Build.props" > "$F/dotnet/Directory.Build.props"
flip target-frameworks '`global.json`으로 .NET SDK 밴드 고정'
# 게시 키가 dotnet 쓰기 잡을 떠난다 · php 쓰기 잡이 패키지 도구를 돌린다 — 둘 다 그 기각의 근거가 바뀐 꼴이다.
fresh; grep -v '^ *id-token: write' "$ROOT/.github/workflows/dotnet-release.yml" > "$F/.github/workflows/dotnet-release.yml"
flip dotnet-key-split '게시 잡에서 `contents: write` 만 떼는 분리'
fresh; awk '/- name: Split php\/ subtree/ && !d { print "      - run: composer install"; d = 1 } { print }' "$ROOT/.github/workflows/php-release.yml" > "$F/.github/workflows/php-release.yml"
flip php-tool-in-split '게시 잡에서 `contents: write` 만 떼는 분리'
fresh; awk '/- name: Split php\/ subtree/ && !d { print "      - uses: shivammathur/setup-php@v2"; d = 1 } { print }' "$ROOT/.github/workflows/php-release.yml" > "$F/.github/workflows/php-release.yml"
flip php-setup-action-in-split '게시 잡에서 `contents: write` 만 떼는 분리'
fresh; mkdir -p "$F/zig"; : > "$F/zig/package.json"; git -C "$F" add zig/package.json
flip tenth-language 'capability matrix **L열** 가드'
flip tenth-language-deploy '`DEPLOY.md` 3분할'
# 같은 사실의 다른 표기는 조건이 아니다 — 공백 있는 속성 · 순서와 공백만 다른 대상 집합(Grok 레그).
same() { # name
  _src=0
  _so="$(node "$RW" --tree "$F" 2>&1)" || _src=$?
  assert_eq "0" "$_src" "[되살림·트리] $1 — 같은 사실의 다른 표기를 되살릴 조건으로 센다: $_so"
}
fresh; sed 's#<TargetFrameworks>[^<]*</TargetFrameworks>#<TargetFrameworks> net10.0; net8.0 </TargetFrameworks>#' "$ROOT/dotnet/Directory.Build.props" > "$F/dotnet/Directory.Build.props"
same frameworks-reordered
# 권한 · 명령의 다른 표기(Grok 레그 — 못 잼(Unavailable)도 rc 0 이라 「ok」 줄까지 본다).
CW='게시 잡에서 `contents: write` 만 떼는 분리'
cw_ok() { # name
  same "$1"
  assert_contains "$_so" "ok  [tree] $CW" "[되살림·트리] $1 — 그 탐침이 재지 못했다(못 잼)"
}
dn_perms() { # 새 permissions 줄 — release 잡의 블록 꼴 권한을 갈아 끼운다
  awk -v new="$1" '/^  release:/ { r = 1 } /^  [a-z-]+:[ \t\r]*$/ && !/^  release:/ { r = 0 }
    r && /^    permissions:[ \t\r]*$/ { print "    permissions: " new; skip = 1; next }
    skip && /^      [a-z-]+:/ { next } { skip = 0; print }' "$ROOT/.github/workflows/dotnet-release.yml" > "$F/.github/workflows/dotnet-release.yml"
}
php_step() { # 새 스텝 줄 — split 의 첫 스텝 앞에 끼운다
  awk -v s="$1" '/- name: Split php\/ subtree/ && !d { print s; d = 1 } { print }' "$ROOT/.github/workflows/php-release.yml" > "$F/.github/workflows/php-release.yml"
}
fresh; dn_perms '{ contents: write, id-token: write, attestations: write }'; cw_ok dotnet-flow-perms
fresh; dn_perms 'write-all'; cw_ok dotnet-write-all
fresh; sed 's/^\( *\)id-token: write/\1id-token: "write"/' "$ROOT/.github/workflows/dotnet-release.yml" > "$F/.github/workflows/dotnet-release.yml"; cw_ok dotnet-quoted-value
fresh; printf '  extra:\n    runs-on: ubuntu-latest\n    permissions:\n      contents: write\n    steps:\n      - run: gh release list\n' >> "$F/.github/workflows/dotnet-release.yml"
cw_ok dotnet-second-writer
fresh; dn_perms '{ contents: write, attestations: write }'; flip dotnet-flow-key-split "$CW"
fresh; php_step '      - run: cd php && composer install'; flip php-tool-after-operator "$CW"
fresh; php_step '      - run: "composer install"'; flip php-tool-quoted-run "$CW"  # Cursor Bugbot
fresh; php_step '      - uses: some-org/some-action@v1'; flip php-third-party-action "$CW"

# ── 대체물 — 기각 근거가 기대는 「이미 다른 것이 본다」가 사라지면 그 행의 이름으로 exit 1(gate-substitutes-unasserted) ──
subflip() { # name expected-row [expected-what]
  _brc=0
  _bo="$(node "$RW" --tree "$F" 2>&1)" || _brc=$?
  assert_eq "1" "$_brc" "[되살림·대체] $1 — 대체물이 사라졌는데 exit 1 이 아니다: $_bo"
  assert_contains "$_bo" "기각 근거의 대체물이 사라졌다 — $2" "[되살림·대체] $1 — 그 행의 이름으로 말하지 않는다"
  [ -z "${3:-}" ] || assert_contains "$_bo" "$3" "[되살림·대체] $1 — 무엇이 사라졌는지 말하지 않는다"
}
# 파일째 퇴역 — SonarCloud 가 실제로 온 꼴이다(#1259).
fresh; rm "$F/.github/workflows/dependabot-health.yml"
subflip file-gone '「천장 핀에는 `ignore` 도」 가드' '파일이 없다'
fresh; sed 's/cargo clippy --locked/cargo clippy/' "$ROOT/.github/workflows/rust-ci.yml" > "$F/.github/workflows/rust-ci.yml"
subflip clippy-unlocked 'Rust `stable` 레그의 clippy 고정'
# 다섯 레인 중 하나만 잃어도 — 어느 레인인지 말한다.
fresh; sed 's/verify it matches pyproject/check pyproject/' "$ROOT/.github/workflows/python-release.yml" > "$F/.github/workflows/python-release.yml"
subflip one-release-lane '`release-readiness.sh` 의 원격 태그 대조' 'python 릴리스의 태그↔매니페스트 가드'
fresh; grep -vF 'APP_ID: ${{ secrets.RELEASE_APP_ID }}' "$ROOT/.github/workflows/dispatch-release.yml" > "$F/.github/workflows/dispatch-release.yml"
subflip env-sibling-gone '`with:` 시크릿에 빈값 검사' 'RELEASE_APP_ID 의 env 형제'
# 주석 속 사본은 대체물이 아니다 — XML 주석 · YAML 주석 줄. ⚠️ 겨누는 단언은 줄 머리에 묶이지 않은 것이어야 하고(묶인 정규식은
# 주석 줄을 걷든 말든 못 맞혀 공허하다), YAML 주석은 **0 열**이어야 한다 — 들여 쓴 주석 줄은 줄 끝 주석 걷기가 대신 걷어,
# 주석 줄 걸러내기를 지운 변이가 살아남는다(독립 리뷰 두 차례 실측).
fresh; sed 's#<excludeArtifact>keycloak-sdk-examples</excludeArtifact>#<!-- & -->#' "$ROOT/java/pom.xml" > "$F/java/pom.xml"
subflip xml-commented 'examples 모듈에 `<skipPublishing>`' '주석 밖에서 못 찾았다'
fresh; sed 's/^ *- run: cargo clippy --locked/# - run: cargo clippy --locked/' "$ROOT/.github/workflows/rust-ci.yml" > "$F/.github/workflows/rust-ci.yml"
subflip yaml-commented 'Rust `stable` 레그의 clippy 고정' '주석 밖에서 못 찾았다'
# 줄 끝 주석은 걷어도 값은 남는다 — 같은 사실이다.
fresh; sed 's/^\( *\)- dependabot-health$/\1- dependabot-health # 의존 잡 감시/' "$ROOT/.github/workflows/nightly-alert.yml" > "$F/.github/workflows/nightly-alert.yml"
same yaml-trailing-comment
# 배열이 아니면 못 잰다 — 조용히 「안 옴」이 되지 않는다(--require-all 이면 exit 2).
fresh; sed 's/"bypass_actors": *\[\]/"bypass_actors": {}/' "$ROOT/.github/rulesets/main.json" > "$F/.github/rulesets/main.json"
_rc=0
_o="$(node "$RW" --tree --require-all "$F" 2>&1)" || _rc=$?
assert_eq "2" "$_rc" "[되살림·트리] bypass_actors 가 배열이 아닌데 조용히 통과한다"
assert_contains "$_o" "bypass_actors 가 배열이 아니다" "[되살림·트리] 못 잰 이유를 말하지 않는다"

# ── 분할 ─────────────────────────────────────────────────────────────────────────────────────────
part() { # name expected-message
  _prc=0
  _po="$(node "$RW" --partition "$F" 2>&1)" || _prc=$?
  assert_eq "2" "$_prc" "[되살림·분할] $1 — 어긋난 분류가 통과한다"
  assert_contains "$_po" "$2" "[되살림·분할] $1 — 어긋남을 그 이름으로 말하지 않는다"
}
fresh; printf '%s\n' '| 새 기각 | 한 줄 | 조건 |' >> "$F/docs/governance/rejected.md"
part new-row "분류 없는 행: 새 기각"
assert_contains "$_po" "대체물이 분류되지 않은 행: 새 기각" "[되살림·분할] new-row — 새 행에 대체물 분류를 요구하지 않는다"
fresh; grep -v '^| KGP 2.4.20 |' "$ROOT/docs/governance/rejected.md" > "$F/docs/governance/rejected.md"
part removed-row "표에 없는 분류(유령): KGP 2.4.20"
assert_contains "$_po" "표에 없는 대체물 분류(유령): KGP 2.4.20" "[되살림·분할] removed-row — 대체물 분류의 유령을 말하지 않는다"
fresh; grep -v '^| ' "$ROOT/docs/governance/rejected.md" > "$F/docs/governance/rejected.md"
part zero-rows "기각 행을 0 개 읽었다"
# 대체물 분류의 모양 — 빈 목록 · 빈 이유 · 주석 규칙을 모르는 확장자는 분할 문제다(모듈 상수라 함수에 바꿔 넣어 잰다).
_shape="$(RW_PATH="$RW" node --input-type=module -e '
const { pathToFileURL } = await import("node:url")
const { partitionProblems } = await import(pathToFileURL(process.env.RW_PATH).href)
const subs = { a: [], b: " ", c: [{ what: "x", file: "x.txt", re: /x/ }], d: "이유" }
console.log(partitionProblems(["a", "b", "c", "d"], subs).filter((p) => /대체물/.test(p)).join("\n"))')"
assert_contains "$_shape" "대체물 분류가 비었다: a" "[되살림·분할] 빈 단언 목록을 분류로 받는다"
assert_contains "$_shape" "대체물 분류가 비었다: b" "[되살림·분할] 빈 이유를 분류로 받는다"
assert_contains "$_shape" "주석 규칙을 모르는 대체물 파일: x.txt (c)" "[되살림·분할] 주석 규칙을 모르는 파일을 원문 그대로 잰다"
assert_eq "3" "$(printf '%s\n' "$_shape" | grep -c .)" "[되살림·분할] 멀쩡한 이유(d)까지 문제로 센다: $_shape"

# ── mypy 탐침 — SDK 이름을 가리키는 call-arg · attr-defined 만 센다 ─────────────────────────────────
printf '%s\n' 'tests/unit/test_wire.py:453: error: "BaseAdapter" has no attribute "proxy_manager_for"  [attr-defined]' \
  'tests/unit/test_x.py:9: error: Unsupported target for indexed assignment  [index]' > "$TMP/mypy-noise.txt"
printf '%s\n' 'tests/unit/test_auth.py:12: error: "AuthClient" has no attribute "validate_token"  [attr-defined]' > "$TMP/mypy-sdk.txt"
printf '%s\n' 'tests/unit/test_cfg.py:3: error: Unexpected keyword argument "realm_name" for "KeycloakConfig"  [call-arg]' > "$TMP/mypy-callarg.txt"
# gh 는 가짜로 — 빈 목록을 답한다(gh 탐침은 아래에서 따로 잰다).
cat > "$TMP/gh.mjs" <<'EOF'
const a = process.argv.slice(2)
const env = (k) => process.env[k] ?? ''
const wf = a[a.indexOf('--workflow') + 1]
if (a[0] === 'run' && a[1] === 'list') {
  const key = { 'rust-ci.yml': 'FAKE_RUST', 'dispatch-release.yml': 'FAKE_DISPATCH' }[wf]
  process.stdout.write(env(key) || '[]')
} else if (a[0] === 'run' && a[1] === 'view' && ['7', '8'].includes(a[2])) {
  // dispatch-release — 7 은 대기 중 취소(스텝 없음), 8 은 도는 중 사람이 취소(스텝 있음)
  process.stdout.write(JSON.stringify({ jobs: [{ name: 'dispatch', conclusion: 'cancelled', steps: a[2] === '8' ? [{ name: 'Set up job' }] : [] }] }))
} else if (a[0] === 'run' && a[1] === 'view') {
  const only = env('FAKE_STABLE_ONLY').split(',').includes(a[2])
  process.stdout.write(JSON.stringify({ jobs: [
    { name: 'Build + fmt + clippy + test (Rust stable)', conclusion: 'failure' },
    { name: 'Build + fmt + clippy + test (Rust 1.88)', conclusion: only ? 'success' : 'failure' },
  ] }))
} else {
  process.stderr.write(`fake gh: unexpected ${a.join(' ')}\n`)
  process.exit(1)
}
EOF
rw() { NODE_OPTIONS="$NET_STUB_IMPORT" STUB_GH="$TMP/gh.mjs" node "$RW" "$@" "$ROOT"; }
_rc=0; _o="$(rw --mypy-output "$TMP/mypy-noise.txt" 2>&1)" || _rc=$?
assert_eq "0" "$_rc" "[되살림·mypy] 서드파티 좁힘(BaseAdapter)과 다른 코드를 SDK 드리프트로 센다: $_o"
_rc=0; _o="$(rw --mypy-output "$TMP/mypy-sdk.txt" 2>&1)" || _rc=$?
assert_eq "1" "$_rc" "[되살림·mypy] SDK 클래스의 attr-defined 를 못 본다"
assert_contains "$_o" "되살릴 조건이 왔다 — mypy를 \`python/tests\`로 확장" "[되살림·mypy] 그 행의 이름으로 말하지 않는다"
_rc=0; _o="$(rw --mypy-output "$TMP/mypy-callarg.txt" 2>&1)" || _rc=$?
assert_eq "1" "$_rc" "[되살림·mypy] SDK 클래스의 call-arg 를 못 본다"
# REVIVE_PY 없이 mypy 를 못 재면 --require-all 은 exit 2 — 조용히 건너뛰지 않는다. 없으면 「못 잼」만 적고 0 이다.
_rc=0; _o="$(REVIVE_PY='' rw --require-all 2>&1)" || _rc=$?
assert_eq "2" "$_rc" "[되살림] --require-all 인데 못 잰 탐침을 통과시킨다"
assert_contains "$_o" "못 잼  [mypy]" "[되살림] 못 잰 탐침을 이름으로 말하지 않는다"
_rc=0; _o="$(REVIVE_PY='' rw 2>&1)" || _rc=$?
assert_eq "0" "$_rc" "[되살림] --require-all 없이 못 잰 탐침이 실패가 됐다"

# ── gh 탐침 ───────────────────────────────────────────────────────────────────────────────────────
ghflip() { # name expected-row
  _grc=0
  _go="$(rw --mypy-output "$TMP/mypy-noise.txt" 2>&1)" || _grc=$?
  assert_eq "1" "$_grc" "[되살림·gh] $1 — 되살릴 조건이 왔는데 exit 1 이 아니다: $_go"
  assert_contains "$_go" "되살릴 조건이 왔다 — $2" "[되살림·gh] $1 — 그 행의 이름으로 말하지 않는다"
}
ghok() { # name
  _grc=0
  _go="$(rw --mypy-output "$TMP/mypy-noise.txt" 2>&1)" || _grc=$?
  assert_eq "0" "$_grc" "[되살림·gh] $1 — 그 부류가 아닌 것을 되살릴 조건으로 센다: $_go"
}
FAKE_DISPATCH='[{"databaseId":7,"createdAt":"2026-12-01T00:00:00Z"}]' ghflip cancelled-dispatch '릴리스 순차머지 가드'
FAKE_DISPATCH='[{"databaseId":7,"createdAt":"2026-08-01T00:00:00Z"}]' ghok cancelled-before-judgment
FAKE_DISPATCH='[{"databaseId":8,"createdAt":"2026-12-01T00:00:00Z"}]' ghok cancelled-by-a-human
FAKE_RUST='[{"databaseId":1,"createdAt":"2026-12-01T00:00:00Z","headBranch":"a"},{"databaseId":2,"createdAt":"2026-12-02T00:00:00Z","headBranch":"b"}]' \
  FAKE_STABLE_ONLY='1,2' ghflip stable-only-two-branches 'Rust `stable` 레그의 clippy 고정'
FAKE_RUST='[{"databaseId":1,"createdAt":"2026-12-01T00:00:00Z","headBranch":"a"},{"databaseId":2,"createdAt":"2026-12-02T00:00:00Z","headBranch":"a"}]' \
  FAKE_STABLE_ONLY='1,2' ghok stable-only-one-branch

assert_report
