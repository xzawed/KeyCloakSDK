# frozen_string_literal: true

require "json"
require "openssl"
require "socket"
require "timeout"

module KeycloakSdk
  # The root of all SDK errors.
  class Error < StandardError; end

  # Configuration validation failure.
  class ConfigError < Error; end

  # Authentication/token issuance failure (keeps the OAuth error code).
  class AuthError < Error
    attr_reader :oauth_error

    def initialize(message = nil, oauth_error: nil)
      super(message)
      @oauth_error = oauth_error
    end
  end

  # What `AuthError#oauth_error` (and a grant's message) carries of the IdP's `error`: a String of `[a-z_]{1,64}` —
  # every registered OAuth and Keycloak code has that shape — that overlaps the non-empty `code_skeleton` of no secret
  # the request sent (neither contains the other). ⚠️ `error` is response body too: an IdP that echoes what it got
  # puts the client secret, the refresh token or the code there, and the grants used to copy any String (the provider
  # any JSON value) into `oauth_error` (`spec/unit/oauth_error_code_echo_spec.rb`). The overlap also withholds a
  # truncated, extended, lowercased or projected echo; its price is a secret that is a piece of a registered code
  # (`client`) withholding that code.
  module OAuthErrorCode
    SHAPE = /\A[a-z_]{1,64}\z/
    # The grant parameters that are secrets — with the client secret, what an echoed `error` is compared against.
    GRANT_SECRETS = %i[refresh_token code code_verifier].freeze

    def self.carried(value, sent)
      return nil unless value.is_a?(String) && value.match?(SHAPE)

      value unless sent.any? { |secret| overlap?(value, secret) }
    end

    # An absent secret or an empty skeleton is not compared — "" is a piece of every code (a public client sends none).
    def self.overlap?(code, secret)
      return false unless secret.is_a?(String)

      skeleton = code_skeleton(secret)
      !skeleton.empty? && (code.include?(skeleton) || skeleton.include?(code))
    end

    # What an echo that lowercases and keeps only code characters leaves of `secret`: A–Z → a–z byte by byte (ASCII
    # only, so the nine languages agree — `downcase` maps U+212A KELVIN SIGN to "k"), then every byte outside `[a-z_]`
    # dropped, every non-ASCII byte included. An echo that also drops code characters is a subsequence and stays unseen.
    def self.code_skeleton(secret)
      secret.b.downcase(:ascii).delete("^a-z_")
    end
    private_class_method :overlap?, :code_skeleton
  end
  private_constant :OAuthErrorCode

  # Network transport failure (timeout/connection refused/DNS).
  class TransportError < Error; end

  # JWT validation failure.
  class TokenValidationError < Error; end

  # Admin REST error (keeps the HTTP status).
  class AdminError < Error
    attr_reader :status

    def initialize(message = nil, status: nil)
      super(message)
      @status = status
    end

    # status → an instance of the matching subclass exception.
    def self.from_status(status, message)
      case status
      when 404 then NotFoundError.new(message, status: status)
      when 409 then ConflictError.new(message, status: status)
      when 403 then ForbiddenError.new(message, status: status)
      else AdminError.new(message, status: status)
      end
    end
  end

  class NotFoundError < AdminError; end
  class ConflictError < AdminError; end
  class ForbiddenError < AdminError; end

  # The copy attached as an SDK error's `cause` in place of the original underlying exception — it carries over **only
  # the class-name chain and the backtrace**. The boundary attaches it with `raise …, cause: RedactedCause.new(e)`
  # (it is not a `KeycloakSdk::Error` — it sits only in the cause slot).
  #
  # ⚠️ In Ruby, a `raise` inside `rescue` attaches the exception being handled as `cause` **automatically**, and
  # `full_message` (uncaught exceptions · loggers) prints the messages of that chain. Underlying exceptions carry the
  # response — the JSON parser puts the first 32 bytes of the body in its message, rack-oauth2 the
  # `error_description` (the whole body for a non-JSON error), Net::HTTP the broken status line, and
  # `Faraday::ParsingError#inspect` printed even the **request** body and headers (client secret · refresh token ·
  # bearer). Ruby 3.2's `NoMethodError` quoted the receiver (the response body) (measured 2026-09-26 ·
  # `spec/unit/hostile_token_response_spec.rb`). §4 also requires that the original objects are not exposed through
  # the public API.
  class RedactedCause < StandardError
    # The underlying causes whose message may be carried into the SDK message — only socket · timeout · TLS
    # failures, which cannot quote the response.
    # ⚠️ `Faraday::ConnectionFailed` is not added wholesale — `Net::HTTPBadResponse` (a dump of the broken status
    # line) also arrives as one.
    QUOTE_FREE = [SystemCallError, SocketError, IOError, Timeout::Error, OpenSSL::SSL::SSLError].freeze

    # The class names of the original and its `cause`s (outermost first).
    attr_reader :lower_classes

    def initialize(error)
      @lower_classes = []
      link = error
      while link && @lower_classes.size < 8
        @lower_classes << link.class.name
        link = link.cause
      end
      super("#{@lower_classes.join(' <- ')} (message withheld: it can quote the response)")
      set_backtrace(error.backtrace) if error.backtrace
    end

    # The description of an underlying error to carry in an SDK message — the message itself for a connection
    # failure that cannot quote the response, otherwise only the class name.
    def self.describe(error)
      origin = error.respond_to?(:wrapped_exception) && error.wrapped_exception ? error.wrapped_exception : error
      QUOTE_FREE.any? { |k| origin.is_a?(k) } ? error.message : error.class.name
    end
  end

  # An admin write body JSON cannot carry faithfully — refused with the text the sister SDKs use (registry
  # admin-unencodable-body-residuals). The admin connection's json request middleware writes the body with
  # `JSON.generate` before BearerAuth runs, so when the generator refuses it no grant and no admin request has gone
  # out: `JSON::GeneratorError` for NaN · Infinity · -Infinity and for text that is not valid UTF-8 (Ruby's encoder
  # raises where .NET and Go replace), `JSON::NestingError` (a ParserError, not a GeneratorError) for nesting deeper
  # than it writes. The admin boundary's last rescue used to call that "admin transport error: JSON::GeneratorError".
  # A JSON error that a response raises reaches the boundary inside a `Faraday::ParsingError`, never bare.
  # Only a RedactedCause is attached — json's `GeneratorError#invalid_object` holds the offending value.
  module UnencodableBody
    MESSAGE = "admin request failed: the request body could not be encoded as JSON"

    def self.refuse!(err)
      return unless err.is_a?(JSON::GeneratorError) || err.is_a?(JSON::NestingError)

      raise TransportError, MESSAGE, cause: RedactedCause.new(err)
    end
  end
  private_constant :UnencodableBody
end
