# frozen_string_literal: true

require "spec_helper"

# introspection 응답도 토큰 엔드포인트의 Content-Type 규칙을 따른다(.claude/rules/security.md 「OAuth error code」 · 묶음 q 계약
# C-I) — `token_content_type_spec.rb` 의 introspection 판. Java · Kotlin `IntrospectionContentTypeTest` 동형.
#
#   · I1 200 이 아닌 상태: 본문이 JSON 객체면 그 `error` 를 기존 규칙(`OAuthErrorCode` — 보낸 비밀은 클라이언트 시크릿과
#     introspect 한 토큰)으로 `oauth_error` 에 싣는다 — Content-Type 이 무엇이든, 헤더가 없어도.
#   · I2 200 의 본문이 JSON 객체이고 `error` 가 null 도 "" 도 아니면 그것을 실은 400 처럼 실패한다 — Content-Type 이 무엇이든.
#   · I3 그 밖의 200 은 미디어 타입이 정확히 `application/json` 일 때만 introspection 결과다 — 아니면 코드 없는 AuthError 이고
#     메시지는 SUFFIX 로 끝난다(받은 값은 싣지 않는다).
#
# 수정 전(main 7d942fe2) 실측: a2 · a3 · a4 · b2 · c1 · d1 이 코드 nil 이었고(본문 해석이 JSON 콘텐츠 타입 `/\bjson$/` 에서만
# 돌았다), 200 의 거부는 「introspection response is not a JSON object」 였다.
module IntrospectionContentTypeSpec
  SUFFIX = "introspection response Content-Type is not application/json"
  SECRET = "zebrasecretjk"
  URL = "https://kc.example.com/realms/demo/protocol/openid-connect/token/introspect"
  ERR = '{"error":"invalid_client","error_description":"x"}'
  ACTIVE = '{"active":true,"sub":"u1"}'
  ECHO = %({"error":"#{SECRET}"}).freeze
  # id => [상태, Content-Type(nil 이면 헤더 없음), 본문, 기대 — :active(성공) · 코드 문자열 · :no_code(SUFFIX) · :withheld(시크릿)]
  CELLS = {
    "a1" => [400, "application/json", ERR, "invalid_client"],
    "a2" => [400, "text/plain", ERR, "invalid_client"],
    "a3" => [400, nil, ERR, "invalid_client"],
    "a4" => [401, "text/plain", ERR, "invalid_client"],
    "b2" => [201, "text/plain", ERR, "invalid_client"],
    "c1" => [503, "text/plain", ERR, "invalid_client"],
    "d1" => [200, "text/plain", ERR, "invalid_client"],
    "d0" => [200, "application/json", ACTIVE, :active],
    "d3" => [200, "application/json; charset=utf-8", ACTIVE, :active],
    "d8" => [200, "APPLICATION/JSON", ACTIVE, :active],
    "d2" => [200, "text/plain", ACTIVE, :no_code],
    "d7" => [200, "text/html", ACTIVE, :no_code],
    "d4" => [200, nil, ACTIVE, :no_code],
    "d9" => [200, "application/jsonx", ACTIVE, :no_code],
    "d10" => [200, "text/plain;charset=application/json", ACTIVE, :no_code],
    "d5" => [200, "text/plain", "error=invalid_client", :no_code],
    "d6" => [200, "application/x-www-form-urlencoded", "active=true&sub=u1", :no_code],
    "e4" => [400, "text/plain", ECHO, :withheld],
    "e2" => [200, "text/plain", ECHO, :withheld]
  }.freeze
end

RSpec.describe "Introspection Content-Type" do # rubocop:disable RSpec/DescribeClass
  let(:client) do
    KeycloakSdk::KeycloakClient.new(
      KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "app",
                              client_secret: IntrospectionContentTypeSpec::SECRET)
    )
  end

  IntrospectionContentTypeSpec::CELLS.each do |id, (status, type, body, want)|
    it "introspect #{id}: #{status} #{type.inspect} → #{want.inspect}" do
      stub_request(:post, IntrospectionContentTypeSpec::URL)
        .to_return(status: status, body: body, headers: type ? { "Content-Type" => type } : {})
      if want == :active
        expect(client.auth.introspect("tok").active).to be(true)
      else
        expect { client.auth.introspect("tok") }.to raise_error(KeycloakSdk::AuthError) do |e|
          expect(e.oauth_error).to eq(want.is_a?(String) ? want : nil)
          expect(e.message).to end_with(IntrospectionContentTypeSpec::SUFFIX) if want == :no_code
          if want == :withheld
            rendered = [e.message, e.inspect, e.full_message(highlight: false), e.oauth_error.to_s].join("\n")
            expect(rendered).not_to include(IntrospectionContentTypeSpec::SECRET)
          end
        end
      end
    end
  end
end
