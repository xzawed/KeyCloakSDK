# frozen_string_literal: true

require "spec_helper"
require "base64"
require "uri"

# 시크릿 없는 클라이언트 인증의 모양과 tls_client_auth(RFC 8705 §2) — 등록부 client-auth-secret-post-only 의 첫 조각.
# 시크릿이 없으면 클라이언트를 밝히는 요청마다(세 그랜트 · introspection · logout · token provider · admin 의 자기 그랜트)
# `client_id` 를 폼 필드로 보내고 `Authorization` 머리도 `client_secret` 필드도(빈 값 · 맨 키 모두) 보내지 않는다 —
# Keycloak 26.6 의 x509 클라이언트는 Basic `id:` 를 400 "Missing client_id parameter" 로, introspection 의 Basic `id:` 를
# 401 로 거부한다(실측). 수정 전 Ruby 는 그랜트 · provider 에 Basic `id:` 를, introspect · logout 에 맨 `client_secret` 키를
# 실었다. 시크릿이 있으면 자리는 그대로다(그랜트 · provider 는 Basic, introspect · logout 은 본문).
# Ruby 에는 「시크릿이 없다」는 거부가 어느 자리에도 없다 — 그래서 tls_client_auth 에서 풀 거부도 없고, 아래 tls_client_auth
# 칸이 그 자리들(client_credentials · introspection · provider · admin)이 거부 없이 요청을 보낸다는 것까지 잰다.
module SecretlessClientAuthSpec
  SERVER = "https://kc.example.com"
  BASE = "#{SERVER}/realms/demo/protocol/openid-connect".freeze
  TOKEN_URL = "#{BASE}/token".freeze
  JSON_HEADERS = { "Content-Type" => "application/json" }.freeze
  TOKEN_OK = { status: 200, headers: JSON_HEADERS,
               body: { access_token: "AT", token_type: "Bearer", expires_in: 300 }.to_json }.freeze
  CLIENT_ID = "svc:a+b é"
  SECRET = "p@ss:w/rd+% é&="
  CANARY = "CANARY-TLS-CLIENT-AUTH-SECRET"
  B3_MESSAGE = "client_secret must not be set when client authentication is tls_client_auth"

  # 사이트 => [요청 URL, 응답]. 부르는 법은 `call_site`.
  SITES = {
    "client_credentials" => [TOKEN_URL, TOKEN_OK],
    "authorization_code" => [TOKEN_URL, TOKEN_OK],
    "refresh_token" => [TOKEN_URL, TOKEN_OK],
    "introspection" => ["#{BASE}/token/introspect", { status: 200, headers: JSON_HEADERS, body: '{"active":false}' }],
    "logout" => ["#{BASE}/logout", { status: 204, body: "" }],
    "token provider" => [TOKEN_URL, TOKEN_OK],
    "admin self-grant" => [TOKEN_URL, TOKEN_OK]
  }.freeze

  MODES = {
    "secretless (default mode, client_secret nil)" => {},
    "secretless (default mode, client_secret \"\")" => { client_secret: "" },
    "tls_client_auth mode" => { client_authentication: :tls_client_auth }
  }.freeze
end

RSpec.describe "Secretless client authentication and tls_client_auth" do # rubocop:disable RSpec/DescribeClass
  def config(**over)
    KeycloakSdk::Config.new(server_url: SecretlessClientAuthSpec::SERVER, realm: "demo",
                            client_id: SecretlessClientAuthSpec::CLIENT_ID, **over)
  end

  def form_http(cfg)
    KeycloakSdk::Http.build(cfg) do |f|
      f.request :url_encoded
      f.response :json, content_type: /\bjson$/
    end
  end

  def call_site(site, client, cfg)
    auth = client.auth
    case site
    when "client_credentials" then auth.client_credentials_token
    when "authorization_code"
      auth.exchange_code(code: "the-code", code_verifier: "the-verifier", redirect_uri: "https://app/cb")
    when "refresh_token" then auth.refresh(refresh_token: "the-rt")
    when "introspection" then auth.introspect("the-token")
    when "logout" then auth.logout(refresh_token: "the-rt")
    when "token provider" then KeycloakSdk::ClientCredentialsTokenProvider.new(config: cfg, http: form_http(cfg))
                                                                          .access_token
    else
      stub_request(:get, "#{SecretlessClientAuthSpec::SERVER}/admin/realms/demo/users")
        .to_return(status: 200, headers: SecretlessClientAuthSpec::JSON_HEADERS, body: "[]")
      client.admin.users.list
    end
  end

  # 그 사이트가 보낸 요청 하나 — [Authorization 머리, 본문의 (키, 값) 쌍].
  def sent_by(site, cfg)
    url, response = SecretlessClientAuthSpec::SITES.fetch(site)
    sent = []
    stub_request(:post, url).to_return do |req|
      sent << [req.headers["Authorization"], URI.decode_www_form(req.body.to_s)]
      response
    end
    client = KeycloakSdk::KeycloakClient.new(cfg)
    call_site(site, client, cfg)
    expect(sent.size).to eq(1)
    sent.first
  ensure
    client&.close
  end

  SecretlessClientAuthSpec::SITES.each_key do |site|
    SecretlessClientAuthSpec::MODES.each do |mode, over|
      it "#{site}: #{mode} sends form client_id, no Authorization, no client_secret key" do
        auth, form = sent_by(site, config(**over))
        expect(auth).to be_nil
        expect(form.count { |k, _| k == "client_id" }).to eq(1)
        expect(form.assoc("client_id")).to eq(["client_id", SecretlessClientAuthSpec::CLIENT_ID])
        expect(form.map(&:first)).not_to include("client_secret")
      end
    end

    it "#{site}: with a client secret (not secretless) keeps today's placement" do
      auth, form = sent_by(site, config(client_secret: SecretlessClientAuthSpec::SECRET))
      if %w[introspection logout].include?(site)
        expect(auth).to be_nil
        expect(form.assoc("client_id")).to eq(["client_id", SecretlessClientAuthSpec::CLIENT_ID])
        expect(form.assoc("client_secret")).to eq(["client_secret", SecretlessClientAuthSpec::SECRET])
      else
        pair = [SecretlessClientAuthSpec::CLIENT_ID, SecretlessClientAuthSpec::SECRET]
               .map { |v| URI.encode_www_form_component(v) }.join(":")
        expect(auth).to eq("Basic #{Base64.strict_encode64(pair)}")
        expect(form.map(&:first)).not_to include("client_id", "client_secret")
      end
    end
  end

  # B4 — 인증서를 SDK 에 두지 않아도 된다(메시 · 프록시가 내밀 수 있다).
  it "tls_client_auth mode without a TLS client certificate in the SDK builds and grants" do
    cfg = config(client_authentication: :tls_client_auth)
    expect(cfg.tls_client_cert).to be_nil
    auth, form = sent_by("client_credentials", cfg)
    expect(auth).to be_nil
    expect(form.sort).to eq([["client_id", SecretlessClientAuthSpec::CLIENT_ID], %w[grant_type client_credentials],
                             %w[scope openid]])
  end

  describe KeycloakSdk::Config, "client_authentication" do
    it "tls_client_auth: defaults to nil and keeps :tls_client_auth" do
      expect(config.client_authentication).to be_nil
      expect(config(client_authentication: nil).client_authentication).to be_nil
      expect(config(client_authentication: :tls_client_auth).client_authentication).to eq(:tls_client_auth)
      expect(config(client_authentication: :tls_client_auth)).to be_frozen
    end

    # B3 — 시크릿과 tls_client_auth 는 함께 둘 수 없다. 메시지는 정확히 그 문장이고 시크릿 값을 싣지 않는다.
    it "tls_client_auth with a client_secret is a ConfigError that does not echo the secret" do
      expect { config(client_secret: SecretlessClientAuthSpec::CANARY, client_authentication: :tls_client_auth) }
        .to raise_error(KeycloakSdk::ConfigError) { |e|
          expect(e.message).to eq(SecretlessClientAuthSpec::B3_MESSAGE)
          expect(e.full_message(highlight: false)).not_to include(SecretlessClientAuthSpec::CANARY)
          expect(e.cause).to be_nil
        }
    end

    # 「시크릿 없음」은 nil 과 정확히 "" 다(frontend_url · expected_audience 의 "" 와 같은 법) — 공백뿐인 값은 시크릿이다.
    it "tls_client_auth accepts an empty client_secret (no secret) and refuses a whitespace one" do
      expect(config(client_secret: "", client_authentication: :tls_client_auth).client_authentication)
        .to eq(:tls_client_auth)
      expect { config(client_secret: " ", client_authentication: :tls_client_auth) }
        .to raise_error(KeycloakSdk::ConfigError, SecretlessClientAuthSpec::B3_MESSAGE)
    end

    # 받는 값은 nil · :tls_client_auth · PrivateKeyJwt 뿐 — 그 밖은 키워드 이름만 대는 ConfigError 이고 값을 되울리지 않는다.
    ["tls_client_auth", :private_key_jwt, :CANARYVALUE, "CANARYVALUE", 1, true, {}].each do |value|
      it "tls_client_auth: refuses client_authentication #{value.inspect} naming the keyword, not the value" do
        expect { config(client_authentication: value) }.to raise_error(KeycloakSdk::ConfigError) { |e|
          expect(e.message).to eq("client_authentication must be nil, :tls_client_auth or a KeycloakSdk::PrivateKeyJwt")
          expect(e.message).not_to include("CANARYVALUE")
        }
      end
    end

    # B5 — inspect 가 시크릿 아닌 필드를 싣으므로 방식도 싣는다. 시크릿은 여전히 가린다.
    it "tls_client_auth: inspect shows the mode and still masks the secret" do
      expect(config(client_authentication: :tls_client_auth).inspect)
        .to include("client_authentication=:tls_client_auth")
      expect(config.inspect).to include("client_authentication=nil")
      shown = config(client_secret: SecretlessClientAuthSpec::CANARY).inspect
      expect(shown).not_to include(SecretlessClientAuthSpec::CANARY)
      expect(shown).to include("client_secret=\"***\"")
    end
  end
end
