#!/usr/bin/env node
// **게시된 바이트**의 출처 증명 — JVM 밖 네 레인(dotnet · php · ruby · rust). JVM 은 `check-published-jvm-floor.mjs --attest`.
//
// 사슬: 릴리스 워크플로가 증명을 **건다**(`test-release-attestation.sh` 가 태그 전에 강제) → 이 파일이 레지스트리에서 소비자가
// 받는 그 바이트를 내려받아 증명과 **대조한다**. 거는 쪽만 있으면 레지스트리가 바이트를 바꿔도(.NET 이 실제로 바꾼다) 저장소는
// 전부 초록이다(등록부 four-lanes-provenance-unproven-on-published-bytes).
//
// 레인마다 **무엇을** 재는가 — 증명된 바이트가 곧 소비자가 받는 바이트인 단위다:
//   dotnet  nupkg 가 아니라 그 안의 `lib/**/*.dll` — nuget.org 가 저장소 서명을 넣어 nupkg 의 바이트를 바꾼다(실측 1.0.7 ·
//           dotnet-release.yml 의 증명 단계 주석). DLL 은 같은 바이트로 남는다.
//   php     미러 태그 zipball 의 `composer.json` 과 `src/**/*.php` — Packagist 의 배포물은 미러 커밋의 GitHub zipball 이고
//           아카이브 바이트는 우리가 만든 것이 아니다(php-release.yml 의 증명 단계 주석). ⚠️ 그 파일 중 증명이 없는 것이 하나라도
//           있으면 실패다 — 미러가 릴리스가 증명하지 않은 바이트를 싣는다는 뜻이다.
//   ruby    `.gem` 그대로 — RubyGems 는 받은 바이트를 그대로 준다.
//   rust    `.crate` 그대로 — crates.io 의 cksum 이 릴리스가 패키징한 파일과 같다(rust-release.yml 이 게시 뒤 확인한다).
//
// 고정값 넷을 다 건다(JVM 과 같다): --repo · --signer-workflow(레인의 릴리스 워크플로) · --source-ref(이 저장소의 그 판 태그) ·
// --source-digest(그 태그의 커밋 — 이 체크아웃에서 `git rev-parse`) + --deny-self-hosted-runners. ⚠️ 서명자를 고정하지 않으면
// `attestations: write` 를 가진 아무 잡이나 재서명할 수 있다(JVM 머리 주석). 종료 코드만 믿지 않는다 — `--format json` 의 결과가
// **그 파일의 sha256 을 주체로 싣는지**까지 본다(성공해도 아무것도 안 찍는 도구라 「돌았다」 의 증거가 그것뿐이다).
//
// 사용:
//   node scripts/check-published-provenance.mjs [--base=<디렉터리>] [--lang=dotnet,php,ruby,rust] [--repo=<owner/repo>] [--gh=<실행 파일>] [--root=<체크아웃>]
//   --base 가 디렉터리면 네트워크를 쓰지 않는다 — URL `https://<호스트>/<경로>` 를 `<base>/<호스트>/<경로>` 로 읽고(쿼리 무시,
//   net-stub.mjs 와 같은 배치), 미러 태그 목록은 `<base>/github.com/xzawed/keycloak-sdk-php` 저장소에 `git ls-remote` 한다.
//   --gh 가 `.mjs` 면 node 로 띄운다(자가테스트의 가짜 검증기). 띄우지 못하면 attest-tool-unavailable — 판정 못 함은 통과가 아니다.

import { readFileSync, existsSync, statSync, mkdtempSync, writeFileSync, rmSync, mkdirSync } from 'node:fs'
import { join, dirname } from 'node:path'
import { tmpdir } from 'node:os'
import { createHash } from 'node:crypto'
import { execFileSync, spawnSync } from 'node:child_process'
import { inflateRawSync } from 'node:zlib'

const argv = process.argv.slice(2)
const opt = (name, dflt) => {
  const hit = argv.find((a) => a.startsWith(`${name}=`))
  return hit === undefined ? dflt : hit.slice(name.length + 1)
}
const BASE = opt('--base', '')
const OFFLINE = BASE !== ''
const ONLY = opt('--lang', '')
const ROOT = opt('--root', '.')
const REPO = opt('--repo', process.env.GITHUB_REPOSITORY ?? '')
const GH = opt('--gh', '')
const MIRROR = 'https://github.com/xzawed/keycloak-sdk-php'
const UA = 'kcsdk-provenance-check' // crates.io 는 User-Agent 를 요구한다 — 사람 정보 없는 일반 이름

// 레인마다 그 판을 배포하고 증명한 워크플로 — 서명자 고정값이다.
const SIGNER = {
  dotnet: '.github/workflows/dotnet-release.yml',
  php: '.github/workflows/php-release.yml',
  ruby: '.github/workflows/ruby-release.yml',
  rust: '.github/workflows/rust-release.yml',
}
const TAG = { dotnet: 'dotnet-v', php: 'php-v', ruby: 'ruby-v', rust: 'rust-v' } // 이 저장소의 태그 접두(= df_tag)
// 증명 이전 판 — 경계 상수 하나로 얼린다(목록이 아니라 「이 판 이상은 증명돼야 한다」). 네 레인의 증명은 PR #1105(2026-11-16)가
// 걸었고, 그 뒤 첫 판이 아래다(태그 2026-12-06 · 실측 2026-12-15: dotnet DLL 2/2 · php 52/52 · ruby gem 1/1 일치).
// ⚠️ rust 는 1.2.0 이 그 뒤 첫 판인데도 **증명이 없다**(404) — 그 릴리스의 증명 단계가 실패했고 PR #1349 가 워크플로를 고쳤다.
// 그래서 경계는 1.2.0 의 다음 패치 1.2.1 이다: 다음 rust 판이 무엇이든(1.2.1 · 1.3.0) 증명을 요구한다. 그 판이 나올 때까지 rust
// 레인은 잴 판이 없다는 메모를 찍는다(실패가 아니다). 이 값은 docs/guides/verifying-releases.md 의 「since/after」 와 같아야 한다
// (자가테스트가 대조한다).
const FIRST_ATTESTED = { dotnet: '1.1.0', php: '1.6.0', ruby: '1.5.0', rust: '1.2.1' }
const LANES = Object.keys(FIRST_ATTESTED)

const errors = []
const notes = []
const fail = (code, ...lines) => {
  errors.push(code)
  console.error(`::error::${code}`)
  for (const l of lines) console.error(`  ${l}`)
}

const wanted = ONLY ? ONLY.split(',').map((s) => s.trim()).filter(Boolean) : LANES
const unknown = wanted.filter((l) => !LANES.includes(l))
if (unknown.length > 0 || wanted.length === 0) {
  fail('unknown-lang', `--lang=${ONLY}: 모르는 레인 ${unknown.join(',') || '(빈 목록)'} — 아는 것은 ${LANES.join(',')}`)
  process.exit(1)
}
if (!/^[\w.-]+\/[\w.-]+$/.test(REPO)) {
  fail('no-repo', `저장소를 모른다(--repo · GITHUB_REPOSITORY 없음: '${REPO}') — 고정할 서명자가 없다.`)
  process.exit(1)
}

// ── 가져오기 ────────────────────────────────────────────────────────────────
// 레지스트리 장애는 재시도 뒤 `registry-unreachable` 이라는 **다른 이름**으로 실패한다(JVM 오라클과 같은 이유 — 증명 불일치와
// 같은 모양이면 당번이 가르지 못한다).
const FETCH_TIMEOUT_MS = 30000
const RETRIES = 3
class Unreachable extends Error {}
const get = async (url) => {
  if (OFFLINE) {
    const u = new URL(url)
    const p = join(BASE, u.host, decodeURIComponent(u.pathname))
    if (!existsSync(p) || !statSync(p).isFile()) return null
    return readFileSync(p)
  }
  let last = ''
  for (let attempt = 1; attempt <= RETRIES; attempt++) {
    try {
      const r = await fetch(url, { headers: { 'User-Agent': UA }, signal: AbortSignal.timeout(FETCH_TIMEOUT_MS) })
      if (r.status === 404) return null
      if (r.ok) return Buffer.from(await r.arrayBuffer())
      last = `HTTP ${r.status}`
    } catch (e) {
      last = e.name === 'TimeoutError' ? `${FETCH_TIMEOUT_MS}ms 타임아웃` : String(e.message || e)
    }
    if (attempt < RETRIES) await new Promise((res) => setTimeout(res, attempt * 1500))
  }
  throw new Unreachable(`${url} — ${RETRIES}회 시도 후에도 실패(${last})`)
}
const getJson = async (lang, url) => {
  const b = await get(url)
  if (b === null) {
    fail('no-version-list', `${lang}: ${url} 이 404 다 — 좌표가 바뀌었거나 아무것도 게시되지 않았다.`)
    return null
  }
  try {
    return JSON.parse(b.toString('utf8'))
  } catch (e) {
    fail('unreadable-version-list', `${lang}: ${url} 이 JSON 이 아니다 — ${e.message}`)
    return null
  }
}

// ── 판 목록 — 레지스트리가 실제로 싣는 것(SSOT 의 의도가 아니라) ─────────────────
const versionsOf = {
  dotnet: async () => {
    const j = await getJson('dotnet', 'https://api.nuget.org/v3-flatcontainer/xzawed.keycloak.sdk/index.json')
    if (!j) return null
    if (!Array.isArray(j.versions)) return fail('unreadable-version-list', 'dotnet: index.json 에 versions 배열이 없다'), null
    return j.versions
  },
  ruby: async () => {
    const j = await getJson('ruby', 'https://rubygems.org/api/v1/versions/keycloak-sdk.json')
    if (!j) return null
    if (!Array.isArray(j)) return fail('unreadable-version-list', 'ruby: versions.json 이 배열이 아니다'), null
    // 플랫폼 gem 은 파일 이름이 다르다(`-<platform>.gem`) — 조용히 다른 파일을 재지 않게 실패로 둔다.
    const odd = j.filter((v) => v.platform !== 'ruby')
    if (odd.length) fail('unknown-platform', `ruby: 플랫폼 gem ${odd.map((v) => `${v.number}-${v.platform}`).join(', ')} — 이 검사는 ruby 플랫폼만 안다.`)
    return j.filter((v) => v.platform === 'ruby').map((v) => v.number)
  },
  rust: async () => {
    const j = await getJson('rust', 'https://crates.io/api/v1/crates/keycloak-sdk/versions')
    if (!j) return null
    if (!Array.isArray(j.versions)) return fail('unreadable-version-list', 'rust: versions 배열이 없다'), null
    // ⚠️ 쪽 나눔 — 다음 쪽이 있으면 그 판들이 **조용히** 빠진다. 따라가지 않고 실패로 알린다.
    if (j.meta && j.meta.next_page) return fail('paginated-version-list', `rust: 판 목록에 다음 쪽이 있다(${j.meta.next_page}) — 이 검사는 한 쪽만 읽는다.`), null
    return j.versions.map((v) => v.num)
  },
  php: async () => {
    const target = OFFLINE ? join(BASE, 'github.com', 'xzawed', 'keycloak-sdk-php') : MIRROR
    let out
    try {
      out = execFileSync('git', ['ls-remote', '--tags', target], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], timeout: 60_000 })
    } catch (e) {
      throw new Unreachable(`git ls-remote --tags ${target} — ${String(e.stderr || e.message).trim().split('\n').pop()}`)
    }
    const vs = new Set()
    for (const m of out.matchAll(/\trefs\/tags\/v([^\s^]+)(\^\{\})?$/gm)) vs.add(m[1])
    return [...vs]
  },
}
const urlOf = {
  dotnet: (v) => `https://api.nuget.org/v3-flatcontainer/xzawed.keycloak.sdk/${v.toLowerCase()}/xzawed.keycloak.sdk.${v.toLowerCase()}.nupkg`,
  php: (v) => `https://codeload.github.com/xzawed/keycloak-sdk-php/zip/refs/tags/v${v}`,
  ruby: (v) => `https://rubygems.org/downloads/keycloak-sdk-${v}.gem`,
  rust: (v) => `https://static.crates.io/crates/keycloak-sdk/keycloak-sdk-${v}.crate`,
}

// ── zip 읽기(nupkg · zipball) — 의존성 없이 ────────────────────────────────────
// JVM 오라클의 리더와 같은 규칙: EOCD 는 「주석 길이 == 남은 바이트」 로 가린다(zipball 의 아카이브 주석은 커밋 SHA 다) ·
// zip64 는 조용히 오독하지 않고 던진다 · STORED/DEFLATE 외의 방식도 던진다.
const readZip = (buf, label, want) => {
  let eocd = -1
  for (let i = buf.length - 22; i >= 0 && i >= buf.length - 66000; i--) {
    if (buf.readUInt32LE(i) !== 0x06054b50) continue
    if (buf.readUInt16LE(i + 20) !== buf.length - (i + 22)) continue
    eocd = i
    break
  }
  if (eocd < 0) throw new Error(`${label}: zip 끝 레코드를 못 찾았다(zip 이 아니거나 잘렸다)`)
  const count = buf.readUInt16LE(eocd + 10)
  let off = buf.readUInt32LE(eocd + 16)
  if (count === 0xffff || off === 0xffffffff) throw new Error(`${label}: zip64 다 — 이 리더는 지원하지 않는다`)
  const out = []
  for (let n = 0; n < count; n++) {
    if (buf.readUInt32LE(off) !== 0x02014b50) throw new Error(`${label}: 중앙 디렉터리 항목 ${n} 의 서명이 어긋난다`)
    const method = buf.readUInt16LE(off + 10)
    const csize = buf.readUInt32LE(off + 20)
    const nameLen = buf.readUInt16LE(off + 28)
    const extraLen = buf.readUInt16LE(off + 30)
    const cmtLen = buf.readUInt16LE(off + 32)
    const local = buf.readUInt32LE(off + 42)
    const name = buf.toString('utf8', off + 46, off + 46 + nameLen)
    off += 46 + nameLen + extraLen + cmtLen
    if (name.endsWith('/') || !want(name)) continue
    if (buf.readUInt32LE(local) !== 0x04034b50) throw new Error(`${label}: ${name} 의 로컬 헤더 서명이 어긋난다`)
    const start = local + 30 + buf.readUInt16LE(local + 26) + buf.readUInt16LE(local + 28)
    const raw = buf.subarray(start, start + csize)
    if (method !== 0 && method !== 8) throw new Error(`${label}: ${name} 의 압축 방식 ${method} 를 모른다`)
    out.push({ name, data: method === 0 ? raw : inflateRawSync(raw) })
  }
  return out
}

// 레인마다 받은 바이트 → 잴 파일 목록. 비면 공허다(호출부가 실패로 둔다).
const subjectsOf = {
  dotnet: (buf, v) => readZip(buf, `dotnet ${v}`, (n) => /^lib\/.+\.dll$/i.test(n)),
  php: (buf, v) => {
    // zipball 은 `<저장소>-<판>/` 한 단계 아래에 담긴다 — 첫 경로 조각을 떼고 본다.
    const strip = (n) => n.slice(n.indexOf('/') + 1)
    return readZip(buf, `php ${v}`, (n) => n.includes('/') && (strip(n) === 'composer.json' || /^src\/.+\.php$/.test(strip(n))))
      .map((e) => ({ name: strip(e.name), data: e.data }))
  },
  ruby: (buf, v) => [{ name: `keycloak-sdk-${v}.gem`, data: buf }],
  rust: (buf, v) => [{ name: `keycloak-sdk-${v}.crate`, data: buf }],
}

// ── 경계 · 태그 ─────────────────────────────────────────────────────────────
// x.y.z 숫자만 비교한다 — `0.1.0-rc.1`(nuget · crates) 과 `0.1.0.rc1`(RubyGems) 은 0.1.0 이다. ⚠️ 그 모양이 아닌 판은
// **건너뛰지 않는다**(증명을 요구하는 쪽 — JVM 오라클의 독립 레그 지목과 같은 이유).
const core = (s) => {
  const m = /^(\d+)\.(\d+)\.(\d+)(?:[-+].*|\.[A-Za-z].*)?$/.exec(s)
  return m ? [Number(m[1]), Number(m[2]), Number(m[3])] : null
}
const coreLess = (a, b) => {
  const x = core(a), y = core(b)
  if (!x || !y) return false
  for (let i = 0; i < 3; i++) if (x[i] !== y[i]) return x[i] < y[i]
  return false
}
const tagCommit = (tag) => {
  try {
    return execFileSync('git', ['-C', ROOT, 'rev-parse', '--verify', '-q', `refs/tags/${tag}^{commit}`], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim()
  } catch {
    return null
  }
}

// ── 증명 대조 ───────────────────────────────────────────────────────────────
const attested = Object.fromEntries(LANES.map((l) => [l, 0]))
const verify = (lang, v, tag, commit, subj, dir) => {
  const file = join(dir, subj.name)
  mkdirSync(dirname(file), { recursive: true })
  writeFileSync(file, subj.data)
  const sha = createHash('sha256').update(subj.data).digest('hex')
  const args = ['attestation', 'verify', file, '--repo', REPO, '--signer-workflow', `${REPO}/${SIGNER[lang]}`,
    '--source-ref', `refs/tags/${tag}`, '--source-digest', commit, '--deny-self-hosted-runners', '--format', 'json']
  const r = GH.endsWith('.mjs')
    ? spawnSync(process.execPath, [GH, ...args], { encoding: 'utf8', maxBuffer: 64 << 20 })
    : spawnSync(GH || 'gh', args, { encoding: 'utf8', windowsHide: true, timeout: 120_000, maxBuffer: 64 << 20 })
  if (r.error) {
    fail('attest-tool-unavailable', `${lang} ${v} ${subj.name}: gh 를 실행하지 못했다 — ${r.error.message}`, '증명을 판정하지 못했다(통과가 아니다).')
    return false
  }
  if (r.status !== 0) {
    fail(
      'attestation-failed',
      `${lang} ${v} ${subj.name}: 증명이 고정값과 맞지 않거나 없다 — 서명자 ${SIGNER[lang]} · ${tag} · ${commit.slice(0, 12)}`,
      ...`${r.stderr || ''}`.trim().split('\n').slice(-3).map((l) => `  ${l}`),
      '소비자가 받는 바이트를 우리 릴리스 워크플로가 그 태그에서 만들었다는 증거가 없다.',
    )
    return false
  }
  // 종료 코드 0 만으로는 「돌았다」 의 증거가 아니다 — 결과가 이 바이트를 주체로 싣는지 본다.
  let ok = false
  try {
    const res = JSON.parse(r.stdout)
    ok = Array.isArray(res) && res.some((x) => (x?.verificationResult?.statement?.subject ?? []).some((s) => s?.digest?.sha256 === sha))
  } catch {}
  if (!ok) {
    fail('attest-unconfirmed', `${lang} ${v} ${subj.name}: 검증기가 0 으로 끝났는데 결과(JSON)가 이 파일의 sha256 ${sha.slice(0, 12)} 을 주체로 싣지 않는다 — 판정을 믿을 근거가 없다.`)
    return false
  }
  attested[lang]++
  return true
}

// ── 본체 ────────────────────────────────────────────────────────────────────
try {
  for (const lang of wanted) {
    const list = await versionsOf[lang]()
    if (list === null) continue
    if (list.length === 0) {
      fail('empty-version-list', `${lang}: 레지스트리가 판을 하나도 싣지 않는다 — 파싱이 깨졌거나 좌표가 바뀌었다.`)
      continue
    }
    let due = 0
    for (const v of [...new Set(list)]) {
      if (coreLess(v, FIRST_ATTESTED[lang])) {
        notes.push(`skip ${lang} ${v} — 증명 경계 ${FIRST_ATTESTED[lang]} 미만이라 증명이 없다`)
        continue
      }
      due++
      const tag = `${TAG[lang]}${v}`
      const commit = tagCommit(tag)
      if (!commit) {
        fail('attest-no-tag-commit', `${lang} ${v}: 태그 ${tag} 의 커밋을 못 읽었다 — 고정할 소스가 없다(git fetch --tags 가 안 돌았나?).`)
        continue
      }
      const buf = await get(urlOf[lang](v))
      if (buf === null) {
        fail('missing-artifact', `${lang} ${v}: 판 목록은 싣는데 ${urlOf[lang](v)} 이 404 다.`)
        continue
      }
      let subjects
      try {
        subjects = subjectsOf[lang](buf, v)
      } catch (e) {
        fail('unreadable-artifact', `${lang} ${v}: ${e.message}`)
        continue
      }
      if (lang === 'php' && !subjects.some((s) => s.name === 'composer.json')) {
        fail('vacuous-artifact', `php ${v}: zipball 에 composer.json 이 없다 — 미러 태그의 모양이 바뀌었다.`)
        continue
      }
      // ⚠️ 판 단위 공허 — nupkg 에 DLL 이 0 개, zipball 에 src 가 0 개면 「증명 일치」 가 아니다.
      if (subjects.length === 0 || (lang === 'php' && subjects.length < 2)) {
        fail('vacuous-artifact', `${lang} ${v}: 받은 바이트에서 잴 파일을 하나도 못 꺼냈다 — 0 개를 훑고 통과하지 않는다.`)
        continue
      }
      const dir = mkdtempSync(join(tmpdir(), 'kcsdk-prov-'))
      let good = 0
      try {
        for (const s of subjects) if (verify(lang, v, tag, commit, s, dir)) good++
      } finally {
        rmSync(dir, { recursive: true, force: true })
      }
      const tagline = `${SIGNER[lang].split('/').pop()} @ ${tag} ${commit.slice(0, 12)}`
      if (good === subjects.length) {
        notes.push(`ok   ${lang} ${v} — ${subjects.length}개 파일 증명 일치(${tagline})${lang === 'dotnet' ? ` · ${subjects.map((s) => s.name).join(' ')}` : ''}`)
      }
    }
    // 레인 단위 — 경계 이상 판이 없으면 메모(rust 의 오늘). 실패가 아니다: 공허는 아래 전역 검사가 본다.
    if (due === 0) notes.push(`note ${lang} — 경계 ${FIRST_ATTESTED[lang]} 이상인 판이 아직 없다(게시된 ${list.length}개 전부 그 미만)`)
  }
} catch (e) {
  if (!(e instanceof Unreachable)) throw e
  fail('registry-unreachable', e.message, '이것은 **증명 불일치가 아니다** — 레지스트리에 닿지 못했다. 검사는 아무것도 판정하지 못했다.')
}

for (const n of notes) console.log(n)

const total = Object.values(attested).reduce((a, b) => a + b, 0)
// ⚠️ 전역 공허 — 아무 파일도 증명과 대조하지 못하고 끝난 실행은 「증명 일치」 가 아니다. 개수를 박지 않는다 — 규칙은 「하나 이상」.
if (errors.length === 0 && total === 0) {
  fail('vacuous-attest', `증명과 대조한 파일이 0 개다 — 경계(${JSON.stringify(FIRST_ATTESTED)}) 이상의 판을 하나도 못 읽었다.`)
}
if (errors.length) {
  console.error('')
  console.error('  다시 재는 법:')
  console.error('    node scripts/check-published-provenance.mjs --lang=<레인>   (gh 로그인 또는 GH_TOKEN 필요)')
  console.error('    gh attestation verify <파일> --repo xzawed/KeyCloakSDK --signer-workflow xzawed/KeyCloakSDK/<워크플로> --source-ref refs/tags/<태그> --source-digest <커밋> --deny-self-hosted-runners --format json')
  process.exit(1)
}
console.log(`ok   증명 대조 ${total}개 파일(${wanted.map((l) => `${l} ${attested[l]}`).join(' · ')})`)
