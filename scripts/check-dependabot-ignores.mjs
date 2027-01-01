#!/usr/bin/env node
// dependabot.yml 의 `ignore` 가 기대는 **다른 파일의 사실**이 아직 참인가 — 아니면 exit 1.
//
// 왜 필요한가(등록부 dependabot-ignore-joins): 조건부 ignore 는 「X 인 동안 막는다」이고 X 는 다른 파일에 산다
// (`@types/node` · `undici` ↔ engines 하한 · DI.Abstractions 메이저 ↔ net8.0 타깃 · parallel/simplecov ↔ Ruby 3.2 하한 · rust `keycloak`
// ↔ 서버 핀 · rust `jsonwebtoken`/`rsa` ↔ 크레이트 1.x 와 재노출한 `Jwk`). X 가 움직여도 ignore 는 말이 없다 — 막는 것은 PR 이 **오지 않는** 것이라 아무 CI 도 빨개지지 않는다.
// 그래서 ignore 하나하나를 아래 두 표 중 하나에 둔다:
//   JOINS   — 이유가 저장소 안의 사실이면, 그 사실을 읽어 「이 ignore 가 아직 맞는가」를 잰다.
//   NO_JOIN — 잴 수 없으면 그 이유 한 줄(외부 사건 · 네트워크 해석 · 무조건 구조 · 다른 가드가 소유).
// 표 밖의 ignore · ignore 가 사라진 표 행 · 모양(update-types/versions)이 바뀐 ignore 는 전부 빨강이다 —
// 새 ignore 를 들이는 PR 이 그 이유를 기계가 잴지 말지를 함께 정한다.
// 읽기 실패(파일 없음 · 모양을 모름)는 exit 2 — 「모른다」를 「참」으로 반올림하지 않는다.
import { readFileSync, readdirSync } from 'node:fs'
import { join, dirname, relative, sep } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { dotnetTfms } from './lib/dotnet-tfm.mjs'

export class Unreadable extends Error {}

// ── dependabot.yml 의 ignore 항목 ─────────────────────────────────────────────
// 이 파일의 모양만 읽는다(블록 목록 · `- dependency-name:` 다음 줄들에 `update-types`/`versions`). 모르는 키는 던진다.
export function parseIgnores(yamlText) {
  const lines = String(yamlText).split(/\r?\n/)
  const out = []
  let eco = null
  let dir = null
  let ignoreIndent = -1
  let cur = null
  let curKey = null
  const indentOf = (l) => l.length - l.trimStart().length
  const strip = (l) => l.replace(/\s+#.*$/, '')
  // 흐름 목록 `[a, 'b', "c"]` — 따옴표 없는 원소도 원소다(따옴표만 주우면 `[..., version-update:semver-minor]` 의 둘째가
  // 빠져 넓어진 ignore 가 예전 모양으로 읽혔다 — Grok 레그 실측). 대괄호 꼴이 아니면 모른다.
  const flowItems = (s, what) => {
    const m = /^\s*\[(.*)\]\s*$/.exec(s)
    if (!m) throw new Unreadable(`${what}: 흐름 목록([...])이 아니다: ${s.trim()}`)
    return m[1].split(',').map((x) => x.trim().replace(/^'(.*)'$|^"(.*)"$/, '$1$2')).filter((x) => x !== '')
  }
  for (const raw of lines) {
    if (/^\s*#/.test(raw) || raw.trim() === '') continue
    const l = strip(raw)
    const ind = indentOf(l)
    let m
    if ((m = /^\s*-\s+package-ecosystem:\s*(\S+)/.exec(l))) {
      eco = m[1]
      dir = null
      ignoreIndent = -1
      cur = null
      continue
    }
    // 목록은 키와 같은 열에서도 시작한다(`ignore:` 아래 `- dependency-name:` 이 같은 들여쓰기 — 유효한 YAML). 같은 열의
    // `- ` 줄로 블록을 닫으면 그 항목이 통째로 빠진 채 초록이었다(Grok 레그 2회차 실측).
    if (ignoreIndent >= 0 && (ind < ignoreIndent || (ind === ignoreIndent && !/^\s*-\s/.test(l)))) {
      ignoreIndent = -1
      cur = null
    }
    if (ignoreIndent < 0) {
      if (/^\s*-?\s*dependency-name:/.test(l)) throw new Unreadable(`ignore 블록 밖의 dependency-name(allow 등)은 아직 읽지 않는다 — 이 가드에 가르친다: ${raw.trim()}`)
      if ((m = /^\s*directory:\s*['"]?([^'"\s]+)/.exec(l))) dir = m[1]
      else if ((m = /^\s*ignore:(.*)$/.exec(l))) {
        // 같은 줄의 흐름 꼴(`ignore: [{dependency-name: x}]`)은 읽지 않는다 — 조용히 건너뛰면 표 밖 ignore 가 초록이다(Grok 레그 실측).
        if (m[1].trim() !== '') throw new Unreadable(`블록 목록이 아닌 ignore 는 읽지 않는다: ${raw.trim()}`)
        if (!eco || !dir) throw new Unreadable(`ignore: 가 package-ecosystem/directory 앞에 있다: ${raw.trim()}`)
        if (out.some((e) => e.eco === eco && e.dir === dir)) throw new Unreadable(`${eco} ${dir} 에 ignore: 가 둘이다(YAML 은 마지막 것만 쓴다)`)
        ignoreIndent = ind
      }
      continue
    }
    if ((m = /^\s*-\s+dependency-name:\s*['"]?([^'"\s]+)['"]?\s*$/.exec(l))) {
      cur = { eco, dir, name: m[1], updateTypes: [], versions: [], keys: new Set() }
      out.push(cur)
      curKey = null
      continue
    }
    if (!cur) throw new Unreadable(`ignore 목록 안의 모르는 줄: ${raw.trim()}`)
    if ((m = /^\s*(update-types|versions):\s*(.*)$/.exec(l))) {
      curKey = m[1] === 'update-types' ? 'updateTypes' : 'versions'
      // 중복 키는 YAML 이 마지막 값을 쓴다 — 이어 붙여 읽으면 Dependabot 과 다른 모양이 된다(Grok 레그 4회차).
      if (cur.keys.has(m[1])) throw new Unreadable(`ignore 항목 ${cur.name} 에 ${m[1]} 가 둘이다`)
      cur.keys.add(m[1])
      if (m[2].trim() !== '') cur[curKey].push(...flowItems(m[2], `${cur.name} ${m[1]}`))
      continue
    }
    if (curKey && /^\s*\[/.test(l)) {
      cur[curKey].push(...flowItems(l, cur.name))
      continue
    }
    if (curKey && (m = /^\s*-\s+(.+)$/.exec(l))) {
      cur[curKey].push(m[1].trim().replace(/^'(.*)'$|^"(.*)"$/, '$1$2'))
      continue
    }
    throw new Unreadable(`ignore 항목 ${cur.name} 의 모르는 줄: ${raw.trim()}`)
  }
  // 부류 닫기 — 키 철자 변형(`ignore :` · `"dependency-name":` · 흐름 맵)을 정규식 하나씩 쫓지 않는다. 주석을 걷은 본문의
  // `dependency-name` 출현 수가 읽은 항목 수와 다르면 어딘가를 못 읽은 것이다(Grok 레그 3회차 실측: 콜론 앞 공백이 rc 0).
  const mentions = lines.filter((x) => !/^\s*#/.test(x)).map(strip).join('\n').match(/dependency-name/g)?.length ?? 0
  if (mentions !== out.length) throw new Unreadable(`dependency-name ${mentions} 회 중 ${out.length} 항목만 읽었다 — 이 가드가 모르는 꼴이다`)
  // 빈 목록(`update-types: []`)은 키가 없는 것과 같은 「(전부)」 모양으로 읽혀 넓어진 줄 모른다 — 모른다(Grok 레그 2회차).
  for (const e of out) {
    for (const k of e.keys) {
      if (!e[k === 'update-types' ? 'updateTypes' : 'versions'].length) throw new Unreadable(`ignore 항목 ${e.name} 의 ${k} 가 비었다`)
    }
  }
  return out
}

export const shapeOf = (e) =>
  [e.updateTypes.length ? `update-types=${e.updateTypes.join(',')}` : '', e.versions.length ? `versions=${e.versions.join(',')}` : '']
    .filter(Boolean)
    .join(' ') || '(전부)'

// ── 사실 읽기 — 읽지 못하면 Unreadable ───────────────────────────────────────
const need = (v, what) => {
  if (v === undefined || v === null || v === '') throw new Unreadable(`${what} 을(를) 읽지 못했다`)
  return v
}
const majorOf = (s, what) => Number(need(/(\d+)/.exec(String(s ?? ''))?.[1], what))
const minorLine = (s, what) => need(/(\d+\.\d+)/.exec(String(s ?? ''))?.[1], what)
const noComments = (t, mark) => String(t).split(/\r?\n/).filter((l) => !l.trimStart().startsWith(mark)).join('\n')

const facts = {
  nodeEnginesMajor: (r) => majorOf(JSON.parse(r('node/package.json')).engines?.node, 'node/package.json engines.node'),
  typesNodeMajor: (r) => majorOf(JSON.parse(r('node/package.json')).devDependencies?.['@types/node'], "node/package.json devDependencies['@types/node']"),
  undiciRange: (r) => need(JSON.parse(r('node/package.json')).dependencies?.undici, 'node/package.json dependencies.undici'),
  // 요청을 내장 fetch 로 보내고 undici 에서는 그 dispatcher(Agent · EnvHttpProxyAgent)만 가져오는가 — node/src 전체에서 'undici' 지정자가 나오는 자리는
  // connect-pool.ts 의 `import { Agent, EnvHttpProxyAgent } from 'undici'` 하나뿐이어야 한다. connect-pool.ts 만 보면 auth.ts · admin/http.ts 가
  // undici 의 fetch 로 옮겨도 초록이었다(Cursor Bugbot, #1528). 어긋난 자리를 한 줄로 돌려준다(없으면 null).
  // 규칙은 주석을 해석하지 않는다 — 따옴표로 감싼 'undici'(또는 "undici", `import(\`undici\`)`)는 주석이든 코드든 node/src
  // 전체에 그 한 줄만 있어야 한다. 주석을 정규식으로 걷거나 주석 줄을 건너뛰면 문자열 속 "/*" · `*/ import …` 줄이 import 를
  // 숨겼다(Grok 레그 · Cursor Bugbot). 주석에 그 낱말을 쓸 때는 따옴표 대신 백틱으로 쓴다.
  // ⚠️ 안전 쪽으로 빨갛다 — 큰따옴표 · 줄 나눔이 들어간 Agent import, 문자열 속 'undici' 도 「다시 판정」이다.
  undiciOffAgent: (r) => {
    const files = r.list('node/src').filter((f) => /\.(m|c)?[jt]sx?$/.test(f))
    if (!files.includes('node/src/connect-pool.ts')) throw new Unreadable('node/src/connect-pool.ts 가 목록에 없다')
    let agent = 0
    for (const f of files) {
      for (const m of r(f).matchAll(/^.*(['"]undici(\/[^'"]*)?['"]|(import|require)\s*\(\s*`undici).*$/gm)) {
        const line = m[0].trim()
        if (f === 'node/src/connect-pool.ts' && /^import\s*(type\s*)?\{\s*Agent,\s*EnvHttpProxyAgent\s*\}\s*from\s*'undici'\s*;?\s*(\/\/.*)?$/.test(line)) agent++
        else return `${f}: ${line}`
      }
    }
    return agent === 1 ? null : `node/src/connect-pool.ts 의 \`import { Agent, EnvHttpProxyAgent } from 'undici'\` 가 ${agent}개다`
  },
  dotnetTfms: (r) => {
    const t = dotnetTfms(r('dotnet/Directory.Build.props'))
    if (!t.length) throw new Unreadable('dotnet/Directory.Build.props 의 TargetFramework(s) 를 읽지 못했다')
    return t
  },
  rubyFloor: (r) => need(/required_ruby_version\s*=\s*["']>=\s*(\d+\.\d+)/.exec(r('ruby/keycloak-sdk.gemspec'))?.[1], 'ruby/keycloak-sdk.gemspec required_ruby_version(>= X.Y)'),
  rubyMatrix: (r) => {
    const t = noComments(r('.github/workflows/ruby-ci.yml'), '#')
    const lists = [...t.matchAll(/^\s*ruby:\s*\[([^\]]*)\]/gm)].map((m) => m[1].split(',').map((s) => s.trim().replace(/^['"]|['"]$/g, '')))
    if (!lists.length) throw new Unreadable('.github/workflows/ruby-ci.yml 의 `ruby: [...]` 매트릭스를 읽지 못했다')
    return [...new Set(lists.flat())]
  },
  gemCap: (r, gem) => {
    const t = noComments(r('ruby/Gemfile'), '#')
    const line = new RegExp(`^\\s*gem\\s+["']${gem}["'](.*)$`, 'm').exec(t)
    return line ? /["']<\s*([\d.]+)["']/.exec(line[1])?.[1] ?? null : null
  },
  rustCrateLine: (r) => minorLine(/^keycloak\s*=\s*\{[^}]*version\s*=\s*"~?([^"]+)"/m.exec(r('rust/Cargo.toml'))?.[1], 'rust/Cargo.toml 의 keycloak version'),
  rustCrateMajor: (r) => Number(need(/^version\s*=\s*"(\d+)\./m.exec(r('rust/Cargo.toml'))?.[1], 'rust/Cargo.toml 의 package version')),
  // 선언이 정확히 하나일 때만 읽는다 — 표([dependencies.x]) · target 별 선언이 더 있으면 첫 줄이 실제 판이라는 보장이 없다.
  rustDep: (r, name) => {
    const t = noComments(r('rust/Cargo.toml'), '#')
    const n = [...t.matchAll(new RegExp(`^\\s*(?:"?${name}"?\\s*[=.]|\\[[^\\]]*dependencies\\."?${name}"?\\])`, 'gm'))].length
    if (n !== 1) throw new Unreadable(`rust/Cargo.toml 의 ${name} 선언이 ${n}개다(하나여야 읽는다)`)
    return need(new RegExp(`^${name}\\s*=\\s*(?:\\{[^}]*?version\\s*=\\s*)?"([^"]+)"`, 'm').exec(t)?.[1], `rust/Cargo.toml 의 ${name} version`)
  },
  serverPins: (r) => {
    const pins = []
    const it = r('rust/tests/integration_test.rs')
    pins.push(['rust/tests/integration_test.rs', need(/GenericImage::new\(\s*"quay\.io\/keycloak\/keycloak"\s*,\s*"(\d+\.\d+)[^"]*"/.exec(it)?.[1], 'rust/tests/integration_test.rs 의 keycloak 이미지 태그')])
    for (const f of ['harness/docker-compose.yml', 'harness/install/compose.install.yml']) {
      pins.push([f, need(/^\s*image:\s*quay\.io\/keycloak\/keycloak:(\d+\.\d+)/m.exec(r(f))?.[1], `${f} 의 keycloak 이미지 태그`)])
    }
    return pins
  },
}

const lt = (a, b) => {
  const [x, y] = [a, b].map((s) => s.split('.').map(Number))
  return x[0] - y[0] || x[1] - y[1]
}
const MAJOR = 'update-types=version-update:semver-major'
const MINOR_MAJOR = 'update-types=version-update:semver-minor,version-update:semver-major'

// 조인 — `check(read)` 는 문제가 없으면 null, 있으면 무엇이 움직였고 무엇을 할지 한 줄.
const ruby33 = (r) => {
  const floor = facts.rubyFloor(r)
  const matrix = facts.rubyMatrix(r)
  if (lt(floor, '3.3') < 0 || matrix.includes('3.2')) return null
  return `해제 조건 충족 — gemspec 하한 ${floor} · ruby-ci 매트릭스에 3.2 없음. 이 ignore 와 Gemfile 의 상한을 함께 지운다`
}
const net8 = (r) => (facts.dotnetTfms(r).includes('net8.0') ? null : `해제 조건 충족 — 타깃(${facts.dotnetTfms(r).join(';')})에 net8.0 이 없다. 이 ignore 를 지운다`)
export const JOINS = {
  'npm /node @types/node': {
    shape: MAJOR,
    check: (r) => {
      const [e, t] = [facts.nodeEnginesMajor(r), facts.typesNodeMajor(r)]
      return e === t ? null : `engines 하한 Node ${e} 와 @types/node ^${t} 가 갈렸다 — @types/node 를 engines 하한 메이저로 옮긴다(ignore 는 그대로)`
    },
  },
  // undici 8 의 Agent 는 Node 22·24 내장 fetch 가 거절하고 Node 26 은 받는다(#1519 CI). ignore 의 전제는 셋이다 — 하한 < 26 ·
  // 범위가 7 메이저 하나(`^7 || ^8` 은 이미 8 을 들인다 — Grok 레그) · undici 에서 dispatcher(Agent · EnvHttpProxyAgent — 8 의 것은 둘 다 거절된다)만 가져와 내장 fetch 에 넘긴다.
  'npm /node undici': {
    shape: MAJOR,
    check: (r) => {
      const e = facts.nodeEnginesMajor(r)
      if (e >= 26) return `해제 조건 충족 — engines 하한 Node ${e}. 하한 Node 로 connect-timeout 시험을 다시 재고 이 ignore 를 지운다`
      const range = facts.undiciRange(r)
      if (!/^\^7(\.\d+){0,2}$/.test(range)) return `undici 범위 "${range}" 가 ^7 하나가 아니다 — ignore(메이저)의 전제가 움직였다. Node 22·24 내장 fetch 와 함께 다시 판정한다`
      const off = facts.undiciOffAgent(r)
      return off ? `undici 를 내장 fetch 의 dispatcher(Agent · EnvHttpProxyAgent) 말고도 쓴다 — ${off}. ignore 의 이유가 바뀌었을 수 있다. 다시 판정한다` : null
    },
  },
  'nuget /dotnet Microsoft.Extensions.DependencyInjection.Abstractions': { shape: MAJOR, check: net8 },
  'bundler /ruby parallel': {
    shape: MAJOR,
    // 상한은 정확히 `< 2` 다 — 2.x 가 Ruby 3.3 을 요구한다는 것이 ignore 의 이유라 `< 3` 은 같은 이유가 아니다(Grok 레그 실측).
    check: (r) => {
      const why = ruby33(r)
      if (why) return why
      const cap = facts.gemCap(r, 'parallel')
      return cap === '2' ? null : `ruby/Gemfile 의 parallel 상한이 ${cap ? `< ${cap}` : '없다'} — ignore(메이저)는 \`< 2\` 의 거울이다(둘을 함께 둔다/지운다)`
    },
  },
  'bundler /ruby simplecov': {
    shape: 'versions=>= 1.3',
    check: (r) => {
      const why = ruby33(r)
      if (why) return why
      const cap = facts.gemCap(r, 'simplecov')
      return cap === '1.3' ? null : `ruby/Gemfile 의 simplecov 상한이 ${cap ? `< ${cap}` : '없다'} — ignore(>= 1.3)와 같은 경계여야 한다`
    },
  },
  'cargo /rust keycloak': {
    shape: MINOR_MAJOR,
    check: (r) => {
      const crate = facts.rustCrateLine(r)
      const off = facts.serverPins(r).filter(([, v]) => v !== crate)
      return off.length ? `크레이트 keycloak ~${crate} 와 서버 핀이 갈렸다(${off.map(([f, v]) => `${f}=${v}`).join(' · ')}) — 서버 라인을 올리는 PR 이 크레이트도 함께 올린다` : null
    },
  },
  // 메이저를 올리면 공개 표면의 `Jwk` 가 다른 타입이 된다 — 크레이트가 1.x 이고 그 타입을 재노출하는 동안만 막는다.
  'cargo /rust jsonwebtoken': {
    shape: MAJOR,
    check: (r) => {
      const [crate, dep] = [facts.rustCrateMajor(r), facts.rustDep(r, 'jsonwebtoken')]
      if (!/^11(\.|$)/.test(dep)) return `jsonwebtoken 이 "${dep}" 로 옮겨졌다 — rust 2.0 에 싣는 변경이면 이 ignore 와 rsa ignore 를 함께 지운다(1.x 면 공개 \`Jwk\` 가 깨진다)`
      if (crate !== 1) return `해제 조건 충족 — 크레이트 ${crate}.x. jsonwebtoken 12 와 rsa 0.10 을 이 메이저에 싣고 두 ignore 를 지운다`
      return /^pub use jsonwebtoken::jwk::Jwk;/m.test(r('rust/src/lib.rs')) ? null : 'rust/src/lib.rs 가 `jsonwebtoken::jwk::Jwk` 를 재노출하지 않는다 — 공개 표면에서 빠졌으면 메이저를 막을 이유가 없다. 다시 판정한다'
    },
  },
  'cargo /rust rsa': {
    shape: MINOR_MAJOR,
    check: (r) => {
      const [jwt, rsa] = [facts.rustDep(r, 'jsonwebtoken'), facts.rustDep(r, 'rsa')]
      return /^11(\.|$)/.test(jwt) && /^0\.9(\.|$)/.test(rsa) ? null : `jsonwebtoken "${jwt}" · rsa "${rsa}" — 둘은 함께 오른다(11 ↔ 0.9 · 12 ↔ 0.10). 둘 다 올렸으면 두 ignore 를 지운다`
    },
  },
}

// 조인하지 않는 ignore — 이유 한 줄. 모양도 고정한다(넓히면 이 판정을 다시 한다).
export const NO_JOIN = {
  'maven /java commons-codec:commons-codec': { shape: '(전부)', why: '해제 조건이 RESTEasy 가 선언한 판이다 — mvn 의존 해석(네트워크)으로만 읽힌다(명령은 ignore 주석)' },
  'gradle /kotlin commons-codec:commons-codec': { shape: '(전부)', why: '위 maven 항목과 같은 핀 · 같은 조건' },
  'gradle /kotlin org.jetbrains.kotlin:kotlin-stdlib': { shape: MINOR_MAJOR, why: 'languageVersion ↔ 전이 stdlib 은 check-versions.mjs 「소비자 하한 정합」이 잰다' },
  'gradle /kotlin jvm': { shape: 'versions=>=2.5.0', why: '해제 조건이 외부(CodeQL 의 Kotlin 지원 상한)다' },
  'gradle /kotlin org.jetbrains.kotlin:kotlin-test-junit5': { shape: 'versions=>=2.5.0', why: 'KGP 와 같은 외부 조건' },
  'github-actions / dtolnay/rust-toolchain': { shape: '(전부)', why: '무조건 — ref 가 브랜치라 자동 범프가 구조적으로 틀린다' },
  'github-actions / pypa/gh-action-pypi-publish': { shape: '(전부)', why: '무조건 — ref 가 브랜치(안정성 채널)다' },
}

export function verdict(yamlText, read) {
  const entries = parseIgnores(yamlText)
  const problems = []
  const seen = new Set()
  let joined = 0
  for (const e of entries) {
    const key = `${e.eco} ${e.dir} ${e.name}`
    if (seen.has(key)) problems.push(`${key} — 같은 ignore 가 둘이다`)
    seen.add(key)
    const row = JOINS[key] ?? NO_JOIN[key]
    if (!row) {
      problems.push(`${key} — 분류되지 않은 ignore. scripts/check-dependabot-ignores.mjs 의 JOINS(해제 조건을 잰다) 또는 NO_JOIN(못 재는 이유)에 둔다`)
      continue
    }
    if (shapeOf(e) !== row.shape) {
      problems.push(`${key} — 모양이 바뀌었다(${row.shape} → ${shapeOf(e)}). 판정을 다시 하고 표를 고친다`)
      continue
    }
    if (JOINS[key]) {
      joined++
      const why = JOINS[key].check(read)
      if (why) problems.push(`${key} — ${why}`)
    }
  }
  for (const key of [...Object.keys(JOINS), ...Object.keys(NO_JOIN)]) {
    if (!seen.has(key)) problems.push(`${key} — 표에는 있는데 dependabot.yml 에 그 ignore 가 없다. 표의 행을 지운다`)
  }
  return { total: entries.length, joined, problems }
}

// ── 갱신 대상(`--langs`) ─────────────────────────────────────────────────────────
// 언어 디렉터리마다 생태계 블록이 있는가 — scripts/test/test-lang-universe.sh 가 이 출력(`covered <언어>`)을 트리의 언어
// 집합과 대조한다. 블록이 없는 언어는 dependabot 이 의존을 한 번도 올리지 않는데, 그것은 PR 이 **오지 않는** 것이라 아무
// CI 도 빨개지지 않는다. 루트(`/` — github-actions)는 언어가 아니라 뺀다. 그 밖의 모양(`directories:`)은 모른다.
// `open-pull-requests-limit: 0` 은 버전 갱신을 끈다 — 블록이 있어도 세지 않는다(Grok 레그).
export function updateLangs(yamlText) {
  const blocks = []
  let cur = null
  const lines = String(yamlText).split(/\r?\n/).filter((raw) => !/^\s*#/.test(raw)).map((raw) => raw.replace(/\s+#.*$/, ''))
  for (const l of lines) {
    let m
    if ((m = /^\s*-\s+package-ecosystem:\s*(\S+)/.exec(l))) blocks.push((cur = { eco: m[1], dirs: [], off: false }))
    else if (!cur) continue
    else if (/^\s*directories\s*:/.test(l)) throw new Unreadable(`${cur.eco}: directories: 는 이 가드가 언어로 펴지 않는다`)
    else if ((m = /^\s*directory\s*:\s*['"]?([^'"\s]+)['"]?\s*$/.exec(l))) cur.dirs.push(m[1])
    else if (/^\s*open-pull-requests-limit\s*:\s*['"]?0['"]?\s*$/.test(l)) cur.off = true
  }
  // 부류 닫기 — 키 순서(`- directory:` 가 먼저) · 흐름 맵(`- {package-ecosystem: …}`) 따위를 꼴마다 쫓지 않는다. 주석을 걷은
  // 본문의 `package-ecosystem` 출현 수가 읽은 블록 수와 다르면 어딘가를 못 읽은 것이다.
  const mentions = lines.join('\n').match(/package-ecosystem/g)?.length ?? 0
  if (mentions !== blocks.length) throw new Unreadable(`package-ecosystem ${mentions} 회 중 ${blocks.length} 블록만 읽었다 — 이 가드가 모르는 꼴이다`)
  const langs = []
  for (const b of blocks) {
    // 키가 겹치면 YAML 은 마지막 값을 쓴다 — 하나를 골라 읽으면 Dependabot 과 다른 디렉터리를 센다.
    if (b.dirs.length !== 1) throw new Unreadable(`${b.eco} 블록의 directory: 가 ${b.dirs.length} 개다`)
    const dir = b.dirs[0]
    if (dir === '/' || b.off) continue
    // 언어 안의 하위 모듈(`/go/integration` — 시험 전용 모듈)은 읽되 언어로 세지 않는다 — 그 블록만 있는 언어는 최상위
    // 매니페스트가 갱신되지 않으니 덮인 것이 아니다(세지 않으면 test-lang-universe.sh 가 빠진 언어로 운다).
    if (/^\/[A-Za-z0-9_-]+(\/[A-Za-z0-9_-]+)+\/?$/.test(dir)) continue
    const d = /^\/([A-Za-z0-9_-]+)\/?$/.exec(dir)
    if (!d) throw new Unreadable(`${b.eco}: directory ${dir} 는 최상위 언어 디렉터리가 아니다`)
    langs.push(d[1])
  }
  return [...new Set(langs)].sort()
}

function main() {
  if (process.argv[2] === '--langs') {
    if (process.argv.length > 4) {
      console.error('UNREADABLE: --langs 는 루트 하나만 받는다')
      process.exit(2)
    }
    const root = process.argv[3] ?? join(dirname(fileURLToPath(import.meta.url)), '..')
    try {
      for (const id of updateLangs(readFileSync(join(root, '.github/dependabot.yml'), 'utf8'))) console.log(`covered ${id}`)
    } catch (e) {
      console.error(`UNREADABLE: ${e.message}`)
      process.exit(2)
    }
    return
  }
  const root = process.argv[2] ?? join(dirname(fileURLToPath(import.meta.url)), '..')
  const read = (p) => {
    try {
      return readFileSync(join(root, p), 'utf8')
    } catch (e) {
      throw new Unreadable(`${p} 읽기 실패: ${e.code ?? e.message}`)
    }
  }
  // 디렉터리 아래 파일 전부(루트 기준 `/` 경로). 비었거나 못 읽으면 Unreadable — 빈 목록을 「어긋난 자리 없음」으로 읽지 않는다.
  read.list = (dir) => {
    let out
    try {
      out = readdirSync(join(root, dir), { recursive: true, withFileTypes: true })
        .filter((d) => d.isFile())
        .map((d) => relative(root, join(d.parentPath ?? d.path, d.name)).split(sep).join('/'))
    } catch (e) {
      throw new Unreadable(`${dir} 목록 실패: ${e.code ?? e.message}`)
    }
    if (!out.length) throw new Unreadable(`${dir} 에 파일이 없다`)
    return out
  }
  let v
  try {
    v = verdict(read('.github/dependabot.yml'), read)
  } catch (e) {
    console.error(`UNREADABLE: ${e.message}`)
    process.exit(2)
  }
  if (v.total === 0) {
    console.error('UNREADABLE: dependabot.yml 에서 ignore 를 하나도 읽지 못했다 — 공허한 초록을 내지 않는다')
    process.exit(2)
  }
  if (v.problems.length) {
    for (const p of v.problems) console.error(`FAIL: ${p}`)
    process.exit(1)
  }
  console.log(`OK: ignore ${v.total}건 — 조인 ${v.joined}건 · 사유 ${v.total - v.joined}건`)
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) main()
