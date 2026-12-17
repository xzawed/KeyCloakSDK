#!/usr/bin/env node
// coverage-boundary.mjs — 커버리지 omit(「네트워크 경계」) 목록의 SSOT ↔ 사본 조인 가드.
//
// 왜: 아홉 언어가 단위 커버리지 게이트에서 경계 파일을 빼고, 그 목록이 (당시) SonarCloud · 하네스 ·
// 규칙 문서로 **손으로 복사**돼 있었다. 대조하는 가드가 0 건이라 사본이 이미 갈라져 있었다
// (등록부 `coverage-omit-no-ssot`). 이 파일이 그 조인이다. SonarCloud 사본은 퇴역(2026-12-01)과 함께 나갔다.
//
// 모델 — 무엇을 무엇과 비교하는가:
//  · SSOT 는 언어당 하나, **그 자리를 고치면 게이트가 재는 것이 바뀌는** 설정이다(아래 `SSOT`).
//  · 비교 단위는 문자열이 아니라 **펼친 파일 집합**이다. `git ls-files` 의 제품 소스(테스트 제외)
//    위에서 각 도구의 매칭 의미론으로 펼친다 — 글롭·클래스 패턴·정규식은 문자열로 비교가 안 된다.
//    게이트가 **통째로** 안 재는 파일(jacoco.skip 모듈 · vitest/phpunit `include` 밖)도 omit 에 든다.
//    모델하지 않는 손잡이(coverage.py `include` · coverlet `ExcludeByAttribute` · 둘째 `<source>` …)는 FAIL.
//  · 클래스 단위 SSOT(java JaCoCo · kotlin Kover · dotnet coverlet)는 소스를 훑어 파일 → 클래스를
//    잇는다. 한 파일의 클래스가 **일부만** 빠지면 그 파일은 파일 글롭으로 표현할 수 없다 → FAIL.
//  · 같은 문법의 정규식 사본(go `grep -vE` · rust `--ignore-filename-regex`)은 셸·마크다운 인용을
//    벗긴 뒤 **문자 그대로** 비교한다(같은 집합이어도 패턴이 다르면 다음 파일에서 갈린다).
//  · 일곱 언어(java · kotlin · python · node · dotnet · php · ruby)는 지금 사본이 없다 — 그 언어의 몫은
//    SSOT 전개 자체의 FAIL(0 파일 · 부분 제외 · 모르는 손잡이)과 `list --json` 소비자다.
//
// ⚠️ 실패는 스킵이 아니다. SSOT 가 0 파일로 펼쳐지거나, 자리 파일이 없거나, 이 가드가 모르는 설정
// 형태를 만나면 FAIL(exit 2). 사본이 갈렸으면 DRIFT(exit 1). 둘 다 없을 때만 exit 0.
// ⚠️ 주석은 사본이 아니다 — XML·TOML·셸·YAML 모두 주석을 걷어낸 뒤 찾는다. YAML 은
// `run:` 스크립트 안만 본다(그 밖의 문자열은 실행되지 않는다).
//
// 사용: node scripts/coverage-boundary.mjs list  [ROOT] [--lang <id>] [--json]
//       node scripts/coverage-boundary.mjs check [ROOT]
// `list --json` 은 같은 전개를 기계 판독용으로 낸다 — `scripts/integration-coverage.mjs` 가 통합 리포트의
// 파일 집합을 **사본 없이** 여기서 파생한다. 종료코드는 텍스트 판과 같다(어느 언어든 FAIL 이면 2).
import { readFileSync, existsSync } from 'node:fs'
import { execFileSync } from 'node:child_process'
import { join, dirname, basename } from 'node:path'
import { fileURLToPath } from 'node:url'

class Fatal extends Error {
  constructor(site, lang, msg) {
    super(msg)
    this.site = site
    this.lang = lang
  }
}

// ── CLI ──────────────────────────────────────────────────────────────────────────────────
function usage(msg) {
  if (msg) console.error(msg)
  console.error('usage: node scripts/coverage-boundary.mjs list [ROOT] [--lang <id>] [--json]')
  console.error('       node scripts/coverage-boundary.mjs check [ROOT]')
  console.error('       node scripts/coverage-boundary.mjs langs')
  process.exit(2)
}
const argv = process.argv.slice(2)
const cmd = argv[0]
if (cmd !== 'list' && cmd !== 'check' && cmd !== 'langs') usage(cmd ? `알 수 없는 명령: ${cmd}` : '')
if (cmd === 'langs' && argv.length > 1) usage(`langs 는 인자를 받지 않는다: ${argv.slice(1).join(' ')}`)
let root = null
let onlyLang = null
let asJson = false
for (let i = 1; i < argv.length; i++) {
  const a = argv[i]
  if (a === '--lang') onlyLang = argv[++i]
  else if (a.startsWith('--lang=')) onlyLang = a.slice(7)
  else if (a === '--json' && cmd === 'list') asJson = true
  else if (a.startsWith('--')) usage(`알 수 없는 옵션: ${a}`)
  else if (root === null) root = a
  else usage(`인자가 너무 많다: ${a}`)
}
root ??= join(dirname(fileURLToPath(import.meta.url)), '..')

// ── 추적 파일 ──────────────────────────────────────────────────────────────────────────────
// 가드는 **추적된 파일만** 센다 — 빌드 산출물·로컬 잔여물이 집합에 섞이면 안 된다.
let FILES
try {
  FILES = execFileSync('git', ['ls-files', '-z'], { cwd: root, encoding: 'utf8', maxBuffer: 64 << 20 })
    .split('\0')
    .filter(Boolean)
    .map((p) => p.replace(/\\/g, '/'))
} catch (e) {
  console.error(`FAIL git ls-files 가 실패했다(${root}) — 추적 파일 없이는 아무것도 잴 수 없다: ${e.message}`)
  process.exit(2)
}
const TRACKED = new Set(FILES)
const textCache = new Map()
function read(rel, lang) {
  if (textCache.has(rel)) return textCache.get(rel)
  const p = join(root, rel)
  if (!TRACKED.has(rel) || !existsSync(p))
    throw new Fatal(rel, lang, '자리 파일이 없다(추적되지 않거나 지워졌다) — 스킵이 아니라 실패다')
  const t = readFileSync(p, 'utf8').replace(/\r\n/g, '\n')
  textCache.set(rel, t)
  return t
}
const lineAt = (text, idx) => text.slice(0, idx).split('\n').length
const sortU = (xs) => [...new Set(xs)].sort()

// ── 매칭 의미론 ────────────────────────────────────────────────────────────────────────────
const esc = (s) => s.replace(/[.*+?^${}()|[\]\\/]/g, '\\$&')
// Ant 계열 글롭(JaCoCo · vitest/picomatch 공통 부분집합): `**/` · `**` · `*` · `?`.
// 중괄호 대안(`{a,b}`)은 picomatch 만 안다 — JaCoCo 에서는 글자 그대로다.
function antRegex(glob, { braces = false } = {}) {
  let re = ''
  let i = 0
  while (i < glob.length) {
    let piece
    let step = 1
    if (glob.startsWith('**/', i)) [piece, step] = ['(?:.*/)?', 3]
    else if (glob.startsWith('**', i)) [piece, step] = ['.*', 2]
    else if (glob[i] === '*') piece = '[^/]*'
    else if (glob[i] === '?') piece = '[^/]'
    else if (braces && glob[i] === '{') {
      const j = glob.indexOf('}', i)
      if (j < 0) throw new Error(`닫히지 않은 중괄호: ${glob}`)
      piece = '(?:' + glob.slice(i + 1, j).split(',').map(esc).join('|') + ')'
      step = j + 1 - i
    } else piece = esc(glob[i])
    re += piece
    i += step
  }
  return new RegExp('^' + re + '$')
}
// Kover 클래스 필터: `*` 는 「아무 글자 0 개 이상」(점·`$` 포함), `?` 는 한 글자(Kover 문서).
const koverRegex = (p) => new RegExp('^' + p.split('').map((c) => (c === '*' ? '.*' : c === '?' ? '.' : esc(c))).join('') + '$')
// coverage.py(7.x) `files.py` 의 글롭 → 정규식 규칙을 옮긴 것. 선두 `*/` 는 「아무 접두 + 슬래시, 또는 없음」.
function coveragePyRegex(pat, cwdAbs) {
  let p = pat.replace(/\\/g, '/')
  if (!p.startsWith('*') && !p.startsWith('/')) p = cwdAbs + '/' + p
  let re = ''
  let i = 0
  if (/^\*+\//.test(p)) {
    re += '(?:.*/)?'
    i = p.indexOf('/') + 1
  }
  while (i < p.length) {
    if (/^\/\*+$/.test(p.slice(i))) {
      re += '/.*'
      break
    }
    if (p.startsWith('**/', i)) {
      re += '(?:.*/)?'
      i += 3
    } else if (p[i] === '*') {
      while (p[i] === '*') i++
      re += '[^/]*'
    } else {
      re += p[i] === '?' ? '[^/]' : esc(p[i])
      i++
    }
  }
  return new RegExp('^' + re + '$')
}
// Ruby 정규식 리터럴을 JS 로(쓰이는 부분집합만). 모르는 구문이면 FAIL 이 낫다.
function rubyRegex(body, flags, site) {
  if (/\(\?<[=!]|\\[GhHRX]|\(\?[imx-]+[):]/.test(body)) throw new Fatal(site, 'ruby', `이 가드가 옮기지 못하는 Ruby 정규식: ${body}`)
  const js = body.replace(/\\A/g, '^').replace(/\\[zZ]/g, '$')
  return new RegExp(js, (flags.includes('i') ? 'i' : '') + (flags.includes('m') ? 's' : ''))
}
// SimpleCov 1.2 `StringFilter#compute_segment_pattern` 을 옮긴 것(`filter.rb`). project_filename 은
// 루트 기준 상대 경로이고 선두 `/` 가 없다(1.x `source_file.rb`).
function simplecovStringRegex(arg) {
  const n = arg.replace(/^\//, '')
  const e = esc(n)
  if (n.endsWith('/')) return new RegExp(`(?:^|/)${e}`)
  if (n.includes('.') && !n.includes('/')) return new RegExp(`[^/]*${e}(?=[/.]|$)`)
  return new RegExp(`(?:^|/)${e}(?=[/.]|$)`)
}

// ── 셸 한 층 인용 벗기기 ────────────────────────────────────────────────────────────────────
// POSIX 셸이 한 줄을 단어로 나누는 방식(따옴표·백슬래시·주석). `$VAR`·`$(…)`·백틱은 전개하지 않고
// 단어에 `exp` 표시만 한다 — 비교할 값에 전개가 끼면 문자 그대로 비교가 성립하지 않으므로 FAIL 이다.
const EXPANDS = /^[A-Za-z_{(0-9@*#?$!-]/
function lexWords(text) {
  const out = []
  let cur = null
  let exp = false
  let bare = false // 따옴표 밖 전개 — 셸이 낱말을 다시 나눈다(게이트 명령줄 대조가 본다)
  let ansi = false // 따옴표 밖 `$'…'` · `$"…"` — bash 가 `$` 를 지운다(이 모델은 `$` 를 글자로 남긴다)
  const flush = () => {
    if (cur !== null) out.push({ w: cur, exp, bare, ansi })
    cur = null
    exp = false
    bare = false
    ansi = false
  }
  for (let i = 0; i < text.length; ) {
    const c = text[i]
    if (/\s/.test(c)) {
      flush()
      i++
    } else if (cur === null && c === '#') break
    else if ('|&;<>()'.includes(c)) {
      flush()
      out.push({ op: c })
      i++
    } else if (c === "'") {
      const j = text.indexOf("'", i + 1)
      cur = (cur ?? '') + (j < 0 ? text.slice(i + 1) : text.slice(i + 1, j))
      i = j < 0 ? text.length : j + 1
    } else if (c === '"') {
      cur ??= ''
      i++
      while (i < text.length && text[i] !== '"') {
        if (text[i] === '\\' && '$`"\\'.includes(text[i + 1] ?? '')) {
          cur += text[i + 1]
          i += 2
        } else {
          if (text[i] === '`' || (text[i] === '$' && EXPANDS.test(text[i + 1] ?? ''))) exp = true
          cur += text[i++]
        }
      }
      i++
    } else if (c === '\\') {
      cur = (cur ?? '') + (text[i + 1] ?? '')
      i += 2
    } else {
      if (c === '`' || (c === '$' && EXPANDS.test(text[i + 1] ?? ''))) exp = bare = true
      if (c === '$' && (text[i + 1] === "'" || text[i + 1] === '"')) ansi = true
      cur = (cur ?? '') + c
      i++
    }
  }
  flush()
  return out
}
// 여러 줄 스크립트에서 각 줄이 **시작할 때의** 인용 상태. 바깥 작은따옴표 안의 줄은 안쪽 셸
// (`sh -c '…'`)이 글자 그대로 받으므로 한 층으로 읽으면 된다. 바깥 큰따옴표는 두 층이 겹쳐 이
// 가드가 옳게 못 벗긴다 → 그 자리의 사본은 FAIL.
function quoteStates(lines) {
  let st = 'none'
  return lines.map((l) => {
    const at = st
    for (let i = 0; i < l.text.length; i++) {
      const c = l.text[i]
      if (st === 'single') {
        if (c === "'") st = 'none'
      } else if (st === 'double') {
        if (c === '\\') i++
        else if (c === '"') st = 'none'
      } else if (c === '\\') i++
      else if (c === "'") st = 'single'
      else if (c === '"') st = 'double'
      else if (c === '#' && (i === 0 || /[\s;&|()]/.test(l.text[i - 1]))) break
    }
    return { ...l, state: at }
  })
}
function wordsOfLine(l, site, lang) {
  if (l.state === 'double') throw new Fatal(`${site}:${l.line}`, lang, '바깥 큰따옴표 안의 명령이다 — 인용이 두 층이라 문자 그대로 비교할 수 없다')
  if (l.state === 'single') {
    // 바깥 작은따옴표 문자열 = 안쪽 셸 스크립트. 이 줄에서 바깥 따옴표가 닫히면 그 뒤는 바깥 셸이다.
    const j = l.text.indexOf("'")
    if (j < 0) return lexWords(l.text)
    return [...lexWords(l.text.slice(0, j)), { op: ';' }, ...lexWords(l.text.slice(j + 1))]
  }
  return lexWords(l.text)
}

// ── 명령 속 정규식 추출 ──────────────────────────────────────────────────────────────────
const KIND = {
  // `cargo llvm-cov --ignore-filename-regex <re>` (또는 `=<re>`)
  llvmcov: {
    label: 'cargo llvm-cov --ignore-filename-regex',
    cmdWord: 'llvm-cov',
    trigger: /--ignore-filename-regex/,
    extract(ws) {
      const out = []
      ws.forEach((x, i) => {
        if (x.op) return
        if (x.w === '--ignore-filename-regex') {
          const nx = ws[i + 1]
          out.push(nx && !nx.op ? nx : null)
        } else if (x.w.startsWith('--ignore-filename-regex=')) out.push({ ...x, w: x.w.slice('--ignore-filename-regex='.length) })
      })
      return out
    },
  },
  // `grep -vE <re> <…cover…>` — 커버 프로필에서 경계 줄을 걷어내는 go 게이트의 모양.
  // 마크다운 스팬(`loose`)은 피연산자 없이 명령만 전사하므로 커버 프로필 조건을 풀어 준다.
  // 긴 옵션(`--invert-match`·`--extended-regexp`·`--regexp=`)과 `-e` 도 읽는다 — 짧은 묶음만 읽으면
  // `grep --extended-regexp -v '…' cover.out` 같은 둘째 필터가 통째로 안 보였다(Grok 레그 실측).
  grepcover: {
    label: 'grep -vE … <cover profile>',
    cmdWord: 'grep',
    trigger: /\be?grep\b/,
    extract(ws, loose) {
      const out = []
      ws.forEach((x, i) => {
        if (x.op || !/(^|\/)e?grep$/.test(x.w)) return
        const g = grepArgs(ws, i + 1, x.w.endsWith('egrep'))
        let onCover = loose
        for (let k = g.next; ws[k] && !ws[k].op; k++) if (/cover/.test(ws[k].w)) onCover = true
        // 반전 매칭(-v)만 「경계 줄 걷어내기」다. 모양을 못 읽으면(-E 없음 · -f · 패턴 둘) FAIL(null).
        if (!onCover || !g.invert) return
        out.push(g.ok ? g.pat : null)
      })
      return out
    },
  },
}
// grep 인자 → { invert, ok, pat(단어), next(피연산자 시작) }. ok=false 는 「이 가드가 모르는 모양」이다.
function grepArgs(ws, j, egrep) {
  let invert = false
  let ere = egrep
  let bad = false
  const pats = []
  for (; ws[j] && !ws[j].op && ws[j].w.startsWith('-') && ws[j].w !== '-'; j++) {
    const o = ws[j].w
    if (o === '--') {
      j++
      break
    }
    if (o === '--invert-match') invert = true
    else if (o === '--extended-regexp') ere = true
    else if (o === '--regexp' || o === '--file') {
      if (o === '--file') bad = true
      pats.push(ws[++j])
    } else if (o.startsWith('--regexp=')) pats.push({ ...ws[j], w: o.slice(9) })
    else if (o.startsWith('--file=')) bad = true
    else if (/^--(basic-regexp|fixed-strings|perl-regexp)$/.test(o)) bad = true
    else if (/^-[A-Za-z0-9]+$/.test(o)) {
      const cl = o.slice(1)
      if (cl.includes('v')) invert = true
      if (cl.includes('E')) ere = true
      if (/[FGP]/.test(cl)) bad = true
      const argAt = cl.search(/[ef]/)
      if (argAt >= 0) {
        if (cl[argAt] === 'f') bad = true
        const rest = cl.slice(argAt + 1)
        pats.push(rest ? { ...ws[j], w: rest } : ws[++j])
      }
    }
  }
  if (!pats.length && ws[j] && !ws[j].op) pats.push(ws[j++])
  const ok = ere && !bad && pats.length === 1 && !!pats[0] && !pats[0].op
  return { invert, ok, pat: ok ? pats[0] : null, next: j }
}
// 파일 종류별로 「실행되는 명령 줄」만 모은다.
function commandLines(rel, lang) {
  const text = read(rel, lang)
  const L = text.split('\n')
  if (/\.ya?ml$/.test(rel)) {
    const out = []
    for (let i = 0; i < L.length; i++) {
      const m = L[i].match(/^(\s*)(?:-\s+)?run\s*:\s*(.*)$/)
      if (!m) continue
      const keyCol = L[i].indexOf('run')
      const v = m[2]
      if (/^[|>][-+0-9]*\s*(#.*)?$/.test(v)) {
        const block = []
        let j = i + 1
        for (; j < L.length; j++) {
          if (L[j].trim() === '') continue
          if (L[j].match(/^\s*/)[0].length <= keyCol) break
          block.push({ line: j + 1, text: L[j] })
        }
        out.push(...quoteStates(block))
        i = j - 1
      } else if (/^["']/.test(v)) out.push({ line: i + 1, text: v, quotedYaml: true, state: 'none' })
      else out.push({ line: i + 1, text: v, state: 'none' })
    }
    return out
  }
  if (/\.md$/.test(rel)) {
    // 인라인 코드 스팬 + 펜스 블록(``` · ~~~). 마크다운은 둘 다 백슬래시를 건드리지 않는다(CommonMark).
    // 펜스 안은 셸 줄로 읽는다(스팬이 아니다 — 피연산자까지 적힌 명령이다). 펜스를 빼면 다른 정규식의
    // 사본이 그 안에서 조용히 낡았다(등록부 coverage-boundary-guard-residuals). 들여쓰기는 묻지 않는다 —
    // 목록 안 펜스도 코드이고, 더 읽어서 생기는 것은 눈에 보이는 DRIFT 뿐이다. 닫히지 않은 펜스는 끝까지 간다.
    const out = []
    let fence = null
    let block = []
    L.forEach((raw, i) => {
      // 인용 블록(`> `) 안의 펜스 · 코드도 같다 — 표지를 벗기고 읽는다(벗기기 전에는 펜스가 열리지 않아 SILENT 였다, Grok 레그).
      const t = raw.replace(/^[ \t]*(?:>[ \t]?)+/, '')
      const fm = t.match(/^[ \t]*(`{3,}|~{3,})(.*)$/)
      if (fence) {
        if (fm && fm[1][0] === fence.ch && fm[1].length >= fence.len && !fm[2].trim()) {
          out.push(...quoteStates(block))
          block = []
          fence = null
        } else block.push({ line: i + 1, text: t })
        return
      }
      if (fm && !(fm[1][0] === '`' && fm[2].includes('`'))) {
        fence = { ch: fm[1][0], len: fm[1].length }
        return
      }
      // 네 칸 · 탭 들여쓴 줄은 들여쓴 코드 블록일 수 있다(Grok 레그) — 목록 속 산문과 가르지 않고 셸 줄로도 읽는다.
      // 산문의 스팬은 백틱이 낱말에 붙어 명령 낱말로 읽히지 않는다.
      if (/^( {4}|\t)/.test(t)) out.push({ line: i + 1, text: t, state: 'none' })
      for (const m of t.matchAll(/(`+)(?!`)([\s\S]*?[^`])\1(?!`)/g)) {
        let body = m[2]
        if (/^ .* $/.test(body) && body.trim()) body = body.slice(1, -1)
        out.push({ line: i + 1, text: body, state: 'none', span: true })
      }
    })
    if (fence) out.push(...quoteStates(block))
    return out
  }
  return quoteStates(L.map((text, i) => ({ line: i + 1, text })))
}
// `loose` — 등록된 규칙 문서의 스팬은 피연산자 없이 명령만 전사하므로 커버 프로필 조건을 푼다. 등록 안 된
// 문서를 훑을 때는 끈다(아무 문서의 `grep -vE '…'` 스팬이 go 사본으로 읽히면 안 된다).
// `sweep` — 등록 안 된 자리를 훑을 때. 파일 전체의 인용 추적은 heredoc · 중첩 `$(…)` 에서 틀리므로(실측: 시험 셸
// 아홉 곳이 「바깥 큰따옴표」로 읽혔다) 그 줄을 FAIL 로 던지지 않고 한 층으로 읽는다 — 사본이 나오면 DRIFT 로 드러난다.
function findRegexes(rel, lang, kind, { loose = true, sweep = false } = {}) {
  const K = KIND[kind]
  const hits = []
  for (const l of commandLines(rel, lang)) {
    if (!K.trigger.test(l.text)) continue
    const ws = sweep && l.state === 'double' ? lexWords(l.text) : wordsOfLine(l, rel, lang)
    // 마크다운 스팬은 명령을 담고 있을 때만 전사로 친다(`--flag="…"` 같은 모양 안내는 사본이 아니다).
    if (l.span && !ws.some((x) => x.w === K.cmdWord || x.w?.endsWith('/' + K.cmdWord))) continue
    for (const v of K.extract(ws, loose && !!l.span)) {
      if (l.quotedYaml) throw new Fatal(`${rel}:${l.line}`, lang, 'YAML 따옴표 스칼라 안의 명령이다 — YAML 이스케이프까지 벗겨야 해 이 가드가 비교하지 않는다')
      if (v === null) throw new Fatal(`${rel}:${l.line}`, lang, `\`${K.label}\` 의 모양을 읽지 못했다(인자 없음 · -E 없음 · -f · 패턴 여럿)`)
      if (v.exp) throw new Fatal(`${rel}:${l.line}`, lang, `\`${K.label}\` 의 값에 셸 전개가 있다(${v.w}) — 전개된 값은 문자 그대로 비교할 수 없다`)
      hits.push({ line: l.line, value: v.w })
    }
  }
  return hits
}

// go 게이트의 프로필 사슬 — `go test … -coverprofile=X` → `grep -vE RE X > Y` → `go tool cover -func=Y` 이 전부여야 한다.
// 정규식 하나만 읽던 동안 그 뒤의 `sed -i '/…/d' Y` · `awk … Y > t && mv t Y` 가 둘째 omit 손잡이로 SILENT 였다
// (등록부 coverage-boundary-guard-residuals). 판정은 줄 본문으로 한다 — 하네스는 `sh -c '…'` · `"$(…)"` 안이라 낱말로
// 나누면 리더가 한 낱말에 묻힌다. X·Y 를 언급하는 줄은 생산자 · 그 grep · 리더 셋뿐이고, 셋 다 정확히 한 번이다.
// `cover` 가 든 글롭 낱말(`cover.*`)은 X·Y 를 이름 없이 건드리므로 사슬 밖에서 FAIL 이다.
function shellCode(text) {
  let q = null
  for (let i = 0; i < text.length; i++) {
    const c = text[i]
    if (q) {
      if (c === '\\' && q === '"') i++
      else if (c === q) q = null
    } else if (c === '\\') i++
    else if (c === "'" || c === '"') q = c
    // 낱말 머리의 `#` 만 주석이다 — 공백 뒤만이 아니라 연산자(`;` `&` `|` `(` `)` `<` `>`) 뒤도(`…;# ./...`, Grok 레그).
    else if (c === '#' && (i === 0 || /[\s;&|()<>]/.test(text[i - 1]))) return text.slice(0, i)
  }
  return text
}
function goProfileChain(rel, grepLine) {
  const lines = commandLines(rel, 'go')
  const gl = lines.find((l) => l.line === grepLine)
  const ws = wordsOfLine(gl, rel, 'go')
  const gi = ws.findIndex((x) => !x.op && /(^|\/)e?grep$/.test(x.w))
  const g = grepArgs(ws, gi + 1, ws[gi].w.endsWith('egrep'))
  const ins = []
  let k = g.next
  for (; ws[k] && !ws[k].op; k++) ins.push(ws[k].w)
  const site = `${rel}:${grepLine}`
  const X = ins.length === 1 ? ins[0] : null
  const Y = ws[k]?.op === '>' && ws[k - 1] && !ws[k - 1].op && ws[k + 1] && !ws[k + 1].op ? ws[k + 1].w : null
  // 언급은 **파일 이름**으로 센다 — `./cover.out` 으로 만들고 `cover.out` 으로 건드리는 별칭이 경로 비교로는 SILENT 였다(Grok 레그).
  const base = (p) => p.split('/').pop()
  const bx = X && base(X)
  const by = Y && base(Y)
  if (!X || !Y || !bx || !by || bx.includes(by) || by.includes(bx) || /[$*?`]/.test(X + Y))
    throw new Fatal(site, 'go', `커버 프로필 grep 의 입력 · 출력(${X} → ${Y})을 이름으로 가를 수 없다 — 사슬을 읽지 못한다`)
  const count = (t, s) => t.split(s).length - 1
  const e = esc
  const isProducer = (t) => /\bgo\s+test\b/.test(t) && new RegExp(`-coverprofile[= ]${e(X)}(?![\\w./-])`).test(t) && count(t, bx) === 1 && count(t, by) === 0
  const isReader = (t) => new RegExp(`\\bgo\\s+tool\\s+cover\\s+-func[= ]${e(Y)}(?![\\w./-])`).test(t) && count(t, by) === 1 && count(t, bx) === 0
  const roles = { producer: [], reader: [] }
  for (const raw of lines) {
    // 셸 주석은 명령이 아니다 — 따옴표 밖의 `#`(줄머리 또는 공백 뒤)부터 끝까지 벗긴다.
    const l = { ...raw, text: shellCode(raw.text) }
    if (l.line === grepLine) {
      if (count(l.text, bx) !== 1 || count(l.text, by) !== 1)
        throw new Fatal(site, 'go', `커버 프로필 grep 줄이 ${X} · ${Y} 를 한 번씩만 언급해야 한다 — 같은 줄의 둘째 명령은 둘째 손잡이다`)
      continue
    }
    const globby = /(^|\s)[^\s]*cover[^\s]*[*?][^\s]*|(^|\s)[^\s]*[*?][^\s]*cover/.test(l.text)
    if (!globby && !count(l.text, bx) && !count(l.text, by)) continue
    // 생산자가 재는 패키지를 좁히면(`-coverpkg` · `./...` 가 아닌 패키지 패턴) 프로필에 줄이 아예 안 실린다 — 둘째 손잡이다(Grok 레그).
    if (/\bgo\s+test\b/.test(l.text) && count(l.text, bx)) {
      if (/-coverpkg\b/.test(l.text)) throw new Fatal(`${rel}:${l.line}`, 'go', '생산자에 `-coverpkg` 가 있다 — 프로필에 실리는 패키지가 바뀌어 이 가드의 전개와 갈린다')
      if (!/(^|\s)\.\/\.\.\.(?=\s|$)/.test(l.text)) throw new Fatal(`${rel}:${l.line}`, 'go', '생산자의 패키지 패턴이 `./...` 가 아니다 — 빠진 패키지는 프로필에 실리지 않는다')
    }
    if (!globby && isProducer(l.text)) roles.producer.push(l.line)
    else if (!globby && isReader(l.text)) roles.reader.push(l.line)
    else throw new Fatal(`${rel}:${l.line}`, 'go', `커버 프로필(${X} · ${Y})을 사슬 밖에서 건드린다 — 생산자 · grep · \`go tool cover -func\` 외의 줄은 둘째 omit 손잡이일 수 있다`)
  }
  for (const [role, at] of Object.entries(roles))
    if (at.length !== 1) throw new Fatal(site, 'go', `커버 프로필 사슬의 ${role === 'producer' ? `생산자(\`go test … -coverprofile=${X}\`)` : `리더(\`go tool cover -func=${Y}\`)`} 가 정확히 하나여야 한다(찾음 ${at.length})`)
}

// ── 소스 훑기(클래스 단위 SSOT 의 파일 매핑) ───────────────────────────────────────────────
// 주석·문자열·문자 리터럴을 걷어낸다 — 그 안의 `class`·`{` 가 구조로 읽히면 안 된다.
// 템플릿 겹(kotlin `${…}` · C# 보간 `{…}`)은 재귀로 푼다 — K_DEEP 을 넘으면 스택이 넘치기 전에 그 언어를 FAIL 로 던진다
// (integration-coverage.mjs 의 표지 lexer 와 같은 상한 · 묶지 않으면 RangeError 로 다른 언어의 판정까지 잃는다).
const K_DEEP = 100
function stripCode(src, lang, site = '') {
  const n = src.length
  const nestedComments = lang === 'kotlin'
  const blockComment = (k) => {
    let d = 1
    k += 2
    while (k < n && d > 0) {
      if (nestedComments && src.startsWith('/*', k)) {
        d++
        k += 2
      } else if (src.startsWith('*/', k)) {
        d--
        k += 2
      } else k++
    }
    return k
  }
  const lineComment = (k) => {
    while (k < n && src[k] !== '\n') k++
    return k
  }
  const charLit = (k) => {
    k++
    k += src[k] === '\\' ? 2 : 1
    while (k < n && src[k] !== "'" && src[k] !== '\n') k++
    return k + 1
  }
  const isStringStart = (k) => {
    if (src[k] === '"') return true
    if (lang === 'csharp' && (src[k] === '@' || src[k] === '$')) {
      let j = k
      while (src[j] === '@' || src[j] === '$') j++
      return j > k && src[j] === '"'
    }
    return false
  }
  const codeUntilClose = (k, depth) => {
    if (depth > K_DEEP) throw new Fatal(site, lang === 'csharp' ? 'dotnet' : lang, `문자열 템플릿이 ${K_DEEP} 겹을 넘는다 — 이 가드가 구조를 읽지 못한다`)
    let d = 1
    while (k < n) {
      if (src.startsWith('//', k)) k = lineComment(k)
      else if (src.startsWith('/*', k)) k = blockComment(k)
      else if (isStringStart(k)) k = stringLit(k, depth)
      else if (src[k] === "'") k = charLit(k)
      else {
        if (src[k] === '{') d++
        else if (src[k] === '}' && --d === 0) return k + 1
        k++
      }
    }
    return n
  }
  const stringLit = (k, depth = 0) => {
    let verbatim = false
    let interp = false
    if (lang === 'csharp')
      while (src[k] === '@' || src[k] === '$') {
        if (src[k] === '@') verbatim = true
        else interp = true
        k++
      }
    let q = 0
    while (src[k + q] === '"') q++
    if (q >= 3) {
      const close = lang === 'csharp' ? '"'.repeat(q) : '"""'
      k += q
      while (k < n) {
        if (lang === 'java' && src[k] === '\\') k += 2
        else if (lang === 'kotlin' && src.startsWith('${', k)) k = codeUntilClose(k + 2, depth + 1)
        else if (src.startsWith(close, k)) {
          k += close.length
          while (src[k] === '"') k++
          return k
        } else k++
      }
      return n
    }
    if (q === 2) return k + 2
    k++
    while (k < n) {
      const c = src[k]
      if (verbatim) {
        if (c === '"') {
          if (src[k + 1] === '"') {
            k += 2
            continue
          }
          return k + 1
        }
      } else {
        if (c === '\\') {
          k += 2
          continue
        }
        if (c === '"') return k + 1
        if (c === '\n') return k
      }
      if (lang === 'kotlin' && src.startsWith('${', k)) k = codeUntilClose(k + 2, depth + 1)
      else if (lang === 'csharp' && interp && c === '{') k = src[k + 1] === '{' ? k + 2 : codeUntilClose(k + 1, depth + 1)
      else k++
    }
    return n
  }
  let out = ''
  for (let i = 0; i < n; ) {
    if (src.startsWith('//', i)) i = lineComment(i)
    else if (src.startsWith('/*', i)) {
      const j = blockComment(i)
      out += src.slice(i, j).replace(/[^\n]/g, ' ')
      i = j
    } else if (isStringStart(i)) {
      i = stringLit(i)
      out += '""'
    } else if (src[i] === "'") {
      i = charLit(i)
      out += '0'
    } else out += src[i++]
  }
  return out
}
const tokens = (code) => code.match(/[A-Za-z_$][\w$]*|::|\S/g) ?? []
const IDENT = /^[A-Za-z_$][\w$]*$/

// java: 파일 → 클래스 파일 경로. 최상위 타입 T 는 `T.class`, 중첩·익명·enum 상수 본문이 있으면
// `T$1.class` 대표를 더한다(`**/T.class` 는 그것을 빼지 않는다 → 부분 제외 = FAIL).
function javaClassFiles(src, file) {
  const t = tokens(stripCode(src, 'java', file))
  let pkg = ''
  const tops = []
  const stack = []
  let pending = null
  let top = null
  let enumAt = 0
  for (let i = 0; i < t.length; i++) {
    const w = t[i]
    if (w === 'package' && stack.length === 0 && !pkg) {
      let j = i + 1
      while (j < t.length && t[j] !== ';') pkg += t[j++]
      i = j
      continue
    }
    const isDecl =
      (w === 'class' || w === 'interface' || w === 'enum' || (w === 'record' && (t[i + 2] === '(' || t[i + 2] === '<'))) &&
      t[i - 1] !== '.' &&
      IDENT.test(t[i + 1] ?? '')
    if (isDecl) {
      if (stack.length === 0) tops.push((top = { name: t[i + 1], companions: false }))
      else if (top) top.companions = true
      pending = w === 'enum' && stack.length === 0 ? 'enum' : 'type'
      i++
      continue
    }
    if (w === 'new' && top) {
      let j = i + 1
      while (j < t.length && (IDENT.test(t[j]) || t[j] === '.')) j++
      if (t[j] === '<')
        for (let d = 0; j < t.length; j++) {
          if (t[j] === '<') d++
          else if (t[j] === '>' && --d === 0) {
            j++
            break
          }
        }
      if (t[j] === '(') {
        for (let d = 0; j < t.length; j++) {
          if (t[j] === '(') d++
          else if (t[j] === ')' && --d === 0) {
            j++
            break
          }
        }
        if (t[j] === '{') top.companions = true
      }
    }
    if (w === '{') {
      if (enumAt && stack.length === enumAt && top) top.companions = true // enum 상수 본문 → T$1
      stack.push(pending ? 'type' : 'other')
      if (pending === 'enum') enumAt = stack.length
      pending = null
    } else if (w === '}') {
      stack.pop()
      if (stack.length < enumAt) enumAt = 0
      if (stack.length === 0) top = null
    } else if (w === ';' && enumAt && stack.length === enumAt) enumAt = 0
  }
  const dir = pkg ? pkg.replace(/\./g, '/') + '/' : ''
  return tops.flatMap((x) => [`${dir}${x.name}.class`, ...(x.companions ? [`${dir}${x.name}$1.class`] : [])])
}
// kotlin: 파일 → JVM 클래스 이름. 최상위 class/interface/object T 는 `T` 와 `T$…`(코루틴·람다·중첩 —
// Kotlin 은 거의 늘 만든다), 최상위 fun/val/var 가 있으면 파일 파사드 `<Stem>Kt` 와 `<Stem>Kt$…`.
// ⚠️ 파사드 이름은 **파일 이름**에서 온다 — `auth.kt` 의 최상위 함수는 `AuthKt` 로 가지 `AuthClient…` 로
// 가지 않는다. 그래서 `AuthClient*` 로는 그 파일이 부분만 빠진다(→ FAIL 로 드러난다).
function kotlinClasses(src, file) {
  const jvmName = src.match(/@file\s*:\s*JvmName\s*\(\s*"([^"]+)"\s*\)/)?.[1]
  const code = stripCode(src, 'kotlin', file)
  const pkg = code.match(/^\s*package\s+([\w.]+)/m)?.[1] ?? ''
  const t = tokens(code)
  const tops = []
  let depth = 0
  let paren = 0
  let facade = false
  for (let i = 0; i < t.length; i++) {
    const w = t[i]
    if (w === '{') depth++
    else if (w === '}') depth--
    else if (w === '(') paren++
    else if (w === ')') paren--
    if (depth !== 0 || paren !== 0) continue
    if ((w === 'class' || w === 'interface' || w === 'object') && t[i - 1] !== '::') {
      if (IDENT.test(t[i + 1] ?? '')) tops.push(t[++i])
    } else if (w === 'fun' && t[i + 1] !== 'interface') facade = true
    else if (w === 'val' || w === 'var') facade = true
  }
  const P = pkg ? pkg + '.' : ''
  const names = tops.flatMap((n) => [P + n, `${P}${n}$<synthetic>`])
  if (facade) {
    const stem = jvmName ?? basename(file, '.kt').replace(/^./, (c) => c.toUpperCase()) + 'Kt'
    names.push(P + stem, `${P}${stem}$<synthetic>`)
  }
  return names
}
// C#: 파일 → 최상위 타입의 CLR 전체 이름. coverlet 은 제외된 타입의 **중첩 타입까지** 뺀다
// (`Instrumenter.IsTypeExcluded` 가 `DeclaringType` 사슬을 걷는다) — 그래서 최상위만 보면 된다.
function csharpTypes(src, file) {
  const t = tokens(stripCode(src, 'csharp', file).replace(/^[ \t]*#.*$/gm, ''))
  const stack = []
  let fileNs = null
  let pendingNs = null
  let pending = false
  const tops = []
  const nsName = () => {
    const parts = [fileNs, ...stack.filter((s) => s.kind === 'ns').map((s) => s.name)].filter(Boolean)
    return parts.length ? parts.join('.') + '.' : ''
  }
  for (let i = 0; i < t.length; i++) {
    const w = t[i]
    if (w === 'namespace') {
      let j = i + 1
      let s = ''
      while (j < t.length && (IDENT.test(t[j]) || t[j] === '.')) s += t[j++]
      if (t[j] === ';') fileNs = s
      else pendingNs = s
      i = j - 1
      continue
    }
    if (['class', 'struct', 'interface', 'enum', 'record', 'delegate'].includes(w)) {
      if ((w === 'class' || w === 'struct') && t[i - 1] === 'record') continue
      let j = i + 1
      if (w === 'record' && (t[j] === 'class' || t[j] === 'struct')) j++
      if (w === 'delegate') {
        let p = j
        while (p < t.length && t[p] !== '(' && t[p] !== ';') p++
        j = p - 1
        if (t[j] === '>') for (let d = 0; j > i; j--) if (t[j] === '>') d++; else if (t[j] === '<' && --d === 0) { j--; break }
      }
      const name = t[j]
      if (!IDENT.test(name ?? '')) continue // `where T : class` 같은 제약
      let arity = 0
      if (t[j + 1] === '<' && w !== 'delegate') {
        arity = 1
        for (let k = j + 1, d = 0; k < t.length; k++) {
          if (t[k] === '<') d++
          else if (t[k] === '>' && --d === 0) break
          else if (t[k] === ',' && d === 1) arity++
        }
      }
      if (stack.every((s) => s.kind === 'ns')) tops.push(nsName() + name + (arity ? '`' + arity : ''))
      pending = w !== 'delegate'
      i = j
      continue
    }
    if (w === '{') {
      if (pendingNs !== null) {
        stack.push({ kind: 'ns', name: pendingNs })
        pendingNs = null
      } else stack.push({ kind: pending ? 'type' : 'other' })
      pending = false
    } else if (w === '}') stack.pop()
    else if (w === ';') pending = false
  }
  return tops
}

// ── 설정 파일 파서(쓰이는 부분만) ────────────────────────────────────────────────────────────
// XML 주석을 같은 길이의 공백으로 바꾼다 — 줄 번호를 보존하기 위해.
const blankXmlComments = (x) => x.replace(/<!--[\s\S]*?-->/g, (m) => m.replace(/[^\n]/g, ' '))
// 스크립트(TS·Kotlin DSL) 토크나이저 — 문자열 **값**을 보존한다. 템플릿 보간이 낀 문자열은 dyn.
function scriptTokens(src, { kotlin = false } = {}) {
  const toks = []
  const n = src.length
  const idRe = /[A-Za-z_$][\w$]*/y
  for (let i = 0; i < n; ) {
    const c = src[i]
    if (src.startsWith('//', i)) {
      while (i < n && src[i] !== '\n') i++
    } else if (src.startsWith('/*', i)) {
      const j = src.indexOf('*/', i + 2)
      i = j < 0 ? n : j + 2
    } else if (kotlin && src.startsWith('"""', i)) {
      const j = src.indexOf('"""', i + 3)
      const v = src.slice(i + 3, j < 0 ? n : j)
      toks.push({ t: 'str', v, dyn: v.includes('$'), pos: i })
      i = j < 0 ? n : j + 3
    } else if (c === '"' || c === "'" || c === '`') {
      let j = i + 1
      let v = ''
      let dyn = false
      while (j < n && src[j] !== c) {
        if (src[j] === '\\') {
          v += src[j + 1] ?? ''
          j += 2
          continue
        }
        if (src[j] === '$' && (c === '`' ? src[j + 1] === '{' : kotlin && c === '"' && /[{A-Za-z_]/.test(src[j + 1] ?? ''))) dyn = true
        v += src[j++]
      }
      toks.push({ t: 'str', v, dyn, pos: i })
      i = j + 1
    } else if (/\s/.test(c)) i++
    else {
      idRe.lastIndex = i
      const m = idRe.exec(src)
      if (m) {
        toks.push({ t: 'id', v: m[0], pos: i })
        i += m[0].length
      } else toks.push({ t: 'p', v: c, pos: i++ })
    }
  }
  return toks
}
function matchClose(toks, i) {
  const open = toks[i].v
  const close = { '{': '}', '[': ']', '(': ')' }[open]
  for (let d = 0, k = i; k < toks.length; k++) {
    if (toks[k].t !== 'p') continue
    if (toks[k].v === open) d++
    else if (toks[k].v === close && --d === 0) return k
  }
  return -1
}
// ── 언어별 SSOT ─────────────────────────────────────────────────────────────────────────────
// 각 항목: dir · universe(제품 소스, 테스트 제외 — 그 게이트가 재는 범위) · ssot() → { site, label,
// entries[{pattern,line}], set, partial[{file,detail}], dead[pattern] }.
const SSOT = {
  java: {
    dir: 'java',
    universe: () => FILES.filter((f) => /^java\/([^/]+)\/src\/main\/java\/.+\.java$/.test(f)),
    ssot(U) {
      // `<jacoco.skip>true</jacoco.skip>` 인 모듈은 게이트가 **통째로** 안 잰다(예: examples) — 그 모듈의
      // 파일 전부가 omit 이다. 모집단에서 빼 버리면 모듈 하나를 skip 해도 `list --json` 소비자가 그 파일을
      // 모른다(Grok 레그 실측: 당시 Sonar 사본 대조에서 그 변이가 SILENT 였다).
      // 값은 리터럴 true/false 만 읽는다 — 속성 참조 따위는 FAIL. 루트 pom 의 true 는 모든 모듈을 끄므로 FAIL 이다
      // (모듈 pom 만 보던 동안 루트의 skip 은 SILENT 였다 — Grok 레그).
      const skipVal = (f) => {
        const vs = [...blankXmlComments(read(f, 'java')).matchAll(/<jacoco\.skip>\s*([^<]*?)\s*<\/jacoco\.skip>/g)].map((m) => m[1])
        const bad = vs.find((v) => v !== 'true' && v !== 'false')
        if (bad !== undefined) throw new Fatal(f, 'java', `<jacoco.skip> 값이 리터럴 true/false 가 아니다(${bad}) — 이 가드는 펼치지 않는다`)
        return vs.includes('true')
      }
      if (skipVal('java/pom.xml')) throw new Fatal('java/pom.xml', 'java', '루트 pom 의 <jacoco.skip>true — 모든 모듈의 게이트가 꺼진다')
      const skipped = new Set(
        FILES.filter((f) => /^java\/[^/]+\/pom\.xml$/.test(f))
          .filter(skipVal)
          .map((f) => f.split('/')[1]),
      )
      const forced = new Map(U.filter((f) => skipped.has(f.split('/')[1])).map((f) => [f, 'jacoco.skip']))
      const site = 'java/pom.xml'
      const poms = FILES.filter((f) => /^java\/(?:[^/]+\/)?pom\.xml$/.test(f))
      const blocks = []
      for (const p of poms) {
        const x = blankXmlComments(read(p, 'java'))
        for (const m of x.matchAll(/<plugin>([\s\S]*?)<\/plugin>/g))
          if (/<artifactId>\s*jacoco-maven-plugin\s*<\/artifactId>/.test(m[1])) blocks.push({ p, x, body: m[1], at: m.index + 8 })
      }
      if (blocks.length !== 1 || blocks[0].p !== site)
        throw new Fatal(site, 'java', `jacoco-maven-plugin 설정이 ${site} 한 곳에 있어야 한다(찾은 곳: ${blocks.map((b) => b.p).join(', ') || '없음'})`)
      const { x, body, at } = blocks[0]
      const execIdx = body.search(/<executions>/)
      const pluginLevel = execIdx < 0 ? body : body.slice(0, execIdx) + body.slice(body.indexOf('</executions>') + 13)
      const execPart = execIdx < 0 ? '' : body.slice(execIdx, body.indexOf('</executions>'))
      if (/<exclude>/.test(execPart) || /<includes>/.test(body))
        throw new Fatal(site, 'java', 'execution 단위 <exclude> 또는 <includes> 가 있다 — 이 가드는 플러그인 단위 <excludes> 만 읽는다')
      // 플러그인 `<skip>` 은 report · check 를 통째로 건너뛴다(JaCoCo `skip` 매개변수 — Grok 레그).
      if (/<skip>/.test(body)) throw new Fatal(site, 'java', 'jacoco-maven-plugin 에 <skip> 이 있다 — 게이트가 통째로 꺼질 수 있어 이 가드가 모델하지 않는다')
      const entries = []
      for (const m of pluginLevel.matchAll(/<exclude>\s*([^<]+?)\s*<\/exclude>/g)) {
        const idx = body.indexOf(m[0])
        // 속성 간접 참조(`${…}` · `@{…}`)는 Maven 이 펼친 값으로 빼는데 여기서는 0 파일에 맞는 글롭이다 — SILENT 였다.
        if (/[$@]\{/.test(m[1])) throw new Fatal(`${site}:${lineAt(x, at + idx)}`, 'java', `<exclude> 에 속성 참조가 있다(${m[1]}) — 이 가드는 펼치지 않는다`)
        entries.push({ pattern: m[1], line: lineAt(x, at + idx) })
      }
      const res = entries.map((e) => ({ ...e, re: antRegex(e.pattern) }))
      return classify({
        lang: 'java',
        site,
        label: 'jacoco <excludes>',
        entries,
        U,
        classesOf: (f) => javaClassFiles(read(f, 'java'), f),
        isExcluded: (c) => res.some((r) => r.re.test(c)),
        res,
        forced,
      })
    },
  },
  kotlin: {
    dir: 'kotlin',
    // KGP 의 main 기본 자리는 둘이다 — src/main/java 의 .kt 도 출하 클래스로 컴파일된다(integration-coverage.mjs 머리의 실측).
    // 그 레인의 .java 는 이 가드가 클래스로 펴지 않으니 FAIL, 자리를 더하는 손잡이는 ssot() 가 FAIL 로 막는다.
    universe() {
      const java = FILES.filter((f) => /^kotlin\/src\/main\/.+\.java$/.test(f))
      if (java.length) throw new Fatal(java[0], 'kotlin', `kotlin 레인의 .java ${java.length} 개(${java.join(', ')}) — 이 가드는 .kt 만 클래스로 편다`)
      return FILES.filter((f) => /^kotlin\/src\/main\/(kotlin|java)\/.+\.kt$/.test(f))
    },
    ssot(U) {
      const site = 'kotlin/build.gradle.kts'
      const src = read(site, 'kotlin')
      const toks = scriptTokens(src, { kotlin: true })
      // 소스 집합 설정은 낱말(srcDir · source · exclude …)로 거르면 샌다 — 아는 꼴은 실제 트리의 한 줄
      // `sourceSets.named("test") { kotlin.srcDir("<리터럴>") }` 그대로뿐이고, 그 밖의 `sourceSets` 와 srcDir 류는 FAIL.
      const KNOWN_SET = ['sourceSets', '.', 'named', '(', 'test', ')', '{', 'kotlin', '.', 'srcDir', '(', '', ')', '}']
      const isKnownSet = (i) =>
        KNOWN_SET.every((v, k) => {
          const t = toks[i + k]
          if (k === 4 || k === 11) return t?.t === 'str' && !t.dyn && (k === 11 || t.v === v)
          return t !== undefined && t.t !== 'str' && t.v === v
        })
      const known = new Set()
      for (const [i, t] of toks.entries()) {
        if (t.t !== 'id' || t.v !== 'sourceSets') continue
        if (!isKnownSet(i))
          throw new Fatal(`${site}:${lineAt(src, t.pos)}`, 'kotlin', '`sourceSets` 설정이 이 가드가 아는 꼴(`sourceSets.named("test") { kotlin.srcDir("…") }`)이 아니다 — main 의 자리 · 필터가 바뀌면 우주가 낡는다')
        for (let k = 0; k < KNOWN_SET.length; k++) known.add(i + k)
      }
      for (const [i, t] of toks.entries())
        if (t.t === 'id' && /^(srcDir|srcDirs|setSrcDirs)$/.test(t.v) && !known.has(i))
          throw new Fatal(`${site}:${lineAt(src, t.pos)}`, 'kotlin', `\`${t.v}\` 가 \`sourceSets.named("test") { }\` 밖에 있다 — 이 가드의 우주는 KGP 의 main 기본 자리 둘(src/main/kotlin · src/main/java)뿐이다`)
      // Kover 가 통째로 안 재는 소스 집합 — 아는 꼴은 `excludedSourceSets.add("<리터럴>")` 이고 main 이 아니어야 한다.
      // `add("main")` 은 우주 전체를 빼는데 `excludes { }` 만 읽던 동안 SILENT 였다(등록부 coverage-boundary-guard-residuals).
      for (const [i, t] of toks.entries()) {
        if (t.t !== 'id' || t.v !== 'excludedSourceSets') continue
        const [dot, add, open, arg, close] = toks.slice(i + 1, i + 6)
        const ok = dot?.v === '.' && add?.t === 'id' && add.v === 'add' && open?.v === '(' && arg?.t === 'str' && !arg.dyn && close?.v === ')'
        if (!ok || arg.v === 'main')
          throw new Fatal(`${site}:${lineAt(src, t.pos)}`, 'kotlin', ok ? 'Kover `excludedSourceSets` 가 main 을 뺀다 — 게이트가 제품 소스를 통째로 안 잰다' : 'Kover `excludedSourceSets` 가 `.add("<리터럴>")` 꼴이 아니다 — 이 가드가 빠지는 소스 집합을 모른다')
      }
      const kov = toks.map((t, i) => i).filter((i) => toks[i].t === 'id' && toks[i].v === 'kover' && toks[i + 1]?.v === '{')
      if (kov.length !== 1) throw new Fatal(site, 'kotlin', `최상위 \`kover { }\` 블록이 하나여야 한다(찾음 ${kov.length})`)
      const end = matchClose(toks, kov[0] + 1)
      const inner = toks.slice(kov[0] + 2, end)
      const blockOf = (name) => inner.map((t, i) => i).filter((i) => inner[i].t === 'id' && inner[i].v === name && inner[i + 1]?.v === '{')
      if (blockOf('includes').length || inner.some((t) => t.t === 'id' && t.v === 'excludedClasses'))
        throw new Fatal(site, 'kotlin', 'kover `includes { }` 또는 `excludedClasses` 가 있다 — 이 가드는 `excludes { classes(...) }` 만 읽는다')
      const ex = blockOf('excludes')
      if (ex.length !== 1) throw new Fatal(site, 'kotlin', `kover \`excludes { }\` 블록이 하나여야 한다(찾음 ${ex.length}) — 변형별 필터는 이 가드가 모른다`)
      const exEnd = matchClose(inner, ex[0] + 1)
      const entries = []
      for (let i = ex[0] + 2; i < exEnd; i++) {
        const t = inner[i]
        if (t.t !== 'id') continue
        if (inner[i + 1]?.v === '(') {
          if (t.v !== 'classes') throw new Fatal(`${site}:${lineAt(src, t.pos)}`, 'kotlin', `kover 필터 \`${t.v}(...)\` 는 이 가드가 파일로 펼치지 못한다`)
          const close = matchClose(inner, i + 1)
          for (const a of inner.slice(i + 2, close)) {
            if (a.t === 'p' && a.v === ',') continue
            if (a.t !== 'str' || a.dyn) throw new Fatal(`${site}:${lineAt(src, a.pos)}`, 'kotlin', 'classes(...) 인자가 문자열 리터럴이 아니다')
            entries.push({ pattern: a.v, line: lineAt(src, a.pos) })
          }
          i = close
        } else if (inner[i + 1]?.v === '.') throw new Fatal(`${site}:${lineAt(src, t.pos)}`, 'kotlin', `\`${t.v}.…\` 속성 표기는 이 가드가 읽지 않는다`)
      }
      const res = entries.map((e) => ({ ...e, re: koverRegex(e.pattern) }))
      return classify({
        lang: 'kotlin',
        site,
        label: 'kover excludes.classes',
        entries,
        U,
        classesOf: (f) => kotlinClasses(read(f, 'kotlin'), f),
        isExcluded: (c) => res.some((r) => r.re.test(c)),
        res,
      })
    },
  },
  go: {
    dir: 'go',
    universe: () => FILES.filter((f) => /^go\/.+\.go$/.test(f) && !/_test\.go$/.test(f) && !/(^|\/)testdata\//.test(f)),
    ssot(U) {
      const site = '.github/workflows/go-ci.yml'
      const hits = findRegexes(site, 'go', 'grepcover')
      if (hits.length !== 1) throw new Fatal(site, 'go', `커버 프로필을 거르는 \`grep -vE\` 가 정확히 하나여야 한다(찾음 ${hits.length})`)
      const mod = read('go/go.mod', 'go').match(/^module\s+(\S+)/m)?.[1]
      if (!mod) throw new Fatal('go/go.mod', 'go', 'module 경로를 읽지 못했다 — 커버 프로필 줄을 만들 수 없다')
      goProfileChain(site, hits[0].line)
      const re = new RegExp(hits[0].value)
      const entries = [{ pattern: hits[0].value, line: hits[0].line }]
      return fileSsot({
        lang: 'go',
        site: `${site}:${hits[0].line}`,
        label: 'grep -vE on cover.out',
        entries,
        U,
        isOmitted: (f) => re.test(`${mod}/${f.slice(3)}:1.1,1.2 1 1`),
        literal: hits[0].value,
      })
    },
  },
  python: {
    dir: 'python',
    universe: () => FILES.filter((f) => /^python\/src\/keycloak_sdk\/.+\.py$/.test(f)),
    ssot(U) {
      const site = 'python/pyproject.toml'
      for (const f of ['python/.coveragerc', 'python/setup.cfg', 'python/tox.ini'])
        if (TRACKED.has(f) && /\[(coverage:)?(run|report)\]|omit/.test(read(f, 'python')))
          throw new Fatal(f, 'python', 'coverage 설정이 pyproject.toml 밖에도 있다 — 이 가드는 pyproject 만 읽는다')
      const text = read(site, 'python')
      // 모집단(python/src/keycloak_sdk)은 `source = ["keycloak_sdk"]` 가 정한다 — 그 값이 바뀌거나 `include` 가
      // 생기면 게이트가 재는 범위가 이 가드의 가정과 갈린다(coverage.py 는 source 가 있으면 run.include 를
      // 무시하지만 report.include 는 보고를 좁힌다). 모델하지 않는 형태이므로 FAIL.
      const source = tomlStrings(text, 'tool.coverage.run', 'source').map((e) => e.pattern)
      if (source.join(',') !== 'keycloak_sdk') throw new Fatal(site, 'python', `[tool.coverage.run] source 가 ["keycloak_sdk"] 가 아니다(${JSON.stringify(source)}) — 모집단 가정이 깨졌다`)
      for (const sec of ['tool.coverage.run', 'tool.coverage.report'])
        if (tomlKeyLine(text, sec, 'include')) throw new Fatal(`${site}:${tomlKeyLine(text, sec, 'include')}`, 'python', `[${sec}] include 가 있다 — 이 가드는 omit 만 펼친다`)
      const entries = [...tomlStrings(text, 'tool.coverage.run', 'omit'), ...tomlStrings(text, 'tool.coverage.report', 'omit')]
      const cwd = '/__root__/python'
      const res = entries.map((e) => ({ ...e, re: coveragePyRegex(e.pattern, cwd) }))
      return fileSsot({
        lang: 'python',
        site,
        label: '[tool.coverage] omit',
        entries,
        U,
        isOmitted: (f) => res.some((r) => r.re.test('/__root__/' + f)),
        res,
        subject: (f) => '/__root__/' + f,
      })
    },
  },
  node: {
    dir: 'node',
    universe: () => FILES.filter((f) => /^node\/src\/.+\.ts$/.test(f) && !/\.d\.ts$/.test(f)),
    ssot(U) {
      const site = 'node/vitest.config.ts'
      const src = read(site, 'node')
      const toks = scriptTokens(src)
      const cov = toks.map((t, i) => i).filter((i) => toks[i].t === 'id' && toks[i].v === 'coverage' && toks[i + 1]?.v === ':' && toks[i + 2]?.v === '{')
      if (cov.length !== 1) throw new Fatal(site, 'node', `\`coverage: { }\` 객체가 하나여야 한다(찾음 ${cov.length})`)
      const end = matchClose(toks, cov[0] + 2)
      // coverage 객체 바로 아래의 `include`·`exclude` 배열(중첩 객체 속 같은 이름은 아니다).
      const arrays = {}
      for (let i = cov[0] + 3, depth = 0; i < end; i++) {
        const t = toks[i]
        if (t.t === 'p' && '{[('.includes(t.v)) depth++
        else if (t.t === 'p' && '}])'.includes(t.v)) depth--
        else if (depth === 0 && t.t === 'id' && (t.v === 'exclude' || t.v === 'include') && toks[i + 1]?.v === ':') {
          if (toks[i + 2]?.v !== '[') throw new Fatal(`${site}:${lineAt(src, t.pos)}`, 'node', `coverage.${t.v} 가 배열 리터럴이 아니다`)
          arrays[t.v] = i + 2
        }
      }
      const strings = (key) => {
        if (arrays[key] === undefined) throw new Fatal(site, 'node', `coverage.${key} 가 없다 — 없으면 vitest 는 「불러온 파일만」 재서 모집단을 정할 수 없다`)
        const out = []
        for (const t of toks.slice(arrays[key] + 1, matchClose(toks, arrays[key]))) {
          if (t.t === 'p' && t.v === ',') continue
          if (t.t !== 'str' || t.dyn) throw new Fatal(`${site}:${lineAt(src, t.pos)}`, 'node', `coverage.${key} 에 문자열 리터럴이 아닌 항목이 있다(스프레드·변수는 이 가드가 못 펼친다)`)
          // 부정 패턴(`'!…'`)은 picomatch 가 반대로 읽는데 이 가드의 글롭으로는 0 파일이다 — include 에서 SILENT 였다.
          if (t.v.startsWith('!')) throw new Fatal(`${site}:${lineAt(src, t.pos)}`, 'node', `coverage.${key} 에 부정 패턴이 있다(${t.v}) — 이 가드는 펼치지 않는다`)
          out.push({ pattern: t.v, line: lineAt(src, t.pos) })
        }
        return out
      }
      const glob = (e) => ({ ...e, re: antRegex(e.pattern.replace(/^\.\//, ''), { braces: true }) })
      const entries = strings('exclude')
      const res = entries.map(glob)
      // `include` 밖의 파일은 게이트가 안 잰다 — 그것도 omit 이다(Grok 레그 실측: include 를 좁혀도 SILENT 였다).
      const inc = strings('include').map(glob)
      const forced = new Map(U.filter((f) => !inc.some((r) => r.re.test(f.slice(5)))).map((f) => [f, 'coverage.include 밖']))
      return fileSsot({
        lang: 'node',
        site,
        label: 'vitest coverage.exclude',
        entries,
        U,
        isOmitted: (f) => res.some((r) => r.re.test(f.slice(5))),
        res,
        subject: (f) => f.slice(5),
        forced,
      })
    },
  },
  dotnet: {
    dir: 'dotnet',
    universe: () => FILES.filter((f) => /^dotnet\/src\/.+\.cs$/.test(f)),
    ssot(U) {
      const site = 'dotnet/coverlet.runsettings'
      const x = blankXmlComments(read(site, 'dotnet'))
      if (/<(Include|ExcludeByFile|IncludeDirectory|ExcludeByAttribute)>/.test(x))
        throw new Fatal(site, 'dotnet', '<Include>/<ExcludeByFile>/<IncludeDirectory>/<ExcludeByAttribute> 가 있다 — 이 가드는 <Exclude> 타입 필터만 읽는다')
      const ms = [...x.matchAll(/<Exclude>([\s\S]*?)<\/Exclude>/g)]
      if (ms.length !== 1) throw new Fatal(site, 'dotnet', `<Exclude> 가 하나여야 한다(찾음 ${ms.length})`)
      const line = lineAt(x, ms[0].index)
      const entries = ms[0][1].split(',').map((s) => s.trim()).filter(Boolean).map((pattern) => ({ pattern, line }))
      const res = entries.map((e) => {
        const m = e.pattern.match(/^\[([^\]]+)\](.+)$/)
        if (!m || /\?/.test(e.pattern)) throw new Fatal(`${site}:${line}`, 'dotnet', `coverlet 필터 형식을 모른다: ${e.pattern}`)
        const w = (s) => new RegExp('^' + esc(s).replace(/\\\*/g, '.*') + '$')
        return { ...e, mod: w(m[1]), type: w(m[2]), re: w(m[2]) }
      })
      const asm = (f) => {
        // 가장 가까운 상위 디렉터리의 .csproj — AssemblyName 이 없으면 파일 이름이 어셈블리 이름이다.
        for (let d = dirname(f); d.startsWith('dotnet'); d = dirname(d)) {
          const pj = FILES.find((p) => dirname(p) === d && p.endsWith('.csproj'))
          if (pj) return read(pj, 'dotnet').match(/<AssemblyName>\s*([^<]+?)\s*<\/AssemblyName>/)?.[1] ?? basename(pj, '.csproj')
        }
        throw new Fatal(f, 'dotnet', '이 파일을 담는 .csproj 를 찾지 못했다 — 어셈블리 이름을 모른다')
      }
      const cls = (f) => csharpTypes(read(f, 'dotnet'), f).map((ty) => `[${asm(f)}]${ty}`)
      const one = (r, c) => {
        const [, a, ty] = c.match(/^\[([^\]]+)\](.+)$/)
        return r.mod.test(a) && r.type.test(ty)
      }
      const hit = (c) => res.some((r) => one(r, c))
      return classify({
        lang: 'dotnet',
        site: `${site}:${line}`,
        label: 'coverlet <Exclude>',
        entries,
        U,
        classesOf: cls,
        isExcluded: hit,
        res: res.map((r) => ({ ...r, test: (c) => one(r, c) })),
      })
    },
  },
  php: {
    dir: 'php',
    universe: () => FILES.filter((f) => /^php\/src\/.+\.php$/.test(f)),
    ssot(U) {
      const site = 'php/phpunit.xml'
      const x = blankXmlComments(read(site, 'php'))
      if (/<coverage[\s>][\s\S]*?<(include|exclude)>/.test(x)) throw new Fatal(site, 'php', '레거시 <coverage> include/exclude 가 있다 — 이 가드는 <source> 만 읽는다')
      // `<source>` 는 하나여야 한다 — 둘째 블록은 이 가드가 읽지 않으므로 모호함을 통과시키지 않는다.
      const srcs = [...x.matchAll(/<source[\s>][\s\S]*?<\/source>/g)]
      if (srcs.length !== 1) throw new Fatal(site, 'php', `<source> 가 하나여야 한다(찾음 ${srcs.length})`)
      const srcM = srcs[0]
      const block = (tag) => {
        const out = []
        for (const ex of srcM[0].matchAll(new RegExp(`<${tag}>([\\s\\S]*?)</${tag}>`, 'g')))
          for (const m of ex[1].matchAll(/<(file|directory)((?:\s+[\w-]+="[^"]*")*)\s*>\s*([^<]+?)\s*<\/\1>/g)) {
            const suffix = m[2].match(/suffix="([^"]*)"/)?.[1] ?? '.php'
            const prefix = m[2].match(/prefix="([^"]*)"/)?.[1] ?? ''
            out.push({
              pattern: m[1] === 'file' ? m[3] : `${m[3]}/ (prefix=${prefix} suffix=${suffix})`,
              kind: m[1],
              path: m[3].replace(/^\.\//, '').replace(/\/$/, ''),
              suffix,
              prefix,
              line: lineAt(x, srcM.index + ex.index + ex[0].indexOf(ex[1]) + m.index),
            })
          }
        return out
      }
      const rel = (f) => f.slice(4)
      const test = (e, f) =>
        e.kind === 'file' ? rel(f) === e.path : rel(f).startsWith(e.path + '/') && basename(f).endsWith(e.suffix) && basename(f).startsWith(e.prefix)
      const entries = block('exclude')
      const res = entries.map((e) => ({ ...e, test: (f) => test(e, f) }))
      // `<include>` 밖의 파일도 게이트가 안 잰다 — 그것도 omit 이다(node `coverage.include` 와 같은 판정).
      const inc = block('include')
      if (!inc.length) throw new Fatal(site, 'php', '<source><include> 가 없다 — 모집단을 정할 수 없다')
      const forced = new Map(U.filter((f) => !inc.some((e) => test(e, f))).map((f) => [f, '<include> 밖']))
      return fileSsot({
        lang: 'php',
        site,
        label: 'phpunit <source><exclude>',
        entries,
        U,
        isOmitted: (f) => res.some((r) => r.test(f)),
        res,
        subject: (f) => f,
        forced,
      })
    },
  },
  ruby: {
    dir: 'ruby',
    universe: () => FILES.filter((f) => /^ruby\/lib\/.+\.rb$/.test(f)),
    ssot(U) {
      const site = 'ruby/spec/spec_helper.rb'
      if (TRACKED.has('ruby/.simplecov')) throw new Fatal('ruby/.simplecov', 'ruby', '.simplecov 가 있다 — 이 가드는 spec_helper.rb 만 읽는다')
      // 필터를 다른 파일로 옮겨도 SimpleCov 는 같은 설정을 쓴다(`SimpleCov.skip` · `configure`) — spec_helper 만 읽던 동안
      // SILENT 였다(등록부 coverage-boundary-guard-residuals). 주석 밖에서 `SimpleCov` 를 부르는 파일은 이것 하나여야 한다.
      for (const f of FILES.filter((p) => p.startsWith('ruby/') && p !== site && !/\.(md|json|lock|ya?ml)$/.test(p))) {
        const at = read(f, 'ruby')
          .split('\n')
          .findIndex((l) => /\bSimpleCov\b/.test(l.replace(/(^|\s)#.*$/, '')))
        if (at >= 0) throw new Fatal(`${f}:${at + 1}`, 'ruby', 'spec_helper.rb 밖에서 SimpleCov 를 설정한다 — 이 가드는 spec_helper.rb 만 읽는다')
      }
      const text = read(site, 'ruby')
      const entries = []
      text.split('\n').forEach((raw, i) => {
        const l = raw.replace(/^\s*#.*$/, '')
        // `SimpleCov.add_filter "…"` 처럼 블록 밖에서 모듈 메서드로 불러도 같은 필터다(Grok 레그 실측:
        // 첫 판은 줄머리 `skip`/`add_filter` 만 읽어 그것이 SILENT 였다).
        const call = l.replace(/^\s*SimpleCov\s*\.\s*/, ' ')
        if (/^\s*SimpleCov\.start\s*\(?\s*["':]/.test(l) || /^\s*(cover|track_files|load_profile|profile)\b/.test(call))
          throw new Fatal(`${site}:${i + 1}`, 'ruby', '프로파일·cover·track_files 는 이 가드가 파일로 펼치지 못한다')
        const m = call.match(/^\s*(skip|add_filter)\b\s*(.*)$/)
        if (!m) return
        const a = m[2].trim().replace(/^\((.*)\)(\s*#.*)?$/, '$1')
        let re
        let s
        if ((s = a.match(/^"((?:[^"\\]|\\.)*)"\s*(#.*)?$/) || a.match(/^'([^']*)'\s*(#.*)?$/))) re = simplecovStringRegex(s[1])
        else if ((s = a.match(/^%r\{(.*)\}([imx]*)\s*(#.*)?$/) || a.match(/^\/((?:[^/\\]|\\.)*)\/([imx]*)\s*(#.*)?$/))) re = rubyRegex(s[1], s[2], `${site}:${i + 1}`)
        else throw new Fatal(`${site}:${i + 1}`, 'ruby', `${m[1]} 인자 형식을 모른다(블록·배열·변수는 파일로 펼치지 못한다): ${a}`)
        entries.push({ pattern: a.replace(/\s*#.*$/, ''), line: i + 1, re })
      })
      return fileSsot({
        lang: 'ruby',
        site,
        label: 'SimpleCov skip',
        entries,
        U,
        isOmitted: (f) => entries.some((e) => e.re.test(f.slice(5))),
        res: entries,
        subject: (f) => f.slice(5),
      })
    },
  },
  rust: {
    dir: 'rust',
    universe: () => FILES.filter((f) => /^rust\/src\/.+\.rs$/.test(f)),
    ssot(U) {
      const site = '.github/workflows/rust-ci.yml'
      const hits = findRegexes(site, 'rust', 'llvmcov')
      if (hits.length !== 1) throw new Fatal(site, 'rust', `\`--ignore-filename-regex\` 가 정확히 하나여야 한다(찾음 ${hits.length})`)
      const re = new RegExp(hits[0].value)
      const entries = [{ pattern: hits[0].value, line: hits[0].line }]
      return fileSsot({
        lang: 'rust',
        site: `${site}:${hits[0].line}`,
        label: 'cargo llvm-cov --ignore-filename-regex',
        entries,
        U,
        isOmitted: (f) => re.test('/__root__/' + f),
        literal: hits[0].value,
      })
    },
  },
}
const LANG_IDS = Object.keys(SSOT)
// `langs` — 이 가드가 omit 목록을 조인하는 언어 집합을 내보낸다(`covered <언어>`). `scripts/test/test-lang-universe.sh` 가 트리의
// 언어 집합과 분할로 대조한다 — 열 번째 언어가 이 표를 조용히 건너뛰지 못하게(등록부 symmetry-guards-cover-a-subset).
if (cmd === 'langs') {
  for (const id of LANG_IDS) console.log(`covered ${id}`)
  process.exit(0)
}

// 그 절에 `key =` 줄이 있으면 줄 번호(1부터), 없으면 0.
function tomlKeyLine(text, section, key) {
  let inSec = false
  const L = text.split('\n')
  for (let i = 0; i < L.length; i++) {
    const l = L[i].replace(/^\s*#.*$/, '')
    // 표 머리 뒤의 주석(`[sec] # …`)도 머리다 — 못 읽으면 앞 표가 이어지는 것으로 잘못 센다(Grok 레그).
    if (/^\s*\[[^\]]+\]\s*(#.*)?$/.test(l)) inSec = l.replace(/#.*$/, '').trim() === `[${section}]`
    else if (inSec && new RegExp(`^\\s*${esc(key)}\\s*=`).test(l)) return i + 1
  }
  return 0
}
function tomlStrings(text, section, key) {
  const out = []
  let inSec = false
  let open = false
  text.split('\n').forEach((raw, i) => {
    // 문자열 밖의 `#` 부터 줄 끝까지가 주석이다.
    let l = ''
    for (let k = 0, q = null; k < raw.length; k++) {
      const c = raw[k]
      if (q) {
        if (c === '\\' && q === '"') {
          l += c + (raw[k + 1] ?? '')
          k++
        } else {
          if (c === q) q = null
          l += c
        }
      } else if (c === '#') break
      else {
        if (c === '"' || c === "'") q = c
        l += c
      }
    }
    if (!open && /^\s*\[/.test(l)) {
      inSec = l.trim() === `[${section}]`
      return
    }
    if (!inSec) return
    let rest = null
    if (open) rest = l
    else {
      const m = l.match(new RegExp(`^\\s*${esc(key)}\\s*=\\s*(.*)$`))
      if (m) {
        if (!m[1].startsWith('[')) throw new Fatal(`python/pyproject.toml:${i + 1}`, 'python', `${key} 가 배열이 아니다`)
        rest = m[1].slice(1)
        open = true
      }
    }
    if (rest === null) return
    for (const s of rest.matchAll(/"((?:[^"\\]|\\.)*)"|'([^']*)'/g)) out.push({ pattern: s[1] ?? s[2], line: i + 1 })
    if (/\]\s*$/.test(rest.replace(/"(?:[^"\\]|\\.)*"|'[^']*'/g, ''))) open = false
  })
  return out
}

// SSOT 결과 조립 — 파일 단위(패턴이 파일을 직접 가리킨다).
// `forced` 는 패턴과 무관하게 게이트가 통째로 안 재는 파일(파일 → 이유)이다 — jacoco.skip 모듈 ·
// vitest/phpunit `include` 밖. 그것도 omit 이므로 전개(`list`)에 든다.
const siteOf = (site, entries) => (site.includes(':') || !entries.length ? site : `${site}:${entries[0].line}`)
function fileSsot({ lang, site, label, entries, U, isOmitted, literal = null, res = null, subject = null, forced = new Map() }) {
  site = siteOf(site, entries)
  if (!entries.length) throw new Fatal(site, lang, 'omit 항목을 하나도 찾지 못했다 — 표기가 바뀌었으면 가드가 공허해진다')
  const set = new Set(U.filter((f) => forced.has(f) || isOmitted(f)))
  if (set.size === 0) throw new Fatal(site, lang, 'SSOT 가 제품 소스 0 개로 펼쳐진다 — 스킵이 아니라 실패다')
  const dead = res ? res.filter((r) => !U.some((f) => (r.test ? r.test(f) : r.re.test(subject(f))))).map((r) => r.pattern) : []
  return { site, label, entries, set, partial: [], dead, literal, forced }
}
// SSOT 결과 조립 — 클래스 단위. 파일의 클래스가 전부 빠지면 그 파일이 omit, 일부면 partial(FAIL).
function classify({ lang, site, label, entries, U, classesOf, isExcluded, res, forced = new Map() }) {
  site = siteOf(site, entries)
  if (!entries.length) throw new Fatal(site, lang, 'omit 항목을 하나도 찾지 못했다 — 표기가 바뀌었으면 가드가 공허해진다')
  const set = new Set()
  const partial = []
  const all = []
  for (const f of U) {
    if (forced.has(f)) {
      set.add(f)
      continue
    }
    const cs = classesOf(f)
    all.push(...cs)
    const hit = cs.filter(isExcluded)
    if (cs.length && hit.length === cs.length) set.add(f)
    else if (hit.length) partial.push({ file: f, detail: `빠짐 ${hit.join(', ')} · 남음 ${cs.filter((c) => !isExcluded(c)).join(', ')}` })
  }
  if (set.size === 0 && !partial.length) throw new Fatal(site, lang, 'SSOT 가 제품 소스 0 개로 펼쳐진다 — 스킵이 아니라 실패다')
  const dead = res.filter((r) => !all.some((c) => (r.test ? r.test(c) : r.re.test(c)))).map((r) => r.pattern)
  return { site, label, entries, set, partial, dead, forced }
}

// ── 사본 표 ────────────────────────────────────────────────────────────────────────────────
// 같은 문법의 정규식 사본. 여기에 없는 실행 자리에서 같은 명령이 나오면 「등록 안 된 사본」이다.
const REGEX_COPIES = {
  go: { kind: 'grepcover', files: ['harness/suites/go.sh', '.claude/rules/go.md'] },
  rust: { kind: 'llvmcov', files: ['harness/suites/rust.sh', '.claude/rules/rust.md'] },
}
// kotlin.md 는 목록을 전사하지 않고 패턴 하나를 **예로** 든다 — 그 예가 SSOT 에 실제로 있는지만 본다.
const MENTIONS = { kotlin: ['.claude/rules/kotlin.md'] }

// ── 실행 ────────────────────────────────────────────────────────────────────────────────────
const findings = []
const fail = (e) => void findings.push({ kind: 'FAIL', site: e.site, lang: e.lang, msg: e.message })
const guard = (fn) => {
  try {
    return fn()
  } catch (e) {
    if (e instanceof Fatal) return fail(e)
    throw e
  }
}
const U = {}
const S = {}
for (const id of LANG_IDS) {
  guard(() => {
    U[id] = SSOT[id].universe()
    if (!U[id].length) throw new Fatal(`${SSOT[id].dir}/`, id, '제품 소스가 0 개다 — 언어 디렉터리 규칙이 깨졌다')
  })
  if (U[id]) guard(() => (S[id] = SSOT[id].ssot(U[id])))
  if (S[id]) for (const p of S[id].partial) fail(new Fatal(S[id].site, id, `${p.file} 이(가) 부분만 빠진다(${p.detail}) — 파일 글롭 사본으로 표현할 수 없다`))
}

if (cmd === 'list') {
  if (onlyLang && !SSOT[onlyLang]) usage(`모르는 언어: ${onlyLang} (${LANG_IDS.join(' · ')})`)
  if (asJson) {
    // ⚠️ FAIL 인 언어는 `langs` 에 **없다**(전개가 없으므로) — 소비자는 그 부재와 `findings` 를 함께 봐야 한다.
    const langs = {}
    for (const id of LANG_IDS) {
      if ((onlyLang && id !== onlyLang) || !S[id]) continue
      const s = S[id]
      langs[id] = { dir: SSOT[id].dir, site: s.site, label: s.label, universe: U[id].length, files: sortU(s.set), forced: Object.fromEntries([...s.forced].sort()), partial: s.partial, dead: s.dead }
    }
    const found = findings.filter((f) => !onlyLang || f.lang === onlyLang).map(({ site, lang, msg }) => ({ site, lang, msg }))
    console.log(JSON.stringify({ langs, findings: found }, null, 2))
    process.exit(findings.length ? 2 : 0)
  }
  for (const id of LANG_IDS) {
    if (onlyLang && id !== onlyLang) continue
    const s = S[id]
    if (!s) continue
    console.log(`[${id}] SSOT ${s.site} (${s.label}) → ${s.set.size} / ${U[id].length} files`)
    for (const f of sortU(s.set)) console.log(`  ${f}${s.forced.has(f) ? `  (${s.forced.get(f)})` : ''}`)
    for (const p of s.partial) console.log(`  (partial) ${p.file} — ${p.detail}`)
    if (s.dead.length) console.log(`  · 제품 소스에 걸리지 않는 항목: ${s.dead.join(' · ')}`)
  }
  for (const f of findings) if (!onlyLang || f.lang === onlyLang) console.error(`FAIL ${f.site} [${f.lang ?? '-'}] ${f.msg}`)
  process.exit(findings.length ? 2 : 0)
}

const drift = (site, lang, msg) => findings.push({ kind: 'DRIFT', site, lang, msg })
const setDiff = (actual, expected) => ({
  extra: sortU([...actual].filter((f) => !expected.has(f))),
  missing: sortU([...expected].filter((f) => !actual.has(f))),
})
const fmtDiff = ({ extra, missing }) =>
  [extra.length ? `extra: ${extra.join(', ')}` : '', missing.length ? `missing: ${missing.join(', ')}` : ''].filter(Boolean).join(' | ')

// (1) 같은 문법의 정규식 사본 — 인용을 벗긴 값을 문자 그대로.
for (const [id, { kind, files }] of Object.entries(REGEX_COPIES)) {
  const s = S[id]
  if (!s) continue
  for (const f of files)
    guard(() => {
      const hits = findRegexes(f, id, kind)
      if (!hits.length) throw new Fatal(f, id, `사본 자리에서 \`${KIND[kind].label}\` 를 찾지 못했다(주석은 세지 않는다) — 표기가 바뀌었으면 이 대조가 공허해진다`)
      // 실행되는 go 사본(하네스)은 사슬도 SSOT 와 같은 꼴이어야 한다 — 둘째 손잡이는 거기서도 집합을 바꾼다.
      // grep 이 둘 이상이면 아래 정규식 대조가 다른 값을 DRIFT 로 댄다 — 사슬은 하나일 때 본다.
      if (id === 'go' && !f.endsWith('.md') && hits.length === 1) goProfileChain(f, hits[0].line)
      for (const h of hits) {
        if (h.value === s.literal) continue
        let files = ''
        try {
          const re = new RegExp(h.value)
          const mod = id === 'go' ? read('go/go.mod', 'go').match(/^module\s+(\S+)/m)?.[1] : null
          const got = new Set(U[id].filter((u) => (id === 'go' ? re.test(`${mod}/${u.slice(3)}:1.1,1.2 1 1`) : re.test('/__root__/' + u))))
          const dd = setDiff(got, s.set)
          files = dd.extra.length || dd.missing.length ? ` — files ${fmtDiff(dd)}` : ' — same file set today'
        } catch {
          files = ' — (copy is not a valid JS regex)'
        }
        drift(`${f}:${h.line}`, id, `regex differs from SSOT ${s.site} — copy: ${h.value} · ssot: ${s.literal}${files}`)
      }
    })
}

// (2) 언급 — kotlin.md 가 예로 드는 Kover 패턴이 SSOT 에 실제로 있는가.
for (const [id, files] of Object.entries(MENTIONS)) {
  const s = S[id]
  if (!s) continue
  for (const f of files)
    guard(() => {
      read(f, id)
      for (const l of commandLines(f, id)) {
        if (!/^[A-Za-z_][\w.$]*\*$/.test(l.text) || !/[A-Z]/.test(l.text)) continue
        const known = s.entries.some((e) => e.pattern === l.text || e.pattern.endsWith('.' + l.text))
        if (!known) drift(`${f}:${l.line}`, id, `mentions Kover pattern \`${l.text}\` that SSOT ${s.site} does not contain (${s.entries.map((e) => e.pattern).join(', ')})`)
      }
    })
}

// (3) 등록 안 된 사본 — 워크플로 run 스크립트 · 추적된 모든 셸 · 모든 마크다운에서 같은 명령이 새로 나타났는가.
//     등록은 **종류별**이다 — 한 종류의 사본 자리라고 다른 종류의 새 사본까지 면제하면 안 된다
//     (Grok 레그 실측: llvm-cov 사본 자리에 넣은 `grep -vE … cover.out` 이 SILENT 였다).
//     스윕이 워크플로 + `harness/**.sh` 뿐이던 동안 `scripts/` 셸 · 안내 문서의 새 사본이 SILENT 였다(등록부
//     coverage-boundary-guard-residuals). 빼는 것은 이 가드들의 픽스처 트리와 이력(CHANGELOG — 옛 명령이 그대로 남는 자리)뿐이다.
const SWEEP_SKIP = /^(scripts\/test\/fixtures\/|changelog\.d\/|CHANGELOG\.md$)/
guard(() => {
  const registered = {
    grepcover: new Set(['.github/workflows/go-ci.yml', ...REGEX_COPIES.go.files]),
    llvmcov: new Set(['.github/workflows/rust-ci.yml', ...REGEX_COPIES.rust.files]),
  }
  // `.github/**` 의 YAML 전부(복합 액션 `action.yml` 의 `run:` 도 실행된다 — Grok 레그) · 셸 류 · 마크다운 · make · Dockerfile.
  const runnable = (f) => /\.(sh|bash|zsh|md|mk|ps1|cmd|bat)$/.test(f) || /(^|\/)(GNUmakefile|makefile|Dockerfile[^/]*)$/i.test(f)
  const sweep = FILES.filter((f) => (/^\.github\/.+\.ya?ml$/.test(f) || runnable(f)) && !SWEEP_SKIP.test(f))
  if (sweep.length < 5) throw new Fatal('.github/workflows/', null, `훑을 실행 자리를 ${sweep.length} 개만 찾았다 — 스윕이 깨졌다`)
  for (const f of sweep) {
    for (const kind of Object.keys(KIND)) {
      if (registered[kind].has(f)) continue
      for (const h of guard(() => findRegexes(f, null, kind, { loose: false, sweep: true })) ?? [])
        drift(`${f}:${h.line}`, kind === 'llvmcov' ? 'rust' : 'go', `unregistered copy of \`${KIND[kind].label}\` (value: ${h.value}) — register it in REGEX_COPIES of scripts/coverage-boundary.mjs`)
    }
  }
})

// (4) 게이트 명령줄 — 설정 파일 밖에서 게이트를 끄거나 재는 집합을 바꾸는 손잡이(등록부 coverage-gate-cli-overrides).
//     위 SSOT 는 설정 파일이라, 게이트 명령 · 그 잡의 환경이 그것을 덮으면 설정은 그대로인데 게이트가 꺼진다(실측:
//     ci.yml 게이트에 `-Djacoco.skip=true` 를 붙여도 이 가드 rc 0 이었다). 언어마다 게이트 명령을 찾고(0 개면 FAIL — 공허),
//     그 명령의 덮어쓰기 · 그 잡과 워크플로 머리에 나오는 환경 손잡이 이름 · 명령줄을 대신하는 설정 파일을 FAIL 로 낸다.
//     이름 대조는 잡 전체(주석 밖)다 — 단계 `env:` · 인라인 `X=… cmd` · `export` · `$GITHUB_ENV` 쓰기가 다 그 잡 안이다.
//     go · rust 는 게이트 명령 자체가 SSOT 라(위 (1) · 사슬) 여기서는 그 밖의 손잡이만 본다.
const stripYamlLine = (s) => {
  let q = null
  for (let i = 0; i < s.length; i++) {
    const c = s[i]
    if (q) {
      if (c === '\\' && q === '"') i++
      else if (c === q) q = null
    } else if (c === "'" || c === '"') q = c
    else if (c === '#' && (i === 0 || /\s/.test(s[i - 1]))) return s.slice(0, i)
  }
  return s
}
// 워크플로 → { top: 잡 밖 줄, jobs: [{ name, lines, steps: [{ line, run }] }] } — 들여쓰기만으로 나눈다.
function workflowJobs(rel, lang) {
  const L = read(rel, lang).split('\n')
  const ind = (s) => s.match(/^ */)[0].length
  const code = (i) => stripYamlLine(L[i]).trimEnd()
  const jobsAt = L.findIndex((_, i) => /^jobs\s*:$/.test(code(i)))
  if (jobsAt < 0) throw new Fatal(rel, lang, '`jobs:` 를 찾지 못했다 — 게이트 단계를 읽을 수 없다')
  const top = L.slice(0, jobsAt).map((t, i) => ({ line: i + 1, text: code(i) }))
  const jobs = []
  for (let i = jobsAt + 1; i < L.length; i++) {
    const h = code(i).match(/^ {2}([\w-]+)\s*:$/)
    if (!h) continue
    let end = i + 1
    while (end < L.length && (code(end).trim() === '' || ind(L[end]) > 2)) end++
    const lines = []
    for (let k = i; k < end; k++) lines.push({ line: k + 1, text: code(k) })
    const steps = []
    const at = lines.findIndex((l) => /^\s+steps\s*:$/.test(l.text))
    if (at >= 0) {
      const first = lines.slice(at + 1).find((l) => l.text.trim() !== '')
      const si = first ? ind(first.text) : -1
      const starts = lines.map((l, k) => (k > at && ind(l.text) === si && /^\s*-\s/.test(l.text) ? k : -1)).filter((k) => k >= 0)
      starts.forEach((s, n) => {
        const body = lines.slice(s, starts[n + 1] ?? lines.length)
        for (let k = 0; k < body.length; k++) {
          const m = body[k].text.match(/^(\s*)(?:-\s+)?run\s*:\s*(.*)$/)
          if (!m) continue
          const keyCol = body[k].text.indexOf('run')
          // 블록 스칼라는 원문 줄로 읽는다(셸 `#` 주석은 셸 낱말 나누기가 걷는다).
          const rawOf = (x) => L[x.line - 1]
          if (/^[|>][-+0-9]*$/.test(m[2].trim())) {
            const blk = []
            for (let j = k + 1; j < body.length; j++) {
              if (body[j].text.trim() === '' && rawOf(body[j]).trim() === '') continue
              if (ind(rawOf(body[j])) <= keyCol) break
              blk.push(rawOf(body[j]).trim())
            }
            steps.push({ line: body[k].line, run: blk.join(m[2].trim().startsWith('>') ? ' ' : '\n') })
          } else {
            // plain · 따옴표 스칼라도 더 들여쓴 다음 줄로 이어진다(YAML 접기 — 공백 하나로 잇는다). 첫 줄만 읽던 동안 이어지는
            // 줄의 덮어쓰기가 안 보였다(Grok 레그).
            const more = []
            for (let j = k + 1; j < body.length && body[j].text.trim() !== '' && ind(body[j].text) > keyCol; j++) more.push(body[j].text.trim())
            steps.push({ line: body[k].line, run: [m[2], ...more].join(' '), quotedYaml: /^["']/.test(m[2]) })
          }
        }
      })
    }
    jobs.push({ name: h[1], lines, steps })
    i = end - 1
  }
  return { top, jobs }
}
// 실행 문자열 → 단순 명령(낱말 배열)들. 줄 이음(`\`)을 잇고 연산자에서 끊는다.
// GitHub 이 셸보다 먼저 글자로 갈아 끼우는 `${{ }}` 중 값이 이 저장소의 것인 식만 낱말 하나로 둔다(`matrix.*` 값은 아래에서
// 따로 본다). 나머지 식은 그대로 남아 게이트 명령에서 FAIL 이다 — 따옴표도 그 값을 막지 못한다(글자 치환이라).
const SAFE_GH = /\$\{\{\s*(runner\.temp|matrix\.[\w-]+|github\.(run_id|run_attempt|job|workspace)|strategy\.job-index)\s*\}\}/g
function simpleCommands(run) {
  const out = []
  for (const line of run.replace(SAFE_GH, 'GH_EXPR').replace(/\\\r?\n/g, ' ').split('\n')) {
    let cur = []
    for (const x of lexWords(line)) {
      if (x.op) {
        if (cur.length) out.push(cur)
        cur = []
      } else cur.push(x)
    }
    if (cur.length) out.push(cur)
  }
  return out
}
// 게이트 명령의 전개 낱말 — 거부 목록은 글자만 본다. 허용은 따옴표 안 전개가 (a) 글자 옵션에 붙은 값(`--out=…`)이거나
// (b) 값을 받는 글자 옵션 바로 뒤의 값일 때뿐이다. 따옴표 밖 전개는 셸이 낱말을 다시 나눠 옵션을 늘린다(Grok 레그).
const VALUE_OPTS = new Set(['-f', '--file', '--framework', '--results-directory', '--logger', '--settings', '-s', '--log-junit', '--coverage-clover', '--out', '--junitxml'])
function checkExpansions(wo, site, id) {
  wo.forEach((x, i) => {
    if (/\$\{\{|\}\}/.test(x.w)) throw new Fatal(site, id, `게이트 명령에 모르는 식 \`${x.w}\` 가 있다 — GitHub 이 글자로 갈아 끼워 옵션을 늘릴 수 있다`)
    // bash 의 `$'…'` · `$"…"` 는 `$` 를 지우고 안쪽을 옵션으로 낸다 — 이 셸 모델은 그 인용을 벗기지 않는다(Grok 레그).
    if (x.ansi) throw new Fatal(site, id, `게이트 명령의 낱말 \`${x.w}\` 에 글자 \`$\` 가 있다 — \`$'…'\` 같은 인용은 이 가드가 벗기지 않는다`)
    if (!x.exp) return
    const glued = x.w.match(/^--?[A-Za-z][\w.-]*[=:]/)
    const ok = !x.bare && ((glued && x.w.indexOf('$') > glued[0].length - 1) || (i > 0 && !wo[i - 1].exp && VALUE_OPTS.has(wo[i - 1].w)))
    if (!ok) throw new Fatal(site, id, `게이트 명령의 셸 전개 \`${x.w}\` 는 ${x.bare ? '따옴표 밖이라 낱말이 다시 나뉜다' : '옵션 값이 아니다'} — 그 값이 덮어쓰기일 수 있다`)
  })
}
// 값을 따로 받는 짧은 옵션은 붙인 꼴로도 낸다(`-D jacoco.skip=true` → `-Djacoco.skip=true`).
const joinedTokens = (ws) => ws.flatMap((w, i) => (/^-[DPIpdocsx]$/.test(w) && ws[i + 1] !== undefined ? [w, w + ws[i + 1]] : [w]))
// 실행 파일 확장자(`dotnet.exe` · `mvnw.cmd`)도 같은 도구다 — 안 벗기면 그 꼴의 두 번째 게이트가 안 보인다(Grok 레그).
const baseName = (w) => w.split(/[\\/]/).pop().replace(/\.(exe|cmd|bat|ps1)$/i, '')
const GATES = {
  java: {
    wf: '.github/workflows/ci.yml',
    tool: (ws) => ws.findIndex((w) => /^mvnw?(\.cmd)?$/.test(baseName(w))),
    // check 골은 verify 단계에 걸린다 — 그 단계에 이르면서 테스트를 도는 실행이 게이트다. release-bundle 의 `-Prelease deploy
    // -DskipTests … -Djacoco.skip=true` 는 게이트가 아니다(처음 판은 그것을 게이트로 읽었다 — Grok 레그). 게이트에 skip 을
    // 붙이면 게이트가 0 개가 되어 아래 공허 FAIL 로 드러난다.
    isGate: (a) => a.some((w) => /^(verify|install|deploy)$/.test(w)) && !joinedTokens(a).some((w) => /^-D(skipTests|maven\.test\.skip)(=true)?$/.test(w)),
    // `-Dtest=… -Dsurefire.failIfNoSpecifiedTests=false` 는 테스트 0 → exec 파일 없음 → check 가 「건너뜀」으로 초록이다.
    deny: [/^-Djacoco\./, /^-D(skipTests|maven\.test\.skip|test=|it\.test=|surefire\.|failsafe\.)/, /^(-pl|--projects|-rf|--resume-from|-P|--activate-profiles|-N|--non-recursive|--define)(=|$)/, /^-P./],
    env: /^(MAVEN_OPTS|MAVEN_ARGS|JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|_JAVA_OPTIONS)$/,
    files: ['java/.mvn/maven.config', 'java/.mvn/jvm.config', '.mvn/maven.config', '.mvn/jvm.config'],
  },
  kotlin: {
    wf: '.github/workflows/kotlin-ci.yml',
    tool: (ws) => ws.findIndex((w) => /^gradlew?(\.bat)?$/.test(baseName(w))),
    isGate: (a) => a.some((w) => /(^|:)(koverVerify|check|build)$/.test(w)),
    deny: [/^(-x|--exclude-task)(=|$)/, /^-x./, /^-[PD].*kover/i, /^(-I|--init-script|-m|--dry-run|--project-prop|--system-prop)(=|$)/, /^-I./],
    env: /^(GRADLE_OPTS|ORG_GRADLE_PROJECT_\w+|JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|_JAVA_OPTIONS)$/,
  },
  python: {
    wf: '.github/workflows/python-ci.yml',
    tool: (ws) => ws.findIndex((w, i) => /^py\.?test$/.test(baseName(w)) || (w === 'pytest' && ws[i - 1] === '-m')),
    isGate: (a) => a.some((w) => /^--cov(=|$)/.test(w)),
    deny: [/^--no-cov$/, /^--cov-(config|fail-under|reset)/, /^-pno:(pytest_)?cov$/, /^(-o|--override-ini|-c|--config-file|--rootdir)(=|$)/, /^-[oc]./],
    env: /^(PYTEST_ADDOPTS|PYTEST_PLUGINS|PYTEST_DISABLE_PLUGIN_AUTOLOAD|COVERAGE_\w+|COV_CORE_\w+)$/,
    files: ['python/pytest.ini', 'python/.pytest.ini', 'python/pytest.toml', 'python/.pytest.toml'],
  },
  node: {
    wf: '.github/workflows/node-ci.yml',
    tool: (ws) => ws.findIndex((w) => w === 'npm' || baseName(w) === 'vitest'),
    isGate: (a) => a[0] === 'vitest' && a.some((w) => /^--coverage/.test(w)),
    deny: [/^--coverage[.=]/, /^--no-coverage/, /^(-c|--config|-r|--root|--dir)(=|$)/],
  },
  dotnet: {
    wf: '.github/workflows/dotnet-ci.yml',
    tool: (ws) => ws.findIndex((w, i) => baseName(w) === 'dotnet' && ws[i + 1] === 'test'),
    isGate: (a) => a.some((w) => /^--collect/.test(w)),
    // 맨 `--` 뒤는 runsettings 덮어쓰기(`DataCollectionRunSettings.…Exclude=…`)다.
    deny: [/^--$/, /^[-/]p(roperty)?:/i, /^--property/],
  },
  php: {
    wf: '.github/workflows/php-ci.yml',
    tool: (ws) => ws.findIndex((w) => baseName(w) === 'phpunit'),
    isGate: (a) => a.some((w) => /^--coverage-/.test(w)),
    deny: [/^--no-coverage$/, /^--coverage-filter/, /^(-c|--configuration|--no-configuration)(=|$)/, /^-c./, /^-d(pcov|xdebug)\./],
    env: /^(PHPRC|PHP_INI_SCAN_DIR|XDEBUG_MODE|XDEBUG_CONFIG)$/,
  },
  ruby: {
    wf: '.github/workflows/ruby-ci.yml',
    tool: (ws) => ws.findIndex((w) => baseName(w) === 'rspec'),
    isGate: () => true,
    deny: [],
    env: /^(RUBYOPT|SPEC_OPTS)$/, // + spec_helper 가 읽는 ENV 이름(아래) — RUN_INTEGRATION 은 게이트를 끈다
  },
  rust: {
    wf: '.github/workflows/rust-ci.yml',
    tool: (ws) => ws.findIndex((w, i) => w === 'llvm-cov' && baseName(ws[i - 1] ?? '') === 'cargo'),
    isGate: (a) => a.some((w) => /^--fail-under/.test(w)),
    deny: [/^--exclude/, /^(-p|--package)(=|$)/, /^-p./],
    env: /^(CARGO_LLVM_COV\w*|LLVM_PROFILE_FILE)$/,
  },
  go: { wf: '.github/workflows/go-ci.yml', env: /^GOFLAGS$/ },
}
const GATE_FOUND = {}
for (const [id, G] of Object.entries(GATES)) {
  if (!S[id]) continue
  guard(() => {
    for (const f of G.files ?? []) if (TRACKED.has(f)) throw new Fatal(f, id, '게이트 명령줄을 대신하는 설정 파일이 있다 — 이 가드는 그 안의 덮어쓰기를 읽지 않는다')
    const wf = workflowJobs(G.wf, id)
    let envRe = G.env
    if (id === 'ruby') {
      // spec_helper 가 읽는 ENV 이름이 게이트 스위치다(`minimum_coverage … unless ENV["RUN_INTEGRATION"]`). 모르는 읽기 꼴
      // (`ENV.to_h` · 변수 키 …)이 하나라도 있으면 이름 목록이 모자랄 수 있다 → FAIL.
      // 주석은 위 ruby SSOT 와 같은 근사로 벗긴다(줄머리 또는 공백 뒤의 `#` 부터).
      const helper = read('ruby/spec/spec_helper.rb', 'ruby')
        .split('\n')
        .map((l) => l.replace(/(^|\s)#.*$/, ''))
        .join('\n')
      const names = [...helper.matchAll(/\bENV(?:\[|\.fetch\(|\.key\?\()\s*["']([^"'\\]+)["']\s*[\],)]/g)].map((m) => m[1])
      const uses = (helper.match(/\bENV\b/g) ?? []).length
      if (uses !== names.length) throw new Fatal('ruby/spec/spec_helper.rb', 'ruby', `ENV 를 ${uses} 번 쓰는데 이름을 읽은 것은 ${names.length} 개다 — \`ENV["X"]\` · \`ENV.fetch("X")\` · \`ENV.key?("X")\` 밖의 꼴은 이 가드가 모른다`)
      envRe = new RegExp(`^(RUBYOPT|SPEC_OPTS${names.map((n) => '|' + esc(n)).join('')})$`)
    }
    const gateJobs = []
    let found = 0
    if (G.tool) {
      for (const job of wf.jobs)
        for (const st of job.steps)
          for (const cmdWords of simpleCommands(st.run)) {
            const ws = cmdWords.map((x) => x.w)
            const at = G.tool(ws)
            if (at < 0) continue
            let args = ws.slice(at + 1)
            let argObjs = cmdWords.slice(at + 1)
            let site = `${G.wf}:${st.line}`
            if (id === 'node') {
              if (ws[at] === 'npm') {
                // `npm test`(`t` · `tst`)는 run 없이 scripts.test 를 돈다(Grok 레그). 그 밖의 하위 명령이 vitest 를 부르면
                // (`npm exec vitest`) 이 가드가 모르는 꼴이다.
                if (/^(t|tst|test)$/.test(args[0] ?? '')) args = ['run', 'test', ...args.slice(1)], argObjs = [{ w: 'run' }, { w: 'test' }, ...argObjs.slice(1)]
                if (!/^run(-script)?$/.test(args[0] ?? '')) {
                  if (args.some((w) => baseName(w) === 'vitest')) throw new Fatal(site, id, `npm ${args[0]} 이 vitest 를 부른다 — 이 가드는 \`npm run <스크립트>\` · \`npm test\` 만 읽는다`)
                  continue
                }
                const name = args[1]
                let pkg
                try {
                  pkg = JSON.parse(read('node/package.json', 'node'))
                } catch (e) {
                  if (e instanceof Fatal) throw e
                  throw new Fatal('node/package.json', id, `node/package.json 을 JSON 으로 읽지 못했다 — ${e.message}`)
                }
                if (pkg === null || typeof pkg !== 'object' || Array.isArray(pkg)) throw new Fatal('node/package.json', id, 'node/package.json 이 객체가 아니다')
                const script = pkg.scripts?.[name]
                if (typeof script !== 'string') throw new Fatal(site, id, `npm 스크립트 \`${name}\` 가 node/package.json 에 없다`)
                // 스크립트가 다시 나뉘면(`a && b`) 첫 명령만 vitest 로 읽는다 — 그 밖은 이 가드가 모르는 모양이다.
                const sw = lexWords(script)
                if (sw.some((x) => x.op)) throw new Fatal(`node/package.json scripts.${name}`, id, '게이트 스크립트에 셸 연산자가 있다 — 이 가드는 명령 하나만 읽는다')
                // vitest 를 감싸는 스크립트(`yarn vitest …`)는 게이트로 못 읽는다 — 건너뛰면 다른 vitest 실행이 게이트 수를
                // 채우고 진짜 게이트의 덮어쓰기는 안 보인다(Grok 레그).
                if (baseName(sw[0]?.w ?? '') !== 'vitest' && sw.some((x) => baseName(x.w ?? '') === 'vitest'))
                  throw new Fatal(`node/package.json scripts.${name}`, id, 'npm 스크립트가 vitest 를 감싼다 — 이 가드는 `vitest …` 로 시작하는 스크립트만 게이트로 읽는다')
                const dd = args.indexOf('--')
                argObjs = [...sw, ...(dd >= 0 ? argObjs.slice(dd + 1) : [])]
                args = argObjs.map((x) => x.w)
                site = `${site} (node/package.json scripts.${name})`
              } else {
                args = ['vitest', ...args]
                argObjs = [{ w: 'vitest' }, ...argObjs]
              }
            }
            if (!G.isGate(args)) continue
            if (st.quotedYaml) throw new Fatal(site, id, 'YAML 따옴표 스칼라 안의 게이트 명령이다 — 이 가드는 그 이스케이프를 벗기지 않는다')
            found++
            if (!gateJobs.includes(job)) gateJobs.push(job)
            checkExpansions([...cmdWords.slice(0, at), ...argObjs], site, id)
            const raw = [...ws.slice(0, at), ...args]
            const toks = joinedTokens(raw)
            for (const t of toks) for (const re of G.deny) if (re.test(t)) throw new Fatal(site, id, `게이트 명령에 덮어쓰기 \`${t}\` 가 있다 — 설정 파일의 SSOT 를 명령줄이 덮는다`)
            // `check`·`build` 가 게이트인 것은 빌드 스크립트가 `check` 를 `koverVerify` 에 매달 때뿐이다(Gradle 기본이 아니다).
            // 그 배선을 안 보면 배선을 지우고 명령줄에서 koverVerify 를 빼도 통과한다(Grok 레그). 주석만 걷고(문자열은 둔다) 찾는다.
            if (id === 'kotlin' && !args.some((w) => /(^|:)koverVerify$/.test(w))) {
              const kts = read('kotlin/build.gradle.kts', 'kotlin').replace(/\/\*[\s\S]*?\*\//g, '').split('\n').filter((l) => !/^\s*\/\//.test(l)).join('\n')
              if (!/tasks\.named\(\s*"check"\s*\)\s*\{\s*dependsOn\(\s*"koverVerify"\s*\)\s*\}/.test(kts))
                throw new Fatal(site, id, '게이트 명령에 koverVerify 가 없고 kotlin/build.gradle.kts 에 `tasks.named("check") { dependsOn("koverVerify") }` 도 없다')
            }
            if (id === 'node' && args.filter((w) => w === '--coverage').length !== 1) throw new Fatal(site, id, 'vitest 게이트에 맨 `--coverage` 가 정확히 하나여야 한다')
            if (id === 'dotnet') {
              const sets = raw.flatMap((w, i) => (/^(--settings|-s)$/.test(w) ? [raw[i + 1]] : /^--settings[:=]/.test(w) ? [w.slice(11)] : []))
              if (sets.length !== 1 || sets[0] !== 'dotnet/coverlet.runsettings') throw new Fatal(site, id, `게이트는 \`--settings dotnet/coverlet.runsettings\` 하나를 읽어야 한다(찾음: ${sets.join(', ') || '없음'})`)
            }
            if (id === 'python') {
              const addopts = pytestAddopts()
              for (const t of joinedTokens(addopts.words)) for (const re of G.deny) if (re.test(t)) throw new Fatal(addopts.site, id, `pytest addopts 에 덮어쓰기 \`${t}\` 가 있다`)
              const covs = joinedTokens([...args, ...addopts.words]).flatMap((w, i, a) => (w === '--cov' ? [a[i + 1] ?? ''] : w.startsWith('--cov=') ? [w.slice(6)] : []))
              if (covs.length !== 1 || covs[0] !== 'keycloak_sdk') throw new Fatal(site, id, `게이트의 \`--cov\` 는 keycloak_sdk 하나여야 한다(찾음: ${covs.join(', ') || '없음'}) — 그 값이 재는 집합의 뿌리다`)
            }
          }
      GATE_FOUND[id] = found
      if (!found) throw new Fatal(G.wf, id, '게이트 명령을 하나도 찾지 못했다 — 모양이 바뀌었으면 이 대조가 공허해진다')
    } else gateJobs.push(...wf.jobs)
    // 매트릭스 값은 `${{ matrix.* }}` 로 게이트 명령에 글자 그대로 들어간다 — 옵션처럼 보이는 값(`-` 머리)은 FAIL.
    for (const j of gateJobs) {
      let mi = -1
      j.lines.forEach((l, k) => {
        const ind = l.text.match(/^ */)[0].length
        if (/\bmatrix\s*:/.test(l.text)) mi = ind
        else if (mi >= 0 && l.text.trim() !== '' && ind <= mi) mi = -1
        if (mi < 0 && !/\bmatrix\s*:/.test(l.text)) return
        const body = l.text.slice(l.text.search(/\bmatrix\s*:/) >= 0 ? l.text.search(/\bmatrix\s*:/) : 0)
        for (const tok of body.split(/[\s'"`,\[\]{}]+/)) if (/^-./.test(tok)) throw new Fatal(`${G.wf}:${l.line}`, id, `게이트 잡의 매트릭스 값 \`${tok}\` 가 옵션처럼 보인다 — \${{ matrix.* }} 로 게이트 명령에 들어갈 수 있다`)
      })
    }
    // 환경 손잡이 이름 — 게이트 잡 전체와 워크플로 머리(잡 밖)의 주석 밖 낱말.
    for (const l of [...wf.top, ...gateJobs.flatMap((j) => j.lines)])
      for (const w of l.text.match(/[A-Za-z_][A-Za-z0-9_]*/g) ?? [])
        if (envRe?.test(w)) throw new Fatal(`${G.wf}:${l.line}`, id, `게이트 잡에 환경 손잡이 \`${w}\` 가 나온다 — 게이트가 읽는 설정을 바깥에서 바꿀 수 있어 이 가드가 모델하지 않는다`)
    // setup-php 의 `ini-values` 는 php.ini 를 바꾼다(pcov.directory · pcov.exclude 가 재는 집합이다).
    // 블록 스칼라(`ini-values: |`)의 다음 줄들도 값이다(Grok 레그).
    if (id === 'php')
      for (const j of gateJobs) {
        let iv = -1
        for (const l of j.lines) {
          const ind = l.text.match(/^ */)[0].length
          if (/^\s*ini-values\s*:/.test(l.text)) iv = ind
          else if (iv >= 0 && l.text.trim() !== '' && ind <= iv) iv = -1
          if (iv >= 0 && /\b(pcov|xdebug)\./.test(l.text)) throw new Fatal(`${G.wf}:${l.line}`, id, 'setup-php ini-values 가 pcov/xdebug 를 설정한다 — 이 가드가 모델하지 않는다')
        }
      }
    if (id === 'kotlin' && TRACKED.has('kotlin/gradle.properties'))
      read('kotlin/gradle.properties', 'kotlin').split('\n').forEach((t, i) => {
        if (!/^\s*[#!]/.test(t) && /kover/i.test(t)) throw new Fatal(`kotlin/gradle.properties:${i + 1}`, id, 'gradle.properties 에 kover 속성이 있다 — 이 가드가 모델하지 않는다')
      })
  })
}
// pyproject 의 `[tool.pytest.ini_options] addopts` — 게이트 명령에 붙는 낱말(문자열 하나 또는 배열).
function pytestAddopts() {
  const site = 'python/pyproject.toml'
  const text = read(site, 'python')
  // pytest 9 는 네이티브 `[tool.pytest]` 표도 설정으로 읽는다 — 이 가드는 `ini_options` 만 펼친다.
  const nat = text.split('\n').findIndex((l) => /^\s*\[\s*tool\.pytest\s*\]\s*(#.*)?$/.test(l))
  if (nat >= 0) throw new Fatal(`${site}:${nat + 1}`, 'python', 'pyproject 에 [tool.pytest] 표가 있다 — pytest 9 가 읽는 설정인데 이 가드는 [tool.pytest.ini_options] 만 펼친다')
  const ln = tomlKeyLine(text, 'tool.pytest.ini_options', 'addopts')
  if (!ln) return { site, words: [] }
  const v = text.split('\n')[ln - 1].replace(/^[^=]*=\s*/, '')
  // 세 겹 따옴표는 아래 정규식이 앞 `""` 만 먹어 빈 문자열로 읽는다(Grok 레그) — 펼치지 않고 FAIL.
  if (/^("""|''')/.test(v)) throw new Fatal(`${site}:${ln}`, 'python', 'addopts 의 세 겹 따옴표 문자열은 이 가드가 펼치지 않는다 — 한 줄 문자열이나 배열로 쓴다')
  if (v.startsWith('[')) return { site: `${site}:${ln}`, words: tomlStrings(text, 'tool.pytest.ini_options', 'addopts').flatMap((s) => lexWords(s.pattern).map((x) => x.w ?? '')) }
  const m = v.match(/^"((?:[^"\\]|\\.)*)"|^'([^']*)'/)
  if (!m) throw new Fatal(`${site}:${ln}`, 'python', 'addopts 를 읽지 못했다(문자열 · 배열이 아니다)')
  return { site: `${site}:${ln}`, words: lexWords(m[1] ?? m[2]).map((x) => x.w ?? '') }
}

const order = { FAIL: 0, DRIFT: 1 }
findings.sort((a, b) => order[a.kind] - order[b.kind] || String(a.lang).localeCompare(String(b.lang)) || a.site.localeCompare(b.site))
for (const f of findings) console.log(`${f.kind} ${f.site} [${f.lang ?? '-'}] ${f.msg}`)
const nFail = findings.filter((f) => f.kind === 'FAIL').length
const nDrift = findings.length - nFail
const counts = LANG_IDS.map((id) => `${id} ${S[id] ? S[id].set.size : '?'}`).join(' · ')
console.log(`gate commands: ${Object.entries(GATE_FOUND).map(([k, v]) => `${k} ${v}`).join(" · ")}`)
if (!findings.length) console.log(`coverage-boundary: OK — 9 SSOT ↔ copies agree (omitted files: ${counts})`)
else console.log(`coverage-boundary: ${nDrift} drift · ${nFail} fail (omitted files: ${counts})`)
process.exit(nFail ? 2 : nDrift ? 1 : 0)
