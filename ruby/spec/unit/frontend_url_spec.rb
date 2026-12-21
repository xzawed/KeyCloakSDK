# frozen_string_literal: true

require "spec_helper"
require "jwt"
require "openssl"

# 등록부 public-internal-url-split-absent — 프록시 뒤 Keycloak 은 공개 URL(브라우저 · iss)과 내부 URL(백엔드가 부르는 곳)이
# 다르다. frontend_url 이 있으면 기대 issuer 와 인가 URL 만 그것에서, 나머지(토큰 · 인트로스펙션 · 백채널 logout · JWKS ·
# admin)는 server_url 에서 나온다. 시험 이름은 등록부가 다시 판정하도록 전부 `frontend.?url` 에 걸린다.
RSpec.describe KeycloakSdk::Config, "#frontend_url" do
  # 서로 다른 host · 인코딩이 필요한 realm("my realm" → my%20realm). 메모이즈 헬퍼가 아니라 메서드다(값이 상수다).
  def server = "http://kc-internal:8080"
  def frontend_input = "HTTPS://Public.Example:443/"
  def frontend = "https://Public.Example"
  def server_oidc = "#{server}/realms/my%20realm/protocol/openid-connect"
  def frontend_issuer = "#{frontend}/realms/my%20realm"
  def server_issuer = "#{server}/realms/my%20realm"

  def config_with(frontend_url, server_url: server, realm: "my realm", **extra)
    described_class.new(server_url: server_url, realm: realm, client_id: "app", client_secret: "sekret",
                        frontend_url: frontend_url, **extra)
  end

  describe "config frontend_url unset" do
    [nil, ""].each do |value|
      it "frontend_url #{value.inspect} is unset and every endpoint is today's" do
        config = config_with(value, server_url: "https://kc.example.com", realm: "demo")
        expect(config.frontend_url).to be_nil
        ep = KeycloakSdk::OidcEndpoints.from_config(config)
        oidc = "https://kc.example.com/realms/demo/protocol/openid-connect"
        expect(ep.issuer).to eq("https://kc.example.com/realms/demo")
        expect(ep.authorization).to eq("#{oidc}/auth")
        expect(ep.token).to eq("#{oidc}/token")
        expect(ep.introspection).to eq("#{oidc}/token/introspect")
        expect(ep.end_session).to eq("#{oidc}/logout")
        expect(ep.jwks).to eq("#{oidc}/certs")
      end
    end

    it "frontend_url omitted keeps the endpoints of a config built without the keyword" do
      old = described_class.new(server_url: "https://kc.example.com", realm: "demo", client_id: "app")
      expect(old.frontend_url).to be_nil
      a = KeycloakSdk::OidcEndpoints.from_config(old)
      b = KeycloakSdk::OidcEndpoints.new("https://kc.example.com", "demo")
      %i[issuer authorization token introspection end_session jwks].each do |m|
        expect(a.public_send(m)).to eq(b.public_send(m))
      end
    end

    it "frontend_url \"\" passed to OidcEndpoints.new means server_url" do
      ep = KeycloakSdk::OidcEndpoints.new("https://kc.example.com", "demo", frontend_url: "")
      expect(ep.issuer).to eq("https://kc.example.com/realms/demo")
      expect(ep.authorization).to eq("https://kc.example.com/realms/demo/protocol/openid-connect/auth")
    end
  end

  describe "config frontend_url set" do
    it "frontend_url is stored in its canonical form" do
      expect(config_with(frontend_input).frontend_url).to eq(frontend)
    end

    it "frontend_url gives the issuer and authorization; server_url gives token, introspection, end_session, jwks" do
      ep = KeycloakSdk::OidcEndpoints.from_config(config_with(frontend_input))
      expect(ep.issuer).to eq(frontend_issuer)
      expect(ep.authorization).to eq("#{frontend_issuer}/protocol/openid-connect/auth")
      expect(ep.token).to eq("#{server_oidc}/token")
      expect(ep.introspection).to eq("#{server_oidc}/token/introspect")
      expect(ep.end_session).to eq("#{server_oidc}/logout")
      expect(ep.jwks).to eq("#{server_oidc}/certs")
    end

    it "frontend_url leaves server_url (admin base) untouched" do
      config = config_with(frontend_input)
      expect(config.server_url).to eq(server)
    end

    it "frontend_url is not in inspect, like expected_audience" do
      expect(config_with(frontend_input).inspect).not_to include("Public.Example")
    end

    {
      "https://Public.Example:443/" => "https://Public.Example",
      "HTTP://pub.example:80" => "http://pub.example",
      "http://pub.example:08081//" => "http://pub.example:8081",
      "https://pub.example/auth/" => "https://pub.example/auth",
      "http://[::1]:8443" => "http://[::1]:8443"
    }.each do |input, canonical|
      it "frontend_url #{input.inspect} canonicalises to #{canonical.inspect}" do
        expect(config_with(input).frontend_url).to eq(canonical)
      end
    end
  end

  describe "config frontend_url refused" do
    {
      "ftp://x" => "scheme must be http or https",
      "https://user@x" => "userinfo not allowed",
      "https://x?q" => "query and fragment are not allowed",
      "https://x#f" => "query and fragment are not allowed",
      "https://x:0" => "port out of range",
      "https://x:" => "port out of range",
      "https://x:65536" => "port out of range",
      "https://" => "missing host",
      "https://x y" => "unparseable",
      "pub.example" => "scheme must be http or https",
      "   " => nil
    }.each do |input, reason|
      it "frontend_url #{input.inspect} is refused with the frontend_url message, not echoed" do
        error = begin
          config_with(input)
          nil
        rescue KeycloakSdk::ConfigError => e
          e
        end
        expect(error).to be_a(KeycloakSdk::ConfigError)
        expect(error.message).to start_with("frontend_url must be an absolute http(s) URL: ")
        expect(error.message).to end_with(reason) if reason
        expect(error.message).not_to include(input) unless input.strip.empty?
        expect(error.cause).to be_nil
      end
    end

    it "frontend_url does not change server_url's own refusal message" do
      expect { config_with("https://pub.example", server_url: "ftp://x") }
        .to raise_error(KeycloakSdk::ConfigError,
                        "server_url must be an absolute http(s) URL: scheme must be http or https")
    end
  end

  describe "auth with frontend_url" do
    let(:config) { config_with(frontend_input) }
    let(:client) { KeycloakSdk::KeycloakClient.new(config) }

    it "frontend_url: the authorization request URL starts with the frontend authorization endpoint" do
      req = client.auth.create_authorization_request(redirect_uri: "https://app/cb")
      expect(req.url).to start_with("#{frontend_issuer}/protocol/openid-connect/auth?")
    end

    it "frontend_url: a token grant goes to the server_url host" do
      stub = stub_request(:post, "#{server_oidc}/token")
             .to_return(status: 200, body: { access_token: "at", token_type: "Bearer", expires_in: 60 }.to_json,
                        headers: { "Content-Type" => "application/json" })
      expect(client.auth.client_credentials_token.access_token).to eq("at")
      expect(stub).to have_been_requested.once
      expect(a_request(:any, /Public\.Example/i)).not_to have_been_made
    end

    it "frontend_url: the admin token grant goes to the server_url host" do
      stub = stub_request(:post, "#{server_oidc}/token")
             .to_return(status: 200, body: { access_token: "at", token_type: "Bearer", expires_in: 60 }.to_json,
                        headers: { "Content-Type" => "application/json" })
      provider = KeycloakSdk::ClientCredentialsTokenProvider.new(config: config, http: KeycloakSdk::Http.build(config))
      expect(provider.access_token).to eq("at")
      expect(stub).to have_been_requested.once
    end

    it "frontend_url: introspection and back-channel logout go to the server_url host" do
      intro = stub_request(:post, "#{server_oidc}/token/introspect")
              .to_return(status: 200, body: { active: false }.to_json,
                         headers: { "Content-Type" => "application/json" })
      logout = stub_request(:post, "#{server_oidc}/logout").to_return(status: 204)
      client.auth.introspect("tok")
      client.auth.logout(refresh_token: "rt")
      expect(intro).to have_been_requested.once
      expect(logout).to have_been_requested.once
      expect(a_request(:any, /Public\.Example/i)).not_to have_been_made
    end
  end

  describe "validator with frontend_url" do
    let(:rsa) { OpenSSL::PKey::RSA.generate(2048) }
    let(:config) { config_with(frontend_input) }
    let(:client) { KeycloakSdk::KeycloakClient.new(config) }

    def kid = "k1"

    def sign(iss)
      now = Time.now.to_i
      JWT.encode({ "sub" => "u", "iss" => iss, "aud" => "app", "exp" => now + 300, "iat" => now, "typ" => "Bearer" },
                 rsa, "RS256", { kid: kid })
    end

    before do
      stub_request(:get, "#{server_oidc}/certs")
        .to_return(status: 200, body: { keys: [JWT::JWK.new(rsa, kid: kid).export] }.to_json,
                   headers: { "Content-Type" => "application/json" })
    end

    it "frontend_url: accepts iss = frontend issuer, fetching JWKS from the server_url host" do
      expect(client.auth.validate(sign(frontend_issuer)).issuer).to eq(frontend_issuer)
      expect(a_request(:get, "#{server_oidc}/certs")).to have_been_made.once
      expect(a_request(:any, /Public\.Example/i)).not_to have_been_made
    end

    it "frontend_url: rejects iss = server_url issuer (exactly one issuer)" do
      expect { client.auth.validate(sign(server_issuer)) }
        .to raise_error(KeycloakSdk::TokenValidationError, /issuer mismatch/)
    end

    it "frontend_url: JwtValidator.from_config expects the frontend issuer for id_tokens too" do
      store = KeycloakSdk::JwksStore.new(jwks_url: "#{server_oidc}/certs", http: KeycloakSdk::Http.build(config) do |f|
        f.response :json
      end)
      validator = KeycloakSdk::JwtValidator.from_config(config: config, jwks_store: store)
      now = Time.now.to_i
      claims = { "sub" => "u", "iss" => frontend_issuer, "aud" => "app", "exp" => now + 300, "iat" => now,
                 "typ" => "ID", "azp" => "app" }
      expect(validator.validate_id_token(JWT.encode(claims, rsa, "RS256", { kid: kid }), client_id: "app").issuer)
        .to eq(frontend_issuer)
      expect do
        validator.validate_id_token(JWT.encode(claims.merge("iss" => server_issuer), rsa, "RS256", { kid: kid }),
                                    client_id: "app")
      end.to raise_error(KeycloakSdk::TokenValidationError, /issuer mismatch/)
    end
  end
end
