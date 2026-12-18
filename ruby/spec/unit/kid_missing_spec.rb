# frozen_string_literal: true

require "spec_helper"
require "jwt"
require "openssl"

# kid missing: a header without a non-empty String kid is refused before any JWKS request, as an unknown kid
# (registry kid-missing-divergent): Keycloak writes a kid on every token, and a refetch cannot add one. ruby-jwt refused
# all three before too (an x5t alone included — measured), in its own words; the nine now share the unknown kid's.
# rubocop:disable-next RSpec/MultipleMemoizedHelpers -- the RSA key · issuer · JWKS url · config · http · validator each hold one place
RSpec.describe KeycloakSdk::JwtValidator, "#validate — kid missing" do
  let(:rsa) { OpenSSL::PKey::RSA.generate(2048) }
  let(:issuer) { "https://kc.example.com/realms/demo" }
  let(:jwks_url) { "#{issuer}/protocol/openid-connect/certs" }
  let(:config) do
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "app", clock_skew: 30)
  end
  let(:http) { KeycloakSdk::Http.build(config) { |f| f.response :json } }
  let(:validator) do
    store = KeycloakSdk::JwksStore.new(jwks_url: jwks_url, http: http, min_refetch: 30)
    described_class.from_config(config: config, jwks_store: store)
  end

  before do
    stub_request(:get, jwks_url).to_return(
      status: 200, body: { keys: [JWT::JWK.new(rsa, kid: "k1").export.merge(x5t: "x5t-thumbprint")] }.to_json,
      headers: { "Content-Type" => "application/json" }
    )
  end

  def claims(typ)
    now = Time.now.to_i
    { "sub" => "u1", "iss" => issuer, "aud" => "app", "azp" => "app", "exp" => now + 300, "iat" => now, "typ" => typ }
  end

  def b64(bytes) = [bytes].pack("m0").tr("+/", "-_").delete("=")

  # RS256 by hand — ruby-jwt writes no non-String kid.
  def sign(header, typ = "Bearer")
    input = "#{b64(header.to_json)}.#{b64(claims(typ).to_json)}"
    "#{input}.#{b64(rsa.sign(OpenSSL::Digest.new('SHA256'), input))}"
  end

  {
    "no kid" => { "alg" => "RS256" },
    "an x5t and no kid" => { "alg" => "RS256", "x5t" => "x5t-thumbprint" },
    "a kid that is not a String" => { "alg" => "RS256", "kid" => 7 },
    "an empty kid" => { "alg" => "RS256", "kid" => "" }
  }.each do |name, header|
    it "refuses a header with #{name} on both paths, before any JWKS request" do
      expect { validator.validate(sign(header)) }
        .to raise_error(KeycloakSdk::TokenValidationError, "JWT validation failed: unknown kid")
      expect { validator.validate_id_token(sign(header, "ID"), client_id: "app") }
        .to raise_error(KeycloakSdk::TokenValidationError, "JWT validation failed: unknown kid")
      expect(a_request(:get, jwks_url)).not_to have_been_made
    end
  end

  it "control: the same hand-signed token with the kid is accepted on both paths" do
    expect(validator.validate(sign({ "alg" => "RS256", "kid" => "k1" })).subject).to eq("u1")
    expect(validator.validate_id_token(sign({ "alg" => "RS256", "kid" => "k1" }, "ID"), client_id: "app").subject)
      .to eq("u1")
  end
end
