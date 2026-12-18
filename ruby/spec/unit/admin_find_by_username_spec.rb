# frozen_string_literal: true

require "spec_helper"

# X-04 — 정확한 username 으로 사용자 하나를 찾는다(Rust `AdminClient::find_user_by_username` 의 이식):
# `GET …/users?exact=true&first=0&max=2&username=<u>` — 0 건이면 nil, 1 건이면 그 Hash, 2 건이면 ConflictError(409 계급)다.
# 첫 것을 고르지 않는다: Keycloak 은 realm 안 username 을 유일하게 두므로 2 건은 그 불변식이 깨진 것이다(`max=1` 이면
# 1 건이 정말 1 건인지 잘린 것인지 가를 수 없어 2 를 청한다). 오류 경계 · 읽기 규칙은 `list` 와 같다.
RSpec.describe KeycloakSdk::Admin::Users do
  let(:config) do
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "svc",
                            client_secret: "sekret")
  end
  let(:admin) do
    KeycloakSdk::Admin::AdminClient.new(config: config,
                                        token_provider: Struct.new(:access_token).new("AT"))
  end
  let(:users_url) { "https://kc.example.com/admin/realms/demo/users" }
  let(:json) { { "Content-Type" => "application/json" } }

  after { admin.close }

  def answer(users)
    stub_request(:get, users_url).with(query: hash_including({}))
                                 .to_return(status: 200, headers: json, body: users.to_json)
  end

  # WebMock 은 쿼리를 정규화해 대조한다 — 순서까지 본 날 요청 대상(`…?exact=true&first=0&max=2&username=a+b%2Fc`)은
  # 실제 소켓으로 `admin_3xx_response_spec.rb` 의 users.find_by_username 칸이 잰다.
  it "find by username sends exact=true&first=0&max=2&username=<u> on the wire, escaped" do
    stub = stub_request(:get, "#{users_url}?exact=true&first=0&max=2&username=a+b%26c%2Bd")
           .to_return(status: 200, headers: json, body: "[]")
    admin.users.find_by_username("a b&c+d")
    expect(stub).to have_been_requested.once
  end

  it "find by username returns nil when no user has the username" do
    answer([])
    expect(admin.users.find_by_username("alice")).to be_nil
  end

  it "find by username returns the one user" do
    answer([{ "id" => "u1", "username" => "alice" }])
    expect(admin.users.find_by_username("alice")).to eq({ "id" => "u1", "username" => "alice" })
  end

  it "find by username raises ConflictError (409 class) for two users — never picks the first" do
    answer([{ "id" => "u1", "username" => "alice" }, { "id" => "u2", "username" => "alice" }])
    expect { admin.users.find_by_username("alice") }.to raise_error(KeycloakSdk::ConflictError) do |e|
      expect([e.status, e.message])
        .to eq([409, "admin request failed: more than one user has the username (exact match)"])
    end
  end

  it "find by username fails a server error as list does" do
    stub_request(:get, users_url).with(query: hash_including({})).to_return(status: 404, body: "")
    expect { admin.users.find_by_username("alice") }.to raise_error(KeycloakSdk::NotFoundError)
  end

  it "find by username refuses a 2xx body that is not a JSON array of objects, as list does" do
    answer({ "id" => "u1" })
    expect { admin.users.find_by_username("alice") }.to raise_error(KeycloakSdk::TransportError)
  end
end
