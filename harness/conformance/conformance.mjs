// 계약 v2 결정적 conformance. Node 20+ (전역 fetch). 결과를 /out/<LANG>.conformance.json에 기록.
import { randomUUID } from "node:crypto";
import { judgeAuthzUrl } from "./authz-url.mjs";
const BASE = process.env.BASE, LANG = process.env.LANG || "unknown";
const U = process.env.KC_USER || "alice", P = process.env.KC_PASS || "alice-password";
const checks = [];
// ⚠️ 결과를 쓰기 전에 루프가 비면 exit 0 이 된다 — 응답 없이 닫힌 연결에서 fetch 가 settle 하지 않은 채 실측됐다.
// 정상 경로는 process.exit 로 끝나 beforeExit 가 불리지 않으므로, 이것이 불렸다면 결과 없는 종료다 → 크래시(2).
process.on("beforeExit", () => { console.error(`[conformance ${LANG}] 결과를 쓰기 전에 이벤트 루프가 비었다(응답 없는 연결?)`); process.exit(2); });
const rec = (name, ok, detail = "") => { checks.push({ name, ok, detail: String(detail).slice(0, 300) }); };
const J = { "content-type": "application/json" };
// ⚠️ 이 값은 시크릿이 아니라 **테스트 리소스 이름의 충돌 회피용**이다(`cf-xxxx`). 그래도
// `Math.random()`을 쓰지 않는다 — CodeQL `js/insecure-randomness`가 용도를 구분하지 못해
// 매 실행마다 경보 2건을 내고, 그 경보를 계속 dismiss 하는 것보다 CSPRNG 한 줄이 싸다.
const rnd = () => randomUUID().replace(/-/g, "").slice(0, 8);
async function req(method, path, body) {
  const r = await fetch(BASE + path, { method, headers: J, body: body === undefined ? undefined : JSON.stringify(body) });
  let j = null; try { j = await r.json(); } catch { /* 204 등 */ }
  return { status: r.status, j };
}
async function check(name, fn) { try { await fn(); } catch (e) { rec(name, false, e.message); } }

const run = async () => {
  await check("healthz 200", async () => { const r = await req("GET", "/healthz"); rec("healthz 200", r.status === 200 && r.j?.status === "ok", r.status); });

  // client-credentials 토큰 + validate + introspect
  let token;
  await check("token(client-creds)", async () => {
    const r = await req("POST", "/token"); const ok = r.status === 200 && r.j?.expiresIn > 0; rec("token(client-creds)", ok, r.status);
  });
  // KC에서 직접 access_token 취득(validate/introspect 입력용)
  await check("obtain access_token", async () => {
    const form = new URLSearchParams({ grant_type: "client_credentials", client_id: "it-client", client_secret: "it-secret" });
    const r = await fetch(`${process.env.KC_URL}/realms/it-realm/protocol/openid-connect/token`, { method: "POST", headers: { "content-type": "application/x-www-form-urlencoded" }, body: form });
    token = (await r.json()).access_token; rec("obtain access_token", !!token, r.status);
  });
  await check("validate 200", async () => { const r = await req("POST", "/validate", { token }); rec("validate 200", r.status === 200 && !!r.j?.issuer && Array.isArray(r.j?.audience) && r.j.audience.length >= 1, r.status); });
  await check("validate rejects garbage 401", async () => { const r = await req("POST", "/validate", { token: "not.a.jwt" }); rec("validate rejects garbage 401", r.status === 401, r.status); });
  await check("introspect active", async () => { const r = await req("POST", "/introspect", { token }); rec("introspect active", r.status === 200 && r.j?.active === true, r.status); });

  // authz-url (오프라인 PKCE S256 + state 교차대조 + 요청한 redirect_uri 반향 + verifier 비노출)
  // ⚠️ 보내는 값은 앱 폴백(`http://x/cb`)과 **달라야 한다** — 같으면 「앱이 요청을 무시했다」와
  // 「앱이 요청을 지켰다」가 구분되지 않는다. 그것이 이 검사가 오래 공허했던 이유다.
  await check("authz-url S256", async () => {
    const probeRedirect = `http://probe-${rnd()}.invalid/cb`;
    const r = await req("GET", `/authz-url?redirect_uri=${encodeURIComponent(probeRedirect)}`);
    const v = judgeAuthzUrl({ status: r.status, body: r.j, requestedRedirectUri: probeRedirect });
    rec("authz-url S256", v.ok, v.detail);
  });

  // ROPC → refresh → logout (무조건 실행 — hasRefresh 거짓통과 가드 제거)
  await check("token/password", async () => { const r = await req("POST", "/token/password", { username: U, password: P }); global.__hasRefresh = r.j?.hasRefresh === true; rec("token/password", r.status === 200 && r.j?.expiresIn > 0 && r.j?.hasRefresh === true, r.status); });
  await check("refresh", async () => { const r = await req("POST", "/refresh", {}); rec("refresh", r.status === 200 && r.j?.expiresIn > 0, r.status); });
  await check("logout 204", async () => { const r = await req("POST", "/logout", {}); rec("logout 204", r.status === 204, r.status); });

  // admin users CRUD + 오류경로
  const uname = `cf-${rnd()}`; let uid;
  await check("user create 201", async () => { const r = await req("POST", "/admin/users", { username: uname, email: `${uname}@e.com` }); uid = r.j?.id; rec("user create 201", r.status === 201 && !!uid, r.status); });
  await check("user duplicate 409", async () => { const r = await req("POST", "/admin/users", { username: uname, email: `${uname}@e.com` }); rec("user duplicate 409", r.status === 409, r.status); });
  await check("user get 200", async () => { const r = await req("GET", `/admin/users/${uid}`); rec("user get 200", r.status === 200 && r.j?.username === uname, r.status); });
  await check("user list by username", async () => { const r = await req("GET", `/admin/users?username=${uname}`); rec("user list by username", r.status === 200 && Array.isArray(r.j) && r.j.some(u => u.username === uname), r.status); });
  await check("user delete 204", async () => { const r = await req("DELETE", `/admin/users/${uid}`); rec("user delete 204", r.status === 204, r.status); });
  await check("user get-after-delete 404", async () => { const r = await req("GET", `/admin/users/${uid}`); rec("user get-after-delete 404", r.status === 404, r.status); });

  // admin clients / roles / groups CRUD
  const cid = `cf-c-${rnd()}`; let cInternal;
  await check("client create 201", async () => { const r = await req("POST", "/admin/clients", { clientId: cid }); cInternal = r.j?.id; rec("client create 201", r.status === 201 && !!cInternal, r.status); });
  await check("client get 200", async () => { const r = await req("GET", `/admin/clients/${cInternal}`); rec("client get 200", r.status === 200 && r.j?.clientId === cid, r.status); });
  await check("client delete 204", async () => { const r = await req("DELETE", `/admin/clients/${cInternal}`); rec("client delete 204", r.status === 204, r.status); });
  const role = `cf-r-${rnd()}`;
  await check("role create 201", async () => { const r = await req("POST", "/admin/roles", { name: role }); rec("role create 201", r.status === 201 && r.j?.name === role, r.status); });
  await check("role get 200", async () => { const r = await req("GET", `/admin/roles/${role}`); rec("role get 200", r.status === 200 && r.j?.name === role, r.status); });
  await check("role delete 204", async () => { const r = await req("DELETE", `/admin/roles/${role}`); rec("role delete 204", r.status === 204, r.status); });
  const grp = `cf-g-${rnd()}`; let gid;
  await check("group create 201", async () => { const r = await req("POST", "/admin/groups", { name: grp }); gid = r.j?.id; rec("group create 201", r.status === 201 && !!gid, r.status); });
  await check("group get 200", async () => { const r = await req("GET", `/admin/groups/${gid}`); rec("group get 200", r.status === 200 && r.j?.name === grp, r.status); });
  await check("group delete 204", async () => { const r = await req("DELETE", `/admin/groups/${gid}`); rec("group delete 204", r.status === 204, r.status); });

  // realms — realm SA는 403(마스터 토큰 미보유 앱)
  await check("realms create 403 (realm SA)", async () => { const r = await req("POST", "/admin/realms", { realm: `cf-realm-${rnd()}` }); rec("realms create 403 (realm SA)", r.status === 403, r.status); });

  const passed = checks.filter(c => c.ok).length, failed = checks.length - passed;
  const out = { lang: LANG, passed, failed, checks };
  // 출력 디렉터리는 자가테스트(conformance.test.mjs)가 임시 디렉터리로 돌리려고 덮어쓴다 — 미설정이면 컨테이너의 /out.
  const OUT_DIR = process.env.CONFORMANCE_OUT_DIR || "/out";
  const fs = await import("node:fs"); fs.writeFileSync(`${OUT_DIR}/${LANG}.conformance.json`, JSON.stringify(out, null, 2));
  console.log(`[conformance ${LANG}] ${passed}/${checks.length} passed`);
  process.exit(failed > 0 ? 1 : 0);
};
run().catch(e => { console.error(e); process.exit(2); });
