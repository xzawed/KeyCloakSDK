#!/usr/bin/env sh
# check-keycloak-server-tag.mjs 의 자가테스트 — 언급이 있는 추적 파일을 임시 git 루트에 복사해 하나씩 움직인다.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$(cd "$DIR/../.." && pwd)"
GUARD="$ROOT/scripts/check-keycloak-server-tag.mjs"
# 하한은 repo-hygiene.yml 의 --min 한 곳에서 읽는다(두 곳에 적으면 갈린다)
MIN="$(sed -n 's/.*check-keycloak-server-tag\.mjs \. --min=\([0-9][0-9]*\).*/\1/p' "$ROOT/.github/workflows/repo-hygiene.yml" | head -1)"
[ -n "$MIN" ] || { echo 'FATAL: repo-hygiene.yml 에서 check-keycloak-server-tag.mjs 의 --min 을 못 읽었다' >&2; exit 2; }
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT

fresh() { # 임시 루트 = 언급이 있는 추적 파일만, git 으로 추적
  rm -rf "$T" && mkdir -p "$T"
  git -C "$ROOT" grep -l -F 'quay.io/keycloak/keycloak' | while IFS= read -r f; do
    mkdir -p "$T/$(dirname "$f")" && cp "$ROOT/$f" "$T/$f"
  done
  git -C "$T" init -q && git -C "$T" add -A
}
guard() { # [추가 인자] → OUT · RC
  OUT="$(node "$GUARD" "$T" --min="${1:-$MIN}" 2>&1)" && RC=0 || RC=$?
}
edit() { # <파일> <sed 식> — 식이 아무것도 바꾸지 못하면 즉시 죽는다(빠진 변이는 공허한 통과다)
  _before="$(cksum < "$T/$1")"
  sed -i "$2" "$T/$1"
  if [ "$(cksum < "$T/$1")" = "$_before" ]; then
    printf 'FATAL: 변이가 %s 에 착지하지 않았다: %s\n' "$1" "$2" >&2
    exit 1
  fi
}

# 1. 실제 트리는 초록이고 공허하지 않다
fresh; guard
assert_eq 0 "$RC" "실제 트리 → exit 0 ($OUT)"
assert_contains "$OUT" "· $MIN 자리" "언급 $MIN 자리를 실제로 읽는다"

# 2. 한 파일만 태그를 옮기면 빨갛다 — 두 꼴 모두
fresh; edit go/integration/integration_test.go 's|keycloak/keycloak:26.6|keycloak/keycloak:26.7|'; guard
assert_eq 1 "$RC" '이미지 참조 꼴 하나만 26.7 → exit 1'
assert_contains "$OUT" 'go/integration/integration_test.go' '갈린 자리를 이름으로 말한다'
fresh; edit rust/tests/integration_test.rs 's|"quay.io/keycloak/keycloak", "26.6"|"quay.io/keycloak/keycloak", "26.7"|'; guard
assert_eq 1 "$RC" 'rust GenericImage::new(이름, 태그) 꼴만 26.7 → exit 1'

# 3. 마이너가 같아도 패치를 적으면 갈림이다(마이너만 비교하지 않는다)
fresh; edit harness/docker-compose.yml 's|keycloak/keycloak:26.6|keycloak/keycloak:26.6.4|'; guard
assert_eq 1 "$RC" '26.6 ↔ 26.6.4 → exit 1'

# 4. 못 읽는 꼴은 조용히 빠지지 않는다
fresh; edit node/test/integration/support.ts 's|keycloak/keycloak:26.6|keycloak/keycloak:latest|'; guard
assert_eq 1 "$RC" ':latest(파싱 밖) → exit 1'
assert_contains "$OUT" '읽은 태그 0' '언급 수 ≠ 파싱 수로 잡는다'

fresh; edit node/test/integration/support.ts 's|keycloak/keycloak:26.6|keycloak/keycloak:26.6.x|'; guard
assert_eq 1 "$RC" ':26.6.x(태그 뒤 남는 글자) → exit 1 — 앞부분만 읽고 26.6 으로 치지 않는다'
fresh; rm "$T/go/integration/integration_test.go"; guard 1
assert_eq 1 "$RC" '추적되는데 디스크에 없는 파일 → exit 1(건너뛰면 갈린 태그가 숨는다)'

# 5. 전부 함께 옮기면 초록이다(갈림만 잡는다)
fresh
git -C "$T" ls-files | while IFS= read -r f; do
  case "$f" in scripts/test/*) ;; *) sed -i 's|keycloak/keycloak:26\.6\b|keycloak/keycloak:26.7|g; s|"quay.io/keycloak/keycloak", "26.6"|"quay.io/keycloak/keycloak", "26.7"|' "$T/$f" ;; esac
done
guard
assert_eq 0 "$RC" "전부 26.7 → exit 0 ($OUT)"
assert_contains "$OUT" '태그 26.7' '새 값을 보고한다'

# 6. 읽던 자리가 사라지면 하한이 빨갛다
fresh; git -C "$T" rm -q -f go/integration/integration_test.go; guard
assert_eq 1 "$RC" '언급 파일 하나 삭제 → exit 1'
assert_contains "$OUT" "< --min=$MIN" '하한을 말한다'

# 7. 이력은 세지 않는다 · 낡은 면제는 실패한다 · 하한 무력화는 실행 불가
fresh; mkdir -p "$T/changelog.d"; printf 'quay.io/keycloak/keycloak:25.0\n' > "$T/changelog.d/x.txt"; git -C "$T" add -A; guard
assert_eq 0 "$RC" "changelog.d 의 옛 태그 → exit 0 ($OUT)"
fresh; edit scripts/test/test-dependabot-ignores.sh 's|quay.io/keycloak/keycloak|quay.example/kc|g'; guard
assert_eq 1 "$RC" '면제 파일에 언급이 없어지면 exit 1'
assert_contains "$OUT" '낡은 면제' '낡은 면제를 말한다'
fresh; guard 0
assert_eq 2 "$RC" '--min=0 → exit 2'

assert_report
