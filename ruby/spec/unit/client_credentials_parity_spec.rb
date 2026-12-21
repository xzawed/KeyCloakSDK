# frozen_string_literal: true

require "spec_helper"
require "base64"
require "uri"

# 등록부 client-credentials-implemented-twice — client_credentials 그랜트가 둘이다: `AuthClient#client_credentials_token`
# 과 admin 이 쓰는 `ClientCredentialsTokenProvider`. 같은 설정이면 둘은 같은 요청을 보내고 같은 응답을 같게 판정한다:
# scope(빈 값이면 보내지 않는다) · 클라이언트 인증(HTTP Basic — id·secret 을 각각 form-url-encode, RFC 6749 §2.3.1 — 본문에는
# client_id·client_secret 이 없다, nil 시크릿은 빈 값) · token_type(bearer, 대소문자 무시). 수정 전 provider 는 `scope=` 를
# 보냈고, id·secret 을 본문에 실었고, token_type 을 보지 않았다.
RSpec.describe KeycloakSdk::ClientCredentialsTokenProvider, "#access_token (provider matches auth)" do
  let(:token_url) { "https://kc.example.com/realms/demo/protocol/openid-connect/token" }

  def config(**over)
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "svc:a+b é",
                            client_secret: "p@ss:w/rd+% é&=", **over)
  end

  def http(cfg)
    KeycloakSdk::Http.build(cfg) do |f|
      f.request :url_encoded
      f.response :json
    end
  end

  # 같은 설정의 두 그랜트가 보낸 토큰 요청 — [Authorization 머리, 정렬한 본문 쌍] 둘.
  def sent_by_both(cfg)
    sent = []
    stub_request(:post, token_url).to_return do |req|
      sent << [req.headers["Authorization"], URI.decode_www_form(req.body.to_s).sort]
      { status: 200, headers: { "Content-Type" => "application/json" },
        body: { access_token: "AT", token_type: "Bearer", expires_in: 300 }.to_json }
    end
    KeycloakSdk::AuthClient.new(config: cfg, http: http(cfg), jwt_validator: instance_double(KeycloakSdk::JwtValidator))
                           .client_credentials_token
    described_class.new(config: cfg, http: http(cfg)).access_token
    expect(sent.size).to eq(2)
    sent
  end

  it "provider matches auth client authentication: HTTP Basic, id and secret form-url-encoded, none in the body" do
    auth, provider = sent_by_both(config)
    pair = "#{URI.encode_www_form_component('svc:a+b é')}:#{URI.encode_www_form_component('p@ss:w/rd+% é&=')}"
    expect(auth).to eq(["Basic #{Base64.strict_encode64(pair)}",
                        [%w[grant_type client_credentials], %w[scope openid]]])
    expect(provider).to eq(auth)
  end

  # 시크릿이 없으면 둘 다 Basic 없이 client_id 를 본문에 싣는다(secretless_client_auth_spec — 예전에는 Basic `id:`).
  it "provider matches auth with no client secret (secretless: form client_id, no Basic)" do
    auth, provider = sent_by_both(config(client_secret: nil))
    expect(auth).to eq([nil, [["client_id", "svc:a+b é"], %w[grant_type client_credentials], %w[scope openid]]])
    expect(provider).to eq(auth)
  end

  { "no scopes" => [], "one blank scope" => [""], "blank scopes" => [" ", ""] }.each do |name, scopes|
    it "provider matches auth scope omitted (#{name})" do
      auth, provider = sent_by_both(config(scopes: scopes))
      expect(auth.last).to eq([%w[grant_type client_credentials]])
      expect(provider).to eq(auth)
    end
  end

  it "provider matches auth scope for configured scopes" do
    auth, provider = sent_by_both(config(scopes: %w[openid profile]))
    expect(provider).to eq(auth)
  end

  { "token_type mac" => { access_token: "AT", token_type: "mac", expires_in: 300 },
    "no token_type" => { access_token: "AT", expires_in: 300 } }.each do |name, body|
    it "provider matches auth token_type check: #{name} fails with the auth error, caching nothing" do
      stub = stub_request(:post, token_url).to_return(status: 200, body: body.to_json,
                                                      headers: { "Content-Type" => "application/json" })
      cfg = config
      auth = KeycloakSdk::AuthClient.new(config: cfg, http: http(cfg),
                                         jwt_validator: instance_double(KeycloakSdk::JwtValidator))
      provider = described_class.new(config: cfg, http: http(cfg))
      expect { auth.client_credentials_token }.to raise_error(KeycloakSdk::AuthError) do |want|
        expect { provider.access_token }.to raise_error(KeycloakSdk::AuthError) do |got|
          expect([got.message, got.oauth_error]).to eq([want.message, want.oauth_error])
        end
      end
      expect { provider.access_token }.to raise_error(KeycloakSdk::AuthError)
      expect(stub).to have_been_requested.times(3)
    end
  end

  it "provider matches auth token_type check: bearer is case-insensitive" do
    body = { access_token: "AT", token_type: "bEaReR", expires_in: 300 }.to_json
    stub_request(:post, token_url).to_return(status: 200, body: body, headers: { "Content-Type" => "application/json" })
    expect(described_class.new(config: config, http: http(config)).access_token).to eq("AT")
  end
end
