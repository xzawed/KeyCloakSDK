#!/usr/bin/env sh
# harness/README.md 의 Layout 구조도가 harness/ 의 **실제 최상위 항목과 같은 집합**인가.
#
# ⚠️ **실측이 이 가드를 만들었다**(등록부 H7-harness-readme-vs-tree · 2026-12-01). 구조도는 최상위 항목마다 노드를 다는
# 모양인데, `harness/lib/`(build-retry.sh, #1210)가 들어온 뒤에도 노드가 없었다 — 대조하는 것이 없었다.
# 최상위만 본다 — 하위 노드는 개요라 셀 수 없다(재판정 2026-09-15: 「install/ 64 파일이 지도에 없다」 꼴은 반증 불가).
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="${HRL_ROOT:-$DIR/../..}"
README="$ROOT/harness/README.md"

# <README> → `## Layout` 절 첫 코드 블록의 최상위 노드 이름(줄마다, 끝 `/` 없이). 최상위는 줄 첫 칸의 `├─ ` · `└─ ` 다
# (하위는 `│  ` · 공백으로 들여 쓴다). ⚠️ 상자 글자는 대괄호 식에 넣지 않는다 — 다바이트라 바이트 단위로 갈린다.
hrl_nodes() {
  awk '/^## Layout[[:space:]]*$/ { s = 1; next }
       s && /^## / { exit }
       s && /^```/ { if (b) exit; b = 1; next }
       s && b { print }' "$1" \
    | sed -n -e 's/^├─ \([^ ]*\).*/\1/p' -e 's/^└─ \([^ ]*\).*/\1/p' | sed 's:/$::' | LC_ALL=C sort -u
}

# 추적 경로들(stdin, `harness/` 로 시작) → 최상위 이름(줄마다). README.md 는 구조도를 담는 쪽이라 뺀다.
hrl_tops() { sed -n 's:^harness/\([^/]*\).*:\1:p' | grep -vx 'README.md' | LC_ALL=C sort -u || true; }

# <목록 A> <목록 B> → A 에만 있는 줄(공백 구분 한 줄).
hrl_only_in() {
  printf '%s\n' "$1" | while IFS= read -r _x; do
    [ -n "$_x" ] || continue
    printf '%s\n' "$2" | grep -qxF -- "$_x" || printf '%s ' "$_x"
  done | sed 's/ *$//'
}

# ── 음성 대조 — 판정기가 실제로 가르는가 ──────────────────────────────────────────
_tmp="$(mktemp -d)"
trap 'rm -rf "$_tmp"' EXIT
printf '%s\n' '# x' '' '## Layout' '' '```' 'harness/' '├─ apps/' '│  ├─ go/             # 하위 — 세지 않는다' \
  '├─ gone.sh                # 트리에 없다' '└─ verify.sh' '```' '' '```' '├─ second-block/' '```' \
  '## Next' '```' '├─ next-section/' '```' > "$_tmp/README.md"
_fx_nodes="$(hrl_nodes "$_tmp/README.md")"
assert_eq "apps gone.sh verify.sh" "$(printf '%s\n' "$_fx_nodes" | tr '\n' ' ' | sed 's/ *$//')" \
  "[하네스 README] 픽스처 — Layout 첫 코드 블록의 최상위 노드만 센다(하위 · 둘째 블록 · 다음 절 제외)"
_fx_tops="$(printf '%s\n' harness/apps/go/main.go harness/lib/build-retry.sh harness/verify.sh harness/README.md | hrl_tops)"
assert_eq "apps lib verify.sh" "$(printf '%s\n' "$_fx_tops" | tr '\n' ' ' | sed 's/ *$//')" \
  "[하네스 README] 픽스처 — 추적 경로의 최상위 이름(README.md 제외)"
assert_eq "lib" "$(hrl_only_in "$_fx_tops" "$_fx_nodes")" \
  "[하네스 README] 픽스처 — 노드 없는 최상위 항목을 짚어야 한다"
assert_eq "gone.sh" "$(hrl_only_in "$_fx_nodes" "$_fx_tops")" \
  "[하네스 README] 픽스처 — 트리에 없는 노드를 짚어야 한다"

# ── 실제 트리 ─────────────────────────────────────────────────────────────────────
assert_eq "ok" "$([ -f "$README" ] && printf 'ok' || printf 'missing')" \
  "[하네스 README] harness/README.md 가 없다 — 경로가 바뀌었나?"
_nodes="$(hrl_nodes "$README")"
_tops="$(git -C "$ROOT" ls-files harness | hrl_tops)"

# 공허 하한 — 추출이 깨지면 「둘 다 비어서 같다」로 초록이 된다. ⚠️ **세어서 박는다**: 실측 13(2026-12-01 —
# apps conformance contract docker-compose.yml driver install keycloak lib report run.sh security suites verify.sh).
HRL_MIN=13
_n_tops="$(printf '%s\n' "$_tops" | grep -c . || true)"
_n_nodes="$(printf '%s\n' "$_nodes" | grep -c . || true)"
assert_eq "ok" "$(ok_if "$([ "$_n_tops" -ge "$HRL_MIN" ]; echo $?)" "$_n_tops")" \
  "[하네스 README] 추적된 최상위 항목이 하한 ${HRL_MIN} 보다 적다 — ls-files 추출이 깨졌나?"
assert_eq "ok" "$(ok_if "$([ "$_n_nodes" -ge "$HRL_MIN" ]; echo $?)" "$_n_nodes")" \
  "[하네스 README] 구조도 최상위 노드가 하한 ${HRL_MIN} 보다 적다 — Layout 추출이 깨졌나?"

assert_eq "" "$(hrl_only_in "$_tops" "$_nodes")" \
  "[하네스 README] harness/ 최상위 항목인데 harness/README.md 의 Layout 에 노드가 없다 — 노드를 더한다"
assert_eq "" "$(hrl_only_in "$_nodes" "$_tops")" \
  "[하네스 README] Layout 노드인데 harness/ 에 추적된 항목이 없다 — 노드를 지우거나 고친다"

assert_report
