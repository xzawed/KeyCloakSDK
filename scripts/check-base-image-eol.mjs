#!/usr/bin/env node
// 하네스 Docker 베이스 이미지의 상류 지원 종료(EOL) 감시 (등록부 harness-base-images-unmanaged).
//
// dependabot 의 docker 생태계는 쓰지 않는다(docs/governance/rejected.md) — 떠다니는 마이너 태그가 패치는 이미 받고,
// 봇이 낼 것은 소비자 하한에 묶인 줄(rust MSRV · node engines · php · net8.0)의 마이너/메이저 범프뿐이다.
// 그 대신 이 스크립트가 **줄이 상류 지원을 잃었는가**만 본다 — alpine:3.21 이 2026-11-01 에 EOL 이 됐는데
// 아무것도 말하지 않았다(2026-12-16 실측).
//
// 날짜로 빨개지는 검사라 required(repo-hygiene)에 두지 않는다 — 그날 모든 PR 이 막힌다. 주간 security-audit.yml
// 이 돌고, 빨강은 nightly-alert 가 이슈로 연다. 자가테스트는 오프라인(EOL_DATA_DIR · EOL_TODAY)으로 repo-hygiene 에서.
//
// 사용: node scripts/check-base-image-eol.mjs [<루트>] [--parse-only]
//   --parse-only: 조회 · 날짜 없이 모든 FROM 이 MAP 에 읽히고 면제가 낡지 않았는지만 본다(repo-hygiene — 날짜로 빨개지지 않는다)
//   종료 0 지원 중 · 1 EOL 이 지난 줄 / 모르는 이미지 / 낡은 면제 · 2 조회 실패(「지원 중」이 아니다)
import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const argv = process.argv.slice(2)
const root = argv.find((a) => !a.startsWith('--')) ?? '.'
const parseOnly = argv.includes('--parse-only')
const today = process.env.EOL_TODAY ?? new Date().toISOString().slice(0, 10)
const dataDir = process.env.EOL_DATA_DIR // 자가테스트용: <제품>.json 이 든 디렉터리

// 이미지 저장소 → 태그에서 (endoflife.date 제품, 주기) 목록. 모르는 저장소 · 못 읽는 태그는 실패한다(조용히 빠지지 않게).
const one = (product, re) => (tag) => {
  const m = re.exec(tag)
  return m ? [[product, m[1]]] : null
}
const MAP = {
  alpine: one('alpine-linux', /^(\d+\.\d+)(?:\.\d+)?$/),
  node: one('nodejs', /^(\d+)(?:[.-]|$)/),
  python: one('python', /^(\d+\.\d+)(?:[.-]|$)/),
  ruby: one('ruby', /^(\d+\.\d+)(?:[.-]|$)/),
  php: one('php', /^(\d+\.\d+)(?:[.-]|$)/),
  golang: one('go', /^(\d+\.\d+)(?:[.-]|$)/),
  rust: one('rust', /^(\d+\.\d+)(?:[.-]|$)/),
  'eclipse-temurin': one('eclipse-temurin', /^(\d+)(?:[.-]|$)/),
  // maven:3.9-eclipse-temurin-21-alpine — 두 제품이 한 줄에 있다. `-alpine` 은 판을 말하지 않아 재지 않는다.
  maven: (tag) => {
    const m = /^(\d+\.\d+)(?:\.\d+)?-eclipse-temurin-(\d+)(?:-|$)/.exec(tag)
    return m ? [['apache-maven', m[1]], ['eclipse-temurin', m[2]]] : null
  },
  'mcr.microsoft.com/dotnet/sdk': one('dotnet', /^(\d+)\.\d+(?:-|$)/),
  'mcr.microsoft.com/dotnet/aspnet': one('dotnet', /^(\d+)\.\d+(?:-|$)/),
}
// EOL 이 지나도 일부러 그 줄에 머무는 이미지. 이유를 적고, 그 줄이 사라지면(낡은 면제) 실패한다.
const EXEMPT = {
  'rust:1.88-alpine': 'MSRV 바닥에서 빌드한다 — check-versions.mjs 가 Cargo.toml rust-version 과 조인한다(rust 는 최신만 지원)',
  'mcr.microsoft.com/dotnet/sdk:8.0-alpine': 'net8.0 TFM 소비자 하한 — 판정은 등록부 dotnet-eol-dependency-lines',
  'mcr.microsoft.com/dotnet/aspnet:8.0': 'net8.0 TFM 소비자 하한 — 판정은 등록부 dotnet-eol-dependency-lines',
}

// FROM 줄 → { file, line, image } (test-base-images.sh 와 같은 규칙: 픽스처 제외 · 플랫폼 인자 · 앞 단계 별칭 · scratch)
function fromLines() {
  const files = execFileSync('git', ['-C', root, 'ls-files'], { encoding: 'utf8' })
    .split('\n')
    .filter((f) => /dockerfile/i.test(f) && !f.startsWith('scripts/test/fixtures/'))
  const out = []
  for (const file of files) {
    const aliases = new Set(['scratch'])
    readFileSync(join(root, file), 'utf8')
      .split(/\r?\n/)
      .forEach((text, i) => {
        const m = /^\s*FROM\s+(?:--\S+\s+)*(\S+)(?:\s+AS\s+(\S+))?/i.exec(text)
        if (!m) return
        if (!aliases.has(m[1].toLowerCase())) out.push({ file, line: i + 1, image: m[1] })
        if (m[2]) aliases.add(m[2].toLowerCase())
      })
  }
  return out
}

const cache = new Map()
async function cycles(product) {
  if (!cache.has(product)) {
    cache.set(
      product,
      (async () => {
        if (dataDir) return JSON.parse(readFileSync(join(dataDir, `${product}.json`), 'utf8'))
        const res = await fetch(`https://endoflife.date/api/${product}.json`, { signal: AbortSignal.timeout(20000) })
        if (!res.ok) throw new Error(`HTTP ${res.status}`)
        return res.json()
      })(),
    )
  }
  return cache.get(product)
}

const errors = []
const lines = fromLines()
const exemptSeen = new Set()
let judged = 0
for (const { file, line, image } of lines) {
  const ref = image.replace(/@sha256:[0-9a-f]+$/i, '') // digest 핀은 판을 말하지 않는다 — 태그로 판정한다
  const at = ref.lastIndexOf(':')
  const slash = ref.lastIndexOf('/')
  const repo = at > slash ? ref.slice(0, at) : ref
  const tag = at > slash ? ref.slice(at + 1) : ''
  const pairs = MAP[repo]?.(tag)
  if (!pairs) {
    errors.push(`${file}:${line} ${image} — 모르는 이미지 · 태그 꼴이다(MAP 에 저장소와 주기 읽는 법을 더한다)`)
    continue
  }
  if (image in EXEMPT) {
    exemptSeen.add(image)
    continue
  }
  if (parseOnly) continue
  for (const [product, cycle] of pairs) {
    let list
    try {
      list = await cycles(product)
    } catch (e) {
      console.error(`조회 실패: endoflife.date ${product} — ${e.message}. 「지원 중」으로 읽지 않는다`)
      process.exit(2)
    }
    const row = list.find((r) => String(r.cycle) === cycle)
    if (!row) {
      errors.push(`${file}:${line} ${image} — endoflife.date ${product} 에 주기 ${cycle} 이 없다`)
      continue
    }
    judged++
    const eol = row.eol
    if (eol === true || (typeof eol === 'string' && eol <= today)) {
      errors.push(`${file}:${line} ${image} — ${product} ${cycle} 지원 종료 ${eol === true ? '(날짜 없음)' : eol} ≤ ${today}: 지원 중인 주기로 올린다(같은 저장소는 한 태그 — test-base-images.sh)`)
    }
  }
}
for (const img of Object.keys(EXEMPT)) {
  if (!exemptSeen.has(img)) errors.push(`면제표의 ${img} 를 쓰는 FROM 이 없다 — 낡은 면제는 지운다`)
}
if (lines.length === 0) errors.push('FROM 줄을 하나도 못 읽었다 — 공허한 초록이 아니다')

if (errors.length) {
  for (const e of errors) console.error(e)
  process.exit(1)
}
console.log(
  parseOnly
    ? `OK(--parse-only): FROM ${lines.length} 줄 전부 읽힘 · 면제 ${exemptSeen.size}`
    : `OK: FROM ${lines.length} 줄 · 판정 ${judged} · 면제 ${exemptSeen.size} — 기준일 ${today}`,
)
