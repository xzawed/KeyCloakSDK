# frozen_string_literal: true

require "socket"
require "json"

# 연결을 다시 쓰는 작은 HTTP/1.1 서버(단위 테스트용, Docker 불필요) — `connection_reuse_spec` 이 쓴다.
#
# 연결마다 번호(1 부터, 받은 순서)를 매기고, 요청마다 응답을 쓰기 **전에** `"<번호> <VERB> <경로>"` 를 적는다(클라이언트가
# 응답을 받은 뒤에 읽어도 줄이 빠지지 않게). 응답은 `Content-Length` 를 단 keep-alive 다(`Connection: close` 없음).
# 두 모드:
# - `drop_reused_post:` 참이면 이미 요청 하나를 답한 연결로 온 POST 를 `"<번호> POST <경로> dropped"` 로 적고 답 없이
#   닫는다 — 클라이언트에게는 「다시 쓴 연결이 0 바이트로 끊겼다」다.
# - `close_after_reply:` 참이면 응답마다 쓴 뒤 그 연결을 닫는다(머리로 알리지 않는다) — 클라이언트에게는 「놀던 연결을
#   상대가 닫았다」다.
# - `stray_after_bodyless:` 문자열이면 본문이 없는 응답(204) 뒤에 그 바이트를 덧붙인다 — 고장 난 서버 · 프록시.
class KeepAliveServer
  ACCESS = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJzIn0.c2ln"

  def initialize(drop_reused_post: false, close_after_reply: false, stray_after_bodyless: nil)
    @drop_reused_post = drop_reused_post
    @close_after_reply = close_after_reply
    @stray = stray_after_bodyless
    @lock = Mutex.new
    @log = []
    @accepted = 0
    @peers = []
    @server = TCPServer.new("127.0.0.1", 0)
    @thread = Thread.new { accept_loop }
  end

  def url
    "http://127.0.0.1:#{@server.addr[1]}"
  end

  def log
    @lock.synchronize { @log.dup }
  end

  def accepted
    @lock.synchronize { @accepted }
  end

  # 서버 쪽에서 본 열린 연결 수 — 클라이언트가 닫으면(EOF) 줄어든다.
  def open_connections
    @lock.synchronize { @peers.count(&:alive?) }
  end

  def close
    @server.close
    @thread.join(5)
    @lock.synchronize { @peers.dup }.each { |t| t.kill.join(1) }
  end

  private

  def accept_loop
    loop do
      sock = @server.accept
      conn_no = @lock.synchronize { @accepted += 1 }
      @lock.synchronize { @peers << Thread.new { serve(sock, conn_no) } }
    end
  rescue IOError, Errno::EBADF, Errno::ECONNABORTED
    nil
  end

  def serve(sock, conn_no)
    served = 0
    while (req = read_request(sock))
      break unless answered?(sock, "#{conn_no} #{req.join(' ')}", req, served)

      served += 1
      break if @close_after_reply
    end
  rescue IOError, SystemCallError
    nil
  ensure
    close_quietly(sock)
  end

  # 답했으면 참, 답 없이 버렸으면 거짓.
  def answered?(sock, line, (verb, path), served)
    if @drop_reused_post && verb == "POST" && served.positive?
      note("#{line} dropped")
      return false
    end
    note(line)
    write_reply(sock, verb, path)
    true
  end

  def close_quietly(sock)
    sock.close
  rescue IOError, SystemCallError
    nil
  end

  def note(line)
    @lock.synchronize { @log << line }
  end

  def read_request(sock)
    line = sock.gets("\r\n")
    return nil if line.nil?

    verb, path = line.split(" ", 3)
    length = 0
    while (h = sock.gets("\r\n")) && h != "\r\n"
      name, value = h.split(":", 2)
      length = value.strip.to_i if name.strip.casecmp?("content-length")
    end
    sock.read(length) if length.positive?
    [verb, path]
  end

  def write_reply(sock, verb, path)
    status, body = reply_for(verb, path)
    head = "HTTP/1.1 #{status}\r\n"
    head << "Content-Type: application/json\r\n" unless body.empty?
    head << "Location: #{url}#{path}/new-id\r\n" if status.start_with?("201")
    head << "Content-Length: #{body.bytesize}\r\n\r\n"
    sock.write(head, body)
    sock.write(@stray) if @stray && status.start_with?("204")
  end

  def reply_for(verb, path)
    return ["200 OK", { keys: [] }.to_json] if path.end_with?("/certs")
    return ["200 OK", { active: true, sub: "s", client_id: "c" }.to_json] if path.end_with?("/introspect")
    return ["204 No Content", ""] if path.end_with?("/logout")
    if path.end_with?("/token")
      return ["200 OK", { access_token: ACCESS, token_type: "Bearer", expires_in: 300 }.to_json]
    end
    return ["201 Created", ""] if verb == "POST"

    ["200 OK", { id: "x", username: "alice" }.to_json]
  end
end
