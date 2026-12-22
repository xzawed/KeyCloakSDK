# frozen_string_literal: true

require "spec_helper"
require "uri"

# 인가 URL 의 추가 매개변수(`extra_params:`) — 등록부 `audit-1218-extensibility` 의 첫 조각.
#
# Keycloak 26.6 은 모르는 이름은 무시하고, 같은 이름이 둘이면 — 대소문자만 달라도 — `invalid_request: duplicated
# parameter` 로 답한다. 그래서 SDK 가 싣는 이름과 답의 모양을 바꾸는 이름은 거부하고, 추가끼리의 겹침도 거부한다.
# 보통 문자가 아닌 것은 코드 포인트로 만든다.
module ExtraParamsSpec
  REDIRECT = "https://app.example/cb"
  NAME = "invalid extra authorization parameter name"
  NOT_A_MAP = "invalid extra authorization parameters: not a map of names to string values"
  CANARY = "CANARY-7d1f-secret"
  SDK_NAMES = %w[response_type client_id redirect_uri scope state nonce code_challenge code_challenge_method].freeze
  RESERVED = (SDK_NAMES + %w[request request_uri response_mode client_secret client_assertion client_assertion_type
                             code_verifier]).freeze
  BROKEN = "a\xFFb"
  SURROGATE = "a\xED\xA0\x80b"

  module_function

  def reserved(name) = "extra authorization parameter not allowed: #{name}"
  def duplicate(name) = "duplicate extra authorization parameter: #{name}"
  def bad_value(name) = "invalid value for extra authorization parameter: #{name}"

  # 메시지 · inspect · full_message · 인스턴스 변수 — 오류가 찍힐 수 있는 모양.
  def renderings(error)
    [error.message, error.inspect, error.full_message(highlight: false),
     error.instance_variables.map { |ivar| error.instance_variable_get(ivar).inspect }.join].map(&:b).join("\n".b)
  end
end

RSpec.describe KeycloakSdk::AuthClient, "#create_authorization_request extra_params" do
  let(:config) do
    KeycloakSdk::Config.new(server_url: "https://kc.example", realm: "r", client_id: "c", client_secret: "s",
                            scopes: %w[openid])
  end
  let(:auth) do
    described_class.new(config: config, http: KeycloakSdk::Http.build(config),
                        jwt_validator: instance_double(KeycloakSdk::JwtValidator))
  end

  def build(extra_params, **)
    auth.create_authorization_request(redirect_uri: ExtraParamsSpec::REDIRECT, extra_params: extra_params, **)
  end

  def pairs(request)
    uri = URI.parse(request.url)
    expect(uri.fragment).to be_nil
    URI.decode_www_form(uri.query)
  end

  # SDK 매개변수 여덟이 한 번씩 제 값으로 있고, 대소문자를 접어도 같은 이름이 둘 없다.
  def expect_sdk_parameters(request)
    sent = pairs(request)
    expect(sent.map { |name, _| name.downcase }.tally.values).to all(eq(1))
    expect(sent.to_h).to include("response_type" => "code", "client_id" => "c", "scope" => "openid",
                                 "redirect_uri" => ExtraParamsSpec::REDIRECT, "state" => request.state,
                                 "nonce" => request.nonce, "code_challenge_method" => "S256",
                                 "code_challenge" => a_string_matching(/\A[\w-]{43}\z/))
  end

  def refusal(extra_params, **)
    build(extra_params, **)
  rescue KeycloakSdk::ConfigError => e
    e
  else
    raise "expected a ConfigError"
  end

  [
    ["login_hint", "김 철수+a@ex.com"],
    %w[prompt login],
    %w[kc_idp_hint google],
    %w[max_age 0],
    ["claims", '{"id_token":{"acr":null}}'],
    ["ui_locales", "ko en"],
    ["acr_values", ""],
    ["acr_values", " \t"], # SDK 자신의 빈 값은 빠지지만(authorization_url_spec) 호출자가 준 값은 그대로 간다
    ["kc_action", "&state=x#f%41"],
    ["login_hint", [0x1F600].pack("U")],
    %w[approval_prompt auto],
    ["A.b_c~d-9", "x"],
    [:login_hint, "alice"]
  ].each do |name, value|
    it "sends #{name.inspect}=#{value.inspect} exactly as given" do
      request = build({ name => value })
      expect(pairs(request).select { |sent, _| sent == name.to_s }).to eq([[name.to_s, value]])
      expect(pairs(request).size).to eq(ExtraParamsSpec::SDK_NAMES.size + 1)
      expect_sdk_parameters(request)
    end
  end

  it "makes no request" do
    build({ login_hint: "alice" })
    refusal({ state: "x" })
    expect(WebMock).not_to have_requested(:any, /.*/)
  end

  it "sends an empty value as name=" do
    expect(URI.parse(build({ acr_values: "" }).url).query.split("&")).to include("acr_values=")
  end

  it "sends several, with names of either kind" do
    request = build({ :login_hint => "alice", "prompt" => "login" })
    expect(pairs(request).to_h).to include("login_hint" => "alice", "prompt" => "login")
    expect_sdk_parameters(request)
  end

  it "sends a value in another encoding as its UTF-8 text" do
    request = build({ login_hint: "\xE9".dup.force_encoding("ISO-8859-1"), acr_values: "é".encode("UTF-16LE"),
                      ui_locales: "é".b })
    expect(pairs(request).to_h).to include("login_hint" => "é", "acr_values" => "é", "ui_locales" => "é")
  end

  it "keeps the caller's own state, nonce and scopes" do
    request = build({ prompt: "login" }, state: "st", nonce: "no", scopes: %w[email])
    expect(pairs(request).to_h).to include("state" => "st", "nonce" => "no", "scope" => "openid email",
                                           "prompt" => "login")
  end

  it "sends exactly the SDK's parameters without extras" do
    plain = auth.create_authorization_request(redirect_uri: ExtraParamsSpec::REDIRECT)
    [plain, build(nil), build({})].each do |request|
      expect(pairs(request).map(&:first)).to match_array(ExtraParamsSpec::SDK_NAMES)
      expect_sdk_parameters(request)
    end
  end

  [*ExtraParamsSpec::RESERVED, *ExtraParamsSpec::RESERVED.map(&:upcase), "Client_Id", "STATE", "Redirect_Uri",
   :state].each do |name|
    it "refuses the reserved name #{name.inspect}" do
      expect(refusal({ name => "x" }).message).to eq(ExtraParamsSpec.reserved(name))
    end
  end

  ["", "a b", "a=b", "a&b", "#{[0x17F].pack('U')}tate", "state\n", "prompt\n", "\nprompt", "login_hint%00", "claims[]",
   "é", ExtraParamsSpec::BROKEN, "prompt".encode("UTF-16LE"), :"a b", nil, 1, ["prompt"]].each do |name|
    it "refuses the name #{name.inspect} without quoting it" do
      expect(refusal({ name => "x" }).message).to eq(ExtraParamsSpec::NAME)
    end
  end

  it "refuses a name given twice, ignoring case and the String/Symbol difference" do
    expect(refusal({ "prompt" => "login", "PROMPT" => "none" }).message).to eq(ExtraParamsSpec.duplicate("PROMPT"))
    expect(refusal({ "Prompt" => "login", "prompt" => "none" }).message).to eq(ExtraParamsSpec.duplicate("prompt"))
    expect(refusal({ :prompt => "login", "prompt" => "none" }).message).to eq(ExtraParamsSpec.duplicate("prompt"))
  end

  [nil, 0, true, :login, ["login"], { "a" => "b" }, ExtraParamsSpec::BROKEN, ExtraParamsSpec::BROKEN.b,
   ExtraParamsSpec::SURROGATE, "\x00\xD8".dup.force_encoding("UTF-16LE"), "a".dup.force_encoding("UTF-7")]
    .each do |value|
    it "refuses the value #{value.inspect} (#{value.class})" do
      expect(refusal({ login_hint: value }).message).to eq(ExtraParamsSpec.bad_value("login_hint"))
    end
  end

  [false, "prompt=login", 1, [%w[prompt login]]].each do |extra_params|
    it "refuses #{extra_params.inspect}, which is not a Hash" do
      expect(refusal(extra_params).message).to eq(ExtraParamsSpec::NOT_A_MAP)
    end
  end

  {
    { "state" => nil } => ExtraParamsSpec.reserved("state"),
    { "a b" => nil } => ExtraParamsSpec::NAME,
    { "prompt" => "x", "PROMPT" => nil } => ExtraParamsSpec.duplicate("PROMPT"),
    { "prompt" => nil, "a b" => "x" } => ExtraParamsSpec.bad_value("prompt")
  }.each do |extra_params, message|
    it "judges #{extra_params.inspect} entry by entry — name, reserved, duplicate, value" do
      expect(refusal(extra_params).message).to eq(message)
    end
  end

  it "judges redirect_uri first" do
    expect { auth.create_authorization_request(redirect_uri: "cb", extra_params: { state: "x" }) }
      .to raise_error(KeycloakSdk::ConfigError, "invalid redirect_uri: not an absolute URI (RFC 6749 §3.1.2)")
  end

  it "judges the extras before the verifier is generated" do
    allow(SecureRandom).to receive(:urlsafe_base64).and_call_original
    refusal({ state: "x" }, state: "s", nonce: "n")
    expect(SecureRandom).not_to have_received(:urlsafe_base64)
  end

  ExtraParamsSpec::CANARY.then do |canary|
    [{ "client_secret" => canary }, { "a b" => canary }, { "prompt" => "login", "PROMPT" => canary },
     { "login_hint" => "#{canary}\xFF" }, { "login_hint" => "#{canary}\xFF".b },
     { "login_hint" => canary.dup.force_encoding("UTF-7") }, { "login_hint" => [canary] }, canary]
      .each_with_index do |extra_params, index|
        it "carries the value neither in its text nor in its cause (#{index})" do
          error = refusal(extra_params)
          expect(error.cause).to be_nil
          expect(ExtraParamsSpec.renderings(error)).not_to include(ExtraParamsSpec::CANARY)
        end
      end
  end
end
