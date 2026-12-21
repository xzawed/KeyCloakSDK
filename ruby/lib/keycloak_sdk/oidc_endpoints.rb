# frozen_string_literal: true

module KeycloakSdk
  # Assembles a Keycloak realm's OIDC endpoints by convention (no network).
  #
  # `issuer` and `authorization` are the browser-facing values: they come from `frontend_url` when one is given (the
  # public URL Keycloak writes in the token `iss`). `token`, `introspection`, `end_session` (the back-channel logout
  # the SDK POSTs to) and `jwks` always come from `server_url`, the URL the SDK itself calls.
  class OidcEndpoints
    attr_reader :issuer, :authorization, :token, :introspection, :end_session, :jwks

    # `server_url` and `frontend_url` are taken as given (already canonical, as `Config` stores them); a nil or
    # exactly empty `frontend_url` means `server_url`.
    def initialize(server_url, realm, frontend_url: nil)
      # The realm is a realm NAME, written the way Keycloak writes it in the issuer (measured on 26.6: realm
      # "my realm" has iss ".../realms/my%20realm"). The issuer the validator compares iss with and every endpoint
      # derive from that one segment, so a pre-encoded value ("my%20realm") is encoded again.
      realm_path = "/realms/#{realm_segment(realm)}"
      public_base = frontend_url.nil? || frontend_url == "" ? server_url : frontend_url
      @issuer = "#{public_base}#{realm_path}"
      @authorization = "#{@issuer}/protocol/openid-connect/auth"
      # The back channel never derives from the issuer: with a frontend_url they differ.
      oidc = "#{server_url}#{realm_path}/protocol/openid-connect"
      @token = "#{oidc}/token"
      @introspection = "#{oidc}/token/introspect"
      @end_session = "#{oidc}/logout"
      @jwks = "#{oidc}/certs"
      freeze
    end

    def self.from_config(config)
      new(config.server_url, config.realm, frontend_url: config.frontend_url)
    end

    private

    # Keycloak 이 issuer 에 쓰는 realm 조각 — UTF-8 바이트 중 A-Z a-z 0-9 - . _ ~ ' 는 그대로, 나머지는 %XX(대문자).
    # ⚠️ admin 경로 조각(PathSegment — ERB::Util.url_encode)과 다르다 — 그것은 `'` 를 %27 로 내고, Keycloak 은 iss 에 `'` 를 그대로 쓴다.
    def realm_segment(realm)
      realm.to_s.b.gsub(/[^A-Za-z0-9\-._~']/n) { |byte| format("%%%02X", byte.ord) }.force_encoding(Encoding::US_ASCII)
    end
  end
end
