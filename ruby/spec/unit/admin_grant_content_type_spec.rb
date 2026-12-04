# frozen_string_literal: true

require "spec_helper"

# admin 의 자기 그랜트(`ClientCredentialsTokenProvider`)도 토큰 엔드포인트의 Content-Type 규칙을 따른다(.claude/rules/security.md
# 「OAuth error code」 · 묶음 q 계약 C-G) — `token_content_type_spec.rb` 의 admin 판. Java · Kotlin `AdminGrantContentTypeTest`
# 동형.
#
#   · 200 이 아닌 상태 · `error` 를 실은 200: 그 본문의 `error` 를 기존 규칙(`OAuthErrorCode`)으로 `oauth_error` 에 싣는다 —
#     Content-Type 이 무엇이든.
#   · 그 밖의 200 은 미디어 타입이 정확히 `application/json` 일 때만 토큰이다 — 아니면 코드 없는 AuthError 이고 메시지는 SUFFIX 로
#     끝난다(받은 값은 싣지 않는다).
#   · 거부한 그랜트는 admin 요청을 하나도 보내지 않는다.
#
# 이 레인은 묶음 o(`TokenResponse.decode_token`)부터 이미 이 규칙이다 — 수정 전(main 7d942fe2)에도 모든 칸이 통과한다(대조).
module AdminGrantContentTypeSpec
  SUFFIX = "token response Content-Type is not application/json"
  SECRET = "zebrasecretjk"
  TOKEN_URL = "https://kc.example.com/realms/demo/protocol/openid-connect/token"
  USERS = %r{\Ahttps://kc\.example\.com/admin/realms/demo/users(\?|\z)}
  TOK = '{"access_token":"eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln",' \
        '"token_type":"Bearer","expires_in":300}'
  ERR = '{"error":"invalid_client"}'
  ECHO = %({"error":"#{SECRET}"}).freeze
  # id => [상태, Content-Type(nil 이면 헤더 없음), 본문, 기대 — :ok(admin 요청 하나로 성공) · 코드 문자열 · :no_code · :withheld]
  CELLS = {
    "g0" => [200, "application/json", TOK, :ok],
    "g3" => [200, "application/json; charset=utf-8", TOK, :ok],
    "g1" => [200, "text/plain", TOK, :no_code],
    "g2" => [200, nil, TOK, :no_code],
    "g4" => [200, "text/html", TOK, :no_code],
    "g5" => [200, "text/plain", ERR, "invalid_client"],
    "g6" => [400, "text/plain", ERR, "invalid_client"],
    "g7" => [200, "text/plain", ECHO, :withheld],
    "g8" => [200, "text/plain;charset=application/json", TOK, :no_code]
  }.freeze
end

RSpec.describe "Admin grant Content-Type" do # rubocop:disable RSpec/DescribeClass
  let(:client) do
    KeycloakSdk::KeycloakClient.new(
      KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "app",
                              client_secret: AdminGrantContentTypeSpec::SECRET)
    )
  end

  AdminGrantContentTypeSpec::CELLS.each do |id, (status, type, body, want)|
    it "admin grant #{id}: #{status} #{type.inspect} → #{want.inspect}" do
      stub_request(:post, AdminGrantContentTypeSpec::TOKEN_URL)
        .to_return(status: status, body: body, headers: type ? { "Content-Type" => type } : {})
      users = stub_request(:get, AdminGrantContentTypeSpec::USERS)
              .to_return(status: 200, body: "[]", headers: { "Content-Type" => "application/json" })
      if want == :ok
        expect(client.admin.users.list(first: 0, max: 1)).to eq([])
        expect(users).to have_been_requested.once
      else
        expect { client.admin.users.list(first: 0, max: 1) }.to raise_error(KeycloakSdk::AuthError) do |e|
          expect(e.oauth_error).to eq(want.is_a?(String) ? want : nil)
          expect(e.message).to end_with(AdminGrantContentTypeSpec::SUFFIX) if want == :no_code
          if want == :withheld
            rendered = [e.message, e.inspect, e.full_message(highlight: false), e.oauth_error.to_s].join("\n")
            expect(rendered).not_to include(AdminGrantContentTypeSpec::SECRET)
          end
        end
        expect(users).not_to have_been_requested
      end
    end
  end
end
