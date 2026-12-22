# frozen_string_literal: true

module KeycloakSdk
  module Admin
    # The admin resources of one other realm — see `AdminClient#for_realm`.
    #
    # It shares the client's connection (token, pool, timeouts, 401 handling) and holds nothing of its own to close.
    class RealmAdmin
      def initialize(conn, realm)
        @conn = conn
        @realm = Required.realm(realm).dup.freeze
      end

      def users
        Users.new(@conn, @realm)
      end

      def clients
        Clients.new(@conn, @realm)
      end

      def roles
        Roles.new(@conn, @realm)
      end

      def groups
        Groups.new(@conn, @realm)
      end

      # The realm only — the connection is not printed.
      def inspect
        "#<#{self.class} realm=#{@realm.inspect}>"
      end
    end
  end
end
