#!/usr/bin/env sh
# 네 레인(dotnet · php · ruby · rust) **게시 바이트 출처 증명** 오라클의 자가테스트 — 머리 주석은 scripts/check-published-provenance.mjs.
#
# ⚠️ **네트워크를 쓰지 않는다.** 가드의 `--base=<디렉터리>` 가 URL 을 `<base>/<호스트>/<경로>` 로 읽고, 미러 태그 목록은
# 그 아래 git 저장소에 ls-remote 한다. 실제 네트워크는 주간 `published-floor.yml` 이 지나간다(required 밖).
# 테스트의 무게는 (1) 증명 없는 파일 하나를 잡는가 (2) 0 개를 훑고 통과하지 않는가 (3) 고정값 넷을 검증기에 실제로 넘기는가
# (4) 안내서가 적은 경계가 가드의 경계와 같은가 에 있다.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
GUARD="$DIR/../check-published-provenance.mjs"
ROOTDIR="$(cd "$DIR/../.." && pwd)"

FIX="$(mktemp -d)"
trap 'rm -rf "$FIX"' EXIT

# ── 픽스처: zip 작성기(nupkg · zipball) — STORED/DEFLATE 를 번갈아, 아카이브 주석(zipball 은 커밋 SHA 를 싣는다)까지 ─────────
MKZIP="$FIX/mkzip.mjs"
cat > "$MKZIP" <<'EOF'
import { writeFileSync } from 'node:fs'
import { deflateRawSync } from 'node:zlib'
const [out, ...specs] = process.argv.slice(2)
const T = new Int32Array(256).map((_, n) => { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; return c })
const crc = (b) => { let c = -1; for (const x of b) c = T[(c ^ x) & 0xff] ^ (c >>> 8); return (c ^ -1) >>> 0 }
const L = [], C = []; let off = 0
specs.forEach((s, i) => {
  const eq = s.indexOf('='); const name = Buffer.from(s.slice(0, eq)); const data = Buffer.from(s.slice(eq + 1))
  const m = i % 2 ? 8 : 0; const body = m ? deflateRawSync(data) : data
  const h = Buffer.alloc(30); h.writeUInt32LE(0x04034b50, 0); h.writeUInt16LE(20, 4); h.writeUInt16LE(m, 8)
  h.writeUInt32LE(crc(data), 14); h.writeUInt32LE(body.length, 18); h.writeUInt32LE(data.length, 22); h.writeUInt16LE(name.length, 26)
  const c = Buffer.alloc(46); c.writeUInt32LE(0x02014b50, 0); c.writeUInt16LE(20, 4); c.writeUInt16LE(20, 6); c.writeUInt16LE(m, 10)
  c.writeUInt32LE(crc(data), 16); c.writeUInt32LE(body.length, 20); c.writeUInt32LE(data.length, 24); c.writeUInt16LE(name.length, 28); c.writeUInt32LE(off, 42)
  L.push(h, name, body); C.push(c, name); off += 30 + name.length + body.length
})
const cd = Buffer.concat(C); const cmt = Buffer.from('0123456789abcdef0123456789abcdef01234567')
const e = Buffer.alloc(22); e.writeUInt32LE(0x06054b50, 0); e.writeUInt16LE(specs.length, 8); e.writeUInt16LE(specs.length, 10)
e.writeUInt32LE(cd.length, 12); e.writeUInt32LE(off, 16); e.writeUInt16LE(cmt.length, 20)
writeFileSync(out, Buffer.concat([...L, cd, e, cmt]))
EOF

# ── 픽스처: 가짜 검증기 — 실제 gh 처럼 다이제스트로 증명을 찾고, 고정값 넷 · --deny-self-hosted-runners · --format json 이 다
# 와야 판정한다. 받은 argv 를 argv.log 에 한 줄씩 남긴다(고정값이 **실제로 넘어갔는지**를 출력이 아니라 입력으로 단언한다).
FAKE="$FIX/fake-gh.mjs"
cat > "$FAKE" <<'EOF'
import { readFileSync, appendFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
const a = process.argv.slice(2)
appendFileSync(new URL('./argv.log', import.meta.url), `${a.map((x, i) => (i === 2 ? x.replace(/\\/g, '/').replace(/^.*kcsdk-prov-[^/]+\//, '<tmp>/') : x)).join(' ')}\n`)
if (a[0] !== 'attestation' || a[1] !== 'verify') { console.error(`fake gh: unexpected ${a.join(' ')}`); process.exit(64) }
const opt = (n) => { const i = a.indexOf(n); return i >= 0 ? a[i + 1] : undefined }
for (const n of ['--repo', '--signer-workflow', '--source-ref', '--source-digest']) if (!opt(n)) { console.error(`fake gh: ${n} 가 없다`); process.exit(64) }
if (!a.includes('--deny-self-hosted-runners')) { console.error('fake gh: --deny-self-hosted-runners 가 없다'); process.exit(64) }
if (opt('--format') !== 'json') { console.error('fake gh: --format json 이 없다'); process.exit(64) }
const sha = createHash('sha256').update(readFileSync(a[2])).digest('hex')
const db = JSON.parse(readFileSync(new URL('./db.json', import.meta.url), 'utf8'))
const list = db[sha] ?? []
if (list.length === 0) { console.error('Error: no attestations found'); process.exit(1) }
const hit = list.find((e) => `${opt('--repo')}/${e.workflow}` === opt('--signer-workflow') && e.ref === opt('--source-ref') && e.digest === opt('--source-digest'))
if (!hit) { console.error('Error: verifying with issuer "sigstore.dev"'); process.exit(1) }
// `lie` 는 0 으로 끝나되 엉뚱한 주체를 싣는 검증기다(가드가 종료 코드만 믿는지 재는 대조군).
const subj = hit.lie ? '0'.repeat(64) : sha
console.log(JSON.stringify([{ verificationResult: { statement: { subject: [{ name: 'x', digest: { sha256: subj } }] } } }]))
EOF

# ── 픽스처: 저장소(태그가 커밋을 소유한다) ─────────────────────────────────────────────────────
R="$FIX/repo"
mkdir -p "$R"; git -C "$R" init -q 2>/dev/null
git -C "$R" -c user.email=t@t -c user.name=t commit -q --allow-empty -m a
for t in dotnet-v9.9.0 php-v9.9.0 ruby-v9.9.0 rust-v9.9.0; do git -C "$R" tag "$t"; done
C="$(git -C "$R" rev-parse 'dotnet-v9.9.0^{commit}')"

# ── 픽스처: 레지스트리 트리(`<base>/<호스트>/<경로>`) ──────────────────────────────────────────
mkbase() { # mkbase <base> — 네 레인에 9.9.0 하나씩(dotnet 은 1.0.7 도 — 경계 미만)
  b="$1"
  n="$b/api.nuget.org/v3-flatcontainer/xzawed.keycloak.sdk"; mkdir -p "$n/9.9.0" "$n/1.0.7"
  printf '{"versions":["1.0.7","9.9.0"]}' > "$n/index.json"
  node "$MKZIP" "$n/9.9.0/xzawed.keycloak.sdk.9.9.0.nupkg" 'Xzawed.Keycloak.Sdk.nuspec=<package/>' \
    'lib/net8.0/Xzawed.Keycloak.Sdk.dll=dll-net8' 'lib/net10.0/Xzawed.Keycloak.Sdk.dll=dll-net10' '.signature.p7s=sig'
  node "$MKZIP" "$n/1.0.7/xzawed.keycloak.sdk.1.0.7.nupkg" 'lib/net8.0/Xzawed.Keycloak.Sdk.dll=old-dll'
  m="$b/github.com/xzawed/keycloak-sdk-php"; mkdir -p "$m"; git -C "$m" init -q 2>/dev/null
  git -C "$m" -c user.email=t@t -c user.name=t commit -q --allow-empty -m m; git -C "$m" tag v9.9.0
  z="$b/codeload.github.com/xzawed/keycloak-sdk-php/zip/refs/tags"; mkdir -p "$z"
  node "$MKZIP" "$z/v9.9.0" 'keycloak-sdk-php-9.9.0/composer.json={"name":"xzawed/keycloak-sdk"}' \
    'keycloak-sdk-php-9.9.0/src/A.php=<?php // a' 'keycloak-sdk-php-9.9.0/src/Sub/B.php=<?php // b' \
    'keycloak-sdk-php-9.9.0/README.md=readme' 'keycloak-sdk-php-9.9.0/tests/T.php=<?php // t'
  mkdir -p "$b/rubygems.org/api/v1/versions" "$b/rubygems.org/downloads"
  printf '[{"number":"9.9.0","platform":"ruby"}]' > "$b/rubygems.org/api/v1/versions/keycloak-sdk.json"
  printf 'gem-bytes' > "$b/rubygems.org/downloads/keycloak-sdk-9.9.0.gem"
  mkdir -p "$b/crates.io/api/v1/crates/keycloak-sdk" "$b/static.crates.io/crates/keycloak-sdk"
  printf '{"versions":[{"num":"9.9.0"}],"meta":{"next_page":null}}' > "$b/crates.io/api/v1/crates/keycloak-sdk/versions"
  printf 'crate-bytes' > "$b/static.crates.io/crates/keycloak-sdk/keycloak-sdk-9.9.0.crate"
}
B="$FIX/base"; mkbase "$B"

sha_s() { printf '%s' "$1" | sha256sum | cut -d' ' -f1; }
ent() { printf '{"workflow":".github/workflows/%s-release.yml","ref":"refs/tags/%s-v9.9.0","digest":"%s"%s}' "$1" "$1" "${2:-$C}" "${3:-}"; }
# db <제외할 내용…> — 모든 픽스처 파일을 자기 레인 · 태그 · 커밋으로 증명한 표(인자로 준 내용은 뺀다)
db() {
  _j='{'; _sep=''
  for _p in 'dotnet|dll-net8' 'dotnet|dll-net10' 'php|{"name":"xzawed/keycloak-sdk"}' 'php|<?php // a' 'php|<?php // b' \
            'ruby|gem-bytes' 'rust|crate-bytes'; do
    _l="${_p%%|*}"; _c="${_p#*|}"; _skip=0
    for _x in "$@"; do [ "$_x" = "$_c" ] && _skip=1; done
    [ "$_skip" = 1 ] && continue
    _j="$_j$_sep\"$(sha_s "$_c")\":[$(ent "$_l")]"; _sep=','
  done
  printf '%s}' "$_j" > "$FIX/db.json"
}
run() { # run [인자…] → "<종료 코드>|<출력>"
  : > "$FIX/argv.log"
  _o="$(env -u GITHUB_REPOSITORY node "$GUARD" "--root=$R" "--base=$B" --repo=o/r "--gh=$FAKE" "$@" 2>&1)" && _c=0 || _c=$?
  printf '%s|%s' "$_c" "$_o"
}

# ── 전부 증명됨 → 통과 ─────────────────────────────────────────────────────────────────────
db
_r="$(run)"
assert_eq "0" "${_r%%|*}" "[증명] 네 레인의 파일이 전부 자기 워크플로 · 태그 · 커밋으로 증명되면 통과한다 — 출력: ${_r#*|}"
assert_contains "$_r" "dotnet 9.9.0 — 2개 파일 증명 일치" "[dotnet] nupkg 가 아니라 그 안의 DLL 둘을 잰다"
assert_contains "$_r" "php 9.9.0 — 3개 파일 증명 일치" "[php] composer.json + src/**/*.php 셋을 잰다(README · tests 는 아니다)"
assert_contains "$_r" "ruby 9.9.0 — 1개 파일" "[ruby] gem 을 잰다"
assert_contains "$_r" "rust 9.9.0 — 1개 파일" "[rust] crate 를 잰다"
assert_contains "$_r" "증명 대조 7개 파일(dotnet 2 · php 3 · ruby 1 · rust 1)" "[증명] 레인별 개수를 요약한다"
# 경계 미만은 건너뛰고 밝힌다 — 1.0.7 의 DLL 은 표에 없는데도 통과했다.
assert_contains "$_r" "skip dotnet 1.0.7 — 증명 경계 1.1.0 미만" "[경계] dotnet 1.0.7 은 경계 미만으로 건너뛴다"

# ── 고정값 넷이 **검증기 입력에** 실제로 있다 — 출력이 아니라 argv 를 본다 ────────────────────────────
_argv="$(cat "$FIX/argv.log")"
assert_contains "$_argv" "attestation verify <tmp>/lib/net8.0/Xzawed.Keycloak.Sdk.dll --repo o/r --signer-workflow o/r/.github/workflows/dotnet-release.yml --source-ref refs/tags/dotnet-v9.9.0 --source-digest $C --deny-self-hosted-runners --format json" \
  "[고정] dotnet DLL 을 그 레인의 서명자 · 태그 · 태그 커밋으로 잰다(argv 그대로)"
assert_contains "$_argv" "attestation verify <tmp>/src/Sub/B.php --repo o/r --signer-workflow o/r/.github/workflows/php-release.yml --source-ref refs/tags/php-v9.9.0 --source-digest $C --deny-self-hosted-runners --format json" \
  "[고정] php 파일을 php-release.yml · php-v 태그(미러의 v 태그가 아니라)로 잰다"
assert_contains "$_argv" "--signer-workflow o/r/.github/workflows/ruby-release.yml --source-ref refs/tags/ruby-v9.9.0 --source-digest $C" "[고정] ruby"
assert_contains "$_argv" "--signer-workflow o/r/.github/workflows/rust-release.yml --source-ref refs/tags/rust-v9.9.0 --source-digest $C" "[고정] rust"
assert_eq "7" "$(grep -c . "$FIX/argv.log")" "[고정] 검증기 호출이 파일 수와 같다(README · tests · 경계 미만 DLL 은 부르지 않는다)"

# ── 음성: 파일 하나가 증명이 없다 ─────────────────────────────────────────────────────────────
db 'dll-net10'
_r="$(run)"
assert_eq "1" "${_r%%|*}" "[음성] DLL 하나가 증명이 없으면 실패한다"
assert_contains "$_r" "attestation-failed" "[음성] 이름이 attestation-failed 다"
assert_contains "$_r" "dotnet 9.9.0 lib/net10.0/Xzawed.Keycloak.Sdk.dll" "[음성] 어느 DLL 인지 짚는다"
assert_contains "$_r" "no attestations found" "[음성] 이유가 「증명 없음」 이다 — 표를 못 읽어 나는 실패와 가른다"
db '<?php // b'
_r="$(run)"
assert_eq "1" "${_r%%|*}" "[음성] 미러가 증명 없는 php 파일 하나를 실으면 실패한다"
assert_contains "$_r" "php 9.9.0 src/Sub/B.php" "[음성] 어느 php 파일인지 짚는다"

# ── 음성: 태그 커밋이 다르다(다른 소스에서 증명됐다) ──────────────────────────────────────────
db
sed "s/$C/0000000000000000000000000000000000000000/g" "$FIX/db.json" > "$FIX/db2.json"; mv "$FIX/db2.json" "$FIX/db.json"
_r="$(run --lang=ruby)"
assert_eq "1" "${_r%%|*}" "[음성] 태그의 커밋과 다른 소스의 증명이면 실패한다"
assert_contains "$_r" "verifying with issuer" "[음성] 증명은 찾았는데 고정값이 다르다로 실패한다"
# 태그가 이 체크아웃에 없으면 고정할 소스가 없다.
db
git -C "$R" tag -d rust-v9.9.0 >/dev/null
_r="$(run --lang=rust)"
assert_eq "1" "${_r%%|*}" "[음성] 태그가 없으면 실패한다"
assert_contains "$_r" "attest-no-tag-commit" "[음성] 이름이 attest-no-tag-commit 다"
git -C "$R" tag rust-v9.9.0 "$C"

# ── 음성: 검증기가 0 으로 끝났는데 결과가 이 바이트를 싣지 않는다 ─────────────────────────────────────
printf '{"%s":[%s]}' "$(sha_s gem-bytes)" "$(ent ruby "$C" ',"lie":true')" > "$FIX/db.json"
_r="$(run --lang=ruby)"
assert_eq "1" "${_r%%|*}" "[음성] 종료 코드 0 만으로 통과하지 않는다"
assert_contains "$_r" "attest-unconfirmed" "[음성] 이름이 attest-unconfirmed 다"

# ── 음성: 검증기를 못 띄운다 · 저장소를 모른다 ─────────────────────────────────────────────────
db
_o="$(env -u GITHUB_REPOSITORY node "$GUARD" "--root=$R" "--base=$B" --repo=o/r "--gh=$FIX/no-such-gh" 2>&1)" && _c=0 || _c=$?
assert_eq "1" "$_c" "[음성] 검증기를 실행하지 못하면 실패한다"
assert_contains "$_o" "attest-tool-unavailable" "[음성] 이름이 attest-tool-unavailable 다"
_o="$(env -u GITHUB_REPOSITORY node "$GUARD" "--root=$R" "--base=$B" "--gh=$FAKE" 2>&1)" && _c=0 || _c=$?
assert_eq "1" "$_c" "[음성] --repo 도 GITHUB_REPOSITORY 도 없으면 실패한다"
assert_contains "$_o" "no-repo" "[음성] 이름이 no-repo 다"

# ── 공허 ───────────────────────────────────────────────────────────────────────────────────
# 전부 경계 미만이면 「증명 일치」 가 아니다. rust 하나만 1.2.0(경계 1.2.1 미만) 으로 둔다.
BV="$FIX/base-old"; mkdir -p "$BV/crates.io/api/v1/crates/keycloak-sdk"
printf '{"versions":[{"num":"1.2.0"},{"num":"0.1.0-rc.1"}],"meta":{"next_page":null}}' > "$BV/crates.io/api/v1/crates/keycloak-sdk/versions"
_o="$(env -u GITHUB_REPOSITORY node "$GUARD" "--root=$R" "--base=$BV" --repo=o/r "--gh=$FAKE" --lang=rust 2>&1)" && _c=0 || _c=$?
assert_eq "1" "$_c" "[공허] 잴 판이 하나도 없으면 실패한다"
assert_contains "$_o" "vacuous-attest" "[공허] 이름이 vacuous-attest 다"
assert_contains "$_o" "skip rust 1.2.0 — 증명 경계 1.2.1 미만" "[경계] rust 1.2.0 은 증명이 없는 판으로 건너뛴다"
assert_contains "$_o" "note rust — 경계 1.2.1 이상인 판이 아직 없다" "[경계] 레인 단위로는 메모다"
# 다른 레인이 증명되면 rust 의 메모는 실패가 아니다(오늘의 실제 모양).
cp -r "$BV/crates.io" "$B/"; db
_r="$(run)"
assert_eq "0" "${_r%%|*}" "[경계] rust 에 잴 판이 없어도 다른 레인이 증명되면 통과한다"
assert_contains "$_r" "note rust — 경계 1.2.1" "[경계] 그 사실을 메모로 밝힌다"
printf '{"versions":[{"num":"9.9.0"}],"meta":{"next_page":null}}' > "$B/crates.io/api/v1/crates/keycloak-sdk/versions"
# nupkg 에 DLL 이 0 개 · zipball 에 src 가 0 개면 그 판은 공허다.
node "$MKZIP" "$B/api.nuget.org/v3-flatcontainer/xzawed.keycloak.sdk/9.9.0/xzawed.keycloak.sdk.9.9.0.nupkg" 'Xzawed.Keycloak.Sdk.nuspec=<package/>'
_r="$(run --lang=dotnet)"
assert_eq "1" "${_r%%|*}" "[공허] DLL 이 없는 nupkg 는 실패한다"
assert_contains "$_r" "vacuous-artifact" "[공허] 이름이 vacuous-artifact 다"
node "$MKZIP" "$B/codeload.github.com/xzawed/keycloak-sdk-php/zip/refs/tags/v9.9.0" 'keycloak-sdk-php-9.9.0/composer.json={"name":"xzawed/keycloak-sdk"}'
_r="$(run --lang=php)"
assert_eq "1" "${_r%%|*}" "[공허] src 가 없는 zipball 은 실패한다"
assert_contains "$_r" "vacuous-artifact" "[공허] php 도 vacuous-artifact 다"
# 판 목록이 사라지면(좌표가 바뀌면) 통과로 읽지 않는다.
rm -f "$B/rubygems.org/api/v1/versions/keycloak-sdk.json"
_r="$(run --lang=ruby)"
assert_eq "1" "${_r%%|*}" "[공허] 판 목록이 404 면 실패한다"
assert_contains "$_r" "no-version-list" "[공허] 이름이 no-version-list 다"

# ── CI 와 같은 호출 — published-floor.yml 은 인자 없이 부른다: 루트는 작업 디렉터리, 레지스트리는 진짜 URL, 저장소는
# GITHUB_REPOSITORY, 검증기는 PATH 의 gh. 위 사례의 `--base` · `--repo` · `--gh` 는 그 기본값을 안 지난다(등록부
# selftests-miss-the-real-callsite) — net-stub 으로 fetch · gh 만, git 의 미러 URL 은 insteadOf 로만 바꾸고 argv 는 CI 그대로.
. "$DIR/net-stub.sh"
B2="$FIX/net"; mkbase "$B2"; db
_mirror="$(cd "$B2/github.com/xzawed/keycloak-sdk-php" && { pwd -W 2>/dev/null || pwd; })"
: > "$FIX/net.log"; : > "$FIX/argv.log"
_o="$(cd "$R" && GITHUB_REPOSITORY=o/r STUB_FETCH="$B2" STUB_GH="$FAKE" STUB_LOG="$FIX/net.log" NODE_OPTIONS="$NET_STUB_IMPORT" \
  GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0="url.$_mirror.insteadOf" GIT_CONFIG_VALUE_0=https://github.com/xzawed/keycloak-sdk-php \
  node "$GUARD" 2>&1)" && _c=0 || _c=$?
assert_eq "0" "$_c" "[CI 호출] 인자 없이(기본 루트 · 진짜 URL · GITHUB_REPOSITORY · gh) 통과한다 — 출력: $_o"
assert_contains "$(cat "$FIX/net.log")" "fetch https://api.nuget.org/v3-flatcontainer/xzawed.keycloak.sdk/index.json" "[CI 호출] 기본 dotnet 판 목록이 nuget 이다"
assert_contains "$(cat "$FIX/net.log")" "fetch https://codeload.github.com/xzawed/keycloak-sdk-php/zip/refs/tags/v9.9.0" "[CI 호출] 기본 php 바이트가 미러 태그 zipball 이다"
assert_contains "$(cat "$FIX/net.log")" "fetch https://static.crates.io/crates/keycloak-sdk/keycloak-sdk-9.9.0.crate" "[CI 호출] 기본 rust 바이트가 static.crates.io 다"
assert_contains "$(cat "$FIX/net.log")" "gh attestation verify" "[CI 호출] 기본 검증기가 PATH 의 gh 다"
assert_contains "$(cat "$FIX/net.log")" "--repo o/r --signer-workflow o/r/" "[CI 호출] 저장소를 GITHUB_REPOSITORY 에서 읽는다"
WF_PF="$DIR/../../.github/workflows/published-floor.yml"
assert_eq 'node scripts/check-published-provenance.mjs' "$(ci_call "$WF_PF" check-published-provenance.mjs)" \
  "[CI 호출] published-floor.yml 이 이 절과 같은 argv(인자 없음)로 부른다"
assert_eq '' "$(ci_job_wd "$WF_PF" check-published-provenance.mjs)" "[CI 호출] 그 잡에 working-directory 가 없다"

# ── 안내서의 경계 = 가드의 경계 ──────────────────────────────────────────────────────────────
# docs/guides/verifying-releases.md 가 「since X」 · 「before X」(경계 = X) · 「after X」(경계 = X 의 다음 패치) 로 적은 판이,
# 그 SDK 의 「At a glance」 행과 그 절 **어디서든** 가드의 FIRST_ATTESTED 와 같아야 한다. JVM(Java · Kotlin)은
# check-published-jvm-floor.mjs 의 상수와 대조한다. 경계가 하나도 안 적혔으면 빈 값이라 운다(공허 방지).
GUIDE="$ROOTDIR/docs/guides/verifying-releases.md"
const_of() { # const_of <스크립트> <레인> → FIRST_ATTESTED 의 그 값
  grep -oE 'FIRST_ATTESTED = \{[^}]*\}' "$1" | grep -oE "$2: '[0-9.]+'" | grep -oE '[0-9]+\.[0-9]+\.[0-9]+'
}
doc_bounds() { # doc_bounds <문서> <표 라벨> <절 제목 접두> → 적힌 경계들(정렬 · 중복 없음, 공백 구분)
  { awk -v l="$2" '/^## At a glance/{t=1; next} t && /^## /{t=0} t && index($0, "| " l " |") == 1' "$1"
    awk -v h="## $3" 'index($0, h) == 1 {s=1; next} s && /^## /{s=0} s' "$1"
  } | grep -oE '(since|before|after) [0-9]+\.[0-9]+\.[0-9]+' \
    | awk '{ split($2, v, "."); if ($1 == "after") v[3]++; print v[1] "." v[2] "." v[3] }' | sort -u | tr '\n' ' ' | sed 's/ *$//'
}
JVM="$DIR/../check-published-jvm-floor.mjs"
assert_eq "$(const_of "$JVM" java)" "$(const_of "$JVM" kotlin)" "[안내서] JVM 두 레인의 경계가 같다(안내서는 한 행에 적는다)"
assert_eq "$(const_of "$JVM" java)" "$(doc_bounds "$GUIDE" 'Java · Kotlin' 'Java and Kotlin')" "[안내서] Java · Kotlin 의 경계가 jvm-floor 의 FIRST_ATTESTED 와 같다"
assert_eq "$(const_of "$GUARD" dotnet)" "$(doc_bounds "$GUIDE" '.NET' '.NET')" "[안내서] .NET 의 경계가 FIRST_ATTESTED 와 같다"
assert_eq "$(const_of "$GUARD" php)" "$(doc_bounds "$GUIDE" 'PHP' 'PHP')" "[안내서] PHP 의 경계가 FIRST_ATTESTED 와 같다"
assert_eq "$(const_of "$GUARD" ruby)" "$(doc_bounds "$GUIDE" 'Ruby' 'Ruby')" "[안내서] Ruby 의 경계가 FIRST_ATTESTED 와 같다"
assert_eq "$(const_of "$GUARD" rust)" "$(doc_bounds "$GUIDE" 'Rust' 'Rust')" "[안내서] Rust 의 경계가 FIRST_ATTESTED 와 같다(「after 1.2.0」 = 1.2.1)"
# 대조 — 같은 판정을 결함 있는 사본에 태운다.
printf '## At a glance\n\n| SDK | a |\n|---|---|\n| Ruby | since 1.5.0 |\n\n## Ruby — x\n\nversions before 1.4.0 have none.\n' > "$FIX/g1.md"
assert_eq "1.4.0 1.5.0" "$(doc_bounds "$FIX/g1.md" Ruby Ruby)" "[대조] 표와 절이 다른 경계를 말하면 둘 다 나와 상수와 갈린다"
printf '## At a glance\n\n| Rust | after 1.2.0 |\n| Ruby | since 9.9.9 |\n' > "$FIX/g2.md"
assert_eq "1.2.1" "$(doc_bounds "$FIX/g2.md" Rust Rust)" "[대조] after 는 다음 패치로 읽고 다른 행은 섞지 않는다"
assert_eq "" "$(doc_bounds "$FIX/g2.md" PHP PHP)" "[대조] 경계를 안 적은 SDK 는 빈 값 — 라이브에서 상수와 갈려 운다"
assert_eq "" "$(const_of "$FIX/g2.md" php)" "[대조] 상수를 못 읽으면 빈 값 — 라이브에서 문서와 갈려 운다"

assert_report
