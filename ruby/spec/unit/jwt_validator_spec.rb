# frozen_string_literal: true

require "spec_helper"
require "jwt"
require "openssl"

# rubocop:disable-next RSpec/MultipleMemoizedHelpers -- fixture-heavy hardening spec (RSA key/kid/config/http/store)
RSpec.describe KeycloakSdk::JwtValidator do
  subject(:validator) { described_class.from_config(config: config, jwks_store: jwks_store) }

  let(:rsa) { OpenSSL::PKey::RSA.generate(2048) }
  let(:kid) { "test-key-1" }
  let(:issuer) { "https://kc.example.com/realms/demo" }
  let(:audience) { "app" }
  let(:jwks_url) { "https://kc.example.com/realms/demo/protocol/openid-connect/certs" }
  let(:config) do
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo",
                            client_id: audience, clock_skew: 30)
  end
  let(:http) { KeycloakSdk::Http.build(config) { |f| f.response :json } }
  let(:jwks_store) { KeycloakSdk::JwksStore.new(jwks_url: jwks_url, http: http) }

  def jwk_hash
    JWT::JWK.new(rsa, kid: kid).export # public JWK
  end

  def stub_jwks
    stub_request(:get, jwks_url).to_return(status: 200, body: { keys: [jwk_hash] }.to_json,
                                           headers: { "Content-Type" => "application/json" })
  end

  def sign(claims, key: rsa, alg: "RS256", header: { kid: kid })
    JWT.encode(claims, key, alg, header)
  end

  # Keycloak 의 접근 토큰 모양 — typ "Bearer"(접근 토큰 경로는 Bearer · DPoP 만 받는다). typ 이 없는 토큰은
  # `.except("typ")` 로 만든다.
  def base_claims(**over)
    now = Time.now.to_i
    { "sub" => "user-1", "iss" => issuer, "aud" => audience, "exp" => now + 300,
      "iat" => now, "typ" => "Bearer" }.merge(over.transform_keys(&:to_s))
  end

  def b64url(str)
    [str].pack("m0").tr("+/", "-_").delete("=")
  end

  before { stub_jwks }

  it "accepts a valid RS256 token and maps claims" do
    vt = validator.validate(sign(base_claims))
    expect(vt).to be_a(KeycloakSdk::ValidatedToken)
    expect(vt.subject).to eq("user-1")
    expect(vt.issuer).to eq(issuer)
    expect(vt.audience).to include(audience)
  end

  # 검증마다 JWK 를 다시 읽지 않는다(등록부 audit-1218-reparse) — 첫 검증이 키셋을 한 번 읽고, 같은 집합이면 다음
  # 검증들은 읽지 않는다. 재는 자리는 원소마다 키 객체를 만드는 `JWT::JWK::RSA.new` 다(키 재료는 그 객체가 저장한다).
  it "keeps the JWK parsed once per key set, not on every validation" do
    validator.validate(sign(base_claims))
    allow(JWT::JWK::RSA).to receive(:new).and_call_original
    3.times { expect(validator.validate(sign(base_claims)).subject).to eq("user-1") }

    expect(JWT::JWK::RSA).not_to have_received(:new)
  end

  # sub 없는 토큰도 통과하고 subject 는 nil 이다 — 부재 표현은 언어마다 갈린다(java · kotlin · python · ruby 는
  # null/None/nil, 나머지 다섯은 ""). 통일은 공개 표면 변경이라 cross-language-surface-divergence 가 소유한다.
  it "accepts a sub absent token with a nil subject" do
    vt = validator.validate(sign(base_claims.except("sub")))
    expect(vt.claims).not_to have_key("sub")
    expect(vt.subject).to be_nil
  end

  it "accepts an array aud containing our client_id" do
    vt = validator.validate(sign(base_claims("aud" => ["other-svc", audience])))
    expect(vt.audience).to include(audience)
  end

  it "rejects alg:none" do
    tok = JWT.encode(base_claims, nil, "none")
    expect { validator.validate(tok) }.to raise_error(KeycloakSdk::TokenValidationError)
  end

  # Config 가 받는 서명 알고리즘 전부(unsupported signature algorithm 판정의 허용 쪽)는 이 검증기가 공개 JWK 로 실제로
  # 검증한다 — 각 알고리즘으로 서명한 토큰이 그 하나만 허용한 설정에서 통과한다. 목록이 넓어져 검증하지 못하는 이름이
  # 들어오면 여기가 빨개진다.
  {
    "RS256" => -> { OpenSSL::PKey::RSA.generate(2048) }, "RS384" => -> { OpenSSL::PKey::RSA.generate(2048) },
    "RS512" => -> { OpenSSL::PKey::RSA.generate(2048) }, "PS256" => -> { OpenSSL::PKey::RSA.generate(2048) },
    "PS384" => -> { OpenSSL::PKey::RSA.generate(2048) }, "PS512" => -> { OpenSSL::PKey::RSA.generate(2048) },
    "ES256" => -> { OpenSSL::PKey::EC.generate("prime256v1") },
    "ES384" => -> { OpenSSL::PKey::EC.generate("secp384r1") },
    "ES512" => -> { OpenSSL::PKey::EC.generate("secp521r1") },
    "ES256K" => -> { OpenSSL::PKey::EC.generate("secp256k1") }
  }.each do |alg, make_key|
    it "unsupported signature algorithm set: #{alg} is accepted by Config and verifies a #{alg} token" do
      key = make_key.call
      stub_request(:get, jwks_url).to_return(status: 200, body: { keys: [JWT::JWK.new(key, kid: kid).export] }.to_json,
                                             headers: { "Content-Type" => "application/json" })
      only = KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: audience,
                                     signature_algorithms: [alg])
      expect(described_class.from_config(config: only, jwks_store: jwks_store)
               .validate(sign(base_claims, key: key, alg: alg)).subject).to eq("user-1")
    end
  end

  # 오늘 동작하는 설정은 그대로 동작한다 — 소문자 `rs256` 을 둔 Config 는 정규 철자로 두고, RS256 토큰이 끝까지 통과한다.
  it "unsupported signature algorithm check keeps a lowercase rs256 config validating an RS256 token" do
    stub_jwks
    lower = KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: audience,
                                    signature_algorithms: ["rs256"])
    expect(lower.signature_algorithms).to eq(["RS256"])
    expect(described_class.from_config(config: lower, jwks_store: jwks_store).validate(sign(base_claims)).subject)
      .to eq("user-1")
  end

  it "unsupported signature algorithm set: the Config set is exactly the measured one" do
    expect(KeycloakSdk.const_get(:SIGNATURE_ALGORITHMS))
      .to eq(%w[RS256 RS384 RS512 PS256 PS384 PS512 ES256 ES384 ES512 ES256K])
  end

  it "rejects alg-confusion (HS256 with public modulus as secret is impossible)" do
    tok = JWT.encode(base_claims, "secret", "HS256", { kid: kid })
    expect { validator.validate(tok) }.to raise_error(KeycloakSdk::TokenValidationError)
  end

  it "rejects a wrong issuer" do
    expect { validator.validate(sign(base_claims("iss" => "https://evil.example"))) }
      .to raise_error(KeycloakSdk::TokenValidationError)
  end

  it "rejects an aud that lacks our client_id" do
    expect { validator.validate(sign(base_claims("aud" => "someone-else"))) }
      .to raise_error(KeycloakSdk::TokenValidationError)
  end

  describe "expected_audience (stock realms do not put client_id in a client-credentials aud)" do
    let(:api_audience) { "my-api" } # resource aud, distinct from client_id

    context "when unset" do
      it "keeps client_id as the expected aud" do
        expect(validator.validate(sign(base_claims)).audience).to include(audience)
        expect { validator.validate(sign(base_claims("aud" => api_audience))) }
          .to raise_error(KeycloakSdk::TokenValidationError)
      end
    end

    context "when set" do
      let(:config) do
        KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo",
                                client_id: audience, clock_skew: 30, expected_audience: api_audience)
      end

      it "expects that value instead of client_id" do
        expect(validator.validate(sign(base_claims("aud" => [api_audience, "account"]))).audience)
          .to include(api_audience)
        expect { validator.validate(sign(base_claims)) } # aud carries client_id only
          .to raise_error(KeycloakSdk::TokenValidationError)
      end

      # 호출별 audience 는 재정의를 그 호출에서만 바꾼다(접근 토큰 검증 그대로 — id_token 은 `validate_id_token` 이다).
      it "checks a per-call audience instead of the override" do
        expect(validator.validate(sign(base_claims), audience: audience).audience).to eq([audience])
        expect { validator.validate(sign(base_claims("aud" => api_audience)), audience: audience) }
          .to raise_error(KeycloakSdk::TokenValidationError, /audience/i)
      end

      it "shares one key cache between the default and a per-call audience" do
        validator.validate(sign(base_claims("aud" => api_audience)))
        validator.validate(sign(base_claims), audience: audience)
        expect(a_request(:get, jwks_url)).to have_been_made.once
      end
    end

    # 정확히 "" 는 미지정과 같다 — go · python 과 같이 client_id 를 기대한다(전에는 "" 가 truthy 라 aud 로 넘어가
    # 생성자의 빈 audience 가드에 걸렸다). 공백만인 값은 리터럴 그대로라 그 가드가 계속 막는다(대조군 — 바뀌지 않는다).
    context "when expected audience empty" do
      let(:config) do
        KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo",
                                client_id: audience, clock_skew: 30, expected_audience: "")
      end

      it "expected audience empty: expects client_id as if unset" do
        expect(validator.validate(sign(base_claims)).audience).to include(audience)
        expect { validator.validate(sign(base_claims("aud" => api_audience))) }
          .to raise_error(KeycloakSdk::TokenValidationError)
      end
    end

    context "when expected audience empty control is whitespace only" do
      let(:config) do
        KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo",
                                client_id: audience, clock_skew: 30, expected_audience: " ")
      end

      it "expected audience empty control: keeps \" \" literal, so the blank-audience guard still refuses it" do
        expect { validator }.to raise_error(KeycloakSdk::ConfigError, "audience is required")
      end
    end
  end

  # ⚠️ ruby-jwt 는 `aud: nil` 이면 aud 검사를 **통째로 건너뛴다**(3.3.0 실측: 다른 aud 를 통과시킨다).
  # 생성자와 같은 fail-closed 가드가 호출별 audience 에도 있어야 한다.
  describe "per-call audience guard" do
    [nil, "", "  "].each do |blank|
      it "raises ConfigError for audience: #{blank.inspect} before any JWKS request" do
        token = sign(base_claims("aud" => "someone-else"))
        expect { validator.validate(token, audience: blank) }.to raise_error(KeycloakSdk::ConfigError, /audience/)
        expect(a_request(:get, jwks_url)).not_to have_been_made
      end
    end
  end

  # 토큰 종류 — 접근 토큰 경로(`validate`)만. Keycloak 은 토큰의 종류를 페이로드 `typ` 클레임에 적는다
  # (org.keycloak.util.TokenUtil): 접근 토큰은 Bearer · DPoP, id_token 은 ID, 그 밖에 Refresh · Offline · Logout(백채널
  # 로그아웃 토큰) · Serialized-ID. Keycloak 자신의 리소스 쪽 검사(TokenVerifier.TokenTypeCheck 의 equalsIgnoreCase ·
  # DPoPUtil.withDPoPVerifier)처럼 **허용 목록**이다 — typ 이 ASCII 대소문자를 무시하고 Bearer 나 DPoP 와 같은 String 일
  # 때만 받는다(클라이언트 옵션 「use lower-case bearer type」 이면 "bearer"). 부재 · String 이 아닌 값 · 그 밖의 문자열은
  # 거부다 — typ 이 없는 realm 서명 JWT(JARM 인가 응답, aud = client_id)가 접근 토큰으로 받아들여졌다. 정확히 다섯 종류면
  # 지금의 문구(그 값을 말한다), 나머지는 상수 문구(토큰이 고른 typ 을 싣지 않는다).
  describe "token type (access tokens only)" do
    let(:not_access) { "JWT validation failed: not an access token (typ is not Bearer or DPoP)" }

    %w[Bearer bearer BEARER DPoP dpop DPOP dPoP].each do |typ|
      it "accepts typ #{typ.inspect} (ASCII case ignored)" do
        expect(validator.validate(sign(base_claims("typ" => typ))).claims["typ"]).to eq(typ)
      end
    end

    %w[ID Refresh Offline Logout Serialized-ID].each do |typ|
      it "refuses a token typed #{typ} with today's message" do
        want = "JWT validation failed: not an access token (typ \"#{typ}\")"
        expect { validator.validate(sign(base_claims("typ" => typ))) }
          .to raise_error(KeycloakSdk::TokenValidationError, want) { |e| expect(e.cause).to be_nil }
      end
    end

    it "refuses it under a per-call audience too" do
      expect { validator.validate(sign(base_claims("typ" => "ID")), audience: audience) }
        .to raise_error(KeycloakSdk::TokenValidationError, 'JWT validation failed: not an access token (typ "ID")')
    end

    it "refuses a token without typ with the constant message" do
      claims = base_claims.except("typ")
      expect(claims).not_to have_key("typ")
      expect { validator.validate(sign(claims)) }
        .to raise_error(KeycloakSdk::TokenValidationError, not_access) { |e| expect(e.cause).to be_nil }
    end

    # 허용 목록 밖은 전부 상수 문구다 — 다섯 종류와 대소문자 · 공백만 다른 값도(정확히 같을 때만 지금의 문구다), 문자열이
    # 아닌 값("Bearer" 를 담고 있어도).
    ["at+jwt", "id", "ID ", "Bearer ", " bearer", "BearerX", "", "CANARY-TYP-7c2e", 42, true, nil, ["Bearer"],
     { "typ" => "Bearer" }].each do |typ|
      it "refuses typ #{typ.inspect} with the constant message" do
        expect { validator.validate(sign(base_claims("typ" => typ))) }
          .to raise_error(KeycloakSdk::TokenValidationError, not_access)
      end
    end

    # JARM 인가 응답(Keycloak AuthorizationResponseToken — OIDCRedirectUriBuilder)의 모양: typ 이 없고 iss = realm ·
    # aud = client_id · exp 와 code · state 를 싣고 realm 키로 서명된다. 기본 설정의 aud 검사를 지난다 — 종류가 가른다.
    it "refuses a JARM authorization response (no typ · code · state · aud the client_id)" do
      jarm = base_claims("code" => "c0de-from-the-browser-url", "state" => "st-1").except("typ", "sub")
      expect { validator.validate(sign(jarm)) }.to raise_error(KeycloakSdk::TokenValidationError, not_access)
    end

    # 접근 토큰의 azp 는 그것을 요청한 클라이언트다 — 리소스 서버가 받는 토큰은 다른 클라이언트를 담는다.
    it "does not check azp" do
      several = [audience, "account"]
      vt = validator.validate(sign(base_claims("aud" => several, "azp" => "frontend")))
      expect(vt.claims["azp"]).to eq("frontend")
      expect(validator.validate(sign(base_claims("aud" => several))).audience).to eq(several)
    end
  end

  # id_token 경로(`validate_id_token` — 코드 교환과 공개 `AuthClient#validate_id_token` 이 쓴다). 다른 검사를 모두 지난 뒤
  # 종류(typ 이 정확히 "ID" — 허용 목록, 아래 묶음)를, 그다음 권한 부여 당사자를 본다(OIDC Core §3.1.3.7 4–5 단계): aud 가
  # 여럿이면 azp 가 있어야 하고, azp 가 있으면 client_id 여야 한다. `audience` 는 "app" 이다 — 아래 표는 `let` 밖이라 그
  # 값을 그대로 적는다.
  describe "#validate_id_token" do
    # Keycloak 의 id_token 모양 — typ "ID" 를 싣는다(종류 규칙이 azp · aud 판정을 가로채지 않게).
    def id_claims(**over)
      base_claims("typ" => "ID", **over)
    end

    it "accepts a token typed ID (control: the access path refuses the same token)" do
      token = sign(base_claims("typ" => "ID", "azp" => audience))
      expect(validator.validate_id_token(token, client_id: audience).claims["typ"]).to eq("ID")
      expect { validator.validate(token) }
        .to raise_error(KeycloakSdk::TokenValidationError, 'JWT validation failed: not an access token (typ "ID")')
    end

    {
      "one audience, no azp" => { "aud" => "app" },
      "a one-element aud list, no azp" => { "aud" => ["app"] },
      "one audience, azp the client_id" => { "aud" => "app", "azp" => "app" },
      "several audiences, azp the client_id" => { "aud" => %w[app account], "azp" => "app" }
    }.each do |name, claims|
      it "accepts #{name}" do
        vt = validator.validate_id_token(sign(id_claims(**claims)), client_id: audience)
        expect(vt.audience).to include(audience)
      end
    end

    {
      "one audience, azp another client" => [{ "azp" => "someone-else" }, "azp does not match the client id"],
      "one audience, azp the client_id in another case" => [{ "azp" => "App" }, "azp does not match the client id"],
      "one audience, azp null" => [{ "azp" => nil }, "azp does not match the client id"],
      "one audience, azp a number" => [{ "azp" => 42 }, "azp does not match the client id"],
      "one audience, azp a list naming the client_id" => [{ "azp" => ["app"] }, "azp does not match the client id"],
      "several audiences, azp another client" => [{ "aud" => %w[app evil], "azp" => "evil" },
                                                  "azp does not match the client id"],
      "several audiences, no azp" => [{ "aud" => %w[app evil] }, "azp is required when aud has more than one value"]
    }.each do |name, (claims, reason)|
      it "refuses #{name}" do
        expect { validator.validate_id_token(sign(id_claims(**claims)), client_id: audience) }
          .to raise_error(KeycloakSdk::TokenValidationError, "JWT validation failed: #{reason}") { |e|
            expect(e.cause).to be_nil
          }
      end
    end

    it "holds aud to the client_id it is given, not the configured audience" do
      expect { validator.validate_id_token(sign(id_claims), client_id: "other-client") }
        .to raise_error(KeycloakSdk::TokenValidationError, /audience mismatch \(expected other-client\)/)
    end

    it "shares the key cache with validate" do
      validator.validate(sign(base_claims))
      validator.validate_id_token(sign(id_claims), client_id: audience)
      expect(a_request(:get, jwks_url)).to have_been_made.once
    end

    [nil, "", "  "].each do |blank|
      it "raises ConfigError for client_id: #{blank.inspect} before any JWKS request" do
        expect { validator.validate_id_token(sign(base_claims), client_id: blank) }
          .to raise_error(KeycloakSdk::ConfigError, /client_id/)
        expect(a_request(:get, jwks_url)).not_to have_been_made
      end
    end

    # 종류 — id_token 경로는 **허용 목록**이다: payload typ 이 정확히 "ID" 가 아니면 거부한다(Keycloak 26.6.9 는 id_token 을
    # 한 곳에서 만들고 늘 "ID" 를 싣는다). 부재 · 다른 문자열 · 문자열이 아닌 값이 전부 거부다. 문구는 상수다 — 토큰이 고른
    # typ 를 싣지 않는다. azp 는 맞춰 둔다 — 거부를 가르는 것이 종류뿐이게.
    describe "token kind (typ must be exactly \"ID\")" do
      let(:not_id_token) { 'JWT validation failed: not an id_token (typ is not "ID")' }

      it "refuses a token without typ" do
        token = sign(base_claims("azp" => audience).except("typ"))
        expect { validator.validate_id_token(token, client_id: audience) }
          .to raise_error(KeycloakSdk::TokenValidationError, not_id_token) { |e| expect(e.cause).to be_nil }
      end

      ["Bearer", "bearer", "id", "ID ", "Logout", 42, nil, ["ID"]].each do |typ|
        it "refuses typ #{typ.inspect}" do
          token = sign(base_claims("typ" => typ, "azp" => audience))
          expect { validator.validate_id_token(token, client_id: audience) }
            .to raise_error(KeycloakSdk::TokenValidationError, not_id_token)
        end
      end

      it "judges the kind before azp" do
        token = sign(base_claims("typ" => "Bearer", "aud" => %w[app evil]))
        expect { validator.validate_id_token(token, client_id: audience) }
          .to raise_error(KeycloakSdk::TokenValidationError, not_id_token)
      end

      it "judges the kind after the other checks (a foreign aud without typ is refused for its aud)" do
        token = sign(base_claims("aud" => "someone-else").except("typ"))
        expect { validator.validate_id_token(token, client_id: audience) }
          .to raise_error(KeycloakSdk::TokenValidationError, /audience mismatch \(expected app\)/)
      end
    end
  end

  it "rejects an expired token" do
    expect { validator.validate(sign(base_claims("exp" => Time.now.to_i - 100))) }
      .to raise_error(KeycloakSdk::TokenValidationError)
  end

  it "rejects a token missing exp (required_claims)" do
    claims = base_claims
    claims.delete("exp")
    expect { validator.validate(sign(claims)) }.to raise_error(KeycloakSdk::TokenValidationError)
  end

  it "rejects a not-yet-valid token (nbf in the future)" do
    expect { validator.validate(sign(base_claims("nbf" => Time.now.to_i + 300))) }
      .to raise_error(KeycloakSdk::TokenValidationError)
  end

  it "rejects a bad signature WITHOUT re-fetching JWKS (known kid)" do
    other = OpenSSL::PKey::RSA.generate(2048)
    tok = sign(base_claims, key: other) # different key, same kid
    expect { validator.validate(tok) }.to raise_error(KeycloakSdk::TokenValidationError)
    expect(a_request(:get, jwks_url)).to have_been_made.once # cold load only, no forged-sig re-fetch
  end

  it "honors clock skew (30s): 20s-expired passes, 40s-expired fails" do
    expect(validator.validate(sign(base_claims("exp" => Time.now.to_i - 20))))
      .to be_a(KeycloakSdk::ValidatedToken)
    expect { validator.validate(sign(base_claims("exp" => Time.now.to_i - 40))) }
      .to raise_error(KeycloakSdk::TokenValidationError)
  end

  # 받는 토큰의 길이 상한(inbound-token-cap) — 나누기·디코드·JWKS 적재보다 먼저 거부한다.
  describe "bounded token input" do
    let(:cap) { 256_000 } # `JWT_MAX_BYTES` 는 private_constant 다 — 공개 표면을 늘리지 않는다

    # `pad` 클레임을 덧대 길이가 [length - 8, length] 인 진짜 서명 토큰(역할이 많은 사용자의 모양).
    def padded(length)
      n = (length - sign(base_claims).bytesize) * 3 / 4
      n -= 1 while sign(base_claims("pad" => "a" * n)).bytesize > length
      sign(base_claims("pad" => "a" * n))
    end

    # T1 — 디코드가 먼저 돌면 ruby-jwt 의 디코드 오류로 나와 `exceeds` 를 말하지 않는다(순서까지 고정한다).
    it "rejects a token over the cap before decoding it" do
      over = "#{'a' * (cap - 1)}.."
      expect(over.bytesize).to eq(cap + 1)
      expect { validator.validate(over) }
        .to raise_error(KeycloakSdk::TokenValidationError, "JWT validation failed: token exceeds 256000 bytes")
    end

    # ⚠️ 요청 수는 **진짜 서명** 토큰으로 잰다 — 쓰레기는 상한이 없어도 ruby-jwt 가 헤더에서 거부해 키를 찾지
    # 않으므로 「JWKS 요청 0」이 저절로 참이다. 이 토큰은 상한이 없으면 디코드되고 키를 찾고 통과한다.
    it "rejects a signed token over the cap without a JWKS request (control: a normal one fetches)" do
      over = padded(cap + 9)
      expect(over.bytesize).to be > cap
      expect { validator.validate(over) }
        .to raise_error(KeycloakSdk::TokenValidationError, "JWT validation failed: token exceeds 256000 bytes")
      expect(a_request(:get, jwks_url)).not_to have_been_made

      validator.validate(sign(base_claims)) # 같은 콜드 저장소 — 계수기가 그 적재를 본다
      expect(a_request(:get, jwks_url)).to have_been_made.once
    end

    # T2 — 상한 길이의 쓰레기는 상한이 아니라 디코더가 거부한다(`>` 이지 `>=` 가 아니다).
    it "leaves a token at the cap to the decoder" do
      at_cap = "#{'a' * (cap - 2)}.."
      expect(at_cap.bytesize).to eq(cap)
      expect { validator.validate(at_cap) }
        .to raise_error(KeycloakSdk::TokenValidationError) { |e| expect(e.message).not_to include("exceeds") }
    end

    # T3 — 상한은 정상 토큰을 거부하지 않는다.
    { "the longest bearer Keycloak 26.6 accepts by default" => 65_459, "the cap" => 256_000 }.each do |name, length|
      it "still validates a signed token padded to #{name}" do
        token = padded(length)
        expect(token.bytesize).to be_between(length - 8, length)
        expect(validator.validate(token).subject).to eq("user-1")
      end
    end

    it "leaves a value that is not a String to ruby-jwt (an SDK error, not NoMethodError)" do
      expect { validator.validate(nil) }.to raise_error(KeycloakSdk::TokenValidationError, /Nil JSON web token/)
    end
  end

  # ⚠️ **못 읽는 원소 하나가 키셋 전체를 버리면 안 된다**(RFC 7517 §5). ruby-jwt 의 `JWT::JWK::Set` 은 모르는 kty 만
  # 건너뛰고, `n` 이 빠진 RSA · kty 없는 원소 · 숫자/null/배열 원소 하나로 키셋 전체를 `JWT::JWKError` 로 거부해 같은 키셋의
  # 정상 키로 서명한 토큰까지 거부됐다(등록부 jwks-unsupported-key-rejects-set). 못 읽는 원소를 **앞**에 둔다.
  describe "JWKS 의 못 읽는 원소" do
    {
      "n 이 빠진 RSA" => { "kty" => "RSA", "kid" => "missingn", "e" => "AQAB" },
      "kty 없는 원소" => { "kid" => "nokty" },
      "숫자 원소" => 1,
      "null 원소" => nil,
      "배열 원소" => [],
      # ⚠️ 아래 둘은 `JWT::JWKError` 가 아닌 예외다(`NoMethodError` · `OpenSSL::PKey::EC::Point::Error`) — 잡는 범위를
      # 좁히면 키셋 전체가 다시 실패한다.
      "n 이 숫자인 RSA(kid 없음)" => { "kty" => "RSA", "n" => 123, "e" => "AQAB" },
      "곡선 위에 없는 EC 점" => { "kty" => "EC", "crv" => "P-256", "kid" => "ec", "x" => "AAAA", "y" => "AAAA" }
    }.each do |name, bad|
      it "#{name} 은 건너뛰고 정상 키로 서명한 토큰이 통과한다" do
        stub_request(:get, jwks_url).to_return(status: 200, body: { keys: [bad, jwk_hash] }.to_json,
                                               headers: { "Content-Type" => "application/json" })
        expect(validator.validate(sign(base_claims)).subject).to eq("user-1")
      end
    end

    # ⚠️ kid 가 있으면 ruby-jwt 는 키 재료를 검증 때까지 미룬다 — 같은 kid 의 기형 키가 앞에 오면 그것이 골라져 날것의
    # `NoMethodError` 가 샜다. 거를 때 재료까지 읽어야 한다(`verify_key`).
    it "같은 kid 의 기형 키가 앞에 있어도 정상 키로 서명한 토큰이 통과한다" do
      bad = { "kty" => "RSA", "kid" => kid, "n" => 123, "e" => "AQAB" }
      stub_request(:get, jwks_url).to_return(status: 200, body: { keys: [bad, jwk_hash] }.to_json,
                                             headers: { "Content-Type" => "application/json" })
      expect(validator.validate(sign(base_claims)).subject).to eq("user-1")
    end
  end

  # ⚠️ **JWKS 의 대칭(`oct`) 키는 검증 키가 아니다** — JWKS 는 공개 문서라 그 안의 대칭 키는 비밀이 아니다. HS256 을 허용한
  # 설정에서 그 키로 서명한 위조 토큰이 통과했다(등록부 jwks-oct-key-usable-with-hs · 아홉 언어 실측은 PR 본문). Keycloak 은
  # oct 를 내지 않는다. kid 없는 칸은 수정 전에도 거부됐다(ruby-jwt 는 kid 로 키를 고른다) — 아홉 언어가 같은 세 모양을 잰다.
  # Config 는 HS 를 받지 않는다(unsupported signature algorithm) — 이 겹친 방어는 핀을 그대로 두는 공개 생성자로 연다.
  describe "JWKS 의 대칭(oct) 키 — HS256 을 허용한 핀" do
    subject(:hs_validator) do
      described_class.new(issuer: issuer, audience: audience, jwks_store: jwks_store, algorithms: %w[RS256 HS256],
                          clock_skew: 30)
    end

    let(:secret) { OpenSSL::Random.random_bytes(32) }

    {
      "kid · alg" => [{ "kid" => "hk", "alg" => "HS256", "use" => "sig" }, "hk"],
      "alg 없음" => [{ "kid" => "hk" }, "hk"],
      "kid 없음" => [{ "alg" => "HS256", "use" => "sig" }, nil]
    }.each do |name, (member, oct_kid)|
      it "#{name}: 그 키로 서명한 위조 토큰은 거부되고 같은 키셋의 RSA 토큰은 통과한다" do
        oct = { "kty" => "oct", "k" => [secret].pack("m0").tr("+/", "-_").delete("=") }.merge(member)
        stub_request(:get, jwks_url).to_return(status: 200, body: { keys: [oct, jwk_hash] }.to_json,
                                               headers: { "Content-Type" => "application/json" })
        forged = JWT.encode(base_claims("sub" => "attacker"), secret, "HS256", oct_kid ? { kid: oct_kid } : {})
        expect { hs_validator.validate(forged) }.to raise_error(KeycloakSdk::TokenValidationError)
        expect(hs_validator.validate(sign(base_claims)).subject).to eq("user-1")
      end
    end

    # 고정 — HS 를 허용해도 RSA 공개키 바이트를 HMAC 비밀로 쓴 RS→HS 혼동은 거부된다. 지금은 키를 찾기 전의 HS 거부가
    # 먼저 받는다(아래 「허용된 HS — 키를 찾기 전에 거부」) — 그 뒤의 ruby-jwt 키 종류 · alg 결합은 이 경로에서 닿지 않는
    # 겹친 방어다.
    { "SPKI PEM" => :to_pem, "SPKI DER" => :to_der }.each do |name, encoding|
      it "RSA 공개키(#{name})를 HMAC 비밀로 쓴 토큰은 거부된다" do
        secret = rsa.public_key.public_send(encoding)
        # 직접 조립한다 — ruby-jwt 3.3.2 의 `JWT.encode` 는 공개키 PEM 을 HMAC 비밀로 받지 않아 위조 토큰을 만들기 전에
        # 죽었다(야간 #1249). 그것은 서명하는 쪽의 거부라 검증하는 SDK 의 거부를 대신하지 않는다. 사유까지 본다 — 손으로
        # 조립한 토큰이 깨져도 같은 예외 클래스로 통과하기 때문이다.
        input = [{ "kid" => kid, "alg" => "HS256" }, base_claims("sub" => "attacker")]
                .map { |part| b64url(part.to_json) }.join(".")
        forged = "#{input}.#{b64url(OpenSSL::HMAC.digest('SHA256', secret, input))}"
        expect { hs_validator.validate(forged) }
          .to raise_error(KeycloakSdk::TokenValidationError, /algorithm not allowed: HS256 \(a JWKS holds public keys/)
      end
    end
  end

  # ⚠️ HS(대칭) 서명은 설정이 허용해도 **키를 찾기 전에** 거부한다(등록부 hs-refusal-rests-on-libraries) — 검증 키는
  # JWKS(공개 문서)에서만 오므로 HMAC 비밀이 될 수 있는 것은 공개된 값뿐이다. kid 는 JWKS 의 RSA 키를 가리키고 저장소는
  # 콜드라 키 조회는 곧 JWKS 요청이다. ruby-jwt 의 핀은 헤더 alg 를 대소문자 없이 견주므로(`valid_alg?` 의 `casecmp`)
  # `hs256` 도 허용된 HS 다. 허용 목록 밖의 HS 는 지금의 길과 문구(ruby-jwt 의 핀)에 남는다.
  describe "허용된 HS — 키를 찾기 전에 거부" do
    # Config 는 HS 를 받지 않는다(unsupported signature algorithm) — 핀을 그대로 두는 공개 생성자로 연다.
    subject(:hs_validator) do
      described_class.new(issuer: issuer, audience: audience, jwks_store: jwks_store,
                          algorithms: %w[RS256 HS256 HS384 HS512], clock_skew: 30)
    end

    # 그 alg 로 HMAC 서명한 위조 토큰 — 헤더 alg 를 적힌 그대로 두려고 직접 조립한다(ruby-jwt 는 정규 이름으로 고친다).
    # `extra` 는 클레임에 더한다(예: 길이를 늘리는 `pad`).
    def forged_hs(alg, **extra)
      parts = [{ "alg" => alg, "typ" => "JWT", "kid" => kid }, base_claims("sub" => "attacker", **extra)]
      input = parts.map { |part| b64url(part.to_json) }.join(".")
      mac = OpenSSL::HMAC.digest(alg.upcase.sub("HS", "SHA"), OpenSSL::Random.random_bytes(64), input)
      "#{input}.#{b64url(mac)}"
    end

    %w[HS256 HS384 HS512 hs256].each do |alg|
      it "#{alg}: JWKS 를 부르지 않고 거부한다 — 같은 검증기의 RS256 토큰은 통과하고 그때 부른다", :aggregate_failures do
        want = "JWT validation failed: algorithm not allowed: #{alg} (a JWKS holds public keys only)"
        expect { hs_validator.validate(forged_hs(alg)) }
          .to raise_error(KeycloakSdk::TokenValidationError, want) { |e| expect(e.cause).to be_nil }
        expect(a_request(:get, jwks_url)).not_to have_been_made
        # 허용 목록 밖이면 ruby-jwt 의 핀이 거부한다(문구는 SDK 의 고정 문구 — token_value_echo_spec).
        expect { validator.validate(forged_hs(alg)) }
          .to raise_error(KeycloakSdk::TokenValidationError, "JWT validation failed: algorithm not allowed")
        expect(hs_validator.validate(sign(base_claims)).subject).to eq("user-1")
        expect(a_request(:get, jwks_url)).to have_been_made.once
      end
    end

    # 길이 상한이 HS 거부보다 먼저다 — 머리를 읽을 수 있는 HS256 토큰이라 HS 거부가 상한보다 앞이면 그 문구가 나온다.
    it "상한을 넘은 HS256 토큰은 HS 거부보다 먼저 상한의 문구로, JWKS 를 부르지 않고 거부한다" do
      over = forged_hs("HS256", "pad" => "x" * (256_000 * 3 / 4))
      expect(over.bytesize).to be > 256_000
      expect { hs_validator.validate(over) }
        .to raise_error(KeycloakSdk::TokenValidationError, "JWT validation failed: token exceeds 256000 bytes")
      expect(a_request(:get, jwks_url)).not_to have_been_made
    end

    # 허용 목록 원소가 Symbol 이어도 — 생성자는 받은 그대로 두고 ruby-jwt 도 그 목록을 받는다 — 문자열로 견준다. (Config 는
    # Symbol 을 정규 철자의 문자열로 두고 :HS256 은 이름으로 거부한다 — config_spec 의 unsupported signature algorithm.)
    it "허용 목록이 Symbol(%i[RS256 HS256])이어도 HS256 을 JWKS 를 부르지 않고 거부한다" do
      symbols = described_class.new(issuer: issuer, audience: audience, jwks_store: jwks_store,
                                    algorithms: %i[RS256 HS256], clock_skew: 30)
      expect { symbols.validate(forged_hs("HS256")) }
        .to raise_error(KeycloakSdk::TokenValidationError,
                        "JWT validation failed: algorithm not allowed: HS256 (a JWKS holds public keys only)")
      expect(a_request(:get, jwks_url)).not_to have_been_made
    end

    # 공개 생성자는 `algorithms:` 를 받은 그대로 둔다 — 문자열 하나도(Config 는 그것을 배열로 감싸므로 생성자로 잰다).
    it "허용 목록이 문자열 하나(\"HS256\")여도 NoMethodError 가 아니라 HS 거부다" do
      single = described_class.new(issuer: issuer, audience: audience, jwks_store: jwks_store, algorithms: "HS256")
      expect { single.validate(forged_hs("HS256")) }
        .to raise_error(KeycloakSdk::TokenValidationError,
                        "JWT validation failed: algorithm not allowed: HS256 (a JWKS holds public keys only)")
      expect(a_request(:get, jwks_url)).not_to have_been_made
    end
  end

  describe "constructor guards (defense-in-depth against silent verify_iss/verify_aud no-ops)" do
    it "raises ConfigError when issuer is nil" do
      expect do
        described_class.new(issuer: nil, audience: audience, jwks_store: jwks_store)
      end.to raise_error(KeycloakSdk::ConfigError, /issuer/)
    end

    it "raises ConfigError when audience is nil" do
      expect do
        described_class.new(issuer: issuer, audience: nil, jwks_store: jwks_store)
      end.to raise_error(KeycloakSdk::ConfigError, /audience/)
    end
  end

  describe "JWKS nil-guard (rate-limited cold-cache forced refetch)" do
    let(:double_store) { instance_double(KeycloakSdk::JwksStore) }
    let(:double_validator) do
      described_class.new(issuer: issuer, audience: audience, jwks_store: double_store)
    end

    it "raises TokenValidationError (not NoMethodError) when a forced refetch returns nil" do
      allow(double_store).to receive(:key_set).with(force: false).and_return({ "keys" => [] })
      allow(double_store).to receive(:key_set).with(force: true).and_return(nil)

      expect { double_validator.validate(sign(base_claims)) }
        .to raise_error(KeycloakSdk::TokenValidationError)
    end
  end
end
