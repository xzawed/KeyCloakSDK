# frozen_string_literal: true

require_relative "keycloak_sdk/version"
require_relative "keycloak_sdk/masking"
require_relative "keycloak_sdk/errors"
require_relative "keycloak_sdk/path_segment"
require_relative "keycloak_sdk/private_key_jwt"
require_relative "keycloak_sdk/config"
require_relative "keycloak_sdk/tokens"
require_relative "keycloak_sdk/oidc_endpoints"
require_relative "keycloak_sdk/http"
require_relative "keycloak_sdk/token_provider"
require_relative "keycloak_sdk/jwks_store"
require_relative "keycloak_sdk/jwt_refusal"
require_relative "keycloak_sdk/jwt_validator"
require_relative "keycloak_sdk/redirect_uri"
require_relative "keycloak_sdk/extra_params"
require_relative "keycloak_sdk/authorization_url"
require_relative "keycloak_sdk/auth_client"
require_relative "keycloak_sdk/admin/call"
require_relative "keycloak_sdk/admin/bearer_auth"
require_relative "keycloak_sdk/admin/settle_body"
require_relative "keycloak_sdk/admin/users"
require_relative "keycloak_sdk/admin/clients"
require_relative "keycloak_sdk/admin/realms"
require_relative "keycloak_sdk/admin/roles"
require_relative "keycloak_sdk/admin/groups"
require_relative "keycloak_sdk/admin/admin_client"
require_relative "keycloak_sdk/client"

# Polyglot Keycloak SDK for Ruby.
module KeycloakSdk
end
