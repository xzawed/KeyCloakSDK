# frozen_string_literal: true

module KeycloakSdk
  module Admin
    class Roles
      include Call

      def initialize(conn, realm)
        @conn = conn
        @realm = realm
      end

      # Creates a realm role. Returns: the role name that was sent (`representation[:name]` or `["name"]`) — a role is
      # addressed by its name, so this is what `get` · `update` · `delete` take. The `Location` header is not read: it
      # carries the name percent-encoded (`a b` → `a%20b`), and a name holding `/` came back cut to its last piece.
      def create(representation)
        request { @conn.post("admin/realms/#{esc(@realm)}/roles", representation, &SettleBody::MARK) }
        representation[:name] || representation["name"]
      end

      def get(name)
        request { @conn.get("admin/realms/#{esc(@realm)}/roles/#{esc(name)}", &SettleBody::ONE) }.body
      end

      def list(**params)
        request { @conn.get("admin/realms/#{esc(@realm)}/roles", params, &SettleBody::LIST) }.body
      end

      def update(name, representation)
        request { @conn.put("admin/realms/#{esc(@realm)}/roles/#{esc(name)}", representation, &SettleBody::MARK) }
        nil
      end

      def delete(name)
        request { @conn.delete("admin/realms/#{esc(@realm)}/roles/#{esc(name)}", &SettleBody::MARK) }
        nil
      end
    end
  end
end
