#!/usr/bin/env node
// 아홉 SDK 의 **직접 런타임 의존** 라이선스가 Apache-2.0 라이브러리와 함께 배포될 수 있는가 (등록부 dependency-license-claims-unverified).
//
// 라이선스는 문서에 적지 않는다 — 레지스트리가 원천이다. 예전 CLAUDE.md 는 여섯 언어의 표 밑에 「전부 …(호환)」 을 적었고
// 검사는 0 건이었다. 2026-12-16 실측으로 둘이 거짓이었다(kotlin 표의 testcontainers · ktlint-gradle 은 MIT, ruby 표의
// bundler-audit 는 GPL-3.0-or-later). 그 문장들을 지우고 이 스크립트가 런타임 몫만 본다.
//
// 범위 — 소비자가 받는 것: 매니페스트의 런타임 직접 의존(test · dev · build · 플러그인 · 제약(constraints) 제외).
//   ⚠️ 전이 의존은 보지 않는다. deps.dev 의 해석 그래프는 우리 게시본 중 npm · pypi 만 답했다(cargo · nuget · go · maven 은
//   「dependencies not found」, 2026-12-16 실측) — 아홉에 같은 깊이를 못 주는 축을 일부만 재지 않는다.
//   go.mod 에는 dev 구분이 없다 — `// indirect` 가 아닌 require 는 전부 런타임으로 본다(testcontainers-go 포함, 보수적).
// 판: 매니페스트 핀 · 잠금 파일(npm · composer · cargo · bundler) · python 은 범위 안의 **모든** 안정판(잠금이 없어 소비자가
//   어느 판을 받을지 모른다).
// 라이선스: npm · composer 는 잠금 파일(오프라인), maven · go · nuget · pypi · cargo 는 deps.dev v3, rubygems 는 RubyGems API.
//   composer · rubygems 의 라이선스 **배열은 OR** 다(둘 다 다중 라이선스 = 선택). deps.dev 의 `licenses` 배열은 AND 로 읽는다(보수적).
// 판정: SPDX 식에서 OR 는 한 가지만, AND 는 전부 ALLOW 에 있어야 한다. 없는 라이선스 · 못 읽는 식은 실패다(건너뛰지 않는다).
//
// 날짜·상류로 빨개지는 검사라 required 에 두지 않는다 — 주간 security-audit.yml 이 돌고, 빨강은 nightly-alert 가 이슈로 연다.
// 자가테스트(test-dependency-licenses.sh)는 오프라인(LICENSE_DATA_DIR)으로 repo-hygiene 에서 돈다.
//
// 사용: node scripts/check-dependency-licenses.mjs [<루트>] [--parse-only]
//   --parse-only: 조회 없이 아홉 매니페스트에서 런타임 직접 의존을 읽고 언어마다 하한(MIN) 이상인지만 본다.
//   종료 0 전부 허용 · 1 허용 밖 · 못 읽는 매니페스트/식 · 하한 미달 · 2 조회 실패(「허용」이 아니다)
import { readFileSync, readdirSync, existsSync } from 'node:fs'
import { join } from 'node:path'

const argv = process.argv.slice(2)
const root = argv.find((a) => !a.startsWith('--')) ?? '.'
const parseOnly = argv.includes('--parse-only')
const dataDir = process.env.LICENSE_DATA_DIR // 자가테스트용: licenses.json · pypi-versions.json

// Apache-2.0 라이브러리의 **필수 런타임 의존**으로 둘 수 있는 것(ASF Category A). EPL-2.0 · Ruby 는 Category B 라 넣지 않는다 —
// net-http 의 ["Ruby","BSD-2-Clause"] 는 OR 로 BSD 를 고를 수 있어 통과한다. 늘리는 diff 가 사람 판정이다.
const ALLOW = new Set(['apache-2.0', 'mit', 'bsd-2-clause', 'bsd-3-clause', 'isc', '0bsd', 'unlicense'])
const ALLOW_EXCEPTIONS = new Set(['llvm-exception']) // SPDX `WITH` 예외 — 권한만 더하는 것으로 확인한 것
// 언어별 하한 — 파서가 깨져 0 건이 되면 「위반 없음」이 초록이 된다. 실측 2026-12-16 의 수에서 고른 바닥이다.
const MIN = { java: 5, kotlin: 6, python: 2, node: 3, go: 4, dotnet: 5, php: 6, rust: 8, ruby: 3 }
if (process.env.LICENSE_MIN) for (const k of Object.keys(MIN)) MIN[k] = Number(process.env.LICENSE_MIN) // 자가테스트의 작은 픽스처용

const read = (p) => readFileSync(join(root, p), 'utf8').replace(/\r\n/g, '\n')
const errors = []

// XML 주석을 걷는다 — 닫히지 않은 주석은 끝까지 주석이다(Maven 은 그런 pom 을 거부한다).
function stripXmlComments(s) {
  let out = ''
  let i = 0
  for (;;) {
    const open = s.indexOf('<!--', i)
    if (open < 0) return out + s.slice(i)
    out += s.slice(i, open)
    const close = s.indexOf('-->', open + 4)
    if (close < 0) return out
    i = close + 3
  }
}

// ---------- 매니페스트 → [{ lang, eco, name, versions[] }] ----------
function javaDeps() {
  const props = new Map()
  const poms = ['java/pom.xml', ...readdirSync(join(root, 'java'), { withFileTypes: true })
    .filter((d) => d.isDirectory() && existsSync(join(root, 'java', d.name, 'pom.xml')))
    .map((d) => `java/${d.name}/pom.xml`)]
  for (const p of poms) {
    const m = /<properties>([\s\S]*?)<\/properties>/.exec(stripXmlComments(read(p)))
    if (m) for (const x of m[1].matchAll(/<([\w.\-]+)>([^<>]+)<\/\1>/g)) props.set(x[1], x[2].trim())
  }
  const out = []
  for (const p of poms) {
    const body = stripXmlComments(read(p))
      .replace(/<dependencyManagement>[\s\S]*?<\/dependencyManagement>/g, '')
      .replace(/<build>[\s\S]*?<\/build>/g, '')
      .replace(/<profiles>[\s\S]*?<\/profiles>/g, '')
    for (const d of body.matchAll(/<dependency>([\s\S]*?)<\/dependency>/g)) {
      const t = d[1].replace(/<exclusions>[\s\S]*?<\/exclusions>/g, '')
      const f = (k) => new RegExp(`<${k}>([^<]+)</${k}>`).exec(t)?.[1].trim()
      const [g, a, scope] = [f('groupId'), f('artifactId'), f('scope') ?? 'compile']
      if (g === 'io.github.xzawed' || g === '${project.groupId}') continue
      if (!['compile', 'runtime'].includes(scope)) continue
      let v = f('version') ?? ''
      const ref = /^\$\{([\w.\-]+)\}$/.exec(v)
      if (ref) v = props.get(ref[1]) ?? ''
      if (!/^\d[\w.\-]*$/.test(v)) errors.push(`${p}: ${g}:${a} 의 판을 못 읽었다('${f('version')}')`)
      else out.push({ lang: 'java', eco: 'maven', name: `${g}:${a}`, versions: [v] })
    }
  }
  return out
}

function kotlinDeps() {
  const lines = read('kotlin/build.gradle.kts').split('\n')
  const out = []
  let depth = 0
  let inDeps = false
  let depsDepth = 0
  for (const raw of lines) {
    const line = raw.replace(/\/\/.*$/, '')
    if (!inDeps && depth === 0 && /^dependencies\s*\{/.test(line)) {
      inDeps = true
      depsDepth = 1
      depth += 1
      continue
    }
    const opens = (line.match(/\{/g) ?? []).length
    const closes = (line.match(/\}/g) ?? []).length
    if (inDeps && depth === depsDepth && /^\s*(api|implementation|runtimeOnly)\b/.test(line)) {
      // 한 줄 · 큰따옴표 · 리터럴 판만 읽는다. 여러 줄 · 변수 판 · 이름 붙은 인자는 조용히 빠지지 않고 실패한다.
      const m = /^\s*(api|implementation|runtimeOnly)\("([\w.\-]+:[\w.\-]+):([\w.\-]+)"\)\s*$/.exec(line)
      if (m) out.push({ lang: 'kotlin', eco: 'maven', name: m[2], versions: [m[3]] })
      else errors.push(`kotlin/build.gradle.kts: 못 읽는 런타임 선언 '${raw.trim()}' — implementation("g:a:판") 한 줄 꼴로 쓰거나 이 가드에 더한다`)
    }
    depth += opens - closes
    if (inDeps && depth < depsDepth) inDeps = false
  }
  return out
}

function pythonDeps() {
  const t = read('python/pyproject.toml')
  const proj = /^\[project\]\n([\s\S]*?)(?=^\[|(?![\s\S]))/m.exec(t)?.[1] ?? ''
  const arr = /^dependencies\s*=\s*\[([\s\S]*?)^\]/m.exec(proj)?.[1]
  if (arr === undefined) {
    errors.push('python/pyproject.toml: [project].dependencies 를 못 읽었다')
    return []
  }
  const out = []
  for (const s of arr.matchAll(/"([^"]+)"/g)) {
    const m = /^([A-Za-z0-9][\w.\-]*)(?:\[[^\]]*\])?\s*([^;]*)$/.exec(s[1].trim())
    if (!m) {
      errors.push(`python/pyproject.toml: '${s[1]}' 를 못 읽었다(환경 표지 · 다른 꼴은 이 가드에 더한다)`)
      continue
    }
    const range = m[2].replace(/\s+/g, '')
    try {
      inRange('0', range) // 조각 꼴만 본다 — 못 읽는 꼴(`~=` 등)은 조회 전에 실패한다
    } catch (e) {
      errors.push(`python/pyproject.toml: '${s[1]}' — ${e.message}(이 가드가 읽는 꼴: >= <= == < > !=)`)
      continue
    }
    out.push({ lang: 'python', eco: 'pypi', name: m[1].toLowerCase(), range })
  }
  return out
}

function nodeDeps() {
  const pkg = JSON.parse(read('node/package.json'))
  const lock = JSON.parse(read('node/package-lock.json'))
  return Object.keys(pkg.dependencies ?? {}).map((name) => {
    const e = lock.packages?.[`node_modules/${name}`]
    if (!e) errors.push(`node/package-lock.json: ${name} 이 없다`)
    return { lang: 'node', eco: 'npm', name, versions: [e?.version ?? '?'], lockLicense: e?.license }
  })
}

function goDeps() {
  const out = []
  const mod = read('go/go.mod')
  // replace 는 require 가 말한 모듈 대신 다른 모듈을 싣는다 — 읽지 않는 꼴이라 실패한다(지금 0 건).
  if (/^\s*replace\b/m.test(mod)) errors.push('go/go.mod: replace 지시가 있다 — 실린 모듈을 이 가드가 읽지 않는다(가드에 더하거나 지운다)')
  for (const m of mod.matchAll(/^\s*(?:require\s+)?([\w.\-]+\.[\w.\-]+\/[\w.\-/]+)\s+(v\S+)(.*)$/gm)) {
    if (/\/\/\s*indirect/.test(m[3])) continue
    out.push({ lang: 'go', eco: 'go', name: m[1], versions: [m[2]] })
  }
  return out
}

function dotnetDeps() {
  const out = []
  const dir = 'dotnet/src'
  for (const d of readdirSync(join(root, dir))) {
    for (const f of readdirSync(join(root, dir, d)).filter((x) => x.endsWith('.csproj'))) {
      for (const m of read(`${dir}/${d}/${f}`).matchAll(/<PackageReference\b([^>]*?)\/?>/g)) {
        if (/PrivateAssets="all"/i.test(m[1])) continue // 빌드 전용(SourceLink) — 소비자에게 안 간다
        const name = /Include="([^"]+)"/.exec(m[1])?.[1]
        const ver = /Version="([^"]+)"/.exec(m[1])?.[1]
        if (!name || !ver) errors.push(`${dir}/${d}/${f}: PackageReference 를 못 읽었다(${m[1].trim()})`)
        else out.push({ lang: 'dotnet', eco: 'nuget', name, versions: [ver] })
      }
    }
  }
  return out
}

function phpDeps() {
  const req = JSON.parse(read('php/composer.json')).require ?? {}
  const lock = JSON.parse(read('php/composer.lock')).packages ?? []
  return Object.keys(req)
    .filter((n) => n !== 'php' && !/^(ext|lib)-/.test(n))
    .map((name) => {
      const e = lock.find((p) => p.name === name)
      if (!e) errors.push(`php/composer.lock: ${name} 이 없다`)
      return { lang: 'php', eco: 'composer', name, versions: [e?.version ?? '?'], lockLicense: e?.license }
    })
}

// 런타임 표: [dependencies] · [target.<cfg>.dependencies] 와 그 표 꼴([dependencies.<이름>]). dev · build 는 아니다.
const CRATES_IO = 'registry+https://github.com/rust-lang/crates.io-index'
function rustDeps() {
  const names = []
  let mode = null // 'list' = 이름 = … 줄들 · 'table' = 한 의존의 키들 · null = 런타임 표 밖
  let open = 0 // 여러 줄 배열 · 인라인 표가 닫히기를 기다리는 깊이
  for (const raw of read('rust/Cargo.toml').split('\n')) {
    const line = raw.replace(/"(?:[^"\\]|\\.)*"|'[^']*'/g, '""').replace(/#.*$/, '').trim()
    if (open > 0) {
      open += (line.match(/[[{]/g) ?? []).length - (line.match(/[\]}]/g) ?? []).length
      continue
    }
    if (/^\[\[[^\]]+\]\]$/.test(line)) {
      mode = null // [[bin]] · [[test]] 따위 — 의존 표가 아니다
      continue
    }
    const h = /^\[([^\]]+)\]$/.exec(line)
    if (h) {
      const sect = raw.replace(/#.*$/, '').trim().slice(1, -1).trim()
      const t = /^(?:target\.(?:'[^']*'|"[^"]*"|[^.]+)\.)?dependencies(?:\.([A-Za-z0-9_\-]+))?$/.exec(sect)
      mode = t ? (t[1] ? 'table' : 'list') : null
      if (t?.[1]) names.push(t[1])
      continue
    }
    if (!line || mode !== 'list') {
      if (mode === 'table') open += (line.match(/[[{]/g) ?? []).length - (line.match(/[\]}]/g) ?? []).length
      continue
    }
    const m = /^([A-Za-z0-9_\-]+)\s*=/.exec(line)
    if (!m) {
      errors.push(`rust/Cargo.toml: 못 읽는 의존 줄 '${raw.trim()}' — 이름 = … 꼴로 쓰거나 이 가드에 더한다`)
      continue
    }
    names.push(m[1])
    open += (line.match(/[[{]/g) ?? []).length - (line.match(/[\]}]/g) ?? []).length
  }
  const lockPkgs = read('rust/Cargo.lock')
    .split(/^\[\[package\]\]$/m)
    .map((b) => ({ name: /^name = "([^"]+)"$/m.exec(b)?.[1], version: /^version = "([^"]+)"$/m.exec(b)?.[1], source: /^source = "([^"]+)"$/m.exec(b)?.[1] }))
  const out = []
  for (const name of new Set(names)) {
    const hits = lockPkgs.filter((p) => p.name === name)
    if (!hits.length) errors.push(`rust/Cargo.lock: ${name} 이 없다`)
    for (const p of hits) if (p.source !== CRATES_IO) errors.push(`rust/Cargo.lock: ${name} ${p.version} 의 출처가 crates.io 가 아니다(${p.source ?? '없음'}) — crates.io 판의 라이선스로 판정할 수 없다`)
    out.push({ lang: 'rust', eco: 'cargo', name, versions: hits.map((p) => p.version) }) // 판이 둘이면 둘 다 본다
  }
  return out
}

function rubyDeps() {
  const spec = read('ruby/keycloak-sdk.gemspec')
  // RubyGems 에서 온 gem 만 RubyGems 판의 라이선스로 판정한다 — GIT · PATH 블록의 gem 은 「없다」로 실패한다.
  const gemBlock = read('ruby/Gemfile.lock')
    .split(/\n(?=\S)/)
    .find((b) => /^GEM\n\s+remote: https:\/\/rubygems\.org\/\n/.test(b)) ?? ''
  const out = []
  for (const raw of spec.split('\n')) {
    if (!/\badd_(?:runtime_)?dependency\b/.test(raw) || /^\s*#/.test(raw)) continue
    const m = /^\s*spec\.add_(?:runtime_)?dependency\s*\(?\s*["']([^"']+)["']/.exec(raw)
    if (!m) {
      errors.push(`ruby/keycloak-sdk.gemspec: 못 읽는 런타임 선언 '${raw.trim()}' — spec.add_dependency "이름", … 꼴로 쓰거나 이 가드에 더한다`)
      continue
    }
    const v = new RegExp(`^    ${m[1].replace(/[.*+?^${}()|[\]\\]/g, '\\$&')} \\(([^)\\s]+)\\)$`, 'm').exec(gemBlock)?.[1]
    if (!v) errors.push(`ruby/Gemfile.lock: ${m[1]} 이 rubygems.org 의 GEM 블록에 없다`)
    out.push({ lang: 'ruby', eco: 'rubygems', name: m[1], versions: [v ?? '?'] })
  }
  return out
}

// ---------- SPDX 판정 ----------
// 식 → true(허용) | false | throw(못 읽음). `/` 는 옛 cargo 표기의 OR 다.
export function allowed(expr) {
  const toks = expr.replace(/\//g, ' OR ').match(/\(|\)|[^\s()]+/g) ?? []
  let i = 0
  const peek = () => toks[i]?.toUpperCase()
  function atom() {
    if (toks[i] === '(') {
      i++
      const v = or()
      if (toks[i++] !== ')') throw new Error('괄호')
      return v
    }
    const id = toks[i++]
    if (!id || ['AND', 'OR', 'WITH', ')'].includes(id.toUpperCase())) throw new Error('식')
    if (peek() === 'WITH') {
      // 아는 예외만 — 이름이 「예외」여도 제한 조항일 수 있다(`WITH Commons-Clause` 는 판매를 막는다).
      const exc = toks[i + 1]
      i += 2
      if (!exc) throw new Error('WITH 뒤가 비었다')
      return ALLOW.has(id.toLowerCase()) && ALLOW_EXCEPTIONS.has(exc.toLowerCase())
    }
    return ALLOW.has(id.toLowerCase())
  }
  function and() {
    let v = atom()
    while (peek() === 'AND') { i++; v = atom() && v }
    return v
  }
  function or() {
    let v = and()
    while (peek() === 'OR') { i++; v = and() || v }
    return v
  }
  const v = or()
  if (i !== toks.length) throw new Error('남는 토큰')
  return v
}

// ---------- 조회 ----------
const data = dataDir ? JSON.parse(readFileSync(join(dataDir, 'licenses.json'), 'utf8')) : null
const SYS = { maven: 'maven', go: 'go', nuget: 'nuget', pypi: 'pypi', cargo: 'cargo' }
async function getJson(url) {
  const res = await fetch(url, { signal: AbortSignal.timeout(20000), headers: { 'user-agent': 'keycloak-sdk-license-check' } })
  if (!res.ok) throw new Error(`HTTP ${res.status} ${url}`)
  return res.json()
}
// → SPDX 식 문자열
async function licenseOf(dep, version) {
  if (dep.eco === 'npm' || dep.eco === 'composer') {
    const l = dep.lockLicense
    if (!l || (Array.isArray(l) && !l.length)) throw new Error('잠금 파일에 라이선스가 없다')
    return Array.isArray(l) ? l.join(' OR ') : l
  }
  const key = `${dep.eco}:${dep.name}@${version}`
  if (data) {
    if (!(key in data)) throw new Error(`자가테스트 데이터에 ${key} 가 없다`)
    const l = data[key]
    return Array.isArray(l) ? l.join(dep.eco === 'rubygems' ? ' OR ' : ' AND ') : l
  }
  if (dep.eco === 'rubygems') {
    const j = await getJson(`https://rubygems.org/api/v2/rubygems/${encodeURIComponent(dep.name)}/versions/${encodeURIComponent(version)}.json`)
    if (!j.licenses?.length) throw new Error('RubyGems 에 라이선스가 없다')
    return j.licenses.map((l) => `(${l})`).join(' OR ')
  }
  const j = await getJson(`https://api.deps.dev/v3/systems/${SYS[dep.eco]}/packages/${encodeURIComponent(dep.name)}/versions/${encodeURIComponent(version)}`)
  if (!j.licenses?.length) throw new Error('deps.dev 에 라이선스가 없다')
  return j.licenses.map((l) => `(${l})`).join(' AND ')
}
// python 범위(`>=a,<b` · `==a` 꼴) 안의 안정판 전부.
const vcmp = (a, b) => {
  const x = a.split('.').map(Number)
  const y = b.split('.').map(Number)
  for (let k = 0; k < Math.max(x.length, y.length); k++) if ((x[k] ?? 0) !== (y[k] ?? 0)) return (x[k] ?? 0) - (y[k] ?? 0)
  return 0
}
export function inRange(v, range) {
  if (!/^\d+(\.\d+)*$/.test(v)) return false // 프리릴리스 · 로컬 판은 소비자 기본 해석이 고르지 않는다
  for (const c of range ? range.split(',') : []) {
    const m = /^(>=|<=|==|<|>|!=)(\d+(?:\.\d+)*)$/.exec(c)
    if (!m) throw new Error(`못 읽는 범위 조각 '${c}'`)
    const d = vcmp(v, m[2])
    const ok = { '>=': d >= 0, '<=': d <= 0, '==': d === 0, '<': d < 0, '>': d > 0, '!=': d !== 0 }[m[1]]
    if (!ok) return false
  }
  return true
}
async function pypiVersions(dep) {
  const all = data
    ? JSON.parse(readFileSync(join(dataDir, 'pypi-versions.json'), 'utf8'))[dep.name] ?? []
    : (await getJson(`https://api.deps.dev/v3/systems/pypi/packages/${encodeURIComponent(dep.name)}`)).versions.map((x) => x.versionKey.version)
  return all.filter((v) => inRange(v, dep.range))
}

// ---------- 실행 ----------
const PARSERS = { java: javaDeps, kotlin: kotlinDeps, python: pythonDeps, node: nodeDeps, go: goDeps, dotnet: dotnetDeps, php: phpDeps, rust: rustDeps, ruby: rubyDeps }
const deps = []
for (const [lang, fn] of Object.entries(PARSERS)) {
  let got = []
  try {
    got = fn()
  } catch (e) {
    errors.push(`${lang}: 매니페스트를 못 읽었다 — ${e.message}`)
  }
  if (got.length < MIN[lang]) errors.push(`${lang}: 런타임 직접 의존을 ${got.length} 개 읽었다(하한 ${MIN[lang]}) — 파서가 깨졌나?`)
  deps.push(...got)
}

let judged = 0
if (!parseOnly) {
  for (const dep of deps) {
    let versions = dep.versions
    try {
      if (dep.eco === 'pypi') versions = await pypiVersions(dep)
      if (!versions.length) {
        errors.push(`${dep.lang} ${dep.name} ${dep.range ?? ''}: 범위 안의 판이 없다`)
        continue
      }
      for (const v of versions) {
        const lic = await licenseOf(dep, v)
        let ok
        try {
          ok = allowed(lic)
        } catch (e) {
          errors.push(`${dep.lang} ${dep.name}@${v}: 못 읽는 라이선스 식 '${lic}' (${e.message})`)
          continue
        }
        judged++
        if (!ok) errors.push(`${dep.lang} ${dep.name}@${v}: '${lic}' — 허용 목록(ALLOW) 밖이다. 의존을 바꾸거나, Apache-2.0 과 함께 배포할 수 있음을 판정해 ALLOW 에 더한다`)
      }
    } catch (e) {
      console.error(`조회 실패: ${dep.lang} ${dep.name} — ${e.message}. 「허용」으로 읽지 않는다`)
      process.exit(2)
    }
  }
}

if (errors.length) {
  for (const e of errors) console.error(e)
  process.exit(1)
}
const per = Object.keys(PARSERS).map((l) => `${l} ${deps.filter((d) => d.lang === l).length}`).join(' · ')
console.log(parseOnly ? `OK(--parse-only): 런타임 직접 의존 ${deps.length} — ${per}` : `OK: 런타임 직접 의존 ${deps.length} · 판정 ${judged} — ${per}`)
