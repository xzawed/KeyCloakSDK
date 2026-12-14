#!/usr/bin/env node
// Admin capability matrix의 U(update) 열을 아홉 언어 소스와 대조한다.
//
// 표는 9언어 × 5리소스 × C/G/L/U/D = 225셀이지만 이 가드는 U 45셀만 본다.
// C/G/L 이름은 언어마다 갈린다(PHP import/all, Ruby list, Java findByClientId/search).
// U는 update / Update / UpdateAsync / update_<resource> 로 수렴한다.
//
// ⚠️ **L열로 넓히는 것은 이미 기각됐다** — 되살릴 조건이 오기 전에 다시 만들지 않는다.
// 판정과 되살릴 조건: docs/governance/rejected.md (기각 레지스트리).
// 요지: 6개 PR·L셀 9개가 뒤집히는 동안 실제 드리프트 0건이었고, 225셀이 전부 ✅가 된 지금
// 남는 실패 모드는 removal뿐인데 그건 단위·E2E가 같은 커밋에서 먼저 깬다.
// 되살릴 조건은 **10번째 언어 행이 추가될 때**(손으로 25셀을 쓰는 그 순간).
//
// 기대값을 여기에 적지 않는다 — 표의 셀과 소스 선언을 같은 자리에서 읽어 비교한다.
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";

const PRESENT = "\u2705";
const ABSENT = "\u2014";
const ZWSP = "\u200B";

const RESOURCES = ["users", "clients", "realms", "roles", "groups"];
const LANGS = {
  Ruby: "ruby",
  Java: "java",
  Kotlin: "kotlin",
  Python: "python",
  Node: "node",
  Go: "go",
  ".NET": "dotnet",
  PHP: "php",
  Rust: "rust",
};

const PASCAL = {
  users: "Users",
  clients: "Clients",
  realms: "Realms",
  roles: "Roles",
  groups: "Groups",
};
const SINGULAR = {
  users: "user",
  clients: "client",
  realms: "realm",
  roles: "role",
  groups: "group",
};

let rootArg = null;
let docArg = null;
let printSources = false;
for (const arg of process.argv.slice(2)) {
  if (arg.startsWith("--doc=")) {
    docArg = arg.slice("--doc=".length);
  } else if (arg === "--print-sources") {
    printSources = true;
  } else if (arg === "--langs") {
    // 이 가드가 대조하는 언어 집합(`covered <언어>`). scripts/test/test-lang-universe.sh 가 트리의 언어 집합과 분할로
    // 대조한다 — 열 번째 언어가 이 표를 조용히 건너뛰지 못하게(등록부 symmetry-guards-cover-a-subset).
    for (const id of Object.values(LANGS)) console.log(`covered ${id}`);
    process.exit(0);
  } else if (!arg.startsWith("--") && rootArg === null) {
    rootArg = arg;
  }
}

const ROOT = resolve(rootArg ?? ".");
const DOC = resolve(docArg ?? join(ROOT, "docs/reference/admin-capability.md"));

function fail(msg) {
  console.error(`admin-capability: ${msg}`);
  process.exit(1);
}

function read(p) {
  try {
    return readFileSync(p, "utf8");
  } catch (e) {
    fail(`cannot read ${p}: ${e.message}`);
  }
}

function parseMarks(cell, where) {
  const marks = [...cell.replaceAll(ZWSP, "").trim()].filter(
    (ch) => ch === PRESENT || ch === ABSENT,
  );
  if (marks.length !== 5) {
    fail(`${where}: cell is not 5 C/G/L/U/D marks: ${JSON.stringify(cell)}`);
  }
  return {
    C: marks[0] === PRESENT,
    G: marks[1] === PRESENT,
    L: marks[2] === PRESENT,
    U: marks[3] === PRESENT,
    D: marks[4] === PRESENT,
  };
}

function parseTable(text) {
  const heading = text.indexOf("## Admin capability matrix");
  if (heading < 0) fail(`${DOC}: no "## Admin capability matrix" heading`);
  const direct = text.indexOf("### Direct coverage", heading);
  if (direct < 0) fail(`${DOC}: no "### Direct coverage" under the matrix`);
  const end = text.indexOf("C=create G=get L=list/find U=update D=delete", direct);
  if (end < 0) fail(`${DOC}: no C/G/L/U/D legend after the table`);
  const block = text.slice(direct, end);

  const rows = {};
  for (const line of block.split(/\r?\n/)) {
    const m = line.match(/^\| \*\*([^*]+)\*\*[^|]*\|(.*)\|$/);
    if (!m) continue;
    const label = m[1].trim();
    const lang = LANGS[label];
    if (!lang) fail(`${DOC}: unknown language row ${JSON.stringify(label)}`);
    const cells = m[2].split("|").map((c) => c.trim());
    if (cells.length !== 5) {
      fail(`${DOC}: ${label} row has ${cells.length} resource cells, want 5`);
    }
    rows[lang] = {};
    for (let i = 0; i < 5; i++) {
      rows[lang][RESOURCES[i]] = parseMarks(cells[i], `${label} ${RESOURCES[i]}`);
    }
  }

  const missing = Object.values(LANGS).filter((id) => !rows[id]);
  if (missing.length) fail(`${DOC}: missing language rows: ${missing.join(", ")}`);
  const seen = Object.keys(rows).length;
  if (seen !== 9) fail(`${DOC}: expected 9 language rows, got ${seen}`);
  return rows;
}

function hasDecl({ file, re, where }) {
  if (!existsSync(file)) fail(`${where}: source file missing: ${file}`);
  return re.test(read(file));
}

// (lang, resource) → 이 셀의 U를 판정하는 프로브들.
//
// 경로를 여기 한 자리에만 둔다 — 자가테스트(`--print-sources`)가 같은 목록을 읽어
// 임시 트리를 만들므로, 테스트가 경로를 손으로 다시 적는 2차 정의 자리가 생기지 않는다.
// python만 프로브가 둘이다(sync + aio 미러는 표에서 한 행이라 갈리면 안 된다).
// ⚠️ **모든 프로브는 줄 머리(공백 뒤)의 선언에 닻을 내린다**(`^\s*` + `m`). 닻이 없으면 주석 속 선언 · 호출의 글자를
// 선언으로 센다 — 실측(2026-11-17): 일곱 언어가 주석으로 바꾼 선언을 「있음」으로 셌고, node 는 `async` 가 선택이라
// `raw().users.update(` 한 줄로도 통과했다(자가테스트의 「선언 줄을 주석으로」 칸).
// 못 가르는 것: 블록 주석 · 문자열 안에 맨 선언 줄만 있는 경우 — 파서가 아니라 줄 머리 닻이다(Grok 레그).
function updateProbes(lang, resource) {
  const P = PASCAL[resource];
  const s = SINGULAR[resource];
  const at = (rel, re, where) => ({ file: join(ROOT, rel), re, where });
  switch (lang) {
    case "php":
      return [
        at(`php/src/Admin/${P}Resource.php`, /^\s*public function update\s*\(/m, `php ${resource}`),
      ];
    case "go":
      return [
        at(
          `go/admin_${resource}.go`,
          new RegExp(`^func \\([^)]*\\*${P}Resource\\) Update\\s*\\(`, "m"),
          `go ${resource}`,
        ),
      ];
    case "rust":
      return [
        at(
          "rust/src/admin.rs",
          new RegExp(`^\\s*pub async fn update_${s}\\s*\\(`, "m"),
          `rust ${resource}`,
        ),
      ];
    case "java":
      return [
        at(
          `java/keycloak-sdk-admin/src/main/java/io/github/xzawed/keycloak/admin/${P}Resource.java`,
          /^\s*public\s+\S+\s+update\s*\(/m,
          `java ${resource}`,
        ),
      ];
    case "kotlin":
      return [
        at(
          `kotlin/src/main/kotlin/io/github/xzawed/keycloak/admin/${P}.kt`,
          /^\s*public suspend fun update\s*\(/m,
          `kotlin ${resource}`,
        ),
      ];
    case "node":
      return [at(`node/src/admin/${resource}.ts`, /^\s*async update\s*\(/m, `node ${resource}`)];
    case "python":
      return [
        at(
          `python/src/keycloak_sdk/admin/${resource}.py`,
          /^\s+def update\s*\(/m,
          `python ${resource}`,
        ),
        at(
          `python/src/keycloak_sdk/aio/admin/${resource}.py`,
          /^\s+(?:async\s+)?def update\s*\(/m,
          `python aio ${resource}`,
        ),
      ];
    case "dotnet":
      return [
        at(
          `dotnet/src/Xzawed.Keycloak.Sdk/Admin/${P}Resource.cs`,
          /^\s*public\s+(?:async\s+)?Task(?:<[^>]+>)?\s+UpdateAsync\s*\(/m,
          `dotnet ${resource}`,
        ),
      ];
    case "ruby":
      return [at(`ruby/lib/keycloak_sdk/admin/${resource}.rb`, /^\s+def update\b/m, `ruby ${resource}`)];
    default:
      return fail(`no extractor for ${lang}`);
  }
}

function sourceHasUpdate(lang, resource) {
  const results = updateProbes(lang, resource).map(hasDecl);
  if (results.some((r) => r !== results[0])) {
    fail(`${lang} ${resource}: 미러 소스가 갈렸다(${results.join(", ")}) — 표는 한 행이다`);
  }
  return results[0];
}

// ── 범위 선언(Scope) — 문서가 「파사드 밖」이라 적은 패밀리를 어느 언어 파사드도 감싸지 않는다 ──────────────
// 표는 다섯 패밀리만 적고, 나머지는 `raw` 로 간다고 문서의 Scope 절이 선언한다. 한 언어가 새 패밀리(예: identity
// providers)를 파사드에 감싸면 그 선언이 거짓이 되므로 여기서 빨갛게 만든다(등록부 admin-family-scope-undeclared).
// 목록은 문서의 `<!-- admin-scope:out-of-facade -->` … `<!-- /admin-scope -->` 사이 한 덩어리를 ` · ` 로 나눠 읽는다 —
// 기대값을 여기 적지 않는다. 항목 `shared signals (SSF)` 는 두 구(본 구 · 괄호 속 별칭)를 다 본다.
// 마커가 없거나 둘 이상이거나 목록이 비면 실패다(조용한 통과 = 공허).
//
// 어디를 보는가: U 프로브가 가리키는 파일들의 **디렉터리**(파일 하나가 아니라 — 새 패밀리는 새 파일로 오기 쉽다).
// go · rust 는 그 디렉터리가 패키지 전체라 `admin` 으로 시작하는 것만 본다 — go 는 `admin*` 파일(`_test.go` 제외),
// rust 는 `rust/src` 를 재귀로 돌며 경로 조각 하나가 `admin` 으로 시작하는 `.rs`(미래의 `src/admin/<x>.rs` 포함).
// raw · 하위 라이브러리 코드는 보지 않는다. 무엇을 「감쌌다」로 세는가: 구에서 파생한 꼴 — camelCase · snake_case(Rust
// 평평한 `list_identity_providers` 의 꼬리 포함) · PascalCase · 여러 낱말이면 케밥 경로 조각(`/identity-provider/…` —
// Ruby · .NET · Rust · PHP 는 Admin REST 경로를 문자열로 조립한다) · 괄호 속 약어면 대문자 꼴(`GetSSF` · `list_SSF`),
// 마지막 낱말은 단수형도 — 가 주석이 아닌 줄에 나오거나 파일 이름이 그 꼴일 때.
// ⚠️ 못 가르는 것: 문자열 · 블록 주석 · 독스트링 속 한 낱말 패밀리(`components` 등)도 센다 — 과잉 지목 쪽으로 틀린다.
// ⚠️ 한 낱말 패밀리의 Pascal 꼴은 앞에 대문자가 오면 세지 않는다(`encodeURIComponent` 를 거르려고) — `HTTPComponent` 는 놓친다.
// ⚠️ go 는 단일 패키지라 `admin*` 이 아닌 파일(예: `idp.go`)에 감싼 패밀리는 못 본다 — 넓히면 한 낱말 패밀리가 패키지 전역에서 과잉 지목된다.
const SCOPE_OPEN = "<!-- admin-scope:out-of-facade -->";
const SCOPE_CLOSE = "<!-- /admin-scope -->";

function parseOutOfScope(text) {
  const count = (s) => text.split(s).length - 1;
  if (count(SCOPE_OPEN) !== 1 || count(SCOPE_CLOSE) !== 1) {
    fail(
      `${DOC}: want exactly one ${SCOPE_OPEN} and one ${SCOPE_CLOSE} (got ${count(SCOPE_OPEN)}/${count(SCOPE_CLOSE)}) — the out-of-scope family list is the Scope declaration`,
    );
  }
  const a = text.indexOf(SCOPE_OPEN) + SCOPE_OPEN.length;
  const b = text.indexOf(SCOPE_CLOSE);
  if (b < a) fail(`${DOC}: ${SCOPE_CLOSE} comes before ${SCOPE_OPEN}`);
  const items = text
    .slice(a, b)
    .split(/\s+·\s+|\r?\n/)
    .map((s) => s.trim())
    .filter(Boolean);
  if (items.length === 0) fail(`${DOC}: out-of-scope family list between the admin-scope markers is empty`);
  return items.map((item) => {
    const m = item.match(/^([a-zA-Z ]+?)(?:\s*\(([a-zA-Z ]+)\))?$/);
    if (!m) fail(`${DOC}: out-of-scope item ${JSON.stringify(item)} is not "words" or "words (alias)"`);
    return { item, phrases: [m[1], m[2]].filter(Boolean).map((p) => p.trim().split(/\s+/)) };
  });
}

function singular(w) {
  if (w.endsWith("ies")) return `${w.slice(0, -3)}y`;
  if (w.endsWith("s") && !w.endsWith("ss")) return w.slice(0, -1);
  return w;
}

// 한 구(문서 글자 그대로의 낱말들) → 꼴들. 앞뒤 경계: 소문자 시작 꼴(camel · snake · kebab)은 영숫자가 앞에 오면 안 된다
// (`_` 는 된다 — Rust `list_identity_providers`). Pascal 꼴은 여러 낱말이면 앞을 묻지 않고(`HTTPIdentityProvider` ·
// `getIdentityProviders`), 한 낱말이면 대문자가 앞에 오면 안 된다(`encodeURIComponent` 를 거른다). 약어(`SSF`)의 대문자 꼴도
// 같은 규칙이다(`GetSSF` · `list_SSF` · `SSFClient`). 뒤로는 소문자 · 숫자가 오면 안 된다(`IdentityProviderResource` 는 잡는다).
function familyRegexes(words) {
  const isAcronym = (w) => /^[A-Z][A-Z0-9]+$/.test(w);
  const cap = (w) => w[0].toUpperCase() + w.slice(1);
  const lw = words.map((w) => w.toLowerCase());
  const multi = lw.length > 1;
  const pascalBefore = multi ? "" : "(?<![A-Z])";
  const lowerBefore = "(?<![A-Za-z0-9])";
  const after = "(?![a-z0-9])";
  const res = [];
  for (const ws of [lw, [...lw.slice(0, -1), singular(lw.at(-1))]]) {
    const camel = ws[0] + ws.slice(1).map(cap).join("");
    const lower = new Set([camel, ws.join("_")]);
    if (multi) lower.add(ws.join("-"));
    for (const f of lower) res.push(new RegExp(`${lowerBefore}${f}${after}`));
    res.push(new RegExp(`${pascalBefore}${ws.map(cap).join("")}${after}`));
  }
  if (words.some(isAcronym)) {
    const upper = words.map((w) => (isAcronym(w) ? w : cap(w.toLowerCase()))).join("");
    res.push(new RegExp(`${pascalBefore}${upper}${after}`));
  }
  return res;
}

function facadeFiles(lang) {
  const dirs = new Map(); // dir → 파일 이름 조건
  for (const resource of RESOURCES) {
    for (const { file } of updateProbes(lang, resource)) {
      const base = file.split(/[\\/]/).pop();
      const ext = base.slice(base.lastIndexOf("."));
      const prefix = base.startsWith("admin") ? "admin" : "";
      dirs.set(dirname(file), (n) => n.endsWith(ext) && n.startsWith(prefix) && !n.endsWith("_test.go"));
    }
  }
  const out = [];
  for (const [dir, ok] of dirs) {
    if (!existsSync(dir)) fail(`${lang}: facade directory missing: ${dir}`);
    if (lang === "rust") {
      // 하위 모듈(`src/admin/<x>.rs`)도 본다 — 경로 조각 하나가 `admin` 으로 시작하는 `.rs` 전부.
      const walkRs = (d) =>
        readdirSync(d, { withFileTypes: true })
          .sort((x, y) => (x.name < y.name ? -1 : 1))
          .flatMap((e) => (e.isDirectory() ? walkRs(join(d, e.name)) : [join(d, e.name)]));
      for (const f of walkRs(dir)) {
        const segs = relative(dir, f).split(/[\\/]/);
        if (f.endsWith(".rs") && segs.some((s) => s.startsWith("admin"))) out.push(f);
      }
      continue;
    }
    for (const n of readdirSync(dir).sort()) if (ok(n)) out.push(join(dir, n));
  }
  if (out.length === 0) fail(`${lang}: no facade source files found`);
  return out;
}

const COMMENT_LINE = /^\s*(?:\/\/|\/\*|\*|#(?!\[))/;

function scopeViolations(families) {
  const hits = [];
  let files = 0;
  for (const id of Object.values(LANGS)) {
    for (const file of facadeFiles(id)) {
      files += 1;
      const rel = relative(ROOT, file).split("\\").join("/");
      const stem = rel.split("/").pop().replace(/\.[^.]+$/, "");
      const lines = read(file).split(/\r?\n/);
      for (const { item, phrases } of families) {
        const res = phrases.flatMap(familyRegexes);
        if (res.some((re) => re.test(stem))) hits.push(`${rel}: file name wraps out-of-scope family "${item}"`);
        lines.forEach((line, i) => {
          if (COMMENT_LINE.test(line)) return;
          if (res.some((re) => re.test(line))) {
            hits.push(`${rel}:${i + 1}: wraps out-of-scope family "${item}": ${line.trim().slice(0, 100)}`);
          }
        });
      }
    }
  }
  return { hits, files };
}

// --print-sources: 이 가드가 읽는 소스 파일 경로를 ROOT 상대로 한 줄씩 낸다.
// 자가테스트가 소스측 변이(선언 삭제)를 표현하려면 임시 트리를 만들어야 하는데,
// 그 목록을 손으로 적으면 2차 정의 자리가 된다. 여기서 파생시킨다.
if (printSources) {
  const rels = new Set();
  for (const id of Object.values(LANGS)) {
    for (const resource of RESOURCES) {
      for (const { file } of updateProbes(id, resource)) {
        rels.add(relative(ROOT, file).split("\\").join("/"));
      }
    }
  }
  for (const r of [...rels].sort()) console.log(r);
  process.exit(0);
}

const docText = read(DOC);
const table = parseTable(docText);
const outOfScope = parseOutOfScope(docText);
const errors = [];
let checked = 0;
for (const [label, id] of Object.entries(LANGS)) {
  for (const resource of RESOURCES) {
    const claimed = table[id][resource].U;
    const actual = sourceHasUpdate(id, resource);
    checked += 1;
    if (claimed !== actual) {
      errors.push(
        `${label} ${resource}.U: table=${claimed ? "present" : "absent"} source=${actual ? "present" : "absent"}`,
      );
    }
  }
}

if (checked !== 45) fail(`internal: checked ${checked} cells, want 45`);
if (errors.length) {
  console.error(`admin-capability: U-column drift (${errors.length}):`);
  for (const e of errors) console.error(`  ${e}`);
  process.exit(1);
}
console.log(`admin-capability: checked 45 U-cells, 0 drift`);

const scope = scopeViolations(outOfScope);
if (scope.hits.length) {
  console.error(
    `admin-capability: Scope drift — a facade wraps a family the doc lists as out of scope (${scope.hits.length}). ` +
      `Move the family into the table or unwrap it:`,
  );
  for (const h of scope.hits) console.error(`  ${h}`);
  process.exit(1);
}
console.log(
  `admin-capability: scope — ${outOfScope.length} out-of-facade families × ${scope.files} facade files, 0 wrapped`,
);
