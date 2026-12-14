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

  [
    "http://keycloak_server:8080",
    "https://kc.example.com/auth",
    "http://127.0.0.1:8080",
    "HTTP://kc.example.com",
    "http://127.0.0.1:65535"
  ].each do |url|
    it "accepts absolute server_url #{url.inspect}" do
      config = described_class.new(server_url: url, realm: "demo", client_id: "app")
      expect(config.server_url).to eq(url)
    end
  end

  # 아홉 언어 공유 벡터(config-validation-gaps) — 한 표로 둔다. 거부는 ConfigError · 메시지 접두 · 입력 미포함,
  # 수락은 생성 성공 + 저장된 server_url 이 후행 슬래시를 뗀 입력이다.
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
      [:accept, "http://keycloak_server:8080"],
      [:accept, "https://kc.example.com/auth"],
      [:accept, "http://127.0.0.1:8080"],
      [:accept, "HTTP://kc.example.com"],
      [:accept, "https://kc.example.com////"],
      [:accept, "http://127.0.0.1:65535"],
      [:accept, "http://[::1]:8080"],
      [:accept, "http://user@kc.example.com"]
    ].each do |verdict, url|
      if verdict == :refuse
        it "refuses #{url.inspect} with a ConfigError that does not echo it" do
          error = config_error_for(url)
          expect(error).to be_a(KeycloakSdk::ConfigError)
          expect(error.message).to start_with("server_url must be an absolute http(s) URL: ")
          expect(error.message).not_to include(url)
        end
      else
        it "accepts #{url.inspect} and stores it without trailing slashes" do
          config = described_class.new(server_url: url, realm: "demo", client_id: "app")
          expect(config.server_url).to eq(url.sub(%r{/+\z}, ""))
        end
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

    ["%2e%2e", "a/b", "...", "myrealm"].each do |realm|
      it "accepts #{realm.inspect}" do
        expect(valid(realm: realm).realm).to eq(realm)
      end
    end
  end
end
