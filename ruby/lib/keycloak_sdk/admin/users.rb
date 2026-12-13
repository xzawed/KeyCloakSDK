# frozen_string_literal: true

module KeycloakSdk
  module Admin
    class Users
      include Call

      def initialize(conn, realm)
        @conn = conn
        @realm = realm
      end

      # Creates a user and returns its id — the one the answer's Location names, resolved against the request URL
      # (the last path segment, in the users collection, percent-decoded as UTF-8 — unchanged when it does not decode);
      # nil when it names none. A representation `id` plays no part (Keycloak refuses one).
      def create(representation)
        id_from_location(request { @conn.post("admin/realms/#{esc(@realm)}/users", representation, &SettleBody::MARK) })
      end

      def get(id)
        request { @conn.get("admin/realms/#{esc(@realm)}/users/#{esc(id)}", &SettleBody::ONE) }.body
      end

      def list(**params)
        request { @conn.get("admin/realms/#{esc(@realm)}/users", params, &SettleBody::LIST) }.body
      end

      def update(id, representation)
        request { @conn.put("admin/realms/#{esc(@realm)}/users/#{esc(id)}", representation, &SettleBody::MARK) }
        nil
      end

      def delete(id)
        request { @conn.delete("admin/realms/#{esc(@realm)}/users/#{esc(id)}", &SettleBody::MARK) }
        nil
      end
    end
  end
end
