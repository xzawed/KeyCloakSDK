#!/usr/bin/env sh
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
FIX="$DIR/fixtures/doc-guard"
GUARD="$DIR/../check-docs.mjs"
TMP="$(mktemp -d)"
T4=""
trap 'rm -rf "$TMP" ${T4:+"$T4"}' EXIT

# 정상 픽스처는 통과해야 한다.
cp -r "$FIX/." "$TMP/"
assert_ok node "$GUARD" "$TMP"

# 변이 1: 문서의 값을 훼손하면 실패해야 한다.
cp -r "$FIX/." "$TMP/"
sed -i 's/| 1\.2\.3 |/| 9.9.9 |/' "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP"

# 변이 2: 표를 지우면 min 미달로 실패해야 한다(침묵 금지).
cp -r "$FIX/." "$TMP/"
sed -i '/org.example/d' "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP"

# 변이 3: 소스를 비우면 실패해야 한다.
cp -r "$FIX/." "$TMP/"
: > "$TMP/src/build.gradle.kts"
assert_fails node "$GUARD" "$TMP"

# ---- Defect 1: 앵커는 바로 뒤 표만 소유한다 ----
# 앵커 바로 다음 줄이 산문이고, 그 뒤에 (min을 충족하는) 디코이 표가 오고,
# 그보다 더 뒤에 실제로 드리프트된 진짜 표가 있는 문서. 구버전은 산문·디코이
# 표를 건너뛰어 디코이를 "앵커의 표"로 오인해 통과(0종료)하고 진짜 드리프트
# (Beta 9.9.9)는 검사하지 않는다 — 고친 버전은 앵커 직후가 표가 아니므로
# "앵커 뒤에 표가 없다"로 즉시 잡아야 한다(침묵 통과 금지).
cp -r "$FIX/." "$TMP/"
cat > "$TMP/ok.md" <<'EOF'
# fixture

<!-- doc-guard: kind=dep source=src/build.gradle.kts min=2 -->
앵커 바로 다음 줄에 산문이 온다 — 표가 아니다.

| 무관한 항목 | 좌표 | 버전 |
|---|---|---|
| Alpha decoy | `org.example:alpha` | 1.2.3 |
| Beta decoy | `org.example:beta` | 4.5.6 |

| 이름 | 좌표 | 버전 |
|---|---|---|
| Alpha | `org.example:alpha` | 1.2.3 |
| Beta | `org.example:beta` | 9.9.9 |
EOF
assert_fails node "$GUARD" "$TMP"

# ---- Defect 2: min= 은 1 이상의 정수만 허용한다 ----
# min=0: 표를 완전히 비워도(추출 0건) "0 < 0"은 거짓이라 통과해선 안 된다
# ("추출이 0건으로 떨어짐" 탐지기를 min=0이 무력화하는 정확한 시나리오).
cp -r "$FIX/." "$TMP/"
sed -i 's/min=2/min=0/' "$TMP/ok.md"
sed -i '/org.example/d' "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP"

# min=oops: 표가 멀쩡해도 숫자가 아닌 min 값 자체를 거부해야 한다
# ("checked < NaN"은 항상 거짓이라 구버전은 침묵 통과한다).
cp -r "$FIX/." "$TMP/"
sed -i 's/min=2/min=oops/' "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP"

# ---- Defect 3~5: 확장된 픽스처(pom 리액터·package-lock.json·펜스 앵커)가
# 전부 통과해야 한다. 구버전은 pom-reactor.md(단일파일 파싱이라 좌표를 못 찾음)와
# fenced.md(펜스 안 앵커를 진짜로 오인해 존재하지 않는 소스 추출 실패)에서
# 거짓 FAIL을 낸다. ----
cp -r "$FIX/." "$TMP/"
assert_ok node "$GUARD" "$TMP"

# Defect 3 드리프트 확인: 리액터 해석이 비교 자체를 무력화하지 않는다
# (부모 pom의 property + 자식 pom의 dependency를 정확히 병합해도, 문서 값이
# 실제와 다르면 여전히 잡혀야 한다).
cp -r "$FIX/." "$TMP/"
sed -i 's/| 2\.0\.0 |/| 9.9.9 |/' "$TMP/pom-reactor.md"
assert_fails node "$GUARD" "$TMP"

# Defect 4 드리프트 확인: package-lock.json에서 뽑은 해석된 버전도 실제로 대조된다.
cp -r "$FIX/." "$TMP/"
sed -i 's/| 3\.2\.1 |/| 9.9.9 |/' "$TMP/npm-lock.md"
assert_fails node "$GUARD" "$TMP"

# ---- Fix A: 앵커 문법 자체를 설명하는 산문은 앵커로 파싱되면 안 된다 ----
# 앵커 앞뒤에 다른 텍스트가 함께 있는 줄은 선언이 아니라 설명이다. 구버전은
# 이런 줄에서도 doc-guard 정규식이 매치해 `source=<경로>`(플레이스홀더 문자
# 그대로) 추출을 시도하다 ENOENT로 죽는다 — 고친 버전은 trim한 줄 전체가
# 앵커 문법과 정확히 일치할 때만 선언으로 인정해 이 줄들을 조용히 건너뛴다.
cp -r "$FIX/." "$TMP/"
cat > "$TMP/prose.md" <<'EOF'
# prose fixture

- Produces: 앵커 문법 `<!-- doc-guard: kind=dep source=<경로> min=<정수> -->` + 뒤따르는 마크다운 표.
- Produces: 앵커 `kind=runtime` — `<!-- doc-guard: kind=runtime lang=<언어> -->` 뒤 인라인 코드로 표기된 버전 1개를 검사
EOF
assert_ok node "$GUARD" "$TMP"

# ---- Fix B: 저장소 루트 스캔은 가드 자신의 테스트 픽스처를 문서로 취급하지
# 않는다 ----
# scripts/test/fixtures/*.md의 source= 경로는 격리된 임시 디렉터리 기준 상대경로다.
# 그 픽스처를 실제 저장소와 같은 상대경로(scripts/test/fixtures/)에 두고 그
# 루트를 스캔하면, 픽스처 제외가 없는 구버전은 source=를 그 루트 기준으로 잘못
# 해석해 ENOENT로 실패한다 — 고친 버전은 scripts/test/fixtures를 통째로
# 건너뛰어야 한다.
rm -rf "$TMP" && mkdir -p "$TMP/scripts/test/fixtures"
cp -r "$FIX/." "$TMP/scripts/test/fixtures/"
assert_ok node "$GUARD" "$TMP"

# ---- Finding 1: 리액터 안에서 같은 좌표를 서로 다른 pom이 서로 다른 리터럴
# 버전으로 선언하면 침묵 병합(파일시스템 순회 순서에 좌우되는 거짓 PASS/거짓
# FAIL)이 아니라, 양쪽 버전·양쪽 pom 경로를 명시한 에러로 fail-closed 해야
# 한다. 이 픽스처는 공유 $FIX 디렉터리 밖에서(cp -r 없이) 직접 조립한다 —
# $FIX 안에 두면 다른 모든 assert_ok 시나리오(정상 픽스처 전체 스캔)가 이
# 의도된 충돌 에러 때문에 깨진다.
rm -rf "$TMP" && mkdir -p "$TMP/reactor-conflict/module-a" "$TMP/reactor-conflict/module-b"
cat > "$TMP/reactor-conflict/pom.xml" <<'EOF'
<project>
  <modelVersion>4.0.0</modelVersion>
  <groupId>test.conflict</groupId>
  <artifactId>conflict-parent</artifactId>
  <version>0.0.1</version>
  <packaging>pom</packaging>
  <modules>
    <module>module-a</module>
    <module>module-b</module>
  </modules>
</project>
EOF
cat > "$TMP/reactor-conflict/module-a/pom.xml" <<'EOF'
<project>
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>test.conflict</groupId>
    <artifactId>conflict-parent</artifactId>
    <version>0.0.1</version>
  </parent>
  <artifactId>module-a</artifactId>
  <dependencies>
    <dependency>
      <groupId>org.example</groupId>
      <artifactId>conflicted</artifactId>
      <version>1.0.0</version>
    </dependency>
  </dependencies>
</project>
EOF
cat > "$TMP/reactor-conflict/module-b/pom.xml" <<'EOF'
<project>
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>test.conflict</groupId>
    <artifactId>conflict-parent</artifactId>
    <version>0.0.1</version>
  </parent>
  <artifactId>module-b</artifactId>
  <dependencies>
    <dependency>
      <groupId>org.example</groupId>
      <artifactId>conflicted</artifactId>
      <version>2.0.0</version>
    </dependency>
  </dependencies>
</project>
EOF
cat > "$TMP/reactor-conflict.md" <<'EOF'
# reactor conflict fixture

<!-- doc-guard: kind=dep source=reactor-conflict/pom.xml min=1 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| Conflicted | `org.example:conflicted` | 1.0.0 |
EOF
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "1.0.0" "reactor conflict error must name module-a's version"
assert_contains "$OUT" "2.0.0" "reactor conflict error must name module-b's version"
assert_contains "$OUT" "module-a/pom.xml" "reactor conflict error must name module-a's pom path"
assert_contains "$OUT" "module-b/pom.xml" "reactor conflict error must name module-b's pom path"

# ---- Finding 2: 자신만으로 한 줄을 이루지 않는(리스트 불릿 아래 들여쓰기 등)
# "거의 앵커"는 조용히 무시되면 안 된다 — 선언처럼 보이지만 이 가드에게는
# 절대 인식되지 않으므로 에러다. (인라인 백틱으로 감싼 산문 설명은 여전히
# 무시돼야 한다 — 그건 위 Fix A의 prose.md가 이미 커버·보존한다.)
rm -rf "$TMP" && mkdir -p "$TMP"
cat > "$TMP/near-miss.md" <<'EOF'
# near-miss anchor fixture

- <!-- doc-guard: kind=dep source=x min=1 -->
EOF
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "near-miss.md:3" "near-miss anchor must be reported at its own line"

# Finding 2는 $TMP를 near-miss.md 단독 트리로 재구성했다(위 rm -rf) — 그 상태로
# 남겨두면 이후 블록이 "cp -r "$FIX/." "$TMP/""로만 채워도 near-miss.md가 계속
# 섞여 있어(cp -r은 대상의 기존 파일을 지우지 않는다) 항상 에러를 유발한다.
# 검사 2·3은 그 오염 없는 깨끗한 상태에서 시작해야 한다.
rm -rf "$TMP" && mkdir -p "$TMP"

# 검사 2: 같은 좌표가 두 문서에서 다른 값을 말하면 실패해야 한다.
#
# 리뷰 결함(순 증거 0): 과거 버전은 other.md를 ok.md의 사본 + Alpha 값만
# 1.2.4로 바꿔 만들었다. 그런데 1.2.4는 실제 소스(src/build.gradle.kts의
# 1.2.3)와도 어긋나므로, 검사 2(문서 간 대조) 코드를 통째로 주석 처리해도
# 기존 검사 1(문서↔소스)만으로 이미 exit 1이 된다 — 실측: 검사 2 순회
# 블록을 삭제한 스크래치 사본으로 전체 스위트를 돌려도 "22 passed, 0
# failed"가 그대로 나왔다. 즉 이 assert_fails는 검사 2가 있든 없든 통과하는
# 순 증거 0의 어서션이었다.
#
# 고친 버전: 서로 다른 소스에 각자 스스로는 완전히 일치하는(검사 1 GREEN)
# 두 문서를 만들어, 오직 같은 좌표를 서로 다른 값으로 주장하는 것(검사 2)
# 만으로 실패가 나게 한다. 위 "Finding 1"(리액터 충돌) 블록과 같은 이유로
# 공유 $FIX 밖에서 조립한다 — 공유 픽스처에 두면 다른 모든 assert_ok
# 전체스캔이 이 의도된 충돌 때문에 깨진다.
rm -rf "$TMP" && mkdir -p "$TMP/cross/a" "$TMP/cross/b"
cat > "$TMP/cross/a/build.gradle.kts" <<'EOF'
dependencies {
    api("org.example:shared:1.0.0")
}
EOF
cat > "$TMP/cross/b/build.gradle.kts" <<'EOF'
dependencies {
    api("org.example:shared:2.0.0")
}
EOF
cat > "$TMP/cross-a.md" <<'EOF'
# cross-doc conflict fixture A — 자기 소스와는 일치(검사 1 GREEN)

<!-- doc-guard: kind=dep source=cross/a/build.gradle.kts min=1 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| Shared | `org.example:shared` | 1.0.0 |
EOF
cat > "$TMP/cross-b.md" <<'EOF'
# cross-doc conflict fixture B — 자기 소스와는 일치(검사 1 GREEN)

<!-- doc-guard: kind=dep source=cross/b/build.gradle.kts min=1 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| Shared | `org.example:shared` | 2.0.0 |
EOF
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "cross-a.md=1.0.0" "cross-doc conflict must name doc A's claimed version"
assert_contains "$OUT" "cross-b.md=2.0.0" "cross-doc conflict must name doc B's claimed version"
# 두 문서 모두 자기 소스와 정확히 일치하므로(검사 1 GREEN) 에러는 검사 2의
# 단 1건뿐이어야 한다 — 검사 1의 실제-불일치 에러("실제=")가 섞여 있다면
# 이 어서션이 다시 검사 1에 얹혀 가는 것이므로 명시적으로 배제한다.
assert_not_contains "$OUT" "실제=" "cross-doc conflict must be Check-2-only (no Check-1 mismatch noise)"
assert_contains "$OUT" "문서 드리프트 1건" "cross-doc conflict must produce exactly one error (Check 2 only)"

# ⚠️ **이름이 겹치는 다른 생태계 패키지는 충돌이 아니다.** 검사 2가 좌표를 맨 문자열로
# 키하던 시절, npm `testcontainers`(^12)와 cargo `testcontainers`(0.28.0)가 "문서마다 다름"
# 으로 **오탐**을 냈다(#216에서 node devDeps 앵커를 추가하다 실측으로 걸렸다). 둘은 이름만
# 같고 아무 관계도 없다. 지금은 키가 생태계+좌표라 갈린다.
rm -rf "$TMP" && mkdir -p "$TMP"
mkdir -p "$TMP/n" "$TMP/r"
printf '%s\n' '{"devDependencies":{"testcontainers":"^12"}}' > "$TMP/n/package.json"
printf '%s\n' '[dev-dependencies]' 'testcontainers = "0.28.0"' > "$TMP/r/Cargo.toml"
cat > "$TMP/eco.md" <<'EOF'
# 같은 이름, 다른 생태계

<!-- doc-guard: kind=dep source=n/package.json min=1 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| npm | `testcontainers` | ^12 |

<!-- doc-guard: kind=dep source=r/Cargo.toml min=1 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| cargo | `testcontainers` | 0.28.0 |
EOF
assert_ok node "$GUARD" "$TMP"

# 대조군 — **같은 생태계** 안의 충돌은 여전히 잡아야 한다. 없으면 위 수정이 검사 2를
# 통째로 무력화한 것과 구별되지 않는다(생태계를 키에 넣는 것으로 모든 충돌을 갈라버릴 수 있다).
mkdir -p "$TMP/n2"
# ⚠️ 이 매니페스트는 문서가 주장할 값(^11)과 **일치**해야 한다 — 어긋나면 검사 1이 함께 울려
# 이 어서션이 검사 2가 아니라 검사 1에 얹혀 간다(위 cross-doc 블록이 같은 이유로 `실제=`를 배제한다).
printf '%s\n' '{"devDependencies":{"testcontainers":"^11"}}' > "$TMP/n2/package.json"
cat >> "$TMP/eco.md" <<'EOF'

<!-- doc-guard: kind=dep source=n2/package.json min=1 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| npm(둘째) | `testcontainers` | ^11 |
EOF
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "(npm)" "같은 생태계 충돌은 생태계 이름과 함께 지목해야 한다"
assert_not_contains "$OUT" "실제=" "같은 생태계 충돌은 검사 2만이어야 한다(검사 1이 얹혀 가면 안 된다)"
assert_contains "$OUT" "문서 드리프트 1건" "에러는 검사 2의 1건뿐이어야 한다"

# 이 블록이 만든 cross-*.md/cross/ 디렉터리는 cp -r로 지워지지 않고 남는다 —
# 검사 3의 assert_ok를 오염시키지 않도록 다시 리셋한다.
rm -rf "$TMP" && mkdir -p "$TMP"

# 검사 3: 최소 런타임 주장이 소스와 다르면 실패해야 한다.
cp -r "$FIX/." "$TMP/"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node -->' 'Node `>=22` 이상이 필요하다.' > "$TMP/runtime.md"
mkdir -p "$TMP/node" && printf '%s\n' '{"engines":{"node":">=22"}}' > "$TMP/node/package.json"
assert_ok node "$GUARD" "$TMP"
sed -i 's/`>=22`/`>=20`/' "$TMP/runtime.md"
assert_fails node "$GUARD" "$TMP"

# 검사 3의 assert_fails가 만든 runtime.md/node/는 cp -r로 지워지지 않고 남는다 —
# 아래 정규화 어서션들의 assert_ok를 오염시키지 않도록 다시 리셋한다.
rm -rf "$TMP" && mkdir -p "$TMP"

# ---- Finding 2: 검사 3은 추출기의 원문 선언 형식(">=22"·">= 3.2"[공백
# 있는 연산자]·"^8.3"·"1.25.0"[3단계]·"net8.0"[언어 접두])과 이 프로젝트
# 문서 관용("Node 22+"·"Go 1.25+" 등)이 형식만 다를 뿐 같은 값이면 통과해야
# 한다. 정규화 이전(순수 strict-equality)이었다면 아래 5개 언어 사례 모두
# 형식 차이만으로 거짓 FAIL이었다 — 값이 아니라 형식만 흡수했음을 언어별로
# 증명한다. 진짜 불일치(node 20+)는 여전히 실패해야 정규화가 검사를
# 무력화하지 않았다는 증거가 된다. ----
cp -r "$FIX/." "$TMP/"

# node: 연산자 접두(">=22") ↔ 문서 관용("22+")
mkdir -p "$TMP/node" && printf '%s\n' '{"engines":{"node":">=22"}}' > "$TMP/node/package.json"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node -->' 'Node.js `22+` 이상이 필요하다.' > "$TMP/runtime-node.md"

# ruby: 공백 있는 연산자(">= 3.2") ↔ 문서 관용("3.2+")
mkdir -p "$TMP/ruby"
printf '%s\n' 'Gem::Specification.new do |spec|' '  spec.required_ruby_version = ">= 3.2"' 'end' > "$TMP/ruby/keycloak-sdk.gemspec"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=ruby -->' 'Ruby `3.2+` 이상이 필요하다.' > "$TMP/runtime-ruby.md"

# php: 캐럿 범위("^8.3") ↔ 문서 관용("8.3+")
mkdir -p "$TMP/php" && printf '%s\n' '{"require":{"php":"^8.3"}}' > "$TMP/php/composer.json"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=php -->' 'PHP `8.3+` 이상이 필요하다.' > "$TMP/runtime-php.md"

# go: 3단계 버전("1.25.0") ↔ 문서 관용("1.25+")
mkdir -p "$TMP/go" && printf '%s\n' 'module test' '' 'go 1.25.0' > "$TMP/go/go.mod"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=go -->' 'Go `1.25+` 이상이 필요하다.' > "$TMP/runtime-go.md"

# dotnet: "net" 언어 접두("net8.0") ↔ 문서가 정확한 2부 값을 그대로 쓴 "8.0"
# (여기서 더 깎아 "8"과 비교하면 안 된다 — 규칙 4의 "구성요소 2개는 보존" 조건).
mkdir -p "$TMP/dotnet"
printf '%s\n' '<Project><PropertyGroup><TargetFramework>net8.0</TargetFramework></PropertyGroup></Project>' > "$TMP/dotnet/Directory.Build.props"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=dotnet -->' '.NET `8.0` 이상이 필요하다.' > "$TMP/runtime-dotnet.md"

assert_ok node "$GUARD" "$TMP"

# 진짜 불일치는 여전히 실패해야 한다(정규화가 검사를 무력화하지 않았다는 증거).
sed -i 's/`22+`/`20+`/' "$TMP/runtime-node.md"
assert_fails node "$GUARD" "$TMP"

# 이 블록의 runtime-*.md/node|ruby|php|go|dotnet 디렉터리는 cp -r로 지워지지
# 않고 남는다 — 다음 블록의 assert_ok를 오염시키지 않도록 다시 리셋한다.
rm -rf "$TMP" && mkdir -p "$TMP"

# dotnet 여러 대상(`<TargetFrameworks>`, `;` 구분) — 소비자 하한은 **가장 낮은** TFM 이다. 선언 순서가 아니라
# 버전으로 고른다: 첫 항목으로 고르면 첫 순서에서, 마지막 항목으로 고르면 둘째 순서에서, 문자열 정렬
# (「net10.0」<「net8.0」)로 고르면 둘 다에서 갈라진다. 가장 높은 것(10.0)을 주장하는 문서는 실패해야 한다.
mkdir -p "$TMP/dotnet"
for tfms in 'net10.0;net8.0' 'net8.0;net10.0'; do
  printf '%s\n' "<Project><PropertyGroup><TargetFrameworks>$tfms</TargetFrameworks></PropertyGroup></Project>" > "$TMP/dotnet/Directory.Build.props"
  printf '%s\n' '<!-- doc-guard: kind=runtime lang=dotnet -->' '.NET `8.0` 이상이 필요하다.' > "$TMP/runtime-dotnet.md"
  assert_ok node "$GUARD" "$TMP"
  printf '%s\n' '<!-- doc-guard: kind=runtime lang=dotnet -->' '.NET `10.0` 이상이 필요하다.' > "$TMP/runtime-dotnet.md"
  assert_fails node "$GUARD" "$TMP"
done
# 모르는 모양(`netstandard2.0`)이 섞이면 남은 것 중에서 하한을 골라 초록을 내지 않고 실패한다.
printf '%s\n' '<Project><PropertyGroup><TargetFrameworks>net8.0;netstandard2.0</TargetFrameworks></PropertyGroup></Project>' > "$TMP/dotnet/Directory.Build.props"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=dotnet -->' '.NET `8.0` 이상이 필요하다.' > "$TMP/runtime-dotnet.md"
assert_fails node "$GUARD" "$TMP"
rm -rf "$TMP" && mkdir -p "$TMP"

# ---- Finding 3: 앵커 뒤 첫 백틱 스팬이 아니라, 숫자를 포함해 "버전 모양"인
# 첫 백틱 스팬을 주장으로 삼아야 한다 ----
# 문서가 버전보다 먼저 다른 백틱 용어(코드명 등)를 언급하면, 구버전(무조건
# 첫 백틱 스팬)은 디코이(숫자 없음)를 주장으로 오인해 실제 버전과 무관하게
# 항상 불일치로 실패한다 — 고친 버전은 숫자를 포함한 첫 스팬(진짜 버전)까지
# 건너뛰어 찾아야 한다.
mkdir -p "$TMP/node"
printf '%s\n' '{"engines":{"node":">=22"}}' > "$TMP/node/package.json"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node -->' '코드명 `carbon` 릴리스, Node.js `22+` 이상이 필요하다.' > "$TMP/decoy.md"
assert_ok node "$GUARD" "$TMP"

# 이 블록의 decoy.md/node/는 cp -r로 지워지지 않고 남는다 — 아래 검사 4~6 블록의
# assert_ok를 오염시키지 않도록 다시 리셋한다.
rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 검사 4: 커버리지 게이트 임계값 — 문서 주장이 빌드 설정과 다르면 --strict 에서
# 실패해야 한다(기본은 경고). .claude/rules/java.md 스타일의 "게이트 NN/MM" 표기 대
# 실제 java/pom.xml <minimum> 값을 대조한다 — 이 트리엔 그 문서·소스 쌍만 있으면 된다
# (다른 언어의 문서·소스가 없어도 조용히 스킵되어야 한다 — 부재는 에러가 아니다).
mkdir -p "$TMP/.claude/rules" "$TMP/java"
printf '%s\n' '- 전체 빌드+검증: `mvn -f java/pom.xml verify` (커버리지 게이트 90/85 포함)' > "$TMP/.claude/rules/java.md"
cat > "$TMP/java/pom.xml" <<'EOF'
<project>
  <build><plugins><plugin><configuration><rules><rule><limits>
    <limit><counter>LINE</counter><value>COVEREDRATIO</value><minimum>0.50</minimum></limit>
    <limit><counter>BRANCH</counter><value>COVEREDRATIO</value><minimum>0.40</minimum></limit>
  </limits></rule></rules></configuration></plugin></plugins></build>
</project>
EOF
assert_ok node "$GUARD" "$TMP"             # 기본은 경고
assert_fails node "$GUARD" "$TMP" --strict # --strict 는 실패(문서 90/85 ≠ 실제 50/40)

# ---- 검사 4 · 주석은 주장이 아니다 — 판정 전에 벗긴다. 양방향 다 실측됐다(#586 작업 중):
# (가) 거짓 초록 — 본문을 드리프트시키고 그 앞에 `<!-- gate … -->` 한 줄(실제 값과 같은 수)을
#      두면 통과했다. 주석이 「첫 게이트 줄」을 가로채 본문 드리프트를 가린다.
# (나) 거짓 빨강 — 예산 판정 주석의 「게이트 85% → 41」 이 맞는 본문보다 먼저 걸려 빨갛게 했다.
printf '%s\n' '<!-- gate 50 40 -->' '- 전체 빌드+검증: `mvn -f java/pom.xml verify` (커버리지 게이트 90/85 포함)' > "$TMP/.claude/rules/java.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_contains "$OUT" "커버리지 게이트 문서=라인90/브랜치85" "주석 속 게이트 표기가 본문 드리프트를 가리면 안 된다(거짓 초록)"
printf '%s\n' '<!-- 게이트 85% → 41 -->' '- 전체 빌드+검증: `mvn -f java/pom.xml verify` (커버리지 게이트 50/40 포함)' > "$TMP/.claude/rules/java.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_not_contains "$OUT" "커버리지 게이트 문서=" "주석 속 게이트 표기가 맞는 본문을 빨갛게 하면 안 된다(거짓 빨강)"
# (다) 첫 판(`/<!--[\s\S]*?-->/` 를 문서 전체에)의 역방향 사고 — 코드 스팬 `<!--` 에서 다음 줄의 `-->`
#      까지를 삼켜 사이의 본문 주장이 사라지면 게이트 검사가 **조용히 건너뛰었다**(fail-open).
#      독립 레그(Grok)가 짚고 이 단언이 재현했다. 주장은 드리프트(90/85 ≠ 50/40)라 잡혀야 한다.
printf '%s\n' 'See `<!--` in templates.' '- 전체 빌드+검증: `mvn -f java/pom.xml verify` (커버리지 게이트 90/85 포함)' 'Then `-->`.' > "$TMP/.claude/rules/java.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_contains "$OUT" "커버리지 게이트 문서=라인90/브랜치85" "코드 스팬 속 주석 표지가 사이의 주장을 삼키면 안 된다(fail-open)"
# (라) 줄 중간의 인라인 주석은 블록이 아니라 `loadedText` 가 남긴다 — 같은 줄의 첫 「gate」 가 주석 안이면
#      그것이 주장이 됐다. 같은 줄에서 닫히는 주석을 따로 벗기는 이유다.
printf '%s\n' '- 전체 빌드+검증 <!-- gate 50 40 --> `mvn -f java/pom.xml verify` (커버리지 게이트 90/85 포함)' > "$TMP/.claude/rules/java.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_contains "$OUT" "커버리지 게이트 문서=라인90/브랜치85" "줄 중간 인라인 주석 속 게이트 표기가 주장을 가로채면 안 된다"
# 대조군 — 주석 없이 맞는 본문은 원래부터 조용했다(위 단언이 다른 원인으로 통과한 게 아님을 보인다).
printf '%s\n' '- 전체 빌드+검증: `mvn -f java/pom.xml verify` (커버리지 게이트 50/40 포함)' > "$TMP/.claude/rules/java.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_not_contains "$OUT" "커버리지 게이트" "주석 없는 맞는 본문은 게이트 오류가 없어야 한다(대조군)"
# (마) 「gate」 는 낱말 머리에서만 — aggregate·delegate 속 gate 가 첫 게이트 줄을 가로채면 드리프트가 가려진다.
printf '%s\n' 'The aggregate 50 40 note.' '- 전체 빌드+검증: `mvn -f java/pom.xml verify` (커버리지 게이트 90/85 포함)' > "$TMP/.claude/rules/java.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_contains "$OUT" "커버리지 게이트 문서=라인90/브랜치85" "낱말 속 gate(aggregate)가 주장을 가로채면 안 된다(거짓 초록)"

# ---- 검사 4 · 아홉 언어 — 셋(java·kotlin·node)만 보던 때 나머지 여섯은 문서 숫자가 빌드와
# 달라도 조용했다. 언어마다 소스 모양이 달라(gemspec 호출 · 워크플로 셸 · pyproject) 표가 소스
# 정규식과 문서 정규식을 둘 다 갖는다. 별도 트리 — 위 $TMP 의 java 쌍을 섞지 않는다.
T4="$(mktemp -d)"
cov_src() { # lang line branch
  case "$1" in
    ruby) mkdir -p "$T4/ruby/spec"; printf '%s\n' "  minimum_coverage(line: $2, branch: $3) unless ENV[\"X\"]" >> "$T4/ruby/spec/spec_helper.rb" ;;
    dotnet) mkdir -p "$T4/.github/workflows"; printf '%s\n' "        run: node scripts/check-coverage.mjs \"cov\" --min-line $2 --min-branch $3" >> "$T4/.github/workflows/dotnet-ci.yml" ;;
    python) mkdir -p "$T4/python"; printf '%s\n' '[tool.coverage.run]' 'branch = true' '[tool.coverage.report]' "fail_under = $2" >> "$T4/python/pyproject.toml" ;;
    go) mkdir -p "$T4/.github/workflows"; printf '%s\n' "          awk -v p=\"\$pct\" 'BEGIN { exit (p+0 < $2) }' || exit 1" >> "$T4/.github/workflows/go-ci.yml" ;;
    rust) mkdir -p "$T4/.github/workflows"; printf '%s\n' "      - run: cargo llvm-cov --fail-under-lines $2" >> "$T4/.github/workflows/rust-ci.yml" ;;
    php) mkdir -p "$T4/.github/workflows"; printf '%s\n' "            exit(\$p >= $2 ? 0 : 1);" >> "$T4/.github/workflows/php-ci.yml" ;;
    java) mkdir -p "$T4/java"; printf '%s\n' "<limit><minimum>0.$2</minimum></limit><limit><minimum>0.$3</minimum></limit>" > "$T4/java/pom.xml" ;;
    kotlin) mkdir -p "$T4/kotlin"; printf '%s\n' "minValue = $2" "minValue = $3" > "$T4/kotlin/build.gradle.kts" ;;
    node) mkdir -p "$T4/node"; printf '%s\n' "thresholds: { lines: $2, branches: $3 }" > "$T4/node/vitest.config.ts" ;;
  esac
}
cov_doc() { # lang
  mkdir -p "$T4/.claude/rules"
  case "$1" in
    ruby) l='cd ruby && bundle exec rspec   # unit + coverage gate 90 lines / 85 branches' ;;
    dotnet) l='  node ../scripts/check-coverage.mjs /tmp/cov --min-line 90 --min-branch 85' ;;
    python) l='cd python && pytest   # unit + coverage gate 100%' ;;
    go) l='- Coverage (logic statements ≥90, network boundary omitted)' ;;
    rust | php) l='- Coverage (logic lines ≥90%, network boundary omitted)' ;;
  esac
  printf '%s\n' "$l" > "$T4/.claude/rules/$1.md"
  # ruby.md 는 매트릭스 주장(검사 4b)도 요구한다 — 없으면 --strict 종료코드가 그쪽 오류로 빨개져 아래 단언이 공허해진다.
  if [ "$1" = ruby ]; then
    printf '%s\n' 'CI runs 3.2·3.4.' >> "$T4/.claude/rules/ruby.md"
    mkdir -p "$T4/.github/workflows"
    printf '%s\n' 'jobs:' '  test:' '    strategy:' "      matrix: { ruby: ['3.2', '3.4'] }" > "$T4/.github/workflows/ruby-ci.yml"
  fi
}
for lang in ruby dotnet python go rust php; do
  if [ "$lang" = python ]; then ok=100; bad=95; else ok=90; bad=70; fi
  rm -rf "$T4" && mkdir -p "$T4"
  cov_doc "$lang"; cov_src "$lang" "$ok" 85
  OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
  assert_not_contains "$OUT" "커버리지 게이트" "$lang: 문서와 빌드가 같으면 게이트 오류가 없어야 한다(대조군)"
  rm -rf "$T4" && mkdir -p "$T4"
  cov_doc "$lang"; cov_src "$lang" "$bad" 85
  OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
  assert_contains "$OUT" "$lang 커버리지 게이트 문서=라인$ok" "$lang: 빌드 임계값 드리프트는 잡혀야 한다(문서 쪽 값)"
  assert_contains "$OUT" "실제=라인$bad" "$lang: 빌드 임계값 드리프트는 잡혀야 한다(빌드 쪽 값)"
  assert_ok node "$GUARD" "$T4"              # 기본은 경고
  assert_fails node "$GUARD" "$T4" --strict  # --strict 는 실패
  printf '%s\n' 'No threshold here.' > "$T4/.claude/rules/$lang.md"
  OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
  assert_contains "$OUT" "$lang 커버리지 게이트 주장이 없다" "$lang: 소스가 있는데 문서가 숫자를 안 적으면 통과시키지 않는다(fail-open 금지)"
  rm -rf "$T4" && mkdir -p "$T4"
  cov_doc "$lang"; cov_src "$lang" "$ok" 85; cov_src "$lang" "$ok" 85
  OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
  assert_contains "$OUT" "추출" "$lang: 소스 정규식이 두 번 맞으면 어느 쪽인지 고르지 않고 실패한다"
done
# ruby 브랜치 드리프트 — 둘째 숫자도 대조한다.
rm -rf "$T4" && mkdir -p "$T4"
cov_doc ruby; cov_src ruby 90 80
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$OUT" "ruby 커버리지 게이트 문서=라인90/브랜치85 실제=라인90/브랜치80" "ruby: 브랜치 임계값 드리프트도 잡혀야 한다"
# 대조군 — 소스도 주장도 없는 언어는 이 트리의 언어가 아니다(조용히 건너뛴다).
rm -rf "$T4" && mkdir -p "$T4"
mkdir -p "$T4/.claude/rules"; printf '%s\n' 'No threshold here.' > "$T4/.claude/rules/go.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_not_contains "$OUT" "커버리지 게이트" "소스·주장이 둘 다 없는 언어는 조용해야 한다(대조군)"

# ---- 검사 4c · README 「Coverage gates」 행 — 개별 문서가 아니라 아홉 소스의 집계(라인 최솟값 ·
# 브랜치 게이트 언어 수 · 브랜치 최솟값 · 라인만 재는 언어 집합)를 주장한다.
cov_all() { # python_fail_under
  rm -rf "$T4" && mkdir -p "$T4"
  for l in java kotlin node ruby dotnet go rust php; do cov_src "$l" 90 85; done
  cov_src python "$1" 0
  printf '%s\n' '| **Coverage gates** | logic modules need ≥ 90% line coverage; six languages also need ≥ 85% branch coverage (Go, PHP and Rust measure lines only) |' > "$T4/README.md"
  printf '%s\n' '| **커버리지 기준** | 로직 모듈은 라인 90% 이상이 필수이고, 여섯 언어는 브랜치 85% 이상도 요구합니다(Go·PHP·Rust는 라인만 측정) |' > "$T4/README.ko.md"
}
cov_all 100
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_not_contains "$OUT" "커버리지 기준 행" "README 집계가 아홉 소스와 맞으면 조용해야 한다(대조군)"
cov_all 100
sed -i 's/(Go, PHP and Rust measure/(Go, PHP, and Rust measure/' "$T4/README.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$(cat "$T4/README.md")" "(Go, PHP, and Rust measure" "옥스퍼드 쉼표 변이가 실제로 들어갔다"
assert_not_contains "$OUT" "커버리지 기준 행" "옥스퍼드 쉼표 목록(「, and」)은 맞는 표기다 — 거짓 빨강 금지"
cov_all 100
sed -i 's/(Go, PHP and Rust measure/(PHP and Rust measure/' "$T4/README.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$OUT" "README.md 커버리지 기준 행 라인만 측정하는 언어 문서=[php, rust] 실제=[go, php, rust]" "README 괄호에서 Go 가 빠지면 잡혀야 한다"
assert_fails node "$GUARD" "$T4" --strict
cov_all 100
sed -i 's/six languages/five languages/' "$T4/README.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$OUT" "README.md 커버리지 기준 행 브랜치 게이트 언어 수 문서=five(5) 실제=6" "README 언어 수 낱말 드리프트는 잡혀야 한다"
cov_all 95
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$OUT" "README.md 커버리지 기준 행 브랜치 게이트 언어 수 문서=six(6) 실제=5" "python fail_under<100 이면 브랜치 하한이 없다 — 수가 바뀐다"
assert_contains "$OUT" "README.md 커버리지 기준 행 라인만 측정하는 언어 문서=[go, php, rust] 실제=[go, php, python, rust]" "python fail_under<100 이면 라인만 재는 집합에 든다"
assert_contains "$OUT" "README.ko.md 커버리지 기준 행 브랜치 게이트 언어 수" "한글 README 도 같은 집계를 대조한다"
cov_all 100
sed -i 's/브랜치 85%/브랜치 80%/' "$T4/README.ko.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$OUT" "README.ko.md 커버리지 기준 행 브랜치 하한 문서=80 실제=85" "한글 README 브랜치 하한 드리프트는 잡혀야 한다"
assert_not_contains "$OUT" "README.md 커버리지 기준 행" "영문 README 는 맞으므로 조용해야 한다"
cov_all 100
sed -i 's/여섯 언어는/엿 언어는/' "$T4/README.ko.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$OUT" "README.ko.md 커버리지 기준 행의 수 낱말 '엿'" "모르는 수 낱말은 통과시키지 않는다"
cov_all 100
sed -i 's/(Go, PHP and Rust/(Go, PHP and Rusty/' "$T4/README.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$OUT" "README.md 커버리지 기준 행의 언어 이름 'Rusty'" "모르는 언어 이름은 통과시키지 않는다"
cov_all 100
printf '%s\n' 'No coverage row.' > "$T4/README.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$OUT" "README.md 커버리지 기준 행이 없다" "README 에 행이 없으면 잡혀야 한다"
cov_all 100
printf '%s\n' '<!-- | **Coverage gates** | logic modules need ≥ 90% line coverage; six languages also need ≥ 85% branch coverage (Go, PHP and Rust measure lines only) | -->' '| **Coverage gates** | logic modules need ≥ 80% line coverage; six languages also need ≥ 85% branch coverage (Go, PHP and Rust measure lines only) |' > "$T4/README.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$OUT" "README.md 커버리지 기준 행 라인 하한 문서=80 실제=90" "주석 속 사본이 README 행을 가로채면 안 된다"
cov_all 100
sed -i 's/ (Go, PHP and Rust measure lines only)//' "$T4/README.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_contains "$OUT" "README.md 커버리지 기준 행을 읽지 못했다" "행은 있는데 표기가 빠지면 잡혀야 한다"
# 대조군 — 아홉 소스가 다 없으면(격리 트리) README 행을 보지 않는다.
rm -f "$T4/.github/workflows/go-ci.yml"
printf '%s\n' 'No coverage row.' > "$T4/README.md"
OUT="$(node "$GUARD" "$T4" --strict 2>&1)" || true
assert_not_contains "$OUT" "커버리지 기준 행" "아홉 소스 중 하나라도 없으면 README 집계는 건너뛴다(대조군)"
rm -rf "$T4"

# ---- 매트릭스 주장(「CI runs …」 ↔ 워크플로 matrix 축) — 이 검사는 자가테스트가 0 이었다.
# 게이트 검사와 같은 「첫 매치 줄」 추출이라 같은 구멍(주석이 첫 매치를 가로챈다)을 가졌다.
mkdir -p "$TMP/.github/workflows"
printf '%s\n' 'jobs:' '  build:' "    strategy:" "      matrix: { java: ['17', '21', '25'] }" > "$TMP/.github/workflows/ci.yml"
printf '%s\n' 'JDK 21 builds; CI runs 17·21·25 and more.' > "$TMP/.claude/rules/java.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_not_contains "$OUT" "CI 레그를" "맞는 매트릭스 주장은 조용해야 한다(대조군)"
printf '%s\n' 'JDK 21 builds; CI runs 17·21 and more.' > "$TMP/.claude/rules/java.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_contains "$OUT" "CI 레그를 [17, 21] 로 적는데" "매트릭스 드리프트는 잡혀야 한다"
printf '%s\n' '<!-- CI runs 17·21·25 -->' 'JDK 21 builds; CI runs 17·21 and more.' > "$TMP/.claude/rules/java.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_contains "$OUT" "CI 레그를 [17, 21] 로 적는데" "주석 속 「CI runs」 가 본문 드리프트를 가리면 안 된다(거짓 초록)"

# 이 블록의 .claude/·java/는 cp -r로 지워지지 않고 남는다 — 다음 블록을 오염시키지
# 않도록 다시 리셋한다.
rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 검사 5: 깨진 마크다운 링크는 --strict 에서 실패해야 한다(기본은 경고) ----
cp -r "$FIX/." "$TMP/"
printf '%s\n' '[없는문서](./nope.md)' >> "$TMP/ok.md"
assert_ok node "$GUARD" "$TMP"             # 기본은 경고
assert_fails node "$GUARD" "$TMP" --strict # --strict 는 실패

# 이 블록도 ok.md를 오염시켰다 — 다음 블록을 위해 다시 리셋한다.
rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 검사 5 확장(#193): 맨상대경로(점·슬래시 없는 저장소 경로)도 존재 검사 ----
# 구버전 정규식은 `./`·`../`·선두 `/`만 봐서 `[없는문서](nope.md)` · `[x](docs/gone.md)`는
# 대상이 없어도 --strict 가 통과한다. CLAUDE.md·CHANGELOG.md 의 맨경로 링크가 그 구멍이다.
# 해석은 기존과 같다 — 링크는 그 문서의 부모 디렉터리 기준(루트 문서에서는 ROOT 와 같다).
# ROOT 단독으로 보면 하위 문서의 형제 링크(docs/README.md → guides/…)가 전부 오탐이다.
cp -r "$FIX/." "$TMP/"
printf '%s\n' '[없는문서](nope.md)' >> "$TMP/ok.md"
assert_ok node "$GUARD" "$TMP"             # 기본은 경고
assert_fails node "$GUARD" "$TMP" --strict
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_contains "$OUT" "nope.md" "bare relative path (*.md) must be flagged under --strict"

rm -rf "$TMP" && mkdir -p "$TMP"
cp -r "$FIX/." "$TMP/"
printf '%s\n' '[없는문서](docs/gone.md)' >> "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP" --strict
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_contains "$OUT" "docs/gone.md" "bare path containing / must be flagged under --strict"

# 살아 있는 맨경로·같은 디렉터리 형제 링크는 통과해야 한다(오탐 0).
rm -rf "$TMP" && mkdir -p "$TMP"
cp -r "$FIX/." "$TMP/"
mkdir -p "$TMP/sub"
printf '%s\n' '[ok](ok.md)' > "$TMP/bare-ok.md"
printf '%s\n' '[peer](peer.md)' > "$TMP/sub/a.md"
printf '%s\n' '# peer' > "$TMP/sub/peer.md"
assert_ok node "$GUARD" "$TMP" --strict

# 오탐 억제: 스킴·순수 앵커·경로로 볼 근거가 없는 식별자는 잡지 않는다.
# LICENSE 처럼 확장자 없는 루트 파일명은 `/` 도 `.md` 도 없어 스킵 — 식별자 오탐을
# 막으려는 필터의 대조군이다(살아 있는 LICENSE 를 검사하지 않는 것이 목적).
rm -rf "$TMP" && mkdir -p "$TMP"
cp -r "$FIX/." "$TMP/"
printf '%s\n' \
  '[웹](https://example.com/nope.md)' \
  '[메일](mailto:dev@example.com)' \
  '[앵커](#fixture)' \
  '[식별자](SomeType)' \
  '[라이선스](LICENSE)' >> "$TMP/ok.md"
assert_ok node "$GUARD" "$TMP" --strict
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_not_contains "$OUT" "nope.md" "http(s) dest must never be flagged"
assert_not_contains "$OUT" "mailto:" "mailto dest must never be flagged"
assert_not_contains "$OUT" "링크 대상 없음: #" "pure anchor must never be flagged as a missing file"

# ⚠️ 순수 앵커(`#…`)의 **소유자가 바뀌었다.** 검사 5 는 여전히 이것을 파일로 보지 않는다(위
# 단언) — 그것이 원래 의도였다. 그런데 검사 10 이 생기면서 "같은 문서 안에 그 헤딩이 있는가"는
# 이제 판정 가능하고, 없는 헤딩을 가리키는 앵커는 실제로 깨진 링크다. 그래서 아래를 더한다.
# 실측: 리포지토리의 순수 앵커는 전부 성하므로 이 검사를 켜는 비용은 0 이다.
rm -rf "$TMP" && mkdir -p "$TMP"
cp -r "$FIX/." "$TMP/"
printf '%s\n' '[없는 절](#no-such-heading)' >> "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP" --strict
assert_not_contains "$OUT" "SomeType" "bare identifier without / or .md must never be flagged"
assert_not_contains "$OUT" "LICENSE" "extensionless basename is not a path under the filter"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 검사 6: "N개 언어" 기수가 scripts/lib/deploy-facts.sh 의 DEPLOY_LANGS 언어 수와
# 다르면 --strict 에서 실패해야 한다(기본은 경고). deploy-facts.sh 가 아예 없는 트리
# (위 다른 모든 블록)에서는 이 검사가 조용히 스킵됨을 그 블록들의 assert_ok가 이미
# 방증한다 — 여기서는 반대로 파일이 있고 기수가 어긋나는 경우를 확인한다. ----
mkdir -p "$TMP/scripts/lib"
printf '%s\n' 'DEPLOY_LANGS="a b c"' > "$TMP/scripts/lib/deploy-facts.sh"
printf '%s\n' '# fixture' '9개 언어를 지원한다.' > "$TMP/langs.md"
assert_ok node "$GUARD" "$TMP"             # 기본은 경고 (DEPLOY_LANGS는 3개, 문서는 9개)
assert_fails node "$GUARD" "$TMP" --strict # --strict 는 실패

# 이 블록의 scripts/·langs.md는 cp -r로 지워지지 않고 남는다 — 아래 회귀테스트들의
# assert_ok를 오염시키지 않도록 다시 리셋한다.
rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 1: 검사 5는 펜스(```) 안의 링크를 진짜 링크로 오인하면 안 된다 ----
# 끝난 계획서의 실제 사례(펜스 안
# `./nope.md`가 문법 예시일 뿐인데도 링크 대상 부재로 거짓 경고됐던 것)를 재현한다.
# 앵커 스캐너는 이미 펜스를 건너뛰므로, checkLinks도 독립적으로 같은 규칙을 지켜야
# 한다 — 기본 실행뿐 아니라 --strict에서도 전혀 등장하지 않아야 진짜 억제다(기본
# 실행만 통과하는 건 "경고가 에러로 안 올라갔다"일 뿐일 수도 있어 증거가 약하다).
cat > "$TMP/fenced-link.md" <<'EOF'
# fenced link fixture

```
[문법 예시](./nope.md)
```
EOF
assert_ok node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_not_contains "$OUT" "nope.md" "fenced link must never be flagged (not even a warning)"
assert_ok node "$GUARD" "$TMP" --strict # 억제됐다면 --strict도 통과해야 한다

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 2: python/.venv/**(vendored 서드파티 site-packages) 는 문서로 취급하면
# 안 된다 ----
# 실제 사례: python/.venv/Lib/site-packages/**/README.md가 상대 링크를 못 찾는 대상을
# 가리켜 검사 5를 오염시켰다. .venv 디렉터리 자체가 SKIP 대상이어야 그 안의 어떤
# README도 애초에 스캔되지 않는다 — --strict에서도 등장하지 않아야 진짜 억제다.
mkdir -p "$TMP/python/.venv/Lib/site-packages/somepkg"
cat > "$TMP/python/.venv/Lib/site-packages/somepkg/README.md" <<'EOF'
# vendored package
See [license](./LICENSE-that-does-not-exist.txt).
EOF
assert_ok node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_not_contains "$OUT" "LICENSE-that-does-not-exist" ".venv/site-packages must never be scanned (not even a warning)"
assert_ok node "$GUARD" "$TMP" --strict # 억제됐다면 --strict도 통과해야 한다

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 3: 검사 6은 "다른 N개 언어"류 상대 기수를 절대 언어 총수 주장으로 오인하면
# 안 된다 — 절대 주장(예: "9개 언어")은 여전히 잡아야 한다 ----
# DEPLOY_LANGS는 3개뿐인 트리에서: "다른 8개 언어"(관계상 늘 전체와 다름 — 상대 기수라
# 애초에 대조 대상이 아님)는 절대 걸리면 안 되고, "9개 언어"(전체 언어 수에 대한 절대
# 주장)는 3개와 어긋나므로 여전히 걸려야 한다. 같은 실행 안에서 둘을 함께 확인해야
# "상대 기수를 억제하려다 절대 주장까지 죽였다"는 회귀를 놓치지 않는다.
mkdir -p "$TMP/scripts/lib"
printf '%s\n' 'DEPLOY_LANGS="a b c"' > "$TMP/scripts/lib/deploy-facts.sh"
printf '%s\n' '# fixture' '이 SDK는 다른 8개 언어와 동일한 근본 한계를 공유한다.' '이 SDK는 9개 언어를 지원한다.' > "$TMP/mixed-langs.md"
assert_ok node "$GUARD" "$TMP" # 기본은 경고(절대 주장 "9개"만 어긋남)
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_not_contains "$OUT" '"8개 언어"' "relative count (다른 8개 언어) must never be flagged"
assert_contains "$OUT" '"9개 언어" ≠ DEPLOY_LANGS 3개' "absolute count mismatch (9개 언어) must still be flagged"
assert_fails node "$GUARD" "$TMP" --strict # 절대 주장 어긋남은 --strict에서 실패해야 한다
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_not_contains "$OUT" '"8개 언어"' "relative count must not surface even under --strict"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 3-b: 검사 6의 영문 형태 — `all N languages` 만 총계 주장으로 읽는다 ----
# 영어는 총계와 부분집합을 어순으로 구분하지 못한다. "eight languages ship a wheel"은 참인
# 부분집합 서술이지 기수 드리프트가 아니다(운영 트리 실측 8건). 그래서 총계 마커(`all`/`across`)를
# 매치 안에 넣었고, 이 테스트는 **양쪽을 한 실행에서** 본다 — 마커 없는 부분집합을 잡으면
# 가드가 소음이 되어 꺼지고, 마커 있는 드리프트를 놓치면 확장이 공허하다.
mkdir -p "$TMP/scripts/lib"
printf '%s\n' 'DEPLOY_LANGS="a b c"' > "$TMP/scripts/lib/deploy-facts.sh"
printf '%s\n' '# fixture' \
  'Eight languages ship a wheel; Go differs.' \
  'The same opt-out as the other eight languages.' \
  'Coverage is enforced in all eight languages.' \
  'The harness runs across 8 languages nightly.' \
  'The workflow spans all eight language SDKs.' > "$TMP/en-langs.md"
# ⚠️ 어긋남은 --strict 에서 **실패**해야 한다. 경고로만 나가도 아래 assert_contains 는
# 그대로 통과하므로(`::warning::` 안에도 같은 문자열이 있다) fail-closed 를 따로 못박는다.
assert_fails node "$GUARD" "$TMP" --strict
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_contains "$OUT" '"all eight languages" ≠ DEPLOY_LANGS 3개' "spelled-out total claim must be flagged"
assert_contains "$OUT" '"across 8 languages" ≠ DEPLOY_LANGS 3개' "numeric total claim must be flagged"
# 규약(`all N language…`)을 따랐는데 뒤 명사가 단수라 빠져나가면 안 된다 — 실제로 3곳 있었다.
assert_contains "$OUT" '"all eight language" ≠ DEPLOY_LANGS 3개' "singular noun form (…language SDKs) must be flagged"
assert_not_contains "$OUT" '"Eight languages ship' "bare subset prose must never be flagged"
assert_not_contains "$OUT" 'other eight languages' "relative-count prose must never be flagged"
# 일치하는 총계는 통과해야 한다 — 어긋남만 잡는다는 것을 같은 실행에서 확인한다.
printf '%s\n' '# fixture' 'Enforced in all three languages.' > "$TMP/en-langs.md"
assert_ok node "$GUARD" "$TMP" --strict

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 4(Fix 1): --strict 는 위치 인자(루트 경로)보다 앞에 오든 뒤에 오든 동일하게
# 동작해야 한다 ----
# 고치기 전 버전은 `process.argv[2]`를 무조건 루트로 가정했다 — 검사 4~6을 --strict로
# 승격하는 문서화된 다음 단계의 가장 자연스러운 실행형인 `check-docs.mjs --strict`(명시적
# `.` 없이)와 똑같은 패턴인 `node check-docs.mjs --strict "$TMP"`에서 "--strict" 문자열
# 자체가 존재하지 않는 디렉터리로 resolve되어 ENOENT로 크래시했다(부비트랩). 고친 버전은
# 두 순서가 완전히 같은 결과(크래시 없이, 같은 종료코드, 같은 "checked N facts" 성공
# 문구)를 내야 한다.
cp -r "$FIX/." "$TMP/"
if node "$GUARD" "$TMP" --strict >/dev/null 2>&1; then RC_PATH_FIRST=0; else RC_PATH_FIRST=$?; fi
if node "$GUARD" --strict "$TMP" >/dev/null 2>&1; then RC_FLAG_FIRST=0; else RC_FLAG_FIRST=$?; fi
assert_eq "$RC_PATH_FIRST" "$RC_FLAG_FIRST" "--strict before the root path must exit identically to --strict after it"
OUT_FLAG_FIRST="$(node "$GUARD" --strict "$TMP" 2>&1)" || true
assert_not_contains "$OUT_FLAG_FIRST" "ENOENT" "--strict before the root path must not crash with ENOENT (argv booby-trap)"
assert_contains "$OUT_FLAG_FIRST" "checked" "--strict before the root path must produce the normal 'checked N facts' output, not a crash"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 5(Fix 2): fact/anchor 최저치(floor)는 --min-facts/--min-anchors로만 켜지고
# (기본 0=미적용, 픽스처 무영향), 켜지면 앵커/표 삭제처럼 검사 커버리지가 줄어든 트리를
# 실패시켜야 한다 ----
# 정상 픽스처(scripts/test/fixtures/doc-guard)는 항상 "checked 4 facts across 3 anchors"다
# — 그 실측치보다 낮은 하한(--min-facts 미만이 아니라 그 값을 밑도는 경우)은 통과해야
# 하고, 넘는 하한은 실패해야 한다. 플래그를 전혀 안 주면(기본 0) 같은 픽스처가 여전히
# 통과해야 한다 — floor가 opt-in이지 항상 켜진 게 아니라는 증거.
cp -r "$FIX/." "$TMP/"
assert_ok node "$GUARD" "$TMP" # 플래그 없음 — floor 미적용, 정상 통과
assert_ok node "$GUARD" "$TMP" --min-facts=4 --min-anchors=3   # 실측치와 정확히 같으면 통과
assert_fails node "$GUARD" "$TMP" --min-facts=5                # 실측(4) < 요구(5) — 실패
OUT="$(node "$GUARD" "$TMP" --min-facts=5 2>&1)" || true
assert_contains "$OUT" "facts 4 < --min-facts=5" "floor failure must name the actual fact count and the requested floor"
assert_fails node "$GUARD" "$TMP" --min-anchors=4               # 실측(3) < 요구(4) — 실패
OUT="$(node "$GUARD" "$TMP" --min-anchors=4 2>&1)" || true
assert_contains "$OUT" "anchors 3 < --min-anchors=4" "floor failure must name the actual anchor count and the requested floor"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 6: 검사 6의 카디널리티 제외는 docs/governance/verification-log*.md 까지
# 덮어야 한다 — 운영 트리에는 그 파일이 없지만, 이 픽스처가 합성하는 같은 경로의
# 이력 기록은 그 시절 언어 수를 정당하게 말하므로 제외가 유지돼야 한다. 같은 숫자
# 불일치라도 CLAUDE.md처럼 현재-사실을 주장하는 문서에서는 여전히 잡혀야 한다
# (제외 패턴이 과도해 진짜 드리프트까지 죽이지 않았다는 증거) ----
mkdir -p "$TMP/scripts/lib" "$TMP/docs/governance"
printf '%s\n' 'DEPLOY_LANGS="a b c"' > "$TMP/scripts/lib/deploy-facts.sh"
printf '%s\n' '# verification log' '6개 언어 시절 검증 기록.' > "$TMP/docs/governance/verification-log.md"
printf '%s\n' '# verification log (lang-specific)' '6개 언어 시절 검증 기록.' > "$TMP/docs/governance/verification-log-python.md"
# 이 픽스처가 docs/ 를 만드는 순간 검사 9(문서 지도)도 발동한다 — 지도가 없으면 그쪽에서 실패해
# 검사 6에 대한 이 assert_ok 가 엉뚱한 이유로 빨개진다. 지도를 함께 둔다(그 자체가 검사 9의
# "docs/ 가 있으면 지도가 있어야 한다"를 다시 확인하는 셈이다).
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' \
  '| [vl](governance/verification-log.md) | 운영 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' \
  '| [vlp](governance/verification-log-python.md) | 운영 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
printf '%s\n' '# CLAUDE' '이 SDK는 8개 언어를 지원한다.' > "$TMP/CLAUDE.md"
# CHANGELOG.md도 같은 성격이다 — 항목마다 날짜가 붙은 append-only 이력이라 "8개 언어 (2026-07-07)"는
# 당시 사실로 옳다. 제외하지 않으면 언어가 늘 때마다 과거 항목이 자동으로 경고가 되고, 그걸 없애는
# 유일한 방법이 이력을 거짓으로 고쳐 쓰는 것이라 가드가 잘못된 수정을 유도한다.
printf '%s\n' '# Changelog' '- **(harness) 8개 언어 하네스.** (2026-07-07)' > "$TMP/CHANGELOG.md"
assert_ok node "$GUARD" "$TMP" # 기본은 경고(CLAUDE.md의 절대주장만 어긋남 — verification-log*·CHANGELOG는 제외)
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_not_contains "$OUT" "verification-log.md" "verification-log.md cardinality mismatch must be excluded from Check 6"
assert_not_contains "$OUT" "verification-log-python.md" "verification-log-<lang>.md cardinality mismatch must be excluded from Check 6"
assert_not_contains "$OUT" "CHANGELOG.md" "CHANGELOG.md cardinality mismatch must be excluded from Check 6 (dated append-only history)"
assert_contains "$OUT" 'CLAUDE.md "8개 언어" ≠ DEPLOY_LANGS 3개' "CLAUDE.md absolute count mismatch must still be flagged"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 7: fromComposer — require 와 require-dev 를 병합해 "vendor/package" -> 버전
# 범위 문자열을 추출해야 한다 ----
# PHP/Rust/Ruby 3개 언어 의존성 표 앵커 확장(check-docs.mjs)의 신규 추출기 중 하나. require에만
# 있는 좌표(runtime dep)와 require-dev에만 있는 좌표(dev dep) 둘 다 같은 맵에서 해석돼야
# 앵커가 두 절 어느 쪽을 가리키는 표 행이든 검증할 수 있다. 드리프트(버전 훼손)도 여전히
# 잡혀야 한다(추출기 추가가 검사 자체를 무력화하지 않았다는 증거).
mkdir -p "$TMP/php"
cat > "$TMP/php/composer.json" <<'EOF'
{
  "require": { "firebase/php-jwt": "^7.1" },
  "require-dev": { "phpunit/phpunit": "^12" }
}
EOF
cat > "$TMP/composer.md" <<'EOF'
# composer fixture

<!-- doc-guard: kind=dep source=php/composer.json min=2 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| JWT | `firebase/php-jwt` | `^7.1` |
| Test | `phpunit/phpunit` | `^12` |
EOF
assert_ok node "$GUARD" "$TMP"
sed -i 's/\^7\.1/^9.9/' "$TMP/composer.md"
assert_fails node "$GUARD" "$TMP"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 8: fromCargo — bare(`name = "..."`)와 inline-table
# (`name = { version = "...", features = [...] }`) 두 선언 형태 모두에서 "name" -> 버전을
# 뽑아야 하고, [package] 섹션(크레이트 자신의 name/version)은 의존성이 아니므로 무시해야
# 한다 ----
# [package]의 `version = "0.1.0"`을 의존성으로 잘못 주워 담으면(섹션 추적 누락) 이 픽스처의
# "keycloak" 좌표 검사와는 무관해 보이지만, 섹션 경계를 안 지키는 구현은 실제 Cargo.toml에서
# 우연히 이름이 겹치는 의존성이 생기면 조용히 틀린 값을 반환할 수 있다 — 그 회귀를 막기 위해
# [package] 섹션을 표 뒤에 실제로 포함한 픽스처로 검증한다.
mkdir -p "$TMP/rust"
cat > "$TMP/rust/Cargo.toml" <<'EOF'
[package]
name = "keycloak-sdk"
version = "0.1.0"

[dependencies]
keycloak = { version = "=26.6.2", default-features = false, features = ["tags-all"] }
thiserror = "2.0"

[dev-dependencies]
testcontainers = "0.27.3"
EOF
cat > "$TMP/cargo.md" <<'EOF'
# cargo fixture

<!-- doc-guard: kind=dep source=rust/Cargo.toml min=3 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| Admin | `keycloak` | `=26.6.2` |
| Errors | `thiserror` | 2.0 |
| IT | `testcontainers` | 0.27.3 |
EOF
assert_ok node "$GUARD" "$TMP"
sed -i 's/| 2\.0 |/| 9.9 |/' "$TMP/cargo.md"
assert_fails node "$GUARD" "$TMP"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 9: fromGemspec — `add_dependency`와 `add_runtime_dependency` 둘 다 인식해야
# 한다 ----
mkdir -p "$TMP/ruby"
cat > "$TMP/ruby/keycloak-sdk.gemspec" <<'EOF'
Gem::Specification.new do |spec|
  spec.add_dependency "faraday", "~> 2.0"
  spec.add_runtime_dependency "jwt", "~> 3.2"
end
EOF
cat > "$TMP/gemspec.md" <<'EOF'
# gemspec fixture

<!-- doc-guard: kind=dep source=ruby/keycloak-sdk.gemspec min=2 -->

| 이름 | gem | 버전 |
|---|---|---|
| HTTP | `faraday` | `~> 2.0` |
| JWT | `jwt` | `~> 3.2` |
EOF
assert_ok node "$GUARD" "$TMP"
sed -i 's/~> 3\.2/~> 9.9/' "$TMP/gemspec.md"
assert_fails node "$GUARD" "$TMP"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 10: kind=dep 대조는 **연산자까지 포함해** 한다(normalizeRequirement) ----
# ⚠️ 이 테스트는 한때 정반대를 단언했다 — 매니페스트가 "=26.6.2"여도 문서가 맨 "26.6.2"로
# 적으면 통과해야 한다고. 그게 진짜 드리프트를 통과시킨 사각지대였다: Rust 3개 크레이트를
# 정확 핀에서 캐럿/틸드로 바꿨는데 문서는 여전히 "="를 주장한 채 doc-facts가 초록이었다.
# 의존성 선언에서 연산자는 포맷이 아니라 **값**이다 — 라이브러리에서 "="(정확 핀)는 소비자의
# 의존성 해소를 하드 실패시키고 "~"·"^"는 그렇지 않다. 지금 계약은 "표 셀을 매니페스트가
# 쓴 그대로 적는다"이다.
# 대조군: kind=runtime은 여전히 연산자를 벗긴다(위 회귀의 "22+" ≡ ">=22"). 두 경로가 갈린다는
# 것 자체가 이 변경의 요지이므로, 그쪽 어서션을 지우면 이 구분이 증명되지 않는다.
mkdir -p "$TMP/rust" "$TMP/ruby"
printf '%s\n' '[dependencies]' 'keycloak = { version = "=26.6.2" }' > "$TMP/rust/Cargo.toml"
cat > "$TMP/norm-rust.md" <<'EOF'
# rust pin-operator fixture

<!-- doc-guard: kind=dep source=rust/Cargo.toml min=1 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| Admin | `keycloak` | `=26.6.2` |
EOF
printf '%s\n' 'Gem::Specification.new do |spec|' '  spec.add_dependency "faraday", "~> 2.0"' 'end' > "$TMP/ruby/keycloak-sdk.gemspec"
cat > "$TMP/norm-ruby.md" <<'EOF'
# ruby pessimistic-operator fixture

<!-- doc-guard: kind=dep source=ruby/keycloak-sdk.gemspec min=1 -->

| 이름 | gem | 버전 |
|---|---|---|
| HTTP | `faraday` | `~> 2.0` |
EOF
# 연산자 표기 차이는 흡수한다 — gemspec은 "~> 2.0"(연산자 뒤 공백), 문서도 같은 표기.
assert_ok node "$GUARD" "$TMP"

# (a) 문서가 연산자를 누락 — 매니페스트는 정확 핀인데 표는 맨숫자. 예전에는 통과했다.
sed -i 's/`=26\.6\.2`/`26.6.2`/' "$TMP/norm-rust.md"
assert_fails node "$GUARD" "$TMP"
sed -i 's/`26\.6\.2`/`=26.6.2`/' "$TMP/norm-rust.md"
assert_ok node "$GUARD" "$TMP" # 되돌리면 다시 통과(위 실패가 연산자 때문임을 고정)

# (b) 핀 방식 자체가 바뀜 — 정확 핀 → 캐럿(실제로 일어났던 그 변경). 값은 그대로다.
sed -i 's/"=26\.6\.2"/"^26.6.2"/' "$TMP/rust/Cargo.toml"
assert_fails node "$GUARD" "$TMP"
sed -i 's/"\^26\.6\.2"/"=26.6.2"/' "$TMP/rust/Cargo.toml"

# (c) 값 자체의 드리프트도 여전히 잡혀야 한다(26.6.2 ≠ 26.6.3) — 연산자 인식이 값 검사를
# 대체한 게 아니라는 증거.
sed -i 's/26\.6\.2/26.6.3/' "$TMP/norm-rust.md"
assert_fails node "$GUARD" "$TMP"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 11: fromGoMod — 괄호 블록·단일 줄·다중 require 블록·// indirect 를 모두
# 파싱해야 하고, module/go 지시어는 의존성 맵에 섞이면 안 된다 ----
# Go 의존성 표 앵커 확장의 신규 추출기. go mod tidy 가 직접 의존과 간접 의존을 서로 다른
# require ( ... ) 블록으로 나누는 것이 관례이므로 **두 번째 블록**의 // indirect 좌표도
# 표가 참조하면 해석돼야 한다(한 블록만 보면 "찾지 못함"으로 거짓 실패). 단일 줄
# `require module v1.2.3` 도 go.mod 문법이 허용하므로 같은 맵에 들어와야 한다.
# ⚠️ 디코이: `go 1.25` 지시어와 `module github.com/...` 줄은 의존성이 아니다 — naive
# 줄 분할 파서가 `go` 를 좌표로 주워 담으면 표 행 `go` | `1.25` 가 조용히 통과한다.
# 그 행은 반드시 "좌표를 찾지 못함"으로 실패해야 한다(런타임 앵커 RUNTIME.go 와 의존성
# 맵이 섞이는 부류의 결함).
mkdir -p "$TMP/go"
cat > "$TMP/go/go.mod" <<'EOF'
module github.com/example/sdk/go

go 1.25

require (
	github.com/Nerzal/gocloak/v13 v13.9.0
	golang.org/x/oauth2 v0.36.0
)

require (
	github.com/golang-jwt/jwt/v5 v5.2.1 // indirect
	github.com/Azure/go-ansiterm v0.0.0-20250102033503-faa5f7b0171c // indirect
)

require github.com/go-jose/go-jose/v4 v4.1.4
EOF
cat > "$TMP/gomod.md" <<'EOF'
# gomod fixture

<!-- doc-guard: kind=dep source=go/go.mod min=4 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| Admin | `github.com/Nerzal/gocloak/v13` | `v13.9.0` |
| OAuth2 | `golang.org/x/oauth2` | `v0.36.0` |
| Indirect | `github.com/golang-jwt/jwt/v5` | `v5.2.1` |
| JOSE | `github.com/go-jose/go-jose/v4` | `v4.1.4` |
| Pseudo | `github.com/Azure/go-ansiterm` | `v0.0.0-20250102033503-faa5f7b0171c` |
EOF
assert_ok node "$GUARD" "$TMP"

# 버전 드리프트 — 추출기가 살아 있어 실제로 대조함을 고정(빈 맵· vacuous min 통과 금지).
sed -i 's/v13\.9\.0/v99.0.0/' "$TMP/gomod.md"
assert_fails node "$GUARD" "$TMP"
sed -i 's/v99\.0\.0/v13.9.0/' "$TMP/gomod.md"
assert_ok node "$GUARD" "$TMP" # 되돌리면 다시 통과(위 실패가 버전 대조 때문임을 고정)

# 디코이: 좌표 `go` 는 go.mod 의 `go 1.25` 지시어에서 새어 나오면 안 된다.
# 표 행을 디코이 좌표로 바꾼 뒤 "찾지 못함" 메시지를 어서션한다 — assert_fails 만으로는
# min 미달 등 다른 이유로 실패해도 통과하므로(과거 전례) 메시지를 고정한다.
cat > "$TMP/gomod.md" <<'EOF'
# gomod fixture (go-directive decoy)

<!-- doc-guard: kind=dep source=go/go.mod min=1 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| Runtime leak | `go` | `1.25` |
EOF
OUT="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_fails node "$GUARD" "$TMP"
assert_contains "$OUT" "좌표 'go' 를 go/go.mod 에서 찾지 못함" "go directive must not leak into the dep map as coordinate 'go'"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 12: fromPyproject — [project].dependencies 와 [project.optional-dependencies]
# 그룹을 병합하고, 복합 지정자·# 주석·extras·환경 마커를 올바르게 다루며, classifiers /
# build-system requires 는 맵에 새면 안 된다 ----
# Python 의존성 표 앵커 확장의 신규 추출기(9/9 언어 커버). fromComposer 와 같이 runtime+dev
# 를 한 맵에 합친다. 실제 python/pyproject.toml 은 `"joserfc>=1.7,<2",   # 보안…` 형태라
# 따옴표 밖 주석을 항목에 붙이면 지정자가 오염되고, classifiers 를 스캔하면
# "Programming Language :: Python :: 3.10" 같은 쓰레기 키가 들어간다 — 둘 다 픽스처에 넣어
# 회귀를 고정한다.
mkdir -p "$TMP/python"
cat > "$TMP/python/pyproject.toml" <<'EOF'
[build-system]
requires = ["hatchling>=1.30"]
build-backend = "hatchling.build"

[project]
name = "keycloak-sdk"
classifiers = [
  "Programming Language :: Python :: 3.10",
  "Development Status :: 4 - Beta",
]
dependencies = [
  "python-keycloak>=7.1,<8",
  "joserfc>=1.7,<2",   # 보안 핵심(JWT 검증) — major 상한 고정
  "uvicorn[standard]>=0.30",
  "tomli>=2 ; python_version < '3.11'",
]

[project.optional-dependencies]
dev = [
  "pytest>=9.0",
  "ruff>=0.6",
]
EOF
cat > "$TMP/pyproject.md" <<'EOF'
# pyproject fixture

<!-- doc-guard: kind=dep source=python/pyproject.toml min=5 undocumented=1 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| Admin | `python-keycloak` | `>=7.1,<8` |
| JWT | `joserfc` | `>=1.7,<2` |
| ASGI | `uvicorn` | `>=0.30` |
| Compat | `tomli` | `>=2` |
| Test | `pytest` | `>=9.0` |
EOF
assert_ok node "$GUARD" "$TMP"

# 버전 드리프트 — 추출기가 살아 있어 실제로 대조함을 고정(빈 맵·vacuous min 통과 금지).
sed -i 's/>=7\.1,<8/>=9.9/' "$TMP/pyproject.md"
assert_fails node "$GUARD" "$TMP"
sed -i 's/>=9\.9/>=7.1,<8/' "$TMP/pyproject.md"
assert_ok node "$GUARD" "$TMP" # 되돌리면 다시 통과(위 실패가 버전 대조 때문임을 고정)

# 디코이: build-system 의 hatchling 은 의존성 맵에 새면 안 된다.
# 표 행을 hatchling 으로 바꾼 뒤 "찾지 못함" 을 어서션 — assert_fails 만으로는 min 미달
# 등 다른 이유로 실패해도 통과하므로(go.mod 디코이와 동일 패턴) 메시지를 고정한다.
# classifiers 문자열("Programming Language :: Python :: 3.10")도 같은 부류라, 맵에 키로
# 들어가면 hatchling 과 무관하게 다른 경로로 오염되지만, hatchling 미해결이 핵심 증거다.
cat > "$TMP/pyproject.md" <<'EOF'
# pyproject fixture (build-system / classifiers decoy)

<!-- doc-guard: kind=dep source=python/pyproject.toml min=1 -->

| 이름 | 좌표 | 버전 |
|---|---|---|
| Build leak | `hatchling` | `>=1.30` |
EOF
OUT="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_fails node "$GUARD" "$TMP"
assert_contains "$OUT" "좌표 'hatchling' 를 python/pyproject.toml 에서 찾지 못함" "build-system requires must not leak into the dep map as coordinate 'hatchling'"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 13: 검사 8 — 파일 크기 래칫(`<!-- doc-budget: max-bytes=N -->`) ----
# 산문 규칙("CLAUDE.md는 33 KB 이하로 유지한다")은 실패한 전례가 있다 — 이관 직후 44 KB였던
# 파일이 13일 만에 66 KB가 됐다(+50%). 아무도 규칙을 어기려 하지 않았는데도 그렇게 됐다:
# 한 줄씩 늘어나는 것을 사람은 알아챌 수 없다. 래칫은 그 자리를 메운다.
printf '%s\n' '# budget fixture' '<!-- doc-budget: max-bytes=100000 -->' 'x' > "$TMP/under.md"
assert_ok node "$GUARD" "$TMP"

printf '%s\n' '# budget fixture' '<!-- doc-budget: max-bytes=10 -->' 'padding padding padding padding' > "$TMP/over.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "doc-budget" "초과 시 doc-budget 위반을 명시해야 한다"
assert_contains "$OUT" "over.md" "위반 파일명을 지목해야 한다"

# ⚠️ 대조군 — 앵커가 없는 파일은 크기와 무관하게 통과해야 한다. 없으면 "전 문서 크기 제한"이라는
# 전혀 다른(그리고 저장소를 잠그는) 가드가 되어버린 것을 알 수 없다.
rm -f "$TMP/over.md"
printf '%s\n' '# no anchor' 'padding padding padding padding padding padding' > "$TMP/noanchor.md"
assert_ok node "$GUARD" "$TMP"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 13-b: 검사 8은 **적재되는 내용**을 재야 한다(블록 HTML 주석 제외) ----
# 블록 레벨 HTML 주석은 컨텍스트 주입 **전에** 제거되므로 토큰을 1바이트도 쓰지 않는다
# (code.claude.com/docs/en/memory#how-claude-md-files-load). 그런데 래칫이 raw를 재면 그 주석이
# 예산을 잠식한다 — 그리고 이 저장소는 **가드·이관의 설계 근거를 블록 주석으로 남기는** 관용을
# 쓴다. 즉 계상 기준이 틀리면 "근거를 지우는 것"이 예산을 맞추는 최소저항 경로가 된다.
# 이 저장소가 가장 값지게 여기는 바로 그것을. (선례: Claude Code 자신이 v2.1.211에서 같은
# 버그를 고쳤다 — raw를 재던 것을 적재분 기준으로 바꿨다.)
printf '%s\n' '# f' '<!-- doc-budget: max-bytes=60 -->' '<!-- 이 주석은 길지만 적재되지 않는다. 설계 근거를 남기는 자리다. -->' 'x' > "$TMP/c.md"
assert_ok node "$GUARD" "$TMP"

# 대조군 — 같은 분량이 **본문**이면 여전히 실패한다(주석만 면제이지 예산이 헐거워진 것이 아니다).
printf '%s\n' '# f' '<!-- doc-budget: max-bytes=60 -->' '이 문장은 주석이 아니라 본문이라 예산에 그대로 계상된다. 충분히 길게 적는다.' > "$TMP/c.md"
assert_fails node "$GUARD" "$TMP"

# ⚠️ 코드블록 **안**의 주석은 보존된다(같은 공식 문서). 펜스를 무시하고 지우면 예산이 조용히
# 헐거워지고, 주석을 보여주는 문서일수록 더 헐거워진다.
printf '%s\n' '# f' '<!-- doc-budget: max-bytes=40 -->' '```html' '<!-- 코드블록 안이라 보존된다 -->' '```' > "$TMP/c.md"
assert_fails node "$GUARD" "$TMP"
# 대조군 — 같은 주석이 펜스 **밖**이면 제거된다.
printf '%s\n' '# f' '<!-- doc-budget: max-bytes=40 -->' '<!-- 코드블록 밖이라 제거된다 -->' > "$TMP/c.md"
assert_ok node "$GUARD" "$TMP"

# ⚠️ **인라인** 주석은 블록이 아니다 — 앞에 본문이 있으면 그 줄은 통째로 적재된다.
printf '%s\n' '# f' '<!-- doc-budget: max-bytes=30 -->' '본문이 먼저 오고 <!-- 인라인 주석 --> 뒤에도 본문이 있다.' > "$TMP/c.md"
assert_fails node "$GUARD" "$TMP"

# 에러 메시지는 적재분과 raw를 **둘 다** 보여야 한다. 하나만 보이면 "왜 파일 크기와 숫자가
# 다른가"를 사람이 추측하게 되고, 그 추측이 틀리면 상한을 엉뚱하게 올린다.
printf '%s\n' '# f' '<!-- doc-budget: max-bytes=10 -->' '본문이 길다 본문이 길다 본문이 길다' '<!-- 주석 -->' > "$TMP/c.md"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "적재" "메시지가 적재 기준임을 밝혀야 한다"
assert_contains "$OUT" "raw" "raw 크기도 함께 보여야 차이를 설명할 수 있다"

# ---- 줄 수 축(`max-lines=N`) — 공식 권고가 줄 기준이므로 바이트만으로는 그 축을 못 본다 ----
printf '%s\n' '# f' '<!-- doc-budget: max-bytes=100000 max-lines=3 -->' 'a' 'b' 'c' 'd' 'e' > "$TMP/c.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "max-lines" "줄 수 초과를 지목해야 한다"
# 대조군 — 상한 안이면 통과한다.
printf '%s\n' '# f' '<!-- doc-budget: max-bytes=100000 max-lines=10 -->' 'a' 'b' > "$TMP/c.md"
assert_ok node "$GUARD" "$TMP"
# 하위호환 — `max-lines`가 없으면 줄 수는 보지 않는다(기존 앵커를 깨지 않는다).
printf '%s\n' '# f' '<!-- doc-budget: max-bytes=100000 -->' 'a' 'b' 'c' 'd' 'e' 'f' 'g' 'h' > "$TMP/c.md"
assert_ok node "$GUARD" "$TMP"

# ⚠️ 앵커는 있는데 `max-bytes`가 없으면 **실패**여야 한다. 오타 하나(`maxbytes=`)로 래칫이
# 조용히 사라지는 것이 가드를 무력화하는 최소저항 경로가 되어서는 안 된다 — 검사 9가
# "지도를 지우는 것으로 검사를 없앨 수 없다"를 고정한 것과 같은 이유다.
printf '%s\n' '# f' '<!-- doc-budget: maxbytes=100 -->' 'x' > "$TMP/c.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "max-bytes" "앵커에 max-bytes가 없으면 지목해야 한다"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 회귀 14: 검사 9 — docs/ 지도 완전성 + 상태 대조 ----
# 두 가지 드리프트가 실제로 일어난다: 문서를 추가하고 지도에 안 넣는 것, 문서를 지우고 지도를
# 안 고치는 것. 한 방향만 검사하면 반대쪽이 그대로 통과하므로 양방향으로 본다. 세 번째로,
# 지도의 상태 칸은 손으로 적는 값이라 그 자체가 복제본이 된다 — 그래서 각 문서의
# `<!-- doc-status: -->` 마커를 진실 원천으로 두고 대조한다.
mkdir -p "$TMP/docs/sub"
printf '%s\n' '# a' '<!-- doc-status: complete -->' > "$TMP/docs/sub/a.md"
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 완료 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_ok node "$GUARD" "$TMP"

# 지도에 없는 문서 → 실패
printf '%s\n' '# b' '<!-- doc-status: complete -->' > "$TMP/docs/sub/b.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "docs/sub/b.md 이 docs/README.md 에 없다" "새 문서를 지도에 안 넣으면 지목해야 한다"
rm -f "$TMP/docs/sub/b.md"

# 지도가 없는 문서를 가리킴 → 실패
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 완료 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' '| [gone](sub/gone.md) | 완료 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "존재하지 않는 docs/sub/gone.md" "지운 문서가 지도에 남아 있으면 지목해야 한다"

# 상태 불일치(문서=complete, 지도=진행) → 실패
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 진행 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "문서가 선언한 상태='완료'" "마커와 지도가 어긋나면 지목해야 한다"

# 마커 없는 문서는 '운영'이어야 한다 — 마커를 지우는 것으로 대조를 피할 수 없게 한다.
printf '%s\n' '# a' > "$TMP/docs/sub/a.md"
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 완료 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_fails node "$GUARD" "$TMP"
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 운영 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_ok node "$GUARD" "$TMP"

# ⚠️ 표 행이 아니라 산문 링크면 실패해야 한다. 여기서 조용히 넘어가면 표 서식이 바뀌는 순간
# 대조 대상이 0건이 되어 검사 전체가 공허하게 통과한다 — 이 가드가 막으려는 실패 그 자체다.
printf '%s\n' '# map' '' '- [a](sub/a.md) — 운영' > "$TMP/docs/README.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "표 행으로 색인돼 있지 않다" "산문 링크만 있으면 지목해야 한다"

# 지도 자체를 지우는 것으로도 검사를 없앨 수 없다.
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 운영 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_ok node "$GUARD" "$TMP"
rm -f "$TMP/docs/README.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "docs/README.md 이 없다" "지도를 지우면 그 자체가 실패여야 한다"

# 완료 배너가 실행 지시보다 뒤에 있으면 실패해야 한다 — 존재만 검사하면 순서가 뒤집힌 것을
# 못 본다. 위에서부터 읽는 에이전트는 배너 전에 지시를 받게 되므로 배너가 무의미해진다.
printf '%s\n' '# plan' '> For agentic workers: implement this plan task-by-task.' '<!-- doc-status: complete -->' > "$TMP/docs/sub/a.md"
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 완료 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "실행 지시보다 뒤에 있다" "배너가 지시 뒤에 있으면 지목해야 한다"
# 순서를 바로잡으면 통과해야 한다(대조군 — 없으면 "지시가 있으면 무조건 실패"인 가드와 구분 못 함).
printf '%s\n' '# plan' '<!-- doc-status: complete -->' '> For agentic workers: implement this plan task-by-task.' > "$TMP/docs/sub/a.md"
assert_ok node "$GUARD" "$TMP"

# 마지막 칸("여기서만 알 수 있는 것")이 비어 있으면 실패해야 한다.
# ⚠️ 이게 없으면 가드가 **자기가 못 잡는 열화를 유도한다** — 검사 9가 새 문서마다 지도에 줄을
# 요구하므로 최소저항 경로가 "빈 칸으로 한 줄 추가"가 되고, 그 순간 지도는 파일 목록으로 퇴화한다.
printf '%s\n' '# plan' '<!-- doc-status: complete -->' > "$TMP/docs/sub/a.md"
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 완료 |  |' > "$TMP/docs/README.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "마지막 칸" "빈 마지막 칸을 지목해야 한다"
# ⚠️ 채움문자로 길이만 맞춘 칸도 잡아야 한다. 처음에는 공백·`—`·`·`만 벗겼는데, 마침표나
# 하이픈을 20개 늘어놓으면 그대로 통과했다(실측 7종). 유니코드 구두점/기호 클래스로 벗긴다.
for filler in '....................' '--------------------' '____________________' '••••••••••••••••••••'; do
  printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' "| [a](sub/a.md) | 완료 | $filler |" > "$TMP/docs/README.md"
  assert_fails node "$GUARD" "$TMP"
done
# 한 단어짜리도 잡아야 한다(비어있음만 보면 "분해."로 통과한다).
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 완료 | 태스크 분해. |' > "$TMP/docs/README.md"
assert_fails node "$GUARD" "$TMP"
# 대조군 — 충분히 적으면 통과한다(없으면 "마지막 칸은 무조건 실패"인 가드와 구분 못 함).
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 완료 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_ok node "$GUARD" "$TMP"

# ⚠️ 배너 순서 검사는 마커의 **실제 위치**를 봐야 한다. 첫 `doc-status:` 문자열 등장을 쓰면,
# 이 규약을 설명하느라 본문에서 그 문자열을 언급하는 문서에서 검사가 공허하게 통과한다.
printf '%s\n' '# plan' '이 저장소는 doc-status: 마커로 문서 상태를 표시한다(본문의 언급).' \
  '> For agentic workers: implement this plan task-by-task.' '<!-- doc-status: complete -->' > "$TMP/docs/sub/a.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "실행 지시보다 뒤에 있다" "본문 언급이 있어도 마커 위치로 판정해야 한다"
printf '%s\n' '# plan' '<!-- doc-status: complete -->' \
  '> For agentic workers: implement this plan task-by-task.' '본문에서 doc-status: 를 언급한다.' > "$TMP/docs/sub/a.md"
assert_ok node "$GUARD" "$TMP"

# ⚠️ 완전한 마커가 **둘 이상**이면 실패해야 한다. 본문에 규약의 *예시*로 마커를 적어둔 문서가
# 생기면 첫 매치가 배너가 아니게 되어, 배너 순서 검사와 상태 대조가 둘 다 예시 기준이 된다
# (그 상태로 배너를 지시 뒤로 옮겨도 통과한다). 어느 것이 진실인지 고를 수 없으니 실패시킨다.
printf '%s\n' '# plan' '예시: <!-- doc-status: active -->' \
  '> For agentic workers: implement this plan task-by-task.' '<!-- doc-status: complete -->' > "$TMP/docs/sub/a.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "마커가 2개다" "마커가 둘 이상이면 지목해야 한다"

# ⚠️ 검사 9가 실패했는데 자기 초록 요약을 함께 찍으면 안 된다(요약이 검사가 돌았다는 신호이자
# 통과 신호로 읽힌다). 지도가 없는 파일을 가리키는 상태에서 요약이 나오면 안 된다.
printf '%s\n' '# plan' '<!-- doc-status: complete -->' > "$TMP/docs/sub/a.md"
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' \
  '| [a](sub/a.md) | 완료 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' \
  '| [gone](sub/gone.md) | 완료 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_not_contains "$OUT" "files linked" "실패한 검사가 자기 초록 요약을 찍으면 안 된다"

# ⚠️ 대조군 — docs/ 가 없는 트리는 이 검사의 대상이 아니다(가드 자신의 픽스처가 그렇다).
# 없으면 "모든 저장소에 docs/README.md를 요구"하는 전혀 다른 가드가 된 것을 알 수 없다.
rm -rf "$TMP/docs"
printf '%s\n' '# unrelated' > "$TMP/x.md"
assert_ok node "$GUARD" "$TMP"
rm -f "$TMP/x.md"

# ---- 회귀 15: 검사 9 — "미체크 0건인데 doc-status: active"(끝난 일이 「진행」을 가장) ----
# 검사 9의 마커↔지도 대조는 **둘이 함께 틀리면 침묵한다.** 실제로 그랬다: 하네스 계획서가
# 미체크 0 / 체크 69인 채 마커도 '진행' 지도도 '진행'이라 서로 정합이었고 가드는 초록이었다 —
# 일이 다 끝난 45 KB 문서가 「진행」을 주장하는데 기계가 볼 수 있는 자리가 없었다.
# 이 검사에는 외부 SSOT가 없다. 대신 `docs/README.md` 범례가 불변식을 **이미 선언한다**:
# 「진행 | 아직 열려 있는 작업. **체크박스가 실제 할 일이다**」. 그 선언을 기계로 집행한다.
mkdir -p "$TMP/docs/sub"
printf '%s\n' '# plan' '<!-- doc-status: active -->' '- [x] 하나' '- [x] 둘' > "$TMP/docs/sub/a.md"
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 진행 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_fails node "$GUARD" "$TMP"
OUT="$(node "$GUARD" "$TMP" 2>&1)" || true
assert_contains "$OUT" "미체크 항목이 0건" "전 항목이 닫힌 계획서가 '진행'을 주장하면 지목해야 한다"

# 대조군 — 미체크가 하나라도 있으면 통과한다. 없으면 "active면 무조건 실패"인 전혀 다른
# 가드가 된 것을 알 수 없다(이 파일의 다른 대조군들과 같은 이유).
printf '%s\n' '# plan' '<!-- doc-status: active -->' '- [x] 하나' '- [ ] 둘' > "$TMP/docs/sub/a.md"
assert_ok node "$GUARD" "$TMP"

# ⚠️ **역방향은 구현하지 않는다** — "미체크 > 0 ⇒ 반드시 active"는 거짓이다. 기각한 항목은
# 미체크로 남는 것이 정상이고(계획서 전례: B1·B2·B3·D2가 그렇게 남았다), 그것을 실패시키면
# 가드가 "기각을 금지"하는 정책을 새로 만드는 셈이 된다. 미체크가 남은 'complete'는 통과다.
printf '%s\n' '# plan' '<!-- doc-status: complete -->' '> For agentic workers: implement this plan task-by-task.' '- [x] 한 일' '- [ ] 기각한 항목' > "$TMP/docs/sub/a.md"
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 완료 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_ok node "$GUARD" "$TMP"

# ⚠️ 체크박스를 **전부 지우는 것**으로 우회할 수 없어야 한다. "체크된 것이 있는데 미체크가 0"만
# 보면 최소저항 경로가 "체크박스를 지운다"가 되고, 그 순간 지도의 '진행'은 아무것도 뜻하지 않게
# 된다 — 가드를 무력화하는 가장 쉬운 방법이 가드가 지키는 것을 지우는 것이어서는 안 된다.
printf '%s\n' '# plan' '<!-- doc-status: active -->' '체크박스가 하나도 없는 산문 계획서다.' > "$TMP/docs/sub/a.md"
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 진행 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_fails node "$GUARD" "$TMP"

# ⚠️ 코드펜스 안의 **예시** 체크박스로 만족시킬 수 없어야 한다. doc-status 마커에서 이미 같은
# 부류에 당했다 — 규약을 *설명하는* 문서의 예시가 배너보다 먼저 잡혀 검사가 공허하게 통과했다.
# 여기서도 ``` 안의 `- [ ]` 하나면 끝난 계획서가 영원히 열린 것처럼 보일 수 있다.
printf '%s\n' '# plan' '<!-- doc-status: active -->' '- [x] 하나' '' '```sh' '- [ ] 예시일 뿐이다' '```' > "$TMP/docs/sub/a.md"
assert_fails node "$GUARD" "$TMP"
# 대조군 — 펜스 **밖**의 같은 문자열은 여전히 유효한 미체크다(펜스 제거가 과잉이면 이게 깨진다).
printf '%s\n' '# plan' '<!-- doc-status: active -->' '- [x] 하나' '' '```sh' 'echo 예시' '```' '- [ ] 진짜 남은 일' > "$TMP/docs/sub/a.md"
assert_ok node "$GUARD" "$TMP"

# 마커 없는 문서('운영')는 체크박스와 무관하다 — 이 검사는 'active'에만 건다. 운영 문서에
# 체크박스를 요구하면 `docs/governance/process.md` 부류가 통째로 빨개진다.
printf '%s\n' '# living' '운영 문서에는 체크박스가 없어도 된다.' > "$TMP/docs/sub/a.md"
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' '| [a](sub/a.md) | 운영 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_ok node "$GUARD" "$TMP"

rm -rf "$TMP" && mkdir -p "$TMP"

# ---- 검사 10: 링크의 `#앵커` ↔ 실제 헤딩 ----
#
# 검사 5는 링크 정규식이 `#` 에서 끊겨 조각을 **구조적으로** 못 본다. 아래 넷은 그 자리를
# 지키는 동시에, 이 가드가 공허해지는 네 경로를 각각 막는다.
# ⚠️ 파일을 `docs/` 아래에 두지 말 것 — 검사 9가 "docs/ 아래 문서가 있으면 docs/README.md
# 지도가 있어야 한다"를 걸어, 앵커와 무관한 이유로 실패한다(처음에 그렇게 짰다가 6건이
# 빨개졌고, 원인은 앵커가 아니었다). 픽스처 루트에 둔다.
mk_anchor_fixture() { # $1=링크 href
  rm -rf "$TMP" && mkdir -p "$TMP"
  cp -r "$FIX/." "$TMP/"
  printf '%s\n' '# target' '' '## C# / .NET' '' '본문.' > "$TMP/t.md"
  printf '%s\n' '# src' '' "[link]($1)" > "$TMP/s.md"
}

# 정상 — `## C# / .NET` 의 GitHub 슬러그는 `c--net` 이다(구두점이 지워진 자리에 공백이 둘
# 남아 하이픈이 둘). ⚠️ 공백을 `\s+` 로 뭉쳐 `c-net` 을 기대하면 이 줄이 깨진다.
mk_anchor_fixture 't.md#c--net'
assert_ok node "$GUARD" "$TMP"

# 없는 앵커는 잡는다.
mk_anchor_fixture 't.md#c-net'
assert_fails node "$GUARD" "$TMP"

# 절대 self-link 도 본다 — 언어별 README 가 레지스트리 랜딩 페이지라 상대 링크를 못 쓰고
# 이 형태를 쓴다. 상대 링크만 보는 가드는 **정작 게시되는 쪽**을 통째로 놓친다.
mk_anchor_fixture 'https://github.com/xzawed/KeyCloakSDK/blob/main/t.md#nope'
assert_fails node "$GUARD" "$TMP"

# 외부 URL 의 조각은 우리가 판정할 수 없다 — 오탐을 내면 안 된다(대조군).
mk_anchor_fixture 'https://example.com/x#whatever'
assert_ok node "$GUARD" "$TMP"

# 펜스 안의 링크는 예시다 — 잡으면 안 된다(대조군).
rm -rf "$TMP" && mkdir -p "$TMP"
cp -r "$FIX/." "$TMP/"
printf '%s\n' '# target' '' '## C# / .NET' > "$TMP/t.md"
printf '%s\n' '# src' '' '```md' '[예시](t.md#does-not-exist)' '```' > "$TMP/s.md"
assert_ok node "$GUARD" "$TMP"

# 주석 속 헤딩은 렌더되지 않는다 — 앵커 대상으로 세면 안 된다. 거짓 초록 실측: 주석 안에
# `## Ghost` 가 있으면 `t.md#ghost` 가 통과했다(대조군은 위의 「없는 앵커는 잡는다」).
printf '%s\n' '# target' '' '<!--' '## Ghost' '-->' '' '본문.' > "$TMP/t.md"
printf '%s\n' '# src' '' '[link](t.md#ghost)' > "$TMP/s.md"
assert_fails node "$GUARD" "$TMP"
# 같은 뿌리의 둘째 결과 — 주석 속 같은 제목이 GitHub 중복 접미(-1)를 밀어, 렌더에는 없는
# `#c--net-1` 을 통과시켰다.
printf '%s\n' '# target' '' '<!--' '## C# / .NET' '-->' '' '## C# / .NET' > "$TMP/t.md"
printf '%s\n' '# src' '' '[link](t.md#c--net-1)' > "$TMP/s.md"
assert_fails node "$GUARD" "$TMP"
# 벗기기가 펜스를 망가뜨리면 안 된다 — 코드 스팬 `<!--`/`-->` 사이에 낀 펜스 여는 줄이 지워지면
# 펜스 안 `## Ghost` 가 앵커로 잡혔다(첫 판, 독립 레그가 짚음). GitHub 에서 그것은 코드다.
printf '%s\n' '# target' '' '`<!--`' '```md' '`-->`' '## Ghost' '```' > "$TMP/t.md"
printf '%s\n' '# src' '' '[link](t.md#ghost)' > "$TMP/s.md"
assert_fails node "$GUARD" "$TMP"

# ---- 닫히지 않은 블록 주석 — 줄 머리 `<!--` 가 끝내 안 닫히면 CommonMark 는 그 뒤 문서 전부를
# HTML 블록으로 삼키고 주입도 같다. 그 안의 주장·헤딩·링크를 보는 검사는 전부 조용히 건너뛰므로
# 문서마다 따로 잡는다.
printf '%s\n' '# x' '' '<!-- 닫는 표지를 잊었다' '' '## 사라진 절' > "$TMP/u.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_contains "$OUT" "u.md:3 닫히지 않은 HTML 주석" "닫히지 않은 블록 주석은 잡혀야 한다"
# 대조군 — 닫힌 주석과 펜스 안의 여는 표지(예시)는 잡지 않는다.
printf '%s\n' '# x' '' '<!-- 닫았다 -->' '' '```html' '<!-- 예시' '```' > "$TMP/u.md"
OUT="$(node "$GUARD" "$TMP" --strict 2>&1)" || true
assert_not_contains "$OUT" "닫히지 않은 HTML 주석" "닫힌 주석·펜스 안 예시는 잡지 않는다(대조군)"
rm -f "$TMP/u.md"

# 하한 — 링크를 하나도 못 뽑았는데 "불일치 0" 으로 통과하는 것이 이 부류의 공허함이다.
mk_anchor_fixture 't.md#c--net'
assert_fails node "$GUARD" "$TMP" --min-anchor-links=99
assert_ok node "$GUARD" "$TMP" --min-anchor-links=1

rm -rf "$TMP" && mkdir -p "$TMP"


# ---- 검사 10b: 절대 self-link 의 대상 파일 존재 ----
# ⚠️ 이 부류는 **검사 5(상대 경로만)와 검사 10(`#` 있는 것만) 사이로 빠져 있었다** — 없는
# 파일을 가리키는 절대 self-link 두 형태 모두 exit 0 이었다(실측). 아홉 `<lang>/README.md`
# 는 레지스트리 랜딩 페이지라 상대 링크를 못 써 전부 이 형태이고(실측 72건), 레지스트리는
# README 를 버전마다 고정하므로 깨진 링크는 **새 버전을 태워야** 고쳐진다.
mk_selfblob_fixture() { # $1=href
  rm -rf "$TMP" && mkdir -p "$TMP"
  cp -r "$FIX/." "$TMP/"
  printf '%s\n' '# target' '' '## Heading' '' '본문.' > "$TMP/t.md"
  printf '%s\n' '# src' '' "[link]($1)" > "$TMP/s.md"
}
# 있는 대상 — 앵커 없음/있음 둘 다 통과.
mk_selfblob_fixture 'https://github.com/xzawed/KeyCloakSDK/blob/main/t.md'
assert_ok node "$GUARD" "$TMP"
mk_selfblob_fixture 'https://github.com/xzawed/KeyCloakSDK/blob/main/t.md#heading'
assert_ok node "$GUARD" "$TMP"
# 없는 대상 — **앵커가 없어도** 잡아야 한다(그게 이 검사가 생긴 이유다).
mk_selfblob_fixture 'https://github.com/xzawed/KeyCloakSDK/blob/main/NOPE.md'
assert_fails node "$GUARD" "$TMP"
mk_selfblob_fixture 'https://github.com/xzawed/KeyCloakSDK/blob/main/NOPE.md#x'
assert_fails node "$GUARD" "$TMP"
# 펜스 안의 예시 링크는 실제 링크가 아니다.
rm -rf "$TMP" && mkdir -p "$TMP" && cp -r "$FIX/." "$TMP/"
printf '%s\n' '# src' '' '```' '[x](https://github.com/xzawed/KeyCloakSDK/blob/main/NOPE.md)' '```' > "$TMP/s.md"
assert_ok node "$GUARD" "$TMP"
# 남의 저장소를 가리키는 절대 링크는 우리가 판정할 수 없다 — 건드리지 않는다.
rm -rf "$TMP" && mkdir -p "$TMP" && cp -r "$FIX/." "$TMP/"
printf '%s\n' '# src' '' '[x](https://github.com/other/repo/blob/main/NOPE.md)' > "$TMP/s.md"
assert_ok node "$GUARD" "$TMP"
# 보고 줄에 개수가 실린다 — 추출이 0건이 되면 "부재 0"이 통과로 보이는 것을 막는다.
mk_selfblob_fixture 'https://github.com/xzawed/KeyCloakSDK/blob/main/t.md'
assert_contains "$(node "$GUARD" "$TMP" 2>&1)" 'self-blob targets' '보고 줄이 self-blob 개수를 싣는다'

# ---- 검사 10d: 문서를 줄 번호로 인용하지 않는다 ----
# 실측(2026-12-16): 문서→문서 줄 인용 5건 중 4건이 엉뚱한 줄을 가리켰고, 다섯 다 블록 주석 안이었다.
mk_cite_fixture() { # $1=파일 상대경로 · 나머지=줄
  _cf="$1"; shift
  rm -rf "$TMP" && mkdir -p "$TMP" && cp -r "$FIX/." "$TMP/"
  mkdir -p "$TMP/$(dirname "$_cf")"
  printf '%s\n' "$@" > "$TMP/$_cf"
}
mk_cite_fixture s.md '# src' '' '근거는 `.claude/rules/ci.md:62` 에 있다.'
assert_fails node "$GUARD" "$TMP"
assert_contains "$(node "$GUARD" "$TMP" 2>&1)" '줄 번호로 인용한다: .claude/rules/ci.md:62' '[10d] 경로째 인용을 그대로 보고한다'
mk_cite_fixture s.md '# src' '<!-- 예산 이력 — (process.md:112 「회피다」) -->'
assert_fails node "$GUARD" "$TMP"   # 블록 주석 안도 본다 — 실측 다섯이 전부 거기 있었다
mk_cite_fixture s.md '# src' '' 'DEPLOY.md:200 을 보라.'
assert_fails node "$GUARD" "$TMP"   # 줄머리 · 경로 없는 이름
mk_cite_fixture s.md '# src' '' '`.claude/rules/ci.md` 의 「Local ↔ CI divergence」 절 · `harness/x.sh:56` · `a.md` · `x.md:a`'
assert_ok node "$GUARD" "$TMP"      # 절 제목 인용 · 문서 아닌 파일의 줄 · 줄 번호 없는 문서
mk_cite_fixture s.md '# src' '' '```' 'docs/a.md:3:grep 출력 예시' '```'
assert_ok node "$GUARD" "$TMP"      # 펜스 안은 출력 예시
mk_cite_fixture docs/superpowers/plans/remaining-work.md '# reg' '' '- [ ] `x` **[L/S]** 요약 · `docs/a.md:46`'
printf '%s\n' '# map' '' '| 문서 | 상태 | 여기서만 알 수 있는 것 |' '|---|---|---|' \
  '| [reg](superpowers/plans/remaining-work.md) | 운영 | 이 문서에만 있는 것을 충분히 길게 적어 둔 마지막 칸이다 |' > "$TMP/docs/README.md"
assert_ok node "$GUARD" "$TMP"      # 등록부의 「등록 당시 위치」 형식은 예외(docs/ 지도는 검사 9 몫)
mk_cite_fixture other/remaining-work.md '# not-reg' '' '`docs/a.md:46`'
assert_fails node "$GUARD" "$TMP"   # 예외는 그 경로 하나 — 같은 이름의 다른 파일은 아니다

# ---- 검사 10e: 매 세션 주입되는 문서(CLAUDE.md · .claude/rules/*.md)에 맨 `#N` 을 적지 않는다 ----
# 실측(2026-12-16, 등록부 doc-rule-self-violation): 셋이 주입 산문에 있었고, 그중 `#543` 은 남의 저장소
# 이슈였는데 맨 번호라 이 저장소의 무관한 PR #543 으로 읽혔다.
mk_cite_fixture CLAUDE.md '# c' '' '감사(PR #104)로 갖췄다.'
assert_fails node "$GUARD" "$TMP"
assert_contains "$(node "$GUARD" "$TMP" 2>&1)" 'CLAUDE.md:3 매 세션 주입되는 문서에 맨 이슈·PR 번호가 있다: #104' '[10e] 자리와 번호를 댄다'
mk_cite_fixture .claude/rules/ci.md '# r' '' 'all nine matrices, #674).'
assert_fails node "$GUARD" "$TMP"   # 규칙 문서도 주입된다
mk_cite_fixture go/CLAUDE.md '# c' '' 'see #12'
assert_fails node "$GUARD" "$TMP"   # 하위 디렉터리의 CLAUDE.md 도 그 경로에서 주입된다
mk_cite_fixture CLAUDE.md '# c' '<!-- 경위: #1250 에서 올렸다가' '되돌렸다(#1251) -->' '' '## 4 b' '버그(firebase/php-jwt#543) · [절](#4-b) · `T$1` · #anchor'
assert_ok node "$GUARD" "$TMP"      # 블록 주석(여러 줄 포함)은 주입되지 않는다 · 남의 저장소 꼴 · 절 앵커 · 숫자 아닌 것
mk_cite_fixture CLAUDE.md '# c' '' 'The marker is `<!--`.' 'see #104'
assert_fails node "$GUARD" "$TMP"   # 코드 스팬의 `<!--` 는 주석을 열지 않는다(문서 전체 정규식이면 끝까지 삼켜 놓친다 — Grok 레그)
assert_contains "$(node "$GUARD" "$TMP" 2>&1)" 'CLAUDE.md:4 매 세션' '[10e] 그때도 원문 줄 번호를 댄다'
mk_cite_fixture CLAUDE.md '# c' '' '```' '<!-- #104 -->' '```'
assert_fails node "$GUARD" "$TMP"   # 펜스 안의 주석 꼴은 본문으로 주입된다
mk_cite_fixture CLAUDE.md '# c' '' '본문 <!-- 경위 #5 --> 계속'
assert_ok node "$GUARD" "$TMP"      # 같은 줄에서 닫히는 주석은 벗긴다
mk_cite_fixture s.md '# s' '' '(PR #104)'
assert_ok node "$GUARD" "$TMP"      # 범위는 주입 문서뿐 — 나머지 문서의 PR 번호는 이 검사 밖
mk_cite_fixture .claude/rules/sub/x.md '# r' '' '#9'
assert_fails node "$GUARD" "$TMP"   # rules/ 아래 하위 폴더도 범위다(로더의 깊이를 가정하지 않는다)

# ⚠️ **명령을 옮겨 적은 문서의 최저치가 repo-hygiene.yml 의 것과 같아야 한다.**
# 최저치(`--min-*`)는 opt-in 이라 **낮은 값은 오류가 아니라 조용히 덜 검사하는 것**이다. 그래서
# 「로컬은 초록인데 CI 의 required `doc-facts` 는 빨강」이 만들어진다 — 실측(2026-08-30):
# CLAUDE.md 가 `--min-anchor-links=23`, 워크플로가 `24` 였고 앵커 링크 하나를 잃은 PR 이
# 로컬 통과 → CI 실패였다. 산문 규칙 대신 여기서 두 자리를 마주 보게 한다(문서 예산 0).
# ⚠️ **`check-docs.mjs` 를 실행하는 줄로 한정한다** — 같은 파일에 다른 가드의 최저치
# (`check-ci-permissions.mjs --min-release=…`)가 있어, 파일 전체에서 뽑으면 남의 숫자까지 비교한다.
_REPO="$DIR/../.."
_ci_flags="$(grep 'check-docs\.mjs' "$_REPO/.github/workflows/repo-hygiene.yml" | grep -o -- '--min-[a-z-]*=[0-9]*' | sort -u | tr '\n' ' ')"
# ⚠️ 추출이 0건이면 "같다"가 공허하게 참이 된다 — 양쪽 다 비었는지부터 본다.
assert_ok test -n "$_ci_flags"
# ⚠️ **자리를 손으로 적지 않는다.** CLAUDE.md 하나만 마주 보게 했더니 CONTRIBUTING.md 와
# 계획서가 `23` 에 남아 **같은 드리프트를 되풀이했다**(실측 2026-08-31, 4자리 중 2자리).
# 명령을 옮겨 적은 문서를 **발견**해서 전부 건다 — 새 문서가 명령을 복사해도 자동으로 걸린다.
_doc_sites="$(cd "$_REPO" && git grep -l -- 'check-docs\.mjs.*--min-' -- '*.md' | tr '\n' ' ')"
assert_ok test -n "$_doc_sites"
for _ds in $_doc_sites; do
  _md_flags="$(grep -- 'check-docs\.mjs.*--min-' "$_REPO/$_ds" | grep -o -- '--min-[a-z-]*=[0-9]*' | sort -u | tr '\n' ' ')"
  assert_ok test -n "$_md_flags"
  assert_eq "$_ci_flags" "$_md_flags" \
    "$_ds 의 check-docs 최저치가 repo-hygiene.yml 과 다르다 — 낮은 쪽은 조용히 덜 검사한다(로컬만 초록)"
done

# ⚠️ **위 발견자는 `--min-` 이 붙은 줄만 본다 — 맨 명령은 못 본다.** 실측(2026-09-01):
# `development-setup.md` 의 ```bash 블록이 `node scripts/check-docs.mjs .` 였다. 최저치는
# **opt-in** 이고 `--strict` 없이는 링크 대상 부재도 경고에 그쳐 **exit 0** 이다 — 기여자가
# 그 블록을 그대로 돌리면 로컬 초록·CI 빨강이 다시 만들어진다(#345 를 낳은 그 경로).
#
# 조준점은 **펜스 안**이다. 실측 분류: 펜스 2곳(CONTRIBUTING:56 · development-setup:146)은
# 「따라 치는 명령」이고, 산문 4곳(CLAUDE.md:46 · CONTRIBUTING:145 · docs/README:64 ·
# language-support:25)은 「이 스크립트가 무엇을 한다」는 **서술**이다. 산문까지 걸면 수렴하지
# 않는다 — 서술은 플래그를 적을 이유가 없다.
_fenced="$(cd "$_REPO" && git ls-files -- '*.md' | while read -r _f; do
  awk -v F="$_f" '
    /^[[:space:]]*```/ { inf = !inf; next }
    inf && /check-docs\.mjs/ && !/--strict/ { print F ":" NR }
  ' "$_f"
done | tr '\n' ' ')"
assert_eq "" "$_fenced" \
  "펜스 안의 check-docs.mjs 가 --strict/최저치 없이 적혀 있다 — 기여자가 그대로 돌리면 exit 0 이다"

# ---- 검사 10c: 아카이브 blob 참조(`git show <sha>:<path>`) ----
#
# 이 저장소는 계획서를 **아카이브하고 읽는 명령만 남기는** 규약을 쓴다(#365 · #373). 그 명령이
# 판정 방법의 유일한 소재지인데, sha 한 글자가 틀려도 문서는 멀쩡해 보이고 지식만 사라진다.
# 픽스처 안에 진짜 git 저장소를 만들어 **참인 참조와 거짓 참조를 나란히** 놓는다 —
# 그래야 실패가 "참조가 틀렸다" 때문인지 "여기가 git 저장소가 아니다" 때문인지 갈린다.
rm -rf "$TMP"; mkdir -p "$TMP"; cp -r "$FIX/." "$TMP/"
( cd "$TMP" \
  && git init -q . \
  && git add -A \
  && git -c user.email=t@example.invalid -c user.name=t commit -qm fixture ) >/dev/null 2>&1
_sha="$(cd "$TMP" && git rev-parse --short=8 HEAD)"
assert_ok test -n "$_sha"

# (a) 실재하는 참조 → 통과. 최저치도 함께 켜서 추출이 실제로 1건 잡혔음을 고정한다.
printf '\n아카이브: `git show %s:ok.md` 로 읽는다.\n' "$_sha" >> "$TMP/ok.md"
assert_ok node "$GUARD" "$TMP" --min-blob-refs=1

# (b) sha 를 존재하지 않는 값으로 → 실패해야 한다(문서는 그대로 멀쩡해 보인다).
_out="$(node "$GUARD" "$TMP" --min-blob-refs=1 2>&1 || true)"
assert_contains "$_out" "archive blob refs" "정상 경로에서 참조 수를 인쇄한다"
sed -i "s/git show $_sha:ok.md/git show deadbeefdeadbeef:ok.md/" "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP" --min-blob-refs=1
_out="$(node "$GUARD" "$TMP" --min-blob-refs=1 2>&1 || true)"
assert_contains "$_out" "아카이브 참조가 해석되지 않는다" "죽은 sha 를 그 이유로 지목한다"

# (c) 경로만 틀린 경우도 잡아야 한다 — sha 가 살아 있으면 통과하는 절반짜리 검사를 막는다.
sed -i "s/git show deadbeefdeadbeef:ok.md/git show $_sha:does-not-exist.md/" "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP" --min-blob-refs=1

# (d) 공허성 대조군 — 참조 표기가 바뀌어 추출이 0건이 되면 "해석 실패 0"이 통과로 보인다.
sed -i "/아카이브:/d" "$TMP/ok.md"
assert_ok    node "$GUARD" "$TMP"                      # 참조가 없으면 검사할 것도 없다
assert_fails node "$GUARD" "$TMP" --min-blob-refs=1    # 그러나 최저치를 켜면 무효 측정으로 실패한다

# ---- kind=runtime 두 번째 오라클: 최신 릴리스 태그(= 소비자가 지금 받는 것) ----
# 트리만 보는 가드는 "곧"과 "지금"이 갈리는 동안 문서의 거짓을 **초록으로 집행한다**
# (실현: #389 가 JVM 하한을 21→17 로 내렸는데 릴리스가 없어 Maven Central 은 21 이었고,
# 문서 17 ↔ pom 17 이 맞는다는 이유로 가드는 통과했다). 여기서는 픽스처 안에 진짜 저장소와
# 태그를 만들어 **트리와 게시본이 갈린 상태**를 재현한다.
rm -rf "$TMP"; mkdir -p "$TMP"; cp -r "$FIX/." "$TMP/"
mkdir -p "$TMP/node"
printf '{ "engines": { "node": ">=22" } }\n' > "$TMP/node/package.json"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node -->' 'Node `>=22` 이상이 필요하다.' > "$TMP/oracle.md"
git init -q "$TMP" >/dev/null 2>&1
git -C "$TMP" add -A >/dev/null 2>&1
git -C "$TMP" -c user.email=t@example.invalid -c user.name=t commit -qm published >/dev/null 2>&1
git -C "$TMP" tag node-v1.0.0 >/dev/null 2>&1
assert_eq "node-v1.0.0" "$(git -C "$TMP" tag -l 'node-v*')" "픽스처에 게시본 태그가 실제로 생겼다"

# (a) 트리 == 게시본 → 오늘과 같은 동작.
assert_ok node "$GUARD" "$TMP"

# (b) 트리만 하한을 올리고 게시본은 그대로 → 격차. 기록이 없으면 **실패**해야 한다.
#     ⚠️ 이 변이는 문서와 트리를 함께 옮기므로 **기존 검사 1은 통과한다** — 즉 새 규칙만이
#     원인이다. 구 스크립트는 여기서 초록이었다.
printf '{ "engines": { "node": ">=24" } }\n' > "$TMP/node/package.json"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node -->' 'Node `24+` 이상이 필요하다.' > "$TMP/oracle.md"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "게시본(node-v1.0.0)" "실패 이유가 게시본 오라클임을 지목한다"

# (c) 격차를 앵커에 기록하고 본문이 그 값을 말하면 통과한다(막는 것은 하향이 아니라 침묵이다).
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node published=>=22 -->' \
  'Node `24+` 이상이 필요하다 — 게시본은 아직 `>=22` 다.' > "$TMP/oracle.md"
assert_ok node "$GUARD" "$TMP"

# (d) 속성값이 게시본과 다르면 실패한다(아무 숫자나 적어 통과시키는 길을 막는다).
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node published=>=20 -->' \
  'Node `24+` 이상이 필요하다 — 게시본은 아직 `>=20` 다.' > "$TMP/oracle.md"
assert_fails node "$GUARD" "$TMP"

# (e) 속성만 있고 본문이 그 값을 안 말하면 실패한다 — HTML 주석은 독자에게 보이지 않는다.
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node published=>=22 -->' \
  'Node `24+` 이상이 필요하다.' > "$TMP/oracle.md"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "본문에 안 보인다" "본문 부재를 그 이유로 지목한다"

# (e2) 부분문자열 오탐부재 — 게시본 값이 **다른 버전 안에** 들어 있을 때 통과하면 안 된다.
#      독립 검증 레그가 지목한 자리다: 맨 `includes` 면 게시본 `>=2` 가 본문의 `24` 에 걸려
#      "본문이 격차를 말했다"로 읽힌다. 독자는 미출시 숫자만 보고 격차를 끝내 모른다.
printf '{ "engines": { "node": ">=24" } }\n' > "$TMP/node/package.json"
git -C "$TMP" tag -d node-v1.0.0 >/dev/null 2>&1
git -C "$TMP" add -A >/dev/null 2>&1
git -C "$TMP" -c user.email=t@example.invalid -c user.name=t commit -qm bump >/dev/null 2>&1
printf '{ "engines": { "node": ">=2" } }\n' > "$TMP/node/package.json"
git -C "$TMP" add -A >/dev/null 2>&1
git -C "$TMP" -c user.email=t@example.invalid -c user.name=t commit -qm published2 >/dev/null 2>&1
git -C "$TMP" tag node-v2.0.0 >/dev/null 2>&1
printf '{ "engines": { "node": ">=24" } }\n' > "$TMP/node/package.json"
# 본문은 게시본 값 ">=2" 를 **문자열로는 담고 있다** — ">=24" 안에. 맨 includes 면 통과한다.
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node published=>=2 -->' \
  'Node `>=24` 이상이 필요하다.' > "$TMP/oracle.md"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "본문에 안 보인다" '">=24" 안의 ">=2" 를 게시본 언급으로 세지 않는다'
# 대조군: 같은 값을 경계가 선 자리에 쓰면 통과해야 한다(규칙이 과잉이 아님을 고정).
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node published=>=2 -->' \
  'Node `>=24` 이상이 필요하다 — 게시본은 아직 `>=2` 다.' > "$TMP/oracle.md"
assert_ok node "$GUARD" "$TMP"
# 원상복구: 아래 (f)는 node-v1.0.0/`>=22` 조합을 전제한다.
git -C "$TMP" tag -d node-v2.0.0 >/dev/null 2>&1
printf '{ "engines": { "node": ">=22" } }\n' > "$TMP/node/package.json"
git -C "$TMP" add -A >/dev/null 2>&1
git -C "$TMP" -c user.email=t@example.invalid -c user.name=t commit -qm restore >/dev/null 2>&1
git -C "$TMP" tag node-v1.0.0 >/dev/null 2>&1

# (f) 반대 방향 — 릴리스로 격차가 닫혔는데 속성이 남아 있으면 실패한다.
#     이게 없으면 `published=` 는 한 번 달고 영원히 통과시키는 면제 딱지가 된다.
printf '{ "engines": { "node": ">=22" } }\n' > "$TMP/node/package.json"
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node published=>=22 -->' \
  'Node `>=22` 이상이 필요하다.' > "$TMP/oracle.md"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "격차가 없는데" "닫힌 격차의 잔여 속성을 지목한다"

# (g) 공허성 — 태그가 하나도 없으면 게시본 대조는 조용히 0건이 되고 "격차 없음"과
#     구별되지 않는다. ⚠️ 가정이 아니다: 태그 변수가 비면 `git show ":path"` 가
#     **인덱스**를 읽어 트리와 같은 값을 돌려준다(실측). 그래서 스킵이 아니라 실패다.
printf '%s\n' '<!-- doc-guard: kind=runtime lang=node -->' 'Node `>=22` 이상이 필요하다.' > "$TMP/oracle.md"
assert_ok node "$GUARD" "$TMP"
git -C "$TMP" tag -d node-v1.0.0 >/dev/null 2>&1
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "게시본 오라클이 통째로 공허하다" "태그 부재를 공허로 지목한다"

# (h) 대조군 — 저장소가 아니면 두 번째 오라클은 아예 돌지 않는다(픽스처 전체가 그 상태다).
#     이게 성립해야 위 (g)의 실패가 "태그가 없다"이지 "git 이 없다"가 아니다.
rm -rf "$TMP/.git"
assert_ok node "$GUARD" "$TMP"

# ---- 검사 8b: doc-budget 을 **올리는 것** 자체 ----
# 검사 8 은 상한 초과만 본다. 상한을 올려 버리면 그 초과가 사라지므로 인상은 오래 무가드였다.
# 규칙: 인상은 교환이어야 하고(앵커 주석에 `옛값 → 새값`), 무심사 상한(BUDGET_RAISE_CAP)을 넘으면 사람 판정이다.
# ⚠️ 오라클은 트리가 아니라 `main` 이다 — 트리끼리 비교하면 인상이 보이지 않는다.
# ⚠️ 상한 값은 **가드에서 읽는다** — 그 값을 바꾸는 diff 가 사람 판정이고(CLAUDE.md 문서 규칙), 이 시험이 고정하는 것은
# 기제(상한 + 1 은 실패 · 상한은 통과)다. 못 읽으면 FAIL 이다(경계 사례가 공허해진다).
_cap="$(tr -d '\r' < "$GUARD" | sed -n 's/^const BUDGET_RAISE_CAP = \([0-9][0-9]*\)$/\1/p')"
assert_eq "ok" "$(case "$_cap" in '' | *[!0-9]*) echo "NOCAP:$_cap" ;; *) echo ok ;; esac)" \
  "[8b] check-docs.mjs 에서 BUDGET_RAISE_CAP 을 못 읽었다 — 경계 사례가 공허해진다"
budget_doc() { # <max-bytes> [로그줄]
  { printf '# fixture\n<!-- doc-budget: max-bytes=%s -->\n' "$1"
    [ $# -ge 2 ] && printf '<!-- %s -->\n' "$2"
    printf '\n본문.\n'; } > "$TMP/budget.md"
}
rm -rf "$TMP"; mkdir -p "$TMP"; cp -r "$FIX/." "$TMP/"
budget_doc 1000
git init -q -b main "$TMP" >/dev/null 2>&1
git -C "$TMP" add -A >/dev/null 2>&1
git -C "$TMP" -c user.email=t@example.invalid -c user.name=t commit -qm base >/dev/null 2>&1
assert_eq "main" "$(git -C "$TMP" rev-parse --abbrev-ref HEAD)" "픽스처 기준 브랜치가 main 이다"

# (a) 변화 없음 → 통과.
assert_ok node "$GUARD" "$TMP"

# (b) 인하 → 통과(조이는 방향은 묻지 않는다).
budget_doc 900
assert_ok node "$GUARD" "$TMP"

# (c) 인상 + 기록 없음 → 실패.
budget_doc 1100
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "앵커 주석에 그 기록이 없다" "인상을 기록 부재로 지목한다"

# (d) 인상 + 기록 있음 + 상한 이내 → 통과. 이게 대조군이다 —
#     없으면 (c)의 실패가 「인상이라서」인지 「기록이 없어서」인지 갈리지 않는다.
budget_doc 1100 '1000 → 1100 (교환 기록)'
assert_ok node "$GUARD" "$TMP"

# (e) 쉼표·굵게 표기도 기록으로 인정한다(저장소 관용: `24,159 → **24,380**`).
budget_doc 1100 '1,000 → **1,100** (교환 기록)'
assert_ok node "$GUARD" "$TMP"

# (f) 인상 상한 + 1 — 기록이 있어도 무심사 상한을 넘으면 사람 판정이다.
budget_doc "$((1000 + _cap + 1))" "1000 → $((1000 + _cap + 1)) (교환 기록)"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "사람 판정" "상한 초과를 사람 판정으로 지목한다"

# (g) 경계 — 정확히 상한만큼은 통과한다(경계가 상한 값 그대로임을 고정한다).
budget_doc "$((1000 + _cap))" "1000 → $((1000 + _cap)) (교환 기록)"
assert_ok node "$GUARD" "$TMP"

# (h) 기록이 **다른 쌍**이면 인정하지 않는다 — 아무 화살표나 통과시키면 규칙이 장식이 된다.
budget_doc 1100 '9999 → 8888 (무관한 기록)'
assert_fails node "$GUARD" "$TMP"

# (i) 공허 방지 — 기준(main)을 못 잡으면 스킵이 아니라 실패다.
budget_doc 1000
git -C "$TMP" branch -m main other >/dev/null 2>&1
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "검사 8b 가 통째로 공허하다" "기준 부재를 공허로 지목한다"

# (j) 대조군 — 저장소가 아니면 검사 8b 는 아예 돌지 않는다(그래야 (i)가 「git 부재」가 아니다).
rm -rf "$TMP/.git"
assert_ok node "$GUARD" "$TMP"

# ---- 검사 8e: 래칫을 **내리는 것** — 줄인 몫이 상한에 남지 않는다 ----
# 8 의 머리 주석이 「줄일 때마다 사람이 숫자를 함께 내린다」를 규칙으로 적었지만 산문이었다.
# ⚠️ 이 저장소에서만 돈다(8c 와 같은 조건 — 가드 자신이 그 트리에 있는가). 위 회귀 13·8b 의
#    픽스처는 큰 예산에 한 줄 본문을 쓰므로, 조건이 없으면 전부 여유 위반이 된다.
#    그래서 이 픽스처에서는 8c 의 오류가 함께 나온다 — 판정은 종료코드가 아니라 8e 문구로 한다.
slack_fix() { # <max-bytes> [in-repo?]
  rm -rf "$TMP"; mkdir -p "$TMP"
  [ "${2:-yes}" = yes ] && { mkdir -p "$TMP/scripts"; : > "$TMP/scripts/check-docs.mjs"; }
  printf '# slack fixture\n<!-- doc-budget: max-bytes=%s -->\n\n본문 한 줄.\n' "$1" > "$TMP/slack.md"
}
# 적재 크기는 가드 자신에게 묻는다 — 손으로 세면 주석 제거 규칙을 테스트가 다시 구현하게 된다.
slack_fix 1
_loaded="$(node "$GUARD" "$TMP" 2>&1 | sed -n 's/.*slack\.md: 적재 \([0-9][0-9]*\)B > doc-budget 1B.*/\1/p' | head -1)"
assert_ok test -n "$_loaded"

# (a) 여유 301B → 실패를 지목하고, 내릴 값을 그대로 인쇄한다.
slack_fix $((_loaded + 301))
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "slack.md: 적재 ${_loaded}B 가 doc-budget" "여유 301B 를 8e 가 지목한다"
# ⚠️ 닫는 괄호까지 본다 — `max-bytes=33` 은 옛 예산 `max-bytes=334` 의 부분 문자열이라, 괄호가 없으면
#    「옛 값을 인쇄한다」는 변이가 이 단언을 그대로 통과했다(probe.sh SILENT, 2026-10-28).
assert_contains "$_out" "max-bytes=${_loaded})" "내릴 값(현재 적재)을 인쇄한다"

# (b) 경계 — 정확히 300B 는 통과한다(상한이 실제로 300 임을 고정한다).
slack_fix $((_loaded + 300))
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_not_contains "$_out" "여유 상한" "여유 300B 는 8e 가 묻지 않는다"

# (c) 대조군 — 저장소가 아니면 8e 는 돌지 않는다(그래야 (a)가 「8e 라서」 실패한 것이다).
slack_fix $((_loaded + 301)) no
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_not_contains "$_out" "여유 상한" "저장소 밖 픽스처는 8e 대상이 아니다"

# ---- 검사 8f: 원본 래칫(옵트인 `max-raw-bytes`) — 주석도 센다 ----
# 8 은 적재분만 재서 예산이 묶은 산문이 블록 주석으로 옮겨 붙었다(등록부: 36 일에 주석 633 → 60,409B).
# 옵트인한 문서에는 원본에도 같은 규칙 — 초과 실패 · main 대비 인상은 기록 + 300B 이내 · 키 삭제 실패 · 여유 ≤ 300B.
# ⚠️ 키 값은 여섯 자리로 채운다 — 앵커 줄도 원본에 들어가므로, 자릿수가 바뀌면 사례마다 원본 크기가 달라져
#    아래에서 한 번 잰 크기(`_raw`)가 경계 사례에서 거짓이 된다(8e 의 적재분은 앵커가 주석이라 이 문제가 없다).
raw_doc() { # <max-raw-bytes 또는 -> [로그줄]
  { if [ "$1" = - ]; then printf '# raw fixture\n<!-- doc-budget: max-bytes=100000 -->\n'
    else printf '# raw fixture\n<!-- doc-budget: max-bytes=100000 max-raw-bytes=%06d -->\n' "$1"; fi
    [ $# -ge 2 ] && printf '<!-- %s -->\n' "$2"
    printf '<!--\n주석 본문은 적재되지 않지만 원본에는 들어간다.\n-->\n\n본문.\n'; } > "$TMP/raw.md"
}
raw_repo() { # <기준 max-raw-bytes 또는 -> — 기준 커밋이 있는 main 픽스처
  rm -rf "$TMP"; mkdir -p "$TMP"; cp -r "$FIX/." "$TMP/"
  raw_doc "$1"
  git init -q -b main "$TMP" >/dev/null 2>&1
  git -C "$TMP" add -A >/dev/null 2>&1
  git -C "$TMP" -c user.email=t@example.invalid -c user.name=t commit -qm base >/dev/null 2>&1
}
# 원본 크기는 가드 자신에게 묻는다(1 바이트 상한을 걸면 실제 크기를 인쇄한다).
raw_repo 1
_raw="$(node "$GUARD" "$TMP" 2>&1 | sed -n 's/.*raw\.md: 원본 \([0-9][0-9]*\)B > max-raw-bytes 1B.*/\1/p' | head -1)"
assert_ok test -n "$_raw"
raw_repo 5000

# (a) 상한 안 · 변화 없음 → 통과.
assert_ok node "$GUARD" "$TMP"

# (b) 원본 초과 → 실패. 주석 바이트까지 세었는지가 이 사례의 요점이다(적재분은 상한 한참 아래다).
raw_doc $((_raw - 1))
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "raw.md: 원본 ${_raw}B > max-raw-bytes $((_raw - 1))B" "원본 초과를 8f 가 지목한다"

# (c) 경계 — 원본 == 상한이면 통과한다.
raw_doc "$_raw"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_not_contains "$_out" "max-raw-bytes ${_raw}B (초과" "원본 == 상한은 초과가 아니다"

# (d) main 대비 인상 + 기록 없음 → 실패. (e) 기록 있음 → 통과(대조군). 기록의 줄도 원본에 들어가므로 상한을 넉넉히.
raw_doc 5100
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "max-raw-bytes 를 5000 → 5100 (+100B) 로 올렸는데 앵커 주석에 그 기록이 없다" "원본 인상을 기록 부재로 지목한다"
raw_doc 5100 '5000 → 5100 (교환 기록)'
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_not_contains "$_out" "max-raw-bytes 를 5000" "기록된 원본 인상은 통과한다"

# (f) 인상 상한 + 1 — 기록이 있어도 상한을 넘는다. (g) 정확히 상한만큼은 통과한다.
raw_doc "$((5000 + _cap + 1))" "5000 → $((5000 + _cap + 1)) (교환 기록)"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "max-raw-bytes 인상 +$((_cap + 1))B 가 무심사 상한 ${_cap}B 를 넘는다" "원본 인상 상한을 지목한다"
raw_doc "$((5000 + _cap))" "5000 → $((5000 + _cap)) (교환 기록)"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_not_contains "$_out" "max-raw-bytes 인상" "원본 인상이 정확히 상한이면 상한 안이다"

# (h) 기준에 있던 키를 지우면 실패한다 — 지우는 것은 무한 인상이다.
raw_doc -
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "max-raw-bytes=5000 가 앵커에서 사라졌다" "원본 래칫 삭제를 지목한다"

# (i) 대조군 — 기준에 키가 없던 문서가 키를 새로 거는 것은 인상이 아니다.
raw_repo -
raw_doc 5000
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_not_contains "$_out" "max-raw-bytes 를" "처음 거는 키는 인상이 아니다"
assert_not_contains "$_out" "앵커에서 사라졌다" "처음 거는 키는 삭제가 아니다"

# (j) 여유 — 이 저장소(가드 자신이 있는 트리)에서만 본다. 301B 는 실패하고 내릴 값을 닫는 괄호까지 인쇄한다
#     (`max-raw-bytes=33` 은 `=334` 의 부분 문자열이다 — 8e 에서 SILENT 를 낸 그 부류).
raw_repo -
raw_doc $((_raw + 301))
mkdir -p "$TMP/scripts"; : > "$TMP/scripts/check-docs.mjs"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "raw.md: 원본 ${_raw}B 가 max-raw-bytes $((_raw + 301))B 보다 301B 작다" "원본 여유 301B 를 8f 가 지목한다"
assert_contains "$_out" "max-raw-bytes=${_raw})" "내릴 값(현재 원본)을 인쇄한다"
# ⚠️ 아래 둘은 8f 문구로만 판정한다 — 이 픽스처는 큰 적재 예산이라 8e 의 「여유 상한」도 함께 나온다.
raw_doc $((_raw + 300))
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_not_contains "$_out" "B 가 max-raw-bytes" "원본 여유 300B 는 묻지 않는다"
rm -f "$TMP/scripts/check-docs.mjs"
raw_doc $((_raw + 301))
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_not_contains "$_out" "B 가 max-raw-bytes" "저장소 밖 픽스처는 원본 여유를 보지 않는다"

# (k) 앵커는 문서당 하나다 — 첫 매치만 쓰이므로, 앞에 놓인 사본(예시·펜스)이 키 없이 서면 진짜 앵커의 8f 가
#     통째로 꺼진다(독립 레그 지목 2026-10-28). 사본이 하나라도 있으면 실패하고, 하나뿐이면 묻지 않는다.
raw_repo -
{ printf '# raw fixture\n```\n<!-- doc-budget: max-bytes=999999 -->\n```\n'
  printf '<!-- doc-budget: max-bytes=100000 max-raw-bytes=005000 -->\n\n본문.\n'; } > "$TMP/raw.md"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "raw.md: doc-budget 앵커가 2개다" "앵커 사본을 지목한다"
raw_doc 5000
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_not_contains "$_out" "앵커가" "앵커 하나는 묻지 않는다"
# (l) 키도 앵커당 하나다 — 둘이면 첫 값만 쓰여 뒤의 값이 거짓말이 된다.
printf '# raw fixture\n<!-- doc-budget: max-bytes=100000 max-raw-bytes=005000 max-raw-bytes=009000 -->\n\n본문.\n' > "$TMP/raw.md"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "raw.md: doc-budget 앵커에 max-raw-bytes 가 2번 있다" "키 중복을 지목한다"
# (m) 공백 없이 붙인 중복도 중복이다(2 차 레그 지목) — `max-raw-bytes=100,max-raw-bytes=99999`.
printf '# raw fixture\n<!-- doc-budget: max-bytes=100000 max-raw-bytes=005000,max-raw-bytes=099999 -->\n\n본문.\n' > "$TMP/raw.md"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "raw.md: doc-budget 앵커에 max-raw-bytes 가 2번 있다" "붙여 쓴 키 중복을 지목한다"
# (n) 키를 적었는데 읽을 수 없으면 실패다 — 쉼표(인상 기록이 받아 주는 표기)나 `=` 앞의 공백이면 키가 조용히 무시되어
#     처음 거는 문서에서는 8f 가 통째로 안 돌았다(2 차 레그 지목 · 오타 하나로 래칫이 사라지는 부류).
for _bad in 'max-raw-bytes=12,400' 'max-raw-bytes =12400'; do
  printf '# raw fixture\n<!-- doc-budget: max-bytes=100000 %s -->\n\n본문.\n' "$_bad" > "$TMP/raw.md"
  _out="$(node "$GUARD" "$TMP" 2>&1 || true)"
  assert_contains "$_out" "raw.md: doc-budget 앵커의 max-raw-bytes 를 읽지 못했다" "읽지 못한 키를 지목한다: $_bad"
done
# (o) 앵커를 읽지 못하면 실패다 — 앵커 주석 안의 `>` 하나가 정규식을 끊어 그 문서의 예산 검사가 통째로 사라졌다
#     (2 차 레그 지목 · 실측: 초과 2,006B 인 문서가 무보고, `>` 만 뺀 대조군은 지목됐다 — 적재 예산에도 있던 구멍이다).
printf '# raw fixture\n<!-- doc-budget: max-bytes=10 note: raw>loaded -->\n\n본문이 상한보다 길다.\n' > "$TMP/raw.md"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "raw.md: doc-budget 앵커를 읽지 못했다" "읽지 못한 앵커를 지목한다"

# ---- 검사 8c 경고: 전역 트립와이어의 90% 에 닿은 문서는 미리 알린다 ----
# 실패(100%)만 있던 시절에는 원장이 82% 가 될 때까지 아무 신호가 없었다(2026-10-28 실측).
# 8c 는 .md 가 30 개 미만이면 「순회가 깨졌다」로 일찍 돌아가므로 픽스처에 30 개를 깐다.
warn_fix() { # <bytes of big.md>
  rm -rf "$TMP"; mkdir -p "$TMP/scripts" "$TMP/pad"; : > "$TMP/scripts/check-docs.mjs"
  _i=0; while [ "$_i" -lt 30 ]; do printf '# p%s\n' "$_i" > "$TMP/pad/p$_i.md"; _i=$((_i + 1)); done
  head -c "$1" /dev/zero | tr '\0' 'x' > "$TMP/big.md"
}
warn_fix 235930
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "::warning::big.md: 235930B 가 전역 상한" "90% 에 닿으면 경고한다"
assert_not_contains "$_out" "::error::big.md: 235930B" "경고 구간은 실패가 아니다(앵커 없음 오류는 8c 의 정상 출력이다)"
# 대조군 — 90% 바로 아래(235,929B)는 조용하다.
warn_fix 235929
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_not_contains "$_out" "big.md: 235929B 가 전역 상한" "90% 미만은 경고하지 않는다"

# ---- 검사 11 — 선언된 파생 계수 (kind=count) ----
# 겨누는 것: 열거하면 답이 나오는 수를 문서가 말할 때, 그 수가 열거와 갈리는가.
# ⚠️ 실측 배경 — 기각 체크리스트가 7 → 8 이 됐는데 원천만 갱신되고 원격 사본 둘이
#    7 로 남았다. 두 사본은 서로 일치했으므로 「문서 내부 자기일치」로는 못 잡는다.
count_fix() {
  rm -rf "$TMP"; mkdir -p "$TMP/docs/governance" "$TMP/docs/superpowers/plans"
  {
    printf '<!-- doc-status: living -->\n# p\n\n## 3. 기각\n\n'
    n=1; while [ "$n" -le "$1" ]; do printf '%d. item\n' "$n"; n=$((n + 1)); done
    printf '\n## 4. next\n'
  } > "$TMP/docs/governance/process.md"
  printf '<!-- doc-status: active -->\n# r\n\n- [ ] a\n- [x] b\n- [ ] c\n' \
    > "$TMP/docs/superpowers/plans/remaining-work.md"
  {
    printf '# map\n\n| 문서 | 상태 | 여기서만 알 수 있는 것 |\n|---|---|---|\n'
    printf '| [p](governance/process.md) | 운영 | 이 문서에만 있는 설명이 여기 들어가고 길이 하한을 넘긴다 |\n'
    printf '| [r](superpowers/plans/remaining-work.md) | 진행 | 이 문서에만 있는 설명이 여기 들어가고 길이 하한을 넘긴다 |\n'
  } > "$TMP/docs/README.md"
}
# (a) 정상 — 주장이 열거와 같으면 통과한다.
count_fix 8
printf '# c\n\n<!-- doc-guard: kind=count source=rejection-checklist -->\n항목은 `8`개다.\n' > "$TMP/claim.md"
assert_ok node "$GUARD" "$TMP"

# (b) 주장이 열거와 갈리면 실패한다 — 이 검사의 본체.
printf '# c\n\n<!-- doc-guard: kind=count source=rejection-checklist -->\n항목은 `7`개다.\n' > "$TMP/claim.md"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "문서=7 실제=8" "갈린 값을 양쪽 다 찍는다"

# (c) 열거가 늘면(원천만 바뀌면) 같은 주장이 실패한다 — 원격 사본 드리프트의 재현.
count_fix 9
printf '# c\n\n<!-- doc-guard: kind=count source=rejection-checklist -->\n항목은 `8`개다.\n' > "$TMP/claim.md"
assert_fails node "$GUARD" "$TMP"

# (d) 주장이 창(앵커 뒤 3줄) 밖으로 밀리면 **침묵이 아니라 실패**다.
count_fix 8
printf '# c\n\n<!-- doc-guard: kind=count source=rejection-checklist -->\n\n\n\n항목은 `8`개다.\n' > "$TMP/claim.md"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "백틱으로 감싼 정수가 없다" "표기를 못 찾으면 fail-closed"

# (e) 모르는 source 는 조용히 넘기지 않는다.
printf '# c\n\n<!-- doc-guard: kind=count source=nope -->\n항목은 `8`개다.\n' > "$TMP/claim.md"
assert_fails node "$GUARD" "$TMP"

# (f) 열거를 못 찾으면(헤딩이 깨지면) 스킵이 아니라 실패다 — 공허 방지.
count_fix 8
sed -i 's/^## 3\. 기각/## 3x 기각/' "$TMP/docs/governance/process.md"
printf '# c\n\n<!-- doc-guard: kind=count source=rejection-checklist -->\n항목은 `8`개다.\n' > "$TMP/claim.md"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "열거를 세지 못했다" "추출 실패를 통과로 읽지 않는다"

# (g) 창 안에 정수 백틱이 **둘 이상**이면 실패한다 — 「첫 것만 본다」로 두면 검사된 수
#     옆에 두 번째 주장을 밀어 넣고 초록으로 지나갈 수 있다(독립 레그가 지목한 구멍).
#     수 둘을 말하려면 앵커 둘을 둔다.
count_fix 8
printf '# c\n\n<!-- doc-guard: kind=count source=rejection-checklist -->\n항목은 `8`개인데 다른 곳은 `99` 라 적는다.\n' > "$TMP/claim.md"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "정수 백틱이 2개" "여러 주장을 지목한다"

# (h) 대조군 — 정수가 아닌 백틱은 방해가 되지 않는다.
printf '# c\n\n<!-- doc-guard: kind=count source=rejection-checklist -->\n항목은 `8`개다(`process.md` 가 원천).\n' > "$TMP/claim.md"
assert_ok node "$GUARD" "$TMP"

# (i) 앵커 개수 하한 — 기본 0 이라 픽스처에 영향이 없고(위 케이스들이 그 대조군),
#     명시하면 문다. ⚠️ 상수로 박았다가 픽스처 75건을 깨뜨린 실측이 있다.
count_fix 8
printf '# c\n\n<!-- doc-guard: kind=count source=rejection-checklist -->\n항목은 `8`개다.\n' > "$TMP/claim.md"
assert_ok node "$GUARD" "$TMP" --min-count-anchors=1
assert_fails node "$GUARD" "$TMP" --min-count-anchors=2

# ---- 역방향: 매니페스트에만 있고 문서에 없는 의존성 ----
# 실측 결함(2026-09-22): `kind=dep` 는 **단방향**이었다 — 문서가 적은 좌표만 매니페스트에서
# 찾아 값을 대조했고, 매니페스트에만 있는 것은 아무도 세지 않았다. `rust/Cargo.toml` 에
# 문서에 없는 의존성 한 줄을 넣어도 exit 0 이었다. `min=N` 은 **문서 쪽 행 수**의 하한이라
# 매니페스트가 자라도 안 움직인다.
# ⚠️ 앞 블록(`count_fix`)이 `$TMP` 에 `docs/` 트리를 남긴다 — 그대로 두면 검사 9(지도)가
# 울어 이 블록의 **통과 케이스**가 엉뚱한 이유로 빨개진다(실측). 자기완결로 만든다.
_reset() { rm -rf "$TMP"; mkdir -p "$TMP"; cp -r "$FIX/." "$TMP/"; }

_reset
printf '%s\n' '    implementation("org.example:gamma:7.8.9")' >> "$TMP/src/build.gradle.kts"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "문서에 없는 좌표" "매니페스트에만 있는 좌표를 지목한다"
assert_contains "$_out" "org.example:gamma" "어느 좌표인지 이름으로 말한다"

# 대조군 (a) — `undocumented=N` 으로 선언하면 통과한다(강제하는 것은 「전부 문서화」가
# 아니라 **수가 맞는가**다 — 표를 키우거나 그 수를 올리거나, 둘 다 diff 에 보인다).
# ⚠️ `assert_ok` 는 실패해도 **왜**인지 안 찍는다 — 통과 케이스가 엉뚱한 검사 때문에 빨개지면
# 원인을 못 찾는다(실측: 앞 블록이 남긴 `docs/` 트리로 검사 9 가 울었다). 에러를 보여 준다.
_okmsg() { # $1 = 설명
  _o="$(node "$GUARD" "$TMP" 2>&1 || true)"
  assert_eq "" "$(printf '%s\n' "$_o" | grep '::error' | head -3 || true)" "$1"
}

_reset
printf '%s\n' '    implementation("org.example:gamma:7.8.9")' >> "$TMP/src/build.gradle.kts"
sed -i 's/kind=dep source=src\/build.gradle.kts min=2/kind=dep source=src\/build.gradle.kts min=2 undocumented=1/' "$TMP/ok.md"
_okmsg 'undocumented=N 으로 선언하면 통과한다'

# 대조군 (b) — 선언한 수가 실제와 다르면 다시 실패한다(선언이 만능 면제가 아니다).
_reset
sed -i 's/kind=dep source=src\/build.gradle.kts min=2/kind=dep source=src\/build.gradle.kts min=2 undocumented=1/' "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP"

# 대조군 (c) — 음수·비정수는 거부한다(공허한 면제를 못 만든다).
_reset
sed -i 's/kind=dep source=src\/build.gradle.kts min=2/kind=dep source=src\/build.gradle.kts min=2 undocumented=-1/' "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP"

# 대조군 (d) — 기준 픽스처는 그대로 통과한다(위 `_reset` 이 상태를 남기지 않았는지).
_reset
_okmsg '기준 픽스처는 그대로 통과한다'

# ---- 앵커 아래의 **산문 버전 주장** ----
# 실측 결함(2026-09-22): 추출기는 백틱 좌표가 없는 행을 `continue` 로 통째로 버렸다.
# 그래서 `| 단위 테스트 | JUnit 6.1.3 · Mockito 5.23.0 | — |` 같은 행의 숫자는 앵커 아래
# 있으면서도 아무도 대조하지 않았다(CLAUDE.md 네 행 · 숫자 10 개). `min=N` 하한도
# 못 잡는다 — 그 N 은 **살아남은 행**을 세어 맞춰 놓은 값이기 때문이다.
cp -r "$FIX/." "$TMP/"
printf '%s\n' '| 단위 테스트 | JUnit 6.1.3 · Mockito 5.23.0 | — |' >> "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP"
_out="$(node "$GUARD" "$TMP" 2>&1 || true)"
assert_contains "$_out" "아무도 검증하지 않는다" "버려지는 행을 지목한다"

# 대조군 (a) — 숫자가 없는 설명 행은 주장이 아니다(예: ruby 의 「성숙한 gem 부재」 행).
_reset
printf '%s\n' '| Admin | (성숙한 gem 부재 — faraday로 직접 래핑) | — |' >> "$TMP/ok.md"
_okmsg '숫자 없는 설명 행은 주장이 아니다'

# 대조군 (b) — 헤더 행에는 주장이 없다. 픽스처의 `| 이름 | 좌표 | 버전 |` 이 매번
# 걸렸다면 위 (a)와 기준 픽스처가 이미 빨갰을 것이므로 이 단언은 그 사실을 못 박는다.
_reset
_okmsg '헤더 행에는 주장이 없다'

# 대조군 (c) — 괄호가 바로 붙는 버전도 잡아야 한다(`wiremock 0.6(HTTP 목)` 이 뒤쪽
# 구분자를 요구하던 정규식에서 빠져나갔다 — 실측).
cp -r "$FIX/." "$TMP/"
printf '%s\n' '| 단위 테스트 | wiremock 0.6(HTTP 목) · rsa 0.9+rand 0.8 | — |' >> "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP"

# 대조군 (d) — 홀로 선 정수도 버전 주장이다(`rspec 3`).
cp -r "$FIX/." "$TMP/"
printf '%s\n' '| 단위 테스트 | rspec 3 · webmock | — |' >> "$TMP/ok.md"
assert_fails node "$GUARD" "$TMP"

# ---- git 이 무시하는 경로는 저장소 문서가 아니다 ----
# CI 의 깨끗한 체크아웃에는 없고 로컬 주 작업 트리에서만 게이트를 빨갛게 한다(실측 2026-11-15: 하네스 보고서 ·
# .pytest_cache · 도구 상태 10건이 「doc-budget 앵커가 없다」로 걸렸다). 가르는 기준은 이름이 아니라 **추적 여부**다.
rm -rf "$TMP"; mkdir -p "$TMP"; cp -r "$FIX/." "$TMP/"
git init -q "$TMP" >/dev/null 2>&1
printf 'report/\n' > "$TMP/.gitignore"
git -C "$TMP" add -A >/dev/null 2>&1
git -C "$TMP" -c user.email=t@example.invalid -c user.name=t commit -qm fixture >/dev/null 2>&1
mkdir -p "$TMP/report"
sed 's/| 1\.2\.3 |/| 9.9.9 |/' "$TMP/ok.md" > "$TMP/report/gen.md"
assert_eq "report/gen.md" "$(git -C "$TMP" check-ignore report/gen.md)" "[무시] 픽스처의 훼손 문서가 실제로 git 무시 대상이다"
assert_ok node "$GUARD" "$TMP"
# 대조군 1 — 무시되지 않은 미추적 문서(아직 add 하지 않은 새 문서)는 본다. 로컬 사전 점검이 그것을 놓치면 안 된다.
cp "$TMP/report/gen.md" "$TMP/draft.md"
assert_fails node "$GUARD" "$TMP"
rm -f "$TMP/draft.md"
# 대조군 2 — 같은 파일을 강제로 추적하면 다시 본다(무시 패턴이 아니라 「추적되지 않고 무시된다」로 가른다).
git -C "$TMP" add -f report/gen.md >/dev/null 2>&1
assert_fails node "$GUARD" "$TMP"

# ---- kind=compat: 호환성 표의 굵은 라이브러리 값 · 런타임 하한 ↔ 그 행이 말하는 판의 **태그** ----
# 행은 첫 열의 게시판이 함께 나간 값을 말한다. 오라클은 트리가 아니라 그 판의 태그이고, 태그가 아직 없으면(런북 §4 —
# 범프가 태그보다 먼저 병합된다) 트리다. 실측 2026-11-15: Python 행이 선언 `>=1.7,<2` 를 `1.7.x` 로 좁혀 적어 소비자가
# 받는 joserfc 1.8.0 을 부정했다(등록부 compat-table-library-cells-drift — Node 행 셋도 한때 태그 락파일과 갈렸다).
_compat_doc() { # $1 jose · $2 Node 런타임 산문 · $3 oauth2-oidc-sdk · [$4 Node 판]
  printf '%s\n' '# compat' '' '<!-- doc-guard: kind=compat -->' \
    '| SDK | Target Keycloak server | Base libraries · runtime |' '|---|---|---|' \
    "| Node \`${4:-1.0.0}\` | 26.6.x | \`openid-client\` **6.8.8** · \`jose\` **$1** · $2 |" \
    "| Java \`1.0.0\` | 26.6.x | Nimbus \`oauth2-oidc-sdk\` **$3** · JDK 17+ |" > "$TMP/compat.md"
}
_compat_repo() {
  rm -rf "$TMP"; mkdir -p "$TMP/node" "$TMP/java/core"
  printf '%s\n' '{ "name": "x", "engines": { "node": ">=22" } }' > "$TMP/node/package.json"
  printf '%s\n' '{ "lockfileVersion": 3, "packages": { "": {}, "node_modules/jose": { "version": "6.2.13" }, "node_modules/openid-client": { "version": "6.8.8" } } }' > "$TMP/node/package-lock.json"
  printf '%s\n' '<project><properties><maven.compiler.release>17</maven.compiler.release><nimbus.oidc.version>11.38.2</nimbus.oidc.version></properties></project>' > "$TMP/java/pom.xml"
  printf '%s\n' '<project><dependencies><dependency><groupId>com.nimbusds</groupId><artifactId>oauth2-oidc-sdk</artifactId><version>${nimbus.oidc.version}</version></dependency></dependencies></project>' > "$TMP/java/core/pom.xml"
  _compat_doc "6.2.13" "Node 22+" "11.38.2"
  git init -q "$TMP" >/dev/null 2>&1
  git -C "$TMP" add -A >/dev/null 2>&1
  git -C "$TMP" -c user.email=t@example.invalid -c user.name=t commit -qm release >/dev/null 2>&1
  git -C "$TMP" tag node-v1.0.0 >/dev/null 2>&1
  git -C "$TMP" tag v1.0.0 >/dev/null 2>&1
}
_compat_out() { node "$GUARD" "$TMP" 2>&1 || true; }
_compat_repo
assert_eq "node-v1.0.0 v1.0.0" "$(git -C "$TMP" tag -l | sort | tr '\n' ' ' | sed 's/ $//')" "[compat] 픽스처에 두 판의 태그가 실제로 생겼다"
assert_ok node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "checked 2 facts across 1 anchors" "[compat] 행 하나가 사실 하나로 계수된다(--min-facts 의 대상)"
_compat_doc "6.2.14" "Node 22+" "11.38.2"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "'jose' 문서=6.2.14 node-v1.0.0=6.2.13" "[compat] 문서 값이 태그 값과 다르면 이름 · 양쪽 값 · 태그를 말한다"
# 트리만 앞서 간다(락 6.3.0) — 문서가 태그 값을 그대로 말하면 통과한다. **오라클은 트리가 아니라 태그다.**
sed -i 's/"6.2.13"/"6.3.0"/' "$TMP/node/package-lock.json"
_compat_doc "6.2.13" "Node 22+" "11.38.2"
assert_ok node "$GUARD" "$TMP"
_compat_doc "6.3.0" "Node 22+" "11.38.2"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "node-v1.0.0=6.2.13" "[compat] 문서가 트리를 따라가 게시본과 갈리면 실패한다"
# 아직 태그가 없는 판(범프 뒤 · 태그 전)은 트리와 대조한다 — 트리 값이면 통과, 낡았으면 실패.
_compat_doc "6.3.0" "Node 22+" "11.38.2" "1.0.1"
assert_ok node "$GUARD" "$TMP"
_compat_doc "6.2.13" "Node 22+" "11.38.2" "1.0.1"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "트리=6.3.0" "[compat] 태그 없는 판은 트리와 대조했다고 말한다"
# Java — 태그의 리액터 pom 둘을 읽어 \${...} 를 푼다.
_compat_doc "6.2.13" "Node 22+" "11.39"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "'oauth2-oidc-sdk' 문서=11.39 v1.0.0=11.38.2" "[compat] JVM 값은 태그의 리액터에서 속성을 풀어 대조한다"
# 런타임 하한 — 태그의 engines >=22 를 산문이 말해야 한다.
_compat_doc "6.2.13" "Node 20+" "11.38.2"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "런타임 하한 22" "[compat] 런타임 하한이 다르면 실패한다"
# 이름 없는 굵은 값은 대조할 수 없는 주장이다.
_compat_doc "6.2.13" "Node 22+ · **24**" "11.38.2"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "이름 없는 굵은 값" "[compat] 이름에 묶이지 않은 굵은 값을 거부한다"
_compat_doc "6.2.13" "Node 22+" "11.38.2"
sed -i 's/`jose`/`josee`/' "$TMP/compat.md"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "'josee' 를 node-v1.0.0:node/package-lock.json 에서 찾지 못" "[compat] 소스에 없는 이름을 지목한다"
_compat_doc "6.2.13" "Node 22+" "11.38.2"
sed -i 's/^| Node `/| Nodejs `/' "$TMP/compat.md"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "'Nodejs' 를 모른다" "[compat] 모르는 행 라벨을 지목한다"
printf '%s\n' '# compat' '' '<!-- doc-guard: kind=compat -->' '' 'prose only' > "$TMP/compat.md"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "앵커 뒤에 호환성 표가 없다" "[compat] 표 없는 앵커는 공허하게 통과하지 않는다"
# 언어 집합은 DEPLOY_LANGS 가 소유한다 — 표가 한 언어를 빠뜨리면 실패한다(손 목록이 조용히 좁아지지 않게).
_compat_doc "6.2.13" "Node 22+" "11.38.2"
mkdir -p "$TMP/scripts/lib"
printf '%s\n' 'DEPLOY_LANGS="node java"' > "$TMP/scripts/lib/deploy-facts.sh"
assert_ok node "$GUARD" "$TMP"
printf '%s\n' 'DEPLOY_LANGS="node java python"' > "$TMP/scripts/lib/deploy-facts.sh"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "Python 행이 없다" "[compat] DEPLOY_LANGS 의 언어가 표에 없으면 실패한다"
printf '%s\n' 'DEPLOY_LANGS="node java elixir"' > "$TMP/scripts/lib/deploy-facts.sh"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "'elixir' 를 COMPAT 이 모른다" "[compat] 새 언어가 COMPAT 에 없으면 실패한다(열 번째 언어가 조용히 빠지지 않게)"
rm -rf "$TMP/scripts"
# 판정 분기마다 음성 사례 — 굵은 값 없는 행 · 첫 칸 모양 · 중복 라벨 · 태그에 소스 없음 · 모호한 이름 · 하한 읽기 실패.
_compat_doc "6.2.13" "Node 22+" "11.38.2"
printf '%s\n' '| Node `1.0.0` | 26.6.x | Node 22+ |' >> "$TMP/compat.md"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "대조할 굵은 라이브러리 값이 없다" "[compat] 굵은 값이 하나도 없는 행은 공허하게 통과하지 않는다"
assert_contains "$(_compat_out)" "Node 행이 둘이다" "[compat] 같은 라벨의 행이 둘이면 실패한다"
_compat_doc "6.2.13" "Node 22+" "11.38.2"
printf '%s\n' '| Node 1.0.0 | 26.6.x | `jose` **6.2.13** · Node 22+ |' >> "$TMP/compat.md"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "첫 칸이 「라벨" "[compat] 판이 백틱으로 싸이지 않은 첫 칸을 지목한다"
_compat_doc "6.2.13" "Node 22+" "11.38.2"
git -C "$TMP" tag go/v1.0.0 >/dev/null 2>&1
printf '%s\n' '| Go `1.0.0` | 26.6.x | `golang.org/x/oauth2` **0.37.0** · Go 1.26+ |' >> "$TMP/compat.md"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "go/v1.0.0:go/go.mod 를 읽지 못했다" "[compat] 태그에 오라클 파일이 없으면 실패한다"
# 모호한 이름 — 정확히 같은 키가 없고 꼬리가 같은 키가 둘이면 고르지 않는다(태그 없는 판 → 트리).
_compat_doc "6.2.13" "Node 22+" "11.38.2" "1.0.1"
printf '%s\n' '{ "lockfileVersion": 3, "packages": { "": {}, "node_modules/@a/jose": { "version": "6.2.13" }, "node_modules/@b/jose": { "version": "6.2.13" }, "node_modules/openid-client": { "version": "6.8.8" } } }' > "$TMP/node/package-lock.json"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "좌표 여럿(@a/jose, @b/jose)" "[compat] 꼬리만 같은 좌표가 둘이면 고르지 않는다"
printf '%s\n' '{ "name": "x" }' > "$TMP/node/package.json"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "트리:node/package.json 에서 런타임 하한을 읽지 못했다" "[compat] 하한을 못 읽으면 통과가 아니다"
# 태그를 하나도 받지 않은 클론은 「아직 안 민 태그」와 다르다 — 트리로 물러서지 않고 실패한다(독립 레그 지목:
# 트리와 맞춰 둔 표가 게시판과 갈려도 거기서는 통과했다).
_compat_repo
for t in $(git -C "$TMP" tag -l); do git -C "$TMP" tag -d "$t" >/dev/null 2>&1; done
assert_eq "" "$(git -C "$TMP" tag -l)" "[compat] 픽스처의 태그를 실제로 다 지웠다"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "태그가 하나도 없다" "[compat] 태그 없는 클론에서는 트리로 물러서지 않는다"
# Kotlin 은 런타임(JDK) 하한과 별도로 **소비자 컴파일러 하한**(`languageVersion`)을 「Kotlin X.Y+」 로 말한다 — 그것도 태그와
# 대조한다. 「mentions」 가 아니라 그 모양으로 본다: 같은 칸의 「metadata pinned to 2.2」 가 대신 걸려 통과하면 안 된다.
_compat_repo
mkdir -p "$TMP/kotlin"
printf '%s\n' 'kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)' \
  '  languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2) } }' \
  'dependencies { implementation("com.nimbusds:nimbus-jose-jwt:10.10") }' > "$TMP/kotlin/build.gradle.kts"
_kt_row() { printf '%s\n' "| Kotlin \`1.0.0\` | 26.6.x | \`nimbus-jose-jwt\` **10.10** · Kotlin $1+ consumers (metadata pinned to 2.2) · JDK 17+ |" >> "$TMP/compat.md"; }
_kt_row 2.2
git -C "$TMP" add -A >/dev/null 2>&1
git -C "$TMP" -c user.email=t@example.invalid -c user.name=t commit -qm kotlin >/dev/null 2>&1
git -C "$TMP" tag kotlin-v1.0.0 >/dev/null 2>&1
assert_ok node "$GUARD" "$TMP"
_compat_doc "6.2.13" "Node 22+" "11.38.2"
_kt_row 2.3
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "소비자 하한 2.2" "[compat] Kotlin 소비자 하한(languageVersion)을 「Kotlin X.Y+」 로 말하지 않으면 실패한다"
# 소비자 하한을 못 읽으면 통과가 아니다 — 태그 없는 판(트리)의 빌드 파일에서 languageVersion 을 지운다.
_compat_doc "6.2.13" "Node 22+" "11.38.2"
printf '%s\n' "| Kotlin \`1.0.1\` | 26.6.x | \`nimbus-jose-jwt\` **10.10** · Kotlin 2.2+ consumers · JDK 17+ |" >> "$TMP/compat.md"
sed -i '/languageVersion/d' "$TMP/kotlin/build.gradle.kts"
assert_fails node "$GUARD" "$TMP"
assert_contains "$(_compat_out)" "트리:kotlin/build.gradle.kts 에서 소비자 하한을 읽지 못했다" "[compat] 소비자 하한을 못 읽으면 실패한다"

# ---- 검사 8d 의 조각 본문 스캔 — 조각은 `*.md` 가 아니라 문서 순회 밖이다(checkFragmentBodies) ----
# 본문은 release 가 루트 CHANGELOG.md 로 옮기므로 링크는 **루트 기준**으로 풀린다: `ok.md` 는 루트에 있어 맞고(조각 디렉터리
# 기준이면 틀린다), `../ok.md` 는 조각 디렉터리 기준으로만 맞아 틀리다. 보고는 `changelog.d/<이름>` 으로 한다.
_fb_fix() {
  rm -rf "$TMP" && mkdir -p "$TMP/changelog.d" "$TMP/scripts/lib"
  cp -r "$FIX/." "$TMP/"
  printf 'DEPLOY_LANGS="python dotnet ruby node rust java kotlin go php"\n' > "$TMP/scripts/lib/deploy-facts.sh"
  git init -q "$TMP" >/dev/null 2>&1
  git -C "$TMP" add -A >/dev/null 2>&1
  git -C "$TMP" -c user.email=t@example.invalid -c user.name=t commit -qm base >/dev/null 2>&1
  _FB_SHA="$(git -C "$TMP" rev-parse HEAD)"
}
_fb_body() { # <본문> [<이름>] — 문법이 맞는 조각 하나
  printf 'langs: go\nsection: Fixed\n---\n%s\n' "$1" > "$TMP/changelog.d/${2:-2026-11-25-a.txt}"
}
_fb_out() { node "$GUARD" "$TMP" --strict 2>&1 || true; }
_fb_fix
_fb_body '링크 없는 조각'
assert_ok node "$GUARD" "$TMP" --strict
# 대조군 — 루트 기준으로 맞는 링크 · 앵커 · self-blob · 아카이브 참조는 통과한다.
_fb_body '[맞음](ok.md) [앵커](ok.md#fixture) [blob](https://github.com/xzawed/KeyCloakSDK/blob/main/ok.md) git show '"$_FB_SHA"':ok.md'
assert_ok node "$GUARD" "$TMP" --strict
# 깨진 링크 — 루트 기준으로는 없는 `nope.md` · 조각 디렉터리 기준으로만 맞는 `../ok.md`. 보고는 조각 이름으로.
_fb_body '[없음](nope.md)'
assert_fails node "$GUARD" "$TMP" --strict
assert_ok node "$GUARD" "$TMP"                  # 기본은 경고 — 검사 5 와 같다
OUT="$(_fb_out)"
assert_contains "$OUT" "changelog.d/2026-11-25-a.txt 링크 대상 없음: nope.md" "조각 본문의 깨진 링크는 조각 이름으로 보고된다"
_fb_body '[조각 기준](../ok.md)'
assert_fails node "$GUARD" "$TMP" --strict
assert_contains "$(_fb_out)" "링크 대상 없음: ../ok.md" "조각 디렉터리 기준으로만 맞는 링크는 틀리다(루트 기준으로 푼다)"
_fb_body '[앵커](ok.md#없는-제목)'
assert_fails node "$GUARD" "$TMP" --strict
assert_contains "$(_fb_out)" "changelog.d/2026-11-25-a.txt 앵커 대상 없음: ok.md#없는-제목" "조각 본문의 없는 앵커"
_fb_body '[blob](https://github.com/xzawed/KeyCloakSDK/blob/main/nope.md)'
assert_fails node "$GUARD" "$TMP" --strict
assert_contains "$(_fb_out)" "changelog.d/2026-11-25-a.txt 절대 self-link 의 대상이 없다" "조각 본문의 없는 self-blob"
_fb_body 'git show 0000000deadbeef:ok.md'
assert_fails node "$GUARD" "$TMP" --strict
assert_contains "$(_fb_out)" "changelog.d/2026-11-25-a.txt:4 아카이브 참조가 해석되지 않는다" "조각 본문의 해석 안 되는 git show 참조(본문은 파일의 4 번째 줄)"
# 같은 조건은 한 곳에서만 — 문법이 깨진 조각은 이 스캔이 건너뛴다(그 실패는 8d 의 조각 검사 몫이다).
printf 'langs: go\nsection: Fix\n---\n[없음](nope.md)\n' > "$TMP/changelog.d/2026-11-25-bad.txt"
# 같은 실행의 정상 조각은 깨진 링크로 짚혀야 한다 — 스캔이 조용히 죽어서 「깨진 조각을 안 읽었다」 가 통과하지 않게(이 픽스처에는
# `[Unreleased]` 원장이 없어 8d 는 돌지 않는다 — 깨진 조각의 문법 실패는 test-changelog-ledger.sh 의 8d 사례가 본다).
_fb_body '[없음](nope.md)'
assert_fails node "$GUARD" "$TMP" --strict
OUT="$(_fb_out)"
assert_contains "$OUT" "changelog.d/2026-11-25-a.txt 링크 대상 없음: nope.md" "깨진 조각이 있어도 정상 조각의 본문은 스캔된다"
assert_not_contains "$OUT" "2026-11-25-bad.txt 링크 대상 없음" "문법이 깨진 조각의 본문은 이 스캔이 읽지 않는다"
rm -rf "$TMP" && mkdir -p "$TMP"

assert_report