#!/usr/bin/env node
// check-versions.mjs — 아홉 언어 매니페스트의 버전이 서로 어긋나지 않는지 검사한다.
//
// 왜 필요한가: 버전 범프가 **반쯤 적용되는 것**이 첫 공개 배포의 실제 위험이다. Java는 버전이
// 7개 POM에 존재하고(수동 편집 시 하나를 빠뜨리기 쉽다), 나머지 언어는 각자 다른 파일에 있으며,
// 릴리스 워크플로의 태그↔매니페스트 가드는 **자기 언어만** 본다 — 즉 python만 0.2.0으로 올리고
// node를 0.1.0으로 남겨두면 어떤 게이트도 그것을 잡지 못한다. 태그가 밀리는 순간 그 좌표는
// 태워버린 것이 되고 되돌릴 수 없다.
//
// ⚠️ 이 가드는 **문자열 동일**이 아니라 **X.Y.Z 기저 버전 동일**을 요구한다. 프리릴리스 표기는
// 레지스트리마다 다르기 때문이다(PEP 440 `0.1.0rc1` · RubyGems `0.1.0.rc1` · Maven `0.1.0-RC1` ·
// SemVer `0.1.0-rc.1`). 표기를 통일하라고 요구하면 각 레지스트리가 거부한다.
// ⚠️ go·php는 태그가 버전 SSOT라 매니페스트에 버전이 없다 — 검사 대상이 아니다(scripts/lib/deploy-facts.sh).
import { readFileSync, existsSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

// 루트는 인자로 받는다(check-docs.mjs와 같은 관용) — 그래야 자가테스트가 픽스처 트리에 대해
// 이 가드를 실제로 돌려볼 수 있다. 인자가 없으면 저장소 루트.
// --list: `lang<TAB>version` 만 출력하는 기계가독 모드. harness/install/install-verify.sh가
// 무명시 실행에서 언어별 검증 버전을 파생할 때 소비한다 — 추출 테이블을 bash에 복제하면
// 여기와 어긋나므로(드리프트) 이 파일이 유일한 추출 SSOT로 남는다. 추출 실패는 이 모드에서도
// exit 1이다(가드가 조용히 무력화되면 안 된다).
// ⚠️ 기본 루트는 `fileURLToPath` 로 푼다 — URL 의 `.pathname` 은 `%20` 을 풀지 않아 공백이 든 경로에서
// `…%20…\java\pom.xml` 을 열다 ENOENT 로 죽었다(등록부 default-root-percent-encoding).
const cliArgs = process.argv.slice(2)
const listMode = cliArgs.includes('--list')
const root = cliArgs.find((a) => !a.startsWith('--')) ?? fileURLToPath(new URL('..', import.meta.url))
const errors = []
// ⚠️ **하네스 샘플 앱 핀 오류는 별도 계급이다** — plain 모드에서는 `errors`와 똑같이 치명적이지만
// `--list`에서는 치명적이지 않다.
//
// 왜 나눴나: `--list`의 계약은 "언어별 매니페스트 버전"이고 하네스 앱의 핀은 그 값에 아무 영향도
// 주지 않는다. 그런데 한 배열을 공유하면 **낡은 핀 하나가 파생 자체를 죽인다** —
// `harness/install/install-verify.sh`는 무명시 실행에서 이 목록을 fail-closed로 소비하므로
// (`--list` 실패 → exit 2) 언어 루프에 **진입조차 못 하고** 신호도 INSTALL-MATRIX.md도 나오지 않는다.
// 즉 kotlin 앱 하나의 드리프트가 아홉 언어를 전부 측정 불가로 만든다 — 이 가드가 막으려던 사고
// (kotlin 앱 하나가 빌드에 실패하는 것)보다 **더 넓은 정지**다. 실측으로 확인했다.
// 진짜 추출 실패(매니페스트에서 버전을 못 읽음)는 그대로 `errors`라 두 모드 모두 하드 실패다 —
// 그건 파생 값 자체를 신뢰할 수 없는 경우이기 때문이다.
//
// ⚠️ 이 배열은 이름과 달리 "하네스 전용"이 아니라 **파생을 막지 않는 치명적 오류** 계급이다 —
// Kotlin의 Gradle 래퍼↔KGP 밴드 검사도 여기 들어간다. 같은 근거다: 래퍼 버전은 `--list`의 계약
// (언어별 매니페스트 버전)에 아무 영향도 주지 않으므로, Kotlin 툴체인 정책 하나가 아홉 언어의
// install-verify 파생을 통째로 죽여서는 안 된다. 차단은 plain 모드(repo-hygiene 머지 게이트)가 한다.
// `ruby/Gemfile.lock` 대조도 같다 — `--list` 의 ruby 값은 version.rb 에서 읽는다.
const harnessErrors = []
const found = []

const read = (p) => readFileSync(join(root, p), 'utf8')
// sink: 이 오류가 어느 계급인지 — 기본은 파생을 막는 `errors`, 하네스 검사는 `harnessErrors`.
const pick = (p, re, label, sink = errors) => {
  const m = re.exec(read(p))
  if (!m) {
    sink.push(`${p} 에서 ${label} 버전을 추출하지 못했다 — 추출 실패도 실패로 취급한다(가드가 조용히 무력화되면 안 된다)`)
    return null
  }
  return m[1]
}

// ── Java: 루트 + 자식 POM. 전부 **문자열까지** 같아야 한다(같은 reactor의 한 버전이므로). ──
// ⚠️ 모듈 목록은 디렉터리 나열이 아니라 **루트 POM의 `<module>` 선언**에서 얻는다.
// 예전에는 `java/` 아래 디렉터리를 전부 모듈로 간주했는데, 그러면 pom.xml이 없는 디렉터리가
// 하나라도 있으면 readFileSync가 ENOENT 스택트레이스로 죽었다 — Maven을 한 번이라도 빌드한
// 워킹트리에는 `java/target/`이 생기므로 **로컬에서는 늘 깨지고 CI(새 체크아웃)에서만 통과**했다.
// 가드가 개발자 머신에서만 죽으면 사람들은 가드를 신뢰하지 않게 된다. 게다가 reactor의 진짜
// 모듈 목록은 루트 POM이 선언하는 것이지 디렉터리 존재가 아니다(선언되지 않은 디렉터리는
// 애초에 빌드에 참여하지 않는다).
const rootPom = read('java/pom.xml')
const javaPoms = [
  'pom.xml',
  ...[...rootPom.matchAll(/<module>([^<]+)<\/module>/g)].map((m) => `${m[1].trim()}/pom.xml`),
]
// ⚠️ 자식 POM 의 첫 리터럴 <version> 은 <parent> 블록의 것이다. 그것만 읽으면 자식이 parent 뒤에 따로 선언한
// 자기 판(reactor 가 그 모듈을 그 판으로 짓는다 — 게시 좌표가 갈린다)을 못 본다(등록부
// check-versions-java-child-pom-blind-spot). 그래서 둘을 따로 읽는다: parent 참조 판, 그리고 주석과 <version> 을
// 품을 수 있는 블록을 걷어낸 뒤 남는 프로젝트 자신의 판. 둘 다 리터럴만 센다(`${project.version}` 류 참조는 뺀다).
// parent 참조는 **자식만** 센다 — 루트의 parent 는 reactor 밖의 POM(예: 외부 부모)이라 그 판은 reactor 의 판이 아니다.
const LITERAL_VERSION = /<version>((?!\$\{)[^<]+)<\/version>/
const BLOCKS_WITH_VERSION = [
  'parent', 'dependencyManagement', 'dependencies', 'build', 'reporting', 'profiles', 'distributionManagement', 'properties',
]
const javaVersions = new Map()
for (const rel of javaPoms) {
  const p = `java/${rel}`
  // 주석은 공백으로 바꾼다(다른 스크립트의 stripXml 과 같다) — 빈 문자열로 지우면 `<!-<!---->-` 가 `<!--` 로 다시
  // 이어진다(CodeQL 불완전한 다문자 정화 · #1060).
  const text = read(p).replace(/<!--[\s\S]*?-->/g, ' ')
  const parent = rel === 'pom.xml' ? null : /<parent>([\s\S]*?)<\/parent>/.exec(text)
  const parentVersion = parent ? LITERAL_VERSION.exec(parent[1])?.[1] : undefined
  if (parentVersion) javaVersions.set(`${p} (parent)`, parentVersion)
  let own = text
  for (const tag of BLOCKS_WITH_VERSION) own = own.replace(new RegExp(`<${tag}>[\\s\\S]*?</${tag}>`, 'g'), '')
  const ownVersion = LITERAL_VERSION.exec(own)?.[1]
  if (ownVersion) javaVersions.set(p, ownVersion)
  if (!parentVersion && !ownVersion)
    errors.push(`${p} 에서 Java 버전을 추출하지 못했다 — 추출 실패도 실패로 취급한다(가드가 조용히 무력화되면 안 된다)`)
}
const distinctJava = new Set(javaVersions.values())
if (distinctJava.size > 1) {
  errors.push(
    `Java POM 버전이 갈렸다(${distinctJava.size}종) — 범프가 반쯤 적용된 상태다:\n` +
      [...javaVersions].map(([p, v]) => `      ${v}  ${p}`).join('\n'),
  )
}
const javaVersion = [...distinctJava][0]
if (javaVersion) found.push(['java', javaVersion, `${javaPoms.length}개 POM`])

// ── 매니페스트에 버전이 있는 나머지 언어 ──
const manifests = [
  ['python', 'python/pyproject.toml', /^version = "([^"]+)"/m],
  ['node', 'node/package.json', /"version":\s*"([^"]+)"/],
  ['rust', 'rust/Cargo.toml', /^version = "([^"]+)"/m],
  ['ruby', 'ruby/lib/keycloak_sdk/version.rb', /VERSION = "([^"]+)"/],
  ['kotlin', 'kotlin/build.gradle.kts', /^version = "([^"]+)"/m],
  // ⚠️ dotnet의 csproj 버전은 **로컬 기본값**이다 — 릴리스는 태그에서 `-p:Version`으로 주입한다
  // (dotnet-release.yml). 그래도 다른 언어와 갈리면 로컬 `dotnet pack` 산출물이 엉뚱한 버전을
  // 달게 되므로 함께 검사한다.
  ['dotnet', 'dotnet/src/Xzawed.Keycloak.Sdk/Xzawed.Keycloak.Sdk.csproj', /<Version>([^<]+)<\/Version>/],
]
// 매니페스트에 판이 없어 대상이 아닌 언어 — 태그가 버전 SSOT 다(scripts/lib/deploy-facts.sh 의 df_versionbump).
const TAG_SSOT = {
  go: '태그가 버전 SSOT 다 — go.mod 에 판 칸이 없다',
  php: '태그가 버전 SSOT 다 — composer.json 에 version 을 두지 않는다',
}
// `--langs` — 이 가드가 대조하는 언어(`covered`)와 대상이 아닌 언어(`exempt <언어> <근거>`)를 내보낸다.
// `scripts/test/test-lang-universe.sh` 가 트리의 언어 집합과 분할로 대조한다 — 열 번째 언어의 매니페스트 판이 이 표를 조용히
// 건너뛰지 못하게(등록부 symmetry-guards-cover-a-subset).
if (cliArgs.includes('--langs')) {
  for (const l of ['java', ...manifests.map(([l]) => l)]) console.log(`covered ${l}`)
  for (const [l, why] of Object.entries(TAG_SSOT)) console.log(`exempt ${l} ${why}`)
  process.exit(0)
}
for (const [lang, p, re] of manifests) {
  const v = pick(p, re, lang)
  if (v) found.push([lang, v, p])
}

// ── node: package-lock.json 이 매니페스트와 같은 버전을 기록하는가 ──
//
// lockfile은 루트 패키지 **자신의 버전**을 두 곳(`version`, `packages[""].version`)에 적는다.
// `package.json`만 올리면 그 둘은 옛 값으로 남고 — 실측 — **`npm ci`는 실패하지 않는다.**
// DEPLOY.md §4 step 1이 "같은 커밋에서 `npm install --package-lock-only`로 재생성하라"고
// 적어 두었지만 그건 산문이었고, 잊어도 아무것도 잡지 않았다. Java가 7개 POM에 쓰는
// "같은 값이 여러 곳에 있으면 전부 같아야 한다"를 node lockfile에 그대로 적용한다.
{
  const nodeV = found.find(([l]) => l === 'node')?.[1]
  const lockPath = 'node/package-lock.json'
  let lock = null
  // ⚠️ **부재와 파싱 실패를 구분한다.** lockfile이 아예 없는 트리(이 가드 자신의 테스트
  // 픽스처)에서는 검사할 것이 없어 조용히 넘어간다 — 그러나 파일이 있는데 읽히지 않으면
  // 그건 실패다(가드가 조용히 무력화되면 안 된다). 실제 저장소에서 lock을 지워 이 검사를
  // 피하는 경로는 열려 있지만, 그러면 node 워크플로의 `npm ci`가 전부 죽어 훨씬 시끄럽다.
  if (existsSync(join(root, lockPath))) {
    try {
      lock = JSON.parse(read(lockPath))
    } catch (e) {
      errors.push(`${lockPath} 를 읽지 못했다: ${e.message}`)
    }
  }
  if (nodeV && lock) {
    const spots = [
      ['version', lock.version],
      ['packages[""].version', lock.packages?.['']?.version],
    ]
    for (const [where, v] of spots) {
      if (v === undefined) {
        errors.push(`${lockPath} 에 ${where} 가 없다 — lockfile 형식이 바뀌었다면 이 가드도 함께 고칠 것`)
      } else if (v !== nodeV) {
        errors.push(
          `${lockPath} 의 ${where}="${v}" 가 node/package.json 의 "${nodeV}" 와 다르다 — ` +
            `같은 커밋에서 \`npm install --package-lock-only\` 로 재생성하라(\`npm ci\`는 이 드리프트에 실패하지 않는다)`,
        )
      }
    }
  }
}

// ── ruby: Gemfile.lock 의 PATH spec 이 gemspec 버전과 같은가 ──
//
// node 와 같은 부류다 — 락이 **자기 패키지의 버전**을 적는다:
//
//     PATH
//       remote: .
//       specs:
//         keycloak-sdk (1.0.0)      ← 이 값
//
// 자기 버전을 담는 락은 저장소에 셋이고(node·rust·ruby), 그중 둘만 지켜지고 있었다(실측
// 2026-09-02): node 는 바로 위 블록이 대조하고, rust 는 `rust-ci.yml` 이 `--locked` 를 다섯 번
// 써서 Cargo.toml 과 어긋나면 빌드가 죽는다. **ruby 만 대조도 강제도 없었다** —
// `ruby-ci.yml` 은 `bundler-cache: true` 로 `bundle install` 을 돌리므로 락이 낡았으면
// 조용히 갱신될 뿐이다(그 잡이 frozen 으로 도는지는 이 저장소에서 재지 못했다 — 그러니
// 「돈다」에 기대지 않는다).
//
// ⚠️ 조준점은 **PATH 절 안의 spec 줄**이다. `keycloak-sdk` 는 락에 두 번 나오는데 다른 하나는
// `DEPENDENCIES` 절의 `keycloak-sdk!` 라 버전이 없다(실측: 4행과 144행). 절을 보지 않고
// 이름만 찾으면 그 줄을 집어 추출이 조용히 비게 된다.
{
  const rubyV = found.find(([l]) => l === 'ruby')?.[1]
  const lockPath = 'ruby/Gemfile.lock'
  if (rubyV && existsSync(join(root, lockPath))) {
    const lines = read(lockPath).split(/\r?\n/)
    let inPath = false
    let got = null
    for (const line of lines) {
      if (/^\S/.test(line)) inPath = line.trim() === 'PATH' // 새 절이 시작될 때만 상태가 바뀐다
      if (!inPath) continue
      const m = /^ {4}keycloak-sdk \(([^)]+)\)\s*$/.exec(line)
      if (m) {
        got = m[1]
        break
      }
    }
    if (got === null) {
      harnessErrors.push(
        `${lockPath} 의 PATH 절에서 \`keycloak-sdk (<버전>)\` 을 찾지 못했다 — ` +
          `락 형식이 바뀌었다면 이 가드도 함께 고칠 것(추출 0건은 통과가 아니라 실패다)`,
      )
    } else if (got !== rubyV) {
      harnessErrors.push(
        `${lockPath} 의 PATH spec "${got}" 이 ruby/lib/keycloak_sdk/version.rb 의 "${rubyV}" 와 다르다 — ` +
          `같은 커밋에서 \`cd ruby && bundle install\` 로 재생성하라(ruby-ci 는 이 드리프트에 실패하지 않는다)`,
      )
    }
  }
}

// ── 하네스 샘플 앱이 SDK를 **리터럴 버전으로** 핀한 자리 ──
//
// 왜 필요한가: 2026-08-11 야간 `score-all`이 이것 때문에 죽었다 —
//   > Could not find io.github.xzawed:keycloak-sdk-kotlin:0.1.0.
// kotlin SDK를 `0.1.0` → `0.1.0-RC1`로 범프한 PR #170이 `harness/apps/kotlin`의 핀을 두고 갔다.
// 하네스 Dockerfile은 SDK 소스를 `publishToMavenLocal`로 설치하므로 로컬 .m2에는 RC1만 남고 앱이
// 요구하는 `0.1.0`은 어디에도 없다. 이 드리프트는 **야간에만** 드러난다 — 하네스 앱은 PR/푸시
// CI(`mvp-go`)에서 빌드되지 않기 때문에, 리포를 겨누는 가드가 전부 초록인 채로 며칠이 지난다.
//
// ⚠️ **아래 기저 버전(X.Y.Z) 비교로는 못 잡는다.** `0.1.0`과 `0.1.0-RC1`은 기저가 같지만 Maven·
// Gradle의 좌표 해석은 문자열 정확비교다. 그래서 이 검사만 **문자열 동일**을 요구한다. 언어 간
// 갈림이 경고인 것과 반대로 여기서는 오류다 — 독립 버저닝 정책과 충돌하지 않고(같은 언어 안의
// 기계적 참조다) 드리프트가 곧 빌드 실패이기 때문이다.
//
// 대상은 리터럴 버전을 쓰는 **세 자리**다 — 하네스 앱 둘 + 설치 하네스의 kotlin consume 앱. 나머지 일곱은 경로/파일 참조라 드리프트할 값이 없다
// (node `file:./…tgz` · php path repo `*` · ruby `path:` · rust `path` · dotnet `ProjectReference` ·
// go `replace` + `v0.0.0` · python은 Dockerfile이 소스에서 설치). 새 하네스 앱이 리터럴 핀을
// 쓰게 되면 여기에 추가할 것.
{
  const harnessPins = [
    ['java', 'harness/apps/java/pom.xml', /<artifactId>keycloak-sdk<\/artifactId>\s*<version>([^<]+)<\/version>/, 'io.github.xzawed:keycloak-sdk'],
    // ⚠️ **선언에 앵커한다** — 좌표만 찾으면 같은 파일의 *주석*이 먼저 잡힌다(실제 파일의 10행이
    // 그 좌표를 산문으로 언급한다). 그 상태로는 `[^"]+`가 다음 따옴표까지 여러 줄을 삼켜 엉뚱한
    // 값을 SSOT와 대조했다 — 픽스처가 실제 파일보다 깨끗해서 자가테스트를 통과했고, 진짜 저장소에
    // 돌려보고서야 드러났다. 픽스처에 그 주석을 미끼로 넣어 고정했다.
    ['kotlin', 'harness/apps/kotlin/build.gradle.kts', /implementation\("io\.github\.xzawed:keycloak-sdk-kotlin:([^"]+)"\)/, 'io.github.xzawed:keycloak-sdk-kotlin'],
    // ⚠️ 설치 하네스의 consume 앱 — 컨테이너 안에서는 kotlin-run.sh 가 이 줄을 PKG_VER 로 치환하지만, 주간 OSV 감사
    // (security-audit.yml 의 harness-kotlin)는 컨테이너 **밖에서** 이 핀을 그대로 해석한다. 갈리면 지원하지 않는 판의
    // 의존 트리를 잰다(등록부 harness-consume-pin-unsupported · H6 — 0.1.0 을 재고 있었다).
    ['kotlin', 'harness/install/consume/kotlin-app/build.gradle.kts', /implementation\("io\.github\.xzawed:keycloak-sdk-kotlin:([^"]+)"\)/, 'io.github.xzawed:keycloak-sdk-kotlin'],
  ]
  for (const [lang, p, re, coord] of harnessPins) {
    // ⚠️ **부재와 추출 실패를 구분한다**(node lockfile 검사와 같은 관용). 하네스가 없는 트리
    // (이 가드 자신의 픽스처·부분 체크아웃)에서는 검사할 것이 없다. 그러나 파일이 있는데 좌표
    // 선언이 안 읽히면 그건 실패다 — 조용히 통과하면 가드가 무력화된 것을 아무도 모른다.
    if (!existsSync(join(root, p))) continue
    const pinned = pick(p, re, `${lang} 하네스 앱의 SDK 핀`, harnessErrors)
    if (pinned === null) continue // pick()이 이미 harnessErrors에 적었다
    const ssot = found.find(([l]) => l === lang)?.[1]
    if (ssot === undefined) continue // 해당 언어 SSOT 추출이 이미 실패했다 — 중복 보고하지 않는다
    if (pinned !== ssot) {
      harnessErrors.push(
        `${p} 의 ${coord} 핀이 "${pinned}" 인데 ${lang} SSOT 는 "${ssot}" 다 — ` +
          `SDK 버전을 범프하면 **같은 커밋에서** 하네스 앱의 핀도 옮길 것(이 드리프트는 야간 score-all에서만 드러난다)`,
      )
    }
  }

  // ── 하네스와 SDK가 **공유해야 하는 제3자 좌표** ──
  //
  // ⚠️ 위 검사는 SDK **자신의** 버전만 본다. 그런데 rust 하네스 앱과 quickstart는 `keycloak`
  // crate를 직접 의존한다 — `keycloak::types::UserRepresentation`을 값으로 만들어 `AdminClient`
  // 메서드에 넘기려면 **같은 crate·같은 버전·같은 피처**여야 같은 타입이기 때문이다(두 파일의
  // 주석이 그렇게 적고 있다). 그런데 그 "동일"을 아무도 검사하지 않았고, 실제로 SDK는
  // `~26.6.2`인데 하네스 둘은 `=26.6.2`로 갈라져 있었다(2026-08-12 문서 감사 C2).
  //
  // ⚠️ **연산자까지 포함해 문자로 대조한다.** `=`(정확)와 `~`(패치 범위)는 서로 다른 계약이라
  // SDK가 상한을 올리는 순간 교집합이 비어 cargo가 통일에 실패한다 — 조용한 드리프트는 아니지만
  // 그때 깨지는 것은 야간 하네스이고 원인이 보이지 않는다. `check-docs.mjs`가 의존성 표에서
  // 연산자를 값으로 취급하는 것과 같은 이유다.
  const sharedThirdParty = [
    ['keycloak', /^\s*keycloak\s*=\s*\{\s*version\s*=\s*"([^"]+)"/m, [
      'rust/Cargo.toml',
      'harness/apps/rust/Cargo.toml',
      'harness/install/quickstart/rust/Cargo.toml',
    ]],
  ]
  for (const [crate, re, paths] of sharedThirdParty) {
    const present = paths.filter((p) => existsSync(join(root, p)))
    if (present.length < 2) continue // 부분 체크아웃 — 대조할 짝이 없다
    const seen = []
    for (const p of present) {
      const v = pick(p, re, `${p} 의 ${crate} 요구`, harnessErrors)
      if (v !== null) seen.push([p, v])
    }
    // 대조군 — 추출이 실제로 짝을 이뤘는가. 정규식이 낡으면 0~1건만 잡히고 조용히 통과한다.
    if (seen.length !== present.length) continue // pick()이 이미 적었다
    const [, want] = seen[0]
    for (const [p, v] of seen.slice(1)) {
      if (v !== want) {
        harnessErrors.push(
          `${p} 의 ${crate} 요구가 "${v}" 인데 ${seen[0][0]} 는 "${want}" 다 — ` +
            `두 파일의 주석이 "SDK와 동일한 crate/버전/피처"를 요구한다(같은 타입이어야 값으로 전달 가능). ` +
            `연산자도 값의 일부다(\`=\` ≠ \`~\`)`,
        )
      }
    }
  }
}

// ── Rust: 하네스가 **감사한 것**과 **빌드한 것**이 같은가 + 툴체인 리터럴은 하나에서 파생되는가 ──
//
// 왜 필요한가(실측 2026-09-12): `security-audit.yml`이 `cargo audit -f harness/apps/rust/Cargo.lock`
// 으로 그 락을 감사하는데 `harness/apps/rust/Dockerfile`은 그 락을 **COPY하지 않는다**. 즉 감사
// 대상과 빌드 대상이 다른 그래프였다. 그리고 실제로 갈라져 있었다 — 락의 `keycloak-sdk`가 **0.1.0**
// 인데 `rust/Cargo.toml`은 **1.0.0**이다(4ed3298, 2026-08-30 릴리스 범프). 락은 2026-08-01 이후
// 움직이지 않았으므로 야간 감사는 **1.0 이전의 의존 그래프**를 6주째 감사하고 초록을 냈다.
//
// ⚠️ 셋을 **함께** 봐야 닫힌다. 락 신선도만 보면 Dockerfile이 락을 안 쓰는 상태가 남고, 락 사용만
// 보면 낡은 락을 충실히 쓰는 상태가 남는다. 툴체인 핀이 없으면 감사한 rustc와 빌드한 rustc가 다르다.
{
  const msrvPath = 'rust/Cargo.toml'
  if (existsSync(join(root, msrvPath))) {
    const sdkVer = pick(msrvPath, /^version\s*=\s*"([^"]+)"/m, 'rust SDK', harnessErrors)
    const msrv = pick(msrvPath, /^rust-version\s*=\s*"([^"]+)"/m, 'rust MSRV(rust-version)', harnessErrors)

    // (1) 락 신선도 — 락이 기록한 `keycloak-sdk`가 매니페스트의 현재 버전인가.
    // ⚠️ path 의존이라 락 항목에 `source`가 없다. 이름 블록을 찾고 그 **다음** version 행을 읽는다.
    const lockRel = 'harness/apps/rust/Cargo.lock'
    if (sdkVer && existsSync(join(root, lockRel))) {
      const lockVer = pick(
        lockRel,
        /^\[\[package\]\]\r?\nname = "keycloak-sdk"\r?\nversion = "([^"]+)"/m,
        '하네스 락의 keycloak-sdk',
        harnessErrors,
      )
      if (lockVer && lockVer !== sdkVer) {
        harnessErrors.push(
          `${lockRel} 이 keycloak-sdk "${lockVer}" 를 고정하는데 ${msrvPath} 는 "${sdkVer}" 다 — ` +
            `이 락은 \`security-audit.yml\` 이 \`cargo audit -f\` 로 **감사하는 대상**이라, 낡으면 ` +
            `야간 감사가 배포본과 다른 그래프를 감사하고 초록을 낸다. 재생성: \`sh scripts/regen-harness-rust-lock.sh\``,
        )
      }
    }

    // (2) 락이 실제로 빌드에 쓰이는가 — COPY 되고 `--locked` 로 빌드되는가.
    // ⚠️ 존재가 아니라 **사용**을 본다. 락을 커밋해 두고 안 쓰는 것이 바로 (1)을 만든 상태다.
    const appDockerRel = 'harness/apps/rust/Dockerfile'
    if (existsSync(join(root, appDockerRel))) {
      const df = read(appDockerRel)
      if (!/^COPY\s+harness\/apps\/rust\/Cargo\.lock\s/m.test(df)) {
        harnessErrors.push(
          `${appDockerRel} 이 \`COPY harness/apps/rust/Cargo.lock\` 을 하지 않는다 — ` +
            `락을 커밋해 두고 빌드에 쓰지 않으면 \`cargo audit\` 이 감사하는 그래프와 ` +
            `컨테이너가 빌드하는 그래프가 달라진다(실측 사고: keycloak-sdk 0.1.0 vs 1.0.0)`,
        )
      }
      if (!/cargo build[^\n]*--locked/.test(df)) {
        harnessErrors.push(
          `${appDockerRel} 의 \`cargo build\` 에 \`--locked\` 가 없다 — ` +
            `락을 COPY해도 \`--locked\` 없이는 cargo 가 조용히 재해석해 락을 덮어쓴다(감사 대상 ≠ 빌드 대상)`,
        )
      }
    }

    // (3) 툴체인 리터럴 — `rust-version` 하나에서 파생되는가.
    // ⚠️ **지시어 행만 본다.** 산문을 스캔하면 required 체크에서 오탐이 터진다(실측한 후보 둘:
    // CHANGELOG 의 「MSRV 1.88 그대로」는 **이력**이라 MSRV 가 올라도 바뀌면 안 되고, README·
    // getting-started 의 「1.88+」는 `check-docs.mjs` 의 kind=runtime 앵커가 이미 소유한다 —
    // 여기서 또 보면 이중 가드다). 그래서 대상은 둘뿐이다: 매트릭스 축 · `FROM rust:<ver>`.
    // ⚠️ `stable`(·`beta`·`nightly`)은 **의도적으로 다른** 레그다 — 숫자 레그만 대조한다.
    if (msrv) {
      const sites = []
      const ciRel = '.github/workflows/rust-ci.yml'
      if (existsSync(join(root, ciRel))) {
        const m = /^\s*rust:\s*\[([^\]]*)\]/m.exec(read(ciRel))
        if (!m) {
          harnessErrors.push(`${ciRel} 에서 매트릭스 \`rust:\` 축을 읽지 못했다 — 추출 실패도 실패다`)
        } else {
          for (const raw of m[1].split(',')) {
            const v = raw.trim().replace(/^['"]|['"]$/g, '')
            if (/^\d+(\.\d+)*$/.test(v)) sites.push([`${ciRel} (매트릭스 레그)`, v])
          }
        }
      }
      // Dockerfile 탐색 — ⚠️ 경로를 하드코딩하지 않는다(위 Gradle 블록과 같은 근거: 「사본이 셋」이
      // 실제로는 다섯이었다). `scripts/test/fixtures` 는 이 가드의 픽스처라 제외한다.
      const dockerfiles = []
      const walkDf = (rel, depth) => {
        if (depth > 6) return
        let entries
        try {
          entries = readdirSync(join(root, rel || '.'), { withFileTypes: true })
        } catch {
          return
        }
        for (const e of entries) {
          const sub = rel ? `${rel}/${e.name}` : e.name
          if (sub.includes('scripts/test/fixtures')) continue
          if (e.isDirectory()) {
            if (['node_modules', '.git', 'target', 'build', 'dist', 'vendor'].includes(e.name)) continue
            walkDf(sub, depth + 1)
          } else if (/(^|\/|\.)Dockerfile$/.test(sub)) {
            dockerfiles.push(sub)
          }
        }
      }
      walkDf('', 0)
      for (const p of dockerfiles) {
        for (const line of read(p).split(/\r?\n/)) {
          // ⚠️ `FROM` 뒤에 플래그가 올 수 있다(`--platform=$BUILDPLATFORM`) — 독립 레그가
          // 지목한 놓침이다. 플래그를 건너뛰고 이미지 참조를 본다.
          const m = /^FROM\s+(?:--\S+\s+)*rust:(\d+(?:\.\d+)*)/.exec(line)
          if (m) sites.push([`${p} (FROM)`, m[1]])
        }
      }
      // 하네스 앱의 `rust-version` — ⚠️ **독립 레그가 잡은 누락이다.** 이 값은 락 재생성기가
      // MSRV 인지 해석에 쓰는 바로 그 값인데(`regen-harness-rust-lock.sh`) 대조 대상이 아니었다.
      // 앱 매니페스트만 올리면 락이 조용히 더 높은 MSRV 로 재생성되고, Dockerfile 의 `FROM` 은
      // 그대로라 `--locked` 빌드가 깨진다. 그 자리를 여기서 함께 본다.
      const appManifest = 'harness/apps/rust/Cargo.toml'
      if (existsSync(join(root, appManifest))) {
        const appMsrv = pick(appManifest, /^rust-version\s*=\s*"([^"]+)"/m, `${appManifest} 의 rust-version`, harnessErrors)
        if (appMsrv) sites.push([`${appManifest} (rust-version)`, appMsrv])
      }
      // 공허 하한 — 코퍼스에서 센 실측치다(매트릭스 레그 1 + `FROM rust:<ver>` 3). 자리가 줄면
      // 이 검사는 조용히 아무것도 안 보게 되므로, 줄이는 변경이 이 수를 함께 내리게 만든다.
      // ⚠️ **부재와 축소를 가른다**(위 Gradle 블록과 같은 관용). `harness/` 가 아예 없는 체크아웃은
      // 검사 대상이 아니다 — 거기에 하한을 걸면 부분 체크아웃이 전부 실패한다(기존 대조군이
      // 그것을 고정하고 있다). 하한이 말해야 하는 것은 **있는 트리에서 자리가 사라진** 경우뿐이다.
      const fromSites = sites.filter(([where]) => where.endsWith('(FROM)'))
      const legSites = sites.filter(([where]) => where.endsWith('(매트릭스 레그)'))
      if (legSites.length < 1) {
        harnessErrors.push(
          `rust 매트릭스 레그에서 숫자 레그를 하나도 못 찾았다 — MSRV 레그가 사라지면 ` +
            `이 검사가 공허해진다(\`stable\` 만 남은 매트릭스는 MSRV 를 검증하지 않는다)`,
        )
      }
      const FROM_SITES_MIN = 3
      if (existsSync(join(root, 'harness')) && fromSites.length < FROM_SITES_MIN) {
        harnessErrors.push(
          `\`FROM rust:<ver>\` 자리가 ${fromSites.length}건뿐이다(하한 ${FROM_SITES_MIN}) — ` +
            `자리가 사라지면 이 검사가 공허해진다. 의도한 삭제면 하한을 같이 내린다`,
        )
      }
      // ⚠️ **문자 비교가 아니라 성분 비교다.** `rust-version = "1.88"` 과 이미지 태그
      // `rust:1.88.0-alpine` 은 **같은 툴체인**인데 문자로는 다르다 — 더 정밀한 핀을 쓰는 것은
      // 정당한 선택이고, 그것을 불일치로 내면 required 체크가 모든 PR 을 막는다(독립 레그 지목).
      // 빠진 성분은 0 으로 채워 비교한다: 1.88 == 1.88.0, 1.88 != 1.89.
      const norm = (v) => {
        const p = v.split('.').map(Number)
        while (p.length < 3) p.push(0)
        return p.join('.')
      }
      for (const [where, v] of sites) {
        if (norm(v) !== norm(msrv)) {
          harnessErrors.push(
            `${where} 가 rust "${v}" 를 쓰는데 ${msrvPath} 의 rust-version 은 "${msrv}" 다 — ` +
              `MSRV 레그/이미지가 매니페스트와 갈리면 「MSRV 라 적힌 값」이 실제로는 검증되지 않는다`,
          )
        }
      }
    }
  }
}

// ── Kotlin: Gradle 래퍼가 KGP의 **완전지원 밴드** 안에 있는가 ──
//
// 왜 필요한가: 이 저장소의 Kotlin 모듈은 **첫 커밋부터 한 번도 밴드 안에 있던 적이 없다**(실측).
//   bf38670(스캐폴딩): KGP 2.2.20(밴드 상한 8.14) + 래퍼 9.5.0  → 메이저 하나만큼 밖
//   723d0a4(dependabot): KGP 2.4.10(밴드 상한 9.5.0) + 래퍼 9.6.1 → 0.1.1 만큼 밖
// 즉 723d0a4는 "밴드 밖으로 나간 사고"가 아니라 간격을 **좁힌** 커밋이었고, 진짜 사고는
// **아무도 이 짝을 확인한 적이 없다는 것**이다. 리포를 겨누는 가드는 그동안 전부 초록이었다 —
// 어떤 가드도 `gradle-wrapper.properties`를 읽지 않았기 때문이다(실측: 이 블록을 넣기 전
// `grep -rn 'gradle-wrapper' scripts/ .github/workflows/` → 0건).
//
// ⚠️ **밴드 데이터는 외부(kotlinlang.org)라 CI가 가져올 수 없다.** 그래서 밴드를 하드코딩하되
// **KGP 버전과 묶어서** 기록한다(`kotlin/build.gradle.kts`의 `// kgp-gradle-band:` 줄). 상수만
// 박아두면 그 상수 자체가 조용히 낡지만, `kgp=`를 실제 KGP 선언과 대조하면 **KGP가 움직이는
// 순간 기록이 무효가 되어** 사람이 밴드를 다시 확인할 수밖에 없다. 이것이 이 검사가 수렴하는
// 이유다 — 비교 대상 셋이 전부 로컬 파일이고 문맥 의존이 없다.
//
// ⚠️ 밴드 밖이 곧 고장은 아니다(kotlinlang: "you might encounter deprecation warnings or some new
// features might not work"). 그래서 이 검사가 지키는 것은 "빌드가 깨진다"가 아니라 **선언된 정책**
// 이다 — 정책은 사람이 정하고(사용자 승인), 가드는 그것이 조용히 어긋나는 것만 막는다.
{
  const bgk = 'kotlin/build.gradle.kts'
  const wrapProps = 'kotlin/gradle/wrapper/gradle-wrapper.properties'
  // ⚠️ **부재와 추출 실패를 구분한다**(위 두 검사와 같은 관용). 래퍼가 없는 트리(부분 체크아웃·
  // 이 가드의 픽스처 일부)는 검사 대상이 아니다. 그러나 파일이 있는데 값이 안 읽히면 실패다.
  if (existsSync(join(root, bgk)) && existsSync(join(root, wrapProps))) {
    const cmpVer = (a, b) => {
      const pa = a.split('.').map(Number)
      const pb = b.split('.').map(Number)
      for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
        const d = (pa[i] ?? 0) - (pb[i] ?? 0)
        if (d !== 0) return d < 0 ? -1 : 1
      }
      return 0
    }
    // 래퍼의 실제 버전 SSOT는 배포 URL이다(`-bin`/`-all` 둘 다 허용).
    const wrapper = pick(wrapProps, /gradle-(\d+(?:\.\d+)*)-(?:bin|all)\.zip/, 'Gradle 래퍼 배포', harnessErrors)
    // ⚠️ 미러 주석(`// gradle/wrapper:`) ↔ 래퍼 대조는 **여기 없다** — 아래 「래퍼 미러(트리 전체)」
    // 블록이 소유한다. 여기에 남겨두면 같은 조건을 두 곳에서 검사하게 되어 어느 한쪽을 지워도
    // 동작이 안 바뀌고, 그러면 두 변이가 **양쪽 다 통과**해 변이검증이 공허해진다.
    const kgpActual = pick(bgk, /kotlin\("jvm"\)\s+version\s+"([^"]+)"/, 'KGP 선언', harnessErrors)
    const bandRe = /^\/\/ kgp-gradle-band:\s*kgp=(\S+)\s+gradle=(\d+(?:\.\d+)*)-(\d+(?:\.\d+)*)\s*$/m
    const band = bandRe.exec(read(bgk))
    if (!band) {
      harnessErrors.push(
        `${bgk} 에서 \`// kgp-gradle-band: kgp=<KGP> gradle=<min>-<max>\` 선언을 읽지 못했다 — ` +
          `이 줄은 주석이 아니라 검사되는 선언이다(지우면 래퍼↔KGP 정합을 아무도 안 본다)`,
      )
    }
    if (band && kgpActual && band[1] !== kgpActual) {
      harnessErrors.push(
        `${bgk} 의 kgp-gradle-band 는 kgp=${band[1]} 기준으로 기록됐는데 실제 KGP 선언은 "${kgpActual}" 다 — ` +
          `KGP를 올렸으면 kotlinlang.org의 KGP↔Gradle 호환표에서 **새 밴드를 다시 확인**하고 이 줄을 함께 고칠 것. ` +
          `밴드는 KGP 버전마다 다르다(실측: 2.2.20–2.2.21 는 7.6.3–8.14, 2.4.0–2.4.10 는 7.6.3–9.5.0)`,
      )
    }
    if (band && wrapper) {
      const [, , lo, hi] = band
      if (cmpVer(wrapper, lo) < 0 || cmpVer(wrapper, hi) > 0) {
        harnessErrors.push(
          `Gradle 래퍼 ${wrapper} 가 KGP ${band[1]} 의 완전지원 밴드 ${lo}–${hi} 를 벗어났다 — ` +
            `래퍼만 올리지 말고 KGP와 **함께** 올릴 것(밴드 밖이 곧 고장은 아니지만, 이 저장소의 선언된 정책이다). ` +
            `근거·되살릴 조건: .claude/rules/kotlin.md`,
        )
      }
    }

    // ── `.claude/rules/kotlin.md` 의 3차 정의 자리 ────────────────────────────
    // ⚠️ 위 네 값을 다 맞춰도 **여기 두 문장이 낡은 채로 남고 필수 체크 둘 다 초록이다**(변이로
    // 증명: 래퍼+미러를 9.4.0 으로 내려도 check-versions·check-docs 가 전부 통과했고 이 파일만
    // 9.5.0 을 계속 주장했다). `check-docs.mjs` 는 앵커 기반이라 산문을 읽지 않고, 이 파일의
    // 유일한 앵커는 의존성 표를 덮는다. 그래서 **기존 가드의 조준점을 넓힌다**(신규 가드가 아니라).
    // 이 파일이 정책 근거로 인용되는 자리라 여기가 틀리면 다음 사람이 틀린 밴드로 판단한다.
    const krules = '.claude/rules/kotlin.md'
    if (existsSync(join(root, krules))) {
      const kt = read(krules)
      const docWrap = /the distribution the build needs \(`(\d+(?:\.\d+)*)`\)/.exec(kt)
      const docBand = /\(KGP (\S+) → (\d+(?:\.\d+)*)–(\d+(?:\.\d+)*)\)/.exec(kt)
      // 부재와 불일치를 구분한다: 문구를 갈아엎어 값이 안 읽히면 이 검사가 조용히 공허해진다.
      if (!docWrap || !docBand) {
        harnessErrors.push(
          `${krules} 에서 래퍼 버전 / KGP 밴드 문장을 읽지 못했다 — 이 파일은 두 값의 3차 정의 자리다. ` +
            `문구를 바꿀 거면 값을 **지우고** 소스를 가리키게 할 것(남겨두면 아무도 안 보는 사본이 된다)`,
        )
      }
      if (docWrap && wrapper && docWrap[1] !== wrapper) {
        harnessErrors.push(`${krules} 가 래퍼를 "${docWrap[1]}" 로 적는데 ${wrapProps} 는 "${wrapper}" 다`)
      }
      if (docBand && band && (docBand[1] !== band[1] || docBand[2] !== band[2] || docBand[3] !== band[3])) {
        harnessErrors.push(
          `${krules} 가 밴드를 "KGP ${docBand[1]} → ${docBand[2]}–${docBand[3]}" 로 적는데 ` +
            `${bgk} 의 kgp-gradle-band 는 "kgp=${band[1]} gradle=${band[2]}-${band[3]}" 다`,
        )
      }
    }

    // ── 소비자 하한 정합 — `languageVersion`·`apiVersion`·전이 `kotlin-stdlib` ──
    // 이 셋이 **게시 jar를 쓸 수 있는 최소 Kotlin**을 함께 정한다. `build.gradle.kts`가 스스로
    // "이 버전은 위 KOTLIN_2_2와 함께 움직여야 한다 — 하나만 올리면 소비자 하한이 조용히
    // 갈라진다"고 적어 두고 **집행이 없었다**. 갈라지면 증상이 소비자 쪽에서만 난다:
    // 클래스 메타데이터만 낮추면 소비자가 여전히 새 stdlib를 해석해
    // `Class 'kotlin.Unit' was compiled with an incompatible version of Kotlin`으로 죽는다.
    // 우리 CI는 그 조합을 빌드하지 않으므로 초록이다 — 경위는 `.claude/rules/kotlin.md` 게시 제약.
    const bgkText = read(bgk) || ''
    const kv = [...bgkText.matchAll(/(languageVersion|apiVersion)\s*\.set\([^)]*KotlinVersion\.KOTLIN_(\d+)_(\d+)\s*\)/g)]
    const stdlib = /api\("org\.jetbrains\.kotlin:kotlin-stdlib:(\d+)\.(\d+)\.\d+"\)/.exec(bgkText)
    if (kv.length !== 2) {
      harnessErrors.push(
        `${bgk} 에서 languageVersion·apiVersion 두 선언을 모두 읽지 못했다(읽은 것 ${kv.length}건) — ` +
          `설정이 없으면 KGP 버전이 그대로 메타데이터에 박혀 소비자 하한이 조용히 올라간다`,
      )
    } else if (kv[0][2] !== kv[1][2] || kv[0][3] !== kv[1][3]) {
      harnessErrors.push(
        `${bgk} 의 languageVersion(KOTLIN_${kv[0][2]}_${kv[0][3]}) 과 apiVersion(KOTLIN_${kv[1][2]}_${kv[1][3]}) 이 다르다 — ` +
          `둘은 같은 소비자 하한을 가리켜야 한다`,
      )
    }
    if (!stdlib) {
      harnessErrors.push(
        `${bgk} 에서 명시 \`api("org.jetbrains.kotlin:kotlin-stdlib:<버전>")\` 선언을 읽지 못했다 — ` +
          `자동주입(\`kotlin.stdlib.default.dependency\`)에 맡기면 KGP 버전의 stdlib가 전이되어 하한이 깨진다`,
      )
    } else if (kv.length === 2 && (stdlib[1] !== kv[0][2] || stdlib[2] !== kv[0][3])) {
      harnessErrors.push(
        `${bgk} 의 소비자 하한이 갈라졌다 — 클래스 메타데이터는 KOTLIN_${kv[0][2]}_${kv[0][3]} 인데 ` +
          `전이 kotlin-stdlib 는 ${stdlib[1]}.${stdlib[2]}.x 다. 둘을 **한 커밋에서 함께** 옮길 것 ` +
          `(하한을 올리면 그만큼 소비자를 잘라내므로 릴리스 노트에도 적는다). 근거: .claude/rules/kotlin.md`,
      )
    }

    // ── POM `<description>` 의 하한 문구 ↔ 위 Kotlin 하한 · JVM 하한 ──
    // Central 은 README 를 렌더링하지 않아 이 문자열이 아티팩트 페이지가 하한을 말하는 유일한
    // 자리다(pom 블록 주석). 그런데 아무 가드도 읽지 않았다 — 1.0.1 이 JDK 하한을 21 → 17 로
    // 내린 뒤에도 1.0.1–1.0.8 의 POM 이 「JDK 21+」로 나갔다(repo1 .pom 실측).
    // JDK 하한은 check-docs.mjs 의 RUNTIME 과 같은 추출기(`JvmTarget.JVM_N`)로 읽고, jvmTarget 이
    // 없으면 툴체인이 바이트코드 타깃이므로 그 값이다(check-docs.mjs 의 PUBLISHED_FALLBACK 과 같은
    // 규칙). `-Xjdk-release` 와의 짝은 check-jvm-api-surface-pins.mjs 가 소유한다 — 여기서 다시
    // 보지 않는다(같은 조건을 두 곳에서 보면 변이검증이 공허해진다).
    // ⚠️ 주석 줄은 빼고 읽는다 — 첫 매치가 주석 속 사본(`// JvmTarget.JVM_11` · 주석 처리된
    // `description.set(`)을 잡으면 진짜 선언이 아닌 값과 대조한다(Grok 레그 지목 · 실제 트리
    // probe 셋 SILENT). 표기 규약은 `Kotlin X.Y+` · `JDK N+` 이고, 다른 표기는 읽지 못함으로 실패한다.
    const code = bgkText
      .split('\n')
      .filter((l) => !/^\s*(\/\/|\/\*|\*)/.test(l))
      .join('\n')
    // ⚠️ 조각 사이의 `+` 는 필수다 — 선택(`\s*\+?\s*`)이면 공백을 두 `\s*` 에 나누는 길이 갈려 지수
    // 백트래킹이 난다(CodeQL js/redos · 실측: `\t""` 22 번 반복에 2.5 s). Kotlin 도 `+` 없이 잇지 못한다.
    const descCall = /^[ \t]*description\.set\(\s*("(?:[^"\\\n]|\\.)*"(?:\s*\+\s*"(?:[^"\\\n]|\\.)*")*)\s*(?:,\s*)?\)/m.exec(code)
    if (!descCall) {
      harnessErrors.push(
        `${bgk} 에서 POM description(\`description.set("…" + …)\`)을 읽지 못했다 — ` +
          `하한 문구 대조가 공허해진다`,
      )
    } else {
      const desc = [...descCall[1].matchAll(/"((?:[^"\\\n]|\\.)*)"/g)].map((m) => m[1]).join('')
      const kFloor = /\bKotlin (\d+)\.(\d+)\+/.exec(desc)
      const jFloor = /\bJDK (\d+)\+/.exec(desc)
      // `jvmTarget.set(…)` 이 있으면 그 값(`JVM_N` · `fromTarget("N")`)이고, 없을 때만 툴체인이
      // 바이트코드 타깃이다. 선언이 있는데 못 읽으면 툴체인으로 넘어가지 않는다(빌드 JDK 를 하한으로 읽는다).
      const jtAt = code.search(/\bjvmTarget\.set\(/)
      const jtArg = jtAt < 0 ? null : code.slice(jtAt, jtAt + 160)
      const jdk =
        jtArg === null
          ? /^[ \t]*jvmToolchain\((\d+)\)/m.exec(code)?.[1]
          : (/^jvmTarget\.set\(\s*[\w.]*JvmTarget\.JVM_(?:1_)?(\d+)\s*\)/.exec(jtArg) ??
              /^jvmTarget\.set\(\s*[\w.]*JvmTarget\.fromTarget\(\s*"(?:1\.)?(\d+)"\s*\)\s*\)/.exec(jtArg))?.[1]
      if (!kFloor || !jFloor) {
        harnessErrors.push(
          `${bgk} 의 POM description 에서 하한 문구(\`Kotlin X.Y+\` · \`JDK N+\`)를 읽지 못했다 — ` +
            `Central 아티팩트 페이지가 하한을 말하는 유일한 자리다`,
        )
      } else {
        if (kv.length === 2 && (kFloor[1] !== kv[0][2] || kFloor[2] !== kv[0][3])) {
          harnessErrors.push(
            `${bgk} 의 POM description 의 Kotlin 하한이 「Kotlin ${kFloor[1]}.${kFloor[2]}+」인데 ` +
              `languageVersion·apiVersion 은 KOTLIN_${kv[0][2]}_${kv[0][3]} 다 — 하한과 함께 옮길 것`,
          )
        }
        if (!jdk) {
          harnessErrors.push(`${bgk} 에서 JVM 하한(\`JvmTarget.JVM_N\` · 없으면 \`jvmToolchain(N)\`)을 읽지 못했다`)
        } else if (jFloor[1] !== jdk) {
          harnessErrors.push(
            `${bgk} 의 POM description 의 JDK 하한이 「JDK ${jFloor[1]}+」인데 바이트코드 하한은 ${jdk} 다 — ` +
              `하한과 함께 옮길 것(게시본은 다음 릴리스에서 바뀐다)`,
          )
        }
      }
    }
  }
}

// ── 래퍼 미러 주석 ↔ 실제 래퍼 (트리 전체) ──────────────────────────────────
//
// 이 대조는 오래 `kotlin/` **하나만** 겨눴다. 실측(2026-09-05): 같은 모양의 미러가 하네스에도
// 둘 더 있는데(`harness/apps/kotlin` · `harness/install/consume/kotlin-app`, 둘 다 8.14) 어느
// 가드도 읽지 않았다. 변이로 증명 — 그 둘을 `7.0.0-FALSE` 로 바꿔도 이 스크립트는 rc=0 이었고,
// 같은 변이를 `kotlin/` 에 하면 rc=1 이었다. 계측기는 정상이고 **범위만 하나**였던 것이다.
//
// 왜 지금 닫는가: 하네스 두 앱은 KGP 2.2.20 을 **의도적으로** 붙들고 있어(게시 jar 의 소비자
// 하한을 실제로 검증하는 자리다) 언젠가 KGP 와 래퍼를 함께 올린다. 그날 그 미러들은
// `install-verify.sh:906` 이 그랬듯 조용히 낡는다 — 그 줄은 앱 래퍼가 8.14 로 내려간 뒤에도
// 「gradle 9.5.0 배포판」이라 적은 채 살아 있었다.
//
// ⚠️ **경로를 하드코딩하지 않는다.** 이 항목의 원인 자체가 「사본이 셋」이라 적었다가 실제로는
// 다섯이었던 것이다. 트리를 훑어 짝을 찾고, **찾은 짝이 0이면 실패**시킨다(공허 방어) — 미러
// 표기가 바뀌어 추출이 0건이 되면 "불일치 0"이 통과처럼 보이기 때문이다.
// ⚠️ `scripts/test/fixtures/` 는 제외한다. 그쪽은 이 가드의 픽스처이고, 자가테스트는 픽스처를
// **root 로 넘겨** 돌리므로 그때는 이 경로 조각이 나타나지 않아 제외에 걸리지 않는다.
{
  const found = []
  const walk = (rel, depth) => {
    if (depth > 6) return
    let entries
    try {
      entries = readdirSync(join(root, rel || '.'), { withFileTypes: true })
    } catch {
      return
    }
    for (const e of entries) {
      if (!e.isDirectory()) continue
      if (e.name === 'node_modules' || e.name === '.git' || e.name === 'target' || e.name === 'build') continue
      const sub = rel ? `${rel}/${e.name}` : e.name
      if (sub.includes('scripts/test/fixtures')) continue
      if (existsSync(join(root, sub, 'gradle/wrapper/gradle-wrapper.properties'))) found.push(sub)
      walk(sub, depth + 1)
    }
  }
  walk('', 0)

  // 공허 방어 — ⚠️ **「없음」과 「못 찾음」을 가른다.** 래퍼가 아예 없는 체크아웃(부분 클론)은
  // 검사 대상이 **아니다**(기존 대조군이 그것을 고정한다). 실패로 삼는 것은 디스크에 분명히
  // 있는 트리를 탐색이 **놓친** 경우뿐이다 — 그때 "불일치 0"이 통과처럼 보이기 때문이다.
  const known = 'kotlin/gradle/wrapper/gradle-wrapper.properties'
  if (existsSync(join(root, known)) && !found.includes('kotlin')) {
    harnessErrors.push(
      `${known} 가 있는데 트리 탐색이 그것을 못 찾았다 — \`<tree>/gradle/wrapper/\` 탐색이 깨졌다. ` +
        `이 검사가 조용히 공허해지는 경로이므로 실패시킨다`,
    )
  }
  for (const tree of found) {
    const wp = `${tree}/gradle/wrapper/gradle-wrapper.properties`
    const bg = `${tree}/build.gradle.kts`
    if (!existsSync(join(root, bg))) continue // 래퍼만 있고 kts 가 없는 트리는 미러를 가질 수 없다
    const w = pick(wp, /gradle-(\d+(?:\.\d+)*)-(?:bin|all)\.zip/, `Gradle 래퍼 배포(${tree})`, harnessErrors)
    const m = pick(bg, /^\/\/ gradle\/wrapper:\s*(\S+)\s*$/m, `래퍼 미러 주석(${bg})`, harnessErrors)
    if (w && m && w !== m) {
      harnessErrors.push(
        `${bg} 의 미러 주석이 "${m}" 인데 ${wp} 는 "${w}" 다 — ` +
          `래퍼를 옮기면 같은 커밋에서 이 주석도 옮길 것(2차 정의 자리다)`,
      )
    }
  }
}

// ── 기저 버전(X.Y.Z) 일치 검사 ──
const base = (v) => {
  const m = /^(\d+)\.(\d+)\.(\d+)/.exec(v)
  return m ? `${m[1]}.${m[2]}.${m[3]}` : null
}
const bases = new Map()
for (const [lang, v] of found) {
  const b = base(v)
  if (!b) {
    errors.push(`${lang} 버전 "${v}" 에서 X.Y.Z를 읽지 못했다`)
    continue
  }
  if (!bases.has(b)) bases.set(b, [])
  bases.get(b).push(`${lang}=${v}`)
}
// ⚠️ 언어 간 갈림은 **경고이지 오류가 아니다.** 한때 오류였고, 그 상태로 릴리스 경로
// (install-smoke.yml — 아홉 워크플로가 전부 `needs:`로 부른다)에 배선되면서 SECURITY.md가
// 소비자에게 한 약속을 지킬 수 없게 만들었다: "각 언어는 독립적으로 버저닝하며, 보안 수정은 그
// 언어에서 준비되는 즉시 릴리스하고 나머지 여덟을 기다리지 않는다." 오류로 두면 python 하나만
// 고친 보안 패치가 아홉을 전부 올릴 때까지 나갈 수 없고, 우회하려고 아홉을 다 올리면 나머지
// 여덟은 그 기저 버전을 영영 쓸 수 없게 된다(각 언어의 태그↔매니페스트 가드가 문자열 동일 비교라).
//
// 게다가 이 검사는 애초에 무엇도 지키지 못했다. `py-v0.2.0`을 밀면 python 자신의 가드가 이미
// pyproject를 확인하므로 node의 상태는 무관하고, `node-v0.2.0`을 package.json이 0.1.0인 채로
// 밀면 node 자신의 가드가 첫 스텝에서 잡는다 — 반쯤 적용된 범프는 **해를 끼칠 수 있는 각
// 지점에서 이미** 잡힌다. 남는 역할은 조율 실수 알림뿐이고, 그건 경고가 할 일이다.
//
// 아래 두 가지는 버저닝 정책과 무관한 불변식이라 **오류로 유지**한다:
//   (1) Java reactor 내부 7개 POM의 문자열 동일(같은 reactor의 한 버전이므로)
//   (2) 추출 실패(가드가 조용히 무력화되는 것을 막는다)
const warnings = []
if (bases.size > 1) {
  warnings.push(
    `언어 간 기저 버전이 갈렸다(${bases.size}종) — 의도한 것이면 무시해도 된다(언어별 독립 버저닝은 SECURITY.md가 명시한 정책이다). 조율 릴리스를 하려던 것이라면 하나를 빠뜨린 것이다:\n` +
      [...bases].map(([b, who]) => `      ${b}: ${who.join(' · ')}`).join('\n'),
  )
}

if (listMode) {
  // 기계가독 출력 — 소비자(install-verify.sh)는 탭 구분 두 컬럼만 기대한다. 경고(기저 버전
  // 갈림)는 사람용 신호라 여기서는 내지 않는다 — 언어별 독립 버저닝이 정책이므로 갈림 자체가
  // 파생을 막을 이유가 아니다. 추출 실패는 동일하게 하드 실패.
  if (errors.length) {
    for (const e of errors) console.error(`::error::${e}`)
    process.exit(1)
  }
  // ⚠️ 하네스 핀 드리프트는 여기서 **차단하지 않는다**(위 harnessErrors 선언부의 근거). 그러나
  // 조용히 넘기지도 않는다 — stderr로 경고를 낸다. stdout의 두 컬럼 계약은 그대로다(소비자는
  // stdout만 읽는다). 차단은 plain 모드(repo-hygiene 머지 게이트)가 한다.
  for (const e of harnessErrors) console.error(`::warning::${e}`)
  for (const [lang, v] of found) console.log(`${lang}\t${v}`)
  process.exit(0)
}

for (const [lang, v, where] of found) console.log(`  ${lang.padEnd(8)} ${v.padEnd(18)} ${where}`)
for (const w of warnings) console.log(`::warning::${w}`)
// plain 모드에서는 하네스 핀 드리프트도 치명적이다 — 이 모드가 도는 자리(repo-hygiene 머지 게이트 ·
// install-smoke)는 "리포가 정합한가"를 묻는 자리이고, 거기서는 사람이 고쳐야 한다.
const fatal = [...errors, ...harnessErrors]
if (fatal.length) {
  for (const e of fatal) console.log(`::error::${e}`)
  console.log(`\n버전 SSOT 검사 실패 — ${fatal.length}건`)
  process.exit(1)
}
console.log(
  `\n버전 SSOT 검사 통과 — ${found.length}개 언어(go·php는 태그가 SSOT라 대상 아님)` +
    (warnings.length ? ` · 경고 ${warnings.length}건(기저 버전 갈림 — 차단하지 않는다)` : ''),
)
