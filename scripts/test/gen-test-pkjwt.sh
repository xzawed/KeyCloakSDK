#!/usr/bin/env bash
# Test-only private_key_jwt keys for the SDKs' client-assertion tests. Usage: scripts/test/gen-test-pkjwt.sh <out-dir>
#   rsa2048.pem · rsa1024.pem · ec-p256.pem · ec-p384.pem · ec-p521.pem  — unencrypted PKCS#8 (the accepted form)
#   rsa2048-pkcs1.pem (PKCS#1 "RSA PRIVATE KEY") · rsa2048-encrypted.pem (encrypted PKCS#8) — forms the SDKs reject
#   rsa2048-pub.pem · ec-p256-pub.pem — SubjectPublicKeyInfo of the matching keys (to verify a signed assertion)
# Private keys are written with the marker "TESTING KEY" instead of "PRIVATE KEY" (as gen-test-tls.sh does) so secret
# scanners do not report committed test keys; tests swap the marker back before use.
set -euo pipefail
out=${1:?usage: gen-test-pkjwt.sh <out-dir>}
mkdir -p "$out"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
command -v cygpath >/dev/null && tmp=$(cygpath -m "$tmp")
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$tmp/rsa2048.pem"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:1024 -out "$tmp/rsa1024.pem"
for c in 256 384 521; do openssl genpkey -algorithm EC -pkeyopt "ec_paramgen_curve:P-$c" -out "$tmp/ec-p$c.pem"; done
openssl pkey -in "$tmp/rsa2048.pem" -traditional -out "$tmp/rsa2048-pkcs1.pem"
openssl pkcs8 -topk8 -in "$tmp/rsa2048.pem" -v2 aes-256-cbc -passout pass:keycloaksdk-test -out "$tmp/rsa2048-encrypted.pem"
openssl pkey -in "$tmp/rsa2048.pem" -pubout -out "$out/rsa2048-pub.pem"
openssl pkey -in "$tmp/ec-p256.pem" -pubout -out "$out/ec-p256-pub.pem"
for n in rsa2048 rsa1024 ec-p256 ec-p384 ec-p521 rsa2048-pkcs1 rsa2048-encrypted; do
  sed 's/PRIVATE KEY/TESTING KEY/' "$tmp/$n.pem" > "$out/$n.pem"
done
