#!/usr/bin/env node
// Keycloak 서버 이미지 태그 일치 가드 (등록부 keycloak-server-tag-ssot).
//
// 아홉 언어의 통합 테스트 · 하네스 · 문서가 `quay.io/keycloak/keycloak:<태그>` 를 각자 적는다. 아홉 언어 픽스처는
// 한 상수를 읽을 수 없어 문자열이 복제될 수밖에 없다 — 그래서 **선언 자리를 하나 더 두지 않고** 복제본끼리 맞춘다:
//   (1) 추적 파일의 모든 언급을 파싱하고(언급 수 == 파싱 수 — 못 읽는 꼴은 조용히 빠지지 않는다),
//   (2) 서로 다른 값이 정확히 하나이며,
//   (3) 언급 수가 --min 이상이다(읽는 자리가 사라지면 공허한 초록이 되지 않게).
// 태그는 떠다니는 마이너(26.6)다 — 패치 · digest 를 적지 않는 이유는 docs/reference/compatibility.md 의 표 아래 주석.
// 서버 라인 ↔ rust `keycloak` 크레이트 라인의 조인은 check-dependabot-ignores.mjs 의 serverPins 가 소유한다(다른 질문).
//
// 사용: node scripts/check-keycloak-server-tag.mjs [<루트>] [--min=<n>]   — 종료 0 일치 · 1 갈림/못 읽음 · 2 실행 불가
import { execFileSync } from 'node:child_process'
import { readFileSync, existsSync } from 'node:fs'
import { join } from 'node:path'

const args = process.argv.slice(2)
const root = args.find((a) => !a.startsWith('--')) ?? '.'
const minArg = args.find((a) => a.startsWith('--min='))
const min = minArg ? Number(minArg.slice(6)) : 1
if (!Number.isInteger(min) || min < 1) {
  console.error(`--min='${minArg}' 은 1 이상의 정수가 아니다 — 공허 하한이 무력화된다`)
  process.exit(2)
}

// 이력 — 그날의 태그를 적은 서사라 움직이지 않는다.
const HISTORY = [/^CHANGELOG\.md$/, /^changelog\//, /^changelog\.d\//, /^docs\/superpowers\//]
// 다른 태그를 일부러 싣는 픽스처. 이유를 적고, 더는 언급이 없으면(낡은 면제) 실패한다.
const EXEMPT = {
  'scripts/test/test-dependabot-ignores.sh': '서버 태그를 26.7 로 옮겨 조인이 빨개지는지 보는 변이 픽스처',
  'scripts/test/test-keycloak-server-tag.sh': '이 가드의 자가테스트 — 갈린 태그를 일부러 심는다',
  'scripts/check-keycloak-server-tag.mjs': '이 가드 자신 — 이미지 이름을 정규식 원문으로 싣는다',
}

const MENTION = /quay\.io\/keycloak\/keycloak(?![\w-])/g
// 태그 뒤에 참조 글자가 남으면(`26.6.x` · `26.6!` · 짧은 digest) 읽지 않는다 — 앞부분만 읽어 26.6 으로 치면 거짓 초록이다.
const TAG = String.raw`(\d+(?:\.\d+)*(?:-[0-9A-Za-z.]+)?(?:@sha256:[0-9a-f]{64})?)(?![\w.@:!-])`
const FORMS = [
  new RegExp(String.raw`quay\.io/keycloak/keycloak:${TAG}`, 'g'), // 이미지 참조 한 덩어리
  new RegExp(String.raw`"quay\.io/keycloak/keycloak"\s*,\s*"${TAG}"`, 'g'), // rust GenericImage::new(이름, 태그)
]

let files
try {
  files = execFileSync('git', ['-C', root, 'ls-files', '-z'], { encoding: 'utf8' }).split('\0').filter(Boolean)
} catch (e) {
  console.error(`git ls-files 실패(${root}): ${e.message}`)
  process.exit(2)
}

const errors = []
const values = new Map() // 값 → [자리]
let mentions = 0
const exemptSeen = new Set()
for (const f of files) {
  if (HISTORY.some((re) => re.test(f))) continue
  const p = join(root, f)
  if (!existsSync(p)) {
    errors.push(`${f} 는 추적되는데 디스크에 없다 — 건너뛰면 그 안의 태그가 숨는다(체크아웃을 고치고 다시 돈다)`)
    continue
  }
  const text = readFileSync(p, 'utf8')
  if (!text.includes('quay.io/keycloak/keycloak')) continue
  if (f in EXEMPT) {
    exemptSeen.add(f)
    continue
  }
  text.split(/\r?\n/).forEach((line, i) => {
    const raw = [...line.matchAll(MENTION)].length
    if (!raw) return
    const parsed = FORMS.flatMap((re) => [...line.matchAll(re)].map((m) => m[1]))
    if (parsed.length !== raw) {
      errors.push(`${f}:${i + 1} 언급 ${raw} · 읽은 태그 ${parsed.length} — 이 꼴을 FORMS 에 더하거나 태그를 붙여 적어라: ${line.trim().slice(0, 160)}`)
    }
    mentions += raw
    for (const v of parsed) {
      if (!values.has(v)) values.set(v, [])
      values.get(v).push(`${f}:${i + 1}`)
    }
  })
}

for (const f of Object.keys(EXEMPT)) {
  if (!exemptSeen.has(f)) errors.push(`면제표의 ${f} 에 더는 언급이 없다 — 낡은 면제는 지운다`)
}
if (values.size > 1) {
  const byCount = [...values].sort((a, b) => b[1].length - a[1].length)
  errors.push(
    `Keycloak 서버 태그가 ${values.size} 갈래다 — 한 커밋에서 전부 함께 옮긴다:\n` +
      byCount.map(([v, at]) => `  ${v} (${at.length}): ${at.slice(0, 6).join(' · ')}${at.length > 6 ? ' …' : ''}`).join('\n'),
  )
}
if (mentions < min) {
  errors.push(`언급 ${mentions} < --min=${min} — 읽던 자리가 사라졌다(옮겼다면 min 을 같은 커밋에서 낮춘다)`)
}

if (errors.length) {
  for (const e of errors) console.error(e)
  process.exit(1)
}
const nfiles = new Set([...values.values()].flat().map((s) => s.slice(0, s.lastIndexOf(':')))).size
console.log(`OK: Keycloak 서버 태그 ${[...values.keys()][0]} — ${nfiles} 파일 · ${mentions} 자리 (면제 ${exemptSeen.size})`)
