# frozen_string_literal: true

require "spec_helper"
require "base64"
require "digest"

# 인가 URL 의 바이트 — rack-oauth2 2.3.0 의 `Client#authorization_uri` 가 만들던 그대로를 고정한다(B-01: 그 gem 을 뺐다).
# 그 조립은 `Util.redirect_uri` 였다: 빈 값(nil · 공백뿐인 문자열 · 빈 배열)은 빼고, ActiveSupport `Hash#to_query` 로
# `키=값` 을 CGI.escape 하고 **문자열째 정렬해** `&` 로 잇고, `+` 를 `%20` 으로 바꿔 엔드포인트의 쿼리로 달았다.
# 아래 기대값은 rack-oauth2 가 있던 main(d6ccf64c)에서 이 파일로 잰 것이다 — 조립을 SDK 로 옮긴 뒤에도 같아야 한다.
RSpec.describe KeycloakSdk::AuthClient, "#create_authorization_request URL bytes" do
  let(:config) do
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "app",
                            client_secret: "sekret", scopes: %w[openid email])
  end
  let(:auth) do
    described_class.new(config: config, http: KeycloakSdk::Http.build(config),
                        jwt_validator: instance_double(KeycloakSdk::JwtValidator))
  end
  let(:endpoint) { "https://kc.example.com/realms/demo/protocol/openid-connect/auth" }

  def challenge(req)
    Base64.urlsafe_encode64(Digest::SHA256.digest(req.code_verifier), padding: false)
  end

  it "keeps today's parameters, escaping and order" do
    req = auth.create_authorization_request(redirect_uri: "https://app/cb?x=1&y=~*", state: "s t+%/~*é",
                                            nonce: "n-1")
    expect(req.url).to eq(
      "#{endpoint}?client_id=app&code_challenge=#{challenge(req)}&code_challenge_method=S256&nonce=n-1" \
      "&redirect_uri=https%3A%2F%2Fapp%2Fcb%3Fx%3D1%26y%3D~%2A&response_type=code&scope=openid%20email" \
      "&state=s%20t%2B%25%2F~%2A%C3%A9"
    )
  end

  # 빈 scopes 는 이제 openid 하나다 — 인가 요청은 늘 openid 를 싣는다(auth_client_spec 의 「auth url openid scope …」).
  it "sends openid for empty scopes" do
    req = auth.create_authorization_request(redirect_uri: "https://app/cb", scopes: [], state: "s", nonce: "n")
    expect(req.url).to eq("#{endpoint}?client_id=app&code_challenge=#{challenge(req)}&code_challenge_method=S256" \
                          "&nonce=n&redirect_uri=https%3A%2F%2Fapp%2Fcb&response_type=code&scope=openid&state=s")
  end

  # 예전에는 빈 값이 URL 에서 조용히 빠져, CSRF 검사(state)나 재생 방지(nonce)가 없는 로그인이 나갔다.
  %i[state nonce].each do |name|
    ["", " \t", [], {}, false, ["b", nil], { a: 1 }].each do |blank|
      it "refuses the #{name} #{blank.inspect} before the verifier is generated" do
        allow(SecureRandom).to receive(:urlsafe_base64).and_call_original
        expect { auth.create_authorization_request(redirect_uri: "https://app/cb", state: "s", nonce: "n", name => blank) }
          .to raise_error(KeycloakSdk::ConfigError, "invalid #{name}: must be a non-blank string")
        expect(SecureRandom).not_to have_received(:urlsafe_base64)
      end
    end

    it "generates the #{name} when nil is given" do
      req = auth.create_authorization_request(redirect_uri: "https://app/cb", name => nil)
      expect(req.public_send(name)).to match(/\A[A-Za-z0-9_-]{32}\z/)
      expect(req.url).to include("&#{name}=#{req.public_send(name)}")
    end
  end

  it "returns the state and nonce as the Strings it sent" do
    req = auth.create_authorization_request(redirect_uri: "https://app/cb", state: 42, nonce: :sym)
    expect([req.state, req.nonce]).to eq(%w[42 sym])
  end

  it "sends a state or nonce that is not a String as its text, as before" do
    req = auth.create_authorization_request(redirect_uri: "https://app/cb", scopes: ["a b"], state: 42, nonce: :sym)
    expect(req.url).to eq("#{endpoint}?client_id=app&code_challenge=#{challenge(req)}&code_challenge_method=S256" \
                          "&nonce=sym&redirect_uri=https%3A%2F%2Fapp%2Fcb&response_type=code&scope=openid%20a%20b" \
                          "&state=42")
  end
end
