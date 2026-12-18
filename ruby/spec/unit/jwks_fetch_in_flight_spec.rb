# frozen_string_literal: true

require "spec_helper"
require "jwt"
require "openssl"
require_relative "../support/body_server"

# JWKS 적재(HTTP)는 저장소 잠금 밖에서 돈다 — 잠금은 상태를 읽고 쓰는 짧은 구간만 쥔다(등록부 ruby-jwks-fetch-holds-mutex).
# 위조 kid 가 연 강제 재조회가 도는 동안, 캐시의 kid 로 서명한 토큰의 검증은 그 재조회를 기다리지 않는다. 그 결과가 필요한
# 호출(콜드·만료 캐시, 게이트가 허용한 강제 재조회)은 도는 적재 하나에 붙는다(단일 비행). WebMock 은 응답을 통째로 만들어
# 「도는 중」이 생기지 않으므로 진짜 소켓이다 — 서버는 `held` 에 신호가 올 때까지(많아야 HOLD 초) 응답을 붙든다.
# rubocop:disable-next RSpec/MultipleMemoizedHelpers -- 서버 · 설정 · 저장소 · 검증기 · 두 키 · 신호가 각각 한 자리다
RSpec.describe KeycloakSdk::JwksStore do
  subject(:store) do
    described_class.new(jwks_url: "#{server.url}#{path}", http: KeycloakSdk::Http.build(config), min_refetch: 1000.0)
  end

  let(:server) { BodyServer.new(framing: :length) }
  let(:path) { "/realms/demo/protocol/openid-connect/certs" }
  let(:config) { KeycloakSdk::Config.new(server_url: server.url, realm: "demo", client_id: "app") }
  let(:validator) { KeycloakSdk::JwtValidator.from_config(config: config, jwks_store: store) }
  let(:keys) { { "k1" => OpenSSL::PKey::RSA.generate(2048), "k2" => OpenSSL::PKey::RSA.generate(2048) } }
  let(:held) { Queue.new }

  def hold_seconds = 1.5

  around do |example|
    WebMock.disable!
    example.run
  ensure
    WebMock.enable!
  end

  after do
    held.close
    server.close
  end

  # `hold_from` 번째 요청부터 응답을 붙든다. IdP 는 k1 만 내준다 — k2 는 위조 kid 다.
  def serve(hold_from:, status: 200)
    served = 0
    jwks = { keys: [JWT::JWK.new(keys.fetch("k1"), kid: "k1").export] }.to_json
    server.route(path) do |_request|
      served += 1
      held.pop(timeout: hold_seconds) if served >= hold_from
      [status, {}, status == 200 ? jwks : '{"error":"temporarily_unavailable"}', 0]
    end
  end

  def token(kid)
    claims = { "sub" => "u-#{kid}", "iss" => "#{server.url}/realms/demo", "aud" => "app",
               "typ" => "Bearer", "exp" => Time.now.to_i + 600 }
    JWT.encode(claims, keys.fetch(kid), "RS256", { kid: kid })
  end

  def monotonic = Process.clock_gettime(Process::CLOCK_MONOTONIC)

  def wait_for_requests(count)
    deadline = monotonic + 5
    sleep(0.005) until server.requests.size >= count || monotonic > deadline
    expect(server.requests.size).to eq(count)
  end

  def timed
    started = monotonic
    value = yield
    [value, monotonic - started]
  end

  def attempt
    yield
  rescue KeycloakSdk::Error => e
    e
  end

  it "a cached-kid validation does not wait for an in-flight forced jwks refetch (the lock holds no HTTP)" do
    serve(hold_from: 2)
    expect(validator.validate(token("k1")).subject).to eq("u-k1") # 콜드 적재 — 요청 1
    forged = Thread.new { attempt { validator.validate(token("k2")) } } # 미해결 kid — 강제 재조회, 요청 2 가 붙들린다
    wait_for_requests(2)

    validated, elapsed = timed { validator.validate(token("k1")) }
    held << :release
    expect(validated.subject).to eq("u-k1")
    expect(forged.value).to be_a(KeycloakSdk::TokenValidationError)
    expect(elapsed).to be < hold_seconds / 3
    expect(server.requests.size).to eq(2)
  end

  it "while a forced jwks refetch is in flight, plain and gate-closed forced lookups get the held cache at once" do
    serve(hold_from: 2)
    cached = store.key_set
    refetch = Thread.new { store.key_set(force: true) }
    wait_for_requests(2)

    plain, plain_elapsed = timed { store.key_set }
    forced, forced_elapsed = timed { store.key_set(force: true) } # 게이트는 결정 시각에 찍혔다 — 닫혀 있다
    held << :release
    expect(refetch.value).not_to equal(cached) # 성공한 재조회는 새 집합으로 바꾼다
    expect([plain, forced]).to all(equal(cached))
    expect([plain_elapsed, forced_elapsed].max).to be < hold_seconds / 3
    expect(server.requests.size).to eq(2)
  end

  it "concurrent cold-cache jwks lookups share one in-flight fetch" do
    serve(hold_from: 1)
    callers = Array.new(8) { Thread.new { store.key_set } }
    wait_for_requests(1)
    sleep(0.2) # 나머지가 도착해 붙을 시간
    held << :release
    sets = callers.map(&:value)
    expect(sets).to all(equal(sets.first))
    expect(sets.first["keys"].first["kid"]).to eq("k1")
    expect(server.requests.size).to eq(1)
  end

  it "concurrent forced jwks lookups after the gate opens make one refetch" do
    serve(hold_from: 2)
    cached = store.key_set
    callers = Array.new(8) { Thread.new { store.key_set(force: true) } }
    wait_for_requests(2)
    sleep(0.2)
    held << :release
    sets = callers.map(&:value)
    expect(sets.count { |set| set.equal?(cached) }).to eq(7) # 게이트가 닫힌 뒤의 일곱은 살아 있는 캐시를 받는다
    expect(server.requests.size).to eq(2)
  end

  it "callers joined to a failing in-flight jwks fetch get its error and it counts as one failure" do
    serve(hold_from: 1, status: 503)
    callers = Array.new(4) { Thread.new { attempt { store.key_set } } }
    wait_for_requests(1)
    sleep(0.2)
    held << :release
    errors = callers.map(&:value)
    expect(errors).to all(be_a(KeycloakSdk::TransportError))
    expect(errors.map(&:message).uniq).to eq(["JWKS fetch failed: HTTP 503"])
    expect(store.instance_variable_get(:@failures)).to eq(1)
    expect(server.requests.size).to eq(1)
  end

  it "a jwks fetch abandoned in flight (its thread killed) releases the joined callers, which fetch again" do
    serve(hold_from: 1)
    leader = Thread.new { store.key_set }
    wait_for_requests(1)
    joined = Thread.new { store.key_set }
    sleep(0.2)
    leader.kill.join
    held << :release # 죽은 요청의 응답
    wait_for_requests(2)
    held << :release
    expect(joined.value["keys"].first["kid"]).to eq("k1")
    expect(server.requests.size).to eq(2)
  end
end
