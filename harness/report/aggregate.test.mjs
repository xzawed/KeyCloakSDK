// aggregate.mjs 판정 자가테스트 — k6 요약(<lang>.json)을 읽어 기능 게이트(checks rate === 1)를 내는 판정기다.
//
// ⚠️ aggregate.mjs 는 자기 옆의 파일을 읽고 쓴다(import.meta.url 기준). 그래서 사례마다 새 임시 디렉터리에
// 복사해 돌린다 — 저장소의 harness/report/ 에 픽스처나 RESULTS.md 를 남기지 않는다.
import { spawnSync } from "node:child_process";
import { copyFileSync, mkdtempSync, readFileSync, rmSync, writeFileSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const MOD = fileURLToPath(new URL("./aggregate.mjs", import.meta.url));
let pass = 0, fail = 0;
const ok = (cond, msg) => { if (cond) pass++; else { fail++; console.error(`FAIL ${msg}`); } };

const summary = (rate) => JSON.stringify({
  metrics: {
    checks: { values: { rate } },
    validate_duration: { values: { "p(95)": 12.5 } },
    admin_crud_duration: { values: { "p(95)": 40.1 } },
    http_reqs: { values: { rate: 100 } },
    http_req_failed: { values: { rate: 0 } },
  },
});

const dirs = [];
// files: { lang: 내용 문자열 | undefined(파일 없음) }
function run(langs, files) {
  const dir = mkdtempSync(join(tmpdir(), "kcsdk-aggregate-"));
  dirs.push(dir);
  copyFileSync(MOD, join(dir, "aggregate.mjs"));
  for (const [lang, text] of Object.entries(files)) if (text !== undefined) writeFileSync(join(dir, `${lang}.json`), text);
  const r = spawnSync(process.execPath, [join(dir, "aggregate.mjs"), ...langs], { encoding: "utf8" });
  const md = existsSync(join(dir, "RESULTS.md")) ? readFileSync(join(dir, "RESULTS.md"), "utf8") : "";
  return { code: r.status, md, stderr: r.stderr, wrote: existsSync(join(dir, "RESULTS.md")) };
}
// 게이트 표의 한 줄(`| <lang> | <율> | <게이트> |`)을 뽑는다 — 성능 표 줄과 섞이지 않게 세 칸만 본다.
const gateRow = (md, lang) => md.split("\n").find((l) => new RegExp(`^\\| ${lang} \\| [^|]+ \\| [^|]+ \\|$`).test(l)) || "";

try {
  // 전부 1 → 통과.
  {
    const r = run(["go", "node"], { go: summary(1), node: summary(1) });
    ok(r.code === 0, `전부 rate 1 인데 exit ${r.code} (기대 0)`);
    ok(gateRow(r.md, "go") === "| go | 100% | ✅ |", `go 게이트 줄: [${gateRow(r.md, "go")}]`);
    ok(gateRow(r.md, "node") === "| node | 100% | ✅ |", `node 게이트 줄: [${gateRow(r.md, "node")}]`);
  }
  // 하나라도 1 미만 → 실패, 그 언어만 ❌.
  {
    const r = run(["go", "node"], { go: summary(1), node: summary(0.99) });
    ok(r.code === 1, `node rate 0.99 인데 exit ${r.code} (기대 1)`);
    ok(gateRow(r.md, "go") === "| go | 100% | ✅ |", `0.99 사례의 go 게이트 줄: [${gateRow(r.md, "go")}]`);
    ok(gateRow(r.md, "node") === "| node | 99% | ❌ |", `0.99 사례의 node 게이트 줄: [${gateRow(r.md, "node")}]`);
  }
  // 1 에 아주 가까운 비율도 실패다 — 문턱은 「전부」다(`>= 0.999` 완화가 살아남았다 · PM 실측).
  {
    const r = run(["go", "node"], { go: summary(1), node: summary(0.9999) });
    ok(r.code === 1, `node rate 0.9999 인데 exit ${r.code} (기대 1)`);
    ok(gateRow(r.md, "node") === "| node | 100% | ❌ |", `0.9999 사례의 node 게이트 줄: [${gateRow(r.md, "node")}]`);
  }
  // 검사 10 억 건 중 하나만 떨어져도 실패다(`> 0.9999` 완화가 살아남았다). 표의 율은 반올림돼 100% 로 보이므로 게이트 칸을 본다.
  {
    const r = run(["go", "node"], { go: summary(1), node: summary(1 - 1e-9) });
    ok(r.code === 1, `node rate 1-1e-9 인데 exit ${r.code} (기대 1)`);
    ok(gateRow(r.md, "node") === "| node | 100% | ❌ |", `1-1e-9 사례의 node 게이트 줄: [${gateRow(r.md, "node")}]`);
  }
  // 요약 파일 없음 → 실패(결과 없는 언어를 통과로 세지 않는다).
  {
    const r = run(["go", "rust"], { go: summary(1), rust: undefined });
    ok(r.code === 1, `rust 요약 없음인데 exit ${r.code} (기대 1)`);
    ok(gateRow(r.md, "rust") === "| rust | MISSING | ❌ |", `없음 사례의 rust 게이트 줄: [${gateRow(r.md, "rust")}]`);
    ok(gateRow(r.md, "go") === "| go | 100% | ✅ |", `없음 사례의 go 게이트 줄: [${gateRow(r.md, "go")}]`);
  }
  // 깨진 JSON → 실패.
  {
    const r = run(["go", "php"], { go: summary(1), php: "{ not json" });
    ok(r.code === 1, `php 요약이 깨진 JSON 인데 exit ${r.code} (기대 1)`);
    ok(gateRow(r.md, "php") === "| php | MISSING | ❌ |", `깨진 JSON 사례의 php 게이트 줄: [${gateRow(r.md, "php")}]`);
  }
  // checks 지표 없음 → 실패(k6 가 검사를 하나도 안 돌린 요약).
  {
    const noChecks = JSON.stringify({ metrics: { http_reqs: { values: { rate: 100 } } } });
    const r = run(["go", "ruby"], { go: summary(1), ruby: noChecks });
    ok(r.code === 1, `ruby 요약에 checks 가 없는데 exit ${r.code} (기대 1)`);
    ok(gateRow(r.md, "ruby") === "| ruby | MISSING | ❌ |", `checks 없음 사례의 ruby 게이트 줄: [${gateRow(r.md, "ruby")}]`);
  }
  // 언어 인자 없음 → 사용 오류(exit 2). 행이 0 개인 표는 「전부 통과」와 구분되지 않는다.
  {
    const r = run([], {});
    ok(r.code === 2, `언어 인자 없이 exit ${r.code} (기대 2) — 아무것도 안 보고 통과했다`);
    ok(r.stderr.trim() !== "", "언어 인자 없음인데 stderr 에 이유가 없다");
    ok(!r.wrote, "언어 인자 없음인데 RESULTS.md 를 썼다");
  }
} catch (e) {
  fail++; console.error(`FAIL 테스트 자체가 죽었다: ${e?.stack || e}`);
} finally {
  for (const d of dirs) rmSync(d, { recursive: true, force: true });
}
console.log(`aggregate.test: ${pass} passed, ${fail} failed`);
process.exit(fail > 0 ? 1 : 0);
