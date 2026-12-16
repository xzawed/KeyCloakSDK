#!/usr/bin/env bash
# 설치·동작 검증 오케스트레이터.
# Usage: ./install-verify.sh [--version <X.Y.Z>] [go dotnet node python java php rust ruby kotlin]  (기본 전체)
#
# --version(또는 PKG_VER 환경변수)은 **검증 대상 릴리스 버전**이다. 릴리스 워크플로는 태그
# 접미사를 여기로 넘겨 publish/consume 전 단계가 **그 버전**을 게시하고 설치하게 한다 —
# 그러지 않으면 `v0.2.0` 태그에서 초록으로 끝난 install-smoke가 실제로는 0.1.0을 검증한 것이
# 되어, 게이트가 배포하지 않을 산출물을 보증한다.
#
# 무명시 실행(야간 harness 워크플로는 언어명만 넘긴다)은 언어별로 **자기 매니페스트가 선언한
# 버전**을 검증한다 — `scripts/check-versions.mjs --list`에서 파생하며, 추출 정규식의 SSOT를
# bash에 복제하지 않는다. 전 언어 공통 고정 기본값(구 0.1.0)을 버린 이유: 언어별 독립 버저닝이
# 정책(SECURITY.md)이라 매니페스트는 언어마다 갈라지는데, 빌드 산출물 버전은 매니페스트를
# 따르므로 고정값과 어긋난 언어는 반드시 publish 단계에서 죽는다 — python이 0.1.0rc1로 먼저
# 움직이자 스케줄 harness가 이틀 연속 "0.1.0 산출물이 없다"로 죽은 게 그 실측이다.
# 매니페스트 값을 쓰는 것은 `df_bump_mode`(scripts/lib/deploy-facts.sh)가 `manual` 인 언어뿐이다 —
# `auto` 언어는 publish 가 버전을 밖에서 넣어 publish→consume 이 자기완결이라 기본값(0.1.0)으로
# 검증한다. 분류는 여기 적지 않는다(`lib/verify-lib.sh` 의 `ver_for_lang` 이 그 함수를 읽는다).
#
# 언어별 4단계(harness/install/README 설계 §3 — Publish→Install→Operate→Report)를 순차 실행한다:
#   A. Publish  publish/<lang>.sh 가 실 배포 산출물을 빌드해 로컬 레지스트리에 게시.
#   B. Install  consume/<lang>.Dockerfile 이 소스 트리 없는 클린 컨테이너에서 실제 설치 명령으로 설치
#               + quickstart 스모크 + 하네스 앱을 '설치된 패키지' 소비로 재빌드·기동.
#   C. Operate  설치된-패키지 앱에 대해 기존 conformance.mjs(계약 체크) + security/probe.mjs(JWT 프로브) 재실행.
#   D. Report   전 언어 루프 후 report/install-matrix.mjs 가 report/signals/*.install.json → INSTALL-MATRIX.md.
#
# 아홉 언어 전부 run_lang_<lang>()이 실제 publish/consume 파이프라인으로 채워져 있다 —
# not_implemented()는 새 언어를 추가할 때 쓰는 공통 스텁 신호로만 남아 있다.
#
# 한 언어의 실패가 나머지 언어를 막지 않도록 harness/verify.sh 관용을 재구현한다(소싱 아님):
# set -e 없이 각 단계를 명시적으로 처리하고 실패 시 fail_lang → continue.
set -uo pipefail
cd "$(dirname "$0")"
# shellcheck source=lib.sh
. ./lib.sh
# 빌드는 상류의 일시 장애에 재시도한다 — 재시도는 lib.sh 의 BUILD_RETRIES_FILE(install-all 아티팩트)에 한 줄씩 남는다.
# shellcheck source=../lib/build-retry.sh
. ../lib/build-retry.sh

DEFAULT_LANGS="go dotnet node python java php rust ruby kotlin"

# 검증 대상 릴리스 버전 — 우선순위는 --version 플래그 > PKG_VER 환경변수 > 언어별 매니페스트
# 파생(파일 상단 주석). export하므로 publish/<lang>.sh(자식 프로세스)가 그대로 물려받는다.
# consume 컨테이너에는 아래 각 run_lang_*()의 docker run이 -e PKG_VER로 명시 주입한다.
PKG_VER_EXPLICIT=0
[ -n "${PKG_VER:-}" ] && PKG_VER_EXPLICIT=1 # 빈 문자열 env는 "미지정"과 동치(언어별 파생으로)
PKG_VER="${PKG_VER:-0.1.0}"
ARGS=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --version=*) PKG_VER="${1#--version=}"; PKG_VER_EXPLICIT=1; shift ;;
    --version)
      if [ "$#" -lt 2 ]; then echo "--version에는 값이 필요하다" >&2; exit 2; fi
      PKG_VER="$2"; PKG_VER_EXPLICIT=1; shift 2 ;;
    *) ARGS="$ARGS $1"; shift ;;
  esac
done
if [ -z "$PKG_VER" ]; then
  echo "PKG_VER이 빈 값이다 — 버전 없이 검증하면 무엇을 검증했는지 알 수 없다(fail-closed)" >&2
  exit 2
fi
# ⚠️ 순수 로직(버전 형식 검증·언어별 버전 파생)은 `lib/verify-lib.sh`로 분리했다 — Docker 없이
# 자가테스트가 가능하도록(계획서 Task B4). 거기 실린 두 함수가 실제로 사고를 낸 자리다
# (부분집합 실행에서만 나타난 순서 의존성). 가드는 `scripts/test/test-install-verify.sh`.
# shellcheck source=lib/verify-lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/verify-lib.sh"
# `ver_for_lang` 이 읽는 버전 분류(`df_bump_mode`)의 SSOT.
# shellcheck source=../../scripts/lib/deploy-facts.sh
. ../../scripts/lib/deploy-facts.sh
validate_pkg_ver "$PKG_VER" "명시/기본값" || exit 2
export PKG_VER
# ⚠️ **폴백 기준값을 따로 보관한다.** 아래 언어 루프가 `PKG_VER="$(ver_for_lang "$L")"`로 전역을
# 덮어쓰므로, `ver_for_lang`이 폴백에서 그 전역을 읽으면 **직전 언어의 버전이 다음 언어로 샌다**.
# 실측(2026-08-11): `./install-verify.sh java kotlin ruby php go` 실행에서 ruby(0.1.0.rc1) 다음의
# php가 0.1.0.rc1로 검증됐고, go는 `go/v0.1.0.rc1`이 유효한 Go semver가 아니라 publish에서 죽었다
# ("file GOPROXY 합성 실패"). 기본 순서(go가 첫 번째)에서는 go가 안 물리므로 야간은 초록이었다 —
# 즉 **언어를 부분집합으로 돌릴 때만 나타나는 순서 의존성**이다.
PKG_VER_DEFAULT="$PKG_VER"

# 무명시 실행: 언어별 매니페스트 버전을 한 번에 파생해 둔다(상단 주석 참고). 실패는 곧
# "무엇을 검증할지 모른다"이므로 fail-closed — 조용히 기본값으로 계속하면 python 회귀가 재발한다.
declare -A MANIFEST_VER=()
if [ "$PKG_VER_EXPLICIT" -eq 0 ]; then
  if ! _manifest_list="$(node ../../scripts/check-versions.mjs --list)"; then
    echo "scripts/check-versions.mjs --list 실패 — 언어별 검증 버전을 파생할 수 없다(fail-closed)" >&2
    exit 2
  fi
  while IFS=$'\t' read -r _ml_lang _ml_ver; do
    [ -n "$_ml_lang" ] && MANIFEST_VER["$_ml_lang"]="$_ml_ver"
  done <<<"$_manifest_list"
fi


# shellcheck disable=SC2206  # 언어명은 공백 구분 단순 토큰이라 의도적 워드분할("node python" 한 인자도 허용)
LANGS=(${ARGS:-$DEFAULT_LANGS})

export MSYS_NO_PATHCONV=1
mkdir -p report/signals

if [ "$PKG_VER_EXPLICIT" -eq 1 ]; then
  log "검증 대상 버전: ${PKG_VER} — 명시 (언어: ${LANGS[*]})"
else
  log "검증 대상 버전: 언어별 매니페스트 파생 · go/php/java는 기본값 ${PKG_VER} (언어: ${LANGS[*]})"
fi

# not_implemented <lang> — run_lang_<lang> 이 없는 언어(아래 run_lang 의 `*)` 가지)의 공통 스텁 신호.
# artifactBuilt 이하 전부 false + error로 명시해 INSTALL-MATRIX.md에서 "미구현"이 실패와
# 혼동되지 않게 한다(사유 열에 이유가 남는다).
not_implemented() {
  local lang="$1"
  log "[$lang] run_lang_${lang} 이 없다(오탈자이거나 아직 더하지 않은 언어) — not implemented로 기록"
  emit_signal "$lang" \
    "artifactBuilt=false" "published=false" "installed=false" "quickstartOk=false" "appBoot=false" \
    'conformance={"passed":0,"failed":0}' 'security={"defended":0,"total":0}' \
    "error=not implemented (no run_lang_${lang} — unknown language)"
}

# ---------------------------------------------------------------------------------------
# run_lang_<lang> — 언어별 파이프라인 진입점. 각 언어 태스크(T1.1 node 참조구현 + T2.x)가
# 아래 스텁을 다음 실제 흐름으로 교체한다(브리프 Step 3 그대로):
#
#   publish/<lang>.sh 실행                                    # 실패 시: fail_lang lang publish "<msg>"; return
#     └ 성공 시 emit_signal lang artifactBuilt=true published=true
#   consume/<lang>.Dockerfile build + run(설치된 패키지 소비)   # 실패 시: fail_lang lang install "<msg>"; return
#     └ 성공 시 emit_signal lang installed=true quickstartOk=true appBoot=true
#   컨테이너 내부 네트워크(install-net)에서 conformance.mjs 실행 # BASE=설치된-패키지 앱 URL, KC_URL=keycloak
#   컨테이너 내부 네트워크(install-net)에서 probe.mjs 실행       # 동일 BASE/KC_URL
#     └ 결과 JSON({passed,failed}/{defended,total})을 emit_signal lang conformance=... security=...
#
# 위 파이프라인 모양이 각 run_lang_<lang>이 실제로 구현하는 흐름이다. not_implemented()는
# 새로 추가되는 언어를 위한 공통 스텁으로만 남아 있다.
# ---------------------------------------------------------------------------------------
run_lang_go() {
  local lang="go"
  local app_container="install-app-go"
  local app_port_host=""
  local harness_dir
  harness_dir="$(cd .. && pwd)"   # harness/ (conformance·security 스크립트 위치)

  log "[$lang] publish (publish/go.sh) — file GOPROXY 합성(레지스트리 데몬 없음, 격리 git repo+go mod download)"
  if ! ./publish/go.sh; then
    fail_lang "$lang" publish "publish/go.sh 실패(위 로그 참고)"
    return
  fi
  emit_signal "$lang" "artifactBuilt=true" "published=true"

  # consume 이미지는 파일만 담는다(빌드타임 네트워크 의존 없음 — BuildKit이 build-time custom --network을
  # 지원하지 않으므로 기본 빌더로 빌드되도록, 그리고 app-boot/conformance와 동일한 install-net 서비스명
  # 해석 경로를 재사용하려는 의도). install(go get)/quickstart/boot는 런타임 엔트리포인트(go-run.sh)가
  # install-net에서 수행.
  log "[$lang] consume 이미지 빌드(빌드타임 네트워크 없음)"
  if ! build_with_retry install-consume-go "$BUILD_RETRIES_FILE" docker build -f "$(hostpath "$PWD/consume/go.Dockerfile")" -t install-consume-go "$(hostpath "$harness_dir/..")"; then
    fail_lang "$lang" install "consume/go.Dockerfile 빌드 실패"
    return
  fi

  log "[$lang] 앱 컨테이너 기동(install→quickstart→boot @ install-net)"
  local status_dir="$PWD/report/status/$lang"
  rm -rf "$status_dir"; mkdir -p "$status_dir"
  docker rm -f "$app_container" >/dev/null 2>&1 || true
  # /proxy: publish/go.sh가 합성한 file GOPROXY 디렉터리(레지스트리 컨테이너가 아니라 볼륨) — 읽기전용
  # 마운트. GOPROXY 체인은 로컬(SDK)→공개 proxy.golang.org(전이 의존성 gocloak/go-jose/oauth2 등
  # 폴스루)→direct 순.  ⚠️ GOPRIVATE는 설정 금지(설정 시 GONOPROXY로 전이돼 file 프록시를 우회한다).
  if ! docker run -d --name "$app_container" --network install-net \
      -v "$(hostpath "$status_dir"):/status" \
      -e PKG_VER="$PKG_VER" \
      -v "$(hostpath "$PWD/publish/out/go/proxy"):/proxy:ro" \
      -e GOPROXY="file:///proxy,https://proxy.golang.org,direct" \
      -e KC_SERVER_URL=http://keycloak:8080 -e KC_REALM=it-realm \
      -e KC_CLIENT_ID=it-client -e KC_CLIENT_SECRET=it-secret -e APP_PORT=8090 \
      -p "127.0.0.1::8090" install-consume-go >/dev/null; then
    fail_lang "$lang" install "앱 컨테이너 기동(docker run) 실패"
    return
  fi
  if ! app_port_host="$(published_port ctr "$app_container" 8090)"; then
    fail_lang "$lang" install "앱 컨테이너의 호스트 포트를 못 읽었다(docker port)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # 런타임 run.sh가 install→quickstart→boot 수행: install/quickstart는 /status 마커로, boot는 healthz로 판정.
  # go get이 공개 프록시(proxy.golang.org)로 전이 의존성을 내려받고 이어서 두 번(app+quickstart) 빌드하므로
  # node(순수 JS npm install)보다 무겁다 — java/dotnet과 같은 이유로 180s→240s로 여유를 둔다.
  wait_healthy "http://localhost:${app_port_host}/healthz" 240 "$app_container" || true
  if [ ! -f "$status_dir/installed.ok" ]; then
    fail_lang "$lang" install "설치 마커 부재 — file GOPROXY 설치(go get) 실패"
    docker logs "$app_container" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  emit_signal "$lang" "installed=true"
  [ -f "$status_dir/quickstart.ok" ] && emit_signal "$lang" "quickstartOk=true"
  if curl -fsS "http://localhost:${app_port_host}/healthz" >/dev/null 2>&1; then
    emit_signal "$lang" "appBoot=true"
  else
    fail_lang "$lang" boot "앱 healthz 미응답(부팅 실패)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # conformance/security — harness/verify.sh와 동일한 러너(node:20-alpine + conformance.mjs/probe.mjs)를
  # install-net에서 재사용한다. install-net은 compose.install.yml에 명시 name(install-net)으로 고정돼
  # 있으므로 동적 네트워크명 조회가 필요 없다. BASE는 컨테이너명(도커 DNS 별칭)으로 지정.
  log "[$lang] conformance"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/conformance"):/c" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /c/conformance.mjs || true

  log "[$lang] security"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/security"):/s" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /s/probe.mjs || true

  # conformance.mjs/probe.mjs가 report/signals/go.{conformance,security}.json에 쓴 원본 신호를
  # install.json의 conformance/security 키로 반영(lib.sh 공유 헬퍼 — node 참조 구현과 동일 재사용).
  emit_conformance_security "$lang"

  docker rm -f "$app_container" >/dev/null 2>&1 || true
  log "[$lang] 완료"
}
run_lang_dotnet() {
  local lang="dotnet"
  local app_container="install-app-dotnet"
  local app_port_host=""
  local harness_dir
  harness_dir="$(cd .. && pwd)"   # harness/ (conformance·security 스크립트 위치)

  log "[$lang] BaGetter(레지스트리) 기동"
  if ! docker compose -f compose.install.yml up -d bagetter; then
    fail_lang "$lang" registry "bagetter 기동(docker compose up) 실패"
    return
  fi
  # /healthz는 이 이미지에서 404(실측) — 실제 NuGet V3 서비스 인덱스로 판정(레지스트리 API가
  # 실제로 응답 가능함을 검증하므로 더 의미 있는 신호이기도 하다).
  local registry_port_host
  if ! registry_port_host="$(published_port svc bagetter 8080)" \
      || ! wait_healthy "http://localhost:${registry_port_host}/v3/index.json" 120; then
    fail_lang "$lang" registry "bagetter가 제한시간 내 healthy 상태가 되지 않았다"
    return
  fi

  log "[$lang] publish (publish/dotnet.sh)"
  if ! ./publish/dotnet.sh; then
    fail_lang "$lang" publish "publish/dotnet.sh 실패(위 로그 참고)"
    return
  fi
  emit_signal "$lang" "artifactBuilt=true" "published=true"

  # consume 이미지는 파일만 담는다(빌드타임 네트워크 의존 없음 — BuildKit이 build-time custom --network을
  # 지원하지 않으므로). install(add package)/quickstart/boot는 런타임 엔트리포인트(dotnet-run.sh)가
  # install-net에서 수행한다(node 참조 구현과 동형 — dotnet은 컴파일 언어라 "설치=복원"이라 이 설계가
  # 더 자연스럽다).
  log "[$lang] consume 이미지 빌드(빌드타임 네트워크 없음)"
  if ! build_with_retry install-consume-dotnet "$BUILD_RETRIES_FILE" docker build -f "$(hostpath "$PWD/consume/dotnet.Dockerfile")" -t install-consume-dotnet "$(hostpath "$harness_dir/..")"; then
    fail_lang "$lang" install "consume/dotnet.Dockerfile 빌드 실패"
    return
  fi

  log "[$lang] 앱 컨테이너 기동(install→quickstart→boot @ install-net)"
  local status_dir="$PWD/report/status/$lang"
  rm -rf "$status_dir"; mkdir -p "$status_dir"
  docker rm -f "$app_container" >/dev/null 2>&1 || true
  if ! docker run -d --name "$app_container" --network install-net \
      -v "$(hostpath "$status_dir"):/status" \
      -e PKG_VER="$PKG_VER" \
      -e REGISTRY_URL=http://bagetter:8080/v3/index.json \
      -e KC_SERVER_URL=http://keycloak:8080 -e KC_REALM=it-realm \
      -e KC_CLIENT_ID=it-client -e KC_CLIENT_SECRET=it-secret -e APP_PORT=8090 \
      -p "127.0.0.1::8090" install-consume-dotnet >/dev/null; then
    fail_lang "$lang" install "앱 컨테이너 기동(docker run) 실패"
    return
  fi
  if ! app_port_host="$(published_port ctr "$app_container" 8090)"; then
    fail_lang "$lang" install "앱 컨테이너의 호스트 포트를 못 읽었다(docker port)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # 런타임 run.sh가 nuget.config 배치→install(add package)→quickstart→app publish+boot 수행:
  # install/quickstart는 /status 마커로, boot는 healthz로 판정. dotnet은 런타임에 실제 컴파일
  # (dotnet publish)까지 수행하므로 node보다 타임아웃을 넉넉히 둔다(실측: 전 단계 합쳐 약 25초 —
  # 240초는 콜드 NuGet 캐시·느린 CI 러너까지 감안한 여유값).
  wait_healthy "http://localhost:${app_port_host}/healthz" 240 "$app_container" || true
  if [ ! -f "$status_dir/installed.ok" ]; then
    fail_lang "$lang" install "설치 마커 부재 — 레지스트리 설치(dotnet add package) 실패"
    docker logs "$app_container" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  emit_signal "$lang" "installed=true"
  # 자산 — 기본 소비자(SDK 8 · net8.0)가 lib/net8.0 을 받았는가(dotnet-run.sh 의 자산 단언 — 실패면 설치 뒤에 멈춘다).
  if [ ! -f "$status_dir/asset.ok" ]; then
    fail_lang "$lang" install "net8.0 소비자가 받은 자산이 lib/net8.0 이 아니다: $(cat "$status_dir/asset.txt" 2>/dev/null)"
    docker logs "$app_container" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # net10.0 소비자 — 게시본의 lib/net10.0 을 SDK 10 소비자가 받는가(consume/dotnet10.Dockerfile — 같은 dotnet-run.sh 를
  # TFM=net10.0 · QUICKSTART_ONLY=1 로 돈다). 출처 · 자산이 실패하면 언어 실패다. quickstartOk 는 두 소비자의 quickstart 가
  # 다 통과해야 낸다. 기본 소비자의 앱은 그동안 떠 있다(아래 boot · conformance 가 그것을 본다).
  log "[$lang] net10.0 소비자(SDK 10) — install → 자산 → quickstart"
  local app10="install-app-dotnet10"
  local status10="$PWD/report/status/${lang}-net10"
  rm -rf "$status10"; mkdir -p "$status10"
  if ! build_with_retry install-consume-dotnet10 "$BUILD_RETRIES_FILE" docker build -f "$(hostpath "$PWD/consume/dotnet10.Dockerfile")" -t install-consume-dotnet10 "$(hostpath "$harness_dir/..")"; then
    fail_lang "$lang" install "consume/dotnet10.Dockerfile 빌드 실패"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  docker rm -f "$app10" >/dev/null 2>&1 || true
  if ! docker run -d --name "$app10" --network install-net \
      -v "$(hostpath "$status10"):/status" \
      -e PKG_VER="$PKG_VER" \
      -e REGISTRY_URL=http://bagetter:8080/v3/index.json \
      -e KC_SERVER_URL=http://keycloak:8080 -e KC_REALM=it-realm \
      -e KC_CLIENT_ID=it-client -e KC_CLIENT_SECRET=it-secret install-consume-dotnet10 >/dev/null; then
    fail_lang "$lang" install "net10.0 소비자 컨테이너 기동(docker run) 실패"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  # 끝 마커(done)를 기다린다 — 설치 · 출처 실패는 컨테이너가 진단용으로 살아 있어 마커가 안 생기므로 제한시간이 판정한다.
  local waited=0
  while [ ! -f "$status10/done" ] && [ "$waited" -lt 240 ]; do sleep 2; waited=$((waited + 2)); done
  if [ ! -f "$status10/installed.ok" ] || [ ! -f "$status10/asset.ok" ]; then
    fail_lang "$lang" install "net10.0 소비자 설치 실패 — 출처 · 자산 단언(받은 자산: $(cat "$status10/asset.txt" 2>/dev/null))"
    docker logs "$app10" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app10" "$app_container" >/dev/null 2>&1 || true
    return
  fi
  if [ -f "$status_dir/quickstart.ok" ] && [ -f "$status10/quickstart.ok" ]; then
    emit_signal "$lang" "quickstartOk=true"
  else
    log "[$lang] quickstart — net8.0 $([ -f "$status_dir/quickstart.ok" ] && echo OK || echo FAIL) · net10.0 $([ -f "$status10/quickstart.ok" ] && echo OK || echo FAIL) (비치명 — quickstartOk 를 내지 않는다)"
    docker logs "$app10" 2>&1 | tail -n 40 >&2 || true
  fi
  docker rm -f "$app10" >/dev/null 2>&1 || true

  if curl -fsS "http://localhost:${app_port_host}/healthz" >/dev/null 2>&1; then
    emit_signal "$lang" "appBoot=true"
  else
    fail_lang "$lang" boot "앱 healthz 미응답(부팅 실패)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # conformance/security — harness/verify.sh와 동일한 러너(node:20-alpine + conformance.mjs/probe.mjs)를
  # install-net에서 재사용한다. install-net은 compose.install.yml에 명시 name(install-net)으로 고정돼
  # 있으므로 동적 네트워크명 조회가 필요 없다. BASE는 컨테이너명(도커 DNS 별칭)으로 지정.
  log "[$lang] conformance"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/conformance"):/c" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /c/conformance.mjs || true

  log "[$lang] security"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/security"):/s" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /s/probe.mjs || true

  # conformance.mjs/probe.mjs가 report/signals/dotnet.{conformance,security}.json에 쓴 원본 신호를
  # install.json의 conformance/security 키로 반영(lib.sh 공유 헬퍼).
  emit_conformance_security "$lang"

  docker rm -f "$app_container" >/dev/null 2>&1 || true
  log "[$lang] 완료"
}

# run_lang_node — node 참조 구현(T1.1). 이후 7개 언어가 이 함수 구조(레지스트리 기동→publish→
# consume 빌드(quickstart 스모크 내장)→앱 기동→conformance/security 재실행→emit)를 복제한다.
#
#   A. Publish  publish/node.sh가 harness/apps/node/Dockerfile의 기존 "sdk" 스테이지를 재사용해
#               tgz를 빌드하고, Verdaccio(레지스트리)에 그대로 게시한다.
#   B. Install  consume/node.Dockerfile이 harness/node(SDK 소스) 접근 없이 Verdaccio에서
#               `npm install @xzawed/keycloak-sdk@0.1.0`으로 설치 → quickstart 상당 스모크(RUN 단계,
#               실패 시 빌드 자체가 실패) → harness/apps/node/server.js(무변경) 기동.
#   C. Operate  기존 conformance.mjs/security probe.mjs를 설치된-패키지 앱 컨테이너에 대해 재실행.
#   D. Report   결과를 report/signals/node.install.json(emit_signal)에 기록.
run_lang_node() {
  local lang="node"
  local app_container="install-app-node"
  local app_port_host=""
  local harness_dir
  harness_dir="$(cd .. && pwd)"   # harness/ (conformance·security 스크립트 위치)

  log "[$lang] Verdaccio(레지스트리) 기동"
  if ! docker compose -f compose.install.yml up -d verdaccio; then
    fail_lang "$lang" registry "verdaccio 기동(docker compose up) 실패"
    return
  fi
  local registry_port_host
  if ! registry_port_host="$(published_port svc verdaccio 4873)" \
      || ! wait_healthy "http://localhost:${registry_port_host}/-/ping" 120; then
    fail_lang "$lang" registry "verdaccio가 제한시간 내 healthy 상태가 되지 않았다"
    return
  fi

  log "[$lang] publish (publish/node.sh)"
  if ! ./publish/node.sh; then
    fail_lang "$lang" publish "publish/node.sh 실패(위 로그 참고)"
    return
  fi
  emit_signal "$lang" "artifactBuilt=true" "published=true"

  # consume 이미지는 파일만 담는다(빌드타임 네트워크 의존 없음 — BuildKit이 build-time custom --network을
  # 지원하지 않으므로). install/quickstart/boot는 런타임 엔트리포인트(node-run.sh)가 install-net에서 수행.
  log "[$lang] consume 이미지 빌드(빌드타임 네트워크 없음)"
  if ! build_with_retry install-consume-node "$BUILD_RETRIES_FILE" docker build -f "$(hostpath "$PWD/consume/node.Dockerfile")" -t install-consume-node "$(hostpath "$harness_dir/..")"; then
    fail_lang "$lang" install "consume/node.Dockerfile 빌드 실패"
    return
  fi

  log "[$lang] 앱 컨테이너 기동(install→quickstart→boot @ install-net)"
  local status_dir="$PWD/report/status/$lang"
  rm -rf "$status_dir"; mkdir -p "$status_dir"
  docker rm -f "$app_container" >/dev/null 2>&1 || true
  if ! docker run -d --name "$app_container" --network install-net \
      -v "$(hostpath "$status_dir"):/status" \
      -e PKG_VER="$PKG_VER" \
      -e REGISTRY_URL=http://verdaccio:4873 \
      -e KC_SERVER_URL=http://keycloak:8080 -e KC_REALM=it-realm \
      -e KC_CLIENT_ID=it-client -e KC_CLIENT_SECRET=it-secret -e APP_PORT=8090 \
      -p "127.0.0.1::8090" install-consume-node >/dev/null; then
    fail_lang "$lang" install "앱 컨테이너 기동(docker run) 실패"
    return
  fi
  if ! app_port_host="$(published_port ctr "$app_container" 8090)"; then
    fail_lang "$lang" install "앱 컨테이너의 호스트 포트를 못 읽었다(docker port)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # 런타임 run.sh가 install→quickstart→boot 수행: install/quickstart는 /status 마커로, boot는 healthz로 판정.
  wait_healthy "http://localhost:${app_port_host}/healthz" 180 "$app_container" || true
  if [ ! -f "$status_dir/installed.ok" ]; then
    fail_lang "$lang" install "설치 마커 부재 — 레지스트리 설치(npm install) 실패"
    docker logs "$app_container" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  emit_signal "$lang" "installed=true"
  [ -f "$status_dir/quickstart.ok" ] && emit_signal "$lang" "quickstartOk=true"
  if curl -fsS "http://localhost:${app_port_host}/healthz" >/dev/null 2>&1; then
    emit_signal "$lang" "appBoot=true"
  else
    fail_lang "$lang" boot "앱 healthz 미응답(부팅 실패)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # conformance/security — harness/verify.sh와 동일한 러너(node:20-alpine + conformance.mjs/probe.mjs)를
  # install-net에서 재사용한다. install-net은 compose.install.yml에 명시 name(install-net)으로 고정돼
  # 있으므로(verify.sh와 달리) 동적 네트워크명 조회가 필요 없다. BASE는 컨테이너명(도커 DNS 별칭)으로 지정.
  log "[$lang] conformance"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/conformance"):/c" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /c/conformance.mjs || true

  log "[$lang] security"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/security"):/s" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /s/probe.mjs || true

  # conformance.mjs/probe.mjs가 report/signals/node.{conformance,security}.json에 쓴 원본 신호를
  # install.json의 conformance/security 키로 반영(lib.sh 공유 헬퍼 — 8언어 공통 재사용 대상).
  emit_conformance_security "$lang"

  docker rm -f "$app_container" >/dev/null 2>&1 || true
  log "[$lang] 완료"
}

run_lang_python() {
  local lang="python"
  local app_container="install-app-python"
  local app_port_host=""
  local harness_dir
  harness_dir="$(cd .. && pwd)"   # harness/ (conformance·security 스크립트 위치)

  log "[$lang] pypiserver(레지스트리) 기동"
  if ! docker compose -f compose.install.yml up -d pypiserver; then
    fail_lang "$lang" registry "pypiserver 기동(docker compose up) 실패"
    return
  fi
  local registry_port_host
  if ! registry_port_host="$(published_port svc pypiserver 8080)" \
      || ! wait_healthy "http://localhost:${registry_port_host}/simple/" 120; then
    fail_lang "$lang" registry "pypiserver가 제한시간 내 healthy 상태가 되지 않았다"
    return
  fi

  log "[$lang] publish (publish/python.sh)"
  if ! ./publish/python.sh; then
    fail_lang "$lang" publish "publish/python.sh 실패(위 로그 참고)"
    return
  fi
  emit_signal "$lang" "artifactBuilt=true" "published=true"

  # consume 이미지는 파일만 담는다(빌드타임 네트워크 의존 없음 — node.Dockerfile과 동형 이유).
  log "[$lang] consume 이미지 빌드(빌드타임 네트워크 없음)"
  if ! build_with_retry install-consume-python "$BUILD_RETRIES_FILE" docker build -f "$(hostpath "$PWD/consume/python.Dockerfile")" -t install-consume-python "$(hostpath "$harness_dir/..")"; then
    fail_lang "$lang" install "consume/python.Dockerfile 빌드 실패"
    return
  fi

  log "[$lang] 앱 컨테이너 기동(install→quickstart→boot @ install-net)"
  local status_dir="$PWD/report/status/$lang"
  rm -rf "$status_dir"; mkdir -p "$status_dir"
  docker rm -f "$app_container" >/dev/null 2>&1 || true
  if ! docker run -d --name "$app_container" --network install-net \
      -v "$(hostpath "$status_dir"):/status" \
      -e PKG_VER="$PKG_VER" \
      -e REGISTRY_URL=http://pypiserver:8080 \
      -e KC_SERVER_URL=http://keycloak:8080 -e KC_REALM=it-realm \
      -e KC_CLIENT_ID=it-client -e KC_CLIENT_SECRET=it-secret -e APP_PORT=8090 \
      -p "127.0.0.1::8090" install-consume-python >/dev/null; then
    fail_lang "$lang" install "앱 컨테이너 기동(docker run) 실패"
    return
  fi
  if ! app_port_host="$(published_port ctr "$app_container" 8090)"; then
    fail_lang "$lang" install "앱 컨테이너의 호스트 포트를 못 읽었다(docker port)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # 런타임 run.sh가 install→quickstart→boot 수행: install/quickstart는 /status 마커로, boot는 healthz로 판정.
  # pip install(fastapi·uvicorn·python-keycloak·joserfc→cryptography 등 네이티브 휠 포함)이 node의 순수
  # JS npm install보다 무겁다 — java/dotnet과 같은 이유로 180s→240s로 여유를 둔다.
  wait_healthy "http://localhost:${app_port_host}/healthz" 240 "$app_container" || true
  if [ ! -f "$status_dir/installed.ok" ]; then
    fail_lang "$lang" install "설치 마커 부재 — 레지스트리 설치(pip install) 실패"
    docker logs "$app_container" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  emit_signal "$lang" "installed=true"
  [ -f "$status_dir/quickstart.ok" ] && emit_signal "$lang" "quickstartOk=true"
  if curl -fsS "http://localhost:${app_port_host}/healthz" >/dev/null 2>&1; then
    emit_signal "$lang" "appBoot=true"
  else
    fail_lang "$lang" boot "앱 healthz 미응답(부팅 실패)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # conformance/security — harness/verify.sh와 동일한 러너(node:20-alpine + conformance.mjs/probe.mjs)를
  # install-net에서 재사용한다. BASE는 컨테이너명(도커 DNS 별칭)으로 지정.
  log "[$lang] conformance"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/conformance"):/c" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /c/conformance.mjs || true

  log "[$lang] security"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/security"):/s" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /s/probe.mjs || true

  # conformance.mjs/probe.mjs가 report/signals/python.{conformance,security}.json에 쓴 원본 신호를
  # install.json의 conformance/security 키로 반영(lib.sh 공유 헬퍼).
  emit_conformance_security "$lang"

  docker rm -f "$app_container" >/dev/null 2>&1 || true
  log "[$lang] 완료"
}
run_lang_java() {
  local lang="java"
  local app_container="install-app-java"
  local app_port_host=""
  local harness_dir
  harness_dir="$(cd .. && pwd)"   # harness/ (conformance·security 스크립트 위치)

  log "[$lang] mvn-repo(레지스트리, nginx 정적 .m2) 기동"
  if ! docker compose -f compose.install.yml up -d mvn-repo; then
    fail_lang "$lang" registry "mvn-repo 기동(docker compose up) 실패"
    return
  fi
  # autoindex on 덕에 publish 이전(빈 staging-m2)에도 루트 "/"가 200을 낸다 — 헬스체크가 콘텐츠 유무와
  # 무관하게 즉시 통과한다(registries/java-nginx.conf 주석 참고).
  local registry_port_host
  if ! registry_port_host="$(published_port svc mvn-repo 80)" \
      || ! wait_healthy "http://localhost:${registry_port_host}/" 60; then
    fail_lang "$lang" registry "mvn-repo가 제한시간 내 healthy 상태가 되지 않았다"
    return
  fi

  log "[$lang] publish (publish/java.sh)"
  if ! ./publish/java.sh; then
    fail_lang "$lang" publish "publish/java.sh 실패(위 로그 참고)"
    return
  fi
  emit_signal "$lang" "artifactBuilt=true" "published=true"

  # consume 이미지는 파일만 담는다(빌드타임 네트워크 의존 없음 — BuildKit이 build-time custom --network을
  # 지원하지 않으므로). install(mvn-repo 저장소 해석)/quickstart/boot는 런타임 엔트리포인트(java-run.sh)가
  # install-net에서 수행.
  log "[$lang] consume 이미지 빌드(빌드타임 네트워크 없음)"
  if ! build_with_retry install-consume-java "$BUILD_RETRIES_FILE" docker build -f "$(hostpath "$PWD/consume/java.Dockerfile")" -t install-consume-java "$(hostpath "$harness_dir/..")"; then
    fail_lang "$lang" install "consume/java.Dockerfile 빌드 실패"
    return
  fi

  log "[$lang] 앱 컨테이너 기동(install→quickstart→boot @ install-net)"
  local status_dir="$PWD/report/status/$lang"
  rm -rf "$status_dir"; mkdir -p "$status_dir"
  docker rm -f "$app_container" >/dev/null 2>&1 || true
  if ! docker run -d --name "$app_container" --network install-net \
      -v "$(hostpath "$status_dir"):/status" \
      -e PKG_VER="$PKG_VER" \
      -e KC_SERVER_URL=http://keycloak:8080 -e KC_REALM=it-realm \
      -e KC_CLIENT_ID=it-client -e KC_CLIENT_SECRET=it-secret -e APP_PORT=8090 \
      -p "127.0.0.1::8090" install-consume-java >/dev/null; then
    fail_lang "$lang" install "앱 컨테이너 기동(docker run) 실패"
    return
  fi
  if ! app_port_host="$(published_port ctr "$app_container" 8090)"; then
    fail_lang "$lang" install "앱 컨테이너의 호스트 포트를 못 읽었다(docker port)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # 런타임 run.sh가 install(mvn dependency:get)→quickstart(mvn exec:java)→boot(mvn spring-boot:run) 수행:
  # install/quickstart는 /status 마커로, boot는 healthz로 판정. mvn 콜드스타트(전이 의존성 다운로드가
  # node의 npm install보다 훨씬 무거움 — spring-boot-starter-web 트리 전체를 이 컨테이너의 빈 .m2에서
  # 매번 새로 받는다, 실측 약 2~3분)를 반영해 node(180s)보다 넉넉한 타임아웃을 둔다.
  wait_healthy "http://localhost:${app_port_host}/healthz" 300 "$app_container" || true
  if [ ! -f "$status_dir/installed.ok" ]; then
    fail_lang "$lang" install "설치 마커 부재 — 저장소 해석(mvn dependency:get) 실패"
    docker logs "$app_container" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  emit_signal "$lang" "installed=true"
  [ -f "$status_dir/quickstart.ok" ] && emit_signal "$lang" "quickstartOk=true"
  if curl -fsS "http://localhost:${app_port_host}/healthz" >/dev/null 2>&1; then
    emit_signal "$lang" "appBoot=true"
  else
    fail_lang "$lang" boot "앱 healthz 미응답(부팅 실패)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # conformance/security — harness/verify.sh와 동일한 러너(node:20-alpine + conformance.mjs/probe.mjs)를
  # install-net에서 재사용한다. BASE는 컨테이너명(도커 DNS 별칭)으로 지정.
  log "[$lang] conformance"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/conformance"):/c" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /c/conformance.mjs || true

  log "[$lang] security"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/security"):/s" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /s/probe.mjs || true

  emit_conformance_security "$lang"

  docker rm -f "$app_container" >/dev/null 2>&1 || true
  log "[$lang] 완료"
}
run_lang_php() {
  local lang="php"
  local app_container="install-app-php"
  local app_port_host=""
  local registry_port_host=""
  local harness_dir
  harness_dir="$(cd .. && pwd)"   # harness/ (conformance·security 스크립트 위치)

  # A. Publish — subtree-split(php/ → 격리 git repo, vendor/.git 제외)→v0.1.0 태그→composer/satis:latest로
  # output/(정적 packages.json+p2+dist zip)을 빌드한다. 순수 로컬 파일 작업이라 install-net 불요.
  # ⚠️ satis-web(nginx)은 정적 파일 서버라 verdaccio(빈 상태로 먼저 기동 가능한 실서버)와 달리 콘텐츠가
  # 있어야 헬스체크가 의미 있다 — 그래서 publish가 registry 기동보다 먼저다(node와 순서가 반대).
  log "[$lang] publish (publish/php.sh — subtree-split→satis build, install-net 불요)"
  if ! ./publish/php.sh; then
    fail_lang "$lang" publish "publish/php.sh 실패(위 로그 참고)"
    return
  fi
  emit_signal "$lang" "artifactBuilt=true"

  log "[$lang] satis-web(레지스트리) 기동 — publish가 채운 output/를 정적 서빙"
  if ! docker compose -f compose.install.yml up -d satis-web; then
    fail_lang "$lang" registry "satis-web 기동(docker compose up) 실패"
    return
  fi
  if ! registry_port_host="$(published_port svc satis-web 80)" \
      || ! wait_healthy "http://localhost:${registry_port_host}/packages.json" 60; then
    fail_lang "$lang" registry "satis-web이 제한시간 내 healthy 상태가 되지 않았다"
    return
  fi
  emit_signal "$lang" "published=true"

  # B. Install — consume 이미지는 파일만 담는다(빌드타임 네트워크 의존 없음 — apk add는 Alpine 기본
  # 브리지만 필요, install-net과 무관). install(composer require)/quickstart/boot는 런타임 엔트리포인트
  # (php-run.sh)가 install-net에서 수행(node 참조 구현과 동형).
  log "[$lang] consume 이미지 빌드(빌드타임 install-net 없음)"
  if ! build_with_retry install-consume-php "$BUILD_RETRIES_FILE" docker build -f "$(hostpath "$PWD/consume/php.Dockerfile")" -t install-consume-php "$(hostpath "$harness_dir/..")"; then
    fail_lang "$lang" install "consume/php.Dockerfile 빌드 실패"
    return
  fi

  log "[$lang] 앱 컨테이너 기동(install→quickstart→boot @ install-net)"
  local status_dir="$PWD/report/status/$lang"
  rm -rf "$status_dir"; mkdir -p "$status_dir"
  docker rm -f "$app_container" >/dev/null 2>&1 || true
  if ! docker run -d --name "$app_container" --network install-net \
      -v "$(hostpath "$status_dir"):/status" \
      -e PKG_VER="$PKG_VER" \
      -e REGISTRY_URL=http://satis-web \
      -e KC_SERVER_URL=http://keycloak:8080 -e KC_REALM=it-realm \
      -e KC_CLIENT_ID=it-client -e KC_CLIENT_SECRET=it-secret -e APP_PORT=8090 \
      -p "127.0.0.1::8090" install-consume-php >/dev/null; then
    fail_lang "$lang" install "앱 컨테이너 기동(docker run) 실패"
    return
  fi
  if ! app_port_host="$(published_port ctr "$app_container" 8090)"; then
    fail_lang "$lang" install "앱 컨테이너의 호스트 포트를 못 읽었다(docker port)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # 런타임 run.sh가 install→quickstart→boot 수행: install/quickstart는 /status 마커로, boot는 healthz로 판정.
  wait_healthy "http://localhost:${app_port_host}/healthz" 180 "$app_container" || true
  if [ ! -f "$status_dir/installed.ok" ]; then
    fail_lang "$lang" install "설치 마커 부재 — 레지스트리 설치(composer require) 실패"
    docker logs "$app_container" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  emit_signal "$lang" "installed=true"
  # ⚠️ quickstart는 php/examples/quickstart.php를 무변경 재사용한다 — admin API로 'demo-user'를 생성하는
  # 비-idempotent 호출이 있어(exists면 409), 동일 Keycloak을 재사용하는 반복 실행에서는 이 스텝만
  # 논-fatal로 실패할 수 있다(quickstartOk=false여도 install/appBoot/conformance/security는 영향 없음 —
  # 아래처럼 지속 진행). 최초 1회 실행에서는 정상 통과(실측 확인됨).
  [ -f "$status_dir/quickstart.ok" ] && emit_signal "$lang" "quickstartOk=true"
  if curl -fsS "http://localhost:${app_port_host}/healthz" >/dev/null 2>&1; then
    emit_signal "$lang" "appBoot=true"
  else
    fail_lang "$lang" boot "앱 healthz 미응답(부팅 실패)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # C. Operate — harness/verify.sh와 동일한 conformance.mjs/probe.mjs를 설치된-패키지 앱 컨테이너에 대해
  # install-net에서 재실행한다(BASE는 컨테이너명으로 지정 — 도커 DNS 별칭).
  log "[$lang] conformance"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/conformance"):/c" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /c/conformance.mjs || true

  log "[$lang] security"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/security"):/s" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /s/probe.mjs || true

  # D. Report — conformance.mjs/probe.mjs가 report/signals/php.{conformance,security}.json에 쓴 원본 신호를
  # install.json의 conformance/security 키로 반영(lib.sh 공유 헬퍼).
  emit_conformance_security "$lang"

  docker rm -f "$app_container" >/dev/null 2>&1 || true
  log "[$lang] 완료"
}
# run_lang_rust — rust 구현(node 참조 구조를 복제, go와 동형으로 "레지스트리=디렉터리 볼륨"이라
# compose.install.yml에 rust 전용 서비스가 없다 — publish/rust.sh가 산출한 cargo-local-registry
# 디렉터리를 run_lang_rust()가 docker run -v로 직접 마운트한다).
#
#   A. Publish  publish/rust.sh(→publish/rust.Dockerfile)가 rust:1.88-alpine 빌더로 keycloak-sdk를
#               cargo package(cargo publish와 동일 tarball)하고, harness/apps/rust(axum 등 앱 전용
#               의존성 포함)를 클로저 매니페스트 삼아 cargo local-registry sync로 트랜지티브 의존성을
#               미러링 → keycloak-sdk 자신(path 소스라 sync 미대상)을 .crate 복사 + index/ke/yc/
#               keycloak-sdk에 v2 JSON 한 줄로 수동 주입 → 산출물을 호스트 publish/out/
#               rust-local-registry/로 추출.
#   B. Install  consume/rust.Dockerfile이 rust/(SDK 소스) 접근 없이 파일만 담고, 런타임(rust-run.sh)에
#               로컬 레지스트리 디렉터리(볼륨 마운트)를 .cargo/config.toml 소스 치환으로 오프라인
#               `cargo build --offline`(quickstart+app) → quickstart 스모크 → harness/apps/rust(axum,
#               무변경) 기동. rust는 8언어 중 유일하게 consume 단계에서도 실제 컴파일이 일어난다
#               (다른 언어는 사전 컴파일된 아티팩트를 받기만 함) — wait_healthy 타임아웃을 node(180s)
#               보다 훨씬 길게 잡는다.
#   C. Operate  기존 conformance.mjs/security probe.mjs를 설치된-패키지 앱 컨테이너에 대해 재실행.
#   D. Report   결과를 report/signals/rust.install.json(emit_signal)에 기록.
run_lang_rust() {
  local lang="rust"
  local app_container="install-app-rust"
  local app_port_host=""
  local harness_dir
  harness_dir="$(cd .. && pwd)"   # harness/ (conformance·security 스크립트 위치)

  log "[$lang] publish (publish/rust.sh — cargo-local-registry 디렉터리 빌드, 상시 구동 서비스 없음)"
  if ! ./publish/rust.sh; then
    fail_lang "$lang" publish "publish/rust.sh 실패(위 로그 참고)"
    return
  fi
  emit_signal "$lang" "artifactBuilt=true" "published=true"

  local registry_dir="$PWD/publish/out/rust-local-registry"
  if [ ! -d "$registry_dir" ]; then
    fail_lang "$lang" publish "로컬 레지스트리 디렉터리 부재: $registry_dir"
    return
  fi

  # consume 이미지는 파일만 담는다(빌드타임 네트워크 의존 없음). install(cargo build --offline)·
  # quickstart·boot는 런타임 엔트리포인트(rust-run.sh)가 수행한다 — cargo 자체는 오프라인(로컬
  # 레지스트리 볼륨만 읽음)이지만 quickstart 스모크·app boot는 실 Keycloak 접근이 필요해 install-net
  # 에서 실행되어야 한다.
  log "[$lang] consume 이미지 빌드(빌드타임 네트워크 없음)"
  if ! build_with_retry install-consume-rust "$BUILD_RETRIES_FILE" docker build -f "$(hostpath "$PWD/consume/rust.Dockerfile")" -t install-consume-rust "$(hostpath "$harness_dir/..")"; then
    fail_lang "$lang" install "consume/rust.Dockerfile 빌드 실패"
    return
  fi

  log "[$lang] 앱 컨테이너 기동(install[cargo build --offline]→quickstart→boot @ install-net, 로컬 레지스트리는 ro 볼륨)"
  local status_dir="$PWD/report/status/$lang"
  rm -rf "$status_dir"; mkdir -p "$status_dir"
  docker rm -f "$app_container" >/dev/null 2>&1 || true
  if ! docker run -d --name "$app_container" --network install-net \
      -v "$(hostpath "$status_dir"):/status" \
      -e PKG_VER="$PKG_VER" \
      -v "$(hostpath "$registry_dir"):/opt/local-registry:ro" \
      -e KC_SERVER_URL=http://keycloak:8080 -e KC_REALM=it-realm \
      -e KC_CLIENT_ID=it-client -e KC_CLIENT_SECRET=it-secret -e APP_PORT=8090 \
      -p "127.0.0.1::8090" install-consume-rust >/dev/null; then
    fail_lang "$lang" install "앱 컨테이너 기동(docker run) 실패"
    return
  fi
  if ! app_port_host="$(published_port ctr "$app_container" 8090)"; then
    fail_lang "$lang" install "앱 컨테이너의 호스트 포트를 못 읽었다(docker port)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # cargo build --offline(quickstart+app, 오프라인이지만 SDK 전체 컴파일이 실제로 일어남)이 15~25분
  # 안팎씩(둘째 빌드는 CARGO_TARGET_DIR 공유로 대부분 캐시 재사용) 걸릴 수 있어 node(180s)보다 훨씬
  # 긴 타임아웃을 둔다.
  wait_healthy "http://localhost:${app_port_host}/healthz" 2400 "$app_container" || true
  if [ ! -f "$status_dir/installed.ok" ]; then
    fail_lang "$lang" install "설치 마커 부재 — 오프라인 설치(cargo build --offline) 실패"
    docker logs "$app_container" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  emit_signal "$lang" "installed=true"
  [ -f "$status_dir/quickstart.ok" ] && emit_signal "$lang" "quickstartOk=true"
  if curl -fsS "http://localhost:${app_port_host}/healthz" >/dev/null 2>&1; then
    emit_signal "$lang" "appBoot=true"
  else
    fail_lang "$lang" boot "앱 healthz 미응답(부팅 실패)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # conformance/security — harness/verify.sh와 동일한 러너(node:20-alpine + conformance.mjs/probe.mjs)를
  # install-net에서 재사용한다(node 참조 구현과 동형 — rust 앱 자체는 실행 중인 axum 프로세스일 뿐,
  # 이 러너는 무관한 node 컨테이너다).
  log "[$lang] conformance"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/conformance"):/c" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /c/conformance.mjs || true

  log "[$lang] security"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/security"):/s" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /s/probe.mjs || true

  emit_conformance_security "$lang"

  docker rm -f "$app_container" >/dev/null 2>&1 || true
  log "[$lang] 완료"
}
run_lang_ruby() {
  local lang="ruby"
  local app_container="install-app-ruby"
  local app_port_host=""
  local harness_dir
  harness_dir="$(cd .. && pwd)"   # harness/ (conformance·security 스크립트 위치)

  # gemserver(compose)가 마운트하는 호스트 디렉터리를 미리 만들어 둔다 — 존재하지 않는 호스트 경로를
  # 빈 볼륨으로 자동 생성해줄지가 플랫폼(Windows Docker Desktop)마다 불확실하므로 선제 mkdir로 회피.
  mkdir -p "$PWD/publish/ruby-repo/gems"

  log "[$lang] gemserver(레지스트리) 기동"
  # 빌드만 재시도하고 기동은 한 번(`--build` 없이) — 실패 처리는 둘 다 같은 자리다(../lib/build-retry.sh 머리).
  if ! build_with_retry gemserver "$BUILD_RETRIES_FILE" docker compose -f compose.install.yml build gemserver \
      || ! docker compose -f compose.install.yml up -d gemserver; then
    fail_lang "$lang" registry "gemserver 기동(docker compose up) 실패"
    return
  fi
  local registry_port_host
  if ! registry_port_host="$(published_port svc gemserver 8808)" \
      || ! wait_healthy "http://localhost:${registry_port_host}/" 120; then
    fail_lang "$lang" registry "gemserver가 제한시간 내 healthy 상태가 되지 않았다"
    return
  fi

  log "[$lang] publish (publish/ruby.sh)"
  if ! ./publish/ruby.sh; then
    fail_lang "$lang" publish "publish/ruby.sh 실패(위 로그 참고)"
    return
  fi
  emit_signal "$lang" "artifactBuilt=true" "published=true"

  # consume 이미지는 파일만 담는다(빌드타임 네트워크 의존 없음). install/quickstart/boot는 런타임
  # 엔트리포인트(ruby-run.sh)가 install-net에서 수행.
  log "[$lang] consume 이미지 빌드(빌드타임 네트워크 없음)"
  if ! build_with_retry install-consume-ruby "$BUILD_RETRIES_FILE" docker build -f "$(hostpath "$PWD/consume/ruby.Dockerfile")" -t install-consume-ruby "$(hostpath "$harness_dir/..")"; then
    fail_lang "$lang" install "consume/ruby.Dockerfile 빌드 실패"
    return
  fi

  log "[$lang] 앱 컨테이너 기동(install→quickstart→boot @ install-net)"
  local status_dir="$PWD/report/status/$lang"
  rm -rf "$status_dir"; mkdir -p "$status_dir"
  docker rm -f "$app_container" >/dev/null 2>&1 || true
  if ! docker run -d --name "$app_container" --network install-net \
      -v "$(hostpath "$status_dir"):/status" \
      -e PKG_VER="$PKG_VER" \
      -e REGISTRY_URL=http://gemserver:8808 \
      -e KC_SERVER_URL=http://keycloak:8080 -e KC_REALM=it-realm \
      -e KC_CLIENT_ID=it-client -e KC_CLIENT_SECRET=it-secret -e APP_PORT=8090 \
      -p "127.0.0.1::8090" install-consume-ruby >/dev/null; then
    fail_lang "$lang" install "앱 컨테이너 기동(docker run) 실패"
    return
  fi
  if ! app_port_host="$(published_port ctr "$app_container" 8090)"; then
    fail_lang "$lang" install "앱 컨테이너의 호스트 포트를 못 읽었다(docker port)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # 런타임 run.sh가 install→quickstart→boot 수행: install/quickstart는 /status 마커로, boot는 healthz로 판정.
  # ⚠️ gem install은 네이티브 확장(activesupport/rack-oauth2 전이의존 bigdecimal·json·bindata 등) 컴파일이
  # 필요해 npm install(순수 JS)보다 느리다 — java/dotnet과 같은 이유로 240s→300s로 한 번 더 여유를 둔다.
  wait_healthy "http://localhost:${app_port_host}/healthz" 300 "$app_container" || true
  if [ ! -f "$status_dir/installed.ok" ]; then
    fail_lang "$lang" install "설치 마커 부재 — 레지스트리 설치(gem install) 실패"
    docker logs "$app_container" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  emit_signal "$lang" "installed=true"
  [ -f "$status_dir/quickstart.ok" ] && emit_signal "$lang" "quickstartOk=true"
  if curl -fsS "http://localhost:${app_port_host}/healthz" >/dev/null 2>&1; then
    emit_signal "$lang" "appBoot=true"
  else
    fail_lang "$lang" boot "앱 healthz 미응답(부팅 실패)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # conformance/security — harness/verify.sh와 동일한 러너(node:20-alpine + conformance.mjs/probe.mjs)를
  # install-net에서 재사용한다(SDK 구현 언어와 무관 — HTTP 계약만 검증). BASE는 컨테이너명(도커 DNS 별칭).
  log "[$lang] conformance"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/conformance"):/c" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /c/conformance.mjs || true

  log "[$lang] security"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/security"):/s" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /s/probe.mjs || true

  # conformance.mjs/probe.mjs가 report/signals/ruby.{conformance,security}.json에 쓴 원본 신호를
  # install.json의 conformance/security 키로 반영(lib.sh 공유 헬퍼).
  emit_conformance_security "$lang"

  docker rm -f "$app_container" >/dev/null 2>&1 || true
  log "[$lang] 완료"
}

# run_lang_kotlin — Kotlin 구현(java 참조 구조 복제 — Kotlin SDK도 Maven 좌표라 nginx 정적 .m2를 재사용,
# 별도 staging-m2·서비스명 mvn-repo-kotlin). 소비자는 Gradle 프로젝트(consume/kotlin-app)로 게시된
# keycloak-sdk-kotlin:0.1.0을 레지스트리에서 해석하고 전이 의존성은 Central에서 받는다.
run_lang_kotlin() {
  local lang="kotlin"
  local app_container="install-app-kotlin"
  local app_port_host=""
  local harness_dir
  harness_dir="$(cd .. && pwd)"   # harness/ (conformance·security 스크립트 위치)

  log "[$lang] mvn-repo-kotlin(레지스트리, nginx 정적 .m2) 기동"
  if ! docker compose -f compose.install.yml up -d mvn-repo-kotlin; then
    fail_lang "$lang" registry "mvn-repo-kotlin 기동(docker compose up) 실패"
    return
  fi
  # autoindex on 덕에 publish 이전(빈 staging-m2)에도 루트 "/"가 200을 낸다(registries/kotlin-nginx.conf).
  local registry_port_host
  if ! registry_port_host="$(published_port svc mvn-repo-kotlin 80)" \
      || ! wait_healthy "http://localhost:${registry_port_host}/" 60; then
    fail_lang "$lang" registry "mvn-repo-kotlin가 제한시간 내 healthy 상태가 되지 않았다"
    return
  fi

  log "[$lang] publish (publish/kotlin.sh)"
  if ! ./publish/kotlin.sh; then
    fail_lang "$lang" publish "publish/kotlin.sh 실패(위 로그 참고)"
    return
  fi
  emit_signal "$lang" "artifactBuilt=true" "published=true"

  log "[$lang] consume 이미지 빌드(빌드타임 네트워크 없음)"
  if ! build_with_retry install-consume-kotlin "$BUILD_RETRIES_FILE" docker build -f "$(hostpath "$PWD/consume/kotlin.Dockerfile")" -t install-consume-kotlin "$(hostpath "$harness_dir/..")"; then
    fail_lang "$lang" install "consume/kotlin.Dockerfile 빌드 실패"
    return
  fi

  log "[$lang] 앱 컨테이너 기동(install→quickstart→boot @ install-net)"
  local status_dir="$PWD/report/status/$lang"
  rm -rf "$status_dir"; mkdir -p "$status_dir"
  docker rm -f "$app_container" >/dev/null 2>&1 || true
  if ! docker run -d --name "$app_container" --network install-net \
      -v "$(hostpath "$status_dir"):/status" \
      -e PKG_VER="$PKG_VER" \
      -e KC_SERVER_URL=http://keycloak:8080 -e KC_REALM=it-realm \
      -e KC_CLIENT_ID=it-client -e KC_CLIENT_SECRET=it-secret -e APP_PORT=8090 \
      -p "127.0.0.1::8090" install-consume-kotlin >/dev/null; then
    fail_lang "$lang" install "앱 컨테이너 기동(docker run) 실패"
    return
  fi
  if ! app_port_host="$(published_port ctr "$app_container" 8090)"; then
    fail_lang "$lang" install "앱 컨테이너의 호스트 포트를 못 읽었다(docker port)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  # 런타임 run.sh가 install(gradle classes — 그 앱 래퍼의 배포판 + SDK/Ktor/coroutines/nimbus 트리를 빈
  # 캐시에서 매번 받으므로 mvn 콜드스타트보다 무겁다, 실측 약 3~5분)→quickstart→boot(installDist)를 수행 —
  # java(300s)보다 넉넉한 420s 타임아웃을 둔다.
  wait_healthy "http://localhost:${app_port_host}/healthz" 420 "$app_container" || true
  if [ ! -f "$status_dir/installed.ok" ]; then
    fail_lang "$lang" install "설치 마커 부재 — 저장소 해석(gradle classes) 실패"
    docker logs "$app_container" 2>&1 | tail -n 80 >&2 || true
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi
  emit_signal "$lang" "installed=true"
  [ -f "$status_dir/quickstart.ok" ] && emit_signal "$lang" "quickstartOk=true"
  if curl -fsS "http://localhost:${app_port_host}/healthz" >/dev/null 2>&1; then
    emit_signal "$lang" "appBoot=true"
  else
    fail_lang "$lang" boot "앱 healthz 미응답(부팅 실패)"
    docker rm -f "$app_container" >/dev/null 2>&1 || true
    return
  fi

  log "[$lang] conformance"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/conformance"):/c" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /c/conformance.mjs || true

  log "[$lang] security"
  docker run --rm --network install-net -v "$(hostpath "$harness_dir/security"):/s" -v "$(hostpath "$PWD/report/signals"):/out" \
    -e "BASE=http://${app_container}:8090" -e KC_URL=http://keycloak:8080 -e "LANG=$lang" \
    node:20-alpine node /s/probe.mjs || true

  emit_conformance_security "$lang"

  docker rm -f "$app_container" >/dev/null 2>&1 || true
  log "[$lang] 완료"
}

# run_lang <lang> — case 디스패치. 알려진 9언어는 각 run_lang_<lang>으로, 그 외(오탈자·미래 언어)는
# 크래시 없이 not_implemented로 수렴한다 — "언어 본문 없음"이 루프를 끊지 않고 신호만 남기고 계속된다.
run_lang() {
  local lang="$1"
  case "$lang" in
    go) run_lang_go ;;
    dotnet) run_lang_dotnet ;;
    node) run_lang_node ;;
    python) run_lang_python ;;
    java) run_lang_java ;;
    php) run_lang_php ;;
    rust) run_lang_rust ;;
    ruby) run_lang_ruby ;;
    kotlin) run_lang_kotlin ;;
    *)
      log "[$lang] 알 수 없는 언어 — not implemented로 기록 후 계속"
      not_implemented "$lang"
      ;;
  esac
}

# Keycloak 기동 — SKIP_KEYCLOAK=1이면 건너뛴다(emit_signal→report 경로만 빠르게 스모크할 때 사용;
# 실제 언어 파이프라인은 Keycloak이 필요하므로 기본은 기동한다).
if [ "${SKIP_KEYCLOAK:-0}" != "1" ]; then
  log "== Keycloak 기동 =="
  docker compose -f compose.install.yml up -d keycloak
  if ! kc_mgmt_port="$(published_port svc keycloak 9000)" \
      || ! wait_healthy "http://localhost:${kc_mgmt_port}/health/ready" 240; then
    log "Keycloak이 제한시간 내 healthy 상태가 되지 않았다 — 언어별 단계에서 개별 실패로 드러날 수 있다(계속 진행)"
  fi
else
  log "== SKIP_KEYCLOAK=1 — Keycloak 기동 생략 =="
fi

for L in "${LANGS[@]}"; do
  PKG_VER="$(ver_for_lang "$L")"
  validate_pkg_ver "$PKG_VER" "$L" || exit 2
  export PKG_VER
  log "== [$L] 설치·동작 검증 시작 (버전 ${PKG_VER}) =="
  # 언어별 신호를 fresh로 리셋 — 이전(실패)실행의 stale error/필드가 누적 신호에 남지 않도록.
  printf '{"lang":"%s"}\n' "$L" > "report/signals/${L}.install.json"
  # conformance.mjs/probe.mjs가 별도로 쓰는 report/signals/<lang>.{conformance,security}.json도 함께
  # 리셋한다 — 이번 실행에서 러너가 도중에 실패해 파일을 다시 쓰지 못하면, 이전 실행의 stale
  # conformance/security 결과가 이번 실행 결과인 것처럼 emit_conformance_security에 섞여 들어갈 수 있다.
  rm -f "report/signals/${L}.conformance.json" "report/signals/${L}.security.json"
  run_lang "$L"
done

log "== 설치 매트릭스 생성 =="
# --strict: 매트릭스에 ✗가 있으면 exit 1. 부분실패 격리(위 루프가 실패 언어를 건너뛰고 계속
# 진행하는 것)는 유지하고, 최종 종료코드에만 반영한다. 이전에는 여기가 `|| true` + 무조건
# `exit 0`이라 java/php가 publish 단계에서 죽어도 CI 잡이 초록이었다(2026-07-08·07-09 실측).
# --expect: 이번 실행이 실제로 돌린 언어 목록("${LANGS[@]}") — 신호 파일이 없는 언어를
# "통과"가 아니라 "재지 않음"으로 잡으려면 판정이 기대 집합을 알아야 한다(S-A1). 하드코딩하지
# 않고 이 실행의 $LANGS를 그대로 넘긴다 — 부분집합 실행(예: `install-verify.sh go python`)에서
# 기대 집합이 아홉 전체로 부풀지 않게 하기 위해서다.
MATRIX_RC=0
node report/install-matrix.mjs --strict --expect "$(printf '%s ' "${LANGS[@]}")" || MATRIX_RC=$?
log "== 완료 — report/INSTALL-MATRIX.md (exit=${MATRIX_RC}) =="
exit "$MATRIX_RC"
