# frozen_string_literal: true

require "spec_helper"
require "jwt"
require "openssl"

# Token value echo: a JWT rejection from the SDK's own validator quotes no value the token chose — header kid and
# alg, claims iss, aud, azp, payload typ — neither in the message nor anywhere in its `cause` chain, nor in `inspect`
# or `full_message` of the top error. Each kind keeps its own fixed text, and no message carries a CR or LF.
# ruby-jwt's own messages do quote the input (kid, iss, aud — measured on jwt 3.4), so they are not carried.
RSpec.describe KeycloakSdk::JwtValidator, "#validate — token value echo" do
  let(:rsa) { OpenSSL::PKey::RSA.generate(2048) }
  let(:issuer) { "https://kc.example.com/realms/demo" }
  let(:jwks_url) { "#{issuer}/protocol/openid-connect/certs" }
  let(:config) do
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "app", clock_skew: 30)
  end
  let(:http) { KeycloakSdk::Http.build(config) { |f| f.response :json } }

  before do
    stub_request(:get, jwks_url).to_return(
      status: 200, body: { keys: [JWT::JWK.new(rsa, kid: "k1").export] }.to_json,
      headers: { "Content-Type" => "application/json" }
    )
  end

  def validator
    store = KeycloakSdk::JwksStore.new(jwks_url: jwks_url, http: http, min_refetch: 30)
    described_class.from_config(config: config, jwks_store: store)
  end

  def claims(**over)
    now = Time.now.to_i
    { "sub" => "u1", "iss" => issuer, "aud" => "app", "exp" => now + 300, "iat" => now, "typ" => "Bearer" }
      .merge(over.transform_keys(&:to_s))
  end

  def sign(payload, kid: "k1") = JWT.encode(payload, rsa, "RS256", { kid: kid })

  def b64(obj) = [obj.to_json].pack("m0").tr("+/", "-_").delete("=")

  def raw(header, payload) = "#{b64(header)}.#{b64(payload)}.AAAA"

  # Every text a consumer can print from the error: its message, inspect and full_message, then each cause's.
  def texts(error)
    out = [error.message, error.inspect, error.full_message(highlight: false)]
    link = error.cause
    while link
      out << link.message << link.inspect
      link = link.cause
    end
    out
  end

  it "quotes no value the token chose, with one distinct fixed text per kind" do # rubocop:disable RSpec/ExampleLength
    kid_v = validator
    kid_v.validate(sign(claims)) # warm load — no refetch budget spent
    v = validator
    cases = {
      "unknown kid after refetch" => -> { kid_v.validate(sign(claims, kid: "KIDCANARY\r\nINJECTED-LINE")) },
      "unknown kid rate-limited" => -> { kid_v.validate(sign(claims, kid: "KIDCANARY2\r\nINJECTED-LINE")) },
      "alg refused" => -> { v.validate(raw({ alg: "XXALGCANARY\r\nINJ", kid: "k1" }, claims)) },
      "iss mismatch" => -> { v.validate(sign(claims(iss: "ISSCANARY\r\nX"))) },
      "aud mismatch" => -> { v.validate(sign(claims(aud: "AUDCANARY\r\nX"))) },
      "payload typ wrong" => -> { v.validate(sign(claims(typ: "TYPCANARY\r\nX"))) },
      "azp mismatch on the id_token path" => lambda {
        v.validate_id_token(sign(claims(typ: "ID", azp: "AZPCANARY\r\nX")), client_id: "app")
      }
    }

    failures = []
    tops = {}
    cases.each do |name, run|
      run.call
      failures << "#{name}: accepted, want a rejection"
    rescue KeycloakSdk::Error => e
      failures << "#{name}: top message carries CR/LF: #{e.message.inspect}" if e.message.match?(/[\r\n]/)
      texts(e).each_with_index do |text, i|
        failures << "#{name}: text[#{i}] quotes the token's value: #{text[0, 200].inspect}" if text.include?("CANARY")
      end
      failures << "#{name}: same message as #{tops[e.message]}" if tops.key?(e.message)
      tops[e.message] = name
    end
    expect(failures).to be_empty, failures.join("\n")
    expect(tops.size).to eq(cases.size)
  end

  # A ruby-jwt message the SDK has not listed as fixed is never carried — only the error's class name is. (No public
  # path reaches one today: ruby-jwt's crit check, which quotes the extension names, is not part of `JWT.decode`.)
  it "names only the class of a ruby-jwt error whose message it does not list" do
    refusal = KeycloakSdk.const_get(:JwtRefusal)
    error = JWT::InvalidCritError.new("Crit header contains unknown extensions: CRITCANARY\r\nX")
    expect(refusal.text(error, "app", false)).to eq("JWT::InvalidCritError")
    expired = JWT::ExpiredSignature.new("Signature has expired")
    expect(refusal.text(expired, "app", false)).to eq("Signature has expired")
  end
end
