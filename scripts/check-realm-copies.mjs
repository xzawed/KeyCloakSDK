#!/usr/bin/env node
// check-realm-copies.mjs — every tracked `it-realm-realm.json` contains the Go core.
//
// Core is `go/testdata/it-realm-realm.json`. Copies are `git ls-files -z '*it-realm-realm.json'`
// in the repo root (argv[2], else cwd). A copy may add keys and array elements. It may not
// drop or change anything the core has.
//
//   objects            every core key is present and its value is contained
//   arrays of objects  each core element matches the copy element with the same identity
//                      (first present of clientId, username, name, alias, id). A core element
//                      with none of those must match a distinct copy element that contains it
//   arrays of scalars  set inclusion
//   scalars            strict equality
//
// One line per violation, then
//   realm copies: <n> checked against <core> — <k> violation(s)
// Exit 0 when k is 0. Exit 1 when k > 0. Exit 2 when the core is missing, fewer than 2 files
// are found, or a file is not valid JSON (the message says which).
import { execFileSync } from 'node:child_process'
import { readFileSync, writeSync } from 'node:fs'
import { resolve } from 'node:path'

const CORE = 'go/testdata/it-realm-realm.json'
const ID_KEYS = ['clientId', 'username', 'name', 'alias', 'id']
const ABSENT = Symbol('absent')

function emit(line) {
  writeSync(1, `${line}\n`)
}

function fail(msg) {
  emit(`realm copies: ${msg}`)
  process.exit(2)
}

function isPlainObject(v) {
  return v !== null && typeof v === 'object' && !Array.isArray(v)
}

function isScalar(v) {
  return v === null || typeof v !== 'object'
}

function has(obj, key) {
  return Object.prototype.hasOwnProperty.call(obj, key)
}

function show(v) {
  return v === ABSENT ? '<absent>' : JSON.stringify(v)
}

function line(path, kind, core, copy) {
  return `${path || '(root)'} — ${kind} (core ${show(core)}, copy ${show(copy)})`
}

function joinKey(path, key) {
  return path ? `${path}.${key}` : String(key)
}

function joinId(path, key, value) {
  const shown = typeof value === 'string' ? value : JSON.stringify(value)
  return `${path}[${key}=${shown}]`
}

function identity(obj) {
  for (const key of ID_KEYS) if (has(obj, key)) return [key, obj[key]]
  return null
}

function compare(core, copy, path, out) {
  if (isPlainObject(core)) {
    if (!isPlainObject(copy)) {
      out.push(line(path, 'differs', core, copy))
      return
    }
    for (const key of Object.keys(core)) {
      const next = joinKey(path, key)
      if (!has(copy, key)) out.push(line(next, 'missing', core[key], ABSENT))
      else compare(core[key], copy[key], next, out)
    }
    return
  }
  if (Array.isArray(core)) {
    if (!Array.isArray(copy)) {
      out.push(line(path, 'differs', core, copy))
      return
    }
    if (core.every(isPlainObject)) compareObjectArray(core, copy, path, out)
    else compareScalarArray(core, copy, path, out)
    return
  }
  if (core !== copy || !isScalar(copy)) out.push(line(path, 'differs', core, copy))
}

function compareScalarArray(core, copy, path, out) {
  const have = new Set()
  for (const el of copy) if (isScalar(el)) have.add(JSON.stringify(el))
  const seen = new Set()
  for (const el of core) {
    if (!isScalar(el)) {
      out.push(line(path, 'differs', el, ABSENT))
      continue
    }
    const key = JSON.stringify(el)
    if (seen.has(key)) continue
    seen.add(key)
    if (!have.has(key)) out.push(line(path, 'missing', el, ABSENT))
  }
}

function compareObjectArray(core, copy, path, out) {
  const used = new Array(copy.length).fill(false)
  const free = []
  for (let i = 0; i < core.length; i++) {
    const el = core[i]
    const id = identity(el)
    if (!id) {
      free.push({ el, i })
      continue
    }
    const [key, value] = id
    let found = -1
    for (let j = 0; j < copy.length; j++) {
      if (used[j] || !isPlainObject(copy[j])) continue
      if (has(copy[j], key) && copy[j][key] === value) {
        found = j
        break
      }
    }
    const next = joinId(path, key, value)
    if (found < 0) out.push(line(next, 'missing', el, ABSENT))
    else {
      used[found] = true
      compare(el, copy[found], next, out)
    }
  }
  const assign = (idx) => {
    if (idx === free.length) return true
    for (let j = 0; j < copy.length; j++) {
      if (used[j] || !isPlainObject(copy[j])) continue
      const trial = []
      compare(free[idx].el, copy[j], path, trial)
      if (trial.length) continue
      used[j] = true
      if (assign(idx + 1)) return true
      used[j] = false
    }
    return false
  }
  if (free.length === 0 || assign(0)) return
  for (const item of free) {
    let placed = false
    for (let j = 0; j < copy.length; j++) {
      if (used[j] || !isPlainObject(copy[j])) continue
      const trial = []
      compare(item.el, copy[j], path, trial)
      if (trial.length) continue
      used[j] = true
      placed = true
      break
    }
    if (!placed) out.push(line(`${path}[${item.i}]`, 'missing', item.el, ABSENT))
  }
}

function listFiles(root) {
  let buf
  try {
    buf = execFileSync('git', ['ls-files', '-z', '*it-realm-realm.json'], {
      cwd: root,
      stdio: ['ignore', 'pipe', 'pipe'],
    })
  } catch (err) {
    const stderr = err.stderr ? err.stderr.toString('utf8').trim() : err.message
    fail(`git ls-files failed: ${stderr}`)
  }
  return buf
    .toString('utf8')
    .split('\0')
    .filter((p) => p.length > 0)
    .map((p) => p.replace(/\\/g, '/'))
}

function loadAll(root, files) {
  const parsed = new Map()
  const bad = []
  for (const file of files) {
    let text
    try {
      text = readFileSync(resolve(root, file), 'utf8')
    } catch (err) {
      bad.push(`${file} (unreadable${err.code ? `: ${err.code}` : ''})`)
      continue
    }
    try {
      parsed.set(file, JSON.parse(text))
    } catch (err) {
      bad.push(`${file} (${err.message})`)
    }
  }
  if (bad.length) fail(`invalid JSON: ${bad.join('; ')}`)
  return parsed
}

const root = resolve(process.argv[2] ?? process.cwd())
const files = listFiles(root)
if (files.length < 2) fail(`found ${files.length} file(s), need at least 2`)
if (!files.includes(CORE)) fail(`core missing: ${CORE}`)
const parsed = loadAll(root, files)
const core = parsed.get(CORE)
const violations = []
for (const file of files) {
  const local = []
  compare(core, parsed.get(file), '', local)
  for (const item of local) violations.push(`${file}: ${item}`)
}
for (const item of violations) emit(item)
emit(`realm copies: ${files.length} checked against ${CORE} — ${violations.length} violation(s)`)
process.exit(violations.length === 0 ? 0 : 1)
