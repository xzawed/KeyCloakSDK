# frozen_string_literal: true

require "spec_helper"
require "jwt"
require "openssl"
require_relative "../support/body_server"

# Realm issuer segment — 묶음 z1. Keycloak 26.6 은 realm 을 iss(= discovery issuer)에 UTF-8 바이트로 쓰되
# A-Z a-z 0-9 - . _ ~ ' 는 그대로, 나머지 바이트는 대문자 %XX 로 쓴다(실측). issuer 와 모든 OIDC URL 이 그 조각에서
# 나오고, 검증기는 iss 를 같은 문자열과 비교한다. realm 은 이름이다 — 미리 인코딩한 값은 한 번 더 인코딩된다.
# 서버가 받은 **날** 요청 대상(요청 줄 그대로 — BodyServer)을 비교한다. WebMock 은 URI 를 정규화한다.
module RealmIssuerSegmentSpec
  # U+00E9 · U+1F600 · TAB 은 코드 포인트로 만든다 — 시험 값에 소스 인코딩이 끼지 않게.
  TABLE = {
    "x.y" => "x.y",
    "my realm" => "my%20realm",
    "r~#{[0xE9].pack('U')}" => "r~%C3%A9",
    "s'" => "s'",
    "%2e%2e" => "%252e%252e",
    "a/b" => "a%2Fb",
    "e#{[0x1F600].pack('U')}" => "e%F0%9F%98%80",
    "t#{[0x09].pack('U')}x" => "t%09x"
  }.freeze
end

RSpec.describe KeycloakSdk::OidcEndpoints, ".new (realm issuer segment)" do
  RealmIssuerSegmentSpec::TABLE.each do |realm, seg|
    it "realm_issuer_segment #{realm.inspect} -> #{seg}" do
      ep = described_class.new("https://kc.example.com", realm)
      issuer = "https://kc.example.com/realms/#{seg}"
      oidc = "#{issuer}/protocol/openid-connect"
      expect([ep.issuer, ep.token, ep.jwks, ep.authorization, ep.introspection, ep.end_session]).to eq(
        [issuer, "#{oidc}/token", "#{oidc}/certs", "#{oidc}/auth", "#{oidc}/token/introspect", "#{oidc}/logout"]
      )
    end
  end

  describe "through KeycloakClient on the wire" do
    around do |example|
      WebMock.disable!
      example.run
    ensure
      WebMock.enable!
    end

    let(:rsa) { OpenSSL::PKey::RSA.generate(2048) }
    let(:server) do
      BodyServer.new(framing: :length).tap do |s|
        %w[my%20realm %252e%252e].each do |seg|
          oidc = "/realms/#{seg}/protocol/openid-connect"
          s.route("#{oidc}/token") do
            [200, {}, { access_token: "tok-#{seg}", token_type: "Bearer", expires_in: 300 }.to_json, 0]
          end
          s.route("#{oidc}/certs") { [200, {}, { keys: [JWT::JWK.new(rsa, kid: "k1").export] }.to_json, 0] }
        end
      end
    end

    after { server.close }

    def with_client(realm)
      kc = KeycloakSdk::KeycloakClient.new(
        KeycloakSdk::Config.new(server_url: server.url, realm: realm, client_id: "app", client_secret: "s")
      )
      yield kc
    ensure
      kc&.close
    end

    def targets
      server.requests.map { |r| "#{r.verb} #{r.path}" }
    end

    { "my realm" => "my%20realm", "%2e%2e" => "%252e%252e" }.each do |realm, seg|
      it "realm_issuer_segment client_credentials for #{realm.inspect} posts to /realms/#{seg}/.../token" do
        token = with_client(realm) { |kc| kc.auth.client_credentials_token.access_token }
        expect([token, targets]).to eq(["tok-#{seg}", ["POST /realms/#{seg}/protocol/openid-connect/token"]])
      end
    end

    it "realm_issuer_segment validate fetches /realms/my%20realm certs and pins iss to the encoded issuer" do
      now = Time.now.to_i
      sign = lambda do |iss|
        claims = { "sub" => "u", "aud" => "app", "typ" => "Bearer", "iss" => iss, "iat" => now, "exp" => now + 300 }
        JWT.encode(claims, rsa, "RS256", { kid: "k1" })
      end
      encoded = "#{server.url}/realms/my%20realm"
      with_client("my realm") do |kc|
        expect(kc.auth.validate(sign.call(encoded)).issuer).to eq(encoded)
        expect { kc.auth.validate(sign.call("#{server.url}/realms/my realm")) }
          .to raise_error(KeycloakSdk::TokenValidationError)
      end
      expect(targets).to eq(["GET /realms/my%20realm/protocol/openid-connect/certs"])
    end
  end
end
