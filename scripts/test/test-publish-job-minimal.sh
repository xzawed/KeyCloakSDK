#!/usr/bin/env sh
# **게시하는 잡은 빌드하지 않는다** — `id-token: write`(레지스트리 Trusted Publishing)를 쥔 잡에서 제3자 코드를 돌리지 않는다.
#
# 무엇을 지키는가: OIDC 토큰이 있는 잡에서 의존 · 빌드 도구 · 시험이 돌면 그 코드가 우리 이름으로 게시할 수 있다. 그래서
# python · ruby · node · rust 는 읽기 권한만 가진 `build` 잡이 파일을 만들고 게시 잡은 받아서 올리기만 한다.
#
# ⚠️ 대상은 손으로 적지 않는다 — 태그로 트리거되는 워크플로에서 `id-token: write` 를 가진 잡 전부다. 빌드와 게시를 못 나눈
# 레인만 아래 면제에 이유와 함께 적고, 면제가 더는 필요 없으면(그 잡이 깨끗하면) 운다.
# ⚠️ 못 보는 것: 액션(`uses:`) 안에서 도는 코드 — SHA 핀이 그 몫이다(check-ci-permissions).
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$DIR/../.."

# release(java) · kotlin: Maven · Gradle 플러그인이 빌드 · 서명 · 업로드를 한 명령으로 한다. dotnet: 서명할 어셈블리를 그 잡이
# 만든다(governance/rejected.md 의 게시 잡 분리 행). php: 미러 푸시라 컴파일이 없다 — 걸리는 명령이 없어 면제도 없다.
EXEMPT='release.yml kotlin-release.yml dotnet-release.yml'

# 제3자 코드를 들이거나 돌리는 명령. `composer require` 는 뺐다 — php 레인이 릴리스 노트에 그 글자를 찍는다(실행이 아니다).
BUILD_RE='pip3?[[:space:]]+install|python3?[[:space:]]+-m[[:space:]]+(pip|build|twine|pytest)|(^|[^[:alnum:]_-])(npm[[:space:]]+(ci|i|install|run|exec|test|pack|rebuild)|npx|yarn|pnpm|bundle|rake|rspec|rubocop|gem[[:space:]]+(build|install)|cargo[[:space:]]+(build|test|check|clippy|run|install|doc|bench)|mvnw?|gradlew?|dotnet[[:space:]]+(build|test|pack|restore)|composer[[:space:]]+(install|update))([^[:alnum:]_-]|$)|bundler-cache:[[:space:]]*["'"'"']?true'

# 주석과 단계 이름(`name:` — 명령이 아니다)을 걷고 줄 이음을 잇는다.
_nc() {
  sed 's/^[[:space:]]*#.*$//; s/[[:space:]]#.*$//; s/^\([[:space:]]*\(- \)\{0,1\}\)name:.*$/\1/' "$1" | awk '
    { cur = $0; if (carry != "") { cur = carry " " cur; carry = "" }
      if (cur ~ /\\[[:space:]]*$/) { sub(/\\[[:space:]]*$/, "", cur); carry = cur; next }
      print cur }
    END { if (carry != "") print carry }'
}
# `id-token: write` 를 가진 잡마다 「잡 이름 <TAB> 줄」 을 낸다.
_oidc_jobs() { # <파일>
  _nc "$1" | awk '
    function flush() { if (tok) printf "%s", buf; buf = ""; tok = 0 }
    /^jobs:[[:space:]]*$/ { injobs = 1; next }
    !injobs { next }
    /^  [A-Za-z0-9_-]+:[[:space:]]*$/ { flush(); job = $1; sub(/:$/, "", job); buf = job "\t\n"; next }
    { buf = buf job "\t" $0 "\n"; if ($0 ~ /id-token:[[:space:]]*["\047]?write/) tok = 1 }
    END { flush() }'
}
_job_findings() { # <파일> → 위반 한 줄에 하나
  _oidc_jobs "$1" | while IFS="$(printf '\t')" read -r job line; do
    if printf '%s\n' "$line" | grep -qE -- "$BUILD_RE"; then
      echo "$(basename "$1"): 잡 \`$job\` 이 id-token 을 쥔 채 빌드 · 설치한다 — $(printf '%s' "$line" | sed 's/^[[:space:]]*//')"
    fi
    if printf '%s\n' "$line" | grep -qE 'cargo[[:space:]]+(publish|package)' && ! printf '%s\n' "$line" | grep -qE -- '--no-verify([[:space:]]|$)'; then
      echo "$(basename "$1"): 잡 \`$job\` 의 cargo 가 \`--no-verify\` 없이 검증 빌드를 한다 — 의존의 build.rs 가 게시 토큰 곁에서 돈다"
    fi
  done
}
_findings() { # <워크플로 디렉터리> <면제 목록>
  n=0
  for f in "$1"/*.yml "$1"/*.yaml; do
    [ -f "$f" ] || continue
    _nc "$f" | grep -qE '^[[:space:]]+tags:' || continue
    [ -n "$(_oidc_jobs "$f")" ] || continue
    n=$((n + 1)); b="$(basename "$f")"; got="$(_job_findings "$f")"
    case " $2 " in
      *" $b "*) [ -n "$got" ] || echo "$b: 면제가 낡았다 — 이 레인의 게시 잡은 빌드하지 않는다. EXEMPT 에서 뺀다" ;;
      *) [ -z "$got" ] || printf '%s\n' "$got" ;;
    esac
  done
  [ "$n" -ge 1 ] || echo "id-token 을 쥔 릴리스 잡을 하나도 못 찾았다 — 파생이 깨졌다"
}

assert_eq "" "$(_findings "$ROOT/.github/workflows" "$EXEMPT")" "게시 잡이 제3자 코드를 돌린다"
# 면제가 파일 이름을 잘못 적으면 조용히 아무것도 면제하지 않는다 — 실재하는 파일이어야 한다.
for e in $EXEMPT; do assert_ok test -f "$ROOT/.github/workflows/$e"; done
# 나눈 네 레인의 게시 잡은 build 잡을 기다리고 그 파일을 받는다.
for l in python ruby node rust; do
  j="$(_oidc_jobs "$ROOT/.github/workflows/$l-release.yml")"
  assert_eq "1" "$(printf '%s\n' "$j" | grep -cE 'needs:.*[[ ,]build[],]')" "$l: 게시 잡이 build 잡을 기다려야 한다"
  assert_eq "1" "$(printf '%s\n' "$j" | grep -cF 'uses: actions/download-artifact@')" "$l: 게시 잡이 build 잡의 파일을 받아야 한다"
done
# 체크아웃이 없으면 저장소의 스크립트로 빌드를 되돌려 들일 수도 없다(BUILD_RE 는 이름 있는 도구만 본다). rust 는 다시 싸야 해 예외다.
for l in python ruby node; do
  assert_eq "0" "$(_oidc_jobs "$ROOT/.github/workflows/$l-release.yml" | grep -cF 'uses: actions/checkout@' || true)" "$l: 게시 잡은 체크아웃하지 않는다"
done
# rust 는 다시 싸므로 받은 파일과 같은지 재고, 다르면 멈춘다.
assert_eq "1" "$(_oidc_jobs "$ROOT/.github/workflows/rust-release.yml" | grep -cF 'if [ -z "$want" ] || [ "$want" != "$have" ]; then')" "rust: 검증한 .crate 와 대조해야 한다"

# ── 대조군 — 같은 판정기에 합성 워크플로를 먹인다 ──
F="$(mktemp -d)"; trap 'rm -rf "$F"' EXIT
wf() { # <게시 잡의 run 줄> [build 잡의 run 줄]
  printf '%s\n' 'on:' '  push:' "    tags: ['x-v*']" 'jobs:' '  build:' '    permissions:' '      contents: read' '    steps:' \
    "      - run: ${2:-npm ci}" '  release: # 게시' '    permissions:' '      id-token: write # OIDC' '    steps:' "      - run: $1" > "$F/x-release.yml"
}
wf 'npm publish ./x.tgz --provenance --ignore-scripts'
assert_eq "" "$(_findings "$F" "")" "[대조군] 받아서 올리기만 하는 잡을 위반으로 본다(build 잡의 npm ci 는 괜찮다)"
for bad in 'npm install -g npm@latest' 'npm ci' 'npx tsc' 'python -m pip install build' 'python -m build' 'bundle exec rspec' \
  'gem build x.gemspec' 'cargo build --locked && cargo test --locked' 'mvn -B deploy' './gradlew publish' 'dotnet pack' 'echo a && npm run build'; do
  wf "$bad"
  assert_contains "$(_findings "$F" "")" "빌드 · 설치한다" "[음성대조] 게시 잡의 「$bad」 를 못 잡는다"
done
wf 'x'; printf '%s\n' '        with:' '          bundler-cache: true' >> "$F/x-release.yml"
assert_contains "$(_findings "$F" "")" "빌드 · 설치한다" "[음성대조] bundler-cache: true 를 못 잡는다"
for bad in 'cargo publish --locked' 'cargo package --locked'; do
  wf "$bad"; assert_contains "$(_findings "$F" "")" "검증 빌드를 한다" "[음성대조] 「$bad」 를 못 잡는다"
done
wf 'cargo publish --locked --no-verify'
assert_eq "" "$(_findings "$F" "")" "[대조군] --no-verify 를 붙인 cargo publish 를 위반으로 본다"
wf 'gem push x.gem'
assert_contains "$(_findings "$F" "x-release.yml")" "면제가 낡았다" "[음성대조] 필요 없어진 면제를 못 잡는다"
rm "$F/x-release.yml"
assert_contains "$(_findings "$F" "")" "하나도 못 찾았다" "[음성대조] 대상이 0 이면 울어야 한다"

assert_report
