#!/usr/bin/env sh
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
. "$DIR/../lib/deploy-facts.sh"

# 9개 언어 존재·순서 — 순서축은 "쉬운 인증"이 아니라 **복구가능성**이다(yank 가능 → Central Portal
# 2단계 게이트 → 프록시 캐시 후 불변인 go → 미러 저장소 신설이 선행되는 php).
assert_eq "python dotnet ruby node rust java kotlin go php" "$DEPLOY_LANGS" "DEPLOY_LANGS 순서(복구가능성)"
assert_ok df_known python; assert_fails df_known perl
# 태그 포맷(버전 주입)
assert_eq "py-v0.1.0" "$(printf "$(df_tag python)" 0.1.0)" "python 태그"
assert_eq "go/v0.1.0" "$(printf "$(df_tag go)" 0.1.0)" "go 태그"
assert_eq "v0.1.0" "$(printf "$(df_tag java)" 0.1.0)" "java 태그"
assert_eq "kotlin-v0.1.0" "$(printf "$(df_tag kotlin)" 0.1.0)" "kotlin 태그"
# 시크릿(정확 이름·개수)
assert_eq "MAVEN_GPG_PRIVATE_KEY MAVEN_GPG_PASSPHRASE CENTRAL_TOKEN_USER CENTRAL_TOKEN_PW" "$(df_secrets java)" "java 시크릿"
assert_eq "MAVEN_CENTRAL_USERNAME MAVEN_CENTRAL_PASSWORD SIGNING_IN_MEMORY_KEY SIGNING_IN_MEMORY_KEY_PASSWORD" "$(df_secrets kotlin)" "kotlin 시크릿"
# dotnet · rust 는 Trusted Publishing(OIDC)이라 저장 시크릿이 없다 — 물결 9 에서 만료된 둘(release-secret-expiry-unwatched).
assert_eq "" "$(df_secrets dotnet)" "dotnet 시크릿 없음(Trusted Publishing)"
assert_eq "" "$(df_secrets rust)" "rust 시크릿 없음(Trusted Publishing)"
# php는 subtree split 미러 push에 write 토큰이 필요하다 — 예전처럼 시크릿 0개가 아니다.
# (0개면 rr_verdict가 "✅ 준비완료"로 오탐한다 — 미러/토큰 미설정 상태에서 false green.)
assert_eq "PHP_SPLIT_TOKEN" "$(df_secrets php)" "php 시크릿"
assert_eq "" "$(df_secrets python)" "python 시크릿 없음"
assert_eq "" "$(df_secrets go)" "go 시크릿 없음"
# auth 모델
assert_eq "none" "$(df_auth go)" "go auth"
# php는 webhook이 아니다 — Packagist는 이 모노레포를 추적할 수 없어(루트 composer.json 부재)
# php/ 하위트리를 미러 저장소로 split-push하는 것이 유일한 게시 경로다.
assert_eq "split-token" "$(df_auth php)" "php auth(split-token)"
assert_eq "OIDC" "$(df_auth rust)" "rust auth(Trusted Publishing)"
assert_eq "OIDC" "$(df_auth dotnet)" "dotnet auth(Trusted Publishing)"
assert_eq "OIDC" "$(df_auth python)" "python auth"
assert_eq "maven-gpg" "$(df_auth java)" "java auth"
# 설치 좌표(go는 버전 주입)
assert_eq "go get github.com/xzawed/KeyCloakSDK/go@v0.1.0" "$(printf "$(df_install go)" 0.1.0)" "go 설치"
assert_eq "pip install keycloak-sdk" "$(df_install python)" "python 설치"
# 워크플로 힌트(Task 2 소비 예정)
assert_eq "python-release.yml" "$(df_workflow_hint python)" "python 워크플로 힌트"
assert_eq "" "$(df_workflow_hint go)" "go 워크플로 힌트 없음"
# OIDC 다섯은 모두 정책에 적을 워크플로 파일명이 있어야 한다 — 비면 release-trigger 의 안내가 `workflow=` 빈칸으로 나간다.
for _wh in python node ruby rust dotnet; do
  assert_eq "$_wh-release.yml" "$(df_workflow_hint "$_wh")" "$_wh 워크플로 힌트(OIDC 정책의 워크플로 파일명)"
done
# 프리릴리스 판정
assert_ok   df_is_prerelease 0.1.0rc1
assert_fails df_is_prerelease 0.1.0
# ⚠️ dash 전용 회귀(bash에서는 재현되지 않는다): 판정이 `echo "$1" | grep`이면 dash의 echo가
# `\c`를 이스케이프로 확장해 '0.1.0\c-rc.1'을 '0.1.0'으로 잘라내고 **프리릴리스를 정식
# 릴리스로 오판**한다(RC가 저장소의 Latest release로 걸리는 사고와 같은 경로). 단따옴표는
# 모든 POSIX 셸에서 백슬래시를 리터럴로 보존하므로 여기서 node가 필요하지 않다.
assert_ok df_is_prerelease '0.1.0\c-rc.1'
assert_ok df_is_prerelease '0.1.0\n0.1.0'

# 버전범프 모드 — 산문(df_versionbump)이 아니라 기계가독 값으로 분류한다.
# 이 분류가 틀리면 dispatch-release.yml의 매니페스트 대조가 자동범프 언어를 영구 차단한다
# (java는 POM이 설계대로 `-SNAPSHOT`이라 어떤 버전으로도 대조를 통과할 수 없었다).
for L in go php dotnet java; do assert_eq "auto" "$(df_bump_mode "$L")" "$L: 자동범프(태그가 버전 SSOT)"; done
for L in rust python node ruby kotlin; do assert_eq "manual" "$(df_bump_mode "$L")" "$L: 수동범프(매니페스트 대조 대상)"; done
# 빈 값은 "대조 안 함"으로 조용히 흡수되므로 아홉이 빠짐없이 분류되는지 개수로 못박는다
# (DEPLOY.md §1의 "Automatic (4) / Manual (5)"와 같은 사실이다).
assert_eq "4" "$(for L in $DEPLOY_LANGS; do df_bump_mode "$L"; done | grep -c '^auto$')" "자동범프 4개"
assert_eq "5" "$(for L in $DEPLOY_LANGS; do df_bump_mode "$L"; done | grep -c '^manual$')" "수동범프 5개"

# 모든 언어가 전 필드에 비어있지 않은 값을 반환하는지(check_url 제외 — go는 특수)
for L in $DEPLOY_LANGS; do
  for F in registry auth tag versionbump bump_mode dryrun install coordinate; do
    v="$(df_$F "$L")"; assert_ok test -n "$v"
  done
done

# ---- DF_PUBLISHED(게시 현황 SSOT) ----
# ⚠️ **오타 하나가 SSOT를 조용히 망가뜨린다.** `DF_PUBLISHED="… rusty"`로 써도 개수 기반
# 어서션은 전부 통과하는데(토큰 4개는 그대로다), `df_is_published rust`는 거짓이 되고
# `df_unpublished`는 rust를 미게시로 흘린다 — 모든 소비자가 틀린 답을 받으면서 CI는 초록이다.
# 그래서 멤버십부터 검사한다.
for L in $DF_PUBLISHED; do
  assert_ok df_known "$L"
done
assert_ok df_is_published php   # 게시는 단방향이라 이 어서션은 영원히 참이다
assert_fails df_is_published perl   # 언어가 아닌 토큰
# ⚠️ **미게시 언어를 이름으로 못박지 말 것.** 여기 한때 `assert_fails df_is_published ruby`가
# 있었고, ruby를 게시하는 날 그 줄이 **낡은 사실을 강제하는 쪽으로 뒤집혔다**(문서를 진실에
# 맞추면 테스트가 빨개지는 상태) — `test-deploy-md.sh` 상단이 기록한 "zero tags" 실패와 같은
# 부류다. 검사하려는 것은 "알려진 언어인데 미게시면 false"라는 **접근자의 동작**이지 특정
# 언어가 아니므로, 대상을 SSOT에서 뽑는다.
# ⚠️ **2026-08-17: 이 검사의 대상이 사라졌다.** 예전 판은 `df_unpublished`의 첫 원소를 실제
# 대상으로 삼았는데, 아홉 전부 게시되면서 그 목록이 비어 `test -n`·`df_known`이 빈 문자열로
# 2건 실패했다(go 게시 실측). 대상이 저장소의 **게시 상태**에 묶여 있던 것이 문제다 —
# 검사하려는 것은 "알려진 언어인데 미게시면 false"라는 **접근자의 동작**이지 특정 시점의
# 게시 현황이 아니다. 그래서 대상을 **합성**한다: 서브셸에서 `DF_PUBLISHED`를 한 언어만큼
# 좁혀 그 상황을 만들고 접근자가 어떻게 답하는지 직접 본다. 이 형태는 게시 상태와 무관하게
# 성립하므로 열 번째 언어가 와도, 전부 게시돼도 다시 낡지 않는다.
# ⚠️ 서브셸 안에서 대입해야 한다 — 현재 셸에서 `DF_PUBLISHED`를 건드리면 이 파일의 나머지
# 어서션이 전부 가짜 SSOT를 보게 된다.
_pub_with()   { ( DF_PUBLISHED="$1"; df_is_published "$2" ); }   # $1=가상 SSOT $2=언어
_unpub_with() { ( DF_PUBLISHED="$1"; df_unpublished ); }
_synth_lang="$(printf '%s\n' $DEPLOY_LANGS | head -n1)"
_synth_pub=""
for L in $DEPLOY_LANGS; do
  [ "$L" = "$_synth_lang" ] || _synth_pub="$_synth_pub $L"
done
assert_ok test -n "$_synth_lang"
assert_ok df_known "$_synth_lang"
# 양방향: 같은 언어가 가상 SSOT에서는 미게시, 실제 SSOT에서는 게시로 답해야 한다.
assert_fails _pub_with "$_synth_pub"    "$_synth_lang"
assert_ok    _pub_with "$DF_PUBLISHED"  "$_synth_lang"
# 그리고 `df_unpublished`가 정확히 그 언어만 흘려야 한다(`printf '%s '`라 후행 공백이 붙는다).
assert_eq "$_synth_lang " "$(_unpub_with "$_synth_pub")" \
  "가상 SSOT에서 df_unpublished 가 제외한 언어만 흘리지 않는다"
# df_unpublished = DEPLOY_LANGS − DF_PUBLISHED (원소·개수 둘 다)
unp="$(df_unpublished)"
for L in $DEPLOY_LANGS; do
  if df_is_published "$L"; then
    assert_fails test "${unp#*"$L"}" != "$unp"   # 게시된 언어는 미게시 목록에 없어야 한다
  else
    assert_ok test "${unp#*"$L"}" != "$unp"
  fi
done
n_all=0; for L in $DEPLOY_LANGS; do n_all=$((n_all + 1)); done
n_pub=0; for L in $DF_PUBLISHED; do n_pub=$((n_pub + 1)); done
n_unp=0; for L in $unp; do n_unp=$((n_unp + 1)); done
assert_eq "$((n_all - n_pub))" "$n_unp" "df_unpublished 개수 = 전체 − 게시"
# df_published_version ↔ DF_PUBLISHED 자기정합성.
#
# ⚠️ **양방향이라야 의미가 있다.** "게시된 언어는 버전이 있다"만 검사하면 미게시 언어에 버전을
# 남겨둔 채 `DF_PUBLISHED`에서만 빼는 절반짜리 되돌리기를 통과시키고, 그 반대만 검사하면 새
# 언어가 게시될 때 빈 값을 통과시킨다. 두 방향을 함께 걸면 SSOT 한 줄을 옮길 때 둘이 같이 움직인다.
# 그리고 값은 그 언어의 표기 규칙(`df_version_re`)을 만족해야 한다 — 표기가 레지스트리마다
# 다르고(PEP 440·RubyGems 점·Maven 대문자 RC·SemVer) 틀리면 태그↔매니페스트 가드가 막는다.
# ⚠️ `assert_ok`는 인자를 **명령으로 실행**한다 — 메시지를 덧붙이면 그게 `test`의 피연산자가 되어
# 어서션이 문법오류로 실패한다(여기서 실제로 겪었다). 메시지를 남기려면 `assert_eq`를 쓴다.
# 판정기 — <언어> <버전>. 게시 여부는 DF_PUBLISHED(df_is_published)가 정한다. 아래 음성 대조가 같은 함수를 태운다.
_pv_check() {
  if df_is_published "$1"; then
    assert_eq "nonempty" "$([ -n "$2" ] && echo nonempty || echo empty)" \
      "$1 은 게시됐는데 df_published_version 이 비어 있다"
    assert_eq "match" "$(printf '%s' "$2" | grep -qE "$(df_version_re "$1")" && echo match || echo nomatch)" \
      "$1 의 게시 버전 [$2] 이 그 언어의 표기 규칙에 맞지 않는다"
  else
    assert_eq "" "$2" "$1 은 미게시인데 df_published_version 이 값을 갖는다"
  fi
}
for L in $DEPLOY_LANGS; do
  _pv_check "$L" "$(df_published_version "$L")"
done
# 음성 대조 — 판정기가 세 갈래에서 실제로 운다. 아홉 전부 게시라 미게시 갈래는 살아 있는 검사에서 한 번도 안 돈다
# (실측 2026-11-14 SILENT) — 위 합성 SSOT(`_synth_pub`)로 그 갈래를 태운다. 실패 단언은 되감고 「늘었는가」만 남긴다.
_pv_cries() { # <설명> <언어> <버전> [가상 DF_PUBLISHED] — _pv_check 가 실패를 하나 이상 내야 한다
  _pv_saved="$DF_PUBLISHED"; [ "$#" -ge 4 ] && DF_PUBLISHED="$4"
  _a_save
  _pv_check "$2" "$3" 2>/dev/null
  _pv_grew=1; [ "$_A_FAIL" -gt "$_A_SAVE_F" ] && _pv_grew=0
  _a_restore
  DF_PUBLISHED="$_pv_saved"
  assert_eq "ok" "$(ok_if "$_pv_grew" DID-NOT-FAIL)" "[음성대조] _pv_check 가 $1 을 통과시켰다"
}
_pv_cries "게시 언어의 빈 버전" "$_synth_lang" "" "$DEPLOY_LANGS"
_pv_cries "표기 규칙 위반(PEP 440 에 하이픈 RC)" python "1.0.0-rc.1" "$DEPLOY_LANGS"
_pv_cries "미게시 언어의 버전 값" "$_synth_lang" "1.0.7" "$_synth_pub"
# 대조 — 미게시 갈래가 빈 값은 통과시킨다(늘 우는 판정기가 아니다).
_a_save; _pv_saved="$DF_PUBLISHED"; DF_PUBLISHED="$_synth_pub"
_pv_check "$_synth_lang" "" 2>/dev/null
_pv_quiet=1; [ "$_A_FAIL" -eq "$_A_SAVE_F" ] && _pv_quiet=0
DF_PUBLISHED="$_pv_saved"; _a_restore
assert_eq "ok" "$(ok_if "$_pv_quiet" CRIED)" "[대조] 미게시 언어의 빈 버전을 _pv_check 가 실패로 본다 — 오탐"

# ⚠️ 호출자의 루프 변수를 밟지 않아야 한다(POSIX sh에 이식 가능한 `local`이 없다).
# 이 대조군이 없으면 함수가 `_l` 같은 흔한 이름을 쓰다가 호출자 이터레이터를 덮어써도 모른다.
_l="sentinel"; df_unpublished > /dev/null; assert_eq "sentinel" "$_l" "df_unpublished 가 호출자의 _l 을 밟았다"

# ---- df_api_baseline ↔ 일곱 사본 ----
#
# 공개 API 게이트의 기준선은 일곱 파일에 리터럴로 박혀 있었고 **그것을 보는 자리가 없었다**.
# 안 올리면 각 `<lang>/README.md` 와 `SECURITY.md` 의 「직전 게시본과 대조한다」가 거짓이 되고,
# 게이트는 옛 좌표와 비교하며 **조용히 통과**한다.
#
# ⚠️ **`df_published_version` 과 같다고 단언하지 않는다.** 둘은 반대 일정으로 움직인다 —
# SSOT/배너는 태그 **전**(DEPLOY.md §4 step 1), 기준선은 게시 **후**(step 9). 순진한 등식은
# 릴리스 준비 커밋마다 빨개진다. 여기서 보는 것은 **선언 ↔ 사본의 일치**뿐이다.
_ab_root="$(cd "$DIR/../.." && pwd)"
_ab_seen=0
for _ab in $DEPLOY_LANGS; do
  case "$_ab" in
    java)   _ab_got="$(grep -oE '<japicmp\.baseline>[^<]*' "$_ab_root/java/pom.xml" | sed 's/.*>//')" ;;
    kotlin) _ab_got="$(grep -oE "BASELINE: '[^']*'" "$_ab_root/.github/workflows/kotlin-ci.yml" | sed "s/.*'\\(.*\\)'/\\1/")" ;;
    node)   _ab_got="$(grep -oE "BASELINE: '[^']*'" "$_ab_root/.github/workflows/node-ci.yml"   | sed "s/.*'\\(.*\\)'/\\1/")" ;;
    ruby)   _ab_got="$(grep -oE "BASELINE: '[^']*'" "$_ab_root/.github/workflows/ruby-ci.yml"   | sed "s/.*'\\(.*\\)'/\\1/")" ;;
    python) _ab_got="$(grep -oE -- '--against [A-Za-z0-9.-]*' "$_ab_root/.github/workflows/python-ci.yml" | sed 's/--against //')" ;;
    # php: 기준선은 `php-v` 태그다 — 같은 파일의 `git archive HEAD:php`(dist-archive 잡)는 기준선이 아니다(묶음 w).
    php)    _ab_got="$(grep -oE 'git archive php-v[A-Za-z0-9.-]*'  "$_ab_root/.github/workflows/php-ci.yml"    | sed 's/git archive //')" ;;
    dotnet) _ab_got="$(grep -oE '<PackageValidationBaselineVersion>[^<]*' "$_ab_root/dotnet/src/Xzawed.Keycloak.Sdk/Xzawed.Keycloak.Sdk.csproj" | sed 's/.*>//')" ;;
    *)      _ab_got="" ;;   # rust·go — 자리 없음
  esac
  _ab_want="$(df_api_baseline "$_ab")"
  [ -n "$_ab_want" ] && _ab_seen=$((_ab_seen + 1))
  assert_eq "$_ab_want" "$_ab_got" \
    "$_ab 의 API 게이트 기준선이 df_api_baseline 선언과 다르다 — 게이트가 옛 좌표와 비교하며 조용히 통과한다"
done
# ⚠️ 공허성 — 추출이 전부 빈 문자열이면 위 루프가 ""=="" 로 조용히 통과한다.
assert_eq "7" "$_ab_seen" "df_api_baseline 이 선언한 자리가 정확히 일곱이어야 한다(rust·go 는 자리 없음)"

# ---- Central 수동 게시 스위치 두 자리 ----
#
# Maven Central 은 게시 후 철회 수단이 **전혀 없다**(DEPLOY.md §6 — 다른 여덟 레지스트리와
# 다른 유일한 자리다). 두 JVM 레인의 회복 지점은 「Portal 스테이징에서 사람이 Publish 를
# 누르기 전」 하나뿐이고, 그 성질을 소유하는 것이 이 두 스위치다:
#
#     java/pom.xml             <autoPublish>false</autoPublish>
#     kotlin/build.gradle.kts  publishToMavenCentral(automaticRelease = false)
#
# ⚠️ 두 파일의 주석이 **「기본값 상속에 기대면 안 된다」고 이미 적어 놓았는데 그것을 보는
# 자리가 없었다** — 변이 실측: 둘을 `true` 로 뒤집어도 가드 23/23 과 check-docs 가 전부 통과했다.
# 값을 뒤집는 변이는 리뷰에서 한 글자로 보이고, 그 대가는 되돌릴 수 없는 게시다.
#
# 기대값을 리터럴 `false` 로 박는 것이 맞다 — 이것은 버전처럼 움직이는 값이 아니라 **정책**이고,
# 바꾸려면 사람이 이 어서션을 함께 지워야 한다(그게 목적이다).
# 판정기 둘 — <파일> → ok | 읽은 값(없으면 없음). 아래 음성 대조가 같은 함수를 먹인다.
# ⚠️ **모든 자리를 읽는다**(서로 다른 값을 정렬해 한 줄로) — 첫 자리만 읽으면 뒤에 붙은 true 가 숨는다.
_cp_java_check() {
  _cpj="$(grep -oE '<autoPublish>[^<]*' "$1" | sed 's/.*>//' | sort -u | tr '\n' ' ' | sed 's/ $//')"
  [ "${_cpj:-없음}" = "false" ] && echo ok || echo "${_cpj:-없음}"
}
_cp_kt_check() {
  _cpk="$(grep -oE 'publishToMavenCentral\(automaticRelease *= *[A-Za-z]+' "$1" | sed 's/.*= *//' | sort -u | tr '\n' ' ' | sed 's/ $//')"
  [ "${_cpk:-없음}" = "false" ] && echo ok || echo "${_cpk:-없음}"
}
assert_eq "ok" "$(_cp_java_check "$_ab_root/java/pom.xml")" \
  "java/pom.xml 의 <autoPublish> 가 false 가 아니다 — Central 은 게시 후 철회가 없고 사람의 Publish 클릭이 유일한 회복 지점이다"
assert_eq "ok" "$(_cp_kt_check "$_ab_root/kotlin/build.gradle.kts")" \
  "kotlin/build.gradle.kts 의 automaticRelease 가 false 가 아니다 — 위와 같은 이유(자매 레인이라 함께 무너진다)"
# 음성 대조 — 두 번째 자리의 true 를 짚는다. 첫 자리만 읽으면 프로파일 · 조건 분기에 붙은 true 가 숨는다
# (실측 2026-11-14 SILENT). 같은 값이 둘이면 통과한다(오탐 대조).
_cp_fx="$(mktemp -d)"
printf '%s\n' '<autoPublish>false</autoPublish>' '<profile>' '  <autoPublish>true</autoPublish>' '</profile>' > "$_cp_fx/pom.xml"
printf '%s\n' 'publishToMavenCentral(automaticRelease = false)' 'if (ci) { publishToMavenCentral(automaticRelease = true) }' > "$_cp_fx/build.gradle.kts"
printf '%s\n' '<autoPublish>false</autoPublish>' '<autoPublish>false</autoPublish>' > "$_cp_fx/pom-twice.xml"
assert_eq "false true" "$(_cp_java_check "$_cp_fx/pom.xml")" \
  "[음성대조] 두 번째 <autoPublish>true 를 _cp_java_check 가 놓친다 — 첫 자리만 읽는다"
assert_eq "false true" "$(_cp_kt_check "$_cp_fx/build.gradle.kts")" \
  "[음성대조] 두 번째 automaticRelease = true 를 _cp_kt_check 가 놓친다 — 첫 자리만 읽는다"
assert_eq "ok" "$(_cp_java_check "$_cp_fx/pom-twice.xml")" "[대조] false 가 두 자리면 통과해야 한다 — 오탐"
rm -rf "$_cp_fx"

# ---- examples 모듈을 Central 번들에서 빼는 유일한 자리 ----
#
# `keycloak-sdk-examples` 는 소비자 좌표가 아닌데 `0.1.0-RC1`·`0.1.0` 이 실제로 repo1 에 올라갔다
# (#357 — 모듈 쪽 `maven.deploy.skip` 은 이 플러그인의 속성이 아니라 **무효**였고, 게시된 pom 안에
# 그 무효한 속성이 그대로 들어 있었다). Central 은 철회 수단이 없으므로 그 좌표는 영구다.
# 지금 그것을 막는 것은 부모 POM 의 `<excludeArtifact>` **한 줄**뿐인데 보는 자리가 0 이었다.
#
# ⚠️ 리터럴로 박지 않는다 — 위험은 「지운다」보다 **「examples 를 개명한다」** 다. 플러그인은
# `excludeArtifacts.contains(artifact.getArtifactId())` 로 **맨 artifactId** 를 매칭하므로
# (`PublishMojo.java:374,409`), 모듈 이름이 바뀌면 제외가 조용히 안 걸리고 다음 릴리스에서
# examples 가 다시 Central 로 간다. 그래서 기대값을 examples POM 에서 **파생**한다.
_ex_pom="$_ab_root/java/keycloak-sdk-examples/pom.xml"
# ⚠️ 첫 `<artifactId>` 는 `<parent>` 의 것이다 — `</parent>` 뒤부터 읽는다.
_ex_id="$(sed -n '/<\/parent>/,$p' "$_ex_pom" 2>/dev/null | grep -oE '<artifactId>[^<]*' | head -1 | sed 's/.*>//')"
_ex_excl="$(grep -oE '<excludeArtifact>[^<]*' "$_ab_root/java/pom.xml" | sed 's/.*>//' | head -1)"
# ⚠️ 공허성 대조군은 **비었는가**만 본다 — 여기에 이름을 리터럴로 박으면 「모듈을 개명하고
# 제외도 함께 고친」 정상 변경까지 막는다(첫 구현이 그랬고 변이검증에서 발현했다).
# 이 가드가 겨누는 것은 이름이 아니라 **둘이 갈리는 것**이다.
assert_eq "nonempty" "$([ -n "$_ex_id" ] && echo nonempty || echo empty)" \
  "examples 모듈의 artifactId 를 읽지 못했다 — 추출이 비면 아래 대조가 공허해진다"
assert_eq "${_ex_id:-없음}" "${_ex_excl:-없음}" \
  "java/pom.xml 의 <excludeArtifact> 가 examples 모듈의 artifactId 와 다르다 — 제외가 매치되지 않아 examples 가 Central 에 게시된다(철회 불가)"

# ⚠️ `#372` 가 기각 레지스트리에 적은 되살릴 조건을 **기계로** 건다: examples 모듈에
# `<skipPublishing>` 을 거는 안을 채택하지 않은 근거가 「publish mojo 가 aggregator=false 이고
# examples 가 `<modules>` 의 **마지막**이라 번들 publish 자체가 그 모듈에서 일어난다」였다.
# 순서가 바뀌면 그 근거가 사라지므로 판정을 다시 해야 한다 — 산문이 아니라 여기서 운다.
_last_mod="$(sed -n '/<modules>/,/<\/modules>/p' "$_ab_root/java/pom.xml" | grep -oE '<module>[^<]*' | sed 's/.*>//' | tail -1)"
assert_eq "keycloak-sdk-examples" "${_last_mod:-없음}" \
  "java/pom.xml 의 <modules> 마지막이 examples 가 아니다 — <skipPublishing> 미채택 판정의 전제가 깨졌다(기각 레지스트리의 되살릴 조건)"

# ---------------------------------------------------------------------------
# 언어 목록 사본 ↔ SSOT — **집합**으로 같은가
# ---------------------------------------------------------------------------
#
# 실측 배경(2026-09-06): 아홉 언어 목록이 트리에 **9곳**에 손으로 적혀 있었고, SSOT 는
# `DEPLOY_LANGS` 하나인데 그것을 **아무도 다른 사본과 대조하지 않았다**. 열 번째 언어가
# 여섯 곳에만 들어가면 나머지 셋은 그 언어를 **조용히 건너뛴다** — 야간 하네스가 그
# 언어를 아예 돌리지 않고 초록으로 끝난다. 시끄럽게 죽는 부류가 아니라서 가드가 필요하다.
#
# ⚠️ **순서가 아니라 집합만 본다.** 하네스의 실행 순서와 SSOT 의 순서는 다르고, 그 차이는
# 정당하다 — SSOT 의 순서축은 **복구가능성**(위 첫 어서션)이고 하네스의 것은 실행 순서다.
# 사본을 SSOT 순서로 다시 쓰면 Docker 파이프라인의 실행 순서가 바뀌고, 이 저장소는
# `install-verify.sh` 에서 **순서 의존 버그 부류**를 이미 겪었다(`.claude/rules/ci.md`).
#
# ⚠️ 사본을 지울 수 있는 곳은 이 커밋에서 지웠다(CI 인자 2곳은 기본값과 바이트 동일이라
# 무위험, `test-harness-registries.sh` 의 루프는 순서 무관이라 SSOT 파생). 남은 넷은
# **실행 순서를 갖거나 그것을 설명하는 산문**이라 지울 수 없어서 대조한다.
_ssot_set="$(printf '%s\n' $DEPLOY_LANGS | sort | tr '\n' ' ')"

# 파일에서 패턴에 맞는 **첫 줄**을 골라, 그 줄의 언어 목록 — 공백으로 이은 소문자 낱말 둘 이상의 연속 — 의 낱말을
# **전부** 정렬된 집합으로 돌려준다. ⚠️ 아는 아홉만 남기는 거름망(옛 `_LANG_RE`)을 두지 않는다 — 모르는 토큰을
# 버리면 `… kotlin zig` 사본이 집합 대조를 통과한다(아래 음성 대조). 목록 밖 낱말이 그 연속에 붙으면 시끄럽게 운다.
langset_of() { # $1=파일(루트 상대) $2=패턴 [$3=루트 — 아래 음성 대조가 픽스처 루트를 준다]
  grep -E -- "$2" "${3:-$DIR/../..}/$1" 2>/dev/null | head -1 \
    | LC_ALL=C grep -oE '[a-z]+( +[a-z]+)+' | tr -s ' ' '\n' | sort -u | tr '\n' ' '
}

_copy_sites=0
check_langset() { # $1=파일 $2=패턴 $3=설명 [$4=루트]
  _got="$(langset_of "$1" "$2" "${4:-}")"
  # 공허 방지 — 패턴이 낡아 0건이 되면 "불일치 0"이 통과로 보인다.
  assert_ok test -n "$_got"
  [ -n "$_got" ] || return 0
  _copy_sites=$((_copy_sites + 1))
  assert_eq "$_ssot_set" "$_got" \
    "$1 의 $3 이 DEPLOY_LANGS 와 집합으로 다르다 — 열 번째 언어가 여기 빠지면 조용히 건너뛴다"
}

check_langset harness/verify.sh '^LANGS=' '기본 언어 배열'
check_langset harness/verify.sh '^# 종합 검증 파이프라인' 'Usage 주석'
check_langset harness/install/install-verify.sh '^DEFAULT_LANGS=' '기본 언어 목록'
check_langset harness/install/install-verify.sh '^# Usage:' 'Usage 주석'

# 공허 방지 — 대조한 자리가 줄면 이 검사는 아무것도 안 보면서 초록이 된다.
assert_eq "4" "$_copy_sites" "언어 목록 사본을 4곳 대조해야 한다 — 자리가 줄었으면 패턴이 낡았거나 사본이 옮겨갔다"

# ⚠️ 음성 대조 — 사본에 아홉 밖의 토큰이 붙으면 check_langset 자신이 운다. 모르는 토큰을 조용히 버리면
# `… kotlin zig` 사본이 집합 대조를 통과한다(실측 2026-11-14 SILENT). 실패 단언은 되감고 「늘었는가」만 남긴다.
_ls_fx="$(mktemp -d)"
printf '%s\n' 'LANGS=("${@:-go dotnet node python java php rust ruby kotlin zig}")' > "$_ls_fx/verify.sh"
printf '%s\n' 'LANGS=("${@:-go dotnet node python java php rust ruby kotlin}")' > "$_ls_fx/same.sh"
_ls_sites="$_copy_sites"
_a_save
check_langset verify.sh '^LANGS=' '음성 대조 사본' "$_ls_fx" 2>/dev/null
_ls_grew=1; [ "$_A_FAIL" -gt "$_A_SAVE_F" ] && _ls_grew=0
_a_restore
_a_save
check_langset same.sh '^LANGS=' '오탐 대조 사본' "$_ls_fx" 2>/dev/null
_ls_quiet=1; [ "$_A_FAIL" -eq "$_A_SAVE_F" ] && _ls_quiet=0
_a_restore
_copy_sites="$_ls_sites"
rm -rf "$_ls_fx"
assert_eq "ok" "$(ok_if "$_ls_grew" DID-NOT-FAIL)" \
  "[음성대조] 아홉 밖의 토큰(zig)이 붙은 언어 목록 사본을 check_langset 이 통과시켰다 — 사본의 토큰을 버리지 말 것"
assert_eq "ok" "$(ok_if "$_ls_quiet" CRIED)" "[대조] 아홉 그대로인 사본을 check_langset 이 실패로 본다 — 오탐"

# ⚠️ **뿌리를 트리에 못 박는다.** 위 `check_langset` 넷은 사본을 `DEPLOY_LANGS` 와 대조할 뿐이라,
# 열 번째 언어가 들어와도 **다섯이 서로 정합한 채 조용하다**(실측 2026-09-12: 추적된 `zig/` 를
# 심고 아무 목록도 고치지 않으니 `scripts/probe.sh` → `SILENT`). 그래서 뿌리 자신을 트리에서
# 파생한 집합과 대조한다.
_tree_set="$(df_tree_langs "$DIR/../..")"
# 공허 방지 — 파생이 0건이면 "불일치 없음"이 통과처럼 보인다(git 없는 트리·패턴 파손).
assert_ok test -n "$_tree_set"
assert_eq "$_ssot_set" "$_tree_set" \
  "DEPLOY_LANGS 가 트리에서 파생한 언어 집합과 다르다 — 언어가 들고 났는데 SSOT 가 안 따라왔다(사본 넷도 함께 낡는다)"

# ⚠️ **음성 대조군 — 파생이 트리를 실제로 읽는가.** 위 단언은 「지금 일치한다」만 본다. 그 형태는
# **파생이 no-op 이어도 통과한다** — `df_tree_langs` 를 정답 상수로 바꾸면 초록이다(실측
# 2026-09-12: `scripts/probe.sh` → `SILENT`, 즉 진짜 구멍이었다. 자매 가드에서도 같은 구멍이
# 같은 방식으로 났다). 그래서 **언어 집합이 다른** 임시 저장소에서 다른 답을 내는지 본다.
_dfn_tmp="$(mktemp -d)"
(
  cd "$_dfn_tmp" \
    && git init -q -b main . >/dev/null 2>&1 \
    && mkdir -p alpha beta notalang \
    && : > alpha/Cargo.toml && : > beta/composer.json && : > notalang/README.md \
    && git add -A >/dev/null 2>&1
) && {
  # 기대: 매니페스트를 가진 둘만. `notalang` 이 들어오면 「최상위 전부를 언어로 읽는다」는 뜻이다.
  assert_eq "alpha beta " "$(df_tree_langs "$_dfn_tmp")" \
    "[음성대조] 언어가 다른 트리에서도 같은 답을 낸다 — df_tree_langs 가 트리를 안 읽는다(no-op)"
}
rm -rf "$_dfn_tmp"

# ⚠️ **이름 축 — 파생은 이름을 해석하지 않는다.** 이름을 `grep -E` 패턴·pathspec 에 넣는 파생은
# `c++`·`x(y`·`k[1]` 디렉터리를 **조용히 뺀다** — 그러면 위 뿌리 대조가 열 번째 언어를 양쪽에서 함께 잃고
# 초록이다. `n(x` 는 매니페스트가 없다.
_dfn_tmp="$(mktemp -d)"
_dfn_rc=0
(
  cd "$_dfn_tmp" \
    && git init -q -b main . >/dev/null 2>&1 \
    && mkdir -p alpha 'c++' 'x(y' 'k[1]' 'n(x' \
    && : > alpha/pom.xml && : > 'c++/package.json' && : > 'x(y/go.mod' && : > 'k[1]/Cargo.toml' \
    && : > 'n(x/README.md' \
    && git add -A >/dev/null 2>&1
) || _dfn_rc=$?
assert_eq "0" "$_dfn_rc" "[이름 축] 픽스처 저장소를 만들지 못했다 — 건너뛰면 아래 단언이 공허하다"
assert_eq "alpha c++ k[1] x(y " "$(df_tree_langs "$_dfn_tmp")" \
  "[이름 축] 정규식·glob 문자를 담은 이름의 언어 디렉터리가 빠졌다 — 파생이 이름을 해석한다"
rm -rf "$_dfn_tmp"

assert_report
