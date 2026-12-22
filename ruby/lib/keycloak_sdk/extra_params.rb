# frozen_string_literal: true

module KeycloakSdk
  # The extra parameters a caller adds to an authorization request, checked entry by entry in the given order:
  #
  # - Name: a String or Symbol of one or more of `A-Z a-z 0-9 . _ ~ -`. ASCII only, because Keycloak compares names
  #   ignoring case and Java folds U+017F to `S`: a name spelled with it would collide with `state`.
  # - Reserved: what the SDK sends itself, what would replace the request or move the answer, and secrets a URL would
  #   only leak (Keycloak 26.6 ignores those silently).
  # - Duplicate: Keycloak 26.6 answers `invalid_request` to a name given twice, case ignored (`:prompt` and "prompt"
  #   are one name).
  # - Value: a String with a UTF-8 form. "" is allowed and sent as `name=`.
  #
  # A refusal is a ConfigError with a fixed message: it may quote the (already checked) name, never the value, and it
  # has no cause.
  module ExtraParams
    NOT_A_MAP = "invalid extra authorization parameters: not a map of names to string values"
    BAD_NAME = "invalid extra authorization parameter name"
    NAME = /\A[A-Za-z0-9._~-]+\z/
    RESERVED = %w[response_type client_id redirect_uri scope state nonce code_challenge code_challenge_method request
                  request_uri response_mode client_secret client_assertion client_assertion_type code_verifier].freeze
    private_constant :NOT_A_MAP, :BAD_NAME, :NAME, :RESERVED

    # Returns a new Hash of plain UTF-8 Strings (nil is no extras), or raises ConfigError.
    def self.check!(extra_params)
      return {} if extra_params.nil?
      raise ConfigError, NOT_A_MAP unless extra_params.is_a?(Hash)

      seen = {}
      extra_params.each_with_object({}) do |(given_name, given_value), checked|
        name = name!(given_name, seen)
        value = utf8(given_value)
        raise ConfigError, "invalid value for extra authorization parameter: #{name}" if value.nil?

        checked[name] = value
      end
    end

    def self.name!(given, seen)
      name = ascii_name(given)
      raise ConfigError, BAD_NAME if name.nil?

      folded = name.downcase(:ascii)
      raise ConfigError, "extra authorization parameter not allowed: #{name}" if RESERVED.include?(folded)
      raise ConfigError, "duplicate extra authorization parameter: #{name}" if seen.key?(folded)

      seen[folded] = true
      name
    end
    private_class_method :name!

    # The regex runs on a binary copy, so no encoding can make it raise.
    def self.ascii_name(given)
      given = given.name if given.is_a?(Symbol)
      return unless given.is_a?(String)

      bytes = String.new(given).b
      bytes.force_encoding(Encoding::UTF_8) if bytes.match?(NAME)
    end
    private_class_method :ascii_name

    # The String's text as UTF-8, nil when it has none. Binary bytes are read as UTF-8 (Rack hands parameters over that
    # way). nil and not a raise: an error raised inside the rescue would carry the encoding error, which quotes the
    # value, as its cause.
    def self.utf8(value)
      return unless value.is_a?(String)

      text = String.new(value)
      return unless text.valid_encoding?

      text = text.encoding == Encoding::BINARY ? text.force_encoding(Encoding::UTF_8) : text.encode(Encoding::UTF_8)
      text if text.valid_encoding?
    rescue EncodingError
      nil
    end
    private_class_method :utf8
  end
  private_constant :ExtraParams
end
