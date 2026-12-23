#!/usr/bin/env sh
# 루트 README 두 개(영/한)의 배지가 (a) SSOT와 맞는가, (b) 서로 같은가, (c) **라이브 레지스트리
# 배지가 아닌가**.
#
# 왜 이 가드가 필요한가: 세 번째가 핵심이다. `CLAUDE.md`가 「라이브 레지스트리 배지는 여전히
# 금지」라고 적고 있는데 **그 규칙을 집행하는 것이 저장소에 하나도 없었다**(실측: `grep -rniE
# 'shields\.io|badge' scripts/` 히트 0). 레지스트리 배지는 아홉 레지스트리를 실시간으로 물어
# 문서가 버전 SSOT(`deploy-facts.sh`)를 우회하게 만든다 — 그리고 그건 **추가하는 순간에는
# 아무것도 깨뜨리지 않아** 리뷰에서 통과하기 쉽다.
#
# 나머지 배지 셋도 SSOT가 있는데 산문으로만 적혀 있었다: `languages-9`는 DEPLOY_LANGS 개수,
# `status-pre--1.0`은 게시 버전이 전부 0.x라는 사실, `Keycloak-26.6`은 호환성 문서의 서버 라인.
# 열 번째 언어가 들어오거나 첫 1.0이 나가는 순간 조용히 거짓이 된다.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$(cd "$DIR/../.." && pwd)"
set -- --lib
. "$ROOT/scripts/lib/deploy-facts.sh"

EN="$ROOT/README.md"
KO="$ROOT/README.ko.md"

# 마크다운 이미지 전부(배지는 전부 이 형태다).
badges() { grep -oE '!\[[^]]*\]\([^)]*\)' "$1" || true; }

# ---- 규칙 1: 라이브 레지스트리 배지 금지 (CLAUDE.md) ----
# shields.io의 레지스트리 엔드포인트는 `/<registry>/v/<pkg>` 꼴이다. 아홉 레지스트리를 전부 적는다 —
# ⚠️ `badge/` (정적)와 구분해야 한다. 정적 배지는 허용이고 레지스트리 조회만 금지다.
REGISTRY_RE='img\.shields\.io/(npm|pypi|crates|nuget|gem|packagist|maven-central|maven-metadata|hexpm|golang)/'
# 판정기 — <파일> → 라이브 레지스트리 배지 수. 끝의 대조군이 같은 함수를 표본 파일에 먹인다.
registry_count() { badges "$1" | grep -cE "$REGISTRY_RE" || true; }
for f in "$EN" "$KO"; do
  b="$(basename "$f")"
  assert_eq "0" "$(registry_count "$f")" \
    "$b: 라이브 레지스트리 배지 없음(버전 SSOT는 deploy-facts.sh다)"
done

# ---- 규칙 2: 영↔한 미러 ----
# README는 루트만 영한 미러이고 「동일 구조」가 규약이다. 배지가 한쪽에만 늘어나는 것이
# 가장 흔한 어긋남이라 집합으로 대조한다.
assert_eq "$(badges "$EN")" "$(badges "$KO")" "README 영/한의 배지 집합이 동일"

# ---- 규칙 3: languages-N == DEPLOY_LANGS 개수 ----
LANG_N="$(printf '%s\n' $DEPLOY_LANGS | grep -c . )"
for f in "$EN" "$KO"; do
  b="$(basename "$f")"
  got="$(badges "$f" | grep -oE 'badge/languages-[0-9]+' | grep -oE '[0-9]+$' | head -1)"
  assert_eq "$LANG_N" "${got:-없음}" "$b: languages 배지가 DEPLOY_LANGS 개수와 일치"
done

# ---- 규칙 3b: published-N/M 배지가 실제 게시 현황과 일치 ----
# ⚠️ 이 배지는 **개수를 말하므로** SSOT 파생이라야 한다. 열 번째 언어가 들어오면 분모가
# 자동으로 어긋나고, 어떤 언어의 게시가 빠지면 분자가 어긋난다 — 양쪽이 동시에 요구된다.
PUB_N=0
for L in $DEPLOY_LANGS; do
  [ -n "$(df_published_version "$L" 2>/dev/null || true)" ] && PUB_N=$((PUB_N + 1))
done
for f in "$EN" "$KO"; do
  b="$(basename "$f")"
  got="$(badges "$f" | grep -oE 'badge/published-[0-9]+%2F[0-9]+' | sed 's|.*published-||;s|%2F|/|' | head -1)"
  assert_eq "$PUB_N/$LANG_N" "${got:-없음}" "$b: published 배지가 실제 게시 개수/언어 수와 일치"
done

# ---- 규칙 4: status 배지 ↔ 게시 SSOT ----
#
# ⚠️ 이 규칙은 오래 **부정형 한 쪽만** 봤다 — 「`status-pre--1.0` 이 있으면 안 된다」. 그래서
# 1.0 이 나가고 배지가 `status-1.0` 으로 바뀐 순간 **아무것도 안 겨누게 됐다**(변이 실측:
# 두 README 에서 배지 줄을 통째로 지워도 전 가드 통과, `status-0.9` 로 값을 바꿔도 통과.
# 영/한 미러(규칙 2)가 한쪽만 지웠을 때 우는 것이 전부였다 — 자기일치는 둘 다 틀린 경우를
# 통과시킨다). 양성 어서션으로 뒤집는다.
#
# 배지가 말하는 것은 **바닥**이다("아홉이 전부 이 선 위에 있다"). 그래서 기대값은 게시된
# 버전들의 **최소 major.minor** 이고, 한 언어가 1.1 로 앞서가도 배지는 1.0 으로 남는 것이 옳다.
# 값을 여기 박지 않는다 — `df_published_version` 이 소유한다.
# 판정기 셋 — 끝의 대조군이 같은 함수를 먹인다.
#   is_stable <버전>  → 0 이면 정식(0.x 가 아니다)
#   min_mm <버전…>    → 최소 major.minor. ⚠️ 문자열 비교가 아니라 수치 비교다 — 사전식이면 `1.10` 이 `1.9` 보다 작다.
#   status_of <파일>  → status 배지의 major.minor(없으면 빈 값)
is_stable() { case "$1" in 0.*) return 1 ;; *) return 0 ;; esac; }
min_mm() {
  _min=''
  for _v in "$@"; do
    _mm="$(printf '%s' "$_v" | cut -d. -f1,2)"
    if [ -z "$_min" ]; then _min="$_mm"; continue; fi
    _c1="${_min%%.*}"; _c2="${_min#*.}"
    _n1="${_mm%%.*}";  _n2="${_mm#*.}"
    if [ "$_n1" -lt "$_c1" ] || { [ "$_n1" -eq "$_c1" ] && [ "$_n2" -lt "$_c2" ]; }; then _min="$_mm"; fi
  done
  printf '%s' "$_min"
}
status_of() { badges "$1" | grep -oE 'badge/status-[0-9]+\.[0-9]+-' | sed 's|.*badge/status-||;s|-$||' | head -1; }
STABLE=0
_pub_vs=''
for L in $DEPLOY_LANGS; do
  v="$(df_published_version "$L" 2>/dev/null || true)"
  [ -n "$v" ] || continue
  if is_stable "$v"; then STABLE=$((STABLE + 1)); fi
  _pub_vs="$_pub_vs $v"
done
MIN_MM="$(min_mm $_pub_vs)"
for f in "$EN" "$KO"; do
  b="$(basename "$f")"
  has_pre="$(badges "$f" | grep -c 'badge/status-pre--1\.0' || true)"
  if [ "$STABLE" -eq 0 ]; then
    assert_eq "1" "$has_pre" "$b: 게시 버전이 전부 0.x 이므로 pre-1.0 배지가 있어야 한다"
  else
    assert_eq "0" "$has_pre" "$b: 1.0 이상이 $STABLE 개 있으므로 pre-1.0 배지는 거짓이다"
    # ⚠️ 공허성 — 추출이 0건이면 `없음` 으로 떨어져 실패한다. 배지를 **지우는** 변이가
    # 이 한 줄로 잡힌다(값 변조는 기대값 불일치로 잡힌다).
    got="$(status_of "$f")"
    assert_eq "$MIN_MM" "${got:-없음}" \
      "$b: status 배지가 게시 SSOT 의 최소 major.minor 와 다르다 — 배지는 아홉의 바닥을 말한다"
  fi
done

# ---- 규칙 5: Keycloak 배지의 서버 라인이 호환성 문서와 일치 ----
# 호환성 문서가 그 값의 소유자다(각 릴리스가 실제로 어떤 서버 범위로 나갔는가).
COMPAT="$ROOT/docs/reference/compatibility.md"
assert_ok test -f "$COMPAT"
KC_DOC="$(grep -oE '26\.[0-9]+\.x' "$COMPAT" | head -1 | sed 's/\.x$//')"
assert_ok test -n "$KC_DOC"
for f in "$EN" "$KO"; do
  b="$(basename "$f")"
  got="$(badges "$f" | grep -oE 'badge/Keycloak-[0-9]+\.[0-9]+' | sed 's|.*Keycloak-||' | head -1)"
  assert_eq "$KC_DOC" "${got:-없음}" "$b: Keycloak 배지가 호환성 문서의 서버 라인과 일치"
done

# ---- 규칙 6: license 배지가 LICENSE 파일과 일치 ----
assert_ok test -f "$ROOT/LICENSE"
assert_ok grep -q "Apache License" "$ROOT/LICENSE"
for f in "$EN" "$KO"; do
  b="$(basename "$f")"
  assert_eq "1" "$(badges "$f" | grep -c 'badge/license-Apache--2\.0' || true)" \
    "$b: license 배지가 LICENSE(Apache-2.0)와 일치"
done

# ---- 규칙 7: README 이미지(docs/assets/readme/*.svg)의 글자 ----
# 이미지 속 글자는 다른 어떤 가드도 읽지 않아, 사실이 바뀌어도 조용히 남는다. 그래서 이미지에는 번호를 넣지 않고(7c),
# 넣은 사실은 원천과 대조한다 — 히어로 언어 칩 수는 DEPLOY_LANGS(7a), 코드 조각은 README 의 Python 퀵스타트 펜스(7b).
# 판정기는 한 줄에 하나인 `<text class="…">` 를 읽는다(이미지를 그렇게 쓴다 — 그 전제가 깨지면 7b 의 하한이 운다).
ASSETS="$ROOT/docs/assets/readme"
svg_texts() { # <파일> <class> → 그 class 인 <text> 의 글자(태그 제거 · &#160; → 공백 · 공백 접기), 한 줄에 하나
  grep -oE "<text[^>]* class=\"$2\"[^>]*>.*</text>" "$1" 2>/dev/null \
    | sed -E 's/<[^>]*>//g; s/&#160;/ /g; s/[[:space:]]+/ /g; s/^ //; s/ $//' || true
}
py_lines() { # <파일> → 첫 python 펜스의 줄(뒤 주석 · 공백 접기), 빈 줄 제외
  awk '/^```python/ { f = 1; next } /^```/ { if (f) exit } f' "$1" \
    | sed -E 's/[[:space:]]+#.*$//; s/[[:space:]]+/ /g; s/^ //; s/ $//' | grep . || true
}
php_lines() { # <파일> → **모든** php 펜스의 줄(뒤 `//` 주석 · 공백 접기), 빈 줄 제외 — 규칙 8 이 쓴다
  awk '/^```php[[:space:]]*$/ { f = 1; next } /^```/ { f = 0; next } f' "$1" \
    | sed -E 's/[[:space:]]+\/\/.*$//; s/[[:space:]]+/ /g; s/^ //; s/ $//' | grep . || true
}
code_missing() { # <svg> <README> [펜스 줄 함수 — 기본 py_lines] → 펜스 어느 줄의 **끝**(줄 전체, 또는 공백 · `.` 뒤)도 아닌 code 조각, 한 줄에 하나
  # 부분 문자열이면 통과시키지 않는다 — `validate(token)` · `search(first=0)` 처럼 잘린 호출이 그 판정에는 초록이다.
  svg_texts "$1" code | FENCE="$("${3:-py_lines}" "$2")" awk '
    BEGIN { n = split(ENVIRON["FENCE"], L, "\n") }
    { ok = 0
      for (i = 1; i <= n; i++) {
        k = length(L[i]) - length($0)
        if (L[i] == $0) ok = 1
        else if (k > 0 && substr(L[i], k + 1) == $0 && (substr(L[i], k, 1) == " " || substr(L[i], k, 1) == ".")) ok = 1
      }
      if (!ok) print }'
}
svg_versions() { # <파일> → 글자 속 버전 꼴 토큰. 「OAuth 2.0」 은 규격 이름이라 뺀다. 태그는 빈 문자열로 지운다
  # (공백으로 지우면 `26<tspan>.</tspan>6` 이 `26 . 6` 이 되어 빠진다). 뒤에 `.`·숫자가 이어지면 규격 이름이 아니다.
  sed -E 's/<[^>]*>//g; s/[Oo][Aa][Uu][Tt][Hh] 2\.0([^.0-9]|$)/\1/g' "$1" | grep -oE '[0-9]+(\.[0-9]+)+' || true
}
chip_dups() { printf '%s\n' "$1" | grep . | sort | uniq -d; } # <칩 목록> → 두 번 이상 나온 칩
# 7a — 언어가 늘거나 줄면 히어로의 칩도 바뀌어야 한다. 칩 이름은 README 언어 표의 행 이름이다.
_chips="$(svg_texts "$ASSETS/hero.svg" lang)"
assert_eq "$LANG_N" "$(printf '%s\n' "$_chips" | grep -c . || true)" \
  "hero.svg: 언어 칩 수가 DEPLOY_LANGS 개수와 다르다"
# 수만 맞으면 `Java` 를 두 번 쓰고 `Kotlin` 을 뺀 아홉도 통과한다 — 중복이 없어야 표의 행과 일대일이다.
assert_eq "" "$(chip_dups "$_chips")" "hero.svg: 언어 칩이 겹친다"
while IFS= read -r _c; do
  assert_eq "ok" "$(grep -qF "| **$_c** |" "$EN" && echo ok || echo MISSING)" "hero.svg: 언어 칩 「$_c」 가 README 언어 표의 행 이름이 아니다"
done <<EOF
$_chips
EOF
# 7b — 이미지의 코드 조각은 README 가 실제로 보여 주는 코드여야 한다.
_codes=0
for _s in "$ASSETS"/*.svg; do
  _codes=$((_codes + $(svg_texts "$_s" code | grep -c . || true)))
  assert_eq "" "$(code_missing "$_s" "$EN")" "$(basename "$_s"): README Python 퀵스타트 펜스에 없는 코드 조각이 있다"
done
# 공허 하한 — 코퍼스 실측 6(hero 3 · request-flow 3, 2026-12-06).
_enough=1; [ "$_codes" -ge 6 ] && _enough=0
assert_eq "ok" "$(ok_if "$_enough" "$_codes")" "README 이미지에서 code 조각을 6개 미만 찾았다 — 추출이 깨졌나?"
# 7c — 버전 번호는 이미지에 두지 않는다(번호의 원천은 deploy-facts.sh 이고, 이미지는 그 대조 밖이다).
for _s in "$ASSETS"/*.svg; do
  assert_eq "" "$(svg_versions "$_s")" "$(basename "$_s"): 이미지 글자에 버전 꼴 숫자가 있다"
done

# ---- 규칙 8: php README 의 그림(docs/assets/readme/php/*.svg) ----
# php/README.md 는 미러를 거쳐 Packagist 랜딩 페이지가 되고 거기서 버전마다 고정된다. 미러에는 docs/ 가 없어 상대 경로가 안 닿으므로
# 그림은 raw.githubusercontent.com 의 main 절대 주소다 — 그래서 (8a) 그 주소가 트리의 파일인지, (8b) 그림 폴더에 README 가 안 쓰는
# 그림이 없는지 본다. ⚠️ 그림을 옮기거나 이름을 바꾸지 않는다 — 고정된 옛 판의 페이지가 main 의 그 주소를 계속 읽는다.
# (8c) 코드 조각은 README 의 php 펜스(전부)의 줄 끝이어야 하고, (8d) 버전 꼴 숫자는 두지 않는다 — 규칙 7 과 같은 이유다.
# 규칙 7 의 루프는 `$ASSETS/*.svg`(하위 폴더 제외)라 이 그림들을 Python 펜스와 대조하지 않는다.
img_paths() { # <README> → raw.githubusercontent.com/xzawed/KeyCloakSDK/main/<경로> 그림의 저장소 경로(src="…" · ](…)), 한 줄에 하나
  grep -oE '(src="|\]\()https://raw\.githubusercontent\.com/xzawed/KeyCloakSDK/main/[^")[:space:]]+' "$1" 2>/dev/null \
    | sed -E 's#^(src="|\]\()https://raw\.githubusercontent\.com/xzawed/KeyCloakSDK/main/##' || true
}
PHP_README="$ROOT/php/README.md"
PHP_ASSETS="$ASSETS/php"
_php_imgs="$(img_paths "$PHP_README")"
_php_img_n="$(printf '%s\n' "$_php_imgs" | grep -c . || true)"
# 공허 하한 — 그림 여섯(hero · architecture · request-flow · login-flow · security · errors, 2026-12-06).
_enough=1; [ "$_php_img_n" -ge 6 ] && _enough=0
assert_eq "ok" "$(ok_if "$_enough" "$_php_img_n")" "php/README.md 에서 raw 그림 주소를 6개 미만 찾았다 — 추출이 깨졌나, 그림이 빠졌나?"
while IFS= read -r _p; do
  [ -n "$_p" ] || continue
  assert_eq "ok" "$([ -f "$ROOT/$_p" ] && echo ok || echo MISSING)" "php/README.md 의 그림 주소 $_p 가 트리에 없다 — main 에서 깨진 그림이 된다"
done <<EOF
$_php_imgs
EOF
_php_codes=0
for _s in "$PHP_ASSETS"/*.svg; do
  [ -f "$_s" ] || continue
  _r="docs/assets/readme/php/$(basename "$_s")"
  assert_eq "ok" "$(printf '%s\n' "$_php_imgs" | grep -qxF "$_r" && echo ok || echo ORPHAN)" "$_r 을 php/README.md 가 쓰지 않는다 — 고아 그림"
  _php_codes=$((_php_codes + $(svg_texts "$_s" code | grep -c . || true)))
  assert_eq "" "$(code_missing "$_s" "$PHP_README" php_lines)" "php/$(basename "$_s"): php/README.md 의 php 펜스에 없는 코드 조각이 있다"
  assert_eq "" "$(svg_versions "$_s")" "php/$(basename "$_s"): 이미지 글자에 버전 꼴 숫자가 있다"
done
# 공허 하한 — 그림 속 code 조각 실측 18(hero 9 · request-flow 3 · login-flow 2 · errors 4, 2026-12-06).
_enough=1; [ "$_php_codes" -ge 18 ] && _enough=0
assert_eq "ok" "$(ok_if "$_enough" "$_php_codes")" "php README 그림에서 code 조각을 18개 미만 찾았다 — 추출이 깨졌나?"
# (8e) 바깥 API 는 그림 밖 글에도 있어야 한다 — 그림이 안 보이는 곳(Packagist 정화 · 읽기 도구)에서 그림 속 이름은 없는 셈이다
# (최종 리뷰 2026-12-06: logoutUrl 이 README 글에 한 번도 없었다). AuthClient 와 admin 리소스의 public 메서드(매직 제외)가
# `<img` 줄 밖에 `이름(` 으로 한 번 이상 나와야 한다.
php_api_methods() { # <src 파일…> → public 메서드 이름(매직 __* 제외), 한 줄에 하나
  sed -nE 's/^[[:space:]]*public function ([A-Za-z_][A-Za-z0-9_]*)\(.*/\1/p' "$@" | grep -v '^__' | sort -u || true
}
_php_text="$(grep -v '<img ' "$PHP_README")"
_php_api="$(php_api_methods "$ROOT/php/src/AuthClient.php" "$ROOT"/php/src/Admin/*Resource.php)"
_php_api_n="$(printf '%s\n' "$_php_api" | grep -c . || true)"
# 공허 하한 — 실측 17(AuthClient 9 + 리소스 고유 8, 2026-12-06).
_enough=1; [ "$_php_api_n" -ge 17 ] && _enough=0
assert_eq "ok" "$(ok_if "$_enough" "$_php_api_n")" "php/src 에서 public 메서드를 17개 미만 찾았다 — 추출이 깨졌나?"
while IFS= read -r _m; do
  [ -n "$_m" ] || continue
  assert_eq "ok" "$(printf '%s\n' "$_php_text" | grep -qF "$_m(" && echo ok || echo MISSING)" \
    "php/README.md 글(그림 밖)에 $_m() 이 없다 — 그림에만 있는 API 는 그림이 안 보이는 곳에서 사라진다"
done <<EOF
$_php_api
EOF
# (8f) 그림 이름은 **추가만** 한다 — Packagist 가 얼린 옛 판이 main 의 이 주소를 계속 읽는다. 이름을 바꾸며 README 를 같이
# 고치면 8a · 8b 는 초록인 채 옛 페이지가 깨진다(변이 실측 2026-12-06 SILENT). 새 그림은 이 목록 끝에 더하고, 빼지 않는다.
for _n in hero architecture request-flow login-flow security errors; do
  assert_eq "ok" "$([ -f "$PHP_ASSETS/$_n.svg" ] && echo ok || echo GONE)" \
    "docs/assets/readme/php/$_n.svg 가 없다 — 얼린 옛 Packagist 페이지의 그림이 깨진다(이름을 바꾸지 말 것)"
done

# ---- 대조군: 이 가드가 실제로 잡는가 ----
# ⚠️ 없으면 "전부 통과"가 검사가 도는 증거인지 정규식이 항상 거짓인지 구분할 수 없다.
# ⚠️ 대조군은 **위 판정기 그대로**(REGISTRY_RE · registry_count · is_stable · min_mm · status_of)를 부른다 — 정규식이나
# 파이프라인을 여기 베껴 적으면 본체가 깨져도 사본이 초록이다(실측 2026-11-14 SILENT: 셋이 그랬다).
_rb_fx="$(mktemp -d)"
trap 'rm -rf "$_rb_fx"' EXIT
# 레지스트리 열 곳의 라이브 배지 + 정적 배지 하나 — 열만 센다.
for _r in npm/v/x pypi/v/x crates/v/x nuget/v/x gem/v/x packagist/v/x/y maven-central/v/g/a maven-metadata/v/x hexpm/v/x golang/x; do
  printf '![r](https://img.shields.io/%s)\n' "$_r"
done > "$_rb_fx/live.md"
printf '%s\n' '![License](https://img.shields.io/badge/license-Apache--2.0-blue)' >> "$_rb_fx/live.md"
assert_eq "10" "$(registry_count "$_rb_fx/live.md")" "[대조군] 라이브 레지스트리 배지 열을 registry_count 가 세지 못한다"
printf '%s\n' '![License](https://img.shields.io/badge/license-Apache--2.0-blue)' '![npm](https://img.shields.io/badge/npm-1.0-blue)' > "$_rb_fx/static.md"
assert_eq "0" "$(registry_count "$_rb_fx/static.md")" "[대조군] 정적 배지(badge/…)를 라이브 레지스트리 배지로 센다 — 오탐"
# languages 추출이 숫자를 실제로 집는가(정규식이 비면 위 어서션이 "없음"으로 늘 실패하는 대신
# 조용히 통과하는 판을 막는다).
assert_eq "9" "$(printf '%s' '![Languages](https://img.shields.io/badge/languages-9-brightgreen)' | grep -oE 'badge/languages-[0-9]+' | grep -oE '[0-9]+$')"
# pre-1.0 판정이 버전 문자열에 실제로 반응하는가 — 위 루프가 쓰는 is_stable 그대로.
assert_ok    is_stable 1.0.0
assert_ok    is_stable 10.2.0
assert_fails is_stable 0.2.0
# 최소 major.minor — 최소가 **맨 앞이 아닌** 순서를 먹인다. 살아 있는 SSOT 는 맨 앞(python)이 최소라 갱신 가지가
# 한 번도 안 돌았다(실측 2026-11-14 SILENT). 사전식 함정(1.10 > 1.9)과 major 비교도 본다.
assert_eq "1.0" "$(min_mm 1.4.1 1.0.7 1.2.4)" "[대조군] 맨 앞이 최소가 아닌 순서에서 min_mm 이 최소를 못 고른다"
assert_eq "1.9" "$(min_mm 1.10.0 1.9.3)" "[대조군] min_mm 이 사전식으로 비교한다(1.10 < 1.9)"
assert_eq "0.9" "$(min_mm 2.0.0 1.5.0 0.9.1)" "[대조군] min_mm 이 major 를 먼저 비교하지 않는다"
# status 배지 추출이 배지의 값을 읽는가(기대값을 돌려주는 추출은 늘 맞는다).
# 표본 값은 게시될 리 없는 번호다 — 실제 최소와 같으면 이 대조군이 아무것도 못 가른다(물결 10 에서 1.2 가 그랬다).
printf '%s\n' '![Status](https://img.shields.io/badge/status-987.6-brightgreen)' > "$_rb_fx/status.md"
assert_eq "987.6" "$(status_of "$_rb_fx/status.md")" "[대조군] status_of 가 배지의 major.minor 를 읽지 못한다"
# 규칙 7 의 판정기 — 위 함수 그대로 결함 표본에 먹인다.
printf '%s\n' '<text class="code" x="1"><tspan>token&#160;&#160;= kc.</tspan><tspan>x()</tspan></text>' \
  '<text class="lang" x="2">Go</text>' > "$_rb_fx/a.svg"
assert_eq "token = kc.x()" "$(svg_texts "$_rb_fx/a.svg" code)" "[대조군] svg_texts 가 tspan · &#160; 를 풀지 못한다"
assert_eq "Go" "$(svg_texts "$_rb_fx/a.svg" lang)" "[대조군] svg_texts 가 class 로 가르지 못한다"
printf '%s\n' '```python' 'with kc:' '    x  = kc.y(a.b, n=10)   # c' '```' > "$_rb_fx/r.md"
# 통과 셋(줄 전체 · 공백 뒤 끝 · `.` 뒤 끝) + 잡혀야 할 넷(없는 호출 · 앞부분 · 가운데 · 줄 끝이 아닌 앞부분 숫자).
printf '%s\n' '<text class="code">x&#160;&#160;= kc.y(a.b, n=10)</text>' '<text class="code">kc.y(a.b, n=10)</text>' \
  '<text class="code">y(a.b, n=10)</text>' '<text class="code">x = kc.z()</text>' '<text class="code">x = kc.y(a)</text>' \
  '<text class="code">kc.y(a.b</text>' '<text class="code">y(a.b, n=1</text>' > "$_rb_fx/c.svg"
assert_eq "x = kc.z() | x = kc.y(a) | kc.y(a.b | y(a.b, n=1" \
  "$(code_missing "$_rb_fx/c.svg" "$_rb_fx/r.md" | awk 'NR > 1 { printf " | " } { printf "%s", $0 }')" \
  "[대조군] code_missing 이 펜스에 없거나 잘린 조각을 못 집거나, 줄 끝에 맞는 조각을 집는다"
assert_eq "Go" "$(chip_dups "$(printf '%s\n' Java Go Rust Go)")" "[대조군] chip_dups 가 겹친 칩을 못 집는다"
assert_eq "" "$(chip_dups "$(printf '%s\n' Java Go Rust)")" "[대조군] chip_dups 가 겹치지 않은 칩을 집는다 — 오탐"
printf '%s\n' '<text>OIDC · OAuth 2.0 · OAUTH 2.0</text>' > "$_rb_fx/v0.svg"
assert_eq "" "$(svg_versions "$_rb_fx/v0.svg")" "[대조군] svg_versions 가 규격 이름(OAuth 2.0)을 버전으로 센다 — 오탐"
printf '%s\n' '<rect stroke-width="1.5"/><text>Keycloak 26.6 · v1.3.0</text>' '<text>Keycloak 26<tspan>.</tspan>4</text>' \
  '<text>OAuth 2.0.1</text>' > "$_rb_fx/v1.svg"
assert_eq "26.6 1.3.0 26.4 2.0.1" "$(svg_versions "$_rb_fx/v1.svg" | tr '\n' ' ' | sed 's/ $//')" \
  "[대조군] svg_versions 가 글자의 버전 꼴(태그로 쪼갠 것 · 규격 이름 뒤에 붙은 것 포함)을 못 집거나, 속성값을 집는다"
# 규칙 8 의 판정기 — img_paths 는 이 저장소 main 의 raw 주소만(src · 마크다운 둘 다), php_lines 는 php 펜스 **전부**만.
printf '%s\n' '<h1><img src="https://raw.githubusercontent.com/xzawed/KeyCloakSDK/main/docs/a.svg" alt="x"></h1>' \
  '![b](https://raw.githubusercontent.com/xzawed/KeyCloakSDK/main/docs/b.svg)' '<img src="https://example.com/c.svg">' \
  '<img src="https://raw.githubusercontent.com/other/repo/main/d.svg">' > "$_rb_fx/img.md"
assert_eq "docs/a.svg docs/b.svg" "$(img_paths "$_rb_fx/img.md" | tr '\n' ' ' | sed 's/ $//')" \
  "[대조군] img_paths 가 이 저장소의 raw 그림 주소를 못 집거나, 다른 호스트 · 저장소의 주소를 집는다"
printf '%s\n' '```php' '$x = $kc->a(); // c' '```' '```bash' 'composer x' '```' '```php' '  $y->b(1);' '```' > "$_rb_fx/p.md"
assert_eq '$x = $kc->a(); | $y->b(1);' "$(php_lines "$_rb_fx/p.md" | awk 'NR > 1 { printf " | " } { printf "%s", $0 }')" \
  "[대조군] php_lines 가 둘째 php 펜스를 못 읽거나, bash 펜스를 읽거나, 뒤 // 주석을 못 뗀다"
printf '%s\n' '<text class="code">$kc->a();</text>' '<text class="code">$kc->z();</text>' > "$_rb_fx/pc.svg"
assert_eq '$kc->z();' "$(code_missing "$_rb_fx/pc.svg" "$_rb_fx/p.md" php_lines)" \
  "[대조군] code_missing … php_lines 가 php 펜스에 없는 조각을 못 집거나, 있는 조각(-> 포함)을 집는다"

assert_report
