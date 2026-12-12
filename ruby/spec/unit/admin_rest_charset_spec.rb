# frozen_string_literal: true

require "spec_helper"
require_relative "../support/framing_server"

# Admin REST charset (batch t T3 · registry ruby-admin-rest-charset) — a 2xx JSON body an admin facade call reads (lists
# and single objects) is decoded as UTF-8 whatever the response's `charset` parameter says, never by guessing an
# encoding from the bytes. RFC 8259 §8.1: JSON exchanged outside a closed ecosystem MUST be UTF-8; §11: no "charset"
# parameter is defined for application/json and adding one "really has no effect on compliant recipients".
#
# On main f8b514c6 faraday-net_http's `encoded_body` labelled the body with the declared charset before the admin
# connection's json middleware parsed it: a charset Ruby keeps as a dummy encoding (utf-16 · utf-32) made the
# middleware's `strip` raise, so a UTF-8 `[]` was a TransportError (n1 · n3); `charset=utf-16le` made json transcode
# UTF-16LE bytes into a usable `[]` (n2); a real 8-bit charset transcoded UTF-8 text into mojibake (n5). A body that
# is not UTF-8 JSON gets the lane's existing error for a 2xx body that does not parse — the one a `not json` body gets
# (n2 · n4). Non-2xx bodies are out of scope (their status decides).
#
# Real socket (`FramingServer`): the body bytes and the Content-Type line are exactly what the server wrote.
#
# Batch v adds the media type and the empty body: a facade read uses a 2xx body only under a Content-Type that is
# `application/json` by the token path's judge (`TokenResponse.json_typed?` — ASCII case ignored, SP · HTAB trimmed
# before the first `;`, a comma anywhere is not, no header is not), and never a 0-byte or whitespace-only body
# (RFC 8259 §2 — not JSON text). Each refused cell is compared with the `not json` control called first in the same
# example on the same call — same class, same message, and no message on the cause chain quotes the body. Measured on
# main f43ec4f5: `text/plain` · `application/jsonx` · no Content-Type and the rest gave the facade the body String,
# `application/problem+json` the parsed value (the json middleware reads `/\bjson$/`), the empty bodies nil, and
# `APPLICATION/JSON` · `application/json ;charset=utf-8` the unparsed String (the middleware's test is case-sensitive
# and does not trim).
#
# Batch w adds the top-level shape (registry admin-json-null-2xx-divergent): each of the ten facade reads uses a 2xx
# `application/json` body only when its top-level JSON value is the read's shape — a list read's an array, a get's an
# object. Any other top-level value (`null` included) fails like a `not json` body, compared with the control the same
# way. Keycloak 26.6 answers all ten with that shape.
module AdminRestCharsetSpec
  REALM = "r"
  BASE = "/admin/realms/#{REALM}".freeze

  # Every admin facade call that reads a 2xx JSON body — [path, call, list?].
  CALLS = {
    "users.list" => ["#{BASE}/users", ->(a) { a.users.list }, true],
    "users.get" => ["#{BASE}/users/u1", ->(a) { a.users.get("u1") }, false],
    "clients.list" => ["#{BASE}/clients", ->(a) { a.clients.list }, true],
    "clients.get" => ["#{BASE}/clients/c1", ->(a) { a.clients.get("c1") }, false],
    "groups.list" => ["#{BASE}/groups", ->(a) { a.groups.list }, true],
    "groups.get" => ["#{BASE}/groups/g1", ->(a) { a.groups.get("g1") }, false],
    "roles.list" => ["#{BASE}/roles", ->(a) { a.roles.list }, true],
    "roles.get" => ["#{BASE}/roles/n1", ->(a) { a.roles.get("n1") }, false],
    "realms.list" => ["/admin/realms", ->(a) { a.realms.list }, true],
    "realms.get" => ["#{BASE}x", ->(a) { a.realms.get("#{REALM}x") }, false]
  }.freeze

  E_ACUTE = "é" # é — two bytes in UTF-8 (C3 A9)

  # Cells that must be used — [Content-Type, the JSON text (UTF-8) of a list, of a single object].
  USED = {
    "n1 charset=utf-16 over a UTF-8 body" => ["application/json; charset=utf-16", "[]", "{}"],
    "n3 charset=utf-32 over a UTF-8 body" => ["application/json; charset=utf-32", "[]", "{}"],
    "charset=utf-16 over UTF-8 text beyond ASCII" =>
      ["application/json; charset=utf-16", %([{"id":"#{E_ACUTE}"}]), %({"id":"#{E_ACUTE}"})],
    "n5 charset=iso-8859-1 over UTF-8 text beyond ASCII" =>
      ["application/json; charset=iso-8859-1", %([{"id":"#{E_ACUTE}"}]), %({"id":"#{E_ACUTE}"})],
    "application/json over UTF-8 (control)" => ["application/json", %([{"id":"#{E_ACUTE}"}]), %({"id":"#{E_ACUTE}"})],
    "charset=utf-8 over UTF-8 (control)" => ["application/json; charset=utf-8", "[]", "{}"]
  }.freeze

  # Cells that must fail like a `not json` body — [Content-Type, the bytes of a list, of a single object].
  NOT_UTF8_JSON = {
    "n2 charset=utf-16le over a UTF-16LE body" =>
      ["application/json; charset=utf-16le", "[]".encode(Encoding::UTF_16LE).b, "{}".encode(Encoding::UTF_16LE).b],
    "n4 no charset over a UTF-16LE body" =>
      ["application/json", "[]".encode(Encoding::UTF_16LE).b, "{}".encode(Encoding::UTF_16LE).b],
    "charset=utf-16be over a UTF-16BE body" =>
      ["application/json; charset=utf-16be", "[]".encode(Encoding::UTF_16BE).b, "{}".encode(Encoding::UTF_16BE).b]
  }.freeze

  # The text batch v's cells carry in the name member — read back when used, never quoted by an error.
  MARKER = "v-marker"

  # Content-Types (nil: no Content-Type line) under which a perfect JSON body must fail like a `not json` body.
  MEDIA_REFUSED = {
    "text/plain" => "text/plain",
    "text/plain; charset=utf-8" => "text/plain; charset=utf-8",
    "no Content-Type" => nil,
    "application/problem+json" => "application/problem+json",
    "application/jsonx" => "application/jsonx",
    "application/json, text/plain (one line)" => "application/json, text/plain"
  }.freeze

  # Content-Types that are `application/json` by the judge — the value is used.
  MEDIA_USED = ["APPLICATION/JSON", "application/json ;charset=utf-8"].freeze

  # `application/json` bodies that are no JSON text — they must fail like a `not json` body.
  EMPTY = { "a 0-byte body" => "", "only whitespace" => " \t\r\n " }.freeze

  # Content-Types (nil: none) of a 204 — it cannot contain content (RFC 9110 §15.3.5), so there is no JSON text: it must
  # fail like a `not json` body.
  NO_CONTENT = {
    "204 with no Content-Type" => nil,
    "204 with Content-Type application/json" => "application/json"
  }.freeze

  # The marker batch w's cells carry — read back when used, never quoted by an error.
  W_MARKER = "w-marker"
  W_OBJECT = %({"id":"#{W_MARKER}"}).freeze
  W_ARRAY = "[#{W_OBJECT}]".freeze

  # Top-level JSON values that are neither an array nor an object — both kinds of read refuse them.
  SCALARS = { "null" => "null", "a string" => %("#{W_MARKER}"), "a number" => "0" }.freeze

  # A list read refuses like a `not json` body what is not an array, and uses an array.
  LIST_REFUSED = SCALARS.merge("true" => "true", "an empty object" => "{}", "an object holding the marker" => W_OBJECT)
  LIST_USED = { "an empty array" => "[]", "an array holding the marker" => W_ARRAY }.freeze

  # A get refuses like a `not json` body what is not an object, and uses an object.
  GET_REFUSED = SCALARS.merge("false" => "false", "an empty array" => "[]", "an array holding the marker" => W_ARRAY)
  GET_USED = { "an empty object" => "{}", "an object holding the marker" => W_OBJECT }.freeze

  class Fixed
    def access_token = "AT"
  end

  module_function

  def admin(url)
    config = KeycloakSdk::Config.new(server_url: url, realm: REALM, client_id: "c", client_secret: "s")
    KeycloakSdk::Admin::AdminClient.new(config: config, token_provider: Fixed.new)
  end

  # A 204 carries neither body nor Content-Length.
  def reply(type, body, status = 200)
    type_line = type ? "Content-Type: #{type}\r\n" : ""
    return ["HTTP/1.1 204 No Content\r\n#{type_line}Connection: close\r\n\r\n"] if status == 204

    ["HTTP/1.1 200 OK\r\n#{type_line}Content-Length: #{body.bytesize}\r\nConnection: close\r\n\r\n", body]
  end

  # One call against a server whose `path` answers 200 with `type` and `body` — [:ok, value] or [class, message].
  def outcome(path, call, type, body)
    error, value = attempt(path, call, type, body)
    error ? [error.class, error.message] : [:ok, value]
  end

  # One call like `outcome` (answering `status`) — [the SDK error or nil, the value or nil].
  def attempt(path, call, type, body, status = 200)
    server = FramingServer.new
    server.route(path) { reply(type, body, status) }
    [nil, call.call(admin(server.url))]
  rescue KeycloakSdk::Error => e
    [e, nil]
  ensure
    server&.close
  end

  # The surface's usual JSON text holding the marker (users name it `username`, the rest `name`).
  def marked(name, list)
    member = name.start_with?("users.") ? "username" : "name"
    object = %({"id":"x1","#{member}":"#{MARKER}"})
    list ? "[#{object}]" : object
  end

  # The messages of an error and of every cause under it.
  def chain_messages(error)
    messages = []
    while error && messages.size < 16
      messages << error.message
      error = error.cause
    end
    messages
  end
end

# Batch y3 (registry admin-list-element-shape-divergent): a list read's array must hold only JSON objects — any other
# element (`null` included) fails like a `not json` body. Compared with the control the same way as batch w.
module AdminRestCharsetElementSpec
  MARKER = AdminRestCharsetSpec::W_MARKER
  REFUSED = {
    "a null element" => "[null]",
    "a number element" => "[1]",
    "a string element" => %(["#{MARKER}"]),
    "a true element" => "[true]",
    "an empty-array element" => "[[]]",
    "an array element holding an object" => "[[{}]]",
    "a null after an object" => %([{"id":"#{MARKER}"},null]),
    "a number after objects" => %([{},{"#{MARKER}":1},1])
  }.freeze
  USED = {
    "an empty-object element" => "[{}]",
    "an object element holding the marker" => %([{"#{MARKER}":1}]),
    "two objects" => %([{},{"#{MARKER}":1}])
  }.freeze
end

RSpec.describe KeycloakSdk::Admin::AdminClient do
  let(:spec) { AdminRestCharsetSpec }

  around do |example|
    WebMock.disable!
    example.run
  ensure
    WebMock.enable!
  end

  AdminRestCharsetSpec::CALLS.each do |name, (path, call, list)|
    AdminRestCharsetSpec::USED.each do |cell, (type, list_json, object_json)|
      # `eq` compares the strings' bytes and encodings — a mojibake "Ã©" or a BINARY "é" is not the UTF-8 "é".
      it "admin_rest_charset: #{name} decodes #{cell} as UTF-8" do
        json = list ? list_json : object_json
        expect(spec.outcome(path, call, type, json.b)).to eq([:ok, JSON.parse(json)])
      end
    end

    AdminRestCharsetSpec::NOT_UTF8_JSON.each do |cell, (type, list_bytes, object_bytes)|
      it "admin_rest_charset: #{name} fails #{cell} exactly like a body that is not JSON" do
        not_json = spec.outcome(path, call, "application/json", "not json")
        expect(not_json.first).to be < KeycloakSdk::Error
        expect(spec.outcome(path, call, type, list ? list_bytes : object_bytes)).to eq(not_json)
      end
    end

    AdminRestCharsetSpec::MEDIA_USED.each do |type|
      it "admin_rest_charset: #{name} uses a JSON body under #{type}" do
        json = spec.marked(name, list)
        expect(spec.outcome(path, call, type, json.b)).to eq([:ok, JSON.parse(json)])
      end
    end

    # The body is perfect JSON (or none) — what is refused is the label or the emptiness, exactly like `not json`.
    {
      **AdminRestCharsetSpec::MEDIA_REFUSED.to_h { |cell, type| [cell, [type, :marked, 200]] },
      **AdminRestCharsetSpec::EMPTY.to_h { |cell, body| [cell, ["application/json", body, 200]] },
      **AdminRestCharsetSpec::NO_CONTENT.to_h { |cell, type| [cell, [type, "", 204]] }
    }.each do |cell, (type, body, status)|
      it "admin_rest_charset: #{name} refuses #{cell} with the error of a body that is not JSON" do
        control, _value = spec.attempt(path, call, "application/json", "not json")
        expect(control).to be_a(KeycloakSdk::Error)
        error, value = spec.attempt(path, call, type, (body == :marked ? spec.marked(name, list) : body).b, status)
        expect([error.class, error&.message, value]).to eq([control.class, control.message, nil])
        expect(spec.chain_messages(error).select { |m| m.include?(AdminRestCharsetSpec::MARKER) }).to eq([])
      end
    end

    # Batch w — the body is JSON text under `application/json`; what is refused is its top-level shape.
    (list ? AdminRestCharsetSpec::LIST_REFUSED : AdminRestCharsetSpec::GET_REFUSED).each do |cell, body|
      it "admin_rest_charset: #{name} refuses a top-level #{cell} with the error of a body that is not JSON" do
        control, _value = spec.attempt(path, call, "application/json", "not json")
        expect(control).to be_a(KeycloakSdk::Error)
        error, value = spec.attempt(path, call, "application/json", body.b)
        expect([error.class, error&.message, value]).to eq([control.class, control.message, nil])
        expect(spec.chain_messages(error).select { |m| m.include?(AdminRestCharsetSpec::W_MARKER) }).to eq([])
      end
    end

    (list ? AdminRestCharsetSpec::LIST_USED : AdminRestCharsetSpec::GET_USED).each do |cell, body|
      it "admin_rest_charset: #{name} uses a top-level #{cell}" do
        expect(spec.outcome(path, call, "application/json", body.b)).to eq([:ok, JSON.parse(body)])
      end
    end

    # Batch y3 — every element of a list read's array must be a JSON object.
    next unless list

    AdminRestCharsetElementSpec::REFUSED.each do |cell, body|
      it "admin_rest_charset: #{name} refuses a list with #{cell}, as it refuses a body that is not JSON" do
        not_json = spec.outcome(path, call, "application/json", "not json")
        expect(not_json.first).to be < KeycloakSdk::Error
        expect(spec.outcome(path, call, "application/json", body.b)).to eq(not_json)
        error, = spec.attempt(path, call, "application/json", body.b)
        expect(spec.chain_messages(error).grep(/w-marker/)).to eq([])
      end
    end

    AdminRestCharsetElementSpec::USED.each do |cell, body|
      it "admin_rest_charset: #{name} uses a list of #{cell}, element by element" do
        result = spec.outcome(path, call, "application/json", body.b)
        expect(result).to eq([:ok, JSON.parse(body)])
      end
    end
  end
end
