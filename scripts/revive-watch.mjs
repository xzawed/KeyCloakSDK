#!/usr/bin/env node
// revive-watch.mjs — 기각 레지스트리(docs/governance/rejected.md)의 되살릴 조건을 실제로 돌린다(등록부 revive-conditions-unmeasured).
//
// 그 문서는 되살릴 조건을 「돌아가는 명령」으로 적는다 — 다음 세션이 판정을 재현할 수 있게. 그런데 그 명령을 아무도 돌리지
// 않았고, 행 25 개가 전부 손 감시였다(실측 2026-11-16: mypy 행의 「현재 0건」이 낡아 있었다 — 아래 mypy 탐침).
// 그래서 표의 **행마다** 둘 중 하나를 둔다 — 기계가 재는 탐침(PROBES) 또는 기계로 못 재는 이유(MANUAL). 둘 다 없거나 둘 다
// 있거나 표에 없는 이름이면 실패한다(분할 — 새 기각 행은 여기서 분류해야 지나간다).
//
// 쓰임: node scripts/revive-watch.mjs [--partition | --tree] [--require-all] [--mypy-output <파일>] [root]
//   --partition    분류만(PR 마다 · 네트워크 없음)         --tree   트리 탐침까지(네트워크 없음)
//   (기본)         트리 · gh · mypy 탐침 — 쓸 수 없는 탐침은 「못 잼」으로 적고 넘어간다
//   --require-all  못 잰 탐침이 있으면 exit 2(주간 잡 — 조용히 건너뛰지 않는다)
//   --mypy-output  mypy 를 돌리지 않고 저장해 둔 출력으로 판정한다(재판정 · 자가테스트)
//   mypy 탐침은 REVIVE_PY(의존성이 깔린 python)가 있어야 돈다. gh 탐침은 GITHUB_REPOSITORY 가 있으면 그 저장소를 묻는다.
//   exit 0 아무 조건도 안 왔다 · 1 되살릴 조건이 왔거나 기각 근거의 대체물이 사라졌다(그 행을 재판정하라 — SUBSTITUTES)
//   · 2 못 읽음 · 분류 어긋남 · (--require-all) 못 잰 탐침
import { spawnSync } from 'node:child_process'
import { readFileSync, readdirSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { deriveLangs } from './check-known-gaps.mjs'

export const REGISTRY = 'docs/governance/rejected.md'
const MSRV_LEG = /\(Rust \d+\.\d+\)/

/** 표의 행 이름(첫 칸) — `\|` 는 칸 안의 글자다. */
export function rowNames(text) {
  const names = []
  for (const line of text.split(/\r?\n/)) {
    if (!line.startsWith('| ') || /^\|\s*-/.test(line) || line.startsWith('| 기각 |')) continue
    const m = /^\|\s((?:\\\||[^|])*?)\s\|/.exec(line)
    if (m) names.push(m[1].replace(/\\\|/g, '|'))
  }
  return names
}

const read = (root, p) => readFileSync(join(root, p), 'utf8')
// 탐침은 `gh run … --json` 만 쓴다 — -R 로 저장소를 받고 JSON 을 낸다. ⚠️ `gh api` 탐침을 들이면 -R 을 빼야 한다
// (실측: unknown shorthand flag 'R' — api 는 경로에 저장소를 쓴다. 그 분기는 SonarCloud 탐침과 함께 #1259 에서 나갔다).
function gh(args) {
  const repo = process.env.GITHUB_REPOSITORY
  const r = spawnSync('gh', repo ? [...args, '-R', repo] : args, { encoding: 'utf8', maxBuffer: 16 << 20 })
  if (r.error || r.status !== 0) throw new Unavailable(`gh ${args.slice(0, 2).join(' ')} 실패: ${(r.stderr || String(r.error)).trim().split('\n')[0]}`)
  return JSON.parse(r.stdout || '[]')
}
export class Unavailable extends Error {}
const since = (iso) => (r) => (r.createdAt ?? '') >= iso

// 탐침 — { kind, why, run(root) → { revive, detail } }. kind: tree(트리만) · gh(API) · mypy(툴체인).
export const PROBES = {
  '`repo-config`를 required 체크로': {
    kind: 'tree',
    run(root) {
      const b = JSON.parse(read(root, '.github/rulesets/main.json')).bypass_actors
      // 배열이 아니면 못 잰다 — `undefined > 0` 처럼 조용히 「안 옴」이 되지 않게(Grok 레그).
      if (!Array.isArray(b)) throw new Unavailable('main.json 의 bypass_actors 가 배열이 아니다')
      return { revive: b.length > 0, detail: `main.json bypass_actors ${b.length} 개` }
    },
  },
  'examples 모듈에 `<skipPublishing>`': {
    kind: 'tree', // publish mojo 의 aggregator 는 플러그인 jar 의 사실이라 여기서 못 본다 — 판 올림 PR 에서 본다
    run(root) {
      const mods = [...read(root, 'java/pom.xml').matchAll(/<module>([^<]+)<\/module>/g)].map((m) => m[1].trim())
      if (mods.length === 0) throw new Unavailable('java/pom.xml 에 <module> 이 없다')
      const last = mods.at(-1)
      return { revive: !/examples$/.test(last), detail: `마지막 모듈 ${last}` }
    },
  },
  'capability matrix **L열** 가드': { kind: 'tree', run: (root) => tenthLanguage(root) },
  '열 번째 언어 등록 지점 목록': { kind: 'tree', run: (root) => tenthLanguage(root) }, // 「계획」은 사건이다 — 트리에 들어오면 이것이 운다
  '`DEPLOY.md` 3분할': { kind: 'tree', run: (root) => tenthLanguage(root) }, // 자격증명 분실은 사건이다 — 사람이 본다
  '`global.json`으로 .NET SDK 밴드 고정': {
    kind: 'tree', // 판정 당시의 대상 집합 — 바뀌면 그 라인이 서비싱 안인지 다시 본다(SDK 밴드 실패는 dotnet-ci 가 빨갛다)
    run(root) {
      const v = /<TargetFrameworks>([^<]*)<\/TargetFrameworks>/.exec(read(root, 'dotnet/Directory.Build.props'))?.[1]?.trim()
      if (v === undefined) throw new Unavailable('dotnet/Directory.Build.props 에 <TargetFrameworks> 가 없다')
      const set = v.split(';').map((s) => s.trim()).filter(Boolean).sort().join(';') // 공백 · 순서는 대상 집합이 아니다
      return { revive: set !== 'net10.0;net8.0', detail: `TargetFrameworks ${v}` }
    },
  },
  '게시 잡에서 `contents: write` 만 떼는 분리': {
    // 판정 2026-12-16 — 근거 둘이 잡 구성의 사실이다: dotnet 은 그 잡이 빌드(제3자 코드)와 게시 키(`id-token: write`)를 같이 쥐어
    // 떼어 낼 쓰기 권한이 더 작다 · php 는 그 잡이 제3자 코드를 안 돌린다. 어느 쪽이든 바뀌면 다시 판정한다.
    kind: 'tree',
    run(root) {
      const writers = (f) => {
        const text = uncommented(f, read(root, `.github/workflows/${f}`))
        const blocks = jobBlocks(text).filter((b) => grants(b, 'contents'))
        if (blocks.length === 0) throw new Unavailable(`${f} 에 contents: write 잡이 없다`)
        return blocks
      }
      const dn = writers('dotnet-release.yml'), php = writers('php-release.yml')
      // 쓰기 잡이 늘어도(Release 만 하는 잡) 빌드 + 게시 키를 같이 쥔 쓰기 잡이 하나라도 남아 있으면 근거는 그대로다(Grok 레그).
      const dnHeld = dn.some((b) => grants(b, 'id-token') && /\bdotnet (?:build|test|pack)\b/.test(b))
      // 명령은 줄 머리나 셸 연산자 뒤만 센다 — 릴리스 노트 printf 안의 `composer require …` 는 실행이 아니다. 액션은 체크아웃 ·
      // 증명 둘 밖이면 전부 센다 — 근거가 「git · gh · 증명 액션뿐」이다.
      const tool = /(?:^\s*(?:-\s+)?(?:run:\s*["']?)?|&&\s*|\|\|?\s*|;\s*)(composer|npm|npx|pip3?|dotnet|mvn|\.?\/?gradlew?|cargo|bundle|go (?:build|run|test))\b|^\s*(?:-\s+)?uses:\s*["']?(?!actions\/(?:checkout|attest-build-provenance)@)([^\s"']+)/gm
      const phpTools = php.flatMap((b) => [...b.matchAll(tool)].map((m) => m[1] ?? m[2]))
      return {
        revive: !dnHeld || phpTools.length > 0,
        detail: `dotnet 쓰기 잡 ${dn.length} · 빌드 + 게시 키 동거 ${dnHeld ? '예' : '아니오'} · php 쓰기 잡 ${php.length} · 패키지 도구 ${phpTools.length ? phpTools.join(' · ') : '없음'}`,
      }
    },
  },
  'Rust `stable` 레그의 clippy 고정': {
    // 판정 2026-08-28 — 조건은 「stable 레그만 실패(MSRV 레그는 통과)」 **그리고 그것이 무관한 PR 을 막을 때」다. 그 PR 자신의
    // 새 코드에 새 lint 가 걸린 것은 레그의 목적대로라(2026-10-29 jwks-max-age 의 두 실행 — manual_is_multiple_of, 2026-11-16
    // 재판정) 한 브랜치 안의 실패는 세지 않는다 — **서로 다른 브랜치 둘 이상**이 같은 꼴로 깨질 때가 그 신호다.
    kind: 'gh',
    run() {
      const runs = gh(['run', 'list', '--workflow', 'rust-ci.yml', '--status', 'failure', '--limit', '30', '--json', 'databaseId,createdAt,headBranch']).filter(since('2026-08-28'))
      const only = runs.filter((r) => {
        const jobs = gh(['run', 'view', String(r.databaseId), '--json', 'jobs']).jobs ?? []
        const stable = jobs.find((j) => /\(Rust stable\)/.test(j.name))
        const msrv = jobs.find((j) => MSRV_LEG.test(j.name))
        return stable?.conclusion === 'failure' && msrv?.conclusion === 'success'
      })
      const branches = [...new Set(only.map((r) => r.headBranch))]
      return { revive: branches.length >= 2, detail: `판정 뒤 실패 ${runs.length} · stable 레그만 ${only.length}(브랜치 ${branches.length}${branches.length ? `: ${branches.join(' · ')}` : ''})` }
    },
  },
  '릴리스 순차머지 가드': {
    // 판정 2026-08-23 — dispatch-release 는 한 그룹이라, 나중 push 가 **대기 중인** 실행을 취소하면 스텝을 하나도 돌리지 않은
    // cancelled 로 남는다(기각 행의 말 그대로). 사람이 누른 Cancel 은 도는 중이라 스텝이 있다 — 그것은 세지 않는다(Grok 레그).
    kind: 'gh',
    run() {
      const runs = gh(['run', 'list', '--workflow', 'dispatch-release.yml', '--status', 'cancelled', '--limit', '20', '--json', 'databaseId,createdAt']).filter(since('2026-08-23'))
      const pending = runs.filter((r) => (gh(['run', 'view', String(r.databaseId), '--json', 'jobs']).jobs ?? []).every((j) => (j.steps ?? []).length === 0))
      return { revive: pending.length > 0, detail: `판정 뒤 취소된 dispatch-release ${runs.length} · 그중 스텝 없이(대기 중) ${pending.length}` }
    },
  },
  'mypy를 `python/tests`로 확장': {
    kind: 'mypy', // 그 부류는 「시험이 SDK API 를 잘못 부른다」다 — SDK 클래스 이름을 가리키는 call-arg · attr-defined 만 센다
    run(root, opts) {
      const out = opts.mypyOutput ?? runMypy(root)
      const hits = mypySdkErrors(out, sdkClasses(root))
      const total = out.split(/\r?\n/).filter((l) => /: error: /.test(l)).length
      return { revive: hits.length > 0, detail: `오류 ${total} 중 SDK 이름의 call-arg · attr-defined ${hits.length}${hits.length ? ` — ${hits.slice(0, 3).join(' · ')}` : ''}` }
    },
  },
}

// 기계로 못 재는 행 — 이유 한 줄. 이유가 「사건 · 실험 · 사람의 판정」이면 그것이 올 때 사람이 이 표를 본다.
export const MANUAL = {
  '금칙 문구 린트': '문맥으로 갈리는 판정이다 — 정규식이 수렴하지 않는다는 것이 기각 이유다',
  '문서 내부 수치 자기일치': '「드리프트가 실측될 때」는 사건이다 — 문서 감사 · check-docs 가 마주칠 때 판정한다',
  '퀵스타트 「중복」 삭제': '두 예제의 뜻이 갈렸는지는 뜻의 비교다 — 기계로 재지 않는다',
  'pre-1.0 문단 통합': '되살아난 문단을 찾을 글이 정해져 있지 않다(전제는 이미 소멸)',
  '게차 그룹화': '스펙 개정이라는 사람의 행위가 조건이다',
  'CLAUDE.md 생성물화': 'doc-guard 원천을 옮기는 설계 변경이 조건이다',
  '정식/RC 축 `claim_at` 신설': '런북이 무엇을 서술해야 하는가는 사람의 판정이다',
  'GitHub Release를 아홉 언어로 대칭화': '저장소 밖 소비자 도구의 행동이 조건이다',
  'KGP 2.4.20': '판 올림 실험(KGP 를 올려 CodeQL 잡 로그를 본다)이 조건이다',
  '전 워크플로 `persist-credentials: false` 강제': '사람의 정책 결정이 조건이다 — 쓰기 토큰 + 체크아웃은 check-ci-permissions 규칙 1b 가 이미 집행한다',
  '`release-readiness.sh` 의 원격 태그 대조': '도구가 틀린 답을 한 사건의 관측이 조건이다',
  '「천장 핀에는 `ignore` 도」 가드': '제약 선언의 설계 변경, 또는 머지 전 관측이 조건이다',
  'php-semver V154 면제': '리포트가 php 레인의 API 호환 실행 안에서만 생긴다 — 그것이 MAJOR 면 그 레인이 빨갛다',
  '`with:` 시크릿에 빈값 검사': 'with: 입력과 잡 env 를 짝짓는 파서가 없다 — 새 자리는 그것을 더하는 PR 의 일이다',
  '`[no-changelog: …]` 이유 검사': '노트 누락의 관측이라는 사건이 조건이다 — 이유의 충분함은 뜻의 판정이라 기계가 재지 않는다',
  'kotlin 취소된 `validate` 즉시 반환': '소비자의 보고라는 사건이 조건이다',
  'PHP 브랜치 커버리지 게이트': '툴체인 실행 시간 실측이 조건이다 — 그 실행이 잡 한도를 크게 넘어(37 분에 28 %) 주간 탐침으로 돌리지 않는다',
  '하네스 이미지에 dependabot `docker`': '하한에 안 묶인 줄이 낡아 난 사고라는 사건이 조건이다',
  '비밀번호(ROPC) 그랜트 공개 API': '소비자의 요구와 BCP 개정이라는 사건이 조건이다',
  '재시도 · 요청 로깅 훅': '소비자의 요구라는 사건이 조건이다',
}

// 기각 근거가 기대는 대체물 — 「이미 다른 것이 본다」(체크리스트 2)로 내린 기각은 그것이 사라지면 근거가 사라진다(등록부
// gate-substitutes-unasserted). 실례: SonarCloud 퇴역(#1259)으로 java 린트 게이트 기각의 「대신」이 비었다 — 그때는 되살릴
// 조건이 마침 Sonar 의 입력이라 탐침이 잡았을 뿐이다. 그래서 표의 **행마다** 둘 중 하나를 둔다 — 근거가 기대는 것을 트리에서
// 찾는 단언 목록({ what, file, re }), 또는 **단언하지 않는 이유** 한 줄(문자열 — 기대는 것이 없거나, 한 자리로 특정되지 않는다).
// 단언은 그 파일의 **주석을 걷은** 본문에서 찾는다(주석 속 사본이 대체물 행세를 하지 않게). 파일이 없거나 못 찾으면 그 행의
// 근거가 사라졌다 — exit 1. ⚠️ 글자의 존재만 본다 — 지워지거나 개명된 대체물(퇴역이 실제로 온 꼴)을 보고, 약해진 것은 못 본다.
const RELEASE_GUARD = /^\s*(?:-\s+)?name: Derive version from tag and verify it matches \S/m
const HYGIENE = '.github/workflows/repo-hygiene.yml'
export const SUBSTITUTES = {
  '문서 내부 수치 자기일치': [
    { what: '게시 개수 SSOT DF_PUBLISHED', file: 'scripts/lib/deploy-facts.sh', re: /^DF_PUBLISHED="/m },
    { what: 'DF_PUBLISHED 로 게시 개수 문장을 대조하는 가드', file: 'scripts/test/test-publication-claims.sh', re: /\$DF_PUBLISHED\b/ },
    { what: '그 가드를 PR 마다 돌리는 줄', file: HYGIENE, re: /^\s*(?:-\s+)?(?:run:\s*)?sh scripts\/test\/test-publication-claims\.sh\b/m },
  ],
  // 「매니페스트 파생은 doc-facts 를 자기대조로 만든다」 — 그 대조가 지금 돈다는 것이 근거의 반쪽이다.
  'CLAUDE.md 생성물화': [{ what: '문서를 매니페스트와 대조하는 doc-facts(check-docs --min-facts)', file: HYGIENE, re: /node scripts\/check-docs\.mjs \. --strict\b.*--min-facts=[1-9]/ }],
  // 「MAJOR 만 보는 게이트에 닿지 않는다」 · MANUAL 「MAJOR 면 그 레인이 빨갛다」 — 둘 다 이 게이트에 기댄다.
  'php-semver V154 면제': [{ what: 'MAJOR 만 실패시키는 php API 게이트', file: '.github/workflows/php-ci.yml', re: /^\s*node scripts\/check-php-api-compat\.mjs\b/m }],
  '`release-readiness.sh` 의 원격 태그 대조': ['kotlin', 'node', 'python', 'ruby', 'rust'].map((l) => ({
    what: `${l} 릴리스의 태그↔매니페스트 가드`,
    file: `.github/workflows/${l}-release.yml`,
    re: RELEASE_GUARD,
  })),
  '게시 잡에서 `contents: write` 만 떼는 분리': '근거는 잡 구성(위 탐침이 잰다)과 룰셋이다 — 룰셋은 .json 이라 단언 규칙 밖이고 repo-config.mjs check 가 본다',
  'Rust `stable` 레그의 clippy 고정': [{ what: '의존을 잡는 clippy --locked', file: '.github/workflows/rust-ci.yml', re: /\bcargo clippy --locked\b/ }],
  '「천장 핀에는 `ignore` 도」 가드': [
    { what: 'dependabot 잡의 빨강을 매일 보는 워크플로', file: '.github/workflows/dependabot-health.yml', re: /^name: dependabot-health\s*$/m },
    { what: '그 빨강을 이슈로 여는 감시 목록', file: '.github/workflows/nightly-alert.yml', re: /^\s*- dependabot-health\s*$/m },
  ],
  '`global.json`으로 .NET SDK 밴드 고정': [{ what: '새 분석기를 막는 AnalysisLevel 8.0', file: 'dotnet/Directory.Build.props', re: /<AnalysisLevel>\s*8\.0\s*<\/AnalysisLevel>/ }],
  'examples 모듈에 `<skipPublishing>`': [{ what: '번들에서 examples 를 빼는 excludeArtifacts', file: 'java/pom.xml', re: /<excludeArtifact>\s*keycloak-sdk-examples\s*<\/excludeArtifact>/ }],
  '전 워크플로 `persist-credentials: false` 강제': [
    { what: '쓰기 토큰 + 체크아웃을 집행하는 규칙 1b(하한과 함께)', file: HYGIENE, re: /check-ci-permissions\.mjs\b.*--min-write-checkout=[1-9]/ },
  ],
  // 규칙 8 이 보는 것은 잡 env 다 — 짝은 같은 **파일**까지만 본다(잡 단위 짝짓기는 위 MANUAL 의 이유 그대로 파서가 없다).
  '`with:` 시크릿에 빈값 검사': [
    { what: '그 env 를 보는 규칙 8 의 실행(check-ci-permissions)', file: HYGIENE, re: /node scripts\/check-ci-permissions\.mjs \./ },
    ...[
      ['release.yml', 'MAVEN_GPG_PRIVATE_KEY'],
      ['dispatch-release.yml', 'RELEASE_APP_ID'],
      ['dispatch-release.yml', 'RELEASE_APP_PRIVATE_KEY'],
    ].map(([f, s]) => ({ what: `${s} 의 env 형제`, file: `.github/workflows/${f}`, re: new RegExp(`^\\s+[A-Z][A-Z0-9_]*: \\$\\{\\{ *secrets\\.${s} *\\}\\}`, 'm') })),
  ],
  // 「자리표시만 거른다」 — 그 거름과 그것을 PR 마다 돌리는 줄이 근거의 반쪽이다(나머지 반쪽 PR 리뷰는 트리에 없다).
  '`[no-changelog: …]` 이유 검사': [
    { what: '자리표시 이유를 빈칸으로 보는 거름(_exemptions)', file: 'scripts/test/test-changelog-landing.sh', re: /^_exemptions\(\) \{\n[^\n]*\n\s*\| grep -v -e '\^\[\[:space:\]\]\*</m },
    { what: '그 검사를 PR 마다 돌리는 줄', file: HYGIENE, re: /^\s*(?:-\s+)?(?:run:\s*)?sh scripts\/test\/test-changelog-landing\.sh\b/m },
  ],
  '금칙 문구 린트': '근거는 정규식의 비수렴이다 — 기대는 가드가 없다',
  '퀵스타트 「중복」 삭제': '근거의 「README 펜스를 겨누는 가드」를 행이 이름으로 대지 않아 한 자리로 특정되지 않는다',
  'pre-1.0 문단 통합': '전제 소멸 — 기댈 대상이 없다',
  // 「태그 라우팅」은 CLAUDE.md 게차 스텁 줄의 `(Java)` 꼴 태그다(#192 원장) — `paths:` 프론트매터가 아니다(독립 재리뷰 지목).
  '게차 그룹화': '전제 소멸 — 태그 붙은 게차 스텁이 #228 에서 CLAUDE.md 를 떠났다(77 → 0 · 포인터 88 → 3). 묶을 대상도 기댈 라우팅도 없다',
  'mypy를 `python/tests`로 확장': '근거는 실측한 잡음의 비율이다',
  '정식/RC 축 `claim_at` 신설': '근거는 접두 매치로 그날 공허해지는 것이다',
  '`DEPLOY.md` 3분할': '근거는 결합 실측(인바운드 인용 · 경로 고정)이다',
  '릴리스 순차머지 가드': '근거는 시험할 수 없다는 것이다(대기 중 취소된 실행은 스텝이 0)',
  'GitHub Release를 아홉 언어로 대칭화': '근거는 쓰기 권한 확대 대 서식뿐인 이득이다',
  '`repo-config`를 required 체크로': '근거는 멈춘 required 를 아무도 못 푼다는 것이다(위 탐침이 잰다)',
  'capability matrix **L열** 가드': '기대는 것(「단위 · E2E 가 같은 커밋에서 먼저 깬다」)이 아홉 레인의 시험 전체라 한 자리로 특정되지 않는다 — 조건은 열 번째 언어 탐침이 잰다',
  'KGP 2.4.20': '근거는 외부 도구(CodeQL)의 지원 지연이다',
  'kotlin 취소된 `validate` 즉시 반환': '근거는 새 위험(취소마다 스레드 · 상한 없는 배경 조회)이다 — 기대는 가드가 없다',
  '열 번째 언어 등록 지점 목록': [
    { what: '손 목록 가드를 트리 언어와 분할 대조하는 축', file: 'scripts/test/test-lang-universe.sh', re: /^lu_guard check-admin-capability\.mjs /m },
    { what: '그 축을 PR 마다 돌리는 줄', file: HYGIENE, re: /^\s*(?:-\s+)?(?:run:\s*)?sh scripts\/test\/test-lang-universe\.sh\b/m },
  ], // 행의 다른 반쪽(플레이북 5단계)은 .md 라 단언하지 않는다 — uncommented 가 HTML 주석 규칙을 모른다(사본 금지: check-docs 소유)
  'PHP 브랜치 커버리지 게이트': '근거는 드라이버 사실(PCOV 는 가지가 없다)과 실행 시간 실측이다 — 기대는 가드가 없다',
  // 「EOL 은 주간 check-base-image-eol.mjs」 — 그 잡과 그 빨강을 이슈로 여는 감시가 근거의 반쪽이다.
  '하네스 이미지에 dependabot `docker`': [
    { what: '줄마다 지원 종료를 보는 주간 잡', file: '.github/workflows/security-audit.yml', re: /^\s*run: node scripts\/check-base-image-eol\.mjs \.\s*$/m },
    { what: '그 빨강을 이슈로 여는 감시 목록', file: '.github/workflows/nightly-alert.yml', re: /^\s*- security-audit\s*$/m },
  ],
  '비밀번호(ROPC) 그랜트 공개 API': '근거는 RFC 9700 의 금지다 — 기대는 가드가 없다(하네스 픽스처는 근거가 아니라 쓰임이다)',
  '재시도 · 요청 로깅 훅': '근거는 설계 판단이다(간격 · 멱등성은 호출자 몫, 훅은 비밀을 넘긴다) — 기대는 가드가 없다',
}

/** 주석을 걷은 본문 — 규칙을 모르는 확장자는 null(조용히 원문을 보지 않게 분할이 막는다). */
export function uncommented(path, text) {
  if (/\.(ya?ml|sh)$/.test(path)) return text.split(/\r?\n/).filter((l) => !/^\s*#/.test(l)).map((l) => l.replace(/\s+#\s.*$/, '')).join('\n')
  // 공백으로 바꾼다(저장소 관례) — 빈 문자열이면 걷은 자리에서 `<!--` 가 다시 맞붙을 수 있다(CodeQL js/incomplete-multi-character-sanitization).
  if (/\.(xml|props)$/.test(path)) return text.replace(/<!--[\s\S]*?-->/g, ' ')
  return null
}

/** 워크플로의 잡 블록 — `jobs:` 아래 두 칸 들여 쓴 키에서 다음 그 키까지(주석은 걷은 본문을 받는다). */
export function jobBlocks(text) {
  const lines = text.split(/\r?\n/)
  const at = lines.findIndex((l) => /^jobs:\s*$/.test(l))
  if (at < 0) return []
  const out = []
  for (const l of lines.slice(at + 1)) {
    if (/^\S/.test(l)) break
    if (/^ {2}[\w-]+:\s*$/.test(l)) out.push(l)
    else if (out.length) out[out.length - 1] += `\n${l}`
  }
  return out
}

/** 잡 블록이 그 권한에 write 를 주는가 — 블록 꼴 · 흐름 꼴(`{ … }`) · `write-all` · 따옴표 값(Grok 레그). */
export function grants(block, scope) {
  if (/^\s+permissions:\s*["']?write-all["']?\s*$/m.test(block)) return true
  const q = (s) => `["']?${s}["']?`
  if (new RegExp(`^\\s+${q(scope)}:\\s*${q('write')}\\s*$`, 'm').test(block)) return true
  const flow = /^\s+permissions:\s*\{([^}]*)\}/m.exec(block)?.[1]
  return flow !== undefined && new RegExp(`(?:^|,)\\s*${q(scope)}\\s*:\\s*${q('write')}\\s*(?:,|$)`).test(flow)
}

/** 사라진 대체물 — 단언마다 파일이 없거나 주석 밖에서 못 찾으면 { what, file, why }. */
export function missingSubstitutes(root, checks) {
  const gone = []
  for (const c of checks) {
    let text
    try {
      text = read(root, c.file)
    } catch (e) {
      if (e.code !== 'ENOENT') throw e
      gone.push({ ...c, why: '파일이 없다' })
      continue
    }
    if (!c.re.test(uncommented(c.file, text))) gone.push({ ...c, why: '주석 밖에서 못 찾았다' })
  }
  return gone
}

function tenthLanguage(root) {
  const langs = deriveLangs(root)
  return { revive: langs.length > 9, detail: `트리 언어 ${langs.length} 개(판정 당시 9)` }
}

/** SDK 가 정의한 클래스 이름 — python/src/keycloak_sdk/**.py 의 `class X`. */
export function sdkClasses(root) {
  const names = new Set()
  const walk = (d) => {
    for (const e of readdirSync(d)) {
      const p = join(d, e)
      if (statSync(p).isDirectory()) walk(p)
      else if (e.endsWith('.py')) for (const m of readFileSync(p, 'utf8').matchAll(/^class (\w+)/gm)) names.add(m[1])
    }
  }
  walk(join(root, 'python/src/keycloak_sdk'))
  return names
}

/** mypy 출력에서 SDK 이름을 가리키는 call-arg · attr-defined 오류 줄. */
export function mypySdkErrors(output, classes) {
  return output
    .split(/\r?\n/)
    .filter((l) => /: error: .*\[(?:call-arg|attr-defined)\]\s*$/.test(l))
    .filter((l) => /Module "keycloak_sdk/.test(l) || [...l.matchAll(/"([A-Za-z_]\w*)"/g)].some((m) => classes.has(m[1])))
    .map((l) => l.replace(/^.*?([^\\/]+:\d+): error: /, '$1: ').trim())
}

function runMypy(root) {
  const py = process.env.REVIVE_PY
  if (!py) throw new Unavailable('REVIVE_PY 가 없다(의존성이 깔린 python)')
  const r = spawnSync(py, ['-m', 'mypy', 'tests', '--disable-error-code=no-untyped-def'], { cwd: join(root, 'python'), encoding: 'utf8', maxBuffer: 16 << 20 })
  // mypy: 0 오류 없음 · 1 오류 있음 · 2 이상 · 실행 실패는 못 잼이다.
  if (r.error || (r.status !== 0 && r.status !== 1)) throw new Unavailable(`mypy 실행 실패: ${(r.stderr || String(r.error)).trim().split('\n')[0]}`)
  return r.stdout
}

/** 분류 어긋남 — 표에 있는데 분류 없음 · 둘 다 · 표에 없는 분류(유령). 대체물 분류도 같은 꼴로 본다(subs 는 자가테스트가 바꿔 넣는다). */
export function partitionProblems(names, subs = SUBSTITUTES) {
  const out = []
  const known = new Set(names)
  for (const n of names) {
    const p = n in PROBES, m = n in MANUAL
    if (!p && !m) out.push(`분류 없는 행: ${n} — PROBES 에 탐침을 두거나 MANUAL 에 이유를 적는다`)
    if (p && m) out.push(`탐침과 수동이 둘 다인 행: ${n}`)
  }
  for (const n of [...Object.keys(PROBES), ...Object.keys(MANUAL)]) if (!known.has(n)) out.push(`표에 없는 분류(유령): ${n}`)
  if (new Set(names).size !== names.length) out.push('표에 같은 이름의 행이 둘 이상이다')
  // ⚠️ 문구가 위 분할의 문구를 부분 문자열로 품지 않게 한다 — 품으면 위 검사를 지운 변이가 이 문구로 통과한다(실측 SILENT).
  for (const n of names) {
    const s = subs[n]
    if (s === undefined) out.push(`대체물이 분류되지 않은 행: ${n} — SUBSTITUTES 에 단언을 두거나 단언하지 않는 이유를 적는다`)
    else if (Array.isArray(s) ? s.length === 0 : typeof s !== 'string' || !s.trim()) out.push(`대체물 분류가 비었다: ${n}`)
    else if (Array.isArray(s)) for (const c of s) if (uncommented(c.file, '') === null) out.push(`주석 규칙을 모르는 대체물 파일: ${c.file} (${n})`)
  }
  for (const n of Object.keys(subs)) if (!known.has(n)) out.push(`표에 없는 대체물 분류(유령): ${n}`)
  return out
}

function main() {
  const args = process.argv.slice(2)
  const flag = (f) => {
    const i = args.indexOf(f)
    if (i >= 0) args.splice(i, 1)
    return i >= 0
  }
  const partitionOnly = flag('--partition'), treeOnly = flag('--tree'), requireAll = flag('--require-all')
  let mypyOutput
  const mi = args.indexOf('--mypy-output')
  if (mi >= 0) {
    mypyOutput = readFileSync(args[mi + 1], 'utf8')
    args.splice(mi, 2)
  }
  if (args.some((a) => a.startsWith('--'))) {
    console.error(`::error::모르는 옵션: ${args.find((a) => a.startsWith('--'))}`)
    process.exit(2)
  }
  // ⚠️ 기본 루트는 `fileURLToPath` 로 푼다 — `.pathname` 은 `%20` 을 풀지 않는다(check-workflow-paths.mjs 와 같다).
  const root = args[0] ?? fileURLToPath(new URL('..', import.meta.url))
  let names
  try {
    names = rowNames(read(root, REGISTRY))
  } catch (e) {
    console.error(`::error::${REGISTRY} 를 읽지 못했다 — ${e.message}`)
    process.exit(2)
  }
  if (names.length === 0) {
    console.error(`::error::${REGISTRY} 에서 기각 행을 0 개 읽었다 — 0 개를 훑고 통과하지 않는다`)
    process.exit(2)
  }
  const problems = partitionProblems(names)
  for (const p of problems) console.error(`::error::${p}`)
  const nProbe = names.filter((n) => n in PROBES).length
  const nSub = names.filter((n) => Array.isArray(SUBSTITUTES[n])).length
  console.log(`기각 행 ${names.length} · 탐침 ${nProbe} · 수동 ${names.length - nProbe} · 대체물에 기대는 행 ${nSub}`)
  if (problems.length > 0) process.exit(2)
  if (partitionOnly) return
  // 대체물은 트리의 사실이라 --tree 에서도 잰다 — 지우는 PR 이 그 자리에서 빨갛다(repo-hygiene).
  let lost = 0
  for (const n of names.filter((x) => Array.isArray(SUBSTITUTES[x]))) {
    const gone = missingSubstitutes(root, SUBSTITUTES[n])
    if (gone.length > 0) lost++
    console.log(`${gone.length ? '!! 대체물이 사라졌다' : 'ok'}  [대체] ${n} — ${gone.length ? gone.map((g) => `${g.what}(${g.file} · ${g.why})`).join(' · ') : `단언 ${SUBSTITUTES[n].length} 개 있음`}`)
    for (const g of gone) console.error(`::error::기각 근거의 대체물이 사라졌다 — ${n}: ${g.what}(${g.file} · ${g.why}) (${REGISTRY} 의 그 행을 재판정하라)`)
  }
  let revived = 0, unmeasured = 0
  for (const n of names.filter((x) => x in PROBES)) {
    const p = PROBES[n]
    if (treeOnly && p.kind !== 'tree') continue
    try {
      const r = p.run(root, { mypyOutput })
      if (r.revive) revived++
      console.log(`${r.revive ? '!! 되살릴 조건이 왔다' : 'ok'}  [${p.kind}] ${n} — ${r.detail}`)
      if (r.revive) console.error(`::error::되살릴 조건이 왔다 — ${n}: ${r.detail} (${REGISTRY} 의 그 행을 재판정하라)`)
    } catch (e) {
      if (!(e instanceof Unavailable)) throw e
      unmeasured++
      console.log(`못 잼  [${p.kind}] ${n} — ${e.message}`)
    }
  }
  console.log(`되살릴 조건 ${revived} · 대체물을 잃은 행 ${lost} · 못 잰 탐침 ${unmeasured}`)
  if (revived > 0 || lost > 0) process.exit(1)
  if (requireAll && unmeasured > 0) {
    console.error(`::error::못 잰 탐침 ${unmeasured} 개 — --require-all 이다(조용히 건너뛰지 않는다)`)
    process.exit(2)
  }
}

if (process.argv[1] && import.meta.url.endsWith(process.argv[1].replace(/\\/g, '/').split('/').pop())) {
  try {
    main()
  } catch (e) {
    console.error(`::error::판정 불가 — 예상하지 못한 오류: ${e.stack ?? e}`)
    process.exit(2)
  }
}
