---
paths:
  - "java/**"
  - "kotlin/**"
  - "python/**"
  - "node/**"
  - "go/**"
  - "dotnet/**"
  - "php/**"
  - "rust/**"
  - "ruby/**"
---
<!-- doc-budget: max-bytes=10681 -->
<!-- 10522 → 10681 (2026-12-23 · jwt-signed-token-divergences): 래칫 조건 (1) — Token kind 줄에 토큰 모양 넷을 넣었다; 아홉 언어 시험 `jwt.?shape` 가 잰다(수정 전 RED: 아홉 언어 모두 — 측정표는 PR 본문). -->
<!-- 10442 → 10522 (2026-12-21 · public-internal-url-split-absent): 래칫 조건 (1) — 교환: 「issuer = {serverUrl}/realms/ · OIDC URL 전부 그것」은 frontendUrl 로 거짓이 되어 지웠고, 그 자리를 아홉 언어 시험 `frontend.?url` 이 잰다(수정 전 RED: go 5/6 · node 53/61 · dotnet 39/45 · rust 5/6 · ruby 32/32 · java 8/9 · php 24/24 · python 17/17 · kotlin 컴파일 실패). 실 Keycloak 26.6 실측(hostname v2 + backchannel-dynamic · realm frontendUrl): iss 는 공개 URL, 그랜트 · refresh · introspection · logout POST · JWKS 는 내부 URL 에서 성공. -->
<!-- 10164 → 10442 (2026-12-18 · error-message-surface-unspecified 서버 본문 갈래): 래칫 조건 (1) — admin 오류 본문 줄은 여섯 언어 시험 `admin.?body.?withheld` 가 잰다(수정 전 RED: go 7 · node 44 · .NET 19 · java · kotlin · python 전부 — 측정표는 PR 본문). 판정 PM 봉인 S = Grok S(위임). -->
<!-- 10016 → 10164 (2026-12-14 · config-server-url-issuer-normalisation): 래칫 조건 (1) — serverUrl 줄에 빈 포트 · userinfo 거부와 정규형(scheme 소문자 · 포트 앞 0 · 80/443 제거 · host 그대로)을 넣었다; 아홉 언어 시험 `config.?server.?url`(정규형 시험 이름은 `canonical` 도 맞는다 — 수정 전 RED: go 5 · node 42 · rust 5 · java 7 · kotlin 6 · .NET 39 · python 17 · ruby 21 · php 15)이 잰다. 실 Keycloak 26.6.4 실측: iss 는 scheme 소문자 · 기본/앞 0 포트 제거, host 대소문자는 보존(`--hostname=http://LocalHost:…` 도). -->
<!-- 9921 → 10016 (2026-12-14 · discovery-roundtrip-divergence): 래칫 조건 (1) — realm/issuer 줄에 「JWKS 포함 · discovery 문서를 읽지 않는다」를 넣었다; 시험 `discovery.?document.?never.?fetched`(node · .NET — 수정 전 RED: node 그랜트 다섯이 discovery 의 /ALT 로, .NET 검증기가 discovery 의 jwks_uri 로)가 잰다. 일곱은 스텁 실측 0 건(PR 본문). -->
<!-- 9700 → 9921 (2026-12-14 · config-validation-gaps): 래칫 조건 (1) — 새 「Config serverUrl · expectedAudience」 줄은 아홉 언어 시험 `config.?server.?url` · `expected.?audience.?empty` 가 잰다(수정 전 RED: python · go · php 전부, rust 일부, node `http:foo`, java `http://:8080`). -->
<!-- 9560 → 9700 (2026-12-12 · 묶음 y2 #1389–#1395): 래칫 조건 (1) — Admin path 줄에 UTF-8 거부를 넣었다; 시험 `admin.?path.?segment`(unencodable)가 잰다(수정 전 RED 언어별 30–210). 거부 문구: `admin request failed: a path segment has no valid UTF-8 encoding`. -->
<!-- 9500 → 9560 (2026-12-11 · 묶음 y #1387): 래칫 조건 (1) — Admin path 줄에 php import 되읽기를 넣었다; 시험 `admin.?path.?segment` 가 잰다(수정 전 RED 10/16). -->
<!-- 9267 → 9500 (2026-12-11 · 묶음 x #1380 – #1384): 래칫 조건 (1) — 새 「설정 realm」 줄은 여섯 언어 시험이 잰다(이름이
     `config.?realm.?dot.?segment` 에 맞는 것: java · kotlin #1380 · go #1381 · python #1382 · php #1383 · .NET #1384). 수정 전 RED:
     여섯 모두 `.` · `..` 를 받았다(와이어 — go · java · kotlin 날것, python · php · .NET realm 조각 접힘). 교환 — 「아직 밖: 설정 realm 과
     …」 문장은 이 변경으로 거짓이 되어 php 되읽기 한 줄로 바꿨다. -->
<!-- 8973 → 8970 (2026-12-05 · 묶음 v #1318 – #1322): 「Admin success body」 의 한정어 둘(「non-empty」 · 「`application/json`」)을
     규칙으로 바꿨다 — 미디어 타입은 토큰 응답과 같은 판정(아래 「OAuth error code」 의 「all its Content-Type lines joined — a comma
     anywhere is not」)이고, 빈 본문은 204 를 포함해 not json 이다(204 는 내용이 없다 — RFC 9110 §15.3.5). 아홉 레인의
     `admin.?rest.?charset` 시험이 미디어 타입 칸과 빈 본문 · 204 칸을 잰다. 증가분 12B 는 「Success status」 줄의 「names matching 」
     (15B)을 이 줄과 같은 꼴로 맞춰 갚았다 — 판정(정규식)은 그대로다. 「본문을 인용하지 않는다」는 여전히 적지 않는다 — go 만 고정
     문구로 바꿨고(#1319) 다른 레인의 원인 사슬은 재지 않았다. -->
<!-- 8970 → 9267 (2026-12-06 · 묶음 w): 래칫 조건 (1) — 증가분이 **그 주장을 다시 재는 명령**을 사 온다. 새 「Admin path」 줄은
     아홉 언어 시험이 잰다 — 이름이 `admin.?path.?segment` 에 맞는 것(go · .NET #1328 · java · kotlin #1329 · node · ruby · rust #1330 ·
     php #1331 · python #1332). 수정 전 RED: node · ruby · rust · php · python · .NET 은 `..` 가 realm 경로로 접혔고 java · kotlin · go
     는 `..` 를 날것으로(Keycloak 400) 보냈다. 「Admin success body」 의 「top level」 칸은 `admin.?rest.?charset` 시험이 잰다(#1325 –
     #1327). 판정 방법(날것 요청 대상 · 고정 문구 · 대문자 16진)은 시험과 아래 주석에 있다. 옛 이력(8674 → 8973)은 git log(f43ec4f5). -->
<!-- 8535 → 8674 (2026-12-05): 래칫 조건 (1) — 증가분이 **그 주장을 다시 재는 명령**을 사 온다. 쓸 수 없는 본문에 0x00 을 넣었고
     (BOM 없는 UTF-16 도 이것으로 덮인다), Content-Type 은 모든 줄을 이어 판정하며 쉼표가 어디든 있으면 application/json 이 아니라고
     적었다. 둘 다 아홉 언어 시험이 잰다 — 이름이 `nul.?byte` · `duplicate.?content.?type` 에 맞는 것. 쉼표 규칙은 수정 전 main
     f8b514c6 에서 아홉 레인 모두 RED 칸이 있었고(#1306 – #1310), 0x00 칸은 수정 전에도 초록인 고정이다(등록부
     content-type-duplicate-divergent · body-nul-tests-unpinned). **교환** — 이 변경으로 거짓이 된 것: 쓸 수 없는 본문의 목록을
     전부로 읽으면 0x00 본문이 빠져 거짓이었고, 「media type `application/json`」 은 줄이 둘인 200 에서 무엇을 판정하는지 말하지
     않아 레인마다 첫 줄 · 이은 값으로 갈렸다(아래 8269 → 8535 주석의 「0x00 … 적지 않았다」 는 이 변경으로 풀렸다). -->
<!-- 8269 → 8535 (2026-12-05): 래칫 조건 (1) — 증가분이 **그 주장을 다시 재는 명령**을 사 온다. 쓸 수 없는 본문에 앞머리 BOM
     (EF BB BF)을 넣었고, 토큰 상한 절에 id_token 상한(E1)을 넣었다. 둘 다 아홉 언어 시험이 잰다 — 이름이 `leading.?bom` ·
     `id.?token.?cap` 에 맞는 것. 수정 전 main 1b6ac8b8 에서 레인마다 RED 칸이 있었다(등록부 token-response-lenience-divergent ·
     exchange-id-token-preparsed, #1301 – #1304). **교환** — 이 변경으로 거짓이 된 것: 쓸 수 없는 본문의 목록을 전부로 읽으면 BOM
     본문이 빠져 거짓이었고, java · kotlin · node · rust README 의 「id_token 은 디코드 전에는 상한을 지키지 않는다」는 E1 로 거짓이
     되어 같은 커밋이 고쳤다. 0x00 · BOM 없는 UTF-16 본문은 적지 않았다 — 그 시험이 다섯 레인(node · go · .NET · php · rust)에
     없다(등록부 body-nul-tests-unpinned). -->
<!-- 7976 → 8269 (2026-12-04): 래칫 조건 (1) — 증가분이 **그 주장을 다시 재는 명령**을 사 온다. 「OAuth error code」 에 쓸 수 없는
     본문(UTF-8 아님 · 짝 없는 서러게이트 · 한 객체에서 같은 이름 두 번)의 규칙을 넣었고, 아홉 언어 시험이 잰다 — 이름이
     `repeated.?member.?name` 에 맞는 것. 수정 전 main aa0a5339 에서 레인마다 RED 칸이 있었다(등록부
     token-response-duplicate-error-differential · oauth-error-invalid-utf8-400-divergent, #1296 – #1299). **교환** — 이 변경으로
     거짓이 된 구절 셋을 바꿨다: 「whose `error` … fails like a 400 carrying it」 · 「a JSON-object body's `error` counts」 는 쓸 수 없는
     본문에서 거짓이라 「usable body's」 · 「that `error`」 로 좁혔고, 「edge gaps」 포인터는 그 항목이 닫혀 남은 것(php VT 잔여)만 가리킨다. -->
<!-- 7890 → 7976 (2026-12-04): 래칫 조건 (1) — 증가분이 **그 주장을 다시 재는 명령**을 사 온다. 「OAuth error code」 의 Content-Type
     문장을 토큰에서 네 경로(그랜트 · introspection · provider · admin 자기 그랜트)로 넓혔고, 넓힌 몫은 아홉 언어 시험이 잰다 — 이름이
     `introspection.?content.?type`(열아홉 칸) · `admin.?grant.?content.?type`(아홉 칸)에 맞는 것. 수정 전 main 7d942fe2 에서 레인마다
     RED 칸이 있었다(등록부 introspection-admin-content-type-divergent). **교환** — 이 변경으로 거짓이 된 문장은 이 파일에 없어, 그 문장의
     주어를 앞 문장의 네 경로 목록으로 받아(「In all four」) 따로 적던 「On the token endpoint」 를 덜었다(7890 과 같은 부류). 끝말 문장이
     읽을 수 없는 본문 · 공백 집합의 가장자리까지 덮는다고 읽히던 것(Grok 레그 L Q2)은 .NET 예외와 같은 꼴의 등록부 포인터로 좁혔다. -->
<!-- 7374 → 7661 (2026-11-23): 래칫 조건 (1) — 증가분이 **그 주장을 다시 재는 명령**을 사 온다. 새 「Success status」 줄은 아홉
     언어 시험 하나씩이 잰다 — 이름이 `non.?200.?success.?status` 에 맞는 것(네 레인 × 201 · 202 · 203 · 204 · 206 · 299 와 대조군
     200, 레인 카나리아 표 `lc_status200_canary` 가 그 레인 실행에서 돌아 통과했는지 대조한다 — 등록부
     token-success-status-range-divergent). **교환** — 「OAuth error code」 줄의 「success-status」 는 이제 200 하나라 「200」 으로
     좁혔다(범위로 읽으면 201 이 그 문장의 성공 상태로 읽힌다 — 201 은 이제 오류 상태의 길이다). -->
<!-- 7167 → 7374 (2026-11-21): 래칫 조건 (1) — 증가분이 **그 주장을 다시 재는 명령**을 사 온다. 「OAuth error code」 줄에 더한
     문장(모든 레인이 어느 상태에서든 코드를 코드 칸에 싣고, 실린 것이 없으면 비운다 — .NET 의 reason phrase 밖)은 여섯 언어의 칸
     시험이 잰다 — 이름이 `error.?status.?(oauth|carries)` 에 맞는 것(A 400 invalid_grant · B 401 invalid_client, 수정 전 42d8858b 에서
     열여섯 칸 RED — 등록부 oauth-error-code-surface-divergent). **교환** — 이 변경으로 거짓이 된 문장은 이 파일에 없어, 머리 문장이 이미
     말하는 「Change either one in all nine at once」 를 덜었다(#1184 가 「Move all nine at once」 둘을 덜어 낸 것과 같은 부류). -->
<!-- 7062 → 7167 (2026-11-20): 래칫 조건 (1) — 증가분이 **그 주장을 다시 재는 명령**을 사 온다. 「OAuth error code」 줄에 더한
     문장(성공 상태의 토큰 · introspection 응답이 비어 있지 않은 문자열 `error` 를 실으면 400 처럼 실패하고 그 안의 것은 쓰지
     않는다)은 아홉 언어 레인 시험이 잰다 — 이름이 `success.?status.?oauth.?error` 에 맞는 것, 200 의 B1 · B2 와 겹침 벡터, 수정 전
     350836b9 에서 아홉 모두 RED(등록부 auth-2xx-error-code-divergent). **교환** — 이 변경으로 거짓 · 중복이 된 문장은 이 파일에 없어, 머리 문장(「Only what the nine
     must move **together** lives here」)이 이미 말하는 「Move all nine at once」 둘(Token-response cap · Inbound token cap)을 덜었다. -->
<!-- 6807 → 7062 (2026-11-11): 래칫 조건 (1) — 증가분이 **그 주장을 다시 재는 명령**을 사 온다. 새 「OAuth error code」 줄은
     여덟 레인의 echo 시험(`OAuthErrorCodeEcho*` · `*oauth_error_code_echo*` — 수정 전 main 에서 RED, 대조군 「코드는 실린다」
     는 초록)이 재고 node 는 코드를 싣지 않는다(실측). 아홉이 함께 움직이는 새 규칙이라 이 파일이 자리다(등록부
     token-error-code-secret-echo · oauth-error-field-echo-unmasked — 판정 PM · Grok 일치, 사람 위임 「권장안」). **교환** — 이
     변경으로 거짓이 된 문장은 이 파일에 없어, 경위 문장 「`.NET`'s README never makes the claim.」을 덜어 순증을 줄였다. -->
<!-- 6633 → 6807 (2026-10-29): 래칫 조건 (1) — 증가분이 **그 주장을 다시 재는 명령**을 사 온다. 새 「Response read deadline」
     줄은 다섯 레인(java·kotlin·python·ruby·.NET JWKS)의 `ResponseReadDeadline*` 흘리기 시험(수정 전 RED 7 s → 1.4 s ·
     대조군 멈춤·정상)이 재고, 남은 칸은 등록부 항목이 소유한다(판정 2026-10-29 사람 위임 「권장안」). **교환** — 이 변경으로
     거짓이 된 문장은 없어, 한 언어 사실의 포인터 「Rust needed one more thing — cold load outside the single-flight lock」
     (원천은 `rust.md` 74행 · 이 파일 머리가 `<lang>.md` 로 보내라는 부류)를 지웠다. -->
<!-- 6348 → 6633 (2026-10-29): 래칫 조건 (1) — 증가분이 **기계 검증을 사 온다.** 새 「JWKS key-set lifetime」 줄의 300 은
     `test-security-defaults.sh` 1h 축(아홉 선언 · 대조군 넷)과 4절 소유자 축이 대조한다 — 아홉이 함께 움직이는 새 값이다
     (판정 2026-10-29 사람 위임 「권장안」 — 등록부 `jwks-cache-lifetime-divergent`). **교환** — 같은 커밋이 거짓 하나와 사본
     하나를 지웠다: 66행의 「WARM-cache only … needs a populated cache」(만료된 집합도 콜드 길이다 — 이제 「fresh-cache」)와
     80행의 「per-language ceiling — Nimbus cache TTL」(그 TTL 이 이제 이 300 이라 새 줄 한 문장으로 들어갔다). -->
<!-- 6141 → 6348 (2026-10-29): 래칫 조건 (1) — 증가분이 **기계 검증을 사 온다.** 새 「Admin bearer grammar」 줄은
     `test-security-defaults.sh` 1g 축(양성·음성 대조)이 아홉 시험표가 같은 정본 행 스물을 갖는지로 대조한다 — 아홉이
     함께 움직이는 새 규칙이라 이 파일이 자리다(판정 2026-10-29 사람 위임 「권장안」 — 등록부 `bearer-token-grammar-divergent`).
     **교환** — 이 변경으로 거짓이 된 문장은 이 파일에 없어, 58행의 경위 머리(「Dropping 60s was a trade, not a
     tightening:」)를 덜어 순증을 줄였다. 판정(30s 의 맞교환)은 남았다. -->
<!-- 5902 → 6141 (2026-10-27): 래칫 조건 (1) — 증가분이 **기계 검증을 사 온다.** 새 「Inbound token cap」 줄은
     두 번 대조된다 — 아홉 선언이 256000 인가(`test-security-defaults.sh` 1f 축, 대조군 넷)와 이 줄의 수가
     `SD_JWT_CAP` 인가(같은 파일 4절 소유자 축). 아홉이 함께 움직여야 하는 새 값이라 이 파일이 자리다(사람 판정
     2026-10-27 「결정안 모두 권장안으로」 — 등록부 `inbound-token-cap-divergent`).
     **교환** — 같은 커밋이 46행의 「`paths:` lists all nine directories, so this file loads with any of them.」를
     지웠다: 머리의 `paths:` 가 그 사실의 원천이고(같은 사실을 두 곳에 적지 않는다), 판정 방법은 담지 않는다. -->
<!-- 5620 → 5902 (2026-10-05): 래칫 조건 (1) — 증가분이 **기계 검증을 사 온다.** 새 「Token-response cap」
     줄은 두 번 대조된다 — 아홉 선언이 1048576 인가(`test-security-defaults.sh` 1e 축)와 이 줄의 수가
     `SD_TOKEN_CAP` 인가(같은 파일 4절 소유자 축, 값 대조군 포함). 인상분(+282B)은 그 한 문단보다 작다.
     **교환** — 같은 커밋이 거짓 둘을 지웠다: 「자체 게이트는 다섯(python·go·rust·php·ruby)」(node 가 여섯째다)
     과 「node 는 jose 의 쿨다운이 한 번을 허용한다」(node 는 `cooldownDuration: 0` 이고 자기 창을 시도할 때
     찍는다 — `node/src/jwt.ts` `remoteJwksWithRefetchWindow`). 새 재조회 규칙 줄은 기계 대조가 없고 행동은
     언어별 시험이 진다(python `test_jwks_window_cancellation.py` · java `JwksCancellationTest` 등).
     ⚠️ **압축을 먼저 했다** — 초안 적재 6457B(+844) → 5902B. 지운 것은 세 부류뿐이다: 경위(2026-07-31 정렬 ·
     10/30/60 · 6배 — 가드 머리가 소유), 다른 문장이 이미 말하는 반복(「Do not read …」 · 「Only the two
     Nimbus-backed SDKs overclaimed」 · 「Do not write "configurable in all nine"」 · 「Not repeated here …」 —
     마지막 것은 루트 CLAUDE.md 의 「같은 사실을 두 곳에 적지 않는다」가 상주한다), 한 언어 사실(jose 의
     `cooldownDuration` — 이 파일 머리가 `<lang>.md` 로 보내라는 부류). 재현 명령·수치·판정 이유는 전부 남겼다. -->
<!-- 5500 → 5620 (2026-09-06): 래칫 조건 (1) — 증가분이 **기계 검증을 사 온다.** 이 절은
     「java·kotlin 은 NOT measured」라고 적고 있었고, 그것이 열린 항목의 근거였다. 이제 쟀고
     (20 검증 → 요청 2) 그 값을 `JwksColdCacheOutageTest`(두 JVM 레인)가 대조군과 함께 고정한다.
     ⚠️ 압축을 먼저 했다 — 초안 355B 를 113B 로 낮춘 뒤 남은 만큼만 올렸다. 그 아래로 깎으면
     「왜 유계인가」(Nimbus 가 source 를 rate-limit 한다)가 사라져 다음 세션이 다시 연다.
     ⚠️ 이 인상은 사람 리뷰 대상이다 — PR 본문에 명시했다. -->
<!--
  4824 → 5500 (2026-09-04). 래칫 인상 사유는 규약 (2) — **이 문서의 역할이 넓어졌다.**
  여기까지 이 파일은 「아홉 언어가 함께 움직여야 하는 값」만 담았다. 이제 그 값들이 **캐시가 찬
  뒤에만 성립한다**는 실측 조건을 함께 담는다. 그 조건이 없으면 27·29행의 숫자가 무조건적인
  보장으로 읽힌다(실제로 그렇게 읽혀 여덟 README 가 거짓을 적었다).

  압축으로 지불하려 했고 일부는 지불했다 — 29행이 27행의 다섯 언어 목록을 그대로 반복하던
  것을 지웠다. 남은 초과분은 **프로브 레시피와 일곱 숫자**다. 이것을 지우면 다음 세션이 판정을
  재현할 수 없고, 그때는 「압축이 아니라 손실」이라는 것이 이 저장소의 명문 규칙이다.
  ⚠️ 사람이 이 판정에 동의하지 않는다면 되돌릴 자리는 31행 한 문단이다.
-->

# Cross-language security invariants

Only what the nine must move **together** lives here — changing one language alone is itself the defect; a one-language security fact belongs in `.claude/rules/<lang>.md`.

## Aligned defaults — JWKS minimum refetch interval and `clockSkew` (both 30s)

⚠️ **The JWKS minimum refetch interval defaults to 30 seconds in all nine languages.** 30s equals Nimbus's `DEFAULT_RATE_LIMIT_MIN_INTERVAL`, which makes it **the only candidate with an external justification**.

<!-- 왜 30s 인가의 대가: 키 회전 복구 창은 반이 되지만 rate limit 이 두 배 자주 열린다 — DoS 증폭 두 배. -->

⚠️ **The ceiling is not "one refetch per window" everywhere.** The six that gate it themselves (python · go · rust · php · ruby · node) allow exactly one. **Java and Kotlin allow two** — Nimbus's `RateLimitedJWKSetSource` opens each window with one request already credited. To reproduce: tighten each SDK's own rate-limit test to `<= 1` and it reports `실제 2` for a flood of 8 unresolved key ids. The JVM consumer docs must say "no more than two".

⚠️ **Do not "fix" the other seven — they were already right.** Node's first test bounds hits at `<= 2`, which reads like the same defect, but its per-window test pins exactly one.

⚠️ **Stamp the forced-refetch window when the fetch is decided, not when it succeeds** — a success-only stamp leaves it open through an outage. So a 503 spends the window too, and a stamped fetch must run to completion under the SDK's own HTTP timeouts, whatever the caller cancels; **never roll the stamp back on cancellation** (python: each cancelled forged-kid validation then cost an IdP request — 10 vs 1).

⚠️ **Every count above is fresh-cache only — the 30s gate never sees the initial load or a reload after the key set expires**, because it sits on the *forced* (unresolved-kid) path, which needs a fresh cache. ⚠️ **java·kotlin were already at 2 and were not changed** (2026-09-06): Nimbus rate-limits the *source*, so it covers the cold load the other seven missed. `JwksColdCacheOutageTest` pins both lanes — control interval 0 → **20**.
<!-- 측정(2026-11-17 에 주입 문단에서 옮김 — Token kind 절의 자리, 판정 방법은 그대로): Probe (2026-09-04 · cold cache · JWKS 503 ·
     20 validations · IdP requests) before → after: rust·go·python·php·node·ruby all 20→1; dotnet 40→2 (two requests per
     validation there, so one window costs two). Healthy controls (20 forced) stayed 1-4. -->

**The fix, in all seven** (reference: `ruby/lib/keycloak_sdk/jwks_store.rb`): back off *failed* fetches — 0.2s doubling to a 5s cap, jitter ×[0.5, 1.0) — and inside the window fail immediately **without touching the IdP**. Four rules, each measured: (1) ⚠️ **never reuse the 30s here** — one transient 503 would mean "no token validates for 30s", worse than the defect; (2) ⚠️ **never sleep** — pacing retries is the consumer's job, not a library's; (3) ⚠️ **success resets the counter**, or a long-lived process stays pinned at the cap; (4) ⚠️ **a warm-cache unresolved-kid rejection is not a fetch failure** — counting it lets a forged-kid flood raise the backoff and block legitimate tokens (node: `JWKSNoMatchingKey` and `remote.fresh` never count).

⚠️ **`.NET` refetches on a bad signature too — the other eight do not.** `Microsoft.IdentityModel` reads a *recoverable* signature failure as a key-rotation signal and calls `RequestRefresh()` (an `aud`/`exp` rejection does not); disabling it means giving up genuine rotation refresh. The same 30-second interval is what bounds it. Detail and the "do not assert zero refetches" rule: `.claude/rules/dotnet.md`; consumer wording: `SECURITY.md` and `dotnet/README.md`.

⚠️ **The interval is consumer-configurable in all nine.** `.NET` takes it on `KeycloakConfig.JwksMinRefetchSeconds` (into `JwtValidatorOptions.RefreshIntervalSeconds`), at least 1 — `Microsoft.IdentityModel` refuses a shorter one.

**`clockSkew` (the `exp`/`nbf` tolerance on a JWT) is the same invariant and is likewise 30 seconds** — if it grows in one language, expired tokens live longer in that language alone.

The guard is `scripts/test/test-security-defaults.sh`, which inspects the code, the docs and the secondary definition sites.

## JWKS key-set lifetime

⚠️ **A key set expires 300 seconds after its fetch, in all nine; an expired set is a cold cache** — the next validation refetches on the cold-load path (same single flight and backoff) and a failed refetch rejects, no stale fallback: an unreachable JWKS and a removed key look the same. On Java and Kotlin it is the Nimbus TTL, so the 30s values must stay below it. Guard: axis 1h.

## Token-response cap

⚠️ **Token-endpoint and introspection response bodies are capped at 1,048,576 bytes in all nine** — ≈16× the longest Bearer Keycloak 26.6 accepts by default (65,459 B; one more is HTTP 431), so it refuses no token a default server accepts. Guard: axis 1e of `scripts/test/test-security-defaults.sh`.

## Inbound token cap

⚠️ **Validators reject a token over 256,000 bytes in all nine, before any decode or JWKS load** — the libraries decode before the signature (up to ≈203 B per input byte, measured 2026-10-27); the value is Microsoft.IdentityModel's default. Guard: axis 1f. **A 200 token response whose `id_token` string is over that many UTF-8 bytes is refused before anything decodes it, nonce or not — no code, ending `token response id_token exceeds 256000 bytes`.** Tests: `id.?token.?cap`.

## Admin bearer grammar

⚠️ **All nine trim SP·HTAB·CR·LF at both ends and send only a non-empty RFC 6750 `b64token`, else no request**; no provider caches a refused token, and java·kotlin·php refuse at grant one that needs trimming. Guard: axis 1g.

## Response read deadline

⚠️ **A response the SDK reads must arrive in full within the configured timeout, counted from send** — a per-read timeout alone lets a trickle hold one call for ≈ cap × timeout. Tests: `ResponseReadDeadline*` — no known gap left in the nine.

## Success status

⚠️ **A token or introspection response succeeds only at HTTP 200; any other status, 201–299 too, takes the lane's error path — no token, no introspection result, no admin request, the lane's error class.** Tests: `non.?200.?success.?status`.

## Admin success body

⚠️ **A facade read uses a 2xx body only as `application/json` (as below) UTF-8 JSON text at any `charset` — not empty, no leading EF BB BF or 0x00, valid UTF-8 in unbound members too, top level array of objects (list) or object (get) — else the lane's `not json` error; not `raw()` or error bodies.** Tests: `admin.?rest.?charset`.
⚠️ **Admin error server text (.NET · Go · Node message; Java · Kotlin · Python `keycloakError`) holding the bearer its request sent — or, in a message, CR/LF — becomes `response body withheld`; php · ruby · rust carry none; not `raw()`.** Tests: `admin.?body.?withheld`.

## Admin path

⚠️ **A facade get · update · delete sends an id/name as one segment, UTF-8 bytes outside `A-Z a-z 0-9 - . _ ~` as `%XX` (raw target), and refuses exactly `.` · `..` and a value with no valid UTF-8 encoding pre-send with its transport error (Rust cannot hold one); php `import` re-reads by its body id the same way.** Tests: `admin.?path.?segment`.
<!-- 왜: HTTP 클라이언트가 점 조각을 풀어 users.delete("..") 가 DELETE /admin/realms/<realm>/ 이 됐고, Keycloak 26.6 은 그 요청에
     204 로 realm 을 지운다(docker 실측, 묶음 w). 「풀면 값이 돌아온다」 판정은 `\` · `.%2E` 를 놓친다 — WHATWG 파서와 curl 이 그것을
     `/` · `..` 로 읽는다. %XX 는 대문자 16진, 거부 문구는 아홉이 같다: `admin request failed: a path segment cannot be "." or ".."`
     (시험이 고정한다). get 의 `null` 은 배열도 객체도 아니다. -->

⚠️ **A configured realm exactly `.`/`..` fails config; else issuer = `{frontendUrl, else serverUrl}/realms/` + UTF-8, `A-Za-z0-9-._~'` kept, rest uppercase `%XX` (Keycloak's `iss`), as is the authorization URL; all the SDK sends to (JWKS, admin too) uses serverUrl — no SDK reads a discovery document.** Tests: `config.?realm.?dot.?segment` · `realm.?issuer.?segment` · `admin.?self.?grant.?realm` · `discovery.?document.?never.?fetched` · `frontend.?url`.
<!-- 왜(묶음 z1 #1407 – #1414): Keycloak 26.6 은 공백 · % · ' · < > ^ ` { | } · 제어문자 · 비ASCII 가 든 realm 이름을 받고, 그 iss ·
     discovery issuer 는 위 형태다(docker 실측 — `'` 만 날것). 날것 realm 으로 issuer 를 만든 여덟 언어가 그런 realm 의 토큰을 전부 issuer
     불일치로 거부했다(.NET 은 discovery issuer 로 통과). admin 경로 조각(위 줄)은 `'` 도 %27 로 내고 그대로 둔다 — Keycloak 은 둘 다
     받는다. python 은 UTF-8 이 없는 realm(짝 없는 서로게이트)을 클라이언트 생성 때 KeycloakConfigError 로 거부한다.
     discovery(2026-12-14 · discovery-roundtrip-divergence): node 그랜트 · introspection 이 discovery 가 이름 댄 엔드포인트로
     client_secret 을 보냈고(discovery 500 이면 그랜트 전부 실패), .NET 검증기가 discovery 의 jwks_uri 를 issuer 대조 없이 따랐다 —
     일곱은 이미 조립만 했다(스텁 실측). -->
⚠️ **Config refuses a serverUrl (or frontendUrl) but `http(s)://` + host, port 1–65535 (not empty), no userinfo, `?` `#` space or control, never echoing it; every URL then uses scheme lowercased, port without leading zeros or 80/443, host verbatim (Keycloak's `iss` keeps its case); `expectedAudience` `""` is unset.** Tests: `config.?server.?url` · `expected.?audience.?empty`.

## OAuth error code

⚠️ **An auth error carries the IdP's OAuth `error` — field or message — only as `[a-z_]{1,64}` that overlaps no sent secret ASCII-folded, cut to `[a-z_]` (if any)** — an echoing IdP put the secret there. **A body not UTF-8, starting with EF BB BF, holding a 0x00 byte, with an unpaired surrogate escape, or naming a member twice in one object (unescaped) is unusable: no code at any status, refused at 200 `application/json`, a repeat ending `<token|introspection> response names a member more than once`.** **A 200 token or introspection response whose usable body's `error` is not null or `""` fails like a 400 carrying it; nothing in it is used.** Every lane (grants, introspection, token provider, admin self-grant) puts it in the code field at any status, empty when none counts — except .NET's reason phrase (registry `dotnet-oauth-error-reason-phrase`). **In all four, that `error` counts at any Content-Type; any other 200 is used only as media type `application/json`, judged on all its Content-Type lines joined — a comma anywhere is not** — else no code, message ending `<token|introspection> response Content-Type is not application/json` (php VT residual: registry `media-type-trim-set-divergent`). Tests: `OAuthErrorCodeEcho*` · `*oauth[-_]error[-_]code[-_]echo*` · names matching `success.?status.?oauth.?error` · `error.?status.?(oauth|carries)` · `(token|introspection|admin.?grant).?content.?type` · `repeated.?member.?name` · `leading.?bom` · `nul.?byte` · `duplicate.?content.?type`.

## Token kind

⚠️ **All nine: the access `validate` accepts only payload `typ` `Bearer`·`DPoP`, ASCII case ignored (Keycloak's own `TokenTypeCheck`); id_tokens need `typ` `ID`, then `azp` (OIDC Core §3.1.3.7).** **A rejection quotes no value the token chose — not in its message or cause chain** (log forgery). Tests: `token.?value.?echo`.
⚠️ **All nine refuse a header with `crit`, whatever it names; `exp` is a finite JSON number, `iss` a string, the payload an object.** Tests: `jwt.?shape`.
<!-- 왜: 그 전에는 id_token(aud = client id = 기본 expected audience)이 액세스 토큰으로 통과했고(#1131 거부 목록), 거부 목록은
     typ 이 없는 JARM 인가 응답 JWT(26.6.9 AuthorizationResponseToken — realm 키 서명, aud = client id)를 받았다. 허용 목록이
     대소문자를 무시하는 이유: formatTokenType 이 클라이언트 옵션으로 "bearer" 를 쓰고, Keycloak 의 TokenVerifier.TokenTypeCheck
     가 equalsIgnoreCase 다(DPoPUtil.withDPoPVerifier 가 Bearer · DPoP). 실서버 측정: python/tests/integration/test_token_kind_it.py.
     id_token 경로는 코드 교환과 공개 `validateIdToken`(언어별 이름) 둘이 함께 쓰는 한 함수다.
     id 쪽이 허용 목록인 이유: Keycloak 26.6.9 의 IDToken 생성 자리는 TokenManager.generateIDToken 하나(늘 "ID")이고, 액세스
     토큰은 클라이언트 옵션으로 소문자 "bearer" 가 된다(formatTokenType) — 거부 목록이면 aud 에 client id 가 든 그 토큰을 놓친다. -->

## Secret memory hygiene — it has a boundary (do not oversell it)

⚠️ **This is not an end-to-end erasure guarantee.** Java's `KeycloakConfig` holds the secret as a `char[]` (defensive copies), but the libraries underneath — Nimbus `Secret`, the admin client, Python's `str` — require a `String`, so **at the point of use it is copied into a `String` that cannot be erased**. Defence in depth, nothing more. PHP and Ruby cannot do it at all at the language level (`.claude/rules/php.md` · `ruby.md`).

So **do not write "secrets are erased from memory" in consumer documentation.** Overselling makes a consumer skip the mitigations that work — short TTLs, process isolation.
