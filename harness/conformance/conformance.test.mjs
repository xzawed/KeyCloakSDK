// conformance.mjs 판정 자가테스트 — 가짜 앱 + 가짜 Keycloak 토큰 엔드포인트를 띄우고 **진짜** conformance.mjs 를 자식으로 돌린다.
//
// ⚠️ 왜 필요한가: conformance.mjs 는 Docker 하네스 안에서만 돌아서, 판정식을 느슨하게 바꿔도
// (`r.status === 409` → `r.status >= 200`) 어떤 자가테스트도 빨개지지 않았다(실측).
// 그래서 검사 이름마다 「그 검사만 잡아야 하는 일탈」을 가짜가 내고, 그 검사 하나만 떨어지는지 본다.
//
// ⚠️ 자식은 반드시 비동기 spawn 이다 — spawnSync 는 이 프로세스의 이벤트 루프를 막아 가짜 서버가 응답하지 못한다.
import { createServer } from "node:http";
import { createServer as createNetServer } from "node:net";
import { spawn } from "node:child_process";
import { mkdtempSync, mkdirSync, readFileSync, rmSync, existsSync } from "node:fs";
import { tmpdir, cpus } from "node:os";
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
//   · 정확한 상태코드 → 같은 부류의 다른 코드(`.status` · 400/403/410/422/202/204): 「범위」·「대체 코드 허용」으로 완화하면 통과한다
//   · `=== 값` → 참 같은 다른 값(문자열 "true" · 1 · null · 누락 · 접미·대소문자만 다른 이름 · "okay")
//   · `> 0` → 0 · 음수 · 누락 · `!!id` → null · "" · 0
//   · authz-url → 판정 모듈(authz-url.mjs)의 절마다 그 절만 어기는 응답
let brk = null;
let st;
// ⚠️ issued 의 초기값은 JSON 으로 만들 수 없는 Symbol 이다 — KC 가 발급하기 전에는 어떤 토큰도(누락 포함) 맞지 않는다.
const reset = () => { st = { users: new Map(), clients: new Map(), groups: new Map(), roles: new Map(), gone: new Map(), session: false, issued: Symbol("not-issued") }; };
let ORIGIN = "";
const is = (f) => brk === f;
// `<접두>.status` 일탈 — 정상 코드 대신 같은 2xx 부류의 다른 코드를 낸다.
const code = (prefix, normal, alt) => (is(`${prefix}.status`) ? alt : normal);
const exp = (prefix) => (is(`${prefix}.zero`) ? 0 : is(`${prefix}.neg`) ? -1 : is(`${prefix}.noexp`) ? undefined : 300);

// 사용자·클라이언트·그룹은 같은 모양(내부 id 발급 → id 로 조회·삭제)이라 한 함수로 다룬다.
const KINDS = { users: { key: "username", p: "user" }, clients: { key: "clientId", p: "client" }, groups: { key: "name", p: "group" } };

// 계약을 지킨 authz-url 응답을 만들고, 일탈이면 judgeAuthzUrl 의 절 하나만 어긴다.
function authzUrl(asked) {
  const verifier = randomBytes(32).toString("base64url");
  const state = randomBytes(8).toString("hex");
  const params = [
    ["response_type", "code"], ["client_id", "it-client"],
    ["redirect_uri", is("authz.fallback") ? "http://x/cb" : asked],
    ["scope", "openid"], ["nonce", randomBytes(8).toString("hex")],
  ];
  if (!is("authz.nostate")) params.push(["state", state]);
  if (!is("authz.nochallenge")) params.push(["code_challenge", createHash("sha256").update(verifier).digest("base64url")]);
  params.push(["code_challenge_method", is("authz.plain") ? "plain" : "S256"]);
  if (is("authz.duplicate")) params.push(["redirect_uri", "http://attacker.invalid/cb"]);
  if (is("authz.verifierleak")) params.push(["code_verifier", verifier]);
  const scheme = is("authz.scheme") ? "ftp:" : "http:";
  const url = `${scheme}//${ORIGIN.replace(/^http:\/\//, "")}/realms/it-realm/protocol/openid-connect/auth?${new URLSearchParams(params)}`;
  const b = { url, state: is("authz.nostate") ? undefined : is("authz.statemismatch") ? `${state}-x` : state };
  if (is("authz.nourl")) delete b.url;
  // 파싱 불가지만 요청한 redirect_uri(probe-…)는 담는다 — 「probe- 가 보이면 통과」 완화가 통과한다.
  if (is("authz.unparseable")) b.url = `not a url ${asked}`;
  return [is("authz.status") ? 201 : 200, b];
}

function handle(method, url, body) {
  const path = url.pathname;
  if (method === "GET" && path === "/healthz") {
    return [code("healthz", 200, 201), { status: is("healthz.down") ? "down" : is("healthz.okay") ? "okay" : "ok" }];
  }
  if (method === "POST" && path === "/token") return [code("token", 200, 201), { expiresIn: exp("token") }];
  if (method === "POST" && path === KC_TOKEN_PATH) {
    // 자격을 실제로 본다 — conformance 가 보내는 client_credentials 폼이 바뀌면 여기서 드러난다.
    const f = new URLSearchParams(body);
    const good = f.get("grant_type") === "client_credentials" && f.get("client_id") === "it-client" && f.get("client_secret") === "it-secret";
    // ⚠️ 토큰 취득 일탈에서는 「KC 가 내준 것」(없음 · "" · null)을 발급분으로 기록한다 — 가짜 앱은 KC 가 이번
    // 실행에 내준 것만 받으므로, 이렇게 해야 일탈이 취득 검사 하나에 머문다(validate·introspect 까지 번지지 않는다).
    if (!good || is("obtain.none")) { st.issued = undefined; return [401, { error: "invalid_client" }]; }
    st.issued = is("obtain.empty") ? "" : is("obtain.null") ? null : `tok-${randomBytes(16).toString("hex")}`;
    return [200, { access_token: st.issued, token_type: "Bearer", expires_in: 300 }];
  }
  const j = (() => { try { return body ? JSON.parse(body) : {}; } catch { return {}; } })();
  if (method === "POST" && path === "/validate") {
    if (j.token === "not.a.jwt") {
      if (!is("garbage.200")) {
        return [is("garbage.500") ? 500 : is("garbage.403") ? 403 : is("garbage.400") ? 400 : 401, { error: "invalid token" }];
      }
    } else if (j.token !== st.issued) {
      // 건전성 — 이번 실행에 KC 가 발급한 토큰만 받는다(상수 토큰을 보내도 통과하는 가짜면 validate 검사가 공허하다).
      return [401, { error: "invalid token" }];
    }
    const claims = { issuer: `${ORIGIN}/realms/it-realm`, audience: ["account"], subject: "sa" };
    if (is("validate.noaud")) claims.audience = [];
    if (is("validate.audstring")) claims.audience = "account";
    if (is("validate.noissuer")) delete claims.issuer;
    if (is("validate.emptyissuer")) claims.issuer = "";
    return [code("validate", 200, 201), claims];
  }
  if (method === "POST" && path === "/introspect") {
    // 발급하지 않은 토큰은 RFC 7662 대로 active:false.
    if (j.token !== st.issued) return [200, { active: false }];
    const b = { active: true };
    if (is("introspect.inactive")) b.active = false;
    if (is("introspect.string")) b.active = "true";
    if (is("introspect.one")) b.active = 1;
    if (is("introspect.null")) b.active = null;
    if (is("introspect.missing")) delete b.active;
    return [code("introspect", 200, 201), b];
  }
  if (method === "GET" && path === "/authz-url") return authzUrl(url.searchParams.get("redirect_uri"));
  if (method === "POST" && path === "/token/password") {
    if (j.username !== U || j.password !== P) return [401, { error: "invalid_grant" }];
    st.session = true;
    const b = { expiresIn: exp("password"), hasRefresh: true };
    if (is("password.norefresh")) b.hasRefresh = false;
    if (is("password.refreshstring")) b.hasRefresh = "true";
    if (is("password.refreshone")) b.hasRefresh = 1;
    if (is("password.refreshmissing")) delete b.hasRefresh;
    return [code("password", 200, 201), b];
  }
  if (method === "POST" && path === "/refresh") {
    if (!st.session) return [400, { error: "no session" }];
    return [code("refresh", 200, 201), { expiresIn: exp("refresh") }];
  }
  if (method === "POST" && path === "/logout") {
    st.session = false;
    if (is("logout.200")) return [200, {}];
    return [is("logout.202") ? 202 : 204, undefined];
  }
  if (method === "POST" && path === "/admin/realms") {
    if (is("realms.201")) return [201, { realm: j.realm }];
    return [is("realms.500") ? 500 : is("realms.401") ? 401 : is("realms.400") ? 400 : 403, { error: "forbidden" }];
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
      const shown = is("role.get.wrong") ? "someone-else" : is("role.get.suffix") ? `${r.name}-x` : is("role.get.case") ? r.name.toUpperCase() : r.name;
      return [code("role.get", 200, 201), { name: shown }];
    }
    if (method === "DELETE" && name) {
      if (!st.roles.delete(name)) return [404, { error: "not found" }];
      if (is("role.delete200")) return [200, {}];
      return [is("role.delete202") ? 202 : 204, undefined];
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
        if (is(`${p}.dup422`)) return [422, { error: "unprocessable" }];
        return is(`${p}.dup201`) ? [201, { id: randomUUID() }] : [409, { error: "exists" }];
      }
      // ⚠️ id 일탈(누락·null·""·0)에서 conformance 는 그 값을 문자열로 끼워 조회·삭제한다(`${undefined}` = "undefined",
      // `${null}` = "null", "" = 빈 꼬리, `${0}` = "0") — 그 키로 저장해 일탈을 생성 응답 하나에 가둔다(안 그러면
      // 조회·삭제까지 함께 떨어져 무엇이 잡혔는지 가릴 수 없다).
      let nid = randomUUID(), shown = { id: nid };
      if (is(`${p}.noid`)) { nid = "undefined"; shown = {}; }
      if (is(`${p}.nullid`)) { nid = "null"; shown = { id: null }; }
      if (is(`${p}.emptyid`)) { nid = ""; shown = { id: "" }; }
      if (is(`${p}.zeroid`)) { nid = "0"; shown = { id: 0 }; }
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
      // 대소문자만 다른 이름 — 대소문자를 접은 비교가 통과한다.
      if (is(`${p}.list.case`)) return [200, list.map((x) => ({ ...x, [key]: String(x[key]).toUpperCase() }))];
      // 맞는 배열이지만 201 · 맞는 원소를 담았지만 배열이 아닌 봉투.
      if (is(`${p}.list.status`)) return [201, list];
      if (is(`${p}.list.wrapped`)) return [200, { [m[1]]: list }];
      return [200, list];
    }
    if (method === "GET") {
      const x = store.get(id);
      if (x) {
        const v = x[key];
        const shown = is(`${p}.get.wrong`) ? "someone-else" : is(`${p}.get.suffix`) ? `${v}-x` : is(`${p}.get.case`) ? String(v).toUpperCase() : v;
        return [code(`${p}.get`, 200, 201), { ...x, [key]: shown }];
      }
      // 삭제 뒤 조회 일탈 — 지운 것을 여전히 200 으로, 또는 404 가 아닌 코드로 낸다.
      if (st.gone.has(id) && is(`${p}.getafterdelete200`)) return [200, st.gone.get(id)];
      if (st.gone.has(id) && is(`${p}.getafterdelete500`)) return [500, { error: "boom" }];
      if (st.gone.has(id) && is(`${p}.getafterdelete410`)) return [410, { error: "gone" }];
      if (st.gone.has(id) && is(`${p}.getafterdelete204`)) return [204, undefined];
      return [404, { error: "not found" }];
    }
    if (method === "DELETE" && id !== undefined) {
      const x = store.get(id);
      if (!x) return [404, { error: "not found" }];
      store.delete(id); st.gone.set(id, x);
      if (is(`${p}.delete200`)) return [200, {}];
      return [is(`${p}.delete202`) ? 202 : 204, undefined];
    }
  }
  return [404, { error: `no route ${method} ${path}` }];
}

// 실행마다 경로 접두 `/r/<id>` 를 준다(BASE·KC_URL 둘 다) — 실행별 일탈·상태를 분리해 여러 실행을 동시에 돌린다.
// handle 은 동기 함수라, 요청 하나를 처리하는 동안 전역 brk·st 를 그 실행 것으로 바꿔 끼워도 섞이지 않는다.
const runs = new Map();
const server = createServer((req, res) => {
  let body = "";
  req.setEncoding("utf8");
  req.on("data", (c) => { body += c; });
  req.on("end", () => {
    let status, payload;
    try {
      const u = new URL(req.url, ORIGIN);
      const m = u.pathname.match(/^\/r\/([^/]+)(\/.*)?$/);
      const run = m && runs.get(m[1]);
      if (!run) { [status, payload] = [404, { error: "unknown run" }]; }
      else {
        brk = run.brk; st = run.st;
        [status, payload] = handle(req.method, new URL(`${m[2] || "/"}${u.search}`, ORIGIN), body);
      }
    } catch (e) {
      // 예외 본문은 응답에 싣지 않고 stderr 로만 남긴다(CodeQL js/stack-trace-exposure #32) — conformance.mjs 는 500 만 본다.
      console.error(`가짜 서버 처리 예외: ${e?.stack || e}`);
      status = 500; payload = { error: "fake server error" };
    }
    if (payload === undefined) { res.writeHead(status); res.end(); return; }
    res.writeHead(status, { "content-type": "application/json" });
    res.end(JSON.stringify(payload));
  });
});

// ── 자식 실행 ──────────────────────────────────────────────────────────────
const TMP = mkdtempSync(join(tmpdir(), "kcsdk-conformance-"));

// flag = 일탈(null = 준수). base/kc 를 주면 가짜 대신 그 주소로 보낸다(다운 모드). outDir 을 주면 그리로 쓴다(크래시 모드).
function runConformance({ flag = null, base, kc, outDir } = {}) {
  const id = randomUUID();
  reset();
  runs.set(id, { brk: flag, st });
  const prefix = `${ORIGIN}/r/${id}`;
  const dir = outDir ?? join(TMP, id);
  if (!outDir) mkdirSync(dir);
  return new Promise((resolve) => {
    const env = { ...process.env, BASE: base ?? prefix, KC_URL: kc ?? prefix, LANG, CONFORMANCE_OUT_DIR: dir, KC_USER: U, KC_PASS: P };
    const child = spawn(process.execPath, [MOD], { env, stdio: ["ignore", "pipe", "pipe"] });
    let out = "";
    child.stdout.on("data", (d) => { out += d; });
    child.stderr.on("data", (d) => { out += d; });
    const timer = setTimeout(() => child.kill(), 120_000);
    child.on("close", (code) => {
      clearTimeout(timer);
      runs.delete(id);
      const f = join(dir, `${LANG}.conformance.json`);
      const result = existsSync(f) ? JSON.parse(readFileSync(f, "utf8")) : null;
      resolve({ code, out, result });
    });
  });
}

// 동시 실행 상한 — 자식마다 node 하나라 코어 수를 넘기지 않는다.
async function pool(items, n, fn) {
  const results = new Array(items.length);
  let next = 0;
  await Promise.all(Array.from({ length: Math.min(n, items.length) }, async () => {
    while (next < items.length) { const i = next++; results[i] = await fn(items[i]); }
  }));
  return results;
}

// 검사 이름마다 최소 하나. 판정식이 여러 절이면 절마다, 그럴듯한 완화마다 그것을 통과할 일탈을 하나씩 둔다
// (위 가짜 머리 주석의 부류들). 약화 변이를 돌려 SILENT 가 0 이 될 때까지 넣었다 — 새 일탈은 그 완화를 먼저 SILENT 로 재고 넣는다.
const MODES = [
  ["healthz 200", "healthz.down", "healthz 가 status:down"],
  ["healthz 200", "healthz.okay", "healthz 가 status:okay(ok 를 담지만 ok 가 아님)"],
  ["healthz 200", "healthz.status", "healthz 가 201"],
  ["token(client-creds)", "token.zero", "client-creds 토큰 expiresIn 0"],
  ["token(client-creds)", "token.neg", "client-creds 토큰 expiresIn -1"],
  ["token(client-creds)", "token.noexp", "client-creds 토큰에 expiresIn 없음"],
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
  ["validate rejects garbage 401", "garbage.400", "쓰레기 토큰에 400(401 이 아닌 4xx)"],
  ["introspect active", "introspect.inactive", "introspect active:false"],
  ["introspect active", "introspect.missing", "introspect 에 active 없음"],
  ["introspect active", "introspect.string", "introspect active:\"true\"(문자열)"],
  ["introspect active", "introspect.one", "introspect active:1"],
  ["introspect active", "introspect.null", "introspect active:null"],
  ["introspect active", "introspect.status", "introspect 가 201"],
  ["authz-url S256", "authz.fallback", "요청한 redirect_uri 를 무시하고 폴백"],
  ["authz-url S256", "authz.status", "authz-url 이 201"],
  ["authz-url S256", "authz.nourl", "authz-url 응답에 url 없음"],
  ["authz-url S256", "authz.unparseable", "url 이 파싱 불가(probe- 는 담음)"],
  ["authz-url S256", "authz.scheme", "인가 URL 스킴이 ftp:"],
  ["authz-url S256", "authz.duplicate", "redirect_uri 가 두 번(두 번째는 공격자)"],
  ["authz-url S256", "authz.verifierleak", "인가 URL 에 code_verifier 누출"],
  ["authz-url S256", "authz.plain", "code_challenge_method=plain"],
  ["authz-url S256", "authz.nochallenge", "code_challenge 없음"],
  ["authz-url S256", "authz.nostate", "state 없음(URL·본문 둘 다)"],
  ["authz-url S256", "authz.statemismatch", "본문 state 가 URL state 와 다름"],
  ["token/password", "password.norefresh", "hasRefresh false"],
  ["token/password", "password.refreshstring", "hasRefresh \"true\"(문자열)"],
  ["token/password", "password.refreshone", "hasRefresh 1"],
  ["token/password", "password.refreshmissing", "hasRefresh 없음"],
  ["token/password", "password.zero", "password 토큰 expiresIn 0"],
  ["token/password", "password.neg", "password 토큰 expiresIn -1"],
  ["token/password", "password.noexp", "password 토큰에 expiresIn 없음"],
  ["token/password", "password.status", "password 토큰이 201"],
  ["refresh", "refresh.zero", "refresh expiresIn 0"],
  ["refresh", "refresh.neg", "refresh expiresIn -1"],
  ["refresh", "refresh.noexp", "refresh 에 expiresIn 없음"],
  ["refresh", "refresh.status", "refresh 가 201"],
  ["logout 204", "logout.200", "logout 이 200"],
  ["logout 204", "logout.202", "logout 이 202"],
  ["user create 201", "user.noid", "201 인데 id 없음"],
  ["user create 201", "user.nullid", "201 인데 id:null"],
  ["user create 201", "user.emptyid", "201 인데 id:\"\""],
  ["user create 201", "user.zeroid", "201 인데 id:0"],
  ["user create 201", "user.create200", "생성이 200"],
  ["user duplicate 409", "user.dup201", "중복 username 을 201"],
  ["user duplicate 409", "user.dup500", "중복 username 에 500"],
  ["user duplicate 409", "user.dup400", "중복 username 에 400(409 가 아닌 4xx)"],
  ["user duplicate 409", "user.dup422", "중복 username 에 422(409 가 아닌 4xx)"],
  ["user get 200", "user.get.wrong", "조회한 username 이 다름"],
  ["user get 200", "user.get.suffix", "조회한 username 에 접미가 붙음"],
  ["user get 200", "user.get.case", "조회한 username 이 대소문자만 다름"],
  ["user get 200", "user.get.status", "조회가 201"],
  ["user list by username", "user.list.empty", "username 목록이 비었음"],
  ["user list by username", "user.list.others", "username 목록이 다른 사용자만 담음(비어 있지 않음)"],
  ["user list by username", "user.list.otherkey", "username 목록의 원소가 이름을 다른 키(name)에 담음"],
  ["user list by username", "user.list.nearmiss", "username 목록의 이름에 접미가 붙음"],
  ["user list by username", "user.list.case", "username 목록의 이름이 대소문자만 다름"],
  ["user list by username", "user.list.status", "맞는 목록이지만 201"],
  ["user list by username", "user.list.wrapped", "맞는 원소를 담았지만 배열이 아닌 봉투({users:[…]})"],
  ["user delete 204", "user.delete200", "삭제가 200"],
  ["user delete 204", "user.delete202", "삭제가 202"],
  ["user get-after-delete 404", "user.getafterdelete200", "삭제 뒤 조회가 200"],
  ["user get-after-delete 404", "user.getafterdelete500", "삭제 뒤 조회가 500"],
  ["user get-after-delete 404", "user.getafterdelete410", "삭제 뒤 조회가 410(404 가 아닌 4xx)"],
  ["user get-after-delete 404", "user.getafterdelete204", "삭제 뒤 조회가 204"],
  ["client create 201", "client.noid", "201 인데 id 없음"],
  ["client create 201", "client.nullid", "201 인데 id:null"],
  ["client create 201", "client.emptyid", "201 인데 id:\"\""],
  ["client create 201", "client.zeroid", "201 인데 id:0"],
  ["client create 201", "client.create200", "생성이 200"],
  ["client get 200", "client.get.wrong", "조회한 clientId 가 다름"],
  ["client get 200", "client.get.suffix", "조회한 clientId 에 접미가 붙음"],
  ["client get 200", "client.get.case", "조회한 clientId 가 대소문자만 다름"],
  ["client get 200", "client.get.status", "조회가 201"],
  ["client delete 204", "client.delete200", "삭제가 200"],
  ["client delete 204", "client.delete202", "삭제가 202"],
  ["role create 201", "role.create.wrongname", "생성 응답의 name 에 접미가 붙음"],
  ["role create 201", "role.create200", "생성이 200"],
  ["role get 200", "role.get.wrong", "조회한 name 이 다름"],
  ["role get 200", "role.get.suffix", "조회한 name 에 접미가 붙음"],
  ["role get 200", "role.get.case", "조회한 name 이 대소문자만 다름"],
  ["role get 200", "role.get.status", "조회가 201"],
  ["role delete 204", "role.delete200", "삭제가 200"],
  ["role delete 204", "role.delete202", "삭제가 202"],
  ["group create 201", "group.noid", "201 인데 id 없음"],
  ["group create 201", "group.nullid", "201 인데 id:null"],
  ["group create 201", "group.emptyid", "201 인데 id:\"\""],
  ["group create 201", "group.zeroid", "201 인데 id:0"],
  ["group create 201", "group.create200", "생성이 200"],
  ["group get 200", "group.get.wrong", "조회한 name 이 다름"],
  ["group get 200", "group.get.suffix", "조회한 name 에 접미가 붙음"],
  ["group get 200", "group.get.case", "조회한 name 이 대소문자만 다름"],
  ["group get 200", "group.get.status", "조회가 201"],
  ["group delete 204", "group.delete200", "삭제가 200"],
  ["group delete 204", "group.delete202", "삭제가 202"],
  ["realms create 403 (realm SA)", "realms.201", "realm 생성이 201"],
  ["realms create 403 (realm SA)", "realms.500", "realm 생성이 500(권한 거부가 아니라 크래시)"],
  ["realms create 403 (realm SA)", "realms.401", "realm 생성이 401(403 이 아닌 4xx)"],
  ["realms create 403 (realm SA)", "realms.400", "realm 생성이 400(403 이 아닌 4xx)"],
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
  ok(new Set(MODES.map(([, f]) => f)).size === MODES.length, "일탈 플래그가 겹친다");

  // 준수 — 전부 통과, exit 0.
  const good = await runConformance();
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
  const width = Math.max(2, Math.min(8, cpus().length));
  const broken = await pool(MODES, width, ([, flag]) => runConformance({ flag }));
  MODES.forEach(([target, flag, what], i) => {
    const b = broken[i];
    const tag = `[${flag}: ${what}]`;
    ok(b.code === 1, `${tag} exit ${b.code} (기대 1)`);
    if (!b.result) { ok(false, `${tag} 결과 JSON 이 없다\n${b.out}`); return; }
    ok(b.result.checks.length === REC_SITES, `${tag} 검사 ${b.result.checks.length}개 ≠ ${REC_SITES}`);
    const hit = b.result.checks.find((c) => c.name === target);
    ok(hit && hit.ok === false, `${tag} "${target}" 이 일탈을 못 잡았다`);
    for (const c of b.result.checks) if (c.name !== target) ok(c.ok === true, `${tag} 겨누지 않은 "${c.name}" 까지 떨어졌다: ${c.detail}`);
    ok(b.result.passed === REC_SITES - 1 && b.result.failed === 1, `${tag} 요약 passed=${b.result.passed} failed=${b.result.failed}`);
  });

  // 앱·KC 다운 — 어떤 검사도 통과하면 안 된다.
  // ⚠️ 닫은 임시 포트를 쓰지 않는다 — 닫고 자식이 붙기 전에 다른 프로세스가 그 포트를 잡을 수 있다. 포트 0 은 누구도
  // 들을 수 없어 연결이 늘 즉시 실패한다. 연결을 받고 끊는 서버는 안 된다 — 자식 stdio 가 파이프일 때 Node 22 fetch 가
  // settle 하지 않고 프로세스가 결과 없이 exit 0 으로 끝났다(실측, Windows).
  const deadUrl = "http://127.0.0.1:0";
  const down = await runConformance({ base: deadUrl, kc: deadUrl });
  ok(down.code === 1, `다운 모드 exit ${down.code} (기대 1)\n${down.out}`);
  ok(down.result && down.result.checks.length === REC_SITES && down.result.checks.every((c) => c.ok === false),
    `다운 모드에서 통과한 검사가 있다: ${JSON.stringify(down.result?.checks.filter((c) => c.ok).map((c) => c.name))}`);

  // 연결은 받고 응답 없이 닫는 앱 — 자식 stdio 가 파이프면 fetch 가 settle 하지 않은 채 루프가 비어, 예전에는 결과 없이
  // exit 0 으로 끝났다(실측). verify.sh 는 종료코드만 보므로 그 0 은 통과다. 결과 없는 종료는 0 이 아니어야 한다.
  // ⚠️ 받은 소켓을 모아 닫기 전에 파괴한다 — Linux 에선 자식이 끝난 뒤에도 그 소켓이 남아 `close()` 가 끝나지 않았다
  // (실측: node:22-alpine 에서 이 자리에서 멈춰 CI 잡이 11분 뒤 취소됐다. Windows 에선 재현 안 됨).
  const hangSocks = new Set();
  const hangup = createNetServer((s) => { hangSocks.add(s); s.end(); });
  await new Promise((r) => hangup.listen(0, "127.0.0.1", r));
  try {
    const hu = `http://127.0.0.1:${hangup.address().port}`;
    const h = await runConformance({ base: hu, kc: hu });
    ok(h.code !== 0, `응답 없이 닫는 앱에서 exit ${h.code} (기대 ≠0) — 결과 ${h.result ? "있음" : "없음"}`);
    ok(!h.result || h.result.checks.every((c) => c.ok === false), "응답 없이 닫는 앱에서 통과한 검사가 있다");
  } finally {
    for (const s of hangSocks) s.destroy();
    await new Promise((r) => hangup.close(r));
  }

  // 결과를 못 쓰면 크래시(exit 2)다 — 조용히 0 으로 끝나면 하네스가 결과 없는 초록을 받는다.
  const crash = await runConformance({ outDir: join(TMP, "no-such-dir") });
  ok(crash.code === 2, `출력 디렉터리가 없을 때 exit ${crash.code} (기대 2)`);
}

// 감시 타이머 — 어디서 멈춰도 CI 잡 시간 초과(취소, 어느 자리인지 모름) 대신 FAIL 로 끝난다. unref 라 정상 종료를 막지 않는다.
setTimeout(() => { console.error("FAIL conformance.test 가 120초 안에 끝나지 않았다 — 자식 · 가짜 서버 · 소켓 정리 중 하나가 멈췄다"); process.exit(1); }, 120_000).unref();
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
