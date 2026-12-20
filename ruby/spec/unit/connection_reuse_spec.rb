# frozen_string_literal: true

require "spec_helper"
require_relative "../support/keep_alive_server"

# 연결 재사용(등록부 ruby-connection-per-request) — 표준 `:net_http` 어댑터는 요청마다 TCP(·TLS)를 새로 열고 닫았다.
# 이제 Faraday 연결마다 끝난 연결을 다시 쓴다. 다시 쓰기 전 판정은 net-http 의 것이고(놀던 시간 · 상대의 EOF), 보낸 뒤
# 끊긴 POST 는 다시 보내지 않는다 — 아홉 공통 계약(`reused.?conn.*post`, java · kotlin · php 와 같은 이름).
RSpec.describe KeycloakSdk::KeycloakClient do
  around do |example|
    WebMock.disable!
    example.run
  ensure
    WebMock.enable!
  end

  let(:server) { KeepAliveServer.new }
  let(:introspect) { "POST /realms/r/protocol/openid-connect/token/introspect" }
  let(:user_get) { "GET /admin/realms/r/users/x" }

  after { server.close }

  def client(url, read_timeout: 10)
    config = KeycloakSdk::Config.new(server_url: url, realm: "r", client_id: "c", client_secret: "s",
                                     read_timeout: read_timeout)
    KeycloakSdk::KeycloakClient.new(config)
  end

  def wait_until(seconds = 3)
    deadline = Process.clock_gettime(Process::CLOCK_MONOTONIC) + seconds
    sleep 0.02 until yield || Process.clock_gettime(Process::CLOCK_MONOTONIC) > deadline
  end

  it "sends sequential requests of one lane over one connection" do
    kc = client(server.url)
    3.times { expect(kc.auth.introspect("t").active).to be(true) }

    expect(server.log).to eq(["1 #{introspect}"] * 3)
    expect(server.accepted).to eq(1)
  ensure
    kc&.close
  end

  it "reuses an admin connection across facade reads" do
    kc = client(server.url)
    2.times { expect(kc.admin.users.get("x")).to include("id" => "x") }

    expect(server.log).to eq(["1 POST /realms/r/protocol/openid-connect/token", "2 #{user_get}", "2 #{user_get}"])
  ensure
    kc&.close
  end

  context "when the server drops a POST that arrives on a reused connection" do
    let(:server) { KeepAliveServer.new(drop_reused_post: true) }

    it "a reused connection closed after reading a POST is not sent again" do
      kc = client(server.url)
      expect(kc.auth.introspect("t").active).to be(true)

      expect { kc.auth.introspect("t") }.to raise_error(KeycloakSdk::TransportError)
      expect(server.log).to eq(["1 #{introspect}", "1 #{introspect} dropped"])
    ensure
      kc&.close
    end
  end

  context "when the server closes each connection after replying" do
    let(:server) { KeepAliveServer.new(close_after_reply: true) }

    # 놀던 연결의 EOF 는 net-http 가 보내기 전에 `@io.eof?` 로 본다(`read_nonblock` 이 아니라 읽기 마감이 끼지 않는다).
    # 지난 요청의 마감(1 초)을 넘겨 기다리되 net-http 의 유휴 한도(2 초) 안에서 보내, 그 판정이 다시 열게 한다.
    it "replaces an idle connection the server closed before sending the next POST" do
      kc = client(server.url, read_timeout: 1)
      expect(kc.auth.introspect("t").active).to be(true)
      sleep 1.3

      expect(kc.auth.introspect("t").active).to be(true)
      expect(server.log).to eq(["1 #{introspect}", "2 #{introspect}"])
    ensure
      kc&.close
    end
  end

  context "when the server writes stray bytes after a response with no body" do
    let(:server) { KeepAliveServer.new(stray_after_bodyless: "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}") }

    # 204 뒤의 바이트는 net-http 가 읽지 않는다 — 그 연결을 다시 쓰면 다음 요청이 그것을 제 응답으로 읽었다(Grok 레그).
    it "does not reuse the connection that answered a bodyless response" do
      kc = client(server.url)
      expect(kc.auth.logout(refresh_token: "r")).to be_nil
      expect(kc.auth.introspect("t").active).to be(true)

      expect(server.log).to eq(["1 POST /realms/r/protocol/openid-connect/logout", "2 #{introspect}"])
    ensure
      kc&.close
    end
  end

  it "gives concurrent requests their own connections, all answered" do
    kc = client(server.url)
    threads = Array.new(6) { Thread.new { Array.new(4) { kc.auth.introspect("t").active } } }

    expect(threads.flat_map(&:value)).to all(be(true))
    expect(server.log.size).to eq(24)
    expect(server.accepted).to be_between(1, 6)
  ensure
    kc&.close
  end

  it "close releases the pooled connections" do
    kc = client(server.url)
    kc.auth.introspect("t")
    kc.admin.users.get("x")
    wait_until { server.open_connections == 2 }
    expect(server.open_connections).to eq(2)

    kc.close
    wait_until { server.open_connections.zero? }
    expect(server.open_connections).to eq(0)
  end

  it "a forked child opens its own connection and leaves the parent's in place" do
    skip "fork is unavailable on this platform" unless Process.respond_to?(:fork)

    kc = client(server.url)
    kc.auth.introspect("t")
    pid = Process.fork do
      exit!(kc.auth.introspect("t").active ? 0 : 1)
    rescue StandardError
      exit!(2)
    end
    Process.wait(pid)
    expect($CHILD_STATUS.exitstatus).to eq(0)
    expect(kc.auth.introspect("t").active).to be(true)

    expect(server.log).to eq(["1 #{introspect}", "2 #{introspect}", "1 #{introspect}"])
  ensure
    kc&.close
  end
end
