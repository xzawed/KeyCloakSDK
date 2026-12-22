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

      # Lists users with Keycloak's query parameters as keywords (`first:`, `max:`, `search:`, `username:` …).
      # `username:` is a **substring** match (Keycloak's default); for one user by exact username use
      # `find_by_username`. Without `max:` Keycloak returns at most 100.
      def list(**params)
        request { @conn.get("admin/realms/#{esc(@realm)}/users", params, &SettleBody::LIST) }.body
      end

      # The user whose username is exactly `username` (`exact=true`), as a Hash, or nil when there is none. It asks for
      # two (`max=2`): Keycloak keeps usernames unique within a realm, so two means that invariant is broken, and
      # that raises ConflictError (status 409) instead of picking one. Errors are those of `list`.
      def find_by_username(username)
        query = { exact: true, first: 0, max: 2, username: username }
        found = request { @conn.get("admin/realms/#{esc(@realm)}/users", query, &SettleBody::LIST) }.body
        if found.size > 1
          raise AdminError.from_status(409, "admin request failed: more than one user has the username (exact match)")
        end

        found.first
      end

      def update(id, representation)
        request { @conn.put("admin/realms/#{esc(@realm)}/users/#{esc(id)}", representation, &SettleBody::MARK) }
        nil
      end

      def delete(id)
        request { @conn.delete("admin/realms/#{esc(@realm)}/users/#{esc(id)}", &SettleBody::MARK) }
        nil
      end

      # The realm roles mapped **directly** to the user (`/role-mappings/realm`), as Hashes — roles reached through a
      # composite role or a group are not listed.
      def realm_roles(user_id)
        request { @conn.get(realm_roles_path(user_id), &SettleBody::LIST) }.body
      end

      # Maps realm roles to the user. `roles` is an Array of role representations as `roles.get(name)` returns them
      # (`id` and `name`) — the SDK does not resolve names.
      def add_realm_roles(user_id, roles)
        request { @conn.post(realm_roles_path(user_id), roles, &SettleBody::MARK) }
        nil
      end

      # Removes realm role mappings from the user — the same representations `add_realm_roles` takes, sent as the
      # DELETE body.
      def remove_realm_roles(user_id, roles)
        request { @conn.run_request(:delete, realm_roles_path(user_id), roles, nil, &SettleBody::MARK) }
        nil
      end

      # The groups the user is a member of, with Keycloak's query parameters as keywords (`first:`, `max:` …).
      def groups(user_id, **params)
        path = "admin/realms/#{esc(@realm)}/users/#{esc(user_id)}/groups"
        request { @conn.get(path, params, &SettleBody::LIST) }.body
      end

      # Adds the user to the group.
      def join_group(user_id, group_id)
        request { @conn.put(membership_path(user_id, group_id), nil, &SettleBody::MARK) }
        nil
      end

      # Removes the user from the group.
      def leave_group(user_id, group_id)
        request { @conn.delete(membership_path(user_id, group_id), &SettleBody::MARK) }
        nil
      end

      private

      def realm_roles_path(user_id)
        "admin/realms/#{esc(@realm)}/users/#{esc(user_id)}/role-mappings/realm"
      end

      def membership_path(user_id, group_id)
        "admin/realms/#{esc(@realm)}/users/#{esc(user_id)}/groups/#{esc(group_id)}"
      end
    end
  end
end
