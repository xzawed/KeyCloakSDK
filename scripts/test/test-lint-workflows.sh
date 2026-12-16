#!/usr/bin/env sh
# 워크플로 유효성 가드(scripts/lint-workflows.sh) 자가테스트 — 실제로 있었던 무효 둘을 되살려
# 잡히는지, 예외가 좁은지, 그리고 깨끗한 트리의 통과가 공허하지 않은지를 본다.
#
# 대조군은 실제 `.github/` 사본이다(픽스처가 아니다) — 워크플로가 바뀌어도 변이가 같은 자리를
# 겨누도록, 변이는 줄 번호가 아니라 내용으로 고르고 **변이가 착지했는지**를 먼저 단언한다.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$(cd "$DIR/../.." && pwd)"
LINT="$ROOT/scripts/lint-workflows.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fresh() { # 변이마다 깨끗한 사본 — 앞 변이의 잔재가 다음 판정에 섞이지 않게
  rm -rf "$TMP/r" && mkdir -p "$TMP/r" && cp -R "$ROOT/.github" "$TMP/r/"
  git -C "$TMP/r" init -q   # actionlint 는 저장소 루트를 .git 으로 찾는다
}
run() { sh "$LINT" "$TMP/r" 2>&1 && echo "rc=0" || echo "rc=$?"; }

# ── 대조군: 지금 트리는 통과한다 ──
fresh
out=$(run)
assert_eq "rc=0" "$out" "현재 .github/ 는 오류 0 (예외 한 줄 외)"

# ── 공허함 대조군: 예외 파일을 치우면 그 한 줄이 드러난다 — 가드가 워크플로를 실제로 읽는다 ──
fresh
rm "$TMP/r/.github/actionlint.yaml"
out=$(run)
assert_contains "$out" 'unknown permission scope "vulnerability-alerts"' "예외 없이는 security-audit.yml 의 범위가 보인다"
assert_contains "$out" "rc=1" "그리고 실패한다"

# ── 변이 1 (#1436): 잡 키 줄을 지우면 본문이 앞 잡에 붙어 키가 겹친다 ──
fresh
f="$TMP/r/.github/workflows/published-floor.yml"
sed -i '/^  registry-truth:$/d' "$f"
assert_eq "0" "$(grep -c '^  registry-truth:$' "$f" || true)" "변이 1 착지(잡 키 줄이 없다)"
out=$(run)
assert_contains "$out" 'key "name" is duplicated' "지워진 잡 키 → 중복 키"
assert_contains "$out" "rc=1" "변이 1 은 실패한다"

# ── 변이 2 (#1424): 재사용 워크플로를 부르는 잡에 timeout-minutes ──
fresh
f="$TMP/r/.github/workflows/node-release.yml"
sed -i 's/^  install-smoke:$/  install-smoke:\n    timeout-minutes: 5/' "$f"
assert_eq "    timeout-minutes: 5" "$(grep -A1 '^  install-smoke:$' "$f" | tail -1)" "변이 2 착지(잡 키 바로 아래)"
out=$(run)
assert_contains "$out" '"timeout-minutes" is not available' "uses: 잡의 timeout-minutes"
assert_contains "$out" "rc=1" "변이 2 는 실패한다"

# ── 변이 3: 예외는 문구 하나다 — 같은 파일의 다른 모르는 범위는 그대로 잡힌다 ──
fresh
f="$TMP/r/.github/workflows/security-audit.yml"
sed -i 's/^      vulnerability-alerts: read$/      vulnerability-alerts: read\n      vulnerability-alertz: read/' "$f"
assert_eq "1" "$(grep -c '^      vulnerability-alertz: read$' "$f" || true)" "변이 3 착지"
out=$(run)
assert_contains "$out" 'unknown permission scope "vulnerability-alertz"' "예외가 파일 통째로 넓지 않다"
assert_not_contains "$out" '"vulnerability-alerts"' "실측된 범위는 여전히 예외다"
assert_contains "$out" "rc=1" "변이 3 은 실패한다"

# ── 받은 바이트가 핀과 다르면 풀지 않고 실패한다 — 가짜 curl 이 엉뚱한 바이트를 준다(네트워크 없음) ──
mkdir -p "$TMP/bin"
cat > "$TMP/bin/curl" <<'EOF'
#!/bin/sh
while [ $# -gt 0 ]; do if [ "$1" = "-o" ]; then shift; printf 'not-actionlint' > "$1"; fi; shift; done
EOF
chmod +x "$TMP/bin/curl"
out=$(env -u ACTIONLINT PATH="$TMP/bin:$PATH" RUNNER_TEMP="$TMP/rt" sh "$LINT" "$TMP/r" 2>&1 && echo "rc=0" || echo "rc=$?")
assert_not_contains "$out" "rc=0" "체크섬이 다른 내려받기는 실패한다"
assert_ok test ! -e "$TMP/rt/actionlint-$(sed -n 's/^VERSION=//p' "$LINT")/actionlint"

assert_report
