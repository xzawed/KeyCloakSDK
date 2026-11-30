#!/usr/bin/env sh
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
SH="$DIR/../release-trigger.sh"

out="$(sh "$SH" python 0.1.0)"
assert_contains "$out" "git tag py-v0.1.0 && git push origin py-v0.1.0" "python 태그 명령"
assert_contains "$out" "node scripts/changelog.mjs published python=0.1.0 && git tag py-v0.1.0" "python 태그 줄은 changelog.mjs published python=0.1.0 이 앞선다"
assert_contains "$out" "python/pyproject.toml" "python 버전범프 파일"
assert_contains "$out" "python -m build" "python dry-run"
assert_contains "$out" "pending-publisher" "python OIDC 주의(사전등록)"

out="$(sh "$SH" go 0.1.0)"
assert_contains "$out" "git tag go/v0.1.0 && git push origin go/v0.1.0" "go 태그 명령(go/ 접두)"
# Go 는 사람이 이 줄을 그대로 친다 — 태그 앞에서 원장(df = 그 판 · 날짜 절 · 그 언어의 대기 조각)을 묻는 명령이 `&&` 로 앞서야 한다.
_go_line="node scripts/changelog.mjs published go=0.1.0 && git tag go/v0.1.0 && git push origin go/v0.1.0"
assert_contains "$out" "$_go_line" "go 태그 줄은 changelog.mjs published go=0.1.0 이 앞선다"
# DEPLOY.md §4 5단계가 인용하는 Go 줄(`<ver>` · `...` 는 자리표시)이 이 줄의 꼴과 맞는가 — 인용을 정규식으로 바꿔 인쇄된 줄에 댄다.
_quote="$(tr -d '\r' < "$DIR/../../DEPLOY.md" | sed -n 's/.*`\(node scripts\/changelog\.mjs published go[^`]*\)`.*/\1/p')"
assert_eq "1" "$(printf '%s\n' "$_quote" | grep -c . || true)" "DEPLOY.md 에서 Go 태그 줄 인용(\`node scripts/changelog.mjs published go…\`)을 정확히 하나 뽑아야 한다"
_quote_re="$(printf '%s\n' "$_quote" | sed -e 's/[.][.][.]/@ANY@/g' -e 's/<ver>/@ANY@/g' -e 's/[.]/[.]/g' -e 's/@ANY@/[^ ]+/g')"
assert_eq "yes" "$(printf '%s\n' "$_go_line" | grep -Eq "^${_quote_re}\$" && echo yes || echo no)" \
  "DEPLOY.md §4 5단계의 Go 줄 인용 [$_quote] 이 release-trigger.sh 가 찍는 줄 [$_go_line] 의 꼴과 다르다"
# 대조군 — 옛 꼴(판 없는 published go)의 인용은 맞지 않아야 한다(위 비교가 늘 yes 가 아님을 보인다).
_old_re="$(printf '%s\n' 'node scripts/changelog.mjs published go && git tag ... && git push origin ...' | sed -e 's/[.][.][.]/@ANY@/g' -e 's/[.]/[.]/g' -e 's/@ANY@/[^ ]+/g')"
assert_eq "no" "$(printf '%s\n' "$_go_line" | grep -Eq "^${_old_re}\$" && echo yes || echo no)" "[음성대조] 판 없는 옛 인용이 새 줄과 맞는다 — 꼴 비교가 공허하다"
assert_contains "$out" "버전 파일 수정 불필요" "go 자동버전 안내"

out="$(sh "$SH" java 2.0.0)"
assert_contains "$out" "git tag v2.0.0 && git push origin v2.0.0" "java 태그 명령"
assert_contains "$out" "Portal" "java Maven 수동 release 주의"

# 입력 검증
assert_fails sh "$SH" perl 0.1.0       # 알 수 없는 언어
assert_fails sh "$SH" python 1.2         # 비-semver
assert_fails sh "$SH" python             # 인자 부족
# ⚠️ dash 전용 회귀(bash에서는 재현되지 않는다): 버전 검사가 `echo "$VER" | grep`이면 dash의
# echo가 `\c`를 확장해 문자열을 잘라내고, 잘린 앞부분만 정규식을 만족해도 통과한다 — 그러면
# 이 스크립트가 사람에게 **주입 문자열이 붙은 태그 명령을 복사하라고 안내**한다.
assert_fails sh "$SH" python '0.1.0\c; touch /tmp/pwned'
assert_fails sh "$SH" python '0.1.0\nnode-v9.9.9'

# human-gate 불변식: 스크립트가 실제로 git을 변경하는 라인이 없어야 함(주석/echo 안의 문자열은 허용)
# 실행 라인만 검사: 줄 시작(공백 후)이 git tag/push로 시작하는 라인이 없어야 한다.
assert_eq "0" "$(grep -cE '^[[:space:]]*(git[[:space:]]+(tag|push)|"\$GIT")' "$SH" || true)" "trigger는 git 변경 라인 없음"

# ⚠️ **이 스크립트가 사람에게 인쇄하는 명령은 맞는 답을 줘야 한다.** `release-readiness.sh` 는
# `--version` 이 없으면 **이미 게시된 버전**의 상태를 읽는다(실측 2026-09-09):
#     ./scripts/release-readiness.sh java                 → tag=present  「태그 이미 존재」
#     ./scripts/release-readiness.sh --version 1.0.1 java → tag=none     + 실제 수동 절차
# 릴리스를 앞둔 사람이 앞엣것을 치면 다른 질문의 답을 받는다 — 그 순간은 비가역 직전이다.
# 인쇄되는 호출에 `--version` 이 빠지면 실패한다.
_printed="$(grep -oE 'release-readiness\.sh [^\\%]*%s' "$SH" || true)"
_no_ver="$(printf '%s\n' "$_printed" | grep -v -- '--version' | grep -c . || true)"
assert_eq "0" "${_no_ver:-0}" \
  "trigger 가 --version 없이 release-readiness.sh 를 치라고 인쇄한다 — 그 호출은 이미 게시된 버전을 읽는다"

assert_report
