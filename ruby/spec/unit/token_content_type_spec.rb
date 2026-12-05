# frozen_string_literal: true

require "spec_helper"

# 토큰 엔드포인트 응답의 Content-Type 이 판정을 바꾸지 않는다 — 코드 칸은 본문이 정한다(.claude/rules/security.md 「OAuth error
# code」 — 어느 상태에서든 코드 칸에 싣는다). Java · Kotlin `TokenContentTypeTest` 동형.
#
#   · C-T1 200 이 아닌 상태: 본문이 JSON 객체면 그 `error` 를 기존 규칙(`OAuthErrorCode`)으로 `oauth_error` 에 싣는다 —
#     Content-Type 이 무엇이든, 헤더가 없어도.
#   · C-T2 200 의 본문이 JSON 객체이고 `error` 가 null 도 "" 도 아니면 그것을 실은 400 처럼 실패한다 — Content-Type 이 무엇이든.
#   · C-T3 그 밖의 200 은 미디어 타입(첫 `;` 앞 · 앞뒤 SP/HTAB 뺌 · ASCII 대소문자 무시)이 정확히 `application/json` 일 때만
#     성공한다 — 아니면 코드 없는 AuthError 이고 메시지는 SUFFIX 로 끝난다(받은 값은 싣지 않는다).
#
# 수정 전(main 9b1b097d) 실측: a2 · a3 · b2 · c1 · d1 이 네 경로 모두 코드 nil 이었다 — 본문 해석이 JSON 콘텐츠 타입
# (`/\bjson$/`)에서만 돌았다. 경로: P1 `client_credentials_token`(과 그것을 부르는 `AuthClient#access_token`) · P2
# `ClientCredentialsTokenProvider` · P3 `refresh` · P4 `exchange_code`.
module TokenContentTypeSpec
  SUFFIX = "token response Content-Type is not application/json"
  TOKEN_URL = "https://kc.example.com/realms/demo/protocol/openid-connect/token"
  ERR = '{"error":"invalid_grant","error_description":"x"}'
  TOK = '{"access_token":"t","token_type":"Bearer","expires_in":60}'
  VERIFIER = "#{'ocelotverifier' * 3}xx".freeze
  # id => [상태, Content-Type(nil 이면 헤더 없음), 본문, 기대 — :token(성공, 토큰 t) · 코드 문자열 · :no_code(d2 · d4 꼴)]
  CELLS = {
    "a1" => [400, "application/json", ERR, "invalid_grant"],
    "a2" => [400, "text/plain", ERR, "invalid_grant"],
    "a3" => [400, nil, ERR, "invalid_grant"],
    "b2" => [201, "text/plain", ERR, "invalid_grant"],
    "c1" => [503, "text/plain", ERR, "invalid_grant"],
    "d1" => [200, "text/plain", ERR, "invalid_grant"],
    "d2" => [200, "text/plain", TOK, :no_code],
    "d3" => [200, "application/json; charset=utf-8", TOK, :token],
    "d4" => [200, nil, TOK, :no_code],
    "d0" => [200, "application/json", TOK, :token]
  }.freeze
end

RSpec.describe "Token endpoint Content-Type" do # rubocop:disable RSpec/DescribeClass
  let(:config) do
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "app",
                            client_secret: "zebrasecretjk")
  end
  let(:client) { KeycloakSdk::KeycloakClient.new(config) }
  let(:provider) do
    http = KeycloakSdk::Http.build(config) do |f|
      f.request :url_encoded
      f.response :json, content_type: /\bjson$/
    end
    KeycloakSdk::ClientCredentialsTokenProvider.new(config: config, http: http)
  end
  let(:paths) do
    {
      "P1 client_credentials_token" => -> { client.auth.client_credentials_token.access_token },
      "P1 access_token" => -> { client.auth.access_token },
      "P2 ClientCredentialsTokenProvider" => -> { provider.access_token },
      "P3 refresh" => -> { client.auth.refresh(refresh_token: "rt-value").access_token },
      "P4 exchange_code" => lambda {
        client.auth.exchange_code(code: "code-value", code_verifier: TokenContentTypeSpec::VERIFIER,
                                  redirect_uri: "https://app.example/cb").access_token
      }
    }
  end

  ["P1 client_credentials_token", "P1 access_token", "P2 ClientCredentialsTokenProvider", "P3 refresh",
   "P4 exchange_code"].each do |path|
    TokenContentTypeSpec::CELLS.each do |id, (status, type, body, want)|
      it "#{path} #{id}: #{status} #{type.inspect} → #{want.inspect}" do
        stub_request(:post, TokenContentTypeSpec::TOKEN_URL)
          .to_return(status: status, body: body, headers: type ? { "Content-Type" => type } : {})
        call = paths.fetch(path)
        if want == :token
          expect(call.call).to eq("t")
        else
          expect { call.call }.to raise_error(KeycloakSdk::AuthError) do |e|
            expect(e.oauth_error).to eq(want == :no_code ? nil : want)
            expect(e.message).to end_with(TokenContentTypeSpec::SUFFIX) if want == :no_code
          end
        end
      end
    end
  end

  # 미디어 타입 판정의 경계 — 첫 `;` 앞만 · 앞뒤 SP/HTAB 만 뺀다 · ASCII 대소문자만 무시한다(유니코드 접기로 맞는 글자 ·
  # VT 는 다르다) · 잘못된 인코딩의 헤더도 예외 없이 아니다.
  describe "the media type rule" do
    let(:rule) { KeycloakSdk.const_get(:TokenResponse) }

    ["application/json", "Application/JSON", "application/json;charset=utf-8", " application/json\t; charset=x",
     "application/json;"].each do |value|
      it("accepts #{value.inspect}") { expect(rule.json_type?(value)).to be(true) }
    end

    ["text/plain", "application/jsonx", "application/problem+json", "text/json", "application/json, text/plain",
     "applıcation/json", "application/jſon", "\vapplication/json", "", ";", nil, "application/\xFFjson"].each do |value|
      it("refuses #{value.inspect}") { expect(rule.json_type?(value)).to be(false) }
    end

    # C1 (batch t) — the value is the field's combined value (lines joined with ", "), and a comma anywhere in it is not
    # application/json: after the first `;` too, inside a quoted parameter too. Main used the last three. The comma is
    # what refuses each: the text before it is accepted.
    ["application/json, application/json", "application/json, application/json; charset=utf-8",
     "application/json; charset=utf-8, text/plain", 'application/json; x="a,b"', "application/json;,"].each do |value|
      it "duplicate_content_type: refuses #{value.inspect} for its comma" do
        expect(rule.json_type?(value)).to be(false)
        expect(rule.json_type?(value.split(",").first)).to be(true)
      end
    end

    # 판정은 값의 길이에 선형이다 — 뒤 공백을 정규식(`[ \t]+\z`)으로 깎으면 탭이 길게 이어지다 공백 아닌 글자로 끝나는 값에서
    # 탭마다 끝까지 훑어 제곱 시간이 걸린다(CodeQL rb/polynomial-redos). 탭 앞에 글자가 있어야 그 꼴이다 — 값이 탭으로 시작하면
    # 앞 공백 깎기가 먼저 다 지운다. 시간 단언은 넉넉하다.
    ["#{"\t" * 100_000}x", "application/json#{"\t" * 100_000}x"].each do |value|
      it "refuses #{value.length} characters of tabs ending in x within a second" do
        started = Process.clock_gettime(Process::CLOCK_MONOTONIC)
        expect(rule.json_type?(value)).to be(false)
        expect(Process.clock_gettime(Process::CLOCK_MONOTONIC) - started).to be < 1.0
      end
    end
  end
end
