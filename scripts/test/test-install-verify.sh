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
# 언어 루프는 매 반복에서 `PKG_VER="$(_vfl "$L")"`로 전역을 덮어쓴다. 폴백이 그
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
# 3) 의 dotnet 단언이 공허하다(실측: 0.1.0 이던 때 main 의 verify-lib 이 그 단언을 통과했다).
# ⚠️ `ver_for_lang` 은 모르는 언어에 2 를 돌려준다 — `set -e` 아래 `X="$(ver_for_lang …)"` 대입이 그대로 실패하면
# 스크립트가 FAIL 한 줄 없이 rc 2 로 끝난다(실측: 사본에서 kotlin 을 빼면 그랬다). 실패를 값으로 바꿔 단언이 보고하게 한다.
_vfl() { ver_for_lang "$1" 2>/dev/null || echo "<ver_for_lang $1 실패>"; }

iv_seq=""
for L in java kotlin ruby php go; do
  PKG_VER="$(_vfl "$L")"    # 실제 루프와 **같은 전역 덮어쓰기**를 재현한다
  iv_seq="$iv_seq $L=$PKG_VER"
done
assert_eq " java=0.1.0 kotlin=0.1.0-RC1 ruby=0.1.0.rc1 php=0.1.0 go=0.1.0" "$iv_seq" \
  "부분집합 순서(java kotlin ruby php go)에서 직전 언어의 버전이 다음 언어로 샌다 — 폴백이 \$PKG_VER_DEFAULT가 아니라 \$PKG_VER를 읽나?"

# 대조군 — 기본 순서(go가 첫 번째)에서는 이 버그가 **안 보인다**. 그래서 야간이 초록이었다.
# 이 행이 없으면 위 어서션이 "원래 순서 무관하게 통과하는 것"과 구분되지 않는다.
PKG_VER="$PKG_VER_DEFAULT"
iv_seq2=""
for L in go php java; do
  PKG_VER="$(_vfl "$L")"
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
  assert_eq "9.9.9" "$(_vfl "$L")" "--version 명시 시 $L 이 매니페스트 값을 쓴다"
  _iv_n=$((_iv_n + 1))
done
assert_ok test "$_iv_n" -gt 0
PKG_VER_EXPLICIT=0
PKG_VER="$PKG_VER_DEFAULT"

# ---------------------------------------------------------------------------
# 3) 매니페스트 값을 쓰는 것은 `df_bump_mode` 가 manual 인 언어뿐이다
# ---------------------------------------------------------------------------
#
# ⚠️ 이 구분이 곧 "publish가 무엇을 만드는가"다. manual 은 매니페스트가 산출물 이름을 정하므로 다른
# 버전을 기대하면 publish에서 반드시 죽는다. auto 는 publish 가 버전을 밖에서 넣어(go·php 태그 ·
# java versions:set · dotnet -p:Version) 자기완결이라 기본값으로 충분하다. 분류의 SSOT 는
# deploy-facts.sh 의 df_bump_mode 이고 verify-lib 의 case 는 그 사본이다(소싱하지 않는 이유는 그 주석) —
# 이 루프가 아홉 전부를 대조한다. 대조가 없던 때 사본은 dotnet 을 manual 에 두어 SSOT 와 정반대였다
# (등록부 H5-install-version-class-drift).
_iv_manifest=""; _iv_default=""
# ⚠️ 이 절은 **아홉 전부에** 기본값과 다른 매니페스트 값을 준다 — 값이 없는 언어(go·php·java)는 manual 갈래로
# 옮겨져도 폴백으로 기본값을 내 auto 단언이 공허했다(실측: java 를 manual 에 넣은 사본이 61/61 통과, Grok 레그).
_iv_saved="$(declare -p MANIFEST_VER)"
_iv_i=0
for L in $DEPLOY_LANGS; do _iv_i=$((_iv_i + 1)); MANIFEST_VER[$L]="9.0.$_iv_i"; done
for L in $DEPLOY_LANGS; do
  case "$(df_bump_mode "$L")" in
    manual) _iv_manifest="$_iv_manifest $L"
            assert_eq "${MANIFEST_VER[$L]}" "$(_vfl "$L")" "$L(manual) 은 매니페스트 파생 버전을 써야 한다" ;;
    auto)   _iv_default="$_iv_default $L"
            assert_eq "$PKG_VER_DEFAULT" "$(_vfl "$L")" "$L(auto) 은 기본값을 써야 한다(버전을 밖에서 넣는다)" ;;
    *)      assert_eq "manual|auto" "$(df_bump_mode "$L")" "$L 의 df_bump_mode 가 비었다" ;;
  esac
done
eval "$_iv_saved"
# 고정점 — 위 루프는 SSOT 를 따라가므로 SSOT 가 함께 틀리면 못 잡는다. 실물 하나씩 못박는다:
# dotnet 은 publish/dotnet.sh 가 `-p:Version="$PKG_VER"` 로 넣는다(auto) · python 은 pyproject 가 정한다(manual).
assert_eq "$PKG_VER_DEFAULT" "$(_vfl dotnet)" "dotnet 은 -p:Version 주입이라 기본값이어야 한다(매니페스트 쪽이면 H5 회귀)"
assert_eq "${MANIFEST_VER[python]}" "$(_vfl python)" "python 은 매니페스트 파생이어야 한다"
assert_ok grep -q -- '-p:Version="\$PKG_VER"' "$ROOT/harness/install/publish/dotnet.sh"
# 모르는 언어(분류 없음)는 조용히 기본값이 아니라 실패한다 — 호출자가 빈 PKG_VER 를 validate 에서 막는다.
assert_fails ver_for_lang zig
assert_eq "" "$(ver_for_lang zig 2>/dev/null || true)" "모르는 언어는 stdout 이 비어야 한다"
# README 의 두 목록(산문)도 같은 함수와 대조한다 — 셋째 소재지가 다시 갈리지 않게.
_iv_readme="$(tr '\n' ' ' < "$ROOT/harness/install/README.md")"
_iv_list() { printf '%s' "$_iv_readme" | sed -n "s/.*$1 *(\([a-z · ]*\)).*/\1/p" | tr -d '·'; }
_iv_sorted() { printf '%s\n' $1 | sed '/^$/d' | sort | tr '\n' ' '; }
assert_eq "$(_iv_sorted "$_iv_manifest")" "$(_iv_sorted "$(_iv_list 'build from their manifest')")" \
  "README 의 manual 목록이 df_bump_mode 와 다르다"
assert_eq "$(_iv_sorted "$_iv_default")" "$(_iv_sorted "$(_iv_list 'override it at build time')")" \
  "README 의 auto 목록이 df_bump_mode 와 다르다"
assert_ok test -n "$_iv_manifest"
assert_ok test -n "$_iv_default"

# ⚠️ 매니페스트 값이 **비어 있으면** 폴백으로 내려가야 한다(파생 실패를 조용히 빈 버전으로
# 넘기면 컨테이너가 `@` 뒤에 아무것도 없는 좌표를 받는다).
MANIFEST_VER[rust]=""
assert_eq "$PKG_VER_DEFAULT" "$(_vfl rust)" "매니페스트 값이 비면 기본값으로 폴백해야 한다"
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
