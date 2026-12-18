#!/usr/bin/env sh
# 각 `<lang>/README.md`의 프리릴리스 배너가 실제 게시 현황(DF_PUBLISHED)과 맞는가.
#
# 왜 이 가드가 필요한가: 이 README들은 **레지스트리 랜딩 페이지**가 된다. 패키지 안에 담겨
# 올라가고, 레지스트리는 README를 **버전마다 고정**한다 — 게시 후에 고치려면 새 버전을 태워야
# 한다(DEPLOY.md §4 step 1의 경고). 그래서 "게시했는데 배너가 아직 미게시라고 말하는" 실수는
# 되돌리는 데 좌표 하나가 든다. 아홉이 전부 게시된 지금, 틀릴 기회는 「게시 전환」이 아니라
# **릴리스마다** 온다 — 배너가 말하는 것은 게시 여부가 아니라 **버전**이기 때문이다(#343).
#
# ⚠️ 이 어서션은 **양방향이라야 의미가 있다**. "미게시면 '아직'이라고 적혀 있어야 한다"만
# 검사하면 게시 후 배너를 안 고쳐도 통과하고, 그 반대만 검사하면 새 언어가 추가될 때 빈
# 배너를 통과시킨다. `DF_PUBLISHED` 한 줄을 옮기는 순간 **양쪽이 동시에** 요구된다.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
. "$DIR/../lib/deploy-facts.sh"
ROOT="$DIR/../.."

# ⚠️ **여기 있던 `UNPUBLISHED_INSTALL_VER="0.1.0-rc.1"`은 2026-08-17 go 게시로 제거했다.**
# 그 상수는 "미게시 언어의 설치 스니펫이 첫 태그에 무엇을 적어야 하는가"에 대한 **예측**이었고,
# 예측 대상은 go 하나였다(`go/v0.1.0`은 존재한 적이 없다). 이제 그 예측은 사실이 되어
# `df_published_version go`가 들고 있으므로, 상수는 (a) 아홉 전부 게시된 지금 도달 불가이고
# (b) 열 번째 언어가 생겨 다시 도달 가능해지는 순간에는 **그 언어의 첫 태그 버전을 알 수 없어
# 틀린 값을 단언**하게 된다. 그래서 조용한 폴백 대신 아래 `-n` 어서션으로 바꿨다 — 미게시
# 언어가 다시 생기면 "기대값을 모른다"고 시끄럽게 실패하고, 사람이 그때 값을 정한다.
# (같은 이유로 호환성 표 루프의 `0.1.0` 폴백도 함께 제거했다.)

# ---- 코드펜스에서 버전을 뽑는 정규식 — SSOT 파생 ----
#
# 아래 두 자리(패키지 README 펜스 · getting-started 설치 절)가 같은 패턴으로 버전을 뽑는다.
# ⚠️ 그 패턴은 **리터럴로 두 번 넓혀졌다**: `0\.` → 1.0 게시에서 공허해져 `[01]\.` 로.
# 같은 실수의 세 번째 판은 **2.x** 다 — 그때 `[01]\.` 은 추출 0건이 되고 `_bad` 가 늘 빈
# 문자열이라 **어서션이 통째로 조용해진다**(값이 틀려도 통과한다). 손으로 넓히는 대신 게시
# SSOT 의 최대 major 에서 클래스를 만든다 — 기대값이 뽑히지 않는 상태가 구조적으로 불가능해진다.
PIN_MAXMAJ=0
for L in $DEPLOY_LANGS; do
  _v="$(df_published_version "$L" 2>/dev/null || true)"
  [ -n "$_v" ] || continue
  _mj="${_v%%.*}"
  case "$_mj" in ''|*[!0-9]*) continue ;; esac
  [ "$_mj" -gt "$PIN_MAXMAJ" ] && PIN_MAXMAJ="$_mj"
done
# ⚠️ major 가 두 자리가 되면 이 구성 자체가 성립하지 않는다 — 문자클래스로 못 만들고,
# `[0-9][0-9]?` 로 넓히면 Keycloak 26.x 를 삼킨다. 조용히 넘어가지 말고 여기서 운다.
assert_ok test "$PIN_MAXMAJ" -ge 1
assert_ok test "$PIN_MAXMAJ" -le 9
PIN_RE="[0-$PIN_MAXMAJ]\.[0-9]+\.[0-9]+[A-Za-z0-9.-]*"

# ⚠️ 대조군 — 펜스에서 실제로 버전을 뽑은 언어 수. 아래 루프의 `_bad` 는 **추출이 0건이어도**
# 빈 문자열이라 통과한다. 추출 자체가 죽으면(펜스 마커·경로 규칙·정규식) 이 수가 먼저 떨어진다.
# ⚠️ **추출을 함수로 둔다 — 최상위 인라인이면 대조군이 자기 자신을 태울 수 없다.**
# 실측(2026-09-15, `scripts/probe.sh --site`): 아래 둘을 각각 `_bad=""`·`_flag=""` 로 죽이면
# **둘 다 SILENT** 다. 기존 대조군 `FENCE_SEEN >= 4` 는 **추출 건수**만 세고 값 일치는 안 본다.
# ⚠️ **다만 「가드가 실물을 못 잡는다」는 아니다** — 같은 러너로 잰 실측: 펜스 핀을
# `1.0.0 → 1.0.1` 로 바꾸면 **CAUGHT**, 정식 게시 뒤 `--prerelease` 를 넣어도 **CAUGHT**.
# 공허는 **가드 자신을 고칠 때만** 열린다. 그래서 대조군은 이 함수들을 결함 사본에 태운다.
pc_fence_versions() { # $1=파일 → 펜스 안에서 뽑은 버전들
  awk '/^```/ { f = !f; next } f' "$1" | grep -oE "$PIN_RE" | sort -u || true
}
pc_fence_flags() {    # $1=파일 → 펜스 안 프리릴리스 옵트인 플래그들
  awk '/^```/ { f = !f; next } f' "$1" \
    | grep -oE -- '--prerelease|--pre|@rc|minimum-stability' | sort -u | tr '\n' ' '
}

# ⚠️ **비교까지 함수에 둔다 — 추출만 빼면 대조군이 비교를 못 태운다.** 실측(2026-09-15):
# 추출만 함수화하고 대조군을 붙였더니 **추출 고정 변이는 CAUGHT** 인데 **비교 무력화 둘은
# 그대로 SILENT** 였다. 대조군은 **자기가 겨눈 단언 자체**를 태워야 한다(#495 와 같은 부류).
pc_fence_axis() { # $1=이름표 $2=파일 $3=기대 버전
  _pfa_v="$(pc_fence_versions "$2")"
  _pfa_bad="$(printf '%s\n' "$_pfa_v" | grep -v '^$' | grep -Fxv "$3" || true)"
  assert_eq "" "$_pfa_bad" \
    "$1 코드펜스에 핀된 버전이 기대값($3)과 다르다 — 소비자에게 없는 좌표를 권하게 된다"
  # ⚠️ 위 검사는 **버전 문자열만** 뽑으므로 플래그를 못 본다. `dotnet add package … --prerelease`
  # 에는 버전이 없어서, 정식 게시 뒤에도 그 줄이 남으면 가드가 초록인 채로 소비자가 RC를 설치한다.
  # 실제로 그 상태였다 — `dotnet/README.md`가 배너에서는 "resolves it without --prerelease"라고
  # 하면서 바로 아래 펜스는 `--prerelease`를 시키고 있었다(같은 파일 안의 자기모순).
  # 판정은 SSOT 파생이다: 게시본이 프리릴리스면 옵트인이 **옳고**, 정식이면 **틀리다**.
  _pfa_flag="$(pc_fence_flags "$2")"
  if df_is_prerelease "$3"; then
    _pfa_ok=1; [ -n "$_pfa_flag" ] && _pfa_ok=0
    assert_eq "ok" "$(ok_if "$_pfa_ok" MISSING)" \
      "$1 은 프리릴리스가 게시본인데 펜스에 옵트인 플래그가 없다 — 소비자가 아무것도 못 받는다"
  else
    assert_eq "" "$_pfa_flag" \
      "$1 펜스가 정식($3) 게시 뒤에도 프리릴리스 옵트인을 시킨다 — 소비자가 RC를 설치한다"
  fi
}

# 배너 — 첫머리(1–12행)의 첫 굵은 인용줄과 그 판정. 함수로 두는 이유는 아래 대조군이 고정 사본으로 둘을 태우기 때문이다 —
# 라이브 아홉이 전부 게시라 `not yet` 갈래는 한 번도 돌지 않았고, 추출을 상수로 바꿔도 초록이었다(실측 2026-11-14 SILENT).
pc_banner() { sed -n '1,12p' "$1" | grep -m1 '^> \*\*' || true; }
pc_banner_axis() { # $1=언어 $2=배너 $3=published|unpublished
  if [ "$3" = published ]; then
    # 게시됨: "아직"이라고 말하면 안 되고, **어디에 있는지**를 말해야 한다. 부정형만 지우고
    # 아무것도 안 적는 절반짜리 수정을 막으려고 긍정 어서션을 함께 둔다.
    assert_not_contains "$2" "not yet" \
      "$1 은 게시됐는데 README 배너가 아직 미게시라고 말한다 — 이 README는 레지스트리 랜딩 페이지다"
    assert_contains "$2" "is on " \
      "$1 배너가 어느 레지스트리에 올라가 있는지 말하지 않는다"
  else
    assert_contains "$2" "not yet" \
      "$1 은 미게시인데 README 배너가 그렇게 말하지 않는다"
    assert_not_contains "$2" "is on " \
      "$1 은 미게시인데 배너가 레지스트리에 올라가 있다고 말한다"
  fi
}

FENCE_SEEN=0

for L in $DEPLOY_LANGS; do
  f="$ROOT/$L/README.md"
  assert_ok test -f "$f"

  # 배너는 첫머리에 있어야 한다 — 소비자가 레지스트리 페이지에서 처음 보는 줄이다.
  #
  # ⚠️ **마커는 라벨을 보지 않는다.** 예전에는 `^> \*\*Pre-release\*\*`로 찾았는데, 아홉이
  # 전부 정식 게시되면서 그 라벨 자체가 틀린 값이 됐고 배너를 고치면 가드가 배너를 **못 찾아**
  # 실패했다(추출 실패는 "낡았다"와 구분되지 않는다). 지금은 첫머리의 **굵은 인용줄**을
  # 배너로 본다 — 아홉 전부 7행에 정확히 하나이고(실측), 게시/미게시 판정은 아래 내용
  # 어서션이 한다. 라벨을 다시 하드코딩하지 말 것.
  banner="$(pc_banner "$f")"
  assert_ok test -n "$banner"
  [ -n "$banner" ] || continue

  if df_is_published "$L"; then
    pc_banner_axis "$L" "$banner" published
  else
    pc_banner_axis "$L" "$banner" unpublished
  fi

  # ---- 설치 스니펫에 **핀된 버전** ----
  #
  # ⚠️ 배너만 검사하면 **설치 스니펫이 낡은 채로 통과한다.** `java/README.md`가 실제로 그랬다 —
  # 배너는 게시형으로 고쳐졌는데 설치 예제 두 곳은 `0.1.0`이었고, 게시된 것은 `0.1.0-RC1`뿐이라
  # 소비자에게 **존재하지 않는 좌표**를 권하고 있었다(가드는 초록, 사람이 손으로 발견).
  # 레지스트리는 README를 버전마다 고정하므로 이 실수를 고치려면 좌표 하나를 더 태워야 한다.
  #
  # ⚠️ **파일 전체 containment로는 못 잡는다 — 실제로 시도했다가 변이가 통과했다.** 배너 산문에
  # 게시 버전이 들어 있으면(`the first release candidate (\`0.1.0-RC1\`) is on …`) 스니펫이 옛 값
  # 이어도 "파일 어딘가에 있다"가 성립한다. 그래서 **코드펜스 안**만 본다.
  #
  # ⚠️ "펜스 안에 게시 버전이 있어야 한다"도 틀렸다 — python·rust·dotnet·php는 설치 명령에 버전을
  # 쓰지 않는 것이 **옳다**(`pip install keycloak-sdk`처럼 리졸버가 고르게 둔다). 그래서 규칙은
  # "있어야 한다"가 아니라 **"핀했다면 그 값이어야 한다"** 이다. 기대값은 `df_published_version`
  # 하나뿐이라, 게시로 그 값이 바뀌면 스니펫을 안 고친 언어에서 시끄럽게 깨진다.
  _want="$(df_published_version "$L")"
  if [ -z "$_want" ]; then
    assert_ok false "$L 의 df_published_version 이 비어 있다 — 미게시 언어의 설치 스니펫 기대 버전은 사람이 정해야 한다"
    continue
  fi
  # ⚠️ 패턴은 `0.1.0` 리터럴이었다 — 함대가 0.2.0 으로 갈리자 **0.2.x 오타를 못 보게** 됐다
  # (기대값이 0.2.0 인데 펜스가 0.2.1 이어도 추출조차 안 된다). 라인 전체를 뽑도록 넓혔다.
  # 실측으로 오탐이 없음을 확인하고 넓혔다: 아홉 README 의 펜스에서 `0.x.y` 로 잡히는 문자열은
  # 전부 SDK 버전 핀이고, 다른 버전(Keycloak 26.6 · PHP 8.3 · Node 22 · fschmtt 0.42.0)은
  # 펜스 안에 등장하지 않는다.
  # ⚠️ **`0\.` 만 뽑으면 1.0 에서 이 검사가 통째로 공허해진다** — 펜스가 `1.0.0` 을 핀해도 추출이
  # 0건이라 `_bad` 가 항상 빈 문자열이다. 그래서 패턴은 리터럴이 아니라 **SSOT 파생 `$PIN_RE`** 다
  # (위 블록). 26.6(Keycloak)·8.3(PHP)·2.2(Kotlin) 류는 첫 자리가 클래스 밖이라 안 걸린다 —
  # ⚠️ 함대가 2.x 로 가면 kotlin 툴체인 `2.4.10` 류가 클래스 안으로 들어온다. 오탐은 시끄럽고
  #    공허는 조용하니 그 교환은 의도한 것이다(실측 2026-09-02: 아홉 펜스에 major≥2 삼중항 0건).
  _fence="$(pc_fence_versions "$f")"
  [ -n "$_fence" ] && FENCE_SEEN=$((FENCE_SEEN + 1))
  pc_fence_axis "$L/README.md" "$f" "$_want"
done

# ⚠️ 대조군 — 위 루프가 실제로 언어를 돌았는지 확인한다. `DEPLOY_LANGS`가 비거나 파일 경로
# 규칙이 바뀌면 어서션이 0건 실행되고 이 테스트는 조용히 통과한다(그게 이 저장소가 반복해서
# 겪은 실패다). 개수를 SSOT에서 파생해 맞춘다.
n=0
for L in $DEPLOY_LANGS; do n=$((n + 1)); done

# ⚠️ 두 번째 대조군 — 「루프가 돌았다」와 「펜스에서 버전이 뽑혔다」는 다르다. 하한은 실측치다
# (2026-09-02: java·node·go·kotlin 넷이 펜스에 버전을 핀한다. 나머지 다섯은 리졸버가 고르게
# 두는 것이 옳아 0건이다). 핀하던 언어가 조용히 핀을 잃으면 여기서 먼저 떨어진다.
assert_ok test "$FENCE_SEEN" -ge 4
assert_ok test "$n" -ge 9

# ⚠️ **음성 대조군 — 두 추출이 실제로 파일을 읽는가.** 기존 대조군(`FENCE_SEEN >= 4` · `n >= 9`)은
# **건수**만 세므로 비교가 no-op 이어도 통과한다(실측 SILENT 2건). 여기서는 **결함이 있는 사본**을
# 만들어 그 추출을 태우고, 결함이 **보이는지**를 본다. 대조군 안에 추출을 다시 구현하지 않는다 —
# 그렇게 하면 나란한 제3의 경로를 재게 되어 대조군이 통째로 공허해진다(#495 에서 실측했다).
pc_negative_controls() {
  _pnc_tmp="$(mktemp -d)"

  # (1) 값 비교 — 펜스 핀을 한 자리 올린 사본. 추출이 그 값을 봐야 한다.
  _pnc_v="$(df_published_version java 2>/dev/null || true)"
  if [ -n "$_pnc_v" ]; then
    awk -v old="$_pnc_v" -v new="${_pnc_v%.*}.$(( ${_pnc_v##*.} + 1 ))" '
      /^```/ { f = !f; print; next }
      f { gsub(old, new) } { print }
    ' "$ROOT/java/README.md" > "$_pnc_tmp/v.md"
    _pnc_got="$(pc_fence_versions "$_pnc_tmp/v.md")"
    _pnc_hit=1
    printf '%s\n' "$_pnc_got" | grep -qvFx "$_pnc_v" && _pnc_hit=0
    assert_eq "ok" "$(ok_if "$_pnc_hit" "NOT-SEEN")" \
      "[음성대조·펜스핀] 핀을 바꾼 사본에서도 추출이 기대값만 낸다 — 펜스 추출이 파일을 안 읽거나 PIN_RE 가 낡았다"
  fi

  # (2) 플래그 — 펜스에 옵트인을 넣은 사본. 추출이 그것을 봐야 한다.
  printf '%s\n' '```sh' 'dotnet add package X --prerelease' '```' > "$_pnc_tmp/f.md"
  _pnc_flag="$(pc_fence_flags "$_pnc_tmp/f.md")"
  _pnc_fhit=1; [ -n "$_pnc_flag" ] && _pnc_fhit=0
  assert_eq "ok" "$(ok_if "$_pnc_fhit" "NOT-SEEN")" \
    "[음성대조·옵트인플래그] 옵트인이 들어 있는 사본에서도 추출이 빈 값을 낸다 — 플래그 목록이 낡았다"

  # (3) ⚠️ **양성 대조** — 펜스가 **없는** 사본에서는 둘 다 빈 값이어야 한다(「늘 뭔가 낸다」와 구분).
  printf '%s\n' 'dotnet add package X --prerelease' '버전 1.0.1 은 펜스 밖이다' > "$_pnc_tmp/n.md"
  assert_eq "" "$(pc_fence_versions "$_pnc_tmp/n.md")" \
    "[양성대조·펜스핀] 펜스가 없는데 버전을 뽑았다 — 펜스 경계를 안 보고 파일 전체를 훑는다"
  assert_eq "" "$(pc_fence_flags "$_pnc_tmp/n.md" | tr -d ' ')" \
    "[양성대조·옵트인플래그] 펜스가 없는데 플래그를 뽑았다 — 펜스 경계를 안 보고 파일 전체를 훑는다"

  rm -rf "$_pnc_tmp"
}
pc_negative_controls

# ⚠️ **음성 대조군 — 축의 *비교*가 실제로 도는가.** 기존 대조군(`FENCE_SEEN >= 4` · `n >= 9`)은
# **건수**만 세므로 비교가 no-op 이어도 통과한다 — 실측(2026-09-15): `_bad=""`·`_flag=""` 둘 다
# **SILENT** 였다. ⚠️ **추출만 함수화하고 대조군을 붙인 첫 판은 이 둘을 못 잡았다**(추출 고정은
# 잡고 비교 무력화는 놓쳤다) — 대조군은 **자기가 겨눈 단언 자체**를 태워야 한다.
# ⚠️ **다만 「가드가 실물을 못 잡는다」는 아니다** — 실측: 펜스 핀 `1.0.0 → 1.0.1` **CAUGHT**,
# 정식 뒤 `--prerelease` **CAUGHT**. 공허는 **가드 자신을 고칠 때만** 열린다.
pc_axis_control() { # $1=라벨 $2=결함 사본 경로 $3=기대 버전
  _a_save
  pc_fence_axis "음성대조-내부" "$2" "$3" >/dev/null 2>&1 </dev/null || true
  _pac_grew=1; [ "$_A_FAIL" -gt "$_A_SAVE_F" ] && _pac_grew=0
  _a_restore
  assert_eq "ok" "$(ok_if "$_pac_grew" DID-NOT-FAIL)" \
    "[음성대조·펜스축] $1: 결함이 있는 사본에서도 축이 통과했다 — 비교가 no-op 이거나 추출이 낡았다"
}
pc_axis_positive() { # $1=라벨 $2=라이브 파일 $3=기대 버전
  _a_save
  pc_fence_axis "양성대조-내부" "$2" "$3" >/dev/null 2>&1 </dev/null || true
  _pap_quiet=1; [ "$_A_FAIL" -eq "$_A_SAVE_F" ] && _pap_quiet=0
  _a_restore
  assert_eq "ok" "$(ok_if "$_pap_quiet" CRIED)" \
    "[양성대조·펜스축] $1: 라이브 파일에서 축이 실패했다 — 추출이나 기대값이 낡았다"
}
pc_run_axis_controls() {
  _prc_tmp="$(mktemp -d)"
  _prc_v="$(df_published_version java 2>/dev/null || true)"
  if [ -n "$_prc_v" ]; then
    _prc_wrong="${_prc_v%.*}.$(( ${_prc_v##*.} + 1 ))"
    # (1) 펜스 안 핀만 한 자리 올린 사본 → **값 비교**가 울어야 한다.
    printf '%s\n' '```xml' "<version>$_prc_wrong</version>" '```' > "$_prc_tmp/v.md"
    pc_axis_control "펜스 핀" "$_prc_tmp/v.md" "$_prc_v"
    # (2) 정식인데 옵트인이 든 사본 → **플래그 단언**이 울어야 한다.
    printf '%s\n' '```sh' "install pkg@$_prc_v --prerelease" '```' > "$_prc_tmp/f.md"
    pc_axis_control "옵트인 플래그" "$_prc_tmp/f.md" "$_prc_v"
    # (3) 양성 — 올바른 사본에서는 조용해야 한다(「늘 운다」와 구분).
    printf '%s\n' '```xml' "<version>$_prc_v</version>" '```' > "$_prc_tmp/ok.md"
    pc_axis_positive "펜스 축" "$_prc_tmp/ok.md" "$_prc_v"
  fi
  rm -rf "$_prc_tmp"
}
pc_run_axis_controls

# 배너 대조군 — pc_banner · pc_banner_axis **자신**을 고정 사본에 태운다. 사본은 7행에 미게시 배너, 12행 밖에 게시형 굵은
# 인용줄을 둔다 — 추출은 첫머리의 미게시 배너를 내야 하고(파일을 읽는다 · 12행 밖은 안 본다), 판정은 상태와 어긋난 배너에서
# 두 갈래 다 울어야 한다(오늘 라이브로는 못 깨우는 `not yet` 갈래 포함). 양성 하나로 「늘 운다」와 가른다.
pc_banner_probe() { # $1=배너 $2=published|unpublished → PC_BP: GREW | QUIET
  _a_save
  pc_banner_axis 대조 "$1" "$2" >/dev/null 2>&1 || true
  PC_BP='QUIET'; [ "$_A_FAIL" -gt "$_A_SAVE_F" ] && PC_BP='GREW'
  _a_restore
}
_bp_tmp="$(mktemp -d)"
printf '%s\n' '# x' '' 'a' '' 'b' '' '> **Pre-release** — not yet on a registry.' '' 'c' '' 'd' '' 'e' '' \
  '> **`9.9.9` is on npm** — 12행 밖' > "$_bp_tmp/README.md"
_bp_got="$(pc_banner "$_bp_tmp/README.md")"
rm -rf "$_bp_tmp"
assert_eq '> **Pre-release** — not yet on a registry.' "$_bp_got" \
  "[대조군·배너] 추출이 사본 첫머리의 배너를 내지 않는다 — 파일을 안 읽거나(상수) 12행 밖을 본다"
pc_banner_probe "$_bp_got" unpublished
assert_eq "QUIET" "$PC_BP" "[양성대조·배너] 미게시 갈래가 미게시 배너를 거부했다 — 「늘 운다」와 구분되지 않는다"
pc_banner_probe "$_bp_got" published
assert_eq "GREW" "$PC_BP" "[음성대조·배너] 게시 갈래가 「not yet」 배너를 받았다"
pc_banner_probe '> **`9.9.9` is on npm**' unpublished
assert_eq "GREW" "$PC_BP" "[음성대조·배너] 미게시 갈래가 게시형 배너(「is on」)를 받았다"

# ---- 루트 문서의 게시 현황 주장 ----
#
# `deploy-facts.sh`의 주석이 스스로 열거하듯 rust RC 한 번이 최소 6곳을 동시에 낡게 만들었다.
# 그중 기계 대조가 붙은 것은 DEPLOY.md(test-deploy-md.sh)와 위의 패키지 README뿐이었고,
# **랜딩 문서 셋(README·README.ko·SECURITY)과 getting-started는 손으로만 맞춰져 있었다.**
pub_n=0;  for L in $DF_PUBLISHED; do pub_n=$((pub_n + 1)); done
unpub_n=$((n - pub_n))
en() { case "$1" in
  1) echo one ;; 2) echo two ;; 3) echo three ;; 4) echo four ;; 5) echo five ;;
  6) echo six ;; 7) echo seven ;; 8) echo eight ;; 9) echo nine ;; *) echo "" ;; esac; }
ko() { case "$1" in
  1) echo 하나 ;; 2) echo 둘 ;; 3) echo 셋 ;; 4) echo 넷 ;; 5) echo 다섯 ;;
  6) echo 여섯 ;; 7) echo 일곱 ;; 8) echo 여덟 ;; 9) echo 아홉 ;; *) echo "" ;; esac; }
pub_en="$(en "$pub_n")"; unpub_en="$(en "$unpub_n")"
pub_ko="$(ko "$pub_n")"; unpub_ko="$(ko "$unpub_n")"

# ⚠️ **음성 대조 — 수사 변환기 자신이 무보호였다.** 아래 축은 「랜딩 문서가 `pub_en`/`pub_ko`
# 라는 낱말을 담는가」를 본다. `en()`/`ko()` 가 상수를 돌려주면 그 낱말이 실제 게시 수와
# 무관해지고 축은 **자기충족**이 된다 — 수가 아홉에서 여덟로 떨어져도 문서의 「nine/아홉」을
# 승인한다. 실측(2026-09-23, `scripts/probe.sh` — 지원되는 유일한 변이 경로):
#     en() { echo nine; … }  → SILENT   (234 단언 전부 통과)
#     ko() { echo 아홉; … }  → SILENT
# 즉 이 축의 검출력은 **변환기가 옳다는 무보증 전제** 위에 서 있었다.
#
# ⚠️ 점 고정만으로는 부족하다 — `case` 를 지우고 `echo nine` 으로 바꿔도 「en(9)=nine」 하나는
# 맞는다. **서로 다른 입력이 서로 다른 낱말을 내는지**까지 봐야 상수 변환기가 걸린다.
assert_eq 'eight' "$(en 8)" '[수사] en(8) 이 eight 가 아니다 — 게시 수 축이 자기충족이 된다'
assert_eq 'nine' "$(en 9)" '[수사] en(9) 이 nine 이 아니다'
assert_eq '여덟' "$(ko 8)" '[수사] ko(8) 이 여덟 이 아니다'
assert_eq '아홉' "$(ko 9)" '[수사] ko(9) 이 아홉 이 아니다'
assert_eq 'ok' "$(ok_if "$([ "$(en 8)" != "$(en 9)" ] && echo 0 || echo 1)" SAME)" \
  '[수사] en 이 서로 다른 수에 같은 낱말을 낸다 — 상수 변환기다(축이 수를 못 센다)'
assert_eq 'ok' "$(ok_if "$([ "$(ko 8)" != "$(ko 9)" ] && echo 0 || echo 1)" SAME)" \
  '[수사] ko 가 서로 다른 수에 같은 낱말을 낸다 — 상수 변환기다(축이 수를 못 센다)'
# ⚠️ `en 0`/`ko 0`은 의도적으로 빈 문자열이다 — "0개가 미게시"를 수사로 쓰는 문장은 없어야 하고,
# 있다면 그건 "전부 게시됐다"로 다시 쓰여야 한다. 그래서 미게시 수사는 미게시가 실제로 있을
# 때만 요구한다(예전엔 무조건 요구해 9/9 전환에서 이 어서션이 먼저 터졌다).
# ⚠️ `assert_ok` 는 실패해도 **이유를 안 찍는다** — 수사가 빈 문자열이 되는 것은 게시 수가
# 범위를 벗어났다는 뜻이라 진단이 필요하다. 메시지를 남기는 형태로 쓴다.
assert_eq 'ok' "$(ok_if "$([ -n "$pub_en" ] && [ -n "$pub_ko" ] && echo 0 || echo 1)" EMPTY)" \
  "[수사] 게시 수 $pub_n 의 영/한 수사가 비었다 — en()/ko() 의 범위를 벗어났다(0 또는 10 이상)"
if [ "$unpub_n" -ge 1 ]; then
  assert_ok test -n "$unpub_en" -a -n "$unpub_ko"
fi

# 영문 랜딩 문서 — 대소문자 두 형태를 모두 허용한다(문장 첫머리면 "Four", 아니면 "four").
#
# ⚠️ **`getting-started.md`가 여기 들어 있는 이유.** 이 파일은 아래에서 설치 절 **개수**로도
# 대조되지만, 그것만으로는 상단의 산문 배너("Five of the nine are on a public registry …")를
# 보지 못한다. 실제로 Ruby를 게시하는 PR에서 설치 절은 뒤집혔는데 그 배너만 "Four … The other
# five (…, Ruby, …)"로 남았고, 구조 검사가 초록이라 아무도 몰랐다 — 이 저장소에서 가장 많이
# 읽히는 문서에 거짓이 남은 것이다. 구조와 산문은 서로를 대신하지 못하므로 둘 다 본다.
#
# ⚠️ **파일 전체가 아니라 그 주장을 담은 줄만 본다.** 처음에는 `case "$(cat "$f")" in *five*`
# 처럼 파일 전체를 뒤졌는데, `getting-started.md`는 700줄이라 "five"가 어디선가 우연히 등장해
# **배너를 낡은 값으로 되돌려도 통과했다**(실측). 세 문서 모두 이 주장을 한 문장에만 쓰므로
# 그 문장을 앵커로 뽑는다 — 앵커를 못 찾으면 그것도 실패다(문구를 바꾸면 조용히 넘어가는 대신
# 시끄럽게 실패해야 한다).
for f in README.md SECURITY.md docs/guides/getting-started.md; do
  # 앵커 줄 + 뒤 2줄. SECURITY.md는 그 문장이 하드랩돼 있어 한 줄로는 수사를 놓친다.
  # ⚠️ 앵커 정규식에 **정식 수사도** 넣는다 — RC 문구만 겨누면 정식 전환 때 앵커를 못 찾아
  # "낡았다"가 아니라 "추출 실패"로 떨어진다(배너 마커에서 겪은 것과 같은 부류).
  claim="$(grep -m1 -A2 -E 'on a public registry|shipped a first|shipped their first|shipped a stable' "$ROOT/$f" || true)"
  assert_ok test -n "$claim"
  [ -n "$claim" ] || continue
  up="$(printf '%s' "$pub_en" | sed 's/^./\U&/')"
  case "$claim" in
    *"$pub_en"*|*"$up"*) : ;;
    *) assert_ok false "$f 의 게시 현황 문장이 개수($pub_n=$pub_en)를 말하지 않는다" ;;
  esac
done

# 미게시 수사는 **자리를 명시해서** 대조한다. 산문을 일반 파싱하려던 두 시도가 모두 실패했다:
#   (1) 파일 전체에서 `other <수사>` 찾기 → 게시와 무관한 "the other eight languages"(보여준
#       언어 말고 나머지 여덟)까지 걸려 오탐.
#   (2) registry/published를 언급하는 **줄**로 좁히기 → `SECURITY.md`는 그 문장이 하드랩돼
#       "(`0.1.0.rc1`, RubyGems). The other four" 줄에 그 키워드가 없어 **0건**이 됐다.
# 그래서 어디에 무엇이 적혀 있어야 하는지를 그냥 적는다. 문구를 바꾸면 시끄럽게 실패하고,
# 그때 이 목록을 함께 고치는 것이 맞다 — DEPLOY.md 가드가 쓰는 것과 같은 관용이다.
#
# ⚠️ **주장의 경계에서 맞춘다**(`pc_claim_in` → `ok` · `EMPTY` · `MISSING` · `UNBOUNDED`). 파일 전체 포함 검사는 접두를
# 받았다 — 「a stable」 이 「a stable release candidate」 를, 「아홉」 이 「열아홉」 을(실측 2026-11-14 SILENT 둘 · 아래 대조군이
# 재현한다). 앞은 줄 머리 · 공백 · 문장부호 · 대시여야 하고, 뒤는 (공백을 건너) 줄 끝이거나 ASCII 낱말 글자(`[A-Za-z0-9_-]`)가
# 아니어야 한다. 한글 조사는 낱말에 붙으므로(「…언어는」) 뒤의 한글은 잇는 말로 보지 않는다. ASCII 집합만 써서 바이트로 보든
# (dash · C 로캘) 글자로 보든(bash UTF-8) 같은 판정이 난다. UNBOUNDED 면 기대 문자열을 주장의 끝(문장부호 · 강조 끝)까지 늘린다.
PC_PUNCT='.,;:!?()[]{}*`"<>|/#'"'"
PC_WORD='ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-'
pc_left_bound() { # $1=그 줄에서 주장 앞의 글 — 비었거나 공백 · 문장부호 · 대시로 끝나는가
  case "$1" in ''|*' '|*'—'|*'–') return 0 ;; esac
  _plb="${1#"${1%?}"}"
  case "$PC_PUNCT" in *"$_plb"*) return 0 ;; esac
  return 1
}
pc_right_bound() { # $1=그 줄에서 주장 뒤의 글 — 공백을 건넌 첫 글자가 ASCII 낱말 글자가 아닌가
  _prb="$1"
  while :; do case "$_prb" in ' '*) _prb="${_prb# }" ;; *) break ;; esac; done
  _prb="${_prb%"${_prb#?}"}"
  [ -n "$_prb" ] || return 0
  case "$PC_WORD" in *"$_prb"*) return 1 ;; esac
  return 0
}
pc_claim_in() { # $1=본문 $2=기대 문자열
  [ -n "$2" ] || { printf 'EMPTY'; return 0; }
  case "$1" in *"$2"*) ;; *) printf 'MISSING'; return 0 ;; esac
  while IFS= read -r _pci_l; do
    _pci_pre=''
    while :; do
      case "$_pci_l" in *"$2"*) ;; *) break ;; esac
      _pci_pre="$_pci_pre${_pci_l%%"$2"*}"
      _pci_l="${_pci_l#*"$2"}"
      if pc_left_bound "$_pci_pre" && pc_right_bound "$_pci_l"; then printf 'ok'; return 0; fi
      _pci_pre="$_pci_pre$2"
    done
  done <<EOF
$(printf '%s\n' "$1" | grep -F -- "$2" || true)
EOF
  printf 'UNBOUNDED'
}
claim_at() { # $1=파일 $2=기대 문자열 $3=자리 이름
  assert_eq "ok" "$(pc_claim_in "$(cat "$ROOT/$1")" "$2")" \
    "$1 의 $3 가 DF_PUBLISHED 파생 게시/미게시 수($pub_n/$unpub_n)와 다르다 — 기대 [$2]"
}
# 대조군 — claim_at **자신**을 결함 사본 루트에 태운다(사본 금지). 「a stable」 접두가 「a stable release candidate」 를 받는
# 부류(아래 2026-08-18 판정이 DEPLOY.md 에서 기록한 것)다 — 실측 2026-11-14 SILENT: 기대 문자열을 빈 값으로 바꿔도 초록.
pc_claim_probe() { # $1=문서 본문 $2=기대 문자열 → PC_CP: GREW | QUIET
  _cp_tmp="$(mktemp -d)"
  printf '%s\n' "$1" > "$_cp_tmp/CLAIM.md"
  _a_save; _cp_root="$ROOT"; ROOT="$_cp_tmp"
  claim_at CLAIM.md "$2" "대조" >/dev/null 2>&1 || true
  ROOT="$_cp_root"
  PC_CP='QUIET'; [ "$_A_FAIL" -gt "$_A_SAVE_F" ] && PC_CP='GREW'
  _a_restore
  rm -rf "$_cp_tmp"
}
pc_claim_probe 'All nine SDKs have shipped a stable release candidate to a public registry — PHP' \
  'All nine SDKs have shipped a stable release'
assert_eq "GREW" "$PC_CP" \
  "[음성대조·게시 주장] 「…a stable release」 뒤가 「candidate」 로 이어지는 문서를 받았다 — 접두 일치다"
pc_claim_probe 'All nine SDKs have shipped a stable release — PHP' 'All nine SDKs have shipped a stable release'
assert_eq "QUIET" "$PC_CP" \
  "[양성대조·게시 주장] 문장부호에서 끝나는 주장을 거부했다 — 「늘 운다」와 구분되지 않는다"

# ---- 2026-08-18: DEPLOY.md 의 게시-수 앵커를 폐기했다 ----
#
# ⚠️ 이 앵커들은 **결함을 방어하면서 동시에 공허했다**. `"**all nine languages are published"` 는
# DEPLOY.md 의 "… all as prereleases" 문장의 **접두**라 채널이 썩는 동안 계속 초록이었다 —
# `0.1.0` ⊂ `0.1.0rc1` 로 이미 기각한 그 설계가 여기 남아 있었다(실측 확인). 동시에 이 앵커는
# 그 문장의 **존재를 요구**하므로, 런북에서 현재형 상태 스냅샷을 지우려면 먼저 이것을 지워야 했다.
#
# 판정: **런북은 fleet 상태를 말하지 않는다.** 개수·채널·버전 셋은 독립 축이고, 하나를 고정하면
# 나머지가 자유롭게 썩는다. 그 셋의 소유자는 `deploy-facts.sh` 이고 소비자 문서(언어별 README·
# getting-started)가 이미 추출+정확비교로 잠근다. 새 positive 앵커를 얹지 않는다 —
# 그것이 같은 부류의 4번째 재발이 되기 때문이다(기각 근거: SDD §6 WBS 1.1).

# ---- 게시 현황 수사를 자리마다 강제한다 ----
#
# 아래 자리 목록의 유래(왜 자리를 그냥 적는가, 왜 이만큼 많은가):
#   * 산문을 일반 파싱하려던 두 시도가 모두 실패했다 — (1) 파일 전체에서 `other <수사>` 찾기는
#     게시와 무관한 "the other eight languages"(보여준 언어 말고 나머지 여덟)까지 걸려 오탐,
#     (2) registry/published를 언급하는 **줄**로 좁히기는 `SECURITY.md`의 하드랩 때문에 0건.
#   * 2026-08-10: 랜딩 문서만 겨눈 탓에 CLAUDE.md·DEPLOY.md·CHANGELOG.md·roadmap 네 곳이
#     `4개 / 나머지 5개`에 멈춘 채 자가테스트 15종이 전부 초록이었다.
#   * 2026-08-12: **같은 문서가 같은 사실을 여러 자리에서 말한다** — DEPLOY.md 네 자리,
#     language-support 머리말+매트릭스. 82개 어서션이 초록인 채로 한 문서가 자기를 반박했다.
# ⚠️ README.md는 **두 곳**이다(상단 배너 + 하단 서술). 하나만 검사하면 다른 쪽이 낡어도 통과한다.
#
# ---- 2026-08-17: 이 블록의 **방향이 뒤집혔다** ----
#
# 예전 이 자리에는 `assert_ok test "$unpub_n" -ge 1`이 있었고, 바로 위 주석은 "미게시가 0이 되면
# 이 문장들은 존재해선 안 된다 — 수사 치환이 아니라 문장 교체라 자동으로 만들 수 없으므로 그
# 순간 시끄럽게 실패시켜 사람이 다시 쓰게 한다"였다. **go 첫 게시가 설계대로 그것을 터뜨렸다**
# (32건 실패: 이 파일 28 + test-deploy-md.sh 4).
#
# 그래서 가드를 **약화시키지 않고 방향만 바꾼다**: 미게시 수사를 강제하던 자리를 그대로 두되,
# 전부 게시된 동안에는 **"전부 게시" 수사**를 강제한다. 두 갈래를 **둘 다 남기는** 이유는 열
# 번째 언어가 미게시로 추가되는 순간 "전부 게시" 문장들이 다시 거짓이 되기 때문이다 — 그때는
# else 가지가 자동으로 재무장해 옛 수사를 요구한다. 어느 상태에서도 문서가 SSOT를 따라오지
# 않으면 시끄럽게 실패한다.
#
# ⚠️ **수·복수를 가려야 한다 — 안 그러면 가드가 비문을 강제한다.** 미게시가 1개면
# `the other one languages are …`를, 0개면 `나머지 0 언어`를 요구하게 되고, 문서를 옳은 말로
# 쓰면 CI가 빨개진다(가드가 문서를 틀리게 만드는 상태 — `test-deploy-md.sh` 상단이 기록한
# "zero tags" 실패와 같은 부류다).
# ---- 2026-08-17(2): 갈래가 하나 더 늘었다 — 게시 여부만으로는 부족하다 ----
#
# 위 갈래는 **게시/미게시**만 본다. 아홉이 전부 `0.1.0` 정식으로 올라가자 그 이분법으로는
# 잡히지 않는 상태가 생겼다: 게시 주장은 여전히 참인데 **"첫 RC"·"정식 없음" 수사가 거짓**이
# 된다. 실제로 `claim_at`이 전부 초록인 채로 여덟 문서가 "no stable release yet"을 말하고
# 있었다(가드가 문구 **접두**를 보기 때문이다).
#
# 그래서 판정을 SSOT에서 파생한다 — 하드코딩이 아니라 `df_published_version`이 프리릴리스
# 표기인지 센다. 갈래를 **둘 다 남기는** 이유는 위와 같다: 열 번째 언어가 RC로 첫 게시되는
# 순간 RC 수사가 다시 옳아지고 그 가지가 자동으로 재무장한다.
prerel_n=0
for _l in $DEPLOY_LANGS; do
  _v="$(df_published_version "$_l")"
  [ -n "$_v" ] || continue
  if df_is_prerelease "$_v"; then prerel_n=$((prerel_n + 1)); fi
done

# 함대 버전 — 아홉이 **같은 버전**이면 그 값, 하나라도 다르면 빈 문자열.
# 랜딩 배너("Stable `X` is live for all nine languages")는 함대 전체를 한 숫자로 말하므로,
# 그 숫자는 SSOT에서 파생해야 한다. 예전에는 `0.1.0`이 이 테스트에 **리터럴로 박혀** 있어
# 0.2.0에서 문서와 테스트를 각각 손으로 고쳐야 했다(= SSOT가 둘이 된다).
fleet_ver=""
for _l in $DEPLOY_LANGS; do
  _v="$(df_published_version "$_l")"
  if [ -z "$fleet_ver" ]; then fleet_ver="$_v"
  elif [ "$fleet_ver" != "$_v" ]; then fleet_ver=""; break; fi
done

# 「정식 없음」 · 「전부 pre-1.0」 수사 스캔 — 아홉 전부 정식인 갈래가 부른다. 함수로 두는 이유는 아래 대조군이 문구마다 그것을
# 담은 사본으로 이 함수를 태우기 때문이다(실측 2026-11-14 SILENT: 본문을 비워도 초록이었다 — 다섯 문구가 한 번도 울어 본 적이
# 없어, 문구가 문서 표현에서 떠나도 영원히 통과한다).
pc_stale_scan() { # $1=파일 이름(메시지) $2=본문
  assert_not_contains "$2" "no stable release yet" \
    "$1 에 아홉 전부 정식 게시인데 「정식 없음」 수사가 남아 있다"
  assert_not_contains "$2" "No language has a stable release" \
    "$1 에 아홉 전부 정식 게시인데 「정식 없음」 수사가 남아 있다"
  assert_not_contains "$2" "정식(stable) 릴리스는 아직" \
    "$1 에 아홉 전부 정식 게시인데 「정식 없음」 수사가 남아 있다"
  # ⚠️ 맨 토큰 `pre-1.0` 이 아니라 **강조를 포함한 완결 문장**으로 건다. 토큰은 수렴하지 않는다 —
  # 같은 문단이 "what pre-1.0 means here" 처럼 **언급**으로도 쓰고, 리포 전체로는 pre-1.0 인
  # 의존성(testcontainers·ruff·josekit)을 서술하는 참인 히트가 7건이다(금칙 문구 린트 기각 사유).
  # 주장문은 문맥 없이 참/거짓이 갈리므로 그 기각의 되살릴 조건을 만족한다.
  assert_not_contains "$2" "Everything is **pre-1.0**" \
    "$1 에 아홉 전부 정식 게시인데 「전부 pre-1.0」 주장이 남아 있다"
  assert_not_contains "$2" "전부 **pre-1.0** 입니다" \
    "$1 에 아홉 전부 정식 게시인데 「전부 pre-1.0」 주장이 남아 있다"
}
# 대조군 — 문구마다 그것을 담은 사본에서 스캔이 울어야 한다(하나라도 안 울면 그 문구는 지워진 것과 같다). 정식 문장에서는 조용하다.
pc_stale_probe() { # $1=본문 → PC_SP: GREW | QUIET
  _a_save
  pc_stale_scan 대조 "$1" >/dev/null 2>&1 || true
  PC_SP='QUIET'; [ "$_A_FAIL" -gt "$_A_SAVE_F" ] && PC_SP='GREW'
  _a_restore
}
for _sp in 'no stable release yet' 'No language has a stable release' '정식(stable) 릴리스는 아직' \
           'Everything is **pre-1.0**' '전부 **pre-1.0** 입니다'; do
  pc_stale_probe "앞 문장. $_sp — 뒤 문장."
  assert_eq "GREW" "$PC_SP" "[음성대조·정식 없음 수사] 「$_sp」 를 담은 사본에서 스캔이 안 울었다 — 그 문구는 지워진 것과 같다"
done
pc_stale_probe 'All nine have shipped a stable release to a public registry.'
assert_eq "QUIET" "$PC_SP" "[양성대조·정식 없음 수사] 정식 문장에서 스캔이 울었다 — 「늘 운다」와 구분되지 않는다"

if [ "$unpub_n" -eq 0 ] && [ "$prerel_n" -eq 0 ]; then
  # 아홉 전부 **정식** 게시. RC 수사와 "정식 없음"은 존재해선 안 된다.
  #
  # ---- 2026-08-21: 갈래가 셋이 됐다 — 함대가 **한 숫자로 말할 수 없게** 됐다 ----
  #
  # node·python·php 가 0.2.0 으로 올라가고 나머지 여섯이 0.1.0 에 남으면서, "아홉 전부 정식
  # `X`" 라는 문장은 **참인 X 가 존재하지 않는** 상태가 됐다. 예전 코드는 여기서
  # `assert_ok test -n "$fleet_ver"` 로 시끄럽게 죽었는데, 그건 의도된 신호였지 최종 상태가
  # 아니다 — 언어별 독립 배포를 표방하는 리포에서 함대가 갈리는 것은 **정상**이고 영구적이다.
  # 그래서 갈래를 하나 더 만든다. 합치는 쪽(한 숫자로 말하기)은 열 언어가 우연히 같은 번호일
  # 때만 옳고, 그 우연은 다음 릴리스에 다시 깨진다.
  #
  # ⚠️ 두 갈래 모두 **버전 리터럴이 없다.** 예전에는 CLAUDE.md 줄 하나에 `0.1.0` 이 박혀 있어
  # (이 파일이 바로 위에서 "리터럴 금지"라고 적어놓고도) 0.2.0 에서 문서와 테스트를 각각 손으로
  # 고쳐야 했다 = SSOT 가 둘. 갈린 갈래의 문장은 **숫자를 아예 말하지 않는다** — 숫자는 표가
  # 들고, 그 표는 아래 「현재 상태 표」 루프가 SSOT 와 대조한다.
  if [ -n "$fleet_ver" ]; then
    claim_at README.md "Stable \`$fleet_ver\` is live for all $pub_en languages" "상단 배너"
    claim_at CLAUDE.md "${pub_n}개 언어 전부 정식 \`$fleet_ver\`이 공개 레지스트리에 게시됐다" "현재 상태(게시 수)"
  else
    claim_at README.md "All $pub_en languages have shipped a stable release, and the numbers differ" "상단 배너(갈린 함대)"
    claim_at CLAUDE.md "${pub_n}개 언어 전부 정식 릴리스를 냈고, 번호는 갈렸다" "현재 상태(갈린 함대)"
  fi
  # ⚠️ 기대 문자열은 **주장의 끝까지** 적는다 — 접두(「…a stable」)는 경계 판정에서 UNBOUNDED 다(실측 2026-11-14: 이 넷이 그랬다).
  claim_at README.md "All $pub_en have shipped a stable release to a public registry" "하단 서술"
  claim_at SECURITY.md "All $pub_en SDKs have shipped a stable release to a public registry" "게시 열거"
  claim_at docs/guides/getting-started.md "All $pub_en are on a public registry with a stable release" "상단 배너"

  claim_at CLAUDE.md "9개 중 ${pub_n}개가 정식 게시"                                    "문서 언어 규칙 절"

  claim_at CHANGELOG.md "지금까지 ${pub_ko} 언어 전부가"             "폴리글랏 안내(게시 수)"

  claim_at docs/roadmap/language-support.md "**All $pub_en are now live as stable releases**" "step-0(게시 수)"
  claim_at docs/roadmap/language-support.md "all $pub_en have since shipped a stable release through the human-gated publish step" "머리말(게시 수)"

  # ⚠️ 부정 어서션 — 긍정만 걸면 정식 문장을 **추가**하고 옛 "정식 없음"을 **남겨둔** 자기모순이
  # 통과한다. 위 published/unpublished 갈래가 「미게시」로 막는 것과 같은 부류다. 판정은 pc_stale_scan(위 · 대조군과 함께).
  for _cf in README.md README.ko.md SECURITY.md DEPLOY.md CLAUDE.md \
             docs/guides/getting-started.md docs/roadmap/language-support.md; do
    pc_stale_scan "$_cf" "$(cat "$ROOT/$_cf")"
  done
elif [ "$unpub_n" -eq 0 ]; then
  # 아홉 전부 게시됐으나 일부(또는 전부)가 프리릴리스. "나머지 N개" 수사는 존재해선 안 된다.
  # ⚠️ 이 갈래와 아래 미게시 갈래는 잠들어 있다(오늘 상태로 못 깨운다). 경계 판정(`pc_claim_in`)을 같이 타므로 영어 접두 주장
  # (SECURITY 「…a first」 등)은 깨어나는 PR 에서 UNBOUNDED 로 운다 — 그때 기대 문자열을 주장의 끝까지 늘린다.
  claim_at README.md "First release candidates are live for all $pub_en languages" "상단 배너"
  claim_at README.md "All $pub_en have shipped their first release candidates"     "하단 서술"
  claim_at SECURITY.md "All $pub_en SDKs have shipped a first"                     "게시 열거"
  claim_at docs/guides/getting-started.md "All $pub_en are on a public registry"   "상단 배너"

  claim_at CLAUDE.md "${pub_n}개 언어 전부 첫 RC가 공개 레지스트리에 게시됐다" "현재 상태(게시 수)"
  claim_at CLAUDE.md "9개 중 ${pub_n}개가 첫 RC 게시"                          "문서 언어 규칙 절"

  claim_at CHANGELOG.md "지금까지 ${pub_ko} 언어 전부가"             "폴리글랏 안내(게시 수)"

  claim_at docs/roadmap/language-support.md "**All $pub_en are now live as release candidates**" "step-0(게시 수)"
  claim_at docs/roadmap/language-support.md "all $pub_en have since shipped a first release candidate" "머리말(게시 수)"

  # ⚠️ 부정 어서션 — 긍정만 걸면 "전부 게시" 문장을 **추가**하고 옛 "나머지 N개" 문장을 **남겨둔**
  # 자기모순 상태가 통과한다(2026-08-12 감사가 찾은 부류가 정확히 그것이다).
  for _cf in README.md README.ko.md SECURITY.md DEPLOY.md CHANGELOG.md CLAUDE.md \
             docs/guides/getting-started.md docs/roadmap/language-support.md; do
    _ct="$(cat "$ROOT/$_cf")"
    assert_not_contains "$_ct" "is unpublished"  "$_cf 에 아홉 전부 게시인데 미게시 수사가 남아 있다"
    assert_not_contains "$_ct" "are unpublished" "$_cf 에 아홉 전부 게시인데 미게시 수사가 남아 있다"
    assert_not_contains "$_ct" "is not on a registry yet" "$_cf 에 아홉 전부 게시인데 미게시 수사가 남아 있다"
    assert_not_contains "$_ct" "미게시"          "$_cf 에 아홉 전부 게시인데 「미게시」가 남아 있다"
  done
else
  if [ "$unpub_n" -eq 1 ]; then
    _en_banner="the other language is not on a registry yet"
    _en_other="The other one"
    _ko_other="나머지 한 언어"
  else
    _en_banner="the other $unpub_en languages are not on a registry yet"
    _en_other="The other $unpub_en"
    _ko_other="나머지 $unpub_ko 언어"
  fi

  # ⚠️ **여기서 거는 것은 "소비자가 착지하는 문서"뿐이다.** 이 분기는 한때 DEPLOY.md ·
  # CHANGELOG.md · roadmap step-0 에도 게시/미게시 **개수 문장**을 요구했는데, 그 셋은
  # 이후 그 사실을 말하지 않기로 결정된 자리다:
  #   DEPLOY.md:3      "This document deliberately does not state what is live right now."
  #                    (playbook 도 같은 판정 — 개수의 소유자는 DF_PUBLISHED 다)
  #   CHANGELOG.md:5   과거형 이력이라 현재 개수를 말하지 않는다(문서 IA 판정에서 유지 결정)
  #   roadmap:17       "This axis is closed" — step-0 산문은 닫힌 축이다
  # 즉 **가드가 문서의 결정과 모순**이었고, 열 번째 미게시 언어가 들어오는 순간 그 PR 은
  # 문서 정책과 이 가드 중 하나를 반드시 어겼다. 아홉 전부 게시라 도달 불가여서 초록으로
  # 남아 있었을 뿐이다(2026-08-19 실측: 요구 문자열 넷 전부 0건).
  # roadmap 의 커버리지는 사라지지 않는다 — 상태 매트릭스 행 수 검사가 분기와 무관하게 돈다.
  # CLAUDE.md 의 "첫 RC" 문구도 함께 뺀다: 아홉이 정식이고 열 번째만 미게시인 상태에서
  # RC 표현을 요구하면 **참인 문서를 막는다**(이 분기에는 정식+미게시 조합이 없었다).
  claim_at README.md "$_en_banner" "상단 배너"
  claim_at README.md "the remaining $unpub_en (" "하단 서술"
  claim_at SECURITY.md "$_en_other" "미게시 열거"
  claim_at docs/guides/getting-started.md "The other $unpub_en (" "상단 배너"
  claim_at CLAUDE.md "나머지 ${unpub_n}개(" "현재 상태(미게시 수)"
fi

# 상태와 무관하게 게시 **수**만 말하는 자리(수사 형태가 갈리지 않는다).

# ⚠️ 상태 매트릭스는 산문이 아니라 **행 개수**로 본다 — `getting-started`의 설치 절 개수 검사와
# 같은 관용이다. 표현을 바꿔도 흔들리지 않고, 감사가 찾은 부류(게시됐는데 `🔒 human-gated`로 남은
# 행)를 정확히 겨눈다. ⚠️ **양방향이라야 한다** — 미게시만 세면 게시 행을 지워버려도 통과하고,
# 게시만 세면 미게시 행이 바뀌어도 통과한다. 그래서 언어 행 **총수**를 함께 고정한다.
#
# ⚠️ **패턴에 이모지를 쓰지 않는다 — 환경에 따라 매치가 갈린다.** 처음에는 `grep -c '🔒 …'`로
# 셌는데, 같은 트리·같은 파일에서 이 PC의 GNU grep 3.0은 1/8을 세고 다른 환경(MSYS grep)은
# **0/0**을 세어 어서션 둘이 실패했다. 실패 방향은 fail-closed라 위험하진 않지만, **문서가
# 멀쩡한데 CI가 빨개지는** 부류다. `human-gated`와 행 머리 `| **`는 순수 ASCII라 갈리지 않는다.
lsm="$ROOT/docs/roadmap/language-support.md"
# ⚠️ **`|| true`가 없으면 0건에서 스크립트가 통째로 죽는다.** `grep -c`는 매치가 없으면 `0`을
# 출력하고 **exit 1**을 낸다. 이 파일은 `set -e`라 대입문의 종료코드가 그대로 셸을 끝내고,
# `assert_report`에 도달하지 못해 **출력 한 줄 없이 exit 1**이 된다(어서션 실패 메시지도, 남은
# 어서션도 사라진다 — fail-closed지만 원인을 못 읽는다). 아홉 전부 게시되어 human-gated 행이
# 0이 되는 순간 실제로 그렇게 죽었다(2026-08-17 실측).
_rows_all="$(grep -c '^| \*\*' "$lsm" || true)"
_rows_gated="$(grep -c 'human-gated |' "$lsm" || true)"
assert_eq "$n" "$_rows_all" \
  "language-support 상태 매트릭스의 언어 행 수가 DEPLOY_LANGS 개수($n)와 다르다 — 행 표기가 바뀌었나?"
assert_eq "$unpub_n" "$_rows_gated" \
  "language-support 상태 매트릭스의 human-gated(미게시) 행 수가 DF_PUBLISHED 파생 미게시 수($unpub_n)와 다르다"
assert_eq "$pub_n" "$((_rows_all - _rows_gated))" \
  "language-support 상태 매트릭스의 게시 행 수(총 행 − human-gated)가 DF_PUBLISHED 파생 게시 수($pub_n)와 다르다"

# 한글 미러 — 영문과 같은 사실을 한글 수사로 말한다(README.md와 동일 구조의 미러라는 규칙).
# 판정을 함수로 둔다 — 아래 대조군이 결함 사본 루트에 이 함수를 태운다(실측 2026-11-14 SILENT: 파일 읽기를 상수 문장으로
# 바꿔도 초록이었다 — 이 판정에 먹인 결함 사본이 없었다). 판정은 claim_at 과 같은 경계 판정(`pc_claim_in`)이다 — 「아홉」 은
# 「열아홉」 의 부분 문자열이다.
pc_ko_at() { # $1=기대 문자열 $2=메시지 — pc_ko_mirror 가 읽은 본문(_ko_t)에서
  assert_eq "ok" "$(pc_claim_in "$_ko_t" "$1")" "$2 — 기대 [$1]"
}
pc_ko_mirror() {
  _ko_t="$(cat "$ROOT/README.ko.md")"
  if [ "$unpub_n" -eq 0 ] && [ "$prerel_n" -eq 0 ]; then
    # 두 자리를 **서로 다른 문자열**로 겨눈다 — 한쪽만 고치고 다른 쪽을 남기는 절반짜리 수정을
    # 막기 위해서다(영문 README와 같은 이유로 상단/하단이 나뉘어 있다).
    # ⚠️ 영문 쪽과 같은 이유로 갈래가 둘이다 — 함대가 갈리면 "전부 정식 `X`"라고 말할 X 가 없다.
    # 여기에도 `0.1.0` 리터럴이 박혀 있었다(= SSOT 두 번째 정의 자리).
    if [ -n "$fleet_ver" ]; then
      pc_ko_at "$pub_ko 언어 전부 정식 \`$fleet_ver\`이 공개 레지스트리에 게시됐습니다" \
        "README.ko.md 상단 배너가 DF_PUBLISHED 파생 게시수($pub_n)를 '전부'로 말하지 않는다"
    else
      pc_ko_at "$pub_ko 언어 모두 정식 버전을 출시했고, 버전 번호는 언어마다 다릅니다" \
        "README.ko.md 상단 배너가 갈린 함대를 말하지 않는다(한 숫자로 말하면 거짓이다)"
    fi
    pc_ko_at "$pub_ko 언어 모두 정식 버전을 공개 레지스트리에 게시했습니다" \
      "README.ko.md 하단 서술이 DF_PUBLISHED 파생 게시수($pub_n)를 '전부'로 말하지 않는다"
  elif [ "$unpub_n" -eq 0 ]; then
    pc_ko_at "$pub_ko 언어 전부 첫 릴리스 후보(RC)가 공개 레지스트리에 게시됐습니다" \
      "README.ko.md 상단 배너가 DF_PUBLISHED 파생 게시수($pub_n)를 '전부'로 말하지 않는다"
    pc_ko_at "$pub_ko 전부 첫 릴리스 후보(RC)를 공개 레지스트리에 게시했습니다" \
      "README.ko.md 하단 서술이 DF_PUBLISHED 파생 게시수($pub_n)를 '전부'로 말하지 않는다"
  else
    pc_ko_at "아홉 중 $pub_ko" "README.ko.md 의 게시 개수가 DF_PUBLISHED 파생값($pub_n)과 다르다"
    pc_ko_at "$_ko_other" "README.ko.md 의 미게시 개수가 DF_PUBLISHED 파생값($unpub_n)과 다르다"
  fi
}
pc_ko_mirror
# 대조군 — pc_ko_mirror **자신**을 결함 사본 루트에 태운다. 수사 「$pub_ko」 는 「열$pub_ko」(더 큰 수)의 부분 문자열이다 —
# 파일 전체 포함 검사는 그 사본을 받았다(경계 판정은 앞 글자가 한글이라 거부한다). 양성 — 라이브 사본에서는 조용하다(「늘
# 운다」와 구분). 라이브 사본에서 만들므로 어느 갈래가 깨어 있어도 같은 대조가 선다.
pc_ko_probe() { # $1=sed 식(빈 값이면 라이브 사본 그대로) → PC_KP: GREW | QUIET | NOT-LANDED
  _kp_tmp="$(mktemp -d)"
  sed "$1" "$ROOT/README.ko.md" > "$_kp_tmp/README.ko.md" || true
  if [ -n "$1" ] && cmp -s "$ROOT/README.ko.md" "$_kp_tmp/README.ko.md"; then
    PC_KP='NOT-LANDED'
  else
    _a_save; _kp_root="$ROOT"; ROOT="$_kp_tmp"
    pc_ko_mirror >/dev/null 2>&1 || true
    ROOT="$_kp_root"
    PC_KP='QUIET'; [ "$_A_FAIL" -gt "$_A_SAVE_F" ] && PC_KP='GREW'
    _a_restore
  fi
  rm -rf "$_kp_tmp"
}
pc_ko_probe ''
assert_eq "QUIET" "$PC_KP" "[양성대조·한글 미러] 라이브 README.ko.md 사본에서 판정이 울었다 — 「늘 운다」와 구분되지 않는다"
pc_ko_probe "s/$pub_ko/열$pub_ko/g"
assert_eq "GREW" "$PC_KP" \
  "[음성대조·한글 미러] 게시 수사가 「열$pub_ko」 로 바뀐 사본을 받았다 — 「$pub_ko」 를 부분 문자열로 찾는다"

# ⚠️ getting-started는 산문이 아니라 **구조**로 대조한다 — 언어마다 설치 절이 두 형태 중
# 하나이고, 그 개수가 곧 게시 현황이다. 산문 수사와 달리 표현을 바꿔도 흔들리지 않는다.
gs="$ROOT/docs/guides/getting-started.md"
# ⚠️ `|| true` — 위 매트릭스 카운트와 같은 이유다(0건이면 `grep -c`가 exit 1 → `set -e`가 죽인다).
# 아홉 전부 게시되면 '미게시' 설치 절은 정확히 0건이라야 하므로 이쪽이 정상 상태다.
assert_eq "$unpub_n" "$(grep -c '^### 3) Installation after release (future)$' "$gs" || true)" \
  "getting-started의 '미게시' 설치 절 수 ≠ DF_PUBLISHED 파생 미게시 수"
assert_eq "$pub_n" "$(grep -c '^### 3) Installation from ' "$gs" || true)" \
  "getting-started의 '게시됨' 설치 절 수 ≠ DF_PUBLISHED 파생 게시 수"

# ---- 호환성 표의 **버전 문자열** ↔ df_published_version ----
#
# ⚠️ 위 어서션들은 전부 "몇 개가 게시됐나"만 본다. **어떤 버전이 게시됐나는 아무도 안 봤다** —
# 그래서 이 표는 아홉 행 중 일곱이 `0.1.0`에 멈춘 채 여섯 번의 게시를 그대로 통과했다(2026-08-10
# 발견). 개수와 버전은 같은 사실의 다른 축이고, 소비자가 실제로 복사해 가는 쪽은 버전이다.
#
# ⚠️ 여기 있던 `[ -n "$_want" ] || _want="0.1.0"`(미게시 행 = 현재 `main` = 라인 버전) 폴백도
# 2026-08-17에 제거했다 — 아홉 전부 게시라 도달 불가이고, 열 번째 언어가 생겨도 그 언어의 라인
# 버전을 이 가드가 알 수 없다. 위 README 루프와 같은 이유로 조용한 추측 대신 시끄러운 실패다.
gs_label() { case "$1" in
  java) echo Java ;; python) echo Python ;; node) echo Node ;; go) echo Go ;;
  dotnet) echo 'C#/.NET' ;; php) echo PHP ;; rust) echo Rust ;; ruby) echo Ruby ;;
  kotlin) echo Kotlin ;; esac; }

# ⚠️ 호환성 표는 `docs/reference/compatibility.md` 로 옮겼다(WBS 6) — 설치 절 개수는 여전히
# `$gs` 를 보고, 표만 `$compat` 를 본다. 한 변수로 둘을 겸하면 어느 한쪽이 옮겨갈 때
# 나머지가 조용히 0건이 되어 통과한다.
compat="$ROOT/docs/reference/compatibility.md"
rows_seen=0
for L in $DEPLOY_LANGS; do
  _lbl="$(gs_label "$L")"
  # `| <Label> `<version>` |` 의 백틱 안을 뽑는다.
  _row="$(grep -m1 -F "| $_lbl \`" "$compat" || true)"
  [ -n "$_row" ] && rows_seen=$((rows_seen + 1))
  _got="$(printf '%s' "$_row" | sed -n 's/^| [^`]*`\([^`]*\)`.*/\1/p')"
  _want="$(df_published_version "$L")"
  [ -n "$_want" ] || assert_ok false "$L 의 df_published_version 이 비어 있다 — 호환성 표의 기대 버전은 사람이 정해야 한다"
  assert_eq "$_want" "$_got" "호환성 표의 $_lbl 버전이 SSOT와 다르다"
done
# ⚠️ 대조군 — 라벨 표기가 바뀌면 위 루프가 전부 "빈 값 == 빈 값"으로 조용히 통과할 수 있다.
# ⚠️ 메시지 인자를 빠뜨리지 말 것: `assert_eq`는 실패 경로에서 `$3`을 읽는데 이 파일은 `set -u`라
# **실패하는 순간 unbound variable로 죽는다** — 어서션 실패 메시지 대신 셸 오류가 나오고
# `assert_report`에 도달하지 못해 남은 어서션도 안 돈다(변이검증 M4에서 실제로 그렇게 죽었다).
assert_eq "9" "$rows_seen" "호환성 표에서 읽은 언어 행 수가 9가 아니다 — 라벨 표기가 바뀌었나"

# ---- CLAUDE.md 「현재 상태」 표 27셀 ↔ deploy-facts SSOT (#194) ----
#
# 위 claim_at CLAUDE.md 3줄은 게시 *개수* 문장만 본다. 표의 배포명·태그 접두·
# 게시 버전(9×3=27셀)은 한 줄도 없다 — 셀 하나(kotlin 태그 접두)를 바꿔도
# 개수 문장은 그대로라 기존 가드는 통과한다(공허성 실측: 이 루프 없이
# `kotlin-v*` → `kt-v*` 변이 후 이 파일이 97 passed).
#
# 기대값은 전부 SSOT 파생. 하드코딩 금지.
# 미게시(go): df_published_version 은 빈 문자열이고 표는 「미실행」 — 게시되는
# 순간 기대값이 RC 로 바뀌며 미실행 잔존이 실패한다.
claude_status_row() { # $1=언어 라벨. 「현재 상태」 절만 — 다른 절의 표 행과 섞지 않는다.
  awk '/^## 현재 상태$/{p=1;next} p&&/^## /{exit} p' "$ROOT/CLAUDE.md" \
    | grep -F "| $1 |" | head -n1
}
status_seen=0
for L in $DEPLOY_LANGS; do
  _lbl="$(gs_label "$L")"
  _row="$(claude_status_row "$_lbl")"
  [ -n "$_row" ] && status_seen=$((status_seen + 1))
  _coord="$(df_coordinate "$L")"
  _tag="$(printf "$(df_tag "$L")" '*')"
  _ver="$(df_published_version "$L")"
  # ⚠️ 셀 경계(백틱)까지 넣어 대조한다 — 맨 부분 문자열이면 java 의 `v*` 는 `java-v*` 안에,
  # 좌표 `…:keycloak-sdk` 는 `…:keycloak-sdk-core` 안에 흡수돼 오기가 통과했다(probe.sh SILENT
  # 둘, 2026-09-24 — 그때는 check-docs 가 대신 잡고 있었다. 이 파일 혼자서도 잡게 한다).
  assert_contains "$_row" "\`$_coord\`" \
    "CLAUDE.md 현재 상태 표의 $_lbl 배포명이 SSOT($_coord)와 다르다"
  assert_contains "$_row" "| \`$_tag\` |" \
    "CLAUDE.md 현재 상태 표의 $_lbl 태그 접두가 SSOT($_tag)와 다르다"
  if [ -n "$_ver" ]; then
    assert_contains "$_row" "\`$_ver\`" \
      "CLAUDE.md 현재 상태 표의 $_lbl 게시 버전이 SSOT($_ver)와 다르다"
  else
    assert_contains "$_row" "미실행" \
      "CLAUDE.md 현재 상태 표의 $_lbl 은 미게시인데 「미실행」이 없다"
  fi
done
# ⚠️ 대조군 — 라벨 표기가 바뀌면 위 루프가 빈 행을 9번 비교해 조용히 통과할 수 있다.
assert_eq "9" "$status_seen" \
  "CLAUDE.md 현재 상태 표에서 읽은 언어 행 수가 9가 아니다 — 라벨 표기가 바뀌었나"

# ---- DEPLOY.md `- Install:` 좌표의 **버전 문자열** ↔ df_published_version ----
#
# 같은 축(버전 문자열)인데 위 검사는 `docs/reference/compatibility.md`의 표만 봤다. DEPLOY.md의 설치 좌표
# 아홉 줄 중 버전을 품는 것은 Maven 좌표 둘(java·kotlin)뿐이고, **그 둘 다 게시 후에도 `0.1.0`에
# 멈춰 있었다**(2026-08-11 발견 — java는 08-10, kotlin은 08-11에 각각 `0.1.0-RC1`로 게시됐다).
# 나머지 일곱 줄은 버전 없는 설치 명령(`pip install keycloak-sdk` 등)이라 드리프트할 값이 없다.
# ⚠️ **좌표를 여기서 다시 적지 않는다 — `df_install` 템플릿에서 파생한다.** 처음에는 손으로 옮겨
# 적었는데 go에서 `go get ` 접두를 빠뜨려 **그 어서션이 영원히 성립할 수 없었다**(DEPLOY.md가
# 옳아도 매치가 빈 값이라 실패). 게다가 java 좌표가 kotlin 좌표의 접두라 `grep -m1`이 문서 순서에
# 의존했다. 템플릿의 `%s` 앞부분을 앵커로 쓰면 둘 다 사라진다(java 앵커는 `:`로 끝난다).
_bt='`'      # 백틱 리터럴. 아래 패턴은 전부 완전인용이라야 글롭으로 해석되지 않는다.
_pct='%s'    # printf 자리표시자 리터럴 — 붙여쓰면 셸마다 파싱이 미묘하다(dash 확인).
coords_seen=0
coords_want=0
for L in $DEPLOY_LANGS; do
  _tpl="$(df_install "$L")"
  case "$_tpl" in *"$_pct"*) : ;; *) continue ;; esac   # 버전을 품지 않는 설치 명령은 대조할 값이 없다
  _prefix="${_tpl%%"$_pct"*}"
  _want="$(df_published_version "$L")"
  [ -n "$_want" ] || continue   # 미게시 언어는 대조 대상이 아니다(게시되면 자동으로 편입된다)
  coords_want=$((coords_want + 1))
  # ⚠️ `--` 필수 — 패턴이 `-`로 시작해 grep이 옵션으로 파싱한다(빠뜨리면 매치가 **빈 값**이 되고
  # 아래 대조군이 없으면 "빈 값 == 빈 값"으로 조용히 통과한다).
  _line="$(grep -m1 -F -- "- Install: $_bt$_prefix" "$ROOT/DEPLOY.md" || true)"
  [ -n "$_line" ] && coords_seen=$((coords_seen + 1))
  # sed 대신 파라미터 확장 — 접두에 `/`·`.`·`@`가 섞여 있어 정규식으로 넘기면 이스케이프가 필요하고,
  # 그 이스케이프를 빠뜨리는 것이 바로 위 사고와 같은 부류다.
  _rest="${_line#"- Install: $_bt$_prefix"}"
  _got="${_rest%%"$_bt"*}"
  assert_eq "$_want" "$_got" \
    "DEPLOY.md 의 $L 설치 좌표 버전이 게시 SSOT와 다르다(기대 줄: - Install: $_bt$(printf "$_tpl" "$_want")$_bt)"
done
# ⚠️ 대조군 — 좌표 표기가 바뀌면 위 루프가 "빈 값 == 빈 값"이 아니라 아예 돌지 않아 조용히 통과한다.
# ⚠️ **기대 개수를 하드코딩하지 않는다.** 이전 판은 `2`(java·kotlin)를 박아 두었는데, go가 게시되면
# 실제 기대값은 3인데도 go 줄을 **못 찾은 채** `coords_seen`이 2에 머물러 이 대조군이 통과했다 —
# 대조군이 눈을 감은 채 초록이었다. 그래서 기대값도 SSOT에서 파생한다.
# ⚠️ 다만 파생값끼리의 비교는 **둘 다 0이면 공허하게 통과**한다(루프가 아예 안 돌아도 0==0).
# 하드코딩된 `2`가 우연히 갖고 있던 유일한 미덕이 그 비공허성이었으므로 바닥값으로 분리해 남긴다 —
# java·kotlin은 이미 게시됐고 이 수는 줄어들 수 없다.
assert_ok test "$coords_want" -ge 2
assert_eq "$coords_want" "$coords_seen" \
  "DEPLOY.md 에서 읽은 버전-보유 설치 좌표 수($coords_seen)가 SSOT 파생 기대값($coords_want)과 다르다 — 좌표 표기가 바뀌었나"

# ---- getting-started **본문 설치 절**의 버전 문자열 ↔ df_published_version ----
#
# ⚠️ 위 호환성 표 검사는 **표만** 본다. 그런데 소비자가 실제로 복사하는 것은 언어별 본문의 설치
# 명령이다 — 표를 고치고 본문을 남겨도 통과했다(2026-08-13 재검토가 확인한 C1의 남은 절반).
#
# ⚠️ **`### 3) Installation …` 하위절만 본다.** 같은 언어의 `### 2) Local installation (development)`
# 에는 `0.1.0-SNAPSHOT`(java)·`publishToMavenLocal`로 만든 jar 이름(kotlin)이 정당하게 들어 있어
# 구분 없이 검사하면 오탐이 난다 — 소비자 복사 자리와 로컬 빌드 예제는 다른 것이다.
# ⚠️ go의 절 제목은 게시 전 `### 3) Installation after release (future)`였고 기대값이 "첫 태그
# 버전" 예측이었다. 게시 후에는 자매 언어와 같은 `### 3) Installation from …` 형태가 됐고
# 기대값도 `df_published_version go`(실제 게시 버전)로 자동 전환됐다 — 접두가 같아 이 루프는
# 두 형태를 모두 집는다.
gs_head() { case "$1" in
  java) echo '## Java' ;; python) echo '## Python' ;; node) echo '## Node.js / TypeScript' ;;
  go) echo '## Go' ;; dotnet) echo '## C# / .NET' ;; php) echo '## PHP' ;; rust) echo '## Rust' ;;
  ruby) echo '## Ruby' ;; kotlin) echo '## Kotlin' ;; esac; }

body_seen=0
for L in $DEPLOY_LANGS; do
  _h="$(gs_head "$L")"
  _want="$(df_published_version "$L")"
  if [ -z "$_want" ]; then
    assert_ok false "$L 의 df_published_version 이 비어 있다 — getting-started 설치 절 기대 버전은 사람이 정해야 한다"
    continue
  fi
  _vers="$(awk -v h="$_h" '
    $0 == h { inlang = 1; next }
    /^## / { inlang = 0 }
    inlang && /^### / { ins = ($0 ~ /^### 3\) Installation/) ? 1 : 0 }
    /^```/ { f = !f; next }
    inlang && ins && f { print }
  ' "$gs" | grep -oE "$PIN_RE" | sort -u || true)"
  [ -n "$_vers" ] || continue   # 설치 명령에 버전을 안 쓰는 언어(node·rust)는 대조할 값이 없다
  body_seen=$((body_seen + 1))
  _bad="$(printf '%s\n' "$_vers" | grep -Fxv "$_want" || true)"
  assert_eq "" "$_bad" \
    "$L 의 getting-started 설치 절 코드펜스에 게시 SSOT($_want)와 다른 버전이 있다 — 소비자가 없는 좌표를 복사한다"
done
# ⚠️ 대조군 — H2 표기가 바뀌면 위 루프가 전부 `continue`로 빠져 **한 건도 안 돌고 통과**한다.
# ⚠️ 하한은 **실측치**여야 한다 — `6` 이던 시절 실제는 7이었고, 그 1칸이 「한 언어가 조용히
# 설치 절의 버전을 잃는」 변이를 통째로 통과시켰다(2026-09-02 실측: java·python·go·dotnet·
# php·ruby·kotlin 일곱. node·rust 는 설치 명령에 버전을 안 써서 0건이 옳다).
assert_ok test "$body_seen" -ge 7

# ---- language-support 상태 매트릭스의 **버전 문자열** ↔ df_published_version ----
#
# ⚠️ 이 표는 행 **개수**만 검사받고 있었다(게시/미게시 수). 버전은 아무도 안 봐서, node·python·
# php 가 0.2.0 으로 올라간 뒤에도 아홉 행이 전부 `0.1.0` 인 채로 모든 가드가 초록이었다(실측).
# 호환성 표에는 같은 검사가 이미 있었으므로, 없던 쪽이 드리프트한 것이다.
ls_label() { case "$1" in
  java) echo Java ;; python) echo Python ;; node) echo 'TypeScript / Node.js' ;;
  go) echo Go ;; dotnet) echo 'C# / .NET' ;; php) echo PHP ;; rust) echo Rust ;;
  ruby) echo Ruby ;; kotlin) echo Kotlin ;; esac; }

lsup="$ROOT/docs/roadmap/language-support.md"
ls_seen=0
for L in $DEPLOY_LANGS; do
  _lbl="$(ls_label "$L")"
  # ⚠️ 라벨만으로 고르면 **다른 표의 동명 행**을 집는다 — 이 문서에는 언어별 각주 표가 따로
  # 있고 거기에도 `| **Go** |` 가 있다(실측: Go·PHP·Rust 등 7 개가 그 행을 집어 빈 값이 나왔다).
  # 그래서 Publish 열 표식(🚀)을 함께 요구해 상태 매트릭스 행으로 좁힌다.
  # ⚠️ 아래 둘은 `LC_ALL=C`(바이트) — MSYS 의 grep · sed 는 UTF-8 로캘에서 비BMP 이모지(🚀)를 못 맞추고 `.*` 가 그 글자를 못 건넌다(실측 2026-11-15: 행 빈 값 · 추출 쓰레기, Windows 로컬 기준선 10 건 빨강 — 리눅스 CI 는 해당 없음).
  _row="$(grep -F "| **$_lbl** |" "$lsup" | LC_ALL=C grep -m1 '🚀' || true)"
  [ -n "$_row" ] && ls_seen=$((ls_seen + 1))
  # 마지막 열의 `🚀 <레지스트리> \`<버전>\`` 에서 백틱 안을 뽑는다(행에 백틱이 여럿이므로 끝에서).
  _got="$(printf '%s' "$_row" | LC_ALL=C sed -n 's/.*`\([^`]*\)` *|[^|]*$/\1/p')"
  _want="$(df_published_version "$L")"
  [ -n "$_want" ] || assert_ok false "$L 의 df_published_version 이 비어 있다 — 매트릭스 기대 버전은 사람이 정해야 한다"
  assert_eq "$_want" "$_got" "language-support 매트릭스의 $_lbl 게시 버전이 SSOT와 다르다"
done
# ⚠️ 대조군 — 라벨 표기가 바뀌면 위 루프가 전부 "빈 값 == 빈 값"으로 조용히 통과한다.
assert_eq "$(printf '%s\n' $DEPLOY_LANGS | wc -l | tr -d ' ')" "$ls_seen" \
  "language-support 매트릭스에서 찾은 언어 행 수가 DEPLOY_LANGS 수와 다르다 — 라벨 표기가 바뀌었나?"

# ---- 루트 README의 Install 펜스에 **핀된 버전** ----
#
# 루트 README는 GitHub 랜딩이고 `## Install` 펜스는 **소비자가 실제로 복사하는** 줄이다.
# 언어별 `<lang>/README.md` 펜스는 이 파일 상단 루프가 이미 보지만 루트는 아무도 안 봤다.
#
# ⚠️ **containment로 하지 않는다 — 그러면 이 가드가 겨누는 바로 그 드리프트를 놓친다.**
# 기대 문자열 `…keycloak-sdk:0.1.0`은 낡은 `…keycloak-sdk:0.1.0-RC1`의 **접두**라
# `assert_contains`가 통과한다(RC→정식 전환이 정확히 그 모양이었다). 그래서 좌표로 값을
# **뽑아내** `assert_eq`로 정확비교한다 — 상단 `<lang>/README.md` 펜스 루프와 같은 정책이다.
#
# 좌표를 키로 쓰는 이유: 레지스트리명은 유일하지 않고(java·kotlin 둘 다 Maven Central),
# 패키지명도 유일하지 않다(python·rust·ruby 셋 다 `keycloak-sdk`). 좌표는 유일하다.
# ⚠️ `io.github.xzawed:keycloak-sdk`는 `…-kotlin`의 접두이므로 **뒤의 `:`까지** 붙여 뽑는다.
#
# go만 표기가 다르다 — 문서는 `@v0.1.0`, SSOT는 `0.1.0`이다. `v`는 Go 태그 문법이라 뽑을 때
# 떼어낸다(SSOT에 go 전용 표시 규칙을 새로 만들지 않는다).
readme_pin() { # $1=파일 $2=sed식 → 못 찾으면 빈 문자열
  awk '/^```/ { f = !f; next } f' "$ROOT/$1" | sed -n "$2" | head -1
}
for _rf in README.md README.ko.md; do
  _go="$(readme_pin "$_rf" 's|.*github\.com/xzawed/KeyCloakSDK/go@v\([0-9][^ ]*\).*|\1|p')"
  _jv="$(readme_pin "$_rf" 's|^io\.github\.xzawed:keycloak-sdk:\([0-9][^ ]*\).*|\1|p')"
  _kt="$(readme_pin "$_rf" 's|^io\.github\.xzawed:keycloak-sdk-kotlin:\([0-9][^ ]*\).*|\1|p')"

  # 못 뽑으면 조용히 통과하지 않는다 — 펜스 형식이 바뀌면 시끄럽게 실패해야 한다.
  assert_ok test -n "$_go" -a -n "$_jv" -a -n "$_kt"
  assert_eq "$(df_published_version go)" "$_go" \
    "$_rf Install 펜스의 go 핀이 게시 SSOT와 다르다 — 소비자가 없는 좌표를 복사한다"
  assert_eq "$(df_published_version java)" "$_jv" \
    "$_rf Install 펜스의 java 핀이 게시 SSOT와 다르다 — 소비자가 없는 좌표를 복사한다"
  assert_eq "$(df_published_version kotlin)" "$_kt" \
    "$_rf Install 펜스의 kotlin 핀이 게시 SSOT와 다르다 — 소비자가 없는 좌표를 복사한다"
done


# ---- 산문·헤딩의 버전 주장 ↔ df_published_version ----
# ⚠️ **이 위의 검사들은 전부 코드펜스만 본다.** 그래서 같은 사실을 산문으로 되풀이하는 자리가
# 무보호였고, 실제로 두 릴리스를 지나도록 낡은 채 살아남았다(실측, 2026-08-23 릴리스 준비 중 발견):
#   getting-started 의 Python·Node 설치 헤딩이 「stable `0.1.0`」 — 0.2.0 게시 때부터 낡았다
#   같은 파일의 Packagist 헤딩이 「stable `0.1.0`」 — PHP 는 0.2.0 이다(이 커밋에서 고쳤다)
#   SECURITY.md · getting-started 리드 · 루트 README 둘의 「함대 요약」 문장
# 펜스는 소비자가 **복사하는** 자리라 먼저 지켰지만, 산문은 소비자가 **읽고 믿는** 자리다.

# 축 1 — 설치 절 헤딩. 언어 짝은 **위치**로 짓되 그 짝을 **레지스트리 이름**으로 검증한다.
# 둘 중 하나만 쓰면 수렴하지 않는다: 이름만 쓰면 Maven Central 이 java·kotlin 둘이라 못 가르고,
# 위치만 쓰면 문서를 재배열했을 때 조용히 엉뚱한 언어와 비교한다.
_GS="$ROOT/docs/guides/getting-started.md"
_GS_ORDER="java python node go dotnet php rust ruby kotlin"
# ⚠️ **순서는 문서의 것이지만 집합은 파생과 같아야 한다.** 이 목록은 아무와도 대조되지 않아,
# 열 번째 언어가 생기면 이 축이 그 언어를 **조용히** 건너뛴다(헤딩 하한도 손으로 적은 `9` 라
# 함께 낡는다). 집합을 배포 레인(`DEPLOY_LANGS`)과 대조하고, 헤딩 수 하한도 거기서 파생한다.
_gs_sorted() { printf '%s\n' $1 | sed '/^$/d' | sort | tr '\n' ' '; }
assert_eq "$(_gs_sorted "$DEPLOY_LANGS")" "$(_gs_sorted "$_GS_ORDER")" \
  '[설치절] _GS_ORDER 의 언어 집합이 배포 레인(DEPLOY_LANGS)과 다르다 — 언어가 들고 났는데 이 축의 손 목록이 안 따라왔다'
_gs_n=0; for _t in $DEPLOY_LANGS; do _gs_n=$((_gs_n + 1)); done
_HEADS="$(grep -E '^### [0-9]\) Installation from ' "$_GS" || true)"
assert_eq "$_gs_n" "$(printf '%s\n' "$_HEADS" | grep -c . || true)" \
  'getting-started 의 설치 헤딩 수가 배포 레인 수와 다르다(추출이 깨지면 아래가 전부 공허해진다)'
_gn=0
for _gl in $_GS_ORDER; do
  _gn=$((_gn + 1))
  _gh="$(printf '%s\n' "$_HEADS" | sed -n "${_gn}p")"
  _gwant="$(df_published_version "$_gl")"
  _ggot="$(printf '%s' "$_gh" | grep -oE '\(stable `[^`]+`\)' | tr -d '`()' | sed 's/^stable //' || true)"
  assert_eq "$_gwant" "$_ggot" "getting-started 설치 헤딩($_gl)의 버전이 게시 SSOT와 같다"
  _greg="$(df_registry "$_gl" | sed 's/ (.*//')"
  assert_contains "$_gh" "$_greg" "그 헤딩이 $_gl 의 레지스트리($_greg)를 가리킨다 — 순서가 바뀌면 여기서 죽는다"
done

# 축 2 — 「함대 요약」 문장. 아홉의 버전 분포를 산문으로 되풀이하는 네 자리다.
# 문장을 **집합**으로 본다: 어느 언어가 어느 값인지까지 정규식으로 가르려 하면 수렴하지 않고
# (네 문장 중 하나는 한국어이고 문법이 제각각이다 — 기각 체크리스트 5번), 분포가 어긋나는
# 순간(언어 하나가 올라갔는데 문장을 안 고친 순간) 집합이 달라진다.
#
# ⚠️ **이 축이 못 잡는 것 하나: 언어↔버전 맞바꿈.** "PHP is on 0.2.1, Node and Python on 0.2.0"
# 처럼 짝만 뒤집으면 집합이 그대로라 통과한다(실측 프로브에서 확인 — 나머지 다섯 변이는 전부
# 잡혔다). 그 부류는 정규식으로 쫓으면 수렴하지 않으므로 **가드가 아니라 리뷰가 잡는다.**
# 되살릴 조건: 실제로 맞바꿈 드리프트가 관측될 때. 그때도 정규식이 아니라 문장을 SSOT에서
# **생성**하는 쪽(마커 + 파생)을 먼저 검토한다.
_VSET="$(for _vl in $DEPLOY_LANGS; do df_published_version "$_vl"; done | sort -u | tr '\n' ' ')"
# ⚠️ **앵커는 함대 상태에 따라 갈린다.** 위 배너 갈래(`fleet_ver`)가 문장 자체를 갈아치우므로,
# 한 벌만 두면 정렬된 순간 `grep` 이 0줄을 물어 와 이 축이 **공허가 아니라 실패**로 죽는다
# (fail-closed 지만 원인이 안 읽힌다). ⚠️ 앵커에 **버전 리터럴을 넣지 않는다** — 넣는 순간
# 이 파일이 SSOT 의 두 번째 정의 자리가 된다(이 파일이 위에서 스스로 금지한 것).
# ⚠️ **`printf … | while read` 로 돌지 말 것** — 파이프 오른쪽은 서브셸이라 `assert_*` 가 올린
# 실패 카운터가 부모로 돌아오지 않는다. 어서션이 빨갛게 찍히고도 `assert_report` 는 0 을 본다.
for _ff in README.md README.ko.md SECURITY.md docs/guides/getting-started.md; do
  if [ -n "$fleet_ver" ]; then
    case "$_ff" in
      README.md)    _fa="is live for all nine languages" ;;
      README.ko.md) _fa="이 공개 레지스트리에 게시됐습니다" ;;
      SECURITY.md)  _fa="and that alignment is not a policy" ;;
      *)            _fa="All nine are on a public registry" ;;
    esac
  else
    case "$_ff" in
      README.md)    _fa="All nine languages have shipped" ;;
      README.ko.md) _fa="아홉 언어 모두 정식 버전을 출시했고" ;;
      SECURITY.md)  _fa="because a language" ;;
      *)            _fa="All nine are on a public registry" ;;
    esac
  fi
  _fl="$(grep -F "$_fa" "$ROOT/$_ff" || true)"
  assert_eq "1" "$(printf '%s\n' "$_fl" | grep -c . || true)" \
    "$_ff 의 함대 요약 문장을 정확히 하나 찾는다(못 찾으면 이 검사가 공허해진다)"
  _fgot="$(printf '%s' "$_fl" | grep -oE '`[0-9]+\.[0-9]+\.[0-9]+`' | tr -d '`' | sort -u | tr '\n' ' ')"
  assert_eq "$_VSET" "$_fgot" "$_ff 의 함대 요약 문장이 게시 SSOT의 버전 집합과 같다"
done

# ---- 아홉 <lang>/README.md 배너의 버전 ↔ 게시 SSOT ----
#
# ⚠️ **이 아홉이 곧 레지스트리 랜딩 페이지다** — 레지스트리는 README 를 **버전마다** 고정하므로
# 틀린 채 태그가 나가면 그 페이지가 영구히 굳는다. 이 저장소는 같은 부류로 **세 번** 문서 전용
# 릴리스를 냈다(`0.1.1` #318 · `0.2.1` a7629ef · `1.0.0` #343).
#
# ⚠️ **그런데 이 자리는 무보호였다**(실측 2026-09-01): `node/README.md:7` 의 `1.0.0` 을 `9.9.9` 로
# 바꿔도 publication-claims 206/0 · check-docs · check-versions 가 **전부 통과**했다. 루트 README
# 배너는 위 `claim_at` 이 잡지만(같은 변이가 2 failed) 패키지 README 는 아무도 안 봤다.
#
# ⚠️ **전량 대조는 수렴하지 않는다.** 아홉 README 에는 **정당한 다른 버전**이 있다 — python 의
# `0.1.0`·`0.2.0`, php 의 `0.1.0`(Upgrading 절), node 의 `2.0.0`(캐럿이 2.0 을 안 집는다는 설명).
# 그래서 조준점은 **배너 한 줄**이다: `> **\`<ver>\` is on <레지스트리>**` — 게시 주장문이라
# 문맥 없이 참/거짓이 갈린다.
#
# ⚠️ go 만 `v` 접두다(`v1.0.0`) — 그 레인은 태그가 곧 버전이라 표기 관용이 다르다.
for _bl in $DEPLOY_LANGS; do
  _bf="$_bl/README.md"
  _bline="$(grep -m1 -E '^> \*\*`v?[0-9]+\.[0-9]+\.[0-9]+` is on ' "$ROOT/$_bf" || true)"
  # 공허성: 배너를 못 찾으면 아래 비교가 ""=="" 로 조용히 참이 된다.
  assert_eq "1" "$(printf '%s\n' "$_bline" | grep -c . || true)" \
    "$_bf 의 게시 배너를 정확히 하나 찾는다(못 찾으면 이 검사가 공허해진다)"
  _bgot="$(printf '%s' "$_bline" | grep -oE '`v?[0-9]+\.[0-9]+\.[0-9]+`' | head -1 | tr -d '`')"
  case "$_bl" in go) _bwant="v$(df_published_version "$_bl")" ;; *) _bwant="$(df_published_version "$_bl")" ;; esac
  assert_eq "$_bwant" "$_bgot" \
    "$_bf 의 배너 버전이 게시 SSOT(df_published_version)와 다르다 — 이 파일이 레지스트리 랜딩 페이지다"
done

# ---- README 가 링크하는 예제는 **게시 상태를 말하지 않는다** ----
#
# 배너 · 설치 스니펫은 위 블록들이 SSOT 와 대조하지만 예제는 아무도 보지 않았다 — kotlin 예제가 1.0.9 가 게시된 뒤에도
# 「currently unpublished, held at the human approval gate」 를 말하고 있었다(등록부 example-and-readme-publication-drift).
# 예제는 대조할 SSOT 자리가 아니므로 상태를 **아예 적지 않는다** — 판은 `<version>` 자리표시, 상태는 README 배너 몫이다.
# 대상은 파생한다: 아홉 README 가 저장소 안으로 링크하는 example 파일.
ex_targets() { # → 저장소 경로(한 줄에 하나)
  for _l in $DEPLOY_LANGS; do
    grep -oE 'https://github\.com/xzawed/KeyCloakSDK/blob/main/[^) ]*' "$ROOT/$_l/README.md" 2>/dev/null \
      | grep -i 'example' | sed 's|^https://github\.com/xzawed/KeyCloakSDK/blob/main/||'
  done | sort -u
}
ex_violations() { # $1 = 루트, 나머지 = 그 아래 경로 → 「경로: 줄」 (빈 출력 = 위반 없음)
  _er="$1"; shift
  for _p in "$@"; do
    if [ ! -f "$_er/$_p" ]; then echo "$_p: README 가 링크하는데 파일이 없다"; continue; fi
    # IPv4 는 판이 아니다 — `127.0.0.1` 의 앞 세 마디가 판 리터럴로 걸리지 않게 먼저 가린다(독립 레그 지목).
    sed -E 's/[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+/<ip>/g' "$_er/$_p" \
      | grep -nEi 'unpublished|not (yet )?published|approval gate|pre-?release|release candidate|[0-9]+\.[0-9]+\.[0-9]+' \
      | sed "s|^|$_p:|"
  done
}
_ex_list="$(ex_targets)"
assert_eq "" "$(ex_violations "$ROOT" $_ex_list)" "[예제] README 가 링크하는 예제가 게시 상태나 판을 말한다 — 판은 <version>, 상태는 README 배너 몫이다"
_ex_n="$(printf '%s\n' "$_ex_list" | grep -c . || true)"
assert_eq "1" "$([ "$_ex_n" -ge 9 ] && echo 1 || echo 0)" "[예제] README 가 링크하는 예제를 ${_ex_n}개만 찾았다(실측 9) — 링크 모양이 바뀌었나"
# 판정의 음성 대조 — 같은 함수에 합성 입력을 먹인다(살아 있는 트리만 단언하면 판정을 지워도 초록이다).
_ex_tmp="$(mktemp -d)"
printf '%s\n' '// Dependency: x:y:<version> (Maven Central — currently unpublished).' > "$_ex_tmp/a.kt"
printf '%s\n' 'implementation("io.github.xzawed:keycloak-sdk-kotlin:1.0.9")' > "$_ex_tmp/b.kts"
printf '%s\n' 'serverUrl = "http://localhost:8080" // Keycloak 26.6' 'val ip = "http://127.0.0.1:8080"' > "$_ex_tmp/c.kt"
assert_contains "$(ex_violations "$_ex_tmp" a.kt)" "a.kt:1:" "[예제 판정] 「unpublished」 를 잡는다"
assert_contains "$(ex_violations "$_ex_tmp" b.kts)" "b.kts:1:" "[예제 판정] 판 리터럴을 잡는다"
assert_contains "$(ex_violations "$_ex_tmp" missing.kt)" "파일이 없다" "[예제 판정] 링크된 파일이 없으면 공허하게 통과하지 않는다"
assert_eq "" "$(ex_violations "$_ex_tmp" c.kt)" "[예제 판정] 포트 · 두 마디 판 · IPv4 는 주장이 아니다(대조군)"
rm -rf "$_ex_tmp"

assert_report
