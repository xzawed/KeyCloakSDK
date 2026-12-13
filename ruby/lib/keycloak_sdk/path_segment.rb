# frozen_string_literal: true

require "erb"

module KeycloakSdk
  # One admin path segment from a caller value (an id, a role name, a realm name) — every admin resource builds its
  # paths through this (`Admin::Call#esc`).
  #
  # Exactly "." or ".." is refused before any request, with no cause: both are unreserved, so encoding leaves them as
  # they are, and Faraday resolves the path against the base URL (URI merge removes dot segments) — `users.delete("..")`
  # went out as `DELETE /admin/realms/<realm>/`, which deletes the realm on Keycloak 26.6. Any other value is one
  # segment: `ERB::Util.url_encode` writes every byte outside RFC 3986 unreserved (A-Z a-z 0-9 - . _ ~) as uppercase
  # %XX and a space as %20 (`CGI.escape` writes `+`, which is wrong in a path). nil is the empty segment.
  #
  # The encoder works on the string's bytes whatever its encoding tag, so a value whose bytes are not well-formed UTF-8
  # (0xFF, a truncated or overlong sequence, the surrogate bytes ED A0..BF xx — BINARY- or UTF-8-tagged alike) used to
  # go out byte-for-byte (`%FF`, `%ED%A0%80`). It is refused before any request instead, with no cause and without
  # quoting the value. Every value whose bytes are valid UTF-8 produces the same request as before.
  module PathSegment
    MESSAGE = 'admin request failed: a path segment cannot be "." or ".."'
    UNENCODABLE_MESSAGE = "admin request failed: a path segment has no valid UTF-8 encoding"

    def self.escape(value)
      text = value.to_s
      raise TransportError, MESSAGE, cause: nil if [".", ".."].include?(text)

      utf8 = text.b.force_encoding(Encoding::UTF_8).valid_encoding?
      raise TransportError, UNENCODABLE_MESSAGE, cause: nil unless utf8

      ERB::Util.url_encode(text)
    end

    # The value one percent-encoded path segment names — how a create reads the id from its `Location` (registry
    # admin-created-id-encoding-divergent): Keycloak 26.6 stores a client id like `é-id` and answers `%C3%A9-id`, so
    # the encoded segment made the same SDK's get ask for `%25C3%25A9-id` and see 404. Strict: every `%` must start a
    # two-hex-digit escape (either case) that becomes one byte, nothing else changes (`+` stays `+`), and the bytes
    # must be well-formed UTF-8 (overlong and surrogate sequences are not). Anything else returns the segment unchanged
    # — no new failure. `URI.decode_www_form_component` is not it (`+` becomes a space).
    def self.decode(segment)
      return segment if segment.match?(/%(?!\h\h)/)

      text = segment.b.gsub(/%(\h\h)/) { Regexp.last_match(1).hex.chr }.force_encoding(Encoding::UTF_8)
      text.valid_encoding? ? text : segment
    end
  end
  private_constant :PathSegment
end
