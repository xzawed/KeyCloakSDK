# frozen_string_literal: true

require "keycloak_sdk"
require_relative "body_server"

# 파사드의 공개 admin 연산 전부 — 연산마다 [동사, 경로, 부르는 법]. `admin_3xx_response_spec` 의 `covers every public` 가 이 표의
# 완전성을 지키고, `admin_for_realm_spec` 이 같은 표를 다른 realm 으로 돈다.
module Admin3xxSpec
  REALM = "r"
  BASE = "/admin/realms/#{REALM}".freeze
  TOKEN = "/realms/#{REALM}/protocol/openid-connect/token".freeze
  STATUSES = [300, 302, 399].freeze

  # 리소스마다 성공 본문의 representation.
  REPS = {
    "users" => { id: "u1", username: "alice", enabled: true },
    "clients" => { id: "c1", clientId: "c" },
    "groups" => { id: "g1", name: "g", path: "/g" },
    "roles" => { id: "ro1", name: "ro" },
    "realms" => { id: "re", realm: "re", enabled: true }
  }.freeze

  # 연산 → [동사, 경로, 부르는 법]
  OPS = {
    "users.create" => ["POST", "#{BASE}/users", ->(a) { a.users.create(username: "alice") }],
    "users.get" => ["GET", "#{BASE}/users/u1", ->(a) { a.users.get("u1") }],
    "users.list" => ["GET", "#{BASE}/users", ->(a) { a.users.list }],
    "users.find_by_username" => ["GET", "#{BASE}/users?exact=true&first=0&max=2&username=a+b%2Fc",
                                 ->(a) { a.users.find_by_username("a b/c") }],
    "users.update" => ["PUT", "#{BASE}/users/u1", ->(a) { a.users.update("u1", username: "alice") }],
    "users.delete" => ["DELETE", "#{BASE}/users/u1", ->(a) { a.users.delete("u1") }],
    "users.realm_roles" => ["GET", "#{BASE}/users/u1/role-mappings/realm", ->(a) { a.users.realm_roles("u1") }],
    "users.add_realm_roles" => ["POST", "#{BASE}/users/u1/role-mappings/realm",
                                ->(a) { a.users.add_realm_roles("u1", [{ id: "ro1", name: "ro" }]) }],
    "users.remove_realm_roles" => ["DELETE", "#{BASE}/users/u1/role-mappings/realm",
                                   ->(a) { a.users.remove_realm_roles("u1", [{ id: "ro1", name: "ro" }]) }],
    "users.groups" => ["GET", "#{BASE}/users/u1/groups", ->(a) { a.users.groups("u1") }],
    "users.join_group" => ["PUT", "#{BASE}/users/u1/groups/g1", ->(a) { a.users.join_group("u1", "g1") }],
    "users.leave_group" => ["DELETE", "#{BASE}/users/u1/groups/g1", ->(a) { a.users.leave_group("u1", "g1") }],
    "users.client_roles" => ["GET", "#{BASE}/users/u1/role-mappings/clients/c1",
                             ->(a) { a.users.client_roles("u1", "c1") }],
    "users.add_client_roles" => ["POST", "#{BASE}/users/u1/role-mappings/clients/c1",
                                 ->(a) { a.users.add_client_roles("u1", "c1", [{ id: "ro1", name: "ro" }]) }],
    "users.remove_client_roles" => ["DELETE", "#{BASE}/users/u1/role-mappings/clients/c1",
                                    ->(a) { a.users.remove_client_roles("u1", "c1", [{ id: "ro1", name: "ro" }]) }],
    "users.reset_password" => ["PUT", "#{BASE}/users/u1/reset-password",
                               ->(a) { a.users.reset_password("u1", "not-a-real-password", temporary: true) }],
    "users.credentials" => ["GET", "#{BASE}/users/u1/credentials", ->(a) { a.users.credentials("u1") }],
    "users.delete_credential" => ["DELETE", "#{BASE}/users/u1/credentials/cr1",
                                  ->(a) { a.users.delete_credential("u1", "cr1") }],
    "users.sessions" => ["GET", "#{BASE}/users/u1/sessions", ->(a) { a.users.sessions("u1") }],
    "users.logout" => ["POST", "#{BASE}/users/u1/logout", ->(a) { a.users.logout("u1") }],
    "clients.create" => ["POST", "#{BASE}/clients", ->(a) { a.clients.create(clientId: "c") }],
    "clients.get" => ["GET", "#{BASE}/clients/c1", ->(a) { a.clients.get("c1") }],
    "clients.list" => ["GET", "#{BASE}/clients", ->(a) { a.clients.list }],
    "clients.update" => ["PUT", "#{BASE}/clients/c1", ->(a) { a.clients.update("c1", clientId: "c") }],
    "clients.delete" => ["DELETE", "#{BASE}/clients/c1", ->(a) { a.clients.delete("c1") }],
    "clients.roles" => ["GET", "#{BASE}/clients/c1/roles", ->(a) { a.clients.roles("c1") }],
    "clients.get_role" => ["GET", "#{BASE}/clients/c1/roles/ro", ->(a) { a.clients.get_role("c1", "ro") }],
    "clients.create_role" => ["POST", "#{BASE}/clients/c1/roles", ->(a) { a.clients.create_role("c1", name: "ro") }],
    "clients.update_role" => ["PUT", "#{BASE}/clients/c1/roles/ro", ->(a) { a.clients.update_role("c1", "ro", {}) }],
    "clients.delete_role" => ["DELETE", "#{BASE}/clients/c1/roles/ro", ->(a) { a.clients.delete_role("c1", "ro") }],
    "clients.get_secret" => ["GET", "#{BASE}/clients/c1/client-secret", ->(a) { a.clients.get_secret("c1") }],
    "clients.regenerate_secret" => ["POST", "#{BASE}/clients/c1/client-secret",
                                    ->(a) { a.clients.regenerate_secret("c1") }],
    "groups.create" => ["POST", "#{BASE}/groups", ->(a) { a.groups.create(name: "g") }],
    "groups.get" => ["GET", "#{BASE}/groups/g1", ->(a) { a.groups.get("g1") }],
    "groups.list" => ["GET", "#{BASE}/groups", ->(a) { a.groups.list }],
    "groups.update" => ["PUT", "#{BASE}/groups/g1", ->(a) { a.groups.update("g1", name: "g") }],
    "groups.delete" => ["DELETE", "#{BASE}/groups/g1", ->(a) { a.groups.delete("g1") }],
    "groups.members" => ["GET", "#{BASE}/groups/g1/members", ->(a) { a.groups.members("g1") }],
    "roles.create" => ["POST", "#{BASE}/roles", ->(a) { a.roles.create(name: "ro") }],
    "roles.get" => ["GET", "#{BASE}/roles/ro", ->(a) { a.roles.get("ro") }],
    "roles.list" => ["GET", "#{BASE}/roles", ->(a) { a.roles.list }],
    "roles.update" => ["PUT", "#{BASE}/roles/ro", ->(a) { a.roles.update("ro", name: "ro") }],
    "roles.delete" => ["DELETE", "#{BASE}/roles/ro", ->(a) { a.roles.delete("ro") }],
    "realms.create" => ["POST", "/admin/realms", ->(a) { a.realms.create(realm: "re") }],
    "realms.get" => ["GET", "/admin/realms/re", ->(a) { a.realms.get("re") }],
    "realms.list" => ["GET", "/admin/realms", ->(a) { a.realms.list }],
    "realms.update" => ["PUT", "/admin/realms/re", ->(a) { a.realms.update("re", realm: "re") }],
    "realms.delete" => ["DELETE", "/admin/realms/re", ->(a) { a.realms.delete("re") }]
  }.freeze

  # 성공 본문이 배열인 연산 — 나머지는 객체다.
  LISTS = %w[users.list users.find_by_username users.realm_roles users.client_roles users.groups users.credentials
             users.sessions clients.list clients.roles groups.list groups.members roles.list realms.list].freeze

  RESOURCES = {
    "users" => KeycloakSdk::Admin::Users,
    "clients" => KeycloakSdk::Admin::Clients,
    "groups" => KeycloakSdk::Admin::Groups,
    "roles" => KeycloakSdk::Admin::Roles,
    "realms" => KeycloakSdk::Admin::Realms
  }.freeze

  module_function

  def body(operation)
    rep = REPS.fetch(operation.split(".").first)
    (LISTS.include?(operation) ? [rep] : rep).to_json
  end

  # 토큰 엔드포인트는 정상으로, 그 연산의 경로는 정한 3xx(Location 없음)와 본문으로 답한다.
  def server(status, path, body)
    server = BodyServer.new(framing: :length)
    server.route(TOKEN) { [200, {}, { access_token: "at-3xx", token_type: "Bearer", expires_in: 300 }.to_json, 0] }
    server.route(path) { [status, {}, body, 0] }
    server
  end

  def client(server)
    KeycloakSdk::KeycloakClient.new(
      KeycloakSdk::Config.new(server_url: server.url, realm: REALM, client_id: "c", client_secret: "s")
    )
  end

  # SDK 오류가 아닌 것(새어 나온 하위 예외)도 칸의 결과로 적는다 — rspec 오류가 아니라 실패한 칸이다.
  def outcome
    [:ok, yield]
  rescue StandardError => e
    [e.class, e.respond_to?(:status) ? e.status : nil, e.message]
  end
end
