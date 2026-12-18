#!/usr/bin/env node
// 아홉 SDK 의 **런타임 의존**(직접 · 전이) 라이선스가 Apache-2.0 라이브러리와 함께 배포될 수 있는가
// (등록부 dependency-license-claims-unverified · dependency-license-transitive-unchecked).
//
// 라이선스는 문서에 적지 않는다 — 레지스트리가 원천이다. 예전 CLAUDE.md 는 여섯 언어의 표 밑에 「전부 …(호환)」 을 적었고
// 검사는 0 건이었다. 2026-12-16 실측으로 둘이 거짓이었다(kotlin 표의 testcontainers · ktlint-gradle 은 MIT, ruby 표의
// bundler-audit 는 GPL-3.0-or-later). 그 문장들을 지우고 이 스크립트가 런타임 몫만 본다.
//
// 범위 — 소비자가 받는 것: 매니페스트의 런타임 직접 의존(test · dev · build · 플러그인 · 제약(constraints) 제외).
//   go.mod 에는 dev 구분이 없다 — `// indirect` 가 아닌 require 는 전부 런타임으로 본다(testcontainers-go 포함, 보수적).
//   전이 의존은 `--transitive=<언어>[:<해석 파일>]` 이 아홉 언어 모두 같은 깊이(런타임 닫힘)로 본다 — 해석은 각 언어의
//   툴체인이 내고(아래 「전이」 절), ALLOW 밖은 사람이 판정한 REVIEWED 로만 지나간다(직접 의존에는 REVIEWED 가 없다).
// 판: 매니페스트 핀 · 잠금 파일(npm · composer · cargo · bundler) · python 은 범위 안의 **모든** 안정판(잠금이 없어 소비자가
//   어느 판을 받을지 모른다).
// 라이선스: npm · composer 는 잠금 파일(오프라인), maven · go · nuget · pypi · cargo 는 deps.dev v3, rubygems 는 RubyGems API.
//   composer · rubygems 의 라이선스 **배열은 OR** 다(둘 다 다중 라이선스 = 선택). deps.dev 의 `licenses` 배열은 AND 로 읽는다(보수적).
// 판정: SPDX 식에서 OR 는 한 가지만, AND 는 전부 ALLOW 에 있어야 한다. 없는 라이선스 · 못 읽는 식은 실패다(건너뛰지 않는다).
//
// 날짜·상류로 빨개지는 검사라 required 에 두지 않는다 — 주간 security-audit.yml 이 돌고, 빨강은 nightly-alert 가 이슈로 연다.
// 자가테스트(test-dependency-licenses.sh)는 오프라인(LICENSE_DATA_DIR)으로 repo-hygiene 에서 돈다.
//
// 사용: node scripts/check-dependency-licenses.mjs [<루트>] [--parse-only] [--transitive=<언어>[:<해석 파일>] …]
//   --parse-only: 조회 없이 아홉 매니페스트에서 런타임 직접 의존을 읽고 언어마다 하한(MIN) 이상인지만 본다.
//   --transitive: 그 언어(들)의 런타임 전이 닫힘만 판정한다 — 직접 의존이 전부 해석 안에 있어야 한다. --parse-only 와 함께면 조회 없이.
//   종료 0 전부 허용 · 1 허용 밖 · 못 읽는 매니페스트/식 · 하한 미달 · 2 조회 실패(「허용」이 아니다)
import { readFileSync, readdirSync, existsSync } from 'node:fs'
import { join } from 'node:path'

const argv = process.argv.slice(2)
const root = argv.find((a) => !a.startsWith('--')) ?? '.'
const parseOnly = argv.includes('--parse-only')
const dataDir = process.env.LICENSE_DATA_DIR // 자가테스트용: licenses.json · pypi-versions.json

// Apache-2.0 라이브러리의 **필수 런타임 의존**으로 둘 수 있는 것(ASF Category A). EPL-2.0 · Ruby 는 Category B 라 넣지 않는다 —
// net-http 의 ["Ruby","BSD-2-Clause"] 는 OR 로 BSD 를 고를 수 있어 통과한다. 늘리는 diff 가 사람 판정이다.
// mit-0 · psf-2.0 은 ASF 목록에 이름으로 Category A 다. unicode-3.0 은 목록이 이름 대신 「Unicode, Inc. License Agreement -
// Data Files and Software」(A)로 적는 협약의 SPDX 판이다(판정 2026-12-17 · 사람 위임 권장안 · Grok 대조 동일안).
const ALLOW = new Set(['apache-2.0', 'mit', 'bsd-2-clause', 'bsd-3-clause', 'isc', '0bsd', 'unlicense', 'mit-0', 'psf-2.0', 'unicode-3.0'])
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
  // 판 없는 <dependency> 는 부모 <dependencyManagement> 의 판을 받는다(Maven 과 같다) — 관리값이 없으면 아래에서 실패한다.
  const managed = new Map()
  for (const p of poms) {
    for (const dm of stripXmlComments(read(p)).matchAll(/<dependencyManagement>([\s\S]*?)<\/dependencyManagement>/g)) {
      for (const d of dm[1].matchAll(/<dependency>([\s\S]*?)<\/dependency>/g)) {
        const f = (k) => new RegExp(`<${k}>([^<]+)</${k}>`).exec(d[1])?.[1].trim()
        if (f('groupId') && f('artifactId') && f('version')) managed.set(`${f('groupId')}:${f('artifactId')}`, f('version'))
      }
    }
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
      let v = f('version') ?? managed.get(`${g}:${a}`) ?? ''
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
  if (dep.eco === 'cargo' && dep.lockLicense) return dep.lockLicense // 전이: cargo tree 의 {l} = 크레이트 매니페스트의 license(crates.io 와 같은 원천)
  if (dep.eco === 'npm' || dep.eco === 'composer') {
    const l = dep.lockLicense
    if (!l || (Array.isArray(l) && !l.length)) throw new Error('잠금 파일에 라이선스가 없다')
    return Array.isArray(l) ? l.join(' OR ') : l
  }
  const key = `${dep.eco}:${dep.name}@${version}`
  if (data) {
    if (!(key in data)) throw new Error(`자가테스트 데이터에 ${key} 가 없다`)
    const l = data[key]
    // 배열은 실조회와 같은 꼴로 — 항목마다 괄호(REVIEWED 는 조회 문자열을 그대로 대조한다)
    return Array.isArray(l) ? l.map((x) => `(${x})`).join(dep.eco === 'rubygems' ? ' OR ' : ' AND ') : l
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

// ---------- 전이(--transitive) — 언어 툴체인이 해석한 런타임 닫힘 ----------
// deps.dev 의 해석 그래프는 npm · pypi 만 답한다(2026-12-17 재측정: maven · nuget · go · rubygems 「dependencies not found」,
// cargo 는 해석 오류) — 그래서 그래프는 각 언어의 툴체인이 낸 것을 읽는다. 툴체인이 필요한 여섯은 security-audit.yml 의
// 그 언어 감사 잡이 해석 파일을 넘기고, 잠금 파일이 곧 해석인 셋(node · php · ruby)은 여기서 읽는다.
//   java · kotlin : `g:a:v` 줄(감사 잡의 pkgs.txt — mvn dependency:list runtime / gradle runtimeClasspath)
//   python        : `pip install --dry-run --report` JSON(범위 안 최신 해석 — 직접 의존의 「범위 안 전부」와 다르다)
//   go            : `go list -deps -f '{{with .Module}}{{if not .Main}}{{.Path}} {{.Version}}{{end}}{{end}}' ./...` 줄(시험 제외)
//   dotnet        : 복원이 쓴 obj/project.assets.json — 직접 의존 중 suppressParent=All(빌드 전용)은 그 아래까지 뺀다
//   rust          : `cargo tree -e normal --target all --prefix none -f '{p}\t{l}'`(dev · build 제외, 모든 타깃)
//   node · php    : 잠금 파일의 런타임 몫(npm `dev` 아닌 것 · composer `packages`) — 라이선스도 잠금에서
//   ruby          : Gemfile.lock 의 PATH(우리 gemspec 의 런타임 선언)에서 GEM specs 를 따라간 닫힘
// 해석이 깨져 비면 「위반 없음」이 초록이 된다 — 직접 의존이 전부 해석 안에 있어야 한다(go 의 시험 전용은 아래 목록만).
const GO_TEST_ONLY = new Set(['github.com/testcontainers/testcontainers-go']) // go.mod 에 dev 구분이 없다 — 시험에서만 import 함을 확인한 것
const SELF = { maven: /^io\.github\.xzawed:/, pypi: /^keycloak-sdk$/, cargo: /^keycloak-sdk$/, rubygems: /^keycloak-sdk$/ }
const ECO = { java: 'maven', kotlin: 'maven', python: 'pypi', node: 'npm', go: 'go', dotnet: 'nuget', php: 'composer', rust: 'cargo', ruby: 'rubygems' }
const ANSI = new RegExp(String.fromCharCode(27) + '\\[[0-9;]*m', 'g') // 터미널 색 코드
const NEEDS_FILE = new Set(['java', 'kotlin', 'python', 'go', 'dotnet', 'rust'])
const norm = (eco, n) => (eco === 'pypi' ? n.toLowerCase().replace(/[-_.]+/g, '-') : eco === 'nuget' ? n.toLowerCase() : n)

export function resolvedOf(lang, file) {
  const eco = ECO[lang]
  const text = file ? readFileSync(file, 'utf8').replace(/\r\n/g, '\n') : null
  const lines = () => text.split('\n').map((l) => l.trim()).filter(Boolean)
  const out = []
  const add = (name, version, license) => out.push({ lang, eco, name, versions: [version], lockLicense: license })
  if (eco === 'maven') {
    for (const l of lines()) {
      const m = /^([\w.\-]+:[\w.\-]+):([\w.\-]+)$/.exec(l)
      if (!m) errors.push(`${lang} 해석 파일: 못 읽는 줄 '${l}'(g:a:v)`)
      else add(m[1], m[2])
    }
  } else if (eco === 'pypi') {
    for (const i of JSON.parse(text).install ?? []) add(i.metadata.name, i.metadata.version)
  } else if (eco === 'go') {
    for (const l of lines()) {
      const m = /^(\S+) (v\S+)$/.exec(l)
      if (!m) errors.push(`go 해석 파일: 못 읽는 줄 '${l}'(경로 판 — replace 된 모듈은 이 꼴이 아니다)`)
      else add(m[1], m[2])
    }
  } else if (eco === 'nuget') {
    const j = JSON.parse(text)
    // RID 그래프(`net8.0/linux-x64`)는 읽지 않는 꼴이다 — 그 안에만 있는 패키지를 못 본 채 초록이 되지 않게 실패한다
    for (const k of Object.keys(j.targets ?? {})) if (k.includes('/')) errors.push(`dotnet 해석 파일: RID 대상 ${k} 를 이 가드가 읽지 않는다(가드에 더하거나 RuntimeIdentifier 없이 복원한다)`)
    for (const [tfm, fw] of Object.entries(j.project?.frameworks ?? {})) {
      const target = j.targets?.[tfm]
      if (!target) {
        errors.push(`dotnet 해석 파일: 대상 ${tfm} 의 targets 가 없다`)
        continue
      }
      const byName = new Map(Object.keys(target).map((k) => [k.slice(0, k.lastIndexOf('/')).toLowerCase(), k]))
      const todo = Object.entries(fw.dependencies ?? {}).filter(([, d]) => d.suppressParent !== 'All').map(([n]) => n)
      for (const [k, e] of Object.entries(target)) if (e.type === 'project') todo.push(k.slice(0, k.lastIndexOf('/'))) // 프로젝트 참조도 뿌리다
      const seen = new Set()
      while (todo.length) {
        const n = todo.pop()
        const key = byName.get(n.toLowerCase())
        if (!key) {
          errors.push(`dotnet 해석 파일: ${tfm} 에 ${n} 이 없다`)
          continue
        }
        if (seen.has(key)) continue
        seen.add(key)
        todo.push(...Object.keys(target[key].dependencies ?? {})) // 프로젝트 참조도 그 아래 패키지는 소비자에게 간다
      }
      for (const k of seen) if (target[k].type === 'package') add(k.slice(0, k.lastIndexOf('/')), k.slice(k.lastIndexOf('/') + 1))
    }
  } else if (eco === 'cargo') {
    for (const l of text.split('\n').filter((x) => x.trim())) {
      // CI 의 cargo 는 색을 켜 ` (*)` 중복 표지를 색 코드로 감싸 라이선스 뒤에 붙였다(2026-12-17 실측) — 색 코드를 벗기고 표지를 뗀다.
      // proc-macro 는 종류 표지지 출처가 아니다.
      const [p, lic = ''] = l.replace(ANSI, '').replace(/ \(\*\)$/, '').replace(/ \(proc-macro\)/, '').split('\t')
      const m = /^(\S+) v(\S+?)(?: \((.+)\))?$/.exec(p.trim())
      if (!m) errors.push(`rust 해석 파일: 못 읽는 줄 '${l}'`)
      else if (m[3] && m[1] === 'keycloak-sdk') continue // 우리 크레이트(경로)
      else if (m[3]) errors.push(`rust 해석 파일: ${m[1]} ${m[2]} 의 출처가 crates.io 가 아니다(${m[3]})`)
      else add(m[1], m[2], lic.trim() || undefined)
    }
  } else if (eco === 'npm') {
    for (const [k, v] of Object.entries(JSON.parse(read('node/package-lock.json')).packages ?? {})) {
      if (!k || v.dev) continue
      // link(file: · 워크스페이스)와 node_modules 밖 키는 읽지 않는 꼴이다 — 건너뛰면 그 패키지가 판정 없이 지나간다
      if (v.link || !k.includes('node_modules/')) {
        errors.push(`node/package-lock.json: '${k}' — link · 워크스페이스 꼴을 이 가드가 읽지 않는다`)
        continue
      }
      add(k.slice(k.lastIndexOf('node_modules/') + 'node_modules/'.length), v.version, v.license ?? null)
    }
  } else if (eco === 'composer') {
    for (const p of JSON.parse(read('php/composer.lock')).packages ?? []) add(p.name, p.version, p.license ?? null)
  } else if (eco === 'rubygems') {
    const blocks = read('ruby/Gemfile.lock').split(/\n(?=\S)/)
    const specsOf = (b) => {
      const m = new Map()
      let cur = null
      for (const l of b.split('\n')) {
        const g = /^ {4}(\S+) \(([^)]+)\)$/.exec(l)
        // 플랫폼 변형은 의존이 다를 수 있다(ruby 판만 mini_portile2) — 앞 변형의 의존에 덧붙인다(Grok 레그 2026-12-17)
        if (g) m.set(g[1], (cur = { version: g[2], deps: [...(m.get(g[1])?.deps ?? [])], all: [...(m.get(g[1])?.all ?? []), g[2]] }))
        else if (cur && /^ {6}(\S+)/.test(l)) cur.deps.push(/^ {6}(\S+)/.exec(l)[1])
      }
      return m
    }
    const path = specsOf(blocks.find((b) => /^PATH\n\s+remote: \.\n/.test(b)) ?? '')
    const gem = specsOf(blocks.find((b) => /^GEM\n\s+remote: https:\/\/rubygems\.org\/\n/.test(b)) ?? '')
    const todo = [...(path.get('keycloak-sdk')?.deps ?? [])]
    if (!todo.length) errors.push('ruby/Gemfile.lock: PATH 블록에 keycloak-sdk 의 런타임 의존이 없다')
    const seen = new Set()
    while (todo.length) {
      const n = todo.pop()
      if (seen.has(n)) continue
      seen.add(n)
      const s = gem.get(n)
      if (!s) {
        if (n !== 'bundler') errors.push(`ruby/Gemfile.lock: ${n} 이 rubygems.org 의 GEM 블록에 없다`)
        continue
      }
      for (const v of new Set(s.all)) add(n, v.replace(/-(?:x86|x64|arm|aarch|universal|java)[\w-]*$/, '')) // 플랫폼 변형은 같은 판
      todo.push(...s.deps)
    }
  }
  const self = SELF[eco]
  const dedup = new Map()
  for (const d of out) if (!self?.test(norm(eco, d.name))) dedup.set(`${norm(eco, d.name)}@${d.versions[0]}`, d)
  return [...dedup.values()]
}

// 전이 의존 중 ALLOW 밖을 사람이 판정한 것(판정 2026-12-17 · 사람 위임 권장안 · Grok 대조 동일안). 직접 의존에는 걸지 않는다 —
// 직접 의존은 우리가 고르므로 ALLOW 안에서 고른다. 키 `<eco>:<이름>`, license = 조회가 돌려준 문자열 **그대로**(다르면 다시 실패).
// 조회가 라이선스를 못 옮긴 것(`non-standard` 를 포함)은 문자열이 판정을 담지 못하므로 판까지 핀한다 — 근거는 POM(부모 사슬)이다.
// 판정 근거: 게시본은 우리 코드만 담고 전이 의존은 소비자의 패키지 관리자가 레지스트리에서 받는다(번들하지 않는다).
// ⚠️ 문자열 핀의 한계: 같은 문자열로 남는 재라이선스는 못 본다(`non-standard` 는 판 핀이 막는다). 항목을 더하는 diff 가 사람 판정이다.
const EDL = 'POM(부모 사슬) = EDL-1.0(ASF A, BSD-3 문안) — deps.dev 가 못 옮겼다'
const EPL_GPL = 'POM = EPL-2.0 · GPL-2.0-with-classpath-exception 이중(둘 다 ASF B) — Jakarta API, keycloak-admin-client 경유'
const EPL_GPL_EDL = 'POM = EPL 2.0 | GPL2 w/ CPE | EDL 1.0 — EDL-1.0(ASF A)을 고른다'
const JJT = 'POM = LGPL-3.0+ 와 Apache-2.0 이중 — Apache-2.0 을 고른다(deps.dev 가 AND 로 옮겼다) · keycloak-admin-client 경유'
export const REVIEWED = {
  'pypi:certifi': { license: '(MPL-2.0)', why: 'ASF B(파일 단위 약한 copyleft) — requests 경유 CA 묶음, 고치지 않고 쓴다' },
  'pypi:jwcrypto': { license: '(LGPL-3.0-or-later)', why: 'ASF X — python-keycloak 의 필수 의존. 정적 결합 · 번들 없이 import 만 한다. 되살릴 조건: python-keycloak 을 바꿀 때' },
  'rubygems:json': { license: '(Ruby)', why: 'ASF B — Ruby 기본 gem(faraday 경유)' },
  'cargo:webpki-roots': { license: 'CDLA-Permissive-2.0', why: 'ASF 목록에 없는 관용 데이터 라이선스 — Mozilla CA 목록, reqwest rustls 경유' },
  'maven:jakarta.annotation:jakarta.annotation-api': { license: '(non-standard) AND (GPL-2.0-with-classpath-exception)', versions: ['2.1.1'], why: EPL_GPL },
  'maven:jakarta.ws.rs:jakarta.ws.rs-api': { license: '(EPL-2.0) AND (GPL-2.0-with-classpath-exception)', why: EPL_GPL },
  'maven:jakarta.mail:jakarta.mail-api': { license: '(non-standard) AND (GPL-2.0-with-classpath-exception)', versions: ['2.1.5'], why: EPL_GPL_EDL },
  'maven:org.eclipse.angus:angus-mail': { license: '(non-standard) AND (GPL-2.0-with-classpath-exception)', versions: ['2.0.5'], why: EPL_GPL_EDL },
  ...Object.fromEntries(['btf@1.3', 'jackson-coreutils@2.0', 'json-patch@1.13', 'msg-simple@1.2'].map((x) => {
    const [a, v] = x.split('@')
    return [`maven:com.github.java-json-tools:${a}`, { license: '(non-standard) AND (Apache-2.0)', versions: [v], why: JJT }]
  })),
  ...Object.fromEntries([
    'com.sun.activation:jakarta.activation@2.0.1', 'com.sun.istack:istack-commons-runtime@4.1.2', 'com.sun.istack:istack-commons-tools@4.1.2',
    'com.sun.xml.bind.external:relaxng-datatype@4.0.6', 'com.sun.xml.bind.external:rngom@4.0.6', 'jakarta.activation:jakarta.activation-api@2.1.4',
    'jakarta.xml.bind:jakarta.xml.bind-api@3.0.1', 'org.eclipse.angus:angus-activation@2.0.3', 'org.glassfish.jaxb:codemodel@4.0.6',
    'org.glassfish.jaxb:jaxb-core@4.0.6', 'org.glassfish.jaxb:jaxb-jxc@4.0.6', 'org.glassfish.jaxb:jaxb-runtime@4.0.6',
    'org.glassfish.jaxb:jaxb-xjc@4.0.6', 'org.glassfish.jaxb:txw2@4.0.6', 'org.glassfish.jaxb:xsom@4.0.6',
  ].map((x) => {
    const [n, v] = x.split('@')
    return [`maven:${n}`, { license: '(non-standard)', versions: [v], why: EDL }]
  })),
}
for (const [k, r] of Object.entries(REVIEWED)) {
  if (/non-standard/i.test(r.license) && !r.versions?.length) errors.push(`REVIEWED ${k}: 라이선스가 '${r.license}' 면 판을 핀해야 한다(versions)`)
  if (!r.why) errors.push(`REVIEWED ${k}: 판정 이유(why)가 없다`)
}

// 판정 하나 — 오류 문자열 또는 null. 조회 실패는 throw(호출자가 exit 2). reviewed = REVIEWED 를 보는가(전이만).
async function judge(dep, v, reviewed = false) {
  const lic = await licenseOf(dep, v)
  const r = reviewed ? REVIEWED[`${dep.eco}:${dep.name}`] : undefined
  if (r && r.license === lic && (!r.versions || r.versions.includes(v))) return null
  try {
    if (allowed(lic)) return null
  } catch (e) {
    return `${dep.lang} ${dep.name}@${v}: 못 읽는 라이선스 식 '${lic}' (${e.message})`
  }
  return `${dep.lang} ${dep.name}@${v}: '${lic}' — 허용 목록(ALLOW) 밖이다. 의존을 바꾸거나, Apache-2.0 과 함께 배포할 수 있음을 판정해 ALLOW 에 더한다`
}

// ---------- 실행 ----------
const transitive = argv.filter((a) => a.startsWith('--transitive=')).map((a) => {
  const [lang, ...rest] = a.slice('--transitive='.length).split(':')
  return { lang, file: rest.join(':') || null }
})
const PARSERS = { java: javaDeps, kotlin: kotlinDeps, python: pythonDeps, node: nodeDeps, go: goDeps, dotnet: dotnetDeps, php: phpDeps, rust: rustDeps, ruby: rubyDeps }
for (const t of transitive) {
  if (!PARSERS[t.lang]) errors.push(`--transitive=${t.lang}: 모르는 언어`)
  else if (NEEDS_FILE.has(t.lang) !== Boolean(t.file)) errors.push(`--transitive=${t.lang}: ${NEEDS_FILE.has(t.lang) ? '해석 파일이 필요하다(<언어>:<파일>)' : '잠금 파일을 직접 읽는다 — 파일을 주지 않는다'}`)
}
const deps = []
for (const [lang, fn] of Object.entries(PARSERS)) {
  if (transitive.length && !transitive.some((t) => t.lang === lang)) continue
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
if (transitive.length && !errors.length) {
  const all = []
  for (const t of transitive) {
    let got = []
    try {
      got = resolvedOf(t.lang, t.file)
    } catch (e) {
      errors.push(`${t.lang}: 해석 결과를 못 읽었다 — ${e.message}`)
    }
    const eco = ECO[t.lang]
    const have = new Set(got.map((d) => norm(eco, d.name)))
    for (const d of deps.filter((x) => x.lang === t.lang)) {
      const testOnly = t.lang === 'go' && GO_TEST_ONLY.has(d.name)
      if (testOnly && have.has(d.name)) errors.push(`go: ${d.name} 이 런타임 해석에 있다 — GO_TEST_ONLY 에서 지운다`)
      if (!testOnly && !have.has(norm(eco, d.name))) errors.push(`${t.lang}: 직접 의존 ${d.name} 이 해석 결과에 없다 — 해석이 깨졌거나 다른 트리를 읽었다`)
    }
    if (t.lang === 'go') for (const n of GO_TEST_ONLY) if (!deps.some((d) => d.lang === 'go' && d.name === n)) errors.push(`go: GO_TEST_ONLY 의 ${n} 이 go.mod 에 없다 — 목록에서 지운다`)
    all.push(...got)
  }
  if (!parseOnly && !errors.length) {
    // 조회는 8 개씩 — 순차면 전이 수백 건이 잡 시한을 넘는다.
    let next = 0
    const worker = async () => {
      while (next < all.length) {
        const dep = all[next++]
        try {
          const e = await judge(dep, dep.versions[0], true)
          judged++
          if (e) errors.push(e)
        } catch (e) {
          console.error(`조회 실패: ${dep.lang} ${dep.name}@${dep.versions[0]} — ${e.message}. 「허용」으로 읽지 않는다`)
          process.exit(2)
        }
      }
    }
    await Promise.all(Array.from({ length: 8 }, worker))
  }
  if (errors.length) {
    for (const e of errors.sort()) console.error(e)
    process.exit(1)
  }
  const per = transitive.map((t) => `${t.lang} ${all.filter((d) => d.lang === t.lang).length}`).join(' · ')
  console.log(`OK(--transitive): 런타임 전이 닫힘 ${all.length}${parseOnly ? '' : ` · 판정 ${judged}`} — ${per}`)
  process.exit(0)
}
if (!parseOnly && !transitive.length) {
  for (const dep of deps) {
    let versions = dep.versions
    try {
      if (dep.eco === 'pypi') versions = await pypiVersions(dep)
      if (!versions.length) {
        errors.push(`${dep.lang} ${dep.name} ${dep.range ?? ''}: 범위 안의 판이 없다`)
        continue
      }
      for (const v of versions) {
        const e = await judge(dep, v, false) // 직접 의존 — REVIEWED 를 보지 않는다
        judged++
        if (e) errors.push(e)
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
