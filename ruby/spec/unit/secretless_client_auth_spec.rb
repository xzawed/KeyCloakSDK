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
RSpec.describe "Secretless client authentication and tls_client_auth" do # rubocop:disable RSpec/DescribeClass
  server = "https://kc.example.com"
  base = "#{server}/realms/demo/protocol/openid-connect"
  token_url = "#{base}/token"
  json = { "Content-Type" => "application/json" }
  token_body = { access_token: "AT", token_type: "Bearer", expires_in: 300 }.to_json

  def config(**over)
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "svc:a+b é", **over)
  end

  def form_http(cfg)
    KeycloakSdk::Http.build(cfg) do |f|
      f.request :url_encoded
      f.response :json, content_type: /\bjson$/
    end
  end

  # 사이트마다 — [요청 URL, 응답, 부르는 법].
  sites = {
    "client_credentials" => [token_url, { status: 200, headers: json, body: token_body },
                             ->(c, _cfg) { c.auth.client_credentials_token }],
    "authorization_code" => [token_url, { status: 200, headers: json, body: token_body },
                             lambda { |c, _cfg|
                               c.auth.exchange_code(code: "the-code", code_verifier: "the-verifier",
                                                    redirect_uri: "https://app/cb")
                             }],
    "refresh_token" => [token_url, { status: 200, headers: json, body: token_body },
                        ->(c, _cfg) { c.auth.refresh(refresh_token: "the-rt") }],
    "introspection" => ["#{base}/token/introspect", { status: 200, headers: json, body: '{"active":false}' },
                        ->(c, _cfg) { c.auth.introspect("the-token") }],
    "logout" => ["#{base}/logout", { status: 204, body: "" }, ->(c, _cfg) { c.auth.logout(refresh_token: "the-rt") }],
    "token provider" => [token_url, { status: 200, headers: json, body: token_body },
                         lambda { |_, cfg|
                           KeycloakSdk::ClientCredentialsTokenProvider.new(config: cfg, http: form_http(cfg)).access_token
                         }],
    "admin self-grant" => [token_url, { status: 200, headers: json, body: token_body },
                           lambda { |c, _cfg|
                             stub_request(:get, "#{server}/admin/realms/demo/users")
                               .to_return(status: 200, headers: json, body: "[]")
                             c.admin.users.list
                           }]
  }

  # 그 사이트가 보낸 요청 하나 — [Authorization 머리, 본문의 (키, 값) 쌍(순서대로)].
  def sent_by(url, response, call, cfg)
    sent = []
    stub_request(:post, url).to_return do |req|
      sent << [req.headers["Authorization"], URI.decode_www_form(req.body.to_s)]
      response
    end
    client = KeycloakSdk::KeycloakClient.new(cfg)
    instance_exec(client, cfg, &call)
    expect(sent.size).to eq(1)
    sent.first
  ensure
    client&.close
  end

  modes = {
    "secretless (default mode, client_secret nil)" => {},
    "secretless (default mode, client_secret \"\")" => { client_secret: "" },
    "tls_client_auth mode" => { client_authentication: :tls_client_auth }
  }

  sites.each do |site, (url, response, call)|
    modes.each do |mode, over|
      it "#{site}: #{mode} sends form client_id, no Authorization, no client_secret key" do
        auth, form = sent_by(url, response, call, config(**over))
        expect(auth).to be_nil
        expect(form.count { |k, _| k == "client_id" }).to eq(1)
        expect(form.assoc("client_id")).to eq(["client_id", "svc:a+b é"])
        expect(form.map(&:first)).not_to include("client_secret")
      end
    end

    it "#{site}: with a client secret (not secretless) keeps today's placement" do
      auth, form = sent_by(url, response, call, config(client_secret: "p@ss:w/rd+% é&="))
      if %w[introspection logout].include?(site)
        expect(auth).to be_nil
        expect(form.assoc("client_id")).to eq(["client_id", "svc:a+b é"])
        expect(form.assoc("client_secret")).to eq(["client_secret", "p@ss:w/rd+% é&="])
      else
        pair = "#{URI.encode_www_form_component('svc:a+b é')}:#{URI.encode_www_form_component('p@ss:w/rd+% é&=')}"
        expect(auth).to eq("Basic #{Base64.strict_encode64(pair)}")
        expect(form.map(&:first)).not_to include("client_id", "client_secret")
      end
    end
  end

  # B4 — 인증서를 SDK 에 두지 않아도 된다(메시 · 프록시가 내밀 수 있다).
  it "tls_client_auth mode without a TLS client certificate in the SDK builds and grants" do
    cfg = config(client_authentication: :tls_client_auth)
    expect(cfg.tls_client_cert).to be_nil
    auth, form = sent_by(token_url, { status: 200, headers: json, body: token_body },
                         ->(c, _cfg) { c.auth.client_credentials_token }, cfg)
    expect(auth).to be_nil
    expect(form).to eq([%w[grant_type client_credentials], %w[scope openid], ["client_id", "svc:a+b é"]])
  end

  describe KeycloakSdk::Config, "client_authentication" do
    secret = "CANARY-TLS-CLIENT-AUTH-SECRET"
    message = "client_secret must not be set when client authentication is tls_client_auth"

    it "tls_client_auth: defaults to nil and keeps :tls_client_auth" do
      expect(config.client_authentication).to be_nil
      expect(config(client_authentication: nil).client_authentication).to be_nil
      expect(config(client_authentication: :tls_client_auth).client_authentication).to eq(:tls_client_auth)
      expect(config(client_authentication: :tls_client_auth)).to be_frozen
    end

    # B3 — 시크릿과 tls_client_auth 는 함께 둘 수 없다. 메시지는 정확히 그 문장이고 시크릿 값을 싣지 않는다.
    it "tls_client_auth with a client_secret is a ConfigError that does not echo the secret" do
      expect { config(client_secret: secret, client_authentication: :tls_client_auth) }
        .to raise_error(KeycloakSdk::ConfigError) { |e|
          expect(e.message).to eq(message)
          expect(e.full_message(highlight: false)).not_to include(secret)
          expect(e.cause).to be_nil
        }
    end

    # 「시크릿 없음」은 nil 과 정확히 "" 다(frontend_url · expected_audience 의 "" 와 같은 법) — 공백뿐인 값은 시크릿이다.
    it "tls_client_auth accepts an empty client_secret (no secret) and refuses a whitespace one" do
      expect(config(client_secret: "", client_authentication: :tls_client_auth).client_authentication)
        .to eq(:tls_client_auth)
      expect { config(client_secret: " ", client_authentication: :tls_client_auth) }
        .to raise_error(KeycloakSdk::ConfigError, message)
    end

    # 받는 값은 nil 과 :tls_client_auth 둘뿐 — 그 밖은 키워드 이름만 대는 ConfigError 이고 값을 되울리지 않는다.
    ["tls_client_auth", :private_key_jwt, :CANARYVALUE, "CANARYVALUE", 1, true, {}].each do |value|
      it "tls_client_auth: refuses client_authentication #{value.inspect} naming the keyword, not the value" do
        expect { config(client_authentication: value) }.to raise_error(KeycloakSdk::ConfigError) { |e|
          expect(e.message).to eq("client_authentication must be nil or :tls_client_auth")
          expect(e.message).not_to include("CANARYVALUE")
        }
      end
    end

    # B5 — inspect 가 시크릿 아닌 필드를 싣으므로 방식도 싣는다. 시크릿은 여전히 가린다.
    it "tls_client_auth: inspect shows the mode and still masks the secret" do
      expect(config(client_authentication: :tls_client_auth).inspect).to include("client_authentication=:tls_client_auth")
      expect(config.inspect).to include("client_authentication=nil")
      shown = config(client_secret: secret).inspect
      expect(shown).not_to include(secret)
      expect(shown).to include("client_secret=\"***\"")
    end
  end
end
