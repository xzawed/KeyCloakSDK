# frozen_string_literal: true

require "spec_helper"
require_relative "../support/body_server"

# admin 파사드의 클라이언트 역할 · 클라이언트 시크릿 · 사용자 자격 증명과 세션 — 열다섯 메서드. 그리고 역할 매핑 쓰기 넷
# (realm · client × add · remove)의 빈 목록 규칙.
#
# 서버가 받은 **날** 요청 대상과 본문 바이트를 비교한다(BodyServer — WebMock 은 URI 를 정규화한다). id 를 넣는 자리마다 한 행
# (스물둘)이고 각 자리는 `esc` 를 지난 한 조각이다. "." · ".." 는 토큰도 받기 전에 거부된다.
#
# ⚠️ 빈 목록 규칙(Keycloak 26.6 실측): `DELETE …/role-mappings/…` 는 본문 `[]` 에 아무것도 지우지 않지만, 본문이 `null` 이거나
# 없으면 그 사용자의 매핑을 **전부** 지우고 204 로 답한다. 그래서 빈 Array 는 글자 그대로 `[]` 로 가고 nil 은 토큰도 받기 전에
# 거부된다.
module AdminClientRolesCredentialsSpec
  REALM = "r"
  BASE = "/admin/realms/#{REALM}".freeze
  TOKEN = "/realms/#{REALM}/protocol/openid-connect/token".freeze
  ROLE = { "id" => "ro-1", "name" => "client role" }.freeze
  VALUE = "a/b?c#d e%f"
  SEGMENT = "a%2Fb%3Fc%23d%20e%25f"
  DOT = 'admin request failed: a path segment cannot be "." or ".."'
  UNENCODABLE = "admin request failed: a path segment has no valid UTF-8 encoding"
  PASSWORD = "not-a-real-password"
  SECRET = "not-a-real-secret"
  PASSWORD_BODY = %({"type":"password","value":"#{PASSWORD}","temporary":true}).freeze
  ROLES_BODY = [ROLE].to_json.freeze
  LIST = [{ "id" => "x" }].freeze
  SECRET_REP = { "type" => "secret", "value" => SECRET }.freeze

  # 자리 → [동사, 보낼 대상(`{}` 자리에 조각), 본문("" 는 본문 없음), 성공 값, 부르는 법].
  POSITIONS = {
    "clients.roles" => ["GET", "clients/{}/roles", "", LIST, ->(a, v) { a.clients.roles(v) }],
    "clients.get_role(client_uuid)" => ["GET", "clients/{}/roles/n", "", ROLE, ->(a, v) { a.clients.get_role(v, "n") }],
    "clients.get_role(name)" => ["GET", "clients/c/roles/{}", "", ROLE, ->(a, v) { a.clients.get_role("c", v) }],
    "clients.create_role" => ["POST", "clients/{}/roles", '{"name":"n"}', nil,
                              ->(a, v) { a.clients.create_role(v, { name: "n" }) }],
    "clients.update_role(client_uuid)" => ["PUT", "clients/{}/roles/old", '{"name":"new"}', nil,
                                           ->(a, v) { a.clients.update_role(v, "old", { name: "new" }) }],
    "clients.update_role(current_name)" => ["PUT", "clients/c/roles/{}", '{"name":"new"}', nil,
                                            ->(a, v) { a.clients.update_role("c", v, { name: "new" }) }],
    "clients.delete_role(client_uuid)" => ["DELETE", "clients/{}/roles/n", "", nil,
                                           ->(a, v) { a.clients.delete_role(v, "n") }],
    "clients.delete_role(name)" => ["DELETE", "clients/c/roles/{}", "", nil,
                                    ->(a, v) { a.clients.delete_role("c", v) }],
    "clients.get_secret" => ["GET", "clients/{}/client-secret", "", SECRET_REP, ->(a, v) { a.clients.get_secret(v) }],
    "clients.regenerate_secret" => ["POST", "clients/{}/client-secret", "", SECRET_REP,
                                    ->(a, v) { a.clients.regenerate_secret(v) }],
    "users.client_roles(user_id)" => ["GET", "users/{}/role-mappings/clients/c", "", LIST,
                                      ->(a, v) { a.users.client_roles(v, "c") }],
    "users.client_roles(client_uuid)" => ["GET", "users/u/role-mappings/clients/{}", "", LIST,
                                          ->(a, v) { a.users.client_roles("u", v) }],
    "users.add_client_roles(user_id)" => ["POST", "users/{}/role-mappings/clients/c", ROLES_BODY, nil,
                                          ->(a, v) { a.users.add_client_roles(v, "c", [ROLE]) }],
    "users.add_client_roles(client_uuid)" => ["POST", "users/u/role-mappings/clients/{}", ROLES_BODY, nil,
                                              ->(a, v) { a.users.add_client_roles("u", v, [ROLE]) }],
    "users.remove_client_roles(user_id)" => ["DELETE", "users/{}/role-mappings/clients/c", ROLES_BODY, nil,
                                             ->(a, v) { a.users.remove_client_roles(v, "c", [ROLE]) }],
    "users.remove_client_roles(client_uuid)" => ["DELETE", "users/u/role-mappings/clients/{}", ROLES_BODY, nil,
                                                 ->(a, v) { a.users.remove_client_roles("u", v, [ROLE]) }],
    "users.reset_password" => ["PUT", "users/{}/reset-password", PASSWORD_BODY, nil,
                               ->(a, v) { a.users.reset_password(v, PASSWORD, temporary: true) }],
    "users.credentials" => ["GET", "users/{}/credentials", "", LIST, ->(a, v) { a.users.credentials(v) }],
    "users.delete_credential(user_id)" => ["DELETE", "users/{}/credentials/cr", "", nil,
                                           ->(a, v) { a.users.delete_credential(v, "cr") }],
    "users.delete_credential(credential_id)" => ["DELETE", "users/u/credentials/{}", "", nil,
                                                 ->(a, v) { a.users.delete_credential("u", v) }],
    "users.sessions" => ["GET", "users/{}/sessions", "", LIST, ->(a, v) { a.users.sessions(v) }],
    "users.logout" => ["POST", "users/{}/logout", "", nil, ->(a, v) { a.users.logout(v) }]
  }.freeze

  # 역할 매핑 쓰기 넷 → [동사, 대상, 부르는 법].
  WRITES = {
    "add_realm_roles" => ["POST", "users/x/role-mappings/realm", ->(a, r) { a.users.add_realm_roles("x", r) }],
    "remove_realm_roles" => ["DELETE", "users/x/role-mappings/realm", ->(a, r) { a.users.remove_realm_roles("x", r) }],
    "add_client_roles" => ["POST", "users/x/role-mappings/clients/c",
                           ->(a, r) { a.users.add_client_roles("x", "c", r) }],
    "remove_client_roles" => ["DELETE", "users/x/role-mappings/clients/c",
                              ->(a, r) { a.users.remove_client_roles("x", "c", r) }]
  }.freeze
end

# 위 표를 도는 서버 하나 · 클라이언트 하나 — `plan[:reply]` 가 있으면 admin 경로 전부가 그것으로 답하고, 없으면 그 요청의 성공이다.
module AdminClientRolesCredentialsScene
  SPEC = AdminClientRolesCredentialsSpec

  module_function

  def plan
    @plan ||= {}
  end

  def server
    @server ||= BodyServer.new(framing: :length).tap do |s|
      s.route(SPEC::TOKEN) { [200, {}, { access_token: "at-crc", token_type: "Bearer", expires_in: 300 }.to_json, 0] }
      paths.each { |path| s.route("#{SPEC::BASE}/#{path}") { |req| plan[:reply] || success(req) } }
    end
  end

  def paths
    targets = SPEC::POSITIONS.values.flat_map do |(_, target, *)|
      [target.sub("{}", SPEC::SEGMENT), target.sub("{}", "x")]
    end
    targets + SPEC::WRITES.values.map { |(_, target, _)| target } +
      %w[clients/x/roles?first=5&max=10 users/U%201/role-mappings/clients/C%202 users/U%201/credentials/K%202
         clients/C%201/roles/N%202]
  end

  def success(req)
    return [200, {}, SPEC::SECRET_REP.to_json, 0] if req.path.end_with?("/client-secret")
    return [204, {}, "", 0] unless req.verb == "GET"

    [200, {}, (req.path.match?(%r{/clients/[^/]+/roles/}) ? SPEC::ROLE : SPEC::LIST).to_json, 0]
  end

  def client
    @client ||= KeycloakSdk::KeycloakClient.new(
      KeycloakSdk::Config.new(server_url: server.url, realm: SPEC::REALM, client_id: "c", client_secret: "s")
    )
  end

  def stop
    @client&.close
    @server&.close
    @client = @server = nil
  end

  # 한 호출 — [값 또는 예외, 그 호출의 admin 요청([동사, 대상, content-type, content-length, 본문]), 토큰 요청 수].
  def run
    before = server.requests.size
    result = begin
      yield(client.admin)
    rescue StandardError => e
      e
    end
    seen = server.requests.drop(before)
    [result, seen.select { |r| r.path.start_with?("/admin") }.map { |r| wire(r) },
     seen.count { |r| r.path == SPEC::TOKEN }]
  end

  def wire(req)
    [req.verb, req.path.delete_prefix("#{SPEC::BASE}/"), req.headers["content-type"], req.headers["content-length"],
     req.body.to_s]
  end

  # 보내야 할 와이어 — 본문이 없으면 Content-Type 도 없고, 길이는 POST 만 0 을 알린다(net-http).
  def wanted(verb, target, body)
    return [verb, target, "application/json", body.bytesize.to_s, body] unless body.empty?

    [verb, target, nil, verb == "POST" ? "0" : nil, ""]
  end

  # 오류가 드러내는 모든 글 — 메시지 · inspect · full_message · 인스턴스 변수, 원인 사슬까지.
  def exposed(error)
    texts = []
    while error
      ivars = error.instance_variables.map { |v| error.instance_variable_get(v).inspect }
      texts.push(error.message, error.inspect, error.full_message(highlight: false), error.detailed_message, *ivars)
      error = error.cause
    end
    texts.join("\n")
  end
end

RSpec.describe KeycloakSdk::Admin::AdminClient, "#clients / #users client roles, secrets, credentials and sessions" do
  let(:spec) { AdminClientRolesCredentialsSpec }
  let(:scene) { AdminClientRolesCredentialsScene }

  around do |example|
    WebMock.disable!
    example.run
  ensure
    WebMock.enable!
  end

  after(:context) { AdminClientRolesCredentialsScene.stop } # rubocop:disable RSpec/BeforeAfterAll

  before { scene.plan.clear }

  AdminClientRolesCredentialsSpec::POSITIONS.each do |name, (verb, target, body, value, call)|
    it "#{name} sends #{verb} #{target} with the value as one segment and returns its result" do
      result, sent, = scene.run { |a| call.call(a, spec::VALUE) }
      expect(result).to eq(value)
      expect(sent).to eq([scene.wanted(verb, target.sub("{}", spec::SEGMENT), body)])
    end

    { "." => "DOT", ".." => "DOT", "\xFF" => "UNENCODABLE" }.each do |bad, message|
      it "#{name}(#{bad.inspect}) is refused before the token or any admin request" do
        error, sent, tokens = scene.run { |a| call.call(a, bad) }
        expect([error.class, error.message, error.cause, sent, tokens])
          .to eq([KeycloakSdk::TransportError, spec.const_get(message), nil, [], 0])
      end
    end

    {
      404 => KeycloakSdk::NotFoundError, 409 => KeycloakSdk::ConflictError,
      403 => KeycloakSdk::ForbiddenError, 500 => KeycloakSdk::AdminError
    }.each do |status, klass|
      it "#{name}: #{status} → #{klass}" do
        scene.plan[:reply] = [status, {}, '{"errorMessage":"boom"}', 0]
        error, sent, = scene.run { |a| call.call(a, "x") }
        expect([error.class, error.status, sent.size]).to eq([klass, status, 1])
      end
    end
  end

  it "puts the two ids of a path in argument order" do
    _, sent, = scene.run do |a|
      a.users.client_roles("U 1", "C 2")
      a.users.add_client_roles("U 1", "C 2", [])
      a.users.remove_client_roles("U 1", "C 2", [])
      a.users.delete_credential("U 1", "K 2")
      a.clients.get_role("C 1", "N 2")
      a.clients.update_role("C 1", "N 2", {})
      a.clients.delete_role("C 1", "N 2")
    end
    mapping = "users/U%201/role-mappings/clients/C%202"
    role = "clients/C%201/roles/N%202"
    expect(sent.map { |s| s.first(2) })
      .to eq([["GET", mapping], ["POST", mapping], ["DELETE", mapping], ["DELETE", "users/U%201/credentials/K%202"],
              ["GET", role], ["PUT", role], ["DELETE", role]])
  end

  it "clients.roles sends Keycloak's query parameters as keywords" do
    _, sent, = scene.run { |a| a.clients.roles("x", first: 5, max: 10) }
    expect(sent.map { |s| s.first(2) }).to eq([["GET", "clients/x/roles?first=5&max=10"]])
  end

  it "reset_password sends temporary as given and has no default for it" do
    _, sent, = scene.run { |a| a.users.reset_password("x", spec::PASSWORD, temporary: false) }
    expect(sent.map(&:last)).to eq([spec::PASSWORD_BODY.sub("true", "false")])
    expect { scene.client.admin.users.reset_password("x", spec::PASSWORD) }.to raise_error(ArgumentError, /temporary/)
  end

  it "get_secret returns a public client's representation without a value as it is" do
    scene.plan[:reply] = [200, {}, '{"type":"secret"}', 0]
    result, = scene.run { |a| a.clients.get_secret("x") }
    expect(result).to eq({ "type" => "secret" })
  end

  it "covers fifteen methods at twenty-two positions" do
    expect(spec::POSITIONS.size).to eq(22)
    expect(spec::POSITIONS.keys.map { |k| k.split("(").first }.uniq.size).to eq(15)
  end

  # 2xx 본문을 읽는 일곱 — 모양이 아니거나 JSON 이 아니면 전송 오류다.
  %w[clients.roles clients.get_role(name) clients.get_secret clients.regenerate_secret users.client_roles(user_id)
     users.credentials users.sessions].each do |name|
    list = AdminClientRolesCredentialsSpec::POSITIONS.fetch(name)[3].is_a?(Array)
    [list ? '{"id":"x"}' : '[{"id":"x"}]', "null", "[1]", '"s"', '{"id":', ""].each do |body|
      it "#{name}: a 200 with #{body.inspect} is a TransportError" do
        scene.plan[:reply] = [200, {}, body, 0]
        error, = scene.run { |a| spec::POSITIONS.fetch(name).last.call(a, "x") }
        expect(error).to be_a(KeycloakSdk::TransportError)
      end
    end
  end

  AdminClientRolesCredentialsSpec::WRITES.each do |name, (verb, target, call)|
    it "#{name}([]) puts the literal body [] on the wire" do
      result, sent, = scene.run { |a| call.call(a, []) }
      expect([result, sent]).to eq([nil, [[verb, target, "application/json", "2", "[]"]]])
    end

    it "#{name}(nil) is refused before the token or any admin request" do
      error, sent, tokens = scene.run { |a| call.call(a, nil) }
      expect([error.class, error.message, error.cause, sent, tokens])
        .to eq([KeycloakSdk::TransportError, "role list is null", nil, [], 0])
    end

    # A blank String went out as a request without a body, and "null" is JSON's nil: Keycloak removes every mapping
    # for both.
    ["", " \r\n", "null", " null "].each do |blank|
      it "#{name}(#{blank.inspect}) is refused as nil is" do
        error, sent, tokens = scene.run { |a| call.call(a, blank) }
        expect([error.class, error.message, error.cause, sent, tokens])
          .to eq([KeycloakSdk::TransportError, "role list is null", nil, [], 0])
      end
    end

    it "#{name}: an already serialized list goes out as it is" do
      result, sent, = scene.run { |a| call.call(a, "[]") }
      expect(result).to be_nil
      expect(sent.map(&:last)).to eq(["[]"])
    end
  end

  # 비밀번호와 시크릿은 오류에 실리지 않는다.
  {
    "a password policy refusal" =>
      [400, '{"error":"invalidPasswordMinLengthMessage","error_description":"Invalid password: minimum length 8."}'],
    "a 500 that echoes the password in error" => [500, %({"error":"bad #{AdminClientRolesCredentialsSpec::PASSWORD}"})],
    "a 500 that echoes the request body" => [500, AdminClientRolesCredentialsSpec::PASSWORD_BODY],
    "a 500 that echoes the password as malformed JSON" => [500, %({"error":"#{AdminClientRolesCredentialsSpec::PASSWORD})]
  }.each do |what, (status, body)|
    it "reset_password: #{what} leaves the password out of the error" do
      scene.plan[:reply] = [status, {}, body, 0]
      error, = scene.run { |a| a.users.reset_password("x", spec::PASSWORD, temporary: true) }
      expect([error.class, error.status]).to eq([KeycloakSdk::AdminError, status])
      expect(scene.exposed(error)).not_to include(spec::PASSWORD)
    end
  end

  %i[get_secret regenerate_secret].each do |meth|
    it "#{meth}: a 200 with truncated JSON leaves the secret out of the error" do
      scene.plan[:reply] = [200, {}, %({"type":"secret","value":"#{spec::SECRET}"), 0]
      error, = scene.run { |a| a.clients.public_send(meth, "x") }
      expect(error).to be_a(KeycloakSdk::TransportError)
      expect(scene.exposed(error)).not_to include(spec::SECRET)
    end
  end
end
