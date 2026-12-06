#!/usr/bin/env sh
# release-readiness.sh — 언어별 실배포 준비상태(시크릿·레지스트리·태그)를 읽기전용으로 리포트.
# ⚠️ 읽기전용: 어떤 상태도 변경하지 않는다. 시크릿 값은 조회/출력하지 않는다(이름·존재만).
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
# ⚠️ 이 파일이 `. release-readiness.sh --lib`로 다른 스크립트(예: scripts/test/*)에서
# 소싱되면 $0은 소싱하는 쪽(예: scripts/test/test-release-readiness.sh)의 값을 그대로
# 유지한다(POSIX `.`는 $0을 바꾸지 않음) — 이 경우 DIR은 scripts/test가 되어
# "$DIR/lib/deploy-facts.sh"가 없다. scripts/test/../lib로도 시도해 두 호출 경로
# (직접 실행 · 테스트에서 소싱) 모두를 커버한다.
if [ -f "$DIR/lib/deploy-facts.sh" ]; then
  . "$DIR/lib/deploy-facts.sh"
else
  . "$DIR/../lib/deploy-facts.sh"
fi

# 외부호출 래퍼(테스트에서 override 가능) — 실패는 조용히 '?'로 격리.
# ⚠️ `gh`에는 타임아웃 플래그가 없다 — coreutils `timeout`이 있으면 그것으로 감싼다.
# curl 쪽과 같은 부류이나 **등급이 다르다**: 이 호출은 required 체크에서 도달 불가다(라이브
# 스모크가 도는 go·python은 `df_secrets`가 비어 여기까지 오지 않는다). 그래도 비가역 행위
# 직전에 보는 도구라 무기한 매달리게 두지 않는다. `timeout` 부재 환경에서는 그대로 부른다 —
# 상한이 없는 것이 도구를 아예 못 쓰는 것보다 낫다.
RR_GH_TIMEOUT="${RR_GH_TIMEOUT:-20}"
rr_gh() { # <gh 인자…> — 시간 상한 안에서 gh 를 부른다
  if command -v timeout >/dev/null 2>&1; then
    timeout "$RR_GH_TIMEOUT" gh "$@"
  else
    gh "$@"
  fi
}
rr_secret_set() { # <name> → 0 if a repo secret with this name exists
  command -v gh >/dev/null 2>&1 || return 2
  rr_gh secret list 2>/dev/null | awk '{print $1}' | grep -qx "$1"
}
# ⚠️ **User-Agent가 없으면 crates.io가 403을 준다 — 그리고 403은 "미게시"로 읽힌다.**
# crates.io API는 UA 없는 요청을 거절하는데(실측: UA 없음 403 / UA 있음 200 / 없는 크레이트 404),
# 아래 판정은 확인된 4xx를 "미게시"로 취급하므로 **이미 게시된 크레이트가 미게시로 보고됐다**
# (`rust … registry=exists`가 crates.io에 `keycloak-sdk 0.1.0-rc.1`이 살아 있는 동안 계속 표시됐다).
# 되돌릴 수 없는 행위 직전에 보는 도구가 반대로 말한 것이라, UA는 선택이 아니라 정확성의 일부다.
# ⚠️ 자가테스트는 curl을 스텁으로 대체해 **순수 판정 로직만** 보므로 이 부류를 구조적으로 못 잡는다.
RR_UA="kcsdk-release-readiness (+https://github.com/xzawed/KeyCloakSDK)"
# ⚠️ 시간 상한은 선택이 아니다 — 이 스크립트는 `test-release-readiness.sh`의 라이브 스모크를 통해
# **required 체크인 `doc-facts` 안에서** 실행된다. 상한 없는 curl은 레지스트리가 응답을 끌 때 그 잡을
# 잡 타임아웃까지 매달고, 룰셋 PRIMARY는 `bypass_actors: []`라 그동안 아무도 머지를 풀 수 없다.
# 호출부의 `|| true`는 종료코드만 삼킬 뿐 시간은 삼키지 못한다.
RR_TIMEOUT="--connect-timeout 5 --max-time 15"
rr_url_exists() { # <url> → exit 0=게시됨(2xx) 1=미게시(4xx/5xx, curl -f rc=22) 2=unknown(curl 부재·네트워크/타임아웃 실패)
  command -v curl >/dev/null 2>&1 || return 2
  # shellcheck disable=SC2086  # RR_TIMEOUT은 의도적으로 단어분리되는 플래그 쌍이다
  if curl $RR_TIMEOUT -sfI -A "$RR_UA" "$1" >/dev/null 2>&1; then return 0; fi
  # HEAD가 일부 레지스트리(405 등)에서 미지원일 수 있어 GET으로 재확인 — 최종 판정은 이 결과 기준.
  # ⚠️ `if curl …; then …; fi` 뒤에서 `$?`를 읽으면 안 된다 — 그건 curl이 아니라 **if 문 자체의**
  # 종료코드이고, 조건이 거짓이고 else가 없으면 POSIX는 그걸 0으로 정의한다. 그래서 예전 코드는
  # 4xx에서 rc=0을 보고 `-eq 22` 분기를 영영 타지 못했다 — **"미게시(exists)" 판정이 죽어 있었고**
  # 모든 미게시 좌표가 `unknown`으로 보고됐다(실측: 404 URL에 buggy rc=0 / fixed rc=22).
  # shellcheck disable=SC2086
  curl $RR_TIMEOUT -sf -A "$RR_UA" "$1" >/dev/null 2>&1
  rc=$?
  [ "$rc" -eq 0 ] && return 0
  [ "$rc" -eq 22 ] && return 1
  return 2
}
# ── PHP 미러 (게시 주체가 이 저장소가 아닌 유일한 언어) ──────────────────────
# ⚠️ 이 자리는 오래 「미러·Packagist 등록 상태는 **조회 API가 없어** 사람이 확인한다」고
# 적혀 있었다. **거짓이다** — 둘 다 공개 엔드포인트로 확인된다(실측 2026-08-23):
#   git ls-remote --tags https://github.com/xzawed/keycloak-sdk-php.git  → v0.2.0 존재
#   https://repo.packagist.org/p2/xzawed/keycloak-sdk.json               → source.url 이 그 미러
# 그래서 비가역 행위 직전에 사람이 눈으로 하던 확인 둘을 기계로 옮긴다. 확인 **불가**(네트워크
# 실패)와 확인된 **불일치**는 끝까지 구분한다 — 모르는 것을 안전으로 반올림하지 않는다.
RR_PHP_MIRROR="https://github.com/xzawed/keycloak-sdk-php.git"
RR_PACKAGIST_P2="https://repo.packagist.org/p2/xzawed/keycloak-sdk.json"
rr_git() { # git 을 시간 상한 안에서 부른다(rr_gh 와 같은 이유 — git 에는 타임아웃 플래그가 없다)
  if command -v timeout >/dev/null 2>&1; then
    timeout "$RR_GH_TIMEOUT" git "$@"
  else
    git "$@"
  fi
}
rr_mirror_tag() { # <version> → 0 미러에 v<version> 있음 · 1 확인됨·없음 · 2 확인불가
  command -v git >/dev/null 2>&1 || return 2
  _mt="$(rr_git ls-remote --tags "$RR_PHP_MIRROR" "refs/tags/v$1" 2>/dev/null)" || return 2
  [ -n "$_mt" ]
}
rr_packagist_source() { # → 0 Packagist 가 그 미러를 소스로 서빙 · 1 확인됨·아님 · 2 확인불가
  command -v curl >/dev/null 2>&1 || return 2
  # shellcheck disable=SC2086
  _pj="$(curl $RR_TIMEOUT -sf -A "$RR_UA" "$RR_PACKAGIST_P2" 2>/dev/null)" || return 2
  [ -n "$_pj" ] || return 2
  printf '%s' "$_pj" | grep -q "keycloak-sdk-php"
}

rr_tag_exists() { # <glob 또는 정확한 태그명> → 0 if any matching tag
  [ -n "$(git tag -l "$1" 2>/dev/null | head -1)" ]
}
# (위 둘의 줄 번호를 docs/governance/rejected.md 가 인용한다 — 새 PHP 미러 함수는 여기 아래에 둔다.)
rr_packagist_version() { # <version> → 0 Packagist 가 v<version> 을 서빙 · 1 확인됨·없음 · 2 확인불가
  command -v curl >/dev/null 2>&1 || return 2
  # shellcheck disable=SC2086
  _pj="$(curl $RR_TIMEOUT -sf -A "$RR_UA" "$RR_PACKAGIST_P2" 2>/dev/null)" || return 2
  [ -n "$_pj" ] || return 2
  # p2 본문은 버전마다 `"version":"v1.5.2"` 꼴이다(실측 2026-11-14). 모양이 바뀌면 「없음」으로 빨개져 드러난다.
  printf '%s' "$_pj" | grep -qF "\"version\":\"v$1\""
}
# 미러 확인의 기준 — **게시가 확인된 직전 버전**(`df_api_baseline php` 에서 `php-v` 를 뗀 값).
# ⚠️ `df_published_version` 이 아니다: 그 값은 **태그 전** 커밋에서 움직인다(DEPLOY.md §4 1단계). 그걸
# 기준으로 미러를 보면 php 릴리스 PR 마다 「미러에 v<새 버전> 이 없다」가 울린다(실측: #937 · #938 의
# php-mirror 잡). 기준선은 게시 확인 **뒤**(9단계)에만 움직이므로 미러에 반드시 있어야 하는 값이다.
rr_php_last_published() { _b="$(df_api_baseline php)"; printf '%s' "${_b#php-v}"; }

# 순수 판정(단위테스트 대상): secrets∈{set,unset,na} registry∈{published,exists(미게시),unknown} tag∈{none,present}
# <secrets> <registry> <tag> [version]
#
# ⚠️ **단락 둘은 "첫 게시인가?"를 묻는다 — 아홉 전부 게시된 뒤로는 둘 다 영구 참이다.**
# `tag`는 예전에 글롭(`py-v*`)이라 태그가 하나라도 있으면 present였고, `registry`는 좌표
# 단위라 그 좌표에 무엇이든 올라가 있으면 published였다. 그래서 0.1.0 게시 직후부터 이
# 함수는 **아홉 언어 모두에서 첫 줄에서 반환**했고, 시크릿 판정(설정필요/저장소측 OK)에
# 영영 도달하지 못했다 — 릴리스 직전에 보라고 만든 도구가 0.2.0에서 아무것도 말해주지 않는다.
#
# 그래서 `version`을 받는다. 버전이 주어지면:
#   - `tag`는 그 버전의 **정확한 태그**만 본다(글롭 아님) → "이미 태그됨"이 진짜 신호가 된다
#   - `registry` 단락은 **건너뛴다** — 이미 있는 좌표에 새 버전을 올리는 것이 정상이므로
#     "이미 게시됨"은 정보가 아니다(레지스트리 상태는 출력 컬럼으로 계속 보인다)
# 버전이 없으면 예전 동작 그대로다(= "이 언어를 처음 게시하는가?" 모드).
rr_verdict() {
  if [ "$3" = present ]; then echo "ℹ️ 태그 이미 존재"; return; fi
  if [ -z "${4:-}" ] && [ "$2" = published ]; then echo "ℹ️ 이미 게시됨"; return; fi
  case "$1" in
    unset) echo "⚠️ 설정필요: 시크릿" ;;
    # ⚠️ "준비완료"가 아니라 "저장소측 OK"다. 이 스크립트는 시크릿 **이름**·공개 레지스트리 URL·
    # 로컬 태그만 본다 — 토큰 뒤의 **레지스트리 계정 상태**는 볼 수 없다. 예전 문구(`✅ 준비완료`)를
    # 믿고 rust 태그를 밀었다가 게이트를 다 통과한 뒤 crates.io가 400으로 거부한 적이 있다
    # ("A verified email address is required to publish"). 아무것도 게시되지 않았지만 태그는 소모됐다.
    *) echo "✅ 저장소측 OK" ;;   # set 또는 na(OIDC/none)
  esac
}

rr_secrets_state() { # <lang> → set|unset|na
  s="$(df_secrets "$1")"
  [ -z "$s" ] && { echo na; return; }
  for name in $s; do rr_secret_set "$name" || { echo unset; return; }; done
  echo set
}

rr_registry_state() { # <lang> → published|exists|unknown  (exists = 확인됨·미게시)
  url="$(df_check_url "$1")"
  # ⚠️ 조회 URL이 없다는 것은 "미게시"가 아니라 **확인하지 않았다**이다. 예전에는 여기서
  # exists(=확인됨·미게시)를 냈는데, 그건 한 번도 조회하지 않은 좌표에 대해 판정을 지어내는
  # 것이라 go가 실제로 게시된 뒤에도 계속 미게시로 보고했다. 되돌릴 수 없는 행위 직전에 보는
  # 도구에서 "모른다"를 "안전하다"로 반올림하지 않는다(crates.io 403을 미게시로 읽은 것과 같은 부류).
  # 지금은 아홉 전부 URL이 있어 이 분기는 새 언어를 추가하고 df_check_url을 빠뜨렸을 때만 열린다.
  [ -z "$url" ] && { echo unknown; return; }
  if rr_url_exists "$url"; then
    echo published
  else
    # curl 부재/네트워크·타임아웃 실패(rc≠22)면 unknown, 확인된 4xx/5xx(rc=22)면 exists(미게시)
    rc=$?
    if [ "$rc" -eq 1 ]; then echo exists; else echo unknown; fi
  fi
}

rr_row() { # <lang>
  L="$1"
  sec="$(rr_secrets_state "$L")"
  reg="$(rr_registry_state "$L")"
  # RR_VERSION이 있으면 **그 버전의 정확한 태그**만, 없으면 예전처럼 글롭("아무 태그나").
  if [ -n "${RR_VERSION:-}" ]; then
    tagpat="$(printf "$(df_tag "$L")" "$RR_VERSION")"
  else
    tagpat="$(printf "$(df_tag "$L")" '*')"
  fi
  if rr_tag_exists "$tagpat"; then tag=present; else tag=none; fi
  verdict="$(rr_verdict "$sec" "$reg" "$tag" "${RR_VERSION:-}")"
  # 스펙§4: 시크릿 상태만으로는 "준비완료"라 부를 수 없는 auth 모델이 있다 — 남은 사람 작업이
  # API로 확인 불가한 경우다. auth 값별 case로 두어 새 auth 값이 생기면 여기에 추가하게 한다
  # (이미 게시됨/태그존재 판정이 우선하면 그대로 둔다).
  if [ "$verdict" = "✅ 저장소측 OK" ]; then
    case "$(df_auth "$L")" in
      # OIDC(python/node/ruby/rust/dotnet): secrets=na라도 Trusted Publisher 정책(첫 게시 전에는 pending-publisher)은
      # 조회 API가 없고 미등록이면 배포가 실패한다. NuGet 의 새 정책은 「7 일 임시 활성」일 수 있어 그 안에 게시가 없으면
      # 비활성이 된다(learn.microsoft.com/nuget/nuget-org/trusted-publishing) — 상태는 nuget.org 정책 페이지에만 있다.
      OIDC) verdict="ℹ️ 수동 확인: Trusted Publisher 정책(pending-publisher)"
        if [ "$L" = dotnet ]; then verdict="$verdict · NuGet 정책이 「임시 활성」이면 7일 안에 게시가 없을 때 비활성"; fi ;;
        # split-token(php): PHP_SPLIT_TOKEN이 있어도 실제 게시 주체는 이 저장소가 아니라 미러
        # xzawed/keycloak-sdk-php다(DEPLOY.md §2-D). 그 미러와 Packagist는 **공개 엔드포인트라
        # 확인된다** — 위 rr_mirror_tag·rr_packagist_source 참조. 확인 불가일 때만 사람에게 넘긴다.
        # ⚠️ **태그 전 점검이라 질문이 둘이다.** 예전에는 미러에서 v<새 버전> 을 찾았다 — 태그 전이라
        # 정상 상태가 늘 「split 실패」였고, 미러에 이미 있는 번 버전(split 의 태그 push 가 일부러
        # 실패한다 — main 은 그 전에 force-push 된다)이 ✅ 였다(실측 2026-11-14 `--version 1.5.3 php`).
        #   (a) 경로가 살아 있는가 — 직전 게시본(rr_php_last_published)이 미러에 있고 Packagist 가 미러를 서빙
        #   (b) 이 버전이 비어 있는가 — v<RR_VERSION> 이 미러에 **없다**
        # 게시 **뒤** 확인(새 태그가 갔는가 · Packagist 가 집어 갔는가)은 `check-php-mirror.sh <버전>` 의 몫이다.
        # 판정 순서는 확인된 위험 → 확인 불가 → 초록이다. 확인된 위험을 다른 프로브의 조회 실패로 덮지 않는다.
        split-token)
          _bv="$(rr_php_last_published)"
          # ⚠️ `set -e` 아래서 함수를 맨 문장으로 부르면 비영 반환이 스크립트를 죽인다
          # (실측: 미태그 버전으로 돌렸더니 행이 아예 안 찍혔다). 조건 문맥에서 부른다 —
          # rr_registry_state 가 rr_url_exists 에 쓰는 것과 같은 관용구다.
          if [ -z "$_bv" ]; then _brc=2; elif rr_mirror_tag "$_bv"; then _brc=0; else _brc=$?; fi
          _nrc=1
          if [ -n "${RR_VERSION:-}" ]; then
            if rr_mirror_tag "$RR_VERSION"; then _nrc=0; else _nrc=$?; fi
          fi
          if rr_packagist_source; then _prc=0; else _prc=$?; fi
          if [ "$_nrc" -eq 0 ]; then
            verdict="⚠️ 미러에 v$RR_VERSION 태그가 이미 있다 — split의 태그 push가 실패한다(번 버전)"
          elif [ "$_brc" -eq 1 ]; then
            verdict="⚠️ 미러에 직전 게시본 v$_bv 태그가 없다 — 미러가 우리가 아는 상태가 아니다"
          elif [ "$_prc" -eq 1 ]; then
            verdict="⚠️ Packagist가 이 미러를 소스로 서빙하지 않는다 — 등록 확인"
          elif [ "$_brc" -ne 0 ] || [ "$_nrc" -ne 1 ] || [ "$_prc" -ne 0 ]; then
            verdict="ℹ️ 수동 확인: 미러·Packagist 조회 실패(네트워크) — 눈으로 확인할 것"
          else
            verdict="✅ 미러 v$_bv + Packagist 소스 확인됨${RR_VERSION:+ · v$RR_VERSION 태그는 아직 없다}"
          fi ;;
      # maven-gpg(java/kotlin): 시크릿 4종이 다 있어도 네임스페이스 검증·GPG 공개키의 키서버 배포는
      # 조회 API가 없고, 게다가 워크플로는 Portal **스테이징까지만** 한다 — 공개는 사람이 누른다.
      maven-gpg) verdict="ℹ️ 수동 확인: 네임스페이스 검증·GPG 키서버 배포·Portal 수동 Publish" ;;
      # none(go): 계정도 시크릿도 없다 — 태그가 곧 게시라 저장소측 확인이 실제로 전부다.
    esac
  fi
  # auth 폭 11 = 가장 긴 값 "split-token" 기준(좁히면 php 행만 컬럼이 밀린다).
  printf '%-8s auth=%-11s secrets=%-6s registry=%-10s tag=%-8s %s\n' "$L" "$(df_auth "$L")" "$sec" "$reg" "$tag" "$verdict"
}

rr_main() {
  # --version <X.Y.Z>: 이 버전을 밀 준비가 됐는가를 묻는다(권장). 생략하면 "첫 게시인가?" 모드.
  RR_VERSION=""
  while [ "$#" -gt 0 ]; do
    case "$1" in
      --version=*) RR_VERSION="${1#--version=}"; shift ;;
      --version)
        [ "$#" -ge 2 ] || { echo "--version에는 값이 필요하다" >&2; return 2; }
        RR_VERSION="$2"; shift 2 ;;
      *) break ;;
    esac
  done
  # ⚠️ 오타를 조용히 통과시키지 않는다 — `0.2.O`(letter O)는 어떤 태그와도 안 맞아 tag=none이 되고
  # 그러면 이 도구가 "저장소측 OK"라고 말한다. 비가역 행위 직전에 보는 도구라 그건 최악의 오답이다.
  # 표기는 언어마다 다르므로(PEP 440 / RubyGems / Maven / SemVer) 아무 언어의 정규식에도 안 맞으면 거부한다.
  if [ -n "$RR_VERSION" ]; then
    _ok=0
    for _l in $DEPLOY_LANGS; do
      if printf '%s\n' "$RR_VERSION" | grep -qE "$(df_version_re "$_l")"; then _ok=1; break; fi
    done
    [ "$_ok" -eq 1 ] || { echo "error: '$RR_VERSION' is not a valid version for any language" >&2; return 2; }
  fi
  langs="$*"; [ -z "$langs" ] && langs="$DEPLOY_LANGS"
  command -v gh   >/dev/null 2>&1 || echo "ℹ️ gh 미설치/미인증 — 시크릿 필요 언어는 'unset'(⚠️ 설정필요)로 표시됨" >&2
  command -v curl >/dev/null 2>&1 || echo "ℹ️ curl 미설치 — registry는 'unknown'으로 표시" >&2
  for L in $langs; do
    if df_known "$L"; then rr_row "$L"; else echo "?? unknown lang: $L" >&2; fi
  done
}

# --lib: 함수만 로드(테스트용). 그 외: main 실행.
#
# ⚠️ 소싱하는 쪽은 반드시 **소싱 전에** 위치인자를 설정해야 한다 — 인자를 dot에 직접 넘기면 안 된다:
#     set -- --lib
#     . "$SH"
# POSIX의 `.`(dot)은 파일명 외의 인자를 정의하지 않는다. bash는 호의로 위치인자를 설정하지만
# **dash는 조용히 무시한다**. 우분투 러너의 `/bin/sh`가 dash라, `. "$SH" --lib`로 쓰면 CI에서만
# `$1`이 비어 rr_main이 실행된다 — 그리고 rr_main은 0으로 끝나므로 테스트가 죽지도 않고
# **매 CI마다 아홉 레지스트리를 실제로 조회해 왔다**(이 저장소가 두 번 데인 "환경 의존 테스트"의
# 세 번째 사례). release-request.sh도 같은 가드를 쓴다 — 넷(스크립트 2·테스트 2)이 같은 방식이어야 한다.
[ "${1:-}" = "--lib" ] || rr_main "$@"
