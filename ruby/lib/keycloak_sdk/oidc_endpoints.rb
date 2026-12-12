# frozen_string_literal: true

module KeycloakSdk
  # Assembles a Keycloak realm's OIDC endpoints by convention (no network).
  class OidcEndpoints
    attr_reader :issuer, :authorization, :token, :introspection, :end_session, :jwks

    def initialize(server_url, realm)
      # The realm is a realm NAME, written the way Keycloak writes it in the issuer (measured on 26.6: realm
      # "my realm" has iss ".../realms/my%20realm"). The issuer the validator compares iss with and every endpoint
      # derive from that one string, so a pre-encoded value ("my%20realm") is encoded again.
      @issuer = "#{server_url}/realms/#{realm_segment(realm)}"
      oidc = "#{@issuer}/protocol/openid-connect"
      @authorization = "#{oidc}/auth"
      @token = "#{oidc}/token"
      @introspection = "#{oidc}/token/introspect"
      @end_session = "#{oidc}/logout"
      @jwks = "#{oidc}/certs"
      freeze
    end

    def self.from_config(config)
      new(config.server_url, config.realm)
    end

    private

    # Keycloak 이 issuer 에 쓰는 realm 조각 — UTF-8 바이트 중 A-Z a-z 0-9 - . _ ~ ' 는 그대로, 나머지는 %XX(대문자).
    # ⚠️ admin 경로 조각(PathSegment — ERB::Util.url_encode)과 다르다 — 그것은 `'` 를 %27 로 내고, Keycloak 은 iss 에 `'` 를 그대로 쓴다.
    def realm_segment(realm)
      realm.to_s.b.gsub(/[^A-Za-z0-9\-._~']/n) { |byte| format("%%%02X", byte.ord) }.force_encoding(Encoding::US_ASCII)
    end
  end
end
