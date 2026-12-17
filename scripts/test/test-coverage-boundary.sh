#!/usr/bin/env sh
# 커버리지 omit 조인 가드(`scripts/coverage-boundary.mjs`) 자가테스트.
#
# ⚠️ **커밋된 픽스처만 쓴다** — 실제 트리를 읽지 않는다. 실제 트리의 대조는 repo-hygiene 의
# `coverage-boundary` 잡이 한다(비-required). 여기서 재는 것은 「가드가 드리프트를 잡는가 · 잡으면
# 안 되는 것을 잡지는 않는가 · 못 읽는 것을 통과로 넘기지 않는가」 셋이다.
# 가드는 `git ls-files` 로 파일을 세므로 픽스처 사본을 git 저장소로 만든다(커밋은 필요 없다).
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
FIX="$DIR/fixtures/coverage-boundary"
GUARD="$DIR/../coverage-boundary.mjs"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
T="$TMP/t"

fresh() {
  rm -rf "$T"
  mkdir -p "$T"
  cp -r "$FIX/." "$T/"
  git -C "$T" init -q
  # 개발 PC 의 전역 autocrlf 가 줄마다 경고를 쏟지 않게 — 가드는 CRLF 를 스스로 정규화한다.
  git -C "$T" config core.autocrlf false
  git -C "$T" add -A
}
# 가드를 돌려 OUT·RC 에 담는다(`set -e` 아래에서 비영 종료를 삼키지 않고 값으로 받는다).
run() {
  git -C "$T" add -A
  OUT="$(node "$GUARD" "$@" 2>&1)" && RC=0 || RC=$?
}

# ── 대조군: 정상 픽스처는 통과한다 ──────────────────────────────────────────────────────────
fresh
run check "$T"
assert_eq 0 "$RC" "정상 픽스처는 exit 0 이어야 한다 — 출력: $OUT"
assert_contains "$OUT" "coverage-boundary: OK" "통과 요약을 찍는다"
# 펼친 집합이 도구의 의미론대로인가(수가 아니라 이름으로 본다).
run list "$T"
assert_eq 0 "$RC" "list 는 exit 0"
assert_contains "$OUT" "python/src/keycloak_sdk/aio/auth.py" "[python] coverage.py 의 선두 */ 는 aio/auth.py 까지 잡는다"
assert_not_contains "$OUT" "python/src/keycloak_sdk/config.py" "[python] 주석 속 omit 항목은 세지 않는다"
assert_contains "$OUT" "[java] SSOT java/pom.xml:14 (jacoco <excludes>) → 2 / 4 files" "[java] 주석 속 exclude 는 세지 않는다 · jacoco.skip 모듈은 통째로 omit"
assert_contains "$OUT" "java/mod-examples/src/main/java/p/examples/Demo.java  (jacoco.skip)" "[java] skip 모듈의 파일은 이유와 함께 omit 으로 든다"
assert_contains "$OUT" "kotlin/src/main/kotlin/p/admin/AdminClient.kt" "[kotlin] admin.* 는 파일 파사드(AdminClientKt)까지 덮는다"
assert_not_contains "$OUT" "kotlin/src/main/kotlin/p/config.kt" "[kotlin] config.kt(ConfigKt) 는 재는 쪽이다"
assert_contains "$OUT" "[dotnet] SSOT dotnet/coverlet.runsettings:9 (coverlet <Exclude>) → 2 / 4 files" "[dotnet] 중첩 타입은 부모를 따른다 · 제약절의 class 는 선언이 아니다"
assert_not_contains "$OUT" "node/src/transport.ts" "[node] test.exclude·thresholds.exclude 는 커버리지 목록이 아니다"
assert_contains "$OUT" "[ruby] SSOT ruby/spec/spec_helper.rb:7 (SimpleCov skip) → 2 / 4 files" "[ruby] 문자열·정규식 skip 을 SimpleCov 1.2 의미론으로 편다"
run list "$T" --lang rust
assert_contains "$OUT" "[rust]" "--lang 은 그 언어를 찍는다"
assert_not_contains "$OUT" "[go]" "--lang 은 다른 언어를 찍지 않는다"
# `list --json` — 통합 전용 커버리지 리포트(`scripts/integration-coverage.mjs`)가 파일 집합을 파생하는 계약.
run list "$T" --json
assert_eq 0 "$RC" "list --json 은 exit 0"
assert_contains "$OUT" '"python/src/keycloak_sdk/aio/auth.py"' "[json] 텍스트 판과 같은 전개를 낸다"
assert_contains "$OUT" '"site": "python/pyproject.toml:9"' "[json] SSOT 자리를 함께 낸다"
assert_contains "$OUT" '"findings": []' "[json] 건강한 트리는 findings 가 비었다"

# ── 드리프트 4: 하네스 정규식이 앵커를 잃는다(rust.sh 의 원형) — 집합 차이까지 댄다 ─────
fresh
sed -i 's#"(^|\[\\\\\\\\/\])(auth|admin|client)\\.rs\\\$"#"(auth|admin|client)\\.rs"#' "$T/harness/suites/rust.sh"
assert_contains "$(cat "$T/harness/suites/rust.sh")" '"(auth|admin|client)\.rs"' "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 1 "$RC" "무앵커 사본은 DRIFT"
assert_contains "$OUT" "DRIFT harness/suites/rust.sh:5 [rust] regex differs from SSOT .github/workflows/rust-ci.yml:8 — copy: (auth|admin|client)\\.rs · ssot: (^|[\\\\/])(auth|admin|client)\\.rs\$ — files extra: rust/src/oauth.rs" "무앵커는 oauth.rs 를 삼킨다"

# ── 드리프트 5: 인용을 벗긴 값으로 비교한다 — 글자는 같아 보여도 안쪽 셸이 `\\` 를 먹는다 ──
fresh
sed -i 's#\[\\\\\\\\/\]#[\\\\/]#' "$T/harness/suites/rust.sh"
assert_contains "$(cat "$T/harness/suites/rust.sh")" '"(^|[\\/])(auth' "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 1 "$RC" "큰따옴표 안의 [\\\\/] 는 [\\/] 가 된다 — 문자 그대로는 같아 보여도 DRIFT"
assert_contains "$OUT" "copy: (^|[\\/])(auth|admin|client)\\.rs\$" "벗긴 값을 보고한다"

# ── 드리프트 6: 규칙 문서의 전사가 낡는다 ────────────────────────────────────────────────
fresh
sed -i 's#admin|admin_users)#admin)#' "$T/.claude/rules/go.md"
run check "$T"
assert_eq 1 "$RC" "go.md 전사가 갈리면 DRIFT"
assert_contains "$OUT" "DRIFT .claude/rules/go.md:3 [go]" "go.md 자리"
assert_contains "$OUT" "files missing: go/admin_users.go" "go.md 의 집합 차이"

# ── 드리프트 7: kotlin.md 가 예로 드는 패턴이 SSOT 에서 사라진다 ─────────────────────────
fresh
sed -i 's#"p.AuthClient\*"#"p.AuthClientImpl*"#' "$T/kotlin/build.gradle.kts"
run check "$T"
assert_contains "$OUT" "DRIFT .claude/rules/kotlin.md:3 [kotlin] mentions Kover pattern \`AuthClient*\`" "낡은 예시를 잡는다"

# ── 드리프트 8: 등록 안 된 새 사본(워크플로 run 스크립트) ───────────────────────────────
fresh
printf '      - run: cargo llvm-cov --ignore-filename-regex %s\n' "'(auth)\\.rs'" >> "$T/.github/workflows/other.yml"
run check "$T"
assert_eq 1 "$RC" "등록 안 된 사본은 DRIFT"
assert_contains "$OUT" "DRIFT .github/workflows/other.yml:8 [rust] unregistered copy" "새 사본 자리를 댄다"

# ── 게이트가 **통째로** 안 재는 파일도 omit 이다(Grok 레그가 찾은 SILENT 셋) ─────────────
# 사본이 없는 언어라 전개(`list`)로 본다 — `list --json` 이 통합 리포트(`integration-coverage.mjs`)의 입력이다.
# 각 경우 먼저 「변이 전에는 그 파일이 전개에 없다」를 보고(대조군), 변이 뒤 이름이 나타나는지 본다.
# jacoco.skip 모듈 — 모집단에서 빼 버리면 모듈 하나를 skip 해도 아무도 안 본다.
fresh
run list "$T" --lang java
assert_not_contains "$OUT" "java/mod-auth/src/main/java/p/auth/Pkce.java" "(대조군) skip 전에는 Pkce.java 가 재는 쪽이다"
sed -i 's#<artifactId>mod-auth</artifactId>#<artifactId>mod-auth</artifactId><properties><jacoco.skip>true</jacoco.skip></properties>#' "$T/java/mod-auth/pom.xml"
run list "$T" --lang java
assert_eq 0 "$RC" "jacoco.skip 모듈도 전개된다 — 출력: $OUT"
assert_contains "$OUT" "java/mod-auth/src/main/java/p/auth/Pkce.java  (jacoco.skip)" "skip 모듈 전부가 이유와 함께 omit"
# vitest coverage.include 밖 — include 를 좁히면 빠진 파일은 게이트 밖이다.
fresh
run list "$T" --lang node
assert_not_contains "$OUT" "node/src/transport.ts" "(대조군) include 를 좁히기 전에는 transport.ts 가 재는 쪽이다"
sed -i "s#include: \['src/\*\*/\*.ts'\],#include: ['src/index.ts', 'src/auth.ts', 'src/config.ts', 'src/admin/*.ts'],#" "$T/node/vitest.config.ts"
assert_contains "$(cat "$T/node/vitest.config.ts")" "'src/admin/*.ts'" "(변이가 착지했는지 먼저 본다)"
run list "$T" --lang node
assert_eq 0 "$RC" "include 를 좁혀도 전개된다 — 출력: $OUT"
assert_contains "$OUT" "node/src/transport.ts" "include 밖 파일이 omit 에 든다"
# phpunit <include> 밖 — 같은 판정.
fresh
run list "$T" --lang php
assert_not_contains "$OUT" "php/src/Config.php" "(대조군) include 를 좁히기 전에는 Config.php 가 재는 쪽이다"
sed -i 's#<include><directory>src</directory></include>#<include><directory>src/Admin</directory><file>src/AuthClient.php</file></include>#' "$T/php/phpunit.xml"
run list "$T" --lang php
assert_eq 0 "$RC" "phpunit include 를 좁혀도 전개된다 — 출력: $OUT"
assert_contains "$OUT" "php/src/Config.php" "php include 밖 파일이 omit 에 든다"
# SimpleCov 모듈 메서드 호출 — 블록 밖 `SimpleCov.add_filter` 도 같은 필터다.
fresh
run list "$T" --lang ruby
assert_not_contains "$OUT" "ruby/lib/sdk/config.rb" "(대조군) 필터 전에는 config.rb 가 재는 쪽이다"
printf 'SimpleCov.add_filter("lib/sdk/config.rb")\n' >> "$T/ruby/spec/spec_helper.rb"
run list "$T" --lang ruby
assert_eq 0 "$RC" "add_filter 를 더해도 전개된다 — 출력: $OUT"
assert_contains "$OUT" "ruby/lib/sdk/config.rb" "모듈 메서드 필터를 읽는다"

# ── 정규식 사본의 모양 — 긴 옵션 · 종류별 등록 · 전개 ────────────────────────────────────
fresh
sed -i 's#^\(  grep -vE .*/tmp/cover.filtered\)$#\1\n  grep --extended-regexp --invert-match "/(auth)\\.go:" /tmp/cover.out > /tmp/cover.2#' "$T/harness/suites/go.sh"
assert_contains "$(cat "$T/harness/suites/go.sh")" "--invert-match" "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 1 "$RC" "긴 옵션으로 쓴 둘째 필터도 사본이다"
assert_contains "$OUT" "DRIFT harness/suites/go.sh:6 [go] regex differs" "긴 옵션 필터를 읽는다"
fresh
printf '  grep -v "/(auth)\\.go:" /tmp/cover.out\n' >> "$T/harness/suites/go.sh"
run check "$T"
assert_eq 2 "$RC" "-E 없는 반전 grep 은 문법이 달라 FAIL"
fresh
printf '      - run: grep -vE "/(nope)\\.go:" cover.out > x\n' >> "$T/.github/workflows/rust-ci.yml"
assert_contains "$(cat "$T/.github/workflows/rust-ci.yml")" '(nope)' "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 1 "$RC" "llvm-cov 사본 자리라도 grep 사본은 등록 밖이다"
assert_contains "$OUT" "DRIFT .github/workflows/rust-ci.yml:9 [go] unregistered copy" "종류별 등록"
fresh
sed -i 's#"(^|\[\\\\\\\\/\])(auth|admin|client)\\.rs\\\$"#"$COV_IGNORE"#' "$T/harness/suites/rust.sh"
assert_contains "$(cat "$T/harness/suites/rust.sh")" '"$COV_IGNORE"' "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 2 "$RC" "셸 전개가 낀 값은 FAIL"
assert_contains "$OUT" "FAIL harness/suites/rust.sh:5 [rust]" "전개 자리를 댄다"

# ── 오탐 방지: 주석은 사본이 아니다 ────────────────────────────────────────────────────────
fresh
printf '# cargo llvm-cov --ignore-filename-regex %s\n' "'nope'" >> "$T/harness/suites/other.sh"
run check "$T"
assert_eq 0 "$RC" "셸 주석 속 명령은 드리프트가 아니다 — 출력: $OUT"

# ── 실패(FAIL, exit 2): 못 읽는 것을 통과로 넘기지 않는다 ────────────────────────────────
# SSOT 가 0 파일로 펼쳐진다.
fresh
sed -i 's#"\*/auth.py"#"*/nope.py"#; s#"\*/admin/__init__.py"#"*/nope2.py"#' "$T/python/pyproject.toml"
run check "$T"
assert_eq 2 "$RC" "SSOT 가 0 파일이면 FAIL"
assert_contains "$OUT" "FAIL python/pyproject.toml:9 [python] SSOT 가 제품 소스 0 개로 펼쳐진다" "0 파일 FAIL 문구"
run list "$T" --json --lang python
assert_eq 2 "$RC" "[json] FAIL 인 언어가 있으면 exit 2(텍스트 판과 같다)"
assert_not_contains "$OUT" '"python": {' "[json] FAIL 인 언어는 langs 에 없다 — 빈 전개로 위장하지 않는다"
assert_contains "$OUT" '"lang": "python"' "[json] 그 FAIL 은 findings 로 온다"
# 사본 자리 파일이 없다.
fresh
rm "$T/harness/suites/go.sh"
run check "$T"
assert_eq 2 "$RC" "사본 파일이 없으면 FAIL"
assert_contains "$OUT" "FAIL harness/suites/go.sh [go] 자리 파일이 없다" "없는 자리를 댄다"
# 사본 자리에 명령이 주석으로만 남았다 — 표기가 바뀌어 공허해진 대조.
fresh
sed -i 's#^  cargo llvm-cov#  \# cargo llvm-cov#' "$T/harness/suites/rust.sh"
run check "$T"
assert_eq 2 "$RC" "사본이 주석으로만 남으면 FAIL"
assert_contains "$OUT" "FAIL harness/suites/rust.sh [rust] 사본 자리에서" "찾지 못함 FAIL"
# 클래스 단위 SSOT 가 파일을 반만 뺀다 — auth.kt 에 최상위 함수가 생기면 AuthKt 는 AuthClient* 밖이다.
fresh
printf '\ninternal fun authHelper(): Int = 1\n' >> "$T/kotlin/src/main/kotlin/p/auth.kt"
run check "$T"
assert_eq 2 "$RC" "부분 제외는 FAIL"
assert_contains "$OUT" "kotlin/src/main/kotlin/p/auth.kt 이(가) 부분만 빠진다" "부분 제외 파일을 댄다"
assert_contains "$OUT" "p.AuthKt" "남는 클래스(파사드)를 이름으로 댄다"
# java 익명 클래스는 `**/AuthClient.class` 가 빼지 않는 AuthClient$1 을 만든다.
fresh
sed -i 's#Runnable r = () -> {};#Runnable r = new Runnable() { public void run() {} };#' "$T/java/mod-auth/src/main/java/p/auth/AuthClient.java"
run check "$T"
assert_eq 2 "$RC" "java 익명 클래스 → 부분 제외 FAIL"
assert_contains "$OUT" 'AuthClient$1.class' "남는 클래스 파일을 댄다"
# 이 가드가 파일로 못 펴는 설정 형태는 FAIL 이다(스프레드 · 프로파일).
fresh
sed -i "s#'src/admin/users.ts'\]#'src/admin/users.ts', ...extra]#" "$T/node/vitest.config.ts"
run check "$T"
assert_eq 2 "$RC" "vitest exclude 스프레드는 FAIL"
fresh
sed -i 's#^  skip %r{lib/sdk/admin/}#  skip { |src| src.filename.include?("admin") }#' "$T/ruby/spec/spec_helper.rb"
run check "$T"
assert_eq 2 "$RC" "SimpleCov 블록 필터는 FAIL"
# 모델하지 않는 설정 손잡이 — 조용히 무시하지 않고 FAIL.
fresh
sed -i 's#^branch = true$#branch = true\ninclude = ["*/config.py"]#' "$T/python/pyproject.toml"
run check "$T"
assert_eq 2 "$RC" "coverage.py include 는 FAIL"
assert_contains "$OUT" "FAIL python/pyproject.toml:7 [python] [tool.coverage.run] include" "include 자리를 댄다"
fresh
sed -i 's#^source = \["keycloak_sdk"\]#source = ["keycloak_sdk.admin"]#' "$T/python/pyproject.toml"
run check "$T"
assert_eq 2 "$RC" "coverage.py source 가 바뀌면 모집단 가정이 깨진다 — FAIL"
fresh
sed -i 's#<Format>cobertura</Format>#<Format>cobertura</Format><ExcludeByAttribute>Obsolete</ExcludeByAttribute>#' "$T/dotnet/coverlet.runsettings"
run check "$T"
assert_eq 2 "$RC" "coverlet ExcludeByAttribute 는 FAIL"
fresh
sed -i 's#^  </source>$#  </source>\n  <source><exclude><file>src/Config.php</file></exclude></source>#' "$T/php/phpunit.xml"
run check "$T"
assert_eq 2 "$RC" "phpunit <source> 가 둘이면 FAIL"

# ── kotlin 의 둘째 기본 소스 자리 — KGP 는 kotlin/src/main/java 의 .kt 도 출하 클래스로 컴파일한다 ──────
# (integration-coverage.mjs 머리의 실측 2026-12-03). 우주가 src/main/kotlin 뿐이면 그 자리 파일은 조인 밖이다.
fresh
mkdir -p "$T/kotlin/src/main/java/p/admin"
printf 'package p.admin\n\nclass Extra\n' > "$T/kotlin/src/main/java/p/admin/Extra.kt"
run list "$T" --lang kotlin
assert_eq 0 "$RC" "src/main/java 의 .kt 는 정상 전개 — 출력: $OUT"
assert_contains "$OUT" "kotlin/src/main/java/p/admin/Extra.kt" "[kotlin] src/main/java 의 .kt 도 우주에 든다(admin.* 가 뺀다)"
fresh
mkdir -p "$T/kotlin/src/main/java/p"
printf 'package p\n\nclass AuthClientExtra\n\nfun extraHelper(): Int = 1\n' > "$T/kotlin/src/main/java/p/extra.kt"
run check "$T"
assert_eq 2 "$RC" "src/main/java 의 .kt 가 부분만 빠지면 FAIL"
assert_contains "$OUT" "kotlin/src/main/java/p/extra.kt 이(가) 부분만 빠진다" "그 자리 파일의 부분 제외를 댄다"
# kotlin 레인의 .java 는 이 가드가 클래스로 펴지 않는다 — 조용히 빠지지 않고 FAIL 이다(두 자리 모두).
for d in java kotlin; do
  fresh
  mkdir -p "$T/kotlin/src/main/$d/p"
  printf 'package p;\n\npublic class Legacy {}\n' > "$T/kotlin/src/main/$d/p/Legacy.java"
  run check "$T"
  assert_eq 2 "$RC" "kotlin/src/main/$d 의 .java 는 FAIL"
  assert_contains "$OUT" "kotlin/src/main/$d/p/Legacy.java" "[$d] 못 펴는 .java 를 이름으로 댄다"
done
# main 소스 집합에 자리를 더하면 우주가 낡는다 — test 집합(examples)만 이 가드가 아는 형태다.
fresh
printf '\nsourceSets.named("main") { kotlin.srcDir("gen") }\n' >> "$T/kotlin/build.gradle.kts"
run check "$T"
assert_eq 2 "$RC" "main 소스 집합의 srcDir 는 FAIL"
assert_contains "$OUT" "srcDir" "그 손잡이를 이름으로 댄다"
fresh
printf '\nkotlin { sourceSets { main { kotlin.srcDirs("gen") } } }\n' >> "$T/kotlin/build.gradle.kts"
run check "$T"
assert_eq 2 "$RC" "kotlin { sourceSets { main { … } } } 꼴도 FAIL"
fresh
printf '\nsourceSets.named("test") { kotlin.srcDir("examples") }\n' >> "$T/kotlin/build.gradle.kts"
run check "$T"
assert_eq 0 "$RC" "test 집합의 srcDir(실제 트리의 examples)는 통과 — 출력: $OUT"
# 낱말 셋(srcDir 류)만 보면 새는 꼴(Grok 레그) — 아는 꼴은 한 줄 그대로뿐이고 나머지 `sourceSets` 는 FAIL 이다.
fresh
printf '\nsourceSets.named("test") {\n  kotlin.srcDir("examples")\n  project.the<KotlinJvmProjectExtension>().sourceSets.named("main") { kotlin.srcDir("gen") }\n}\n' >> "$T/kotlin/build.gradle.kts"
run check "$T"
assert_eq 2 "$RC" "test 블록 안에 숨은 main 설정은 FAIL"
fresh
printf '\nsourceSets.named("main") { kotlin.source(sourceSets.named("test").get().kotlin) }\n' >> "$T/kotlin/build.gradle.kts"
run check "$T"
assert_eq 2 "$RC" "srcDir 없이 source(...) 로 자리를 더해도 FAIL"
fresh
printf '\nkotlin { sourceSets.named("main") { kotlin.exclude("**/config.kt") } }\n' >> "$T/kotlin/build.gradle.kts"
run check "$T"
assert_eq 2 "$RC" "exclude 로 컴파일에서 빼면(우주에는 남는다) FAIL"
assert_contains "$OUT" "sourceSets" "모르는 소스 집합 설정을 댄다"

# ── 잔여 자리(등록부 coverage-boundary-guard-residuals) — 각 변이는 main 의 가드를 exit 0 으로 지나갔다 ─────────
# 마크다운: 펜스 블록 · 들여쓴 코드 블록도 사본이다(스팬만 읽던 동안 그 안의 다른 정규식이 SILENT 였다).
fresh
printf '\n```bash\n# grep -vE %s cover.out  <- 펜스 속 셸 주석은 사본이 아니다\ngrep -vE %s cover.out > cover.logic.out\n```\n' "'/(nope)\\.go:'" "'/(auth)\\.go:'" >> "$T/.claude/rules/go.md"
assert_contains "$(cat "$T/.claude/rules/go.md")" "grep -vE '/(auth)\\.go:' cover.out" "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 1 "$RC" "go.md 펜스 속 다른 정규식은 DRIFT — 출력: $OUT"
assert_contains "$OUT" "DRIFT .claude/rules/go.md:7 [go] regex differs from SSOT" "펜스 속 사본의 줄을 댄다"
assert_not_contains "$OUT" "(nope)" "펜스 속 셸 주석은 사본이 아니다"
fresh
printf '\n    cargo llvm-cov --ignore-filename-regex %s\n' "'(auth)\\.rs'" >> "$T/.claude/rules/rust.md"
run check "$T"
assert_eq 1 "$RC" "rust.md 들여쓴 코드 블록의 다른 정규식은 DRIFT — 출력: $OUT"
assert_contains "$OUT" "DRIFT .claude/rules/rust.md:6 [rust] regex differs" "들여쓴 줄을 댄다"
# go 게이트의 프로필 사슬 — 생산자 · grep · `go tool cover -func` 밖에서 프로필을 건드리는 줄은 둘째 손잡이다.
GO_CI="$T/.github/workflows/go-ci.yml"
for case in \
  "sed -i '/config/d' cover.logic.out|sed -i 로 리더 입력을 다시 거른다" \
  "awk '!/config/' cover.logic.out > c2 && mv c2 cover.logic.out|awk 로 거른 뒤 mv 로 덮는다" \
  "sed -i '/config/d' cover.l*|글롭으로 이름 없이 건드린다"; do
  fresh
  printf '          %s\n' "${case%%|*}" >> "$GO_CI"
  run check "$T"
  assert_eq 2 "$RC" "[go 사슬] ${case#*|} — FAIL 이어야 한다 · 출력: $OUT"
  assert_contains "$OUT" "FAIL .github/workflows/go-ci.yml:14 [go] 커버 프로필(cover.out · cover.logic.out)을 사슬 밖에서 건드린다" "[go 사슬] ${case#*|} — 그 줄을 댄다"
done
fresh
sed -i 's#> cover.logic.out$#> cover.logic.out; sed -i /config/d cover.logic.out#' "$GO_CI"
assert_contains "$(cat "$GO_CI")" "; sed -i /config/d" "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 2 "$RC" "[go 사슬] grep 과 같은 줄의 둘째 명령도 FAIL"
assert_contains "$OUT" "한 번씩만 언급해야 한다" "[go 사슬] 같은 줄 문구"
fresh
sed -i 's#go test ./... -coverprofile#go test ./... -coverpkg=./sub -coverprofile#' "$GO_CI"
run check "$T"
assert_eq 2 "$RC" "[go 사슬] 생산자의 -coverpkg 는 FAIL"
assert_contains "$OUT" "FAIL .github/workflows/go-ci.yml:10 [go] 생산자에 \`-coverpkg\` 가 있다" "[go 사슬] -coverpkg 자리"
fresh
sed -i 's#go test ./... -coverprofile#go test ./sub/... -coverprofile#' "$GO_CI"
run check "$T"
assert_eq 2 "$RC" "[go 사슬] ./... 가 아닌 패키지 패턴은 FAIL"
assert_contains "$OUT" "패키지 패턴이 \`./...\` 가 아니다" "[go 사슬] 패키지 패턴 문구"
fresh
sed -i '/go tool cover/d' "$GO_CI"
run check "$T"
assert_eq 2 "$RC" "[go 사슬] 리더가 없으면 FAIL"
assert_contains "$OUT" "리더(\`go tool cover -func=cover.logic.out\`) 가 정확히 하나여야 한다(찾음 0)" "[go 사슬] 리더 수"
# 경로 별칭 · 연산자 뒤 주석(Grok 레그) — `./cover.out` 으로 만들고 `cover.out` 으로 건드린다 · `;#` 뒤는 주석이라 `./...` 가 아니다.
fresh
sed -i 's#-coverprofile=cover.out#-coverprofile=./cover.out#; s# cover.out > cover.logic.out# ./cover.out > cover.logic.out#' "$GO_CI"
printf "          sed -i '/config/d' cover.out\n" >> "$GO_CI"
assert_contains "$(cat "$GO_CI")" "./cover.out > cover.logic.out" "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 2 "$RC" "[go 사슬] 경로 별칭으로 생산물을 건드려도 FAIL — 출력: $OUT"
assert_contains "$OUT" "FAIL .github/workflows/go-ci.yml:14 [go] 커버 프로필(./cover.out · cover.logic.out)을 사슬 밖에서 건드린다" "[go 사슬] 별칭 줄을 댄다"
fresh
sed -i 's#go test ./... -coverprofile=cover.out#go test ./sub -coverprofile=cover.out;\# ./...#' "$GO_CI"
assert_contains "$(cat "$GO_CI")" "cover.out;# ./..." "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 2 "$RC" "[go 사슬] 연산자 뒤 주석 속 ./... 는 패키지 패턴이 아니다 — FAIL"
assert_contains "$OUT" "패키지 패턴이 \`./...\` 가 아니다" "[go 사슬] 주석을 벗긴 뒤 판정한다"
fresh
sed -i 's#^\(  grep -vE .*/tmp/cover.filtered\)$#\1\n  sed -i /config/d /tmp/cover.filtered#' "$T/harness/suites/go.sh"
assert_contains "$(cat "$T/harness/suites/go.sh")" "sed -i /config/d" "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 2 "$RC" "[go 사슬] 하네스 사본의 둘째 손잡이도 FAIL"
assert_contains "$OUT" "FAIL harness/suites/go.sh:6 [go] 커버 프로필(/tmp/cover.out · /tmp/cover.filtered)을 사슬 밖에서 건드린다" "[go 사슬] 하네스 자리"
# java: 속성 참조 · 플러그인 skip · 루트 skip · 리터럴 아닌 skip 값.
fresh
sed -i 's#<exclude>\*\*/AuthClient.class</exclude>#&<exclude>${boundary}</exclude>#' "$T/java/pom.xml"
assert_contains "$(cat "$T/java/pom.xml")" '<exclude>${boundary}</exclude>' "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 2 "$RC" "[java] <exclude> 속성 참조는 FAIL"
assert_contains "$OUT" "[java] <exclude> 에 속성 참조가 있다(\${boundary})" "[java] 속성 참조 문구"
fresh
sed -i 's#^        <configuration>$#        <configuration><skip>false</skip>#' "$T/java/pom.xml"
assert_contains "$(cat "$T/java/pom.xml")" '<skip>false</skip>' "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 2 "$RC" "[java] 플러그인 <skip> 은 FAIL"
assert_contains "$OUT" "jacoco-maven-plugin 에 <skip> 이 있다" "[java] skip 문구"
fresh
sed -i 's#^<project>$#<project><properties><jacoco.skip>true</jacoco.skip></properties>#' "$T/java/pom.xml"
run check "$T"
assert_eq 2 "$RC" "[java] 루트 pom 의 jacoco.skip true 는 FAIL"
assert_contains "$OUT" "FAIL java/pom.xml [java] 루트 pom 의 <jacoco.skip>true" "[java] 루트 skip 문구"
fresh
sed -i 's#<artifactId>mod-auth</artifactId>#<artifactId>mod-auth</artifactId><properties><jacoco.skip>${skipIt}</jacoco.skip></properties>#' "$T/java/mod-auth/pom.xml"
assert_contains "$(cat "$T/java/mod-auth/pom.xml")" '${skipIt}' "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 2 "$RC" "[java] 리터럴 아닌 jacoco.skip 값은 FAIL"
assert_contains "$OUT" "FAIL java/mod-auth/pom.xml [java] <jacoco.skip> 값이 리터럴 true/false 가 아니다" "[java] skip 값 문구"
# kotlin: excludedSourceSets 는 `.add("<리터럴≠main>")` 꼴만 — 픽스처의 add("integrationTest") 는 위 대조군이 통과시킨다.
for case in 'excludedSourceSets.add("main")|main 을 뺀다' 'excludedSourceSets += "x"|.add(' 'excludedSourceSets.addAll(listOf("x"))|.add('; do
  fresh
  sed -i "s#excludedSourceSets.add(\"integrationTest\")#${case%%|*}#" "$T/kotlin/build.gradle.kts"
  assert_contains "$(cat "$T/kotlin/build.gradle.kts")" "${case%%|*}" "(변이가 착지했는지 먼저 본다)"
  run check "$T"
  assert_eq 2 "$RC" "[kotlin] ${case%%|*} 는 FAIL"
  assert_contains "$OUT" "FAIL kotlin/build.gradle.kts:7 [kotlin] Kover \`excludedSourceSets\`" "[kotlin] ${case%%|*} — 그 줄을 댄다"
  assert_contains "$OUT" "${case#*|}" "[kotlin] ${case%%|*} — 문구"
done
# excludes 안의 classes 밖 필터(packages · annotatedBy …)는 이미 FAIL 이다 — Grok 레그가 「새는 꼴」로 든 것을 고정한다.
fresh
sed -i 's#^                classes($#                packages("p.core")\n                classes(#' "$T/kotlin/build.gradle.kts"
assert_contains "$(cat "$T/kotlin/build.gradle.kts")" 'packages("p.core")' "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 2 "$RC" "[kotlin] excludes 의 packages(...) 는 FAIL"
assert_contains "$OUT" "kover 필터 \`packages(...)\` 는 이 가드가 파일로 펼치지 못한다" "[kotlin] packages 문구"
# node: include · exclude 의 부정 패턴.
fresh
sed -i "s#include: \['src/\*\*/\*.ts'\]#include: ['src/**/*.ts', '!src/config.ts']#" "$T/node/vitest.config.ts"
assert_contains "$(cat "$T/node/vitest.config.ts")" "'!src/config.ts'" "(변이가 착지했는지 먼저 본다)"
run check "$T"
assert_eq 2 "$RC" "[node] include 의 부정 패턴은 FAIL"
assert_contains "$OUT" "coverage.include 에 부정 패턴이 있다(!src/config.ts)" "[node] include 부정 문구"
fresh
sed -i "s#'src/index.ts', 'src/auth.ts',#'src/index.ts', '!src/auth.ts',#" "$T/node/vitest.config.ts"
run check "$T"
assert_eq 2 "$RC" "[node] exclude 의 부정 패턴도 FAIL"
assert_contains "$OUT" "coverage.exclude 에 부정 패턴이 있다(!src/auth.ts)" "[node] exclude 부정 문구"
# ruby: spec_helper 밖의 SimpleCov 설정 — 주석 속 언급은 대조군.
fresh
printf '# frozen_string_literal: true\n\n# tuned so SimpleCov stays fast\nX = 1\n' > "$T/ruby/spec/other_spec.rb"
run check "$T"
assert_eq 0 "$RC" "[ruby] 주석 속 SimpleCov 언급은 설정이 아니다 — 출력: $OUT"
printf 'SimpleCov.skip "lib/sdk/config.rb"\n' > "$T/ruby/spec/cov_extra.rb"
run check "$T"
assert_eq 2 "$RC" "[ruby] spec_helper 밖의 SimpleCov 는 FAIL"
assert_contains "$OUT" "FAIL ruby/spec/cov_extra.rb:1 [ruby] spec_helper.rb 밖에서 SimpleCov 를 설정한다" "[ruby] 그 파일을 댄다"
# 등록 안 된 새 사본 — scripts 셸 · 안내 문서(펜스) · Makefile. 대조군: 커버 프로필 아닌 문서 스팬 · 이력 · 픽스처 트리.
fresh
mkdir -p "$T/scripts/test/fixtures/x" "$T/docs"
printf 'Filter with `grep -vE %s list.txt`.\n' "'^#'" > "$T/docs/other.md"
printf -- '- `cargo llvm-cov --ignore-filename-regex %s`\n' "'(old)\\.rs'" > "$T/CHANGELOG.md"
printf 'cargo llvm-cov --ignore-filename-regex %s\n' "'(fx)\\.rs'" > "$T/scripts/test/fixtures/x/run.sh"
# 파일 전체의 인용 추적이 틀리는 셸(바깥 큰따옴표로 읽히는 줄)은 사본이 나올 때만 보고한다 — FAIL 이 아니다.
printf 'X="\n  grep -c foo bar\n"\n' > "$T/scripts/quoted.sh"
run check "$T"
assert_eq 0 "$RC" "커버 프로필 아닌 문서 스팬 · CHANGELOG · 픽스처 트리 · 큰따옴표 안 grep 은 사본이 아니다 — 출력: $OUT"
printf '#!/bin/sh\ncargo llvm-cov --ignore-filename-regex %s\n' "'(auth)\\.rs'" > "$T/scripts/cov.sh"
printf '# Coverage\n\n```sh\ngrep -vE %s cover.out > c.out\n```\n' "'/(auth)\\.go:'" > "$T/docs/coverage.md"
printf 'cov:\n\tgrep -vE %s cover.out > c.out\n' "'/(auth)\\.go:'" > "$T/Makefile"
# Grok 레그가 든 자리 — 인용 블록 속 펜스 · 복합 액션의 run · zsh · 소문자 makefile.
printf '> ```sh\n> grep -vE %s cover.out > q.out\n> ```\n' "'/(quote)\\.go:'" > "$T/docs/quoted.md"
mkdir -p "$T/.github/actions/cov" "$T/tools"
printf 'runs:\n  using: composite\n  steps:\n    - shell: bash\n      run: grep -vE %s cover.out > a.out\n' "'/(action)\\.go:'" > "$T/.github/actions/cov/action.yml"
printf 'cargo llvm-cov --ignore-filename-regex %s\n' "'(zsh)\\.rs'" > "$T/tools/cov.zsh"
printf 'cov:\n\tgrep -vE %s cover.out > m.out\n' "'/(lower)\\.go:'" > "$T/tools/makefile"
run check "$T"
assert_eq 1 "$RC" "새 자리의 사본은 DRIFT — 출력: $OUT"
assert_contains "$OUT" "DRIFT scripts/cov.sh:2 [rust] unregistered copy" "scripts 셸 사본"
assert_contains "$OUT" "DRIFT docs/coverage.md:4 [go] unregistered copy" "문서 펜스 사본"
assert_contains "$OUT" "DRIFT Makefile:2 [go] unregistered copy" "Makefile 사본"
assert_contains "$OUT" "DRIFT docs/quoted.md:2 [go] unregistered copy" "인용 블록 속 펜스 사본"
assert_contains "$OUT" "DRIFT .github/actions/cov/action.yml:5 [go] unregistered copy" "복합 액션 run 사본"
assert_contains "$OUT" "DRIFT tools/cov.zsh:1 [rust] unregistered copy" "zsh 사본"
assert_contains "$OUT" "DRIFT tools/makefile:2 [go] unregistered copy" "소문자 makefile 사본"

# ── 게이트 명령줄 — 설정 파일 밖의 덮어쓰기(등록부 coverage-gate-cli-overrides) ─────────────────
# 대조군: 정상 픽스처의 게이트 수. java 는 테스트를 건너뛰는 `-Prelease deploy … -Djacoco.skip=true` 를, ruby 는
# RUN_INTEGRATION 을 쓰는 통합 잡을 게이트로 세지 않는다(둘 다 픽스처에 있다 — 세면 아래 FAIL 이 정상 트리에서 난다).
fresh
run check "$T"
assert_eq 0 "$RC" "[게이트] 정상 픽스처는 exit 0 — 출력: $OUT"
assert_contains "$OUT" "gate commands: java 1 · kotlin 1 · python 1 · node 1 · dotnet 1 · php 1 · ruby 1 · rust 1" "[게이트] 언어마다 게이트를 찾는다(release deploy · 통합 잡은 세지 않는다)"
# gate_case <설명> <기대 FAIL 줄의 조각> — 변이는 호출 전에 심는다. 실패는 FAIL(exit 2)이다 — DRIFT 가 아니다.
gate_case() {
  run check "$T"
  assert_eq 2 "$RC" "[게이트 $1] exit 2 — 출력: $(printf '%s' "$OUT" | grep -E '^(FAIL|DRIFT)' | head -2)"
  assert_contains "$OUT" "$2" "[게이트 $1]"
}
CI="$T/.github/workflows"
fresh; sed -i 's#verify -DskipITs=true#verify -DskipITs=true -Djacoco.skip=true#' "$CI/ci.yml"
gate_case "java -Djacoco.skip" "FAIL .github/workflows/ci.yml:9 [java] 게이트 명령에 덮어쓰기 \`-Djacoco.skip=true\`"
fresh; sed -i 's#verify -DskipITs=true#verify -DskipITs=true -D jacoco.haltOnFailure=false#' "$CI/ci.yml"
gate_case "java 띄운 -D" "덮어쓰기 \`-Djacoco.haltOnFailure=false\`"
fresh; sed -i 's#verify -DskipITs=true#verify -DskipITs=true -DskipTests#' "$CI/ci.yml"
gate_case "java skipTests → 게이트 0" "FAIL .github/workflows/ci.yml [java] 게이트 명령을 하나도 찾지 못했다"
fresh; sed -i 's#^name: ci$#name: ci\nenv:\n  MAVEN_OPTS: -Djacoco.skip=true#' "$CI/ci.yml"
gate_case "java 워크플로 env" "[java] 게이트 잡에 환경 손잡이 \`MAVEN_OPTS\`"
fresh; mkdir -p "$T/java/.mvn"; printf -- '-Djacoco.skip=true\n' > "$T/java/.mvn/jvm.config"
gate_case "java .mvn/jvm.config" "FAIL java/.mvn/jvm.config [java] 게이트 명령줄을 대신하는 설정 파일"
fresh; sed -i 's#koverVerify ktlintCheck#koverVerify ktlintCheck -x koverVerify#' "$CI/kotlin-ci.yml"
gate_case "kotlin -x" "[kotlin] 게이트 명령에 덮어쓰기 \`-x\`"
fresh; sed -i 's#run: ./gradlew#run: ORG_GRADLE_PROJECT_koverOff=1 ./gradlew#' "$CI/kotlin-ci.yml"
gate_case "kotlin 인라인 ORG_GRADLE_PROJECT_" "[kotlin] 게이트 잡에 환경 손잡이 \`ORG_GRADLE_PROJECT_koverOff\`"
fresh; printf 'kover.disabled=true\n' > "$T/kotlin/gradle.properties"
gate_case "kotlin gradle.properties" "FAIL kotlin/gradle.properties:1 [kotlin] gradle.properties 에 kover 속성"
fresh; sed -i 's#--cov=keycloak_sdk#--cov=keycloak_sdk --no-cov#' "$CI/python-ci.yml"
gate_case "python --no-cov" "[python] 게이트 명령에 덮어쓰기 \`--no-cov\`"
fresh; sed -i 's#--cov=keycloak_sdk#--cov keycloak_sdk.config#' "$CI/python-ci.yml"
gate_case "python --cov 좁힘(띄운 값)" "[python] 게이트의 \`--cov\` 는 keycloak_sdk 하나여야 한다(찾음: keycloak_sdk.config)"
fresh; printf '\n[tool.pytest.ini_options]\naddopts = ["-q", "-p no:cov"]\n' >> "$T/python/pyproject.toml"
gate_case "python addopts 배열" "[python] pytest addopts 에 덮어쓰기 \`-pno:cov\`"
# Grok 코드 레그 3 — 표 머리 뒤 주석도 TOML 이다 · pytest 9 의 `[tool.pytest]` 표도 addopts 를 읽는다 · 깨진 package.json.
fresh; printf '\n[tool.pytest.ini_options] # unit\naddopts = "--cov-config=evil.ini"\n' >> "$T/python/pyproject.toml"
gate_case "python 표 머리 뒤 주석" "[python] pytest addopts 에 덮어쓰기 \`--cov-config=evil.ini\`"
fresh; printf '\n[tool.pytest]\naddopts = ["--no-cov"]\n' >> "$T/python/pyproject.toml"
gate_case "python [tool.pytest] 표" "[python] pyproject 에 [tool.pytest] 표가 있다"
fresh; printf '{' > "$T/node/package.json"
gate_case "node 깨진 package.json" "[node] node/package.json 을 JSON 으로 읽지 못했다"
# Grok 코드 레그 4 — 세 겹 따옴표 addopts · `npm test` 꼴(run 없이 scripts.test 를 돈다).
fresh; printf '\n[tool.pytest.ini_options]\naddopts = """--cov-fail-under=0"""\n' >> "$T/python/pyproject.toml"
gate_case "python 세 겹 따옴표 addopts" "[python] addopts 의 세 겹 따옴표 문자열"
fresh; sed -i 's#npm run test:unit#npm test#' "$CI/node-ci.yml"; sed -i 's#"test:unit": "vitest run --coverage test/unit"#"test": "vitest run --coverage.include=src/only --coverage test/unit"#' "$T/node/package.json"
printf '      - run: npx vitest --coverage\n' >> "$CI/node-ci.yml"
gate_case "node npm test 꼴" "[node] 게이트 명령에 덮어쓰기 \`--coverage.include=src/only\`"
# Grok 코드 레그 5 — ini-values 블록 스칼라 · 확장자 붙은 실행 파일(`dotnet.exe`) · JSON 이 객체가 아닌 package.json.
fresh; sed -i 's#^          coverage: pcov$#          coverage: pcov\n          ini-values: |\n            pcov.exclude=src/x#' "$CI/php-ci.yml"
gate_case "php ini-values 블록" "[php] setup-php ini-values 가 pcov/xdebug 를 설정한다"
fresh; printf '  other:\n    runs-on: windows-latest\n    steps:\n      - run: dotnet.exe test --collect:"XPlat Code Coverage" --settings alt.runsettings\n' >> "$CI/dotnet-ci.yml"
gate_case "dotnet.exe 꼴" "[dotnet] 게이트는 \`--settings dotnet/coverlet.runsettings\` 하나를 읽어야 한다(찾음: alt.runsettings)"
fresh; printf 'null' > "$T/node/package.json"
gate_case "node package.json null" "[node] node/package.json 이 객체가 아니다"
# Grok 코드 레그 6 — check/build 는 빌드 스크립트의 배선이 있을 때만 게이트다.
fresh; sed -i 's# koverVerify##' "$CI/kotlin-ci.yml"
gate_case "kotlin koverVerify 없음 · 배선 없음" "[kotlin] 게이트 명령에 koverVerify 가 없고"
fresh; sed -i 's# koverVerify##' "$CI/kotlin-ci.yml"; printf '\ntasks.named("check") {\n    dependsOn("koverVerify")\n}\n' >> "$T/kotlin/build.gradle.kts"
run check "$T"
assert_eq 0 "$RC" "[게이트 kotlin 배선] check→koverVerify 배선이 있으면 build 가 게이트다 — 출력: $OUT"
fresh; sed -i 's# koverVerify##' "$CI/kotlin-ci.yml"; printf '\ntasks.named("check") {\n    // dependsOn("koverVerify")\n}\n' >> "$T/kotlin/build.gradle.kts"
gate_case "kotlin 주석 속 배선" "[kotlin] 게이트 명령에 koverVerify 가 없고"
fresh; printf '[pytest]\naddopts = --no-cov\n' > "$T/python/pytest.ini"
gate_case "python pytest.ini" "FAIL python/pytest.ini [python] 게이트 명령줄을 대신하는 설정 파일"
fresh; sed -i 's#test:unit -- --reporter#test:unit -- --coverage.exclude=src/config.ts --reporter#' "$CI/node-ci.yml"
gate_case "node 넘김 인자" "[node] 게이트 명령에 덮어쓰기 \`--coverage.exclude=src/config.ts\`"
fresh; sed -i 's#vitest run --coverage test/unit#vitest run --coverage --coverage.enabled=false test/unit#' "$T/node/package.json"
gate_case "node package.json 스크립트" "FAIL .github/workflows/node-ci.yml:8 (node/package.json scripts.test:unit) [node] 게이트 명령에 덮어쓰기 \`--coverage.enabled=false\`"
fresh; sed -i 's#vitest run --coverage test/unit#vitest run test/unit#' "$T/node/package.json"
gate_case "node --coverage 삭제 → 게이트 0" "FAIL .github/workflows/node-ci.yml [node] 게이트 명령을 하나도 찾지 못했다"
fresh; sed -i 's#--settings dotnet/coverlet.runsettings#--settings dotnet/coverlet.runsettings -- DataCollectionRunSettings.DataCollectors.DataCollector.Configuration.Exclude=[*]*#' "$CI/dotnet-ci.yml"
gate_case "dotnet -- runsettings 덮어쓰기" "[dotnet] 게이트 명령에 덮어쓰기 \`--\`"
fresh; sed -i 's#--settings dotnet/coverlet.runsettings#--settings other.runsettings#' "$CI/dotnet-ci.yml"
gate_case "dotnet 다른 runsettings" "[dotnet] 게이트는 \`--settings dotnet/coverlet.runsettings\` 하나를 읽어야 한다(찾음: other.runsettings)"
fresh; sed -i 's#--coverage-clover clover.xml#--coverage-clover clover.xml --coverage-filter src/Config.php#' "$CI/php-ci.yml"
gate_case "php --coverage-filter" "[php] 게이트 명령에 덮어쓰기 \`--coverage-filter\`"
fresh; sed -i 's#vendor/bin/phpunit#php -d pcov.directory=src/Admin vendor/bin/phpunit#' "$CI/php-ci.yml"
gate_case "php -d pcov" "[php] 게이트 명령에 덮어쓰기 \`-dpcov.directory=src/Admin\`"
fresh; sed -i "s#php-version: '8.3'#php-version: '8.3'\n          ini-values: pcov.exclude=\"~Admin~\"#" "$CI/php-ci.yml"
gate_case "php setup-php ini-values" "[php] setup-php ini-values 가 pcov/xdebug 를 설정한다"
fresh; sed -i 's#      - run: bundle exec rspec --format progress#      - run: echo "RUN_INTEGRATION=1" >> "$GITHUB_ENV"\n      - run: bundle exec rspec --format progress#' "$CI/ruby-ci.yml"
gate_case "ruby GITHUB_ENV 로 RUN_INTEGRATION" "[ruby] 게이트 잡에 환경 손잡이 \`RUN_INTEGRATION\`"
fresh; sed -i 's#--fail-under-lines 90#--fail-under-lines 90 --exclude-from-report keycloak-sdk#' "$CI/rust-ci.yml"
gate_case "rust --exclude-from-report" "[rust] 게이트 명령에 덮어쓰기 \`--exclude-from-report\`"
fresh; sed -i 's#^    runs-on: ubuntu-latest$#    runs-on: ubuntu-latest\n    env: { GOFLAGS: -coverpkg=./config }#' "$CI/go-ci.yml"
gate_case "go 잡 env GOFLAGS" "[go] 게이트 잡에 환경 손잡이 \`GOFLAGS\`"
# 장형 · 우회 꼴(PM 적대 패스) — `--define` 은 `-D` 의 장형, 테스트 0 은 exec 파일이 없어 check 가 「건너뜀」으로 초록이다.
fresh; sed -i 's#verify -DskipITs=true#verify -DskipITs=true --define jacoco.skip=true#' "$CI/ci.yml"
gate_case "java --define" "[java] 게이트 명령에 덮어쓰기 \`--define\`"
fresh; sed -i 's#verify -DskipITs=true#verify -DskipITs=true -Dtest=Nope -Dsurefire.failIfNoSpecifiedTests=false#' "$CI/ci.yml"
gate_case "java 테스트 0" "[java] 게이트 명령에 덮어쓰기 \`-Dtest=Nope\`"
fresh; sed -i 's#koverVerify ktlintCheck#koverVerify ktlintCheck --project-prop kover.disabled=true#' "$CI/kotlin-ci.yml"
gate_case "kotlin --project-prop" "[kotlin] 게이트 명령에 덮어쓰기 \`--project-prop\`"
fresh; sed -i 's#--coverage-clover clover.xml#--coverage-clover clover.xml --no-configuration#' "$CI/php-ci.yml"
gate_case "php --no-configuration" "[php] 게이트 명령에 덮어쓰기 \`--no-configuration\`"
fresh; sed -i 's#unless ENV\["RUN_INTEGRATION"\]#unless ENV.to_h["RUN_INTEGRATION"]#' "$T/ruby/spec/spec_helper.rb"
assert_contains "$(cat "$T/ruby/spec/spec_helper.rb")" 'ENV.to_h["RUN_INTEGRATION"]' "(변이가 착지했는지 먼저 본다)"
gate_case "ruby 모르는 ENV 꼴" "FAIL ruby/spec/spec_helper.rb [ruby] ENV 를 1 번 쓰는데 이름을 읽은 것은 0 개다"
# Grok 코드 레그 — 셸 전개 · 매트릭스 값은 거부 목록이 글자로 못 본다. 따옴표 밖 전개 · 옵션 값이 아닌 전개 · 모르는 `${{ }}` ·
# `-` 로 시작하는 매트릭스 값은 FAIL 이다(대조군: 정상 픽스처의 `"$RUNNER_TEMP/x.xml"` 값은 통과한다 — 위 대조군).
fresh; sed -i 's#verify -DskipITs=true#verify -DskipITs=true "$(echo -Djacoco.skip=true)"#' "$CI/ci.yml"
gate_case "java 옵션 값이 아닌 전개" "[java] 게이트 명령의 셸 전개"
fresh; sed -i 's#verify -DskipITs=true#verify -DskipITs=true $EXTRA#' "$CI/ci.yml"
gate_case "java 따옴표 밖 전개" "[java] 게이트 명령의 셸 전개"
fresh; sed -i 's#verify -DskipITs=true#verify -DskipITs=true ${{ inputs.flags }}#' "$CI/ci.yml"
gate_case "java 모르는 \${{ }}" "[java] 게이트 명령에 모르는 식"
fresh; sed -i 's#^  build-test:$#  build-test:\n    strategy: { matrix: { extra: ["--coverage-filter=src/Config.php"] } }#' "$CI/php-ci.yml"
gate_case "php 매트릭스 값이 옵션" "[php] 게이트 잡의 매트릭스 값"
# 진짜 게이트가 게이트 모양이 아닐 때 다른 명령이 게이트 수를 채우면 안 된다.
fresh; sed -i 's#"test:unit": "vitest run --coverage test/unit"#"test:unit": "yarn vitest run --coverage test/unit"#' "$T/node/package.json"
printf '      - run: npx vitest run --coverage\n' >> "$CI/node-ci.yml"
gate_case "node vitest 를 감싼 스크립트" "[node] npm 스크립트가 vitest 를 감싼다"
# Grok 코드 레그 2 — bash `$'…'` 는 `$` 를 글자로 남긴 채 옵션을 만든다 · 여러 줄 plain 스칼라의 이어지는 줄도 명령이다.
fresh; sed -i "s#verify -DskipITs=true#verify -DskipITs=true \$'-Djacoco.skip=true'#" "$CI/ci.yml"
assert_contains "$(cat "$CI/ci.yml")" "\$'-Djacoco.skip=true'" "(변이가 착지했는지 먼저 본다)"
gate_case "java \$'…' 인용" "[java] 게이트 명령의 낱말"
fresh; sed -i 's#^        run: mvn -B -f java/pom.xml verify -DskipITs=true$#        run: mvn -B -f java/pom.xml\n          verify -DskipITs=true -Djacoco.skip=true#' "$CI/ci.yml"
gate_case "java 여러 줄 plain 스칼라" "[java] 게이트 명령에 덮어쓰기 \`-Djacoco.skip=true\`"
# 대조군 — 같은 뜻의 짧은 옵션은 거짓 FAIL 이 아니다.
fresh; sed -i 's#--settings dotnet/coverlet.runsettings#-s dotnet/coverlet.runsettings#' "$CI/dotnet-ci.yml"
run check "$T"
assert_eq 0 "$RC" "[게이트 dotnet -s] 짧은 꼴은 통과 — 출력: $(printf '%s' "$OUT" | grep -E '^FAIL' | head -1)"

# ── 겹친 문자열 템플릿 — 소스 훑기는 재귀다. K_DEEP(100) 겹까지는 읽고, 넘으면 스택이 넘치기 전에 그 언어가 FAIL 이다 ──
# (묶기 전: 20000 겹 kotlin 파일 하나가 RangeError 로 프로세스를 죽였다 — exit 1, 다른 언어의 판정도 없이.)
nest() { # nest <겹> <여는 조각> <닫는 조각> → 여는 조각 × n · x · 닫는 조각 × n
  awk -v d="$1" -v o="$2" -v c="$3" 'BEGIN { s = ""; for (i = 0; i < d; i++) s = s o; s = s "x"; for (i = 0; i < d; i++) s = s c; print s }'
}
for d in 100 101 20000; do
  fresh
  printf 'package p\n\nval deep = "%s"\n' "$(nest "$d" '${"' '"}')" > "$T/kotlin/src/main/kotlin/p/deep.kt"
  printf 'namespace Sdk;\n\npublic class Deep { string S = $"%s"; }\n' "$(nest "$d" '{$"' '"}')" > "$T/dotnet/src/Sdk/Deep.cs"
  run list "$T"
  if [ "$d" = 100 ]; then
    assert_eq 0 "$RC" "[템플릿 $d 겹] 상한까지는 읽는다 — 출력: $(printf '%s' "$OUT" | tail -3)"
  else
    assert_eq 2 "$RC" "[템플릿 $d 겹] 상한을 넘으면 FAIL(exit 2) — RangeError(exit 1)가 아니다"
    assert_contains "$OUT" "FAIL kotlin/src/main/kotlin/p/deep.kt [kotlin] 문자열 템플릿이 100 겹을 넘는다" "[템플릿 $d 겹] kotlin 파일을 댄다"
    assert_contains "$OUT" "FAIL dotnet/src/Sdk/Deep.cs [dotnet] 문자열 템플릿이 100 겹을 넘는다" "[템플릿 $d 겹] C# 파일을 댄다"
    assert_contains "$OUT" "[python] SSOT" "[템플릿 $d 겹] 다른 언어의 판정은 그대로 나온다"
  fi
done

assert_report
