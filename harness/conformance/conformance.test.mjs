// conformance.mjs 판정 자가테스트 — 가짜 앱 + 가짜 Keycloak 토큰 엔드포인트를 띄우고 **진짜** conformance.mjs 를 자식으로 돌린다.
//
// ⚠️ 왜 필요한가: conformance.mjs 는 Docker 하네스 안에서만 돌아서, 판정식을 느슨하게 바꿔도
// (`r.status === 409` → `r.status >= 200`) 어떤 자가테스트도 빨개지지 않았다(실측).
// 그래서 검사 이름마다 「그 검사만 잡아야 하는 일탈」을 가짜가 내고, 그 검사 하나만 떨어지는지 본다.
//
// ⚠️ 자식은 반드시 비동기 spawn 이다 — spawnSync 는 이 프로세스의 이벤트 루프를 막아 가짜 서버가 응답하지 못한다.
import { createServer } from "node:http";
import { spawn } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { createHash, randomBytes, randomUUID } from "node:crypto";

const MOD = fileURLToPath(new URL("./conformance.mjs", import.meta.url));
const SRC = readFileSync(MOD, "utf8");
// 검사 수는 소스의 `rec("` 호출 자리에서 센다 — 검사를 하나 늘리고 가짜에 경로를 안 만들면 여기서 어긋난다.
const REC_SITES = (SRC.match(/rec\("/g) || []).length;
const NAMES_IN_SRC = [...new Set([...SRC.matchAll(/rec\("([^"]+)"/g)].map((m) => m[1]))];
const LANG = "fake";
const U = "alice", P = "alice-password";
const KC_TOKEN_PATH = "/realms/it-realm/protocol/openid-connect/token";

let pass = 0, fail = 0;
const ok = (cond, msg) => { if (cond) pass++; else { fail++; console.error(`FAIL ${msg}`); } };

// ── 가짜 앱 + 가짜 KC ────────────────────────────────────────────────────────
// brk = 지금 켠 일탈 하나(null = 계약 준수). 상태는 실행마다 비운다.
//
// ⚠️ 일탈은 「그 판정식을 그럴듯하게 완화한 꼴이면 통과할 응답」으로 고른다. 정반대 값(active:false · 빈 목록)만
// 두면 `=== true` → `!== false`, `some(일치)` → `length > 0` 같은 완화가 살아남는다(실측 — 약화 73종 중 40종이 SILENT 였다).
//   · 정확한 상태코드 → 같은 부류의 다른 코드(`.status` · 403/400/410): 「범위」나 「코드 무시」로 완화하면 통과한다
//   · `=== 값` → 참 같은 다른 값(문자열 "true" · null · 누락 · 접미 붙은 이름)
//   · `> 0` → 0 과 음수 · `!!id` → null 과 ""
let brk = null;
let st;
const reset = () => { st = { users: new Map(), clients: new Map(), groups: new Map(), roles: new Map(), gone: new Map(), session: false }; };
let ORIGIN = "";
const is = (f) => brk === f;
// `<접두>.status` 일탈 — 정상 코드 대신 같은 2xx 부류의 다른 코드를 낸다.
const code = (prefix, normal, alt) => (is(`${prefix}.status`) ? alt : normal);
const exp = (prefix) => (is(`${prefix}.zero`) ? 0 : is(`${prefix}.neg`) ? -1 : 300);

// 사용자·클라이언트·그룹은 같은 모양(내부 id 발급 → id 로 조회·삭제)이라 한 함수로 다룬다.
const KINDS = { users: { key: "username", p: "user" }, clients: { key: "clientId", p: "client" }, groups: { key: "name", p: "group" } };

function handle(method, url, body) {
  const path = url.pathname;
  if (method === "GET" && path === "/healthz") return [code("healthz", 200, 201), { status: is("healthz.down") ? "down" : "ok" }];
  if (method === "POST" && path === "/token") return [code("token", 200, 201), { expiresIn: exp("token") }];
  if (method === "POST" && path === KC_TOKEN_PATH) {
    // 자격을 실제로 본다 — conformance 가 보내는 client_credentials 폼이 바뀌면 여기서 드러난다.
    const f = new URLSearchParams(body);
    const good = f.get("grant_type") === "client_credentials" && f.get("client_id") === "it-client" && f.get("client_secret") === "it-secret";
    if (!good || is("obtain.none")) return [401, { error: "invalid_client" }];
    const tok = is("obtain.empty") ? "" : is("obtain.null") ? null : "fake.access.token";
    return [200, { access_token: tok, token_type: "Bearer", expires_in: 300 }];
  }
  const j = (() => { try { return body ? JSON.parse(body) : {}; } catch { return {}; } })();
  if (method === "POST" && path === "/validate") {
    // ⚠️ 쓰레기 토큰만 거부하고 나머지는 받는다 — 토큰 취득 일탈이 validate·introspect 까지 번지지 않게(일탈은 그 검사에만 국소).
    if (j.token === "not.a.jwt" && !is("garbage.200")) {
      return [is("garbage.500") ? 500 : is("garbage.403") ? 403 : 401, { error: "invalid token" }];
    }
    const claims = { issuer: `${ORIGIN}/realms/it-realm`, audience: ["account"], subject: "sa" };
    if (is("validate.noaud")) claims.audience = [];
    if (is("validate.audstring")) claims.audience = "account";
    if (is("validate.noissuer")) delete claims.issuer;
    if (is("validate.emptyissuer")) claims.issuer = "";
    return [code("validate", 200, 201), claims];
  }
  if (method === "POST" && path === "/introspect") {
    const b = { active: true };
    if (is("introspect.inactive")) b.active = false;
    if (is("introspect.string")) b.active = "true";
    if (is("introspect.null")) b.active = null;
    if (is("introspect.missing")) delete b.active;
    return [code("introspect", 200, 201), b];
  }
  if (method === "GET" && path === "/authz-url") {
    const asked = url.searchParams.get("redirect_uri");
    const verifier = randomBytes(32).toString("base64url");
    const state = randomBytes(8).toString("hex");
    const q = new URLSearchParams({
      response_type: "code", client_id: "it-client",
      redirect_uri: is("authz.fallback") ? "http://x/cb" : asked,
      scope: "openid", state, nonce: randomBytes(8).toString("hex"),
      code_challenge: createHash("sha256").update(verifier).digest("base64url"), code_challenge_method: "S256",
    });
    return [200, { url: `${ORIGIN}/realms/it-realm/protocol/openid-connect/auth?${q}`, state }];
  }
  if (method === "POST" && path === "/token/password") {
    if (j.username !== U || j.password !== P) return [401, { error: "invalid_grant" }];
    st.session = true;
    const b = { expiresIn: exp("password"), hasRefresh: true };
    if (is("password.norefresh")) b.hasRefresh = false;
    if (is("password.refreshstring")) b.hasRefresh = "true";
    if (is("password.refreshmissing")) delete b.hasRefresh;
    return [code("password", 200, 201), b];
  }
  if (method === "POST" && path === "/refresh") {
    if (!st.session) return [400, { error: "no session" }];
    return [code("refresh", 200, 201), { expiresIn: exp("refresh") }];
  }
  if (method === "POST" && path === "/logout") { st.session = false; return [is("logout.200") ? 200 : 204, is("logout.200") ? {} : undefined]; }
  if (method === "POST" && path === "/admin/realms") {
    if (is("realms.201")) return [201, { realm: j.realm }];
    return [is("realms.500") ? 500 : is("realms.401") ? 401 : 403, { error: "forbidden" }];
  }

  // 역할은 이름이 곧 경로 키다.
  const role = path.match(/^\/admin\/roles(?:\/([^/]+))?$/);
  if (role) {
    const name = role[1] && decodeURIComponent(role[1]);
    if (method === "POST" && !name) {
      if (st.roles.has(j.name)) return [409, { error: "exists" }];
      st.roles.set(j.name, { name: j.name });
      return [is("role.create200") ? 200 : 201, { name: is("role.create.wrongname") ? `${j.name}-x` : j.name }];
    }
    if (method === "GET" && name) {
      const r = st.roles.get(name);
      if (!r) return [404, { error: "not found" }];
      const shown = is("role.get.wrong") ? "someone-else" : is("role.get.suffix") ? `${r.name}-x` : r.name;
      return [code("role.get", 200, 201), { name: shown }];
    }
    if (method === "DELETE" && name) {
      if (!st.roles.delete(name)) return [404, { error: "not found" }];
      return is("role.delete200") ? [200, {}] : [204, undefined];
    }
  }

  // ⚠️ 끝의 id 는 빈 문자열일 수 있다(`id: ""` 일탈이면 conformance 가 `/admin/users/` 로 부른다) — 그래서 `*` 와 undefined 비교.
  const m = path.match(/^\/admin\/(users|clients|groups)(?:\/([^/]*))?$/);
  if (m) {
    const { key, p } = KINDS[m[1]];
    const store = st[m[1]];
    const id = m[2] === undefined ? undefined : decodeURIComponent(m[2]);
    if (method === "POST" && id === undefined) {
      if ([...store.values()].some((x) => x[key] === j[key])) {
        // 중복 일탈은 「받은 척」만 한다 — 저장하지 않으므로 뒤 검사(조회·목록)는 원본 하나를 본다.
        if (is(`${p}.dup500`)) return [500, { error: "boom" }];
        if (is(`${p}.dup400`)) return [400, { error: "bad request" }];
        return is(`${p}.dup201`) ? [201, { id: randomUUID() }] : [409, { error: "exists" }];
      }
      // ⚠️ id 일탈(누락·null·"")에서 conformance 는 그 값을 문자열로 끼워 조회·삭제한다(`${undefined}` = "undefined",
      // `${null}` = "null", "" = 빈 꼬리) — 그 키로 저장해 일탈을 생성 응답 하나에 가둔다(안 그러면 조회·삭제까지
      // 함께 떨어져 무엇이 잡혔는지 가릴 수 없다).
      let nid = randomUUID(), shown = { id: nid };
      if (is(`${p}.noid`)) { nid = "undefined"; shown = {}; }
      if (is(`${p}.nullid`)) { nid = "null"; shown = { id: null }; }
      if (is(`${p}.emptyid`)) { nid = ""; shown = { id: "" }; }
      store.set(nid, { id: nid, ...j });
      return [is(`${p}.create200`) ? 200 : 201, shown];
    }
    if (method === "GET" && id === undefined) {
      const want = url.searchParams.get(key);
      const list = [...store.values()].filter((x) => want == null || String(x[key]).includes(want));
      if (is(`${p}.list.empty`)) return [200, []];
      // 비어 있지 않지만 그 사용자는 없다 — `length > 0` 완화가 통과한다.
      if (is(`${p}.list.others`)) return [200, [{ id: randomUUID(), [key]: "someone-else" }]];
      // 이름이 다른 키에 있다 — 「직렬화에 이름이 보이는가」 완화가 통과한다.
      if (is(`${p}.list.otherkey`)) return [200, list.map((x) => ({ id: x.id, name: x[key] }))];
      // 접미가 붙은 이름 — `includes` 완화가 통과한다.
      if (is(`${p}.list.nearmiss`)) return [200, list.map((x) => ({ ...x, [key]: `${x[key]}-x` }))];
      return [200, list];
    }
    if (method === "GET") {
      const x = store.get(id);
      if (x) {
        const shown = is(`${p}.get.wrong`) ? "someone-else" : is(`${p}.get.suffix`) ? `${x[key]}-x` : x[key];
        return [code(`${p}.get`, 200, 201), { ...x, [key]: shown }];
      }
      // 삭제 뒤 조회 일탈 — 지운 것을 여전히 200 으로, 또는 404 가 아닌 오류로 낸다.
      if (st.gone.has(id) && is(`${p}.getafterdelete200`)) return [200, st.gone.get(id)];
      if (st.gone.has(id) && is(`${p}.getafterdelete500`)) return [500, { error: "boom" }];
      if (st.gone.has(id) && is(`${p}.getafterdelete410`)) return [410, { error: "gone" }];
      return [404, { error: "not found" }];
    }
    if (method === "DELETE" && id !== undefined) {
      const x = store.get(id);
      if (!x) return [404, { error: "not found" }];
      store.delete(id); st.gone.set(id, x);
      return is(`${p}.delete200`) ? [200, {}] : [204, undefined];
    }
  }
  return [404, { error: `no route ${method} ${path}` }];
}

const server = createServer((req, res) => {
  let body = "";
  req.setEncoding("utf8");
  req.on("data", (c) => { body += c; });
  req.on("end", () => {
    let status, payload;
    try { [status, payload] = handle(req.method, new URL(req.url, ORIGIN), body); }
    catch (e) { status = 500; payload = { error: String(e) }; }
    if (payload === undefined) { res.writeHead(status); res.end(); return; }
    res.writeHead(status, { "content-type": "application/json" });
    res.end(JSON.stringify(payload));
  });
});

// ── 자식 실행 ──────────────────────────────────────────────────────────────
const TMP = mkdtempSync(join(tmpdir(), "kcsdk-conformance-"));
const OUT_FILE = join(TMP, `${LANG}.conformance.json`);

function runConformance({ base, kc, outDir = TMP }) {
  rmSync(OUT_FILE, { force: true }); // 이전 실행의 결과를 읽지 않게
  return new Promise((resolve) => {
    const env = { ...process.env, BASE: base, KC_URL: kc, LANG, CONFORMANCE_OUT_DIR: outDir, KC_USER: U, KC_PASS: P };
    const child = spawn(process.execPath, [MOD], { env, stdio: ["ignore", "pipe", "pipe"] });
    let out = "";
    child.stdout.on("data", (d) => { out += d; });
    child.stderr.on("data", (d) => { out += d; });
    const timer = setTimeout(() => child.kill(), 120_000);
    child.on("close", (code) => {
      clearTimeout(timer);
      const result = existsSync(OUT_FILE) ? JSON.parse(readFileSync(OUT_FILE, "utf8")) : null;
      resolve({ code, out, result });
    });
  });
}

// 검사 이름마다 최소 하나. 판정식이 여러 절이면 절마다, 그럴듯한 완화마다 그것을 통과할 일탈을 하나씩 둔다
// (위 가짜 머리 주석의 세 부류). 약화 변이 73종을 돌려 SILENT 가 0 이 될 때까지 넣었다.
const MODES = [
  ["healthz 200", "healthz.down", "healthz 가 status:down"],
  ["healthz 200", "healthz.status", "healthz 가 201"],
  ["token(client-creds)", "token.zero", "client-creds 토큰 expiresIn 0"],
  ["token(client-creds)", "token.neg", "client-creds 토큰 expiresIn -1"],
  ["token(client-creds)", "token.status", "client-creds 토큰이 201"],
  ["obtain access_token", "obtain.none", "KC 토큰 엔드포인트가 access_token 없이 401"],
  ["obtain access_token", "obtain.empty", "access_token 이 빈 문자열"],
  ["obtain access_token", "obtain.null", "access_token 이 null"],
  ["validate 200", "validate.noaud", "audience 가 빈 배열"],
  ["validate 200", "validate.audstring", "audience 가 배열이 아닌 문자열"],
  ["validate 200", "validate.noissuer", "issuer 없음"],
  ["validate 200", "validate.emptyissuer", "issuer 가 빈 문자열"],
  ["validate 200", "validate.status", "validate 가 201"],
  ["validate rejects garbage 401", "garbage.200", "쓰레기 토큰을 200 으로 받음"],
  ["validate rejects garbage 401", "garbage.500", "쓰레기 토큰에 500(거부가 아니라 크래시)"],
  ["validate rejects garbage 401", "garbage.403", "쓰레기 토큰에 403(401 이 아닌 4xx)"],
  ["introspect active", "introspect.inactive", "introspect active:false"],
  ["introspect active", "introspect.missing", "introspect 에 active 없음"],
  ["introspect active", "introspect.string", "introspect active:\"true\"(문자열)"],
  ["introspect active", "introspect.null", "introspect active:null"],
  ["introspect active", "introspect.status", "introspect 가 201"],
  ["authz-url S256", "authz.fallback", "요청한 redirect_uri 를 무시하고 폴백"],
  ["token/password", "password.norefresh", "hasRefresh false"],
  ["token/password", "password.refreshstring", "hasRefresh \"true\"(문자열)"],
  ["token/password", "password.refreshmissing", "hasRefresh 없음"],
  ["token/password", "password.zero", "password 토큰 expiresIn 0"],
  ["token/password", "password.neg", "password 토큰 expiresIn -1"],
  ["token/password", "password.status", "password 토큰이 201"],
  ["refresh", "refresh.zero", "refresh expiresIn 0"],
  ["refresh", "refresh.neg", "refresh expiresIn -1"],
  ["refresh", "refresh.status", "refresh 가 201"],
  ["logout 204", "logout.200", "logout 이 200"],
  ["user create 201", "user.noid", "201 인데 id 없음"],
  ["user create 201", "user.nullid", "201 인데 id:null"],
  ["user create 201", "user.emptyid", "201 인데 id:\"\""],
  ["user create 201", "user.create200", "생성이 200"],
  ["user duplicate 409", "user.dup201", "중복 username 을 201"],
  ["user duplicate 409", "user.dup500", "중복 username 에 500"],
  ["user duplicate 409", "user.dup400", "중복 username 에 400(409 가 아닌 4xx)"],
  ["user get 200", "user.get.wrong", "조회한 username 이 다름"],
  ["user get 200", "user.get.suffix", "조회한 username 에 접미가 붙음"],
  ["user get 200", "user.get.status", "조회가 201"],
  ["user list by username", "user.list.empty", "username 목록이 비었음"],
  ["user list by username", "user.list.others", "username 목록이 다른 사용자만 담음(비어 있지 않음)"],
  ["user list by username", "user.list.otherkey", "username 목록의 원소가 이름을 다른 키(name)에 담음"],
  ["user list by username", "user.list.nearmiss", "username 목록의 이름에 접미가 붙음"],
  ["user delete 204", "user.delete200", "삭제가 200"],
  ["user get-after-delete 404", "user.getafterdelete200", "삭제 뒤 조회가 200"],
  ["user get-after-delete 404", "user.getafterdelete500", "삭제 뒤 조회가 500"],
  ["user get-after-delete 404", "user.getafterdelete410", "삭제 뒤 조회가 410(404 가 아닌 4xx)"],
  ["client create 201", "client.noid", "201 인데 id 없음"],
  ["client create 201", "client.nullid", "201 인데 id:null"],
  ["client create 201", "client.emptyid", "201 인데 id:\"\""],
  ["client create 201", "client.create200", "생성이 200"],
  ["client get 200", "client.get.wrong", "조회한 clientId 가 다름"],
  ["client get 200", "client.get.suffix", "조회한 clientId 에 접미가 붙음"],
  ["client get 200", "client.get.status", "조회가 201"],
  ["client delete 204", "client.delete200", "삭제가 200"],
  ["role create 201", "role.create.wrongname", "생성 응답의 name 에 접미가 붙음"],
  ["role create 201", "role.create200", "생성이 200"],
  ["role get 200", "role.get.wrong", "조회한 name 이 다름"],
  ["role get 200", "role.get.suffix", "조회한 name 에 접미가 붙음"],
  ["role get 200", "role.get.status", "조회가 201"],
  ["role delete 204", "role.delete200", "삭제가 200"],
  ["group create 201", "group.noid", "201 인데 id 없음"],
  ["group create 201", "group.nullid", "201 인데 id:null"],
  ["group create 201", "group.emptyid", "201 인데 id:\"\""],
  ["group create 201", "group.create200", "생성이 200"],
  ["group get 200", "group.get.wrong", "조회한 name 이 다름"],
  ["group get 200", "group.get.suffix", "조회한 name 에 접미가 붙음"],
  ["group get 200", "group.get.status", "조회가 201"],
  ["group delete 204", "group.delete200", "삭제가 200"],
  ["realms create 403 (realm SA)", "realms.201", "realm 생성이 201"],
  ["realms create 403 (realm SA)", "realms.500", "realm 생성이 500(권한 거부가 아니라 크래시)"],
  ["realms create 403 (realm SA)", "realms.401", "realm 생성이 401(403 이 아닌 4xx)"],
];

async function main() {
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  ORIGIN = `http://127.0.0.1:${server.address().port}`;

  // 공허 방지 — 소스에서 검사를 못 세면 아래 전부가 0 건을 훑고 통과한다.
  ok(REC_SITES >= 20, `conformance.mjs 에서 rec(" 자리를 ${REC_SITES}개만 셌다 — 계수 정규식이 깨졌나`);
  ok(NAMES_IN_SRC.length === REC_SITES, `검사 이름 ${NAMES_IN_SRC.length}개 ≠ rec(" 자리 ${REC_SITES}개 — 이름이 겹치면 일탈 대조가 모호하다`);
  // 모든 검사 이름에 일탈 모드가 있어야 한다 — 표본이 아니라 전수.
  for (const n of NAMES_IN_SRC) ok(MODES.some(([c]) => c === n), `검사 "${n}" 을 겨누는 일탈 모드가 없다`);
  for (const [c] of MODES) ok(NAMES_IN_SRC.includes(c), `일탈 모드가 겨누는 "${c}" 가 conformance.mjs 에 없다`);

  // 준수 — 전부 통과, exit 0.
  reset(); brk = null;
  const good = await runConformance({ base: ORIGIN, kc: ORIGIN });
  ok(good.code === 0, `준수 모드 exit ${good.code} (기대 0)\n${good.out}`);
  ok(good.result !== null, "준수 모드가 결과 JSON 을 쓰지 않았다");
  if (good.result) {
    const r = good.result;
    ok(r.checks.length === REC_SITES, `준수 모드 검사 ${r.checks.length}개 ≠ rec(" 자리 ${REC_SITES}개`);
    for (const c of r.checks) ok(c.ok === true, `준수 모드에서 "${c.name}" 이 떨어졌다: ${c.detail}`);
    ok(r.lang === LANG && r.passed === REC_SITES && r.failed === 0, `준수 모드 요약이 틀렸다: lang=${r.lang} passed=${r.passed} failed=${r.failed}`);
  }
  ok(good.out.includes(`[conformance ${LANG}] ${REC_SITES}/${REC_SITES} passed`), `준수 모드 요약 줄이 없다: ${good.out}`);

  // 일탈 — 그 검사 하나만 떨어지고 exit 1.
  for (const [target, flag, what] of MODES) {
    reset(); brk = flag;
    const b = await runConformance({ base: ORIGIN, kc: ORIGIN });
    const tag = `[${flag}: ${what}]`;
    ok(b.code === 1, `${tag} exit ${b.code} (기대 1)`);
    if (!b.result) { ok(false, `${tag} 결과 JSON 이 없다\n${b.out}`); continue; }
    ok(b.result.checks.length === REC_SITES, `${tag} 검사 ${b.result.checks.length}개 ≠ ${REC_SITES}`);
    const hit = b.result.checks.find((c) => c.name === target);
    ok(hit && hit.ok === false, `${tag} "${target}" 이 일탈을 못 잡았다`);
    for (const c of b.result.checks) if (c.name !== target) ok(c.ok === true, `${tag} 겨누지 않은 "${c.name}" 까지 떨어졌다: ${c.detail}`);
    ok(b.result.passed === REC_SITES - 1 && b.result.failed === 1, `${tag} 요약 passed=${b.result.passed} failed=${b.result.failed}`);
  }

  // 앱·KC 다운 — 닫힌 포트. 어떤 검사도 통과하면 안 된다.
  const closed = createServer();
  await new Promise((r) => closed.listen(0, "127.0.0.1", r));
  const deadUrl = `http://127.0.0.1:${closed.address().port}`;
  await new Promise((r) => closed.close(r));
  reset(); brk = null;
  const down = await runConformance({ base: deadUrl, kc: deadUrl });
  ok(down.code === 1, `다운 모드 exit ${down.code} (기대 1)`);
  ok(down.result && down.result.checks.length === REC_SITES && down.result.checks.every((c) => c.ok === false),
    `다운 모드에서 통과한 검사가 있다: ${JSON.stringify(down.result?.checks.filter((c) => c.ok).map((c) => c.name))}`);

  // 결과를 못 쓰면 크래시(exit 2)다 — 조용히 0 으로 끝나면 하네스가 결과 없는 초록을 받는다.
  reset(); brk = null;
  const crash = await runConformance({ base: ORIGIN, kc: ORIGIN, outDir: join(TMP, "no-such-dir") });
  ok(crash.code === 2, `출력 디렉터리가 없을 때 exit ${crash.code} (기대 2)`);
}

try {
  await main();
} catch (e) {
  fail++; console.error(`FAIL 테스트 자체가 죽었다: ${e?.stack || e}`);
} finally {
  server.closeAllConnections?.();
  await new Promise((r) => server.close(r));
  rmSync(TMP, { recursive: true, force: true });
}
console.log(`conformance.test: ${pass} passed, ${fail} failed`);
process.exit(fail > 0 ? 1 : 0);
