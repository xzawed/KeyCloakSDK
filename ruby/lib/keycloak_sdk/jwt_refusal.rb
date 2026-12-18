# frozen_string_literal: true

require "jwt"

module KeycloakSdk
  # The refusal text `JwtValidator` gives a ruby-jwt failure — one fixed text per kind, never a value the token chose.
  # ruby-jwt's own messages quote the input (kid, iss, aud, a crit extension — CR/LF and all, measured on jwt 3.4), so
  # they are carried only when listed below. The expected audience is the call's configuration, so it may be named.
  module JwtRefusal
    # ruby-jwt (3.4) messages carried as they are — fixed texts, or texts that quote only the validator's own
    # configuration (the required claim names). Any other message is replaced by the error's class name.
    VERBATIM_LIBRARY_MESSAGES = [
      "Signature has expired", "Signature nbf has not been reached", "Invalid iat", "Signature verification failed",
      "Not enough or too many segments", "Too many segments", "Invalid segment encoding", "Invalid base64 encoding",
      "Token header not a JSON object", "Nil JSON web token", "No verification key available",
      "No keys found in jwks", "No key id (kid) or x5t found from token headers",
      "Invalid type for kid header parameter", "exp claim must be a finite Numeric value",
      "nbf claim must be a finite Numeric value", "Missing required claim exp", "Missing required claim iss",
      "Missing required claim aud"
    ].freeze
    private_constant :VERBATIM_LIBRARY_MESSAGES

    # `refetch_refused`: the key store refused the forced refetch this validation asked for (its 30-second window).
    def self.text(error, audience, refetch_refused)
      case error
      when JWT::InvalidIssuerError then "issuer mismatch"
      when JWT::InvalidAudError then "audience mismatch (expected #{audience})"
      when JWT::IncorrectAlgorithm then "algorithm not allowed"
      else library_text(error, refetch_refused)
      end
    end

    def self.library_text(error, refetch_refused)
      message = error.message
      if error.is_a?(JWT::SignatureError) && message.start_with?("Could not find public key for kid")
        refetch_refused ? "unknown kid (refetch rate-limited)" : "unknown kid"
      elsif VERBATIM_LIBRARY_MESSAGES.include?(message)
        message
      else
        error.class.name
      end
    end
    private_class_method :library_text
  end
  private_constant :JwtRefusal
end
