# frozen_string_literal: true

require "spec_helper"
require_relative "../support/body_server"

# admin 파사드의 관계 메서드 일곱 — 역할 매핑(realm 직접 매핑만) · 그룹 가입 · 그룹 멤버.
#
#   users.realm_roles · add_realm_roles · remove_realm_roles → GET · POST · DELETE /users/{id}/role-mappings/realm
#   users.groups(**params)                                  → GET /users/{id}/groups
#   users.join_group · leave_group                          → PUT · DELETE /users/{id}/groups/{gid}
#   groups.members(**params)                                → GET /groups/{id}/members
#
# 서버가 받은 **날** 요청 대상과 본문 바이트를 비교한다(BodyServer — WebMock 은 URI 를 정규화한다). 경로의 id 는 다른 파사드
# 메서드처럼 `esc` 를 지나 한 조각이고 "." · ".." 는 토큰도 받기 전에 거부된다. 역할 매핑의 쓰기는 보낸 역할 배열을 JSON 본문으로
# 싣는다 — DELETE 도 실제로 싣는다. 가입 · 탈퇴는 본문이 없다.
module AdminRelationsSpec
  REALM = "r"
  BASE = "/admin/realms/#{REALM}".freeze
  TOKEN = "/realms/#{REALM}/protocol/openid-connect/token".freeze
  ROLE = { "id" => "ro-1", "name" => "admin role" }.freeze
  SEGMENT = "a%2Fb%3Fc%23d%20e%25f"
  REFUSAL = 'admin request failed: a path segment cannot be "." or ".."'

  # 자리 → [동사, 보낼 대상(`{}` 자리에 조각), 부르는 법]. 가입 · 탈퇴는 userId · groupId 두 자리다.
  POSITIONS = {
    "users.realm_roles" => ["GET", "#{BASE}/users/{}/role-mappings/realm", ->(a, v) { a.users.realm_roles(v) }],
    "users.add_realm_roles" => ["POST", "#{BASE}/users/{}/role-mappings/realm",
                                ->(a, v) { a.users.add_realm_roles(v, [ROLE]) }],
    "users.remove_realm_roles" => ["DELETE", "#{BASE}/users/{}/role-mappings/realm",
                                   ->(a, v) { a.users.remove_realm_roles(v, [ROLE]) }],
    "users.groups" => ["GET", "#{BASE}/users/{}/groups", ->(a, v) { a.users.groups(v) }],
    "users.join_group(user_id)" => ["PUT", "#{BASE}/users/{}/groups/g", ->(a, v) { a.users.join_group(v, "g") }],
    "users.join_group(group_id)" => ["PUT", "#{BASE}/users/u/groups/{}", ->(a, v) { a.users.join_group("u", v) }],
    "users.leave_group(user_id)" => ["DELETE", "#{BASE}/users/{}/groups/g", ->(a, v) { a.users.leave_group(v, "g") }],
    "users.leave_group(group_id)" => ["DELETE", "#{BASE}/users/u/groups/{}",
                                      ->(a, v) { a.users.leave_group("u", v) }],
    "groups.members" => ["GET", "#{BASE}/groups/{}/members", ->(a, v) { a.groups.members(v) }]
  }.freeze

  module_function

  # 칸마다 바꿔 끼우는 답 — 서버의 경로 블록이 쥐는 하나의 Hash 다(예제마다 비운다).
  def plan
    @plan ||= {}
  end

  # 서버 하나 · 클라이언트 하나. `plan[:reply]` 가 있으면 admin 경로 전부가 그것으로 답하고, 없으면 GET 은 JSON 배열 200,
  # 그 밖은 204 다.
  def server(plan)
    @server ||= BodyServer.new(framing: :length).tap do |s|
      s.route(TOKEN) { [200, {}, { access_token: "at-rel", token_type: "Bearer", expires_in: 300 }.to_json, 0] }
      paths.each do |path|
        s.route(path) do |req|
          plan[:reply] || (req.verb == "GET" ? [200, {}, '[{"id":"x"}]', 0] : [204, {}, "", 0])
        end
      end
    end
  end

  def paths
    targets = POSITIONS.values.flat_map { |(_, target, _)| [target.sub("{}", SEGMENT), target.sub("{}", "x")] }
    targets + %W[#{BASE}/users/u-1/role-mappings/realm #{BASE}/users/u-1/groups #{BASE}/users/u-1/groups/g-1
                 #{BASE}/users/u-1/groups?first=5&max=10 #{BASE}/groups/g-1/members
                 #{BASE}/groups/g-1/members?first=2&max=3]
  end

  def client(plan)
    @client ||= KeycloakSdk::KeycloakClient.new(
      KeycloakSdk::Config.new(server_url: server(plan).url, realm: REALM, client_id: "c", client_secret: "s")
    )
  end

  def stop
    @client&.close
    @server&.close
    @client = @server = nil
  end

  # 한 호출 — [결과, 그 호출 동안 서버가 받은 admin 요청([동사, 대상, content-type, 본문]), 토큰 요청 수].
  def run(plan, &)
    before = server(plan).requests.size
    result = outcome(plan, &)
    seen = server(plan).requests.drop(before)
    admin = seen.select { |r| r.path.start_with?("/admin") }
                .map { |r| [r.verb, r.path, r.headers["content-type"], r.body.to_s] }
    [result, admin, seen.count { |r| r.path == TOKEN }]
  end

  # 호출의 결과 — 성공이면 [:ok, 값], 실패면 [클래스, 메시지, 상태, 원인]. 하위 예외도 칸의 결과로 적는다.
  def outcome(plan)
    [:ok, yield(client(plan).admin)]
  rescue StandardError => e
    [e.class, e.message, e.respond_to?(:status) ? e.status : nil, e.cause]
  end
end

RSpec.describe KeycloakSdk::Admin::AdminClient, "#users / #groups relation methods" do
  let(:plan) { AdminRelationsSpec.plan }
  let(:spec) { AdminRelationsSpec }
  let(:base) { AdminRelationsSpec::BASE }
  let(:role) { AdminRelationsSpec::ROLE }

  around do |example|
    WebMock.disable!
    example.run
  ensure
    WebMock.enable!
  end

  after(:context) { AdminRelationsSpec.stop } # rubocop:disable RSpec/BeforeAfterAll

  before { plan.clear }

  it "realm_roles GETs the user's direct realm role mappings and returns the array" do
    result, sent, = spec.run(plan) { |a| a.users.realm_roles("u-1") }
    expect([result, sent]).to eq([[:ok, [{ "id" => "x" }]],
                                  [["GET", "#{base}/users/u-1/role-mappings/realm", nil, ""]]])
  end

  it "add_realm_roles POSTs the roles as a JSON array and returns nil" do
    result, sent, = spec.run(plan) { |a| a.users.add_realm_roles("u-1", [role]) }
    expect([result, sent]).to eq([[:ok, nil],
                                  [["POST", "#{base}/users/u-1/role-mappings/realm", "application/json",
                                    [role].to_json]]])
  end

  it "remove_realm_roles DELETEs with the same JSON array actually on the wire and returns nil" do
    result, sent, = spec.run(plan) { |a| a.users.remove_realm_roles("u-1", [role, { name: "b" }]) }
    expect([result, sent]).to eq([[:ok, nil],
                                  [["DELETE", "#{base}/users/u-1/role-mappings/realm", "application/json",
                                    [role, { name: "b" }].to_json]]])
  end

  it "groups sends Keycloak's query parameters as keywords (none by default)" do
    first, sent_first, = spec.run(plan) { |a| a.users.groups("u-1") }
    _, sent_paged, = spec.run(plan) { |a| a.users.groups("u-1", first: 5, max: 10) }
    expect(first).to eq([:ok, [{ "id" => "x" }]])
    expect((sent_first + sent_paged).map { |s| s.first(2) })
      .to eq([["GET", "#{base}/users/u-1/groups"], ["GET", "#{base}/users/u-1/groups?first=5&max=10"]])
  end

  it "join_group PUTs and leave_group DELETEs /users/{id}/groups/{group_id} with no body, both returning nil" do
    joined, sent_join, = spec.run(plan) { |a| a.users.join_group("u-1", "g-1") }
    left, sent_leave, = spec.run(plan) { |a| a.users.leave_group("u-1", "g-1") }
    expect([joined, left]).to eq([[:ok, nil], [:ok, nil]])
    expect((sent_join + sent_leave).map { |s| [s[0], s[1], s[3]] })
      .to eq([["PUT", "#{base}/users/u-1/groups/g-1", ""], ["DELETE", "#{base}/users/u-1/groups/g-1", ""]])
  end

  it "members sends Keycloak's query parameters as keywords and returns the users" do
    first, sent_first, = spec.run(plan) { |a| a.groups.members("g-1") }
    _, sent_paged, = spec.run(plan) { |a| a.groups.members("g-1", first: 2, max: 3) }
    expect(first).to eq([:ok, [{ "id" => "x" }]])
    expect((sent_first + sent_paged).map { |s| s.first(2) })
      .to eq([["GET", "#{base}/groups/g-1/members"], ["GET", "#{base}/groups/g-1/members?first=2&max=3"]])
  end

  AdminRelationsSpec::POSITIONS.each do |name, (verb, target, call)|
    it "#{name}: a value with reserved bytes goes as the one segment #{AdminRelationsSpec::SEGMENT}" do
      result, sent, = spec.run(plan) { |a| call.call(a, "a/b?c#d e%f") }
      expect([result.first, sent.map { |s| s.first(2) }])
        .to eq([:ok, [[verb, target.sub("{}", AdminRelationsSpec::SEGMENT)]]])
    end

    [".", ".."].each do |dot|
      it "#{name}(#{dot.inspect}) is refused before the token or any admin request" do
        result, sent, tokens = spec.run(plan) { |a| call.call(a, dot) }
        expect([result, sent, tokens])
          .to eq([[KeycloakSdk::TransportError, AdminRelationsSpec::REFUSAL, nil, nil], [], 0])
      end
    end

    {
      404 => KeycloakSdk::NotFoundError, 409 => KeycloakSdk::ConflictError,
      403 => KeycloakSdk::ForbiddenError, 500 => KeycloakSdk::AdminError
    }.each do |status, klass|
      it "#{name}: #{status} → #{klass}" do
        plan[:reply] = [status, {}, '{"errorMessage":"boom"}', 0]
        result, sent, = spec.run(plan) { |a| call.call(a, "x") }
        expect([result.first, result[2], sent.map { |s| s.first(2) }])
          .to eq([klass, status, [[verb, target.sub("{}", "x")]]])
      end
    end
  end

  it "a list read whose 2xx is not a JSON array is a TransportError" do
    plan[:reply] = [200, {}, '{"id":"x"}', 0]
    got = [->(a) { a.users.realm_roles("x") }, ->(a) { a.users.groups("x") }, ->(a) { a.groups.members("x") }]
          .map { |call| spec.run(plan) { |a| call.call(a) }.first.first }
    expect(got).to eq([KeycloakSdk::TransportError] * 3)
  end

  it "covers seven methods at nine positions" do
    expect(AdminRelationsSpec::POSITIONS.size).to eq(9)
    expect(AdminRelationsSpec::POSITIONS.keys.map { |k| k.split("(").first }.uniq.size).to eq(7)
  end
end
