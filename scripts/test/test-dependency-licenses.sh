#!/usr/bin/env sh
# check-dependency-licenses.mjs 의 자가테스트 — 네트워크 없이(LICENSE_DATA_DIR) 임시 루트에서 잰다.
# 본다: 아홉 파서가 런타임 직접 의존만 읽는가(test · dev · build · constraints 는 조회조차 안 한다 — 데이터에 없으니
# 읽었다면 exit 2) · SPDX 판정(OR · AND · WITH · 배열) · python 범위의 옛 판 · 조회 실패 = 2 · 실제 트리가 하한을 넘는가.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$(cd "$DIR/../.." && pwd)"
GUARD="$ROOT/scripts/check-dependency-licenses.mjs"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
D="$T/data"; R="$T/repo"

put() { mkdir -p "$(dirname "$R/$1")"; printf '%s\n' "$2" > "$R/$1"; }
CRATES='source = "registry+https://github.com/rust-lang/crates.io-index"'
fixture() { # 아홉 매니페스트 — 언어마다 런타임 하나 이상 + 걸러져야 할 GPL 개발 의존
  rm -rf "$R" && mkdir -p "$R"
  put java/pom.xml '<project><!-- <properties><a.version>6.6</a.version></properties> --><properties><a.version>1.0</a.version></properties>
<!-- <dependencies><dependency><groupId>g</groupId><artifactId>gplcommented</artifactId><version>1</version></dependency></dependencies> -->
<dependencyManagement><dependencies><dependency><groupId>m</groupId><artifactId>managed</artifactId><version>9</version></dependency></dependencies></dependencyManagement></project>'
  put java/core/pom.xml '<project><dependencies>
<dependency><groupId>io.github.xzawed</groupId><artifactId>keycloak-sdk-core</artifactId><version>${project.version}</version></dependency>
<dependency><groupId>g</groupId><artifactId>a</artifactId><version>${a.version}</version><exclusions><exclusion><groupId>x</groupId><artifactId>gone</artifactId></exclusion></exclusions></dependency>
<dependency><groupId>g</groupId><artifactId>gpltest</artifactId><version>1</version><scope>test</scope></dependency>
</dependencies><build><plugins><plugin><dependencies><dependency><groupId>p</groupId><artifactId>plug</artifactId><version>1</version></dependency></dependencies></plugin></plugins></build></project>'
  put kotlin/build.gradle.kts 'plugins { id("x") version "1" }
dependencies {
    constraints {
        implementation("c:pinned:1.0")
    }
    api("k:api:2.0") // 주석
    implementation("k:impl:3.0")
    testImplementation("k:gpltest:1.0")
}
testing { suites { val integrationTest by registering(JvmTestSuite::class) { dependencies { implementation("k:suite:1.0") } } } }'
  put python/pyproject.toml '[project]
name = "x"
dependencies = [
  "lib-a>=1.0,<2",   # 주석
]
[project.optional-dependencies]
dev = ["gpl-dev>=1"]'
  put node/package.json '{"dependencies":{"n-a":"^1"},"devDependencies":{"gpl-dev":"^1"}}'
  put node/package-lock.json '{"packages":{"node_modules/n-a":{"version":"1.2.0","license":"(MIT OR GPL-3.0)"},"node_modules/gpl-dev":{"version":"1.0.0","license":"GPL-3.0"}}}'
  put go/go.mod 'module x

go 1.26

require (
	example.com/direct/v2 v2.1.0
	example.com/ind v1.0.0 // indirect
)
require example.com/single v0.3.0'
  put dotnet/src/P/P.csproj '<Project><ItemGroup><PackageReference Include="D.A" Version="1.0.0" /><PackageReference Include="SourceLink" Version="1.0.0" PrivateAssets="All" /></ItemGroup></Project>'
  put php/composer.json '{"require":{"php":"^8.3","ext-curl":"*","v/a":"^1"},"require-dev":{"v/gpl":"^1"}}'
  put php/composer.lock '{"packages":[{"name":"v/a","version":"1.1.0","license":["mit"]}],"packages-dev":[{"name":"v/gpl","version":"1.0.0","license":["GPL-3.0"]}]}'
  put rust/Cargo.toml '[package]
name = "x"

[dependencies]
r-a = { version = "1" }
r-b = "2"

[dev-dependencies]
gpl-dev = "1"'
  put rust/Cargo.lock "[[package]]
name = \"r-a\"
version = \"1.4.0\"
$CRATES

[[package]]
name = \"r-b\"
version = \"2.0.0\"
$CRATES

[[package]]
name = \"r-b\"
version = \"1.9.0\"
$CRATES

[[package]]
name = \"x\"
version = \"0.1.0\"

[[package]]
name = \"gpl-dev\"
version = \"1.0.0\"
$CRATES"
  put ruby/keycloak-sdk.gemspec 'Gem::Specification.new do |spec|
  spec.add_dependency "g-a", "~> 1.0"
  spec.add_dependency "net-http", ">= 0.9"
  spec.add_development_dependency "gpl-dev", "~> 1"
end'
  put ruby/Gemfile.lock 'PATH
  remote: .
  specs:
    keycloak-sdk (1.0.0)

GEM
  remote: https://rubygems.org/
  specs:
    g-a (1.3.0)
    net-http (0.11.0)
    bundler-audit (0.9.3)'
}
data() { # $1 = 덮어쓸 JSON 조각(선택) — 기본은 전부 허용
  rm -rf "$D" && mkdir -p "$D"
  printf '%s\n' "{\"maven:g:a@1.0\":\"Apache-2.0\",\"maven:k:api@2.0\":\"MIT\",\"maven:k:impl@3.0\":\"Apache-2.0 WITH LLVM-exception\",
\"go:example.com/direct/v2@v2.1.0\":\"BSD-3-Clause\",\"go:example.com/single@v0.3.0\":\"MIT/Apache-2.0\",
\"nuget:D.A@1.0.0\":[\"MIT\",\"Apache-2.0\"],\"cargo:r-a@1.4.0\":\"MIT OR Apache-2.0\",\"cargo:r-b@2.0.0\":\"MIT\",\"cargo:r-b@1.9.0\":\"Unlicense OR MIT\",
\"rubygems:g-a@1.3.0\":[\"MIT\"],\"rubygems:net-http@0.11.0\":[\"Ruby\",\"BSD-2-Clause\"],
\"pypi:lib-a@1.0.0\":\"BSD-3-Clause\",\"pypi:lib-a@1.5.0\":\"BSD-3-Clause\"${1:+,$1}}" > "$D/licenses.json"
  printf '{"lib-a":["0.9.0","1.0.0","1.5.0","1.6.0rc1","2.0.0"]}\n' > "$D/pypi-versions.json"
}
run() { OUT="$(LICENSE_DATA_DIR="$D" LICENSE_MIN=1 node "$GUARD" "$R" "$@" 2>&1)" && RC=0 || RC=$?; }

# 1. 런타임만 — 개발 의존은 조회조차 안 한다(데이터에 없으니 읽었다면 2). 수: java 1 · kotlin 2 · python 1 · node 1 · go 2
#    · dotnet 1 · php 1 · rust 2 · ruby 2 = 13. 판정은 python 범위 안 1.0.0 · 1.5.0 둘 · rust r-b 두 판 → 15.
fixture; data; run
assert_eq 0 "$RC" "전부 허용 → exit 0 ($OUT)"
assert_contains "$OUT" '런타임 직접 의존 13 · 판정 15' 'test · dev · build · constraints · indirect · PrivateAssets 는 세지 않는다'
assert_contains "$OUT" 'java 1 · kotlin 2 · python 1 · node 1 · go 2 · dotnet 1 · php 1 · rust 2 · ruby 2' '언어별 수'

# 2. 허용 밖 — 자리와 식을 말한다. python 은 범위 안의 옛 판도 본다(소비자가 그 판을 받을 수 있다).
data '"pypi:lib-a@1.0.0":"GPL-3.0-only"'; run
assert_eq 1 "$RC" 'python 범위 안 옛 판이 GPL → exit 1'
assert_contains "$OUT" "python lib-a@1.0.0: 'GPL-3.0-only'" '판까지 지목한다'
data '"cargo:r-b@1.9.0":"GPL-2.0"'; run
assert_eq 1 "$RC" 'cargo 잠금의 두 판 중 하나가 GPL → exit 1'
data '"maven:k:api@2.0":"MIT AND GPL-3.0"'; run
assert_eq 1 "$RC" 'AND 는 전부 허용이어야 한다'
data '"maven:k:api@2.0":"(GPL-3.0 OR MIT)"'; run
assert_eq 0 "$RC" "OR 는 하나면 된다 ($OUT)"
data '"nuget:D.A@1.0.0":["MIT","GPL-3.0"]'; run
assert_eq 1 "$RC" 'deps.dev 의 licenses 배열은 AND(보수적)'
data '"rubygems:net-http@0.11.0":["Ruby","GPL-2.0"]'; run
assert_eq 1 "$RC" 'rubygems 배열은 OR 지만 둘 다 허용 밖이면 실패(Ruby 는 ALLOW 밖)'
data '"maven:k:api@2.0":"EPL-2.0"'; run
assert_eq 1 "$RC" 'EPL-2.0 은 런타임 허용 밖(ASF Category B)'
data '"maven:k:api@2.0":"MIT OR"'; run
assert_eq 1 "$RC" '못 읽는 식 → exit 1'
assert_contains "$OUT" '못 읽는 라이선스 식' '못 읽는 식을 말한다'

# 3. 잠금 파일 라이선스(npm · composer) — 없으면 조회 실패(2), 허용 밖이면 1.
fixture; put node/package-lock.json '{"packages":{"node_modules/n-a":{"version":"1.2.0","license":"SSPL-1.0"}}}'; data; run
assert_eq 1 "$RC" 'npm 잠금의 허용 밖 라이선스 → exit 1'
fixture; put php/composer.lock '{"packages":[{"name":"v/a","version":"1.1.0"}]}'; data; run
assert_eq 2 "$RC" 'composer 잠금에 라이선스가 없다 → exit 2(「허용」이 아니다)'

# 4. 데이터에 없는 키 = 조회 실패 → 2
fixture; rm -rf "$D" && mkdir -p "$D" && printf '{}\n' > "$D/licenses.json" && printf '{}\n' > "$D/pypi-versions.json"; run
assert_eq 2 "$RC" '조회 실패 → exit 2'

# 5. 하한 — 파서가 0 건이면 「위반 없음」이 아니다. python 범위 안의 판이 없어도 실패.
fixture; put kotlin/build.gradle.kts 'dependencies {
    testImplementation("k:t:1")
}'; data; run --parse-only
assert_eq 1 "$RC" 'kotlin 런타임 0 → exit 1'
assert_contains "$OUT" 'kotlin: 런타임 직접 의존을 0 개 읽었다' '어느 언어인지 말한다'
fixture; put python/pyproject.toml '[project]
dependencies = [
  "lib-a>=3",
]'; data; run
assert_eq 1 "$RC" 'python 범위 안의 판이 없다 → exit 1'
fixture; put python/pyproject.toml '[project]
dependencies = [
  "lib-a~=1.0",
]'; data; run
assert_eq 1 "$RC" "못 읽는 범위 조각(~=) → 조회 전에 exit 1 ($OUT)"

# 6. 파서가 못 읽는 꼴은 조용히 빠지지 않는다 — 읽지 못한 런타임 의존이 허용 밖으로 실려 나간다(Grok 코드 레그 2026-12-16).
#    각 줄은 「아무것도 고치지 않은 파서가 exit 0 을 냈다」는 실측 위에 섰다.
fixture; put kotlin/build.gradle.kts 'dependencies {
    api("k:api:2.0")
    implementation("k:impl:3.0")
    implementation(
        "com.evil:gpl:1.2.3"
    )
}'; data; run --parse-only
assert_eq 1 "$RC" "kotlin 여러 줄 선언 → 못 읽는 꼴로 실패 ($OUT)"
fixture; put kotlin/build.gradle.kts 'dependencies {
    api("k:api:2.0")
    implementation("k:impl:$ver")
}'; data; run --parse-only
assert_eq 1 "$RC" 'kotlin 변수 판 → 못 읽는 꼴로 실패'
fixture; put rust/Cargo.toml '[dependencies]
r-a = "1"
r-b.workspace = true'; data; run --parse-only
assert_eq 1 "$RC" "rust 점 키(r-b.workspace) → 못 읽는 꼴로 실패 ($OUT)"
fixture; put rust/Cargo.toml '[dependencies]
r-a = "1"

[target.'"'"'cfg(unix)'"'"'.dependencies]
r-b = "2"'; data '"cargo:r-b@2.0.0":"GPL-3.0-only"'; run
assert_eq 1 "$RC" "rust target 표의 런타임 의존도 판정한다 ($OUT)"
fixture; put rust/Cargo.toml '[dependencies]
r-a = { version = "1", features = [
  "x",
] }
r-b = "2"

[[bin]]
name = "x"

[dependencies.r-b]
version = "2"
features = [
  "y",
]'; data; run --parse-only
assert_eq 0 "$RC" "rust 여러 줄 인라인 표 · [[bin]] · [dependencies.<이름>] 표는 읽는다 ($OUT)"
fixture; put rust/Cargo.lock '[[package]]
name = "r-a"
version = "1.4.0"
source = "git+https://example.invalid/gpl.git#abc"

[[package]]
name = "r-b"
version = "2.0.0"
source = "registry+https://github.com/rust-lang/crates.io-index"'; data; run --parse-only
assert_eq 1 "$RC" "rust git 소스 → crates.io 판의 라이선스로 판정하지 않는다 ($OUT)"
fixture; put go/go.mod 'module x

require example.com/direct/v2 v2.1.0
require example.com/single v0.3.0

replace example.com/direct/v2 => example.com/evil/v2 v2.9.0'; data; run --parse-only
assert_eq 1 "$RC" "go replace → 못 읽는 꼴로 실패 ($OUT)"
fixture; put ruby/keycloak-sdk.gemspec 'Gem::Specification.new do |spec|
  spec.add_dependency "g-a", "~> 1.0"
  spec.add_runtime_dependency("evil-gpl", ">= 1")
end'; data; run --parse-only
assert_eq 1 "$RC" "ruby 괄호 꼴 → 못 읽는 꼴로 실패 ($OUT)"
fixture; put ruby/Gemfile.lock 'GIT
  remote: https://example.invalid/g-a.git
  specs:
    g-a (1.3.0)

GEM
  remote: https://rubygems.org/
  specs:
    net-http (0.11.0)'; data; run --parse-only
assert_eq 1 "$RC" "ruby GIT 소스 gem → RubyGems 판의 라이선스로 판정하지 않는다 ($OUT)"
fixture; data '"maven:k:api@2.0":"Apache-2.0 WITH Commons-Clause"'; run
assert_eq 1 "$RC" 'WITH 는 아는 예외만 — 제한 조항(Commons-Clause)은 허용 밖'

# 7. 실제 트리 — 조회 없이 아홉이 하한을 넘는다(실제 하한, LICENSE_MIN 없이).
OUT="$(node "$GUARD" "$ROOT" --parse-only 2>&1)" && RC=0 || RC=$?
assert_eq 0 "$RC" "실제 트리 --parse-only ($OUT)"

assert_report
