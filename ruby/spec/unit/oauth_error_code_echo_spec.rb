# frozen_string_literal: true

require "spec_helper"
require "base64"

# The OAuth `error` code an SDK error carries is a code, never a value the request sent (registry
# `token-error-code-secret-echo` · `oauth-error-field-echo-unmasked`).
#
# The IdP's `error` is response body too. An IdP (or a proxy) that echoes what the request sent puts the client secret,
# the refresh token or the authorization code there — the grants copied any String into `oauth_error` (and a
# lowercase one into the message), and the provider copied any JSON value, an Array included (measured on main
# `a7d0fdf3`). One predicate now decides the attribute and the message: a String of `[a-z_]{1,64}` that overlaps no
# non-empty secret the request sent — neither contains the other, so a truncated or extended echo is withheld too.
# The price is pinned below: a secret that is a piece of a registered code (`client`) withholds that code.
module OAuthErrorCodeEchoSpec
  # Code-shaped on purpose (the shape alone cannot withhold them), and no two share a piece — an echo of one value must
  # be withheld by comparing against THAT value, not a sibling's prefix.
  REFRESH_TOKEN = "yakrefreshvq"
  TOKEN = "walrustokenpx" # the token introspection asks about
  CODE = "vulturecodeby"
  VERIFIER = "#{'ocelotverifier' * 3}xx".freeze
  # Every piece and every padding, so each direction of the overlap is pinned.
  ECHO_FORMS = {
    "whole" => ->(v) { v },
    "prefix" => ->(v) { v[0, 11] },
    "suffix" => ->(v) { v[-11..] },
    "middle" => ->(v) { v[2, 9] },
    "extended" => ->(v) { "#{v}_x" },
    "prefixed" => ->(v) { "x_#{v}" },
    "wrapped" => ->(v) { "x_#{v}_x" }
  }.freeze
  TOKEN_URL = "https://kc.example.com/realms/demo/protocol/openid-connect/token"
  INTROSPECT_URL = "#{TOKEN_URL}/introspect".freeze
  # The error status cells (a 3xx and a 5xx): the body, a 503 body that names no `error`, and where a 3xx points
  # `Location` (this server, same origin) — a client that follows it shows up as a request there.
  B5 = '{"error":"temporarily_unavailable","error_description":"down"}'
  NO_ERROR = '{"message":"down"}'
  REDIRECT_TARGET_URL = "https://kc.example.com/redirect-target"
end

RSpec.describe "OAuth error code echo" do # rubocop:disable RSpec/DescribeClass
  let(:secret) { "zebrasecretjk" }
  let(:config) do
    KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "svc",
                            client_secret: secret)
  end
  let(:client) { KeycloakSdk::KeycloakClient.new(config) }
  let(:provider) do
    http = KeycloakSdk::Http.build(config) do |f|
      f.request :url_encoded
      f.response :json, content_type: /\bjson$/
    end
    KeycloakSdk::ClientCredentialsTokenProvider.new(config: config, http: http)
  end
  let(:surfaces) do
    {
      "client_credentials" => -> { client.auth.client_credentials_token },
      "refresh" => -> { client.auth.refresh(refresh_token: OAuthErrorCodeEchoSpec::REFRESH_TOKEN) },
      "exchange_code" => lambda {
        client.auth.exchange_code(code: OAuthErrorCodeEchoSpec::CODE, code_verifier: OAuthErrorCodeEchoSpec::VERIFIER,
                                  redirect_uri: "http://localhost/cb")
      },
      "provider" => -> { provider.access_token },
      "admin" => -> { client.admin.users.get("u1") }
    }
  end

  # What this request sent: the form, plus the client secret from Basic (each part form-url-encoded, then base64).
  def sent(request)
    form = URI.decode_www_form(request.body.to_s).to_h
    auth = request.headers["Authorization"].to_s
    if auth.start_with?("Basic ")
      _, password = Base64.strict_decode64(auth.delete_prefix("Basic ")).split(":", 2)
      form["client_secret"] = URI.decode_www_form_component(password)
    end
    form
  end

  def answer_with(status: 400, &error)
    stub_request(:post, OAuthErrorCodeEchoSpec::TOKEN_URL).to_return do |request|
      { status: status, body: { error: error.call(sent(request)) }.to_json,
        headers: { "Content-Type" => "application/json" } }
    end
  end

  def failure(surface)
    surfaces.fetch(surface).call
    raise "no error"
  rescue KeycloakSdk::AuthError => e
    e
  end

  def renderings(err)
    out = [err.full_message(highlight: false)]
    node = err
    while node
      ivars = node.instance_variables.map { |v| node.instance_variable_get(v).inspect }.join
      out << node.message << node.inspect << ivars
      node = node.cause
    end
    out
  end

  def expect_withheld(err, value)
    expect(err.oauth_error).to be_nil
    expect(err.message).not_to include(value)
    renderings(err).each { |text| expect(text).not_to include(value) }
  end

  echo_forms = OAuthErrorCodeEchoSpec::ECHO_FORMS

  # Keycloak answers a bad client with 401, not 400 — an error status other than 400 takes the same rule.
  { "client_credentials" => [], "refresh" => %w[refresh_token], "exchange_code" => %w[code code_verifier],
    "provider" => [], "admin" => [] }.each do |surface, params|
    ["client_secret", *params].each do |param|
      it "withholds an echoed #{param} on a 401 on #{surface}" do
        seen = nil
        answer_with(status: 401) do |s|
          seen = s.fetch(param)
          seen
        end
        err = failure(surface)
        expect_withheld(err, seen)
      end
    end
  end

  describe "KeycloakSdk::OAuthErrorCode.carried" do
    {
      ["invalid_grant", ["s3cret-Value"]] => "invalid_grant",
      ["mysecret", ["mysecret"]] => nil,
      ["mysecret_x", ["mysecret"]] => nil,
      ["x_mysecret", ["mysecret"]] => nil,
      ["mysec", ["mysecret"]] => nil,
      ["secret", ["mysecret"]] => nil,
      ["yse", ["mysecret"]] => nil,
      ["fresh", %w[zzz myrefresh]] => nil,
      ["invalid_grant", [nil, ""]] => "invalid_grant",
      ["invalid_client", ["client"]] => nil,
      ["Invalid_grant", []] => nil,
      [["invalid_grant"], []] => nil
    }.each do |(value, sent), expected|
      it "#{value.inspect} against #{sent.inspect} is #{expected.inspect}" do
        expect(KeycloakSdk.const_get(:OAuthErrorCode).carried(value, sent)).to eq(expected)
      end
    end
  end

  # The rows all nine languages share: the overlap ignores ASCII case (an IdP or proxy that echoes the secret
  # lowercased), sees an echo that also drops every char outside `[a-z_]`, and the shape is exactly `[a-z_]{1,64}`.
  # V5's secret is U+212A KELVIN SIGN then "ey", built from the code point — the fold is ASCII so the nine agree: the
  # sign is dropped (skeleton "ey"), where a Unicode lowercase would keep it as "k" (skeleton "key", which holds "ke").
  describe "KeycloakSdk::OAuthErrorCode.carried — the rows all nine share" do
    {
      "V1 a lowercased echo" => ["mysecret", ["MySecret"], nil],
      "V2 a truncated lowercased echo" => ["mysec", ["MySecret"], nil],
      "V3 an extended lowercased echo" => ["invalid_mysecret_x", ["MySecret"], nil],
      "V4 control" => ["invalid_grant", ["MySecret"], "invalid_grant"],
      "V5 the fold is ASCII only" => ["ke", ["#{0x212A.chr(Encoding::UTF_8)}ey"], "ke"],
      "V6 the shape" => ["invalid__grant", [], "invalid__grant"],
      "V6 the shape (_)" => ["_", [], "_"],
      "V7 a projected echo" => ["abcde_f", ["Ab3.Cd-9e_F"], nil],
      "V8 a truncated projected echo" => ["bcde", ["Ab3.Cd-9e_F"], nil],
      "V9 an extended projected echo" => ["invalid_abcde_f", ["Ab3.Cd-9e_F"], nil],
      "V10 the price: a skeleton inside the code" => ["unauthorized_client", ["Un4authorized"], nil],
      "V11 control: a JWT's skeleton" => ["invalid_grant", ["eyJhbGciOiJIUzI1NiJ9.e30.sig"], "invalid_grant"],
      "V12 a secret with no code char is not compared" => ["invalid_grant", ["1234-5678"], "invalid_grant"]
    }.each do |row, (value, sent, expected)|
      it "#{row}: #{value.inspect} is #{expected.inspect}" do
        expect(KeycloakSdk.const_get(:OAuthErrorCode).carried(value, sent)).to eq(expected)
      end
    end
  end

  # An IdP or proxy that echoes the secret lowercased — the overlap ignores ASCII case.
  context "with a mixed-case secret the IdP echoes lowercased" do
    let(:secret) { "EchoMixedCase" }

    %w[client_credentials refresh exchange_code provider admin].each do |surface|
      it "withholds the lowercased echo on #{surface}" do
        answer_with { |s| s.fetch("client_secret").downcase }
        expect_withheld(failure(surface), "echomixedcase")
      end
    end
  end

  # 성공 상태의 OAuth `error`(등록부 auth-2xx-error-code-divergent) — 그 실패도 같은 규칙으로 코드를 싣는다: 소문자로 되울린
  # 시크릿은 코드에도 메시지에도 없다. 시크릿이 글자뿐이라 접은 것이 코드 모양이다(모양만으로는 못 뺀다). 수정 전에는 그
  # 실패가 코드 없는 「쓸 수 없는 응답」이었다 — 정확한 메시지가 둘을 가른다.
  context "with a letters-only secret echoed lowercased at a success status (success-status OAuth error)" do
    let(:secret) { "EchoedSecret" }

    {
      "client_credentials" => "client-credentials failed: non-standard error code (HTTP 200)",
      "refresh" => "refresh failed: non-standard error code (HTTP 200)",
      "exchange_code" => "authorization_code exchange failed: non-standard error code (HTTP 200)",
      "provider" => "client-credentials token request failed: HTTP 200",
      "admin" => "client-credentials token request failed: HTTP 200"
    }.each do |surface, message|
      it "fails #{surface} on HTTP 200 and withholds the echo (success_status_oauth_error)" do
        stub_request(:post, OAuthErrorCodeEchoSpec::TOKEN_URL)
          .to_return(status: 200, body: '{"error":"echoedsecret","error_description":"d"}',
                     headers: { "Content-Type" => "application/json" })
        err = failure(surface)
        expect(err.message).to eq(message)
        expect_withheld(err, "echoedsecret")
        renderings(err).each { |text| expect(text).not_to include("EchoedSecret") }
      end
    end

    # introspection 이 보낸 비밀은 클라이언트 시크릿과 그 토큰이다 — 어느 쪽의 되울림이든 뺀다.
    {
      "the client secret" => %w[eyJhbGciOiJIUzI1NiJ9.x.y echoedsecret],
      "the introspected token" => %w[walrustokenpx walrustokenpx]
    }.each do |what, (token, echo)|
      it "fails introspect on HTTP 200 and withholds an echo of #{what} (success_status_oauth_error)" do
        stub_request(:post, OAuthErrorCodeEchoSpec::INTROSPECT_URL)
          .to_return(status: 200, body: { error: echo }.to_json, headers: { "Content-Type" => "application/json" })
        expect { client.auth.introspect(token) }.to raise_error(KeycloakSdk::AuthError) do |err|
          expect(err.message).to eq("introspection failed: HTTP 200")
          expect_withheld(err, echo)
        end
      end
    end
  end

  %w[client_credentials refresh exchange_code provider admin].each do |surface|
    echo_forms.each do |form, shape|
      it "withholds an echoed client secret (#{form}) on #{surface}" do
        answer_with { |s| shape.call(s.fetch("client_secret")) }
        expect_withheld(failure(surface), shape.call(secret))
      end
    end
  end

  { "refresh" => %w[refresh_token], "exchange_code" => %w[code code_verifier] }.each do |surface, params|
    params.product(echo_forms.to_a).each do |param, (form, shape)|
      it "withholds an echoed #{param} (#{form}) on #{surface}" do
        seen = nil
        answer_with do |s|
          seen = s.fetch(param)
          shape.call(seen)
        end
        err = failure(surface)
        expect_withheld(err, shape.call(seen))
      end
    end
  end

  not_a_code = {
    "keycloak-style secret" => "Kx7mQ2vT9pLr4WzN8bYc3FhJ6sDa1gE5",
    "jwt" => "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJlLXZhbHVl",
    "capital letter" => "Invalid_client",
    "space" => "invalid client",
    "digit" => "invalid_client2",
    "65 characters" => "a" * 65,
    "empty" => "",
    "array" => ["invalid_client"],
    "number" => 400,
    "object" => { "code" => "invalid_client" }
  }
  %w[client_credentials refresh exchange_code provider admin].each do |surface|
    not_a_code.each do |name, value|
      it "carries no #{name} as a code on #{surface}" do
        answer_with { value }
        err = failure(surface)
        expect(err.oauth_error).to be_nil
        renderings(err).each { |text| expect(text).not_to include(value) } if value.is_a?(String) && !value.empty?
      end
    end

    ["invalid_client", "invalid_grant", "slow_down", "a" * 64].each do |value|
      it "still carries #{value[0, 20]} on #{surface}" do
        answer_with { value }
        expect(failure(surface).oauth_error).to eq(value)
      end
    end
  end

  it "shows a carried code in the grant message and withholds it there too" do
    answer_with { "invalid_grant" }
    expect(failure("refresh").message).to eq("refresh failed: invalid_grant (HTTP 400)")
    answer_with { |s| s.fetch("refresh_token") }
    expect(failure("refresh").message).to eq("refresh failed: non-standard error code (HTTP 400)")
  end

  context "with a public client (no secret sent)" do
    let(:config) do
      KeycloakSdk::Config.new(server_url: "https://kc.example.com", realm: "demo", client_id: "svc")
    end

    it "still withholds the echoed refresh token and still carries a code" do
      answer_with { |s| s.fetch("refresh_token") }
      expect_withheld(failure("refresh"), OAuthErrorCodeEchoSpec::REFRESH_TOKEN)
      answer_with { "invalid_grant" }
      expect(failure("refresh").oauth_error).to eq("invalid_grant")
    end
  end

  context "when the secret is a piece of a registered code (the price, pinned)" do
    let(:secret) { "client" }

    it "withholds that code" do
      answer_with { "invalid_client" }
      expect(failure("client_credentials").oauth_error).to be_nil
      expect(failure("provider").oauth_error).to be_nil
    end
  end

  # introspection 의 오류 상태(등록부 oauth-error-code-surface-divergent) — 코드는 다른 레인처럼 `oauth_error` 에 실린다: A 는 400
  # `invalid_grant`, B 는 401 `invalid_client`(아홉 언어를 잰 두 칸). 수정 전에는 둘 다 nil 이었다(200 의 같은 `error` 는 이미 실렸다).
  # 보낸 비밀(클라이언트 시크릿 · 물은 토큰)의 되울림은 그대로 뺀다. 메시지는 그대로다.
  describe "introspect at an error status" do
    def answer_introspection(status:, &error)
      stub_request(:post, OAuthErrorCodeEchoSpec::INTROSPECT_URL).to_return do |request|
        { status: status, body: { error: error.call(sent(request)) }.to_json,
          headers: { "Content-Type" => "application/json" } }
      end
    end

    def introspection_failure
      client.auth.introspect(OAuthErrorCodeEchoSpec::TOKEN)
      raise "no error"
    rescue KeycloakSdk::AuthError => e
      e
    end

    { "A" => [400, "invalid_grant"], "B" => [401, "invalid_client"] }.each do |cell, (status, code)|
      it "carries #{code} on HTTP #{status} (cell #{cell})" do
        answer_introspection(status: status) { code }
        err = introspection_failure
        expect(err.message).to eq("introspection failed: HTTP #{status}")
        expect(err.oauth_error).to eq(code)
      end
    end

    [400, 401].product(%w[client_secret token], echo_forms.to_a).each do |status, param, (form, shape)|
      it "withholds an echoed #{param} (#{form}) on HTTP #{status}" do
        seen = nil
        answer_introspection(status: status) do |s|
          seen = s.fetch(param)
          shape.call(seen)
        end
        err = introspection_failure
        expect(seen).to eq(param == "token" ? OAuthErrorCodeEchoSpec::TOKEN : secret)
        expect_withheld(err, shape.call(seen))
      end
    end
  end

  # The OAuth `error` at a 3xx and a 5xx (registry node-5xx-oauth-error-code-empty). The contract puts it in the code
  # field "at any status"; that was measured at 400 · 401 (#1199) and the other 2xx (#1207) only. Pinned as the contract
  # reads at 500 · 503 and at 302 (`Location` on this server — a 3xx is an error status too), which is never followed.
  describe "the OAuth error at an error status (3xx and 5xx)" do
    lanes = %w[client_credentials refresh exchange_code provider admin introspect]

    def fresh_provider
      http = KeycloakSdk::Http.build(config) do |f|
        f.request :url_encoded
        f.response :json, content_type: /\bjson$/
      end
      KeycloakSdk::ClientCredentialsTokenProvider.new(config: config, http: http)
    end

    # A lane on a new client, as a call.
    def error_status_call(lane)
      kc = KeycloakSdk::KeycloakClient.new(config)
      {
        "client_credentials" => -> { kc.auth.client_credentials_token },
        "refresh" => -> { kc.auth.refresh(refresh_token: OAuthErrorCodeEchoSpec::REFRESH_TOKEN) },
        "exchange_code" => lambda {
          kc.auth.exchange_code(code: OAuthErrorCodeEchoSpec::CODE, code_verifier: OAuthErrorCodeEchoSpec::VERIFIER,
                                redirect_uri: "http://localhost/cb")
        },
        "provider" => -> { fresh_provider.access_token },
        "admin" => -> { kc.admin.users.get("u1") },
        "introspect" => -> { kc.auth.introspect(OAuthErrorCodeEchoSpec::TOKEN) }
      }.fetch(lane)
    end

    def stub_error_status(status, body, location)
      WebMock.reset!
      headers = { "Content-Type" => "application/json", "Location" => location }.compact
      [OAuthErrorCodeEchoSpec::TOKEN_URL, OAuthErrorCodeEchoSpec::INTROSPECT_URL].each do |url|
        stub_request(:post, url).to_return(status: status, body: body, headers: headers)
      end
      stub_request(:any, OAuthErrorCodeEchoSpec::REDIRECT_TARGET_URL)
        .to_return(status: 400, body: '{"error":"redirect_target_reached"}',
                   headers: { "Content-Type" => "application/json" })
    end

    # [`oauth_error` (nil when not an auth error), the outcome as text].
    def error_status_outcome(call)
      call.call
      [nil, "success"]
    rescue StandardError => e
      return [nil, "#{e.class.name}(#{e.message}) code=-"] unless e.is_a?(KeycloakSdk::AuthError)

      [e.oauth_error, "#{e.class.name}(#{e.message}) code=#{e.oauth_error.inspect}"]
    end

    # One lane at one status and body: `oauth_error`, one line, and every request WebMock saw.
    def error_status_cell(lane, status, body, location: nil)
      stub_error_status(status, body, location)
      code, outcome = error_status_outcome(error_status_call(lane))
      requests = WebMock::RequestRegistry.instance.requested_signatures.hash.map do |signature, count|
        "#{signature.method.to_s.upcase} #{signature.uri.path}#{" x#{count}" if count > 1}"
      end
      line = "#{status} #{lane} → #{outcome} requests=#{requests}"
      RSpec.configuration.reporter.message(line)
      [code, line, requests]
    end

    lanes.product([500, 503]).each do |lane, status|
      it "carries the OAuth error at error status #{status} on #{lane}" do
        code, line, = error_status_cell(lane, status, OAuthErrorCodeEchoSpec::B5)
        expect(code).to eq("temporarily_unavailable"), line
      end
    end

    lanes.each do |lane|
      # Controls: the same body at 400 carries it; a 503 whose body names no `error` carries none.
      it "error status controls: carries it at 400 and none without one on #{lane}" do
        at400, at400_line, = error_status_cell(lane, 400, OAuthErrorCodeEchoSpec::B5)
        none, none_line, = error_status_cell(lane, 503, OAuthErrorCodeEchoSpec::NO_ERROR)
        expect(at400).to eq("temporarily_unavailable"), at400_line
        expect(none).to be_nil, none_line
      end

      it "carries the OAuth error at error status 302 to this server on #{lane} and never follows it" do
        code, line, requests = error_status_cell(lane, 302, OAuthErrorCodeEchoSpec::B5,
                                                 location: OAuthErrorCodeEchoSpec::REDIRECT_TARGET_URL)
        expect(requests.grep(%r{ /redirect-target})).to be_empty, line
        expect(code).to eq("temporarily_unavailable"), line
      end
    end
  end

  # Registry `token-response-residual-divergence`. (A) a 200 whose `error` is not a non-empty String, (B) a duplicated
  # `error` key, (C) a non-200 2xx next to a 400 with the same unreadable body. The targets: (A) a 200 whose `error` is
  # present and neither null nor "" fails like a 400 carrying it — the lane's error class, no code unless a String the
  # echo filter lets through, nothing in the body used (A1–A4); null and "" still succeed (A5 · A6). (B) a body that
  # names `error` more than once cannot be used (batch r — `repeated_member_name_spec`): at 400 (B1 · B3 · B4) the
  # status decides and no code is carried; at 200 (B2 · B5) the lane's error class, no code, nothing used. (C) a 2xx
  # other than 200 gets the verdict the lane gives a 400 with the same body — class and code; the message may differ
  # only by the status number (C1 ~ C2 · C3 ~ C4) — and a body that is not UTF-8 carries no code (C1 · C2). Every cell
  # runs with the locked json and with a parser that keeps the last value (json 2.x), so the verdict cannot rest on
  # json 3 raising at a duplicate key. The SDK's own capped read first checks each cell's bytes come off the stub as
  # written — bytes, never a serializer: the duplicate keys and the invalid UTF-8 (0xC3 0x28) arrive as written.
  describe "residual divergence cells" do
    def residual_cells
      ok = '{"access_token":"AT-ok","token_type":"Bearer","expires_in":300'
      dup = '"error":"invalid_grant","error":"temporarily_unavailable"'
      bad = ['{"error":"invalid_grant","error_description":"', [0xC3, 0x28].pack("C*"), '"}'].map(&:b).join
      cells = [["A0", 200, "#{ok}}", '{"active":true,"username":"svc"}']]
      errors = { "A1" => "123", "A2" => '{"a":1}', "A3" => '["x"]', "A4" => "true", "A5" => "null", "A6" => '""' }
      errors.each do |name, x|
        cells << [name, 200, %(#{ok},"error":#{x}}), %({"active":true,"username":"svc","error":#{x}})]
      end
      cells += [["B1", 400, "{#{dup}}", "{#{dup}}"], ["B2", 200, "#{ok},#{dup}}", %({"active":true,#{dup}})]]
      b3 = '{"error":"invalid_grant","error":123}'
      b4 = '{"error":123,"error":"invalid_grant"}'
      b5 = '"error":"invalid_grant","error":""'
      cells += [["B3", 400, b3, b3], ["B4", 400, b4, b4], ["B5", 200, "#{ok},#{b5}}", %({"active":true,#{b5}})]]
      cells += [["C1", 201, bad, bad], ["C2", 400, bad, bad]]
      cells += [["C3", 201, "not json", "not json"], ["C4", 400, "not json", "not json"]]
      cells.map { |name, status, token, introspection| [name, status, token.b, introspection.b] }
    end

    # Every character outside printable ASCII as \u{XXXX}, every byte that is not valid UTF-8 as \x{HH}.
    def cell_text(text)
      utf8 = text.to_s.b.force_encoding(Encoding::UTF_8)
      utf8 = utf8.scrub { |bytes| bytes.unpack("C*").map { |b| format("\\x{%02X}", b) }.join }
      utf8.each_char.map { |c| c.ord.between?(0x20, 0x7E) ? c : format("\\u{%X}", c.ord) }.join
    end

    # Stubs the lane's endpoint with the cell's status and bytes, and an admin GET that records its Authorization.
    def cell_stub(lane, status, body)
      WebMock.reset!
      url = lane == "introspect" ? OAuthErrorCodeEchoSpec::INTROSPECT_URL : OAuthErrorCodeEchoSpec::TOKEN_URL
      stub_request(:post, url).to_return(status: status, body: body, headers: { "Content-Type" => "application/json" })
      seen = []
      stub_request(:get, "https://kc.example.com/admin/realms/demo/users/u1").to_return do |request|
        seen << request.headers["Authorization"].to_s
        { status: 200, body: '{"id":"u1","username":"u1"}', headers: { "Content-Type" => "application/json" } }
      end
      seen
    end

    # The connection `KeycloakClient` gives auth and the admin's provider (the `provider` let above builds it so too).
    def cell_http
      KeycloakSdk::Http.build(config) do |f|
        f.request :url_encoded
        f.response :json, content_type: /\bjson$/
      end
    end

    def cell_provider
      KeycloakSdk::ClientCredentialsTokenProvider.new(config: config, http: cell_http)
    end

    # A fresh client (and provider) per cell, so no token cache carries over.
    def cell_call(lane)
      client = KeycloakSdk::KeycloakClient.new(config)
      auth = client.auth
      {
        "client_credentials" => -> { auth.client_credentials_token.access_token },
        "refresh" => -> { auth.refresh(refresh_token: OAuthErrorCodeEchoSpec::REFRESH_TOKEN).access_token },
        "exchange_code" => lambda {
          auth.exchange_code(code: OAuthErrorCodeEchoSpec::CODE, code_verifier: OAuthErrorCodeEchoSpec::VERIFIER,
                             redirect_uri: "http://localhost/cb").access_token
        },
        "provider" => -> { cell_provider.access_token },
        "admin" => -> { client.admin.users.get("u1") },
        "introspect" => -> { auth.introspect(OAuthErrorCodeEchoSpec::TOKEN).active }
      }.fetch(lane)
    end

    def cell_error(err)
      return [err.class.name, "n/a", err.message] unless err.respond_to?(:oauth_error)

      [err.class.name, err.oauth_error.nil? ? "null" : %("#{err.oauth_error}"), err.message]
    end

    def cell_admin(seen, call)
      return ["ADMIN_CALL_OK_WITHOUT_REQUEST", "-", ""] if seen.empty?

      outcome = seen.first == "Bearer AT-ok" ? "SUCCESS" : "ADMIN_SENT_WITH_OTHER_AUTHORIZATION"
      [outcome, "-", "admin request sent, Authorization=#{seen.first}; call=#{call}"]
    end

    def cell_outcome(lane, seen)
      value = cell_call(lane).call
      return cell_admin(seen, "ok") if lane == "admin"

      ["SUCCESS", "-", "#{lane == 'introspect' ? 'active' : 'access_token'}=#{value}"]
    rescue Interrupt
      raise
    rescue Exception => e # rubocop:disable Lint/RescueException -- record only: any failure is the cell's outcome
      lane == "admin" && seen.any? ? cell_admin(seen, "#{e.class.name}: #{e.message}") : cell_error(e)
    end

    # The instrument first: what the SDK's own capped read gets from the stub — nil when the status and bytes are the
    # cell's, else what differs (never the bytes).
    def cell_probe(cell, status, body)
      cell_stub("probe", status, body)
      resp = KeycloakSdk::Http.read_capped(cell_http, :post, OAuthErrorCodeEchoSpec::TOKEN_URL,
                                           max_bytes: KeycloakSdk::Http::TOKEN_RESPONSE_MAX_BYTES, what: "probe")
      same = resp.body.to_s.b == body
      "fake #{cell}: status #{resp.status}, bytes #{same ? 'equal' : 'differ'}" unless resp.status == status && same
    end

    # Each cell of one lane that misses its target (A · B · C) — none means the lane meets them.
    def residual_wrong(lane, rows)
      residual_success_misses(lane, rows) + residual_error_misses(lane, rows) + residual_status_misses(lane, rows)
    end

    # (A) the cells a token or introspection lane takes as success — no `error`, a null one, ""
    def residual_success_misses(lane, rows)
      %w[A0 A5 A6].reject { |cell| rows[cell][0] == "SUCCESS" }
                  .map { |cell| "#{lane} #{cell}: #{rows[cell].join('|')} -- wants SUCCESS" }
    end

    # (A) a 200 whose `error` is a number, an object, an array, a boolean — and (B) a duplicated `error`, at 400 (B1 ·
    # B3 · B4) and at 200 (B2 · B5): the lane's error class and no code (an admin request sent is a miss too)
    def residual_error_misses(lane, rows)
      %w[A1 A2 A3 A4 B1 B2 B3 B4 B5].filter_map do |cell|
        outcome, code, = rows[cell]
        next if outcome == "KeycloakSdk::AuthError" && code == "null"

        "#{lane} #{cell}: #{rows[cell].join('|')} -- wants KeycloakSdk::AuthError, no code"
      end
    end

    # (C) a 2xx other than 200 beside the 400 with the same body — class, code, the message but for the status — and
    # the body that is not UTF-8 (C1 · C2) carries no code
    def residual_status_misses(lane, rows)
      [%w[C1 C2], %w[C3 C4]].filter_map do |created, refused|
        got, want = rows.values_at(created, refused)
        next if got[0, 2] == want[0, 2] && (created != "C1" || got[1] == "null") &&
                got[2].gsub("HTTP 201", "HTTP <status>") == want[2].gsub("HTTP 400", "HTTP <status>")

        "#{lane} #{created} #{got.join('|')} != #{refused} #{want.join('|')}"
      end
    end

    { "the locked json" => false, "a parser that keeps the last value (json 2.x)" => true }.each do |parser, last|
      it "meets the residual divergence targets with #{parser}" do
        if last
          allow(JSON).to receive(:parse).and_wrap_original do |original, *args, **kwargs|
            original.call(*args, **kwargs, allow_duplicate_key: true)
          end
        end
        wrong = residual_cells.filter_map { |cell, status, token, _| cell_probe(cell, status, token) }
        %w[client_credentials refresh exchange_code provider admin introspect].each do |lane|
          rows = {}
          residual_cells.each do |cell, status, token, introspection|
            seen = cell_stub(lane, status, lane == "introspect" ? introspection : token)
            outcome, code, message = cell_outcome(lane, seen)
            rows[cell] = [outcome, code, cell_text(message)]
          end
          wrong.concat(residual_wrong(lane, rows))
        end
        expect(wrong).to be_empty, "#{wrong.size} cells:\n#{wrong.join("\n")}"
      end
    end
  end
end
