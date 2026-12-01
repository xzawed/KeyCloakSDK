#!/usr/bin/env sh
# Jackson 역직렬화 보안 불변식 — JVM 메인 소스(java · kotlin)는 default/polymorphic typing 을 켜거나 자체 JAX-RS Jackson
# provider(`ContextResolver`)를 등록하지 않는다. jackson-databind CVE(2026-54512..54518) 무위험 판정이 이 불변식에 기대고,
# 불변식 자체는 `.claude/rules/java.md` 의 「Security invariant」가 소유한다. 상류 `org.keycloak.admin.client.JacksonProvider` 를
# 그대로 등록하는 것은 오히려 필수라(타임아웃 주입이 자동 등록을 우회한다 — 같은 파일) 아래 패턴에 걸리면 안 된다 — 음성
# 대조가 그것도 본다.
#
# ⚠️ required `doc-facts` 잡에서 돈다(등록부 security-invariant-not-required · 2026-12-01). 별도 잡이던 시절에는 빨개져도
# 병합을 막지 못했다 — required 컨텍스트를 늘리면 저장소가 잠길 수 있어 그 잡에 접었다(.claude/rules/ci.md).
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$DIR/../.."

JKI_FORBIDDEN='activateDefaultTyping|enableDefaultTyping|@JsonTypeInfo|ContextResolver<'

# 추적 경로들(stdin) → JVM 메인 소스(줄마다). 다시 재는 명령과 같은 식이다:
#   git -c core.quotePath=false ls-tree -r --name-only <sha> | grep -cE '^(java|kotlin)/(.*/)?src/main/.*\.(java|kt)$'
# ⚠️ 초판 식은 `.*/src/main/` 이라 중간 디렉터리를 강제해 `kotlin/src/main/…` 을 통째로 놓쳤다 — 픽스처가 그 모양을 넣는다.
# ⚠️ `core.quotePath=false` 가 없으면 git 이 비ASCII 경로를 `"…\355…"` 로 인용해 `^(java|kotlin)/` 에서 빠진다(독립 리뷰 실측).
jki_sources() { grep -E '^(java|kotlin)/(.*/)?src/main/.*\.(java|kt)$' || true; }

# <뿌리> + 소스 경로(stdin, 뿌리 기준) → 금지 패턴을 담은 파일(줄마다) · 읽지 못한 파일은 `UNREADABLE:<경로>`.
# ⚠️ grep 의 2(읽기 실패)를 1(매치 없음)과 같이 받으면 「아무것도 안 읽었다」가 「위반 없음」 초록이 된다.
jki_hits() {
  while IFS= read -r _f; do
    [ -n "$_f" ] || continue
    _rc=0; grep -qE "$JKI_FORBIDDEN" "$1/$_f" 2>/dev/null || _rc=$?
    case "$_rc" in 0) printf '%s\n' "$_f" ;; 1) ;; *) printf 'UNREADABLE:%s\n' "$_f" ;; esac
  done
  return 0
}

# 공허 하한 — 고른 소스가 0 이면 「위반 없음」과 「아무것도 안 봤다」가 같은 초록이다. ⚠️ **60일 창의 최저 실측치**다
# (2026-09 — 2026-07-10 이후 618 커밋 전수의 최저 47). 이 코퍼스가 정당하게 그 아래로 줄면 같은 PR 에서 내린다.
JKI_MIN=47
jki_floor_ok() { [ "$1" -ge "$JKI_MIN" ]; }

# ── 음성 대조 — 판정기가 실제로 가르는가 ──────────────────────────────────────────
_tmp="$(mktemp -d)"
trap 'rm -rf "$_tmp"' EXIT
jki_fx() { _p="$1"; shift; mkdir -p "$_tmp/$(dirname "$_p")"; printf '%s\n' "$@" > "$_tmp/$_p"; }
jki_fx java/core/src/main/java/a/DefaultTyping.java 'class A { void f() { mapper.activateDefaultTyping(ptv); } }'
jki_fx java/core/src/main/java/a/EnableTyping.java 'class B { void f() { mapper.enableDefaultTyping(); } }'
jki_fx java/core/src/main/java/a/Poly.java '@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)' 'class C {}'
jki_fx kotlin/src/main/kotlin/a/Resolver.kt 'class R : ContextResolver<ObjectMapper> {'
jki_fx java/admin/src/main/java/a/AdminClient.java 'import org.keycloak.admin.client.JacksonProvider;' \
  'class D { void f() { builder.register(new JacksonProvider(), 100); } }'
jki_fx java/core/src/test/java/a/TypingTest.java 'class E { void f() { mapper.activateDefaultTyping(ptv); } }'
jki_fx harness/apps/java/src/main/java/a/App.java 'class F { void f() { mapper.activateDefaultTyping(ptv); } }'

_fx_src="$(cd "$_tmp" && find . -type f | sed 's:^\./::' | LC_ALL=C sort | jki_sources)"
assert_eq "java/admin/src/main/java/a/AdminClient.java java/core/src/main/java/a/DefaultTyping.java java/core/src/main/java/a/EnableTyping.java java/core/src/main/java/a/Poly.java kotlin/src/main/kotlin/a/Resolver.kt" \
  "$(printf '%s\n' "$_fx_src" | tr '\n' ' ' | sed 's/ *$//')" \
  "[Jackson 불변식] 픽스처 — 메인 소스만 고른다(kotlin/src/main 포함 · src/test · harness 제외)"
assert_eq "java/core/src/main/java/a/DefaultTyping.java java/core/src/main/java/a/EnableTyping.java java/core/src/main/java/a/Poly.java kotlin/src/main/kotlin/a/Resolver.kt" \
  "$(printf '%s\n' "$_fx_src" | jki_hits "$_tmp" | tr '\n' ' ' | sed 's/ *$//')" \
  "[Jackson 불변식] 픽스처 — 금지 넷을 하나씩 짚고, 상류 JacksonProvider 등록은 짚지 않는다"
assert_eq "UNREADABLE:java/core/src/main/java/a/Missing.java" \
  "$(printf '%s\n' java/core/src/main/java/a/Missing.java | jki_hits "$_tmp")" \
  "[Jackson 불변식] 픽스처 — 읽지 못한 소스는 「매치 없음」이 아니라 UNREADABLE 이다"
assert_fails jki_floor_ok 0
assert_ok jki_floor_ok "$JKI_MIN"

# ── 실제 트리 ─────────────────────────────────────────────────────────────────────
_src="$(git -C "$ROOT" -c core.quotePath=false ls-files -- java kotlin | jki_sources)"
_n_src="$(printf '%s\n' "$_src" | grep -c . || true)"
assert_eq "ok" "$(jki_floor_ok "$_n_src" && printf 'ok' || printf '%s' "$_n_src")" \
  "[Jackson 불변식] 훑은 JVM 메인 소스가 하한 ${JKI_MIN} 보다 적다 — 경로 규칙이 바뀌었나?"

assert_eq "" "$(printf '%s\n' "$_src" | jki_hits "$ROOT" | tr '\n' ' ' | sed 's/ *$//')" \
  "[Jackson 불변식] SDK 소스가 default/polymorphic typing 을 켜거나 자체 Jackson provider(ContextResolver)를 등록한다(UNREADABLE 은 읽기 실패) — .claude/rules/java.md 「Security invariant」"

assert_report
