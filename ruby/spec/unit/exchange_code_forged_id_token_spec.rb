# frozen_string_literal: true

require "spec_helper"
require "jwt"
require "openssl"

# 위조 id_token — nonce 는 맞고 iss·aud·exp 도 맞지만, realm JWKS 밖의 키로 RS256 서명했다. 실서버는 자기 키로만
# 서명하므로 이 토큰을 만들 수 없다 — 통합(`spec/integration/code_exchange_spec.rb`)이 못 덮는 자리를 여기서 고정한다.
# ⚠️ 검증기는 목이 아니라 **실물**(파사드가 조립한 JwtValidator·JwksStore)이다. `auth_client_spec.rb` 의 nonce 예제는
# `instance_double` 검증기라 「서명 검증을 건너뛰는」 변이를 못 본다.
RSpec.describe KeycloakSdk::AuthClient, "#exchange_code with a forged RS256 id_token" do
  let(:client) do
    KeycloakSdk::KeycloakClient.new(
      KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo",
                              client_id: "app", client_secret: "sekret")
    )
  end
  let(:realm_key) { OpenSSL::PKey::RSA.generate(2048) }

  before do
    stub_request(:get, "https://kc.example.com/realms/demo/protocol/openid-connect/certs")
      .to_return(status: 200, body: { keys: [JWT::JWK.new(realm_key, kid: "realm-key").export] }.to_json,
                 headers: { "Content-Type" => "application/json" })
  end

  after { client.close }

  def exchange_with_id_token(id_token, via: client)
    stub_request(:post, "https://kc.example.com/realms/demo/protocol/openid-connect/token")
      .to_return(status: 200, headers: { "Content-Type" => "application/json" },
                 body: { access_token: "AT", token_type: "Bearer", expires_in: 300, id_token: id_token }.to_json)
    via.auth.exchange_code(code: "c", code_verifier: "v", redirect_uri: "https://app/cb", expected_nonce: "n-abc")
  end

  # Keycloak 의 id_token 모양(typ "ID") — 아래 거부가 종류가 아니라 키 · 길이 · 알고리즘 때문이게.
  def id_token(key, kid, alg: "RS256", **extra)
    now = Time.now.to_i
    claims = { "sub" => "user-1", "iss" => "https://kc.example.com/realms/demo", "aud" => "app", "typ" => "ID",
               "exp" => now + 300, "iat" => now, "nonce" => "n-abc" }.merge(extra.transform_keys(&:to_s))
    JWT.encode(claims, key, alg, { kid: kid })
  end

  # 대조군 — 같은 클레임을 realm 키로 서명하면 통과한다. 아래 거부가 클레임이 아니라 **키** 때문임을 보인다.
  it "accepts the same claims signed by the realm key (control)" do
    expect(exchange_with_id_token(id_token(realm_key, "realm-key")).access_token).to eq("AT")
  end

  it "rejects a forged signature under the realm's kid" do
    forged = id_token(OpenSSL::PKey::RSA.generate(2048), "realm-key")
    expect { exchange_with_id_token(forged) }
      .to raise_error(KeycloakSdk::AuthError, /\Aauthorization_code exchange failed: invalid id_token: /)
  end

  it "rejects a forged signature under a kid the JWKS does not have" do
    forged = id_token(OpenSSL::PKey::RSA.generate(2048), "forger-key")
    expect { exchange_with_id_token(forged) }
      .to raise_error(KeycloakSdk::AuthError, /\Aauthorization_code exchange failed: invalid id_token: /)
  end

  # 받는 토큰의 길이 상한 — 코드 교환의 id_token 은 검증기에 닿기 전에 토큰 응답에서 거부된다(묶음 s 계약 E1 — 전에는
  # 검증기의 「invalid id_token: JWT validation failed: token exceeds 256000 bytes」 였다). realm 키로 서명하고 클레임·nonce 가
  # 맞는 id_token 이라 상한이 없으면 이 교환은 **통과한다**(`id_token_cap_spec.rb` 가 그랜트 · 공급자 · admin 까지 덮는다).
  it "rejects a signed id_token over the cap without a JWKS request" do
    over = id_token(realm_key, "realm-key", pad: "a" * 192_000)
    expect(over.bytesize).to be > 256_000
    expect { exchange_with_id_token(over) }
      .to raise_error(KeycloakSdk::AuthError, "token response id_token exceeds 256000 bytes")
    expect(a_request(:get, "https://kc.example.com/realms/demo/protocol/openid-connect/certs")).not_to have_been_made
  end

  # 허용된 HS 도 같은 문이다 — 키를 찾기 전에 거부한다(등록부 hs-refusal-rests-on-libraries). kid 는 realm 키다.
  # SDK 가 거부했으므로 하위 원인이 없다(`spec/integration/code_exchange_spec.rb` 의 HS 변형이 기대는 사슬).
  # Config 는 HS 를 받지 않으므로(unsupported signature algorithm) 이 겹친 방어는 핀을 그대로 두는 공개 생성자로 연다 —
  # 파사드가 조립하는 그 셋(JwksStore · JwtValidator · AuthClient)을 같은 모양으로 조립한다.
  def hs_opened(config, https)
    store = KeycloakSdk::JwksStore.new(jwks_url: "https://kc.example.com/realms/demo/protocol/openid-connect/certs",
                                       http: https[0])
    validator = KeycloakSdk::JwtValidator.new(issuer: "https://kc.example.com/realms/demo", audience: "app",
                                              jwks_store: store, algorithms: %w[RS256 HS256])
    Struct.new(:auth).new(described_class.new(config: config, http: https[1], jwt_validator: validator))
  end

  it "rejects an allowed HS256 id_token without a JWKS request" do
    config = KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "app",
                                     client_secret: "sekret")
    https = [KeycloakSdk::Http.build(config) { |f| f.response :json, content_type: /\bjson$/ },
             KeycloakSdk::Http.build(config) do |f|
               f.request :url_encoded
               f.response :json, content_type: /\bjson$/
             end]
    forged = id_token(OpenSSL::Random.random_bytes(64), "realm-key", alg: "HS256")
    expect { exchange_with_id_token(forged, via: hs_opened(config, https)) }
      .to raise_error(KeycloakSdk::AuthError, "authorization_code exchange failed: invalid id_token: " \
                                              "JWT validation failed: algorithm not allowed: HS256 " \
                                              "(a JWKS holds public keys only)") { |e| expect(e.cause.cause).to be_nil }
    expect(a_request(:get, "https://kc.example.com/realms/demo/protocol/openid-connect/certs")).not_to have_been_made
  ensure
    https&.each(&:close)
  end

  it "refuses HS256 in signature_algorithms at construction (unsupported signature algorithm)" do
    expect do
      KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "app",
                              client_secret: "sekret", signature_algorithms: %w[RS256 HS256])
    end.to raise_error(KeycloakSdk::ConfigError, "unsupported signature algorithm: HS256")
  end
end
