# frozen_string_literal: true

require "spec_helper"
require_relative "../support/body_server"

# admin 파사드의 경로 조각 — 묶음 w (봉인 규칙 rule-path-segment).
#
# 호출자 값(id · 역할 이름 · realm 이름)을 경로에 넣는 열다섯 메서드(get · update · delete × users · clients · groups ·
# roles · realms):
#  (a) "." · ".." 는 요청을 보내기 전에 거부한다 — TransportError, 문구 'admin request failed: a path segment cannot be "."
#      or ".."', 원인 없음. 고치기 전에는 Faraday 가 경로를 base_url 에 대해 풀어(URI 병합의 점 조각 제거)
#      `users.delete("..")` 가 `DELETE /admin/realms/<realm>/` 로 나갔고, Keycloak 26.6 은 그것에 204 로 답하며 realm 을 지웠다.
#  (b) 그 밖의 값은 한 조각이다 — UTF-8 바이트 중 unreserved(A-Z a-z 0-9 - . _ ~) 밖은 전부 대문자 %XX.
# 서버가 받은 **날** 요청 대상(요청 줄 그대로 — BodyServer)을 비교한다. WebMock 은 URI 를 정규화해 비교하므로 바로 이 결함을 숨긴다.
module AdminPathSegmentSpec
  REALM = "r"
  TOKEN = "/realms/#{REALM}/protocol/openid-connect/token".freeze
  REFUSAL = 'admin request failed: a path segment cannot be "." or ".."'

  # 값 → 보내야 할 조각.
  ENCODED = {
    "a/b?c#d e%f" => "a%2Fb%3Fc%23d%20e%25f",
    "é" => "%C3%A9",
    "x\\..\\.." => "x%5C..%5C..",
    ".%2E" => ".%252E",
    "%2E%2E" => "%252E%252E",
    ";" => "%3B",
    "..." => "..."
  }.freeze

  # 메서드 → [동사, 조각 앞의 경로, 부르는 법(update 는 가장 작은 표현)].
  METHODS = {
    "users.get" => ["GET", "/admin/realms/#{REALM}/users/", ->(a, v) { a.users.get(v) }],
    "users.update" => ["PUT", "/admin/realms/#{REALM}/users/", ->(a, v) { a.users.update(v, {}) }],
    "users.delete" => ["DELETE", "/admin/realms/#{REALM}/users/", ->(a, v) { a.users.delete(v) }],
    "clients.get" => ["GET", "/admin/realms/#{REALM}/clients/", ->(a, v) { a.clients.get(v) }],
    "clients.update" => ["PUT", "/admin/realms/#{REALM}/clients/", ->(a, v) { a.clients.update(v, {}) }],
    "clients.delete" => ["DELETE", "/admin/realms/#{REALM}/clients/", ->(a, v) { a.clients.delete(v) }],
    "groups.get" => ["GET", "/admin/realms/#{REALM}/groups/", ->(a, v) { a.groups.get(v) }],
    "groups.update" => ["PUT", "/admin/realms/#{REALM}/groups/", ->(a, v) { a.groups.update(v, {}) }],
    "groups.delete" => ["DELETE", "/admin/realms/#{REALM}/groups/", ->(a, v) { a.groups.delete(v) }],
    "roles.get" => ["GET", "/admin/realms/#{REALM}/roles/", ->(a, v) { a.roles.get(v) }],
    "roles.update" => ["PUT", "/admin/realms/#{REALM}/roles/", ->(a, v) { a.roles.update(v, {}) }],
    "roles.delete" => ["DELETE", "/admin/realms/#{REALM}/roles/", ->(a, v) { a.roles.delete(v) }],
    "realms.get" => ["GET", "/admin/realms/", ->(a, v) { a.realms.get(v) }],
    "realms.update" => ["PUT", "/admin/realms/", ->(a, v) { a.realms.update(v, {}) }],
    "realms.delete" => ["DELETE", "/admin/realms/", ->(a, v) { a.realms.delete(v) }]
  }.freeze

  module_function

  # 서버 하나 · 클라이언트 하나로 칸 전부를 돈다(토큰은 한 번 받는다). 기대 경로마다 GET 은 JSON 객체 200, 그 밖은 204 —
  # 그 밖의 경로는 BodyServer 의 404 다(받은 요청은 그대로 기록된다).
  def server
    @server ||= BodyServer.new(framing: :length).tap do |s|
      s.route(TOKEN) { [200, {}, { access_token: "at-path", token_type: "Bearer", expires_in: 300 }.to_json, 0] }
      METHODS.each_value do |(_, prefix, _)|
        ENCODED.each_value do |segment|
          s.route("#{prefix}#{segment}") { |req| req.verb == "GET" ? [200, {}, '{"id":"x"}', 0] : [204, {}, "", 0] }
        end
      end
    end
  end

  def client
    @client ||= KeycloakSdk::KeycloakClient.new(
      KeycloakSdk::Config.new(server_url: server.url, realm: REALM, client_id: "c", client_secret: "s")
    )
  end

  def stop
    @client&.close
    @server&.close
    @client = @server = nil
  end

  # 한 호출의 결과 — [결과, 원인, 그 호출 동안 서버가 받은 admin 요청]. 하위 예외도 칸의 결과로 적는다.
  def outcome(call)
    before = server.requests.size
    result =
      begin
        call.call(client.admin)
        [:ok, nil]
      rescue StandardError => e
        [[e.class, e.message], e.cause]
      end
    sent = server.requests.drop(before).filter_map { |r| "#{r.verb} #{r.path}" if r.path.start_with?("/admin") }
    [*result, sent]
  end
end

RSpec.describe KeycloakSdk::Admin::AdminClient, "#users / #clients / #groups / #roles / #realms path segments" do
  around do |example|
    WebMock.disable!
    example.run
  ensure
    WebMock.enable!
  end

  # 서버와 클라이언트를 닫기만 한다 — 칸마다 그 호출 동안 받은 요청만 세므로 예제 사이로 새는 상태가 없다.
  after(:context) { AdminPathSegmentSpec.stop } # rubocop:disable RSpec/BeforeAfterAll

  AdminPathSegmentSpec::METHODS.each do |name, (verb, prefix, call)|
    [".", ".."].each do |value|
      it "#{name}(#{value.inspect}) is refused before any admin request" do
        result, cause, sent = AdminPathSegmentSpec.outcome(->(a) { call.call(a, value) })
        expect([result, cause, sent]).to eq(
          [[KeycloakSdk::TransportError, AdminPathSegmentSpec::REFUSAL], nil, []]
        )
      end
    end

    AdminPathSegmentSpec::ENCODED.each do |value, segment|
      it "#{name}(#{value.inspect}) goes as the one segment #{segment}" do
        result, _cause, sent = AdminPathSegmentSpec.outcome(->(a) { call.call(a, value) })
        expect([result, sent]).to eq([:ok, ["#{verb} #{prefix}#{segment}"]])
      end
    end
  end

  it "covers fifteen methods with two refused and seven encoded values" do
    expect([AdminPathSegmentSpec::METHODS.size, AdminPathSegmentSpec::ENCODED.size]).to eq([15, 7])
  end
end
