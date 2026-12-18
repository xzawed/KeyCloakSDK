#!/usr/bin/env node
// 문서-소스 드리프트 가드. 산문을 읽지 않는다 — HTML 주석 앵커가 선언한 좌표만
// 읽고 값은 빌드 파일에서 추출해 대조한다. 기대값을 이 스크립트에 적지 않으므로
// 가드 자신은 드리프트할 수 없다.
import { execFileSync } from 'node:child_process'
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs'
import { join, resolve, relative, dirname } from 'node:path'
import * as ledger from './lib/changelog-ledger.mjs'
import { dotnetTfms } from './lib/dotnet-tfm.mjs'

// .superpowers는 gitignore된 작업 스크래치(실제 문서가 아님). .venv/venv/site-packages는
// 파이썬 가상환경(+ 그 안의 vendored 서드파티 패키지)이라 실제 문서가 아니다 — 이게 없으면
// python/.venv/Lib/site-packages/**의 README/NOTICE가 검사 5(링크)에 걸려 거짓 경고를 낸다.
const SKIP = new Set([
  '.git',
  'node_modules',
  'vendor',
  'target',
  'build',
  'dist',
  '.gradle',
  '.superpowers',
  '.venv',
  'venv',
  'site-packages',
])
// scripts/test/fixtures/**는 가드 자신의 테스트 입력이다 — 그 안의 source= 경로는
// 격리된 임시 디렉터리(테스트가 mktemp로 만드는) 기준 상대경로라 저장소 루트를
// 걸을 때 해석 대상이 아니다. 이름이 아니라 정확한 상대경로로 제외해야
// ruby/spec/fixtures 같은 무관한 "fixtures" 디렉터리까지 함께 가리지 않는다.
const SKIP_PATHS = new Set(['scripts/test/fixtures'])
const MAX_PROP_HOPS = 10 // 순환/장기 속성 체인이 무한루프하지 않도록 하는 반복 상한.
// docs/ 문서 지도. 검사 6(제외 대상)과 검사 9(대조 주체) 둘 다 참조하므로 여기 둔다.
const DOCS_MAP = 'docs/README.md'
// 지도 마지막 칸의 최소 길이(공백·구분자 제외). 품질은 못 보지만 공백/한 단어는 잡는다.
const MIN_INSIGHT_CHARS = 20

// argv 파싱: 위치 인자(루트 경로)와 플래그(--strict·--min-facts=N·--min-anchors=M)를
// 서로 완전히 독립적으로 파싱한다. `process.argv[2]`를 무조건 루트로 가정하면
// `--strict`가 위치 인자 자리에 오는 가장 자연스러운 호출(`check-docs.mjs --strict`,
// 명시적 `.` 없이)에서 그 문자열 자체가 존재하지 않는 디렉터리 경로로 오인되어
// ENOENT로 크래시한다 — 검사 4~6을 --strict로 승격하는 다음 단계의 진입점이 바로 이
// 호출형이라 반드시 고쳐야 하는 부비트랩이다. 루트는 "--로 시작하지 않는 첫 인자"
// (기본 '.')이고, 플래그는 등장 위치와 무관하게 인식된다 — 아래 다섯 호출형이 전부
// 동일하게 동작해야 한다: `check-docs.mjs` · `check-docs.mjs .` · `check-docs.mjs --strict` ·
// `check-docs.mjs . --strict` · `check-docs.mjs --strict .`
let rootArg = null
let STRICT = false
let MIN_FACTS = 0
let MIN_ANCHORS = 0
// 검사 10의 공허함 방어 — 링크 표기가 바뀌어 추출이 0건이 되면 "불일치 0"이 통과로 보인다.
let MIN_ANCHOR_LINKS = 0
// 검사 10c(아카이브 blob 참조)의 같은 방어. 기본 0 = 미적용이라 픽스처에 영향이 없다.
let MIN_BLOB_REFS = 0
// 검사 11(선언된 파생 계수)의 같은 방어. ⚠️ **상수로 두면 안 된다** — 실측(2026-09-06):
// 상수 하한으로 처음 구현했더니 앵커가 0개인 픽스처가 전부 빨개져 자가테스트 75건이
// 깨졌다. required 체크 안이라 그대로 나갔으면 모든 PR 이 막혔을 자리다.
let MIN_COUNT_ANCHORS = 0
for (const arg of process.argv.slice(2)) {
  if (arg === '--strict') {
    STRICT = true
  } else if (/^--min-facts=\d+$/.test(arg)) {
    MIN_FACTS = Number(arg.slice('--min-facts='.length))
  } else if (/^--min-anchors=\d+$/.test(arg)) {
    MIN_ANCHORS = Number(arg.slice('--min-anchors='.length))
  } else if (/^--min-anchor-links=\d+$/.test(arg)) {
    MIN_ANCHOR_LINKS = Number(arg.slice('--min-anchor-links='.length))
  } else if (/^--min-blob-refs=\d+$/.test(arg)) {
    MIN_BLOB_REFS = Number(arg.slice('--min-blob-refs='.length))
  } else if (/^--min-count-anchors=\d+$/.test(arg)) {
    MIN_COUNT_ANCHORS = Number(arg.slice('--min-count-anchors='.length))
  } else if (!arg.startsWith('--') && rootArg === null) {
    rootArg = arg
  }
}
// --strict 없으면 검사 4~6(예방적 — 아직 실제 드리프트가 관측된 적 없음)은 경고만 남기고
// 종료코드는 살린다. repo-hygiene.yml은 브랜치 필터 없는 on:push라 즉시 fail-closed로 켜면
// 모든 Dependabot 브랜치가 동시에 빨개진다 — 한 사이클 관찰 후 CI가 --strict를 붙여 승격한다.
// --min-facts/--min-anchors는 기본 0(=미적용, 픽스처 영향 없음)이라 opt-in이다 — CI(doc-facts
// 잡)만 저장소 루트의 실측 하한(현재 14/4)을 명시로 전달해, 앵커나 그 표를 통째로 지워도
// (=검사 자체가 조용히 사라져도) exit 0으로 새지 않게 한다.
const ROOT = resolve(rootArg ?? '.')
const warnings = []

// ⚠️ **git 이 무시하는 미추적 경로는 저장소 문서가 아니다** — CI 의 깨끗한 체크아웃에는 없고 로컬 주 작업 트리에서만
// 게이트를 빨갛게 한다(실측 2026-11-15: 하네스 보고서 · .pytest_cache · IDE 도구 상태 10건). 이름 SKIP 에 하나씩
// 더하는 대신 git 에 묻는다. 무시되지 않은 미추적 문서(아직 add 하지 않은 새 문서)와 강제로 추적한 파일은 그대로 본다.
// git 이 아니거나 실패하면(자가테스트의 픽스처 트리) 거르지 않는다 — 더 많이 보는 쪽이다. `--directory` 라 통째로
// 무시된 디렉터리는 끝이 `/` 인 한 줄로 온다.
const GIT_IGNORED = (() => {
  try {
    const out = execFileSync(
      'git',
      ['-C', ROOT, 'ls-files', '--others', '--ignored', '--exclude-standard', '--directory', '-z'],
      { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'], maxBuffer: 64 * 1024 * 1024 },
    )
    return new Set(out.split('\0').filter(Boolean))
  } catch {
    return new Set()
  }
})()

function walkFiles(dir, matches, out = []) {
  for (const name of readdirSync(dir)) {
    if (SKIP.has(name)) continue
    const p = join(dir, name)
    const rel = relative(ROOT, p).replace(/\\/g, '/')
    if (SKIP_PATHS.has(rel)) continue
    const isDir = statSync(p).isDirectory()
    if (GIT_IGNORED.has(isDir ? `${rel}/` : rel)) continue
    if (isDir) walkFiles(p, matches, out)
    else if (matches(name)) out.push(p)
  }
  return out
}
function hasFile(dir, name) {
  try {
    return statSync(join(dir, name)).isFile()
  } catch {
    return false
  }
}
function walk(dir) {
  return walkFiles(dir, (name) => name.endsWith('.md'))
}

// "org.example:alpha" -> "1.2.3"
function fromGradle(t) {
  const m = new Map()
  for (const x of t.matchAll(/["']([\w.\-]+:[\w.\-]+):([\w.\-]+)["']/g)) m.set(x[1], x[2])
  return m
}

// 단일 pom 텍스트에서 <tag>value</tag> 형태의 leaf 프로퍼티를 전부 뽑는다(구조 태그도
// 섞여 들어오지만 해가 없다 — 실제 조회는 ${...} 참조가 명시한 키만 사용한다).
function parsePomProps(t) {
  const props = new Map()
  for (const x of t.matchAll(/<([\w.\-]+)>([^<>]+)<\/\1>/g)) props.set(x[1], x[2].trim())
  return props
}
function parsePomDependencies(t) {
  const deps = []
  for (const d of t.matchAll(/<dependency>([\s\S]*?)<\/dependency>/g)) {
    const g = /<groupId>([^<]+)<\/groupId>/.exec(d[1])
    const a = /<artifactId>([^<]+)<\/artifactId>/.exec(d[1])
    const v = /<version>([^<]+)<\/version>/.exec(d[1])
    if (!g || !a || !v) continue
    deps.push({ groupId: g[1].trim(), artifactId: a[1].trim(), version: v[1].trim() })
  }
  return deps
}
// 값 전체가 정확히 "${name}"이면 속성으로 치환한다. 그 결과가 다시 "${other}"이면
// 재귀적으로 더 따라간다(전이적 속성 참조) — 순환 정의가 있어도 MAX_PROP_HOPS에서
// 멈추므로 무한루프하지 않는다. 끝내 못 찾으면(선언되지 않은 속성) 원래의
// "${name}" 문자열을 그대로 반환한다 — 호출부가 이를 "미해결"로 감지해 에러 처리한다.
function resolveProp(raw, props) {
  let v = raw
  for (let hop = 0; hop < MAX_PROP_HOPS; hop++) {
    const m = /^\$\{([\w.\-]+)\}$/.exec(v)
    if (!m) break
    const next = props.get(m[1])
    if (next === undefined || next === v) break
    v = next
  }
  return v
}
// 앵커가 가리키는 pom.xml에서 위로(부모 방향) 올라가며 리액터의 꼭대기를 찾는다 —
// 조상 디렉터리에도 pom.xml이 있는 동안은 계속 올라간다(ROOT 밖으로는 나가지 않는다).
// 이렇게 해야 앵커가 부모 pom(java/pom.xml)을 가리키든 자식 모듈 pom
// (java/keycloak-sdk-admin/pom.xml)을 가리키든 같은 전체 리액터를 찾는다.
function findReactorRoot(pomAbsPath) {
  let dir = dirname(pomAbsPath)
  while (dir !== ROOT) {
    const parent = dirname(dir)
    if (parent === dir) break // 파일시스템 루트
    if (!hasFile(parent, 'pom.xml')) break // 더 위엔 pom.xml이 없다 — 리액터 경계
    dir = parent
  }
  return dir
}
// pom.xml 소스는 단일 파일이 아니라 "리액터"로 취급한다 — 리액터 꼭대기부터
// 그 아래 모든 pom.xml(부모+자식 모듈)에서 프로퍼티와 dependency를 함께 모은다.
// 부모가 <properties>만 선언하고 자식이 <dependency>만 선언하는 실제 Maven
// 멀티모듈 레이아웃에서도, 앵커가 어느 모듈의 pom.xml을 가리키든 해석되게 하기 위함이다.
//
// 단, 이 reactor-wide 병합은 "같은 좌표를 서로 다른 pom이 서로 다른 값으로
// 선언"하는 경우까지 조용히 하나를 골라선 안 된다 — 그러면 어느 pom이 이겼는지가
// 파일시스템 순회 순서에 좌우되는 조용한 오답(거짓 PASS 또는 거짓 FAIL)이 된다.
// 그래서 병합 도중 같은 좌표에 대해 이미 확정한 버전과 다른 버전을 만나면 그
// 자리에서 즉시 던진다 — 좌표·양쪽 버전·양쪽 pom 경로를 모두 명시해 호출부
// (extract()의 try/catch)가 "소스 추출 실패" 에러로 fail-closed 처리하게 한다.
// 동일한 값을 여러 pom이 반복 선언하는 것은 정상이며 에러가 아니다.
function fromPomReactor(pomAbsPath) {
  const root = findReactorRoot(pomAbsPath)
  const files = new Set([pomAbsPath, ...walkFiles(root, (name) => name === 'pom.xml')])
  return fromPomEntries(
    [...files].map((f) => ({ rel: relative(ROOT, f).replace(/\\/g, '/'), text: readFileSync(f, 'utf8') })),
  )
}
// 리액터의 pom 텍스트들(`{ rel, text }`)에서 좌표 → 해석된 버전. 디스크(위)와 태그의 blob(kind=compat) 이 함께 쓴다.
function fromPomEntries(entries) {
  const props = new Map()
  for (const { text } of entries) for (const [k, v] of parsePomProps(text)) props.set(k, v)
  const resolved = new Map() // "groupId:artifactId" -> { version, rel } — 충돌 보고용으로 출처 pom도 함께 기억한다.
  for (const { rel, text } of entries) {
    for (const dep of parsePomDependencies(text)) {
      const coord = `${dep.groupId}:${dep.artifactId}`
      const ver = resolveProp(dep.version, props)
      const prev = resolved.get(coord)
      if (prev && prev.version !== ver) {
        throw new Error(
          `좌표 '${coord}' 가 리액터 안에서 서로 다른 pom에 의해 다른 버전으로 선언됨: ${prev.version} (${prev.rel}) vs ${ver} (${rel}) — 어느 쪽이 진실인지 가드가 임의로 고를 수 없다`,
        )
      }
      resolved.set(coord, { version: ver, rel })
    }
  }
  const m = new Map()
  for (const [coord, { version }] of resolved) m.set(coord, version)
  return m
}
function fromPackageJson(t) {
  const j = JSON.parse(t)
  const m = new Map()
  for (const sec of ['dependencies', 'devDependencies']) {
    for (const [k, v] of Object.entries(j[sec] ?? {})) m.set(k, v)
  }
  return m
}
// package-lock.json은 선언된 범위(^6 등)가 아니라 실제로 설치되는 해석된 버전을
// 돌려준다(npm v7+ lockfileVersion 2/3의 평탄화된 packages 맵).
function fromPackageLock(t) {
  const j = JSON.parse(t)
  const m = new Map()
  for (const [key, info] of Object.entries(j.packages ?? {})) {
    if (!key.startsWith('node_modules/')) continue
    const name = key.slice('node_modules/'.length)
    if (name.includes('node_modules/')) continue // 중첩 전이 의존성 경로는 스킵(최상위만)
    if (info && typeof info.version === 'string') m.set(name, info.version)
  }
  return m
}
function fromCsproj(t) {
  const m = new Map()
  for (const x of t.matchAll(/<PackageReference\s+Include="([^"]+)"\s+Version="([^"]+)"/g)) m.set(x[1], x[2])
  return m
}

// composer.json의 "vendor/package" -> 버전 범위 문자열(예: "^7.1"·"~2.7"·"0.42.0"). `require`와
// `require-dev`를 병합한다 — 표의 행이 개발전용 좌표(phpunit 등)를 가리키는 경우도 같은 맵에서
// 해석되게 하려는 것뿐, 이 맵 자체가 두 절을 구분하지는 않는다(동일 좌표가 양쪽에 동시에
// 선언되는 경우는 실전에서 없음 — 있다면 뒤 절의 값이 앞을 덮어써 조용히 하나만 남는다).
// JSON이라 파싱은 안전하고, 파일에 비ASCII 설명 문자열이 섞여 있어 항상 UTF-8로 읽는다.
function fromComposer(t) {
  const j = JSON.parse(t)
  const m = new Map()
  for (const sec of ['require', 'require-dev']) {
    for (const [k, v] of Object.entries(j[sec] ?? {})) m.set(k, v)
  }
  return m
}

// Cargo.toml의 [dependencies]/[dev-dependencies](및 그 파생 — 예: target별 조건부 절)
// 섹션에서만 "name" -> 버전 문자열을 뽑는다. [package] 섹션의 `name`/`version`/`edition` 등은
// 크레이트 자신의 메타데이터라 의존성이 아니므로 섹션 헤더를 추적해 배제한다. 두 선언 형태를
// 모두 지원해야 한다 — bare(`name = "=1.2.3"`)와 inline-table
// (`name = { version = "=1.2.3", features = [...] }`, 버전은 `version = "..."` 키가
// 어디 있든 한 줄 안에서 찾는다). TOML 라이브러리 없이 한 줄 단위 정규식으로 충분한 것은
// 이 리포의 Cargo.toml이 각 의존성을 한 줄에 선언하기 때문이다(멀티라인 inline-table은 미지원).
function fromCargo(t) {
  const m = new Map()
  let inDeps = false
  for (const rawLine of t.split(/\r?\n/)) {
    const line = rawLine.trim()
    const section = /^\[([^\]]+)\]$/.exec(line)
    if (section) {
      inDeps = /dependencies/i.test(section[1])
      continue
    }
    if (!inDeps) continue
    const bare = /^([\w-]+)\s*=\s*"([^"]+)"$/.exec(line)
    if (bare) {
      m.set(bare[1], bare[2])
      continue
    }
    const table = /^([\w-]+)\s*=\s*\{.*\bversion\s*=\s*"([^"]+)".*\}$/.exec(line)
    if (table) m.set(table[1], table[2])
  }
  return m
}

// .gemspec의 `spec.add_dependency "name", "range"` / `spec.add_runtime_dependency ...` 행에서
// "name" -> 버전 범위 문자열(예: "~> 2.0")을 뽑는다. `add_development_dependency`는 의도적으로
// 제외한다 — gemspec의 런타임 의존성만 게시된 gem의 설치 그래프(따라서 배포 산출물)에 실리고,
// 개발전용 의존성은 Gemfile 쪽 관심사이기 때문이다.
function fromGemspec(t) {
  const m = new Map()
  for (const x of t.matchAll(/\.add_(?:runtime_)?dependency\s+["']([^"']+)["']\s*,\s*["']([^"']+)["']/g)) {
    m.set(x[1], x[2])
  }
  return m
}

// go.mod의 require 절에서 "module/path" -> "version"을 뽑는다. require 는 두 형태가 모두
// 유효하다 — 단일 줄 `require module/path v1.2.3` 과 괄호 블록 `require (\n\tmodule/path v1.2.3\n)`.
// go mod tidy 가 직접 의존과 // indirect 의존을 서로 다른 require 블록으로 나누는 것이 관례이므로
// **모든** require 블록을 순회해야 한다(한 블록만 보면 간접 의존 좌표가 표에 있어도 "찾지 못함").
// module/go/toolchain/replace/exclude/retract 는 의존성 좌표가 아니므로 무시한다 — 특히
// `go 1.25` 한 줄을 좌표 "go" 로 오인하면 런타임 앵커(RUNTIME.go)와 의존성 맵이 섞이는
// 디코이 버그가 된다(naive 줄 분할 파서가 흔히 빠지는 함정).
// 버전 문자열은 go.mod 원문 그대로 반환한다(선행 `v` 포함, 의사버전
// `v0.0.0-20240101120000-abcdef123456` 도 그대로). 다른 추출기와 같이 정규화는
// normalizeRequirement 에 맡긴다. `// indirect` 주석만 버전 값에서 떼어낸다(맵 키는 남긴다 —
// 문서가 그 좌표를 참조할 수 있으므로; 간접 의존도 핀된 실제 버전이다).
function fromGoMod(t) {
  const m = new Map()
  let inRequire = false
  for (const rawLine of t.split(/\r?\n/)) {
    // 줄 끝 `// ...` 주석을 먼저 떼고 파싱한다 — `// indirect` 가 버전 뒤에 붙는 관례.
    // 모듈 경로는 `//` 를 포함하지 않으므로 첫 `//` 기준 절단이 안전하다.
    const code = rawLine.replace(/\s*\/\/.*$/, '').trim()
    if (!code) continue
    if (inRequire) {
      if (code === ')') {
        inRequire = false
        continue
      }
      const ent = /^(\S+)\s+(\S+)$/.exec(code)
      if (ent) m.set(ent[1], ent[2])
      continue
    }
    // 괄호 블록 시작 — `require (` / `require(` 둘 다 허용(공백 유무).
    if (/^require\s*\($/.test(code)) {
      inRequire = true
      continue
    }
    // 단일 줄 require — 괄호 없는 `require module/path v1.2.3`.
    const single = /^require\s+(\S+)\s+(\S+)$/.exec(code)
    if (single) {
      m.set(single[1], single[2])
      continue
    }
    // module · go · toolchain · replace · exclude · retract · 그 외 지시어는 무시.
  }
  return m
}

// pyproject.toml 의 `[project].dependencies` 와 `[project.optional-dependencies]` 의
// **모든** 그룹을 병합해 "package-name" -> "버전 지정자 원문" 맵을 만든다.
// fromComposer 가 require + require-dev 를 합치는 것과 같은 이유다 — 표 행이 runtime
// 좌표든 dev 좌표든 같은 앵커/맵에서 해석돼야 한다(이 맵 자체가 두 절을 구분하지는
// 않는다).
//
// ⚠️ TOML 라이브러리 없이 섹션·배열 경계를 줄 단위로 추적한다. 이유: 이 파일의 다른
// 추출기도 전부 regex/JSON 이고, 일반 TOML 파서를 들이면 의존성이 늘어난다. 이 리포의
// pyproject 는 의존성을 한 줄에 한 항목으로 쓰므로 그 범위면 충분하다.
//
// ⚠️ 반드시 의존성 배열 **안** 만 본다. 같은 파일의 `classifiers = ["Programming
// Language :: Python :: 3.10"]` 나 `[build-system] requires = ["hatchling"]` 를 스캔하면
// 쓰레기 키가 맵에 들어가 표 행이 조용히 "찾은 것처럼" 통과한다(naive "모든 따옴표
// 문자열" 스캔이 빠지는 함정 — 회귀 테스트에 디코이로 고정).
//
// 항목은 따옴표 문자열 뒤에 `#` 주석이 붙을 수 있다(`"joserfc>=1.7,<2",   # 보안 핵심…`).
// 주석은 따옴표 **밖** 에만 있으므로 먼저 따옴표 내용을 뽑고 그 뒤는 버린다.
// PEP 508 엑스트라(`uvicorn[standard]`)는 배포 이름에 속하지 않으므로 키에서 떼고,
// 환경 마커(`; python_version < '3.11'`)도 값에서 버린다. 지정자 자체는 정규화하지
// 않는다 — `>=7.1,<8` 처럼 쓰인 그대로 돌려주고 대조는 normalizeRequirement 가 한다.
function fromPyproject(t) {
  const m = new Map()
  // 'project' | 'optional' | 'other' — 섹션 밖/미관여 테이블은 other 로 무시.
  let section = 'other'
  let inDepArray = false

  // 따옴표 한 항목을 PEP 508 로 분해해 맵에 넣는다. 지정자 없으면 빈 문자열 값을 남긴다
  // (키는 유지 — "좌표를 찾지 못함" 과 "지정자 없음" 을 구분).
  const addReq = (raw) => {
    // 환경 마커는 `;` 이후 전부 — 마커 안 따옴표는 이미 raw 가 항목 본문이라 첫 `;` 절단이 안전.
    const body = raw.split(';')[0].trim()
    if (!body) return
    // name [extras] version_spec — extras 는 키에서 제외, 지정자는 원문 그대로.
    const ent = /^([\w.-]+)(?:\[[^\]]*\])?\s*(.*)$/.exec(body)
    if (!ent) return
    m.set(ent[1], (ent[2] || '').trim())
  }

  // 한 줄(또는 배열 시작 줄의 `[` 이후 잔여)에서 따옴표 항목만 주워 담는다.
  // ⚠️ 배열 닫는 `]` 는 **따옴표 밖** 에서만 본다 — 항목 안의 PEP 508 extras
  // (`uvicorn[standard]`·`testcontainers[keycloak]`) 가 가진 `]` 를 배열 종료로
  // 오인하면 그 항목 이후가 통째로 잘리고 inDepArray 가 조기 false 가 된다.
  // 또한 환경 마커 안의 작은따옴표(`python_version < '3.11'`) 때문에
  // `["']…["']` 교차 매칭 정규식은 쓸 수 없다 — 연 따옴표와 같은 종류로만 닫는다.
  const absorbQuoted = (fragment) => {
    let i = 0
    while (i < fragment.length) {
      const c = fragment[i]
      if (c === '"' || c === "'") {
        const q = c
        i++
        let content = ''
        while (i < fragment.length && fragment[i] !== q) {
          content += fragment[i]
          i++
        }
        if (i < fragment.length && fragment[i] === q) {
          addReq(content)
          i++ // 닫는 따옴표
        }
        continue
      }
      if (c === ']') return true // 배열 종료(따옴표 밖)
      i++
    }
    return false
  }

  for (const rawLine of t.split(/\r?\n/)) {
    const line = rawLine.trim()
    if (!line || line.startsWith('#')) continue

    const sec = /^\[([^\]]+)\]$/.exec(line)
    if (sec) {
      // 새 테이블이면 열려 있던 배열은 끝(비정상 TOML 이어도 다음 섹션으로 누수 금지).
      inDepArray = false
      if (sec[1] === 'project') section = 'project'
      else if (sec[1] === 'project.optional-dependencies') section = 'optional'
      else section = 'other'
      continue
    }

    if (section === 'other') continue

    if (!inDepArray) {
      // [project] 에서는 dependencies 배열만. classifiers/keywords/authors 등은 무시.
      // [project.optional-dependencies] 에서는 그룹 이름 = [ ... ] 전부(dev/test/… 무관).
      let open = null
      if (section === 'project') open = /^dependencies\s*=\s*\[(.*)$/.exec(line)
      else if (section === 'optional') open = /^[\w.-]+\s*=\s*\[(.*)$/.exec(line)
      if (!open) continue
      inDepArray = true
      if (absorbQuoted(open[1])) inDepArray = false
      continue
    }

    // 배열 본문 — 닫는 ] 단독 줄이거나 항목+].
    if (absorbQuoted(line)) inDepArray = false
  }
  return m
}

function extract(sourceRel) {
  const abs = join(ROOT, sourceRel)
  if (sourceRel.endsWith('pom.xml')) return fromPomReactor(abs)
  return fromText(sourceRel, readFileSync(abs, 'utf8'))
}
// pom 이 아닌 매니페스트 한 장의 텍스트 → 좌표 맵. 작업 트리(위)와 태그의 blob(kind=compat) 이 함께 쓴다.
function fromText(sourceRel, text) {
  if (sourceRel.endsWith('.gradle.kts')) return fromGradle(text)
  if (sourceRel.endsWith('package-lock.json')) return fromPackageLock(text)
  if (sourceRel.endsWith('composer.json')) return fromComposer(text)
  if (sourceRel.endsWith('package.json')) return fromPackageJson(text)
  if (sourceRel.endsWith('.csproj')) return fromCsproj(text)
  if (sourceRel.endsWith('.gemspec')) return fromGemspec(text)
  if (sourceRel.endsWith('Cargo.toml')) return fromCargo(text)
  if (sourceRel.endsWith('go.mod')) return fromGoMod(text)
  if (sourceRel.endsWith('pyproject.toml')) return fromPyproject(text)
  throw new Error(`no extractor for ${sourceRel}`)
}

// 좌표의 **생태계**. 검사 2는 "같은 좌표를 여러 문서가 다르게 주장하는가"를 보는데, 좌표를
// 맨 문자열로만 키하면 이름이 겹치는 **서로 다른 생태계의 패키지**가 충돌한다 — 실측으로
// 걸린 것: npm `testcontainers`(^12)와 cargo `testcontainers`(0.28.0)는 이름만 같고 아무
// 관계도 없는데 "문서마다 다름"으로 오탐이 났다. 생태계를 키에 넣어 그 부류를 분리한다.
// ⚠️ 같은 생태계 안의 충돌은 그대로 잡힌다(그게 이 검사의 존재 이유다).
function ecosystemOf(sourceRel) {
  if (sourceRel.endsWith('pom.xml') || sourceRel.endsWith('.gradle.kts')) return 'maven'
  if (sourceRel.endsWith('package.json') || sourceRel.endsWith('package-lock.json')) return 'npm'
  if (sourceRel.endsWith('composer.json')) return 'composer'
  if (sourceRel.endsWith('.csproj')) return 'nuget'
  if (sourceRel.endsWith('.gemspec')) return 'rubygems'
  if (sourceRel.endsWith('Cargo.toml')) return 'cargo'
  if (sourceRel.endsWith('go.mod')) return 'gomod'
  if (sourceRel.endsWith('pyproject.toml')) return 'pypi'
  return 'unknown'
}

function parseAttrs(s) {
  const o = {}
  for (const m of s.matchAll(/([\w-]+)=(\S+)/g)) o[m[1]] = m[2]
  return o
}

// 앵커는 자신 바로 뒤의 표만 소유한다 — 앵커와 표의 첫 행 사이에는 빈 줄만
// 허용하고, 비어있지 않은 비-표 줄(산문·헤딩·다른 표 등)을 만나면 즉시 탐색을
// 멈춘다. 그 자리에 표가 없으면 null을 돌려줘 호출부가 에러 처리하게 한다
// (프로즈나 디코이 표를 건너뛰어 엉뚱한 표를 "그 앵커의 표"로 오인하지 않는다).
function tableAt(lines, startIdx) {
  let i = startIdx
  while (i < lines.length && !lines[i].trim()) i++
  if (i >= lines.length || !lines[i].trimStart().startsWith('|')) return null
  const rows = []
  // ⚠️ **버려지는 행을 조용히 넘기지 않는다.** 종전에는 백틱 좌표가 없으면 그냥
  // `continue` 였고, 그래서 좌표를 **산문으로** 적은 행의 버전 주장은 아무도 검증하지
  // 않았다(실측 2026-09-22 — `JUnit 6.1.3 · Mockito 5.23.0` · `thiserror 2.0 …` ·
  // `wiremock 0.6 …` · `rspec 3 …` 네 행에 숫자 10 개가 조준 밖이었다).
  // ⚠️ `min=N` 하한은 이걸 못 잡는다 — 그 N 은 **살아남은 행**을 세어 맞춰 놓은 값이라
  // 버려지는 행이 늘어도 줄어도 움직이지 않는다.
  const proseClaims = []
  let bodyRow = 0 // 0 = 아직 헤더 전. 헤더 행에는 주장이 없으므로 세지 않는다.
  for (; i < lines.length; i++) {
    const l = lines[i]
    if (!l.trim()) break
    if (!l.trimStart().startsWith('|')) break
    const cells = l.split('|').slice(1, -1).map((c) => c.trim())
    if (cells.every((c) => /^:?-+:?$/.test(c))) continue
    bodyRow++
    const coord = /`([^`]+)`/.exec(l)
    // ⚠️ 규칙은 **행 단위가 아니라 숫자 단위**다: 좌표가 하나 있다고 그 행의 나머지 숫자가
    // 면제되지 않는다. 실측(2026-09-22) — `| 단위 테스트 | JUnit 6.1.3 · MockK 1.14.11 ·
    // WireMock 3.13.2 · \`kotlinx-coroutines-test\` 1.11.0 … |` 은 백틱이 **있어서** 추출은
    // 되지만 추출되는 것은 첫 좌표 하나뿐이고, 그 행의 다른 숫자 다섯은 아무도 안 본다.
    // 그래서 **백틱 밖 · 마지막 칸 밖**의 버전 숫자를 전부 주장으로 본다.
    //   (a) 점 버전 — 단어문자/점 뒤가 아닌 곳의 `1.2`·`v2.0.1`(`base64` 의 `64` 는 제외된다)
    //   (b) 홀로 선 정수 — `phpunit 12`·`rspec 3`(`9언어`·`2026-09-22` 는 뒤가 공백/끝이 아니라 제외)
    // ⚠️ 뒤쪽 구분자를 요구하지 않는다 — `wiremock 0.6(HTTP 목)` 처럼 괄호가 바로 붙는
    // 실제 행이 빠져나갔다(실측). 숫자를 산문으로 써야 하면 백틱에 넣어라(추출되는 좌표는
    // 여전히 **첫** 스팬이므로 대조 대상은 바뀌지 않는다).
    if (bodyRow > 1) {
      const bare = cells.slice(0, -1).map((c) => c.replace(/`[^`]*`/g, ' '))
      if (bare.some((c) => /(?:^|[^\w.])v?\d+(?:\.\d+)+/.test(c) || /(?:^|\s)\d+(?:\s|$)/.test(c))) {
        proseClaims.push(l.trim())
      }
    }
    if (!coord) continue
    const ver = cells[cells.length - 1].replace(/[`*]/g, '').trim()
    rows.push({ coord: coord[1], ver })
  }
  rows.proseClaims = proseClaims
  return rows
}

// kind=runtime 비교, 그리고(아래 kind=dep 확장 이후) kind=dep 표 행의 문서 주장 ↔ 추출값
// 비교 양쪽 모두, 대조 전에 "맨숫자" 형태로 정규화한다. 추출기는 원문 선언 문자열을 그대로
// 돌려주는데(node ">=22"·ruby ">= 3.2"[연산자 뒤 공백 포함]·php "^8.3"·go "1.25.0"·dotnet
// "net8.0"·rust "=26.6.2"[정확 핀]·ruby gemspec "~> 2.0"[비관적 연산자]) 이 프로젝트의 문서는
// 때로 같은 값을 다른 표기로 쓴다("Node 22+"·"Go 1.25+"처럼 접두 없이, 또는 표에서처럼
// 연산자를 그대로 베껴 쓰기도 함) — 실제 값은 항상 빌드 파일에서 그대로 오므로 이는 포맷
// 정규화이지 값 하드코딩이 아니다. 규칙:
//   1) 앞의 범위 연산자(>=, ~>, =, >, ^, ~)와 그 뒤 공백(있다면)을 제거한다. 순서가 중요하다 —
//      2글자 연산자(">="·"~>")를 그 부분집합인 1글자 연산자(">"·"~")보다 먼저 시도해야
//      "~> 2.0"에서 "~"만 잘려 "> 2.0"이 남는 오정규화를 피한다.
//   2) 언어 접두(dotnet TargetFramework의 "net")를 숫자 앞에서 제거한다.
//   3) 끝의 "+"(문서 관용 "22+"/"1.25+")를 제거한다.
//   4) 점으로 구분된 구성요소가 3개 이상이고 마지막이 "0"이면 그 구성요소를
//      버린다("1.25.0" -> "1.25", go의 3부 버전과 문서의 2부 관용을 맞춘다).
//      단 구성요소가 정확히 2개뿐이면 건드리지 않는다 — dotnet "8.0"이
//      "8"로 더 깎이면 문서가 "8.0"이라고 정확히 쓴 값과 어긋나 버린다.
// 이 정규화는 표기 차이만 흡수한다 — "26.6.2"와 "26.6.3"처럼 실제 값이 다르면 정규화 후에도
// 여전히 다르다(규칙 1~4 어느 것도 마지막 숫자 구성요소 자체를 바꾸지 않는다).
function normalizeVersion(s) {
  let v = s.trim()
  v = v.replace(/^(>=|~>|=|>|\^|~)\s*/, '')
  v = v.replace(/^net(?=\d)/, '')
  v = v.replace(/\+$/, '')
  const parts = v.split('.')
  if (parts.length >= 3 && parts[parts.length - 1] === '0') parts.pop()
  return parts.join('.')
}

// kind=dep 전용 — 위 정규화를 하되 **범위 연산자는 보존**한다. kind=runtime과 갈리는 데는
// 이유가 있다: 런타임 선언에서 `>=22`와 문서 관용 `22+`는 같은 말이라 연산자가 포맷이지만,
// 의존성 선언에서 연산자는 **값 자체**다 — `=26.6.2`(정확 핀)·`~26.6.2`(틸드)·`^26.6.2`(캐럿)는
// 소비자에게 서로 다른 계약이고, 특히 라이브러리에서 정확 핀은 소비자의 의존성 해소를 하드
// 실패시킨다(CLAUDE.md Rust 절).
// ⚠️ 이 함수가 생긴 계기: Rust 3개 크레이트를 정확 핀에서 캐럿/틸드로 바꿨을 때 문서는 여전히
// `=`를 주장하고 있었는데 **이 가드가 통과시켰다** — normalizeVersion이 대조 전에 연산자를
// 떼어내고 있었기 때문이다. 즉 핀 방식 변경은 구조적으로 보이지 않는 드리프트였다.
// ⚠️ 따라서 규칙은 "표 셀을 매니페스트가 쓴 그대로 적는다"이다. cargo에서 맨 `"4.0.1"`과
// `"^4.0.1"`은 의미가 같지만 이 가드는 문자로 대조하므로, 매니페스트를 `^`로 명시하면 표도
// 함께 고쳐야 한다(npm은 맨 `22`와 `^22`가 실제로 다른 의미라 이 엄격함이 오히려 옳다).
function normalizeRequirement(s) {
  const m = /^(>=|~>|=|>|\^|~)\s*/.exec(s.trim())
  return (m ? m[1] : '') + normalizeVersion(s)
}

// 최소 런타임 — 언어별 고정 추출기(좌표가 없는 단일 값)
const RUNTIME = {
  java: ['java/pom.xml', (t) => /<maven\.compiler\.release>([^<]+)</.exec(t)?.[1]],
  // ⚠️ `jvmToolchain(N)` 이 아니라 `jvmTarget` 을 읽는다 — 둘은 다른 것을 뜻한다.
  // toolchain 은 **빌드에 쓰는 JDK**이고, 소비자가 실제로 마주하는 하한은 **방출되는 클래스파일
  // 버전** = `jvmTarget` 이다. 이 저장소는 JDK 21 로 빌드하고 17 을 방출하므로, toolchain 을 읽으면
  // 소비자 하한을 21 로 **거짓 보고**한다. `-Xjdk-release` 는 API 표면을 함께 묶는 짝이고
  // 바이트코드 하한 자체는 `scripts/check-jvm-bytecode-floor.mjs` 가 산출물에서 다시 확인한다.
  kotlin: ['kotlin/build.gradle.kts', (t) => /JvmTarget\.JVM_(\d+)/.exec(t)?.[1]],
  node: ['node/package.json', (t) => JSON.parse(t).engines?.node],
  go: ['go/go.mod', (t) => /^go\s+([\d.]+)/m.exec(t)?.[1]],
  // 여러 대상(`<TargetFrameworks>net8.0;net10.0`)이면 **가장 낮은** TFM 이 소비자 하한이다 — 고르는 규칙은 lib 가 소유한다.
  dotnet: ['dotnet/Directory.Build.props', (t) => dotnetTfms(t)[0]],
  php: ['php/composer.json', (t) => JSON.parse(t).require?.php],
  rust: ['rust/Cargo.toml', (t) => /^rust-version\s*=\s*"([^"]+)"/m.exec(t)?.[1]],
  ruby: ['ruby/keycloak-sdk.gemspec', (t) => /required_ruby_version\s*=\s*["']([^"']+)["']/.exec(t)?.[1]],
  python: ['python/pyproject.toml', (t) => /^requires-python\s*=\s*"([^"]+)"/m.exec(t)?.[1]],
}

// ── kind=runtime 두 번째 오라클 ────────────────────────────────────────────────
// 위 RUNTIME 은 **작업 트리**를 읽는다 = "곧". 소비자가 실제로 내려받는 것은 **최신
// 릴리스 태그**가 방출한 것이다 = "지금". 둘이 갈리는 동안 트리만 보는 가드는 문서의
// 거짓 주장을 **초록으로 집행한다** — 실현된 사례: #389 가 JVM 하한을 21→17 로 내렸으나
// 릴리스가 없어 Maven Central 의 1.0.0 은 여전히 21 을 요구했고, 문서(17)와 pom(17)이
// 일치한다는 이유로 이 가드는 초록이었다.
// 부류를 찾는 시험: **소비자가 틀릴 수 있는데 HEAD 는 맞다면, 오라클은 트리가 아니라
// 태그·레지스트리다.**
// ⚠️ 막는 것은 소스 하향이 아니라 **기록되지 않은 주장**이다. 격차를 앵커에
// `published=<게시본 값>` 으로 적고 본문에 그 값을 쓰면 통과한다.
// ── 검사 11 — **선언된 파생 계수** ────────────────────────────────────────────
// 열거하면 답이 나오는 수를 여러 문서가 말하면, 그 수는 열거와 맞아야 한다.
//
// 실측 배경(2026-09-06 · 배치 3 감사): 기각 체크리스트가 #415 에서 7 → 8 이 됐는데
// 원천(process.md §3)만 갱신되고 **원격 사본 둘은 7 로 남았다**(docs/README.md ·
// rejected.md). 같은 부류로 작업 패키지 수가 지도에서 150, 등록부에서 169 였다.
//
// ⚠️ **일반형으로 넓히지 말 것 — 이미 기각된 제안이 된다.** `rejected.md` 는
// 「문서 내부 수치 자기일치」를 기각했다(사유: 자기일치는 **둘 다 틀린 경우를 통과**).
// 이 검사가 그것과 다른 점은 문서끼리 비교하지 않고 **열거를 오라클로** 삼는 것이다.
// 그리고 앵커 없는 정규식은 수렴하지 않는다 — `체크리스트 5 번에` 는 항목 **번호**이지
// 크기가 아니다(실측: rejected.md 에 그런 자리가 셋). 그래서 **선언된 자리만** 본다.
// ⚠️ 축이 검사 6(언어 기수)과 겹치지 않는다 — 그쪽은 DEPLOY_LANGS 전용이다.
//
// 표기 규약: 앵커 뒤 3줄 안의 **정수만 담은 첫 백틱 스팬**이 주장이다. 검사 6 이
// `all N language(s)` 표기를 강제한 것과 같은 이유 — 그 표기만 이 가드가 본다.
const COUNTS = {
  // 기각 체크리스트 항목 수 — process.md §3 의 번호 항목을 센다.
  'rejection-checklist': [
    'docs/governance/process.md',
    (t) => {
      const lines = t.split('\n')
      const start = lines.findIndex((l) => /^##\s+3\./.test(l))
      if (start < 0) return null
      let n = 0
      for (let i = start + 1; i < lines.length; i++) {
        if (/^##\s/.test(lines[i])) break
        if (/^\d+\.\s/.test(lines[i])) n++
      }
      return n || null
    },
  ],
  // 잔여작업 등록부의 작업 패키지 수 — 체크박스 전수.
  'work-packages': [
    'docs/superpowers/plans/remaining-work.md',
    (t) => {
      const n = (t.match(/^- \[[ x]\]/gm) ?? []).length
      return n || null
    },
  ],
}
const RELEASE_TAG_PREFIX = {
  java: 'v',
  python: 'py-v',
  node: 'node-v',
  go: 'go/v',
  dotnet: 'dotnet-v',
  php: 'php-v',
  rust: 'rust-v',
  ruby: 'ruby-v',
  kotlin: 'kotlin-v',
}
// 게시본에만 쓰는 폴백 추출기. kotlin-v1.0.0 의 build.gradle.kts 에는 `jvmTarget` 이
// **없고** `jvmToolchain(21)` 만 있다 — jvmTarget 미선언이면 코틀린은 툴체인 JDK 를
// 그대로 바이트코드 타깃으로 쓰므로 그 태그의 게시본 하한은 21 이다. 폴백이 없으면
// 추출 실패가 되어 "격차 있음(값 미상)" 으로만 판정되고, 속성값을 대조할 수 없다.
// ⚠️ HEAD 에서는 1차 추출기(`JvmTarget.JVM_17`)가 먼저 맞으므로 이 폴백은 닿지 않는다.
const PUBLISHED_FALLBACK = {
  kotlin: (t) => /jvmToolchain\((\d+)\)/.exec(t)?.[1],
}

// ── kind=compat — 호환성 표의 굵은 라이브러리 값 · 런타임 하한 ↔ 그 행이 말하는 판의 **태그** ──────────
// 표의 행은 첫 열의 게시판이 함께 나간 값을 말한다(compatibility.md 머리 문단). 판 칸은 test-publication-claims.sh 가
// SSOT 와 대조하지만 라이브러리 칸에는 대조가 없었다 — Node 행 셋이 태그 시점 락파일과 갈렸고, Python 행은 선언
// `>=1.7,<2` 를 `1.7.x` 로 좁혀 적어 소비자가 받는 joserfc 1.8.0 을 부정했다(실측 2026-11-15).
// 오라클은 그 판의 **태그**다(kind=runtime 두 번째 오라클과 같은 이유). 태그가 아직 없으면 작업 트리다 — 런북 §4 는
// 범프(표의 판 칸 포함)를 태그보다 먼저 병합하므로, 그 창의 행은 곧 태그가 될 트리를 말한다.
// ⚠️ 문서 간 같은 좌표 대조(검사 2)에 넣지 않는다 — 이 표는 게시판을, 의존성 표(docs/governance/dependencies.md)는 main 을 말하므로 갈리는 것이 정상이다.
// 행 라벨 → [언어, 그 행의 오라클 파일]. Node 칸은 태그 시점 **락파일**의 해석된 판(CI 가 시험한 판)이고 나머지는
// 매니페스트의 선언 그대로다(범위면 범위). 언어 집합은 DEPLOY_LANGS 가 소유한다 — checkCompatTable 이 둘을 맞춘다.
const COMPAT = {
  Java: ['java', 'java/pom.xml'],
  Python: ['python', 'python/pyproject.toml'],
  Node: ['node', 'node/package-lock.json'],
  Go: ['go', 'go/go.mod'],
  'C#/.NET': ['dotnet', 'dotnet/src/Xzawed.Keycloak.Sdk/Xzawed.Keycloak.Sdk.csproj'],
  PHP: ['php', 'php/composer.json'],
  Rust: ['rust', 'rust/Cargo.toml'],
  Ruby: ['ruby', 'ruby/keycloak-sdk.gemspec'],
  Kotlin: ['kotlin', 'kotlin/build.gradle.kts'],
}
// 런타임 하한과 별도로 그 행이 말하는 하한 — Kotlin 은 소비자 컴파일러 하한(`languageVersion` = 게시 메타데이터 판)을
// 「Kotlin X.Y+」 로 적는다. ⚠️ mentions 로 보지 않는다 — 같은 칸의 「metadata pinned to 2.2」 가 대신 걸려 통과한다.
const COMPAT_CONSUMER_FLOOR = {
  kotlin: ['kotlin/build.gradle.kts', (t) => /languageVersion\.set\([^)]*KotlinVersion\.KOTLIN_(\d+)_(\d+)\)/.exec(t)?.slice(1, 3).join('.')],
}
// 정규식에 넣는 값의 메타문자를 전부 이스케이프한다(mentionsValue 와 같은 집합 — 점만 이스케이프하면 CodeQL 이 막는다).
const reEsc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
// `name` **값** — 이름 뒤 괄호 설명(`jwt` (ruby-jwt) **~>3.2**)은 건너뛴다.
const COMPAT_CLAIM = /`([^`]+)`(?:\s*\([^)]*\))?\s*\*\*([^*]+)\*\*/g
// 그 판의 태그가 있으면 태그 이름, 없으면 null(작업 트리).
function compatRef(lang, version) {
  if (!inGitRepo()) return null
  const tag = `${RELEASE_TAG_PREFIX[lang]}${version}`
  try {
    gitOut(['rev-parse', '--verify', '-q', `refs/tags/${tag}^{}`])
    return tag
  } catch {
    return null
  }
}
function compatText(ref, srcRel) {
  return ref === null ? readFileSync(join(ROOT, srcRel), 'utf8') : gitOut(['show', `${ref}:${srcRel}`])
}
// 그 판의 좌표 → 값. pom 은 그 디렉터리의 pom.xml 전부(리액터)를 읽어 \${...} 를 푼다 — 루트 pom 은 속성만 갖는다.
function compatMap(ref, srcRel) {
  if (!srcRel.endsWith('pom.xml')) return fromText(srcRel, compatText(ref, srcRel))
  if (ref === null) return fromPomReactor(join(ROOT, srcRel))
  const poms = gitOut(['ls-tree', '-r', '--name-only', ref, '--', dirname(srcRel)])
    .split(/\r?\n/)
    .filter((p) => /(^|\/)pom\.xml$/.test(p))
  return fromPomEntries(poms.map((p) => ({ rel: `${ref}:${p}`, text: gitOut(['show', `${ref}:${p}`]) })))
}
// 값 비교는 kind=dep 과 같은 normalizeRequirement(연산자까지 값이다) — 공백과 go 의 `v` 접두만 양쪽에서 뗀다.
const compatNorm = (s) => normalizeRequirement(s.replace(/\s+/g, '').replace(/^v(?=\d)/, ''))
function checkCompatTable(rel, lines, at) {
  const where = `${rel}:${at + 1}`
  if (!/^\s*\|/.test(lines[at + 1] ?? '') || !/^\s*\|[\s:|-]+\|\s*$/.test(lines[at + 2] ?? '')) {
    errors.push(`${where} 앵커 뒤에 호환성 표가 없다 — 앵커는 바로 다음 줄의 표(머리 · 구분선 · 행)를 소유한다`)
    return
  }
  // ⚠️ 태그를 하나도 받지 않은 클론(얕은 · 태그 미수신)은 「아직 안 민 태그」와 다르다 — 거기서 트리로 물러서면 트리와
  // 맞춰 둔 표가 게시판과 갈려도 통과한다(독립 레그 지목). doc-facts 잡은 fetch-tags 로 받는다.
  if (inGitRepo() && !gitOut(['tag', '-l']).trim()) {
    errors.push(`${where} 이 클론에는 태그가 하나도 없다 — 행은 게시판의 태그와 대조한다(git fetch --tags 뒤 다시 돌린다)`)
    return
  }
  const seenLabels = new Set()
  for (let j = at + 3; j < lines.length && /^\s*\|/.test(lines[j]); j++) {
    const cells = lines[j].trim().replace(/^\||\|$/g, '').split('|').map((c) => c.trim())
    const head = /^(.+?)\s+`([^`]+)`$/.exec(cells[0])
    if (!head) {
      errors.push(`${rel}:${j + 1} 호환성 행의 첫 칸이 「라벨 \`판\`」 모양이 아니다: ${cells[0]}`)
      continue
    }
    const [, label, version] = head
    if (!COMPAT[label]) {
      errors.push(`${rel}:${j + 1} 호환성 행 라벨 '${label}' 를 모른다 — COMPAT 에 그 언어와 오라클 파일을 더하라`)
      continue
    }
    if (seenLabels.has(label)) errors.push(`${rel}:${j + 1} 호환성 표에 ${label} 행이 둘이다`)
    seenLabels.add(label)
    const [lang, srcRel] = COMPAT[label]
    const ref = compatRef(lang, version)
    const at_ = ref ?? '트리'
    const row = `${rel}:${j + 1} ${label} \`${version}\``
    let map
    try {
      map = compatMap(ref, srcRel)
    } catch (e) {
      errors.push(`${row}: ${at_}:${srcRel} 를 읽지 못했다 — ${e.message}`)
      continue
    }
    const cell = cells[cells.length - 1]
    const claims = [...cell.matchAll(COMPAT_CLAIM)]
    const rest = cell.replace(COMPAT_CLAIM, ' ')
    const unbound = [...rest.matchAll(/\*\*([^*]+)\*\*/g)].map((m) => m[1])
    if (claims.length === 0) errors.push(`${row}: 대조할 굵은 라이브러리 값이 없다 — 공허하게 통과하지 않는다`)
    if (unbound.length) errors.push(`${row}: 이름 없는 굵은 값(${unbound.join(', ')}) — \`이름\` **값** 으로 적어야 대조된다`)
    for (const [, name, doc] of claims) {
      const keys = map.has(name) ? [name] : [...map.keys()].filter((k) => k.endsWith(`:${name}`) || k.endsWith(`/${name}`))
      if (keys.length !== 1) {
        errors.push(
          keys.length === 0
            ? `${row}: '${name}' 를 ${at_}:${srcRel} 에서 찾지 못했다`
            : `${row}: '${name}' 가 ${at_}:${srcRel} 의 좌표 여럿(${keys.join(', ')})에 걸린다 — 더 긴 이름으로 적어라`,
        )
        continue
      }
      const actual = map.get(keys[0])
      if (compatNorm(actual) !== compatNorm(doc)) errors.push(`${row} 의 '${name}' 문서=${doc} ${at_}=${actual}`)
    }
    // 런타임 하한 — 굵은 주장을 걷어 낸 나머지가 그 판의 하한을 말해야 한다(.NET 은 `net8.0` 을 `8+` 로도 적는다).
    const [rtRel, pick] = RUNTIME[lang]
    let raw = null
    try {
      const t = compatText(ref, rtRel)
      raw = pick(t) || PUBLISHED_FALLBACK[lang]?.(t) || null
    } catch {
      raw = null
    }
    const v = raw === null ? null : normalizeVersion(raw)
    if (v === null) errors.push(`${row}: ${at_}:${rtRel} 에서 런타임 하한을 읽지 못했다`)
    else if (!mentionsValue(rest, v) && !(/^\d+\.0$/.test(v) && mentionsValue(rest, v.slice(0, -2))))
      errors.push(`${row}: 런타임 하한 ${v}(${at_}:${rtRel} 의 ${raw}) 를 이 칸이 말하지 않는다`)
    const cf = COMPAT_CONSUMER_FLOOR[lang]
    if (cf) {
      let fv = null
      try {
        fv = cf[1](compatText(ref, cf[0])) ?? null
      } catch {
        fv = null
      }
      if (fv === null) errors.push(`${row}: ${at_}:${cf[0]} 에서 소비자 하한을 읽지 못했다`)
      else if (!new RegExp(`(?<![\\d.])${reEsc(label)} ${reEsc(fv)}\\+`).test(rest))
        errors.push(`${row}: 소비자 하한 ${fv}(${at_}:${cf[0]} 의 languageVersion) 를 「${label} ${fv}+」 로 말하지 않는다`)
    }
    facts++
  }
  // 언어 집합은 DEPLOY_LANGS 가 소유한다 — 표가 한 언어를 빠뜨리거나 COMPAT 이 새 언어를 모르면 실패한다.
  let deployFacts = null
  try {
    deployFacts = readFileSync(join(ROOT, 'scripts/lib/deploy-facts.sh'), 'utf8')
  } catch {
    deployFacts = null // 배포 사실 SSOT 가 없는 트리(가드 자신의 픽스처) — 언어 집합 대조는 건너뛴다.
  }
  const langs = deployFacts && /DEPLOY_LANGS="([^"]+)"/.exec(deployFacts)?.[1].trim().split(/\s+/)
  for (const lang of langs ?? []) {
    const label = Object.keys(COMPAT).find((l) => COMPAT[l][0] === lang)
    if (!label) errors.push(`${where} DEPLOY_LANGS 의 '${lang}' 를 COMPAT 이 모른다 — 그 언어의 행 라벨과 오라클 파일을 더하라`)
    else if (!seenLabels.has(label)) errors.push(`${where} 호환성 표에 ${label} 행이 없다(DEPLOY_LANGS)`)
  }
}

function gitOut(args) {
  return execFileSync('git', ['-C', ROOT, ...args], {
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'ignore'],
  })
}
let _inRepo = null
function inGitRepo() {
  if (_inRepo === null) {
    try {
      _inRepo = gitOut(['rev-parse', '--is-inside-work-tree']).trim() === 'true'
    } catch {
      _inRepo = false
    }
  }
  return _inRepo
}
// ⚠️ **버전 문자열 정렬로 "최신"을 고르지 말 것** — 실측: `localeCompare(…,{numeric:true})`
// 는 `v1.0.0 < v1.0.0-RC1` 로 놓아 **RC 를 정식 릴리스보다 뒤에** 세운다. 이 저장소는
// 버전을 태워 먹으면 앞으로만 가므로(DEPLOY §6) 생성 시각 순서가 곧 게시 순서다.
const _tagCache = new Map()
function newestReleaseTag(lang) {
  if (_tagCache.has(lang)) return _tagCache.get(lang)
  const prefix = RELEASE_TAG_PREFIX[lang]
  let tag = null
  if (prefix) {
    try {
      const out = gitOut([
        'for-each-ref',
        '--sort=-creatordate',
        '--format=%(refname:short)',
        `refs/tags/${prefix}*`,
      ])
      tag = out.split(/\r?\n/).map((s) => s.trim()).filter(Boolean)[0] || null
    } catch {
      tag = null
    }
  }
  _tagCache.set(lang, tag)
  return tag
}
// 게시본 하한을 뽑는다. { tag, value } 또는 { tag, error }.
function publishedRuntime(lang) {
  const tag = newestReleaseTag(lang)
  if (!tag) return { tag: null }
  // ⚠️ **빈 태그를 절대 보간하지 않는다.** `git show ":java/pom.xml"` 은 에러가 아니라
  // **인덱스**를 읽어 작업 트리와 같은 값을 돌려준다(실측). 태그가 하나도 안 잡힌 체크아웃
  // (예: 태그를 안 가져온 CI)에서 이 검사가 통째로 공허해지는 정확한 경로다 — 그래서
  // 태그 이름을 먼저 해석해 보고, 실패하면 스킵이 아니라 에러로 간다.
  try {
    gitOut(['rev-parse', '--verify', `refs/tags/${tag}^{}`])
  } catch {
    return { tag, error: `태그 ${tag} 를 해석하지 못했다` }
  }
  const [srcRel, pick] = RUNTIME[lang]
  let text
  try {
    text = gitOut(['show', `${tag}:${srcRel}`])
  } catch {
    return { tag, error: `${tag} 에 ${srcRel} 가 없다` }
  }
  const value = pick(text) || PUBLISHED_FALLBACK[lang]?.(text) || null
  return value ? { tag, value } : { tag, error: `${tag}:${srcRel} 에서 하한을 추출하지 못했다` }
}
// 본문이 게시본 값을 **정말로** 말하는가. 맨 `includes` 는 안 된다 — 짧은 하한은 다른
// 버전의 부분문자열이라서다(독립 검증 레그가 지목: 게시본 `1.2` 가 본문 `1.21`·`1.2.3` 에
// 그냥 걸린다. 그러면 독자는 미출시 숫자만 보고 격차를 끝내 모른다).
// 경계는 비대칭이다 — 앞은 숫자·점을 막고, 뒤는 **숫자** 또는 **점+숫자**만 막는다.
// 뒤에 점을 통째로 막으면 문장 끝(`… JDK 21.`)이 거짓 실패한다.
function mentionsValue(text, value) {
  const esc = value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  return new RegExp(`(?<![\\d.])${esc}(?!\\d|\\.\\d)`).test(text)
}
// 앵커가 소유하는 "독자에게 보이는 문단" — 다음 헤딩이나 다음 앵커까지.
function proseBlockAt(lines, startIdx) {
  const out = []
  for (let i = startIdx; i < lines.length && out.length < 20; i++) {
    if (/^#{1,6}\s/.test(lines[i]) || /^<!--\s*doc-guard:/.test(lines[i].trim())) break
    out.push(lines[i])
  }
  return out.join('\n')
}
// 두 번째 오라클이 실제로 동작했는지 세는 계수기 — 0 이면 검사가 공허하다.
let runtimeAnchors = 0
let publishedOracleHits = 0
let countAnchors = 0

// 좌표 -> 그 좌표를 선언한 (문서, 버전) 목록. kind=dep 표에서 파싱된 모든 행을
// 앵커·파일과 무관하게 모아, 전체 순회가 끝난 뒤 같은 좌표가 문서마다 다른
// 값을 말하는지 대조한다(검사 2) — 실제 소스와의 대조(검사 1)와 독립적이라,
// 문서에 버전이 하나도 실제와 다르지 않아도(즉 각자 자기 소스와는 일치해도)
// 서로 모순되는 주장이면 잡아낸다.
const seen = new Map()

// 검사 2b — **역방향**. `kind=dep` 는 오래 단방향이었다: 문서가 적은 좌표만 매니페스트에서
// 찾아 값을 대조했고, **매니페스트에만 있고 문서에 없는 의존성**은 아무도 세지 않았다.
// 실측 변이(2026-09-22): `rust/Cargo.toml` 에 문서에 없는 의존성 한 줄을 넣어도 exit 0.
// ⚠️ `min=N` 은 이걸 못 잡는다 — 그것은 **문서 쪽 행 수**의 하한이라 매니페스트가 자라도
// 안 움직인다.
// 아래 둘은 소스 파일 단위로 모은다(앵커 단위가 아니다 — `node/package.json` 처럼 한 파일을
// 두 앵커가 나눠 덮는 경우가 있어, 앵커별로는 「이 앵커가 덮어야 할 범위」가 정의되지 않는다).
const depCovered = new Map() // source path -> Set(문서가 덮은 좌표)
const depUndoc = new Map() // source path -> 앵커들이 선언한 `undocumented=` 합
const depSources = new Map() // source path -> extract() 결과(매니페스트 전체 좌표)

const errors = []
let facts = 0
let anchors = 0

// 검사 4 — 커버리지 게이트 임계값(문서가 주장한 값 ↔ 빌드 설정). 예방적 검사라 기본은 경고.
// kind=dep 좌표표 방식이 아니라, 각 언어의 정본 툴체인 문서(.claude/rules/<lang>.md)에 있는
// "게이트/gate NN ... NN" 표기 하나를 실제 빌드 설정과 대조하는 좁은 스코프다 — 해당 문서나
// 소스가 없는 트리(가드 자신의 격리된 테스트 픽스처 등)에서는 조용히 건너뛴다(에러 아님).
// 아홉 언어 — 소스 모양이 제각각이라(빌드 파일 · 워크플로 셸 한 줄) 항목마다 소스 추출과 문서 주장
// 추출을 따로 둔다. arity 1 은 라인 임계값만 있는 언어다(브랜치 게이트 없음 — 각 rules 문서가 까닭을 적는다).
// ⚠️ 소스 정규식은 **정확히 한 번** 맞아야 한다 — 두 번 맞으면 어느 쪽이 게이트인지 고르지 않고 실패한다.
const capsOf = (re) => (t) => [...t.matchAll(re)].flatMap((m) => m.slice(1))
const firstCaps = (re) => (t) => {
  const m = t.match(re)
  return m ? m.slice(1) : null
}
const COVERAGE = {
  java: {
    src: 'java/pom.xml',
    pick: (t) => [...t.matchAll(/<minimum>([\d.]+)<\/minimum>/g)].map((m) => String(Math.round(Number(m[1]) * 100))),
    arity: 2,
    claim: firstGateClaim,
  },
  kotlin: { src: 'kotlin/build.gradle.kts', pick: capsOf(/minValue\s*=\s*(\d+)/g), arity: 2, claim: firstGateClaim },
  node: { src: 'node/vitest.config.ts', pick: capsOf(/(?:lines|branches):\s*(\d+)/g), arity: 2, claim: firstGateClaim },
  ruby: {
    src: 'ruby/spec/spec_helper.rb',
    pick: capsOf(/minimum_coverage\(line:\s*(\d+),\s*branch:\s*(\d+)\)/g),
    arity: 2,
    claim: firstGateClaim,
  },
  dotnet: {
    src: '.github/workflows/dotnet-ci.yml',
    pick: capsOf(/check-coverage\.mjs[^\n]*--min-line (\d+) --min-branch (\d+)/g),
    arity: 2,
    claim: firstCaps(/--min-line (\d+) --min-branch (\d+)/),
  },
  python: { src: 'python/pyproject.toml', pick: capsOf(/^fail_under\s*=\s*(\d+)/gm), arity: 1, claim: firstCaps(/coverage gate (\d+)%/) },
  go: { src: '.github/workflows/go-ci.yml', pick: capsOf(/exit \(p\+0 < (\d+)\)/g), arity: 1, claim: firstCaps(/logic statements ≥\s*(\d+)/) },
  rust: { src: '.github/workflows/rust-ci.yml', pick: capsOf(/--fail-under-lines (\d+)/g), arity: 1, claim: firstCaps(/logic lines ≥\s*(\d+)/) },
  php: { src: '.github/workflows/php-ci.yml', pick: capsOf(/\$p >= (\d+)/g), arity: 1, claim: firstCaps(/logic lines ≥\s*(\d+)/) },
}
// 문서 텍스트에서 "게이트"/"gate" 낱말이 등장하는 첫 줄을 찾아, 그 낱말 뒤에 나오는 첫 두
// 숫자를 [라인%, 브랜치%] 주장으로 삼는다 — 이 추출을 쓰는 네 소스 모두 라인 임계값을 브랜치보다
// 먼저 선언하므로(java pom의 LINE limit, kotlin의 LINE rule, node의 `lines:`, ruby의 `line:`) 순서가 맞는다.
// ⚠️ **주장·헤딩은 HTML 주석을 벗긴 뒤에 읽는다** — 주석은 주입되지도 렌더되지도 않으므로 주장이
// 아니다. 이 헬퍼를 쓰는 셋(게이트·매트릭스 주장 · 앵커 대상 헤딩)은 모두 「문서에서 무엇을 찾는」
// 추출이라, 주석 속 사본이 첫 매치를 가로채면 드리프트를 가리거나(거짓 초록) 맞는 본문을 빨갛게
// 했다(거짓 빨강). 셋 다 자가테스트로 실측했다. ⚠️ doc-guard 앵커 스캐너는 쓰지 말 것 — 앵커가
// 곧 주석이다.
// ⚠️ **문서 전체에 `/<!--[\s\S]*?-->/` 를 걸지 말 것**(첫 판이 그랬다 — 독립 레그가 짚고 실측이
// 확인). 코드 스팬 `` `<!--` `` 에서 다음 줄의 `-->` 까지를 삼켜 그 사이 주장이 사라지면 게이트 검사가
// **조용히 건너뛰고**(fail-open), 사이에 낀 펜스 표지가 지워지면 펜스 안 헤딩이 앵커로 잡힌다.
// 블록 주석은 CommonMark 규칙 그대로인 `loadedText`(줄 머리 `<!--` · 펜스 안은 코드)에 맡기고,
// 남은 것은 **같은 줄에서 닫히는** 주석뿐이라 줄마다 따로 벗긴다.
function withoutHtmlComments(text) {
  return loadedText(text).split('\n').map(stripClosedComments).join('\n')
}

// 한 줄 안에서 닫히는 `<!-- … -->` 만 벗긴다 — 같은 줄에서 안 닫히는 `<!--` 는 그대로 둔다(줄을 넘지
// 않는다). 정규식이 아니라 indexOf 인 것은 의도다: 이 스크립트는 HTML 을 살균해 내보내지 않는데,
// 주석을 지우는 정규식은 CodeQL 이 보안 살균기로 읽어 high 경고를 낸다(의미는 같다).
function stripClosedComments(line) {
  let out = ''
  let from = 0
  for (;;) {
    const open = line.indexOf('<!--', from)
    const close = open < 0 ? -1 : line.indexOf('-->', open + 4)
    if (close < 0) return out + line.slice(from)
    out += line.slice(from, open)
    from = close + 3
  }
}

// 줄 머리의 `<!--` 가 끝내 닫히지 않으면 그 뒤 문서 전부가 렌더·주입에서 사라진다 — 그 안의 주장·
// 헤딩·링크를 보는 검사는 전부 **조용히** 건너뛴다(주장 없음 = 대조할 것 없음). 문서마다 따로 잡는다.
function checkUnclosedComment(rel, text) {
  const at = scanLoaded(text).unclosedAt
  if (at) {
    ;(STRICT ? errors : warnings).push(
      `${rel}:${at} 닫히지 않은 HTML 주석 — 그 뒤 문서 전부가 렌더·주입에서 사라지고, 그 안을 보는 검사는 조용히 건너뛴다`,
    )
  }
}

// 실측(#586): 예산 판정 주석의 「게이트 85% → 41」 이 kotlin 게이트를 85/41 로 읽혀 빨갛게 했고,
// 반대로 본문을 드리프트시킨 뒤 앞에 `<!-- gate 90 85 -->` 를 두면 통과했다.
// 인자는 이미 주석을 벗긴 텍스트다(`checkCoverageGates` 가 벗겨 넘긴다).
function firstGateClaim(text) {
  for (const line of text.split(/\r?\n/)) {
    // `\b` — aggregate·delegate 속 gate 가 첫 게이트 줄을 가로채지 않게(gates 는 맞는다).
    const idx = line.search(/게이트|\bgate/i)
    if (idx < 0) continue
    const nums = [...line.slice(idx).matchAll(/\d{1,3}/g)].map((m) => m[0])
    if (nums.length >= 2) return [nums[0], nums[1]]
  }
  return null
}
// 소스에서 임계값을 뽑는다 — 파일이 없으면 던지고, 건수가 arity 와 다르면 그대로 돌려준다(판정은 호출자).
function readCoverageSource(entry) {
  return entry.pick(readFileSync(join(ROOT, entry.src), 'utf8'))
}
function checkCoverageGates() {
  for (const [lang, entry] of Object.entries(COVERAGE)) {
    const { src: srcRel, arity } = entry
    const docRel = `.claude/rules/${lang}.md`
    let docText
    try {
      docText = readFileSync(join(ROOT, docRel), 'utf8')
    } catch {
      continue // 이 언어의 정본 문서가 없는 트리 — 검사 대상 아님.
    }
    const claim = entry.claim(withoutHtmlComments(docText))
    let actual
    try {
      actual = readCoverageSource(entry)
    } catch (e) {
      if (!claim) continue // 소스도 주장도 없다 — 이 트리의 언어가 아니다.
      ;(STRICT ? errors : warnings).push(
        `${docRel} ${lang} 커버리지 게이트 주장을 대조하려 했으나 ${srcRel} 읽기 실패: ${e.message}`,
      )
      continue
    }
    const what = arity === 2 ? '라인/브랜치' : '라인'
    if (actual.length !== arity) {
      ;(STRICT ? errors : warnings).push(
        `${docRel} ${lang} 커버리지 게이트 검증 실패 — ${srcRel} 에서 ${what} 임계값을 정확히 ${arity}건 추출하지 못함(추출 ${actual.length}건)`,
      )
      continue
    }
    // ⚠️ 소스가 있는데 주장이 없으면 통과시키지 않는다 — 문구가 바뀌어 추출이 빗나간 것과 구분되지 않는다(fail-open).
    if (!claim) {
      ;(STRICT ? errors : warnings).push(
        `${docRel} ${lang} 커버리지 게이트 주장이 없다 — ${srcRel} 의 임계값을 적은 줄을 찾지 못했다`,
      )
      continue
    }
    if (claim.slice(0, arity).some((n, i) => n !== actual[i])) {
      const fmt = (v) => (arity === 2 ? `라인${v[0]}/브랜치${v[1]}` : `라인${v[0]}`)
      ;(STRICT ? errors : warnings).push(`${docRel} ${lang} 커버리지 게이트 문서=${fmt(claim)} 실제=${fmt(actual)} (${srcRel})`)
    }
  }
}

// 검사 4c — 루트 README 두 벌의 「Coverage gates」 행. 언어별 숫자가 아니라 아홉 소스의 **집계**를
// 주장하므로(라인 최솟값 · 브랜치 게이트 언어 수 · 브랜치 최솟값 · 라인만 재는 언어) 집계를 다시 계산해
// 대조한다. 아홉 소스가 다 읽힐 때만 돈다(격리 픽스처 트리는 건너뛴다).
const COVERAGE_NAMES = {
  java: 'java',
  kotlin: 'kotlin',
  node: 'node',
  'node.js': 'node',
  python: 'python',
  go: 'go',
  '.net': 'dotnet',
  'c#': 'dotnet',
  'c#/.net': 'dotnet',
  php: 'php',
  rust: 'rust',
  ruby: 'ruby',
}
const COVERAGE_README = [
  {
    rel: 'README.md',
    marker: '**Coverage gates**',
    line: /≥ (\d+)% line coverage/,
    branch: /(\w+) languages also need ≥ (\d+)% branch coverage/,
    only: /\(([^)]*) measure lines only\)/,
    split: /,\s*(?:and\s+)?|\s+and\s+/, // 옥스퍼드 쉼표(「, and」)도 맞는 표기다
    words: { one: 1, two: 2, three: 3, four: 4, five: 5, six: 6, seven: 7, eight: 8, nine: 9 },
  },
  {
    rel: 'README.ko.md',
    marker: '**커버리지 기준**',
    line: /라인 (\d+)% 이상/,
    branch: /(\S+) 언어는 브랜치 (\d+)% 이상/,
    only: /\(([^)]*)는 라인만 측정\)/,
    split: /·/,
    words: { 하나: 1, 한: 1, 둘: 2, 두: 2, 셋: 3, 세: 3, 넷: 4, 네: 4, 다섯: 5, 여섯: 6, 일곱: 7, 여덟: 8, 아홉: 9 },
  },
]
function checkCoverageReadme() {
  const vals = {}
  let pyText
  try {
    for (const [lang, entry] of Object.entries(COVERAGE)) {
      const v = readCoverageSource(entry)
      if (v.length !== entry.arity) return // 건수 오류는 검사 4 가 이미 낸다.
      vals[lang] = v.map(Number)
    }
    pyText = readFileSync(join(ROOT, COVERAGE.python.src), 'utf8')
  } catch {
    return // 아홉 소스가 다 있는 트리가 아니다.
  }
  const langs = Object.keys(COVERAGE)
  const lineMin = Math.min(...langs.map((l) => vals[l][0]))
  const gated = langs.filter((l) => COVERAGE[l].arity === 2)
  const branchVals = gated.map((l) => vals[l][1])
  // coverage.py 의 fail_under 는 라인+브랜치를 합친 총계라, 100 일 때만 브랜치 하한을 함의한다.
  if (/^\s*branch\s*=\s*true\b/m.test(pyText) && vals.python[0] === 100) {
    gated.push('python')
    branchVals.push(100)
  }
  const branchMin = Math.min(...branchVals)
  const noBranch = langs.filter((l) => !gated.includes(l)).sort()
  const report = (msg) => (STRICT ? errors : warnings).push(msg)
  for (const spec of COVERAGE_README) {
    let text
    try {
      text = readFileSync(join(ROOT, spec.rel), 'utf8')
    } catch {
      continue
    }
    const { rel } = spec
    const row = withoutHtmlComments(text)
      .split(/\r?\n/)
      .find((l) => l.includes(spec.marker))
    if (!row) {
      report(`${rel} 커버리지 기준 행이 없다 — '${spec.marker}' 줄을 찾지 못했다`)
      continue
    }
    const mLine = row.match(spec.line)
    const mBranch = row.match(spec.branch)
    const mOnly = row.match(spec.only)
    const missing = [
      [mLine, spec.line],
      [mBranch, spec.branch],
      [mOnly, spec.only],
    ].filter(([m]) => !m)
    for (const [, re] of missing) report(`${rel} 커버리지 기준 행을 읽지 못했다 — ${re} 표기를 찾지 못했다`)
    if (missing.length) continue
    if (Number(mLine[1]) !== lineMin) report(`${rel} 커버리지 기준 행 라인 하한 문서=${mLine[1]} 실제=${lineMin}`)
    const n = spec.words[mBranch[1].toLowerCase()]
    if (n === undefined) report(`${rel} 커버리지 기준 행의 수 낱말 '${mBranch[1]}' 를 모른다`)
    else if (n !== gated.length) {
      report(`${rel} 커버리지 기준 행 브랜치 게이트 언어 수 문서=${mBranch[1]}(${n}) 실제=${gated.length}`)
    }
    if (Number(mBranch[2]) !== branchMin) report(`${rel} 커버리지 기준 행 브랜치 하한 문서=${mBranch[2]} 실제=${branchMin}`)
    const names = mOnly[1]
      .split(spec.split)
      .map((s) => s.trim())
      .filter(Boolean)
    const unknown = names.filter((s) => !COVERAGE_NAMES[s.toLowerCase()])
    for (const s of unknown) report(`${rel} 커버리지 기준 행의 언어 이름 '${s}' 를 모른다`)
    if (unknown.length) continue
    const claimed = [...new Set(names.map((s) => COVERAGE_NAMES[s.toLowerCase()]))].sort()
    if (claimed.join() !== noBranch.join()) {
      report(`${rel} 커버리지 기준 행 라인만 측정하는 언어 문서=[${claimed.join(', ')}] 실제=[${noBranch.join(', ')}]`)
    }
  }
}

// 검사 4b — 규칙 문서가 적는 **CI 매트릭스 레그 목록** ↔ 워크플로의 `strategy.matrix`.
//
// 왜 앵커가 아니라 표인가: 두 주장(java.md·ruby.md)은 문장 한가운데에 있고 백틱이 없다.
// `kind=runtime` 관용(「첫 버전 모양 백틱 스팬」)을 그대로 쓰면 **매트릭스가 아니라 하한**을
// 집는다(`maven.compiler.release=17` · `required_ruby_version >= 3.2`). 백틱을 새로 씌우면
// java.md 는 여유가 정확히 0B 라 래칫이 필요하다. 표 구동은 문서 비용이 **0B** 이고,
// 바로 위 `checkCoverageGates` 가 이미 같은 모양이다.
//
// ⚠️ **왜 지우지 않고 가드를 다는가**(이 저장소의 기본은 「사본은 지운다」다): 이 두 목록은
// #409 가 **지울 수 없다고 확정한 사본**이다 — java 의 `17·21·25` 는 `check-jvm-bytecode-floor.mjs`
// 가 존재하는 이유의 전제이고(`ci.yml`: CI 가 하한 위에서도 도니까 산출물을 직접 본다),
// ruby 의 4레그는 `fail-fast: false` 부재 위험의 입력값이다. 지울 수 없는 사본이야말로 가드가
// 있어야 할 자리다.
//
// ⚠️ lang→워크플로 암묵 규약을 쓰지 않는다 — 경로와 축 키를 둘 다 적는다.
// (`security-audit.yml` 의 축은 `app` 이고 값이 디렉터리 경로다.)
const MATRIX = {
  java: ['.github/workflows/ci.yml', 'java'],
  ruby: ['.github/workflows/ruby-ci.yml', 'ruby'],
}

// YAML 의 `#` 주석을 지운다 — ⚠️ **인용부호를 인식해야 한다.** 안 그러면 ruby-ci.yml 주석의
// `gem "parallel", "< 2"` 가 값으로 섞인다(실측). 반대로 인용부호 안의 `#` 은 주석이 아니다.
function stripYamlComment(line) {
  let q = null
  for (let i = 0; i < line.length; i++) {
    const c = line[i]
    if (q) {
      if (c === q) q = null
    } else if (c === '"' || c === "'") q = c
    else if (c === '#') return line.slice(0, i)
  }
  return line
}

// 워크플로에서 축의 값 배열을 뽑는다. ⚠️ **두 형태를 다 본다** — 실측: 이 리포의 매트릭스 축
// 9개 중 **5개가 인라인 플로우 맵**(`matrix: { java: [...] }`)이라 블록만 읽으면 절반을 놓친다.
// ⚠️ 탐색은 `matrix:` **키**로 한다 — `grep matrix` 는 `name: install-matrix`(harness.yml ·
// install-smoke.yml)를 잡는 오탐이다.
function matrixAxis(wfRel, axis) {
  const lines = readFileSync(join(ROOT, wfRel), 'utf8').split(/\r?\n/).map(stripYamlComment)
  const arr = (s) =>
    s
      .split(',')
      .map((x) => x.trim().replace(/^['"]|['"]$/g, ''))
      .filter(Boolean)
  for (let i = 0; i < lines.length; i++) {
    const inline = /(?:^|\s)matrix:\s*\{(.+)\}/.exec(lines[i])
    if (inline) {
      const m = new RegExp(`(?:^|[{,\\s])${axis}\\s*:\\s*\\[([^\\]]*)\\]`).exec(inline[1])
      if (m) return arr(m[1])
      continue
    }
    if (!/^\s*matrix:\s*$/.test(lines[i])) continue
    const base = (lines[i].match(/^\s*/) || [''])[0].length
    for (let j = i + 1; j < lines.length; j++) {
      const ind = (lines[j].match(/^\s*/) || [''])[0].length
      if (lines[j].trim() && ind <= base) break
      const m = new RegExp(`^\\s*${axis}\\s*:\\s*\\[([^\\]]*)\\]`).exec(lines[j])
      if (m) return arr(m[1])
    }
  }
  return null
}

// 문서에서 「CI runs …」 뒤의 **버전 토큰 연속열만** 탐욕 소비하고 첫 비버전 토큰에서 멈춘다.
// ⚠️ 줄끝까지 읽으면 java 가 `major ≤ 61` 의 61 을 먹고, 첫 마침표에서 끊으면 ruby 가
// `3.2` 의 점에 걸려 `["3"]` 이 된다(둘 다 실측). 구분자는 `,`·`·`·`and`·`&`·`+` 를 허용한다.
// ⚠️ 첫 매치 줄 추출이라 주석 속 「CI runs 17·21·25」 가 본문 드리프트를 가렸다(`withoutHtmlComments`).
function matrixClaim(text) {
  for (const line of withoutHtmlComments(text).split(/\r?\n/)) {
    const idx = line.search(/CI runs/i)
    if (idx < 0) continue
    let rest = line.slice(idx + 'CI runs'.length)
    const out = []
    for (;;) {
      const m = /^(\s*(?:,|·|and|&|\+)?\s*)(\d+(?:\.\d+)*)/.exec(rest)
      if (!m) break
      out.push(m[2])
      rest = rest.slice(m[0].length)
    }
    if (out.length) return out
  }
  return null
}

function checkMatrixClaims() {
  for (const [lang, [wfRel, axis]] of Object.entries(MATRIX)) {
    const docRel = `.claude/rules/${lang}.md`
    let docText
    try {
      docText = readFileSync(join(ROOT, docRel), 'utf8')
    } catch {
      continue // 이 언어의 정본 문서가 없는 트리 — 검사 대상 아님.
    }
    // ⚠️ **부재를 통과시키지 않는다**(소스가 없어도 — 「소스·주장 둘 다 없으면 건너뛴다」는 게이트 검사만의 규칙이다).
    // 이 표에 등재됐다는 것은 「그 목록은 지울 수 없다」는 #409 판정이 걸려 있다는 뜻이고,
    // 그 판정을 기계로 고정하는 자리가 여기뿐이다 — 앵커류는 못 한다(앵커 하나 삭제는 하한을
    // 함께 안 올리면 조용히 통과한다).
    const claim = matrixClaim(docText)
    if (!claim) {
      ;(STRICT ? errors : warnings).push(
        `${docRel} 에서 「CI runs …」 레그 목록을 읽지 못했다 — 이 목록은 지울 수 없다고 판정된 자리다(#409). ` +
          `문구를 바꿀 거면 이 검사(${wfRel} 의 \`${axis}\` 축)를 함께 고칠 것`,
      )
      continue
    }
    let actual
    try {
      actual = matrixAxis(wfRel, axis)
    } catch (e) {
      ;(STRICT ? errors : warnings).push(`${docRel} 매트릭스 주장을 대조하려 했으나 ${wfRel} 읽기 실패: ${e.message}`)
      continue
    }
    if (!actual || !actual.length) {
      ;(STRICT ? errors : warnings).push(
        `${wfRel} 에서 \`${axis}\` 매트릭스 축을 추출하지 못했다 — 인라인/블록 두 형태를 다 보는데도 0건이면 추출이 깨진 것이다`,
      )
      continue
    }
    facts++
    if (claim.join(',') !== actual.join(',')) {
      ;(STRICT ? errors : warnings).push(
        `${docRel} 가 CI 레그를 [${claim.join(', ')}] 로 적는데 ${wfRel} 의 \`${axis}\` 는 [${actual.join(', ')}] 다`,
      )
    }
  }
}

// 검사 5 — 상대 링크 대상이 실제로 디스크에 존재하는가. 예방적 검사라 기본은 경고.
// `./`·`../`·선두 `/`뿐 아니라 맨상대경로(CHANGELOG.md, docs/…)도 본다 — 점·슬래시
// 접두가 없으면 구버전은 죽어도 초록이었다(#193). 해석은 그 문서의 부모 디렉터리
// 기준(루트 문서에서는 ROOT 와 같다). ROOT 단독으로 보면 하위 문서의 형제 링크가
// 오탐이다(실측 32건: docs/README.md → guides/… 등).
// 오탐 억제: 스킴(http(s):, mailto: 등)·프로토콜상대(//) ·경로로 볼 근거가 없는
// 식별자는 건너뛴다. 경로 근거 = `/`를 포함하거나 `.md`로 끝남. 순수 앵커(`#…`)는
// 정규식이 `(` 뒤를 `#`에서 끊으므로 애초에 안 잡힌다.
// 펜스(```) 안의 링크 문법은 예시일 뿐 실제 링크가 아니다 — 앵커 스캐너(메인 루프)가
// 펜스를 건너뛰는 것과 동일한 규칙을 여기서도 독립적으로 추적한다(둘은 별개 순회라
// 상태를 공유하지 않는다).
function looksLikeRepoPath(dest) {
  if (!dest) return false
  if (/^[a-z][a-z0-9+.-]*:/i.test(dest)) return false
  if (dest.startsWith('//')) return false
  if (dest.includes('/')) return true
  return /\.md$/i.test(dest)
}

function checkLinks(file, rel, lines) {
  let inFence = false
  for (const line of lines) {
    if (/^\s*```/.test(line)) {
      inFence = !inFence
      continue
    }
    if (inFence) continue
    for (const m of line.matchAll(/\[[^\]]*\]\(([^)#\s]+)/g)) {
      const dest = m[1]
      if (!looksLikeRepoPath(dest)) continue
      const target = resolve(file, '..', dest)
      try {
        statSync(target)
      } catch {
        ;(STRICT ? errors : warnings).push(`${rel} 링크 대상 없음: ${dest}`)
      }
    }
  }
}

// 검사 10 — 링크의 `#앵커`가 대상 문서의 실제 헤딩과 맞는가.
//
// ⚠️ 검사 5는 이것을 **구조적으로 못 본다** — 링크 정규식이 `([^)#\s]+)`라 `#`에서 끊긴다.
// 그래서 파일 존재만 확인되고 조각은 한 번도 검증된 적이 없다(`archive/docs-history-2026-08c`
// 태그의 `doc-ia-sdd.md` WBS 7이 그 사실을 기록해 두었으나 과제로 삼지는 않았다). CLAUDE.md는 그 위험을 명시한다 —
// "영문 문서 헤딩을 바꾸면 `#anchor`가 바뀐다".
//
// ⚠️ **절대 self-link 도 본다.** 언어별 README는 레지스트리 랜딩 페이지가 되므로 상대
// 링크를 쓸 수 없고 `https://github.com/xzawed/KeyCloakSDK/blob/main/…#frag` 형태를 쓴다
// (실측 5건: dotnet·php·python·ruby·rust). 상대 링크만 보는 가드는 **정작 게시되는 쪽을
// 통째로 놓친다** — 그리고 그쪽이 더 비싸다(README 수정은 새 버전을 태워야 한다).
//
// ⚠️ 슬러그 규칙은 사소해 보이지만 사람이 틀린다. 공백은 **하나씩** 하이픈이 된다 —
// `## C# / .NET`은 구두점이 지워지며 공백이 둘 남아 `c--net`이다. 이것을 `\s+`로 뭉치면
// `c-net`이 되어 멀쩡한 링크를 깨졌다고 보고한다(이 가드를 만들며 실제로 한 번 냈다).
const SELF_BLOB = /^https:\/\/github\.com\/xzawed\/KeyCloakSDK\/blob\/[^/]+\/(.+)$/

function gfmSlug(headingText) {
  return headingText
    .trim()
    .replace(/`/g, '')
    .replace(/\*\*/g, '')
    .replace(/\[([^\]]*)\]\([^)]*\)/g, '$1') // 링크는 표시 텍스트만 남는다
    .toLowerCase()
    .replace(/[^\p{L}\p{N}\s-]/gu, '')
    .trim()
    .replace(/ /g, '-') // ⚠️ 하나씩 — 위 주석 참조
}

const slugCache = new Map()
function headingSlugs(absPath) {
  if (slugCache.has(absPath)) return slugCache.get(absPath)
  const set = new Set()
  const seen = new Map()
  let inFence = false
  let text
  try {
    text = readFileSync(absPath, 'utf8')
  } catch {
    slugCache.set(absPath, null) // 파일 없음 — 검사 5가 소유하는 실패다
    return null
  }
  // 주석 속 헤딩은 렌더되지 않는다 — 세면 없는 앵커가 통과하고, 같은 제목이면 GitHub 중복
  // 접미(-1)까지 밀린다(`withoutHtmlComments`).
  for (const line of withoutHtmlComments(text).split(/\r?\n/)) {
    if (/^\s*```/.test(line)) { inFence = !inFence; continue }
    if (inFence) continue
    const m = /^(#{1,6})\s+(.*)$/.exec(line)
    if (!m) continue
    const base = gfmSlug(m[2])
    const n = seen.get(base) ?? 0
    seen.set(base, n + 1)
    set.add(n === 0 ? base : `${base}-${n}`) // GitHub의 중복 접미(-1, -2)
  }
  slugCache.set(absPath, set)
  return set
}

let anchorsChecked = 0
let selfBlobLinks = 0
// 검사 10b — 절대 self-link 의 **대상 파일**이 실제로 있는가.
//
// ⚠️ 왜 따로 필요한가: 검사 5 는 상대 경로만 보고, 검사 10 은 `#` 가 있는 링크만 본다.
// 그 사이에 **앵커 없는 절대 self-link** 가 통째로 빠져 있었다(실측: 없는 파일을 가리키는
// 링크를 넣어도 두 형태 모두 exit 0 이었다).
//
// ⚠️ 이 링크들이 특별한 이유: 아홉 `<lang>/README.md` 는 레지스트리 랜딩 페이지가 되므로
// 상대 링크를 쓸 수 없어 전부 이 형태다(실측 72 건). 그리고 레지스트리는 README 를 **버전마다
// 고정**한다 — 깨진 링크는 새 버전을 태워야 고쳐진다.
function checkSelfBlobTargets(file, rel, lines) {
  let inFence = false
  for (const line of lines) {
    if (/^\s*```/.test(line)) { inFence = !inFence; continue }
    if (inFence) continue
    for (const m of line.matchAll(/\[[^\]]*\]\(([^)\s]+)\)/g)) {
      const href = m[1]
      const hash = href.indexOf('#')
      const dest = hash < 0 ? href : href.slice(0, hash)
      if (!SELF_BLOB.test(dest)) continue
      const target = resolve(ROOT, decodeURIComponent(SELF_BLOB.exec(dest)[1]))
      selfBlobLinks++
      if (!existsSync(target)) {
        errors.push(`${rel} 절대 self-link 의 대상이 없다: ${dest} — 게시된 README 에서 이 링크는 버전마다 고정된다`)
      }
    }
  }
}

let blobRefs = 0
const blobRefSeen = new Map() // "<sha>:<path>" → 처음 본 위치(같은 참조를 여러 번 확인하지 않는다)
// 검사 10c — 아카이브 blob 참조(`git show <sha>:<path>`)가 실제로 해석되는가.
//
// ⚠️ 왜 필요한가: 이 저장소는 계획서를 **아카이브하고 읽는 명령만 남기는** 규약을 쓴다
// (#365 · #373). 그 명령이 곧 판정 방법의 유일한 소재지인데, sha 한 글자만 틀려도 **문서는
// 멀쩡해 보이고 지식만 사라진다**. 어떤 가드도 이 형태를 보지 않았다(실측: 참조 4건 · 고유 2건).
//
// ⚠️ **얕은 클론에서는 해석되지 않는다** — 실측: `git clone --depth=1` 로 만든 트리에서
// 두 참조 모두 `git cat-file -e` 가 실패했다. 그래서 이 검사는 스킵하지 않고 **실패**하고,
// 메시지가 고치는 법(doc-facts 잡 체크아웃의 `fetch-depth: 0`)을 말한다. 스킵으로 넘기면
// CI 는 영원히 이 검사를 돌리지 않으면서 초록이 된다.
//
// ⚠️ **인용해도 되는 sha 는 `main` 의 조상뿐이다.** 이 저장소는 스쿼시 머지라(부모 1개) PR
// 브랜치의 커밋은 머지 후 어떤 ref 에서도 도달할 수 없고, `fetch-depth: 0` 도 그것을 가져오지
// 않는다(`refs/pull/*` 는 받지 않는다). 그런 sha 를 인용하면 **글쓴이 말고는 아무도 못 읽는다** —
// 그때의 실패는 오탐이 아니라 참이다. 실측(2026-09-02): 현재 두 참조 모두
// `git merge-base --is-ancestor <sha> origin/main` 통과.
const ARCHIVE_BLOB = /git show ([0-9a-f]{7,40}):([^\s`'")]+)/g
function checkArchiveBlobRefs(rel, lines) {
  for (const [i, line] of lines.entries()) {
    for (const m of line.matchAll(ARCHIVE_BLOB)) {
      const ref = `${m[1]}:${m[2]}`
      blobRefs++
      if (blobRefSeen.has(ref)) continue
      blobRefSeen.set(ref, `${rel}:${i + 1}`)
      let ok = false
      try {
        execFileSync('git', ['-C', ROOT, 'cat-file', '-e', ref], { stdio: 'ignore' })
        ok = true
      } catch {
        ok = false
      }
      if (!ok) {
        errors.push(
          `${rel}:${i + 1} 아카이브 참조가 해석되지 않는다: git show ${ref} — 이 명령이 그 판정의 ` +
            `유일한 소재지다(계획서는 아카이브되고 읽는 명령만 남는다). sha·경로가 틀렸거나, ` +
            `클론이 얕다(체크아웃에 fetch-depth: 0 이 필요하다 — 실측: depth=1 에서 두 참조 모두 실패).`,
        )
      }
    }
  }
}

// 검사 10d — 문서가 **문서를 줄 번호로** 인용하지 않는다(`ci.md:62` · `process.md:112`).
//
// ⚠️ 왜 실패인가: 줄 번호는 그 문서의 아무 편집에나 밀리는데 맞는지 대조할 오라클이 없다(인용문이 없으면
// 무엇을 가리켰는지조차 모른다). 실측(2026-12-16, 등록부 crossdoc-line-citations): 문서→문서 인용 5건 중
// 4건이 이미 엉뚱한 줄을 가리켰다 — 규칙 문서 셋의 `ci.md:62` 는 CRLF 포매터가 아니라 배포 시크릿 줄이었다.
// 그 다섯은 전부 블록 주석 안에 있었다 — 그래서 주석을 벗기지 않은 원문을 본다. 펜스 안(출력 예시)은 뺀다.
// 대신 절 제목(「Local ↔ CI divergence」 · §3)이나 인용문으로 가리킨다.
// 예외는 둘 — 등록부(`remaining-work.md`)의 `· \`path:line\`` 은 항목의 「등록 당시 위치」라는 형식이고,
// CHANGELOG 원장(월별 보관본 포함)은 날짜가 붙은 append-only 이력이다.
const DOC_LINE_CITE = /(?<![\w./-])((?:[\w.-]+\/)*[\w.-]+\.md):(\d+)(?![\w.])/g
const DOC_LINE_CITE_EXEMPT = new Set(['docs/superpowers/plans/remaining-work.md', 'CHANGELOG.md'])
let docLineCiteFiles = 0
function checkDocLineCitations(rel, lines) {
  if (DOC_LINE_CITE_EXEMPT.has(rel) || ledger.VOLUME_RE.test(rel)) return
  docLineCiteFiles++
  let inFence = false
  for (const [i, line] of lines.entries()) {
    if (/^\s*```/.test(line)) { inFence = !inFence; continue }
    if (inFence) continue
    for (const m of line.matchAll(DOC_LINE_CITE)) {
      errors.push(
        `${rel}:${i + 1} 문서를 줄 번호로 인용한다: ${m[0]} — 줄 번호는 그 문서의 편집마다 밀리고 대조할 ` +
          `오라클이 없다(검사 10d). 절 제목이나 인용문으로 가리켜라(예: \`.claude/rules/ci.md\` 의 「Local ↔ CI divergence」 절).`,
      )
    }
  }
}

// 검사 10e — 매 세션 주입되는 문서(어느 깊이든 `CLAUDE.md` · `.claude/rules/**.md`)에 맨 이슈·PR 번호(`#N`)를 적지 않는다.
//
// ⚠️ 왜: CLAUDE.md 「문서 규칙」이 「PR 번호는 커밋 메시지에」를 선언하는데 그 문서 자신이 어겼고 계측기가 없었다
// (등록부 doc-rule-self-violation). 맨 번호는 이 저장소의 PR 로 읽힌다 — `.claude/rules/php.md` 의 `#543` 은
// firebase/php-jwt 의 이슈였는데 이 저장소의 무관한 PR #543 과 겹쳤다. 남의 것이면 `owner/repo#N` 으로 쓴다.
// 블록 주석은 주입되지 않으므로 벗기고 본다 — 주입 모델은 검사 8 과 같은 `scanLoaded`(줄 머리 `<!--` · 펜스 안은 본문)와
// 같은 줄에서 닫히는 주석이다. 문서 전체 `/<!--[\s\S]*?-->/` 는 쓰지 않는다(`withoutHtmlComments` 머리의 fail-open).
// 이력·측정 로그 일반은 정규식 오라클이 수렴하지 않아 보지 않는다 — 이 검사는 번호 하나만 잰다.
const INJECTED_DOC = /(^|\/)CLAUDE\.md$|^\.claude\/rules\/.+\.md$/
const BARE_ISSUE_REF = /(?<![\w/#&$-])#\d+(?![\w-])/g
let injectedDocFiles = 0
function checkInjectedIssueRefs(rel, raw) {
  if (!INJECTED_DOC.test(rel)) return
  injectedDocFiles++
  const { text, at } = scanLoaded(raw)
  let inFence = false // 펜스 안은 글자 그대로 주입된다 — 주석 꼴도 벗기지 않는다
  for (const [k, line] of text.split('\n').entries()) {
    if (/^[ \t]*(```|~~~)/.test(line)) inFence = !inFence
    for (const m of (inFence ? line : stripClosedComments(line)).matchAll(BARE_ISSUE_REF)) {
      errors.push(
        `${rel}:${at[k]} 매 세션 주입되는 문서에 맨 이슈·PR 번호가 있다: ${m[0]} — 경위는 커밋·PR 본문의 몫이다` +
          `(CLAUDE.md 「문서 규칙」 · 검사 10e). 근거면 시험 이름·경로로, 남의 저장소면 owner/repo#N 으로, 경위면 블록 주석으로.`,
      )
    }
  }
}

function checkAnchors(file, rel, lines) {
  let inFence = false
  for (const line of lines) {
    if (/^\s*```/.test(line)) { inFence = !inFence; continue }
    if (inFence) continue
    for (const m of line.matchAll(/\[[^\]]*\]\(([^)\s]+)\)/g)) {
      const href = m[1]
      const hash = href.indexOf('#')
      if (hash < 0) continue
      const anchor = decodeURIComponent(href.slice(hash + 1))
      if (!anchor) continue
      const dest = href.slice(0, hash)
      let target
      if (dest === '') target = file // 같은 문서 안의 앵커
      else if (SELF_BLOB.test(dest)) target = resolve(ROOT, SELF_BLOB.exec(dest)[1])
      else if (looksLikeRepoPath(dest)) target = resolve(file, '..', dest)
      else continue // 외부 URL — 우리가 판정할 수 없다
      if (!/\.md$/i.test(target)) continue
      const slugs = headingSlugs(target)
        // ⚠️ 여기 「대상 부재는 검사 5가 보고한다」고 적혀 있었는데 **거짓이었다** — 검사 5의
        // 링크 정규식은 상대 경로만 대상으로 삼아 절대 self-link 를 아예 보지 않는다(실측:
        // 없는 파일을 가리키는 절대 self-link 를 넣어도 exit 0 이었다). 아래 checkSelfBlobTargets
        // 가 그 부재를 본다 — 앵커가 있든 없든.
        if (slugs === null) continue
      anchorsChecked++
      if (!slugs.has(anchor)) {
        errors.push(
          `${rel} 앵커 대상 없음: ${href} — ${relative(ROOT, target).replace(/\\/g, '/')}에 그 헤딩이 없다`,
        )
      }
    }
  }
}

// "다른 8개 언어"·"선행 7개 언어"류는 전체 언어 수에 대한 주장이 아니라 "이 언어를 제외한
// 나머지"·"이 언어보다 먼저 추가된 언어들"을 가리키는 상대 기수다 — 언어가 하나 늘 때마다
// 이 문구도 전부 갱신해야 하는 건 아니므로(무의미한 수정 부담) 구조적으로 대조 대상이 아니다.
// 숫자 바로 앞(공백 제외)이 이 마커 중 하나로 끝나면 검사 6에서 건너뛴다.
const RELATIVE_COUNT_MARKERS = ['다른', '그 외', '나머지', '선행', '외']

// 영문 문서의 언어 수 주장. 한글 "N개 언어"와 달리 영어는 **총계와 부분집합을 어순으로
// 구분하지 못한다** — "eight languages ship a wheel, Go differs"는 참인 부분집합 서술이지
// 기수 드리프트가 아니다(실측: 그런 문장이 저장소에 8개 있다). 그래서 앞말 마커를 빼는
// 방식이 아니라 **총계 마커를 매치 안에 넣는다** — `all`/`across`가 붙은 것만 "전부 N개"
// 주장으로 읽는다. 그 결과 오탐 0이고, 대신 `of the nine languages`처럼 총계를 다르게
// 쓴 자리는 잡지 않는다. ⚠️ **언어 수를 문서에 적어야 한다면 `all N language(s)`로 쓴다** —
// 그 표기만 이 가드가 본다.
// 뒤 명사는 단수도 받는다(`all nine language SDKs`·`all nine language directories`) —
// 규약을 따랐는데도 가드를 피해가는 형태가 실제로 3곳 있었다(DEPLOY:3 · CONTRIBUTING:3 ·
// security.md:18). 규약대로 썼는데 안 잡히는 것이 규약을 어긴 것보다 나쁘다.
const EN_NUMBER_WORDS = {
  one: 1, two: 2, three: 3, four: 4, five: 5, six: 6,
  seven: 7, eight: 8, nine: 9, ten: 10, eleven: 11, twelve: 12,
}
const EN_COUNT_RE = new RegExp(
  String.raw`\b(?:all|across)\s+(\d{1,2}|${Object.keys(EN_NUMBER_WORDS).join('|')})\s+language(?:s)?\b`,
  'gi',
)

// 검사 6 — "N개 언어" 기수가 scripts/lib/deploy-facts.sh 의 DEPLOY_LANGS 와 맞는가. 예방적
// 검사라 기본은 경고. docs/superpowers/** 와 (자가테스트 픽스처가 합성하는)
// docs/governance/history.md·docs/governance/verification-log*.md ·CHANGELOG.md 는
// 그 시절 언어 수를 정당하게 말하는 이력 문서라 제외한다. 운영 트리에는 history.md·
// verification-log* 가 더 이상 없지만, 픽스처가 같은 경로를 만들어 제외가 공허하지
// 않음을 증명하므로 분기를 지우지 않는다. ⚠️ CHANGELOG.md 를 뒤늦게 넣은 이유:
// 항목마다 날짜가 붙은 append-only 이력이라 "8개 언어 하네스 (2026-07-07)"는
// **당시 사실로 옳다**. 제외 전에는 언어가 하나 늘 때마다 과거 항목이 자동으로
// 경고가 됐고(9번째 Kotlin 추가 시 실제로 2건 발생), 그걸 없애는 유일한 방법이
// **이력을 거짓으로 고쳐 쓰는 것**이라 가드가 잘못된 수정을 유도하고 있었다.
// 상대 기수(위 RELATIVE_COUNT_MARKERS)도 구조적으로
// 총 언어 수와 무관하므로 제외한다 — "9개 언어" · "8개 언어 폴리글랏"처럼 전체 언어 수를
// 절대값으로 주장하는 문구만 대조 대상이다.
// ⚠️ 지역 변수를 `facts`로 짓지 말 것 — 모듈 스코프의 카운터 `let facts`를 섀도잉한다.
function checkCardinality() {
  let deployFacts
  try {
    deployFacts = readFileSync(join(ROOT, 'scripts/lib/deploy-facts.sh'), 'utf8')
  } catch {
    return // 이 트리엔 배포사실 SSOT가 없다(가드 자신의 격리된 테스트 픽스처 등) — 스킵.
  }
  const m = /DEPLOY_LANGS="([^"]+)"/.exec(deployFacts)
  if (!m) {
    ;(STRICT ? errors : warnings).push('scripts/lib/deploy-facts.sh 에서 DEPLOY_LANGS 를 찾지 못함')
    return
  }
  const n = m[1].trim().split(/\s+/).length
  for (const f of walk(ROOT)) {
    const rel = relative(ROOT, f).replace(/\\/g, '/')
    if (rel.startsWith('docs/superpowers/')) continue // 진행 계획·이력 문서는 당시 기준이 맞다
    if (rel === 'docs/governance/history.md') continue // 픽스처용 — 운영 트리엔 없음
    if (/^docs\/governance\/verification-log.*\.md$/.test(rel)) continue // 픽스처용 — 운영 트리엔 없음
    if (rel === 'CHANGELOG.md' || ledger.VOLUME_RE.test(rel)) continue // 위와 동일 — 항목마다 날짜가 붙은 append-only 이력(월별 보관본 포함)
    // 위와 동일 — docs/README.md 는 **이력 문서들의 색인**이라, 각 줄이 대상 문서의 제목을
    // 인용한다. 제목 자체가 "하네스 5개 언어 확장 설계"처럼 당시 기수를 담고 있고(그게 그 문서의
    // 실제 H1이다) 지도가 그것을 다르게 적으면 오히려 거짓이 된다.
    // ⚠️ 이 면제는 **지도가 현재 상태를 주장하지 않는다는 전제** 위에서만 정당하다. 한때
    // 지도에 "9개 언어 각각의 설치…" 같은 현재값 여섯 줄이 있었고, 그것들은 9가 마침 현재값이라
    // 통과했을 뿐 10번째 언어가 들어오는 순간 조용히 썩었을 것이다 — 그리고 이 면제가 그걸
    // 가렸을 것이다. 지금은 전부 "언어마다"·"각 언어"로 고쳐 두었다. **지도에 현재 언어 수를
    // 다시 적지 말 것** — 그런 사실은 CLAUDE.md 소관이고, 지도의 마지막 칸은 "그 문서에만
    // 있는 것"만 말한다.
    if (rel === DOCS_MAP) continue
    const text = readFileSync(f, 'utf8')
    for (const x of text.matchAll(/(\d+)개 언어/g)) {
      if (Number(x[1]) === n) continue
      // 매치 직전(공백은 무시) 텍스트가 상대 기수 마커로 끝나면 "전체 언어 수" 주장이
      // 아니므로 건너뛴다("다른 8개 언어"·"선행 7개 언어" 등).
      const before = text.slice(Math.max(0, x.index - 8), x.index).trimEnd()
      if (RELATIVE_COUNT_MARKERS.some((mk) => before.endsWith(mk))) continue
      ;(STRICT ? errors : warnings).push(`${rel} "${x[1]}개 언어" ≠ DEPLOY_LANGS ${n}개`)
    }
    for (const x of text.matchAll(EN_COUNT_RE)) {
      const raw = x[1].toLowerCase()
      const claimed = EN_NUMBER_WORDS[raw] ?? Number(raw)
      if (claimed === n) continue
      ;(STRICT ? errors : warnings).push(`${rel} "${x[0]}" ≠ DEPLOY_LANGS ${n}개`)
    }
  }
}

for (const file of walk(ROOT)) {
  const rel = relative(ROOT, file).replace(/\\/g, '/')
  const raw = readFileSync(file, 'utf8')
  const lines = raw.split(/\r?\n/)
  checkUnclosedComment(rel, raw)
  checkLinks(file, rel, lines)
  checkAnchors(file, rel, lines)
  checkSelfBlobTargets(file, rel, lines)
  checkArchiveBlobRefs(rel, lines)
  checkDocLineCitations(rel, lines)
  checkInjectedIssueRefs(rel, raw)
  let inFence = false
  for (let i = 0; i < lines.length; i++) {
    if (/^\s*```/.test(lines[i])) { inFence = !inFence; continue }
    if (inFence) continue // 펜스 안의 앵커 문법은 예시일 뿐 실제 앵커가 아니다.
    // 앵커는 trim한 줄 전체와 정확히 일치해야 한다 — 앵커 문법을 설명하는 산문이
    // 인라인 백틱으로 같은 줄에 앞뒤 텍스트와 함께 등장하면(예: "- Produces: 앵커
    // 문법 `<!-- doc-guard: ... -->` + 뒤따르는 표.") 그건 선언이 아니라 설명이므로
    // 무시해야 한다. 실제 앵커는 언제나 자신만으로 한 줄을 이룬다.
    const trimmed = lines[i].trim()
    const exact = /^<!--\s*doc-guard:\s*(.*?)\s*-->$/.exec(trimmed)
    if (!exact) {
      // 줄 전체 일치는 아니다. 그래도 앵커 문법이 이 줄 어딘가에 나타난다면 두
      // 갈래뿐이다 — (a) 그 앵커 텍스트가 인라인 백틱 한 쌍으로 통째로 감싸여
      // 있으면 문법을 설명하는 산문(무시, 위 사례와 동일 취급), (b) 그 외의
      // 모든 형태(리스트 불릿 아래 들여쓰기, 후행 텍스트 등 — 백틱 없이 등장)는
      // 선언처럼 보이지만 이 가드에게는 절대 인식되지 않는다. 후자를 조용히
      // 넘기면 "선언인데 무효화됨"이 침묵 통과하는 것과 같은 부류의 결함이므로,
      // 명시 에러로 fail-closed 한다.
      const loose = /<!--\s*doc-guard:\s*(.*?)\s*-->/.exec(trimmed)
      if (loose) {
        const before = trimmed[loose.index - 1]
        const after = trimmed[loose.index + loose[0].length]
        const backtickWrapped = before === '`' && after === '`'
        if (!backtickWrapped) {
          errors.push(
            `${rel}:${i + 1} 앵커처럼 보이지만 줄 전체와 정확히 일치하지 않아 인식되지 않는다 — 선언이라면 그 줄 하나만으로 앵커여야 하고(들여쓰기·후행 텍스트 불가), 문법을 설명하는 산문이라면 인라인 백틱으로 전체를 감싸야 한다`,
          )
        }
      }
      continue
    }
    anchors++
    const attrs = parseAttrs(exact[1])

    // kind=runtime은 표가 아니라 앵커 뒤 인라인 코드 한 개(백틱)로 표기된 단일
    // 최소 런타임 값을 검사한다 — kind=dep의 min/표 처리와 무관하므로 여기서
    // 갈라져 별도로 완결 처리하고 continue한다.
    // kind=compat 은 호환성 표 하나 — 행마다 그 판의 태그와 대조한다(checkCompatTable 주석).
    if (attrs.kind === 'compat') {
      checkCompatTable(rel, lines, i)
      continue
    }
    if (attrs.kind === 'runtime') {
      const spec = RUNTIME[attrs.lang]
      if (!spec) {
        errors.push(`${rel}:${i + 1} 알 수 없는 lang=${attrs.lang}`)
        continue
      }
      const [srcRel, pick] = spec
      let actual
      try {
        actual = pick(readFileSync(join(ROOT, srcRel), 'utf8'))
      } catch (e) {
        errors.push(`${rel}:${i + 1} ${srcRel} 읽기 실패: ${e.message}`)
        continue
      }
      if (!actual) {
        errors.push(`${rel}:${i + 1} ${srcRel} 에서 최소 런타임을 추출하지 못함`)
        continue
      }
      // 앵커 뒤 3줄 안의 첫 백틱 스팬이 아니라, 숫자를 포함해 "버전 모양"인
      // 첫 백틱 스팬을 주장으로 삼는다 — 그래야 버전보다 먼저 등장하는
      // 디코이 백틱 용어(코드명 등)를 건너뛴다.
      const claimText = lines.slice(i + 1, i + 4).join('\n')
      const claim = [...claimText.matchAll(/`([^`]+)`/g)].find((m) => /\d/.test(m[1]))
      if (!claim) {
        errors.push(`${rel}:${i + 1} 런타임 앵커 뒤 3줄 안에 숫자를 포함한 백틱 버전 표기가 없음`)
        continue
      }
      facts++
      if (normalizeVersion(claim[1]) !== normalizeVersion(actual)) {
        errors.push(`${rel}:${i + 1} ${attrs.lang} 최소 런타임 문서=${claim[1]} 실제=${actual} (${srcRel})`)
      }

      // 오라클 B — 최신 릴리스 태그가 방출한 값(= 소비자가 지금 받는 것).
      // ⚠️ facts 를 올리지 않는다. 격차는 릴리스로 닫히면 사라지므로, 여기서 세면
      //    --min-facts 래칫이 "릴리스하면 CI 가 빨개진다"는 뒤틀린 유인을 만든다.
      runtimeAnchors++
      if (inGitRepo()) {
        const declared = attrs.published
        const pub = publishedRuntime(attrs.lang)
        if (pub.tag) publishedOracleHits++
        const where = `${rel}:${i + 1} ${attrs.lang}`
        if (!pub.tag) {
          // 아직 한 번도 게시되지 않은 언어 — 대조할 게시본이 없다.
          if (declared) errors.push(`${where} published=${declared} 인데 릴리스 태그가 없다`)
        } else if (pub.error) {
          errors.push(`${where} 게시본 하한을 확인하지 못했다: ${pub.error} — 스킵하지 않는다(공허 방지)`)
        } else if (normalizeVersion(pub.value) !== normalizeVersion(actual)) {
          // 격차: 트리는 곧, 게시본은 지금. 문서가 그것을 **기록해야** 통과한다.
          if (!declared) {
            errors.push(
              `${where} 트리=${actual} 인데 게시본(${pub.tag})=${pub.value} 다 — 이 문단은 소비자에게 거짓을 말한다. ` +
                `격차를 기록하려면 앵커에 published=${pub.value} 를 달고 본문에 그 값을 적어라`,
            )
          } else if (normalizeVersion(declared) !== normalizeVersion(pub.value)) {
            errors.push(`${where} published=${declared} 인데 게시본(${pub.tag})은 ${pub.value} 다`)
          } else if (!mentionsValue(proseBlockAt(lines, i + 1), pub.value)) {
            errors.push(
              `${where} published=${pub.value} 가 본문에 안 보인다 — HTML 주석은 독자에게 보이지 않으므로 문단이 그 값을 말해야 한다`,
            )
          }
        } else if (declared) {
          errors.push(
            `${where} 격차가 없는데(트리=게시본=${actual}) published=${declared} 가 남아 있다 — 릴리스로 닫혔으면 속성을 지운다`,
          )
        }
      }
      continue
    }

    // kind=count는 앵커 뒤 3줄 안의 **정수만 담은 첫 백틱 스팬**을, COUNTS가 지정한
    // 열거의 결과와 대조한다. 표가 아니라 산문 속 한 수를 겨누므로 kind=dep의 표
    // 처리와 무관하고, 여기서 갈라져 완결 처리한다.
    if (attrs.kind === 'count') {
      const spec = COUNTS[attrs.source]
      if (!spec) {
        errors.push(
          `${rel}:${i + 1} 알 수 없는 source=${attrs.source} — 아는 것: ${Object.keys(COUNTS).join(' · ')}`,
        )
        continue
      }
      const [srcRel, count] = spec
      let actual
      try {
        actual = count(readFileSync(join(ROOT, srcRel), 'utf8'))
      } catch (e) {
        errors.push(`${rel}:${i + 1} ${srcRel} 읽기 실패: ${e.message}`)
        continue
      }
      if (actual === null) {
        // 추출이 0을 냈다 = 열거 자체를 못 찾았다. 스킵하면 이 앵커가 조용히 무력화된다.
        errors.push(`${rel}:${i + 1} ${srcRel} 에서 '${attrs.source}' 열거를 세지 못했다 — 스킵하지 않는다(공허 방지)`)
        continue
      }
      // ⚠️ **첫 것만 보면 안 된다** — 검사된 수 옆에 두 번째 주장을 밀어 넣고 초록으로
      // 지나갈 수 있다(독립 검토 레그가 실측으로 지목: `8`개인데 다른 곳은 `99` → 통과).
      // 창 안의 정수 백틱은 **정확히 하나**여야 한다. 수를 둘 말하려면 앵커를 둘 둔다.
      // 정수가 아닌 백틱(`process.md` 등)은 세지 않으므로 산문을 제약하지 않는다.
      const claims = [...lines.slice(i + 1, i + 4).join('\n').matchAll(/`(\d+)`/g)]
      if (claims.length === 0) {
        errors.push(
          `${rel}:${i + 1} count 앵커 뒤 3줄 안에 백틱으로 감싼 정수가 없다 — 이 가드가 보는 표기는 \`N\` 뿐이다`,
        )
        continue
      }
      if (claims.length > 1) {
        errors.push(
          `${rel}:${i + 1} count 앵커 뒤 3줄 안에 정수 백틱이 ${claims.length}개다(${claims.map((c) => c[1]).join(' · ')}) — ` +
            `어느 것이 주장인지 가드가 고를 수 없다. 수를 둘 말하려면 앵커를 둘 둔다`,
        )
        continue
      }
      const claim = claims[0]
      countAnchors++
      facts++
      if (Number(claim[1]) !== actual) {
        errors.push(
          `${rel}:${i + 1} '${attrs.source}' 문서=${claim[1]} 실제=${actual} (${srcRel} 를 세었다)`,
        )
      }
      continue
    }

    // kind=ignores는 dependabot.yml의 `ignore` 목록을 앵커 **바로 다음 문단**(빈 줄
    // 전까지)의 인라인 코드 스팬과 대조한다. kind=dep의 표 처리가 닿지 않는 자리다 —
    // 그 목록은 산문이고, 가드가 없는 동안 "네 종류"가 8건 중 5건만 덮은 채 살았다.
    // 방향은 양쪽이다: ignore를 늘리면 문단이 빨개지고, ignore를 지우면 min이 빨개진다.
    if (attrs.kind === 'ignores') {
      let src
      try {
        src = readFileSync(join(ROOT, attrs.source), 'utf8')
      } catch (e) {
        errors.push(`${rel}:${i + 1} ${attrs.source} 읽기 실패: ${e.message}`)
        continue
      }
      const names = [...src.matchAll(/^\s*-\s*dependency-name:\s*['"]?([^'"#\s]+)['"]?/gm)].map((m) => m[1])
      const floor = attrs.min === undefined ? 1 : Number(attrs.min)
      if (!Number.isInteger(floor) || floor < 1) {
        errors.push(`${rel}:${i + 1} min='${attrs.min}' 은 1 이상의 정수가 아님 — fail-closed 탐지기가 무력화됨`)
        continue
      }
      if (names.length < floor) {
        errors.push(
          `${rel}:${i + 1} ${attrs.source} 의 ignore ${names.length}건 < min=${floor} — 핀이 풀렸다면 이 문단과 min을 함께 줄여라`,
        )
        continue
      }
      const para = []
      for (let j = i + 1; j < lines.length && lines[j].trim() !== ''; j++) para.push(lines[j])
      const spans = new Set([...para.join('\n').matchAll(/`([^`]+)`/g)].map((m) => m[1]))
      // 문서는 마지막 세그먼트로 줄여 쓸 수 있다(`dtolnay/rust-toolchain` → `rust-toolchain`).
      // ⚠️ npm 스코프 이름(`@types/node`)은 예외다 — 거기서 `/` 뒤를 허용하면 `node` 같은
      // 흔한 낱말 하나로 항목이 덮인 것처럼 보여 가드가 조용히 헐거워진다.
      const missing = names.filter((n) => {
        const forms = new Set([n, n.slice(n.lastIndexOf(':') + 1)])
        if (!n.startsWith('@')) forms.add(n.slice(n.lastIndexOf('/') + 1))
        return ![...forms].some((f) => spans.has(f))
      })
      facts += names.length
      if (missing.length) {
        errors.push(
          `${rel}:${i + 1} ${attrs.source} 의 ignore 중 이 문단이 안 적은 것: ${missing.join(', ')} — 목록이 없으면 다음 세션이 오탐으로 지운다`,
        )
      }
      continue
    }

    let min
    if (attrs.min === undefined) {
      min = 1
    } else {
      const n = Number(attrs.min)
      if (!Number.isInteger(n) || n < 1) {
        errors.push(`${rel}:${i + 1} min='${attrs.min}' 은 1 이상의 정수가 아님 — fail-closed 탐지기가 무력화됨`)
        continue
      }
      min = n
    }

    let source
    try {
      source = extract(attrs.source)
    } catch (e) {
      errors.push(`${rel}:${i + 1} 소스 추출 실패 (${attrs.source}): ${e.message}`)
      continue
    }
    depSources.set(attrs.source, source)
    if (!depCovered.has(attrs.source)) depCovered.set(attrs.source, new Set())
    // `undocumented=N` — 이 매니페스트에서 **일부러 문서에 싣지 않는** 항목 수. 한 파일을
    // 여러 앵커가 나눠 덮으므로 파일 단위로 합산한다. 없으면 0(= 전부 문서화한다는 선언).
    if (attrs.undocumented !== undefined) {
      const u = Number(attrs.undocumented)
      if (!Number.isInteger(u) || u < 0) {
        errors.push(`${rel}:${i + 1} undocumented='${attrs.undocumented}' 은 0 이상의 정수가 아니다`)
      } else {
        depUndoc.set(attrs.source, (depUndoc.get(attrs.source) ?? 0) + u)
      }
    }

    const rows = tableAt(lines, i + 1)
    if (rows === null) {
      errors.push(`${rel}:${i + 1} 앵커 뒤에 표가 없다`)
      continue
    }
    // 백틱 좌표가 없어 **추출기가 통째로 버린** 행 중 숫자를 담은 것. 그 숫자는 이 앵커
    // 아래 있으면서도 대조되지 않는다 — 저장소 규칙이 「숫자는 기계 검증 가능한 형태로
    // 두고, 그럴 수 없으면 두지 않는다」이므로 둘 중 하나를 고르게 한다.
    for (const claim of rows.proseClaims) {
      errors.push(
        `${rel}:${i + 1} 앵커 아래 행의 버전이 아무도 검증하지 않는다(좌표가 백틱이 아니라 산문이라 추출기가 행을 통째로 버린다): ${claim} — 좌표를 \`백틱\`으로 적어 행을 나누거나, 숫자를 빼고 이름만 남겨라(원천은 ${attrs.source} 다)`,
      )
    }

    let checked = 0
    for (const { coord, ver } of rows) {
      // 검사 2용 수집 — 실제 소스 대조와 무관하게, 이 좌표를 이 문서가 무엇이라
      // 주장하는지 전부 기록해 둔다(전체 순회 종료 후 문서 간 대조에 사용).
      // ⚠️ 키는 **생태계 + 좌표**다. 맨 좌표로 키하면 이름이 겹치는 다른 생태계 패키지가
      // 충돌한다(`ecosystemOf` 주석의 npm/cargo `testcontainers` 실측).
      const key = `${ecosystemOf(attrs.source)} ${coord}`
      if (!seen.has(key)) seen.set(key, [])
      seen.get(key).push({ rel, ver, coord })

      const actual = source.get(coord)
      if (actual === undefined) {
        errors.push(`${rel}:${i + 1} 좌표 '${coord}' 를 ${attrs.source} 에서 찾지 못함`)
        continue
      }
      depCovered.get(attrs.source).add(coord)
      const unresolved = /^\$\{([\w.\-]+)\}$/.exec(actual)
      if (unresolved) {
        errors.push(`${rel}:${i + 1} '${coord}' 버전 속성 \${${unresolved[1]}} 을 ${attrs.source} 리액터에서 해석하지 못함`)
        continue
      }
      checked++
      // 의존성 표는 **연산자까지 포함해** 대조한다(normalizeRequirement — 그 주석에 이유가 있다).
      // 표기 차이(`net` 접두·끝의 `+`·go의 3부 버전 등)는 여전히 흡수하되, 핀 방식(`=` ↔ `^` ↔ `~`)은
      // 값의 일부로 취급한다. 즉 문서 표 셀은 빌드 파일이 쓴 대로 적어야 한다.
      if (normalizeRequirement(actual) !== normalizeRequirement(ver)) {
        errors.push(`${rel}:${i + 1} '${coord}' 문서=${ver} 실제=${actual} (${attrs.source})`)
      }
    }
    if (checked < min) {
      errors.push(`${rel}:${i + 1} 추출 ${checked}건 < min=${min} — 형식이 바뀌어 가드가 무력화됐을 수 있음`)
    }
    facts += checked
  }
}

// 검사 2 — 같은 좌표를 여러 문서가 서로 다른 값으로 주장하면 실패한다. 각자
// 자기 소스와는 일치해도(검사 1 GREEN) 문서끼리 모순되면 그 자체가 결함이다
// (실제로 Java 표 11.37.2 ↔ Kotlin 표 11.38.1 불일치가 사람 손으로 발견됐다).
for (const [key, hits] of seen) {
  const vers = [...new Set(hits.map((h) => h.ver))]
  if (vers.length > 1) {
    // 메시지에는 생태계 접두 없이 좌표만 — 사람이 찾을 문자열은 그것이다.
    errors.push(`좌표 '${hits[0].coord}' (${key.split(' ')[0]}) 가 문서마다 다름: ${hits.map((h) => `${h.rel}=${h.ver}`).join(' vs ')}`)
  }
}

// 검사 2b — 역방향. 매니페스트에 있는데 어느 문서도 안 적은 좌표의 **수**가, 앵커들이
// `undocumented=N` 으로 선언한 수와 같아야 한다.
//
// ⚠️ **왜 「전부 문서화하라」가 아닌가**: 매니페스트에는 문서 표에 실을 이유가 없는 항목이
// 있다(플러그인·전이 고정·도구 전용). 그것을 강제하면 규칙이 무시되는 쪽으로 끝난다.
// 그래서 강제하는 것은 **숫자가 맞는가**다 — 의존성이 하나 늘면 표가 자라거나 `undocumented`
// 가 오르거나 둘 중 하나가 diff 에 보인다. 조용히 늘 수 있는 길이 없다.
// ⚠️ 그 수는 「다시 맞추는 상수」가 아니라 **래칫**이다(doc-budget 과 같은 꼴) — 바꾸는
// 행위 자체가 사람 판정이고, 바꾸지 않으면 가드가 먼저 운다.
// 역방향에서 **애초에 세지 않는** 부류. 둘 다 「우리가 고른 의존성이 아니다」가 이유이고,
// 세면 수가 남의 결정에 따라 흔들려 `undocumented` 가 다시 맞추는 상수로 전락한다.
//   (a) go.mod 의 `// indirect` — CLAUDE.md 가 「우리가 고른 것이 아니다」라고 못 박는다.
//       실측 2026-09-22: require 58 중 **56 이 indirect** 다. 세면 dependabot 이 전이 하나만
//       올려도 이 가드가 울고, 그때 사람이 하는 일은 숫자를 다시 맞추는 것뿐이다.
//   (b) pom.xml 리액터의 `${project.groupId}:${project.artifactId}` — 모듈 자기 참조이지
//       의존성이 아니다(해석되지 않은 좌표 자리표시자).
function reverseSkip(src, coord, raw) {
  if (src.endsWith('go.mod')) {
    const re = new RegExp(`^\\s*${coord.replace(/[.*+?^${}()|[\\]\\\\]/g, '\\$&')}\\s+\\S+\\s*//\\s*indirect`, 'm')
    return re.test(raw)
  }
  if (src.endsWith('pom.xml')) return coord.includes('${')
  return false
}

for (const [src, map] of depSources) {
  const covered = depCovered.get(src) ?? new Set()
  let raw = ''
  try {
    raw = readFileSync(join(ROOT, src), 'utf8')
  } catch {
    raw = ''
  }
  const missing = [...map.keys()].filter((c) => !covered.has(c) && !reverseSkip(src, c, raw)).sort()
  const declared = depUndoc.get(src) ?? 0
  if (missing.length === declared) continue
  const shown = missing.slice(0, 12).join(' · ')
  errors.push(
    `${src}: 문서에 없는 좌표가 ${missing.length}개인데 앵커는 undocumented=${declared} 라 말한다 — 표에 넣거나 그 수를 고쳐라(kind=dep 앵커의 \`undocumented=N\`). 미기재: ${shown}${missing.length > 12 ? ` … 외 ${missing.length - 12}` : ''}`,
  )
}

// 검사 8 — 크기 래칫. `<!-- doc-budget: max-bytes=N [max-lines=M] -->`를 담은 문서가 상한을
// 넘으면 실패한다. **목표치가 아니라 래칫이다** — 지금 크기를 상한으로 박아 재성장만 막고,
// 줄일 때마다 사람이 숫자를 함께 내린다(올리는 PR은 그 자체가 리뷰 신호가 된다).
//
// 왜 산문 규칙으로 부족한가: 문서 재편 설계가 CLAUDE.md 목표를 33 KB로 승인했는데,
// 이관 커밋 직후 44 KB였던 파일이 13일 만에 66 KB가 됐다(+50%). 규칙은 있었고 아무도
// 어기려 하지 않았는데도 그렇게 됐다 — 한 줄씩 늘어나는 것을 사람이 알아챌 수 없기
// 때문이다. 기계만 셀 수 있다.
//
// ⚠️ **재는 것은 raw가 아니라 `loadedText()`, 즉 실제로 컨텍스트에 주입되는 부분이다**(2026-08-17).
// 블록 레벨 HTML 주석은 주입 전에 제거되므로 토큰을 1바이트도 쓰지 않는데, raw를 재던 시절에는
// CLAUDE.md의 그 4,116 B(41줄·주석 13개)가 예산을 잠식했다. 이 저장소는 가드·이관의 **설계 근거를
// 블록 주석으로 남기는** 관용을 쓰므로, 여유가 440 B까지 좁아진 상태에서 기준이 틀리면 "근거를
// 지우는 것"이 예산을 맞추는 최소저항 경로가 된다 — 가장 값진 것을 가장 먼저 깎게 만드는 계측이다.
// (선례: Claude Code 자신이 v2.1.211에서 같은 버그를 고쳤다.) 기준을 바꾸면서 상한도 함께 내려
// **여유(440 B)를 그대로 옮겼다** — 안 그러면 이 변경 자체가 조용한 4,116 B 예산 인상이 된다.
//
// `max-lines`는 선택 축이다(공식 권고가 줄 기준이라 바이트만으로는 그 축이 안 보인다). 없으면
// 줄 수를 보지 않아 기존 앵커를 깨지 않는다.
// ── 검사 8b — 래칫을 **올리는 것** 자체를 본다 ─────────────────────────────────
// 검사 8 은 상한 초과만 본다. 상한을 올려 버리면 그 초과가 사라지므로, 오래 이 가드에는
// **인상 자체를 보는 눈이 없었다**. 실측(2026-09-06): 한 세션에서 거짓 문장을 고치다 예산을
// 네 번 넘겼고(+300 · +236 · +120 · +84B) 네 번 다 사람이 판정해야 했다. 맞춰 깎으면
// 지워지는 것은 **결론에 이르는 명령**이라(CLAUDE.md 문서 규칙) 깎는 것이 답이 아니다.
//
// 규칙(사람 판정 2026-09-06 · 독립 검증 레그 권고):
//   · 인상은 **교환**이어야 한다 — 같은 앵커 주석에 `<옛값> → <새값>` 이 적혀 있어야 한다.
//   · **300B 이하**면 그 기록만으로 통과하고, 넘으면 **여기서 막힌다**.
// ⚠️ **「넘으면 사람 판정」이 오래 거짓이었다**(2026-09-11 정정). 이 검사에는 기록된 판정을
// 받아 주는 분기가 **없고**, 에러 문구는 「판정을 앵커 주석에 적고 리뷰에 올려라」라 인쇄해
// 존재하지 않는 통과 경로를 약속했다. 실측: 8b 가 선 뒤 착지한 인상은 **전부 ≤300B**
// (최대 269B)라 그 분기는 **한 번도 실행된 적이 없다** — 아무도 약속이 비었음을 몰랐다.
// ⚠️ 주석으로 여는 것은 **일부러 하지 않는다.** 주석은 작성자가 그냥 쓰면 되므로 그것으로
// 수치 게이트를 열면 저장소 최초의 **자기 승인** 구멍이 된다. 비교: `published=` 는 기록을
// 받아 주지만 **태그라는 외부 오라클과 다시 대조**한다(자유 서술이 아니다).
//   · 실제 통과 경로는 둘뿐이고 **둘 다 diff 에 보인다**:
//     (1) git 이 소유한 **경위 산문**을 커밋 메시지·PR 로 보낸다 — 실측 2회 모두 이 길로
//         해결됐고 **판정 방법은 한 글자도 깎이지 않았다**(#423 +559B→+248B · KGP +654B→+295B).
//     (2) 판정 방법 자체가 300B 를 넘으면 **이 상수를 같은 PR 에서 올린다** — 그 diff 가 곧
//         사람 판정이고, 주석과 달리 리뷰에서 보인다. ⚠️ 깎아서 맞추지 말 것: 압축이
//         「다시 재는 명령」을 지우면 그건 교환이 아니라 손실이다(CLAUDE.md).
// ⚠️ 퍼센트가 아니라 **절대 바이트**다. 5% 는 가드를 뒤집는다 — 82KB 문서에 4,100B 를
// 무심사로 주고 5.5KB 문서의 300B 인상은 막는다(실측 인상 넷은 84~300B, 파일 크기 15배 차).
// ⚠️ **오라클은 트리가 아니라 `main`** 이다(#415 와 같은 부류) — 트리끼리 비교하면 인상이
// 보이지 않는다. 기준을 못 잡으면 **스킵이 아니라 실패**다(공허 방지).
// 사람 판정으로 한 PR 에 한해 올렸다가 되돌린 이력: 300 → 6200(#1250, 루트 README 재편) → 300 · 300 → 7400(2026-12-18 전체 코드 감사 등록 — 다음 PR 이 되돌린다).
const BUDGET_RAISE_CAP = 7400
// ── 검사 8e — 래칫을 **내리는 것** ─────────────────────────────────────────────
// 위 검사 8 의 머리 주석이 「줄일 때마다 사람이 숫자를 함께 내린다」를 규칙으로 적었지만 그것은
// 산문이었다. 줄인 몫이 상한에 남으면 다음 변경이 그 자리를 **무심사로 다시 채운다** — 8b 는
// 인상만 보므로 그 재성장은 어디서도 안 보인다. 실측(2026-10-28): 예산 31 개 중 30 개는 여유가
// 이미 ≤ 300B 였고(손으로 지켜졌다) 하나만 557B 였다 — 새 정책이 아니라 관행을 기계로 옮긴다.
// 상한은 인상 상한과 같은 300B 다: 문서는 예산에서 위로도 아래로도 300B 넘게 벗어나지 않는다.
// (독립 레그의 반대 — 「줄 때 내리면 다음 정당한 추가가 인상이 된다」 — 는 그 인상이 ≤ 300B 면
//  기록 한 줄로 지나간다는 것으로 답한다. 300B 안의 여유는 남겨 둘 수 있다.)
// ⚠️ **이 저장소에서만 돈다**(8c 와 같은 조건). 자가테스트 픽스처는 큰 예산에 한 줄 본문을 쓴다.
const BUDGET_SLACK_CAP = 300

let budgetBaselineRef = undefined
function baselineRef() {
  if (budgetBaselineRef !== undefined) return budgetBaselineRef
  budgetBaselineRef = null
  if (inGitRepo()) {
    for (const ref of ['origin/main', 'main']) {
      try {
        gitOut(['rev-parse', '--verify', `${ref}^{commit}`])
        budgetBaselineRef = ref
        break
      } catch {
        /* 다음 후보 */
      }
    }
  }
  return budgetBaselineRef
}
// 그 ref 의 앵커. `null` = 그 ref 에 파일이 없다(새 문서). 키가 없으면 그 칸이 `null` 이다.
function budgetAt(ref, rel) {
  try {
    const m = /<!--\s*doc-budget:([^>]*?)-->/.exec(gitOut(['show', `${ref}:${rel}`]))
    const mb = m && /max-bytes=(\d+)/.exec(m[1])
    const mr = m && RAW_KEY.exec(m[1])
    return { max: mb ? Number(mb[1]) : null, raw: mr ? Number(mr[1]) : null }
  } catch {
    return null // 그 ref 에 파일이 없다 = 새 문서
  }
}
// ── 검사 8f — **원본** 래칫(옵트인 `max-raw-bytes=R`) ─────────────────────────────
// 검사 8 은 일부러 적재분만 잰다(블록 주석은 주입되지 않는다 — 위 8 머리 주석). 그래서 예산이
// 묶은 산문은 **주석으로 옮겨 붙는다** — 실측(2026-10-28, 등록부): 2026-09-22 분할 뒤 36 일 동안
// 적재 192,335 → 193,467B(거의 그대로)인데 블록 주석 633 → 60,409B 였고, 원본은 전역 트립와이어의
// 96.8 % 까지 갔다. 주석이 많은 문서에만 원본에도 같은 세 규칙을 건다 — 초과 실패 · `main` 대비 인상은
// 기록 + 300B 이내(8b) · 줄인 몫은 300B 안으로 내린다(8e, 이 저장소에서만). 키를 지우는 것은 무한
// 인상이라 `main` 에 있던 키가 사라지면 실패다(지우려면 이 검사를 고치는 diff 가 사람 판정이다).
// 어느 문서에 거는가는 **사람 판정**이다(2026-10-28: 등록부에만) — 그래서 옵트인이다.
const RAW_KEY = /(?:^|\s)max-raw-bytes=(\d+)/
// 앵커 주석의 인상 기록. `24,159 → 24,380` · `19400 → **19700**` 둘 다 받는다.
function raiseIsLogged(text, from, to) {
  const n = (s) => Number(String(s).replace(/[^\d]/g, ''))
  for (const m of text.matchAll(/([\d,]{3,})\s*B?\s*(?:→|->)\s*\*{0,2}\s*([\d,]{3,})/g)) {
    if (n(m[1]) === from && n(m[2]) === to) return true
  }
  return false
}

function checkDocBudget() {
  const ref = baselineRef()
  let anchors8b = 0
  let baselineHits = 0
  for (const f of walk(ROOT)) {
    const rel = relative(ROOT, f).replace(/\\/g, '/')
    const text = readFileSync(f, 'utf8')
    // ⚠️ 앵커는 문서당 하나, 키는 앵커당 하나다 — 첫 매치만 쓰이므로 앞에 놓인 사본(예시·펜스 속)이 진짜 앵커를
    // 가리고, 키 없는 사본이 앞서면 8f 의 삭제·인상 대조가 통째로 꺼진다(독립 레그 지목 2026-10-28 · 실측: 그때
    // 이 저장소에 앵커가 둘인 문서는 0 개였다). 예시를 적어야 하면 `<!--` 를 빼고 `doc-budget:` 만 쓴다.
    const anchorCount = (text.match(/<!--\s*doc-budget:/g) || []).length
    if (anchorCount === 0) continue
    if (anchorCount > 1) {
      errors.push(`${rel}: doc-budget 앵커가 ${anchorCount}개다 — 첫 매치만 쓰이므로 나머지가 진짜 앵커를 가린다. 하나만 남겨라(예시는 \`<!--\` 를 빼고 적는다)`)
      continue
    }
    // ⚠️ 읽지 못한 앵커는 실패다 — 주석 안의 `>` 하나가 아래 정규식을 끊어 그 문서의 예산 검사가 통째로 사라졌다
    // (2 차 레그 지목 · 실측: 초과 2,006B 인 문서가 무보고, `>` 만 뺀 대조군은 지목됐다 — 적재 예산에도 있던 구멍이다).
    const m = /<!--\s*doc-budget:([^>]*?)-->/.exec(text)
    if (!m) {
      errors.push(`${rel}: doc-budget 앵커를 읽지 못했다 — 주석 안에 \`>\` 가 있거나 \`-->\` 로 닫히지 않았다. 이대로면 이 문서의 예산 검사가 통째로 사라진다`)
      continue
    }
    const spec = m[1]
    // 키도 하나씩, 그리고 읽을 수 있는 꼴(`키=숫자`)이어야 한다 — `max-raw-bytes=12,400` · `max-raw-bytes =12400` 은 키를
    // 조용히 지워 처음 거는 문서에서 8f 를 통째로 껐다(2 차 레그 지목). 쉼표는 인상 기록이 받아 주는 표기라 옮겨 쓰기 쉽다.
    const badKey = ['max-bytes', 'max-lines', 'max-raw-bytes']
      .map((k) => {
        const n = spec.split(k).length - 1
        if (n > 1) return `${rel}: doc-budget 앵커에 ${k} 가 ${n}번 있다 — 첫 값만 쓰여 뒤의 값이 거짓말이 된다`
        if (n === 1 && !new RegExp(`(?:^|\\s)${k}=\\d+(?=\\s|$)`).test(spec)) {
          return `${rel}: doc-budget 앵커의 ${k} 를 읽지 못했다 — \`${k}=<숫자>\` 로 쓴다(쉼표·공백 없이)`
        }
        return null
      })
      .find(Boolean)
    if (badKey) {
      errors.push(badKey)
      continue
    }
    const mb = /max-bytes=(\d+)/.exec(spec)
    const ml = /max-lines=(\d+)/.exec(spec)
    // ⚠️ 앵커는 있는데 max-bytes가 없으면 실패다. 오타 하나(`maxbytes=`)로 래칫이 조용히
    // 사라지는 것이 가드 무력화의 최소저항 경로가 되어서는 안 된다 — 검사 9가 "지도를 지우는
    // 것으로 검사를 없앨 수 없다"를 고정한 것과 같은 이유다.
    if (!mb) {
      errors.push(`${rel}: doc-budget 앵커에 max-bytes=N 이 없다 — 오타 하나로 래칫이 사라져서는 안 된다`)
      continue
    }
    const loaded = loadedText(text)
    const raw = Buffer.byteLength(text, 'utf8')
    const max = Number(mb[1])
    const actual = Buffer.byteLength(loaded, 'utf8')
    if (actual > max) {
      errors.push(
        `${rel}: 적재 ${actual}B > doc-budget ${max}B (초과 ${actual - max}B · raw ${raw}B) — 줄이거나, 늘려야 할 이유가 있다면 앵커의 max-bytes를 함께 올려라(그 변경 자체가 리뷰 대상이다)`,
      )
    }
    if (ml) {
      const maxLines = Number(ml[1])
      const lines = countLines(loaded)
      if (lines > maxLines) {
        errors.push(
          `${rel}: 적재 ${lines}줄 > doc-budget max-lines=${maxLines} (초과 ${lines - maxLines}줄 · raw ${countLines(text)}줄) — 공식 권고는 200줄이다`,
        )
      }
    }

    // 검사 8e — 줄인 몫이 상한에 남지 않는다(근거: BUDGET_SLACK_CAP 머리 주석).
    if (existsSync(join(ROOT, 'scripts/check-docs.mjs')) && max - actual > BUDGET_SLACK_CAP) {
      errors.push(
        `${rel}: 적재 ${actual}B 가 doc-budget ${max}B 보다 ${max - actual}B 작다(여유 상한 ${BUDGET_SLACK_CAP}B) — ` +
          `줄였다면 앵커를 함께 내려라(max-bytes=${actual}). 줄인 몫이 상한에 남으면 다음 변경이 그 자리를 무심사로 다시 채운다`,
      )
    }

    // 검사 8f — 원본 래칫(근거: RAW_KEY 머리 주석). 초과와 여유는 트리만 보고, 인상·삭제는 아래에서 기준과 본다.
    const mr = RAW_KEY.exec(spec)
    const maxRaw = mr ? Number(mr[1]) : null
    if (maxRaw !== null && raw > maxRaw) {
      errors.push(
        `${rel}: 원본 ${raw}B > max-raw-bytes ${maxRaw}B (초과 ${raw - maxRaw}B · 그중 블록 주석 ${raw - actual}B) — ` +
          `이 문서는 주석도 센다. 열린 항목의 긴 메모·경위는 PR 본문·커밋으로 보내고 그 포인터만 남겨라 ` +
          `(새 문서로 옮기지 말 것 — 새 문서는 기준이 없어 어떤 래칫도 그 인상을 못 본다)`,
      )
    }
    if (maxRaw !== null && existsSync(join(ROOT, 'scripts/check-docs.mjs')) && maxRaw - raw > BUDGET_SLACK_CAP) {
      errors.push(
        `${rel}: 원본 ${raw}B 가 max-raw-bytes ${maxRaw}B 보다 ${maxRaw - raw}B 작다(여유 상한 ${BUDGET_SLACK_CAP}B) — ` +
          `줄였다면 앵커를 함께 내려라(max-raw-bytes=${raw}). 줄인 몫이 상한에 남으면 다음 변경이 그 자리를 무심사로 다시 채운다`,
      )
    }

    // 검사 8b — 인상 자체를 본다.
    anchors8b++
    if (!ref) continue
    const at = budgetAt(ref, rel)
    if (at !== null && at.raw !== null) {
      if (maxRaw === null) {
        errors.push(
          `${rel}: 기준(${ref})의 max-raw-bytes=${at.raw} 가 앵커에서 사라졌다 — 원본 래칫을 지우는 것은 무한 인상이다. ` +
            `정말 풀어야 한다면 check-docs.mjs 의 검사 8f 를 고치는 diff 가 사람 판정이고 리뷰에서 보인다`,
        )
      } else if (maxRaw > at.raw) {
        const rdelta = maxRaw - at.raw
        if (!raiseIsLogged(text, at.raw, maxRaw)) {
          errors.push(
            `${rel}: max-raw-bytes 를 ${at.raw} → ${maxRaw} (+${rdelta}B) 로 올렸는데 앵커 주석에 그 기록이 없다 — ` +
              `인상은 교환이어야 하고, 무엇과 바꿨는지가 남아야 한다(\`${at.raw} → ${maxRaw}\` 를 담은 주석)`,
          )
        }
        if (rdelta > BUDGET_RAISE_CAP) {
          errors.push(
            `${rel}: max-raw-bytes 인상 +${rdelta}B 가 무심사 상한 ${BUDGET_RAISE_CAP}B 를 넘는다 — ` +
              `주석으로 옮긴 경위 산문을 PR 본문·커밋으로 보내라(판정 방법은 깎지 말 것). 그래도 안 들어가면 ` +
              `BUDGET_RAISE_CAP 을 같은 PR 에서 올려라 — 그 diff 가 사람 판정이다`,
          )
        }
      }
    }
    const was = at === null ? null : at.max
    if (was === null) continue // 그 ref 에 없던 새 문서 — 인상이 아니다
    baselineHits++
    if (max <= was) continue // 유지·인하는 조이는 방향이라 묻지 않는다
    const delta = max - was
    if (!raiseIsLogged(text, was, max)) {
      errors.push(
        `${rel}: doc-budget 을 ${was} → ${max} (+${delta}B) 로 올렸는데 앵커 주석에 그 기록이 없다 — ` +
          `인상은 교환이어야 하고, 무엇과 바꿨는지가 남아야 한다(\`${was} → ${max}\` 를 담은 주석)`,
      )
    }
    if (delta > BUDGET_RAISE_CAP) {
      errors.push(
        `${rel}: doc-budget 인상 +${delta}B 가 무심사 상한 ${BUDGET_RAISE_CAP}B 를 넘는다 — ` +
          `⚠️ 앵커 주석에 판정을 적는 것으로는 지나갈 수 없다(그런 분기가 없다). 길은 둘이다 — ` +
          `(1) git 이 소유한 경위 산문을 커밋 메시지·PR 로 보낸다(**판정 방법은 깎지 말 것**, 실측 2회 모두 이 길로 300B 안에 들어왔다) · ` +
          `(2) 판정 방법 자체가 안 들어가면 check-docs.mjs 의 BUDGET_RAISE_CAP 을 같은 PR 에서 올려라 — 그 diff 가 사람 판정이고 리뷰에서 보인다`,
      )
    }
  }
  // 공허 방지 — 저장소 안이고 앵커가 있는데 기준을 하나도 못 잡았다면 이 검사는 통째로 안 돈 것이다.
  if (inGitRepo() && anchors8b > 0 && baselineHits === 0) {
    errors.push(
      `doc-budget 앵커 ${anchors8b}개인데 기준(${ref ?? 'main 후보 없음'})에서 하나도 읽지 못했다 — ` +
        `검사 8b 가 통째로 공허하다(체크아웃이 main 을 가져왔는지 확인할 것)`,
    )
  }
}

// 검사 8c — 예산 **커버리지**. 래칫이 옵트인이라 「앵커를 안 달면 안 걸린다」가 되고, 실제로
// 가장 큰 문서(`remaining-work.md`)가 한 번도 안 덮인 채 256 KB 까지 자랐다(2026-09-22 감사).
//
// ⚠️ **숫자 하한(「N개 이상이 예산을 가진다」)은 쓰지 않는다** — 마커를 지우는 PR 이 같은
// diff 에서 N 도 내리면 그만이라 공허하다. 대신 **분류 규칙 자체**를 단언한다: 추적되는
// 비픽스처 `.md` 는 전부 예산을 가지며, 예외는 두 **부류**뿐이다.
//   (1) 부속 원장 — `CHANGELOG.md` 와 그 월별 보관본 `changelog/<YYYY-MM>.md`. 릴리스마다 자라는
//       것이 정상이라 예산을 걸면 매 릴리스가 상한을 올리고, 그러면 리뷰가 고무도장이 된다.
//       ⚠️ 예외는 「크기를 안 본다」가 아니다 — 원장은 검사 8d 가 따로 묶는다(루트 상한 · 보관본
//       형식 · main 대비 보존). 나가는 길이 상한 인상이 아니라 **회전**이라 고무도장이 생기지 않는다.
//   (2) 레지스트리에 **게시되는** 언어 패키지 README(`<lang>/README.md`). 이 아홉의 위험은
//       크기가 아니라 **서로/코드와 어긋나는 것**이라 바이트 상한이 맞는 계측기가 아니다.
// ⚠️ 예외는 경로 열거가 아니라 **부류**다. `**/README.md` 로 쓰면 `docs/README.md` 와 harness
// README 까지 빠진다 — 그건 예외가 아니라 구멍이다.
const BUDGET_EXEMPT_LEDGER = new Set(['CHANGELOG.md'])
const BUDGET_EXEMPT_PKG_README = /^(java|python|node|go|dotnet|php|rust|ruby|kotlin)\/README\.md$/
// ⚠️ 전역 트립와이어 상수(`DOC_TRIPWIRE_BYTES`)의 정의와 근거는 lib/doc-tripwire.mjs 가 갖는다 — 사본을 두지 않는다.
import { DOC_TRIPWIRE_BYTES } from './lib/doc-tripwire.mjs'
function checkBudgetCoverage() {
  // ⚠️ **이 저장소에서만 돈다.** 이 가드의 자가테스트는 임시 디렉터리에 작은 픽스처 트리를
  // 만들어 check-docs 를 그 위에서 돌린다 — 거기엔 예산 규약이 없으므로 8c 가 발동하면 안 된다.
  // 조건은 「가드 자신이 그 트리 안에 있는가」다(검사 9 가  존재로 같은 일을 한다).
  if (!existsSync(join(ROOT, 'scripts/check-docs.mjs'))) return
  // ⚠️ `walk` 는 `SKIP`/`SKIP_PATHS`(node_modules·vendor·`scripts/test/fixtures`…)를 뺀다 —
  // 그리로 옮긴 문서는 8c 도 못 본다. 이 파일의 **모든** 검사가 같은 순회를 쓰므로 8c 만의
  // 구멍이 아니고, 그 경로로 옮기면 링크·지도 검사가 먼저 깨진다. 여기서 따로 막지 않는다.
  const all = walk(ROOT).map((f) => relative(ROOT, f).replace(/\\/g, '/'))
  // 공허 방지 — 순회가 깨지면 0 개를 돌고 조용히 통과한다. 실측 41(2026-09-22).
  if (all.length < 30) {
    errors.push(
      `검사 8c: .md 를 ${all.length}개만 찾았다 — 순회가 깨졌나? (0 개를 돌고 통과시키지 않는다)`,
    )
    return
  }
  let exempt = 0
  for (const rel of all) {
    const text = readFileSync(join(ROOT, rel), 'utf8')
    const raw = Buffer.byteLength(text, 'utf8')
    if (raw > DOC_TRIPWIRE_BYTES) {
      // ⚠️ 나가는 길을 **명시한다**. 이 수에 닿았을 때 「상수를 올린다」만 떠올리면 그건
      // 우리가 숫자 하한에서 기각한 재보정과 같은 실패다. 우선순위는 이관이고(#526 이
      // 한 일이다), 그래도 안 되면 이 상수를 같은 PR 에서 올린다 — 그 diff 가 사람 판정이다.
      errors.push(
        `${rel}: ${raw}B > 전역 상한 ${DOC_TRIPWIRE_BYTES}B — 예산 부류와 무관하게 이 크기는 허용하지 않는다(이 수는 remaining-work.md 가 실제로 도달했던 사고 크기다). 길은 둘 — 완료된 서사를 이력/아카이브 태그로 이관하거나(#526 참조), 그래도 안 들어가면 같은 PR 에서 DOC_TRIPWIRE_BYTES 를 올려라(그 diff 가 사람 판정이다)`,
      )
    } else if (raw * 10 >= DOC_TRIPWIRE_BYTES * 9) {
      // 90% 경고 — 실패만 있던 시절에는 CHANGELOG 가 82% 가 될 때까지 아무 신호가 없었다(2026-10-28).
      // 경고라 막지 않는다. 나가는 길은 위 실패 문구와 같다.
      warnings.push(
        `${rel}: ${raw}B 가 전역 상한 ${DOC_TRIPWIRE_BYTES}B 의 ${Math.floor((raw * 100) / DOC_TRIPWIRE_BYTES)}% 다 — 넘으면 실패한다. 완료된 서사를 이력/아카이브로 옮길 계획을 지금 세워라`,
      )
    }
    if (BUDGET_EXEMPT_LEDGER.has(rel) || ledger.VOLUME_RE.test(rel) || BUDGET_EXEMPT_PKG_README.test(rel)) {
      exempt++
      continue
    }
    const budget = /<!--\s*doc-budget:[^>]*max-bytes=(\d+)/.exec(text)
    if (!budget) {
      errors.push(
        `${rel}: doc-budget 앵커가 없다 — 예외는 부속 원장(CHANGELOG.md)과 게시되는 언어 패키지 README 둘뿐이다. 새 문서라면 현재 적재 크기로 앵커를 달아라(옵트인이라 안 달면 영원히 안 걸린다 — 그래서 256 KB 짜리가 나왔다)`,
      )
    } else if (Number(budget[1]) > DOC_TRIPWIRE_BYTES) {
      // 래칫(검사 8b)과 트립와이어가 **어긋나는 지점**. 래칫만 보면 이 예산은 승인됐는데
      // 트립와이어는 그 크기를 금지한다 — 파일이 실제로 커진 뒤에야 알면 메시지가 서로를
      // 부정한다. 승인된 수 자체를 여기서 잡아, 판정을 **예산을 올리는 PR 에서** 받게 한다.
      errors.push(
        `${rel}: 예산 ${budget[1]}B 가 전역 상한 ${DOC_TRIPWIRE_BYTES}B 를 넘는다 — 래칫이 승인할 수 있는 수와 트립와이어가 금지하는 수가 어긋난다. 둘 중 하나를 고쳐라(예산을 낮추거나, 같은 PR 에서 DOC_TRIPWIRE_BYTES 를 올려라)`,
      )
    }
  }
  // 예외 **부류**가 비면 규칙이 무의미해진 것이다(부류를 지우고 통과하는 길을 막는다).
  if (exempt === 0) {
    errors.push(`검사 8c: 예외 부류에 해당하는 문서가 하나도 없다 — 부류 정의가 낡았나?`)
  }
}

// ⚠️ 조각 검사(문법 · 시험 물결 · 75 % 경고)와 조각 디렉터리 이름은 라이브러리가 갖는다 — CLI `check` 와 같은 함수다(사본을 두지 않는다).
import { FRAGMENT_DIR, readDeployLangs, readFragmentDir } from './lib/changelog-fragments.mjs'
import { checkFragmentTree } from './lib/changelog-wave.mjs'

// 검사 8d 의 조각 본문 스캔 — 링크(5) · 앵커(10) · self-blob(10b) · 아카이브 참조(10c). 조각은 `*.md` 가 아니라 위 문서 순회 밖이고, 본문은 release 가
// 루트 CHANGELOG.md 의 날짜 절로 옮긴다 — 그래서 상대 링크는 **루트 CHANGELOG.md 기준**으로 푼다(보고 위치는 `changelog.d/<이름>`).
// 파서는 라이브러리의 것이다 — 깨진 조각은 여기서 건너뛴다(그 실패는 8d 의 checkFragmentTree 가 낸다: 같은 조건을 두 곳에서 내지 않는다).
function checkFragmentBodies() {
  let fragments // 디렉터리가 없으면 readFragmentDir 가 빈 목록을 준다(따로 묻지 않는다 — 중복 가드는 변이를 공허하게 한다)
  try {
    fragments = readFragmentDir(ROOT, readDeployLangs(ROOT)).fragments
  } catch {
    return // DEPLOY_LANGS 를 못 읽음 — 8d 가 같은 사유로 실패한다
  }
  const home = join(ROOT, ledger.ROOT_FILE)
  for (const f of fragments) {
    const rel = `${FRAGMENT_DIR}/${f.name}`
    const lines = ['', '', '', f.body] // 본문은 조각 파일의 4 번째 줄이다(langs · section · `---` 다음 — parseFragment 의 문법) — 보고 줄 번호가 파일과 맞게
    checkLinks(home, rel, lines)
    checkAnchors(home, rel, lines)
    checkSelfBlobTargets(home, rel, lines)
    checkArchiveBlobRefs(rel, lines)
  }
}

// 검사 8d — CHANGELOG 원장. 8c 가 원장을 예산에서 뺀 이유(「릴리스마다 올리면 고무도장」)는 옳았지만
// 그 자리에 아무 상한도 없어서, 항목이 길어지자 한 달 만에 27 KB → 214 KB 가 됐다(2026-10-28).
// 원장은 이제 **루트 상한 + 월별 보관본**으로 산다(파서·상수: scripts/lib/changelog-ledger.mjs).
// 나가는 길은 회전(`node scripts/changelog-rotate.mjs`)뿐이고, 상한을 올리는 분기는 없다.
//   구조 — 제목 종류 · 최신순 · 보관본 머리와 달 · 날짜 하나는 한 곳 · 제목 유일 · 색인 줄 = 실제 보관본
//   크기 — 루트 ≤ ROOT_MAX_BYTES (날짜가 하나뿐이면 예외 — 날짜는 쪼개지 않는다)
//   미출시 — `[Unreleased]` 는 고정 문단 하나(isUnreleasedPointer) · 루트에 손글 자리표시(HAND_MARK)가 없다 — 기준 없이 돈다
//   조각 — `changelog.d/` 는 checkFragmentTree 가 본다: 오류는 실패 · 경고는 ::warning:: · 던지면 실패 — 기준 없이 돈다
//   항목 — 기준에 없던 새 절의 항목 하나 ≤ BULLET_MAX_BYTES (면제 없음 — release 가 쓰기 전에 같은 잼을 한다: verifyWave 3)
//   보존 — 기준의 절은 사라지지 않는다 · 보관본은 고치지 않는다 · 옮기면서 고치지 않는다 · 새 절은 루트에만
// ⚠️ **보존의 기준은 main 의 끝이 아니라 `HEAD` 와 main 의 merge-base** 다. 끝과 비교하면 main 이
// 새 절을 얻은 뒤 낡은 브랜치에서 돌릴 때 「절이 사라졌다」는 거짓 빨강이 난다. PR CI 는 병합 커밋을
// 체크아웃하므로 merge-base 가 곧 main 의 끝이다. 저장소 안인데 기준을 못 잡으면 스킵이 아니라 실패다.
// ⚠️ 원장 꼴(`## [Unreleased]`)이 없는 CHANGELOG 픽스처(검사 6 의 회귀)는 8d 대상이 아니다 — 단,
// 이 저장소 자신에서는 그 제목이 사라지는 것 자체가 실패다(지우는 것으로 8d 를 끌 수 없다).
function checkLedger() {
  const R = ledger.ROOT_FILE
  const rootPath = join(ROOT, R)
  const selfTree = existsSync(join(ROOT, 'scripts/check-docs.mjs'))
  const E = (m) => errors.push(`검사 8d: ${m}`)
  // ⚠️ 저장소 자신에서 원장이 없으면 실패다 — 「파일이 없으면 대상 아님」은 원장을 통째로 지우는
  // 것으로 8d 를 끄는 길이었다(독립 레그 주장 → 재현 RED, 2026-10-28).
  if (!existsSync(rootPath)) {
    if (selfTree) E(`원장(${R})이 없다 — 이 저장소의 원장은 지우지 않는다`)
    return
  }
  // 줄 끝을 LF 로 맞춰 읽는다. 이 저장소는 `*.md eol=lf` 라 CRLF 가 생기지 않지만, 체크아웃 설정
  // 하나로 보관본 머리·보존 대조가 거짓 빨강이 되는 구조였다(재현 RED). git 의 blob 은 원래 LF 다.
  const readLF = (p) => readFileSync(p, 'utf8').replace(/\r\n/g, '\n')
  const rootText = readLF(rootPath)
  const root = ledger.parseLedgerFile(rootText)
  if (!root.unreleased.length && !selfTree) return
  if (root.unreleased.length !== 1) E(`${R}: \`## [Unreleased]\` 가 ${root.unreleased.length}개다 — 원장은 정확히 하나를 가진다`)
  for (const b of root.unknown) E(`${R}: 「${b.heading}」 — 원장의 ## 제목은 \`[Unreleased]\` 와 \`[<판>] - <YYYY-MM-DD> …\` 뿐이다`)

  const vols = []
  const dir = join(ROOT, ledger.VOLUME_DIR)
  if (existsSync(dir)) {
    for (const f of readdirSync(dir).sort()) {
      const rel = `${ledger.VOLUME_DIR}/${f}`
      const m = ledger.VOLUME_RE.exec(rel)
      if (!m) {
        E(`${rel}: ${ledger.VOLUME_DIR}/ 에는 월별 보관본(<YYYY-MM>.md)만 둔다`)
        continue
      }
      const v = ledger.parseLedgerFile(readLF(join(ROOT, rel)))
      if (v.head !== ledger.volumeHead(m[1]))
        E(`${rel}: 머리가 생성된 형식과 다르다 — 보관본에는 옮겨 온 절 말고 아무것도 쓰지 않는다(만드는 것은 \`node scripts/changelog-rotate.mjs\`)`)
      for (const b of [...v.unreleased, ...v.unknown]) E(`${rel}: 「${b.heading}」 — 보관본에는 릴리스 절만 있다`)
      for (const b of v.releases) if (b.month !== m[1]) E(`${rel}: 「${b.heading}」 은 ${b.month} 의 절이다 — 보관본은 그 달의 절만 담는다`)
      vols.push({ rel, month: m[1], releases: v.releases })
    }
  }
  const newestFirst = (list, where) => {
    for (let i = 1; i < list.length; i++) {
      if (list[i].date > list[i - 1].date) {
        E(`${where}: 「${list[i].heading}」 이 앞 절보다 새 날짜다 — 원장은 최신순이다`)
        return
      }
    }
  }
  newestFirst(root.releases, R)
  for (const v of vols) newestFirst(v.releases, v.rel)
  const rootOldest = root.releases.length ? root.releases[root.releases.length - 1].date : null
  if (rootOldest) {
    for (const v of vols) {
      const hit = v.releases.find((b) => b.date >= rootOldest)
      if (hit) E(`${v.rel}: 「${hit.heading}」 이 루트의 가장 오래된 날짜(${rootOldest})보다 오래되지 않았다 — 날짜 하나는 한 곳에만 산다`)
    }
  }
  const seen = new Map()
  for (const [where, list] of [[R, root.releases], ...vols.map((v) => [v.rel, v.releases])]) {
    for (const b of list) {
      if (seen.has(b.heading)) E(`「${b.heading}」 이 ${seen.get(b.heading)} 와 ${where} 에 둘 다 있다 — 절 하나는 한 곳에만 산다`)
      else seen.set(b.heading, where)
    }
  }
  const months = vols.map((v) => v.month).sort().reverse()
  const idx = root.head.split(/(?<=\n)/).filter((l) => l.startsWith(ledger.INDEX_PREFIX))
  if (months.length && (idx.length !== 1 || idx[0] !== ledger.indexLine(months)))
    E(`${R}: 보관본 색인 줄이 실제 보관본과 다르다 — 기대: ${ledger.indexLine(months).trim()}`)
  if (!months.length && idx.length) E(`${R}: 보관본이 없는데 색인 줄이 있다`)

  const rootBytes = ledger.bytes(rootText)
  if (rootBytes > ledger.ROOT_MAX_BYTES && new Set(root.releases.map((b) => b.date)).size > 1)
    E(
      `${R}: ${rootBytes}B > 원장 루트 상한 ${ledger.ROOT_MAX_BYTES}B — \`node scripts/changelog-rotate.mjs\` 로 가장 오래된 날짜의 절을 ` +
        `${ledger.VOLUME_DIR}/<YYYY-MM>.md 로 옮겨라(내용은 그대로 옮겨지고, 이 상한을 올리는 길은 없다)`,
    )
  // 회전은 날짜 절만 옮긴다 — 머리말과 [Unreleased] 만으로 넘치면 날짜가 없어도·하나여도 실패다. 「날짜 하나뿐이면
  // 예외」가 날짜 0 개(=[Unreleased] 만 있는 루트)까지 통과시켰다(독립 레그 2 차 → 재현 RED).
  const fixedBytes = ledger.bytes(root.head + root.unreleased.map((b) => b.text).join(''))
  if (fixedBytes > ledger.ROOT_MAX_BYTES)
    E(`${R}: 머리말과 [Unreleased] 만으로 ${fixedBytes}B > 원장 루트 상한 ${ledger.ROOT_MAX_BYTES}B — 회전으로 줄일 수 없다(회전은 날짜 절만 옮긴다). 머리말을 줄여라([Unreleased] 에는 고정 문단만 둔다)`)

  // 항목은 목록 항목·문단·제목 줄 전부다(`itemsOf`). 면제는 없다 — 새 날짜 절은 release 가 쓰고, release 는 쓰기 전에
  // 같은 잼을 한다(verifyWave 3). 그래서 도구가 만든 절이 여기서 처음 걸리지 않는다.
  const capBullets = (b) => {
    for (const item of ledger.itemsOf(b.text)) {
      const n = ledger.bytes(item)
      if (n > ledger.BULLET_MAX_BYTES)
        E(
          `${R} 「${b.heading}」: 항목 ${n}B > ${ledger.BULLET_MAX_BYTES}B — 「${item.slice(0, 48).trim()}…」. ` +
            `측정·메커니즘은 PR 본문으로 보내고, 항목에는 무엇이 바뀌었고 누가 영향받는지와 PR 링크만 적는다`,
        )
    }
  }
  // 기준(merge-base) — 보존 · 새 절 상한 · 절 성장 제한이 함께 쓴다. 미출시 · 조각 검사는 기준을 쓰지 않는다(아래).
  let baseParsed = null
  const ref = inGitRepo() ? baselineRef() : null
  if (!ref) {
    if (selfTree && inGitRepo()) E('main 기준을 못 잡아 원장 보존 검사가 공허하다(체크아웃이 main 을 가져왔는지 확인할 것)')
  } else {
    let base = ref
    try {
      base = gitOut(['merge-base', 'HEAD', ref]).trim() || ref
    } catch {
      /* HEAD 가 없는 저장소 — main 끝과 비교한다 */
    }
    // 기준의 루트·보관본 목록·각 보관본을 **한 번에** 읽는다 — 어느 하나라도 실패하면 같은 오류로 닫는다.
    // 목록 읽기만 따로 삼키면 보관본이 하나도 없는 것처럼 보여 보관본 삭제가 조용히 지나갔다(독립 레그 3 차).
    try {
      const files = gitOut(['ls-tree', '-r', '--name-only', base, '--', ledger.VOLUME_DIR]).split('\n').filter((f) => ledger.VOLUME_RE.test(f))
      baseParsed = {
        base,
        ...ledger.parseLedgerFile(gitOut(['show', `${base}:${R}`])),
        volumes: files.map((f) => ledger.parseLedgerFile(gitOut(['show', `${base}:${f}`]))),
      }
    } catch {
      // ⚠️ 저장소 자신에서는 「기준에 원장이 없다」를 새 원장으로 넘기지 않는다 — 읽기 실패와 부재가 같은
      // 분기로 가서 보존 검사가 조용히 꺼졌다(독립 레그 주장 → 재현 RED). 이 저장소에는 늘 원장이 있었다.
      if (selfTree) E(`기준(main)에서 원장을 읽지 못했다(${base}:${R} 또는 그 보관본) — 「새 원장」으로 넘기지 않는다(체크아웃이 main 의 이력을 가져왔는지 확인할 것)`)
    }
  }
  // 미출시 · 조각 — 아래 return 앞 한 곳이라 기준을 못 잡는 분기에서도 돈다.
  for (const b of root.unreleased)
    if (!ledger.isUnreleasedPointer(b.text))
      E(`${R}: [Unreleased] 에는 고정 문단만 둔다 — 미출시 노트는 ${FRAGMENT_DIR}/ 의 조각으로 쓴다(문단 글: scripts/lib/changelog-ledger.mjs 의 UNRELEASED_POINTER)`)
  if (rootText.includes(ledger.HAND_MARK))
    E(`${R}: 손글 자리표시가 남았다 — release 가 쓴 \`${ledger.HAND_MARK}\` 문단을 릴리스 커밋에서 손글로 바꿔 쓴다`)
  let tree = { errors: [], warnings: [] }
  try {
    tree = checkFragmentTree(ROOT)
  } catch (e) {
    E(`${FRAGMENT_DIR}/ 를 검사하지 못했다 — ${e.message}`) // DEPLOY_LANGS 를 못 읽는 등 — 건너뛰지 않는다
  }
  for (const m of tree.errors) E(m)
  for (const w of tree.warnings) warnings.push(`검사 8d: ${w}`)
  if (!baseParsed) return
  const base = baseParsed.base
  // ⚠️ 보관본 절은 **원문 그대로** 견준다 — 정규화(`fromVolume`)해서 견주면 `](../x)` → `](x)` 처럼 링크를
  // 깨는 고침이 같아 보였다(독립 레그 2 차 → 재현 RED). 옮기기는 회전기가 만들 꼴(`toVolume`)과 견준다.
  const baseRoot = new Map(baseParsed.releases.map((b) => [b.heading, b.text]))
  const baseVol = new Map()
  let baseCount = baseParsed.releases.length
  for (const v of baseParsed.volumes) {
    for (const b of v.releases) {
      baseVol.set(b.heading, b.text)
      baseCount++
    }
  }
  // 기준에 같은 제목이 둘이면 Map 이 하나를 잃어 보존 대조가 그 절을 못 본다 — 실패로 닫는다(독립 레그 2 차).
  if (new Set([...baseRoot.keys(), ...baseVol.keys()]).size !== baseCount)
    E(`기준에 같은 제목이 둘 이상 있다(${base}) — 보존 대조가 그중 하나를 잃는다. 기준의 원장부터 고쳐라`)
  const treeRoot = new Map(root.releases.map((b) => [b.heading, b.text]))
  const treeVol = new Map()
  for (const v of vols) for (const b of v.releases) treeVol.set(b.heading, b.text)
  for (const [h, t] of baseVol) {
    if (!treeVol.has(h)) E(`기준의 보관본 절 「${h}」 이 보관본에서 사라졌다 — 보관본은 지우지도 되돌리지도 않는다`)
    else if (treeVol.get(h) !== t)
      E(`보관본 절 「${h}」 이 기준과 다르다 — 보관본은 고치지 않는다(바로잡을 것이 있으면 그 사실을 ${FRAGMENT_DIR}/ 의 새 조각으로 쓴다)`)
  }
  for (const [h, t] of baseRoot) {
    if (treeRoot.has(h)) continue
    if (!treeVol.has(h))
      E(`기준의 절 「${h}」 이 사라졌다 — 원장은 지우지 않는다(옮기려면 \`node scripts/changelog-rotate.mjs\`). 제목만 고쳤어도 같다 — 나간 절의 제목은 보존 대조의 신원이라 바꾸지 않는다`)
    else if (treeVol.get(h) !== ledger.toVolume(t)) E(`「${h}」 을 보관본으로 옮기면서 내용이 바뀌었다 — 옮기기와 고치기를 한 변경에 섞지 않는다`)
  }
  for (const h of treeVol.keys()) {
    if (!baseVol.has(h) && !baseRoot.has(h)) E(`「${h}」 은 기준에 없던 절인데 보관본에 있다 — 새 절은 루트에만 들어간다`)
  }
  // 머리말에 긴 글을 덧붙여 상한을 피하지 못한다 — 색인 줄(회전이 바꾼다)을 뺀 머리말의 성장을 잰다(PM 2 차 패스).
  const noIndex = (head) => head.split(/(?<=\n)/).filter((l) => !l.startsWith(ledger.INDEX_PREFIX)).join('')
  const headGrew = ledger.bytes(noIndex(root.head)) - ledger.bytes(noIndex(baseParsed.head))
  if (headGrew > ledger.BULLET_MAX_BYTES)
    E(`${R}: 머리말이 기준보다 ${headGrew}B 자랐다 — 머리말에는 원장 글을 쓰지 않는다(새 노트는 ${FRAGMENT_DIR}/ 의 조각으로 — 머리말이 자라는 것은 한 변경에 ${ledger.BULLET_MAX_BYTES}B 까지)`)
  for (const b of root.releases) {
    if (!baseRoot.has(b.heading) && !baseVol.has(b.heading)) capBullets(b)
    // 이미 나간 절에 긴 새 글을 덧붙여 항목 상한을 피하지 못하게 한다(독립 레그 주장 → 재현 RED). 오탈자
    // 수정처럼 크기가 그대로인 고침은 지나가야 하므로 항목 대조가 아니라 **절의 성장**을 잰다.
    else if (baseRoot.has(b.heading)) {
      const grew = ledger.bytes(b.text) - ledger.bytes(baseRoot.get(b.heading))
      if (grew > ledger.BULLET_MAX_BYTES)
        E(`「${b.heading}」 이 기준보다 ${grew}B 자랐다 — 이미 나간 절에는 새 글을 덧붙이지 않는다(새 노트는 ${FRAGMENT_DIR}/ 의 조각으로 — 나간 절이 자라는 것은 한 변경에 ${ledger.BULLET_MAX_BYTES}B 까지)`)
    }
  }
}

// 이 문서에서 **실제로 컨텍스트에 주입되는** 부분. 블록 레벨 HTML 주석은 주입 전에 제거되므로
// 토큰을 1바이트도 쓰지 않는다(code.claude.com/docs/en/memory#how-claude-md-files-load).
// ⚠️ **코드블록 안의 주석은 보존된다**(같은 문서) — 펜스를 무시하고 지우면 예산이 조용히
// 헐거워지고, 하필 주석 규약을 *설명하는* 문서일수록 더 헐거워진다.
// ⚠️ **인라인 주석은 블록이 아니다** — 앞에 본문이 있는 줄은 통째로 적재된다.
// 애매한 경계에서는 전부 **과대계상 쪽**으로 붙였다(그 방향이 예산을 조이는 쪽이다).
function loadedText(text) {
  return scanLoaded(text).text
}

// `loadedText` 의 상태기계 본체. `unclosedAt` 은 끝내 닫히지 않은 블록 주석이 시작한 줄(1-기준, 없으면 0) —
// CommonMark 는 그 뒤 문서 전부를 HTML 블록으로 삼키고 주입도 같다. `at` 은 `text` 의 줄마다 원문 줄 번호(1-기준 —
// 검사 10e 가 자리를 댄다). 한 상태기계를 여러 용도가 같이 쓴다(따로 두면 규칙이 갈린다).
function scanLoaded(text) {
  const lines = text.split('\n')
  const out = []
  const at = []
  const push = (s, i) => { out.push(s); at.push(i + 1) }
  let inFence = false
  let inComment = false
  let openedAt = 0
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]
    const bare = line.replace(/\r$/, '')
    if (inComment) {
      const end = bare.indexOf('-->')
      if (end >= 0) {
        inComment = false
        const rest = bare.slice(end + 3)
        if (rest.trim() !== '') push(rest, i) // 주석이 줄 중간에 끝나면 나머지는 본문이다
      }
      continue
    }
    if (/^[ \t]*(```|~~~)/.test(bare)) {
      inFence = !inFence
      push(line, i)
      continue
    }
    // 문자열 비교다 — 정규식으로 쓰면 CodeQL js/bad-tag-filter 가 `--!>` 를 든다. 이 모델의 끝 표지는 `-->` 하나다
    // (위 inComment 의 indexOf 와 같다 — 한쪽만 `--!>` 를 받으면 여닫이가 어긋난다).
    if (!inFence && bare.replace(/^[ \t]+/, '').startsWith('<!--')) {
      if (bare.replace(/[ \t]+$/, '').endsWith('-->')) continue // 한 줄짜리 블록 주석
      if (bare.includes('-->')) {
        push(line, i) // 주석 뒤에 본문이 이어진다 → 블록이 아니다
        continue
      }
      inComment = true
      openedAt = i + 1
      continue
    }
    push(line, i)
  }
  return { text: out.join('\n'), at, unclosedAt: inComment ? openedAt : 0 }
}

// 내용 줄 수. 끝개행이 만드는 빈 마지막 원소는 줄이 아니다.
function countLines(text) {
  const parts = text.split('\n')
  if (parts.length > 0 && parts[parts.length - 1] === '') parts.pop()
  return parts.length
}

// 검사 9 — docs/ 지도(`docs/README.md`)와 디스크가 **양방향**으로 맞는가.
//
// 한 방향만 검사하면 반대쪽 드리프트가 그대로 통과한다: "지도에 적힌 파일이 존재하는가"만
// 보면 새 문서를 지도에 안 넣는 것을 못 잡고, "모든 파일이 지도에 있는가"만 보면 문서를
// 지우거나 옮긴 뒤 지도를 안 고치는 것을 못 잡는다. 둘 다 실제로 일어나는 방향이라 둘 다 본다.
//
// ⚠️ 조건부 실행이 **공허해지지 않도록** 주의해서 걸었다. `docs/README.md`가 없으면 그냥
// 건너뛰게 하면 지도를 지우는 순간 검사가 사라진다 — 가드를 무력화하는 가장 쉬운 방법이
// 가드가 지키는 파일을 지우는 것이 되어서는 안 된다. 그래서 발동 조건은 지도의 존재가 아니라
// **`docs/` 안에 .md가 하나라도 있는가**다. 지도가 없으면 그 자체가 실패다. `docs/`가 아예
// 없는 트리(가드 자신의 픽스처)에서만 no-op이 된다.
function checkDocsMap() {
  const docsDir = join(ROOT, 'docs')
  let present
  try {
    if (!statSync(docsDir).isDirectory()) return
    present = walk(docsDir)
      .map((f) => relative(ROOT, f).replace(/\\/g, '/'))
      .filter((r) => r !== DOCS_MAP)
  } catch {
    return // docs/ 없음 — 이 저장소의 문서 규약이 적용되지 않는 트리다.
  }
  if (present.length === 0) return
  // ⚠️ 이 스냅샷은 **이 함수가 내는 첫 errors.push보다 앞**이어야 한다. 한때 양방향 연결 검사
  // 뒤에 두었더니, 지도가 없는 파일을 가리키는데도 "62 files linked" 초록 요약이 자기 실패와
  // 나란히 찍혔다(전역 errors.length를 쓰던 이전 판은 그 경우를 옳게 억제했었다).
  const before = errors.length

  const mapPath = join(ROOT, DOCS_MAP)
  let text
  try {
    text = readFileSync(mapPath, 'utf8')
  } catch {
    errors.push(`${DOCS_MAP} 이 없다 — docs/ 아래 ${present.length}개 문서를 가리키는 지도가 있어야 한다`)
    return
  }

  // 지도가 링크한 docs/ 내부 .md 경로. 바깥(../CLAUDE.md 등)과 외부 URL은 대상이 아니다.
  const linked = new Set()
  for (const m of text.matchAll(/\]\(([^)\s]+?\.md)(?:#[^)]*)?\)/g)) {
    const href = m[1]
    if (/^[a-z]+:/i.test(href)) continue
    const rel = relative(ROOT, resolve(dirname(mapPath), href)).replace(/\\/g, '/')
    if (rel.startsWith('docs/')) linked.add(rel)
  }

  for (const r of present) {
    if (!linked.has(r)) {
      errors.push(`${r} 이 ${DOCS_MAP} 에 없다 — 문서를 추가했으면 지도에도 한 줄 넣어라(마지막 칸까지)`)
    }
  }
  for (const r of linked) {
    if (!present.includes(r)) {
      errors.push(`${DOCS_MAP} 가 존재하지 않는 ${r} 을 가리킨다 — 문서를 지우거나 옮겼으면 지도도 고쳐라`)
    }
  }

  // 지도의 **상태 칸**은 손으로 적는 값이라 그대로 두면 또 하나의 복제본이 된다(게시 현황이
  // 그래서 6곳에서 동시에 낡았다). 그래서 상태의 진실 원천을 **각 문서 자신**에 두고 대조한다:
  // 문서 상단의 `<!-- doc-status: X -->` 마커가 있으면 지도의 칸이 그것과 같아야 하고,
  // 마커가 없는 문서(살아있는 운영 문서)는 지도에서 '운영'이어야 한다. 어느 쪽이든 손으로 적은
  // 값 하나가 다른 값 하나와 반드시 마주 보게 되어, 한쪽만 고치면 잡힌다.
  const STATUS_OF = { complete: '완료', active: '진행', living: '운영' }
  const VALID = new Set(Object.values(STATUS_OF))
  let statusChecked = 0
  for (const r of present) {
    // ⚠️ 링크가 등장하는 **아무 행**이나 잡으면 안 된다. 지도 상단의 상태 범례표에도
    // `[CLAUDE.md](../CLAUDE.md)` 같은 링크가 있고 그 행의 첫 칸은 '완료'라서,
    // 단순 `includes` + `find`는 범례를 그 문서의 행으로 오인해 거짓 실패를 냈다(실제로 냈다).
    // 색인 행은 **첫 칸이 그 문서 링크**인 행뿐이다.
    const link = `](${relFromMap(r)})`
    const row = text
      .split('\n')
      .map((l) => l.split('|').map((c) => c.trim()))
      .find((cells) => cells.length > 2 && cells[1].includes(link))
    // ⚠️ 여기서 `continue` 하면 안 된다. 행 매칭이 조용히 깨지면(표 서식을 바꾸거나 정규식이
    // 어긋나면) 대조 대상이 0건이 되고 검사 전체가 공허하게 통과한다 — 이 가드가 막으려는
    // 바로 그 실패다. 모든 문서는 상태 칸을 가진 표 행으로 색인돼야 하고, 아니면 실패다.
    if (!row) {
      errors.push(`${r} 이 ${DOCS_MAP} 의 표 행으로 색인돼 있지 않다 — 첫 칸이 그 문서 링크인 행이 있어야 한다`)
      continue
    }
    const cells = row
    const cell = cells.find((c) => VALID.has(c))
    if (!cell) {
      errors.push(`${DOCS_MAP} 의 ${r} 줄에 상태 칸(${[...VALID].join('/')})이 없다`)
      continue
    }
    // 지도의 존재 이유는 마지막 칸("여기서만 알 수 있는 것")이다. 그런데 검사 9가 새 문서마다
    // 줄을 요구하므로, 최소저항 경로가 **빈 칸으로 한 줄 추가**가 된다 — 가드가 자기가 못 잡는
    // 열화를 적극적으로 유도하는 셈이다. 내용의 고유성은 기계로 못 보지만 공백은 볼 수 있다.
    // (산문으로 "반드시 채워라"라고 적는 것으로는 안 된다 — 이 저장소의 doc-budget 래칫이
    //  존재하는 이유가 정확히 "산문 규칙은 막지 못한다"였다.)
    // ⚠️ 공백·구두점·기호를 **전부** 벗기고 센다. 처음에는 `/[\s—·]/`만 벗겼는데, 마침표·밑줄·
    // 쉼표·하이픈·틸드·별표·불릿을 20개 늘어놓으면 그대로 통과했다(실측 7종). 유니코드 클래스로
    // 벗기면 그런 채움문자는 전부 0자가 된다.
    const last = cells[cells.length - 2] ?? ''
    if (last.replace(/[\s\p{P}\p{S}]/gu, '').length < MIN_INSIGHT_CHARS) {
      errors.push(
        `${DOCS_MAP} 의 ${r} 줄에서 마지막 칸("여기서만 알 수 있는 것")이 비었거나 너무 짧다 — 채울 말이 없다면 그 문서는 다른 문서에 합쳐야 한다는 뜻이다`,
      )
    }
    // ⚠️ `.exec()`로 **첫 매치**를 취하면 안 된다. 본문에 이 규약의 *예시*로 완전한 마커를
    // 적어둔 문서가 생기면 그 예시가 자기 배너보다 앞서 잡혀, 배너 순서 검사와 상태 대조를
    // 둘 다 예시 기준으로 하게 된다(실측: 그 상태로 배너를 지시 뒤로 옮겨도 통과). 마커가 둘
    // 이상이면 어느 것이 진실인지 가드가 임의로 고를 수 없으니 그 자리에서 실패한다.
    const body = readFileSync(join(ROOT, r), 'utf8')
    const all = [...body.matchAll(/<!--\s*doc-status:\s*(\w+)\s*-->/g)]
    if (all.length > 1) {
      errors.push(`${r}: doc-status 마커가 ${all.length}개다 — 어느 것이 문서의 상태인지 가드가 고를 수 없다`)
      continue
    }
    const m = all[0] ?? null
    const declared = m ? STATUS_OF[m[1]] : '운영'
    if (m && !declared) {
      errors.push(`${r} 의 doc-status='${m[1]}' 는 알 수 없는 값이다 (${Object.keys(STATUS_OF).join('/')})`)
      continue
    }
    statusChecked++
    // ⚠️ 완료 배너는 **실행 지시보다 앞에** 있어야 한다. 계획서들은 "REQUIRED SUB-SKILL: …
    // implement this plan task-by-task"로 시작하고 체크박스가 전부 미체크로 남아 있어서,
    // 위에서부터 읽는 에이전트는 배너를 만나기 전에 이미 실행 지시를 받는다. 순서가 뒤집히면
    // 배너는 있으나 마나다 — 존재만 검사하면 그 사실을 못 본다.
    if (m && m[1] === 'complete') {
      const instr = body.indexOf('For agentic workers')
      // ⚠️ `indexOf('doc-status:')`(첫 등장)를 쓰면 안 된다 — 이 규약을 **설명하는** 문서가
      // 본문에서 그 문자열을 언급하는 순간 배너보다 앞선 히트가 생겨 검사가 공허하게 통과한다.
      // 마커 정규식이 실제로 매치한 위치(`m.index`)만이 배너의 자리다.
      if (instr >= 0 && m.index > instr) {
        errors.push(`${r}: 완료 배너가 "For agentic workers" 실행 지시보다 뒤에 있다 — 위에서부터 읽으면 지시를 먼저 받는다`)
      }
    }
    // ⚠️ 위의 마커↔지도 대조는 **둘이 함께 틀리면 침묵한다.** 실제로 그랬다 — 하네스 계획서가
    // 미체크 0 / 체크 69인 채 마커도 '진행' 지도도 '진행'이라 서로 정합이었고, 45 KB짜리 끝난
    // 문서가 「진행」을 주장하는데 가드는 초록이었다. 두 손으로 적은 값을 마주 보게 해도, 둘 다
    // 같은 방향으로 낡으면 아무것도 잡히지 않는다.
    //
    // "이 계획이 끝났는가"에는 외부 SSOT가 없다. 그러나 불변식은 **이미 선언돼 있다** —
    // `docs/README.md` 범례의 「진행 | 아직 열려 있는 작업. **체크박스가 실제 할 일이다**」.
    // 그 문서 자신의 체크박스가 사실상 진실 원천이므로 그것을 집행한다.
    //
    // ⚠️ **한 방향만 건다.** 역("미체크 > 0 ⇒ 반드시 active")은 거짓이다 — 기각한 항목은 미체크로
    // 남는 것이 정상이고(B1·B2·B3·D2가 그렇게 남았다), 그걸 실패시키면 이 가드가 "기각 금지"라는
    // 정책을 새로 만드는 셈이 된다. 가드는 선언된 불변식만 집행하고 정책을 만들지 않는다.
    if (declared === STATUS_OF.active && countOpenTasks(body) === 0) {
      errors.push(
        `${r}: 미체크 항목이 0건인데 doc-status=active('진행')다 — '진행'은 "체크박스가 실제 할 일"이라는 뜻이다. 일이 끝났으면 complete로 내려라`,
      )
    }
    if (cell !== declared) {
      errors.push(
        `${r}: 문서가 선언한 상태='${declared}'${m ? '' : '(마커 없음 → 운영으로 간주)'} ≠ ${DOCS_MAP} 의 '${cell}'`,
      )
    }
  }
  // ⚠️ 전역 `errors.length`를 보면 **다른 검사**가 실패했을 때 이 요약이 안 찍혀 검사 9가
  // 돌기는 했는지 알 수 없다. 이 검사가 낸 실패만 센다.
  if (errors.length === before) {
    console.log(`docs map: ${present.length} files linked, ${statusChecked} statuses cross-checked`)
  }
}
// 지도 안에서 쓰이는 상대경로(docs/ 기준)로 되돌린다.
function relFromMap(rel) {
  return rel.slice('docs/'.length)
}

// 미체크 체크박스(`- [ ]`)의 개수. **펜스 코드블록은 걷어낸다** — 이 규약을 *설명하는* 문서가
// ``` 안에 예시로 `- [ ]` 를 적는 순간 끝난 계획서가 영원히 열린 것처럼 보이기 때문이다.
// doc-status 마커에서 이미 같은 부류에 당했다(본문의 예시가 배너보다 먼저 잡혀 검사가 공허하게
// 통과했다) — 정규식 하나로 세기 전에 그 전례를 먼저 갚는다.
// ⚠️ 여닫이가 안 맞는 펜스는 그 뒤 전부를 코드로 보게 되어 개수가 0으로 떨어진다. 그 방향은
// **가드가 발동하는 쪽**(fail-closed)이라 그대로 둔다 — 조용히 통과하는 것보다 낫다.
function countOpenTasks(body) {
  let inFence = false
  let n = 0
  for (const line of body.split(/\r?\n/)) {
    if (/^[ \t]*(```|~~~)/.test(line)) {
      inFence = !inFence
      continue
    }
    if (!inFence && /^[ \t]*[-*+] \[ \]/.test(line)) n++
  }
  return n
}

// 검사 4·4b·4c·6·8·9 — 파일별 순회와 무관한 전역 대조라 메인 루프 밖에서 한 번만 실행한다.
checkCoverageGates()
checkCoverageReadme()
checkMatrixClaims()
checkCardinality()
checkDocBudget()
checkBudgetCoverage()
checkLedger()
checkFragmentBodies()
checkDocsMap()

// 검사 7 — fact/anchor 최저치(floor, --min-facts/--min-anchors로 opt-in). 앵커 주석 하나를
// 지우면서 그 앵커가 소유했던 표까지 함께 남겨두면(=검사 대상 자체가 사라지면) 위의 검사
// 1~6 어느 것도 이를 잡지 못하고 그냥 exit 0 — 유일한 신호는 사람이 보고 눈치채야 하는
// "checked N facts across M anchors" 문구뿐이다. 이 검사는 그 자리를 최후 방어선으로
// 메운다: STRICT 여부와 무관하게 항상 강제한다(경고로 낮추면 이 검사 자체가 무력화된
// "예방적 검사" 신세가 되어 버그를 반복하므로). 기본값 0은 항상 참(facts/anchors는
// 음수일 수 없음)이라 플래그를 안 주면 완전 no-op — 픽스처는 영향받지 않는다.
if (facts < MIN_FACTS) {
  errors.push(`facts ${facts} < --min-facts=${MIN_FACTS} — 앵커나 그 표가 삭제되어 검사 커버리지가 줄었을 수 있음`)
}
if (anchors < MIN_ANCHORS) {
  errors.push(`anchors ${anchors} < --min-anchors=${MIN_ANCHORS} — 앵커 자체가 삭제되었을 수 있음`)
}
if (anchorsChecked < MIN_ANCHOR_LINKS) {
  errors.push(
    `앵커 링크 ${anchorsChecked} < --min-anchor-links=${MIN_ANCHOR_LINKS} — 검사 10이 아무것도 못 뽑았다면 ` +
      `"불일치 0"은 통과가 아니라 무효 측정이다`,
  )
}
if (blobRefs < MIN_BLOB_REFS) {
  errors.push(
    `아카이브 참조 ${blobRefs} < --min-blob-refs=${MIN_BLOB_REFS} — 표기가 바뀌어 추출이 0건이 되면 ` +
      `"해석 실패 0"은 통과가 아니라 무효 측정이다(참조가 정말 줄었다면 이 값을 함께 내린다)`,
  )
}

// 검사 7b — kind=runtime 두 번째 오라클의 공허 방지. 태그를 하나도 못 잡으면 게시본
// 대조는 조용히 0건이 되고 "격차 없음"과 구별되지 않는다. ⚠️ 이건 가정이 아니라 실측된
// 경로다: 태그 변수가 비면 `git show ":path"` 가 **인덱스**를 읽어 트리와 같은 값을
// 돌려준다. 저장소 안이고 런타임 앵커가 있는데 태그 해석이 0건이면 **실패**한다 —
// 체크아웃이 태그를 안 가져왔다는 뜻이다(`actions/checkout` 의 `fetch-tags`).
if (inGitRepo() && runtimeAnchors > 0 && publishedOracleHits === 0) {
  errors.push(
    `kind=runtime 앵커 ${runtimeAnchors}개인데 릴리스 태그가 하나도 해석되지 않았다 — 게시본 오라클이 통째로 공허하다. ` +
      `체크아웃이 태그를 가져왔는지 확인할 것(git tag -l 이 비어 있지 않아야 한다)`,
  )
}

// 검사 11 의 공허 방지 — 앵커를 전부 지우면 "불일치 0"이 통과로 보인다.
if (countAnchors < MIN_COUNT_ANCHORS) {
  errors.push(
    `kind=count 앵커 ${countAnchors} < --min-count-anchors=${MIN_COUNT_ANCHORS} — 선언된 파생 계수가 사라지면 검사 11 은 아무것도 안 보면서 초록이 된다`,
  )
}

for (const w of warnings) console.warn(`::warning::${w}`)

if (errors.length) {
  for (const e of errors) console.error(`::error::${e}`)
  console.error(`문서 드리프트 ${errors.length}건`)
  process.exit(1)
}
console.log(
  `checked ${facts} facts across ${anchors} anchors · ${anchorsChecked} anchor links · ` +
    `${selfBlobLinks} self-blob targets · ${blobRefs} archive blob refs (고유 ${blobRefSeen.size}) · ` +
    `${injectedDocFiles} injected docs`,
)
