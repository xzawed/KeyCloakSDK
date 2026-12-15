#!/usr/bin/env sh
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
CFG="$DIR/../repo-config.mjs"
ROOT="$(cd "$DIR/../.." && pwd)"

# 네트워크·gh 없이 도는 테스트다. 검사 대상은 "GitHub 설정이 맞는가"가 아니라
# **대조기가 거짓 신호를 내지 않는가**다 — 의미 없는 차이(서버 생성 필드·배열 순서)로
# 드리프트를 외치면 아무도 안 보게 되고, 진짜 차이를 놓치면 있으나 마나다.

# 모듈 경로도 argv로 넘긴다(MSYS는 인자만 변환한다 — `-e` 문자열에 박은 경로는
# node가 D:\d\Source\...로 오해해 ERR_MODULE_NOT_FOUND가 난다). 그 실패는 조용하지
# 않아야 한다: 예전 판은 로드 실패 시 양쪽이 빈 문자열이 되어 비교가 **공허하게
# 통과**했다 — 그래서 아래 run_canonical은 출력이 비면 즉시 죽는다.
# ⚠️ 모듈 경로를 **인자로 넘기면 안 된다**. `node -e '<code>' <path>`에서 그 인자는
# process.argv[1]이 되고, repo-config.mjs의 진입점 가드가 바로 그 값과 자기 경로를
# 비교하므로 "직접 실행"으로 오인해 main()이 돌아버린다(= import만 하려던 테스트가
# 네트워크를 때리고 canonical 대신 check 출력을 뱉는다 — 실제로 그렇게 깨졌다).
# scripts/로 cd한 뒤 cwd 상대 지정자로 import하면 인자도, MSYS 경로 변환 문제도 없다.
run_canonical() { # <json> -> canonical json
  out="$(cd "$DIR/.." && printf '%s' "$1" | node -e '
    import("./repo-config.mjs").then(({ canonical }) => {
      let s = ""
      process.stdin.on("data", (d) => (s += d)).on("end", () => {
        process.stdout.write(JSON.stringify(canonical(JSON.parse(s))))
      })
    })')"
  if [ -z "$out" ]; then
    printf 'FATAL: canonical()이 빈 출력을 냈다 — 모듈 로드 실패로 테스트가 공허해진다\n' >&2
    exit 1
  fi
  printf '%s' "$out"
}

# ── 1. 서버 생성 필드는 무시돼야 한다 ────────────────────────────────────────
# GitHub 응답에는 id/created_at/_links가 붙는다. 이것들 때문에 매번 드리프트가
# 뜨면 대조기는 즉시 무용지물이 된다.
A='{"name":"P","rules":[{"type":"deletion"}]}'
B='{"id":123,"node_id":"x","created_at":"2026-01-01","updated_at":"2026-01-02","source":"o/r","source_type":"Repository","current_user_can_bypass":"never","_links":{"self":{"href":"h"}},"name":"P","rules":[{"type":"deletion"}]}'
assert_eq "$(run_canonical "$A")" "$(run_canonical "$B")" '서버 생성 필드는 대조에서 제외'

# ── 2. 배열 순서 차이는 같은 설정으로 봐야 한다 ──────────────────────────────
C='{"rules":[{"type":"deletion"},{"type":"non_fast_forward"}],"m":["merge","squash","rebase"]}'
D='{"m":["rebase","merge","squash"],"rules":[{"type":"non_fast_forward"},{"type":"deletion"}]}'
assert_eq "$(run_canonical "$C")" "$(run_canonical "$D")" '배열 순서 차이는 드리프트가 아니다'

# ── 3. 진짜 의미 차이는 반드시 잡혀야 한다(침묵 금지) ────────────────────────
E='{"rules":[{"type":"required_status_checks","parameters":{"required_status_checks":[{"context":"doc-facts"}]}}]}'
F='{"rules":[{"type":"required_status_checks","parameters":{"required_status_checks":[{"context":"doc-facts"},{"context":"shell-exec-bits"}]}}]}'
if [ "$(run_canonical "$E")" = "$(run_canonical "$F")" ]; then
  assert_eq "달라야 함" "같음" '필수 체크가 하나 빠지면 드리프트로 잡힌다'
else
  assert_eq 1 1 '필수 체크가 하나 빠지면 드리프트로 잡힌다'
fi
G='{"rules":[{"type":"required_status_checks","parameters":{"required_status_checks":[{"context":"doc-facts","integration_id":15368}]}}]}'
if [ "$(run_canonical "$E")" = "$(run_canonical "$G")" ]; then
  assert_eq "달라야 함" "같음" 'integration_id 유무는 드리프트로 잡힌다'
else
  assert_eq 1 1 'integration_id 유무는 드리프트로 잡힌다'
fi

# ── 4. 인증/권한 실패는 드리프트(1)가 아니라 2로 끝나야 한다 ─────────────────
# 토큰이 없어서 못 읽은 것을 "설정이 어긋났다"로 보고하면 CI가 거짓말을 하게 된다.
set +e
node "$CFG" check --repo xzawed/definitely-not-a-real-repo-000 >/dev/null 2>&1
rc=$?
set -e
assert_eq 2 "$rc" '접근 불가 저장소는 exit 2(드리프트 1과 구분)'

# ── 5. 커밋된 정의는 유효한 JSON이고 필수 규칙을 담고 있어야 한다 ────────────
DEF="$ROOT/.github/rulesets/main.json"
# 경로는 반드시 argv로 넘긴다 — MSYS는 인자로 온 경로만 Windows 형식으로 변환하고,
# `-e` 스크립트 문자열 안에 박은 경로는 그대로 둬서 node가 D:\d\Source\...로 오해한다.
assert_ok node -e "JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'))" "$DEF"
HAS="$(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  process.stdout.write(r.rules.map(x=>x.type).sort().join(','));
" "$DEF")"
assert_contains "$HAS" 'required_status_checks' '정의에 required_status_checks 규칙이 있다'
assert_contains "$HAS" 'pull_request' '정의에 pull_request 규칙이 있다'

# ── 6. required로 지정한 컨텍스트는 경로필터 없는 워크플로에서 와야 한다 ─────
# 이게 이 저장소에서 가장 비싼 실수다: 워크플로 레벨 `paths:` 필터가 걸린 잡을
# required로 지정하면 그 경로를 건드리지 않는 PR에서 체크가 **생성되지 않아**
# Pending으로 남고 머지가 영구 차단된다(GitHub 공식 문서). 정의에 적힌 컨텍스트가
# 실제로 무필터 워크플로의 잡인지 기계로 확인한다.
for ctx in $(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  const rule=r.rules.find(x=>x.type==='required_status_checks');
  process.stdout.write(rule.parameters.required_status_checks.map(c=>c.context).join(' '));
" "$DEF"); do
  OWNER="$(grep -rlE "^  $ctx:" "$ROOT/.github/workflows/" || true)"
  assert_contains "$OWNER" '.yml' "required 컨텍스트 '$ctx'를 정의한 워크플로가 존재"
  # 그 워크플로에 paths: 필터가 없어야 한다.
  if grep -qE "^\s+paths:" "$OWNER"; then
    assert_eq "무필터" "paths 있음" "required 컨텍스트 '$ctx'의 워크플로에 경로필터가 없다 ($OWNER)"
  else
    assert_eq 1 1 "required 컨텍스트 '$ctx'의 워크플로에 경로필터가 없다"
  fi
done

# ── 7. 태그 커팅 App은 `tags-create.json`에만 있어야 한다 ────────────────────
# DEPLOY.md §2-F와 CONTRIBUTING.md가 이것을 ⚠️로 세 번 선언하는데(“Never add it to
# tags-create-go.json” · “Never add it to tags-immutable.json” · “and to nothing else”)
# **아무도 기계로 보지 않았다**(실측: `grep -rn Integration scripts/ .github/workflows/`
# → 룰셋 관련 히트 0). PR #203 이전에는 세 파일이 동일해 지킬 것이 없었지만, App이
# 실재하는 지금은 이게 두 가지의 유일한 서버측 집행 지점이다:
#   - `tags-create-go.json`에 App이 들어가면 "Go는 사람이 릴리스한다"가 워크플로 파일 안의
#     약속으로 격하된다(그 파일은 머지 한 번으로 다시 쓸 수 있다). go는 sum.golang.org가
#     append-only라 회수 시도가 원래 실수보다 나쁜 유일한 레지스트리다.
#   - `tags-immutable.json`에 들어가면 App이 릴리스 태그를 옮기거나 지울 수 있다.
# 커밋된 JSON이 SSOT다 — 산문을 정규식으로 훑지 않는다(그 부류는 수렴하지 않아 기각됐다).
RS="$ROOT/.github/rulesets"
count_integration() { # <file> → bypass_actors 중 actor_type=Integration 개수
  node -e "
    const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
    const n=(r.bypass_actors||[]).filter(a=>a.actor_type==='Integration').length;
    process.stdout.write(String(n));
  " "$1"
}
assert_eq "1" "$(count_integration "$RS/tags-create.json")" 'tags-create.json에 App(Integration) bypass가 정확히 1개'
assert_eq "0" "$(count_integration "$RS/tags-create-go.json")" 'tags-create-go.json에는 App이 없다 — Go는 사람만 릴리스한다'
assert_eq "0" "$(count_integration "$RS/tags-immutable.json")" 'tags-immutable.json에는 App이 없다 — App은 태그를 옮기거나 지울 수 없다'
# 세 파일 모두 admin bypass는 유지돼야 한다. 비면 그 룰셋은 **누구도 만족시킬 수 없어**
# 아홉 릴리스가 영구 차단되고 푸는 방법도 없다(main.json의 `bypass_actors: []`와 정반대로
# 태그 룰셋은 반드시 비워두면 안 된다 — CONTRIBUTING.md가 그 이유를 적는다).
count_admin() { # <file> → actor_type=RepositoryRole 개수
  node -e "
    const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
    const n=(r.bypass_actors||[]).filter(a=>a.actor_type==='RepositoryRole').length;
    process.stdout.write(String(n));
  " "$1"
}
for f in tags-create tags-create-go tags-immutable; do
  assert_ok test "$(count_admin "$RS/$f.json")" -ge 1
  # enforcement가 active가 아니면 위 구분은 아무것도 강제하지 않는다.
  assert_eq "active" "$(node -e "
    const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
    process.stdout.write(r.enforcement||'');
  " "$RS/$f.json")" "$f.json은 enforcement=active"
done

# ---- 보안 설정 SSOT (.github/security-config.json) ----
# ⚠️ 라이브 대조는 관리자 토큰이 필요해 CI 에 없다(룰셋과 같다). 여기서는 **네트워크 없이**
# 판정 함수와 정의 파일의 모양만 본다 — 그것이 없으면 `securityDrift` 가 늘 빈 배열을
# 돌려주게 바뀌어도 아무도 모른다.
SEC="$DIR/../../.github/security-config.json"
assert_ok test -f "$SEC"
assert_ok node -e "JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'))" "$SEC"

# 정의가 실제로 두 축을 담고 있는가(파일이 비어도 위 파싱은 통과한다).
assert_eq "enabled" "$(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  process.stdout.write(r.security_and_analysis.secret_scanning||'');" "$SEC")" 'secret scanning 이 enabled 로 선언돼 있다'
assert_eq "enabled" "$(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  process.stdout.write(r.security_and_analysis.secret_scanning_push_protection||'');" "$SEC")" 'push protection 이 enabled 로 선언돼 있다'
assert_eq "configured" "$(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  process.stdout.write(r.code_scanning_default_setup.state||'');" "$SEC")" 'CodeQL default setup 이 configured 로 선언돼 있다'
# ⚠️ PHP·Rust 는 default setup 이 받지 않는 값이다(PATCH 가 422 로 거절 — 실측).
# 목록에 섞여 들어가면 `check` 가 영영 불일치를 보고하므로 여기서 막는다.
assert_eq "0" "$(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  const bad=(r.code_scanning_default_setup.languages||[]).filter(l=>['php','rust'].includes(l));
  process.stdout.write(String(bad.length));" "$SEC")" 'default setup 언어 목록에 php·rust 가 없다'

# 판정 함수 자체가 공허하지 않은가 — 어긋난 입력에 실제로 반응하는가.
CFG="$DIR/../repo-config.mjs"
assert_eq "1" "$(cd "$DIR/.." && node -e "
  import('./repo-config.mjs').then(({securityDrift})=>{
    const d=securityDrift({security_and_analysis:{secret_scanning:'enabled'}},
                          {security_and_analysis:{secret_scanning:{status:'disabled'}}});
    process.stdout.write(String(d.length));
  });")" 'securityDrift 가 상태 불일치를 잡는다'
assert_eq "0" "$(cd "$DIR/.." && node -e "
  import('./repo-config.mjs').then(({securityDrift})=>{
    const d=securityDrift({security_and_analysis:{secret_scanning:'enabled'}},
                          {security_and_analysis:{secret_scanning:{status:'enabled'}}});
    process.stdout.write(String(d.length));
  });")" 'securityDrift 가 일치를 오탐하지 않는다'
# 언어는 부분집합 비교라야 한다 — GET 이 javascript-typescript 를 펼쳐 담기 때문이다.
assert_eq "0" "$(cd "$DIR/.." && node -e "
  import('./repo-config.mjs').then(({securityDrift})=>{
    const d=securityDrift({code_scanning_default_setup:{languages:['javascript-typescript']}},
                          {code_scanning_default_setup:{languages:['javascript','javascript-typescript','typescript']}});
    process.stdout.write(String(d.length));
  });")" '언어 비교가 부분집합이다(펼쳐진 목록을 오탐하지 않는다)'
# `_` 주석 키가 대조에 새어 들어가지 않는가.
assert_eq "0" "$(cd "$DIR/.." && node -e "
  import('./repo-config.mjs').then(({stripComments})=>{
    const o=stripComments({_c:'x',a:{_d:'y',b:1}});
    process.stdout.write(String(Object.keys(o).filter(k=>k.startsWith('_')).length + Object.keys(o.a).filter(k=>k.startsWith('_')).length));
  });")" 'stripComments 가 _ 주석 키를 걷어낸다'

# private vulnerability reporting 은 **다른 엔드포인트**라 `security_and_analysis` 루프가
# 잡지 못한다(GET /repos/{o}/{r} 응답에 없다). 정의에 적혀 있어도 checkSecurity 가 따로
# 조회하지 않으면 아무것도 대조되지 않으므로, 선언·검출·오탐 세 방향을 다 고정한다.
assert_eq "true" "$(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  process.stdout.write(String(r.private_vulnerability_reporting.enabled));" "$SEC")" 'private vulnerability reporting 이 enabled 로 선언돼 있다'
assert_eq "1" "$(cd "$DIR/.." && node -e "
  import('./repo-config.mjs').then(({securityDrift})=>{
    const d=securityDrift({private_vulnerability_reporting:{enabled:true}},
                          {private_vulnerability_reporting:{enabled:false}});
    process.stdout.write(String(d.length));
  });")" 'securityDrift 가 private vulnerability reporting 의 불일치를 잡는다'
assert_eq "0" "$(cd "$DIR/.." && node -e "
  import('./repo-config.mjs').then(({securityDrift})=>{
    const d=securityDrift({private_vulnerability_reporting:{enabled:true}},
                          {private_vulnerability_reporting:{enabled:true}});
    process.stdout.write(String(d.length));
  });")" 'securityDrift 가 일치하는 private vulnerability reporting 을 오탐하지 않는다'
# ⚠️ 조회를 통째로 빠뜨리면(checkSecurity 의 pvrRes 줄을 지우면) have 가 undefined 가 된다.
# 그때 **조용히 통과하면** 이 축은 있으나 마나가 되므로, 드리프트로 잡히는지 고정한다.
assert_eq "1" "$(cd "$DIR/.." && node -e "
  import('./repo-config.mjs').then(({securityDrift})=>{
    const d=securityDrift({private_vulnerability_reporting:{enabled:true}}, {});
    process.stdout.write(String(d.length));
  });")" '조회가 빠지면 조용히 통과하지 않고 드리프트로 잡는다'

# 저장소 병합 설정(`repository`) — 브랜치 자동삭제가 원격을 깨끗하게 두는 이유인데 어디에도 안
# 적혀 있었다(등록부 repo-settings-ssot-gap). 값은 GET /repos/{o}/{r} 최상위 키다.
assert_eq "true" "$(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  process.stdout.write(String(r.repository.delete_branch_on_merge));" "$SEC")" '브랜치 자동삭제가 true 로 선언돼 있다'
RSD="import('./repo-config.mjs').then(({securityDrift})=>{const d=securityDrift(JSON.parse(process.env.W),JSON.parse(process.env.H));process.stdout.write(String(d.length)+' '+d.join('|'));});"
out="$(cd "$DIR/.." && W='{"repository":{"delete_branch_on_merge":true}}' H='{"repository":{"delete_branch_on_merge":false}}' node -e "$RSD")"
assert_contains "$out" '1 repository.delete_branch_on_merge: want=true have=false' 'securityDrift 가 저장소 설정 불일치를 잡는다'
out="$(cd "$DIR/.." && W='{"repository":{"delete_branch_on_merge":true}}' H='{"repository":{"delete_branch_on_merge":true,"has_wiki":true}}' node -e "$RSD")"
assert_contains "$out" '0 ' 'securityDrift 가 일치하는 저장소 설정을 오탐하지 않는다(선언 밖 키는 보지 않는다)'
# 조회 결과를 have 에 안 넣으면(checkSecurity 배선이 빠지면) 조용히 통과하지 않는다.
out="$(cd "$DIR/.." && W='{"repository":{"delete_branch_on_merge":true}}' H='{}' node -e "$RSD")"
assert_contains "$out" '1 repository.delete_branch_on_merge: want=true have=(없음)' '저장소 조회가 빠지면 드리프트로 잡는다'
# false 선언도 대조된다(falsy 를 「선언 없음」으로 건너뛰지 않는다).
out="$(cd "$DIR/.." && W='{"repository":{"allow_auto_merge":false}}' H='{"repository":{"allow_auto_merge":true}}' node -e "$RSD")"
assert_contains "$out" '1 repository.allow_auto_merge: want=false have=true' 'false 로 선언한 저장소 설정도 대조한다'
# 배열(topics)은 집합으로 본다 — 서버가 돌려주는 순서는 의미가 없다.
out="$(cd "$DIR/.." && W='{"repository":{"topics":["a","b"]}}' H='{"repository":{"topics":["b","a"]}}' node -e "$RSD")"
assert_contains "$out" '0 ' 'topics 를 순서 없이 대조한다'
out="$(cd "$DIR/.." && W='{"repository":{"topics":["a","b"]}}' H='{"repository":{"topics":["a"]}}' node -e "$RSD")"
assert_contains "$out" '1 repository.topics: want=["a","b"] have=["a"]' 'topics 의 빠진 원소를 잡는다'
out="$(cd "$DIR/.." && W='{"repository":{"topics":["a"]}}' H='{"repository":{"topics":["a","x"]}}' node -e "$RSD")"
assert_contains "$out" '1 repository.topics: want=["a"] have=["a","x"]' 'topics 의 남는 원소를 잡는다'
# 원소 경계를 지킨다 — 쉼표로 이어 비교하면 아래 둘이 같아졌다(Grok 레그).
out="$(cd "$DIR/.." && W='{"repository":{"topics":["a","b"]}}' H='{"repository":{"topics":["a,b"]}}' node -e "$RSD")"
assert_contains "$out" '1 ' 'topics 를 원소 경계까지 대조한다'
# 라이브 null 은 「없음」이 아니라 null 로 찍는다.
out="$(cd "$DIR/.." && W='{"repository":{"delete_branch_on_merge":true}}' H='{"repository":{"delete_branch_on_merge":null}}' node -e "$RSD")"
assert_contains "$out" 'have=null' '라이브 null 을 null 로 찍는다'
# 선언한 topics 가 트리의 언어마다 하나씩 담는가 — 아홉 중 다섯만 담긴 채 20개 한도를 소진해 있었다(등록부
# repo-topics-omit-four-languages). 언어 → topic 표는 여기 하나다. 열 번째 언어는 표에 없어서 운다.
. "$DIR/../lib/deploy-facts.sh"
_topics="$(node -e "process.stdout.write(JSON.parse(require('fs').readFileSync(process.argv[1],'utf8')).repository.topics.join(' '))" "$SEC")"
for L in $(df_tree_langs); do
  case "$L" in dotnet) _t=csharp ;; go) _t=golang ;; node) _t=typescript ;; java|kotlin|php|python|ruby|rust) _t=$L ;; *) _t='' ;; esac
  case "${_t:-?} $_topics " in "? "*) _hit=UNMAPPED ;; *" $_t "*) _hit=ok ;; *) _hit=MISSING ;; esac
  assert_eq "ok" "$_hit" "[topics] $L 의 topic(${_t:-표에 없음 — 열 번째 언어면 정한다}) 이 security-config.json repository.topics 에 있다"
done
_tn=0; for _x in $_topics; do _tn=$((_tn + 1)); done
assert_eq "ok" "$([ "$_tn" -le 20 ] && printf ok || printf "over:$_tn")" '[topics] GitHub 한도 20 개 안이다'
assert_eq "1" "$(sed -n '/^function checkSecurity(/,/^}/p' "$CFG" | grep -cE '^[[:space:]]*repository: JSON\.parse\(repoRes\.out\),?$')" \
  'checkSecurity 가 저장소 조회 결과를 대조에 넘긴다(배선)'


# ---- PHP 미러 룰셋 (mirrorRulesetDrift) ----
# ⚠️ `--repo <미러>` 로는 대조할 수 없다 — 그 플래그는 **이 저장소의 정의를** 다른 저장소에
# 들이대는 것이라 전부 불일치로 나온다(실측). 미러는 정의가 따로라 별도 경로로 본다.
# ⚠️ 미러 main 에 `non_fast_forward` 를 넣으면 PHP 릴리스가 영구 차단된다 —
# `php-release.yml` 이 `git push --force` 로 split 결과를 덮기 때문이다. 정의가 그걸 지킨다.
MRS="$DIR/../../.github/rulesets-mirror"
assert_ok test -d "$MRS"
for f in tags-immutable main-no-delete; do
  assert_ok node -e "JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'))" "$MRS/$f.json"
done
assert_eq "0" "$(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  process.stdout.write(String(r.rules.filter(x=>x.type==='non_fast_forward').length));
" "$MRS/main-no-delete.json")" '미러 main 룰셋에 non_fast_forward 가 없다(split 이 force-push 한다)'
assert_eq "1" "$(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  process.stdout.write(String(r.bypass_actors.filter(a=>a.actor_type==='RepositoryRole').length));
" "$MRS/tags-immutable.json")" '미러 태그 룰셋에 admin bypass 가 있다(비면 아무도 못 푼다)'
assert_eq "update,deletion" "$(node -e "
  const r=JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'));
  process.stdout.write(r.rules.map(x=>x.type).join(','));
" "$MRS/tags-immutable.json")" '미러 태그 룰셋이 update·deletion 을 막는다(creation 은 막지 않는다 — 새 릴리스가 태그를 만든다)'

# 판정 함수가 공허하지 않은가.
# ⚠️ 세 번째 인자(정의)가 **필수**다. 2026-09-22 감사 전까지 이 함수는 이름과 enforcement 만
# 봤고, 그래서 라이브 룰셋이 이름을 유지한 채 `update`/`deletion` 을 잃거나 bypass actor 를
# 얻어도 `ok` 를 찍었다 — 커밋된 정의는 아무도 라이브와 대조하지 않았다.
MRD="import('./repo-config.mjs').then(({mirrorRulesetDrift})=>{"
DEFX="[{file:'d/x.json',body:{name:'X',enforcement:'active',rules:[{type:'deletion'}]}}]"
LIVEX="[{name:'X',enforcement:'active',rules:[{type:'deletion'}]}]"

# ⚠️ 축을 섞지 않는다 — 정의와 목록을 일치시켜 두고 **한 축만** 어긋나게 한다. 그러지
# 않으면 기대치가 「몇 건이 동시에 발동하는가」가 되어, 검출 하나를 지워도 수가 맞아 통과한다.
assert_eq "1" "$(cd "$DIR/.." && node -e "
  $MRD process.stdout.write(String(mirrorRulesetDrift({rulesets:['NOPE']},[],[{file:'d/n.json',body:{name:'NOPE',enforcement:'active'}}]).length));});")" \
  'mirrorRulesetDrift 가 없는 룰셋을 잡는다'
assert_eq "1" "$(cd "$DIR/.." && node -e "
  $MRD process.stdout.write(String(mirrorRulesetDrift({rulesets:['X']},[{name:'X',enforcement:'disabled',rules:[{type:'deletion'}]}],[{file:'d/x.json',body:{name:'X',enforcement:'disabled',rules:[{type:'deletion'}]}}]).length));});")" \
  'mirrorRulesetDrift 가 비활성 룰셋을 잡는다(정의와 라이브가 같아도 active 가 아니면 잡는다)'
assert_eq "0" "$(cd "$DIR/.." && node -e "
  $MRD process.stdout.write(String(mirrorRulesetDrift({rulesets:['X']},$LIVEX,$DEFX).length));});")" \
  'mirrorRulesetDrift 가 정상을 오탐하지 않는다'

# 실제 결함의 모양 — 이름도 그대로, active 도 그대로, **규칙만 사라졌다**.
assert_eq "1" "$(cd "$DIR/.." && node -e "
  $MRD process.stdout.write(String(mirrorRulesetDrift({rulesets:['X']},[{name:'X',enforcement:'active',rules:[]}],$DEFX).length));});")" \
  '규칙이 사라진 룰셋을 잡는다(이름·active 는 그대로다 — 이것이 실제 결함의 모양이다)'

# 같은 부류 — bypass actor 가 늘어난 경우.
assert_eq "1" "$(cd "$DIR/.." && node -e "
  $MRD process.stdout.write(String(mirrorRulesetDrift({rulesets:['X']},[{name:'X',enforcement:'active',rules:[{type:'deletion'}],bypass_actors:[{actor_id:1,actor_type:'Integration',bypass_mode:'always'}]}],$DEFX).length));});")" \
  'bypass actor 가 늘어난 룰셋을 잡는다'

# 서버 필드(id·created_at…)는 드리프트가 아니다 — 본체 대조와 같은 canonical 규칙을 쓴다.
assert_eq "0" "$(cd "$DIR/.." && node -e "
  $MRD process.stdout.write(String(mirrorRulesetDrift({rulesets:['X']},[{id:9,created_at:'x',source:'y',name:'X',enforcement:'active',rules:[{type:'deletion'}]}],$DEFX).length));});")" \
  '서버 생성 필드는 드리프트가 아니다'

# 공허 방지 — 정의가 0개면 이 함수는 다시 「이름만 보는 검사」다. 통과로 보고하면 안 된다.
# ⚠️ **개수로 단언하지 않는다.** 개수만 보면 공허 방지 절을 지워도 「정의 파일이 없다」 에러가
# 대신 1 건 나와 수가 맞는다(실측 — 첫 판본이 그 변이를 놓쳤다). 어느 판정이 울렸는지를 본다.
assert_contains "$(cd "$DIR/.." && node -e "
  $MRD process.stdout.write(mirrorRulesetDrift({rulesets:['X']},$LIVEX,[]).join('|'));});")" \
  '정의가 0 개다' \
  '정의가 0개면 fail-closed 여야 한다(이름만 보는 검사로 되돌아간 것을 통과로 찍지 않는다)'

# 조준선 대조 — 정의 파일을 두고 security-config 목록에 안 적으면 그 룰셋은 안 보인다.
assert_eq "1" "$(cd "$DIR/.." && node -e "
  $MRD process.stdout.write(String(mirrorRulesetDrift({rulesets:[]},[],$DEFX).length));});")" \
  '정의는 있는데 목록에 없는 룰셋을 잡는다'

# 실물 대조 — 커밋된 두 정의가 security-config.json 의 목록과 정확히 같은 집합인가.
assert_eq "" "$(cd "$DIR/.." && node -e "
  import('./repo-config.mjs').then(async ({mirrorDesiredFiles})=>{
    const fs=await import('node:fs');
    const cfg=JSON.parse(fs.readFileSync('../.github/security-config.json','utf8'));
    const want=(cfg.php_mirror.rulesets||[]).slice().sort();
    const have=mirrorDesiredFiles().map(d=>d.body.name).sort();
    process.stdout.write(JSON.stringify(want)===JSON.stringify(have)?'':want+' != '+have);});")" \
  '커밋된 미러 정의 이름 집합 = security-config.json 의 rulesets 목록'

# ---- Actions 워크플로 상태 (workflowDrift) ----
# ⚠️ 워크플로의 활성 상태도 서버 상태다. 실제 결함의 모양(2026-10-28 실측): 지운 브랜치에서
# 돌았던 `probe-vuln-alerts.yml`·`sonar-diagnose.yml` 이 파일 없이 `active` 로 남아 있었다.
# 반대쪽 — 커밋된 워크플로가 꺼지면(`disabled_inactivity`·`disabled_manually`) 정기 감사가 실패도
# 없이 멈춘다. 둘 다 CI 가 볼 수 없다. 축을 섞지 않고, 검출은 어느 판정이 울렸는지로 본다.
WFD="import('./repo-config.mjs').then(({workflowDrift})=>{"
LIVEW="[{id:1,path:'.github/workflows/a.yml',state:'active'},{id:9,path:'dynamic/github-code-scanning/codeql',state:'active'}]"
assert_eq "0" "$(cd "$DIR/.." && node -e "
  $WFD process.stdout.write(String(workflowDrift($LIVEW,['.github/workflows/a.yml']).length));});")" \
  'workflowDrift 가 일치를 오탐하지 않는다(dynamic/ 는 GitHub 이 관리해 뺀다)'
assert_contains "$(cd "$DIR/.." && node -e "
  $WFD process.stdout.write(workflowDrift([...$LIVEW,{id:2,path:'.github/workflows/ghost.yml',state:'active'}],['.github/workflows/a.yml']).join('|'));});")" \
  'ghost.yml (id 2): 파일 없이 active' \
  '파일 없이 active 인 워크플로를 잡는다(지운 브랜치의 유령)'
assert_eq "0" "$(cd "$DIR/.." && node -e "
  $WFD process.stdout.write(String(workflowDrift([...$LIVEW,{id:2,path:'.github/workflows/ghost.yml',state:'disabled_manually'}],['.github/workflows/a.yml']).length));});")" \
  '꺼 둔 유령은 드리프트가 아니다(고친 상태다)'
assert_contains "$(cd "$DIR/.." && node -e "
  $WFD process.stdout.write(workflowDrift([{id:1,path:'.github/workflows/a.yml',state:'disabled_inactivity'}],['.github/workflows/a.yml']).join('|'));});")" \
  'a.yml: 커밋돼 있는데 disabled_inactivity' \
  '커밋된 워크플로가 꺼진 것을 잡는다(정기 감사가 실패 없이 멈춘다)'
assert_contains "$(cd "$DIR/.." && node -e "
  $WFD process.stdout.write(workflowDrift([],['.github/workflows/a.yml']).join('|'));});")" \
  'a.yml: 커밋돼 있는데 라이브 목록에 없다' \
  '라이브 목록이 비면 조용히 통과하지 않는다'
assert_contains "$(cd "$DIR/.." && node -e "
  $WFD process.stdout.write(workflowDrift($LIVEW,[]).join('|'));});")" \
  '커밋된 워크플로가 0 개다' \
  '커밋 목록이 비면 fail-closed 다(대조가 공허해진다)'
# 포크 — `disabled_fork` 는 포크의 기본값이다. 드리프트로 내면 포크에서 돌린 check 가 전부 빨갛다(Grok 레그 지적).
assert_eq "0" "$(cd "$DIR/.." && node -e "
  $WFD process.stdout.write(String(workflowDrift([{id:1,path:'.github/workflows/a.yml',state:'disabled_fork'}],['.github/workflows/a.yml']).length));});")" \
  'disabled_fork 는 드리프트가 아니다(포크의 기본값)'
# 확장자는 대소문자를 가리지 않는다 — 가리면 커밋된 `b.YML` 이 꺼져도 목록에서 빠진다(Grok 레그 지적).
assert_eq ".github/workflows/a.yml|.github/workflows/b.YML|.github/workflows/c.yaml" "$(cd "$DIR/.." && node -e "
  import('./repo-config.mjs').then(({workflowFiles})=>{
    process.stdout.write(workflowFiles('.github/workflows/a.yml\n.github/workflows/b.YML\n.github/workflows/c.yaml\n.github/workflows/README.md\n').join('|'));});")" \
  'workflowFiles 가 .yml·.YML·.yaml 을 고르고 다른 파일은 뺀다'
# 배선 —판정 함수가 맞아도 main() 이 부르지 않으면 `check` 는 워크플로를 안 본다. 라이브 대조는
# 네트워크라 여기서 못 돌므로 모양으로 고정한다(주석 처리한 줄은 세지 않는다 — 맨 부분 문자열 금지).
assert_eq "1" "$(sed -n '/^function main()/,/^}/p' "$CFG" | grep -cE '^[[:space:]]*drift \+= checkWorkflows\(repo\)')" \
  'check 가 워크플로 상태를 대조한다(main 배선)'
# 호출부 — checkWorkflows 가 판정을 종료코드로 옮기는가. gh 만 가짜로 끼우고 커밋 목록은 실물이다.
WFC="import('./repo-config.mjs').then(async ({checkWorkflows})=>{
  const {execFileSync}=await import('node:child_process');
  const files=execFileSync('git',['-C','..','ls-files','.github/workflows'],{encoding:'utf8'}).split('\n').filter(f=>/\.ya?ml\$/.test(f));
  const live=(extra)=>()=>({ok:true,out:[...files.map((p,i)=>JSON.stringify({id:i,path:p,state:'active'})),...extra].join('\n')});"
assert_contains "$(cd "$DIR/.." && node -e "
  $WFC process.stdout.write('RC='+checkWorkflows('o/r',live([])));});")" \
  'RC=0' \
  'checkWorkflows 가 일치를 0 으로 돌려준다(실물 커밋 목록)'
assert_contains "$(cd "$DIR/.." && node -e "
  $WFC process.stdout.write('RC='+checkWorkflows('o/r',live([JSON.stringify({id:99,path:'.github/workflows/ghost.yml',state:'active'})])));});")" \
  'RC=1' \
  'checkWorkflows 가 유령을 1 로 돌려준다(드리프트가 종료코드에 닿는다)'

# ── apply 의 끝 판정 — 룰셋을 고친 뒤 남은 드리프트(보안 기능 · 워크플로 — apply 대상이 아니다)는 apply 에서도 실패다 ──
# 예전에는 `check` 만 exit 1 이었고 `apply` 는 그 드리프트를 찍고도 「적용 완료.」 · exit 0 이었다(등록부
# repo-config-apply-exit0-on-security-drift). 판정은 finish() 가 소유하고 main() 은 그 코드로 끝난다.
FIN="import('./repo-config.mjs').then(({finish})=>{const r=finish(process.env.FIN_CMD,Number(process.env.FIN_DRIFT));
  process.stdout.write('RC='+r.code+' '+r.lines.join('|'));});"
out="$(cd "$DIR/.." && FIN_CMD=apply FIN_DRIFT=1 node -e "$FIN" || true)"
assert_contains "$out" 'RC=1' 'apply 가 남은 보안 · 워크플로 드리프트를 exit 1 로 알린다'
assert_contains "$out" '`apply` 대상이 아니다' 'apply 가 남은 드리프트를 고치는 길을 알린다'
assert_not_contains "$out" '적용 완료' 'apply 가 드리프트를 두고 「적용 완료」라 하지 않는다'
out="$(cd "$DIR/.." && FIN_CMD=apply FIN_DRIFT=0 node -e "$FIN" || true)"
assert_contains "$out" 'RC=0' 'apply 가 남은 드리프트 없이 0 으로 끝난다'
assert_contains "$out" '적용 완료' 'apply 가 끝을 알린다'
out="$(cd "$DIR/.." && FIN_CMD=check FIN_DRIFT=2 node -e "$FIN" || true)"
assert_contains "$out" 'RC=1' 'check 는 드리프트를 exit 1 로 알린다(그대로)'
assert_contains "$out" '2건 불일치' 'check 가 드리프트 수를 찍는다(그대로)'
out="$(cd "$DIR/.." && FIN_CMD=check FIN_DRIFT=0 node -e "$FIN" || true)"
assert_contains "$out" 'RC=0' 'check 는 일치를 0 으로 끝낸다(그대로)'
# 배선 — main() 이 finish 의 코드로 끝난다(주석 처리한 줄은 세지 않는다).
assert_eq "1" "$(sed -n '/^function main()/,/^}/p' "$CFG" | grep -cE '^[[:space:]]*const \{ code, lines \} = finish\(cmd, drift\)')" \
  'main() 이 끝 판정을 finish 에 맡긴다(배선)'
assert_eq "1" "$(sed -n '/^function main()/,/^}/p' "$CFG" | grep -cE '^[[:space:]]*process\.exitCode = code$')" \
  'main() 이 finish 의 종료코드로 끝난다(배선 — exit() 가 아니라 exitCode: 파이프 stdout 의 남은 쓰기를 자르지 않는다)'

assert_report