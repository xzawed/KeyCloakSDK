# frozen_string_literal: true

require "spec_helper"

# X-01 — 파사드 admin 요청이 401 을 받으면 파사드는 보낸 bearer 값(다듬은 b64token) 그대로 공급자의 `invalidate(token)` 을
# 부른다(있을 때만 · `respond_to?`). 그 호출은 예전 그대로 같은 401 오류로 실패하고 다시 보내지 않는다. SDK 의
# `ClientCredentialsTokenProvider` 는 캐시가 그 토큰일 때만 버린다(그 사이 새로 받은 토큰은 둔다) — 다음 호출이 다시 받는다.
# 토큰 부여와 `raw` 는 이 규칙 밖이다. 수정 전: 401 뒤에도 만료까지 같은 토큰을 보냈다.
module Admin401InvalidateSpec
  SERVER = "https://kc.example.com"
  TOKEN_URL = "#{SERVER}/realms/demo/protocol/openid-connect/token".freeze
  USERS_URL = "#{SERVER}/admin/realms/demo/users".freeze
  JSON_TYPE = { "Content-Type" => "application/json" }.freeze

  def self.grant(token)
    { status: 200, headers: JSON_TYPE, body: { access_token: token, expires_in: 300, token_type: "Bearer" }.to_json }
  end

  # 받은 토큰과 그 순서를 적는 공급자 — `invalidate` 가 있는 꼴.
  class RecordingProvider
    attr_reader :invalidated

    def initialize(token)
      @token = token
      @invalidated = []
    end

    def access_token = @token

    def invalidate(token)
      @invalidated << token
    end
  end
end

RSpec.describe KeycloakSdk::Admin::AdminClient do
  let(:spec) { Admin401InvalidateSpec }
  let(:config) do
    KeycloakSdk::Config.new(server_url: spec::SERVER, realm: "demo", client_id: "svc", client_secret: "sekret")
  end

  def outcome
    [:ok, yield]
  rescue KeycloakSdk::Error => e
    [e.class, e.message, e.respond_to?(:status) ? e.status : nil]
  end

  context "with the SDK's ClientCredentialsTokenProvider" do
    let(:client) { KeycloakSdk::KeycloakClient.new(config) }

    after { client.close }

    it "admin 401 invalidates the cached token: the next facade call grants again and sends the new token",
       :aggregate_failures do
      grants = stub_request(:post, spec::TOKEN_URL).to_return(spec.grant("AT1"), spec.grant("AT2"))
      refused = stub_request(:get, spec::USERS_URL).with(headers: { "Authorization" => "Bearer AT1" })
                                                   .to_return(status: 401, body: "")
      served = stub_request(:get, spec::USERS_URL).with(headers: { "Authorization" => "Bearer AT2" })
                                                  .to_return(status: 200, headers: spec::JSON_TYPE, body: "[]")

      expect(outcome { client.admin.users.list })
        .to eq([KeycloakSdk::AdminError, "admin request failed: HTTP 401", 401])
      expect(grants).to have_been_requested.once
      expect(outcome { client.admin.users.list }).to eq([:ok, []])
      expect(grants).to have_been_requested.twice
      expect(refused).to have_been_requested.once # 401 은 다시 보내지 않는다
      expect(served).to have_been_requested.once
    end

    it "admin 401 invalidates nothing for a token that is no longer the cached one" do
      grants = stub_request(:post, spec::TOKEN_URL).to_return(spec.grant("AT1"), spec.grant("AT2"))
      provider = KeycloakSdk::ClientCredentialsTokenProvider.new(config: config, http: KeycloakSdk::Http.build(config))
      expect(provider.access_token).to eq("AT1")
      provider.invalidate("AT0")
      expect([provider.access_token, provider.access_token]).to eq(%w[AT1 AT1])
      expect(grants).to have_been_requested.once
      provider.invalidate("AT1")
      expect(provider.access_token).to eq("AT2")
    end

    it "admin 401 invalidates nothing on an empty cache" do
      provider = KeycloakSdk::ClientCredentialsTokenProvider.new(config: config, http: KeycloakSdk::Http.build(config))
      expect(provider.invalidate("AT1")).to be_nil
      expect(provider.inspect).to include("cached=nil")
    end

    it "keeps the token on a 403 (only a 401 invalidates)" do
      grants = stub_request(:post, spec::TOKEN_URL).to_return(spec.grant("AT1"), spec.grant("AT2"))
      stub_request(:get, spec::USERS_URL).to_return({ status: 403, body: "" },
                                                    { status: 200, headers: spec::JSON_TYPE, body: "[]" })
      expect(outcome { client.admin.users.list }.first).to eq(KeycloakSdk::ForbiddenError)
      expect(outcome { client.admin.users.list }).to eq([:ok, []])
      expect(grants).to have_been_requested.once
    end
  end

  context "with a consumer provider" do
    subject(:admin) { described_class.new(config: config, token_provider: provider) }

    let(:provider) { spec::RecordingProvider.new(" AT1\t") }

    after { admin.close }

    it "admin 401 invalidates with the exact trimmed bearer the facade sent, once, and fails as before",
       :aggregate_failures do
      stub = stub_request(:delete, "#{spec::USERS_URL}/u1").to_return(status: 401, body: '{"error":"HTTP 401"}',
                                                                      headers: spec::JSON_TYPE)
      expect(outcome { admin.users.delete("u1") })
        .to eq([KeycloakSdk::AdminError, "admin request failed: HTTP 401", 401])
      expect(provider.invalidated).to eq(["AT1"])
      expect(stub).to have_been_requested.once
    end

    it "admin 401 invalidates on a facade write and read alike" do
      stub_request(:post, spec::USERS_URL).to_return(status: 401)
      stub_request(:get, "#{spec::USERS_URL}/u1").to_return(status: 401)
      outcome { admin.users.create({ username: "a" }) }
      outcome { admin.users.get("u1") }
      expect(provider.invalidated).to eq(%w[AT1 AT1])
    end

    it "does not invalidate on a raw request's 401 (raw is the caller's)" do
      stub_request(:get, spec::USERS_URL).to_return(status: 401)
      expect(admin.raw.get("admin/realms/demo/users").status).to eq(401)
      expect(provider.invalidated).to be_empty
    end

    it "keeps the 401 error when the consumer's invalidate raises" do
      def provider.invalidate(_token) = raise("consumer bug")
      stub_request(:get, spec::USERS_URL).to_return(status: 401)
      expect(outcome { admin.users.list }).to eq([KeycloakSdk::AdminError, "admin request failed: HTTP 401", 401])
    end
  end

  context "with a consumer provider without invalidate" do
    subject(:admin) { described_class.new(config: config, token_provider: Struct.new(:access_token).new("AT1")) }

    after { admin.close }

    it "fails a 401 as before" do
      stub_request(:get, spec::USERS_URL).to_return(status: 401)
      expect(outcome { admin.users.list }).to eq([KeycloakSdk::AdminError, "admin request failed: HTTP 401", 401])
    end
  end
end
