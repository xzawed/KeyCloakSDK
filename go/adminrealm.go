package keycloak

import "fmt"

// RealmAdmin is the realm-bound part of the admin facade for a realm other than the configured one — see
// AdminClient.ForRealm, the only way to get one. The realm collection (AdminClient.Realms), Raw and Close are not
// realm-bound and stay on AdminClient.
type RealmAdmin struct {
	realm string

	Users   *UsersResource
	Clients *ClientsResource
	Roles   *RolesResource
	Groups  *GroupsResource
}

// ForRealm returns the users, clients, roles and groups of another realm, administered with this client: the access token
// still comes from the configured realm (same token cache, connection pool, timeouts and errors), and only the realm in
// the request path differs. The account needs rights in that realm; without them its calls fail as any forbidden call
// does (ErrForbidden). This client and other views are not affected.
//
// ForRealm sends nothing. It refuses a realm name that Config.Realm refuses — empty, "." or ".." — with the same
// *ConfigError. The view holds nothing of its own to close: it ends with this client's Close.
//
// ⚠️ Pass a realm name your application chose, never one taken from a request. The server allows whatever the service
// account's rights allow, and for an account in the master realm that can be every realm.
func (a *AdminClient) ForRealm(realm string) (*RealmAdmin, error) {
	if err := checkRealm(realm); err != nil {
		return nil, err
	}
	// The resources read the realm from the client they point at, so the view's point at a copy that differs in it alone.
	// Everything the copy shares is safe for concurrent use, and neither realm is written again.
	v := &AdminClient{gc: a.gc, tr: a.tr, baseURL: a.baseURL, realm: realm, tp: a.tp}
	return &RealmAdmin{
		realm:   realm,
		Users:   &UsersResource{v},
		Clients: &ClientsResource{v},
		Roles:   &RolesResource{v},
		Groups:  &GroupsResource{v},
	}, nil
}

// String prints the realm only. Value receiver, as AdminClient's.
func (r RealmAdmin) String() string { return fmt.Sprintf("RealmAdmin{Realm:%q}", r.realm) }

// GoString is the `%#v` hook — `%#v` does not use Stringer.
func (r RealmAdmin) GoString() string { return r.String() }

// Format keeps the non-string verbs (%d %b %e …) to String() too — see formatMasked.
func (r RealmAdmin) Format(f fmt.State, verb rune) { formatMasked(f, verb, r, r.String()) }
