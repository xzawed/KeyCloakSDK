#!/usr/bin/env sh
# Auth surface reference(docs/reference/auth-surface.md)의 두 표 ↔ 아홉 언어 소스 — check-auth-surface.mjs 의 자가테스트.
#
# 겨누는 것: (1) 실트리가 통과한다 · (2) 선언 없는 공개 이름이 운다(소스 쪽 추가 · 문서 쪽 삭제 둘 다) · (3) 선언했는데
# 소스에 없는 이름이 운다 · (4) 가시성 규칙이 산다(Ruby `private` 아래 · Kotlin `internal fun` 은 세지 않고, 그 바로 옆
# 대조군 — 같은 이름을 공개 자리에 두면 — 은 운다) · (5) Python aio 미러가 sync 와 갈리면 운다 · (6) 추출 0 은 통과가 아니라
# 실패다. 모든 음성 칸은 **종료 코드 1**과 고정 문구를 함께 단언한다(문구만 보면 `|| true` 로 꺼져도 초록이다).
#
# 변이는 임시 트리에서만 한다. 그 트리의 파일 목록은 가드가 낸다(`--print-sources`) — 여기 손으로 적으면 2차 정의 자리다.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$DIR/../.."
GUARD="$DIR/../check-auth-surface.mjs"
DOC_REL="docs/reference/auth-surface.md"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

run() { _out="$(node "$GUARD" "$@" 2>&1)" && _rc=0 || _rc=$?; }

# ── 실트리 ─────────────────────────────────────────────────────────────────────────────────────
run "$ROOT"
assert_eq "0" "$_rc" "[실트리] 표와 소스가 맞아야 한다 — 출력: $_out"
assert_contains "$_out" "auth-surface: OK (" "[실트리] 통과 줄"
assert_contains "$_out" "names across 9 languages)" "[실트리] 아홉 언어를 봤다고 말해야 한다"

# ── 임시 트리 — 소스 + 문서를 한 번만 복사하고 칸마다 `cp -R` 한다(Windows 에서 파일마다 복사하면 느리다) ──────────
BASE="$TMP/base"
node "$GUARD" "$ROOT" --print-sources > "$TMP/sources"
assert_ok test -s "$TMP/sources"
while IFS= read -r rel; do
  mkdir -p "$BASE/$(dirname "$rel")"
  cp "$ROOT/$rel" "$BASE/$rel"
done < "$TMP/sources"
mkdir -p "$BASE/docs/reference"
cp "$ROOT/$DOC_REL" "$BASE/$DOC_REL"

W="$TMP/w"
fresh() { rm -rf "$W"; cp -R "$BASE" "$W"; }
# 변이가 실제로 앉았는가 — 안 앉은 변이의 「통과」는 가시성 규칙의 증거가 아니다(probe.sh 의 exit 2 와 같은 부류).
landed() { # $1=파일(W 상대) $2=고정 문자열 $3=칸
  assert_eq "yes" "$(grep -qF -- "$2" "$W/$1" && echo yes || echo no)" "[$3] 변이가 앉지 않았다: $2"
}

# 대조군: 손대지 않은 복제는 통과한다(아래 실패가 「변이 때문」인지 「복제가 깨져서」인지 가른다).
fresh
run "$W"
assert_eq "0" "$_rc" "[복제 대조군] 손대지 않은 임시 트리는 통과해야 한다 — 출력: $_out"

# (a) 소스에 선언 없는 공개 메서드를 더한다(PHP) → exit 1 · 고정 문구.
fresh
sed -i 's/^    public function logoutUrl(/    public function zzExtra(): void {}\n&/' "$W/php/src/AuthClient.php"
landed php/src/AuthClient.php "public function zzExtra()" "PHP 추가"
run "$W"
assert_eq "1" "$_rc" "[소스 추가] 선언 없는 공개 메서드는 exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: PHP Auth operations: zzExtra is public in php/src/AuthClient.php but not declared in docs/reference/auth-surface.md" "[소스 추가] 고정 문구"

# (b) 문서에서 선언을 지운다(PHP logoutUrl → —) → 같은 방향의 실패.
fresh
sed -i 's/| `logoutUrl` |/| — |/' "$W/$DOC_REL"
assert_not_contains "$(cat "$W/$DOC_REL")" '`logoutUrl`' "[문서 삭제] 변이가 앉았다"
run "$W"
assert_eq "1" "$_rc" "[문서 삭제] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: PHP Auth operations: logoutUrl is public in php/src/AuthClient.php but not declared in docs/reference/auth-surface.md" "[문서 삭제] 고정 문구"

# (b2) 엔드포인트 표도 같은 규칙이다(Kotlin userinfo 선언을 지운다).
fresh
sed -i 's/| `userinfo` |/| — |/' "$W/$DOC_REL"
run "$W"
assert_eq "1" "$_rc" "[엔드포인트 문서 삭제] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Kotlin OIDC endpoint fields: userinfo is public in kotlin/src/main/kotlin/io/github/xzawed/keycloak/oidc.kt but not declared in docs/reference/auth-surface.md" "[엔드포인트 문서 삭제] 고정 문구"

# (c) 선언한 이름을 소스에서 지운다(Go Close 를 비공개로) → declared but not found.
fresh
sed -i 's/^func (a \*AuthClient) Close() error/func (a *AuthClient) closeRemoved() error/' "$W/go/auth.go"
landed go/auth.go "closeRemoved()" "Go 삭제"
run "$W"
assert_eq "1" "$_rc" "[소스 삭제] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Go Auth operations: Close is declared but not found in go/*.go" "[소스 삭제] 고정 문구"

# (d) Ruby — 맨 `private` 아래의 def 는 세지 않는다. 대조군: 같은 def 를 그 위에 두면 운다.
fresh
sed -i 's/^    private$/    private\n\n    def zz_hidden\n      nil\n    end/' "$W/ruby/lib/keycloak_sdk/auth_client.rb"
landed ruby/lib/keycloak_sdk/auth_client.rb "def zz_hidden" "Ruby private 아래"
run "$W"
assert_eq "0" "$_rc" "[Ruby private 아래] 세지 않아야 한다 — 출력: $_out"
fresh
sed -i 's/^    private$/    def zz_hidden\n      nil\n    end\n\n    private/' "$W/ruby/lib/keycloak_sdk/auth_client.rb"
landed ruby/lib/keycloak_sdk/auth_client.rb "def zz_hidden" "Ruby private 위"
run "$W"
assert_eq "1" "$_rc" "[Ruby private 위 · 대조군] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Ruby Auth operations: zz_hidden is public in ruby/lib/keycloak_sdk/auth_client.rb but not declared" "[Ruby private 위] 고정 문구"
# 선언된 access_token 을 private 아래로 옮기면 「선언했는데 없음」이다.
fresh
sed -i '/^    def access_token$/,/^    end$/d' "$W/ruby/lib/keycloak_sdk/auth_client.rb"
sed -i 's/^    private$/    private\n\n    def access_token\n      nil\n    end/' "$W/ruby/lib/keycloak_sdk/auth_client.rb"
assert_eq "1" "$(grep -c '^    def access_token$' "$W/ruby/lib/keycloak_sdk/auth_client.rb")" "[Ruby 옮김] 변이가 앉았다(def 하나)"
run "$W"
assert_eq "1" "$_rc" "[Ruby 옮김] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Ruby Auth operations: access_token is declared but not found in ruby/lib/keycloak_sdk/auth_client.rb" "[Ruby 옮김] 고정 문구"

# (e) Kotlin — `internal fun` 은 세지 않는다. 대조군: 수식어 없는 `fun` 은 기본 공개라 운다.
K=kotlin/src/main/kotlin/io/github/xzawed/keycloak/auth.kt
fresh
sed -i 's/^    private fun ensureValidator(/    internal fun zzInternal(): Int = 0\n&/' "$W/$K"
landed "$K" "internal fun zzInternal()" "Kotlin internal"
run "$W"
assert_eq "0" "$_rc" "[Kotlin internal] 세지 않아야 한다 — 출력: $_out"
fresh
sed -i 's/^    private fun ensureValidator(/    fun zzDefault(): Int = 0\n&/' "$W/$K"
landed "$K" "fun zzDefault()" "Kotlin 기본 공개"
run "$W"
assert_eq "1" "$_rc" "[Kotlin 기본 공개 · 대조군] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Kotlin Auth operations: zzDefault is public in $K but not declared" "[Kotlin 기본 공개] 고정 문구"

# (f) Python aio 미러가 갈린다(aclose 이름을 바꾼다) → 자기 문구로 운다.
fresh
sed -i 's/^    async def aclose(/    async def aclose_x(/' "$W/python/src/keycloak_sdk/aio/auth.py"
landed python/src/keycloak_sdk/aio/auth.py "async def aclose_x(" "Python aio"
run "$W"
assert_eq "1" "$_rc" "[Python aio] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Python aio: aclose_x is public in python/src/keycloak_sdk/aio/auth.py" "[Python aio] 미러에만 있는 이름"
assert_contains "$_out" "auth-surface: Python aio: aclose is public in the sync AuthClient" "[Python aio] 미러에 없는 이름"

# (g) 추출 0 — 클래스 · 타입을 못 찾으면 통과가 아니라 실패다. Go 엔드포인트는 공개 이름이 원래 0 이라 선언 수로 센다.
fresh
sed -i 's/^final class AuthClient$/final class AuthClientRenamed/' "$W/php/src/AuthClient.php"
landed php/src/AuthClient.php "class AuthClientRenamed" "PHP 0"
run "$W"
assert_eq "1" "$_rc" "[추출 0 · PHP] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: PHP Auth operations: extracted nothing from php/src/AuthClient.php (extractor broken?)" "[추출 0 · PHP] 고정 문구"
fresh
sed -i 's/^type endpoints struct {/type endpointz struct {/' "$W/go/oidc.go"
landed go/oidc.go "type endpointz struct" "Go 0"
run "$W"
assert_eq "1" "$_rc" "[추출 0 · Go 엔드포인트] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Go OIDC endpoint fields: extracted nothing from go/*.go (extractor broken?)" "[추출 0 · Go] 고정 문구"

# --langs 는 아홉 언어를 낸다(test-lang-universe.sh 가 트리와 분할로 대조한다 — 여기선 꼴만).
assert_eq "9" "$(node "$GUARD" --langs | grep -c '^covered ')" "[--langs] 아홉 줄"

assert_report
