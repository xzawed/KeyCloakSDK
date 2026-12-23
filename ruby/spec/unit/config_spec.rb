# frozen_string_literal: true

require "spec_helper"

RSpec.describe KeycloakSdk::Config do
  def config_error_for(url)
    described_class.new(server_url: url, realm: "demo", client_id: "app")
    raise "expected ConfigError for #{url.inspect}"
  rescue KeycloakSdk::ConfigError => e
    e
  end

  def valid(**over)
    described_class.new(
      server_url: "https://kc.example.com/", realm: "demo", client_id: "app",
      client_secret: "sekret", **over
    )
  end

  it "strips a trailing slash from server_url" do
    expect(valid.server_url).to eq("https://kc.example.com")
  end

  # ⚠️ 슬래시 **여러 개**를 함께 고정한다. 구현이 정규식 `%r{/+\z}`에서 선형 트림으로 바뀌었는데,
  # 단일 슬래시만 검사하면 "하나만 지우는" 구현으로 퇴화해도 통과한다(내부 슬래시 보존도 함께).
  it "strips all trailing slashes but keeps interior ones" do
    build = lambda do |url|
      described_class.new(server_url: url, realm: "demo", client_id: "app").server_url
    end
    expect(build.call("https://kc.example.com////")).to eq("https://kc.example.com")
    expect(build.call("https://kc.example.com/auth//")).to eq("https://kc.example.com/auth")
    expect(build.call("https://kc.example.com")).to eq("https://kc.example.com")
  end

  it "defaults scopes/timeouts/clock_skew" do
    c = described_class.new(server_url: "https://k", realm: "r", client_id: "c")
    expect(c.scopes).to eq(["openid"])
    expect(c.connect_timeout).to eq(10)
    expect(c.read_timeout).to eq(10)
    expect(c.clock_skew).to eq(30)
    expect(c.jwks_min_refetch).to eq(30.0)
    expect(c.client_secret).to be_nil
  end

  it "keeps a configured jwks_min_refetch and rejects a negative one" do
    expect(valid(jwks_min_refetch: 60).jwks_min_refetch).to eq(60)
    expect { valid(jwks_min_refetch: -1) }.to raise_error(KeycloakSdk::ConfigError)
  end

  it "defaults expected_audience to nil (= client_id) and keeps a configured one" do
    expect(valid.expected_audience).to be_nil
    expect(valid(expected_audience: "my-api").expected_audience).to eq("my-api")
  end

  it "is frozen and immutable" do
    expect(valid).to be_frozen
  end

  it "masks client_secret in inspect and to_s" do
    s = valid.inspect
    expect(s).to include("***")
    expect(s).not_to include("sekret")
    expect(valid.to_s).not_to include("sekret")
  end

  %i[server_url realm client_id].each do |field|
    it "raises ConfigError when #{field} is missing" do
      expect { valid(field => nil) }.to raise_error(KeycloakSdk::ConfigError)
    end

    it "raises ConfigError when #{field} is blank" do
      expect { valid(field => "  ") }.to raise_error(KeycloakSdk::ConfigError)
    end
  end

  it "rejects a non-positive timeout" do
    expect { valid(connect_timeout: 0) }.to raise_error(KeycloakSdk::ConfigError)
  end

  it "defaults signature_algorithms to RS256" do
    c = described_class.new(server_url: "https://k", realm: "r", client_id: "c")
    expect(c.signature_algorithms).to eq(["RS256"])
  end

  it "keeps configured signature_algorithms" do
    c = described_class.new(server_url: "https://k", realm: "r", client_id: "c",
                            signature_algorithms: %w[ES256 RS256])
    expect(c.signature_algorithms).to eq(%w[ES256 RS256])
  end

  it "rejects empty signature_algorithms" do
    expect { valid(signature_algorithms: []) }.to raise_error(KeycloakSdk::ConfigError)
  end

  # 설정의 서명 알고리즘은 검증기가 공개 JWK 로 실제로 검증하는 것만 받는다 — 전에는 무엇이든 받아 생성은 성공하고 모든
  # 토큰이 검증에서 거부됐다(오타 `RS265` · `EdDSA` — ruby-jwt 3.4 에는 EdDSA 도 OKP JWK 도 없다). `none` 과 HS 는 받지
  # 않는다 — 검증 키는 JWKS(공개 문서)뿐이다(대소문자를 바꿔도: `hs256`). 판정은 빈 목록 다음, 목록 순서대로 처음 걸린
  # 이름이고 문구는 준 그대로의 이름이다. ASCII 대소문자만 다른 이름은 받는다(아래) — ruby-jwt 가 대소문자 없이 견줘
  # `rs256` 이 오늘 통과하므로(실측) 그 설정을 깨지 않는다.
  ["none", "HS256", "HS384", "HS512", "hs256", "RS265", "EdDSA", "Ed25519", "eddsa", " RS256", "RS256 "].each do |name|
    it "unsupported signature algorithm: refuses #{name} at construction" do
      expect { valid(signature_algorithms: ["RS256", name]) }
        .to raise_error(KeycloakSdk::ConfigError, "unsupported signature algorithm: #{name}")
    end
  end

  it "unsupported signature algorithm: names the first one in list order" do
    expect { valid(signature_algorithms: %w[RS256 none HS256]) }
      .to raise_error(KeycloakSdk::ConfigError, "unsupported signature algorithm: none")
  end

  it "unsupported signature algorithm: a nil element is refused, not skipped" do
    expect { valid(signature_algorithms: ["RS256", nil]) }
      .to raise_error(KeycloakSdk::ConfigError, "unsupported signature algorithm: ")
  end

  it "unsupported signature algorithm: an empty list keeps its own message" do
    expect { valid(signature_algorithms: []) }
      .to raise_error(KeycloakSdk::ConfigError, "signature_algorithms must be non-empty")
  end

  it "unsupported signature algorithm: a Symbol is judged by its name and stored as the canonical String" do
    expect(valid(signature_algorithms: %i[RS256 ES256]).signature_algorithms).to eq(%w[RS256 ES256])
    expect(valid(signature_algorithms: %i[rs256 Es384]).signature_algorithms).to eq(%w[RS256 ES384])
    expect { valid(signature_algorithms: %i[RS256 HS256]) }
      .to raise_error(KeycloakSdk::ConfigError, "unsupported signature algorithm: HS256")
  end

  # 오늘 동작하는 설정을 깨지 않는다 — ASCII 대소문자만 다른 이름은 받아 정규 철자로 둔다(`rs256` → `RS256`).
  it "unsupported signature algorithm check accepts an ASCII case variant and stores the canonical spelling" do
    expect(valid(signature_algorithms: %w[rs256 Es256 ps512 es256k]).signature_algorithms)
      .to eq(%w[RS256 ES256 PS512 ES256K])
    expect(valid(signature_algorithms: %w[rs256]).signature_algorithms).to be_frozen
  end

  # ASCII 밖의 대소문자 접기는 하지 않는다 — 전각 `ＲＳ256` 은 RS256 이 아니다.
  it "unsupported signature algorithm: no case folding beyond ASCII" do
    expect { valid(signature_algorithms: ["ＲＳ256"]) }
      .to raise_error(KeycloakSdk::ConfigError, "unsupported signature algorithm: ＲＳ256")
  end

  # 받는 것 — 검증기가 실제로 검증하는 전부(jwt_validator_spec 의 같은 이름 예제가 각 알고리즘으로 서명한 토큰을 통과시킨다).
  it "unsupported signature algorithm check accepts every algorithm the validator verifies" do
    supported = %w[RS256 RS384 RS512 PS256 PS384 PS512 ES256 ES384 ES512 ES256K]
    expect(valid(signature_algorithms: supported).signature_algorithms).to eq(supported)
    supported.each { |alg| expect(valid(signature_algorithms: [alg]).signature_algorithms).to eq([alg]) }
  end

  # 상대·비-http·파싱 불가·범위 밖 포트는 요청 시점의 RuntimeError "No Host Info" /
  # URI::InvalidURIError가 아니라 생성 시 ConfigError. 메시지는 입력을 되울리지 않는다.
  # "http://" 는 host가 빈 URI::HTTP라 "missing host" 분기를 탄다(스펙의 네 사유 중 하나).
  {
    "kc.example.com" => "scheme must be http or https",
    "http://kc example.com" => "unparseable",
    "ftp://kc.example.com" => "scheme must be http or https",
    "http://127.0.0.1:65536" => "port out of range",
    "http://" => "missing host"
  }.each do |url, reason|
    it "rejects server_url #{url.inspect} without echoing it" do
      error = config_error_for(url)
      expect(error).to be_a(KeycloakSdk::ConfigError)
      expect(error.message).to start_with("server_url must be an absolute http(s) URL: ")
      expect(error.message).to end_with(reason)
      expect(error.message).not_to include(url)
    end
  end

  {
    "http://keycloak_server:8080" => "http://keycloak_server:8080",
    "https://kc.example.com/auth" => "https://kc.example.com/auth",
    "http://127.0.0.1:8080" => "http://127.0.0.1:8080",
    "HTTP://kc.example.com" => "http://kc.example.com",
    "http://127.0.0.1:65535" => "http://127.0.0.1:65535"
  }.each do |url, canonical|
    it "accepts absolute server_url #{url.inspect}" do
      config = described_class.new(server_url: url, realm: "demo", client_id: "app")
      expect(config.server_url).to eq(canonical)
    end
  end

  # 아홉 언어 공유 벡터(config-validation-gaps) — 한 표로 둔다. 거부는 ConfigError · 메시지 접두 · 입력 미포함,
  # 수락은 생성 성공 + 저장된 server_url 이 후행 슬래시를 뗀 정규형(스킴 소문자)이다.
  describe "config server url vectors" do
    [
      [:refuse, "kc.example.com"],
      [:refuse, "kc.example:8080"],
      [:refuse, "http://kc example.com"],
      [:refuse, "ftp://kc.example.com"],
      [:refuse, "http:foo"],
      [:refuse, "/relative"],
      [:refuse, "http://"],
      [:refuse, "http://[::1"],
      [:refuse, "http://127.0.0.1:65536"],
      [:refuse, "http://:8080"],
      [:refuse, " http://kc.example.com"],
      [:refuse, "http://kc.example.com "],
      [:refuse, "http://kc.exa\tmple.com"],
      [:refuse, "http://kc.example.com/?x=1"],
      [:refuse, "http://kc.example.com#f"],
      [:refuse, "http://kc.example.com:0"],
      [:refuse, "http://user@kc.example.com"],
      [:refuse, "http://user:pw@kc.example.com:8080"],
      [:refuse, "http://@kc.example.com"],
      [:refuse, "http://kc.example.com:"],
      [:refuse, "http://[::1]:"],
      [:accept, "http://keycloak_server:8080"],
      [:accept, "https://kc.example.com/auth"],
      [:accept, "http://127.0.0.1:8080"],
      [:accept, "HTTP://kc.example.com", "http://kc.example.com"],
      [:accept, "https://kc.example.com////"],
      [:accept, "http://127.0.0.1:65535"],
      [:accept, "http://[::1]:8080"]
    ].each do |verdict, url, canonical|
      if verdict == :refuse
        it "refuses #{url.inspect} with a ConfigError that does not echo it" do
          error = config_error_for(url)
          expect(error).to be_a(KeycloakSdk::ConfigError)
          expect(error.message).to start_with("server_url must be an absolute http(s) URL: ")
          expect(error.message).not_to include(url)
        end
      else
        it "accepts #{url.inspect} and stores its canonical form without trailing slashes" do
          config = described_class.new(server_url: url, realm: "demo", client_id: "app")
          expect(config.server_url).to eq((canonical || url).sub(%r{/+\z}, ""))
        end
      end
    end
  end

  # Keycloak 26.6 의 iss 는 스킴을 소문자로 · 기본 포트 없이 · 앞 0 없이 쓰고 host 대소문자는 지킨다(실측) —
  # 설정이 정규형을 내놓고 issuer · OIDC 엔드포인트 · admin 기반 URL 이 전부 그것에서 나온다. realm `r` 의 issuer.
  describe "config server url canonical" do
    {
      "HTTP://kc.example.com" => "http://kc.example.com/realms/r",
      "Https://KC.example.com:443/auth/" => "https://KC.example.com/auth/realms/r",
      "http://kc.example.com:80" => "http://kc.example.com/realms/r",
      "https://kc.example.com:443" => "https://kc.example.com/realms/r",
      "http://kc.example.com:443" => "http://kc.example.com:443/realms/r",
      "https://kc.example.com:80" => "https://kc.example.com:80/realms/r",
      "http://kc.example.com:080" => "http://kc.example.com/realms/r",
      "http://kc.example.com:08080" => "http://kc.example.com:8080/realms/r",
      "http://KC.Example.COM:8080" => "http://KC.Example.COM:8080/realms/r",
      "http://[::1]:80" => "http://[::1]/realms/r",
      "http://[::1]:8080/" => "http://[::1]:8080/realms/r",
      "HTTP://kc.example.com:80/auth" => "http://kc.example.com/auth/realms/r",
      "http://kc.example.com:8080/Auth" => "http://kc.example.com:8080/Auth/realms/r"
    }.each do |url, issuer|
      it "derives issuer #{issuer.inspect} from #{url.inspect}" do
        endpoints = KeycloakSdk::OidcEndpoints.from_config(
          described_class.new(server_url: url, realm: "r", client_id: "app")
        )
        expect(endpoints.issuer).to eq(issuer)
        expect(endpoints.token).to eq("#{issuer}/protocol/openid-connect/token")
        expect(endpoints.jwks).to eq("#{issuer}/protocol/openid-connect/certs")
      end
    end

    it "derives the token endpoint, the admin base URL and the admin grant URL from the canonical form" do
      config = described_class.new(server_url: "Https://KC.example.com:443/auth/", realm: "r", client_id: "app",
                                   client_secret: "s")
      expect(config.server_url).to eq("https://KC.example.com/auth")
      expect(KeycloakSdk::OidcEndpoints.from_config(config).token)
        .to eq("https://KC.example.com/auth/realms/r/protocol/openid-connect/token")
      client = KeycloakSdk::KeycloakClient.new(config)
      expect(client.admin.raw.url_prefix.to_s).to eq("https://KC.example.com/auth/")
      grant = stub_request(:post, "https://KC.example.com/auth/realms/r/protocol/openid-connect/token")
              .to_return(status: 200, headers: { "Content-Type" => "application/json" },
                         body: { access_token: "at", token_type: "Bearer", expires_in: 300 }.to_json)
      users = stub_request(:get, "https://KC.example.com/auth/admin/realms/r/users")
              .to_return(status: 200, headers: { "Content-Type" => "application/json" }, body: "[]")
      expect(client.admin.users.list).to eq([])
      expect(grant).to have_been_requested.once
      expect(users).to have_been_requested.once
    ensure
      client&.close
    end

    ["http://user@kc.example.com", "http://user:pw@kc.example.com:8080", "http://@kc.example.com"].each do |url|
      it "refuses userinfo in #{url.inspect} without echoing any of it" do
        message = config_error_for(url).message
        expect(message).to eq("server_url must be an absolute http(s) URL: userinfo not allowed")
        # 정해진 사유 낱말 `userinfo` 가 `user` 를 품으므로 그것을 뺀 나머지에서 입력 조각을 찾는다.
        rest = message.sub("userinfo", "")
        expect(rest).not_to include("user")
        expect(rest).not_to include("pw")
      end
    end

    ["http://kc.example.com:", "http://[::1]:"].each do |url|
      it "refuses the empty port in #{url.inspect} exactly like port 0" do
        expect(config_error_for(url).message).to eq(config_error_for("http://kc.example.com:0").message)
        expect(config_error_for(url).message).to eq("server_url must be an absolute http(s) URL: port out of range")
      end
    end
  end

  # realm 은 경로 조각이다 — 정확히 "." · ".." 는 그대로 경로에 실려 나갔다(실측: realm ".." 의 client_credentials 가
  # `POST /realms/../protocol/openid-connect/token`). 생김새만 닮은 값은 그대로 받는다.
  describe "config realm dot segment" do
    [".", ".."].each do |realm|
      it "refuses #{realm.inspect} at construction" do
        expect { valid(realm: realm) }
          .to raise_error(KeycloakSdk::ConfigError) { |e| expect(e.message).to eq('realm cannot be "." or ".."') }
      end
    end

    # Keycloak 에 있을 수 없는 이름이다 — 전에는 바이트 그대로 `%FF` 로 나갔다.
    ["\xFF", "a\xC3", "\xFF".b].each do |realm|
      it "refuses #{realm.inspect}, which is not valid UTF-8" do
        expect { valid(realm: realm) }
          .to raise_error(KeycloakSdk::ConfigError) { |e| expect(e.message).to eq("realm has no valid UTF-8 encoding") }
      end
    end

    ["%2e%2e", "a/b", "...", "myrealm", "\u00E9\u{1F600}", "\u00E9".b].each do |realm|
      it "accepts #{realm.inspect}" do
        expect(valid(realm: realm).realm).to eq(realm)
      end
    end
  end
end
