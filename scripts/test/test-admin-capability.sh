#!/usr/bin/env sh
# Admin capability matrix의 U(update) 열 — 표 45셀 ↔ 아홉 언어 소스.
#
# 왜 U만인가: C/G/L 이름은 언어마다 갈린다(PHP `import`·`all`, Ruby `list`,
# Java `findByClientId`/`search`). 정규식이 문맥 없이 수렴하지 않아 225셀은
# 만들지 않는다. U는 `update`/`Update`/`UpdateAsync`/`update_<resource>`로
# 아홉이 모이고, 이번 세션에 실제로 드리프트한 축이다(README 거짓, PHP 0/5→5/5).
#
# 이 파일이 생긴 이유: 표가 권위였는데 자기는 무보호였다
# (`grep -rln "capability matrix\|C G L U D" scripts/` → 0).
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$DIR/../.."
GUARD="$DIR/../check-admin-capability.mjs"
DOC="$ROOT/docs/reference/admin-capability.md"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# 정상 트리: 표와 소스가 맞으면 통과해야 한다.
assert_ok node "$GUARD" "$ROOT"

# 가드가 실제로 45셀을 봤는지 — 추출이 0건으로 떨어져도 초록이 되는 공허를 막는다.
out="$(node "$GUARD" "$ROOT" 2>&1 || true)"
assert_contains "$out" "checked 45" "가드가 45셀을 봤다고 보고해야 한다"

# ---------------------------------------------------------------------------
# 표 변이는 복사본에서만 한다(원본을 만지지 않으면 복원 자체가 없다).
# ---------------------------------------------------------------------------
flip_u() { # $1=언어표시 $2=present|absent  $3=out
  node "$DIR/fixtures/admin-capability/flip-u.mjs" "$DOC" "$1" "$2" > "$3"
}

# (a) PHP users U 를 부재로 바꾸면 — 소스에는 update 가 있으므로 — 실패해야 한다.
flip_u "PHP" absent "$TMP/php-u-absent.md"
assert_fails node "$GUARD" "$ROOT" --doc="$TMP/php-u-absent.md"

# (b) 반대 방향: 표가 present 인데 소스에 선언이 없으면 실패해야 한다.
#
# ⚠️ 예전엔 "Rust U를 present로 뒤집는다"로 이 방향을 냈다. Rust가 25/25가 되면서
# 그 변이는 더 이상 거짓이 아니게 됐고 이 케이스가 조용히 공허해졌다(CI가 잡았다).
# 아홉이 전부 25/25인 지금 이 방향은 **소스를 건드려야만** 표현된다 — 그래서 소스를
# 임시 트리에 복제하고 거기서 선언을 지운다. 원본 트리는 만지지 않는다.
#
# 경로 목록은 가드가 스스로 낸다(--print-sources). 여기 손으로 적으면 2차 정의 자리가
# 생겨, 소스가 옮겨갔을 때 테스트만 낡는다.
FAKE="$TMP/root"
node "$GUARD" "$ROOT" --print-sources | while IFS= read -r rel; do
  mkdir -p "$FAKE/$(dirname "$rel")"
  cp "$ROOT/$rel" "$FAKE/$rel"
done

# 대조군: 복제 자체는 변이가 아니다 — 손대지 않은 복제본은 통과해야 한다.
# (이게 없으면 아래 실패가 "선언을 지워서"인지 "복제가 깨져서"인지 구분되지 않는다.)
assert_ok node "$GUARD" "$FAKE" --doc="$DOC"

# rust의 update_user 선언만 지운다 → Rust users.U 는 표=present, 소스=absent.
sed -i.bak 's/pub async fn update_user/pub async fn update_user_REMOVED_BY_TEST/' \
  "$FAKE/rust/src/admin.rs"
rm -f "$FAKE/rust/src/admin.rs.bak"
assert_fails node "$GUARD" "$FAKE" --doc="$DOC"

# ---------------------------------------------------------------------------
# ⚠️ **선언을 세는가, 글자를 세는가**(등록부 `guard-probes-count-mentions-not-declarations`).
# 한 언어의 update 선언 줄을 주석으로 바꾸면 선언은 사라지고 그 글자는 남는다 — 가드는 그 언어의 다섯 셀을
# 「소스에 없음」으로 내야 한다. 실측(2026-11-17, 고치기 전): node 는 `async` 가 선택이라 호출 · 주석의 `update(`
# 한 글자로도 선언으로 셌다(probe.sh: 선언 이름을 바꾸고 주석에 `raw().users.update(` 를 남긴 변이 SILENT, 남기지
# 않으면 CAUGHT). 파일 목록은 가드가 낸다(--print-sources) — 언어는 경로의 첫 조각이다.
# ---------------------------------------------------------------------------
# ⚠️ 소스는 한 번만 복사하고 언어마다 `cp -R` 하나 · `sed` 하나로 바꾼다 — 언어마다 파일을 하나씩 복사하면 Windows 에서
# 이 시험 하나가 5 분이었다(프로세스 생성이 비싸다, 실측 2026-11-17).
node "$GUARD" "$ROOT" --print-sources > "$TMP/sources"
cut -d/ -f1 "$TMP/sources" | sort -u > "$TMP/langs"
assert_eq "9" "$(grep -c . "$TMP/langs")" "--print-sources 가 아홉 언어 디렉터리를 낸다(전제)"
BASE="$TMP/base"
while IFS= read -r rel; do
  mkdir -p "$BASE/$(dirname "$rel")"
  cp "$ROOT/$rel" "$BASE/$rel"
done < "$TMP/sources"
while IFS= read -r L; do
  CM='//'
  case "$L" in python | ruby) CM='#' ;; esac
  M="$TMP/mention-$L"
  cp -R "$BASE" "$M"
  grep "^$L/" "$TMP/sources" | sed "s#^#$M/#" |
    xargs sed -i.bak -E "s@^([[:space:]]*)(.*[Uu]pdate[A-Za-z_]*[[:space:]]*\\()@\\1$CM \\2@"
  _o="$(node "$GUARD" "$M" --doc="$DOC" 2>&1)" && _rc=0 || _rc=$?
  assert_eq "fail 5" "$([ "$_rc" -ne 0 ] && echo fail || echo pass) $(printf '%s\n' "$_o" | grep -c 'source=absent')" \
    "$L: 선언 줄을 주석으로 바꾸면 그 언어의 다섯 U 셀이 「소스에 없음」이다(주석 속 글자를 선언으로 세면 안 된다)"
done < "$TMP/langs"

# 대조군: U가 아닌 C 열만 뒤집으면 이 가드는 통과해야 한다(스코프가 U뿐임을 고정).
node "$DIR/fixtures/admin-capability/flip-c.mjs" "$DOC" "Java" > "$TMP/java-c-absent.md"
assert_ok node "$GUARD" "$ROOT" --doc="$TMP/java-c-absent.md"

# 표를 지우면 침묵 통과가 아니라 실패해야 한다.
: > "$TMP/empty.md"
assert_fails node "$GUARD" "$ROOT" --doc="$TMP/empty.md"

# 언어 행이 빠지면 실패(9행 미만). Direct coverage 안의 행만 지운다.
# ⚠️ 이 슬라이싱은 표가 `getting-started.md` 안에 있던 시절의 유산이 아니다 — 그때는 파일
# 앞쪽 런타임 표에도 `**PHP**` 가 있어 첫 히트를 지우면 변이가 공허했다. 표를 전용 파일로
# 옮긴 지금도 유지하는 이유는, 같은 파일에 두 번째 `**PHP**` 행이 생기는 순간 변이가 다시
# 공허해지기 때문이다(조준을 위치가 아니라 구조에 건다).
node -e "
const fs = require('fs');
const t = fs.readFileSync(process.argv[1], 'utf8');
const start = t.indexOf('### Direct coverage');
if (start < 0) { console.error('no Direct coverage'); process.exit(2); }
const head = t.slice(0, start);
const rest = t.slice(start).replace(/^\| \*\*PHP\*\*.*$/m, '');
fs.writeFileSync(process.argv[2], head + rest);
" "$DOC" "$TMP/no-php.md"
assert_fails node "$GUARD" "$ROOT" --doc="$TMP/no-php.md"

# ---------------------------------------------------------------------------
# Scope 선언 — 문서의 admin-scope 마커 사이 「파사드 밖」 패밀리를 어느 언어 파사드도 감싸지 않는다
# (등록부 admin-family-scope-undeclared). 공허 방지: 실제 트리가 몇 패밀리 × 몇 파일을 봤는지 보고해야 한다.
# ---------------------------------------------------------------------------
assert_contains "$out" "0 wrapped" "가드가 Scope 대조를 돌렸다고 보고해야 한다"
assert_not_contains "$out" "× 0 facade files" "Scope 대조가 파사드 파일 0 개를 보면 공허하다"

# 심은 접근자 하나 → 실패(종료 코드 + 그 패밀리 · 그 파일을 지목). 언어마다 그 언어의 꼴로 하나씩 —
# Rust 평평한 `list_<family>` · node camel · .NET Pascal · python snake. BASE 를 복제해 한 줄만 덧붙인다.
plant() { # $1=이름 $2=rel $3=줄 $4=기대 패밀리
  P="$TMP/plant-$1"
  cp -R "$BASE" "$P"
  mkdir -p "$(dirname "$P/$2")"
  printf '%s\n' "$3" >> "$P/$2"
  _o="$(node "$GUARD" "$P" --doc="$DOC" 2>&1)" && _rc=0 || _rc=$?
  assert_eq "fail" "$([ "$_rc" -ne 0 ] && echo fail || echo pass)" "$1: 파사드가 범위 밖 패밀리를 감싸면 실패해야 한다"
  assert_contains "$_o" "out-of-scope family \"$4\"" "$1: 실패가 그 패밀리를 지목해야 한다"
  assert_contains "$_o" "$2" "$1: 실패가 그 파일을 지목해야 한다"
}
plant rust rust/src/admin.rs '    pub async fn list_identity_providers(&self) {}' "identity providers"
plant node node/src/admin/users.ts '  async clientScopes() {}' "client scopes"
plant dotnet dotnet/src/Xzawed.Keycloak.Sdk/Admin/UsersResource.cs '    public Task GetOrganizationsAsync() => null;' "organizations"
plant python python/src/keycloak_sdk/aio/admin/users.py '    async def get_server_info(self): ...' "server info"
plant ssf go/admin_users.go 'func (r *UsersResource) Ssf() {}' "shared signals (SSF)"
# 독립 리뷰(Grok)가 찾은 거짓 초록 — 고치기 전에 전부 통과했다.
# (1) 괄호 속 약어의 대문자 꼴: 소문자로 접어 `ssf` · `Ssf` 만 만들었다.
plant acro-go go/admin_users.go 'func (r *UsersResource) GetSSF() {}' "shared signals (SSF)"
plant acro-rust rust/src/admin.rs '    pub async fn list_SSF(&self) {}' "shared signals (SSF)"
plant acro-dotnet dotnet/src/Xzawed.Keycloak.Sdk/Admin/UsersResource.cs '    private SSFClient _s;' "shared signals (SSF)"
# (2) 케밥 경로 조각: Ruby · .NET · Rust · PHP 파사드는 Admin REST 경로를 문자열로 조립한다(여러 낱말 패밀리만).
plant kebab-ruby ruby/lib/keycloak_sdk/admin/users.rb '    PATH = "/identity-provider/instances"' "identity providers"
plant kebab-php php/src/Admin/UsersResource.php '    private const P = "identity-providers";' "identity providers"
plant kebab-dotnet dotnet/src/Xzawed.Keycloak.Sdk/Admin/UsersResource.cs '    const string P = "admin/realms/x/shared-signals";' "shared signals (SSF)"
# (3) 앞에 대문자 연속이 붙은 Pascal 꼴(여러 낱말 패밀리).
plant upper-run kotlin/src/main/kotlin/io/github/xzawed/keycloak/admin/Users.kt 'internal class HTTPIdentityProvider' "identity providers"
# (4) Rust 하위 모듈 디렉터리 — `rust/src/admin/` 아래 새 파일.
plant rust-nested rust/src/admin/identity.rs 'pub async fn list_identity_providers() {}' "identity providers"

# 대조군: 같은 식별자가 주석 줄에만 있으면 감싼 것이 아니다 — 통과해야 한다.
C="$TMP/plant-comment"
cp -R "$BASE" "$C"
printf '%s\n' '// use raw().identityProviders for identity providers' >> "$C/node/src/admin/users.ts"
assert_ok node "$GUARD" "$C" --doc="$DOC"

# 대조군: 경계 — `encodeURIComponent` 는 `components` 패밀리가 아니다(앞이 대문자인 Pascal 꼴은 거른다).
C="$TMP/plant-boundary"
cp -R "$BASE" "$C"
printf '%s\n' 'const x = encodeURIComponent("a")' >> "$C/node/src/admin/users.ts"
assert_ok node "$GUARD" "$C" --doc="$DOC"

# 새 파일로 온 패밀리도 잡는다(디렉터리를 보지 파일 목록을 보지 않는다).
C="$TMP/plant-newfile"
cp -R "$BASE" "$C"
printf '%s\n' 'export {}' > "$C/node/src/admin/identityProviders.ts"
assert_fails node "$GUARD" "$C" --doc="$DOC"

# 마커를 지우면 침묵 통과가 아니라 실패.
sed 's#<!-- admin-scope:out-of-facade -->##' "$DOC" > "$TMP/no-scope-marker.md"
_o="$(node "$GUARD" "$ROOT" --doc="$TMP/no-scope-marker.md" 2>&1)" && _rc=0 || _rc=$?
assert_eq "fail" "$([ "$_rc" -ne 0 ] && echo fail || echo pass)" "Scope 마커가 없으면 실패해야 한다"
assert_contains "$_o" "admin-scope" "마커 실패가 마커를 지목해야 한다"

# 목록이 비면 실패(공허한 선언).
awk '/<!-- admin-scope:out-of-facade -->/{print;skip=1;next} /<!-- \/admin-scope -->/{skip=0} !skip' "$DOC" > "$TMP/empty-scope.md"
_o="$(node "$GUARD" "$ROOT" --doc="$TMP/empty-scope.md" 2>&1)" && _rc=0 || _rc=$?
assert_eq "fail" "$([ "$_rc" -ne 0 ] && echo fail || echo pass)" "Scope 목록이 비면 실패해야 한다"
assert_contains "$_o" "is empty" "빈 목록 실패가 그 이유를 말해야 한다"

assert_report
