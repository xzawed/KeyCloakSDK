# frozen_string_literal: true

require "spec_helper"

# [측정 전용 · 병합 금지] iact — introspection and admin self-grant Content-Type cells against scripts/test/iact-idp.mjs
# (IACT_URL). One line per (call, cell): IACT|ruby|<call>|<cell>|<outcome>. No assertions beyond the line count.
RSpec.describe "iact content-type measure" do
  intro = %w[i0 i1 i2 i3 i4 i5 i6 i7 i8 s0 s1 s2 s3 s4 s5 s6 s7 s8 s9 u1 u2 v1 v2 v3 x2 z1 z2 z3 z4 f1 f2 f3 f4 f5 f6 f7 f8 f9 k1 k2 k3 k4 m1 m2 m3 m4 m5 m6 m7 m8 m9 k5 k6 m0]
  rcells = %w[r0 r1 r2 r3 r4 r5 r6 r7 r8 r9 t1 t2 w1 w2 w3 x1 y1 y2 y3 y4 e1 e2 e3 e4 e5 e6 e7 e8 e9 g1 g2 g3 h1 h2 h3 h4 h5 h6 d1 d2 d3 d4 d5 d6 n1 n2 n3 n4 d7 d8 d9 h7 h8 d0]
  admin = %w[a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 b0 b1 b2 b3] + rcells
  url = ENV.fetch("IACT_URL", nil)

  before { WebMock.allow_net_connect! }
  after { WebMock.disable_net_connect!(allow_localhost: false) }

  def iact_err(err)
    case err
    when KeycloakSdk::AuthError then "#{err.class}|code=#{err.oauth_error}|msg=#{err.message}"
    when KeycloakSdk::AdminError then "#{err.class}|code=|status=#{err.status}|msg=#{err.message}"
    else "#{err.class}|code=|msg=#{err.message}"
    end
  end

  it "prints one line per call x cell" do
    skip "IACT_URL unset" if url.nil?
    lines = []
    intro.each do |cell|
      kc = KeycloakSdk::KeycloakClient.new(
        KeycloakSdk::Config.new(server_url: url, realm: "ia#{cell}", client_id: "app", client_secret: "s3cr3t-value")
      )
      line =
        begin
          r = kc.auth.introspect("tok-ia")
          "ok|active=#{r.active}/sub=#{r.claims['sub'].inspect}/username=#{r.username.inspect}"
        rescue StandardError => e
          iact_err(e)
        ensure
          kc.close
        end
      lines << "IACT|ruby|auth.introspect|#{cell}|#{line}"
    end
    admin.each do |cell|
      kc = KeycloakSdk::KeycloakClient.new(
        KeycloakSdk::Config.new(server_url: url, realm: "ia#{cell}", client_id: "app", client_secret: "s3cr3t-value")
      )
      line =
        begin
          users = kc.admin.users.list(first: 0, max: 1)
          "ok|users=#{users.size}"
        rescue StandardError => e
          iact_err(e)
        ensure
          kc.close
        end
      lines << "IACT|ruby|admin.users.list|#{cell}|#{line}"
    end
    rcells.each do |cell|
      kc = KeycloakSdk::KeycloakClient.new(
        KeycloakSdk::Config.new(server_url: url, realm: "ia#{cell}", client_id: "app", client_secret: "s3cr3t-value")
      )
      line =
        begin
          ts = kc.auth.client_credentials_token
          "ok|access_token=#{ts.access_token}"
        rescue StandardError => e
          iact_err(e)
        ensure
          kc.close
        end
      lines << "IACT|ruby|auth.clientCredentials|#{cell}|#{line}"
    end
    puts lines
    expect(lines.size).to eq(176)
  end
end
