#!/usr/bin/env node
// php-semver-checker 의 판정을 **소스로 반증**해 정밀도를 올린다.
//
// 왜 필요한가: 그 도구는 클래스에 `implements` 절이 하나 붙는 것만으로 손대지 않은 생성자를
// 「기본값이 바뀌었다」(V097)고, 대소문자를 바꾸지 않은 클래스명을 「대소문자가 바뀌었다」(V154)고
// 보고한다. 최소 A/B 로 확인했다 — `php-v1.0.0` 의 KeycloakConfig 에 `implements \JsonSerializable`
// **한 절만** 넣고 다른 문자는 하나도 건드리지 않은 트리가 그 둘을 그대로 낸다.
// 또 `final` 클래스에 public·protected 메서드를 더하는 것(V015·V016)은 상속이 불가능하므로 semver 상
// MINOR 인데 도구는 무조건 MAJOR 로 센다 — 도구의 docs/Ruleset.md 가 바로 그 둘을 V017·V018(MINOR)로
// 적어 두고 「미구현」으로 표시한 자리다. 매직 메서드(`__*`)는 그 예외로 남긴다(아래 (1)).
//
// ⚠️ **블랭킷 억제가 아니다.** 면제는 셋뿐이고 각각 **소스로 반증 가능한 술어**를 통과해야 한다 —
// 술어가 거짓이면(진짜로 바뀌었으면) 면제되지 않고 MAJOR 로 남는다. 그래서 이 스크립트는
// 도구의 눈을 가리는 것이 아니라 도구의 주장을 **대조**한다.
//
// 사용:
//   node scripts/check-php-api-compat.mjs --report <파일> --base <디렉터리> --new <디렉터리>
//
// 리포트를 인자로 받는 이유는 자가테스트가 PHP 툴체인 없이 돌 수 있게 하기 위해서다.

import { readFileSync, existsSync, readdirSync, statSync } from 'node:fs'
import { join, basename } from 'node:path'

const argv = process.argv.slice(2)
const flag = (name) => {
  const i = argv.indexOf(name)
  return i >= 0 && argv[i + 1] != null && !argv[i + 1].startsWith('--') ? argv[i + 1] : null
}
const reportPath = flag('--report')
const baseDir = flag('--base')
const newDir = flag('--new')

const die = (code, ...lines) => {
  console.error(`::error::${code}`)
  for (const l of lines) console.error(`  ${l}`)
  process.exit(1)
}

if (!reportPath || !baseDir || !newDir) {
  die('usage', '--report <파일> --base <디렉터리> --new <디렉터리> 가 모두 필요하다')
}
for (const [label, p] of [['--report', reportPath], ['--base', baseDir], ['--new', newDir]]) {
  if (!existsSync(p)) die('input-missing', `${label} 경로가 없다: ${p}`)
}

const report = readFileSync(reportPath, 'utf8')

// ── 공허성 하한 ──────────────────────────────────────────────────────────────
// 비교가 일어나지 않았는데 「변경 없음」으로 읽히는 것이 이 부류의 대표 실패다.
if (!/Suggested semantic versioning change:/.test(report)) {
  die('report-invalid', '판정 줄이 없다 — 비교가 일어나지 않았다', '리포트를 그대로 붙여 확인할 것')
}
const countPhp = (dir) => {
  let n = 0
  const walk = (d) => {
    for (const e of readdirSync(d)) {
      const p = join(d, e)
      if (statSync(p).isDirectory()) walk(p)
      else if (e.endsWith('.php')) n++
    }
  }
  walk(dir)
  return n
}
const baseCount = countPhp(baseDir)
const newCount = countPhp(newDir)
if (baseCount === 0 || newCount === 0) {
  die('empty-tree', `비교 대상이 비었다 — base ${baseCount}개 · new ${newCount}개`,
    '빈 트리 비교는 「전부 동일」로 조용히 통과한다')
}

// ── 리포트 표 파싱 ───────────────────────────────────────────────────────────
// | Level | Location | Target | Reason | Code |
const rows = []
for (const line of report.split(/\r?\n/)) {
  if (!line.trim().startsWith('|')) continue
  const cells = line.split('|').map((c) => c.trim())
  if (cells.length < 6) continue
  const [, level, location, target, reason, code] = cells
  if (level === 'Level' || /^[-+]+$/.test(level)) continue
  if (!/^(MAJOR|MINOR|PATCH)$/.test(level)) continue
  rows.push({ level, location, target, reason, code })
}

const majors = rows.filter((r) => r.level === 'MAJOR')
const declaredMajor = /Suggested semantic versioning change: MAJOR/.test(report)

// 판정 줄이 MAJOR 인데 MAJOR 행이 하나도 안 잡혔으면 파서가 어긋난 것이다 —
// 그 상태로 통과시키면 이 스크립트가 곧 게이트를 무력화한다.
if (declaredMajor && majors.length === 0) {
  die('parser-drift', '판정은 MAJOR 인데 MAJOR 행을 하나도 파싱하지 못했다',
    '표 서식이 바뀌었을 수 있다 — 파서를 고치기 전에는 통과시키지 않는다')
}

// ── 소스 조회 헬퍼 (결정적 스캐너 — 정규식으로 구조를 읽지 않는다) ──────────
const fileCache = new Map()
const readSrc = (dir, loc) => {
  // location 은 `<접두>/src/Token/TokenSet.php:87` 꼴이다. 접두는 실행 환경마다 다르므로
  // `src/` 이후만 취해 각 트리에 붙인다.
  const noLine = loc.replace(/:\d+$/, '').replace(/\\/g, '/')
  const idx = noLine.lastIndexOf('/src/')
  const rel = idx >= 0 ? noLine.slice(idx + 1) : `src/${basename(noLine)}`
  const p = join(dir, rel)
  const key = p
  if (fileCache.has(key)) return fileCache.get(key)
  const v = existsSync(p) ? readFileSync(p, 'utf8') : null
  fileCache.set(key, v)
  return v
}

/**
 * PHP 소스의 글자마다 종류를 붙인다 — `c` 코드 · `s` 문자열 리터럴(따옴표 포함) · `m` 주석(`//` · `#` · `/* *\/`).
 * `#[` 는 주석이 아니라 어트리뷰트(코드)다. 이것 없이 구조를 읽으면 주석·문자열 속의 `function x(` · `)` · `=` ·
 * `final class` 가 코드로 읽혀 면제 술어가 진짜 파괴를 축복한다(독립 레그 지적 넷, 고정 사례 `v097-*` 넷).
 * heredoc/nowdoc 은 다루지 않는다 — 시그니처·클래스 선언 자리에 오지 않는다.
 */
const lexKinds = (src) => {
  const k = new Array(src.length)
  let i = 0
  while (i < src.length) {
    const c = src[i]
    const d = src[i + 1]
    let end = i + 1
    let kind = 'c'
    if (c === '/' && d === '*') {
      const j = src.indexOf('*/', i + 2)
      end = j < 0 ? src.length : j + 2
      kind = 'm'
    } else if ((c === '/' && d === '/') || (c === '#' && d !== '[')) {
      const j = src.indexOf('\n', i)
      end = j < 0 ? src.length : j
      kind = 'm'
    } else if (c === "'" || c === '"') {
      let j = i + 1
      while (j < src.length && src[j] !== c) j += src[j] === '\\' ? 2 : 1
      end = Math.min(j + 1, src.length)
      kind = 's'
    }
    for (let p = i; p < end; p++) k[p] = kind
    i = end
  }
  return k
}
/** 코드만 남긴 사본 — 문자열·주석은 같은 길이의 공백(줄바꿈은 유지)이 된다. 위치를 찾는 데만 쓴다. */
const codeView = (src, kinds) =>
  Array.from(src, (ch, p) => (kinds[p] === 'c' || ch === '\n' ? ch : ' ')).join('')

/**
 * `function name(` 의 여는 괄호부터 짝이 맞는 닫는 괄호까지를 돌려준다. 주석·어트리뷰트와 문자열 밖 공백은 지운다.
 * ⚠️ 그 선언이 코드에 **정확히 하나**일 때만 읽는다 — 둘 이상이면 리포트가 어느 것을 말하는지 모르므로 null(fail-closed).
 */
const methodParams = (src, method) => {
  if (src == null) return null
  const kinds = lexKinds(src)
  const code = codeView(src, kinds)
  const hits = [...code.matchAll(new RegExp(`\\bfunction\\s+&?\\s*${method}\\s*\\(`, 'gi'))]
  if (hits.length !== 1) return null
  let i = hits[0].index + hits[0][0].length
  let depth = 1
  const start = i
  while (i < code.length && depth > 0) {
    if (code[i] === '(') depth++
    else if (code[i] === ')') depth--
    i++
  }
  if (depth !== 0) return null
  const end = i - 1
  // 어트리뷰트(#[\SensitiveParameter])는 기본값이 아니다 — 코드 사본에서 짝을 맞춰 그 구간을 뺀다.
  const drop = new Set()
  for (let p = start; p < end; p++) {
    if (code[p] !== '#' || code[p + 1] !== '[') continue
    let q = p + 1
    let dd = 0
    for (; q < end; q++) {
      if (code[q] === '[') dd++
      else if (code[q] === ']' && --dd === 0) break
    }
    for (let r = p; r <= q; r++) drop.add(r)
    p = q
  }
  let out = ''
  for (let p = start; p < end; p++) {
    if (drop.has(p) || kinds[p] === 'm') continue
    if (kinds[p] === 'c' && /\s/.test(src[p])) continue
    out += src[p]
  }
  return out
}

/** 코드에 `class <short>` 선언이 정확히 하나이고 그 수식어에 `final` 이 있는가. 주석·문자열 속 낱말은 세지 않는다. */
const isFinalClass = (src, short) => {
  if (src == null) return false
  const code = codeView(src, lexKinds(src))
  const decls = [...code.matchAll(new RegExp(`((?:\\b(?:final|readonly|abstract)\\s+)*)\\bclass\\s+${short}(?![\\w\\\\])`, 'g'))]
  return decls.length === 1 && /\bfinal\b/.test(decls[0][1])
}


// 파라미터를 **깊이 인지**로 쪼갠다 — 기본값 안의 콤마(`[1, 2]`·`f(a, b)`)에 속지 않는다.
// ⚠️ `methodParams` 가 공백을 이미 전부 제거하므로 원소 비교가 바이트 단위로 정확하다.
const splitParams = (list) => {
  if (list == null) return null
  if (list === '') return []
  const out = []
  let depth = 0
  let cur = ''
  let quote = null
  let esc = false
  for (const c of list) {
    if (quote) {
      cur += c
      if (esc) esc = false
      else if (c === '\\') esc = true
      else if (c === quote) quote = null
      continue
    }
    if (c === '"' || c === "'") {
      quote = c
      cur += c
      continue
    }
    if (c === '(' || c === '[' || c === '{') depth++
    else if (c === ')' || c === ']' || c === '}') depth--
    if (c === ',' && depth === 0) {
      out.push(cur)
      cur = ''
      continue
    }
    cur += c
  }
  if (cur !== '') out.push(cur)
  return out
}
const shortOf = (target) => {
  const cls = target.split('::')[0]
  return cls.split('\\').pop()
}

// ── 면제 술어 셋 ─────────────────────────────────────────────────────────────
/**
 * (3) 의 네 연언 — final 클래스 · 두 목록을 읽었다 · 기존 목록이 새 목록의 접두 · 늘어난 것은 전부 기본값이 있다.
 * 하나라도 거짓이거나 불확실하면 `{ ok: false, why }` 다(fail-closed). V010 과 V097 의 접두 면제가 같이 쓴다.
 */
function trailingOptionalOnly(short, method, oldSrc, newSrc) {
  const isFinal = isFinalClass(newSrc, short)
  const a = method ? splitParams(methodParams(oldSrc, method)) : null
  const b = method ? splitParams(methodParams(newSrc, method)) : null
  if (!isFinal) return { ok: false, why: `클래스 ${short} 가 final 이 아니다 — 하위 클래스의 오버라이드가 깨진다` }
  if (a == null || b == null) {
    return { ok: false, why: `${method}() 의 파라미터 목록을 읽지 못했다 — 불확실하면 MAJOR 로 둔다` }
  }
  if (b.length <= a.length) {
    return { ok: false, why: `${method}() 에서 늘어난 파라미터를 찾지 못했다(${a.length} → ${b.length})` }
  }
  if (!a.every((p, i) => p === b[i])) {
    return {
      ok: false,
      why: `${method}() 의 기존 파라미터가 새 목록의 접두가 아니다 — 중간 삽입이면 위치인자가 조용히 밀린다`,
    }
  }
  if (!b.slice(a.length).every((p) => p.includes('='))) {
    return { ok: false, why: `${method}() 에 추가된 파라미터에 기본값이 없다 — 기존 호출이 깨진다` }
  }
  return { ok: true, why: '' }
}

const exemptions = []
const remaining = []

for (const r of majors) {
  const short = shortOf(r.target)
  const newSrc = readSrc(newDir, r.location)
  const oldSrc = readSrc(baseDir, r.location)

  // (1) V015·V016 — final 클래스에 public·protected 메서드가 늘었다 = MINOR.
  //
  // 상속이 불가능하므로 하위 클래스의 같은 이름과 충돌할 수 없다. protected 는 바깥에 닿는 길이 하나 더
  // 있다 — PHP 는 protected 접근을 그 메서드를 **처음 선언한 클래스** 기준으로 판정해서, 같은 조상을
  // 상속한 형제 클래스는 조상이 선언한 메서드에 닿는다. 그래서 final 클래스에서 그 길로 닿는 것은
  // **재정의**뿐인데, 재정의된 메서드는 그 전에도 상속된 채 같은 길로 닿았다(시그니처 호환은 PHP 가 링크
  // 시점에 강제한다) — 호출 가능한 표면이 늘지 않는다. 조상이 선언하지 않은 새 protected 에는 형제가
  // 닿지 못한다(조상 **자신**의 코드는 닿지만 그것은 상류 코드지 소비자가 아니다).
  //
  // ⚠️ 매직 메서드(`__` 로 시작 — PHP 가 예약한 접두)는 final 이어도 면제하지 않는다. 위 논증은 이름
  // 충돌에 관한 것인데 매직 메서드는 엔진이 연산에 쓰는 자리라 덮이지 않는다 — protected __construct·
  // __clone·__destruct 를 더하면 바깥의 new·clone·소멸이 Error 가 되고(도구는 V016 으로 낸다), public
  // __construct 를 더하면 기존 `new` 호출이 깨진다(도구는 V015 로 낸다). 목록이 아니라 접두로 거른다 —
  // 매직 메서드 목록은 PHP 버전마다 늘었다.
  if ((r.code === 'V015' || r.code === 'V016') && /Method has been added/i.test(r.reason)) {
    const method = r.target.includes('::') ? r.target.split('::')[1] : ''
    if (method.startsWith('__')) {
      remaining.push({
        r,
        why: `${method}() 는 매직 메서드다 — 엔진이 연산(생성·복제·소멸…)에 쓰는 이름이라 final 이어도 기존 사용을 깰 수 있다`,
      })
      continue
    }
    if (isFinalClass(newSrc, short)) {
      exemptions.push({ r, why: `final class ${short} — 상속 불가라 메서드 추가가 충돌을 만들 수 없다 (MINOR)` })
      continue
    }
    remaining.push({ r, why: `클래스 ${short} 가 final 이 아니다 — 하위 클래스와 충돌할 수 있다` })
    continue
  }

  // ⚠️ V154(「클래스명 대소문자가 바뀌었다」)도 같은 `implements` 오탐으로 나오지만 **면제하지
  // 않는다** — 도구가 그것을 PATCH 로 내므로 이 게이트(MAJOR 만 본다)에 애초에 닿지 않는다.
  // 닿지 않는 면제를 넣으면 시험되지 않는 코드가 된다. 언젠가 도구가 그것을 MAJOR 로 올리면
  // 여기서 fail-closed 로 막히고 사람이 본다 — 그게 옳은 방향이다.

  // (2) V097 — 파라미터 기본값이 바뀌었다는 주장. 파라미터 목록이 같으면 거짓이다.
  // 기존 목록이 새 목록의 바이트 동일한 접두이고 늘어난 것이 (3) 의 후행 선택적 파라미터뿐이어도 거짓이다 — 도구는 배열
  // 기본값(`array $s = ['x']`)이 있는 목록에 무엇이든 더하면 V097 을 함께 낸다(실측 php-semver-checker, 고정 사례
  // `v097-array-*`). ⚠️ 그때는 (3) 의 연언을 **전부** 진다 — V010 행이 없는 리포트에서 진짜 파괴가 이리로 새지 않게.
  if (r.code === 'V097') {
    const method = r.target.includes('::') ? r.target.split('::')[1] : null
    if (method) {
      const a = methodParams(oldSrc, method)
      const b = methodParams(newSrc, method)
      if (a != null && b != null && a === b) {
        exemptions.push({ r, why: `${method}() 의 파라미터 목록이 바이트 동일하다 — 기본값은 바뀌지 않았다` })
        continue
      }
      const trailing = trailingOptionalOnly(short, method, oldSrc, newSrc)
      if (trailing.ok) {
        exemptions.push({
          r,
          why: `${method}() 의 기존 파라미터가 새 목록의 바이트 동일한 접두다 — 바뀐 기본값이 없고 늘어난 것은 후행 선택적 파라미터뿐이다 (MINOR)`,
        })
        continue
      }
      remaining.push({ r, why: `${method}() 의 파라미터 목록이 실제로 다르다 — ${trailing.why}` })
      continue
    }
  }

  // (3) V010 — final 클래스의 메서드에 **후행 선택적** 파라미터가 늘었다 = MINOR.
  //
  // ⚠️ 네 연언 **전부**를 통과해야 면제다. 하나라도 거짓이거나 **불확실하면 MAJOR 로 남긴다**
  // (fail-closed). 특히 「접두」 조건이 없으면 이 술어는 진짜 파괴를 축복한다 — 독립 레그가
  // 지목한 구멍이다. 1.0 이 (code, verifier, nonce=null) 인데 나중에
  // (code, verifier, redirectUri=null, nonce=null) 로 **중간 삽입**하면 둘 다 기본값이 있고
  // 클래스는 final 이라 「final + 추가분에 기본값」만 보면 통과한다. 그런데 기존 위치인자 호출은
  // nonce 를 redirectUri 로 넘기게 된다 — 하드 실패보다 나쁜 **조용한 동작 변경**이다.
  //
  // 도구가 이 구분을 구현하지 않는다: php-semver-checker 는 파라미터 추가를 선택/필수와 무관하게
  // MAJOR 로 내고, 상속이 없는 자유함수(V002)도 같다. PHP 의 실제 계약은 Symfony BC 규칙과 같다 —
  // 「기본값 있는 후행 인자 추가」는 파괴가 아니고, final 이면 오버라이드 경로조차 없다.
  if (r.code === 'V010' && /parameter added/i.test(r.reason)) {
    const method = r.target.includes('::') ? r.target.split('::')[1] : null
    const trailing = trailingOptionalOnly(short, method, oldSrc, newSrc)
    if (trailing.ok) {
      exemptions.push({
        r,
        why: `final class ${short} + ${method}() 에 후행 선택적 파라미터만 늘었다 — 기존 호출·오버라이드가 깨질 수 없다 (MINOR)`,
      })
    } else {
      remaining.push({ r, why: trailing.why })
    }
    continue
  }

  remaining.push({ r, why: '면제 술어에 해당하지 않는다' })
}

// ── 보고 ─────────────────────────────────────────────────────────────────────
console.log(`php API 호환성: base ${baseCount}개 · new ${newCount}개 · 표 ${rows.length}행 · MAJOR ${majors.length}행`)
if (exemptions.length > 0) {
  console.log(`면제 ${exemptions.length}건 — 각각 소스로 반증했다:`)
  for (const e of exemptions) console.log(`  - [${e.r.code}] ${e.r.target}\n      ${e.why}`)
}
if (remaining.length > 0) {
  console.error(`::error::직전 릴리스 대비 파괴적 변경이 ${remaining.length}건 남는다 — 1.0 은 major 없이 허용하지 않는다`)
  for (const x of remaining) {
    console.error(`  - [${x.r.code}] ${x.r.target} (${x.r.location})`)
    console.error(`      도구: ${x.r.reason}`)
    console.error(`      판정: ${x.why}`)
  }
  process.exit(1)
}
console.log('파괴적 변경 없음 — 남은 MAJOR 0건')
