# frozen_string_literal: true

require "spec_helper"

# Batch s contract E1 (registry exchange-id-token-preparsed) — at 200, a usable token-endpoint response whose `id_token`
# is a JSON string longer than the validator's cap (`JwtValidator::JWT_MAX_BYTES` = 256,000 UTF-8 bytes, compared with
# the validator's `>`) is refused before anything decodes it: `AuthError` (not `TokenValidationError`), no OAuth code,
# nothing used (no token returned or cached, no admin request, no JWKS request), the message ending
# `token response id_token exceeds 256000 bytes`. Every grant, the token provider and the admin self-grant — with or
# without an expected nonce (X3).
#
# Order: the existing checks first (an unusable body incl. a leading BOM · a usable `error` fails like a 400 · the
# Content-Type), then E1, then anything that reads the success body's tokens (a body without an access_token is E1
# too). An `id_token` that is absent, null or not a string is not this rule (controls).
module IdTokenCapSpec
  TOKEN_URL = "https://kc.example.com/realms/demo/protocol/openid-connect/token"
  CERTS_URL = "https://kc.example.com/realms/demo/protocol/openid-connect/certs"
  USER_URL = "https://kc.example.com/admin/realms/demo/users/u1"
  E1 = "token response id_token exceeds 256000 bytes"
  CAP = 256_000
  VERIFIER = "#{'ocelotverifier' * 3}xx".freeze
  TOKF = '"access_token":"AT-ok","token_type":"Bearer","expires_in":300'
  JSON_TYPE = "application/json"
  BOM = [0xEF, 0xBB, 0xBF].pack("C*").freeze # the UTF-8 byte order mark
  E_ACUTE = [0xE9].pack("U").freeze # two UTF-8 bytes

  LANES = ["client_credentials", "refresh", "exchange_code", "exchange_code with a nonce (X3)", "provider",
           "admin self-grant"].freeze
  WITH_NONCE = "exchange_code with a nonce (X3)"

  module_function

  # JWT-shaped (header and payload are base64url JSON, the signature base64url), exactly `length` characters.
  def jwt_of_length(length)
    header = Base64.urlsafe_encode64('{"alg":"RS256","kid":"k1"}', padding: false)
    payload = Base64.urlsafe_encode64(%({"sub":"u","pad":"#{'x' * ((length * 3 / 4) - 200)}"}), padding: false)
    jwt = "#{header}.#{payload}.#{'A' * (length - header.length - payload.length - 2)}"
    raise "fixture #{jwt.length}" unless jwt.length == length

    jwt
  end

  def with_id_token(json) = %({#{TOKF},"id_token":#{json}})

  OVER = jwt_of_length(CAP + 1)

  # id => [Content-Type, body, want, code]
  CELLS = {
    "X1 id_token_cap JWT-shaped 256,001 bytes" => [JSON_TYPE, with_id_token(%("#{OVER}")), :e1],
    "X1u id_token_cap 128,001 x U+00E9 = 256,002 UTF-8 bytes" =>
      [JSON_TYPE, with_id_token(%("#{E_ACUTE * 128_001}")), :e1],
    "X2 id_token_cap first segment not base64url" => [JSON_TYPE, with_id_token(%("!#{'a' * (CAP - 4)}.b.c")), :e1],
    "X1 id_token_cap without an access_token" => [JSON_TYPE, %({"id_token":"#{OVER}"}), :e1],
    "X4 id_token_cap exactly 256,000 bytes" => [JSON_TYPE, with_id_token(%("#{jwt_of_length(CAP)}")), :ok],
    "X4u id_token_cap 128,000 x U+00E9 = 256,000 UTF-8 bytes" =>
      [JSON_TYPE, with_id_token(%("#{E_ACUTE * 128_000}")), :ok],
    "X5 id_token_cap usable error beside an over-cap id_token" =>
      [JSON_TYPE, %({"error":"invalid_grant","id_token":"#{OVER}"}), :code, "invalid_grant"],
    "id_token_cap after the Content-Type (text/plain)" => ["text/plain", with_id_token(%("#{OVER}")), :content_type],
    "id_token_cap after a repeated name" => [JSON_TYPE, %({#{TOKF},"id_token":"#{OVER}","x":1,"x":2}), :repeated],
    "id_token_cap after a leading BOM" => [JSON_TYPE, "#{BOM}#{with_id_token(%("#{OVER}"))}".b, :not_json],
    "id_token_cap absent (control)" => [JSON_TYPE, %({#{TOKF}}), :ok],
    "id_token_cap null (control)" => [JSON_TYPE, with_id_token("null"), :not_e1],
    "id_token_cap an array holding an over-cap string (control)" =>
      [JSON_TYPE, with_id_token(%(["#{OVER}"])), :not_e1]
  }.freeze

  SUFFIXES = {
    e1: E1, content_type: "token response Content-Type is not application/json",
    repeated: "token response names a member more than once", not_json: "token response is not valid JSON"
  }.freeze

  def config
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "svc",
                            client_secret: "zebrasecretjk")
  end

  def provider(cfg)
    http = KeycloakSdk::Http.build(cfg) do |f|
      f.request :url_encoded
      f.response :json, content_type: /\bjson$/
    end
    KeycloakSdk::ClientCredentialsTokenProvider.new(config: cfg, http: http)
  end

  # One lane on a fresh client (no token cache carries over) — "AT-ok" (or the admin's user id), else the error.
  def outcome(lane)
    cfg = config
    kc = KeycloakSdk::KeycloakClient.new(cfg)
    case lane
    when "provider" then provider(cfg).access_token
    when "admin self-grant" then kc.admin.users.get("u1")["id"]
    when "client_credentials" then kc.auth.client_credentials_token.access_token
    when "refresh" then kc.auth.refresh(refresh_token: "rt-value").access_token
    else
      nonce = lane == WITH_NONCE ? "n-123" : nil
      kc.auth.exchange_code(code: "code-value", code_verifier: VERIFIER, redirect_uri: "http://localhost/cb",
                            expected_nonce: nonce).access_token
    end
  rescue StandardError => e
    e
  end
end

RSpec.describe "id token cap" do # rubocop:disable RSpec/DescribeClass
  let(:spec) { IdTokenCapSpec }

  def stub_cell(type, body)
    stub_request(:post, spec::TOKEN_URL)
      .to_return(status: 200, body: body.b, headers: { "Content-Type" => type }.compact)
    stub_request(:get, spec::CERTS_URL).to_return(status: 200, body: '{"keys":[]}',
                                                  headers: { "Content-Type" => "application/json" })
    stub_request(:get, spec::USER_URL)
      .to_return(status: 200, body: '{"id":"u1","username":"u1"}', headers: { "Content-Type" => "application/json" })
  end

  it "uses the validator's cap" do
    expect(KeycloakSdk::JwtValidator.const_get(:JWT_MAX_BYTES)).to eq(spec::CAP)
  end

  IdTokenCapSpec::LANES.each do |lane|
    IdTokenCapSpec::CELLS.each do |id, (type, body, want, code)|
      it "#{id} on #{lane}" do
        # the nonce lane validates the fake id_token and fails there — a success cell only checks it is not E1
        expected = want == :ok && lane == IdTokenCapSpec::WITH_NONCE ? :not_e1 : want
        stub_cell(type, body)
        got = spec.outcome(lane)
        case expected
        when :ok
          expect(got).to eq(lane == "admin self-grant" ? "u1" : "AT-ok")
        when :not_e1
          expect(got.is_a?(Exception) ? got.message : "").not_to end_with(spec::E1)
        else
          expect(got).to be_an_instance_of(KeycloakSdk::AuthError).and have_attributes(oauth_error: code)
          expect(got.message).to end_with(spec::SUFFIXES.fetch(expected)) unless expected == :code
          expect(got.message.length).to be < 200
          expect(a_request(:get, spec::USER_URL)).not_to have_been_made
        end
        next unless expected == :e1

        expect(got.cause).to be_nil
        expect(a_request(:get, spec::CERTS_URL)).not_to have_been_made
      end
    end
  end
end
