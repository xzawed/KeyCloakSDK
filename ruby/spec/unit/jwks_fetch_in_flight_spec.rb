# frozen_string_literal: true

require "spec_helper"
require "jwt"
require "openssl"
require_relative "../support/body_server"

# JWKS 적재(HTTP)는 저장소 잠금 밖에서 돈다 — 잠금은 상태를 읽고 쓰는 짧은 구간만 쥔다(등록부 ruby-jwks-fetch-holds-mutex).
# 위조 kid 가 연 강제 재조회가 도는 동안, 캐시의 kid 로 서명한 토큰의 검증은 그 재조회를 기다리지 않는다. 그 결과가 필요한
# 호출(콜드·만료 캐시, 강제 재조회)은 도는 적재 하나에 붙는다(단일 비행). WebMock 은 응답을 통째로 만들어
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

  # `hold_from` 번째 요청부터 응답을 붙든다. IdP 는 k1 만 내준다 — k2 는 위조 kid 다. `rotate_at` 번째 요청부터는
  # k2 도 내준다(키 회전 — 그때부터 k2 는 정상 kid 다).
  def serve(hold_from:, status: 200, rotate_at: nil)
    served = 0
    server.route(path) do |_request|
      served += 1
      held.pop(timeout: hold_seconds) if served >= hold_from
      kids = rotate_at && served >= rotate_at ? %w[k1 k2] : %w[k1]
      jwks = { keys: kids.map { |kid| JWT::JWK.new(keys.fetch(kid), kid: kid).export } }.to_json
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

  def attempt(error = KeycloakSdk::Error)
    yield
  rescue KeycloakSdk::Error, error => e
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

  it "while a forced jwks refetch is in flight, a plain lookup gets the held cache at once and a forced one joins" do
    serve(hold_from: 2)
    cached = store.key_set
    refetch = Thread.new { store.key_set(force: true) }
    wait_for_requests(2)

    plain, plain_elapsed = timed { store.key_set }
    forced = Thread.new { store.key_set(force: true) } # 게이트는 결정 시각에 찍혔다 — 닫혀 있지만 도는 재조회에 붙는다
    sleep(0.2)
    expect(forced).to be_alive
    held << :release
    expect(refetch.value).not_to equal(cached) # 성공한 재조회는 새 집합으로 바꾼다
    expect(forced.value).to equal(refetch.value)
    expect(plain).to equal(cached)
    expect(plain_elapsed).to be < hold_seconds / 3
    expect(server.requests.size).to eq(2)
  end

  it "a gate-closed forced jwks lookup with nothing in flight gets the cache without a request" do
    serve(hold_from: 99)
    cached = store.key_set
    refetched = store.key_set(force: true) # 게이트를 연다 — 요청 2
    expect(store.key_set(force: true)).to equal(refetched)
    expect(refetched).not_to equal(cached)
    expect(server.requests.size).to eq(2)
  end

  # 회전 직후 새 kid 의 정상 토큰들이 한꺼번에 온다 — 게이트를 연 하나 뒤의 강제 호출들도 그 재조회에 붙어 새 집합을
  # 받아야 한다(옛 집합을 받으면 kid 가 없어 정상 토큰이 거부된다).
  it "concurrent forced jwks lookups during a rotation all receive the new set" do
    serve(hold_from: 2, rotate_at: 2)
    expect(validator.validate(token("k1")).subject).to eq("u-k1") # 회전 전 집합 — 요청 1
    callers = Array.new(8) { Thread.new { attempt { validator.validate(token("k2")) } } }
    wait_for_requests(2)
    sleep(0.2) # 나머지가 도착해 붙을 시간
    held << :release
    expect(callers.map(&:value)).to all(be_a(KeycloakSdk::ValidatedToken))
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
    expect(sets).to all(equal(sets.first)) # 게이트가 닫힌 뒤의 일곱도 그 재조회에 붙어 같은 새 집합을 받는다
    expect(sets.first).not_to equal(cached)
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

  # 강제가 아닌 적재(콜드·만료 — 게이트 도장 없음)는 회전 전 집합일 수 있다 — 게이트가 열린 강제 호출은 그 결과를 받지 않고
  # 끝나기를 기다렸다 다시 판정해, 강제 재조회 하나를 열거나 그것에 붙는다.
  it "forced jwks lookups arriving during a non-forced load wait for it and then share one forced refetch" do
    serve(hold_from: 1, rotate_at: 2)
    cold = Thread.new { store.key_set }
    wait_for_requests(1)
    forced = Array.new(4) { Thread.new { store.key_set(force: true) } }
    sleep(0.2) # 강제 호출들이 도착할 시간
    held << :release # 요청 1 — 회전 전 {k1}
    wait_for_requests(2)
    held << :release # 요청 2 — 강제 재조회, 회전 뒤 {k1, k2}
    expect(cold.value["keys"].map { |key| key["kid"] }).to eq(%w[k1])
    expect(forced.map { |thread| thread.value["keys"].map { |key| key["kid"] } }).to all(eq(%w[k1 k2]))
    expect(server.requests.size).to eq(2)
  end

  # 비동기 예외(Thread#kill · Thread#raise — Timeout.timeout · Rack::Timeout)가 적재를 연 스레드에 어느 순간 닿아도 그 적재는
  # 반드시 정산되고 내려진다 — 아니면 붙은 호출과 뒤에 온 호출이 영영 기다린다. 창 둘을 같은 이음매로 연다: 결정 직후(a)와
  # 정산 중(b). 이음매가 블록되는 동안 예외를 보내고 놓아 준다. 그 스레드는 정산 뒤 실제로 그 예외로 끝나야 한다.
  {
    "right after the decision opened the flight" => :cached_or_flight,
    "while recording the outcome" => :record
  }.each do |window, seam|
    # Thread#raise 는 Timeout::Error · Rack::Timeout 처럼 StandardError 다.
    { "Thread#kill" => ->(thread, _error) { thread.kill }, "Thread#raise" => ->(thread, error) { thread.raise(error) } }
      .each do |how, interrupt|
        it "a jwks fetch whose leader gets #{how} #{window} is still settled — later lookups do not hang" do
          serve(hold_from: 99)
          stop = Class.new(StandardError)
          paused = pause_once(seam)
          leader = Thread.new { attempt(stop) { store.key_set } }
          paused[:entered].pop(timeout: 3)
          interrupt.call(leader, stop)
          sleep(0.05)
          paused[:release] << :go
          expect(leader.join(3)).to be(leader) # 끝났다
          expect(leader.value).to be_a(stop) if how == "Thread#raise" # 그 예외로 끝났다(삼키지 않았다)
          later = Thread.new { attempt { store.key_set } }
          expect(later.join(3)).to be(later) # 영영 기다리지 않는다
          expect(later.value["keys"].first["kid"]).to eq("k1") if how == "Thread#kill"
        end
      end
  end

  # `seam` 의 첫 호출이 원래 일을 하고 나서(결정 — 적재가 열렸다) 또는 하기 전에(기록) 멈춘다. 들어왔다는 신호를 내고
  # `release` 를 기다린다 — 그 사이 테스트가 예외를 보낸다.
  def pause_once(seam)
    signals = { entered: Queue.new, release: Queue.new }
    paused = false
    allow(store).to receive(seam).and_wrap_original do |original, *args| # rubocop:disable RSpec/SubjectStub
      first = !paused
      paused = true
      result = seam == :cached_or_flight ? original.call(*args) : nil
      if first
        signals[:entered] << :in
        signals[:release].pop(timeout: 3)
      end
      seam == :cached_or_flight ? result : original.call(*args)
    end
    signals
  end
end
