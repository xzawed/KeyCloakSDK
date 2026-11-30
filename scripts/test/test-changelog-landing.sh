#!/usr/bin/env sh
# 게시되는 라이브러리 소스를 건드린 변경은 **바뀐 언어마다 그 언어의 `changelog.d/` 조각이
# 생겨야** 한다(`node scripts/changelog.mjs covered` 가 덮인 언어를 댄다).
#
# ⚠️ 왜 기제가 필요한가: 아홉 패키지가 `1.0.0` 으로 게시된 뒤 `main` 에 157 커밋이 쌓였고
# 그중 **31 건이 게시 소스**를 고쳤다(PKCE verifier·토큰 누출, JWKS 바이트 상한, 백채널 SSRF,
# 마스킹 계약 — 대부분 보안 수정이다). 그동안 `[Unreleased]` 는 **0 줄**이었다. 산문 규칙은
# 이미 있었고 지켜지지 않았다 — 착지 시점에 거는 기제가 아니면 다음 릴리스에서 또 이력을
# 복원해야 하고, 그 복원은 커밋 제목을 베껴 쓰는 일이라 반드시 틀린다.
#
# ⚠️ **「CHANGELOG.md 를 건드렸는가」로 묻지 않는다.** 묻는 것은 하나다 —
# **바뀐 언어마다 그 언어의 조각이 생겼는가.** 한 언어의 조각이 다른 언어의 변경을 덮지 못한다.
#
# ⚠️ 면제는 커밋 메시지의 `[no-changelog: <이유>]` 다. **이유가 비면 면제되지 않는다.** 주석
# 수정·테스트 지원처럼 소비자 행동이 안 바뀌는 소스 변경을 위한 자리이고, 그 판정이 git
# 이력에 남아 다음 릴리스에서 되읽힌다.
#
# ⚠️ 반대 방향도 묻는다 — 기준의 조각을 지우거나 langs 를 줄인 범위는 `changelog.mjs dropped` 가 잃은 언어를 댄다(같은 범위에서
# 그 언어의 날짜 절을 얻은 릴리스는 뺀다). 면제는 `[changelog-drop: <이유>]` 이고, 이 판정은 게시 소스 변경 여부와 무관하게 돈다.
#
# ⚠️ 매니페스트(`pom.xml`·`package.json`·`Cargo.toml`…)는 **일부러 조준 밖**이다. dependabot 이
# 그 PR 을 여는데 그것은 CHANGELOG 를 쓸 수 없어, 넣으면 이 게이트가 꺼지는 쪽으로 끝난다.
# 의존성의 SSOT 는 매니페스트이고 문서와의 드리프트는 `check-docs.mjs` 가 이미 본다.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="${CL_ROOT:-$DIR/../..}"

# ── 판정기 둘 (아래 음성 대조가 이 둘을 직접 먹인다) ────────────────────────────────

# 변경 경로 목록(stdin) → **게시되는 라이브러리 소스**만. 테스트·문서·CI·매니페스트는 뺀다.
# go 만 평면 배치라 따로 본다(`admin` 을 서브패키지로 두면 import 순환 — CLAUDE.md §아키텍처).
#
# ⚠️ **매니페스트는 게시 디렉터리 안에 있어도 뺀다.** 실측으로 드러난 자리가 하나 있다 —
# `dotnet/src/Xzawed.Keycloak.Sdk/Xzawed.Keycloak.Sdk.csproj`. dependabot 의 #457 이 정확히
# 그것만 고쳤고, 경로 규칙만 봤다면 이 게이트가 **dependabot PR 마다** 울렸을 것이다(그리고
# dependabot 은 CHANGELOG 를 쓸 수 없으므로 게이트가 꺼지는 쪽으로 끝난다).
# ⚠️ 제외는 확장자가 아니라 **매니페스트 이름**이다 — `*.json`·`*.xml`·`*.toml` 을 통째로 빼면 게시
# 디렉터리 안의 데이터 파일(리소스 JSON·XML)이 조용히 조준 밖이 된다(그 파일 변경은 행동 변화다).
# `.gitkeep` 같은 마커도 뺀다. `py.typed` 는 **안 뺀다** — 그것이 사라지면 소비자의 타입 검사가
# 꺼진다(행동 변화다).
_shipped() {
  awk '
    /\.(csproj|gemspec)$/ { next }
    /(^|\/)(Directory\.Build\.(props|targets)|Directory\.Packages\.props|pom\.xml|package(-lock)?\.json|Cargo\.(toml|lock)|composer\.(json|lock)|pyproject\.toml|(build|settings)\.gradle\.kts|Gemfile(\.lock)?|go\.(mod|sum)|\.gitkeep)$/ { next }
    /^java\/[^/]+\/src\/main\//    { print; next }
    /^python\/src\/keycloak_sdk\// { print; next }
    /^node\/src\//                 { print; next }
    /^dotnet\/src\//               { print; next }
    /^php\/src\//                  { print; next }
    /^rust\/src\//                 { print; next }
    /^ruby\/lib\//                 { print; next }
    /^kotlin\/src\/main\//         { print; next }
    /^go\/[^/]*\.go$/ && !/_test\.go$/ { print }
  '
}

# 게시 경로(stdin) → 첫 경로 조각, 정렬·중복 제거. 그 조각이 곧 `DEPLOY_LANGS` 토큰이다.
_langs() { sed 's#/.*##' | LC_ALL=C sort -u; }

# <바뀐 언어(줄마다)> <덮인 언어(공백 구분)> → 덮이지 않은 언어(줄마다). **낱말 단위** 비교다
# (`go` 는 `gox` 로 덮이지 않는다).
_missing() {
  for _l in $1; do
    case " $2 " in *" $_l "*) ;; *) printf '%s\n' "$_l" ;; esac
  done
}

# <표지 이름> + 커밋 메시지들(stdin) → `[<표지 이름>: <이유>]` 면제 수. **이유가 빈칸이 아닌 것만** 센다.
# 표지는 둘이다 — `no-changelog`(조각 없는 게시 소스 변경) · `changelog-drop`(기준의 조각을 지우거나 langs 를 줄인 범위).
# ⚠️ 자리표시 이유(`<…>` 하나 · `…` · `...` — 앞뒤 공백 허용)는 빈칸으로 본다. 표지 꼴을 **인용한** 커밋 본문이 범위를 면제한다(실측:
# 옛 판정이 자리표시를 면제로 센 main 의 커밋 — #528 4dfb3e1a `<이유>` · #725 46833a02 `…` · #1092 2ccd576b `<이유>`. #528 은 같은 본문의
# `[no-changelog: 이유]` 때문에 새 판정도 1 이다). 게이트는 PR 범위만 읽으므로 이력은 그대로다.
_exemptions() {
  sed -n "s/.*\[$1:[[:space:]]*\([^]]*\)\].*/\1/p" \
    | grep -v -e '^[[:space:]]*<[^>]*>[[:space:]]*$' -e '^[[:space:]]*…[[:space:]]*$' -e '^[[:space:]]*\.\.\.[[:space:]]*$' \
    | grep -c '[^[:space:]]' || true
}

# <dropped 의 종료 코드> <dropped 의 출력(잃은 언어)> <`changelog-drop` 면제 수> → 판정 한 낱말(+ 잃은 언어):
# `error <종료 코드>` · `ok` · `exempt` · `fail <잃은 언어>`. ⚠️ 실패한 dropped 는 빈 출력이어도 · 면제가 있어도 `error` 다
# (못 잰 것을 「아무것도 안 잃었다」로 읽지 않는다).
_drop_verdict() {
  if [ "$1" -ne 0 ]; then printf 'error %s\n' "$1"
  elif [ -z "$2" ]; then printf 'ok\n'
  elif [ "$3" -gt 0 ]; then printf 'exempt\n'
  else printf 'fail %s\n' "$2"
  fi
}

# ── 음성 대조 — 판정기가 실제로 가르는가 ──────────────────────────────────────────
# ⚠️ 살아 있는 상태만 단언하면 판정기를 지워도 초록이 된다(등록부 `selftests-with-no-negative-case`).

_FIX_PATHS="$(printf '%s\n' \
  'rust/src/jwks.rs' 'go/jwt.go' 'ruby/lib/keycloak_sdk/client.rb' \
  'go/jwt_test.go' 'node/test/auth.test.ts' 'java/keycloak-sdk-core/src/test/java/A.java' \
  'docs/README.md' 'php/composer.json' '.github/workflows/ci.yml' 'harness/verify.sh')"

assert_eq "rust/src/jwks.rs
go/jwt.go
ruby/lib/keycloak_sdk/client.rb" "$(printf '%s\n' "$_FIX_PATHS" | _shipped)" \
  "[착지게이트] 게시 소스 셋만 골라야 한다 — 테스트·문서·매니페스트·CI 는 조준 밖이다"

assert_eq "0" "$(printf '%s\n' 'go/jwt_test.go' | _shipped | grep -c . || true)" \
  "[착지게이트] go 테스트 파일이 게시 소스로 잡히면 PR 마다 헛경보가 난다"

# ⚠️ 실측 픽스처 — dependabot 의 #457 이 고친 **유일한** 파일이다. 게시 디렉터리 **안**에 있는
# 매니페스트라 경로 규칙만으로는 잡힌다. 여기서 안 빼면 dependabot PR 마다 게이트가 운다.
assert_eq "0" "$(printf '%s\n' 'dotnet/src/Xzawed.Keycloak.Sdk/Xzawed.Keycloak.Sdk.csproj' | _shipped | grep -c . || true)" \
  "[착지게이트] 게시 디렉터리 안의 매니페스트(.csproj)가 잡히면 dependabot PR 이 전부 빨개진다"

# 양성 대조 — 게시 디렉터리 안의 **데이터 파일**은 매니페스트가 아니다(확장자로 빼면 조용히 빠진다).
_DATA="$(printf '%s\n' 'java/keycloak-sdk-core/src/main/resources/META-INF/x.json' \
  'kotlin/src/main/resources/x.xml' 'node/src/schema.json' 'rust/src/data.toml')"
assert_eq "4" "$(printf '%s\n' "$_DATA" | _shipped | grep -c . || true)" \
  "[착지게이트] 게시 디렉터리 안의 데이터 파일(json·xml·toml)이 조준 밖으로 빠졌다 — 확장자로 빼면 이 파일들의 변경이 조각 없이 착지한다"
# 음성 대조 — 매니페스트는 이름으로 뺀다(`.csproj`·`.gemspec` 는 확장자, 나머지는 파일 이름).
assert_eq "0" "$(printf '%s\n' 'dotnet/src/X/Directory.Build.props' 'ruby/lib/x.gemspec' 'node/src/package.json' \
  'rust/src/Cargo.toml' 'dotnet/src/Directory.Packages.props' | _shipped | grep -c . || true)" \
  "[착지게이트] 이름으로 지정한 매니페스트(Directory.Build.props·gemspec·package.json·Cargo.toml)가 게시 소스로 잡힌다"

assert_eq "go
ruby
rust" "$(printf '%s\n' "$_FIX_PATHS" | _shipped | _langs)" \
  "[착지게이트] 게시 경로는 첫 조각(= DEPLOY_LANGS 토큰)으로 줄어 정렬·중복 제거돼야 한다"

assert_eq "go" "$(_missing "go
ruby" "ruby")" \
  "[착지게이트] 바뀐 언어 중 조각이 덮지 않은 언어(go)를 돌려줘야 한다"
assert_eq "" "$(_missing "go" "go")" \
  "[착지게이트] 조각이 덮은 언어는 빠진 것이 아니다"
assert_eq "go" "$(_missing "go" "")" \
  "[착지게이트] 덮인 언어가 하나도 없으면 바뀐 언어가 전부 빠진 것이다"
assert_eq "go" "$(_missing "go" "gox")" \
  "[착지게이트] 낱말 단위 비교 — go 는 gox 로 덮이지 않는다"

# 면제 판정 — 이유가 빈 표지는 면제가 아니다. 살아 있는 검사는 빈 이유를 한 번도 본 적이 없다(실측 2026-11-14 SILENT).
assert_eq "1" "$(printf '%s\n' 'fix(go): 주석 [no-changelog: 주석만 고쳤다]' | _exemptions no-changelog)" \
  "[착지게이트] 이유가 있는 면제 표지 하나를 세야 한다"
assert_eq "0" "$(printf '%s\n' 'fix: a [no-changelog: ]' 'fix: b [no-changelog:]' 'fix: c [no-changelog:    ]' 'fix: d' | _exemptions no-changelog)" \
  "[착지게이트] 이유가 빈 면제 표지를 세면 안 된다 — 빈 이유로 게이트가 꺼진다"
# 표지 둘은 서로를 면제하지 않는다 — `no-changelog` 는 조각 삭제를, `changelog-drop` 은 조각 없는 소스 변경을 덮지 않는다.
assert_eq "1" "$(printf '%s\n' 'chore: 중복 조각을 합쳤다 [changelog-drop: 같은 노트 둘]' | _exemptions changelog-drop)" \
  "[착지게이트] 이유가 있는 changelog-drop 표지 하나를 세야 한다"
assert_eq "0" "$(printf '%s\n' 'fix: a [changelog-drop: ]' 'fix: b [changelog-drop:]' 'fix: c [no-changelog: 주석]' | _exemptions changelog-drop)" \
  "[착지게이트] 빈 이유의 changelog-drop · 다른 표지(no-changelog)를 조각 삭제의 면제로 세면 안 된다"
assert_eq "0" "$(printf '%s\n' 'chore: x [changelog-drop: 합쳤다]' | _exemptions no-changelog)" \
  "[착지게이트] changelog-drop 표지를 no-changelog 면제로 세면 안 된다"
# 자리표시 이유 — 표지 꼴을 인용한 본문(`[<표지>: <이유>]` 등)은 면제가 아니다. 두 표지 모두.
for _mk in no-changelog changelog-drop; do
  assert_eq "0" "$(printf '%s\n' "a [$_mk: <이유>]" "b [$_mk: <reason>]" "c [$_mk: …]" "d [$_mk: ...]" "e [$_mk:  <이유>  ]" | _exemptions "$_mk")" \
    "[착지게이트] 자리표시 이유(<이유> · <reason> · … · ...)를 $_mk 면제로 세면 안 된다"
  assert_eq "1" "$(printf '%s\n' "a [$_mk: <이유>]" "b [$_mk: 중복 노트를 합쳤다 <#12>]" | _exemptions "$_mk")" \
    "[착지게이트] 자리표시 옆의 진짜 이유는 $_mk 면제로 센다"
done

# 잃은 조각 판정 — 실패한 dropped 는 빈 출력이어도 · 면제가 있어도 error 다. 잃은 언어는 면제가 없으면 fail 이다.
assert_eq "ok" "$(_drop_verdict 0 '' 0)" "[착지게이트] 잃은 언어가 없으면 ok"
assert_eq "fail go php" "$(_drop_verdict 0 'go php' 0)" "[착지게이트] 잃은 언어가 있고 면제가 없으면 fail — 그 언어를 댄다"
assert_eq "exempt" "$(_drop_verdict 0 'go' 1)" "[착지게이트] 잃은 언어가 있어도 이유 있는 changelog-drop 면제가 있으면 exempt"
assert_eq "error 1" "$(_drop_verdict 1 '' 0)" "[착지게이트] 실패한 dropped 의 빈 출력을 「잃은 것 없음」으로 읽으면 안 된다"
assert_eq "error 1" "$(_drop_verdict 1 '' 1)" "[착지게이트] 면제 표지가 실패한 dropped 를 덮으면 안 된다"

# ── 공허 방지 — 글롭이 **언어마다** 실제로 무언가를 잡는가 ──────────────────────────
# ⚠️ 숫자 하한(「N 개 이상」)을 두지 않는다. 파일이 정당하게 줄면 그 수를 다시 맞춰야 하고,
# 그렇게 재보정되는 수는 결국 아무도 안 본다. **언어마다 ≥1** 은 재보정되지 않는 규칙이고,
# 한 언어의 배치가 바뀌어 글롭이 조용히 빗나가는 것(=이 게이트가 그 언어에서 꺼지는 것)을
# 정확히 그 언어에서 잡는다.
_glob_count() { # $1 = pathspec
  ( cd "$ROOT" && git ls-files -- "$1" ) | _shipped | grep -c . || true
}
for _spec in 'java/*/src/main/*' 'python/src/keycloak_sdk/*' 'node/src/*' 'dotnet/src/*' \
             'php/src/*' 'rust/src/*' 'ruby/lib/*' 'kotlin/src/main/*' 'go/*.go'; do
  _n="$(_glob_count "$_spec")"
  assert_eq "yes" "$([ "$_n" -ge 1 ] && echo yes || echo no)" \
    "[착지게이트] '$_spec' 가 게시 소스를 0 개 잡는다 — 그 언어에서 게이트가 꺼져 있다"
done

# ── 살아 있는 검사 — 이 브랜치가 게시 소스를 고쳤다면 그 언어의 조각이 생겼는가 ──────
_head="$(cd "$ROOT" && git rev-parse HEAD)"
_base=''
if [ -n "${GITHUB_BASE_REF:-}" ]; then
  _base="$(cd "$ROOT" && git merge-base "origin/$GITHUB_BASE_REF" HEAD 2>/dev/null || true)"
else
  _base="$(cd "$ROOT" && git merge-base origin/main HEAD 2>/dev/null || true)"
fi

# ⚠️ **CI 에서 기준점을 못 잡으면 실패다**(스킵이 아니다). 얕은 클론이나 못 가져온 ref 로
# 비교 대상이 사라지면 이 게이트는 아무것도 안 보면서 초록을 낸다 — 게이트가 없는 것과
# 구분되지 않는다. 로컬에서는 origin 이 없을 수 있으므로 안내만 하고 넘어간다.
if [ -z "$_base" ]; then
  if [ "${GITHUB_ACTIONS:-}" = 'true' ]; then
    assert_eq "base-resolved" "base-missing" \
      "[착지게이트] CI 인데 비교 기준(merge-base)을 못 잡았다 — fetch-depth 와 origin ref 를 확인하라(조용히 통과시키지 않는다)"
  else
    printf '[착지게이트] origin 기준점이 없어 살아있는 검사는 건너뛴다(판정기 음성대조는 위에서 돌았다)\n'
  fi
elif [ "$_base" = "$_head" ]; then
  printf '[착지게이트] 기준점과 HEAD 가 같다 — 이 범위에 변경이 없다\n'
else
  _changed="$(cd "$ROOT" && git diff --name-only "$_base" "$_head")"
  _ship="$(printf '%s\n' "$_changed" | _shipped)"
  if [ -z "$_ship" ]; then
    printf '[착지게이트] 이 범위는 게시 라이브러리 소스를 건드리지 않았다 — 대상 아님\n'
  else
    # 면제: `[no-changelog: <이유>]` 에서 **이유가 비어 있지 않은 것**만 센다(위 _exemptions).
    _exempt="$(cd "$ROOT" && git log --format='%B' "$_base..$_head" | _exemptions no-changelog)"
    if [ "$_exempt" -gt 0 ]; then
      printf '[착지게이트] `[no-changelog: …]` 면제 %s 건 — 게시 소스 %s 개 변경을 통과시킨다\n' \
        "$_exempt" "$(printf '%s\n' "$_ship" | grep -c .)"
    else
      # ⚠️ `covered` 가 실패하면 빈 값을 「아무것도 안 늘었다」로 읽지 않고 그 사유를 단언으로 낸다.
      _c=0
      _err="$(mktemp)"
      _covered="$(node "$DIR/../changelog.mjs" covered --root="$ROOT" --base="$_base" 2>"$_err")" || _c=$?
      _why="$(tr '\n' ' ' < "$_err")"
      rm -f "$_err"
      assert_eq "0" "$_c" \
        "[착지게이트] changelog.mjs covered 가 실패했다(종료 $_c) — $_why"
      _langs_changed="$(printf '%s\n' "$_ship" | _langs)"
      _gap="$(_missing "$_langs_changed" "$_covered")"
      assert_eq "" "$_gap" \
        "[착지게이트] 게시 소스를 고쳤는데 그 언어의 조각이 없다 — 빠진 언어: $(printf '%s' "$_gap" | tr '\n' ' '). changelog.d/<YYYY-MM-DD>-<슬러그>.txt 에 한 건 적거나(쓰는 법: CONTRIBUTING.md), 소비자 행동이 안 바뀐다면 커밋에 '[no-changelog: <이유>]' 를 남겨라(이유에 ']' 불가). 대상: $(printf '%s\n' "$_ship" | tr '\n' ' ') 릴리스 범프 PR(ruby/lib/keycloak_sdk/version.rb 의 판 상수)은 노트를 새로 쓰지 말고 '[no-changelog: release]' 를 단다."
    fi
  fi

  # ⚠️ 잃은 조각 — 기준의 조각을 지우거나 langs 를 줄인 범위(같은 범위에서 그 언어의 날짜 절을 얻은 릴리스는 뺀다 — dropped).
  # 게시 소스 변경 여부와 **무관하게** 돈다: 노트를 잃는 PR 은 대개 소스를 건드리지 않는다. 판정은 위 _drop_verdict 하나다.
  _d=0
  _derr="$(mktemp)"
  _dropped="$(node "$DIR/../changelog.mjs" dropped --root="$ROOT" --base="$_base" 2>"$_derr")" || _d=$?
  _dwhy="$(tr '\n' ' ' < "$_derr")"
  rm -f "$_derr"
  _dex="$(cd "$ROOT" && git log --format='%B' "$_base..$_head" | _exemptions changelog-drop)"
  _dv="$(_drop_verdict "$_d" "$_dropped" "$_dex")"
  case "$_dv" in
    ok) printf '[착지게이트] 기준의 조각에서 잃은 언어가 없다\n' ;;
    exempt) printf '[착지게이트] `[changelog-drop: …]` 면제 %s 건 — 잃은 언어 %s 를 통과시킨다\n' "$_dex" "$_dropped" ;;
    error*) assert_eq "ok" "$_dv" "[착지게이트] changelog.mjs dropped 가 실패했다 — $_dwhy" ;;
    *) assert_eq "ok" "$_dv" \
         "[착지게이트] 기준의 조각을 지우거나 langs 를 줄였는데 이 범위에 그 언어의 날짜 절(release)이 없다 — 잃은 언어: $_dropped. 노트를 되살리거나, 의도한 삭제 · 축소(중복 합치기 등)라면 커밋에 '[changelog-drop: <이유>]' 를 남겨라(이유에 ']' 불가)." ;;
  esac
fi

assert_report
