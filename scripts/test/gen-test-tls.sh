#!/usr/bin/env bash
# Test-only TLS material for the SDKs' mTLS tests: a CA, a server certificate for localhost/127.0.0.1 and a
# client certificate, EC P-256, keys in PKCS#8. Usage: scripts/test/gen-test-tls.sh <out-dir>
# Private keys are written with the marker "TESTING KEY" instead of "PRIVATE KEY" (Go's net/http testcert does
# the same) so secret scanners do not report committed test keys; tests swap the marker back before use.
set -euo pipefail
out=${1:?usage: gen-test-tls.sh <out-dir>}
mkdir -p "$out"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
command -v cygpath >/dev/null && tmp=$(cygpath -m "$tmp")   # Git Bash: native openssl + MSYS_NO_PATHCONV below
days=10950
key() { openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$tmp/$1.key"; }
key ca; key server; key client
MSYS_NO_PATHCONV=1 openssl req -x509 -new -key "$tmp/ca.key" -days "$days" -subj "/CN=keycloaksdk-test-ca" \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" -out "$tmp/ca.pem"
leaf() { # name cn ext
  MSYS_NO_PATHCONV=1 openssl req -new -key "$tmp/$1.key" -subj "/CN=$2" -out "$tmp/$1.csr"
  printf '%s\n' "$3" > "$tmp/$1.ext"
  openssl x509 -req -in "$tmp/$1.csr" -CA "$tmp/ca.pem" -CAkey "$tmp/ca.key" -set_serial "0x$(openssl rand -hex 8)" \
    -days "$days" -extfile "$tmp/$1.ext" -out "$tmp/$1.pem"
}
leaf server localhost "basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=serverAuth
subjectAltName=DNS:localhost,IP:127.0.0.1"
leaf client keycloaksdk-test-client "basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=clientAuth"
for n in ca server client; do cp "$tmp/$n.pem" "$out/$n.pem"; done
for n in server client; do sed 's/PRIVATE KEY/TESTING KEY/' "$tmp/$n.key" > "$out/$n-key.pem"; done
echo "wrote $out: ca.pem server.pem server-key.pem client.pem client-key.pem"
