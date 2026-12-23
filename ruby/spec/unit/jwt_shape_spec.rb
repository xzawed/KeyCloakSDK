# frozen_string_literal: true

require "spec_helper"
require "jwt"
require "openssl"

# The shape of a token the realm key really signed (registry jwt-signed-token-divergences). `crit` names header
# parameters the verifier must understand (RFC 7515 §4.1.11): this SDK understands none, so a header that has one is
# refused whatever its value. `exp` is a finite JSON number, `iss` a String, the payload an object.
RSpec.describe KeycloakSdk::JwtValidator, "#validate — jwt shape" do
  let(:rsa) { OpenSSL::PKey::RSA.generate(2048) }
  let(:issuer) { "https://kc.example.com/realms/demo" }
  let(:jwks_url) { "#{issuer}/protocol/openid-connect/certs" }
  let(:validator) do
    config = KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "app")
    http = KeycloakSdk::Http.build(config) { |f| f.response :json }
    store = KeycloakSdk::JwksStore.new(jwks_url: jwks_url, http: http, min_refetch: 30)
    described_class.from_config(config: config, jwks_store: store)
  end

  before do
    stub_request(:get, jwks_url).to_return(
      status: 200, body: { keys: [JWT::JWK.new(rsa, kid: "k1").export] }.to_json,
      headers: { "Content-Type" => "application/json" }
    )
  end

  def b64(bytes) = [bytes].pack("m0").tr("+/", "-_").delete("=")

  # The payload is text: `1e400` cannot be written from a Ruby value.
  def payload(typ, exp: (Time.now.to_i + 300).to_s, iss: issuer.to_json)
    %({"sub":"u1","iss":#{iss},"aud":"app","azp":"app","typ":"#{typ}","exp":#{exp}})
  end

  def sign(body, extra = {})
    input = "#{b64({ 'alg' => 'RS256', 'kid' => 'k1' }.merge(extra).to_json)}.#{b64(body)}"
    "#{input}.#{b64(rsa.sign(OpenSSL::Digest.new('SHA256'), input))}"
  end

  def refusals(extra = {})
    [-> { validator.validate(sign(yield("Bearer"), extra)) },
     -> { validator.validate_id_token(sign(yield("ID"), extra), client_id: "app") }].map do |call|
      call.call && nil
    rescue StandardError => e
      [e.class, e.message]
    end
  end

  [["exp"], ["x\r\nforged"], ["b64"], [], "exp", nil].each do |crit|
    it "refuses the header crit #{crit.inspect} on both paths, before any JWKS request" do
      refusal = [KeycloakSdk::TokenValidationError,
                 "JWT validation failed: critical header parameters are not supported"]
      expect(refusals({ "crit" => crit }) { |typ| payload(typ) }).to eq([refusal, refusal])
      expect(a_request(:get, jwks_url)).not_to have_been_made
    end
  end

  ["1e400", "-1e400", '"9999999999"', '"soon"', "true", "[9999999999]", '{"a":1}'].each do |exp|
    it "refuses exp #{exp} on both paths" do
      expect(refusals { |typ| payload(typ, exp: exp) }.map(&:first)).to eq([KeycloakSdk::TokenValidationError] * 2)
    end
  end

  it "refuses an iss that is not a String, on both paths" do
    expect(refusals { |typ| payload(typ, iss: [issuer].to_json) }.map(&:first))
      .to eq([KeycloakSdk::TokenValidationError] * 2)
  end

  ["7", '"text"', "null", "[]", '[["exp",9999999999]]'].each do |body|
    it "refuses the payload #{body} on both paths" do
      expect(refusals { body }.map(&:first)).to eq([KeycloakSdk::TokenValidationError] * 2)
    end
  end

  it "control: the same tokens with a whole and a fractional exp are accepted on both paths" do
    [0, 0.5].each { |part| expect(refusals { |typ| payload(typ, exp: Time.now.to_i + 300 + part) }).to eq([nil, nil]) }
  end
end
