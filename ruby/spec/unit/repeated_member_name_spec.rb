# frozen_string_literal: true

require "spec_helper"
require_relative "../support/framing_server"

# Repeated member name (batch r) — a token or introspection body in which some JSON object, at any depth (inside arrays
# too), names a member more than once cannot be used: which value a parser keeps is open (RFC 8259 §4 · RFC 7493
# §2.3), so two readers of the same bytes disagree. Names are compared after JSON unescaping ("\u0061ctive" is
# "active"); the same name in two different objects is fine.
#
#   · 200 (application/json): refused like a 200 that is not UTF-8 — `AuthError`, no OAuth code, nothing used (no token,
#     no `active`, the admin self-grant sends no admin request). The message ends with
#     `token response names a member more than once` (grants · provider · admin self-grant) or
#     `introspection response names a member more than once`, and never quotes a name or value.
#   · any other status: an unusable body (repeated name · not UTF-8 · unpaired surrogate) carries no OAuth code — the
#     status still decides the verdict and the class.
#   · at 200 the Content-Type gate comes first: a media type that is not exactly application/json (trimmed of SP · HTAB
#     only) is refused with the Content-Type suffix whatever the body is.
#
# ⚠️ main's Ruby lane refused the repeated-name 200s only because the dev lockfile has json 3.2.0, which raises on a
# duplicate key (quoting it); `json` is not a gemspec dependency and json 2.x keeps the last value. So every cell runs
# twice: with the locked parser and with one that keeps the last value (json 2.x semantics — `allow_duplicate_key`),
# and the verdict must not move. The scanner itself is pinned directly below (it never consults the parser's view of
# duplicates).
module RepeatedMemberNameSpec
  TOKEN_URL = "https://kc.example.com/realms/demo/protocol/openid-connect/token"
  INTROSPECT_URL = "#{TOKEN_URL}/introspect".freeze
  USER_URL = "https://kc.example.com/admin/realms/demo/users/u1"
  VERIFIER = "#{'ocelotverifier' * 3}xx".freeze
  TOKEN_PHRASE = "token response names a member more than once"
  INTROSPECTION_PHRASE = "introspection response names a member more than once"
  PLANTED = %w[zq9name zq9value].freeze
  TOKF = '"access_token":"AT-ok","token_type":"Bearer","expires_in":300'
  ACT = '"active":true,"sub":"u1"'
  BAD = [0xC3, 0x28].pack("C*").freeze # not UTF-8
  BOM = [0xEF, 0xBB, 0xBF].pack("C*").freeze # the UTF-8 byte order mark (batch s)
  BOM_ERROR = "#{BOM}{\"error\":\"invalid_grant\"}".b.freeze

  def self.token(rest) = "{#{TOKF},#{rest}}"
  def self.intro(rest) = "{#{ACT},#{rest}}"
  def self.bytes(*parts) = parts.map(&:b).join

  # 200 application/json — refused, no code, the pinned phrase.
  TOKEN_REPEATED = {
    "r2 a repeated access_token" => '{"access_token":"JA","token_type":"Bearer","expires_in":60,"access_token":"JB"}',
    "r1 a repeated error (a code, then empty)" => token('"error":"invalid_grant","error":""'),
    "w3 a repeated error (empty, then a code)" => token('"error":"","error":"invalid_grant"'),
    "r6 a repeated name in a nested object" => token('"o":{"a":1,"a":2}'),
    "a repeated name in an object inside an array" => token('"q":[{"a":1},{"b":1,"b":2}]'),
    "a repeated name three levels down" => token('"q":[[{"o":{"a":[],"a":{}}}]]'),
    "w2 an escaped repeat of access_token" =>
      '{"access_token":"JA","token_type":"Bearer","expires_in":60,"\u0061ccess_token":"JB"}',
    "an escaped repeat of error" => token('"error":"invalid_grant","\u0065rror":"temporarily_unavailable"'),
    "a non-ASCII name escaped on one side" => token('"\u00e9":1,"é":2'),
    "the planted name" => token('"zq9name":"zq9value","zq9name":"zq9value"')
  }.freeze

  INTRO_REPEATED = {
    "s2 active false, then true" => '{"active":false,"sub":"u1","active":true}',
    "v1 active true, then false" => '{"active":true,"sub":"u1","active":false}',
    "v2 an escaped repeat of active" => '{"active":false,"sub":"u1","\u0061ctive":true}',
    "s1 a repeated error (a code, then empty)" => intro('"error":"invalid_grant","error":""'),
    "v3 a repeated error (empty, then a code)" => intro('"error":"","error":"invalid_grant"'),
    "s6 a repeated name in a nested object" => intro('"o":{"a":1,"a":2}'),
    "a repeated name in an object inside an array" => intro('"q":[{"a":1},{"b":1,"b":2}]'),
    "an escaped repeat of error" => intro('"error":"invalid_grant","\u0065rror":"temporarily_unavailable"'),
    "the planted name" => intro('"zq9name":"zq9value","zq9name":"zq9value"')
  }.freeze

  # 200 application/json — still a success (controls: they pass on main too).
  TOKEN_CONTROLS = {
    "y4 the same name in different objects" => token('"p":{"a":1},"q":[{"a":2},{"a":3}]'),
    "a member named like its parent's" => token('"a":{"a":1}'),
    "a value that spells a repeated member" => token('"x":"\"x\":1,\"x\":2"'),
    "an escaped name that differs" => token('"\u0061":1,"b":2')
  }.freeze

  INTRO_CONTROLS = {
    "z4 the same name in different objects" => intro('"p":{"a":1},"q":[{"a":2},{"a":3}]'),
    "a member named like its parent's" => intro('"a":{"a":1}')
  }.freeze

  # An error status whose body cannot be used — no code; the status still decides.
  ERROR_BODIES = {
    "r5 a repeated error" => '{"error":"invalid_grant","error":"temporarily_unavailable"}',
    "an escaped repeat of error" => '{"error":"invalid_grant","\u0065rror":"temporarily_unavailable"}',
    "y3 a unique error beside a repeated member" => '{"error":"invalid_grant","x":1,"x":2}',
    "a unique error beside a repeat inside an array" => '{"error":"invalid_grant","o":[{"x":1,"x":2}]}',
    "r3 a body that is not UTF-8" => bytes('{"error":"invalid_grant","error_description":"', BAD, '"}'),
    "x1 an unpaired surrogate escape" => '{"error":"invalid_grant","error_description":"\ud800"}',
    "the planted name" => '{"error":"invalid_grant","zq9name":"zq9value","zq9name":"zq9value"}'
  }.freeze
  ERROR_CONTROL = '{"error":"invalid_grant","error_description":"d"}'

  LANES = {
    "client_credentials" => :token, "refresh" => :token, "exchange_code" => :token, "provider" => :token,
    "admin self-grant" => :token, "introspect" => :introspection
  }.freeze

  # The second parser: json 2.x keeps the last value of a repeated name — so does json 3 given `allow_duplicate_key`.
  PARSERS = { "the locked json" => false, "a parser that keeps the last value (json 2.x)" => true }.freeze

  module_function

  def scanner = KeycloakSdk.const_get(:TokenResponse)

  def config(url = "https://kc.example.com")
    KeycloakSdk::Config.new(server_url: url, realm: "demo", client_id: "svc", client_secret: "zebrasecretjk")
  end

  def provider(cfg)
    http = KeycloakSdk::Http.build(cfg) do |f|
      f.request :url_encoded
      f.response :json, content_type: /\bjson$/
    end
    KeycloakSdk::ClientCredentialsTokenProvider.new(config: cfg, http: http)
  end

  # One lane on a fresh client (no token cache carries over) — the value it returns.
  def call(lane, cfg = config)
    kc = KeycloakSdk::KeycloakClient.new(cfg)
    return provider(cfg).access_token if lane == "provider"
    return kc.admin.users.get("u1") if lane == "admin self-grant"
    return kc.auth.introspect("tok").active if lane == "introspect"

    grant(kc.auth, lane).access_token
  end

  def grant(auth, lane)
    case lane
    when "client_credentials" then auth.client_credentials_token
    when "refresh" then auth.refresh(refresh_token: "rt-value")
    else auth.exchange_code(code: "code-value", code_verifier: VERIFIER, redirect_uri: "http://localhost/cb")
    end
  end

  # Every text an error renders — its own and its cause chain's (message · inspect · ivars), and the full message.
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
end

# The scanner on its own — [body, repeated?]. Only a whole, well-formed JSON text with a repeat is true.
module RepeatedMemberNameScans
  SCANS = [
    ['{"a":1,"a":2}', true], ['{"a":1,"b":2}', false], ['{"a":{"a":1}}', false],
    ['{"p":{"a":1},"q":[{"a":2},{"a":3}]}', false], ['[{"a":1,"a":2}]', true], ['[[{"o":{"a":[],"a":{}}}]]', true],
    ['{"\u0061":1,"a":2}', true], ['{"\u00e9":1,"é":2}', true], ['{"\u00E9":1,"\u00e9":2}', true],
    ['{"a\u0062":1,"ab":2}', true], ['{"x":"\"a\":1,\"a\":2"}', false], ['{"a":"\\\\","a":1}', true],
    ['{"a":"\\","a":1}', false],
    ['{"a\\"b":1,"a\\"b":2}', true], ['{"a\\\\":1,"a\\\\":2}', true], ['{"a\\\\":1,"a":2}', false],
    [%({"a":1 , "a" : 2}), true], [%({"a":1,\r\n\t"a":2}), true], [%( {"a":1,"a":2} ), true],
    ['{"a":1/*,"a":2*/}', false], ['{"a":1,/*x*/"a":2}', true], [%({"a":1,// x\n"a":2}), true],
    ['/*x*/{"a":1,"a":2}', true], ['{"a":1,"a":2}// x', true], ['{"a":1,"a":2}/x', false],
    ['{"a":[1,true,null,-1.5e3,"s"],"a":2}', true], ['{"":1,"":2}', true], ['{"":1,"a":2}', false],
    ['{"a":1,"a":2', false], ['{"a":1,"a":2}}', false], ['{"a":1,"a":2} x', false], ['{"a":1,"a":2,}', false],
    ['{"a" 1,"a":2}', false], ['{"a":1 "a":2}', false], ['{"a":1,"a":2]', false], ['["a":1]', false],
    ['{"a":1,"a":"x}', false], ['{"a":1,"a":2/*}', false], ['{"a":1,"a":2}/', false], ['{"a":1,"a":}', false],
    ['{"a":1,2:3}', false], ['{"a":\\,"a":1}', false], [%({"a":1,"a":2}\u0000), false], ["", false],
    ["not json", false], ['"x"', false], ["1", false], ["[]", false], ["{}", false], ["{\"a\":1,\"\\", false],
    ["1,2", false], ["[}", false], ["{]", false], ['[{"a":1,"a":2}}', false],
    ['{"\ud800":1,"\ud800":2}', false], [%(\xEF\xBB\xBF{"a":1,"a":2}), false],
    ["#{'[' * 90}{\"a\":1,\"a\":2}#{']' * 90}", true], ["#{'[' * 200}{\"a\":1,\"a\":2}#{']' * 200}", false]
  ].freeze
end

# Not UTF-8 comes first whatever else is wrong with the body — [cell, body built around a lane's head members]. The
# backslash of the unpaired surrogate escape is built from its byte, never typed as an escape.
module NotUtf8FirstCells
  FF = 0xFF.chr # never valid in UTF-8
  NUL = 0x00.chr
  BACKSLASH = 0x5C.chr

  # What json 2.x makes of an unpaired low surrogate escape: a String that is not valid UTF-8 (ED B0 80).
  LONE_LOW = [0xED, 0xB0, 0x80].pack("C*").force_encoding(Encoding::UTF_8).freeze

  def self.bytes(*parts) = parts.map(&:b).join
  def self.low_escape = "#{BACKSLASH}udc00"

  CELLS = {
    "not UTF-8 then a trailing 0x00" => ->(head) { bytes("{#{head},\"x\":\"", FF, '"}', NUL) },
    "FF 00" => ->(_) { bytes(FF, NUL) },
    "{ then FF" => ->(_) { bytes("{", FF) },
    "not UTF-8 beside an unpaired surrogate escape" =>
      ->(head) { bytes("{#{head},\"x\":\"", FF, "\",\"y\":\"#{BACKSLASH}ud800\"}") }
  }.freeze
end

# N (batch t · registry body-nul-tests-unpinned) — a body holding a 0x00 byte cannot be used. Each builds a body around
# an object's members (a lane's head, or an `error`). The 0x00 inside a string is unescaped.
module NulByteCells
  NUL = 0x00.chr
  ERROR = '"error":"invalid_grant"'

  def self.bytes(*parts) = parts.map(&:b).join

  CELLS = {
    "one 0x00 after the JSON value" => ->(members) { bytes("{#{members}}", NUL) },
    "an unescaped 0x00 inside a string value" => ->(members) { bytes("{#{members},\"x\":\"a", NUL, 'b"}') },
    "the JSON text in UTF-16LE without a BOM" => ->(members) { "{#{members}}".encode(Encoding::UTF_16LE).b },
    "the JSON text in UTF-16BE without a BOM" => ->(members) { "{#{members}}".encode(Encoding::UTF_16BE).b }
  }.freeze
end

# C1 (batch t · registry content-type-duplicate-divergent) — the Content-Type field line(s) of a 200 whose body is
# usable. Every cell is refused with the Content-Type suffix; the controls (one line, no comma) are still used.
module DuplicateContentTypeCells
  CELLS = {
    "D1 application/json twice" => ["application/json", "application/json"],
    "D2 application/json then text/plain" => ["application/json", "text/plain"],
    "D3 text/plain then application/json" => ["text/plain", "application/json"],
    "D4 application/json then application/json; charset=utf-8" =>
      ["application/json", "application/json; charset=utf-8"],
    "D6 one line application/json, text/plain" => ["application/json, text/plain"],
    "D7 application/json; charset=utf-8 then text/plain" => ["application/json; charset=utf-8", "text/plain"],
    "D8 one line application/json; charset=utf-8, text/plain" => ["application/json; charset=utf-8, text/plain"],
    "D9 one line application/json; x=\"a,b\"" => ['application/json; x="a,b"']
  }.freeze
  CONTROLS = {
    "application/json" => ["application/json"],
    "application/json; charset=utf-8" => ["application/json; charset=utf-8"],
    "Application/JSON" => ["Application/JSON"],
    "SP around application/json" => [" application/json "]
  }.freeze
  # Every call path of C1 — the three grants (the code exchange with and without a nonce), the provider, the admin
  # facade's own grant and introspection.
  LANES = ["client_credentials", "refresh", "exchange_code", "exchange_code with nonce", "provider", "admin self-grant",
           "introspect"].freeze
end

RSpec.describe "repeated member name" do # rubocop:disable RSpec/DescribeClass
  let(:spec) { RepeatedMemberNameSpec }

  def stub_lane(lane, status:, body:, type: "application/json")
    url = lane == "introspect" ? spec::INTROSPECT_URL : spec::TOKEN_URL
    stub_request(:post, url).to_return(status: status, body: body.b, headers: { "Content-Type" => type }.compact)
    stub_request(:get, spec::USER_URL)
      .to_return(status: 200, body: '{"id":"u1","username":"u1"}', headers: { "Content-Type" => "application/json" })
  end

  def failure(lane)
    value = spec.call(lane)
    raise "no error — the lane returned #{value.inspect}"
  rescue KeycloakSdk::AuthError => e
    e
  end

  def phrase(lane) = lane == "introspect" ? spec::INTROSPECTION_PHRASE : spec::TOKEN_PHRASE

  def what(lane) = lane == "introspect" ? "introspection" : "token"

  def head(lane) = lane == "introspect" ? spec::ACT : spec::TOKF

  def content_type_suffix(lane) = "#{what(lane)} response Content-Type is not application/json"

  def expect_no_admin_request
    expect(a_request(:get, spec::USER_URL)).not_to have_been_made
  end

  def expect_nothing_planted(err)
    spec.renderings(err).each { |text| spec::PLANTED.each { |planted| expect(text).not_to include(planted) } }
  end

  RepeatedMemberNameSpec::PARSERS.each do |parser, keeps_last|
    context "with #{parser}" do
      if keeps_last
        before do
          allow(JSON).to receive(:parse).and_wrap_original do |original, *args, **kwargs|
            original.call(*args, **kwargs, allow_duplicate_key: true)
          end
        end
      end

      RepeatedMemberNameSpec::LANES.each do |lane, kind|
        token = kind == :token
        repeated = token ? RepeatedMemberNameSpec::TOKEN_REPEATED : RepeatedMemberNameSpec::INTRO_REPEATED
        controls = token ? RepeatedMemberNameSpec::TOKEN_CONTROLS : RepeatedMemberNameSpec::INTRO_CONTROLS

        repeated.each do |cell, body|
          it "refuses #{cell} at 200 on #{lane}: no code, nothing used, the pinned phrase" do
            stub_lane(lane, status: 200, body: body)
            err = failure(lane)
            expect(err.message).to end_with(phrase(lane))
            expect(err.oauth_error).to be_nil
            expect_no_admin_request
            expect_nothing_planted(err)
          end
        end

        controls.each do |cell, body|
          it "still accepts #{cell} on #{lane} (control)" do
            stub_lane(lane, status: 200, body: body)
            expect(spec.call(lane)).to be_truthy
          end
        end

        RepeatedMemberNameSpec::ERROR_BODIES.each do |cell, body|
          [400, 201].each do |status|
            it "carries no code for #{cell} at #{status} on #{lane}; the status still decides" do
              stub_lane(lane, status: status, body: body)
              err = failure(lane)
              expect(err.oauth_error).to be_nil
              expect(err.message).to include("HTTP #{status}")
              expect_no_admin_request
              expect_nothing_planted(err)
            end
          end
        end

        it "still carries the code of a usable error body at 400 and 201 on #{lane} (control)" do
          [400, 201].each do |status|
            stub_lane(lane, status: status, body: spec::ERROR_CONTROL)
            expect(failure(lane).oauth_error).to eq("invalid_grant")
          end
        end

        # The family's order: not UTF-8 → unpaired surrogate → repeated name. Ruby's parser is the surrogate check —
        # json raises on "\ud800" in every version, so that body keeps the lane's parse wording.
        it "names the first failing check when a 200 body fails two (family order) on #{lane}" do
          stub_lane(lane, status: 200, body: spec.bytes("{#{head(lane)},\"x\":\"", spec::BAD, '","x":1}'))
          expect(failure(lane).message).to end_with("#{what(lane)} response is not valid UTF-8")
          stub_lane(lane, status: 200, body: "{#{head(lane)},\"x\":\"\\ud800\",\"x\":1}")
          expect(failure(lane).message).to end_with("#{what(lane)} response is not valid JSON")
        end

        # R3 — the Content-Type gate comes before the body is judged (y1 y2 · z1 z2 and the repeated error).
        {
          "y1 a body that is not UTF-8" => [RepeatedMemberNameSpec::BAD],
          "y2 a repeated name" => ['","o":{"a":1,"a":2},"z":"'],
          "w3 a repeated error (empty, then a code)" => ['","error":"","error":"invalid_grant","z":"']
        }.each do |cell, middle|
          it "refuses #{cell} under text/plain at 200 with the Content-Type suffix on #{lane}" do
            stub_lane(lane, status: 200, body: spec.bytes("{#{head(lane)},\"x\":\"", *middle, '"}'),
                            type: "text/plain")
            err = failure(lane)
            expect(err.message).to end_with(content_type_suffix(lane))
            expect(err.oauth_error).to be_nil
            expect_no_admin_request
          end
        end

        # Batch s (N1–N4) — a body whose first three bytes are the UTF-8 BOM (EF BB BF) cannot be used. At 200
        # application/json it is refused exactly like a body that is not JSON, whatever follows the BOM (L1 · L2 · L2e);
        # at any other status it carries no code (L3); a 200 under another media type gets the Content-Type suffix (L4).
        # Family order: not UTF-8 → leading BOM → unpaired surrogate → repeated name (L5). Only byte 0 counts (control).
        # Ruby met these on main 1b6ac8b8 — json refuses the BOM, so the body is unreadable — this pins it.
        {
          "L1 a usable body" => ->(head) { "{#{head}}" },
          "L2 a repeated name" => ->(head) { "{#{head},\"zq9name\":\"zq9value\",\"zq9name\":1}" },
          "L2e an error" => ->(_) { '{"error":"invalid_grant"}' }
        }.each do |cell, build|
          it "refuses a leading BOM before #{cell} at 200 like a body that is not JSON on #{lane}" do
            stub_lane(lane, status: 200, body: "not json")
            not_json = failure(lane).message
            stub_lane(lane, status: 200, body: spec.bytes(spec::BOM, build.call(head(lane))))
            err = failure(lane)
            expect(err.message).to eq(not_json)
            expect(err.oauth_error).to be_nil
            expect_no_admin_request
            expect_nothing_planted(err)
          end
        end

        [400, 201].each do |status|
          it "carries no code for a leading BOM before an error at #{status} on #{lane} (L3)" do
            stub_lane(lane, status: status, body: spec::BOM_ERROR)
            err = failure(lane)
            expect(err.oauth_error).to be_nil
            expect(err.message).to include("HTTP #{status}")
            expect_no_admin_request
          end
        end

        { "text/plain" => "text/plain", "no Content-Type" => nil }.each do |shape, type|
          it "refuses a leading BOM before an error at 200 under #{shape} with the Content-Type suffix on #{lane}" do
            stub_lane(lane, status: 200, body: spec::BOM_ERROR, type: type)
            err = failure(lane)
            expect(err.message).to end_with(content_type_suffix(lane))
            expect(err.oauth_error).to be_nil
            expect_no_admin_request
          end
        end

        # L5 failed on main 1b6ac8b8 (12 examples · both parsers · every lane): Ruby parsed before it checked UTF-8 and
        # json refuses the BOM, so the body got the leading-BOM result ("… response is not valid JSON").
        it "names not UTF-8 before a leading BOM at 200 on #{lane} (L5 — family order)" do
          stub_lane(lane, status: 200, body: spec.bytes(spec::BOM, "{#{head(lane)},\"x\":\"", spec::BAD, '"}'))
          expect(failure(lane).message).to end_with("#{what(lane)} response is not valid UTF-8")
        end

        it "still accepts a BOM that is not at byte 0 (leading BOM control) on #{lane}" do
          stub_lane(lane, status: 200, body: spec.bytes("{#{head(lane)},\"x\":\"", spec::BOM, '"}'))
          expect(spec.call(lane)).to be_truthy
        end

        # Not UTF-8 comes first whatever else is wrong with the body — a 0x00, an unpaired surrogate escape, a body that
        # does not parse (contract order: not UTF-8 → leading BOM → 0x00 → unpaired surrogate → repeated name), judged
        # from the raw bytes. On 644f4c11 (and main 1b6ac8b8) each of these was "… response is not valid JSON": the
        # parser failed before the UTF-8 check ran.
        NotUtf8FirstCells::CELLS.each do |cell, build|
          it "names not UTF-8 first for #{cell} at 200 on #{lane}: no code, no admin request" do
            stub_lane(lane, status: 200, body: build.call(head(lane)))
            err = failure(lane)
            expect(err.message).to end_with("#{what(lane)} response is not valid UTF-8")
            expect(err.oauth_error).to be_nil
            expect_no_admin_request
          end
        end

        # N (batch t · registry body-nul-tests-unpinned) — a body holding a 0x00 byte is unusable: at 200
        # application/json it is refused exactly like a body that is not JSON (around a usable body or an `error`), at
        # any other status it carries no code. A pin — Ruby met every cell on main f8b514c6 (json refuses each body).
        NulByteCells::CELLS.each do |cell, build|
          ["a usable body", "an error"].each do |inner|
            it "nul_byte: refuses #{cell} around #{inner} at 200 like a body that is not JSON on #{lane}" do
              stub_lane(lane, status: 200, body: "not json")
              not_json = failure(lane).message
              members = inner == "an error" ? NulByteCells::ERROR : head(lane)
              stub_lane(lane, status: 200, body: build.call(members))
              err = failure(lane)
              expect(err.message).to eq(not_json)
              expect(err.oauth_error).to be_nil
              expect_no_admin_request
            end
          end

          it "nul_byte: carries no code for #{cell} around an error at 400 on #{lane}; the status decides" do
            stub_lane(lane, status: 400, body: build.call(NulByteCells::ERROR))
            err = failure(lane)
            expect(err.oauth_error).to be_nil
            expect(err.message).to include("HTTP 400")
            expect_no_admin_request
          end
        end
      end
    end
  end

  # The parsed-string check stays after the raw-bytes one (`Http.utf8?`): json 2.x decodes an unpaired low surrogate
  # escape — raw bytes that are UTF-8 — into a String that is not. The locked json 3 refuses that escape, so the
  # json 2.x result is simulated here (a pin: 644f4c11 gave the same verdict).
  describe "a parser that decodes an unpaired low surrogate escape into invalid UTF-8 (json 2.x)" do
    let(:cells) { NotUtf8FirstCells }

    before do
      allow(JSON).to receive(:parse).and_wrap_original do |original, text, *args, **kwargs|
        next original.call(text, *args, **kwargs) unless text.to_s.include?(cells.low_escape)

        parsed = original.call(text.sub(cells.low_escape, "zq9low"), *args, **kwargs)
        parsed.transform_values { |v| v == "zq9low" ? cells::LONE_LOW : v }
      end
    end

    RepeatedMemberNameSpec::LANES.each_key do |lane|
      it "names not UTF-8 at 200 on #{lane}: no code, no admin request" do
        stub_lane(lane, status: 200, body: "{#{head(lane)},\"x\":\"#{cells.low_escape}\"}")
        err = failure(lane)
        expect(err.message).to end_with("#{what(lane)} response is not valid UTF-8")
        expect(err.oauth_error).to be_nil
        expect_no_admin_request
      end
    end
  end

  describe "the scanner (json-version independent — it never asks the parser about duplicates)" do
    RepeatedMemberNameScans::SCANS.each do |body, want|
      it "#{want ? 'finds' : 'finds no'} a repeated member name in #{body.b.inspect[0, 60]}" do
        expect(spec.scanner.repeated_member_name?(body.b)).to be(want)
      end
    end

    it "takes the lane cells' bodies as the contract says, with no parser involved" do
      allow(JSON).to receive(:parse).and_raise("the scanner asked the parser") # plain names need no decoder
      expect(spec.scanner.repeated_member_name?(spec::TOKEN_REPEATED["r6 a repeated name in a nested object"]))
        .to be(true)
      expect(spec.scanner.repeated_member_name?(spec::TOKEN_CONTROLS["y4 the same name in different objects"]))
        .to be(false)
    end

    # One scan's seconds on the monotonic clock (a GC first, so no earlier garbage is collected inside it) and its
    # verdict.
    def scan_seconds(body, want)
      GC.start
      started = Process.clock_gettime(Process::CLOCK_MONOTONIC)
      found = spec.scanner.repeated_member_name?(body)
      elapsed = Process.clock_gettime(Process::CLOCK_MONOTONIC) - started
      expect(found).to be(want)
      elapsed
    end

    # The best of up to three scans, stopping at the first under `limit` (a linear scanner needs one).
    def best_seconds(body, want, limit = 0.0)
      best = Float::INFINITY
      3.times do
        best = [best, scan_seconds(body, want)].min
        break if best < limit
      end
      best
    end

    # Linear in the body (it is capped at 1 MiB): a long run of escapes inside one string, many short strings, many
    # escaped quotes. ⚠️ Not a wall-clock budget — the linear scanner took 1.08 s against a 1.0 s bound on a shared
    # runner (Ruby 4.0, CI run 47338165473). Each shape is scanned at n and at 16n units and the two times compared: a
    # linear scanner takes ≈ 16× as long, a quadratic one up to 256×. The bound is 48×. Each time is the best of three,
    # so a runner that is slow, or slowed for a moment, slows both sizes alike. 16n, not 4n: at 4n the bound has to sit
    # between 4× and 16×, and under SimpleCov (which slows the linear part only) a cache-defeating mutant of
    # `MemberNameScan#string_end` measured 9.9× against a bound of 8× (2026-12-04 — PR #1297). The short strings are 16
    # bytes, so the body at 16n (3.8 MB — past the cap on purpose) is long enough that a search re-reading the rest of
    # it for every string dominates (with 1-byte strings that mutant measured 68× against 48×).
    {
      "escapes in one string" => [25_000, true, ->(n) { ['{"a":"', "\\\\" * n, '","a":1}'].join }],
      "short strings" => [12_500, false, ->(n) { "[#{(['"xxxxxxxxxxxxxxxx"'] * n).join(',')}]" }],
      "escaped quotes" => [12_500, true, ->(n) { ['{"a":"', '\\"' * n, '","a":1}'].join }]
    }.each do |shape, (n, want, build)|
      it "scans 16× as many #{shape} in under 48× the time (linear ≈ 16×, a quadratic scanner up to 256×)" do
        small = best_seconds(build.call(n).b, want)
        large = best_seconds(build.call(16 * n).b, want, 48 * small)
        expect(large / small).to be < 48, "#{n} units #{small.round(5)} s, #{16 * n} units #{large.round(5)} s"
      end
    end
  end

  # R5 — the media type is trimmed of SP and HTAB only. net-http itself drops VT · FF (and NUL · CR) around a header
  # value before the SDK sees it (`line.strip` · `split(/\s*:\s*/)`), so these four cells run on a real socket: the SDK
  # reads the raw Content-Type line at its own framing hook. WebMock never reaches that hook.
  describe "the Content-Type line as sent (t1 t2 · u1 u2, real socket)" do
    around do |example|
      WebMock.disable!
      example.run
    ensure
      WebMock.enable!
    end

    let(:server) { FramingServer.new }
    let(:oidc) { "/realms/demo/protocol/openid-connect" }

    after { server.close }

    def reply(head_lines, body, status: "200 OK")
      ["HTTP/1.1 #{status}\r\n#{head_lines}Content-Length: #{body.bytesize}\r\nConnection: close\r\n\r\n", body]
    end

    def lane_with(lane, head_lines, body: "{#{head(lane)}}", status: "200 OK")
      path = lane == "introspect" ? "#{oidc}/token/introspect" : "#{oidc}/token"
      server.route(path) { reply(head_lines, body, status: status) }
      server.route("/admin/realms/demo/users/u1") { reply("Content-Type: application/json\r\n", '{"id":"u1"}') }
      return nonce_exchange(spec.config(server.url)) if lane == "exchange_code with nonce"

      spec.call(lane, spec.config(server.url))
    end

    # The code exchange that also checks a nonce (C1's fourth grant shape).
    def nonce_exchange(cfg)
      KeycloakSdk::KeycloakClient.new(cfg).auth
                                 .exchange_code(code: "code-value", code_verifier: spec::VERIFIER,
                                                redirect_uri: "http://localhost/cb", expected_nonce: "nonce-value")
                                 .access_token
    end

    def admin_requests = server.requests.count { |r| r.path.start_with?("/admin/") }

    def lane_error(lane, head_lines, **answer)
      value = lane_with(lane, head_lines, **answer)
      raise "no error — the lane returned #{value.inspect}"
    rescue KeycloakSdk::AuthError => e
      e
    end

    def content_type_lines(values) = values.map { |v| "Content-Type: #{v}\r\n" }.join

    # C1 (batch t · registry content-type-duplicate-divergent) — the value judged is the Content-Type field's value as
    # RFC 9110 §5.3 combines it: every Content-Type line in received order, joined with ", " (net-http's
    # `Net::HTTPHeader#[]` · `each_header` join exactly so — measured on main f8b514c6). A comma anywhere in it — a
    # second line, a list on one line, inside a quoted parameter — is not application/json. On main D1–D4 · D6 were
    # refused (the text before the first `;` held the comma), D7 only because the SDK also judges each raw line and
    # `text/plain` failed on its own (R5); D8 · D9 were used — the text before the first `;` was application/json in
    # the joined value and in the one raw line.
    DuplicateContentTypeCells::CELLS.each do |shape, values|
      DuplicateContentTypeCells::LANES.each do |lane|
        it "duplicate_content_type: refuses #{shape} at 200 on #{lane} with the Content-Type suffix" do
          err = lane_error(lane, content_type_lines(values))
          expect(err.message).to end_with(content_type_suffix(lane))
          expect(err.oauth_error).to be_nil
          expect(admin_requests).to eq(0)
        end
      end
    end

    # The order of checks does not move: a usable body's `error` counts at any Content-Type — at 400, and at 200 before
    # the Content-Type gate (controls; they pass on main too).
    DuplicateContentTypeCells::LANES.each do |lane|
      ["400 Bad Request", "200 OK"].each do |status|
        it "duplicate_content_type: still carries invalid_grant at #{status[0, 3]} under text/plain + " \
           "application/json on #{lane} (control)" do
          lines = content_type_lines(["text/plain", "application/json"])
          err = lane_error(lane, lines, body: '{"error":"invalid_grant"}', status: status)
          expect(err.oauth_error).to eq("invalid_grant")
          expect(admin_requests).to eq(0)
        end
      end
    end

    # Controls — one line without a comma is still used (the code exchange with a nonce needs a signed id_token to
    # succeed, so it has refusal cells only).
    DuplicateContentTypeCells::CONTROLS.each do |shape, values|
      (DuplicateContentTypeCells::LANES - ["exchange_code with nonce"]).each do |lane|
        it "duplicate_content_type: still accepts one line #{shape} on #{lane} (control)" do
          expect(lane_with(lane, content_type_lines(values))).to be_truthy
        end
      end
    end

    {
      "t1/u1 a VT after the media type" => "Content-Type: application/json\v\r\n",
      "t2/u2 an FF before the media type" => "Content-Type: \fapplication/json\r\n",
      "a NUL after the media type" => "Content-Type: application/json\u0000\r\n",
      "a CR after the media type" => "Content-Type: application/json\r\r\n",
      "a VT on a folded continuation line" => "Content-Type: application/json\r\n \v\r\n",
      "a second Content-Type line with a VT" => "Content-Type: application/json\r\nContent-Type: application/json\v\r\n"
    }.each do |shape, head_lines|
      ["client_credentials", "provider", "admin self-grant", "introspect"].each do |lane|
        it "refuses #{shape} on #{lane} with the Content-Type suffix" do
          err = begin
            lane_with(lane, head_lines)
            nil
          rescue KeycloakSdk::AuthError => e
            e
          end
          expect(err).to be_a(KeycloakSdk::AuthError)
          expect(err.message).to end_with(content_type_suffix(lane))
          expect(err.oauth_error).to be_nil
          expect(admin_requests).to eq(0)
        end
      end
    end

    # Controls — they pass on main too: SP · HTAB padding, parameters, a legal fold, a VT in another header.
    {
      "SP and HTAB padding" => "Content-Type: \t application/json \t\r\n",
      "a charset parameter" => "Content-Type: application/json; charset=utf-8\r\n",
      "a folded parameter" => "Content-Type: application/json\r\n ;charset=utf-8\r\n",
      "a VT in another header" => "X-Other: a\vb\r\nContent-Type: application/json\r\n"
    }.each do |shape, head_lines|
      %w[client_credentials introspect].each do |lane|
        it "accepts #{shape} on #{lane} (control)" do
          expect(lane_with(lane, head_lines)).to be_truthy
        end
      end
    end

    # Controls: the head is the final response's — an interim 1xx head and a chunked trailer are not.
    it "judges the final response's Content-Type, not an interim 1xx head's (control)" do
      interim = "HTTP/1.1 100 Continue\r\nContent-Type: text/plain\v\r\n\r\n"
      server.route("#{oidc}/token") { [interim, *reply("Content-Type: application/json\r\n", "{#{spec::TOKF}}")] }
      expect(spec.call("client_credentials", spec.config(server.url))).to eq("AT-ok")
    end

    it "judges no trailer line as the Content-Type (control)" do
      body = "{#{spec::TOKF}}"
      server.route("#{oidc}/token") do
        ["HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n",
         "#{body.bytesize.to_s(16)}\r\n#{body}\r\n0\r\nContent-Type: text/plain\v\r\n\r\n"]
      end
      expect(spec.call("client_credentials", spec.config(server.url))).to eq("AT-ok")
    end

    it "leaves logout alone — it reads no Content-Type (control)" do
      server.route("#{oidc}/logout") { ["HTTP/1.1 204 No Content\r\nContent-Type: application/json\v\r\n\r\n"] }
      kc = KeycloakSdk::KeycloakClient.new(spec.config(server.url))
      expect { kc.auth.logout(refresh_token: "rt") }.not_to raise_error
    end
  end
end
