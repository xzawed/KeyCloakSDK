# frozen_string_literal: true

module KeycloakSdk
  module Admin
    class Clients
      include Call

      def initialize(conn, realm)
        @conn = conn
        @realm = realm
      end

      # Creates a client and returns its internal id — the one the answer's Location names, resolved against the
      # request URL (the last path segment, in the clients collection); nil when it names none. When the representation
      # carries a non-empty String `id` (Keycloak stores it verbatim) that is returned; otherwise the segment,
      # percent-decoded as UTF-8 (unchanged when it does not decode).
      def create(representation)
        path = "admin/realms/#{esc(@realm)}/clients"
        resp = request { @conn.post(path, representation, &SettleBody::MARK) }
        id_from_location(resp, sent_client_id(representation))
      end

      def get(id)
        request { @conn.get("admin/realms/#{esc(@realm)}/clients/#{esc(id)}", &SettleBody::ONE) }.body
      end

      # Lookup by client_id: list + filter (admin keys on the internal uuid).
      def list(**params)
        request { @conn.get("admin/realms/#{esc(@realm)}/clients", params, &SettleBody::LIST) }.body
      end

      def update(id, representation)
        request { @conn.put("admin/realms/#{esc(@realm)}/clients/#{esc(id)}", representation, &SettleBody::MARK) }
        nil
      end

      def delete(id)
        request { @conn.delete("admin/realms/#{esc(@realm)}/clients/#{esc(id)}", &SettleBody::MARK) }
        nil
      end
    end
  end
end
