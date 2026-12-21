# frozen_string_literal: true

require "socket"
require "openssl"
require "json"

# 클라이언트 인증서를 **요구하는** 작은 HTTPS 서버(단위 테스트용, Docker 불필요) — `mtls_spec` 이 쓴다.
#
# 서버 인증서·CA 는 `spec/fixtures/tls`(`scripts/test/gen-test-tls.sh` 가 쓴다)다. 키 파일의 표지 `TESTING KEY` 는 메모리에서
# `PRIVATE KEY` 로 되돌린다. 핸드셰이크는 연결마다 그 스레드에서 한다(`start_immediately = false`) — 실패는
# `handshake_failures` 에 그 메시지로 남고, 요청 처리기까지 오지 않는다. 처리한 요청은 `hits` 에
# `[VERB, 경로(쿼리 포함), 상대 인증서의 CN]` 으로 남는다. 응답은 경로로 고른 JSON 하나 + `Connection: close` 다.
class MtlsServer
  FIXTURES = File.expand_path("../fixtures/tls", __dir__)
  TOKEN = { "access_token" => "tok-mtls", "token_type" => "Bearer", "expires_in" => 300 }.freeze
  # 쓸 수 있는 키 하나(kid `other`) — 키 집합은 읽히고, 다른 kid 의 토큰은 그 뒤에 거부된다.
  JWKS_KEY = JWT::JWK.new(OpenSSL::PKey::RSA.new(2048), kid: "other").export.transform_keys(&:to_s).freeze

  def self.pem(name)
    File.read(File.join(FIXTURES, name)).gsub("TESTING KEY", "PRIVATE KEY")
  end

  attr_reader :hits, :handshake_failures

  def initialize
    @hits = []
    @handshake_failures = []
    @lock = Mutex.new
    @tcp = TCPServer.new("127.0.0.1", 0)
    @server = OpenSSL::SSL::SSLServer.new(@tcp, context)
    @server.start_immediately = false
    @peers = []
    @thread = Thread.new { accept_loop }
  end

  def url
    "https://127.0.0.1:#{@tcp.addr[1]}"
  end

  def failures
    @lock.synchronize { @handshake_failures.dup }
  end

  def requests
    @lock.synchronize { @hits.dup }
  end

  # 클라이언트가 실패를 먼저 보고 서버 스레드가 뒤에 적을 수 있다 — 잠깐 기다린다.
  def failure_seen?(needle = "", seconds = 3)
    deadline = Process.clock_gettime(Process::CLOCK_MONOTONIC) + seconds
    loop do
      return true if failures.any? { |f| f.include?(needle) }
      return false if Process.clock_gettime(Process::CLOCK_MONOTONIC) > deadline

      sleep 0.02
    end
  end

  def close
    @tcp.close
    @thread.join(5)
    @lock.synchronize { @peers.dup }.each { |t| t.kill.join(1) }
  end

  private

  def context
    ctx = OpenSSL::SSL::SSLContext.new
    ctx.cert = OpenSSL::X509::Certificate.new(File.read(File.join(FIXTURES, "server.pem")))
    ctx.key = OpenSSL::PKey.read(self.class.pem("server-key.pem"))
    store = OpenSSL::X509::Store.new
    store.add_file(File.join(FIXTURES, "ca.pem"))
    ctx.cert_store = store
    ctx.verify_mode = OpenSSL::SSL::VERIFY_PEER | OpenSSL::SSL::VERIFY_FAIL_IF_NO_PEER_CERT
    ctx
  end

  def accept_loop
    loop do
      ssl = @server.accept
      @lock.synchronize { @peers << Thread.new { serve(ssl) } }
    end
  rescue IOError, SystemCallError
    nil # 닫혔다
  end

  def serve(ssl)
    begin
      ssl.accept
    rescue OpenSSL::SSL::SSLError, SystemCallError, IOError => e
      @lock.synchronize { @handshake_failures << e.message }
      return
    end
    answer(ssl)
  rescue OpenSSL::SSL::SSLError, SystemCallError, IOError => e
    @lock.synchronize { @handshake_failures << e.message }
  ensure
    ssl.close rescue nil # rubocop:disable Style/RescueModifier
  end

  def answer(ssl)
    verb, target = ssl.gets.to_s.split
    length = 0
    while (line = ssl.gets) && line != "\r\n"
      name, value = line.split(":", 2)
      length = value.to_i if name.casecmp("content-length").zero?
    end
    ssl.read(length) if length.positive?
    @lock.synchronize { @hits << [verb, target, peer_cn(ssl)] }
    body = JSON.generate(reply_for(verb, target))
    ssl.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: #{body.bytesize}\r\n" \
              "Connection: close\r\n\r\n#{body}")
  end

  def reply_for(verb, target)
    return TOKEN if verb == "POST"
    return { "keys" => [JWKS_KEY] } if target.end_with?("/protocol/openid-connect/certs")

    []
  end

  def peer_cn(ssl)
    cert = ssl.peer_cert or return nil
    cert.subject.to_a.find { |name, _, _| name == "CN" }&.at(1)
  end
end
