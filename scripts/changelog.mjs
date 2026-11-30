#!/usr/bin/env node
// CHANGELOG 조각 도구 — `changelog.d/` 의 조각을 검사하고(check) 모아 보이고(preview) 릴리스 날짜 절로 옮긴다(release).
// 옛 꼴 `[Unreleased]` 를 조각으로 바꾸는 것은 migrate. 그 범위가 더한 언어는 covered, 잃은 언어는 dropped.
// 게시 판마다 날짜 절이 있는가(태그 자리에서는 그 언어의 대기 조각이 없는가)는 published.
//
// 사용: node scripts/changelog.mjs check [--root=<디렉터리>]
//       node scripts/changelog.mjs preview [<lang>] [--date=YYYY-MM-DD] [--root=<디렉터리>]
//       node scripts/changelog.mjs preview --stats [--root=<디렉터리>]
//       node scripts/changelog.mjs migrate [--root=<디렉터리>] [--date=YYYY-MM-DD]
//       node scripts/changelog.mjs release [--root=<디렉터리>] [--date=YYYY-MM-DD] <lang>=<판> …
//       node scripts/changelog.mjs covered [--root=<디렉터리>] --base=<rev>
//       node scripts/changelog.mjs dropped [--root=<디렉터리>] --base=<rev>
//       node scripts/changelog.mjs published [<lang>=<판>] [--root=<디렉터리>]
//
// 종료 코드: 0 성공 · 1 거부(트리 상태 · 검사 실패 — 쓰기 전) 또는 쓰다 던진 예외(release 는 ok 줄이 없으면 일부가 남았을 수 있다 — git 으로 되돌린다) · 2 사용법.
// ⚠️ 인자 규칙은 changelog-rotate.mjs 를 따른다 — 하위명령마다 받는 `--<이름>=<값>` · 불리언 플래그 `--<이름>` 과 위치 인자 수가
// 아래 표에 있고, 그 밖의 인자 · 모르는 하위명령 · 빈/겹친 `--root=` · `--<이름>=` · 겹친 플래그 · `--<이름>=<값>` 꼴의 플래그는
// 사용법 오류다(플래그는 정확히 `--<이름>` 한 번만 받는다). 오타가 기본 동작으로 떨어지면 「검사가 비었다」가 통과로 읽힌다.
import { execFileSync } from 'node:child_process'
import { existsSync, mkdirSync, readdirSync, readFileSync, unlinkSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { readDeployLangs, readFragmentDir, parseFragment, renderFragment, FRAGMENT_DIR, SECTIONS, DISPLAY } from './lib/changelog-fragments.mjs'
import { HEADING_RE, compileWave, verifyWave, renderPreview, isWaveDate, checkFragmentTree, percentOf } from './lib/changelog-wave.mjs'
import { ROOT_FILE, UNRELEASED_POINTER, VOLUME_DIR, VOLUME_RE, datedReleaseVersion, isUnreleasedPointer, parseLedgerFile, itemsOf } from './lib/changelog-ledger.mjs'

const usage = (msg) => {
  console.error(`changelog: ${msg}\n사용: ${USAGE} — 아무것도 쓰지 않았다`)
  process.exit(2)
}
const reject = (lines) => {
  for (const l of lines) console.error(l)
  process.exit(1)
}
// 트리를 읽는다 — DEPLOY_LANGS 를 못 읽거나 조각 문법이 틀리면 거부(rc 1)다.
const deployLangs = (root) => {
  try {
    return readDeployLangs(root)
  } catch (e) {
    reject([`changelog: ${e.message}`])
  }
}
const pendingFragments = (root, order) => {
  const { fragments, errors } = readFragmentDir(root, order)
  if (errors.length) reject(errors)
  return fragments
}
// `--date=` — 없으면 오늘(이 기계의 지역 날짜). 꼴이 틀리거나 달력에 없는 날이면 사용법 오류다. release 도 이것으로 읽는다.
const today = () => {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
const dateOf = (values) => {
  const date = values.date ?? today()
  if (!isWaveDate(date)) usage(`--date= 는 있는 날짜의 YYYY-MM-DD 다 — ${date}`)
  return date
}
// 루트 원장 — 줄 끝을 LF 로 맞춰 읽는다. 없거나 `## [Unreleased]` 가 하나가 아니면 거부(rc 1)다. migrate · release 가 쓴다.
const readRoot = (root) => {
  const file = join(root, ROOT_FILE)
  if (!existsSync(file)) reject([`changelog: ${ROOT_FILE} 가 없다 — ${file}`])
  const ledger = parseLedgerFile(readFileSync(file, 'utf8').replace(/\r\n/g, '\n'))
  if (ledger.unreleased.length !== 1) reject([`changelog: ${ROOT_FILE} 에 \`## [Unreleased]\` 가 ${ledger.unreleased.length === 0 ? '없다' : '둘이다'}`])
  return { file, ledger, block: ledger.unreleased[0] }
}

// ---- migrate: 옛 꼴 항목 읽기 · 쓰기 전 대조 ----
const ALL_LANGS = '전 언어'
const OLD_ITEM = /^- \*\*\(([^()\n]*)\)\*\* (.*)$/
// `[Unreleased]` 의 항목 글(블록 제목은 뺐다)을 읽는다 → [{ section, langs(DEPLOY_LANGS 순서), body }]. 못 읽는 것은 모아서 거부(rc 1).
function parseOldItems(entries, order) {
  const items = []
  const errors = []
  const E = (why, line) => errors.push(`changelog: ${ROOT_FILE} [Unreleased]: ${why} — ${line.split('\n')[0]}`)
  const byName = Object.fromEntries(Object.entries(DISPLAY).map(([tok, name]) => [name, tok]))
  let section = null
  for (const e of entries) {
    if (e.startsWith('#')) {
      const m = /^### (.+)$/.exec(e)
      if (m && SECTIONS.includes(m[1])) section = m[1]
      else { section = null; E(`모르는 \`###\` 제목 — ${m ? m[1] : e}`, e) }
      continue
    }
    if (e.includes('\n')) { E('항목이 여러 줄(또는 여러 줄 문단)이다 — 한 줄만 받는다', e); continue }
    if (!e.startsWith('- ')) { E('항목이 아니다(문단)', e); continue }
    const m = OLD_ITEM.exec(e)
    if (!m) { E('`- **(<태그>)** <본문>` 꼴이 아니다(태그가 없다)', e); continue }
    if (section === null) { E('`### <절>` 밖의 항목', e); continue }
    const names = m[1].split('·').map((n) => n.trim())
    const bad = []
    if (names.includes('')) bad.push('빈 언어 이름')
    if (names.includes(ALL_LANGS) && names.length > 1) bad.push(`\`${ALL_LANGS}\` 는 혼자 쓴다`)
    for (const n of names) if (n !== '' && n !== ALL_LANGS && !(n in byName)) bad.push(`모르는 언어 이름 — ${n}`)
    const known = names.filter((n) => n in byName)
    const dup = known.find((n, i) => known.indexOf(n) !== i)
    if (dup !== undefined) bad.push(`언어 이름이 겹친다 — ${dup}`)
    if (bad.length) { for (const b of bad) E(b, e); continue }
    items.push({ section, langs: names[0] === ALL_LANGS ? [...order] : order.filter((l) => known.includes(DISPLAY[l])), body: m[2], line: e })
  }
  if (errors.length) reject(errors)
  return items
}
// 쓰기 전 대조 셋 — 어긋나면 거부(rc 1)한다: (a) 렌더한 조각을 parseFragment 로 다시 읽어 같은 값 (b) 원래 항목과 조각의
// (section · 언어 집합 · 본문) 다중집합 (c) renderPreview 의 항목을 원장 파서로 다시 읽은 다중집합.
const keyOf = (section, langs, body) => `${section} | ${[...langs].sort().join(' ')} | ${body}`
const multiset = (keys) => keys.sort().join('\n')
function crossCheck(items, fragments, order) {
  const errors = []
  const parsed = []
  for (const f of fragments) {
    const r = parseFragment(f.name, renderFragment(f, order), order)
    // 조각 문법(공백 · 상한)의 소유자는 parseFragment 하나다 — 그 사유를 그대로 싣고 쓰이지 않은 조각 대신 원래 항목 줄을 가리킨다.
    for (const msg of r.errors) errors.push(`changelog: ${ROOT_FILE} [Unreleased]: ${msg.slice(`${FRAGMENT_DIR}/${f.name}: `.length)} — ${f.line.split('\n')[0]}`)
    if (!r.fragment) continue
    parsed.push(r.fragment)
    if (JSON.stringify(r.fragment) !== JSON.stringify({ name: f.name, langs: f.langs, section: f.section, body: f.body })) errors.push(`changelog: 대조 (a): ${f.name} — 렌더한 조각을 다시 읽으면 다른 값이다`)
  }
  if (errors.length) reject(errors)
  const want = multiset(items.map((it) => keyOf(it.section, it.langs, it.body)))
  if (multiset(parsed.map((f) => keyOf(f.section, f.langs, f.body))) !== want) errors.push('changelog: 대조 (b): 원래 항목과 조각의 (section · 언어 집합 · 본문) 다중집합이 다르다')
  const byDisplay = Object.fromEntries(Object.entries(DISPLAY).map(([tok, name]) => [name, tok]))
  const seen = []
  let section = null
  for (const e of itemsOf(renderPreview(parsed, order)).slice(1)) {
    const h = /^### (.+)\n$/.exec(e)
    const m = /^- \*\*\(([^()\n]*)\)\*\* (.*)\n?$/.exec(e)
    if (h) section = h[1]
    else if (m) seen.push(keyOf(section, m[1].split('·').map((n) => byDisplay[n.trim()]), m[2]))
    else seen.push(`? ${e}`)
  }
  if (multiset(seen) !== want) errors.push('changelog: 대조 (c): renderPreview 의 항목을 다시 읽은 다중집합이 원래 항목과 다르다')
  if (errors.length) reject(errors)
}

// ---- release: 판 꼴 · 이미 나간 (언어, 판) ----
// 판은 `<주>.<부>.<수>` 에 `-<꼬리>` 하나까지 — 제목의 대괄호 · 괄호를 깨는 글자와 공통 절의 대괄호 글 `물결` 을 받지 않는다.
const VERSION_RE = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z][0-9A-Za-z.-]*)?$/
// 원장 글 → 그 `## ` 제목들(줄 끝을 LF 로 맞춰 읽는다).
const headingsOf = (text) => parseLedgerFile(text.replace(/\r\n/g, '\n')).order.map((b) => b.heading)
// 보관본(changelog/<YYYY-MM>.md)마다 [그 경로, 그 `## ` 제목들] — 디렉터리가 없으면 보관본도 없다.
function volumeHeadings(root) {
  const dir = join(root, VOLUME_DIR)
  if (!existsSync(dir)) return []
  return readdirSync(dir, { withFileTypes: true })
    .filter((e) => e.isFile() && VOLUME_RE.test(`${VOLUME_DIR}/${e.name}`))
    .map((e) => e.name)
    .sort()
    .map((n) => [`${VOLUME_DIR}/${n}`, headingsOf(readFileSync(join(dir, n), 'utf8'))])
}
// 작업 트리의 원장 — [[경로, 제목들], …] · 루트(없으면 뺀다) 먼저, 보관본은 이름순. shippedPairs 가 받는 꼴이다.
const treeLedger = (root) => {
  const file = join(root, ROOT_FILE)
  return [...(existsSync(file) ? [[ROOT_FILE, headingsOf(readFileSync(file, 'utf8'))]] : []), ...volumeHeadings(root)]
}
// 이미 나간 (언어, 판) — 꼴이 `## [<판>] - <YYYY-MM-DD> (<표시명 · …>)` 인 제목의 괄호 안 표시명마다 하나(표시명이 아닌 조각은
// 건너뛴다 — 제목의 꼴은 8d 의 몫이다). `[물결]` 절의 괄호 안은 `<표시명> <판>` 이라 표시명이 아니다 — 따로 거르는 줄을 두지 않는다
// (판 꼴을 지난 물결 판이 `물결` · `Unreleased` 일 수 없다). ⚠️ 날짜는 있고 표시명 괄호가 없는 제목(옛 원장에 여섯: 2026-08 보관본의
// 1.0.0 · 0.1.1 · 0.2.1 · 0.2.0 · 0.1.0 · 2026-09 의 1.0.1)은 어느 언어가 나갔는지 모르므로 **모든 언어**의 그 판으로 센다 —
// 모르면 거부하는 쪽이다. 현재 판(deploy-facts.sh:163-165, 가장 낮은 것 1.0.7)은 모두 그 위라 앞으로 가는 릴리스는 막히지 않는다.
// `[Unreleased]` 는 날짜가 없어 밖이다. files = [[경로, 제목들], …] — 루트 먼저, 보관본은 이름순. → Map(pairKey → 처음 나온 { heading, where }).
// taggedOnly 면 표시명 괄호가 있는 제목만 센다 — dropped 가 「범위 안에서 날짜 절을 얻은 언어」를 셀 때다(괄호 없는 제목 하나가 모든 언어의
// 잃은 조각을 가리면 안 된다).
const pairKey = (lang, ver) => `${lang} ${ver}`
function shippedPairs(files, taggedOnly = false) {
  const token = new Map(Object.entries(DISPLAY).map(([tok, name]) => [name, tok]))
  const pairs = new Map()
  for (const [where, headings] of files) {
    for (const heading of headings) {
      const m = HEADING_RE.exec(heading) // m[1] = 대괄호 판 · m[3] = 괄호 안 표시명들
      if (!m && taggedOnly) continue
      const untagged = m ? null : datedReleaseVersion(heading) // 날짜 제목인데 표시명 괄호 꼴이 아니다 → 모든 언어
      const ver = m ? m[1] : untagged
      if (ver === null) continue
      const langs = m ? m[3].split(' · ').map((name) => token.get(name)) : [...token.values()]
      for (const lang of langs) {
        if (lang !== undefined && !pairs.has(pairKey(lang, ver))) pairs.set(pairKey(lang, ver), { heading, where })
      }
    }
  }
  return pairs
}

// ---- covered · dropped: 기준 리비전 ----
// ⚠️ 기준은 먼저 sha 로 풀고(옵션처럼 생긴 값은 `--end-of-options` 가 막는다) 그 sha 로만 읽는다. 못 풀면 거부(rc 1).
function baseRevision(root, rev) {
  const git = (...a) => execFileSync('git', ['-C', root, ...a], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'], maxBuffer: 1 << 28 })
  let sha
  try {
    sha = git('rev-parse', '--verify', '--quiet', '--end-of-options', `${rev}^{commit}`).trim()
  } catch {
    reject([`changelog: 기준 리비전을 읽지 못했다 — ${rev}`])
  }
  return { git, sha, at: sha.slice(0, 12) }
}
// 기준의 조각 — 작업 트리와 같은 문법으로 읽고 깨졌으면 거부(rc 1)다.
function baseFragments({ git, sha, at }, order) {
  const base = []
  const errors = []
  try {
    for (const path of git('ls-tree', '-r', '-z', '--name-only', sha, '--', FRAGMENT_DIR).split('\0').filter(Boolean)) {
      const name = path.slice(`${FRAGMENT_DIR}/`.length)
      // 하위 경로(`sub/x.txt`)는 이름 꼴(FRAGMENT_NAME_RE)이 거부한다 — 따로 거르는 줄을 두지 않는다(같은 조건 둘은 변이를 공허하게 한다).
      const r = parseFragment(name, git('show', `${sha}:${path}`), order)
      errors.push(...r.errors.map((m) => `${m} (기준 ${at})`))
      if (r.fragment) base.push(r.fragment)
    }
  } catch {
    reject([`changelog: 기준 ${at} 의 ${FRAGMENT_DIR}/ 를 읽지 못했다`])
  }
  if (errors.length) reject(errors)
  return base
}
// 기준의 원장 — treeLedger 와 같은 꼴(루트가 없으면 뺀다). 못 읽으면 거부(rc 1).
function baseLedger({ git, sha, at }) {
  try {
    const paths = git('ls-tree', '-r', '-z', '--name-only', sha, '--', ROOT_FILE, VOLUME_DIR).split('\0').filter(Boolean)
    return [...paths.filter((p) => p === ROOT_FILE), ...paths.filter((p) => VOLUME_RE.test(p)).sort()].map((p) => [p, headingsOf(git('show', `${sha}:${p}`))])
  } catch {
    reject([`changelog: 기준 ${at} 의 원장(${ROOT_FILE} · ${VOLUME_DIR}/)을 읽지 못했다`])
  }
}
// 조각 f 의 짝이 가진 langs — others 에서 같은 이름의 조각 → 없으면 본문이 같은 조각들의 합집합(이름만 바꾼 조각은 같은 노트다) → 없으면 ∅.
// covered 는 작업 조각의 짝을 기준에서 찾는다(같은 이름이 있으면 그것만 — V1c). dropped 는 기준 조각의 짝을 작업 트리에서 찾고 union 으로
// 같은 이름 ∪ 같은 본문을 센다 — 한 조각을 같은 본문의 둘로 쪼갠 것(a(python go) → a(python) + b(go))은 잃은 것이 아니다.
function counterpartLangs(f, others, union = false) {
  const same = others.find((o) => o.name === f.name)
  const kin = union || !same ? others.filter((o) => o.body === f.body) : []
  return new Set([...(same ? same.langs : []), ...kin.flatMap((o) => o.langs)])
}

// 루트 `[Unreleased]` 가 고정 문단인가(§5.2) — CHANGELOG.md 가 없으면 볼 것이 없다(오류 아님). 오류 줄들을 돌려준다.
const rootPointerErrors = (root) => {
  const file = join(root, ROOT_FILE)
  if (!existsSync(file)) return []
  const { unreleased } = parseLedgerFile(readFileSync(file, 'utf8').replace(/\r\n/g, '\n'))
  if (unreleased.length !== 1)
    return [`changelog: ${ROOT_FILE} 에 \`## [Unreleased]\` 가 ${unreleased.length === 0 ? '없다' : '둘 이상이다'} — 고정 문단 하나가 든 \`[Unreleased]\` 가 정확히 하나여야 한다`]
  if (!isUnreleasedPointer(unreleased[0].text))
    return [`changelog: ${ROOT_FILE} 의 \`## [Unreleased]\` 가 고정 문단이 아니다 — 미출시 항목은 \`${FRAGMENT_DIR}/\` 의 조각이다(옛 항목은 \`node scripts/changelog.mjs migrate\` 로 옮긴다)`]
  return []
}

// 하위명령 표 — 과제마다 한 줄씩 늘린다. args = 위치 인자 수 [최소, 최대](최대 Infinity 는 위가 열림) · values = 받는 `--<이름>=<값>` 의 이름 ·
// flags = 받는 불리언 플래그 `--<이름>` 의 이름 · run({ root, args, values, flags }) 이 종료 코드를 정한다(values 는 이름 → 값,
// flags 는 이름 → true, 둘 다 준 것만 있다).
const COMMANDS = {
  check: {
    usage: 'check [--root=<디렉터리>]',
    args: [0, 0],
    values: [],
    flags: [],
    run({ root }) {
      const order = deployLangs(root)
      const { errors, warnings } = checkFragmentTree(root)
      errors.push(...rootPointerErrors(root))
      if (errors.length) reject(errors)
      const fragments = pendingFragments(root, order)
      console.log(fragments.length
        ? `ok   ${FRAGMENT_DIR}/ ${fragments.length}개 조각`
        : `ok   ${FRAGMENT_DIR}/ — 대기 중인 조각이 없다`)
      for (const w of warnings) console.log(`⚠️  ${w}`)
    },
  },
  // 언어 없이 — 대기 조각 전부를 지금의 `[Unreleased]` 꼴로(태그는 langs 전부). 언어 하나 — 그 언어만 내보내는 물결의
  // 절(판 자리는 `?`, 태그는 그 언어뿐)이고, release 와 같은 컴파일 · 독립 대조를 거친다.
  preview: {
    usage: 'preview [<lang>] [--date=YYYY-MM-DD] [--root=<디렉터리>] | preview --stats [--root=<디렉터리>]',
    args: [0, 1],
    values: ['date'],
    flags: ['stats'],
    run({ root, args: [lang], values, flags }) {
      // `--stats` — 통계 줄만 찍는다(미리보기 글 없음): 언어마다 대기 조각 수 · 한 언어 물결의 바이트, 끝에 아홉 언어 물결 예상.
      if (flags.stats) {
        if (lang !== undefined || values.date !== undefined) usage('--stats 는 <lang> · --date= 와 함께 쓰지 않는다')
        const order = deployLangs(root)
        const { errors, stats } = checkFragmentTree(root)
        if (errors.length) reject(errors)
        for (const l of order) {
          const { count, bytes } = stats.perLang[l] ?? { count: 0, bytes: 0 } // changelog.d/ 가 없으면 perLang 이 비어 있다
          console.log(`${l} 대기 ${count}개 · ${bytes}B`)
        }
        console.log(`아홉 언어 물결 예상 ${stats.projected}B / 8c 상한 ${stats.tripwire}B (${percentOf(stats.projected)}%)`)
        return
      }
      if (lang === undefined && values.date !== undefined) usage('--date= 는 <lang> 과 함께 준다 — 모든 언어의 미리보기는 날짜가 없는 [Unreleased] 꼴이다')
      const date = lang === undefined ? null : dateOf(values)
      const order = deployLangs(root)
      if (lang !== undefined && !order.includes(lang)) usage(`모르는 언어 — ${lang} (DEPLOY_LANGS: ${order.join(' ')})`)
      const fragments = pendingFragments(root, order)
      if (lang === undefined) {
        process.stdout.write(renderPreview(fragments, order))
        return
      }
      const wave = { date, versions: { [lang]: '?' } }
      const { text } = compileWave(fragments, wave, order)
      const errors = verifyWave(fragments, wave, text, order)
      if (errors.length) reject(errors)
      process.stdout.write(text)
    },
  },
  // 옛 꼴 `[Unreleased]` 항목을 조각으로 바꾼다 — 루트에는 고정 문단만 남는다. 빈 `[Unreleased]` 를 포인터로 바꾸는 것이 픽스처 생성기다.
  // 받는 꼴: `### <SECTIONS>` 아래의 한 줄 `- **(<표시명> · …>)** <본문>`(`전 언어` 는 아홉). 그 밖은 모아서 거부(rc 1)한다.
  // ⚠️ DEPLOY_LANGS 는 항목이 있을 때만 읽는다(빈 `[Unreleased]` 는 deploy-facts.sh 없이 돈다). 포인터 문구는 ledger 의 상수 하나다.
  migrate: {
    usage: 'migrate [--root=<디렉터리>] [--date=YYYY-MM-DD]',
    args: [0, 0],
    values: ['date'],
    flags: [],
    run({ root, values }) {
      const date = dateOf(values)
      const { file, ledger, block } = readRoot(root)
      if (isUnreleasedPointer(block.text)) {
        console.log('이미 전환됐다 — [Unreleased] 는 고정 문단뿐이다')
        return
      }
      const dir = join(root, FRAGMENT_DIR)
      if (existsSync(dir) && readdirSync(dir).length) reject([`changelog: \`${FRAGMENT_DIR}/\` 에 파일이 있다 — 옛 항목과 섞지 않는다`])
      const entries = itemsOf(block.text).slice(1).map((e) => e.replace(/\n$/, '')) // 첫 줄은 블록 제목이다
      const order = entries.length ? deployLangs(root) : []
      const items = parseOldItems(entries, order)
      const fragments = items.map((it, i) => ({ ...it, name: `${date}-unreleased-${String(i + 1).padStart(3, '0')}.txt` }))
      if (fragments.length) crossCheck(items, fragments, order)
      const out = ledger.order.map((b) => (b === block ? `${block.heading}\n\n${UNRELEASED_POINTER}\n\n` : b.text)).join('')
      if (fragments.length) mkdirSync(dir, { recursive: true })
      for (const f of fragments) writeFileSync(join(dir, f.name), renderFragment(f, order))
      writeFileSync(file, ledger.head + out)
      console.log(`ok   migrate: 항목 ${items.length}개 → 조각 ${fragments.length}개`)
    },
  },
  // 물결 하나(버전 범프 커밋 하나)를 `[Unreleased]` 바로 아래 날짜 절로 만들고, 내보낸 언어를 조각의 langs 에서 뺀다(비면 지운다).
  // 확인 1–6 을 차례로 모두 지나야 쓴다 — 하나라도 걸리면 아무것도 쓰지 않는다. 되돌리기 장치는 없다(git 이 되돌린다 — migrate 와 같다).
  release: {
    usage: 'release [--root=<디렉터리>] [--date=YYYY-MM-DD] <lang>=<판> …',
    args: [1, Infinity],
    values: ['date'],
    flags: [],
    run({ root, args, values }) {
      // 1 인자 — 날짜 · `<lang>=<판>` 꼴 · 판 꼴 · 겹침(rc 2) → DEPLOY_LANGS(못 읽으면 rc 1) → 그 밖의 언어(rc 2)
      const date = dateOf(values)
      const versions = new Map() // 언어 → 판 — 객체가 아니라 Map 이라 `__proto__=…` 도 그냥 모르는 언어다
      for (const a of args) {
        const i = a.indexOf('=')
        if (i <= 0 || i === a.length - 1) usage(`\`<lang>=<판>\` 꼴이 아니다 — ${a}`)
        const lang = a.slice(0, i)
        const ver = a.slice(i + 1)
        if (!VERSION_RE.test(ver)) usage(`판 꼴이 아니다 — ${a} (<주>.<부>.<수> 또는 <주>.<부>.<수>-<꼬리>)`)
        if (versions.has(lang)) usage(`언어가 겹친다 — ${lang}`)
        versions.set(lang, ver)
      }
      const order = deployLangs(root)
      for (const lang of versions.keys()) if (!order.includes(lang)) usage(`모르는 언어 — ${lang} (DEPLOY_LANGS: ${order.join(' ')})`)
      // 2 루트 `[Unreleased]` 가 고정 문단이다
      const { file, ledger, block } = readRoot(root)
      if (!isUnreleasedPointer(block.text))
        reject([`changelog: ${ROOT_FILE} 의 \`## [Unreleased]\` 가 고정 문단이 아니다 — 먼저 migrate(\`node scripts/changelog.mjs migrate\`)로 옛 항목을 조각으로 옮긴다`])
      // 3 조각 문법
      const fragments = pendingFragments(root, order)
      // 4 날짜 ≥ 루트의 최신 날짜 절(공통 절도 센다) — 같은 날은 받고, 날짜 절이 없으면 아래 한계가 없다
      const newest = ledger.releases.map((b) => b.date).sort().pop()
      if (newest !== undefined && date < newest)
        reject([`changelog: 물결의 날짜(${date})가 ${ROOT_FILE} 의 최신 날짜(${newest})보다 이르다 — 물결은 \`[Unreleased]\` 바로 아래에 들어가 원장의 최신순을 깬다`])
      // 5 물결의 (언어, 판)이 루트 · 보관본의 날짜 절 제목에 없다 — 같은 물결을 다시 돌렸거나 그 언어의 그 판이 이미 나갔다(날짜는
      // 보지 않는다 — 다른 날에 다시 내도 거부한다). 같은 번호의 다른 언어는 받는다(§5.3 「같은 번호 경고」).
      const shipped = shippedPairs([[ROOT_FILE, ledger.order.map((b) => b.heading)], ...volumeHeadings(root)])
      const dups = order.filter((l) => versions.has(l)).map((l) => [l, shipped.get(pairKey(l, versions.get(l)))]).filter(([, s]) => s)
      if (dups.length) reject(dups.map(([l, s]) => `changelog: 이미 있는 판 — ${DISPLAY[l]} ${versions.get(l)}: 「${s.heading}」(${s.where})`))
      // 6 컴파일 → 독립 대조 → 새 루트를 원장 파서로 다시 읽어 `[Unreleased]` 하나 · 모르는 제목 0
      const wave = { date, versions: Object.fromEntries(versions) }
      const { text, updates } = compileWave(fragments, wave, order)
      const mismatch = verifyWave(fragments, wave, text, order)
      if (mismatch.length) reject(mismatch)
      const out = ledger.head + ledger.order.map((b) => (b === block ? `${block.heading}\n\n${UNRELEASED_POINTER}\n\n${text}` : b.text)).join('')
      const again = parseLedgerFile(out)
      const shape = again.unknown.map((b) => `changelog: ${ROOT_FILE} 의 「${b.heading}」 — 원장의 \`## \` 제목은 \`[Unreleased]\` 와 \`[<판>] - <YYYY-MM-DD> …\` 뿐이다`)
      if (again.unreleased.length !== 1) shape.push(`changelog: 새 ${ROOT_FILE} 에 \`## [Unreleased]\` 가 ${again.unreleased.length}개다`)
      if (shape.length) reject(shape)
      // 7 쓰기 — 루트가 먼저다: 도중에 멈춰도 다시 돌린 release 는 확인 5 가 거부한다(물결의 (언어, 판)이 이미 루트의 언어 절 제목에
      // 있다 — 조각을 먼저 지우면 둘째 실행이 노트를 잃은 물결을 쓴다). 물결이 닿은 조각은 남은 langs 로 renderFragment 하고, 비면 지운다.
      writeFileSync(file, out)
      const byName = new Map(fragments.map((f) => [f.name, f]))
      let rewritten = 0
      let deleted = 0
      for (const { name, langs } of updates) {
        const path = join(root, FRAGMENT_DIR, name)
        if (langs.length) {
          writeFileSync(path, renderFragment({ ...byName.get(name), langs }, order))
          rewritten++
        } else {
          unlinkSync(path)
          deleted++
        }
      }
      // 8 출력 — ok 줄, 이어서 대기 노트가 없는 물결 언어마다 알림(DEPLOY_LANGS 순서 · 토큰)
      const bullets = text.split('\n').filter((l) => l.startsWith('- ')).length
      console.log(`ok   release ${date}: 절 ${parseLedgerFile(text).order.length}개 · 항목 ${bullets}개 · 조각 갱신 ${rewritten} · 삭제 ${deleted}`)
      for (const l of order) {
        if (versions.has(l) && !fragments.some((f) => f.langs.includes(l))) console.log(`⚠️  ${l}: 대기 노트가 없다 — 절에는 손글 자리만 있다`)
      }
    },
  },
  // 범위가 조각으로 **얻은** 언어 — 한 줄(DEPLOY_LANGS 순 · 공백 구분 · 없으면 빈 줄). 착지 게이트가 「이 범위가 그 언어의 노트를 더했는가」를 묻는 자리다.
  // 작업 조각마다 기준 langs = 기준에서 찾은 짝(counterpartLangs — 이름만 바꾼 조각은 새 노트가 아니다).
  covered: {
    usage: 'covered [--root=<디렉터리>] --base=<rev>',
    args: [0, 0],
    values: ['base'],
    flags: [],
    run({ root, values }) {
      if (values.base === undefined) usage('--base= 가 필요하다')
      const rev = baseRevision(root, values.base)
      const order = deployLangs(root)
      const work = pendingFragments(root, order)
      const base = baseFragments(rev, order)
      const gained = new Set()
      for (const f of work) {
        const had = counterpartLangs(f, base)
        for (const l of f.langs) if (!had.has(l)) gained.add(l)
      }
      console.log(order.filter((l) => gained.has(l)).join(' '))
    },
  },
  // 범위가 기준의 조각에서 **잃은** 언어 — 한 줄(DEPLOY_LANGS 순 · 공백 구분 · 없으면 빈 줄). covered 의 반대 방향이다: 기준 조각마다
  // 그 langs 에서 작업 트리의 짝(counterpartLangs — 같은 이름 ∪ 같은 본문)이 덮는 언어를 빼고, 범위 안에서 날짜 절을 얻은 언어(기준 대
  // 작업 트리의 shippedPairs 에 새로 생긴 (언어, 판) — 작업 트리 쪽은 표시명 괄호가 있는 제목만)도 뺀다 — release 가 내보낸 언어를 조각에서
  // 빼는 것은 잃은 것이 아니다. 착지 게이트가 이 줄이 비지 않으면 `changelog-drop` 면제를 묻는다. 기준을 못 읽거나 기준 · 작업 트리의
  // 조각이 깨졌으면 거부(rc 1)다.
  // ⚠️ 알려진 한계 셋(문서 바이트를 쓰지 않으려고 여기 둔다):
  //   (1) 언어 L 의 날짜 절을 얻은 범위는 L 의 모든 잃음을 덮는다 — L 을 내보내는 릴리스 PR 이 L 의 조각을 노트 없이 지워도 묻지 않는다.
  //   (2) 같은 이름의 조각은 본문을 통째로 다시 써도 같은 노트로 본다(본문 교체는 잃음이 아니다).
  //   (3) 조각 문법 · DEPLOY_LANGS 가 바뀌어 기준의 조각을 지금 문법으로 못 읽으면 rc 1 이라 게이트가 막힌다 — 문법 변경과 조각 변경을
  //       PR 로 나눈다(문법 PR 이 먼저 착지하면 다음 PR 의 기준은 새 문법이다).
  dropped: {
    usage: 'dropped [--root=<디렉터리>] --base=<rev>',
    args: [0, 0],
    values: ['base'],
    flags: [],
    run({ root, values }) {
      if (values.base === undefined) usage('--base= 가 필요하다')
      const rev = baseRevision(root, values.base)
      const order = deployLangs(root)
      const work = pendingFragments(root, order)
      const base = baseFragments(rev, order)
      const before = shippedPairs(baseLedger(rev))
      const released = new Set([...shippedPairs(treeLedger(root), true).keys()].filter((k) => !before.has(k)).map((k) => k.slice(0, k.indexOf(' '))))
      const lost = new Set()
      for (const b of base) {
        const kept = counterpartLangs(b, work, true)
        for (const l of b.langs) if (!kept.has(l)) lost.add(l)
      }
      console.log(order.filter((l) => lost.has(l) && !released.has(l)).join(' '))
    },
  },
  // 게시 판마다 날짜 절 — df_published_version(scripts/lib/deploy-facts.sh)의 (언어, 판)이 루트 · 보관본의 날짜 절 제목에 있다(shippedPairs).
  // DEPLOY §4 1단계가 같은 커밋에서 둘을 옮긴다 — 판만 옮기고 release 를 안 돌린 커밋을 doc-facts 가 거부한다(rc 1). 판은 셸 함수로 읽는다
  // (check-registry-truth.mjs 와 같은 길 — 파일을 정규식으로 긁지 않는다). 빈 값(미게시)은 건너뛰고, VERSION_RE 밖의 판(파이썬 `rc` 꼴 등 —
  // release 가 받지 않는 꼴)은 ⚠️ 줄만 찍는다 — 레지스트리 표기 하나로 릴리스가 잠기지 않게.
  // 태그 자리 둘(dispatch-release.yml · release-trigger.sh 가 찍는 태그 줄)은 `<lang>=<판>`(레지스트리 표기 그대로)으로 부른다 — 그 언어만
  // 보고, (a) df_published_version 이 그 판과 글자 그대로 같고 (b) 그 언어를 담은 대기 조각이 없어야 한다. release 는 내보낸 언어를 모든
  // 조각에서 빼므로 태그 커밋에서 그 언어의 대기 조각은 태그에 실린 변경의 노트가 대기로 남은 것이다(절단 뒤 병합 · 릴리스 PR 안에서 새로
  // 쓴 조각). 판이 release 꼴 밖이면 그 태그로는 노트를 날짜 절로 옮길 수 없으니 (b) 도 ⚠️ 로 낮춘다(잠그지 않는다).
  // 맨 `<lang>`(판 없이)은 받지 않는다 — 태그 판을 묻지 않는 약한 꼴이 태그 자리에 남지 않게.
  published: {
    usage: 'published [<lang>=<판>] [--root=<디렉터리>]',
    args: [0, 1],
    values: [],
    flags: [],
    run({ root, args: [want] }) {
      // 인자 — `<lang>=<판>` 꼴(rc 2) → DEPLOY_LANGS(못 읽으면 rc 1) → 모르는 언어(rc 2). 판은 레지스트리 표기라 VERSION_RE 로 거르지 않는다.
      let lang
      let tagVer
      if (want !== undefined) {
        const i = want.indexOf('=')
        if (i <= 0 || i === want.length - 1) usage(`published 의 인자는 \`<lang>=<판>\` 꼴이다(태그 자리) — ${want}`)
        lang = want.slice(0, i)
        tagVer = want.slice(i + 1)
      }
      const order = deployLangs(root)
      if (lang !== undefined && !order.includes(lang)) usage(`모르는 언어 — ${lang} (DEPLOY_LANGS: ${order.join(' ')})`)
      const versions = []
      for (const l of lang === undefined ? order : [lang]) {
        try {
          versions.push([l, execFileSync('sh', ['-c', '. scripts/lib/deploy-facts.sh && df_published_version "$1"', 'sh', l], { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim()])
        } catch (e) {
          reject([`changelog: df_published_version 을 읽지 못했다(${l} · scripts/lib/deploy-facts.sh) — ${String(e.stderr || e.message).trim()}`])
        }
      }
      if (!existsSync(join(root, ROOT_FILE))) reject([`changelog: ${ROOT_FILE} 가 없다 — ${join(root, ROOT_FILE)}`])
      const shipped = shippedPairs(treeLedger(root))
      const ok = []
      const warnings = []
      const errors = []
      const dfBehind = lang !== undefined && versions[0][1] !== tagVer
      const spelled = VERSION_RE.test(tagVer ?? '')
      // 태그 판의 날짜 절이 아직 없고 release 꼴이면 — 고친 릴리스 커밋의 `release` 가 그 판의 절을 쓰고 대기 조각을 가져간다.
      // 날짜 절이 이미 있으면 release 는 「이미 있는 판」 으로 거부하므로 df 만 옮기면 되고, 그때 남은 조각은 정말 늦은 것이다(재검토 Minor).
      const releaseTakes = dfBehind && spelled && !shipped.has(pairKey(lang, tagVer))
      if (dfBehind)
        errors.push(`changelog: 태그는 ${lang} ${tagVer} 인데 df_published_version ${lang} 은 「${versions[0][1]}」다 — ${releaseTakes ? `릴리스 커밋에서 df_published_version 을 그 판으로 옮기고 \`node scripts/changelog.mjs release ${lang}=${tagVer}\` 를 돌린다` : `릴리스 커밋에서 df_published_version 을 그 판으로 옮긴다`}(DEPLOY.md §4 1단계)`)
      for (const [l, ver] of versions) {
        if (ver === '') continue
        if (!VERSION_RE.test(ver)) warnings.push(`⚠️  ${l}: df_published_version ${ver} 은 release 의 판 꼴 밖이다 — 날짜 절 대조를 건너뛴다`)
        else if (shipped.has(pairKey(l, ver))) ok.push(`${l} ${ver}`)
        else errors.push(`changelog: ${DISPLAY[l]} ${ver} 의 날짜 절이 없다 — df_published_version 은 ${l} ${ver} 인데 ${ROOT_FILE} · ${VOLUME_DIR}/ 의 날짜 절 제목에 없다. 판을 옮긴 커밋에서 \`node scripts/changelog.mjs release ${l}=${ver}\` 를 돌린다(DEPLOY.md §4 1단계)`)
      }
      const late = lang === undefined ? [] : pendingFragments(root, order).filter((f) => f.langs.includes(lang))
      // 1단계를 통째로 건너뛰었으면(위 releaseTakes) 그 커밋의 `release` 가 대기 조각을 가져가므로 늦은 조각의 복구 길(날짜 절로 옮기기 ·
      // changelog-drop · 재실행)을 대지 않고 조각 수만 알린다(재검토 N2). 날짜 절이 이미 있거나 판이 release 꼴 밖이면 아래 길 그대로다.
      if (releaseTakes && late.length)
        warnings.push(`⚠️  ${lang} 을 담은 대기 조각 ${late.length}개 — 릴리스 커밋의 \`release ${lang}=${tagVer}\` 가 가져간다(위 df_published_version 불일치를 먼저 고친다)`)
      for (const f of releaseTakes ? [] : late) {
        if (spelled)
          errors.push(`changelog: ${FRAGMENT_DIR}/${f.name} 가 대기 중이다(langs 에 ${lang}) — 태그에 실린 변경의 노트가 대기로 남는다(절단 뒤 병합 · 릴리스 PR 안에서 새로 쓴 조각). 복구: 노트를 ${DISPLAY[lang]} ${tagVer} 날짜 절로 옮기고 조각의 langs 에서 ${lang} 을 빼는 PR 을 머지한다 — 착지 게이트의 dropped 가 그 축소를 짚으므로 커밋에 \`[changelog-drop: <이유>]\` 를 단다. 그 PR 은 .github/release-request.json 을 건드리지 않으니 머지 뒤 workflow_dispatch(lang=${lang}, version=${tagVer})를 다시 돌린다(main 머리에 태그한다 — Go 는 태그 줄을 다시 친다)`)
        else warnings.push(`⚠️  ${FRAGMENT_DIR}/${f.name}: langs 에 ${lang} — ${lang} ${tagVer} 는 release 의 판 꼴 밖이라 이 태그로는 노트를 날짜 절로 옮길 수 없다. 그 노트는 release 꼴 판의 다음 릴리스까지 대기로 남는다`)
      }
      if (errors.length) reject([...warnings, ...errors])
      console.log(`ok   published: 날짜 절이 있는 게시 판 ${ok.length}개${ok.length ? ` (${ok.join(' · ')})` : ''}${lang === undefined ? '' : ` · 태그 ${lang} ${tagVer} = df_published_version · 막는 대기 조각 0개`}`)
      for (const w of warnings) console.log(w)
    },
  },
}
const USAGE = Object.values(COMMANDS).map((c) => `node scripts/changelog.mjs ${c.usage}`).join(' | ')

const [cmd, ...rest] = process.argv.slice(2)
if (!cmd || cmd.startsWith('--') || !Object.hasOwn(COMMANDS, cmd)) usage(`모르는 하위명령 — ${cmd ?? '(없음)'}`)
const spec = COMMANDS[cmd]
const roots = []
const given = {} // 이름 → 받은 값들
const flagged = [] // 받은 불리언 플래그 이름들(겹침을 보려고 센다)
const args = []
const unknown = []
for (const a of rest) {
  const m = /^--([a-z]+)=/.exec(a)
  if (a.startsWith('--root=')) roots.push(a)
  else if (m && spec.values.includes(m[1])) (given[m[1]] ??= []).push(a.slice(m[0].length))
  else if (a.startsWith('--') && spec.flags.includes(a.slice(2))) flagged.push(a.slice(2)) // 정확히 `--<이름>` 뿐 — `--stats=x` 는 아래 unknown
  else if (a.startsWith('--')) unknown.push(a)
  else args.push(a)
}
if (unknown.length) usage(`모르는 인자 — ${unknown.join(' ')}`)
for (const f of flagged) if (flagged.indexOf(f) !== flagged.lastIndexOf(f)) usage(`--${f} 는 한 번만 준다`)
if (roots.length > 1 || roots.includes('--root=')) usage(`--root= 는 값과 함께 한 번만 준다 — ${roots.join(' ')}`)
for (const [name, vs] of Object.entries(given)) {
  if (vs.length > 1 || vs.includes('')) usage(`--${name}= 는 값과 함께 한 번만 준다 — ${vs.map((v) => `--${name}=${v}`).join(' ')}`)
}
const [min, max] = spec.args
const want = min === max ? `${min}개` : max === Infinity ? `${min}개 이상이` : `${min}–${max}개`
if (args.length < min || args.length > max) usage(`${cmd} 의 위치 인자는 ${want}다 — ${args.join(' ') || '(없음)'}`)
spec.run({
  root: roots.length ? roots[0].slice('--root='.length) : '.',
  args,
  values: Object.fromEntries(Object.entries(given).map(([name, [v]]) => [name, v])),
  flags: Object.fromEntries(flagged.map((f) => [f, true])),
})
