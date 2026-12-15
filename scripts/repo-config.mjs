#!/usr/bin/env node
// 저장소 설정(브랜치 룰셋)을 코드로 고정한다.
//
// 왜 필요한가: 브랜치 보호는 저장소 파일이 아니라 GitHub 서버 상태다. 웹 UI에서
// 한 번 클릭해 만들면 **무엇이 왜 그렇게 설정됐는지가 저장소 어디에도 남지 않고**,
// 다른 PC·다른 사람이 확인하거나 재현할 방법이 없으며, 누가 조용히 바꿔도 아무도
// 모른다. 그래서 원하는 상태를 `.github/rulesets/*.json`에 두고 이 스크립트로
// 적용·대조한다 — check-docs·doctor와 같은 원칙(원천을 하나 두고 기계가 대조).
//
// 사용:
//   node scripts/repo-config.mjs check     # 라이브 설정(룰셋·보안 기능·워크플로 상태)이 커밋된 정의와 같은지 대조(기본)
//   node scripts/repo-config.mjs apply     # 커밋된 정의를 GitHub에 적용(관리자 권한 필요)
//   node scripts/repo-config.mjs pull      # 라이브 설정을 파일로 내려받음(최초 도입·수동변경 흡수)
//   ... --repo <owner/name>                # 기본값은 gh가 인식한 현재 저장소
//
// 종료코드: check에서 드리프트가 있으면 1. 인증/권한 문제는 2(드리프트와 구분한다 —
// 토큰이 없어서 못 읽은 것을 "설정이 어긋났다"로 보고하면 그게 거짓 신호다).
import { readFileSync, writeFileSync, readdirSync, existsSync } from 'node:fs'
import { spawnSync } from 'node:child_process'
import { resolve, dirname, join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const DIR = join(ROOT, '.github', 'rulesets')
// PHP 미러의 정의. 본체와 디렉터리가 갈리는 이유는 `mirrorRulesetDrift` 위 주석에 있다.
const MIRROR_DIR = join(ROOT, '.github', 'rulesets-mirror')

// GitHub이 생성·관리하는 필드. 원하는 상태의 일부가 아니므로 대조에서 제외한다
// (커밋된 파일에 id/updated_at을 넣으면 그 자체가 매번 드리프트로 잡힌다).
const SERVER_FIELDS = new Set([
  'id',
  'node_id',
  'created_at',
  'updated_at',
  'source',
  'source_type',
  '_links',
  'current_user_can_bypass',
])

// 순서 비의존 정규화. 룰셋의 배열(rules·allowed_merge_methods·required_status_checks·
// bypass_actors)은 전부 집합 의미라 서버가 돌려주는 순서가 우리 파일과 달라도 같은
// 설정이다. 순서를 그대로 비교하면 의미 없는 드리프트가 계속 뜬다.
export function canonical(v) {
  if (Array.isArray(v)) return v.map(canonical).sort((a, b) => JSON.stringify(a).localeCompare(JSON.stringify(b)))
  if (v && typeof v === 'object') {
    const out = {}
    for (const k of Object.keys(v).sort()) {
      if (SERVER_FIELDS.has(k)) continue
      out[k] = canonical(v[k])
    }
    return out
  }
  return v
}

function gh(args, { input } = {}) {
  const r = spawnSync('gh', args, { encoding: 'utf8', input, windowsHide: true, timeout: 60_000 })
  if (r.error) return { ok: false, code: 2, out: `gh 실행 실패: ${r.error.message} (gh CLI가 설치돼 있고 인증돼 있어야 한다)` }
  const out = `${r.stdout || ''}${r.stderr || ''}`.trim()
  if (r.status !== 0) {
    // gh 호출 실패는 **언제나** "설정을 확인하지 못했다"(2)이지 "설정이 어긋났다"(1)가
    // 아니다. 이 스크립트의 gh 호출은 전부 설정을 읽거나 쓰는 것이고, 비교는 읽어온
    // 뒤에 로컬에서 한다 — 그러니 실패는 비교에 도달조차 못 했다는 뜻이다.
    //
    // 처음엔 메시지를 정규식으로 훑어 401/404만 2로 분류했는데, CI 러너의 gh는
    // 미인증이라 "set the GH_TOKEN environment variable"라는 다른 문구를 뱉었고
    // 그게 정규식에 안 걸려 드리프트(1)로 둔갑했다. 원인 문구를 열거하는 방식은
    // 반드시 이렇게 샌다 — 분류를 없애는 것이 옳다.
    return { ok: false, code: 2, out }
  }
  return { ok: true, out }
}

function repoSlug(argv) {
  const i = argv.indexOf('--repo')
  if (i >= 0 && argv[i + 1]) return argv[i + 1]
  const r = gh(['repo', 'view', '--json', 'nameWithOwner', '--jq', '.nameWithOwner'])
  if (!r.ok) die(r.code, `현재 저장소를 알 수 없다 — --repo <owner/name>을 주거나 gh 인증을 확인하라.\n${r.out}`)
  return r.out
}

const die = (code, msg) => {
  console.error(msg)
  process.exit(code)
}

function desiredFiles() {
  if (!existsSync(DIR)) die(2, `정의 디렉터리가 없다: ${DIR}`)
  const files = readdirSync(DIR).filter((f) => f.endsWith('.json'))
  if (!files.length) die(2, `정의 파일이 없다: ${DIR}/*.json`)
  return files.map((f) => ({ file: `.github/rulesets/${f}`, body: JSON.parse(readFileSync(join(DIR, f), 'utf8')) }))
}

function liveRulesets(repo) {
  const list = gh(['api', `repos/${repo}/rulesets`])
  if (!list.ok) die(list.code, `룰셋 목록을 읽지 못했다(관리자 권한 토큰이 필요하다).\n${list.out}`)
  const byName = new Map()
  for (const rs of JSON.parse(list.out)) {
    // 목록 응답은 rules를 포함하지 않는다 — 개별 조회로 전체를 가져와야 대조가 성립한다.
    const one = gh(['api', `repos/${repo}/rulesets/${rs.id}`])
    if (!one.ok) die(one.code, `룰셋 ${rs.id} 조회 실패\n${one.out}`)
    byName.set(rs.name, JSON.parse(one.out))
  }
  return byName
}

// ── 보안 기능 대조 ───────────────────────────────────────────────────────────
// `_`로 시작하는 키는 이 JSON 안의 주석이다(JSON에 주석이 없으므로 이 규약을 쓴다).
export function stripComments(o) {
  if (Array.isArray(o)) return o.map(stripComments)
  if (o && typeof o === 'object') {
    return Object.fromEntries(
      Object.entries(o)
        .filter(([k]) => !k.startsWith('_'))
        .map(([k, v]) => [k, stripComments(v)]),
    )
  }
  return o
}

// ⚠️ 언어 목록은 **부분집합**으로 본다. GET이 돌려주는 목록은 `javascript-typescript`를
// `javascript`·`typescript`로 펼쳐 담기 때문에 정확일치로 비교하면 항상 어긋난다(실측).
export function securityDrift(want, have) {
  const out = []
  for (const [k, v] of Object.entries(want.security_and_analysis ?? {})) {
    const got = have.security_and_analysis?.[k]?.status
    if (got !== v) out.push(`security_and_analysis.${k}: want=${v} have=${got ?? '(없음)'}`)
  }
  const w = want.code_scanning_default_setup ?? {}
  const h = have.code_scanning_default_setup ?? {}
  for (const k of ['state', 'query_suite']) {
    if (w[k] !== undefined && w[k] !== h[k]) out.push(`code_scanning.${k}: want=${w[k]} have=${h[k] ?? '(없음)'}`)
  }
  const live = new Set(h.languages ?? [])
  for (const l of w.languages ?? []) if (!live.has(l)) out.push(`code_scanning.languages: ${l} 이 라이브에 없다`)
  // ⚠️ 이것만 `security_and_analysis` 밖에 있다 — 엔드포인트가 다르다(GET …/private-vulnerability-
  // reporting). 위 루프에 섞으면 `have` 에 영영 값이 없어 **매번 드리프트**가 나거나, 반대로
  // 조회를 빠뜨린 채 조용히 통과한다. 그래서 별도로 본다.
  const wp = want.private_vulnerability_reporting
  if (wp?.enabled !== undefined) {
    const hp = have.private_vulnerability_reporting?.enabled
    if (hp !== wp.enabled) out.push(`private_vulnerability_reporting: want=${wp.enabled} have=${hp ?? '(조회 안 됨)'}`)
  }
  // 저장소 설정 — GET /repos/{o}/{r} 의 최상위 키. 선언한 키만 본다(응답의 나머지는 이 SSOT 밖이다).
  // 배열(topics)은 집합이다 — 서버가 돌려주는 순서는 의미가 없다.
  // 정렬한 뒤 JSON 으로 잰다 — 쉼표로 이으면 `["a,b"]` 와 `["a","b"]` 가 같아진다(Grok 레그).
  const norm = (x) => (Array.isArray(x) ? JSON.stringify([...x].sort()) : x)
  for (const [k, v] of Object.entries(want.repository ?? {})) {
    const got = have.repository?.[k]
    if (norm(got) !== norm(v)) out.push(`repository.${k}: want=${norm(v)} have=${got === undefined ? '(없음)' : norm(got)}`)
  }
  return out
}

// PHP 미러의 룰셋. ⚠️ `--repo <미러>` 로는 안 된다 — 그 플래그는 **이 저장소의 정의를** 다른
// 저장소에 들이대는 것이라 룰셋 이름도 보안설정도 전부 불일치로 나온다(실측). 미러는 정의가
// 따로(`.github/rulesets-mirror/`)이므로 여기서 따로 본다.
// ⚠️ 미러 main 에 `non_fast_forward` 를 넣지 말 것 — `php-release.yml` 이 `git push --force` 로
// split 결과를 덮으므로 그 규칙 하나가 PHP 릴리스를 영구 차단한다.
// 미러 정의 파일. 본체 `desiredFiles()` 와 같은 모양이되 **없어도 죽지 않는다** — 판정은
// `mirrorRulesetDrift` 의 공허 방지 절이 한다(여기서 die 하면 미러가 없는 포크에서 못 돈다).
export function mirrorDesiredFiles() {
  if (!existsSync(MIRROR_DIR)) return []
  return readdirSync(MIRROR_DIR)
    .filter((f) => f.endsWith('.json'))
    .map((f) => ({ file: `.github/rulesets-mirror/${f}`, body: JSON.parse(readFileSync(join(MIRROR_DIR, f), 'utf8')) }))
}

// ⚠️ **이름과 enforcement 만 보면 안 된다.** 2026-09-22 감사 전까지 이 함수가 딱 그 둘만
// 봤고, 그래서 `MIRROR-TAGS-IMMUTABLE` 이 **이름을 유지한 채** `update`/`deletion` 규칙을
// 잃거나 bypass actor 를 얻어도 `ok` 를 찍었다 — 즉 커밋된 정의(`.github/rulesets-mirror/`)는
// 아무도 라이브와 대조하지 않았다. `security-config.json` 은 그 대조가 이뤄진다고 적고 있었고,
// 거기 적힌 명령(`--repo <미러>`)은 이 파일 스스로 「안 된다」고 적는 것이었다.
// 이제 본체 룰셋과 **같은 방식**(`canonical()` 비교)으로 rules·bypass_actors·conditions 까지 본다.
export function mirrorRulesetDrift(want, live, defs) {
  const out = []
  const byName = new Map((live ?? []).map((r) => [r.name, r]))
  const defByName = new Map((defs ?? []).map((d) => [d.body?.name, d]))
  // 공허 방지 — 정의가 0 개면 아래 비교는 아무것도 하지 않고, 이 함수는 다시 「이름만 보는
  // 검사」로 되돌아간다. 그 상태를 통과로 보고하지 않는다(fail-closed).
  if (defByName.size === 0) {
    out.push(
      'php_mirror: `.github/rulesets-mirror/*.json` 정의가 0 개다 — 대조할 원문이 없으면 이 검사는 이름 존재만 보는 셈이다',
    )
    return out
  }
  for (const name of want.rulesets ?? []) {
    const l = byName.get(name)
    if (!l) {
      out.push(`php_mirror: 룰셋 "${name}" 이 미러에 없다`)
      continue
    }
    if (l.enforcement !== 'active') out.push(`php_mirror: "${name}" 이 active 가 아니다(${l.enforcement})`)
    const d = defByName.get(name)
    if (!d) {
      out.push(`php_mirror: "${name}" 의 정의 파일이 \`.github/rulesets-mirror/\` 에 없다 — 이름만 보고 통과시키지 않는다`)
      continue
    }
    if (JSON.stringify(canonical(l)) !== JSON.stringify(canonical(d.body))) {
      out.push(`php_mirror: "${name}" 이 정의와 다르다(${d.file}) — rules·bypass_actors·conditions 를 보라`)
    }
  }
  // 역방향. 정의 파일을 두고 `security-config.json` 의 목록에 이름을 안 적으면 그 룰셋은
  // 조준 밖이 된다 — 목록이 곧 조준선이므로 둘이 갈리는 것 자체를 드리프트로 본다.
  for (const [name, d] of defByName) {
    if (!(want.rulesets ?? []).includes(name)) {
      out.push(`php_mirror: 정의 ${d.file} 의 "${name}" 이 security-config.json 의 rulesets 목록에 없다 — 대조되지 않는다`)
    }
  }
  return out
}

function mirrorDrift(want) {
  const m = want.php_mirror
  if (!m?.repo) return []
  const r = gh(['api', `repos/${m.repo}/rulesets`])
  if (!r.ok) return [`php_mirror: ${m.repo} 의 룰셋을 조회하지 못했다(관리자 권한 토큰이 필요하다)`]
  let summary
  try {
    summary = JSON.parse(r.out)
  } catch {
    return [`php_mirror: ${m.repo} 룰셋 응답을 파싱하지 못했다`]
  }
  // ⚠️ **목록 응답에는 `rules`·`bypass_actors` 가 없다** — 개별 조회로 전체를 가져와야
  // 대조가 성립한다(본체 `liveRulesets()` 가 같은 이유로 같은 일을 한다). 상세를 못 읽으면
  // 이름만 보고 통과시키지 않고 드리프트로 낸다.
  const live = []
  for (const rs of summary) {
    const one = gh(['api', `repos/${m.repo}/rulesets/${rs.id}`])
    if (!one.ok) return [`php_mirror: ${m.repo} 룰셋 ${rs.id}("${rs.name}") 상세를 조회하지 못했다`]
    try {
      live.push(JSON.parse(one.out))
    } catch {
      return [`php_mirror: ${m.repo} 룰셋 ${rs.id} 상세 응답을 파싱하지 못했다`]
    }
  }
  const d = mirrorRulesetDrift(m, live, mirrorDesiredFiles())
  if (d.length === 0) console.log(`ok   ${m.repo} 룰셋 ${(m.rulesets ?? []).length}개 — 정의와 일치(rules·bypass_actors 포함)`)
  return d
}

// ── Actions 워크플로 상태 ────────────────────────────────────────────────────
// 워크플로의 활성 상태도 서버 상태다. 브랜치에서 한 번 돈 워크플로는 그 파일이 지워져도 목록에
// `active` 로 남고(2026-10-28 실측: probe-vuln-alerts·sonar-diagnose — 그 브랜치를 다시 밀면 다시
// 돈다), 커밋된 워크플로가 웹 UI 에서 꺼지거나 무활동으로 `disabled_inactivity` 가 되면 정기
// 감사가 실패도 없이 멈춘다. CI 는 어느 쪽도 볼 수 없다 — 꺼진 워크플로는 빨강을 내지 않는다.
// `dynamic/…`(Dependabot·CodeQL default setup)은 GitHub 이 관리하므로 뺀다. `disabled_fork` 는 포크의
// 기본값이라 커밋된 정의가 요구할 수 있는 상태가 아니다(포크에서 돌리면 전부 드리프트가 된다).
export function workflowDrift(live, committed) {
  const out = []
  if (!committed.length) out.push('workflow: 커밋된 워크플로가 0 개다 — 대조가 공허하다')
  const files = new Set(committed)
  const seen = new Set()
  for (const w of live) {
    if (!w.path.startsWith('.github/workflows/')) continue
    seen.add(w.path)
    if (files.has(w.path)) {
      if (w.state !== 'active' && w.state !== 'disabled_fork') out.push(`${w.path}: 커밋돼 있는데 ${w.state} 다 — 돌지 않는다(\`gh workflow enable ${w.id}\`)`)
    } else if (w.state === 'active') {
      out.push(`${w.path} (id ${w.id}): 파일 없이 active 다 — 지운 브랜치의 유령이다(\`gh workflow disable ${w.id}\`)`)
    }
  }
  for (const f of committed) if (!seen.has(f)) out.push(`${f}: 커밋돼 있는데 라이브 목록에 없다`)
  return out
}

// `git ls-files .github/workflows` 출력 → 워크플로 파일. 확장자는 대소문자를 가리지 않는다 — 가리면
// 커밋된 `ci.YML` 이 꺼져도 목록에서 빠져 보이지 않는다(Grok 레그 지적).
export function workflowFiles(lsFiles) {
  return lsFiles.split('\n').map((f) => f.trim()).filter((f) => /\.ya?ml$/i.test(f))
}

// `run` 은 자가테스트가 가짜 gh 를 끼우는 자리다 — 판정이 맞아도 이 함수가 그 결과를 종료코드로
// 옮기지 않으면 `check` 는 초록이다(변이로 실측: 이 자리 없이는 `return 0` 이 살았다).
export function checkWorkflows(repo, run = gh) {
  const r = run(['api', '--paginate', `repos/${repo}/actions/workflows`, '--jq', '.workflows[] | {id, path, state}'])
  if (!r.ok) {
    console.log('::error::Actions 워크플로 목록을 조회하지 못했다.')
    console.log(r.out)
    die(2, '')
  }
  const live = r.out.split('\n').filter(Boolean).map((l) => JSON.parse(l))
  const g = spawnSync('git', ['-C', ROOT, 'ls-files', '.github/workflows'], { encoding: 'utf8', windowsHide: true })
  if (g.status !== 0) die(2, `git ls-files 실패\n${g.stderr || g.error?.message || ''}`)
  const committed = workflowFiles(g.stdout)
  const d = workflowDrift(live, committed)
  if (d.length === 0) {
    console.log(`ok   Actions 워크플로 ${committed.length}개 — 커밋된 파일과 라이브 상태 일치`)
    return 0
  }
  console.log('::error::Actions 워크플로 상태가 커밋된 파일과 다르다')
  for (const x of d) console.log(`  - ${x}`)
  return 1
}

function checkSecurity(repo, cmd) {
  const file = '.github/security-config.json'
  let want
  try {
    want = stripComments(JSON.parse(readFileSync(join(ROOT, file), 'utf8')))
  } catch (e) {
    console.log(`::error::${file} 을 읽지 못했다 — ${e.message}`)
    return 1
  }
  const repoRes = gh(['api', `repos/${repo}`])
  const csRes = gh(['api', `repos/${repo}/code-scanning/default-setup`])
  // ⚠️ 별도 엔드포인트다 — `repos/{o}/{r}` 응답에 private vulnerability reporting 은 없다.
  // 이 줄을 지우면 위 securityDrift 가 `have` 를 못 받아 **매번 드리프트**를 외치게 되므로,
  // 조용히 통과하는 쪽으로는 깨지지 않는다(자가테스트가 두 방향을 다 고정한다).
  const pvrRes = gh(['api', `repos/${repo}/private-vulnerability-reporting`])
  if (!repoRes.ok || !csRes.ok || !pvrRes.ok) {
    // ⚠️ 조회 실패는 **2**다. 이 파일 헤더가 "인증/권한 문제는 2"라고 약속하고 `liveRulesets`는
    // 실제로 `die(2, …)`인데, 이 경로만 1을 돌려주고 있었다 — 토큰이 없어서 못 읽은 것이
    // "설정이 어긋났다"로 보고되면 그게 거짓 신호이고, 헤더의 약속이 여기서만 깨진다.
    // `::error::` 는 stdout 으로 낸다 — die()는 stderr 를 쓰고, 워크플로 명령을 stderr 에서
    // 집어주는지는 이 저장소가 실측한 적이 없다. 있는 관용(console.log)을 유지한다.
    console.log(`::error::보안 설정을 조회하지 못했다(관리자 권한 토큰이 필요하다).`)
    console.log(!repoRes.ok ? repoRes.out : !csRes.ok ? csRes.out : pvrRes.out)
    die(2, '')
  }
  const have = {
    security_and_analysis: JSON.parse(repoRes.out).security_and_analysis,
    code_scanning_default_setup: JSON.parse(csRes.out),
    private_vulnerability_reporting: JSON.parse(pvrRes.out),
    repository: JSON.parse(repoRes.out),
  }
  const diffs = securityDrift(want, have)
  diffs.push(...mirrorDrift(want))
  if (diffs.length === 0) {
    console.log(`ok   ${file}`)
    return 0
  }
  console.log(`::error::${file}: 라이브 보안 · 병합 설정이 정의와 다르다 (${cmd})`)
  for (const d of diffs) console.log(`  - ${d}`)
  return 1
}

// ── 끝 판정 ───────────────────────────────────────────────────────────────────
// 남은 드리프트가 있으면 `check` 도 `apply` 도 exit 1 이다. `apply` 는 룰셋만 고친다 — 보안 기능 · Actions
// 워크플로 드리프트는 남는다. 예전에는 `check` 만 실패했고 `apply` 는 그 드리프트를 찍고도 「적용 완료.」 ·
// exit 0 으로 끝나, 돌린 사람에게 남은 일이 없다고 말했다(등록부 repo-config-apply-exit0-on-security-drift).
// 순수 함수로 둔다 — 자가테스트가 gh 없이 판정을 잰다(main() 의 배선은 모양으로 고정).
export function finish(cmd, drift) {
  if (!drift) return { code: 0, lines: [cmd === 'apply' ? '\n적용 완료.' : '\n설정 일치.'] }
  const lines =
    cmd === 'apply'
      ? [`\n룰셋은 적용했다 — 그러나 ${drift}건 불일치가 남았다(아래는 \`apply\` 가 고치지 않는다).`]
      : [
          `\n${drift}건 불일치. **룰셋** 은 \`node scripts/repo-config.mjs apply\` 로 적용하고,`,
          '실제 설정을 정답으로 받아들이려면 `node scripts/repo-config.mjs pull` 후 커밋하라.',
        ]
  // ⚠️ 위 명령들은 룰셋만 다룬다 — `apply`는 보안 기능을 건드리지 않는다(main() 의 보안 절 주석의 판정).
  // 그 사실을 여기 적지 않으면, 보안 축 드리프트를 본 사람이 `apply`를 돌리고 아무것도 바뀌지 않은 채 끝난다.
  lines.push(
    '보안 기능(secret scanning · CodeQL · private vulnerability reporting)과 병합 설정(`repository`)은 `apply` 대상이 아니다 —',
    '사람이 판정해 GitHub 설정에서 켜거나, `gh api -X PUT repos/<o>/<r>/private-vulnerability-reporting` · `gh api -X PATCH repos/<o>/<r> -F <키>=<값>`(topics 는 `-X PUT repos/<o>/<r>/topics`) 처럼 직접 바꾼다.',
    'Actions 워크플로 상태도 `apply` 대상이 아니다 — 위 목록의 `gh workflow disable|enable <id>` 로 고친다.',
  )
  return { code: 1, lines }
}

// ── 명령 ─────────────────────────────────────────────────────────────────────
// 이 파일을 import해도 실행되지 않아야 한다 — 자가테스트가 네트워크·gh 없이
// canonical()만 검증할 수 있어야 하기 때문이다.
function main() {
  const argv = process.argv.slice(2)
  const cmd = argv.find((a) => !a.startsWith('--')) ?? 'check'
  if (!['check', 'apply', 'pull'].includes(cmd)) die(2, `알 수 없는 명령: ${cmd} (check|apply|pull)`)
  const repo = repoSlug(argv)
  const live = liveRulesets(repo)

  if (cmd === 'pull') {
    for (const { file, body } of desiredFiles()) {
      const l = live.get(body.name)
      if (!l) {
        console.log(`skip ${file} — "${body.name}" 룰셋이 원격에 없다`)
        continue
      }
      writeFileSync(join(ROOT, file), `${JSON.stringify(canonical(l), null, 2)}\n`)
      console.log(`pulled ${file} ← ${repo} "${body.name}"`)
    }
    process.exit(0)
  }

  let drift = 0
  for (const { file, body } of desiredFiles()) {
    const want = canonical(body)
    const l = live.get(body.name)

    if (!l) {
      if (cmd === 'apply') {
        const r = gh(['api', '-X', 'POST', `repos/${repo}/rulesets`, '--input', '-'], { input: JSON.stringify(body) })
        if (!r.ok) die(r.code, `룰셋 "${body.name}" 생성 실패\n${r.out}`)
        console.log(`created ${repo} "${body.name}" (정의: ${file})`)
        continue
      }
      console.log(`::error::${file}: "${body.name}" 룰셋이 ${repo}에 없다`)
      drift++
      continue
    }

    const have = canonical(l)
    if (JSON.stringify(have) === JSON.stringify(want)) {
      console.log(`ok  ${file} — ${repo} "${body.name}" 일치`)
      continue
    }

    if (cmd === 'apply') {
      const r = gh(['api', '-X', 'PUT', `repos/${repo}/rulesets/${l.id}`, '--input', '-'], { input: JSON.stringify(body) })
      if (!r.ok) die(r.code, `룰셋 "${body.name}" 적용 실패\n${r.out}`)
      console.log(`applied ${file} → ${repo} "${body.name}"`)
      continue
    }

    drift++
    console.log(`::error::${file}: ${repo} "${body.name}" 설정이 정의와 다르다`)
    console.log('--- 커밋된 정의(want) ---')
    console.log(JSON.stringify(want, null, 2))
    console.log('--- 실제 GitHub 설정(have) ---')
    console.log(JSON.stringify(have, null, 2))
  }

  // ── 보안 기능(secret scanning · CodeQL default setup) ────────────────────────
  // 룰셋과 같은 부류다 — 웹 UI 토글 하나로 바뀌고 CI는 그것을 볼 수 없다. 그래서 원하는
  // 상태를 `.github/security-config.json`에 두고 여기서 대조한다.
  // ⚠️ `apply`는 하지 않는다. 보안 기능을 켜고 끄는 것은 스크립트가 아니라 사람의 판정이고,
  //    특히 push protection은 기여자의 push 동작을 바꾼다.
  drift += checkSecurity(repo, cmd)
  drift += checkWorkflows(repo)

  const { code, lines } = finish(cmd, drift)
  for (const l of lines) console.log(l)
  // exitCode 로 둔다 — process.exit() 는 파이프로 가는 stdout 의 남은 쓰기를 자를 수 있다(gh 호출은 전부 동기라
  // 여기서 이벤트 루프가 비고 이 코드로 끝난다).
  process.exitCode = code
}

// process.argv[1]은 `node -e '...'`로 import할 때 undefined다 — 가드 없이 호출하면
// pathToFileURL이 throw해서, 정작 import만 하려던 자가테스트가 죽는다.
//
// ⚠️ 이 관용구의 한계: `node -e '<code>' scripts/repo-config.mjs`처럼 **이 파일 경로를
// 인자로 넘기면** 그 값이 argv[1]이 되어 가드가 "직접 실행"으로 오인하고 main()을
// 돌린다. import해 쓰는 쪽은 경로를 인자로 넘기지 말고 cwd 상대 지정자로 import하라
// (scripts/test/test-repo-config.sh가 그 방식이다).
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) main()
