# frozen_string_literal: true

module KeycloakSdk
  module Admin
    class Groups
      include Call

      def initialize(conn, realm)
        @conn = conn
        @realm = realm
      end

      # Creates a group and returns its id — the one the answer's Location names, resolved against the request URL
      # (the last path segment, in the groups collection, percent-decoded as UTF-8 — unchanged when it does not decode);
      # nil when it names none. A representation `id` plays no part (Keycloak reads one as a move, not a new id).
      def create(representation)
        path = "admin/realms/#{esc(@realm)}/groups"
        id_from_location(request { @conn.post(path, representation, &SettleBody::MARK) })
      end

      def get(id)
        request { @conn.get("admin/realms/#{esc(@realm)}/groups/#{esc(id)}", &SettleBody::ONE) }.body
      end

      def list(**params)
        request { @conn.get("admin/realms/#{esc(@realm)}/groups", params, &SettleBody::LIST) }.body
      end

      def update(id, representation)
        request { @conn.put("admin/realms/#{esc(@realm)}/groups/#{esc(id)}", representation, &SettleBody::MARK) }
        nil
      end

      def delete(id)
        request { @conn.delete("admin/realms/#{esc(@realm)}/groups/#{esc(id)}", &SettleBody::MARK) }
        nil
      end

      # The users who are members of the group, with Keycloak's query parameters as keywords (`first:`, `max:` …).
      # Without `max:` Keycloak returns at most 100.
      def members(group_id, **params)
        path = "admin/realms/#{esc(@realm)}/groups/#{esc(group_id)}/members"
        request { @conn.get(path, params, &SettleBody::LIST) }.body
      end
    end
  end
end
