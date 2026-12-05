#!/usr/bin/env node
// [측정 전용 · 병합 금지] iact — introspection and admin self-grant Content-Type cells. One fake IdP for all nine lanes: the
// realm name `ia<cell>` picks the cell, so every lane gets byte-identical answers. Run:
// `node scripts/test/iact-idp.mjs [port] [lane-tag]` (prints `IACT_URL=...`). Every request is logged to stdout as
// `REQ <lane-tag> <method> <path> grant=<grant_type> cell=<cell> -> <status>` (an admin GET adds ` authz=<Authorization>`).
//
// Routes (anything else: 404 `{}` application/json). A cell id is `[a-z][0-9]`:
//   POST /realms/ia<cell>/protocol/openid-connect/token/introspect  -> INTRO[cell]   (i0..i8, s0..s9, u1 u2, v1..v3, x2,
//                                                                                     z1..z4)
//   POST /realms/ia<cell>/protocol/openid-connect/token             -> TOKEN[cell]   (a0..a9, b0..b3, r0..r9, t1 t2,
//                                                                                     w1..w3, x1, y1..y4)
//   GET  /realms/ia<cell>/.well-known/openid-configuration          -> discovery doc (node/openid-client needs one)
//   GET  /admin/realms/ia<cell>/...                                 -> 200 application/json `[]` (`0` for a path ending /count)
//
// Bodies are Buffers and go on the wire as they are (never re-encoded). A content type given as a Buffer is raw header bytes
// that Node's writeHead refuses (0x0B / 0x0C): that response is written whole on the socket, with `Connection: close`.
// JSON escapes in the r/s/w/v/x cells (backslash-u...) are six literal characters in the body, built from BS so that no
// tool or editor decodes them on the way into this file.
import http from 'node:http';

const BS = String.fromCharCode(92); // one backslash character
const b = (s) => Buffer.from(s, 'utf8');
const cat = (...parts) => Buffer.concat(parts.map((p) => (typeof p === 'string' ? b(p) : p)));
const b64u = (s) => Buffer.from(s, 'utf8').toString('base64url');

const ACTIVE = b('{"active":true,"sub":"u1"}');
const ERR = b('{"error":"invalid_client","error_description":"x"}');
const TOK = b('{"access_token":"t","token_type":"Bearer","expires_in":60}');
// header {"alg":"none","typ":"JWT"} . payload {"exp":4102444800} . "sig" — opaque to every lane but php, whose
// underlying fschmtt parses the access token with lcobucci (Http\Client::authorize) and so refuses "t" in a0 too.
const TOKF = '"access_token":"eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln","token_type":"Bearer","expires_in":60';
const TOK2 = b(`{${TOKF}}`);
// JA / JB: JWT-shaped (php's admin parses the bearer), distinct in their last characters too ("sigA" / "sigB").
const JWT_HEAD = b64u('{"alg":"none","typ":"JWT"}');
const JA = `${JWT_HEAD}.${b64u('{"exp":4102444800,"n":"A"}')}.${b64u('sigA')}`;
const JB = `${JWT_HEAD}.${b64u('{"exp":4102444800,"n":"B"}')}.${b64u('sigB')}`;
// a JWT-shaped string of exactly n ASCII bytes (header . A… . sig)
const idt = (n) => `${JWT_HEAD}.${'A'.repeat(n - JWT_HEAD.length - 6)}.c2ln`;
const BAD = Buffer.from([0xc3, 0x28]); // an invalid UTF-8 sequence
const JSON_CT = 'application/json';
const CT_A0 = `application/json${String.fromCharCode(0xa0)}`; // writeHead sends header strings as latin1: one byte 0xA0
const CT_VT = Buffer.concat([b('application/json'), Buffer.from([0x0b])]); // raw
const CT_FF = Buffer.concat([Buffer.from([0x0c]), b('application/json')]); // raw
const NOT_JSON = b('not json');
const UNPAIRED = b(`{"error":"invalid_grant","error_description":"${BS}ud800"}`);
const ERR_BAD = cat('{"error":"invalid_grant","error_description":"', BAD, '"}');
const ERR_TWICE = b('{"error":"invalid_grant","error":"temporarily_unavailable"}');
const ERR_DUP_X = b('{"error":"invalid_grant","x":1,"x":2}');
// batch r rescan (review of #1298): a UTF-8 byte order mark in front of the body, and 200s not labelled JSON
const BOM = Buffer.from([0xef, 0xbb, 0xbf]);
const ERR_SUR_VAL = b(`{"error":"invalid_grant","x":"${BS}ud800"}`);
const ERR_SUR_NAME = b(`{"${BS}ud800":1,"error":"invalid_grant"}`);
const ERR_ONE = b('{"error":"invalid_grant"}');
// UTF-16 without a BOM: every byte is valid UTF-8 (ASCII and 0x00), but the text is not UTF-8 JSON (RFC 8259 §8.1). A
// parser that guesses the encoding from the 0x00 pattern (json.loads(bytes), Jackson's bootstrapper) reads it anyway.
const u16le = (buf) => Buffer.from(buf.toString('utf8'), 'utf16le');
const u16be = (buf) => u16le(buf).swap16();

// cell -> [status, content-type (null = no header; Buffer = raw header bytes), body Buffer]
export const INTRO = {
  i0: [200, 'application/json', ACTIVE],
  i1: [200, 'text/plain', ACTIVE],
  i2: [200, null, ACTIVE],
  i3: [200, 'text/html', ACTIVE],
  i4: [200, 'application/x-www-form-urlencoded', b('active=true&sub=u1')],
  i5: [200, 'application/json; charset=utf-8', ACTIVE],
  i6: [401, 'text/plain', ERR],
  i7: [401, null, ERR],
  i8: [401, 'application/json', ERR],
  // batch r
  s0: [200, JSON_CT, ACTIVE],
  s1: [200, JSON_CT, b('{"active":true,"sub":"u1","error":"invalid_grant","error":""}')],
  s2: [200, JSON_CT, b('{"active":false,"sub":"u1","active":true}')],
  s3: [400, JSON_CT, ERR_BAD],
  s4: [200, JSON_CT, cat('{"active":true,"sub":"u1","x":"', BAD, '"}')],
  s5: [400, JSON_CT, ERR_TWICE],
  s6: [200, JSON_CT, b('{"active":true,"sub":"u1","o":{"a":1,"a":2}}')],
  s7: [200, 'text/plain', NOT_JSON],
  s8: [200, JSON_CT, NOT_JSON],
  s9: [200, CT_A0, ACTIVE],
  u1: [200, CT_VT, ACTIVE],
  u2: [200, CT_FF, ACTIVE],
  v1: [200, JSON_CT, b('{"active":true,"sub":"u1","active":false}')],
  v2: [200, JSON_CT, b(`{"active":false,"sub":"u1","${BS}u0061ctive":true}`)],
  v3: [200, JSON_CT, b('{"active":true,"sub":"u1","error":"","error":"invalid_grant"}')],
  x2: [400, JSON_CT, UNPAIRED],
  // batch r follow-up
  z1: [200, 'text/plain', cat('{"active":true,"sub":"u1","x":"', BAD, '"}')],
  z2: [200, 'text/plain', b('{"active":true,"sub":"u1","o":{"a":1,"a":2}}')],
  z3: [400, JSON_CT, ERR_DUP_X],
  z4: [200, JSON_CT, b('{"active":true,"sub":"u1","p":{"a":1},"q":[{"a":2},{"a":3}]}')],
  // batch r rescan
  f1: [200, JSON_CT, cat(BOM, '{"active":false,"sub":"u1","active":true}')],
  f2: [400, JSON_CT, cat(BOM, ERR_TWICE)],
  f3: [200, 'text/plain', ERR_SUR_VAL],
  f4: [200, 'text/plain', b('')],
  f5: [200, 'text/plain', b('"x"')],
  f6: [200, 'application/json;', ACTIVE],
  f7: [400, JSON_CT, cat(BOM, ERR_ONE)],
  f8: [200, JSON_CT, cat(BOM, ACTIVE)],
  f9: [200, 'text/plain', b('{"active":true,"sub":"u1","exp":"word"}')],
  // batch s class rescan: UTF-16LE without a BOM
  k1: [200, JSON_CT, u16le(ACTIVE)],
  k2: [400, JSON_CT, u16le(ERR_ONE)],
  // batch s class rescan: one 0x00 byte after the JSON value (U+0000 is never JSON text outside a string)
  k3: [200, JSON_CT, cat(ACTIVE, Buffer.from([0]))],
  k4: [400, JSON_CT, cat(ERR_ONE, Buffer.from([0]))],
  // batch t: Content-Type sent twice (an array = one field line per element), and one line holding a comma list
  m1: [200, [JSON_CT, JSON_CT], ACTIVE],
  m2: [200, [JSON_CT, 'text/plain'], ACTIVE],
  m3: [200, ['text/plain', JSON_CT], ACTIVE],
  m4: [200, [JSON_CT, 'application/json; charset=utf-8'], ACTIVE],
  m5: [400, ['text/plain', JSON_CT], ERR_ONE],
  m6: [200, 'application/json, text/plain', ACTIVE],
  // batch t round 2: a first line with a parameter (joined: "application/json; charset=utf-8, text/plain"), the same as one
  // line, and one line whose only comma is inside a quoted-string (RFC 9110 §5.6.4 — one legitimate value)
  m7: [200, ['application/json; charset=utf-8', 'text/plain'], ACTIVE],
  m8: [200, 'application/json; charset=utf-8, text/plain', ACTIVE],
  m9: [200, 'application/json; x="a,b"', ACTIVE],
  // batch t Grok leg: obs-text (0x80) in a parameter value, one line, no comma — RFC 9110 §5.5 obs-text
  m0: [200, cat('application/json; x=', Buffer.from([0x80])), ACTIVE],
  // batch t class rescan: an unescaped 0x00 inside a string value (RFC 8259 §7: control characters must be escaped)
  k5: [200, JSON_CT, cat('{"active":true,"sub":"u1","x":"a', Buffer.from([0]), 'b"}')],
  k6: [400, JSON_CT, cat('{"error":"invalid_grant","x":"', Buffer.from([0]), '"}')],
};
export const TOKEN = {
  a0: [200, 'application/json', TOK],
  a1: [200, 'text/plain', TOK],
  a2: [200, null, TOK],
  a3: [200, 'text/html', TOK],
  a4: [400, 'text/plain', ERR],
  a5: [400, null, ERR],
  a6: [400, 'application/json', ERR],
  // second batch: a 200 whose body is an OAuth error object (no access_token)
  a7: [200, 'text/plain', ERR],
  a8: [200, null, ERR],
  a9: [200, 'application/json', ERR],
  // extra (not in the brief): a0..a3 with a JWT-shaped access token (TOK2) that is not a substring of any request URL.
  // With "t", a0 is no control in two lanes: python's admin guard refuses to send when the bearer text occurs in the URL
  // (`IN_URL`, _internal/admin_guard.py) and "t" occurs in every `http://…` URL; php refuses a token lcobucci cannot
  // parse (`GRANT_ACCESS_NOT_JWT`, src/Internal/BearerToken.php).
  b0: [200, 'application/json', TOK2],
  b1: [200, 'text/plain', TOK2],
  b2: [200, null, TOK2],
  b3: [200, 'text/html', TOK2],
  // batch r
  r0: [200, JSON_CT, TOK2],
  r1: [200, JSON_CT, b(`{${TOKF},"error":"invalid_grant","error":""}`)],
  r2: [200, JSON_CT, b(`{"access_token":"${JA}","token_type":"Bearer","expires_in":60,"access_token":"${JB}"}`)],
  r3: [400, JSON_CT, ERR_BAD],
  r4: [200, JSON_CT, cat(`{${TOKF},"x":"`, BAD, '"}')],
  r5: [400, JSON_CT, ERR_TWICE],
  r6: [200, JSON_CT, b(`{${TOKF},"o":{"a":1,"a":2}}`)],
  r7: [200, 'text/plain', NOT_JSON],
  r8: [200, JSON_CT, NOT_JSON],
  r9: [200, CT_A0, TOK2],
  t1: [200, CT_VT, TOK2],
  t2: [200, CT_FF, TOK2],
  w1: [200, JSON_CT, b(`{${TOKF},"${BS}u0065rror":"invalid_grant"}`)],
  w2: [200, JSON_CT, b(`{"access_token":"${JA}","token_type":"Bearer","expires_in":60,"${BS}u0061ccess_token":"${JB}"}`)],
  w3: [200, JSON_CT, b(`{${TOKF},"error":"","error":"invalid_grant"}`)],
  x1: [400, JSON_CT, UNPAIRED],
  // batch r follow-up
  y1: [200, 'text/plain', cat(`{${TOKF},"x":"`, BAD, '"}')],
  y2: [200, 'text/plain', b(`{${TOKF},"o":{"a":1,"a":2}}`)],
  y3: [400, JSON_CT, ERR_DUP_X],
  y4: [200, JSON_CT, b(`{${TOKF},"p":{"a":1},"q":[{"a":2},{"a":3}]}`)],
  // batch r rescan
  e1: [200, JSON_CT, cat(BOM, `{${TOKF},"zq9name":1,"zq9name":2}`)],
  e2: [400, JSON_CT, cat(BOM, ERR_TWICE)],
  e3: [200, 'text/plain', ERR_SUR_VAL],
  e4: [200, 'text/plain', b('')],
  e5: [200, 'text/plain', b('"x"')],
  e6: [200, 'application/json;', TOK2],
  e7: [400, JSON_CT, cat(BOM, ERR_ONE)],
  e8: [200, JSON_CT, cat(BOM, TOK2)],
  e9: [200, 'text/plain', ERR_SUR_NAME],
  // batch s E1: an id_token over the 256,000-byte cap (no harness path sends a nonce); g2 is exactly the cap; g3's
  // first segment is not base64url (a lane that decodes before it checks the length fails differently).
  g1: [200, JSON_CT, b(`{${TOKF},"id_token":"${idt(256001)}"}`)],
  g2: [200, JSON_CT, b(`{${TOKF},"id_token":"${idt(256000)}"}`)],
  g3: [200, JSON_CT, b(`{${TOKF},"id_token":"${'!'.repeat(256001)}"}`)],
  // batch s class rescan: UTF-16 without a BOM, little and big endian
  h1: [200, JSON_CT, u16le(TOK2)],
  h2: [400, JSON_CT, u16le(ERR_ONE)],
  h3: [200, JSON_CT, u16be(TOK2)],
  h4: [400, JSON_CT, u16be(ERR_ONE)],
  // batch s class rescan: one 0x00 byte after the JSON value
  h5: [200, JSON_CT, cat(TOK2, Buffer.from([0]))],
  h6: [400, JSON_CT, cat(ERR_ONE, Buffer.from([0]))],
  // batch t: Content-Type sent twice (see m1..m6)
  d1: [200, [JSON_CT, JSON_CT], TOK2],
  d2: [200, [JSON_CT, 'text/plain'], TOK2],
  d3: [200, ['text/plain', JSON_CT], TOK2],
  d4: [200, [JSON_CT, 'application/json; charset=utf-8'], TOK2],
  d5: [400, ['text/plain', JSON_CT], ERR_ONE],
  d6: [200, 'application/json, text/plain', TOK2],
  d7: [200, ['application/json; charset=utf-8', 'text/plain'], TOK2],
  d8: [200, 'application/json; charset=utf-8, text/plain', TOK2],
  d9: [200, 'application/json; x="a,b"', TOK2],
  d0: [200, cat('application/json; x=', Buffer.from([0x80])), TOK2],
  h7: [200, JSON_CT, cat(`{${TOKF},"x":"a`, Buffer.from([0]), 'b"}')],
  h8: [400, JSON_CT, cat('{"error":"invalid_grant","x":"', Buffer.from([0]), '"}')],
  // batch t: n1..n4 grant normally; their admin REST answer (ADMIN below) carries a charset
  n1: [200, JSON_CT, TOK2],
  n2: [200, JSON_CT, TOK2],
  n3: [200, JSON_CT, TOK2],
  n4: [200, JSON_CT, TOK2],
};
// batch t (ruby-admin-rest-charset): the admin REST answer for a cell, instead of `[]` application/json. RFC 8259 §11:
// JSON has no charset parameter and "adding one really has no effect"; §8.1: JSON text exchanged between systems is UTF-8.
const ADMIN_LIST = b('[]');
export const ADMIN = {
  n1: [200, 'application/json; charset=utf-16', ADMIN_LIST], // UTF-8 body, a charset that would misread it
  n2: [200, 'application/json; charset=utf-16le', u16le(ADMIN_LIST)], // UTF-16LE body, labelled as such
  n3: [200, 'application/json; charset=utf-32', ADMIN_LIST],
  n4: [200, 'application/json', u16le(ADMIN_LIST)], // UTF-16LE body, no charset
};

const lane = process.argv[3] ?? '-';

function answer(req, res, status, type, body) {
  if (Array.isArray(type)) {
    // batch t: one Content-Type field line per element, written raw so nothing joins them.
    req.socket.end(cat(
      `HTTP/1.1 ${status} ${http.STATUS_CODES[status]}\r\n`, ...type.map((t) => `Content-Type: ${t}\r\n`),
      `Content-Length: ${body.length}\r\nConnection: close\r\n\r\n`, body,
    ));
    return status;
  }
  if (Buffer.isBuffer(type)) {
    // Node's writeHead refuses 0x0B / 0x0C in a header value: write the whole response on the socket and close it.
    req.socket.end(cat(
      `HTTP/1.1 ${status} ${http.STATUS_CODES[status]}\r\nContent-Type: `, type,
      `\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n`, body,
    ));
    return status;
  }
  const headers = { 'Content-Length': body.length };
  if (type !== null) headers['Content-Type'] = type;
  res.writeHead(status, headers);
  res.end(body);
  return status;
}

const server = http.createServer((req, res) => {
  let form = '';
  req.on('data', (c) => { form += c; });
  req.on('end', () => {
    const path = req.url.split('?')[0];
    const grant = new URLSearchParams(form).get('grant_type');
    let cell = '-';
    let status;
    let authz = '';
    let m;
    if ((m = /^\/realms\/ia([a-z][0-9])\/protocol\/openid-connect\/token\/introspect$/.exec(path)) && INTRO[m[1]]) {
      cell = m[1];
      status = answer(req, res, ...INTRO[cell]);
    } else if ((m = /^\/realms\/ia([a-z][0-9])\/protocol\/openid-connect\/token$/.exec(path)) && TOKEN[m[1]]) {
      cell = m[1];
      status = answer(req, res, ...TOKEN[cell]);
    } else if ((m = /^\/realms\/(ia[a-z][0-9])\/\.well-known\/openid-configuration$/.exec(path))) {
      cell = m[1].slice(2);
      const issuer = `http://${req.headers.host}/realms/${m[1]}`;
      const oc = `${issuer}/protocol/openid-connect`;
      const doc = {
        issuer,
        authorization_endpoint: `${oc}/auth`,
        token_endpoint: `${oc}/token`,
        introspection_endpoint: `${oc}/token/introspect`,
        end_session_endpoint: `${oc}/logout`,
        jwks_uri: `${oc}/certs`,
        response_types_supported: ['code'],
        id_token_signing_alg_values_supported: ['RS256'],
        authorization_response_iss_parameter_supported: true,
      };
      status = answer(req, res, 200, 'application/json', b(JSON.stringify(doc)));
    } else if (path === '/admin/serverinfo' && req.method === 'GET') {
      // php: fschmtt detects the server version (GET /admin/serverinfo, bearer attached) before any admin resource call.
      // The path names no realm, so the cell is the one of the token request before it in this log.
      authz = ` authz=${req.headers.authorization}`;
      status = answer(req, res, 200, 'application/json', b('{"systemInfo":{"version":"26.0.0"}}'));
    } else if ((m = /^\/admin\/realms\/ia([a-z][0-9])(\/.*)?$/.exec(path)) && req.method === 'GET') {
      cell = m[1];
      authz = ` authz=${req.headers.authorization}`;
      if (ADMIN[cell] && !path.endsWith('/count')) status = answer(req, res, ...ADMIN[cell]);
      else status = answer(req, res, 200, 'application/json', b(path.endsWith('/count') ? '0' : '[]'));
    } else {
      status = answer(req, res, 404, 'application/json', b('{}'));
    }
    console.log(`REQ ${lane} ${req.method} ${req.url} grant=${grant} cell=${cell} -> ${status}${authz}`);
  });
});
server.listen(Number(process.argv[2] ?? 0), '127.0.0.1', () => {
  console.log(`IACT_URL=http://127.0.0.1:${server.address().port}`);
});
