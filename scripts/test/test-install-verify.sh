#!/usr/bin/env bash
# `harness/install/lib/verify-lib.sh`의 자가테스트 — 계획서 Task B4.
#
# 왜 이 테스트가 필요한가: 이 로직은 1000줄짜리 Docker 오케스트레이터 안에 있어서, **레그를
# 통째로 돌리기 전에는 시험할 방법이 없었다**. 그런데 바로 여기서 사고가 났다 —
# `ver_for_lang`의 폴백이 루프가 덮어쓰는 전역을 읽어 **직전 언어의 버전이 다음 언어로 샜다**.
# 기본 순서에서는 go가 첫 번째라 안 물렸고, 그래서 **야간 실행은 초록이었다**. 언어를
# 부분집합으로 돌릴 때만 나타나는 순서 의존성이었다(2026-08-11 실측).
#
# ⚠️ **bash로 돌린다**(다른 셸 가드는 dash 호환이지만 이것은 예외). 대상이 bash 스크립트이고
# 연관배열 `MANIFEST_VER`를 읽기 때문이다 — dash로는 애초에 소싱되지 않는다.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$DIR/../.."
LIB="$ROOT/harness/install/lib/verify-lib.sh"

assert_ok test -f "$LIB"
# shellcheck source=/dev/null
. "$LIB"
# 언어 목록은 손으로 적지 않는다 — DEPLOY_LANGS(test-deploy-facts.sh 가 트리와 대조한다)를 돈다(등록부 symmetry-guards-cover-a-subset).
# shellcheck source=/dev/null
. "$ROOT/scripts/lib/deploy-facts.sh"

# ---------------------------------------------------------------------------
# 1) 순서 의존성 회귀 — 이 테스트가 존재하는 이유
# ---------------------------------------------------------------------------
#
# 실제 사고를 그대로 재현한다: `./install-verify.sh java kotlin ruby php go`.
# 언어 루프는 매 반복에서 `PKG_VER="$(ver_for_lang "$L")"`로 전역을 덮어쓴다. 폴백이 그
# `$PKG_VER`를 읽으면 ruby(0.1.0.rc1) 다음의 php가 0.1.0.rc1을 받고, go는 `go/v0.1.0.rc1`이
# 유효한 Go semver가 아니라 publish에서 죽는다. 폴백이 `$PKG_VER_DEFAULT`를 읽어야 한다.
PKG_VER_EXPLICIT=0
PKG_VER_DEFAULT="0.1.0"
PKG_VER="$PKG_VER_DEFAULT"
declare -A MANIFEST_VER=(
  [python]="0.1.0rc1" [node]="0.1.0-rc.2" [rust]="0.1.0-rc.1"
  [ruby]="0.1.0.rc1"  [kotlin]="0.1.0-RC1" [dotnet]="1.1.0"
)
# ⚠️ dotnet 값은 기본값(0.1.0)과 **달라야** 한다 — 같으면 dotnet 이 어느 분류로 가든 같은 답이 나와
# 이 픽스처를 쓰는 단언이 공허하다.

iv_seq=""
for L in java kotlin ruby php go; do
  PKG_VER="$(ver_for_lang "$L")"    # 실제 루프와 **같은 전역 덮어쓰기**를 재현한다
  iv_seq="$iv_seq $L=$PKG_VER"
done
assert_eq " java=0.1.0 kotlin=0.1.0-RC1 ruby=0.1.0.rc1 php=0.1.0 go=0.1.0" "$iv_seq" \
  "부분집합 순서(java kotlin ruby php go)에서 직전 언어의 버전이 다음 언어로 샌다 — 폴백이 \$PKG_VER_DEFAULT가 아니라 \$PKG_VER를 읽나?"

# 대조군 — 기본 순서(go가 첫 번째)에서는 이 버그가 **안 보인다**. 그래서 야간이 초록이었다.
# 이 행이 없으면 위 어서션이 "원래 순서 무관하게 통과하는 것"과 구분되지 않는다.
PKG_VER="$PKG_VER_DEFAULT"
iv_seq2=""
for L in go php java; do
  PKG_VER="$(ver_for_lang "$L")"
  iv_seq2="$iv_seq2 $L=$PKG_VER"
done
assert_eq " go=0.1.0 php=0.1.0 java=0.1.0" "$iv_seq2" "기본 순서(대조군)에서도 폴백이 기본값이어야 한다"

# ---------------------------------------------------------------------------
# 2) `--version` 명시가 매니페스트보다 우선한다
# ---------------------------------------------------------------------------
#
# 사람이 손으로 버전을 지정하면 아홉 언어 **전부** 그 값으로 검증해야 한다 — 매니페스트 파생이
# 끼어들면 "내가 지정한 것과 다른 것을 검증했다"가 된다.
PKG_VER_EXPLICIT=1
PKG_VER="9.9.9"
_iv_n=0
for L in $DEPLOY_LANGS; do
  assert_eq "9.9.9" "$(ver_for_lang "$L")" "--version 명시 시 $L 이 매니페스트 값을 쓴다"
  _iv_n=$((_iv_n + 1))
done
assert_ok test "$_iv_n" -gt 0
PKG_VER_EXPLICIT=0
PKG_VER="$PKG_VER_DEFAULT"

# ---------------------------------------------------------------------------
# 3) 매니페스트가 산출물 버전을 정하는 여섯 언어는 그 값을 쓴다
# ---------------------------------------------------------------------------
#
# ⚠️ 이 절의 축은 「무명시 실행이 어느 판을 쓰는가」다. 다섯(python·node·rust·ruby·kotlin)은 매니페스트가
# 산출물 판을 정해 다른 판을 기대하면 죽는다. 셋(go·php는 태그 SSOT, java는 versions:set 주입)은
# publish→consume이 자기완결이라 기본값으로 충분하다. dotnet 은 java 처럼 덮어쓰지만(README 의 「불일치가
# 죽는가」 축에서는 덮어쓰는 넷) 기준판 아래로는 CP0003 으로 죽어 매니페스트 판을 쓴다 — 아래 고정점.
# 기본값으로 옮긴 사본이 install-all 에서 그렇게 죽었다(2026-12-16, 등록부 H5-install-version-class-drift).
_iv_manifest="python node rust ruby kotlin dotnet"
_iv_default="go php java"
# ⚠️ 이 절은 **아홉 전부에** 기본값과 다른 매니페스트 값을 준다 — 값이 없는 언어(go·php·java)는 매니페스트
# 갈래로 옮겨져도 폴백으로 기본값을 내 기본값 단언이 공허했다(실측: java 를 옮긴 사본이 통과, Grok 레그).
_iv_saved="$(declare -p MANIFEST_VER)"
_iv_i=0
for L in $DEPLOY_LANGS; do _iv_i=$((_iv_i + 1)); MANIFEST_VER[$L]="9.0.$_iv_i"; done
for L in $_iv_manifest; do
  assert_eq "${MANIFEST_VER[$L]}" "$(ver_for_lang "$L")" "$L 은 매니페스트 파생 버전을 써야 한다"
done
for L in $_iv_default; do
  assert_eq "$PKG_VER_DEFAULT" "$(ver_for_lang "$L")" "$L 은 기본값을 써야 한다(태그 SSOT·주입)"
done
eval "$_iv_saved"
# ⚠️ 두 목록은 DEPLOY_LANGS 를 **나눠야** 한다 — 열 번째 언어가 어느 쪽에도 없으면 그 언어의 판 파생을 아무도 안 본다.
_iv_sorted() { printf '%s\n' $1 | sed '/^$/d' | sort | tr '\n' ' '; }
assert_eq "$(_iv_sorted "$DEPLOY_LANGS")" "$(_iv_sorted "$_iv_manifest $_iv_default")" \
  "매니페스트 파생 · 기본값 두 목록이 DEPLOY_LANGS 를 나누지 않는다 — 언어가 들고 났는데 이 분류가 안 따라왔다(겹침도 여기서 운다)"
# 고정점 — dotnet 이 매니페스트 갈래인 근거를 실물에 못박는다. 무명시 실행은 csproj 의 첫 `<Version>`
# (check-versions --list 가 읽는 값)으로 팩하므로, 패키지 검증이 켜진 동안 그 값이 기준판 이상이어야 한다.
_iv_csproj="$ROOT/dotnet/src/Xzawed.Keycloak.Sdk/Xzawed.Keycloak.Sdk.csproj"
assert_ok grep -q '<EnablePackageValidation>true</EnablePackageValidation>' "$_iv_csproj"
_iv_dn_ver="$(sed -n 's:.*<Version>\([^<]*\)</Version>.*:\1:p' "$_iv_csproj" | head -1)"
_iv_dn_base="$(sed -n 's:.*<PackageValidationBaselineVersion>\([^<]*\)</PackageValidationBaselineVersion>.*:\1:p' "$_iv_csproj" | head -1)"
assert_ok test -n "$_iv_dn_ver"
assert_ok test -n "$_iv_dn_base"
assert_eq "$_iv_dn_base" "$(printf '%s\n%s\n' "$_iv_dn_ver" "$_iv_dn_base" | sort -V | head -1)" \
  "dotnet csproj <Version>($_iv_dn_ver) 이 기준판($_iv_dn_base) 아래다 — 무명시 install-all 이 CP0003 으로 죽는다"
assert_eq "$_iv_dn_base" "$(printf '%s\n%s\n' "$PKG_VER_DEFAULT" "$_iv_dn_base" | sort -V | tail -1)" \
  "기본값($PKG_VER_DEFAULT)이 dotnet 기준판 이상이 됐다 — dotnet 을 매니페스트 갈래에 둔 근거가 사라졌다(재판정)"
case " $_iv_manifest " in *" dotnet "*) _iv_dn=manifest ;; *) _iv_dn=default ;; esac
assert_eq "manifest" "$_iv_dn" "dotnet 은 기준판 때문에 매니페스트 갈래여야 한다(기본값이면 CP0003)"
# README 의 두 목록은 다른 축(「불일치가 죽는가」)이다 — dotnet 만 옮기면 이 절의 두 목록과 같아야 한다.
_iv_readme="$(tr '\n' ' ' < "$ROOT/harness/install/README.md")"
_iv_list() { printf '%s' "$_iv_readme" | sed -n "s/.*$1 *(\([a-z · ]*\)).*/\1/p" | tr -d '·'; }
_iv_r_fatal="$(_iv_list 'build from their manifest')"
_iv_r_over="$(_iv_list 'override the version at build time')"
assert_ok test -n "$_iv_r_fatal"
assert_ok test -n "$_iv_r_over"
assert_eq "$(_iv_sorted "${_iv_manifest/dotnet/}")" "$(_iv_sorted "$_iv_r_fatal")" \
  "README 의 매니페스트 목록이 ver_for_lang 의 매니페스트 갈래(dotnet 제외)와 다르다"
assert_eq "$(_iv_sorted "$_iv_default dotnet")" "$(_iv_sorted "$_iv_r_over")" \
  "README 의 덮어쓰기 목록이 ver_for_lang 의 기본값 갈래 + dotnet 과 다르다"

# ⚠️ 매니페스트 값이 **비어 있으면** 폴백으로 내려가야 한다(파생 실패를 조용히 빈 버전으로
# 넘기면 컨테이너가 `@` 뒤에 아무것도 없는 좌표를 받는다).
MANIFEST_VER[rust]=""
assert_eq "$PKG_VER_DEFAULT" "$(ver_for_lang rust)" "매니페스트 값이 비면 기본값으로 폴백해야 한다"
MANIFEST_VER[rust]="0.1.0-rc.1"

# ---------------------------------------------------------------------------
# 4) 버전 형식 검증 — 이 값은 sed 표현식과 컨테이너 명령에 삽입된다
# ---------------------------------------------------------------------------
#
# ⚠️ **아홉 레지스트리의 표기를 전부 받아야 한다.** 하나라도 거부하면 그 언어를 검증할 수 없다.
for v in 0.1.0 0.1.0rc1 0.1.0-rc.1 0.1.0.rc1 0.1.0-RC1 0.1.0-SNAPSHOT 1.2.3+build; do
  assert_ok validate_pkg_ver "$v" "허용표기"
done
# ⚠️ 거부해야 하는 것 — 셸 메타문자·경로탈출·옵션처럼 보이는 값·X.Y.Z가 아닌 값.
for v in '0.1.0; rm -rf /' '0.1.0$(id)' '0.1.0`id`' '../../etc' '-rf' '0.1.0/../x' 'latest' '1.2' '' ; do
  assert_fails validate_pkg_ver "$v" "거부표기"
done

# ---------------------------------------------------------------------------
# pick_host_port — 호스트 포트는 Docker 가 고르고(`127.0.0.1::<cport>`) 이 함수가 읽는다.
# ---------------------------------------------------------------------------
assert_eq "49153" "$(printf '127.0.0.1:49153\n' | pick_host_port)" "[호스트 포트] IPv4 한 줄"
assert_eq "49153" "$(printf '127.0.0.1:49153\r\n' | pick_host_port)" "[호스트 포트] CR 꼬리(Git Bash 의 docker.exe)"
assert_eq "49153" "$(printf '0.0.0.0:49153\n[::]:49153\n' | pick_host_port)" "[호스트 포트] IPv4+IPv6 같은 포트"
assert_eq "49153" "$(printf '127.0.0.1:49153' | pick_host_port)" "[호스트 포트] 끝 개행 없음"
for _hp_bad in '' '\n' '0.0.0.0:49153\n[::]:49154\n' '127.0.0.1:0\n' '127.0.0.1:65536\n' '127.0.0.1:\n' '127.0.0.1:4x\n' '49153\n' '127.0.0.1:049153\n'; do
  # shellcheck disable=SC2059
  assert_fails bash -c "printf '$_hp_bad' | { . '$LIB'; pick_host_port; }" "[호스트 포트] 거부: $_hp_bad"
done

assert_report
