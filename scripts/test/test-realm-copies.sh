#!/usr/bin/env sh
# check-realm-copies.mjs — a copy contains the Go core and may only add to it.
# Scratch git repos cover the violations; the last case is this repository.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/../.." && pwd)"
. "$DIR/assert.sh"
GUARD="$DIR/../check-realm-copies.mjs"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

run_at() {
  OUT="$(node "$GUARD" "$1" 2>&1)" && RC=0 || RC=$?
}

commit_repo() {
  git -C "$1" init -q
  git -C "$1" config user.email t@example.com
  git -C "$1" config user.name t
  git -C "$1" config commit.gpgsign false
  git -C "$1" config core.autocrlf false
  git -C "$1" add -A
  git -C "$1" commit -qm seed
}

make_repo() {
  REPO="$TMP/repo"
  rm -rf "$REPO"
  mkdir -p "$REPO/go/testdata"
  cp "$TMP/core.json" "$REPO/go/testdata/it-realm-realm.json"
}

cat > "$TMP/core.json" <<'EOF'
{
  "realm": "it-realm",
  "enabled": true,
  "sslRequired": "none",
  "clients": [
    {
      "clientId": "it-client",
      "secret": "it-secret",
      "protocolMappers": [
        { "name": "it-client-audience", "protocol": "openid-connect" }
      ]
    },
    {
      "clientId": "it-web",
      "secret": "it-web-secret",
      "redirectUris": ["http://localhost/it-callback"],
      "protocolMappers": [
        {
          "name": "it-web-audience",
          "protocol": "openid-connect",
          "config": { "access.token.claim": "true" }
        }
      ]
    }
  ],
  "users": [
    {
      "username": "alice",
      "credentials": [{ "type": "password", "value": "alice-password", "temporary": false }]
    }
  ]
}
EOF

# ── this repository ──────────────────────────────────────────────────────────────────────────
run_at "$ROOT"
assert_eq 0 "$RC" "real repo exits 0 — $OUT"
assert_contains "$OUT" "realm copies: 9 checked against go/testdata/it-realm-realm.json" "summary says 9 checked"
assert_contains "$OUT" "0 violation(s)" "real repo has no violations"

# ── a copy missing a core client ─────────────────────────────────────────────────────────────
make_repo
mkdir -p "$REPO/copies"
node -e 'const fs=require("fs"); const c=JSON.parse(fs.readFileSync(process.argv[1],"utf8")); c.clients=c.clients.filter(x=>x.clientId!=="it-client"); fs.writeFileSync(process.argv[2], JSON.stringify(c));' "$TMP/core.json" "$REPO/copies/it-realm-realm.json"
commit_repo "$REPO"
run_at "$REPO"
assert_eq 1 "$RC" "missing core client exits 1 — $OUT"
assert_contains "$OUT" "copies/it-realm-realm.json" "names the copy that dropped a client"
assert_contains "$OUT" "clients[clientId=it-client]" "names the missing client"
assert_contains "$OUT" "missing" "says missing"

# ── a core scalar differs ────────────────────────────────────────────────────────────────────
make_repo
mkdir -p "$REPO/copies"
node -e 'const fs=require("fs"); const c=JSON.parse(fs.readFileSync(process.argv[1],"utf8")); c.realm="other"; fs.writeFileSync(process.argv[2], JSON.stringify(c));' "$TMP/core.json" "$REPO/copies/it-realm-realm.json"
commit_repo "$REPO"
run_at "$REPO"
assert_eq 1 "$RC" "changed core scalar exits 1 — $OUT"
assert_contains "$OUT" 'differs (core "it-realm", copy "other")' "says differs with both values"

# ── a core protocol mapper inside a client is missing ───────────────────────────────────────
make_repo
mkdir -p "$REPO/copies"
node -e 'const fs=require("fs"); const c=JSON.parse(fs.readFileSync(process.argv[1],"utf8")); const w=c.clients.find(x=>x.clientId==="it-web"); w.protocolMappers=w.protocolMappers.filter(m=>m.name!=="it-web-audience"); fs.writeFileSync(process.argv[2], JSON.stringify(c));' "$TMP/core.json" "$REPO/copies/it-realm-realm.json"
commit_repo "$REPO"
run_at "$REPO"
assert_eq 1 "$RC" "missing core protocol mapper exits 1 — $OUT"
assert_contains "$OUT" "protocolMappers[name=it-web-audience]" "names the missing mapper"

# ── a copy that adds a client and a mapper ───────────────────────────────────────────────────
make_repo
mkdir -p "$REPO/copies"
node -e 'const fs=require("fs"); const c=JSON.parse(fs.readFileSync(process.argv[1],"utf8")); c.clients.push({clientId:"it-public",publicClient:true}); const w=c.clients.find(x=>x.clientId==="it-web"); w.protocolMappers.push({name:"it-web-extra-api-audience",protocol:"openid-connect"}); fs.writeFileSync(process.argv[2], JSON.stringify(c));' "$TMP/core.json" "$REPO/copies/it-realm-realm.json"
commit_repo "$REPO"
run_at "$REPO"
assert_eq 0 "$RC" "additions are allowed — $OUT"
assert_contains "$OUT" "realm copies: 2 checked against go/testdata/it-realm-realm.json" "checks both files"
assert_contains "$OUT" "0 violation(s)" "additions are not violations"

# ── a scalar array is missing a core value ───────────────────────────────────────────────────
make_repo
mkdir -p "$REPO/copies"
node -e 'const fs=require("fs"); const c=JSON.parse(fs.readFileSync(process.argv[1],"utf8")); const w=c.clients.find(x=>x.clientId==="it-web"); w.redirectUris=[]; fs.writeFileSync(process.argv[2], JSON.stringify(c));' "$TMP/core.json" "$REPO/copies/it-realm-realm.json"
commit_repo "$REPO"
run_at "$REPO"
assert_eq 1 "$RC" "scalar array missing a core value exits 1 — $OUT"
assert_contains "$OUT" "redirectUris" "names the scalar array"
assert_contains "$OUT" 'missing (core "http://localhost/it-callback", copy <absent>)' "says that value is missing"

# ── core file is not in the tree ─────────────────────────────────────────────────────────────
REPO="$TMP/repo"
rm -rf "$REPO"
mkdir -p "$REPO/a" "$REPO/b"
cp "$TMP/core.json" "$REPO/a/it-realm-realm.json"
cp "$TMP/core.json" "$REPO/b/it-realm-realm.json"
commit_repo "$REPO"
run_at "$REPO"
assert_eq 2 "$RC" "core missing exits 2 — $OUT"
assert_contains "$OUT" "core missing: go/testdata/it-realm-realm.json" "says the core is missing"

# ── only one tracked file ────────────────────────────────────────────────────────────────────
make_repo
commit_repo "$REPO"
run_at "$REPO"
assert_eq 2 "$RC" "one file exits 2 — $OUT"
assert_contains "$OUT" "found 1 file(s), need at least 2" "says fewer than 2 files"

# ── a tracked file is not valid JSON ─────────────────────────────────────────────────────────
make_repo
mkdir -p "$REPO/copies"
printf '%s\n' '{' > "$REPO/copies/it-realm-realm.json"
commit_repo "$REPO"
run_at "$REPO"
assert_eq 2 "$RC" "invalid JSON exits 2 — $OUT"
assert_contains "$OUT" "invalid JSON: copies/it-realm-realm.json" "says which file is not JSON"

assert_report
