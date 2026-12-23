# frozen_string_literal: true

module KeycloakSdk
  # The rule for a required text value, and the realm name's on top of it — shared by `Config` and
  # `Admin::AdminClient#for_realm`, so that both refuse the same names with the same message.
  module Required
    def self.text(name, value)
      raise ConfigError, "#{name} is required" if value.nil?

      str = value.to_s
      raise ConfigError, "#{name} must not be blank" if str.strip.empty?

      str
    end

    # The realm is a path segment — exactly "." or ".." went out raw (realm ".." → `POST /realms/../protocol/…`)
    # and a normalizing hop folds it onto another path. Refused here with the java · kotlin · go · python · php ·
    # .NET message.
    # A name that is not valid UTF-8 cannot exist in Keycloak (its bytes went out as `%FF`); it is judged first, because
    # `strip` raises on one.
    def self.realm(value)
      unless value.to_s.b.force_encoding(Encoding::UTF_8).valid_encoding?
        raise ConfigError, "realm has no valid UTF-8 encoding"
      end

      name = text("realm", value)
      raise ConfigError, 'realm cannot be "." or ".."' if [".", ".."].include?(name)

      name
    end
  end
  private_constant :Required
end
