# frozen_string_literal: true

require "spec_helper"
require "jwt"
require "openssl"
require "pp"
require "uri"

# private_key_jwt 클라이언트 인증(RFC 7523 §2.2 · OIDC Core §9) — 등록부 client-auth-secret-post-only 의 둘째 조각.
# 클라이언트를 밝히는 요청마다(세 그랜트 · introspection · logout · token provider · admin 의 자기 그랜트) 새로 서명한
# 단언을 `client_assertion_type` · `client_assertion` 폼 필드로 싣고, `Authorization` 머리도 `client_secret` 필드도 보내지
# 않는다. 단언의 클레임은 정확히 iss · sub(= client_id) · aud(= SDK 의 issuer 문자열 하나) · jti · iat · exp(= iat + 60)다.
# 키는 Config 를 지을 때 한 번 읽는다(요청 때가 아니다) — 검사 순서와 문구는 아홉 언어 계약이다.
module PrivateKeyJwtSpec
  SERVER = "https://kc.example.com"
  FRONTEND = "https://login.example.com"
  BASE = "#{SERVER}/realms/demo/protocol/openid-connect".freeze
  TOKEN_URL = "#{BASE}/token".freeze
  ISSUER = "#{SERVER}/realms/demo".freeze
  JSON_HEADERS = { "Content-Type" => "application/json" }.freeze
  TOKEN_OK = { status: 200, headers: JSON_HEADERS,
               body: { access_token: "AT", token_type: "Bearer", expires_in: 300 }.to_json }.freeze
  CLIENT_ID = "svc:a+b é"
  ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
  CLAIMS = %w[aud exp iat iss jti sub].freeze
  FIXTURES = File.expand_path("../fixtures/pkjwt", __dir__)
  ALGS = %w[RS256 RS384 RS512 PS256 PS384 PS512 ES256 ES384].freeze
  ALG_MESSAGE = "private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384"
  PEM_MESSAGE = "private_key_jwt key must be an unencrypted PKCS#8 PEM private key " \
                "(convert with: openssl pkcs8 -topk8 -nocrypt)"

  SITES = {
    "client_credentials" => [TOKEN_URL, TOKEN_OK],
    "authorization_code" => [TOKEN_URL, TOKEN_OK],
    "refresh_token" => [TOKEN_URL, TOKEN_OK],
    "introspection" => ["#{BASE}/token/introspect", { status: 200, headers: JSON_HEADERS, body: '{"active":false}' }],
    "logout" => ["#{BASE}/logout", { status: 204, body: "" }],
    "token provider" => [TOKEN_URL, TOKEN_OK],
    "admin self-grant" => [TOKEN_URL, TOKEN_OK]
  }.freeze

  # 표지 `TESTING KEY` 를 메모리에서 `PRIVATE KEY` 로 바꾼다(`scripts/test/gen-test-pkjwt.sh` — 비밀 검사기가 시험 키를
  # 진짜 키로 보지 않게).
  def self.pem(name) = File.read(File.join(FIXTURES, "#{name}.pem")).gsub("TESTING KEY", "PRIVATE KEY")

  # 공개 키 — RSA 는 비공개 키에서, EC 는 P-256 만 공개 키 파일이 있고 나머지는 비공개 키에서 꺼낸다.
  def self.public_key(name)
    key = OpenSSL::PKey.read(pem(name), "")
    OpenSSL::PKey.read(key.public_to_pem)
  end
end

RSpec.describe KeycloakSdk::PrivateKeyJwt do
  def pkjwt(name = "rsa2048", **opts)
    described_class.new(private_key_pem: PrivateKeyJwtSpec.pem(name), **opts)
  end

  def config(auth = pkjwt, **over)
    KeycloakSdk::Config.new(server_url: PrivateKeyJwtSpec::SERVER, realm: "demo",
                            client_id: PrivateKeyJwtSpec::CLIENT_ID, client_authentication: auth, **over)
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
      stub_request(:get, "#{PrivateKeyJwtSpec::SERVER}/admin/realms/demo/users")
        .to_return(status: 200, headers: PrivateKeyJwtSpec::JSON_HEADERS, body: "[]")
      client.admin.users.list
    end
  end

  # 그 사이트가 보낸 요청들 — [Authorization 머리, 본문의 (키, 값) 쌍] 마다.
  def sent_by(site, cfg, times: 1)
    url, response = PrivateKeyJwtSpec::SITES.fetch(site)
    sent = []
    stub_request(:post, url).to_return do |req|
      sent << [req.headers["Authorization"], URI.decode_www_form(req.body.to_s)]
      response
    end
    client = KeycloakSdk::KeycloakClient.new(cfg)
    times.times { call_site(site, client, cfg) }
    sent
  ensure
    client&.close
  end

  # 단언을 공개 키로 검증해 [클레임, 머리] 를 낸다 — 서명 · 알고리즘이 틀리면 JWT 가 실패한다.
  def verified(assertion, key_name, alg)
    JWT.decode(assertion, PrivateKeyJwtSpec.public_key(key_name), true, algorithms: [alg], verify_expiration: false)
  end

  def assertion_of(form)
    expect(form.count { |k, _| k == "client_assertion" }).to eq(1)
    form.assoc("client_assertion").last
  end

  # T1 — 머리 없음 · client_secret 없음 · 단언 두 필드가 한 번씩 · client_id 는 없거나 설정값.
  def expect_assertion_shape(auth, form)
    expect(auth).to be_nil
    expect(form.map(&:first)).not_to include("client_secret")
    expect(form.count { |k, _| k == "client_assertion_type" }).to eq(1)
    expect(form.assoc("client_assertion_type").last).to eq(PrivateKeyJwtSpec::ASSERTION_TYPE)
    expect(form.filter_map { |k, v| v if k == "client_id" } - [PrivateKeyJwtSpec::CLIENT_ID]).to be_empty
  end

  # T2 — 클레임은 정확히 그 여섯이고 aud 는 issuer 문자열 하나다.
  def expect_assertion_claims(claims, aud: PrivateKeyJwtSpec::ISSUER)
    expect(claims.keys.sort).to eq(PrivateKeyJwtSpec::CLAIMS)
    expect(claims.values_at("iss", "sub", "aud"))
      .to eq([PrivateKeyJwtSpec::CLIENT_ID, PrivateKeyJwtSpec::CLIENT_ID, aud])
    expect_assertion_times(*claims.values_at("iat", "exp", "jti"))
  end

  def expect_assertion_times(iat, exp, jti)
    expect(exp - iat).to eq(60)
    expect((iat - Time.now.to_i).abs).to be <= 5
    expect(jti).to be_a(String).and(satisfy { |j| !j.empty? })
  end

  # T1 · T2 — 사이트마다 모양과 단언의 내용.
  PrivateKeyJwtSpec::SITES.each_key do |site|
    it "private_key_jwt #{site}: sends a verifiable assertion, no Authorization, no client_secret" do
      sent = sent_by(site, config(pkjwt(key_id: "kid-1")))
      expect(sent.size).to eq(1)
      auth, form = sent.first
      expect_assertion_shape(auth, form)
      claims, header = verified(assertion_of(form), "rsa2048", "RS256")
      expect(header).to eq("alg" => "RS256", "kid" => "kid-1")
      expect_assertion_claims(claims)
    end
  end

  it "private_key_jwt: no kid header without key_id" do
    _, form = sent_by("client_credentials", config).first
    _, header = verified(assertion_of(form), "rsa2048", "RS256")
    expect(header).to eq("alg" => "RS256")
  end

  it "private_key_jwt: aud is the frontend issuer when frontend_url is set (the request still goes to server_url)" do
    _, form = sent_by("client_credentials", config(frontend_url: PrivateKeyJwtSpec::FRONTEND)).first
    claims, = verified(assertion_of(form), "rsa2048", "RS256")
    expect_assertion_claims(claims, aud: "#{PrivateKeyJwtSpec::FRONTEND}/realms/demo")
  end

  def jtis_of(sent) = sent.map { |_, form| verified(assertion_of(form), "rsa2048", "RS256").first["jti"] }

  # T3 — 요청마다 새 단언이다(캐시하지 않는다).
  %w[client_credentials introspection refresh_token logout].each do |site|
    it "private_key_jwt #{site}: two consecutive requests carry different jti" do
      jtis = jtis_of(sent_by(site, config, times: 2))
      expect(jtis.size).to eq(2)
      expect(jtis.uniq.size).to eq(2)
    end
  end

  it "private_key_jwt token provider: the grant after invalidate carries a different jti" do
    cfg = config
    provider = KeycloakSdk::ClientCredentialsTokenProvider.new(config: cfg, http: form_http(cfg))
    sent = []
    stub_request(:post, PrivateKeyJwtSpec::TOKEN_URL).to_return do |req|
      sent << [nil, URI.decode_www_form(req.body.to_s)]
      PrivateKeyJwtSpec::TOKEN_OK
    end
    provider.invalidate(provider.access_token)
    provider.access_token
    jtis = jtis_of(sent)
    expect(jtis.size).to eq(2)
    expect(jtis.uniq.size).to eq(2)
  end

  # T7 — admin 은 시크릿 없이 이 방식으로 돈다. 401 뒤의 새 자기 그랜트도 새 단언이다.
  it "private_key_jwt admin works without a client secret and re-grants with a fresh assertion after a 401" do
    sent = []
    stub_request(:post, PrivateKeyJwtSpec::TOKEN_URL).to_return do |req|
      sent << URI.decode_www_form(req.body.to_s)
      PrivateKeyJwtSpec::TOKEN_OK
    end
    stub_request(:get, "#{PrivateKeyJwtSpec::SERVER}/admin/realms/demo/users")
      .to_return({ status: 401, body: "" }, { status: 200, headers: PrivateKeyJwtSpec::JSON_HEADERS, body: "[]" })
    client = KeycloakSdk::KeycloakClient.new(config)
    expect { client.admin.users.list }.to raise_error(KeycloakSdk::AdminError)
    expect(client.admin.users.list).to eq([])
    jtis = jtis_of(sent.map { |form| [nil, form] })
    expect(jtis.size).to eq(2)
    expect(jtis.uniq.size).to eq(2)
  ensure
    client&.close
  end

  # T6 — EC 와 PSS 도 검증되는 단언을 낸다.
  { "ES256" => "ec-p256", "ES384" => "ec-p384", "PS256" => "rsa2048", "PS384" => "rsa2048", "PS512" => "rsa2048",
    "RS384" => "rsa2048", "RS512" => "rsa2048" }.each do |alg, key|
    it "private_key_jwt #{alg}: produces an assertion verifiable with the #{key} public key" do
      _, form = sent_by("client_credentials", config(pkjwt(key, algorithm: alg))).first
      claims, header = verified(assertion_of(form), key, alg)
      expect(header).to eq("alg" => alg)
      expect_assertion_claims(claims)
    end
  end

  it "private_key_jwt ES256: verifies with the separately generated P-256 public key file" do
    _, form = sent_by("client_credentials", config(pkjwt("ec-p256", algorithm: "ES256"))).first
    pub = OpenSSL::PKey.read(File.read(File.join(PrivateKeyJwtSpec::FIXTURES, "ec-p256-pub.pem")))
    expect { JWT.decode(assertion_of(form), pub, true, algorithms: ["ES256"]) }.not_to raise_error
  end

  # T4 — 검사 규칙과 순서.
  describe "validation (private_key_jwt)" do
    # 메시지 · 원인 없음 · 입력을 되울리지 않음(PEM 본문은 "MII" 로 시작한다).
    def expect_refused(message, &block)
      expect(&block).to raise_error(KeycloakSdk::ConfigError) { |e|
        expect(e.message).to eq(message)
        expect(e.cause).to be_nil
        expect(e.full_message(highlight: false)).not_to include("MII")
      }
    end

    it "private_key_jwt defaults to RS256 and no key_id, and accepts every allowlisted algorithm" do
      expect(pkjwt.algorithm).to eq("RS256")
      expect(pkjwt.key_id).to be_nil
      expect(pkjwt).to be_frozen
      keys = { "RS" => "rsa2048", "PS" => "rsa2048", "ES256" => "ec-p256", "ES384" => "ec-p384" }
      PrivateKeyJwtSpec::ALGS.each do |alg|
        expect(pkjwt(keys[alg] || keys[alg[0, 2]], algorithm: alg).algorithm).to eq(alg)
      end
    end

    # ES512 는 아홉 언어 모두 허용 목록 밖이다(BRIEF AMENDMENT 2).
    ["ES512", "rs256", "HS256", "none", "EdDSA", "", nil, :RS256].each do |alg|
      it "private_key_jwt rule 1: refuses algorithm #{alg.inspect}" do
        expect_refused(PrivateKeyJwtSpec::ALG_MESSAGE) { pkjwt("ec-p521", algorithm: alg) }
      end
    end

    { "PKCS#1" => -> { PrivateKeyJwtSpec.pem("rsa2048-pkcs1") },
      "encrypted PKCS#8" => -> { PrivateKeyJwtSpec.pem("rsa2048-encrypted") },
      "public key" => -> { File.read(File.join(PrivateKeyJwtSpec::FIXTURES, "rsa2048-pub.pem")) },
      "certificate" => -> { File.read(File.expand_path("../fixtures/tls/ca.pem", __dir__)) },
      "SEC1" => -> { OpenSSL::PKey.read(PrivateKeyJwtSpec.pem("ec-p256"), "").to_pem },
      "garbage" => -> { "not a key MIIgarbage" },
      "a broken body" => -> { "-----BEGIN PRIVATE KEY-----\nMIIAAAA\n-----END PRIVATE KEY-----\n" },
      "two blocks" => -> { PrivateKeyJwtSpec.pem("rsa2048") * 2 },
      "text before the block" => -> { "key:\n#{PrivateKeyJwtSpec.pem('rsa2048')}" },
      "text after the block" => -> { "#{PrivateKeyJwtSpec.pem('rsa2048')}trailing\n" },
      "a PKCS#8 block after a certificate" => lambda {
        File.read(File.expand_path("../fixtures/tls/ca.pem", __dir__)) + PrivateKeyJwtSpec.pem("rsa2048")
      },
      "empty" => -> { "" },
      "whitespace only" => -> { " \n\t" },
      "nil" => -> {},
      "a non-String" => -> { 42 } }.each do |what, pem|
      it "private_key_jwt rule 2: refuses #{what} without echoing it" do
        expect_refused(PrivateKeyJwtSpec::PEM_MESSAGE) { described_class.new(private_key_pem: pem.call) }
      end
    end

    it "private_key_jwt rule 2: surrounding whitespace is trimmed (CRLF too)" do
      pem = PrivateKeyJwtSpec.pem("rsa2048")
      expect(described_class.new(private_key_pem: " \n\t#{pem}\n\n ").algorithm).to eq("RS256")
      expect(described_class.new(private_key_pem: pem.gsub("\n", "\r\n")).algorithm).to eq("RS256")
    end

    it "private_key_jwt rule 2: an encrypted body relabelled PRIVATE KEY never blocks on a passphrase prompt" do
      expect(PrivateKeyJwtSpec.pem("rsa2048-encrypted")).to include("ENCRYPTED PRIVATE KEY")
      expect_refused(PrivateKeyJwtSpec::PEM_MESSAGE) do
        described_class.new(private_key_pem: PrivateKeyJwtSpec.pem("rsa2048-encrypted").sub("ENCRYPTED ", ""))
      end
    end

    { %w[ES256 rsa2048] => "ES256", %w[RS256 ec-p256] => "RS256", %w[PS256 ec-p256] => "PS256",
      %w[ES256 ec-p384] => "ES256", %w[ES384 ec-p256] => "ES384", %w[ES256 ec-p521] => "ES256",
      %w[ES384 ec-p521] => "ES384" }.each do |(alg, key), shown|
      it "private_key_jwt rule 3: refuses #{alg} with #{key}" do
        expect_refused("private_key_jwt key does not match algorithm #{shown}") { pkjwt(key, algorithm: alg) }
      end
    end

    # 다른 계열의 PKCS#8 키 — openssl 이 읽으므로 규칙 2 가 아니라 3 이다.
    { "Ed25519" => -> { OpenSSL::PKey.generate_key("ED25519") },
      "X25519" => -> { OpenSSL::PKey.generate_key("X25519") },
      "DSA" => -> { OpenSSL::PKey::DSA.generate(2048) },
      "RSASSA-PSS-only" => -> { OpenSSL::PKey.generate_key("RSA-PSS", "rsa_keygen_bits" => 2048) } }.each do |kind, key|
      it "private_key_jwt rule 3: refuses a PKCS#8 #{kind} key" do
        pem = key.call.private_to_pem
        expect(pem).to start_with("-----BEGIN PRIVATE KEY-----")
        expect_refused("private_key_jwt key does not match algorithm PS256") do
          described_class.new(private_key_pem: pem, algorithm: "PS256")
        end
      end
    end

    it "private_key_jwt rule 4: refuses an RSA key under 2048 bits" do
      expect_refused("private_key_jwt RSA key must be at least 2048 bits") { pkjwt("rsa1024") }
      expect_refused("private_key_jwt RSA key must be at least 2048 bits") { pkjwt("rsa1024", algorithm: "PS256") }
    end

    it "private_key_jwt rule 5: refuses an empty key_id" do
      expect_refused("private_key_jwt key_id must not be empty") { pkjwt(key_id: "") }
      expect_refused("private_key_jwt key_id must be a String") { pkjwt(key_id: :kid) }
    end

    it "private_key_jwt rule order: the first broken rule names the error" do
      expect_refused(PrivateKeyJwtSpec::ALG_MESSAGE) { described_class.new(private_key_pem: "MIIx", algorithm: "HS256") }
      expect_refused(PrivateKeyJwtSpec::PEM_MESSAGE) { described_class.new(private_key_pem: "MIIx", key_id: "") }
      expect_refused("private_key_jwt key does not match algorithm ES256") { pkjwt("rsa1024", algorithm: "ES256") }
      expect_refused("private_key_jwt RSA key must be at least 2048 bits") { pkjwt("rsa1024", key_id: "") }
    end

    it "private_key_jwt with a client_secret is a ConfigError that does not echo the secret" do
      expect_refused("client_secret must not be set when client authentication is private_key_jwt") do
        config(client_secret: "CANARY-PKJWT-SECRET")
      end
      expect { config(client_secret: "CANARY-PKJWT-SECRET") }
        .to raise_error(KeycloakSdk::ConfigError) { |e| expect(e.message).not_to include("CANARY") }
      expect(config(client_secret: "").client_authentication).to be_a(described_class)
    end

    it "private_key_jwt: Config keeps the instance" do
      auth = pkjwt
      expect(config(auth).client_authentication).to equal(auth)
    end
  end

  # T5 — 어느 문자열 형태에도 PEM · 키가 없다.
  describe "masking (private_key_jwt)" do
    let(:pem) { PrivateKeyJwtSpec.pem("rsa2048") }
    let(:body) { pem.lines[5].strip }
    let(:auth) { described_class.new(private_key_pem: pem, key_id: "kid-1") }

    it "private_key_jwt: inspect / to_s / pretty_inspect name the method but carry no key material" do
      cfg = config(auth)
      [auth.inspect, auth.to_s, auth.pretty_inspect, cfg.inspect, cfg.to_s, cfg.pretty_inspect,
       [cfg].inspect, { a: auth }.to_s].each do |text|
        expect(text).not_to include(body)
        expect(text).not_to include("PRIVATE KEY")
        expect(text).to include("private_key_jwt")
      end
      expect(auth.inspect)
        .to eq('#<KeycloakSdk::PrivateKeyJwt method=private_key_jwt algorithm="RS256" key_id="kid-1">')
      expect(cfg.inspect).to include("client_authentication=#{auth.inspect}")
    end

    it "private_key_jwt: Marshal refuses it (and a Config holding it)" do
      expect { Marshal.dump(auth) }.to raise_error(TypeError, "KeycloakSdk::PrivateKeyJwt cannot be marshalled")
      expect { Marshal.dump(config(auth)) }.to raise_error(TypeError)
    end

    it "private_key_jwt: the PEM is not kept" do
      values = auth.instance_variables.map { |v| auth.instance_variable_get(v) }
      expect(values).not_to include(pem)
      expect(values.grep(String).join).not_to include(body)
    end
  end

  # 서명이 (검사 뒤에는 일어나지 않을) 실패를 내면 키를 싣지 않는 AuthError 다.
  it "private_key_jwt: a signing failure is an AuthError with a constant message and no cause" do
    allow(JWT).to receive(:encode).and_raise(JWT::EncodeError, "CANARY-SIGN-FAILURE")
    stub_request(:post, PrivateKeyJwtSpec::TOKEN_URL).to_return(PrivateKeyJwtSpec::TOKEN_OK)
    client = KeycloakSdk::KeycloakClient.new(config)
    expect { client.auth.client_credentials_token }.to raise_error(KeycloakSdk::AuthError) { |e|
      expect(e.message).to eq("private_key_jwt client assertion could not be signed")
      expect(e.cause).to be_nil
      expect(e.full_message(highlight: false)).not_to include("CANARY-SIGN-FAILURE")
    }
    expect(a_request(:post, PrivateKeyJwtSpec::TOKEN_URL)).not_to have_been_made
  ensure
    client&.close
  end
end
