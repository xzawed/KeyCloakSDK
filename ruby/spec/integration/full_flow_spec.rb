# frozen_string_literal: true

require "spec_helper"
require "net/http"
require "json"
require "securerandom"
require_relative "../support/keycloak_container"

RSpec.describe "Keycloak full flow", :integration do
  before(:all) do
    WebMock.allow_net_connect! # 통합에서는 실네트워크 허용
    # 컨테이너는 통합 스펙 파일들이 나눠 쓴다(정리는 support 의 after(:suite)).
    @base = KeycloakContainer.shared_base_url(fixtures_dir: File.expand_path("../fixtures", __dir__))
  end

  after(:all) do
    WebMock.disable_net_connect!(allow_localhost: false)
  end

  let(:config) do
    KeycloakSdk::Config.new(server_url: @base, realm: "it-realm",
                            client_id: "it-client", client_secret: "it-secret")
  end
  let(:client) { KeycloakSdk::KeycloakClient.new(config) }

  it "runs client-credentials -> validate -> introspect -> CRUD -> realm CRUD -> raw -> NotFound" do
    # 1) client-credentials 토큰 + 강화 검증(다중 aud 수용 — realm fixture의 audience mapper가 it-client를 aud에 포함)
    token = client.auth.client_credentials_token
    expect(token.access_token).to be_a(String)
    validated = client.auth.validate(token.access_token)
    expect(validated.issuer).to eq("#{@base}/realms/it-realm")
    expect(validated.audience).to include("it-client")

    # 2) introspection
    intro = client.auth.introspect(token.access_token)
    expect(intro.active?).to be(true)

    # 2b) AuthClient 를 TokenProvider 로 — 소비자가 쓸 수 있는 공개 구현(무캐시 · 매 호출 새 부여). 그 토큰이 실서버에서 활성이다.
    via_provider = client.auth.access_token
    expect(client.auth.introspect(via_provider).active?).to be(true)
    expect(client.auth.access_token).not_to eq(via_provider) # 무캐시 — 둘째 호출은 새 부여다

    # 3) user CRUD (realm fixture에 이미 "alice"가 시딩되어 있으므로 충돌을 피해 고유 사용자명 사용)
    admin = client.admin
    username = "ruby-it-user-#{SecureRandom.hex(4)}"
    uid = admin.users.create({ username: username, enabled: true, email: "#{username}@example.com" })
    expect(uid).to be_a(String)
    expect(admin.users.get(uid)["username"]).to eq(username)
    expect(admin.users.list(username: username, exact: true).map { |u| u["id"] }).to include(uid)
    # The exact lookup on a real server: the username finds this user, a strict prefix of it finds none.
    expect(admin.users.find_by_username(username)&.fetch("id")).to eq(uid)
    expect(admin.users.find_by_username(username[0..-2])).to be_nil
    admin.users.update(uid, { firstName: "Ruby" })
    expect(admin.users.get(uid)["firstName"]).to eq("Ruby")
    admin.users.delete(uid)
    expect { admin.users.get(uid) }.to raise_error(KeycloakSdk::NotFoundError)

    # 4) client CRUD — 목록은 clientId 필터, 갱신은 내부 uuid 로 주소를 잡는다
    client_name = "ruby-it-client-#{SecureRandom.hex(4)}"
    cid = admin.clients.create({ clientId: client_name, enabled: true })
    expect(admin.clients.get(cid)["clientId"]).to eq(client_name)
    expect(admin.clients.list(clientId: client_name).map { |c| c["id"] }).to include(cid)
    admin.clients.update(cid, { clientId: client_name, description: "updated by ruby it" })
    expect(admin.clients.get(cid)["description"]).to eq("updated by ruby it")
    admin.clients.delete(cid)
    expect { admin.clients.get(cid) }.to raise_error(KeycloakSdk::NotFoundError)

    # 5) role CRUD(name 키) — 갱신은 현재 이름으로 주소를 잡고, body 가 이름을 그대로 나른다(rename 계약)
    role_name = "ruby-it-role-#{SecureRandom.hex(4)}"
    admin.roles.create({ name: role_name })
    expect(admin.roles.get(role_name)["name"]).to eq(role_name)
    expect(admin.roles.list(search: role_name).map { |r| r["name"] }).to include(role_name)
    admin.roles.update(role_name, { name: role_name, description: "updated by ruby it" })
    expect(admin.roles.get(role_name)["description"]).to eq("updated by ruby it")
    admin.roles.delete(role_name)
    expect { admin.roles.get(role_name) }.to raise_error(KeycloakSdk::NotFoundError)

    # 6) group CRUD — 갱신은 id 로 주소를 잡고 body 가 새 이름을 나른다
    group_name = "ruby-it-group-#{SecureRandom.hex(4)}"
    gid = admin.groups.create({ name: group_name })
    expect(admin.groups.get(gid)["name"]).to eq(group_name)
    expect(admin.groups.list(search: group_name).map { |g| g["id"] }).to include(gid)
    admin.groups.update(gid, { name: "#{group_name}-renamed" })
    expect(admin.groups.get(gid)["name"]).to eq("#{group_name}-renamed")
    admin.groups.delete(gid)
    expect { admin.groups.get(gid) }.to raise_error(KeycloakSdk::NotFoundError)

    # 7) realm CRUD via master-admin(realm SA는 403 — master bootstrap admin 토큰 사용) — 버리는 realm 은 고유 이름이다
    master_token = fetch_master_token
    master_tp = Struct.new(:access_token).new(master_token)
    master_admin = KeycloakSdk::Admin::AdminClient.new(config: config, token_provider: master_tp)
    realm_name = "ruby-it-realm-#{SecureRandom.hex(4)}"
    master_admin.realms.create({ realm: realm_name, enabled: true })
    expect(master_admin.realms.get(realm_name)["realm"]).to eq(realm_name)
    expect(master_admin.realms.list.map { |r| r["realm"] }).to include(realm_name)
    master_admin.realms.update(realm_name, { realm: realm_name, displayName: "updated by ruby it" })
    expect(master_admin.realms.get(realm_name)["displayName"]).to eq("updated by ruby it")
    master_admin.realms.delete(realm_name)
    expect { master_admin.realms.get(realm_name) }.to raise_error(KeycloakSdk::NotFoundError)

    # 8) raw() 탈출구
    raw_resp = admin.raw.get("admin/realms/it-realm/users", { max: 1 })
    expect(raw_resp.status).to eq(200)
  ensure
    # 단언이 중간에 실패해도 만든 것을 지운다(컨테이너는 스펙 파일들이 나눠 쓴다). 끝까지 돌았으면 이미 없다(NotFoundError).
    best_effort { admin.users.delete(uid) } if uid
    best_effort { admin.clients.delete(cid) } if cid
    best_effort { admin.roles.delete(role_name) } if role_name
    best_effort { admin.groups.delete(gid) } if gid
    best_effort { master_admin.realms.delete(realm_name) } if realm_name
    master_admin&.close
    client&.close
  end

  # 관계 메서드 일곱 — 역할 매핑(realm 직접 매핑)과 그룹 가입 · 멤버를 실서버로 한 흐름에 돈다. 역할은 `roles.get` 이 돌려준
  # Hash(id · name)를 그대로 넘긴다. 만든 사용자 · 역할 · 그룹은 ensure 가 지운다.
  it "maps realm roles and group membership: add -> list -> remove, join -> groups · members -> leave" do
    admin = client.admin
    suffix = SecureRandom.hex(4)
    role_name = "ruby-it-rel-role-#{suffix}"
    admin.roles.create({ name: role_name })
    uid = admin.users.create({ username: "ruby-it-rel-user-#{suffix}", enabled: true })
    role = admin.roles.get(role_name)

    admin.users.add_realm_roles(uid, [role])
    expect(admin.users.realm_roles(uid).map { |r| r["name"] }).to include(role_name)
    admin.users.remove_realm_roles(uid, [role])
    expect(admin.users.realm_roles(uid).map { |r| r["name"] }).not_to include(role_name)

    gid = admin.groups.create({ name: "ruby-it-rel-grp-#{suffix}" })
    admin.users.join_group(uid, gid)
    expect(admin.users.groups(uid).map { |g| g["id"] }).to include(gid)
    expect(admin.groups.members(gid).map { |u| u["id"] }).to include(uid)
    admin.users.leave_group(uid, gid)
    expect(admin.users.groups(uid).map { |g| g["id"] }).not_to include(gid)
    expect(admin.groups.members(gid).map { |u| u["id"] }).not_to include(uid)
  ensure
    best_effort { admin.groups.delete(gid) } if gid
    best_effort { admin.users.delete(uid) } if uid
    best_effort { admin.roles.delete(role_name) } if role_name
    client&.close
  end

  # 클라이언트 역할 · 시크릿 · 자격 증명 · 세션 열다섯 — 실서버로 한 흐름에 돈다. 역할 이름은 경로 인코딩이 필요한 것이고, 비밀번호
  # 로그인은 direct access grant 가 켜진 it-client 로 한다. 빈 목록은 매핑을 지우지 않는다(본문 `[]`).
  it "runs client roles, client secret, credentials and sessions: all fifteen methods in one flow" do
    admin = client.admin
    suffix = SecureRandom.hex(4)
    username = "ruby-it-cred-user-#{suffix}"
    password = "not-a-real-password-#{suffix}"
    created = "ruby/it role #{suffix}"
    renamed = "#{created} renamed"
    cid = admin.clients.create({ clientId: "ruby-it-cred-client-#{suffix}", publicClient: false })
    uid = admin.users.create({ username: username, enabled: true, email: "#{username}@example.com",
                               emailVerified: true, firstName: "Ruby", lastName: "It" })
    names = ->(roles) { roles.map { |r| r["name"] } }

    admin.clients.create_role(cid, { name: created })
    expect { admin.clients.create_role(cid, { name: created }) }.to raise_error(KeycloakSdk::ConflictError)
    expect(admin.clients.get_role(cid, created)["name"]).to eq(created)
    expect(names.call(admin.clients.roles(cid))).to include(created)
    expect(names.call(admin.clients.roles(cid, search: "no-such-role"))).to be_empty
    admin.clients.update_role(cid, created, { name: renamed })
    expect { admin.clients.get_role(cid, created) }.to raise_error(KeycloakSdk::NotFoundError)
    role = admin.clients.get_role(cid, renamed)

    admin.users.add_client_roles(uid, cid, [role])
    admin.users.add_client_roles(uid, cid, [])
    admin.users.remove_client_roles(uid, cid, [])
    expect(names.call(admin.users.client_roles(uid, cid))).to eq([renamed])
    realm_roles = names.call(admin.users.realm_roles(uid))
    expect(realm_roles).not_to be_empty
    admin.users.remove_realm_roles(uid, [])
    expect(names.call(admin.users.realm_roles(uid))).to eq(realm_roles)
    admin.users.remove_client_roles(uid, cid, [role])
    expect(admin.users.client_roles(uid, cid)).to eq([])
    admin.clients.delete_role(cid, renamed)
    expect(names.call(admin.clients.roles(cid))).not_to include(renamed)

    before = admin.clients.get_secret(cid)["value"]
    regenerated = admin.clients.regenerate_secret(cid)["value"]
    expect([before.to_s.empty?, regenerated.to_s.empty?, regenerated == before]).to eq([false, false, false])
    expect(admin.clients.get_secret(cid)["value"] == regenerated).to be(true)

    admin.users.reset_password(uid, password, temporary: false)
    stored = admin.users.credentials(uid)
    expect(stored.map { |c| c["type"] }).to eq(["password"])
    expect(password_login_status(username, password)).to eq(200)
    expect(admin.users.sessions(uid).map { |s| s["username"] }).to eq([username])
    admin.users.logout(uid)
    expect(admin.users.sessions(uid)).to eq([])
    admin.users.delete_credential(uid, stored.first["id"])
    expect(admin.users.credentials(uid)).to eq([])
  ensure
    best_effort { admin.users.delete(uid) } if uid
    best_effort { admin.clients.delete(cid) } if cid
    client&.close
  end

  # 다른 realm — master 의 서비스 계정(realm 역할 `admin`) 하나로 `for_realm` 을 지나 it-realm 의 자원을 다룬다.
  it "administers another realm through for_realm with a service account in master" do
    suffix = SecureRandom.hex(4)
    master = ->(id, secret) { KeycloakSdk::Config.new(server_url: @base, realm: "master", client_id: id, client_secret: secret) }
    bootstrap = KeycloakSdk::Admin::AdminClient.new(
      config: master.call("admin-cli", nil), token_provider: Struct.new(:access_token).new(fetch_master_token)
    )
    cid = bootstrap.clients.create({ clientId: "ruby-it-master-#{suffix}", secret: "not-a-real-secret-#{suffix}",
                                     serviceAccountsEnabled: true, standardFlowEnabled: false })
    account = bootstrap.raw.get("admin/realms/master/clients/#{cid}/service-account-user").body
    bootstrap.users.add_realm_roles(account["id"], [bootstrap.roles.get("admin")])

    kc = KeycloakSdk::KeycloakClient.new(master.call("ruby-it-master-#{suffix}", "not-a-real-secret-#{suffix}"))
    tenant = kc.admin.for_realm("it-realm")
    username = "ruby-it-other-realm-#{suffix}"
    uid = tenant.users.create({ username: username, enabled: true })
    expect(tenant.users.get(uid)["username"]).to eq(username)
    expect(kc.admin.users.find_by_username(username)).to be_nil # 설정한 realm(master)에는 없다
    # 나머지 셋도 그 realm 의 것이다 — it-client 와 default-roles-it-realm 은 it-realm 에만 있다.
    expect(tenant.clients.list(clientId: "it-client").map { |c| c["clientId"] }).to eq(["it-client"])
    expect(kc.admin.clients.list(clientId: "it-client")).to eq([])
    expect(tenant.roles.get("default-roles-it-realm")["name"]).to eq("default-roles-it-realm")
    gid = tenant.groups.create({ name: "ruby-it-group-#{suffix}" })
    expect(tenant.groups.get(gid)["name"]).to eq("ruby-it-group-#{suffix}")
    tenant.groups.delete(gid)
    tenant.users.delete(uid)
    expect { tenant.users.get(uid) }.to raise_error(KeycloakSdk::NotFoundError)
  ensure
    best_effort { tenant.users.delete(uid) } if uid
    best_effort { tenant.groups.delete(gid) } if gid
    best_effort { bootstrap.clients.delete(cid) } if cid
    kc&.close
    bootstrap&.close
  end

  private

  # it-client 로 하는 비밀번호 그랜트의 HTTP 상태 — SDK 는 이 그랜트를 감싸지 않는다.
  def password_login_status(username, password)
    uri = URI("#{@base}/realms/it-realm/protocol/openid-connect/token")
    Net::HTTP.post_form(uri, grant_type: "password", client_id: "it-client", client_secret: "it-secret",
                             username: username, password: password).code.to_i
  end

  # 정리는 원래 실패를 가리지 않는다 — 이미 지워졌으면 조용히 넘기고, 그 밖의 SDK 오류는 경고만 남긴다.
  def best_effort
    yield
  rescue KeycloakSdk::NotFoundError
    nil
  rescue KeycloakSdk::Error => e
    warn("integration cleanup failed: #{e.class}: #{e.message}")
  end

  # master realm admin-cli 비밀번호 그랜트로 부트스트랩 토큰 획득(realm 생성 권한).
  def fetch_master_token
    uri = URI("#{@base}/realms/master/protocol/openid-connect/token")
    res = Net::HTTP.post_form(uri, grant_type: "password", client_id: "admin-cli",
                                   username: "admin", password: "admin")
    JSON.parse(res.body).fetch("access_token")
  end
end
