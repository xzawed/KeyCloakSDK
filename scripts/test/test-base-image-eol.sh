#!/usr/bin/env sh
# check-base-image-eol.mjs 의 자가테스트 — 네트워크 없이(EOL_DATA_DIR · EOL_TODAY) 임시 git 루트에서 잰다.
set -eu
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/assert.sh"
ROOT="$(cd "$DIR/../.." && pwd)"
GUARD="$ROOT/scripts/check-base-image-eol.mjs"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
D="$T/data"; R="$T/repo"

data() { # 제품 json — 지원 중(false) · 날짜 · true 를 섞는다
  rm -rf "$D" && mkdir -p "$D"
  printf '[{"cycle":"3.24","eol":"2028-06-01"},{"cycle":"3.21","eol":"2026-11-01"}]' > "$D/alpine-linux.json"
  printf '[{"cycle":"22","eol":"2027-04-30"}]' > "$D/nodejs.json"
  printf '[{"cycle":"3.9","eol":false},{"cycle":"3.8","eol":true}]' > "$D/apache-maven.json"
  printf '[{"cycle":"21","eol":"2031-09-30"},{"cycle":"17","eol":"2027-10-31"}]' > "$D/eclipse-temurin.json"
  printf '[{"cycle":"1.26","eol":false}]' > "$D/go.json"
}
repo() { # $1.. = "파일|내용" — 임시 루트를 그 Dockerfile 들로 채운다(전형: 별칭 · 플랫폼 인자 · 면제 셋)
  rm -rf "$R" && mkdir -p "$R"
  for spec in "$@"; do
    f="${spec%%|*}"; mkdir -p "$R/$(dirname "$f")"; printf '%b\n' "${spec#*|}" > "$R/$f"
  done
  git -C "$R" init -q && git -C "$R" add -A
}
BASE_GO='apps/go/Dockerfile|FROM --platform=$BUILDPLATFORM golang:1.26-alpine AS build\nFROM build AS test\nFROM alpine:3.24'
BASE_J='apps/java/Dockerfile|FROM maven:3.9-eclipse-temurin-21-alpine AS b\nFROM eclipse-temurin:21-jre-alpine\nFROM node:22-alpine'
EXEMPTS='apps/rust/Dockerfile|FROM rust:1.88-alpine\nFROM mcr.microsoft.com/dotnet/sdk:8.0-alpine\nFROM mcr.microsoft.com/dotnet/aspnet:8.0'
run() { # [추가 인자] → OUT · RC
  OUT="$(EOL_DATA_DIR="$D" EOL_TODAY="${TODAY:-2026-12-16}" node "$GUARD" "$R" "$@" 2>&1)" && RC=0 || RC=$?
}

# 1. 지원 중 · 별칭은 이미지가 아니다 · maven 한 줄은 두 제품
data; repo "$BASE_GO" "$BASE_J" "$EXEMPTS"; run
assert_eq 0 "$RC" "지원 중 → exit 0 ($OUT)"
assert_contains "$OUT" 'FROM 8 줄 · 판정 6 · 면제 3' '별칭 FROM 은 세지 않고 maven 은 두 번 판정한다'

# 2. EOL 이 지난 줄 — 날짜 · true · 당일(≤)
data; repo 'apps/go/Dockerfile|FROM alpine:3.21' "$EXEMPTS"; run
assert_eq 1 "$RC" 'alpine 3.21(2026-11-01) → exit 1'
assert_contains "$OUT" 'apps/go/Dockerfile:1 alpine:3.21' '자리와 이미지를 말한다'
data; repo 'a/Dockerfile|FROM maven:3.8-eclipse-temurin-21-alpine' "$EXEMPTS"; run
assert_eq 1 "$RC" 'eol:true(날짜 없음) → exit 1'
data; repo 'a/Dockerfile|FROM maven:3.9-eclipse-temurin-17-alpine' "$EXEMPTS"; TODAY=2027-10-31 run
assert_eq 1 "$RC" 'maven 줄의 temurin 주기도 판정한다(EOL 당일)'
TODAY=2027-10-30 run
assert_eq 0 "$RC" "EOL 전날 → exit 0 ($OUT)"

data; repo 'a/Dockerfile|FROM alpine:3.24@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef' "$EXEMPTS"; run
assert_eq 0 "$RC" "digest 핀은 태그로 판정한다 ($OUT)"
data; repo 'a/Dockerfile|FROM alpine:3.21@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef' "$EXEMPTS"; run
assert_eq 1 "$RC" 'digest 가 붙어도 EOL 주기는 exit 1'

# 3. 모르는 이미지 · 못 읽는 태그 · 표에 없는 주기
data; repo 'a/Dockerfile|FROM busybox:1.36' "$EXEMPTS"; run
assert_eq 1 "$RC" '모르는 저장소 → exit 1'
assert_contains "$OUT" '모르는 이미지' '모른다고 말한다'
data; repo 'a/Dockerfile|FROM node:lts-alpine' "$EXEMPTS"; run
assert_eq 1 "$RC" '주기 없는 태그 → exit 1'
data; repo 'a/Dockerfile|FROM node:30-alpine' "$EXEMPTS"; run
assert_eq 1 "$RC" '표에 없는 주기 → exit 1'

# 4. 낡은 면제 · FROM 0 줄 · 조회 실패는 exit 2
data; repo "$BASE_GO"; run
assert_eq 1 "$RC" '면제 줄이 사라지면 exit 1'
assert_contains "$OUT" '낡은 면제' '낡은 면제를 말한다'
data; repo 'README.md|nothing'; run
assert_eq 1 "$RC" 'FROM 0 줄 → exit 1'
data; rm "$D/nodejs.json"; repo "$BASE_J" "$EXEMPTS"; run
assert_eq 2 "$RC" "조회 실패 → exit 2 ($OUT)"

# 5. --parse-only — 날짜 · 조회 없이 읽기만(EOL 이 지나도 초록, 모르는 이미지는 빨강)
data; repo 'apps/go/Dockerfile|FROM alpine:3.21' "$EXEMPTS"; rm -rf "$D"; run --parse-only
assert_eq 0 "$RC" "--parse-only 는 날짜로 빨개지지 않는다 ($OUT)"
repo 'a/Dockerfile|FROM busybox:1.36' "$EXEMPTS"; run --parse-only
assert_eq 1 "$RC" '--parse-only 도 모르는 이미지는 exit 1'

# 6. 실제 트리는 --parse-only 로 전부 읽힌다(새 Dockerfile 의 모르는 이미지를 PR 에서 잡는다)
OUT="$(node "$GUARD" "$ROOT" --parse-only 2>&1)" && RC=0 || RC=$?
assert_eq 0 "$RC" "실제 트리 --parse-only → exit 0 ($OUT)"

assert_report
