#!/usr/bin/env sh
# check-dependabot-ignores.mjs 의 자가테스트 — 실제 파일을 임시 루트에 복사해 사실을 하나씩 움직인다.
#
# 검사 대상은 「지금 ignore 가 맞는가」가 아니라 **사실이 움직였을 때 이 가드가 빨개지는가**다. ignore 가 막는 것은
# 오지 않는 PR 이라, 가드가 조용하면 아무것도 빨개지지 않는다(등록부 dependabot-ignore-joins).
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$(cd "$DIR/../.." && pwd)"
GUARD="$ROOT/scripts/check-dependabot-ignores.mjs"
FILES='.github/dependabot.yml .github/workflows/ruby-ci.yml node/package.json node/src/connect-pool.ts dotnet/Directory.Build.props ruby/keycloak-sdk.gemspec ruby/Gemfile rust/Cargo.toml rust/src/lib.rs rust/tests/integration_test.rs harness/docker-compose.yml harness/install/compose.install.yml'
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT

fresh() { # 임시 루트를 실제 파일로 다시 채운다
  rm -rf "$T" && mkdir -p "$T"
  for f in $FILES; do mkdir -p "$T/$(dirname "$f")" && cp "$ROOT/$f" "$T/$f"; done
}
guard() { # → OUT · RC
  OUT="$(node "$GUARD" "$T" 2>&1)" && RC=0 || RC=$?
}
edit() { # <파일> <sed 식> — 식이 아무것도 바꾸지 못하면 즉시 죽는다(빠진 변이는 공허한 통과다)
  _before="$(cksum < "$T/$1")"
  sed -i "$2" "$T/$1"
  if [ "$(cksum < "$T/$1")" = "$_before" ]; then
    printf 'FATAL: 변이가 %s 에 착지하지 않았다: %s\n' "$1" "$2" >&2
    exit 1
  fi
}

# ── 1. 실제 트리는 초록이고, 공허하지 않다 ─────────────────────────────────────
fresh; guard
assert_eq 0 "$RC" "실제 트리 → exit 0 ($OUT)"
assert_contains "$OUT" '조인 8건' '조인 여덟을 실제로 잰다(공허한 초록이 아니다)'

# ── 2. node — engines 하한과 @types/node 메이저가 갈리면 빨갛다(어느 쪽이 움직이든) ─────
fresh; edit node/package.json 's|"node": ">=22"|"node": ">=24"|'; guard
assert_eq 1 "$RC" 'engines 하한만 오르면 exit 1'
assert_contains "$OUT" 'npm /node @types/node' '@types/node 항목을 이름으로 말한다'
fresh; edit node/package.json 's|"@types/node": "^22"|"@types/node": "^24"|'; guard
assert_eq 1 "$RC" '@types/node 만 오르면 exit 1'
# undici — 하한과 @types/node 를 함께 24 로 올리면 아직 맞고(Node 24 내장 fetch 도 undici 8 Agent 를 거절), 26 이면 해제 조건이다.
fresh; edit node/package.json 's|"node": ">=22"|"node": ">=24"|'; edit node/package.json 's|"@types/node": "^22"|"@types/node": "^24"|'; guard
assert_eq 0 "$RC" "하한 24 + @types/node ^24 → undici ignore 는 아직 맞다 ($OUT)"
fresh; edit node/package.json 's|"node": ">=22"|"node": ">=26"|'; edit node/package.json 's|"@types/node": "^22"|"@types/node": "^26"|'; guard
assert_eq 1 "$RC" '하한 26 → exit 1'
assert_contains "$OUT" 'npm /node undici' 'undici 항목을 이름으로 말한다'
fresh; edit node/package.json 's|"undici": "^7"|"undici": "^8"|'; guard
assert_eq 1 "$RC" '의존을 손으로 ^8 로 옮기면 exit 1(ignore 의 이유가 사라졌다)'
assert_contains "$OUT" 'npm /node undici' 'undici 항목을 이름으로 말한다(^8)'
fresh; edit node/package.json 's|"undici": "^7"|"undici": "^7 \|\| ^8"|'; guard
assert_eq 1 "$RC" '범위가 8 을 함께 들이면(^7 || ^8) exit 1 — 첫 정수만 읽으면 초록이었다(Grok 레그)'
assert_contains "$OUT" 'npm /node undici' 'undici 항목을 이름으로 말한다(^7 || ^8)'
fresh; edit node/src/connect-pool.ts "s|^import { Agent, EnvHttpProxyAgent } from 'undici'|import { Agent, EnvHttpProxyAgent, fetch } from 'undici'|"; guard
assert_eq 1 "$RC" 'undici 자신의 fetch 를 가져오면 exit 1 — ignore 의 이유(내장 fetch)가 바뀌었다'
assert_contains "$OUT" 'connect-pool.ts' 'connect-pool.ts 를 말한다'
# 다른 모듈이 undici 를 직접 쓰면 빨갛다 — connect-pool.ts 만 보던 판은 초록이었다(Cursor Bugbot, #1528).
fresh; mkdir -p "$T/node/src/admin"; printf "import { fetch } from 'undici'\nexport const f = fetch\n" > "$T/node/src/auth.ts"; guard
assert_eq 1 "$RC" 'auth.ts 가 undici 의 fetch 를 가져오면 exit 1'
assert_contains "$OUT" 'node/src/auth.ts' 'auth.ts 를 말한다'
fresh; mkdir -p "$T/node/src/admin"; printf "export async function f() {\n  const { fetch } = await import(\"undici\")\n  return fetch\n}\n" > "$T/node/src/admin/http.ts"; guard
assert_eq 1 "$RC" '하위 디렉터리의 동적 import("undici") 도 exit 1'
assert_contains "$OUT" 'node/src/admin/http.ts' 'admin/http.ts 를 말한다'
# .tsx 도 본다 · 문자열 속 "/*" 가 그 사이 코드를 숨기지 못한다(Grok 레그 — 둘 다 초록이었다).
fresh; printf "import { fetch } from 'undici'\nexport const f = fetch\n" > "$T/node/src/view.tsx"; guard
assert_eq 1 "$RC" '.tsx 의 undici import 도 exit 1'
assert_contains "$OUT" 'node/src/view.tsx' 'view.tsx 를 말한다'
fresh; printf "const a = \"/*\"\nimport { fetch } from 'undici'\nconst b = \"*/\"\n" > "$T/node/src/trick.ts"; guard
assert_eq 1 "$RC" '문자열 속 "/*" ... "*/" 사이의 import 도 exit 1'
assert_contains "$OUT" 'node/src/trick.ts' 'trick.ts 를 말한다'
# 주석과 같은 줄의 import 도 숨지 못한다(Cursor Bugbot — 주석 줄을 건너뛰던 판은 초록이었다).
fresh; printf "/* x */ import { fetch } from 'undici'\n" > "$T/node/src/c1.ts"; guard
assert_eq 1 "$RC" '/* x */ 로 시작하는 줄의 import 도 exit 1'
fresh; printf "/*\n x\n*/ import { fetch } from 'undici'\n" > "$T/node/src/c2.ts"; guard
assert_eq 1 "$RC" '*/ 로 시작하는 줄의 import 도 exit 1'
# 규칙은 주석을 해석하지 않는다 — 따옴표 'undici' 는 주석에서도 빨강, 백틱 낱말은 초록(대조군).
fresh; printf "// from 'undici'\nexport const x = 1\n" > "$T/node/src/notes.ts"; guard
assert_eq 1 "$RC" "주석 속 따옴표 'undici' 도 exit 1(안전 쪽)"
fresh; printf "/**\n * the \`undici\` package docs\n */\nexport const x = 1\n" > "$T/node/src/notes.ts"; guard
assert_eq 0 "$RC" "주석 속 백틱 낱말은 초록 ($OUT)"
# 허용 import 에 꼬리 주석이 붙어도 Agent 하나다(Cursor Bugbot).
fresh; edit node/src/connect-pool.ts "s|^import { Agent, EnvHttpProxyAgent } from 'undici'\$|import { Agent, EnvHttpProxyAgent } from 'undici' // dispatcher only|"; guard
assert_eq 0 "$RC" "꼬리 주석이 붙은 Agent import 는 초록 ($OUT)"
# 빈 목록은 「어긋난 자리 없음」이 아니다 — connect-pool.ts 가 없으면 모른다(exit 2).
fresh; rm "$T/node/src/connect-pool.ts"; guard
assert_eq 2 "$RC" 'connect-pool.ts 가 없으면 exit 2(공허한 초록 금지)'

# ── 3. dotnet — net8.0 이 빠지면 DI.Abstractions ignore 의 해제 조건 충족 ───────────────────────
fresh; edit dotnet/Directory.Build.props 's|net8.0;net10.0|net10.0|'; guard
assert_eq 1 "$RC" 'net8.0 제거 → exit 1'
assert_contains "$OUT" 'DependencyInjection.Abstractions' 'DI.Abstractions 를 말한다'

# ── 4. ruby — 하한 3.3 + 매트릭스에서 3.2 제거가 **둘 다** 일 때만 해제 ────────────────
fresh; edit ruby/keycloak-sdk.gemspec 's|">= 3.2"|">= 3.3"|'; guard
assert_eq 0 "$RC" '하한만 3.3 이고 매트릭스에 3.2 가 남으면 아직 맞다'
edit .github/workflows/ruby-ci.yml "s|'3.2', ||g"; guard
assert_eq 1 "$RC" '하한 3.3 + 매트릭스 3.2 없음 → exit 1'
assert_contains "$OUT" 'bundler /ruby parallel' 'parallel 을 말한다'
assert_contains "$OUT" 'bundler /ruby simplecov' 'simplecov 를 말한다'
fresh; edit ruby/Gemfile '/gem "parallel"/d'; guard
assert_eq 1 "$RC" 'Gemfile 의 parallel 상한이 사라지면 exit 1(ignore 는 그 거울)'
fresh; edit ruby/Gemfile 's|gem "parallel", "< 2"|gem "parallel", "< 3"|'; guard
assert_eq 1 "$RC" 'parallel 상한이 < 2 가 아니면 exit 1(Grok 레그 — 아무 < N 이나 통과했다)'
fresh; edit ruby/Gemfile 's|"< 1.3"|"< 1.4"|'; guard
assert_eq 1 "$RC" 'simplecov 상한이 ignore 경계(1.3)와 갈리면 exit 1'

# ── 5. rust — 크레이트 라인과 서버 핀 셋 중 하나라도 갈리면 빨갛다 ────────────────────
fresh; edit rust/Cargo.toml 's|"~26.6.2"|"~26.7.0"|'; guard
assert_eq 1 "$RC" '크레이트만 26.7 → exit 1'
assert_contains "$OUT" 'cargo /rust keycloak' 'keycloak 항목을 말한다'
fresh; edit rust/tests/integration_test.rs 's|"quay.io/keycloak/keycloak", "26.6"|"quay.io/keycloak/keycloak", "26.7"|'; guard
assert_eq 1 "$RC" 'rust 통합 이미지만 26.7 → exit 1'
fresh; edit harness/install/compose.install.yml 's|keycloak/keycloak:26.6|keycloak/keycloak:26.7|'; guard
assert_eq 1 "$RC" '하네스 설치 이미지만 26.7 → exit 1'

# jsonwebtoken · rsa — rust 2.0 까지의 유예다. 2.0 이 오거나 전제(재노출한 Jwk · 두 핀)가 움직이면 빨갛다.
fresh; edit rust/Cargo.toml 's|^version = "1\.[0-9.]*"|version = "2.0.0"|'; guard
assert_eq 1 "$RC" '크레이트 2.0 → exit 1(유예의 끝)'
assert_contains "$OUT" 'cargo /rust jsonwebtoken' 'jsonwebtoken 항목을 말한다'
fresh; edit rust/Cargo.toml 's|^jsonwebtoken = { version = "11\.[0-9.]*"|jsonwebtoken = { version = "12.0.0"|'; guard
assert_eq 1 "$RC" 'jsonwebtoken 을 12 로 옮기면 exit 1'
assert_contains "$OUT" 'cargo /rust jsonwebtoken' 'jsonwebtoken 항목을 말한다(12)'
assert_contains "$OUT" 'cargo /rust rsa' 'rsa 의 유예도 함께 끝난다'
fresh; edit rust/src/lib.rs '/^pub use jsonwebtoken::jwk::Jwk;/d'; guard
assert_eq 1 "$RC" 'Jwk 재노출이 사라지면 exit 1(ignore 의 이유가 없다)'
assert_contains "$OUT" 'cargo /rust jsonwebtoken' 'jsonwebtoken 항목을 말한다(재노출)'
fresh; edit rust/Cargo.toml 's|^rsa = "0\.9[0-9.]*"|rsa = "0.10"|'; guard
assert_eq 1 "$RC" 'rsa 만 0.10 으로 옮기면 exit 1'
assert_contains "$OUT" 'cargo /rust rsa' 'rsa 항목을 말한다'
fresh; edit rust/Cargo.toml 's|^version = "1\.[0-9.]*"|version = "1.99.0"|'; edit rust/Cargo.toml 's|^jsonwebtoken = { version = "11\.[0-9.]*"|jsonwebtoken = { version = "11.99.0"|'; edit rust/Cargo.toml 's|^rsa = "0\.9[0-9.]*"|rsa = "0.9.99"|'; guard
assert_eq 0 "$RC" "1.x · 11.x · 0.9.x 안의 상향은 초록 ($OUT)"
fresh; printf '\n[target."cfg(unix)".dependencies.jsonwebtoken]\nversion = "12"\n' >> "$T/rust/Cargo.toml"; guard
assert_eq 2 "$RC" '같은 크레이트의 선언이 둘이면 exit 2(첫 줄만 읽고 초록이 되지 않는다)'

# ── 6. 표와 dependabot.yml 의 짝 — 새 ignore · 사라진 ignore · 넓어진 ignore ───────────
fresh; edit .github/dependabot.yml "/dependency-name: 'simplecov'/i\\      - dependency-name: 'rake'"; guard
assert_eq 1 "$RC" '분류되지 않은 새 ignore → exit 1'
assert_contains "$OUT" 'bundler /ruby rake — 분류되지 않은' '새 ignore 를 이름으로 말한다'
fresh; edit .github/dependabot.yml "/dependency-name: 'pypa\\/gh-action-pypi-publish'/d"; guard
assert_eq 1 "$RC" '표의 행만 남으면 exit 1'
assert_contains "$OUT" '표에는 있는데' '남은 표 행을 말한다'
fresh; edit .github/dependabot.yml "s|update-types: \\['version-update:semver-major'\\]|update-types: ['version-update:semver-minor', 'version-update:semver-major']|"; guard
assert_eq 1 "$RC" 'ignore 를 넓히면(모양 변경) exit 1'
assert_contains "$OUT" '모양이 바뀌었다' '모양 변경을 말한다'
# Grok 레그 실측 — 따옴표 없는 둘째 원소를 버리면 넓어진 ignore 가 예전 모양으로 읽혀 초록이었다.
fresh; edit .github/dependabot.yml "s|update-types: \\['version-update:semver-major'\\]|update-types: ['version-update:semver-major', version-update:semver-minor]|"; guard
assert_eq 1 "$RC" '따옴표 없는 원소로 넓혀도 exit 1'
# 블록 꼴 목록도 같은 모양으로 읽는다(빨강이 아니다).
fresh; edit .github/dependabot.yml "s|^\\( *\\)versions: \\['>= 1.3'\\]|\\1versions:\\n\\1  - '>= 1.3'|"; guard
assert_eq 0 "$RC" "블록 꼴 versions 목록은 흐름 꼴과 같은 모양 ($OUT)"
# Grok 레그 2회차 실측 — `ignore:` 와 같은 열에서 시작하는 목록(유효한 YAML)의 항목이 통째로 빠진 채 초록이었다.
fresh; edit .github/dependabot.yml "/package-ecosystem: pip/,/groups:/s|^\\(    groups:\\)|    ignore:\\n    - dependency-name: 'lodash'\\n\\1|"; guard
assert_eq 1 "$RC" '키와 같은 열의 목록 항목도 ignore 다 → 분류되지 않음 exit 1'
assert_contains "$OUT" 'pip /python lodash' '그 항목을 이름으로 말한다'

# ── 7. 모르면 exit 2 — 「모른다」를 「참」으로 넘기지 않는다 ───────────────────────────
fresh; rm "$T/node/package.json"; guard
assert_eq 2 "$RC" '사실 파일이 없으면 exit 2'
fresh; edit .github/dependabot.yml '/dependency-name: .simplecov./a\        allow-everything: true'; guard
assert_eq 2 "$RC" 'ignore 항목의 모르는 키 → exit 2'
# Grok 레그 실측 — 같은 줄의 흐름 꼴 ignore 는 건너뛰어져 표 밖 ignore 가 초록이었다.
fresh; edit .github/dependabot.yml "/package-ecosystem: pip/,/groups:/s|^\\(    groups:\\)|    ignore: [{dependency-name: 'requests'}]\\n\\1|"; guard
assert_eq 2 "$RC" '흐름 꼴 ignore → exit 2(읽지 않은 채 넘기지 않는다)'
fresh; edit .github/dependabot.yml "s|versions: \\['>= 1.3'\\]|versions: '>= 1.3'|"; guard
assert_eq 2 "$RC" '목록이 아닌 versions 값 → exit 2'
# Grok 레그 2회차 — 빈 목록은 키가 없는 것과 같은 「(전부)」로 읽혀 모양 변경이 안 보였다.
fresh; edit .github/dependabot.yml "s|^\\( *\\)- dependency-name: 'pypa/gh-action-pypi-publish'|&\\n\\1  update-types: []|"; guard
assert_eq 2 "$RC" '빈 update-types 목록 → exit 2'
fresh; edit .github/dependabot.yml "/package-ecosystem: pip/,/groups:/s|^\\(    groups:\\)|    allow:\\n      - dependency-name: 'requests'\\n\\1|"; guard
assert_eq 2 "$RC" 'ignore 밖의 dependency-name(allow) → exit 2(가드에 가르칠 때까지)'
# Grok 레그 3회차 실측 — 콜론 앞 공백(유효한 YAML)이 키 정규식을 비켜 rc 0 이었다. 출현 수 대조가 부류를 닫는다.
fresh; edit .github/dependabot.yml "/package-ecosystem: pip/,/groups:/s|^\\(    groups:\\)|    ignore :\\n      - dependency-name : 'requests'\\n\\1|"; guard
assert_eq 2 "$RC" '콜론 앞 공백 꼴 ignore → exit 2'
assert_contains "$OUT" '항목만 읽었다' '못 읽은 출현을 말한다'
# Grok 레그 4회차 — 중복 키는 마지막 값이 이긴다. 이어 붙여 읽으면 넓어진(또는 좁아진) 모양이 예전과 같아 보였다.
fresh; edit .github/dependabot.yml "s|^\\( *\\)versions: \\['>= 1.3'\\]|&\\n\\1versions: ['>= 9']|"; guard
assert_eq 2 "$RC" '한 항목의 중복 키 → exit 2'
fresh; edit .github/dependabot.yml "s|^\\( *\\)- dependency-name: 'simplecov'|    ignore:\\n&|"; guard
assert_eq 2 "$RC" '한 생태계의 ignore: 둘 → exit 2'
fresh; edit .github/dependabot.yml '/^ *ignore:/d;/^ *- dependency-name:/d;/^ *update-types:/d;/^ *versions:/d;/^ *\[.version-update/d'; guard
assert_eq 2 "$RC" 'ignore 를 하나도 못 읽으면 exit 2(공허한 초록 금지)'
fresh; edit ruby/keycloak-sdk.gemspec 's|required_ruby_version = ">= 3.2"|required_ruby_version = "~> 3.2"|'; guard
assert_eq 2 "$RC" '하한을 >= X.Y 꼴로 못 읽으면 exit 2'

# ── --langs — 언어 디렉터리마다 생태계 블록이 있는가(판정은 test-lang-universe.sh 가 트리와 대조) ──
langs() { OUT="$(node "$GUARD" --langs "$T" 2>&1)" && RC=0 || RC=$?; }
fresh; langs
assert_eq 0 "$RC" '--langs 는 exit 0'
assert_contains "$OUT" 'covered dotnet' '생태계 블록의 최상위 디렉터리를 언어로 낸다'
assert_not_contains "$OUT" 'covered /' '루트(github-actions)는 언어가 아니다'
fresh; edit .github/dependabot.yml 's|^\( *\)directory: /dotnet *$|\1directories: [/dotnet]|'; langs
assert_eq 2 "$RC" 'directories: 는 언어로 펴지 못한다 → exit 2'
fresh; edit .github/dependabot.yml 's|^\( *\)directory: /dotnet *$|\1directory: /dotnet/src|'; langs
assert_eq 0 "$RC" '깊은 경로(언어 안의 하위 모듈)는 읽는다'
assert_not_contains "$OUT" 'covered dotnet' '깊은 경로 블록만으로는 그 언어를 덮지 않는다(최상위 블록이 있어야 한다)'
assert_contains "$OUT" 'covered python' '깊은 경로 옆의 다른 블록은 그대로다'
fresh; edit .github/dependabot.yml 's|^\( *\)directory: /dotnet *$|\1directory: /dotnet/../x|'; langs
assert_eq 2 "$RC" '.. 이 든 경로는 못 읽는다 → exit 2'
fresh; edit .github/dependabot.yml '/^ *directory: \/dotnet *$/d'; langs
assert_eq 2 "$RC" 'directory: 없는 생태계 블록 → exit 2'
# Grok 레그 — 셋 다 수정 전 exit 0 으로 틀린 집합을 냈다.
fresh; edit .github/dependabot.yml 's|^\( *\)directory: /dotnet *$|\1directory: /python\n\1directory: /dotnet|'; langs
assert_eq 2 "$RC" '한 블록의 directory: 둘(YAML 은 마지막 값) → exit 2'
fresh; printf '  - {package-ecosystem: npm, directory: /zz}\n' >> "$T/.github/dependabot.yml"; langs
assert_eq 2 "$RC" '못 읽는 꼴(흐름 맵)의 블록 → exit 2(package-ecosystem 출현 수 대조)'
fresh; edit .github/dependabot.yml 's|^\( *\)directory: /dotnet *$|&\n\1open-pull-requests-limit: 0|'; langs
assert_eq 0 "$RC" 'open-pull-requests-limit: 0 은 읽는다'
assert_not_contains "$OUT" 'covered dotnet' '버전 갱신을 끈 블록은 그 언어를 덮지 않는다'
assert_contains "$OUT" 'covered python' '다른 블록은 그대로다'

assert_report
