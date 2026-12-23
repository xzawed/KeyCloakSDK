# frozen_string_literal: true

require "spec_helper"

# SDK 가 짓는 Faraday 연결 셋(폼 · JWKS · admin)의 모든 요청이 같은 User-Agent 를 싣는다 — 전에는 `Faraday v…` 였다.
RSpec.describe KeycloakSdk::KeycloakClient do
  let(:sent) { [] }
  let(:kc) do
    described_class.new(KeycloakSdk::Config.new(server_url: "http://kc.test", realm: "r", client_id: "c",
                                                client_secret: "s"))
  end
  let(:bodies) do
    { "token" => { access_token: "AT", token_type: "Bearer", expires_in: 300 }, "introspect" => { active: false },
      "certs" => { keys: [] }, "u1" => { id: "u1" } }
  end

  before do
    stub_request(:any, %r{\Ahttp://kc\.test/}).to_return do |req|
      lane = req.uri.path.split("/").last
      sent << [lane, req.headers["User-Agent"]]
      next { status: 204 } if lane == "logout"

      { status: 200, headers: { "Content-Type" => "application/json" }, body: bodies.fetch(lane).to_json }
    end
  end

  it "sends keycloak-sdk-ruby/<version> on every lane" do
    kc.auth.client_credentials_token
    kc.auth.introspect("t")
    kc.auth.logout(refresh_token: "rt")
    forged = [{ alg: "RS256", kid: "k1" }, { sub: "u" }].map { |h| Base64.urlsafe_encode64(h.to_json, padding: false) }
    expect { kc.auth.validate("#{forged.join('.')}.c2ln") }.to raise_error(KeycloakSdk::TransportError, /no keys/)
    kc.admin.users.get("u1")

    expect(sent).to eq(%w[token introspect logout certs token u1]
      .map { |lane| [lane, "keycloak-sdk-ruby/#{KeycloakSdk::VERSION}"] })
  end

  it "keeps the User-Agent set on the raw connection" do
    kc.admin.raw.headers["User-Agent"] = "mine/1"
    kc.admin.users.get("u1")

    expect(sent.last).to eq(["u1", "mine/1"])
  end
end
