# frozen_string_literal: true

module KeycloakSdk
  # Unified entry point. auth is assembled eagerly, admin lazily (a dedicated caching TokenProvider is injected — §4).
  class KeycloakClient
    attr_reader :auth

    def initialize(config)
      @config = config
      endpoints = OidcEndpoints.from_config(config)
      @form_http = Http.build(config) do |f|
        f.request :url_encoded
        f.response :json, content_type: /\bjson$/
      end
      @jwks_http = Http.build(config) { |f| f.response :json, content_type: /\bjson$/ }
      jwks_store = JwksStore.new(jwks_url: endpoints.jwks, http: @jwks_http, min_refetch: config.jwks_min_refetch)
      jwt_validator = JwtValidator.from_config(config: config, jwks_store: jwks_store)
      @auth = AuthClient.new(config: config, http: @form_http, jwt_validator: jwt_validator)
      @admin = nil
      @admin_mutex = Mutex.new
    end

    def admin
      @admin_mutex.synchronize do
        @admin ||= Admin::AdminClient.new(
          config: @config,
          token_provider: ClientCredentialsTokenProvider.new(config: @config, http: @form_http)
        )
      end
    end

    # Kept for the cross-language close contract (§4). With the `:net_http` adapter (`Http.build`) every request opens
    # and closes its own socket, so today there is nothing to release: `Faraday::Connection#close` reaches the
    # adapter's no-op `close`. It stays safe to call, and becomes meaningful if a pooling adapter is ever used.
    def close
      @admin&.close # forwards to the lazily built admin, if any — same no-op today
      [@form_http, @jwks_http].each { |h| h.close if h.respond_to?(:close) }
      nil
    end
  end
end
