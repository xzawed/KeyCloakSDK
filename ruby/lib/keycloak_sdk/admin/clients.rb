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

      # The roles of the client, as Hashes, with Keycloak's query parameters as keywords (`first:` and `max:` together,
      # `search:` …); all of them without paging. In every client-role method `client_uuid` is the client's internal id,
      # not its `clientId`.
      def roles(client_uuid, **params)
        request { @conn.get(roles_path(client_uuid), params, &SettleBody::LIST) }.body
      end

      # Looks up a client role by name, as a Hash. NotFoundError if absent.
      def get_role(client_uuid, name)
        request { @conn.get(role_path(client_uuid, name), &SettleBody::ONE) }.body
      end

      # Creates a client role and returns nil — the role is addressed by the name that was sent. ConflictError if the
      # client already has a role of that name.
      def create_role(client_uuid, representation)
        request { @conn.post(roles_path(client_uuid), representation, &SettleBody::MARK) }
        nil
      end

      # Updates a client role, addressed by its current name. A new `name` in the representation is a rename.
      def update_role(client_uuid, current_name, representation)
        request { @conn.put(role_path(client_uuid, current_name), representation, &SettleBody::MARK) }
        nil
      end

      # Deletes a client role by name.
      def delete_role(client_uuid, name)
        request { @conn.delete(role_path(client_uuid, name), &SettleBody::MARK) }
        nil
      end

      # The client's secret as a Hash, in `"value"`. For a public client the Hash has no `"value"`.
      def get_secret(client_uuid)
        request { @conn.get(secret_path(client_uuid), &SettleBody::ONE) }.body
      end

      # Generates a new secret and returns it as a Hash, in `"value"`. The current secret stops working at once. On a
      # public client it still creates one.
      def regenerate_secret(client_uuid)
        request { @conn.post(secret_path(client_uuid), nil, &SettleBody::ONE) }.body
      end

      private

      def roles_path(client_uuid)
        "admin/realms/#{esc(@realm)}/clients/#{esc(client_uuid)}/roles"
      end

      def role_path(client_uuid, name)
        "#{roles_path(client_uuid)}/#{esc(name)}"
      end

      def secret_path(client_uuid)
        "admin/realms/#{esc(@realm)}/clients/#{esc(client_uuid)}/client-secret"
      end
    end
  end
end
