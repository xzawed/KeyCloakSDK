# frozen_string_literal: true

require "spec_helper"
require "base64"
require "fileutils"
require "json"
require "tmpdir"
require_relative "../support/mtls_server"

# TLS trust anchor + client identity (mTLS) — `tls_ca_file:` · `tls_client_cert:` · `tls_client_key:`.
#
# A local HTTPS IdP that **requires** a client certificate from the test CA serves the three lanes — the token grant
# (`@form_http`), the JWKS fetch (`@jwks_http`) and admin (its own client-credentials grant, then the REST call). Per
# lane: CA + identity → succeeds and the server saw the client certificate; unset → fails on the untrusted server
# certificate (today's behaviour, a control); CA without an identity → fails at the handshake. Neither failure
# reaches the request handler.
RSpec.describe KeycloakSdk::KeycloakClient do
  around do |example|
    WebMock.disable!
    example.run
  ensure
    WebMock.enable!
  end

  let(:dir) { Dir.mktmpdir("mtls") }
  let(:ca) { File.join(MtlsServer::FIXTURES, "ca.pem") }
  let(:client_cert) { File.join(MtlsServer::FIXTURES, "client.pem") }
  let(:client_key) { File.join(dir, "client-key.pem").tap { |p| File.write(p, MtlsServer.pem("client-key.pem")) } }

  after { FileUtils.remove_entry(dir) }

  def expected_hits(lane)
    token = ["POST", "/realms/r/protocol/openid-connect/token"]
    {
      token: [token],
      # The cold load, then the one forced refetch the unknown kid earns (rate limit: one per window).
      jwks: [["GET", "/realms/r/protocol/openid-connect/certs"]] * 2,
      admin: [token, ["GET", "/admin/realms/r/users?username=x"]]
    }.fetch(lane)
  end

  # A JWT whose kid the JWKS does not hold — validation has to fetch the JWKS before it can refuse.
  def unresolvable
    enc = ->(h) { Base64.urlsafe_encode64(JSON.generate(h), padding: false) }
    "#{enc.call(alg: 'RS256', typ: 'JWT', kid: 'k1')}.#{enc.call(sub: 's')}.c2ln"
  end

  def config(url, setting)
    tls = {}
    tls[:tls_ca_file] = ca if %i[ca_and_identity ca_only].include?(setting)
    tls.merge!(tls_client_cert: client_cert, tls_client_key: client_key) if setting == :ca_and_identity
    KeycloakSdk::Config.new(server_url: url, realm: "r", client_id: "c", client_secret: "s", read_timeout: 5, **tls)
  end

  def call_lane(lane, setting)
    client = described_class.new(config(server.url, setting))
    case lane
    when :token then client.auth.client_credentials_token
    when :jwks then client.auth.validate(unresolvable)
    else client.admin.users.list(username: "x")
    end
  ensure
    client&.close
  end

  %i[token jwks admin].each do |lane|
    context "with the #{lane} lane" do
      let(:server) { MtlsServer.new }

      after { server.close }

      it "mtls: CA + client identity succeeds and presents the client certificate" do
        if lane == :jwks # fetched, then refused for the unknown kid — a failed fetch is a TransportError
          expect { call_lane(lane, :ca_and_identity) }.to raise_error(KeycloakSdk::TokenValidationError)
        else
          call_lane(lane, :ca_and_identity)
        end
        expect(server.requests.map { |v, p, _| [v, p] }).to eq(expected_hits(lane))
        expect(server.requests.map(&:last).uniq).to eq(["keycloaksdk-test-client"])
      end

      it "mtls: unset fails on the untrusted server certificate (control)" do
        expect { call_lane(lane, :unset) }.to raise_error(KeycloakSdk::TransportError)
        expect(server.requests).to eq([])
        expect(server.failure_seen?).to be(true)
        expect(server.failures.join).not_to include("peer did not return a certificate")
      end

      it "mtls: CA without a client identity fails at the handshake" do
        expect { call_lane(lane, :ca_only) }.to raise_error(KeycloakSdk::TransportError)
        expect(server.requests).to eq([])
        expect(server.failure_seen?("peer did not return a certificate")).to be(true), server.failures.inspect
      end
    end
  end

  describe "mtls config" do
    def build(**tls) = KeycloakSdk::Config.new(server_url: "https://kc.example", realm: "r", client_id: "c", **tls)

    it "mtls: is unset by default" do
      c = build
      expect([c.tls_ca_file, c.tls_client_cert, c.tls_client_key]).to eq([nil, nil, nil])
    end

    it "mtls: accepts readable files" do
      c = build(tls_ca_file: ca, tls_client_cert: client_cert, tls_client_key: client_key)
      expect(c.tls_client_key).to eq(client_key)
    end

    it "mtls: accepts a certificate without a separate key (combined PEM)" do
      combined = File.join(dir, "combined.pem")
      File.write(combined, File.read(client_cert) + File.read(client_key))
      expect(build(tls_client_cert: combined).tls_client_cert).to eq(combined)
    end

    it "mtls: refuses a key without a certificate" do
      expect { build(tls_client_key: client_key) }
        .to raise_error(KeycloakSdk::ConfigError, "tls_client_key requires tls_client_cert")
    end

    %i[tls_ca_file tls_client_cert tls_client_key].each do |field|
      { "missing" => :missing, "a directory" => :dir, "an empty string" => :empty, "not a String" => :int }
        .each do |label, kind|
        it "mtls: refuses #{field} that is #{label}, naming only the field" do
          bad = { missing: File.join(dir, "secret-missing.pem"), dir: dir, empty: "", int: 42 }[kind]
          tls = field == :tls_client_key ? { tls_client_cert: client_cert } : {}
          expect { build(**tls, field => bad) }.to raise_error(KeycloakSdk::ConfigError) { |e|
            expect(e.message).to eq("#{field} is not a readable file")
            expect(e.cause).to be_nil
          }
        end
      end
    end

    { "certificate" => :tls_client_cert, "key" => :tls_client_key, "ca" => :tls_ca_file }.each do |which, field|
      it "mtls: an unloadable #{which} PEM is a config error naming the field" do
        junk = File.join(dir, "junk.pem").tap { |p| File.write(p, "not a pem\n") }
        message = if field == :tls_ca_file
                    "tls_ca_file could not be loaded as PEM certificates"
                  else
                    "tls_client_cert/tls_client_key could not be loaded as a PEM certificate and key"
                  end
        config = build(tls_client_cert: client_cert, tls_client_key: client_key, field => junk)
        expect { described_class.new(config) }
          .to raise_error(KeycloakSdk::ConfigError, message) { |e| expect(e.cause).to be_nil }
      end
    end
  end
end
