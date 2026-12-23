# frozen_string_literal: true

require "spec_helper"
require_relative "../support/admin_operations" # OPS — 파사드의 공개 연산 전부(완전성은 admin_3xx_response_spec 이 단언한다)
require_relative "../support/body_server"

# 다른 realm 의 admin — `admin.for_realm(realm)`(등록부 audit-1218-extensibility). 바뀌는 것은 경로의 realm 하나다: 네 자원의
# 공개 메서드 전부를 설정한 realm · 다른 realm · 다시 설정한 realm 으로 불러 날 요청을 견준다. 토큰은 설정한 realm 에서 한 번만
# 받는다. 이름은 `Config` 의 realm 과 같은 규칙 · 같은 문구로, 요청 전에 거부한다.
module AdminForRealmSpec
  OTHER = "my realm/é"
  OTHER_BASE = "/admin/realms/my%20realm%2F%C3%A9"
  OPS = Admin3xxSpec::OPS.reject { |op, _| op.start_with?("realms.") }.freeze
  CREATES = %w[users.create clients.create groups.create].freeze
  SERVER = "https://kc.example.com"
  TOKEN_URL = "#{SERVER}/realms/r/protocol/openid-connect/token".freeze
  JSON_TYPE = { "Content-Type" => "application/json" }.freeze

  module_function

  def other(path) = path.sub(Admin3xxSpec::BASE, OTHER_BASE)

  # 토큰은 받을 때마다 다르고, admin 경로 둘(두 realm)은 그 연산의 성공 답이다.
  def server(operation, path)
    server = BodyServer.new(framing: :length)
    grants = 0
    server.route(Admin3xxSpec::TOKEN) do
      [200, {}, { access_token: "tok-#{grants += 1}", token_type: "Bearer", expires_in: 300 }.to_json, 0]
    end
    [path, other(path)].each do |target|
      headers = { "Location" => "#{server.url}#{target}/new-1" }
      server.route(target) { [201, headers, Admin3xxSpec.body(operation), 0] }
    end
    server
  end

  def config(realm: "r")
    KeycloakSdk::Config.new(server_url: SERVER, realm: realm, client_id: "c", client_secret: "sekret-view")
  end

  def grant(token)
    { status: 200, headers: JSON_TYPE, body: { access_token: token, expires_in: 300, token_type: "Bearer" }.to_json }
  end

  def error
    yield
    nil
  rescue StandardError => e
    [e.class, e.message]
  end
end

RSpec.describe KeycloakSdk::Admin::AdminClient do
  let(:spec) { AdminForRealmSpec }

  context "with a real server" do
    around do |example|
      WebMock.disable!
      example.run
    ensure
      WebMock.enable!
    end

    AdminForRealmSpec::OPS.each do |op, (verb, path, call)|
      it "#{op} through the view changes the path realm only", :aggregate_failures do
        server = spec.server(op, path)
        kc = Admin3xxSpec.client(server)
        results = [kc.admin, kc.admin.for_realm(spec::OTHER), kc.admin].map { |admin| call.call(admin) }
        kc.close
        server.close
        grants, admin = server.requests.partition { |r| r.path == Admin3xxSpec::TOKEN }
        expect(admin.map { |r| [r.verb, r.path] }).to eq([[verb, path], [verb, spec.other(path)], [verb, path]])
        expect(admin.map(&:body).uniq.size).to eq(1)
        expect(admin.map { |r| r.headers["authorization"] }).to eq(["Bearer tok-1"] * 3)
        expect(grants.size).to eq(1)
        expect(results.uniq.size).to eq(1)
        expect(results[1]).to eq("new-1") if spec::CREATES.include?(op)
      end
    end
  end

  [nil, "", "  ", ".", "..", "a\xFF"].each do |realm|
    it "refuses #{realm.inspect} as the configuration does, before any request", :aggregate_failures do
      admin = KeycloakSdk::KeycloakClient.new(spec.config).admin
      refused = spec.error { admin.for_realm(realm) }
      expect(refused).to eq(spec.error { spec.config(realm: realm) })
      expect(refused.first).to eq(KeycloakSdk::ConfigError)
      expect(a_request(:any, //)).not_to have_been_made
    end
  end

  it "makes no request until a resource is called and has the realm-bound resources only", :aggregate_failures do
    view = KeycloakSdk::KeycloakClient.new(spec.config).admin.for_realm("other")
    view.users
    expect(a_request(:any, //)).not_to have_been_made
    expect(view.class.public_instance_methods(false)).to match_array(%i[users clients roles groups inspect])
  end

  it "keeps two realms and the client apart when their requests overlap", :aggregate_failures do
    token = stub_request(:post, spec::TOKEN_URL).to_return(spec.grant("AT1"))
    admin = KeycloakSdk::KeycloakClient.new(spec.config).admin
    lock = Mutex.new
    all_in = ConditionVariable.new
    inside = 0
    # 셋이 모두 들어올 때까지 답하지 않는다 — 겹친 요청이다.
    seen = Queue.new
    stub_request(:get, %r{\A#{spec::SERVER}/admin/realms/}).to_return do |request|
      seen << request.uri.path
      lock.synchronize do
        (inside += 1) == 3 ? all_in.broadcast : all_in.wait(lock, 10)
      end
      { status: 200, headers: spec::JSON_TYPE, body: "{}" }
    end
    sources = { "own" => admin, "one" => admin.for_realm("one"), "two" => admin.for_realm("two") }
    sources.map { |tag, source| Thread.new { source.users.get(tag) } }.each { |t| t.join(20) }
    expect(Array.new(seen.size) { seen.pop }).to contain_exactly(
      "/admin/realms/r/users/own", "/admin/realms/one/users/one", "/admin/realms/two/users/two"
    )
    expect(token).to have_been_requested.once
  end

  it "drops the shared token on a 401 through the view", :aggregate_failures do
    grants = stub_request(:post, spec::TOKEN_URL).to_return(spec.grant("AT1"), spec.grant("AT2"))
    stub_request(:get, "#{spec::SERVER}/admin/realms/other/users/u1").to_return(status: 401, body: "")
    served = stub_request(:get, "#{spec::SERVER}/admin/realms/r/users/u1")
             .with(headers: { "Authorization" => "Bearer AT2" })
             .to_return(status: 200, headers: spec::JSON_TYPE, body: "{}")
    admin = KeycloakSdk::KeycloakClient.new(spec.config).admin
    expect(spec.error { admin.for_realm("other").users.get("u1") })
      .to eq([KeycloakSdk::AdminError, "admin request failed: HTTP 401"])
    admin.users.get("u1")
    expect(served).to have_been_requested.once
    expect(grants).to have_been_requested.twice
  end

  it "reads a created id against the view's own collection", :aggregate_failures do
    stub_request(:post, spec::TOKEN_URL).to_return(spec.grant("AT1"))
    users = "#{spec::SERVER}/admin/realms/other/users"
    stub_request(:post, users).to_return({ status: 201, headers: { "Location" => "#{users}/u%201" } },
                                         { status: 201, headers: { "Location" => "#{spec::SERVER}/x/groups/g1" } })
    view = KeycloakSdk::KeycloakClient.new(spec.config).admin.for_realm("other")
    expect(view.users.create({ username: "u" })).to eq("u 1")
    expect(view.users.create({ username: "u" })).to be_nil
  end

  it "prints the realm only" do
    view = KeycloakSdk::KeycloakClient.new(spec.config).admin.for_realm("other")
    expect(view.inspect).to eq('#<KeycloakSdk::Admin::RealmAdmin realm="other">')
  end
end
