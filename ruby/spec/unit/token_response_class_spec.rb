# frozen_string_literal: true

require "spec_helper"
require "socket"
require_relative "../support/body_server"

# 토큰 응답의 오류 계급(등록부 `token-response-class-divergent` · 판정 2026-11-10) — **끝까지 온** 토큰·introspection 응답을
# 쓸 수 없으면 `KeycloakSdk::AuthError` 이고, 다 오지 않은 응답(네트워크 실패 · 타임아웃 · 1,048,576 바이트 상한 초과 · 깨진
# 틀)만 `KeycloakSdk::TransportError` 다.
#
# 같은 가짜 IdP(진짜 소켓 — `BodyServer`)로 네 면을 잰다: auth 레인의 client_credentials(S1) · SDK 의 토큰 provider(S2) ·
# introspection(INTRO) · admin 파사드의 자기 그랜트(S5 — admin 첫 호출이 보낸다). 칸은 아홉 언어 실측표의 것(503 HTML · 200
# HTML · access_token/active 없음 · 400 HTML · 문자열 안의 잘못된 UTF-8 · 모르는 charset)에 「JSON 이라고 적은 비-JSON」 둘
# (r2j · r8j) · 오류 본문의 잘못된 UTF-8(r8u) · 토큰 엔드포인트의 401·403·404·409 를 더했고, 대조군은 정상 응답 · 모르는
# charset · 상한 초과 · 본문 중간에서 멈춘 응답 · 연결 거부다.
#
# - D1 2xx 본문이 UTF-8 이 아니면 쓸 수 없는 응답이다(RFC 8259 §8.1) — 수정 전: 네 면 모두 TransportError.
# - D2 모르는 charset 은 효과가 없다(RFC 8259 §11) — 받아들인다(r10).
# - D3 introspection 의 `active` 가 없거나 boolean 이 아니면 깨진 응답이다(RFC 7662 §2.2 REQUIRED) — 수정 전: 비활성.
# - D4 admin 의 자기 그랜트는 끝까지 온 응답이면 상태와 무관하게 S1 과 같은 계급이다. Ruby 는 S5 가 S2 의 provider 를 지나므로
#   S2 와 같은 오류다. 실패면 admin 요청은 하나도 나가지 않는다.
# 오류 상태의 본문은 JSON · UTF-8 로 판정하지 않는다 — 상태가 판정한다(r8j · r8u 는 r8 과 같다).
module TokenResponseClassSpec
  REALM = "r"
  OIDC = "/realms/#{REALM}/protocol/openid-connect".freeze
  TOKEN = "#{OIDC}/token".freeze
  INTROSPECT = "#{OIDC}/token/introspect".freeze
  USER = "/admin/realms/#{REALM}/users/u1".freeze
  CAP = 1_048_576 # 시험의 신탁 — SDK 상수와 같은지는 token_response_cap_spec 이 본다
  TRUNCATED_READ_TIMEOUT = 0.5
  BAD = "#{0xFF.chr}#{0xFE.chr}".b # 어떤 UTF-8 에도 없는 바이트

  # 가짜 IdP 의 답 — [상태, Content-Type, 본문, 본문 뒤 JSON 공백 바이트, 본문을 거기까지만 쓰고 멈출 바이트].
  # `:refused` 는 닫힌 포트다. 표가 길어 중첩 모듈에 둔다.
  module Cells
    JSON_TYPE = "application/json"
    HTML_TYPE = "text/html"
    ODD_CHARSET = "application/json; charset=x-no-such-charset"
    # Ruby 가 「dummy」로 두는 인코딩 — 어댑터가 스트리밍 본문의 빈 자리표시를 이것으로 바꾸면 json 미들웨어의 `strip` 이
    # Encoding::CompatibilityError 를 던졌다(r11 · r12, 2026-11-11 실측: 네 면 모두 TransportError).
    UTF16_CHARSET = "application/json; charset=utf-16"
    # 다른 dummy 인코딩 하나 — 받아내는 것이 utf-16 만이 아니다(독립 레그가 살린 축소 편집 「utf-16 일 때만」).
    UTF32_CHARSET = "application/json; charset=utf-32"
    HTML = "<html><body><h1>503 Service Unavailable</h1></body></html>"
    OK_TOKEN = '{"access_token":"AT-ok-token","token_type":"Bearer","expires_in":300}'
    OK_INTROSPECTION = '{"active":true,"username":"svc"}'
    # 성공 상태가 OAuth `error` 를 싣는다(등록부 auth-2xx-error-code-divergent · 아홉의 실측 본문 B1 · B2). B2 의 토큰은 bearer
    # 문법에 맞는다 — 썼다면 admin 요청에 실렸을 것이다.
    B2_ACCESS_TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJlLXZhbHVl"
    B1_ERROR_TOKEN = '{"error":"invalid_grant","error_description":"d"}'
    B2_ERROR_TOKEN =
      %({"error":"invalid_grant","access_token":"#{B2_ACCESS_TOKEN}","token_type":"Bearer","expires_in":300}).freeze

    # BOM 을 단 UTF-16LE — RFC 8259 §8.1 밖이다(BINARY).
    def self.utf16(json) = "\xFF\xFE".b + json.encode("UTF-16LE").b

    # 잘못된 UTF-8 은 Ruby 리터럴로 적을 수 없어 이어 붙인다(BINARY).
    def self.bytes(*parts) = parts.map(&:b).join

    # N (묶음 t · 등록부 body-nul-tests-unpinned) — 0x00 을 담은 본문은 쓸 수 없다: 200 application/json 은 「not valid
    # JSON」, 400 은 코드가 없다. 칸 이름 → 객체 본문을 그 꼴로 바꾸는 법(문자열 안의 0x00 은 이스케이프하지 않았다).
    NUL = 0x00.chr
    NUL_BYTE = {
      "0x00 after the value" => ->(json) { bytes(json, NUL) },
      "0x00 inside a string" => ->(json) { bytes(json.delete_suffix("}"), ',"x":"a', NUL, 'b"}') },
      "UTF-16LE without a BOM" => ->(json) { json.encode(Encoding::UTF_16LE).b },
      "UTF-16BE without a BOM" => ->(json) { json.encode(Encoding::UTF_16BE).b }
    }.freeze

    # 그 칸들 — 200 은 그 레인의 정상 본문, 400 은 OAuth `error` 를 실은 본문을 바꾼다.
    def self.nul_byte_cells(ok_body, error_body)
      NUL_BYTE.flat_map do |shape, build|
        [["nul_byte 200 #{shape}", [200, JSON_TYPE, build.call(ok_body)]],
         ["nul_byte 400 #{shape}", [400, JSON_TYPE, build.call(error_body)]]]
      end.to_h
    end

    TOKEN = {
      "ok" => [200, JSON_TYPE, OK_TOKEN],
      "r1 503 HTML" => [503, HTML_TYPE, HTML],
      "r2 200 HTML" => [200, HTML_TYPE, HTML],
      "r2j 200 HTML typed as JSON" => [200, JSON_TYPE, HTML],
      "r4 200 JSON without access_token" => [200, JSON_TYPE, '{"token_type":"Bearer","expires_in":300}'],
      "r8 400 HTML" => [400, HTML_TYPE, HTML],
      "r8j 400 HTML typed as JSON" => [400, JSON_TYPE, HTML],
      "r8u 400 invalid UTF-8 in the error body" =>
        [400, JSON_TYPE, bytes('{"error":"invalid_grant","error_description":"', BAD, '"}')],
      "r9 200 invalid UTF-8 inside a string" =>
        [200, JSON_TYPE, bytes('{"access_token":"AT-', BAD, '-token","token_type":"Bearer","expires_in":300}')],
      "r10 200 unknown charset" => [200, ODD_CHARSET, OK_TOKEN],
      "r11 200 charset=utf-16 over a UTF-8 body" => [200, UTF16_CHARSET, OK_TOKEN],
      # r12 — its raw bytes (FF FE …) are not UTF-8, so that ending comes first whatever the label says (it was
      # "not valid JSON" while the parser judged before the UTF-8 check — 644f4c11).
      "r12 200 charset=utf-16 over a UTF-16 body" => [200, UTF16_CHARSET, utf16(OK_TOKEN)],
      "r13 200 charset=utf-32 over a UTF-8 body" => [200, UTF32_CHARSET, OK_TOKEN],
      # 오류 상태도 자리표시의 실패를 받아낸다 — 상태가 판정한다(독립 레그가 살린 축소 편집 「성공 상태일 때만」)
      "r14 401 charset=utf-16 over a UTF-8 error" => [401, UTF16_CHARSET, '{"error":"invalid_client"}'],
      "401 invalid_client" => [401, JSON_TYPE, '{"error":"invalid_client"}'],
      "403 access_denied" => [403, JSON_TYPE, '{"error":"access_denied"}'],
      "404 realm missing" => [404, JSON_TYPE, '{"error":"Realm does not exist"}'],
      "409 conflict" => [409, JSON_TYPE, '{"error":"conflict"}'],
      "B1 200 success-status OAuth error" => [200, JSON_TYPE, B1_ERROR_TOKEN],
      "B2 200 success-status OAuth error with a token" => [200, JSON_TYPE, B2_ERROR_TOKEN],
      "cap one byte past 1 MiB" => [200, JSON_TYPE, OK_TOKEN, CAP + 1 - OK_TOKEN.bytesize],
      "truncated mid-body" => [200, JSON_TYPE, OK_TOKEN, 0, OK_TOKEN.bytesize / 2],
      # 서버가 `Content-Length` 의 절반에서 연결을 닫는다 — net-http 0.10 의 기본 `ignore_eof: true` 는 그 절반을 성공처럼
      # 돌려줬다(독립 레그가 찾음: 그 본문이 「JSON 아님」 AuthError 였다). 다 오지 않은 응답이다.
      "closed mid-body" => [200, JSON_TYPE, OK_TOKEN, 0, OK_TOKEN.bytesize / 2, true],
      "connection refused" => :refused
    }.merge(nul_byte_cells(OK_TOKEN, '{"error":"invalid_grant"}')).freeze

    INTROSPECTION = {
      "ok" => [200, JSON_TYPE, OK_INTROSPECTION],
      "inactive" => [200, JSON_TYPE, '{"active":false}'],
      "r1 503 HTML" => [503, HTML_TYPE, HTML],
      "r2 200 HTML" => [200, HTML_TYPE, HTML],
      "r2j 200 HTML typed as JSON" => [200, JSON_TYPE, HTML],
      "r4 200 JSON without active" => [200, JSON_TYPE, '{"username":"svc"}'],
      "d3 active is the string \"false\"" => [200, JSON_TYPE, '{"active":"false","username":"svc"}'],
      "d3 active is the string \"true\"" => [200, JSON_TYPE, '{"active":"true","username":"svc"}'],
      "d3 active is 1" => [200, JSON_TYPE, '{"active":1,"username":"svc"}'],
      "d3 active is null" => [200, JSON_TYPE, '{"active":null,"username":"svc"}'],
      "r8 400 HTML" => [400, HTML_TYPE, HTML],
      "r8j 400 HTML typed as JSON" => [400, JSON_TYPE, HTML],
      "r8u 400 invalid UTF-8 in the error body" =>
        [400, JSON_TYPE, bytes('{"error":"invalid_request","error_description":"', BAD, '"}')],
      "r9 200 invalid UTF-8 inside a string" => [200, JSON_TYPE, bytes('{"active":true,"username":"s', BAD, 'vc"}')],
      "r10 200 unknown charset" => [200, ODD_CHARSET, OK_INTROSPECTION],
      "r11 200 charset=utf-16 over a UTF-8 body" => [200, UTF16_CHARSET, OK_INTROSPECTION],
      "r12 200 charset=utf-16 over a UTF-16 body" => [200, UTF16_CHARSET, utf16(OK_INTROSPECTION)],
      "r13 200 charset=utf-32 over a UTF-8 body" => [200, UTF32_CHARSET, OK_INTROSPECTION],
      "r14 401 charset=utf-16 over a UTF-8 error" => [401, UTF16_CHARSET, '{"error":"invalid_client"}'],
      "cap one byte past 1 MiB" => [200, JSON_TYPE, OK_INTROSPECTION, CAP + 1 - OK_INTROSPECTION.bytesize],
      "truncated mid-body" => [200, JSON_TYPE, OK_INTROSPECTION, 0, OK_INTROSPECTION.bytesize / 2],
      "closed mid-body" => [200, JSON_TYPE, OK_INTROSPECTION, 0, OK_INTROSPECTION.bytesize / 2, true],
      "connection refused" => :refused
    }.merge(nul_byte_cells(OK_INTROSPECTION, '{"error":"invalid_request"}')).freeze
  end

  # 기대 판정 — [:ok, 값] 또는 [오류 클래스, 메시지, oauth_error]. S5 는 S2 와 같은 provider 라 오류가 같다(D4).
  module Verdicts
    AUTH = KeycloakSdk::AuthError
    TRANSPORT = KeycloakSdk::TransportError
    CC = "client-credentials failed"
    GRANT = "client-credentials token request failed"
    TIMED_OUT = /\Atoken endpoint transport error: Net::ReadTimeout/
    REFUSED = /\Atoken endpoint transport error: Failed to open TCP connection/
    CUT = /end of file reached/
    NO_ACTIVE = [AUTH, "introspection response has no boolean active", nil].freeze

    # N 칸의 판정 — 200 은 JSON 이 아닌 본문(r2j)과 같은 거부, 400 은 그 레인의 코드 없는 400(r8j 와 같다). 묶음 t 전 main
    # f8b514c6 에서 이미 그랬다(고정한다).
    def self.nul_byte(not_json, error400)
      Cells::NUL_BYTE.keys.flat_map do |shape|
        [["nul_byte 200 #{shape}", [AUTH, not_json, nil]], ["nul_byte 400 #{shape}", [AUTH, error400, nil]]]
      end.to_h
    end

    S1 = {
      "ok" => [:ok, "AT-ok-token"],
      # A body with no readable `error` says it sent no code; Keycloak's prose is a code withheld
      # (`oauth_error_code_echo_spec` · registry auth-error-message-misnames — r1 · r8 said "non-standard error code").
      "r1 503 HTML" => [AUTH, "#{CC}: no OAuth error code (HTTP 503)", nil],
      # 오류가 아닌 200 은 미디어 타입이 application/json 일 때만 읽는다(`token_content_type_spec.rb` — 전: 「unusable token
      # response (NoMethodError)」 · S2 「token response is not a JSON object」).
      "r2 200 HTML" => [AUTH, "token response Content-Type is not application/json", nil],
      "r2j 200 HTML typed as JSON" => [AUTH, "token response is not valid JSON", nil],
      "r4 200 JSON without access_token" => [AUTH, "#{CC}: unusable token response (AttrRequired::AttrMissing)", nil],
      "r8 400 HTML" => [AUTH, "#{CC}: no OAuth error code (HTTP 400)", nil],
      "r8j 400 HTML typed as JSON" => [AUTH, "#{CC}: no OAuth error code (HTTP 400)", nil],
      "r8u 400 invalid UTF-8 in the error body" => [AUTH, "#{CC}: no OAuth error code (HTTP 400)", nil],
      "r9 200 invalid UTF-8 inside a string" => [AUTH, "token response is not valid UTF-8", nil],
      "r10 200 unknown charset" => [:ok, "AT-ok-token"],
      "r11 200 charset=utf-16 over a UTF-8 body" => [:ok, "AT-ok-token"],
      "r12 200 charset=utf-16 over a UTF-16 body" => [AUTH, "token response is not valid UTF-8", nil],
      "r13 200 charset=utf-32 over a UTF-8 body" => [:ok, "AT-ok-token"],
      "r14 401 charset=utf-16 over a UTF-8 error" => [AUTH, "#{CC}: invalid_client (HTTP 401)", "invalid_client"],
      "401 invalid_client" => [AUTH, "#{CC}: invalid_client (HTTP 401)", "invalid_client"],
      "403 access_denied" => [AUTH, "#{CC}: access_denied (HTTP 403)", "access_denied"],
      "404 realm missing" => [AUTH, "#{CC}: non-standard error code (HTTP 404)", nil],
      "409 conflict" => [AUTH, "#{CC}: conflict (HTTP 409)", "conflict"],
      # 성공 상태의 OAuth `error` 는 오류 상태의 그것과 같은 실패다(같은 메시지 꼴 · 같은 코드) — 수정 전: B1 은 코드 없는
      # 「unusable token response (RuntimeError)」, B2 는 실린 토큰을 돌려줬다.
      "B1 200 success-status OAuth error" => [AUTH, "#{CC}: invalid_grant (HTTP 200)", "invalid_grant"],
      "B2 200 success-status OAuth error with a token" => [AUTH, "#{CC}: invalid_grant (HTTP 200)", "invalid_grant"],
      "cap one byte past 1 MiB" => [TRANSPORT, "token response exceeds #{CAP} bytes", nil],
      "truncated mid-body" => [TRANSPORT, TIMED_OUT, nil],
      "closed mid-body" => [TRANSPORT, CUT, nil],
      "connection refused" => [TRANSPORT, REFUSED, nil]
    }.merge(nul_byte("token response is not valid JSON", "#{CC}: no OAuth error code (HTTP 400)")).freeze

    S2 = {
      "ok" => [:ok, "AT-ok-token"],
      "r1 503 HTML" => [AUTH, "#{GRANT}: HTTP 503", nil],
      "r2 200 HTML" => [AUTH, "token response Content-Type is not application/json", nil],
      "r2j 200 HTML typed as JSON" => [AUTH, "token response is not valid JSON", nil],
      "r4 200 JSON without access_token" => [AUTH, "token response has no usable access_token", nil],
      "r8 400 HTML" => [AUTH, "#{GRANT}: HTTP 400", nil],
      "r8j 400 HTML typed as JSON" => [AUTH, "#{GRANT}: HTTP 400", nil],
      "r8u 400 invalid UTF-8 in the error body" => [AUTH, "#{GRANT}: HTTP 400", nil],
      "r9 200 invalid UTF-8 inside a string" => [AUTH, "token response is not valid UTF-8", nil],
      "r10 200 unknown charset" => [:ok, "AT-ok-token"],
      "r11 200 charset=utf-16 over a UTF-8 body" => [:ok, "AT-ok-token"],
      "r12 200 charset=utf-16 over a UTF-16 body" => [AUTH, "token response is not valid UTF-8", nil],
      "r13 200 charset=utf-32 over a UTF-8 body" => [:ok, "AT-ok-token"],
      "r14 401 charset=utf-16 over a UTF-8 error" => [AUTH, "#{GRANT}: HTTP 401", "invalid_client"],
      "401 invalid_client" => [AUTH, "#{GRANT}: HTTP 401", "invalid_client"],
      "403 access_denied" => [AUTH, "#{GRANT}: HTTP 403", "access_denied"],
      "404 realm missing" => [AUTH, "#{GRANT}: HTTP 404", nil],
      "409 conflict" => [AUTH, "#{GRANT}: HTTP 409", "conflict"],
      # 수정 전: B1 은 코드 없는 「token response has no usable access_token」, B2 는 실린 토큰을 돌려줬다(S5 는 그것으로 admin
      # 요청을 보냈다).
      "B1 200 success-status OAuth error" => [AUTH, "#{GRANT}: HTTP 200", "invalid_grant"],
      "B2 200 success-status OAuth error with a token" => [AUTH, "#{GRANT}: HTTP 200", "invalid_grant"],
      "cap one byte past 1 MiB" => [TRANSPORT, "token response exceeds #{CAP} bytes", nil],
      "truncated mid-body" => [TRANSPORT, TIMED_OUT, nil],
      "closed mid-body" => [TRANSPORT, CUT, nil],
      "connection refused" => [TRANSPORT, REFUSED, nil]
    }.merge(nul_byte("token response is not valid JSON", "#{GRANT}: HTTP 400")).freeze

    # admin 요청이 받은 Bearer 를 되돌려준다 — 그 토큰을 실제로 썼다는 증거.
    ADMIN_OK = [:ok, { "id" => "u1", "authorization" => "Bearer AT-ok-token" }].freeze
    S5 = S2.merge("ok" => ADMIN_OK, "r10 200 unknown charset" => ADMIN_OK,
                  "r11 200 charset=utf-16 over a UTF-8 body" => ADMIN_OK,
                  "r13 200 charset=utf-32 over a UTF-8 body" => ADMIN_OK).freeze

    INTRO = {
      "ok" => [:ok, [true, "svc"]],
      "inactive" => [:ok, [false, nil]],
      "r1 503 HTML" => [AUTH, "introspection failed: HTTP 503", nil],
      # introspection 도 토큰과 같은 Content-Type 규칙이다(`introspection_content_type_spec.rb` — 전: 「introspection response
      # is not a JSON object」).
      "r2 200 HTML" => [AUTH, "introspection response Content-Type is not application/json", nil],
      "r2j 200 HTML typed as JSON" => [AUTH, "introspection response is not valid JSON", nil],
      "r4 200 JSON without active" => NO_ACTIVE,
      "d3 active is the string \"false\"" => NO_ACTIVE,
      "d3 active is the string \"true\"" => NO_ACTIVE,
      "d3 active is 1" => NO_ACTIVE,
      "d3 active is null" => NO_ACTIVE,
      "r8 400 HTML" => [AUTH, "introspection failed: HTTP 400", nil],
      "r8j 400 HTML typed as JSON" => [AUTH, "introspection failed: HTTP 400", nil],
      "r8u 400 invalid UTF-8 in the error body" => [AUTH, "introspection failed: HTTP 400", nil],
      "r9 200 invalid UTF-8 inside a string" => [AUTH, "introspection response is not valid UTF-8", nil],
      "r10 200 unknown charset" => [:ok, [true, "svc"]],
      "r11 200 charset=utf-16 over a UTF-8 body" => [:ok, [true, "svc"]],
      "r12 200 charset=utf-16 over a UTF-16 body" => [AUTH, "introspection response is not valid UTF-8", nil],
      "r13 200 charset=utf-32 over a UTF-8 body" => [:ok, [true, "svc"]],
      # 오류 상태의 코드도 다른 레인처럼 싣는다(등록부 oauth-error-code-surface-divergent — 수정 전에는 nil).
      "r14 401 charset=utf-16 over a UTF-8 error" => [AUTH, "introspection failed: HTTP 401", "invalid_client"],
      "cap one byte past 1 MiB" => [TRANSPORT, "introspection response exceeds #{CAP} bytes", nil],
      "truncated mid-body" => [TRANSPORT, /\Aintrospection transport error: Net::ReadTimeout/, nil],
      "closed mid-body" => [TRANSPORT, CUT, nil],
      "connection refused" => [TRANSPORT, /\Aintrospection transport error: Failed to open TCP connection/, nil]
    }.merge(nul_byte("introspection response is not valid JSON", "introspection failed: HTTP 400")).freeze

    BY_LANE = { "S1" => S1, "S2" => S2, "S5" => S5, "INTRO" => INTRO }.freeze

    def self.of(lane, cell) = BY_LANE.fetch(lane).fetch(cell)

    def self.label(lane, cell)
      want = of(lane, cell).first
      "#{lane} · #{cell}: #{want == :ok ? 'succeeds' : want.name}"
    end
  end

  # 한 번의 호출 — 값 또는 오류, 그리고 가짜 IdP 가 받은 요청 경로들.
  Outcome = Data.define(:value, :error, :paths) do
    def verdict
      return [:ok, value] unless error

      [error.class, error.message, error.respond_to?(:oauth_error) ? error.oauth_error : nil]
    end
  end

  module_function

  # 본문 중간에서 멈춘 칸만 읽기 타임아웃을 줄인다(그 칸은 타임아웃으로 끝난다) — 나머지는 기본값이다.
  def config(url, read_timeout: 10)
    KeycloakSdk::Config.new(server_url: url, realm: REALM, client_id: "c", client_secret: "cs",
                            read_timeout: read_timeout)
  end

  def provider(cfg)
    http = KeycloakSdk::Http.build(cfg) do |f|
      f.request :url_encoded
      f.response :json, content_type: /\bjson$/
    end
    KeycloakSdk::ClientCredentialsTokenProvider.new(config: cfg, http: http)
  end

  LANES = {
    "S1" => [TOKEN, ->(cfg) { KeycloakSdk::KeycloakClient.new(cfg).auth.client_credentials_token.access_token }],
    "S2" => [TOKEN, ->(cfg) { provider(cfg).access_token }],
    "S5" => [TOKEN, ->(cfg) { KeycloakSdk::KeycloakClient.new(cfg).admin.users.get("u1") }],
    "INTRO" => [INTROSPECT, lambda { |cfg|
      result = KeycloakSdk::KeycloakClient.new(cfg).auth.introspect("tok")
      [result.active, result.username]
    }]
  }.freeze

  def cells(lane) = lane == "INTRO" ? Cells::INTROSPECTION : Cells::TOKEN

  # 한 프로세스에 한 번씩 잰다 — 판정 · D4 대조 · 누출 검사가 같은 결과를 나눠 쓴다.
  def outcome(lane, cell)
    (@outcomes ||= {})[[lane, cell]] ||= begin
      path, call = LANES.fetch(lane)
      against(cells(lane).fetch(cell), path, &call)
    end
  end

  def against(answer, path)
    return attempt(nil) { yield config(closed_url) } if answer == :refused

    server = BodyServer.new(framing: :length)
    status, type, body, pad, stop, close = answer
    server.route(path) { [status, { "Content-Type" => type }, body, pad || 0, stop, close] }
    server.route(USER) { |r| [200, {}, { id: "u1", authorization: r.headers["authorization"] }.to_json, 0] }
    cfg = stop ? config(server.url, read_timeout: TRUNCATED_READ_TIMEOUT) : config(server.url)
    attempt(server) { yield cfg }
  ensure
    server&.close
  end

  def attempt(server)
    value = yield
    Outcome.new(value: value, error: nil, paths: paths(server))
  rescue StandardError => e
    Outcome.new(value: nil, error: e, paths: paths(server))
  end

  def paths(server) = server.is_a?(BodyServer) ? server.requests.map(&:path) : []

  def closed_url
    probe = TCPServer.new("127.0.0.1", 0)
    port = probe.addr[1]
    probe.close
    "http://127.0.0.1:#{port}"
  end

  # 사용자가 보는 표현 전부 — 로거는 `full_message` 로 `cause` 사슬까지 찍는다.
  def renderings(err)
    out = [err.message, err.inspect, err.full_message(highlight: false)]
    cause = err.cause
    while cause
      out.push(cause.message, cause.inspect)
      cause = cause.cause
    end
    out.map(&:b)
  end

  def chain(err)
    names = []
    while err
      names << err.class.name
      err = err.cause
    end
    names
  end

  # 성공은 200 하나다(등록부 token-success-status-range-divergent) — 200 이 아닌 2xx 여섯, 그 기준인 400, 대조군 200, 그리고
  # OAuth `error` 를 실은 400 · 201(B1). 204 에는 본문이 없다(RFC 9110 §15.3.5) — 빈 본문으로 답한다. 표가 길어 중첩 모듈에 둔다.
  module Statuses
    NON_200 = [201, 202, 203, 204, 206, 299].freeze
    ROWS = ([200, 400, *NON_200].map { |s| [s, "good"] } + [[400, "B1"], [201, "B1"]]).freeze
    GOOD = [200, { "Content-Type" => Cells::JSON_TYPE }, Cells::OK_TOKEN, 0].freeze
    OPERATION = { "client_credentials_token" => "client-credentials", "refresh" => "refresh",
                  "exchange_code" => "authorization_code exchange" }.freeze
    OK = Hash.new("AT-ok-token").merge("admin" => Verdicts::ADMIN_OK.last, "introspect" => [true, "svc"]).freeze
    CACHING = %w[provider admin].freeze

    module_function

    # 그 레인이 같은 본문의 오류 상태에 내는 판정 — 상태만 바뀐다. B1 은 그 코드를 싣는다(토큰 엔드포인트 `invalid_grant`,
    # introspection `invalid_token`). 200 의 좋은 본문만 성공이다.
    def verdict(name, status, body)
      return [:ok, OK[name]] if status == 200 && body == "good"

      code = { "B1" => name == "introspect" ? "invalid_token" : "invalid_grant" }[body]
      [KeycloakSdk::AuthError, message(name, status, code), code]
    end

    # 좋은 본문에는 `error` 가 없다 — 그랜트는 「no OAuth error code」 다(auth-error-message-misnames · #1205: 「non-standard」 는
    # 보낸 코드를 뺀 경우뿐이다). 400 칸도 이 함수로 재므로 2xx 칸이 400 칸과 같은지가 곧 이 대조다.
    def message(name, status, code)
      case name
      when "introspect" then "introspection failed: HTTP #{status}"
      when *CACHING then "client-credentials token request failed: HTTP #{status}"
      else "#{OPERATION.fetch(name)} failed: #{code || 'no OAuth error code'} (HTTP #{status})"
      end
    end

    def answer(name, status, body)
      intro = name == "introspect"
      text = { "B1" => intro ? '{"error":"invalid_token"}' : Cells::B1_ERROR_TOKEN }
             .fetch(body) { intro ? Cells::OK_INTROSPECTION : Cells::OK_TOKEN }
      [status, { "Content-Type" => Cells::JSON_TYPE }, status == 204 ? "" : text, 0]
    end

    # 그 칸의 가짜 IdP — 그 레인의 엔드포인트가 `reply` 로 답한다(introspection 칸의 토큰 엔드포인트는 정상이다).
    def serve(name, reply)
      server = BodyServer.new(framing: :length)
      server.route(name == "introspect" ? INTROSPECT : TOKEN) { reply }
      server.route(TOKEN) { GOOD } if name == "introspect"
      server.route(USER) { |r| [200, {}, { id: "u1", authorization: r.headers["authorization"] }.to_json, 0] }
      server
    end

    # 칸 하나 — 첫 호출, 그것이 실패한 provider · admin 이면 토큰 엔드포인트를 200 으로 바꾼 같은 객체의 다음 호출, 받은 경로들.
    def cell(name, status, body, call)
      server = serve(name, answer(name, status, body))
      cfg = TokenResponseClassSpec.config(server.url)
      kc = KeycloakSdk::KeycloakClient.new(cfg)
      prov = TokenResponseClassSpec.provider(cfg)
      first = TokenResponseClassSpec.attempt(server) { call.call(kc, prov) }
      server.route(TOKEN) { GOOD }
      again = TokenResponseClassSpec.attempt(server) { call.call(kc, prov) } if first.error && CACHING.include?(name)
      [first, again, TokenResponseClassSpec.paths(server)]
    ensure
      server&.close
    end

    def wrongs(calls)
      ROWS.product(calls.to_a).filter_map { |(status, body), (name, call)| wrong(name, status, body, call) }
    end

    # 어긋남 하나(없으면 nil) — 판정, 그리고 거부한 토큰을 캐시하지 않고(같은 객체의 다음 호출이 다시 묻는다) admin 요청을
    # 보내지 않았는지.
    def wrong(name, status, body, call)
      first, again, seen = cell(name, status, body, call)
      label = "#{status} #{body} #{name}"
      want = verdict(name, status, body)
      return "#{label}: #{first.verdict.inspect} ≠ #{want.inspect}" unless first.verdict == want

      admin = first.paths.count(USER)
      return "#{label}: admin 요청 #{admin}" unless admin == admin_sent(name, first)
      return if recovered?(name, again, seen)

      "#{label}: 다음 호출 #{again.verdict.inspect} · 토큰 요청 #{seen.count(TOKEN)}"
    end

    # 그 칸이 보냈어야 할 admin 요청 수 — 성공한 admin 칸만 하나다.
    def admin_sent(name, first) = name == "admin" && first.error.nil? ? 1 : 0

    # 거부 뒤 같은 객체의 다음 호출이 토큰 엔드포인트에 다시 물어 200 의 토큰을 썼다(캐시하지 않았다) — 다시 부르지 않은 칸은 참.
    def recovered?(name, again, seen) = again.nil? || (again.verdict == [:ok, OK[name]] && seen.count(TOKEN) == 2)
  end
end

RSpec.describe KeycloakSdk::KeycloakClient do
  around do |example|
    WebMock.disable!
    example.run
  ensure
    WebMock.enable!
  end

  let(:spec) { TokenResponseClassSpec }

  describe "token and introspection response error class (token-response-class-divergent)" do
    TokenResponseClassSpec::LANES.each_key do |lane|
      TokenResponseClassSpec.cells(lane).each_key do |cell|
        it TokenResponseClassSpec::Verdicts.label(lane, cell) do
          expect(spec.outcome(lane, cell).verdict).to match(spec::Verdicts.of(lane, cell))
        end
      end
    end

    # D4 — 끝까지 온 응답이면 admin 의 자기 그랜트도 S1 과 같은 계급이다(상태와 무관). 기대표가 아니라 두 레인의 실제
    # 결과를 대조한다.
    it "fails the admin facade's own grant exactly when S1 fails, with the same error class (D4)" do
      diverged = spec::Cells::TOKEN.keys.filter_map do |cell|
        s1 = spec.outcome("S1", cell).verdict.first
        s5 = spec.outcome("S5", cell).verdict.first
        "#{cell}: S1 #{s1}, S5 #{s5}" unless s1 == s5
      end
      expect(diverged).to eq([])
    end

    it "sends no admin request when the admin facade's own grant fails, and exactly one when it succeeds" do
      wrong = spec::Cells::TOKEN.keys.filter_map do |cell|
        out = spec.outcome("S5", cell)
        admin = out.paths.count(spec::USER)
        "#{cell}: #{admin} admin request(s)" unless admin == (out.error ? 0 : 1)
      end
      expect(wrong).to eq([])
    end

    # 성공 상태의 OAuth `error`(등록부 auth-2xx-error-code-divergent) — 실린 토큰은 어디에도 쓰이지 않는다: 세 토큰 레인이 모두
    # 실패하고, admin 요청은 하나도 나가지 않으며, 그 토큰은 오류의 어느 표현에도 없다. 수정 전: B2 는 세 레인 모두 성공했고
    # S5 는 그 토큰을 Bearer 로 admin 요청을 보냈다.
    it "uses nothing from a success-status OAuth error response (success_status_oauth_error)" do
      cells = ["B1 200 success-status OAuth error", "B2 200 success-status OAuth error with a token"]
      used = %w[S1 S2 S5].product(cells).filter_map do |lane, cell|
        out = spec.outcome(lane, cell)
        next "#{lane} #{cell}: no error" unless out.error

        admin = out.paths.count(spec::USER)
        shown = spec.renderings(out.error).any? { |s| s.include?(spec::Cells::B2_ACCESS_TOKEN.b) }
        "#{lane} #{cell}: #{admin} admin request(s) · token shown #{shown}" unless admin.zero? && !shown
      end
      expect(used).to eq([])
    end

    # 성공은 200 하나다(토큰은 RFC 6749 §5.1, introspection 은 SDK 의 규칙 — RFC 7662 §2.2 는 상태를 정하지 않고 그 예와
    # Keycloak 이 200 이다 · 아홉 언어, 등록부 token-success-status-range-divergent). 200 이
    # 아닌 2xx 는 그 레인이 같은 본문의 400 에 내는 판정이다 — 같은 클래스 · 같은 메시지 꼴(상태만 바뀐다), 코드는 본문의
    # `error` 를 400 처럼 싣는다(B1). 토큰도 introspection 결과도 돌려주지 않고, provider 와 admin 은 그 토큰을 캐시하지 않으며
    # (같은 객체의 다음 호출이 토큰 엔드포인트에 다시 묻는다) admin 요청은 나가지 않는다. 400 행이 기준, 200 행이 대조군이다.
    # 수정 전(실측 2026-11-23): 세 그랜트는 201 을 받아들였고, provider · admin(그 토큰으로 요청을 보냈다) · introspection 은
    # 204 밖의 2xx 를 다 받아들였다 — 204 는 빈 본문의 「JSON 객체가 아니다」였다.
    it "non-200 success status fails as the lanes error response" do
      calls = {
        "client_credentials_token" => ->(kc, _) { kc.auth.client_credentials_token.access_token },
        "refresh" => ->(kc, _) { kc.auth.refresh(refresh_token: "rt-1").access_token },
        "exchange_code" => lambda { |kc, _|
          kc.auth.exchange_code(code: "code-1", code_verifier: "v" * 43, redirect_uri: "http://localhost/cb")
            .access_token
        },
        "provider" => ->(_, provider) { provider.access_token },
        "admin" => ->(kc, _) { kc.admin.users.get("u1") },
        "introspect" => ->(kc, _) { kc.auth.introspect("opaque-1").then { |r| [r.active, r.username] } }
      }
      expect(spec::Statuses.wrongs(calls)).to eq([])
    end

    # 토큰 엔드포인트의 404 는 리소스가 없다는 말이 아니다 — NotFoundError 를 「이미 지워졌다」로 처리하는 소비자에게 그것은
    # 지우지 않은 사용자를 지운 것으로 만든다(go #952 · php #1003 의 모양). Ruby 는 이미 AuthError 다 — 그것을 고정한다.
    it "does not read a delete whose token request got a 404 as already gone" do
      server = BodyServer.new(framing: :length)
      server.route(spec::TOKEN) { [404, {}, '{"error":"Realm does not exist"}', 0] }
      expect { described_class.new(spec.config(server.url)).admin.users.delete("u1") }
        .to raise_error(KeycloakSdk::AuthError, "client-credentials token request failed: HTTP 404")
      expect(server.requests.map(&:path)).to eq([spec::TOKEN])
    ensure
      server&.close
    end

    # 새로 AuthError 가 된 칸이 응답 본문 · 하위 예외를 싣지 않는다 — 메시지 · inspect · full_message · 원인 사슬 어디에도.
    it "carries neither the body nor a lower-library exception on the cells that became AuthError" do
      cells = ["r2j 200 HTML typed as JSON", "r8j 400 HTML typed as JSON", "r8u 400 invalid UTF-8 in the error body",
               "r9 200 invalid UTF-8 inside a string"]
      pieces = ["AT-", "<html", "invalid_grant", "invalid_request", "svc", spec::BAD].map(&:b)
      found = spec::LANES.keys.product(cells).filter_map do |lane, cell|
        err = spec.outcome(lane, cell).error
        next "#{lane} #{cell}: no error" unless err

        foreign = spec.chain(err).reject { |n| n.start_with?("KeycloakSdk::") }
        shown = pieces.select { |p| spec.renderings(err).any? { |s| s.include?(p) } }
        "#{lane} #{cell}: lower #{foreign} · shows #{shown}" unless foreign.empty? && shown.empty?
      end
      expect(found).to eq([])
    end
  end
end
