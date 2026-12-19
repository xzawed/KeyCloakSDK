# frozen_string_literal: true

require "spec_helper"

RSpec.describe KeycloakSdk::ClientCredentialsTokenProvider do
  subject(:provider) { described_class.new(config: config, http: http) }

  let(:config) do
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo",
                            client_id: "svc", client_secret: "sekret", clock_skew: 30)
  end
  let(:http) do
    KeycloakSdk::Http.build(config) do |f|
      f.request :url_encoded
      f.response :json
    end
  end
  let(:token_url) { "https://kc.example.com/realms/demo/protocol/openid-connect/token" }

  # 클라이언트 인증은 AuthClient 와 같은 HTTP Basic 이다(본문에 client_id · client_secret 이 없다 — 등록부
  # client-credentials-implemented-twice, `client_credentials_parity_spec.rb`). 예전에는 둘을 본문에 실었다.
  it "fetches a client-credentials token and returns the access_token string" do
    stub = stub_request(:post, token_url)
           .with(body: { "grant_type" => "client_credentials", "scope" => "openid" },
                 headers: { "Authorization" => "Basic #{Base64.strict_encode64('svc:sekret')}" })
           .to_return(status: 200, body: { access_token: "AT1", expires_in: 300, token_type: "Bearer" }.to_json,
                      headers: { "Content-Type" => "application/json" })
    expect(provider.access_token).to eq("AT1")
    expect(stub).to have_been_requested.once
  end

  it "caches the token until near expiry (single network call)" do
    stub = stub_request(:post, token_url)
           .to_return(status: 200, body: { access_token: "AT1", expires_in: 300, token_type: "Bearer" }.to_json,
                      headers: { "Content-Type" => "application/json" })
    3.times { provider.access_token }
    expect(stub).to have_been_requested.once
  end

  # 캐시 계약(등록부 tokenprovider-cache-contract-untested) — 위 예제는 「다시 받는다」를 보지 않는다(만료를 안 보는 변이에도
  # 초록이었다). 앞당김(lead)은 expires_in > clock_skew 면 clock_skew, 아니면 floor(expires_in / 2) 다(등록부
  # token-cache-margin-is-clock-skew — 예전에는 늘 clock_skew 라 expires_in ≤ 30 인 토큰은 받자마자 만료였고 admin 호출마다 부여했다).
  # 시계는 `Time.now`(벽)와 인자 하나의 `CLOCK_MONOTONIC` 스텁이고, 여기서는 둘이 함께 간다 — 둘이 갈라지는 경우는
  # 아래 「monotonic cache clock」이 본다.
  describe "short-lived token cached for its lifetime less the lead" do
    let(:t0) { 1_800_000_000.0 }
    let(:clock) { [t0] }

    before do
      allow(Time).to receive(:now) { Time.at(clock[0]) }
      allow(Process).to receive(:clock_gettime).and_call_original
      allow(Process).to receive(:clock_gettime).with(Process::CLOCK_MONOTONIC) { clock[0] - t0 + 500.0 }
    end

    def at(seconds) = clock[0] = t0 + seconds

    def granting(expires_in)
      calls = 0
      stub_request(:post, token_url).to_return do
        calls += 1
        { status: 200, headers: { "Content-Type" => "application/json" },
          body: { access_token: "AT#{calls}", expires_in: expires_in, token_type: "Bearer" }.to_json }
      end
    end

    it "short-lived token cached: expires_in 20, skew 30 — two sequential calls are one grant" do
      stub = granting(20)
      expect(Array.new(2) { provider.access_token }).to eq(%w[AT1 AT1])
      expect(stub).to have_been_requested.once
    end

    it "short-lived token cached: expires_in 20, skew 30 — lead 10, so a new grant at 10 s and not before" do
      stub = granting(20)
      expect(provider.access_token).to eq("AT1")
      at(9.999)
      expect(provider.access_token).to eq("AT1")
      at(10)
      expect(provider.access_token).to eq("AT2")
      expect(stub).to have_been_requested.twice
    end

    it "short-lived token cached control: expires_in 60, skew 30 — the lead stays 30 (cached 30 s, not 60)" do
      stub = granting(60)
      expect(provider.access_token).to eq("AT1")
      at(29.999)
      expect(provider.access_token).to eq("AT1")
      at(30)
      expect(provider.access_token).to eq("AT2")
      expect(stub).to have_been_requested.twice
    end
  end

  # 캐시를 쓸지는 단조 시계로 정한다(등록부 token-cache-wall-clock) — 예전에는 벽시계(`Time.now`)라, 부여 뒤 벽시계가
  # 뒤로 뛰면(NTP · VM 재개 · 수동 변경) 수명이 다한 토큰을 계속 내주고(서버는 401), 앞으로 뛰면 일찍 다시 받았다.
  # 벽시계와 단조 시계를 따로 움직인다. 공개 `TokenSet#expires_at` 은 그대로 벽시계다.
  describe "monotonic cache clock" do
    let(:wall) { [1_800_000_000.0] }
    let(:mono) { [500.0] }

    before do
      allow(Time).to receive(:now) { Time.at(wall[0]) }
      allow(Process).to receive(:clock_gettime).and_call_original
      allow(Process).to receive(:clock_gettime).with(Process::CLOCK_MONOTONIC) { mono[0] }
    end

    def granting
      calls = 0
      stub_request(:post, token_url).to_return do
        calls += 1
        { status: 200, headers: { "Content-Type" => "application/json" },
          body: { access_token: "AT#{calls}", expires_in: 300, token_type: "Bearer" }.to_json }
      end
    end

    it "monotonic: the wall clock stepping back 1 h does not keep a token past its monotonic deadline" do
      stub = granting
      expect(provider.access_token).to eq("AT1")
      wall[0] -= 3600
      mono[0] += 271 # past expires_in 300 - lead 30
      expect(provider.access_token).to eq("AT2")
      expect(stub).to have_been_requested.twice
    end

    it "monotonic: the wall clock stepping forward 1 h does not re-grant a token still fresh on the monotonic clock" do
      stub = granting
      expect(provider.access_token).to eq("AT1")
      wall[0] += 3600
      mono[0] += 1
      expect(provider.access_token).to eq("AT1")
      expect(stub).to have_been_requested.once
    end
  end

  # 동시 호출은 한 번의 부여로 합쳐진다(single-flight — 붙은 호출은 그 부여의 결과를 받는다). 느린 IdP 앞에서 여덟 스레드가 함께 물어도 부여는
  # 1 번이다 — 잠금이 없으면 각자 받는다(뮤텍스를 뺀 변이에도 이 파일은 초록이었다).
  it "shares one grant among concurrent callers (single-flight)" do
    stub = stub_request(:post, token_url).to_return do
      sleep 0.2
      { status: 200, body: { access_token: "AT1", expires_in: 300, token_type: "Bearer" }.to_json,
        headers: { "Content-Type" => "application/json" } }
    end
    threads = Array.new(8) { Thread.new { provider.access_token } }
    expect(threads.map(&:value)).to all(eq("AT1"))
    expect(stub).to have_been_requested.once
  end

  # X-02 — 부여가 도는 동안 온 호출은 그 부여에 붙어 그 결과를 받는다: 성공이면 같은 토큰, 실패면 같은 클래스 · 메시지의
  # 오류. 수정 전에는 잠금을 쥔 채 받아, 실패한 부여 뒤 기다리던 호출이 저마다 다시 받았다(k 번째 호출이 k × D).
  describe "shared grant" do
    let(:delay) { 0.4 }
    let(:json) { { "Content-Type" => "application/json" } }

    def five_callers
      started = Process.clock_gettime(Process::CLOCK_MONOTONIC)
      threads = Array.new(5) do
        Thread.new do
          [:ok, provider.access_token]
        rescue KeycloakSdk::Error => e
          [e.class, e.message, e.oauth_error]
        end
      end
      outcomes = threads.map(&:value)
      [outcomes, Process.clock_gettime(Process::CLOCK_MONOTONIC) - started]
    end

    it "shared grant: five concurrent callers of a failing grant share its one failure within 2 x the delay",
       :aggregate_failures do
      d = delay
      stub = stub_request(:post, token_url).to_return do
        sleep d
        { status: 503, headers: json, body: { error: "temporarily_unavailable" }.to_json }
      end
      outcomes, elapsed = five_callers
      expect(outcomes).to all(eq([KeycloakSdk::AuthError, "client-credentials token request failed: HTTP 503",
                                  "temporarily_unavailable"]))
      expect(elapsed).to be < 2 * delay
      expect(stub).to have_been_requested.once
    end

    it "shared grant: five concurrent callers of a succeeding grant get one token from one grant",
       :aggregate_failures do
      d = delay
      stub = stub_request(:post, token_url).to_return do
        sleep d
        { status: 200, headers: json, body: { access_token: "AT1", expires_in: 300, token_type: "Bearer" }.to_json }
      end
      outcomes, elapsed = five_callers
      expect(outcomes).to all(eq([:ok, "AT1"]))
      expect(elapsed).to be < 2 * delay
      expect(stub).to have_been_requested.once
    end

    it "shared grant: a caller arriving after a failed grant starts a new one" do
      stub = stub_request(:post, token_url)
             .to_return({ status: 503, headers: json, body: "{}" },
                        { status: 200, headers: json,
                          body: { access_token: "AT2", expires_in: 300, token_type: "Bearer" }.to_json })
      expect { provider.access_token }.to raise_error(KeycloakSdk::AuthError)
      expect(provider.access_token).to eq("AT2")
      expect(stub).to have_been_requested.twice
    end

    # 부여하던 스레드가 결과 없이 끝나면(Thread#kill) 붙어 있던 호출은 결과를 기다리며 멈추지 않고 제 부여를 한다.
    it "shared grant: a joiner whose grant was abandoned starts its own grant" do
      gate = Queue.new
      calls = 0
      stub_request(:post, token_url).to_return do
        calls += 1
        gate.pop if calls == 1 # 첫 부여는 죽을 때까지 멈춰 있다
        body = { access_token: "AT#{calls}", expires_in: 300, token_type: "Bearer" }.to_json
        { status: 200, headers: json, body: body }
      end
      leader = Thread.new { provider.access_token }
      Thread.pass until calls == 1
      joiner = Thread.new { provider.access_token }
      Thread.pass until joiner.status == "sleep"
      leader.kill.join
      expect(joiner.value).to eq("AT2")
    end
  end

  # 실패를 캐시하지 않는다 — 실패한 부여 뒤의 호출은 다시 묻는다(Grok 레그).
  it "does not cache a failed grant — the next call asks again" do
    stub = stub_request(:post, token_url)
           .to_return({ status: 500, body: "down" },
                      { status: 200, body: { access_token: "AT2", expires_in: 300, token_type: "Bearer" }.to_json,
                        headers: { "Content-Type" => "application/json" } })
    expect { provider.access_token }.to raise_error(KeycloakSdk::Error)
    expect(provider.access_token).to eq("AT2")
    expect(stub).to have_been_requested.twice
  end

  # 만료 시각을 모르는 토큰(expires_in 없음)은 만료로 친다 — 매 호출이 다시 받는다(TokenSet#expired? 의 규칙).
  # 이전엔 60 초를 짐작해 붙들었다.
  it "fetches a token without expires_in again on every call" do
    stub = stub_request(:post, token_url)
           .to_return(status: 200, body: { access_token: "AT1", token_type: "Bearer" }.to_json,
                      headers: { "Content-Type" => "application/json" })
    2.times { provider.access_token }
    expect(stub).to have_been_requested.twice
  end

  it "raises AuthError with oauth_error on 401" do
    stub_request(:post, token_url)
      .to_return(status: 401, body: { error: "invalid_client" }.to_json,
                 headers: { "Content-Type" => "application/json" })
    expect { provider.access_token }.to raise_error(KeycloakSdk::AuthError) { |e| expect(e.oauth_error).to eq("invalid_client") }
  end

  it "raises TransportError on connection failure" do
    stub_request(:post, token_url).to_raise(Faraday::ConnectionFailed.new("refused"))
    expect { provider.access_token }.to raise_error(KeycloakSdk::TransportError)
  end

  # 성공 상태가 OAuth `error` 를 실은 응답(등록부 auth-2xx-error-code-divergent) — 오류 상태(위 401)와 같은 AuthError · 같은
  # 메시지 꼴 · 같은 코드이고, 실린 토큰은 돌려주지도 캐시하지도 않는다: 다음 호출이 다시 묻는다. 수정 전(실측): B1 은 코드 없는
  # 「token response has no usable access_token」, B2 는 그 토큰을 돌려주고 캐시했다(admin 이 그것으로 요청을 보냈다).
  describe "a success-status OAuth error (success_status_oauth_error)" do
    let(:json) { { "Content-Type" => "application/json" } }
    let(:fresh) do
      { status: 200, body: { access_token: "AT2", expires_in: 300, token_type: "Bearer" }.to_json, headers: json }
    end

    {
      "B1" => '{"error":"invalid_grant","error_description":"d"}',
      "B2 with a token" => '{"error":"invalid_grant","access_token":"eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.' \
                           'c2lnbmF0dXJlLXZhbHVl","token_type":"Bearer","expires_in":300}'
    }.each do |name, body|
      it "fails on HTTP 200 #{name} as on an error status and caches nothing (success-status OAuth error)" do
        stub = stub_request(:post, token_url).to_return({ status: 200, body: body, headers: json }, fresh)
        expect { provider.access_token }.to raise_error(KeycloakSdk::AuthError) do |e|
          expect([e.message, e.oauth_error])
            .to eq(["client-credentials token request failed: HTTP 200", "invalid_grant"])
        end
        expect(provider.access_token).to eq("AT2")
        expect(stub).to have_been_requested.twice
      end
    end

    # 문자열이 아닌 `error`(수 · 객체 · 배열 · 불리언)도 오류를 이름한다 — 오류 상태처럼 실패하고 코드는 싣지 않으며 캐시하지
    # 않는다(등록부 token-response-residual-divergence A · 예전에는 대조군이었다: 토큰을 쓰고 캐시했다).
    [400, { "code" => "invalid_grant" }, ["invalid_grant"], true, false].each do |error|
      it "fails on HTTP 200 with an error member #{error.inspect} that is no String and caches nothing" do
        body = { error: error, access_token: "AT1", expires_in: 300, token_type: "Bearer" }.to_json
        stub = stub_request(:post, token_url).to_return({ status: 200, body: body, headers: json }, fresh)
        expect { provider.access_token }.to raise_error(KeycloakSdk::AuthError) do |e|
          expect([e.message, e.oauth_error]).to eq(["client-credentials token request failed: HTTP 200", nil])
        end
        expect(provider.access_token).to eq("AT2")
        expect(stub).to have_been_requested.twice
      end
    end

    # 대조군 — null 이거나 "" 인 `error` 는 예전처럼 보지 않는다: 토큰을 쓰고 캐시한다.
    ["", nil].each do |error|
      it "ignores an error member #{error.inspect} on HTTP 200, as before (success-status OAuth error control)" do
        stub = stub_request(:post, token_url)
               .to_return(status: 200, headers: json,
                          body: { error: error, access_token: "AT1", expires_in: 300, token_type: "Bearer" }.to_json)
        expect(Array.new(2) { provider.access_token }).to eq(%w[AT1 AT1])
        expect(stub).to have_been_requested.once
      end
    end
  end

  # 기본 `inspect` 는 인스턴스 변수를 전부 찍는다. 이 클래스는 **원시 액세스 토큰 문자열**을
  # `@cached` 에 들고 있어(`ts.access_token`, TokenSet 이 아니다) 형제들의 마스킹이 닿지 않는다.
  # 실측(2026-09-12): `p provider` 가 `@cached="AT-CENSUS-TOKEN-…"` 를 원문으로 찍었다.
  # `Config`·`TokenSet` 은 `inspect` 를 재정의하는데 이 타입만 없던 것이 원인이다.
  describe "#inspect" do
    let(:config) do
      KeycloakSdk::Config.new(server_url: "http://kc:8080", realm: "r",
                              client_id: "c", client_secret: "SECRET-CENSUS")
    end
    let(:provider) { described_class.new(config: config, http: Faraday.new) }

    it "캐시된 액세스 토큰을 원문으로 찍지 않는다" do
      provider.instance_variable_set(:@cached, "AT-CENSUS-TOKEN")
      expect(provider.inspect).not_to include("AT-CENSUS-TOKEN")
    end

    it "토큰을 들고 있다는 사실은 남긴다(디버깅 가능해야 한다)" do
      provider.instance_variable_set(:@cached, "AT-CENSUS-TOKEN")
      expect(provider.inspect).to include("***")
    end

    # 대조군 — 캐시가 비었을 때 `***` 를 찍으면 「토큰이 있다」는 거짓 신호가 된다.
    it "캐시가 비면 nil 로 구분된다" do
      expect(provider.inspect).to include("cached=nil")
    end

    it "중첩 config 의 시크릿도 새지 않는다" do
      provider.instance_variable_set(:@cached, "AT-CENSUS-TOKEN")
      expect(provider.inspect).not_to include("SECRET-CENSUS")
    end

    it "to_s 도 같은 계약이다" do
      provider.instance_variable_set(:@cached, "AT-CENSUS-TOKEN")
      expect(provider.to_s).not_to include("AT-CENSUS-TOKEN")
    end
  end
end
