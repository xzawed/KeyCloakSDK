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

  class Fixed
    def access_token = "AT"
  end

  module_function

  def admin(url)
    config = KeycloakSdk::Config.new(server_url: url, realm: REALM, client_id: "c", client_secret: "s")
    KeycloakSdk::Admin::AdminClient.new(config: config, token_provider: Fixed.new)
  end

  def reply(type, body)
    ["HTTP/1.1 200 OK\r\nContent-Type: #{type}\r\nContent-Length: #{body.bytesize}\r\nConnection: close\r\n\r\n", body]
  end

  # One call against a server whose `path` answers 200 with `type` and `body` — [:ok, value] or [class, message].
  def outcome(path, call, type, body)
    server = FramingServer.new
    server.route(path) { reply(type, body) }
    [:ok, call.call(admin(server.url))]
  rescue KeycloakSdk::Error => e
    [e.class, e.message]
  ensure
    server&.close
  end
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
  end
end
