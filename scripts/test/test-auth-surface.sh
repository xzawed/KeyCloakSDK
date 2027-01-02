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

# (d2) Ruby — 중첩 클래스의 공개 def · attr_reader 는 AuthClient 표면이 아니다(직속만). 대조군은 (d) 의 「private 위」.
fresh
sed -i 's/^    def initialize(config:/    class ZzNested\n      attr_reader :zz_attr\n\n      def zz_nested\n        nil\n      end\n    end\n\n&/' "$W/ruby/lib/keycloak_sdk/auth_client.rb"
landed ruby/lib/keycloak_sdk/auth_client.rb "def zz_nested" "Ruby 중첩 클래스"
run "$W"
assert_eq "0" "$_rc" "[Ruby 중첩 클래스] 세지 않아야 한다 — 출력: $_out"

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

# (e2) Rust 엔드포인트 — `self` 없는 연관 함수(팩터리)는 세지 않는다. 대조군: `&self` 접근자는 운다.
fresh
sed -i 's/^    pub fn issuer(&self) -> String {/    pub fn zz_factory(x: u8) -> u8 {\n        x\n    }\n&/' "$W/rust/src/oidc.rs"
landed rust/src/oidc.rs "pub fn zz_factory(x: u8)" "Rust 팩터리"
run "$W"
assert_eq "0" "$_rc" "[Rust 팩터리] 세지 않아야 한다 — 출력: $_out"
fresh
sed -i 's/^    pub fn issuer(&self) -> String {/    pub fn zz_accessor(\&self) -> u8 {\n        0\n    }\n&/' "$W/rust/src/oidc.rs"
landed rust/src/oidc.rs "pub fn zz_accessor(&self)" "Rust 접근자"
run "$W"
assert_eq "1" "$_rc" "[Rust 접근자 · 대조군] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Rust OIDC endpoint fields: zz_accessor is public in rust/src/oidc.rs but not declared" "[Rust 접근자] 고정 문구"

# (e3) Rust 인증 기능 — 여러 줄 서명에서도 가른다: `Self` 를 돌려주는 생성자는 세지 않고, 대조군인 `&self` 메서드와 생성자가
# 아닌 정적 함수는 운다.
fresh
sed -i 's/^    pub fn create_authorization_request(&self)/    pub fn zz_ctor(\n        x: u8,\n    ) -> Result<Self> {\n        todo!()\n    }\n&/' "$W/rust/src/auth.rs"
landed rust/src/auth.rs "pub fn zz_ctor(" "Rust 생성자"
run "$W"
assert_eq "0" "$_rc" "[Rust 생성자] 세지 않아야 한다 — 출력: $_out"
fresh
sed -i 's/^    pub fn create_authorization_request(&self)/    pub async fn zz_op(\n        \&self,\n        x: u8,\n    ) -> u8 {\n        x\n    }\n&/' "$W/rust/src/auth.rs"
landed rust/src/auth.rs "pub async fn zz_op(" "Rust 여러 줄 메서드"
run "$W"
assert_eq "1" "$_rc" "[Rust 여러 줄 메서드 · 대조군] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Rust Auth operations: zz_op is public in rust/src/auth.rs but not declared" "[Rust 여러 줄 메서드] 고정 문구"
fresh
sed -i 's/^    pub fn create_authorization_request(&self)/    pub fn zz_static(verifier: \&str) -> String {\n        verifier.to_owned()\n    }\n&/' "$W/rust/src/auth.rs"
landed rust/src/auth.rs "pub fn zz_static(verifier: &str)" "Rust 정적 함수"
run "$W"
assert_eq "1" "$_rc" "[Rust 정적 함수 · 대조군] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Rust Auth operations: zz_static is public in rust/src/auth.rs but not declared" "[Rust 정적 함수] 고정 문구"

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

# ── PM 리뷰가 probe.sh 로 잰 거짓 음성(SILENT) — 고치기 전에 이 칸들이 빨갰다 ──────────────────────────────────
RB=ruby/lib/keycloak_sdk/auth_client.rb

# (G2) Rust — 두 번째 `impl AuthClient` 블록의 pub fn 도 공개다(첫 블록만 읽으면 놓친다).
fresh
printf '\nimpl AuthClient {\n    pub fn zz_extra(&self) {}\n}\n' >> "$W/rust/src/auth.rs"
landed rust/src/auth.rs "pub fn zz_extra(" "G2 Rust 둘째 impl"
run "$W"
assert_eq "1" "$_rc" "[G2 Rust 둘째 impl] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Rust Auth operations: zz_extra is public in rust/src/auth.rs but not declared" "[G2 Rust 둘째 impl] 고정 문구"

# (G3) Ruby — `private` 뒤의 맨 `public` 줄은 가시성을 다시 연다.
fresh
sed -i 's/^    private$/    private\n\n    public\n\n    def zz_visible\n      nil\n    end\n\n    private/' "$W/$RB"
landed "$RB" "def zz_visible" "G3 Ruby public 재개"
run "$W"
assert_eq "1" "$_rc" "[G3 Ruby public 재개] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Ruby Auth operations: zz_visible is public in $RB but not declared" "[G3 Ruby public 재개] 고정 문구"

# (G4) Ruby — 공개 구간의 attr_reader · attr_accessor 는 연산 표에서도 공개 이름이다.
fresh
sed -i 's/^    def initialize(/    attr_reader :zz_extra\n    attr_accessor :zz_acc\n\n&/' "$W/$RB"
landed "$RB" "attr_accessor :zz_acc" "G4 Ruby attr"
run "$W"
assert_eq "1" "$_rc" "[G4 Ruby attr] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Ruby Auth operations: zz_extra is public in $RB but not declared" "[G4 Ruby attr] attr_reader"
assert_contains "$_out" "auth-surface: Ruby Auth operations: zz_acc is public in $RB but not declared" "[G4 Ruby attr] attr_accessor"

# (G5) C# — AuthClient 의 공개 속성(`=>` · `{ get`)도 공개 이름이다.
CS=dotnet/src/Xzawed.Keycloak.Sdk/AuthClient.cs
fresh
sed -i 's/^    public AuthorizationRequest CreateAuthorizationRequest(/    public string ZzExtra => "";\n    public string ZzProp { get; } = "";\n&/' "$W/$CS"
landed "$CS" "public string ZzProp { get; }" "G5 C# 속성"
run "$W"
assert_eq "1" "$_rc" "[G5 C# 속성] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: .NET Auth operations: ZzExtra is public in $CS but not declared" "[G5 C# 속성] =>"
assert_contains "$_out" "auth-surface: .NET Auth operations: ZzProp is public in $CS but not declared" "[G5 C# 속성] { get"

# (G6) Ruby — def 뒤의 `private :name` 은 그 이름을 비공개로 만든다(선언된 access_token → 「선언했는데 없음」).
fresh
sed -i '/^    def access_token$/,/^    end$/ s/^    end$/    end\n    private :access_token/' "$W/$RB"
landed "$RB" "private :access_token" "G6 Ruby private :name"
run "$W"
assert_eq "1" "$_rc" "[G6 Ruby private :name] exit 1 — 출력: $_out"
assert_contains "$_out" "auth-surface: Ruby Auth operations: access_token is declared but not found in $RB" "[G6 Ruby private :name] 고정 문구"

# (G7) 문서 — 표 제목이 둘이면 앞의 것이 뒤의 표를 가린다. 실패해야 한다.
fresh
printf '\n## Auth operations\n' >> "$W/$DOC_REL"
assert_eq "2" "$(grep -c '^## Auth operations$' "$W/$DOC_REL")" "[G7 중복 제목] 변이가 앉았다"
run "$W"
assert_eq "1" "$_rc" "[G7 중복 제목] exit 1 — 출력: $_out"
assert_contains "$_out" 'auth-surface: docs/reference/auth-surface.md: "## Auth operations" heading appears 2 times' "[G7 중복 제목] 고정 문구"

# --langs 는 아홉 언어를 낸다(test-lang-universe.sh 가 트리와 분할로 대조한다 — 여기선 꼴만).
assert_eq "9" "$(node "$GUARD" --langs | grep -c '^covered ')" "[--langs] 아홉 줄"

assert_report
