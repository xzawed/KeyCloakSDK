#!/usr/bin/env sh
# 워크플로 파일을 GitHub 와 같은 눈으로 읽는다 — `actionlint`(스키마 + YAML 중복 키).
#
# 왜: 무효인 워크플로 파일은 어떤 잡도 실패시키지 않는다. GitHub 는 그 파일의 push 마다 실패
# 실행 하나만 남기고, 예약·수동 실행이 조용히 죽는다. 실측 둘 —
#   #1436 이 `  registry-truth:` 잡 키 줄을 지워 `published-floor.yml` 의 키가 겹쳤다
#        (#1439 가 고침 — 그 사이 주간 봉인 대조가 죽어 있었고 doc-facts 는 초록이었다).
#   #1424 가 릴리스 아홉의 `uses:` 잡에 `timeout-minutes` 를 달았다(릴리스 전용이라 PR CI 가 못 봤다).
# 이 스크립트는 그 둘을 모두 잡는다 — `scripts/test/test-lint-workflows.sh` 가 대조군으로 고정한다.
#
# 사용: sh scripts/lint-workflows.sh [<저장소 루트>]
#   `ACTIONLINT=<경로>` 를 주면 그 실행 파일을 쓴다(로컬 Windows 등). 없으면 리눅스 amd64 판을
#   받아 체크섬을 대조한 뒤 쓴다. 판을 올릴 때는 VERSION 과 SHA256 을 **함께** 바꾼다 —
#   값은 그 릴리스의 `actionlint_<판>_checksums.txt` 가 소유한다(dependabot 은 이 핀을 모른다).
#
# shellcheck · pyflakes 는 끈다 — 이 가드의 범위는 워크플로의 **유효성**이지 `run:` 안의
# 셸·파이썬 문체가 아니다. 예외는 `.github/actionlint.yaml` 이 파일·문구 단위로 소유한다.
set -eu

VERSION=1.7.12
SHA256=8aca8db96f1b94770f1b0d72b6dddcb1ebb8123cb3712530b08cc387b349a3d8

root="${1:-.}"

if [ -z "${ACTIONLINT:-}" ]; then
  dir="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/actionlint-$VERSION"
  ACTIONLINT="$dir/actionlint"
  if [ ! -x "$ACTIONLINT" ]; then
    mkdir -p "$dir"
    tgz="$dir/actionlint.tar.gz"
    curl -fsSL -o "$tgz" \
      "https://github.com/rhysd/actionlint/releases/download/v$VERSION/actionlint_${VERSION}_linux_amd64.tar.gz"
    # 체크섬이 다르면 풀지 않는다 — 받은 바이트가 핀과 다르면 그 판정을 믿을 근거가 없다.
    echo "$SHA256  $tgz" | sha256sum -c - >/dev/null
    # 풀기는 옆 디렉터리에서 하고 끝난 뒤에만 옮긴다 — 위 `-x` 검사는 실행 파일이 있으면 받기와
    # 대조를 건너뛰므로, 중간에 끊긴 풀기가 그 자리에 남으면 다음 호출이 대조 없이 쓴다(Grok 레그).
    rm -rf "$dir/x" && mkdir "$dir/x"
    tar -xzf "$tgz" -C "$dir/x" actionlint
    mv "$dir/x/actionlint" "$ACTIONLINT"
  fi
fi

cd "$root"
exec "$ACTIONLINT" -shellcheck= -pyflakes= -oneline
