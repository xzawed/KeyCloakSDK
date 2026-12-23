# frozen_string_literal: true

module KeycloakSdk
  module Admin
    class Users
      include Call

      # A role mapping whose role list is nil — refused before the token and any request (`role_list`).
      NULL_ROLE_LIST = "role list is null"
      private_constant :NULL_ROLE_LIST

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
      # (`id` and `name`) — the SDK does not resolve names. An empty Array maps nothing; nil or "" raises TransportError
      # before any request.
      def add_realm_roles(user_id, roles)
        request { @conn.post(realm_roles_path(user_id), role_list(roles), &SettleBody::MARK) }
        nil
      end

      # Removes realm role mappings from the user — the same representations `add_realm_roles` takes, sent as the
      # DELETE body. An empty Array removes nothing; nil or "" raises TransportError before any request (Keycloak would
      # remove every mapping).
      def remove_realm_roles(user_id, roles)
        request { @conn.run_request(:delete, realm_roles_path(user_id), role_list(roles), nil, &SettleBody::MARK) }
        nil
      end

      # The roles of one client mapped **directly** to the user (`/role-mappings/clients/{client_uuid}`), as Hashes —
      # roles reached through a composite role or a group are not listed. `client_uuid` is the client's internal id, not
      # its `clientId`.
      def client_roles(user_id, client_uuid)
        request { @conn.get(client_roles_path(user_id, client_uuid), &SettleBody::LIST) }.body
      end

      # Maps roles of one client to the user. `roles` is an Array of role representations as
      # `clients.get_role(client_uuid, name)` returns them — Keycloak needs both `id` and `name`, and either alone is a
      # 404. An empty Array maps nothing; nil or "" raises TransportError before any request.
      def add_client_roles(user_id, client_uuid, roles)
        request { @conn.post(client_roles_path(user_id, client_uuid), role_list(roles), &SettleBody::MARK) }
        nil
      end

      # Removes role mappings of one client from the user — the same representations `add_client_roles` takes. An empty
      # Array removes nothing; nil or "" raises TransportError before any request (Keycloak would remove every mapping
      # of that client).
      def remove_client_roles(user_id, client_uuid, roles)
        path = client_roles_path(user_id, client_uuid)
        request { @conn.run_request(:delete, path, role_list(roles), nil, &SettleBody::MARK) }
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

      # Sets the user's password. With `temporary: true` the user must change it at the next login. A password the
      # realm's policy refuses is an AdminError with status 400.
      def reset_password(user_id, password, temporary:)
        body = { type: "password", value: password, temporary: temporary }
        request { @conn.put(user_path(user_id, "reset-password"), body, &SettleBody::MARK) }
        nil
      end

      # The user's stored credentials, as Hashes — metadata only (`id`, `type`, `createdDate` …), never the password.
      def credentials(user_id)
        request { @conn.get(user_path(user_id, "credentials"), &SettleBody::LIST) }.body
      end

      # Deletes one stored credential, addressed by the `id` that `credentials` lists.
      def delete_credential(user_id, credential_id)
        path = "#{user_path(user_id, 'credentials')}/#{esc(credential_id)}"
        request { @conn.delete(path, &SettleBody::MARK) }
        nil
      end

      # The user's online sessions, as Hashes — offline sessions are not listed.
      def sessions(user_id)
        request { @conn.get(user_path(user_id, "sessions"), &SettleBody::LIST) }.body
      end

      # Ends all of the user's sessions.
      def logout(user_id)
        request { @conn.post(user_path(user_id, "logout"), nil, &SettleBody::MARK) }
        nil
      end

      private

      # ⚠️ 역할 매핑 쓰기의 본문 — nil 이면 Faraday 가 본문을 싣지 않고, Keycloak 26.6 은 본문 없는 매핑 DELETE 에 204 로 답하며
      # 그 경로(realm · 그 client)의 매핑을 **전부** 지운다. 빈 Array 는 json 미들웨어가 `[]` 로 싣는다(아무것도 지우지 않는다).
      def role_list(roles)
        raise TransportError, NULL_ROLE_LIST, cause: nil if roles.nil? || blank_json?(roles)

        roles
      end

      # Faraday 는 String 을 직렬화하지 않고 그대로 싣는다 — 빈 String 은 본문 없는 요청이 되고 `null` 은 nil 의 JSON 이다.
      # 이미 직렬화한 목록(`"[…]"`)은 지금처럼 나간다.
      def blank_json?(roles)
        roles.is_a?(String) && ["", "null"].include?(roles.b.strip)
      end

      def user_path(user_id, sub)
        "admin/realms/#{esc(@realm)}/users/#{esc(user_id)}/#{sub}"
      end

      def client_roles_path(user_id, client_uuid)
        "admin/realms/#{esc(@realm)}/users/#{esc(user_id)}/role-mappings/clients/#{esc(client_uuid)}"
      end

      def realm_roles_path(user_id)
        "admin/realms/#{esc(@realm)}/users/#{esc(user_id)}/role-mappings/realm"
      end

      def membership_path(user_id, group_id)
        "admin/realms/#{esc(@realm)}/users/#{esc(user_id)}/groups/#{esc(group_id)}"
      end
    end
  end
end
