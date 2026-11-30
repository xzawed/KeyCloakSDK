#!/usr/bin/env sh
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
. "$DIR/../lib/deploy-facts.sh"
DOC="$DIR/../../DEPLOY.md"
body="$(cat "$DOC")"

# ⚠️ **`assert_contains "$body" ""` 는 항상 참이다 — 그래서 이 파일은 자기 전제를 못 지켰다.**
# 실측(2026-09-15, `scripts/probe.sh`): `df_tag`·`df_secrets` 를 빈 값으로, `DEPLOY_LANGS` 를 빈
# 문자열로 만드는 변이가 **셋 다 `SILENT`** 였다(기대값이 비면 포함 검사가 무조건 통과하고,
# 언어 목록이 비면 루프가 아예 안 돈다). 셋 다 자매 가드 `test-deploy-facts.sh` 는 잡는다 —
# 즉 **구멍이 아니라 「비공허성을 옆 파일에서 빌려 쓴다」**이고, 이 파일만 돌리면 공허하다.
# 아래 둘이 그 빚을 갚는다.

# (1) **언어 우주는 트리에서 파생해 대조한다**(비순환). `DEPLOY_LANGS` 자신을 세면 그것이 비었을
# 때 하한도 0 이 되어 같이 무너진다 — 그래서 원천을 `df_tree_langs`(빌드 매니페스트를 가진
# 최상위 디렉터리)로 둔다. 열 번째 언어가 들어오면 여기서 먼저 빨개진다.
# 판정기 — <트리 언어들> <DEPLOY_LANGS> → 뒤에 없는 앞의 언어(앞 공백 구분). 아래 음성 대조가 같은 함수를 먹인다.
_dm_missing() {
  _dm_m=''
  for _dm_l in $1; do
    printf '%s\n' $2 | grep -qx "$_dm_l" || _dm_m="$_dm_m $_dm_l"
  done
  printf '%s' "$_dm_m"
}
_dm_tree="$(df_tree_langs "$DIR/../..")"
# 공허 하한 — git 이 아닌 트리에서 파생이 비자 루프가 아무것도 안 보고 통과했다(실측 2026-11-14 SILENT).
_dm_tn=0; for _dm_l in $_dm_tree; do _dm_tn=$((_dm_tn + 1)); done
assert_eq "ok" "$([ "$_dm_tn" -ge 1 ] && echo ok || echo EMPTY)" \
  "[배포 문서] df_tree_langs 가 언어를 하나도 못 냈다 — git 이 아닌 트리이거나 파생이 깨졌다(대조가 공허해진다)"
_dm_miss="$(_dm_missing "$_dm_tree" "$DEPLOY_LANGS")"
assert_eq "" "$_dm_miss" \
  "[배포 문서] 트리에 있는 언어가 DEPLOY_LANGS 에 없다 —$_dm_miss (그 언어는 이 파일에서 조용히 빠진다)"
# 음성 대조 — 트리에만 있는 열 번째 언어를 짚는다(판정기가 늘 통과하지 않는다, 실측 2026-11-14 SILENT).
assert_eq " zig" "$(_dm_missing "python zig" "$DEPLOY_LANGS")" \
  "[음성대조] 트리에만 있는 언어(zig)를 _dm_missing 이 짚지 못한다 — 판정이 늘 통과한다"

# (2) **기대값이 비면 그 대조는 아무것도 안 한 것이다** — 값을 쓰기 전에 값이 있는지 단언한다.
#
# ⚠️ 태그 대조는 **본문이 아니라 준비 매트릭스의 그 언어 행**을 본다. 본문 포함 검사였을 때 java
# 의 `v*` 는 형제 태그(`kotlin-v*`·`py-v*`…) 안에 늘 들어 있어(14 회 중 단독 1 회) 행을
# `java-v*` 로 틀리게 적어도, 지워도 통과했다(변이 둘 다 SILENT, 2026-09-24). 셀 경계까지 넣어야
# 부분 문자열로 흡수되지 않고, 행으로 좁혀야 두 행의 태그가 뒤바뀐 것도 잡힌다.
_dm_row_label() { case "$1" in
  python) echo Python ;; dotnet) echo .NET ;; ruby) echo Ruby ;; node) echo Node ;;
  rust) echo Rust ;; java) echo Java ;; kotlin) echo Kotlin ;; go) echo Go ;; php) echo PHP ;;
  *) echo "" ;;
esac; }
# 시크릿 판정기 — <본문> <이름> → ok | MISSING. 아래 음성 대조가 같은 함수를 먹인다.
# ⚠️ 이름 경계까지 본다 — `SIGNING_IN_MEMORY_KEY` 는 `…_PASSWORD` 의 부분 문자열이라 맨 포함 검사는 짧은 쪽이 빠져도 통과한다.
_dm_has_secret() {
  printf '%s\n' "$1" | grep -qE "(^|[^A-Za-z0-9_])$2([^A-Za-z0-9_]|\$)" && echo ok || echo MISSING
}
for L in $DEPLOY_LANGS; do
  _dm_tag="$(printf "$(df_tag "$L")" X.Y.Z | sed 's/X.Y.Z/*/')"
  _dm_ok=1; [ -n "$_dm_tag" ] && _dm_ok=0
  assert_eq "ok" "$(ok_if "$_dm_ok" EMPTY)" "[배포 문서] df_tag $L 이 빈 값이다 — 대조가 공허해진다"
  _dm_label="$(_dm_row_label "$L")"
  _dm_row="$(printf '%s\n' "$body" | grep -F "| **${_dm_label:-?}** |" | head -1 || true)"
  assert_contains "$_dm_row" "| \`$_dm_tag\` |" \
    "태그포맷 $L — 준비 매트릭스의 '${_dm_label:-?}' 행에 '$_dm_tag' 셀이 없다(행 라벨 표에 없는 언어면 여기 추가)"
  _dm_sec="$(df_secrets "$L")"
  # ⚠️ 시크릿이 **정당하게 0개**인 언어가 있다(OIDC/none) — 그래서 여기는 「비었나」가 아니라
  # 「셋 중 몇이 비었나」를 센다. 전부 비면 SSOT 가 죽은 것이다.
  [ -n "$_dm_sec" ] && _dm_sec_any=0
  for s in $_dm_sec; do assert_eq "ok" "$(_dm_has_secret "$body" "$s")" "시크릿 $s"; done
done
# 시크릿을 하나라도 낸 언어가 있어야 한다(전부 빈 값 = `df_secrets` 가 죽었다).
assert_eq "ok" "$(ok_if "${_dm_sec_any:-1}" NONE)" \
  "[배포 문서] 아홉 언어 어디에서도 시크릿 이름이 안 나왔다 — df_secrets 가 죽었나?"
# 음성 대조 — `SIGNING_IN_MEMORY_KEY` 는 `SIGNING_IN_MEMORY_KEY_PASSWORD` 의 부분 문자열이다. 긴 쪽만 적힌 본문에서
# 짧은 쪽이 빠졌다고 짚어야 한다(실측 2026-11-14 SILENT).
_dm_sec_fx='Set `SIGNING_IN_MEMORY_KEY_PASSWORD` in the repository secrets.'
assert_eq "MISSING" "$(_dm_has_secret "$_dm_sec_fx" SIGNING_IN_MEMORY_KEY)" \
  "[음성대조] _PASSWORD 형만 적힌 본문에서 SIGNING_IN_MEMORY_KEY 가 있다고 본다 — 이름 경계가 없다"
assert_eq "ok" "$(_dm_has_secret "$_dm_sec_fx" SIGNING_IN_MEMORY_KEY_PASSWORD)" \
  "[대조] 적힌 이름(SIGNING_IN_MEMORY_KEY_PASSWORD)을 못 찾는다 — 오탐"
assert_eq "ok" "$(_dm_has_secret 'Set `SIGNING_IN_MEMORY_KEY`.' SIGNING_IN_MEMORY_KEY)" \
  "[대조] 코드 스팬 속 이름(SIGNING_IN_MEMORY_KEY)을 못 찾는다 — 오탐"
# dry-run 명령은 `df_dryrun`이 SSOT인데 DEPLOY.md는 그것을 **손으로 베낀 9줄**이고, 여태 둘을
# 대조하는 것이 없었다. 실제로 갈라진 적이 있다 — kotlin이 `gradle -p kotlin publishToMavenLocal`
# 로 남아 있었고, 이 기계에는 gradle이 PATH에 없어 문서대로 하면 실행조차 되지 않았다. 래퍼로
# 옮긴 커밋이 rules만 고치고 SSOT와 런북은 두고 갔다.
# ⚠️ **이 검사의 사각지대**: 포함 검사라 "DEPLOY가 SSOT보다 **더** 말하는" 경우(뒤에 플래그를
# 덧붙인 경우)는 잡지 못한다. 실현된 부류(복사본이 낡아 SSOT 명령을 더는 담지 않음)를 잡는다.
# 추출·정확일치로 바꾸려면 `- dry-run:` 인라인과 펜스 블록 두 형식을 모두 파싱해야 하는데,
# 그 파서가 조용히 빗나가면 이 검사 자체가 공허해진다 — 포함 검사 + 사각지대 명시가 낫다.
_dm_dr_n=0
for L in $DEPLOY_LANGS; do
  _dr="$(df_dryrun "$L" 2>/dev/null || true)"
  [ -n "$_dr" ] || continue   # dry-run이 없는 언어는 대조 대상이 아니다
  _dm_dr_n=$((_dm_dr_n + 1))
  assert_contains "$body" "$_dr" "DEPLOY.md의 $L dry-run이 df_dryrun(SSOT)과 다르다"
done
# 공허 하한 — 빈 값은 건너뛰므로 df_dryrun 이 전부 비면 하나도 대조하지 않고 통과했다(실측 2026-11-14 SILENT).
assert_eq "ok" "$([ "$_dm_dr_n" -ge 1 ] && echo ok || echo NONE)" \
  "[배포 문서] dry-run 을 하나도 대조하지 않았다 — df_dryrun 이 죽었나?"

# 두 도우미 스크립트 참조
assert_contains "$body" "scripts/release-readiness.sh" "readiness 참조"
assert_contains "$body" "scripts/release-trigger.sh" "trigger 참조"
# PHP 게시 확인은 미러 확인 스크립트를 부른다 — 런북이 오래 그것을 몰라 미러 태그와 Packagist 페이지를
# 사람 눈에 맡겼다(deploy-php-mirror-gap). 이름 등장만 보면 주석 속 사본에도 참이라 §9 PHP 절의
# 「Deployment check」 줄로 좁힌다. 절 제목이 바뀌면 빈 값이 되어 여기서 빨개진다.
_dm_php_check="$(awk '/^### 9\. PHP/{f=1;next} f&&/^### /{f=0} f&&/^- Deployment check:/' "$DOC")"
assert_contains "$_dm_php_check" "sh scripts/check-php-mirror.sh <X.Y.Z>" "§9 PHP 게시 확인이 check-php-mirror.sh <버전> 을 부른다"

# 런북이 룰셋을 안다 — `.github/rulesets/*.json` · `.github/rulesets-mirror/*.json` 의 정의마다 DEPLOY.md 가 그 이름이나
# 파일을 적는다. 미러 룰셋 둘(#311)을 런북이 오래 몰라 §6 이 룰셋이 막는 철회 경로를 안내했다(deploy-php-mirror-gap ·
# deploy-narrative-stale). ⚠️ 경계까지 본다 — 이름은 백틱으로(`RELEASE-TAGS-CREATE` 는 `…-GO` 안에도 있다), 파일은
# 디렉터리까지(미러의 `tags-immutable.json` 은 본 저장소 것과 이름이 같아, 맨 파일 이름이면 음성 대조가 그렇게 통과했다).
# 판정기 — <정의 파일> <본문> → ok | MISSING:<이름> | NONAME. 아래 음성 대조가 같은 함수를 먹인다.
# ⚠️ 이름은 JSON 으로 읽는다 — 줄 단위 `sed` 는 한 줄 JSON 에서 빈 값을 냈다. 이름을 못 읽으면 형태를 만들지 않고
# NONAME 으로 실패한다(빈 이름의 형태 ``는 코드 펜스에 맞는다). 경로는 인자로 넘긴다(스크립트 문자열에 넣지 않는다).
_dm_rs_check() {
  _rs_name="$(node -e 'const j = JSON.parse(require("fs").readFileSync(process.argv[1], "utf8")); process.stdout.write(typeof j.name === "string" ? j.name : "")' "$1" 2>/dev/null || true)"
  [ -n "$_rs_name" ] || { printf 'NONAME'; return 0; }
  _rs_base="$(basename "$1")"
  case "$1" in
    */rulesets-mirror/*) _rs_forms="\`$_rs_name\`|rulesets-mirror/$_rs_base" ;;
    *) _rs_forms="\`$_rs_name\`|\`$_rs_base|rulesets/$_rs_base" ;;
  esac
  _rs_ok="MISSING:$_rs_name"
  _ifs="$IFS"; IFS='|'
  for _form in $_rs_forms; do case "$2" in *"$_form"*) _rs_ok=ok ;; esac; done
  IFS="$_ifs"
  printf '%s' "$_rs_ok"
}
_dm_rs_n=0
for _f in "$DIR/../../.github/rulesets"/*.json "$DIR/../../.github/rulesets-mirror"/*.json; do
  [ -f "$_f" ] || continue
  _dm_rs_n=$((_dm_rs_n + 1))
  assert_eq "ok" "$(_dm_rs_check "$_f" "$body")" "[배포 문서] 룰셋 $(basename "$_f")을 DEPLOY.md 가 모른다"
done
assert_eq "ok" "$([ "$_dm_rs_n" -ge 6 ] && echo ok || echo "ONLY-$_dm_rs_n")" \
  "[배포 문서] 대조한 룰셋 정의가 6 개 미만이다 — glob 이 빗나갔거나 정의가 사라졌다"
# 음성 대조 — 런북이 모르는 룰셋은 JSON 모양(여러 줄 · 한 줄)과 무관하게 짚는다. 한 줄 JSON 에서 이름 추출이 비면
# 형태가 빈 백틱 둘(``)이 되어 런북의 코드 펜스에 맞았다(실측 2026-11-14: 모르는 룰셋을 더해도 83 passed 0 failed).
_dm_fx="$(mktemp -d)"
mkdir -p "$_dm_fx/rulesets" "$_dm_fx/rulesets-mirror"
printf '%s\n' '{' '  "name": "NOT-IN-RUNBOOK",' '  "target": "tag",' '  "enforcement": "active"' '}' > "$_dm_fx/rulesets/zz-pretty.json"
printf '%s\n' '{ "name": "NOT-IN-RUNBOOK", "target": "tag", "enforcement": "active" }' > "$_dm_fx/rulesets/zz-oneline.json"
printf '%s\n' '{ "name": "NOT-IN-RUNBOOK", "target": "branch", "enforcement": "active" }' > "$_dm_fx/rulesets-mirror/zz-oneline.json"
for _f in rulesets/zz-pretty.json rulesets/zz-oneline.json rulesets-mirror/zz-oneline.json; do
  assert_eq "MISSING:NOT-IN-RUNBOOK" "$(_dm_rs_check "$_dm_fx/$_f" "$body")" \
    "[음성대조] 런북이 모르는 룰셋($_f)을 _dm_rs_check 가 짚지 못한다"
done
printf '%s\n' '{ "target": "tag", "enforcement": "active" }' > "$_dm_fx/rulesets/zz-noname.json"
assert_eq "NONAME" "$(_dm_rs_check "$_dm_fx/rulesets/zz-noname.json" "$body")" \
  "[음성대조] 이름을 못 읽은 룰셋을 통과시킨다 — 빈 이름의 형태가 코드 펜스에 맞는다"
rm -rf "$_dm_fx"

# PHP 게이트 — `php-release.yml` 의 `split` 이 기다리는 잡을 런북의 두 문장(§1 「PHP's gate」 · §2-D)이 전부 적는다.
# 두 문장은 오래 `verify`(+ `integration`)만 적었고, 그 사이 `version` · `install-smoke` 가 들어왔다.
_dm_needs="$(awk '/^  split:/{f=1} f&&/^    needs:/{print; exit}' "$DIR/../../.github/workflows/php-release.yml" \
  | sed 's/#.*//; s/.*needs: *\[//; s/\].*//; s/,/ /g')"
assert_eq "ok" "$(set -- $_dm_needs; [ "$#" -ge 2 ] && echo ok || echo "ONLY-$#")" \
  "[배포 문서] php-release.yml split 의 needs 를 2 개 이상 읽지 못했다 — 대조가 공허해진다"
_dm_gate1="$(grep -m1 "PHP's gate" "$DOC" || true)"
_dm_gate2="$(grep -m1 'What `php-release.yml` does instead' "$DOC" || true)"
for _j in $_dm_needs; do
  assert_contains "$_dm_gate1" "\`$_j\`" "[배포 문서] §1 「PHP's gate」 가 split 의 needs \`$_j\` 를 적지 않는다"
  assert_contains "$_dm_gate2" "\`$_j\`" "[배포 문서] §2-D 가 split 의 needs \`$_j\` 를 적지 않는다"
done

# ⚠️ **참조가 있다는 것과 그 명령이 맞는 답을 준다는 것은 다르다.** 위 `assert_contains` 는
# 스크립트 **이름의 등장**만 보므로, `--version` 이 빠져 엉뚱한 답을 주는 호출에도 참이다 —
# 그래서 이 결함이 살아남았다(실측 2026-09-09).
#
# `release-readiness.sh` 는 `--version` 이 없으면 **이미 게시된 버전**의 상태를 읽는다:
#     ./scripts/release-readiness.sh java                 → tag=present  「태그 이미 존재」
#     ./scripts/release-readiness.sh --version 1.0.1 java → tag=none     + 실제 수동 절차
# 릴리스를 앞둔 사람이 앞엣것을 치면 **다른 질문의 답**을 받는다. 그 순간은 비가역 직전이다.
#
# 그래서 「사람에게 시키는 호출에는 `--version` 이 붙어 있다」를 본다. `--version` 을 설명하는
# 문법 안내(`[--version <X.Y.Z>]`)는 대상이 아니므로, **언어 인자가 곧바로 붙은 호출**만 센다.
# 판정기 — <본문> → 그런 호출(한 줄에 하나). 아래 양성 대조가 같은 함수를 먹인다.
_dm_bad_calls() { printf '%s\n' "$1" | grep -oE 'release-readiness\.sh +[a-z]+' || true; }
_bad_calls="$(_dm_bad_calls "$body")"
assert_eq "" "$_bad_calls" \
  "DEPLOY.md 가 --version 없이 release-readiness.sh 를 치라고 한다 — 그 호출은 이미 게시된 버전을 읽는다"
# 양성 대조 — 위반 호출을 실제로 짚고, `--version` 을 붙인 호출은 짚지 않는다(실측 2026-11-14 SILENT).
assert_eq "release-readiness.sh java" "$(_dm_bad_calls 'Run `./release-readiness.sh java` before tagging.')" \
  "[양성대조] --version 없는 readiness 호출을 _dm_bad_calls 가 짚지 못한다 — 이 부재 검사가 공허하다"
assert_eq "" "$(_dm_bad_calls 'Run `./release-readiness.sh --version 1.0.1 java` before tagging.')" \
  "[대조] --version 을 붙인 호출까지 짚는다 — 오탐"
# 인증모델 그룹 헤딩 존재
# ⚠️ DEPLOY.md는 사용자 대상 문서라 영문이다(문서 언어 규칙). 예전 이 어서션은 한글 "준비상태
# 매트릭스"를 찾고 있었는데 문서가 영문으로 번역되면서 계속 실패하고 있었다(이 테스트는 어떤 CI
# 워크플로에도 연결돼 있지 않아 드리프트가 드러나지 않았다). 헤딩 텍스트 기준으로 맞춘다.
assert_contains "$body" "Readiness Matrix" "매트릭스 섹션"
assert_contains "$body" "human-gate" "human-gate 원칙"

# 권장 순서는 복구가능성 축이다(deploy-facts.sh의 DEPLOY_LANGS와 같은 순서를 문서도 말해야 한다).
order="$(echo "$DEPLOY_LANGS" | sed 's/ / → /g')"
assert_contains "$body" "$order" "권장 배포 순서(복구가능성) = DEPLOY_LANGS"

# PHP는 웹훅이 아니라 subtree split 미러다 — 미러 저장소·시크릿·1회 사람 설정이 문서에 있어야 한다.
assert_contains "$body" "xzawed/keycloak-sdk-php" "PHP 미러 저장소"
assert_contains "$body" "git subtree split --prefix=php" "PHP split 방식"

# 시크릿 미설정이 "조용한 스킵"이라는 옛 서술이 남아 있으면 안 된다(dotnet·kotlin 둘 다 fail-closed).
assert_not_contains "$body" "silently skipped" "조용한 스킵 서술 잔존"
assert_not_contains "$body" "silently skips" "조용한 스킵 서술 잔존(2)"

# 게시 이력에 대한 정직성 — ⚠️ 이 어서션은 두 번 잘못 설계됐다. 그 이력을 남긴다.
#
# (1) 처음에는 `assert_contains "$body" "zero tags"`였다. 낡음을 잡으라고 둔 어서션인데, 사실이
#     바뀌자(첫 태그 `php-v0.1.0-rc.1`) **낡은 주장을 강제하는 쪽으로 뒤집혔다** — 문서를 진실에
#     맞추면 테스트가 빨간불이 되는 상태. 상수를 못박은 가드의 전형적 실패다.
# (2) 그래서 `git tag -l`과 대조하도록 바꿨는데 그것도 틀렸다. CI의 `actions/checkout`은 기본적으로
#     **태그를 가져오지 않아** 거기서는 항상 0이다. "실제와 대조"한다고 믿었지만 실제로는 체크아웃
#     산물에 기댄 것이었고, 로컬 통과·CI 실패로 드러났다.
#
# 지금은 **환경과 무관하게 참인 것**에 건다: 게시는 단방향이다. 한번 태그를 밀고 한번 레지스트리에
# 올라가면 그 사실은 되돌아가지 않으므로, 아래 절대 표현들은 앞으로 영원히 거짓이다. 존재 여부만
# 보면 되고 네트워크도 git 상태도 필요 없다.
assert_not_contains "$body" "zero tags" "이미 태그가 밀렸는데 문서가 'zero tags'라고 주장한다"
assert_not_contains "$body" "has ever executed, not once" "릴리스 워크플로가 실행됐는데 '한 번도 없다'고 주장한다"
assert_not_contains "$body" "nothing has ever been published to a public registry" \
  "PHP가 Packagist에 게시됐는데 문서가 '어디에도 게시된 적 없다'고 주장한다"
# 2026-08-18: 정식 `0.1.0` 아홉 게시로 늘어난 영원-거짓 절대 표현 둘. 같은 단방향 원리다 —
# 한번 정식이 나오면 "정식이 없다"·"전부 프리릴리스다"는 다시 참이 될 수 없다.
# ⚠️ **이것은 blacklist이고 일반화하지 않는다.** 새 문구로 다시 쓴 현재형 상태 스냅샷은 못 잡는다
# (실측: 삭제 전 문장을 되돌렸을 때 19종 자가테스트가 전부 초록이었다). 목록을 늘려 일반화를
# 흉내내지 말 것 — 런북이 fleet 상태를 말하지 않는다는 규칙이 진짜 방어이고, 이 둘은 이미
# 태워 본 문구에 대한 묘비일 뿐이다.
assert_not_contains "$body" "none has a stable release" \
  "아홉 전부 정식 게시인데 런북이 '정식이 없다'고 주장한다"
assert_not_contains "$body" "all as prereleases" \
  "아홉 전부 정식 게시인데 런북이 '전부 프리릴리스'라고 주장한다"
# python(py-v0.1.0rc1 → PyPI)·dotnet(dotnet-v0.1.0-rc.1 → NuGet)이 게시되면서 늘어난
# 영원-거짓 절대 표현들 — 같은 단방향 원리로 금지 목록에 추가한다.
assert_not_contains "$body" "Exactly one tag has ever been pushed" \
  "태그가 셋인데 문서가 '정확히 하나'라고 주장한다"
assert_not_contains "$body" "The other eight languages are unpublished" \
  "python·dotnet이 게시됐는데 문서가 '나머지 여덟 미게시'라고 주장한다"
assert_not_contains "$body" "what remains is the Packagist registration" \
  "Packagist 등록이 끝났는데 문서가 '등록이 남았다'고 주장한다"
# 밀린 태그·게시 사실 자체는 단방향(한번 참이면 영원히 참)이라 존재 어서션이 안전하다 —
# 문서가 게시 이력을 기록에서 지우면 잡는다.
assert_contains "$body" "php-v0.1.0-rc.1" "PHP 첫 태그(리허설) 기록"
assert_contains "$body" "py-v0.1.0rc1" "Python 첫 태그 기록"
assert_contains "$body" "dotnet-v0.1.0-rc.1" ".NET 첫 태그 기록"
assert_contains "$body" "rust-v0.1.0-rc.1" "Rust 첫 태그 기록"
# (과대주장 방지 — "나머지 N개는 미게시"는 아래 SSOT 블록이 파생값으로 대조한다.)

# ---- 게시 현황을 SSOT(`DF_PUBLISHED`)로 대조한다 ----
#
# ⚠️ **어서션이 변별력을 갖는지 반드시 변이로 확인할 것.** 이 블록의 첫 판은 게시된 언어의
# **이름**이 DEPLOY.md에 있는지만 봤는데, 그건 아무것도 잡지 못했다 — 이 문서에서 미게시 언어가
# 게시 언어보다 오히려 더 자주 등장한다(실측: Go 26회·Ruby 24회 vs Rust 10회·.NET 12회). 즉
# "Rust가 언급된다"는 게시 여부와 무관하게 항상 참이라 초록불이 커버리지처럼 보일 뿐이었다.
# 실제로 crates.io 문구를 라이브 목록에서 지우는 변이가 통과했다.
#
# ---- 2026-08-18: 이 추출기는 **폐기했다** ----
#
# 여기 있던 검사는 DEPLOY.md 첫머리의 "무엇이 지금 레지스트리에 살아있는가" 한 문장을
# `grep -F 'live on public registries'`로 뽑아 각 언어의 레지스트리명·좌표를 요구했다.
# 그 문장이 **존재해서는 안 되는 것**으로 판정되면서(런북에 현재형 상태 스냅샷을 두지 않는다),
# 이 어서션은 결함을 방어하는 anti-invariant가 됐다 — 낡은 lede를 지우면 테스트가 실패했다.
# 게다가 `set -eu` 아래서 grep이 빈 결과를 내면 스크립트가 **출력 한 줄 없이 exit 1**로 죽어,
# 이 파일 상단이 경고하는 바로 그 모양이 됐다(실측: exit=1, stdout 0줄).
#
# 게시 **버전**은 `df_published_version`이 소유하고 언어별 README·getting-started가 이미
# 추출+정확비교로 잠근다. 런북이 그것을 다시 적을 이유가 없으므로 대조할 자리도 없다.
# 아래 개수 대조는 남긴다 — 그건 문서가 여전히 말하는(그리고 말해도 되는) 축이다.

# ⚠️ 미게시 언어는 **존재를 요구하지 않는다** — 그것이 (1)의 함정이다. 미게시는 되돌릴 수 있는
# (게시하면 끝나는) 상태라, "미게시라고 적혀 있어야 한다"는 어서션은 게시하는 순간 낡은 주장을
# 강제한다. 대신 문서가 말하는 미게시 **개수**가 SSOT에서 파생한 값과 맞는지만 본다 — 이쪽은
# 양방향이라(문서만 고쳐도, SSOT만 고쳐도) 한쪽만 움직이면 잡힌다.
pub_n=0; for _dfl in $DF_PUBLISHED; do pub_n=$((pub_n + 1)); done
all_n=0; for _dfl in $DEPLOY_LANGS; do all_n=$((all_n + 1)); done
unpub_n=$((all_n - pub_n))
_num_word() { case "$1" in
  1) echo one ;; 2) echo two ;; 3) echo three ;; 4) echo four ;; 5) echo five ;;
  6) echo six ;; 7) echo seven ;; 8) echo eight ;; 9) echo nine ;; *) echo "" ;;
esac; }
_w="$(_num_word "$unpub_n")"
_pw="$(_num_word "$pub_n")"
assert_ok test -n "$_pw"
# ⚠️ 수·복수를 가린다 — 미게시가 1개가 되는 순간 `The other one languages are …`를 요구하게 되고,
# 문서를 옳은 영어로 쓰면 CI가 빨개진다(가드가 문서를 틀리게 만드는 상태). 이 파일 상단이 기록한
# "zero tags" 실패와 같은 부류라 같은 실수를 반복하지 않는다.
#
# ⚠️ **2026-08-17: 미게시가 0이 되는 갈래를 추가했다.** 그 전에는 `_w=""`에서 `assert_ok test -n`이
# 먼저 터지고 `_phrase`가 `The other  languages are unpublished`라는 성립 불가능한 문자열이 됐다
# (go 게시가 설계대로 그것을 터뜨렸다 — 이 파일 4건). 가드를 약화시키지 않고 **방향만 바꾼다**:
# 전부 게시된 동안에는 미게시 수사가 **없을 것**을 요구하고, 대신 밀린 태그 수를 SSOT에서
# 파생해 대조한다(예전엔 그 수가 아무 가드도 없이 손으로만 맞춰져 있었다 — 강화다).
# 열 번째 언어가 미게시로 추가되면 else 가지가 그대로 재무장한다.
if [ "$unpub_n" -eq 0 ]; then
  # ---- 2026-08-18: 밀린 태그 수 어서션 폐기 ----
  # "Nine tags have been pushed so far"를 pub_n(=게시 **언어** 수)에서 파생해 요구했다.
  # **태그 수와 언어 수는 다른 축이다** — 실측 시점 릴리스 태그는 20개였고(아홉 언어 × RC+정식,
  # node·php는 RC를 두 번 태웠다) 가드는 "Nine"을 요구했다. 처음부터 틀린 수를 고정했고,
  # 언어당 두 번째 릴리스가 나오면 반드시 거짓이 된다. 태그 개수는 `git tag -l`이 소유한다.
  :
  assert_not_contains "$body" "languages are unpublished" \
    "아홉 전부 게시인데 DEPLOY.md가 '나머지 N개 미게시'라고 주장한다"
  assert_not_contains "$body" "language is unpublished" \
    "아홉 전부 게시인데 DEPLOY.md가 '나머지 한 개 미게시'라고 주장한다"
fi
# ⚠️ **여기에 "미게시 N개" 문구를 요구하는 else 분기가 있었고, 그것은 문서의 결정과
# 모순이었다.** `DEPLOY.md:3`이 "This document deliberately does not state what is live
# right now."라고 선언한 뒤로, 이 가드가 요구하는 문장은 **써서는 안 되는 문장**이 됐다.
# 아홉 전부 게시라 분기가 도달 불가여서 초록으로 남아 있었을 뿐이고, 열 번째 미게시 언어가
# 들어오는 순간 그 PR은 문서 정책과 이 가드 중 하나를 반드시 어겼다.
# 게시/미게시 **개수**의 소유자는 `DF_PUBLISHED`이고 `release-readiness.sh`가 출력한다.
# 위 `assert_not_contains` 둘은 남는다 — 그쪽은 "말하지 않기로 한 것을 말하지 않는가"라서
# 정책과 같은 방향이다.

# ---- §4 1단계의 복구 명령은 **실행해서** 본다 ----
# ⚠️ 옛 명령 `git checkout -- CHANGELOG.md changelog.d/` 는 `changelog.d/` 에 추적 파일이 하나도 없으면(릴리스가
# 조각을 전부 지운 뒤) `pathspec … did not match` 로 실패하고 CHANGELOG.md 도 되살리지 못한다. 산문 대조가 아니라
# 문서의 명령을 **글자 그대로 뽑아** 일회용 저장소에서 돌린다 — 문구가 바뀌어 뽑지 못하면 FAIL 이다.
_dm_restore="$(tr -d '\r' < "$DOC" | sed -n 's/.*No `ok` line printed → `\([^`]*\)` and rerun.*/\1/p')"
assert_eq "1" "$(tr -d '\r' < "$DOC" | grep -c 'No `ok` line printed → `' || true)" \
  "[배포 문서] §4 1단계의 복구 문장이 정확히 하나여야 한다 — 둘이면 뽑은 명령이 이어 붙는다"
assert_contains "$_dm_restore" "git checkout" \
  "[배포 문서] §4 1단계의 복구 명령(No \`ok\` line printed → \`…\`)을 DEPLOY.md 에서 못 뽑았다 — 문구가 바뀌었다"
_DM_TMP="$(mktemp -d)"
trap 'rm -rf "$_DM_TMP"' EXIT
# 바깥 git 환경(훅이 넘긴 GIT_DIR · 전역 서명 · 훅 경로)이 일회용 저장소로 새지 않게 한다.
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE
_dm_git() { git -C "$_DM_REPO" -c user.name=t -c user.email=t@example.invalid -c commit.gpgsign=false -c core.hooksPath=/dev/null "$@"; }
_dm_repo() { # <이름> — core.autocrlf 를 끈 일회용 저장소, 루트 CHANGELOG.md 하나를 커밋한다
  _DM_REPO="$_DM_TMP/$1"; git init -q -b main "$_DM_REPO" >/dev/null 2>&1
  git -C "$_DM_REPO" config core.autocrlf false
  printf '# Changelog\n\n## [Unreleased]\n' > "$_DM_REPO/CHANGELOG.md"
  _dm_git add CHANGELOG.md
}
_dm_state() { printf '%s' "$(cat "$_DM_REPO/CHANGELOG.md")"; }

# 픽스처 1 — 추적 조각 0(릴리스가 조각을 전부 지웠다). 루트는 깨진 상태.
_dm_repo none; _dm_git commit -q -m base; _dm_orig="$(_dm_state)"
printf 'BROKEN\n' > "$_DM_REPO/CHANGELOG.md"
_dm_rc=0; ( cd "$_DM_REPO" && sh -c "$_dm_restore" ) >/dev/null 2>&1 || _dm_rc=$?
assert_eq "0" "$_dm_rc" "[배포 문서] 복구 명령이 추적 조각 0 에서 실패했다(종료 $_dm_rc)"
assert_eq "$_dm_orig" "$(_dm_state)" "[배포 문서] 복구 명령이 추적 조각 0 에서 CHANGELOG.md 를 되살리지 못했다"
assert_eq "" "$(_dm_git status --porcelain)" "[배포 문서] 복구 뒤 작업 트리가 깨끗해야 한다(추적 조각 0)"
# 대조군 — 옛 명령은 같은 픽스처에서 실패하고 루트를 깨진 채 둔다(이 시험이 그 결함을 보는가).
printf 'BROKEN\n' > "$_DM_REPO/CHANGELOG.md"
_dm_rc=0; ( cd "$_DM_REPO" && sh -c 'git checkout -- CHANGELOG.md changelog.d/' ) >/dev/null 2>&1 || _dm_rc=$?
assert_eq "yes" "$([ "$_dm_rc" -ne 0 ] && echo yes || echo no)" "[음성대조] 옛 복구 명령이 추적 조각 0 에서 성공한다 — 픽스처가 결함을 재현하지 않는다"
assert_eq "BROKEN" "$(_dm_state)" "[음성대조] 옛 복구 명령이 실패하면서 CHANGELOG.md 를 건드렸다 — 픽스처가 결함을 재현하지 않는다"

# 픽스처 2 — 추적 조각 둘, 릴리스가 하나를 지우고 하나를 고친다. 루트도 깨진 상태.
_dm_repo some
mkdir -p "$_DM_REPO/changelog.d"
printf 'a\n' > "$_DM_REPO/changelog.d/a.txt"; printf 'b\n' > "$_DM_REPO/changelog.d/b.txt"
_dm_git add changelog.d; _dm_git commit -q -m base; _dm_orig="$(_dm_state)"
rm "$_DM_REPO/changelog.d/a.txt"; printf 'edited\n' > "$_DM_REPO/changelog.d/b.txt"; printf 'BROKEN\n' > "$_DM_REPO/CHANGELOG.md"
_dm_rc=0; ( cd "$_DM_REPO" && sh -c "$_dm_restore" ) >/dev/null 2>&1 || _dm_rc=$?
assert_eq "0" "$_dm_rc" "[배포 문서] 복구 명령이 추적 조각이 있는 저장소에서 실패했다(종료 $_dm_rc)"
assert_eq "$_dm_orig" "$(_dm_state)" "[배포 문서] 복구 명령이 CHANGELOG.md 를 되살리지 못했다(추적 조각 있음)"
assert_eq "a b" "$(cd "$_DM_REPO/changelog.d" && echo *.txt | sed 's/\.txt//g')" "[배포 문서] 복구 명령이 지워진 조각을 되살리지 못했다"
assert_eq "b" "$(cat "$_DM_REPO/changelog.d/b.txt")" "[배포 문서] 복구 명령이 고쳐진 조각을 되돌리지 못했다"
assert_eq "" "$(_dm_git status --porcelain)" "[배포 문서] 복구 뒤 작업 트리가 깨끗해야 한다(추적 조각 있음)"

assert_report
