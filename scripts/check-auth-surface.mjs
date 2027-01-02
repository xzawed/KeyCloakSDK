#!/usr/bin/env node
// Auth surface reference(docs/reference/auth-surface.md)의 두 표를 아홉 언어 소스와 대조한다.
//
// 표 둘 — `## Auth operations`(AuthClient 의 공개 메서드) · `## OIDC endpoint fields`(엔드포인트 타입의 공개 필드 · 접근자).
// 각 언어 열의 **이름 집합**이 그 언어 소스에서 뽑은 공개 이름 집합과 **정확히 같아야** 한다(집합 동치). 한 언어만 가진
// 이름은 고치지 않고 표에 **선언**한다 — 공개 API 를 빼는 것은 게시된 패키지의 semver MAJOR 다(등록부
// auth-surface-parity-unguarded, 판정 = 표 + 가드). 그래서 이 가드가 잡는 것은 「선언 없이 새로 갈라지는 것」이다.
//
// 기대값을 여기에 적지 않는다 — 표의 셀과 소스 선언을 같은 자리에서 읽어 비교한다.
//
// 가시성 규칙(언어별 — 추출기 머리 주석이 소유한다):
//   Java/.NET  `public` 메서드 · 생성자 제외        Kotlin   기본 공개 `fun` — private/internal/protected 제외, 클래스 직속만
//   Node       `#`/private/protected 아닌 메서드 · constructor/toJSON/toString 제외
//   Go         `AuthClient` 수신자의 대문자 메서드(패키지 전체) · String/GoString/Format 제외
//   PHP        private/protected 아닌 `function` · `__` 매직 메서드 제외
//   Rust       모든 `impl AuthClient` 블록의 `pub fn` + `impl <Trait> for AuthClient` 의 메서드 · 생성자(`self` 를 받지 않고
//              `Self` · `Result<Self>` 를 돌려주는 것 — new · with_http_builder) 제외. 그 밖의 정적 함수는 센다
//   Ruby       줄 순서대로 — 맨 `private`/`protected` 는 닫고 맨 `public` 은 연다 · `private :name` 은 그 이름을 닫는다 ·
//              `def` 와 attr_reader/attr_accessor 를 센다 · initialize · `self.` 제외 · 클래스 직속만(중첩 클래스 제외)
//   .NET       메서드에 더해 공개 속성(`=>` · `{ get`)도 — 두 표 모두
//   Python     `_` 로 시작하지 않는 `def` — aio 미러(AsyncAuthClient)는 sync 집합에서 close→aclose 와 같아야 한다
// 엔드포인트 표는 필드 · 접근자만 센다 — 정적 팩터리(forRealm · For · from_config · for_realm · new · Rust 의 self 없는 연관 함수)는 표에 없다.
//
// ⚠️ 「추출 0」은 실패다 — 단 0 을 세는 것은 **가시성으로 거르기 전** 선언 수다. Go 의 엔드포인트 타입은 비공개라
// 공개 이름이 정상적으로 0 이다(표의 Go 열이 전부 `—`). 타입을 찾지 못하면(이름이 바뀌면) 선언 수도 0 이라 운다.
// ⚠️ 못 가르는 것(범위 밖 — PM 판정 2026-12-15):
//   · 블록 주석 · 문자열 안의 선언 꼴 줄 — 파서가 아니라 줄 머리 닻이라 선언으로 센다(admin 가드와 같다).
//   · Kotlin 최상위 확장 함수(`fun AuthClient.x()`) — AuthClient 클래스 몸통만 본다.
//   · Ruby `def self.x`(AuthClient 의 클래스 메서드) — 인스턴스 표면만 센다.
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join, relative, resolve } from "node:path";
import { pathToFileURL } from "node:url";

const ABSENT = "\u2014";
const LANGS = {
  Java: "java",
  Kotlin: "kotlin",
  Node: "node",
  Go: "go",
  ".NET": "dotnet",
  PHP: "php",
  Rust: "rust",
  Ruby: "ruby",
  Python: "python",
};
const COLUMNS = Object.keys(LANGS);
const OPS = "Auth operations";
const FIELDS = "OIDC endpoint fields";
const TABLES = [OPS, FIELDS];
const DOC_REL = "docs/reference/auth-surface.md";

// ── 소스 위치 — 여기 한 자리에만 둔다(자가테스트가 `--print-sources` 로 같은 목록을 읽는다) ──────────────
const SRC = {
  java: {
    [OPS]: ["java/keycloak-sdk-auth/src/main/java/io/github/xzawed/keycloak/auth/AuthClient.java"],
    [FIELDS]: ["java/keycloak-sdk-auth/src/main/java/io/github/xzawed/keycloak/auth/OidcMetadata.java"],
  },
  kotlin: {
    [OPS]: ["kotlin/src/main/kotlin/io/github/xzawed/keycloak/auth.kt"],
    [FIELDS]: ["kotlin/src/main/kotlin/io/github/xzawed/keycloak/oidc.kt"],
  },
  node: { [OPS]: ["node/src/auth.ts"], [FIELDS]: ["node/src/oidc-metadata.ts"] },
  // go 는 단일 패키지라 메서드 · 타입이 어느 파일에든 올 수 있다 — 패키지 전체(`_test.go` 제외)를 본다.
  go: { [OPS]: "go-package", [FIELDS]: "go-package" },
  dotnet: {
    [OPS]: ["dotnet/src/Xzawed.Keycloak.Sdk/AuthClient.cs"],
    [FIELDS]: ["dotnet/src/Xzawed.Keycloak.Sdk/OidcEndpoints.cs"],
  },
  php: { [OPS]: ["php/src/AuthClient.php"], [FIELDS]: ["php/src/OidcEndpoints.php"] },
  rust: { [OPS]: ["rust/src/auth.rs"], [FIELDS]: ["rust/src/oidc.rs"] },
  ruby: {
    [OPS]: ["ruby/lib/keycloak_sdk/auth_client.rb"],
    [FIELDS]: ["ruby/lib/keycloak_sdk/oidc_endpoints.rb"],
  },
  python: {
    [OPS]: ["python/src/keycloak_sdk/auth.py"],
    [FIELDS]: ["python/src/keycloak_sdk/oidc.py"],
  },
};
const PY_AIO = "python/src/keycloak_sdk/aio/auth.py";

let rootArg = null;
let docArg = null;
let printSources = false;
let printLangs = false;
for (const arg of process.argv.slice(2)) {
  if (arg.startsWith("--doc=")) docArg = arg.slice("--doc=".length);
  else if (arg === "--print-sources") printSources = true;
  else if (arg === "--langs") printLangs = true;
  else if (!arg.startsWith("--") && rootArg === null) rootArg = arg;
}

const ROOT = resolve(rootArg ?? ".");
const DOC = resolve(docArg ?? join(ROOT, DOC_REL));
const rel = (p) => relative(ROOT, p).split("\\").join("/");

function die(msg) {
  console.error(`auth-surface: ${msg}`);
  process.exit(1);
}

function read(relPath) {
  const p = join(ROOT, relPath);
  if (!existsSync(p)) die(`source file missing: ${relPath}`);
  return readFileSync(p, "utf8").replace(/\r\n/g, "\n");
}

function goFiles() {
  const dir = join(ROOT, "go");
  if (!existsSync(dir)) die("source directory missing: go");
  return readdirSync(dir)
    .filter((n) => n.endsWith(".go") && !n.endsWith("_test.go"))
    .sort()
    .map((n) => `go/${n}`);
}

function sourcesOf(lang, table) {
  const s = SRC[lang][table];
  return s === "go-package" ? goFiles() : s;
}

// 시작 줄(startRe)부터 닫는 줄(endRe, 시작 뒤 첫 매치)까지의 줄들. 못 찾으면 [].
function block(lines, startRe, endRe) {
  const a = lines.findIndex((l) => startRe.test(l));
  if (a < 0) return [];
  for (let b = a + 1; b < lines.length; b++) if (endRe.test(lines[b])) return lines.slice(a, b + 1);
  return lines.slice(a);
}

// 같은 꼴의 블록 **전부**를 이어 붙인다 — Rust 는 `impl AuthClient` 를 여럿 둘 수 있다(첫 블록만 읽으면 둘째의 pub fn 을 놓친다).
function blocks(lines, startRe, endRe) {
  const out = [];
  for (let i = 0; i < lines.length; i++) {
    if (!startRe.test(lines[i])) continue;
    const b = block(lines.slice(i), startRe, endRe);
    out.push(...b);
    i += b.length - 1;
  }
  return out;
}

// Python 클래스 몸통 — 다음 열 0 의 (빈 줄 · 주석 아닌) 줄 앞까지.
function pyBlock(lines, cls) {
  const a = lines.findIndex((l) => new RegExp(`^class ${cls}\\b`).test(l));
  if (a < 0) return [];
  let b = a + 1;
  while (b < lines.length && !/^[^\s#]/.test(lines[b])) b++;
  return lines.slice(a, b);
}

// 추출 결과: raw = 가시성으로 거르기 전 선언 이름 수, names = Map<공개 이름, 파일>.
function result() {
  return { raw: 0, names: new Map() };
}
function add(r, name, file, isPublic) {
  r.raw += 1;
  if (isPublic && !r.names.has(name)) r.names.set(name, file);
}

const has = (mods, ...ws) => ws.some((w) => new RegExp(`\\b${w}\\b`).test(mods));

function extract(lang, table) {
  const r = result();
  const files = sourcesOf(lang, table);
  const ops = table === OPS;
  for (const file of files) {
    const lines = read(file).split("\n");
    switch (lang) {
      case "java": {
        const cls = ops ? "AuthClient" : "OidcMetadata";
        const body = block(lines, new RegExp(`^public\\s+(?:final\\s+)?class\\s+${cls}\\b`), /^\}/);
        const re =
          /^ {2}((?:(?:public|protected|private|static|final|synchronized|abstract|native|default)\s+)*)(?:<[^>]+>\s+)?[\w.<>[\],? ]+?\s+(\w+)\s*\(/;
        for (const l of body) {
          const m = re.exec(l);
          if (!m || m[2] === cls) continue;
          add(r, m[2], file, has(m[1], "public") && (ops || !has(m[1], "static")));
        }
        break;
      }
      case "kotlin": {
        if (ops) {
          const body = block(lines, /^(?:public\s+)?class\s+AuthClient\b/, /^\}/);
          const re = /^ {4}((?:[a-z]+\s+)*)fun\s+(?:<[^>]*>\s+)?(?:[\w.]+\.)?(\w+)\s*[(<]/;
          for (const l of body) {
            const m = re.exec(l);
            if (m) add(r, m[2], file, !has(m[1], "private", "internal", "protected"));
          }
        } else {
          const body = block(lines, /^(?:public\s+)?data\s+class\s+OidcEndpoints\b/, /^\}/);
          const re = /^ {4}((?:[a-z]+\s+)*)(?:val|var)\s+(\w+)/;
          for (const l of body) {
            const m = re.exec(l);
            if (m) add(r, m[2], file, !has(m[1], "private", "internal", "protected"));
          }
        }
        break;
      }
      case "node": {
        if (ops) {
          const body = block(lines, /^export\s+class\s+AuthClient\b/, /^\}/);
          const re =
            /^ {2}((?:(?:public|private|protected|static|async|override|get|set)\s+)*)(#?[A-Za-z_$][\w$]*)\s*(?:<[^>]*>)?\s*\(/;
          const skip = new Set(["constructor", "toJSON", "toString"]);
          for (const l of body) {
            const m = re.exec(l);
            if (!m || skip.has(m[2])) continue;
            add(r, m[2], file, !m[2].startsWith("#") && !has(m[1], "private", "protected"));
          }
        } else {
          const body = block(lines, /^export\s+interface\s+OidcEndpoints\b/, /^\}/);
          const re = /^ {2}(?:readonly\s+)?([A-Za-z_$][\w$]*)\??\s*[:(]/;
          for (const l of body) {
            const m = re.exec(l);
            if (m) add(r, m[1], file, true);
          }
        }
        break;
      }
      case "go": {
        if (ops) {
          const re = /^func\s+\(\s*\w*\s*\*?AuthClient\)\s+(\w+)\s*[([]/;
          const skip = new Set(["String", "GoString", "Format"]);
          for (const l of lines) {
            const m = re.exec(l);
            if (!m || skip.has(m[1])) continue;
            add(r, m[1], file, /^[A-Z]/.test(m[1]));
          }
        } else {
          // 비공개 타입 `endpoints` — 필드가 대문자여도 소비자는 타입에 닿지 못한다. 공개 타입으로 바뀌면 이 블록이 비어 운다.
          const body = block(lines, /^type\s+endpoints\s+struct\s*\{/, /^\}/);
          for (const l of body.slice(1, -1)) {
            const m = /^\t(\w+)\s/.exec(l);
            if (m) add(r, m[1], file, false);
          }
        }
        break;
      }
      case "dotnet": {
        const cls = ops ? "AuthClient" : "OidcEndpoints";
        const text = lines.join("\n");
        const body = block(lines, new RegExp(`^public\\s+(?:sealed\\s+)?(?:partial\\s+)?(?:class|record)\\s+${cls}\\b`), /^\}/);
        const re =
          /^ {4}((?:(?:public|private|protected|internal|static|async|virtual|override|sealed|new|unsafe|extern|partial|readonly)\s+)*)[\w<>[\],.? ]+?\s+(\w+)\s*(?:<[^>]*>)?\s*\(/;
        for (const l of body) {
          const m = re.exec(l);
          if (!m || m[2] === cls) continue;
          add(r, m[2], file, ops && has(m[1], "public"));
        }
        if (!ops) {
          // 위치 레코드의 매개변수는 공개 init 속성이다.
          const rec = new RegExp(`record\\s+${cls}\\s*\\(([^)]*)\\)`).exec(text);
          if (rec) {
            for (const p of rec[1].split(",")) {
              const m = /(\w+)\s*$/.exec(p.replace(/=.*$/s, "").trim());
              if (m) add(r, m[1], file, true);
            }
          }
        }
        // 속성(`=>` · `{ get`)도 공개 이름이다 — 연산 표에서도(AuthClient 의 공개 속성은 소비자가 부르는 표면이다).
        const prop = /^ {4}((?:(?:public|private|protected|internal|static|required|virtual|override|new|readonly)\s+)*)[\w<>[\],.?]+\s+(\w+)\s*(?:\{|=>)/;
        for (const l of body) {
          const m = prop.exec(l);
          if (m) add(r, m[2], file, has(m[1], "public") && (ops || !has(m[1], "static")));
        }
        break;
      }
      case "php": {
        const cls = ops ? "AuthClient" : "OidcEndpoints";
        const body = block(lines, new RegExp(`^(?:final\\s+|abstract\\s+|readonly\\s+)*class\\s+${cls}\\b`), /^\}/);
        const re = /^\s*((?:(?:public|private|protected|static|final|abstract)\s+)*)function\s+(\w+)\s*\(/;
        for (const l of body) {
          const m = re.exec(l);
          if (!m) continue;
          const pub = !has(m[1], "private", "protected") && !m[2].startsWith("__");
          add(r, m[2], file, pub && (ops || !has(m[1], "static")));
        }
        break;
      }
      case "rust": {
        const cls = ops ? "AuthClient" : "OidcEndpoints";
        const fnRe = /^ {4}((?:pub(?:\([^)]*\))?\s+)?)(?:(?:const|async|unsafe)\s+)*fn\s+(\w+)/;
        const inherent = blocks(lines, new RegExp(`^impl(?:<[^>]*>)?\\s+${cls}\\s*\\{`), /^\}/);
        // 서명 = fn 줄부터 본문을 여는 `{`(선언이면 `;`)로 끝나는 줄까지 — rustfmt 는 긴 인자 목록을 줄마다 나눈다.
        const signature = (i) => {
          const end = inherent.findIndex((l, j) => j >= i && /[{;]\s*$/.test(l));
          return inherent.slice(i, end < 0 ? undefined : end + 1).join("\n");
        };
        for (const [i, l] of inherent.entries()) {
          const m = fnRe.exec(l);
          if (!m) continue;
          const receiver = /\bself\b/.test(signature(i));
          const ctor = !receiver && /->\s*(?:Result<\s*)?Self\b/.test(signature(i));
          // 기능 표는 생성자만 뺀다(정적 함수도 기능일 수 있다) — 엔드포인트 표는 접근자만이라 `self` 없는 것을 다 뺀다.
          add(r, m[2], file, m[1].trim() === "pub" && (ops ? !ctor : receiver));
        }
        if (ops) {
          // `impl <Trait> for AuthClient` — 트레이트 메서드는 타입이 공개면 공개다(lib.rs 가 트레이트를 재노출한다).
          const head = /^impl(?:<[^>]*>)?\s+[\w:]+(?:<[^>]*>)?\s+for\s+AuthClient\s*\{/;
          for (const l of blocks(lines, head, /^\}/)) {
            const m = fnRe.exec(l);
            if (m) add(r, m[2], file, true);
          }
        } else {
          for (const l of block(lines, /^pub\s+struct\s+OidcEndpoints\s*\{/, /^\}/).slice(1, -1)) {
            const m = /^ {4}(pub(?:\([^)]*\))?\s+)?(\w+)\s*:/.exec(l);
            if (m) add(r, m[2], file, (m[1] ?? "").trim() === "pub");
          }
        }
        break;
      }
      case "ruby": {
        const cls = ops ? "AuthClient" : "OidcEndpoints";
        const a = lines.findIndex((l) => new RegExp(`^\\s*class\\s+${cls}\\b`).test(l));
        if (a < 0) break;
        const indent = /^\s*/.exec(lines[a])[0];
        const body = block(lines.slice(a), /./, new RegExp(`^${indent}end\\b`));
        // 줄 순서대로 판정한다 — 맨 `private`/`protected` 는 닫고 맨 `public` 은 다시 연다 · `private :a, :b`(기호 꼴)는 앞서
        // 선언된 그 이름만 닫는다 · `private def x` 는 그 def 만. attr_reader/attr_accessor 는 두 표 모두에서 공개 이름이다.
        // 클래스 직속(들여쓰기 = 클래스 + 2)만 본다 — 중첩 클래스(`GrantRefused` · private_constant)의 attr_reader · def ·
        // `private` 는 AuthClient 의 표면이 아니다(Kotlin 의 「클래스 직속만」과 같다).
        const member = `${indent}  `;
        let pub = true;
        let skipped = 0;
        const vis = new Map(); // 이름 → 마지막 판정(공개?)
        for (const l of body) {
          if (/^\s*/.exec(l)[0] !== member) continue;
          const bare = /^\s*(private|protected|public)\s*$/.exec(l);
          if (bare) {
            pub = bare[1] === "public";
            continue;
          }
          const sym = /^\s*(private|protected|public)\s+(:\w+[?!=]?(?:\s*,\s*:\w+[?!=]?)*)\s*$/.exec(l);
          if (sym) {
            for (const s of sym[2].matchAll(/:(\w+[?!=]?)/g)) if (vis.has(s[1])) vis.set(s[1], sym[1] === "public");
            continue;
          }
          const d = /^\s*(?:(private|protected|public)\s+)?def\s+(self\.)?(\w+[?!=]?)/.exec(l);
          if (d) {
            if (d[2] || d[3] === "initialize") skipped += 1;
            else vis.set(d[3], d[1] ? d[1] === "public" : pub);
            continue;
          }
          const at = /^\s*attr_(?:reader|accessor)\s+(.+)$/.exec(l);
          if (at) for (const s of at[1].matchAll(/:(\w+)/g)) vis.set(s[1], pub);
        }
        for (const [name, isPub] of vis) add(r, name, file, isPub);
        r.raw += skipped;
        break;
      }
      case "python": {
        const body = pyBlock(lines, ops ? "AuthClient" : "OidcEndpoints");
        let prop = false;
        for (const l of body) {
          if (/^ {4}@property\b/.test(l)) {
            prop = true;
            continue;
          }
          const d = /^ {4}(?:async\s+)?def\s+(\w+)/.exec(l);
          if (d) {
            add(r, d[1], file, !d[1].startsWith("_") && (ops || prop));
          } else if (!ops) {
            const f = /^ {4}([A-Za-z_]\w*)\s*:/.exec(l);
            if (f) add(r, f[1], file, !f[1].startsWith("_"));
          }
          if (!/^ {4}@/.test(l)) prop = false;
        }
        break;
      }
      default:
        die(`no extractor for ${lang}`);
    }
  }
  return { ...r, label: files.length === 1 ? files[0] : `${lang}/*.${lang}` };
}

function pyAio() {
  const r = result();
  for (const l of pyBlock(read(PY_AIO).split("\n"), "AsyncAuthClient")) {
    const d = /^ {4}(?:async\s+)?def\s+(\w+)/.exec(l);
    if (d) add(r, d[1], PY_AIO, !d[1].startsWith("_"));
  }
  return r;
}

// ── 문서 — 제목 줄로 표를 찾는다(제목이 곧 조준점) ─────────────────────────────────────────────────
function parseTable(text, table) {
  const lines = text.replace(/\r\n/g, "\n").split("\n");
  const h = lines.findIndex((l) => l.trim() === `## ${table}`);
  if (h < 0) die(`${rel(DOC)}: no "## ${table}" heading`);
  // 제목이 둘이면 앞의 것이 뒤의 표를 가린다(첫 매치만 읽으므로) — 어느 쪽이 권위인지 가를 수 없어 실패다.
  const n = lines.filter((l) => l.trim() === `## ${table}`).length;
  if (n !== 1) die(`${rel(DOC)}: "## ${table}" heading appears ${n} times — want exactly one`);
  let i = h + 1;
  while (i < lines.length && !lines[i].startsWith("|")) {
    if (/^#{1,6} /.test(lines[i])) die(`${rel(DOC)}: no table under "## ${table}"`);
    i++;
  }
  const rows = [];
  for (; i < lines.length && lines[i].startsWith("|"); i++) rows.push(lines[i]);
  const cells = (row) => row.replace(/^\|/, "").replace(/\|\s*$/, "").split("|").map((c) => c.trim());
  if (rows.length < 3) die(`${rel(DOC)}: "## ${table}" table has no body rows`);
  const header = cells(rows[0]).slice(1);
  if (header.join("|") !== COLUMNS.join("|")) {
    die(`${rel(DOC)}: "## ${table}" columns are ${JSON.stringify(header)}, want ${JSON.stringify(COLUMNS)}`);
  }
  const declared = Object.fromEntries(COLUMNS.map((c) => [c, new Map()]));
  for (const row of rows.slice(2)) {
    const c = cells(row);
    if (c.length !== COLUMNS.length + 1) die(`${rel(DOC)}: "## ${table}" row has ${c.length} cells, want ${COLUMNS.length + 1}: ${row}`);
    const concept = c[0];
    COLUMNS.forEach((lang, k) => {
      const cell = c[k + 1];
      if (cell === ABSENT) return;
      for (const part of cell.split(" · ")) {
        const m = /^`([^`\s]+)`$/.exec(part.trim());
        if (!m) die(`${rel(DOC)}: "## ${table}" row "${concept}" ${lang} cell is not backticked names joined by " · " or "${ABSENT}": ${JSON.stringify(cell)}`);
        if (declared[lang].has(m[1])) {
          die(`${rel(DOC)}: "## ${table}" ${lang} declares ${m[1]} in two rows ("${declared[lang].get(m[1])}" · "${concept}")`);
        }
        declared[lang].set(m[1], concept);
      }
    });
  }
  return declared;
}

function main() {
  if (printLangs) {
    // 이 가드가 대조하는 언어 집합(`covered <언어>`) — scripts/test/test-lang-universe.sh 가 트리의 언어 집합과 대조한다.
    for (const id of Object.values(LANGS)) console.log(`covered ${id}`);
    return 0;
  }
  if (printSources) {
    const all = new Set([PY_AIO]);
    for (const id of Object.values(LANGS)) for (const t of TABLES) for (const f of sourcesOf(id, t)) all.add(f);
    for (const f of [...all].sort()) console.log(f);
    return 0;
  }
  if (!existsSync(DOC)) die(`cannot read ${DOC}`);
  const docText = readFileSync(DOC, "utf8");
  const docName = rel(DOC).startsWith("..") ? DOC : rel(DOC);
  const errors = [];
  let total = 0;
  for (const table of TABLES) {
    const declared = parseTable(docText, table);
    for (const [label, id] of Object.entries(LANGS)) {
      const got = extract(id, table);
      if (got.raw === 0) {
        errors.push(`${label} ${table}: extracted nothing from ${got.label} (extractor broken?)`);
        continue;
      }
      const want = declared[label];
      for (const [name, file] of got.names) {
        if (!want.has(name)) errors.push(`${label} ${table}: ${name} is public in ${file} but not declared in ${docName}`);
      }
      for (const name of want.keys()) {
        if (!got.names.has(name)) errors.push(`${label} ${table}: ${name} is declared but not found in ${got.label}`);
      }
      total += want.size;
    }
  }
  // Python aio 미러 — 표는 sync 한 열이다. aio 공개 집합 == sync 공개 집합(close → aclose).
  const sync = extract("python", OPS);
  const aio = pyAio();
  if (aio.raw === 0) {
    errors.push(`Python aio: extracted nothing from ${PY_AIO} (extractor broken?)`);
  } else {
    const mirror = new Set([...sync.names.keys()].map((n) => (n === "close" ? "aclose" : n)));
    for (const n of aio.names.keys()) {
      if (!mirror.has(n)) errors.push(`Python aio: ${n} is public in ${PY_AIO} but has no sync AuthClient counterpart (close→aclose)`);
    }
    for (const n of mirror) {
      if (!aio.names.has(n)) errors.push(`Python aio: ${n} is public in the sync AuthClient (close→aclose) but not found in ${PY_AIO}`);
    }
  }
  if (errors.length) {
    for (const e of errors) console.error(`auth-surface: ${e}`);
    return 1;
  }
  console.log(`auth-surface: OK (${total} names across ${COLUMNS.length} languages)`);
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) process.exit(main());
